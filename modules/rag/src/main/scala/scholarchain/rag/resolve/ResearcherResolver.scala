package scholarchain.rag.resolve

import scala.util.control.NonFatal

import scholarchain.core.ids.{ContentHash, EvidenceId, IdSyntax, ResearcherId}
import scholarchain.core.model.{
  EvidenceItem,
  EvidenceType,
  Provenance,
  QueryOperation,
  QueryPlan,
  QueryStage,
  RecordKind,
  SourceType,
  StageAudit,
  YearWindow
}
import scholarchain.core.text.NameNormalization
import scholarchain.rag.pipeline.{RunContext, RuntimeLimits}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.{
  BoundedIds,
  CoauthorsQuery,
  GraphQueryLimits,
  GraphReadPort,
  MentionsByNormalizedNameQuery,
  NameCandidate,
  ResearcherLookup,
  ResolutionSummary
}

/** A few of a candidate's coauthors in the plan's window, to help a user tell two people of one
  * name apart. Context for a human choice, never a basis for choosing.
  */
final case class CoauthorSample(
    coauthorId: String,
    coauthorName: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int
)

/** The coauthor context of one candidate. */
sealed trait CoauthorContext
object CoauthorContext:
  /** No window is known, so none was asked for. */
  case object NotRequested extends CoauthorContext

  /** The call failed: the candidate is still listed. `reason` is a closed code (see
    * [[ResolverError.code]]), never store text. `infrastructure` is true when the store or graph
    * failed (the query then ends as a failure, never as an abstention); false for a data answer
    * such as a window the run does not serve.
    */
  final case class Unavailable(reason: String, infrastructure: Boolean = false)
      extends CoauthorContext

  /** At most `runtime.resolver_max_candidates` coauthors in `window`, most joint publications first
    * (ties by ID). `mayHaveMore` is true when the read returned its full limit.
    */
  final case class Available(
      window: YearWindow,
      sample: Vector[CoauthorSample],
      mayHaveMore: Boolean
  ) extends CoauthorContext

/** How far an identity that the resolver accepted can be trusted (decision D-03 item 3, Q-R1).
  * `High` is an accepted-linked identity. `Low` is a lone single-mention candidate (identity status
  * NO_CANDIDATE or REJECTED_ONLY): it resolves, but its identity rests on one uncorroborated
  * mention, and every answer that uses it says so.
  */
sealed trait IdentityConfidence:
  /** `HIGH` or `LOW`, as written in evidence. */
  def level: String

  /** Why, as a short sentence of stored facts (written in evidence). */
  def basis: String

object IdentityConfidence:
  val HighLevel: String = "HIGH"
  val LowLevel: String = "LOW"

  case object High extends IdentityConfidence:
    val level: String = HighLevel
    val basis: String = "identity status LINKED; every mention linked with an accepted match"

  /** `identityStatus` is the stored status that made the identity low-confidence. */
  final case class Low(identityStatus: String) extends IdentityConfidence:
    val level: String = LowLevel
    def basis: String =
      s"identity status $identityStatus: a single uncorroborated mention, not linked to other mentions"

/** One researcher a name may refer to, with every fact that was used to compare candidates.
  * `resolution` and `nameMentionCount` are absent when the candidate came from an exact ID lookup.
  * `identityConfidence` is set only for a candidate the resolver resolved.
  */
final case class ResolverCandidate(
    researcherId: String,
    displayName: String,
    identityStatus: String,
    identityPolicyVersion: String,
    researcherMentionCount: Long,
    nameMentionCount: Option[Long],
    resolution: Option[ResolutionSummary],
    sourceAuthorIds: BoundedIds,
    orcids: BoundedIds,
    affiliationIds: BoundedIds,
    coauthors: CoauthorContext,
    identityConfidence: Option[IdentityConfidence] = None
)

/** Why a name lookup produced no candidates list. */
sealed trait ResolverError:
  /** Internal detail for logs and tests. NEVER user-facing text (law: no store text in answers). */
  def message: String

  /** A closed code that may appear in user-facing text. */
  def code: String

  /** True when the store or graph failed (transient, unavailable, refused, timed out, open
    * breaker). The query then ends FAILED with `GRAPH_UNAVAILABLE`; it never abstains. False only
    * for a data answer.
    */
  def infrastructure: Boolean
object ResolverError:
  final case class WindowNotServed(window: String, servedWindows: Vector[String])
      extends ResolverError:
    def message: String = s"window $window is not served (served: ${servedWindows.mkString(", ")})"
    val code: String = "WINDOW_NOT_SERVED"
    val infrastructure: Boolean = false

  /** A transient store failure that outlived the port's own retries. */
  final case class Unavailable(message: String) extends ResolverError:
    val code: String = "STORE_UNAVAILABLE"
    val infrastructure: Boolean = true

  /** The store refused the request or answered something invalid. */
  final case class Invalid(message: String) extends ResolverError:
    val code: String = "STORE_REFUSED"
    val infrastructure: Boolean = true

  /** The store says the record does not exist: a data answer (the name is not found). */
  final case class Absent(message: String) extends ResolverError:
    val code: String = "NOT_FOUND"
    val infrastructure: Boolean = false

  /** StorageError classification (one place):
    *   - data answers (abstain): `NotFound`, `WindowNotServed`;
    *   - every other case is an infrastructure failure (the query fails, `GRAPH_UNAVAILABLE`):
    *     `Transient` (and anything `transient`), `InvalidArgument`, `TooLarge`,
    *     `ConflictingContent`, `Invalid`, `NotLoadable`, `ScopeMismatch`, `TargetNotClaimed`,
    *     `StaleState`, `IntegrityFailure`, `IndexMissing`, `NoCurrentRun`,
    *     `EmbeddingModelMismatch`.
    */
  private[resolve] def from(e: StorageError): ResolverError = e match
    case StorageError.WindowNotServed(w, _, served) => WindowNotServed(w, served)
    case n: StorageError.NotFound => Absent(n.message)
    case t: StorageError.Transient => Unavailable(t.message)
    case other if other.transient => Unavailable(other.message)
    case other => Invalid(other.message)

enum AmbiguityReason(val wire: String):
  case MultipleCandidates extends AmbiguityReason("MULTIPLE_CANDIDATES")
  case ListTruncated extends AmbiguityReason("LIST_TRUNCATED")

/** The outcome for one researcher name of the plan. Only [[NameOutcome.Resolved]] carries a
  * researcher ID that later stages may use. Every other case makes the operations that need the
  * name abstain.
  */
sealed trait NameOutcome:
  def typedName: String

object NameOutcome:
  /** Exactly one candidate, the list not cut, and either identity and resolution accepted-linked
    * (see [[ResearcherResolverAgent.isAcceptedLinked]], confidence High) or a lone single-mention
    * candidate (see [[ResearcherResolverAgent.isLowConfidenceSingleMention]], confidence Low).
    */
  final case class Resolved(
      typedName: String,
      lookupKey: String,
      researcherId: String,
      candidate: ResolverCandidate
  ) extends NameOutcome:
    def confidence: IdentityConfidence =
      candidate.identityConfidence.getOrElse(IdentityConfidence.High)

  /** More than one candidate, or a list that was cut. All candidates are returned for the user to
    * choose from (by researcher ID); none is picked.
    */
  final case class Ambiguous(
      typedName: String,
      lookupKey: String,
      reason: AmbiguityReason,
      candidates: Vector[ResolverCandidate]
  ) extends NameOutcome

  /** One candidate whose identity is neither accepted-linked nor a lone single-mention one: a
    * conflict, an unresolved candidate, an internal disagreement, or mixed statuses. `statuses`
    * lists what the store holds.
    */
  final case class IdentityUncertain(
      typedName: String,
      lookupKey: String,
      candidate: ResolverCandidate,
      statuses: Vector[String]
  ) extends NameOutcome

  /** No researcher of the current run has this name. */
  final case class NotFound(typedName: String, lookupKey: String) extends NameOutcome

  /** The name cannot be looked up: it normalizes to nothing or is longer than a name can be. */
  final case class Unusable(typedName: String, reason: String) extends NameOutcome

  /** The store could not answer. */
  final case class LookupFailed(typedName: String, lookupKey: String, error: ResolverError)
      extends NameOutcome

/** What the resolver decided about one operation of the plan. */
sealed trait OperationReadiness:
  def operation: QueryOperation
object OperationReadiness:
  /** Every name the operation needs is resolved. `researcherIds` are in the order of the target's
    * names (empty when the operation takes no names).
    */
  final case class Ready(operation: QueryOperation, researcherIds: Vector[String])
      extends OperationReadiness

  /** At least one name is not resolved: abstain and show the candidates. */
  final case class NeedsClarification(operation: QueryOperation, blocked: Vector[NameOutcome])
      extends OperationReadiness

  /** Two different names resolved to the same researcher where the operation needs distinct ones.
    */
  final case class SameResearcher(operation: QueryOperation, researcherId: String)
      extends OperationReadiness

  /** The operation is outside this release (INSTITUTION_FILTER). */
  final case class NotSupported(operation: QueryOperation, reason: String)
      extends OperationReadiness

/** The resolver stage's result.
  *
  * @param outcomes
  *   one per name of `plan.researcherNames`, in that order
  * @param evidence
  *   IDENTITY_MATCH items for the bundle: one per candidate of every Resolved, Ambiguous and
  *   IdentityUncertain name, and one NOT_FOUND item per name with no candidate; distinct by
  *   evidence ID
  * @param graphCalls
  *   read-port calls made (bounded: each name makes one name or ID lookup, and an ambiguous name
  *   adds at most one coauthor read per candidate)
  * @param audit
  *   the `QueryStage.Resolve` audit (no model fields)
  */
final case class ResolutionReport(
    outcomes: Vector[NameOutcome],
    evidence: Vector[EvidenceItem],
    readiness: Vector[OperationReadiness],
    graphCalls: Int,
    audit: StageAudit
):
  def outcomeFor(typedName: String): Option[NameOutcome] = outcomes.find(_.typedName == typedName)
  def ready: Vector[OperationReadiness.Ready] =
    readiness.collect { case r: OperationReadiness.Ready => r }
  def abstaining: Vector[OperationReadiness] =
    readiness.filterNot(_.isInstanceOf[OperationReadiness.Ready])

  /** True when any lookup (or the coauthor context of an ambiguous candidate) failed because the
    * store or graph failed. The pipeline then ends the query as a failure, not an abstention: an
    * outage must not be stored as a terminal answer about the data.
    */
  def infrastructureFailure: Boolean = outcomes.exists {
    case l: NameOutcome.LookupFailed => l.error.infrastructure
    case a: NameOutcome.Ambiguous =>
      a.candidates.exists(_.coauthors match
        case u: CoauthorContext.Unavailable => u.infrastructure
        case _ => false)
    case _ => false
  }

/** ResearcherResolverAgent: names to canonical researcher IDs, over the graph read port only (no
  * model, no vector similarity, no new query text).
  *
  * Per name: a name that is already a `scr:v2` researcher ID is looked up exactly
  * (`GraphReadPort.researcher`); any other name is normalized with the core
  * [[NameNormalization.lookupKey]] (the same function that produced the stored `normalizedName`)
  * and read with `candidatesByNormalizedName`, limited to `runtime.resolver_max_candidates`.
  *
  * Outcome rules, in order:
  *   1. no candidate: NotFound;
  *   2. more than one candidate, or the list was cut: Ambiguous (all candidates, nothing chosen);
  *   3. one candidate, list not cut, accepted-linked: Resolved, confidence High;
  *   4. one candidate, list not cut, a lone single-mention identity (NO_CANDIDATE or REJECTED_ONLY,
  *      with consistent mention statuses): Resolved, confidence Low (D-03 item 3);
  *   5. any other single candidate (CONFLICT_CANDIDATE, UNRESOLVED_CANDIDATE,
  *      LINKED_WITH_INTERNAL_DISAGREEMENT, mixed statuses): IdentityUncertain.
  * Mention counts, confidences and display names are shown, never used to choose.
  */
final class ResearcherResolverAgent(
    graph: GraphReadPort,
    limits: RuntimeLimits,
    nanoTime: () => Long = () => System.nanoTime()
):
  import ResearcherResolverAgent.*

  private def maxCandidates: Int = limits.runtime.resolverMaxCandidates

  private final class Counter:
    var calls = 0
    def tick(): Unit = calls += 1

  def resolve(plan: QueryPlan, run: RunContext): ResolutionReport =
    val start = nanoTime()
    val counter = new Counter
    val window = plan.windows.headOption
    val outcomes = plan.researcherNames.map(resolveName(_, window, counter))
    val evidence = outcomes.flatMap(evidenceOf(_, run)).foldLeft(Vector.empty[EvidenceItem]) {
      (acc, e) => if acc.exists(_.evidenceId == e.evidenceId) then acc else acc :+ e
    }
    val byName = outcomes.map(o => o.typedName -> o).toMap
    ResolutionReport(
      outcomes,
      evidence,
      plan.operations.map(readinessOf(plan, _, byName)),
      counter.calls,
      StageAudit(
        QueryStage.Resolve,
        math.max(0L, (nanoTime() - start) / 1000000L),
        0,
        None,
        None,
        None,
        None,
        None,
        None
      )
    )

  /** Resolves one name. `window` is used only for the coauthor context of ambiguous candidates. */
  def resolveName(name: String, window: Option[YearWindow]): NameOutcome =
    resolveName(name, window, new Counter)

  private def guarded[A](f: => Either[StorageError, A]): Either[ResolverError, A] =
    try f.left.map(ResolverError.from)
    catch
      case NonFatal(e) =>
        Left(ResolverError.Invalid(s"the read port threw ${e.getClass.getSimpleName}"))

  private def resolveName(name: String, window: Option[YearWindow], counter: Counter): NameOutcome =
    if name != null && ResearcherId.isAnchored(name) then byId(name, counter)
    else
      val key = if name == null then "" else NameNormalization.lookupKey(name)
      if key.isEmpty then NameOutcome.Unusable(name, "the name has no letters or digits")
      else if key.length > GraphQueryLimits.MaxNormalizedNameChars then
        NameOutcome.Unusable(name, "the name is longer than a personal name can be")
      else
        counter.tick()
        guarded(graph.candidatesByNormalizedName(MentionsByNormalizedNameQuery(
          key,
          maxCandidates
        ))) match
          case Left(_: ResolverError.Absent) => NameOutcome.NotFound(name, key)
          case Left(e) => NameOutcome.LookupFailed(name, key, e)
          case Right(found) =>
            val candidates = found.candidates.map(fromName)
            if candidates.isEmpty && !found.truncated then NameOutcome.NotFound(name, key)
            else if candidates.size > 1 || found.truncated then
              NameOutcome.Ambiguous(
                name,
                key,
                if found.truncated then AmbiguityReason.ListTruncated
                else AmbiguityReason.MultipleCandidates,
                candidates.map(withContext(_, window, counter))
              )
            else
              val c = candidates.head
              val raw = found.candidates.head
              confidenceOf(raw) match
                case Some(conf) =>
                  val withConf = c.copy(identityConfidence = Some(conf))
                  NameOutcome.Resolved(name, key, c.researcherId, withConf)
                case None => NameOutcome.IdentityUncertain(name, key, c, statusesOf(raw))

  private def byId(id: String, counter: Counter): NameOutcome =
    counter.tick()
    guarded(graph.researcher(ResearcherLookup(id, None))) match
      case Left(_: ResolverError.Absent) => NameOutcome.NotFound(id, id)
      case Left(e) => NameOutcome.LookupFailed(id, id, e)
      case Right(None) => NameOutcome.NotFound(id, id)
      case Right(Some(v)) =>
        val c = ResolverCandidate(
          v.researcherId,
          v.displayName,
          v.identityStatus,
          v.identityPolicyVersion,
          v.mentionCount,
          None,
          None,
          BoundedIds(Vector.empty, 0),
          BoundedIds(Vector.empty, 0),
          BoundedIds(Vector.empty, 0),
          CoauthorContext.NotRequested
        )
        if v.identityStatus == AcceptedIdentityStatus then
          NameOutcome.Resolved(
            id,
            id,
            v.researcherId,
            c.copy(identityConfidence = Some(IdentityConfidence.High))
          )
        else if isLowConfidenceSingleMention(v.identityStatus, v.mentionCount, None) then
          NameOutcome.Resolved(
            id,
            id,
            v.researcherId,
            c.copy(identityConfidence = Some(IdentityConfidence.Low(v.identityStatus)))
          )
        else NameOutcome.IdentityUncertain(id, id, c, Vector(v.identityStatus))

  private def fromName(c: NameCandidate): ResolverCandidate = ResolverCandidate(
    c.researcherId,
    c.displayName,
    c.identityStatus,
    c.identityPolicyVersion,
    c.researcherMentionCount,
    Some(c.nameMentionCount),
    Some(c.resolution),
    c.sourceAuthorIds,
    c.orcids,
    c.affiliationIds,
    CoauthorContext.NotRequested
  )

  private def withContext(
      c: ResolverCandidate,
      window: Option[YearWindow],
      counter: Counter
  ): ResolverCandidate = window match
    case None => c
    case Some(w) =>
      counter.tick()
      val ctx = guarded(graph.coauthors(CoauthorsQuery(c.researcherId, w, maxCandidates))) match
        case Left(e) => CoauthorContext.Unavailable(e.code, e.infrastructure)
        case Right(rows) =>
          val sample = rows.map(r =>
            CoauthorSample(
              r.coauthorId,
              r.coauthorName,
              r.link.jointPublicationCount,
              r.link.firstCollaborationYear,
              r.link.lastCollaborationYear
            )
          ).sortBy(s => (-s.jointPublicationCount, s.coauthorId)).take(maxCandidates)
          CoauthorContext.Available(w, sample, rows.size >= maxCandidates)
      c.copy(coauthors = ctx)

  private def readinessOf(
      plan: QueryPlan,
      op: QueryOperation,
      byName: Map[String, NameOutcome]
  ): OperationReadiness =
    if op == QueryOperation.InstitutionFilter then
      OperationReadiness.NotSupported(op, InstitutionNotSupported)
    else
      val names =
        plan.targets.find(_.operation == op).map(_.researcherNames).getOrElse(Vector.empty)
      val outcomes = names.map(n =>
        byName.getOrElse(n, NameOutcome.Unusable(n, "the name is not in the plan's name list"))
      )
      val blocked = outcomes.filterNot(_.isInstanceOf[NameOutcome.Resolved])
      if blocked.nonEmpty then OperationReadiness.NeedsClarification(op, blocked)
      else
        val ids = outcomes.collect { case r: NameOutcome.Resolved => r.researcherId }
        val needsDistinct =
          op == QueryOperation.ShortestPath || op == QueryOperation.CommunityComparison
        ids.diff(ids.distinct).headOption match
          case Some(dup) if needsDistinct => OperationReadiness.SameResearcher(op, dup)
          case _ => OperationReadiness.Ready(op, ids)

  // ---------------------------------------------------------------- evidence

  private def evidenceOf(o: NameOutcome, run: RunContext): Vector[EvidenceItem] = o match
    case r: NameOutcome.Resolved =>
      Vector(identityEvidence(
        run,
        r.typedName,
        r.lookupKey,
        "RESOLVED",
        Some(r.candidate),
        1,
        false
      ))
    case a: NameOutcome.Ambiguous =>
      a.candidates.map(c =>
        identityEvidence(
          run,
          a.typedName,
          a.lookupKey,
          "AMBIGUOUS",
          Some(c),
          a.candidates.size,
          a.reason == AmbiguityReason.ListTruncated
        )
      )
    case u: NameOutcome.IdentityUncertain =>
      Vector(
        identityEvidence(
          run,
          u.typedName,
          u.lookupKey,
          "IDENTITY_UNCERTAIN",
          Some(u.candidate),
          1,
          false
        )
      )
    case n: NameOutcome.NotFound =>
      Vector(identityEvidence(run, n.typedName, n.lookupKey, "NOT_FOUND", None, 0, false))
    case _ => Vector.empty

  private def idsJson(b: BoundedIds): ujson.Value =
    ujson.Obj(
      "values" -> ujson.Arr.from(b.values.map(ujson.Str(_))),
      "totalDistinct" -> ujson.Num(b.totalDistinct.toDouble)
    )

  private def identityEvidence(
      run: RunContext,
      typedName: String,
      lookupKey: String,
      outcome: String,
      candidate: Option[ResolverCandidate],
      candidateCount: Int,
      listTruncated: Boolean
  ): EvidenceItem =
    val byIdLookup = ResearcherId.isAnchored(typedName)
    val candidateJson: ujson.Value = candidate.fold[ujson.Value](ujson.Null) { c =>
      val base = ujson.Obj(
        "researcherId" -> c.researcherId,
        "displayName" -> c.displayName,
        "identityStatus" -> c.identityStatus,
        "identityPolicyVersion" -> c.identityPolicyVersion,
        "researcherMentionCount" -> ujson.Num(c.researcherMentionCount.toDouble),
        "nameMentionCount" -> c.nameMentionCount.fold[ujson.Value](ujson.Null)(n =>
          ujson.Num(n.toDouble)
        ),
        "resolutionStatuses" -> c.resolution.fold[ujson.Value](ujson.Null)(r =>
          ujson.Arr.from(r.statuses.map(ujson.Str(_)))
        ),
        "matchOutcomes" -> c.resolution.fold[ujson.Value](ujson.Null)(r =>
          ujson.Arr.from(r.outcomes.map(ujson.Str(_)))
        ),
        "resolutionPolicyVersions" -> c.resolution.fold[ujson.Value](ujson.Null)(r =>
          ujson.Arr.from(r.policyVersions.map(ujson.Str(_)))
        ),
        "minConfidence" -> c.resolution.fold[ujson.Value](ujson.Null)(r =>
          ujson.Num(r.minConfidence)
        ),
        "maxConfidence" -> c.resolution.fold[ujson.Value](ujson.Null)(r =>
          ujson.Num(r.maxConfidence)
        ),
        "sourceAuthorIds" -> idsJson(c.sourceAuthorIds),
        "orcids" -> idsJson(c.orcids),
        "affiliationIds" -> idsJson(c.affiliationIds)
      )
      c.identityConfidence.foreach { k =>
        base(ResearcherResolverAgent.ConfidenceAttribute) = k.level
        base(ResearcherResolverAgent.ConfidenceBasisAttribute) = k.basis
      }
      base
    }
    val facts = ujson.Obj(
      "kind" -> "identity-resolution",
      "typedName" -> typedName,
      "lookupKind" -> (if byIdLookup then "researcher-id" else "normalized-name"),
      "lookupKey" -> lookupKey,
      "normalizationVersion" -> NameNormalization.normalizationVersion,
      "outcome" -> outcome,
      "candidateCount" -> ujson.Num(candidateCount.toDouble),
      "listTruncated" -> listTruncated,
      "graphRunId" -> run.runId,
      "candidate" -> candidateJson
    )
    val text = ujson.write(facts)
    val hash = ContentHash.of(text)
    val basis = candidate.fold(s"name:$lookupKey")(_.researcherId)
    val id = EvidenceId.of(EvidenceType.IdentityMatch, basis, run.runId, Some(hash)).fold(
      m => throw new IllegalStateException(s"cannot derive an evidence ID: $m"),
      identity
    )
    EvidenceItem(
      evidenceId = id,
      evidenceType = EvidenceType.IdentityMatch,
      workId = None,
      subjectIds = candidate.map(_.researcherId).toVector,
      sourceUri = s"graph:neptune/run/${run.runId}/identity/${candidate.fold(s"name/$lookupKey")(
          c => s"researcher/${c.researcherId}"
        )}",
      chunkId = None,
      graphPath = None,
      score = None,
      text = Some(text),
      textHash = Some(hash),
      attributes = Map(
        "lookupKind" -> (if byIdLookup then "researcher-id" else "normalized-name"),
        "lookupKey" -> lookupKey,
        "normalizationVersion" -> NameNormalization.normalizationVersion,
        "resolutionOutcome" -> outcome,
        "candidateCount" -> candidateCount.toString,
        "listTruncated" -> listTruncated.toString,
        "graphRunId" -> run.runId
      ) ++ candidate.toVector.flatMap(c =>
        Vector(
          "identityStatus" -> c.identityStatus,
          "researcherMentionCount" -> c.researcherMentionCount.toString
        ) ++ c.identityConfidence.toVector.flatMap(k =>
          Vector(
            ResearcherResolverAgent.ConfidenceAttribute -> k.level,
            ResearcherResolverAgent.ConfidenceBasisAttribute -> k.basis
          )
        ) ++ c.resolution.toVector.flatMap(r =>
          Vector(
            "resolutionStatuses" -> r.statuses.mkString(","),
            "matchOutcomes" -> r.outcomes.mkString(","),
            "minConfidence" -> r.minConfidence.toString,
            "maxConfidence" -> r.maxConfidence.toString
          )
        )
      ),
      provenance = Provenance(
        SourceType.Scholarchain,
        candidate.fold(s"name:$lookupKey")(_.researcherId),
        run.snapshot,
        run.runId,
        RecordKind.Evidence.current,
        candidate.map(_.identityPolicyVersion).filter(IdSyntax.isVersionToken),
        None,
        None,
        Some(hash)
      )
    )
end ResearcherResolverAgent

object ResearcherResolverAgent:
  /** The researcher `identityStatus` that means every mention was linked with accepted matches. */
  val AcceptedIdentityStatus: String = "LINKED"

  /** The mention `resolutionStatus` and `matchOutcome` that mean the same. */
  val AcceptedResolutionStatus: String = "LINKED"
  val AcceptedOutcome: String = "ACCEPTED"

  val InstitutionNotSupported: String =
    "institution filtering is not supported by this release"

  /** The accepted-linked test, from the facts storage returns: the researcher's identity status is
    * LINKED, every resolution status of the name's mentions is LINKED, and every match outcome is
    * ACCEPTED. A LINKED_WITH_INTERNAL_DISAGREEMENT researcher, a CONFLICT / UNRESOLVED / REJECTED
    * candidate, and a single mention with no candidate (NO_CANDIDATE) all fail it.
    */
  def isAcceptedLinked(c: NameCandidate): Boolean =
    c.identityStatus == AcceptedIdentityStatus &&
      c.resolution.statuses.nonEmpty && c.resolution.statuses.forall(
        _ == AcceptedResolutionStatus
      ) &&
      c.resolution.outcomes.nonEmpty && c.resolution.outcomes.forall(_ == AcceptedOutcome)

  /** Evidence attribute keys of the identity confidence (set only for a resolved identity). */
  val ConfidenceAttribute: String = "identityConfidence"
  val ConfidenceBasisAttribute: String = "identityConfidenceBasis"

  /** The researcher identity statuses of a lone single-mention author (decision D-03 item 3). */
  val LowConfidenceStatuses: Set[String] = Set("NO_CANDIDATE", "REJECTED_ONLY")

  /** The mention `matchOutcome` Spark writes for every unlinked mention (Identity.scala, the
    * `matchOutcome` column: ACCEPTED when the cluster has more than one mention, UNRESOLVED
    * otherwise). It is UNRESOLVED for NO_CANDIDATE and REJECTED_ONLY alike; the REJECTED decision
    * is visible only in the mention status.
    */
  val SparkUnlinkedOutcome: String = "UNRESOLVED"

  /** The Q-R1 rule, in one place (decision D-03 item 3), for the real Spark contract. A researcher
    * is a low-confidence single-mention identity exactly when its identity status is NO_CANDIDATE
    * or REJECTED_ONLY, it has one mention, and, where the mention facts are known, every mention
    * status equals that identity status and every match outcome is UNRESOLVED (and there is at
    * least one of each). Spark produces nothing else for these two statuses, so mixed statuses (for
    * example LINKED with a REJECTED_ONLY mention) and any other outcome stay uncertain.
    * `mentionFacts` is None for the exact-ID lookup, whose view carries no mention-level facts.
    */
  def isLowConfidenceSingleMention(
      identityStatus: String,
      mentionCount: Long,
      mentionFacts: Option[ResolutionSummary]
  ): Boolean =
    LowConfidenceStatuses.contains(identityStatus) && mentionCount == 1L &&
      mentionFacts.forall(r =>
        r.statuses.nonEmpty && r.statuses.forall(_ == identityStatus) &&
          r.outcomes.nonEmpty && r.outcomes.forall(_ == SparkUnlinkedOutcome)
      )

  def isLowConfidenceSingleMention(c: NameCandidate): Boolean =
    isLowConfidenceSingleMention(c.identityStatus, c.researcherMentionCount, Some(c.resolution))

  /** The confidence a sole, uncut candidate resolves with, or None when it stays uncertain. */
  def confidenceOf(c: NameCandidate): Option[IdentityConfidence] =
    if isAcceptedLinked(c) then Some(IdentityConfidence.High)
    else if isLowConfidenceSingleMention(c) then Some(IdentityConfidence.Low(c.identityStatus))
    else None

  private def statusesOf(c: NameCandidate): Vector[String] =
    (Vector(c.identityStatus) ++ c.resolution.statuses ++ c.resolution.outcomes).distinct
end ResearcherResolverAgent
