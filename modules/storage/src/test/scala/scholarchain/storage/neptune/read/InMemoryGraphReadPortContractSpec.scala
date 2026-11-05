package scholarchain.storage.neptune.read

import scholarchain.storage.contract.{
  GraphReadHarness,
  GraphReadPortContract,
  InMemoryGraphReadHarness
}

/** Template results of the read port on the loaded fixture graph, over the in-memory executor. The
  * cases are in [[GraphReadPortContract]]; the Neptune read adapter must give the same answers.
  */
class InMemoryGraphReadPortContractSpec extends GraphReadPortContract:
  protected def newHarness(): GraphReadHarness = new InMemoryGraphReadHarness
