package scholarchain.storage.aws

import scholarchain.storage.contract.{ObjectHarness, ObjectStoreContract}
import scholarchain.storage.s3.ObjectStoreLimits

/** The object-store contract against the REAL adapter code ([[SdkObjectStore]]) over a model of S3
  * ([[FakeS3Wire]]), with no network. It checks that the translation (conditional put, hash,
  * metadata, listing, paging, argument rules) satisfies the same cases as the in-memory fake. The
  * live spec ([[S3ObjectStoreLiveSpec]]) is what checks the service itself.
  */
class SdkObjectStoreContractSpec extends ObjectStoreContract:
  protected def newHarness(limits: ObjectStoreLimits): ObjectHarness = new ObjectHarness:
    val bucket: String = "sc-test-artifacts"
    private val wire = new FakeS3Wire(Set(bucket, "sc-other"))
    private val sdk = new SdkObjectStore(wire, limits)
    def store: scholarchain.storage.s3.ObjectStore = sdk
    def implementationClass: Class[?] = classOf[SdkObjectStore]
    override def writeCount: Int = wire.written
    override def injectTransientFaults(n: Int): Unit = wire.injectFaults(n)
