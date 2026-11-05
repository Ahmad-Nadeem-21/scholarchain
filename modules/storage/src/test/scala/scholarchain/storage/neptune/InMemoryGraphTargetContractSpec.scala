package scholarchain.storage.neptune

import scholarchain.storage.contract.{
  GraphTargetContract,
  GraphTargetHarness,
  InMemoryGraphTargetHarness
}

/** The graph write port contract (scope claim, upsert, run-pointer compare-and-set), run against
  * the in-process credentialed target. The cases are in [[GraphTargetContract]]; the Neptune
  * adapter must pass the same ones.
  */
class InMemoryGraphTargetContractSpec extends GraphTargetContract:
  protected def newHarness(): GraphTargetHarness = new InMemoryGraphTargetHarness
