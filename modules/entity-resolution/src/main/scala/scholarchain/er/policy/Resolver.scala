package scholarchain.er.policy

import scala.collection.immutable.TreeMap
import scala.collection.mutable

import scholarchain.core.ids.{CanonicalOrder, ContentHash}
import scholarchain.core.model.*
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.er.ErVersions
import scholarchain.er.adjudication.*
import scholarchain.er.features.{FeatureNames, Features}
import scholarchain.er.ids.*
import scholarchain.er.model.*
import scholarchain.er.normalize.ErNormalize

/** A pair that could not be decided because its inputs are unusable (never silently dropped). */
final case class ResolutionError(pairId: String, candidateIds: Vector[String], reason: String)
    derives upickle.default.ReadWriter

/** Outcome of `resolveAll`.
  *
  * @param componentViolations
  *   violations the component-consistency post-pass found (0 when the rule is off)
  * @param componentDowngradedEdges
  *   ACCEPTED edges the post-pass downgraded to CONFLICT (0 when the rule is off)
  */
final case class ResolutionResult(
    decisions: Vector[ErDecision],
    errors: Vector[ResolutionError],
    componentViolations: Int = 0,
    componentDowngradedEdges: Int = 0
)

/** Logistic scoring with source-reliability shrinkage (see MatchPolicy). */
object Scorer:
  def sigmoid(z: Double): Double = 1.0 / (1.0 + math.exp(-z))

  /** Raw logistic probability over the present, weighted features. Absent features add nothing. */
  def raw(k: KindPolicy, features: Map[String, Double]): Double =
    sigmoid(k.bias + k.weights.iterator.map((f, w) => features.get(f).fold(0.0)(_ * w)).sum)

  /** `0.5 + (p - 0.5) * reliability`: a less reliable source pulls the score toward "unknown". */
  def shrink(p: Double, reliability: Double): Double = 0.5 + (p - 0.5) * reliability

/** The ER decision engine. Behavior follows the loaded policy: er-policy-v1 (frozen baseline, all
  * v2 rule switches off) or er-policy-v2 (switches in `MatchPolicy.rules`).
  *
  * Order of rules for one canonically ordered pair: 0. (v2 `versionOfRelation`, works) works that
  * agree only on arXiv with a DOI on one side: when the side without a DOI carries positive
  * preprint evidence, a preprint and its version of record, REJECTED as the same work with relation
  * VERSION_OF (ExactIdentifiers.workRelation); otherwise UNRESOLVED (`arxiv-only-agreement`, path
  * EXACT_ID, no relation, no score or LLM override).
  *   1. Exact identifiers (authoritative namespaces; under v2 only record-stated identifiers):
  *      - agreement and disagreement at once: CONFLICT;
  *      - agreement only: ACCEPTED (EXACT_ID);
  *      - disagreement only: CONFLICT when a deterministic rule or the score (>= accept) says
  *        "same", else REJECTED (EXACT_ID). Conflicting identifiers never merge.
  *   2. Deterministic bibliographic rules (no identifier evidence either way):
  *      - researcher: the mentions are on different records of the same work (`work.linked`), their
  *        names are compatible (equal family token, given names compatible at >=
  *        `deterministic.givenNameMin`), and each name is the only compatible one on the other
  *        record: ACCEPTED;
  *      - (v2 `ambiguousLinkedNameCap`) same, but a compatible name is not unique on the other
  *        record: UNRESOLVED (`ambiguous-linked-name`). No score or LLM accept can override it;
  *      - researcher: both mentions are slots of the same work record: REJECTED;
  *      - work: normalized-title similarity >= `workTitleMin`, equal years (both present), author
  *        overlap >= `workAuthorsOverlapMin`, and venue compatibility absent or >= `workVenueMin`:
  *        ACCEPTED.
  *   3. Probabilistic: score >= accept: ACCEPTED; score < reject: REJECTED; otherwise UNRESOLVED.
  *   4. LLM adjudication only for UNRESOLVED scores inside the kind's `llmBand` and (v2) only when
  *      the eligibility gate `llmRequiresAnyOf` finds non-name evidence: accept or reject decide
  *      (path LLM_ADJUDICATED); abstain, invalid output, model errors, and (v2) an accept citing no
  *      non-name evidence stay UNRESOLVED.
  *   5. (v2 `acceptRequiresAnyOf`) a PROBABILISTIC or LLM_ADJUDICATED ACCEPTED with none of the
  *      kind's qualifying features present and positive becomes UNRESOLVED
  *      (`accept-lacks-qualifying-evidence`).
  *   6. (v2 `identityAmbiguityGuard`) a side with several values in one person-identity namespace
  *      (asserted DBLP values counted only as resolved DBLP person keys), or an asserted-identifier
  *      disagreement, turns an exact-ID ACCEPTED into CONFLICT and any other ACCEPTED into
  *      UNRESOLVED. 1b. (v3 `duplicateSourceRecord`, works) record keys disagree while a
  *      non-record-key identifier agrees and title, year, and authors corroborate: ACCEPTED
  *      (EXACT_ID, reason `duplicate-source-record`); without corroboration CONFLICT as above.
  *   7. (v2 `componentConsistency`, resolveAll only) in each component of ACCEPTED edges, the edges
  *      on paths between the members of a violation (CONFLICT pair, pair REJECTED by rule, or hard
  *      non-match constraint) are downgraded to CONFLICT; see enforceComponents.
  *
  * Confidence: exact-ID decisions record `exactIdConfidence`, deterministic decisions
  * `deterministicConfidence`, probabilistic and LLM ACCEPTED the score, REJECTED 1 - score.
  * UNRESOLVED and CONFLICT record 0.0 (no confidence in either merge or split); their score stays
  * in the feature `score.match` and the envelope `score`.
  */
final class Resolver(
    ctx: ErContext,
    policy: MatchPolicy,
    runId: String,
    decidedAt: String,
    adjudicator: Adjudicator
):
  val ScoreFeature: String = "score.match"

  private val MaxListed = 50
  private val MaxViolationCodes = 10
  private val idRules: IdRules = policy.idRules
  private val rules: RulePolicy = policy.rules

  private enum Member:
    case M(ref: MentionRef)
    case W(work: WorkRecord)

  private def member(t: MatchCandidateType, id: String): Option[Member] = t match
    case MatchCandidateType.MentionMention => ctx.mentions.get(id).map(Member.M(_))
    case MatchCandidateType.WorkWork => ctx.works.get(id).map(Member.W(_))

  private def provOf(m: Member): MemberProvenance = m match
    case Member.M(r) =>
      val p = r.mention.provenance
      MemberProvenance(
        r.id,
        p.sourceDataset,
        p.sourceRecordId,
        p.snapshot,
        p.runId,
        r.work.workId,
        Some(r.mention.position)
      )
    case Member.W(w) =>
      val p = w.provenance
      MemberProvenance(
        w.workId,
        p.sourceDataset,
        p.sourceRecordId,
        p.snapshot,
        p.runId,
        w.workId,
        None
      )

  private def sourceOf(m: Member): SourceType = m match
    case Member.M(r) => r.work.source
    case Member.W(w) => w.source

  /** A missing content hash is encoded explicitly, never as an empty default (review minor 13). */
  private def contentHashOf(m: Member): String =
    val h = m match
      case Member.M(r) => r.mention.provenance.contentHash
      case Member.W(w) => w.provenance.contentHash
    h.getOrElse("content-hash-absent")

  /** Identifiers of one member: the authoritative set under the policy's rules, and for mentions
    * the stated/asserted split.
    */
  private final case class MemberIds(authoritative: IdSet, mention: Option[MentionIds]):
    def full: IdSet = mention.fold(authoritative)(_.full)

  private def idsOf(m: Member): MemberIds = m match
    case Member.M(r) =>
      val mi = ExactIdentifiers.mentionIds(r, ctx, idRules)
      MemberIds(mi.authoritative(idRules), Some(mi))
    case Member.W(w) => MemberIds(ExactIdentifiers.ofWork(w, idRules), None)

  private def assertedWire(ids: MemberIds): Vector[String] =
    if idRules.profileIdsAuthoritative then Vector.empty
    else
      ids.mention.toVector.flatMap(_.asserted).map(a => s"${a.namespace.wire}:${a.value}")
        .distinct.sorted

  private def adjRecord(m: Member, ids: MemberIds): AdjRecord =
    val identifiers = ids.authoritative.wireStrings
    m match
      case Member.M(r) =>
        AdjRecord(
          r.id,
          r.work.source.wire,
          r.work.sourceRecordId,
          Some(r.mention.rawName),
          Some(r.mention.position),
          r.work.title,
          r.work.year,
          r.work.venueName,
          r.work.authors.filter(_.position != r.mention.position).map(_.rawName).take(MaxListed),
          r.mention.affiliationNames.take(MaxListed),
          identifiers,
          assertedWire(ids)
        )
      case Member.W(w) =>
        AdjRecord(
          w.workId,
          w.source.wire,
          w.sourceRecordId,
          None,
          None,
          w.title,
          w.year,
          w.venueName,
          w.authors.map(_.rawName).take(MaxListed),
          Vector.empty,
          identifiers
        )

  private val RecordFields: Vector[String] =
    Vector(
      "name",
      "position",
      "workTitle",
      "year",
      "venue",
      "coauthors",
      "affiliations",
      "identifiers"
    ) ++ Option.when(!idRules.profileIdsAuthoritative)("assertedIdentifiers").toVector

  /** Record fields that carry evidence beyond the name or title (accept-citation check, v2). */
  private val NonNameRecordFields: Vector[String] =
    Vector("left", "right").flatMap(s =>
      Vector("coauthors", "affiliations", "identifiers", "assertedIdentifiers").map(f => s"$s.$f")
    )

  private enum Det:
    case Accept(rule: String)
    case Reject(rule: String)
    case Ambiguous(rule: String)

  private def deterministic(l: Member, r: Member, f: Map[String, Double]): Option[Det] =
    val d = policy.deterministic
    (l, r) match
      case (Member.M(a), Member.M(b)) =>
        if a.work.workId == b.work.workId then Some(Det.Reject("det:same-work-distinct-slots"))
        else if !Features.worksLinked(a.work, b.work, idRules) then None
        else
          val na = ErNormalize.name(a.mention.rawName)
          val nb = ErNormalize.name(b.mention.rawName)
          def compatibleOthers(w: WorkRecord, self: Int, n: scholarchain.er.normalize.PersonName) =
            w.authors.count(m =>
              m.position != self &&
                Features.namesCompatible(ErNormalize.name(m.rawName), n, d.givenNameMin)
            )
          val unique = compatibleOthers(b.work, b.mention.position, na) == 0 &&
            compatibleOthers(a.work, a.mention.position, nb) == 0
          val compatible = Features.namesCompatible(na, nb, d.givenNameMin)
          if compatible && unique then Some(Det.Accept("det:linked-work-unique-compatible-name"))
          else if compatible && rules.ambiguousLinkedNameCap then
            Some(Det.Ambiguous("det:linked-work-ambiguous-name"))
          else None
      case (Member.W(a), Member.W(b)) =>
        val ok = f.get(FeatureNames.TitleSimilarity).exists(_ >= d.workTitleMin) &&
          a.year.isDefined && a.year == b.year &&
          f.get(FeatureNames.AuthorsOverlap).exists(_ >= d.workAuthorsOverlapMin) &&
          f.get(FeatureNames.VenueCompatibility).forall(_ >= d.workVenueMin)
        Option.when(ok)(Det.Accept("det:title-year-authors-venue"))
      case _ => None

  private def snapshotLabel(l: MemberProvenance, r: MemberProvenance): String =
    Vector(l.snapshot, r.snapshot).distinct.sorted.mkString("+")

  /** Decides one pair. Candidates are the Hadoop candidates consolidated into it (may be empty).
    */
  def resolve(
      pair: PairKey,
      candidates: Vector[MatchCandidate]
  ): Either[ResolutionError, ErDecision] =
    val candIds = candidates.map(_.candidateId).distinct.sorted
    def fail(reason: String) = Left(ResolutionError(pair.id, candIds, reason))
    if !CanonicalOrder.isCanonical(pair.leftId, pair.rightId) then fail("pair-not-canonical")
    else
      (member(pair.candidateType, pair.leftId), member(pair.candidateType, pair.rightId)) match
        case (None, _) => fail(s"member-not-found:${pair.leftId}")
        case (_, None) => fail(s"member-not-found:${pair.rightId}")
        case (Some(l), Some(r)) => decide(pair, candidates, candIds, l, r)

  private final case class D(
      outcome: MatchOutcome,
      path: MatchPath,
      confidence: Double,
      rules: Vector[String],
      reasons: Vector[String],
      promptVersion: Option[String] = None,
      modelVersion: Option[String] = None,
      relation: Option[ErRelation] = None
  )

  private def decide(
      pair: PairKey,
      candidates: Vector[MatchCandidate],
      candIds: Vector[String],
      l: Member,
      r: Member
  ): Either[ResolutionError, ErDecision] =
    val kind = policy.forKind(pair.candidateType)
    val (idsL, idsR) = (idsOf(l), idsOf(r))
    val cmp: IdComparison = ExactIdentifiers.compare(idsL.authoritative, idsR.authoritative)
    val base: TreeMap[String, Double] = (l, r) match
      case (Member.M(a), Member.M(b)) =>
        Features.researcher(ctx, a, b, idRules, policy.featureParams)
      case (Member.W(a), Member.W(b)) => Features.work(ctx, a, b, idRules)
      case _ => TreeMap.empty
    val reliability = math.min(policy.reliability(sourceOf(l)), policy.reliability(sourceOf(r)))
    val score = Scorer.shrink(Scorer.raw(kind, base), reliability)
    val features = base ++ Features.identifierFeatures(cmp) ++
      Vector(FeatureNames.SourceReliability -> reliability, ScoreFeature -> score)
    val det = deterministic(l, r, base)
    val detAccepts = det.exists {
      case Det.Accept(_) => true
      case _ => false
    }
    val agreeCodes = cmp.authoritativeAgree.map(ns => s"id-agree:${ns.wire}")
    val disagreeCodes = cmp.authoritativeDisagree.map(ns => s"id-disagree:${ns.wire}")
    val sameWork = (l, r) match
      case (Member.M(a), Member.M(b)) => a.work.workId == b.work.workId
      case _ => false
    // v2 versionOfRelation: the arXiv-only agreement shape, and the relation only when the side
    // without a DOI carries positive preprint evidence (review A1).
    val (arxivOnly, relation, preprintCodes): (Boolean, Option[ErRelation], Vector[String]) =
      (l, r) match
        case (Member.W(a), Member.W(b)) if idRules.versionOf =>
          ExactIdentifiers.arxivOnlyAgreement(
            a.workId,
            idsL.authoritative,
            b.workId,
            idsR.authoritative
          ) match
            case None => (false, None, Vector.empty)
            case Some(s) =>
              val pre = if s.noDoiSideId == a.workId then a else b
              val rel = ExactIdentifiers.workRelation(a, idsL.authoritative, b, idsR.authoritative)
                .map { case WorkRelation.VersionOf(p, v) =>
                  ErRelation(RelationType.VersionOf, p, v)
                }
              (true, rel, ExactIdentifiers.preprintEvidence(pre))
        case _ => (false, None, Vector.empty)
    // Identity ambiguity (v2 guard): several values in one person namespace on a side, or an
    // asserted-identifier disagreement.
    val ambiguityCodes: Vector[String] =
      if !rules.identityAmbiguityGuard then Vector.empty
      else
        (idsL.full.multiValuedPersonNamespaces ++ idsR.full.multiValuedPersonNamespaces).distinct
          .map(ns => s"id-multivalued:${ns.wire}") ++
          Option.when(base.contains(FeatureNames.IdAssertedDisagree))("asserted-id-disagree")

    // v3 duplicateSourceRecord: record keys disagree, the DOI agrees (an arXiv-only agreement is
    // not enough: it would merge a preprint with its version of record), and the pair is
    // corroborated by title, year, and authors (thresholds from the policy).
    val duplicateSource: Boolean = rules.duplicateSourceRecord && ((l, r) match
      case (Member.W(a), Member.W(b)) =>
        val d = policy.deterministic
        cmp.hasAgreement && cmp.hasDisagreement &&
        cmp.authoritativeAgree.contains(IdNamespace.Doi) &&
        cmp.authoritativeDisagree.forall(ExactIdentifiers.RecordKeyNamespaces) &&
        base.get(FeatureNames.TitleSimilarity).exists(_ >= d.workTitleMin) &&
        a.year.isDefined && a.year == b.year &&
        base.get(FeatureNames.AuthorsOverlap).exists(_ >= d.workAuthorsOverlapMin)
      case _ => false)

    def llm: D =
      val gate = kind.llmRequiresAnyOf
      val eligible = gate.isEmpty || gate.exists(f => features.get(f).exists(_ > 0.0))
      if !eligible then
        D(
          MatchOutcome.Unresolved,
          MatchPath.Probabilistic,
          0.0,
          Vector("rule:score", "rule:llm-eligibility"),
          Vector("score-in-llm-band", "llm-ineligible-no-non-name-evidence")
        )
      else if ambiguityCodes.nonEmpty then
        D(
          MatchOutcome.Unresolved,
          MatchPath.Probabilistic,
          0.0,
          Vector("rule:score", "rule:identity-guard"),
          ("score-in-llm-band" +: "identity-ambiguous" +: ambiguityCodes)
        )
      else
        val citable = features.keys.toVector.map("features." + _) ++
          Vector("left", "right").flatMap(s => RecordFields.map(f => s"$s.$f"))
        val req = AdjudicationRequest(
          ErVersions.AdjudicationSchema,
          pair.id,
          EntityKind.of(pair.candidateType).wire,
          adjRecord(l, idsL),
          adjRecord(r, idsR),
          features,
          citable,
          Vector(pair.rightId)
        )
        val pv = Some(ErVersions.AdjudicationPrompt)
        val support = gate.map("features." + _) ++ NonNameRecordFields
        adjudicator.adjudicate(req) match
          case AdjudicationOutcome.Decided(resp, mv, cached) =>
            val rs = Vector("rule:score", s"llm:${resp.verdict.wire}") ++
              Option.when(cached)("llm:cache-hit").toVector ++
              resp.citedFields.map(f => s"llm-cited:$f")
            resp.verdict match
              case Verdict.Accept if gate.nonEmpty && !resp.citedFields.exists(support.contains) =>
                D(
                  MatchOutcome.Unresolved,
                  MatchPath.LlmAdjudicated,
                  0.0,
                  rs,
                  Vector("llm-accept-cites-name-only"),
                  pv,
                  Some(mv)
                )
              case Verdict.Accept =>
                D(
                  MatchOutcome.Accepted,
                  MatchPath.LlmAdjudicated,
                  score,
                  rs,
                  Vector("llm-accept"),
                  pv,
                  Some(mv)
                )
              case Verdict.Reject =>
                D(
                  MatchOutcome.Rejected,
                  MatchPath.LlmAdjudicated,
                  1.0 - score,
                  rs,
                  Vector("llm-reject"),
                  pv,
                  Some(mv)
                )
              case Verdict.Abstain =>
                D(
                  MatchOutcome.Unresolved,
                  MatchPath.LlmAdjudicated,
                  0.0,
                  rs,
                  Vector("llm-abstain"),
                  pv,
                  Some(mv)
                )
          case AdjudicationOutcome.Invalid(why, mv) =>
            D(
              MatchOutcome.Unresolved,
              MatchPath.LlmAdjudicated,
              0.0,
              Vector("rule:score", s"llm-invalid:${why.takeWhile(_ != ':')}"),
              Vector("llm-output-invalid"),
              pv,
              Some(mv)
            )
          case AdjudicationOutcome.ModelError(_, mv) =>
            D(
              MatchOutcome.Unresolved,
              MatchPath.LlmAdjudicated,
              0.0,
              Vector("rule:score", "llm:model-error"),
              Vector("llm-model-error"),
              pv,
              Option.when(scholarchain.core.ids.IdSyntax.isVersionToken(mv))(mv)
            )
          case AdjudicationOutcome.BudgetExhausted =>
            D(
              MatchOutcome.Unresolved,
              MatchPath.Probabilistic,
              0.0,
              Vector("rule:score"),
              Vector("score-in-llm-band", "llm-budget-exhausted")
            )
          case AdjudicationOutcome.PromptTooLarge(_) =>
            D(
              MatchOutcome.Unresolved,
              MatchPath.Probabilistic,
              0.0,
              Vector("rule:score"),
              Vector("score-in-llm-band", "llm-prompt-too-large")
            )
          case AdjudicationOutcome.Disabled =>
            D(
              MatchOutcome.Unresolved,
              MatchPath.Probabilistic,
              0.0,
              Vector("rule:score"),
              Vector("score-in-llm-band", "llm-disabled")
            )

    val d0: D =
      if relation.isDefined then
        D(
          MatchOutcome.Rejected,
          MatchPath.ExactId,
          policy.exactIdConfidence,
          Vector("rule:exact-id", "rule:version-of"),
          ("version-of" +: (agreeCodes ++ disagreeCodes)) ++ preprintCodes,
          relation = relation
        )
      else if arxivOnly then
        D(
          MatchOutcome.Unresolved,
          MatchPath.ExactId,
          0.0,
          Vector("rule:exact-id", "rule:version-of"),
          "arxiv-only-agreement" +: (agreeCodes ++ disagreeCodes)
        )
      else if duplicateSource then
        D(
          MatchOutcome.Accepted,
          MatchPath.ExactId,
          policy.exactIdConfidence,
          Vector("rule:exact-id", "rule:duplicate-source-record"),
          "duplicate-source-record" +: (agreeCodes ++ disagreeCodes)
        )
      else if cmp.hasAgreement && cmp.hasDisagreement then
        D(
          MatchOutcome.Conflict,
          MatchPath.ExactId,
          0.0,
          Vector("rule:exact-id"),
          "id-conflict" +: (agreeCodes ++ disagreeCodes)
        )
      else if cmp.hasAgreement then
        D(
          MatchOutcome.Accepted,
          MatchPath.ExactId,
          policy.exactIdConfidence,
          Vector("rule:exact-id"),
          agreeCodes ++ Option.when(sameWork)("same-work-repeated-identifier").toVector
        )
      else if cmp.hasDisagreement then
        val evidenceSame = detAccepts || score >= kind.acceptThreshold
        if evidenceSame then
          D(
            MatchOutcome.Conflict,
            MatchPath.ExactId,
            0.0,
            Vector("rule:exact-id") ++ det.collect { case Det.Accept(rule) => rule }.toVector,
            "id-disagree-vs-evidence" +: disagreeCodes
          )
        else
          D(
            MatchOutcome.Rejected,
            MatchPath.ExactId,
            policy.exactIdConfidence,
            Vector("rule:exact-id"),
            disagreeCodes
          )
      else
        det match
          case Some(Det.Accept(rule)) =>
            D(
              MatchOutcome.Accepted,
              MatchPath.DeterministicBibliographic,
              policy.deterministicConfidence,
              Vector(rule),
              Vector("deterministic-match")
            )
          case Some(Det.Reject(rule)) =>
            D(
              MatchOutcome.Rejected,
              MatchPath.DeterministicBibliographic,
              policy.deterministicConfidence,
              Vector(rule),
              Vector("deterministic-non-match")
            )
          case Some(Det.Ambiguous(rule)) =>
            D(
              MatchOutcome.Unresolved,
              MatchPath.DeterministicBibliographic,
              0.0,
              Vector(rule),
              Vector("ambiguous-linked-name")
            )
          case None =>
            if score >= kind.acceptThreshold then
              D(
                MatchOutcome.Accepted,
                MatchPath.Probabilistic,
                score,
                Vector("rule:score"),
                Vector("score-above-accept")
              )
            else if score < kind.rejectThreshold then
              D(
                MatchOutcome.Rejected,
                MatchPath.Probabilistic,
                1.0 - score,
                Vector("rule:score"),
                Vector("score-below-reject")
              )
            else if !kind.llmBand.contains(score) then
              D(
                MatchOutcome.Unresolved,
                MatchPath.Probabilistic,
                0.0,
                Vector("rule:score"),
                Vector("score-in-unresolved-band")
              )
            else llm

    // v2 accept-evidence rule (review A2): a score or LLM accept needs a qualifying feature.
    val qualifying = kind.acceptRequiresAnyOf
    val dA: D =
      if d0.outcome == MatchOutcome.Accepted &&
        (d0.path == MatchPath.Probabilistic || d0.path == MatchPath.LlmAdjudicated) &&
        qualifying.nonEmpty && !qualifying.exists(f => base.get(f).exists(_ > 0.0))
      then
        d0.copy(
          outcome = MatchOutcome.Unresolved,
          confidence = 0.0,
          rules = d0.rules :+ "rule:accept-evidence",
          reasons = d0.reasons :+ "accept-lacks-qualifying-evidence"
        )
      else d0

    // v2 identity-ambiguity guard: never ACCEPTED while one side's identity is ambiguous.
    val d: D =
      if dA.outcome != MatchOutcome.Accepted || ambiguityCodes.isEmpty then dA
      else
        val to =
          if dA.path == MatchPath.ExactId then MatchOutcome.Conflict else MatchOutcome.Unresolved
        dA.copy(
          outcome = to,
          confidence = 0.0,
          rules = dA.rules :+ "rule:identity-guard",
          reasons = dA.reasons ++ ("identity-ambiguous" +: ambiguityCodes)
        )

    val lp = provOf(l)
    val rp = provOf(r)
    val decided = d.outcome == MatchOutcome.Accepted || d.outcome == MatchOutcome.Rejected
    val inputDigest = ContentHash.of(
      (Vector(
        pair.id,
        policy.policyVersion,
        policy.featureVersion,
        contentHashOf(l),
        contentHashOf(r)
      ) ++
        candidates.flatMap(_.provenance.contentHash).distinct.sorted).mkString("\n")
    )
    val md = MatchDecision(
      sourceId = pair.leftId,
      targetId = Option.when(decided)(pair.rightId),
      candidateIds = Vector(pair.leftId, pair.rightId),
      features = features,
      rulesFired = s"path:${d.path.wire}" +: d.rules,
      decision = d.outcome,
      confidence = d.confidence,
      reasonCodes = d.reasons,
      policyVersion = policy.policyVersion,
      decidedAt = decidedAt,
      provenance = Provenance(
        sourceDataset = SourceType.Scholarchain,
        sourceRecordId = pair.leftId,
        snapshot = snapshotLabel(lp, rp),
        runId = runId,
        schemaVersion = RecordKind.MatchDecision.current,
        policyVersion = Some(policy.policyVersion),
        promptVersion = d.promptVersion,
        modelVersion = d.modelVersion,
        contentHash = Some(inputDigest)
      )
    )
    Validation.validate(md) match
      case Left(es) =>
        Left(ResolutionError(pair.id, candIds, s"invalid-decision:${es.mkString("; ")}"))
      case Right(valid) =>
        Right(
          ErDecision(
            ErVersions.DecisionEnvelope,
            pair.id,
            pair,
            EntityKind.of(pair.candidateType),
            d.path,
            candIds,
            candidates.map(_.blockingFamily).distinct.sorted,
            lp,
            rp,
            Some(score),
            valid,
            d.relation
          )
        )

  /** Decides every pair in canonical pair-ID order (deterministic, including LLM budget use), then
    * applies the component-consistency post-pass when the policy enables it.
    */
  def resolveAll(groups: Vector[(PairKey, Vector[MatchCandidate])]): ResolutionResult =
    val results = groups.sortBy(_._1.id).map((p, cs) => resolve(p, cs))
    val decisions = results.collect { case Right(d) => d }
    val errors = results.collect { case Left(e) => e }
    if !rules.componentConsistency then ResolutionResult(decisions, errors)
    else
      val post = enforceComponents(decisions)
      ResolutionResult(post.decisions, errors ++ post.errors, post.violations, post.downgraded)

  // ------------------------------------------------------------------ component consistency

  private final case class PostPass(
      decisions: Vector[ErDecision],
      errors: Vector[ResolutionError],
      violations: Int,
      downgraded: Int
  )

  /** A violation inside one component: a code and the member vertices whose mutual paths must be
    * cut. For a group constraint the terminals hold members of at least two clusters that must not
    * be merged. In a tree, the union of the paths between members of different clusters equals the
    * smallest subtree connecting all terminals, so all terminals are used.
    */
  private final case class Violation(code: String, terminals: Vector[Int])

  /** Number of clusters of `members`, where members sharing a key are in one cluster. */
  private def clusterCount(members: Vector[Int], keysOf: Int => Iterable[String]): Int =
    val parent = mutable.HashMap.empty[Int, Int]
    def find(x: Int): Int =
      var r = x
      while parent.getOrElse(r, r) != r do r = parent(r)
      var y = x
      while y != r do
        val next = parent.getOrElse(y, y)
        parent(y) = r
        y = next
      r
    val owner = mutable.HashMap.empty[String, Int]
    members.foreach { m =>
      keysOf(m).foreach { k =>
        owner.get(k) match
          case None => owner(k) = m
          case Some(o) =>
            val (a, b) = (find(o), find(m))
            if a < b then parent(b) = a else if b < a then parent(a) = b
      }
    }
    members.map(find).distinct.size

  /** The component-consistency post-pass (finding 4, review A4). For each entity kind it builds the
    * graph of ACCEPTED edges (ComponentGraph) and, per component, finds violations by grouping
    * members:
    *   - `conflict-pair:<pairId>`, `rejected-by-rule:<pairId>`: a decided CONFLICT pair, or a pair
    *     REJECTED on the EXACT_ID or DETERMINISTIC_BIBLIOGRAPHIC path, with both members inside;
    *   - `same-work-slots:<workId>`: author slots of one work record that fall into at least two
    *     clusters of shared authoritative identifiers (repeated slots sharing a stated identifier
    *     form one cluster);
    *   - `id-disagree:<namespace>`: members carrying authoritative values in one namespace that
    *     fall into at least two clusters of shared values (conflicting identifiers never merge).
    *     Clustering is transitive (review-03 N3): members that share a value are one cluster, so a
    *     member carrying two values {X, Y} joins a member with {X} and a member with {Y} into one
    *     cluster, and their pairwise disagreement is not raised here. This is deliberate for works,
    *     where a record with two DOIs is commonly one co-published paper; a decided CONFLICT or
    *     REJECTED pair between the outer members is still a violation of its own. For persons the
    *     identity guard already keeps a multi-valued member out of every ACCEPTED edge;
    *   - `version-of:<arxivId>` (works, v2 `versionOfRelation`, review-03 R2): a preprint member
    *     (no DOI, positive preprint evidence) and a DOI member that share that arXiv ID AND meet
    *     the pairwise version-of preconditions (ExactIdentifiers.workRelation: arXiv is their only
    *     authoritative agreement and any disagreement is between record keys). One violation per
    *     such pair.
    * Each violation downgrades exactly the ACCEPTED edges that lie on some path between its members
    * (the blocks on the block-vertex-tree path), to CONFLICT with `component-conflict` and
    * `component-violation:<code>` (at most `MaxViolationCodes`, then a count). Every other edge
    * stays ACCEPTED, and component size plays no role. Deterministic: vertices, edges, violations,
    * and codes are processed in sorted order.
    *
    * Cost (review-03 R3): building the graph is O(V + E) plus sorting; finding violations is linear
    * in the decisions, the members, and their identifiers, except version-of, which is O(preprints
    * x DOI members) per shared arXiv ID (a handful of records in practice). Marking one violation
    * with terminals t0..tk is O(sum of the tree paths t0-ti) plus O(m log m) for the m edges it
    * marks (per-block edge lists, ComponentGraph.edgesIn); for a two-member violation the tree path
    * is no longer than twice the marked blocks, so its cost is proportional to the edges it marks.
    * No step scans all edges per violation.
    */
  private def enforceComponents(ds: Vector[ErDecision]): PostPass =
    val codesByPair = mutable.HashMap.empty[String, Vector[String]]
    var violationCount = 0
    MatchCandidateType.values.toVector.sortBy(_.wire).foreach { t =>
      val edges = ds.filter(d =>
        d.pair.candidateType == t && d.decision.decision == MatchOutcome.Accepted
      ).sortBy(_.pairId)
      if edges.nonEmpty then
        val g = ComponentGraph(edges.map(d => (d.pairId, d.pair.leftId, d.pair.rightId)))
        val members: Vector[Option[(Member, MemberIds)]] =
          g.vertices.map(id => member(t, id).map(m => (m, idsOf(m))))
        def ids(i: Int): IdSet = members(i).fold(IdSet(Map.empty))(_._2.authoritative)
        // v3: per vertex, the keys of the decided duplicate-source-record ACCEPTED edges on it.
        val dupKeys: Map[Int, Vector[String]] =
          if !rules.duplicateSourceRecord then Map.empty
          else
            edges.filter(_.decision.reasonCodes.contains("duplicate-source-record")).flatMap { d =>
              Vector(d.pair.leftId, d.pair.rightId).flatMap(g.indexOf).map(_ -> s"dup:${d.pairId}")
            }.groupMap(_._1)(_._2)
        val decided: Vector[Violation] = ds.filter(d =>
          d.pair.candidateType == t && (d.decision.decision == MatchOutcome.Conflict ||
            (d.decision.decision == MatchOutcome.Rejected &&
              (d.matchPath == MatchPath.ExactId ||
                d.matchPath == MatchPath.DeterministicBibliographic)))
        ).sortBy(_.pairId).flatMap { d =>
          for
            u <- g.indexOf(d.pair.leftId)
            v <- g.indexOf(d.pair.rightId)
            if g.componentOf(u) == g.componentOf(v)
          yield
            val what =
              if d.decision.decision == MatchOutcome.Conflict then "conflict-pair"
              else "rejected-by-rule"
            Violation(s"$what:${d.pairId}", Vector(u, v))
        }
        val grouped: Vector[Violation] = g.components.flatMap { comp =>
          val sameWork = comp.groupBy(i =>
            members(i).collect { case (Member.M(r), _) => r.work.workId }
          ).toVector.collect { case (Some(w), ms) if ms.size > 1 => w -> ms }.sortBy(_._1)
            .flatMap { (w, ms) =>
              Option.when(clusterCount(ms, i => ids(i).wireStrings) > 1)(
                Violation(s"same-work-slots:$w", ms)
              )
            }
          val idDisagree = IdNamespace.values.toVector.filter(_.authoritative).flatMap { ns =>
            val ms = comp.filter(i => ids(i).get(ns).nonEmpty)
            // v3: record-key namespaces do not disagree when every member carrying one shares a
            // DOI and the members are connected through decided duplicate-source-record ACCEPTED
            // pairs (title, year, and author corroboration was computed for those pairs) or share
            // a record-key value. A shared DOI alone, with no decided pair, is not corroboration.
            val duplicateSources = rules.duplicateSourceRecord &&
              ExactIdentifiers.RecordKeyNamespaces(ns) && ms.nonEmpty &&
              ms.map(i => ids(i).get(IdNamespace.Doi)).reduce(_ intersect _).nonEmpty &&
              clusterCount(ms, i => ids(i).get(ns) ++ dupKeys.getOrElse(i, Vector.empty)) == 1
            Option.when(
              ms.size > 1 && !duplicateSources && clusterCount(ms, i => ids(i).get(ns)) > 1
            )(
              Violation(s"id-disagree:${ns.wire}", ms)
            )
          }
          // Review-03 R2: one violation per (preprint, DOI-side) member pair that satisfies the
          // pairwise version-of preconditions (ExactIdentifiers.workRelation: arXiv is their only
          // authoritative agreement, any disagreement is between record keys, and the side
          // without a DOI carries preprint evidence). Sharing an arXiv ID alone is not enough: a
          // pair that also agrees in another namespace (for example a DBLP CoRR key) is the same
          // work by exact identifiers.
          val versionOf =
            if !idRules.versionOf then Vector.empty
            else
              val works = comp.flatMap(i =>
                members(i).collect { case (Member.W(w), mi) => (i, w, mi.authoritative) }
              )
              val byArxiv = works.flatMap(x => x._3.get(IdNamespace.Arxiv).map(_ -> x))
                .groupMap(_._1)(_._2)
              byArxiv.keys.toVector.sorted.flatMap { ax =>
                val sharing = byArxiv(ax)
                val withDoi = sharing.filter(_._3.get(IdNamespace.Doi).nonEmpty)
                val preprints = sharing.filter((_, w, a) =>
                  a.get(IdNamespace.Doi).isEmpty && ExactIdentifiers.preprintEvidence(w).nonEmpty
                )
                for
                  (pi, pw, pa) <- preprints
                  (si, sw, sa) <- withDoi
                  if ExactIdentifiers.workRelation(pw, pa, sw, sa).nonEmpty
                yield Violation(s"version-of:$ax", Vector(pi, si).sorted)
              }
          sameWork ++ idDisagree ++ versionOf
        }
        (decided ++ grouped).foreach { v =>
          violationCount += 1
          g.edgesIn(g.blocksConnecting(v.terminals)).foreach { e =>
            val id = g.edgeId(e)
            codesByPair(id) = codesByPair.getOrElse(id, Vector.empty) :+ v.code
          }
        }
    }
    val errors = Vector.newBuilder[ResolutionError]
    var downgraded = 0
    val out = ds.map { d =>
      codesByPair.get(d.pairId) match
        case Some(raw) if d.decision.decision == MatchOutcome.Accepted =>
          val vs = raw.distinct.sorted
          val codes = Vector("component-conflict") ++
            vs.take(MaxViolationCodes).map("component-violation:" + _) ++
            Option.when(vs.size > MaxViolationCodes)(s"component-violations:${vs.size}").toVector
          val md = d.decision.copy(
            decision = MatchOutcome.Conflict,
            targetId = None,
            confidence = 0.0,
            reasonCodes = d.decision.reasonCodes ++ codes,
            rulesFired = d.decision.rulesFired :+ "rule:component-consistency"
          )
          Validation.validate(md) match
            case Right(v) =>
              downgraded += 1
              d.copy(decision = v)
            case Left(es) =>
              errors += ResolutionError(
                d.pairId,
                d.candidateIds,
                s"invalid-decision:${es.mkString("; ")}"
              )
              d
        case _ => d
    }
    val errs = errors.result()
    val failed = errs.map(_.pairId).toSet
    PostPass(out.filterNot(d => failed(d.pairId)), errs, violationCount, downgraded)

object Resolver:
  /** Validates candidates (core validator) and consolidates them by canonical pair. */
  def consolidate(
      candidates: Vector[MatchCandidate]
  ): (Vector[(PairKey, Vector[MatchCandidate])], Vector[ResolutionError]) =
    val (bad, good) = candidates.partitionMap(c =>
      Validation.validate(c) match
        case Left(es) =>
          Left(ResolutionError(
            "",
            Vector(Option(c.candidateId).getOrElse("?")),
            s"invalid-candidate:${es.mkString("; ")}"
          ))
        case Right(v) => Right(v)
    )
    val groups = good.groupBy(c => PairKey(c.candidateType, c.leftId, c.rightId)).toVector
      .map((k, cs) => k -> cs.sortBy(_.candidateId))
      .sortBy(_._1.id)
    (groups, bad)
