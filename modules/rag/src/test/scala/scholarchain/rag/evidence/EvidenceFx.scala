package scholarchain.rag.evidence

import scholarchain.core.config.{ConfigLoader, RagBounds, Settings}
import scholarchain.core.ids.PathId
import scholarchain.core.model.{
  CollaborationMetric,
  OperationTarget,
  QueryOperation as Op,
  QueryPlan,
  QueryStage,
  StageAudit,
  YearWindow
}
import scholarchain.core.modelcall.{ModelCallError, TextEmbedder}
import scholarchain.rag.TestSupport
import scholarchain.rag.embedding.{HashingTextEmbedder, PinnedQueryEmbedder}
import scholarchain.rag.graph.{
  DeterministicRetrieval,
  GraphFake,
  FixedGraphPortProvider,
  RetrievalReport
}
import scholarchain.rag.pipeline.{FrontEndResult, RunContext, RuntimeLimits}
import scholarchain.rag.plan.{PlannedQuery, PlannerTestSupport, UnsupportedOperation}
import scholarchain.rag.resolve.{FakeGraph, ResearcherResolverAgent}
import scholarchain.rag.retrieval.{CorpusDoc, Deployment, SemanticRetriever}
import scholarchain.rag.semantic.{
  SemanticContextAgent,
  SemanticContextBounds,
  SemanticInput,
  SemanticReport
}
import scholarchain.storage.s3.ObjectStore
import scholarchain.storage.vectors.{ExecutorVectorQueryPort, ObjectStoreEmbeddingTextSource}

/** Configuration helpers for the 9c tests: bounds read through the real core loader, so the
  * defaults under test are the reference file's.
  */
object TestConfig:
  private def values(env: Map[String, String]) =
    val reference = ConfigLoader.readReference().fold(es => sys.error(es.mkString), identity)
    ConfigLoader.load(PlannerTestSupport.QueryEnv ++ env, reference, None)
      .fold(es => sys.error(es.mkString("\n")), identity)

  def rag(env: Map[String, String] = Map.empty): RagBounds =
    Settings.ragBounds(values(env)).fold(es => sys.error(es.mkString), identity)

  def limits(env: Map[String, String] = Map.empty): RuntimeLimits = PlannerTestSupport.limits(env)

/** A TextEmbedder that counts its calls (the semantic stage embeds a question once). */
final class CountingEmbedder(inner: TextEmbedder) extends TextEmbedder:
  var calls = 0
  var failWith: Option[ModelCallError] = None
  def model = inner.model
  def embed(text: String): Either[ModelCallError, Vector[Float]] =
    calls += 1
    failWith.fold(inner.embed(text))(Left(_))

/** One complete in-process query: the real loader and the real read port for vectors, the scripted
  * graph port for the graph, the real resolver, and the real stages under test.
  */
object EvidenceFx:
  val W1: YearWindow = GraphFake.W1
  val Alda: String = FakeGraph.rid(1)
  val Sered: String = FakeGraph.rid(2)
  val Third: String = FakeGraph.rid(3)
  val CommunityB: String = "cmty:v1:" + "2" * 32
  val PaperEntity: String = "cw:v1:" + "7" * 32
  val GraphPolicy: String = "graph-test-v1"
  val T10 = "openalex:T10"
  val T20 = "openalex:T20"

  val PathEntity: String =
    PathId.of(W1, GraphPolicy, Vector(Alda, Sered)).fold(m => sys.error(m), identity)

  def doc(
      id: String,
      docType: String,
      entity: String,
      window: Option[YearWindow],
      text: String,
      evidence: Vector[String]
  ): CorpusDoc = CorpusDoc(id, docType, entity, window.map(_.key), text, evidence)

  val AldaText: String =
    "Researcher profile of Alda Quorvane. Deep learning and optimization. Publications (P): 9999. " +
      "Bridge score 0.990 and coreness 77 are printed in this text, which is descriptive only."
  val SeredText: String =
    "Researcher profile of Sered Vask. Database query optimization and indexing."
  val ThirdText: String = "Researcher profile of Tamar Quill. Deep learning for vision."

  val docs: Vector[CorpusDoc] = Vector(
    doc("p-alda", "researcher-profile", Alda, Some(W1), AldaText, Vector(Alda, T10)),
    doc("p-sered", "researcher-profile", Sered, Some(W1), SeredText, Vector(Sered, T20)),
    doc("p-third", "researcher-profile", Third, Some(W1), ThirdText, Vector(Third, T10)),
    doc(
      "c-b",
      "community",
      CommunityB,
      Some(W1),
      "Community of machine learning researchers with twelve members.",
      Vector(CommunityB)
    ),
    doc(
      "paper-1",
      "paper",
      PaperEntity,
      None,
      "A paper about deep learning optimization.",
      Vector(PaperEntity, T10)
    ),
    doc(
      "t10",
      "topic",
      T10,
      None,
      "Topic deep learning: neural networks and optimization.",
      Vector(T10)
    ),
    doc(
      "t20",
      "topic",
      T20,
      None,
      "Topic query optimization: databases and indexing.",
      Vector(T20)
    ),
    doc(
      "path-1",
      "collaboration-path",
      PathEntity,
      Some(W1),
      "Collaboration path from Alda Quorvane to Sered Vask in one hop.",
      Vector(PathEntity, Alda, Sered)
    )
  )

  def audit(stage: QueryStage): StageAudit =
    StageAudit(stage, 0L, 0, None, None, None, None, None, None)

  /** The vector side: deployment, real read port, retriever. */
  final class Vectors(
      val d: Deployment = new Deployment(docs = EvidenceFx.docs),
      val bounds: SemanticContextBounds =
        SemanticContextBounds.fromRag(TestConfig.rag()).toOption.get,
      textsOf: Deployment => ObjectStore = _.textStore
  ):
    d.loadAll()
    val port: ExecutorVectorQueryPort = d.openPort().fold(e => sys.error(e.message), identity)
    val embedder = new CountingEmbedder(new HashingTextEmbedder(d.model))
    val pinned: PinnedQueryEmbedder = PinnedQueryEmbedder.of(embedder, d.model).toOption.get
    val retriever = new SemanticRetriever(
      pinned,
      port,
      new ObjectStoreEmbeddingTextSource(textsOf(d)),
      bounds
    )
    def agent(
        limits: RuntimeLimits = TestConfig.limits(),
        clock: () => Long = () => System.nanoTime()
    ): SemanticContextAgent = new SemanticContextAgent(retriever, limits, clock)

  /** The graph side: two researchers with two windows, one edge, the default community. */
  def graph(runId: String = TestSupport.RunId): GraphFake =
    val g = new GraphFake(runId)
    g.addResearcher(
      1,
      "Alda Quorvane",
      Vector(GraphFake.metrics(W1), GraphFake.metrics(GraphFake.W2, p = 8))
    )
    g.addResearcher(2, "Sered Vask", Vector(GraphFake.metrics(W1, c = 9, bridge = Some(0.1))))
    g.addResearcher(3, "Tamar Quill", Vector(GraphFake.metrics(W1, p = 2)))
    g.addEdge(1, 2)
    g

  def names: FakeGraph =
    val f = new FakeGraph
    f.candidatesByKey = Map(
      "alda quorvane" -> Vector(FakeGraph.candidate(1, "Alda Quorvane")),
      "sered vask" -> Vector(FakeGraph.candidate(2, "Sered Vask")),
      "tamar quill" -> Vector(FakeGraph.candidate(3, "Tamar Quill"))
    )
    f

  def target(
      op: Op,
      names: Vector[String] = Vector.empty,
      metric: Option[CollaborationMetric] = None,
      limit: Option[Int] = None
  ): OperationTarget = OperationTarget(op, names, metric, limit)

  /** A planned query as the first two stages would hand it over. */
  def planned(
      queryId: String,
      question: String,
      operations: Vector[Op],
      targets: Vector[OperationTarget],
      names: Vector[String],
      run: RunContext,
      topics: Vector[String] = Vector.empty,
      windows: Vector[YearWindow] = Vector(W1),
      graph: FakeGraph = names_(),
      unsupported: Vector[UnsupportedOperation] = Vector.empty,
      lim: RuntimeLimits = TestConfig.limits()
  ): FrontEndResult.Planned =
    val plan: QueryPlan = FakeGraph.plan(names, targets, operations, windows)
      .copy(queryId = queryId, question = question, topics = topics)
    val resolution = new ResearcherResolverAgent(graph, lim).resolve(plan, run)
    FrontEndResult.Planned(
      PlannedQuery(
        plan,
        unsupported,
        operations.filter(_ == Op.TopicFilter)
      ),
      resolution,
      audit(QueryStage.Plan)
    )

  private def names_(): FakeGraph = names

  def retrieve(
      p: FrontEndResult.Planned,
      g: GraphFake,
      snapshot: String,
      lim: RuntimeLimits = TestConfig.limits()
  ): RetrievalReport =
    new DeterministicRetrieval(FixedGraphPortProvider(GraphFake.session(g)), lim)
      .run(p, snapshot)
      .fold(e => sys.error(e.message), identity)

  def semantic(
      v: Vectors,
      p: FrontEndResult.Planned,
      rep: Option[RetrievalReport],
      run: RunContext,
      lim: RuntimeLimits = TestConfig.limits()
  ): SemanticReport = v.agent(lim).retrieve(SemanticInput.from(p, rep), run)

  def builder(
      lim: RuntimeLimits = TestConfig.limits(),
      rag: RagBounds = TestConfig.rag()
  ): EvidenceBuilderAgent = new EvidenceBuilderAgent(lim, rag)
end EvidenceFx
