package scholarchain.rag.semantic

import scholarchain.core.model.{QueryOperation, YearWindow}
import scholarchain.rag.graph.{
  CommunityResult,
  PathOutcome,
  ResearcherMetricsResult,
  ResearcherOutcome,
  RetrievalReport,
  ShortestPathResult,
  WindowCell
}
import scholarchain.rag.pipeline.FrontEndResult
import scholarchain.rag.resolve.NameOutcome
import scholarchain.storage.vectors.{TopicIds, VectorIndexType}

/** The semantic indexes the runtime may query: a CLOSED list of the five Spark summary kinds. Each
  * case is bound to a storage [[VectorIndexType]], so the document type that routes a query comes
  * from this enum and never from the question or from a model.
  */
enum SemanticIndexKind(val index: VectorIndexType, val wire: String):
  /** Researcher profile summaries (`researcher-profile`). */
  case Profiles extends SemanticIndexKind(VectorIndexType.ResearcherProfile, "PROFILES")

  /** Community summaries (`community`). */
  case Communities extends SemanticIndexKind(VectorIndexType.CollaborationCommunity, "COMMUNITIES")

  /** Representative-paper summaries (`paper`). */
  case Papers extends SemanticIndexKind(VectorIndexType.PaperAbstract, "PAPERS")

  /** Topic descriptions (`topic`). */
  case Topics extends SemanticIndexKind(VectorIndexType.TopicInstitutionSummary, "TOPICS")

  /** Collaboration-path summaries (`collaboration-path`). */
  case Paths extends SemanticIndexKind(VectorIndexType.CollaborationPath, "PATHS")

  def documentType: String = index.documentType

/** Which semantic indexes an operation may consult for DESCRIPTIVE context. The mapping is a fixed
  * table over the plan's closed operation enum: it is never read from text. An operation absent
  * from the table (every graph-only operation) gets no semantic query.
  *
  * Justification of the optional rows (the work order asks for it): SHORTEST_PATH may add the
  * collaboration-path summary of a path the graph search FOUND, and COMMUNITY_COMPARISON may add
  * the community summaries of the communities the graph result names. Both are descriptive only;
  * the path, the communities and every number come from the graph evidence. Other graph operations
  * get none: a ranking, a team size, a coauthor list or a component lookup has no summary whose
  * text would add something an answer may state.
  */
object SemanticIndexSelection:
  val table: Map[QueryOperation, Vector[SemanticIndexKind]] = Map(
    QueryOperation.SemanticExplanation -> Vector(
      SemanticIndexKind.Topics,
      SemanticIndexKind.Profiles,
      SemanticIndexKind.Communities,
      SemanticIndexKind.Papers,
      SemanticIndexKind.Paths
    ),
    QueryOperation.TopicFilter -> Vector(
      SemanticIndexKind.Topics,
      SemanticIndexKind.Profiles,
      SemanticIndexKind.Papers
    ),
    QueryOperation.ShortestPath -> Vector(SemanticIndexKind.Paths),
    QueryOperation.CommunityComparison -> Vector(SemanticIndexKind.Communities),
    QueryOperation.ResearcherRanking -> Vector.empty,
    QueryOperation.MaximumTeamSize -> Vector.empty,
    QueryOperation.DirectCoauthors -> Vector.empty,
    QueryOperation.ComponentLookup -> Vector.empty,
    QueryOperation.BridgeRanking -> Vector.empty,
    QueryOperation.TemporalComparison -> Vector.empty,
    QueryOperation.InstitutionFilter -> Vector.empty
  )

  def forOperation(op: QueryOperation): Vector[SemanticIndexKind] =
    table.getOrElse(op, Vector.empty)

  /** Operations with no deterministic evidence of their own: their whole answer is descriptive
    * context (a topic filter is context only, D-02 Q5).
    */
  val ContextOnlyOperations: Set[QueryOperation] =
    Set(QueryOperation.SemanticExplanation, QueryOperation.TopicFilter)

/** A community a graph result named, in the window of the stored metrics row. */
final case class CommunityRef(communityId: String, window: YearWindow)

/** A path the graph search FOUND (every hop verified). `graphPolicyVersion` is the policy version
  * of the stored edges, which is an input of the core `PathId`.
  */
final case class FoundPathRef(nodes: Vector[String], window: YearWindow, graphPolicyVersion: String)

/** What the semantic stage needs from the earlier stages.
  *
  * @param operations
  *   the operations that can run (resolver `Ready`; INSTITUTION_FILTER and every operation that
  *   awaits a clarification are absent)
  * @param windows
  *   the plan's windows; a window filter is used only when there is exactly one
  * @param researcherIds
  *   the researchers whose names resolved (never an ambiguous candidate)
  * @param namesGiven
  *   true if the plan lists any researcher name; with names given and none resolved, no unfiltered
  *   profile query is made
  * @param planTopics
  *   the plan's topic texts; only the ones that are topic IDs are used as filters directly
  * @param vectorLimit
  *   the plan's `limits.vectorLimit`
  */
final case class SemanticInput(
    question: String,
    operations: Vector[QueryOperation],
    windows: Vector[YearWindow],
    researcherIds: Vector[String],
    namesGiven: Boolean,
    planTopics: Vector[String],
    communities: Vector[CommunityRef],
    paths: Vector[FoundPathRef],
    vectorLimit: Int
):
  def contextOnly: Vector[QueryOperation] =
    operations.filter(SemanticIndexSelection.ContextOnlyOperations.contains)

object SemanticInput:
  /** The input from the front stages and the (optional) deterministic report. Communities and found
    * paths are read from the typed results of 9b: only stored community IDs and only verified
    * paths.
    */
  def from(planned: FrontEndResult.Planned, retrieval: Option[RetrievalReport]): SemanticInput =
    val plan = planned.planned.plan
    val readyOps = planned.resolution.ready.map(_.operation).toSet
    val results = retrieval.fold(Vector.empty[scholarchain.rag.graph.OperationResult])(_.results)
    def cellsOf(o: ResearcherOutcome): Vector[WindowCell] = o match
      case f: ResearcherOutcome.Found => f.cells
      case _ => Vector.empty
    val communities = results.flatMap {
      case m: ResearcherMetricsResult => m.researchers.flatMap(cellsOf)
      case c: CommunityResult => c.researchers.flatMap(cellsOf)
      case _ => Vector.empty
    }.flatMap {
      case WindowCell.Measured(w, metrics, _) =>
        metrics.communityId.map(CommunityRef(_, w)).toVector
      case _ => Vector.empty
    }.distinct
    val paths = results.flatMap {
      case s: ShortestPathResult =>
        s.outcome match
          case f: PathOutcome.Found =>
            f.hops.map(_.policyVersion).distinct.map(FoundPathRef(f.nodes, f.bounds.window, _))
          case _ => Vector.empty
      case _ => Vector.empty
    }.distinct
    SemanticInput(
      plan.question,
      plan.operations.filter(readyOps.contains),
      plan.windows,
      planned.resolution.outcomes.collect { case r: NameOutcome.Resolved => r.researcherId }
        .distinct,
      plan.researcherNames.nonEmpty,
      plan.topics,
      communities,
      paths,
      plan.limits.vectorLimit
    )

/** One planned vector query. `topicFiltered` means the topic IDs found for the TOPIC_FILTER
  * operation are applied as the `topicIds` filter (context only; D-02 Q5). `operations` are the
  * operations the call serves.
  */
final case class SemanticCall(
    kind: SemanticIndexKind,
    entityId: Option[String],
    window: Option[YearWindow],
    topicFiltered: Boolean,
    operations: Vector[QueryOperation]
):
  def sameQuery(o: SemanticCall): Boolean =
    kind == o.kind && entityId == o.entityId && window == o.window &&
      topicFiltered == o.topicFiltered

/** Plans the vector queries from a [[SemanticInput]]: a pure function of typed values. Order is the
  * priority order (the call budget cuts from the end): topic descriptions, profiles per resolved
  * researcher, topic-filtered profiles, communities, papers, topic-filtered papers, paths. Calls
  * that ask the same thing are merged and keep every operation they serve.
  */
object SemanticCallPlanner:
  def plan(in: SemanticInput): Vector[SemanticCall] =
    val wants: Map[SemanticIndexKind, Vector[QueryOperation]] =
      in.operations.flatMap(op => SemanticIndexSelection.forOperation(op).map(_ -> op))
        .groupMap(_._1)(_._2)
    def ops(k: SemanticIndexKind): Vector[QueryOperation] = wants.getOrElse(k, Vector.empty)
    val single: Option[YearWindow] = Option.when(in.windows.size == 1)(in.windows.head)
    val topicOps = Vector(QueryOperation.TopicFilter)

    val topics = Option.when(wants.contains(SemanticIndexKind.Topics))(
      SemanticCall(SemanticIndexKind.Topics, None, None, false, ops(SemanticIndexKind.Topics))
    ).toVector

    val profileOps = ops(SemanticIndexKind.Profiles)
    val byResearcher = profileOps.filterNot(topicOps.contains)
    val profiles: Vector[SemanticCall] =
      if byResearcher.isEmpty then Vector.empty
      else if in.researcherIds.nonEmpty then
        in.researcherIds.map(id =>
          SemanticCall(SemanticIndexKind.Profiles, Some(id), single, false, byResearcher)
        )
      else if !in.namesGiven then
        Vector(SemanticCall(SemanticIndexKind.Profiles, None, single, false, byResearcher))
      else Vector.empty
    val topicProfiles = Option.when(profileOps.exists(topicOps.contains))(
      SemanticCall(SemanticIndexKind.Profiles, None, single, true, topicOps)
    ).toVector

    val communities = Option.when(wants.contains(SemanticIndexKind.Communities))(
      in.communities.map(c =>
        SemanticCall(
          SemanticIndexKind.Communities,
          Some(c.communityId),
          Some(c.window),
          false,
          ops(SemanticIndexKind.Communities)
        )
      )
    ).getOrElse(Vector.empty)

    val paperOps = ops(SemanticIndexKind.Papers)
    val papers = Option.when(paperOps.exists(o => !topicOps.contains(o)))(
      SemanticCall(
        SemanticIndexKind.Papers,
        None,
        None,
        false,
        paperOps.filterNot(topicOps.contains)
      )
    ).toVector
    val topicPapers = Option.when(paperOps.exists(topicOps.contains))(
      SemanticCall(SemanticIndexKind.Papers, None, None, true, topicOps)
    ).toVector

    val paths: Vector[SemanticCall] =
      if !wants.contains(SemanticIndexKind.Paths) then Vector.empty
      else
        in.paths.flatMap { p =>
          val orders = Vector(p.nodes, p.nodes.reverse).distinct
          orders.flatMap(ns =>
            scholarchain.core.ids.PathId.of(p.window, p.graphPolicyVersion, ns).toOption.map(id =>
              SemanticCall(
                SemanticIndexKind.Paths,
                Some(id),
                Some(p.window),
                false,
                ops(SemanticIndexKind.Paths)
              )
            )
          )
        }

    mergeSame(topics ++ profiles ++ topicProfiles ++ communities ++ papers ++ topicPapers ++ paths)

  private def mergeSame(calls: Vector[SemanticCall]): Vector[SemanticCall] =
    calls.foldLeft(Vector.empty[SemanticCall]) { (acc, c) =>
      acc.indexWhere(_.sameQuery(c)) match
        case -1 => acc :+ c
        case i =>
          acc.updated(i, acc(i).copy(operations = (acc(i).operations ++ c.operations).distinct))
    }

  /** Topic IDs the plan already names as IDs (`openalex:T...`), in plan order. Free-text topics are
    * not IDs and are never turned into one here.
    */
  def directTopicIds(in: SemanticInput): Vector[String] =
    in.planTopics.filter(TopicIds.isTopicId).distinct
