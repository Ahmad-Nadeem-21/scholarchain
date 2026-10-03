package scholarchain.tests.support

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration

import scholarchain.core.ids.RunId
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{RunInput, RunManifest, SchemaVersions, SourceType, WorkRecord}
import scholarchain.hadoop.common.{
  JobNames,
  JobResult,
  JobSupport,
  MentionInput,
  RejectRecord,
  SettingKeys,
  SourceContext,
  TextNorm,
  WorkBuilder,
  WorkInput
}

/** Configuration, inputs, and output readers for running the real hadoop jobs on LocalJobRunner
  * from the tests/ tree. Every threshold and path is explicit here; production code has no
  * defaults. Outputs go only below `tests/target/adversarial-runs/`.
  */
object MrFixture:
  val Snapshot = "adv-snap"

  lazy val repoRoot: Path =
    Iterator.iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(
          p.resolve("tests/integration/scholarchain/tests/support/MrFixture.scala")
        )
      )
      .getOrElse(throw new IllegalStateException(
        "cannot find the repository root from the test cwd"
      ))

  def tempDir(prefix: String): Path =
    val base = repoRoot.resolve("tests/target/adversarial-runs")
    Files.createDirectories(base)
    Files.createTempDirectory(base, prefix)

  val elements =
    "article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis,www,data"
  val selected = "article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis"
  val families: String =
    "mention-normalized-name,mention-surname-initial,mention-orcid," +
      "work-normalized-title,work-normalized-title-year,work-doi"

  val allJobs: Vector[String] = Vector(
    JobNames.DblpExtract,
    JobNames.SourceNormalize,
    JobNames.IdentifierKeys,
    JobNames.Blocking,
    JobNames.MatchCandidates,
    JobNames.TeamPairs
  )

  /** A fixed, valid core run ID for a named test scenario. */
  def runId(tag: String): String =
    RunId.of(RunManifest(
      SchemaVersions.RunManifest,
      "hadoop",
      s"test-engineer-$tag",
      "sha256:" + "c" * 64,
      None,
      Vector(RunInput(SourceType.Dblp, Snapshot, s"tests/$tag", "sha256:" + "d" * 64)),
      1
    ))

  def settings(
      reducers: Int = 2,
      maxTeam: Int = 50,
      maxBlock: Int = 50,
      maxGroup: Int = 50,
      maxRecordBytes: Int = 65536
  ): Map[String, String] =
    Map(
      SettingKeys.IntermediateCodec -> "org.apache.hadoop.io.compress.DefaultCodec",
      SettingKeys.DblpRecordElements -> elements,
      SettingKeys.DblpSelectedTypes -> selected,
      SettingKeys.DblpMaxRecordBytes -> maxRecordBytes.toString,
      SettingKeys.DblpMaxPrologueBytes -> "65536",
      SettingKeys.MaxTeamSize -> maxTeam.toString,
      SettingKeys.MaxBlockSize -> maxBlock.toString,
      SettingKeys.MaxIdentifierGroupSize -> maxGroup.toString,
      SettingKeys.BlockingFamilies -> families
    ) ++ SourceType.values.filter(_ != SourceType.Scholarchain)
      .map(ds => SettingKeys.snapshot(ds) -> Snapshot) ++
      allJobs.map(j => SettingKeys.reducers(j) -> reducers.toString)

  /** A LocalJobRunner configuration writing below `root/out` with the given settings. */
  def conf(root: Path, tag: String, s: Map[String, String]): Configuration =
    val c = LocalMr.conf()
    s.foreach((k, v) => c.set(k, v))
    c.set(SettingKeys.RunIdKey, runId(tag))
    c.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    c

  def runDir(root: Path, tag: String): Path =
    root.resolve("out").resolve(JobSupport.runSegment(runId(tag)))

  def jobDir(root: Path, tag: String, job: String): Path = runDir(root, tag).resolve(job)

  def write(p: Path, text: String): Path =
    Files.createDirectories(p.getParent)
    Files.writeString(p, text, UTF_8)
    p

  def writeBytes(p: Path, bytes: Array[Byte]): Path =
    Files.createDirectories(p.getParent)
    Files.write(p, bytes)
    p

  /** Writes WorkRecords as curated JSON lines in the partition layout the downstream jobs read. */
  def writeCurated(dir: Path, ds: SourceType, works: Seq[WorkRecord], file: String = "part-r-00000")
      : Path =
    val d = dir.resolve(s"dataset=${ds.wire}/snapshot=$Snapshot")
    write(d.resolve(file), works.map(WireCodec.encode(_)).mkString("", "\n", "\n"))
    dir

  /** Every file below `dir` (relative path with `/` to bytes), excluding checksum side files. */
  def files(dir: Path): Map[String, Array[Byte]] =
    if !Files.exists(dir) then Map.empty
    else
      Files.walk(dir).iterator().asScala.filter(Files.isRegularFile(_))
        .filterNot(_.getFileName.toString.endsWith(".crc"))
        .map(p => dir.relativize(p).toString.replace('\\', '/') -> Files.readAllBytes(p)).toMap

  /** JSON lines of every `part-*` file below `dir/<sub>`, in path order. */
  def lines(dir: Path, sub: String): Vector[String] =
    files(dir.resolve(sub)).toVector.sortBy(_._1)
      .filter(_._1.split('/').last.startsWith("part-"))
      .flatMap((_, b) => new String(b, UTF_8).split("\n").toVector.filter(_.nonEmpty))

  def rejects(dir: Path): Vector[RejectRecord] = lines(dir, "rejects").map(RejectRecord.decode)
  def flags(dir: Path): Vector[RejectRecord] = lines(dir, "flags").map(RejectRecord.decode)

  /** The ten required counters (missing ones as -1, so absence is visible). */
  def required(r: JobResult): Map[String, Long] =
    scholarchain.hadoop.common.Counters.Required
      .map(c => c.toString -> r.counters.getOrElse(c.toString, -1L)).toMap

  def req(
      input: Long,
      accepted: Long,
      rejected: Long,
      conflict: Long = 0,
      pairs: Long = 0,
      duplicate: Long = 0,
      missingKey: Long = 0,
      schema: Long = 0,
      oversizeBlock: Long = 0,
      oversizeTeam: Long = 0
  ): Map[String, Long] =
    Map(
      "INPUT_RECORDS" -> input,
      "ACCEPTED_RECORDS" -> accepted,
      "REJECTED_RECORDS" -> rejected,
      "DUPLICATE_RECORDS" -> duplicate,
      "CONFLICT_RECORDS" -> conflict,
      "OVERSIZE_BLOCKS" -> oversizeBlock,
      "OVERSIZE_AUTHOR_TEAMS" -> oversizeTeam,
      "EMITTED_PAIRS" -> pairs,
      "MISSING_KEY_RECORDS" -> missingKey,
      "SCHEMA_FAILURE_RECORDS" -> schema
    )

  // ------------------------------------------------------------- hand-built works

  val ctxRun: String = runId("hand-built")

  def ctx(ds: SourceType): SourceContext = SourceContext(ds, Snapshot, ctxRun)

  /** A work with the given (raw name, source author ID) authors, built by hadoop's WorkBuilder. */
  def work(
      ds: SourceType,
      workId: String,
      sourceRecordId: String,
      title: String,
      year: Option[Int],
      authors: Seq[(String, Option[String])],
      doi: Option[String] = None,
      externalIds: Map[String, String] = Map.empty
  ): WorkRecord =
    val ms = authors.toVector.map((n, sid) =>
      MentionInput(n, TextNorm.normalize(n), sid, None, Vector.empty, Vector.empty)
    )
    val in = WorkInput(
      workId = workId,
      sourceRecordId = sourceRecordId,
      recordType = Some("article"),
      title = title,
      year = year,
      venueId = None,
      venueName = None,
      doi = doi,
      arxivId = None,
      eeLinks = Vector.empty,
      urls = Vector.empty,
      externalIds = externalIds,
      topicIds = Vector.empty,
      mentions = ms
    )
    WorkBuilder.build(ctx(ds), in, s"<raw $workId>")
      .fold(p => throw IllegalStateException(p.toString), _._1)

  /** A DBLP work `dblp:adv/<key>` whose author source IDs are the names (as DBLP does). */
  def dblpWork(key: String, year: Option[Int], names: String*): WorkRecord =
    work(
      SourceType.Dblp,
      s"dblp:adv/$key",
      s"adv/$key",
      s"Title $key",
      year,
      names.map(n => n -> Some(n))
    )

  /** An S2 work `s2:<id>` with the given authors (no source author IDs). */
  def s2Work(id: String, year: Option[Int], names: String*): WorkRecord =
    work(SourceType.SemanticScholar, s"s2:$id", id, s"Paper $id", year, names.map(_ -> None))
