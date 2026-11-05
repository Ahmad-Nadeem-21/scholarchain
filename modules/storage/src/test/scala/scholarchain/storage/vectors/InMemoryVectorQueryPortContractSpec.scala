package scholarchain.storage.vectors

import scholarchain.storage.contract.{
  InMemoryVectorQueryHarness,
  VectorQueryHarness,
  VectorQueryPortContract
}

/** The vector query port on the loaded fixture run, over the in-memory executor. The cases are in
  * [[VectorQueryPortContract]]; the S3 Vectors query adapter must give the same answers.
  */
class InMemoryVectorQueryPortContractSpec extends VectorQueryPortContract:
  protected def newHarness(): VectorQueryHarness = new InMemoryVectorQueryHarness
