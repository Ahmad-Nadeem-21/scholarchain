package scholarchain.rag.pipeline

import scholarchain.core.model.StageAudit
import scholarchain.rag.plan.{PlannedQuery, PlannerFailure, QueryPlannerAgent}
import scholarchain.rag.resolve.{OperationReadiness, ResearcherResolverAgent, ResolutionReport}

/** The first two stages of a query, PLAN then RESOLVE, with typed results (Phase 9, step 9a). The
  * later stages (metrics, paths, communities, semantic context, evidence, synthesis, verification,
  * audit) take a [[FrontEndResult.Planned]] and use only its `ready` operations; they are added in
  * steps 9b to 9d.
  */
sealed trait FrontEndResult:
  /** The stage audits made so far, in stage order. */
  def audits: Vector[StageAudit]

  /** The reason code for an abstaining answer, if the whole query must abstain; None when at least
    * one operation can proceed.
    */
  def abstentionReason: Option[String]

object FrontEndResult:
  /** No plan: the answer abstains and says the question could not be understood. */
  final case class PlanFailed(failure: PlannerFailure, planAudit: StageAudit)
      extends FrontEndResult:
    def audits: Vector[StageAudit] = Vector(planAudit)
    def abstentionReason: Option[String] = Some(failure.code)

  /** A plan and the resolver's decision per operation. Operations in `resolution.ready` can run;
    * every other operation abstains with its candidates or its not-supported reason.
    */
  final case class Planned(
      planned: PlannedQuery,
      resolution: ResolutionReport,
      planAudit: StageAudit
  ) extends FrontEndResult:
    def audits: Vector[StageAudit] = Vector(planAudit, resolution.audit)

    def abstentionReason: Option[String] =
      if resolution.ready.nonEmpty then None
      else if resolution.readiness.forall(_.isInstanceOf[OperationReadiness.NotSupported]) then
        Some(FrontEndResult.NotSupportedCode)
      else Some(FrontEndResult.IdentityNotResolvedCode)

  val NotSupportedCode: String = "OPERATION_NOT_SUPPORTED"
  val IdentityNotResolvedCode: String = "IDENTITY_NOT_RESOLVED"

/** Runs the planner, then (only for a plan) the resolver. */
final class QueryFrontEnd(planner: QueryPlannerAgent, resolver: ResearcherResolverAgent):
  def run(queryId: String, question: String, run: RunContext): FrontEndResult =
    val planResult = planner.plan(queryId, question, run)
    planResult.outcome match
      case Left(failure) => FrontEndResult.PlanFailed(failure, planResult.audit)
      case Right(planned) =>
        FrontEndResult.Planned(planned, resolver.resolve(planned.plan, run), planResult.audit)
