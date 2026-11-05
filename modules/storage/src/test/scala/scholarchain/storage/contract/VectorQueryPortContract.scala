package scholarchain.storage.contract

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.YearWindow
import scholarchain.storage.StorageError
import scholarchain.storage.contract.Capability.*
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.s3.ObjectRef
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.VectorFixtures.*

/** What [[VectorQueryPortContract]] needs: a query port opened on a vector deployment that holds
  * one loaded run of the standard fixture documents (`VectorFixtures.Docs`), one per document type.
  */
trait VectorQueryHarness:
  /** The query port, pinned to the fixture run. */
  def port: VectorQueryPort

  /** The run ID of the loaded fixture run. */
  def runId: String

  /** The vector key (summary ID) the loader gave the fixture document of `documentType`. */
  def keyOf(documentType: String): String

  /** The ordinary-S3 text reference of a vector key. */
  def textRef(key: String): ObjectRef

  /** The embedding of `text` under the deployment's model (what a question about it would be). */
  def vectorOf(text: String): Vector[Float]

  /** The configured top-K bound of the port. */
  def maxTopK: Int

  /** Vector queries that reached the index ([[Capability.Counters]]). */
  def queryCalls: Int = throw new UnsupportedOperationException("queryCalls")

  /** The index the most recent query was sent to ([[Capability.Inspection]]). */
  def lastIndexQueried: VectorIndexRef = throw new UnsupportedOperationException("lastIndex")

  /** The index a document type must be routed to ([[Capability.Inspection]]). */
  def indexOf(documentType: String): VectorIndexRef =
    throw new UnsupportedOperationException("indexOf")

  /** Releases held resources. Never deletes vectors. */
  def cleanup(): Unit = ()

/** The fixture deployment loaded by the real loader and read through the in-memory executor. */
final class InMemoryVectorQueryHarness extends VectorQueryHarness:
  private val d = new Deployment
  private val run = vectorRun(attempt = 1)
  d.loadOk(run)
  val port: ExecutorVectorQueryPort =
    d.open().fold(e => throw new AssertionError(e.message), identity)
  def runId: String = run.run.runId
  def keyOf(documentType: String): String =
    run.rows.find(_.value("documentType").str == documentType).get("summaryId").str
  def textRef(key: String): ObjectRef = d.keys.summaryText(key).toOption.get
  def vectorOf(text: String): Vector[Float] = d.vectorOf(text)
  def maxTopK: Int = d.bounds.maxTopK
  override def queryCalls: Int = d.executor.queryCalls
  override def lastIndexQueried: VectorIndexRef = d.executor.received.last.index
  override def indexOf(documentType: String): VectorIndexRef =
    d.l.indexRef(VectorIndexType.forDocumentType(documentType).toOption.get)

/** The vector query port (`VectorQueryPort`) on a loaded fixture run, as a reusable suite: routing
  * by document type, the served hit (key, distance, metadata, text reference), the typed refusals,
  * and the window rule. The in-memory executor runs it in `InMemoryVectorQueryPortContractSpec`;
  * the S3 Vectors query adapter (step A3) must give the same answers on an index loaded with the
  * same fixture, through a `RequiresAws`-tagged live spec.
  *
  * Capability-gated parts (reported through `info`, never silent): [[Counters]] for "refused
  * without a query", [[Inspection]] for "routed to its own index". Queries are read-only and
  * bounded (top-K at most the configured bound), so no case is costly against real AWS beyond the
  * per-query charge.
  *
  * What stays in the fake-specific `VectorQuerySpec` (it needs the executor's received requests, a
  * second load, a store that ignores filters, or a stub executor): the filter built from typed
  * fields, the old-run filtering, the distance normalisation, the retries and the executor's own
  * semantics.
  */
abstract class VectorQueryPortContract extends ContractSuite:

  /** A fresh harness: a port over the loaded fixture run. */
  protected def newHarness(): VectorQueryHarness

  private val AllDocs = Docs

  private def q(h: VectorQueryHarness, documentType: String, topK: Int = 5): VectorQuery =
    VectorQuery(
      documentType,
      h.vectorOf(AllDocs.find(_.documentType == documentType).get.text),
      Model,
      topK
    )

  contractTest(
    "every document type is routed to its own index and returns its vector with a text ref"
  ) {
    val h = newHarness()
    AllDocs.foreach { doc =>
      val r = ok(h.port.query(q(h, doc.documentType)))
      whenCapable(Inspection, s"${doc.documentType} is routed to its own index") {
        assert(h.lastIndexQueried == h.indexOf(doc.documentType), doc.documentType)
      }
      assert(r.runId == h.runId && r.dropped.total == 0)
      assert(r.hits.size == 1, doc.documentType)
      val hit = r.hits.head
      assert(hit.key == h.keyOf(doc.documentType))
      assert(hit.distance < 1e-6, "the vector of the same text is at distance 0")
      assert(hit.metadata.documentType == doc.documentType && hit.metadata.entityId == doc.entityId)
      assert(hit.metadata.runId == h.runId)
      assert(hit.metadata.textHash == ContentHash.of(doc.text))
      assert(hit.metadata.embeddingModelId == Model.modelId)
      assert(hit.textRef == h.textRef(hit.key))
      assert(hit.textRef.key.endsWith(".txt") && hit.textRef.key.contains("/summaries/"))
    }
  }

  contractTest("an unknown document type is refused before any query") {
    val h = newHarness()
    val before = if has(Counters) then h.queryCalls else 0
    val e = h.port.query(VectorQuery("institution", h.vectorOf("x"), Model, 5))
    assert(err(e).isInstanceOf[StorageError.InvalidArgument])
    whenCapable(Counters, "no query was sent") { assert(h.queryCalls == before) }
  }

  contractTest("topK, vector, entity and window bounds are typed refusals with no query") {
    val h = newHarness()
    val base = q(h, "researcher-profile")
    val bad = Vector(
      "topK 0" -> base.copy(topK = 0),
      "topK negative" -> base.copy(topK = -3),
      "topK over the configured bound" -> base.copy(topK = h.maxTopK + 1),
      "topK over the service limit" -> base.copy(topK = VectorLimits.Default.maxTopK + 1),
      "empty entity" -> base.copy(entityId = Some("")),
      "entity with a space" -> base.copy(entityId = Some("a b")),
      "entity over 256 characters" -> base.copy(entityId = Some("a" * 257)),
      "entity with a control character" -> base.copy(entityId = Some("a\u0000b")),
      "hostile entity text" ->
        base.copy(entityId = Some("""x"}}, {"$or": [{"runId": {"$ne": "y""")),
      "inverted window" -> base.copy(window = Some(YearWindow(2020, 2019))),
      "window on a paper" -> q(h, "paper").copy(window = Some(YearWindow(2015, 2019))),
      "short vector" -> base.copy(queryVector = base.queryVector.drop(1)),
      "NaN in the vector" -> base.copy(queryVector = base.queryVector.updated(0, Float.NaN)),
      "infinity in the vector" ->
        base.copy(queryVector = base.queryVector.updated(0, Float.PositiveInfinity)),
      "zero vector under cosine" -> base.copy(queryVector = Vector.fill(Model.dimension)(0f))
    )
    val before = if has(Counters) then h.queryCalls else 0
    bad.foreach((what, query) =>
      assert(err(h.port.query(query)).isInstanceOf[StorageError.InvalidArgument], what)
    )
    whenCapable(Counters, "the refusals sent no query") { assert(h.queryCalls == before) }
    // the edges are accepted
    assert(h.port.query(base.copy(topK = 1)).isRight)
    assert(h.port.query(base.copy(topK = h.maxTopK)).isRight)
    whenCapable(Counters, "the two accepted edges sent two queries") {
      assert(h.queryCalls == before + 2)
    }
  }

  contractTest("an incomplete query is refused, not defaulted") {
    val h = newHarness()
    val before = if has(Counters) then h.queryCalls else 0
    assert(err(h.port.query(null)).isInstanceOf[StorageError.InvalidArgument])
    assert(
      err(h.port.query(q(h, "paper").copy(documentType = null)))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    whenCapable(Counters, "no query was sent") { assert(h.queryCalls == before) }
  }

  contractTest(
    "hits come best first, are bounded by topK, and a window the run does not serve is refused"
  ) {
    val h = newHarness()
    val all = ok(h.port.query(q(h, "researcher-profile", topK = 5)))
    assert(all.hits.size <= 5)
    assert(all.hits.map(_.distance) == all.hits.map(_.distance).sorted, "best first")
    assert(ok(h.port.query(q(h, "researcher-profile", topK = 1))).hits.size <= 1)
    val ofEntity =
      ok(h.port.query(q(h, "researcher-profile").copy(entityId = Some(NeptuneFixtures.R1))))
    assert(ofEntity.hits.forall(_.metadata.entityId == NeptuneFixtures.R1))
    val before = if has(Counters) then h.queryCalls else 0
    // D-40 item 4: a window the run does not serve is a typed refusal, not an empty answer
    val none =
      h.port.query(q(h, "researcher-profile").copy(window = Some(YearWindow(1990, 1994))))
    assert(err(none).isInstanceOf[StorageError.WindowNotServed])
    whenCapable(Counters, "the refusal sent no query") { assert(h.queryCalls == before) }
  }
