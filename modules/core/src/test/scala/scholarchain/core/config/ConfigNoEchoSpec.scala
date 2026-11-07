package scholarchain.core.config

import org.scalatest.funsuite.AnyFunSuite

/** Phase 11 D-C4: no ConfigError (key or message) ever contains a rejected configuration value. A
  * secret mis-pasted into any variable, file key, config_version, or YAML line must not reach a log
  * that prints ConfigError. The sentinel is a fictional placeholder shaped like a credential.
  */
class ConfigNoEchoSpec extends AnyFunSuite:

  private val Sentinel = "AKIAHOSTILE0123456789SECRETPASTE/wJalrXUtnFEMI"
  private val Pieces = Vector("AKIAHOSTILE", "0123456789SECRET", "SECRETPASTE", "wJalrXUtnFEMI")

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private def noEcho(es: Vector[ConfigError], where: String): Unit =
    es.foreach { e =>
      val text = e.key + " | " + e.message
      Pieces.foreach(p => assert(!text.contains(p), s"$where echoes $p: $text"))
    }

  private val sections: Vector[ConfigValues => Either[Vector[ConfigError], Any]] = Vector(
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
    ProfileSettings.dataPlane,
    ProfileSettings.neptuneEndpoint,
    ProfileSettings.neptuneWriterRoleArn,
    ProfileSettings.neptuneBulkLoadRoleArn,
    ProfileSettings.embeddingQueueUrl,
    ProfileSettings.embeddingDlqUrl,
    ProfileSettings.optionalEmbeddingDlqUrl,
    ServicesConfig.from
  )

  private def allErrors(v: ConfigValues): Vector[ConfigError] =
    sections.flatMap(s => s(v).left.getOrElse(Vector.empty))

  test("every contract key, set to a pasted secret from the environment, is never echoed") {
    var rejecting = 0
    ConfigContract.keys.foreach { k =>
      val v = ConfigLoader.load(Map(k.envVar -> Sentinel), reference, None)
        .fold(es => fail(es.mkString("\n")), identity)
      val errs = allErrors(v)
      noEcho(errs, k.name)
      if errs.exists(_.key == k.name) then rejecting += 1
    }
    // The fixture must really exercise the error paths: most keys reject the sentinel.
    assert(rejecting > 30, s"only $rejecting keys rejected the sentinel")
  }

  test("the affected keys of D-C4 are rejected, named, given a reason, and never echoed") {
    val affected = Vector(
      "services.api_auth_secret_arn" -> "a Secrets Manager secret ARN",
      "services.snapshot_label" -> "a snapshot-set label",
      "stores.neptune_reader_role_arn" -> "an IAM role ARN",
      "stores.neptune_endpoint" -> "a host name with optional port",
      "storage.curated_bucket" -> "an S3 bucket name",
      "stores.vector_bucket" -> "a bucket name",
      "stores.dynamodb_table_prefix" -> "a table prefix"
    )
    affected.foreach { (key, reason) =>
      val k = ConfigContract.byName(key)
      val v = ConfigLoader.load(Map(k.envVar -> Sentinel), reference, None)
        .fold(es => fail(es.mkString("\n")), identity)
      val hits = ServicesConfig.from(v).left.getOrElse(Vector.empty).filter(_.key == key)
      assert(hits.nonEmpty, key)
      hits.foreach { e =>
        assert(e.message.contains(reason), e.toString)
        assert(e.message.contains(k.envVar), e.toString)
      }
      noEcho(hits, key)
    }
  }

  test("every contract key, set to a pasted secret in the file layer, is never echoed") {
    var rejecting = 0
    ConfigContract.keys.foreach { k =>
      // Nested YAML for dotted names: "a.b" becomes "a:\n  b: ...".
      val parts = k.name.split("\\.")
      val body =
        if parts.length == 1 then s"${parts.head}: \"$Sentinel\"\n"
        else s"${parts.head}:\n  ${parts.tail.mkString(".")}: \"$Sentinel\"\n"
      val text = "config_version: 1\n" + body
      ConfigLoader.load(Map.empty, reference, Some("deploy.yaml" -> text)) match
        case Left(es) =>
          noEcho(es, s"file ${k.name}")
          rejecting += 1 // the loader itself refused the file
        case Right(v) =>
          val errs = allErrors(v)
          noEcho(errs, s"file ${k.name}")
          if errs.exists(_.key == k.name) then rejecting += 1
    }
    // The fixture must really exercise the error paths (P1-M7), as in the environment test.
    assert(rejecting > 30, s"only $rejecting keys rejected the sentinel in the file layer")
  }

  test("a digits-only value in range and relation messages is never echoed (P1-M7)") {
    // An integer-shaped secret (a PIN, an account number) passes the syntax check and then fails a
    // range or relation check: those messages state the bounds and the rule, not the value.
    val digits = "918273645"
    var rejecting = 0
    ConfigContract.keys.foreach { k =>
      val v = ConfigLoader.load(Map(k.envVar -> digits), reference, None)
        .fold(es => fail(es.mkString("\n")), identity)
      val errs = allErrors(v)
      errs.foreach { e =>
        val text = e.key + " | " + e.message
        assert(!text.contains(digits), s"${k.name} echoes the digits: $text")
      }
      if errs.exists(_.key == k.name) then rejecting += 1
    }
    assert(rejecting > 10, s"only $rejecting keys rejected the digits")
  }

  test("YAML and loader errors do not echo a pasted secret") {
    val cases = Vector(
      Sentinel + "\n",
      s"key: $Sentinel: more\n",
      s"a: \"x\\q$Sentinel\"\n",
      s"a: \"$Sentinel\n",
      s"a: '$Sentinel\n",
      s"a: [$Sentinel]\n",
      s"- $Sentinel\n",
      s"config_version: $Sentinel\n",
      s"config_version: 1\nnot_a_key: $Sentinel\n",
      s"config_version: 1\nrun:\n  scope: $Sentinel\n  scope: $Sentinel\n"
    )
    cases.foreach { text =>
      val r = ConfigLoader.load(Map.empty, reference, Some("deploy.yaml" -> text))
      r.left.foreach(es => noEcho(es, text))
      val y = YamlSubset.parse(text, "t")
      y.left.foreach(es => noEcho(es, text))
    }
    // The syntax-level cases really fail, so the assertions above ran.
    assert(YamlSubset.parse(Sentinel + "\n", "t").isLeft)
    assert(YamlSubset.parse(s"a: \"x\\q$Sentinel\"\n", "t").isLeft)
  }

  test("an unreadable SCHOLARCHAIN_CONFIG_FILE value is never echoed, path or cause") {
    val m = ConfigLoader.cannotRead(Sentinel, new java.nio.file.NoSuchFileException(Sentinel))
    noEcho(Vector(ConfigError(ConfigContract.ConfigFileEnvVar, m)), "config file")
    assert(m.contains("NoSuchFileException"), m)
    val withMessage = ConfigLoader.cannotRead(Sentinel, new java.io.IOException(Sentinel))
    noEcho(Vector(ConfigError(ConfigContract.ConfigFileEnvVar, withMessage)), "config file io")
  }

  test("an environment variable that is only whitespace is a blank error without a value") {
    val r = ConfigLoader.load(Map("SCHOLARCHAIN_RUN_SCOPE" -> "\t\t"), reference, None)
    val es = r.left.getOrElse(fail("accepted"))
    assert(es.exists(e => e.key == "SCHOLARCHAIN_RUN_SCOPE" && e.message.contains("blank")))
    noEcho(es, "blank")
  }
