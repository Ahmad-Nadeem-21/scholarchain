package scholarchain.tests.adversarial

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.WorkId
import scholarchain.er.normalize.ErNormalize
import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobNames, ReasonCode, SettingKeys}
import scholarchain.hadoop.sources.CrossrefWorks
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Phase 11 batch A, categories 2 and 3: DOI duplicates, conflicting metadata, and look-alike
  * characters. A DOI is case-insensitive in ASCII only. A different character must never be folded
  * onto an ASCII letter and silently merge two works.
  */
class DoiDuplicateAdversarialSpec extends AnyFunSuite:
  LocalMr.init()

  private val kelvin = "K" // KELVIN SIGN: lower-cases to ASCII 'k'
  private val cyrA = "а" // CYRILLIC SMALL LETTER A
  private val dotlessI = "ı" // LATIN SMALL LETTER DOTLESS I

  // ------------------------------------------------------------------ core normalization

  test("every resolver and prefix form of one DOI normalizes to one string") {
    val forms = Vector(
      "10.5555/AbC-1",
      "  10.5555/abc-1\t",
      "doi:10.5555/ABC-1",
      "DOI:10.5555/abc-1",
      "https://doi.org/10.5555/AbC-1",
      "HTTP://DOI.ORG/10.5555/abc-1",
      "https://dx.doi.org/10.5555/ABC-1",
      "http://dx.doi.org/10.5555/abc-1"
    )
    assert(forms.map(WorkId.normalizeDoi).toSet == Set(Right("10.5555/abc-1")))
  }

  test("a DOI containing a look-alike letter is not the ASCII DOI: Cyrillic a stays distinct") {
    val latin = WorkId.normalizeDoi("10.5555/abc")
    val cyr = WorkId.normalizeDoi(s"10.5555/${cyrA}bc")
    assert(latin == Right("10.5555/abc"))
    assert(cyr != latin)
  }

  test("KNOWN DEFECT D-A1: KELVIN SIGN in a DOI must not be folded onto ASCII k") {
    // DOI case-insensitivity covers ASCII letters only. String.toLowerCase maps U+212A to 'k',
    // so two different DOI strings would become one work key (a silent merge).
    val ascii = WorkId.normalizeDoi("10.5555/kelvin-k")
    val kelvinForm = WorkId.normalizeDoi(s"10.5555/kelvin-$kelvin")
    assert(ascii == Right("10.5555/kelvin-k"))
    assert(kelvinForm != ascii, s"normalizeDoi folded KELVIN SIGN onto k: $kelvinForm")
  }

  test("KNOWN DEFECT D-A1: the ER-side DOI normalizer does not merge KELVIN SIGN either") {
    assert(ErNormalize.doi(s"10.5555/kelvin-$kelvin") != ErNormalize.doi("10.5555/kelvin-k"))
  }

  test("dotless i and capital dotted I do not fold to ASCII i") {
    val base = WorkId.normalizeDoi("10.5555/ixi")
    assert(WorkId.normalizeDoi(s"10.5555/${dotlessI}x$dotlessI") != base)
    assert(WorkId.normalizeDoi("10.5555/İxİ") != base)
  }

  test("full-width digits, a full-width solidus, and a full-width prefix are malformed, not DOIs") {
    Vector(
      "１０.5555/fw", // full-width "10"
      "10.５５５５/fw",
      "10.5555／fw", // full-width solidus
      "ｄｏｉ:10.5555/fw" // full-width "doi:"
    ).foreach { raw =>
      assert(WorkId.normalizeDoi(raw).isLeft, s"accepted ${raw.map(c => f"\\u${c.toInt}%04x")}")
    }
  }

  test("an inner space makes a DOI malformed") {
    assert(WorkId.normalizeDoi("10.5555/a b").isLeft)
    assert(WorkId.normalizeDoi("10.5555/a\nb").isLeft)
  }

  test("KNOWN DEFECT D-A2: a DOI with a trailing no-break space is the same DOI") {
    // Scraped sources often carry U+00A0 or U+3000 around a DOI. trim() removes only <= U+0020,
    // so the padded form becomes a different work key from the clean DOI.
    val clean = WorkId.normalizeDoi("10.5555/pad")
    assert(clean == Right("10.5555/pad"))
    assert(WorkId.normalizeDoi("10.5555/pad ") == clean, "trailing U+00A0 kept in the key")
    assert(WorkId.normalizeDoi("　" + "10.5555/pad") == clean, "leading U+3000 kept or refused")
  }

  test("a DOI with a zero-width character inside is not merged with the clean DOI") {
    val clean = WorkId.normalizeDoi("10.5555/zw")
    assert(WorkId.normalizeDoi("10.5555/z​w") != clean)
  }

  // ------------------------------------------------------------------ Crossref through the job

  private val tag = "doi-dup"

  private def line(doi: String, title: String, year: Option[Int] = None): String =
    val issued = year.fold("")(y => s""", "issued": {"date-parts": [[$y]]}""")
    s"""{"DOI": "$doi", "title": ["$title"]$issued}"""

  private lazy val run: (Path, Map[String, Long]) =
    val root = MrFixture.tempDir(tag)
    val lines = Vector(
      // a byte-identical record twice: one work, one duplicate, no reject
      line("10.5555/ident", "Same title"),
      line("10.5555/ident", "Same title"),
      // the same metadata under two DOI spellings: never two works (see the test below)
      line("10.5555/identv", "Variant title"),
      line("DOI:10.5555/IDENTV", "Variant title"),
      // the same DOI under two spellings with a different year: conflict, both rejected
      line("https://doi.org/10.5555/conf", "T1", Some(2020)),
      line("10.5555/CONF", "T1", Some(2021)),
      // look-alike DOIs: separate works, no conflict
      line("10.5555/kelvin-k", "Lower k"),
      line(s"10.5555/kelvin-$kelvin", "Kelvin sign"),
      line("10.5555/abc", "Latin abc"),
      line(s"10.5555/${cyrA}bc", "Cyrillic a"),
      // full-width digits: malformed, rejected visibly
      line("１０.5555/fw", "Full width")
    )
    val cr = MrFixture.write(root.resolve("in/crossref.jsonl"), lines.mkString("", "\n", "\n"))
    val conf = MrFixture.conf(root, tag, MrFixture.settings())
    conf.set(SettingKeys.input(CrossrefWorks.inputKind), cr.toUri.toString)
    val res = HadoopPipeline.run(conf, Vector(JobNames.SourceNormalize))
    (root, res.head.counters)

  private def dir = MrFixture.jobDir(run._1, tag, JobNames.SourceNormalize)

  private def workKeys = MrFixture.lines(dir, "works").map(l => ujson.read(l)("sourceRecordId").str)

  test("a byte-identical record twice is accepted once and counted as one duplicate") {
    assert(workKeys.count(_ == "10.5555/ident") == 1)
    assert(MrFixture.rejects(dir).forall(!_.sourceRecordId.contains("10.5555/ident")))
    assert(run._2("DUPLICATE_RECORDS") >= 1L)
  }

  test(
    "one metadata set under two DOI spellings is never two works: one work, or none and 2 rejects"
  ) {
    // Observation O-A1: the duplicate rule compares whole WorkRecord JSON, whose provenance holds
    // the raw-record hash, so spelling variants of one DOI are a CONFLICT today. Either outcome
    // below is honest; accepting two works under one key is not.
    val accepted = workKeys.count(_ == "10.5555/identv")
    val rej = MrFixture.rejects(dir).filter(_.sourceRecordId.contains("10.5555/identv"))
    assert(accepted <= 1)
    if accepted == 0 then
      assert(rej.map(_.reasonCode) == Vector.fill(2)(ReasonCode.CONFLICTING_DUPLICATE))
    else assert(rej.isEmpty)
  }

  test("conflicting year under two DOI spellings rejects both versions and accepts neither") {
    val keys = MrFixture.lines(dir, "works").map(l => ujson.read(l)("sourceRecordId").str)
    assert(!keys.contains("10.5555/conf"))
    val rej = MrFixture.rejects(dir).filter(_.sourceRecordId.contains("10.5555/conf"))
    assert(rej.map(_.reasonCode) == Vector.fill(2)(ReasonCode.CONFLICTING_DUPLICATE))
    assert(rej.count(_.raw.contains("2020")) == 1 && rej.count(_.raw.contains("2021")) == 1)
  }

  test("KNOWN DEFECT D-A1: look-alike DOIs are separate works with no conflict") {
    val keys = MrFixture.lines(dir, "works").map(l => ujson.read(l)("sourceRecordId").str).toSet
    assert(keys.contains("10.5555/abc") && keys.contains(s"10.5555/${cyrA}bc"))
    assert(keys.contains("10.5555/kelvin-k"), s"works: $keys")
    assert(keys.contains(s"10.5555/kelvin-$kelvin"), s"works: $keys")
    assert(MrFixture.rejects(dir).forall(r => !r.sourceRecordId.exists(_.contains("kelvin"))))
  }

  test("a full-width DOI is rejected as MALFORMED_KEY and never defaulted") {
    val rej = MrFixture.rejects(dir).filter(_.raw.contains("Full width"))
    assert(rej.map(_.reasonCode) == Vector(ReasonCode.MALFORMED_KEY))
  }

  test("the eleven inputs reconcile: accepted + rejected + duplicate = input") {
    val c = run._2
    assert(c("INPUT_RECORDS") == 11L)
    assert(
      c("INPUT_RECORDS") == c("ACCEPTED_RECORDS") + c("REJECTED_RECORDS") + c("DUPLICATE_RECORDS")
    )
  }
