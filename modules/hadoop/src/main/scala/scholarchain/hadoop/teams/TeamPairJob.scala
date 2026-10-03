package scholarchain.hadoop.teams

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileSplit, TextInputFormat}

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  CoauthorPairCandidate,
  PublicationMentionTeam,
  SourceType,
  WorkRecord
}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*

/** Recovers the dataset and snapshot of a curated file from its partition directories
  * (`.../dataset=<d>/snapshot=<s>/part-r-NNNNN`), for reject records about undecodable lines.
  */
object Partitions:
  def of(path: Path): (SourceType, String) =
    val snap = Option(path.getParent).map(_.getName).filter(_.startsWith("snapshot="))
    val ds = Option(path.getParent).flatMap(p => Option(p.getParent)).map(_.getName)
      .filter(_.startsWith("dataset="))
    (
      ds.flatMap(d => SourceType.parse(d.stripPrefix("dataset=")).toOption)
        .getOrElse(SourceType.Scholarchain),
      snap.map(_.stripPrefix("snapshot=")).getOrElse("unpartitioned-input")
    )

/** Reads curated WorkRecord JSON lines and decodes them through the core codec (which validates). A
  * line that does not decode is rejected with CONTRACT_VALIDATION_FAILED.
  */
abstract class WorkLinesMapper extends Mapper[LongWritable, Text, Text, Text]:
  protected var runId = ""
  protected var jobName = ""
  private var fileName = ""
  private var partition: (SourceType, String) = (SourceType.Scholarchain, "")

  override def setup(ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val conf = ctx.getConfiguration
    Counters.register(ctx)
    runId = CommonSettings.orThrow(CommonSettings.read(conf)).runId
    jobName = conf.get(JobNames.Key)
    val path = ctx.getInputSplit.asInstanceOf[FileSplit].getPath
    fileName = InputRoot.locator(conf, path)
    partition = Partitions.of(path)

  protected def onWork(w: WorkRecord, ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit

  override def map(
      offset: LongWritable,
      value: Text,
      ctx: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    Counters.inc(ctx, Counter.INPUT_RECORDS)
    val line = value.toString
    WireCodec.decode[WorkRecord](line) match
      case Right(w) => onWork(w, ctx)
      case Left(es) =>
        Emit.problem(
          ctx,
          RejectRecord(
            jobName,
            Disposition.REJECTED,
            ReasonCode.CONTRACT_VALIDATION_FAILED,
            es.map(_.toString).mkString("; "),
            partition._1,
            partition._2,
            runId,
            Some(fileName -> offset.get),
            None,
            line
          ),
          0
        )

/** Job 6 mapper. Output: `team\t<workId>` → PublicationMentionTeam JSON (every work with at least
  * one author mention); `pair\t<mentionA>\t<mentionB>` → CoauthorPairCandidate JSON (every pair,
  * including `sameSourceAuthor` pairs); `oversize\t<workId>` → OversizeTeam JSON.
  */
class TeamPairMapper extends WorkLinesMapper:
  private var maxTeamSize = 0

  override def setup(ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    super.setup(ctx)
    maxTeamSize = CommonSettings.orThrow(TeamPairJob.maxTeam(ctx.getConfiguration))

  protected def onWork(w: WorkRecord, ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val n = w.authors.size
    if n == 0 then Counters.inc(ctx, Counter.TEAMS_NO_AUTHOR)
    if n == 1 then Counters.inc(ctx, Counter.TEAMS_SINGLE_AUTHOR)
    PairExpansion.team(w, runId).foreach(t =>
      ctx.write(Keys.of("team", t.workId), new Text(WireCodec.encode(t)))
    )
    PairExpansion.expand(w, runId, maxTeamSize) match
      case Left(over) =>
        Counters.inc(ctx, Counter.OVERSIZE_AUTHOR_TEAMS)
        Counters.inc(ctx, Counter.OVERSIZE_TEAM_PAIRS_NOT_EXPANDED, over.pairsNotExpanded)
        ctx.write(Keys.of("oversize", w.workId), new Text(upickle.default.write(over)))
      case Right(pairs) =>
        Counters.inc(ctx, Counter.EMITTED_PAIRS, pairs.size.toLong)
        pairs.foreach { p =>
          if p.sameSourceAuthor then Counters.inc(ctx, Counter.PAIRS_SAME_SOURCE_AUTHOR)
          ctx.write(Keys.of("pair", p.mentionA, p.mentionB), new Text(WireCodec.encode(p)))
        }

/** Job 6 reducer. Writes `teams/`, `pairs/`, `oversize-teams/`, `rejects/` (partitioned by dataset
  * and snapshot). Identical copies of one team or pair (the same work read twice) are written once
  * and counted as duplicates; different contents under one key are a conflict and are rejected
  * (KeyedRecords).
  */
class TeamPairReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var out: JsonOutputs = null
  private var runId = ""

  override def setup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out = JsonOutputs(ctx)
    Counters.register(ctx)
    runId = ctx.getConfiguration.get(SettingKeys.RunIdKey)

  override def cleanup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit = out.close()

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      ctx: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val all = values.asScala.map(_.toString).toVector
    val distinct = all.distinct.sorted
    val id = key.toString.drop(Keys.kind(key).length + 1)
    Keys.kind(key) match
      case "pair" =>
        def placement(json: String) =
          val p = upickle.default.read[CoauthorPairCandidate](json)
          KeyedRecords.Placement(
            p.provenance.sourceDataset,
            p.provenance.snapshot,
            p.provenance.sourceRecordId
          )
        def accept(json: String): Unit =
          val p = placement(json)
          out.write(OutputDirs.of("pairs", p.dataset, p.snapshot), json)
          Counters.inc(ctx, Counter.PAIRS_WRITTEN)
          Counters.inc(ctx, Counter.ACCEPTED_RECORDS)
        KeyedRecords.write(
          out,
          ctx,
          JobNames.TeamPairs,
          runId,
          "pair key",
          id,
          all,
          distinct,
          placement,
          accept
        )
      case "team" =>
        def placement(json: String) =
          val t = upickle.default.read[PublicationMentionTeam](json)
          KeyedRecords.Placement(
            t.provenance.sourceDataset,
            t.provenance.snapshot,
            t.provenance.sourceRecordId
          )
        def accept(json: String): Unit =
          val p = placement(json)
          out.write(OutputDirs.of("teams", p.dataset, p.snapshot), json)
          Counters.inc(ctx, Counter.TEAMS_WRITTEN)
        KeyedRecords.write(
          out,
          ctx,
          JobNames.TeamPairs,
          runId,
          "team of work",
          id,
          all,
          distinct,
          placement,
          accept
        )
      case "oversize" =>
        distinct.foreach { json =>
          val o = upickle.default.read[OversizeTeam](json)
          out.write(OutputDirs.of("oversize-teams", o.source, o.snapshot), json)
        }
      case "reject" | "flag" => ProblemWriter.writeAll(out, ctx, all)
      case other => throw new IllegalStateException(s"unknown shuffle key kind '$other'")

/** Job 6, `team-pairs`: curated works → publication mention teams, coauthor pair candidates, and
  * oversize-team reports.
  *
  * Input: `scholarchain.hadoop.input.curated-works` (comma-separated directories of WorkRecord JSON
  * lines, normally the `works/` outputs of dblp-extract and source-normalize).
  */
object TeamPairJob:
  val InputKind = "curated-works"

  def maxTeam(conf: Configuration): Either[Vector[String], Int] =
    val r = SettingsReader(conf)
    val n = r.posInt(SettingKeys.MaxTeamSize)
    r.check(n == 0 || n >= 2, s"${SettingKeys.MaxTeamSize}: must be at least 2, got $n")
    r.result(n)

  def run(conf: Configuration): JobResult =
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val r = SettingsReader(conf)
    val reducers = r.posInt(SettingKeys.reducers(JobNames.TeamPairs))
    val inputs = r.list(SettingKeys.input(InputKind))
    CommonSettings.orThrow(r.result(()))
    CommonSettings.orThrow(maxTeam(conf))
    val out = JobSupport.outputDir(common, JobNames.TeamPairs)
    JobSupport.guard(conf, out) match
      case JobSupport.GuardResult.AlreadyComplete => JobSupport.skipped(JobNames.TeamPairs, out)
      case JobSupport.GuardResult.Run =>
        val job = JobSupport.newJob(conf, JobNames.TeamPairs, common, reducers, out)
        job.getConfiguration.set(JobNames.Key, JobNames.TeamPairs)
        job.setInputFormatClass(classOf[TextInputFormat])
        JobSupport.addInputs(job, inputs)
        job.setMapperClass(classOf[TeamPairMapper])
        job.setReducerClass(classOf[TeamPairReducer])
        JobSupport.run(job, JobNames.TeamPairs, out)
