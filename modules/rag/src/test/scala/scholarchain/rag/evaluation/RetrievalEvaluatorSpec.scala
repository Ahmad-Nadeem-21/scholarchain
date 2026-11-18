package scholarchain.rag.evaluation

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.CanonicalOrder
import scholarchain.rag.answer.{AnswerFx, CombinedPort}
import scholarchain.rag.evidence.{EvidenceFx, TestConfig}
import scholarchain.rag.graph.{FixedGraphPortProvider, GraphFake, GraphPortProvider, GraphSession}
import scholarchain.rag.pipeline.{PipelineResult, Rig}
import scholarchain.rag.plan.PlannerTestSupport
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.resolve.FakeGraph
import scholarchain.rag.retrieval.Deployment
import scholarchain.storage.StorageError

/** The read-only retrieval evaluation (Phase 15 change set 2): each mode on the fixture graph and
  * vector fakes, FUSED equal to what the pipeline's evidence builder receives, deterministic order
  * and tie-breaks, bounds, refusals, and no side effect. FIXTURE data only.
  */
class RetrievalEvaluatorSpec extends AnyFunSuite:

  private val lim = PlannerTestSupport.limits()
  private val Both = Vector("Alda Quorvane", "Sered Vask")
  private val Q =
    "How do Alda Quorvane and Sered Vask work on deep learning optimization between 2015 and 2019?"
  private val QRank = "Who are the top 3 researchers by publication count between 2015 and 2019?"

  private def mixedPlan: ujson.Value = planReply(
    Seq("SHORTEST_PATH", "COMMUNITY_COMPARISON", "SEMANTIC_EXPLANATION"),
    Seq.empty,
    Both,
    windows = Seq((2015, 2019))
  )

  private def rankPlan: ujson.Value = planReply(
    Seq("RESEARCHER_RANKING"),
    Seq(planTarget("RESEARCHER_RANKING", metric = Some("PUBLICATION_COUNT"), limit = Some(3))),
    Seq.empty,
    windows = Seq((2015, 2019))
  )

  private def provider(g: GraphFake, names: FakeGraph = EvidenceFx.names): GraphPortProvider =
    FixedGraphPortProvider(
      GraphSession.of(new CombinedPort(names, g), g.runId, g.served.map(_.key))
    )

  private final class Env(
      question: String,
      plan: ujson.Value,
      g: GraphFake = EvidenceFx.graph(),
      names: FakeGraph = EvidenceFx.names,
      vectors: EvidenceFx.Vectors = AnswerFx.vectors,
      maxK: Int = 50,
      deadlineMs: Long = 600000L,
      clock: () => Long = PlannerTestSupport.stepClock(),
      graphProvider: Option[GraphPortProvider] = None
  ):
    val llm = PlannerTestSupport.newLlm()
    val planner = PlannerTestSupport.agent(llm, lim)
    llm.answer(planner.render(question, None).toOption.get._2, ujson.write(plan))
    val evaluator = new RetrievalEvaluator(
      planner,
      graphProvider.getOrElse(provider(g, names)),
      vectors.agent(lim),
      EvidenceFx.builder(lim, TestConfig.rag()),
      lim,
      AnswerFx.Snap,
      EvaluationBounds.of(maxK, deadlineMs).toOption.get,
      clock
    )
    val scripted: PlanSource = PlanSource.Scripted(ujson.write(plan))

    def one(
        mode: RetrievalMode,
        k: Int = 50,
        src: PlanSource = PlanSource.Scripted(ujson.write(plan))
    ) =
      evaluator.evaluate(question, mode, k, src)

  private def ok[A](r: Either[EvaluationFailure, A]): A =
    r.fold(f => fail(s"${f.code}: ${f.message}"), identity)

  // ---------------------------------------------------------------- each mode

  test("GRAPH_ONLY: graph evidence only, no vector call, no summaries") {
    val env = new Env(Q, mixedPlan)
    val r = ok(env.one(RetrievalMode.GraphOnly))
    assert(r.mode == RetrievalMode.GraphOnly && r.planOrigin == PlanOrigin.Scripted)
    assert(r.evidence.nonEmpty && r.evidence.forall(_.side == RetrievalSide.Graph))
    assert(r.summaries.items.isEmpty && r.summaries.total == 0)
    assert(r.semantic.servedCalls == 0 && r.semantic.failedCalls == 0)
    assert(r.vectorRunId.isEmpty)
    assert(env.llm.calls == 0, "a scripted plan makes no planner call")
    assert(r.resolvedResearcherIds == Vector(EvidenceFx.Alda, EvidenceFx.Sered))
    // the question's own subjects are not retrieved answers; identity items are marked as such
    assert(!r.researchers.ids.contains(EvidenceFx.Alda))
    assert(r.evidence.exists(_.role == EvidenceRole.Identity))
    assert(r.evidence.exists(_.evidenceKind.contains("PATH_RESULT")))
    assert(r.graphRunId == Rig.RunId && r.metricVersions.nonEmpty)
    assert(r.evidence.forall(_.score.isEmpty), "graph evidence has no retrieval score")
  }

  test("VECTOR_ONLY: semantic context only, nearest first, with distances and summary IDs") {
    val env = new Env(Q, mixedPlan)
    val r = ok(env.one(RetrievalMode.VectorOnly))
    assert(r.evidence.nonEmpty && r.evidence.forall(_.side == RetrievalSide.Semantic))
    assert(r.evidence.forall(e => e.score.isDefined && e.scoreKind.contains("vector-distance")))
    assert(r.metricVersions.isEmpty, "a vector tier has no metric version")
    assert(r.summaries.items.nonEmpty)
    assert(r.summaries.items.forall(i =>
      i.kind == RankedIdKind.SummaryId && i.side == RetrievalSide.Semantic && i.score.isDefined
    ))
    assert(r.summaries.items.map(_.rank) == (1 to r.summaries.items.size).toVector)
    val scores = r.summaries.items.flatMap(_.score)
    assert(scores == scores.sorted, "nearest first")
    assert(r.vectorRunId.isDefined && r.semantic.servedCalls > 0)
    assert(Set("SAME_RUN", "SAME_SNAPSHOT").contains(r.semantic.upstream))
    // no graph retrieval ran: no found path and no community ID reached the vector query
    assert(r.summaries.items.forall(i => !i.id.isEmpty))
  }

  test("VECTOR_ONLY without graph input: operations without a semantic index give empty lists") {
    val env = new Env(QRank, rankPlan)
    val r = ok(env.one(RetrievalMode.VectorOnly))
    assert(r.evidence.isEmpty && r.summaries.total == 0 && r.researchers.total == 0)
    assert(r.semantic.servedCalls == 0)
  }

  test("FUSED: graph evidence first, then semantic context, as the bundle") {
    val env = new Env(Q, mixedPlan)
    val g = ok(env.one(RetrievalMode.GraphOnly))
    val v = ok(env.one(RetrievalMode.VectorOnly))
    val f = ok(env.one(RetrievalMode.Fused))
    val sides = f.evidence.map(_.side)
    assert(sides == sides.sortBy(_.ordinal), "graph items before semantic items")
    assert(f.evidence.map(_.rank) == (1 to f.evidence.size).toVector)
    // every graph item of GRAPH_ONLY is in the graph part of FUSED, in the same order
    assert(f.evidence.filter(_.side == RetrievalSide.Graph).map(_.evidenceId) ==
      g.evidence.map(_.evidenceId))
    assert(f.summaries.total >= v.summaries.total)
    assert(f.researchers.total >= g.researchers.total)
  }

  // ---------------------------------------------------------------- equals the pipeline

  private def pipelineBuild(rig: Rig) = rig.pipeline.run(rig.request()) match
    case a: PipelineResult.Answered => a.build
    case b: PipelineResult.Abstained => b.build.getOrElse(fail("no evidence was built"))
    case other => fail(other.toString)

  test(
    "FUSED equals the evidence the pipeline's builder received (planner plan and scripted plan)"
  ) {
    // a model reply that is not JSON: synthesis fails, the abstention keeps the built evidence
    val rig = new Rig(Q, mixedPlan, _ => "not json")
    val build = pipelineBuild(rig)
    val expected = (build.bundle.graphEvidence ++ build.bundle.semanticContext)
    assert(
      expected.exists(_.evidenceType.isSemantic) && expected.exists(!_.evidenceType.isSemantic)
    )
    val ev = new RetrievalEvaluator(
      rig.planner,
      rig.provider,
      AnswerFx.vectors.agent(rig.lim),
      EvidenceFx.builder(rig.lim, TestConfig.rag()),
      rig.lim,
      AnswerFx.Snap,
      EvaluationBounds.fromLimits(rig.lim).toOption.get,
      PlannerTestSupport.stepClock()
    )
    for src <- Seq(PlanSource.Planner, PlanSource.Scripted(ujson.write(mixedPlan))) do
      val r = ok(ev.evaluate(Q, RetrievalMode.Fused, 50, src))
      assert(r.evidenceTotal == expected.size && r.evidence.size == expected.size)
      assert(r.evidence.map(_.evidenceId) == expected.map(_.evidenceId), src.toString)
      // the semantic scores are the bundle's scores
      assert(r.evidence.filter(_.side == RetrievalSide.Semantic).map(_.score) ==
        build.bundle.semanticContext.map(_.score))
      assert(r.planOrigin == (if src == PlanSource.Planner then PlanOrigin.Planner
                              else PlanOrigin.Scripted))
    // the summaries are the bundle's chunk IDs, in bundle order
    val full = ok(ev.evaluate(Q, RetrievalMode.Fused, 50))
    assert(full.summaries.ids == build.bundle.semanticContext.flatMap(_.chunkId))
  }

  test("a planner plan and the same plan scripted give the same result") {
    val env = new Env(Q, mixedPlan)
    val viaPlanner = ok(env.one(RetrievalMode.Fused, src = PlanSource.Planner))
    val scripted = ok(env.one(RetrievalMode.Fused))
    assert(env.llm.calls == 1, "only the planner source calls the model")
    assert(viaPlanner.copy(planOrigin = PlanOrigin.Scripted) == scripted)
  }

  // ---------------------------------------------------------------- determinism and ties

  test("modes of one call equal the same modes asked separately, and a repeat is identical") {
    val env = new Env(Q, mixedPlan)
    val modes = Vector(RetrievalMode.Fused, RetrievalMode.GraphOnly, RetrievalMode.VectorOnly)
    val together = ok(env.evaluator.evaluate(EvaluationRequest(Q, modes, 50, env.scripted)))
    assert(together.map(_.mode) == modes, "request order")
    modes.zip(together).foreach((m, r) => assert(ok(env.one(m)) == r, m.toString))
    assert(ok(env.one(RetrievalMode.Fused)) == ok(env.one(RetrievalMode.Fused)))
    assert(together.map(_.queryId).distinct.size == 1)
    assert(together.map(_.planHash).distinct.size == 1)
  }

  test("graph ties keep the stored order: equal values are ordered by researcher ID") {
    val env = new Env(QRank, rankPlan)
    val r = ok(env.one(RetrievalMode.GraphOnly))
    // Alda and Sered both have P = 5, Tamar P = 2
    assert(r.researchers.ids == Vector(EvidenceFx.Alda, EvidenceFx.Sered, EvidenceFx.Third))
    assert(r.researchers.items.map(_.rank) == Vector(1, 2, 3))
    assert(r.researchers.items.forall(i => i.score.isEmpty && i.side == RetrievalSide.Graph))
    assert(r.evidence.exists(_.evidenceKind.contains("RANKING")))
  }

  test("equal vector distances are ordered by summary ID (core CanonicalOrder)") {
    val twin = "Collaboration of deep learning researchers on optimization of neural networks."
    val docs = EvidenceFx.docs ++ Vector(
      EvidenceFx.doc("twin-a", "paper", "cw:v1:" + "a" * 32, None, twin, Vector.empty),
      EvidenceFx.doc("twin-b", "paper", "cw:v1:" + "b" * 32, None, twin, Vector.empty),
      EvidenceFx.doc("twin-c", "paper", "cw:v1:" + "c" * 32, None, twin, Vector.empty)
    )
    val env = new Env(
      Q,
      mixedPlan,
      vectors = new EvidenceFx.Vectors(new Deployment(docs = docs))
    )
    val r = ok(env.one(RetrievalMode.VectorOnly))
    val items = r.summaries.items
    val ties = items.zip(items.drop(1)).filter((a, b) => a.score == b.score)
    assert(ties.size >= 2, "the three twins tie")
    ties.foreach((a, b) =>
      assert(CanonicalOrder.compare(a.id, b.id) < 0, s"${a.id} before ${b.id}")
    )
    items.zip(items.drop(1)).foreach((a, b) => assert(a.score.get <= b.score.get))
    // works come from the papers' entities, at the paper's rank
    assert(r.works.items.nonEmpty && r.works.items.forall(_.kind == RankedIdKind.WorkId))
    assert(r.works.items.map(_.score) == r.works.items.map(_.score).sortBy(_.get))
  }

  // ---------------------------------------------------------------- bounds

  test("k is bounded: 0, above the maximum and a blank question are refused, not clamped") {
    val env = new Env(Q, mixedPlan, maxK = 5)
    def code(r: Either[EvaluationFailure, ?]) = r.left.toOption.map(_.code)
    assert(code(env.one(RetrievalMode.Fused, k = 0)).contains("EVAL_INVALID_REQUEST"))
    assert(code(env.one(RetrievalMode.Fused, k = 6)).contains("EVAL_INVALID_REQUEST"))
    assert(code(env.one(RetrievalMode.Fused, k = 5)).isEmpty)
    assert(code(env.evaluator.evaluate("  ", RetrievalMode.Fused, 3)).contains(
      "EVAL_INVALID_REQUEST"
    ))
    val dup =
      EvaluationRequest(Q, Vector(RetrievalMode.Fused, RetrievalMode.Fused), 3, env.scripted)
    assert(code(env.evaluator.evaluate(dup)).contains("EVAL_INVALID_REQUEST"))
    val none = EvaluationRequest(Q, Vector.empty, 3, env.scripted)
    assert(code(env.evaluator.evaluate(none)).contains("EVAL_INVALID_REQUEST"))
    val long = "x" * (lim.runtime.promptBudgetChars + 1)
    assert(code(env.evaluator.evaluate(long, RetrievalMode.Fused, 3)).contains(
      "EVAL_INVALID_REQUEST"
    ))
    assert(env.llm.calls == 0, "a refused request makes no model call")
  }

  test("K cuts every list; totals tell how much was cut") {
    val env = new Env(QRank, rankPlan)
    val all = ok(env.one(RetrievalMode.GraphOnly, k = 50))
    val two = ok(env.one(RetrievalMode.GraphOnly, k = 2))
    assert(two.researchers.items.size == 2 && two.researchers.total == all.researchers.total)
    assert(two.researchers.truncated && !all.researchers.truncated)
    assert(two.researchers.ids == all.researchers.ids.take(2), "a cut keeps the head")
    // evidence and the other lists, on a plan with many items
    val mixed = new Env(Q, mixedPlan)
    val fullM = ok(mixed.one(RetrievalMode.Fused, k = 50))
    val twoM = ok(mixed.one(RetrievalMode.Fused, k = 2))
    assert(fullM.evidenceTotal > 2)
    assert(twoM.evidence.size == 2 && twoM.evidenceTotal == fullM.evidenceTotal)
    assert(twoM.evidence == fullM.evidence.take(2))
    assert(twoM.works.items.size <= 2 && twoM.summaries.items.size == 2)
    assert(twoM.summaries.total == fullM.summaries.total && twoM.summaries.truncated)
    assert(twoM.summaries.ids == fullM.summaries.ids.take(2))
  }

  test("the deadline is checked between stages") {
    var t = 0L
    val env = new Env(Q, mixedPlan, deadlineMs = 1000L, clock = () => { t += 5_000_000_000L; t })
    val r = env.one(RetrievalMode.Fused)
    assert(r.left.toOption.map(_.code).contains("EVAL_TIMED_OUT"), r.toString)
  }

  test("EvaluationBounds refuse non-positive values and derive the default from configuration") {
    assert(EvaluationBounds.of(0, 10).isLeft && EvaluationBounds.of(1, 0).isLeft)
    val b = EvaluationBounds.fromLimits(lim).toOption.get
    assert(b.maxK == lim.query.maxGraphLimit)
    assert(b.deadlineMs == lim.runtime.stageTimeoutMs.toLong * 4 * 3)
  }

  // ---------------------------------------------------------------- refusals: no free-form input

  private def rejected(env: Env, json: String): Vector[String] =
    env.evaluator.evaluate(Q, RetrievalMode.Fused, 3, PlanSource.Scripted(json)) match
      case Left(EvaluationFailure.PlanRejected(codes)) => codes
      case other => fail(other.toString)

  test("a scripted plan is validated like a model reply: allowlist, schema, grounding") {
    val env = new Env(Q, mixedPlan)
    val base = mixedPlan.obj
    def withOps(ops: String*) = ujson.write(ujson.Obj.from(
      base.toSeq.map((k, v) =>
        if k == "operations" then k -> ujson.Arr.from(ops.map(ujson.Str(_))) else k -> v
      )
    ))
    // an operation outside the closed enum (free-form text, a database verb)
    assert(rejected(env, withOps("MATCH (n) DETACH DELETE n")).contains("OPERATION_NOT_ALLOWED"))
    // an extra property such as a query
    val extra =
      ujson.write(ujson.Obj.from(base.toSeq :+ ("cypher" -> ujson.Str("MATCH (n) RETURN n"))))
    assert(rejected(env, extra).contains("UNKNOWN_PROPERTY"))
    // a name that the question does not contain
    val ghost = ujson.write(ujson.Obj.from(base.toSeq.map((k, v) =>
      if k == "researcherNames" then k -> ujson.Arr(ujson.Str("Mallory Nobody")) else k -> v
    )))
    assert(rejected(env, ghost).contains("NAME_NOT_IN_QUESTION"))
    // a topic with query syntax, not in the question
    val topic = ujson.write(ujson.Obj.from(base.toSeq.map((k, v) =>
      if k == "topics" then k -> ujson.Arr(ujson.Str("x'}) DETACH DELETE n;")) else k -> v
    )))
    assert(rejected(env, topic).exists(c =>
      c == "TOPIC_NOT_IN_QUESTION" || c == "QUERY_SYNTAX_IN_VALUE"
    ))
    // not JSON, empty, duplicate keys, over the bound
    assert(rejected(env, "MATCH (n) RETURN n").contains("NOT_JSON"))
    assert(rejected(env, "   ").contains("NOT_JSON"))
    assert(rejected(env, """{"operations":[],"operations":[]}""").contains("DUPLICATE_KEY"))
    assert(rejected(env, " " * (lim.runtime.promptBudgetChars + 1) + "{}").nonEmpty)
    assert(env.llm.calls == 0)
  }

  test("a planner failure is reported with its code and nothing is retrieved") {
    val env = new Env(Q, mixedPlan)
    // the model is scripted for Q only; another question gets no scripted reply
    val other = "Who is Alda Quorvane?"
    val r = env.evaluator.evaluate(other, RetrievalMode.Fused, 3, PlanSource.Planner)
    assert(r.left.toOption.exists(_.code.startsWith("PLANNER_")), r.toString)
  }

  // ---------------------------------------------------------------- identity, outages

  test("an ambiguous name abstains: no candidate is chosen, no candidate is in a list") {
    val names = new FakeGraph
    names.candidatesByKey = Map(
      "alda quorvane" -> Vector(
        FakeGraph.candidate(1, "Alda Quorvane"),
        FakeGraph.candidate(4, "Alda Quorvane")
      ),
      "sered vask" -> Vector(FakeGraph.candidate(2, "Sered Vask"))
    )
    val env = new Env(Q, mixedPlan, names = names)
    for mode <- RetrievalMode.values do
      val r = ok(env.one(mode))
      val status = r.operations.map(o => o.operation -> o.status).toMap
      // the path and the community comparison need both names: they abstain, with the reason
      assert(
        status("SHORTEST_PATH") != "EVIDENCED" && status("COMMUNITY_COMPARISON") != "EVIDENCED"
      )
      if mode != RetrievalMode.VectorOnly then
        assert(status("SHORTEST_PATH") == "NOT_READY", mode.toString)
      assert(!r.resolvedResearcherIds.contains(FakeGraph.rid(1)), "no silent choice")
      assert(!r.resolvedResearcherIds.contains(FakeGraph.rid(4)), "no silent choice")
      assert(r.resolvedResearcherIds == Vector(FakeGraph.rid(2)))
      assert(!r.researchers.ids.contains(FakeGraph.rid(1)) && !r.researchers.ids.contains(
        FakeGraph.rid(4)
      ))
      assert(r.evidence.forall(e =>
        e.evidenceKind.forall(k => k != "PATH_RESULT" && k != "COMMUNITY_FACTS")
      ))
  }

  test("a query where no operation can run reports why") {
    val names = new FakeGraph
    names.candidatesByKey = Map(
      "alda quorvane" -> Vector(
        FakeGraph.candidate(1, "Alda Quorvane"),
        FakeGraph.candidate(4, "Alda Quorvane")
      ),
      "sered vask" -> Vector(FakeGraph.candidate(2, "Sered Vask"))
    )
    val plan = planReply(Seq("SHORTEST_PATH"), Seq.empty, Both, windows = Seq((2015, 2019)))
    val env = new Env(Q, plan, names = names)
    val r = ok(env.one(RetrievalMode.Fused))
    assert(r.abstentionReason.contains("IDENTITY_NOT_RESOLVED"))
    assert(r.researchers.total == 0 && r.works.total == 0 && r.summaries.total == 0)
  }

  test("a graph outage is a failure, not an empty result") {
    val down = new GraphPortProvider:
      def current() = Left(StorageError.Invalid("graph", Vector("down")))
      def refresh() = Left(StorageError.Invalid("graph", Vector("down")))
    val env = new Env(Q, mixedPlan, graphProvider = Some(down))
    assert(env.one(RetrievalMode.Fused).left.toOption.map(_.code).contains("GRAPH_UNAVAILABLE"))
    assert(env.llm.calls == 0)
  }

  test("a vector outage is visible and does not change the graph side") {
    val vectors = new EvidenceFx.Vectors()
    val env = new Env(Q, mixedPlan, vectors = vectors)
    val healthy = ok(env.one(RetrievalMode.Fused))
    vectors.embedder.failWith = Some(scholarchain.core.modelcall.ModelCallError.Transient("down"))
    val down = ok(env.one(RetrievalMode.Fused))
    assert(down.semantic.failedCalls > 0 && down.summaries.total == 0)
    assert(down.evidence.forall(_.side == RetrievalSide.Graph))
    assert(down.evidence == healthy.evidence.filter(_.side == RetrievalSide.Graph))
    // graph items come first, so dropping the semantic side leaves the graph ranks unchanged
    assert(
      down.researchers.items == healthy.researchers.items.filter(_.side == RetrievalSide.Graph)
    )
    assert(down.works.items == healthy.works.items.filter(_.side == RetrievalSide.Graph))
  }

  test("no synthesis and no store write: the evaluator holds only read ports") {
    // by construction: the constructor takes the planner, the graph provider (read ports), the
    // semantic agent (vector read) and the builder. This test pins that no model other than the
    // planner is called and that the planner is called at most once per evaluate call.
    val env = new Env(Q, mixedPlan)
    ok(env.evaluator.evaluate(
      EvaluationRequest(Q, RetrievalMode.values.toVector, 10, PlanSource.Planner)
    ))
    assert(env.llm.calls == 1, "one planner call for three modes")
  }
end RetrievalEvaluatorSpec
