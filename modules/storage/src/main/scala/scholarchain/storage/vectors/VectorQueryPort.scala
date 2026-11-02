package scholarchain.storage.vectors

import scala.annotation.tailrec

import scholarchain.core.config.{DeploymentEnvironment, QueryBounds}
import scholarchain.core.ids.ChunkId
import scholarchain.core.model.{EmbeddingDistanceMetric, RunScope, YearWindow}
import scholarchain.core.modelcall.EmbeddingModelIdentity
import scholarchain.core.validation.Checks
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{DynamoStore, LedgerLayout, RetryPolicy}
import scholarchain.storage.s3.{ObjectRef, ObjectStoreRules, RuntimeKeys}

// ------------------------------------------------------------------ bounds

/** The largest top-K a caller may ask for. It comes from configuration (core
  * `query.max_vector_limit`, `QueryBounds.maxVectorLimit`), never from a literal here, and it can
  * never exceed the service's own limit (`VectorLimits.maxTopK`, 10,000 per QueryVectors request).
  * A configured value above the service limit is refused when the bounds are built, not silently
  * clamped.
  */
final case class VectorQueryBounds private (maxTopK: Int)

object VectorQueryBounds:
  def of(
      configuredMaxTopK: Int,
      limits: VectorLimits = VectorLimits.Default
  ): Either[StorageError, VectorQueryBounds] =
    if configuredMaxTopK < 1 || configuredMaxTopK > limits.maxTopK then
      Left(
        StorageError.InvalidArgument(
          s"configured top-K bound $configuredMaxTopK is outside 1..${limits.maxTopK} " +
            "(the S3 Vectors limit per QueryVectors request)"
        )
      )
    else Right(new VectorQueryBounds(configuredMaxTopK))

  /** From core configuration `query.max_vector_limit`. */
  def fromConfig(
      q: QueryBounds,
      limits: VectorLimits = VectorLimits.Default
  ): Either[StorageError, VectorQueryBounds] =
    if q == null then Left(StorageError.InvalidArgument("query bounds are missing"))
    else of(q.maxVectorLimit, limits)

// ------------------------------------------------------------------ request, store-facing query

/** What a caller asks. There is no free-form filter: the only filters are the typed fields below,
  * the document type (which also chooses the index), the optional entity and the optional year
  * window. The run filter is never a field: the port always adds the run it is pinned to.
  *
  * @param documentType
  *   a Spark summary document type; it routes the query to its index ([[VectorIndexType]]). An
  *   unknown one is refused
  * @param queryVector
  *   the embedding of the question, made by the model in `model` (storage makes no model call)
  * @param model
  *   the identity of the model that produced `queryVector`; refused unless it equals the model the
  *   served run was loaded with
  * @param topK
  *   1 to the configured bound ([[VectorQueryBounds]]), never above the service limit
  * @param entityId
  *   only vectors of this entity (`entityId`)
  * @param window
  *   only vectors of this year window (`windowKey`); only for the windowed document types
  *   (researcher-profile, community, collaboration-path). A window outside the pinned run's window
  *   set ([[VectorRunPointer.windows]]) is refused with [[StorageError.WindowNotServed]] before any
  *   vector query (D-40 item 4)
  * @param topicIds
  *   only vectors that reference at least one of these topics (any-of, Phase 8 D-04 item 3): each
  *   must be a topic ID ([[TopicIds.isTopicId]]), distinct, at most
  *   [[VectorMetadataSchema.MaxTopicIds]]; only for the document types that reference topics
  *   (researcher-profile, paper, topic). Rendered as `$or` of `$eq` on the filterable `topicIds`
  *   array (`$eq` on an array value matches any element, per the AWS metadata filtering page), one
  *   filter constraint per ID. A vector whose list was cut (`topicIdsTruncated`) matches only on
  *   the IDs it kept
  */
final case class VectorQuery(
    documentType: String,
    queryVector: Vector[Float],
    model: EmbeddingModelIdentity,
    topK: Int,
    entityId: Option[String] = None,
    window: Option[YearWindow] = None,
    topicIds: Vector[String] = Vector.empty
)

/** One QueryVectors request as it is sent: the index, the vector, the top-K and the metadata filter
  * as JSON. Only [[VectorQueries.render]] makes one, from a validated [[VectorQuery]] and the
  * pinned pointer; the constructor is package-private, so a caller outside `scholarchain.storage`
  * cannot build a request with an arbitrary filter. Distance and metadata are always requested.
  *
  * `constraints` is the number of filter constraints in `filter` (each compared value counts one;
  * the service allows 100 on an ENHANCED index).
  */
final case class RenderedVectorQuery private[storage] (
    index: VectorIndexRef,
    queryVector: Vector[Float],
    topK: Int,
    filter: ujson.Value,
    constraints: Int
)

/** One result as the service returns it: key, distance, and the stored metadata (filterable and
  * non-filterable) as raw JSON. It is decoded strictly by the port; nothing here is trusted.
  */
final case class RawVectorHit(key: String, distance: Double, metadata: ujson.Value)

/** The port's distance contract: every [[VectorHit.distance]] is finite and >= 0 (smaller is
  * nearer), whatever the executor returned.
  *
  * Floating-point noise can make a mathematically exact match come back as a tiny negative number
  * (for cosine, `1 - dot / (|a| |b|)` gives -2.2e-16 for identical vectors). Consumers refuse a
  * negative distance, so the port normalizes a finite distance in `(-NoiseTolerance, 0)` to 0.0.
  * Anything else outside the contract (NaN, infinite, or negative by `NoiseTolerance` or more) is
  * not noise: the hit is malformed, dropped and counted in [[DroppedHits.malformed]].
  */
object VectorDistance:
  /** 1e-9: about seven orders of magnitude above double rounding error of a unit-scale cosine
    * distance (~1e-16), and far below any distance that separates two different vectors.
    */
  val NoiseTolerance: Double = 1e-9

  /** The contract distance for `raw`, or None when it is not finite or is a real negative. */
  def normalize(raw: Double): Option[Double] =
    if raw.isNaN || raw.isInfinite then None
    else if raw >= 0.0 then Some(if raw == 0.0 then 0.0 else raw)
    else if raw > -NoiseTolerance then Some(0.0)
    else None

/** What a SDK adapter implements: send one [[RenderedVectorQuery]], return the hits (best first).
  * It is bound to a [[ReadOnlyVectorConnection]] by type, so an executor cannot be given a writer
  * credential, and it has no method that writes, puts, creates or deletes. Only
  * `StorageError.Transient` may be retried by the caller. A real adapter pages through results 100
  * at a time (`VectorLimits.maxQueryPage`) and returns at most `topK`.
  */
trait VectorQueryExecutor:
  def connection: ReadOnlyVectorConnection
  def limits: VectorLimits
  def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]]

/** The current-run pointer, read only. The DynamoDB adapter is [[DynamoVectorPointerReader]].
  *
  * A source states the (environment, run scope) of the deployment it reads. `open` compares it with
  * the port's layout and refuses a mismatch before any vector query (m3, review-report-13), so a
  * pointer of one scope can never be used over the indexes of another.
  */
trait VectorPointerReader:
  def environment: DeploymentEnvironment
  def runScope: RunScope
  def current(): Either[StorageError, Option[VectorRunPointer]]

/** Reads the shared pointer from the RunLedger table. It calls `get` and nothing else (the runtime
  * IAM role gets `dynamodb:GetItem` on that table only; Phase 12). Its scope is the vector
  * layout's; a ledger layout of another environment or run scope than the vector layout is a
  * [[StorageError.ScopeMismatch]] from `current()`.
  */
final class DynamoVectorPointerReader(
    store: DynamoStore,
    ledger: LedgerLayout,
    layout: VectorLayout
) extends VectorPointerReader:
  def environment: DeploymentEnvironment = layout.environment
  def runScope: RunScope = layout.runScope

  def current(): Either[StorageError, Option[VectorRunPointer]] =
    if ledger.environment != layout.environment then
      Left(
        StorageError.ScopeMismatch(
          "run ledger layout (environment)",
          layout.environment.wire,
          ledger.environment.wire
        )
      )
    else if ledger.runScope != layout.runScope then
      Left(
        StorageError.ScopeMismatch(
          "run ledger layout (runScope)",
          layout.runScope.wire,
          ledger.runScope.wire
        )
      )
    else VectorRunPointers.read(store, ledger, layout)

// ------------------------------------------------------------------ rendering

/** Builds the request. Every value is validated, and the filter is assembled from the fixed
  * allowlist of metadata keys (runId, documentType, embeddingModelId, embeddingModelVersion, and
  * optionally entityId, windowKey, topicIds) with the values as JSON strings, so no caller text can
  * add a key, an operator or a clause. A topic ID must match the strict topic ID format
  * ([[TopicIds.isTopicId]]) before it is rendered.
  */
private[storage] object VectorQueries:
  private val EntityId = "^[\\x21-\\x7E]{1,256}$".r

  private def eq(key: String, value: String): ujson.Value =
    ujson.Obj(key -> ujson.Obj("$eq" -> ujson.Str(value)))

  def render(
      q: VectorQuery,
      pinned: VectorRunPointer,
      layout: VectorLayout,
      bounds: VectorQueryBounds,
      limits: VectorLimits
  ): Either[StorageError, RenderedVectorQuery] =
    if q == null || q.documentType == null || q.queryVector == null || q.model == null ||
      q.entityId == null || q.window == null || q.topicIds == null
    then Left(StorageError.InvalidArgument("a vector query is incomplete"))
    else
      for
        t <- VectorIndexType.forDocumentType(q.documentType)
        _ <- Either.cond(
          q.model == pinned.model,
          (),
          StorageError.EmbeddingModelMismatch(pinned.model.fingerprint, q.model.fingerprint)
        )
        _ <- vector(q, pinned.model)
        _ <- Either.cond(
          q.topK >= 1 && q.topK <= bounds.maxTopK,
          (),
          StorageError.InvalidArgument(
            s"topK ${q.topK} is outside 1..${bounds.maxTopK} (configured bound, service limit " +
              s"${limits.maxTopK})"
          )
        )
        entity <- q.entityId match
          case None => Right(None)
          case Some(id) =>
            Either.cond(
              EntityId.matches(id),
              Some(id),
              StorageError.InvalidArgument(
                s"entityId ${ObjectStoreRules.show(id.take(64))} is not 1 to 256 printable ASCII " +
                  "characters"
              )
            )
        window <- q.window match
          case None => Right(None)
          case Some(w) =>
            if !VectorIndexType.isWindowed(t) then
              Left(StorageError.InvalidArgument(s"document type ${t.documentType} has no window"))
            else if Checks.window("window", w).nonEmpty then
              Left(StorageError.InvalidArgument(s"window ${w.startYear}-${w.endYear} is invalid"))
            // D-40 item 4: a well-formed window the pinned run does not serve is its own typed
            // refusal, not an empty answer; nothing has been sent
            else if !pinned.windows.contains(w.key) then
              Left(StorageError.WindowNotServed(w.key, pinned.runId, pinned.windows))
            else Right(Some(w.key))
        topics <- topicFilter(t, q.topicIds)
        clauses = Vector(
          eq(VectorMetadataSchema.RunId, pinned.runId),
          eq(VectorMetadataSchema.DocumentType, t.documentType),
          // m2 (review-report-13): after a failed same-run reload with another model, vectors of
          // that model carry the pinned run ID; without these two clauses they would fill top-K
          // and then be dropped, silently degrading recall.
          eq(VectorMetadataSchema.EmbeddingModelId, pinned.model.modelId),
          eq(VectorMetadataSchema.EmbeddingModelVersion, pinned.model.modelVersion)
        ) ++ entity.map(eq(VectorMetadataSchema.EntityId, _)) ++
          window.map(eq(VectorMetadataSchema.WindowKey, _)) ++
          topicClause(topics)
        // each compared value counts one constraint: a topic any-of counts one per ID
        constraints = clauses.size - (if topics.nonEmpty then 1 else 0) + topics.size
        _ <- Either.cond(
          constraints <= limits.maxFilterConstraints,
          (),
          StorageError.TooLarge(
            "filter constraints",
            constraints.toLong,
            limits.maxFilterConstraints.toLong
          )
        )
      yield RenderedVectorQuery(
        layout.indexRef(t),
        q.queryVector,
        q.topK,
        ujson.Obj("$and" -> ujson.Arr.from(clauses)),
        constraints
      )

  private def topicClause(topics: Vector[String]): Option[ujson.Value] =
    topics match
      case Vector() => None
      case Vector(one) => Some(eq(VectorMetadataSchema.TopicIds, one))
      case many =>
        Some(ujson.Obj("$or" -> ujson.Arr.from(many.map(eq(VectorMetadataSchema.TopicIds, _)))))

  private def topicFilter(
      t: VectorIndexType,
      topics: Vector[String]
  ): Either[StorageError, Vector[String]] =
    if topics.isEmpty then Right(topics)
    else if !VectorIndexType.hasTopics(t) then
      Left(StorageError.InvalidArgument(s"document type ${t.documentType} references no topics"))
    else if topics.size > VectorMetadataSchema.MaxTopicIds then
      Left(
        StorageError.InvalidArgument(
          s"${topics.size} topic IDs asked for, the most is ${VectorMetadataSchema.MaxTopicIds}"
        )
      )
    else
      topics.find(id => !TopicIds.isTopicId(id)) match
        case Some(bad) =>
          Left(
            StorageError.InvalidArgument(
              s"topic ID ${ObjectStoreRules.show(String.valueOf(bad).take(64))} is not a topic ID"
            )
          )
        case None =>
          Either.cond(
            topics.distinct.size == topics.size,
            topics,
            StorageError.InvalidArgument("topic IDs may not repeat")
          )

  /** The vector has the model's dimension and only finite values; a cosine query vector is not the
    * zero vector (its direction is undefined).
    */
  private def vector(q: VectorQuery, model: EmbeddingModelIdentity): Either[StorageError, Unit] =
    if q.queryVector.size != model.dimension then
      Left(
        StorageError.InvalidArgument(
          s"query vector has ${q.queryVector.size} values, the model has ${model.dimension}"
        )
      )
    else if q.queryVector.exists(f => f.isNaN || f.isInfinite) then
      Left(StorageError.InvalidArgument("query vector holds a value that is not finite"))
    else if model.metric == EmbeddingDistanceMetric.Cosine && q.queryVector.forall(_ == 0f) then
      Left(StorageError.InvalidArgument("a zero query vector has no cosine direction"))
    else Right(())

// ------------------------------------------------------------------ result

/** One served hit. `key` is the `summaryId`; `distance` is what the service returned (smaller is
  * closer for both metrics); `metadata` is the compact stored metadata (no text); `textRef` is the
  * stable ordinary-S3 object for the summary text, `KeyLayout.summaryText(key)`. The S3 load writes
  * that object (`SummaryTextWriter`, D-40 item 2) and the vector loader advances the shared pointer
  * only when every summary it serves has its text object with the right hash, so a hit of the
  * pinned run resolves. A text object is never deleted by this module.
  */
final case class VectorHit(
    key: String,
    distance: Double,
    metadata: VectorMetadata,
    textRef: ObjectRef
)

/** Hits the port received and did not serve, by reason. A non-zero count means the store ignored or
  * misapplied the filter (or holds a vector that this module did not write): a defect to look at,
  * never data to serve.
  *
  * @param otherRun
  *   metadata `runId` is not the run the port is pinned to
  * @param otherModel
  *   embedding model ID or version is not the pinned run's
  * @param outsideRequest
  *   document type, entity or window is not what was asked
  * @param malformed
  *   metadata that is not valid, a key that is not a summary ID, or a non-finite distance
  */
final case class DroppedHits(otherRun: Int, otherModel: Int, outsideRequest: Int, malformed: Int):
  def total: Int = otherRun + otherModel + outsideRequest + malformed

final case class VectorQueryResult(runId: String, hits: Vector[VectorHit], dropped: DroppedHits)

// ------------------------------------------------------------------ port

/** The RUNTIME (read) side of S3 Vectors. It shares nothing with the write port
  * [[VectorWritePort]]: no put, list, get-for-update, create or delete method, and no write-port
  * type in any signature.
  */
trait VectorQueryPort:
  def query(q: VectorQuery): Either[StorageError, VectorQueryResult]

/** The read port over an executor. The only way to get one is [[ExecutorVectorQueryPort.open]] (the
  * constructor is private).
  *
  * Open (D-29 pattern). It reads the shared current-run pointer once; no pointer is
  * [[StorageError.NoCurrentRun]]. It then verifies, once, every one of the five indexes against the
  * expected (environment, run scope) and the pointer's model with [[VectorIndexGuard.verify]]: a
  * missing index ([[StorageError.IndexMissing]]), a missing claim, another environment or scope, or
  * a dimension or metric that is not the run's all refuse. On any refusal no port exists and ZERO
  * vector queries were sent (only the pointer read and the index descriptions happened).
  *
  * Serving. The port is PINNED to the pointer it opened on (`pointer`). Every query carries the
  * filter `runId = pointer.runId` plus `documentType` (and optionally `entityId`, `windowKey`),
  * built from typed fields only. Old-run vectors that a not-yet-approved deletion plan has left in
  * the indexes are therefore never served; and, as a second line, any returned vector whose stored
  * `runId` (or model, document type, entity or window) is not what was asked for is dropped and
  * counted in [[VectorQueryResult.dropped]].
  *
  * Distance contract: every served distance is finite and >= 0, for any executor. Float noise in
  * `(-VectorDistance.NoiseTolerance, 0)` is normalized to 0.0; NaN, infinite or a larger negative
  * is a malformed hit (dropped, counted).
  *
  * Reopen after a load. A load that completes later moves the pointer, but this port keeps serving
  * the run it opened on, which a failed or later load may only partly leave in place (rewriting a
  * reused vector's metadata also rewrites its `runId`). Services must open a new port after each
  * completed load (D-33 item 4); this port never refreshes itself, so it can never mix two runs.
  */
final class ExecutorVectorQueryPort private (
    executor: VectorQueryExecutor,
    policy: RetryPolicy,
    layout: VectorLayout,
    keys: RuntimeKeys,
    bounds: VectorQueryBounds,
    val pointer: VectorRunPointer
) extends VectorQueryPort:
  private val lock = new Object
  private var retried = 0
  private var exhausted = 0

  /** Retries performed so far (not counting first attempts). */
  def retries: Int = lock.synchronized(retried)

  /** Calls that still failed after the last attempt. */
  def exhaustedCalls: Int = lock.synchronized(exhausted)

  /** The environment and run scope this port verified when it opened. */
  def scope: VectorLayout = layout

  private def attempt(r: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
    @tailrec
    def loop(n: Int): Either[StorageError, Vector[RawVectorHit]] =
      executor.query(r) match
        case Left(e) if e.transient && n < policy.maxAttempts =>
          lock.synchronized { retried += 1 }
          policy.sleep(policy.delayBefore(n))
          loop(n + 1)
        case Left(e) if e.transient =>
          lock.synchronized { exhausted += 1 }
          Left(e)
        case other => other
    loop(1)

  def query(q: VectorQuery): Either[StorageError, VectorQueryResult] =
    VectorQueries.render(q, pointer, layout, bounds, executor.limits).flatMap { request =>
      attempt(request).flatMap { raw =>
        if raw.size > request.topK then
          Left(
            StorageError.Invalid(
              s"vector query result ${request.index.show}",
              Vector(s"${raw.size} hits returned, over the request's topK of ${request.topK}")
            )
          )
        else if raw.map(_.key).distinct.size != raw.size then
          Left(
            StorageError.IntegrityFailure(
              s"the query result of ${request.index.show} repeats a key"
            )
          )
        else Right(decode(q, raw))
      }
    }

  private def distanceOf(h: RawVectorHit): Option[Double] = VectorDistance.normalize(h.distance)

  private def decode(q: VectorQuery, raw: Vector[RawVectorHit]): VectorQueryResult =
    var otherRun, otherModel, outside, malformed = 0
    val served = Vector.newBuilder[VectorHit]
    raw.foreach { h =>
      val decoded: Either[StorageError, (VectorMetadata, ObjectRef)] =
        if !ChunkId.isValid(h.key) || distanceOf(h).isEmpty then
          Left(StorageError.IntegrityFailure("hit"))
        else
          h.metadata match
            case o: ujson.Obj =>
              VectorMetadata.fromJson(o, executor.limits).flatMap(m =>
                keys.summaryText(h.key).map(m -> _)
              )
            case _ => Left(StorageError.IntegrityFailure("metadata"))
      decoded match
        case Left(_) => malformed += 1
        case Right((m, ref)) =>
          if m.runId != pointer.runId then otherRun += 1
          else if m.embeddingModelId != pointer.model.modelId ||
            m.embeddingModelVersion != pointer.model.modelVersion
          then otherModel += 1
          else if m.documentType != q.documentType ||
            q.entityId.exists(_ != m.entityId) ||
            q.window.exists(w => !m.windowKey.contains(w.key)) ||
            (q.topicIds.nonEmpty && !m.topicIds.exists(q.topicIds.contains))
          then outside += 1
          else served += VectorHit(h.key, distanceOf(h).get, m, ref)
    }
    VectorQueryResult(
      pointer.runId,
      served.result(),
      DroppedHits(otherRun, otherModel, outside, malformed)
    )

object ExecutorVectorQueryPort:
  /** Opens a read port for a deployment whose five indexes must carry the claim of `layout`
    * (environment, run scope, index type) and whose pointer names a completed run. `keys` builds
    * the text references and must be for the same (environment, run scope) as `layout`. Reads, once
    * each and with the same bounded retry as every read: the pointer, then the description of each
    * index. Never sends a vector query; on any refusal, no port exists.
    */
  def open(
      executor: VectorQueryExecutor,
      pointers: VectorPointerReader,
      admin: VectorIndexAdmin,
      layout: VectorLayout,
      keys: RuntimeKeys,
      bounds: VectorQueryBounds,
      policy: RetryPolicy = RetryPolicy.Default
  ): Either[StorageError, ExecutorVectorQueryPort] =
    if executor == null || pointers == null || admin == null || layout == null || keys == null ||
      bounds == null || policy == null
    then Left(StorageError.InvalidArgument("a vector read port needs all of its parts"))
    else if keys.environment != layout.environment then
      Left(
        StorageError.ScopeMismatch(
          "key layout (environment)",
          layout.environment.wire,
          keys.environment.wire
        )
      )
    else if keys.runScope != layout.runScope then
      Left(
        StorageError.ScopeMismatch(
          "key layout (runScope)",
          layout.runScope.wire,
          keys.runScope.wire
        )
      )
    else if pointers.environment != layout.environment then
      Left(
        StorageError.ScopeMismatch(
          "vector pointer source (environment)",
          layout.environment.wire,
          pointers.environment.wire
        )
      )
    else if pointers.runScope != layout.runScope then
      Left(
        StorageError.ScopeMismatch(
          "vector pointer source (runScope)",
          layout.runScope.wire,
          pointers.runScope.wire
        )
      )
    else
      for
        p <- retrying(policy)(pointers.current())
        pinned <- p.toRight(
          StorageError.NoCurrentRun(
            s"vector deployment ${layout.environment.wire}/${layout.runScope.wire}"
          )
        )
        _ <- VectorIndexType.values.toVector.foldLeft[Either[StorageError, Unit]](Right(()))(
          (acc, t) =>
            acc.flatMap(_ =>
              retrying(policy)(VectorIndexGuard.verify(admin, layout, t, pinned.model))
            )
        )
      yield new ExecutorVectorQueryPort(executor, policy, layout, keys, bounds, pinned)

  private def retrying[A](policy: RetryPolicy)(call: => Either[StorageError, A])
      : Either[StorageError, A] =
    @tailrec
    def loop(n: Int): Either[StorageError, A] =
      call match
        case Left(e) if e.transient && n < policy.maxAttempts =>
          policy.sleep(policy.delayBefore(n))
          loop(n + 1)
        case other => other
    loop(1)

// ------------------------------------------------------------------ in-memory executor (fake)

/** The query side of the in-memory vector store, for contract tests. It applies the documented
  * semantics the port relies on:
  *
  *   - the index must exist; the vector must have the index dimension; `topK` is 1 to the service
  *     limit; the filter has at most `maxFilterConstraints` constraints and names only FILTERABLE
  *     metadata keys (a non-filterable key is a validation error, as in the service);
  *   - the filter is evaluated BEFORE ranking (pre-filtering, as on an ENHANCED index), with
  *     `$and`, `$or` and `$eq`/`$in`/`$ne` over string values; a vector without the key does not
  *     match `$eq`;
  *   - hits are ordered by distance, smallest first, ties by key, at most `topK`; each carries its
  *     distance and all stored metadata (filterable and non-filterable).
  *
  * Simplifications: the search is exact (brute force), where the service is approximate and a
  * CLASSIC index with a filter may return fewer than `topK`; cosine distance is `1 - cosine
  * similarity` and Euclidean distance is the plain L2 norm (the documentation does not say whether
  * the service squares it), both in `Double`. The fake pages nothing.
  *
  * Test hooks, none of them part of the port: `queryCalls`, `received`, `ignoreFilter` (a store
  * that returns the nearest vectors whatever the filter says, to test the port's defensive checks),
  * and `injectFaults`.
  */
final class InMemoryVectorQueryExecutor(
    store: InMemoryVectorStore,
    val connection: ReadOnlyVectorConnection,
    metric: DistanceMetric
) extends VectorQueryExecutor:
  /** For the metric of an embedding model (core's enum), as the loader and the port see it. */
  def this(
      store: InMemoryVectorStore,
      connection: ReadOnlyVectorConnection,
      metric: EmbeddingDistanceMetric
  ) = this(store, connection, DistanceMetric.of(metric))

  private val lock = new Object
  private var calls = 0
  private var faults = 0
  private val log = scala.collection.mutable.ArrayBuffer.empty[RenderedVectorQuery]
  @volatile var ignoreFilter: Boolean = false

  def limits: VectorLimits = store.limits

  /** Every query received, including the ones that failed. */
  def queryCalls: Int = lock.synchronized(calls)

  def received: Vector[RenderedVectorQuery] = lock.synchronized(log.toVector)

  /** The next `n` queries fail with a transient error before they do anything else. */
  def injectFaults(n: Int): Unit = lock.synchronized { faults = n }

  private val Filterable = VectorMetadataSchema.FilterableKeys.toSet

  def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
    lock.synchronized {
      calls += 1
      log += request
      if faults > 0 then
        faults -= 1
        Left(StorageError.Transient("vector store is throttling"))
      else
        for
          _ <- Either.cond(
            request.topK >= 1 && request.topK <= limits.maxTopK,
            (),
            StorageError.InvalidArgument(s"topK is outside 1..${limits.maxTopK}")
          )
          _ <- Either.cond(
            request.constraints <= limits.maxFilterConstraints,
            (),
            StorageError.InvalidArgument("too many filter constraints")
          )
          _ <- Either.cond(
            request.queryVector.size == store.dimension,
            (),
            StorageError.InvalidArgument(
              s"query vector has ${request.queryVector.size} values, the index has ${store.dimension}"
            )
          )
          _ <- filterKeysOk(request.filter)
          rows <- store.rowsOf(request.index)
        yield
          val candidates =
            if ignoreFilter then rows else rows.filter(v => matches(request.filter, v.metadata))
          candidates
            .flatMap(v => v.embedding.map(e => (v, distance(request.queryVector, e))))
            .sortBy((v, d) => (d, v.key))
            .take(request.topK)
            .map((v, d) => RawVectorHit(v.key, d, v.metadata))
    }

  private val Operators = Set("$eq", "$ne", "$in")

  private def unsupported(op: String): Left[StorageError, Unit] =
    Left(StorageError.InvalidArgument(s"unsupported filter operator ${ObjectStoreRules.show(op)}"))

  private def filterKeysOk(filter: ujson.Value): Either[StorageError, Unit] =
    filter match
      case o: ujson.Obj =>
        o.value.foldLeft[Either[StorageError, Unit]](Right(())) { (acc, entry) =>
          acc.flatMap { _ =>
            entry match
              case ("$and" | "$or", ujson.Arr(xs)) =>
                xs.foldLeft[Either[StorageError, Unit]](Right(()))((a, x) =>
                  a.flatMap(_ => filterKeysOk(x))
                )
              case (op, _) if op.startsWith("$") => unsupported(op)
              case (key, _) if !Filterable.contains(key) =>
                Left(
                  StorageError.InvalidArgument(
                    s"filter on ${ObjectStoreRules.show(key)}: not a filterable metadata key"
                  )
                )
              case (_, cond: ujson.Obj) =>
                cond.value.keys.find(k => !Operators.contains(k)).fold[Either[StorageError, Unit]](
                  Right(())
                )(unsupported)
              case (_, _: ujson.Str) => Right(())
              case _ => Left(StorageError.InvalidArgument("unsupported filter condition"))
          }
        }
      case _ => Left(StorageError.InvalidArgument("a filter is a JSON object"))

  private def matches(filter: ujson.Value, metadata: ujson.Value): Boolean = filter match
    case o: ujson.Obj =>
      o.value.forall {
        case ("$and", ujson.Arr(xs)) => xs.forall(matches(_, metadata))
        case ("$or", ujson.Arr(xs)) => xs.exists(matches(_, metadata))
        case (key, cond) => field(key, cond, metadata)
      }
    case _ => false

  private def field(key: String, cond: ujson.Value, metadata: ujson.Value): Boolean =
    val stored = metadata match
      case m: ujson.Obj => m.value.get(key)
      case _ => None
    cond match
      case ujson.Str(s) => holds(stored, ujson.Str(s))
      case c: ujson.Obj =>
        c.value.forall {
          case ("$eq", v) => holds(stored, v)
          case ("$ne", v) => !holds(stored, v)
          case ("$in", ujson.Arr(vs)) => vs.exists(v => holds(stored, v))
          case _ => false
        }
      case _ => false

  /** `$eq` semantics: the stored value equals `v`, or, for an array value, one element does (AWS
    * metadata filtering page: "when comparing with an array metadata value, returns true if the
    * input value matches any element").
    */
  private def holds(stored: Option[ujson.Value], v: ujson.Value): Boolean =
    stored.exists {
      case ujson.Arr(xs) => xs.contains(v)
      case other => other == v
    }

  private def distance(a: Vector[Float], b: Vector[Float]): Double =
    metric match
      case DistanceMetric.Euclidean =>
        math.sqrt(a.zip(b).map((x, y) => (x.toDouble - y) * (x.toDouble - y)).sum)
      case DistanceMetric.Cosine =>
        val dot = a.zip(b).map((x, y) => x.toDouble * y).sum
        val na = math.sqrt(a.map(x => x.toDouble * x).sum)
        val nb = math.sqrt(b.map(x => x.toDouble * x).sum)
        // clamped to the mathematical range [0, 2]; rounding noise below the tolerance (-2.2e-16
        // or +1.1e-16 for an exact match) is snapped to 0.0 so a match is exactly 0.0
        if na == 0.0 || nb == 0.0 then 1.0
        else
          val c = math.min(2.0, math.max(0.0, 1.0 - dot / (na * nb)))
          if c < VectorDistance.NoiseTolerance then 0.0 else c
