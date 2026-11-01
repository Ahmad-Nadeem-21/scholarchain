package scholarchain.tests.contracts

import java.text.Normalizer

import scala.util.Random

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType
import scholarchain.core.text.{NameNormalization, NameNormalizationGolden}
import scholarchain.hadoop.common.TextNorm

/** Phase 9 decision D-02 Q1 (test-engineer): the name key the runtime computes from a typed name
  * (core `NameNormalization`) is pinned equal to the key Hadoop stored (`TextNorm`), because the
  * by-normalized-name index finds nothing when the two differ.
  *
  * The oracle is Hadoop's own code, called exactly as the producers call it:
  *   - DBLP: `TextNorm.normalize(TextNorm.stripDblpHomonymSuffix(raw))` (`DblpNormalizer`);
  *   - every other source: `TextNorm.normalize(raw)` (`SourceNormalizers`);
  *   - `lookupKey(typed)` is the non-DBLP form.
  *
  * Inputs: the 66-row golden corpus `NameNormalizationGolden.cases` (its expected values are also
  * compared to Hadoop's output here, not trusted), and seeded deterministic fuzz corpora of
  * Unicode: combining marks, NFD/NFC/NFKC pairs, default-ignorables, bidi controls, ZWJ sequences,
  * variation selectors, supplementary planes, surrogate edge cases (lone and reversed), whitespace
  * variants, and DBLP homonym suffixes. Every special character is built from a code point so that
  * the formatter's escape rewriting cannot change a test input.
  */
class NameNormalizationPinContractSpec extends AnyFunSuite:

  private def cp(c: Int): String = new String(Character.toChars(c))
  private def cps(cs: Int*): String = cs.map(cp).mkString

  private val NonDblp: Vector[SourceType] =
    SourceType.values.toVector.filterNot(_ == SourceType.Dblp)

  private def hadoopStored(source: SourceType, raw: String): String =
    if source == SourceType.Dblp then TextNorm.normalize(TextNorm.stripDblpHomonymSuffix(raw))
    else TextNorm.normalize(raw)

  private def show(s: String): String =
    s.map(c => if c >= 0x20 && c < 0x7f then c.toString else f"<U+${c.toInt}%04X>").mkString

  private def assertPinned(raw: String): Unit =
    SourceType.values.foreach { src =>
      val core = NameNormalization.normalizedName(src, raw)
      val had = hadoopStored(src, raw)
      assert(
        core == had,
        s"source ${src.wire} raw '${show(raw)}': core '${show(core)}' != hadoop '${show(had)}'"
      )
    }
    val lk = NameNormalization.lookupKey(raw)
    val had = TextNorm.normalize(raw)
    assert(lk == had, s"lookupKey of '${show(raw)}': core '${show(lk)}' != hadoop '${show(had)}'")

  // ------------------------------------------------------------------ golden corpus

  test("golden corpus: the corpus is the documented size and core equals hadoop on every row") {
    val rows = NameNormalizationGolden.cases
    assert(rows.size == 66)
    rows.foreach(g => assertPinned(g.raw))
  }

  test("golden corpus: the golden expected values equal hadoop's own output, row by row") {
    NameNormalizationGolden.cases.foreach { g =>
      assert(
        hadoopStored(SourceType.Dblp, g.raw) == g.dblp,
        s"DBLP golden for '${show(g.raw)}' is stale against hadoop"
      )
      NonDblp.foreach(s =>
        assert(
          hadoopStored(s, g.raw) == g.other,
          s"golden for '${show(g.raw)}' (${s.wire}) is stale against hadoop"
        )
      )
    }
  }

  test("golden corpus: normalizedName and lookupKey return the golden expected values") {
    NameNormalizationGolden.cases.foreach { g =>
      assert(NameNormalization.normalizedName(SourceType.Dblp, g.raw) == g.dblp, show(g.raw))
      NonDblp.foreach(s =>
        assert(NameNormalization.normalizedName(s, g.raw) == g.other, show(g.raw))
      )
      assert(NameNormalization.lookupKey(g.raw) == g.other, show(g.raw))
    }
  }

  test("the stored policy version core reproduces is the one hadoop declares in its provenance") {
    assert(NameNormalization.storedPolicyVersion == "hadoop-normalize-v2")
    assert(NameNormalization.normalizationVersion == "name-normalize-v1")
  }

  // ------------------------------------------------------------------ targeted adversarial rows

  test("hand-picked adversarial names: homonym suffixes and whitespace variants") {
    val sp = Vector(
      0x20,
      0x09,
      0x0a,
      0x0b,
      0x0c,
      0x0d,
      0x85,
      0xa0,
      0x1680,
      0x2000,
      0x2003,
      0x200a,
      0x2028,
      0x2029,
      0x202f,
      0x205f,
      0x3000
    )
    sp.foreach { w =>
      assertPinned("Pell Ruskin" + cp(w) + "0001")
      assertPinned("Pell" + cp(w) + cp(w) + "Ruskin")
      assertPinned(cp(w) + "Pell Ruskin" + cp(w))
      assertPinned("Pell Ruskin" + cp(w) + "000" + cp(0x0661)) // Arabic-Indic digit one
    }
    Vector("0001", " 0001", "A 1234", "A 12345", "A  1234 ", "A 1234 5678", "A 12 34", "1234 A")
      .foreach(assertPinned)
    // fullwidth digits are not ASCII digits for the DBLP suffix rule
    assertPinned("Pell Ruskin " + cps(0xff10, 0xff10, 0xff10, 0xff11))
  }

  test("hand-picked adversarial names: NFD, NFC and NFKC pairs agree and share one key") {
    val bases = Vector(
      "Jos" + cp(0xe9) + " N" + cp(0xfa) + cp(0xf1) + "ez",
      "Dvo" + cp(0x159) + cp(0xe1) + "k",
      "Ngu" + cp(0x1ec5) + "n",
      "Z" + cp(0xf6) + "e",
      cp(0x212b) + "ngstr" + cp(0xf6) + "m", // ANGSTROM SIGN
      cp(0xfb01) + "scher", // fi ligature
      cp(0xff21) + cp(0xff42) + cp(0xff43), // fullwidth Abc
      cp(0x1e9e) + "tra" + cp(0xdf) + "e",
      cps(0x3a3, 0x3bf, 0x3c6, 0x3bf, 0x3c2)
    )
    bases.foreach { b =>
      Normalizer.Form.values().foreach(f => assertPinned(Normalizer.normalize(b, f)))
      val keys = Normalizer.Form.values().map(f =>
        NameNormalization.lookupKey(Normalizer.normalize(b, f))
      ).toSet
      // NFC/NFD/NFKC/NFKD spellings of one name give one key: that is what the index relies on
      assert(keys.size == 1, s"${show(b)}: ${keys.map(show)}")
    }
  }

  test("hand-picked adversarial names: default-ignorables, bidi, ZWJ, selectors, tags") {
    val ign = Vector(
      0xad,
      0x34f,
      0x61c,
      0x115f,
      0x1160,
      0x17b4,
      0x17b5,
      0x180b,
      0x180e,
      0x180f,
      0x200b,
      0x200c,
      0x200d,
      0x200e,
      0x200f,
      0x202a,
      0x202b,
      0x202c,
      0x202d,
      0x202e,
      0x2060,
      0x2061,
      0x2064,
      0x2066,
      0x2067,
      0x2068,
      0x2069,
      0x206a,
      0x206f,
      0x3164,
      0xfe00,
      0xfe0f,
      0xfeff,
      0xffa0,
      0xe0001,
      0xe0020,
      0xe007f,
      0xe0100,
      0xe01ef
    )
    ign.foreach { c =>
      assertPinned("Pell" + cp(c) + "Ruskin")
      assertPinned("Pell " + cp(c) + " Ruskin")
      assertPinned(cp(c) + "Pell Ruskin" + cp(c))
      assertPinned("Pell Ruskin " + cp(c) + "0001")
    }
    // a ZWJ emoji sequence between name parts and a lone variation selector
    assertPinned("Pell " + cps(0x1f468, 0x200d, 0x1f469, 0x200d, 0x1f467) + " Ruskin")
    assertPinned("Pell " + cps(0x2764, 0xfe0f) + " Ruskin")
  }

  test("hand-picked adversarial names: surrogate edge cases") {
    val hi = 0xd83d.toChar.toString
    val lo = 0xde00.toChar.toString
    Vector(
      hi,
      lo,
      lo + hi, // reversed pair
      "A" + hi + "B",
      "A" + lo + "B",
      hi + hi + lo,
      hi + lo + lo,
      "Pell" + hi,
      lo + "Ruskin",
      "Pell " + hi + " 0001",
      "Pell Ruskin 0001" + hi
    ).foreach(assertPinned)
  }

  test("hand-picked adversarial names: supplementary planes, mark-keeping scripts, empty") {
    Vector(
      "",
      " ",
      cps(0x1d56c, 0x1d586, 0x1d58e), // mathematical bold fraktur
      cps(0x20000, 0x20001), // CJK extension B
      cps(0x10400, 0x10428), // Deseret
      cp(0x1f600),
      cps(0x915, 0x93f, 0x902), // Devanagari with matras
      cps(0x627, 0x644, 0x633, 0x644, 0x627, 0x645, 0x651, 0x64e), // Arabic with marks
      cps(0xac00, 0x11a8, 0x1100, 0x1161), // Hangul syllable and jamo
      cps(0x438, 0x306, 0x43a), // Cyrillic i + breve
      cps(0x3b3, 0x3b9, 0x3ce, 0x3c1, 0x3b3, 0x3bf, 0x3c2), // Greek final sigma
      cps(0xdf, 0xe6, 0x153, 0xf8, 0x142, 0x111, 0xf0, 0xfe, 0x131), // folded letters
      cps(0x130, 0x131, 0x49, 0x69), // dotted/dotless i (locale-sensitive lowercasing)
      cps(0x1e9e, 0x1c4, 0x1c5, 0x1c6, 0x2160, 0x2460, 0x33a1) // case and compatibility forms
    ).foreach(assertPinned)
  }

  // ------------------------------------------------------------------ seeded fuzz

  private val pieces: Vector[String] =
    val ascii = ('a' to 'z').map(_.toString) ++ ('A' to 'Z').map(_.toString)
    val digits = Vector("0", "1", "7", "0001", "1234", "99999")
    val punct = Vector("-", ".", ",", "'", "_", "/", "(", ")", "&", "*", cp(0x2019), cp(0x2010))
    val latin = Vector(
      0xe0,
      0xe9,
      0xf1,
      0xfc,
      0xdf,
      0xe6,
      0x153,
      0xf8,
      0x142,
      0x111,
      0xf0,
      0xfe,
      0x131,
      0x130,
      0x15f,
      0x1ec5,
      0x1e9e,
      0x212b,
      0x1e0d,
      0xc5
    ).map(cp)
    val marks =
      (0x300 to 0x36f by 7).map(cp) ++ Vector(0x483, 0x591, 0x64b, 0x93c, 0x93f, 0x20d0, 0x3099)
        .map(cp)
    val compat = Vector(
      0xfb01,
      0xff21,
      0xff41,
      0xff10,
      0x2460,
      0x2160,
      0x33a1,
      0x2126,
      0x2000,
      0xfdfa,
      0x1d400,
      0x1d7ce
    ).map(cp)
    val ignorable = Vector(
      0xad,
      0x34f,
      0x61c,
      0x115f,
      0x17b4,
      0x180b,
      0x200b,
      0x200c,
      0x200d,
      0x2060,
      0x206a,
      0x3164,
      0xfe00,
      0xfe0f,
      0xfeff,
      0xffa0,
      0xe0001,
      0xe0041,
      0xe0100
    ).map(cp)
    val bidi = Vector(
      0x200e,
      0x200f,
      0x202a,
      0x202b,
      0x202c,
      0x202d,
      0x202e,
      0x2066,
      0x2067,
      0x2068,
      0x2069
    ).map(cp)
    val space = Vector(
      0x20,
      0x20,
      0x20,
      0x09,
      0x0a,
      0x0d,
      0x85,
      0xa0,
      0x1680,
      0x2003,
      0x2028,
      0x2029,
      0x202f,
      0x205f,
      0x3000
    ).map(cp)
    val astral = Vector(0x10400, 0x1d56c, 0x1f600, 0x1f468, 0x20000, 0x2f800, 0xe0100, 0x10ffff)
      .map(cp)
    val surrogates = Vector(0xd800, 0xdbff, 0xdc00, 0xdfff, 0xd83d, 0xde00).map(_.toChar.toString)
    val scripts = Vector(
      0x3b1,
      0x3c2,
      0x3c3,
      0x3a3,
      0x410,
      0x438,
      0x5d0,
      0x627,
      0x915,
      0xe01,
      0x4e2d,
      0x3042,
      0xac00,
      0x1100,
      0x11a8
    ).map(cp)
    (ascii ++ ascii ++ digits ++ punct ++ latin ++ latin ++ marks ++ compat ++ ignorable ++ bidi ++
      space ++ space ++ astral ++ surrogates ++ scripts ++ scripts).toVector

  private def fuzzCorpus(seed: Long, n: Int): Vector[String] =
    val rnd = new Random(seed)
    Vector.fill(n) {
      val len = 1 + rnd.nextInt(12)
      val s = Vector.fill(len)(pieces(rnd.nextInt(pieces.size))).mkString
      rnd.nextInt(6) match
        case 0 => Normalizer.normalize(s, Normalizer.Form.NFD)
        case 1 => Normalizer.normalize(s, Normalizer.Form.NFKC)
        case 2 => s + " " + "%04d".format(rnd.nextInt(10000)) // a homonym-looking suffix
        case _ => s
    }

  test("fuzz: 4000 seeded random Unicode names, core equals hadoop for every source") {
    val corpus = Vector(0x5eed1L, 0x5eed2L, 0x5eed3L, 0x5eed4L).flatMap(fuzzCorpus(_, 1000))
    assert(corpus.size == 4000 && corpus.distinct.size > 3500)
    corpus.foreach(assertPinned)
  }

  test("fuzz: the corpus is deterministic (same seed, same strings)") {
    assert(fuzzCorpus(42L, 200) == fuzzCorpus(42L, 200))
    assert(fuzzCorpus(42L, 200) != fuzzCorpus(43L, 200))
  }

  test("fuzz: core is idempotent and NFD/NFC-stable on the fuzz corpus") {
    fuzzCorpus(0xabcdL, 1500).foreach { raw =>
      val k = NameNormalization.lookupKey(raw)
      assert(NameNormalization.lookupKey(k) == k, s"not idempotent for '${show(raw)}'")
      val nfd = Normalizer.normalize(raw, Normalizer.Form.NFD)
      val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
      assert(
        NameNormalization.lookupKey(nfd) == NameNormalization.lookupKey(nfc),
        s"NFD/NFC differ for '${show(raw)}'"
      )
    }
  }

  test("fuzz: a four-digit suffix is dropped for DBLP only, and the rest of the key is unchanged") {
    val rnd = new Random(0x51f1L)
    val bases = Vector("Pell Ruskin", "Zo" + cp(0xeb) + " Quorvane", cps(0x4e2d, 0x6587), "A")
    (1 to 300).foreach { _ =>
      val b = bases(rnd.nextInt(bases.size))
      val n = "%04d".format(rnd.nextInt(10000))
      val raw = b + " " + n
      assert(
        NameNormalization.normalizedName(SourceType.Dblp, raw) == NameNormalization.lookupKey(b)
      )
      assert(
        NameNormalization.normalizedName(SourceType.OpenAlex, raw) ==
          NameNormalization.lookupKey(b + " " + n)
      )
      assertPinned(raw)
    }
  }
end NameNormalizationPinContractSpec
