package scholarchain.hadoop.sources

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, Text}
import org.apache.hadoop.mapreduce.Mapper
import org.apache.hadoop.mapreduce.lib.input.{MultipleInputs, TextInputFormat}

import scholarchain.hadoop.common.*

/** Mapper for one JSON-lines source file kind. Key: byte offset (TextInputFormat). Value: one line.
  * Output as in DblpExtractMapper. One concrete subclass per normalizer, because MultipleInputs
  * binds a mapper class (not an instance) to each input path.
  */
abstract class JsonLinesMapper(normalizer: SourceNormalizer)
    extends Mapper[LongWritable, Text, Text, Text]:
  private var ctxSource: SourceContext = null
  private var fileName = ""

  override def setup(ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val conf = ctx.getConfiguration
    Counters.register(ctx)
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val snapshot = CommonSettings.orThrow(CommonSettings.snapshot(conf, normalizer.dataset))
    ctxSource = SourceContext(normalizer.dataset, snapshot, common.runId)
    // MultipleInputs wraps the split in a TaggedInputSplit; its input split is the FileSplit.
    fileName = InputRoot.locator(conf, InputRoot.fileSplit(ctx.getInputSplit).getPath)

  override def map(
      offset: LongWritable,
      value: Text,
      ctx: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    Counters.inc(ctx, Counter.INPUT_RECORDS)
    val line = value.toString
    val locator = Some(fileName -> offset.get)
    def problem(d: Disposition, reason: ReasonCode, msg: String, id: Option[String], i: Int) =
      Emit.problem(
        ctx,
        RejectRecord(
          JobNames.SourceNormalize,
          d,
          reason,
          s"${normalizer.inputKind}: $msg",
          normalizer.dataset,
          ctxSource.snapshot,
          ctxSource.runId,
          locator,
          id,
          line
        ),
        i
      )
    normalizer.normalize(line, ctxSource) match
      case Left(p) => problem(Disposition.REJECTED, p.reason, p.message, p.sourceRecordId, 0)
      case Right(n) =>
        n match
          case w: Normalized => Emit.work(ctx, w.work)
          case p: NormalizedProfile => Emit.profile(ctx, p.profile)
        n.derived.foreach(d => Emit.derived(ctx, d.kind, d.id, d.json))
        n.flags.zipWithIndex.foreach { case ((reason, msg), i) =>
          problem(Disposition.FLAGGED, reason, msg, Some(n.sourceRecordId), i)
        }

class OpenAlexWorksMapper extends JsonLinesMapper(OpenAlexWorks)
class OpenAlexAuthorsMapper extends JsonLinesMapper(OpenAlexAuthors)
class CrossrefWorksMapper extends JsonLinesMapper(CrossrefWorks)
class OrcidRecordsMapper extends JsonLinesMapper(OrcidRecords)
class SemanticScholarPapersMapper extends JsonLinesMapper(SemanticScholarPapers)
class SemanticScholarAuthorsMapper extends JsonLinesMapper(SemanticScholarAuthors)

/** Job 2, `source-normalize`: enrichment JSON lines → WorkRecord, AuthorMention,
  * SourceAuthorProfile, Venue, Institution, Topic, rejects, flags. Reducer: EntityReducer. No
  * combiner.
  *
  * Inputs: `scholarchain.hadoop.input.<kind>` (comma-separated paths) for each kind in
  * SourceNormalizers.all; at least one kind must be set, and every dataset with input needs its
  * `scholarchain.hadoop.snapshot.<dataset>`.
  */
object SourceNormalizeJob:
  private val mappers: Map[String, Class[? <: Mapper[LongWritable, Text, Text, Text]]] = Map(
    OpenAlexWorks.inputKind -> classOf[OpenAlexWorksMapper],
    OpenAlexAuthors.inputKind -> classOf[OpenAlexAuthorsMapper],
    CrossrefWorks.inputKind -> classOf[CrossrefWorksMapper],
    OrcidRecords.inputKind -> classOf[OrcidRecordsMapper],
    SemanticScholarPapers.inputKind -> classOf[SemanticScholarPapersMapper],
    SemanticScholarAuthors.inputKind -> classOf[SemanticScholarAuthorsMapper]
  )

  def run(conf: Configuration): JobResult =
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val r = SettingsReader(conf)
    val reducers = r.posInt(SettingKeys.reducers(JobNames.SourceNormalize))
    val inputs = SourceNormalizers.all.flatMap { n =>
      r.optStr(SettingKeys.input(n.inputKind)).toVector.flatMap { v =>
        r.snapshot(SettingKeys.snapshot(n.dataset))
        v.split(",").toVector.map(_.trim).filter(_.nonEmpty).map(p => n -> p)
      }
    }
    r.check(inputs.nonEmpty, "source-normalize: no input.<kind> path is set")
    CommonSettings.orThrow(r.result(()))
    val out = JobSupport.outputDir(common, JobNames.SourceNormalize)
    JobSupport.guard(conf, out) match
      case JobSupport.GuardResult.AlreadyComplete =>
        JobSupport.skipped(JobNames.SourceNormalize, out)
      case JobSupport.GuardResult.Run =>
        val job = JobSupport.newJob(conf, JobNames.SourceNormalize, common, reducers, out)
        job.getConfiguration.set(JobNames.Key, JobNames.SourceNormalize)
        inputs.foreach((n, p) =>
          MultipleInputs.addInputPath(
            job,
            new Path(p),
            classOf[TextInputFormat],
            mappers(n.inputKind)
          )
        )
        InputRoot.set(job.getConfiguration, inputs.map((_, p) => new Path(p)))
        job.setReducerClass(classOf[EntityReducer])
        JobSupport.run(job, JobNames.SourceNormalize, out)
