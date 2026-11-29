package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

class LoadCostSpec extends AnyFunSuite:
  private val p = LoadPricing.RecordedUnverified

  test("Titan is priced per 1,000 input tokens: 1,000,000 tokens cost USD 0.02") {
    assert(p.titanUsd(1000000L) == BigDecimal("0.02"))
  }

  test("the token estimate is a documented chars/3 upper bound, at least one") {
    assert(TokenEstimator.estimate("") == 1)
    assert(TokenEstimator.estimate("abc") == 1)
    assert(TokenEstimator.estimate("abcd") == 2)
    assert(TokenEstimator.estimate("x" * 3000) == 1000)
  }

  test("the estimate has every part and the per-1,000-query figure; PUT uses the larger basis") {
    val e = LoadCost.estimate(p, 0L, 7000000L, 10000L, 60000000L, 1000)
    assert(e.embedUsd == BigDecimal("0.140000"))
    // 60 MB: by size 0.012, by count 10,000 vectors x 0.005 / 1000 = 0.05 -> the larger
    assert(e.putUsd == BigDecimal("0.050000"))
    assert(e.storageMonthUsd == BigDecimal("0.003600"))
    assert(e.per1000QueriesUsd > BigDecimal("0.0025") && e.per1000QueriesUsd < BigDecimal("0.01"))
    assert(e.totalUsd == e.embedUsd + e.putUsd + e.storageMonthUsd + e.queryUsd)
    assert(e.totalUsd < CostCap.MaxUsd)
  }

  test("spent tokens of earlier runs are part of the estimate") {
    val fresh = LoadCost.estimate(p, 0L, 1000L, 1L, 100L, 0)
    val resumed = LoadCost.estimate(p, 5000000L, 1000L, 1L, 100L, 0)
    assert(resumed.embedUsd > fresh.embedUsd)
  }

  test("the cost cap parameter defaults to 0.50, can be lowered and cannot be raised") {
    assert(CostCap.parse(None) == Right(BigDecimal("0.50")))
    assert(CostCap.parse(Some("0.10")) == Right(BigDecimal("0.10")))
    assert(CostCap.parse(Some("0.50")).isRight)
    assert(CostCap.parse(Some("0.5001")).isLeft)
    assert(CostCap.parse(Some("-1")).isLeft)
    assert(CostCap.parse(Some("abc")).isLeft)
  }

  test("the recorded prices are labelled unverified until a human sets verifiedOn") {
    assert(p.verifiedOn.isEmpty && !p.isVerified)
    assert(p.verification.contains("prices UNVERIFIED - human re-check required"))
    assert(p.region == "us-east-1")
    assert(p.sources.contains("https://aws.amazon.com/bedrock/pricing/"))
    assert(p.sources.contains("https://aws.amazon.com/s3/pricing/"))
    val checked = p.copy(verifiedOn = Some(java.time.LocalDate.of(2026, 11, 27)))
    assert(checked.isVerified && checked.verification.contains("verified by a human on 2026-11-27"))
    assert(!checked.verification.contains("UNVERIFIED"))
  }

  test("every PutVectors call is billed for at least the per-PUT minimum (128 KiB assumption)") {
    assert(p.putMinBillableBytes == 131072L)
    assert(LoadCost.putCallBillableBytes(p, 5000L) == 131072L)
    assert(LoadCost.putCallBillableBytes(p, 200000L) == 200000L)
    // 45 vectors of 5,000 bytes in one index, batches of 20: calls of 20, 20, 5 -> 3 x 128 KiB
    val units = Vector.fill(45)(("idx", 5000L))
    val (bytes, calls) = LoadCost.putBillableBytes[(String, Long)](p, units, _._1, _._2, 20)
    assert(calls == 3L && bytes == 3 * 131072L)
    // a batch never spans two indexes
    val two = Vector.fill(3)(("a", 10L)) ++ Vector.fill(3)(("b", 10L))
    assert(LoadCost.putBillableBytes[(String, Long)](p, two, _._1, _._2, 20)._2 == 2L)
  }

  test("the estimate uses the minimum-billed bytes when they are larger than the logical bytes") {
    val withMin = LoadCost.estimate(p, 0L, 0L, 1L, 1000L, 0, putBillableBytes = 2000000000L)
    val without = LoadCost.estimate(p, 0L, 0L, 1L, 1000L, 0)
    assert(withMin.putUsd == BigDecimal("0.400000") && without.putUsd < withMin.putUsd)
  }

  test("a put call is charged by size with the minimum, or per vector, whichever is larger") {
    // 20 vectors of 5 KB: by size 131072 B x 0.20 / 1e9; per vector 20 x 0.005 / 1000 = 0.0001
    val big = LoadCost.putCallUsd(p, 20, 100000L)
    assert(big == BigDecimal("0.0001"))
    val bySize = LoadCost.putCallUsd(p, 1, 900000000L)
    assert(bySize == BigDecimal("0.18"))
  }

  test("the guard counts what the cross-run ledger already holds") {
    val g = new CostGuard(BigDecimal("0.01"), p, BigDecimal("0.001"), 0L, BigDecimal("0.008"))
    assert(g.admit(1000).isRight)
    assert(g.admit(60000).isLeft, "0.008 + 0.001 + 0.0012 would pass 0.01")
    g.record(100000) // USD 0.002
    assert(g.cumulativeUsd == BigDecimal("0.011"))
    assert(g.admit(1).isLeft)
  }

  test("the guard admits a call until the cumulative estimate would pass the cap, counting spend") {
    val g = new CostGuard(BigDecimal("0.01"), p, BigDecimal("0.004"), 0L)
    assert(g.admit(1000).isRight)
    g.record(200000) // USD 0.004 billed
    assert(g.cumulativeUsd == BigDecimal("0.008"))
    assert(g.admit(1000).isRight)
    assert(g.admit(200000).isLeft, "0.008 + 0.004 would pass 0.01")
    assert(g.actualTokens == 200000L)
  }
