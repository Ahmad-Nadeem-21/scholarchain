package scholarchain.er

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.MatchOutcome
import scholarchain.er.ErFixtures.*
import scholarchain.er.eval.*
import scholarchain.er.model.{EntityKind, ErDecision, MatchPath}
import scholarchain.er.policy.Resolver
import scholarchain.er.queue.{QueueStratum, ReviewQueue}

/** Proves the evaluator on SYNTHETIC test labels and strata written in this file. These labels are
  * test fixtures, not gold labels, and no number here is a gold-set result.
  */
class EvaluatorSpec extends AnyFunSuite:
  private lazy val template: ErDecision =
    val (c, cs) = sample
    resolver(c).resolveAll(Resolver.consolidate(cs)._1).decisions.head

  private def dec(id: String, kind: EntityKind, path: MatchPath, o: MatchOutcome, s: Double) =
    template.copy(
      pairId = id,
      entityKind = kind,
      matchPath = path,
      score = Some(s),
      decision = template.decision.copy(decision = o)
    )

  private def label(id: String, kind: EntityKind, v: GoldLabelValue) =
    GoldLabel(
      ErVersions.GoldLabel,
      id,
      kind,
      "l",
      "r",
      v,
      "synthetic-test-fixture",
      "2026-10-03",
      None
    )

  import EntityKind.{Researcher as R, Work as W}
  import GoldLabelValue.{Ambiguous as Amb, Match as Mt, NonMatch as Nm}
  import MatchOutcome.*
  import MatchPath.*

  private val CandR = "hadoop-candidate|RESEARCHER"
  private val CandRMissing = "hadoop-candidate|RESEARCHER/missing"
  private val CandW = "hadoop-candidate|WORK"
  private val Aff = "recall-probe-name-affinity|RESEARCHER/x"
  private val Rnd = "recall-probe-random|RESEARCHER"
  private val Shared = "recall-probe-shared-key|RESEARCHER/y"
  private val available =
    Map(CandR -> 8, CandRMissing -> 1, CandW -> 2, Aff -> 10, Rnd -> 100, Shared -> 7)

  private def stratum(id: String, k: EntityKind, origin: String, cell: String, part: String) =
    QueueStratum(
      "er-review-queue-v2",
      id,
      k,
      origin,
      Vector.empty,
      Probabilistic,
      "x",
      "x",
      "x",
      cell,
      available(cell),
      1,
      1.0 / available(cell),
      part
    )

  private val H = ReviewQueue.Holdout
  private val Cal = ReviewQueue.Calibration
  private val C = ReviewQueue.Candidate

  // Decided candidate pairs (hold-out unless noted).
  private val rows = Vector(
    ("p1", R, Probabilistic, Accepted, 0.95, Mt),
    ("p2", R, ExactId, Accepted, 0.90, Mt),
    ("p3", R, Probabilistic, Accepted, 0.92, Nm),
    ("p4", R, Probabilistic, Rejected, 0.10, Nm),
    ("p5", R, Probabilistic, Rejected, 0.25, Mt),
    ("p6", R, Probabilistic, Unresolved, 0.60, Mt),
    ("p7", R, ExactId, Conflict, 0.80, Nm),
    ("p8", R, Probabilistic, Accepted, 0.91, Amb),
    ("w1", W, ExactId, Accepted, 0.99, Mt),
    ("w2", W, DeterministicBibliographic, Rejected, 0.05, Nm),
    ("c1", R, Probabilistic, Accepted, 0.97, Mt)
  )
  // q1 has a (stale) decision on purpose: probes must never be scored even when one exists.
  private lazy val decisions =
    rows.map(r => dec(r._1, r._2, r._3, r._4, r._5)) :+
      dec("q1", R, Probabilistic, Accepted, 0.99)
  private lazy val labels = rows.map(r => label(r._1, r._2, r._6)) ++ Vector(
    label("p9", R, Mt), // candidate whose pair has no decision
    label("q1", R, Mt), // name-affinity probe MATCH: a blocking miss
    label("q2", R, Nm),
    label("q3", R, Nm), // random probe
    label("z1", R, Mt) // no stratum
  )
  private lazy val strata =
    rows.filter(_._1 != "c1").map(r =>
      stratum(r._1, r._2, C, if r._2 == R then CandR else CandW, H)
    ) ++ Vector(
      stratum("c1", R, C, CandR, Cal),
      stratum("p9", R, C, CandRMissing, H),
      stratum("q1", R, ReviewQueue.NameAffinity, Aff, H),
      stratum("q2", R, ReviewQueue.NameAffinity, Aff, H),
      stratum("q3", R, ReviewQueue.Random, Rnd, H)
    )
  private lazy val report = Evaluator.evaluate(
    decisions,
    labels,
    strata,
    available,
    Vector.empty,
    "synthetic",
    "er-policy-v2",
    "er-policy-v2",
    k => if k == R then (0.9, 0.3) else (0.95, 0.2)
  )

  private def part(p: String) = report.partitions.find(_.partition == p).get
  private def kind(k: EntityKind, p: String = H) = part(p).kinds.find(_.entityKind == k).get

  test("F6: hold-out is reported first and separately from calibration") {
    assert(report.partitions.map(_.partition) == Vector(H, Cal))
    assert(part(Cal).labelCount == 1 && kind(R, Cal).overall.tp == 1)
    assert(kind(R).overall.labeled == 8, "the calibration label c1 is not in the hold-out")
    assert(report.labelErrors.exists(_.startsWith("z1: no stratum")))
    assert(report.reportFormat == "er-eval-report-v2")
  }

  test("researcher metrics: hand-computed precision, recall, F1, coverage; abstentions separate") {
    val m = kind(R).overall
    assert((m.labeled, m.ambiguous, m.tp, m.fp, m.tn, m.fn) == (8, 1, 2, 1, 1, 1))
    assert((m.unresolvedMatch, m.conflictNonMatch) == (1, 1))
    assert(m.precision.contains(2.0 / 3) && m.recall.contains(0.5))
    assert(m.f1.exists(f => math.abs(f - 4.0 / 7) < 1e-12))
    assert(m.coverage.contains(5.0 / 7))
  }

  test("F5: probe pairs are never decided; a MATCH on a probe is a blocking miss") {
    // q1 is ACCEPTED in `decisions` but must not count as a resolver TP.
    assert(kind(R).overall.tp == 2)
    assert(kind(R).blockingMisses == Vector("q1"))
    val e = kind(R).endToEnd
    // MATCH labels: candidates p1 p2 p5 p6 p9 (p9 has no decision, so it is missed) + probe q1.
    assert((e.matchLabels, e.matchLabelsOnCandidates, e.blockingMisses, e.resolverTp) == (
      6,
      5,
      1,
      2
    ))
    assert(e.inSampleRecall.contains(2.0 / 6))
  }

  test("F5: inverse-probability-weighted recall and unobserved cells, by hand") {
    // Weights: candidate cell 8 available / 8 labeled = 1; p9's cell 1 / 1 = 1; name-affinity
    // 10 / 2 = 5. MATCH weight: p1 p2 p5 p6 (4) + p9 (1) + q1 (5) = 10. TP weight: p1 p2 = 2.
    val e = kind(R).endToEnd
    assert(math.abs(e.weightedMatches - 10.0) < 1e-12 && math.abs(e.weightedTp - 2.0) < 1e-12)
    assert(e.weightedRecall.exists(r => math.abs(r - 0.2) < 1e-12))
    assert(e.unobservedPairs == 7) // the shared-key cell has no hold-out label
    assert(kind(R, Cal).endToEnd.unobservedPairs == 1 + 10 + 100 + 7)
    // Calibration: c1 is the only label of the 8-pair candidate cell, so its weight is 8.
    assert(kind(R, Cal).endToEnd.weightedTp == 8.0)
  }

  test("F5: label counts per origin") {
    val o = kind(R).byOrigin
    assert(o(C) == OriginCounts(9, 4 + 1, 3, 1)) // p1..p9; p9 is MATCH
    assert(o(ReviewQueue.NameAffinity) == OriginCounts(2, 1, 1, 0))
    assert(o(ReviewQueue.Random) == OriginCounts(1, 0, 1, 0))
  }

  test("work resolution is reported separately from researcher resolution") {
    val m = kind(W).overall
    assert((m.labeled, m.tp, m.tn, m.fp, m.fn) == (2, 1, 1, 0, 0))
    assert(m.precision.contains(1.0) && m.recall.contains(1.0) && m.coverage.contains(1.0))
  }

  test("metrics per match path") {
    val p = kind(R).byPath("PROBABILISTIC")
    assert((p.labeled, p.tp, p.fp, p.tn, p.fn) == (6, 1, 1, 1, 1))
    assert(p.precision.contains(0.5) && p.recall.contains(1.0 / 3) && p.coverage.contains(0.8))
    val e = kind(R).byPath("EXACT_ID")
    assert((e.tp, e.conflictNonMatch) == (1, 1) && e.precision.contains(1.0))
    assert(kind(R).byPath("LLM_ADJUDICATED").labeled == 0)
    assert(kind(R).byPath("LLM_ADJUDICATED").precision.isEmpty)
  }

  test("confusion matrix rows are gold labels and columns are all four outcomes") {
    val cm = kind(R).confusion.rows
    assert(cm("MATCH") == Map("ACCEPTED" -> 2, "REJECTED" -> 1, "UNRESOLVED" -> 1, "CONFLICT" -> 0))
    assert(cm("NON_MATCH") == Map(
      "ACCEPTED" -> 1,
      "REJECTED" -> 1,
      "UNRESOLVED" -> 0,
      "CONFLICT" -> 1
    ))
    assert(cm("AMBIGUOUS")("ACCEPTED") == 1)
  }

  test(
    "error analysis lists false positives, false negatives, unresolved matches, missing decisions"
  ) {
    assert(kind(R).falsePositives.map(_.pairId) == Vector("p3"))
    assert(kind(R).falseNegatives.map(_.pairId) == Vector("p5"))
    assert(kind(R).unresolvedMatches.map(_.pairId) == Vector("p6"))
    assert(kind(R).labelsWithoutDecision == Vector("p9"))
  }

  test("threshold sensitivity sweeps cover only threshold-decided paths") {
    val at95 = kind(R).acceptSweep.find(_.acceptThreshold == 0.95).get
    assert(at95.precision.contains(1.0) && at95.recall.contains(1.0 / 3) && at95.accepted == 1)
    val at90 = kind(R).acceptSweep.find(_.acceptThreshold == 0.9).get
    assert(at90.precision.contains(0.5) && at90.accepted == 3)
    assert(kind(R).acceptSweep.forall(_.acceptThreshold > 0.3))
    assert(kind(R).rejectSweep.forall(_.rejectThreshold < 0.9))
    assert(kind(W).acceptSweep.forall(_.accepted == 0))
  }

  test("nit 14: calibration bins count only score-decided (probabilistic / LLM) pairs") {
    val bins = kind(R).calibration
    // Probabilistic, non-ambiguous: p1 0.95, p3 0.92, p4 0.10, p5 0.25, p6 0.60 (p2 and p7 are
    // EXACT_ID and excluded; p8 is AMBIGUOUS).
    assert(bins.size == 10 && bins.map(_.count).sum == 5)
    assert(bins(9).count == 2 && bins(9).matchRate.contains(0.5))
    assert(kind(W).calibration.map(_.count).sum == 0)
  }

  test("the text summary names both partitions, both kinds, every path, and every origin") {
    val s = Evaluator.summary(report)
    assert(s.indexOf("partition holdout") < s.indexOf("partition calibration"))
    assert(s.contains("[RESEARCHER]") && s.contains("[WORK]") && s.contains("recall(IPW)"))
    MatchPath.values.foreach(p => assert(s.contains(s"path ${p.wire}")))
    ReviewQueue.Origins.foreach(o => assert(s.contains(s"origin $o")))
  }

  test("label loading checks format, queue membership, IDs, dates, and labeler agreement") {
    val (c, cs) = sample
    val q = ReviewQueue.build(c, resolver(c), policy.idRules, cs, 240, 150, 100000, 10, 0.5)
      .toOption.get.items.take(3)
    def line(
        i: Int,
        v: String,
        labeler: String = "h1",
        date: String = "2026-10-04",
        left: Option[String] = None
    ) =
      ujson.write(ujson.Obj(
        "labelFormat" -> ErVersions.GoldLabel,
        "queueItemId" -> q(i).queueItemId,
        "entityKind" -> q(i).entityKind.wire,
        "leftId" -> left.getOrElse(q(i).left.recordId),
        "rightId" -> q(i).right.recordId,
        "label" -> v,
        "labeler" -> labeler,
        "labeledAt" -> date,
        "notes" -> ujson.Null
      ))
    val dir = Files.createTempDirectory("er-synthetic-fixture")
    val text = Vector(
      line(0, "MATCH"),
      line(1, "MATCH"),
      line(1, "NON_MATCH", labeler = "h2"),
      line(2, "MATCH", left = Some("mnt:v1:" + "0" * 32)),
      line(2, "MATCH", date = "yesterday"),
      line(0, "MAYBE")
    ).mkString("\n") + "\n"
    Files.write(dir.resolve("batch-1.jsonl"), text.getBytes(UTF_8))
    Files.write(dir.resolve("ignored.txt"), "x".getBytes(UTF_8))
    val (ok, errs) = GoldLabels.load(dir, q)
    assert(ok.map(_.queueItemId) == Vector(q(0).queueItemId))
    assert(errs.exists(_.contains("labelers disagree")))
    assert(errs.exists(_.contains("kind or IDs differ")))
    assert(errs.exists(_.contains("ISO date")))
    assert(errs.exists(_.contains("batch-1.jsonl:6")))
    assert(GoldLabels.load(dir.resolve("absent"), q) == (Vector.empty, Vector.empty))
  }
