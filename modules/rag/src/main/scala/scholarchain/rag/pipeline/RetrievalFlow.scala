package scholarchain.rag.pipeline

import scholarchain.rag.evidence.{
  BuildError,
  EvidenceBuildResult,
  EvidenceBuilderAgent,
  EvidenceInput
}
import scholarchain.rag.graph.{
  DeterministicRetrieval,
  GraphSession,
  RetrievalError,
  RetrievalReport
}
import scholarchain.rag.semantic.{SemanticContextAgent, SemanticInput, SemanticReport}

/** The RETRIEVE stages of one planned query, in ONE place: deterministic graph retrieval, semantic
  * retrieval, and the evidence builder. [[QueryPipeline]] and the read-only retrieval evaluation
  * ([[scholarchain.rag.evaluation.RetrievalEvaluator]]) both call [[RetrievalFlow.run]], so what
  * the evidence builder receives cannot differ between them.
  *
  * The flow reads the stores through the given ports only; it writes nothing.
  */
private[rag] object RetrievalFlow:

  /** Which retrieval tiers run. The query pipeline always uses [[Scope.Both]]. The other two exist
    * for the retrieval evaluation (ablation): a tier that is off is exactly what the pipeline
    * passes when that tier produced nothing (`None` graph report, [[SemanticReport.Empty]]).
    */
  enum Scope(val graph: Boolean, val semantic: Boolean):
    case Both extends Scope(true, true)
    case GraphOnly extends Scope(true, false)
    case VectorOnly extends Scope(false, true)

  sealed trait Outcome

  object Outcome:
    /** The graph or store failed (infrastructure): the pipeline ends the query FAILED with
      * `GRAPH_UNAVAILABLE`; `report` is the partial graph report, if any.
      */
    final case class GraphDown(report: Option[RetrievalReport]) extends Outcome

    /** The inputs the evidence builder received, and its result. */
    final case class Done(
        graph: Option[RetrievalReport],
        semantic: SemanticReport,
        built: Either[BuildError, EvidenceBuildResult]
    ) extends Outcome

  /** Runs graph retrieval (Ready operations only), semantic retrieval and the builder.
    *
    * @param front
    *   the plan and the resolver's decisions (infrastructure failure of the resolver is handled by
    *   the caller before this call)
    */
  def run(
      retrieval: DeterministicRetrieval,
      semantic: SemanticContextAgent,
      builder: EvidenceBuilderAgent,
      session: GraphSession,
      run: RunContext,
      front: FrontEndResult.Planned,
      scope: Scope
  ): Outcome =
    val resolution = front.resolution
    val retrieved: Either[RetrievalError, Option[RetrievalReport]] =
      if !scope.graph || resolution.ready.isEmpty then Right(None)
      else
        retrieval.execute(
          session,
          run,
          front.planned.plan,
          resolution.ready,
          resolution.evidence.size
        ).map(Some(_))
    retrieved match
      case Left(e) if e.infrastructure => Outcome.GraphDown(None)
      case Right(Some(r)) if r.infrastructureFailure => Outcome.GraphDown(Some(r))
      case _ =>
        val graphReport: Option[RetrievalReport] = retrieved.toOption.flatten
        val semanticReport: SemanticReport =
          if scope.semantic then semantic.retrieve(SemanticInput.from(front, graphReport), run)
          else SemanticReport.Empty
        Outcome.Done(
          graphReport,
          semanticReport,
          builder.build(EvidenceInput(front, graphReport, semanticReport, run))
        )
end RetrievalFlow
