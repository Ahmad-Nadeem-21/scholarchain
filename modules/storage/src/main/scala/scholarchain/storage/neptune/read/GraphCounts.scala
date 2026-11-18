package scholarchain.storage.neptune.read

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.ReadOnlyGraphConnection

/** What a count query counts. The wire names are the ones the S2 restore gate compares: `node` and
  * `edge` (the load report calls an edge `relationship`; the gate maps it).
  */
enum CountKind(val wire: String):
  case Node extends CountKind("node")
  case Edge extends CountKind("edge")

/** One closed count query: a node label or an edge type taken from the core enums, and its constant
  * text. Only [[GraphCounts]] makes one, so no caller can put a value into a query text. There is
  * no parameter at all: openCypher cannot bind a label, and nothing here comes from a request.
  */
final class CountQuery private[storage] (
    val kind: CountKind,
    val label: String,
    val text: String
):
  override def toString: String = s"CountQuery(${kind.wire}, $label)"

/** The read-only counts of the graph, for the S2 restore gate (Phase 15, D-08 item 1).
  *
  * The set is closed and equals the wire names of the graph model: every [[NodeType]] label and
  * every [[EdgeType]] type, the same strings the graph loader writes into `metrics.labels[].label`
  * of the `graph-load-report-v1` object. The scope claim and run pointer nodes the loader keeps are
  * not counted (they are not in the report). Each text is `MATCH ... RETURN count(...) AS c`: it
  * starts with `MATCH` and holds no write clause, which the SDK executor re-checks before every
  * call.
  *
  * Edges are counted by direction (`()-[r:T]->()`), so an undirected COAUTHORED_WITH edge, stored
  * once in canonical order, counts once.
  */
object GraphCounts:
  /** Per-query time budget (the S2 gate's limit) and its floor. */
  val MaxQueryTimeoutMillis: Long = 120000L
  val MinQueryTimeoutMillis: Long = 1000L

  /** Total time budget of one count run: default, floor and ceiling. */
  val DefaultTotalMillis: Long = 1200000L
  val MinTotalMillis: Long = 10000L
  val MaxTotalMillis: Long = 3600000L

  private val Safe = "^[A-Za-z][A-Za-z0-9_]{0,63}$".r

  private def label(name: String): String =
    require(Safe.matches(name), "graph label is not a plain identifier")
    name

  val Nodes: Vector[CountQuery] =
    NodeType.values.toVector.map { t =>
      val l = label(t.wire)
      new CountQuery(CountKind.Node, l, s"MATCH (n:$l) RETURN count(n) AS c")
    }

  val Edges: Vector[CountQuery] =
    EdgeType.values.toVector.map { t =>
      val l = label(t.wire)
      new CountQuery(CountKind.Edge, l, s"MATCH ()-[r:$l]->() RETURN count(r) AS c")
    }

  /** Nodes first, then edges, each in the enum order: the order of the output. */
  val All: Vector[CountQuery] = Nodes ++ Edges

/** What a count executor does: send one closed count query and return the count. It is bound to a
  * [[ReadOnlyGraphConnection]] by type, so a writer credential does not fit, and it has no method
  * that writes. One wire attempt per call; only `StorageError.Transient` may be retried by the
  * caller.
  */
trait GraphCountExecutor:
  def connection: ReadOnlyGraphConnection
  def count(query: CountQuery, timeoutMillis: Long): Either[StorageError, Long]

/** The two read executors of one reader connection, sharing one client: the closed template
  * executor (it reads the scope claim and run pointer through [[ExecutorGraphReadPort]]) and the
  * count executor.
  */
final case class GraphReaderParts(queries: GraphQueryExecutor, counts: GraphCountExecutor)
