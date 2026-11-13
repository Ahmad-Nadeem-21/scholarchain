package scholarchain.storage.neptune

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.s3.ObjectStoreRules

/** Applies a REDUCED [[LoadScope]] to a run that is held in memory (the streamed path applies the
  * same rules row by row in [[StreamedRun]]). Pure. A FULL scope returns the graph unchanged.
  *
  * What REDUCED leaves out, and nothing else:
  *   - AuthorMention nodes whose `prov_sourceDataset` is not `dblp`;
  *   - RESOLVES_TO relationships that start at such a mention;
  *   - COAUTHORED_WITH relationships of any window but the chosen one;
  *   - the per-window metrics properties (`m_<start>_<end>_...`) of any other window.
  *
  * The chosen window is the configured one, which must be a window of the run, or else the latest.
  * The returned graph's window set (and so the current-run pointer's) is the chosen window only.
  */
object LoadScopeFilter:
  private val WindowProp = "^m_([0-9]{4})_([0-9]{4})_.*".r

  /** The scoped graph and what the scope left out, per node label and relationship type. */
  final case class Scoped(
      graph: DecodedGraph,
      skippedNodes: Map[String, Long],
      skippedEdges: Map[String, Long]
  )

  private def isKeptMention(n: GraphNodeRecord): Boolean =
    n.nodeType != NodeType.AuthorMention ||
      n.properties.get("prov_sourceDataset").contains(Text(LoadScope.MentionSourceKept))

  def apply(g: DecodedGraph, scope: LoadScope): Either[StorageError, Scoped] =
    if !scope.isReduced then Right(Scoped(g, Map.empty, Map.empty))
    else
      val all = g.pointerWindows
      val chosen: Either[StorageError, Option[String]] = scope.reducedWindow match
        case Some(w) if all.contains(w) => Right(Some(w))
        case Some(w) =>
          Left(
            StorageError.InvalidArgument(
              s"the reduced window ${ObjectStoreRules.show(w)} is not a window of this run " +
                s"(${all.mkString(", ")})"
            )
          )
        case None => Right(all.lastOption)
      chosen.map { win =>
        val droppedMentions = g.nodes.filterNot(isKeptMention).map(_.id).toSet
        val nodes = g.nodes.filter(isKeptMention).map { n =>
          if n.nodeType == NodeType.Researcher then
            n.copy(properties =
              n.properties.filter((k, _) =>
                k match
                  case WindowProp(a, b) => win.contains(s"$a-$b")
                  case _ => true
              )
            )
          else n
        }
        val edges = g.edges.filter { e =>
          e.edgeType match
            case EdgeType.ResolvesTo => !droppedMentions.contains(e.fromId)
            case EdgeType.CoauthoredWith =>
              e.properties.get("window").collect { case Text(w) => w }.exists(win.contains)
            case _ => true
        }
        def counts[A](xs: Vector[A], key: A => String): Map[String, Long] =
          xs.groupBy(key).view.mapValues(_.size.toLong).toMap
        def minus(a: Map[String, Long], b: Map[String, Long]): Map[String, Long] =
          a.map((k, v) => k -> (v - b.getOrElse(k, 0L))).filter(_._2 > 0)
        Scoped(
          g.copy(nodes = nodes, edges = edges, windows = g.windows.filter(win.contains)),
          minus(counts(g.nodes, _.nodeType.wire), counts(nodes, _.nodeType.wire)),
          minus(counts(g.edges, _.edgeType.wire), counts(edges, _.edgeType.wire))
        )
      }
