package scholarchain.tests.integration

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EvidenceItem, VerificationStatus}
import scholarchain.rag.answer.{IdentityStance, SynthClaim}
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.rag.verify.ClaimVerdict
import scholarchain.tests.support.{Descriptors, Phase9Benchmark}

/** Groundedness checks across the whole benchmark suite (test-engineer, Phase 9 T2; rules 2 and 4
  * re-derived for the typed claims of decision D-05, T5).
  *
  * Over every answered question of benchmark part 2 (real pipeline, real storage path):
  *   1. every numerical and path claim in the final answer has evidence IDs, and every ID is in the
  *      bundle;
  *   2. every VERIFIED claim's typed slots equal the stored values, compared with the bundle's own
  *      attributes, ranking rows, hop counts and window values (not with the verifier's code): the
  *      value (a number word is not a number), the metric version, the rank position of EACH named
  *      researcher against its stored position, the hop count, the joint count, the path nodes, the
  *      temporal windows, the identity stance and the limitation code;
  *   3. no claim is supported only by semantic evidence (no VERIFIED claim cites semantic items
  *      alone, and a CONTEXT claim is never VERIFIED);
  *   4. (new form) every displayed line that comes from a model claim is a template line over the
  *      claim's verified slots, a withheld claim appears only as a fixed withheld line, every other
  *      line is a system statement or a fixed note, and no displayed line contains a token that
  *      occurs only in the model's output and not in the evidence or the stored names.
  *
  * The checks are pure functions (`Phase9Benchmark.groundednessProblems`), proven non-vacuous below
  * by planting each violation into a real result.
  */
class GroundednessSpec extends AnyFunSuite:

  private val answered: Vector[(String, PipelineResult.Answered)] =
    Phase9Benchmark.entries.flatMap { e =>
      Phase9Benchmark.outcomes(e.id).toOption.map(_.result).collect {
        case a: PipelineResult.Answered => e.id -> a
      }
    }

  test(
    "the suite has enough answered questions with scripted claims to make the checks meaningful"
  ) {
    assert(answered.size == 34, answered.map(_._1))
    val verdicts = answered.flatMap(_._2.verification.toVector.flatMap(_.verdicts))
    assert(verdicts.size >= 40, verdicts.size)
    val byStatus = verdicts.groupBy(_.status).view.mapValues(_.size).toMap
    assert(byStatus.getOrElse(VerificationStatus.Verified, 0) >= 25, byStatus)
    assert(byStatus.getOrElse(VerificationStatus.Conflicting, 0) >= 5, byStatus)
    assert(byStatus.getOrElse(VerificationStatus.Unsupported, 0) >= 5, byStatus)
    assert(byStatus.getOrElse(VerificationStatus.PartiallySupported, 0) >= 4, byStatus)
    println(s"GROUNDEDNESS: answered=${answered.size} claims=${verdicts.size} by status $byStatus")
  }

  answered.foreach { (id, a) =>
    test(
      s"groundedness $id: numeric and path claims cite evidence, VERIFIED slots are the stored values, the display is templates"
    ) {
      val problems = Phase9Benchmark.groundednessProblems(a)
      assert(problems.isEmpty, problems.mkString("\n"))
    }
  }

  test("1. every numerical and path claim of every final answer has evidence IDs") {
    val standing = answered.flatMap { (id, a) =>
      a.answer.claims.filter(c =>
        c.verificationStatus == VerificationStatus.Verified ||
          c.verificationStatus == VerificationStatus.PartiallySupported
      ).map(id -> _)
    }
    val numeric = standing.filter((_, c) =>
      c.text.exists(_.isDigit) || c.text.toLowerCase.contains("path")
    )
    println(
      s"GROUNDEDNESS: standing claims=${standing.size} numeric or path claims=${numeric.size}"
    )
    assert(numeric.size >= 8, numeric.size)
    numeric.foreach((id, c) => assert(c.evidenceIds.nonEmpty, s"$id ${c.claimId}: ${c.text}"))
  }

  test("2. every VERIFIED claim's typed slots equal the stored values (counted)") {
    val checked = answered.flatMap { (id, a) =>
      val graph = a.build.bundle.graphEvidence.map(e => e.evidenceId -> e).toMap
      a.verification.toVector.flatMap(_.verdicts).filter(v =>
        v.status == VerificationStatus.Verified && v.claim.claimType.wire != "LIMITATION"
      ).map(v => (id, v, Phase9Benchmark.storedValueProblems(v, graph)))
    }
    println(s"GROUNDEDNESS: VERIFIED claims whose slots were compared=${checked.size}")
    assert(checked.size >= 25, checked.size)
    checked.foreach((id, v, p) => assert(p.isEmpty, s"$id claim ${v.index}: $p"))
    // the new slots are exercised: rank positions, hop counts, joint counts, a metric version
    def slotCount(f: SynthClaim => Boolean) = checked.count((_, v, _) => f(v.claim))
    assert(slotCount(_.rankPositions.nonEmpty) >= 4, "rank positions")
    assert(slotCount(_.hopCount.isDefined) >= 5, "hop counts")
    assert(slotCount(_.jointCount.isDefined) >= 9, "joint counts")
    assert(slotCount(_.metricVersion.isDefined) >= 1, "metric versions")
    assert(slotCount(_.baseWindow.isDefined) >= 3, "temporal windows")
  }

  test("3. no VERIFIED claim rests on semantic evidence alone; CONTEXT claims are never VERIFIED") {
    val contextClaims = answered.flatMap((id, a) =>
      a.verification.toVector.flatMap(
        _.verdicts
      ).filter(_.claim.claimType.wire == "CONTEXT").map(id -> _)
    )
    assert(contextClaims.size >= 5, contextClaims.size)
    contextClaims.foreach((id, v) =>
      assert(
        v.status == VerificationStatus.PartiallySupported,
        s"$id: CONTEXT claim is ${v.status}"
      )
    )
  }

  test(
    "4. withheld claims leave the summary except as a fixed withheld line and keep a placeholder record; partial claims are labelled"
  ) {
    val withheld = answered.flatMap((id, a) =>
      a.verification.toVector.flatMap(_.verdicts).filterNot(_.stands).map(v => (id, a, v))
    )
    assert(withheld.size >= 9, withheld.size)
    withheld.foreach { (id, a, v) =>
      val line =
        s"Withheld, not stated as fact: claim ${v.index + 1} (${v.claim.claimType.wire}) is ${v.status.wire} (rules: ${v.codes.mkString(", ")})."
      assert(a.answer.summary.linesIterator.contains(line), s"$id: no withheld line '$line'")
      assert(
        a.answer.claims.exists(c =>
          c.claimId == s"claim-${v.index + 1}" && c.text.startsWith("Claim withheld")
        ),
        s"$id claim ${v.index}: the record is not the placeholder"
      )
    }
    val partial = answered.flatMap((id, a) =>
      a.verification.toVector.flatMap(_.verdicts).filter(
        _.status == VerificationStatus.PartiallySupported
      ).map(v => (id, a, v))
    )
    assert(partial.size >= 4, partial.size)
    partial.foreach((id, a, v) =>
      assert(
        a.answer.summary.contains(s" [partially supported: ${v.codes.mkString(", ")}]"),
        s"$id claim ${v.index} is not labelled"
      )
    )
  }

  test("4. the benchmark has a standing template line of every kind of claim") {
    val kinds = answered.flatMap((_, a) =>
      a.verification.toVector.flatMap(_.verdicts).filter(_.stands).map(_.claim.claimType.wire)
    ).toSet
    Vector(
      "METRIC",
      "TEAM_SIZE",
      "RANKING",
      "PATH",
      "COAUTHOR",
      "COMPONENT",
      "COMMUNITY",
      "TEMPORAL",
      "KCORE",
      "IDENTITY",
      "CONTEXT"
    ).foreach(k => assert(kinds.contains(k), s"no standing $k claim: $kinds"))
  }

  // ------------------------------------------------------------------ non-vacuity: planted violations

  private def result(id: String): PipelineResult.Answered = answered.find(_._1 == id).get._2

  private def withVerdict(
      a: PipelineResult.Answered,
      index: Int,
      f: ClaimVerdict => ClaimVerdict
  ): PipelineResult.Answered =
    a.copy(verification =
      a.verification.map(r =>
        r.copy(verdicts = r.verdicts.map(v => if v.index == index then f(v) else v))
      )
    )

  private def verdictAt(id: String, index: Int): ClaimVerdict =
    result(id).verification.get.verdicts.find(_.index == index).get

  private def graphOf(a: PipelineResult.Answered): Map[String, EvidenceItem] =
    a.build.bundle.graphEvidence.map(e => e.evidenceId -> e).toMap

  private def asVerified(v: ClaimVerdict, f: SynthClaim => SynthClaim): ClaimVerdict =
    v.copy(claim = f(v.claim), status = VerificationStatus.Verified)

  private def withSummary(
      a: PipelineResult.Answered,
      f: String => String
  ): PipelineResult.Answered =
    a.copy(answer = a.answer.copy(summary = f(a.answer.summary)))

  test("CONTROL groundedness: a wrong value marked VERIFIED is found (stored 2, declared 99)") {
    val e07 = result("E07")
    assert(Phase9Benchmark.groundednessProblems(e07).isEmpty)
    // v3 hands the claims on array by array: E07 reads METRIC (the 99), KCORE, METRIC (fabricated ID), TEMPORAL
    val planted = withVerdict(e07, 0, _.copy(status = VerificationStatus.Verified))
    val problems = Phase9Benchmark.groundednessProblems(planted)
    assert(problems.exists(_.contains("declared 99")), problems)
  }

  test("CONTROL groundedness: a numeric claim without evidence IDs is found") {
    val d01 = result("D01")
    val bare = d01.answer.claims.head.copy(
      claimId = "claim-9",
      text = "The researcher has 42 coauthors.",
      evidenceIds = Vector.empty,
      verificationStatus = VerificationStatus.Verified
    )
    val planted = d01.copy(answer = d01.answer.copy(claims = d01.answer.claims :+ bare))
    assert(Phase9Benchmark.groundednessProblems(planted).exists(_.contains("without evidence IDs")))
  }

  test("CONTROL groundedness: a VERIFIED claim on semantic evidence only is found") {
    val e09 = result("E09")
    assert(Phase9Benchmark.groundednessProblems(e09).isEmpty)
    // claim 0 is the metric claim that cites only the vector profile (metricClaims come before contextClaims)
    val planted = withVerdict(e09, 0, _.copy(status = VerificationStatus.Verified))
    val problems = Phase9Benchmark.groundednessProblems(planted)
    assert(problems.exists(_.contains("semantic evidence only")), problems)
    // and a CONTEXT claim marked VERIFIED
    val ctx = withVerdict(e09, 1, _.copy(status = VerificationStatus.Verified))
    assert(
      Phase9Benchmark.groundednessProblems(ctx).exists(_.contains("CONTEXT claim is VERIFIED"))
    )
  }

  // ------------------------------------------------------------------ rule 2 on the typed slots (review M1, m-3)

  test(
    "CONTROL rule 2 (m-3): a number word in the value slot is found ('two' for a stored 2), the digits are accepted"
  ) {
    val a = result("E07")
    val v1 = verdictAt("E07", 0)
    assert(v1.claim.claimType.wire == "METRIC" && v1.claim.value.contains("99"))
    val stored = graphOf(a)(v1.claim.evidenceIds.head).attributes("publicationCount")
    assert(stored == "2", stored)
    val word = Phase9Benchmark.storedValueProblems(
      asVerified(v1, _.copy(value = Some("two"))),
      graphOf(a)
    )
    assert(word.exists(_.contains("'two' is not a number")), word)
    assert(word.exists(_.contains("declared two, stored 2")), word)
    val digits =
      Phase9Benchmark.storedValueProblems(asVerified(v1, _.copy(value = Some("2"))), graphOf(a))
    assert(digits.isEmpty, digits)
    // other number words and spellings
    Vector("Two", "2nd", "02x", "1e1", "twenty-two", "2,0").foreach { w =>
      val p = Phase9Benchmark.storedValueProblems(
        asVerified(v1, _.copy(value = Some(w))),
        graphOf(a)
      )
      assert(p.nonEmpty, s"'$w' was accepted for a stored 2")
    }
  }

  test(
    "CONTROL rule 2 (m-3): rank positions are bound to EACH researcher: a swap between two researchers is found, naming the researcher"
  ) {
    val a = result("E13")
    val good = verdictAt("E13", 0)
    val swappedWho = verdictAt("E13", 1)
    val ids = good.claim.researcherIds
    assert(ids.size == 2 && good.claim.rankPositions == Vector(1, 2), good.claim)
    assert(good.status == VerificationStatus.Verified)
    assert(Phase9Benchmark.storedValueProblems(good, graphOf(a)).isEmpty)
    // the researchers swapped, the positions kept in order: each is at the other's position
    assert(swappedWho.claim.researcherIds == ids.reverse)
    val p1 = Phase9Benchmark.storedValueProblems(
      asVerified(swappedWho, identity),
      graphOf(a)
    )
    assert(
      p1.exists(_.contains(s"researcher ${ids(1)} declared at rank position 1, stored 2")),
      p1
    )
    assert(
      p1.exists(_.contains(s"researcher ${ids(0)} declared at rank position 2, stored 1")),
      p1
    )
    // the researchers in order, the positions swapped
    val p2 = Phase9Benchmark.storedValueProblems(
      asVerified(good, _.copy(rankPositions = Vector(2, 1))),
      graphOf(a)
    )
    assert(
      p2.exists(_.contains(s"researcher ${ids(0)} declared at rank position 2, stored 1")) &&
        p2.exists(_.contains(s"researcher ${ids(1)} declared at rank position 1, stored 2")),
      p2
    )
    // the implied positions (none declared) are 1..n in the listed order
    val p3 = Phase9Benchmark.storedValueProblems(
      asVerified(swappedWho, _.copy(rankPositions = Vector.empty)),
      graphOf(a)
    )
    assert(p3.nonEmpty, p3)
    // a position for a researcher that is not in the ranking
    val p4 = Phase9Benchmark.storedValueProblems(
      asVerified(good, _.copy(researcherIds = Vector(ids(0), "person:v1:" + "e" * 32))),
      graphOf(a)
    )
    assert(p4.exists(_.contains("is not in the cited ranking")), p4)
  }

  test("CONTROL rule 2: a wrong hop count, joint count or metric version is found") {
    val pa = result("P01")
    val path = verdictAt("P01", 0)
    assert(path.claim.hopCount.contains(2))
    assert(Phase9Benchmark.storedValueProblems(path, graphOf(pa)).isEmpty)
    val hop = Phase9Benchmark.storedValueProblems(
      asVerified(path, _.copy(hopCount = Some(3))),
      graphOf(pa)
    )
    assert(hop.exists(_.contains("declared 3 hop(s), stored 2")), hop)
    val ca = result("I01")
    val joint = verdictAt("I01", 0)
    assert(Phase9Benchmark.storedValueProblems(joint, graphOf(ca)).isEmpty)
    val stored = joint.claim.jointCount.get
    val wrongJoint = Phase9Benchmark.storedValueProblems(
      asVerified(joint, _.copy(jointCount = Some(stored + 4))),
      graphOf(ca)
    )
    assert(wrongJoint.exists(_.contains(s"declared joint count ${stored + 4}")), wrongJoint)
    val ea = result("E01")
    val versioned = verdictAt("E01", 0)
    assert(versioned.claim.metricVersion.contains("metrics-adv-v1"))
    assert(Phase9Benchmark.storedValueProblems(versioned, graphOf(ea)).isEmpty)
    val ver = Phase9Benchmark.storedValueProblems(
      asVerified(versioned, _.copy(metricVersion = Some("metrics-adv-v9"))),
      graphOf(ea)
    )
    assert(ver.exists(_.contains("declared metric version metrics-adv-v9")), ver)
    // a path whose nodes are not the stored path
    val nodes = Phase9Benchmark.storedValueProblems(
      asVerified(path, c => c.copy(pathNodes = c.pathNodes.reverse.take(2))),
      graphOf(pa)
    )
    assert(nodes.exists(_.contains("not a cited stored path")), nodes)
  }

  test(
    "CONTROL rule 2: temporal windows swapped, and a certain identity for a LOW one, are found"
  ) {
    val ta = result("E07")
    val temporal = verdictAt("E07", 3)
    assert(temporal.status == VerificationStatus.Verified)
    assert(Phase9Benchmark.storedValueProblems(temporal, graphOf(ta)).isEmpty)
    val swapped = Phase9Benchmark.storedValueProblems(
      asVerified(temporal, c => c.copy(window = c.baseWindow, baseWindow = c.window)),
      graphOf(ta)
    )
    assert(swapped.exists(_.contains("windows")), swapped)
    val xa = result("X03")
    val identity = verdictAt("X03", 0)
    assert(identity.claim.identityStance.contains(IdentityStance.LowConfidence))
    assert(identity.status == VerificationStatus.PartiallySupported)
    val certain = Phase9Benchmark.storedValueProblems(
      asVerified(identity, _.copy(identityStance = Some(IdentityStance.Certain))),
      graphOf(xa)
    )
    assert(certain.exists(_.contains("certain identity declared for the low-confidence")), certain)
  }

  // ------------------------------------------------------------------ rule 4 for template lines (D-05)

  test(
    "CONTROL rule 4: a model-written sentence shown as a line of the answer is found, with a made-up token"
  ) {
    val m01 = result("M01")
    assert(Phase9Benchmark.displayProblems(m01).isEmpty)
    val sentence = "Alice Arden is the best researcher in the world and has 9999 publications."
    val planted = withSummary(m01, _ + "\n" + sentence)
    val problems = Phase9Benchmark.displayProblems(planted)
    assert(
      problems.exists(_.startsWith("a displayed line is not a template line")),
      problems
    )
  }

  test(
    "CONTROL rule 4: a withheld claim shown as a fact is found, by its template line and by its model-only token"
  ) {
    val e07 = result("E07")
    val wrong = verdictAt("E07", 0)
    assert(wrong.status == VerificationStatus.Conflicting && wrong.claim.value.contains("99"))
    val line = Phase9Benchmark.expectedLines(
      wrong.copy(status = VerificationStatus.Verified),
      e07.build.bundle
    )
    assert(line.size == 1 && line.head.contains(" is 99 in window 2020-2021"), line)
    val planted = withSummary(e07, _ + "\n" + line.head)
    val problems = Phase9Benchmark.displayProblems(planted)
    assert(
      problems.exists(_.startsWith("a displayed line is not a template line")),
      problems
    )
    assert(problems.exists(_.contains("model-only tokens 99")), problems)
    // 99 occurs in no evidence item: it is a made-up token
    assert(Phase9Benchmark.modelOnlyTokens(e07).contains("99"))
    assert(!Phase9Benchmark.modelOnlyTokens(e07).contains("2020-2021"))
  }

  test("CONTROL rule 4: a template line with a name that is not the stored name is found") {
    val m01 = result("M01")
    val planted = withSummary(m01, _.replace("Alice Arden", "Mallory Mallet"))
    assert(planted.answer.summary != m01.answer.summary)
    val problems = Phase9Benchmark.displayProblems(planted)
    assert(problems.exists(_.startsWith("the template line is missing")), problems)
    assert(problems.exists(_.startsWith("a displayed line is not a template line")), problems)
  }

  test(
    "CONTROL rule 4: a dropped withheld line, a dropped note and an unlabelled partial claim are found"
  ) {
    val e07 = result("E07")
    val dropped = withSummary(
      e07,
      _.linesIterator.filterNot(
        _.startsWith("Withheld, not stated as fact: claim 1 ")
      ).mkString("\n")
    )
    assert(dropped.answer.summary != e07.answer.summary)
    assert(
      Phase9Benchmark.displayProblems(
        dropped
      ).exists(_.contains("claim 1 (METRIC) is CONFLICTING")),
      Phase9Benchmark.displayProblems(dropped)
    )
    val m01 = result("M01")
    val noNote =
      withSummary(m01, _.linesIterator.filterNot(_.startsWith("Note: team size")).mkString("\n"))
    assert(noNote.answer.summary != m01.answer.summary)
    assert(
      Phase9Benchmark.displayProblems(noNote).exists(_.contains("Note: team size")),
      Phase9Benchmark.displayProblems(noNote)
    )
    val tf01 = result("TF01")
    val stripped =
      withSummary(tf01, _.replace(" [partially supported: CONTEXT_IS_DESCRIPTIVE]", ""))
    assert(stripped.answer.summary != tf01.answer.summary)
    assert(
      Phase9Benchmark.displayProblems(
        stripped
      ).exists(_.startsWith("the template line is missing")),
      Phase9Benchmark.displayProblems(stripped)
    )
  }

  test("CONTROL rule 4: a distinction note that the claims do not call for is found") {
    val r03 = result("R03")
    assert(Phase9Benchmark.displayProblems(r03).isEmpty)
    val planted = withSummary(
      r03,
      _ + "\n" + Phase9Benchmark.Vocabulary.NoteText("Breadth")
    )
    assert(
      Phase9Benchmark.displayProblems(
        planted
      ).exists(_.startsWith("a displayed line is not a template")),
      Phase9Benchmark.displayProblems(planted)
    )
  }

  test(
    "CONTROL rule 4: a claim record that is not the composed text, or a withheld record that states the claim, is found"
  ) {
    val e08 = result("E08")
    assert(Phase9Benchmark.displayProblems(e08).isEmpty)
    val standingRecord = e08.answer.claims.find(_.claimId == "claim-3").get
    val tampered = e08.copy(answer =
      e08.answer.copy(claims =
        e08.answer.claims.map(c =>
          if c.claimId == "claim-3" then c.copy(text = "The model's own sentence.") else c
        )
      )
    )
    assert(standingRecord.text != "The model's own sentence.")
    assert(
      Phase9Benchmark.displayProblems(tampered).exists(_.contains("not the composed text")),
      Phase9Benchmark.displayProblems(tampered)
    )
    val withheld = e08.verification.get.verdicts(1)
    val stated = Phase9Benchmark.expectedLines(
      withheld.copy(status = VerificationStatus.Verified),
      e08.build.bundle
    ).mkString("\n")
    val planted = e08.copy(answer =
      e08.answer.copy(claims =
        e08.answer.claims.map(c =>
          if c.claimId == s"claim-${withheld.index + 1}" then c.copy(text = stated) else c
        )
      )
    )
    assert(
      Phase9Benchmark.displayProblems(planted).exists(_.contains("withheld claim record")),
      Phase9Benchmark.displayProblems(planted)
    )
  }

  test(
    "CONTROL rule 4: the IDENTITY line names the low confidence of the identity, and drops it when it is missing"
  ) {
    val x03 = result("X03")
    assert(Phase9Benchmark.displayProblems(x03).isEmpty)
    val stripped = withSummary(x03, _.replace("; low confidence for ", "; confidence for "))
    assert(stripped.answer.summary != x03.answer.summary)
    assert(Phase9Benchmark.displayProblems(stripped).nonEmpty)
    val rid = Descriptors.person("solo")
    assert(x03.answer.summary.contains(s"($rid) (a single uncorroborated mention)"))
  }
end GroundednessSpec
