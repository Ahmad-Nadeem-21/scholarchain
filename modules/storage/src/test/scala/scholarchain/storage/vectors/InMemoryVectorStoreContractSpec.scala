package scholarchain.storage.vectors

import scholarchain.storage.contract.{
  InMemoryVectorStoreHarness,
  VectorStoreHarness,
  VectorWritePortContract
}

/** The vector write port rules, run against the in-memory store. The cases are in
  * [[VectorWritePortContract]]; the S3 Vectors adapter must pass the same ones.
  */
class InMemoryVectorStoreContractSpec extends VectorWritePortContract:
  protected def newHarness(): VectorStoreHarness = new InMemoryVectorStoreHarness
