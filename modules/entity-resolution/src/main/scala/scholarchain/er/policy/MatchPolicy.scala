package scholarchain.er.policy

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.util.Try
import scala.util.control.NonFatal

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.config.MatchSettings
import scholarchain.core.ids.IdSyntax
import scholarchain.core.model.{MatchCandidateType, SourceType}
import scholarchain.er.ErVersions
import scholarchain.er.features.{FeatureNames, FeatureParams}
import scholarchain.er.ids.IdRules
import scholarchain.er.normalize.ErNormalize

/** Half-open score band `[low, high)`. An empty band (`low == high`) disables it. */
@allowUnknownKeys(false)
final case class Band(low: Double, high: Double) derives ReadWriter:
  def contains(x: Double): Boolean = x >= low && x < high

/** Scoring policy for one entity kind (researcher or work).
  *
  * Three separate thresholds define the outcomes of the probabilistic path:
  *   - score >= `acceptThreshold`: ACCEPTED;
  *   - score < `rejectThreshold`: REJECTED;
  *   - otherwise UNRESOLVED. Only scores inside `llmBand` (a sub-band of the unresolved band) may
  *     be sent to LLM adjudication.
  *
  * `bias` and `weights` define a logistic score over the present features (FeatureNames).
  *
  * `llmRequiresAnyOf` (er-policy-v2 eligibility gate, finding 2): a pair in the LLM band is sent to
  * the adjudicator only when at least one of these features is present and positive, i.e. there is
  * evidence beyond the name (researcher) or title (work). Otherwise it stays UNRESOLVED without a
  * call. An LLM accept must also cite one of these features or a non-name record field. Empty (the
  * v1 default) disables the gate.
  *
  * `acceptRequiresAnyOf` (er-policy-v2 accept-evidence rule, review A2): a PROBABILISTIC or
  * LLM_ADJUDICATED ACCEPTED needs at least one of these features present and positive. They are the
  * features that carry evidence about the entity itself, independent of its label: not a name
  * (researcher) or title (work) feature, not weak context (work title, year, venue), and not a
  * profile-asserted identifier. Without one, the pair stays UNRESOLVED
  * (`accept-lacks-qualifying-evidence`). Record-stated identifiers decide on the EXACT_ID path
  * before scoring, so they do not appear here. Empty (the v1 default) disables the rule.
  *
  * In er-policy-v2 (repair-04, human decision 1) neither list contains
  * `affiliation.name_similarity`: a printed-name overlap cannot tell a shared institution from a
  * shared location, discipline, or qualifier token, so it is score-only evidence. The only
  * affiliation feature that qualifies an accept or LLM eligibility is `affiliation.id_overlap`.
  */
@allowUnknownKeys(false)
final case class KindPolicy(
    acceptThreshold: Double,
    rejectThreshold: Double,
    llmBand: Band,
    bias: Double,
    weights: Map[String, Double],
    llmRequiresAnyOf: Vector[String] = Vector.empty,
    acceptRequiresAnyOf: Vector[String] = Vector.empty
) derives ReadWriter:
  def unresolvedBand: Band = Band(rejectThreshold, acceptThreshold)

/** Rule switches introduced by er-policy-v2. Every default is the er-policy-v1 behavior, so the
  * frozen v1 file (which has no `rules` key) runs exactly as before.
  *
  * @param profileIdsAsFeatures
  *   identifiers present only through a source author profile are features (`id.asserted.*`), never
  *   authoritative; only record-stated identifiers can decide EXACT_ID (v2 features)
  * @param versionOfRelation
  *   works that agree only on arXiv, where exactly one side carries a DOI: when the side without a
  *   DOI carries positive preprint evidence (ExactIdentifiers.preprintEvidence) they are a preprint
  *   and its version of record, REJECTED as the same work with the typed relation VERSION_OF;
  *   without that evidence they are UNRESOLVED (`arxiv-only-agreement`), no relation (review A1).
  *   Never ACCEPTED and never CONFLICT on identifiers alone
  * @param ambiguousLinkedNameCap
  *   mentions on linked works whose compatible name is not unique on the other record are
  *   UNRESOLVED (`ambiguous-linked-name`); no score or LLM accept applies (finding 1)
  * @param identityAmbiguityGuard
  *   more than one distinct value in a person-identity namespace on one side, or an asserted
  *   identifier disagreement, prevents ACCEPTED: an exact-ID accept becomes CONFLICT, any other
  *   accept UNRESOLVED (finding 3)
  * @param componentConsistency
  *   after pairwise decisions, in each component of ACCEPTED edges, every violation (a CONFLICT
  *   pair, a pair REJECTED by rule, or a hard non-match constraint between members) has the
  *   ACCEPTED edges that lie on some path between its members downgraded to CONFLICT; other edges
  *   stay ACCEPTED (finding 4, review A4). No size limit: a large consistent component is never
  *   downgraded
  * @param assertedDblpRequiresKey
  *   a profile-asserted DBLP value is a person identifier only when it resolves to one DBLP person
  *   key (review A3)
  * @param duplicateSourceRecord
  *   er-policy-v3: record-key namespaces (DBLP key, OpenAlex work, S2 paper) are non-authoritative
  *   for disagreement when a non-record-key authoritative identifier (DOI) agrees AND the pair is
  *   corroborated (title similarity >= `deterministic.workTitleMin`, equal years, author overlap >=
  *   `deterministic.workAuthorsOverlapMin`): two source records of one work, ACCEPTED on the
  *   EXACT_ID path with the reason `duplicate-source-record`. Without corroboration the pair stays
  *   CONFLICT. A disagreement in any other namespace (a different DOI, arXiv) stays CONFLICT. The
  *   component-consistency post-pass applies the same exemption
  */
@allowUnknownKeys(false)
final case class RulePolicy(
    profileIdsAsFeatures: Boolean = false,
    versionOfRelation: Boolean = false,
    ambiguousLinkedNameCap: Boolean = false,
    identityAmbiguityGuard: Boolean = false,
    componentConsistency: Boolean = false,
    assertedDblpRequiresKey: Boolean = false,
    duplicateSourceRecord: Boolean = false
) derives ReadWriter

/** Parameters of the deterministic bibliographic rules (see Resolver). */
@allowUnknownKeys(false)
final case class DeterministicPolicy(
    givenNameMin: Double,
    workTitleMin: Double,
    workVenueMin: Double,
    workAuthorsOverlapMin: Double
) derives ReadWriter

/** Bounds on LLM adjudication. */
@allowUnknownKeys(false)
final case class LlmPolicy(
    enabled: Boolean,
    maxCallsPerRun: Int,
    maxPromptChars: Int,
    maxResponseChars: Int
) derives ReadWriter

/** The versioned match policy. It is data loaded from a policy file, never literals in logic, and
  * every change to any value is a new `policyVersion` (and a new file).
  *
  * @param exactIdConfidence
  *   confidence recorded for an exact-identifier ACCEPTED or REJECTED decision
  * @param deterministicConfidence
  *   confidence recorded for a deterministic bibliographic decision
  * @param sourceReliability
  *   per source dataset (SourceType wire), in (0, 1]. The probabilistic score is shrunk toward 0.5
  *   by the lower reliability of the two sides: `0.5 + (p - 0.5) * r`.
  * @param featureParams
  *   feature-definition parameters kept as policy data (FeatureParams), for example the generic
  *   affiliation words of er-features-v2 (review-03 R1). Absent in er-policy-v1 (the default is the
  *   er-features-v1 definition); required and non-empty for er-features-v2.
  */
@allowUnknownKeys(false)
final case class MatchPolicy(
    policyVersion: String,
    featureVersion: String,
    normalizerVersion: String,
    researcher: KindPolicy,
    work: KindPolicy,
    exactIdConfidence: Double,
    deterministicConfidence: Double,
    sourceReliability: Map[String, Double],
    deterministic: DeterministicPolicy,
    llm: LlmPolicy,
    rules: RulePolicy = RulePolicy(),
    featureParams: FeatureParams = FeatureParams()
) derives ReadWriter:
  def forKind(t: MatchCandidateType): KindPolicy = t match
    case MatchCandidateType.MentionMention => researcher
    case MatchCandidateType.WorkWork => work

  def reliability(s: SourceType): Double = sourceReliability(s.wire)

  /** Identifier rules implied by this policy's normalizer and rule switches. */
  def idRules: IdRules =
    IdRules(
      arxivDoiAsArxiv = normalizerVersion == ErVersions.Normalizer,
      profileIdsAuthoritative = !rules.profileIdsAsFeatures,
      versionOf = rules.versionOfRelation,
      assertedDblpRequiresKey = rules.assertedDblpRequiresKey
    )

object MatchPolicy:
  /** Classpath directory of the shipped policy files. */
  val ResourceDir: String = "scholarchain/entity-resolution/policy"

  /** Upper bounds that a policy file may not exceed (scale guard, not tuning). */
  val MaxLlmCallsPerRun: Int = 10000
  val MaxPromptChars: Int = 100000
  val MaxResponseChars: Int = 20000

  private def unit(x: Double) = !x.isNaN && x >= 0.0 && x <= 1.0

  private def kindErrors(name: String, k: KindPolicy, allowed: Vector[String]): Vector[String] =
    val e = Vector.newBuilder[String]
    if !unit(k.acceptThreshold) then e += s"$name.acceptThreshold must be in [0, 1]"
    if !unit(k.rejectThreshold) then e += s"$name.rejectThreshold must be in [0, 1]"
    if !(k.rejectThreshold < k.acceptThreshold) then
      e += s"$name: rejectThreshold must be below acceptThreshold"
    if !(k.llmBand.low <= k.llmBand.high) then e += s"$name.llmBand: low exceeds high"
    if k.llmBand.low < k.rejectThreshold || k.llmBand.high > k.acceptThreshold then
      e += s"$name.llmBand must lie inside the unresolved band [reject, accept)"
    if k.bias.isNaN || k.bias.isInfinite then e += s"$name.bias must be finite"
    k.weights.toVector.sortBy(_._1).foreach { (f, w) =>
      if !allowed.contains(f) then e += s"$name.weights: unknown feature '$f'"
      if w.isNaN || w.isInfinite then e += s"$name.weights.$f must be finite"
    }
    k.llmRequiresAnyOf.foreach { f =>
      if !allowed.contains(f) then e += s"$name.llmRequiresAnyOf: unknown feature '$f'"
    }
    k.acceptRequiresAnyOf.foreach { f =>
      if !allowed.contains(f) then e += s"$name.acceptRequiresAnyOf: unknown feature '$f'"
    }
    e.result()

  /** er-features-v2 generic affiliation words: required, each one normalized token
    * (`ErNormalize.text` of itself, no space), sorted and distinct so the list reads and diffs
    * deterministically.
    */
  private def stopWordErrors(ws: Vector[String]): Vector[String] =
    val n = "featureParams.affiliationStopWords"
    val e = Vector.newBuilder[String]
    if ws.isEmpty then e += s"$n must be non-empty for er-features-v2"
    ws.foreach { w =>
      if w.isEmpty || w != ErNormalize.text(w) || w.contains(' ') then
        e += s"$n: '$w' is not one normalized token"
    }
    if ws != ws.distinct.sorted then e += s"$n must be sorted and distinct"
    e.result()

  /** Feature and normalizer versions this code executes, as (features, normalizer) pairs. */
  val SupportedGenerations: Vector[(String, String)] = Vector(
    ErVersions.FeaturesV1 -> ErVersions.NormalizerV1,
    ErVersions.Features -> ErVersions.Normalizer
  )

  /** Every problem with a policy, or empty when it is valid for this code version. */
  def errors(p: MatchPolicy): Vector[String] =
    val e = Vector.newBuilder[String]
    if !IdSyntax.isVersionToken(p.policyVersion) then
      e += s"malformed policyVersion '${p.policyVersion}'"
    val v1 = p.featureVersion == ErVersions.FeaturesV1
    if !SupportedGenerations.contains(p.featureVersion -> p.normalizerVersion) then
      e += s"featureVersion '${p.featureVersion}' with normalizerVersion " +
        s"'${p.normalizerVersion}' is not executable by this code (supported: " +
        SupportedGenerations.map((f, n) => s"$f+$n").mkString(", ") + ")"
    if v1 then
      if p.rules != RulePolicy() then e += "rules: er-features-v1 policies take no v2 rule switch"
      if p.researcher.llmRequiresAnyOf.nonEmpty || p.work.llmRequiresAnyOf.nonEmpty then
        e += "llmRequiresAnyOf: er-features-v1 policies have no LLM eligibility gate"
      if p.researcher.acceptRequiresAnyOf.nonEmpty || p.work.acceptRequiresAnyOf.nonEmpty then
        e += "acceptRequiresAnyOf: er-features-v1 policies have no accept-evidence rule"
      if p.featureParams != FeatureParams() then
        e += "featureParams: er-features-v1 policies take no feature parameters"
      e ++= kindErrors("researcher", p.researcher, FeatureNames.ResearcherV1)
    else
      if !p.rules.profileIdsAsFeatures then
        e += "rules.profileIdsAsFeatures must be true for er-features-v2"
      e ++= stopWordErrors(p.featureParams.affiliationStopWords)
      e ++= kindErrors("researcher", p.researcher, FeatureNames.Researcher)
    e ++= kindErrors("work", p.work, FeatureNames.Work)
    if !unit(p.exactIdConfidence) then e += "exactIdConfidence must be in [0, 1]"
    if !unit(p.deterministicConfidence) then e += "deterministicConfidence must be in [0, 1]"
    SourceType.values.foreach { s =>
      p.sourceReliability.get(s.wire) match
        case None => e += s"sourceReliability: missing '${s.wire}'"
        case Some(r) if r.isNaN || r <= 0.0 || r > 1.0 =>
          e += s"sourceReliability.${s.wire} must be in (0, 1]"
        case _ => ()
    }
    p.sourceReliability.keySet.diff(SourceType.values.map(_.wire).toSet).toVector.sorted
      .foreach(k => e += s"sourceReliability: unknown source '$k'")
    val d = p.deterministic
    Vector(
      "givenNameMin" -> d.givenNameMin,
      "workTitleMin" -> d.workTitleMin,
      "workVenueMin" -> d.workVenueMin,
      "workAuthorsOverlapMin" -> d.workAuthorsOverlapMin
    ).foreach((n, v) => if !unit(v) then e += s"deterministic.$n must be in [0, 1]")
    val l = p.llm
    if l.maxCallsPerRun < 0 || l.maxCallsPerRun > MaxLlmCallsPerRun then
      e += s"llm.maxCallsPerRun must be in [0, $MaxLlmCallsPerRun]"
    if l.maxPromptChars <= 0 || l.maxPromptChars > MaxPromptChars then
      e += s"llm.maxPromptChars must be in [1, $MaxPromptChars]"
    if l.maxResponseChars <= 0 || l.maxResponseChars > MaxResponseChars then
      e += s"llm.maxResponseChars must be in [1, $MaxResponseChars]"
    e.result()

  /** Strict decode (unknown keys are errors) followed by validation. */
  def fromJson(text: String): Either[Vector[String], MatchPolicy] =
    Try(upickle.default.read[MatchPolicy](text)).toEither.left
      .map(t => Vector(s"policy decode error (${t.getClass.getSimpleName})"))
      .flatMap(p =>
        errors(p) match
          case Vector() => Right(p)
          case es => Left(es)
      )

  def fromFile(path: Path): Either[Vector[String], MatchPolicy] =
    try fromJson(new String(Files.readAllBytes(path), UTF_8))
    catch case NonFatal(t) => Left(Vector("cannot read policy file"))

  /** Loads `<ResourceDir>/<version>.json` from the classpath. */
  def fromResource(version: String): Either[Vector[String], MatchPolicy] =
    if !IdSyntax.isVersionToken(version) then Left(Vector("malformed policy version"))
    else
      val name = s"$ResourceDir/$version.json"
      Option(getClass.getClassLoader.getResourceAsStream(name)) match
        case None => Left(Vector("policy resource not found for the requested version"))
        case Some(in) =>
          try
            fromJson(new String(in.readAllBytes(), UTF_8)).flatMap(p =>
              Either.cond(
                p.policyVersion == version,
                p,
                Vector("policy resource declares a different version than requested")
              )
            )
          finally in.close()

  /** The deployment configuration (core contract `match.policy_version`) must name this policy. The
    * core contract's single accept/reject pair cannot express per-kind thresholds and the LLM band,
    * so thresholds come from the policy file; only the version is cross-checked.
    */
  def checkAgainst(p: MatchPolicy, settings: MatchSettings): Either[String, MatchPolicy] =
    Either.cond(
      settings.policyVersion == p.policyVersion,
      p,
      s"configured match.policy_version '${settings.policyVersion}' differs from policy " +
        s"'${p.policyVersion}'"
    )
