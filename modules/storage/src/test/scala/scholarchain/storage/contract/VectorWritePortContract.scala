package scholarchain.storage.contract

import java.util.concurrent.atomic.AtomicInteger

import scholarchain.core.ids.ContentHash
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.contract.Capability.*
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.vectors.*
import scholarchain.storage.vectors.VectorFixtures.*

/** What [[VectorWritePortContract]] needs from a vector store under test. */
trait VectorStoreHarness:
  /** The store under test. */
  def store: VectorWritePort

  /** An existing, empty (for this harness's key prefix) index of dimension [[dimension]]. It is the
    * topic-and-institution summary index, so its metadata has no window.
    */
  def index: VectorIndexRef

  /** A reference to an index that does not exist. */
  def unknownIndex: VectorIndexRef

  /** The dimension of [[index]]. */
  def dimension: Int

  /** A key prefix unique to this harness instance; empty on the fake. Every vector key the suite
    * writes starts with it, so a live run shares an index safely.
    */
  def prefix: String = ""

  /** The class of the implementation, for the "no delete" reflection check. */
  def implementationClass: Class[?]

  /** Makes the next `n` put calls fail with `StorageError.Transient`
    * ([[Capability.FaultInjection]]).
    */
  def injectPutFaults(n: Int): Unit = throw new UnsupportedOperationException("injectPutFaults")

  /** Releases held resources. Never deletes vectors. */
  def cleanup(): Unit = ()

/** The in-memory vector store as a harness. */
final class InMemoryVectorStoreHarness extends VectorStoreHarness:
  private val l = layout()
  val index: VectorIndexRef = l.indexRef(VectorIndexType.TopicInstitutionSummary)
  val unknownIndex: VectorIndexRef = VectorIndexRef("b", "nope")
  val dimension: Int = Model.dimension
  private val fake = new InMemoryVectorStore(l.allIndexes.toSet, dimension)
  def store: VectorWritePort = fake
  def implementationClass: Class[?] = classOf[InMemoryVectorStore]
  override def injectPutFaults(n: Int): Unit = fake.injectPutFaults(n)

/** The vector write port (`VectorWritePort`: put, list, get) as a reusable suite. The in-memory
  * store runs it in `InMemoryVectorStoreContractSpec`; the S3 Vectors adapter (step A3) must pass
  * the same cases through a `RequiresAws`-tagged live spec.
  *
  * Contract points: a put is 1 to `maxPutBatch` vectors with distinct keys, the right dimension and
  * strictly valid metadata; the index must exist; a refused put changes nothing; a put of an
  * existing key REPLACES the vector completely (data and metadata); `list` returns keys and
  * metadata without data, in pages; `get` returns data and metadata and omits a missing key; there
  * is no delete.
  *
  * Capability-gated cases (IGNORED by name when missing): [[FaultInjection]] (the transient case)
  * and [[PureRules]] (the reflection check). Costly against real AWS: none writes more than a few
  * vectors; the 501-vector over-limit batch is refused before any write, and is gated by [[Costly]]
  * because an adapter that failed to refuse it client-side would write 501 vectors. The cases leave
  * their (few) vectors behind under a unique key prefix; the port has no delete (law 10), so a
  * cleanup need is reported to the infra owner, not performed here.
  */
abstract class VectorWritePortContract extends ContractSuite:

  /** A fresh harness. */
  protected def newHarness(): VectorStoreHarness

  private val namespaces = new AtomicInteger(0)

  private val OldRun = "run_v1_" + "7" * 32

  private final class Ctx:
    val h: VectorStoreHarness = newHarness()
    val s: VectorWritePort = h.store
    val ref: VectorIndexRef = h.index
    private val ns: String = h.prefix + s"c${namespaces.incrementAndGet()}-"
    def key(k: String): String = ns + k

    /** An entry as an older load or another tool would have left it. */
    def one(k: String, run: String = OldRun, text: String = "t"): VectorToPut =
      val meta = VectorMetadata(
        "topic",
        NeptuneFixtures.Topic1,
        None,
        run,
        Fixtures.Snapshot,
        "src-digest#all-years",
        MetricVersion,
        Model.modelId,
        Model.modelVersion,
        Vector(NeptuneFixtures.Topic1),
        ContentHash.of(text)
      )
      VectorToPut(key(k), DeterministicTextEmbedder.vectorFor(Model, text, Model.dimension), meta)

    def present(k: String): Boolean = ok(s.get(ref, Vector(key(k)))).nonEmpty

  contractTest("the vector index applies the service rules") {
    val c = new Ctx
    val s = c.s
    assert(err(s.put(c.ref, Vector.empty)).isInstanceOf[StorageError.InvalidArgument])
    whenCapable(Costly, "a put over maxPutBatch is refused as a whole") {
      assert(
        err(s.put(c.ref, Vector.tabulate(s.limits.maxPutBatch + 1)(i => c.one(s"k$i"))))
          .isInstanceOf[StorageError.InvalidArgument]
      )
    }
    assert(
      err(s.put(c.ref, Vector(c.one("a"), c.one("a")))).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.put(c.ref, Vector(c.one("a").copy(embedding = Vector(1f)))))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(s.put(c.h.unknownIndex, Vector(c.one("a")))).isInstanceOf[StorageError.NotFound]
    )
    assert(!c.present("a"), "a refused put changes nothing")
    ok(s.put(c.ref, Vector(c.one("a"))))
    val replacement = c.one("a", "run_v1_" + "1" * 32)
    ok(s.put(c.ref, Vector(replacement)))
    val stored = ok(s.get(c.ref, Vector(c.key("a")))).head
    assert(stored.metadata == replacement.metadata.toJson, "the put replaced the metadata")
    assert(ok(s.list(c.ref, None, 10)).vectors.forall(_.embedding.isEmpty), "a listing has no data")
    assert(ok(s.get(c.ref, Vector(c.key("a"), c.key("missing")))).map(_.key) == Vector(c.key("a")))
    assert(err(s.get(c.ref, Vector.empty)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.list(c.ref, None, 1001)).isInstanceOf[StorageError.InvalidArgument])
  }

  contractTest("a put of an existing key replaces the vector completely: data and metadata") {
    val c = new Ctx
    ok(c.s.put(c.ref, Vector(c.one("a", text = "first"))))
    val second = c.one("a", "run_v1_" + "2" * 32, text = "second")
    ok(c.s.put(c.ref, Vector(second)))
    val stored = ok(c.s.get(c.ref, Vector(c.key("a")))).head
    assert(stored.embedding.contains(second.embedding), "the data was replaced")
    assert(stored.metadata == second.metadata.toJson, "the metadata was replaced")
    // the same put again is idempotent
    ok(c.s.put(c.ref, Vector(second)))
    assert(ok(c.s.get(c.ref, Vector(c.key("a")))).head == stored)
  }

  contractTest("list returns keys and metadata in pages that cover every vector exactly once") {
    val c = new Ctx
    val keys = (1 to 5).map(i => c.key(f"k$i%02d")).toVector
    ok(c.s.put(c.ref, (1 to 5).toVector.map(i => c.one(f"k$i%02d"))))
    val seen = Vector.newBuilder[String]
    var token: Option[String] = None
    var pages = 0
    var more = true
    while more do
      val page = ok(c.s.list(c.ref, token, 2))
      assert(page.vectors.size <= 2)
      seen ++= page.vectors.map(_.key).filter(_.startsWith(c.key("")))
      token = page.next
      more = token.isDefined
      pages += 1
      assert(pages < 10000, "paging must end")
    assert(seen.result() == keys, "ordered by key, each once")
  }

  contractTest(
    "a transient fault is reported as Transient, writes nothing, and is the only retryable error",
    FaultInjection
  ) {
    val c = new Ctx
    c.h.injectPutFaults(1)
    val e = err(c.s.put(c.ref, Vector(c.one("a"))))
    assert(e.isInstanceOf[StorageError.Transient] && e.transient)
    assert(!c.present("a"), "a faulted put must not write")
    ok(c.s.put(c.ref, Vector(c.one("a"))))
    assert(!err(c.s.put(c.ref, Vector.empty)).transient)
  }

  contractTest(
    "the vector write port and its implementation have no delete, remove, clear, truncate or purge",
    PureRules
  ) {
    val c = new Ctx
    val bad =
      Set("delete", "remove", "clear", "truncate", "drop", "purge", "destroy", "wipe", "erase")
    val port = classOf[VectorWritePort].getMethods.map(_.getName.toLowerCase).toSet
    val impl = c.h.implementationClass.getMethods.map(_.getName.toLowerCase).toSet
    assert(port.forall(n => !bad.exists(n.contains)), port.toString)
    assert(impl.forall(n => !bad.exists(n.contains)), impl.toString)
    assert(port == Set("limits", "put", "list", "get"))
  }
