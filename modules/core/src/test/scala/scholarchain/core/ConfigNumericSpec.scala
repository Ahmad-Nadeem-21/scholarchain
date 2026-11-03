package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*

/** Phase 7 D-09, review Q1: numeric configuration values are ASCII digits only.
  *
  * The JDK and Scala number parsers accept every Unicode decimal digit (Nd), so before this fix
  * `graph.max_windows` written with Arabic-Indic digits (U+0666 U+0664, "64") was read as 64, and
  * `config_version` written as U+0661 (Arabic-Indic one) was accepted as version 1. The typed
  * readers now require ASCII digits: `^[0-9]+$` for positive integers and `config_version`,
  * `^-?[0-9]+$` for `bridge.random_seed` (the only key where a negative value is meaningful), and
  * `^[0-9]+(\.[0-9]+)?$` for the thresholds in [0, 1].
  *
  * Non-ASCII characters are built from their code points (`inScript`, `cp`); this source file
  * contains only ASCII.
  */
class ConfigNumericSpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private def values(env: Map[String, String]) =
    ConfigLoader.load(env, reference, None).fold(es => fail(es.mkString("\n")), identity)

  /** The string of code point `c`. */
  private def cp(c: Int): String = new String(Character.toChars(c))

  /** `ascii` with every ASCII digit d replaced by code point `zero + d` (a script's digit d). */
  private def inScript(zero: Int, ascii: String): String =
    val sb = new java.lang.StringBuilder
    ascii.foreach { c =>
      if c >= '0' && c <= '9' then sb.appendCodePoint(zero + (c - '0')) else sb.append(c)
    }
    sb.toString

  private val ArabicIndic = 0x0660
  private val ExtendedArabicIndic = 0x06f0
  private val Devanagari = 0x0966
  private val Bengali = 0x09e6
  private val Fullwidth = 0xff10
  private val MathBold = 0x1d7ce

  /** (description, the number 64 written with non-ASCII decimal digits). */
  private val NonAscii64: Vector[(String, String)] = Vector(
    "Arabic-Indic (U+0666 U+0664)" -> inScript(ArabicIndic, "64"),
    "Extended Arabic-Indic (U+06F6 U+06F4)" -> inScript(ExtendedArabicIndic, "64"),
    "Devanagari (U+096C U+096A)" -> inScript(Devanagari, "64"),
    "Bengali (U+09EC U+09EA)" -> inScript(Bengali, "64"),
    "fullwidth (U+FF16 U+FF14)" -> inScript(Fullwidth, "64"),
    "mathematical bold (U+1D7D4 U+1D7D2)" -> inScript(MathBold, "64"),
    "mixed ASCII and Arabic-Indic" -> ("6" + inScript(ArabicIndic, "4"))
  )

  /** Every key read by SectionReader.posInt, with the section reader that reads it. */
  private val PositiveIntKeys: Vector[(String, ConfigValues => Either[Vector[ConfigError], Any])] =
    Vector(
      ConfigContract.MaxWindowsKey -> Settings.graph,
      "bridge.sample_size" -> Settings.bridge,
      "query.max_graph_limit" -> Settings.queryBounds,
      "query.max_vector_limit" -> Settings.queryBounds,
      "query.max_path_depth" -> Settings.queryBounds
    )

  private def envOf(key: String): String = ConfigContract.byName(key).envVar

  private def keyError(r: Either[Vector[ConfigError], Any], key: String): Boolean =
    r.left.exists(_.exists(e => e.key == key && e.message.contains("ASCII")))

  private def noRawNonAscii(r: Either[Vector[ConfigError], Any]): Boolean =
    r.left.exists(_.forall(e => e.toString.forall(c => c >= 0x20 && c <= 0x7e)))

  test("fixtures are the intended code points") {
    assert(NonAscii64.head._2.codePoints.toArray.toVector == Vector(0x0666, 0x0664))
    assert(inScript(Fullwidth, "64").codePoints.toArray.toVector == Vector(0xff16, 0xff14))
    assert(inScript(Devanagari, "64").codePoints.toArray.toVector == Vector(0x096c, 0x096a))
    assert(inScript(MathBold, "64").codePoints.toArray.toVector == Vector(0x1d7d4, 0x1d7d2))
    assert(inScript(ArabicIndic, "1").codePointAt(0) == 0x0661)
  }

  test("evidence: the underlying JDK and Scala parsers accept non-ASCII decimal digits") {
    // This is why the readers need their own ASCII check: these parsers alone would accept them.
    assert(inScript(ArabicIndic, "64").toIntOption == Some(64))
    assert(inScript(Fullwidth, "64").toIntOption == Some(64))
    assert(inScript(Devanagari, "64").toLongOption == Some(64L))
    assert(("-" + inScript(ArabicIndic, "7")).toLongOption == Some(-7L))
    assert(java.lang.Integer.parseInt(inScript(ExtendedArabicIndic, "64")) == 64)
  }

  test("every positive-integer key rejects non-ASCII digits, naming the key") {
    for (key, section) <- PositiveIntKeys; (d, v) <- NonAscii64 do
      val r = section(values(Map(envOf(key) -> v)))
      assert(keyError(r, key), s"$key, $d: $r")
      assert(noRawNonAscii(r), s"$key, $d: $r")
  }

  test("graph.max_windows from a file with Arabic-Indic digits is rejected, not read as 64") {
    val file = "config_version: 1\ngraph:\n  max_windows: " + inScript(ArabicIndic, "64") + "\n"
    val v = ConfigLoader.load(
      Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> "2000-2001"),
      reference,
      Some("deploy.yaml" -> file)
    ).fold(es => fail(es.mkString), identity)
    val r = Settings.graph(v)
    assert(keyError(r, ConfigContract.MaxWindowsKey), r)
    assert(noRawNonAscii(r), r)
    // D-C4: the rejected value is not echoed, not even escaped.
    assert(r.left.exists(_.forall(!_.message.contains("\\u0666"))), r)
  }

  test("positive-integer keys accept ASCII digits and reject signs and other forms") {
    for (key, section) <- PositiveIntKeys do
      val ok = section(values(Map(envOf(key) -> "64")))
      assert(!ok.left.exists(_.exists(_.key == key)), s"$key: $ok")
      Vector("+64", "-64", "64 1", "6_4", "0x40", "64L").foreach { bad =>
        assert(section(values(Map(envOf(key) -> bad))).left.exists(_.exists(_.key == key)), bad)
      }
  }

  test("bridge.random_seed rejects non-ASCII digits and accepts an optional leading minus") {
    val key = "bridge.random_seed"
    (NonAscii64 ++ Vector("negative Arabic-Indic" -> ("-" + inScript(ArabicIndic, "7")))).foreach {
      (d, v) =>
        val r = Settings.bridge(values(Map(envOf(key) -> v)))
        assert(keyError(r, key), s"$d: $r")
        assert(noRawNonAscii(r), s"$d: $r")
    }
    val siblings = Map(
      envOf("bridge.algorithm") -> "bridge-test-v1",
      envOf("bridge.sample_size") -> "64"
    )
    assert(Settings.bridge(values(siblings + (envOf(key) -> "-7"))).map(_.randomSeed) == Right(-7L))
    assert(Settings.bridge(values(siblings + (envOf(key) -> "42"))).map(_.randomSeed) == Right(42L))
    assert(Settings.bridge(values(siblings + (envOf(key) -> "42"))).map(_.sampleSize) == Right(64))
    Vector("+7", "--7", "7-", "0x7", "-").foreach { bad =>
      assert(keyError(Settings.bridge(values(Map(envOf(key) -> bad))), key), bad)
    }
  }

  test("match thresholds reject non-ASCII digits and non-plain decimal forms") {
    val keys = Vector("match.accept_threshold", "match.reject_threshold")
    val bad = Vector(
      "Arabic-Indic 0.9" -> inScript(ArabicIndic, "0.9"),
      "fullwidth 0.9" -> inScript(Fullwidth, "0.9"),
      "Devanagari 1" -> inScript(Devanagari, "1"),
      "Arabic decimal separator U+066B" -> ("0" + cp(0x066b) + "9")
    )
    for key <- keys; (d, v) <- bad do
      val r = Settings.matching(values(Map(envOf(key) -> v)))
      assert(keyError(r, key), s"$key, $d: $r")
      assert(noRawNonAscii(r), s"$key, $d: $r")
    for key <- keys; v <- Vector("+0.5", ".5", "5.", "5e-1", "0.5d", "0.5f", "NaN", "0x0.8p0") do
      assert(keyError(Settings.matching(values(Map(envOf(key) -> v))), key), s"$key: $v")
    val ok = Settings.matching(values(Map(
      envOf("match.policy_version") -> "match-test-v1",
      envOf("match.accept_threshold") -> "1",
      envOf("match.reject_threshold") -> "0.25"
    )))
    assert(ok.map(m => (m.acceptThreshold, m.rejectThreshold)) == Right((1.0, 0.25)))
  }

  test("config_version with non-ASCII digits is unsupported, shown escaped") {
    Vector(
      inScript(ArabicIndic, "1"),
      inScript(Fullwidth, "1"),
      inScript(Devanagari, "1"),
      "+1"
    ).foreach { v =>
      val r =
        ConfigLoader.load(Map.empty, reference, Some("deploy.yaml" -> s"config_version: $v\n"))
      assert(r.left.exists(_.exists(_.key == "deploy.yaml:config_version")), (v, r))
      assert(r.left.exists(_.exists(_.message.contains("ASCII"))), r)
      assert(noRawNonAscii(r), r)
    }
    assert(ConfigLoader.load(Map.empty, reference, Some("deploy.yaml" -> "config_version: 1\n"))
      .isRight)
  }
