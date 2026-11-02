package scholarchain.rag.graph

import scala.collection.mutable

import scholarchain.core.ids.CanonicalOrder
import scholarchain.core.model.{EvidenceItem, QueryOperation, QueryPlan, YearWindow}
import scholarchain.rag.resolve.OperationReadiness
import scholarchain.storage.neptune.read.{
  CoauthorEdgeQuery,
  CoauthorLink,
  CoauthorView,
  CoauthorsQuery,
  GraphQueryLimits
}

/** PathFinderAgent: direct coauthors and shortest coauthorship paths, over `GraphReadPort` only
  * (`coauthors` and `coauthorEdge`; no model, no query text from the user).
  *
  * DIRECT_COAUTHORS: one `coauthors` call per researcher, in the plan's window, limited to the
  * target's result limit (`runtime.path_per_hop_limit` when the target gives none).
  *
  * SHORTEST_PATH: a bounded two-ended breadth-first search (D-02 Q2).
  *   - Each side keeps its visited nodes (with the distance, the parent and the edge row that
  *     reached them) and its frontier. Each round expands one whole level of the side with the
  *     smaller frontier (on a tie the side with the smaller depth, then the source side); the
  *     frontier is expanded in researcher-ID order and each neighbour list is processed in ID
  *     order, so the search is deterministic.
  *   - A neighbour that the other side has already visited is a meeting point. When a level is
  *     finished and has meeting points, the one with the smallest ID is taken. Total length is then
  *     the sum of both depths, and it is the shortest when no neighbour list was cut.
  *   - Stop rules, checked in this order before every round and every call: a side with an empty
  *     frontier (its component is exhausted); the sum of both depths reached
  *     `min(plan depth, runtime.path_search_max_depth)`; the search call limit (the call budget
  *     `runtime.path_call_budget` minus one call per possible hop, kept for verification) used up;
  *     the stage timeout.
  *   - A neighbour list is read with one row more than `runtime.path_per_hop_limit`; a longer list
  *     is cut and the cut is recorded (a cut list means neighbours may be missing).
  *   - A found path is verified hop by hop with `coauthorEdge`; a hop the store does not confirm
  *     (or confirms with another edge ID) makes the outcome [[PathOutcome.HopNotVerified]].
  *   - Not found: [[PathOutcome.NoPathExists]] only when one side was exhausted and no neighbour
  *     list on that side was cut; every other end is [[PathOutcome.NoPathWithinBounds]] with the
  *     caps hit.
  */
final class PathFinderAgent:
  import PathFinderAgent.*

  def retrieve(
      plan: QueryPlan,
      ready: OperationReadiness.Ready,
      ctx: RetrievalContext
  ): OperationResult = ready.operation match
    case QueryOperation.DirectCoauthors => direct(plan, ready.researcherIds, ctx)
    case QueryOperation.ShortestPath =>
      ready.researcherIds match
        case Vector(source, target) => shortest(plan, source, target, ctx)
        case _ => OperationResult.NotHandled(ready.operation, "needs exactly two researchers")
    case other => OperationResult.NotHandled(other, "not a path operation")

  // ---------------------------------------------------------------- direct coauthors

  private def direct(
      plan: QueryPlan,
      ids: Vector[String],
      ctx: RetrievalContext
  ): DirectCoauthorsResult =
    val want = plan.targets.find(_.operation == QueryOperation.DirectCoauthors)
      .flatMap(_.resultLimit).getOrElse(ctx.limits.runtime.pathPerHopLimit)
    val evidence = Vector.newBuilder[EvidenceItem]
    val per = ids.map { id =>
      val outcome: DirectOutcome = plan.windows.headOption match
        case None => DirectOutcome.WindowNotGiven
        case Some(w) =>
          if ctx.budget.remaining < 1 then DirectOutcome.BudgetExhausted
          else
            readCoauthors(ctx, id, w, want) match
              case Left(RetrievalError.WindowNotServed(_, served)) =>
                DirectOutcome.NotServed(w, served)
              case Left(e) => DirectOutcome.Failed(e)
              case Right((rows, more)) =>
                val keep = math.min(rows.size, ctx.budget.remaining)
                ctx.budget.take(keep)
                val kept = rows.take(keep).map { r =>
                  val item = GraphEvidence.edge(ctx.run, id, r.coauthorId, r.link)
                  evidence += item
                  DirectCoauthor(
                    r.coauthorId,
                    r.coauthorName,
                    r.link.edgeId,
                    r.link.jointPublicationCount,
                    r.link.firstCollaborationYear,
                    r.link.lastCollaborationYear,
                    r.link.representativeWorkIds,
                    r.link.evidence,
                    r.link.policyVersion,
                    item.evidenceId
                  )
                }
                DirectOutcome.Listed(w, want, kept, more, keep < rows.size)
      DirectCoauthorsOf(id, outcome)
    }
    DirectCoauthorsResult(per, evidence.result())

  // ---------------------------------------------------------------- shortest path

  private final class Side(val start: String):
    val depthOf: mutable.HashMap[String, Int] = mutable.HashMap(start -> 0)
    val parent: mutable.HashMap[String, (String, CoauthorLink)] = mutable.HashMap.empty
    var frontier: Vector[String] = Vector(start)
    var depth: Int = 0
    var truncatedExpansions: Int = 0
    def truncated: Boolean = truncatedExpansions > 0

  private sealed trait Stop
  private object Stop:
    final case class Exhausted(side: Side) extends Stop
    case object Depth extends Stop
    case object Calls extends Stop
    case object Timeout extends Stop
    final case class Failed(error: RetrievalError) extends Stop

  private def shortest(
      plan: QueryPlan,
      source: String,
      target: String,
      ctx: RetrievalContext
  ): ShortestPathResult =
    def done(o: PathOutcome, ev: Vector[EvidenceItem] = Vector.empty) =
      ShortestPathResult(source, target, o, ev)
    if source == target then done(PathOutcome.SameResearcher(source))
    else
      plan.windows.headOption match
        case None => done(PathOutcome.WindowNotGiven)
        case Some(w) =>
          if ctx.budget.remaining < 1 then done(PathOutcome.BudgetExhausted)
          else search(plan, source, target, w, ctx)

  private def search(
      plan: QueryPlan,
      source: String,
      target: String,
      window: YearWindow,
      ctx: RetrievalContext
  ): ShortestPathResult =
    val runtime = ctx.limits.runtime
    val maxDepth = math.min(plan.limits.maxPathDepth, runtime.pathSearchMaxDepth)
    val perHop = runtime.pathPerHopLimit
    val callBudget = runtime.pathCallBudget
    // one call per possible hop stays available for the verification of a found path
    val searchLimit = math.max(0, callBudget - maxDepth)
    val a = new Side(source)
    val b = new Side(target)
    var stop: Option[Stop] = None
    var meeting: Option[String] = None
    var levelIncomplete = false
    var searchCalls = 0

    while meeting.isEmpty && stop.isEmpty do
      if a.frontier.isEmpty then stop = Some(Stop.Exhausted(a))
      else if b.frontier.isEmpty then stop = Some(Stop.Exhausted(b))
      else if a.depth + b.depth >= maxDepth then stop = Some(Stop.Depth)
      else if searchCalls >= searchLimit then stop = Some(Stop.Calls)
      else if ctx.timedOut then stop = Some(Stop.Timeout)
      else
        val smallerA =
          a.frontier.size < b.frontier.size ||
            (a.frontier.size == b.frontier.size && a.depth <= b.depth)
        val (side, other) = if smallerA then (a, b) else (b, a)
        val candidates = mutable.TreeSet.empty[String]
        val next = mutable.TreeSet.empty[String]
        var complete = true
        side.frontier.sorted.foreach { node =>
          if complete then
            if searchCalls >= searchLimit then
              complete = false
              stop = Some(Stop.Calls)
            else
              readCoauthors(ctx, node, window, perHop) match
                case Left(RetrievalError.TimedOut(_, _)) =>
                  complete = false
                  stop = Some(Stop.Timeout)
                case Left(e) =>
                  searchCalls += 1
                  complete = false
                  stop = Some(Stop.Failed(e))
                case Right((rows, cut)) =>
                  searchCalls += 1
                  if cut then side.truncatedExpansions += 1
                  rows.sortBy(_.coauthorId).foreach { row =>
                    val id = row.coauthorId
                    if !side.depthOf.contains(id) then
                      side.depthOf(id) = side.depth + 1
                      side.parent(id) = (node, row.link)
                      next += id
                      if other.depthOf.contains(id) then candidates += id
                  }
        }
        side.frontier = next.toVector
        if complete then side.depth += 1 else levelIncomplete = true
        meeting = candidates.toVector.minByOption(m => (a.depthOf(m) + b.depthOf(m), m))
    end while

    def bounds(verificationCalls: Int): SearchBounds =
      val caps = Vector(
        CapHit.PerHopTruncation -> (a.truncated || b.truncated),
        CapHit.CallBudget -> stop.contains(Stop.Calls),
        CapHit.DepthLimit -> stop.contains(Stop.Depth),
        CapHit.StageTimeout -> stop.contains(Stop.Timeout)
      ).collect { case (cap, true) => cap }
      SearchBounds(
        window,
        maxDepth,
        perHop,
        callBudget,
        searchLimit,
        ctx.timeoutMs,
        searchCalls,
        verificationCalls,
        a.depth,
        b.depth,
        a.depthOf.size,
        b.depthOf.size,
        a.truncatedExpansions + b.truncatedExpansions,
        caps,
        ctx.elapsedMs
      )

    def notFound(outcome: String, exhausted: Option[String]): ShortestPathResult =
      val bd = bounds(0)
      val item = GraphEvidence.searchBounds(ctx.run, source, target, bd, outcome, exhausted)
      ctx.budget.take(1)
      val result: PathOutcome = outcome match
        case NoPathExistsCode =>
          PathOutcome.NoPathExists(exhausted.getOrElse(source), bd, item.evidenceId)
        case _ => PathOutcome.NoPathWithinBounds(bd, item.evidenceId)
      ShortestPathResult(source, target, result, Vector(item))

    meeting match
      case Some(m) =>
        val hops = chain(a, m) ++ chain(b, m).reverse.map((p, cur, l) => (cur, p, l))
        verifyAndBuild(
          ctx,
          window,
          hops,
          shortestGuaranteed = !levelIncomplete && !a.truncated && !b.truncated,
          bounds,
          source,
          target
        )
      case None =>
        stop match
          case Some(Stop.Exhausted(side)) if !side.truncated =>
            notFound(NoPathExistsCode, Some(side.start))
          case Some(Stop.Failed(RetrievalError.WindowNotServed(_, served))) =>
            ShortestPathResult(source, target, PathOutcome.NotServed(window, served), Vector.empty)
          case Some(Stop.Failed(e)) =>
            ShortestPathResult(
              source,
              target,
              PathOutcome.Failed(e, Some(bounds(0))),
              Vector.empty
            )
          case _ => notFound(NoPathWithinBoundsCode, None)
  end search

  /** The hops from a side's start to `m`, each as (closer to start, farther from start, edge row).
    */
  private def chain(side: Side, m: String): Vector[(String, String, CoauthorLink)] =
    var cur = m
    var acc = List.empty[(String, String, CoauthorLink)]
    while cur != side.start do
      val (p, l) = side.parent(cur)
      acc = (p, cur, l) :: acc
      cur = p
    acc.toVector

  private def verifyAndBuild(
      ctx: RetrievalContext,
      window: YearWindow,
      hops: Vector[(String, String, CoauthorLink)],
      shortestGuaranteed: Boolean,
      bounds: Int => SearchBounds,
      source: String,
      target: String
  ): ShortestPathResult =
    def fail(o: PathOutcome) = ShortestPathResult(source, target, o, Vector.empty)
    if ctx.budget.remaining < hops.size + 1 then fail(PathOutcome.BudgetExhausted)
    else
      var verified = 0
      var problem: Option[(Int, String)] = None
      var storeFailure: Option[RetrievalError] = None
      val views = hops.zipWithIndex.map { case ((from, to, link), i) =>
        if problem.isDefined then None
        else
          verified += 1
          ctx.call(_.coauthorEdge(CoauthorEdgeQuery(from, to, window, ctx.callTimeoutMs))) match
            case Left(e) =>
              // fixed wording: store text never enters a result's text; a store or graph failure
              // is a typed failure (the query fails), not an unverified path
              problem = Some(i -> "the edge could not be read")
              if e.infrastructure then storeFailure = Some(e)
              None
            case Right(None) =>
              problem =
                Some(i -> "the store holds no edge between the two researchers in the window")
              None
            case Right(Some(v)) =>
              val expected = CanonicalOrder.pair(from, to).toOption
              if !expected.contains((v.researcherA, v.researcherB)) || v.link.window != window then
                problem =
                  Some(i -> "the stored edge is not between these researchers in this window")
                None
              else if v.link.edgeId != link.edgeId then
                problem = Some(i -> "the stored edge differs from the edge the search followed")
                None
              else Some(v)
      }
      problem match
        case Some(_) if storeFailure.isDefined =>
          fail(PathOutcome.Failed(storeFailure.get, Some(bounds(verified))))
        case Some((i, why)) => fail(PathOutcome.HopNotVerified(i, why, bounds(verified)))
        case None =>
          val bd = bounds(verified)
          val edgeItems = hops.zip(views.flatten).map { case ((from, to, _), v) =>
            GraphEvidence.edge(ctx.run, from, to, v.link)
          }
          val pathHops = hops.zip(views.flatten).zip(edgeItems).map {
            case (((from, to, _), v), item) =>
              PathHop(
                from,
                to,
                v.researcherA,
                v.researcherB,
                v.link.edgeId,
                v.link.window,
                v.link.jointPublicationCount,
                v.link.firstCollaborationYear,
                v.link.lastCollaborationYear,
                v.link.representativeWorkIds,
                v.link.evidence,
                v.link.policyVersion,
                ctx.run.runId,
                item.evidenceId
              )
          }
          val nodes = pathHops.map(_.fromId) :+ pathHops.last.toId
          val pathItem = GraphEvidence.foundPath(ctx.run, nodes, pathHops, shortestGuaranteed, bd)
          ctx.budget.take(edgeItems.size + 1)
          ShortestPathResult(
            source,
            target,
            PathOutcome.Found(nodes, pathHops, shortestGuaranteed, bd, pathItem.evidenceId),
            edgeItems :+ pathItem
          )
end PathFinderAgent

object PathFinderAgent:
  private[rag] val NoPathExistsCode = "NO_PATH_EXISTS_IN_WINDOW"
  private[rag] val NoPathWithinBoundsCode = "NO_PATH_WITHIN_BOUNDS"

  /** Reads up to `want` coauthors of `id`. One row more than `want` is requested (up to the port's
    * row maximum) so that a cut list can be told from a complete one; the flag is true when the
    * store held more than `want` rows, or when the row maximum stops the read from telling.
    */
  private[graph] def readCoauthors(
      ctx: RetrievalContext,
      id: String,
      window: YearWindow,
      want: Int
  ): Either[RetrievalError, (Vector[CoauthorView], Boolean)] =
    val fetch = math.min(want + 1, GraphQueryLimits.MaxResults)
    ctx.call(_.coauthors(CoauthorsQuery(id, window, fetch, ctx.callTimeoutMs))).map { rows =>
      (rows.take(want), rows.size >= fetch)
    }
end PathFinderAgent
