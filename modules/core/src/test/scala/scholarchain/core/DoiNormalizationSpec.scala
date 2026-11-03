package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.*

/** Code points are built from numbers (CodePointGuardSpec forbids invisible literals). */
class DoiNormalizationSpec extends AnyFunSuite:

  private def cp(i: Int): String = new String(Character.toChars(i))
  private val kelvin = cp(0x212a)
  private val dottedI = cp(0x0130)
  private val dotlessI = cp(0x0131)
  private val nbsp = cp(0x00a0)
  private val ideographic = cp(0x3000)
  private val emSpace = cp(0x2003)

  test("existing DOI forms still normalize to one key") {
    val forms = Seq(
      "10.5555/ABC-1",
      "https://doi.org/10.5555/abc-1",
      "HTTP://DX.DOI.ORG/10.5555/ABC-1",
      "doi:10.5555/Abc-1",
      "  10.5555/abc-1\n"
    )
    assert(forms.map(WorkId.normalizeDoi).toSet == Set(Right("10.5555/abc-1")))
  }

  test("ASCII-only DOIs keep their exact key (no stable work ID changes)") {
    assert(
      WorkId.fromSource(WorkNamespace.Doi, "10.1000/XYZ.Mixed-09") ==
        Right("doi:10.1000/xyz.mixed-09")
    )
  }

  test("KELVIN SIGN does not fold onto ASCII k") {
    val raw = s"10.5555/kelvin-$kelvin"
    assert(WorkId.normalizeDoi(raw) != WorkId.normalizeDoi("10.5555/kelvin-k"))
    assert(WorkId.normalizeDoi(raw) == Right(raw))
  }

  test("dotted capital I and other non-ASCII letters are kept as is") {
    val base = WorkId.normalizeDoi("10.5555/ixi")
    val dotted = s"10.5555/${dottedI}x$dottedI"
    assert(WorkId.normalizeDoi(dotted) != base)
    assert(WorkId.normalizeDoi(dotted) == Right(dotted))
    assert(WorkId.normalizeDoi(s"10.5555/${dotlessI}x$dotlessI") != base)
    assert(WorkId.normalizeDoi(s"10.5555/${kelvin}b") != WorkId.normalizeDoi("10.5555/kb"))
  }

  test("edge NBSP and ideographic space are stripped") {
    val clean = WorkId.normalizeDoi("10.5555/pad")
    assert(clean.isRight)
    assert(WorkId.normalizeDoi(s"10.5555/pad$nbsp") == clean)
    assert(WorkId.normalizeDoi(s"${nbsp}10.5555/pad") == clean)
    assert(WorkId.normalizeDoi(s"${ideographic}10.5555/pad$ideographic") == clean)
    assert(WorkId.normalizeDoi(s"${ideographic}10.5555/PAD$nbsp$emSpace") == clean)
    assert(WorkId.normalizeDoi(s"${ideographic}https://doi.org/10.5555/pad") == clean)
  }

  test("interior NBSP is kept, not stripped") {
    val raw = s"10.5555/a${nbsp}b"
    assert(WorkId.normalizeDoi(raw) == Right(raw))
  }
