package scholarchain.er

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.*
import scholarchain.core.validation.Validators.given
import scholarchain.er.ErFixtures.*
import scholarchain.er.cli.ResolveCli
import scholarchain.er.io.ErIo
import scholarchain.er.model.{ErDecision, PairKey}
import scholarchain.er.policy.{MatchPolicy, ResolutionResult}

/** er-policy-v3 (Phase 16 M1 fix): record keys of two source records of one work do not conflict
  * when the DOI agrees and title, year, and authors corroborate. Synthetic fixtures plus a replay
  * of the five real M1 DOI groups (src/test/resources/m1-dup-source, see its extract.py for the
  * provenance). Each test also shows the er-policy-v2 outcome, so each fails without the change.
  */
class PolicyV3Spec extends AnyFunSuite:
  private val W = MatchCandidateType.WorkWork

  private lazy val v3: MatchPolicy =
    MatchPolicy.fromResource(ErVersions.PolicyV3).fold(es => fail(es.mkString("; ")), identity)

  private def pairOf(a: String, b: String): PairKey =
    val (x, y) = CanonicalOrder.pair(a, b).fold(sys.error, identity)
    PairKey(W, x, y)

  private def allPairs(ids: Vector[String]): Vector[PairKey] =
    for
      (a, i) <- ids.zipWithIndex
      b <- ids.drop(i + 1)
    yield pairOf(a, b)

  private def run(ws: Vector[WorkRecord], p: MatchPolicy, ids: Vector[String]): ResolutionResult =
    resolver(ctx(ws), p = p).resolveAll(allPairs(ids).map(_ -> Vector.empty))

  /** Connected clusters of the ACCEPTED edges over `ids`. */
  private def clusters(ids: Vector[String], ds: Vector[ErDecision]): Set[Set[String]] =
    var parent = ids.map(i => i -> i).toMap
    def find(x: String): String = if parent(x) == x then x else find(parent(x))
    ds.filter(_.decision.decision == MatchOutcome.Accepted).foreach { d =>
      parent = parent.updated(find(d.pair.leftId), find(d.pair.rightId))
    }
    ids.groupBy(find).values.map(_.toSet).toSet

  private val Doi = "10.99999/m1"
  private val Authors = Vector(A("Ann Lee"), A("Bo Chen"), A("Cy Diaz"))

  /** Crossref, DBLP, and two OpenAlex records of one work (the M1 shape). */
  private def group(
      oa2Title: String = "A Study of Mont Blanc",
      oa2Year: Int = 2016,
      doi: String = Doi
  ): (Vector[WorkRecord], Vector[String]) =
    def w(id: String, src: SourceType, title: String, year: Int, d: String = doi) =
      work(id, src, title, Some(year), Authors, doi = Some(d))
    val ws = Vector(
      w(s"doi:$doi", SourceType.Crossref, "A Study of Mont Blanc", 2016),
      w("dblp:conf/sc/Lee16", SourceType.Dblp, "A Study of Mont Blanc", 2016),
      w("openalex:W1", SourceType.OpenAlex, "A Study of Mont Blanc", 2016),
      w("openalex:W2", SourceType.OpenAlex, oa2Title, oa2Year)
    )
    (ws, ws.map(_.workId))

  private def outcomes(r: ResolutionResult) = r.decisions.map(_.decision.decision)

  // (1) same DOI, matching title/year/authors: 6 ACCEPTED and one cluster under v3
  test("v3: four source records of one work (same DOI, matching title, year, authors) merge") {
    val (ws, ids) = group()
    val r3 = run(ws, v3, ids)
    assert(r3.errors.isEmpty)
    assert(outcomes(r3).size == 6 && outcomes(r3).forall(_ == MatchOutcome.Accepted))
    assert(clusters(ids, r3.decisions).size == 1)
    assert(r3.componentDowngradedEdges == 0 && r3.componentViolations == 0)
    val dup = r3.decisions.filter(_.decision.reasonCodes.contains("duplicate-source-record"))
    assert(dup.size == 1, "only the OpenAlex pair is a duplicate-source-record")
    assert(dup.head.pair.leftId == "openalex:W1" && dup.head.pair.rightId == "openalex:W2")
    assert(dup.head.matchPath.wire == "EXACT_ID")
    assert(dup.head.decision.rulesFired.contains("rule:duplicate-source-record"))
    assert(dup.head.decision.reasonCodes.contains("id-disagree:openalex"))
    assert(dup.head.decision.confidence == v3.exactIdConfidence)
    assert(dup.head.decision.targetId.isDefined)
    // The same inputs under er-policy-v2: the OpenAlex pair is a CONFLICT and the post-pass
    // downgrades the other five (the observed M1 defect).
    val r2 = run(ws, policy, ids)
    assert(outcomes(r2).forall(_ == MatchOutcome.Conflict))
    assert(r2.decisions.count(_.decision.reasonCodes.contains("component-conflict")) == 5)
    assert(clusters(ids, r2.decisions).size == 4)
  }

  // (2) a differing title or year on one OpenAlex record: CONFLICT for it
  test("v3: without corroboration (different title or year) the OpenAlex pair stays CONFLICT") {
    Vector(
      group(oa2Title = "A Completely Different Paper Title"),
      group(oa2Year = 2017)
    ).foreach { (ws, ids) =>
      val r = run(ws, v3, ids)
      val oa = r.decisions.find(d =>
        d.pair.leftId == "openalex:W1" && d.pair.rightId == "openalex:W2"
      ).get
      assert(oa.decision.decision == MatchOutcome.Conflict)
      assert(oa.decision.reasonCodes.contains("id-conflict"))
      assert(!oa.decision.reasonCodes.contains("duplicate-source-record"))
      assert(!outcomes(r).forall(_ == MatchOutcome.Accepted))
      assert(clusters(ids, r.decisions).size > 1)
    }
  }

  // (3) different DOIs never merge, and a record-key disagreement is not exempt from a DOI one
  test("v3: records with different DOIs are not merged (DOI disagreement stays a conflict)") {
    val a = work(
      "openalex:W1",
      SourceType.OpenAlex,
      "A Study of Mont Blanc",
      Some(2016),
      Authors,
      doi = Some("10.99999/one")
    )
    val b = work(
      "openalex:W2",
      SourceType.OpenAlex,
      "A Study of Mont Blanc",
      Some(2016),
      Authors,
      doi = Some("10.99999/two")
    )
    val r = run(Vector(a, b), v3, Vector(a.workId, b.workId))
    assert(outcomes(r) == Vector(MatchOutcome.Conflict))
    assert(!r.decisions.head.decision.reasonCodes.contains("duplicate-source-record"))
    // agree on arXiv, disagree on DOI and record key: the DOI disagreement is not exempt
    val c = a.copy(arxivId = Some("1601.00001"))
    val d = b.copy(arxivId = Some("1601.00001"))
    val r2 = run(Vector(c, d), v3, Vector(c.workId, d.workId))
    assert(outcomes(r2) == Vector(MatchOutcome.Conflict))
    assert(r2.decisions.head.decision.reasonCodes.contains("id-disagree:doi"))
  }

  test("v3: the corroboration thresholds come from the policy, not from code") {
    val (ws, ids) = group(oa2Title = "A Study of Mont Blanc Revisited")
    // Under the shipped thresholds the lower title similarity is not corroboration.
    assert(run(ws, v3, ids).decisions.exists(_.decision.decision == MatchOutcome.Conflict))
    // With the title bound lowered in a policy copy, the same inputs corroborate.
    val loose = v3.copy(deterministic = v3.deterministic.copy(workTitleMin = 0.5))
    val r = run(ws, loose, ids)
    assert(outcomes(r).forall(_ == MatchOutcome.Accepted), outcomes(r).toString)
  }

  // (4) replay of the five real M1 DOI groups
  //
  // PINNED RESULT, human decision (Phase 16, change set 2): 18 ACCEPTED / 12 CONFLICT is
  // er-policy-v3's result and is accepted as is. With the approved corroboration rule and the
  // shipped thresholds (workTitleMin 1.0, workAuthorsOverlapMin 1.0, equal year) only 3 of the 5
  // groups merge. In the other two the OpenAlex repository copy differs from its twin (one by
  // author overlap 0.943 < 1.0, one by year, 1 apart), so that pair stays CONFLICT and so do its
  // component neighbours. There is no v4, and thresholds must NOT be tuned on these groups:
  // adjusting a threshold after seeing which evaluation cases it would flip is label/evaluation
  // leakage into matching logic (law 5). The threshold-sensitivity assertion below is
  // documentation only, not a shipped setting.
  private def replay(p: MatchPolicy): (Map[String, Int], Map[String, Int], ResolutionResult) =
    val f = Paths.get(getClass.getClassLoader.getResource("m1-dup-source/works.jsonl").toURI)
    val (ws, errs) = ErIo.readRecords[WorkRecord](f)
    assert(errs.isEmpty, errs.mkString("; "))
    assert(ws.size == 20)
    val byDoi = ws.groupBy(_.doi.get.toLowerCase)
    assert(byDoi.size == 5 && byDoi.values.forall(_.size == 4))
    val pairs = byDoi.values.toVector.flatMap(g => allPairs(g.map(_.workId).sorted))
    assert(pairs.size == 30)
    val r = resolver(ctx(ws), p = p).resolveAll(pairs.map(_ -> Vector.empty))
    assert(r.errors.isEmpty && r.decisions.size == 30)
    val doiOf = ws.map(w => w.workId -> w.doi.get.toLowerCase).toMap
    def per(o: MatchOutcome) = r.decisions.filter(_.decision.decision == o)
      .groupBy(d => doiOf(d.pair.leftId)).view.mapValues(_.size).toMap
    (per(MatchOutcome.Accepted), per(MatchOutcome.Conflict), r)

  test("v3 replay of the five real M1 DOI groups (v2 gives 30 CONFLICT)") {
    val (acc2, con2, r2) = replay(policy)
    assert(acc2.isEmpty && con2.values.sum == 30 && con2.size == 5, s"$acc2 $con2")
    assert(r2.componentDowngradedEdges == 25)
    val (acc3, con3, r3) = replay(v3)
    assert(acc3.values.sum == 18, s"$acc3 $con3")
    assert(
      acc3.keySet == Set(
        "10.1145/3459637.3482352",
        "10.1109/bigdata47090.2019.9005668",
        "10.1007/978-3-030-85665-6_10"
      )
    )
    assert(con3.keySet == Set("10.1109/sc.2016.37", "10.1145/3436487"))
    assert(acc3.values.forall(_ == 6) && acc3.size == 3)
    assert(con3.values.sum == 12 && con3.size == 2 && con3.values.forall(_ == 6), s"$con3")
    // every still-conflicting group holds exactly one native id-conflict pair that was not
    // corroborated; no pair of those groups claims duplicate-source-record
    val natives = r3.decisions.filter(_.decision.reasonCodes.contains("id-conflict"))
    assert(natives.size == 2)
    assert(!r3.decisions.exists(d =>
      d.decision.decision != MatchOutcome.Accepted &&
        d.decision.reasonCodes.contains("duplicate-source-record")
    ))
    assert(r3.decisions.count(_.decision.reasonCodes.contains("duplicate-source-record")) == 3)
    // Threshold sensitivity (documentation, not a shipped setting): an author-overlap bound of
    // 0.9 admits one more group; the year difference cannot be admitted by any threshold.
    val (acc4, _, _) =
      replay(v3.copy(deterministic = v3.deterministic.copy(workAuthorsOverlapMin = 0.9)))
    assert(acc4.values.sum == 24 && acc4.size == 4, s"$acc4")
  }

  // (4b) review-03 finding 1: an arXiv-only agreement is not a duplicate source record
  private def corrAndConf(corrDoi: Option[String]): Vector[WorkRecord] =
    def w(id: String, src: SourceType, doi: Option[String]) =
      work(
        id,
        src,
        "Deep Nets for Mont Blanc",
        Some(2021),
        Authors,
        doi = doi,
        arxiv = Some("2101.00001")
      )
    Vector(
      w("dblp:journals/corr/abs-2101-00001", SourceType.Dblp, corrDoi),
      w("dblp:conf/iclr/Lee21", SourceType.Dblp, None),
      w("openalex:W9", SourceType.OpenAlex, None)
    )

  test("v3: DBLP CoRR and conference record agreeing only on arXiv are not duplicate sources") {
    Vector(None, Some("10.48550/arxiv.2101.00001")).foreach { corrDoi =>
      val ws = corrAndConf(corrDoi)
      val ids = Vector(ws(0).workId, ws(1).workId)
      val r3 = run(ws, v3, ids)
      val r2 = run(ws, policy, ids)
      assert(r3.errors.isEmpty && r3.decisions.size == 1)
      assert(!r3.decisions.head.decision.reasonCodes.contains("duplicate-source-record"))
      assert(r3.decisions.head.decision.decision != MatchOutcome.Accepted, r3.decisions.toString)
      assert(outcomes(r3) == outcomes(r2), s"$corrDoi: v3 must equal the v2 outcome")
      assert(r3.decisions.head.decision.reasonCodes == r2.decisions.head.decision.reasonCodes)
    }
  }

  test("v3: the arXiv-only exemption is also refused in the component pass") {
    val ws = corrAndConf(None)
    // no CoRR/conference candidate: each joins the OpenAlex record, which carries the same arXiv ID
    val pairs = Vector(pairOf(ws(0).workId, ws(2).workId), pairOf(ws(1).workId, ws(2).workId))
    val r = resolver(ctx(ws), p = v3).resolveAll(pairs.map(_ -> Vector.empty))
    assert(r.errors.isEmpty && r.decisions.size == 2)
    // the precondition: both pairwise decisions accept (nothing else would link them)
    val pre = r.decisions.map(_.decision.reasonCodes.contains("component-conflict"))
    assert(
      pre.forall(identity),
      s"the two DBLP records must not merge transitively: ${r.decisions}"
    )
    assert(outcomes(r).forall(_ == MatchOutcome.Conflict))
    assert(r.componentViolations >= 1)
  }

  // (4c) review-03 finding 3: a shared DOI without a decided corroborated pair is not enough
  test("v3: two OpenAlex records sharing a DOI with no decided pair do not merge via a third") {
    def w(id: String, src: SourceType) =
      work(id, src, "A Study of Mont Blanc", Some(2016), Authors, doi = Some(Doi))
    val ws = Vector(
      w("openalex:W1", SourceType.OpenAlex),
      w("openalex:W2", SourceType.OpenAlex),
      w("dblp:conf/sc/Lee16", SourceType.Dblp)
    )
    // no OpenAlex-OpenAlex candidate is emitted
    val pairs = Vector(pairOf(ws(0).workId, ws(2).workId), pairOf(ws(1).workId, ws(2).workId))
    val r = resolver(ctx(ws), p = v3).resolveAll(pairs.map(_ -> Vector.empty))
    assert(r.errors.isEmpty && r.decisions.size == 2)
    assert(outcomes(r).forall(_ == MatchOutcome.Conflict), outcomes(r).toString)
    assert(r.componentViolations >= 1 && r.componentDowngradedEdges == 2)
    // with the OpenAlex pair decided and corroborated, the same records do merge
    val full = run(ws, v3, ws.map(_.workId))
    assert(outcomes(full).forall(_ == MatchOutcome.Accepted) && full.componentViolations == 0)
  }

  // (5) policy versions and selection
  test("v3 differs from v2 only in policyVersion and the duplicateSourceRecord switch") {
    assert(v3.policyVersion == "er-policy-v3" && policy.policyVersion == "er-policy-v2")
    assert(v3.policyVersion != policy.policyVersion)
    assert(ErVersions.PolicyV3 == "er-policy-v3" && ErVersions.CurrentPolicy == "er-policy-v2")
    assert(v3.rules.duplicateSourceRecord && !policy.rules.duplicateSourceRecord)
    assert(
      v3.copy(
        policyVersion = policy.policyVersion,
        rules = v3.rules.copy(duplicateSourceRecord = false)
      ) == policy
    )
    // decisions carry the policy version, so run inputs digests and ids differ
    val (ws, ids) = group()
    assert(run(ws, v3, ids).decisions.forall(_.decision.policyVersion == "er-policy-v3"))
    assert(run(ws, policy, ids).decisions.forall(_.decision.policyVersion == "er-policy-v2"))
  }

  test("v2 stays selectable and its policy file digest is unchanged (v3 is a separate file)") {
    val in =
      getClass.getClassLoader.getResourceAsStream(s"${MatchPolicy.ResourceDir}/er-policy-v2.json")
    val t2 =
      try new String(in.readAllBytes(), UTF_8)
      finally in.close()
    assert(!t2.contains("duplicateSourceRecord"))
    // the serialized v2 policy has no new key (default omitted), so its config digest is stable
    assert(!upickle.default.write(policy).contains("duplicateSourceRecord"))
    assert(upickle.default.write(v3).contains("\"duplicateSourceRecord\":true"))
  }

  test("CLI: --policy er-policy-v3 selects v3; the run ID and policy version differ from v2") {
    val inputs = Array(
      "--works",
      sampleDir.resolve("works.jsonl").toString,
      "--profiles",
      sampleDir.resolve("profiles.jsonl").toString,
      "--candidates",
      sampleDir.resolve("match-candidates.jsonl").toString,
      "--snapshot",
      "synthetic-sample",
      "--code-version",
      "test",
      "--decided-at",
      "2026-10-03T00:00:00Z"
    )
    def summary(pv: String) =
      val out = Files.createTempDirectory("er-v3")
      val (code, msg) = ResolveCli.run(inputs ++ Array("--policy", pv, "--output", out.toString))
      assert(code == 0, msg)
      ujson.read(new String(Files.readAllBytes(out.resolve("summary.json")), UTF_8))
    val (s2, s3) = (summary("er-policy-v2"), summary("er-policy-v3"))
    assert(s2("policyVersion").str == "er-policy-v2" && s3("policyVersion").str == "er-policy-v3")
    assert(s2("runId").str != s3("runId").str)
    assert(s2("counts") == s3("counts"), "no duplicate source records in the synthetic sample")
  }

end PolicyV3Spec
