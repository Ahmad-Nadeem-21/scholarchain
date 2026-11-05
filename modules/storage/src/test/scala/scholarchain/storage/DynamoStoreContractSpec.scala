package scholarchain.storage

import scholarchain.storage.contract.{DynamoHarness, DynamoStoreContract, InMemoryDynamoHarness}

/** The DynamoDB port contract, run against the in-memory fake. The cases live in
  * [[DynamoStoreContract]] so that the real SDK adapter runs the very same assertions (D-23 nit 5).
  * Every capability is available on the fake, so no case is ignored.
  */
class DynamoStoreContractSpec extends DynamoStoreContract:
  protected def newHarness(): DynamoHarness = new InMemoryDynamoHarness
