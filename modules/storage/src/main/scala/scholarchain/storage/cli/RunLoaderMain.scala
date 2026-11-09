package scholarchain.storage.cli

import scholarchain.core.config.{ConfigError, ConfigLoader, ConfigValues}
import scholarchain.storage.aws.S3Adapters
import scholarchain.storage.dynamodb.{DynamoLoadReport, DynamoRunLoader, LedgerLayout, RetryPolicy}
import scholarchain.storage.s3.{KeyLayout, S3LoadReport, S3RunLoader, SummaryTextSource}
import scholarchain.storage.vectors.S3VectorsSummaryTexts

/** Entry point of the RUN loader (ECS one-off task, role `run`): loads one Spark run into ordinary
  * S3 ([[S3RunLoader]]: run manifest, run metrics and load record, optionally the summary texts)
  * and then into the DynamoDB RunLedger ([[DynamoRunLoader]]: the run record).
  *
  * {{{
  * java -cp /app/app.jar scholarchain.storage.cli.RunLoaderMain --output-root s3://<curated bucket>/graph/env=<env>/scope=<scope>/run=<run dir> [--with-summary-texts]
  * }}}
  *
  * Inputs: `load-manifests/s3.json` and `load-manifests/dynamodb.json` (`spark-load-manifest-v3`)
  * and the two run files they name, below the output root. With `--with-summary-texts` the S3 load
  * also reads the run's `semantic/summaries` table (a Parquet table) and writes each text to
  * `semantic-context/env=<env>/summaries/<id>.txt`; the VECTOR loader refuses to advance its
  * pointer unless those texts exist, so run this step with the flag before the vector loader. The
  * flag needs the Parquet table reader (`ParquetGraphRowSource`, linked by the production adapters;
  * [[LoaderExit.NoTableReader]] is not reachable in this build); without the flag the step needs
  * none.
  *
  * Idempotent: every S3 write is a conditional put and the DynamoDB write is a conditional put of
  * an identical item, so a rerun writes nothing (exit 0). The two steps run in order, S3 then
  * DynamoDB, and stop at the first refusal; a rerun after a failure completes the rest. ONE LOAD
  * PER (environment, run scope) AT A TIME. Exit codes: [[LoaderExit]].
  */
object RunLoaderMain:
  val Name = "run-loader"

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
    LoaderRunner.start(Name, out, args, allowSummaryTexts = true, config, LoaderConfig.run) {
      (parsed, c) =>
        val built = adapters()
        try execute(parsed, c, built, out, retry)
        finally built.close()
    }

  private def execute(
      args: LoaderArgs,
      c: CommonLoaderSettings,
      ad: LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy
  ): Int =
    val layout = new KeyLayout(c.storage, c.environment, c.runScope)
    val loaders =
      for
        ledgerLayout <- LedgerLayout
          .checked(c.tablePrefix, c.environment, c.runScope)
          .left
          .map(_ =>
            Fail(
              LoaderExit.Config,
              "stores.dynamodb_table_prefix is not acceptable for the table layout"
            )
          )
        rows <-
          if args.withSummaryTexts then
            ad.tableReader().left.map(Fail(LoaderExit.NoTableReader, _)).map(Some(_))
          else Right(None)
        objects <- ad
          .objects(c.aws, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 client", _))
        dynamo <- ad
          .dynamo(c.aws, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the DynamoDB client", _))
        store = S3Adapters.retrying(objects, retry)
        texts: Option[SummaryTextSource] =
          rows.map(r => new S3VectorsSummaryTexts(store, r, c.runScope))
      yield (
        new S3RunLoader(store, store, layout, texts),
        new DynamoRunLoader(store, dynamo, ledgerLayout, retry)
      )
    loaders match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right((s3, dynamo)) =>
        s3.load(args.outputRoot) match
          case Left(e) =>
            out.storageError(Name, e)
            LoaderExit.of(e)
          case Right(r) =>
            reportS3(out, r)
            dynamo.load(args.outputRoot) match
              case Left(e) =>
                out.storageError(Name, e)
                LoaderExit.of(e)
              case Right(d) =>
                reportDynamo(out, d)
                LoaderExit.Ok

  private def reportS3(out: LoaderOut, r: S3LoadReport): Unit =
    out.info(
      Name,
      s"s3 loaded run=${r.runId} scope=${r.targetScope} created=${r.created.size} " +
        s"unchanged=${r.unchanged.size} summaryTexts=" +
        r.summaryTexts.fold("skipped")(t =>
          s"total:${t.total}/created:${t.created}/unchanged:${t.unchanged}"
        )
    )

  private def reportDynamo(out: LoaderOut, r: DynamoLoadReport): Unit =
    out.info(
      Name,
      s"dynamodb loaded run=${r.runId} scope=${r.targetScope} outcome=${r.outcome} retries=${r.retries}"
    )
