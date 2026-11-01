package scholarchain.rag.graph

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.model.{EvidenceItem, YearWindow}
import scholarchain.storage.neptune.read.{ResearcherLookup, WindowMetricsView}

/** One researcher-and-window read through `GraphReadPort.researcher`, shared by the metrics and the
  * community agents. It makes exactly one counted call.
  */
private[rag] object ResearcherReads:
  final case class Header(researcherId: String, displayName: String, identityStatus: String)

  sealed trait WindowRead

  /** The graph has no such researcher in the current run. */
  case object NotInGraph extends WindowRead

  final case class NotServed(window: YearWindow, servedWindows: Vector[String]) extends WindowRead

  final case class Failed(error: RetrievalError) extends WindowRead

  /** The researcher exists and the window is served, but the researcher has no metrics row in it: P =
    * 0 in the current run (see `ResearcherView`).
    */
  final case class Absent(header: Header) extends WindowRead

  final case class Present(header: Header, metrics: WindowMetricsView) extends WindowRead

  def read(ctx: RetrievalContext, researcherId: String, window: YearWindow): WindowRead =
    ctx.call(g =>
      g.researcher(ResearcherLookup(researcherId, Some(window), ctx.callTimeoutMs))
    ) match
      case Left(RetrievalError.WindowNotServed(_, served)) => NotServed(window, served)
      case Left(e) => Failed(e)
      case Right(None) => NotInGraph
      case Right(Some(v)) if v.researcherId != researcherId =>
        Failed(RetrievalError.Invalid("the store answered for another researcher"))
      case Right(Some(v)) =>
        val header = Header(v.researcherId, v.displayName, v.identityStatus)
        v.metrics.find(_.window == window) match
          case Some(m) => Present(header, m)
          case None => Absent(header)

  /** The cells of one researcher in `windows`, with the evidence they cite. One call per window,
    * none when the plan gave no window, and none for a cell the evidence budget cannot cover.
    * Evidence is ordered by window, then by group.
    */
  def outcome(
      ctx: RetrievalContext,
      researcherId: String,
      windows: Vector[YearWindow],
      groups: Vector[MeasureGroup]
  ): (ResearcherOutcome, Vector[EvidenceItem]) =
    if windows.isEmpty then (ResearcherOutcome.WindowNotGiven(researcherId), Vector.empty)
    else
      var header: Option[Header] = None
      var missing = false
      val evidence = ArrayBuffer.empty[EvidenceItem]
      val cells = ArrayBuffer.empty[WindowCell]
      val most = math.max(1, groups.size)
      windows.foreach { w =>
        if !missing then
          if ctx.budget.remaining < most then cells += WindowCell.BudgetExhausted(w)
          else
            read(ctx, researcherId, w) match
              case NotInGraph => missing = true
              case NotServed(win, served) => cells += WindowCell.NotServed(win, served)
              case Failed(e) => cells += WindowCell.Failed(w, e)
              case Absent(h) =>
                header = header.orElse(Some(h))
                val item = GraphEvidence.zeroPublications(ctx.run, researcherId, w)
                ctx.budget.take(1)
                evidence += item
                cells += WindowCell.NoPublications(w, item.evidenceId)
              case Present(h, m) =>
                header = header.orElse(Some(h))
                val items = groups.map(g => g -> GraphEvidence.metric(ctx.run, researcherId, m, g))
                ctx.budget.take(items.size)
                evidence ++= items.map(_._2)
                cells += WindowCell.Measured(w, m, items.map((g, e) => g -> e.evidenceId).toMap)
      }
      if missing then (ResearcherOutcome.NotInGraph(researcherId), Vector.empty)
      else
        (
          ResearcherOutcome.Found(
            researcherId,
            header.map(_.displayName),
            header.map(_.identityStatus),
            cells.toVector
          ),
          evidence.toVector
        )
