package scholarchain.tests.adversarial

import java.text.Normalizer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.blocking.BlockingKeys
import scholarchain.hadoop.common.{JobNames, SettingKeys, TextNorm}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Phase 4 repair-03, D13 (human decision): `hadoop-normalize-v2` output always uses `σ`. Final
  * sigma `ς` is folded to `σ`, as in Unicode case folding, because normalized names are matching
  * keys, not display text. Each test names concrete inputs and the exact expected output.
  */
class FinalSigmaFoldSpec extends AnyFunSuite:
  LocalMr.init()

  private def n(s: String) = TextNorm.normalize(s)

  private val FinalSigma = 'ς'

  test("ς, σ, and Σ give σ at the start, in the middle, at the end, and alone") {
    // Start of a word.
    Vector("Σοφία", "σοφία", "ςοφία", "ΣΟΦΙΑ").foreach(s => assert(n(s) == "σοφια", s))
    // Middle of a word.
    Vector("Ἀσία", "ασια", "αςια", "ΑΣΙΑ").foreach(s => assert(n(s) == "ασια", s))
    // End of a word.
    Vector("Νίκος", "νικοσ", "νικος", "ΝΙΚΟΣ").foreach(s => assert(n(s) == "νικοσ", s))
    // A single letter, every case form.
    Vector("Σ", "σ", "ς").foreach(s => assert(n(s) == "σ", s))
    // Runs of sigma.
    Vector("ΣΣΣ", "σσς", "ςςς", "Σσς").foreach(s => assert(n(s) == "σσσ", s))
  }

  test("a word-final sigma before punctuation, digits, marks, and ignorables still gives σ") {
    assert(n("ΝΙΚΟΣ.") == "νικοσ")
    assert(n("Νίκος-Ιωάννης") == "νικοσ ιωαννησ")
    assert(n("ΝΙΚΟΣ-ΙΩΑΝΝΗΣ") == "νικοσ ιωαννησ")
    assert(n("ΟΣ2") == "οσ2")
    assert(n("ος2") == "οσ2")
    assert(n("ΠΑΥΛΟΣ'") == "παυλοσ")
    assert(n("ΠΑΥΛΟΣ’") == "παυλοσ")
    // A combining acute after the final sigma has no letter to fold onto it; it is removed.
    assert(n("ΟΣ\u0301") == "οσ")
    // A zero-width joiner between Σ and the next letter is removed; the word stays whole.
    assert(n("ΟΣ\u200DΑ") == "οσα")
    assert(n("ΟΣ\u200D") == "οσ")
  }

  test("Greek initials give the same key with and without spaces, in every case form") {
    val variants = Vector(
      "Γ.Σ. Παπαδόπουλος",
      "Γ. Σ. Παπαδόπουλος",
      "Γ.Σ.Παπαδόπουλος",
      "γ.σ. παπαδοπουλος",
      "γ.ς. παπαδοπουλοσ",
      "Γ Σ ΠΑΠΑΔΟΠΟΥΛΟΣ"
    )
    variants.foreach(s => assert(n(s) == "γ σ παπαδοπουλοσ", s))
  }

  test("mathematical and compatibility sigmas fold through NFKD to σ") {
    // U+1D6BA MATHEMATICAL BOLD CAPITAL SIGMA, U+1D6D4 BOLD SMALL SIGMA, U+1D6D3 BOLD SMALL FINAL
    // SIGMA, U+1D7A2 SANS-SERIF BOLD ITALIC CAPITAL SIGMA, U+1D7BB SANS-SERIF BOLD ITALIC SMALL
    // FINAL SIGMA (all NFKD to Σ, σ, or ς).
    val cps = Vector(0x1d6ba, 0x1d6d4, 0x1d6d3, 0x1d7a2, 0x1d7bb)
    cps.foreach(cp => assert(Character.getName(cp).contains("SIGMA"), f"U+$cp%04X"))
    val math = cps.map(cp => new String(Character.toChars(cp)))
    math.foreach(s => assert(n(s) == "σ", f"U+${s.codePointAt(0)}%04X"))
    assert(n("ΟΔΟ" + math(4)) == "οδοσ")
    assert(n("ΟΔΟ" + math(2)) == "οδοσ")
  }

  test("normalized output never contains ς, over every Greek and math code point in context") {
    val cps = ((0x0370 to 0x03ff) ++ (0x1f00 to 0x1fff) ++ (0x1d6a8 to 0x1d7cb))
      .filter(cp => Character.isDefined(cp))
    val bad =
      for
        cp <- cps
        c = new String(Character.toChars(cp))
        s <- Vector(c, "Α" + c, c + "Α", "ΟΣ" + c, c + "ΟΣ", "ος" + c + " ", "Ж" + c + "ς")
        out = n(s)
        if out.indexOf(FinalSigma) >= 0 || n(out) != out
      yield f"U+$cp%04X in '$s' -> '$out'"
    assert(bad.isEmpty, s"${bad.size} problems: ${bad.take(10).mkString("; ")}")
  }

  test("idempotent: normalize(normalize(x)) == normalize(x) for sigma-heavy names") {
    val samples = Vector(
      "ΣΙΣΥΦΟΣ",
      "Σίσυφος",
      "ςίσυφος",
      "Ὀδυσσεύς",
      "ΟΔΥΣΣΕΥΣ",
      "Γ.Σ.",
      "Σ. Ἀλέξης-Σ.",
      "ΣΣ ςς σσ",
      Normalizer.normalize("Ἀλέξης Σταθόπουλος", Normalizer.Form.NFD)
    )
    samples.foreach { s =>
      val once = n(s)
      assert(n(once) == once, s)
      assert(once.indexOf(FinalSigma) < 0, s)
    }
    assert(n("Ὀδυσσεύς") == "οδυσσευσ")
    assert(n("ΟΔΥΣΣΕΥΣ") == "οδυσσευσ")
    assert(n("Σ. Ἀλέξης-Σ.") == "σ αλεξησ σ")
  }

  test("mixed-script names: sigma folds next to Latin and Cyrillic, and never merges scripts") {
    assert(n("Ivanoς") == "ivanoσ")
    assert(n("IVANOΣ") == "ivanoσ")
    assert(n("Σmith") == "σmith")
    assert(n("Müllerς Νίκος") == "mullerσ νικοσ")
    assert(n("ИвановΣ") == "ивановσ")
    assert(n("Йёлкинς") == "йёлкинσ")
    // σ is not Latin s and not Cyrillic с; the three stay distinct.
    assert(n("Σ") != n("S"))
    assert(n("ς") != n("s"))
    assert(n("ς") != n("С"))
    assert(n("Papadopoulos") != n("Papadopoulοσ"))
  }

  test("blocking keys of the upper-case and mixed-case Greek spellings are identical") {
    val upper = n("ΓΕΩΡΓΙΟΣ ΠΑΠΑΔΟΠΟΥΛΟΣ")
    val mixed = n("Γεώργιος Παπαδόπουλος")
    assert(upper == "γεωργιοσ παπαδοπουλοσ")
    assert(upper == mixed)
    assert(BlockingKeys.surnameInitial(upper) == Some("παπαδοπουλοσ|γ"))
    assert(BlockingKeys.surnameInitial(upper) == BlockingKeys.surnameInitial(mixed))
  }

  test("through dblp-extract: upper- and mixed-case Greek names and titles give σ keys") {
    val root = MrFixture.tempDir("sigma-job")
    val xml = MrFixture.write(
      root.resolve("in/greek.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
        "<article key=\"j/g/Up\"><author>ΓΙΩΡΓΟΣ ΠΑΠΑΔΟΠΟΥΛΟΣ</author>" +
        "<title>ΣΥΣΤΗΜΑΤΑ ΓΡΑΦΩΝ.</title><year>2020</year></article>\n" +
        "<article key=\"j/g/Mixed\"><author>Γιώργος Παπαδόπουλος</author>" +
        "<title>Συστήματα γράφων.</title><year>2020</year></article>\n</dblp>\n"
    )
    val conf = MrFixture.conf(root, "sigma-job", MrFixture.settings())
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    val r = DblpExtractJob.run(conf)
    assert(required(r) == req(2, 2, 0))
    val works = MrFixture.lines(MrFixture.jobDir(root, "sigma-job", JobNames.DblpExtract), "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))
      .sortBy(_.sourceRecordId)
    assert(works.map(_.sourceRecordId) == Vector("j/g/Mixed", "j/g/Up"))
    assert(works.map(_.normalizedTitle) == Vector("συστηματα γραφων", "συστηματα γραφων"))
    assert(works.flatMap(_.authors.map(_.normalizedName)) ==
      Vector("γιωργοσ παπαδοπουλοσ", "γιωργοσ παπαδοπουλοσ"))
  }
