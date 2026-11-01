package scholarchain.tests.support

import scholarchain.core.config.{ConfigLoader, Settings}
import scholarchain.core.modelcall.{DeterministicLlm, LlmModelIdentity, LlmPort}
import scholarchain.rag.pipeline.RuntimeLimits
import scholarchain.rag.plan.QueryPlannerAgent
import scholarchain.rag.prompt.PromptLibrary

/** Shared values for the Phase 9 cross-module tests (test-engineer): the real prompt library from
  * `prompts/runtime`, runtime limits through the real core loader, the scripted model, and builders
  * for planner replies. Everything is in-process; no model call, no AWS.
  */
object Phase9Support:

  val PlannerOutputVersion = "query-planner-output-v1"

  lazy val library: PromptLibrary =
    PromptLibrary.load(MrFixture.repoRoot.resolve("prompts").resolve("runtime")).fold(
      ps => sys.error(ps.mkString("; ")),
      identity
    )

  val BaseEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "100",
    "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT" -> "30",
    "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH" -> "6"
  )

  def limits(extraEnv: Map[String, String] = Map.empty): RuntimeLimits =
    val reference = ConfigLoader.readReference().fold(es => sys.error(es.mkString), identity)
    val values = ConfigLoader.load(BaseEnv ++ extraEnv, reference, None)
      .fold(es => sys.error(es.mkString("\n")), identity)
    val runtime = Settings.runtimeBounds(values).fold(es => sys.error(es.mkString), identity)
    val query = Settings.queryBounds(values).fold(es => sys.error(es.mkString), identity)
    RuntimeLimits.of(runtime, query, 8).fold(ps => sys.error(ps.mkString), identity)

  val model: LlmModelIdentity =
    LlmModelIdentity.of("p9-scripted-planner", "v1").fold(p => sys.error(p.mkString), identity)

  def newLlm(): DeterministicLlm = new DeterministicLlm(model)

  def planner(llm: LlmPort, l: RuntimeLimits = limits()): QueryPlannerAgent =
    QueryPlannerAgent.create(llm, library, l).fold(ps => sys.error(ps.mkString("; ")), identity)

  /** The planner prompt, exactly as the model receives it for `question` (first attempt). */
  def firstPrompt(agent: QueryPlannerAgent, question: String): String =
    agent.render(question, None).fold(m => sys.error(m), _._2)

  /** Scripts `reply` as the answer to the first-attempt prompt of `question`. */
  def script(
      llm: DeterministicLlm,
      agent: QueryPlannerAgent,
      question: String,
      reply: String
  ): Unit =
    llm.answer(firstPrompt(agent, question), reply)

  // ---------------------------------------------------------------- planner reply builders

  def reply(
      operations: Seq[String],
      targets: Seq[ujson.Value] = Seq.empty,
      names: Seq[String] = Seq.empty,
      windows: Seq[(Int, Int)] = Seq.empty,
      topics: Seq[String] = Seq.empty,
      institutions: Seq[String] = Seq.empty,
      venues: Seq[String] = Seq.empty
  ): ujson.Obj =
    ujson.Obj(
      "schemaVersion" -> PlannerOutputVersion,
      "operations" -> ujson.Arr.from(operations.map(ujson.Str(_))),
      "targets" -> ujson.Arr.from(targets),
      "researcherNames" -> ujson.Arr.from(names.map(ujson.Str(_))),
      "windows" -> ujson.Arr.from(windows.map((s, e) =>
        ujson.Obj("startYear" -> ujson.Num(s.toDouble), "endYear" -> ujson.Num(e.toDouble))
      )),
      "topics" -> ujson.Arr.from(topics.map(ujson.Str(_))),
      "institutions" -> ujson.Arr.from(institutions.map(ujson.Str(_))),
      "venues" -> ujson.Arr.from(venues.map(ujson.Str(_)))
    )

  def target(
      op: String,
      names: Seq[String] = Seq.empty,
      metric: Option[String] = None,
      limit: Option[Int] = None
  ): ujson.Obj =
    ujson.Obj(
      "operation" -> op,
      "researcherNames" -> ujson.Arr.from(names.map(ujson.Str(_))),
      "rankingMetric" -> metric.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "resultLimit" -> limit.fold[ujson.Value](ujson.Null)(n => ujson.Num(n.toDouble))
    )
end Phase9Support
