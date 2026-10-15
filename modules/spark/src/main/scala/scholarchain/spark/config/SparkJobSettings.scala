package scholarchain.spark.config

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.control.NonFatal

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.config.{
  BridgeSettings,
  ConfigError,
  ConfigValues,
  GraphSettings,
  QueryBounds,
  Settings
}
import scholarchain.core.ids.{ContentHash, IdSyntax}
import scholarchain.core.model.YearWindow

/** One benchmark shortest-path query. `source` and `target` are researcher IDs or author mention
  * IDs; a mention ID is resolved to the researcher it is attributed to in this run.
  */
@allowUnknownKeys(false)
final case class PathQuery(queryId: String, source: String, target: String) derives ReadWriter

/** Input locations. Each entry is a file or directory URI (local path, `s3://`, `hdfs://`).
  * Directories are read recursively; files whose names start with `_` or `.` are ignored (Hadoop
  * `_SUCCESS`, `.crc`). `works`, `teams`, `pairs`, and `erDecisions` must be non-empty; the other
  * kinds may be empty when the upstream stage wrote none.
  *
  * @param works
  *   curated WorkRecord JSON lines (`hadoop` dblp-extract and source-normalize `works/`)
  * @param teams
  *   PublicationMentionTeam JSON lines (`hadoop` team-pairs `teams/`)
  * @param pairs
  *   CoauthorPairCandidate JSON lines (`hadoop` team-pairs `pairs/`)
  * @param oversizeTeams
  *   `hadoop-oversize-team-v1` report lines (`hadoop` team-pairs `oversize-teams/`)
  * @param erDecisions
  *   `er-decision-v2` lines (entity-resolution `decisions.jsonl`)
  */
@allowUnknownKeys(false)
final case class InputPaths(
    works: Vector[String],
    teams: Vector[String],
    pairs: Vector[String],
    oversizeTeams: Vector[String],
    venues: Vector[String],
    institutions: Vector[String],
    topics: Vector[String],
    erDecisions: Vector[String]
) derives ReadWriter:
  /** (input kind, path) for every configured input, in a fixed kind order. */
  def all: Vector[(String, String)] =
    Vector(
      "works" -> works,
      "teams" -> teams,
      "pairs" -> pairs,
      "oversize-teams" -> oversizeTeams,
      "venues" -> venues,
      "institutions" -> institutions,
      "topics" -> topics,
      "er-decisions" -> erDecisions
    ).flatMap((k, ps) => ps.map(k -> _))

/** Spark job settings (`spark-job-settings-v1`). Every field is required; nothing is defaulted in
  * code. Graph windows, graph and identity policy versions, bridge parameters, and the maximum path
  * depth are NOT here: they come from the core configuration contract (`graph.*`, `identity.*`,
  * `bridge.*`, `query.max_path_depth`).
  *
  * @param snapshot
  *   snapshot-set label of the inputs, stamped into the provenance of every derived row
  * @param codeVersion
  *   Git commit SHA of the code that runs (recorded in the run manifest)
  * @param attempt
  *   1-based attempt number; a deliberate rerun of identical inputs increments it
  * @param outputRoot
  *   run outputs go to `<outputRoot>/run=<runId with ':' replaced by '_'>/`
  * @param checkpointDir
  *   reliable checkpoint directory for iterative algorithms
  * @param checkpointInterval
  *   reliable checkpoint every N iterations; local checkpoints truncate lineage in between
  * @param representativeWorkLimit
  *   maximum work IDs held inline on an edge or as M_r works; the complete lists are in the edge
  *   support table and the metric-works table
  * @param pathSampleSources
  *   sampled BFS sources per window for the average-path-length and effective-diameter estimate
  * @param pathSampleMaxDepth
  *   BFS depth cap of the path-length estimate
  * @param summaryTopK
  *   top-k coauthors, venues, topics, and members listed in a semantic summary
  */
@allowUnknownKeys(false)
final case class SparkJobSettings(
    settingsVersion: String,
    codeVersion: String,
    attempt: Int,
    snapshot: String,
    inputs: InputPaths,
    outputRoot: String,
    checkpointDir: String,
    shufflePartitions: Int,
    metricVersion: String,
    checkpointInterval: Int,
    maxIdentityIterations: Int,
    maxComponentIterations: Int,
    maxCommunityIterations: Int,
    maxCoreIterations: Int,
    representativeWorkLimit: Int,
    pathQueries: Vector[PathQuery],
    pathSampleSources: Int,
    pathSampleSeed: Long,
    pathSampleMaxDepth: Int,
    summaryTopK: Int
) derives ReadWriter

object SparkJobSettings:
  val Version: String = "spark-job-settings-v1"

  def parse(json: String): Either[Vector[String], SparkJobSettings] =
    try validate(upickle.default.read[SparkJobSettings](json))
    catch case NonFatal(e) => Left(Vector(s"settings: ${Option(e.getMessage).getOrElse("bad")}"))

  def validate(s: SparkJobSettings): Either[Vector[String], SparkJobSettings] =
    val errs = Vector.newBuilder[String]
    def check(ok: Boolean, msg: => String): Unit = if !ok then errs += msg
    def blank(v: String) = v == null || v.trim.isEmpty
    check(s.settingsVersion == Version, s"settingsVersion must be $Version")
    check(!blank(s.codeVersion), "codeVersion is blank")
    check(s.attempt >= 1, "attempt must be >= 1")
    check(!blank(s.snapshot), "snapshot is blank")
    check(!blank(s.outputRoot), "outputRoot is blank")
    check(!blank(s.checkpointDir), "checkpointDir is blank")
    check(IdSyntax.isVersionToken(s.metricVersion), s"malformed metricVersion '${s.metricVersion}'")
    Vector(
      "shufflePartitions" -> s.shufflePartitions,
      "checkpointInterval" -> s.checkpointInterval,
      "maxIdentityIterations" -> s.maxIdentityIterations,
      "maxComponentIterations" -> s.maxComponentIterations,
      "maxCommunityIterations" -> s.maxCommunityIterations,
      "maxCoreIterations" -> s.maxCoreIterations,
      "representativeWorkLimit" -> s.representativeWorkLimit,
      "pathSampleSources" -> s.pathSampleSources,
      "pathSampleMaxDepth" -> s.pathSampleMaxDepth,
      "summaryTopK" -> s.summaryTopK
    ).foreach((k, v) => check(v >= 1, s"$k must be >= 1, got $v"))
    val in = s.inputs
    Vector("works" -> in.works, "teams" -> in.teams, "pairs" -> in.pairs).foreach((k, v) =>
      check(v.nonEmpty, s"inputs.$k must name at least one path")
    )
    check(in.erDecisions.nonEmpty, "inputs.erDecisions must name at least one path")
    in.all.foreach((k, p) => check(!blank(p), s"inputs.$k has a blank path"))
    check(in.all.map(_._2).distinct.size == in.all.size, "an input path is listed twice")
    s.pathQueries.foreach { q =>
      check(IdSyntax.isVersionToken(q.queryId), s"malformed path query ID '${q.queryId}'")
      check(!blank(q.source) && !blank(q.target), s"path query ${q.queryId} has a blank endpoint")
    }
    check(
      s.pathQueries.map(_.queryId).distinct.size == s.pathQueries.size,
      "duplicate path query IDs"
    )
    val es = errs.result()
    if es.isEmpty then Right(s) else Left(es)

/** Bridge measures this module implements. `bridge.algorithm` must name one of them. */
object BridgeAlgorithms:
  val ParticipationCoefficient: String = "participation-coefficient-v1"
  val Supported: Set[String] = Set(ParticipationCoefficient)

  /** Implemented measures that read `bridge.sample_size` and `bridge.random_seed`. None does: the
    * participation coefficient is exact. Only these make the two values part of the logical
    * configuration (and so of the run ID).
    */
  val UsesSampling: Set[String] = Set.empty

/** Everything one run needs: the Spark job settings plus the core-contract sections it reads. */
final case class EffectiveConfig(
    job: SparkJobSettings,
    graph: GraphSettings,
    bridge: BridgeSettings,
    maxPathDepth: Int
):
  /** Windows in a fixed order: by start year, then end year. */
  def windows: Vector[YearWindow] =
    graph.windows.sortBy(w => (w.startYear, w.endYear))

  private def bridgeSampled: Boolean = BridgeAlgorithms.UsesSampling.contains(bridge.algorithm)

  /** Canonical JSON of the LOGICAL configuration (sorted keys): every value that can change an
    * output row. Location and performance settings (EffectiveConfig.OperationalJobKeys) and core
    * values the selected algorithms do not read (`bridge.sample_size`, `bridge.random_seed` for an
    * exact bridge measure) are left out, so changing them alone keeps the run ID; they are recorded
    * in `operationalJson` (run metrics) instead.
    */
  def canonicalJson: String =
    val job = upickle.default.writeJs(this.job).obj
    (EffectiveConfig.OperationalJobKeys ++ EffectiveConfig.ManifestJobKeys).foreach(job.remove)
    val core = ujson.Obj(
      "graph.windows" -> ujson.Arr.from(windows.map(w => ujson.Str(w.key))),
      "graph.policy_version" -> graph.policyVersion,
      "identity.policy_version" -> graph.identityPolicyVersion,
      "bridge.algorithm" -> bridge.algorithm,
      "query.max_path_depth" -> ujson.Num(maxPathDepth.toDouble)
    )
    if bridgeSampled then
      core("bridge.sample_size") = ujson.Num(bridge.sampleSize.toDouble)
      core("bridge.random_seed") = ujson.Str(bridge.randomSeed.toString)
    ujson.write(EffectiveConfig.sortKeys(ujson.Obj("job" -> job, "core" -> core)))

  /** `sha256:<hex>` of canonicalJson; recorded as the run manifest's configDigest. */
  def digest: String = ContentHash.of(canonicalJson)

  /** The settings left out of `canonicalJson`, with their values (recorded in run metrics). */
  def operationalJson: ujson.Obj =
    val job = upickle.default.writeJs(this.job).obj
    val out = ujson.Obj.from(EffectiveConfig.OperationalJobKeys.toVector.sorted.map(k =>
      s"job.$k" -> job(k)
    ))
    if !bridgeSampled then
      out("core.bridge.sample_size") = ujson.Num(bridge.sampleSize.toDouble)
      out("core.bridge.random_seed") = ujson.Str(bridge.randomSeed.toString)
    out

object EffectiveConfig:
  /** Job settings that choose where and how fast a run executes, never what it computes: output
    * location, checkpoint location and cadence, and shuffle partition count (review m5). They are
    * not part of the config digest or the run ID.
    */
  val OperationalJobKeys: Set[String] =
    Set("outputRoot", "checkpointDir", "shufflePartitions", "checkpointInterval")

  /** Job settings that are fields of the run manifest itself (`codeVersion`, `attempt`): they
    * change the run ID there, so they are not repeated in the config digest. This keeps the digest,
    * and the summary source version built from it, independent of the attempt and code version.
    */
  val ManifestJobKeys: Set[String] = Set("codeVersion", "attempt")

  private def sortKeys(v: ujson.Value): ujson.Value = v match
    case o: ujson.Obj =>
      ujson.Obj.from(o.value.toVector.sortBy(_._1).map((k, x) => k -> sortKeys(x)))
    case a: ujson.Arr => ujson.Arr.from(a.value.map(sortKeys))
    case other => other

  /** Reads the core sections this module uses and checks them against what it implements. */
  def of(job: SparkJobSettings, values: ConfigValues): Either[Vector[String], EffectiveConfig] =
    def fmt(es: Vector[ConfigError]) = es.map(_.toString)
    val g = Settings.graph(values).left.map(fmt)
    val b = Settings.bridge(values).left.map(fmt)
    val q = Settings.queryBounds(values).left.map(fmt)
    val errs = Vector(g, b, q).collect { case Left(es) => es }.flatten
    if errs.nonEmpty then Left(errs)
    else
      val (graph, bridge, bounds): (GraphSettings, BridgeSettings, QueryBounds) =
        (g.toOption.get, b.toOption.get, q.toOption.get)
      val more = Vector.newBuilder[String]
      if !BridgeAlgorithms.Supported.contains(bridge.algorithm) then
        more += s"bridge.algorithm '${bridge.algorithm}' is not implemented " +
          s"(supported: ${BridgeAlgorithms.Supported.toVector.sorted.mkString(", ")})"
      if graph.windows.isEmpty then more += "graph.windows: no window given"
      val es = more.result()
      if es.nonEmpty then Left(es)
      else Right(EffectiveConfig(job, graph, bridge, bounds.maxPathDepth))

  def readText(path: String): String =
    new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), UTF_8)
