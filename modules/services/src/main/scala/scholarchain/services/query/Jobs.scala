package scholarchain.services.query

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

import scholarchain.core.model.AnswerResponse
import scholarchain.services.ServiceClock
import scholarchain.services.auth.{Permission, Principal}
import scholarchain.services.http.*
import scholarchain.services.read.StoreReads
import scholarchain.storage.dynamodb.{JobPhase, SessionRecord}

/** The jobs this instance has accepted and not finished. A job is a query session, and the session
  * exists only once a worker has begun it; between the 202 and that moment a poll would find
  * nothing. The board covers exactly that gap, so a client that polls at once gets `QUEUED` and not
  * a 404.
  *
  * Bounded by construction: an entry is made only for a run the bounded runner accepts and removed
  * when the run ends, so there are never more entries than workers plus queue capacity. The same
  * job ID can be accepted twice (a repeat of the key); the entry counts them. The board never
  * outlives a process, and it is not the source of truth: the session is.
  */
final class JobBoard(failureCapacity: Int):
  private final case class Entry(principal: String, acceptedAt: Long, runs: Int, started: Boolean)
  private final case class Failed(principal: String, reasonCode: String, at: Long)
  private val entries = new ConcurrentHashMap[String, Entry]()

  /** The runs of this instance that ended in a store failure or an error, newest last. It is
    * bounded by `failureCapacity` (the services pass workers plus queue capacity, the same bound as
    * the live entries): the oldest is dropped first. It is a memory for the case where the session
    * could not be written to say the same; once the session is final it is not consulted, and a
    * process restart or an eviction is covered by the stale-session rule ([[JobJudge]]).
    */
  private val failures = new java.util.LinkedHashMap[String, Failed]():
    override def removeEldestEntry(eldest: java.util.Map.Entry[String, Failed]): Boolean =
      this.size() > failureCapacity

  /** Remembers that the run of `jobId` ended without a final session. `reasonCode` is one of
    * [[JobFailureCodes]].
    */
  def fail(jobId: String, principal: String, reasonCode: String, now: Long): Unit =
    failures.synchronized {
      failures.remove(jobId)
      failures.put(jobId, Failed(principal, reasonCode, now))
      ()
    }

  /** The recorded failure code of a job of `principal`, if any. */
  def failure(jobId: String, principal: String): Option[String] =
    failures.synchronized(
      Option(failures.get(jobId))
    ).filter(_.principal == principal).map(_.reasonCode)

  /** The recorded failure of a job of `principal` that has no session: the code and its time. */
  def failureWithTime(jobId: String, principal: String): Option[(String, Long)] =
    failures.synchronized(Option(failures.get(jobId))).filter(_.principal == principal).map(f =>
      (f.reasonCode, f.at)
    )

  def failureCount: Int = failures.synchronized(failures.size())

  /** True while a run of this job is queued or running on this instance. */
  def live(jobId: String): Boolean = entries.containsKey(jobId)

  def accept(jobId: String, principal: String, now: Long): Unit =
    entries.compute(
      jobId,
      (_, old) =>
        if old == null then Entry(principal, now, 1, false)
        else old.copy(runs = old.runs + 1)
    )
    ()

  def markStarted(jobId: String): Unit =
    entries.computeIfPresent(jobId, (_, e) => e.copy(started = true))
    ()

  def finish(jobId: String): Unit =
    entries.computeIfPresent(
      jobId,
      (_, e) => if e.runs <= 1 then null else e.copy(runs = e.runs - 1)
    )
    ()

  def started(jobId: String): Boolean =
    Option(entries.get(jobId)).exists(_.started)

  /** The accepted time of a job of `principal` that has no session yet. */
  def pending(jobId: String, principal: String): Option[(Long, Boolean)] =
    Option(entries.get(jobId)).filter(_.principal == principal).map(e => (e.acceptedAt, e.started))

  def size: Int = entries.size()

/** Why a job ended without an answer: the typed API error it maps to (or `NO_ANSWER` for an
  * abstention, which is a result and not a fault) and the stored reason code.
  */
final case class JobFailure(code: String, reasonCode: String)

/** The state of one job, as the API shows it (P-2: the session IS the job).
  *
  * @param stage
  *   the last pipeline stage the session reports (core `QueryStage` wire name), if any
  * @param record
  *   the session; absent for a job that is accepted and not yet begun
  */
final case class JobView(
    jobId: String,
    queryId: Option[String],
    phase: JobPhase,
    stage: Option[String],
    createdAt: Long,
    updatedAt: Long,
    expiresAt: Option[Long],
    failure: Option[JobFailure],
    record: Option[SessionRecord]
)

object JobView:
  /** The view of a stored session. `override` is a failure reason the service knows and the session
    * does not say (see [[JobJudge]]): the job then shows FAILED with that reason.
    */
  def of(
      r: SessionRecord,
      startedByWorker: Boolean,
      overrideReason: Option[String] = None
  ): JobView =
    val phase = (r.phase, overrideReason) match
      case (_, Some(_)) => JobPhase.Failed
      case (JobPhase.Queued, _) if startedByWorker => JobPhase.Running
      case (other, _) => other
    val reasonOf: Option[String] =
      overrideReason.orElse(
        Option.when(r.phase == JobPhase.Failed)(r.failureCode.getOrElse("UNKNOWN"))
      )
    JobView(
      r.sessionId,
      Some(r.queryId),
      phase,
      r.stage.map(_.wire),
      r.createdAt,
      r.lastChange,
      Some(r.expiresAt),
      reasonOf.map(failureOf(Some(r.queryId), _)),
      Some(r)
    )

  def failureOf(queryId: Option[String], reason: String): JobFailure =
    JobFailure(
      QueryErrors.abstentionFailure(reason, queryId).fold("NO_ANSWER")(_.error.code),
      reason
    )

  /** A job accepted on this instance whose session has not begun: it has no query ID yet. */
  def pending(jobId: String, acceptedAt: Long, started: Boolean): JobView =
    JobView(
      jobId,
      None,
      if started then JobPhase.Running else JobPhase.Queued,
      None,
      acceptedAt,
      acceptedAt,
      None,
      None,
      None
    )

  /** A job whose run ended and left no session at all (the first write failed). */
  def failedWithoutSession(jobId: String, at: Long, reason: String): JobView =
    JobView(jobId, None, JobPhase.Failed, None, at, at, None, Some(failureOf(None, reason)), None)

/** Decides what a stored session really is. A session that is not final normally means a worker is
  * on it, but two cases leave it that way for good: the worker's store call failed and so did the
  * best-effort write that would have ended the session, and the process died. This view is read
  * side only; nothing here writes the session.
  *
  *   - final session: as stored;
  *   - not final, and a run of this job is live on this instance: as stored;
  *   - not final, and this instance saw the run end in a failure: FAILED with that reason;
  *   - not final, unchanged for longer than the [[StaleBound]]: FAILED `STALE_SESSION`;
  *   - otherwise as stored (RUNNING or QUEUED).
  */
final class JobJudge(board: JobBoard, bound: StaleBound, clock: ServiceClock):
  def view(r: SessionRecord): JobView =
    JobView.of(r, board.started(r.sessionId), staleReason(r))

  def phase(r: SessionRecord): JobPhase = view(r).phase

  /** The failure reason of a non-final session, if it must be shown as failed. */
  def staleReason(r: SessionRecord): Option[String] =
    if r.status.isTerminal || board.live(r.sessionId) then None
    else
      board.failure(r.sessionId, r.principal).orElse(
        Option.when(clock.epochSeconds() - r.lastChange > bound.seconds)(
          JobFailureCodes.StaleSession
        )
      )

object JobJson:
  def instant(epochSeconds: Long): String = Instant.ofEpochSecond(epochSeconds).toString

  def view(v: JobView): ujson.Value =
    val out = ujson.Obj(
      "jobId" -> v.jobId,
      "queryId" -> v.queryId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "status" -> v.phase.wire,
      "stage" -> v.stage.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "createdAt" -> instant(v.createdAt),
      "updatedAt" -> instant(v.updatedAt),
      "links" -> QueryJson.links(v.jobId)
    )
    v.expiresAt.foreach(e => out("expiresAt") = instant(e))
    v.failure.foreach(f =>
      out("error") = ujson.Obj("code" -> f.code, "reasonCode" -> f.reasonCode)
    )
    out

/** What `GET /v1/jobs/{jobId}/result` has. */
enum JobResult:
  case Answer(answer: AnswerResponse)
  case NoAnswer(queryId: Option[String], reasonCode: String)
  case Pending(view: JobView)

/** The application service of the Jobs API: reads sessions through [[StoreReads]] and shows them as
  * jobs. Every read is scoped to the caller: another principal's job is `NOT_FOUND`.
  */
final class JobsService(
    reads: StoreReads,
    board: JobBoard,
    judge: JobJudge,
    answers: AnswerReader
):
  def view(principal: Principal, jobId: String): Either[ApiFailure, JobView] =
    reads.ownSession(principal, jobId) match
      case Right(record) => Right(judge.view(record))
      case Left(f) if f.error == ApiError.NotFound =>
        board.pending(jobId, principal.keyId) match
          case Some((at, started)) => Right(JobView.pending(jobId, at, started))
          case None =>
            board.failureWithTime(jobId, principal.keyId) match
              case Some((reason, at)) => Right(JobView.failedWithoutSession(jobId, at, reason))
              case None => Left(f)
      case Left(f) => Left(f)

  def result(principal: Principal, jobId: String): Either[ApiFailure, JobResult] =
    view(principal, jobId).flatMap { v =>
      v.phase match
        case JobPhase.Queued | JobPhase.Running => Right(JobResult.Pending(v))
        case JobPhase.Completed =>
          v.record.toRight(ApiFailure.of(ApiError.Internal)).flatMap(answers.read).map(
            JobResult.Answer(_)
          )
        case JobPhase.Failed =>
          val reason = v.failure.map(_.reasonCode).getOrElse("UNKNOWN")
          QueryErrors.abstentionFailure(reason, v.queryId).toLeft(
            JobResult.NoAnswer(v.queryId, reason)
          )
    }

/** `GET /v1/jobs/{jobId}`.
  *
  * 200 with the job state; 400 for a malformed ID; 401/403; 404 for a job that does not exist or
  * belongs to another principal (the two are the same answer); 410 for the caller's own job past
  * its retention. The permission is `query` (the key that starts a query reads it).
  */
final class JobStatusRoute(service: JobsService) extends Route:
  val method = "GET"
  val pattern = "/v1/jobs/{jobId}"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Query)

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    for
      principal <- ctx.principal.toRight(ApiFailure.unauthorized)
      v <- service.view(principal, req.pathParams("jobId"))
    yield ApiResponse.json(200, JobJson.view(v))

/** `GET /v1/jobs/{jobId}/result`.
  *
  *   - COMPLETED: 200 with the answer, as `POST /v1/query` returns it (read back from the stored
  *     answer and checked against its recorded hash);
  *   - QUEUED or RUNNING: '''202''' with the job state and `Retry-After`. Reason for 202 and not
  *     409: nothing is wrong with the request or in conflict with the resource's state; the result
  *     is simply not there yet, and 202 is the status this API already uses for "accepted, not
  *     finished", so one client rule (retry on 202) covers `POST /v1/query` and this poll;
  *   - FAILED: the typed failure (422 `UNSUPPORTED_CONSTRAINT`, 503 `DOWNSTREAM_UNAVAILABLE`) when
  *     the stored reason is an error, or 200 `ABSTAINED` when the system could not answer from the
  *     evidence (a result about the data, as for a synchronous query);
  *   - the errors of [[JobStatusRoute]].
  */
final class JobResultRoute(service: JobsService) extends Route:
  val method = "GET"
  val pattern = "/v1/jobs/{jobId}/result"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Query)

  /** The wait a polling client is told to keep between polls. */
  val PollHintSeconds = 1

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    for
      principal <- ctx.principal.toRight(ApiFailure.unauthorized)
      r <- service.result(principal, req.pathParams("jobId"))
    yield r match
      case JobResult.Answer(a) => ApiResponse.json(200, QueryJson.answered(a))
      case JobResult.NoAnswer(id, code) =>
        ApiResponse.json(200, QueryJson.abstained(id, code, None, None))
      case JobResult.Pending(v) =>
        ApiResponse(
          202,
          ApiBody.Json(JobJson.view(v)),
          extraHeaders = Vector("Retry-After" -> PollHintSeconds.toString)
        )
