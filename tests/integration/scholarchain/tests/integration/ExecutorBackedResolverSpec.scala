package scholarchain.tests.integration

import java.text.Normalizer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EvidenceType, QueryOperation, YearWindow}
import scholarchain.core.text.NameNormalization
import scholarchain.rag.pipeline.{FrontEndResult, QueryFrontEnd}
import scholarchain.rag.resolve.{
  AmbiguityReason,
  CoauthorContext,
  IdentityConfidence,
  NameOutcome,
  OperationReadiness,
  ResearcherResolverAgent
}
import scholarchain.tests.support.{Phase9Graph, Phase9Support}
import scholarchain.tests.support.Phase9Support.{reply, script, target}

/** Phase 9 step 9a, test-engineer part T1: the researcher resolver over the REAL storage read port.
  *
  * Rag's own tests drive the resolver with a scripted `FakeGraph`. Here the graph is the output of
  * one real Spark run, loaded by the real Neptune loader into storage's in-memory graph, and read
  * through `ExecutorGraphReadPort` and the real parameterized template
  * `mentions-by-normalized-name-v1`. The stored `normalizedName` was made by hadoop's `TextNorm`;
  * the typed name is normalized by core, so each name test also exercises the D-02 Q1 pin end to
  * end.
  *
  * Expected (resolver rules, in order, decision D-03 Q-R1): no candidate is NotFound; more than one
  * candidate or a cut list is Ambiguous (nothing chosen); one accepted-linked candidate with an
  * uncut list is Resolved with High confidence; one single-mention candidate whose identity status
  * is NO_CANDIDATE or REJECTED_ONLY (every mention status equal, every outcome the implied one) is
  * Resolved with Low confidence; every other single candidate (CONFLICT_CANDIDATE,
  * UNRESOLVED_CANDIDATE, internal disagreement, mixed statuses) is IdentityUncertain.
  */
class ExecutorBackedResolverSpec extends AnyFunSuite:

  private lazy val graph = Phase9Graph.port()

  private def resolver(env: Map[String, String] = Map.empty): ResearcherResolverAgent =
    new ResearcherResolverAgent(graph, Phase9Support.limits(env))

  private def out(name: String, env: Map[String, String] = Map.empty): NameOutcome =
    resolver(env).resolveName(name, None)

  private def idOf(person: String): String = Phase9Graph.id(person)

  private def nfd(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD)

  // ------------------------------------------------------------------ the fixture itself

  test("fixture: the real load produced a graph whose researcher IDs are the core-derived ones") {
    val ids = Phase9Graph.Anchors.keys.map(Phase9Graph.id).toVector
    assert(ids.size == 16 && ids.distinct.size == 16, ids.size)
    assert(Phase9Graph.displayName("alice") == "Alice Arden")
    assert(Phase9Graph.displayName("sam2") == "Sam Lee 0002")
  }

  // ------------------------------------------------------------------ unique LINKED researcher

  test("a unique LINKED researcher is Resolved to the core-derived canonical ID") {
    out("Alice Arden") match
      case NameOutcome.Resolved(typed, key, id, c) =>
        assert(typed == "Alice Arden" && key == "alice arden")
        assert(id == idOf("alice") && c.researcherId == id)
        assert(c.identityStatus == "LINKED" && c.researcherMentionCount == 3)
        assert(c.nameMentionCount.contains(3L))
        val r = c.resolution.getOrElse(fail("no resolution facts"))
        assert(r.statuses == Vector("LINKED") && r.outcomes == Vector("ACCEPTED"))
      case other => fail(s"expected Resolved, got $other")
  }

  test("typed variants (case, extra spaces, tabs, punctuation) resolve to the same researcher") {
    val variants =
      Vector("alice arden", "  ALICE   ARDEN ", "Alice\tArden", "Alice-Arden", "Alice, Arden.")
    variants.foreach { v =>
      out(v) match
        case NameOutcome.Resolved(_, _, id, _) => assert(id == idOf("alice"), v)
        case other => fail(s"'$v': expected Resolved, got $other")
    }
  }

  test("NFD, precomposed and accent-free typings of an accented stored name resolve identically") {
    val precomposed = "Ren" + new String(Character.toChars(0xe9)) + "e Roux"
    val decomposed = nfd(precomposed)
    assert(precomposed != decomposed)
    val plain = "Renee Roux"
    Vector(precomposed, decomposed, plain, plain.toUpperCase).foreach { v =>
      out(v) match
        case NameOutcome.Resolved(_, key, id, c) =>
          assert(id == idOf("renee"), v)
          assert(key == NameNormalization.lookupKey(precomposed))
          assert(c.identityStatus == "LINKED" && c.researcherMentionCount == 2)
        case other => fail(s"'$v': expected Resolved, got $other")
    }
  }

  test("a homonym number typed by the user is not a DBLP suffix: 'Alice Arden 0001' is NotFound") {
    // lookupKey is the non-DBLP form, so the digits stay in the key; nothing is stored under it
    out("Alice Arden 0001") match
      case NameOutcome.NotFound(_, key) => assert(key == "alice arden 0001")
      case other => fail(s"expected NotFound, got $other")
  }

  // ------------------------------------------------------------------ canonical-ID input

  test(
    "a canonical researcher ID is looked up exactly and Resolved when the researcher is LINKED"
  ) {
    out(idOf("alice")) match
      case NameOutcome.Resolved(typed, _, id, c) =>
        assert(typed == idOf("alice") && id == idOf("alice"))
        assert(c.displayName == "Alice Arden" && c.identityStatus == "LINKED")
      case other => fail(s"expected Resolved, got $other")
  }

  test("a canonical ID of a CONFLICT or UNRESOLVED researcher is IdentityUncertain, not Resolved") {
    out(idOf("dana")) match
      case NameOutcome.IdentityUncertain(_, _, c, statuses) =>
        assert(c.researcherId == idOf("dana") && statuses == Vector("CONFLICT_CANDIDATE"))
      case other => fail(s"expected IdentityUncertain, got $other")
    out(idOf("una")) match
      case NameOutcome.IdentityUncertain(_, _, c, statuses) =>
        assert(c.researcherId == idOf("una") && statuses == Vector("UNRESOLVED_CANDIDATE"))
      case other => fail(s"expected IdentityUncertain, got $other")
  }

  test("a canonical ID of a NO_CANDIDATE or REJECTED_ONLY researcher is Resolved with Low") {
    Vector("solo" -> "NO_CANDIDATE", "rex" -> "REJECTED_ONLY").foreach { (person, status) =>
      out(idOf(person)) match
        case r: NameOutcome.Resolved =>
          assert(r.researcherId == idOf(person), person)
          assert(r.confidence == IdentityConfidence.Low(status), person)
        case other => fail(s"$person: expected Resolved (Low), got $other")
    }
  }

  test("a well-formed canonical ID that no researcher of the run has is never Resolved") {
    val real = idOf("alice")
    val forged = real.dropRight(1) + (if real.last == '0' then "1" else "0")
    assert(forged != real)
    out(forged) match
      case _: NameOutcome.NotFound => ()
      case other => fail(s"expected NotFound, got $other")
  }

  // ------------------------------------------------------------------ ambiguity

  test("a common name shared by three researchers is Ambiguous with all three, none chosen") {
    out("Sam Lee") match
      case NameOutcome.Ambiguous(_, key, reason, cands) =>
        assert(key == "sam lee" && reason == AmbiguityReason.MultipleCandidates)
        assert(cands.map(_.researcherId).toSet == Set(idOf("sam1"), idOf("sam2"), idOf("sam3")))
        assert(cands.size == 3)
        // facts for a human choice are carried: display name with the homonym number, source IDs
        val byId = cands.map(c => c.researcherId -> c).toMap
        assert(byId(idOf("sam1")).displayName == "Sam Lee 0001")
        assert(byId(idOf("sam2")).sourceAuthorIds.values == Vector("Sam Lee 0002"))
        assert(cands.forall(_.identityStatus == "NO_CANDIDATE"))
      case other => fail(s"expected Ambiguous, got $other")
  }

  test("a cut candidate list is Ambiguous (LIST_TRUNCATED) at limit 2, never Resolved") {
    val env = Map("SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES" -> "2")
    out("Sam Lee", env) match
      case NameOutcome.Ambiguous(_, _, reason, cands) =>
        assert(reason == AmbiguityReason.ListTruncated && cands.size == 2)
        val firstTwo = Vector("sam1", "sam2", "sam3").map(idOf).sorted.take(2)
        assert(cands.map(_.researcherId) == firstTwo, "ties are ordered by researcher ID")
      case other => fail(s"expected Ambiguous, got $other")
  }

  test("a cut list with ONE candidate shown (limit 1) is still Ambiguous, not Resolved") {
    val env = Map("SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES" -> "1")
    out("Sam Lee", env) match
      case NameOutcome.Ambiguous(_, _, reason, cands) =>
        assert(reason == AmbiguityReason.ListTruncated && cands.size == 1)
      case other => fail(s"expected Ambiguous, got $other")
  }

  test("exactly as many candidates as the limit (3 of 3) is complete, not truncated") {
    val env = Map("SCHOLARCHAIN_RUNTIME_RESOLVER_MAX_CANDIDATES" -> "3")
    out("Sam Lee", env) match
      case NameOutcome.Ambiguous(_, _, reason, cands) =>
        assert(reason == AmbiguityReason.MultipleCandidates && cands.size == 3)
      case other => fail(s"expected Ambiguous, got $other")
  }

  test("a homonym number typed for a common name finds nothing instead of choosing one") {
    out("Sam Lee 0002") match
      case _: NameOutcome.NotFound => ()
      case other => fail(s"expected NotFound, got $other")
  }

  // ------------------------------------------------------------------ unresolved identities

  test("a CONFLICT_CANDIDATE sole candidate is IdentityUncertain with its conflict status") {
    out("Dana Dorn") match
      case NameOutcome.IdentityUncertain(_, _, c, statuses) =>
        assert(c.researcherId == idOf("dana") && c.identityStatus == "CONFLICT_CANDIDATE")
        assert(statuses.contains("CONFLICT_CANDIDATE"), statuses)
      case other => fail(s"expected IdentityUncertain, got $other")
  }

  test("an UNRESOLVED_CANDIDATE sole candidate is IdentityUncertain with its status") {
    out("Una Ulm") match
      case NameOutcome.IdentityUncertain(_, _, c, statuses) =>
        assert(c.researcherId == idOf("una") && c.identityStatus == "UNRESOLVED_CANDIDATE")
        assert(statuses.contains("UNRESOLVED_CANDIDATE"), statuses)
      case other => fail(s"expected IdentityUncertain, got $other")
  }

  /** A lone single-mention candidate resolves, flagged Low (decision D-03 Q-R1). */
  private def soleUnlinkedCandidateOutcome(name: String, person: String, status: String): Unit =
    out(name) match
      case r: NameOutcome.Resolved =>
        assert(r.researcherId == idOf(person) && r.candidate.identityStatus == status, r.candidate)
        assert(r.confidence == IdentityConfidence.Low(status), r.confidence)
        assert(r.candidate.identityConfidence.contains(IdentityConfidence.Low(status)))
      case other => fail(s"expected Resolved with Low confidence, got $other")

  test("Q-R1 decided: a sole NO_CANDIDATE (single-mention) author is Resolved with Low") {
    soleUnlinkedCandidateOutcome("Solo Sable", "solo", "NO_CANDIDATE")
  }

  test("Q-R1 decided: a sole REJECTED_ONLY author is Resolved with Low") {
    soleUnlinkedCandidateOutcome("Rex Rook", "rex", "REJECTED_ONLY")
  }

  test(
    "Q-R1 decided: the other side of the rejected pair, Rex Rooke, is a lone REJECTED_ONLY too"
  ) {
    // Verified against the loaded fixture: Rex Rooke (A11 position 1) is a one-mention researcher
    // whose only decision is the rejected pair with Rex Rook, so it resolves Low like Rex Rook.
    out("Rex Rooke") match
      case r: NameOutcome.Resolved =>
        val c = r.candidate
        assert(c.identityStatus == "REJECTED_ONLY" && c.researcherMentionCount == 1, c)
        val facts = c.resolution.getOrElse(fail("no resolution facts"))
        assert(facts.statuses == Vector("REJECTED_ONLY"), facts)
        assert(facts.outcomes == Vector("UNRESOLVED"), facts)
        assert(r.confidence == IdentityConfidence.Low("REJECTED_ONLY"), r.confidence)
        assert(r.researcherId != idOf("rex"), "a different researcher from Rex Rook")
      case other => fail(s"expected Resolved with Low confidence, got $other")
  }

  test("Q-R1 decided: an accepted-linked author is Resolved with High, not Low") {
    out("Alice Arden") match
      case r: NameOutcome.Resolved => assert(r.confidence == IdentityConfidence.High)
      case other => fail(s"expected Resolved, got $other")
  }

  test("Q-R1 decided: a near-miss spelling of a single-mention author finds nothing") {
    out("Solo Sabl") match
      case _: NameOutcome.NotFound => ()
      case other => fail(s"expected NotFound, got $other")
  }

  // ------------------------------------------------------------------ no match, unusable

  test("a name nobody has is NotFound; punctuation-only and over-long names are Unusable") {
    out("Zed Nobody") match
      case NameOutcome.NotFound(_, key) => assert(key == "zed nobody")
      case other => fail(s"expected NotFound, got $other")
    Vector("?!", "   ", "---").foreach(n =>
      out(n) match
        case _: NameOutcome.Unusable => ()
        case other => fail(s"'$n': expected Unusable, got $other")
    )
    out("a" * 300) match
      case _: NameOutcome.Unusable => ()
      case other => fail(s"expected Unusable, got $other")
  }

  // ------------------------------------------------------------------ never silently resolves

  test(
    "over every name in the graph, Resolved happens only for one LINKED or one single-mention researcher"
  ) {
    val expectedResolved = Set(
      "Alice Arden",
      "Bruno Brandt",
      "Carla Cobb",
      "Gus Gale",
      "Hana Holt",
      "Rex Rook",
      "Rex Rooke",
      "Solo Sable"
    )
    val names = Vector(
      "Alice Arden",
      "Bruno Brandt",
      "Carla Cobb",
      "Gus Gale",
      "Hana Holt",
      "Sam Lee",
      "Dana Dorn",
      "Dana Dorne",
      "Una Ulm",
      "U Ulm",
      "Rex Rook",
      "Rex Rooke",
      "Solo Sable"
    )
    names.foreach { n =>
      val resolved = out(n).isInstanceOf[NameOutcome.Resolved]
      assert(resolved == expectedResolved.contains(n), s"$n: resolved=$resolved")
    }
  }

  // ------------------------------------------------------------------ through the front end

  private val Ctx = () => Phase9Graph.runContext

  private def run(
      question: String,
      planReply: ujson.Value,
      env: Map[String, String] = Map.empty
  ): FrontEndResult =
    val llm = Phase9Support.newLlm()
    val l = Phase9Support.limits(env)
    val planner = Phase9Support.planner(llm, l)
    script(llm, planner, question, ujson.write(planReply))
    new QueryFrontEnd(planner, new ResearcherResolverAgent(graph, l))
      .run("q-p9-resolver", question, Ctx())

  test(
    "front end: an ambiguous name makes its operation need clarification and the query abstain"
  ) {
    val q = "What is the largest team Sam Lee has worked in?"
    val r = run(
      q,
      reply(
        Seq("MAXIMUM_TEAM_SIZE"),
        Seq(target("MAXIMUM_TEAM_SIZE", Seq("Sam Lee"))),
        Seq("Sam Lee")
      )
    )
    r match
      case p: FrontEndResult.Planned =>
        assert(p.resolution.ready.isEmpty)
        p.resolution.readiness match
          case Vector(OperationReadiness.NeedsClarification(op, blocked)) =>
            assert(op == QueryOperation.MaximumTeamSize)
            assert(blocked.size == 1 && blocked.head.isInstanceOf[NameOutcome.Ambiguous])
          case other => fail(s"unexpected readiness $other")
        assert(p.abstentionReason.contains(FrontEndResult.IdentityNotResolvedCode))
        // one IDENTITY_MATCH item per candidate, each naming exactly one researcher
        val ev = p.resolution.evidence
        assert(ev.size == 3 && ev.forall(_.evidenceType == EvidenceType.IdentityMatch))
        assert(ev.flatMap(_.subjectIds).toSet == Set("sam1", "sam2", "sam3").map(idOf))
      case other => fail(s"expected Planned, got $other")
  }

  test("front end: a unique name is Ready with the canonical ID and the query proceeds") {
    val q = "What is the largest team Alice Arden has worked in?"
    run(
      q,
      reply(
        Seq("MAXIMUM_TEAM_SIZE"),
        Seq(target("MAXIMUM_TEAM_SIZE", Seq("Alice Arden"))),
        Seq("Alice Arden")
      )
    ) match
      case p: FrontEndResult.Planned =>
        assert(p.resolution.ready.map(_.researcherIds) == Vector(Vector(idOf("alice"))))
        assert(p.abstentionReason.isEmpty)
        assert(p.resolution.graphCalls == 1)
      case other => fail(s"expected Planned, got $other")
  }

  test("front end: a shortest path between two names that are one researcher is SameResearcher") {
    val q = "What is the shortest path between Alice Arden and alice arden?"
    // the planner refuses two names that are the same key? it must at least never run the path
    val llm = Phase9Support.newLlm()
    val planner = Phase9Support.planner(llm)
    script(
      llm,
      planner,
      q,
      ujson.write(
        reply(
          Seq("SHORTEST_PATH"),
          Seq(target("SHORTEST_PATH", Seq("Alice Arden", "alice arden"))),
          Seq("Alice Arden", "alice arden")
        )
      )
    )
    val r = new QueryFrontEnd(planner, new ResearcherResolverAgent(graph, Phase9Support.limits()))
      .run("q-p9-same", q, Ctx())
    r match
      case p: FrontEndResult.Planned =>
        assert(p.resolution.ready.isEmpty)
        assert(p.resolution.readiness.exists(_.isInstanceOf[OperationReadiness.SameResearcher]))
      case _: FrontEndResult.PlanFailed => () // refused before resolution: also never a path
  }

  test(
    "front end: coauthor context of each ambiguous candidate comes from the real coauthors read"
  ) {
    val q = "Who are the direct coauthors of Sam Lee between 2020 and 2021?"
    val r = run(
      q,
      reply(
        Seq("DIRECT_COAUTHORS"),
        Seq(target("DIRECT_COAUTHORS", Seq("Sam Lee"))),
        Seq("Sam Lee"),
        Seq((2020, 2021))
      )
    )
    r match
      case p: FrontEndResult.Planned =>
        val amb = p.resolution.outcomes.collectFirst { case a: NameOutcome.Ambiguous => a }
          .getOrElse(fail("expected an ambiguous outcome"))
        // one name read plus one coauthor read per candidate
        assert(p.resolution.graphCalls == 1 + amb.candidates.size)
        val byId = amb.candidates.map(c => c.researcherId -> c.coauthors).toMap
        byId(idOf("sam1")) match
          case CoauthorContext.Available(w, sample, _) =>
            assert(w == YearWindow(2020, 2021))
            assert(sample.map(_.coauthorId).toSet == Set(idOf("alice"), idOf("bruno")))
            assert(sample.forall(_.jointPublicationCount == 1))
          case other => fail(s"expected Available, got $other")
        byId(idOf("sam2")) match
          case CoauthorContext.Available(_, sample, _) =>
            assert(sample.map(_.coauthorId) == Vector(idOf("solo")))
          case other => fail(s"expected Available, got $other")
      case other => fail(s"expected Planned, got $other")
  }
end ExecutorBackedResolverSpec
