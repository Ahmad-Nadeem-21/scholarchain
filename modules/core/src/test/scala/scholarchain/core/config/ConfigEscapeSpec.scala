package scholarchain.core.config

import org.scalatest.funsuite.AnyFunSuite

/** Phase 7 D-09 review m2, tightened by Phase 11 D-C4: configuration error messages never echo a
  * rejected value, a file path named by a variable, or an exception text, not even escaped. Error
  * keys show a file origin only as a label (ConfigText.label). Each test uses U+202E (RIGHT-TO-LEFT
  * OVERRIDE), which can reorder how a log line is displayed. The character is built from its code
  * point; this source file is ASCII only.
  */
class ConfigEscapeSpec extends AnyFunSuite:

  private val Rlo: String = new String(Character.toChars(0x202e))

  /** The six ASCII characters backslash, u, 2, 0, 2, E: how ConfigText.escape shows U+202E. */
  private val RloEscaped: String = "\\" + "u202E"

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private def values(env: Map[String, String]) =
    ConfigLoader.load(env, reference, None).fold(es => fail(es.mkString("\n")), identity)

  /** No forbidden code point anywhere in the key or message. With `escapedLabel` the escaped form
    * must appear (a file origin label); otherwise it must appear nowhere (no value echo, D-C4).
    */
  private def clean(es: Vector[ConfigError], escapedLabel: Boolean = false): Unit =
    assert(es.nonEmpty)
    es.foreach { e =>
      val text = e.toString
      assert(ConfigText.firstForbidden(text).isEmpty, ConfigText.escape(text))
      assert(!text.contains(Rlo), ConfigText.escape(text))
    }
    if escapedLabel then
      assert(es.exists(_.toString.contains(RloEscaped)), es.map(e => ConfigText.escape(e.toString)))
    else es.foreach(e => assert(!e.toString.contains(RloEscaped), ConfigText.escape(e.toString)))

  test("fixture is U+202E") {
    assert(Rlo.length == 1 && Rlo.codePointAt(0) == 0x202e)
    assert(RloEscaped.length == 6 && RloEscaped.forall(c => c >= 0x20 && c <= 0x7e))
  }

  test("config_version error (Config.scala, layer) does not echo the value") {
    val r =
      ConfigLoader.load(Map.empty, reference, Some("deploy.yaml" -> s"config_version: 1$Rlo\n"))
    val es = r.left.getOrElse(fail(s"accepted: $r"))
    assert(es.exists(_.key == "deploy.yaml:config_version"))
    clean(es)
    assert(es.exists(_.message.contains("unsupported or missing config_version")))
  }

  test("unsupported YAML escape (YamlSubset) does not echo the character") {
    val r = YamlSubset.parse("a: \"x\\" + Rlo + "\"\n", "t")
    val es = r.left.getOrElse(fail(s"accepted: $r"))
    clean(es)
    assert(es.exists(_.message.contains("unsupported escape")))
  }

  test(
    "unreadable configuration file (SCHOLARCHAIN_CONFIG_FILE) names neither path nor cause text"
  ) {
    val path = "/etc/scholarchain/deploy" + Rlo + "lmay.yaml"
    val m = ConfigLoader.cannotRead(path, new java.nio.file.NoSuchFileException(path))
    clean(Vector(ConfigError(ConfigContract.ConfigFileEnvVar, m)))
    assert(!m.contains("scholarchain") && !m.contains("lmay"), m)
    assert(m.contains("NoSuchFileException"), m)
    val nullMessage = ConfigLoader.cannotRead(path, new java.io.IOException())
    clean(Vector(ConfigError(ConfigContract.ConfigFileEnvVar, nullMessage)))
  }

  test("a file origin with a forbidden character is shown only as an escaped label") {
    val origin = "deploy" + Rlo + ".yaml"
    val versionErr = ConfigLoader.load(Map.empty, reference, Some(origin -> "config_version: 2\n"))
    clean(versionErr.left.getOrElse(fail("accepted")), escapedLabel = true)
    val unknownKey =
      ConfigLoader.load(Map.empty, reference, Some(origin -> "config_version: 1\nnope: x\n"))
    clean(unknownKey.left.getOrElse(fail("accepted")), escapedLabel = true)
    val syntax = YamlSubset.parse("- a\n", origin)
    clean(syntax.left.getOrElse(fail("accepted")), escapedLabel = true)
    // An ordinary printable-ASCII origin stays readable.
    val plain =
      ConfigLoader.load(Map.empty, reference, Some("deploy.yaml" -> "config_version: 2\n"))
    assert(plain.left.exists(_.exists(_.key == "deploy.yaml:config_version")))
  }

  test("format-rule errors never echo a non-ASCII value that passed the hygiene check") {
    // U+00E9 is printable, so ConfigText.clean accepts it; the format rule then rejects the value
    // and must not echo it, raw or escaped.
    val e9 = new String(Character.toChars(0xe9))
    val e9Escaped = "\\" + "u00E9"
    val cases: Vector[(String, String, ConfigValues => Either[Vector[ConfigError], Any])] = Vector(
      ("SCHOLARCHAIN_ENV", "d" + e9 + "v", Settings.environment),
      ("SCHOLARCHAIN_RUN_SCOPE", "f" + e9 + "ll", Settings.runScope),
      ("SCHOLARCHAIN_AWS_REGION", "eu-w" + e9 + "st-1", Settings.aws),
      ("SCHOLARCHAIN_GRAPH_POLICY_VERSION", "graph-v" + e9, Settings.graph),
      ("SCHOLARCHAIN_OPENSEARCH_ENDPOINT", "h" + e9 + "st", Settings.stores),
      ("SCHOLARCHAIN_GRAPH_WINDOWS", "2000-200" + e9, Settings.graph),
      ("SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE", "6" + e9, Settings.bridge),
      ("SCHOLARCHAIN_BRIDGE_RANDOM_SEED", "6" + e9, Settings.bridge),
      ("SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD", "0." + e9, Settings.matching)
    )
    cases.foreach { (env, v, section) =>
      val es = section(values(Map(env -> v))).left.getOrElse(fail(s"$env accepted"))
      es.foreach(e => assert(e.toString.forall(c => c >= 0x20 && c <= 0x7e), s"$env: $e"))
      assert(es.forall(e => !e.message.contains(e9Escaped)), s"$env: $es")
    }
  }
