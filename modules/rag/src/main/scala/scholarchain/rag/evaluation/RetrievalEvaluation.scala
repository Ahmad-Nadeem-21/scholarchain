package scholarchain.rag.evaluation

import scholarchain.rag.pipeline.RuntimeLimits

/** The retrieval tiers a retrieval evaluation reports (experiment E: graph-only, S3-Vectors-only,
  * fused). The mode only selects which tiers RUN and which side of the evidence bundle is reported;
  * it never changes how a tier retrieves.
  */
enum RetrievalMode(val wire: String):
  /** Deterministic graph retrieval only. No vector call is made. The list is the graph side of the
    * evidence bundle (identity items included, marked [[EvidenceRole.Identity]]).
    */
  case GraphOnly extends RetrievalMode("GRAPH_ONLY")

  /** Semantic retrieval only, with no graph retrieval and therefore no graph-derived input (no
    * found path, no community ID reaches the vector query). Operations with no semantic index in
    * the fixed selection table (rankings, team size, coauthors, components, ...) therefore have no
    * vector query and give an empty list: that is the pipeline's own behaviour without graph
    * evidence, not an error. The resolver still reads the graph (names to researcher IDs).
    */
  case VectorOnly extends RetrievalMode("VECTOR_ONLY")

  /** What the query pipeline's evidence builder receives: graph retrieval, then semantic retrieval
    * fed by it, then the bundle. The list is the bundle in bundle order: graph evidence first, then
    * semantic context nearest first. No score fusion is done (the pipeline fuses by keeping the two
    * lists separate, law 4), so this is not a reciprocal-rank or weighted fusion.
    */
  case Fused extends RetrievalMode("FUSED")

object RetrievalMode:
  def parse(wire: String): Option[RetrievalMode] = values.find(_.wire == wire)

/** What an identifier of a ranked list names (the qrels key space). */
enum RankedIdKind(val wire: String):
  /** A canonical researcher ID (`scr:v2:...`). */
  case ResearcherId extends RankedIdKind("RESEARCHER_ID")

  /** A canonical work ID (`scw:v1:...` or a DOI-based stable work ID). */
  case WorkId extends RankedIdKind("WORK_ID")

  /** A semantic summary (chunk) ID (`chk:v1:...`): one retrievable description in S3 Vectors. */
  case SummaryId extends RankedIdKind("SUMMARY_ID")

/** The tier an item came from. */
enum RetrievalSide(val wire: String):
  case Graph extends RetrievalSide("GRAPH")
  case Semantic extends RetrievalSide("SEMANTIC")

/** IDENTITY items are the resolver's IDENTITY_MATCH evidence of the question's own names: they say
  * who the question is about and are not retrieved answers. Everything else is RESULT.
  */
enum EvidenceRole(val wire: String):
  case Identity extends EvidenceRole("IDENTITY")
  case Result extends EvidenceRole("RESULT")

/** Where the plan comes from. */
enum PlanOrigin(val wire: String):
  case Planner extends PlanOrigin("PLANNER")
  case Scripted extends PlanOrigin("SCRIPTED")

/** Where a plan comes from for one evaluation. */
sealed trait PlanSource

object PlanSource:
  /** The planner LLM plans the question (as the pipeline does). Planner variance is in the result.
    */
  case object Planner extends PlanSource

  /** A precomputed plan: a `query-planner-output-v2` JSON document, the same flat document the
    * planner model writes. It goes through the same strict parse, closed schema (the operations
    * allowlist), core plan validation, runtime bounds and grounding in the question; a plan that
    * fails is refused ([[EvaluationFailure.PlanRejected]]), never repaired. No model call is made.
    */
  final case class Scripted(replyJson: String) extends PlanSource

/** One evaluation.
  *
  * @param k
  *   the most items in each returned list, 1 to the evaluator's `maxK`
  */
final case class EvaluationRequest(
    question: String,
    modes: Vector[RetrievalMode],
    k: Int,
    plan: PlanSource = PlanSource.Planner
)

/** One identifier of a ranked list.
  *
  * @param rank
  *   1-based position after de-duplication (the first occurrence wins)
  * @param score
  *   the vector DISTANCE (smaller is nearer) for a semantic hit; None for graph items (graph
  *   evidence has no retrieval score, its rank is the deterministic order of the evidence)
  * @param scoreKind
  *   `vector-distance` when `score` is set
  * @param evidenceIds
  *   every evidence item in the evaluated list that names this identifier
  */
final case class RankedId(
    rank: Int,
    id: String,
    kind: RankedIdKind,
    side: RetrievalSide,
    score: Option[Double],
    scoreKind: Option[String],
    evidenceIds: Vector[String]
)

/** A ranked list of one identifier kind. `total` is the length before the cut at K. */
final case class RankedList(kind: RankedIdKind, items: Vector[RankedId], total: Int):
  def ids: Vector[String] = items.map(_.id)
  def truncated: Boolean = total > items.size

/** One evidence item of the evaluated side(s), in bundle order. */
final case class RankedEvidence(
    rank: Int,
    evidenceId: String,
    evidenceType: String,
    evidenceKind: Option[String],
    side: RetrievalSide,
    role: EvidenceRole,
    score: Option[Double],
    scoreKind: Option[String]
)

/** What the evidence builder decided for one plan operation, in plan order, so an empty list can be
  * told apart: `status` is one of EVIDENCED, CONTEXT_ONLY, NOT_READY (a name is ambiguous or not
  * resolved: the operation abstains), NOT_SUPPORTED, EVIDENCE_OVER_BUDGET, EVIDENCE_REFUSED,
  * NO_GRAPH_RETRIEVAL (the graph tier did not run or gave no report) or NO_EVIDENCE.
  */
final case class OperationNote(operation: String, status: String)

/** What the semantic tier did, so an outage is told apart from "no hits". */
final case class SemanticNote(
    upstream: String,
    servedCalls: Int,
    failedCalls: Int,
    skippedCalls: Int,
    withheldItems: Int,
    droppedItems: Int,
    modelMismatch: Boolean
)

/** The result of one mode.
  *
  * Identifier lists (the qrels key spaces), each ranked, de-duplicated and cut at K:
  *   - `researchers` (RESEARCHER_ID): the researchers the evaluated evidence names, in evidence
  *     order, WITHOUT the question's own resolved subjects (`resolvedResearcherIds`: they are who
  *     the question asks about, not retrieved answers). Graph: the `subjectIds` of RESULT items in
  *     bundle order (a ranking item lists its rows in rank order; a coauthor edge names the pair,
  *     so the subject drops out and the coauthor remains; a path names its end points). Semantic:
  *     the `researcher-profile` hits' entity.
  *   - `works` (WORK_ID): graph `representativeWorkIds` and `maximumTeamWorkIds`, and the entity of
  *     semantic `paper` hits.
  *   - `summaries` (SUMMARY_ID): the semantic hits' summary (chunk) IDs, nearest first (distance,
  *     then summary ID). Empty for GRAPH_ONLY.
  *
  * Stability. The identifier lists are stable for equal stores. EVIDENCE IDs of GRAPH_PATH items
  * are not: the item text holds the search's `elapsedMs` and the evidence ID hashes the text, so
  * the same question can give another path evidence ID on another run. Use the identifier lists,
  * not evidence IDs, as qrels keys across runs.
  *
  * `evidence` is the evaluated side(s) of the bundle itself (evidence IDs, not entities), cut at K.
  * For FUSED, `evidence.map(_.evidenceId)` (before the cut) is exactly
  * `bundle.graphEvidence ++ bundle.semanticContext` of the evidence builder.
  */
final case class RetrievalEvaluation(
    mode: RetrievalMode,
    k: Int,
    queryId: String,
    planOrigin: PlanOrigin,
    planHash: String,
    operations: Vector[OperationNote],
    graphRunId: String,
    vectorRunId: Option[String],
    snapshot: String,
    resolvedResearcherIds: Vector[String],
    abstentionReason: Option[String],
    evidence: Vector[RankedEvidence],
    evidenceTotal: Int,
    researchers: RankedList,
    works: RankedList,
    summaries: RankedList,
    metricVersions: Vector[String],
    semantic: SemanticNote
):
  def list(kind: RankedIdKind): RankedList = kind match
    case RankedIdKind.ResearcherId => researchers
    case RankedIdKind.WorkId => works
    case RankedIdKind.SummaryId => summaries

/** Why an evaluation produced nothing. Texts are fixed: no store, model or exception text. */
sealed trait EvaluationFailure:
  def code: String
  def message: String

object EvaluationFailure:
  final case class InvalidRequest(message: String) extends EvaluationFailure:
    val code = "EVAL_INVALID_REQUEST"

  /** The planner LLM produced no plan (`PlannerFailure.code`). */
  final case class PlanFailed(code: String) extends EvaluationFailure:
    def message: String = s"the question could not be turned into a plan [$code]"

  /** The scripted plan was refused; `codes` are `RejectionCode` wire values. */
  final case class PlanRejected(codes: Vector[String]) extends EvaluationFailure:
    val code = "EVAL_PLAN_REJECTED"
    def message: String = s"the scripted plan was refused: ${codes.mkString(", ")}"

  /** The graph or its store failed. Same meaning as the pipeline's `GRAPH_UNAVAILABLE`. */
  case object GraphUnavailable extends EvaluationFailure:
    val code = "GRAPH_UNAVAILABLE"
    val message = "The collaboration graph is not available."

  case object BuildFailed extends EvaluationFailure:
    val code = "EVIDENCE_BUILD_FAILED"
    val message = "The evidence could not be assembled."

  /** The evaluation passed its deadline; checked between stages. */
  final case class TimedOut(stage: String) extends EvaluationFailure:
    val code = "EVAL_TIMED_OUT"
    def message: String = s"the evaluation deadline passed before the $stage stage"

/** The bounds of one evaluation. `maxK` caps the list length a caller may ask for; `deadlineMs` is
  * a wall-clock bound checked BETWEEN stages (a stage in progress is bounded by its own stage
  * timeout and by the ports' timeouts).
  */
final case class EvaluationBounds private (maxK: Int, deadlineMs: Long)

object EvaluationBounds:
  /** Stages checked against the deadline: plan, resolve, then one per mode. Used by [[fromLimits]]
    * to size the deadline from the per-stage timeout.
    */
  private val StagesPerMode = 4

  def of(maxK: Int, deadlineMs: Long): Either[Vector[String], EvaluationBounds] =
    val problems = Vector(
      Option.when(maxK < 1)(s"maxK must be at least 1, was $maxK"),
      Option.when(deadlineMs < 1L)(s"deadlineMs must be at least 1, was $deadlineMs")
    ).flatten
    Either.cond(problems.isEmpty, new EvaluationBounds(maxK, deadlineMs), problems)

  /** Configured bounds: `maxK` is the plan's graph result limit (`query.max_graph_limit`), the
    * deadline is `runtime.stage_timeout_ms` for each of four stages per mode.
    */
  def fromLimits(limits: RuntimeLimits, modes: Int = 3): Either[Vector[String], EvaluationBounds] =
    of(limits.query.maxGraphLimit, limits.runtime.stageTimeoutMs.toLong * StagesPerMode * modes)
