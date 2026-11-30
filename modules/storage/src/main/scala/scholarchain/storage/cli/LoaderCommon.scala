package scholarchain.storage.cli

import java.io.PrintStream

import scala.util.control.NonFatal

import scholarchain.core.config.{
  AwsSettings,
  ConfigError,
  ConfigValues,
  DeploymentEnvironment,
  EmbeddingModelSettings,
  ProfileSettings,
  Settings,
  StorageSettings
}
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{BulkStaging, CauseChain}
import scholarchain.storage.dynamodb.{DynamoStore, LedgerOutcome}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphLoadKeys,
  GraphRowSource,
  GraphTarget,
  WriterGraphConnection
}
import scholarchain.storage.s3.{ObjectStore, S3Location}
import scholarchain.storage.vectors.{VectorIndexAdmin, VectorWritePort, WriterVectorConnection}

/** Process exit codes of the three loader entry points ([[GraphLoaderMain]], [[RunLoaderMain]],
  * [[VectorLoaderMain]]). One table for all three, so a script can branch on it.
  *
  *   - 0 `Ok`: the run is loaded, or was already loaded and nothing changed (idempotent rerun)
  *   - 2 `Config`: the configuration is invalid; the KEYS are printed, never a value
  *   - 3 `Usage`: the arguments are invalid
  *   - 4 `Adapters`: a store client could not be built from the settings; nothing was read or
  *     written
  *   - 5 `Refused`: the load was refused or failed for a reason a rerun does not cure (manifest,
  *     gate, scope, integrity, conflicting content, missing index, rejects over the tolerance).
  *     Read the message before running again.
  *   - 6 `Transient`: a transient fault outlasted the bounded retry. A rerun is safe (idempotent).
  *   - 7 `Stale`: another load moved the pointer first. Rule: ONE LOAD PER (environment, run scope)
  *     AT A TIME. Find the other load; rerun when it is finished.
  *   - 8 `NoTableReader`: this build links no reader for the Spark Parquet tables; nothing was read
  *     or written. Not reachable in this build (the production adapters link
  *     [[scholarchain.storage.tables.ParquetGraphRowSource]]); the code stays defined so that the
  *     table does not renumber and a [[LoaderAdapters]] without a reader still maps to it
  *   - 9 `Unexpected`: an unexpected exception or `LinkageError` such as a native library that
  *     cannot load (its class name is printed, never its message). A `VirtualMachineError` is not
  *     mapped
  *   - 10 `LedgerFailed`: the load itself SUCCEEDED but its RunLedger record could not be written;
  *     a rerun is safe and writes the record
  */
object LoaderExit:
  val Ok = 0
  val Config = 2
  val Usage = 3
  val Adapters = 4
  val Refused = 5
  val Transient = 6
  val Stale = 7
  val NoTableReader = 8
  val Unexpected = 9
  val LedgerFailed = 10

  val All: Vector[Int] =
    Vector(
      Ok,
      Config,
      Usage,
      Adapters,
      Refused,
      Transient,
      Stale,
      NoTableReader,
      Unexpected,
      LedgerFailed
    )

  /** The exit code of a load error. Only `Transient` is transient; only `StaleState` is `Stale`. */
  def of(e: StorageError): Int = e match
    case _: StorageError.StaleState => Stale
    case other if other.transient => Transient
    case _ => Refused

/** The arguments of a loader entry point.
  *
  * {{{
  * --output-root s3://<bucket>/<prefix>/run=<run dir>      (required; also --output-root=<uri>)
  * --with-summary-texts                                     (RunLoaderMain only; optional)
  * }}}
  *
  * The output root is Spark's run directory (the `outputRoot` of its load manifests). Nothing else
  * is an input: all other values come from the core configuration.
  */
final case class LoaderArgs(
    outputRoot: String,
    withSummaryTexts: Boolean,
    tuningOverrides: Map[String, String] = Map.empty,
    vector: VectorLoadOptions = VectorLoadOptions()
)

/** The options only the vector loader takes (D-07 items 4, 14, 15). All are optional and off by
  * default, so a run without them behaves exactly as before.
  *
  * {{{
  * --max-requests-per-minute <1..6000>   Titan call budget of this process (no burst)
  * --holdout-modulus <2..1000000>        do NOT embed the records with sha256(key) mod m == 0
  * --only-keys-file <path>               embed only the vector keys listed in this file
  * }}}
  */
final case class VectorLoadOptions(
    maxRequestsPerMinute: Option[Int] = None,
    holdoutModulus: Option[Int] = None,
    onlyKeysFile: Option[String] = None
)

object VectorLoadOptions:
  val MaxRequestsFlag = "--max-requests-per-minute"
  val HoldoutFlag = "--holdout-modulus"
  val KeysFileFlag = "--only-keys-file"
  val Flags: Set[String] = Set(MaxRequestsFlag, HoldoutFlag, KeysFileFlag)

  /** `--max-requests-per-minute` as a validated number (shared by the embedder's flag). */
  def requests(v: String): Either[String, Int] =
    v.toIntOption
      .filter(n => n >= 1 && n <= scholarchain.storage.modelcall.RequestBudget.MaxPermitsPerMinute)
      .toRight(
        s"$MaxRequestsFlag must be a whole number in " +
          s"1..${scholarchain.storage.modelcall.RequestBudget.MaxPermitsPerMinute}"
      )

  def holdout(v: String): Either[String, Int] =
    v.toIntOption
      .filter(n =>
        scholarchain.storage.vectors.RecordSelection.holdoutProblem(n).isEmpty
      )
      .toRight(
        s"$HoldoutFlag must be a whole number in " +
          s"${scholarchain.storage.vectors.RecordSelection.MinHoldoutModulus}.." +
          s"${scholarchain.storage.vectors.RecordSelection.MaxHoldoutModulus}"
      )

  def of(m: Map[String, String]): Either[String, VectorLoadOptions] =
    for
      r <- m.get(MaxRequestsFlag).fold[Either[String, Option[Int]]](Right(None))(
        requests(_).map(Some(_))
      )
      h <- m.get(HoldoutFlag).fold[Either[String, Option[Int]]](Right(None))(
        holdout(_).map(Some(_))
      )
      f <- m.get(KeysFileFlag) match
        case None => Right(None)
        case Some(p) if p.nonEmpty && p.length <= LoaderArgs.MaxArgChars => Right(Some(p))
        case Some(_) =>
          Left(s"$KeysFileFlag must be a file path of at most ${LoaderArgs.MaxArgChars} characters")
    yield VectorLoadOptions(r, h, f)

  /** Takes the vector flags out of `args`: the rest, and the flag values by name. A flag may be
    * given once, as `--flag value` or `--flag=value`.
    */
  def extract(args: Seq[String]): Either[String, (List[String], Map[String, String])] =
    @annotation.tailrec
    def loop(
        rest: List[String],
        keep: List[String],
        found: Map[String, String]
    ): Either[String, (List[String], Map[String, String])] =
      rest match
        case Nil => Right((keep.reverse, found))
        case a :: tail =>
          val eq = a.indexOf('=')
          val name = if eq > 0 && a.startsWith("--") then a.substring(0, eq) else a
          if !Flags.contains(name) then loop(tail, a :: keep, found)
          else if found.contains(name) then Left(s"$name may be given once")
          else if eq > 0 && name != a then
            loop(tail, keep, found.updated(name, a.substring(eq + 1)))
          else
            tail match
              case v :: more if !v.startsWith("--") && v.length <= LoaderArgs.MaxArgChars =>
                loop(more, keep, found.updated(name, v))
              case _ => Left(s"$name needs exactly one value")
    loop(args.toList, Nil, Map.empty)

object LoaderArgs:
  val OutputRootFlag = "--output-root"
  val SummaryTextsFlag = "--with-summary-texts"
  val MaxArgChars = 1024

  /** The messages name flags only; they never repeat an argument. With `allowGraphTuning` (the
    * graph loader only) the flags of [[GraphLoadKeys.Flags]] are accepted, each once, as
    * `--flag value` or `--flag=value`; they become `tuningOverrides` keyed by configuration key,
    * and win over the configuration. Their values are validated later, with the tuning.
    */
  def parse(
      args: Seq[String],
      allowSummaryTexts: Boolean,
      allowGraphTuning: Boolean = false,
      allowVectorOptions: Boolean = false
  ): Either[String, LoaderArgs] =
    if !allowVectorOptions then parseBase(args, allowSummaryTexts, allowGraphTuning)
    else
      for
        split <- VectorLoadOptions.extract(args)
        options <- VectorLoadOptions.of(split._2)
        base <- parseBase(split._1, allowSummaryTexts, allowGraphTuning, allowVectorOptions)
      yield base.copy(vector = options)

  private def parseBase(
      args: Seq[String],
      allowSummaryTexts: Boolean,
      allowGraphTuning: Boolean,
      vectorHelp: Boolean = false
  ): Either[String, LoaderArgs] =
    def tuningFlag(a: String): Option[String] =
      if !allowGraphTuning then None
      else GraphLoadKeys.Flags.keys.find(f => a == f || a.startsWith(f + "="))
    @annotation.tailrec
    def loop(
        rest: List[String],
        root: Option[String],
        texts: Boolean,
        ov: Map[String, String]
    ): Either[String, LoaderArgs] =
      rest match
        case Nil =>
          root match
            case None => Left(s"$OutputRootFlag is required")
            case Some(uri) =>
              if uri.isEmpty || uri.length > MaxArgChars || S3Location.parse(uri).isLeft then
                Left(s"$OutputRootFlag must be an s3://bucket/prefix location")
              else Right(LoaderArgs(uri, texts, ov))
        case OutputRootFlag :: value :: tail if root.isEmpty && !value.startsWith("--") =>
          loop(tail, Some(value), texts, ov)
        case a :: tail if a.startsWith(OutputRootFlag + "=") && root.isEmpty =>
          loop(tail, Some(a.substring(OutputRootFlag.length + 1)), texts, ov)
        case OutputRootFlag :: _ =>
          Left(s"$OutputRootFlag needs exactly one value and may be given once")
        case SummaryTextsFlag :: tail if allowSummaryTexts && !texts =>
          loop(tail, root, true, ov)
        case a :: _ if a.startsWith(OutputRootFlag + "=") =>
          Left(s"$OutputRootFlag may be given once")
        case a :: tail if tuningFlag(a).isDefined =>
          val flag = tuningFlag(a).get
          val key = GraphLoadKeys.Flags(flag)
          if ov.contains(key) then Left(s"$flag may be given once")
          else if a.startsWith(flag + "=") then
            loop(tail, root, texts, ov.updated(key, a.substring(flag.length + 1)))
          else
            tail match
              case value :: more if !value.startsWith("--") && value.length <= 64 =>
                loop(more, root, texts, ov.updated(key, value))
              case _ => Left(s"$flag needs exactly one value")
        case _ =>
          Left(
            s"unknown or repeated argument; the arguments are $OutputRootFlag <uri>" +
              (if allowSummaryTexts then s" [$SummaryTextsFlag]" else "") +
              (if allowGraphTuning then
                 s" [${GraphLoadKeys.Flags.keys.toVector.sorted.mkString("] [")}]"
               else "") +
              (if vectorHelp then s" [${VectorLoadOptions.Flags.toVector.sorted.mkString("] [")}]"
               else "")
          )
    loop(args.toList, None, false, Map.empty)

/** Where a loader writes its lines. Lines carry the loader name, identifiers and counts. They never
  * carry a secret, a record text or a configuration value.
  */
final class LoaderOut(val stdout: PrintStream, val stderr: PrintStream):
  def info(name: String, line: String): Unit = stdout.println(s"scholarchain-$name: $line")
  def error(name: String, line: String): Unit = stderr.println(s"scholarchain-$name: $line")

  /** One raw data line on stdout, with no prefix (the count program's TSV). */
  def data(line: String): Unit =
    stdout.print(line + "\n") // always LF, so the output is the same on every platform

  /** A storage error as one line. Its text is already ASCII-escaped (see [[StorageError]]); the cut
    * keeps a very long manifest-derived message out of the log.
    */
  def storageError(name: String, e: StorageError): Unit =
    // a client-side SDK fault carries its redacted cause chain after CauseChain.Sep: each level
    // goes on its own line (already bounded to 5 levels of 300 characters)
    val parts = e.message.split(java.util.regex.Pattern.quote(CauseChain.Sep), -1).toVector
    error(name, s"${e.getClass.getSimpleName}: ${parts.head.take(LoaderOut.MaxMessageChars)}")
    parts.tail.foreach(level => error(name, s"  cause $level"))

object LoaderOut:
  val MaxMessageChars = 400
  def system: LoaderOut = new LoaderOut(System.out, System.err)

  /** Ends the process with the exit code (the one place a main needs to leave the JVM). */
  def terminate(code: Int): Nothing = sys.exit(code)

/** The settings every loader needs (`environment`, `run.scope`, `aws.*`, `storage.*`, the table
  * prefix) and the per-call timeout, all from the core configuration.
  *
  * The per-call timeout is `runtime.stage_timeout_ms`: the core key that bounds one downstream
  * stage call. There is no loader-specific key yet (open issue: a `loader.*` section is
  * domain-engineer's).
  */
final case class CommonLoaderSettings(
    environment: DeploymentEnvironment,
    runScope: RunScope,
    aws: AwsSettings,
    storage: StorageSettings,
    tablePrefix: String,
    vectorBucket: String,
    callTimeoutMs: Int
)

final case class GraphLoaderSettings(
    common: CommonLoaderSettings,
    neptuneEndpoint: String,
    writerRoleArn: String,
    bulkLoadRoleArn: String,
    tuningValues: ConfigValues = ConfigValues(Map.empty)
)

final case class VectorLoaderSettings(
    common: CommonLoaderSettings,
    embedding: EmbeddingModelSettings,
    maxRejects: Int
)

/** The configuration views of the loaders (storage's counterpart of core's `RuntimeProfile` views).
  * They read only through core's section readers over [[ConfigValues]]; nothing here reads an
  * environment variable. Every error of every section is reported together; each names a key.
  *
  * Each view validates only the sections its loader uses:
  *   - graph: common + `stores.neptune_endpoint`, `stores.neptune_writer_role_arn`,
  *     `stores.neptune_bulk_load_role_arn`
  *   - run: common
  *   - vector: common + the four `models.embedding_*` keys + `storage.vector_max_rejects`
  */
object LoaderConfig:
  private def collect(parts: Either[Vector[ConfigError], Any]*): Vector[ConfigError] =
    parts.toVector.flatMap(_.left.getOrElse(Vector.empty)).distinct

  private def commonParts(v: ConfigValues) =
    (
      Settings.environment(v),
      Settings.runScope(v),
      Settings.aws(v),
      Settings.storage(v),
      ProfileSettings.dataPlane(v),
      Settings.runtimeBounds(v)
    )

  def common(v: ConfigValues): Either[Vector[ConfigError], CommonLoaderSettings] =
    val (env, scope, aws, storage, data, runtime) = commonParts(v)
    val errors = collect(env, scope, aws, storage, data, runtime)
    if errors.nonEmpty then Left(errors)
    else
      Right(
        CommonLoaderSettings(
          env.toOption.get,
          scope.toOption.get,
          aws.toOption.get,
          storage.toOption.get,
          data.toOption.get.dynamodbTablePrefix,
          data.toOption.get.vectorBucket,
          runtime.toOption.get.stageTimeoutMs
        )
      )

  def graph(v: ConfigValues): Either[Vector[ConfigError], GraphLoaderSettings] =
    val c = common(v)
    val endpoint = ProfileSettings.neptuneEndpoint(v)
    val writer = ProfileSettings.neptuneWriterRoleArn(v)
    val bulk = ProfileSettings.neptuneBulkLoadRoleArn(v)
    val errors = collect(c, endpoint, writer, bulk)
    if errors.nonEmpty then Left(errors)
    else
      Right(
        GraphLoaderSettings(
          c.toOption.get,
          endpoint.toOption.get,
          writer.toOption.get,
          bulk.toOption.get,
          v
        )
      )

  def run(v: ConfigValues): Either[Vector[ConfigError], CommonLoaderSettings] = common(v)

  def vector(v: ConfigValues): Either[Vector[ConfigError], VectorLoaderSettings] =
    val c = common(v)
    val embedding = Settings.embedding(v)
    val rejects = Settings.vectorLoad(v)
    val errors = collect(c, embedding, rejects)
    if errors.nonEmpty then Left(errors)
    else
      Right(
        VectorLoaderSettings(
          c.toOption.get,
          embedding.toOption.get,
          rejects.toOption.get.maxRejects
        )
      )

/** The write side of the vector adapters. */
final case class VectorWriteParts(port: VectorWritePort, admin: VectorIndexAdmin)

/** How to reach the embedding work queue: its URL (`stores.embedding_queue_url`), the optional
  * dead-letter queue URL, the queue's configuration as the task is told it, the long-poll wait, and
  * the lease a body the strict reader refuses is cut to (so the redrive policy reaches
  * `maxReceiveCount` in seconds; `None` leaves the whole lease).
  */
final case class WorkQueueSpec(
    queueUrl: String,
    deadLetterQueueUrl: Option[String],
    config: scholarchain.storage.vectors.QueueConfig,
    waitSeconds: Int,
    malformedBackoffSeconds: Option[Int]
)

/** A work queue adapter with the retry layer already on, and a read-only check of the queue itself
  * (visibility timeout and redrive policy against the configuration).
  */
final case class WorkQueueParts(
    queue: scholarchain.storage.vectors.EmbeddingWorkQueue,
    verify: () => Either[StorageError, Unit]
)

/** Everything a loader builds from settings, behind one seam: [[AwsLoaderAdapters]] in production,
  * fakes in tests. Each method makes no network call and returns the RAW adapter (one wire attempt
  * per call); the entry point adds the one retry layer. A problem text names a setting, never a
  * value.
  */
trait LoaderAdapters:
  def objects(aws: AwsSettings, callTimeoutMs: Int): Either[Vector[String], ObjectStore]
  def dynamo(aws: AwsSettings, callTimeoutMs: Int): Either[Vector[String], DynamoStore]
  def graph(
      aws: AwsSettings,
      connection: WriterGraphConnection,
      staging: BulkStaging,
      bulkLoadRole: CredentialRef,
      callTimeoutMs: Int
  ): Either[Vector[String], GraphTarget]
  def vectors(
      aws: AwsSettings,
      connection: WriterVectorConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], VectorWriteParts]
  def embedder(
      aws: AwsSettings,
      model: EmbeddingModelIdentity,
      callTimeoutMs: Int
  ): Either[Vector[String], TextEmbedder]

  /** The embedding work queue (the SQS adapter in production), for the embedder and enqueue entry
    * points. The default builds none, so the three loaders and their fakes are unaffected.
    */
  def workQueue(
      aws: AwsSettings,
      spec: WorkQueueSpec,
      callTimeoutMs: Int
  ): Either[Vector[String], WorkQueueParts] =
    Left(Vector("this adapter set builds no work queue"))

  /** The read-only graph executors for the count program. The default builds none, so every other
    * entry point and fake is unaffected. `connection` holds a reader credential by type.
    */
  def graphReader(
      aws: AwsSettings,
      connection: scholarchain.storage.neptune.ReadOnlyGraphConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], scholarchain.storage.neptune.read.GraphReaderParts] =
    Left(Vector("this adapter set builds no graph reader"))

  /** The reader of Spark's Parquet tables. `Left` is a fixed text (an adapter set that links no
    * reader); the production adapters return a
    * [[scholarchain.storage.tables.ParquetGraphRowSource]].
    */
  def tableReader(): Either[String, GraphRowSource]

  /** Releases every client built so far. Safe to call more than once. */
  def close(): Unit

/** A refusal inside an entry point: the exit code and a fixed text (a key or a setting name). */
private[cli] final case class Fail(code: Int, text: String)

private[cli] object LoaderRunner:
  /** Runs `body`; an unexpected exception becomes `Unexpected` with the class name only.
    * `LinkageError` (`UnsatisfiedLinkError`, `NoClassDefFoundError`: a native library or class that
    * cannot be loaded, an environment fault) is `NonFatal`'s blind spot and is mapped too, so the
    * JVM does not die with status 1. A `VirtualMachineError` (out of memory, stack overflow) is NOT
    * caught: the JVM flags decide its exit. `finally` blocks in the entry points still release the
    * adapters before this handler runs.
    */
  def guarded(name: String, out: LoaderOut)(body: => Int): Int =
    try body
    catch
      case e: LinkageError =>
        out.error(name, s"unexpected failure (${e.getClass.getSimpleName})")
        LoaderExit.Unexpected
      case NonFatal(e) =>
        out.error(name, s"unexpected failure (${e.getClass.getSimpleName})")
        LoaderExit.Unexpected

  /** Arguments, then configuration, then `body`. The usage and configuration refusals print their
    * KEYS and fixed texts only.
    */
  def start[S](
      name: String,
      out: LoaderOut,
      args: Seq[String],
      allowSummaryTexts: Boolean,
      config: Either[Vector[ConfigError], ConfigValues],
      view: ConfigValues => Either[Vector[ConfigError], S],
      allowGraphTuning: Boolean = false,
      allowVectorOptions: Boolean = false
  )(body: (LoaderArgs, S) => Int): Int =
    guarded(name, out) {
      LoaderArgs.parse(args, allowSummaryTexts, allowGraphTuning, allowVectorOptions) match
        case Left(message) =>
          out.error(name, message)
          LoaderExit.Usage
        case Right(parsed) =>
          config.flatMap(view) match
            case Left(errors) =>
              out.error(
                name,
                "invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", ")
              )
              LoaderExit.Config
            case Right(settings) => body(parsed, settings)
    }

  def adapterProblems(what: String, problems: Vector[String]): Fail =
    Fail(LoaderExit.Adapters, s"$what could not be built: " + problems.mkString("; "))

  def refuse(name: String, out: LoaderOut, f: Fail): Int =
    out.error(name, f.text)
    f.code

  /** Exit code and lines for a ledger outcome of a load that itself succeeded. */
  def ledgerCode(name: String, out: LoaderOut, ledger: LedgerOutcome): Int =
    ledger match
      case LedgerOutcome.Failed(e) =>
        out.error(
          name,
          "the load succeeded but its RunLedger record was not written (rerun is safe): " +
            e.message.take(LoaderOut.MaxMessageChars)
        )
        LoaderExit.LedgerFailed
      case _ => LoaderExit.Ok

  def ledgerWord(l: LedgerOutcome): String = l match
    case LedgerOutcome.NotConfigured => "not-configured"
    case LedgerOutcome.NotRecorded(_) => "not-recorded"
    case LedgerOutcome.Recorded(status, _, _) => s"recorded-$status"
    case LedgerOutcome.Failed(_) => "failed"
