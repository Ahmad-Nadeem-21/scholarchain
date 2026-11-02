package scholarchain.storage.neptune.read

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, CoauthorEdgeId, MentionId, ResearcherId}
import scholarchain.core.model.YearWindow
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.{NeptuneFixtures, ReadOnlyGraphConnection}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ReadFixtures.*

/** `coauthors-page-v1` (P-5, Phase 10): the keyset page chain, the opaque cursor, and the limits.
  */
class CoauthorsPageSpec extends AnyFunSuite:

  private val Win = NeptuneFixtures.Window
  private val Policy = "graph-test-v1"

  private lazy val fixture = loaded()

  private def ok[A](e: Either[StorageError, A]): A = e.fold(x => fail(x.message), identity)
  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  /** A paged executor: answers the page template from `all` the way its text says (`id(c) >
    * $after`, `ORDER BY id(c) ASC`, `LIMIT $fetchLimit`), and records the page queries it saw.
    */
  private final class PagedExecutor(all: Vector[ujson.Obj]) extends GraphQueryExecutor:
    var pages = Vector.empty[RenderedQuery]
    var calls = 0
    def connection: ReadOnlyGraphConnection = readerConnection
    def execute(q: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
      calls += 1
      if q.template == GraphTemplate.RecordedScope then Right(Vector(claimRow("dev", "bounded")))
      else if q.template == GraphTemplate.CurrentRun then Right(Vector(pointerRow(LoadedPointer)))
      else
        pages :+= q
        val after = q.parameters("after") match
          case QueryParam.Text(t) => t
          case other => fail(s"after must be text: $other")
        val fetch = q.parameters("fetchLimit") match
          case QueryParam.Whole(n) => n.toInt
          case other => fail(s"fetchLimit must be a number: $other")
        Right(all.filter(_("coauthorId").str > after).sortBy(_("coauthorId").str).take(fetch))

  /** The fixture graph's real coauthor row of R1 and R2, cloned for `n` more coauthors. */
  private def syntheticRows(n: Int): Vector[ujson.Obj] =
    val template =
      ok(executorOver(fixture._2).execute(render(CoauthorsQuery(R1, Win)).toOption.get))
        .head.obj
    (1 to n).toVector.map { i =>
      val mention = MentionId.of("dblp:journals/sc/Gamma13", i).toOption.get
      val id = ResearcherId.unlinked(IdentityPolicy, mention).toOption.get
      val (x, y) = CanonicalOrder.pair(R1, id).toOption.get
      val edge = CoauthorEdgeId.of(x, y, Win, Policy).toOption.get
      val row = copyRow(template)
      row("coauthorId") = id
      row("edgeId") = edge
      row("evidenceKey") = edge
      row
    }

  private def pagedPort(rows: Vector[ujson.Obj]) =
    val exec = new PagedExecutor(rows)
    (exec, openPort(exec))

  private def chain(port: GraphReadPort, limit: Int, researcher: String = R1) =
    var pages = Vector.empty[CoauthorPage]
    var cursor = Option.empty[String]
    var more = true
    while more do
      val p = ok(port.coauthorsPage(CoauthorsPageQuery(researcher, Win, limit, cursor)))
      pages :+= p
      cursor = p.next
      more = p.next.isDefined
      assert(pages.size < 50, "the chain must end")
    pages

  // ------------------------------------------------------------------ the page chain

  test("probe P-5: the page chain covers every row exactly once, in coauthor ID order") {
    val rows = syntheticRows(7)
    val (exec, port) = pagedPort(rows)
    val pages = chain(port, 3)
    assert(pages.map(_.rows.size) == Vector(3, 3, 1))
    val ids = pages.flatMap(_.rows.map(_.coauthorId))
    assert(ids == rows.map(_("coauthorId").str).sorted, "every row once, in order")
    assert(ids.distinct == ids)
    assert(pages.init.forall(_.next.isDefined) && pages.last.next.isEmpty)
    // every page asked for one more row than its limit, and the first page started at the bottom
    assert(exec.pages.forall(q => q.parameters("fetchLimit") == QueryParam.Whole(4)))
    assert(exec.pages.head.parameters("after") == QueryParam.Text(""))
    assert(exec.pages(1).parameters("after") == QueryParam.Text(ids(2)))
  }

  test("a limit equal to the row count is one page with no phantom next page") {
    val (exec, port) = pagedPort(syntheticRows(5))
    val pages = chain(port, 5)
    assert(pages.size == 1 && pages.head.rows.size == 5 && pages.head.next.isEmpty)
    assert(exec.pages.size == 1)
    // a limit above the row count too
    assert(chain(port, 100).size == 1)
  }

  test("the chain over the loaded fixture graph (the in-memory executor) matches the plain read") {
    val exec = executorOver(fixture._2)
    val port = openPort(exec)
    val all = ok(port.coauthors(CoauthorsQuery(R1, Win))).map(_.coauthorId).sorted
    val pages = chain(port, 1)
    assert(all.size == 2 && pages.map(_.rows.map(_.coauthorId)) == all.map(Vector(_)))
    assert(pages.last.next.isEmpty)
    // the page rows carry the same edge properties and evidence pointer as the plain read
    val plain = ok(port.coauthors(CoauthorsQuery(R1, Win))).sortBy(_.coauthorId)
    assert(pages.flatMap(_.rows) == plain)
    // a researcher with one coauthor: one page
    assert(chain(port, 5, R2).map(_.rows.map(_.coauthorId)) == Vector(Vector(R1)))
  }

  test("an empty result is one empty page") {
    val (_, port) = pagedPort(Vector.empty)
    val p = ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win)))
    assert(p.rows.isEmpty && p.next.isEmpty)
  }

  // ------------------------------------------------------------------ constant text, parameters only

  test("the page query is the constant template; every value is a parameter") {
    val (exec, port) = pagedPort(syntheticRows(4))
    val first = ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 2)))
    ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 2, first.next)))
    assert(exec.pages.size == 2)
    exec.pages.foreach { q =>
      assert(q.template == GraphTemplate.CoauthorsPage && q.text == GraphQueryText.CoauthorsPage)
      assert(q.template.id == "coauthors-page-v1")
      assert(q.parameters.keySet == q.template.parameterNames)
      assert(q.parameters.size <= GraphQueryLimits.MaxParameters)
    }
    val text = GraphQueryText.CoauthorsPage
    assert(text.contains("id(c) > $after") && text.contains("ORDER BY id(c) ASC LIMIT $fetchLimit"))
    assert(text.contains("r.prov_runId = $runId") && text.contains("e.prov_runId = $runId"))
    assert(!text.contains(R1) && !text.contains(Win.key) && !text.contains(first.next.get))
    // the template cannot write
    Vector("CREATE", "MERGE", "SET ", "DELETE", "REMOVE").foreach(w => assert(!text.contains(w), w))
  }

  test("a hostile researcher ID or cursor is refused before any query") {
    val (exec, port) = pagedPort(syntheticRows(3))
    val before = exec.calls
    Vector("x' OR 1=1 //", "R1", "").foreach { bad =>
      assert(err(port.coauthorsPage(CoauthorsPageQuery(
        bad,
        Win
      ))).isInstanceOf[StorageError.InvalidArgument])
    }
    Vector("x' OR 1=1 //", "cc1.", "cc1..", "cc1.a.b", "", "x" * 5000).foreach { bad =>
      val e = err(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 2, Some(bad))))
      assert(e.isInstanceOf[StorageError.InvalidArgument], bad)
      assert(!e.message.contains("OR 1=1"), "the cursor is not echoed")
    }
    assert(exec.calls == before, "refused without a query")
  }

  // ------------------------------------------------------------------ the cursor

  private def firstCursor(port: GraphReadPort): String =
    ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 2))).next.get

  test("a cursor round trips and carries the run, window, researcher and last key") {
    val (_, port) = pagedPort(syntheticRows(5))
    val f = ok(CoauthorCursor.decode(firstCursor(port)))
    assert(f.runId == LoadedPointer.runId && f.window == Win.key && f.researcherId == R1)
    assert(ResearcherId.isAnchored(f.after))
    assert(ok(CoauthorCursor.decode(CoauthorCursor.encode(f))) == f)
    assert(CoauthorCursor.encode(f).length <= CoauthorCursor.MaxChars)
  }

  test("a cursor issued for another run, window or researcher is refused with zero queries") {
    val (exec, port) = pagedPort(syntheticRows(5))
    val f = ok(CoauthorCursor.decode(firstCursor(port)))
    val otherRun = f.runId.dropRight(1) + (if f.runId.last == 'a' then "b" else "a")
    assert(scholarchain.core.ids.RunId.isValid(otherRun), "the probe needs a well-formed run ID")
    val before = exec.calls
    def tryCursor(c: CoauthorCursor.Fields) =
      err(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 2, Some(CoauthorCursor.encode(c)))))
    assert(tryCursor(f.copy(runId = otherRun)).message.contains("another run"))
    assert(tryCursor(f.copy(window =
      YearWindow(2015, 2019).key
    )).message.contains("another window"))
    assert(tryCursor(f.copy(researcherId = R2)).message.contains("another researcher"))
    // a valid cursor of R1 used for R2's coauthors is the same refusal
    val e = err(port.coauthorsPage(CoauthorsPageQuery(R2, Win, 2, Some(CoauthorCursor.encode(f)))))
    assert(e.message.contains("another researcher"))
    assert(exec.calls == before, "refused without a query")
  }

  test("a tampered, cut or invented cursor is refused") {
    val (exec, port) = pagedPort(syntheticRows(5))
    val good = firstCursor(port)
    val before = exec.calls
    val parts = good.stripPrefix(CoauthorCursor.Prefix).split("\\.", -1)
    val (head, checksum) = (parts(0), parts(1))
    def flip(s: String, at: Int) = s.updated(at, if s(at) == 'A' then 'B' else 'A')
    val tampered = Vector(
      "body char" -> (CoauthorCursor.Prefix + flip(head, head.length / 2) + "." + checksum),
      "checksum char" -> (CoauthorCursor.Prefix + head + "." + flip(checksum, 3)),
      "checksum cut" -> (CoauthorCursor.Prefix + head + "." + checksum.dropRight(2)),
      "body cut" -> (CoauthorCursor.Prefix + head.dropRight(4) + "." + checksum),
      "no checksum" -> (CoauthorCursor.Prefix + head),
      "extra part" -> (good + ".x"),
      "other prefix" -> good.replace("cc1.", "cc2."),
      "swapped parts" -> (CoauthorCursor.Prefix + checksum + "." + head)
    )
    tampered.foreach { (label, c) =>
      val e = err(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 2, Some(c))))
      assert(e.isInstanceOf[StorageError.InvalidArgument], label)
    }
    // a body that was edited and re-signed with the wrong domain is also refused
    val forged = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(
      """{"v":1,"run":"x","window":"2010-2014","researcher":"y","after":"z"}""".getBytes("UTF-8")
    )
    assert(err(
      CoauthorCursor.decode(CoauthorCursor.Prefix + forged + ".00")
    ).isInstanceOf[StorageError.InvalidArgument])
    assert(exec.calls == before, "refused without a query")
    // the untouched cursor still works
    assert(ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 2, Some(good)))).rows.nonEmpty)
  }

  test("a cursor whose last key is not a researcher ID is refused") {
    val (_, port) = pagedPort(syntheticRows(3))
    val f = ok(CoauthorCursor.decode(firstCursor(port)))
    val c = CoauthorCursor.encode(f.copy(after = "x' OR 1=1"))
    assert(err(CoauthorCursor.decode(c)).isInstanceOf[StorageError.InvalidArgument])
  }

  // ------------------------------------------------------------------ limits

  test("limit bounds: 1 to MaxResults; a window outside the run is refused first") {
    val (exec, port) = pagedPort(syntheticRows(3))
    val before = exec.calls
    Vector(0, -1, GraphQueryLimits.MaxResults + 1, Int.MaxValue).foreach { n =>
      val e = err(port.coauthorsPage(CoauthorsPageQuery(R1, Win, n)))
      assert(
        e.isInstanceOf[StorageError.InvalidArgument] || e.isInstanceOf[StorageError.TooLarge],
        n.toString
      )
    }
    assert(
      err(port.coauthorsPage(CoauthorsPageQuery(
        R1,
        Window2
      ))).isInstanceOf[StorageError.WindowNotServed]
    )
    assert(exec.calls == before, "refused without a query")
    // the bounds themselves are accepted, and the query asks for one more row
    assert(ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win, 1))).rows.size == 1)
    ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win, GraphQueryLimits.MaxResults)))
    assert(exec.pages.last.maxRows == GraphQueryLimits.MaxResults + 1)
  }

  // ------------------------------------------------------------------ strict decoding

  test("a store that returns the rows out of order, or at or before the cursor, is refused") {
    val rows = syntheticRows(4).sortBy(_("coauthorId").str)
    val q = CoauthorsPageQuery(R1, Win, 3)
    def stub(rs: Vector[ujson.Value]) = openPort(new StubExecutor(Right(rs)))
    // the right order is accepted
    assert(stub(rows).coauthorsPage(q).exists(_.rows.size == 3))
    // descending order
    assert(stub(rows.reverse).coauthorsPage(q).left.exists(_.isInstanceOf[StorageError.Invalid]))
    // a repeated row
    assert(stub(rows.head +: rows).coauthorsPage(q).isLeft)
    // rows at or before the cursor's `after`
    val cursor = CoauthorCursor.encode(
      CoauthorCursor.Fields(
        LoadedPointer.runId,
        Win.key,
        R1,
        rows(1)("coauthorId").str
      )
    )
    val after = q.copy(cursor = Some(cursor))
    assert(stub(rows).coauthorsPage(after).left.exists(_.isInstanceOf[StorageError.Invalid]))
    assert(stub(rows.drop(2)).coauthorsPage(after).exists(_.rows.size == 2))
    // more rows than the request bound
    assert(stub(rows).coauthorsPage(q.copy(limit =
      1
    )).left.exists(_.isInstanceOf[StorageError.Invalid]))
  }

  test("a port that does not page refuses instead of answering in another order") {
    val port = new GraphReadPort:
      def researcher(q: ResearcherLookup) = Right(None)
      def coauthors(q: CoauthorsQuery) = Right(Vector.empty)
      def coauthorEdge(q: CoauthorEdgeQuery) = Right(None)
      def neighbourhood(q: NeighbourhoodQuery) = Right(Vector.empty)
      def candidatesByNormalizedName(q: MentionsByNormalizedNameQuery) =
        Left(StorageError.InvalidArgument("unused"))
      def rankByMetric(q: RankByMetricQuery) = Left(StorageError.InvalidArgument("unused"))
    assert(err(port.coauthorsPage(CoauthorsPageQuery(
      R1,
      Win
    ))).isInstanceOf[StorageError.InvalidArgument])
  }
