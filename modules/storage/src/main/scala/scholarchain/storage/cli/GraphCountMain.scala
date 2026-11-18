package scholarchain.storage.cli

import scala.util.control.NonFatal

import scholarchain.core.config.{
  AwsSettings,
  ConfigError,
  ConfigLoader,
  ConfigValues,
  DeploymentEnvironment,
  ProfileSettings,
  Settings
}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.aws.S3Adapters
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  GraphScope,
  ReadOnlyGraphConnection,
  ReaderCredential
}
import scholarchain.storage.neptune.read.{
  CountQuery,
  ExecutorGraphReadPort,
  GraphCountExecutor,
  GraphCounts
}
import scholarchain.storage.s3.{ObjectRef, ObjectStore, S3Location}

/** The arguments of the graph count program.
  *
  * {{{
  * --output <s3://bucket/key>        write the TSV to this object (never overwrites); default: stdout
  * --query-timeout-seconds <1..120>  per-query time budget                                (default 120)
  * --max-total-seconds <10..3600>    time budget of the whole run, retries included       (default 1200)
  * }}}
  */
final case class CountArgs(output: Option[String], queryTimeoutMs: Long, totalMs: Long)

object CountArgs:
  private def outputOf(m: Map[String, String]): Either[String, Option[String]] =
    m.get("--output") match
      case None => Right(None)
      case Some(u) =>
        Either.cond(
          u.length <= LoaderArgs.MaxArgChars &&
            S3Location.parse(u).toOption.exists(_.prefix.nonEmpty),
          Some(u),
          "--output must be an s3://bucket/key location"
        )

  val Flags: Map[String, Boolean] =
    Map("--output" -> false, "--query-timeout-seconds" -> false, "--max-total-seconds" -> false)

  def parse(args: Seq[String]): Either[String, CountArgs] =
    for
      m <- FlagArgs.parse(args, Flags, LoaderArgs.MaxArgChars)
      out <- outputOf(m)
      q <- FlagArgs.int(
        m,
        "--query-timeout-seconds",
        (GraphCounts.MaxQueryTimeoutMillis / 1000).toInt,
        (GraphCounts.MinQueryTimeoutMillis / 1000).toInt,
        (GraphCounts.MaxQueryTimeoutMillis / 1000).toInt
      )
      t <- FlagArgs.int(
        m,
        "--max-total-seconds",
        (GraphCounts.DefaultTotalMillis / 1000).toInt,
        (GraphCounts.MinTotalMillis / 1000).toInt,
        (GraphCounts.MaxTotalMillis / 1000).toInt
      )
    yield CountArgs(out, q * 1000L, t * 1000L)

/** What the count program reads from the core configuration: the environment and run scope (the
  * graph must record the same scope), `aws.*`, `stores.neptune_endpoint` and the READ-ONLY role
  * `stores.neptune_reader_role_arn`. A configuration that also holds the Neptune writer role is
  * refused, as for the services profile: this program never receives a write credential.
  */
final case class CountSettings(
    environment: DeploymentEnvironment,
    runScope: RunScope,
    aws: AwsSettings,
    neptuneEndpoint: String,
    readerRoleArn: String
)

object CountConfig:
  val ReaderKey = "stores.neptune_reader_role_arn"
  val WriterKey = "stores.neptune_writer_role_arn"

  def settings(v: ConfigValues): Either[Vector[ConfigError], CountSettings] =
    val env = Settings.environment(v)
    val scope = Settings.runScope(v)
    val aws = Settings.aws(v)
    val endpoint = ProfileSettings.neptuneEndpoint(v)
    val reader: Either[Vector[ConfigError], String] =
      v.get(ReaderKey)
        .filter(_.nonEmpty)
        .toRight(Vector(ConfigError(ReaderKey, "is required: the read-only Neptune role")))
    val writer: Either[Vector[ConfigError], Unit] =
      Either.cond(
        v.get(WriterKey).forall(_.isEmpty),
        (),
        Vector(ConfigError(WriterKey, "must not be set: this program is read-only"))
      )
    val errors = Vector(env, scope, aws, endpoint, reader, writer)
      .flatMap(_.left.getOrElse(Vector.empty))
      .distinct
    if errors.nonEmpty then Left(errors)
    else
      Right(
        CountSettings(
          env.toOption.get,
          scope.toOption.get,
          aws.toOption.get,
          endpoint.toOption.get,
          reader.toOption.get
        )
      )

/** Entry point of the GRAPH COUNT program (ECS one-off task, the read-only api role): counts the
  * nodes per label and the edges per type of a Neptune graph, for the S2 restore gate. It only
  * reads: its Neptune connection is a [[ReadOnlyGraphConnection]] (a writer credential does not
  * type-check), its queries are the closed, parameterless list [[GraphCounts]] (every label and
  * type of the graph model, nothing from a request), and the executor refuses any text that is not
  * a `MATCH ... RETURN`.
  *
  * {{{
  * java -cp /app/app.jar scholarchain.storage.cli.GraphCountMain [--output s3://<curated>/<key>.tsv]
  * }}}
  *
  * Order of work: the graph's recorded scope and current run pointer are read first through
  * [[ExecutorGraphReadPort]]; a graph recorded for another environment or scope, or with no pointer
  * (an empty or unloaded graph), is refused (exit 5) and no count is made. Then one count per node
  * label and per edge type, in the enum order, each bounded by `--query-timeout-seconds` and the
  * whole run by `--max-total-seconds`; a transient fault is retried under [[RetryPolicy]] only
  * while the total budget lasts.
  *
  * Output: one line per label, `kind<TAB>label<TAB>count`, kind `node` or `edge`, labels the wire
  * names of the graph model, all 16 of them (a label with no records is `0`). Nothing is written
  * unless EVERY count succeeded, so a partial file never exists. Stdout holds only these lines (or
  * nothing, with `--output`); every message goes to stderr, with identifiers and counts only. With
  * `--output` the object is written with a conditional put: an existing object with other content
  * is refused, the same content is a no-op.
  *
  * Exit codes ([[LoaderExit]]): 0 every count written; 2 invalid configuration (keys named); 3
  * invalid arguments or output location; 4 a client could not be built; 5 refused (wrong scope, no
  * pointer, an answer that is not a count, an output object that differs); 6 a transient fault or a
  * timeout outlasted the retries or the total budget (nothing written, a rerun is safe); 9
  * unexpected.
  */
object GraphCountMain:
  val Name = "graph-count"

  def main(args: Array[String]): Unit =
    sys.exit(
      run(args.toSeq, ConfigLoader.loadFromSystem(), () => new AwsLoaderAdapters, LoaderOut.system)
    )

  def run(
      args: Seq[String],
      config: Either[Vector[ConfigError], ConfigValues],
      adapters: () => LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy = RetryPolicy.Default,
      clock: () => Long = () => System.nanoTime() / 1000000L
  ): Int =
    LoaderRunner.guarded(Name, out) {
      CountArgs.parse(args) match
        case Left(message) =>
          out.error(Name, message)
          LoaderExit.Usage
        case Right(a) =>
          config.flatMap(CountConfig.settings) match
            case Left(errors) =>
              out.error(
                Name,
                "invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", ")
              )
              LoaderExit.Config
            case Right(s) =>
              val built = adapters()
              try execute(a, s, built, out, retry, clock)
              finally built.close()
    }

  private def execute(
      a: CountArgs,
      s: CountSettings,
      ad: LoaderAdapters,
      out: LoaderOut,
      retry: RetryPolicy,
      clock: () => Long
  ): Int =
    val prepared =
      for
        endpoint <- GraphEndpoint
          .parse(s.neptuneEndpoint)
          .left
          .map(_ => Fail(LoaderExit.Config, "stores.neptune_endpoint is not a valid endpoint"))
        readerRef <- CredentialRef
          .parse(s.readerRoleArn)
          .left
          .map(_ =>
            Fail(LoaderExit.Config, "stores.neptune_reader_role_arn is not an IAM role ARN")
          )
        parts <- ad
          .graphReader(
            s.aws,
            new ReadOnlyGraphConnection(endpoint, ReaderCredential(readerRef)),
            a.queryTimeoutMs.toInt
          )
          .left
          .map(LoaderRunner.adapterProblems("the Neptune reader", _))
        sink <- sinkOf(a, s, ad, retry)
      yield (parts, sink)
    prepared match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right((parts, sink)) =>
        val scope = GraphScope(s.environment, s.runScope)
        ExecutorGraphReadPort.open(parts.queries, scope, retry) match
          case Left(e) =>
            out.storageError(Name, e)
            LoaderExit.of(e)
          case Right(port) =>
            val p = port.pointer
            out.error(
              Name,
              s"graph scope=${s.environment.wire}/${s.runScope.wire} run=${p.runId} " +
                s"generation=${p.generation}"
            )
            counted(parts.counts, a, retry, clock, out) match
              case Left((e, q)) =>
                out.error(Name, s"count of ${q.kind.wire} ${q.label} failed")
                out.storageError(Name, e)
                LoaderExit.of(e)
              case Right(rows) => emit(rows, sink, out)

  private def sinkOf(
      a: CountArgs,
      s: CountSettings,
      ad: LoaderAdapters,
      retry: RetryPolicy
  ): Either[Fail, Option[(String, ObjectStore)]] =
    a.output match
      case None => Right(None)
      case Some(uri) =>
        ad.objects(s.aws, a.queryTimeoutMs.toInt)
          .left
          .map(LoaderRunner.adapterProblems("the S3 client", _))
          .map(o => Some((uri, S3Adapters.retrying(o, retry))))

  /** Every count, or the first failure with the query it belonged to. */
  private def counted(
      counts: GraphCountExecutor,
      a: CountArgs,
      retry: RetryPolicy,
      clock: () => Long,
      out: LoaderOut
  ): Either[(StorageError, CountQuery), Vector[(CountQuery, Long)]] =
    val start = clock()
    def remaining: Long = a.totalMs - (clock() - start)

    @annotation.tailrec
    def one(q: CountQuery, attempt: Int): Either[StorageError, Long] =
      val left = remaining
      if left < GraphCounts.MinQueryTimeoutMillis then
        Left(StorageError.Transient("the total time budget of the count run is used up"))
      else
        val result =
          try counts.count(q, math.min(a.queryTimeoutMs, left))
          catch case NonFatal(e) => Left(StorageError.Transient(e.getClass.getSimpleName))
        result match
          case Left(e) if e.transient && attempt < retry.maxAttempts =>
            out.error(Name, s"transient fault on ${q.kind.wire} ${q.label}, retrying")
            retry.sleep(retry.delayBefore(attempt))
            one(q, attempt + 1)
          case other => other

    GraphCounts.All.foldLeft[Either[(StorageError, CountQuery), Vector[(CountQuery, Long)]]](
      Right(Vector.empty)
    ) { (acc, q) =>
      acc.flatMap(done => one(q, 1).left.map(_ -> q).map(n => done :+ (q -> n)))
    }

  private def emit(
      rows: Vector[(CountQuery, Long)],
      sink: Option[(String, ObjectStore)],
      out: LoaderOut
  ): Int =
    val lines = rows.map((q, n) => s"${q.kind.wire}\t${q.label}\t$n")
    val nodes = rows.filter(_._1.kind.wire == "node").map(_._2).sum
    val edges = rows.filter(_._1.kind.wire == "edge").map(_._2).sum
    sink match
      case None =>
        lines.foreach(out.data)
        out.error(Name, s"counted nodes=$nodes edges=$edges labels=${rows.size}")
        LoaderExit.Ok
      case Some((uri, store)) =>
        val written =
          for
            loc <- S3Location.parse(uri)
            ref <- ObjectRef.of(loc.bucket, loc.prefix)
            _ <- store.putIfAbsent(
              ref,
              (lines.mkString("\n") + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),
              "text/tab-separated-values",
              Map.empty
            )
          yield ()
        written match
          case Right(_) =>
            out.error(Name, s"counted nodes=$nodes edges=$edges labels=${rows.size}; written")
            LoaderExit.Ok
          case Left(e) =>
            out.error(Name, "the counts were made but the output object was not written")
            out.storageError(Name, e)
            LoaderExit.of(e)
