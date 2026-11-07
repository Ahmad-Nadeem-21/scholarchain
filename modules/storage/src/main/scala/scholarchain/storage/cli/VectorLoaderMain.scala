package scholarchain.storage.cli

import scholarchain.core.config.{ConfigError, ConfigLoader, ConfigValues, VectorLoadSettings}
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.aws.S3Adapters
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{LedgerLayout, RetryPolicy}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.{KeyLayout, ObjectStoreSummaryTextCheck}
import scholarchain.storage.vectors.{
  DynamoVectorLoadLedger,
  S3VectorsRunLoader,
  VectorLayout,
  VectorLoadReport,
  VectorWriterCredential,
  WriterVectorConnection
}

/** Entry point of the VECTOR loader (ECS one-off task, role `vector`): loads one Spark run into the
  * five S3 Vectors indexes with [[S3VectorsRunLoader]], embedding each summary text with Titan
  * through the configured model.
  *
  * {{{
  * java -cp /app/app.jar scholarchain.storage.cli.VectorLoaderMain --output-root s3://<curated bucket>/graph/env=<env>/scope=<scope>/run=<run dir>
  * }}}
  *
  * Inputs: `load-manifests/s3vectors.json` (`spark-load-manifest-v3`), its Parquet table
  * `semantic/summaries`, and the summary texts the RUN loader wrote with `--with-summary-texts`
  * (the loader refuses to advance its pointer without them). The five indexes must already exist
  * (Terraform creates them; this loader only verifies them). The embedding model, dimension and
  * metric are `models.embedding_*`; the reject tolerance is `storage.vector_max_rejects`.
  *
  * Embedding work goes through an in-process queue (the loader enqueues references and drains them
  * itself); the SQS queue and its dead-letter queue are not used by this entry point yet.
  *
  * Idempotent: a vector is embedded only when its key is new or its model ID or version differs
  * (content hash plus model version), so a rerun of the same run makes zero embedding calls, zero
  * puts and no pointer call (exit 0). Bounded: batches of at most the S3 Vectors limits, one retry
  * layer ([[RetryPolicy]]), rejected vectors counted and capped by the tolerance. ONE LOAD PER
  * (environment, run scope) AT A TIME. Exit codes: [[LoaderExit]].
  */
object VectorLoaderMain:
  val Name = "vector-loader"

  /** The role the vector loader task is meant to run as. It is recorded on the connection only and
    * never used to authenticate (the adapter uses the process's own credentials). It is derived
    * from the account and the deployment names, because core has no key for it.
    */
  def recordedRole(c: CommonLoaderSettings): Either[String, CredentialRef] =
    CredentialRef
      .parse(
        s"arn:aws:iam::${c.aws.accountId}:role/scholarchain-${c.environment.wire}-" +
          s"${c.runScope.wire}-vector-loader-task"
      )
      .left
      .map(_ => "aws.account_id is not usable to name the vector loader role")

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
    LoaderRunner.start(Name, out, args, allowSummaryTexts = false, config, LoaderConfig.vector) {
      (parsed, s) =>
        val built = adapters()
        try execute(parsed, s, built, out, retry)
        finally built.close()
    }

  private def execute(
      args: LoaderArgs,
      s: VectorLoaderSettings,
      ad: LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy
  ): Int =
    val c = s.common
    val keys = new KeyLayout(c.storage, c.environment, c.runScope)
    val loader =
      for
        vectorLayout <- VectorLayout
          .checked(c.vectorBucket, c.environment, c.runScope)
          .left
          .map(_ =>
            Fail(LoaderExit.Config, "stores.vector_bucket is not acceptable for the vector layout")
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
        model <- EmbeddingModelIdentity
          .fromSettings(s.embedding)
          .left
          .map(_ => Fail(LoaderExit.Config, "the models.embedding_* settings are not acceptable"))
        role <- recordedRole(c).left.map(Fail(LoaderExit.Config, _))
        rows <- ad.tableReader().left.map(Fail(LoaderExit.NoTableReader, _))
        objects <- ad
          .objects(c.aws, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 client", _))
        dynamo <- ad
          .dynamo(c.aws, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the DynamoDB client", _))
        write <- ad
          .vectors(c.aws, new WriterVectorConnection(VectorWriterCredential(role)), c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 Vectors client", _))
        embedder <- ad
          .embedder(c.aws, model, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the embedding client", _))
        store = S3Adapters.retrying(objects, retry)
      yield new S3VectorsRunLoader(
        store,
        rows,
        vectorLayout,
        write.admin,
        write.port,
        embedder,
        dynamo,
        ledgerLayout,
        new DynamoVectorLoadLedger(dynamo, ledgerLayout, retry),
        new ObjectStoreSummaryTextCheck(store, keys),
        retry,
        settings = VectorLoadSettings(s.maxRejects)
      )
    loader match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right(l) =>
        val attempt = l.load(args.outputRoot)
        attempt.result match
          case Left(e) =>
            out.storageError(Name, e)
            out.error(
              Name,
              s"rejected=${attempt.rejections.size} ledger=${LoaderRunner.ledgerWord(attempt.ledger)}"
            )
            LoaderExit.of(e)
          case Right(r) =>
            report(out, r)
            LoaderRunner.ledgerCode(Name, out, r.ledger)

  /** Counts and identifiers only: no text, no metadata. At most [[MaxRejectLines]] rejected vectors
    * are listed, by stage, code and key (a summary ID).
    */
  private def report(out: LoaderOut, r: VectorLoadReport): Unit =
    val c = r.counts
    out.info(
      Name,
      s"loaded run=${r.runId} created=${c.created} reembedded=${c.reembedded} " +
        s"metadataRewritten=${c.metadataRewritten} unchanged=${c.unchanged} " +
        s"embedCalls=${r.embedCalls} putCalls=${r.putCalls} retries=${r.retries} " +
        s"rejected=${r.rejectedTotal} deadLettered=${r.queueDeadLettered} " +
        s"pointerGeneration=${r.pointer.generation} pointerStep=${r.pointerStep} " +
        s"ledger=${LoaderRunner.ledgerWord(r.ledger)}"
    )
    r.rejected.take(MaxRejectLines).foreach { x =>
      val key = StorageError.ascii(x.key.getOrElse("none")).take(200)
      out.info(Name, s"rejected stage=${x.stage} code=${StorageError.ascii(x.code)} key=$key")
    }

  val MaxRejectLines = 20
