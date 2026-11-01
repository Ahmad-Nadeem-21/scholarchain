package scholarchain.rag.answer

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{
  AnswerClaim,
  AnswerResponse,
  Provenance,
  RecordKind,
  SourceType,
  VerificationCounts,
  VerificationStatus
}
import scholarchain.rag.verify.{ClaimVerdict, Severity, VerificationReport}

/** What the assembler decided, besides the response itself.
  *
  * @param response
  *   the core answer
  * @param counts
  *   claims per status, for the audit (the claims of the response, system claims included)
  * @param withheld
  *   claims that did not stand and are not stated as fact (their record stays in `claims`)
  * @param statementsWithheld
  *   evidence-free LIMITATION statements dropped because they were not verified
  */
final case class Assembled(
    response: AnswerResponse,
    counts: VerificationCounts,
    withheld: Int,
    statementsWithheld: Int
)

/** AnswerAssembler: composes the core [[AnswerResponse]] from verified typed claims and system
  * statements (decision D-05). The displayed answer is built by code: every sentence comes from a
  * template in [[ClaimDisplay]] (or from [[Abstentions]]) filled with typed values, stored display
  * names and evidence IDs. The model wrote no word of it.
  *
  * Status to display (law 5; spec "removed, weakened, or explicitly labeled"):
  *   - VERIFIED: stated plainly, with its evidence IDs;
  *   - PARTIALLY_SUPPORTED: WEAKENED and labelled. The sentence is followed by "[partially
  *     supported: <rule codes>]", and the claim record carries the same label as its uncertainty;
  *   - UNSUPPORTED and CONFLICTING: REMOVED from the stated facts and listed as withheld, by claim
  *     number, type, status and rule codes (a fixed vocabulary). The claim record stays in `claims`
  *     with its status, a fixed placeholder text, the rule codes as its uncertainty, and only the
  *     cited IDs that exist in the bundle (storage refuses an answer that cites an ID outside its
  *     bundle).
  *
  * Around the claims the templates also render: the uncertainty and missing-evidence lines, the
  * distinction notes (breadth C, intensity W and T, team size A and M, connectivity, bridge) for
  * the measures the standing claims are about, and the system statements (abstentions, low
  * confidence identity, window coverage, no path within bounds), which are composed from the bundle
  * and never from the model.
  *
  * An evidence-free LIMITATION is a statement, not a claim: it is in the summary only as its
  * code-defined phrase when verified; otherwise it is not shown and is counted.
  *
  * System statements with evidence become VERIFIED claims (their text is composed by code from the
  * cited items); statements without evidence appear in the summary only.
  */
object AnswerAssembler:

  val WithheldPlaceholder: String = "Claim withheld"

  /** Rule codes that mean the evidence does not hold what the claim declared. */
  private val MissingEvidenceCodes: Set[String] = Set(
    "NO_EVIDENCE_CITED",
    "NO_FITTING_EVIDENCE",
    "NOT_COMPUTED",
    "RESEARCHER_NOT_IN_EVIDENCE",
    "PATH_ENDPOINTS_NOT_IN_EVIDENCE",
    "NO_PATH_EVIDENCE_MISSING",
    "SEMANTIC_ONLY_SUPPORT",
    "FABRICATED_EVIDENCE_ID",
    "LIMITATION_NOT_IN_EVIDENCE"
  )

  private def claimProvenance(
      claimId: String,
      text: String,
      snapshot: String,
      runId: String,
      prompt: String,
      model: String
  ): Provenance =
    Provenance(
      SourceType.Scholarchain,
      claimId,
      snapshot,
      runId,
      RecordKind.AnswerClaim.current,
      None,
      Some(prompt),
      Some(model),
      Some(ContentHash.of(text))
    )

  private def isStatement(v: ClaimVerdict): Boolean =
    v.claim.claimType == ClaimType.Limitation && v.claim.evidenceIds.isEmpty

  /** The sentence of a claim that stands; a fixed one when its typed fields fill no template. */
  private def shownLines(v: ClaimVerdict, facts: BundleFacts): Vector[String] =
    val ls = ClaimDisplay.lines(v, facts)
    if ls.nonEmpty then ls
    else Vector(s"A ${v.claim.claimType.wire} claim has nothing displayable.")

  private def withheldLine(v: ClaimVerdict): String =
    s"Withheld, not stated as fact: claim ${v.index + 1} (${v.claim.claimType.wire}) is ${v.status.wire} (rules: ${v.codes.mkString(", ")})."

  /** @param promptVersion
    *   the synthesis prompt version, or the planner's when no synthesis ran
    * @param modelVersion
    *   likewise
    * @param facts
    *   the bundle view the model was shown (stored names, low-confidence identities, summaries)
    */
  def assemble(
      queryId: String,
      bundleId: String,
      snapshot: String,
      runId: String,
      promptVersion: String,
      modelVersion: String,
      report: Option[VerificationReport],
      statements: Vector[SystemStatement],
      facts: BundleFacts
  ): Assembled =
    val verdicts = report.fold(Vector.empty[ClaimVerdict])(_.verdicts)
    val claimVerdicts = verdicts.filterNot(isStatement)
    val limitStatements = verdicts.filter(isStatement)

    val modelClaims = claimVerdicts.map { v =>
      val id = s"claim-${v.index + 1}"
      val codes = v.codes.mkString(", ")
      val (text, uncertainty) = v.status match
        case VerificationStatus.Verified =>
          (
            shownLines(v, facts).mkString("\n"),
            v.findings.find(_.code == "DERIVED_DIFFERENCE").flatMap(f =>
              scholarchain.rag.verify.VerificationRules.rule(f.code).map(_.description)
            )
          )
        case VerificationStatus.PartiallySupported =>
          (shownLines(v, facts).mkString("\n"), Some(s"Partially supported: $codes"))
        case _ =>
          (
            s"$WithheldPlaceholder: a ${v.claim.claimType.wire} claim did not hold against the evidence.",
            Some(s"Withheld from the summary (${v.status.wire}): $codes")
          )
      AnswerClaim(
        id,
        text,
        v.citedKnown,
        v.status,
        uncertainty,
        claimProvenance(id, text, snapshot, runId, promptVersion, modelVersion)
      )
    }

    val systemClaims = statements.filter(_.evidenceIds.nonEmpty).zipWithIndex.map { (s, i) =>
      val id = s"system-${i + 1}"
      AnswerClaim(
        id,
        s.text,
        s.evidenceIds,
        VerificationStatus.Verified,
        None,
        claimProvenance(id, s.text, snapshot, runId, promptVersion, modelVersion)
      )
    }

    val standingVerdicts = claimVerdicts.filter(_.stands)
    val standing = standingVerdicts.flatMap { v =>
      val ls = shownLines(v, facts)
      if v.status == VerificationStatus.PartiallySupported then
        ls.map(l => s"$l [partially supported: ${v.codes.mkString(", ")}]")
      else ls
    }
    // an evidence-free LIMITATION is shown as its code-defined phrase when verified, else counted
    val limitationLines = limitStatements.collect {
      case v if v.status == VerificationStatus.Verified =>
        ClaimDisplay.limitationPhrase(v.claim).map(p => s"Limitation: $p")
    }.flatten
    val statementLines =
      statements.map(s => if s.abstains then s"Not answered: ${s.text}" else s.text)
    val withheldVerdicts = claimVerdicts.filterNot(_.stands)
    val withheld = withheldVerdicts.size
    val partial = claimVerdicts.count(_.status == VerificationStatus.PartiallySupported)
    val statementsWithheld = limitStatements.count(v =>
      v.status != VerificationStatus.Verified || ClaimDisplay.limitationPhrase(v.claim).isEmpty
    )
    val uncertainty = Option.when(partial + withheld + statementsWithheld > 0)(
      s"Uncertainty: $partial claim(s) are only partially supported and ${withheld + statementsWithheld} could not be verified against the evidence; only the stated facts above matched stored evidence."
    )
    val missing = withheldVerdicts.filter(_.codes.exists(MissingEvidenceCodes.contains))
    val missingLine = Option.when(missing.nonEmpty)(
      s"Missing evidence: the stored evidence does not hold what claim(s) ${missing.map(_.index + 1).mkString(", ")} declared."
    )
    val notes = ClaimDisplay.Group.values.toVector
      .filter(g => standingVerdicts.exists(v => ClaimDisplay.groupsOf(v.claim).contains(g)))
      .map(ClaimDisplay.note)
    val withheldLines = withheldVerdicts.map(withheldLine) ++
      Option.when(statementsWithheld > 0)(
        s"$statementsWithheld limitation statement(s) were not shown (a limitation is shown only as a verified code-defined phrase)."
      )
    val lines = standing ++ limitationLines ++ statementLines ++ uncertainty ++ missingLine ++
      notes ++ withheldLines
    val summary =
      if lines.isEmpty then "No claim could be verified against the evidence."
      else lines.mkString("\n")

    val allClaims = modelClaims ++ systemClaims
    val statuses = allClaims.map(_.verificationStatus)
    val overall = VerificationReport.overallOf(statuses)
    Assembled(
      AnswerResponse(
        queryId,
        summary,
        allClaims,
        bundleId,
        overall,
        Provenance(
          SourceType.Scholarchain,
          queryId,
          snapshot,
          runId,
          RecordKind.AnswerResponse.current,
          None,
          Some(promptVersion),
          Some(modelVersion),
          Some(ContentHash.of(summary))
        )
      ),
      VerificationReport.countsOfStatuses(statuses),
      withheld,
      statementsWithheld
    )

  /** Findings that are notes, not defects, are not part of a claim's codes; this documents the
    * filter used by [[ClaimVerdict.codes]].
    */
  val NoteSeverity: Severity = Severity.Info
end AnswerAssembler
