package scholarchain.rag.offline

import java.io.{BufferedReader, InputStreamReader, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Paths

import scala.util.control.NonFatal

/** The arguments of the offline retriever.
  *
  * {{{
  * --serve | --dry-run             exactly one
  * --graph-run-dir <dir>           the local Spark run (holds load-manifests/neptune.json)      required
  * --key-index <file>              key-index.jsonl of the relevance labels                      required
  * --vector-run-id <run id>        the S3 Vectors run to read (every query is filtered to it)   required unless --no-aws
  * --no-aws                        graph-only session: no vector ports, vector modes refuse
  * --queries <file>               dry run: queries.jsonl                                       required with --dry-run
  * --limit <n>                    dry run: the first n queries only
  * --modes <a,b,c>                dry run: graph-only, vector-only, rank-fusion, fused (default all four)
  * --k <n>                        dry run: top-k to plan for (default 10)
  * }}}
  */
final case class OfflineArgs(
    serve: Boolean,
    graphRunDir: String,
    keyIndex: String,
    vectorRunId: Option[String],
    noAws: Boolean,
    queries: Option[String],
    limit: Option[Int],
    modes: Vector[OfflineMode],
    k: Int
)

object OfflineArgs:
  private val Flags: Map[String, Boolean] = Map(
    "--serve" -> true,
    "--dry-run" -> true,
    "--no-aws" -> true,
    "--graph-run-dir" -> false,
    "--key-index" -> false,
    "--vector-run-id" -> false,
    "--queries" -> false,
    "--limit" -> false,
    "--modes" -> false,
    "--k" -> false
  )
  val MaxArgChars: Int = 4096

  def parse(args: Seq[String]): Either[String, OfflineArgs] =
    def collect(
        rest: List[String],
        acc: Map[String, Option[String]]
    ): Either[String, Map[String, Option[String]]] =
      rest match
        case Nil => Right(acc)
        case flag :: tail =>
          Flags.get(flag) match
            case None => Left(s"unknown argument ${flag.take(40)}")
            case Some(_) if acc.contains(flag) => Left(s"$flag is given twice")
            case Some(true) => collect(tail, acc + (flag -> None))
            case Some(false) =>
              tail match
                case v :: more if !v.startsWith("--") && v.length <= MaxArgChars =>
                  collect(more, acc + (flag -> Some(v)))
                case _ => Left(s"$flag needs a value")
    for
      m <- collect(args.toList, Map.empty)
      serve = m.contains("--serve")
      dry = m.contains("--dry-run")
      _ <- Either.cond(serve != dry, (), "give exactly one of --serve and --dry-run")
      graph <- m.get("--graph-run-dir").flatten.toRight("--graph-run-dir is required")
      index <- m.get("--key-index").flatten.toRight("--key-index is required")
      noAws = m.contains("--no-aws")
      run = m.get("--vector-run-id").flatten
      _ <- Either.cond(
        dry || noAws || run.isDefined,
        (),
        "--vector-run-id is required unless --no-aws"
      )
      _ <- Either.cond(
        !(noAws && run.isDefined),
        (),
        "--no-aws and --vector-run-id exclude each other"
      )
      limit <- m.get("--limit").flatten match
        case None => Right(None)
        case Some(v) =>
          v.toIntOption.filter(
            _ >= 1
          ).map(n => Right(Some(n))).getOrElse(Left("--limit must be a positive whole number"))
      k <- m.get("--k").flatten match
        case None => Right(10)
        case Some(v) =>
          v.toIntOption.filter(_ >= 1).toRight("--k must be a positive whole number")
      modes <- m.get("--modes").flatten match
        case None => Right(OfflineMode.values.toVector)
        case Some(v) =>
          v.split(",").toVector.foldLeft[Either[String, Vector[OfflineMode]]](Right(Vector.empty)) {
            (acc, w) =>
              acc.flatMap(done =>
                OfflineMode.parse(w).toRight(s"unknown mode '${w.take(30)}'").map(done :+ _)
              )
          }
      queries = m.get("--queries").flatten
      _ <- Either.cond(serve || queries.isDefined, (), "--queries is required with --dry-run")
    yield OfflineArgs(serve, graph, index, run, noAws, queries, limit, modes.distinct, k)

/** The application: argument handling, local inputs, the dry run and the stdio serve loop, over
  * PORTS the caller supplies. rag builds no AWS client (P16-V2-R2, decision 1).
  *
  * {{{
  * OfflineRetrievalApp.run(args, in, out, err, portsFactory)
  * }}}
  *
  * `--dry-run` loads the local data, prints the planned call counts and a graph probe, and needs no
  * ports. `--serve` answers the JSON-lines protocol on stdin and stdout ([[OfflineProtocol]]),
  * which the Python bridge (`modules/rag/tools/offline_retriever_bridge.py`) drives for
  * `experiments/E/tools/run_retrieval.py`. With `--no-aws` the session is graph-only and the
  * factory is not called. With `--vector-run-id` the factory is called once, after the local inputs
  * are read, and it must return the opened ports; with no factory (the rag-only main) the session
  * ends with exit code 6 and a clear message.
  *
  * Calls made through the ports use the CALLER's own credentials (the profile the services entry
  * point's SDK chain finds). rag names no role, bucket or profile.
  *
  * Do NOT run a retrieval session at the same time as the vector loader: the two share the Titan
  * quota (60 requests per minute for the account) and each process keeps its own 55-per-minute
  * budget. The services entry point guards this with storage's lock; rag only documents it.
  *
  * Exit codes: 0 ok, 2 configuration or input, 3 arguments, 4 and 5 from the factory, 6 vector
  * modes without ports, 9 unexpected.
  */
object OfflineRetrievalApp:
  def log(err: PrintStream, text: String): Unit = err.println(s"[offline-retrieval] $text")

  def run(
      args: Seq[String],
      in: java.io.InputStream,
      out: PrintStream,
      err: PrintStream,
      factory: Option[PortsFactory]
  ): Int =
    OfflineArgs.parse(args) match
      case Left(m) =>
        log(err, m)
        3
      case Right(a) =>
        try execute(a, in, out, err, factory)
        catch
          case NonFatal(e) =>
            log(err, s"unexpected ${e.getClass.getSimpleName}")
            9

  private def execute(
      a: OfflineArgs,
      in: java.io.InputStream,
      out: PrintStream,
      err: PrintStream,
      factory: Option[PortsFactory]
  ): Int =
    val loaded =
      for
        settings <- OfflineSettings.load().left.map(_.mkString("; "))
        keys <- KeyIndex.read(Paths.get(a.keyIndex))
        graph <- LocalGraphIndex.load(Paths.get(a.graphRunDir))
      yield (settings, keys, graph)
    loaded match
      case Left(m) =>
        log(err, s"input problem: $m")
        2
      case Right((settings, keys, graph)) =>
        log(
          err,
          s"graph run ${graph.runId}; ${keys.size} vector keys; settings ${settings.configVersion}; " +
            s"graph tables ${graph.sizes.toVector.sortBy(_._1).map((n, c) => s"$n=$c").mkString(" ")}"
        )
        val graphSide = new GraphOnlyRetriever(graph, keys, settings.limits.graphSearchDepth)
        if a.serve then serve(a, settings, keys, graph, graphSide, in, out, err, factory)
        else dry(a, settings, graph, graphSide, out, err)

  private def dry(
      a: OfflineArgs,
      settings: OfflineSettings,
      graph: LocalGraphIndex,
      graphSide: GraphOnlyRetriever,
      out: PrintStream,
      err: PrintStream
  ): Int =
    OfflineQuery.readFile(Paths.get(a.queries.get)) match
      case Left(m) =>
        log(err, m)
        2
      case Right(all) =>
        val qs = a.limit.fold(all)(all.take)
        if a.k > settings.limits.maxK then
          log(err, s"--k ${a.k} is over the limit ${settings.limits.maxK}")
          3
        else
          val probe =
            new OfflineRetriever(settings, Some(graphSide), graph.runId, None, Vector.empty)
          log(err, "dry run: no port is opened and no AWS call is made")
          out.println(ujson.write(
            OfflineDryRun.plan(qs, a.modes, settings, a.k, Some(probe)),
            indent = 2
          ))
          out.flush()
          0

  private def serve(
      a: OfflineArgs,
      settings: OfflineSettings,
      keys: KeyIndex,
      graph: LocalGraphIndex,
      graphSide: GraphOnlyRetriever,
      in: java.io.InputStream,
      out: PrintStream,
      err: PrintStream,
      factory: Option[PortsFactory]
  ): Int =
    val wired: Either[(Int, String), OfflinePorts] =
      if a.noAws then Right(OfflinePorts(None, allIndexNames))
      else
        factory match
          case None =>
            Left((
              6,
              "vector modes need the ports of the services entry point " +
                "(scholarchain.services.offline.OfflineRetrievalServiceMain); this rag-only main " +
                "serves graph-only sessions (--no-aws) and the dry run"
            ))
          case Some(f) =>
            f(PortsRequest(settings, a.vectorRunId.get, keys.windows, m => log(err, m)))
    wired match
      case Left((code, m)) =>
        log(err, m)
        code
      case Right(ports) =>
        try
          val side = ports.vector.map(v =>
            VectorSideAssembly.assemble(v, settings, ports.spend, ports.sleep, ports.clock)
          )
          val retriever =
            new OfflineRetriever(
              settings,
              Some(graphSide),
              graph.runId,
              side,
              ports.indexNames,
              ports.fused
            )
          log(err, s"serving (${if side.isDefined then "vector ports" else "graph-only"})")
          OfflineProtocol.serve(
            new BufferedReader(new InputStreamReader(in, UTF_8)),
            out,
            retriever,
            settings.limits.maxRequestLineChars
          )
          log(err, s"session stats: ${ujson.write(retriever.stats)}")
          0
        finally ports.close()

  private def allIndexNames: Vector[String] =
    scholarchain.storage.vectors.VectorIndexType.values.toVector.map(_.wire)

/** The rag-only entry point: the dry run and graph-only sessions, with no ports at all, so it needs
  * no services jar and no AWS configuration. A vector mode is refused with exit code 6.
  */
object OfflineRetrievalMain:
  def main(args: Array[String]): Unit =
    sys.exit(run(args.toSeq, System.in, System.out, System.err))

  def run(args: Seq[String], in: java.io.InputStream, out: PrintStream, err: PrintStream): Int =
    OfflineRetrievalApp.run(args, in, out, err, None)
