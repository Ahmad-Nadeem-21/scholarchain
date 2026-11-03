package scholarchain.services.query

import java.util.concurrent.{
  ArrayBlockingQueue,
  Callable,
  ExecutionException,
  Future,
  RejectedExecutionException,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeUnit,
  TimeoutException
}
import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NonFatal

import scholarchain.core.json.WireCodec
import scholarchain.core.model.AnswerResponse
import scholarchain.core.validation.Validators.given
import scholarchain.rag.answer.Abstentions
import scholarchain.rag.pipeline.{PipelineResult, QueryPipeline, QueryRequest}
import scholarchain.services.{ServiceClock, ServiceLimits}
import scholarchain.services.auth.Principal
import scholarchain.services.http.{ApiError, ApiFailure, RequestContext}
import scholarchain.services.ops.ServiceLog
import scholarchain.services.resilience.ResilienceFaults
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  DynamoStore,
  JobPhase,
  LedgerLayout,
  QuerySessions,
  SessionLookup,
  SessionRecord,
  SessionStatus
}
import scholarchain.storage.s3.{ObjectRef, ObjectStore, S3Location}

/** Runs work off the request threads, under a bound. A full queue refuses the work instead of
  * growing: the caller turns the refusal into 503 `OVERLOADED`. Synchronous and asynchronous
  * queries run on the same runner.
  */
trait JobRunner:
  /** `Left` when every worker is busy and the queue is full; nothing was started then. */
  def submit[A](task: () => A): Either[JobRunner.Rejected.type, Future[A]]

object JobRunner:
  case object Rejected

/** `workers` threads and a queue of `queueCapacity` waiting tasks (`services.async_workers` and
  * `services.async_queue_capacity`). Threads are daemons so a stuck task never blocks shutdown.
  */
final class BoundedJobRunner(workers: Int, queueCapacity: Int) extends JobRunner with AutoCloseable:
  private val counter = new AtomicInteger(0)
  private val factory: ThreadFactory = r =>
    val t = new Thread(r, s"sc-job-${counter.incrementAndGet()}")
    t.setDaemon(true)
    t
  private val pool = new ThreadPoolExecutor(
    workers,
    workers,
    0L,
    TimeUnit.MILLISECONDS,
    new ArrayBlockingQueue[Runnable](queueCapacity),
    factory,
    new ThreadPoolExecutor.AbortPolicy()
  )

  def submit[A](task: () => A): Either[JobRunner.Rejected.type, Future[A]] =
    try Right(pool.submit(new Callable[A] { def call(): A = task() }))
    catch case _: RejectedExecutionException => Left(JobRunner.Rejected)

  def close(): Unit = pool.shutdownNow()

/** Reads a stored answer back through the object-store port. The bytes are checked against the hash
  * the session recorded, so a replay can only return the answer that was written.
  */
final class AnswerReader(objects: ObjectStore):
  def read(record: SessionRecord): Either[ApiFailure, AnswerResponse] =
    record.answer match
      case None => Left(ApiFailure.of(ApiError.Internal))
      case Some(ref) =>
        val loaded =
          for
            location <- S3Location.parse(ref.location)
            obj <- ObjectRef.of(location.bucket, location.prefix)
            stored <- objects.get(obj, objects.limits.maxObjectBytes)
            bytes <- stored.toRight(StorageError.NotFound(ref.location))
          yield bytes.text
        loaded.left.map(QueryErrors.fromRead(_)).flatMap { text =>
          WireCodec.decode[AnswerResponse](text) match
            case Right(a)
                if QuerySessions.answerHash(a) == ref.answerHash &&
                  a.queryId == record.queryId =>
              Right(a)
            case _ => Left(ApiFailure.of(ApiError.IntegrityFailure))
        }

/** The closed set of failure reasons the services themselves attach to a job. Each maps to 503
  * `DOWNSTREAM_UNAVAILABLE` with the fixed "use a new Idempotency-Key" text
  * ([[QueryErrors.abstentionFailure]]).
  */
object JobFailureCodes:
  /** A store call failed (the pipeline writes the same code on the session when it can). */
  val StoreUnavailable: String = QueryPipeline.StoreUnavailable

  /** The session has not changed for longer than the stale bound and no worker here holds it. */
  val StaleSession: String = "STALE_SESSION"

  /** The worker of this instance ended with an error that was not a typed result. */
  val WorkerFailed: String = "WORKER_FAILED"

  val All: Set[String] = Set(StoreUnavailable, StaleSession, WorkerFailed)

/** After how many seconds without a change a non-final session counts as dead.
  *
  * Formula, all from configuration (no constant of its own):
  * {{{
  * pipelineMs = |QueryPipeline.ReportedStages| * runtime.structured_output_max_attempts * runtime.stage_timeout_ms
  * staleAfter = min(services.session_retention_seconds, ceil(2 * (pipelineMs + services.request_timeout_ms) / 1000))
  * }}}
  * Why: a pipeline reports at most four stages; the work behind one stage is bounded by the stage
  * timeout, and a model stage may repeat its call up to the structured-output attempts, so
  * `pipelineMs` is the longest the stages can run without the session changing. The last downstream
  * call of a request is bounded by the request timeout, so it is added. The factor 2 is the margin
  * for clock skew between instances and for the second-resolution `updatedAt`. The result never
  * exceeds the retention, past which the session is gone anyway. With the reference configuration:
  * 4 * 3 * 30000 + 30000 = 390000 ms, times 2 = 780 s.
  */
final case class StaleBound(seconds: Long)

object StaleBound:
  def of(config: scholarchain.core.config.ServicesConfig): StaleBound =
    val stages = QueryPipeline.ReportedStages.size.toLong
    val pipelineMs =
      stages * config.runtime.structuredOutputMaxAttempts.toLong * config.runtime.stageTimeoutMs.toLong
    val totalMs = 2L * (pipelineMs + config.services.requestTimeoutMs.toLong)
    val seconds = (totalMs + 999L) / 1000L
    StaleBound(math.max(1L, math.min(config.services.sessionRetentionSeconds.toLong, seconds)))

/** The mapping of failures to the typed error model. One place, so the status-code table has one
  * source.
  */
object QueryErrors:
  /** The fixed text of every failure whose session is final or dead: the same key would only replay
    * it, so the client must send a new one. No request or downstream text is ever added.
    */
  val NewKeyDetail: String = "The query failed; use a new Idempotency-Key to try again."

  /** Pipeline abstention codes that are errors rather than answers. The codes the services attach
    * themselves ([[JobFailureCodes]]) and the pipeline's `STORE_UNAVAILABLE` are 503 with the "use
    * a new key" text.
    */
  def abstentionFailure(code: String, queryId: Option[String]): Option[ApiFailure] =
    code match
      case Abstentions.NotSupported =>
        Some(ApiFailure(ApiError.UnsupportedConstraint, queryId = queryId))
      case QueryPipeline.GraphUnavailable | "PLANNER_MODEL_FAILED" | "SYNTHESIS_MODEL_FAILED" |
          JobFailureCodes.StoreUnavailable | JobFailureCodes.StaleSession |
          JobFailureCodes.WorkerFailed =>
        Some(newKey(queryId))
      case _ => None

  /** 503 `DOWNSTREAM_UNAVAILABLE` with [[NewKeyDetail]]. */
  def newKey(queryId: Option[String], retryAfterSeconds: Option[Int] = None): ApiFailure =
    ApiFailure(
      ApiError.DownstreamUnavailable,
      Some(NewKeyDetail),
      queryId,
      retryAfterSeconds = retryAfterSeconds
    )

  /** A storage failure of a query run (any stage, sync or async). A 503 from it always carries the
    * "use a new key" text, because the session may be stuck, and the same key would replay it.
    */
  def fromRun(e: StorageError, queryId: Option[String]): ApiFailure =
    val f = fromStorage(e, queryId)
    if f.error == ApiError.DownstreamUnavailable then f.copy(detail = Some(NewKeyDetail))
    else f

  /** A storage failure at some stage. Idempotency conflict is the one client error; a transient or
    * "cannot serve now" store state is 503 (an open breaker adds its `Retry-After`); an integrity
    * failure is 500 `INTEGRITY_FAILURE`; anything else is a fault of ours (500). The error text of
    * storage is never copied into the response.
    */
  def fromStorage(e: StorageError, queryId: Option[String]): ApiFailure = e match
    case _: StorageError.ConflictingContent =>
      ApiFailure(ApiError.IdempotencyConflict, queryId = queryId)
    case _: StorageError.IntegrityFailure =>
      ApiFailure(ApiError.IntegrityFailure, queryId = queryId)
    case StorageError.Transient(text) =>
      ApiFailure(
        ApiError.DownstreamUnavailable,
        queryId = queryId,
        retryAfterSeconds = ResilienceFaults.retryAfter(text)
      )
    case _: StorageError.NoCurrentRun | _: StorageError.IndexMissing |
        _: StorageError.WindowNotServed | _: StorageError.EmbeddingModelMismatch |
        _: StorageError.NotLoadable | _: StorageError.NotFound =>
      ApiFailure(ApiError.DownstreamUnavailable, queryId = queryId)
    case _ => ApiFailure(ApiError.Internal, queryId = queryId)

  /** As [[fromStorage]] for a read of something that must exist (an object a record points at): a
    * missing object is a broken record, not a dependency that is down.
    */
  def fromRead(e: StorageError): ApiFailure = e match
    case _: StorageError.NotFound => ApiFailure.of(ApiError.IntegrityFailure)
    case other => fromStorage(other, None)

/** The application service of `POST /v1/query`: it turns a validated request into one pipeline run
  * and the pipeline's result into a reply or a typed failure. It holds no retrieval, ranking or
  * verification logic; all of that is `QueryPipeline`.
  *
  * Flow. The job ID is the session ID, derived from (principal, Idempotency-Key) by storage. The
  * query ID is a different value: the incarnation ID (`qi:`) of the session record, which exists
  * only once a worker has begun the session; a reply made before that carries no query ID (null).
  * The run goes on the bounded runner (a full queue is `OVERLOADED` and no session exists yet).
  *   - `mode: async`: the service looks the session up first. A live session of the same request is
  *     a replay and answers with its job reference at once; one with another request body is
  *     `IDEMPOTENCY_CONFLICT`. Otherwise the run is queued and the reply is a 202 job reference.
  *   - `mode: sync` (the default): the caller waits at most `services.sync_wait_ms` and the
  *     request's remaining time. When the run ends first the reply is the answer (200). When the
  *     wait ends first the run goes on and the reply is the same 202 job reference.
  *   - `TIMEOUT` (504) is only for a request whose own deadline (`services.request_timeout_ms`) is
  *     already used up before the run was accepted: nothing was started, so nothing is owed.
  *
  * Because the job exists only once the worker has begun the session, the service remembers the
  * accepted job in [[JobBoard]] (bounded by workers plus queue capacity) so a poll that arrives
  * first still finds it.
  */
final class QueryService(
    pipeline: QueryPipeline,
    runner: JobRunner,
    answers: AnswerReader,
    limits: ServiceLimits,
    syncWaitMs: Long,
    log: ServiceLog,
    board: JobBoard,
    judge: JobJudge,
    dynamo: DynamoStore,
    ledger: LedgerLayout,
    clock: ServiceClock
):
  def submit(
      principal: Principal,
      idempotencyKey: String,
      input: QueryInput,
      ctx: RequestContext
  ): Either[ApiFailure, QueryReply] =
    for
      request <- QueryRequest
        .forSession(
          input.question,
          principal.keyId,
          idempotencyKey,
          ctx.attemptId,
          input.digest,
          limits.sessionTtlSeconds
        )
        .left
        .map(_ => ApiFailure.invalid("Idempotency-Key is not acceptable."))
      _ <-
        if ctx.remainingMs == 0L then
          Left(ApiFailure(ApiError.Timeout))
        else Right(())
      reply <- input.mode match
        case QueryMode.Async => accept(principal, request, input, ctx)
        case QueryMode.Sync => runAndWait(principal, request, ctx)
    yield reply

  // ---------------------------------------------------------------- async

  private def accept(
      principal: Principal,
      request: QueryRequest,
      input: QueryInput,
      ctx: RequestContext
  ): Either[ApiFailure, QueryReply] =
    QuerySessions
      .get(dynamo, ledger, request.sessionId, clock.epochSeconds())
      .left
      .map(QueryErrors.fromStorage(_, None))
      .flatMap {
        case SessionLookup.Live(r) if r.principal == principal.keyId =>
          if r.requestDigest == input.digest then
            judge.staleReason(r) match
              case Some(reason) =>
                Left(QueryErrors.abstentionFailure(reason, Some(r.queryId)).get)
              case None =>
                Right(QueryReply.Accepted(r.sessionId, Some(r.queryId), phaseOf(r), replay = true))
          else Left(ApiFailure(ApiError.IdempotencyConflict, queryId = Some(r.queryId)))
        case _ =>
          enqueue(principal, request, ctx).map(_ =>
            QueryReply.Accepted(request.sessionId, None, JobPhase.Queued, replay = false)
          )
      }

  /** The phase of a stored session, with this instance's knowledge that a worker has picked it up
    * (the pipeline reports no stage, so a running session otherwise reads as queued).
    */
  private def phaseOf(r: SessionRecord): JobPhase =
    judge.phase(r)

  /** The 202 for a run that is still going: no session record is in hand, so no query ID. */
  private def accepted(sessionId: String): QueryReply =
    val phase = if board.started(sessionId) then JobPhase.Running else JobPhase.Queued
    QueryReply.Accepted(sessionId, None, phase, replay = false)

  /** Queues the run. The board entry is made before the submit and removed when the run ends (or
    * the submit is refused), so it never holds more than workers plus queue capacity entries.
    */
  private def enqueue(
      principal: Principal,
      request: QueryRequest,
      ctx: RequestContext
  ): Either[ApiFailure, Future[PipelineResult]] =
    board.accept(request.sessionId, principal.keyId, clock.epochSeconds())
    val submitted = runner.submit { () =>
      board.markStarted(request.sessionId)
      try
        val result = pipeline.run(request)
        noteOutcome(request, principal, result)
        result
      catch
        case NonFatal(e) =>
          log.fault(ctx.requestId, ctx.traceId, "query-pipeline", e)
          board.fail(
            request.sessionId,
            principal.keyId,
            JobFailureCodes.WorkerFailed,
            clock.epochSeconds()
          )
          throw e
      finally board.finish(request.sessionId)
    }
    submitted.left.map { _ =>
      board.finish(request.sessionId)
      ApiFailure.of(ApiError.Overloaded)
    }

  /** A run that ended in `StoreFailed` is remembered on the board, so the job shows FAILED here
    * even when the pipeline could not write the failure on the session. A conflicting-content
    * result is the other side of an idempotency race, not a failure of the job, so it is not
    * recorded.
    */
  private def noteOutcome(
      request: QueryRequest,
      principal: Principal,
      result: PipelineResult
  ): Unit =
    result match
      case PipelineResult.StoreFailed(_, _, _, _: StorageError.ConflictingContent) => ()
      case PipelineResult.StoreFailed(_, _, _, _) =>
        board.fail(
          request.sessionId,
          principal.keyId,
          JobFailureCodes.StoreUnavailable,
          clock.epochSeconds()
        )
      case _ => ()

  // ---------------------------------------------------------------- sync

  private def runAndWait(
      principal: Principal,
      request: QueryRequest,
      ctx: RequestContext
  ): Either[ApiFailure, QueryReply] =
    for
      future <- enqueue(principal, request, ctx)
      result <- await(future, ctx)
      reply <- result.fold(Right(accepted(request.sessionId)))(reply)
    yield reply

  /** `Right(None)` when the wait ended before the run did. A failure here has no session record in
    * hand, so it carries no query ID.
    */
  private def await(
      future: Future[PipelineResult],
      ctx: RequestContext
  ): Either[ApiFailure, Option[PipelineResult]] =
    val waitMs = math.min(syncWaitMs, ctx.remainingMs)
    try Right(Some(future.get(waitMs, TimeUnit.MILLISECONDS)))
    catch
      case _: TimeoutException => Right(None)
      case _: InterruptedException =>
        Thread.currentThread().interrupt()
        Left(ApiFailure(ApiError.Internal))
      case _: ExecutionException =>
        Left(ApiFailure(ApiError.Internal, Some(QueryErrors.NewKeyDetail)))
      case NonFatal(e) =>
        log.fault(ctx.requestId, ctx.traceId, "query-await", e)
        Left(ApiFailure(ApiError.Internal, Some(QueryErrors.NewKeyDetail)))

  private def reply(result: PipelineResult): Either[ApiFailure, QueryReply] = result match
    case a: PipelineResult.Answered => Right(QueryReply.Answered(a.answer, replay = false))
    case ab: PipelineResult.Abstained =>
      QueryErrors.abstentionFailure(ab.abstention.reasonCode, Some(ab.queryId)).toLeft(
        QueryReply.Abstained(
          ab.queryId,
          ab.abstention.reasonCode,
          Some(ab.abstention.summary),
          ab.abstention.evidenceBundleId,
          replay = false
        )
      )
    case PipelineResult.StoreFailed(_, queryId, _, error) =>
      Left(QueryErrors.fromRun(error, queryId))
    case PipelineResult.Replayed(record) => replayed(record)

  private def replayed(record: SessionRecord): Either[ApiFailure, QueryReply] =
    val queryId = record.queryId
    record.status match
      case SessionStatus.Answered =>
        answers.read(record).map(QueryReply.Answered(_, replay = true))
      case SessionStatus.Failed =>
        val code = record.failureCode.getOrElse("UNKNOWN")
        QueryErrors.abstentionFailure(code, Some(queryId)).toLeft(
          QueryReply.Abstained(queryId, code, None, None, replay = true)
        )
      case SessionStatus.Received | SessionStatus.Planned =>
        judge.staleReason(record) match
          case Some(reason) => Left(QueryErrors.abstentionFailure(reason, Some(queryId)).get)
          case None =>
            Right(
              QueryReply.Accepted(record.sessionId, Some(queryId), phaseOf(record), replay = true)
            )
