package scholarchain.spark

import scala.util.control.NonFatal

import org.apache.hadoop.fs.Path as HPath
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.*

import scholarchain.core.config.{ConfigError, ConfigLoader, ConfigValues}
import scholarchain.core.ids.RunId
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{RecordKind, RunManifest, SchemaVersions}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.spark.config.{EffectiveConfig, SparkJobSettings}
import scholarchain.spark.io.{Decoders, Inputs}
import scholarchain.spark.pipeline.*

/** Outcome of one run. `exitCode`: 0 complete, 2 refused (output exists without the completion
  * marker, or configuration error), 3 complete with invariant failures (outputs written, run marked
  * failed).
  */
final case class RunOutcome(
    runId: String,
    outputDir: String,
    status: String,
    exitCode: Int,
    counters: Map[String, Long],
    invariants: Map[String, Long]
)

/** The ScholarChain Spark collaboration-analysis job (sbt project `sparkAnalytics`).
  *
  * {{{
  * spark-submit --class scholarchain.spark.SparkAnalytics scholarchain-spark-analytics-<v>.jar \
  *   --settings <uri of spark-job-settings-v2 JSON>
  * }}}
  * Core configuration (graph windows, graph and identity policy versions, bridge parameters,
  * maximum path depth) comes from the core contract: the classpath reference layer, the file named
  * by SCHOLARCHAIN_CONFIG_FILE, and SCHOLARCHAIN_* environment variables of the driver.
  *
  * Stages, in order: input digests and run manifest -> inputs -> identity -> coauthorship graph ->
  * publication teams and metrics, components, communities, bridges, k-core -> paths -> temporal ->
  * semantic summaries -> export and load manifests -> run metrics and completion marker.
  */
object SparkAnalytics:
  val Stage: String = "spark-analytics"
  val CompletionMarker: String = "_RUN_SUCCESS"

  def main(args: Array[String]): Unit =
    val code =
      try
        val settingsUri = args.sliding(2).collectFirst { case Array("--settings", v) => v }
          .getOrElse(throw new IllegalArgumentException("usage: --settings <uri>"))
        val spark = SparkSession.builder().appName("scholarchain-spark-analytics").getOrCreate()
        try
          val text = Exporter.readText(spark.sparkContext.hadoopConfiguration, settingsUri)
          val result =
            runConfigured(text, ConfigLoader.loadFromSystem(), cfg => runChecked(spark, cfg))
          result match
            case Left(errs) =>
              System.err.println(errs.mkString("configuration errors:\n  ", "\n  ", ""))
            case Right(o) =>
              println(ujson.write(
                ujson.Obj(
                  "runId" -> o.runId,
                  "outputDir" -> o.outputDir,
                  "status" -> o.status,
                  "invariantFailures" -> ujson.Num(o.invariants.values.sum.toDouble)
                ),
                indent = 2
              ))
          exitCode(result)
        finally spark.stop()
      catch
        case NonFatal(e) =>
          System.err.println(s"SparkAnalytics failed: ${e.getMessage}")
          1
    sys.exit(code)

  /** Exit code of a ConfigurationError: the job refused to start (nothing written). */
  val ConfigurationErrorExit: Int = 2

  /** The composition `main` runs (Phase 7 review N3: a testable seam). It resolves the whole
    * configuration (`configure`) and calls `execute` ONLY when that is a Right; a configuration
    * Left is returned as is and `execute` is never called, so nothing is read or written. `main`
    * passes `cfg => runChecked(spark, cfg)` as `execute`; tests pass the same, wrapped to record
    * whether it ran. A Left from `execute` (a limit found while listing inputs) is also returned.
    */
  def runConfigured(
      settingsText: String,
      values: => Either[Vector[ConfigError], ConfigValues],
      execute: EffectiveConfig => Either[Vector[String], RunOutcome]
  ): Either[Vector[String], RunOutcome] =
    configure(settingsText, values).flatMap(execute)

  /** Process exit code of a `runConfigured` result: a Left is a configuration error (exit 2,
    * nothing written); a Right is the run's own exit code (RunOutcome.exitCode).
    */
  def exitCode(result: Either[Vector[String], RunOutcome]): Int = result match
    case Left(_) => ConfigurationErrorExit
    case Right(o) => o.exitCode

  /** Resolves the whole run configuration at job start, before any input is read or any output is
    * written: the Spark job settings (including the `maxPathQueries` limit), the core configuration
    * layers, and the core sections the job reads (graph with the `graph.max_windows` cap, bridge,
    * query bounds, and the run scope `run.scope`, D-04 m2), plus the core value check over every
    * key (`Settings.checkAllValues`). Any error is a Left, which `runConfigured` returns without
    * running the job (exit 2); nothing is defaulted here. `values` is by-name so the core layers
    * are loaded only after the settings parse.
    */
  def configure(
      settingsText: String,
      values: => Either[Vector[ConfigError], ConfigValues]
  ): Either[Vector[String], EffectiveConfig] =
    for
      job <- SparkJobSettings.parse(settingsText)
      v <- values.left.map(_.map(_.toString))
      cfg <- EffectiveConfig.of(job, v)
    yield cfg

  def runDirName(runId: String): String = "run=" + runId.replace(':', '_')

  val PointerVersion: String = "spark-run-pointer-v1"

  /** Where the run pointer of a run is written (`writeRunPointer`): a path derived ONLY from the
    * settings a caller supplies (`outputRoot`, core `run.scope`, `snapshot`, `attempt`):
    * {{{<outputRoot>/_pointers/scope=<scope>/snapshot=<snapshot>/attempt=<attempt>.json}}} The run
    * ID and the run directory are NOT derivable by a caller before the job runs: the run ID is core
    * RunId.of(RunManifest), which hashes the SHA-256 of every input file's bytes (InputDigests),
    * the config digest, the code version, the attempt and the policy version. The pointer is how a
    * caller learns the run directory. It is written (overwriting, latest completed run wins) only
    * for a COMPLETE or ALREADY_COMPLETE run, after the completion marker; a deliberate rerun of the
    * same snapshot and scope needs a new attempt to keep both pointers.
    */
  def pointerPath(outputRoot: String, scope: String, snapshot: String, attempt: Int): String =
    s"${outputRoot.stripSuffix("/")}/_pointers/scope=$scope/snapshot=$snapshot/attempt=$attempt.json"

  private def writePointer(
      hconf: org.apache.hadoop.conf.Configuration,
      cfg: EffectiveConfig,
      runId: String,
      outputDir: String,
      status: String
  ): Unit =
    val job = cfg.job
    val body = ujson.Obj(
      "pointerVersion" -> PointerVersion,
      "runId" -> runId,
      "outputDir" -> outputDir,
      "runManifest" -> s"$outputDir/run/run-manifest.json",
      "completionMarker" -> s"$outputDir/$CompletionMarker",
      "status" -> status,
      "runScope" -> cfg.runScope.wire,
      "snapshot" -> job.snapshot,
      "attempt" -> job.attempt,
      "configDigest" -> cfg.digest,
      "codeVersion" -> job.codeVersion
    )
    Exporter.overwriteText(
      hconf,
      pointerPath(job.outputRoot, cfg.runScope.wire, job.snapshot, job.attempt),
      ujson.write(body, indent = 2) + "\n"
    )

  /** Lists the inputs and enforces the per-run input file limit (`maxInputFiles`, Phase 6 backlog
    * NIT-3) BEFORE the run ID, the run directory or the checkpoint directory exists; over the limit
    * is a Left (configuration error, exit 2, nothing written). Within it, runs every stage (`run`).
    */
  def runChecked(spark: SparkSession, cfg: EffectiveConfig): Either[Vector[String], RunOutcome] =
    InputDigests.list(
      spark.sparkContext.hadoopConfiguration,
      cfg.job.inputs.all,
      cfg.job.maxInputFiles
    ).map(listed => runListed(spark, cfg, listed))

  /** Runs every stage (`runChecked` without the Either). Never deletes or overwrites: an existing
    * run directory with the completion marker is reported as already complete; one without it is
    * refused for a human to inspect. Inputs over `maxInputFiles` throw IllegalArgumentException
    * before anything is written; `main` uses `runChecked`, which reports them as exit 2 instead.
    */
  def run(spark: SparkSession, cfg: EffectiveConfig): RunOutcome =
    runChecked(spark, cfg) match
      case Right(o) => o
      case Left(es) => throw new IllegalArgumentException(es.mkString("; "))

  private def runListed(
      spark: SparkSession,
      cfg: EffectiveConfig,
      listed: Vector[InputDigests.Listed]
  ): RunOutcome =
    val job = cfg.job
    val inputs = InputDigests.compute(spark, listed, job.snapshot, job.shufflePartitions)
    val manifest = RunManifest(
      manifestVersion = SchemaVersions.RunManifest,
      stage = Stage,
      codeVersion = job.codeVersion,
      configDigest = cfg.digest,
      policyVersion = Some(cfg.graph.policyVersion),
      inputs = inputs,
      attempt = job.attempt
    )
    Validation.validate(manifest).left.foreach(es =>
      throw new IllegalStateException(s"invalid run manifest: ${es.mkString("; ")}")
    )
    val runId = RunId.of(manifest)
    val outputDir = s"${job.outputRoot.stripSuffix("/")}/${runDirName(runId)}"
    val hconf = spark.sparkContext.hadoopConfiguration
    if Exporter.exists(hconf, outputDir) then
      if Exporter.exists(hconf, s"$outputDir/$CompletionMarker") then
        if job.writeRunPointer then writePointer(hconf, cfg, runId, outputDir, "ALREADY_COMPLETE")
        return RunOutcome(runId, outputDir, "ALREADY_COMPLETE", 0, Map.empty, Map.empty)
      else
        return RunOutcome(runId, outputDir, "REFUSED_PARTIAL_OUTPUT", 2, Map.empty, Map.empty)

    val checkpointRoot = s"${job.checkpointDir.stripSuffix("/")}/${runDirName(runId)}"
    val ctx = RunContext(
      spark,
      cfg,
      runId,
      outputDir,
      checkpointRoot,
      // The scope-free digest (D-02): run scope is run identity, never summary metadata or key.
      InputDigests.summarySourceVersion(cfg.summaryConfigDigest, inputs)
    )
    val sc = spark.sparkContext
    // Session settings this run changes are restored afterwards, and the listener is removed, so
    // a shared session (tests, notebooks) is left as it was (review m2). The checkpoint directory
    // cannot be unset in Spark; it is put back under the caller's previous directory, if any.
    val scoped = Vector(
      "spark.sql.shuffle.partitions" -> job.shufflePartitions.toString,
      "spark.sql.maxPlanStringLength" -> MaxPlanStringLength.toString
    )
    val previous = scoped.map((k, _) => k -> spark.conf.getOption(k))
    val previousCheckpointDir = sc.getCheckpointDir
    val listener = new StageMetricsListener
    try
      scoped.foreach((k, v) => spark.conf.set(k, v))
      sc.setCheckpointDir(checkpointRoot)
      listener.attach(sc)
      val outcome = stages(ctx, manifest, listener)
      if outcome.status == "COMPLETE" then
        if job.writeRunPointer then writePointer(hconf, cfg, runId, outputDir, outcome.status)
        deleteCheckpoints(ctx)
      outcome
    finally
      listener.detach(sc)
      previous.foreach {
        case (k, Some(v)) => spark.conf.set(k, v)
        case (k, None) => spark.conf.unset(k)
      }
      // Put back under the caller's previous directory only while it still exists (a previous
      // run's deleted run-scoped directory is not recreated). With no previous directory the
      // context keeps this run's (deleted) one: Spark offers no way to unset it.
      previousCheckpointDir.map(new HPath(_)).filter(d =>
        d.getFileSystem(sc.hadoopConfiguration).exists(d)
      ).foreach(d => sc.setCheckpointDir(d.getParent.toString))

  /** `spark.sql.maxPlanStringLength` during a run: plan strings are built for every action (SQL
    * execution events) and for the plan files under `run/plans/`; this caps their length. A fixed
    * diagnostic limit (review n3): it changes no result, only how much plan text is kept, and it is
    * restored after the run.
    */
  val MaxPlanStringLength: Int = 200000

  /** Deletes the run-scoped checkpoint directory (only `<checkpointDir>/run=<runId>`, never the
    * configured root) of a COMPLETE run. A failed or invariant-failing run keeps its checkpoints
    * for inspection; the cleanup inventory lists the root (infra-engineer).
    */
  private def deleteCheckpoints(ctx: RunContext): Unit =
    val p = new HPath(ctx.checkpointRoot)
    require(p.getName == runDirName(ctx.runId), s"not a run-scoped checkpoint dir: $p")
    val fs = p.getFileSystem(ctx.spark.sparkContext.hadoopConfiguration)
    if fs.exists(p) then fs.delete(p, true)

  private def stages(
      ctx: RunContext,
      manifest: RunManifest,
      listener: StageMetricsListener
  ): RunOutcome =
    val job = ctx.cfg.job
    val spark = ctx.spark
    val runId = ctx.runId
    val outputDir = ctx.outputDir
    val ex = Exporter(
      spark,
      outputDir,
      job.exportMaxRecordsPerFile,
      // Part sizes are measured only when something reads them (a check or the run stats).
      measureParts =
        job.emitRunStats || job.exportPartTargetBytes > 0 || job.exportPartHardBytes > 0
    )

    // ---------------------------------------------------------------- inputs
    def load(kind: String, paths: Vector[String]): DataFrame = Inputs.load(ctx, kind, paths)
    val works = load(Decoders.Works, job.inputs.works)
    val teams = load(Decoders.Teams, job.inputs.teams)
    val pairs = load(Decoders.Pairs, job.inputs.pairs)
    val oversize = load(Decoders.OversizeTeams, job.inputs.oversizeTeams)
    val venues = load(Decoders.Venues, job.inputs.venues)
    val institutions = load(Decoders.Institutions, job.inputs.institutions)
    val topics = load(Decoders.Topics, job.inputs.topics)
    val decisions = load(Decoders.ErDecisions, job.inputs.erDecisions)

    // ---------------------------------------------------------------- stages
    val identity = Identity.run(ctx, works, decisions)
    val graph = CoauthorGraph.run(ctx, pairs, teams, identity)
    val teamsR = Analytics.teamsResolved(ctx, teams, oversize, identity)
    val analytics = Analytics.run(ctx, teamsR, graph)
    val paths = PathStage.run(ctx, identity, graph, analytics)
    val temporal = Temporal.run(ctx, analytics)
    val summaries = Summaries.run(ctx, identity, graph, analytics, paths, topics)

    // Run-level check (review-02 m3): every researcher ID this run writes is scheme v2. A v1 ID
    // anywhere (mixed schemes split one person into two graph nodes) is an invariant failure.
    ctx.invariant(
      "researcher_id_not_anchored",
      Anchors.nonAnchored(Seq(
        identity.researchers -> "researcherId",
        identity.mentions -> "researcherId",
        identity.authorship -> "researcherId",
        graph.edges -> "researcherA",
        graph.edges -> "researcherB",
        analytics.publicationTeams -> "researcherIds",
        analytics.metrics -> "researcherId",
        analytics.componentMembers -> "researcherId",
        analytics.communityMembers -> "researcherId",
        paths.results -> "nodes"
      ))
    )

    ctx.explain("coauthor-edges", graph.edges)
    ctx.explain("researcher-metrics", analytics.metrics)
    ctx.explain("community-members", analytics.communityMembers)
    ctx.explain("path-results", paths.results)

    // ---------------------------------------------------------------- export
    val N = Vector("neptune", "s3")
    val S = Vector("s3")
    def nodeTable(df: DataFrame, idCol: String): DataFrame = df.select(col(idCol).as("nodeId"))
    ex.write(
      "nodes/researchers",
      identity.researchers,
      RecordKind.CanonicalResearcher.current,
      N,
      "node",
      label = Some("Researcher"),
      idColumn = Some("researcherId")
    )
    ex.write(
      "nodes/works",
      identity.canonicalWorks,
      "spark-canonical-work-v1",
      N,
      "node",
      label = Some("Work"),
      idColumn = Some("canonicalWorkId")
    )
    ex.write(
      "nodes/source_works",
      identity.sourceWorks,
      RecordKind.Work.current,
      S,
      "record",
      idColumn = Some("workId")
    )
    ex.write(
      "nodes/author_mentions",
      identity.mentions.drop("affiliationNames"),
      "spark-author-mention-v1",
      N,
      "node",
      label = Some("AuthorMention"),
      idColumn = Some("mentionId")
    )
    ex.write(
      "nodes/venues",
      venues,
      RecordKind.Venue.current,
      N,
      "node",
      label = Some("Venue"),
      idColumn = Some("venueId")
    )
    ex.write(
      "nodes/institutions",
      institutions,
      RecordKind.Institution.current,
      N,
      "node",
      label = Some("Institution"),
      idColumn = Some("institutionId")
    )
    ex.write(
      "nodes/topics",
      topics,
      RecordKind.Topic.current,
      N,
      "node",
      label = Some("Topic"),
      idColumn = Some("topicId")
    )

    val researcherNodes = nodeTable(identity.researchers, "researcherId")
    val workNodes = nodeTable(identity.canonicalWorks, "canonicalWorkId")
    val authored = GraphEdges.build(
      ctx,
      "AUTHORED",
      identity.authorship.join(identity.workMap.select("workId", "canonicalWorkId"), Seq("workId"))
        .groupBy(col("researcherId").as("fromId"), col("canonicalWorkId").as("toId"))
        .agg(
          array_sort(collect_list(col("mentionId"))).as("evidenceIds"),
          array_sort(collect_set(col("matchOutcome"))).as("matchOutcomes"),
          max("confidence").as("maxConfidence")
        ),
      researcherNodes,
      workNodes
    )
    ex.write(
      "edges/authored",
      authored,
      "spark-graph-edge-v1",
      N,
      "edge",
      label = Some("AUTHORED"),
      idColumn = Some("edgeId"),
      fromColumn = Some("fromId"),
      toColumn = Some("toId")
    )
    ex.write(
      "edges/authorship_records",
      identity.authorship,
      RecordKind.Authorship.current,
      S,
      "record",
      idColumn = Some("mentionId")
    )
    val resolves = GraphEdges.build(
      ctx,
      "RESOLVES_TO",
      identity.mentions.select(
        col("mentionId").as("fromId"),
        col("researcherId").as("toId"),
        array(col("mentionId")).as("evidenceIds"),
        col("matchOutcome"),
        col("resolutionStatus"),
        col("confidence")
      ),
      nodeTable(identity.mentions, "mentionId"),
      researcherNodes
    )
    ex.write(
      "edges/resolves_to",
      resolves,
      "spark-graph-edge-v1",
      N,
      "edge",
      label = Some("RESOLVES_TO"),
      idColumn = Some("edgeId"),
      fromColumn = Some("fromId"),
      toColumn = Some("toId")
    )
    val publishedIn = GraphEdges.build(
      ctx,
      "PUBLISHED_IN",
      identity.canonicalWorks.where(col("venueId").isNotNull).select(
        col("canonicalWorkId").as("fromId"),
        col("venueId").as("toId"),
        array(col("canonicalWorkId")).as("evidenceIds")
      ),
      workNodes,
      nodeTable(venues, "venueId")
    )
    ex.write(
      "edges/published_in",
      publishedIn,
      "spark-graph-edge-v1",
      N,
      "edge",
      label = Some("PUBLISHED_IN"),
      idColumn = Some("edgeId"),
      fromColumn = Some("fromId"),
      toColumn = Some("toId")
    )
    val hasTopic = GraphEdges.build(
      ctx,
      "HAS_TOPIC",
      identity.canonicalWorks.select(
        col("canonicalWorkId").as("fromId"),
        explode(col("topicIds")).as("toId")
      ).withColumn("evidenceIds", array(col("fromId"))),
      workNodes,
      nodeTable(topics, "topicId")
    )
    ex.write(
      "edges/has_topic",
      hasTopic,
      "spark-graph-edge-v1",
      N,
      "edge",
      label = Some("HAS_TOPIC"),
      idColumn = Some("edgeId"),
      fromColumn = Some("fromId"),
      toColumn = Some("toId")
    )
    val affiliated = GraphEdges.build(
      ctx,
      "AFFILIATED_WITH",
      identity.mentions.select(
        col("researcherId").as("fromId"),
        col("mentionId"),
        explode(col("affiliationIds")).as("toId")
      )
        .groupBy("fromId", "toId")
        .agg(array_sort(collect_list(col("mentionId"))).as("evidenceIds")),
      researcherNodes,
      nodeTable(institutions, "institutionId")
    )
    ex.write(
      "edges/affiliated_with",
      affiliated,
      "spark-graph-edge-v1",
      N,
      "edge",
      label = Some("AFFILIATED_WITH"),
      idColumn = Some("edgeId"),
      fromColumn = Some("fromId"),
      toColumn = Some("toId")
    )
    ex.write(
      "edges/coauthor",
      graph.edges,
      RecordKind.CoauthorEdge.current,
      N,
      "edge",
      windowed = true,
      label = Some("COAUTHORED_WITH"),
      idColumn = Some("edgeId"),
      fromColumn = Some("researcherA"),
      toColumn = Some("researcherB")
    )
    ex.write(
      "edges/coauthor_support",
      graph.support,
      "spark-coauthor-support-v1",
      N,
      "evidence",
      windowed = true,
      idColumn = Some("edgeId")
    )
    ex.write("edges/work_relations", identity.workRelations, "spark-work-relation-v1", S, "record")
    ex.write(
      "identity/internal_disagreements",
      identity.internalDisagreements,
      "spark-identity-disagreement-v1",
      S,
      "audit",
      idColumn = Some("pairId")
    )
    ex.write(
      "identity/contested_person_keys",
      identity.contestedKeys,
      "spark-contested-person-key-v1",
      S,
      "audit",
      idColumn = Some("personKey")
    )
    ex.write("graph/dropped_pairs", graph.dropped, "spark-dropped-pair-v1", S, "audit")
    ex.write(
      "teams/publication_teams",
      analytics.publicationTeams,
      RecordKind.PublicationTeam.current,
      S,
      "record",
      idColumn = Some("workId")
    )
    ex.write(
      "metrics/researcher",
      analytics.metrics,
      RecordKind.ResearcherMetrics.current,
      N,
      "node-properties",
      windowed = true,
      label = Some("Researcher"),
      idColumn = Some("researcherId")
    )
    ex.write(
      "metrics/researcher_works",
      analytics.metricWorks,
      "spark-metric-works-v1",
      S,
      "evidence",
      windowed = true
    )
    ex.write(
      "components/members",
      analytics.componentMembers,
      "spark-component-member-v1",
      N,
      "node-properties",
      windowed = true,
      label = Some("Researcher"),
      idColumn = Some("researcherId")
    )
    ex.write(
      "components/summary",
      analytics.components,
      "spark-component-v1",
      S,
      "summary",
      windowed = true,
      idColumn = Some("componentId")
    )
    ex.write(
      "communities/members",
      analytics.communityMembers,
      "spark-community-member-v1",
      N,
      "node-properties",
      windowed = true,
      label = Some("Researcher"),
      idColumn = Some("researcherId")
    )
    ex.write(
      "communities/summary",
      analytics.communities,
      "spark-community-v1",
      S,
      "summary",
      windowed = true,
      idColumn = Some("communityId")
    )
    ex.write(
      "communities/cross_edges",
      analytics.crossCommunityEdges,
      "spark-cross-community-edge-v1",
      S,
      "summary",
      windowed = true,
      idColumn = Some("edgeId")
    )
    ex.write(
      "paths/results",
      paths.results,
      "spark-path-result-v1",
      S,
      "evidence",
      windowed = true,
      idColumn = Some("pathId")
    )
    ex.write(
      "paths/hops",
      paths.hops,
      "spark-path-hop-v1",
      S,
      "evidence",
      windowed = true,
      idColumn = Some("pathId")
    )
    ex.write(
      "paths/length_histogram",
      paths.lengthHistogram,
      "spark-path-length-histogram-v1",
      S,
      "summary",
      windowed = true
    )
    ex.write(
      "paths/length_estimates",
      paths.lengthEstimates,
      "spark-path-length-estimate-v1",
      S,
      "summary",
      windowed = true
    )
    ex.write("temporal/changes", temporal.changes, "spark-temporal-change-v1", S, "summary")
    ex.write(
      "temporal/comparisons",
      temporal.comparisons,
      "spark-window-comparison-v1",
      S,
      "summary"
    )
    ex.write(
      "windows/summary",
      analytics.windowSummary,
      "spark-window-summary-v1",
      S,
      "summary",
      windowed = true
    )
    ex.write(
      "semantic/summaries",
      summaries,
      Summaries.SchemaVersion,
      Vector("s3vectors", "s3"),
      "document",
      idColumn = Some("summaryId")
    )
    ex.write("rejects", ctx.rejects, "spark-reject-v1", S, "audit")

    // ---------------------------------------------------------------- Phase 15 evidence files
    // Both are optional and separate files: run-metrics.json, the tables, and the load manifests
    // are byte-identical to a run without them.
    ExportParts.check(ctx, ex.partStats.toSeq, job.exportPartTargetBytes, job.exportPartHardBytes)
    if job.knownNeighbourCount > 0 then
      KnownNeighbours.write(ctx, ex, identity, graph, analytics, topics, summaries)
    if job.emitRunStats then RunStats.write(ctx, ex, listener, graph, analytics)

    // ---------------------------------------------------------------- run record
    RunReport.write(ctx, ex, manifest, listener, analytics, paths, CompletionMarker)
    val failed = ctx.invariantFailures > 0
    if !failed then ex.writeText(CompletionMarker, runId + "\n")
    RunOutcome(
      runId,
      outputDir,
      if failed then "COMPLETED_WITH_INVARIANT_FAILURES" else "COMPLETE",
      if failed then 3 else 0,
      ctx.counters.toMap,
      ctx.invariants.toMap
    )

  /** The core RunManifest as JSON (exposed for tests). */
  def manifestJson(m: RunManifest): String = WireCodec.encodePretty(m)
