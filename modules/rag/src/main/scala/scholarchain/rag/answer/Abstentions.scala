package scholarchain.rag.answer

import scholarchain.core.model.{EvidenceItem, EvidenceType, QueryOperation}
import scholarchain.rag.embedding.ModelMismatch
import scholarchain.rag.evidence.{EvidenceBuildResult, OperationEvidence, OperationStatus}
import scholarchain.rag.resolve.{NameOutcome, OperationReadiness, ResolverCandidate}
import scholarchain.rag.semantic.{CallOutcome, SemanticReport}

/** A statement the system makes itself, with no model: an abstention (the operation cannot be
  * answered) or a deterministic answer (a path search that found no path).
  *
  * @param abstains
  *   true for an abstention; false for a deterministic answer (NO_PATH_*)
  * @param evidenceIds
  *   the bundle items the statement rests on (may be empty, for example for "not supported")
  */
final case class SystemStatement(
    operation: QueryOperation,
    code: String,
    text: String,
    evidenceIds: Vector[String],
    abstains: Boolean
)

/** Deterministic abstaining answers (Phase 9 spec: "Require an abstaining answer when researcher
  * identity or evidence is insufficient"), built only from [[OperationStatus]], the resolver's
  * outcomes and stored evidence attributes. No model, no store, no retrieved text except stored
  * display names and the user's own typed names (cut and cleaned).
  *
  * Behaviours, by status:
  *   - NotReady / NeedsClarification: lists the candidates (researcher ID and stored display name)
  *     with their IDENTITY_MATCH evidence IDs and asks the user to pick an ID; a name with no
  *     candidate says so; an uncertain single candidate says its identity link is not accepted;
  *   - NotReady / SameResearcher: says both names are one researcher;
  *   - NotSupported (INSTITUTION_FILTER): not supported by this release;
  *   - EvidenceOverBudget, EvidenceRefused, NoGraphRetrieval, NoEvidence: the operation is not
  *     answered, with the reason;
  *   - ContextOnly without any context item: states that no context was found;
  *   - a path search that found no path: "no path within these bounds" citing the
  *     PATH_SEARCH_BOUNDS item, and "no path exists" only when the item's `searchOutcome` proves
  *     it.
  */
object Abstentions:
  val ClarificationNeeded = "CLARIFICATION_NEEDED"
  val SameResearcher = "SAME_RESEARCHER"
  val NotSupported = "OPERATION_NOT_SUPPORTED"
  val EvidenceOverBudget = "EVIDENCE_OVER_BUDGET"
  val EvidenceRefused = "EVIDENCE_REFUSED"
  val NoGraphRetrieval = "NO_GRAPH_RETRIEVAL"
  val NoEvidence = "NO_EVIDENCE"
  val NoContext = "NO_CONTEXT_FOUND"
  val NoPathWithinBounds = "NO_PATH_WITHIN_BOUNDS"
  val NoPathExists = "NO_PATH_EXISTS"

  private val MaxShown = 80

  /** A user-typed or stored name made safe for a sentence: control characters become spaces, the
    * length is cut.
    */
  private def clean(s: String): String =
    val flat = s.map(c => if c < ' ' || (c >= 0x7f && c <= 0x9f) then ' ' else c)
    if flat.length > MaxShown then flat.take(MaxShown) + "..." else flat

  private def graphItem(build: EvidenceBuildResult, id: String): Option[EvidenceItem] =
    build.bundle.graphEvidence.find(_.evidenceId == id)

  private def isBounds(e: EvidenceItem): Boolean =
    e.evidenceType == EvidenceType.GraphPath &&
      e.attributes.get("evidenceKind").contains("PATH_SEARCH_BOUNDS")

  /** True when the operation is a shortest-path search whose only graph evidence is a search that
    * found no path.
    */
  def isPathNotFound(op: OperationEvidence, build: EvidenceBuildResult): Boolean =
    op.operation == QueryOperation.ShortestPath && op.status == OperationStatus.Evidenced &&
      op.graphIds.nonEmpty && op.graphIds.forall(id => graphItem(build, id).exists(isBounds))

  /** The operations the model answers: evidenced operations with graph facts to state, and
    * context-only operations that found context. A path search with no path is stated by the
    * system.
    */
  def modelOperations(build: EvidenceBuildResult): Vector[OperationEvidence] =
    build.operations.filter { op =>
      op.status match
        case OperationStatus.Evidenced => !isPathNotFound(op, build)
        case OperationStatus.ContextOnly => op.semanticIds.nonEmpty
        case _ => false
    }

  /** Every statement the system makes for the build, in plan order, then the statements about the
    * basis of the answer (low-confidence identities, then the windows used when the user gave
    * none). Each is composed by code from stored facts; no model text is in any of them.
    */
  def statements(build: EvidenceBuildResult): Vector[SystemStatement] =
    build.operations.flatMap(statementFor(_, build)) ++ identityConfidenceStatements(build) ++
      windowStatement(build).toVector

  // ---------------------------------------------------------------- semantic limitation

  /** The code of the limitation line when semantic context is unavailable because the query
    * embedding model is not the served run's model (also the audit and readiness code,
    * `EMBEDDING_MODEL_MISMATCH`).
    */
  val SemanticUnavailable: String = ModelMismatch.Code

  /** The limitation line for a query whose vector calls were refused for a model mismatch (Phase
    * 10, P-7). Composed by code from two configured model fingerprints; no model text, no evidence
    * IDs (it states a fact about the deployment, not about the graph). It is NOT an abstention and
    * never changes whether the graph answer is given: the caller adds it to the statements AFTER
    * the answer-or-abstain decision. Absent when no call was refused for a mismatch, or when the
    * report names no operation to attach it to.
    */
  def semanticLimitation(report: SemanticReport): Vector[SystemStatement] =
    (for
      m <- report.modelMismatch
      op <- report.calls.collectFirst {
        case CallOutcome.Failed(call, e) if e.mismatch.isDefined => call.operations.headOption
      }.flatten.orElse(report.contextOnly.headOption)
    yield SystemStatement(
      op,
      SemanticUnavailable,
      "Limitation: descriptive semantic context is unavailable for this answer because the " +
        s"query embedding model (${m.actual}) is not the model the served vector run was loaded " +
        s"with (${m.expected}) [$SemanticUnavailable]. Collaboration facts come from the " +
        "graph and are not affected.",
      Vector.empty,
      abstains = false
    )).toVector

  // ---------------------------------------------------------------- semantic outage (D-C1)

  /** The code of the statement that semantic context is unavailable because a vector call failed
    * (after the port's bounded retries): distinct from [[NoContext]] (the store answered with
    * nothing) and from [[SemanticUnavailable]] (a model mismatch).
    */
  val SemanticContextUnavailable = "SEMANTIC_CONTEXT_UNAVAILABLE"

  private def outageOps(build: EvidenceBuildResult): Set[QueryOperation] =
    build.semanticFailures.flatMap(_.operations).toSet

  private def outageText(subject: String): String =
    s"Limitation: descriptive semantic context is unavailable for $subject because the " +
      s"semantic store could not be queried [$SemanticContextUnavailable]. This is not a finding " +
      "that no context exists. Collaboration facts come from the graph and are not affected."

  /** The limitation line for a build that records a failed (non-mismatch) semantic call. Backed by
    * the build's recorded failures, never by a model. Not an abstention: the caller adds it after
    * the answer-or-abstain decision, so a graph answer is never lost to a semantic outage. Absent
    * when no call failed, or when a context-only operation already abstains with this code.
    */
  def semanticOutageLimitation(build: EvidenceBuildResult): Vector[SystemStatement] =
    val covered = statements(build).exists(_.code == SemanticContextUnavailable)
    if covered then Vector.empty
    else
      build.semanticFailures.flatMap(f => f.operations.headOption).headOption.map { op =>
        SystemStatement(
          op,
          SemanticContextUnavailable,
          outageText("this answer"),
          Vector.empty,
          abstains = false
        )
      }.toVector

  // ---------------------------------------------------------------- basis statements

  val IdentityLowConfidence = "IDENTITY_LOW_CONFIDENCE"
  val WindowsFromServed = "WINDOWS_FROM_SERVED"

  /** True when the operation's result is stated in the answer: the model answers it, or the system
    * states its (no-path) result. An abstained operation is never given a basis statement, so a
    * statement can never turn an abstention into an answer.
    */
  private def stated(op: OperationEvidence, build: EvidenceBuildResult): Boolean =
    (op.status == OperationStatus.Evidenced &&
      (isPathNotFound(op, build) || modelOperations(build).exists(_.operation == op.operation))) ||
      (op.status == OperationStatus.ContextOnly && op.semanticIds.nonEmpty)

  /** "Identity of <id> rests on a single uncorroborated mention (low confidence)." for every
    * low-confidence identity (IDENTITY_MATCH evidence with `identityConfidence` LOW) used by a
    * stated operation, once per researcher, citing the identity evidence item (decision D-03 item
    * 3). The researcher ID is a stored ID, never a typed name.
    */
  def identityConfidenceStatements(build: EvidenceBuildResult): Vector[SystemStatement] =
    val lows = build.operations.filter(stated(_, build)).flatMap { op =>
      op.identityIds.flatMap(graphItem(build, _)).filter(isLowConfidenceIdentity)
        .map(item => op.operation -> item)
    }
    lows.groupBy(_._2.evidenceId).toVector.map(_._2.head).sortBy(_._2.evidenceId).flatMap {
      (op, item) =>
        item.subjectIds.headOption.flatMap(BundleFacts.safe).map { id =>
          SystemStatement(
            op,
            IdentityLowConfidence,
            s"Identity of $id rests on a single uncorroborated mention (low confidence).",
            Vector(item.evidenceId),
            abstains = false
          )
        }
    }

  /** True for an IDENTITY_MATCH item of a low-confidence identity. */
  def isLowConfidenceIdentity(e: EvidenceItem): Boolean =
    e.evidenceType == EvidenceType.IdentityMatch &&
      e.attributes.get(scholarchain.rag.resolve.ResearcherResolverAgent.ConfidenceAttribute)
        .contains(scholarchain.rag.resolve.IdentityConfidence.LowLevel)

  /** The windows sentence (decision D-03 item 6, Q-W1): the user gave no window, which windows were
    * used, which were not covered (cap or evidence bound). Cites one evidence item per used window
    * (the first of the expanded operations in that window). Only when an expanded operation is
    * stated in the answer.
    */
  def windowStatement(build: EvidenceBuildResult): Option[SystemStatement] =
    build.windowExpansion.flatMap { x =>
      val expandedOps =
        build.operations.filter(o => x.operations.contains(o.operation) && stated(o, build))
      expandedOps.headOption.map { first =>
        val keys = x.windows.map(w => w.key)
        val used = keys.filterNot(x.budgetLimited.contains)
        val parts = Vector(
          Option.when(used.nonEmpty)(
            s"You gave no time window, so the windows this graph run serves were used, up to the limit of ${x.cap}: ${used.mkString(", ")}."
          ),
          Option.when(used.isEmpty)(
            s"You gave no time window, so the windows this graph run serves were used, up to the limit of ${x.cap}, but none could be covered completely."
          ),
          Option.when(x.budgetLimited.nonEmpty)(
            s"Incomplete or not read because of the evidence bound: ${x.budgetLimited.mkString(", ")}."
          ),
          Option.when(x.notCovered.nonEmpty)(
            s"Not covered (beyond the limit of ${x.cap} windows): ${x.notCovered.mkString(", ")}."
          )
        ).flatten
        val cited = keys.flatMap { k =>
          expandedOps.flatMap(_.graphIds).flatMap(graphItem(build, _))
            .find(_.attributes.get("window").contains(k)).map(_.evidenceId)
        }.distinct
        SystemStatement(
          first.operation,
          WindowsFromServed,
          parts.mkString(" "),
          cited,
          abstains = false
        )
      }
    }

  val OpenWindowResolved = "OPEN_WINDOW_RESOLVED"

  /** The sentence for a period the question started without an end ("since 2015"): the end year is
    * the end of the latest served window, taken by code, and the answer says so, with the served
    * windows (nothing is presented as the user's own year). Cites one graph item of the resolved
    * window per stated window operation; only when such an operation is stated in the answer.
    */
  def openWindowStatements(
      opens: Vector[scholarchain.rag.plan.OpenWindow],
      build: EvidenceBuildResult
  ): Vector[SystemStatement] =
    opens.flatMap { ow =>
      val windowKey = ow.resolved.key
      val ops = build.operations.filter(o =>
        scholarchain.rag.graph.DeterministicRetrieval.WindowOperations.contains(o.operation) &&
          stated(o, build)
      )
      val cited = ops.flatMap(_.graphIds).flatMap(graphItem(build, _))
        .filter(_.attributes.get("window").contains(windowKey)).map(_.evidenceId).distinct
      ops.headOption.filter(_ => cited.nonEmpty).map { first =>
        SystemStatement(
          first.operation,
          OpenWindowResolved,
          s"You gave a start year only (${ow.startYear}), so the window $windowKey was used: its end " +
            s"year ${ow.resolved.endYear} is the end of the latest window this graph run serves " +
            s"(served windows: ${ow.servedWindows.mkString(", ")}), not a year you gave.",
          cited.take(12),
          abstains = false
        )
      }
    }

  private def candidateLine(c: ResolverCandidate): String =
    s"${c.researcherId} (${clean(c.displayName)})"

  private def identityIds(build: EvidenceBuildResult, lookupKey: String): Vector[String] =
    build.bundle.graphEvidence.filter(e =>
      e.evidenceType == EvidenceType.IdentityMatch &&
        e.attributes.get("lookupKey").contains(lookupKey)
    ).map(_.evidenceId)

  private def outcomeText(o: NameOutcome): (String, Option[String]) = o match
    case a: NameOutcome.Ambiguous =>
      val cut = if a.reason == scholarchain.rag.resolve.AmbiguityReason.ListTruncated then
        " (the candidate list was cut, so there may be more)"
      else ""
      (
        s"""The name "${clean(a.typedName)}" matches ${a.candidates.size} researchers$cut: """ +
          a.candidates.map(candidateLine).mkString("; ") +
          ". Please choose one by its researcher ID and ask again.",
        Some(a.lookupKey)
      )
    case u: NameOutcome.IdentityUncertain =>
      (
        s"""The name "${clean(u.typedName)}" matches one researcher, ${candidateLine(
            u.candidate
          )}, """ +
          s"but the identity link is not accepted (${u.statuses.map(clean).mkString(", ")}). " +
          "Please confirm the researcher ID.",
        Some(u.lookupKey)
      )
    case n: NameOutcome.NotFound =>
      (
        s"""No researcher named "${clean(n.typedName)}" was found in the current graph run.""",
        Some(n.lookupKey)
      )
    case u: NameOutcome.Unusable =>
      (s"""The name "${clean(u.typedName)}" cannot be looked up: ${clean(u.reason)}.""", None)
    case l: NameOutcome.LookupFailed =>
      (
        // fixed wording and a closed code; store or breaker text is never shown
        s"""The name "${clean(l.typedName)}" could not be looked up [${l.error.code}].""",
        Some(l.lookupKey)
      )
    case r: NameOutcome.Resolved =>
      (s"""The name "${clean(r.typedName)}" resolved to ${r.researcherId}.""", Some(r.lookupKey))

  private def statementFor(
      op: OperationEvidence,
      build: EvidenceBuildResult
  ): Option[SystemStatement] =
    val name = op.operation.wire
    def st(code: String, text: String, ids: Vector[String], abstains: Boolean = true) =
      Some(SystemStatement(op.operation, code, text, ids.distinct, abstains))
    op.status match
      case OperationStatus.Evidenced =>
        if isPathNotFound(op, build) then pathStatement(op, build) else None
      case OperationStatus.ContextOnly =>
        if op.semanticIds.isEmpty then
          if outageOps(build).contains(op.operation) then
            st(SemanticContextUnavailable, outageText(name), op.identityIds)
          else st(NoContext, s"No descriptive context was found for $name.", op.identityIds)
        else None
      case OperationStatus.NotReady(readiness) =>
        readiness match
          case OperationReadiness.NeedsClarification(_, blocked) =>
            val parts = blocked.map(outcomeText)
            st(
              ClarificationNeeded,
              s"$name needs a researcher to be chosen. " + parts.map(_._1).mkString(" "),
              parts.flatMap(_._2).flatMap(identityIds(build, _))
            )
          case OperationReadiness.SameResearcher(_, id) =>
            st(
              SameResearcher,
              s"$name needs two different researchers, but both names resolve to $id.",
              op.identityIds
            )
          case other =>
            st(NotSupported, s"$name is not supported: ${other.operation.wire}.", Vector.empty)
      case OperationStatus.NotSupported(reason) =>
        st(NotSupported, s"$name is not supported by this release: ${clean(reason)}.", Vector.empty)
      case OperationStatus.EvidenceOverBudget(needed, available) =>
        st(
          EvidenceOverBudget,
          s"$name is not answered: its evidence needs $needed items and $available are available under the evidence bound, and an operation is never answered from part of its evidence.",
          op.identityIds
        )
      case OperationStatus.EvidenceRefused(problems) =>
        st(
          EvidenceRefused,
          s"$name is not answered: its evidence failed a check (${problems.take(2).map(clean).mkString("; ")}).",
          op.identityIds
        )
      case OperationStatus.NoGraphRetrieval(reason) =>
        st(NoGraphRetrieval, s"$name is not answered: ${clean(reason)}.", op.identityIds)
      case OperationStatus.NoEvidence(reason) =>
        st(NoEvidence, s"$name is not answered: ${clean(reason)}.", op.identityIds)

  private def pathStatement(
      op: OperationEvidence,
      build: EvidenceBuildResult
  ): Option[SystemStatement] =
    // one search record per window: a query without a window (Q-W1) has one per served window
    val items = op.graphIds.flatMap(graphItem(build, _))
    val parts = items.map { e =>
      def a(k: String) = clean(e.attributes.getOrElse(k, "?"))
      val ends = s"${a("sourceId")} and ${a("targetId")}"
      val proven = e.attributes.get("searchOutcome").contains(NoPathExistsOutcome)
      if proven then
        (
          true,
          s"No path exists between $ends in window ${a("window")}: the search exhausted the connected component of ${a("exhaustedEndpoint")} without reaching the other researcher."
        )
      else
        val caps = e.attributes.get("capsHit").filter(_.nonEmpty).fold("")(c =>
          s" (limits reached: ${clean(c).replace(",", ", ")})"
        )
        (
          false,
          s"No path between $ends was found within these bounds in window ${a("window")}: " +
            s"maximum depth ${a("maxDepth")}, per-hop neighbour limit ${a("perHopLimit")}, " +
            s"search call budget ${a("callBudget")}$caps. This does not show that no path exists."
        )
    }
    Option.when(parts.nonEmpty) {
      SystemStatement(
        op.operation,
        if parts.forall(_._1) then NoPathExists else NoPathWithinBounds,
        parts.map(_._2).mkString(" "),
        items.map(_.evidenceId),
        abstains = false
      )
    }

  /** The stored `searchOutcome` that proves no path exists: the path finder's own constant. */
  val NoPathExistsOutcome: String = scholarchain.rag.graph.PathFinderAgent.NoPathExistsCode

  /** Statements that abstain. */
  def abstentions(build: EvidenceBuildResult): Vector[SystemStatement] =
    statements(build).filter(_.abstains)
end Abstentions
