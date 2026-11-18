package scholarchain.hadoop.dblp

import java.io.InputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.util.regex.Pattern

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.compress.CompressionCodecFactory
import org.apache.hadoop.io.{LongWritable, Text}
import org.apache.hadoop.mapreduce.{Job, Mapper}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}

import scholarchain.core.model.SourceType
import scholarchain.hadoop.common.*

/** Job 1, `dblp-extract`: DBLP XML → WorkRecord, AuthorMention, Venue, rejects, flags.
  *
  * Input: DblpXmlInputFormat (key: byte offset, value: one raw record's bytes). Mapper output:
  * `work\t<workId>` → WorkRecord JSON, `venue\t<venueId>` → Venue JSON, `reject|flag\t...` →
  * RejectRecord JSON. Reducer: EntityReducer. No combiner (see Counters).
  *
  * Record bytes are decoded strictly with the file's encoding (DblpEncoding): invalid bytes reject
  * the record with INVALID_ENCODING, an unsupported declared encoding rejects every record of the
  * file with UNSUPPORTED_ENCODING, and a UTF-16/32 file fails the job.
  */
class DblpExtractMapper extends Mapper[LongWritable, Text, Text, Text]:
  private var ctxSource: SourceContext = null
  private var parser: DblpRecordParser = null
  private var selected: Set[String] = Set.empty
  private var maxRecordBytes = 0
  private var fileName = ""
  private var encoding: FileEncoding = null

  private val ElementName = """^<([A-Za-z]+)""".r
  private val KeyAttribute = """^<[A-Za-z]+[^>]*\bkey="([^"]*)"""".r

  override def setup(ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val conf = ctx.getConfiguration
    Counters.register(ctx)
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val snapshot = CommonSettings.orThrow(CommonSettings.snapshot(conf, SourceType.Dblp))
    val reader = CommonSettings.orThrow(DblpReaderSettings.read(conf))
    val r = SettingsReader(conf)
    val types = r.list(SettingKeys.DblpSelectedTypes)
    CommonSettings.orThrow(r.result(()))
    ctxSource = SourceContext(SourceType.Dblp, snapshot, common.runId)
    selected = types.toSet
    maxRecordBytes = reader.maxRecordBytes
    val path = ctx.getInputSplit.asInstanceOf[FileSplit].getPath
    fileName = InputRoot.locator(conf, path)
    // Every mapper of a file reads the same first bytes, so the encoding and entity decisions are
    // the same for every split.
    val head =
      val in = open(conf, path)
      try DblpEntities.readHead(in, reader.maxPrologueBytes)
      finally in.close()
    encoding = DblpEncoding.detect(head.bytes).fold(
      e => throw new IllegalArgumentException(s"$path: $e"),
      identity
    )
    parser = new DblpRecordParser(DblpEntities.subset(entities(conf, path, head, reader)))

  private def open(conf: Configuration, p: Path): InputStream =
    val fs = p.getFileSystem(conf)
    val codec = new CompressionCodecFactory(conf).getCodec(p)
    val in = fs.open(p)
    if codec == null then in else codec.createInputStream(in)

  /** Entity declarations: the file's own internal subset first (it takes precedence in XML), then
    * the optional configured DTD (decoded strictly as UTF-8). A file with an unsupported encoding
    * contributes no subset; its records are all rejected anyway.
    */
  private def entities(
      conf: Configuration,
      path: Path,
      head: DblpEntities.Head,
      reader: DblpReaderSettings
  ): Vector[(String, String)] =
    val own = encoding.charset match
      case None => ""
      case Some(cs) =>
        // readHead read one byte past the bound, so a file of exactly the bound is whole (D14).
        DblpEntities.internalSubset(head.bytes, cs, head.wholeFile)
          .fold(e => throw new IllegalArgumentException(s"$path: $e"), identity)
    val dtd = Option(conf.get(SettingKeys.DblpDtdPath)).map(_.trim).filter(_.nonEmpty).map { p =>
      val in = open(conf, new Path(p))
      try
        val dtdHead = DblpEntities.readHead(in, reader.maxPrologueBytes)
        val bytes = dtdHead.bytes
        if !dtdHead.wholeFile then
          throw new IllegalArgumentException(
            s"DTD $p is larger than ${SettingKeys.DblpMaxPrologueBytes}=${reader.maxPrologueBytes}"
          )
        DblpEncoding.decodeStrict(bytes, 0, bytes.length, UTF_8)
          .fold(e => throw new IllegalArgumentException(s"DTD $p: $e"), identity)
      finally in.close()
    }
    DblpEntities.parseDeclarations(own + "\n" + dtd.getOrElse(""))

  override def map(
      offset: LongWritable,
      value: Text,
      ctx: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    Counters.inc(ctx, Counter.INPUT_RECORDS)
    val bytes = value.getBytes
    val length = value.getLength
    val strict = encoding.charset.map(cs => DblpEncoding.decodeStrict(bytes, 0, length, cs))
    // Rejects keep a readable rendering in which invalid bytes appear as \xHH, never as U+FFFD.
    val raw = strict.flatMap(_.toOption).getOrElse(
      DblpEncoding.decodeForReport(bytes, 0, length, encoding.charset.getOrElse(UTF_8))
    )
    val locator = Some(fileName -> offset.get)
    val element = ElementName.findFirstMatchIn(raw).map(_.group(1)).getOrElse("")
    val keyHint = KeyAttribute.findFirstMatchIn(raw).map(_.group(1))
    def reject(p: Problem): Unit =
      Emit.problem(
        ctx,
        RejectRecord(
          JobNames.DblpExtract,
          Disposition.REJECTED,
          p.reason,
          p.message,
          SourceType.Dblp,
          ctxSource.snapshot,
          ctxSource.runId,
          locator,
          p.sourceRecordId.orElse(keyHint),
          raw
        ),
        0
      )
    val endTag = ("</" + Pattern.quote(element) + "\\s*>$").r
    if DblpRecordScanner.isUnterminatedMarkup(bytes, length) then
      // Top-level markup that never closes (Phase 4 repair-03): it and everything it swallowed
      // are one reject; the shown text is cut at maxRecordBytes.
      reject(Problem(
        ReasonCode.UNTERMINATED_MARKUP,
        s"${DblpExtractJob.markupKind(raw)} opened at byte ${offset.get} is never closed; it runs " +
          s"to the end of the file, so nothing after it is read (shown: first $length bytes, " +
          s"at most ${SettingKeys.DblpMaxRecordBytes}=$maxRecordBytes)",
        None
      ))
    // The scanner keeps at most maxRecordBytes of a record; a record whose end tag lies beyond
    // that bound arrives at exactly the bound without its end tag. Any other incomplete record
    // fails the XML parse below (MALFORMED_SYNTAX).
    else if length >= maxRecordBytes && endTag.findFirstIn(raw).isEmpty then
      reject(Problem(
        ReasonCode.RECORD_TOO_LARGE,
        s"record reached ${SettingKeys.DblpMaxRecordBytes}=$maxRecordBytes before </$element>",
        keyHint
      ))
    else
      strict match
        case None =>
          reject(Problem(
            ReasonCode.UNSUPPORTED_ENCODING,
            s"the file declares encoding '${encoding.label}'; supported: UTF-8, US-ASCII, ISO-8859-1",
            keyHint
          ))
        case Some(Left(err)) => reject(Problem(ReasonCode.INVALID_ENCODING, err, keyHint))
        case Some(Right(text)) =>
          parser.parse(text) match
            case Left(err) => reject(Problem(ReasonCode.MALFORMED_SYNTAX, err, keyHint))
            case Right(rec) =>
              DblpNormalizer.normalize(rec, text, ctxSource, selected) match
                case Left(p) => reject(p)
                case Right(n) =>
                  Emit.work(ctx, n.work)
                  n.derived.foreach(d => Emit.derived(ctx, d.kind, d.id, d.json))
                  n.flags.zipWithIndex.foreach { case ((reason, msg), i) =>
                    Emit.problem(
                      ctx,
                      RejectRecord(
                        JobNames.DblpExtract,
                        Disposition.FLAGGED,
                        reason,
                        msg,
                        SourceType.Dblp,
                        ctxSource.snapshot,
                        ctxSource.runId,
                        locator,
                        Some(n.work.sourceRecordId),
                        text
                      ),
                      i
                    )
                  }

object DblpExtractJob:
  val InputKind = "dblp-xml"

  /** Readable name of the unterminated markup at the start of `raw`. */
  def markupKind(raw: String): String =
    if raw.startsWith("<!--") then "a comment"
    else if raw.startsWith("<![CDATA[") then "a CDATA section"
    else if raw.startsWith("<?") then "a processing instruction"
    else "a declaration"

  /** Fixed failure text. It names the setting and the input file path, never file contents. */
  val MissingDtdMessage: String =
    s"${SettingKeys.DblpDtdPath} is not set, but a DBLP input declares an external DOCTYPE " +
      "(SYSTEM or PUBLIC) without an internal subset, so its named entities cannot be resolved " +
      s"and those records would be rejected. Set ${SettingKeys.DblpDtdPath} to the DTD file"

  /** Driver-side check (D-08 item 5). When `dblp.dtd-path` is unset or empty, reads the first
    * `maxPrologueBytes` of every input file (in sorted path order, decompressing `.gz`) and fails
    * with MissingDtdMessage if a prologue has a SYSTEM/PUBLIC DOCTYPE and no internal subset.
    *
    * Why the driver: it fails once, deterministically, before the job is submitted and before any
    * output directory exists, instead of every mapper failing and retrying (with
    * `mapreduce.map.maxattempts`) or, worse, the job finishing while rejecting records. Unchanged:
    * a DOCTYPE with an internal subset, a file with no DOCTYPE (only the five predefined XML
    * entities and numeric character references resolve then), and any run with `dtd-path` set.
    */
  def requireDtdPath(conf: Configuration, inputs: Seq[String], maxPrologueBytes: Int): Unit =
    val dtdSet = Option(conf.get(SettingKeys.DblpDtdPath)).exists(_.trim.nonEmpty)
    if !dtdSet then
      val job = Job.getInstance(conf)
      job.getConfiguration.setBoolean("mapreduce.input.fileinputformat.input.dir.recursive", true)
      inputs.foreach(p => FileInputFormat.addInputPath(job, new Path(p)))
      new DblpXmlInputFormat().inputFiles(job).foreach { p =>
        val raw = p.getFileSystem(conf).open(p)
        val codec = new CompressionCodecFactory(conf).getCodec(p)
        val in = if codec == null then raw else codec.createInputStream(raw)
        val head =
          try DblpEntities.readHead(in, maxPrologueBytes)
          finally in.close()
        if DblpEntities.externalDoctypeWithoutSubset(head.bytes) then
          throw new IllegalArgumentException(s"$MissingDtdMessage (input: $p)")
      }

  def run(conf: Configuration): JobResult =
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val r = SettingsReader(conf)
    val reducers = r.posInt(SettingKeys.reducers(JobNames.DblpExtract))
    val inputs = r.list(SettingKeys.input(InputKind))
    val _ = r.list(SettingKeys.DblpSelectedTypes)
    CommonSettings.orThrow(r.result(()))
    // Validate the task-side settings in the driver, so a bad setting fails before submission.
    CommonSettings.orThrow(CommonSettings.snapshot(conf, SourceType.Dblp))
    val reader = CommonSettings.orThrow(DblpReaderSettings.read(conf))
    val out = JobSupport.outputDir(common, JobNames.DblpExtract)
    JobSupport.guard(conf, out) match
      case JobSupport.GuardResult.AlreadyComplete => JobSupport.skipped(JobNames.DblpExtract, out)
      case JobSupport.GuardResult.Run =>
        // Fail in the driver, before any output exists (see requireDtdPath).
        requireDtdPath(conf, inputs, reader.maxPrologueBytes)
        val job = JobSupport.newJob(conf, JobNames.DblpExtract, common, reducers, out)
        job.getConfiguration.set(JobNames.Key, JobNames.DblpExtract)
        job.setInputFormatClass(classOf[DblpXmlInputFormat])
        JobSupport.addInputs(job, inputs)
        job.setMapperClass(classOf[DblpExtractMapper])
        job.setReducerClass(classOf[EntityReducer])
        JobSupport.run(job, JobNames.DblpExtract, out)
