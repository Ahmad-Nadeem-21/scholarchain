package scholarchain.rag.verify

import java.math.{MathContext, RoundingMode}

import scala.util.Try

import scholarchain.core.model.CollaborationMetric as CM

/** How a stored value is shown and how a declared value is compared with it (decision D-06, Q-F1).
  *
  * The displayed answer shows the STORED value, formatted by this code at a fixed precision per
  * metric. The model's declared number is only an agreement check; its spelling never reaches the
  * display.
  *
  * Precision table (a code constant; stored values are never rounded in any store):
  *   - integers, shown exactly as the whole number stored: P, C, T, M, component ID or size,
  *     community ID or size, coreness (and a TEMPORAL difference of an integer metric);
  *   - decimals, shown rounded half-up to a fixed number of places ([[DecimalPlaces]]): A 2 places,
  *     W 3 places, bridge score 4 places. A TEMPORAL difference of A or W, and the value of a
  *     RANKING row, use the places of their metric. The places are fixed, so a whole stored value
  *     is shown with its trailing zeros (9.0 as `9.00` for A).
  *
  * Small-magnitude rule. A nonzero stored value never displays as zero and never verifies as zero:
  * when rounding to the fixed places gives 0 for a nonzero stored value, the value is shown rounded
  * to at most [[SignificantDigits]] (3) significant digits instead (a stored 0.0004 for A is shown
  * as `0.0004`, a stored 0.0004567 as `0.000457`). A value whose significant-digit form needs more
  * than [[MaxShownChars]] characters (a denormal-sized number) is neither shown nor verifiable.
  *
  * Verification rule (decimals). A declared text matches when it is a canonical numeral (no leading
  * zeros, no negative zero, at most as many places as the shown text) that is numerically EQUAL to
  * the shown value. The model need not copy the code-formatted string character for character:
  * `2.5` matches a shown `2.50`. But the number must be the stored value at the fixed precision, so
  * a stored 0.04 declared `0.0` is a VALUE_MISMATCH, a stored 0.96 declared `1.0` is a
  * VALUE_MISMATCH for A (shown `0.96`), and a stored 2.3333333333333335 is matched by `2.33` for A.
  *
  * Exact stored value (decision D-07, Q1). A declared decimal ALSO matches when it equals the EXACT
  * stored value. The stored value is the attribute text written by the graph evidence (the
  * `Double.toString` form, for example `2.3333333333333335`), parsed as a decimal, so the
  * comparison is on the decimal digits of that text and not on a rounded double. The declared text
  * must be a canonical numeral (same grammar as above, no negative zero) that is numerically EQUAL
  * to the stored decimal and states no more places than the stored value has without trailing zeros
  * ([[exactPlaces]]). So `2.3333333333333335` matches; `2.333333333333333` (different value) and
  * `2.33333333333333350` (padded beyond the stored places) are VALUE_MISMATCH. The display is
  * unchanged: it is still the code-formatted text at the fixed precision (A shows `2.33`). For a
  * TEMPORAL difference the exact value is the code-computed decimal difference `to - from` of the
  * two stored attribute texts (exact [[BigDecimal]] subtraction, not a double subtraction), and its
  * exact text is that difference without trailing zeros. A nonzero value never verifies as zero in
  * either form.
  *
  * Integers. A count is compared EXACTLY: the declared text must be a whole number, with no decimal
  * point, equal to the stored whole number. `12.0` is not accepted for an integer metric.
  */
object ValueCompare:
  /** Fixed decimal places per decimal metric (decision D-06). */
  val DecimalPlaces: Map[CM, Int] = Map(
    CM.AverageCoauthorsPerPaper -> 2,
    CM.WeightedDegree -> 3,
    CM.Bridge -> 4
  )

  /** Significant digits of the small-magnitude form. */
  val SignificantDigits: Int = 3

  /** The longest text a shown number may have. */
  val MaxShownChars: Int = 40

  private val NumberText = "^-?(0|[1-9][0-9]{0,17})(\\.[0-9]{1,18})?$".r

  def isDecimalMetric(m: CM): Boolean = DecimalPlaces.contains(m)

  /** The number in `text` if it is plain decimal notation (no sign other than a leading minus, no
    * exponent, no grouping), otherwise None.
    */
  def parse(text: String): Option[BigDecimal] =
    if text != null && NumberText.matches(text) then Try(BigDecimal(text)).toOption else None

  /** Decimal places stated by a number text (`3.70` states 2). */
  def places(text: String): Int =
    val i = text.indexOf('.')
    if i < 0 then 0 else text.length - i - 1

  /** The stored value from the attribute text of a stored double or long. */
  def stored(text: String): Option[BigDecimal] =
    if text == null then None
    else Try(BigDecimal(text.trim)).toOption.filter(d => d.toDouble.isFinite)

  def sameNumber(a: BigDecimal, b: BigDecimal): Boolean = a.compare(b) == 0

  def isWhole(d: BigDecimal): Boolean = d.isWhole

  // ------------------------------------------------------------------ display

  /** The shown text of a stored whole number, or None when the stored value is not whole. */
  def formatInteger(value: BigDecimal): Option[String] =
    Option.when(value.isWhole)(value.toBigInt.toString).filter(_.length <= MaxShownChars)

  /** The shown text of a stored decimal at `fixedPlaces` places, with the small-magnitude rule. */
  def formatDecimal(value: BigDecimal, fixedPlaces: Int): Option[String] =
    val fixed = value.bigDecimal.setScale(fixedPlaces, RoundingMode.HALF_UP)
    val text =
      if fixed.signum == 0 && value.signum != 0 then
        // without trailing zeros, so the text does not depend on how the stored double was spelled
        value.bigDecimal.round(new MathContext(SignificantDigits, RoundingMode.HALF_UP))
          .stripTrailingZeros.toPlainString
      else fixed.toPlainString
    Option.when(text.length <= MaxShownChars)(text)

  /** The shown text of a stored value of metric `m`: whole number for an integer metric, fixed
    * places for a decimal metric. None when the value cannot be shown.
    */
  def format(m: CM, value: BigDecimal): Option[String] =
    DecimalPlaces.get(m) match
      case Some(p) => formatDecimal(value, p)
      case None => formatInteger(value)

  // ------------------------------------------------------------------ comparison

  /** Exact comparison for a count. */
  def integerMatches(declared: String, evidence: BigDecimal): Boolean =
    parse(declared).exists(d =>
      !declared.contains('.') && evidence.isWhole && sameNumber(d, evidence) &&
        !negativeZero(declared, d)
    )

  /** The shown text of a stored decimal when the declared text equals it at the fixed precision,
    * else None. See the object comment for the rule.
    */
  def decimalShown(declared: String, evidence: BigDecimal, fixedPlaces: Int): Option[String] =
    formatDecimal(evidence, fixedPlaces).filter { shown =>
      parse(declared).exists { d =>
        !negativeZero(declared, d) && (
          (places(declared) <= places(shown) && sameNumber(d, BigDecimal(shown))) ||
            (places(declared) <= exactPlaces(evidence) && sameNumber(d, evidence))
        )
      }
    }

  /** Decimal places of the exact stored value written without trailing zeros (the `Double.toString`
    * digits of 2.3333333333333335 are 16 places; 9.0 is 0 places; 1.0E-5 is 5 places).
    */
  def exactPlaces(evidence: BigDecimal): Int =
    math.max(0, evidence.bigDecimal.stripTrailingZeros.scale)

  /** True when the declared text equals the stored decimal at `fixedPlaces` places. */
  def decimalMatches(declared: String, evidence: BigDecimal, fixedPlaces: Int): Boolean =
    decimalShown(declared, evidence, fixedPlaces).isDefined

  /** The shown text of a stored value of metric `m` when the declared text agrees with it. */
  def shownIfMatches(m: CM, declared: String, evidence: BigDecimal): Option[String] =
    DecimalPlaces.get(m) match
      case Some(p) => decimalShown(declared, evidence, p)
      case None => Option.when(integerMatches(declared, evidence))(formatInteger(evidence)).flatten

  private def negativeZero(declared: String, d: BigDecimal): Boolean =
    declared.startsWith("-") && d.signum == 0
end ValueCompare
