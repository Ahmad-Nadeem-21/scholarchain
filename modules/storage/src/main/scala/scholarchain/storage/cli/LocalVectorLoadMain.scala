package scholarchain.storage.cli

import java.nio.file.{Files, Path, Paths}
import java.time.Instant

import scholarchain.core.config.{
  AwsSettings,
  ConfigError,
  ConfigLoader,
  ConfigValues,
  DeploymentEnvironment,
  EmbeddingModelSettings,
  Settings
}
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.StorageError
import scholarchain.storage.modelcall.RequestBudget
import scholarchain.storage.neptune.{CredentialRef, GraphRowSource}
import scholarchain.storage.s3.ObjectStore
import scholarchain.storage.spend.{
  QuotaLock,
  SpendActivity,
  SpendBudget,
  SpendLedger,
  SpendPaths,
  SpendRecord
}
import scholarchain.storage.tables.ParquetGraphRowSource
import scholarchain.storage.vectors.{
  CostBreakdown,
  CostCap,
  CostGuard,
  LedgerState,
  LoadCost,
  LoadJournal,
  LoadJournalWriter,
  LoadPlan,
  LoadPricing,
  LoadRetry,
  LoadSpend,
  LoadStop,
  LocalLoadOutcome,
  LocalRunReader,
  LocalVectorLoader,
  PlannedUnit,
  VectorIndexGuard,
  VectorIndexType,
  VectorLayout,
  VectorWriterCredential,
  WriterVectorConnection
}

/** The settings the laptop vector load needs, from the core configuration only (a lean view: no
  * table prefix, curated or artifact bucket, because the program touches no DynamoDB table and no
  * ordinary-S3 bucket).
  */
final case class LocalLoadSettings(
    environment: DeploymentEnvironment,
    runScope: RunScope,
    aws: AwsSettings,
    vectorBucket: String,
    embedding: EmbeddingModelSettings,
    maxRejects: Int,
    callTimeoutMs: Int
)

object LocalLoadConfig:
  def apply(v: ConfigValues): Either[Vector[ConfigError], LocalLoadSettings] =
    val env = Settings.environment(v)
    val scope = Settings.runScope(v)
    val aws = Settings.aws(v)
    val embedding = Settings.embedding(v)
    val rejects = Settings.vectorLoad(v)
    val runtime = Settings.runtimeBounds(v)
    val bucket: Either[Vector[ConfigError], String] =
      v.get("stores.vector_bucket").toRight(
        Vector(ConfigError("stores.vector_bucket", "is required (SCHOLARCHAIN_VECTOR_BUCKET)"))
      )
    val errors = Vector[Either[Vector[ConfigError], Any]](
      env,
      scope,
      aws,
      embedding,
      rejects,
      runtime,
      bucket
    ).flatMap(_.left.getOrElse(Vector.empty)).distinct
    if errors.nonEmpty then Left(errors)
    else
      Right(
        LocalLoadSettings(
          env.toOption.get,
          scope.toOption.get,
          aws.toOption.get,
          bucket.toOption.get,
          embedding.toOption.get,
          rejects.toOption.get.maxRejects,
          runtime.toOption.get.stageTimeoutMs
        )
      )

/** The arguments of the laptop vector load.
  *
  * {{{
  * --run-dir <dir>                       the Spark run directory (holds load-manifests/s3vectors.json)   required
  * --out-dir <dir>                       ledger, rejects, retries and summary go here                    required unless --resume-from
  * --resume-from <dir>                   continue the load that lives in <dir> (it becomes the out dir)  (see below)
  * --dry-run                             print the plan and the estimate; make no AWS call and no client
  * --max-requests-per-minute <1..55>     Titan calls per minute, no burst                                (default 55)
  * --max-cost-usd <decimal, at most 0.50> hard stop on the cumulative cost of the whole budget           (default 0.50)
  * --max-vectors <1..10000>              most vectors to load                                            (default 10000)
  * --planned-queries <0..1000000>        retrieval queries the experiment will run (cost estimate only)  (default 1000)
  * --put-batch <1..500>                  vectors per PutVectors call                                     (default 20)
  * --max-rejects <0..100>                rejects tolerated before the load stops                         (default storage.vector_max_rejects)
  * --spend-ledger <file>                 the persistent spend ledger (all out-dirs, all activities)      (default <repo root>/.ops/aws-spend/phase16-v2-spend.jsonl; an explicit path must be ABSOLUTE)
  * --quota-lock <file>                   the exclusive Titan quota lock file of a live run               (default <repo root>/.ops/aws-spend/titan-quota.lock; an explicit path must be ABSOLUTE)
  * --new-spend-ledger                    acknowledge that a LIVE run starts a NEW spend ledger (the file does not exist yet)
  * }}}
  *
  * `--resume-from <dir>`: the spend ledger remembers every output directory a load of the same
  * vector bucket, indexes and embedding model version has used. A NEW `--out-dir` for the same load
  * would start a second resume ledger for the same vectors, so it is refused (exit 5) while an
  * earlier directory is on record. The way to continue is `--resume-from <that dir>` (or
  * `--out-dir <that dir>`, the same thing): the loader then works IN that directory, so resume
  * state stays in one place and is never copied. If both flags are given they must name the same
  * directory.
  */
final case class LocalLoadArgs(
    runDir: String,
    outDir: String,
    dryRun: Boolean,
    requestsPerMinute: Int,
    maxCostUsd: BigDecimal,
    maxVectors: Int,
    plannedQueries: Int,
    putBatch: Int,
    maxRejects: Option[Int],
    spendLedger: Option[String] = None,
    quotaLock: Option[String] = None,
    resumeFrom: Option[String] = None,
    newSpendLedger: Boolean = false
)

object LocalLoadArgs:
  /** The Titan Text Embeddings V2 quota is 60 requests per minute for the account; the load never
    * asks for more than 55, and there is no override.
    */
  val MaxRequestsPerMinute: Int = 55

  private val Spec: Map[String, Boolean] = Map(
    "--run-dir" -> false,
    "--out-dir" -> false,
    "--resume-from" -> false,
    "--dry-run" -> true,
    "--max-requests-per-minute" -> false,
    "--max-cost-usd" -> false,
    "--max-vectors" -> false,
    "--planned-queries" -> false,
    "--put-batch" -> false,
    "--max-rejects" -> false,
    "--spend-ledger" -> false,
    "--quota-lock" -> false,
    "--new-spend-ledger" -> true
  )

  private def canon(p: String): String = Paths.get(p).toAbsolutePath.normalize.toString

  def parse(args: Seq[String]): Either[String, LocalLoadArgs] =
    for
      m <- FlagArgs.parse(args, Spec, LoaderArgs.MaxArgChars)
      run <- m.get("--run-dir").toRight("--run-dir is required")
      out <- (m.get("--out-dir"), m.get("--resume-from")) match
        case (Some(o), Some(r)) =>
          if scala.util.Try(canon(o) == canon(r)).getOrElse(false) then Right(o)
          else
            Left(
              "--out-dir and --resume-from name different directories; --resume-from continues " +
                "the load in that directory, so give only it, or the same path as --out-dir"
            )
        case (Some(o), None) => Right(o)
        case (None, Some(r)) => Right(r)
        case (None, None) => Left("--out-dir (or --resume-from) is required")
      rpm <-
        FlagArgs.int(m, "--max-requests-per-minute", MaxRequestsPerMinute, 1, MaxRequestsPerMinute)
          .left.map(_ =>
            s"--max-requests-per-minute must be a whole number in 1..$MaxRequestsPerMinute (the Titan quota is 60 per minute and has no override)"
          )
      cap <- CostCap.parse(m.get("--max-cost-usd"))
      maxV <- FlagArgs.int(m, "--max-vectors", LoadPlan.MaxVectors, 1, LoadPlan.MaxVectors)
      q <- FlagArgs.int(m, "--planned-queries", 1000, 0, 1000000)
      batch <- FlagArgs.int(m, "--put-batch", 20, 1, 500)
      rej <- FlagArgs.optInt(m, "--max-rejects", 0, 100)
      _ <- m.get("--spend-ledger").fold[Either[String, Unit]](Right(()))(r =>
        SpendPaths.resolveExplicit(r).left.map(e => s"--spend-ledger: $e").map(_ => ())
      )
      _ <- m.get("--quota-lock").fold[Either[String, Unit]](Right(()))(r =>
        SpendPaths.resolveExplicit(r).left.map(e => s"--quota-lock: $e").map(_ => ())
      )
    yield LocalLoadArgs(
      run,
      out,
      m.contains("--dry-run"),
      rpm,
      cap,
      maxV,
      q,
      batch,
      rej,
      m.get("--spend-ledger"),
      m.get("--quota-lock"),
      m.get("--resume-from"),
      m.contains("--new-spend-ledger")
    )

/** Entry point of the LAPTOP vector load (work orders P16-V2-S1 and S2): reads the semantic
  * summaries of one local Spark run, embeds them with Titan Text Embeddings V2 and puts them into
  * the five S3 Vectors indexes, from a developer machine with the caller's own AWS credentials.
  *
  * {{{
  * java -cp <classpath> scholarchain.storage.cli.LocalVectorLoadMain --dry-run --run-dir <run dir> --out-dir <out dir>
  * java -cp <classpath> scholarchain.storage.cli.LocalVectorLoadMain           --run-dir <run dir> --out-dir <out dir>
  * java -cp <classpath> scholarchain.storage.cli.LocalVectorLoadMain           --run-dir <run dir> --resume-from <out dir>
  * }}}
  *
  * Everything deployment-specific comes from the core configuration (environment variables
  * `SCHOLARCHAIN_*`): the Region, the account, the vector bucket, the embedding model. Index names
  * are `<index type>-<env>-<scope>` ([[VectorLayout]]). The AWS profile is the SDK's own
  * (`AWS_PROFILE`); the program prints its NAME and never a credential.
  *
  * CREDENTIALS. The AWS calls use the CALLER'S OWN profile credentials. No role is assumed. The
  * role ARN the program names (`intendedRole`) is a provenance label only: the role this load is
  * meant to correspond to if it ever runs as the ECS task. The profile the human uses should be
  * least-privilege: S3 Vectors `GetIndex`, `PutVectors` (and, for the retrieval, `QueryVectors`) on
  * the one vector bucket and its indexes, and Bedrock `InvokeModel` on the one embedding model.
  *
  * Differences from [[VectorLoaderMain]] (the ECS task), all deliberate: no DynamoDB ledger, no
  * pointer, no ordinary-S3 summary text check. Resume state is the local ledger (see
  * [[LoadJournal]]); nothing but S3 Vectors and Bedrock is called. The loader is therefore not a
  * replacement for the pointer step: readers that serve through the shared current-run pointer do
  * not see these vectors (open issue in the report).
  *
  * MONEY (P16-V2-S2). The cap of USD 0.50 is checked against the persistent [[SpendLedger]] (budget
  * `phase16-v2`), which sums every charge of every activity (this load, the retrieval) in every
  * output directory, so a new `--out-dir` cannot reset it. A live run also takes the exclusive
  * [[QuotaLock]] for its whole length, so two live programs never share the Titan quota. A dry run
  * takes neither the lock nor writes anything.
  *
  * Order: arguments, configuration, the 55 requests/minute and cost-cap bounds, the run (same gate
  * and strict decoder as the S3 loader), the plan, the directory ledger, the spend ledger and the
  * projection (spent + remaining), the load-identity check. A dry run stops there. A live run
  * refuses, with no AWS call, when the projection is over the cap, then takes the lock, re-reads
  * the spend ledger, builds the clients, verifies the five indexes (read only, never created) and
  * loads.
  *
  * Exit codes ([[LoaderExit]]): 0 loaded or nothing to do; 2 configuration; 3 arguments; 4 a client
  * could not be built; 5 refused (gate, projection over the cap, cost cap reached, rejects over the
  * tolerance, missing index, the quota lock held by another live run, another load directory on
  * record); 6 a transient fault outlasted the bounded retry; 9 unexpected.
  */
/** Fixed evidence text of the credentials used by the laptop load (no credential, no ARN). */
object LocalLoadEvidence:
  val LeastPrivilegeNote: String =
    "the profile is the human's admin SSO profile (named by awsProfile, normally 'scholarchain'), " +
      "which is NOT least-privilege because no least-privilege operator profile exists; this is " +
      "the existing disclosed limitation in docs/limitations.md section 10 (Phase 16 v2 " +
      "cross-reference)"

object LocalVectorLoadMain:
  val Name = "local-vector-load"

  def main(args: Array[String]): Unit =
    LoaderOut.terminate(
      run(args.toSeq, ConfigLoader.loadFromSystem(), () => new AwsLoaderAdapters, LoaderOut.system)
    )

  /** The clock, the sleep and the environment of a run, replaceable by a test. */
  final case class Runtime(
      now: () => String = () => Instant.now().toString,
      retry: LoadRetry = LoadRetry.Default,
      budget: Int => Either[String, RequestBudget] = n => RequestBudget.system(n),
      profileName: () => Option[String] = () => scholarchain.storage.aws.AwsProfileName.current(),
      cwd: () => Path = () => Paths.get("").toAbsolutePath,
      rowsOf: ObjectStore => GraphRowSource = s => new ParquetGraphRowSource(s),
      pricing: LoadPricing = LoadPricing.RecordedUnverified
  )

  /** A label for the role this load corresponds to. It is NEVER assumed (see the class comment). */
  private def intendedRole(aws: AwsSettings, e: DeploymentEnvironment, s: RunScope) =
    CredentialRef.parse(
      s"arn:aws:iam::${aws.accountId}:role/scholarchain-${e.wire}-${s.wire}-vector-loader-task"
    ).left.map(_ => "aws.account_id is not usable to name the vector loader role")

  private def canon(p: Path): String = p.toAbsolutePath.normalize.toString

  def run(
      args: Seq[String],
      config: Either[Vector[ConfigError], ConfigValues],
      adapters: () => LoaderAdapters,
      out: LoaderOut,
      runtime: Runtime = Runtime()
  ): Int =
    LoaderRunner.guarded(Name, out) {
      LocalLoadArgs.parse(args) match
        case Left(message) =>
          out.error(Name, message)
          LoaderExit.Usage
        case Right(a) =>
          config.flatMap(LocalLoadConfig.apply) match
            case Left(errors) =>
              out.error(
                Name,
                "invalid configuration for keys: " + errors.map(_.key).distinct.mkString(", ")
              )
              LoaderExit.Config
            case Right(s) => execute(a, s, adapters, out, runtime)
    }

  /** What the spend ledger and the directory ledger say about this run, read at one moment. */
  private final case class Assessment(
      committedUsd: BigDecimal,
      unrecordedTokens: Long,
      remaining: CostBreakdown,
      projectedUsd: BigDecimal,
      otherDirs: Set[String]
  )

  private def assess(
      spend: SpendLedger,
      rt: Runtime,
      a: LocalLoadArgs,
      outDir: Path,
      ledger: LedgerState,
      pending: Vector[PlannedUnit],
      loadKey: String
  ): Assessment =
    // tokens in this directory's ledger that the spend ledger does not know (a deleted or a new
    // spend ledger): charged anyway, and recorded once the run is live
    val unrecorded = math.max(0L, ledger.billedTokens - spend.titanTokensOf(canon(outDir)))
    val committed = spend.total + rt.pricing.titanUsd(unrecorded)
    val (billable, _) = LoadCost.putBillableBytes[PlannedUnit](
      rt.pricing,
      pending,
      _.index.name,
      _.vectorBytes,
      a.putBatch
    )
    val remaining = LoadCost.estimate(
      rt.pricing,
      0L,
      pending.map(_.estimatedTokens.toLong).sum,
      pending.size.toLong,
      pending.map(_.vectorBytes).sum,
      a.plannedQueries,
      billable
    )
    Assessment(
      committed,
      unrecorded,
      remaining,
      committed + remaining.totalUsd,
      spend.loadDirs(loadKey) - canon(outDir)
    )

  private def otherDirsRefusal(a: LocalLoadArgs, others: Set[String]): String =
    val list = others.toVector.sorted.mkString(", ")
    if a.resumeFrom.isEmpty then
      s"the spend ledger records a load of the same vector bucket, indexes and embedding model " +
        s"version in another output directory ($list); a new --out-dir would start a second " +
        "resume ledger for the same vectors. Continue that load with --resume-from <that " +
        "directory>"
    else
      s"the spend ledger records loads of the same vector bucket, indexes and embedding model " +
        s"version in other output directories too ($list); --resume-from names one directory, " +
        "and more than one load is on record. A human decides which one to continue"

  private def newLedgerRefusal(path: Path): String =
    s"the spend ledger $path does not exist. If this is the FIRST live load of budget " +
      s"${SpendBudget.Id} and nothing has been spent, repeat the same command with the flag " +
      "--new-spend-ledger added (it only acknowledges that a new ledger starts at USD 0). If " +
      "anything was spent before, the ledger is missing or the path is wrong: do NOT pass the " +
      "flag, find the ledger first (a new ledger would start a fresh USD 0.50 cap)"

  private def execute(
      a: LocalLoadArgs,
      s: LocalLoadSettings,
      adapters: () => LoaderAdapters,
      out: LoaderOut,
      rt: Runtime
  ): Int =
    // configured values the SDK may quote in an error message are hidden from the printed cause
    // chain (see CauseChain); registered before any call
    scholarchain.storage.aws.FailureRedaction
      .enableForLaptopMain(register = Seq(s.vectorBucket, s.aws.accountId))
    val prelude =
      for
        spendPath <- SpendPaths.resolve(a.spendLedger, SpendPaths.defaultLedger, rt.cwd())
          .left.map(m => Fail(LoaderExit.Refused, m))
        lockPath <- SpendPaths.resolve(a.quotaLock, SpendPaths.defaultLock, rt.cwd())
          .left.map(m => Fail(LoaderExit.Refused, m))
        layout <- VectorLayout.checked(s.vectorBucket, s.environment, s.runScope)
          .left.map(_ =>
            Fail(LoaderExit.Config, "stores.vector_bucket is not acceptable for the vector layout")
          )
        model <- EmbeddingModelIdentity.fromSettings(s.embedding)
          .left.map(_ =>
            Fail(LoaderExit.Config, "the models.embedding_* settings are not acceptable")
          )
        _ <- a.resumeFrom.fold[Either[Fail, Unit]](Right(()))(r =>
          Either.cond(
            Files.isDirectory(Paths.get(r)),
            (),
            Fail(LoaderExit.Refused, "--resume-from is not an existing directory")
          )
        )
        local <- LocalRunReader.read(Paths.get(a.runDir), s.runScope, rt.rowsOf)
          .left.map(e => Fail(LoaderExit.of(e), e.message.take(LoaderOut.MaxMessageChars)))
        outDir = Paths.get(a.outDir)
        ledger <- LoadJournal.read(outDir)
          .left.map(e => Fail(LoaderExit.of(e), e.message.take(LoaderOut.MaxMessageChars)))
        spend <- SpendLedger.open(spendPath, a.maxCostUsd, rt.now)
          .left.map(e => Fail(LoaderExit.of(e), e.message.take(LoaderOut.MaxMessageChars)))
      yield (layout, model, local, outDir, ledger, spend, spendPath, lockPath)

    prelude match
      case Left(f) => LoaderRunner.refuse(Name, out, f)
      case Right((layout, model, local, outDir, ledger, spend, spendPath, lockPath)) =>
        val plan = LoadPlan.build(local.run, layout, model, a.maxVectors)
        val pending = plan.units.filterNot(u => ledger.isLoaded(u, model))
        val loadKey = LoadSpend.loadKey(
          s.vectorBucket,
          layout.allIndexes.map(_.name),
          model.modelId,
          model.modelVersion
        )
        val remainingTokens = pending.map(_.estimatedTokens.toLong).sum
        val (wholeBillable, wholePutCalls) = LoadCost.putBillableBytes[PlannedUnit](
          rt.pricing,
          plan.units,
          _.index.name,
          _.vectorBytes,
          a.putBatch
        )
        val estimate = LoadCost.estimate(
          rt.pricing,
          ledger.billedTokens,
          remainingTokens,
          plan.units.size.toLong,
          plan.units.map(_.vectorBytes).sum,
          a.plannedQueries,
          wholeBillable
        )
        val first = assess(spend, rt, a, outDir, ledger, pending, loadKey)
        val maxRejects = a.maxRejects.getOrElse(s.maxRejects)
        val initialRejects = plan.decodeRejectedTotal + plan.metadataRejects.size
        report(
          out,
          a,
          s,
          rt,
          layout,
          model,
          local.originalOutputRoot,
          plan,
          pending.size,
          estimate,
          wholePutCalls,
          wholeBillable,
          ledger.billedTokens,
          maxRejects,
          spend,
          spendPath,
          lockPath,
          first
        )
        val overCap = first.projectedUsd > a.maxCostUsd
        if overCap then
          out.error(
            Name,
            s"the projected cumulative cost USD ${first.projectedUsd.setScale(6, BigDecimal.RoundingMode.UP)} " +
              s"(spent so far USD ${first.committedUsd.setScale(6, BigDecimal.RoundingMode.UP)} + " +
              s"remaining USD ${first.remaining.totalUsd}) is over the cap USD ${a.maxCostUsd}; " +
              "no call is made"
          )
        val strayDirs = first.otherDirs.nonEmpty
        if strayDirs then out.error(Name, otherDirsRefusal(a, first.otherDirs))
        if a.dryRun then
          out.info(
            Name,
            "dry run: no AWS client was built, no AWS call was made, no file was written and the " +
              "quota lock was not taken"
          )
          if overCap || strayDirs then LoaderExit.Refused else LoaderExit.Ok
        else if overCap || strayDirs then LoaderExit.Refused
        else if !Files.exists(spendPath) && !a.newSpendLedger then
          out.error(Name, newLedgerRefusal(spendPath))
          LoaderExit.Refused
        else if initialRejects > maxRejects then
          out.error(
            Name,
            s"$initialRejects records were rejected before any call (decode or metadata), over the " +
              s"tolerance of $maxRejects (--max-rejects); no call is made"
          )
          LoaderExit.Refused
        else if pending.isEmpty then
          out.info(Name, "nothing to do: every planned vector is already in the ledger")
          LoaderExit.Ok
        else
          // a live run: the exclusive quota lock for its whole length, then the spend ledger is
          // read again (another process may have written before the lock was ours)
          QuotaLock.tryAcquire(lockPath, Name) match
            case Left(refusal) =>
              out.error(Name, refusal.message)
              LoaderExit.Refused
            case Right(lock) =>
              try
                out.info(Name, s"quota lock taken: ${lock.path}")
                spend.refresh() match
                  case Left(e) =>
                    out.storageError(Name, e)
                    LoaderExit.of(e)
                  case Right(_) =>
                    val second = assess(spend, rt, a, outDir, ledger, pending, loadKey)
                    if second.projectedUsd > a.maxCostUsd then
                      out.error(
                        Name,
                        s"after taking the lock the projected cumulative cost USD " +
                          s"${second.projectedUsd.setScale(6, BigDecimal.RoundingMode.UP)} is over the " +
                          s"cap USD ${a.maxCostUsd}; no call is made"
                      )
                      LoaderExit.Refused
                    else if second.otherDirs.nonEmpty then
                      out.error(Name, otherDirsRefusal(a, second.otherDirs))
                      LoaderExit.Refused
                    else
                      live(
                        a,
                        s,
                        adapters,
                        out,
                        rt,
                        layout,
                        model,
                        plan,
                        ledger,
                        estimate,
                        outDir,
                        maxRejects,
                        initialRejects,
                        spend,
                        spendPath,
                        loadKey,
                        second
                      )
              finally lock.close()

  private def report(
      out: LoaderOut,
      a: LocalLoadArgs,
      s: LocalLoadSettings,
      rt: Runtime,
      layout: VectorLayout,
      model: EmbeddingModelIdentity,
      originalRoot: String,
      plan: LoadPlan,
      pending: Int,
      est: CostBreakdown,
      wholePutCalls: Long,
      wholePutBillableBytes: Long,
      billedTokens: Long,
      maxRejects: Int,
      spend: SpendLedger,
      spendPath: Path,
      lockPath: Path,
      asm: Assessment
  ): Unit =
    out.info(
      Name,
      s"aws profile=${rt.profileName().getOrElse("(AWS_PROFILE not set: default credential chain)")} " +
        s"region=${s.aws.region} vector bucket: from SCHOLARCHAIN_VECTOR_BUCKET (set) " +
        s"environment=${s.environment.wire} runScope=${s.runScope.wire}"
    )
    out.info(
      Name,
      "credentials: the AWS calls use the caller's own profile credentials (the profile named " +
        "above). No role is assumed: the role named in the summary as intendedRole is a " +
        "provenance label only. leastPrivilege=false: " + LocalLoadEvidence.LeastPrivilegeNote +
        " A least-privilege profile would hold only S3 Vectors GetIndex and " +
        "PutVectors on the one vector bucket (SCHOLARCHAIN_VECTOR_BUCKET) and its five indexes, " +
        "and Bedrock InvokeModel on the one embedding model (the model id is printed below)."
    )
    out.info(
      Name,
      s"model id=${model.modelId} version=${model.modelVersion} dimension=${model.dimension} metric=${model.metric.wire}"
    )
    out.info(
      Name,
      s"run=${plan.runId} snapshot=${plan.snapshotId} source=local outputRoot(original)=${originalRoot.take(200)}"
    )
    out.info(
      Name,
      s"decodeRejects=${plan.decodeRejectedTotal} metadataRejects=${plan.metadataRejects.size} " +
        s"deselectedByMaxVectors=${plan.deselected} maxRejects=$maxRejects"
    )
    VectorIndexType.values.foreach { t =>
      val ref = layout.indexRef(t)
      val units = plan.units.filter(_.index == ref)
      val estTokens = units.map(_.estimatedTokens.toLong).sum
      out.info(
        Name,
        s"index ${ref.name} units=${units.size} estimatedTokens=$estTokens"
      )
    }
    val seconds = math.ceil(pending * 60.0 / a.requestsPerMinute).toLong
    out.info(
      Name,
      s"plan vectors=${plan.units.size} toEmbed=$pending alreadyInLedger=${plan.units.size - pending} " +
        s"ledgerBilledTokens=$billedTokens rate=${a.requestsPerMinute}/min " +
        s"expectedDuration=${seconds / 3600}h${(seconds % 3600) / 60}m (${seconds}s)"
    )
    out.info(
      Name,
      s"estimate tokens=${est.embedTokens} (chars/${scholarchain.storage.vectors.TokenEstimator.CharsPerToken} bound) " +
        s"embedUsd=${est.embedUsd} putUsd=${est.putUsd} storagePerMonthUsd=${est.storageMonthUsd} " +
        s"queriesUsd=${est.queryUsd} (${est.plannedQueries} queries; per1000=${est.per1000QueriesUsd}) " +
        s"totalUsd=${est.totalUsd} capUsd=${a.maxCostUsd}"
    )
    // prices: where they come from and whether anyone has checked them
    val p = rt.pricing
    out.info(
      Name,
      s"pricing ${p.verification}; verifiedOn=${p.verifiedOn.fold("none")(_.toString)}; " +
        s"sources=${p.sources.mkString(" ")}"
    )
    if !p.isVerified then
      out.info(
        Name,
        "WARNING prices UNVERIFIED - human re-check required: the figures are recorded list prices, " +
          "not read from the AWS documentation (it states limits, not prices); compare them with the " +
          "sources above and set LoadPricing.verifiedOn"
      )
    if s.aws.region != p.region then
      out.info(
        Name,
        s"WARNING the configured region ${s.aws.region} is not the region the prices are for " +
          s"(${p.region}); the estimate may be wrong"
      )
    out.info(
      Name,
      s"put assumption: PutVectors calls carry at most ${a.putBatch} vectors (--put-batch; one " +
        "index per call) and each call is billed for at least " +
        s"${p.putMinBillableBytes} logical bytes (LoadPricing.putMinBillableBytes, applied in " +
        "LoadCost.putCallBillableBytes by the estimate and by every put charge on the spend " +
        s"ledger); this plan: putCalls=$wholePutCalls billableBytes=$wholePutBillableBytes; " +
        "the minimum is an unverified assumption, the larger of the by-size and per-vector charge is used"
    )
    // money: the cross-run ledger
    out.info(
      Name,
      s"spend ledger=${spendPath.toAbsolutePath.normalize} budget=${SpendBudget.Id} " +
        s"existing=${Files.exists(spendPath)} recordedUsd=${spend.total.setScale(6, BigDecimal.RoundingMode.UP)} " +
        s"(vector-load=${spend.totalFor(SpendActivity.VectorLoad).setScale(6, BigDecimal.RoundingMode.UP)} " +
        s"retrieval=${spend.totalFor(SpendActivity.Retrieval).setScale(6, BigDecimal.RoundingMode.UP)}) " +
        s"unrecordedInDirLedgerTokens=${asm.unrecordedTokens}"
    )
    if !Files.exists(spendPath) then
      out.info(
        Name,
        "NOTE no spend ledger exists at that path: a LIVE run refuses unless the flag " +
          "--new-spend-ledger is added to the command (only when nothing was spent before; " +
          "otherwise the path is wrong and the ledger must be found first)"
      )
    out.info(
      Name,
      s"projection spentUsd=${asm.committedUsd.setScale(6, BigDecimal.RoundingMode.UP)} + " +
        s"remainingUsd=${asm.remaining.totalUsd} = ${asm.projectedUsd.setScale(6, BigDecimal.RoundingMode.UP)} " +
        s"capUsd=${a.maxCostUsd} (all activities, all output directories)"
    )
    out.info(
      Name,
      s"quota lock file=${lockPath.toAbsolutePath.normalize} (a live run holds it exclusively; a dry run does not)"
    )

  private def live(
      a: LocalLoadArgs,
      s: LocalLoadSettings,
      adapters: () => LoaderAdapters,
      out: LoaderOut,
      rt: Runtime,
      layout: VectorLayout,
      model: EmbeddingModelIdentity,
      plan: LoadPlan,
      ledger: LedgerState,
      estimate: CostBreakdown,
      outDir: Path,
      maxRejects: Int,
      initialRejects: Int,
      spend: SpendLedger,
      spendPath: Path,
      loadKey: String,
      asm: Assessment
  ): Int =
    val built = adapters()
    try
      val parts =
        for
          budget <- rt.budget(a.requestsPerMinute).left.map(Fail(LoaderExit.Usage, _))
          role <-
            intendedRole(s.aws, s.environment, s.runScope).left.map(Fail(LoaderExit.Config, _))
          write <- built
            .vectors(
              s.aws,
              new WriterVectorConnection(VectorWriterCredential(role)),
              s.callTimeoutMs
            )
            .left.map(LoaderRunner.adapterProblems("the S3 Vectors client", _))
          embedder <- built.embedder(s.aws, model, s.callTimeoutMs)
            .left.map(LoaderRunner.adapterProblems("the embedding client", _))
          // a vector is stored under the identity of the model that made it (law 3)
          _ <- Either.cond(
            embedder.model == model,
            (),
            Fail(LoaderExit.Config, "the embedder's identity is not the configured embedding model")
          )
        yield (budget, write, embedder, role)
      parts match
        case Left(f) => LoaderRunner.refuse(Name, out, f)
        case Right((budget, write, embedder, role)) =>
          val journal = new LoadJournalWriter(outDir, rt.now)
          val verify = scholarchain.storage.vectors.LoadRetry.run[StorageError, Unit](
            rt.retry,
            VectorIndexGuard.verifyAll(write.admin, layout, model),
            _.transient,
            _.message,
            (attempt, why, delay) =>
              journal.retry("verify-indexes", "five indexes", attempt, why, delay)
          )
          verify match
            case Left(e) =>
              out.storageError(Name, e)
              LoaderExit.of(e)
            case Right(_) =>
              val runDir = canon(outDir)
              val loadSpend = new LoadSpend(spend, rt.pricing, runDir, loadKey)
              // billed tokens of this directory's ledger that the spend ledger lacks are recorded
              // once, before any new call
              val reconciled =
                if asm.unrecordedTokens > 0 then
                  spend.record(
                    SpendRecord(
                      SpendActivity.VectorLoad,
                      "titan-reconciled",
                      runDir,
                      asm.unrecordedTokens,
                      0L,
                      rt.pricing.titanUsd(asm.unrecordedTokens),
                      Some(loadKey)
                    )
                  )
                else Right(())
              reconciled match
                case Left(e) =>
                  out.storageError(Name, e)
                  LoaderExit.of(e)
                case Right(_) =>
                  journal.unitsIfAbsent(plan.units)
                  plan.decodeRejects.foreach(r =>
                    journal.rejected(
                      "decode",
                      r.reason.code.toString,
                      r.summaryId,
                      None,
                      r.reason.message
                    )
                  )
                  plan.metadataRejects.foreach((r, e) =>
                    journal.rejected(
                      "metadata",
                      e.getClass.getSimpleName,
                      Some(r.vectorKey),
                      None,
                      e.message
                    )
                  )
                  // committed = the spend ledger as it stands now (the reconciliation, if any, is
                  // in it); reserved = what the rest of the plan will still cost besides Titan
                  val guard = new CostGuard(
                    a.maxCostUsd,
                    rt.pricing,
                    asm.remaining.reservedUsd,
                    ledger.billedTokens,
                    spend.total
                  )
                  val loader = new LocalVectorLoader(
                    embedder,
                    write.port,
                    budget,
                    guard,
                    loadSpend,
                    journal,
                    ledger,
                    rt.retry,
                    a.putBatch,
                    maxRejects
                  )
                  val outcome = loader.load(plan, initialRejects)
                  finish(
                    out,
                    journal,
                    a,
                    s,
                    model,
                    plan,
                    outcome,
                    estimate,
                    role.reference,
                    spendPath,
                    rt.pricing,
                    rt.profileName()
                  )
    finally built.close()

  private def finish(
      out: LoaderOut,
      journal: LoadJournalWriter,
      a: LocalLoadArgs,
      s: LocalLoadSettings,
      model: EmbeddingModelIdentity,
      plan: LoadPlan,
      o: LocalLoadOutcome,
      estimate: CostBreakdown,
      intendedRoleLabel: String,
      spendPath: Path,
      pricing: LoadPricing,
      profile: Option[String]
  ): Int =
    o.tallies.foreach(t =>
      out.info(
        Name,
        s"index ${t.index} visited=${t.planned} skipped=${t.skipped} embedded=${t.embedded} " +
          s"put=${t.put} rejected=${t.rejected}"
      )
    )
    out.info(
      Name,
      s"done run=${plan.runId} embedCalls=${o.embedCalls} putCalls=${o.putCalls} retries=${o.retries} " +
        s"rejected=${o.rejected} tokensThisRun=${o.tokensThisRun} cumulativeTokens=${o.cumulativeTokens} " +
        s"cumulativeEstimatedUsd=${o.cumulativeUsd.setScale(6, BigDecimal.RoundingMode.UP)} " +
        s"spendLedgerTotalUsd=${o.spendLedgerTotalUsd.setScale(6, BigDecimal.RoundingMode.UP)} capUsd=${a.maxCostUsd}"
    )
    val stop = o.stop match
      case LoadStop.Completed => "completed"
      case LoadStop.CostCap(why) => s"cost-cap: $why"
      case LoadStop.RejectTolerance(r, allowed) =>
        s"reject-tolerance: $r rejected, $allowed allowed"
    out.info(Name, s"stop=$stop")
    journal.summary(
      ujson.Obj(
        "runId" -> plan.runId,
        "snapshotId" -> plan.snapshotId,
        "embeddingModelId" -> model.modelId,
        "embeddingModelVersion" -> model.modelVersion,
        "vectorBucket" -> s.vectorBucket,
        "credentialSource" -> "caller-profile",
        "awsProfile" -> profile.fold[ujson.Value](ujson.Null)(p => ujson.Str(p)),
        "leastPrivilege" -> false,
        "leastPrivilegeNote" -> LocalLoadEvidence.LeastPrivilegeNote,
        "intendedRole" -> intendedRoleLabel,
        "intendedRoleNote" -> "a provenance label; no role is assumed",
        "stop" -> stop,
        "embedCalls" -> o.embedCalls,
        "putCalls" -> o.putCalls,
        "retries" -> o.retries,
        "rejected" -> o.rejected,
        "tokensThisRun" -> ujson.Num(o.tokensThisRun.toDouble),
        "cumulativeTokens" -> ujson.Num(o.cumulativeTokens.toDouble),
        "cumulativeEstimatedUsd" -> o.cumulativeUsd.setScale(
          6,
          BigDecimal.RoundingMode.UP
        ).toString,
        "spendLedger" -> spendPath.toAbsolutePath.normalize.toString,
        "spendLedgerTotalUsd" -> o.spendLedgerTotalUsd.setScale(
          6,
          BigDecimal.RoundingMode.UP
        ).toString,
        "capUsd" -> a.maxCostUsd.toString,
        "preflightEstimateUsd" -> estimate.totalUsd.toString,
        "pricesVerifiedOn" -> pricing.verifiedOn.fold[ujson.Value](ujson.Null)(d =>
          ujson.Str(d.toString)
        ),
        "pricesRegion" -> pricing.region,
        "indexes" -> ujson.Arr.from(o.tallies.map(t =>
          ujson.Obj(
            "index" -> t.index,
            "visited" -> t.planned,
            "skipped" -> t.skipped,
            "embedded" -> t.embedded,
            "put" -> t.put,
            "rejected" -> t.rejected
          )
        ))
      )
    )
    o.stop match
      case LoadStop.Completed => LoaderExit.Ok
      case _ => LoaderExit.Refused
