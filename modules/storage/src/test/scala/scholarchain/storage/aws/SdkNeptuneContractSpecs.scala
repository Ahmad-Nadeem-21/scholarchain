package scholarchain.storage.aws

import scholarchain.storage.StorageError
import scholarchain.storage.contract.{
  Capability,
  GraphReadHarness,
  GraphReadPortContract,
  GraphTargetContract,
  GraphTargetHarness
}
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.read.ReadFixtures
import scholarchain.storage.s3.{InMemoryObjectStore, S3Location}

private[aws] object SdkNeptuneFixtures:
  val WriterRole = "arn:aws:iam::123456789012:role/scholarchain-test-graph-write"
  val BulkRole = "arn:aws:iam::123456789012:role/scholarchain-test-bulk-load"
  val Bucket = "scholarchain-test-curated"
  val Prefix = "graph/env=dev/neptune-bulk"

  def writerConnection: WriterGraphConnection =
    new WriterGraphConnection(
      GraphEndpoint.parse("graph.example.internal:8182").toOption.get,
      WriterCredential(CredentialRef.parse(WriterRole).toOption.get)
    )

  def bulkRole: CredentialRef = CredentialRef.parse(BulkRole).toOption.get

  def store(): InMemoryObjectStore = new InMemoryObjectStore(Set(Bucket))

  def staging(s: InMemoryObjectStore): BulkStaging =
    BulkStaging(s, S3Location(Bucket, Prefix))

  def target(wire: NeptuneModelWire, s: InMemoryObjectStore): SdkGraphTarget =
    new SdkGraphTarget(
      wire,
      writerConnection,
      staging(s),
      bulkRole,
      "us-east-1",
      poll = LoadPollPolicy.NoWait
    )

/** The read-port contract against the REAL adapter code ([[SdkGraphQueryExecutor]] under the real
  * [[scholarchain.storage.neptune.read.ExecutorGraphReadPort]]) over a model of the data API
  * ([[NeptuneModelWire]]) holding the loaded fixture graph. No network. The live spec checks
  * Neptune itself.
  */
final class SdkGraphReadHarness extends GraphReadHarness:
  private val fixture = ReadFixtures.loaded()
  private val graph = fixture._2
  val wire = new NeptuneModelWire(graph, SdkNeptuneFixtures.store())
  private val executor = new SdkGraphQueryExecutor(wire, ReadFixtures.readerConnection)
  val port: scholarchain.storage.neptune.read.GraphReadPort = ReadFixtures.openPort(executor)
  override def queryCalls: Int = wire.queryCalls
  override def edge(id: String): Option[GraphEdgeRecord] = graph.edge(id)
  override def node(id: String): Option[GraphNodeRecord] = graph.node(id)

class SdkGraphReadPortContractSpec extends GraphReadPortContract:
  protected def newHarness(): GraphReadHarness = new SdkGraphReadHarness

/** Counts the calls that reach the target at the port level (the wire makes several statements per
  * call), so the contract's `Counters` cases hold for the adapter.
  */
final class CountingTarget(inner: CredentialedGraphTarget) extends CredentialedGraphTarget:
  private val lock = new Object
  private var claims, upserts, pointers, reads = 0
  private var changed = 0L
  def connection: WriterGraphConnection = inner.connection
  def limits: GraphTargetLimits = inner.limits
  def pointerCalls: Int = lock.synchronized(pointers)
  def writeCalls: Int = lock.synchronized(claims + upserts + pointers)
  def readCalls: Int = lock.synchronized(reads)
  def recordsChanged: Long = lock.synchronized(changed)

  def recordedScope: Either[StorageError, Option[GraphScope]] =
    lock.synchronized { reads += 1 }
    inner.recordedScope
  def claimScope(scope: GraphScope): Either[StorageError, GraphClaim] =
    lock.synchronized { claims += 1 }
    inner.claimScope(scope)
  def inventory: Either[StorageError, GraphInventory] =
    lock.synchronized { reads += 1 }
    inner.inventory
  def upsert(scope: GraphScope, batch: GraphWriteBatch): Either[StorageError, GraphWriteResult] =
    lock.synchronized { upserts += 1 }
    val r = inner.upsert(scope, batch)
    r.foreach(w =>
      lock.synchronized {
        changed += w.nodesCreated + w.nodesUpdated + w.edgesCreated + w.edgesUpdated
      }
    )
    r
  def currentPointer: Either[StorageError, Option[RunPointer]] =
    lock.synchronized { reads += 1 }
    inner.currentPointer
  def advancePointer(
      scope: GraphScope,
      expected: Option[RunPointer],
      next: RunPointer
  ): Either[StorageError, PointerStep] =
    lock.synchronized { pointers += 1 }
    inner.advancePointer(scope, expected, next)

final class SdkGraphTargetHarness extends GraphTargetHarness:
  val objects: InMemoryObjectStore = SdkNeptuneFixtures.store()
  val wire = new NeptuneModelWire(new InMemoryGraphTarget(), objects)
  private val counting = new CountingTarget(SdkNeptuneFixtures.target(wire, objects))
  def target: GraphTarget = counting
  override def failNext(n: Int): Unit = wire.failNext(n)
  override def pointerCalls: Int = counting.pointerCalls
  override def writeCalls: Int = counting.writeCalls
  override def readCalls: Int = counting.readCalls
  override def recordsChanged: Long = counting.recordsChanged

/** The write-port contract against the REAL adapter code ([[SdkGraphTarget]]) over the model wire.
  * Every case needs an empty graph; the model gives each case its own. The live spec runs a serial
  * subset against a pre-provisioned empty cluster (the port has no reset, law 10).
  */
class SdkGraphTargetContractSpec extends GraphTargetContract:
  override def capabilities: Set[Capability] =
    Set(
      Capability.Counters,
      Capability.FaultInjection,
      Capability.PureRules,
      Capability.Costly
    )
  protected def newHarness(): GraphTargetHarness = new SdkGraphTargetHarness
