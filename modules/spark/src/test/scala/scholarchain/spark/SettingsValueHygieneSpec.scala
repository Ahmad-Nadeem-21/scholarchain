package scholarchain.spark

import org.apache.hadoop.conf.Configuration
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigEntry, ConfigSource, ConfigValues}
import scholarchain.spark.config.{EffectiveConfig, PathQuery, SparkJobSettings}
import scholarchain.spark.pipeline.InputDigests
import scholarchain.spark.testkit.{Fixture, LocalSpark}

/** Phase 11 D-C4 (R-S2): no settings error message contains the rejected value in any form;
  * messages name the key (or list position) and the reason only. The sentinel is a fake secret
  * followed by a line feed and a forged log line, so a raw echo would both leak and forge.
  */
class SettingsValueHygieneSpec extends AnyFunSuite:
  private val root = LocalSpark.tempDir("settings-hygiene")
  private val written = Fixture.write(root.resolve("in"), root.resolve("out"))
  private val job = written.settings

  private val lf = new String(Character.toChars(0x0a))
  private val sentinel = "FAKESECRET-9f3a" + lf + "INFO forged log line"

  private def assertClean(errs: Vector[String]): Unit =
    errs.foreach { m =>
      assert(!m.contains("FAKESECRET"), m)
      assert(!m.contains("forged"), m)
      assert(!m.contains(lf), m)
    }

  test("metricVersion: key and reason present, value absent") {
    val errs = SparkJobSettings.validate(job.copy(metricVersion = sentinel)).left.toOption.get
    assert(errs.exists(m => m.contains("metricVersion") && m.contains("malformed")))
    assertClean(errs)
  }

  test("path query ID and endpoints: list position and reason present, value absent") {
    val qs = Vector(
      PathQuery(sentinel, "a", "b"),
      PathQuery("q-ok", sentinel.take(0), "b")
    )
    val errs = SparkJobSettings.validate(job.copy(pathQueries = qs)).left.toOption.get
    assert(errs.exists(m => m.contains("pathQueries[0].queryId") && m.contains("malformed")))
    assert(errs.exists(m => m.contains("pathQueries[1]") && m.contains("blank")))
    assertClean(errs)
  }

  test("bridge.algorithm: key and reason present, value absent") {
    val other = Fixture.coreConfig("2020-2021", 2)
    val cfg = ConfigValues(other.entries.updated(
      "bridge.algorithm",
      ConfigEntry(Some("FAKESECRET-9f3a-forged"), ConfigSource.Environment)
    ))
    val errs = EffectiveConfig.of(job, cfg).left.toOption.get
    assert(errs.exists(m => m.contains("bridge.algorithm") && m.contains("not implemented")))
    errs.foreach { m =>
      assert(!m.contains("FAKESECRET") && !m.contains("forged"), m)
    }
  }

  test("a malformed settings document does not echo its content") {
    val errs =
      SparkJobSettings.parse("{\"settingsVersion\": \"FAKESECRET-9f3a" + lf + "x").left.toOption.get
    assert(errs.nonEmpty)
    assertClean(errs)
  }

  private def jsonOf = upickle.default.writeJs(job).obj

  test("each required field missing is named, with no value") {
    val required =
      Vector("maxPathQueries", "maxInputFiles", "settingsVersion", "snapshot", "summaryTopK")
    required.foreach { k =>
      val doc = ujson.Obj.from(jsonOf.filterNot(_._1 == k))
      val errs = SparkJobSettings.parse(ujson.write(doc)).left.toOption.get
      assert(errs.exists(m => m.contains(k) && m.contains("missing")), (k, errs))
      assertClean(errs)
    }
  }

  test("a wrong-typed value names the key and does not echo the value") {
    val doc = ujson.Obj.from(jsonOf.updated("maxPathQueries", ujson.Str(sentinel)))
    val errs = SparkJobSettings.parse(ujson.write(doc)).left.toOption.get
    assert(errs.exists(_.contains("maxPathQueries")), errs)
    assertClean(errs)
    val nested = jsonOf.updated("pathQueries", ujson.Arr(ujson.Obj("queryId" -> ujson.Num(1))))
    val errs2 = SparkJobSettings.parse(ujson.write(ujson.Obj.from(nested))).left.toOption.get
    assert(errs2.nonEmpty)
    assertClean(errs2)
  }

  test("an unknown key with a sentinel name is not echoed") {
    val doc = ujson.Obj.from(jsonOf.updated(sentinel, ujson.Num(1)))
    val errs = SparkJobSettings.parse(ujson.write(doc)).left.toOption.get
    assert(errs.nonEmpty)
    assertClean(errs)
  }

  test("a missing configured input path is reported by input kind, not by path") {
    val missing = root.resolve("FAKESECRET-missing").toString
    val ex = intercept[IllegalArgumentException] {
      InputDigests.files(new Configuration(), missing, 1, "inputs.works")
    }
    assert(ex.getMessage.contains("inputs.works") && !ex.getMessage.contains("FAKESECRET"))
    val listed = intercept[IllegalArgumentException] {
      InputDigests.list(new Configuration(), Vector("works" -> missing), 5)
    }
    assert(listed.getMessage.contains("inputs.works") && !listed.getMessage.contains("FAKESECRET"))
  }
