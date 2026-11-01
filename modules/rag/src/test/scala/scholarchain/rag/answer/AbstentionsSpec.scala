package scholarchain.rag.answer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{CollaborationMetric as CM, EvidenceType, QueryOperation as Op}
import scholarchain.rag.answer.AnswerFx.*
import scholarchain.rag.evidence.EvidenceFx.{Alda, Sered}
import scholarchain.rag.evidence.{EvidenceFx, EvidenceInput, OperationStatus, TestConfig}
import scholarchain.rag.graph.RankingResult
import scholarchain.rag.resolve.FakeGraph

/** The deterministic abstaining answers: built from the operation statuses, with no model. */
class AbstentionsSpec extends AnyFunSuite:

  private def ambiguousNames(key: String, n: Int, other: Int) =
    val g = EvidenceFx.names
    g.candidatesByKey += (key -> Vector(
      FakeGraph.candidate(n, key.split(" ").map(_.capitalize).mkString(" ")),
      FakeGraph.candidate(other, key.split(" ").map(_.capitalize).mkString(" "))
    ))
    g

  private def ids(s: Scn) = s.bundle.graphEvidence.map(_.evidenceId).toSet

  test(
    "an ambiguous name lists the candidates with their identity evidence IDs and asks for an ID"
  ) {
    val s = new Scn(
      Vector(Op.ComponentLookup),
      Vector(target(Op.ComponentLookup, Vector("Alda Quorvane"))),
      names = Vector("Alda Quorvane"),
      nameGraph = ambiguousNames("alda quorvane", 1, 5)
    )
    val st = Abstentions.statements(s.build)
    assert(st.size == 1 && st.head.abstains && st.head.code == Abstentions.ClarificationNeeded)
    val text = st.head.text
    assert(text.contains(Alda) && text.contains(FakeGraph.rid(5)))
    assert(text.contains("choose one by its researcher ID"))
    val identity = s.bundle.graphEvidence.filter(_.evidenceType == EvidenceType.IdentityMatch)
    assert(identity.size == 2)
    assert(st.head.evidenceIds.toSet == identity.map(_.evidenceId).toSet)
    assert(st.head.evidenceIds.forall(ids(s).contains))
    assert(Abstentions.modelOperations(s.build).isEmpty)
    assert(identity.forall(_.attributes("resolutionOutcome") == "AMBIGUOUS"))
  }

  test("a name with no researcher says so and cites the NOT_FOUND item") {
    val g = EvidenceFx.names
    g.candidatesByKey = g.candidatesByKey - "alda quorvane"
    val s = new Scn(
      Vector(Op.ComponentLookup),
      Vector(target(Op.ComponentLookup, Vector("Alda Quorvane"))),
      names = Vector("Alda Quorvane"),
      nameGraph = g
    )
    val st = Abstentions.statements(s.build).head
    assert(st.text.contains("No researcher named \"Alda Quorvane\""))
    assert(st.evidenceIds.nonEmpty && st.evidenceIds.forall(ids(s).contains))
  }

  test("a mixed query answers what it can and labels the rest") {
    val s = new Scn(
      Vector(Op.MaximumTeamSize, Op.ComponentLookup),
      Vector(
        target(Op.MaximumTeamSize, Vector("Alda Quorvane")),
        target(Op.ComponentLookup, Vector("Sered Vask"))
      ),
      nameGraph = ambiguousNames("sered vask", 2, 7)
    )
    assert(Abstentions.modelOperations(s.build).map(_.operation) == Vector(Op.MaximumTeamSize))
    val st = Abstentions.statements(s.build)
    assert(st.map(_.operation) == Vector(Op.ComponentLookup) && st.forall(_.abstains))
    assert(st.head.text.contains(Sered))
  }

  test("INSTITUTION_FILTER is an explicit not-supported abstention (D-02 Q5)") {
    val s = new Scn(Vector(Op.InstitutionFilter), Vector.empty, names = Vector.empty)
    val st = Abstentions.statements(s.build)
    assert(st.size == 1 && st.head.code == Abstentions.NotSupported && st.head.abstains)
    assert(st.head.text.contains("not supported"))
    assert(Abstentions.modelOperations(s.build).isEmpty)
  }

  private def over(s: Scn, env: Map[String, String]) =
    EvidenceFx.builder(TestConfig.limits(env), TestConfig.rag())
      .build(EvidenceInput(s.planned, Some(s.rep), s.sem, s.run))
      .fold(e => fail(e.message), identity)

  test(
    "evidence over the bound, refused evidence and missing evidence each abstain with a reason"
  ) {
    val s = new Scn(Vector(Op.ComponentLookup), Vector(target(Op.ComponentLookup, Both)))
    val budget = over(s, Map("SCHOLARCHAIN_RUNTIME_MAX_GRAPH_EVIDENCE_ITEMS" -> "3"))
    val b = Abstentions.statements(budget).head
    assert(b.code == Abstentions.EvidenceOverBudget && b.text.contains("never answered from part"))

    val r = new Scn(
      Vector(Op.ResearcherRanking),
      Vector(target(Op.ResearcherRanking, metric = Some(CM.PublicationCount), limit = Some(3)))
    )
    val bad = r.rep.results.map {
      case x: RankingResult =>
        x.copy(evidence = x.evidence.map(e => e.copy(attributes = e.attributes - "metricVersion")))
      case other => other
    }
    val refused = EvidenceFx.builder(r.lim, r.rag).build(
      EvidenceInput(
        r.planned,
        Some(r.rep.copy(results = bad, evidence = bad.flatMap(_.evidence))),
        r.sem,
        r.run
      )
    ).toOption.get
    assert(refused.operations.head.status.isInstanceOf[OperationStatus.EvidenceRefused])
    val rf = Abstentions.statements(refused).head
    assert(rf.code == Abstentions.EvidenceRefused && rf.text.contains("metricVersion"))

    val none = EvidenceFx.builder(r.lim, r.rag)
      .build(EvidenceInput(r.planned, None, r.sem, r.run)).toOption.get
    assert(Abstentions.statements(none).head.code == Abstentions.NoGraphRetrieval)
    val empty = r.rep.copy(
      results = r.rep.results.map {
        case x: RankingResult => x.copy(evidence = Vector.empty)
        case other => other
      },
      evidence = Vector.empty
    )
    val noEv = EvidenceFx.builder(r.lim, r.rag)
      .build(EvidenceInput(r.planned, Some(empty), r.sem, r.run)).toOption.get
    assert(Abstentions.statements(noEv).head.code == Abstentions.NoEvidence)
    Vector(budget, refused, none, noEv).foreach(x => assert(Abstentions.modelOperations(x).isEmpty))
  }

  test("a semantic operation with no context found says so and the model is not called for it") {
    val s = new Scn(Vector(Op.SemanticExplanation), Vector(target(Op.SemanticExplanation)))
    val st = Abstentions.statements(s.build)
    assert(st.map(_.code) == Vector(Abstentions.NoContext) && st.head.abstains)
    assert(Abstentions.modelOperations(s.build).isEmpty)
    val withContext = semanticExplanation()
    assert(Abstentions.modelOperations(withContext.build).map(_.operation) == Vector(
      Op.SemanticExplanation
    ))
    assert(Abstentions.statements(withContext.build).isEmpty)
  }

  test(
    "a path search that hit its bounds says 'no path within these bounds', never 'no path exists'"
  ) {
    val s = path(Map("SCHOLARCHAIN_RUNTIME_PATH_SEARCH_MAX_DEPTH" -> "1"))
    val st = Abstentions.statements(s.build)
    assert(st.size == 1)
    val one = st.head
    assert(!one.abstains && one.code == Abstentions.NoPathWithinBounds)
    assert(one.text.contains("within these bounds") && one.text.contains(
      "does not show that no path exists"
    ))
    val item = ofKind(s.build, "PATH_SEARCH_BOUNDS").head
    assert(one.evidenceIds == Vector(item.evidenceId))
    assert(item.attributes("searchOutcome") != Abstentions.NoPathExistsOutcome)
    assert(Abstentions.modelOperations(s.build).isEmpty, "the system states this itself")
    assert(Abstentions.abstentions(s.build).isEmpty)
  }

  test("'no path exists' is stated only when the search proved it") {
    val s = new Scn(
      Vector(Op.ShortestPath),
      Vector(target(Op.ShortestPath, Vector("Alda Quorvane", "Tamar Quill"))),
      question = "What is the shortest path between Alda Quorvane and Tamar Quill?",
      names = Vector("Alda Quorvane", "Tamar Quill")
    )
    val item = ofKind(s.build, "PATH_SEARCH_BOUNDS").head
    val one = Abstentions.statements(s.build).head
    assert(
      item.attributes("searchOutcome") == Abstentions.NoPathExistsOutcome,
      item.attributes.toString
    )
    assert(one.code == Abstentions.NoPathExists && one.text.startsWith("No path exists between"))
    assert(one.evidenceIds == Vector(item.evidenceId) && !one.abstains)
  }

  test("a found path is answered by the model, not stated by the system") {
    val s = path()
    assert(Abstentions.statements(s.build).isEmpty)
    assert(Abstentions.modelOperations(s.build).map(_.operation) == Vector(Op.ShortestPath))
  }
end AbstentionsSpec
