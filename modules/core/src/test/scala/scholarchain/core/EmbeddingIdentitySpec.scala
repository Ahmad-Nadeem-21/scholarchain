package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.{read, write}

import scholarchain.core.config.*
import scholarchain.core.model.EmbeddingDistanceMetric

/** Phase 7 D-39 item 4 Q1: the embedding model's identity keys. All values are fictional test
  * placeholders. Non-ASCII digits and hidden characters are built from code points or escapes.
  */
class EmbeddingIdentitySpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private val IdKey = "models.embedding_model_id"
  private val VersionKey = "models.embedding_model_version"
  private val DimKey = "models.embedding_dimension"
  private val MetricKey = "models.embedding_distance_metric"

  private val fileText: String =
    """config_version: 1
      |models:
      |  embedding_model_id: test-embed
      |  embedding_model_version: v7
      |  embedding_dimension: 384
      |  embedding_distance_metric: euclidean
      |""".stripMargin

  private def values(env: Map[String, String] = Map.empty, file: Option[String] = Some(fileText)) =
    ConfigLoader.load(env, reference, file.map("deploy.yaml" -> _))
      .fold(es => fail(es.mkString("\n")), identity)

  private def envOf(key: String): String = ConfigContract.byName(key).envVar

  private def withDim(d: String) = values(Map(envOf(DimKey) -> d))
  private def withMetric(m: String) = values(Map(envOf(MetricKey) -> m))

  private def errKeys(r: Either[Vector[ConfigError], Any]): Vector[String] =
    r.left.toOption.getOrElse(Vector.empty).map(_.key)

  test("keys, environment variables, and requiredness") {
    assert(envOf(VersionKey) == "SCHOLARCHAIN_EMBEDDING_MODEL_VERSION")
    assert(envOf(DimKey) == "SCHOLARCHAIN_EMBEDDING_DIMENSION")
    assert(envOf(MetricKey) == "SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC")
    assert(Vector(VersionKey, DimKey, MetricKey).forall(ConfigContract.byName(_).required))
    assert(ConfigContract.MaxEmbeddingDimension == 4096)
  }

  test("reference file declares the three keys as null placeholders and config_version stays 1") {
    val pairs = YamlSubset.parse(reference, "reference").fold(es => fail(es.mkString), identity)
    val m = pairs.toMap
    assert(Vector(VersionKey, DimKey, MetricKey).forall(k => m.contains(k) && m(k).isEmpty))
    assert(m(ConfigContract.VersionKey) == Some("1"))
    assert(!ConfigContract.ReferenceValueAllowed.contains(VersionKey))
    assert(ConfigContract.SupportedVersions == Set(1))
  }

  test("all four identity fields are read from a file") {
    val v = values()
    assert(v.source(DimKey) == Some(ConfigSource.File))
    assert(Settings.embedding(v) == Right(
      EmbeddingModelSettings("test-embed", "v7", 384, EmbeddingDistanceMetric.Euclidean)
    ))
  }

  test("all four identity fields are read from the environment alone and override the file") {
    val env = Map(
      envOf(IdKey) -> "env-embed",
      envOf(VersionKey) -> "2024-05",
      envOf(DimKey) -> "1024",
      envOf(MetricKey) -> "cosine"
    )
    val only = values(env, None)
    assert(only.source(MetricKey) == Some(ConfigSource.Environment))
    assert(Settings.embedding(only) == Right(
      EmbeddingModelSettings("env-embed", "2024-05", 1024, EmbeddingDistanceMetric.Cosine)
    ))
    assert(Settings.embedding(values(env)).map(_.dimension) == Right(1024))
  }

  test("an unset key is reported with its environment variable, like embedding_model_id") {
    val noKeys = values(file = None)
    val errs = Settings.embedding(noKeys).left.toOption.get
    assert(errs.map(_.key).toSet == Set(IdKey, VersionKey, DimKey, MetricKey))
    Vector(IdKey, VersionKey, DimKey, MetricKey).foreach { k =>
      assert(errs.exists(e => e.key == k && e.message.contains(envOf(k))), k)
    }
    // null in a file is the same as unset
    val nullVersion = values(file = Some(fileText.replace("v7", "null")))
    assert(nullVersion.get(VersionKey).isEmpty)
    assert(errKeys(Settings.embedding(nullVersion)) == Vector(VersionKey))
    // each one missing on its own reports only itself
    Vector(VersionKey, DimKey, MetricKey).foreach { k =>
      val one =
        fileText.linesIterator.filterNot(_.contains(k.stripPrefix("models."))).mkString("\n")
      assert(errKeys(Settings.embedding(values(file = Some(one + "\n")))) == Vector(k), k)
    }
  }

  test("a blank environment value is a loader error naming the variable") {
    Vector(VersionKey, DimKey, MetricKey).foreach { k =>
      val r = ConfigLoader.load(Map(envOf(k) -> "  "), reference, None)
      assert(r.left.exists(_.exists(_.key == envOf(k))), k)
    }
  }

  test(
    "compatibility: a config without the new keys still loads and Settings.models is unchanged"
  ) {
    val old =
      "config_version: 1\nmodels:\n  embedding_model_id: old-embed\n  synthesis_model_id: old-synth\n"
    val v = values(file = Some(old))
    assert(Settings.models(v) == Right(ModelSettings("old-embed", "old-synth")))
    assert(Settings.checkAllValues(v) == Right(()))
    assert(Settings.embedding(v).isLeft)
    // the default (reference-only) configuration loads exactly as before
    assert(values(file = None).get("environment") == Some("dev"))
  }

  test("dimension accepts the bounds 1 and 4096 and ordinary values") {
    Vector(1, 2, 384, 1024, 4096).foreach { d =>
      assert(Settings.embedding(withDim(d.toString)).map(_.dimension) == Right(d), d)
    }
  }

  test("dimension 0, 4097, negative, huge, signed, exponent, and padded forms are rejected") {
    Vector(
      "0",
      "00",
      "4097",
      "5000",
      "99999999999",
      "-1",
      "-64",
      "+64",
      "1e3",
      "1E3",
      "1.5",
      "64.0",
      "0x40",
      "64L",
      "6_4",
      "1,024",
      "64 1",
      "abc"
    ).foreach { d =>
      val r = Settings.embedding(withDim(d))
      assert(r.left.exists(_.exists(_.key == DimKey)), s"accepted '$d': $r")
      assert(errKeys(r) == Vector(DimKey), s"extra errors for '$d': $r")
    }
    assert(
      Settings.embedding(withDim("4097")).left.exists(_.exists(_.message.contains("at most 4096")))
    )
  }

  test("dimension rejects non-ASCII decimal digits, shown escaped") {
    def inScript(zero: Int, ascii: String): String =
      val sb = new java.lang.StringBuilder
      ascii.foreach(c => sb.appendCodePoint(zero + (c - '0')))
      sb.toString
    Vector(
      inScript(0x0660, "64"),
      inScript(0x06f0, "64"),
      inScript(0x0966, "64"),
      inScript(0xff10, "64"),
      inScript(0x1d7ce, "64"),
      "6" + inScript(0x0660, "4")
    ).foreach { d =>
      val r = Settings.embedding(withDim(d))
      assert(r.left.exists(_.exists(e => e.key == DimKey && e.message.contains("ASCII"))), r)
      assert(r.left.exists(_.forall(e => e.toString.forall(c => c >= 0x20 && c <= 0x7e))), r)
    }
  }

  test("metric accepts exactly cosine and euclidean") {
    assert(Settings.embedding(withMetric("cosine")).map(_.distanceMetric) ==
      Right(EmbeddingDistanceMetric.Cosine))
    assert(Settings.embedding(withMetric("euclidean")).map(_.distanceMetric) ==
      Right(EmbeddingDistanceMetric.Euclidean))
  }

  test(
    "metric is case-sensitive: unknown, uppercase, padded-inside, and look-alike values are rejected"
  ) {
    // Surrounding U+0020 is removed by the loader for every key (ConfigText), so " cosine " is
    // cosine; everything else must match the lowercase wire value exactly.
    val bad = Vector(
      "Cosine",
      "COSINE",
      "Euclidean",
      "EUCLIDEAN",
      "dot",
      "dotproduct",
      "l2",
      "manhattan",
      "cosine similarity",
      "cosine,euclidean",
      "cosin",
      "co sine",
      "cosinex",
      "c" + new String(Character.toChars(0x043e)) + "sine" // Cyrillic o
    )
    bad.foreach { m =>
      val r = Settings.embedding(withMetric(m))
      assert(r.left.exists(_.exists(_.key == MetricKey)), s"accepted '$m': $r")
      assert(errKeys(r) == Vector(MetricKey), s"$m: $r")
    }
    val e = Settings.embedding(withMetric("Cosine")).left.toOption.get.head
    assert(e.message.contains("cosine, euclidean"))
    // D-C4: the rejected value is not echoed.
    assert(!e.message.contains("Cosine"))
  }

  test("metric blank or null never falls back to a default") {
    assert(ConfigLoader.load(Map(envOf(MetricKey) -> ""), reference, None).isLeft)
    val inFile = values(file = Some(fileText.replace("euclidean", "\"\"")))
    assert(errKeys(Settings.embedding(inFile)) == Vector(MetricKey))
    val nullInFile = values(file = Some(fileText.replace("euclidean", "null")))
    assert(errKeys(Settings.embedding(nullInFile)) == Vector(MetricKey))
  }

  test("hygiene: hidden characters in any of the three values are rejected, not trimmed") {
    Vector(VersionKey, DimKey, MetricKey).foreach { k =>
      Vector(
        0x0000,
        0x0009,
        0x200b,
        0x00a0,
        0x202e,
        0xfeff
      ).map(p => new String(Character.toChars(p))).foreach { c =>
        val bad = Map(envOf(k) -> ("1" + c + "2"))
        val r = Settings.embedding(values(bad))
        assert(
          r.left.exists(_.exists(e => e.key == k && e.message.contains("forbidden"))),
          s"$k ${c.codePointAt(0)}: $r"
        )
        assert(Settings.checkAllValues(values(bad)).left.map(_.map(_.key)) == Left(Vector(k)))
      }
    }
    // leading/trailing U+0020 only is removed
    assert(Settings.embedding(values(Map(envOf(VersionKey) -> "  v9  "))).map(_.modelVersion) ==
      Right("v9"))
  }

  test("enum wire values are frozen, round-trip through JSON, and reject unknown values") {
    assert(EmbeddingDistanceMetric.values.map(_.wire).toVector == Vector("cosine", "euclidean"))
    EmbeddingDistanceMetric.values.foreach { m =>
      assert(read[EmbeddingDistanceMetric](write(m)) == m)
      assert(EmbeddingDistanceMetric.parse(m.wire) == Right(m))
    }
    assert(write(EmbeddingDistanceMetric.Cosine) == "\"cosine\"")
    Vector("", " ", "Cosine", "COSINE", " cosine", "cosine ", "dot").foreach { b =>
      assert(EmbeddingDistanceMetric.parse(b).isLeft, s"parse accepted '$b'")
      assert(
        scala.util.Try(read[EmbeddingDistanceMetric](write(b))).isFailure,
        s"JSON accepted '$b'"
      )
    }
  }
