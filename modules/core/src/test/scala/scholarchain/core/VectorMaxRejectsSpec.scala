package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.*

/** Phase 7 D-40 item 1: `storage.vector_max_rejects`. Non-ASCII digits and hidden characters are
  * built from code points so the source stays ASCII.
  */
class VectorMaxRejectsSpec extends AnyFunSuite:

  private lazy val reference: String =
    ConfigLoader.readReference().fold(es => fail(es.mkString), identity)

  private val Key = "storage.vector_max_rejects"
  private val Env = "SCHOLARCHAIN_VECTOR_MAX_REJECTS"
  private val Bound = ConfigContract.MaxVectorRejectsCeiling

  private def values(env: Map[String, String] = Map.empty, file: Option[String] = None) =
    ConfigLoader.load(env, reference, file.map("deploy.yaml" -> _))
      .fold(es => fail(es.mkString("\n")), identity)

  private def withEnv(s: String) = values(Map(Env -> s))

  private def fileWith(s: String) = s"config_version: 1\nstorage:\n  vector_max_rejects: $s\n"

  test("key, environment variable, bound, and reference default 0") {
    assert(ConfigContract.byName(Key).envVar == Env)
    assert(ConfigContract.VectorMaxRejectsKey == Key)
    assert(Bound == 100)
    assert(ConfigContract.ReferenceValueAllowed.contains(Key))
    val m = YamlSubset.parse(reference, "reference").fold(es => fail(es.mkString), identity).toMap
    assert(m(Key) == Some("0"))
    assert(m(ConfigContract.VersionKey) == Some("1"))
    assert(ConfigContract.SupportedVersions == Set(1))
    val v = values()
    assert(v.source(Key) == Some(ConfigSource.Reference))
    assert(Settings.vectorLoad(v) == Right(VectorLoadSettings(0)))
  }

  test("file and environment override, environment wins") {
    assert(Settings.vectorLoad(values(file = Some(fileWith("7")))) == Right(VectorLoadSettings(7)))
    assert(Settings.vectorLoad(withEnv("12")) == Right(VectorLoadSettings(12)))
    val both = values(Map(Env -> "3"), Some(fileWith("7")))
    assert(both.source(Key) == Some(ConfigSource.Environment))
    assert(Settings.vectorLoad(both) == Right(VectorLoadSettings(3)))
  }

  test("0, 1, and the bound are accepted") {
    Vector(0, 1, 2, 50, Bound).foreach { n =>
      assert(Settings.vectorLoad(withEnv(n.toString)) == Right(VectorLoadSettings(n)), n)
    }
  }

  test("negative, bound+1, huge, signed, exponent, and padded forms are rejected") {
    Vector(
      "-1",
      "101",
      "1000",
      "99999999999",
      "+1",
      "1e1",
      "1E1",
      "1.0",
      "0x10",
      "1_0",
      "1,0",
      "1 0",
      "abc",
      "-0"
    ).foreach { s =>
      val r = Settings.vectorLoad(withEnv(s))
      assert(r.left.exists(_.map(_.key) == Vector(Key)), s"accepted '$s': $r")
    }
    val over = Settings.vectorLoad(withEnv((Bound + 1).toString)).left.toOption.get.head
    assert(over.message.contains("at most 100"))
  }

  test("blank is rejected: env blank is a loader error, file blank and null are errors") {
    assert(ConfigLoader.load(Map(Env -> "  "), reference, None).left.exists(_.exists(_.key == Env)))
    assert(ConfigLoader.load(Map(Env -> ""), reference, None).isLeft)
    // a blank or null file value overrides the reference default and is never read as 0
    Vector("\"\"", "null").foreach { s =>
      val r = Settings.vectorLoad(values(file = Some(fileWith(s))))
      assert(r.left.exists(_.map(_.key) == Vector(Key)), s"$s: $r")
    }
  }

  test("non-ASCII decimal digits are rejected and shown escaped") {
    def inScript(zero: Int, ascii: String): String =
      val sb = new java.lang.StringBuilder
      ascii.foreach(c => sb.appendCodePoint(zero + (c - '0')))
      sb.toString
    Vector(
      inScript(0x0660, "5"),
      inScript(0x06f0, "12"),
      inScript(0x0966, "5"),
      inScript(0xff10, "5"),
      inScript(0x1d7ce, "5"),
      "1" + inScript(0x0660, "2")
    ).foreach { d =>
      val r = Settings.vectorLoad(withEnv(d))
      assert(r.left.exists(_.exists(e => e.key == Key && e.message.contains("ASCII"))), r)
      assert(r.left.exists(_.forall(e => e.toString.forall(c => c >= 0x20 && c <= 0x7e))), r)
    }
  }

  test("hygiene: control and hidden characters are rejected, not trimmed") {
    Vector(0x0000, 0x0009, 0x200b, 0x00a0, 0x202e, 0xfeff).map(p =>
      new String(Character.toChars(p))
    ).foreach { c =>
      val bad = values(Map(Env -> ("1" + c + "2")))
      val r = Settings.vectorLoad(bad)
      assert(
        r.left.exists(_.exists(e => e.key == Key && e.message.contains("forbidden"))),
        s"${c.codePointAt(0)}: $r"
      )
      assert(Settings.checkAllValues(bad).left.map(_.map(_.key)) == Left(Vector(Key)))
    }
    // leading/trailing U+0020 only is removed
    assert(Settings.vectorLoad(withEnv("  4  ")) == Right(VectorLoadSettings(4)))
  }

  test("existing readers are unchanged: storage reads only the three buckets") {
    val f =
      """config_version: 1
        |storage:
        |  raw_bucket: raw-bkt
        |  curated_bucket: cur-bkt
        |  artifact_bucket: art-bkt
        |""".stripMargin
    val bad = values(Map(Env -> "-1"), Some(f))
    assert(Settings.storage(bad) == Right(StorageSettings("raw-bkt", "cur-bkt", "art-bkt")))
    assert(Settings.vectorLoad(bad).isLeft)
  }
