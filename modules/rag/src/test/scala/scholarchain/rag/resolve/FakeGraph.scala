package scholarchain.rag.resolve

import scala.collection.mutable

import scholarchain.core.model.{QueryLimits, QueryOperation, OperationTarget, Provenance, QueryPlan}
import scholarchain.core.model.{RecordKind, SchemaVersions, SourceType, YearWindow}
import scholarchain.rag.TestSupport
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.*

/** A read port over scripted data, for the resolver tests. It implements the real `GraphReadPort`
  * trait, orders and cuts name candidates the way the storage port does (most name mentions first,
  * then researcher ID; one extra row tells that the list was cut), and records every call. The
  * strict decoding of real Neptune rows is covered by the storage tests, not here.
  */
final class FakeGraph extends GraphReadPort:
  var candidatesByKey: Map[String, Vector[NameCandidate]] = Map.empty
  var researchers: Map[String, ResearcherView] = Map.empty
  var coauthorsOf: Map[String, Either[StorageError, Vector[CoauthorView]]] = Map.empty
  var nameErrors: Map[String, StorageError] = Map.empty
  var throwOnName: Boolean = false

  val nameQueries: mutable.ArrayBuffer[MentionsByNormalizedNameQuery] = mutable.ArrayBuffer.empty
  val coauthorQueries: mutable.ArrayBuffer[CoauthorsQuery] = mutable.ArrayBuffer.empty
  val researcherQueries: mutable.ArrayBuffer[ResearcherLookup] = mutable.ArrayBuffer.empty
  val otherCalls: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  def totalCalls: Int = nameQueries.size + coauthorQueries.size + researcherQueries.size

  def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]] =
    researcherQueries += q
    Right(researchers.get(q.researcherId))

  def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]] =
    coauthorQueries += q
    coauthorsOf.getOrElse(q.researcherId, Right(Vector.empty)).map(_.take(q.limit))

  def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]] =
    otherCalls += "coauthorEdge"
    Left(StorageError.InvalidArgument("unused by the resolver"))

  def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]] =
    otherCalls += "neighbourhood"
    Left(StorageError.InvalidArgument("unused by the resolver"))

  def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers] =
    otherCalls += "rankByMetric"
    Left(StorageError.InvalidArgument("unused by the resolver"))

  def candidatesByNormalizedName(
      q: MentionsByNormalizedNameQuery
  ): Either[StorageError, NameCandidates] =
    nameQueries += q
    if throwOnName then throw new IllegalStateException("boom")
    nameErrors.get(q.normalizedName) match
      case Some(e) => Left(e)
      case None =>
        val all = candidatesByKey.getOrElse(q.normalizedName, Vector.empty)
          .sortBy(c => (-c.nameMentionCount, c.researcherId))
        Right(NameCandidates(q.normalizedName, q.limit, all.take(q.limit), all.size > q.limit))

object FakeGraph:
  def rid(n: Int): String = "scr:v2:" + f"$n%032x"

  def ids(values: String*): BoundedIds = BoundedIds(values.toVector.sorted, values.distinct.size)

  def candidate(
      n: Int,
      name: String = "Pell Ruskin",
      identityStatus: String = "LINKED",
      statuses: Vector[String] = Vector("LINKED"),
      outcomes: Vector[String] = Vector("ACCEPTED"),
      nameMentions: Long = 2,
      totalMentions: Long = 2,
      minConfidence: Double = 0.9,
      maxConfidence: Double = 0.9,
      authors: BoundedIds = BoundedIds(Vector.empty, 0),
      orcids: BoundedIds = BoundedIds(Vector.empty, 0),
      affiliations: BoundedIds = BoundedIds(Vector.empty, 0)
  ): NameCandidate =
    NameCandidate(
      rid(n),
      name,
      identityStatus,
      "identity-test-v1",
      totalMentions,
      nameMentions,
      ResolutionSummary(statuses, outcomes, Vector("er-test-v1"), minConfidence, maxConfidence),
      authors,
      orcids,
      affiliations
    )

  def view(n: Int, name: String = "Pell Ruskin", status: String = "LINKED"): ResearcherView =
    ResearcherView(rid(n), name, "identity-test-v1", status, 3L, Vector("dblp"), Vector.empty)

  def coauthor(
      id: Int,
      name: String,
      joint: Long,
      window: YearWindow = YearWindow(2015, 2019)
  ): CoauthorView =
    CoauthorView(
      rid(id),
      name,
      CoauthorLink(
        s"ge:v1:${f"$id%032x"}",
        window,
        joint,
        2015,
        2018,
        "graph-test-v1",
        Vector.empty,
        EvidencePointer("coauthor_edges", s"k$id")
      )
    )

  def plan(
      names: Vector[String],
      targets: Vector[OperationTarget],
      operations: Vector[QueryOperation],
      windows: Vector[YearWindow] = Vector.empty
  ): QueryPlan =
    QueryPlan(
      "q-test",
      "a question",
      operations,
      targets,
      names,
      windows,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      QueryLimits(100, 10, 4),
      SchemaVersions.QueryPlanVersion,
      Provenance(
        SourceType.Scholarchain,
        "q-test",
        "2024-06-01",
        TestSupport.RunId,
        RecordKind.QueryPlan.current,
        None,
        Some("query-planner-v1"),
        Some("v1"),
        None
      )
    )

  def opTarget(
      op: QueryOperation,
      names: Vector[String] = Vector.empty
  ): OperationTarget = OperationTarget(op, names, None, None)
end FakeGraph
