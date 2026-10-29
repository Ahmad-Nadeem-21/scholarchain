package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.manifest.*
import scholarchain.storage.s3.*

/** D-12 m1: no error message can carry a control, bidirectional, format or other non-ASCII
  * character, whatever a manifest, a metrics file, a marker, an object name or a key contains. The
  * hostile characters are built with `Character.toChars`, so this source holds none of them.
  */
class MessageSafetySpec extends AnyFunSuite:
  import Fixtures.*

  private def cp(i: Int): String = new String(Character.toChars(i))

  /** Right-to-left override, NEL, BEL, NUL, LRM, ZWSP, LINE SEPARATOR, BOM, an emoji (surrogate
    * pair), a lone high surrogate, and the DEL character.
    */
  private val hostileChars: Vector[String] =
    Vector(0x202e, 0x0085, 0x0007, 0x0000, 0x200e, 0x200b, 0x2028, 0xfeff, 0x1f600, 0xd800, 0x7f)
      .map(cp)

  private def hostile(h: String): String = "a" + h + "b"

  private def printable(s: String): Boolean = s.forall(c => c >= 0x20 && c <= 0x7e)

  private def assertSafe(e: StorageError, h: String, ctx: String): Unit =
    val m = e.message
    assert(printable(m), s"$ctx: message holds a non-printable character: ${StorageError.ascii(m)}")
    assert(!m.contains(h) || printable(h), s"$ctx: the raw hostile text reached the message")

  private def assertSafeLeft[A](r: Either[StorageError, A], h: String, ctx: String): StorageError =
    r match
      case Left(e) => assertSafe(e, h, ctx); e
      case Right(a) => fail(s"$ctx: expected a refusal, got $a")

  private def copyWith(run: SparkRun, suffix: String, newText: String): InMemoryObjectStore =
    val s = sourceStore()
    run.store.keys(SparkBucket).foreach { k =>
      val body = run.store.get(ObjectRef(SparkBucket, k), 1 << 20).toOption.flatten.get.text
      write(s, ObjectRef(SparkBucket, k), if k.endsWith(suffix) then newText else body)
    }
    s

  test("manifest-derived values are escaped in every manifest problem") {
    hostileChars.foreach { h =>
      val v = hostile(h)
      List(
        "manifestVersion",
        "target",
        "runId",
        "runScope",
        "completionMarker",
        "runStatus"
      ).foreach {
        key =>
          val m = s3ManifestJson("run:v1:" + "0" * 32, "s3://sc-test-spark-out/outputs/run=x")
          m(key) = v
          val r = LoadManifestReader.parseS3(ujson.write(m))
          assertSafeLeft(r, h, key)
      }
      val tableFormat = s3ManifestJson("run:v1:" + "0" * 32, "s3://sc-test-spark-out/o/run=x")
      tableFormat("tables")(0)("format") = v
      assertSafeLeft(LoadManifestReader.parseS3(ujson.write(tableFormat)), h, "format")
      val tablePath = s3ManifestJson("run:v1:" + "0" * 32, "s3://sc-test-spark-out/o/run=x")
      tablePath("tables")(0)("path") = v
      assertSafeLeft(LoadManifestReader.parseS3(ujson.write(tablePath)), h, "table path")
      val unknown = s3ManifestJson("run:v1:" + "0" * 32, "s3://sc-test-spark-out/o/run=x")
      unknown(v) = 1
      assertSafeLeft(LoadManifestReader.parseS3(ujson.write(unknown)), h, "unknown key")
      val outputRoot = s3ManifestJson("run:v1:" + "0" * 32, v)
      assertSafeLeft(LoadManifestReader.parseS3(ujson.write(outputRoot)), h, "outputRoot")
      assertSafeLeft(LoadManifestReader.parseS3(v), h, "not json")
    }
  }

  test("a backslash and a quote in a manifest value are escaped, and the value is quoted") {
    val m = base()
    m("runScope") = "a\\b\"c"
    LoadManifestReader.parseS3(ujson.write(m)) match
      case Left(StorageError.Invalid(_, ps)) =>
        assert(ps.exists(_.contains("\"a\\\\b\\\"c\"")), ps.toString)
      case other => fail(s"wrong result: $other")
  }

  private def base(): ujson.Obj =
    s3ManifestJson("run:v1:" + "0" * 32, "s3://sc-test-spark-out/outputs/run=x")

  test("the status gate and the scope mismatch escape the manifest and metrics values") {
    val good = LoadManifestReader
      .parseS3(ujson.write(s3ManifestJson(sparkRun().runId, sparkRun().outputRoot)))
      .toOption
      .get
      .header
    hostileChars.foreach { h =>
      val v = hostile(h)
      assertSafeLeft(LoadGate.checkStatus(good.copy(runStatus = v)), h, "status")
      val e = assertSafeLeft(
        TargetScope.verifyOrClaim(
          seededTarget(
            s"""{"markerVersion":"s3-target-scope-v1","environment":"dev","runScope":"${jsonEscape(
                v
              )}"}"""
          ),
          layout(),
          StorageZone.Runs
        ),
        h,
        "marker runScope"
      )
      assert(e.isInstanceOf[StorageError.Invalid])
    }
  }

  private def jsonEscape(s: String): String = ujson.write(ujson.Str(s)).drop(1).dropRight(1)

  private def seededTarget(markerText: String): InMemoryObjectStore =
    val t = targetStore()
    val ref = layout().scopeMarker(StorageZone.Runs).toOption.get
    t.putIfAbsent(ref, markerText.getBytes(UTF_8), "application/json", Map.empty)
    t

  test("marker content is escaped: version, environment, scope, and text that is not JSON") {
    hostileChars.foreach { h =>
      val v = jsonEscape(hostile(h))
      List(
        s"""{"markerVersion":"$v","environment":"dev","runScope":"bounded"}""",
        s"""{"markerVersion":"s3-target-scope-v1","environment":"$v","runScope":"bounded"}""",
        s"""{"markerVersion":"s3-target-scope-v1","environment":"dev","runScope":"$v"}""",
        s"""{"markerVersion":"s3-target-scope-v1","environment":"dev","runScope":"bounded","$v":1}""",
        hostile(h)
      ).foreach { text =>
        val t = seededTarget(text)
        val before = t.writeCount
        val e = assertSafeLeft(
          TargetScope.verifyOrClaim(t, layout(), StorageZone.Runs),
          h,
          text
        )
        assert(e.isInstanceOf[StorageError.Invalid], text)
        assert(t.writeCount == before, "the marker is left untouched")
      }
    }
  }

  test("run metrics and run manifest content is escaped when the loader refuses it") {
    hostileChars.foreach { h =>
      val v = hostile(h)
      val run = sparkRun()
      val metricsCases = List(
        ujson.write(metricsJson(v, "bounded")),
        ujson.write(metricsJson(run.runId, v)),
        ujson.write(metricsJson(run.runId, "bounded", v)),
        ujson.write(metricsJson(run.runId, "bounded", snapshot = v)),
        v
      )
      metricsCases.foreach { text =>
        val s = copyWith(run, "run-metrics.json", text)
        val t = targetStore()
        assertSafeLeft(new S3RunLoader(s, t, layout()).load(run.outputRoot), h, text)
        assert(t.writeCount == 0)
      }
      val manifestCases = List(
        "{\"manifestVersion\":\"" + jsonEscape(v) + "\"}",
        v,
        "{\"" + jsonEscape(v) + "\":1}"
      )
      manifestCases.foreach { text =>
        val s = copyWith(run, "run-manifest.json", text)
        val t = targetStore()
        assertSafeLeft(new S3RunLoader(s, t, layout()).load(run.outputRoot), h, text)
        assert(t.writeCount == 0)
      }
    }
  }

  test("object names, locations and keys are escaped (outputRoot, run files, S3 locations)") {
    hostileChars.foreach { h =>
      val v = hostile(h)
      val run = sparkRun()
      val loader = new S3RunLoader(run.store, targetStore(), layout())
      assertSafeLeft(loader.load(s"s3://$SparkBucket/$v"), h, "outputRoot")
      assertSafeLeft(loader.load(v), h, "not a location")
      assertSafeLeft(loader.load(s"s3://$v/x"), h, "bucket")
      val moved = sparkRun(edit = m => m("runFiles")("runManifest") = v)
      assertSafeLeft(
        new S3RunLoader(moved.store, targetStore(), layout()).load(moved.outputRoot),
        h,
        "run file"
      )
      assertSafeLeft(S3Location.parse(s"s3://$SparkBucket/x").flatMap(_.child(v)), h, "child")
      assertSafeLeft(layout().runPrefix(StorageZone.Runs, v), h, "run ID")
      assertSafeLeft(layout().summaryText(v), h, "summary ID")
      assertSafeLeft(layout().raw(v, "2024-01-01", "x"), h, "dataset")
      assertSafeLeft(ObjectRef.of(v, "k"), h, "bucket name")
      val store = targetStore()
      // a key may hold non-ASCII text (control characters are refused); a conflict names it
      val ref = ObjectRef(ArtifactBucket, "k/" + v)
      store.putIfAbsent(ref, "1".getBytes(UTF_8), "application/json", Map.empty)
      assertSafeLeft(
        store.putIfAbsent(ref, "2".getBytes(UTF_8), "application/json", Map.empty),
        h,
        "put key"
      )
      store.putIfAbsent(
        ObjectRef(ArtifactBucket, v + "/1"),
        "1".getBytes(UTF_8),
        "application/json",
        Map.empty
      )
      store.putIfAbsent(
        ObjectRef(ArtifactBucket, v + "/2"),
        "2".getBytes(UTF_8),
        "application/json",
        Map.empty
      )
      assertSafeLeft(
        store.putIfAbsent(ObjectRef(ArtifactBucket, "k"), Array.emptyByteArray, v, Map.empty),
        h,
        "content type"
      )
      assertSafeLeft(
        store.putIfAbsent(
          ObjectRef(ArtifactBucket, "k"),
          Array.emptyByteArray,
          "application/json",
          Map(v -> "x", "sc-ok" -> v)
        ),
        h,
        "metadata"
      )
      assertSafeLeft(
        ObjectStoreOps.planDeletion(store, ArtifactBucket, v + "/", 1, _ => true),
        h,
        "plan prefix"
      )
    }
  }

  test("every StorageError case prints only printable ASCII, whatever its fields hold") {
    val h = cp(0x202e) + cp(0x0085) + cp(0x1f600)
    val errors: Vector[StorageError] = Vector(
      StorageError.InvalidArgument(h),
      StorageError.TooLarge(h, 1, 0),
      StorageError.ConflictingContent(h, h, h),
      StorageError.NotFound(h),
      StorageError.Invalid(h, Vector(h, h)),
      StorageError.NotLoadable(h),
      StorageError.ScopeMismatch(h, h, h),
      StorageError.TargetNotClaimed(h),
      StorageError.IntegrityFailure(h),
      StorageError.Transient(h),
      StorageError.StaleState(h, h, h)
    )
    errors.foreach(e => assertSafe(e, h, e.getClass.getSimpleName))
    // ascii is idempotent on already-escaped text and keeps ordinary text unchanged
    val once = StorageError.ascii(h)
    assert(StorageError.ascii(once) == once)
    assert(StorageError.ascii("plain text 123") == "plain text 123")
    assert(StorageError.ascii(null) == "null")
  }

  test("a scope mismatch keeps raw field values and shows them quoted") {
    val e = StorageError.ScopeMismatch("w", "bounded", "fu" + cp(0x202e) + "ll")
    assert(e.recorded.contains(cp(0x202e)), "the field itself is not altered")
    assert(e.message.contains("\"fu\\u202Ell\""), e.message)
  }
