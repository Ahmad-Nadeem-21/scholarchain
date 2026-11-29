package scholarchain.rag.offline

import java.io.{
  BufferedReader,
  ByteArrayInputStream,
  ByteArrayOutputStream,
  PrintStream,
  StringReader
}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.parquet.example.data.simple.SimpleGroupFactory
import org.apache.parquet.hadoop.example.ExampleParquetWriter
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.apache.parquet.io.LocalOutputFile
import org.apache.parquet.schema.MessageTypeParser
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.offline.OfflineFx.*

/** The local Parquet run reader, the stdio protocol and the command line, end to end over a small
  * run directory written by parquet-mr into a temporary directory. No AWS client.
  */
class OfflineLocalRunSpec extends AnyFunSuite:
  private val P = "researcher-profile-v1"

  // ------------------------------------------------------------------ a local run directory

  private def parquet(file: Path, schemaText: String, rows: Seq[Map[String, Any]]): Unit =
    Files.createDirectories(file.getParent)
    val schema = MessageTypeParser.parseMessageType(schemaText)
    val factory = new SimpleGroupFactory(schema)
    val w = ExampleParquetWriter.builder(new LocalOutputFile(file)).withType(schema)
      .withCompressionCodec(CompressionCodecName.SNAPPY).build()
    try
      rows.foreach { r =>
        val g = factory.newGroup()
        r.foreach {
          case (k, v: String) => g.append(k, v)
          case (k, v: Long) => g.append(k, v)
          case (k, v) => throw new AssertionError(s"$k: unsupported $v")
        }
        w.write(g)
      }
    finally w.close()

  private val Part = "part-00000-00000000-0000-0000-0000-000000000000-c000.snappy.parquet"

  /** Writes the run of [[OfflineFx.graphRows]] as Spark would: one part file per table, the
    * windowed tables partitioned by `windowKey`.
    */
  private def writeRun(dir: Path, countOverride: Map[String, Long] = Map.empty): Unit =
    def table(name: String, schema: String, rows: Seq[Map[String, Any]]): Unit =
      parquet(dir.resolve(name).resolve(Part), schema, rows)
    def s(n: String) = s"optional binary $n (STRING);"
    table(
      "nodes/works",
      s"message m { ${s("canonicalWorkId")} optional int64 year; }",
      Seq("w1" -> 2016L, "w2" -> 2017L, "w3" -> 2020L, "w4" -> 2010L).map((w, y) =>
        Map("canonicalWorkId" -> w, "year" -> y)
      )
    )
    val authored = Seq(
      ("r1", "w1"),
      ("r2", "w1"),
      ("r1", "w2"),
      ("r3", "w2"),
      ("r2", "w3"),
      ("r4", "w3"),
      ("r5", "w4")
    )
    table(
      "edges/authored",
      s"message m { ${s("fromId")} ${s("toId")} }",
      authored.map((a, b) => Map("fromId" -> a, "toId" -> b))
    )
    table(
      "edges/has_topic",
      s"message m { ${s("fromId")} ${s("toId")} }",
      Seq(("w1", "T1"), ("w2", "T1"), ("w3", "T1"), ("w4", "T2")).map((a, b) =>
        Map("fromId" -> a, "toId" -> b)
      )
    )
    table(
      "edges/published_in",
      s"message m { ${s("fromId")} ${s("toId")} }",
      Seq(("w1", "V1"), ("w3", "V1")).map((a, b) => Map("fromId" -> a, "toId" -> b))
    )
    parquet(
      dir.resolve("edges/coauthor").resolve(s"windowKey=$W").resolve(Part),
      s"message m { ${s("researcherA")} ${s("researcherB")} optional int64 jointPublicationCount; }",
      Seq(("r1", "r2", 5L), ("r1", "r3", 2L), ("r2", "r4", 1L), ("r3", "r4", 4L)).map((a, b, n) =>
        Map("researcherA" -> a, "researcherB" -> b, "jointPublicationCount" -> n)
      )
    )
    Seq(W -> Seq(("r1", "c1"), ("r2", "c1")), W2 -> Seq(("r3", "c2"))).foreach { (w, rows) =>
      parquet(
        dir.resolve("metrics/researcher").resolve(s"windowKey=$w").resolve(Part),
        s"message m { ${s("researcherId")} ${s("communityId")} }",
        rows.map((r, c) => Map("researcherId" -> r, "communityId" -> c))
      )
    }
    def entry(name: String, rows: Long, parts: Vector[String]) =
      ujson.Obj(
        "name" -> name,
        "path" -> name,
        "format" -> "parquet",
        "rowCount" -> ujson.Num(countOverride.getOrElse(name, rows).toDouble),
        "partitionColumns" -> ujson.Arr.from(parts.map(ujson.Str(_))),
        "schemaVersion" -> "test",
        "role" -> "test"
      )
    val manifest = ujson.Obj(
      "runId" -> GraphRun,
      "tables" -> ujson.Arr(
        entry("nodes/works", 4, Vector.empty),
        entry("edges/authored", 7, Vector.empty),
        entry("edges/has_topic", 4, Vector.empty),
        entry("edges/published_in", 2, Vector.empty),
        entry("edges/coauthor", 4, Vector("windowKey")),
        entry("metrics/researcher", 3, Vector("windowKey"))
      )
    )
    Files.createDirectories(dir.resolve("load-manifests"))
    Files.writeString(dir.resolve("load-manifests/neptune.json"), ujson.write(manifest), UTF_8)

  private def tempRun(countOverride: Map[String, Long] = Map.empty): Path =
    val dir = Files.createTempDirectory("offline-run")
    writeRun(dir, countOverride)
    dir

  test("the Parquet reader gives the same graph as the in-memory rows") {
    val loaded = LocalGraphIndex.load(tempRun()).fold(m => fail(m), identity)
    val mem = graphRows()
    assert(loaded.runId == GraphRun)
    assert(loaded.coauthorsOf("r1", W) == mem.coauthorsOf("r1", W))
    assert(loaded.coauthorsOf("r4", W) == Vector(("r3", 4L), ("r2", 1L)))
    assert(loaded.communityOf("r1", W).contains("c1") && loaded.communityOf(
      "r3",
      W2
    ).contains("c2"))
    assert(loaded.researchersByWorks(loaded.worksOfTopic("T1"), W) == mem.researchersByWorks(
      mem.worksOfTopic("T1"),
      W
    ))
    assert(loaded.worksOfVenue("V1") == Set("w1", "w3"))
    // and the graph-only answers agree
    val q =
      query("q", "path_endpoints", "t", P, Some(W), "researcher" -> "r3", "researcher" -> "r2")
    assert(new GraphOnlyRetriever(loaded, keyIndex, 2).rank(
      q,
      10
    ) == new GraphOnlyRetriever(mem, keyIndex, 2).rank(q, 10))
  }

  test("a table whose rows differ from the manifest's count, or a missing table, is refused") {
    assert(LocalGraphIndex.load(
      tempRun(Map("edges/coauthor" -> 99L))
    ).left.exists(_.contains("edges/coauthor")))
    val dir = tempRun()
    val manifest = ujson.read(Files.readString(dir.resolve("load-manifests/neptune.json")))
    manifest("tables").arr.remove(0) // nodes/works
    Files.writeString(dir.resolve("load-manifests/neptune.json"), ujson.write(manifest), UTF_8)
    assert(LocalGraphIndex.load(dir).left.exists(_.contains("nodes/works")))
    assert(LocalGraphIndex.load(Files.createTempDirectory("empty-run")).isLeft)
  }

  // ------------------------------------------------------------------ protocol

  private def retriever(noAws: Boolean = false): OfflineRetriever =
    if noAws then
      new OfflineRetriever(
        settings,
        Some(new GraphOnlyRetriever(graphRows(), keyIndex, 2)),
        GraphRun,
        None,
        Vector.empty
      )
    else new Session().retriever

  private def request(op: String, extra: (String, ujson.Value)*): String =
    val o = ujson.Obj("op" -> op)
    extra.foreach((k, v) => o(k) = v)
    ujson.write(o)

  private val coauthorQuery = ujson.Obj(
    "query_id" -> "EQ-COAU-001",
    "type" -> "researcher_coauthors",
    "text" -> "Who has r1 co-authored papers with between 2015 and 2023?",
    "target_index" -> P,
    "filters" -> ujson.Obj("windowKey" -> W),
    "anchors" -> ujson.Arr(ujson.Obj("kind" -> "researcher", "id" -> "r1"))
  )

  private def ask(r: OfflineRetriever, lines: String*): Vector[ujson.Value] =
    val out = new ByteArrayOutputStream
    OfflineProtocol.serve(
      new BufferedReader(new StringReader(lines.mkString("\n") + "\n")),
      new PrintStream(out, true, UTF_8),
      r,
      settings.limits.maxRequestLineChars
    )
    new String(out.toByteArray, UTF_8).linesIterator.map(l => ujson.read(l)).toVector

  test("protocol: meta, retrieve in each mode, stats and quit, one response line per request") {
    val rs = ask(
      retriever(),
      request("meta"),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "graph-only", "k" -> 10),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "vector-only", "k" -> 10),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "rank-fusion", "k" -> 10),
      request("stats"),
      request("quit"),
      request("meta") // never answered: the session ended at quit
    )
    assert(rs.size == 6 && rs.forall(_("ok").bool))
    assert(rs(0)("meta")("anchors_used").bool && rs(0)("meta")("cloud").bool)
    assert(rs(0)("meta")("embedding")("model_id").str == model.modelId)
    val g = rs(1)("result")
    assert(g("ranked").arr.map(_("key").str) == Vector(key(2), key(3)))
    assert(g("embedding") == ujson.Null && g("aws_calls")("embedding").num == 0)
    assert(g("ranked").arr.head("score_kind").str == "graph-rank-reciprocal")
    val v = rs(2)("result")
    assert(v("embedding")("model_id").str == model.modelId && v("embedding")(
      "dimension"
    ).num == model.dimension)
    assert(v("aws_calls")("embedding").num == 1 && v("aws_calls")("query_vectors").num == 1)
    val f = rs(3)("result")
    assert(f("aws_calls")("embedding").num == 0, "the query embedding is shared with vector-only")
    // notes travel as a JSON object with the provenance
    val notes = f("notes")
    assert(notes("fusion")("version").str == "rrf-v1" && notes("graphRunId").str == GraphRun)
    assert(rs(4)("stats")("embeddingCacheHits").num == 1)
    assert(rs(5)("bye").bool)
  }

  test("protocol: a failure is an error response, never a dropped line; the session goes on") {
    val bad = ujson.Obj.from(coauthorQuery.value) // copy
    bad("anchors") = ujson.Str("nope")
    val rs = ask(
      retriever(noAws = true),
      "{not json",
      request("explode"),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "teleport", "k" -> 10),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "graph-only", "k" -> 0),
      request("retrieve", "query" -> bad, "mode" -> "graph-only", "k" -> 10),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "vector-only", "k" -> 10),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "graph-only", "k" -> 10)
    )
    assert(rs.size == 7)
    assert(rs.take(6).forall(r => !r("ok").bool && r("error").str.nonEmpty))
    assert(rs(5)("error").str.contains("no vector ports"))
    assert(rs(6)("ok").bool && rs(6)("result")("ranked").arr.size == 2)
  }

  test("protocol: a request line over the bound is refused and the next line is still read") {
    val long = "x" * (settings.limits.maxRequestLineChars + 10)
    val rs = ask(retriever(noAws = true), long, request("meta"))
    assert(
      rs.size == 2 && !rs(0)("ok").bool && rs(0)("error").str.contains("over") && rs(1)("ok").bool
    )
  }

  test("protocol: an abstention is a result with abstained=true and no items") {
    val q = ujson.Obj.from(coauthorQuery.value)
    q("type") = "free_form"
    val rs = ask(
      retriever(noAws = true),
      request("retrieve", "query" -> q, "mode" -> "graph-only", "k" -> 10)
    )
    assert(rs.head("ok").bool && rs.head("result")("abstained").bool && rs.head("result")(
      "ranked"
    ).arr.isEmpty)
  }

  // ------------------------------------------------------------------ command line

  test("arguments: exactly one of serve and dry-run, the required inputs, no duplicates") {
    val base = Seq("--graph-run-dir", "g", "--key-index", "k")
    assert(OfflineArgs.parse(Seq("--dry-run", "--queries", "q") ++ base ++ Seq("--no-aws")).isRight)
    assert(OfflineArgs.parse(Seq("--serve", "--vector-run-id", "run:v1:x") ++ base).isRight)
    assert(OfflineArgs.parse(Seq("--serve") ++ base).isLeft) // vector run or --no-aws
    assert(OfflineArgs.parse(Seq("--serve", "--no-aws", "--vector-run-id", "r") ++ base).isLeft)
    assert(OfflineArgs.parse(Seq("--serve", "--dry-run", "--no-aws") ++ base).isLeft)
    assert(OfflineArgs.parse(Seq("--dry-run", "--no-aws") ++ base).isLeft) // needs --queries
    assert(OfflineArgs.parse(Seq("--serve", "--no-aws", "--bogus") ++ base).isLeft)
    assert(OfflineArgs.parse(Seq("--serve", "--no-aws", "--k", "x") ++ base).isLeft)
    assert(OfflineArgs.parse(Seq("--serve", "--no-aws", "--serve") ++ base).isLeft)
    val modes = OfflineArgs.parse(Seq(
      "--dry-run",
      "--queries",
      "q",
      "--no-aws",
      "--modes",
      "fused,graph-only"
    ) ++ base)
    assert(modes.exists(_.modes == Vector(OfflineMode.Fused, OfflineMode.GraphOnly)))
    assert(OfflineArgs.parse(Seq(
      "--dry-run",
      "--queries",
      "q",
      "--no-aws",
      "--modes",
      "x"
    ) ++ base).isLeft)
  }

  private def writeInputs(): (Path, Path, Path) =
    val run = tempRun()
    val dir = Files.createTempDirectory("offline-in")
    val keyLines = docs.filter(_.run == Run).map(d =>
      ujson.write(
        ujson.Obj(
          "document_type" -> d.indexType.documentType,
          "entity_id" -> d.entity,
          "index_type" -> d.indexType.wire,
          "key" -> d.key,
          "text_hash" -> "sha256:x",
          "window_key" -> d.window.fold[ujson.Value](ujson.Null)(ujson.Str(_))
        )
      )
    )
    val keyFile = dir.resolve("key-index.jsonl")
    Files.writeString(keyFile, keyLines.mkString("\n") + "\n", UTF_8)
    val qFile = dir.resolve("queries.jsonl")
    Files.writeString(
      qFile,
      ujson.write(coauthorQuery) + "\n" + ujson.write(coauthorQuery).replace(
        "EQ-COAU-001",
        "EQ-COAU-002"
      ) + "\n",
      UTF_8
    )
    (run, keyFile, qFile)

  private def runMain(args: Seq[String], stdin: String = ""): (Int, String, String) =
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val code = OfflineRetrievalMain.run(
      args,
      new ByteArrayInputStream(stdin.getBytes(UTF_8)),
      new PrintStream(out, true, UTF_8),
      new PrintStream(err, true, UTF_8)
    )
    (code, new String(out.toByteArray, UTF_8), new String(err.toByteArray, UTF_8))

  test("dry run end to end: planned counts and a graph probe, no AWS client, exit 0") {
    val (run, keyFile, qFile) = writeInputs()
    val (code, out, err) = runMain(
      Seq(
        "--dry-run",
        "--graph-run-dir",
        run.toString,
        "--key-index",
        keyFile.toString,
        "--queries",
        qFile.toString
      )
    )
    assert(code == 0, err)
    val plan = ujson.read(out)
    assert(plan("awsCallsMadeByThisDryRun").num == 0 && plan("queries").num == 2)
    assert(plan("planned")("embeddingCalls").num == 1) // two queries, one distinct text
    assert(plan("planned")("queryVectorsCalls").num == 4)
    assert(plan("graphProbe")("researcher_coauthors")("answered").num == 2)
    assert(err.contains("no AWS call is made"))
    // a second dry run gives the same plan (deterministic)
    assert(runMain(Seq(
      "--dry-run",
      "--graph-run-dir",
      run.toString,
      "--key-index",
      keyFile.toString,
      "--queries",
      qFile.toString
    ))._2 == out)
  }

  test(
    "serve with --no-aws end to end over the Parquet run: graph-only answers, vector modes refuse"
  ) {
    val (run, keyFile, _) = writeInputs()
    val stdin = Seq(
      request("meta"),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "graph-only", "k" -> 10),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "rank-fusion", "k" -> 10),
      request("quit")
    ).mkString("\n") + "\n"
    val (code, out, _) = runMain(
      Seq("--serve", "--no-aws", "--graph-run-dir", run.toString, "--key-index", keyFile.toString),
      stdin
    )
    assert(code == 0)
    val lines = out.linesIterator.map(ujson.read(_)).toVector
    assert(lines.size == 4 && lines(0)("meta")("cloud").bool == false)
    assert(lines(1)("result")("ranked").arr.map(_("key").str) == Vector(key(2), key(3)))
    assert(!lines(2)("ok").bool && lines(2)("error").str.contains("no vector ports"))
  }

  test("bad inputs are exit code 2, bad arguments exit code 3") {
    val (_, keyFile, qFile) = writeInputs()
    assert(runMain(Seq(
      "--dry-run",
      "--graph-run-dir",
      "/no/such/dir",
      "--key-index",
      keyFile.toString,
      "--queries",
      qFile.toString
    ))._1 == 2)
    assert(runMain(Seq("--dry-run"))._1 == 3)
  }

  test(
    "a vector session with no ports fails clearly (exit 6); the factory is not needed for --no-aws"
  ) {
    val (run, keyFile, _) = writeInputs()
    val (code, _, err) = runMain(
      Seq(
        "--serve",
        "--vector-run-id",
        Run,
        "--graph-run-dir",
        run.toString,
        "--key-index",
        keyFile.toString
      ),
      request("quit") + "\n"
    )
    assert(code == 6 && err.contains("OfflineRetrievalServiceMain"))
  }

  test("the app serves vector modes over the ports a factory returns, and closes them") {
    val (run, keyFile, _) = writeInputs()
    val session = new Session
    var closed = false
    var seen: Option[PortsRequest] = None
    val factory: PortsFactory = req =>
      seen = Some(req)
      Right(OfflinePorts(
        Some(session.ports),
        layout.allIndexes.map(_.name),
        close = () => closed = true
      ))
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val stdin = Seq(
      request("retrieve", "query" -> coauthorQuery, "mode" -> "vector-only", "k" -> 10),
      request("retrieve", "query" -> coauthorQuery, "mode" -> "fused", "k" -> 10),
      request("quit")
    ).mkString("\n") + "\n"
    val code = OfflineRetrievalApp.run(
      Seq(
        "--serve",
        "--vector-run-id",
        Run,
        "--graph-run-dir",
        run.toString,
        "--key-index",
        keyFile.toString
      ),
      new ByteArrayInputStream(stdin.getBytes(UTF_8)),
      new PrintStream(out, true, UTF_8),
      new PrintStream(err, true, UTF_8),
      Some(factory)
    )
    assert(code == 0 && closed)
    assert(seen.exists(r => r.vectorRunId == Run && r.windows.contains(W)))
    val lines = new String(out.toByteArray, UTF_8).linesIterator.map(ujson.read(_)).toVector
    assert(lines(0)("ok").bool && lines(0)("result")("aws_calls")("query_vectors").num == 1)
    assert(!lines(1)("ok").bool && lines(1)("error").str.contains("FusedBundlePort"))
  }
