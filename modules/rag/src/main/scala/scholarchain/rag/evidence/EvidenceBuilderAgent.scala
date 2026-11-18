package scholarchain.rag.evidence

import java.nio.charset.StandardCharsets.UTF_8

import scala.collection.mutable

import scholarchain.core.config.RagBounds
import scholarchain.core.ids.{
  BundleId,
  CanonicalOrder,
  ContentHash,
  EvidenceId,
  IdSyntax,
  SnapshotLabel
}
import scholarchain.core.model.{
  EvidenceBundle,
  EvidenceItem,
  EvidenceType,
  Provenance,
  QueryOperation,
  RecordKind,
  SourceType
}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.rag.graph.{GraphEvidence, OperationResult, RetrievalReport, WindowExpansion}
import scholarchain.rag.pipeline.{FrontEndResult, RunContext, RuntimeLimits}
import scholarchain.rag.plan.UnsupportedOperation
import scholarchain.rag.resolve.{NameOutcome, OperationReadiness}
import scholarchain.rag.semantic.{
  SemanticContextBuilder,
  SemanticEntry,
  SemanticIndexSelection,
  SemanticReport,
  UpstreamCheck
}
import scholarchain.storage.dynamodb.EvidenceBundles

/** Everything the evidence builder reads. All of it is typed output of earlier stages.
  *
  * @param planned
  *   the plan (its `queryId` is the incarnation ID `qi:v1:...` from `QuerySessions.begin`) and the
  *   resolver's decisions
  * @param retrieval
  *   the deterministic report of step 9b; None if that stage did not run or failed
  * @param semantic
  *   the semantic report of step 9c ([[SemanticReport.Empty]] if no semantic operation was asked)
  * @param run
  *   the graph run and snapshot of the query (provenance of the bundle)
  */
final case class EvidenceInput(
    planned: FrontEndResult.Planned,
    retrieval: Option[RetrievalReport],
    semantic: SemanticReport,
    run: RunContext
)

/** Why a semantic item is not in the bundle. */
enum DropReason(val wire: String):
  /** The item count bound (`runtime.max_semantic_evidence_items`, `rag.semantic_max_items`). */
  case CountBound extends DropReason("COUNT_BOUND")

  /** The total text bound (`rag.semantic_max_total_chars`). */
  case TotalCharsBound extends DropReason("TOTAL_CHARS_BOUND")

  /** The stored bundle holds at most `EvidenceBundles.Bounds.MaxEvidenceItems` items; graph
    * evidence has priority.
    */
  case BundleCeiling extends DropReason("BUNDLE_CEILING")

  /** Every operation that asked for the item abstains, so the context has no use. */
  case OperationNotAnswered extends DropReason("OPERATION_NOT_ANSWERED")

  /** The item failed a check (see `detail`). */
  case ItemInvalid extends DropReason("ITEM_INVALID")

final case class DroppedSemantic(summaryId: String, reason: DropReason, detail: String)

/** What the builder decided for one operation, for the answer stage. */
sealed trait OperationStatus

object OperationStatus:
  /** The operation's graph evidence is in the bundle. */
  case object Evidenced extends OperationStatus

  /** The operation is answered by descriptive context only (TOPIC_FILTER, SEMANTIC_EXPLANATION).
    * `evidenceIds` may be empty: then no context was found, which the answer states.
    */
  case object ContextOnly extends OperationStatus

  /** The resolver did not resolve every name: the answer abstains and shows the candidates. */
  final case class NotReady(readiness: OperationReadiness) extends OperationStatus

  /** INSTITUTION_FILTER: an explicit not-supported abstention. */
  final case class NotSupported(reason: String) extends OperationStatus

  /** The evidence the operation needs does not fit `runtime.max_graph_evidence_items` (or the
    * stored bundle ceiling). The operation abstains: it is never answered from part of its
    * evidence.
    */
  final case class EvidenceOverBudget(needed: Int, available: Int) extends OperationStatus

  /** An evidence item of the operation failed a check (for example a METRIC without
    * `metricVersion`). The operation abstains; none of its items is in the bundle.
    */
  final case class EvidenceRefused(problems: Vector[String]) extends OperationStatus

  /** No deterministic report exists for the operation (the stage failed or did not run). */
  final case class NoGraphRetrieval(reason: String) extends OperationStatus

  /** The deterministic stage ran and produced no evidence item (see its typed result). */
  final case class NoEvidence(reason: String) extends OperationStatus

/** The evidence of one operation, as IDs into the bundle.
  *
  * @param identityIds
  *   IDENTITY_MATCH items of the operation's names (graph list)
  * @param graphIds
  *   the operation's graph evidence (graph list)
  * @param semanticIds
  *   the descriptive context that serves the operation (semantic list)
  */
final case class OperationEvidence(
    operation: QueryOperation,
    status: OperationStatus,
    readiness: Option[OperationReadiness],
    identityIds: Vector[String],
    graphIds: Vector[String],
    semanticIds: Vector[String]
):
  def graphEvidenceIds: Vector[String] = (identityIds ++ graphIds).distinct
  def answerable: Boolean = status match
    case OperationStatus.Evidenced | OperationStatus.ContextOnly => true
    case _ => false

/** The bounds one bundle was built under (all from configuration or from storage's bundle limit).
  */
final case class BuilderBounds(
    maxGraphEvidenceItems: Int,
    maxSemanticEvidenceItems: Int,
    semanticMaxItems: Int,
    semanticMaxItemChars: Int,
    semanticMaxTotalChars: Int,
    bundleItemCeiling: Int
):
  /** Graph evidence may use at most this many items. */
  def graphCeiling: Int = math.min(maxGraphEvidenceItems, bundleItemCeiling)

  /** Semantic items count bound before the shared bundle ceiling. */
  def semanticCountBound: Int = math.min(maxSemanticEvidenceItems, semanticMaxItems)

/** The two runs of one query, recorded separately. */
final case class BundleRuns(
    graphRunId: String,
    vectorRunId: Option[String],
    upstream: UpstreamCheck
)

/** A semantic call that failed (after the port's bounded retries) for a reason other than a model
  * mismatch (which stays typed in [[SemanticReport.modelMismatch]]). Recorded with the build so
  * that an outage of the semantic tier is told apart from "no context found" (D-C1). Closed,
  * ASCII-only fields: no store or provider text.
  *
  * @param operations
  *   the plan operations the failed call served
  * @param index
  *   the document type of the index the call queried
  * @param stage
  *   `embed` or `query`
  */
final case class SemanticFailure(operations: Vector[QueryOperation], index: String, stage: String)

/** The builder's result: the bundle plus what the answer stage needs.
  *
  * @param operations
  *   one entry per plan operation, in plan order
  * @param unsupported
  *   the plan's unsupported operations (INSTITUTION_FILTER or listed institutions)
  * @param contextOnly
  *   the plan's context-only operations
  * @param dropped
  *   semantic items left out of the bundle, in the order they were considered
  * @param withheld
  *   count of semantic items withheld because the vector run does not match the graph run
  * @param metricVersions
  *   the distinct metric versions of the METRIC and COMMUNITY items in the bundle
  * @param topicIds
  *   topic IDs used as the context-only topic filter
  * @param windowExpansion
  *   set when the question gave no window and the served windows were used (decision D-03 item 6);
  *   the answer states it
  */
final case class EvidenceBuildResult(
    bundle: EvidenceBundle,
    operations: Vector[OperationEvidence],
    unsupported: Vector[UnsupportedOperation],
    contextOnly: Vector[QueryOperation],
    runs: BundleRuns,
    dropped: Vector[DroppedSemantic],
    withheld: Int,
    metricVersions: Vector[String],
    topicIds: Vector[String],
    bounds: BuilderBounds,
    windowExpansion: Option[WindowExpansion] = None,
    semanticFailures: Vector[SemanticFailure] = Vector.empty
):
  def operation(op: QueryOperation): Option[OperationEvidence] = operations.find(_.operation == op)

  /** Operations the answer may state, with their evidence. */
  def answerable: Vector[OperationEvidence] = operations.filter(_.answerable)

  /** Operations that abstain, with the reason in `status`. */
  def abstaining: Vector[OperationEvidence] = operations.filterNot(_.answerable)

/** Why no bundle was built. */
sealed trait BuildError:
  def message: String

object BuildError:
  final case class InvalidInput(message: String) extends BuildError

  /** The deterministic report is of another graph run than the query's. */
  final case class RunMismatch(expected: String, actual: String) extends BuildError:
    def message: String = s"the retrieval report is of run $actual, the query is on run $expected"

  /** Two items have the same evidence ID and different content: an ID is never reused. */
  final case class ConflictingEvidence(evidenceId: String) extends BuildError:
    def message: String = s"evidence $evidenceId occurs twice with different content"

  /** The bundle failed core validation or storage's bundle check. */
  final case class InvalidBundle(problems: Vector[String]) extends BuildError:
    def message: String = s"the evidence bundle is invalid: ${problems.mkString("; ")}"

/** Checks of one evidence item, in one place so tests and the builder use the same rules. */
object EvidenceChecks:
  /** Attribute key of the metric version (the same key `MetricGuard` reads). */
  val MetricVersionAttribute: String = scholarchain.rag.verify.MetricGuard.MetricVersionAttribute

  private def utf8(s: String): Int = s.getBytes(UTF_8).length

  private def plain(s: String, maxBytes: Int): Boolean =
    s != null && s.trim.nonEmpty && !s.exists(c => c < ' ' || c == 0x7f) && utf8(s) <= maxBytes

  /** Problems of an item that belongs in the GRAPH list (`expectSemantic = false`) or in the
    * SEMANTIC list. Covered: core validation (IDs, provenance, text hash equal to the hash of the
    * text); the list the item's type belongs to; a METRIC item without a non-blank `metricVersion`
    * attribute; storage's per-item bundle bounds (subjects, path nodes, attributes, source URI,
    * snapshot label). An empty result means the item may enter the bundle.
    */
  def problems(item: EvidenceItem, expectSemantic: Boolean): Vector[String] =
    if item == null then Vector("evidence item is missing")
    else
      val core =
        Validation.validate(item).fold(_.map(_.toString), _ => Vector.empty[String])
      val placement =
        if item.evidenceType.isSemantic && !expectSemantic then
          Vector(s"${item.evidenceType.wire} is semantic context, not graph evidence")
        else if !item.evidenceType.isSemantic && expectSemantic then
          Vector(s"${item.evidenceType.wire} is graph evidence, not semantic context")
        else Vector.empty
      core ++ placement ++ metricVersionRule(item) ++ storageProblems(item)

  /** The metric-version rule, in one place (decision D-03 item 4, Q-R2).
    *
    * A METRIC item without a non-blank `metricVersion` attribute is refused (its operation
    * abstains). The one exemption is the "no publications in the window" item, recognised by its
    * evidence kind `ZERO_PUBLICATIONS` and by nothing else (a missing attribute never exempts an
    * item). Such an item has no stored metric version, so it must carry what makes it traceable:
    * the graph run ID (attribute `graphRunId`, equal to the run of its provenance), the window (a
    * `startYear-endYear` key), and the statement P = 0 (`publicationCount` equal to 0). Any of
    * these missing is a refusal. The verifier lets the item support only a P = 0 claim in that
    * window (`ClaimVerifier`, `MetricGuard`).
    */
  def metricVersionRule(item: EvidenceItem): Vector[String] =
    if item.evidenceType != EvidenceType.Metric then Vector.empty
    else if item.attributes.get(GraphEvidence.KindAttribute).contains(ZeroPublicationsKind) then
      zeroPublicationsProblems(item)
    else if !item.attributes.get(MetricVersionAttribute).exists(_.trim.nonEmpty) then
      Vector(
        s"METRIC evidence ${item.evidenceId} has no $MetricVersionAttribute attribute; it is refused, not defaulted"
      )
    else Vector.empty

  /** The evidence kind of the P = 0 item (the only metric-version exemption). */
  val ZeroPublicationsKind: String = GraphEvidence.Kind.ZeroPublications

  private val WindowKey = "[0-9]{1,4}-[0-9]{1,4}".r

  /** The one test of a P = 0 item, shared by the builder (`metricVersionRule`) and the verifier's
    * `MetricGuard`, so the two cannot drift: a METRIC item of kind ZERO_PUBLICATIONS with a run, a
    * `startYear-endYear` window key, and publicationCount 0.
    */
  def isZeroPublicationsItem(item: EvidenceItem): Boolean =
    item != null && item.evidenceType == EvidenceType.Metric &&
      item.attributes.get(GraphEvidence.KindAttribute).contains(ZeroPublicationsKind) &&
      zeroPublicationsProblems(item).isEmpty

  private def zeroPublicationsProblems(item: EvidenceItem): Vector[String] =
    val at = s"ZERO_PUBLICATIONS evidence ${item.evidenceId}"
    val runOk = item.attributes.get("graphRunId").exists(r =>
      r.trim.nonEmpty && r == item.provenance.runId
    )
    val windowOk = item.attributes.get("window").exists(w => WindowKey.matches(w))
    val zeroOk = item.attributes.get("publicationCount").contains("0")
    Vector(
      Option.when(!runOk)(
        s"$at has no graphRunId attribute equal to its run; the P = 0 statement is refused without its run"
      ),
      Option.when(!windowOk)(
        s"$at has no window attribute; the P = 0 statement is refused without its window"
      ),
      Option.when(!zeroOk)(s"$at does not state publicationCount 0")
    ).flatten

  private def storageProblems(e: EvidenceItem): Vector[String] =
    val b = EvidenceBundles.Bounds
    val at = s"evidence ${e.evidenceId}"
    val out = Vector.newBuilder[String]
    if e.subjectIds.size > b.MaxSubjectIds then
      out += s"$at: more than ${b.MaxSubjectIds} subject IDs"
    if e.graphPath.exists(_.size > b.MaxGraphPathNodes) then
      out += s"$at: more than ${b.MaxGraphPathNodes} graph path nodes"
    if !plain(e.sourceUri, b.MaxSourceUriBytes) then
      out += s"$at: source URI is too long or has a control character"
    if e.attributes.size > b.MaxAttributes then
      out += s"$at: ${e.attributes.size} attributes, more than ${b.MaxAttributes}"
    e.attributes.toVector.sortBy(_._1).foreach { (k, v) =>
      if k == null || k.isEmpty || utf8(k) > b.MaxAttributeNameBytes then
        out += s"$at: an attribute name is empty or over ${b.MaxAttributeNameBytes} bytes"
      if v == null || utf8(v) > b.MaxAttributeValueBytes then
        out += s"$at: attribute ${k} is over ${b.MaxAttributeValueBytes} bytes"
    }
    if !SnapshotLabel.isValidSet(e.provenance.snapshot) then
      out += s"$at: provenance snapshot is not a snapshot label"
    out.result()

/** SEMANTIC_CONTEXT evidence items. */
object SemanticEvidence:
  val Kind: String = "SEMANTIC_CONTEXT"
  val KindAttribute: String = "evidenceKind"
  val UsageAttribute: String = "usage"
  val ScoreKindAttribute: String = "scoreKind"
  val ScoreKind: String = "vector-distance"

  def evidenceType(documentType: String): EvidenceType =
    if documentType == "researcher-profile" then EvidenceType.Profile else EvidenceType.TextChunk

  /** The bundle item of a context entry. `shown` is the text the item carries (a prefix of the
    * verified text when a bound cut it): `text` is `shown` and `textHash` is the hash of `shown`,
    * so the item is self-consistent; the hash of the FULL verified text is the `fullTextHash`
    * attribute. The vector score is the vector DISTANCE (smaller is nearer); it is retrieval rank
    * information, never a confidence and never evidence of a metric.
    */
  def item(entry: SemanticEntry, shown: String, rank: Int): Either[String, EvidenceItem] =
    val it = entry.item
    val shownHash = ContentHash.of(shown)
    val tpe = evidenceType(it.documentType)
    EvidenceId.of(tpe, it.summaryId, it.runId, Some(shownHash)).map { id =>
      EvidenceItem(
        evidenceId = id,
        evidenceType = tpe,
        workId = None,
        subjectIds = Vector(it.entityId),
        sourceUri = it.textRef,
        chunkId = Some(it.summaryId),
        graphPath = None,
        score = Some(it.distance),
        text = Some(shown),
        textHash = Some(shownHash),
        attributes = Map(
          KindAttribute -> Kind,
          UsageAttribute -> scholarchain.rag.semantic.SemanticContext.UsageContextOnly,
          ScoreKindAttribute -> ScoreKind,
          "indexKind" -> entry.kind.wire,
          "documentType" -> it.documentType,
          "entityId" -> it.entityId,
          "vectorRunId" -> it.runId,
          "snapshotId" -> entry.snapshotId,
          "embeddingModel" -> it.embeddingModel,
          "rank" -> rank.toString,
          "truncated" -> (shown.length < it.text.length || it.truncated).toString,
          "fullTextHash" -> it.textHash,
          "operations" -> entry.operations.map(_.wire).mkString(",")
        ) ++ it.window.map("windowKey" -> _),
        provenance = Provenance(
          SourceType.Scholarchain,
          it.summaryId,
          entry.snapshotId,
          it.runId,
          RecordKind.Evidence.current,
          None,
          None,
          None,
          Some(shownHash)
        )
      )
    }

/** EvidenceBuilderAgent: one bounded core [[EvidenceBundle]] per query. No LLM, no store call.
  *
  * Separation (law 4). `graphEvidence` holds IDENTITY_MATCH items of the resolver and the
  * deterministic items of step 9b; `semanticContext` holds the step 9c items. An item's
  * `evidenceType.isSemantic` decides its list, and an item in the wrong list is refused. A vector
  * hit never enters `graphEvidence`; a metric-looking number in a vector text stays a text.
  *
  * Identity. `bundleId = BundleId.of(queryId, evidence IDs)` with the plan's `queryId`: the
  * incarnation ID `qi:v1:...` that storage's `QuerySessions.begin` returned (the pipeline supplies
  * it; never the session ID). Scores and other content are not part of the ID, so the same evidence
  * for another query has another bundle ID, and the same evidence with another score has the same
  * ID and other content (storage then reports a conflict rather than overwriting).
  *
  * Bounds (all configuration; none in code):
  *   - graph evidence: `runtime.max_graph_evidence_items`, and storage's per-bundle ceiling;
  *   - semantic evidence: `runtime.max_semantic_evidence_items`, `rag.semantic_max_items`,
  *     `rag.semantic_max_item_chars`, `rag.semantic_max_total_chars`.
  * Drop policy. Operations are taken in plan order; an operation whose evidence does not fit is
  * marked `EvidenceOverBudget` and contributes nothing (never part of its evidence). Semantic
  * context is considered AFTER the graph evidence, nearest first (distance, then summary ID), and
  * is the part that is cut: by item count, by total characters, and by the bundle ceiling. Every
  * cut is recorded in `dropped`.
  *
  * Refusals. An item with a METRIC type and no `metricVersion` attribute, an invalid item, a graph
  * item of another run, or an item in the wrong list makes its operation `EvidenceRefused`. Two
  * items with one ID and different content are a [[BuildError.ConflictingEvidence]] (the whole
  * build is refused: an ID collision means a defect upstream). Equal duplicates collapse.
  *
  * The bundle is checked with core validation and `EvidenceBundles.check` (the check the recorder
  * runs), so a built bundle is storable.
  */
final class EvidenceBuilderAgent(limits: RuntimeLimits, rag: RagBounds):

  val bounds: BuilderBounds = BuilderBounds(
    limits.runtime.maxGraphEvidenceItems,
    limits.runtime.maxSemanticEvidenceItems,
    rag.semanticMaxItems,
    rag.semanticMaxItemChars,
    rag.semanticMaxTotalChars,
    EvidenceBundles.Bounds.MaxEvidenceItems
  )

  def build(in: EvidenceInput): Either[BuildError, EvidenceBuildResult] =
    val plan = in.planned.planned.plan
    if plan.queryId == null || plan.queryId.trim.isEmpty then
      Left(BuildError.InvalidInput("the plan has no query ID"))
    else if in.run == null || in.run.runId.trim.isEmpty then
      Left(BuildError.InvalidInput("the graph run is missing"))
    else
      in.retrieval.filter(_.runId != in.run.runId) match
        case Some(r) => Left(BuildError.RunMismatch(in.run.runId, r.runId))
        case None => assemble(in)

  private def namesOf(plan: scholarchain.core.model.QueryPlan, op: QueryOperation): Vector[String] =
    val own = plan.targets.find(_.operation == op).map(_.researcherNames).getOrElse(Vector.empty)
    if own.nonEmpty then own
    else if SemanticIndexSelection.ContextOnlyOperations.contains(op) then plan.researcherNames
    else Vector.empty

  private def lookupKeyOf(o: NameOutcome): Option[String] = o match
    case r: NameOutcome.Resolved => Some(r.lookupKey)
    case a: NameOutcome.Ambiguous => Some(a.lookupKey)
    case u: NameOutcome.IdentityUncertain => Some(u.lookupKey)
    case n: NameOutcome.NotFound => Some(n.lookupKey)
    case l: NameOutcome.LookupFailed => Some(l.lookupKey)
    case _ => None

  private def distinctStrict(items: Vector[EvidenceItem])
      : Either[BuildError, Vector[EvidenceItem]] =
    val seen = mutable.LinkedHashMap.empty[String, EvidenceItem]
    var conflict: Option[String] = None
    items.foreach { i =>
      seen.get(i.evidenceId) match
        case Some(prior) if prior != i => if conflict.isEmpty then conflict = Some(i.evidenceId)
        case Some(_) => ()
        case None => seen(i.evidenceId) = i
    }
    conflict.fold[Either[BuildError, Vector[EvidenceItem]]](Right(seen.values.toVector))(id =>
      Left(BuildError.ConflictingEvidence(id))
    )

  private def assemble(in: EvidenceInput): Either[BuildError, EvidenceBuildResult] =
    val planned = in.planned.planned
    val plan = planned.plan
    val resolution = in.planned.resolution
    val accepted = mutable.LinkedHashMap.empty[String, EvidenceItem]
    val perOp = Vector.newBuilder[OperationEvidence]
    var failure: Option[BuildError] = None

    plan.operations.foreach { op =>
      if failure.isEmpty then
        val readiness = resolution.readiness.find(_.operation == op)
        val semanticOp = SemanticIndexSelection.ContextOnlyOperations.contains(op)
        def done(
            status: OperationStatus,
            identity: Vector[EvidenceItem] = Vector.empty,
            graph: Vector[EvidenceItem] = Vector.empty
        ): Unit =
          perOp += OperationEvidence(
            op,
            status,
            readiness,
            identity.map(_.evidenceId).distinct,
            graph.map(_.evidenceId).distinct,
            Vector.empty
          )
        readiness match
          case Some(OperationReadiness.NotSupported(_, reason)) =>
            done(OperationStatus.NotSupported(reason))
          case None =>
            done(OperationStatus.NoEvidence("the resolver made no decision for this operation"))
          case Some(r) =>
            val identity =
              namesOf(plan, op).flatMap(n => resolution.outcomeFor(n)).flatMap(lookupKeyOf)
                .distinct.flatMap(k =>
                  resolution.evidence.filter(_.attributes.get("lookupKey").contains(k))
                )
            val graphResult: Either[OperationStatus, Vector[EvidenceItem]] = r match
              case _: OperationReadiness.Ready if semanticOp => Right(Vector.empty)
              case _: OperationReadiness.Ready =>
                in.retrieval match
                  case None =>
                    Left(
                      OperationStatus.NoGraphRetrieval("the deterministic stage produced no report")
                    )
                  case Some(rep) =>
                    rep.results.find(_.operation == op) match
                      case None =>
                        Left(OperationStatus.NoGraphRetrieval(
                          "the deterministic stage has no result for the operation"
                        ))
                      case Some(OperationResult.NotHandled(_, why)) =>
                        Left(OperationStatus.NoEvidence(why))
                      case Some(res) if res.evidence.isEmpty =>
                        val unserved =
                          scholarchain.rag.verify.LimitationBacking.unserved(res).map {
                            (w, served) =>
                              s"window $w is not served by this run (served: ${served.mkString(", ")})"
                          }
                        // the window comes first: the sentence is cut to a fixed length
                        Left(OperationStatus.NoEvidence(
                          if unserved.nonEmpty then unserved.mkString("; ")
                          else
                            "the deterministic result holds no evidence item (see its typed outcome)"
                        ))
                      case Some(res) => Right(res.evidence)
              case _ => Right(Vector.empty) // not ready: only the identity items of its names
            graphResult match
              case Left(status) => done(status)
              case Right(graph) =>
                val needed = distinctStrict(identity ++ graph)
                needed match
                  case Left(e) => failure = Some(e)
                  case Right(items) =>
                    val problems = items.flatMap(i =>
                      EvidenceChecks.problems(i, expectSemantic = false) ++
                        Option.when(i.provenance.runId != in.run.runId)(
                          s"evidence ${i.evidenceId} is of run ${i.provenance.runId}, not the query's graph run ${in.run.runId}"
                        )
                    ).distinct
                    val clash = items.find(i => accepted.get(i.evidenceId).exists(_ != i))
                    if clash.nonEmpty then
                      failure = Some(BuildError.ConflictingEvidence(clash.get.evidenceId))
                    else if problems.nonEmpty then done(OperationStatus.EvidenceRefused(problems))
                    else
                      val fresh = items.filterNot(i => accepted.contains(i.evidenceId))
                      val room = bounds.graphCeiling - accepted.size
                      if fresh.size > room then
                        done(OperationStatus.EvidenceOverBudget(fresh.size, math.max(0, room)))
                      else
                        fresh.foreach(i => accepted(i.evidenceId) = i)
                        val status =
                          if r.isInstanceOf[OperationReadiness.Ready] then
                            if semanticOp then OperationStatus.ContextOnly
                            else OperationStatus.Evidenced
                          else OperationStatus.NotReady(r)
                        done(
                          status,
                          identity.filter(i => items.exists(_.evidenceId == i.evidenceId)),
                          graph
                        )
    }
    failure match
      case Some(e) => Left(e)
      case None => finish(in, accepted.values.toVector, perOp.result())

  private def finish(
      in: EvidenceInput,
      graphItems: Vector[EvidenceItem],
      ops: Vector[OperationEvidence]
  ): Either[BuildError, EvidenceBuildResult] =
    val planned = in.planned.planned
    val plan = planned.plan
    val answered = ops.filter(_.answerable).map(_.operation).toSet

    // semantic context: nearest first, graph evidence has priority for the shared ceiling
    val dropped = Vector.newBuilder[DroppedSemantic]
    val kept = Vector.newBuilder[(SemanticEntry, EvidenceItem)]
    var used = 0
    var count = 0
    val ceilingRoom = bounds.bundleItemCeiling - graphItems.size
    val ordered = in.semantic.entries.sortWith { (a, b) =>
      if a.item.distance != b.item.distance then a.item.distance < b.item.distance
      else CanonicalOrder.compare(a.item.summaryId, b.item.summaryId) < 0
    }
    ordered.foreach { entry =>
      val id = entry.item.summaryId
      def drop(r: DropReason, d: String): Unit = dropped += DroppedSemantic(id, r, d)
      if !entry.operations.exists(answered.contains) then
        drop(DropReason.OperationNotAnswered, "every operation that asked for it abstains")
      else if count >= bounds.semanticCountBound then
        drop(DropReason.CountBound, s"at most ${bounds.semanticCountBound} semantic items")
      else if count >= ceilingRoom then
        drop(
          DropReason.BundleCeiling,
          s"the bundle holds at most ${bounds.bundleItemCeiling} items"
        )
      else
        val room = math.min(bounds.semanticMaxItemChars, bounds.semanticMaxTotalChars - used)
        val shown = SemanticContextBuilder.prefix(entry.item.text, room)
        if room <= 0 || shown.isEmpty then
          drop(
            DropReason.TotalCharsBound,
            s"at most ${bounds.semanticMaxTotalChars} characters in total"
          )
        else
          SemanticEvidence.item(entry, shown, count + 1) match
            case Left(m) => drop(DropReason.ItemInvalid, m)
            case Right(item) =>
              val problems = EvidenceChecks.problems(item, expectSemantic = true)
              if problems.nonEmpty then drop(DropReason.ItemInvalid, problems.mkString("; "))
              else
                kept += ((entry, item))
                used += shown.length
                count += 1
    }
    val keptNow = kept.result()
    val semanticItems = keptNow.map(_._2)
    val withOps = ops.map { o =>
      o.copy(semanticIds =
        keptNow.collect { case (e, i) if e.operations.contains(o.operation) => i.evidenceId }
      )
    }

    val allIds = graphItems.map(_.evidenceId) ++ semanticItems.map(_.evidenceId)
    val resolvedIds = in.planned.resolution.outcomes.collect { case r: NameOutcome.Resolved =>
      r.researcherId
    }.distinct
    val built =
      BundleId.of(plan.queryId, allIds).left.map(m => BuildError.InvalidBundle(Vector(m))).map {
        bid =>
          EvidenceBundle(
            bundleId = bid,
            queryId = plan.queryId,
            researcherIds = resolvedIds,
            graphEvidence = graphItems,
            semanticContext = semanticItems,
            provenance = Provenance(
              SourceType.Scholarchain,
              plan.queryId,
              in.run.snapshot,
              in.run.runId,
              RecordKind.EvidenceBundle.current,
              Option(plan.planVersion).filter(IdSyntax.isVersionToken),
              None,
              None,
              None
            )
          )
      }
    built.flatMap { bundle =>
      val core = Validation.validate(bundle).left.map(es =>
        BuildError.InvalidBundle(es.map(_.toString))
      )
      core.flatMap(_ =>
        EvidenceBundles.check(bundle).left.map(e => BuildError.InvalidBundle(Vector(e.message)))
      ).map { _ =>
        val versions = graphItems.filter(i =>
          i.evidenceType == EvidenceType.Metric || i.evidenceType == EvidenceType.Community
        ).flatMap(i =>
          i.attributes.get("metricVersion").toVector ++
            i.attributes.get("metricVersions").toVector.flatMap(_.split(",").toVector)
        ).filter(_.nonEmpty).distinct.sorted
        EvidenceBuildResult(
          bundle,
          withOps,
          planned.unsupported,
          planned.contextOnly,
          BundleRuns(in.run.runId, in.semantic.vectorRunId, in.semantic.upstream),
          dropped.result(),
          in.semantic.withheld.size,
          versions,
          in.semantic.topicIds,
          bounds,
          in.retrieval.flatMap(_.windowExpansion),
          in.semantic.calls.collect {
            case scholarchain.rag.semantic.CallOutcome.Failed(call, e) if e.mismatch.isEmpty =>
              SemanticFailure(
                call.operations,
                call.kind.documentType,
                if e.stage == "embed" then "embed" else "query"
              )
          }
        )
      }
    }
end EvidenceBuilderAgent
