package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.NeptuneFixtures.*

/** The reader of Spark's `load-manifests/neptune.json`. */
class NeptuneManifestSpec extends AnyFunSuite:

  private def valid: ujson.Obj =
    val r = neptuneRun()
    manifestJson(r.run, r.tables)

  private def parse(o: ujson.Obj) = NeptuneManifestReader.parse(ujson.write(o))

  private def problems(o: ujson.Obj): Vector[String] =
    parse(o) match
      case Left(StorageError.Invalid(_, ps)) => ps
      case other => fail(s"expected Invalid, got $other")

  test(
    "a valid manifest is read: header, scope, status, marker, run files and all sixteen tables"
  ) {
    val m = parse(valid).fold(e => fail(e.message), identity)
    assert(m.header.target == "neptune" && m.header.runScope == RunScope.Bounded)
    assert(
      m.header.runStatus == "COMPLETE" && m.header.loadable && m.header.requiresCompletionMarker
    )
    assert(m.header.completionMarker == "_RUN_SUCCESS")
    assert(m.tables.size == NeptuneTables.All.size && m.tables.size == 16)
    assert(m.loadedTables.size == 13)
    assert(m.notLoadedTables.map(_.spec.name).toSet == Set(
      "components/members",
      "communities/members"
    ))
    assert(m.table(NeptuneTables.Coauthor).exists(_.table.fromColumn.contains("researcherA")))
    assert(m.runFiles == NeptuneRunFiles("run/run-manifest.json", "run/run-metrics.json"))
    val support = m.coauthorSupport
    assert(support.table.path == "edges/coauthor_support" && support.table.role == "evidence")
    assert(support.table.idColumn.contains("edgeId") && support.table.label.isEmpty)
    assert(support.table.fromColumn.isEmpty && support.table.toColumn.isEmpty)
    assert(!m.loadedTables.exists(_.spec.isEvidence), "the evidence table is never loaded")
  }

  test("the table set is exactly Spark's neptune tables: labels, roles and columns are pinned") {
    val names = NeptuneTables.All.map(_.name).toSet
    assert(names.contains("edges/coauthor") && names.contains("edges/coauthor_support"))
    assert(NeptuneTables.All.filter(_.role == "evidence").map(_.name) == Vector(
      "edges/coauthor_support"
    ))
    assert(!NeptuneTables.CoauthorSupport.loaded && NeptuneTables.CoauthorSupport.isEvidence)
    assert(NeptuneTables.Coauthor.label.contains("COAUTHORED_WITH"))
    assert(NeptuneTables.Coauthor.fromColumn.contains("researcherA"))
    assert(NeptuneTables.Coauthor.toColumn.contains("researcherB"))
    assert(NeptuneTables.Authored.idColumn == "edgeId")
    assert(NeptuneTables.ResearcherMetrics.isNodeProperties)
  }

  private def mutate(f: ujson.Obj => Unit): Vector[String] =
    val o = valid
    f(o)
    problems(o)

  test("a manifest for another target, version, or with a different marker name is refused") {
    assert(mutate(_("target") = "s3").exists(_.contains("$.target")))
    assert(mutate(_("manifestVersion") =
      "spark-load-manifest-v1"
    ).exists(_.contains("manifestVersion")))
    assert(mutate(_("completionMarker") = "DONE").exists(_.contains("completionMarker")))
  }

  test("only the literal spark-load-manifest-v3 is read; v2 is refused with a printable message") {
    val v3 = valid
    v3("manifestVersion") = "spark-load-manifest-v3"
    assert(parse(v3).isRight)
    val v2 = valid
    v2("manifestVersion") = "spark-load-manifest-v2"
    val ps = problems(v2)
    assert(ps.exists(_.contains("manifestVersion")), ps.toString)
    val msg = StorageError.Invalid("x", ps).message
    assert(msg.contains("spark-load-manifest-v2") && msg.contains("spark-load-manifest-v3"), msg)
    assert(msg.forall(c => c >= 0x20 && c <= 0x7e), msg)
  }

  // ---- runFiles (D-26 item 4)

  test("neptune.json without runFiles, or without either entry, is refused") {
    assert(mutate(_.value.remove("runFiles")).exists(m =>
      m.contains("runFiles") && m.contains("missing")
    ))
    assert(mutate(_("runFiles").obj.remove("runManifest")).exists(m =>
      m.contains("runFiles.runManifest") && m.contains("missing")
    ))
    assert(mutate(_("runFiles").obj.remove("runMetrics")).exists(m =>
      m.contains("runFiles.runMetrics") && m.contains("missing")
    ))
    assert(mutate(_("runFiles") = ujson.Obj()).size >= 2)
    assert(mutate(_("runFiles") = ujson.Null).exists(_.contains("runFiles")))
    assert(mutate(_("runFiles") = "run/run-manifest.json").exists(_.contains("must be an object")))
  }

  test("runFiles entries must be non-blank strings, with no other key") {
    assert(mutate(_("runFiles")("runManifest") = 3).exists(_.contains("runManifest")))
    assert(mutate(_("runFiles")("runMetrics") = "  ").exists(_.contains("runMetrics")))
    assert(mutate(_("runFiles")("extra") = "x").exists(_.contains("unknown field")))
  }

  test("runFiles paths are checked like every manifest path: relative and inside the run dir") {
    List("../run-manifest.json", "/abs.json", "a//b.json", "a/./b.json", "a/../b.json").foreach {
      p =>
        assert(mutate(_("runFiles")("runManifest") = p).exists(_.contains("runFiles")), p)
        assert(mutate(_("runFiles")("runMetrics") = p).exists(_.contains("runFiles")), p)
    }
    val s3 = mutate(_("runFiles")("runMetrics") = "s3://other/x.json")
    assert(s3.exists(m => m.contains("runFiles") && m.contains("unsafe segment")), s3.toString)
    assert(s3.exists(_.contains("s3:")), "the message names the offending segment")
  }

  /** D-28 item 2 (m3 of the S3 review): a run file path must stay inside the run directory. Every
    * path below escapes it, or is not a plain relative path at all, and is refused for both run
    * files with a message that names the rule (an unsafe path segment) and is printable ASCII.
    */
  test("runFiles paths that could leave the run directory are refused, for both files") {
    val other = "run=run_v1_" + "e" * 64
    val escapes = Vector(
      // backslash separators
      "..\\x",
      "a\\b",
      "run\\run-manifest.json",
      // drive letters
      "C:/x",
      "C:\\x",
      "c:x",
      // URLs
      "file:///x",
      "s3a://bucket/x.json",
      "s3n://bucket/x.json",
      "s3://other/x.json",
      // a trailing slash, an empty or dot segment, lone . and ..
      "run/",
      "run/run-manifest.json/",
      "/",
      "",
      ".",
      "..",
      "a/.",
      "a/..",
      "./a",
      "../a",
      "a/../../b",
      // percent-encoded dots
      "%2e%2e/x",
      "%2E%2E/x",
      "a/%2e%2e/b",
      "..%2fx",
      // look-alike dots and separators
      "\u2024\u2024/x",
      "\u2025/x",
      "\uFF0E\uFF0E/x",
      "a\u2044b",
      "a\uFF0Fb",
      "\u202E../x",
      // another run's folder
      s"../$other/run/run-manifest.json",
      s"../$other/run/run-metrics.json",
      s"a/../../$other/run/run-manifest.json",
      "..",
      // control characters and whitespace
      "a\u0000b",
      "a\nb",
      " ",
      " run/x.json",
      "run/x.json "
    )
    escapes.foreach { p =>
      Vector("runManifest", "runMetrics").foreach { key =>
        val ps = mutate(o =>
          // two distinct files, so that only the path under test can be the problem
          o("runFiles") = ujson.Obj(
            "runManifest" -> (if key == "runManifest" then p else "run/ok-manifest.json"),
            "runMetrics" -> (if key == "runMetrics" then p else "run/ok-metrics.json")
          )
        )
        val shown = ujson.write(ujson.Str(p))
        if p.trim.isEmpty then
          // blank is "missing or not a non-blank string", still a refusal that names the field
          assert(ps.exists(_.contains(key)), s"$shown $key: $ps")
        else
          assert(
            ps.exists(m => m.contains("runFiles") && m.contains("unsafe segment")),
            s"$shown $key: $ps"
          )
        assert(
          StorageError.Invalid("neptune.json", ps).message.forall(c => c >= 0x20 && c <= 0x7e),
          s"$shown $key: the message is not printable ASCII"
        )
      }
    }
  }

  test("a safe path that merely looks like another run's folder stays under this run's root") {
    val other = "run=run_v1_" + "e" * 64
    val o = valid
    o("runFiles") =
      ujson.Obj("runManifest" -> s"$other/run/run-manifest.json", "runMetrics" -> "run/m.json")
    val m = parse(o).fold(e => fail(e.message), identity)
    val root =
      scholarchain.storage.s3.S3Location.parse("s3://bucket/curated/run=run_v1_" + "a" * 64)
        .fold(e => fail(e.message), identity)
    val ref = root.child(m.runFiles.runManifest).fold(e => fail(e.message), identity)
    assert(ref.uri.startsWith(root.uri + "/"), ref.uri)
    assert(ref.uri == root.uri + "/" + other + "/run/run-manifest.json")
  }

  test("runFiles may not name the same file, a table, the marker or a load manifest") {
    assert(mutate(o => o("runFiles")("runMetrics") = o("runFiles")("runManifest").str).exists(
      _.contains("same file")
    ))
    assert(mutate(_("runFiles")("runMetrics") = "nodes/researchers").exists(
      _.contains("a table or inside one")
    ))
    assert(mutate(_("runFiles")("runManifest") = "edges/coauthor/part-0.json").exists(
      _.contains("a table or inside one")
    ))
    assert(mutate(_("runFiles")("runManifest") = "_RUN_SUCCESS").exists(
      _.contains("completion marker")
    ))
    assert(mutate(_("runFiles")("runMetrics") = "load-manifests/s3.json").exists(
      _.contains("load-manifests")
    ))
  }

  test("runFiles are not pinned to Spark's current locations: the manifest is the contract") {
    val o = valid
    o("runFiles") = ujson.Obj("runManifest" -> "run/a.json", "runMetrics" -> "other/b.json")
    val m = parse(o).fold(e => fail(e.message), identity)
    assert(m.runFiles == NeptuneRunFiles("run/a.json", "other/b.json"))
  }

  // ---- edges/coauthor_support (D-26 item 4)

  test("neptune.json without the coauthor_support evidence table is refused") {
    val ps = mutate(o =>
      o("tables") = ujson.Arr.from(
        o("tables").arr.filterNot(_("name").str == "edges/coauthor_support")
      )
    )
    assert(
      ps.exists(m => m.contains("edges/coauthor_support") && m.contains("missing")),
      ps.toString
    )
  }

  test("the coauthor_support table must have role evidence, idColumn edgeId and null columns") {
    def edit(key: String, value: ujson.Value): Vector[String] = mutate { o =>
      o("tables").arr.find(_("name").str == "edges/coauthor_support").foreach(t =>
        t.obj(key) = value
      )
    }
    assert(edit("role", "edge").exists(_.contains("role")))
    assert(edit("role", "node-properties").exists(_.contains("role")))
    assert(edit("idColumn", "windowKey").exists(_.contains("idColumn")))
    assert(edit("idColumn", ujson.Null).exists(_.contains("idColumn")))
    assert(edit("label", "COAUTHORED_WITH").exists(_.contains("label")))
    assert(edit("fromColumn", "researcherA").exists(_.contains("fromColumn")))
    assert(edit("toColumn", "researcherB").exists(_.contains("toColumn")))
    assert(edit("path", "edges/support").exists(_.contains("path")))
  }

  test(
    "evidence is a role only the support table may have, and the table may not be listed twice"
  ) {
    // another table with role evidence is a role mismatch
    val other = mutate { o =>
      o("tables").arr.find(_("name").str == "edges/coauthor").foreach(t =>
        t.obj("role") = "evidence"
      )
    }
    assert(other.exists(_.contains("role")), other.toString)
    val dup = mutate { o =>
      val t = o("tables").arr.find(_("name").str == "edges/coauthor_support").get
      o("tables").arr.append(ujson.copy(t))
    }
    assert(dup.exists(_.contains("listed twice")))
  }

  test("a manifest may not waive the marker, and loadable must agree with runStatus") {
    assert(mutate(_("requiresCompletionMarker") = false).exists(_.contains("waive")))
    assert(mutate(_("loadable") = false).exists(_.contains("inconsistent")))
  }

  test("a malformed run scope or a missing scope sentence is refused") {
    assert(mutate(_("runScope") = "huge").exists(_.contains("runScope")))
    assert(mutate(_("runScopeRule") = "anything").exists(_.contains("runScopeRule")))
  }

  test("a missing, duplicated or unknown table is refused") {
    val missing = mutate(o =>
      o("tables") = ujson.Arr.from(o("tables").arr.filterNot(_("name").str == "edges/coauthor"))
    )
    assert(missing.exists(m => m.contains("edges/coauthor") && m.contains("missing")))
    val dup = mutate(o => o("tables").arr.append(o("tables")(0)))
    assert(dup.exists(_.contains("listed twice")))
    val unknown = mutate { o =>
      val t = ujson.copy(o("tables")(0))
      t("name") = "nodes/gadgets"
      t("path") = "nodes/gadgets"
      o("tables").arr.append(t)
    }
    assert(unknown.exists(_.contains("unknown table")))
  }

  test("a table with another label, role, id column or endpoint columns is refused") {
    def edit(table: String, key: String, value: ujson.Value): Vector[String] = mutate { o =>
      o("tables").arr.find(_("name").str == table).foreach(t => t.obj(key) = value)
    }
    assert(edit("edges/coauthor", "label", "AUTHORED").exists(_.contains("label")))
    assert(edit("nodes/researchers", "role", "edge").exists(_.contains("role")))
    assert(edit("nodes/works", "idColumn", "workId").exists(_.contains("idColumn")))
    assert(edit("edges/coauthor", "fromColumn", "fromId").exists(_.contains("fromColumn")))
    assert(edit("edges/coauthor", "toColumn", ujson.Null).exists(_.contains("toColumn")))
    assert(edit("nodes/works", "path", "nodes/other").exists(_.contains("path")))
    assert(edit("nodes/works", "format", "csv").exists(_.contains("parquet")))
  }

  test("an unknown top-level field, a non-string note, or a missing field is refused") {
    assert(mutate(_("extra") = "x").exists(_.contains("unknown field")))
    assert(mutate(_("note") = 3).exists(_.contains("$.note")))
    assert(mutate(_.value.remove("runStatus")).exists(_.contains("runStatus")))
    assert(mutate(_.value.remove("runScope")).exists(_.contains("runScope")))
  }

  test("text that is not a JSON object is refused") {
    assert(NeptuneManifestReader.parse("[1]").isLeft)
    assert(NeptuneManifestReader.parse("{not json").isLeft)
    assert(NeptuneManifestReader.parse("").isLeft)
  }

  test("every problem is reported together, and values from the manifest are shown escaped") {
    val ps = mutate { o =>
      o("target") = "s3"
      o("runId") = "run:v1:\u202Ebad"
      o("loadable") = false
    }
    assert(ps.size >= 3)
    val message = StorageError.Invalid("x", ps).message
    assert(message.forall(c => c >= 0x20 && c <= 0x7e), "the message is printable ASCII")
  }
