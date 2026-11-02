package scholarchain.tests.contracts

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ConfigContract
import scholarchain.storage.neptune.read.GraphQueryLimits

/** Phase 10 (report 10-0d): core cannot depend on storage, so the largest graph page the REST
  * runtime may serve (`ConfigContract.MaxGraphPage`) and the most rows a storage graph template
  * returns (`GraphQueryLimits.MaxResults`) are two constants that must stay equal. This test is the
  * only place that sees both.
  */
class GraphPageCapPinContractSpec extends AnyFunSuite:

  test("core MaxGraphPage equals storage GraphQueryLimits.MaxResults, both 100") {
    assert(ConfigContract.MaxGraphPage == GraphQueryLimits.MaxResults)
    assert(ConfigContract.MaxGraphPage == 100)
  }

  test("the default page size of storage does not exceed the shared cap") {
    assert(GraphQueryLimits.DefaultResults >= 1)
    assert(GraphQueryLimits.DefaultResults <= ConfigContract.MaxGraphPage)
  }
