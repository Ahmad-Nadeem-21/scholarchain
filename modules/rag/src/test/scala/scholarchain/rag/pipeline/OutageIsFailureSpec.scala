package scholarchain.rag.pipeline

import java.nio.file.{Files, Path, Paths}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{
  LlmModelIdentity,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError
}
import scholarchain.rag.evidence.EvidenceFx
import scholarchain.rag.plan.PlannerTestSupport.{reply as planReply, target as planTarget}
import scholarchain.rag.resolve.FakeGraph
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.SessionStatus

/** Repair R-1 (Phase 10, defects D-1 and D-2): a store or graph outage is a FAILURE of the run
  * (`GRAPH_UNAVAILABLE`, session FAILED), never an abstention; and no store, breaker, model or
  * exception text reaches any user-facing text.
  *
  * Every error below carries [[Marker]]. The marker must never appear in a result's summary,
  * statements, abstention reason or limitation lines.
  */
class OutageIsFailureSpec extends AnyFunSuite:

  private val Marker = "MARKER-7f3a-DOWNSTREAM-services-circuit-open:graph:1"

  private val QComm =
    "Compare the communities of Alda Quorvane and Sered Vask between 2015 and 2019."
  private val Both = Seq("Alda Quorvane", "Sered Vask")
  private def commPlan = planReply(
    Seq("COMMUNITY_COMPARISON"),
    Seq(planTarget("COMMUNITY_COMPARISON", Both)),
    Both,
    windows = Seq((2015, 2019))
  )

  private val QComp = "Which connected component is Alda Quorvane in between 2015 and 2019?"
  private def compPlan = planReply(
    Seq("COMPONENT_LOOKUP"),
    Seq(planTarget("COMPONENT_LOOKUP", Seq("Alda Quorvane"))),
    Seq("Alda Quorvane"),
    windows = Seq((2015, 2019))
  )

  private def userText(r: PipelineResult): String = r match
    case a: PipelineResult.Abstained =>
      val parts = Vector(a.abstention.summary, a.abstention.reasonCode) ++
        a.abstention.statements.map(_.text) ++ a.audit.flatMap(_.abstentionReason).toVector
      parts.mkString("\n")
    case a: PipelineResult.Answered =>
      (a.answer.summary +: a.statements.map(_.text)).mkString("\n")
    case other => other.toString

  private def abstained(r: PipelineResult): PipelineResult.Abstained = r match
    case a: PipelineResult.Abstained => a
    case other => fail(other.toString)

  private def failedWithGraphUnavailable(rig: Rig, r: PipelineResult): Unit =
    val ab = abstained(r)
    assert(ab.abstention.reasonCode == QueryPipeline.GraphUnavailable, ab.abstention.toString)
    assert(ab.abstention.summary == QueryPipeline.GraphUnavailableText)
    val s = rig.session(ab.sessionId)
    assert(
      s.status == SessionStatus.Failed && s.failureCode.contains(QueryPipeline.GraphUnavailable)
    )
    assert(!userText(r).contains(Marker), userText(r))
    assert(!userText(r).contains("CLARIFICATION_NEEDED"))
    assert(rig.synthLlm.calls == 0, "no model is called for an outage")

  private def nameOutage(e: StorageError): FakeGraph =
    val names = EvidenceFx.names
    names.nameErrors = Map("alda quorvane" -> e)
    names

  // ---------------------------------------------------------------- D-1: resolution outage

  /** StorageError case -> failure (true) or data answer that abstains (false). */
  private val Classification: Vector[(StorageError, Boolean)] = Vector(
    StorageError.Transient(Marker) -> true,
    StorageError.InvalidArgument(Marker) -> true,
    StorageError.TooLarge(Marker, 2L, 1L) -> true,
    StorageError.ConflictingContent(Marker, "sha256:a", "sha256:b") -> true,
    StorageError.Invalid(Marker, Vector(Marker)) -> true,
    StorageError.NotLoadable(Marker) -> true,
    StorageError.ScopeMismatch(Marker, "e", "r") -> true,
    StorageError.TargetNotClaimed(Marker) -> true,
    StorageError.StaleState(Marker, "e", "a") -> true,
    StorageError.IntegrityFailure(Marker) -> true,
    StorageError.IndexMissing(Marker) -> true,
    StorageError.NoCurrentRun(Marker) -> true,
    StorageError.EmbeddingModelMismatch("a", "b") -> true,
    StorageError.NotFound(Marker) -> false,
    StorageError.WindowNotServed("2015-2019", "run:v1:x", Vector("2010-2014")) -> false
  )

  test("the classification table covers every StorageError case") {
    // a new StorageError case must be classified here (the match below is exhaustive on the
    // sealed trait)
    def covered(e: StorageError): Boolean = e match
      case _: StorageError.InvalidArgument | _: StorageError.TooLarge |
          _: StorageError.ConflictingContent | _: StorageError.NotFound | _: StorageError.Invalid |
          _: StorageError.NotLoadable | _: StorageError.ScopeMismatch |
          _: StorageError.TargetNotClaimed | _: StorageError.StaleState |
          _: StorageError.WindowNotServed | _: StorageError.IntegrityFailure |
          _: StorageError.IndexMissing | _: StorageError.NoCurrentRun |
          _: StorageError.EmbeddingModelMismatch | _: StorageError.Transient => true
    assert(Classification.forall(c => covered(c._1)))
    assert(Classification.map(_._1.getClass).distinct.size == 15)
  }

  Classification.foreach { (err, isFailure) =>
    val label = err.getClass.getSimpleName
    if isFailure then
      test(s"D-1: $label during name resolution ends the run FAILED with GRAPH_UNAVAILABLE") {
        val rig = new Rig(QComm, commPlan, _ => "unused", names = nameOutage(err))
        failedWithGraphUnavailable(rig, rig.pipeline.run(rig.request()))
      }
    else
      test(s"D-1: $label during name resolution is a data answer and still abstains") {
        val rig = new Rig(QComm, commPlan, _ => "unused", names = nameOutage(err))
        val ab = abstained(rig.pipeline.run(rig.request()))
        assert(ab.abstention.reasonCode == "CLARIFICATION_NEEDED", ab.abstention.toString)
        assert(!userText(ab).contains(Marker), userText(ab))
        assert(rig.session(ab.sessionId).failureCode.contains("CLARIFICATION_NEEDED"))
      }
  }

  test("D-1: a name lookup by researcher ID that fails in the store is also a failure") {
    val id = FakeGraph.rid(1)
    val q = s"Which connected component is $id in between 2015 and 2019?"
    val plan = planReply(
      Seq("COMPONENT_LOOKUP"),
      Seq(planTarget("COMPONENT_LOOKUP", Seq(id))),
      Seq(id),
      windows = Seq((2015, 2019))
    )
    val g = EvidenceFx.graph()
    g.failing = Map("researcher" -> StorageError.Transient(Marker))
    val rig = new Rig(q, plan, _ => "unused", graph = g)
    failedWithGraphUnavailable(rig, rig.pipeline.run(rig.request()))
  }

  test("D-1: an ambiguous name whose coauthor context cannot be read because of an outage fails") {
    val names = EvidenceFx.names
    names.candidatesByKey += ("alda quorvane" -> Vector(
      FakeGraph.candidate(1, "Alda Quorvane"),
      FakeGraph.candidate(5, "Alda Quorvane")
    ))
    val g = EvidenceFx.graph()
    g.failing = Map("coauthors" -> StorageError.Transient(Marker))
    val rig = new Rig(QComp, compPlan, _ => "unused", graph = g, names = names)
    failedWithGraphUnavailable(rig, rig.pipeline.run(rig.request()))
  }

  test("an ambiguous name whose window is not served stays an abstention (a data answer)") {
    val names = EvidenceFx.names
    names.candidatesByKey += ("alda quorvane" -> Vector(
      FakeGraph.candidate(1, "Alda Quorvane"),
      FakeGraph.candidate(5, "Alda Quorvane")
    ))
    val g = EvidenceFx.graph()
    g.failing = Map("coauthors" -> StorageError.WindowNotServed("2015-2019", "r", Vector.empty))
    val rig = new Rig(QComp, compPlan, _ => "unused", graph = g, names = names)
    val ab = abstained(rig.pipeline.run(rig.request()))
    assert(ab.abstention.reasonCode == "CLARIFICATION_NEEDED")
  }

  test("a genuinely ambiguous name still abstains with its candidates") {
    val names = EvidenceFx.names
    names.candidatesByKey += ("alda quorvane" -> Vector(
      FakeGraph.candidate(1, "Alda Quorvane"),
      FakeGraph.candidate(5, "Alda Quorvane")
    ))
    val rig = new Rig(QComp, compPlan, _ => "unused", names = names)
    val ab = abstained(rig.pipeline.run(rig.request()))
    assert(ab.abstention.reasonCode == "CLARIFICATION_NEEDED")
    assert(ab.abstention.summary.contains(FakeGraph.rid(5)))
  }

  test("a name nobody has still abstains as not found") {
    val names = EvidenceFx.names
    names.candidatesByKey = names.candidatesByKey - "alda quorvane"
    val rig = new Rig(QComp, compPlan, _ => "unused", names = names)
    val ab = abstained(rig.pipeline.run(rig.request()))
    assert(ab.abstention.reasonCode == "CLARIFICATION_NEEDED")
    assert(ab.abstention.summary.contains("No researcher named"))
  }

  // ---------------------------------------------------------------- other deterministic stages

  private val QDirect = "Who are the coauthors of Alda Quorvane between 2015 and 2019?"
  private def directPlan = planReply(
    Seq("DIRECT_COAUTHORS"),
    Seq(planTarget("DIRECT_COAUTHORS", Seq("Alda Quorvane"))),
    Seq("Alda Quorvane"),
    windows = Seq((2015, 2019))
  )

  Seq(
    ("researcher", QComm, commPlan),
    ("coauthors", QDirect, directPlan)
  ).foreach { (kind, q, plan) =>
    test(s"an outage of the graph read '$kind' during retrieval fails the run, not an abstention") {
      val g = EvidenceFx.graph()
      g.failing = Map(kind -> StorageError.Transient(Marker))
      val rig = new Rig(q, plan, _ => "unused", graph = g)
      val r = rig.pipeline.run(rig.request())
      assert(g.count(kind) > 0, "the scenario must reach the failing read")
      failedWithGraphUnavailable(rig, r)
    }
  }

  test("an outage while verifying a path hop fails the run") {
    val q = "What is the shortest path between Alda Quorvane and Sered Vask between 2015 and 2019?"
    val g = EvidenceFx.graph()
    g.addEdge(1, 2)
    val plan = planReply(
      Seq("SHORTEST_PATH"),
      Seq(planTarget("SHORTEST_PATH", Both)),
      Both,
      windows = Seq((2015, 2019))
    )
    g.failing = Map("coauthorEdge" -> StorageError.Transient(Marker))
    val rig = new Rig(q, plan, _ => "unused", graph = g)
    val r = rig.pipeline.run(rig.request())
    assert(g.count("coauthorEdge") > 0, "the scenario must reach hop verification")
    failedWithGraphUnavailable(rig, r)
  }

  // ---------------------------------------------------------------- D-2: replay

  test("D-2: the stored outcome of an outage is FAILED, so the key replays a failure") {
    val names = nameOutage(StorageError.Transient(Marker))
    val rig = new Rig(QComm, commPlan, _ => "unused", names = names)
    val first = rig.pipeline.run(rig.request())
    failedWithGraphUnavailable(rig, first)
    // the graph recovers; the same key does not run again and does not say "choose a researcher"
    names.nameErrors = Map.empty
    rig.pipeline.run(rig.request()) match
      case PipelineResult.Replayed(_, rec) =>
        assert(rec.status == SessionStatus.Failed)
        assert(rec.failureCode.contains(QueryPipeline.GraphUnavailable))
        assert(!rec.failureCode.contains("CLARIFICATION_NEEDED"))
      case other => fail(other.toString)
    assert(rig.synthLlm.calls == 0)
  }

  // ---------------------------------------------------------------- no raw error text

  private final class FailingLlm(error: ModelCallError) extends LlmPort:
    def model: LlmModelIdentity = Rig.SynthModel
    def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] = Left(error)

  Seq[ModelCallError](ModelCallError.Permanent(Marker), ModelCallError.Transient(Marker)).foreach {
    e =>
      test(s"model error text (${e.getClass.getSimpleName}) never reaches the abstention text") {
        val rig = new Rig(QComm, commPlan, _ => "unused", synthPort = Some(new FailingLlm(e)))
        val ab = abstained(rig.pipeline.run(rig.request()))
        assert(ab.abstention.reasonCode == "SYNTHESIS_MODEL_FAILED", ab.abstention.toString)
        assert(!userText(ab).contains(Marker), userText(ab))
        assert(ab.abstention.summary.contains("[SYNTHESIS_MODEL_FAILED]"))
      }
  }

  test("a distinctive error planted in every graph port path never reaches any user text") {
    val kinds = Seq("researcher", "coauthors", "coauthorEdge", "neighbourhood", "rankByMetric")
    val runs =
      for
        kind <- kinds :+ "name"
        (q, plan) <- Seq(QComm -> commPlan, QComp -> compPlan)
      yield
        val g = EvidenceFx.graph()
        val names = EvidenceFx.names
        if kind == "name" then
          names.nameErrors = Map(
            "alda quorvane" -> StorageError.Transient(Marker),
            "sered vask" -> StorageError.Invalid(Marker, Vector(Marker))
          )
        else g.failing = Map(kind -> StorageError.Transient(Marker))
        val rig = new Rig(q, plan, _ => "unused", graph = g, names = names)
        userText(rig.pipeline.run(rig.request()))
    assert(runs.size == 12)
    assert(runs.forall(t => !t.contains(Marker)), runs.find(_.contains(Marker)).getOrElse(""))
  }

  test("source scan: no user-text file interpolates an error, exception or downstream message") {
    val root = mainSources()
    val files = Seq(
      "answer/Abstentions.scala",
      "pipeline/QueryPipeline.scala",
      "answer/AnswerAssembler.scala",
      "answer/ClaimDisplay.scala"
    ).map(root.resolve("scholarchain").resolve("rag").resolve(_))
    val bad = """\.message\b|getMessage|\.getLocalizedMessage|\.getCause|printStackTrace"""
    files.foreach { f =>
      assert(Files.isRegularFile(f), s"missing $f")
      val code = new String(Files.readAllBytes(f), "UTF-8").linesIterator
        .filterNot(_.trim.startsWith("//")).filterNot(_.trim.startsWith("*")).mkString("\n")
      assert(bad.r.findFirstIn(code).isEmpty, s"$f interpolates error text")
    }
  }

  private def mainSources(): Path =
    var dir: Path = Paths.get(sys.props("user.dir")).toAbsolutePath
    var found: Option[Path] = None
    while found.isEmpty && dir != null do
      val c = dir.resolve("modules").resolve("rag").resolve("src").resolve("main").resolve("scala")
      if Files.isDirectory(c) then found = Some(c)
      else
        val here = dir.resolve("src").resolve("main").resolve("scala")
        if dir.getFileName != null && dir.getFileName.toString == "rag" && Files.isDirectory(here)
        then found = Some(here)
        else dir = dir.getParent
    found.getOrElse(fail("rag main sources not found"))
end OutageIsFailureSpec
