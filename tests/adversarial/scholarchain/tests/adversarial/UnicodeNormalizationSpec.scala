package scholarchain.tests.adversarial

import java.text.Normalizer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType
import scholarchain.hadoop.blocking.{BlockingFamily, BlockingKeys}
import scholarchain.hadoop.common.TextNorm
import scholarchain.hadoop.matching.MatchFeatures
import scholarchain.tests.support.MrFixture

/** Adversarial Unicode for `hadoop-normalize-v1` (TextNorm) and the keys and features built on it.
  *
  * The normalizer fills `normalizedName` / `normalizedTitle`, which drive blocking keys and the
  * `name.normalized.equal` and `initials.compatible` features. Expected properties: canonically
  * equivalent and visually identical strings normalize equally; visibly different names in a script
  * do not collapse; look-alikes from different scripts are not merged; the function is idempotent
  * and deterministic.
  */
class UnicodeNormalizationSpec extends AnyFunSuite:
  private def n(s: String) = TextNorm.normalize(s)

  test("NFC and NFD spellings of a name normalize to the same string and the same block keys") {
    val names = Vector("Zoë Ångström-Vœl", "José Núñez", "Dvořák Šárka", "Nguyễn Thị Ánh")
    names.foreach { s =>
      val nfc = Normalizer.normalize(s, Normalizer.Form.NFC)
      val nfd = Normalizer.normalize(s, Normalizer.Form.NFD)
      assert(nfc != nfd)
      assert(n(nfc) == n(nfd), s"$s")
      val a = MrFixture.dblpWork("nfc", Some(2020), nfc)
      val b = MrFixture.dblpWork("nfd", Some(2020), nfd)
      val fams = Vector(BlockingFamily.MentionNormalizedName, BlockingFamily.MentionSurnameInitial)
      assert(BlockingKeys.of(a, fams).map(x => (x._1, x._2)) ==
        BlockingKeys.of(b, fams).map(x => (x._1, x._2)))
    }
  }

  test("stacked combining marks are all removed; a name of marks only is empty") {
    assert(n("a\u0300\u0301\u0302\u0303b") == "ab")
    assert(n("e\u0301") == n("é"))
    assert(n("\u0301\u0302") == "")
  }

  test("Cyrillic and Greek look-alikes are not merged with Latin names") {
    val latin = "Alda Quorvane"
    val cyrillic = "Аlda Quorvane" // CYRILLIC CAPITAL A
    val greek = "Alda Quοrvane" // GREEK SMALL OMICRON
    assert(n(latin) == "alda quorvane")
    assert(n(cyrillic) != n(latin))
    assert(n(greek) != n(latin))
    assert(!MatchFeatures.initialsCompatible(n(cyrillic), n(latin)))
  }

  test("non-Latin scripts keep their letters (CJK, Greek, Cyrillic, Arabic, Hebrew, Hangul)") {
    assert(n("王 小明") == "王 小明")
    // Human decision, Phase 4 repair-03 (D13): normalized output always uses σ; final sigma is
    // folded as in Unicode case folding, because normalized names are matching keys.
    assert(n("Γιώργος Παπαδόπουλος") == "γιωργοσ παπαδοπουλοσ")
    // Cyrillic letters survive as Cyrillic, marks included: under the human-approved decision
    // (Phase 4, repair-02) a combining mark is kept after a letter of any script other than Latin
    // and Greek, so й stays й (it does NOT fold to и) and ё stays distinct from е. Only case is
    // folded.
    val cyr = n("Дмитрий Иванов")
    assert(cyr == "дмитрий иванов")
    assert(cyr.contains('й'))
    assert(n("й") != n("и"))
    assert(cyr.split(' ').length == 2)
    assert(cyr.filter(_ != ' ').forall(c =>
      Character.UnicodeScript.of(c.toInt) == Character.UnicodeScript.CYRILLIC
    ))
    assert(n("محمد علي").nonEmpty)
    assert(n("דוד כהן") == "דוד כהן")
    assert(n("김민준").nonEmpty)
    val ks = BlockingKeys.surnameInitial(n("王 小明"))
    assert(ks.contains("小明|王"))
  }

  test("visibly different Devanagari names do not collapse to one normalized name") {
    // कमल (Kamal) and कोमल (Komal) differ by the vowel sign O (U+094B), a spacing mark that is
    // the vowel itself, not a diacritic. Removing it makes two different names "equal".
    assert(n("कमल") != n("कोमल"))
    // हिन्दी: virama and vowel signs carry the spelling.
    assert(n("हिन्दी").length == "हिन्दी".length)
  }

  test("zero-width and other default-ignorable characters do not split a name into tokens") {
    val plain = n("Alda Quorvane")
    val hidden = Vector(
      "Al\u200Bda Quorvane", // ZERO WIDTH SPACE
      "Al\u200Cda Quorvane", // ZERO WIDTH NON-JOINER
      "Al\u200Dda Quorvane", // ZERO WIDTH JOINER
      "Al\u2060da Quorvane", // WORD JOINER
      "Al\uFEFFda Quorvane", // ZERO WIDTH NO-BREAK SPACE (BOM)
      "Al\u00ADda Quorvane" // SOFT HYPHEN
    )
    val differing = hidden.filter(h => n(h) != plain).map(h => h -> n(h))
    assert(differing.isEmpty, s"invisible characters changed the normalized name: $differing")
  }

  test("normalization is idempotent, including capital sharp s (U+1E9E)") {
    val samples = Vector(
      "GROẞ",
      "Straße",
      "Zoë Ångström-Vœl",
      "İstanbul ıi",
      "ﬁnance Ⅻ ｆｕｌｌ",
      "Łukasz Ødegård Þór",
      "王 小明",
      "Γιώργος"
    )
    val notIdempotent = samples.filter(s => n(n(s)) != n(s)).map(s => (s, n(s), n(n(s))))
    assert(notIdempotent.isEmpty, s"normalize(normalize(s)) != normalize(s): $notIdempotent")
  }

  test("capital and small sharp s normalize to the same string") {
    assert(n("GROẞ") == n("groß"))
  }

  test("normalization is deterministic across threads and repeated calls") {
    val s = "Zoë Аlda 王 \u200B Øx ẞ\u0301"
    val expected = n(s)
    val results = (1 to 8).map { _ =>
      val t = new Thread(() => (1 to 2000).foreach(_ => assert(n(s) == expected)))
      t.start(); t
    }
    results.foreach(_.join())
    assert((1 to 1000).map(_ => n(s)).toSet == Set(expected))
  }

  test("a homonym suffix is stripped only from the normalized name; the source ID keeps it") {
    val w = MrFixture.work(
      SourceType.Dblp,
      "dblp:adv/Homonym",
      "adv/Homonym",
      "Title",
      Some(2020),
      Vector(
        "Pell Ruskin 0001" -> Some("Pell Ruskin 0001"),
        "Pell Ruskin 0002" -> Some("Pell Ruskin 0002")
      )
    )
    // the fixture keeps the suffix in the normalized form; DBLP's normalizer strips it
    assert(n(TextNorm.stripDblpHomonymSuffix("Pell Ruskin 0001")) == "pell ruskin")
    assert(w.authors.map(_.sourceAuthorId) ==
      Vector(Some("Pell Ruskin 0001"), Some("Pell Ruskin 0002")))
  }
