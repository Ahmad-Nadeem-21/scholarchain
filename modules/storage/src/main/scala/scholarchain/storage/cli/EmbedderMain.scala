package scholarchain.storage.cli

import java.time.Duration

import scholarchain.core.config.{
  AwsSettings,
  ConfigError,
  ConfigLoader,
  ConfigValues,
  DeploymentEnvironment,
  EmbeddingModelSettings,
  ProfileSettings,
  Settings
}
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.aws.SqsAdapters
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.modelcall.{RateLimitedEmbedder, RequestBudget}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.KeyLayout
import scholarchain.storage.vectors.{
  EmbedderService,
  EmbedderSettings,
  ObjectStoreEmbeddingTextSource,
  QueueConfig,
  ScopedEmbeddingTextSource,
  VectorIndexGuard,
  VectorLayout,
  VectorWriterCredential,
  WriterVectorConnection
}

/** A tiny, strict flag reader shared by the embedder and enqueue entry points. `--flag value` and
  * `--flag=value`; a boolean flag has no value. A flag may be given once. Messages name flags only,
  * never a value.
  */
private[cli] object FlagArgs:
  def parse(
      args: Seq[String],
      spec: Map[String, Boolean],
      maxValueChars: Int = 64
  ): Either[String, Map[String, String]] =
    @annotation.tailrec
    def loop(rest: List[String], seen: Map[String, String]): Either[String, Map[String, String]] =
      rest match
        case Nil => Right(seen)
        case a :: tail =>
          val eq = a.indexOf('=')
          val name = if eq > 0 && a.startsWith("--") then a.substring(0, eq) else a
          spec.get(name) match
            case None =>
              Left("unknown argument; the arguments are " + spec.keys.toVector.sorted.mkString(" "))
            case Some(_) if seen.contains(name) => Left(s"$name may be given once")
            case Some(true) if eq > 0 && name != a => Left(s"$name takes no value")
            case Some(true) => loop(tail, seen.updated(name, "true"))
            case Some(false) =>
              val (value, more) =
                if name != a then (Some(a.substring(eq + 1)), tail)
                else
                  tail match
                    case v :: m if !v.startsWith("--") => (Some(v), m)
                    case _ => (None, tail)
              value match
                case Some(v) if v.nonEmpty && v.length <= maxValueChars =>
                  loop(more, seen.updated(name, v))
                case _ => Left(s"$name needs exactly one value")
    loop(args.toList, Map.empty)

  def int(
      m: Map[String, String],
      name: String,
      default: Int,
      lo: Int,
      hi: Int
  ): Either[String, Int] =
    m.get(name) match
      case None => Right(default)
      case Some(v) =>
        v.toIntOption.filter(n => n >= lo && n <= hi).toRight(
          s"$name must be a whole number in $lo..$hi"
        )

  def optInt(m: Map[String, String], name: String, lo: Int, hi: Int): Either[String, Option[Int]] =
    m.get(name) match
      case None => Right(None)
      case Some(_) => int(m, name, lo, lo, hi).map(Some(_))

/** The arguments of the embedder service. Every one is optional; the defaults are the Phase 15
  * working values. None of them is a deployment value (buckets, URLs and the model come from the
  * core configuration); the queue ones must match the queue's own settings, which the task verifies
  * at start (`GetQueueAttributes`) and refuses to run against a mismatch.
  *
  * {{{
  * --concurrency <1..8>                   worker threads in the task              (default 2)
  * --receive-batch <1..10>                messages per receive / vectors per put  (default 5)
  * --wait-seconds <0..20>                 long-poll wait                          (default 10)
  * --visibility-timeout-seconds <0..43200> the queue's visibility timeout         (default 300)
  * --max-receive-count <1..1000>          the queue's redrive maxReceiveCount     (default 3)
  * --max-depth <1..120000>                queue depth bound used by the config    (default 100000)
  * --transient-backoff-seconds <0..3600>  hide time after a transient fault       (default 10)
  * --poison-backoff-seconds <0..3600>     hide time of a poison message           (default 20)
  * --idle-exit-seconds <0..86400>         exit 0 after this long without work     (default: never)
  * --metrics-interval-seconds <1..3600>   metrics line interval                   (default 30)
  * --shutdown-grace-seconds <0..300>      how long SIGTERM waits for the drain    (default 25)
  * --max-requests-per-minute <1..6000>    Titan call budget of THIS TASK, no burst (default: none)
  * }}}
  *
  * The Titan quota is 60 requests per minute for the whole account, so the budget is per task: with
  * `n` tasks give each `floor(60 / n)` or less (13 per task for 4 tasks, D-07 item 14).
  */
final case class EmbedderArgs(
    concurrency: Int,
    receiveBatch: Int,
    waitSeconds: Int,
    visibilitySeconds: Int,
    maxReceiveCount: Int,
    maxDepth: Int,
    transientBackoffSeconds: Int,
    poisonBackoffSeconds: Int,
    idleExitSeconds: Option[Int],
    metricsSeconds: Int,
    graceSeconds: Int,
    maxRequestsPerMinute: Option[Int] = None
):
  def settings: EmbedderSettings = EmbedderSettings(
    concurrency,
    receiveBatch,
    Duration.ofSeconds(transientBackoffSeconds.toLong),
    Duration.ofSeconds(poisonBackoffSeconds.toLong),
    if waitSeconds == 0 then Duration.ofSeconds(1) else Duration.ZERO,
    idleExitSeconds.map(s => Duration.ofSeconds(s.toLong)),
    EmbedderSettings.Default.maxConsecutiveReceiveFailures,
    Duration.ofSeconds(metricsSeconds.toLong)
  )

object EmbedderArgs:
  val Flags: Map[String, Boolean] = Vector(
    "--concurrency",
    "--receive-batch",
    "--wait-seconds",
    "--visibility-timeout-seconds",
    "--max-receive-count",
    "--max-depth",
    "--transient-backoff-seconds",
    "--poison-backoff-seconds",
    "--idle-exit-seconds",
    "--metrics-interval-seconds",
    "--shutdown-grace-seconds",
    VectorLoadOptions.MaxRequestsFlag
  ).map(_ -> false).toMap

  def parse(args: Seq[String]): Either[String, EmbedderArgs] =
    import FlagArgs.*
    for
      m <- FlagArgs.parse(args, Flags)
      concurrency <- int(m, "--concurrency", 2, 1, EmbedderSettings.MaxConcurrency)
      batch <- int(m, "--receive-batch", 5, 1, 10)
      wait <- int(m, "--wait-seconds", 10, 0, SqsAdapters.MaxWaitSeconds)
      visibility <- int(m, "--visibility-timeout-seconds", 300, 0, 43200)
      receives <- int(m, "--max-receive-count", 3, 1, 1000)
      depth <- int(m, "--max-depth", 100000, 1, 120000)
      transient <- int(m, "--transient-backoff-seconds", 10, 0, 3600)
      poison <- int(m, "--poison-backoff-seconds", 20, 0, 3600)
      idle <- optInt(m, "--idle-exit-seconds", 0, 86400)
      metrics <- int(m, "--metrics-interval-seconds", 30, 1, 3600)
      grace <- int(m, "--shutdown-grace-seconds", 25, 0, 300)
      budget <- m.get(VectorLoadOptions.MaxRequestsFlag)
        .fold[Either[String, Option[Int]]](Right(None))(VectorLoadOptions.requests(_).map(Some(_)))
    yield EmbedderArgs(
      concurrency,
      batch,
      wait,
      visibility,
      receives,
      depth,
      transient,
      poison,
      idle,
      metrics,
      grace,
      budget
    )

/** What the embedder task reads from the core configuration: the same keys as core's
  * `EmbeddingWorker` runtime profile (environment, run scope, `aws.*`, the data-plane buckets and
  * table prefix, `models.embedding_*`, `stores.embedding_queue_url`, optional
  * `stores.embedding_dlq_url`) and the per-call timeout `runtime.stage_timeout_ms`.
  */
final case class EmbedderTaskSettings(
    environment: DeploymentEnvironment,
    runScope: RunScope,
    aws: AwsSettings,
    curatedBucket: String,
    vectorBucket: String,
    callTimeoutMs: Int,
    embedding: EmbeddingModelSettings,
    queueUrl: String,
    deadLetterQueueUrl: Option[String]
)

object EmbedderConfig:
  def embedder(v: ConfigValues): Either[Vector[ConfigError], EmbedderTaskSettings] =
    val env = Settings.environment(v)
    val scope = Settings.runScope(v)
    val aws = Settings.aws(v)
    val data = ProfileSettings.dataPlane(v)
    val runtime = Settings.runtimeBounds(v)
    val embedding = Settings.embedding(v)
    val queue = ProfileSettings.embeddingQueueUrl(v)
    val dlq = ProfileSettings.optionalEmbeddingDlqUrl(v)
    val errors = Vector(env, scope, aws, data, runtime, embedding, queue, dlq)
      .flatMap(_.left.getOrElse(Vector.empty)).distinct
    if errors.nonEmpty then Left(errors)
    else
      Right(
        EmbedderTaskSettings(
          env.toOption.get,
          scope.toOption.get,
          aws.toOption.get,
          data.toOption.get.curatedBucket,
          data.toOption.get.vectorBucket,
          runtime.toOption.get.stageTimeoutMs,
          embedding.toOption.get,
          queue.toOption.get,
          dlq.toOption.get
        )
      )

/** Entry point of the EMBEDDER service (ECS service, role `embedding-worker`): consumes the
  * embedding work queue with [[EmbedderService]] and writes the vectors the batch loader would
  * write, with the same keys and metadata.
  *
  * {{{
  * java -cp /app/app.jar scholarchain.storage.cli.EmbedderMain [flags, see EmbedderArgs]
  * }}}
  *
  * Start: arguments, configuration, the five S3 Vectors indexes (read only, [[VectorIndexGuard]]:
  * they must exist, carry the claim and fit the model; this task never creates an index), and the
  * queue's own settings (visibility timeout and redrive policy against the flags). Any mismatch
  * stops the task before it receives a message. Then it runs until SIGTERM (the shutdown hook stops
  * the service: no new receive, finished work written and acknowledged, the rest released), an idle
  * exit (only with `--idle-exit-seconds`), or a fatal storage error.
  *
  * Output: `scholarchain-embedder: ...` lines on stdout: a start line, a `metrics ...` line every
  * metrics interval and at the end, `poison ...` lines (code, summary ID, receive count; never a
  * text), and `fatal ...` lines. Exit codes: [[LoaderExit]] (0 clean stop or idle exit; 2 config; 3
  * usage; 4 adapters; 5 refused or fatal storage error; 6 transient).
  */
object EmbedderMain:
  val Name = "embedder"

  /** The role the embedder task runs as, recorded on the connection only (never used to
    * authenticate). It is the Terraform `<prefix>-embedder-task` role.
    */
  def recordedRole(
      accountId: String,
      env: DeploymentEnvironment,
      scope: RunScope
  ): Either[String, CredentialRef] =
    CredentialRef
      .parse(
        s"arn:aws:iam::$accountId:role/scholarchain-${env.wire}-${scope.wire}-embedder-task"
      )
      .left
      .map(_ => "aws.account_id is not usable to name the embedder role")

  def main(args: Array[String]): Unit =
    sys.exit(
      run(args.toSeq, ConfigLoader.loadFromSystem(), () => new AwsLoaderAdapters, LoaderOut.system)
    )

  /** Registers the SIGTERM hook: it stops the service and waits up to `graceSeconds` for the drain.
    */
  def installShutdownHook(service: EmbedderService, graceSeconds: Int): Unit =
    val drain: Runnable = () =>
      service.stop()
      service.awaitStopped(graceSeconds * 1000L)
      ()
    Runtime.getRuntime.addShutdownHook(new Thread(drain, "embedder-shutdown"))

  def run(
      args: Seq[String],
      config: Either[Vector[ConfigError], ConfigValues],
      adapters: () => LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy = RetryPolicy.Default,
      onStart: (EmbedderService, Int) => Unit = installShutdownHook
  ): Int =
    LoaderRunner.guarded(Name, out) {
      EmbedderArgs.parse(args) match
        case Left(message) =>
          out.error(Name, message)
          LoaderExit.Usage
        case Right(a) =>
          config.flatMap(EmbedderConfig.embedder) match
            case Left(errors) =>
              out.error(
                Name,
                "invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", ")
              )
              LoaderExit.Config
            case Right(s) =>
              val built = adapters()
              try execute(a, s, built, out, retry, onStart)
              finally built.close()
    }

  private def execute(
      a: EmbedderArgs,
      s: EmbedderTaskSettings,
      ad: LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy,
      onStart: (EmbedderService, Int) => Unit
  ): Int =
    val prepared =
      for
        layout <- VectorLayout
          .checked(s.vectorBucket, s.environment, s.runScope)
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
        role <- recordedRole(s.aws.accountId, s.environment, s.runScope)
          .left.map(Fail(LoaderExit.Config, _))
        objects <- ad
          .objects(s.aws, s.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 client", _))
        write <- ad
          .vectors(s.aws, new WriterVectorConnection(VectorWriterCredential(role)), s.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the S3 Vectors client", _))
        budget <- (a.maxRequestsPerMinute match
          case None => Right(None)
          case Some(n) =>
            RequestBudget.system(n).map(Some(_)).left.map(Fail(LoaderExit.Usage, _))
        ): Either[Fail, Option[RequestBudget]]
        rawEmbedder <- ad
          .embedder(s.aws, model, s.callTimeoutMs)
          .left
          .map(LoaderRunner.adapterProblems("the embedding client", _))
        embedder = budget.fold(rawEmbedder)(b => new RateLimitedEmbedder(rawEmbedder, b))
        queue <- ad
          .workQueue(
            s.aws,
            WorkQueueSpec(
              s.queueUrl,
              s.deadLetterQueueUrl,
              queueConfig,
              a.waitSeconds,
              Some(a.poisonBackoffSeconds)
            ),
            s.callTimeoutMs
          )
          .left
          .map(LoaderRunner.adapterProblems("the work queue client", _))
        _ <- VectorIndexGuard
          .verifyAll(write.admin, layout, model)
          .left
          .map(e =>
            Fail(LoaderExit.of(e), s"vector indexes: ${e.message.take(LoaderOut.MaxMessageChars)}")
          )
        _ <- queue.verify().left.map(e =>
          Fail(LoaderExit.of(e), s"work queue: ${e.message.take(LoaderOut.MaxMessageChars)}")
        )
      yield new EmbedderService(
        queue.queue,
        embedder,
        new ScopedEmbeddingTextSource(
          new ObjectStoreEmbeddingTextSource(objects),
          s.curatedBucket,
          KeyLayout.summaryTextPrefix(s.environment)
        ),
        write.port,
        layout,
        a.settings,
        retry,
        log = line => out.info(Name, line)
      ) -> (model, budget)
    prepared match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right((service, (model, budget))) =>
        out.info(
          Name,
          s"started concurrency=${a.concurrency} receiveBatch=${a.receiveBatch} " +
            s"waitSeconds=${a.waitSeconds} visibilitySeconds=${a.visibilitySeconds} " +
            s"maxReceiveCount=${a.maxReceiveCount} model=${StorageError.ascii(model.fingerprint)} " +
            s"queue=${SqsAdapters.queueName(s.queueUrl)} " +
            s"maxRequestsPerMinute=${a.maxRequestsPerMinute.fold("none")(_.toString)}"
        )
        onStart(service, a.graceSeconds)
        val outcome = service.run()
        budget.foreach(b => out.info(Name, s"budget ${b.stats.line}"))
        out.info(Name, s"stopped reason=${StorageError.ascii(outcome.reason)}")
        outcome.fatal match
          case Some(e) =>
            out.storageError(Name, e)
            LoaderExit.of(e)
          case None => LoaderExit.Ok
