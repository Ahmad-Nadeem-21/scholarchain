package scholarchain.tests.adversarial

import java.text.Normalizer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.common.TextNorm

/** Adversarial Unicode for `hadoop-normalize-v2` (repair-02): Latin and Greek diacritics are folded
  * (human decision), every other script keeps its marks. Each test names concrete strings and their
  * exact expected normal form.
  */
class TextNormV2AdversarialSpec extends AnyFunSuite:
  private def n(s: String) = TextNorm.normalize(s)

  test("the version string is hadoop-normalize-v2") {
    assert(TextNorm.Version == "hadoop-normalize-v2")
  }

  test("Greek polytonic breathings, accents, and diaeresis fold to the bare letter") {
    // Human decision, Phase 4 repair-03 (D13): normalized output always uses σ (final sigma is
    // folded as in Unicode case folding; normalized names are matching keys, not display text).
    assert(n("Ἀριστοτέλης") == "αριστοτελησ")
    assert(n("Ῥόδος") == "ροδοσ")
    assert(n("ὁ Ὅμηρος") == "ο ομηροσ")
    assert(n("Ϊ ΐ ΰ ῗ") == "ι ι υ ι")
    assert(n("Ἀριστοτέλης") == n("ΑΡΙΣΤΟΤΕΛΗΣ"))
  }

  test("iota subscript and adscript (ypogegrammeni, prosgegrammeni) fold to the bare vowel") {
    assert(n("ᾳ ῃ ῳ") == "α η ω")
    assert(n("ᾼ ῌ ῼ") == "α η ω")
    assert(n("ᾠδή") == "ωδη")
    assert(n("ᾠδή") == n(Normalizer.normalize("ᾠδή", Normalizer.Form.NFD)))
  }

  test("final sigma: an upper-case surname normalizes like its mixed-case spelling") {
    // Human decision, Phase 4 repair-03 (D13): normalized output always uses σ.
    assert(n("ΠΑΠΑΔΟΠΟΥΛΟΣ") == "παπαδοπουλοσ")
    assert(n("Παπαδόπουλος") == "παπαδοπουλοσ")
    assert(n("ΝΙΚΟΣ ΣΤΑΘΗΣ") == n("Νίκος Σταθης"))
  }

  test("final sigma: Greek initials normalize the same with or without a space after the dot") {
    // Latin initials collapse spacing variants: "G.S. Papadopoulos" == "G. S. Papadopoulos".
    assert(n("G.S. Papadopoulos") == n("G. S. Papadopoulos"))
    // The same must hold in Greek. Σ is an initial here, never a word-final sigma.
    assert(n("Γ.Σ. Παπαδόπουλος") == n("Γ. Σ. Παπαδόπουλος"))
    // Human decision, Phase 4 repair-03 (D13): normalized output always uses σ.
    assert(n("Γ.Σ. Παπαδόπουλος") == "γ σ παπαδοπουλοσ")
  }

  test("Cyrillic й and ё keep their marks and stay distinct from и and е, in NFC and NFD") {
    assert(n("Йёлкин") == "йёлкин")
    assert(n("Йёлкин") == n(Normalizer.normalize("Йёлкин", Normalizer.Form.NFD)))
    assert(n("й") != n("и"))
    assert(n("ё") != n("е"))
    assert(n("Ї") == "ї" && n("ї") != n("і"))
  }

  test("mixed Latin + Greek and Latin + Cyrillic names fold per script, letter by letter") {
    // Human decision, Phase 4 repair-03 (D13): normalized output always uses σ.
    assert(n("Jürgen Ἀλέξης") == "jurgen αλεξησ")
    assert(n("Müller Йёлкин") == "muller йёлкин")
    // Marks belong to the letter just before them: Latin é folds even right after Cyrillic.
    assert(n("Иé") == "иe")
    // Cyrillic й keeps its breve even right after a Latin letter.
    assert(n("Aй") == "aй")
    // Greek ώ folds right after a Cyrillic letter.
    assert(n("Жώ") == "жω")
  }

  test("combining marks with no base are dropped at the start, after spaces, and after digits") {
    assert(n("\u0301Ivan") == "ivan")
    assert(n("\u0306\u0308") == "")
    assert(n(" \u0308й") == "й")
    assert(n("2\u0301 3") == "2 3")
    assert(n("\u0306й") == "й")
    assert(n("\u200B\u0301ё") == "ё")
  }

  test("other scripts keep marks: Devanagari, Hebrew, Arabic, and Japanese voiced kana") {
    assert(n("कोमल") != n("कमल"))
    assert(n("שָׁלוֹם") != n("שלום"))
    assert(n("مُحَمَّد") != n("محمد"))
    assert(n("ガ") == "ガ" && n("ｶﾞ") == "ガ")
  }

  // ------------------------------------------------------------------ properties

  private val sampleCodePoints: Vector[Int] =
    ((0x20 to 0x2fff) ++ (0x3000 to 0x33ff by 3) ++ (0xa000 to 0xd7ff by 7) ++
      (0xf900 to 0xfffd) ++ (0x10000 to 0x1ffff by 11) ++ (0x1d400 to 0x1d7ff) ++
      (0xe0000 to 0xe01ef))
      .filter(cp => Character.isDefined(cp) && Character.getType(cp) != Character.SURROGATE)
      .toVector

  test("idempotent and well-formed over a broad code-point sample in letter and mark contexts") {
    val bad = Vector.newBuilder[String]
    sampleCodePoints.foreach { cp =>
      val c = new String(Character.toChars(cp))
      Vector(
        c,
        "A" + c + "\u0301",
        "Ж" + c + "\u0306",
        "Σ" + c,
        c + "Σ " + c,
        "ά" + c + "é"
      ).foreach {
        s =>
          val once = n(s)
          val twice = n(once)
          if once != twice then bad += f"U+$cp%04X in '$s': '$once' then '$twice'"
          if once != Normalizer.normalize(once, Normalizer.Form.NFC) then
            bad += f"U+$cp%04X: output not NFC"
          if once != once.trim || once.contains("  ") then bad += f"U+$cp%04X: spacing"
          if once.codePoints().anyMatch(TextNorm.isDefaultIgnorable) then
            bad += f"U+$cp%04X: default-ignorable kept"
      }
    }
    val found = bad.result()
    assert(found.isEmpty, s"${found.size} problems, first: ${found.take(15).mkString("; ")}")
  }

  test("deterministic and idempotent over 20000 seeded random mixed-script strings") {
    val pool =
      "aAéÉßẞıİøŁœ ΣσςάΆᾳῼ ЙйЁёИи जकोम ガｶﾞ 王 \u0301\u0306\u0308\u0345\u200B\u200D\u00AD-.'’,0١"
    val cps = pool.codePoints().toArray
    val rnd = new scala.util.Random(42L)
    val bad = (1 to 20000).flatMap { _ =>
      val s = (1 to (1 + rnd.nextInt(14))).map(_ =>
        new String(Character.toChars(cps(rnd.nextInt(cps.length))))
      ).mkString
      val once = n(s)
      if once != n(s) || n(once) != once then Some(s"'$s' -> '$once' -> '${n(once)}'") else None
    }
    assert(bad.isEmpty, s"${bad.size} strings: ${bad.take(10).mkString("; ")}")
  }
