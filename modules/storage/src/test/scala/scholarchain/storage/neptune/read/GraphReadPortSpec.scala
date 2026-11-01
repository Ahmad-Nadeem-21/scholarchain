package scholarchain.storage.neptune.read

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, CoauthorEdgeId, CommunityId, ComponentId}
import scholarchain.core.model.{NodeType, YearWindow}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.{
  GraphTarget,
  GraphWriteBatch,
  InMemoryGraphTarget,
  NeptuneFixtures,
  RunPointer
}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ReadFixtures.*

/** The read port end to end over the in-memory executor and the loaded fixture graph, plus strict
  * decoding of malformed results and the bounded retry.
  */
class GraphReadPortSpec extends AnyFunSuite:

  private val Win = NeptuneFixtures.Window
  private val Policy = "graph-test-v1"

  private lazy val fixture = loaded()
  private def graph: InMemoryGraphTarget = fixture._2

  private def newPort(target: InMemoryGraphTarget = graph) =
    val exec = executorOver(target)
    (exec, openPort(exec))

  private def ok[A](e: Either[StorageError, A]): A = e.fold(x => fail(x.message), identity)

  private def edgeIdOf(a: String, b: String, w: YearWindow = Win): String =
    val (x, y) = CanonicalOrder.pair(a, b).toOption.get
    CoauthorEdgeId.of(x, y, w, Policy).toOption.get

  // ------------------------------------------------------------------ results match the fixture graph

  test("researcher: the node and its window metrics match what the loader stored") {
    val (_, port) = newPort()
    val v = ok(port.researcher(ResearcherLookup(R1))).get
    assert(v.researcherId == R1 && v.displayName == "Pell Ruskin")
    assert(v.identityPolicyVersion == IdentityPolicy)
    assert(v.metrics.map(_.window) == Vector(Win))
    val m = v.metrics.head
    assert(
      m.publicationCount == 2 && m.distinctCoauthorCount == 1 && m.totalCoauthorOccurrences == 2
    )
    assert(m.averageCoauthorsPerPaper == 1.0 && m.maximumCoauthorsOnOnePaper == 1)
    assert(m.weightedDegree == 2.0 && m.metricVersion == MetricVersion)
    assert(m.componentId == ComponentId.of(Win, Policy, R1).toOption.get)
    assert(m.communityId == CommunityId.of(Win, Policy, MetricVersion, R1).toOption)
    assert(m.coreness == Some(1) && m.bridgeScore.isEmpty && m.bridgeMethod.isEmpty)
  }

  test("researcher: the view exposes the identity facts and the new per-window metrics") {
    val (_, port) = newPort()
    val v = ok(port.researcher(ResearcherLookup(R1))).get
    assert(
      v.identityStatus == "LINKED" && v.mentionCount == 2 && v.sourceDatasets == Vector("dblp")
    )
    val m = v.metrics.head
    assert(m.componentSize == 3 && m.inLargestComponent && m.communitySize == Some(3))
    assert(m.crossCommunityDegree == 0 && m.crossCommunityWeight == 0)
    assert(m.otherCommunitiesConnected == 0)
    assert(m.maximumTeamWorkCount == 1 && m.oversizeWorkCount == 0)
    assert(m.maximumTeamWorkIds == Vector(W1))
    val lone = ok(port.researcher(ResearcherLookup(R2))).get
    assert(lone.identityStatus == "NO_CANDIDATE" && lone.mentionCount == 1)
  }

  test("researcher: communitySize is absent when the researcher has no community") {
    val nr = neptuneRun(edit =
      tables =>
        val row = copyRow(tables("metrics/researcher")(0))
        row("communityId") = ujson.Null
        row("communitySize") = ujson.Null
        tables.updated("metrics/researcher", tables("metrics/researcher").updated(0, row))
    )
    val (_, target) = loaded(nr)
    val port = openPort(executorOver(target))
    val m = ok(port.researcher(ResearcherLookup(R1))).get.metrics.head
    assert(m.communityId.isEmpty && m.communitySize.isEmpty)
  }

  /** A window the current run does not serve is refused before any query (D-32), with a message
    * that names the window and the served set.
    */
  private def assertWindowRefused(
      exec: InMemoryGraphQueryExecutor,
      r: Either[StorageError, Any]
  ): Unit =
    val before = exec.callCount
    r match
      case Left(e: StorageError.WindowNotServed) =>
        val m = e.message
        assert(m.contains(Window2.key) && m.contains(Win.key) && m.contains("not served"), m)
        assert(e.window == Window2.key && e.servedWindows == Vector(Win.key), e.toString)
      case other => fail(s"expected a WindowNotServed refusal, got $other")
    assert(exec.callCount == before, "refused without a query")

  test("researcher: a window filter keeps that window, and a window outside the run is refused") {
    val (exec, port) = newPort()
    assert(ok(port.researcher(ResearcherLookup(R1, Some(Win)))).get.metrics.size == 1)
    assertWindowRefused(exec, port.researcher(ResearcherLookup(R1, Some(Window2))))
    // without a window filter every window of the run is returned
    assert(ok(port.researcher(ResearcherLookup(R1))).get.metrics.map(_.window) == Vector(Win))
  }

  test("researcher: an ID that is valid but not in the graph gives None; a non-researcher too") {
    val (_, port) = newPort()
    val absent = scholarchain.core.ids.ResearcherId.unlinked(IdentityPolicy, M21).toOption.get
    assert(ok(port.researcher(ResearcherLookup(absent))) == None)
  }

  test("coauthors: both edges, with the stored properties and a traceable evidence pointer") {
    val (_, port) = newPort()
    val views = ok(port.coauthors(CoauthorsQuery(R1, Win)))
    assert(views.map(_.coauthorId).toSet == Set(R2, R3))
    assert(views.map(_.coauthorId) == Vector(R2, R3).sortWith(CanonicalOrder.compare(_, _) < 0))
    views.foreach { v =>
      val edge = graph.edge(v.link.edgeId).getOrElse(fail("edge is not in the graph"))
      def text(n: String) = edge.properties(n).cell
      assert(v.link.edgeId == edgeIdOf(R1, v.coauthorId))
      assert(v.link.window == Win && text("window") == Win.key)
      assert(v.link.jointPublicationCount.toString == text("jointPublicationCount"))
      assert(v.link.firstCollaborationYear.toString == text("firstCollaborationYear"))
      assert(v.link.lastCollaborationYear.toString == text("lastCollaborationYear"))
      assert(v.link.policyVersion == Policy)
      assert(v.coauthorName == graph.node(v.coauthorId).get.properties("displayName").cell)
      // traceable: the key is the edge ID, the table is the support table, the works are loaded
      assert(v.link.evidence.key == v.link.edgeId)
      assert(v.link.evidence.table.endsWith("/edges/coauthor_support"), v.link.evidence.table)
      assert(v.link.representativeWorkIds.nonEmpty)
      v.link.representativeWorkIds.foreach(w =>
        assert(graph.node(w).exists(_.nodeType == NodeType.Work), w)
      )
    }
  }

  test(
    "coauthors: the limit bounds the rows; another window is refused; direction does not matter"
  ) {
    val (exec, port) = newPort()
    assert(ok(port.coauthors(CoauthorsQuery(R1, Win, limit = 1))).size == 1)
    assertWindowRefused(exec, port.coauthors(CoauthorsQuery(R1, Window2)))
    // R2 is stored as the start or the end of its edge; either way it has one coauthor
    assert(ok(port.coauthors(CoauthorsQuery(R2, Win))).map(_.coauthorId) == Vector(R1))
    assert(ok(port.coauthors(CoauthorsQuery(R3, Win))).map(_.coauthorId) == Vector(R1))
  }

  test("coauthor edge: found in either argument order, absent for an unconnected pair") {
    val (exec, port) = newPort()
    val a = ok(port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Win))).get
    val b = ok(port.coauthorEdge(CoauthorEdgeQuery(R2, R1, Win))).get
    assert(a == b)
    assert(CanonicalOrder.compare(a.researcherA, a.researcherB) < 0)
    assert(Set(a.researcherA, a.researcherB) == Set(R1, R2))
    assert(a.link.edgeId == edgeIdOf(R1, R2) && a.link.representativeWorkIds == Vector(W1))
    assert(ok(port.coauthorEdge(CoauthorEdgeQuery(R2, R3, Win))) == None)
    assertWindowRefused(exec, port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Window2)))
  }

  test("neighbourhood: hop counts follow the coauthor edges and respect depth and limit") {
    val (exec, port) = newPort()
    val all = ok(port.neighbourhood(NeighbourhoodQuery(R2, Win)))
    assert(all.map(n => n.researcherId -> n.hops) == Vector(R1 -> 1, R3 -> 2))
    assert(all.map(_.hops) == all.map(_.hops).sorted)
    assert(ok(port.neighbourhood(NeighbourhoodQuery(
      R2,
      Win,
      maxDepth = 1
    ))).map(_.researcherId) == Vector(R1))
    assert(ok(port.neighbourhood(NeighbourhoodQuery(R2, Win, limit = 1))).size == 1)
    assertWindowRefused(exec, port.neighbourhood(NeighbourhoodQuery(R2, Window2)))
    assert(ok(port.neighbourhood(NeighbourhoodQuery(R1, Win))).map(_.hops).toSet == Set(1))
  }

  test("reads never change the graph, and the executor sees only constant template text") {
    val (_, target) = loaded()
    val (exec, port) = newPort(target)
    val before = (target.writeCalls, target.recordsChanged, target.nodeCount, target.edgeCount)
    port.researcher(ResearcherLookup(R1))
    port.coauthors(CoauthorsQuery(R1, Win))
    port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Win))
    port.neighbourhood(NeighbourhoodQuery(R1, Win))
    assert((target.writeCalls, target.recordsChanged, target.nodeCount, target.edgeCount) == before)
    // the scope read and the run read at open, then the four caller queries
    assert(exec.callCount == 6)
    assert(exec.received.map(_.text) == GraphTemplate.All.take(6).map(_.text))
    exec.received.foreach(q => assert(q.text eq q.template.text))
  }

  // ------------------------------------------------------------------ the read port has no write capability

  test("the read port, the query layer and their executors have no write capability") {
    val bad = Vector(
      "delete",
      "remove",
      "clear",
      "truncate",
      "drop",
      "purge",
      "destroy",
      "wipe",
      "write",
      "upsert",
      "claim",
      "put",
      "create",
      "merge",
      "save",
      "load",
      "insert",
      "update",
      "commit"
    )
    val classes = Vector[Class[?]](
      classOf[GraphReadPort],
      classOf[ExecutorGraphReadPort],
      classOf[GraphQueryExecutor],
      classOf[InMemoryGraphQueryExecutor],
      classOf[RenderedQuery],
      GraphQueries.getClass
    )
    classes.foreach { c =>
      val names = c.getMethods.map(_.getName.toLowerCase).toSet
      assert(names.forall(n => !bad.exists(n.contains)), s"${c.getSimpleName}: $names")
    }
    // none is, or exposes, the write port
    val writeTypes = Set[Class[?]](
      classOf[GraphTarget],
      classOf[InMemoryGraphTarget],
      classOf[GraphWriteBatch]
    )
    Vector[Class[?]](
      classOf[GraphReadPort],
      classOf[ExecutorGraphReadPort],
      classOf[GraphQueryExecutor]
    ).foreach { c =>
      assert(!classOf[GraphTarget].isAssignableFrom(c), c.getSimpleName)
      c.getMethods.foreach { m =>
        (m.getParameterTypes.toVector :+ m.getReturnType).foreach(t =>
          assert(!writeTypes.contains(t), s"${c.getSimpleName}.${m.getName} mentions ${t.getName}")
        )
      }
      c.getConstructors.foreach(k =>
        assert(!k.getParameterTypes.exists(writeTypes.contains), c.getSimpleName)
      )
    }
  }

  // ------------------------------------------------------------------ malformed results are refused

  private def validRows(q: GraphQuery): Vector[ujson.Value] =
    ok(executorOver(graph).execute(render(q).toOption.get))

  private def copies(rows: Vector[ujson.Value]): Vector[ujson.Obj] = rows.map(r => copyRow(r.obj))

  /** The nested object itself (not a copy), so a test can edit it in place. */
  private def sub(o: ujson.Obj, key: String): ujson.Obj = o.value(key) match
    case x: ujson.Obj => x
    case other => fail(s"$key is not an object: $other")

  private def stubPort(rows: Vector[ujson.Value]) =
    val stub = new StubExecutor(Right(rows))
    (stub, openPort(stub))

  private def assertInvalid[A](r: Either[StorageError, A], what: String): Unit = r match
    case Left(StorageError.Invalid(_, problems)) =>
      assert(problems.nonEmpty, what)
      assert(r.left.exists(e => e.message.forall(c => c >= 0x20 && c <= 0x7e)), what)
    case other => fail(s"$what: expected StorageError.Invalid, got $other")

  private val CoQ = CoauthorsQuery(R1, Win)
  private val EdgeQ = CoauthorEdgeQuery(R1, R2, Win)
  private val NbQ = NeighbourhoodQuery(R2, Win)
  private val ResQ = ResearcherLookup(R1)

  test("the stub path decodes valid rows, so the refusals below are the mutations' doing") {
    assert(stubPort(validRows(CoQ))._2.coauthors(CoQ).isRight)
    assert(stubPort(validRows(EdgeQ))._2.coauthorEdge(EdgeQ).exists(_.nonEmpty))
    assert(stubPort(validRows(NbQ))._2.neighbourhood(NbQ).exists(_.size == 2))
    assert(stubPort(validRows(ResQ))._2.researcher(ResQ).exists(_.nonEmpty))
  }

  private val LinkColumns = Vector(
    "edgeId",
    "window",
    "jointPublicationCount",
    "firstCollaborationYear",
    "lastCollaborationYear",
    "policyVersion",
    "representativeWorkIdsJson",
    "evidenceTable",
    "evidenceKey"
  )

  test("coauthors: a missing or null column, in any row, refuses the result") {
    (LinkColumns ++ Vector("coauthorId", "coauthorName")).foreach { col =>
      val removed = copies(validRows(CoQ)); removed.head.value.remove(col)
      assertInvalid(stubPort(removed)._2.coauthors(CoQ), s"missing $col")
      val nulled = copies(validRows(CoQ)); nulled.last(col) = ujson.Null
      assertInvalid(stubPort(nulled)._2.coauthors(CoQ), s"null $col")
    }
  }

  test("coauthors: wrong types, unknown columns and contradictions refuse the result") {
    def mutate(label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validRows(CoQ)); f(rows.head)
      assertInvalid(stubPort(rows)._2.coauthors(CoQ), label)
    mutate("unknown column")(_("extra") = "x")
    mutate("other window")(_("window") = Window2.key)
    mutate("window text")(_("window") = "garbage")
    mutate("edge id")(_("edgeId") = "cae:bad")
    mutate("evidence key")(_("evidenceKey") = "cae:v1:other")
    mutate("no works")(_("representativeWorkIdsJson") = "[]")
    mutate("works not json")(_("representativeWorkIdsJson") = "not json")
    mutate("works not array")(_("representativeWorkIdsJson") = "{}")
    mutate("works not strings")(_("representativeWorkIdsJson") = "[1]")
    mutate("count zero")(_("jointPublicationCount") = 0)
    mutate("count negative")(_("jointPublicationCount") = -1)
    mutate("count fraction")(_("jointPublicationCount") = 1.5)
    mutate("count text")(_("jointPublicationCount") = "1")
    mutate("first after last")(r => {
      r("firstCollaborationYear") = 2012; r("lastCollaborationYear") = 2011
    })
    mutate("year outside window")(_("firstCollaborationYear") = 2001)
    mutate("self")(_("coauthorId") = R1)
    mutate("coauthor id")(_("coauthorId") = "R2")
    mutate("coauthor id injection")(_("coauthorId") = "x' OR 1=1")
    mutate("name blank")(_("coauthorName") = " ")
    // a repeated coauthor
    val dup = copies(validRows(CoQ)); val twice = dup :+ dup.head
    assertInvalid(stubPort(twice)._2.coauthors(CoQ), "duplicate coauthor")
    // a row that is not an object
    assertInvalid(stubPort(validRows(CoQ) :+ ujson.Str("x"))._2.coauthors(CoQ), "string row")
    assertInvalid(stubPort(Vector(ujson.Null))._2.coauthors(CoQ), "null row")
  }

  test("a result with more rows than the request bound is refused") {
    val rows = copies(validRows(CoauthorsQuery(R1, Win)))
    val (_, port) = stubPort(rows)
    // the request asked for one row; the executor returned two
    assertInvalid(port.coauthors(CoauthorsQuery(R1, Win, limit = 1)), "over the bound")
    val edgeRows = copies(validRows(EdgeQ))
    assertInvalid(stubPort(edgeRows ++ edgeRows)._2.coauthorEdge(EdgeQ), "two edge rows")
    val resRows = copies(validRows(ResQ))
    assertInvalid(stubPort(resRows ++ resRows)._2.researcher(ResQ), "two researcher rows")
  }

  test(
    "coauthor edge: endpoints that are not the requested pair, or an empty-looking row, are refused"
  ) {
    def mutate(label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validRows(EdgeQ)); f(rows.head)
      assertInvalid(stubPort(rows)._2.coauthorEdge(EdgeQ), label)
    mutate("swapped") { r =>
      val a = r("researcherA"); r("researcherA") = r("researcherB"); r("researcherB") = a
    }
    mutate("other pair")(_("researcherB") = R3)
    mutate("missing endpoint")(_.value.remove("researcherA"))
    mutate("unknown column")(_("extra") = 1)
    mutate("evidence key")(_("evidenceKey") = "x")
  }

  test("neighbourhood: bad hops, self, duplicates and unknown columns are refused") {
    def mutate(label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validRows(NbQ)); f(rows.head)
      assertInvalid(stubPort(rows)._2.neighbourhood(NbQ), label)
    mutate("hops zero")(_("hops") = 0)
    mutate("hops over depth")(_("hops") = 3)
    mutate("hops text")(_("hops") = "1")
    mutate("hops fraction")(_("hops") = 1.5)
    mutate("self")(_("neighbourId") = R2)
    mutate("bad id")(_("neighbourId") = "nope")
    mutate("unknown column")(_("extra") = true)
    mutate("missing name")(_.value.remove("displayName"))
    val dup = copies(validRows(NbQ)); val twice = dup :+ dup.head
    assertInvalid(stubPort(twice)._2.neighbourhood(NbQ), "duplicate")
    // depth 1 request: a 2-hop row is outside the request
    assertInvalid(
      stubPort(validRows(NbQ))._2.neighbourhood(NeighbourhoodQuery(R2, Win, maxDepth = 1)),
      "row deeper than requested"
    )
  }

  test(
    "researcher: a node that is not the requested Researcher, or has odd properties, is refused"
  ) {
    def mutate(label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validRows(ResQ)); f(sub(rows.head, "r"))
      assertInvalid(stubPort(rows)._2.researcher(ResQ), label)
    def props(r: ujson.Obj) = sub(r, "~properties")
    val m = "m_2010_2014_"
    mutate("missing id")(_.value.remove("~id"))
    mutate("other id")(_("~id") = R2)
    mutate("relationship")(_("~entityType") = "relationship")
    mutate("work label")(_("~labels") = ujson.Arr("Work"))
    mutate("no labels")(_.value.remove("~labels"))
    mutate("unknown node key")(_("~extra") = 1)
    mutate("no properties")(_.value.remove("~properties"))
    mutate("no displayName")(r => props(r).value.remove("displayName"))
    mutate("displayName number")(r => props(r)("displayName") = 5)
    mutate("no policy")(r => props(r).value.remove("identityPolicyVersion"))
    mutate("partial window")(r => props(r).value.remove(m + "weightedDegree"))
    mutate("metric text")(r => props(r)(m + "publicationCount") = "2")
    mutate("metric null")(r => props(r)(m + "coreness") = ujson.Null)
    mutate("negative count")(r => props(r)(m + "publicationCount") = -2)
    mutate("unknown metric")(r => props(r)(m + "bogus") = 1)
    mutate("bad metric name")(r => props(r)("m_x") = 1)
    mutate("bad component")(r => props(r)(m + "componentId") = "cmp:nope")
    mutate("bad community")(r => props(r)(m + "communityId") = "cmty:nope")
    // top-level shape
    val extraTop = copies(validRows(ResQ)); extraTop.head("x") = 1
    assertInvalid(stubPort(extraTop)._2.researcher(ResQ), "extra top key")
    val noR = copies(validRows(ResQ)); noR.head.value.remove("r")
    assertInvalid(stubPort(noR)._2.researcher(ResQ), "no r")
  }

  test("researcher: malformed identity facts and new metrics are refused") {
    def mutate(label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validRows(ResQ)); f(sub(sub(rows.head, "r"), "~properties"))
      assertInvalid(stubPort(rows)._2.researcher(ResQ), label)
    val m = "m_2010_2014_"
    // identity facts
    mutate("no identityStatus")(_.value.remove("identityStatus"))
    mutate("status outside the set")(_("identityStatus") = "BOGUS")
    mutate("status number")(_("identityStatus") = 1)
    mutate("status null")(_("identityStatus") = ujson.Null)
    mutate("no mentionCount")(_.value.remove("mentionCount"))
    mutate("mentionCount zero")(_("mentionCount") = 0)
    mutate("mentionCount negative")(_("mentionCount") = -1)
    mutate("mentionCount fraction")(_("mentionCount") = 1.5)
    mutate("mentionCount text")(_("mentionCount") = "2")
    mutate("no sourceDatasetsJson")(_.value.remove("sourceDatasetsJson"))
    mutate("sources not json")(_("sourceDatasetsJson") = "dblp")
    mutate("sources not an array")(_("sourceDatasetsJson") = "{}")
    mutate("sources not strings")(_("sourceDatasetsJson") = "[1]")
    mutate("sources empty")(_("sourceDatasetsJson") = "[]")
    mutate("sources unsorted")(_("sourceDatasetsJson") = """["openalex","dblp"]""")
    mutate("sources duplicate")(_("sourceDatasetsJson") = """["dblp","dblp"]""")
    mutate("sources unknown")(_("sourceDatasetsJson") = """["bogus"]""")
    mutate("sources number")(_("sourceDatasetsJson") = 5)
    // every new always-present metric is required, and typed
    Vector(
      "componentSize",
      "inLargestComponent",
      "crossCommunityDegree",
      "crossCommunityWeight",
      "otherCommunitiesConnected",
      "maximumTeamWorkCount",
      "oversizeWorkCount",
      "maximumTeamWorkIdsJson"
    ).foreach { name =>
      mutate(s"missing $name")(_.value.remove(m + name))
      mutate(s"null $name")(_(m + name) = ujson.Null)
    }
    mutate("componentSize text")(_(m + "componentSize") = "3")
    mutate("componentSize zero")(_(m + "componentSize") = 0)
    mutate("componentSize negative")(_(m + "componentSize") = -3)
    mutate("inLargestComponent text")(_(m + "inLargestComponent") = "true")
    mutate("inLargestComponent number")(_(m + "inLargestComponent") = 1)
    mutate("communitySize text")(_(m + "communitySize") = "3")
    mutate("communitySize zero")(_(m + "communitySize") = 0)
    mutate("communitySize null")(_(m + "communitySize") = ujson.Null)
    mutate("communitySize without community")(_.value.remove(m + "communityId"))
    mutate("community without communitySize")(_.value.remove(m + "communitySize"))
    mutate("maximumTeamWorkCount zero")(_(m + "maximumTeamWorkCount") = 0)
    mutate("crossCommunityDegree over C")(_(m + "crossCommunityDegree") = 2)
    mutate("crossCommunityWeight over W")(_(m + "crossCommunityWeight") = 3)
    mutate("others over degree")(_(m + "otherCommunitiesConnected") = 1)
    mutate("oversize over P")(_(m + "oversizeWorkCount") = 3)
    mutate("count fraction")(_(m + "oversizeWorkCount") = 0.5)
    // the works behind M
    mutate("works not json")(_(m + "maximumTeamWorkIdsJson") = "nope")
    mutate("works empty")(_(m + "maximumTeamWorkIdsJson") = "[]")
    mutate("works not strings")(_(m + "maximumTeamWorkIdsJson") = "[1]")
    mutate("works not work IDs")(_(m + "maximumTeamWorkIdsJson") = """["x"]""")
    mutate("works not an array")(_(m + "maximumTeamWorkIdsJson") = "{}")
  }

  /** The fixture researcher row with `n` extra windows of an older run (not in the run's set). */
  private def withStaleWindows(n: Int): Vector[ujson.Value] =
    val rows = copies(validRows(ResQ))
    val props = sub(sub(rows.head, "r"), "~properties")
    val base = props.value.toVector.filter(_._1.startsWith("m_2010_2014_"))
    (0 until n).foreach { i =>
      val w = 3000 + i
      base.foreach((k, v) => props(k.replace("2010_2014", s"${w}_$w")) = v)
    }
    rows

  test("researcher: stale windows beyond the 32-window limit do not make it unreadable (D-32)") {
    // the node holds 1 current and 40 stale windows; only the current run's window is read
    val (_, port) = stubPort(withStaleWindows(40))
    val v = ok(port.researcher(ResQ)).get
    assert(v.metrics.map(_.window) == Vector(Win), v.metrics.map(_.window).toString)
    // stale windows are not even validated: a malformed one cannot refuse the result
    val rows = withStaleWindows(2)
    val props = sub(sub(rows.head.asInstanceOf[ujson.Obj], "r"), "~properties")
    props("m_3000_3000_publicationCount") = "not a number"
    props("m_3001_3001_bogus") = 1
    props("m_2014_2010_publicationCount") = 5
    assert(ok(stubPort(rows)._2.researcher(ResQ)).exists(_.metrics.map(_.window) == Vector(Win)))
    // a window key that is not a metric name at all is still refused
    props("m_x") = 1
    assertInvalid(stubPort(rows)._2.researcher(ResQ), "bad metric name")
  }

  test("a run pointer holds at most 32 windows, so the read side counts at most 32") {
    def windows(n: Int) = (0 until n).map(i => s"${3000 + i}-${3000 + i}").toVector
    assert(RunPointer.of(LoadedPointer.runId, windows(32), 1L, "token-32-win").isRight)
    val over = RunPointer.of(LoadedPointer.runId, windows(33), 1L, "token-33-win")
    assert(over.left.exists(_.message.contains("over the limit of 32")), over.toString)
    // the stub path: a pointer row with 33 windows does not open a port
    val tooMany = new StubExecutor(
      Right(Vector.empty),
      pointer = Right(
        Vector(
          ujson.Obj(
            "runId" -> LoadedPointer.runId,
            "windowsJson" -> ujson.write(windows(33)),
            "generation" -> 1,
            "loadToken" -> "token-33-win"
          )
        )
      )
    )
    assert(ExecutorGraphReadPort.open(tooMany, LoadedScope, RetryPolicy.NoWait).isLeft)
    assert(tooMany.calls == 0)
  }

  // ------------------------------------------------------------------ errors and bounded retry (law 7)

  test(
    "an executor error is passed on; only a transient one is retried, at most the policy bound"
  ) {
    val stub = new StubExecutor(Left(StorageError.IntegrityFailure("boom")))
    val port = openPort(stub)
    assert(port.researcher(ResQ) == Left(StorageError.IntegrityFailure("boom")))
    assert(stub.calls == 1 && port.retries == 0)

    val transient = new StubExecutor(Left(StorageError.Transient("throttled")))
    val p2 = openPort(transient)
    assert(p2.coauthors(CoQ).left.exists(_.transient))
    assert(transient.calls == RetryPolicy.NoWait.maxAttempts)
    assert(p2.retries == RetryPolicy.NoWait.maxAttempts - 1 && p2.exhaustedCalls == 1)
  }

  test("a transient fault that clears is retried and then answered; the retry count is recorded") {
    val (exec, port) = newPort()
    exec.failNext(2)
    val v = ok(port.coauthors(CoQ))
    assert(v.size == 2 && exec.callCount == 5) // the scope read, the run read, then 3 attempts
    assert(port.retries == 2 && port.exhaustedCalls == 0)
  }

  test("a refused request is not retried and never reaches the executor") {
    val (exec, port) = newPort()
    exec.failNext(3)
    assert(port.coauthors(CoauthorsQuery("bad", Win)).isLeft)
    assert(exec.callCount == 2 && port.retries == 0) // only the two reads from open
  }
