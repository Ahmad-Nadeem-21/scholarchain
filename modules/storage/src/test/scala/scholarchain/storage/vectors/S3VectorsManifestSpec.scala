package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.RunScope
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.vectors.VectorFixtures.*

/** S4a: the reader of Spark's `load-manifests/s3vectors.json` (`spark-load-manifest-v3`). */
class S3VectorsManifestSpec extends AnyFunSuite:

  private def valid: ujson.Obj =
    val r = Fixtures.sparkRun()
    manifestJson(r, rowCount = 5)

  private def parse(o: ujson.Obj) = S3VectorsManifestReader.parse(ujson.write(o))

  private def problems(o: ujson.Obj): Vector[String] =
    parse(o) match
      case Left(StorageError.Invalid(_, ps)) => ps
      case other => fail(s"expected Invalid, got $other")

  private def mutate(f: ujson.Obj => Unit): Vector[String] =
    val o = valid
    f(o)
    problems(o)

  test("a valid manifest is read: header, scope, snapshot, key contract and the one table") {
    val m = parse(valid).fold(e => fail(e.message), identity)
    assert(m.header.target == "s3vectors" && m.header.runScope == RunScope.Bounded)
    assert(m.header.runStatus == "COMPLETE" && m.header.loadable)
    assert(m.header.completionMarker == "_RUN_SUCCESS")
    assert(m.snapshotId == Fixtures.Snapshot && m.summaryFormatVersion == FormatVersion)
    assert(m.summaries.path == "semantic/summaries" && m.summaries.rowCount == 5L)
    assert(m.summaries.idColumn.contains("summaryId") && m.summaries.role == "document")
    assert(m.keyBoundMetadataColumns == Vector("documentType", "entityId", "windowKey"))
    assert(
      m.overwrittenMetadataColumns ==
        Vector("runId", "snapshotId", "sourceVersion", "metricVersion", "evidenceIds")
    )
    assert(m.metadataColumns == m.keyBoundMetadataColumns ++ m.overwrittenMetadataColumns)
  }

  test("the full scope is read too") {
    val r = Fixtures.sparkRun(scope = "full")
    val m = parse(manifestJson(r, 5, scope = "full")).fold(e => fail(e.message), identity)
    assert(m.header.runScope == RunScope.Full)
  }

  test("a missing or invalid runScope is refused (D-05)") {
    assert(mutate(_.value.remove("runScope")).exists(m =>
      m.contains("runScope") && m.contains("missing")
    ))
    assert(mutate(_("runScope") = "everything").exists(_.contains("runScope")))
    assert(mutate(_("runScope") = "").exists(_.contains("runScope")))
    assert(mutate(_("runScope") = 1).exists(_.contains("runScope")))
    assert(mutate(_.value.remove("runScopeRule")).exists(_.contains("runScopeRule")))
  }

  test("only spark-load-manifest-v3 for target s3vectors is read") {
    assert(mutate(_("manifestVersion") =
      "spark-load-manifest-v2"
    ).exists(_.contains("manifestVersion")))
    assert(mutate(_("target") = "s3").exists(_.contains("$.target")))
    assert(mutate(_("completionMarker") = "DONE").exists(_.contains("completionMarker")))
    assert(mutate(_("requiresCompletionMarker") =
      false
    ).exists(_.contains("requiresCompletionMarker")))
  }

  test("an unknown top-level field is refused, including an environment and runFiles") {
    assert(mutate(_("extra") = "x").exists(m => m.contains("extra") && m.contains("unknown field")))
    assert(
      mutate(_("environment") =
        "dev"
      ).exists(m => m.contains("environment") && m.contains("unknown")),
      "the environment comes from the loader's deployment, never from a manifest"
    )
    assert(mutate(_("runFiles") = ujson.Obj()).exists(_.contains("unknown field")))
  }

  test("every pinned key must be present") {
    List(
      "snapshotId",
      "snapshotIdRule",
      "keyColumn",
      "keyFormula",
      "summaryFormatVersion",
      "textColumn",
      "textHashColumn",
      "metadataColumns",
      "keyBoundMetadataColumns",
      "overwrittenMetadataColumns",
      "metadataRule",
      "embeddingModel",
      "note",
      "tables"
    ).foreach { k =>
      val ps = mutate(_.value.remove(k))
      assert(ps.exists(p => p.contains(k) && p.contains("missing")), s"$k: $ps")
    }
  }

  test("the key contract is pinned: key column, formula, text and text-hash columns") {
    assert(mutate(_("keyColumn") = "chunkId").exists(_.contains("keyColumn")))
    assert(mutate(_("keyFormula") = "sha256(text)").exists(_.contains("keyFormula")))
    assert(mutate(_("textColumn") = "body").exists(_.contains("textColumn")))
    assert(mutate(_("textHashColumn") = "hash").exists(_.contains("textHashColumn")))
  }

  test("summaryFormatVersion must be a version token") {
    assert(mutate(_("summaryFormatVersion") =
      "has space"
    ).exists(_.contains("summaryFormatVersion")))
    assert(mutate(_("summaryFormatVersion") = "").exists(_.contains("summaryFormatVersion")))
    assert(mutate(_("summaryFormatVersion") = "UPPER").exists(_.contains("summaryFormatVersion")))
    val v2 = valid
    v2("summaryFormatVersion") = "spark-summary-format-v2"
    assert(parse(v2).exists(_.summaryFormatVersion == "spark-summary-format-v2"))
  }

  test(
    "snapshotId is provenance: it must be a plain core SnapshotLabel, never a set or free text"
  ) {
    List("a+b", "has space", "", "x" * 65, "-lead", "../x", "snap/shot").foreach { s =>
      assert(mutate(_("snapshotId") = s).exists(_.contains("snapshotId")), s)
    }
    assert(mutate(_("snapshotId") = ujson.Null).exists(_.contains("snapshotId")))
    assert(mutate(_("snapshotIdRule") = "it is the key").exists(_.contains("snapshotIdRule")))
    val ok = valid
    ok("snapshotId") = "2024-06-01"
    assert(parse(ok).isRight)
  }

  test("overwrittenMetadataColumns must include runId, snapshotId and sourceVersion (D-04 m1)") {
    Vector("runId", "snapshotId", "sourceVersion").foreach { c =>
      val o = valid
      val keep = o("overwrittenMetadataColumns").arr.map(_.str).filterNot(_ == c)
      o("overwrittenMetadataColumns") = ujson.Arr.from(keep.map(ujson.Str(_)))
      o("metadataColumns") =
        ujson.Arr.from((S3VectorsManifestReader.KeyBoundColumns ++ keep).map(ujson.Str(_)))
      val ps = problems(o)
      assert(ps.exists(p => p.contains("overwrittenMetadataColumns") && p.contains(c)), s"$c: $ps")
    }
    assert(
      mutate(_("overwrittenMetadataColumns") = ujson.Arr()).count(_.contains("must include")) == 3
    )
  }

  test("an overwritten column the loader does not know, or a duplicate, is refused") {
    val o = valid
    o("overwrittenMetadataColumns").arr.append("shinyNewColumn")
    o("metadataColumns").arr.append("shinyNewColumn")
    assert(problems(o).exists(p => p.contains("unknown column") && p.contains("shinyNewColumn")))
    val d = valid
    d("overwrittenMetadataColumns").arr.append("runId")
    d("metadataColumns").arr.append("runId")
    assert(problems(d).exists(_.contains("duplicate")))
  }

  test("metadataColumns must be keyBoundMetadataColumns ++ overwrittenMetadataColumns") {
    val dropped = valid
    dropped("metadataColumns") = ujson.Arr("documentType", "entityId", "windowKey", "runId")
    assert(problems(dropped).exists(_.contains("metadataColumns")))
    val reordered = valid
    val cols = reordered("metadataColumns").arr.map(_.str).reverse
    reordered("metadataColumns") = ujson.Arr.from(cols.map(ujson.Str(_)))
    assert(problems(reordered).exists(_.contains("metadataColumns")))
    assert(mutate(_("metadataColumns") = ujson.Arr()).exists(_.contains("metadataColumns")))
  }

  test("keyBoundMetadataColumns are pinned to documentType, entityId, windowKey") {
    val o = valid
    o("keyBoundMetadataColumns") = ujson.Arr("documentType", "entityId")
    assert(problems(o).exists(_.contains("keyBoundMetadataColumns")))
    assert(mutate(_("keyBoundMetadataColumns") =
      ujson.Arr()
    ).exists(_.contains("keyBoundMetadataColumns")))
  }

  test("the metadata rule must still say that an existing key is never skipped") {
    assert(mutate(_("metadataRule") = "skip if the key exists").exists(_.contains("metadataRule")))
  }

  test("the manifest names no embedding model: it must be null") {
    assert(mutate(_("embeddingModel") = "some-model").exists(m =>
      m.contains("embeddingModel") && m.contains("null")
    ))
  }

  test("the table set is exactly semantic/summaries, with the pinned role, id column and schema") {
    def table(f: ujson.Obj => Unit): Vector[String] =
      mutate(o => f(o("tables").arr.head.asInstanceOf[ujson.Obj]))
    assert(table(_("role") = "node").exists(_.contains("role")))
    assert(table(_("idColumn") = "id").exists(_.contains("idColumn")))
    assert(table(_("label") = "Researcher").exists(_.contains("label")))
    assert(table(_("fromColumn") = "a").exists(_.contains("fromColumn")))
    assert(table(_("toColumn") = "b").exists(_.contains("toColumn")))
    assert(table(_("schemaVersion") =
      "spark-semantic-summary-v1"
    ).exists(_.contains("schemaVersion")))
    assert(table(_("partitionColumns") =
      ujson.Arr("windowKey")
    ).exists(_.contains("partitionColumns")))
    assert(table(_("format") = "csv").exists(_.contains("format")))
    assert(table(_("name") = "semantic/other").exists(_.contains("name")))
    assert(table(_("rowCount") = -1).exists(_.contains("rowCount")))
    assert(table(_("surprise") = 1).exists(_.contains("unknown field")))
  }

  test("a second table, or no table, is refused") {
    assert(
      mutate(o => o("tables").arr.append(tableJson(1))).exists(_.contains("exactly one table"))
    )
    assert(mutate(_("tables") = ujson.Arr()).exists(_.contains("exactly one table")))
  }

  test("a table path is confined to the run directory: no .., no absolute path, no other run") {
    List(
      "../semantic/summaries",
      "../run=run_v1_other/semantic/summaries",
      "/semantic/summaries",
      "semantic//summaries",
      "semantic/./summaries",
      "semantic/../semantic/summaries",
      "s3://other/semantic/summaries",
      "semantic/summaries/",
      "C:/x",
      "semantic\\summaries"
    ).foreach { p =>
      val ps = mutate(o => o("tables").arr.head.obj("path") = p)
      assert(ps.exists(_.contains("path")), s"$p: $ps")
    }
  }

  test("a v3 manifest read twice gives the same value (deterministic)") {
    val a = parse(valid)
    val b = parse(valid)
    assert(a == b && a.isRight)
  }

  test("messages are printable ASCII even for hostile values") {
    val ps = mutate { o =>
      o("keyColumn") = "bad\u202Ecolumn\u0000"
      o("snapshotId") = "sn\u0007ap"
      o("surprise\u202E") = 1
    }
    val msg = StorageError.Invalid("x", ps).message
    assert(msg.nonEmpty && msg.forall(c => c >= 0x20 && c <= 0x7e), msg)
  }
