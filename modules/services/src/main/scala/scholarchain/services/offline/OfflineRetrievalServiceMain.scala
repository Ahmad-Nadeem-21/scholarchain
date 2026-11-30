package scholarchain.services.offline

import java.io.{InputStream, PrintStream}
import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

import scholarchain.core.config.{
  AwsSettings,
  ConfigError,
  ConfigLoader,
  ConfigValues,
  DataPlaneSettings
}
import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}
import scholarchain.rag.offline.api.{
  OfflinePorts,
  OfflineRetrievalApp,
  PortsFactory,
  PortsRequest,
  Refusal,
  SpendHook,
  VectorPorts
}
import scholarchain.services.wiring.{AwsWiring, OfflineSpendGuard, VectorReaders}
import scholarchain.storage.StorageError
import scholarchain.storage.aws.{AwsProfileName, FailureRedaction, VectorAdapters}
import scholarchain.storage.cli.{LocalLoadConfig, LocalLoadEvidence, LocalLoadSettings}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.modelcall.{
  Billing,
  RequestBudget,
  TitanTextEmbedder,
  TokenCountingEmbedder
}
import scholarchain.storage.neptune.CredentialRef
import scholarchain.storage.s3.RuntimeKeys
import scholarchain.storage.spend.{
  QuotaLock,
  SpendActivity,
  SpendBudget,
  SpendLedger,
  SpendPaths,
  SpendRecord
}
import scholarchain.storage.vectors.{
  LoadPricing,
  ReadOnlyVectorConnection,
  TokenEstimator,
  VectorLayout,
  VectorPointerReader,
  VectorQueryBounds,
  VectorQueryPort,
  VectorReaderCredential,
  VectorRunPointer
}

/** The clients the offline retrieval needs, and nothing else: the S3 Vectors READ side and the
  * Titan embedder. There is deliberately no object-store, DynamoDB, Neptune or model-converse
  * method, so no other AWS client can be built by this program (n2 of review-report-07: see
  * [[OfflineRetrievalServiceMain.NotUsedOffline]]). A production implementation builds real
  * clients; a test supplies fakes.
  */
trait OfflineAdapters:
  def vectors(
      aws: AwsSettings,
      connection: ReadOnlyVectorConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], VectorReaders]

  def embedder(
      aws: AwsSettings,
      model: EmbeddingModelIdentity,
      callTimeoutMs: Int
  ): Either[Vector[String], TokenCountingEmbedder]

  /** Releases every client built so far. Safe to call more than once. */
  def close(): Unit

/** The production adapters (review M1: all AWS client construction for the offline retrieval lives
  * here, in `services`, and not in `rag`). They use the process's own credentials (the SDK default
  * provider chain: the caller's `AWS_PROFILE`); no role is assumed. Building a client makes no
  * call.
  */
final class AwsOfflineAdapters extends OfflineAdapters:
  private val closers = ArrayBuffer.empty[() => Unit]

  private def track[A](a: A)(release: A => Unit): A =
    synchronized { closers += (() => release(a)) }
    a

  def vectors(
      aws: AwsSettings,
      connection: ReadOnlyVectorConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], VectorReaders] =
    VectorAdapters
      .readSide(aws, connection, callTimeoutMs)
      .map(s => track(s)(_.close()))
      .map(s => VectorReaders(s.executor, s.admin))

  def embedder(
      aws: AwsSettings,
      model: EmbeddingModelIdentity,
      callTimeoutMs: Int
  ): Either[Vector[String], TokenCountingEmbedder] =
    TitanTextEmbedder.fromConfig(aws, model, callTimeoutMs).map(e => track(e)(_.close()))

  def close(): Unit =
    val all = synchronized {
      val copy = closers.toVector
      closers.clear()
      copy
    }
    all.foreach(c =>
      try c()
      catch case NonFatal(_) => ()
    )

/** The clock, pricing, rate limiter and clients of one run, replaceable by a test. */
final case class OfflineRuntime(
    adapters: () => OfflineAdapters = () => new AwsOfflineAdapters,
    budget: Int => Either[String, RequestBudget] = n => RequestBudget.system(n),
    profileName: () => Option[String] = () => AwsProfileName.current(),
    pricing: LoadPricing = LoadPricing.RecordedUnverified,
    now: () => String = () => Instant.now().toString,
    retry: RetryPolicy = RetryPolicy.Default,
    // the laptop opt-in for the redacted cause chain (human decision 1); a test replaces it
    enableRedaction: Seq[String] => Unit = values =>
      FailureRedaction.enableForLaptopMain(register = values)
)

/** The options this entry point owns (rag never sees them). */
final case class OfflineServiceOptions(
    spendLedger: Either[String, Path],
    quotaLock: Either[String, Path],
    outDir: Option[Path],
    newSpendLedger: Boolean = false
)

/** The composition root of the OFFLINE Experiment E retriever (work order P16-V2-SV1, human
  * decision M1 option a on review-07). rag's [[OfflineRetrievalApp]] is ports-only; every AWS
  * client of the offline retrieval is built here and handed to rag as ports.
  *
  * {{{
  * java -cp <services runtime classpath> scholarchain.services.offline.OfflineRetrievalServiceMain \
  *   --serve --graph-run-dir <dir> --key-index <file> --vector-run-id <run id> --out-dir <dir>
  * }}}
  *
  * Arguments for rag pass through unchanged (see [[scholarchain.rag.offline.OfflineArgs]]). This
  * program adds three, each with a JVM system property fallback so the Python bridge (which
  * forwards only fixed arguments) needs no change: the bridge puts `SCHOLARCHAIN_E_JAVA_OPTS` on
  * the JVM command line, so `-Dscholarchain.offline.outDir=<dir>` works (no space in a path). The
  * services runtime reads no environment variable directly (WiringSpec); a system property is a JVM
  * option, not an environment read.
  *   - `--out-dir <dir>` or `-Dscholarchain.offline.outDir`: the retriever's output directory (a
  *     live session needs it: it is the `runDir` of every ledger line)
  *   - `--spend-ledger <file>` or `-Dscholarchain.offline.spendLedger` (an ABSOLUTE path; a
  *     relative one is exit 3; the default is [[SpendPaths.defaultLedger]], anchored at the
  *     repository root, and no root means exit 5 on a live session)
  *   - `--quota-lock <file>` or `-Dscholarchain.offline.quotaLock` (same rules, default
  *     [[SpendPaths.defaultLock]])
  *   - `--out-dir` must be absolute too (relative: exit 3)
  *   - `--new-spend-ledger` or `-Dscholarchain.offline.newSpendLedger=true`: acknowledges that a
  *     LIVE session starts a NEW ledger (the file does not exist). Without it a missing ledger is
  *     exit 5, before the lock and any client (the loader's rule).
  *
  * A dry run (`--dry-run`) and a graph-only session (`--no-aws`) never call the factory below: no
  * client is built, no lock is taken, no ledger is opened, and no credential is needed.
  *
  * LIVE sessions (`--serve` with `--vector-run-id`): rag calls the factory once, after its local
  * inputs are read. In this order, with no AWS client built before the first four steps pass:
  *   1. the configuration (the loader's own keys, `SCHOLARCHAIN_*` through [[ConfigLoader]]);
  *   1. the exclusive Titan [[QuotaLock]] (held for the whole session, released by the ports'
  *      `close`; busy gives exit 5);
  *   1. the persistent [[SpendLedger]] of the USD 0.50 budget `phase16-v2`, re-read after the lock
  *      was taken; a ledger with nothing left gives exit 5;
  *   1. the clients (S3 Vectors read side, Titan), the model identity check, and the vector port
  *      opened over a STATIC pointer pinned to `--vector-run-id` and the key index's windows. No
  *      pointer is read or written anywhere (no DynamoDB client exists here).
  *
  * MONEY. The [[SpendHook]] asks `ledger.admit` before every wire call and refuses (no call) when
  * the cap would be passed. What was spent is recorded AFTER each call: Titan with the tokens the
  * service billed (`titan-billed`, `titan-unusable-billed`, `titan-unusable-estimated`), and every
  * QueryVectors WIRE call (retries of the port included) as `s3vectors-query`, all with activity
  * `retrieval` and `runDir` = the absolute `--out-dir`. Prices are
  * [[LoadPricing.RecordedUnverified]] (the loader's): Titan `titanUsd(tokens)`; one QueryVectors
  * call `queryPerMillion / 1,000,000 + queryPerTbProcessed * QueryProcessedBytesBound / 1 TB`. The
  * prices are UNVERIFIED and the program says so.
  *
  * CREDENTIALS (review m6, human decision 4). Every AWS call uses the CALLER'S OWN profile
  * credentials. No role is assumed. The role named below as `intendedRole` is a provenance label
  * only (the role a deployed reader would have). The profile is the human's admin SSO profile
  * (normally `scholarchain`), which is NOT least-privilege: no least-privilege operator profile
  * exists (docs/limitations.md section 10). The banner records the profile NAME and
  * `leastPrivilege=false`. Read-only access is enforced by the types (only the read side of S3
  * Vectors is built), not by the profile or by an assumed role.
  *
  * Exit codes: rag's (0 ok, 2 configuration or input, 3 arguments, 4 a client or port could not be
  * opened, 5 refused, 6 vector modes without ports, 9 unexpected). `sys.exit` is called only in
  * [[main]].
  */
object OfflineRetrievalServiceMain:
  val Name = "offline-retrieval"

  /** The text ledger programs use for the retrieval's holder note. */
  val LockProgram = "retrieval"

  /** n2 (review-report-07): the ordinary-S3 bucket and table-prefix values handed to
    * [[RuntimeKeys]]. [[ExecutorVectorQueryPort.open]] demands a [[RuntimeKeys]] only to build the
    * text REFERENCE of a hit (a location string, never read). Offline retrieval reads no summary
    * text, and [[OfflineAdapters]] has no object-store method, so no S3 call can ever name this
    * value: the adapters type makes the use unrepresentable. The value is explicit and says what it
    * is, instead of a placeholder that looks like a real bucket.
    */
  val NotUsedOffline: String = "not-used-offline"

  /** Assumed upper bound of the vector data one QueryVectors call processes, for the per-call price
    * only: 1 GB (decimal). The whole of the five indexes is far below it (10,000 vectors of 1,024
    * float32 values are about 41 MB), so the charge is an over-estimate, never an under-estimate.
    */
  val QueryProcessedBytesBound: BigDecimal = LoadPricing.BytesPerGb

  /** Rag's own bound plus the Titan quota ceiling: never more than 55 requests per minute. */
  val MaxRequestsPerMinute: Int = 55

  val PropOutDir = "scholarchain.offline.outDir"
  val PropSpendLedger = "scholarchain.offline.spendLedger"
  val PropQuotaLock = "scholarchain.offline.quotaLock"
  val PropNewSpendLedger = "scholarchain.offline.newSpendLedger"

  def main(args: Array[String]): Unit =
    sys.exit(
      run(
        args.toSeq,
        ConfigLoader.loadFromSystem(),
        sys.props.toMap,
        System.in,
        System.out,
        System.err
      )
    )

  def run(
      args: Seq[String],
      config: Either[Vector[ConfigError], ConfigValues],
      props: Map[String, String],
      in: InputStream,
      out: PrintStream,
      err: PrintStream,
      runtime: OfflineRuntime = OfflineRuntime()
  ): Int =
    parseOptions(args, props) match
      case Left(message) =>
        OfflineRetrievalApp.log(err, message)
        3
      case Right((options, rest)) =>
        OfflineRetrievalApp.run(
          rest,
          in,
          out,
          err,
          Some(factory(config, options, runtime))
        )

  private val OwnFlags: Set[String] = Set("--out-dir", "--spend-ledger", "--quota-lock")
  private val NewLedgerFlag = "--new-spend-ledger"

  /** Takes this program's three value flags out of the arguments; the rest go to rag. */
  def parseOptions(
      args: Seq[String],
      props: Map[String, String],
      from: Path = Paths.get("").toAbsolutePath
  ): Either[String, (OfflineServiceOptions, Seq[String])] =
    def go(
        rest: List[String],
        flags: Map[String, String],
        kept: Vector[String]
    ): Either[String, (Map[String, String], Vector[String])] =
      rest match
        case Nil => Right((flags, kept))
        case NewLedgerFlag :: tail =>
          if flags.contains(NewLedgerFlag) then Left(s"$NewLedgerFlag is given twice")
          else go(tail, flags + (NewLedgerFlag -> "true"), kept)
        case f :: tail if OwnFlags.contains(f) =>
          if flags.contains(f) then Left(s"$f is given twice")
          else
            tail match
              case v :: more if !v.startsWith("--") && v.nonEmpty && v.length <= 4096 =>
                go(more, flags + (f -> v), kept)
              case _ => Left(s"$f needs a value")
        case other :: tail => go(tail, flags, kept :+ other)
    go(args.toList, Map.empty, Vector.empty).flatMap { (flags, kept) =>
      def pick(flag: String, prop: String): Option[String] =
        flags.get(flag).orElse(props.get(prop).map(_.trim).filter(_.nonEmpty))
      def checked(raw: Option[String], what: String): Either[String, Unit] =
        raw.fold(Right(()))(r =>
          SpendPaths.resolveExplicit(r).map(_ => ()).left.map(m => s"$what: $m")
        )
      val ledgerRaw = pick("--spend-ledger", PropSpendLedger)
      val lockRaw = pick("--quota-lock", PropQuotaLock)
      val outRaw = pick("--out-dir", PropOutDir)
      for
        _ <- checked(ledgerRaw, "--spend-ledger")
        _ <- checked(lockRaw, "--quota-lock")
        out <- outRaw match
          case None => Right(None)
          case Some(r) => SpendPaths.resolveExplicit(r).map(Some(_)).left.map(m => s"--out-dir: $m")
      yield (
        OfflineServiceOptions(
          SpendPaths.resolve(ledgerRaw, SpendPaths.defaultLedger, from),
          SpendPaths.resolve(lockRaw, SpendPaths.defaultLock, from),
          out,
          flags.contains(NewLedgerFlag) ||
            props.get(PropNewSpendLedger).map(_.trim).contains("true")
        ),
        kept
      )
    }

  /** The price of one QueryVectors wire call (see the class comment). */
  def queryCallUsd(pricing: LoadPricing): BigDecimal =
    pricing.queryPerMillion / 1000000 +
      pricing.queryPerTbProcessed * QueryProcessedBytesBound / LoadPricing.BytesPerTb

  /** The ports factory rag calls for a live session. Builds nothing until it is called. */
  def factory(
      config: Either[Vector[ConfigError], ConfigValues],
      options: OfflineServiceOptions,
      runtime: OfflineRuntime
  ): PortsFactory = request =>
    try open(config, options, runtime, request)
    catch
      case NonFatal(e) => Left((9, s"unexpected ${e.getClass.getSimpleName} while opening ports"))

  private[offline] def newLedgerRefusal(path: Path): String =
    s"the spend ledger $path does not exist. If this is the FIRST live session of budget " +
      s"${SpendBudget.Id} and nothing has been spent, repeat the same command with " +
      "--new-spend-ledger (or -Dscholarchain.offline.newSpendLedger=true) added (it only " +
      "acknowledges that a new ledger starts at USD 0). If anything was spent before, the " +
      "ledger is missing or the path is wrong: do NOT pass it, find the ledger first (a new " +
      "ledger would start a fresh USD 0.50 cap)"

  private[offline] val newLedgerNote: String =
    "NOTE no spend ledger exists at that path: a LIVE session refuses unless --new-spend-ledger " +
      "(or -Dscholarchain.offline.newSpendLedger=true) is added (only when nothing was spent " +
      "before; otherwise the path is wrong and the ledger must be found first)"

  private def intendedRole(s: LocalLoadSettings) =
    CredentialRef.parse(
      s"arn:aws:iam::${s.aws.accountId}:role/scholarchain-${s.environment.wire}-${s.runScope.wire}-offline-local-reader"
    ).left.map(_ => "aws.account_id is not usable to name the intended reader role")

  private def open(
      config: Either[Vector[ConfigError], ConfigValues],
      options: OfflineServiceOptions,
      rt: OfflineRuntime,
      req: PortsRequest
  ): Either[(Int, String), OfflinePorts] =
    val log = req.log
    for
      settings <- config.flatMap(LocalLoadConfig.apply).left.map(es =>
        (2, "invalid configuration for keys: " + es.map(_.key).distinct.mkString(", "))
      )
      // laptop opt-in, once, after the configuration is resolved and before any client is built
      _ = rt.enableRedaction(Seq(settings.vectorBucket, settings.aws.accountId))
      layout <- VectorLayout.checked(settings.vectorBucket, settings.environment, settings.runScope)
        .left.map(_ => (2, "stores.vector_bucket is not acceptable for the vector layout"))
      model <- EmbeddingModelIdentity.fromSettings(settings.embedding)
        .left.map(_ => (2, "the models.embedding_* settings are not acceptable"))
      role <- intendedRole(settings).left.map(m => (2, m))
      outDir <- options.outDir.toRight(
        (
          3,
          "a live session needs --out-dir (or -Dscholarchain.offline.outDir): the spend ledger records it"
        )
      )
      bounds <- VectorQueryBounds.of(req.maxVectorTopK)
        .left.map(_ => (2, "limits.maxVectorTopK is not acceptable for the vector port"))
      budget <- rt.budget(math.min(req.requestsPerMinute, MaxRequestsPerMinute))
        .left.map(m => (2, m))
      keys <- RuntimeKeys.from(
        DataPlaneSettings(NotUsedOffline, NotUsedOffline, settings.vectorBucket, NotUsedOffline),
        settings.environment,
        settings.runScope
      ).left.map(_ => (2, "the key layout could not be built"))
      ledgerPath <- options.spendLedger.left.map(m => (5, m))
      lockPath <- options.quotaLock.left.map(m => (5, m))
      // the loader's rule: a LIVE session never starts a new ledger by accident
      _ <- Either.cond(
        Files.exists(ledgerPath) || options.newSpendLedger,
        (),
        (5, newLedgerRefusal(ledgerPath))
      )
      _ = if !Files.exists(ledgerPath) then log(newLedgerNote)
      // the lock before the ledger before any client (a busy lock means no client at all)
      lock <- QuotaLock.tryAcquire(lockPath, LockProgram).left.map(r => (5, r.message))
      ports <- afterLock(
        settings,
        layout,
        model,
        role,
        outDir,
        bounds,
        budget,
        keys,
        lock,
        ledgerPath,
        rt,
        req
      )
        .left.map { failure =>
          lock.close()
          failure
        }
    yield
      log(s"quota lock taken: ${lock.path}")
      ports

  private def afterLock(
      s: LocalLoadSettings,
      layout: VectorLayout,
      model: EmbeddingModelIdentity,
      role: CredentialRef,
      outDir: Path,
      bounds: VectorQueryBounds,
      budget: RequestBudget,
      keys: RuntimeKeys,
      lock: QuotaLock,
      ledgerPath: Path,
      rt: OfflineRuntime,
      req: PortsRequest
  ): Either[(Int, String), OfflinePorts] =
    val log = req.log
    val pricing = rt.pricing
    for
      ledger <- SpendLedger.open(ledgerPath, SpendBudget.MaxUsd, rt.now)
        .left.map(e => (5, e.message.take(300)))
      _ <- ledger.refresh().left.map(e => (5, e.message.take(300)))
      _ = report(s, rt, req, role, ledgerPath, ledger)
      _ <- Either.cond(
        ledger.remaining > 0,
        (),
        (
          5,
          s"the spend cap of budget ${SpendBudget.Id} is used up (USD ${ledger.total}); no call is made"
        )
      )
      pointer <- VectorRunPointer
        .of(req.vectorRunId, 1L, "offline-local-session", model, req.windows)
        .left.map(e =>
          (
            5,
            s"--vector-run-id or the key index windows are not acceptable: ${e.message.take(200)}"
          )
        )
      adapters = rt.adapters()
      opened <-
        openPort(adapters, s, layout, model, role, bounds, keys, pointer, outDir, ledger, pricing)
          .left.map { failure =>
            adapters.close()
            failure
          }
    yield
      val (port, embedder, wireCalls, sink) = opened
      val hook = new LedgerSpendHook(ledger, pricing, sink)
      OfflinePorts(
        vector = Some(VectorPorts(port, embedder, budget, req.vectorRunId, Some(wireCalls))),
        indexNames = layout.allIndexes.map(_.name),
        spend = hook,
        close = () =>
          try
            adapters.close()
            log(
              s"spend ledger now USD ${ledger.total.setScale(6, BigDecimal.RoundingMode.UP)} of " +
                s"${ledger.capUsd} (retrieval USD " +
                s"${ledger.totalFor(SpendActivity.Retrieval).setScale(6, BigDecimal.RoundingMode.UP)}); " +
                s"this session wrote ${sink.written} ledger lines" +
                (if sink.failed then "; A LEDGER WRITE FAILED, check the ledger by hand" else "")
            )
          finally
            lock.close()
            log("quota lock released")
      )

  private val CauseSep = " || cause: "
  private val MaxHeadChars = 1000
  private val MaxCauseLines = 5

  /** A store error's text for the console: the head (at most 1000 characters), then one line per
    * cause level (at most 5; storage already redacted and bounded each level). Without the opt-in
    * the message has no cause part, so only the head is printed.
    */
  private[offline] def failureText(message: String): String =
    val parts = message.split(java.util.regex.Pattern.quote(CauseSep), -1).toVector
    val causes = parts.tail.take(MaxCauseLines)
    (parts.head.take(MaxHeadChars) +: causes.map(c => s"  cause $c")).mkString("\n")

  private def openPort(
      adapters: OfflineAdapters,
      s: LocalLoadSettings,
      layout: VectorLayout,
      model: EmbeddingModelIdentity,
      role: CredentialRef,
      bounds: VectorQueryBounds,
      keys: RuntimeKeys,
      pointer: VectorRunPointer,
      outDir: Path,
      ledger: SpendLedger,
      pricing: LoadPricing
  ): Either[(Int, String), (VectorQueryPort, TextEmbedder, () => Int, LedgerSink)] =
    val sink = new LedgerSink(ledger, outDir.toString)
    for
      readers <- adapters
        .vectors(s.aws, new ReadOnlyVectorConnection(VectorReaderCredential(role)), s.callTimeoutMs)
        .left.map(p =>
          (4, "the S3 Vectors client could not be built: " + p.mkString("; ").take(300))
        )
      titan <- adapters.embedder(s.aws, model, s.callTimeoutMs)
        .left.map(p =>
          (4, "the embedding client could not be built: " + p.mkString("; ").take(300))
        )
      // a query vector must come from the model the vectors were made with (law 3)
      _ <- Either.cond(
        titan.model == model,
        (),
        (2, "the embedder's identity is not the configured embedding model")
      )
      opened <- AwsWiring
        .openOfflineVectorPort(
          readers,
          new StaticPointer(layout, pointer),
          layout,
          keys,
          bounds,
          RetryPolicy.Default,
          OfflineSpendGuard(
            queryCallUsd(pricing),
            ledger.admit,
            () => sink.failed,
            () => sink.record("s3vectors-query", 0L, 1L, queryCallUsd(pricing))
          )
        )
        .left.map(e =>
          (
            if e.transient then 4 else 5,
            s"the vector port could not be opened: ${failureText(e.message)}"
          )
        )
    yield
      val (port, wireCalls) = opened
      (port, new LedgerEmbedder(titan, sink, pricing), wireCalls, sink)

  private def report(
      s: LocalLoadSettings,
      rt: OfflineRuntime,
      req: PortsRequest,
      role: CredentialRef,
      ledgerPath: Path,
      ledger: SpendLedger
  ): Unit =
    val log = req.log
    log(
      s"aws profile=${rt.profileName().getOrElse("(AWS_PROFILE not set: default credential chain)")} " +
        s"region=${s.aws.region} vector bucket: from SCHOLARCHAIN_VECTOR_BUCKET (set) environment=${s.environment.wire} runScope=${s.runScope.wire}"
    )
    log(
      "credentials: the AWS calls use the caller's own profile credentials (the profile named " +
        "above). No role is assumed; the role named as intendedRole is a provenance label only. " +
        "Only the read side of S3 Vectors and the Titan client are built."
    )
    log(
      s"awsProfile=${rt.profileName().getOrElse("(not set)")} leastPrivilege=false: " +
        LocalLoadEvidence.LeastPrivilegeNote
    )
    log(
      s"intendedRole=${role.reference.substring(role.reference.lastIndexOf('/') + 1)} (a provenance label only; the account ID is not printed)"
    )
    log(
      s"vector run pinned to ${req.vectorRunId} (static pointer over ${req.windows.size} windows; " +
        "no pointer is read or written)"
    )
    val p = rt.pricing
    log(s"pricing ${p.verification}; sources=${p.sources.mkString(" ")}")
    if !p.isVerified then
      log(
        "WARNING prices UNVERIFIED - human re-check required: the figures are recorded list " +
          "prices, not read from the AWS documentation; compare them with the sources above and " +
          "set LoadPricing.verifiedOn"
      )
    if s.aws.region != p.region then
      log(
        s"WARNING the configured region ${s.aws.region} is not the region the prices are for " +
          s"(${p.region}); the spend figures may be wrong"
      )
    log(
      s"per-call prices: titan USD ${p.titanPer1kInputTokens} per 1k input tokens (billed tokens); " +
        s"QueryVectors USD ${queryCallUsd(p).setScale(9, BigDecimal.RoundingMode.UP)} per wire call " +
        s"(queryPerMillion + queryPerTbProcessed over an assumed $QueryProcessedBytesBound bytes)"
    )
    log(
      s"spend ledger=${ledgerPath.toAbsolutePath.normalize} budget=${SpendBudget.Id} " +
        s"recordedUsd=${ledger.total.setScale(6, BigDecimal.RoundingMode.UP)} cap=${ledger.capUsd} " +
        s"(vector-load=${ledger.totalFor(SpendActivity.VectorLoad).setScale(6, BigDecimal.RoundingMode.UP)} " +
        s"retrieval=${ledger.totalFor(SpendActivity.Retrieval).setScale(6, BigDecimal.RoundingMode.UP)})"
    )

/** A pointer that always answers with the one it was given: nothing is read, nothing is written. */
private final class StaticPointer(layout: VectorLayout, pointer: VectorRunPointer)
    extends VectorPointerReader:
  def environment = layout.environment
  def runScope = layout.runScope
  def current(): Either[StorageError, Option[VectorRunPointer]] = Right(Some(pointer))

/** Writes the retrieval's charges to the persistent ledger, after the calls. A ledger line that
  * cannot be written is a fact the hook acts on: every later charge is refused.
  */
private final class LedgerSink(ledger: SpendLedger, runDir: String):
  private val failedFlag = new AtomicBoolean(false)
  private val lines = new AtomicInteger(0)
  def failed: Boolean = failedFlag.get
  def written: Int = lines.get

  def record(kind: String, tokens: Long, calls: Long, usd: BigDecimal): Unit =
    ledger.record(SpendRecord(SpendActivity.Retrieval, kind, runDir, tokens, calls, usd)) match
      case Right(_) => lines.incrementAndGet(); ()
      case Left(_) => failedFlag.set(true)

/** [[SpendHook]] over the persistent ledger: asks `admit` before every call. */
private final class LedgerSpendHook(ledger: SpendLedger, pricing: LoadPricing, sink: LedgerSink)
    extends SpendHook:
  def charge(activity: String, tokens: Long, calls: Int): Either[Refusal, Unit] =
    if sink.failed then
      Left(Refusal("a spend ledger line could not be written earlier; no further call is made"))
    else
      val usd: Either[Refusal, BigDecimal] = activity match
        case SpendHook.EmbeddingActivity =>
          // rag's estimate is chars/4; the loader's bound is chars/3 (TokenEstimator), so scale up
          val bound = (tokens * 4L + 2L) / 3L // ceil(tokens * 4 / 3)
          Right(pricing.titanUsd(bound) * calls)
        case SpendHook.QueryVectorsActivity =>
          Right(OfflineRetrievalServiceMain.queryCallUsd(pricing) * calls)
        case _ => Left(Refusal("unknown activity; no call is made"))
      usd.flatMap(u => ledger.admit(u).left.map(Refusal(_)))

/** Records what each Titan call was billed, after it (also an answer that was unusable). */
private final class LedgerEmbedder(
    inner: TokenCountingEmbedder,
    sink: LedgerSink,
    pricing: LoadPricing
) extends TextEmbedder:
  def model: EmbeddingModelIdentity = inner.model
  def embed(text: String): Either[ModelCallError, Vector[Float]] =
    val answer = inner.embedBilled(text)
    answer.billing match
      case Billing.Counted(tokens) =>
        sink.record(
          if answer.result.isRight then "titan-billed" else "titan-unusable-billed",
          tokens.toLong,
          1L,
          pricing.titanUsd(tokens.toLong)
        )
      case Billing.AnsweredUncounted =>
        val est = TokenEstimator.estimate(text).toLong
        sink.record("titan-unusable-estimated", est, 1L, pricing.titanUsd(est))
      case Billing.NotBilled => ()
    answer.result.map(_.vector)
