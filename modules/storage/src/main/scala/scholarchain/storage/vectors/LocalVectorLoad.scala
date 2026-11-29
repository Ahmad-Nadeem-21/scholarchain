package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.manifest.LoadGate
import scholarchain.storage.modelcall.{
  Billing,
  RequestBudget,
  TitanAnswer,
  TitanEmbedding,
  TokenCountingEmbedder
}
import scholarchain.storage.neptune.GraphRowSource
import scholarchain.storage.s3.{KeySegments, LocalDirObjectStore, ObjectStore, S3Location}
import scholarchain.storage.tables.ParquetGraphRowSource

/** Reads one Spark run from a local directory for the laptop vector load, through the SAME manifest
  * reader, load gate and strict record decoder as the S3 loader ([[S3VectorsRunReader]]).
  *
  * A run Spark wrote to a local disk names itself with a `file:///...` `outputRoot`, which the S3
  * load gate cannot take. The reader therefore maps the run directory to a VIRTUAL S3 location
  * (`s3://local-run/run=<run id segment>`) by replacing only that one field in memory, before the
  * manifest is parsed; nothing on disk is changed, and every other check (status, scope, marker
  * `_RUN_SUCCESS`, row count, key verification, text hash, provenance) is unchanged. The original
  * `outputRoot` is returned so it can be recorded.
  */
object LocalRunReader:
  val VirtualBucket: String = "local-run"

  final case class LocalSummaries(run: S3VectorsRun, originalOutputRoot: String)

  def read(
      dir: Path,
      runScope: RunScope,
      rowsOf: ObjectStore => GraphRowSource = s => new ParquetGraphRowSource(s)
  ): Either[StorageError, LocalSummaries] =
    val manifestFile = dir.resolve(S3VectorsManifestReader.Path)
    for
      text <-
        try
          if !Files.isRegularFile(manifestFile) then
            Left(StorageError.NotFound("load-manifests/s3vectors.json in the run directory"))
          else Right(new String(Files.readAllBytes(manifestFile), UTF_8))
        catch case NonFatal(_) => Left(StorageError.Transient("the run manifest could not be read"))
      obj <-
        try
          ujson.read(text) match
            case o: ujson.Obj => Right(o)
            case _ => Left(StorageError.Invalid("s3vectors.json", Vector("not a JSON object")))
        catch case NonFatal(_) => Left(StorageError.Invalid("s3vectors.json", Vector("not JSON")))
      runId <- obj.value.get("runId").collect { case ujson.Str(s) => s }
        .toRight(StorageError.Invalid("s3vectors.json", Vector("runId is missing")))
      original = obj.value.get("outputRoot").collect { case ujson.Str(s) => s }.getOrElse("")
      prefix = "run=" + KeySegments.idSegment(runId)
      virtual = S3Location(VirtualBucket, prefix)
      _ = obj("outputRoot") = virtual.uri
      manifest <- S3VectorsManifestReader.parse(ujson.write(obj))
      store = new LocalDirObjectStore(dir, VirtualBucket, prefix)
      _ <- LoadGate.checkLocation(virtual, manifest.header)
      _ <- LoadGate.admit(manifest.header, runScope, store)
      table <- rowsOf(store).rows(virtual, manifest.summaries)
      decoded <- SummaryDecoder.decode(manifest, table)
    yield LocalSummaries(S3VectorsRun(manifest, decoded), original)

/** One thing the laptop load decided to embed and put: the record, its metadata, and its size. */
final case class PlannedUnit(
    record: SummaryRecord,
    index: VectorIndexRef,
    metadata: VectorMetadata,
    estimatedTokens: Int,
    vectorBytes: Long
):
  def key: String = record.vectorKey

/** The plan of a laptop load. */
final case class LoadPlan(
    runId: String,
    snapshotId: String,
    units: Vector[PlannedUnit],
    decodeRejectedTotal: Int,
    decodeRejects: Vector[RejectedSummary],
    metadataRejects: Vector[(SummaryRecord, StorageError)],
    deselected: Int
)

object LoadPlan:
  /** The most vectors one laptop load plans (work order). */
  val MaxVectors: Int = 10000

  /** Builds the plan from a decoded run. When more than `maxVectors` records are accepted, a
    * stratified, deterministic share of each index is kept: each index type gets
    * `floor(maxVectors * count / total)`, the remainder goes to the types in declaration order, and
    * inside a type the first keys in sort order are taken. Nothing random, so a rerun plans the
    * same keys.
    */
  def build(
      run: S3VectorsRun,
      layout: VectorLayout,
      model: EmbeddingModelIdentity,
      maxVectors: Int
  ): LoadPlan =
    val built = run.summaries.records.map(r => r -> VectorMetadata.of(r, model))
    val metaRejects = built.collect { case (r, Left(e)) => (r, e) }
    val ok = built.collect { case (r, Right(m)) => (r, m) }
    val byType = VectorIndexType.values.toVector.map(t => t -> ok.filter(_._1.indexType == t))
    val total = ok.size
    val quotas: Map[VectorIndexType, Int] =
      if total <= maxVectors then byType.map((t, xs) => t -> xs.size).toMap
      else
        val base = byType.map((t, xs) => t -> (maxVectors.toLong * xs.size / total).toInt)
        var left = maxVectors - base.map(_._2).sum
        base.map { (t, q) =>
          val size = byType.find(_._1 == t).get._2.size
          val extra = if left > 0 && q < size then 1 else 0
          left -= extra
          t -> (q + extra)
        }.toMap
    val chosen = byType.flatMap { (t, xs) =>
      xs.sortBy(_._1.summaryId).take(quotas(t)).map { (r, m) =>
        PlannedUnit(
          r,
          layout.indexRef(t),
          m,
          TokenEstimator.estimate(r.text),
          LoadCost.vectorBytes(r.vectorKey, model.dimension, ujson.write(m.toJson))
        )
      }
    }
    LoadPlan(
      run.manifest.header.runId,
      run.manifest.snapshotId,
      chosen,
      run.summaries.rejectedTotal,
      run.summaries.rejected,
      metaRejects,
      ok.size - chosen.size
    )

/** What the ledger says is already done. */
final case class LedgerPut(textHash: String, modelId: String, modelVersion: String)

final case class LedgerState(
    puts: Map[(String, String), LedgerPut],
    embedCalls: Long,
    billedTokens: Long
):
  def isLoaded(u: PlannedUnit, model: EmbeddingModelIdentity): Boolean =
    puts.get((u.index.show, u.key)).contains(
      LedgerPut(u.record.textHash, model.modelId, model.modelVersion)
    )

  /** The key was loaded for other text: a vector key never refers to different text (law 3). */
  def conflicts(u: PlannedUnit): Boolean =
    puts.get((u.index.show, u.key)).exists(_.textHash != u.record.textHash)

object LedgerState:
  val Empty: LedgerState = LedgerState(Map.empty, 0L, 0L)

/** The files of one laptop load, below its output directory:
  *
  *   - `ledger.jsonl`: append-only; an `embedded` line per Titan call that answered (with the
  *     billed tokens) and a `put` line per vector S3 Vectors accepted. This is the resume state: a
  *     unit is skipped when a `put` line names the same index, key, text hash, model ID and model
  *     version.
  *   - `rejected.jsonl`: one line per rejected vector (stage, code, key, index, detail).
  *   - `retries.jsonl`: one line per retry (stage, key or batch, attempt, reason, delay).
  *   - `units.jsonl`: written once at the start of a real run: key, index, entity, window, text
  *     hash, characters. No text.
  *   - `summary.json`: the last invocation's totals.
  *
  * Lines carry identifiers and counts only: never a secret, a credential or the summary text.
  */
object LoadJournal:
  val LedgerFile = "ledger.jsonl"
  val RejectedFile = "rejected.jsonl"
  val RetriesFile = "retries.jsonl"
  val UnitsFile = "units.jsonl"
  val SummaryFile = "summary.json"

  /** Reads the ledger of `dir` (no ledger is an empty state; nothing is created). A line that does
    * not parse is a refusal, except the last line of the file, which a crash can cut short.
    */
  def read(dir: Path): Either[StorageError, LedgerState] =
    val file = dir.resolve(LedgerFile)
    if !Files.isRegularFile(file) then Right(LedgerState.Empty)
    else
      try
        val lines = new String(Files.readAllBytes(file), UTF_8).split("\n", -1).toVector
          .filter(_.trim.nonEmpty)
        val puts = mutable.Map.empty[(String, String), LedgerPut]
        var calls = 0L
        var tokens = 0L
        var bad: Option[StorageError] = None
        lines.zipWithIndex.foreach { (line, i) =>
          if bad.isEmpty then
            try
              val o = ujson.read(line).obj
              def s(k: String) = o(k).str
              o("t").str match
                case "embedded" =>
                  calls += 1
                  tokens += o("tokens").num.toLong
                case "unusable" =>
                  // a billed answer that was refused: its tokens are spend, it is not a vector
                  calls += 1
                  tokens += o("tokens").num.toLong
                case "put" =>
                  puts((s("index"), s("key"))) =
                    LedgerPut(s("textHash"), s("modelId"), s("modelVersion"))
                case _ => throw new IllegalArgumentException("unknown line type")
            catch
              case NonFatal(_) =>
                if i != lines.size - 1 then
                  bad = Some(
                    StorageError.IntegrityFailure(
                      s"ledger.jsonl line ${i + 1} is not a valid ledger line"
                    )
                  )
        }
        bad.toLeft(LedgerState(puts.toMap, calls, tokens))
      catch case NonFatal(_) => Left(StorageError.Transient("the ledger could not be read"))

/** The append side of the files above. Every append opens, writes one line and closes the file, so
  * a crash loses at most the line being written.
  */
final class LoadJournalWriter(dir: Path, now: () => String):
  Files.createDirectories(dir)

  private def append(file: String, o: ujson.Obj): Unit =
    o("at") = now()
    Files.write(
      dir.resolve(file),
      (ujson.write(o) + "\n").getBytes(UTF_8),
      StandardOpenOption.CREATE,
      StandardOpenOption.APPEND
    )

  def embedded(
      index: String,
      key: String,
      textHash: String,
      m: EmbeddingModelIdentity,
      tokens: Int
  ): Unit =
    append(
      LoadJournal.LedgerFile,
      ujson.Obj(
        "t" -> "embedded",
        "index" -> index,
        "key" -> key,
        "textHash" -> textHash,
        "modelId" -> m.modelId,
        "modelVersion" -> m.modelVersion,
        "tokens" -> tokens
      )
    )

  /** A Titan answer that was refused (wrong size, not normalized, no count) but still billed:
    * `estimated` says the token count is the loader's estimate because the answer carried none.
    */
  def unusable(
      index: String,
      key: String,
      textHash: String,
      m: EmbeddingModelIdentity,
      tokens: Int,
      estimated: Boolean
  ): Unit =
    append(
      LoadJournal.LedgerFile,
      ujson.Obj(
        "t" -> "unusable",
        "index" -> index,
        "key" -> key,
        "textHash" -> textHash,
        "modelId" -> m.modelId,
        "modelVersion" -> m.modelVersion,
        "tokens" -> tokens,
        "estimated" -> estimated
      )
    )

  def put(
      index: String,
      key: String,
      textHash: String,
      m: EmbeddingModelIdentity,
      runId: String
  ): Unit =
    append(
      LoadJournal.LedgerFile,
      ujson.Obj(
        "t" -> "put",
        "index" -> index,
        "key" -> key,
        "textHash" -> textHash,
        "modelId" -> m.modelId,
        "modelVersion" -> m.modelVersion,
        "runId" -> runId
      )
    )

  def rejected(
      stage: String,
      code: String,
      key: Option[String],
      index: Option[String],
      detail: String
  ): Unit =
    append(
      LoadJournal.RejectedFile,
      ujson.Obj(
        "stage" -> stage,
        "code" -> code,
        "key" -> key.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "index" -> index.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "detail" -> StorageError.ascii(detail).take(300)
      )
    )

  def retry(stage: String, subject: String, attempt: Int, reason: String, delayMs: Long): Unit =
    append(
      LoadJournal.RetriesFile,
      ujson.Obj(
        "stage" -> stage,
        "subject" -> subject,
        "attempt" -> attempt,
        "reason" -> StorageError.ascii(reason).take(300),
        "delayMs" -> delayMs
      )
    )

  /** Writes `units.jsonl` once; an existing file is left as it is. */
  def unitsIfAbsent(units: Vector[PlannedUnit]): Unit =
    val f = dir.resolve(LoadJournal.UnitsFile)
    if !Files.exists(f) then
      val body = units.map { u =>
        ujson.write(
          ujson.Obj(
            "key" -> u.key,
            "index" -> u.index.name,
            "documentType" -> u.record.documentType,
            "entityId" -> u.record.entityId,
            "windowKey" -> u.record.windowKey.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
            "textHash" -> u.record.textHash,
            "chars" -> u.record.text.length
          )
        ) + "\n"
      }.mkString
      Files.write(f, body.getBytes(UTF_8), StandardOpenOption.CREATE_NEW)

  def summary(o: ujson.Obj): Unit =
    Files.write(
      dir.resolve(LoadJournal.SummaryFile),
      (ujson.write(o, indent = 2) + "\n").getBytes(UTF_8)
    )

/** Bounded retry of transient failures only (law 7): `maxAttempts` tries in all, with a doubling
  * delay from `baseMs` capped at `capMs`. Every retry is handed to `onRetry` (the journal).
  */
final case class LoadRetry(maxAttempts: Int, baseMs: Long, capMs: Long, sleep: Long => Unit):
  require(maxAttempts >= 1 && maxAttempts <= 10, "maxAttempts must be in [1, 10]")
  require(baseMs >= 0 && capMs >= baseMs, "bad delay bounds")

  def delayBefore(retryNumber: Int): Long =
    math.min(capMs, baseMs << math.min(retryNumber - 1, 20))

object LoadRetry:
  val Default: LoadRetry = LoadRetry(4, 1000L, 8000L, ms => Thread.sleep(ms))
  val NoWait: LoadRetry = LoadRetry(4, 0L, 0L, _ => ())

  /** Runs `call` until it succeeds, fails permanently, or the attempts are used up. */
  def run[E, A](
      policy: LoadRetry,
      call: => Either[E, A],
      transient: E => Boolean,
      reason: E => String,
      onRetry: (Int, String, Long) => Unit
  ): Either[E, A] =
    @annotation.tailrec
    def loop(attempt: Int): Either[E, A] =
      call match
        case Right(a) => Right(a)
        case Left(e) if transient(e) && attempt < policy.maxAttempts =>
          val delay = policy.delayBefore(attempt)
          onRetry(attempt, reason(e), delay)
          policy.sleep(delay)
          loop(attempt + 1)
        case Left(e) => Left(e)
    loop(1)

/** Why a laptop load stopped before the end of its plan. */
enum LoadStop:
  case Completed
  case CostCap(reason: String)
  case RejectTolerance(rejected: Int, allowed: Int)

/** Per-index counts of one laptop load. */
final case class IndexTally(
    index: String,
    planned: Int,
    skipped: Int,
    embedded: Int,
    put: Int,
    rejected: Int
)

final case class LocalLoadOutcome(
    tallies: Vector[IndexTally],
    stop: LoadStop,
    embedCalls: Int,
    putCalls: Int,
    retries: Int,
    rejected: Int,
    tokensThisRun: Long,
    cumulativeTokens: Long,
    cumulativeUsd: BigDecimal,
    spendLedgerTotalUsd: BigDecimal
)

/** The laptop vector loader: embeds the planned units with Titan, one call per vector under a
  * requests-per-minute budget, and puts them into S3 Vectors in small batches, resumable from a
  * local ledger.
  *
  * Per unit, in index and key order: skip it when the ledger says this index already holds this key
  * with the same text hash and embedding model version; otherwise ask the cost guard (stop, with no
  * call, once the cumulative estimated cost would pass the cap), take a rate slot, embed (transient
  * faults retried under [[LoadRetry]], each retry recorded), record the billed tokens (also of an
  * answer that is refused as unusable), and buffer the vector. A full buffer is put (a transient
  * fault retried; a batch the service refuses is retried vector by vector to isolate the bad one).
  * Only after a put succeeds does the ledger say `put`, so a crash re-embeds at most one batch.
  *
  * A rejected vector (permanent embed refusal, bad answer, refused put, a key whose text changed)
  * is written to `rejected.jsonl`, counted, and skipped; more rejects than `maxRejects` stop the
  * load. The loader writes no pointer and no ordinary-S3 text object: it touches only the Titan
  * embedder and the S3 Vectors write port it is given.
  */
final class LocalVectorLoader(
    embedder: TextEmbedder,
    vectors: VectorWritePort,
    budget: RequestBudget,
    guard: CostGuard,
    spend: LoadSpend,
    journal: LoadJournalWriter,
    ledger: LedgerState,
    retry: LoadRetry,
    putBatch: Int,
    maxRejects: Int
):
  require(putBatch >= 1 && putBatch <= 500, "putBatch must be in [1, 500]")

  private val model = embedder.model

  /** One Titan attempt with what it cost. An embedder that cannot say (not a
    * [[TokenCountingEmbedder]]) is charged the estimate for a success and for a permanent refusal
    * (an answer), and nothing for a transient fault or an input it never sent.
    */
  private def embedOnce(text: String): TitanAnswer =
    embedder match
      case t: TokenCountingEmbedder => t.embedBilled(text)
      case other =>
        val estimate = TokenEstimator.estimate(text)
        other.embed(text) match
          case Right(v) =>
            TitanAnswer(Right(TitanEmbedding(v, estimate)), Billing.Counted(estimate))
          case Left(e: ModelCallError.Permanent) =>
            TitanAnswer(Left(e), Billing.AnsweredUncounted)
          case Left(e) => TitanAnswer(Left(e), Billing.NotBilled)

  /** @param initialRejects
    *   rejects found before any call (decode and metadata), counted against the tolerance
    */
  def load(plan: LoadPlan, initialRejects: Int): LocalLoadOutcome =
    var embedCalls = 0
    var putCalls = 0
    var retries = 0
    var rejects = initialRejects
    var tokensThisRun = 0L
    var stop: LoadStop = LoadStop.Completed
    val tallies =
      mutable.LinkedHashMap.empty[String, Array[Int]] // planned, skipped, embedded, put, rejected

    def tally(index: String) = tallies.getOrElseUpdate(index, new Array[Int](5))
    def stopped: Boolean = stop != LoadStop.Completed

    def reject(u: PlannedUnit, stage: String, code: String, detail: String): Unit =
      journal.rejected(stage, code, Some(u.key), Some(u.index.show), detail)
      tally(u.index.name)(4) += 1
      rejects += 1
      if rejects > maxRejects && !stopped then stop = LoadStop.RejectTolerance(rejects, maxRejects)

    val buffer = mutable.ArrayBuffer.empty[(PlannedUnit, VectorToPut)]

    def putOne(index: VectorIndexRef, items: Vector[(PlannedUnit, VectorToPut)], subject: String)
        : Either[StorageError, Unit] =
      LoadRetry.run[StorageError, Unit](
        retry,
        { putCalls += 1; vectors.put(index, items.map(_._2)) },
        _.transient,
        _.message,
        (attempt, why, delay) =>
          retries += 1
          journal.retry("put", subject, attempt, why, delay)
      )

    /** Charges the ledgers for a PutVectors call S3 Vectors accepted. */
    def chargePut(items: Vector[(PlannedUnit, VectorToPut)]): Unit =
      spend.put(items.size, items.map(_._1.vectorBytes).sum) match
        case Left(why) => if !stopped then stop = LoadStop.CostCap(why)
        case Right(_) => ()

    /** Charges every billed Titan answer (usable or not) to the guard, the directory ledger and the
      * cross-run spend ledger. A spend ledger that cannot be written stops the load: spend that is
      * not recorded cannot be capped.
      */
    def settle(u: PlannedUnit, a: TitanAnswer): Unit =
      val billed: Option[(Int, Boolean)] = a.billing match
        case Billing.NotBilled => None
        case Billing.Counted(n) => Some((n, false))
        case Billing.AnsweredUncounted => Some((u.estimatedTokens, true))
      billed.foreach { (n, estimated) =>
        guard.record(n)
        tokensThisRun += n
        if a.result.isRight then journal.embedded(u.index.show, u.key, u.record.textHash, model, n)
        else journal.unusable(u.index.show, u.key, u.record.textHash, model, n, estimated)
        spend.titan(n, unusable = a.result.isLeft, estimated = estimated) match
          case Left(why) => if !stopped then stop = LoadStop.CostCap(why)
          case Right(_) => ()
      }

    def acked(u: PlannedUnit): Unit =
      journal.put(u.index.show, u.key, u.record.textHash, model, plan.runId)
      tally(u.index.name)(3) += 1

    def flush(): Unit =
      if buffer.nonEmpty then
        val items = buffer.toVector
        buffer.clear()
        val index = items.head._1.index
        putOne(index, items, s"batch of ${items.size} to ${index.name}") match
          case Right(_) =>
            items.foreach((u, _) => acked(u))
            chargePut(items)
          case Left(e) if e.transient =>
            items.foreach((u, _) => reject(u, "put", "TransientExhausted", e.message))
          case Left(_) if items.size > 1 =>
            // the service refuses a whole batch for one bad vector: isolate it
            items.foreach { item =>
              putOne(index, Vector(item), s"vector ${item._1.key}") match
                case Right(_) =>
                  acked(item._1)
                  chargePut(Vector(item))
                case Left(e) =>
                  reject(item._1, "put", e.getClass.getSimpleName, e.message)
            }
          case Left(e) =>
            items.foreach((u, _) => reject(u, "put", e.getClass.getSimpleName, e.message))

    val iterator = plan.units.iterator
    while iterator.hasNext && !stopped do
      val u = iterator.next()
      val t = tally(u.index.name)
      t(0) += 1
      if buffer.nonEmpty && buffer.head._1.index != u.index then flush()
      if ledger.conflicts(u) then
        reject(u, "integrity", "KeyTextChanged", "this key was loaded for other text")
      else if ledger.isLoaded(u, model) then t(1) += 1
      else
        guard.admit(u.estimatedTokens).flatMap(_ => spend.admit(u.estimatedTokens)) match
          case Left(why) => stop = LoadStop.CostCap(why)
          case Right(_) =>
            val answer = LoadRetry.run[ModelCallError, TitanEmbedding](
              retry,
              budget.acquire().flatMap { _ =>
                embedCalls += 1
                val a = embedOnce(u.record.text)
                settle(u, a)
                a.result
              },
              _.retryable,
              _.message,
              (attempt, why, delay) =>
                retries += 1
                journal.retry("embed", u.key, attempt, why, delay)
            )
            answer match
              case Right(e) if e.vector.size != model.dimension =>
                reject(
                  u,
                  "embed",
                  "WrongDimension",
                  s"${e.vector.size} values, expected ${model.dimension}"
                )
              case Right(e) =>
                t(2) += 1
                buffer += (u -> VectorToPut(u.key, e.vector, u.metadata))
                if buffer.size >= putBatch then flush()
              case Left(e) =>
                reject(
                  u,
                  "embed",
                  if e.retryable then "TransientExhausted"
                  else e.getClass.getSimpleName.stripSuffix("$"),
                  e.message
                )
    flush()
    LocalLoadOutcome(
      tallies.toVector.map((i, a) => IndexTally(i, a(0), a(1), a(2), a(3), a(4))),
      stop,
      embedCalls,
      putCalls,
      retries,
      rejects - initialRejects,
      tokensThisRun,
      guard.actualTokens,
      guard.cumulativeUsd,
      spend.total
    )
