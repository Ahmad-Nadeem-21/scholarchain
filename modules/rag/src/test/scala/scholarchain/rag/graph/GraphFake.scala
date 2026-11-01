package scholarchain.rag.graph

import scala.collection.mutable

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.{
  CollaborationMetric,
  OperationTarget,
  QueryOperation,
  QueryPlan,
  YearWindow
}
import scholarchain.rag.TestSupport
import scholarchain.rag.pipeline.{RunContext, RuntimeLimits}
import scholarchain.rag.plan.PlannerTestSupport
import scholarchain.rag.resolve.FakeGraph
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.*

/** A read port over scripted researchers and edges. It implements the real `GraphReadPort` trait
  * and follows the storage port's documented behaviour: a window outside `served` is refused with
  * `WindowNotServed` before any data is read, coauthors are ordered by joint publications
  * descending then ID, a ranking is ordered by value descending then ID and leaves out researchers
  * without the (optional) metric, and every call is recorded. The strict decoding of real rows is
  * covered by the storage tests and by the executor-backed spec.
  */
final class GraphFake(
    val runId: String = TestSupport.RunId,
    val served: Vector[YearWindow] = Vector(GraphFake.W1, GraphFake.W2)
) extends GraphReadPort:
  import GraphFake.*

  val researchers: mutable.LinkedHashMap[String, ResearcherView] = mutable.LinkedHashMap.empty
  val edges: mutable.ArrayBuffer[StoredEdge] = mutable.ArrayBuffer.empty

  val log: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
  val coauthorLimits: mutable.ArrayBuffer[Int] = mutable.ArrayBuffer.empty
  val rankQueries: mutable.ArrayBuffer[RankByMetricQuery] = mutable.ArrayBuffer.empty
  val callTimeouts: mutable.ArrayBuffer[Long] = mutable.ArrayBuffer.empty

  /** Called before every port call with its kind (a test moves a clock or a provider here). */
  var onCall: String => Unit = _ => ()

  /** An error returned by every call of that kind (`researcher`, `coauthors`, ...). */
  var failing: Map[String, StorageError] = Map.empty

  /** The edge the next `coauthorEdge` calls hide (to model a path hop the store does not confirm).
    */
  var hiddenEdges: Set[String] = Set.empty
  var throwOn: Option[String] = None

  def calls: Int = log.size
  def count(kind: String): Int = log.count(_ == kind)

  def addResearcher(
      n: Int,
      name: String,
      metrics: Vector[WindowMetricsView] = Vector.empty,
      status: String = "LINKED"
  ): String =
    val v = ResearcherView(rid(n), name, "identity-test-v1", status, 3L, Vector("dblp"), metrics)
    researchers(v.researcherId) = v
    v.researcherId

  def addEdge(a: Int, b: Int, window: YearWindow = W1, joint: Long = 1): StoredEdge =
    val (x, y) = CanonicalOrder.pair(rid(a), rid(b)).toOption.get
    val e = StoredEdge(x, y, link(x, y, window, joint))
    edges += e
    e

  private def enter(kind: String): Option[StorageError] =
    log += kind
    onCall(kind)
    if throwOn.contains(kind) then throw new IllegalStateException("boom")
    failing.get(kind)

  private def notServed(w: YearWindow): Option[StorageError] =
    if served.contains(w) then None
    else Some(StorageError.WindowNotServed(w.key, runId, served.map(_.key)))

  private def nameOf(id: String): String = researchers.get(id).fold(id)(_.displayName)

  def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]] =
    callTimeouts += q.timeoutMillis
    enter("researcher").orElse(q.window.flatMap(notServed)) match
      case Some(e) => Left(e)
      case None =>
        Right(researchers.get(q.researcherId).map { v =>
          v.copy(metrics = q.window.fold(v.metrics)(w => v.metrics.filter(_.window == w)))
        })

  def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]] =
    callTimeouts += q.timeoutMillis
    coauthorLimits += q.limit
    enter("coauthors").orElse(notServed(q.window)) match
      case Some(e) => Left(e)
      case None =>
        Right(
          edges.toVector
            .filter(e =>
              e.link.window == q.window && (e.a == q.researcherId || e.b == q.researcherId)
            )
            .map(e => (if e.a == q.researcherId then e.b else e.a) -> e.link)
            .sortBy((other, l) => (-l.jointPublicationCount, other))
            .take(q.limit)
            .map((other, l) => CoauthorView(other, nameOf(other), l))
        )

  def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]] =
    callTimeouts += q.timeoutMillis
    enter("coauthorEdge").orElse(notServed(q.window)) match
      case Some(e) => Left(e)
      case None =>
        val (x, y) = CanonicalOrder.pair(q.researcherA, q.researcherB).toOption.get
        Right(
          edges.find(e => e.a == x && e.b == y && e.link.window == q.window)
            .filterNot(e => hiddenEdges.contains(e.link.edgeId))
            .map(e => CoauthorEdgeView(e.a, e.b, e.link))
        )

  def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]] =
    enter("neighbourhood")
    Left(StorageError.InvalidArgument("not used by the runtime agents"))

  def candidatesByNormalizedName(
      q: MentionsByNormalizedNameQuery
  ): Either[StorageError, NameCandidates] =
    enter("candidatesByNormalizedName")
    Left(StorageError.InvalidArgument("not used by the retrieval agents"))

  def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers] =
    rankQueries += q
    callTimeouts += q.timeoutMillis
    enter("rankByMetric").orElse(notServed(q.window)) match
      case Some(e) => Left(e)
      case None =>
        val rows = researchers.values.toVector.flatMap { r =>
          r.metrics.find(_.window == q.window).flatMap(m => value(q.metric, m).map(v => (r, m, v)))
        }.sortBy((r, _, v) => (-v, r.researcherId))
        Right(
          RankedResearchers(
            q.metric,
            q.window,
            q.limit,
            rows.take(q.limit).zipWithIndex.map { case ((r, m, v), i) =>
              RankedResearcher(
                i + 1,
                r.researcherId,
                r.displayName,
                v,
                m.metricVersion,
                if q.metric == CollaborationMetric.Bridge then m.bridgeMethod else None
              )
            },
            rows.size > q.limit
          )
        )

  private def value(metric: CollaborationMetric, m: WindowMetricsView): Option[Double] =
    metric match
      case CollaborationMetric.PublicationCount => Some(m.publicationCount.toDouble)
      case CollaborationMetric.DistinctCoauthorCount => Some(m.distinctCoauthorCount.toDouble)
      case CollaborationMetric.TotalCoauthorOccurrences =>
        Some(m.totalCoauthorOccurrences.toDouble)
      case CollaborationMetric.AverageCoauthorsPerPaper => Some(m.averageCoauthorsPerPaper)
      case CollaborationMetric.MaximumCoauthorsOnOnePaper =>
        Some(m.maximumCoauthorsOnOnePaper.toDouble)
      case CollaborationMetric.WeightedDegree => Some(m.weightedDegree)
      case CollaborationMetric.Bridge => m.bridgeScore
      case CollaborationMetric.KCore => m.coreness.map(_.toDouble)
      case _ => None
end GraphFake

object GraphFake:
  val W1: YearWindow = YearWindow(2015, 2019)
  val W2: YearWindow = YearWindow(2020, 2024)
  val W3: YearWindow = YearWindow(2010, 2014)

  def rid(n: Int): String = FakeGraph.rid(n)

  final case class StoredEdge(a: String, b: String, link: CoauthorLink)

  def link(a: String, b: String, window: YearWindow, joint: Long): CoauthorLink =
    val key = scholarchain.core.ids.Digest.fields("test-edge", Seq(a, b, window.key))
    val id = "cae:v1:" + key
    CoauthorLink(
      id,
      window,
      joint,
      window.startYear,
      window.endYear,
      "graph-test-v1",
      Vector("scw:v1:" + key),
      EvidencePointer("coauthor_edges", id)
    )

  /** Window metrics with every stored field set; the optional ones can be left out. */
  def metrics(
      window: YearWindow = W1,
      p: Long = 5,
      c: Long = 3,
      t: Long = 9,
      a: Double = 2.5,
      m: Long = 4,
      w: Double = 6.0,
      component: String = "cmp:v1:" + "1" * 32,
      componentSize: Long = 40,
      inLargest: Boolean = true,
      community: Option[String] = Some("cmty:v1:" + "2" * 32),
      communitySize: Option[Long] = Some(12),
      bridge: Option[Double] = Some(0.25),
      bridgeMethod: Option[String] = Some("betweenness-test-v1"),
      coreness: Option[Long] = Some(3),
      crossDegree: Long = 2,
      crossWeight: Long = 3,
      otherCommunities: Long = 1,
      maxTeamWorkIds: Vector[String] = Vector("scw:v1:" + "a" * 32),
      oversize: Long = 0,
      metricVersion: String = "metrics-test-v1"
  ): WindowMetricsView =
    WindowMetricsView(
      window,
      p,
      c,
      t,
      a,
      m,
      w,
      component,
      metricVersion,
      community,
      bridge,
      bridgeMethod,
      coreness,
      componentSize,
      inLargest,
      communitySize,
      crossDegree,
      crossWeight,
      otherCommunities,
      maxTeamWorkIds.size.toLong,
      oversize,
      maxTeamWorkIds
    )

  val Run: RunContext = PlannerTestSupport.Run

  def limits(env: Map[String, String] = Map.empty): RuntimeLimits = PlannerTestSupport.limits(env)

  def session(g: GraphFake): GraphSession =
    GraphSession.of(g, g.runId, g.served.map(_.key))

  def context(
      g: GraphFake,
      lim: RuntimeLimits = limits(),
      evidenceBudget: Int = 1000,
      clock: () => Long = () => 0L
  ): RetrievalContext =
    RetrievalContext
      .open(
        session(g),
        RunContext(g.runId, "2024-06-01"),
        lim,
        new EvidenceBudget(evidenceBudget),
        clock
      )
      .fold(e => sys.error(e.message), identity)

  def plan(
      op: QueryOperation,
      names: Vector[String] = Vector.empty,
      windows: Vector[YearWindow] = Vector(W1),
      metric: Option[CollaborationMetric] = None,
      resultLimit: Option[Int] = None
  ): QueryPlan =
    FakeGraph.plan(
      names,
      Vector(OperationTarget(op, names, metric, resultLimit)),
      Vector(op),
      windows
    )

  def ready(op: QueryOperation, ids: String*): scholarchain.rag.resolve.OperationReadiness.Ready =
    scholarchain.rag.resolve.OperationReadiness.Ready(op, ids.toVector)
end GraphFake
