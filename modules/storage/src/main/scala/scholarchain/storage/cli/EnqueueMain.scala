package scholarchain.storage.cli

import java.time.Duration

import scholarchain.core.config.{ConfigError, ConfigLoader, ConfigValues, ProfileSettings}
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.aws.S3Adapters
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.{KeyLayout, ObjectStoreSummaryTextCheck}
import scholarchain.storage.vectors.{
  EmbeddingEnqueuer,
  EnqueueReport,
  Holdout,
  HoldoutMode,
  QueueConfig,
  VectorLayout,
  VectorWriterCredential,
  WriterVectorConnection
}

/** The arguments of the enqueue entry point.
  *
  * {{{
  * --output-root <s3://bucket/prefix/run=...>   Spark's run directory (required)
  * --max-items <1..20000>                       most work items to send (required)
  * --ignore-stored                              enqueue also records whose vector is stored unchanged
  * --max-depth <1..120000>                      queue depth bound (default 100000)
  * --visibility-timeout-seconds <0..43200>      the queue's lease (default 300; used for the config)
  * --max-receive-count <1..1000>                the queue's redrive count (default 3; same)
  * --holdout-modulus <2..1000000>               with --only-holdout: the hold-out rule's modulus
  * --only-holdout                               enqueue ONLY the held-out records (sha256(key) mod m == 0),
  *                                              the exact set the vector loader skips with the same
  *                                              --holdout-modulus (experiment C)
  * --only-keys-file <path>                      enqueue only the vector keys listed in the file (S1 priority list)
  * }}}
  */
final case class EnqueueArgs(
    outputRoot: String,
    maxItems: Int,
    ignoreStored: Boolean,
    maxDepth: Int,
    visibilitySeconds: Int,
    maxReceiveCount: Int,
    holdoutModulus: Option[Int] = None,
    onlyHoldout: Boolean = false,
    onlyKeysFile: Option[String] = None
)

object EnqueueArgs:
  val Flags: Map[String, Boolean] = Map(
    "--output-root" -> false,
    "--max-items" -> false,
    "--ignore-stored" -> true,
    "--max-depth" -> false,
    "--visibility-timeout-seconds" -> false,
    "--max-receive-count" -> false,
    VectorLoadOptions.HoldoutFlag -> false,
    "--only-holdout" -> true,
    VectorLoadOptions.KeysFileFlag -> false
  )

  def parse(args: Seq[String]): Either[String, EnqueueArgs] =
    for
      m <- FlagArgs.parse(args, Flags, LoaderArgs.MaxArgChars)
      root <- m.get("--output-root")
        .filter(u =>
          u.nonEmpty && u.length <= LoaderArgs.MaxArgChars &&
            scholarchain.storage.s3.S3Location.parse(u).isRight
        )
        .toRight("--output-root is required and must be an s3://bucket/prefix location")
      max <- m.get("--max-items")
        .flatMap(_.toIntOption)
        .filter(n => n >= 1 && n <= EmbeddingEnqueuer.MaxItems)
        .toRight(
          s"--max-items is required and must be a whole number in 1..${EmbeddingEnqueuer.MaxItems}"
        )
      depth <- FlagArgs.int(m, "--max-depth", 100000, 1, 120000)
      visibility <- FlagArgs.int(m, "--visibility-timeout-seconds", 300, 0, 43200)
      receives <- FlagArgs.int(m, "--max-receive-count", 3, 1, 1000)
      holdout <- m.get(VectorLoadOptions.HoldoutFlag)
        .fold[Either[String, Option[Int]]](Right(None))(VectorLoadOptions.holdout(_).map(Some(_)))
      _ <- Either.cond(
        !m.contains("--only-holdout") || holdout.isDefined,
        (),
        s"--only-holdout needs ${VectorLoadOptions.HoldoutFlag}"
      )
      keys <- VectorLoadOptions.of(
        m.view.filterKeys(_ == VectorLoadOptions.KeysFileFlag).toMap
      ).map(_.onlyKeysFile)
    yield EnqueueArgs(
      root,
      max,
      m.contains("--ignore-stored"),
      depth,
      visibility,
      receives,
      holdout,
      m.contains("--only-holdout"),
      keys
    )

/** Entry point of the ENQUEUE mode of the vector path (ECS one-off task, role `vector`, the vector
  * loader's own task role: it reads the run and the indexes and may send to the work queue): sends
  * one work item per capped semantic summary of a Spark run to the embedding work queue, for the
  * embedder service ([[EmbedderMain]]) to consume. See [[EmbeddingEnqueuer]] for the message, the
  * order, the bound and the idempotency.
  *
  * {{{
  * java -cp /app/app.jar scholarchain.storage.cli.EnqueueMain --output-root s3://<curated bucket>/graph/env=<env>/scope=<scope>/run=<run dir> --max-items <n>
  * }}}
  *
  * Configuration: the vector loader's keys plus `stores.embedding_queue_url`. Output: one
  * `scholarchain-enqueue: enqueued ...` line with counts only. Exit codes: [[LoaderExit]].
  */
object EnqueueMain:
  val Name = "enqueue"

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
    LoaderRunner.guarded(Name, out) {
      EnqueueArgs.parse(args) match
        case Left(message) =>
          out.error(Name, message)
          LoaderExit.Usage
        case Right(a) =>
          val settings =
            for
              v <- config
              vector <- LoaderConfig.vector(v)
              queue <- ProfileSettings.embeddingQueueUrl(v)
              dlq <- ProfileSettings.optionalEmbeddingDlqUrl(v)
            yield (vector, queue, dlq)
          settings match
            case Left(errors) =>
              out.error(
                Name,
                "invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", ")
              )
              LoaderExit.Config
            case Right((s, queueUrl, dlq)) =>
              val built = adapters()
              try execute(a, s, queueUrl, dlq, built, out, retry)
              finally built.close()
    }

  private def execute(
      a: EnqueueArgs,
      s: VectorLoaderSettings,
      queueUrl: String,
      dlq: Option[String],
      ad: LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy
  ): Int =
    val c = s.common
    val keys = new KeyLayout(c.storage, c.environment, c.runScope)
    val enqueuer =
      for
        layout <- VectorLayout
          .checked(c.vectorBucket, c.environment, c.runScope)
          .left
          .map(_ =>
            Fail(LoaderExit.Config, "stores.vector_bucket is not acceptable for the vector layout")
          )
        model <- EmbeddingModelIdentity
          .fromSettings(s.embedding)
          .left
          .map(_ => Fail(LoaderExit.Config, "the models.embedding_* settings are not acceptable"))
        queueConfig <- QueueConfig
          .of(a.maxDepth, a.maxReceiveCount, Duration.ofSeconds(a.visibilitySeconds.toLong))
          .left
          .map(e => Fail(LoaderExit.Usage, e.message))
        role <- VectorLoaderMain.recordedRole(c).left.map(Fail(LoaderExit.Config, _))
        rows <- ad.tableReader().left.map(Fail(LoaderExit.NoTableReader, _))
        objects <- ad
          .objects(c.aws, c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 client", _))
        write <- ad
          .vectors(c.aws, new WriterVectorConnection(VectorWriterCredential(role)), c.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 Vectors client", _))
        queue <- ad
          .workQueue(
            c.aws,
            WorkQueueSpec(queueUrl, dlq, queueConfig, 0, None),
            c.callTimeoutMs
          )
          .left
          .map(LoaderRunner.adapterProblems("the work queue client", _))
        store = S3Adapters.retrying(objects, retry)
        selection <- VectorLoaderMain
          .selectionOf(VectorLoadOptions(None, a.holdoutModulus, a.onlyKeysFile), store)
          .map(sel =>
            if a.onlyHoldout then
              sel.copy(holdout = a.holdoutModulus.map(m => Holdout(m, HoldoutMode.Only)))
            else sel
          )
          .left
          .map(Fail(LoaderExit.Usage, _))
      yield new EmbeddingEnqueuer(
        store,
        rows,
        layout,
        write.admin,
        write.port,
        model,
        new ObjectStoreSummaryTextCheck(store, keys),
        queue.queue,
        retry,
        selection
      )
    enqueuer match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right(e) =>
        e.enqueue(a.outputRoot, a.maxItems, a.ignoreStored) match
          case Left(err) =>
            out.storageError(Name, err)
            LoaderExit.of(err)
          case Right(r) =>
            report(out, r)
            LoaderExit.Ok

  /** Counts only. */
  private def report(out: LoaderOut, r: EnqueueReport): Unit =
    out.info(
      Name,
      s"enqueued run=${r.runId} maxItems=${r.maxItems} enqueued=${r.enqueued} " +
        s"duplicates=${r.duplicates} alreadyStored=${r.alreadyStored} " +
        s"skippedMetadata=${r.skippedMetadata} recordsInRun=${r.recordsInRun} " +
        s"sendCalls=${r.sendCalls} retries=${r.retries} largestMessageBytes=${r.largestMessageBytes} " +
        s"deselected=${r.deselected} allowlistUnmatched=${r.allowlistUnmatched}"
    )
