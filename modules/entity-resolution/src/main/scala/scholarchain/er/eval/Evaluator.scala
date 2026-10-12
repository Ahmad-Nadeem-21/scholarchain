package scholarchain.er.eval

import upickle.default.ReadWriter

import scholarchain.core.model.MatchOutcome
import scholarchain.er.ErVersions
import scholarchain.er.model.{EntityKind, ErDecision, MatchPath}
import scholarchain.er.queue.{QueueStratum, ReviewQueue}

/** Counts and rates for one slice (entity kind, optionally one match path).
  *
  * Positive class = MATCH. TP = MATCH & ACCEPTED, FP = NON_MATCH & ACCEPTED, TN = NON_MATCH &
  * REJECTED, FN = MATCH & REJECTED. UNRESOLVED and CONFLICT are abstentions: they are not
  * predictions, so they lower coverage and recall but never precision.
  *   - precision = TP / (TP + FP)
  *   - recall = TP / (all MATCH labels), so unresolved and conflicted matches count as missed
  *   - f1 = harmonic mean of precision and recall
  *   - coverage = (TP + FP + TN + FN) / (MATCH + NON_MATCH labels)
  * AMBIGUOUS labels are excluded from all four and counted in `ambiguous`. Rates are None when
  * their denominator is 0.
  */
final case class Metrics(
    labeled: Int,
    ambiguous: Int,
    tp: Int,
    fp: Int,
    tn: Int,
    fn: Int,
    unresolvedMatch: Int,
    unresolvedNonMatch: Int,
    conflictMatch: Int,
    conflictNonMatch: Int,
    precision: Option[Double],
    recall: Option[Double],
    f1: Option[Double],
    coverage: Option[Double]
) derives ReadWriter

/** gold label x outcome counts (rows MATCH, NON_MATCH, AMBIGUOUS; columns the four outcomes). */
final case class ConfusionMatrix(rows: Map[String, Map[String, Int]]) derives ReadWriter

final case class ErrorExample(
    error: String,
    pairId: String,
    entityKind: EntityKind,
    matchPath: MatchPath,
    outcome: String,
    gold: String,
    score: Option[Double],
    reasonCodes: Vector[String],
    rulesFired: Vector[String],
    leftId: String,
    rightId: String,
    leftSource: String,
    rightSource: String
) derives ReadWriter

final case class SweepPoint(
    acceptThreshold: Double,
    rejectThreshold: Double,
    precision: Option[Double],
    recall: Option[Double],
    coverage: Option[Double],
    accepted: Int,
    rejected: Int,
    unresolved: Int
) derives ReadWriter

final case class CalibrationBin(low: Double, high: Double, count: Int, matchRate: Option[Double])
    derives ReadWriter

/** Label counts of one queue origin. */
final case class OriginCounts(labeled: Int, matches: Int, nonMatches: Int, ambiguous: Int)
    derives ReadWriter

/** End-to-end recall of blocking plus resolution. Probe pairs were never produced by blocking, so
  * they are "not decided": a MATCH on a probe is a blocking miss, never a resolver TP or FN.
  *
  *   - `inSampleRecall` = resolverTP / matchLabels over the labeled sample as drawn (unweighted;
  *     overweights the fully sampled candidate pairs).
  *   - `weightedRecall` = Σ w·TP / Σ w·MATCH with w = cellAvailable / cellLabeled per sampling cell
  *     (inverse-probability weighting within this partition). It covers only cells with at least
  *     one labeled item; `unobservedPairs` counts universe pairs in cells with none, whose matches
  *     are invisible to both estimates.
  */
final case class EndToEnd(
    matchLabels: Int,
    matchLabelsOnCandidates: Int,
    blockingMisses: Int,
    resolverTp: Int,
    inSampleRecall: Option[Double],
    weightedMatches: Double,
    weightedTp: Double,
    weightedRecall: Option[Double],
    unobservedPairs: Int
) derives ReadWriter

/** Report of one entity kind within one partition. Resolver metrics (`overall`, `byPath`,
  * `confusion`, errors, sweeps, calibration) use only labels on pairs the pipeline decided (origin
  * `hadoop-candidate`). Probe labels appear only in `byOrigin` and `endToEnd`.
  */
final case class KindReport(
    entityKind: EntityKind,
    overall: Metrics,
    byPath: Map[String, Metrics],
    confusion: ConfusionMatrix,
    byOrigin: Map[String, OriginCounts],
    endToEnd: EndToEnd,
    falsePositives: Vector[ErrorExample],
    falseNegatives: Vector[ErrorExample],
    unresolvedMatches: Vector[ErrorExample],
    blockingMisses: Vector[String],
    acceptSweep: Vector[SweepPoint],
    rejectSweep: Vector[SweepPoint],
    calibration: Vector[CalibrationBin],
    labelsWithoutDecision: Vector[String]
) derives ReadWriter

final case class PartitionReport(partition: String, labelCount: Int, kinds: Vector[KindReport])
    derives ReadWriter

/** `partitions` holds `holdout` first (the reported gold result) and then `calibration` (labels a
  * later policy may be tuned on; never a result for that policy).
  */
final case class EvalReport(
    reportFormat: String,
    policyVersion: String,
    queuePolicyVersion: String,
    labelSet: String,
    labelCount: Int,
    labelErrors: Vector[String],
    partitions: Vector[PartitionReport]
) derives ReadWriter

/** Evaluation of decisions against labels: precision, recall, F1, confusion matrix, and coverage,
  * separately per partition, for researcher and work resolution, and per match path; label counts
  * per queue origin; end-to-end recall (in-sample and inverse-probability weighted); error lists;
  * threshold sensitivity sweeps; score calibration bins. It reads labels; nothing outside this
  * package does.
  */
object Evaluator:
  /** Sweep grid (evaluation setting, not policy). */
  val Grid: Vector[Double] = (1 to 19).map(_ / 20.0).toVector :+ 0.99
  val MaxExamples: Int = 50
  val Partitions: Vector[String] = Vector(ReviewQueue.Holdout, ReviewQueue.Calibration)

  private def ratio(n: Int, d: Int): Option[Double] = Option.when(d > 0)(n.toDouble / d)

  def metrics(xs: Vector[(GoldLabelValue, MatchOutcome)]): Metrics =
    def c(g: GoldLabelValue, o: MatchOutcome) = xs.count(_ == (g, o))
    val (m, n) = (GoldLabelValue.Match, GoldLabelValue.NonMatch)
    val tp = c(m, MatchOutcome.Accepted)
    val fp = c(n, MatchOutcome.Accepted)
    val tn = c(n, MatchOutcome.Rejected)
    val fn = c(m, MatchOutcome.Rejected)
    val matches = xs.count(_._1 == m)
    val nonAmbiguous = xs.count(_._1 != GoldLabelValue.Ambiguous)
    val p = ratio(tp, tp + fp)
    val r = ratio(tp, matches)
    val f1 = for x <- p; y <- r if x + y > 0 yield 2 * x * y / (x + y)
    Metrics(
      xs.size,
      xs.count(_._1 == GoldLabelValue.Ambiguous),
      tp,
      fp,
      tn,
      fn,
      c(m, MatchOutcome.Unresolved),
      c(n, MatchOutcome.Unresolved),
      c(m, MatchOutcome.Conflict),
      c(n, MatchOutcome.Conflict),
      p,
      r,
      f1.orElse(Option.when(p.isDefined && r.isDefined)(0.0)),
      ratio(tp + fp + tn + fn, nonAmbiguous)
    )

  def confusion(xs: Vector[(GoldLabelValue, MatchOutcome)]): ConfusionMatrix =
    ConfusionMatrix(GoldLabelValue.values.toVector.map { g =>
      g.wire -> MatchOutcome.values.toVector.map(o => o.wire -> xs.count(_ == (g, o))).toMap
    }.toMap)

  private def example(error: String, d: ErDecision, g: GoldLabelValue) =
    ErrorExample(
      error,
      d.pairId,
      d.entityKind,
      d.matchPath,
      d.decision.decision.wire,
      g.wire,
      d.score,
      d.decision.reasonCodes,
      d.decision.rulesFired,
      d.pair.leftId,
      d.pair.rightId,
      d.left.sourceDataset.wire,
      d.right.sourceDataset.wire
    )

  /** Outcome a score would get under thresholds (accept, reject). */
  def outcomeAt(score: Double, accept: Double, reject: Double): MatchOutcome =
    if score >= accept then MatchOutcome.Accepted
    else if score < reject then MatchOutcome.Rejected
    else MatchOutcome.Unresolved

  private def sweepPoint(xs: Vector[(GoldLabelValue, Double)], a: Double, r: Double) =
    val os = xs.map((g, s) => (g, outcomeAt(s, a, r)))
    val m = metrics(os)
    SweepPoint(
      a,
      r,
      m.precision,
      m.recall,
      m.coverage,
      os.count(_._2 == MatchOutcome.Accepted),
      os.count(_._2 == MatchOutcome.Rejected),
      os.count(_._2 == MatchOutcome.Unresolved)
    )

  /** Resolver metrics of one kind over labels on decided (candidate) pairs. */
  def kindReport(
      kind: EntityKind,
      joined: Vector[(GoldLabel, ErDecision)],
      missing: Vector[String],
      acceptThreshold: Double,
      rejectThreshold: Double,
      byOrigin: Map[String, OriginCounts] = Map.empty,
      endToEnd: EndToEnd = EndToEnd(0, 0, 0, 0, None, 0.0, 0.0, None, 0),
      blockingMisses: Vector[String] = Vector.empty
  ): KindReport =
    val xs = joined.map((l, d) => (l.label, d.decision.decision))
    val byPath = MatchPath.values.toVector.map { p =>
      p.wire -> metrics(joined.filter(_._2.matchPath == p).map((l, d) =>
        (l.label, d.decision.decision)
      ))
    }.toMap
    def pick(err: String, g: GoldLabelValue, os: Set[MatchOutcome]) =
      joined.filter((l, d) => l.label == g && os(d.decision.decision))
        .sortBy(_._2.pairId).take(MaxExamples).map((l, d) => example(err, d, l.label))
    // Sweeps and calibration cover only the pairs the score decides (probabilistic and LLM paths);
    // exact-ID and deterministic decisions do not depend on the score (review nit 14).
    val scored = joined.filter((_, d) =>
      d.matchPath == MatchPath.Probabilistic || d.matchPath == MatchPath.LlmAdjudicated
    ).flatMap((l, d) => d.score.map(s => (l.label, s)))
    val calibration = (0 until 10).toVector.map { i =>
      val (lo, hi) = (i / 10.0, (i + 1) / 10.0)
      val in = scored.filter((_, s) => s >= lo && (s < hi || (i == 9 && s <= hi)))
        .filter(_._1 != GoldLabelValue.Ambiguous)
      CalibrationBin(lo, hi, in.size, ratio(in.count(_._1 == GoldLabelValue.Match), in.size))
    }
    KindReport(
      kind,
      metrics(xs),
      byPath,
      confusion(xs),
      byOrigin,
      endToEnd,
      pick("false-positive", GoldLabelValue.NonMatch, Set(MatchOutcome.Accepted)),
      pick("false-negative", GoldLabelValue.Match, Set(MatchOutcome.Rejected)),
      pick(
        "unresolved-match",
        GoldLabelValue.Match,
        Set(MatchOutcome.Unresolved, MatchOutcome.Conflict)
      ),
      blockingMisses.take(MaxExamples),
      Grid.filter(_ > rejectThreshold).map(a => sweepPoint(scored, a, rejectThreshold)),
      Grid.filter(_ < acceptThreshold).map(r => sweepPoint(scored, acceptThreshold, r)),
      calibration,
      missing
    )

  private def originCounts(ls: Vector[GoldLabel]): OriginCounts =
    OriginCounts(
      ls.size,
      ls.count(_.label == GoldLabelValue.Match),
      ls.count(_.label == GoldLabelValue.NonMatch),
      ls.count(_.label == GoldLabelValue.Ambiguous)
    )

  /** One kind in one partition. `strata` gives each label's origin and sampling cell; `available`
    * is the manifest's pair count per sampling cell.
    */
  private def kindInPartition(
      kind: EntityKind,
      ls: Vector[(GoldLabel, QueueStratum)],
      byPair: Map[String, ErDecision],
      available: Map[String, Int],
      thresholds: (Double, Double)
  ): KindReport =
    val (cand, probes) = ls.partition((_, s) => !ReviewQueue.isProbe(s.origin))
    val joined = cand.flatMap((l, _) => byPair.get(l.queueItemId).map(l -> _))
    val missing = cand.map(_._1.queueItemId).filterNot(byPair.contains)
    val byOrigin = ls.groupMap(_._2.origin)(_._1).view.mapValues(originCounts).toMap
    val isMatch = (l: GoldLabel) => l.label == GoldLabelValue.Match
    def accepted(l: GoldLabel) =
      byPair.get(l.queueItemId).exists(_.decision.decision == MatchOutcome.Accepted)
    val tp = cand.count((l, _) => isMatch(l) && accepted(l))
    val matchCand = cand.count((l, _) => isMatch(l))
    val misses = probes.filter((l, _) => isMatch(l)).map(_._1.queueItemId).sorted
    val labeledPerCell = ls.groupMapReduce(_._2.selectionCell)(_ => 1)(_ + _)
    def w(s: QueueStratum) =
      available.getOrElse(
        s.selectionCell,
        s.cellAvailable
      ).toDouble / labeledPerCell(s.selectionCell)
    val wMatches = ls.filter((l, _) => isMatch(l)).map((_, s) => w(s)).sum
    val wTp = cand.filter((l, _) => isMatch(l) && accepted(l)).map((_, s) => w(s)).sum
    // A cell is `<origin>|<kind>` or `<origin>|<kind>/<path>/<outcome>/<band>`.
    val kindCells = available.filter((cell, _) =>
      cell.split('|').lift(1).exists(c => c == kind.wire || c.startsWith(kind.wire + "/"))
    )
    val unobserved = kindCells.filterNot((cell, _) => labeledPerCell.contains(cell)).values.sum
    val e2e = EndToEnd(
      matchCand + misses.size,
      matchCand,
      misses.size,
      tp,
      ratio(tp, matchCand + misses.size),
      wMatches,
      wTp,
      Option.when(wMatches > 0)(wTp / wMatches),
      unobserved
    )
    kindReport(kind, joined, missing, thresholds._1, thresholds._2, byOrigin, e2e, misses)

  /** Joins labels to strata (partition, origin, cell) and to the pipeline decisions of candidate
    * pairs, and reports each partition and entity kind separately. Probe pairs are never decided. A
    * label without a stratum is reported as an error and left out.
    */
  def evaluate(
      decisions: Vector[ErDecision],
      labels: Vector[GoldLabel],
      strata: Vector[QueueStratum],
      availableByCell: Map[String, Int],
      labelErrors: Vector[String],
      labelSet: String,
      policyVersion: String,
      queuePolicyVersion: String,
      thresholds: EntityKind => (Double, Double)
  ): EvalReport =
    val byPair = decisions.map(d => d.pairId -> d).toMap
    val stratumOf = strata.map(s => s.queueItemId -> s).toMap
    val (withStratum, noStratum) = labels.partition(l => stratumOf.contains(l.queueItemId))
    val parts = Partitions.map { part =>
      val ls = withStratum.map(l => l -> stratumOf(l.queueItemId)).filter(_._2.partition == part)
      PartitionReport(
        part,
        ls.size,
        EntityKind.values.toVector.map(k =>
          kindInPartition(
            k,
            ls.filter(_._1.entityKind == k),
            byPair,
            availableByCell,
            thresholds(k)
          )
        )
      )
    }
    EvalReport(
      ErVersions.EvaluationReport,
      policyVersion,
      queuePolicyVersion,
      labelSet,
      labels.size,
      labelErrors ++ noStratum.map(l => s"${l.queueItemId}: no stratum for this label"),
      parts
    )

  /** Plain-text summary of a report (hold-out first; metrics per kind, path, and origin). */
  def summary(r: EvalReport): String =
    def f(o: Option[Double]) = o.fold("n/a")(x => f"$x%.3f")
    val sb = new StringBuilder
    sb ++= s"${r.reportFormat} policy=${r.policyVersion} queuePolicy=${r.queuePolicyVersion} " +
      s"labels=${r.labelSet} count=${r.labelCount} labelErrors=${r.labelErrors.size}\n"
    r.partitions.foreach { p =>
      val note =
        if p.partition == ReviewQueue.Holdout then "gold result"
        else "calibration labels; not a result for a policy tuned on them"
      sb ++= s"== partition ${p.partition} ($note) labeled=${p.labelCount}\n"
      p.kinds.foreach { k =>
        val m = k.overall
        sb ++= s"[${k.entityKind.wire}] decided-pairs labeled=${m.labeled} " +
          s"ambiguous=${m.ambiguous} P=${f(m.precision)} R=${f(m.recall)} F1=${f(m.f1)} " +
          s"coverage=${f(m.coverage)} TP=${m.tp} FP=${m.fp} TN=${m.tn} FN=${m.fn}\n"
        MatchPath.values.foreach { mp =>
          val pm = k.byPath(mp.wire)
          sb ++= s"  path ${mp.wire}: labeled=${pm.labeled} P=${f(pm.precision)} " +
            s"R=${f(pm.recall)} F1=${f(pm.f1)} coverage=${f(pm.coverage)}\n"
        }
        sb ++= "  confusion (gold \\ outcome: ACCEPTED REJECTED UNRESOLVED CONFLICT)\n"
        GoldLabelValue.values.foreach { g =>
          val row = k.confusion.rows(g.wire)
          sb ++= s"    ${g.wire}: ${MatchOutcome.values.map(o => row(o.wire)).mkString(" ")}\n"
        }
        ReviewQueue.Origins.foreach { o =>
          val c = k.byOrigin.getOrElse(o, OriginCounts(0, 0, 0, 0))
          sb ++= s"  origin $o: labeled=${c.labeled} MATCH=${c.matches} " +
            s"NON_MATCH=${c.nonMatches} AMBIGUOUS=${c.ambiguous}\n"
        }
        val e = k.endToEnd
        sb ++= s"  end-to-end: MATCH labels=${e.matchLabels} blockingMisses=${e.blockingMisses} " +
          s"resolverTP=${e.resolverTp} recall(in-sample)=${f(e.inSampleRecall)} " +
          s"recall(IPW)=${f(e.weightedRecall)} unobservedPairs=${e.unobservedPairs}\n"
        sb ++= s"  falsePositives=${k.falsePositives.size} " +
          s"falseNegatives=${k.falseNegatives.size} " +
          s"unresolvedMatches=${k.unresolvedMatches.size} " +
          s"labelsWithoutDecision=${k.labelsWithoutDecision.size}\n"
      }
    }
    sb.result()
