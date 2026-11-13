package scholarchain.storage.cli

import scholarchain.core.config.{ConfigError, ConfigLoader, ConfigValues}
import scholarchain.storage.aws.{BulkStaging, S3Adapters}
import scholarchain.storage.dynamodb.{DynamoGraphLoadLedger, LedgerLayout, RetryPolicy}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  GraphLoadMetrics,
  GraphLoadTuning,
  LoadMetrics,
  NeptuneLoadReport,
  NeptuneRunLoader,
  WriterCredential,
  WriterGraphConnection
}
import scholarchain.storage.s3.{KeyLayout, ObjectStore, S3Location}

/** Entry point of the GRAPH loader (ECS one-off task, role `graph`): loads one Spark run into
  * Neptune with [[NeptuneRunLoader]] through the real bulk loader.
  *
  * {{{
  * java -cp /app/app.jar scholarchain.storage.cli.GraphLoaderMain --output-root s3://<curated bucket>/graph/env=<env>/scope=<scope>/run=<run dir>
  * }}}
  *
  * Input: the run's `load-manifests/neptune.json` (`spark-load-manifest-v3`), the run files it
  * names and the Parquet tables it lists, all below the output root. Configuration:
  * `SCHOLARCHAIN_*` through the core loader only (see [[LoaderConfig.graph]]); the bulk-load role
  * is `stores.neptune_bulk_load_role_arn`.
  *
  * Idempotent: a rerun of the same run writes nothing and moves no pointer (exit 0). Bounded: one
  * retry layer ([[RetryPolicy]]), batches of at most the target's limit, a bounded wait for the
  * bulk-load job. ONE LOAD PER (environment, run scope) AT A TIME. Exit codes: [[LoaderExit]].
  *
  * The loader process holds the writer role; the run reads the bulk-load staging prefix
  * `graph/env=<env>/scope=<scope>/staging` of the curated bucket, which is where Terraform's
  * bulk-load role may read.
  */
object GraphLoaderMain:
  val Name = "graph-loader"

  /** The staging prefix below the curated bucket (Terraform `neptune` module `staging_prefix`). */
  def stagingPrefix(layout: KeyLayout): String =
    s"graph/env=${layout.environment.wire}/scope=${layout.runScope.wire}/staging"

  def main(args: Array[String]): Unit =
    sys.exit(
      run(args.toSeq, ConfigLoader.loadFromSystem(), () => new AwsLoaderAdapters, LoaderOut.system)
    )

  def run(
      args: Seq[String],
      config: Either[Vector[ConfigError], ConfigValues],
      adapters: () => LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy = RetryPolicy.Default
  ): Int =
    LoaderRunner.start(
      Name,
      out,
      args,
      allowSummaryTexts = false,
      config,
      LoaderConfig.graph,
      allowGraphTuning = true
    ) { (parsed, s) =>
      // flags win over configuration; a bad value names its key and stops before any client exists
      GraphLoadTuning.resolve(k =>
        parsed.tuningOverrides.get(k).orElse(s.tuningValues.get(k))
      ) match
        case Left(problems) =>
          out.error(Name, "invalid load tuning: " + problems.mkString("; "))
          LoaderExit.Config
        case Right(tuning) =>
          val built = adapters()
          try execute(parsed, s, tuning, built, out, retry)
          finally built.close()
    }

  private def execute(
      args: LoaderArgs,
      s: GraphLoaderSettings,
      tuning: GraphLoadTuning,
      ad: LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy
  ): Int =
    val c = s.common
    val metrics = new GraphLoadMetrics
    val layout = new KeyLayout(c.storage, c.environment, c.runScope)
    val loader =
      for
        endpoint <- GraphEndpoint
          .parse(s.neptuneEndpoint)
          .left
          .map(_ => Fail(LoaderExit.Config, "stores.neptune_endpoint is not a valid endpoint"))
        writerRef <- CredentialRef
          .parse(s.writerRoleArn)
          .left
          .map(_ =>
            Fail(LoaderExit.Config, "stores.neptune_writer_role_arn is not an IAM role ARN")
          )
        bulkRef <- CredentialRef
          .parse(s.bulkLoadRoleArn)
          .left
          .map(_ =>
            Fail(LoaderExit.Config, "stores.neptune_bulk_load_role_arn is not an IAM role ARN")
          )
        ledgerLayout <- LedgerLayout
          .checked(c.tablePrefix, c.environment, c.runScope)
          .left
          .map(_ =>
            Fail(
              LoaderExit.Config,
              "stores.dynamodb_table_prefix is not acceptable for the table layout"
            )
          )
        rows <- ad.tableReader().left.map(Fail(LoaderExit.NoTableReader, _))
        objects <- ad
          .objects(c.aws, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 client", _))
        dynamo <- ad
          .dynamo(c.aws, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the DynamoDB client", _))
        store = S3Adapters.retrying(objects, retry)
        staging = BulkStaging(
          store,
          S3Location(c.storage.curatedBucket, stagingPrefix(layout)),
          Some(tuning),
          metrics
        )
        target <- ad
          .graph(
            c.aws,
            new WriterGraphConnection(endpoint, WriterCredential(writerRef)),
            staging,
            bulkRef,
            c.callTimeoutMs
          )
          .left
          .map(LoaderRunner.adapterProblems("the Neptune loader", _))
      yield (
        store,
        new NeptuneRunLoader(
          store,
          rows,
          target,
          layout,
          new DynamoGraphLoadLedger(dynamo, ledgerLayout, retry),
          retry,
          tuning = tuning,
          jobMetrics = metrics
        )
      )
    loader match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right((store, l)) =>
        val attempt = l.load(args.outputRoot)
        attempt.result match
          case Left(e) =>
            out.storageError(Name, e)
            out.error(Name, "ledger=" + LoaderRunner.ledgerWord(attempt.ledger))
            // what the bulk loader did before the failure, for the evidence of the failed attempt
            out.error(
              Name,
              ujson.write(
                ujson.Obj(
                  "event" -> "graph-load-failed-jobs",
                  "loadScope" -> tuning.scope.describe,
                  "jobs" -> metrics.jobsJson
                )
              )
            )
            LoaderExit.of(e)
          case Right(r) =>
            report(out, r)
            // an unchanged rerun writes nothing at all, the report object included
            if r.batches > 0 then
              r.loadMetrics.foreach(writeReport(out, store, layout, c.storage.curatedBucket, r, _))
            LoaderRunner.ledgerCode(Name, out, r.ledger)

  /** The load report is also kept as an object under the staging prefix (`load-reports/<run
    * ID>/<UTC time>.json`, a prefix the writer role already may write), so the evidence of the
    * load, including a REDUCED scope, outlives the container log. A failure to write it is a
    * warning and never changes the exit code.
    */
  private def writeReport(
      out: LoaderOut,
      store: ObjectStore,
      layout: KeyLayout,
      bucket: String,
      r: NeptuneLoadReport,
      m: LoadMetrics
  ): Unit =
    val stamp = java.time.format.DateTimeFormatter
      .ofPattern("yyyyMMdd'T'HHmmss'Z'")
      .withZone(java.time.ZoneOffset.UTC)
      .format(java.time.Instant.now())
    val body = ujson.write(
      ujson.Obj(
        "report" -> "graph-load-report-v1",
        "environment" -> layout.environment.wire,
        "runScope" -> layout.runScope.wire,
        "windows" -> ujson.Arr.from(r.windows.map(ujson.Str(_))),
        "pointerGeneration" -> r.pointer.generation.toDouble,
        "metrics" -> m.toJson
      ),
      indent = 2
    )
    val written = S3Location(bucket, s"${stagingPrefix(layout)}/load-reports/${r.runId}")
      .child(s"$stamp.json")
      .flatMap(ref =>
        store.putIfAbsent(
          ref,
          body.getBytes(java.nio.charset.StandardCharsets.UTF_8),
          "application/json",
          Map.empty
        )
      )
    written.left.foreach(e =>
      out.error(Name, s"the load report was not written (${e.getClass.getSimpleName})")
    )

  private def report(out: LoaderOut, r: NeptuneLoadReport): Unit =
    r.loadMetrics.foreach(m => out.info(Name, m.line))
    out.info(
      Name,
      s"loaded run=${r.runId} scope=${r.targetScope} " +
        s"loadScope=${r.loadScope.describe} mode=${r.mode.wire} " +
        s"nodes(created=${r.nodes.created} updated=${r.nodes.updated} unchanged=${r.nodes.unchanged}) " +
        s"edges(created=${r.edges.created} updated=${r.edges.updated} unchanged=${r.edges.unchanged}) " +
        s"batches=${r.batches} retries=${r.retries} windows=${r.windows.size} " +
        s"pointerGeneration=${r.pointer.generation} pointerStep=${r.pointerStep} " +
        s"deletionPlanRequiresApproval=${!r.deletionPlan.isEmpty} " +
        s"ledger=${LoaderRunner.ledgerWord(r.ledger)}"
    )
