package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{ContentHash, RunId}
import scholarchain.core.model.{RunScope, SchemaVersions, SourceType}
import scholarchain.storage.s3.*

/** The S3 run loader end to end against in-memory source and target stores. */
class S3RunLoaderSpec extends AnyFunSuite:
  import Fixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private def loader(run: SparkRun, target: InMemoryObjectStore, l: KeyLayout = layout()) =
    new S3RunLoader(run.store, target, l)

  private def record(target: InMemoryObjectStore, l: KeyLayout, runId: String): S3RunRecord =
    val ref = ok(l.runScoped(StorageZone.Runs, runId, "index/s3-run-record.json"))
    upickle.default.read[S3RunRecord](ok(target.get(ref, 1 << 20)).get.text)

  test(
    "a complete bounded run is registered: two run files and a load record, plus the scope marker"
  ) {
    val run = sparkRun()
    val target = targetStore()
    val l = layout()
    val report = ok(loader(run, target, l).load(run.outputRoot))
    assert(report.runId == run.runId)
    assert(report.targetScope == TargetScope.Result.Claimed)
    assert(report.unchanged.isEmpty)
    val prefix = ok(l.runPrefix(StorageZone.Runs, run.runId))
    assert(
      report.created.map(_.key).toSet == Set(
        prefix + "run/run-manifest.json",
        prefix + "run/run-metrics.json",
        prefix + "index/s3-run-record.json"
      )
    )
    assert(target.keys(ArtifactBucket).size == 4, "three objects plus the scope marker")
    assert(target.keys(CuratedBucket).isEmpty && target.keys(RawBucket).isEmpty)
  }

  test("stored run files are byte-identical to the source and carry run metadata") {
    val run = sparkRun()
    val target = targetStore()
    val l = layout()
    ok(loader(run, target, l).load(run.outputRoot))
    val rm = ok(target.get(
      ok(l.runScoped(StorageZone.Runs, run.runId, "run/run-manifest.json")),
      1 << 20
    )).get
    assert(rm.text == run.runManifestJson)
    assert(rm.head.contentHash == ContentHash.of(run.runManifestJson))
    assert(rm.head.userMetadata("sc-run-id") == run.runId)
    assert(rm.head.userMetadata("sc-run-scope") == "bounded")
    assert(rm.head.userMetadata("sc-environment") == "dev")
    assert(rm.head.userMetadata("sc-source-dataset") == "scholarchain")
    assert(rm.head.userMetadata("sc-source-record-id") == "run/run-manifest.json")
    assert(rm.head.userMetadata("sc-snapshot") == Snapshot)
    assert(rm.head.userMetadata("sc-source-uri") == run.key("run/run-manifest.json").uri)
  }

  test("the load record carries hashes, source references and provenance for every artifact") {
    val run = sparkRun()
    val target = targetStore()
    val l = layout()
    ok(loader(run, target, l).load(run.outputRoot))
    val rec = record(target, l, run.runId)
    assert(rec.recordVersion == S3RunRecord.Version && S3RunRecord.Version == "s3-run-record-v2")
    // D-12 n5: the record names the exact load manifest it was loaded from
    val manifestObj = ok(run.store.get(run.key("load-manifests/s3.json"), 1 << 20)).get
    assert(rec.loadManifestUri == run.key("load-manifests/s3.json").uri)
    assert(rec.loadManifestHash == ContentHash.of(manifestObj.text))
    assert(rec.inputSnapshots == RealInputSnapshots.sorted && rec.inputSnapshots.size == 8)
    assert(rec.runId == run.runId && rec.runScope == "bounded" && rec.environment == "dev")
    assert(rec.outputRoot == run.outputRoot && rec.runStatus == "COMPLETE")
    assert(rec.completionMarker == "_RUN_SUCCESS" && rec.snapshot == Snapshot)
    assert(rec.artifacts.size == 2 && rec.artifacts.map(_.key) == rec.artifacts.map(_.key).sorted)
    val byRecord = rec.artifacts.map(a => a.provenance.sourceRecordId -> a).toMap
    val rm = byRecord("run/run-manifest.json")
    assert(rm.contentHash == ContentHash.of(run.runManifestJson))
    assert(rm.provenance.contentHash.contains(rm.contentHash))
    assert(rm.sizeBytes == run.runManifestJson.getBytes(UTF_8).length.toLong)
    assert(rm.sourceUri == run.key("run/run-manifest.json").uri)
    assert(rm.provenance.sourceDataset == SourceType.Scholarchain)
    assert(rm.provenance.snapshot == Snapshot && rm.provenance.runId == run.runId)
    assert(rm.provenance.schemaVersion == SchemaVersions.RunManifest)
    assert(rm.provenance.policyVersion.contains("graph-test-v1"))
    val mt = byRecord("run/run-metrics.json")
    assert(mt.contentHash == ContentHash.of(run.runMetricsJson))
    assert(mt.provenance.schemaVersion == "spark-run-metrics-v1")
    assert(mt.provenance.runId == run.runId && mt.provenance.snapshot == Snapshot)
    // tables are pointers into the Spark output, with row counts
    assert(rec.tables.map(_.name) == Vector("edges/coauthor", "nodes/researchers"))
    assert(
      rec.tables.head.sourceUri == s"${run.outputRoot}/edges/coauthor" && rec.tables.head.rowCount == 2L
    )
    // every provenance field is non-blank and the run ID is valid
    rec.artifacts.foreach { a =>
      assert(RunId.isValid(a.provenance.runId))
      assert(a.provenance.sourceRecordId.nonEmpty && a.provenance.snapshot.nonEmpty)
    }
  }

  test("idempotent reload: the same run again writes nothing and reports everything unchanged") {
    val run = sparkRun()
    val target = targetStore()
    val ld = loader(run, target)
    val first = ok(ld.load(run.outputRoot))
    val writes = target.writeCount
    val second = ok(ld.load(run.outputRoot))
    assert(target.writeCount == writes)
    assert(second.created.isEmpty)
    assert(second.unchanged.toSet == first.created.toSet)
    assert(second.targetScope == TargetScope.Result.Verified)
  }

  test("a reload is byte-identical: the record has no timestamp or other run-varying content") {
    val run = sparkRun()
    val a = targetStore()
    val b = targetStore()
    ok(loader(run, a).load(run.outputRoot))
    ok(loader(run, b).load(run.outputRoot))
    val l = layout()
    val ref = ok(l.runScoped(StorageZone.Runs, run.runId, "index/s3-run-record.json"))
    assert(ok(a.get(ref, 1 << 20)).get.text == ok(b.get(ref, 1 << 20)).get.text)
  }

  test("a run file whose source content changed after the first load is refused, not replaced") {
    val run = sparkRun()
    val target = targetStore()
    ok(loader(run, target).load(run.outputRoot))
    // a second source run with the same ID but different metrics bytes (same keys, new content)
    val changed = sparkRun()
    val alteredJson = metricsJson(run.runId, "bounded")
    alteredJson("counters") = ujson.Obj("works" -> 99)
    val altered = ujson.write(alteredJson, indent = 2) + "\n"
    val fresh = sourceStore()
    changed.store.keys(SparkBucket).foreach { k =>
      val body = ok(changed.store.get(ObjectRef(SparkBucket, k), 1 << 20)).get.text
      val text = if k.endsWith("run/run-metrics.json") then altered else body
      write(fresh, ObjectRef(SparkBucket, k), text)
    }
    val before = target.writeCount
    err(new S3RunLoader(fresh, target, layout()).load(run.outputRoot)) match
      case c: StorageError.ConflictingContent => assert(c.uri.endsWith("run/run-metrics.json"))
      case other => fail(s"wrong error: $other")
    assert(target.writeCount == before)
  }

  test("a bounded manifest is refused by a full-scope loader, with nothing written anywhere") {
    val run = sparkRun(scope = "bounded")
    val target = targetStore()
    err(loader(run, target, layout(RunScope.Full)).load(run.outputRoot)) match
      case StorageError.ScopeMismatch(_, expected, recorded) =>
        assert(expected == "full" && recorded == "bounded")
      case other => fail(s"wrong error: $other")
    assert(target.writeCount == 0, "not even the scope marker may be written")
  }

  test("a full manifest is refused by a bounded-scope loader") {
    val run = sparkRun(scope = "full")
    val target = targetStore()
    assert(loader(
      run,
      target,
      layout(RunScope.Bounded)
    ).load(run.outputRoot).left.exists(_.isInstanceOf[StorageError.ScopeMismatch]))
    assert(target.writeCount == 0)
  }

  test("a target already claimed by the other scope refuses the run and is left untouched") {
    val target = targetStore()
    val boundedRun = sparkRun(scope = "bounded")
    ok(loader(boundedRun, target, layout(RunScope.Bounded)).load(boundedRun.outputRoot))
    val writes = target.writeCount
    // a full run, loaded by a full-scope loader, into the same (bounded) target
    val fullRun = sparkRun(scope = "full", attempt = 2)
    err(new S3RunLoader(
      fullRun.store,
      target,
      layout(RunScope.Full)
    ).load(fullRun.outputRoot)) match
      case StorageError.ScopeMismatch(where, expected, recorded) =>
        assert(expected == "full" && recorded == "bounded" && where.contains("scope.json"))
      case other => fail(s"wrong error: $other")
    assert(target.writeCount == writes)
  }

  test("a run that is not COMPLETE and loadable is refused before any write") {
    val run = sparkRun(status = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = false)
    val target = targetStore()
    assert(loader(
      run,
      target
    ).load(run.outputRoot).left.exists(_.isInstanceOf[StorageError.NotLoadable]))
    assert(target.writeCount == 0)
  }

  test("a COMPLETE run without the completion marker is refused before any write") {
    val run = sparkRun(withMarker = false)
    val target = targetStore()
    err(loader(run, target).load(run.outputRoot)) match
      case StorageError.NotLoadable(reason) => assert(reason.contains("_RUN_SUCCESS"))
      case other => fail(s"wrong error: $other")
    assert(target.writeCount == 0)
  }

  test("a manifest that waives the marker or lacks a field is refused as Invalid") {
    val waived = sparkRun(edit = m => m("requiresCompletionMarker") = false)
    assert(loader(
      waived,
      targetStore()
    ).load(waived.outputRoot).left.exists(_.isInstanceOf[StorageError.Invalid]))
    val missing = sparkRun(edit = m => m.value.remove("runScope"))
    val t = targetStore()
    assert(loader(
      missing,
      t
    ).load(missing.outputRoot).left.exists(_.isInstanceOf[StorageError.Invalid]))
    assert(t.writeCount == 0)
  }

  test("a missing manifest or run file is NotFound") {
    val none = sparkRun()
    val bare = sourceStore()
    assert(new S3RunLoader(
      bare,
      targetStore(),
      layout()
    ).load(none.outputRoot).left.exists(_.isInstanceOf[StorageError.NotFound]))
    val run = sparkRun()
    val noMetrics = sourceStore()
    run.store.keys(SparkBucket).filterNot(_.endsWith("run-metrics.json")).foreach { k =>
      write(
        noMetrics,
        ObjectRef(SparkBucket, k),
        ok(run.store.get(ObjectRef(SparkBucket, k), 1 << 20)).get.text
      )
    }
    val t = targetStore()
    assert(new S3RunLoader(
      noMetrics,
      t,
      layout()
    ).load(run.outputRoot).left.exists(_.isInstanceOf[StorageError.NotFound]))
    assert(t.writeCount == 0)
  }

  test("a manifest that names a different run ID than its directory is refused") {
    val a = sparkRun()
    val other = RunId.of(runManifest(attempt = 7))
    val moved = sparkRun(edit = m => m("runId") = other)
    // the manifest says run `other`, but sits in the directory of run `a`/`moved`
    assert(loader(
      moved,
      targetStore()
    ).load(moved.outputRoot).left.exists(_.isInstanceOf[StorageError.IntegrityFailure]))
    assert(a.runId != other)
  }

  test("a manifest whose outputRoot differs from where it was read is refused") {
    val run = sparkRun(edit = m => m("outputRoot") = s"s3://$SparkBucket/elsewhere/run=x")
    assert(loader(
      run,
      targetStore()
    ).load(run.outputRoot).left.exists(_.isInstanceOf[StorageError.IntegrityFailure]))
  }

  test("a run manifest whose derived run ID is not the manifest's run ID is refused") {
    val run = sparkRun()
    val tampered = sourceStore()
    run.store.keys(SparkBucket).foreach { k =>
      val body = ok(run.store.get(ObjectRef(SparkBucket, k), 1 << 20)).get.text
      val text = if k.endsWith("run/run-manifest.json") then
        body.replace("\"attempt\": 1", "\"attempt\": 2")
      else body
      write(tampered, ObjectRef(SparkBucket, k), text)
    }
    val t = targetStore()
    assert(new S3RunLoader(
      tampered,
      t,
      layout()
    ).load(run.outputRoot).left.exists(_.isInstanceOf[StorageError.IntegrityFailure]))
    assert(t.writeCount == 0)
  }

  test("a run manifest that fails core validation (or is not JSON) is Invalid") {
    val run = sparkRun()
    val broken = sourceStore()
    run.store.keys(SparkBucket).foreach { k =>
      val body = ok(run.store.get(ObjectRef(SparkBucket, k), 1 << 20)).get.text
      write(
        broken,
        ObjectRef(SparkBucket, k),
        if k.endsWith("run/run-manifest.json") then "{\"manifestVersion\":\"x\"}" else body
      )
    }
    val t = targetStore()
    assert(new S3RunLoader(
      broken,
      t,
      layout()
    ).load(run.outputRoot).left.exists(_.isInstanceOf[StorageError.Invalid]))
    assert(t.writeCount == 0)
  }

  test("run metrics that name another scope, run or status are refused before any write") {
    val cases = List(
      ujson.write(metricsJson("run:v1:" + "0" * 32, "bounded")),
      ujson.write(metricsJson(RunId.of(runManifest()), "full")),
      ujson.write(metricsJson(
        RunId.of(runManifest()),
        "bounded",
        "COMPLETED_WITH_INVARIANT_FAILURES"
      )),
      "[]",
      "{\"runId\":1}"
    )
    cases.foreach { bad =>
      val run = sparkRun()
      val s = sourceStore()
      run.store.keys(SparkBucket).foreach { k =>
        val body = ok(run.store.get(ObjectRef(SparkBucket, k), 1 << 20)).get.text
        write(s, ObjectRef(SparkBucket, k), if k.endsWith("run-metrics.json") then bad else body)
      }
      val t = targetStore()
      assert(new S3RunLoader(s, t, layout()).load(run.outputRoot).isLeft, bad)
      assert(t.writeCount == 0, bad)
    }
  }

  test("an output root that is not an S3 location is refused") {
    val run = sparkRun()
    assert(loader(
      run,
      targetStore()
    ).load("hdfs://nn/out").left.exists(_.isInstanceOf[StorageError.InvalidArgument]))
  }

  test("D-05: runScope appears only in run-scoped keys and the marker; snapshot in no key") {
    val run = sparkRun()
    val target = targetStore()
    ok(loader(run, target).load(run.outputRoot))
    val keys = target.keys(ArtifactBucket)
    val (marker, scoped) = keys.partition(_.startsWith("scholarchain-target/"))
    assert(marker == Vector("scholarchain-target/env=dev/scope.json"))
    assert(scoped.nonEmpty && scoped.forall(_.contains("/scope=bounded/run=run_v1_")))
    assert(keys.forall(!_.contains(Snapshot)))
  }

  test("two scopes load into separate targets without interfering (same run ID)") {
    val bounded = sparkRun(scope = "bounded")
    val full = sparkRun(scope = "full")
    assert(bounded.runId == full.runId, "the fixture reuses one run ID to show path separation")
    val tb = targetStore()
    val tf = targetStore()
    ok(loader(bounded, tb, layout(RunScope.Bounded)).load(bounded.outputRoot))
    ok(new S3RunLoader(full.store, tf, layout(RunScope.Full)).load(full.outputRoot))
    assert(tb.keys(ArtifactBucket).exists(_.contains("scope=bounded")))
    assert(tf.keys(ArtifactBucket).exists(_.contains("scope=full")))
    assert(!tb.keys(ArtifactBucket).exists(_.contains("scope=full")))
  }

  test("a transient source fault is reported as Transient and writes nothing") {
    val run = sparkRun()
    val target = targetStore()
    run.store.injectTransientFaults(1)
    val e = err(loader(run, target).load(run.outputRoot))
    assert(e.transient)
    assert(target.writeCount == 0)
    assert(ok(loader(run, target).load(run.outputRoot)).created.nonEmpty)
  }

  /** A copy of the run's source store in which the object ending in `suffix` has new content. */
  private def copyWith(run: SparkRun, suffix: String, newText: String): InMemoryObjectStore =
    val s = sourceStore()
    run.store.keys(SparkBucket).foreach { k =>
      val body = ok(run.store.get(ObjectRef(SparkBucket, k), 1 << 20)).get.text
      write(s, ObjectRef(SparkBucket, k), if k.endsWith(suffix) then newText else body)
    }
    s

  test("D-12 m2: a manifest naming another existing root object as its marker is refused") {
    val run = sparkRun(withMarker = false, edit = m => m("completionMarker") = "OTHER_MARKER")
    write(run.store, run.key("OTHER_MARKER"), "")
    val target = targetStore()
    err(loader(run, target).load(run.outputRoot)) match
      case StorageError.Invalid(_, ps) =>
        assert(ps.exists(p => p.contains("completionMarker") && p.contains("_RUN_SUCCESS")))
      case other => fail(s"wrong error: $other")
    assert(target.writeCount == 0)
  }

  test("D-12 m2: the loader heads _RUN_SUCCESS in the output root and no other marker name") {
    val run = sparkRun()
    val source = new RecordingStore(run.store)
    val target = targetStore()
    ok(new S3RunLoader(source, target, layout()).load(run.outputRoot))
    assert(source.heads.map(_.key.split("/").last).toVector == Vector("_RUN_SUCCESS"))
  }

  test(
    "D-12 n1: a partial failure keeps the earlier objects; a rerun reports them Unchanged and deletes nothing"
  ) {
    val run = sparkRun()
    val inner = targetStore()
    val l = layout()
    val recordRef = ok(l.runScoped(StorageZone.Runs, run.runId, "index/s3-run-record.json"))
    val foreign = "{\"foreign\":true}\n".getBytes(UTF_8)
    ok(inner.putIfAbsent(recordRef, foreign, "application/json", Map.empty))
    val prefix = ok(l.runPrefix(StorageZone.Runs, run.runId))
    val files = Set(prefix + "run/run-manifest.json", prefix + "run/run-metrics.json")

    val first = new RecordingStore(inner)
    err(new S3RunLoader(run.store, first, l).load(run.outputRoot)) match
      case c: StorageError.ConflictingContent => assert(c.uri == recordRef.uri)
      case other => fail(s"wrong error: $other")
    assert(
      first.puts.collect { case (r, Right(_: PutOutcome.Created)) => r.key }.toSet ==
        files + "scholarchain-target/env=dev/scope.json",
      "the scope marker and the two run files were written before the record conflicted"
    )
    val afterFirst = inner.keys(ArtifactBucket)
    assert(files.subsetOf(afterFirst.toSet) && afterFirst.contains(recordRef.key))
    assert(ok(inner.get(recordRef, 1 << 20)).get.bytes.sameElements(foreign), "not replaced")

    val second = new RecordingStore(inner)
    val writes = inner.writeCount
    err(new S3RunLoader(run.store, second, l).load(run.outputRoot)) match
      case _: StorageError.ConflictingContent => ()
      case other => fail(s"wrong error: $other")
    val byKey = second.puts.map((r, o) => r.key -> o).toMap
    files.foreach(k => assert(byKey(k).exists(_.isInstanceOf[PutOutcome.Unchanged]), k))
    assert(byKey(recordRef.key).isLeft)
    assert(inner.writeCount == writes, "the rerun wrote nothing")
    assert(inner.keys(ArtifactBucket) == afterFirst, "nothing was added and nothing was deleted")
  }

  test("D-12 n2: the run-directory name is checked on its own (correct run ID, wrong directory)") {
    val run = sparkRun(dirName = Some("run=elsewhere"))
    assert(RunId.isValid(run.runId) && run.outputRoot.endsWith("/run=elsewhere"))
    val target = targetStore()
    err(loader(run, target).load(run.outputRoot)) match
      case e: StorageError.IntegrityFailure =>
        assert(e.message.contains("does not end in the run directory"))
        assert(e.message.contains("run=" + run.runId.replace(':', '_')))
      case other => fail(s"wrong error: $other")
    assert(target.writeCount == 0)
  }

  test("D-12 Q2: a metrics snapshot label that is not a plain label is refused with zero writes") {
    val bad = List(
      "a b",
      "2024-06-01\n",
      "é",
      "a+b",
      "-x",
      "x" * 65,
      new String(Character.toChars(0x663)),
      new String(Character.toChars(0x202e)) + "2024",
      "a/b"
    )
    bad.foreach { label =>
      val run = sparkRun()
      val s = copyWith(
        run,
        "run-metrics.json",
        ujson.write(metricsJson(run.runId, "bounded", snapshot = label))
      )
      val t = targetStore()
      err(new S3RunLoader(s, t, layout()).load(run.outputRoot)) match
        case StorageError.Invalid(_, ps) =>
          assert(ps.exists(_.contains("snapshot label")), s"${ps.mkString("; ")}")
        case other => fail(s"wrong error for a bad label: $other")
      assert(t.writeCount == 0, "not even the scope marker may be written")
      assert(t.keys(ArtifactBucket).isEmpty)
    }
  }

  test("D-13: a real-shape manifest (all 8 <label>#<kind> inputs) loads; strings kept verbatim") {
    assert(RealInputSnapshots.size == 8 && RealInputSnapshots.contains("2024-06-01#works"))
    assert(RealInputSnapshots.contains("2024-06-01#oversize-teams"))
    val run = sparkRun()
    val target = targetStore()
    val l = layout()
    ok(loader(run, target, l).load(run.outputRoot))
    val rec = record(target, l, run.runId)
    assert(rec.inputSnapshots == RealInputSnapshots.sorted)
    assert(rec.snapshot == Snapshot, "the run's own label stays plain")
    assert(target.keys(ArtifactBucket).forall(k => !k.contains("#") && !k.contains("2024-0")))
  }

  private def ch(cp: Int): String = new String(Character.toChars(cp))

  test("D-13: input snapshots that are not Spark's <label>#<kind> are refused with zero writes") {
    val bad = List(
      "a+b#works", // set label: the former accepted shape, now the defect
      "2024-06-01", // missing '#'
      "2024-06-01#", // empty kind
      "#works", // empty label
      "2024-06-01#bogus", // unknown kind
      "2024-06-01#Works", // wrong-case kind
      "2024-06-01#WORKS",
      "2024-06-01#works#teams", // two separators
      "bad label#works",
      "é#works",
      "2024-06-01#wörks",
      "2024-06-01#works\n",
      s"2024-06-01${ch(0x663)}#works",
      s"${ch(0x202e)}2024#works",
      s"2024-06-01#works${ch(0x0)}",
      s"2024-06-01#${ch(0x1f600)}"
    )
    bad.foreach { s =>
      val run = sparkRun(inputSnapshots = Vector(s))
      val t = targetStore()
      err(loader(run, t).load(run.outputRoot)) match
        case StorageError.Invalid(_, ps) =>
          assert(ps.nonEmpty && ps.forall(_.startsWith("inputs: ")), ps.mkString("; "))
          assert(
            ps.forall(_.forall(c => c >= 0x20 && c < 0x7f)),
            s"messages must be printable ASCII: ${ps.mkString("; ")}"
          )
        case other => fail(s"wrong error for ${s.map(_.toInt)}: $other")
      assert(t.writeCount == 0, "not even the scope marker may be written")
      assert(t.keys(ArtifactBucket).isEmpty)
    }
  }

  test("D-15 n2: an escaped input-snapshot message is appended once, not escaped again") {
    val run = sparkRun(inputSnapshots = Vector("é#works"))
    val t = targetStore()
    err(loader(run, t).load(run.outputRoot)) match
      case StorageError.Invalid(_, ps) =>
        val all = ps.mkString("; ")
        assert(all.forall(c => c >= 0x20 && c < 0x7f), all)
        assert(!all.contains("\\\\"), s"double escaping: $all")
        assert(all.split(java.util.regex.Pattern.quote("\\u00e9"), -1).length - 1 <= 1, all)
      case other => fail(s"wrong error: $other")
  }

  test("D-13: one bad input among valid ones refuses the whole run") {
    val run = sparkRun(inputSnapshots = RealInputSnapshots :+ "a+b#works")
    val t = targetStore()
    assert(err(loader(run, t).load(run.outputRoot)).isInstanceOf[StorageError.Invalid])
    assert(t.writeCount == 0)
  }

  test("D-13: input labels must equal the metrics snapshot label (Spark derives both from one)") {
    val run = sparkRun(metricsSnapshot = "2024-07-01")
    val t = targetStore()
    err(loader(run, t).load(run.outputRoot)) match
      case StorageError.Invalid(_, ps) =>
        assert(ps.exists(_.contains("does not carry the run snapshot label")), ps.mkString("; "))
      case other => fail(s"wrong error: $other")
    assert(t.writeCount == 0)
  }
