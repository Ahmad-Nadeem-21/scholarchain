package scholarchain.storage.neptune

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, CoauthorEdgeId, MentionId, ResearcherId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{CoauthorEdge, EdgeType, RecordKind}
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{GraphLoadLedger, RetryPolicy}
import scholarchain.storage.manifest.ManifestTable
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.s3.{KeyLayout, S3Location}

/** The Phase 15 load path for a run too large to hold: the streamed decode and write, the reduced
  * load scope (decision 8), and the load metrics. Everything is FIXTURE: the in-memory fakes and
  * synthetic rows, no AWS and no real data. It proves the structure (no table is ever materialised,
  * batches are bounded, the checks refuse, a rerun is idempotent), not a heap size or a Neptune
  * rate.
  */
class StreamedLoadSpec extends AnyFunSuite:

  private val Lazy = GraphLoadTuning.Default.copy(inventory = InventoryMode.Lazy)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)
  private def idOk[A](e: Either[String, A]): A = e.fold(m => fail(m), identity)

  private def loader(
      nr: NeptuneRun,
      target: GraphTarget,
      tuning: GraphLoadTuning,
      rows: GraphRowSource = null,
      layout: KeyLayout = Fixtures.layout()
  ) =
    new NeptuneRunLoader(
      nr.run.store,
      if rows == null then nr.rows else rows,
      target,
      layout,
      GraphLoadLedger.NoLedgerForTests,
      RetryPolicy.NoWait,
      tuning = tuning
    )

  private def load(nr: NeptuneRun, t: GraphTarget, tuning: GraphLoadTuning) =
    loader(nr, t, tuning).load(nr.run.outputRoot).result

  private def totalRows(nr: NeptuneRun): Int =
    nr.tables.filterNot(_._1 == "edges/coauthor_support").values.map(_.size).sum

  // ------------------------------------------------------------------ equivalence

  test("the streamed load writes the same graph as the in-memory load (FIXTURE)") {
    val nr = neptuneRun()
    val mem = new InMemoryGraphTarget()
    val str = new InMemoryGraphTarget()
    val a = ok(load(nr, mem, GraphLoadTuning.Default))
    val b = ok(load(nr, str, Lazy))
    assert(a.mode == LoadMode.InMemory && b.mode == LoadMode.Streamed)
    assert(ok(mem.inventory) == ok(str.inventory), "same IDs, labels, endpoints, property hashes")
    assert(mem.nodeCount == 12 && mem.edgeCount == 15)
    assert(b.windows == a.windows && b.rowCounts == a.rowCounts)
    assert(
      mem.currentPointer.toOption.flatten.map(_.windows) ==
        str.currentPointer.toOption.flatten.map(_.windows)
    )
    assert(b.pointerStep == PointerStep.Advanced && b.targetScope == GraphClaim.Claimed)
    assert(!b.deletionPlanComputed && b.deletionPlan.isEmpty && a.deletionPlanComputed)
  }

  test("auto streams exactly when the run has more rows than inMemoryRowLimit") {
    val nr = neptuneRun()
    val n = totalRows(nr).toLong
    val atLimit =
      ok(load(nr, new InMemoryGraphTarget(), GraphLoadTuning.Default.copy(inMemoryRowLimit = n)))
    val over = ok(load(
      nr,
      new InMemoryGraphTarget(),
      GraphLoadTuning.Default.copy(inMemoryRowLimit = n - 1)
    ))
    assert(atLimit.mode == LoadMode.InMemory && over.mode == LoadMode.Streamed)
  }

  test("inventory=full is refused for a run over the limit, before any call that could write") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    val tuning = GraphLoadTuning.Default.copy(inventory = InventoryMode.Full, inMemoryRowLimit = 1L)
    val e = load(nr, t, tuning).left.getOrElse(fail("expected a refusal"))
    assert(e.isInstanceOf[StorageError.InvalidArgument] && e.message.contains("inventory=full"))
    assert(t.writeCalls == 0 && t.readCalls == 0, "the graph was not touched")
  }

  test("an invalid tuning is refused before any read of the graph") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    val e = load(nr, t, Lazy.copy(recordsPerJob = 0)).left.getOrElse(fail("expected a refusal"))
    assert(e.message.contains(GraphLoadKeys.RecordsPerJob))
    assert(t.writeCalls == 0 && t.readCalls == 0)
  }

  // ------------------------------------------------------------------ batching

  test("the streamed batches are bounded by the smaller of recordsPerJob and the target limit") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget(GraphTargetLimits(5))
    val r = ok(load(nr, t, Lazy))
    assert(t.sizesOfBatches.forall(_ <= 5), t.sizesOfBatches.toString)
    assert(r.batches == t.upsertCalls && r.batches >= (12 + 15 + 4) / 5)
    // nodes before relationships: no relationship can reach a target that lacks its endpoint
    assert(t.nodeCount == 12 && t.edgeCount == 15)
    assert(ok(t.inventory) == ok {
      val m = new InMemoryGraphTarget(); load(nr, m, GraphLoadTuning.Default); m.inventory
    })
  }

  // ------------------------------------------------------------------ idempotency

  test("a streamed rerun writes nothing and moves no pointer") {
    val nr = neptuneRun()
    val t = new InMemoryGraphTarget()
    val first = ok(load(nr, t, Lazy))
    val changed = t.recordsChanged
    val pointerCalls = t.pointerCalls
    val again = ok(load(nr, t, Lazy))
    assert(t.recordsChanged == changed, "no record was created or replaced")
    assert(t.pointerCalls == pointerCalls, "no pointer call")
    assert(again.pointerStep == PointerStep.AlreadyCurrent)
    assert(again.pointer == first.pointer)
    assert(again.nodes.created == 0 && again.nodes.updated == 0 && again.edges.created == 0)
  }

  /** Fails one upsert call for good (not transient); every other call goes through. */
  private final class FailingUpsert(inner: InMemoryGraphTarget, failCall: Int) extends GraphTarget:
    var upserts = 0
    def limits: GraphTargetLimits = inner.limits
    def recordedScope = inner.recordedScope
    def claimScope(s: GraphScope) = inner.claimScope(s)
    def inventory = inner.inventory
    def currentPointer = inner.currentPointer
    def advancePointer(s: GraphScope, e: Option[RunPointer], n: RunPointer) =
      inner.advancePointer(s, e, n)
    def upsert(s: GraphScope, b: GraphWriteBatch) =
      upserts += 1
      if upserts == failCall then Left(StorageError.IntegrityFailure("the disk is full"))
      else inner.upsert(s, b)

  test("a rerun after a partial failure completes the graph and creates no duplicate") {
    val nr = neptuneRun()
    val inner = new InMemoryGraphTarget(GraphTargetLimits(5))
    val failing = new FailingUpsert(inner, failCall = 4)
    val first = loader(nr, failing, Lazy).load(nr.run.outputRoot).result
    assert(first.isLeft && inner.currentPointer == Right(None), "the pointer never moved")
    val partial = inner.nodeCount + inner.edgeCount
    assert(partial > 0 && partial < 27, s"some records were written before the failure: $partial")
    val second = ok(load(nr, inner, Lazy))
    assert(second.pointerStep == PointerStep.Advanced)
    assert(inner.nodeCount == 12 && inner.edgeCount == 15, "each ID once")
    val clean = new InMemoryGraphTarget(GraphTargetLimits(5))
    ok(load(nr, clean, GraphLoadTuning.Default))
    assert(ok(inner.inventory) == ok(clean.inventory))
  }

  // ------------------------------------------------------------------ large synthetic run

  private def grow(run: Fixtures.SparkRun, t: Tables, extra: Int): Tables =
    val add = mutable.Map.empty[String, mutable.ArrayBuffer[ujson.Obj]]
    def put(table: String, row: ujson.Obj) =
      add.getOrElseUpdate(table, mutable.ArrayBuffer.empty) += row
    (0 until extra).foreach { i =>
      val w = s"dblp:journals/sc/Syn$i"
      val m1 = idOk(MentionId.of(w, 1))
      val m2 = idOk(MentionId.of(w, 2))
      val r1 = idOk(ResearcherId.unlinked(IdentityPolicy, m1))
      val r2 = idOk(ResearcherId.unlinked(IdentityPolicy, m2))
      put("nodes/works", workRow(run, w, s"Synthetic work $i", 2012))
      put("nodes/author_mentions", mentionRow(m1, w, 1, s"Ann Syn$i", r1, 1))
      put("nodes/author_mentions", mentionRow(m2, w, 2, s"Bob Syn$i", r2, 1))
      put("nodes/researchers", researcherRow(run, r1, s"Ann Syn$i", Vector(m1), "NO_CANDIDATE"))
      put("nodes/researchers", researcherRow(run, r2, s"Bob Syn$i", Vector(m2), "NO_CANDIDATE"))
      Vector((r1, w, m1), (r2, w, m2)).foreach { (r, wk, m) =>
        put(
          "edges/authored",
          edgeRow(
            run,
            EdgeType.Authored,
            r,
            wk,
            Vector(m),
            Seq("matchOutcomes" -> ujson.Arr("ACCEPTED"), "maxConfidence" -> ujson.Num(0.9))
          )
        )
        put(
          "edges/resolves_to",
          edgeRow(
            run,
            EdgeType.ResolvesTo,
            m,
            r,
            Vector(m),
            Seq(
              "matchOutcome" -> ujson.Str("UNRESOLVED"),
              "resolutionStatus" -> ujson.Str("NO_CANDIDATE"),
              "confidence" -> ujson.Num(0.0)
            )
          )
        )
        put("metrics/researcher", metricsRow(run, r, seed = r))
      }
      put("edges/published_in", edgeRow(run, EdgeType.PublishedIn, w, Venue1, Vector(w)))
      put("edges/has_topic", edgeRow(run, EdgeType.HasTopic, w, Topic1, Vector(w)))
      put(
        "edges/coauthor",
        coauthorRow(run, r1, r2, Vector(w), count = 1, first = 2012, last = 2012)
      )
    }
    add.foldLeft(t)((acc, kv) => acc.updated(kv._1, acc(kv._1) ++ kv._2))

  /** Delivers rows only in chunks and fails the test if a whole table is ever asked for. */
  private final class StrictStreamSource(tables: Tables) extends GraphRowSource:
    val chunks = mutable.ArrayBuffer.empty[(String, Int)]
    var materialised = 0
    def rows(root: S3Location, table: ManifestTable): Either[StorageError, Vector[ujson.Obj]] =
      materialised += 1
      Left(StorageError.IntegrityFailure("rows() would materialise a whole table"))
    override def foreachChunk(root: S3Location, table: ManifestTable)(
        f: Vector[ujson.Obj] => Either[StorageError, Unit]
    ): Either[StorageError, Long] =
      val all = tables(table.name)
      all
        .grouped(GraphRowSource.DefaultChunkRows)
        .foldLeft[Either[StorageError, Unit]](Right(())) { (acc, c) =>
          chunks += (table.name -> c.size)
          acc.flatMap(_ => f(c))
        }
        .map(_ => all.size.toLong)

  test(
    "a large synthetic run is streamed in bounded chunks and batches, never materialised (FIXTURE)"
  ) {
    val extra = 3000
    val nr = neptuneRun(editWithRun = (run, t) => grow(run, t, extra))
    val strict = new StrictStreamSource(nr.tables)
    val t = new InMemoryGraphTarget(GraphTargetLimits(1000))
    val tuning = GraphLoadTuning.Default.copy(inMemoryRowLimit = 1000L)
    val r = ok(loader(nr, t, tuning, rows = strict).load(nr.run.outputRoot).result)
    assert(r.mode == LoadMode.Streamed)
    assert(strict.materialised == 0, "no table was ever read whole")
    assert(strict.chunks.map(_._2).max <= GraphRowSource.DefaultChunkRows)
    assert(
      strict.chunks.exists(_._2 == GraphRowSource.DefaultChunkRows),
      "the big tables were chunked"
    )
    assert(totalRows(nr) > 25000, totalRows(nr).toString)
    assert(
      t.nodeCount == 12 + 5 * extra && t.edgeCount == 15 + 7 * extra,
      s"${t.nodeCount}/${t.edgeCount}"
    )
    assert(
      t.sizesOfBatches.max <= 1000 && t.sizesOfBatches.size >= (t.nodeCount + t.edgeCount) / 1000
    )
    // two passes: every table is read once to validate and once to write
    assert(strict.chunks.count(_._1 == "nodes/works") == 2)
    val m = r.loadMetrics.get
    assert(m.mode == LoadMode.Streamed && !m.deletionPlanComputed)
    assert(m.labels.find(l => l.kind == "node" && l.label == "Work").exists(_.inRun == 2 + extra))
  }

  // ------------------------------------------------------------------ the checks refuse

  /** Serves `tables`, but from the second read of `victim` on it drops (or adds) a row. */
  private final class ChangingSource(tables: Tables, victim: String, add: Boolean)
      extends GraphRowSource:
    private val reads = mutable.Map.empty[String, Int]
    def rows(root: S3Location, table: ManifestTable) = Right(tables(table.name))
    override def foreachChunk(root: S3Location, table: ManifestTable)(
        f: Vector[ujson.Obj] => Either[StorageError, Unit]
    ): Either[StorageError, Long] =
      val n = reads.getOrElse(table.name, 0) + 1
      reads(table.name) = n
      val all = tables(table.name)
      val served =
        if table.name == victim && n >= 2 then (if add then all :+ all.head else all.dropRight(1))
        else all
      f(served).map(_ => served.size.toLong)

  Vector(false, true).foreach { add =>
    test(s"a table that ${
        if add then "gains" else "loses"
      } a row between the passes is refused before the pointer moves (FIXTURE)") {
      val nr = neptuneRun()
      val src = new ChangingSource(nr.tables, "nodes/works", add)
      val t = new InMemoryGraphTarget()
      val r = loader(nr, t, Lazy, rows = src).load(nr.run.outputRoot).result
      val e = r.left.getOrElse(fail("expected a refusal"))
      assert(
        e.isInstanceOf[StorageError.IntegrityFailure] && e.message.contains("nodes/works"),
        e.message
      )
      assert(t.currentPointer == Right(None), "the pointer never moved")
    }
  }

  private def refused(label: String, edit: Tables => Tables, expect: String*): Unit =
    test(s"the streamed checks refuse $label and write nothing (FIXTURE)") {
      val nr = neptuneRun(edit = edit)
      val streamed = new InMemoryGraphTarget()
      val memory = new InMemoryGraphTarget()
      val s = load(nr, streamed, Lazy)
      val m = load(nr, memory, GraphLoadTuning.Default)
      assert(s.isLeft && m.isLeft, s"streamed=$s memory=$m")
      val text = s.left.toOption.get.message
      expect.foreach(x => assert(text.contains(x), s"missing '$x' in: $text"))
      assert(s.left.toOption.get.getClass == m.left.toOption.get.getClass, "same kind of refusal")
      assert(streamed.writeCalls == 0 && streamed.nodeCount == 0 && streamed.edgeCount == 0)
    }

  private def row(t: Tables, table: String, i: Int)(edit: ujson.Obj => Unit): Tables =
    val rows = t(table)
    val copy = copyRow(rows(i))
    edit(copy)
    t.updated(table, rows.updated(i, copy))

  refused(
    "a node ID that appears twice",
    t => t.updated("nodes/works", t("nodes/works") :+ t("nodes/works").head),
    "appears more than once"
  )
  refused(
    "a relationship whose end is not a loaded node",
    t => row(t, "edges/published_in", 0)(_("toId") = "dblp-venue:journals/zzz"),
    "is not a loaded Venue node"
  )
  refused(
    "a mention with no RESOLVES_TO relationship",
    t => t.updated("edges/resolves_to", t("edges/resolves_to").filterNot(_("fromId").str == M12)),
    "has no RESOLVES_TO relationship"
  )
  refused(
    "researcher mentionIds that do not match the resolving mentions",
    t =>
      row(t, "nodes/researchers", 0) { o =>
        o("mentionIds") = ujson.Arr(M11)
        o("mentionCount") = 1
      },
    "mentionCount"
  )
  refused(
    "a COAUTHORED_WITH edge whose evidence work is not loaded",
    t =>
      row(t, "edges/coauthor", 0)(_("representativeWorkIds") =
        ujson.Arr("dblp:journals/sc/Missing99")
      ),
    "evidence work(s)"
  )
  refused(
    "a repeated (researcher, window) metrics row",
    t => t.updated("metrics/researcher", t("metrics/researcher") :+ t("metrics/researcher").head),
    "researcher metrics repeat"
  )

  // ------------------------------------------------------------------ reduced scope

  private def coauthorIn(
      run: Fixtures.SparkRun,
      a: String,
      b: String,
      works: Vector[String]
  ): ujson.Obj =
    val (x, y) = idOk(CanonicalOrder.pair(a, b))
    val id = idOk(CoauthorEdgeId.of(x, y, Window2, "graph-test-v1"))
    val o = WireCodec.toJson(
      CoauthorEdge(
        id,
        x,
        y,
        Window2,
        1L,
        2015,
        2016,
        works,
        "graph-test-v1",
        provenance(
          run.runId,
          Fixtures.Snapshot,
          RecordKind.CoauthorEdge.current,
          recordId = works.head
        )
      )
    ) match
      case o: ujson.Obj => o
      case other => fail(s"not an object: $other")
    o("windowKey") = Window2.key
    o

  /** The fixture with a second window and a mention from a source other than dblp (M22). */
  private def twoWindows(): NeptuneRun =
    neptuneRun(editWithRun =
      (run, t) =>
        val mentions = t("nodes/author_mentions").map { m =>
          if m("mentionId").str == M22 then
            val c = copyRow(m)
            c("mentionSource") = "openalex"
            c("provenance")("sourceDataset") = "openalex"
            c
          else m
        }
        t.updated("nodes/author_mentions", mentions)
          .updated(
            "metrics/researcher",
            t("metrics/researcher") ++ Vector(R1, R2, R3).map(r =>
              metricsRow(run, r, window = Window2)
            )
          )
          .updated("edges/coauthor", t("edges/coauthor") :+ coauthorIn(run, R2, R3, Vector(W2)))
    )

  private def windowProps(t: InMemoryGraphTarget, id: String, w: String) =
    t.node(id).get.properties.keys.filter(_.startsWith(s"m_${w.replace('-', '_')}_")).toVector

  Vector("in-memory" -> GraphLoadTuning.Default, "streamed" -> Lazy).foreach { (path, base) =>
    test(s"FULL scope writes everything, two windows, the openalex mention too ($path, FIXTURE)") {
      val nr = twoWindows()
      val t = new InMemoryGraphTarget()
      val r = ok(load(nr, t, base))
      assert(t.nodeCount == 12 && t.edgeCount == 16)
      assert(r.loadScope == LoadScope.Full && !r.loadMetrics.get.scope.isReduced)
      assert(r.windows == Vector("2010-2014", "2015-2019"))
      assert(t.currentPointer.toOption.flatten.get.windows == Vector("2010-2014", "2015-2019"))
      assert(windowProps(t, R1, "2010-2014").nonEmpty && windowProps(t, R1, "2015-2019").nonEmpty)
      assert(t.node(M22).isDefined)
    }

    test(
      s"REDUCED scope: latest window only, no non-dblp mention nor its RESOLVES_TO ($path, FIXTURE)"
    ) {
      val nr = twoWindows()
      val t = new InMemoryGraphTarget()
      val tuning = base.copy(scope = LoadScope(LoadScopeMode.Reduced, None))
      val r = ok(load(nr, t, tuning))
      assert(r.loadScope.isReduced && r.loadScope.describe == "reduced(window=latest)")
      assert(t.node(M22).isEmpty, "the openalex mention is not a node")
      assert(t.nodeCount == 11 && t.edgeCount == 13, s"${t.nodeCount}/${t.edgeCount}")
      assert(t.inventory.toOption.get.edges.values.count(_.edgeType == EdgeType.ResolvesTo) == 3)
      val coauthor =
        t.inventory.toOption.get.edges.values.filter(_.edgeType == EdgeType.CoauthoredWith)
      assert(coauthor.size == 1 && t.edge(t.inventory.toOption.get.edges.collectFirst {
        case (id, e) if e.edgeType == EdgeType.CoauthoredWith => id
      }.get).get.properties("window") == PropValue.Text("2015-2019"))
      assert(windowProps(t, R1, "2010-2014").isEmpty && windowProps(t, R1, "2015-2019").nonEmpty)
      assert(r.windows == Vector("2015-2019"))
      assert(t.currentPointer.toOption.flatten.get.windows == Vector("2015-2019"))
      // the reduction is visible in the evidence
      val m = r.loadMetrics.get
      assert(m.scope.isReduced && ujson.read(m.line)("scopeReduced").bool)
      assert(ujson.read(m.line)("loadScope").str == "reduced(window=latest)")
      assert(m.labels.find(l => l.label == "AuthorMention").exists(l =>
        l.inRun == 4 && l.skippedByScope == 1
      ))
      assert(m.labels.find(l => l.label == "RESOLVES_TO").exists(_.skippedByScope == 1))
      assert(m.labels.find(l => l.label == "COAUTHORED_WITH").exists(_.skippedByScope == 2))
    }

    test(s"REDUCED scope with a named window keeps that window ($path, FIXTURE)") {
      val nr = twoWindows()
      val t = new InMemoryGraphTarget()
      val r =
        ok(load(nr, t, base.copy(scope = LoadScope(LoadScopeMode.Reduced, Some("2010-2014")))))
      assert(t.nodeCount == 11 && t.edgeCount == 14, s"${t.nodeCount}/${t.edgeCount}")
      assert(windowProps(t, R1, "2015-2019").isEmpty && windowProps(t, R1, "2010-2014").nonEmpty)
      assert(
        r.windows == Vector("2010-2014") && r.loadScope.describe == "reduced(window=2010-2014)"
      )
    }

    test(
      s"REDUCED scope refuses a window the run does not have, before any write ($path, FIXTURE)"
    ) {
      val nr = twoWindows()
      val t = new InMemoryGraphTarget()
      val e = load(nr, t, base.copy(scope = LoadScope(LoadScopeMode.Reduced, Some("1990-1994"))))
        .left.getOrElse(fail("expected a refusal"))
      assert(e.isInstanceOf[StorageError.InvalidArgument] && e.message.contains("1990-1994"))
      assert(t.writeCalls == 0)
    }
  }

  test("a reduced load can be completed by a later full load of the same run (FIXTURE)") {
    val nr = twoWindows()
    val t = new InMemoryGraphTarget()
    ok(load(nr, t, Lazy.copy(scope = LoadScope(LoadScopeMode.Reduced, None))))
    assert(t.nodeCount == 11 && t.edgeCount == 13)
    val full = ok(load(nr, t, Lazy))
    assert(t.nodeCount == 12 && t.edgeCount == 16, "the rest is added, nothing is duplicated")
    assert(full.windows == Vector("2010-2014", "2015-2019"))
    val clean = new InMemoryGraphTarget()
    ok(load(nr, clean, Lazy))
    assert(ok(t.inventory) == ok(clean.inventory))
  }

  // ------------------------------------------------------------------ load metrics

  test("the load metrics count records per label and type, in the run and sent (FIXTURE)") {
    val nr = neptuneRun()
    val a = ok(load(nr, new InMemoryGraphTarget(), GraphLoadTuning.Default)).loadMetrics.get
    val b = ok(load(nr, new InMemoryGraphTarget(), Lazy)).loadMetrics.get
    Vector(a, b).foreach { m =>
      assert(m.runId == nr.run.runId && m.recordsPerJob == 100000 && m.parallelism == "MEDIUM")
      val nodes = m.labels.filter(_.kind == "node").map(l => l.label -> l.inRun).toMap
      assert(nodes == Map(
        "Researcher" -> 3L,
        "Work" -> 2L,
        "AuthorMention" -> 4L,
        "Venue" -> 1L,
        "Institution" -> 1L,
        "Topic" -> 1L
      ))
      val edges = m.labels.filter(_.kind == "relationship").map(l => l.label -> l.inRun).toMap
      assert(
        edges("AUTHORED") == 4L && edges("COAUTHORED_WITH") == 2L && edges("RESOLVES_TO") == 4L
      )
      assert(m.labels.forall(l => l.skippedByScope == 0L && l.sent >= l.inRun))
      assert(m.tableRows.toMap.get("nodes/works").contains(2L))
      val json = ujson.read(m.line)
      assert(json("event").str == "graph-load-metrics" && json("runId").str == nr.run.runId)
      assert(json("bulkLoadJobs")("count").num == 0, "the in-memory target starts no bulk-load job")
      assert(m.totalMillis >= 0 && m.validateMillis >= 0 && m.writeMillis >= 0)
      assert(
        !m.line.contains("arn:") && !m.line.contains("sc-test"),
        "no role or bucket in the record"
      )
    }
    assert(
      b.labels.filter(_.label == "Researcher").forall(l => l.sent > l.inRun),
      "partial records are sent"
    )
  }
