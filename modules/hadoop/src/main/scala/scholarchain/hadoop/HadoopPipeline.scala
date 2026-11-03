package scholarchain.hadoop

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.util.{Tool, ToolRunner}

import scholarchain.core.config.ConfigText
import scholarchain.hadoop.blocking.BlockingJob
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.ids.IdentifierKeysJob
import scholarchain.hadoop.matching.MatchCandidateJob
import scholarchain.hadoop.sources.SourceNormalizeJob
import scholarchain.hadoop.teams.TeamPairJob

/** The Hadoop stage's job graph.
  *
  * {{{
  *   dblp-extract ─────┐ works/ ┌─> identifier-keys   (exact DOI / arXiv / DBLP / OpenAlex / S2 /
  *                     │        │                     ORCID groups)
  *                     ├───────>├─> blocking ──blocks/──> match-candidates (MatchCandidate records)
  *   source-normalize ─┘        └─> team-pairs        (mention teams, coauthor pair candidates,
  *                                                     oversize teams)
  * }}}
  *
  * The first two jobs are independent; identifier-keys, blocking, and team-pairs read the `works/`
  * outputs of the first two; match-candidates reads the `blocks/` output of blocking. Every job
  * reads its settings from the Configuration (`-D` options); see SettingKeys and the module README.
  * Running the pipeline twice with the same run ID skips completed jobs (see JobSupport.guard).
  */
object HadoopPipeline:
  val Stages: Vector[String] = Vector(
    JobNames.DblpExtract,
    JobNames.SourceNormalize,
    JobNames.IdentifierKeys,
    JobNames.Blocking,
    JobNames.MatchCandidates,
    JobNames.TeamPairs
  )

  /** Sets `key` to the given output directories of this run unless the caller set it. */
  private def defaultInput(
      conf: Configuration,
      target: Configuration,
      key: String,
      dirs: Vector[Path]
  ): Unit =
    if Option(conf.get(key)).forall(_.trim.isEmpty) then
      target.set(key, JobSupport.existing(conf, dirs).map(_.toString).mkString(","))

  /** Runs the named stages in graph order and returns their results. */
  def run(conf: Configuration, stages: Vector[String]): Vector[JobResult] =
    val unknown = stages.filterNot(Stages.contains)
    // CLI arguments are untrusted text: escaped, so a line feed cannot forge a log line (R-H3).
    require(
      unknown.isEmpty,
      s"unknown stages: ${unknown.map(ConfigText.escape).mkString(", ")}; " +
        s"valid stages: ${Stages.mkString(", ")}"
    )
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    // Before any job is skipped or started: the run directory must have been written from these
    // inputs (or be new). Phase 4 repair-05, see RunInputs.
    RunInputs.checkOrWrite(conf, common, Stages)
    def selected(jobs: Vector[(String, () => JobResult)]) =
      jobs.collect { case (n, f) if stages.contains(n) => f() }
    val first = selected(Vector(
      JobNames.DblpExtract -> (() => DblpExtractJob.run(conf)),
      JobNames.SourceNormalize -> (() => SourceNormalizeJob.run(conf))
    ))
    // Downstream jobs read this run's outputs unless the caller named their input explicitly.
    val downstream = new Configuration(conf)
    defaultInput(
      conf,
      downstream,
      SettingKeys.input(TeamPairJob.InputKind),
      Vector(JobNames.DblpExtract, JobNames.SourceNormalize)
        .map(j => new Path(JobSupport.outputDir(common, j), "works"))
    )
    val second = selected(Vector(
      JobNames.IdentifierKeys -> (() => IdentifierKeysJob.run(downstream)),
      JobNames.Blocking -> (() => BlockingJob.run(downstream))
    ))
    val third = selected(Vector(
      JobNames.MatchCandidates -> (() => matchCandidates(conf, downstream, common)),
      JobNames.TeamPairs -> (() => TeamPairJob.run(downstream))
    ))
    first ++ second ++ third

  /** Runs match-candidates on this run's `blocking/blocks/` unless the caller named the input.
    *
    * The blocks directory exists only after blocking has written at least one block. When blocking
    * completed (`_SUCCESS`) without writing one, the stage is recorded as a zero-result stage
    * (MatchCandidateJob.recordNoBlocks) and the pipeline goes on to team-pairs (Phase 4 repair-05).
    * When blocking has not completed, there is nothing to decide from, and the stage fails.
    */
  private def matchCandidates(
      conf: Configuration,
      downstream: Configuration,
      common: CommonSettings
  ): JobResult =
    val key = SettingKeys.input(MatchCandidateJob.InputKind)
    if Option(conf.get(key)).exists(_.trim.nonEmpty) then MatchCandidateJob.run(downstream)
    else
      val blocking = JobSupport.outputDir(common, JobNames.Blocking)
      val blocks = new Path(blocking, "blocks")
      val fs = blocking.getFileSystem(conf)
      if fs.exists(blocks) then
        downstream.set(key, blocks.toString)
        MatchCandidateJob.run(downstream)
      else if fs.exists(new Path(blocking, "_SUCCESS")) then
        MatchCandidateJob.recordNoBlocks(downstream)
      else
        throw new IllegalStateException(
          s"${JobNames.MatchCandidates}: the ${JobNames.Blocking} job of this run has not " +
            s"completed ($blocking has no _SUCCESS); run the ${JobNames.Blocking} stage first or " +
            s"set $key"
        )

  def report(results: Vector[JobResult]): String =
    ujson.write(
      ujson.Arr.from(results.map { r =>
        ujson.Obj(
          "job" -> r.jobName,
          "outputDir" -> r.outputDir,
          "skipped" -> r.skipped,
          "counters" -> ujson.Obj.from(r.counters.toVector.sortBy(_._1).map((k, v) =>
            k -> ujson.Num(v.toDouble)
          ))
        )
      }),
      indent = 2
    )

  def main(args: Array[String]): Unit =
    System.exit(ToolRunner.run(new Configuration(), new HadoopPipelineTool, args))

/** `hadoop jar scholarchain-hadoop.jar scholarchain.hadoop.HadoopPipeline -D key=value ... [stage
  * ...]`. With no stage names, all stages run.
  */
class HadoopPipelineTool extends Configured with Tool:
  override def run(args: Array[String]): Int =
    val stages = if args.isEmpty then HadoopPipeline.Stages else args.toVector
    val results = HadoopPipeline.run(getConf, stages)
    println(HadoopPipeline.report(results))
    0
