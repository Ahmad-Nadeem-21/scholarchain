package scholarchain.rag.pipeline

import scala.collection.mutable

import scholarchain.core.config.{DeploymentEnvironment, StorageSettings}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{QueryAudit, RunScope}
import scholarchain.core.modelcall.{
  LlmModelIdentity,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  TokenUsage
}
import scholarchain.rag.TestSupport
import scholarchain.rag.answer.{AnswerFx, AnswerSynthesisAgent, CombinedPort}
import scholarchain.rag.evidence.{EvidenceFx, TestConfig}
import scholarchain.rag.graph.{FixedGraphPortProvider, GraphFake, GraphPortProvider, GraphSession}
import scholarchain.rag.plan.{PlannerTestSupport, QueryPlannerAgent}
import scholarchain.rag.resolve.FakeGraph
import scholarchain.rag.runtime.RuntimeHealth
import scholarchain.rag.semantic.SemanticContextAgent
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  DynamoStore,
  InMemoryDynamoStore,
  LedgerLayout,
  QueryAudits,
  QuerySessions,
  SessionLookup,
  SessionRecord
}
import scholarchain.storage.s3.{InMemoryObjectStore, KeyLayout, RuntimeKeys}

/** A model whose reply is computed from the request it receives, so a test does not need to know
  * the evidence IDs in advance: it reads them from the rendered prompt, like a model would.
  */
final class ReactiveLlm(val model: LlmModelIdentity, reply: LlmRequest => String) extends LlmPort:
  var calls = 0
  val requests: mutable.ArrayBuffer[LlmRequest] = mutable.ArrayBuffer.empty

  private def words(s: String) = s.split("\\s+").count(_.nonEmpty)

  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
    calls += 1
    requests += request
    val text = reply(request)
    Right(
      LlmResponse(
        text,
        model,
        Some(TokenUsage(words(request.system.getOrElse("") + request.prompt), words(text))),
        truncated = false
      )
    )

/** Counts how often a query asks for the graph port. */
final class CountingProvider(inner: GraphPortProvider) extends GraphPortProvider:
  var currents = 0
  def current(): Either[StorageError, GraphSession] =
    currents += 1
    inner.current()
  def refresh(): Either[StorageError, GraphSession] = inner.refresh()

/** What a model sees in a synthesis prompt, parsed back (the tests' model is honest or hostile on
  * purpose, but it reads the same data a real one would).
  */
object PromptReading:
  def graphLines(prompt: String): Vector[ujson.Value] =
    val block =
      prompt.split("<<<GRAPH_EVIDENCE_BEGIN>>>\n")(1).split("\n<<<GRAPH_EVIDENCE_END>>>")(0)
    block.split("\n").toVector.filter(_.startsWith("{")).map(ujson.read(_))

  /** The evidence ID of the item of `group` (a measureGroup) for `rid` in the window starting at
    * `start`.
    */
  def metricId(lines: Vector[ujson.Value], group: String, rid: String, start: Int): String =
    lines.find { l =>
      val t = l("text").obj
      t.get("measureGroup").exists(_.str == group) && t.get("researcherId").exists(_.str == rid) &&
      t.get("window").exists(_.obj("startYear").num.toInt == start)
    }.map(_("evidenceId").str).getOrElse(throw new AssertionError(s"no $group item for $rid"))

  def idOfKind(lines: Vector[ujson.Value], kind: String): String =
    lines.find(_("evidenceKind").str == kind).map(_("evidenceId").str)
      .getOrElse(throw new AssertionError(s"no $kind item"))

/** One complete in-process pipeline: the real planner, resolver, retrieval, semantic stage,
  * evidence builder, synthesis, verifier and storage ports, with a scripted planner model, a
  * reactive synthesis model, and in-memory stores.
  */
final class Rig(
    val question: String,
    plan: ujson.Value,
    synth: LlmRequest => String,
    val graph: GraphFake = EvidenceFx.graph(),
    val names: FakeGraph = EvidenceFx.names,
    env: Map[String, String] = Map.empty,
    planText: Option[String] = None,
    breakGraph: Boolean = false,
    semanticAgent: Option[RuntimeLimits => SemanticContextAgent] = None,
    val health: RuntimeHealth = new RuntimeHealth(),
    runtimeKeys: Option[RuntimeKeys] = None,
    wrapDynamo: DynamoStore => DynamoStore = identity,
    onStageWriteFailure: StageWriteFailure => Unit = _ => (),
    onQueryRefWarning: QueryRefWarning => Unit = _ => (),
    synthPort: Option[LlmPort] = None
):
  import Rig.*

  val lim =
    PlannerTestSupport.limits(
      Map("SCHOLARCHAIN_RUNTIME_SYNTHESIS_PROMPT_BUDGET_CHARS" -> "60000") ++ env
    )
  val plannerLlm = PlannerTestSupport.newLlm()
  val planner = QueryPlannerAgent.create(
    plannerLlm,
    PlannerTestSupport.library,
    lim,
    PlannerTestSupport.stepClock()
  )
    .fold(ps => sys.error(ps.mkString("; ")), identity)
  plannerLlm.answer(
    planner.render(question, None).toOption.get._2,
    planText.getOrElse(ujson.write(plan))
  )
  val synthLlm = new ReactiveLlm(SynthModel, synth)
  val synthesis =
    AnswerSynthesisAgent.create(
      synthPort.getOrElse(synthLlm),
      PlannerTestSupport.library,
      lim,
      PlannerTestSupport.stepClock()
    )
      .fold(ps => sys.error(ps.mkString("; ")), identity)

  val ledger = new LedgerLayout("sc-test", DeploymentEnvironment.Dev, RunScope.Bounded)
  val batchKeys = new KeyLayout(
    StorageSettings("sc-test-raw", "sc-test-curated", "sc-test-artifacts"),
    DeploymentEnvironment.Dev,
    RunScope.Bounded
  )
  val keys: RuntimeKeys = runtimeKeys.getOrElse(batchKeys)
  val dynamo = new InMemoryDynamoStore(
    ledger.allTables.fold(e => throw new AssertionError(e.message), identity).toSet
  )
  val objects = new InMemoryObjectStore(Set("sc-test-raw", "sc-test-curated", "sc-test-artifacts"))
  val stores = PipelineStores(wrapDynamo(dynamo), objects, ledger, keys)

  /** The session clock (epoch seconds); a test moves it past the retention to start a new
    * incarnation of a session key.
    */
  @volatile var now: Long = Now

  val provider = new CountingProvider(
    if breakGraph then
      new GraphPortProvider:
        def current() = Left(StorageError.Invalid("graph", Vector("down")))
        def refresh() = Left(StorageError.Invalid("graph", Vector("down")))
    else
      FixedGraphPortProvider(
        GraphSession.of(new CombinedPort(names, graph), graph.runId, graph.served.map(_.key))
      )
  )
  val pipeline = new QueryPipeline(
    planner,
    synthesis,
    provider,
    semanticAgent.fold(AnswerFx.vectors.agent(lim))(_(lim)),
    EvidenceFx.builder(lim, TestConfig.rag()),
    lim,
    stores,
    new ObjectStoreAnswerArchive(objects, keys),
    AnswerFx.Snap,
    PipelineClock(() => now, PlannerTestSupport.stepClock()),
    health,
    onStageWriteFailure,
    onQueryRefWarning
  )

  /** The request of an API call: the session ID is derived from (principal, key) by storage; the
    * query ID is not supplied (the pipeline takes it from `QuerySessions.begin`).
    */
  def request(
      key: String = "key-1",
      requestId: String = "req-1"
  ): QueryRequest =
    QueryRequest
      .forSession(question, Principal, key, requestId, ContentHash.of(question), 3600L)
      .fold(e => throw new AssertionError(e.message), identity)

  def session(id: String): SessionRecord =
    QuerySessions.get(dynamo, ledger, id, now) match
      case Right(SessionLookup.Live(r)) => r
      case other => throw new AssertionError(other.toString)

  def storedAudit(id: String): Option[QueryAudit] =
    QueryAudits.getAudit(dynamo, ledger, id, now).fold(
      e => throw new AssertionError(e.message),
      identity
    )
end Rig

object Rig:
  val Now: Long = 1_800_000_000L
  val Principal = "user-1"
  val SynthModel: LlmModelIdentity =
    LlmModelIdentity.of("test-synth", "v1").fold(p => sys.error(p.mkString), identity)
  val RunId: String = TestSupport.RunId
