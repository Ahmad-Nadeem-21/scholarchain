package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*
import scholarchain.core.model.{RunScope, YearWindow}

/** Phase 7, D-06 a: configuration value hygiene (review N1) and the graph window-count cap (Phase 6
  * NIT-3). Every invisible or control character below is written as a `\uXXXX` escape; this source
  * file contains no literal invisible character. All values are fictional test placeholders.
  */
class ConfigHygieneSpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private def load(env: Map[String, String], file: Option[String]) =
    ConfigLoader.load(env, reference, file.map("deploy.yaml" -> _))

  private def values(env: Map[String, String] = Map.empty, file: Option[String] = None) =
    load(env, file).fold(es => fail(es.mkString("\n")), identity)

  /** (description, character) for every rejected class; each is a single UTF-16 unit. */
  private val Rejected: Vector[(String, String)] = Vector(
    "C0 NUL" -> "\u0000",
    "C0 unit separator" -> "\u001F",
    "C0 TAB" -> "\u0009",
    "C0 CR" -> "\u000D",
    "C0 ESC" -> "\u001B",
    "DEL" -> "\u007F",
    "C1 NEXT LINE" -> "\u0085",
    "C1 CSI" -> "\u009B",
    "soft hyphen" -> "\u00AD",
    "zero-width space" -> "\u200B",
    "zero-width joiner" -> "\u200D",
    "left-to-right mark" -> "\u200E",
    "right-to-left override" -> "\u202E",
    "left-to-right isolate" -> "\u2066",
    "pop directional isolate" -> "\u2069",
    "word joiner" -> "\u2060",
    "byte-order mark" -> "\uFEFF",
    "line separator" -> "\u2028",
    "paragraph separator" -> "\u2029",
    "no-break space" -> "\u00A0",
    "em space" -> "\u2003",
    "narrow no-break space" -> "\u202F",
    "ideographic space" -> "\u3000",
    "private use" -> "\uE000",
    "unpaired high surrogate" -> "\uD800",
    "unpaired low surrogate" -> "\uDC00",
    "noncharacter U+FFFF" -> "\uFFFF"
  )

  /** Leading, trailing, and inner placements of `c` in `base`. */
  private def placements(base: String, c: String): Vector[String] =
    Vector(c + base, base + c, base.take(2) + c + base.drop(2))

  private def hex(c: String): String = f"U+${c.codePointAt(0)}%04X"

  private def forbiddenErr(es: Vector[ConfigError], key: String, c: String): Boolean =
    es.exists(e => e.key == key && e.message.contains("forbidden") && e.message.contains(hex(c)))

  private def runScopeFile(rawValue: String): Option[String] =
    Some("config_version: 1\nrun:\n  scope: " + rawValue + "\n")

  private def modelFile(rawValue: String): Option[String] =
    Some("config_version: 1\nmodels:\n  embedding_model_id: " + rawValue + "\n")

  // ------------------------------------------------------------ character classes

  test("ConfigText forbids exactly the documented classes and allows printable text") {
    Rejected.foreach((d, c) => assert(ConfigText.isForbidden(c.codePointAt(0)), d))
    val allowed = "az AZ 09 -_.:/@+=,~ \u00E9\u00FC\u4E2D\u0416\uFF46\u0301" + "\uD83D\uDE00"
    var i = 0
    while i < allowed.length do
      val cp = allowed.codePointAt(i)
      assert(!ConfigText.isForbidden(cp), ConfigText.codePointName(cp))
      i += Character.charCount(cp)
    assert(ConfigText.firstForbidden("ok\uD83D\uDE00ok").isEmpty)
    assert(ConfigText.firstForbidden("ab\u200Bc") == Some(2 -> 0x200b))
  }

  test("ConfigText strips only U+0020 and escapes everything non-printable") {
    assert(ConfigText.stripSpaces("  a b  ") == "a b")
    assert(ConfigText.stripSpaces("\u0009a\u0009") == "\u0009a\u0009")
    assert(ConfigText.stripSpaces("\u00A0a\u00A0") == "\u00A0a\u00A0")
    assert(ConfigText.escape("a\u001Fb") == "\"a\\u001Fb\"")
    assert(ConfigText.escape("q\"b\\") == "\"q\\\"b\\\\\"")
    assert(ConfigText.escape("\u00E9\uD83D\uDE00") == "\"\\u00E9\\uD83D\\uDE00\"")
    assert(ConfigText.clean(" ok ") == Right("ok"))
    assert(ConfigText.clean("o\u0085k").isLeft)
  }

  // ------------------------------------------------------------ environment layer

  test("run.scope from the environment: every forbidden class is rejected, never stripped") {
    Rejected.foreach { (d, c) =>
      placements("full", c).foreach { v =>
        val es = Settings.runScope(values(Map("SCHOLARCHAIN_RUN_SCOPE" -> v))).left.toOption
        assert(es.exists(forbiddenErr(_, "run.scope", c)), s"$d: ${ConfigText.escape(v)} -> $es")
        assert(es.exists(_.forall(_.message.contains("SCHOLARCHAIN_RUN_SCOPE"))), d)
      }
    }
  }

  test("models.embedding_model_id from the environment: every forbidden class is rejected") {
    Rejected.foreach { (d, c) =>
      placements("test-embedding-model", c).foreach { v =>
        val es = Settings.models(values(Map("SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> v))).left.toOption
        assert(es.exists(forbiddenErr(_, "models.embedding_model_id", c)), s"$d: $es")
      }
    }
  }

  test("storage.raw_bucket from the environment: a hidden character is a hygiene error") {
    Rejected.foreach { (d, c) =>
      val v = c + "env-raw-bucket"
      val es = Settings.storage(values(Map("SCHOLARCHAIN_RAW_BUCKET" -> v))).left.toOption
      assert(es.exists(forbiddenErr(_, "storage.raw_bucket", c)), s"$d: $es")
    }
  }

  test("an environment value of only control whitespace is a blank loader error") {
    Vector("\u0009", "\u000A", "\u001F", " \u0009 ").foreach { v =>
      val r = load(Map("SCHOLARCHAIN_RUN_SCOPE" -> v), None)
      assert(r.left.exists(_.exists(_.key == "SCHOLARCHAIN_RUN_SCOPE")), ConfigText.escape(v))
    }
  }

  // ------------------------------------------------------------ file layer

  test("run.scope from a file, quoted: every forbidden class is rejected") {
    Rejected.foreach { (d, c) =>
      placements("full", c).foreach { v =>
        val es = Settings.runScope(values(file = runScopeFile("\"" + v + "\""))).left.toOption
        assert(es.exists(forbiddenErr(_, "run.scope", c)), s"$d: $es")
        assert(es.exists(_.exists(_.message.contains("source file"))), d)
      }
    }
  }

  test("run.scope and a model ID from a file, unquoted: leading and trailing controls are kept") {
    // Before Phase 7 N1 these were removed by String.trim and the value was accepted.
    Vector("\u001F", "\u0009", "\u0000", "\u000B", "\u0085", "\u200B", "\uFEFF").foreach { c =>
      val lead = values(file = runScopeFile(c + "full"))
      assert(lead.get("run.scope") == Some(c + "full"), hex(c))
      assert(Settings.runScope(lead).left.exists(forbiddenErr(_, "run.scope", c)), hex(c))
      val trail = values(file = modelFile("test-model" + c))
      assert(
        Settings.models(trail).left.exists(forbiddenErr(_, "models.embedding_model_id", c)),
        hex(c)
      )
    }
  }

  test("every contract key rejects a hidden character through its section reader") {
    val sections: Vector[ConfigValues => Either[Vector[ConfigError], Any]] = Vector(
      Settings.environment,
      Settings.runScope,
      Settings.aws,
      Settings.storage,
      Settings.vectorLoad,
      Settings.stores,
      Settings.graph,
      Settings.matching,
      Settings.bridge,
      Settings.models,
      Settings.embedding,
      Settings.queryBounds,
      Settings.runtimeBounds,
      Settings.ragBounds,
      ProfileSettings.services,
      ProfileSettings.neptuneWriterRoleArn,
      ProfileSettings.neptuneBulkLoadRoleArn,
      ProfileSettings.embeddingQueueUrl,
      ProfileSettings.embeddingDlqUrl,
      GraphLoadConfig.read
    )
    ConfigContract.keys.foreach { k =>
      val v = values(Map(k.envVar -> "a\u200Bb"))
      val errs = sections.flatMap(s => s(v).left.getOrElse(Vector.empty))
      assert(forbiddenErr(errs, k.name, "\u200B"), k.name)
      assert(Settings.checkAllValues(v).left.map(_.map(_.key)) == Left(Vector(k.name)), k.name)
    }
    assert(Settings.checkAllValues(values()) == Right(()))
  }

  test("error messages never echo the bad value (D-C4) and hold no raw forbidden character") {
    // Fixture: the real characters U+001F and U+202E (written as Scala escapes, so the value holds
    // them). Expectation: neither the raw characters, nor their escaped form, nor the letters of
    // the value appear in the message; it names the reason.
    val raw = "\u001Ffull\u202E"
    assert(raw.length == 6 && raw.codePointAt(0) == 0x1f && raw.codePointAt(5) == 0x202e)
    val e = Settings.runScope(values(Map("SCHOLARCHAIN_RUN_SCOPE" -> raw))).left.toOption.get.head
    assert(e.message.contains("forbidden control character"), e.message)
    assert(!e.message.contains("full") && !e.message.contains("\\u001F"), e.message)
    assert(!e.message.contains("\u202E") && !e.message.contains("\u001F"), e.message)
    assert(!e.message.exists(ch => ConfigText.isForbidden(ch.toInt)), e.message)
    val y = YamlSubset.parse("\u001Fa: x\n", "t").left.toOption.get.head
    assert(y.message.contains("unsupported syntax"), y.message)
    assert(!y.message.contains("a: x") && !y.message.contains("\\u001F"), y.message)
    assert(!y.message.exists(ch => ConfigText.isForbidden(ch.toInt)), y.message)
  }

  test("YAML subset keeps every non-space character of a value for the typed reader") {
    val parsed = YamlSubset.parse("a: x\u0085y\nb: z\u0009\nc: \u2028w\n", "t").map(_.toMap)
    assert(parsed == Right(Map(
      "a" -> Some("x\u0085y"),
      "b" -> Some("z\u0009"),
      "c" -> Some("\u2028w")
    )))
    assert(YamlSubset.parse("a: x\u0009# not a comment\n", "t") ==
      Right(Vector("a" -> Some("x\u0009# not a comment"))))
    assert(YamlSubset.parse("\u000B\n", "t").isLeft)
  }

  test("valid values are unaffected: surrounding ASCII spaces only, printable Unicode kept") {
    assert(Settings.runScope(values(Map("SCHOLARCHAIN_RUN_SCOPE" -> "  full  "))) ==
      Right(RunScope.Full))
    assert(Settings.runScope(values(file = runScopeFile("\"  bounded \""))) ==
      Right(RunScope.Bounded))
    assert(Settings.runScope(values(file = runScopeFile("full   # comment"))) ==
      Right(RunScope.Full))
    val m = values(Map("SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> " mod\u00E8le v1 "))
    assert(m.get("models.embedding_model_id") == Some("mod\u00E8le v1"))
    // CRLF line endings are line endings, not value characters.
    assert(Settings.runScope(values(file = Some("config_version: 1\r\nrun:\r\n  scope: full\r\n")))
      == Right(RunScope.Full))
    // Comments are not values and are not checked.
    assert(Settings.runScope(values(file = runScopeFile("full # \u202E\u200B"))) ==
      Right(RunScope.Full))
  }

  // ------------------------------------------------------------ window-count cap (NIT-3)

  private def windowsOf(n: Int): String =
    (0 until n).map(i => s"${1900 + i}-${1900 + i}").mkString(",")

  private def graphWith(env: Map[String, String]) =
    Settings.graph(values(env ++ Map(
      "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> "graph-test-v1",
      "SCHOLARCHAIN_IDENTITY_POLICY_VERSION" -> "id-test-v1"
    )))

  test("window cap key, environment variable, and reference default come from configuration") {
    val k = ConfigContract.byName(ConfigContract.MaxWindowsKey)
    assert(k.name == "graph.max_windows" && k.envVar == "SCHOLARCHAIN_GRAPH_MAX_WINDOWS")
    assert(k.required)
    val v = values()
    assert(v.get("graph.max_windows") == Some("64"))
    assert(v.source("graph.max_windows") == Some(ConfigSource.Reference))
    assert(ConfigContract.ReferenceValueAllowed.contains("graph.max_windows"))
  }

  test("window cap: the reference cap is accepted at the limit and rejected at limit plus one") {
    val at = graphWith(Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> windowsOf(64)))
    assert(at.map(_.windows.size) == Right(64))
    assert(at.map(_.maxWindows) == Right(64))
    val over = graphWith(Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> windowsOf(65)))
    assert(
      over.left.exists(es =>
        es.size == 1 && es.head.key == "graph.windows" && es.head.message.contains(
          "65 windows exceed"
        )
      ),
      over
    )
  }

  test("window cap: a configured cap replaces the reference default, from env and from file") {
    val env = Map("SCHOLARCHAIN_GRAPH_MAX_WINDOWS" -> "2")
    assert(graphWith(env + ("SCHOLARCHAIN_GRAPH_WINDOWS" -> windowsOf(2))).map(_.windows) ==
      Right(Vector(YearWindow(1900, 1900), YearWindow(1901, 1901))))
    assert(graphWith(env + ("SCHOLARCHAIN_GRAPH_WINDOWS" -> windowsOf(3))).isLeft)
    val file = Some("config_version: 1\ngraph:\n  max_windows: 1\n")
    val fv = values(Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> windowsOf(2)), file)
    assert(fv.source("graph.max_windows") == Some(ConfigSource.File))
    assert(Settings.graph(fv).left.exists(_.exists(_.message.contains("2 windows exceed"))))
  }

  test("window cap itself is validated: positive, at most the contract ceiling, never defaulted") {
    val w = Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> windowsOf(1))
    val ceiling = ConfigContract.MaxWindowsCeiling
    Vector("0", "-1", "abc", "1.5", (ceiling + 1).toString, "99999999999").foreach { bad =>
      val r = graphWith(w + ("SCHOLARCHAIN_GRAPH_MAX_WINDOWS" -> bad))
      assert(r.left.exists(_.exists(_.key == "graph.max_windows")), (bad, r))
    }
    assert(graphWith(w + ("SCHOLARCHAIN_GRAPH_MAX_WINDOWS" -> "1")).map(_.maxWindows) == Right(1))
    assert(graphWith(w + ("SCHOLARCHAIN_GRAPH_MAX_WINDOWS" -> ceiling.toString)).map(_.maxWindows)
      == Right(ceiling))
    val nullCap = values(w, Some("config_version: 1\ngraph:\n  max_windows: null\n"))
    val es = Settings.graph(nullCap).left.toOption.get
    assert(es.exists(e => e.key == "graph.max_windows" && e.message.contains("not set")))
  }
