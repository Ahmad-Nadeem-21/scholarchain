package scholarchain.spark.config

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.control.NonFatal

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.config.{
  BridgeSettings,
  ConfigContract,
  ConfigError,
  ConfigValues,
  GraphSettings,
  QueryBounds,
  Settings
}
import scholarchain.core.ids.{ContentHash, IdSyntax, SnapshotLabel}
import scholarchain.core.model.{RunScope, YearWindow}
import scholarchain.spark.pipeline.SemanticCap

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

/** Spark job settings (`spark-job-settings-v2`). Every field is required except the optional Phase
  * 15 fields at the end of the constructor (`maxSummariesPerType`, `knownNeighbourCount`,
  * `emitRunStats`, the `export*` part-size settings, `writeRunPointer`), each of which has an
  * explicit default documented below and is omitted when written at that default. Graph windows,
  * graph and identity policy versions, bridge parameters, and the maximum path depth are NOT here:
  * they come from the core configuration contract (`graph.*`, `identity.*`, `bridge.*`,
  * `query.max_path_depth`).
  *
  * v2 (Phase 7, Phase 6 backlog NIT-3) adds the required limits `maxPathQueries` and
  * `maxInputFiles`; a v1 file lacks them and is refused.
  *
  * @param snapshot
  *   snapshot label of the inputs, stamped into the provenance of every derived row. It must be a
  *   plain core SnapshotLabel (`SnapshotLabel.parse`, D-12 item 3): ASCII letters, digits, `.`,
  *   `_`, `-`, starting with a letter or digit, 1 to 64 characters; a `+` set label is refused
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
  * @param maxPathQueries
  *   most `pathQueries` entries a run accepts, in [1, SparkJobSettings.MaxPathQueriesCeiling]. More
  *   queries is a configuration error (exit 2) before any input is read. It bounds the driver-side
  *   path results in run metrics (queries x windows rows, windows capped by core
  *   `graph.max_windows`) and the broadcast query table.
  * @param maxInputFiles
  *   most input files a run accepts, counted over every configured input path together (per run),
  *   in [1, SparkJobSettings.MaxInputFilesCeiling]. Listing stops at the first file past the limit,
  *   which is a configuration error (exit 2) before any output is written. It is the hard bound of
  *   the driver-side file list and of the (path, hash) pairs InputDigests collects.
  * @param maxSummariesPerType
  *   OPTIONAL (Phase 15, decision 7). Deterministic per-document-type cap of the semantic summaries
  *   written to `semantic/summaries` (the table the vector loader embeds): document type -> most
  *   documents of that type, each in [1, SparkJobSettings.MaxSummariesPerTypeCeiling]. Keys must be
  *   in SemanticCap.DocumentTypes; a type with no entry is not capped; the default (empty map, the
  *   key omitted) caps nothing and leaves every output byte-identical to a run without the field.
  *   The selection rule, which keeps the kept documents connected, is SemanticCap.Rule. Part of the
  *   logical configuration (it changes output rows) only when non-empty.
  * @param knownNeighbourCount
  *   OPTIONAL (Phase 15, M3). How many researchers `run/known-neighbours.json` lists (the top
  *   ranked by SemanticCap's researcher order), in [0, SparkJobSettings.KnownNeighbourCeiling]. 0
  *   (the default, key omitted) writes no file. Operational: it adds a file and changes no table
  *   row.
  * @param emitRunStats
  *   OPTIONAL (Phase 15, M1/M9). true writes `run/run-stats.json` (graph counts, summary counts
  *   before and after the cap, stage durations). false (the default, key omitted) writes nothing
  *   new. Operational: it adds a file and changes no table row.
  * @param exportMaxRecordsPerFile
  *   OPTIONAL (Phase 15, storage request). Most rows in one exported Parquet part file (Spark
  *   writer option `maxRecordsPerFile`), in [0, SparkJobSettings.MaxRecordsPerFileCeiling]. 0 (the
  *   default, key omitted) leaves Spark's default (unlimited). The loaders decode a part file
  *   whole, so this bounds part size: size is about rows x compressed row bytes, which depends on
  *   the table; calibrate it from `run/run-stats.json` (`exportParts`). Operational: same rows.
  * @param exportPartTargetBytes
  *   OPTIONAL. Advisory target for the largest part file of a table (compressed bytes), in [0,
  *   SparkJobSettings.PartBytesCeiling]; 0 (default) is unchecked. Tables over it are counted in
  *   the counter `export.parts_over_target`. Recommended 16777216 (16 MiB).
  * @param writeRunPointer
  *   OPTIONAL (Phase 15). true writes a run pointer file at a path derived only from settings (see
  *   SparkAnalytics.pointerPath) when the run is COMPLETE or ALREADY_COMPLETE. Default false (key
  *   omitted): nothing is written outside the run directory. Operational.
  * @param exportPartHardBytes
  *   OPTIONAL. Hard ceiling for the largest part file of a table, in [0, PartBytesCeiling]; 0
  *   (default) is unchecked. A table over it is the invariant `export_part_over_hard_ceiling`: the
  *   run is not loadable. Must be >= the target when both are set. Recommended 67108864 (64 MiB).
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
    summaryTopK: Int,
    maxPathQueries: Int,
    maxInputFiles: Int,
    maxSummariesPerType: Map[String, Int] = Map.empty,
    knownNeighbourCount: Int = 0,
    emitRunStats: Boolean = false,
    exportMaxRecordsPerFile: Int = 0,
    exportPartTargetBytes: Long = 0L,
    exportPartHardBytes: Long = 0L,
    writeRunPointer: Boolean = false
) derives ReadWriter

object SparkJobSettings:
  val Version: String = "spark-job-settings-v2"

  /** Contract ceiling for `summaryTopK` (Phase 15 driver-safety bound). It bounds the rows the
    * known-neighbour file collects to the driver: at most `KnownNeighbourCeiling` x windows (core
    * `graph.max_windows`) x this value, for each of coauthors and topics. The largest value in any
    * committed template or fixture is 5 (scripts/spark-settings-template.json).
    */
  val SummaryTopKCeiling: Int = 100

  /** Contract ceiling for one `maxSummariesPerType` entry. */
  val MaxSummariesPerTypeCeiling: Int = 1000000

  /** Contract ceiling for `knownNeighbourCount` (the file is assembled on the driver from a bounded
    * aggregate: at most this many researchers times the configured windows).
    */
  val KnownNeighbourCeiling: Int = 200

  /** Ceiling of knownNeighbourCount x configured windows x summaryTopK, checked in
    * EffectiveConfig.of (where the window config is known). Each of the two known-neighbour
    * collects holds at most this many rows. The S1 template (10 x 3 x 5 = 150) and every committed
    * fixture are far below it.
    */
  val KnownNeighbourRowCeiling: Long = 100000L

  /** Contract ceiling for `exportMaxRecordsPerFile`. */
  val MaxRecordsPerFileCeiling: Int = 1000000000

  /** Contract ceiling for the two part-size byte settings (1 TiB). */
  val PartBytesCeiling: Long = 1L << 40

  /** Contract ceiling for `maxPathQueries` itself (the configurable limit must lie in [1, this]).
    * With core `graph.max_windows` at its own ceiling (1024) the run-metrics path results stay
    * below about one million small rows.
    */
  val MaxPathQueriesCeiling: Int = 1000

  /** Contract ceiling for `maxInputFiles` itself (the configurable limit must lie in [1, this]).
    * One (path, SHA-256) pair is a few hundred bytes, so the driver holds at most tens of MB.
    */
  val MaxInputFilesCeiling: Int = 100000

  /** Every settings key (top level, `inputs.*`, `pathQueries[*].*`). Only a name in this set is
    * ever printed from a decoder failure, so no input text can reach an error message.
    */
  val KnownKeys: Set[String] =
    Set(
      "settingsVersion",
      "codeVersion",
      "attempt",
      "snapshot",
      "inputs",
      "outputRoot",
      "checkpointDir",
      "shufflePartitions",
      "metricVersion",
      "checkpointInterval",
      "maxIdentityIterations",
      "maxComponentIterations",
      "maxCommunityIterations",
      "maxCoreIterations",
      "representativeWorkLimit",
      "pathQueries",
      "pathSampleSources",
      "pathSampleSeed",
      "pathSampleMaxDepth",
      "summaryTopK",
      "maxPathQueries",
      "maxInputFiles",
      "maxSummariesPerType",
      "knownNeighbourCount",
      "emitRunStats",
      "exportMaxRecordsPerFile",
      "exportPartTargetBytes",
      "exportPartHardBytes",
      "writeRunPointer",
      "works",
      "teams",
      "pairs",
      "oversizeTeams",
      "venues",
      "institutions",
      "topics",
      "erDecisions",
      "queryId",
      "source",
      "target"
    )

  private val MissingKeys = """missing keys in dictionary: (.*?)(?: at index \d+)?$""".r
  private val PathSegment = """\['([A-Za-z]+)'\]|\[(\d+)\]""".r

  /** Describe a decoder failure from structured parts only: the missing-key list of upickle's
    * fixed-format message (each name filtered through [[KnownKeys]]) or the JSON path of the
    * failure (known keys and list positions only). The decoder's free text, which can carry input,
    * is never printed. Falls back to a generic message naming only the exception class.
    */
  private def describe(e: Throwable): String =
    def chain(t: Throwable, n: Int): List[Throwable] =
      if t == null || n > 8 then Nil else t :: chain(t.getCause, n + 1)
    val all = chain(e, 0)
    val missing = all.iterator.flatMap { t =>
      Option(t.getMessage).flatMap(m => MissingKeys.findFirstMatchIn(m.takeWhile(_ != '\n')))
    }.nextOption().map(_.group(1).split(", ").toVector.map(_.trim).filter(KnownKeys.contains))
    missing match
      case Some(ks) if ks.nonEmpty =>
        ks.map(k => s"settings: required field $k is missing").mkString("; ")
      case _ =>
        val path = all.iterator.flatMap {
          case t: upickle.core.TraceVisitor.TraceException => Some(t.jsonPath)
          case _ => None
        }.nextOption()
        path.map(p => PathSegment.findAllMatchIn(p).toVector) match
          case Some(segs)
              if segs.nonEmpty && segs.forall(s =>
                s.group(2) != null || KnownKeys.contains(s.group(1))
              ) =>
            val rendered = segs.map(s =>
              if s.group(2) != null then s"[${s.group(2)}]" else "." + s.group(1)
            ).mkString
            s"settings$rendered: wrong type or malformed value"
          case _ =>
            s"settings: not a valid settings document (${e.getClass.getSimpleName})"

  def parse(json: String): Either[Vector[String], SparkJobSettings] =
    try validate(upickle.default.read[SparkJobSettings](json, trace = true))
    catch
      case NonFatal(e) => Left(Vector(describe(e)))

  def validate(s: SparkJobSettings): Either[Vector[String], SparkJobSettings] =
    val errs = Vector.newBuilder[String]
    def check(ok: Boolean, msg: => String): Unit = if !ok then errs += msg
    def blank(v: String) = v == null || v.trim.isEmpty
    check(s.settingsVersion == Version, s"settingsVersion must be $Version")
    check(!blank(s.codeVersion), "codeVersion is blank")
    check(s.attempt >= 1, "attempt must be >= 1")
    // D-12 item 3 (Q2): the one shared core rule. The message escapes the value (D-09 m2).
    SnapshotLabel.parse(s.snapshot).left.foreach(e => errs += s"snapshot: $e")
    check(!blank(s.outputRoot), "outputRoot is blank")
    check(!blank(s.checkpointDir), "checkpointDir is blank")
    check(
      IdSyntax.isVersionToken(s.metricVersion),
      "metricVersion is malformed (not a version token)"
    )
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
      "summaryTopK" -> s.summaryTopK,
      "maxPathQueries" -> s.maxPathQueries,
      "maxInputFiles" -> s.maxInputFiles
    ).foreach((k, v) => check(v >= 1, s"$k must be >= 1, got $v"))
    check(
      s.summaryTopK <= SummaryTopKCeiling,
      s"summaryTopK must be at most $SummaryTopKCeiling, got ${s.summaryTopK}"
    )
    check(
      s.maxPathQueries <= MaxPathQueriesCeiling,
      s"maxPathQueries must be at most $MaxPathQueriesCeiling, got ${s.maxPathQueries}"
    )
    check(
      s.maxInputFiles <= MaxInputFilesCeiling,
      s"maxInputFiles must be at most $MaxInputFilesCeiling, got ${s.maxInputFiles}"
    )
    s.maxSummariesPerType.toVector.sortBy(_._1).foreach { (t, n) =>
      check(
        SemanticCap.DocumentTypes.contains(t),
        s"maxSummariesPerType has an unknown document type " +
          s"(known: ${SemanticCap.DocumentTypes.mkString(", ")})"
      )
      check(
        n >= 1 && n <= MaxSummariesPerTypeCeiling,
        s"maxSummariesPerType entries must be in [1, $MaxSummariesPerTypeCeiling]"
      )
    }
    check(
      s.knownNeighbourCount >= 0 && s.knownNeighbourCount <= KnownNeighbourCeiling,
      s"knownNeighbourCount must be in [0, $KnownNeighbourCeiling], got ${s.knownNeighbourCount}"
    )
    check(
      s.exportMaxRecordsPerFile >= 0 && s.exportMaxRecordsPerFile <= MaxRecordsPerFileCeiling,
      s"exportMaxRecordsPerFile must be in [0, $MaxRecordsPerFileCeiling], got " +
        s.exportMaxRecordsPerFile
    )
    Vector(
      "exportPartTargetBytes" -> s.exportPartTargetBytes,
      "exportPartHardBytes" -> s.exportPartHardBytes
    ).foreach((k, v) =>
      check(v >= 0 && v <= PartBytesCeiling, s"$k must be in [0, $PartBytesCeiling], got $v")
    )
    check(
      s.exportPartTargetBytes == 0 || s.exportPartHardBytes == 0 ||
        s.exportPartTargetBytes <= s.exportPartHardBytes,
      "exportPartTargetBytes must not exceed exportPartHardBytes"
    )
    val in = s.inputs
    Vector("works" -> in.works, "teams" -> in.teams, "pairs" -> in.pairs).foreach((k, v) =>
      check(v.nonEmpty, s"inputs.$k must name at least one path")
    )
    check(in.erDecisions.nonEmpty, "inputs.erDecisions must name at least one path")
    in.all.foreach((k, p) => check(!blank(p), s"inputs.$k has a blank path"))
    check(in.all.map(_._2).distinct.size == in.all.size, "an input path is listed twice")
    // Like core graph.max_windows: an over-limit list is reported once, without checking (and
    // echoing) every entry.
    val limitOk = s.maxPathQueries >= 1 && s.maxPathQueries <= MaxPathQueriesCeiling
    val overLimit = limitOk && s.pathQueries.size > s.maxPathQueries
    check(
      !overLimit,
      s"pathQueries: ${s.pathQueries.size} queries exceed maxPathQueries = ${s.maxPathQueries}"
    )
    if !overLimit then
      s.pathQueries.zipWithIndex.foreach { (q, i) =>
        check(
          IdSyntax.isVersionToken(q.queryId),
          s"pathQueries[$i].queryId is malformed (not a version token)"
        )
        check(
          !blank(q.source) && !blank(q.target),
          s"pathQueries[$i] has a blank source or target"
        )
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

/** Everything one run needs: the Spark job settings plus the core-contract sections it reads.
  *
  * @param runScope
  *   core `run.scope` (D-04 m2): `bounded` or `full`. Read once at job start by EffectiveConfig.of
  *   (never defaulted here); emitted in all four load manifests (D-05), the DynamoDB run record,
  *   and run metrics. It is part of the run identity (`digest`, hence the run ID and the output
  *   directory), so a bounded and a full run of the same inputs never share a run ID or a run
  *   directory. It is NOT part of `summaryConfigDigest`, so it never reaches `sourceVersion` or
  *   `summaryId` (D-02).
  */
final case class EffectiveConfig(
    job: SparkJobSettings,
    graph: GraphSettings,
    bridge: BridgeSettings,
    maxPathDepth: Int,
    runScope: RunScope
):
  /** Windows in a fixed order: by start year, then end year. */
  def windows: Vector[YearWindow] =
    graph.windows.sortBy(w => (w.startYear, w.endYear))

  private def bridgeSampled: Boolean = BridgeAlgorithms.UsesSampling.contains(bridge.algorithm)

  /** Canonical JSON of the LOGICAL configuration that identifies a run (sorted keys): every value
    * that can change an output row, plus the run scope (`core.run.scope`, see
    * EffectiveConfig.RunScopeKey). Output location and performance settings
    * (EffectiveConfig.OperationalJobKeys) and core values the selected algorithms do not read
    * (`bridge.sample_size`, `bridge.random_seed` for an exact bridge measure) are left out, so
    * changing them alone keeps the run ID; they are recorded in `operationalJson` (run metrics)
    * instead. The configured input paths (`job.inputs`) and the snapshot label (`job.snapshot`) ARE
    * included, so moving the same input bytes to another location changes this digest, the run ID
    * and the summary source version (not summaryId, D-02). Content-only identity is an open backlog
    * decision before Phase 12 (Phase 7 decisions.md D-14 item 2).
    */
  def canonicalJson: String =
    val o = logicalObj
    o("core")(EffectiveConfig.RunScopeKey) = ujson.Str(runScope.wire)
    ujson.write(EffectiveConfig.sortKeys(o))

  /** `sha256:<hex>` of canonicalJson; recorded as the run manifest's configDigest, so it is part of
    * the run ID. It includes the run scope.
    */
  def digest: String = ContentHash.of(canonicalJson)

  /** Canonical JSON of the logical configuration WITHOUT the run scope: the configuration part of
    * the summary source version (InputDigests.summarySourceVersion). It is canonicalJson minus
    * `core.run.scope`. Same construction as the Phase 6 canonical JSON; the value differs from a
    * Phase 6 build only by `job.settingsVersion` (now `spark-job-settings-v2`), because the new
    * limits are operational keys. Like canonicalJson it includes the configured input paths
    * (`job.inputs`), so it changes when the inputs move (D-14 item 2).
    */
  def summaryConfigJson: String = ujson.write(EffectiveConfig.sortKeys(logicalObj))

  /** `sha256:<hex>` of summaryConfigJson. The run scope never changes it (D-02: run metadata does
    * not enter `sourceVersion` or `summaryId`).
    */
  def summaryConfigDigest: String = ContentHash.of(summaryConfigJson)

  /** The logical settings that can change a computed row, plus the configured input paths
    * (`job.inputs`, D-14 item 2); unsorted and without the run scope.
    */
  private def logicalObj: ujson.Obj =
    val job = upickle.default.writeJs(this.job).obj
    (EffectiveConfig.OperationalJobKeys ++ EffectiveConfig.OptionalOperationalJobKeys ++
      EffectiveConfig.ManifestJobKeys).foreach(job.remove)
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
    ujson.Obj("job" -> job, "core" -> core)

  /** The settings left out of `canonicalJson`, with their values (recorded in run metrics). This
    * includes the limits (`job.maxPathQueries`, `job.maxInputFiles`, `core.graph.max_windows`): a
    * run within them computes the same rows whatever their value, and a run beyond them fails
    * before any output, so they never change an output row and are not run identity.
    */
  def operationalJson: ujson.Obj =
    val job = upickle.default.writeJs(this.job).obj
    val out = ujson.Obj.from(EffectiveConfig.OperationalJobKeys.toVector.sorted.map(k =>
      s"job.$k" -> job(k)
    ))
    // Optional operational keys are written only when they differ from their default, so a run
    // without them records exactly the keys it always did.
    EffectiveConfig.OptionalOperationalJobKeys.toVector.sorted.foreach(k =>
      job.value.get(k).foreach(v => out(s"job.$k") = v)
    )
    out(EffectiveConfig.MaxWindowsOperationalKey) = ujson.Num(graph.maxWindows.toDouble)
    if !bridgeSampled then
      out("core.bridge.sample_size") = ujson.Num(bridge.sampleSize.toDouble)
      out("core.bridge.random_seed") = ujson.Str(bridge.randomSeed.toString)
    out

object EffectiveConfig:
  /** Job settings that choose where and how fast a run executes, never what it computes: output
    * location, checkpoint location and cadence, and shuffle partition count (review m5), and the
    * fail-fast limits `maxPathQueries` and `maxInputFiles` (Phase 7, NIT-3: exceeding one fails the
    * run before output, so within them they change no row). They are not part of the config digest
    * or the run ID.
    */
  val OperationalJobKeys: Set[String] =
    Set(
      "outputRoot",
      "checkpointDir",
      "shufflePartitions",
      "checkpointInterval",
      "maxPathQueries",
      "maxInputFiles"
    )

  /** Optional job settings (Phase 15) that add an output file or change only the file layout, and
    * change no table row: `knownNeighbourCount`, `emitRunStats`, and the three `export*` part-size
    * settings. Like OperationalJobKeys they are not run identity; unlike them they are absent from
    * the written settings at their default, and so absent from operationalJson then.
    */
  val OptionalOperationalJobKeys: Set[String] = Set(
    "knownNeighbourCount",
    "emitRunStats",
    "exportMaxRecordsPerFile",
    "exportPartTargetBytes",
    "exportPartHardBytes",
    "writeRunPointer"
  )

  /** Key of core `graph.max_windows` in operationalJson (a limit, not run identity). */
  val MaxWindowsOperationalKey: String = "core." + ConfigContract.MaxWindowsKey

  /** Job settings that are fields of the run manifest itself (`codeVersion`, `attempt`): they
    * change the run ID there, so they are not repeated in the config digest. This keeps the digest,
    * and the summary source version built from it, independent of the attempt and code version.
    */
  val ManifestJobKeys: Set[String] = Set("codeVersion", "attempt")

  /** Key of the run scope in the `core` section of canonicalJson (core config key `run.scope`). */
  val RunScopeKey: String = "run.scope"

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
    // Run scope (D-04 m2): read here, once, before any input is read; an absent or invalid value
    // fails the run with the other configuration errors (exit 2, nothing written).
    val scope = Settings.runScope(values).left.map(fmt)
    val scopeErrs = scope match
      case Left(es) => es
      case Right(_) => Vector.empty[String]
    // Value hygiene over EVERY core key (Phase 7 D-06 a, N1), including keys this job never
    // reads: a hidden non-printable character anywhere in the configuration fails the run with the
    // other errors. A key that a section reader also rejected is reported once.
    val hygieneErrs = Settings.checkAllValues(values) match
      case Left(es) => fmt(es)
      case Right(_) => Vector.empty[String]
    val errs =
      (Vector(g, b, q).collect { case Left(es) => es }.flatten ++ scopeErrs ++ hygieneErrs).distinct
    if errs.nonEmpty then Left(errs)
    else
      val (graph, bridge, bounds): (GraphSettings, BridgeSettings, QueryBounds) =
        (g.toOption.get, b.toOption.get, q.toOption.get)
      val runScope: RunScope = scope.toOption.get
      val more = Vector.newBuilder[String]
      if !BridgeAlgorithms.Supported.contains(bridge.algorithm) then
        more += "bridge.algorithm is not implemented " +
          s"(supported: ${BridgeAlgorithms.Supported.toVector.sorted.mkString(", ")})"
      if graph.windows.isEmpty then more += "graph.windows: no window given"
      // Driver-collect bound of run/known-neighbours.json: each of its two collects holds at most
      // knownNeighbourCount x windows x summaryTopK rows (SparkJobSettings.KnownNeighbourRowCeiling).
      val rows =
        job.knownNeighbourCount.toLong * graph.windows.size.toLong * job.summaryTopK.toLong
      if job.knownNeighbourCount > 0 && rows > SparkJobSettings.KnownNeighbourRowCeiling then
        more += s"knownNeighbourCount x windows x summaryTopK = $rows exceeds " +
          s"${SparkJobSettings.KnownNeighbourRowCeiling}"
      val es = more.result()
      if es.nonEmpty then Left(es)
      else Right(EffectiveConfig(job, graph, bridge, bounds.maxPathDepth, runScope))

  def readText(path: String): String =
    new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(path)), UTF_8)
