package scholarchain.storage

import scholarchain.storage.contract.{InMemoryObjectHarness, ObjectHarness, ObjectStoreContract}
import scholarchain.storage.s3.ObjectStoreLimits

/** Contract of the object-storage port, exercised against the in-memory fake. The cases live in
  * [[ObjectStoreContract]]; a real adapter must pass the same cases (S5 reuses them). Every
  * capability is available on the fake, so no case is ignored.
  */
class ObjectStoreContractSpec extends ObjectStoreContract:
  protected def newHarness(limits: ObjectStoreLimits): ObjectHarness =
    new InMemoryObjectHarness(limits)
