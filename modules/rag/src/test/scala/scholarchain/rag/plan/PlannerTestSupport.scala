package scholarchain.rag.plan

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scholarchain.core.config.{ConfigLoader, Settings}
import scholarchain.core.modelcall.{DeterministicLlm, LlmModelIdentity}
import scholarchain.rag.TestSupport
import scholarchain.rag.pipeline.{RunContext, RuntimeLimits}
import scholarchain.rag.prompt.PromptLibrary

/** Shared values for the Phase 9a tests: the real prompt library, configured limits, a run context,
  * and the scripted-reply fixtures keyed by prompt version.
  */
object PlannerTestSupport:

  val Run: RunContext = RunContext(TestSupport.RunId, "2024-06-01")

  val QueryEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "100",
    "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT" -> "30",
    "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH" -> "6"
  )

  /** Finds `prompts/runtime` by walking up from the working directory. */
  def promptsRuntimeDir(): Path =
    var dir: Path = Paths.get(sys.props("user.dir")).toAbsolutePath
    var found: Option[Path] = None
    while found.isEmpty && dir != null do
      val candidate = dir.resolve("prompts").resolve("runtime")
      if Files.isRegularFile(candidate.resolve(PromptLibrary.ManifestFile)) then
        found = Some(candidate)
      else dir = dir.getParent
    found.getOrElse(sys.error("prompts/runtime not found"))

  lazy val library: PromptLibrary =
    PromptLibrary.load(promptsRuntimeDir()).fold(ps => sys.error(ps.mkString("; ")), identity)

  def limits(extraEnv: Map[String, String] = Map.empty): RuntimeLimits =
    val reference = ConfigLoader.readReference().fold(es => sys.error(es.mkString), identity)
    val values = ConfigLoader.load(QueryEnv ++ extraEnv, reference, None)
      .fold(es => sys.error(es.mkString("\n")), identity)
    val runtime = Settings.runtimeBounds(values).fold(es => sys.error(es.mkString), identity)
    val query = Settings.queryBounds(values).fold(es => sys.error(es.mkString), identity)
    RuntimeLimits.of(runtime, query, 8).fold(ps => sys.error(ps.mkString), identity)

  val model: LlmModelIdentity = LlmModelIdentity.of("test-planner", "v1")
    .fold(p => sys.error(p.mkString), identity)

  def newLlm(): DeterministicLlm = new DeterministicLlm(model)

  /** A clock that moves 5 ms on every reading, so latencies are exact and deterministic. */
  def stepClock(stepNanos: Long = 5_000_000L): () => Long =
    var t = 0L
    () =>
      t += stepNanos
      t

  def agent(
      llm: DeterministicLlm,
      limits: RuntimeLimits = limits(),
      clock: () => Long = stepClock()
  ): QueryPlannerAgent =
    QueryPlannerAgent.create(llm, library, limits, clock)
      .fold(ps => sys.error(ps.mkString("; ")), identity)

  // ---------------------------------------------------------------- fixtures

  final case class Fixture(name: String, question: String, replies: Vector[String])

  final case class FixtureFile(
      promptId: String,
      promptVersion: String,
      promptSha256: String,
      cases: Vector[Fixture]
  )

  lazy val fixtures: FixtureFile =
    val in = getClass.getClassLoader
      .getResourceAsStream("scholarchain/rag/planner/query-planner-v4.fixtures.json")
    val text = new String(in.readAllBytes(), UTF_8)
    in.close()
    val j = ujson.read(text)
    FixtureFile(
      j("promptId").str,
      j("promptVersion").str,
      j("promptSha256").str,
      j("cases").arr.toVector.map { c =>
        Fixture(
          c("name").str,
          c("question").str,
          c("responses").arr.toVector.map { r =>
            r.obj.get("json").map(ujson.write(_)).getOrElse(r("raw").str)
          }
        )
      }
    )

  def fixture(name: String): Fixture = fixtures.cases.find(_.name == name).get

  /** The reply to the first attempt's prompt, scripted. */
  def scriptFirst(llm: DeterministicLlm, agent: QueryPlannerAgent, f: Fixture): Unit =
    llm.answer(agent.render(f.question, None).toOption.get._2, f.replies.head)

  /** A flat query-planner-output-v2 reply for a plan, from a compact builder. `targets` is a
    * convenience for the older tests: the ranking metric and the result limit of the targets are
    * written to the flat top-level fields (the first one given wins); the target's operation and
    * names are not part of the v2 reply (names come from `names`).
    */
  def reply(
      operations: Seq[String],
      targets: Seq[ujson.Value] = Seq.empty,
      names: Seq[String] = Seq.empty,
      windows: Seq[(Int, Int)] = Seq.empty,
      topics: Seq[String] = Seq.empty,
      institutions: Seq[String] = Seq.empty,
      venues: Seq[String] = Seq.empty
  ): ujson.Obj =
    def first(field: String): ujson.Value =
      targets.map(_.obj(field)).find(_ != ujson.Null).getOrElse(ujson.Null)
    ujson.Obj(
      "schemaVersion" -> "query-planner-output-v2",
      "operations" -> ujson.Arr.from(operations.map(ujson.Str(_))),
      "researcherNames" -> ujson.Arr.from(names.map(ujson.Str(_))),
      "rankingMetric" -> first("rankingMetric"),
      "resultLimit" -> first("resultLimit"),
      "windows" -> ujson.Arr.from(windows.map((s, e) => ujson.Str(s"$s-$e"))),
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
end PlannerTestSupport
