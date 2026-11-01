package scholarchain.rag.pipeline

import scholarchain.core.config.{QueryBounds, RuntimeBounds}
import scholarchain.core.model.QueryLimits

/** The identity of the graph run a query is answered from, supplied by the caller (the service
  * reads it from the graph's current-run pointer). It goes into the provenance of every record the
  * front stages make.
  *
  * @param runId
  *   stable run ID (`run:v1:...`) of the run manifest that produced the graph
  * @param snapshot
  *   the snapshot label of that run's inputs
  */
final case class RunContext(runId: String, snapshot: String)

/** Every bound the runtime stages read, taken from configuration (`Settings.runtimeBounds`,
  * `Settings.queryBounds`, `GraphSettings.maxWindows`). Nothing here has a default: a deployment
  * (or a test) passes the values it has loaded.
  *
  * @param maxWindows
  *   the configured cap `graph.max_windows`
  */
final case class RuntimeLimits private (
    runtime: RuntimeBounds,
    query: QueryBounds,
    maxWindows: Int
):
  /** The limits stamped on a plan. The graph result limit and vector limit come from the query
    * bounds (the vector limit also capped by `runtime.vector_top_k`), and the path depth is the
    * smaller of `query.max_path_depth` and `runtime.path_search_max_depth`. The plan therefore
    * never asks for more than the deployment allows, and `Validators.withinBounds` holds for it.
    */
  def planLimits: QueryLimits = QueryLimits(
    graphLimit = query.maxGraphLimit,
    vectorLimit = math.min(query.maxVectorLimit, runtime.vectorTopK),
    maxPathDepth = math.min(query.maxPathDepth, runtime.pathSearchMaxDepth)
  )

object RuntimeLimits:
  def of(
      runtime: RuntimeBounds,
      query: QueryBounds,
      maxWindows: Int
  ): Either[Vector[String], RuntimeLimits] =
    val problems =
      if runtime == null || query == null then Vector("runtime and query bounds are required")
      else
        Vector(
          "runtime.planner_max_output_tokens" -> runtime.plannerMaxOutputTokens,
          "runtime.prompt_budget_chars" -> runtime.promptBudgetChars,
          "runtime.synthesis_prompt_budget_chars" -> runtime.synthesisPromptBudgetChars,
          "runtime.semantic_max_calls" -> runtime.semanticMaxCalls,
          "runtime.structured_output_max_attempts" -> runtime.structuredOutputMaxAttempts,
          "runtime.resolver_max_candidates" -> runtime.resolverMaxCandidates,
          "runtime.vector_top_k" -> runtime.vectorTopK,
          "runtime.path_search_max_depth" -> runtime.pathSearchMaxDepth,
          "query.max_graph_limit" -> query.maxGraphLimit,
          "query.max_vector_limit" -> query.maxVectorLimit,
          "query.max_path_depth" -> query.maxPathDepth,
          "graph.max_windows" -> maxWindows
        ).collect { case (k, v) if v < 1 => s"$k must be at least 1, was $v" }
    Either.cond(problems.isEmpty, new RuntimeLimits(runtime, query, maxWindows), problems)
