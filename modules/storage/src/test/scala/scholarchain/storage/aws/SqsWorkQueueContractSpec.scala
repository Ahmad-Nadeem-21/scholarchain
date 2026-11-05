package scholarchain.storage.aws

import java.time.Instant

import scholarchain.storage.contract.{Capability, EmbeddingWorkQueueContract, QueueHarness}
import scholarchain.storage.vectors.QueueConfig

private[aws] object SqsFixtures:
  val WorkUrl = "https://sqs.us-east-1.amazonaws.com/123456789012/sc-dev-embedding-work"
  val DeadUrl = "https://sqs.us-east-1.amazonaws.com/123456789012/sc-dev-embedding-work-dlq"

/** The SQS adapter's real code over [[FakeSqsWire]] as a [[QueueHarness]]: requests are built and
  * responses read by the adapter exactly as for the service, the model only plays SQS.
  */
final class SqsModelQueueHarness(cfg: QueueConfig) extends QueueHarness:
  private var now: Instant = Instant.parse("2026-10-29T00:00:00Z")
  val wire =
    new FakeSqsWire(SqsFixtures.WorkUrl, SqsFixtures.DeadUrl, cfg.maxReceiveCount, () => now)
  private val adapter =
    new SqsEmbeddingWorkQueue(wire, cfg, SqsFixtures.WorkUrl, Some(SqsFixtures.DeadUrl), 0)
  def queue: scholarchain.storage.vectors.EmbeddingWorkQueue = adapter
  override def advance(seconds: Long): Unit = now = now.plusSeconds(seconds)
  def implementationClass: Class[?] = classOf[SqsEmbeddingWorkQueue]
  override def sent: Int = wire.sent
  override def acks: Int = wire.acks
  override def failNext(n: Int): Unit = wire.failNext(n)

/** The embedding work queue port contract passed by the SQS adapter over the SQS model. A standard
  * queue cannot recognise earlier-call duplicates or tell an old receipt from a live one, so those
  * two capabilities are not declared; every other case runs.
  */
class SqsWorkQueueContractSpec extends EmbeddingWorkQueueContract:
  override def capabilities: Set[Capability] =
    Capability.values.toSet - Capability.PendingDedupe - Capability.StrictReceipts

  protected def newHarness(cfg: QueueConfig): QueueHarness = new SqsModelQueueHarness(cfg)
