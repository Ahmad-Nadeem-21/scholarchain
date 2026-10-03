package scholarchain.hadoop.common

import org.scalatest.funsuite.AnyFunSuite

class TextNormSpec extends AnyFunSuite:
  test("diacritics are removed and ligatures folded") {
    assert(TextNorm.normalize("Zoë Ångström-Vœl") == "zoe angstrom voel")
    assert(TextNorm.normalize("Müller") == "muller")
    assert(TextNorm.normalize("Łukasz Ødegård") == "lukasz odegard")
    assert(TextNorm.normalize("Straße") == "strasse")
  }

  test("punctuation and whitespace runs collapse to single spaces") {
    assert(TextNorm.normalize(
      "  A. Second\tPell  Ruskin: Homonyms!\n"
    ) == "a second pell ruskin homonyms")
    assert(TextNorm.normalize("...") == "")
  }

  test("DBLP homonym suffixes are removed only from the comparable form") {
    assert(TextNorm.stripDblpHomonymSuffix("Pell Ruskin 0001") == "Pell Ruskin")
    assert(TextNorm.stripDblpHomonymSuffix("Pell Ruskin") == "Pell Ruskin")
    assert(TextNorm.stripDblpHomonymSuffix("Agent 007") == "Agent 007")
  }

  test("normalization is deterministic and idempotent") {
    val s = "Bounded Blocking for Müller-Style Name Variants"
    assert(TextNorm.normalize(TextNorm.normalize(s)) == TextNorm.normalize(s))
  }

  // ------------------------------------------------------------------ v2 (Phase 4 repair-02, D8)

  private def n(s: String) = TextNorm.normalize(s)

  /** A string from code points, so invisible characters and marks stay readable in this source. */
  private def cps(xs: Int*): String = xs.map(Character.toString).mkString

  test("the algorithm version is hadoop-normalize-v2") {
    assert(TextNorm.Version == "hadoop-normalize-v2")
  }

  test("default-ignorable characters are removed, not turned into token breaks") {
    // ZWSP, ZWNJ, ZWJ, WORD JOINER, BOM, SOFT HYPHEN, LRM, VS16, COMBINING GRAPHEME JOINER.
    Seq(0x200b, 0x200c, 0x200d, 0x2060, 0xfeff, 0x00ad, 0x200e, 0xfe0f, 0x034f).foreach { cp =>
      val z = cps(cp)
      assert(n(s"Al${z}da Quor${z}vane") == "alda quorvane", f"U+$cp%04X")
    }
  }

  test("capital and small sharp s both become ss, and normalization stays idempotent") {
    val capitalSharpS = cps(0x1e9e)
    assert(n(s"GRO$capitalSharpS") == "gross")
    assert(n("groß") == "gross")
    assert(n("Straße") == "strasse")
    val samples = Seq(
      s"GRO$capitalSharpS",
      capitalSharpS + cps(0x0301),
      "İstanbul ıi",
      "Łukasz Ødegård Þór",
      "ﬁnance Ⅻ ｆｕｌｌ",
      "कोमल हिन्दी",
      "Дмитрий Иванов",
      "Γιώργος",
      "김민준",
      "Al" + cps(0x200b) + "da",
      "ΟΔΟΣ."
    )
    samples.foreach(s => assert(n(n(s)) == n(s), s))
  }

  test("Latin and Greek diacritics are folded; marks of other scripts are kept") {
    // Latin: folded, including stacked marks and NFC/NFD spellings.
    assert(n("a" + cps(0x0300, 0x0301, 0x0302) + "b") == "ab")
    val nfd = "Nguy" + cps('e', 0x0302, 0x0303) + "n"
    assert(n("Nguy" + cps(0x1ec5) + "n") == n(nfd))
    assert(n(nfd) == "nguyen")
    // A mark without a letter or digit base is removed.
    assert(n(cps(0x0301, 0x0302)) == "")
    assert(n("a " + cps(0x0301) + "b") == "a b")
    // Devanagari vowel signs and virama carry the spelling: KA-MA-LA vs KA-(sign O)-MA-LA.
    val kamal = cps(0x0915, 0x092e, 0x0932)
    val komal = cps(0x0915, 0x094b, 0x092e, 0x0932)
    assert(n(komal) == komal)
    assert(n(kamal) != n(komal))
    val hindi = cps(0x0939, 0x093f, 0x0928, 0x094d, 0x0926, 0x0940)
    assert(n(hindi) == hindi)
    // Cyrillic: short i keeps its breve and is recomposed to one character (U+0439).
    val dmitrij = "Дмитри" + cps(0x0438, 0x0306)
    assert(n(dmitrij) == "дмитри" + cps(0x0439))
    assert(n(dmitrij).forall(c =>
      Character.UnicodeScript.of(c.toInt) == Character.UnicodeScript.CYRILLIC
    ))
    // Greek: the tonos is folded too. Human-approved decision (Phase 4, repair-02).
    assert(n("Γι" + cps(0x03c9, 0x0301) + "ργος") == "γιωργοσ")
    // Hangul syllables come out composed.
    assert(n(cps(0xae40, 0xbbfc, 0xc900)) == cps(0xae40, 0xbbfc, 0xc900))
  }

  // ------------------------------------------- Greek folding (Phase 4 repair-02 follow-up)

  test("Greek tonos and dialytika are folded, precomposed or decomposed") {
    // Precomposed: omega with tonos (U+03CE), iota with dialytika (U+03CA), iota with dialytika
    // and tonos (U+0390), capital upsilon with dialytika (U+03AB), alpha with tonos (U+03AC).
    assert(n(cps(0x03ce)) == cps(0x03c9))
    assert(n(cps(0x03ca)) == cps(0x03b9))
    assert(n(cps(0x0390)) == cps(0x03b9))
    assert(n(cps(0x03ab)) == cps(0x03c5))
    assert(n(cps(0x03ac)) == cps(0x03b1))
    // Decomposed: omega + COMBINING ACUTE, iota + COMBINING DIAERESIS.
    assert(n(cps(0x03c9, 0x0301)) == cps(0x03c9))
    assert(n(cps(0x03b9, 0x0308)) == cps(0x03b9))
    // Polytonic: omega with psili, oxia and ypogegrammeni (U+1F64 / U+1FA4).
    assert(n(cps(0x1fa4)) == cps(0x03c9))
    assert(n("Γιώργος Παπαδόπουλος") == "γιωργοσ παπαδοπουλοσ")
    assert(n("Γιώργος") == n("ΓΙΩΡΓΟΣ"))
    assert(n("Γιώργος").forall(c =>
      Character.UnicodeScript.of(c.toInt) == Character.UnicodeScript.GREEK
    ))
  }

  test("Cyrillic short i and io keep their marks and stay distinct from i and ie") {
    val shortI = cps(0x0439) // й
    val io = cps(0x0451) // ё
    assert(n(shortI) == shortI)
    assert(n(io) == io)
    assert(n(cps(0x0438, 0x0306)) == shortI) // и + COMBINING BREVE recomposes to й
    assert(n(cps(0x0435, 0x0308)) == io) // е + COMBINING DIAERESIS recomposes to ё
    assert(n(shortI) != n(cps(0x0438)))
    assert(n(io) != n(cps(0x0435)))
    assert(n("Дмитрий Ёлкин") == "дмитрий ёлкин")
    assert(n("ДМИТРИЙ") == n("дмитрий"))
  }

  test("Devanagari vowel signs are kept") {
    val kamal = cps(0x0915, 0x092e, 0x0932)
    val komal = cps(0x0915, 0x094b, 0x092e, 0x0932)
    assert(n(komal) == komal)
    assert(n(kamal) == kamal)
    assert(n(kamal) != n(komal))
    // Vowel sign I (U+093F) and virama (U+094D) survive.
    val hindi = cps(0x0939, 0x093f, 0x0928, 0x094d, 0x0926, 0x0940)
    assert(n(hindi) == hindi)
  }

  test("Greek final sigma folds to sigma, so spacing and case do not matter (repair-03, D13)") {
    // Java lower-cases capital sigma by context (Final_Sigma): "Γ.Σ." gave ς, "Γ. Σ." gave σ.
    assert(n("Γ.Σ. Παπαδόπουλος") == n("Γ. Σ. Παπαδόπουλος"))
    assert(n("Γ.Σ. Παπαδόπουλος") == "γ σ παπαδοπουλοσ")
    assert(n("ΠΑΠΑΔΟΠΟΥΛΟΣ") == "παπαδοπουλοσ")
    assert(n("Παπαδόπουλος") == n("ΠΑΠΑΔΟΠΟΥΛΟΣ"))
    assert(n("ΝΙΚΟΣ ΣΤΑΘΗΣ") == n("Νίκος Σταθης"))
    // No final sigma survives, and the fold is idempotent.
    Seq("Σ.", "ς", "Ας Σας", "ΟΔΥΣΣΕΥΣ").foreach { s =>
      assert(!n(s).contains('ς'), s)
      assert(n(n(s)) == n(s), s)
    }
    assert(n("ς") == "σ")
  }

  test("Greek normalization is idempotent") {
    val samples = Seq(
      "Γιώργος Παπαδόπουλος",
      "ΓΙΏΡΓΟΣ",
      cps(0x03ca, 0x0390, 0x03ab, 0x03cb, 0x03b0),
      cps(0x1fa4, 0x1f00, 0x1fb3),
      cps(0x03c9, 0x0301, 0x0308),
      "Ελένη Σταυρακοπούλου-Ξανθάκη."
    )
    samples.foreach { s =>
      assert(n(n(s)) == n(s), s)
      assert(
        java.text.Normalizer.normalize(n(s), java.text.Normalizer.Form.NFD)
          .forall(c => Character.getType(c) != Character.NON_SPACING_MARK),
        s
      )
    }
  }
