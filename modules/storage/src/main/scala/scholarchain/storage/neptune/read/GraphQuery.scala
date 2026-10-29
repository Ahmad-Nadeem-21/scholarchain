package scholarchain.storage.neptune.read

import scala.collection.immutable.SortedMap

import scholarchain.core.ids.{CanonicalOrder, ResearcherId}
import scholarchain.core.model.YearWindow
import scholarchain.core.validation.Checks
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.RunPointer
import scholarchain.storage.s3.ObjectStoreRules

/** One query parameter value. Every value that comes from a caller travels only as a `QueryParam`
  * in the parameter map of a [[RenderedQuery]]; it is never written into query text.
  */
enum QueryParam:
  case Text(value: String)
  case Whole(value: Long)

  def toJson: ujson.Value = this match
    case Text(v) => ujson.Str(v)
    case Whole(v) => ujson.Num(v.toDouble)

  /** Characters in the value (a number counts as its decimal text). */
  def size: Int = this match
    case Text(v) => v.length
    case Whole(v) => v.toString.length

/** Bounds of the runtime query layer. They are ScholarChain code constants (D-12 item 4), not
  * request-derived: a request above a cap is refused, never silently clamped.
  */
object GraphQueryLimits:
  /** Most rows any template returns. */
  val MaxResults: Int = 100
  val DefaultResults: Int = 25

  /** Deepest coauthor hop count. The variable-length bound in the neighbourhood template is the
    * literal `*1..2`, because openCypher cannot take a path bound as a parameter; a test ties that
    * literal to this constant.
    */
  val MaxDepth: Int = 2

  /** Most parameters in one query. */
  val MaxParameters: Int = 8

  /** Longest text parameter, in characters. */
  val MaxParameterChars: Int = 256

  /** Client-side time budget for one query. Neptune's own `ExecuteOpenCypherQuery` request has no
    * per-request timeout field (the server-side limit is a cluster parameter), so the adapter
    * enforces this on its HTTP call.
    */
  val MinTimeoutMillis: Long = 100L
  val MaxTimeoutMillis: Long = 30000L
  val DefaultTimeoutMillis: Long = 5000L

/** The query text of each template: one string literal per template, so each is a compile-time
  * constant. Nothing here is built from a value. Labels, relationship types and property names are
  * the ones the loader writes (`GraphModel`, `GraphRunDecoder`); every runtime value is a `$name`
  * placeholder. No template contains a string or number literal for a value, and none can write
  * (each is `MATCH ... RETURN`).
  *
  * Per-window Researcher metrics are properties whose names hold the window (`m_2010_2014_...`).
  * Because a property name must be constant, the researcher template returns the node and the
  * decoder picks the window's properties from it.
  */
object GraphQueryText:
  /** The scope the graph records about itself (D-05): one `ScopeClaim` node, written by the loader
    * path only. It takes no parameter; the port reads it once, when it opens. `LIMIT 2` lets the
    * decoder see (and refuse) a graph that holds more than one claim.
    */
  final val RecordedScope: String =
    "MATCH (s:ScopeClaim) RETURN s.environment AS environment, s.runScope AS runScope LIMIT 2"

  /** The current-run pointer (D-32): the one `RunPointer` node the loader moves as its last step,
    * with the run ID and the window keys of that run as a JSON array, plus the pointer's monotonic
    * `generation` and per-load `loadToken` (D-34 item 2). It takes no parameter; the port reads it
    * once, right after the scope check, when it opens. `LIMIT 2` lets the decoder see (and refuse)
    * a graph that holds more than one pointer.
    */
  final val CurrentRun: String =
    "MATCH (p:RunPointer) RETURN p.runId AS runId, p.windowsJson AS windowsJson, " +
      "p.generation AS generation, p.loadToken AS loadToken LIMIT 2"

  /** Every data template serves only what the current run produced: Researcher nodes and
    * COAUTHORED_WITH relationships whose `prov_runId` is `$runId` (the pointer's run), so nothing a
    * different run left behind is returned. The run ID is a parameter like every other value.
    */
  final val ResearcherById: String =
    "MATCH (r:Researcher) WHERE id(r) = $researcherId AND r.prov_runId = $runId RETURN r LIMIT 1"

  final val CoauthorsInWindow: String =
    "MATCH (r:Researcher)-[e:COAUTHORED_WITH]-(c:Researcher) " +
      "WHERE id(r) = $researcherId AND e.window = $window AND r.prov_runId = $runId " +
      "AND c.prov_runId = $runId AND e.prov_runId = $runId " +
      "RETURN id(e) AS edgeId, id(c) AS coauthorId, c.displayName AS coauthorName, " +
      "e.window AS window, e.jointPublicationCount AS jointPublicationCount, " +
      "e.firstCollaborationYear AS firstCollaborationYear, " +
      "e.lastCollaborationYear AS lastCollaborationYear, e.policyVersion AS policyVersion, " +
      "e.representativeWorkIdsJson AS representativeWorkIdsJson, " +
      "e.evidenceTable AS evidenceTable, e.evidenceKey AS evidenceKey " +
      "ORDER BY e.jointPublicationCount DESC, id(c) ASC LIMIT $limit"

  final val CoauthorEdgeBetween: String =
    "MATCH (a:Researcher)-[e:COAUTHORED_WITH]->(b:Researcher) " +
      "WHERE id(a) = $researcherA AND id(b) = $researcherB AND e.window = $window " +
      "AND a.prov_runId = $runId AND b.prov_runId = $runId AND e.prov_runId = $runId " +
      "RETURN id(e) AS edgeId, id(a) AS researcherA, id(b) AS researcherB, " +
      "e.window AS window, e.jointPublicationCount AS jointPublicationCount, " +
      "e.firstCollaborationYear AS firstCollaborationYear, " +
      "e.lastCollaborationYear AS lastCollaborationYear, e.policyVersion AS policyVersion, " +
      "e.representativeWorkIdsJson AS representativeWorkIdsJson, " +
      "e.evidenceTable AS evidenceTable, e.evidenceKey AS evidenceKey LIMIT 1"

  final val CoauthorNeighbourhood: String =
    "MATCH p = (r:Researcher)-[:COAUTHORED_WITH*1..2]-(n:Researcher) " +
      "WHERE id(r) = $researcherId AND id(n) <> $researcherId AND length(p) <= $maxDepth " +
      "AND all(x IN relationships(p) WHERE x.window = $window AND x.prov_runId = $runId) " +
      "AND all(y IN nodes(p) WHERE y.prov_runId = $runId) " +
      "RETURN id(n) AS neighbourId, n.displayName AS displayName, min(length(p)) AS hops " +
      "ORDER BY hops ASC, neighbourId ASC LIMIT $limit"

/** The closed set of runtime graph queries. There is no way to add a template at run time, and
  * [[GraphTemplate.parameterNames]] is exactly the set of `$placeholders` in its text.
  *
  * COAUTHORED_WITH edges are stored once, from the canonically smaller researcher ID to the larger
  * one (core `CanonicalOrder`): the edge-between template therefore needs the canonical order,
  * which [[GraphQueries.render]] applies.
  */
enum GraphTemplate(val id: String, val text: String, val parameterNames: Set[String]):
  /** Read once when a read port opens, to check the graph's recorded scope; not a caller query. */
  case RecordedScope
      extends GraphTemplate("recorded-scope-v1", GraphQueryText.RecordedScope, Set.empty)

  /** Read once when a read port opens, after the scope check, to learn the current run. */
  case CurrentRun
      extends GraphTemplate("current-run-v2", GraphQueryText.CurrentRun, Set.empty)
  case ResearcherById
      extends GraphTemplate(
        "researcher-by-id-v2",
        GraphQueryText.ResearcherById,
        Set("researcherId", "runId")
      )
  case CoauthorsInWindow
      extends GraphTemplate(
        "coauthors-in-window-v2",
        GraphQueryText.CoauthorsInWindow,
        Set("researcherId", "window", "limit", "runId")
      )
  case CoauthorEdgeBetween
      extends GraphTemplate(
        "coauthor-edge-between-v2",
        GraphQueryText.CoauthorEdgeBetween,
        Set("researcherA", "researcherB", "window", "runId")
      )
  case CoauthorNeighbourhood
      extends GraphTemplate(
        "coauthor-neighbourhood-v2",
        GraphQueryText.CoauthorNeighbourhood,
        Set("researcherId", "window", "maxDepth", "limit", "runId")
      )

object GraphTemplate:
  val All: Vector[GraphTemplate] = values.toVector

/** A validated, bound query: the template's constant text plus the typed parameter map. Only
  * [[GraphQueries]] can make one, so a value the validators did not see never reaches an executor.
  * An executor sends `text` and `parametersJson` and nothing else (Neptune takes parameters as a
  * JSON object string next to the query).
  *
  * @param maxRows
  *   the most rows the executor may return; the read port refuses more
  * @param timeoutMillis
  *   the client-side time budget for the call
  */
final class RenderedQuery private[storage] (
    val template: GraphTemplate,
    val text: String,
    val parameters: SortedMap[String, QueryParam],
    val timeoutMillis: Long,
    val maxRows: Int
):
  def parametersJson: String =
    ujson.write(ujson.Obj.from(parameters.toVector.map((k, v) => k -> v.toJson)))

  override def toString: String = s"RenderedQuery(${template.id}, ${parameters.keys.mkString(",")})"

/** A typed runtime request. Each one maps to one template. */
sealed trait GraphQuery:
  def timeoutMillis: Long

/** A researcher with its per-window metrics. `window = None` returns the windows the CURRENT run
  * wrote for that researcher (a window another run left on the node is never returned). An empty
  * `metrics` for a served window means P = 0 in the current run: Spark writes a researcher's
  * metrics for a window only when P > 0, and a window the current run no longer wrote for this
  * researcher reads the same as one it never had (see `ResearcherView`).
  */
final case class ResearcherLookup(
    researcherId: String,
    window: Option[YearWindow] = None,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** Coauthors of a researcher in one window, with edge properties and the evidence pointer. */
final case class CoauthorsQuery(
    researcherId: String,
    window: YearWindow,
    limit: Int = GraphQueryLimits.DefaultResults,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** The coauthor edge between two researchers in one window (either order). */
final case class CoauthorEdgeQuery(
    researcherA: String,
    researcherB: String,
    window: YearWindow,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

/** Researchers reachable over at most `maxDepth` COAUTHORED_WITH hops inside one window. */
final case class NeighbourhoodQuery(
    researcherId: String,
    window: YearWindow,
    maxDepth: Int = GraphQueryLimits.MaxDepth,
    limit: Int = GraphQueryLimits.DefaultResults,
    timeoutMillis: Long = GraphQueryLimits.DefaultTimeoutMillis
) extends GraphQuery

object GraphQueries:
  import GraphQueryLimits.*

  private def shown(s: String): String = ObjectStoreRules.show(Option(s).getOrElse("null").take(64))

  private def researcher(name: String, id: String): Either[StorageError, String] =
    if id == null || !ResearcherId.isAnchored(id) then
      Left(StorageError.InvalidArgument(s"$name is not a scr:v2 researcher ID: ${shown(id)}"))
    else Right(id)

  private def window(name: String, w: YearWindow): Either[StorageError, YearWindow] =
    if w == null then Left(StorageError.InvalidArgument(s"$name is missing"))
    else
      val errs = Checks.window(name, w)
      if errs.isEmpty then Right(w)
      else Left(StorageError.InvalidArgument(errs.map(_.toString).mkString("; ")))

  private def limit(n: Int): Either[StorageError, Int] =
    if n < 1 then Left(StorageError.InvalidArgument(s"limit must be at least 1, got $n"))
    else if n > MaxResults then Left(StorageError.TooLarge("limit", n.toLong, MaxResults.toLong))
    else Right(n)

  private def depth(n: Int): Either[StorageError, Int] =
    if n < 1 then Left(StorageError.InvalidArgument(s"maxDepth must be at least 1, got $n"))
    else if n > MaxDepth then
      Left(StorageError.TooLarge("neighbourhood depth", n.toLong, MaxDepth.toLong))
    else Right(n)

  private def timeout(ms: Long): Either[StorageError, Long] =
    if ms < MinTimeoutMillis then
      Left(StorageError.InvalidArgument(s"timeoutMillis must be at least $MinTimeoutMillis"))
    else if ms > MaxTimeoutMillis then
      Left(StorageError.TooLarge("timeoutMillis", ms, MaxTimeoutMillis))
    else Right(ms)

  /** The scope read a port issues when it opens. It has no caller-supplied value. */
  private[storage] def renderRecordedScope(): Either[StorageError, RenderedQuery] =
    bind(GraphTemplate.RecordedScope, Map.empty, DefaultTimeoutMillis, 2)

  /** The current-run read a port issues right after the scope check. It has no value either. */
  private[storage] def renderCurrentRun(): Either[StorageError, RenderedQuery] =
    bind(GraphTemplate.CurrentRun, Map.empty, DefaultTimeoutMillis, 2)

  /** A window the current run does not serve is refused, not answered with nothing: an empty answer
    * for a window outside the run would read as "no collaboration", when the truth is "this graph
    * holds no data for that window".
    */
  private def served(
      w: YearWindow,
      run: RunPointer
  ): Either[StorageError, YearWindow] =
    if run.serves(w) then Right(w)
    else Left(StorageError.WindowNotServed(w.key, run.runId, run.windows))

  private def runParam(run: RunPointer): (String, QueryParam) =
    "runId" -> QueryParam.Text(run.runId)

  /** Validates a request and binds it to its template, for the graph's current run `run` (the
    * pointer the port read when it opened). A window outside the run's window set is refused. The
    * run ID travels as the `runId` parameter. Any failure returns before an executor is involved.
    */
  def render(q: GraphQuery, run: RunPointer): Either[StorageError, RenderedQuery] = q match
    case _ if run == null => Left(StorageError.InvalidArgument("a query needs the current run"))
    case ResearcherLookup(id, w, t) =>
      for
        r <- researcher("researcherId", id)
        _ <- w.fold[Either[StorageError, Unit]](Right(()))(x =>
          window("window", x).flatMap(served(_, run)).map(_ => ())
        )
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.ResearcherById,
          Map("researcherId" -> QueryParam.Text(r), runParam(run)),
          t,
          1
        )
      yield b
    case CoauthorsQuery(id, w, n, t) =>
      for
        r <- researcher("researcherId", id)
        win <- window("window", w).flatMap(served(_, run))
        l <- limit(n)
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.CoauthorsInWindow,
          Map(
            "researcherId" -> QueryParam.Text(r),
            "window" -> QueryParam.Text(win.key),
            "limit" -> QueryParam.Whole(l.toLong),
            runParam(run)
          ),
          t,
          l
        )
      yield b
    case CoauthorEdgeQuery(a, b0, w, t) =>
      for
        ra <- researcher("researcherA", a)
        rb <- researcher("researcherB", b0)
        pair <- CanonicalOrder.pair(ra, rb).left.map(_ =>
          StorageError.InvalidArgument("a coauthor edge needs two different researchers")
        )
        win <- window("window", w).flatMap(served(_, run))
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.CoauthorEdgeBetween,
          Map(
            "researcherA" -> QueryParam.Text(pair._1),
            "researcherB" -> QueryParam.Text(pair._2),
            "window" -> QueryParam.Text(win.key),
            runParam(run)
          ),
          t,
          1
        )
      yield b
    case NeighbourhoodQuery(id, w, d, n, t) =>
      for
        r <- researcher("researcherId", id)
        win <- window("window", w).flatMap(served(_, run))
        dd <- depth(d)
        l <- limit(n)
        _ <- timeout(t)
        b <- bind(
          GraphTemplate.CoauthorNeighbourhood,
          Map(
            "researcherId" -> QueryParam.Text(r),
            "window" -> QueryParam.Text(win.key),
            "maxDepth" -> QueryParam.Whole(dd.toLong),
            "limit" -> QueryParam.Whole(l.toLong),
            runParam(run)
          ),
          t,
          l
        )
      yield b

  /** The one place query text and parameters meet. The text is always the template's constant; the
    * parameters are checked for name, count, size and control characters but never inspected for
    * "dangerous" content, because they are data and never become query text. (Package-private so
    * tests can bind values that the domain validators would already have refused.)
    */
  private[storage] def bind(
      template: GraphTemplate,
      params: Map[String, QueryParam],
      timeoutMillis: Long,
      maxRows: Int
  ): Either[StorageError, RenderedQuery] =
    val sorted = SortedMap.from(params)
    if sorted.keySet != template.parameterNames then
      Left(
        StorageError.InvalidArgument(
          s"template ${template.id} takes parameters ${template.parameterNames.toVector.sorted.mkString(",")}"
        )
      )
    else if sorted.size > MaxParameters then
      Left(StorageError.TooLarge("query parameters", sorted.size.toLong, MaxParameters.toLong))
    else
      sorted.collectFirst {
        case (k, v) if v.size > MaxParameterChars => k -> v.size
      } match
        case Some((k, n)) =>
          Left(StorageError.TooLarge(s"parameter $k", n.toLong, MaxParameterChars.toLong))
        case None =>
          val ctrl = sorted.collectFirst {
            case (k, QueryParam.Text(v)) if v.exists(c => c < ' ' || c == '\u007f') => k
          }
          ctrl match
            case Some(k) =>
              Left(StorageError.InvalidArgument(s"parameter $k holds a control character"))
            case None =>
              Right(new RenderedQuery(template, template.text, sorted, timeoutMillis, maxRows))
