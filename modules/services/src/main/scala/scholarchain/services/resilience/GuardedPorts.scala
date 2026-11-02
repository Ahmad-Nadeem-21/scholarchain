package scholarchain.services.resilience

import scholarchain.core.modelcall.{
  EmbeddingModelIdentity,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  TextEmbedder
}
import scholarchain.services.ServicePorts
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoLimits,
  DynamoStore,
  ItemKey,
  QueryPage,
  SortCondition,
  TableDef,
  WriteResult
}
import scholarchain.storage.neptune.read.*
import scholarchain.storage.s3.{
  ListPage,
  ObjectHead,
  ObjectRef,
  ObjectStore,
  ObjectStoreLimits,
  PutOutcome,
  StoredObject
}
import scholarchain.storage.vectors.{
  EmbeddingTextSource,
  EmbeddingWorkItem,
  VectorQuery,
  VectorQueryPort,
  VectorQueryResult
}

/** Decorators that put [[Resilience]] around each port. They add nothing else: every method passes
  * its arguments through and returns the port's own answer.
  *
  * Reads (get, query, head, list, every graph and vector read, the summary-text read) are retried
  * on a transient failure. Writes and model calls are attempted once.
  */
final class GuardedDynamoStore(inner: DynamoStore, r: Resilience) extends DynamoStore:
  def limits: DynamoLimits = inner.limits

  def put(
      table: TableDef,
      item: DynamoItem,
      condition: Condition
  ): Either[StorageError, WriteResult] =
    r.storage(Downstream.Dynamo, idempotentRead = false)(inner.put(table, item, condition))

  def get(table: TableDef, key: ItemKey): Either[StorageError, Option[DynamoItem]] =
    r.storage(Downstream.Dynamo, idempotentRead = true)(inner.get(table, key))

  def update(
      table: TableDef,
      key: ItemKey,
      set: Map[String, AttrValue],
      condition: Condition
  ): Either[StorageError, WriteResult] =
    r.storage(Downstream.Dynamo, idempotentRead = false)(inner.update(table, key, set, condition))

  def query(
      table: TableDef,
      partition: String,
      sort: Option[SortCondition],
      pageSize: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, QueryPage] =
    r.storage(Downstream.Dynamo, idempotentRead = true)(
      inner.query(table, partition, sort, pageSize, startAfter)
    )

final class GuardedObjectStore(inner: ObjectStore, r: Resilience) extends ObjectStore:
  def limits: ObjectStoreLimits = inner.limits

  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ): Either[StorageError, PutOutcome] =
    r.storage(Downstream.Objects, idempotentRead = false)(
      inner.putIfAbsent(ref, bytes, contentType, userMetadata)
    )

  def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] =
    r.storage(Downstream.Objects, idempotentRead = true)(inner.head(ref))

  def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
    r.storage(Downstream.Objects, idempotentRead = true)(inner.get(ref, maxBytes))

  def list(
      bucket: String,
      prefix: String,
      continuation: Option[String],
      pageSize: Int
  ): Either[StorageError, ListPage] =
    r.storage(Downstream.Objects, idempotentRead = true)(
      inner.list(bucket, prefix, continuation, pageSize)
    )

final class GuardedTexts(inner: EmbeddingTextSource, r: Resilience) extends EmbeddingTextSource:
  def text(item: EmbeddingWorkItem): Either[StorageError, String] =
    r.storage(Downstream.Objects, idempotentRead = true)(inner.text(item))

final class GuardedGraphPort(inner: GraphReadPort, r: Resilience) extends GraphReadPort:
  private def read[A](call: => Either[StorageError, A]) =
    r.storage(Downstream.Graph, idempotentRead = true)(call)

  def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]] =
    read(inner.researcher(q))
  def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]] =
    read(inner.coauthors(q))
  override def coauthorsPage(q: CoauthorsPageQuery): Either[StorageError, CoauthorPage] =
    read(inner.coauthorsPage(q))
  def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]] =
    read(inner.coauthorEdge(q))
  def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]] =
    read(inner.neighbourhood(q))
  def candidatesByNormalizedName(
      q: MentionsByNormalizedNameQuery
  ): Either[StorageError, NameCandidates] = read(inner.candidatesByNormalizedName(q))
  def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers] =
    read(inner.rankByMetric(q))

final class GuardedVectorPort(inner: VectorQueryPort, r: Resilience) extends VectorQueryPort:
  def query(q: VectorQuery): Either[StorageError, VectorQueryResult] =
    r.storage(Downstream.Vector, idempotentRead = true)(inner.query(q))

final class GuardedLlm(inner: LlmPort, r: Resilience) extends LlmPort:
  def model = inner.model
  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
    r.model(inner.complete(request))

final class GuardedEmbedder(inner: TextEmbedder, r: Resilience) extends TextEmbedder:
  def model: EmbeddingModelIdentity = inner.model
  def embed(text: String): Either[ModelCallError, Vector[Float]] = r.model(inner.embed(text))

object GuardedPorts:
  /** The same ports with resilience around each. Opening a port is also guarded (breaker and
    * timeout, no retry: the refresher tries again at its next tick), and the session it returns
    * holds a guarded port.
    */
  def wrap(ports: ServicePorts, r: Resilience): ServicePorts =
    ports.copy(
      dynamo = new GuardedDynamoStore(ports.dynamo, r),
      objects = new GuardedObjectStore(ports.objects, r),
      openGraph = () =>
        r.storage(Downstream.Graph, idempotentRead = false)(ports.openGraph()).map(s =>
          s.copy(port = new GuardedGraphPort(s.port, r))
        ),
      openVector = () =>
        r.storage(Downstream.Vector, idempotentRead = false)(ports.openVector()).map(s =>
          s.copy(port = new GuardedVectorPort(s.port, r))
        ),
      plannerLlm = new GuardedLlm(ports.plannerLlm, r),
      synthesisLlm = new GuardedLlm(ports.synthesisLlm, r),
      embedder = new GuardedEmbedder(ports.embedder, r),
      texts = new GuardedTexts(ports.texts, r)
    )
