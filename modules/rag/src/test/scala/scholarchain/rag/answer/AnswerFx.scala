package scholarchain.rag.answer

import scholarchain.core.model.{
  CollaborationMetric,
  EvidenceItem,
  OperationTarget,
  QueryOperation as Op,
  YearWindow
}
import scholarchain.rag.TestSupport
import scholarchain.rag.evidence.{
  EvidenceBuildResult,
  EvidenceBuilderAgent,
  EvidenceFx,
  EvidenceInput,
  TestConfig
}
import scholarchain.rag.graph.{GraphFake, RetrievalReport}
import scholarchain.rag.pipeline.RunContext
import scholarchain.rag.resolve.FakeGraph
import scholarchain.rag.retrieval.Deployment
import scholarchain.rag.semantic.SemanticReport
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.*

/** A read port for the pipeline tests: names come from the resolver's scripted name graph, the rest
  * from the retrieval tests' scripted graph. Both implement the real `GraphReadPort`.
  */
final class CombinedPort(names: FakeGraph, graph: GraphFake) extends GraphReadPort:
  def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]] =
    graph.researcher(q)
  def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]] =
    graph.coauthors(q)
  def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]] =
    graph.coauthorEdge(q)
  def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]] =
    graph.neighbourhood(q)
  def candidatesByNormalizedName(
      q: MentionsByNormalizedNameQuery
  ): Either[StorageError, NameCandidates] = names.candidatesByNormalizedName(q)
  def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers] =
    graph.rankByMetric(q)

/** Fixtures of the 9d tests: a complete evidence build for a plan, built by the real stages. */
object AnswerFx:
  import EvidenceFx.W1
  val W2: YearWindow = GraphFake.W2
  val Snap: String = Deployment.Snapshot
  val Q = "How do Alda Quorvane and Sered Vask work on deep learning optimization?"
  val Both = Vector("Alda Quorvane", "Sered Vask")

  /** One query run through the real front stages (resolver with the scripted name graph). */
  final class Scn(
      val ops: Vector[Op],
      val targets: Vector[OperationTarget],
      val queryId: String = TestSupport.queryId("A"),
      val question: String = Q,
      env: Map[String, String] = Map.empty,
      names: Vector[String] = Both,
      windows: Vector[YearWindow] = Vector(W1),
      val graph: GraphFake = EvidenceFx.graph(),
      val nameGraph: FakeGraph = EvidenceFx.names,
      topics: Vector[String] = Vector.empty,
      withSemantic: Boolean = false
  ):
    val lim = TestConfig.limits(env)
    val rag = TestConfig.rag()
    val run = RunContext(graph.runId, Snap)
    val planned = EvidenceFx.planned(
      queryId,
      question,
      ops,
      targets,
      names,
      run,
      topics = topics,
      windows = windows,
      graph = nameGraph,
      lim = lim
    )
    val rep: RetrievalReport = EvidenceFx.retrieve(planned, graph, Snap, lim)
    lazy val sem: SemanticReport =
      if withSemantic then EvidenceFx.semantic(vectors, planned, Some(rep), run, lim)
      else SemanticReport.Empty
    def builder: EvidenceBuilderAgent = EvidenceFx.builder(lim, rag)
    lazy val build: EvidenceBuildResult =
      builder.build(EvidenceInput(planned, Some(rep), sem, run))
        .fold(e => throw new AssertionError(e.message), identity)
    def bundle = build.bundle

  /** One shared vector deployment (loading it is the slow part). */
  lazy val vectors: EvidenceFx.Vectors = new EvidenceFx.Vectors()

  def target(
      op: Op,
      names: Vector[String] = Vector.empty,
      metric: Option[CollaborationMetric] = None,
      limit: Option[Int] = None
  ): OperationTarget = EvidenceFx.target(op, names, metric, limit)

  /** Community comparison of both researchers: collaboration, community and structure items. */
  def community(
      env: Map[String, String] = Map.empty,
      id: String = TestSupport.queryId("A")
  ): Scn =
    new Scn(
      Vector(Op.CommunityComparison),
      Vector(target(Op.CommunityComparison, Both)),
      queryId = id,
      env = env
    )

  /** Temporal comparison of one researcher over two windows: collaboration items per window. */
  def temporal(id: String = TestSupport.queryId("T")): Scn =
    new Scn(
      Vector(Op.TemporalComparison),
      Vector(target(Op.TemporalComparison, Vector("Alda Quorvane"))),
      queryId = id,
      names = Vector("Alda Quorvane"),
      windows = Vector(W1, W2)
    )

  /** A chain 1-2-3 and a shortest path from Alda to Tamar. With a depth cap of 1 the search stops
    * within its bounds; with the default it finds the path.
    */
  def path(env: Map[String, String] = Map.empty, id: String = TestSupport.queryId("P")): Scn =
    val g = EvidenceFx.graph()
    g.addEdge(2, 3)
    new Scn(
      Vector(Op.ShortestPath),
      Vector(target(Op.ShortestPath, Vector("Alda Quorvane", "Tamar Quill"))),
      queryId = id,
      question = "What is the shortest path between Alda Quorvane and Tamar Quill?",
      env = env,
      names = Vector("Alda Quorvane", "Tamar Quill"),
      graph = g
    )

  /** Semantic explanation of both researchers (profiles with metric-looking numbers). */
  def semanticExplanation(id: String = TestSupport.queryId("S")): Scn =
    new Scn(
      Vector(Op.SemanticExplanation),
      Vector(target(Op.SemanticExplanation)),
      queryId = id,
      withSemantic = true
    )

  // ---------------------------------------------------------------- finding evidence

  def graphItems(b: EvidenceBuildResult): Vector[EvidenceItem] = b.bundle.graphEvidence

  def metricOf(b: EvidenceBuildResult, group: String, rid: String, window: String): EvidenceItem =
    graphItems(b).find(e =>
      e.attributes.get("measureGroup").contains(group) &&
        e.attributes.get("researcherId").contains(rid) &&
        e.attributes.get("window").contains(window)
    ).getOrElse(throw new AssertionError(s"no $group item for $rid in $window"))

  def ofKind(b: EvidenceBuildResult, kind: String): Vector[EvidenceItem] =
    graphItems(b).filter(_.attributes.get("evidenceKind").contains(kind))

  /** A typed claim; the caller names the slots the claim type uses. */
  def claim(
      tpe: ClaimType,
      ids: Vector[String],
      metric: Option[CollaborationMetric] = None,
      value: Option[String] = None,
      window: Option[YearWindow] = None,
      researchers: Vector[String] = Vector.empty,
      path: Vector[String] = Vector.empty,
      version: Option[String] = None,
      baseWindow: Option[YearWindow] = None,
      positions: Vector[Int] = Vector.empty,
      hops: Option[Int] = None,
      joint: Option[Int] = None,
      shortest: Option[Boolean] = None,
      limitation: Option[LimitationCode] = None,
      stance: Option[IdentityStance] = None
  ): SynthClaim = SynthClaim(
    tpe,
    ids,
    metric,
    version,
    value,
    window,
    baseWindow,
    researchers,
    path,
    positions,
    hops,
    joint,
    shortest,
    limitation,
    stance
  )

  /** One claim of a model reply as JSON, the way a model would write it (v2: typed slots only). */
  def jclaim(
      tpe: String,
      ids: Vector[String],
      metric: Option[String] = None,
      value: Option[String] = None,
      window: Option[(Int, Int)] = None,
      researchers: Vector[String] = Vector.empty,
      path: Vector[String] = Vector.empty,
      baseWindow: Option[(Int, Int)] = None,
      positions: Vector[Int] = Vector.empty,
      hops: Option[Int] = None,
      joint: Option[Int] = None,
      shortest: Option[Boolean] = None,
      limitation: Option[String] = None,
      stance: Option[String] = None
  ): ujson.Obj =
    def win(w: Option[(Int, Int)]): ujson.Value =
      w.fold[ujson.Value](ujson.Null)((s, e) => ujson.Obj("startYear" -> s, "endYear" -> e))
    ujson.Obj(
      "claimType" -> tpe,
      "evidenceIds" -> ujson.Arr.from(ids.map(ujson.Str(_))),
      "metric" -> metric.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "metricVersion" -> ujson.Null,
      "value" -> value.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "window" -> win(window),
      "baseWindow" -> win(baseWindow),
      "researcherIds" -> ujson.Arr.from(researchers.map(ujson.Str(_))),
      "pathNodes" -> ujson.Arr.from(path.map(ujson.Str(_))),
      "rankPositions" -> ujson.Arr.from(positions.map(p => ujson.Num(p.toDouble))),
      "hopCount" -> hops.fold[ujson.Value](ujson.Null)(h => ujson.Num(h.toDouble)),
      "jointCount" -> joint.fold[ujson.Value](ujson.Null)(h => ujson.Num(h.toDouble)),
      "shortest" -> shortest.fold[ujson.Value](ujson.Null)(ujson.Bool(_)),
      "limitationCode" -> limitation.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "identityStance" -> stance.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    )

  /** A whole model reply (strict JSON text). */
  def jreply(claims: ujson.Obj*): String =
    ujson.write(
      ujson.Obj("schemaVersion" -> "answer-synthesis-output-v2", "claims" -> ujson.Arr.from(claims))
    )

  val RunId: String = TestSupport.RunId
end AnswerFx
