package scholarchain.storage.vectors

import scholarchain.storage.contract.{
  EmbeddingWorkQueueContract,
  InMemoryQueueHarness,
  QueueHarness
}

/** The embedding work queue port and its in-process fake: SQS-like semantics, bounded in batch,
  * message size and depth, with a lease, redelivery, a dead-letter side and idempotent re-enqueue.
  * The cases are in [[EmbeddingWorkQueueContract]]; the SQS adapter must pass the same ones.
  */
class InMemoryEmbeddingWorkQueueContractSpec extends EmbeddingWorkQueueContract:
  protected def newHarness(cfg: QueueConfig): QueueHarness = new InMemoryQueueHarness(cfg)
