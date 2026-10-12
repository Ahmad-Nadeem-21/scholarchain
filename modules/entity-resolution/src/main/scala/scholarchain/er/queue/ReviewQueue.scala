package scholarchain.er.queue

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.ids.{CanonicalOrder, Digest}
import scholarchain.core.model.{MatchCandidate, MatchCandidateType}
import scholarchain.er.ErVersions
import scholarchain.er.blocking.ErBlockingKeys
import scholarchain.er.features.Features
import scholarchain.er.ids.{ExactIdentifiers, IdRules}
import scholarchain.er.model.*
import scholarchain.er.normalize.ErNormalize
import scholarchain.er.policy.{ResolutionError, Resolver}

/** An identifier a source author profile asserts, with the asserting profile key. */
@allowUnknownKeys(false)
final case class AssertedIdentifier(identifier: String, assertedBy: String) derives ReadWriter

/** One record as the human reviewer sees it: source fields only, with full provenance.
  *
  * `statedIdentifiers` are on the record itself (`<namespace>:<value>`). For mentions,
  * `profileAssertedIdentifiers` are values present only because the mention's source author profile
  * (`assertedBy`) asserts them: a third-party claim, not proof (review minor 8).
  */
@allowUnknownKeys(false)
final case class QueueRecord(
    recordId: String,
    sourceDataset: String,
    sourceRecordId: String,
    snapshot: String,
    runId: String,
    workId: String,
    name: Option[String],
    position: Option[Int],
    workTitle: String,
    year: Option[Int],
    venue: Option[String],
    coauthors: Vector[String],
    affiliations: Vector[String],
    statedIdentifiers: Vector[String],
    profileAssertedIdentifiers: Vector[AssertedIdentifier]
) derives ReadWriter

/** One review-queue item (`er-review-queue-v2`). It is blind: it carries no score, outcome, match
  * path, origin, blocking family, or calibration/hold-out partition, so the labeler is not anchored
  * on the system's answer. Those are kept in the separate strata file for evaluation.
  */
@allowUnknownKeys(false)
final case class QueueItem(
    queueFormat: String,
    queueItemId: String,
    entityKind: EntityKind,
    question: String,
    left: QueueRecord,
    right: QueueRecord
) derives ReadWriter

/** Stratum of a queued item (kept apart from the blind queue file).
  *
  * @param origin
  *   `hadoop-candidate` (a pair produced by Phase 4 blocking), or a recall probe the pipeline never
  *   decided: `recall-probe-shared-key` (shares an ER block key), `recall-probe-name-affinity`
  *   (names or titles have affinity, see ReviewQueue), `recall-probe-random` (neither; a small,
  *   capped uniform sample)
  * @param matchPath
  *   for candidates, the pipeline decision (after the component post-pass); for probes, what ER
  *   would decide if blocking had produced the pair (stratification only, never evaluated)
  * @param selectionCell
  *   sampling cell: `<origin>|<stratum>`, or `<origin>|<kind>` for random probes
  * @param cellAvailable
  *   pairs of the universe in this cell; `cellIncluded` of them were queued
  * @param partition
  *   `calibration` or `holdout`, from the hash of `queueItemId` (ReviewQueue.partitionOf)
  */
@allowUnknownKeys(false)
final case class QueueStratum(
    queueFormat: String,
    queueItemId: String,
    entityKind: EntityKind,
    origin: String,
    blockingFamilies: Vector[String],
    matchPath: MatchPath,
    outcome: String,
    scoreBand: String,
    stratum: String,
    selectionCell: String,
    cellAvailable: Int,
    cellIncluded: Int,
    inclusionProbability: Double,
    partition: String
) derives ReadWriter

final case class QueueBuild(
    items: Vector[QueueItem],
    strata: Vector[QueueStratum],
    availableByOrigin: Map[String, Int],
    availableByCell: Map[String, Int],
    includedByCell: Map[String, Int],
    errors: Vector[ResolutionError]
)

/** Review-queue generator (`er-review-queue-v2`).
  *
  * Universe: every distinct Phase 4 candidate pair (decided by `resolveAll`, so the stratum is the
  * pipeline's own output), plus recall probes, same-kind pairs Phase 4 blocking did not produce:
  *   - tier 1 `recall-probe-shared-key`: shares an ER block key;
  *   - tier 2 `recall-probe-name-affinity` (review minor 7): researchers whose names share a family
  *     token (one name's family token is a token of the other) or have equal sorted tokens; works
  *     whose title similarity is at least `TitleAffinityMin` (0.5, set a priori: half the title) or
  *     whose first authors share a family name;
  *   - tier 3 `recall-probe-random`: everything else, sampled uniformly (first pairs in pair-ID
  *     order, which is a hash order) and capped at `randomPerKind` per kind.
  * Tiers 2 and 3 are enumerated only when a kind has at most `maxUniverse` pairs. Probes are
  * decided one pair at a time with the resolver (LLM disabled) only to assign a stratum.
  *
  * Selection: every candidate pair (round-robin across strata if they exceed `target`), the capped
  * random sample, then tiers 1 and 2 round-robin across strata in pair-ID order until `target`.
  * Inclusion probability per sampling cell = included / available.
  *
  * Partition: `holdout` when the first 32 bits of SHA-256 over (`er-queue-split-v1`, queueItemId),
  * read as an unsigned fraction of 2^32, are below `holdoutFraction`; otherwise `calibration`.
  * Fixed before any label exists; recorded only in the strata and manifest.
  */
object ReviewQueue:
  val Candidate = "hadoop-candidate"
  val SharedKey = "recall-probe-shared-key"
  val NameAffinity = "recall-probe-name-affinity"
  val Random = "recall-probe-random"
  val Origins: Vector[String] = Vector(Candidate, SharedKey, NameAffinity, Random)

  val Holdout = "holdout"
  val Calibration = "calibration"

  /** Work-title similarity at or above which two works have affinity (a priori: half the title). */
  val TitleAffinityMin: Double = 0.5

  def isProbe(origin: String): Boolean = origin != Candidate

  def scoreBand(s: Option[Double]): String = s match
    case None => "none"
    case Some(x) =>
      val lo = math.min(4, (x * 5).toInt)
      f"${lo * 0.2}%.1f-${(lo + 1) * 0.2}%.1f"

  /** Deterministic calibration / hold-out assignment of a queue item. */
  def partitionOf(queueItemId: String, holdoutFraction: Double): String =
    val h =
      java.lang.Long.parseLong(Digest.fields(ErVersions.QueueSplit, Seq(queueItemId)).take(8), 16)
    if h.toDouble / 4294967296.0 < holdoutFraction then Holdout else Calibration

  private def question(k: EntityKind): String = k match
    case EntityKind.Researcher =>
      "Do the left and right author mentions refer to the same real person?"
    case EntityKind.Work =>
      "Do the left and right records describe the same work (same publication)?"

  def record(ctx: ErContext, rules: IdRules, d: ErDecision, side: MemberProvenance): QueueRecord =
    d.pair.candidateType match
      case MatchCandidateType.MentionMention =>
        val r = ctx.mentions(side.recordId)
        val ids = ExactIdentifiers.mentionIds(r, ctx)
        QueueRecord(
          side.recordId,
          side.sourceDataset.wire,
          side.sourceRecordId,
          side.snapshot,
          side.runId,
          side.workId,
          Some(r.mention.rawName),
          Some(r.mention.position),
          r.work.title,
          r.work.year,
          r.work.venueName,
          r.work.authors.filter(_.position != r.mention.position).map(_.rawName),
          r.mention.affiliationNames,
          ids.stated.wireStrings,
          ids.asserted.map(a => AssertedIdentifier(s"${a.namespace.wire}:${a.value}", a.profileKey))
            .distinct.sortBy(a => (a.identifier, a.assertedBy))
        )
      case MatchCandidateType.WorkWork =>
        val w = ctx.works(side.recordId)
        QueueRecord(
          side.recordId,
          side.sourceDataset.wire,
          side.sourceRecordId,
          side.snapshot,
          side.runId,
          side.workId,
          None,
          None,
          w.title,
          w.year,
          w.venueName,
          w.authors.map(_.rawName),
          Vector.empty,
          ExactIdentifiers.ofWork(w, rules).wireStrings,
          Vector.empty
        )

  private def canonical(t: MatchCandidateType, a: String, b: String): Option[PairKey] =
    CanonicalOrder.pair(a, b).toOption.map((x, y) => PairKey(t, x, y))

  /** Name or title affinity of a probe pair (tier 2). */
  def affinity(ctx: ErContext, p: PairKey): Boolean = p.candidateType match
    case MatchCandidateType.MentionMention =>
      val a = ErNormalize.name(ctx.mentions(p.leftId).mention.rawName)
      val b = ErNormalize.name(ctx.mentions(p.rightId).mention.rawName)
      !a.isEmpty && !b.isEmpty && (a.surname.exists(b.tokens.contains) ||
        b.surname.exists(a.tokens.contains) || a.tokens.sorted == b.tokens.sorted)
    case MatchCandidateType.WorkWork =>
      val (a, b) = (ctx.works(p.leftId), ctx.works(p.rightId))
      def first(w: scholarchain.core.model.WorkRecord) =
        w.authors.headOption.flatMap(m => ErNormalize.name(m.rawName).surname)
      Features.titleSimilarity(a.title, b.title).exists(_ >= TitleAffinityMin) ||
      first(a).exists(first(b).contains)

  /** Candidate pairs (decided by the pipeline) and probe pairs (origin per tier). */
  private final case class Universe(
      candidates: Vector[(PairKey, Vector[MatchCandidate])],
      probes: Vector[(PairKey, String)],
      bad: Vector[ResolutionError]
  )

  private def universe(
      ctx: ErContext,
      rules: IdRules,
      candidates: Vector[MatchCandidate],
      maxUniverse: Int
  ): Universe =
    val (groups, bad) = Resolver.consolidate(candidates)
    val candidatePairs = groups.map(_._1).toSet
    def probes(t: MatchCandidateType, ids: Vector[String], shared: Set[PairKey]) =
      val tier1 = shared.diff(candidatePairs).toVector.map(p => (p, SharedKey))
      val n = ids.size.toLong
      val rest =
        if n * (n - 1) / 2 > maxUniverse then Vector.empty
        else
          val sorted = ids.sortWith(CanonicalOrder.compare(_, _) < 0)
          (for
            i <- sorted.indices
            j <- (i + 1) until sorted.size
            p = PairKey(t, sorted(i), sorted(j))
            if !candidatePairs(p) && !shared(p)
          yield (p, if affinity(ctx, p) then NameAffinity else Random)).toVector
      tier1 ++ rest
    val mentionIds = ctx.mentions.keys.toVector
    val workIds = ctx.works.keys.toVector
    val mentionShared = ErBlockingKeys.sharedKeyPairs(
      mentionIds.sorted.map(id => id -> ErBlockingKeys.mention(ctx, ctx.mentions(id)))
    ).keySet.flatMap((a, b) => canonical(MatchCandidateType.MentionMention, a, b))
    val workShared = ErBlockingKeys.sharedKeyPairs(
      workIds.sorted.map(id => id -> ErBlockingKeys.work(ctx.works(id), rules))
    ).keySet.flatMap((a, b) => canonical(MatchCandidateType.WorkWork, a, b))
    Universe(
      groups,
      (probes(MatchCandidateType.MentionMention, mentionIds, mentionShared) ++
        probes(MatchCandidateType.WorkWork, workIds, workShared)).sortBy(_._1.id),
      bad
    )

  private final case class Tagged(d: ErDecision, origin: String, stratum: String, cell: String)

  /** Round-robin across strata (sorted), pair-ID order within a stratum, up to `budget`. */
  private def roundRobin(xs: Vector[Tagged], budget: Int): Vector[Tagged] =
    val byStratum = xs.groupBy(_.stratum).toVector.sortBy(_._1).map(_._2.sortBy(_.d.pairId))
    val out = Vector.newBuilder[Tagged]
    var count = 0
    var round = 0
    val maxLen = byStratum.map(_.size).maxOption.getOrElse(0)
    while count < budget && round < maxLen do
      byStratum.foreach { s =>
        if count < budget && round < s.size then
          out += s(round)
          count += 1
      }
      round += 1
    out.result()

  /** Builds the queue. Fails when fewer than `minimum` pairs are selected. */
  def build(
      ctx: ErContext,
      resolver: Resolver,
      rules: IdRules,
      candidates: Vector[MatchCandidate],
      target: Int,
      minimum: Int,
      maxUniverse: Int,
      randomPerKind: Int,
      holdoutFraction: Double
  ): Either[String, QueueBuild] =
    val u = universe(ctx, rules, candidates, maxUniverse)
    val pipeline = resolver.resolveAll(u.candidates)
    val probeResults = u.probes.map((p, o) => (resolver.resolve(p, Vector.empty), o))
    val errors = u.bad ++ pipeline.errors ++ probeResults.collect { case (Left(e), _) => e }
    def tag(d: ErDecision, origin: String) =
      val band = scoreBand(d.score)
      val stratum = s"${d.entityKind.wire}/${d.matchPath.wire}/${d.decision.decision.wire}/$band"
      val cell = if origin == Random then s"$origin|${d.entityKind.wire}" else s"$origin|$stratum"
      Tagged(d, origin, stratum, cell)
    val tagged = pipeline.decisions.map(tag(_, Candidate)) ++
      probeResults.collect { case (Right(d), o) => tag(d, o) }
    def of(o: String) = tagged.filter(_.origin == o)
    val cands = roundRobin(of(Candidate), target)
    val random = EntityKind.values.toVector.flatMap(k =>
      of(Random).filter(_.d.entityKind == k).sortBy(_.d.pairId).take(randomPerKind)
    )
    val left0 = math.max(0, target - cands.size - random.size)
    val tier1 = roundRobin(of(SharedKey), left0)
    val tier2 = roundRobin(of(NameAffinity), left0 - tier1.size)
    val sel = (cands ++ random ++ tier1 ++ tier2).sortBy(_.d.pairId)
    if sel.size < minimum then
      Left(s"only ${sel.size} pairs selected; the queue needs at least $minimum")
    else
      val available = tagged.groupMapReduce(_.cell)(_ => 1)(_ + _)
      val included = sel.groupMapReduce(_.cell)(_ => 1)(_ + _)
      Right(
        QueueBuild(
          sel.map(t =>
            QueueItem(
              ErVersions.ReviewQueue,
              t.d.pairId,
              t.d.entityKind,
              question(t.d.entityKind),
              record(ctx, rules, t.d, t.d.left),
              record(ctx, rules, t.d, t.d.right)
            )
          ),
          sel.map(t =>
            QueueStratum(
              ErVersions.ReviewQueue,
              t.d.pairId,
              t.d.entityKind,
              t.origin,
              t.d.blockingFamilies,
              t.d.matchPath,
              t.d.decision.decision.wire,
              scoreBand(t.d.score),
              t.stratum,
              t.cell,
              available(t.cell),
              included(t.cell),
              included(t.cell).toDouble / available(t.cell),
              partitionOf(t.d.pairId, holdoutFraction)
            )
          ),
          tagged.groupMapReduce(_.origin)(_ => 1)(_ + _),
          available,
          included,
          errors
        )
      )
