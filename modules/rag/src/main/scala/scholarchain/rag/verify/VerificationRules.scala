package scholarchain.rag.verify

import scholarchain.core.model.{VerificationCounts, VerificationStatus}
import scholarchain.rag.answer.SynthClaim
import scholarchain.rag.json.SchemaCheck

/** How serious a finding is. The status of a claim is decided by its most serious finding. */
enum Severity(val rank: Int):
  /** The claim contradicts the evidence (a wrong value, window, version or path): CONFLICTING. */
  case Conflict extends Severity(0)

  /** The evidence does not support the claim: UNSUPPORTED. */
  case Unsupported extends Severity(1)

  /** The core of the claim stands, a detail is weaker than stated: PARTIALLY_SUPPORTED. */
  case Partial extends Severity(2)

  /** A note on a claim that stands (a derived figure, a context-only item); no effect on status. */
  case Info extends Severity(3)

/** One rule of the claim verifier: its code, the severity of a violation, and what it checks. */
final case class Rule(code: String, severity: Severity, description: String)

/** One finding on one claim. `detail` is cut and escaped (it can hold model text). */
final case class Finding(code: String, severity: Severity, detail: String)

/** The verification rules, in one table (Phase 9 report "verification rules"). A finding gets its
  * severity from here, except where a rule says it depends on context (FABRICATED_EVIDENCE_ID).
  *
  * Status of a claim = the most serious severity among its findings: any Conflict gives
  * CONFLICTING, else any Unsupported gives UNSUPPORTED, else any Partial gives PARTIALLY_SUPPORTED,
  * else VERIFIED.
  */
object VerificationRules:
  import Severity.*

  val All: Vector[Rule] = Vector(
    Rule("NO_EVIDENCE_CITED", Unsupported, "a claim other than a LIMITATION cites no evidence ID"),
    Rule(
      "FABRICATED_EVIDENCE_ID",
      Unsupported,
      "a cited ID is not in the bundle shown to the model; Unsupported when no cited ID exists, Partial when the remaining cited evidence carries the claim"
    ),
    Rule("EVIDENCE_TEXT_TAMPERED", Unsupported, "an evidence item's text does not match its hash"),
    Rule(
      "SEMANTIC_ONLY_SUPPORT",
      Unsupported,
      "a metric, edge or path claim cites only semantic context (vector hits, profiles, chunks); semantic text never supports it (Phase 8 D-04 Q2)"
    ),
    Rule(
      "EVIDENCE_TYPE_MISFIT",
      Unsupported,
      "the cited graph evidence is of a type that cannot support the claim (for example COMMUNITY evidence for a k-core or bridge claim, Phase 8 n2)"
    ),
    Rule(
      "NO_FITTING_EVIDENCE",
      Unsupported,
      "no cited item states the measure, edge, path or identity the claim declares"
    ),
    Rule("NOT_COMPUTED", Unsupported, "the stored value was not computed for this run"),
    Rule(
      "MISSING_DECLARATION",
      Unsupported,
      "a numeric, path, community, bridge or k-core claim lacks its metric, value, window, researcher IDs or path nodes (Phase 8 m2)"
    ),
    Rule(
      "DECLARATION_INCONSISTENT",
      Unsupported,
      "the declared metric does not fit the claim type, or a slot is filled that the claim type does not use"
    ),
    Rule(
      "RESEARCHER_NOT_IN_EVIDENCE",
      Unsupported,
      "a declared researcher ID or path node is not in the cited evidence"
    ),
    Rule(
      "WINDOW_MISMATCH",
      Conflict,
      "the evidence is about the declared metric and researcher, but in another window"
    ),
    Rule(
      "VALUE_MISMATCH",
      Conflict,
      "the declared value differs from the stored value (integers exact; decimals equal to the stored value at the fixed per-metric precision of ValueCompare)"
    ),
    Rule(
      "METRIC_VERSION_MISMATCH",
      Conflict,
      "the declared metric version differs from the evidence's"
    ),
    Rule(
      "METRIC_VERSIONS_DISAGREE",
      Conflict,
      "the cited items for one measure carry different metric versions"
    ),
    Rule("METRIC_VERSION_MISSING", Unsupported, "a METRIC item carries no metric version"),
    Rule(
      "RANK_ORDER_MISMATCH",
      Conflict,
      "the declared researcher order is not the stored rank order"
    ),
    Rule(
      "PATH_CLAIM_ON_SEARCH_BOUNDS",
      Unsupported,
      "a PATH claim cites only a path-search-bounds item (pathFound false)"
    ),
    Rule(
      "PATH_MISMATCH",
      Conflict,
      "the declared hop list differs from the stored path (hops in another order, or other hops)"
    ),
    Rule(
      "PATH_ENDPOINTS_NOT_IN_EVIDENCE",
      Unsupported,
      "the declared path or search endpoints are not those of the cited item"
    ),
    Rule(
      "SHORTEST_NOT_GUARANTEED",
      Partial,
      "the claim declares the path shortest but the stored path does not guarantee it"
    ),
    Rule(
      "NO_PATH_EVIDENCE_MISSING",
      Unsupported,
      "a no-path claim cites no path-search-bounds item"
    ),
    Rule(
      "NO_PATH_CLAIM_ON_FOUND_PATH",
      Unsupported,
      "a no-path claim cites a found path"
    ),
    Rule(
      "NO_PATH_NOT_PROVEN",
      Unsupported,
      "NO_PATH_EXISTS cites a search that only ran within bounds; only searchOutcome NO_PATH_EXISTS_IN_WINDOW proves it"
    ),
    Rule(
      "IDENTITY_NOT_RESOLVED",
      Unsupported,
      "an identity claim rests on a candidate that the resolver did not resolve"
    ),
    Rule(
      "IDENTITY_CERTAINTY_OVERCLAIM",
      Unsupported,
      "an IDENTITY claim about a low-confidence identity (a lone single-mention researcher resolved with identityConfidence LOW) declares the stance CERTAIN; the claim is refused (decision D-03 item 3)"
    ),
    Rule(
      "IDENTITY_LOW_CONFIDENCE",
      Partial,
      "an IDENTITY claim rests on a low-confidence identity (a lone single-mention researcher); the claim is weakened and labelled, and the answer states the confidence in a sentence composed by code (decision D-03 item 3)"
    ),
    Rule(
      "TEMPORAL_NEEDS_TWO_WINDOWS",
      Unsupported,
      "a TEMPORAL claim must cite stored values of one researcher and one metric in exactly two windows"
    ),
    Rule(
      "RANK_POSITION_MISMATCH",
      Conflict,
      "a declared rank position is not the stored position of that researcher in the cited ranking"
    ),
    Rule(
      "HOP_COUNT_MISMATCH",
      Conflict,
      "the declared hop count differs from the stored hop count of the path"
    ),
    Rule(
      "JOINT_COUNT_MISMATCH",
      Conflict,
      "the declared joint publication count differs from the stored count of the coauthor edge"
    ),
    Rule(
      "LIMITATION_NOT_IN_EVIDENCE",
      Unsupported,
      "a LIMITATION code is not backed by the bundle: a value not computed or a search that hit its bounds without the item that holds it; WINDOW_NOT_SERVED without a window the run does not serve; EVIDENCE_INCOMPLETE without a recorded cut or incompleteness; CONTEXT_NOT_FACT without a cited semantic item"
    ),
    Rule(
      "LIMITATION_WINDOW_NOT_IN_EVIDENCE",
      Unsupported,
      "a LIMITATION declares a window that no evidence item of the bundle is about"
    ),
    Rule(
      "METRIC_GUARD_REJECTED",
      Unsupported,
      "a declared metric has no graph or metric evidence among the cited items (MetricGuard, a class check on the declared metric)"
    ),
    Rule(
      "CONTEXT_NEEDS_SEMANTIC_EVIDENCE",
      Unsupported,
      "a CONTEXT claim cites no semantic context item"
    ),
    Rule(
      "CONTEXT_IS_DESCRIPTIVE",
      Partial,
      "a CONTEXT claim rests on descriptive retrieved text, which is not a stored fact"
    ),
    Rule(
      "DERIVED_DIFFERENCE",
      Info,
      "a TEMPORAL value is arithmetic on two stored values, not a stored metric"
    ),
    Rule(
      "SEMANTIC_EVIDENCE_NOT_COUNTED",
      Info,
      "semantic items cited next to graph evidence support nothing numeric"
    )
  )

  private val byCode: Map[String, Rule] = All.map(r => r.code -> r).toMap

  def rule(code: String): Option[Rule] = byCode.get(code)

  /** A finding for `code` with the table's severity, or `severity` when a rule depends on context.
    * An unknown code is a programming error.
    */
  def finding(code: String, detail: String, severity: Option[Severity] = None): Finding =
    val r = byCode.getOrElse(code, throw new IllegalArgumentException(s"unknown rule $code"))
    Finding(code, severity.getOrElse(r.severity), SchemaCheck.show(detail, 160))

  /** The status a set of findings gives. */
  def statusOf(findings: Vector[Finding]): VerificationStatus =
    val worst = findings.map(_.severity.rank).minOption
    worst match
      case Some(0) => VerificationStatus.Conflicting
      case Some(1) => VerificationStatus.Unsupported
      case Some(2) => VerificationStatus.PartiallySupported
      case _ => VerificationStatus.Verified
end VerificationRules

/** The stored value of a claim as the display shows it (decision D-06): `text` is formatted by code
  * from the stored evidence at the fixed precision of [[ValueCompare]], never the model's spelling.
  * `key` is the stored attribute that matched the declared value when a metric has two (for example
  * `componentId` or `componentSize`), so the display can say which one it states.
  */
final case class ShownValue(text: String, key: Option[String] = None)

/** The result for one claim.
  *
  * @param shown
  *   the code-formatted stored value, set when the claim's value matched the evidence
  * @param citedKnown
  *   cited IDs that are in the bundle the model was shown
  * @param citedUnknown
  *   cited IDs that are not (fabricated)
  */
final case class ClaimVerdict(
    index: Int,
    claim: SynthClaim,
    status: VerificationStatus,
    findings: Vector[Finding],
    citedKnown: Vector[String],
    citedUnknown: Vector[String],
    shown: Option[ShownValue] = None
):
  def codes: Vector[String] = findings.filter(_.severity != Severity.Info).map(_.code).distinct

  /** True when the claim stands (VERIFIED or PARTIALLY_SUPPORTED). */
  def stands: Boolean =
    status == VerificationStatus.Verified || status == VerificationStatus.PartiallySupported

/** The result for a set of claims, with the overall status computed by [[VerificationReport.of]].
  */
final case class VerificationReport(
    verdicts: Vector[ClaimVerdict],
    status: VerificationStatus,
    counts: VerificationCounts
)

object VerificationReport:
  /** The overall status of a list of claim statuses, deterministic:
    *   - no claim at all: UNSUPPORTED;
    *   - any claim CONFLICTING: CONFLICTING;
    *   - no claim stands (all UNSUPPORTED): UNSUPPORTED;
    *   - every claim VERIFIED: VERIFIED;
    *   - otherwise PARTIALLY_SUPPORTED (some claim is partial or was withheld).
    */
  def overallOf(statuses: Vector[VerificationStatus]): VerificationStatus =
    def stands(s: VerificationStatus) =
      s == VerificationStatus.Verified || s == VerificationStatus.PartiallySupported
    if statuses.isEmpty then VerificationStatus.Unsupported
    else if statuses.contains(VerificationStatus.Conflicting) then VerificationStatus.Conflicting
    else if !statuses.exists(stands) then VerificationStatus.Unsupported
    else if statuses.forall(_ == VerificationStatus.Verified) then VerificationStatus.Verified
    else VerificationStatus.PartiallySupported

  def overall(verdicts: Vector[ClaimVerdict]): VerificationStatus =
    overallOf(verdicts.map(_.status))

  def countsOfStatuses(statuses: Vector[VerificationStatus]): VerificationCounts =
    def n(s: VerificationStatus) = statuses.count(_ == s)
    VerificationCounts(
      n(VerificationStatus.Verified),
      n(VerificationStatus.PartiallySupported),
      n(VerificationStatus.Unsupported),
      n(VerificationStatus.Conflicting)
    )

  def countsOf(verdicts: Vector[ClaimVerdict]): VerificationCounts =
    countsOfStatuses(verdicts.map(_.status))

  def of(verdicts: Vector[ClaimVerdict]): VerificationReport =
    VerificationReport(verdicts, overall(verdicts), countsOf(verdicts))
