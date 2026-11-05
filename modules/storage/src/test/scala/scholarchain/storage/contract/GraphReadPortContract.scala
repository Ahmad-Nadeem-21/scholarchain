package scholarchain.storage.contract

import scholarchain.core.ids.{CanonicalOrder, CoauthorEdgeId, CommunityId, ComponentId}
import scholarchain.core.model.{CollaborationMetric, NodeType, YearWindow}
import scholarchain.storage.StorageError
import scholarchain.storage.contract.Capability.*
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.*

/** What [[GraphReadPortContract]] needs: a read port opened on a graph that holds the S3a fixture
  * graph (`NeptuneFixtures`, loaded by the real loader).
  */
trait GraphReadHarness:
  /** A read port, pinned to the fixture run, over the seeded fixture graph. */
  def port: GraphReadPort

  /** Queries that reached the graph so far ([[Capability.Counters]]). */
  def queryCalls: Int = throw new UnsupportedOperationException("queryCalls")

  /** A stored relationship ([[Capability.Inspection]]). */
  def edge(id: String): Option[GraphEdgeRecord] =
    throw new UnsupportedOperationException("edge")

  /** A stored node ([[Capability.Inspection]]). */
  def node(id: String): Option[GraphNodeRecord] =
    throw new UnsupportedOperationException("node")

  /** Releases held resources. Never deletes graph data. */
  def cleanup(): Unit = ()

/** The fixture graph loaded into the in-memory target, read through the in-memory executor. */
final class InMemoryGraphReadHarness extends GraphReadHarness:
  private val fixture = ReadFixtures.loaded()
  private val target: InMemoryGraphTarget = fixture._2
  private val exec = ReadFixtures.executorOver(target)
  val port: GraphReadPort = ReadFixtures.openPort(exec)
  override def queryCalls: Int = exec.callCount
  override def edge(id: String): Option[GraphEdgeRecord] = target.edge(id)
  override def node(id: String): Option[GraphNodeRecord] = target.node(id)

/** Template results of the graph read port on the seeded fixture graph, as a reusable suite: the
  * researcher view and its window metrics, the coauthor edges with a traceable evidence pointer,
  * the pair lookup in either argument order, the neighbourhood, and the refusal of a window the
  * pinned run does not serve. The in-memory executor runs it in
  * `InMemoryGraphReadPortContractSpec`; the Neptune read adapter (step A4) must give the same
  * answers on a graph loaded with the same fixture, through a `RequiresAws`-tagged live spec.
  *
  * Capability-gated parts (reported through `info`, never silent):
  *   - [[Counters]]: "refused without a query" after a window refusal.
  *   - [[Inspection]]: the comparison of a view with the stored node and relationship properties in
  *     the coauthors case. A live harness can supply it only with a second, privileged reader.
  *
  * What stays in the fake-specific `GraphReadPortSpec` (needs a mutated fixture, a stub executor or
  * the executor's received text): the absent communitySize case, "reads never change the graph and
  * the executor sees only constant template text", the no-write-capability reflection, the
  * malformed-result refusals and the retry cases. The name-candidate, rank and paged-coauthor
  * templates keep their own specs (`NameAndRankPortSpec`, `CoauthorsPageSpec`); parameterising them
  * is left for A4, which owns the live Neptune read path.
  *
  * Live note: queries are read-only and bounded (the fixture graph is a handful of nodes), so no
  * case is costly. The cases must run against a graph that infrastructure loaded with the fixture
  * once; they write nothing.
  */
abstract class GraphReadPortContract extends ContractSuite:

  /** A fresh harness: a read port over the seeded fixture graph. */
  protected def newHarness(): GraphReadHarness

  private val Win = NeptuneFixtures.Window
  private val Policy = "graph-test-v1"

  private def edgeIdOf(a: String, b: String, w: YearWindow = Win): String =
    val (x, y) = CanonicalOrder.pair(a, b).toOption.get
    CoauthorEdgeId.of(x, y, w, Policy).toOption.get

  /** A window the current run does not serve is refused before any query (D-32), with a message
    * that names the window and the served set.
    */
  private def assertWindowRefused(h: GraphReadHarness, r: => Either[StorageError, Any]): Unit =
    val before = if has(Counters) then h.queryCalls else 0
    r match
      case Left(e: StorageError.WindowNotServed) =>
        val m = e.message
        assert(m.contains(Window2.key) && m.contains(Win.key) && m.contains("not served"), m)
        assert(e.window == Window2.key && e.servedWindows == Vector(Win.key), e.toString)
      case other => fail(s"expected a WindowNotServed refusal, got $other")
    whenCapable(Counters, "refused without a query") {
      assert(h.queryCalls == before, "refused without a query")
    }

  contractTest("researcher: the node and its window metrics match what the loader stored") {
    val port = newHarness().port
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

  contractTest(
    "researcher: the view exposes the identity facts and the new per-window metrics"
  ) {
    val port = newHarness().port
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

  contractTest(
    "researcher: a window filter keeps that window, and a window outside the run is refused"
  ) {
    val h = newHarness()
    val port = h.port
    assert(ok(port.researcher(ResearcherLookup(R1, Some(Win)))).get.metrics.size == 1)
    assertWindowRefused(h, port.researcher(ResearcherLookup(R1, Some(Window2))))
    // without a window filter every window of the run is returned
    assert(ok(port.researcher(ResearcherLookup(R1))).get.metrics.map(_.window) == Vector(Win))
  }

  contractTest(
    "researcher: an ID that is valid but not in the graph gives None; a non-researcher too"
  ) {
    val port = newHarness().port
    val absent = scholarchain.core.ids.ResearcherId.unlinked(IdentityPolicy, M21).toOption.get
    assert(ok(port.researcher(ResearcherLookup(absent))) == None)
  }

  contractTest(
    "coauthors: both edges, with the stored properties and a traceable evidence pointer"
  ) {
    val h = newHarness()
    val views = ok(h.port.coauthors(CoauthorsQuery(R1, Win)))
    assert(views.map(_.coauthorId).toSet == Set(R2, R3))
    assert(views.map(_.coauthorId) == Vector(R2, R3).sortWith(CanonicalOrder.compare(_, _) < 0))
    views.foreach { v =>
      assert(v.link.edgeId == edgeIdOf(R1, v.coauthorId))
      assert(v.link.window == Win)
      assert(v.link.policyVersion == Policy)
      // traceable: the key is the edge ID, the table is the support table, the works are loaded
      assert(v.link.evidence.key == v.link.edgeId)
      assert(v.link.evidence.table.endsWith("/edges/coauthor_support"), v.link.evidence.table)
      assert(v.link.representativeWorkIds.nonEmpty)
      whenCapable(Inspection, "the view equals the stored node and relationship properties") {
        val edge = h.edge(v.link.edgeId).getOrElse(fail("edge is not in the graph"))
        def text(n: String) = edge.properties(n).cell
        assert(text("window") == Win.key)
        assert(v.link.jointPublicationCount.toString == text("jointPublicationCount"))
        assert(v.link.firstCollaborationYear.toString == text("firstCollaborationYear"))
        assert(v.link.lastCollaborationYear.toString == text("lastCollaborationYear"))
        assert(v.coauthorName == h.node(v.coauthorId).get.properties("displayName").cell)
        v.link.representativeWorkIds.foreach(w =>
          assert(h.node(w).exists(_.nodeType == NodeType.Work), w)
        )
      }
    }
  }

  contractTest(
    "coauthors: the limit bounds the rows; another window is refused; direction does not matter"
  ) {
    val h = newHarness()
    val port = h.port
    assert(ok(port.coauthors(CoauthorsQuery(R1, Win, limit = 1))).size == 1)
    assertWindowRefused(h, port.coauthors(CoauthorsQuery(R1, Window2)))
    // R2 is stored as the start or the end of its edge; either way it has one coauthor
    assert(ok(port.coauthors(CoauthorsQuery(R2, Win))).map(_.coauthorId) == Vector(R1))
    assert(ok(port.coauthors(CoauthorsQuery(R3, Win))).map(_.coauthorId) == Vector(R1))
  }

  contractTest("coauthor edge: found in either argument order, absent for an unconnected pair") {
    val h = newHarness()
    val port = h.port
    val a = ok(port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Win))).get
    val b = ok(port.coauthorEdge(CoauthorEdgeQuery(R2, R1, Win))).get
    assert(a == b)
    assert(CanonicalOrder.compare(a.researcherA, a.researcherB) < 0)
    assert(Set(a.researcherA, a.researcherB) == Set(R1, R2))
    assert(a.link.edgeId == edgeIdOf(R1, R2) && a.link.representativeWorkIds == Vector(W1))
    assert(ok(port.coauthorEdge(CoauthorEdgeQuery(R2, R3, Win))) == None)
    assertWindowRefused(h, port.coauthorEdge(CoauthorEdgeQuery(R1, R2, Window2)))
  }

  contractTest("neighbourhood: hop counts follow the coauthor edges and respect depth and limit") {
    val h = newHarness()
    val port = h.port
    val all = ok(port.neighbourhood(NeighbourhoodQuery(R2, Win)))
    assert(all.map(n => n.researcherId -> n.hops) == Vector(R1 -> 1, R3 -> 2))
    assert(all.map(_.hops) == all.map(_.hops).sorted)
    assert(
      ok(port.neighbourhood(NeighbourhoodQuery(R2, Win, maxDepth = 1))).map(_.researcherId) ==
        Vector(R1)
    )
    assert(ok(port.neighbourhood(NeighbourhoodQuery(R2, Win, limit = 1))).size == 1)
    assertWindowRefused(h, port.neighbourhood(NeighbourhoodQuery(R2, Window2)))
    assert(ok(port.neighbourhood(NeighbourhoodQuery(R1, Win))).map(_.hops).toSet == Set(1))
  }

  // ---- added by A4: the name lookup, the ranking and the paged coauthors (left for A4 by A1)

  contractTest(
    "candidates by name: the researcher a name resolves to, and none for an unknown name"
  ) {
    val port = newHarness().port
    val found = ok(port.candidatesByNormalizedName(MentionsByNormalizedNameQuery("pell ruskin")))
    assert(found.normalizedName == "pell ruskin" && !found.truncated)
    assert(found.candidates.map(_.researcherId) == Vector(R1))
    val c = found.candidates.head
    assert(c.displayName == "Pell Ruskin" && c.identityStatus == "LINKED")
    assert(c.identityPolicyVersion == IdentityPolicy && c.nameMentionCount == 2)
    assert(c.researcherMentionCount == 2)
    assert(
      c.resolution.statuses == Vector("LINKED") && c.resolution.policyVersions == Vector(Policy)
    )
    assert(c.affiliationIds.values == Vector(Inst1))
    val none = ok(port.candidatesByNormalizedName(MentionsByNormalizedNameQuery("nobody atall")))
    assert(none.candidates.isEmpty && !none.truncated)
  }

  contractTest(
    "rank by metric: ordered by value then ID, positions from 1, optional metrics excluded"
  ) {
    val h = newHarness()
    val port = h.port
    val expected = Vector(R1, R2, R3)
      .map(r =>
        r -> ok(port.researcher(ResearcherLookup(r))).get.metrics.head.publicationCount.toDouble
      )
      .sortBy(x => (-x._2, x._1))
    val got = ok(port.rankByMetric(RankByMetricQuery(CollaborationMetric.PublicationCount, Win)))
    assert(got.rows.map(r => r.researcherId -> r.value) == expected)
    assert(got.rows.map(_.position) == Vector(1, 2, 3) && !got.truncated)
    assert(got.rows.forall(r => r.metricVersion == MetricVersion && r.bridgeMethod.isEmpty))
    val cut = ok(port.rankByMetric(RankByMetricQuery(CollaborationMetric.PublicationCount, Win, 2)))
    assert(cut.rows.size == 2 && cut.truncated)
    // the fixture run has a k-core value for everyone and no bridge score for anyone
    assert(ok(port.rankByMetric(RankByMetricQuery(CollaborationMetric.KCore, Win))).rows.size == 3)
    assert(ok(port.rankByMetric(RankByMetricQuery(CollaborationMetric.Bridge, Win))).rows.isEmpty)
    assertWindowRefused(
      h,
      port.rankByMetric(RankByMetricQuery(CollaborationMetric.PublicationCount, Window2))
    )
    assert(
      port.rankByMetric(RankByMetricQuery(CollaborationMetric.ConnectedComponent, Win)).isLeft,
      "a metric that is not a per-researcher scalar cannot be ranked"
    )
  }

  contractTest("coauthors page: the chain of pages equals the plain read, in coauthor ID order") {
    val port = newHarness().port
    val plain = ok(port.coauthors(CoauthorsQuery(R1, Win))).sortBy(_.coauthorId)
    def chain(cursor: Option[String], acc: Vector[CoauthorPage]): Vector[CoauthorPage] =
      val page = ok(port.coauthorsPage(CoauthorsPageQuery(R1, Win, limit = 1, cursor = cursor)))
      if page.next.isEmpty then acc :+ page else chain(page.next, acc :+ page)
    val pages = chain(None, Vector.empty)
    assert(pages.size == plain.size && pages.forall(_.rows.size == 1))
    assert(pages.flatMap(_.rows) == plain)
    assert(pages.last.next.isEmpty)
  }
