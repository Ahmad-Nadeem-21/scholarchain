package scholarchain.rag.semantic

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.QueryOperation
import scholarchain.rag.embedding.{ModelMismatch, QueryVector}
import scholarchain.rag.graph.RetrievalStats
import scholarchain.rag.pipeline.{RunContext, RuntimeLimits}
import scholarchain.rag.retrieval.{
  RetrievalDropped,
  RetrievalError,
  SemanticRequest,
  SemanticRetrieval,
  SemanticRetriever
}
import scholarchain.storage.vectors.VectorMetadataSchema

/** One accepted piece of descriptive context with the facts the evidence builder needs.
  *
  * @param item
  *   the verified, context-only item (`usage = CONTEXT_ONLY`), re-ranked over all calls
  * @param snapshotId
  *   the snapshot label stored with the vector (the snapshot of the run's inputs)
  * @param operations
  *   the plan operations whose calls returned it
  * @param topicFiltered
  *   true if it was returned by a call that applied the topic-ID filter
  */
final case class SemanticEntry(
    item: SemanticContextItem,
    kind: SemanticIndexKind,
    snapshotId: String,
    operations: Vector[QueryOperation],
    topicFiltered: Boolean
)

/** Why a planned call was not sent. */
enum SkipReason(val wire: String):
  /** The number of vector queries reached `runtime.max_semantic_evidence_items`. */
  case CallBudget extends SkipReason("CALL_BUDGET")

  /** The stage timeout `runtime.stage_timeout_ms` had passed. */
  case TimedOut extends SkipReason("TIMED_OUT")

  /** A topic-filtered call, and no topic ID was found for the plan's topics. */
  case NoTopicMatched extends SkipReason("NO_TOPIC_MATCHED")

/** What happened to one planned call. */
sealed trait CallOutcome:
  def call: SemanticCall

object CallOutcome:
  /** The call was sent and the port answered. `hits` are the hits the port served; `items` the ones
    * that became context items of this call (before the merge over calls).
    */
  final case class Served(
      call: SemanticCall,
      topicIds: Vector[String],
      runId: String,
      hits: Int,
      items: Int,
      refused: Int,
      dropped: RetrievalDropped
  ) extends CallOutcome

  /** The query could not be embedded, or the vector port failed or refused it. */
  final case class Failed(call: SemanticCall, error: RetrievalError) extends CallOutcome

  final case class Skipped(call: SemanticCall, reason: SkipReason) extends CallOutcome

/** The result of comparing the vector run with the graph run of one query. The two stores record
  * their runs separately (the vector pointer and the graph pointer); a common upstream run or
  * snapshot is the only link, and a difference is visible here instead of being mixed silently.
  */
sealed trait UpstreamCheck:
  /** True if the semantic context may be used together with the graph evidence. */
  def usable: Boolean

object UpstreamCheck:
  /** The vector run ID equals the graph run ID, and every vector snapshot label equals the graph
    * snapshot.
    */
  final case class SameRun(runId: String, snapshot: String) extends UpstreamCheck:
    def usable: Boolean = true

  /** The run IDs differ, but every vector snapshot label equals the graph snapshot: both were made
    * from the same inputs.
    */
  final case class SameSnapshot(graphRunId: String, vectorRunId: String, snapshot: String)
      extends UpstreamCheck:
    def usable: Boolean = true

  /** At least one vector snapshot label differs from the graph snapshot: the descriptions may be
    * about other data than the graph evidence. The context is withheld.
    */
  final case class Mismatch(
      graphRunId: String,
      graphSnapshot: String,
      vectorRunId: String,
      vectorSnapshots: Vector[String]
  ) extends UpstreamCheck:
    def usable: Boolean = false

  /** The calls of one query were answered from more than one vector run. The context is withheld.
    */
  final case class MixedVectorRuns(runIds: Vector[String]) extends UpstreamCheck:
    def usable: Boolean = false

  /** Nothing was compared (no context item was retrieved). */
  final case class NotComparable(reason: String) extends UpstreamCheck:
    def usable: Boolean = true

/** The semantic stage's result for one query.
  *
  * @param entries
  *   the context for the bundle, nearest first (empty when [[upstream]] is not usable)
  * @param withheld
  *   the context that was retrieved but withheld because the vector run does not match the graph
  *   run; kept for the audit, never put in a bundle
  * @param calls
  *   one outcome per planned call, in call order
  * @param topicIds
  *   the topic IDs used as the `topicIds` filter (direct IDs of the plan, then IDs of topic
  *   descriptions the question matched); context only
  * @param contextOnly
  *   the operations whose answer is context only
  */
final case class SemanticReport(
    vectorRunId: Option[String],
    entries: Vector[SemanticEntry],
    withheld: Vector[SemanticEntry],
    upstream: UpstreamCheck,
    calls: Vector[CallOutcome],
    topicIds: Vector[String],
    contextOnly: Vector[QueryOperation],
    refused: Vector[RefusedHit],
    dropped: RetrievalDropped,
    stats: RetrievalStats,
    modelMismatch: Option[ModelMismatch] = None
):
  /** True if at least one vector call was answered by the port. */
  def anyServed: Boolean = calls.exists(_.isInstanceOf[CallOutcome.Served])

object SemanticReport:
  /** What a query without any semantic operation gets. */
  val Empty: SemanticReport = SemanticReport(
    None,
    Vector.empty,
    Vector.empty,
    UpstreamCheck.NotComparable("no semantic query was made"),
    Vector.empty,
    Vector.empty,
    Vector.empty,
    Vector.empty,
    RetrievalDropped(0, 0, 0, 0),
    RetrievalStats.Zero
  )

/** SemanticContextAgent: descriptive context over the vector query port only (through the
  * [[SemanticRetriever]]). No LLM, no graph read, no metric.
  *
  * What it does, in order:
  *   1. [[SemanticCallPlanner]] turns the typed input into calls. The index of each call comes from
  *      the fixed [[SemanticIndexSelection]] table; the question never chooses an index, a filter
  *      key or an operator.
  *   2. The question is embedded ONCE with the run's model; every call reuses the vector.
  *   3. Wave 1 sends the topic-description call. The topic IDs it found (and the plan's direct
  *      topic IDs) become the `topicIds` filter of the topic-filtered calls of wave 2. A topic
  *      filter only selects which descriptive summaries are retrieved; it is never applied to a
  *      graph result (D-02 Q5).
  *   4. Bounds. At most `runtime.semantic_max_calls` vector queries per question, each with topK =
  *      min(`runtime.vector_top_k`, the plan's vector limit), under the stage timeout
  *      `runtime.stage_timeout_ms`. Calls over a bound are recorded as skipped, not dropped
  *      silently.
  *   5. Merge. One entry per summary ID (the nearest call wins), nearest first, ties by summary ID.
  *   6. Upstream check ([[UpstreamCheck]]): a vector snapshot that differs from the graph snapshot,
  *      or more than one vector run, withholds the whole context.
  *
  * Every item keeps the `CONTEXT_ONLY` marker. A similarity score is never evidence of an edge or
  * of a metric.
  */
final class SemanticContextAgent(
    retriever: SemanticRetriever,
    limits: RuntimeLimits,
    nanoTime: () => Long = () => System.nanoTime(),
    retries: () => Int = () => 0
):

  def retrieve(input: SemanticInput, graphRun: RunContext): SemanticReport =
    val calls = SemanticCallPlanner.plan(input)
    if calls.isEmpty then SemanticReport.Empty.copy(contextOnly = input.contextOnly)
    else execute(input, graphRun, calls)

  private def execute(
      input: SemanticInput,
      graphRun: RunContext,
      calls: Vector[SemanticCall]
  ): SemanticReport =
    val start = nanoTime()
    // one vector port for the whole query: a refresh meanwhile cannot mix two runs
    val pinnedRetriever = retriever.snapshot()
    val retriesAtStart = retries()
    val topK = math.max(1, math.min(limits.runtime.vectorTopK, input.vectorLimit))
    val maxCalls = limits.runtime.semanticMaxCalls
    val timeoutMs = limits.runtime.stageTimeoutMs.toLong
    def elapsedMs: Long = math.max(0L, (nanoTime() - start) / 1000000L)

    var embedCalls = 0
    var embedded: Option[Either[RetrievalError, QueryVector]] = None
    def embedOnce(): Either[RetrievalError, QueryVector] = embedded.getOrElse {
      embedCalls += 1
      val r =
        try pinnedRetriever.embed(input.question)
        catch
          case NonFatal(e) =>
            Left(RetrievalError("embed", s"the embedder threw ${e.getClass.getSimpleName}"))
      embedded = Some(r)
      r
    }

    var sent = 0
    val served = mutable.ArrayBuffer.empty[(SemanticCall, SemanticRetrieval)]

    def send(call: SemanticCall, topicIds: Vector[String]): CallOutcome =
      if sent >= maxCalls then CallOutcome.Skipped(call, SkipReason.CallBudget)
      else if elapsedMs >= timeoutMs then CallOutcome.Skipped(call, SkipReason.TimedOut)
      else
        embedOnce() match
          case Left(e) => CallOutcome.Failed(call, e)
          case Right(q) =>
            sent += 1
            val request = SemanticRequest(
              input.question,
              call.kind.documentType,
              topK,
              topicIds,
              call.entityId,
              call.window
            )
            val result =
              try pinnedRetriever.retrieveEmbedded(q, request)
              catch
                case NonFatal(e) =>
                  Left(RetrievalError("query", s"the retriever threw ${e.getClass.getSimpleName}"))
            result match
              case Left(e) => CallOutcome.Failed(call, e)
              case Right(r) =>
                served += (call -> r)
                CallOutcome.Served(
                  call,
                  topicIds,
                  r.runId,
                  r.hitsReturned,
                  r.context.items.size,
                  r.context.refused.size,
                  r.dropped
                )

    // wave 1: topic descriptions, whose entity IDs are topic IDs
    val outcomes = Array.fill[Option[CallOutcome]](calls.size)(None)
    calls.zipWithIndex.filter(_._1.kind == SemanticIndexKind.Topics).foreach { (c, i) =>
      outcomes(i) = Some(send(c, Vector.empty))
    }
    val matched = served.toVector.filter(_._1.kind == SemanticIndexKind.Topics)
      .flatMap(_._2.context.items.map(_.entityId))
      .filter(scholarchain.storage.vectors.TopicIds.isTopicId)
    val topicIds =
      (SemanticCallPlanner.directTopicIds(input) ++ matched).distinct
        .take(VectorMetadataSchema.MaxTopicIds)

    // wave 2: everything else, in priority order
    calls.zipWithIndex.filter(_._1.kind != SemanticIndexKind.Topics).foreach { (c, i) =>
      outcomes(i) = Some(
        if c.topicFiltered && topicIds.isEmpty then
          CallOutcome.Skipped(c, SkipReason.NoTopicMatched)
        else send(c, if c.topicFiltered then topicIds else Vector.empty)
      )
    }

    val merged = merge(input, served.toVector)
    val runIds = served.map(_._2.runId).distinct.toVector.sorted
    val upstream = check(graphRun, runIds, merged.entries)
    val refused = served.toVector.flatMap(_._2.context.refused) ++ merged.noSnapshot
    val dropped = served.toVector.map(_._2.dropped).foldLeft(RetrievalDropped(0, 0, 0, 0)) {
      (a, d) =>
        RetrievalDropped(
          a.otherRun + d.otherRun,
          a.otherModel + d.otherModel,
          a.outsideRequest + d.outsideRequest,
          a.malformed + d.malformed
        )
    }
    SemanticReport(
      if runIds.size == 1 then runIds.headOption else None,
      if upstream.usable then merged.entries else Vector.empty,
      if upstream.usable then Vector.empty else merged.entries,
      upstream,
      outcomes.toVector.flatten,
      topicIds,
      input.contextOnly,
      refused,
      dropped,
      RetrievalStats(
        embedCalls + sent,
        elapsedMs,
        math.max(0, retries() - retriesAtStart)
      ),
      outcomes.toVector.flatten.collectFirst {
        case CallOutcome.Failed(_, e) if e.mismatch.isDefined => e.mismatch.get
      }
    )

  private final case class Merged(entries: Vector[SemanticEntry], noSnapshot: Vector[RefusedHit])

  /** One entry per summary ID: the nearest hit wins (a tie keeps the earlier call), operations are
    * the union over the calls that returned it, nearest first, ties by core `CanonicalOrder` of the
    * summary ID, ranks renumbered from 1.
    */
  private def merge(
      input: SemanticInput,
      served: Vector[(SemanticCall, SemanticRetrieval)]
  ): Merged =
    val noSnapshot = Vector.newBuilder[RefusedHit]
    val rows = served.flatMap { (call, r) =>
      r.context.items.flatMap { item =>
        r.snapshots.get(item.summaryId) match
          case Some(s) => Vector((item, call, s))
          case None =>
            noSnapshot += RefusedHit(item.summaryId, "no snapshot label is recorded for the hit")
            Vector.empty
      }
    }
    val bySummary = rows.groupBy(_._1.summaryId)
    val entries = bySummary.values.toVector.map { group =>
      val best = group.minBy(g => (g._1.distance))
      val ops = input.operations.filter(op => group.exists(_._2.operations.contains(op)))
      SemanticEntry(best._1, best._2.kind, best._3, ops, group.exists(_._2.topicFiltered))
    }.sortWith { (a, b) =>
      if a.item.distance != b.item.distance then a.item.distance < b.item.distance
      else CanonicalOrder.compare(a.item.summaryId, b.item.summaryId) < 0
    }
    Merged(
      entries.zipWithIndex.map((e, i) => e.copy(item = e.item.copy(rank = i + 1))),
      noSnapshot.result()
    )

  private def check(
      graph: RunContext,
      runIds: Vector[String],
      entries: Vector[SemanticEntry]
  ): UpstreamCheck =
    if runIds.size > 1 then UpstreamCheck.MixedVectorRuns(runIds)
    else if entries.isEmpty then UpstreamCheck.NotComparable("no semantic context was retrieved")
    else
      val vectorRun = runIds.headOption.getOrElse(entries.head.item.runId)
      val snapshots = entries.map(_.snapshotId).distinct.sorted
      if snapshots != Vector(graph.snapshot) then
        UpstreamCheck.Mismatch(graph.runId, graph.snapshot, vectorRun, snapshots)
      else if vectorRun == graph.runId then UpstreamCheck.SameRun(graph.runId, graph.snapshot)
      else UpstreamCheck.SameSnapshot(graph.runId, vectorRun, graph.snapshot)
end SemanticContextAgent
