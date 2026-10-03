package scholarchain.hadoop.matching

import scala.collection.immutable.TreeMap

import scholarchain.core.ids.{CanonicalOrder, ContentHash, MatchCandidateId}
import scholarchain.core.model.{
  MatchCandidate,
  MatchCandidateType,
  Provenance,
  RecordKind,
  SourceType
}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.blocking.BlockMember
import scholarchain.hadoop.common.TextNorm

/** Mechanical match features, feature version `hadoop-mc-features-v1`.
  *
  * These are NOT match policy. They are deterministic comparisons of fields the two records already
  * carry; no weight, threshold, score, or decision is computed here. entity-resolution-engineer
  * defines the real feature set in Phase 5 (and may ignore or replace these). A feature is present
  * only when both records carry its inputs; an absent feature means "not comparable", never 0.
  * Boolean features are 1.0 (equal / compatible) or 0.0.
  *
  * Baseline: this feature list (`hadoop-mc-features-v1`) and the MatchCandidate provenance
  * convention of `candidate`. Human-approved decision (Phase 4, repair-02): Phase 4 baseline, not
  * match policy; entity-resolution may replace it in Phase 5.
  *
  * WORK_WORK:
  *   - `doi.equal`, `arxiv.equal`, `dblp_key.equal`: exact equality of the normalized identifiers
  *     (the DBLP key is a `dblp:` work's own key or `externalIds("dblp")`).
  *   - `title.normalized.equal`: exact equality of `normalizedTitle`.
  *   - `year.delta`: |year1 - year2|.
  *   - `venue.id.equal`: exact equality of `venueId` (IDs from different namespaces differ).
  *   - `coauthor.shared_names`: number of distinct normalized author names the two works share.
  *
  * MENTION_MENTION (work-level fields refer to each mention's work):
  *   - `name.normalized.equal`: exact equality of `normalizedName`.
  *   - `initials.compatible`: the two normalized names have the same number of tokens and each
  *     token pair is equal, or one token is a single letter equal to the other's first letter.
  *   - `orcid.equal`: exact equality of the mentions' ORCID iDs.
  *   - `source_author_id.equal`: exact equality of `sourceAuthorId`, only when both mentions come
  *     from the same source dataset (source author keys are source-specific).
  *   - `work.same`: both mentions are on the same work.
  *   - `title.normalized.equal`, `year.delta`, `venue.id.equal`: as for works.
  *   - `coauthor.shared_names`: number of distinct normalized names shared by the two mentions'
  *     coauthors (the authors at the other positions of each work). Absent when either mention's
  *     work has more than `pairs.max-team-size` authors: blocking omits that coauthor context
  *     (Phase 4 repair-05), and an absent input means "not comparable", never 0.
  *
  * Run-setting dependence (N1). Under `hadoop-mc-features-v1`, the presence of the MENTION_MENTION
  * `coauthor.shared_names` feature is a function of the run setting `pairs.max-team-size`. That
  * setting is not part of `featureVersion`, `candidateId`, or `provenance.policyVersion`, so two
  * runs over the same inputs with different caps can emit MatchCandidates with the same
  * `candidateId` and `featureVersion` but different feature maps (their `provenance.contentHash`
  * differs). Consumers comparing candidates across runs must use `runId` or
  * `provenance.contentHash` together with `candidateId`; each run's `_RUN_INPUTS.json` records the
  * setting. Human-approved decision (Phase 4, repair-06): N1 resolved by documentation; no ID or
  * version change.
  */
object MatchFeatures:
  val Version = "hadoop-mc-features-v1"

  private def bool(b: Boolean): Double = if b then 1.0 else 0.0

  private def eq[A](name: String, a: Option[A], b: Option[A]): Option[(String, Double)] =
    for x <- a; y <- b yield name -> bool(x == y)

  /** Initials compatibility as defined above. */
  def initialsCompatible(a: String, b: String): Boolean =
    val ta = a.split(' ').toVector.filter(_.nonEmpty)
    val tb = b.split(' ').toVector.filter(_.nonEmpty)
    ta.nonEmpty && ta.size == tb.size && ta.zip(tb).forall { (x, y) =>
      x == y || (x.length == 1 && y.startsWith(x)) || (y.length == 1 && x.startsWith(y))
    }

  def features(t: MatchCandidateType, l: BlockMember, r: BlockMember): TreeMap[String, Double] =
    val (a, b) = (l.context, r.context)
    val common = Vector(
      Some("title.normalized.equal" -> bool(a.normalizedTitle == b.normalizedTitle)),
      for x <- a.year; y <- b.year yield "year.delta" -> math.abs(x - y).toDouble,
      eq("venue.id.equal", a.venueId, b.venueId),
      for x <- a.coauthorNames; y <- b.coauthorNames
      yield "coauthor.shared_names" -> x.toSet.intersect(y.toSet).size.toDouble
    )
    val specific = t match
      case MatchCandidateType.WorkWork =>
        Vector(
          eq("doi.equal", a.doi, b.doi),
          eq("arxiv.equal", a.arxivId, b.arxivId),
          eq("dblp_key.equal", a.dblpKey, b.dblpKey)
        )
      case MatchCandidateType.MentionMention =>
        Vector(
          eq("name.normalized.equal", a.normalizedName, b.normalizedName),
          for x <- a.normalizedName; y <- b.normalizedName
          yield "initials.compatible" -> bool(initialsCompatible(x, y)),
          eq("orcid.equal", a.orcid, b.orcid),
          if l.ref.source == r.ref.source then
            eq("source_author_id.equal", a.sourceAuthorId, b.sourceAuthorId)
          else None,
          Some("work.same" -> bool(l.ref.workId == r.ref.workId))
        )
    TreeMap.from((common ++ specific).flatten)

  /** Snapshot-set label of a candidate's inputs: the members' distinct snapshot labels, sorted and
    * joined with `+` (path-safe; equal to the shared label when both members share one).
    */
  def snapshotLabel(l: BlockMember, r: BlockMember): String =
    Vector(l.ref.snapshot, r.ref.snapshot).distinct.sorted.mkString("+")

  /** Builds and validates one MatchCandidate for two members of one block. Members are put in
    * canonical order (CanonicalOrder) with their sources. Provenance: dataset `scholarchain`
    * (derived), source record ID = the left member ID, snapshot = snapshotLabel, content hash over
    * the two members' JSON, policy version = the normalization version the inputs were built with.
    *
    * Provenance convention (documented on core's MatchCandidate): sourceDataset `scholarchain`,
    * sourceRecordId = left member ID, snapshot = sorted distinct member labels joined with `+`,
    * contentHash over both members' feature inputs. Human-approved decision (Phase 4, repair-02):
    * Phase 4 baseline, not match policy; entity-resolution may replace it in Phase 5.
    */
  def candidate(
      t: MatchCandidateType,
      family: String,
      blockKey: String,
      runId: String,
      m1: (BlockMember, String),
      m2: (BlockMember, String)
  ): Either[String, MatchCandidate] =
    val (left, right) =
      if CanonicalOrder.compare(m1._1.ref.id, m2._1.ref.id) < 0 then (m1, m2) else (m2, m1)
    for
      id <- MatchCandidateId.of(t, left._1.ref.id, right._1.ref.id, family, blockKey, Version)
      c = MatchCandidate(
        candidateId = id,
        candidateType = t,
        leftId = left._1.ref.id,
        rightId = right._1.ref.id,
        leftSource = left._1.ref.source,
        rightSource = right._1.ref.source,
        blockingFamily = family,
        blockingKey = blockKey,
        features = features(t, left._1, right._1),
        featureVersion = Version,
        provenance = Provenance(
          sourceDataset = SourceType.Scholarchain,
          sourceRecordId = left._1.ref.id,
          snapshot = snapshotLabel(left._1, right._1),
          runId = runId,
          schemaVersion = RecordKind.MatchCandidate.current,
          policyVersion = Some(TextNorm.Version),
          promptVersion = None,
          modelVersion = None,
          contentHash = Some(ContentHash.of(left._2 + "\n" + right._2))
        )
      )
      valid <- Validation.validate(c).left.map(_.mkString("; "))
    yield valid
