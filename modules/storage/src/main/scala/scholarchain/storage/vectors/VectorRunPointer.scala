package scholarchain.storage.vectors

import scholarchain.core.ids.RunId
import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.storage.{PointerBounds, StorageError}
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoStore,
  ItemKey,
  LedgerLayout,
  RunLedger,
  TableDef,
  WriteResult
}
import scholarchain.storage.neptune.PointerStep
import scholarchain.storage.s3.ObjectStoreRules

/** The ONE current-run pointer of a vector deployment (human decisions D-32, D-38 item 2 and D-39
  * item 1): the run whose vectors a reader may serve, in all five indexes at once. Until a deletion
  * plan is approved, vectors of older runs stay in the indexes, so a reader serves only vectors
  * whose `runId` equals this pointer's `runId` (`runId` is a filterable metadata field; the query
  * side is [[ExecutorVectorQueryPort]]).
  *
  * `generation` is a monotonic counter: the first pointer of a deployment is generation 1 and every
  * advance stores generation + 1. The compare-and-set compares generations, never run IDs, so a
  * pointer that went A to B and back to A (ABA) is a different pointer from the first A.
  * `loadToken` is a per-load nonce: together with the generation it lets a load recognise its own
  * earlier write after a lost acknowledgement, and tells it apart from another load that stored the
  * same run ID.
  *
  * `model` is the embedding model the run's vectors were loaded with (ID, version, dimension,
  * metric). It is recorded here, not only in each vector's metadata, so that the read side knows
  * from one item which query vectors are comparable with the served run, and can refuse a query
  * vector from another model before it sends anything (distances between different models mean
  * nothing). A load that changes the model re-embeds every vector of the run (D-03), so one pointer
  * names exactly one model.
  *
  * `windows` is the window set of the run (D-40 item 4): the distinct, sorted window keys
  * (`2010-2014`) of the windowed summaries (researcher profiles, communities, collaboration paths)
  * the run serves, at most [[scholarchain.storage.PointerBounds.MaxWindows]]. The read side refuses
  * a query for a window outside this set with [[StorageError.WindowNotServed]] before it sends
  * anything, as the graph read port does, instead of answering with no hits. A run without a
  * windowed summary has an empty set.
  *
  * The constructor is private so that no invalid pointer exists; use [[VectorRunPointer.of]] or
  * [[VectorRunPointer.next]].
  */
final case class VectorRunPointer private (
    runId: String,
    generation: Long,
    loadToken: String,
    model: EmbeddingModelIdentity,
    windows: Vector[String]
):
  def describe: String = s"run $runId generation $generation (model ${model.fingerprint})"

object VectorRunPointer:
  private val Token = "^[A-Za-z0-9_-]{8,64}$".r

  /** A fresh per-load nonce: a random UUID. */
  def freshToken(): String = java.util.UUID.randomUUID().toString

  def problems(runId: String, generation: Long, loadToken: String): Vector[String] =
    (if runId == null || !RunId.isValid(runId) then
       Vector(s"runId ${ObjectStoreRules.show(String.valueOf(runId).take(64))} is not a run ID")
     else Vector.empty) ++
      PointerBounds.generationProblems(generation) ++
      (if loadToken == null || !Token.matches(loadToken) then
         Vector(
           s"loadToken ${ObjectStoreRules.show(String.valueOf(loadToken).take(64))} is not 8 to 64 letters, digits, '_' or '-'"
         )
       else Vector.empty)

  def of(
      runId: String,
      generation: Long,
      loadToken: String,
      model: EmbeddingModelIdentity,
      windows: Vector[String] = Vector.empty
  ): Either[StorageError, VectorRunPointer] =
    val ps = problems(runId, generation, loadToken) ++
      (if model == null then Vector("embedding model identity is missing") else Vector.empty) ++
      (if windows == null then Vector("window set is missing")
       else PointerBounds.windowProblems(windows))
    if ps.isEmpty then Right(new VectorRunPointer(runId, generation, loadToken, model, windows))
    else Left(StorageError.Invalid("vector run pointer", ps))

  /** The pointer that follows `previous`: generation + 1 (generation 1 when there is none). */
  def next(
      previous: Option[VectorRunPointer],
      runId: String,
      loadToken: String,
      model: EmbeddingModelIdentity,
      windows: Vector[String]
  ): Either[StorageError, VectorRunPointer] =
    of(runId, previous.fold(1L)(_.generation + 1), loadToken, model, windows)

/** Where and how the shared pointer is stored.
  *
  * Place: the RunLedger table of the same (environment, run scope) as the vector indexes
  * ([[LedgerLayout]]), partition `runId = "scholarchain-target"` (the partition of the table's
  * scope item), sort key [[VectorLayout.pointerSortKey]] = `vector-pointer#current-run`. ONE item
  * for all five indexes. No new table, no index, no TTL (the pointer is state, law 6). The
  * partition key attribute is named `runId` in this table, so the pointer's own run ID is stored as
  * `currentRunId`.
  *
  * Item: `runId` (partition), `sk`, `recordVersion` = [[VectorRunPointers.Version]], `environment`,
  * `runScope`, `currentRunId`, `generation` (N), `loadToken`, and the model of the run:
  * `embeddingModelId`, `embeddingModelVersion`, `embeddingDimension` (N), `embeddingMetric`, and
  * `windows` (L of S: the run's window keys, sorted, distinct, at most 32; empty for a run with no
  * windowed summary).
  *
  * Version history. `s3v-run-pointer-v2` had no `windows`; v3 adds it (D-40 item 4). Nothing was
  * released with v2 (no live load has run), so there is no migration: a stored v2 item is refused
  * by the strict read and the first load of a deployment writes v3.
  *
  * Writes are conditional and never delete:
  *   - the first pointer is `putIfAbsent`;
  *   - every later advance is an `update` conditioned on `generation = <the generation that was
  *     read>` that sets `currentRunId`, `generation + 1`, a fresh `loadToken` and the model. It
  *     never compares run IDs (ABA), and the update never creates an item.
  *
  * Reads are strict: the exact attributes, in the right types, naming this layout's environment and
  * run scope.
  */
object VectorRunPointers:
  val Version: String = "s3v-run-pointer-v3"

  private val Names: Set[String] = Set(
    RunLedger.PartitionKey,
    RunLedger.SortKey,
    "recordVersion",
    "environment",
    "runScope",
    "currentRunId",
    "generation",
    "loadToken",
    "embeddingModelId",
    "embeddingModelVersion",
    "embeddingDimension",
    "embeddingMetric",
    "windows"
  )

  def key(layout: VectorLayout): ItemKey =
    ItemKey(RunLedger.TargetPartition, Some(layout.pointerSortKey))

  def toItem(layout: VectorLayout, p: VectorRunPointer): DynamoItem =
    import AttrValue.S
    DynamoItem(
      Map[String, AttrValue](
        RunLedger.PartitionKey -> S(RunLedger.TargetPartition),
        RunLedger.SortKey -> S(layout.pointerSortKey),
        "recordVersion" -> S(Version),
        "environment" -> S(layout.environment.wire),
        "runScope" -> S(layout.runScope.wire),
        "currentRunId" -> S(p.runId),
        "generation" -> AttrValue.n(p.generation),
        "loadToken" -> S(p.loadToken),
        "embeddingModelId" -> S(p.model.modelId),
        "embeddingModelVersion" -> S(p.model.modelVersion),
        "embeddingDimension" -> AttrValue.n(p.model.dimension.toLong),
        "embeddingMetric" -> S(p.model.metric.wire),
        "windows" -> AttrValue.L(p.windows.map(S(_)))
      )
    )

  /** Strict decoding of a stored pointer of `layout`. */
  def fromItem(layout: VectorLayout, item: DynamoItem): Either[StorageError, VectorRunPointer] =
    val problems = Vector.newBuilder[String]
    def show(s: String) = ObjectStoreRules.show(s)
    def text(name: String): String = item.attributes.get(name) match
      case Some(AttrValue.S(s)) if s.trim.nonEmpty => s
      case Some(AttrValue.S(_)) => problems += s"$name: is blank"; ""
      case Some(_) => problems += s"$name: must be a string"; ""
      case None => problems += s"$name: is missing"; ""
    def whole(name: String): Long = item.attributes.get(name) match
      case Some(AttrValue.N(d)) if d.isWhole && d.isValidLong => d.toLong
      case Some(_) => problems += s"$name: must be a whole number"; 0L
      case None => problems += s"$name: is missing"; 0L
    def windowKeys(name: String): Vector[String] = item.attributes.get(name) match
      case Some(AttrValue.L(xs)) if xs.forall(_.isInstanceOf[AttrValue.S]) =>
        val keys = xs.collect { case AttrValue.S(v) => v }
        PointerBounds.windowProblems(keys).foreach(p => problems += s"$name: $p")
        keys
      case Some(_) => problems += s"$name: must be a list of strings"; Vector.empty
      case None => problems += s"$name: is missing"; Vector.empty
    item.attributes.keys.toVector.filterNot(Names.contains).sorted.foreach(k =>
      problems += s"${show(k)}: unknown attribute"
    )
    val partition = text(RunLedger.PartitionKey)
    val sk = text(RunLedger.SortKey)
    val version = text("recordVersion")
    val env = text("environment")
    val scope = text("runScope")
    val run = text("currentRunId")
    val token = text("loadToken")
    val modelId = text("embeddingModelId")
    val modelVersion = text("embeddingModelVersion")
    val metricText = text("embeddingMetric")
    val generation = whole("generation")
    val dimension = whole("embeddingDimension")
    val windows = windowKeys("windows")
    if partition.nonEmpty && partition != RunLedger.TargetPartition then
      problems += s"runId: ${show(partition)} is not ${RunLedger.TargetPartition}"
    if sk.nonEmpty && sk != layout.pointerSortKey then
      problems += s"sk: ${show(sk)} is not ${layout.pointerSortKey}"
    if version.nonEmpty && version != Version then
      problems += s"recordVersion: ${show(version)} is not $Version"
    val metric = EmbeddingDistanceMetric.values.find(_.wire == metricText)
    if metricText.nonEmpty && metric.isEmpty then
      problems += s"embeddingMetric: ${show(metricText)} is not a distance metric"
    if dimension < 0 || dimension > Int.MaxValue then
      problems += "embeddingDimension: out of range"
    val found = problems.result()
    if found.nonEmpty then Left(StorageError.Invalid("vector run pointer item", found))
    else if env != layout.environment.wire then
      Left(
        StorageError.ScopeMismatch(
          "vector pointer (environment)",
          layout.environment.wire,
          env
        )
      )
    else if scope != layout.runScope.wire then
      Left(
        StorageError.ScopeMismatch(
          "vector pointer (runScope)",
          layout.runScope.wire,
          scope
        )
      )
    else
      EmbeddingModels.of(modelId, modelVersion, dimension.toInt, metric.get).left.map {
        case StorageError.Invalid(_, ps) => StorageError.Invalid("vector run pointer item", ps)
        case other => other
      }.flatMap(model => VectorRunPointer.of(run, generation, token, model, windows))

  private def table(ledger: LedgerLayout): Either[StorageError, TableDef] = ledger.runLedgerTable

  /** The current pointer, or `None` when no load has completed. Reads only. */
  def read(
      store: DynamoStore,
      ledger: LedgerLayout,
      layout: VectorLayout
  ): Either[StorageError, Option[VectorRunPointer]] =
    for
      tbl <- table(ledger)
      found <- store.get(tbl, key(layout))
      pointer <- found match
        case None => Right(None)
        case Some(item) => fromItem(layout, item).map(Some(_))
    yield pointer

  /** The compare-and-set of the loader's last step. `next` must be exactly one generation above
    * `expected` (generation 1 when there is none).
    *
    *   - `expected = None`: a `putIfAbsent`. If an item exists and it is exactly `next` (generation
    *     and load token), the earlier acknowledgement was lost: [[PointerStep.AlreadyCurrent]]. Any
    *     other item: [[StorageError.StaleState]].
    *   - `expected = Some(e)`: an `update` conditioned on the stored generation being `e`'s. If the
    *     condition fails and the stored pointer is exactly `next`, the same lost-acknowledgement
    *     answer; any other stored pointer, or none: `StaleState`, and nothing is overwritten.
    *
    * The caller passes a store that retries transient faults (a lost acknowledgement that the store
    * recognises comes back as [[PointerStep.Advanced]]).
    */
  def advance(
      store: DynamoStore,
      ledger: LedgerLayout,
      layout: VectorLayout,
      expected: Option[VectorRunPointer],
      next: VectorRunPointer
  ): Either[StorageError, PointerStep] =
    def stale(stored: String) =
      Left(
        StorageError.StaleState(
          "vector run pointer",
          expected.fold("no pointer")(_.describe),
          stored
        )
      )
    def judge(held: Option[DynamoItem]): Either[StorageError, PointerStep] = held match
      case None => stale("no pointer")
      case Some(item) =>
        fromItem(layout, item) match
          case Right(p) if p == next => Right(PointerStep.AlreadyCurrent)
          case Right(p) => stale(p.describe)
          case Left(e) => Left(e)
    for
      _ <- Either.cond(
        next.generation == expected.fold(1L)(_.generation + 1),
        (),
        StorageError.InvalidArgument(
          s"the next pointer generation ${next.generation} must follow ${expected.fold("no pointer")(_.describe)}"
        )
      )
      tbl <- table(ledger)
      step <- expected match
        case None =>
          store.putIfAbsent(tbl, toItem(layout, next)).flatMap {
            case WriteResult.Applied(_) => Right(PointerStep.Advanced)
            case WriteResult.ConditionFailed(held) => judge(held)
          }
        case Some(e) =>
          val set =
            toItem(layout, next).attributes -- Vector(RunLedger.PartitionKey, RunLedger.SortKey)
          store
            .update(
              tbl,
              key(layout),
              set,
              Condition.AttributeEquals("generation", AttrValue.n(e.generation))
            )
            .flatMap {
              case WriteResult.Applied(_) => Right(PointerStep.Advanced)
              case WriteResult.ConditionFailed(held) => judge(held)
            }
    yield step
