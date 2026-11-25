# Agent report 34: rag-engineer, work order rag-r5 (Phase 15, change set 2: retrieval-evaluation API for experiment E)

The orchestrator archived this final report from the subagent hand-back (lightly condensed; the full API is kept).

Results label (M5): FIXTURE. STATUS: COMPLETE (module scope; sbt check, benchmark and groundedness suites not run). BLOCKED-ON OWNER: none.

## Files (modules/rag/)
Created: src/main/scala/scholarchain/rag/evaluation/RetrievalEvaluation.scala (types); RetrievalEvaluator.scala (logic); src/main/scala/scholarchain/rag/pipeline/RetrievalFlow.scala (shared graph retrieval, semantic retrieval and builder flow, private[rag]); src/test/scala/scholarchain/rag/evaluation/RetrievalEvaluatorSpec.scala (20 tests).
Modified: pipeline/QueryPipeline.scala (RETRIEVE block calls `RetrievalFlow.run(..., Scope.Both)`; two unused imports removed; behaviour unchanged, all pipeline tests pass); plan/QueryPlannerAgent.scala (public `planFromReply(replyJson, queryId, question, run): Either[Vector[Rejection], PlannedQuery]`; validation moved into private `validated`, also used by the model-reply path). No prompts/** change.

## Commands (output seen by the agent; flags `-batch -Dsbt.server.forcestart=true`)
`rag/compile` exit 0 (two pre-existing unused-parameter warnings on `req`, QueryPipeline.scala:370, :795). First `RetrievalEvaluatorSpec` run 14/19 pass, 5 fail (three wrong expectations, two real findings); after fixes 20/20. `rag/Test/scalafmt rag/scalafmt rag/scalafmtCheckAll rag/test`: Total 763, Suites 55, succeeded 763, failed 0, [success]. `rag/scalafmtCheckAll rag/Test/scalafmtCheck`: [success] x2.

Findings: (1) GRAPH_PATH evidence IDs vary between runs (path item text holds `elapsedMs`, hashed into the evidence ID; pre-existing, not changed); tests use a step clock; qrels must key on identifier lists, not evidence IDs. (2) `abstentionReason` empty whenever any operation can run; added per-operation `OperationNote(operation, status)` with EVIDENCED, CONTEXT_ONLY, NOT_READY, NOT_SUPPORTED, EVIDENCE_OVER_BUDGET, EVIDENCE_REFUSED, NO_GRAPH_RETRIEVAL, NO_EVIDENCE.

Coverage: each mode on fixture fakes; VECTOR_ONLY on a ranking plan empty; FUSED evidence IDs and semantic scores equal a real QueryPipeline run's builder input (planner and scripted plans); planner vs scripted identical, model called once only for the planner source; deterministic repeat; three modes in one call equal separate calls; graph ties by researcher ID; equal vector distances by CanonicalOrder of summary ID; bounds (k=0, k > max, blank/over-long question, duplicate/empty modes, K cut with total/truncated, deadline timeout); scripted-plan refusals (operation outside enum, extra `cypher`, ungrounded name, query-syntax topic, non-JSON, empty, duplicate keys, over-bound); ambiguous name not chosen, path op NOT_READY; graph outage GRAPH_UNAVAILABLE; vector outage visible with graph side unchanged; one planner call for three modes.

## API (package scholarchain.rag.evaluation)
```scala
final class RetrievalEvaluator(planner: QueryPlannerAgent, graph: GraphPortProvider,
  semantic: SemanticContextAgent, builder: EvidenceBuilderAgent, limits: RuntimeLimits,
  snapshot: String, val bounds: EvaluationBounds, nanoTime: () => Long = System.nanoTime):
  def evaluate(question: String, mode: RetrievalMode, k: Int,
      plan: PlanSource = PlanSource.Planner): Either[EvaluationFailure, RetrievalEvaluation]
  def evaluate(req: EvaluationRequest): Either[EvaluationFailure, Vector[RetrievalEvaluation]]
final case class EvaluationRequest(question: String, modes: Vector[RetrievalMode], k: Int,
  plan: PlanSource = PlanSource.Planner)
sealed trait PlanSource; PlanSource.Planner; PlanSource.Scripted(replyJson: String)
enum RetrievalMode(wire): GraphOnly "GRAPH_ONLY", VectorOnly "VECTOR_ONLY", Fused "FUSED"  // RetrievalMode.parse(wire)
EvaluationBounds.of(maxK, deadlineMs) / EvaluationBounds.fromLimits(limits, modes = 3): Either[Vector[String], EvaluationBounds]
```
`fromLimits`: maxK = query.max_graph_limit; deadlineMs = runtime.stage_timeout_ms * 4 * modes (no new config key). Build from the same wired planner, graph provider, semantic agent and builder as the pipeline; no stores, synthesis agent or write ports.
Result `RetrievalEvaluation`: mode, k, queryId, planOrigin (PLANNER|SCRIPTED), planHash, operations: Vector[OperationNote], graphRunId, vectorRunId, snapshot, resolvedResearcherIds, abstentionReason, evidence: Vector[RankedEvidence], evidenceTotal, researchers, works, summaries: RankedList(kind, items, total; ids, truncated), metricVersions, semantic: SemanticNote(upstream, servedCalls, failedCalls, skippedCalls, withheldItems, droppedItems, modelMismatch). `RankedId(rank, id, kind, side, score: Option[Double], scoreKind, evidenceIds)`; `RankedEvidence(rank, evidenceId, evidenceType, evidenceKind, side, role IDENTITY|RESULT, score, scoreKind)`. Failures `EvaluationFailure(code, fixed message)`: EVAL_INVALID_REQUEST, PLANNER_* (PlanFailed), EVAL_PLAN_REJECTED, GRAPH_UNAVAILABLE, EVIDENCE_BUILD_FAILED, EVAL_TIMED_OUT; suggested HTTP 400 / 503 / 504 / 502.
Stable qrels IDs: researchers RESEARCHER_ID (`scr:v2:...`), works WORK_ID (`scw:v1:...` or DOI-based), summaries SUMMARY_ID (`chk:v1:...`); rank 1-based, de-duplicated (first wins), cut at K; total before the cut; researchers EXCLUDE the question's own resolved subjects (path question: intermediates). Graph score None (deterministic evidence order); semantic score = vector distance (smaller nearer).
Mode semantics: GRAPH_ONLY graph only, no vector call; VECTOR_ONLY pure ablation (no graph retrieval, so no path/community feeds the vector query; rankings/team size/coauthors/components give empty lists; resolver still reads the graph for names); FUSED the pipeline's bundle in bundle order (graph first, then semantic nearest first), not RRF/weighted (law 4).
Recommendation for E: `PlanSource.Scripted` per question (strict parse, schema allowlist, bounds, grounding; no planner variance, no model call); optional separate `PlanSource.Planner` pass measures planner quality; pass all three modes in one EvaluationRequest. Bounds: K refused outside 1..maxK; question and scripted plan capped by prompt_budget_chars; deadline checked between stages. Scripted plan provenance records the planner's model version though no model ran.

## Handoff
service-engineer: authenticated, read-only, default-disabled route wiring RetrievalEvaluator; optionally domain-engineer config key for evaluation maxK. experiment-engineer: Scripted plans, three modes per call, identifier lists as qrels keys, OperationNote/SemanticNote to classify empties.
