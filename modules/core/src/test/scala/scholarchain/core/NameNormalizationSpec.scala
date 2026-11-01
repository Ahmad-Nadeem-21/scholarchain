package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.IdSyntax
import scholarchain.core.model.SourceType
import scholarchain.core.text.{NameNormalization, NameNormalizationGolden}

/** Phase 9 step 9-0 (D-02 Q1): the shared name-normalization contract. The expected values in
  * NameNormalizationGolden were computed by the Hadoop module's `TextNorm`, so these tests pin core
  * to the algorithm that produced the stored `normalizedName`.
  */
class NameNormalizationSpec extends AnyFunSuite:
  import NameNormalization.*

  // Built from code points: the formatter would turn a unicode escape into an invisible literal.
  private val arabicIndic = "Pell Ruskin 000" + 0x0661.toChar
  private val nbsp = "Pell Ruskin" + 0x00a0.toChar + "0001"
  private val nbsp2 = "a" + 0x00a0.toChar + "b"

  /** Every source that is not DBLP. */
  private val nonDblp = SourceType.values.filterNot(_ == SourceType.Dblp).toVector

  private def hex(s: String): String = s.map(c => f"U+${c.toInt}%04X").mkString(" ")

  test("versions are tokens and name the algorithm reproduced") {
    assert(IdSyntax.isVersionToken(normalizationVersion))
    assert(normalizationVersion == "name-normalize-v1")
    assert(storedPolicyVersion == "hadoop-normalize-v2")
  }

  test("the golden corpus is large enough to cover every edge-case group") {
    val rows = NameNormalizationGolden.cases
    assert(rows.size >= 60)
    assert(rows.map(_.raw).distinct.size == rows.size, "duplicate golden input")
    assert(rows.exists(_.raw.isEmpty) && rows.exists(r => r.raw.nonEmpty && r.raw.trim.isEmpty))
    assert(rows.exists(_.raw.exists(isDefaultIgnorable(_))))
    assert(rows.exists(r => r.dblp != r.other), "no homonym-suffix row")
  }

  test("every golden row: DBLP uses the homonym-stripped form") {
    NameNormalizationGolden.cases.foreach { r =>
      assert(
        normalizedName(SourceType.Dblp, r.raw) == r.dblp,
        s"dblp ${hex(r.raw)} gave ${hex(normalizedName(SourceType.Dblp, r.raw))}"
      )
    }
  }

  test("every golden row: every other source normalizes the raw name as is") {
    for r <- NameNormalizationGolden.cases; s <- nonDblp do
      assert(
        normalizedName(s, r.raw) == r.other,
        s"${s.wire} ${hex(r.raw)} gave ${hex(normalizedName(s, r.raw))}"
      )
  }

  test("lookupKey is the non-DBLP form and keeps a typed four-digit number") {
    NameNormalizationGolden.cases.foreach(r => assert(lookupKey(r.raw) == r.other, hex(r.raw)))
    assert(lookupKey("Pell Ruskin 0001") == "pell ruskin 0001")
    assert(lookupKey("PELL  RUSKIN") == normalizedName(SourceType.Dblp, "Pell Ruskin 0007"))
  }

  test("normalization is idempotent on every golden output") {
    NameNormalizationGolden.cases.foreach { r =>
      assert(normalizeText(r.other) == r.other, hex(r.other))
      assert(normalizeText(r.dblp) == r.dblp, hex(r.dblp))
    }
  }

  test("homonym suffix: exactly whitespace plus four ASCII digits at the very end") {
    assert(stripDblpHomonymSuffix("Pell Ruskin 0001") == "Pell Ruskin")
    assert(stripDblpHomonymSuffix("Pell Ruskin 00012") == "Pell Ruskin 00012")
    assert(stripDblpHomonymSuffix("Pell Ruskin 001") == "Pell Ruskin 001")
    assert(stripDblpHomonymSuffix("Pell 0001 Ruskin") == "Pell 0001 Ruskin")
    assert(stripDblpHomonymSuffix("Pell Ruskin 0001 ") == "Pell Ruskin 0001 ")
    assert(stripDblpHomonymSuffix(arabicIndic) == arabicIndic)
    assert(stripDblpHomonymSuffix(nbsp) == nbsp)
  }

  test("collapseWhitespace trims and collapses runs of ASCII whitespace") {
    assert(collapseWhitespace("  a \t b\n\nc  ") == "a b c")
    assert(collapseWhitespace("") == "")
    assert(collapseWhitespace(nbsp2) == nbsp2)
  }

  test("default-ignorable classification: format characters and the listed code points") {
    val ignorable = Seq(
      0x200b,
      0x200c,
      0x200d,
      0x200e,
      0x200f,
      0x2060,
      0xfeff,
      0x00ad,
      0x202e,
      0x034f,
      0x115f,
      0x1160,
      0x17b4,
      0x180b,
      0x3164,
      0xfe00,
      0xfe0f,
      0xffa0,
      0xe0100,
      0xe01ef
    )
    ignorable.foreach(cp => assert(isDefaultIgnorable(cp), f"U+$cp%04X"))
    Seq('a'.toInt, ' '.toInt, 0x00e9, 0x0301, 0x4e2d).foreach(cp =>
      assert(!isDefaultIgnorable(cp), f"U+$cp%04X")
    )
  }

  test("null input is not accepted silently") {
    assertThrows[NullPointerException](normalizeText(null))
  }
