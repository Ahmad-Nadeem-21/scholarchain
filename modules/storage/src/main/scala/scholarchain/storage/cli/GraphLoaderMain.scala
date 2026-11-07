package scholarchain.storage.cli

import scholarchain.core.config.{ConfigError, ConfigLoader, ConfigValues}
import scholarchain.storage.aws.{BulkStaging, S3Adapters}
import scholarchain.storage.dynamodb.{DynamoGraphLoadLedger, LedgerLayout, RetryPolicy}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  NeptuneLoadReport,
  NeptuneRunLoader,
  WriterCredential,
  WriterGraphConnection
}
import scholarchain.storage.s3.{KeyLayout, S3Location}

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
    LoaderRunner.start(Name, out, args, allowSummaryTexts = false, config, LoaderConfig.graph) {
      (parsed, s) =>
        val built = adapters()
        try execute(parsed, s, built, out, retry)
        finally built.close()
    }

  private def execute(
      args: LoaderArgs,
      s: GraphLoaderSettings,
      ad: LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy
  ): Int =
    val c = s.common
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
        staging = BulkStaging(store, S3Location(c.storage.curatedBucket, stagingPrefix(layout)))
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
      yield new NeptuneRunLoader(
        store,
        rows,
        target,
        layout,
        new DynamoGraphLoadLedger(dynamo, ledgerLayout, retry),
        retry
      )
    loader match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right(l) =>
        val attempt = l.load(args.outputRoot)
        attempt.result match
          case Left(e) =>
            out.storageError(Name, e)
            out.error(Name, "ledger=" + LoaderRunner.ledgerWord(attempt.ledger))
            LoaderExit.of(e)
          case Right(r) =>
            report(out, r)
            LoaderRunner.ledgerCode(Name, out, r.ledger)

  private def report(out: LoaderOut, r: NeptuneLoadReport): Unit =
    out.info(
      Name,
      s"loaded run=${r.runId} scope=${r.targetScope} " +
        s"nodes(created=${r.nodes.created} updated=${r.nodes.updated} unchanged=${r.nodes.unchanged}) " +
        s"edges(created=${r.edges.created} updated=${r.edges.updated} unchanged=${r.edges.unchanged}) " +
        s"batches=${r.batches} retries=${r.retries} windows=${r.windows.size} " +
        s"pointerGeneration=${r.pointer.generation} pointerStep=${r.pointerStep} " +
        s"deletionPlanRequiresApproval=${!r.deletionPlan.isEmpty} " +
        s"ledger=${LoaderRunner.ledgerWord(r.ledger)}"
    )
