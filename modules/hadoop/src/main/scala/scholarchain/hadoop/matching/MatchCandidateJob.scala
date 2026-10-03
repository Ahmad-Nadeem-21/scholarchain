package scholarchain.hadoop.matching

import java.nio.charset.StandardCharsets

import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.{FileSplit, TextInputFormat}

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{MatchCandidate, MatchCandidateType, SourceType}
import scholarchain.hadoop.blocking.{Block, BlockingJob, BlockingKeys}
import scholarchain.hadoop.common.*

/** Job 5 mapper. Input: one `hadoop-block-v2` Block per line (the `blocks/` output of the blocking
  * job). Output: `cand\t<candidateId>` → MatchCandidate JSON for every unordered pair of distinct
  * members of the block; `oversize\t<family>\t<key>` → OversizeGroup JSON for a block above
  * `blocking.max-block-size` (not expanded); `reject\t...` → RejectRecord JSON for a line that is
  * not a valid block.
  *
  * A block of k members yields k(k-1)/2 candidates; k is bounded by the cap, so the work per line
  * is bounded. No combiner (see Counters).
  */
class MatchCandidateMapper extends Mapper[LongWritable, Text, Text, Text]:
  private var runId = ""
  private var cap = 0
  private var fileName = ""

  override def setup(ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val conf = ctx.getConfiguration
    Counters.register(ctx)
    runId = CommonSettings.orThrow(CommonSettings.read(conf)).runId
    cap = CommonSettings.orThrow(MatchCandidateJob.cap(conf))
    fileName = InputRoot.locator(conf, ctx.getInputSplit.asInstanceOf[FileSplit].getPath)

  override def map(
      offset: LongWritable,
      value: Text,
      ctx: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    Counters.inc(ctx, Counter.INPUT_RECORDS)
    val line = value.toString
    def reject(msg: String): Unit =
      Emit.problem(
        ctx,
        RejectRecord(
          JobNames.MatchCandidates,
          Disposition.REJECTED,
          ReasonCode.CONTRACT_VALIDATION_FAILED,
          msg,
          SourceType.Scholarchain,
          MatchCandidateJob.UnpartitionedSnapshot,
          runId,
          Some(fileName -> offset.get),
          None,
          line
        ),
        0
      )
    Try(upickle.default.read[Block](line)).toEither match
      case Left(e) => reject(s"not a block: ${e.getMessage}")
      case Right(b) if b.blockSchemaVersion != BlockingKeys.SchemaVersion =>
        reject(s"block schema '${b.blockSchemaVersion}' is not ${BlockingKeys.SchemaVersion}")
      case Right(b) =>
        val members = b.members.distinctBy(_.ref.id)
        val types = members.map(_.ref.memberType).distinct
        if members.size > cap then
          Counters.inc(ctx, Counter.OVERSIZE_BLOCKS)
          Counters.inc(ctx, Counter.OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED, members.size.toLong)
          val report = OversizeGroup.of(
            JobNames.MatchCandidates,
            b.family,
            b.key,
            runId,
            cap,
            members.size.toLong,
            members.map(_.ref.source.wire)
          )
          ctx.write(Keys.of("oversize", b.family, b.key), new Text(upickle.default.write(report)))
        else if types.size != 1 then
          Counters.inc(ctx, Counter.MIXED_MEMBER_TYPE_BLOCKS)
          reject(s"block mixes member types ${types.mkString(", ")}")
        else
          val t =
            if types.head == "work" then MatchCandidateType.WorkWork
            else MatchCandidateType.MentionMention
          val withJson = members.map(m => (m, upickle.default.write(m.context)))
          val built =
            for
              i <- withJson.indices.toVector
              j <- (i + 1) until withJson.size
            yield MatchFeatures.candidate(t, b.family, b.key, runId, withJson(i), withJson(j))
          built.collectFirst { case Left(e) => e } match
            case Some(e) => reject(s"block produced an invalid candidate: $e")
            case None =>
              built.collect { case Right(c) => c }.foreach { c =>
                Counters.inc(ctx, Counter.MATCH_CANDIDATES_GENERATED)
                ctx.write(Keys.of("cand", c.candidateId), new Text(WireCodec.encode(c)))
              }

/** Job 5 reducer. Writes `match-candidates/candidateType=<type>/family=<family>/`,
  * `oversize-blocks/family=<family>/`, and `rejects/`. Identical copies of a candidate (the same
  * block read twice) are written once and counted as duplicates; different contents under one
  * candidate ID are a conflict and are rejected (KeyedRecords).
  */
class MatchCandidateReducer extends Reducer[Text, Text, NullWritable, Text]:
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
    Keys.kind(key) match
      case "cand" =>
        def placement(json: String) =
          val c = upickle.default.read[MatchCandidate](json)
          KeyedRecords.Placement(SourceType.Scholarchain, c.provenance.snapshot, c.candidateId)
        def accept(json: String): Unit =
          val c = upickle.default.read[MatchCandidate](json)
          out.write(
            s"match-candidates/candidateType=${c.candidateType.wire}/family=${c.blockingFamily}",
            json
          )
          Counters.inc(ctx, Counter.ACCEPTED_RECORDS)
          Counters.inc(ctx, Counter.MATCH_CANDIDATES_WRITTEN)
        KeyedRecords.write(
          out,
          ctx,
          JobNames.MatchCandidates,
          runId,
          "match candidate",
          key.toString.drop(5),
          all,
          distinct,
          placement,
          accept
        )
      case "oversize" =>
        distinct.foreach { json =>
          val o = upickle.default.read[OversizeGroup](json)
          out.write(s"oversize-blocks/family=${o.family}", json)
        }
      case "reject" | "flag" => ProblemWriter.writeAll(out, ctx, all)
      case other => throw new IllegalStateException(s"unknown shuffle key kind '$other'")

/** Job 5, `match-candidates`: bounded blocks → MatchCandidate records with mechanical features
  * (MatchFeatures, `hadoop-mc-features-v1`). Candidates only: no score, no decision.
  *
  * Input: `scholarchain.hadoop.input.blocks` (comma-separated directories of Block JSON lines,
  * normally the blocking job's `blocks/`). Cap: `blocking.max-block-size`, shared with blocking.
  */
object MatchCandidateJob:
  val InputKind = "blocks"

  /** Snapshot directory for rejects of lines that are not valid blocks (no snapshot is known). */
  val UnpartitionedSnapshot = "unpartitioned-input"

  def cap(conf: Configuration): Either[Vector[String], Int] =
    val r = SettingsReader(conf)
    val n = BlockingJob.maxBlock(r)
    r.result(n)

  /** Marker file of a match-candidates stage completed without input blocks. */
  val NoBlocksMarker = "_NO_INPUT_BLOCKS.json"

  /** Content of NoBlocksMarker (`hadoop-empty-stage-v1`, owned by hadoop-engineer). Paths are
    * relative to the run directory, so the marker is byte-identical across output roots.
    */
  final case class EmptyStage(
      markerSchemaVersion: String,
      job: String,
      runId: String,
      reason: String,
      missingInput: String,
      detail: String
  ) derives upickle.default.ReadWriter

  object EmptyStage:
    val SchemaVersion = "hadoop-empty-stage-v1"

  /** Records the match-candidates stage as completed with zero results because the blocking job of
    * this run completed without writing any block (every block key was a singleton or oversize; see
    * the blocking counters BLOCK_SINGLETONS and OVERSIZE_BLOCKS). Phase 4 repair-05: the pipeline
    * used to stop here, so team-pairs never ran and every rerun failed the same way.
    *
    * No MapReduce job runs (Hadoop refuses a job with no input path). The output directory gets
    * NoBlocksMarker and then `_SUCCESS`, so a rerun skips the stage like any completed job; a crash
    * between the two leaves a directory without `_SUCCESS`, which the partial-output guard refuses.
    * The result reports the ten required counters (all zero), MATCH_CANDIDATES_GENERATED and
    * MATCH_CANDIDATES_WRITTEN (zero), and EMPTY_INPUT_STAGES = 1.
    */
  def recordNoBlocks(conf: Configuration): JobResult =
    val common = validated(conf, requireInput = false)
    val out = JobSupport.outputDir(common, JobNames.MatchCandidates)
    JobSupport.guard(conf, out) match
      case JobSupport.GuardResult.AlreadyComplete =>
        JobSupport.skipped(JobNames.MatchCandidates, out)
      case JobSupport.GuardResult.Run =>
        val fs = out.getFileSystem(conf)
        val marker = EmptyStage(
          EmptyStage.SchemaVersion,
          JobNames.MatchCandidates,
          common.runId,
          "NO_INPUT_BLOCKS",
          s"${JobNames.Blocking}/blocks",
          "the blocking job of this run completed without writing any block: every block key " +
            "was a singleton or oversize (see blocking counters BLOCK_SINGLETONS, OVERSIZE_BLOCKS)"
        )
        val bytes =
          (upickle.default.write(marker, indent = 2) + "\n").getBytes(StandardCharsets.UTF_8)
        val m = fs.create(new Path(out, NoBlocksMarker), false)
        try m.write(bytes)
        finally m.close()
        fs.create(new Path(out, "_SUCCESS"), false).close()
        val counters =
          Counters.Required.map(_.toString -> 0L).toMap ++ Map(
            Counter.MATCH_CANDIDATES_GENERATED.toString -> 0L,
            Counter.MATCH_CANDIDATES_WRITTEN.toString -> 0L,
            Counter.EMPTY_INPUT_STAGES.toString -> 1L
          )
        JobResult(JobNames.MatchCandidates, out.toString, skipped = false, counters)

  /** Checks every setting of the job and returns the common settings. */
  private def validated(conf: Configuration, requireInput: Boolean): CommonSettings =
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val r = SettingsReader(conf)
    r.posInt(SettingKeys.reducers(JobNames.MatchCandidates))
    if requireInput then r.list(SettingKeys.input(InputKind))
    CommonSettings.orThrow(r.result(()))
    CommonSettings.orThrow(cap(conf))
    common

  def run(conf: Configuration): JobResult =
    val common = validated(conf, requireInput = true)
    val r = SettingsReader(conf)
    val reducers = r.posInt(SettingKeys.reducers(JobNames.MatchCandidates))
    val inputs = r.list(SettingKeys.input(InputKind))
    val out = JobSupport.outputDir(common, JobNames.MatchCandidates)
    JobSupport.guard(conf, out) match
      case JobSupport.GuardResult.AlreadyComplete =>
        JobSupport.skipped(JobNames.MatchCandidates, out)
      case JobSupport.GuardResult.Run =>
        val job = JobSupport.newJob(conf, JobNames.MatchCandidates, common, reducers, out)
        job.getConfiguration.set(JobNames.Key, JobNames.MatchCandidates)
        job.setInputFormatClass(classOf[TextInputFormat])
        JobSupport.addInputs(job, inputs)
        job.setMapperClass(classOf[MatchCandidateMapper])
        job.setReducerClass(classOf[MatchCandidateReducer])
        JobSupport.run(job, JobNames.MatchCandidates, out)
