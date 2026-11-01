package scholarchain.rag.verify

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.CollaborationMetric as CM

/** Decision D-06 (Q-F1): the display shows the stored value at a fixed precision per metric, and a
  * declared number must equal it at that precision. R-F canonical spelling for counts stays.
  */
class ValueCompareSpec extends AnyFunSuite:

  private def bd(s: String) = BigDecimal(s)
  private val A = CM.AverageCoauthorsPerPaper
  private val W = CM.WeightedDegree
  private val B = CM.Bridge

  test("a count with leading zeros is not accepted, the canonical numeral is") {
    Vector("02", "002", "000000000000000002").foreach(s =>
      assert(!ValueCompare.integerMatches(s, bd("2")), s)
    )
    assert(ValueCompare.integerMatches("2", bd("2")))
    assert(ValueCompare.integerMatches("0", bd("0")))
    assert(!ValueCompare.integerMatches("-0", bd("0")))
    assert(!ValueCompare.integerMatches("00", bd("0")))
  }

  test("the precision table: A 2 places, W 3 places, bridge 4 places, every other metric whole") {
    assert(ValueCompare.DecimalPlaces == Map(A -> 2, W -> 3, B -> 4))
    assert(ValueCompare.format(A, bd("2.3333333333333335")).contains("2.33"))
    assert(ValueCompare.format(W, bd("2.3333333333333335")).contains("2.333"))
    assert(ValueCompare.format(B, bd("0.25")).contains("0.2500"))
    assert(ValueCompare.format(CM.PublicationCount, bd("12")).contains("12"))
    assert(ValueCompare.format(CM.KCore, bd("3")).contains("3"))
    // a count that is not a whole number cannot be shown
    assert(ValueCompare.format(CM.PublicationCount, bd("12.5")).isEmpty)
  }

  test("half-up rounding at the fixed places") {
    assert(ValueCompare.format(A, bd("2.005")).contains("2.01"))
    assert(ValueCompare.format(A, bd("2.004")).contains("2.00"))
    assert(ValueCompare.format(A, bd("0.96")).contains("0.96"))
    assert(ValueCompare.format(A, bd("-2.335")).contains("-2.34"))
    assert(ValueCompare.format(A, bd("9.0")).contains("9.00"))
  }

  test("a long stored double is verifiable at the fixed precision, and only at it") {
    val stored = bd("2.3333333333333335")
    assert(ValueCompare.decimalMatches("2.33", stored, 2))
    assert(ValueCompare.decimalMatches("2.330", stored, 3) == false)
    assert(ValueCompare.decimalMatches("2.333", stored, 3))
    assert(!ValueCompare.decimalMatches("2.3", stored, 2))
    assert(!ValueCompare.decimalMatches("2.34", stored, 2))
    // D-07 Q1: the exact stored value is accepted too (see the next test)
    assert(ValueCompare.decimalMatches("2.3333333333333335", stored, 2))
  }

  test("D-07 Q1: the exact stored value verifies, and the display stays code-formatted") {
    val stored = ValueCompare.stored("2.3333333333333335").get
    assert(ValueCompare.shownIfMatches(A, "2.3333333333333335", stored).contains("2.33"))
    assert(ValueCompare.shownIfMatches(W, "2.3333333333333335", stored).contains("2.333"))
    // a precision-rounded value still verifies
    assert(ValueCompare.shownIfMatches(A, "2.33", stored).contains("2.33"))
    // near-misses that equal neither form are mismatches
    Vector(
      "2.333333333333333",
      "2.33333333333333350",
      "2.3333333333333336",
      "2.333",
      "02.3333333333333335",
      "-2.3333333333333335"
    ).foreach(s => assert(ValueCompare.shownIfMatches(A, s, stored).isEmpty, s))
    // a short exact double
    val half = ValueCompare.stored("0.1").get
    assert(ValueCompare.shownIfMatches(A, "0.1", half).contains("0.10"))
    assert(ValueCompare.shownIfMatches(A, "0.10", half).contains("0.10"))
    assert(ValueCompare.shownIfMatches(A, "0.100", half).isEmpty)
    // a nonzero value never verifies as zero in the exact form either
    assert(ValueCompare.shownIfMatches(A, "0.0", bd("0.04")).isEmpty)
    assert(ValueCompare.shownIfMatches(A, "0.0004", bd("0.0004")).contains("0.0004"))
    assert(ValueCompare.shownIfMatches(A, "0.0", bd("0.0004")).isEmpty)
    // an exponent-spelled stored value
    val tiny = ValueCompare.stored("1.0E-5").get
    assert(ValueCompare.exactPlaces(tiny) == 5)
    assert(ValueCompare.shownIfMatches(A, "0.00001", tiny).contains("0.00001"))
    assert(ValueCompare.shownIfMatches(A, "-0", bd("0")).isEmpty)
  }

  test("the declared spelling may drop trailing zeros but never add places") {
    val stored = bd("2.5")
    assert(ValueCompare.decimalMatches("2.5", stored, 2))
    assert(ValueCompare.decimalMatches("2.50", stored, 2))
    assert(!ValueCompare.decimalMatches("2.500", stored, 2))
    assert(!ValueCompare.decimalMatches("02.5", stored, 2))
    assert(ValueCompare.decimalMatches("9", bd("9.0"), 2))
    assert(ValueCompare.decimalMatches("9.0", bd("9.0"), 2))
    assert(!ValueCompare.decimalMatches("-0.0", bd("0"), 2))
  }

  test("a nonzero stored value never shows as zero and never verifies as zero") {
    // 0.04 is exactly representable at 2 places: shown 0.04, declared 0.0 is a mismatch
    assert(ValueCompare.format(A, bd("0.04")).contains("0.04"))
    assert(!ValueCompare.decimalMatches("0.0", bd("0.04"), 2))
    assert(!ValueCompare.decimalMatches("0", bd("0.04"), 2))
    // 0.0004 would round to 0.00 at 2 places: three significant digits are shown instead
    assert(ValueCompare.format(A, bd("0.0004")).contains("0.0004"))
    assert(ValueCompare.format(A, bd("0.0004567")).contains("0.000457"))
    assert(ValueCompare.format(A, bd("-0.0004")).contains("-0.0004"))
    assert(ValueCompare.format(B, bd("0.00001234")).contains("0.0000123"))
    assert(!ValueCompare.decimalMatches("0.00", bd("0.0004"), 2))
    assert(!ValueCompare.decimalMatches("0.0", bd("0.0004"), 2))
    assert(ValueCompare.decimalMatches("0.0004", bd("0.0004"), 2))
    // more places than the shown text has are not accepted
    assert(!ValueCompare.decimalMatches("0.000400", bd("0.0004"), 2))
    // an exact zero is shown as zero
    assert(ValueCompare.format(A, bd("0")).contains("0.00"))
    assert(ValueCompare.decimalMatches("0", bd("0"), 2))
    // a denormal-sized number has no shown form and verifies as nothing
    assert(ValueCompare.format(A, bd("4.9E-324")).isEmpty)
    assert(!ValueCompare.decimalMatches("0.0", bd("4.9E-324"), 2))
  }

  test("0.96 is not 1.0 at the fixed precision") {
    assert(!ValueCompare.decimalMatches("1.0", bd("0.96"), 2))
    assert(!ValueCompare.decimalMatches("1", bd("0.96"), 2))
    assert(ValueCompare.decimalMatches("0.96", bd("0.96"), 2))
    // a bridge score keeps its own 4 places
    assert(!ValueCompare.decimalMatches("0.96", bd("0.9649"), 4))
    assert(ValueCompare.decimalMatches("0.9649", bd("0.9649"), 4))
  }

  test("shownIfMatches returns the code-formatted STORED text, never the declared spelling") {
    assert(ValueCompare.shownIfMatches(A, "2.5", bd("2.5")).contains("2.50"))
    assert(ValueCompare.shownIfMatches(A, "2.33", bd("2.3333333333333335")).contains("2.33"))
    assert(ValueCompare.shownIfMatches(CM.PublicationCount, "12", bd("12")).contains("12"))
    assert(ValueCompare.shownIfMatches(CM.PublicationCount, "13", bd("12")).isEmpty)
    assert(ValueCompare.shownIfMatches(CM.PublicationCount, "12.0", bd("12")).isEmpty)
    assert(ValueCompare.shownIfMatches(A, "abc", bd("12")).isEmpty)
  }

  test("a non-canonical text is not even numeric, so it cannot match as a token either") {
    assert(ValueCompare.parse("02").isEmpty)
    assert(ValueCompare.parse("2").contains(bd("2")))
    assert(ValueCompare.parse("0.5").contains(bd("0.5")))
  }
end ValueCompareSpec
