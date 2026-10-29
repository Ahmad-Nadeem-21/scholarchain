package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.RunId
import scholarchain.core.model.RunScope
import scholarchain.storage.manifest.*

class LoadManifestSpec extends AnyFunSuite:
  import Fixtures.*

  private val runId: String = RunId.of(runManifest())
  private val root: String = s"s3://$SparkBucket/outputs/run=${runId.replace(':', '_')}"

  private def base(): ujson.Obj = s3ManifestJson(runId, root)

  private def parse(m: ujson.Value): Either[StorageError, S3LoadManifest] =
    LoadManifestReader.parseS3(ujson.write(m))

  private def problems(m: ujson.Value): Vector[String] =
    parse(m) match
      case Left(StorageError.Invalid(_, ps)) => ps
      case Left(other) => fail(s"wrong error: $other")
      case Right(_) => fail("expected the manifest to be rejected")

  private def ok(m: ujson.Value): S3LoadManifest =
    parse(m).fold(e => fail(s"unexpected: ${e.message}"), identity)

  private val required = List(
    "manifestVersion",
    "target",
    "runId",
    "outputRoot",
    "tables",
    "runScope",
    "runScopeRule",
    "runStatus",
    "loadable",
    "completionMarker",
    "requiresCompletionMarker",
    "loadRule",
    "runFiles"
  )

  test("a manifest in the exact Spark shape parses into the typed header") {
    val m = ok(base())
    val h = m.header
    assert(h.manifestVersion == LoadManifests.Version)
    assert(h.target == "s3" && h.runId == runId && h.outputRoot == root)
    assert(h.runScope == RunScope.Bounded)
    assert(h.runStatus == "COMPLETE" && h.loadable && h.requiresCompletionMarker)
    assert(h.completionMarker == "_RUN_SUCCESS")
    assert(h.tables.map(_.name) == Vector("nodes/researchers", "edges/coauthor"))
    assert(h.tables.head.rowCount == 3L && h.tables.head.label.contains("Researcher"))
    assert(h.tables.head.fromColumn.isEmpty)
    assert(
      m.runManifestPath == "run/run-manifest.json" && m.runMetricsPath == "run/run-metrics.json"
    )
  }

  test("a full-scope manifest parses with RunScope.Full") {
    assert(ok(s3ManifestJson(runId, root, scope = "full")).header.runScope == RunScope.Full)
  }

  test("each required top-level field, when missing, is named in the rejection") {
    required.foreach { k =>
      val m = base()
      m.value.remove(k)
      val ps = problems(m)
      assert(ps.exists(_.contains(s"$$.$k")), s"missing $k not reported in: $ps")
    }
  }

  test("each required table field, when missing, is named in the rejection") {
    List(
      "name",
      "path",
      "format",
      "rowCount",
      "partitionColumns",
      "schemaVersion",
      "role",
      "label",
      "idColumn",
      "fromColumn",
      "toColumn"
    ).foreach { k =>
      val m = base()
      m("tables")(0).obj.remove(k)
      val ps = problems(m)
      assert(ps.exists(p => p.contains("tables") && p.contains(k)), s"missing $k not reported: $ps")
    }
  }

  test("all problems are reported together, not just the first") {
    val m = base()
    m.value.remove("runId")
    m.value.remove("runScope")
    m("loadable") = "yes"
    assert(problems(m).size >= 3)
  }

  test("wrong JSON types are rejected") {
    List(
      "loadable" -> ujson.Str("true"),
      "requiresCompletionMarker" -> ujson.Num(1),
      "tables" -> ujson.Str("none"),
      "runStatus" -> ujson.Num(1),
      "runId" -> ujson.Null,
      "runScope" -> ujson.Null,
      "runFiles" -> ujson.Arr()
    ).foreach { (k, v) =>
      val m = base()
      m(k) = v
      assert(problems(m).exists(_.contains(k)), s"$k = $v")
    }
  }

  test("table row counts must be non-negative whole numbers") {
    List(ujson.Num(-1), ujson.Num(1.5), ujson.Str("3"), ujson.Null).foreach { v =>
      val m = base()
      m("tables")(0)("rowCount") = v
      assert(problems(m).exists(_.contains("rowCount")), s"rowCount = $v")
    }
  }

  test("blank strings are rejected like missing ones") {
    val m = base()
    m("completionMarker") = "   "
    assert(problems(m).exists(_.contains("completionMarker")))
  }

  test("the manifest version must be exactly spark-load-manifest-v3") {
    assert(LoadManifests.Version == "spark-load-manifest-v3")
    val accepted = base()
    accepted("manifestVersion") = "spark-load-manifest-v3"
    assert(ok(accepted).header.manifestVersion == "spark-load-manifest-v3")
    List(
      "spark-load-manifest-v1",
      "spark-load-manifest-v2",
      "spark-load-manifest-v4",
      "Spark-Load-Manifest-V3"
    ).foreach { v =>
      val m = base()
      m("manifestVersion") = v
      assert(problems(m).exists(_.contains("manifestVersion")), v)
    }
  }

  test("a v2 manifest is refused with a clear, printable-ASCII message naming v3") {
    val m = base()
    m("manifestVersion") = "spark-load-manifest-v2"
    val msg = StorageError.Invalid("x", problems(m)).message
    assert(msg.contains("spark-load-manifest-v2") && msg.contains("spark-load-manifest-v3"), msg)
    assert(msg.forall(c => c >= 0x20 && c <= 0x7e), msg)
  }

  test("the target must be s3") {
    val m = base()
    m("target") = "neptune"
    assert(problems(m).exists(_.contains("$.target")))
  }

  test("runScope must be exactly bounded or full: no case folding, no trimming, no default") {
    List("Bounded", "FULL", " bounded", "bounded ", "both", "").foreach { v =>
      val m = base()
      m("runScope") = v
      assert(problems(m).exists(_.contains("runScope")), s"'$v'")
    }
  }

  test("the run-scope rule must contain the D-05 sentence verbatim") {
    val tweaks = List(
      "",
      "Refuse this run unless scopes match.",
      SparkRunScopeRule.replace("never part of", "sometimes part of"),
      SparkRunScopeRule.stripSuffix(".")
    )
    tweaks.foreach { rule =>
      val m = base()
      m("runScopeRule") = rule
      assert(problems(m).exists(_.contains("runScopeRule")), rule)
    }
    assert(SparkRunScopeRule.contains(LoadManifests.RunScopeSentence))
  }

  test("a manifest may not waive the completion marker or name a path as the marker") {
    val a = base()
    a("requiresCompletionMarker") = false
    assert(problems(a).exists(_.contains("requiresCompletionMarker")))
    List("a/b", "../x", "/_RUN_SUCCESS", ".").foreach { mk =>
      val m = base()
      m("completionMarker") = mk
      assert(problems(m).exists(_.contains("completionMarker")), mk)
    }
  }

  test("D-12 m2: the completion marker is pinned to _RUN_SUCCESS; any other name is refused") {
    assert(LoadManifests.CompletionMarker == "_RUN_SUCCESS")
    List("_SUCCESS", "SUCCESS", "_run_success", "_RUN_SUCCESS ", "run-manifest.json").foreach {
      mk =>
        val m = base()
        m("completionMarker") = mk
        val ps = problems(m)
        assert(ps.exists(p => p.contains("completionMarker") && p.contains("_RUN_SUCCESS")), mk)
    }
  }

  test("D-12 m2: the marker gate heads _RUN_SUCCESS only, never a manifest-supplied name") {
    val run = sparkRun(withMarker = false)
    // another object that exists in the output root and could be mistaken for a marker
    write(run.store, run.key("OTHER_MARKER"), "")
    val h =
      ok(s3ManifestJson(run.runId, run.outputRoot)).header.copy(completionMarker = "OTHER_MARKER")

    val rec = new RecordingStore(run.store)
    assert(LoadGate.checkMarker(h, rec).left.exists(_.isInstanceOf[StorageError.NotLoadable]))
    assert(rec.heads.map(_.key.split("/").last).toVector == Vector("_RUN_SUCCESS"))

    // and when _RUN_SUCCESS exists but the (tampered) header names an absent file, the gate passes
    val withMarker = sparkRun()
    val h2 =
      ok(s3ManifestJson(withMarker.runId, withMarker.outputRoot)).header.copy(completionMarker =
        "absent"
      )
    val rec2 = new RecordingStore(withMarker.store)
    assert(LoadGate.checkMarker(h2, rec2).isRight)
    assert(rec2.heads.map(_.key.split("/").last).toVector == Vector("_RUN_SUCCESS"))
  }

  test("loadable must agree with runStatus") {
    val a =
      s3ManifestJson(runId, root, status = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = true)
    assert(problems(a).exists(_.contains("loadable")))
    val b = s3ManifestJson(runId, root, status = "COMPLETE", loadable = false)
    assert(problems(b).exists(_.contains("loadable")))
  }

  test("a run ID that is not a core run ID is rejected") {
    List("run:v1:abc", "run:v2:" + "0" * 32, "RUN:v1:" + "0" * 32).foreach { id =>
      val m = base()
      m("runId") = id
      assert(problems(m).exists(_.contains("runId")), id)
    }
  }

  test("outputRoot must be an S3 location") {
    List("hdfs://nn/out", "/local/path", "file:///x").foreach { o =>
      val m = base()
      m("outputRoot") = o
      assert(problems(m).exists(_.contains("outputRoot")), o)
    }
  }

  test("unknown fields are drift, not silently dropped (top level, tables and runFiles)") {
    val a = base()
    a("snapshotId") = "2024-06-01"
    assert(problems(a).exists(_.contains("snapshotId")))
    val b = base()
    b("tables")(0)("extra") = 1
    assert(problems(b).exists(_.contains("extra")))
    val c = base()
    c("runFiles")("other") = "run/x.json"
    assert(problems(c).exists(_.contains("other")))
  }

  test("run file paths must be safe relative paths") {
    List("../run-manifest.json", "/abs.json", "a//b.json", "").foreach { p =>
      val m = base()
      m("runFiles")("runManifest") = p
      assert(problems(m).nonEmpty, p)
    }
  }

  test("table paths must be safe relative paths and the format parquet") {
    val a = base()
    a("tables")(0)("path") = "../escape"
    assert(problems(a).exists(_.contains("path")))
    val b = base()
    b("tables")(0)("format") = "csv"
    assert(problems(b).exists(_.contains("format")))
  }

  test("text that is not a JSON object is rejected with an Invalid error") {
    List("", "not json", "[]", "\"x\"", "null", "{").foreach { t =>
      assert(
        LoadManifestReader.parseS3(t).left.exists(_.isInstanceOf[StorageError.Invalid]),
        t
      )
    }
  }

  test("status gate: only COMPLETE and loadable passes") {
    val good = ok(base()).header
    assert(LoadGate.checkStatus(good).isRight)
    val failed = good.copy(runStatus = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = false)
    assert(LoadGate.checkStatus(failed).left.exists(_.isInstanceOf[StorageError.NotLoadable]))
    val notLoadable = good.copy(loadable = false)
    assert(LoadGate.checkStatus(notLoadable).left.exists(_.isInstanceOf[StorageError.NotLoadable]))
    val running = good.copy(runStatus = "RUNNING")
    assert(LoadGate.checkStatus(running).left.exists(_.isInstanceOf[StorageError.NotLoadable]))
  }

  test("scope gate: the manifest scope must equal the loader's scope") {
    val h = ok(base()).header
    assert(LoadGate.checkScope(h, layout(RunScope.Bounded)).isRight)
    LoadGate.checkScope(h, layout(RunScope.Full)) match
      case Left(StorageError.ScopeMismatch(_, expected, recorded)) =>
        assert(expected == "full" && recorded == "bounded")
      case other => fail(s"wrong result: $other")
  }

  test("marker gate: the completion marker must exist in the output root") {
    val withMarker = sparkRun()
    val h = ok(s3ManifestJson(withMarker.runId, withMarker.outputRoot)).header
    assert(LoadGate.checkMarker(h, withMarker.store).isRight)
    val without = sparkRun(withMarker = false)
    assert(
      LoadGate.checkMarker(h, without.store).left.exists(_.isInstanceOf[StorageError.NotLoadable])
    )
  }

  test("admit checks status, then scope, then marker, and stops at the first refusal") {
    val run = sparkRun(withMarker = false)
    val good = ok(s3ManifestJson(run.runId, run.outputRoot)).header
    // marker missing -> NotLoadable
    assert(LoadGate.admit(
      good,
      layout(),
      run.store
    ).left.exists(_.isInstanceOf[StorageError.NotLoadable]))
    // scope wrong AND marker missing -> the scope refusal comes first
    assert(LoadGate.admit(
      good,
      layout(RunScope.Full),
      run.store
    ).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    // status wrong -> status refusal first
    val bad = good.copy(runStatus = "RUNNING", loadable = false)
    assert(LoadGate.admit(
      bad,
      layout(RunScope.Full),
      run.store
    ).left.exists(_.isInstanceOf[StorageError.NotLoadable]))
  }
