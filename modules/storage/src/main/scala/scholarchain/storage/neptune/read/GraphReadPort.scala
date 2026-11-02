package scholarchain.storage.neptune.read

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.ids.{
  CanonicalOrder,
  CoauthorEdgeId,
  CommunityId,
  ComponentId,
  ResearcherId,
  RunId,
  WorkId
}
import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.{CollaborationMetric, RunScope, YearWindow}
import scholarchain.core.validation.Checks
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.manifest.JsonFields
import scholarchain.storage.neptune.{
  GraphColumnContract,
  GraphScope,
  GraphTargets,
  ReadOnlyGraphConnection,
  RunPointer
}
import scholarchain.storage.s3.ObjectStoreRules

// ------------------------------------------------------------------ typed results

/** One window's metrics of a researcher, as the loader stored them (`m_<start>_<end>_<metric>`).
  * Metrics stay separate (CLAUDE.md): there is no combined score.
  */
final case class WindowMetricsView(
    window: YearWindow,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    weightedDegree: Double,
    componentId: String,
    metricVersion: String,
    communityId: Option[String],
    bridgeScore: Option[Double],
    bridgeMethod: Option[String],
    coreness: Option[Long],
    componentSize: Long,
    inLargestComponent: Boolean,
    communitySize: Option[Long],
    crossCommunityDegree: Long,
    crossCommunityWeight: Long,
    otherCommunitiesConnected: Long,
    maximumTeamWorkCount: Long,
    oversizeWorkCount: Long,
    maximumTeamWorkIds: Vector[String]
)

/** A researcher with the identity facts and the per-window metrics. `identityStatus` is one of
  * [[GraphColumnContract.IdentityStatuses]]; `sourceDatasets` are core `SourceType` wire values.
  *
  * `metrics` holds only the windows the CURRENT run wrote for this researcher. An empty `metrics`
  * for a window the port serves means P = 0 in the current run: Spark's per-window vertex set is
  * the researchers with P > 0, so a researcher with no publications in the window has no metrics
  * there. A window the researcher lost since the previous run reads the same way, because telling
  * them apart would expose the previous run's state ("the previous run or nothing, never a mix").
  */
final case class ResearcherView(
    researcherId: String,
    displayName: String,
    identityPolicyVersion: String,
    identityStatus: String,
    mentionCount: Long,
    sourceDatasets: Vector[String],
    metrics: Vector[WindowMetricsView]
)

/** Where the full support of an edge lives: the Spark support table and the key in it (the edge
  * ID).
  */
final case class EvidencePointer(table: String, key: String)

/** The properties of one COAUTHORED_WITH edge, with the pointer back to its supporting works. */
final case class CoauthorLink(
    edgeId: String,
    window: YearWindow,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    policyVersion: String,
    representativeWorkIds: Vector[String],
    evidence: EvidencePointer
)

final case class CoauthorView(coauthorId: String, coauthorName: String, link: CoauthorLink)

/** `researcherA` sorts before `researcherB` (the stored direction). */
final case class CoauthorEdgeView(researcherA: String, researcherB: String, link: CoauthorLink)

final case class NeighbourView(researcherId: String, displayName: String, hops: Int)

/** At most [[GraphQueryLimits.MaxListedIds]] values of a list, sorted, and how many distinct values
  * the store returned. `truncated` says the list was cut: the caller never reads a short list as a
  * complete one.
  */
final case class BoundedIds(values: Vector[String], totalDistinct: Int):
  def truncated: Boolean = values.size < totalDistinct

/** What the RESOLVES_TO relationships of one candidate say about the name's mentions: every
  * distinct resolution status and match outcome among them, the policy versions that produced them,
  * and the lowest and highest match confidence. Nothing is merged: one candidate with a `LINKED`
  * and a `CONFLICT_CANDIDATE` mention shows both. `policyVersions` is empty only when the stored
  * relationships carry no policy version (it is not defaulted).
  */
final case class ResolutionSummary(
    statuses: Vector[String],
    outcomes: Vector[String],
    policyVersions: Vector[String],
    minConfidence: Double,
    maxConfidence: Double
)

/** One researcher the name resolves to in the current run.
  *
  * `identityStatus` is the researcher's own status (one of
  * [[GraphColumnContract.IdentityStatuses]], so `CONFLICT_CANDIDATE`, `UNRESOLVED_CANDIDATE`,
  * `REJECTED_ONLY` and `NO_CANDIDATE` candidates are returned like any other).
  * `researcherMentionCount` is all mentions of the researcher; `nameMentionCount` is those with
  * this name. `affiliationIds` are the researcher's, not the mentions' (the graph stores
  * AFFILIATED_WITH on the researcher). Coauthor context is not here: use `coauthors`.
  */
final case class NameCandidate(
    researcherId: String,
    displayName: String,
    identityStatus: String,
    identityPolicyVersion: String,
    researcherMentionCount: Long,
    nameMentionCount: Long,
    resolution: ResolutionSummary,
    sourceAuthorIds: BoundedIds,
    orcids: BoundedIds,
    affiliationIds: BoundedIds
)

/** All candidates of a name up to the request's limit, most mentions first, ties by researcher ID.
  * `truncated` is true when the store held more candidates than `limit`: the list is then not the
  * complete answer. The port never chooses one candidate.
  */
final case class NameCandidates(
    normalizedName: String,
    limit: Int,
    candidates: Vector[NameCandidate],
    truncated: Boolean
)

/** One row of a ranking. `position` counts from 1 in the returned order; equal values are ordered
  * by researcher ID and keep distinct positions. `value` is the stored metric (counts are whole
  * numbers). `bridgeMethod` is set only for the bridge ranking, and only when the window records
  * one.
  */
final case class RankedResearcher(
    position: Int,
    researcherId: String,
    displayName: String,
    value: Double,
    metricVersion: String,
    bridgeMethod: Option[String]
)

/** The top of one metric in one window, highest first. A researcher without the metric in the
  * window (an optional metric the run did not produce, or a researcher with P = 0) is not a row;
  * nothing is counted as 0. `truncated` is true when more researchers than `limit` have the metric.
  */
final case class RankedResearchers(
    metric: CollaborationMetric,
    window: YearWindow,
    limit: Int,
    rows: Vector[RankedResearcher],
    truncated: Boolean
)

// ------------------------------------------------------------------ ports

/** The RUNTIME (read) side of the Neptune graph. It shares nothing with the write port
  * [[scholarchain.storage.neptune.GraphTarget]]: no write, upsert, claim or delete method, no
  * write-port type in any signature. Every method validates its request first and returns `Left`
  * without touching the store when the request is invalid. Results are typed; a result that does
  * not match its template's shape is refused (`StorageError.Invalid`), never defaulted.
  */
trait GraphReadPort:
  /** `None` when no such researcher exists. */
  def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]]
  def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]]

  /** One page of the coauthors of a researcher in a window, ordered by coauthor researcher ID, with
    * the opaque cursor of the next page (P-5, `coauthors-page-v1`). A cursor issued for another
    * run, window or researcher, or one that was altered, is refused with `InvalidArgument`.
    *
    * The default refuses: a port that does not page says so instead of answering with a different
    * order. [[ExecutorGraphReadPort]] implements it; the fakes of other modules need not.
    */
  def coauthorsPage(q: CoauthorsPageQuery): Either[StorageError, CoauthorPage] =
    Left(StorageError.InvalidArgument("this graph read port does not page coauthors"))

  /** `None` when the two researchers have no edge in the window. */
  def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]]
  def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]]

  /** The researchers an already-normalized name resolves to in the current run (D-02 Q1). An empty
    * `candidates` means no mention of that name resolves to any researcher of the run.
    */
  def candidatesByNormalizedName(
      q: MentionsByNormalizedNameQuery
  ): Either[StorageError, NameCandidates]

  /** The top researchers of one metric in one served window (D-02 Q3). */
  def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers]

/** What a Neptune SDK or HTTP adapter implements: send one [[RenderedQuery]] (its constant text and
  * parameter JSON), return the `results` rows. It is bound to a [[ReadOnlyGraphConnection]] by
  * type, so an executor cannot be given a writer credential. Only `StorageError.Transient` may be
  * retried by the caller.
  */
trait GraphQueryExecutor:
  def connection: ReadOnlyGraphConnection
  def execute(query: RenderedQuery): Either[StorageError, Vector[ujson.Value]]

/** The read port over an executor. It validates and binds the request ([[GraphQueries.render]]),
  * retries only transient failures under a bounded policy (law 7), checks the row count against the
  * request's bound, and decodes strictly.
  *
  * The only way to get one is [[ExecutorGraphReadPort.open]] (the constructor is private). `open`
  * reads the scope the graph records about itself, once, and refuses unless it equals the scope the
  * caller expects (D-05, D-29 item 2). The claim is not read again per query: `scope` is what was
  * verified when the port opened.
  *
  * Then `open` reads the graph's current-run pointer once (D-32), and the port serves that run:
  *   - a graph with no pointer, or a malformed one, does not open (no data query was sent);
  *   - only windows in the pointer's window set are served: a request for another window is refused
  *     with the typed `StorageError.WindowNotServed` before any query (not `InvalidArgument`, so a
  *     caller can tell it apart), because an empty answer would read as "no collaboration" for a
  *     window the graph holds no data for;
  *   - only Researcher nodes and COAUTHORED_WITH edges whose `prov_runId` is the pointer's run are
  *     returned (the run ID is a query parameter), and of a researcher's properties only the
  *     windows of the pointer's set are read, with the optional metrics each window lists. A window
  *     of that set is read for a researcher only if the researcher's own `m_<w>_runId` is the
  *     pointer's run too (D-34 item 1): a window the run keeps for others but not for this
  *     researcher is not present for it.
  *
  * The port is pinned to the run it opened on. A load that completes later moves the pointer; this
  * port then finds nothing of the new run (never a mix of two runs) until a new port is opened.
  */
final class ExecutorGraphReadPort private (
    executor: GraphQueryExecutor,
    policy: RetryPolicy,
    val scope: GraphScope
) extends GraphReadPort:
  private val lock = new Object
  private var retried = 0
  private var exhausted = 0
  @volatile private var pinned: Option[RunPointer] = None

  // the closed map of rank query texts for the pinned run, built once with the pointer
  @volatile private var pinnedRanks: Option[RankTexts] = None

  /** The run this port serves: the graph's pointer as read when the port opened. */
  def pointer: RunPointer = pinned.getOrElse(
    throw new IllegalStateException("a read port is pinned to a run before open returns it")
  )

  /** Retries performed so far (not counting first attempts). */
  def retries: Int = lock.synchronized(retried)

  /** Calls that still failed after the last attempt. */
  def exhaustedCalls: Int = lock.synchronized(exhausted)

  private def attempt(q: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
    @scala.annotation.tailrec
    def loop(n: Int): Either[StorageError, Vector[ujson.Value]] =
      executor.execute(q) match
        case Left(e) if e.transient && n < policy.maxAttempts =>
          lock.synchronized { retried += 1 }
          policy.sleep(policy.delayBefore(n))
          loop(n + 1)
        case Left(e) if e.transient =>
          lock.synchronized { exhausted += 1 }
          Left(e)
        case other => other
    loop(1)

  private def fetch(rq: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
    attempt(rq).flatMap { rows =>
      if rows.size > rq.maxRows then
        Left(
          StorageError.Invalid(
            s"graph query result ${rq.template.id}",
            Vector(s"${rows.size} rows returned, over the request bound of ${rq.maxRows}")
          )
        )
      else Right(rows)
    }

  private def run(q: GraphQuery): Either[StorageError, Vector[ujson.Value]] =
    GraphQueries.render(q, pointer, pinnedRanks.getOrElse(RankTexts.of(pointer))).flatMap(fetch)

  /** The one scope read. A transient fault is retried under the same bounded policy as every other
    * read (the read is idempotent); if it still fails, the port does not open. An error is never a
    * match. Absent, malformed, or different claims all refuse.
    */
  private def verifyScope(): Either[StorageError, Unit] =
    GraphQueries.renderRecordedScope().flatMap(fetch).flatMap(ResultDecoder.recordedScope).flatMap {
      case None => Left(StorageError.TargetNotClaimed("neptune graph (read side)"))
      case Some(recorded) => GraphTargets.compare(recorded, scope)
    }

  /** The second and last read of `open`: the current-run pointer. Same retry as every read. No
    * pointer is a refusal, not an empty graph: a graph that records a scope but no completed load
    * has nothing a reader may serve.
    */
  private def pinPointer(): Either[StorageError, Unit] =
    GraphQueries.renderCurrentRun().flatMap(fetch).flatMap(ResultDecoder.currentRun).flatMap {
      case None =>
        Left(
          StorageError.IntegrityFailure(
            "neptune graph (read side) records a scope but no current-run pointer: no load has completed"
          )
        )
      case Some(p) =>
        pinned = Some(p)
        pinnedRanks = Some(RankTexts.of(p))
        Right(())
    }

  def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]] =
    run(q).flatMap(ResultDecoder.researcher(q, pointer, _))

  def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]] =
    run(q).flatMap(ResultDecoder.coauthors(q, _))

  override def coauthorsPage(q: CoauthorsPageQuery): Either[StorageError, CoauthorPage] =
    run(q).flatMap(ResultDecoder.coauthorsPage(q, pointer, _))

  def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]] =
    run(q).flatMap(ResultDecoder.coauthorEdge(q, _))

  def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]] =
    run(q).flatMap(ResultDecoder.neighbourhood(q, _))

  def candidatesByNormalizedName(
      q: MentionsByNormalizedNameQuery
  ): Either[StorageError, NameCandidates] =
    run(q).flatMap(NameRankDecoder.candidates(q, _))

  def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers] =
    run(q).flatMap(NameRankDecoder.ranking(q, _))

object ExecutorGraphReadPort:
  /** Opens a read port for a graph that must record exactly `expected` (environment and run scope)
    * and hold a current-run pointer. On success the graph's claim was read once and matched, and
    * its pointer was read once. On any failure no port exists and no data query was sent: at most
    * the scope read and the pointer read, and an invalid `expected` is refused with zero calls.
    */
  def open(
      executor: GraphQueryExecutor,
      expected: GraphScope,
      policy: RetryPolicy = RetryPolicy.Default
  ): Either[StorageError, ExecutorGraphReadPort] =
    if executor == null || policy == null then
      Left(StorageError.InvalidArgument("a read port needs an executor and a retry policy"))
    else if expected == null || expected.environment == null || expected.runScope == null then
      Left(StorageError.InvalidArgument("a read port needs the expected environment and run scope"))
    else
      val port = new ExecutorGraphReadPort(executor, policy, expected)
      port.verifyScope().flatMap(_ => port.pinPointer()).map(_ => port)

// ------------------------------------------------------------------ strict decoding

/** Turns result rows into typed views. A missing, null, mistyped or unknown field, an ID that fails
  * its core validator, or a row that contradicts the request (another researcher, another window)
  * refuses the whole result. At most [[ResultDecoder.MaxProblems]] problems are reported.
  */
private[storage] object ResultDecoder:
  val MaxProblems: Int = 50

  private val MetricName = "^m_([0-9]{4})_([0-9]{4})_([A-Za-z]+)$".r
  private val WindowKey = "^([0-9]{4})-([0-9]{4})$".r

  /** The always-present per-window metrics. `presentOptionalJson` is the window's list of the
    * optional metrics it holds (D-32): the optional keys not on it are not read.
    */
  private val RequiredMetrics = Vector(
    GraphColumnContract.PresentOptionalProperty,
    "publicationCount",
    "distinctCoauthorCount",
    "totalCoauthorOccurrences",
    "averageCoauthorsPerPaper",
    "maximumCoauthorsOnOnePaper",
    "weightedDegree",
    "componentId",
    "metricVersion",
    "componentSize",
    "inLargestComponent",
    "crossCommunityDegree",
    "crossCommunityWeight",
    "otherCommunitiesConnected",
    "maximumTeamWorkCount",
    "oversizeWorkCount",
    "maximumTeamWorkIdsJson"
  )
  private val OptionalMetrics = GraphColumnContract.OptionalWindowMetrics
  private val AllMetrics = (RequiredMetrics ++ OptionalMetrics).toSet

  private def fail[A](template: GraphTemplate, problems: Iterable[String]): Left[StorageError, A] =
    val shown = problems.toVector.take(MaxProblems)
    val more = problems.size - shown.size
    Left(
      StorageError.Invalid(
        s"graph query result ${template.id}",
        shown ++ (if more > 0 then Vector(s"... and $more more problem(s)") else Vector.empty)
      )
    )

  private def objects(
      rows: Vector[ujson.Value],
      path: String,
      problems: ArrayBuffer[String]
  ): Vector[(ujson.Obj, String)] =
    rows.zipWithIndex.flatMap {
      case (o: ujson.Obj, i) => Some((o, s"$path[$i]"))
      case (_, i) => problems += s"$path[$i]: row must be an object"; None
    }

  // ---- recorded scope

  /** `Right(None)` only for zero rows (an unloaded graph). A row that is not an object, has a
    * missing, mistyped or unknown field, or names an unknown environment or run scope refuses, and
    * so do two rows.
    */
  def recordedScope(rows: Vector[ujson.Value]): Either[StorageError, Option[GraphScope]] =
    val template = GraphTemplate.RecordedScope
    val problems = ArrayBuffer.empty[String]
    val got = objects(rows, template.id, problems)
    if got.size > 1 then problems += s"${template.id}: ${got.size} rows; a graph records one scope"
    val scope = got.headOption.flatMap { (row, path) =>
      val f = new JsonFields(row, path)
      val env = f.str("environment")
      val run = f.str("runScope")
      f.noOtherKeys(Set("environment", "runScope"))
      problems ++= f.problems
      val e = DeploymentEnvironment.values.find(_.wire == env)
      if env.nonEmpty && e.isEmpty then
        problems += s"$path.environment: ${ObjectStoreRules.show(env)} is not dev or staging"
      val r = RunScope.values.find(_.wire == run)
      if run.nonEmpty && r.isEmpty then
        problems += s"$path.runScope: ${ObjectStoreRules.show(run)} is not bounded or full"
      for a <- e; b <- r yield GraphScope(a, b)
    }
    if problems.nonEmpty then fail(template, problems) else Right(scope)

  // ---- current run

  /** `Right(None)` only for zero rows (a graph no load has completed on). A row that is not an
    * object, has a missing, mistyped or unknown field, holds a malformed run ID, window set,
    * generation (below 1 or a non-whole number) or load token, and two rows, all refuse.
    */
  def currentRun(rows: Vector[ujson.Value]): Either[StorageError, Option[RunPointer]] =
    val template = GraphTemplate.CurrentRun
    val problems = ArrayBuffer.empty[String]
    val got = objects(rows, template.id, problems)
    if got.size > 1 then problems += s"${template.id}: ${got.size} rows; a graph has one pointer"
    val pointer = got.headOption.flatMap { (row, path) =>
      val f = new JsonFields(row, path)
      val run = f.str("runId")
      val windowsText = f.str("windowsJson")
      val generation = f.nonNegativeLong("generation")
      val token = f.str("loadToken")
      f.noOtherKeys(Set("runId", "windowsJson", "generation", "loadToken"))
      problems ++= f.problems
      if f.problems.nonEmpty then None
      else
        scala.util.Try(ujson.read(windowsText).arr.map(_.str).toVector).toOption match
          case None =>
            problems += s"$path.windowsJson: must be a JSON array of window keys"
            None
          case Some(ws) =>
            val ps = RunPointer.problems(run, ws, generation, token)
            ps.foreach(m => problems += s"$path: $m")
            if ps.isEmpty then RunPointer.of(run, ws, generation, token).toOption else None
    }
    if problems.nonEmpty then fail(template, problems) else Right(pointer)

  // ---- researcher

  def researcher(
      q: ResearcherLookup,
      run: RunPointer,
      rows: Vector[ujson.Value]
  ): Either[StorageError, Option[ResearcherView]] =
    val template = GraphTemplate.ResearcherById
    val problems = ArrayBuffer.empty[String]
    val got = objects(rows, template.id, problems)
    if got.size > 1 then problems += s"${template.id}: ${got.size} rows for a single-row query"
    val view = got.headOption.flatMap((row, path) => researcherRow(q, run, row, path, problems))
    if problems.nonEmpty then fail(template, problems) else Right(view)

  private def researcherRow(
      q: ResearcherLookup,
      run: RunPointer,
      row: ujson.Obj,
      path: String,
      problems: ArrayBuffer[String]
  ): Option[ResearcherView] =
    val top = new JsonFields(row, path)
    val node = top.obj("r")
    top.noOtherKeys(Set("r"))
    problems ++= top.problems
    node.flatMap { n =>
      val f = new JsonFields(n, s"$path.r")
      val id = f.str("~id")
      val entityType = f.str("~entityType")
      val labels = f.strings("~labels")
      val props = f.obj("~properties")
      f.noOtherKeys(Set("~id", "~entityType", "~labels", "~properties"))
      problems ++= f.problems
      if id.nonEmpty && id != q.researcherId then
        problems += s"$path.r.~id: ${ObjectStoreRules.show(id)} is not the requested researcher"
      if entityType.nonEmpty && entityType != "node" then
        problems += s"$path.r.~entityType: must be node"
      if f.problems.isEmpty && !labels.contains("Researcher") then
        problems += s"$path.r.~labels: must include Researcher"
      props.flatMap(p => researcherProps(q, run, id, p, s"$path.r.~properties", problems))
    }

  private def researcherProps(
      q: ResearcherLookup,
      run: RunPointer,
      id: String,
      props: ujson.Obj,
      path: String,
      problems: ArrayBuffer[String]
  ): Option[ResearcherView] =
    val before = problems.size
    val f = new JsonFields(props, path)
    val name = f.str("displayName")
    val policy = f.str("identityPolicyVersion")
    val status = f.str("identityStatus")
    val mentionCount = f.nonNegativeLong("mentionCount")
    val sourcesJson = f.str("sourceDatasetsJson")
    val provRun = f.str("prov_runId")
    val identityClean = f.problems.isEmpty
    problems ++= f.problems
    // the query already filters on the run; a node of another run is refused here as well
    if provRun.nonEmpty && provRun != run.runId then
      problems += s"$path.prov_runId: ${ObjectStoreRules.show(provRun)} is not the current run ${run.runId}"
    if identityClean && mentionCount < 1 then
      problems += s"$path.mentionCount: must be at least 1"
    if status.nonEmpty && !GraphColumnContract.IdentityStatuses.contains(status) then
      problems += s"$path.identityStatus: unknown status ${ObjectStoreRules.show(status)}"
    val sources = parseSourceDatasets(sourcesJson, s"$path.sourceDatasetsJson", problems)

    val keys = props.value.keys.toVector.filter(_.startsWith("m_")).sorted
    // only the windows of the current run are read; the properties of any other window are
    // leftovers of an older run (they stay in the graph until a human approves their removal) and
    // are neither validated nor counted. So the window count is bounded by the pointer's window
    // set (RunPointer.MaxWindows), and stale windows cannot make a researcher unreadable.
    val grouped = keys.flatMap { k =>
      k match
        case MetricName(s, e, metric) =>
          Option.when(run.windows.contains(s"$s-$e"))(((s.toInt, e.toInt), metric, k))
        case _ =>
          problems += s"$path.${ObjectStoreRules.show(k)}: not a metric property name"
          None
    }.groupBy(_._1)

    // A window of the pointer's set is served for THIS researcher only when the run that wrote it
    // (`m_<w>_runId`) is the pointer's run (D-34 item 1). A window the run keeps for others but
    // not for this researcher still holds an older run's values here: it is treated as not
    // present, and none of its keys is read.
    val metrics = grouped.toVector.sortBy(_._1).flatMap { case ((s, e), entries) =>
      val here = s"$path.m_${s}_${e}"
      if writtenByCurrentRun(entries, props, here, run, problems) then
        metricsOf(
          YearWindow(s, e),
          entries.filterNot(_._2 == GraphColumnContract.RunIdProperty).map(x => x._2 -> x._3),
          props,
          path,
          problems
        )
      else None
    }
    if problems.size != before || id.isEmpty then None
    else
      val shownMetrics = q.window.fold(metrics)(w => metrics.filter(_.window == w))
      Some(ResearcherView(id, name, policy, status, mentionCount, sources, shownMetrics))

  /** True when the window's `m_<w>_runId` names the pointer's run. An absent value, or another
    * run's, is a window an older run wrote: not present. A value that is not a string, or not a run
    * ID, is a corrupt write and refuses the lookup (never defaulted).
    */
  private def writtenByCurrentRun(
      entries: Vector[((Int, Int), String, String)],
      props: ujson.Obj,
      here: String,
      run: RunPointer,
      problems: ArrayBuffer[String]
  ): Boolean =
    entries.find(_._2 == GraphColumnContract.RunIdProperty) match
      case None => false
      case Some((_, _, key)) =>
        props.value(key) match
          case ujson.Str(v) if RunId.isValid(v) => v == run.runId
          case _ =>
            problems += s"$here.${GraphColumnContract.RunIdProperty}: must be a run ID"
            false

  /** The stored `sourceDatasetsJson`: a JSON array of sorted, distinct core source dataset names.
    */
  private def parseSourceDatasets(
      text: String,
      path: String,
      problems: ArrayBuffer[String]
  ): Vector[String] =
    if text.isEmpty then Vector.empty
    else
      scala.util.Try(ujson.read(text).arr.map(_.str).toVector).toOption match
        case None =>
          problems += s"$path: must be a JSON array of strings"
          Vector.empty
        case Some(xs) =>
          GraphColumnContract.checkSourceDatasets(xs).foreach(m => problems += s"$path: $m")
          xs

  /** The stored `presentOptionalJson`: a JSON array of optional metric names, sorted and without
    * duplicates, each one of [[GraphColumnContract.OptionalWindowMetrics]].
    */
  private def parsePresent(
      text: String,
      path: String,
      problems: ArrayBuffer[String]
  ): Set[String] =
    if text.isEmpty then Set.empty // a missing property is already reported
    else
      scala.util.Try(ujson.read(text).arr.map(_.str).toVector).toOption match
        case None =>
          problems += s"$path: must be a JSON array of metric names"
          Set.empty
        case Some(xs) =>
          val unknown = xs.filterNot(OptionalMetrics.contains)
          if unknown.nonEmpty then
            problems += s"$path: unknown optional metric ${ObjectStoreRules.show(unknown.head)}"
          if xs != xs.distinct.sorted then
            problems += s"$path: must be sorted and without duplicates"
          xs.toSet

  /** The stored `maximumTeamWorkIdsJson`: a non-empty JSON array of work IDs. */
  private def parseWorkIds(
      text: String,
      path: String,
      problems: ArrayBuffer[String]
  ): Vector[String] =
    if text.isEmpty then Vector.empty
    else
      scala.util.Try(ujson.read(text).arr.map(_.str).toVector).toOption match
        case Some(xs) if xs.nonEmpty && xs.forall(WorkId.isValid) => xs
        case _ =>
          problems += s"$path: must be a non-empty JSON array of work IDs"
          Vector.empty

  private def metricsOf(
      window: YearWindow,
      entries: Vector[(String, String)],
      props: ujson.Obj,
      path: String,
      problems: ArrayBuffer[String]
  ): Option[WindowMetricsView] =
    val here = s"$path.m_${window.startYear}_${window.endYear}"
    val before = problems.size
    val windowErrs = Checks.window(here, window)
    windowErrs.foreach(e => problems += e.toString)
    val byName = entries.toMap
    val sub = ujson.Obj.from(byName.toVector.map((m, key) => m -> props.value(key)))
    val f = new JsonFields(sub, here)
    val unknown = byName.keys.filterNot(AllMetrics.contains).toVector.sorted
    unknown.foreach(u => problems += s"$here.${ObjectStoreRules.show(u)}: unknown metric")
    val pub = f.nonNegativeLong("publicationCount")
    val distinct = f.nonNegativeLong("distinctCoauthorCount")
    val total = f.nonNegativeLong("totalCoauthorOccurrences")
    val avg = f.finiteDouble("averageCoauthorsPerPaper")
    val max = f.nonNegativeLong("maximumCoauthorsOnOnePaper")
    val degree = f.finiteDouble("weightedDegree")
    val component = f.str("componentId")
    val version = f.str("metricVersion")
    // the window's own list says which optional metrics this run produced for it; an optional key
    // that is not on it is a value an older run left behind, and is not read (D-32). A listed key
    // that is missing is a problem like any other missing metric.
    val presentText = f.str(GraphColumnContract.PresentOptionalProperty)
    val present =
      parsePresent(presentText, s"$here.${GraphColumnContract.PresentOptionalProperty}", problems)
    val community = Option.when(present.contains("communityId"))(f.str("communityId"))
    val bridge = Option.when(present.contains("bridgeScore"))(f.finiteDouble("bridgeScore"))
    val method = Option.when(present.contains("bridgeMethod"))(f.str("bridgeMethod"))
    val coreness = Option.when(present.contains("coreness"))(f.nonNegativeLong("coreness"))
    val componentSize = f.nonNegativeLong("componentSize")
    val inLargest = f.bool("inLargestComponent")
    val communitySize =
      Option.when(present.contains("communitySize"))(f.nonNegativeLong("communitySize"))
    val crossDegree = f.nonNegativeLong("crossCommunityDegree")
    val crossWeight = f.nonNegativeLong("crossCommunityWeight")
    val others = f.nonNegativeLong("otherCommunitiesConnected")
    val maxCount = f.nonNegativeLong("maximumTeamWorkCount")
    val oversize = f.nonNegativeLong("oversizeWorkCount")
    val workIdsText = f.str("maximumTeamWorkIdsJson")
    val clean = f.problems.isEmpty
    problems ++= f.problems
    val workIds = parseWorkIds(workIdsText, s"$here.maximumTeamWorkIdsJson", problems)
    if clean then
      if componentSize < 1 then problems += s"$here.componentSize: must be at least 1"
      if community.isDefined != communitySize.isDefined then
        problems += s"$here.communitySize: must be present exactly when communityId is present"
      communitySize.filter(_ < 1).foreach(_ =>
        problems += s"$here.communitySize: must be at least 1"
      )
      if crossDegree > distinct then
        problems += s"$here.crossCommunityDegree: $crossDegree is over distinctCoauthorCount $distinct"
      if crossWeight.toDouble > degree then
        problems += s"$here.crossCommunityWeight: $crossWeight is over weightedDegree $degree"
      if others > crossDegree then
        problems += s"$here.otherCommunitiesConnected: $others is over crossCommunityDegree $crossDegree"
      if maxCount < 1 then problems += s"$here.maximumTeamWorkCount: must be at least 1"
      if oversize > pub then
        problems += s"$here.oversizeWorkCount: $oversize is over publicationCount $pub"
    if component.nonEmpty && !ComponentId.isValid(component) then
      problems += s"$here.componentId: malformed component ID ${ObjectStoreRules.show(component)}"
    community.filter(c => c.nonEmpty && !CommunityId.isValid(c)).foreach(c =>
      problems += s"$here.communityId: malformed community ID ${ObjectStoreRules.show(c)}"
    )
    if f.problems.isEmpty && windowErrs.isEmpty && unknown.isEmpty && workIds.nonEmpty &&
      problems.size == before
    then
      Some(
        WindowMetricsView(
          window,
          pub,
          distinct,
          total,
          avg,
          max,
          degree,
          component,
          version,
          community,
          bridge,
          method,
          coreness,
          componentSize,
          inLargest,
          communitySize,
          crossDegree,
          crossWeight,
          others,
          maxCount,
          oversize,
          workIds
        )
      )
    else None

  // ---- coauthor edges

  private val LinkKeys = Set(
    "edgeId",
    "window",
    "jointPublicationCount",
    "firstCollaborationYear",
    "lastCollaborationYear",
    "policyVersion",
    "representativeWorkIdsJson",
    "evidenceTable",
    "evidenceKey"
  )

  /** Reads the edge columns shared by the coauthor templates. Problems go to `f.problems`. */
  private def link(f: JsonFields, expected: YearWindow): Option[CoauthorLink] =
    val edgeId = f.str("edgeId")
    val windowKey = f.str("window")
    val count = f.nonNegativeLong("jointPublicationCount")
    val first = f.wholeInt("firstCollaborationYear")
    val last = f.wholeInt("lastCollaborationYear")
    val policy = f.str("policyVersion")
    val worksJson = f.str("representativeWorkIdsJson")
    val table = f.str("evidenceTable")
    val key = f.str("evidenceKey")
    val before = f.problems.size
    if edgeId.nonEmpty && !CoauthorEdgeId.isValid(edgeId) then
      f.problems += s"${f.pathOf("edgeId")}: malformed coauthor edge ID ${ObjectStoreRules.show(edgeId)}"
    val window = windowKey match
      case WindowKey(s, e) => Some(YearWindow(s.toInt, e.toInt))
      case "" => None
      case other =>
        f.problems += s"${f.pathOf("window")}: ${ObjectStoreRules.show(other)} is not a window key"
        None
    window.foreach { w =>
      Checks.window(f.pathOf("window"), w).foreach(e => f.problems += e.toString)
      if w != expected then
        f.problems += s"${f.pathOf("window")}: ${w.key} is not the requested window ${expected.key}"
      if f.problems.size == before && (first > last || !w.contains(first) || !w.contains(last))
      then f.problems += s"${f.pathOf("firstCollaborationYear")}: years do not fit the window"
    }
    if f.problems.size == before && count < 1 then
      f.problems += s"${f.pathOf("jointPublicationCount")}: must be at least 1"
    val works = scala.util.Try(ujson.read(worksJson).arr.map(_.str).toVector).toOption
    works match
      case Some(ws) if ws.nonEmpty && ws.forall(WorkId.isValid) => ()
      case _ =>
        if worksJson.nonEmpty then
          f.problems +=
            s"${f.pathOf("representativeWorkIdsJson")}: must be a non-empty JSON array of work IDs"
    if key.nonEmpty && key != edgeId then
      f.problems += s"${f.pathOf("evidenceKey")}: must equal the edge ID"
    if f.problems.size == before && f.problems.isEmpty then
      Some(
        CoauthorLink(
          edgeId,
          window.get,
          count,
          first,
          last,
          policy,
          works.getOrElse(Vector.empty),
          EvidencePointer(table, key)
        )
      )
    else None

  /** The coauthor rows shared by `coauthors-in-window` and `coauthors-page`: strict columns, no row
    * for another researcher or window, no coauthor twice.
    */
  private def coauthorViews(
      template: GraphTemplate,
      researcherId: String,
      window: YearWindow,
      rows: Vector[ujson.Value],
      problems: ArrayBuffer[String]
  ): Vector[CoauthorView] =
    val views = objects(rows, template.id, problems).flatMap { (row, path) =>
      val f = new JsonFields(row, path)
      val id = f.str("coauthorId")
      val name = f.str("coauthorName")
      val l = link(f, window)
      f.noOtherKeys(LinkKeys ++ Set("coauthorId", "coauthorName"))
      if id.nonEmpty && !ResearcherId.isAnchored(id) then
        f.problems += s"$path.coauthorId: ${ObjectStoreRules.show(id)} is not a scr:v2 researcher ID"
      if id == researcherId then f.problems += s"$path.coauthorId: is the requested researcher"
      problems ++= f.problems
      if f.problems.isEmpty then l.map(CoauthorView(id, name, _)) else None
    }
    duplicates(views.map(_.coauthorId)).foreach(d =>
      problems += s"coauthor ${ObjectStoreRules.show(d)} appears more than once"
    )
    views

  def coauthors(
      q: CoauthorsQuery,
      rows: Vector[ujson.Value]
  ): Either[StorageError, Vector[CoauthorView]] =
    val template = GraphTemplate.CoauthorsInWindow
    val problems = ArrayBuffer.empty[String]
    val views = coauthorViews(template, q.researcherId, q.window, rows, problems)
    if problems.nonEmpty then fail(template, problems) else Right(views)

  /** A page of `coauthors-page-v1`. The rows must already be in the template's order (strictly
    * ascending coauthor ID) and strictly after the cursor's `after`; a store that returns them in
    * another order would make the page chain skip or repeat rows, so it is refused. At most
    * `limit + 1` rows were asked for: the extra row is not returned, it only yields `next`.
    */
  def coauthorsPage(
      q: CoauthorsPageQuery,
      run: RunPointer,
      rows: Vector[ujson.Value]
  ): Either[StorageError, CoauthorPage] =
    val template = GraphTemplate.CoauthorsPage
    val problems = ArrayBuffer.empty[String]
    val after = q.cursor.flatMap(c => CoauthorCursor.decode(c).toOption).map(_.after).getOrElse("")
    val views = coauthorViews(template, q.researcherId, q.window, rows, problems)
    val ids = views.map(_.coauthorId)
    if ids.exists(_ <= after) then problems += "coauthor IDs must sort after the cursor"
    if ids.zip(ids.drop(1)).exists((a, b) => a >= b) then
      problems += "coauthor IDs must be in strictly ascending order"
    if problems.nonEmpty then fail(template, problems)
    else
      val page = views.take(q.limit)
      val next = Option.when(views.size > q.limit)(
        CoauthorCursor.encode(
          CoauthorCursor.Fields(run.runId, q.window.key, q.researcherId, page.last.coauthorId)
        )
      )
      Right(CoauthorPage(page, next))

  def coauthorEdge(
      q: CoauthorEdgeQuery,
      rows: Vector[ujson.Value]
  ): Either[StorageError, Option[CoauthorEdgeView]] =
    val template = GraphTemplate.CoauthorEdgeBetween
    val problems = ArrayBuffer.empty[String]
    val expected = CanonicalOrder.pair(q.researcherA, q.researcherB).toOption
    val views = objects(rows, template.id, problems).flatMap { (row, path) =>
      val f = new JsonFields(row, path)
      val a = f.str("researcherA")
      val b = f.str("researcherB")
      val l = link(f, q.window)
      f.noOtherKeys(LinkKeys ++ Set("researcherA", "researcherB"))
      if f.problems.isEmpty && !expected.contains((a, b)) then
        f.problems += s"$path: endpoints are not the requested pair"
      problems ++= f.problems
      if f.problems.isEmpty then l.map(CoauthorEdgeView(a, b, _)) else None
    }
    if problems.nonEmpty then fail(template, problems) else Right(views.headOption)

  // ---- neighbourhood

  def neighbourhood(
      q: NeighbourhoodQuery,
      rows: Vector[ujson.Value]
  ): Either[StorageError, Vector[NeighbourView]] =
    val template = GraphTemplate.CoauthorNeighbourhood
    val problems = ArrayBuffer.empty[String]
    val views = objects(rows, template.id, problems).flatMap { (row, path) =>
      val f = new JsonFields(row, path)
      val id = f.str("neighbourId")
      val name = f.str("displayName")
      val hops = f.wholeInt("hops")
      f.noOtherKeys(Set("neighbourId", "displayName", "hops"))
      if id.nonEmpty && !ResearcherId.isAnchored(id) then
        f.problems += s"$path.neighbourId: ${ObjectStoreRules.show(id)} is not a scr:v2 researcher ID"
      if id == q.researcherId then f.problems += s"$path.neighbourId: is the requested researcher"
      if f.problems.isEmpty && (hops < 1 || hops > q.maxDepth) then
        f.problems += s"$path.hops: $hops is outside 1..${q.maxDepth}"
      problems ++= f.problems
      if f.problems.isEmpty then Some(NeighbourView(id, name, hops)) else None
    }
    duplicates(views.map(_.researcherId)).foreach(d =>
      problems += s"researcher ${ObjectStoreRules.show(d)} appears more than once"
    )
    if problems.nonEmpty then fail(template, problems) else Right(views)

  private def duplicates(xs: Vector[String]): Vector[String] =
    xs.groupBy(identity).collect { case (k, v) if v.size > 1 => k }.toVector.sorted
