package scholarchain.storage.dynamodb

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.{DeploymentEnvironment, QueryBounds}
import scholarchain.core.ids.{
  BundleId,
  ContentHash,
  Digest,
  IdSyntax,
  QueryId,
  RunId,
  SnapshotLabel
}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  AnswerResponse,
  QueryOperation,
  QueryPlan,
  QueryStage,
  RunScope,
  VerificationStatus
}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{ObjectStoreRules, S3Location}

/** The life of one runtime query. A session only moves forward:
  * {{{
  *   RECEIVED -> PLANNED -> ANSWERED
  *        \         \
  *         +---------+--> FAILED
  * }}}
  * ANSWERED and FAILED are final. Each step is one version-match conditional update.
  */
enum SessionStatus(val wire: String):
  case Received extends SessionStatus("RECEIVED")
  case Planned extends SessionStatus("PLANNED")
  case Answered extends SessionStatus("ANSWERED")
  case Failed extends SessionStatus("FAILED")

  def isTerminal: Boolean = this == Answered || this == Failed

  def canGoTo(next: SessionStatus): Boolean = (this, next) match
    case (Received, Planned) | (Received, Failed) | (Planned, Answered) | (Planned, Failed) => true
    case _ => false

/** The job state the asynchronous API shows, derived from a session (P-2, Phase 10). A session IS
  * the job: job ID = session ID, and there is no second state record.
  *   - `Queued`: accepted (RECEIVED) and no stage reported yet;
  *   - `Running`: RECEIVED with a reported stage, or PLANNED; [[SessionRecord.stage]] says where;
  *   - `Completed`: ANSWERED, [[SessionRecord.answer]] names the answer location;
  *   - `Failed`: FAILED, [[SessionRecord.failureCode]] is the typed error code.
  */
enum JobPhase(val wire: String):
  case Queued extends JobPhase("QUEUED")
  case Running extends JobPhase("RUNNING")
  case Completed extends JobPhase("COMPLETED")
  case Failed extends JobPhase("FAILED")

  def isFinal: Boolean = this == Completed || this == Failed

/** What the runtime service knows when a request arrives. Nothing here is the question text: the
  * question is user data and may be long, so the session holds only `requestDigest`, the `sha256:`
  * content hash of the canonical request that the service computes.
  *
  * @param principal
  *   the authenticated caller; part of the session identity, so two callers that pick the same
  *   Idempotency-Key never share a session
  * @param idempotencyKey
  *   the client's Idempotency-Key header value
  * @param requestId
  *   an ID that is unique for every received HTTP request (not for every key). A retry of the same
  *   key arrives with a new request ID. It lets a worker recognise its own earlier write when an
  *   acknowledgement was lost; two requests must never share one
  * @param requestDigest
  *   `sha256:<hex>` of the canonical request body and parameters
  * @param bounds
  *   the configured runtime query bounds in force (core `QueryBounds`); recorded, not enforced here
  * @param budgets
  *   further named budgets in force, for example a token budget or a concurrency limit; recorded
  *   only. Names are lower-case tokens, values are non-negative whole numbers
  * @param ttlSeconds
  *   how long the session is kept (from the configured session retention); see [[QuerySessions]]
  */
final case class SessionRequest(
    principal: String,
    idempotencyKey: String,
    requestId: String,
    requestDigest: String,
    bounds: QueryBounds,
    budgets: Map[String, Long],
    ttlSeconds: Long
)

/** What [[QuerySessions.begin]] decided. The caller executes the query ONLY for `Started`.
  *   - `Started`: this call created the session, or recognised its own earlier write after a lost
  *     acknowledgement, or took over a key whose earlier session had passed its retention (the key
  *     is free after retention; the outcome is the same whether or not DynamoDB has deleted the
  *     expired item yet). Run the query.
  *   - `Replay`: the key was seen before, within its retention, with the same request. Do not
  *     execute again. ANSWERED: return the stored answer; FAILED: return the stored failure;
  *     RECEIVED or PLANNED: the first request is still in flight, answer "in progress".
  *
  * The idempotency window is the retention (`ttlSeconds`). Within it a key is never executed twice.
  * After it the key is free and a new request with that key starts a new session.
  */
enum Begun:
  case Started(record: SessionRecord)(val queryRef: QueryRefStatus = QueryRefStatus.NotChecked)
  case Replay(record: SessionRecord)(val queryRef: QueryRefStatus = QueryRefStatus.NotChecked)

  def sessionRecord: SessionRecord = this match
    case Started(r) => r
    case Replay(r) => r

  /** Whether the query-ID lookup item was in place when this call returned ([[QueryRefStatus]]).
    * Not part of equality or pattern matching: `case Started(r)` is unchanged. Count
    * `queryRef.warning` to see queries whose `GET /v1/explain/{queryId}` may be 404 for now.
    */
  def queryRef: QueryRefStatus

  def withQueryRef(s: QueryRefStatus): Begun = this match
    case Started(r) => Started(r)(s)
    case Replay(r) => Replay(r)(s)

  /** The incarnation query ID of the session this call started or replayed
    * ([[SessionRecord.queryId]]). `Replay` of the same incarnation returns the same ID; a `Started`
    * after retention returns a new one. Callers never derive it themselves.
    */
  def queryId: String = sessionRecord.queryId

/** What [[QuerySessions.get]] found, judged against the caller's clock. A service must treat
  * `Expired` and `NotFound` the same way: the session is gone as far as the caller is concerned
  * (DynamoDB deletes an expired item only some time after `expiresAt`, so the two outcomes depend
  * on when the deletion ran, never on anything the caller did). Only `Live` may be used.
  */
enum SessionLookup:
  case Live(record: SessionRecord)
  case Expired(record: SessionRecord)
  case NotFound

  /** The record when it is live, otherwise `None` (expired and absent are the same to a caller). */
  def liveRecord: Option[SessionRecord] = this match
    case Live(r) => Some(r)
    case _ => None

  /** The incarnation query ID of the stored session (live or expired), `None` when absent. */
  def queryId: Option[String] = this match
    case Live(r) => Some(r.queryId)
    case Expired(r) => Some(r.queryId)
    case NotFound => None

/** What a status change did. `AlreadyApplied` means the stored session already holds exactly the
  * change this call asked for (the same call ran before and its answer was lost); nothing was
  * written again.
  */
enum Transition:
  case Applied(record: SessionRecord)(val queryRef: QueryRefStatus = QueryRefStatus.NotChecked)
  case AlreadyApplied(record: SessionRecord)(
      val queryRef: QueryRefStatus = QueryRefStatus.NotChecked
  )

  def sessionRecord: SessionRecord = this match
    case Applied(r) => r
    case AlreadyApplied(r) => r

  /** Whether the query-ID lookup item was in place after `recordAnswer` and `recordFailure`
    * ([[QueryRefStatus]]; `NotChecked` for the other transitions). Not part of equality or pattern
    * matching. The transition itself succeeded whatever this says.
    */
  def queryRef: QueryRefStatus

  def withQueryRef(s: QueryRefStatus): Transition = this match
    case Applied(r) => Applied(r)(s)
    case AlreadyApplied(r) => AlreadyApplied(r)(s)

/** The plan a session ended up with: references and numbers only, never the question.
  *
  * @param planHash
  *   `sha256:<hex>` of the plan's JSON as core writes it ([[QuerySessions.planHash]])
  * @param runId
  *   the data run the plan was made against (the plan's provenance run ID)
  * @param snapshot
  *   the plan's snapshot label or label set (provenance, never a key)
  * @param operations
  *   the plan's operations as core wire names, in plan order (`/v1/explain` shows what was asked
  *   without the question text); empty for a session stored before this field existed
  * @param windows
  *   the plan's windows as `YYYY-YYYY` keys, in the order asked; empty when the plan has none
  */
final case class PlanRef(
    queryId: String,
    planVersion: String,
    planHash: String,
    graphLimit: Int,
    vectorLimit: Int,
    maxPathDepth: Int,
    runId: String,
    snapshot: String,
    promptVersion: Option[String],
    modelVersion: Option[String],
    operations: Vector[String] = Vector.empty,
    windows: Vector[String] = Vector.empty
)

/** The answer a session ended up with: a reference and a hash, never the text.
  *
  * @param bundleId
  *   the durable [[EvidenceBundles]] record the answer rests on
  * @param answerHash
  *   `sha256:<hex>` of the answer's JSON as core writes it ([[QuerySessions.answerHash]])
  * @param location
  *   `s3://bucket/key` where the service stored that JSON in ordinary S3
  */
final case class AnswerRef(
    bundleId: String,
    answerHash: String,
    location: String,
    verification: VerificationStatus,
    promptVersion: String,
    modelVersion: String
)

/** One QuerySession item as a typed value. `toItem` and `fromItem` are inverse; `fromItem` accepts
  * exactly the attributes `toItem` writes and refuses an item whose attribute groups do not fit its
  * status (for example an ANSWERED session without an answer reference).
  *
  * @param version
  *   1 when created, plus one for every status change; the value every update matches on
  * @param createdAt
  *   epoch seconds, supplied by the caller (this module reads no clock)
  * @param expiresAt
  *   epoch seconds: `createdAt + ttlSeconds`, the DynamoDB TTL attribute
  * @param stage
  *   the last pipeline stage reported by [[QuerySessions.recordStage]] (core `QueryStage`); only
  *   moves forward, and stays as the last stage reached once the session is final
  * @param updatedAt
  *   epoch seconds of the last change, supplied by the caller; `None` until the first change after
  *   creation (use [[lastChange]]). Never moves backwards. For a final session it is the time of
  *   completion or failure
  */
final case class SessionRecord(
    sessionId: String,
    runScope: RunScope,
    environment: DeploymentEnvironment,
    principal: String,
    startedBy: String,
    requestDigest: String,
    status: SessionStatus,
    version: Long,
    createdAt: Long,
    expiresAt: Long,
    bounds: QueryBounds,
    budgets: Map[String, Long],
    plan: Option[PlanRef],
    answer: Option[AnswerRef],
    failureCode: Option[String],
    stage: Option[QueryStage] = None,
    updatedAt: Option[Long] = None
):
  /** Epoch seconds of the last change (creation when nothing changed yet). */
  def lastChange: Long = updatedAt.getOrElse(createdAt)

  /** The incarnation query ID `qi:v1:...` (core `QueryId.forIncarnation(sessionId, createdAt)`,
    * D-05). It is derived from two fields the item already holds, so no attribute is added and the
    * item-name set and size are unchanged. One session ID can have several incarnations (the key is
    * free after retention and a new `begin` starts a new session with a later `createdAt`); each
    * has its own query ID. The job ID stays [[sessionId]]. A record built by `begin` or `fromItem`
    * always has a valid session ID and a non-negative `createdAt`; any other record is a
    * programming error and fails here, loudly.
    */
  def queryId: String =
    QueryId
      .forIncarnation(sessionId, createdAt)
      .fold(m => throw new IllegalStateException(s"session record has no query ID: $m"), identity)

  /** The job state of this session ([[JobPhase]]). */
  def phase: JobPhase = status match
    case SessionStatus.Received => if stage.isEmpty then JobPhase.Queued else JobPhase.Running
    case SessionStatus.Planned => JobPhase.Running
    case SessionStatus.Answered => JobPhase.Completed
    case SessionStatus.Failed => JobPhase.Failed

  def toItem: DynamoItem =
    import AttrValue.S
    val base: Map[String, AttrValue] = Map(
      QuerySessions.PartitionKey -> S(sessionId),
      QuerySessions.SortKey -> S(QuerySessions.SessionSort),
      "recordVersion" -> S(QuerySessions.Version),
      "runScope" -> S(runScope.wire),
      "environment" -> S(environment.wire),
      "principal" -> S(principal),
      "startedBy" -> S(startedBy),
      "requestDigest" -> S(requestDigest),
      "status" -> S(status.wire),
      "version" -> AttrValue.n(version),
      "createdAt" -> AttrValue.n(createdAt),
      QuerySessions.TtlAttribute -> AttrValue.n(expiresAt),
      "boundGraphLimit" -> AttrValue.n(bounds.maxGraphLimit),
      "boundVectorLimit" -> AttrValue.n(bounds.maxVectorLimit),
      "boundPathDepth" -> AttrValue.n(bounds.maxPathDepth),
      "budgets" -> AttrValue.M(budgets.map((k, v) => k -> AttrValue.n(v)))
    )
    val withPlan = plan.fold(base)(p => base ++ QuerySessions.planAttrs(p))
    val withAnswer = answer.fold(withPlan)(a => withPlan ++ QuerySessions.answerAttrs(a))
    DynamoItem(
      withAnswer ++ failureCode.map("failureCode" -> S(_)) ++
        stage.map(s => "stage" -> S(s.wire)) ++ updatedAt.map(u => "updatedAt" -> AttrValue.n(u))
    )

object SessionRecord:
  private val PlanNames = Vector(
    "queryId",
    "planVersion",
    "planHash",
    "planGraphLimit",
    "planVectorLimit",
    "planMaxPathDepth",
    "planRunId",
    "planSnapshot"
  )

  def fromItem(item: DynamoItem): Either[StorageError, SessionRecord] =
    val r = new ItemReader(item, QuerySessions.attributeNames)
    val sessionId = r.text(QuerySessions.PartitionKey)
    val sk = r.text(QuerySessions.SortKey)
    val recordVersion = r.text("recordVersion")
    val scopeText = r.text("runScope")
    val envText = r.text("environment")
    val principal = r.text("principal")
    val startedBy = r.text("startedBy")
    val digest = r.text("requestDigest")
    val statusText = r.text("status")
    val version = r.whole("version")
    val createdAt = r.whole("createdAt")
    val expiresAt = r.whole(QuerySessions.TtlAttribute)
    val graphBound = r.whole("boundGraphLimit")
    val vectorBound = r.whole("boundVectorLimit")
    val depthBound = r.whole("boundPathDepth")
    val budgets = r.wholeMap("budgets")

    val queryId = r.optText("queryId")
    val planVersion = r.optText("planVersion")
    val planHash = r.optText("planHash")
    val planGraph = r.optWhole("planGraphLimit")
    val planVector = r.optWhole("planVectorLimit")
    val planDepth = r.optWhole("planMaxPathDepth")
    val planRunId = r.optText("planRunId")
    val planSnapshot = r.optText("planSnapshot")
    val planPrompt = r.optText("planPromptVersion")
    val planModel = r.optText("planModelVersion")
    val planOperations = r.optTextList("planOperations")
    val planWindows = r.optTextList("planWindows")
    val stageText = r.optText("stage")
    val updatedAt = r.optWhole("updatedAt")

    val bundleId = r.optText("bundleId")
    val answerHash = r.optText("answerHash")
    val answerLocation = r.optText("answerLocation")
    val answerVerification = r.optText("answerVerification")
    val answerPrompt = r.optText("answerPromptVersion")
    val answerModel = r.optText("answerModelVersion")
    val failureCode = r.optText("failureCode")

    if sessionId.nonEmpty && !QuerySessions.isSessionId(sessionId) then
      r.problem(s"sessionId: ${r.show(sessionId)} is not a query session ID")
    if sk.nonEmpty && sk != QuerySessions.SessionSort then
      r.problem(s"sk: ${r.show(sk)} is not ${QuerySessions.SessionSort}")
    if recordVersion.nonEmpty && recordVersion != QuerySessions.Version then
      r.problem(s"recordVersion: ${r.show(recordVersion)} is not ${QuerySessions.Version}")
    val scope = RunScope.parse(scopeText).toOption
    if scopeText.nonEmpty && scope.isEmpty then
      r.problem(s"runScope: ${r.show(scopeText)} is not bounded or full")
    val env = DeploymentEnvironment.values.find(_.wire == envText)
    if envText.nonEmpty && env.isEmpty then
      r.problem(
        s"environment: ${r.show(envText)} is not " +
          DeploymentEnvironment.values.map(_.wire).mkString(" or ")
      )
    val status = SessionStatus.values.find(_.wire == statusText)
    if statusText.nonEmpty && status.isEmpty then
      r.problem(s"status: ${r.show(statusText)} is not a session status")
    if principal.nonEmpty && !QuerySessions.isToken(principal) then
      r.problem("principal: not a principal token")
    if startedBy.nonEmpty && !QuerySessions.isToken(startedBy) then
      r.problem("startedBy: not a request ID token")
    if digest.nonEmpty && !ContentHash.isValid(digest) then
      r.problem("requestDigest: not a sha256 content hash")
    if version < 1 then r.problem("version: must be at least 1")
    if expiresAt <= createdAt then r.problem("expiresAt: must be after createdAt")
    Vector(
      "boundGraphLimit" -> graphBound,
      "boundVectorLimit" -> vectorBound,
      "boundPathDepth" -> depthBound
    ).foreach { (n, v) =>
      if v < 1 || v > Int.MaxValue then r.problem(s"$n: must be a positive 32-bit number")
    }
    budgets.keys.toVector.sorted.foreach(k =>
      if !QuerySessions.BudgetName.matches(k) then r.problem(s"budgets.${r.show(k)}: bad name")
    )

    // attribute groups: all or none
    val planPresent = Vector(
      queryId.isDefined,
      planVersion.isDefined,
      planHash.isDefined,
      planGraph.isDefined,
      planVector.isDefined,
      planDepth.isDefined,
      planRunId.isDefined,
      planSnapshot.isDefined
    )
    val planAny = planPresent.exists(identity) || planPrompt.isDefined || planModel.isDefined ||
      planOperations.isDefined || planWindows.isDefined
    if planAny && !planPresent.forall(identity) then
      r.problem(s"plan attributes are incomplete (${PlanNames.mkString(", ")} go together)")
    val answerPresent = Vector(
      bundleId.isDefined,
      answerHash.isDefined,
      answerLocation.isDefined,
      answerVerification.isDefined,
      answerPrompt.isDefined,
      answerModel.isDefined
    )
    val answerAny = answerPresent.exists(identity)
    if answerAny && !answerPresent.forall(identity) then
      r.problem("answer attributes are incomplete (all six go together)")

    val plan =
      if planPresent.forall(identity) then
        val limits = Vector(planGraph.get, planVector.get, planDepth.get)
        if limits.exists(_ > Int.MaxValue) then r.problem("plan limits: must be 32-bit numbers")
        if !ContentHash.isValid(planHash.get) then r.problem("planHash: not a sha256 content hash")
        if !IdSyntax.isVersionToken(planVersion.get) then
          r.problem("planVersion: not a version token")
        if !RunId.isValid(planRunId.get) then r.problem("planRunId: not a core run ID")
        if !SnapshotLabel.isValidSet(planSnapshot.get) then
          r.problem("planSnapshot: not a snapshot label or label set")
        (planPrompt ++ planModel).foreach(v =>
          if !IdSyntax.isVersionToken(v) then r.problem("plan prompt or model: not a version token")
        )
        if !QueryId.isValid(queryId.get) then
          r.problem("queryId: not a core incarnation query ID (qi:v1:...)")
        else if sessionId.nonEmpty && QuerySessions.isSessionId(sessionId) && createdAt >= 0 &&
          !QueryId.forIncarnation(sessionId, createdAt).contains(queryId.get)
        then r.problem("queryId: is not this session's incarnation query ID")
        val ops = planOperations.getOrElse(Vector.empty)
        val wins = planWindows.getOrElse(Vector.empty)
        if ops.size > QuerySessions.Bounds.MaxPlanOperations then
          r.problem(s"planOperations: more than ${QuerySessions.Bounds.MaxPlanOperations}")
        if ops.exists(o => !QueryOperation.values.exists(_.wire == o)) then
          r.problem("planOperations: an entry is not a query operation")
        if wins.size > QuerySessions.Bounds.MaxPlanWindows then
          r.problem(s"planWindows: more than ${QuerySessions.Bounds.MaxPlanWindows}")
        if wins.exists(w => !QuerySessions.WindowKey.matches(w)) then
          r.problem("planWindows: an entry is not a YYYY-YYYY window key")
        Some(
          PlanRef(
            queryId.get,
            planVersion.get,
            planHash.get,
            math.min(limits(0), Int.MaxValue.toLong).toInt,
            math.min(limits(1), Int.MaxValue.toLong).toInt,
            math.min(limits(2), Int.MaxValue.toLong).toInt,
            planRunId.get,
            planSnapshot.get,
            planPrompt,
            planModel,
            ops,
            wins
          )
        )
      else None

    val answer =
      if answerPresent.forall(identity) then
        if !BundleId.isValid(bundleId.get) then
          r.problem("bundleId: not a core evidence bundle ID")
        if !ContentHash.isValid(answerHash.get) then
          r.problem("answerHash: not a sha256 content hash")
        S3Location.parse(answerLocation.get) match
          case Left(e) => r.problem(s"answerLocation: ${e.message}")
          case Right(l) =>
            if l.uri != answerLocation.get || l.prefix.isEmpty then
              r.problem("answerLocation: must be a full s3:// object location")
        val verification = VerificationStatus.values.find(_.wire == answerVerification.get)
        if verification.isEmpty then
          r.problem(s"answerVerification: ${r.show(answerVerification.get)} is unknown")
        Vector(answerPrompt.get, answerModel.get).foreach(v =>
          if !IdSyntax.isVersionToken(v) then
            r.problem("answer prompt or model: not a version token")
        )
        verification.map(v =>
          AnswerRef(
            bundleId.get,
            answerHash.get,
            answerLocation.get,
            v,
            answerPrompt.get,
            answerModel.get
          )
        )
      else None

    failureCode.foreach(c =>
      if !IdSyntax.isVersionToken(c) then r.problem("failureCode: not a code token")
    )
    val stage = stageText.flatMap(t => QueryStage.values.find(_.wire == t))
    if stageText.isDefined && stage.isEmpty then
      r.problem(s"stage: ${r.show(stageText.get)} is not a query stage")
    updatedAt.foreach { u =>
      if u < createdAt then r.problem("updatedAt: must not be before createdAt")
      if u > QuerySessions.Bounds.MaxEpochSeconds then r.problem("updatedAt: not epoch seconds")
    }
    status.foreach { s =>
      def need(ok: Boolean, text: String): Unit = if !ok then r.problem(s"${s.wire}: $text")
      s match
        case SessionStatus.Received =>
          need(!planAny && !answerAny && failureCode.isEmpty, "has plan, answer or failure data")
        case SessionStatus.Planned =>
          need(planPresent.forall(identity), "needs a plan reference")
          need(!answerAny && failureCode.isEmpty, "has answer or failure data")
        case SessionStatus.Answered =>
          need(planPresent.forall(identity), "needs a plan reference")
          need(answerPresent.forall(identity), "needs an answer reference")
          need(failureCode.isEmpty, "has failure data")
        case SessionStatus.Failed =>
          need(failureCode.isDefined, "needs a failure code")
          need(!answerAny, "has answer data")
    }

    val problems = r.problems
    if problems.nonEmpty then Left(StorageError.Invalid("query session item", problems))
    else
      Right(
        SessionRecord(
          sessionId,
          scope.get,
          env.get,
          principal,
          startedBy,
          digest,
          status.get,
          version,
          createdAt,
          expiresAt,
          QueryBounds(graphBound.toInt, vectorBound.toInt, depthBound.toInt),
          budgets,
          plan,
          answer,
          failureCode,
          stage,
          updatedAt
        )
      )

/** The QuerySession table: the working state of runtime queries, and the home of the idempotency
  * rule "a repeated request with the same Idempotency-Key returns the original result and is never
  * executed again".
  *
  * Access patterns, and the keys that serve them (no scan, no secondary index):
  *   1. start or replay a request by (principal, Idempotency-Key): `PutItem` with
  *      `attribute_not_exists(sessionId)` on the session ID that is derived from the pair
  *      ([[sessionIdFor]]: `qs:v1:` plus 128 bits of a domain-separated SHA-256);
  *   2. read one session by its ID (`GET /queries/{id}`): `GetItem(sessionId, sk = "session")`;
  *   3. move one session forward: `UpdateItem` on the same key with the condition
  *      `version = :seen AND status = :seen AND expiresAt = :seen`;
  *   4. read a session by its incarnation query ID (`GET /v1/explain/{queryId}`): `GetItem` of the
  *      write-once query reference item (partition = the `qi:` ID, sk = `query-ref#v1`,
  *      [[QueryRef]]), then `GetItem` of the session it points at ([[lookupByQueryId]]).
  *
  * Items in this table: the scope item, the session item (sk `session`), the audit item (sk
  * `audit#v1#<createdAt>`, [[QueryAudits]]) and the query reference item (sk `query-ref#v1`). Write
  * cost of one new incarnation: 2 conditional puts (session, query reference) instead of 1; a
  * Replay writes nothing.
  *
  * Because the session ID is a function of the pair, the idempotency claim and the session are one
  * item, written by one conditional put. There is no second "idempotency record" that a crash could
  * leave out of step with the session.
  *
  * Keys: partition `sessionId` (S), sort `sk` (S, always `session` today). The sort key is there so
  * that every ScholarChain table has the same explicit key shape and a scope item
  * ([[LedgerScope]]), and so that per-session child items (for example step records) can join the
  * partition later without a new table. No global or local secondary index: listing a caller's
  * sessions is not an access pattern of this phase. If it becomes one, it is added to the design
  * then.
  *
  * Status lifecycle ([[SessionStatus]]) with version-match updates. Every change names the version
  * and status the caller saw. A loser of a race gets `StaleState`; a repeat of a change that did
  * apply gets `Transition.AlreadyApplied`; a lost acknowledgement is recognised by
  * [[RetryingDynamoStore]] (S2a gap 4) because the change's values (status, version plus one, the
  * references) are all in `set`.
  *
  * Timestamps. The only clock values are `createdAt` and `expiresAt`, both supplied by the caller
  * as epoch seconds (this module reads no clock). They are needed for one reason: DynamoDB TTL
  * takes an absolute epoch-seconds Number. They are not part of the session's identity and a
  * transition stores no timestamp, so two transitions with the same inputs write the same values.
  *
  * TTL: YES, on the attribute `expiresAt`, on this table only. Reason: a session is working state
  * of one request and an idempotency window, and a session stuck in RECEIVED (a crashed worker)
  * must not block its key forever. Retention is `ttlSeconds` from the caller's configuration,
  * limited to [[Bounds.MinTtlSeconds]] to [[Bounds.MaxTtlSeconds]] here. What must NOT depend on
  * the TTL:
  *   - Audit and evidence. The evidence bundle ([[EvidenceBundles]]) is a separate table with no
  *     TTL, and its full JSON lives in ordinary S3. A session points at a bundle by ID. The bundle
  *     item carries only the session ID string as index-only provenance (`originSessionId`, not in
  *     the S3 object, no reference to the session item), so a deleted session loses no evidence.
  *   - The answer text. It lives in ordinary S3 at `answerLocation` (no expiry, owned by the
  *     service that wrote it); the session holds the location and the hash.
  *   - The scope item of the table. It has no `expiresAt`, so it can never be deleted by TTL.
  *   - Correctness. DynamoDB deletes an expired item "typically within a few days" and until then
  *     still returns it, so this module compares `expiresAt` with the caller's clock itself, with
  *     one definition everywhere: a session is expired when `expiresAt <= now`. An expired session
  *     accepts no status change, `get` reports it as `SessionLookup.Expired`, and `begin` treats
  *     its key as free.
  *
  * Contract after retention (D-21 M1): the key is free. `begin` on an existing item that is expired
  * replaces it with a conditional put and returns `Started`, exactly as it does when DynamoDB has
  * already deleted the item. The replace condition requires the stored `expiresAt` to be `<= now`
  * and the stored version, creation time, expiry and starting request to be the ones that were
  * read, so a live session is never replaced and a session that another caller replaced or
  * refreshed meanwhile is not overwritten. When two callers race to replace the same expired item,
  * exactly one gets `Started`; the other re-reads the new session and gets `Replay` (same request
  * digest) or `ConflictingContent` (different digest). Within the retention a key is never executed
  * twice. After it, a key can run again.
  *
  * Idempotency and conflicts. The same key, principal and `requestDigest` again within retention is
  * `Replay`, with no write. The same key with another digest (the client reused a key for a
  * different request) is `ConflictingContent` and the stored session is untouched.
  */
object QuerySessions:
  val LogicalName: String = "query-session"
  val PartitionKey: String = "sessionId"
  val SortKey: String = "sk"
  val SessionSort: String = "session"
  val TtlAttribute: String = "expiresAt"
  val Schema: KeySchema = KeySchema(PartitionKey, Some(SortKey))
  val Version: String = "dynamodb-query-session-v1"
  private val IdDomain = "scholarchain/query-session/v1"

  /** Format and sanity bounds. The values that matter operationally (the retention itself, the
    * query bounds, the budgets) come from the caller's configuration, not from here.
    */
  object Bounds:
    val MinTtlSeconds: Long = 60L
    val MaxTtlSeconds: Long = 30L * 24 * 60 * 60
    val MaxBudgets: Int = 16
    val MaxEpochSeconds: Long = 4102444800L // 2100-01-01T00:00:00Z
    val MaxTextBytes: Int = 256

    /** Most operations / windows a session records of its plan (core's own plan bound for windows).
      */
    val MaxPlanOperations: Int = 16
    val MaxPlanWindows: Int = 8

  private[dynamodb] val WindowKey = "^[0-9]{4}-[0-9]{4}$".r

  private val SessionIdPattern = IdSyntax.hashed("qs")
  private val TokenPattern = "^[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}$".r
  private val IdempotencyKeyPattern = "^[A-Za-z0-9][A-Za-z0-9._~:=+-]{0,254}$".r
  private[dynamodb] val BudgetName = "^[a-z][a-z0-9_]{0,63}$".r

  private val Names: Set[String] = Set(
    PartitionKey,
    SortKey,
    "recordVersion",
    "runScope",
    "environment",
    "principal",
    "startedBy",
    "requestDigest",
    "status",
    "version",
    "createdAt",
    TtlAttribute,
    "boundGraphLimit",
    "boundVectorLimit",
    "boundPathDepth",
    "budgets",
    "queryId",
    "planVersion",
    "planHash",
    "planGraphLimit",
    "planVectorLimit",
    "planMaxPathDepth",
    "planRunId",
    "planSnapshot",
    "planPromptVersion",
    "planModelVersion",
    "bundleId",
    "answerHash",
    "answerLocation",
    "answerVerification",
    "answerPromptVersion",
    "answerModelVersion",
    "failureCode",
    "planOperations",
    "planWindows",
    "stage",
    "updatedAt"
  )

  private[dynamodb] def attributeNames: Set[String] = Names

  def isSessionId(id: String): Boolean = id != null && SessionIdPattern.matches(id)

  private[dynamodb] def isToken(s: String): Boolean = s != null && TokenPattern.matches(s)

  /** Non-blank text without control characters, at most [[Bounds.MaxTextBytes]] bytes of UTF-8. */
  private[dynamodb] def isPlainText(s: String): Boolean =
    s != null && s.trim.nonEmpty && !s.exists(c => c < ' ' || c == 0x7f) &&
      s.getBytes(UTF_8).length <= Bounds.MaxTextBytes

  def key(sessionId: String): ItemKey = ItemKey(sessionId, Some(SessionSort))

  /** The session ID for a caller and an Idempotency-Key. The same pair always gives the same ID,
    * and neither value can be recovered from it.
    */
  def sessionIdFor(principal: String, idempotencyKey: String): Either[StorageError, String] =
    val problems = Vector(
      Option.unless(isToken(principal))("principal is not a valid principal token"),
      Option.unless(idempotencyKey != null && IdempotencyKeyPattern.matches(idempotencyKey))(
        "Idempotency-Key is empty, too long or has characters outside A-Z a-z 0-9 . _ ~ : = + -"
      )
    ).flatten
    if problems.nonEmpty then Left(StorageError.Invalid("session identity", problems))
    else Right("qs:v1:" + Digest.fields(IdDomain, Seq(principal, idempotencyKey)))

  /** The hash a session records for a plan, and the one a caller can recompute. */
  def planHash(plan: QueryPlan): String = ContentHash.of(WireCodec.encode(plan))

  /** The hash a session records for an answer. A service stores exactly
    * `WireCodec.encode(response)` at the answer location, so the hash can be checked later.
    */
  def answerHash(response: AnswerResponse): String = ContentHash.of(WireCodec.encode(response))

  private[dynamodb] def planAttrs(p: PlanRef): Map[String, AttrValue] =
    import AttrValue.S
    Map(
      "queryId" -> S(p.queryId),
      "planVersion" -> S(p.planVersion),
      "planHash" -> S(p.planHash),
      "planGraphLimit" -> AttrValue.n(p.graphLimit),
      "planVectorLimit" -> AttrValue.n(p.vectorLimit),
      "planMaxPathDepth" -> AttrValue.n(p.maxPathDepth),
      "planRunId" -> S(p.runId),
      "planSnapshot" -> S(p.snapshot),
      "planOperations" -> AttrValue.L(p.operations.map(S(_))),
      "planWindows" -> AttrValue.L(p.windows.map(S(_)))
    ) ++ p.promptVersion.map("planPromptVersion" -> S(_)) ++
      p.modelVersion.map("planModelVersion" -> S(_))

  private[dynamodb] def answerAttrs(a: AnswerRef): Map[String, AttrValue] =
    import AttrValue.S
    Map(
      "bundleId" -> S(a.bundleId),
      "answerHash" -> S(a.answerHash),
      "answerLocation" -> S(a.location),
      "answerVerification" -> S(a.verification.wire),
      "answerPromptVersion" -> S(a.promptVersion),
      "answerModelVersion" -> S(a.modelVersion)
    )

  private def where(table: TableDef, sessionId: String): String =
    s"dynamodb://${table.name}/$sessionId"

  private def checkNow(now: Long): Either[StorageError, Unit] =
    Either.cond(
      now >= 0 && now <= Bounds.MaxEpochSeconds,
      (),
      StorageError.InvalidArgument("now is not epoch seconds in a sane range")
    )

  private def checkRequest(q: SessionRequest, now: Long): Either[StorageError, Unit] =
    if q == null then Left(StorageError.InvalidArgument("session request is missing"))
    else
      val problems = Vector.newBuilder[String]
      if !isToken(q.principal) then problems += "principal: not a principal token"
      if q.idempotencyKey == null || !IdempotencyKeyPattern.matches(q.idempotencyKey) then
        problems += "idempotencyKey: empty, too long or has unsupported characters"
      if !isToken(q.requestId) then problems += "requestId: not a request ID token"
      if q.requestDigest == null || !ContentHash.isValid(q.requestDigest) then
        problems += "requestDigest: not a sha256 content hash"
      if q.bounds == null then problems += "bounds: missing"
      else
        Vector(
          "maxGraphLimit" -> q.bounds.maxGraphLimit,
          "maxVectorLimit" -> q.bounds.maxVectorLimit,
          "maxPathDepth" -> q.bounds.maxPathDepth
        ).foreach((n, v) => if v < 1 then problems += s"bounds.$n: must be at least 1")
      if q.budgets == null then problems += "budgets: missing"
      else
        if q.budgets.size > Bounds.MaxBudgets then
          problems += s"budgets: more than ${Bounds.MaxBudgets}"
        q.budgets.toVector.sortBy(_._1).foreach { (k, v) =>
          if k == null || !BudgetName.matches(k) then problems += "budgets: a name is malformed"
          if v < 0 then problems += "budgets: a value is negative"
        }
      if q.ttlSeconds < Bounds.MinTtlSeconds || q.ttlSeconds > Bounds.MaxTtlSeconds then
        problems +=
          s"ttlSeconds: outside [${Bounds.MinTtlSeconds}, ${Bounds.MaxTtlSeconds}]"
      checkNow(now).left.foreach(e => problems += e.message)
      val found = problems.result()
      if found.nonEmpty then Left(StorageError.Invalid("session request", found)) else Right(())

  private def decode(
      item: DynamoItem,
      layout: LedgerLayout,
      table: TableDef
  ): Either[StorageError, SessionRecord] =
    SessionRecord.fromItem(item).flatMap { r =>
      if r.environment != layout.environment then
        Left(
          StorageError.ScopeMismatch(
            s"dynamodb table ${table.name} (environment)",
            layout.environment.wire,
            r.environment.wire
          )
        )
      else if r.runScope != layout.runScope then
        Left(
          StorageError.ScopeMismatch(
            s"dynamodb table ${table.name} (runScope)",
            layout.runScope.wire,
            r.runScope.wire
          )
        )
      else Right(r)
    }

  /** Starts a request, or finds the earlier one with the same key. See [[Begun]] for what the
    * caller does with each answer. Nothing is written until the request is valid, the item fits the
    * port's limits, and the table's scope is verified or claimed.
    *
    * @param now
    *   the caller's clock, epoch seconds; used for `createdAt`, `expiresAt` and the expiry test
    */
  def begin(
      store: DynamoStore,
      layout: LedgerLayout,
      request: SessionRequest,
      now: Long
  ): Either[StorageError, Begun] =
    for
      _ <- checkRequest(request, now)
      id <- sessionIdFor(request.principal, request.idempotencyKey)
      table <- layout.querySessionTable
      fresh = SessionRecord(
        sessionId = id,
        runScope = layout.runScope,
        environment = layout.environment,
        principal = request.principal,
        startedBy = request.requestId,
        requestDigest = request.requestDigest,
        status = SessionStatus.Received,
        version = 1L,
        createdAt = now,
        expiresAt = now + request.ttlSeconds,
        bounds = request.bounds,
        budgets = request.budgets,
        plan = None,
        answer = None,
        failureCode = None
      )
      item = fresh.toItem
      _ <- DynamoRules.checkItem(table, item, store.limits)
      _ <- LedgerScope.verifyOrClaimIn(store, table, layout.environment, layout.runScope)
      out <- claim(Attempt(store, layout, table, fresh, item, request, now), MaxReplaces)
      // The query-ID lookup (QueryRefs). A Started whose put fails transiently is still Started
      // (flagged); a Replay of a live session re-ensures it (a client retry has a new request ID,
      // so this is the repair that production reaches); it never fails the Replay.
      withRef <- out match
        case Begun.Started(rec) =>
          QueryRefs.ensureForBegin(store, layout, rec).map(out.withQueryRef)
        case Begun.Replay(rec) =>
          Right(out.withQueryRef(QueryRefs.ensureStatus(store, layout, rec)))
    yield withRef

  /** The session (and audit) of an incarnation query ID, for `GET /v1/explain/{queryId}`. See
    * [[QueryRefs.lookup]]: malformed and legacy `qs:` IDs are `NotFound` with no store call; the
    * lookup item, the session and the derived ID are all verified.
    */
  def lookupByQueryId(
      store: DynamoStore,
      layout: LedgerLayout,
      queryId: String,
      now: Long
  ): Either[StorageError, QueryLookup] = QueryRefs.lookup(store, layout, queryId, now)

  /** A session is expired when `expiresAt <= now`. The one definition used by `begin`, `get` and
    * every status change.
    */
  private def isExpired(record: SessionRecord, now: Long): Boolean = now >= record.expiresAt

  /** At most this many replace attempts per `begin`: enough for a lost race plus a TTL deletion in
    * between, small enough that a changing item cannot make `begin` loop.
    */
  private val MaxReplaces = 3

  private final case class Attempt(
      store: DynamoStore,
      layout: LedgerLayout,
      table: TableDef,
      fresh: SessionRecord,
      item: DynamoItem,
      request: SessionRequest,
      now: Long
  )

  /** The write-once claim of the key. A free key (never used, or deleted by TTL) is `Started`. */
  private def claim(a: Attempt, replaces: Int): Either[StorageError, Begun] =
    a.store.putIfAbsent(a.table, a.item).flatMap {
      case WriteResult.Applied(_) => Right(Begun.Started(a.fresh)())
      case WriteResult.ConditionFailed(Some(existingItem)) => resolve(a, existingItem, replaces)
      case WriteResult.ConditionFailed(None) =>
        Left(
          StorageError.IntegrityFailure(
            s"${where(a.table, a.fresh.sessionId)}: a conditional put failed with no item"
          )
        )
    }

  /** The key holds `existingItem`. Expiry is judged first (D-21 M1, m1): an expired item makes the
    * key free, whatever its request or digest, so the outcome does not depend on whether DynamoDB
    * has deleted it yet. Only a live session is judged for conflict, own write, or replay.
    */
  private def resolve(
      a: Attempt,
      existingItem: DynamoItem,
      replaces: Int
  ): Either[StorageError, Begun] =
    decode(existingItem, a.layout, a.table).flatMap { existing =>
      if !isExpired(existing, a.now) then judge(a, existingItem, existing)
      else if replaces <= 0 then
        Left(
          StorageError.StaleState(
            where(a.table, existing.sessionId),
            "a session that is live or free",
            "an expired session that keeps changing"
          )
        )
      else
        a.store.put(a.table, a.item, replaceCondition(existing, a.now)).flatMap {
          case WriteResult.Applied(_) => Right(Begun.Started(a.fresh)())
          // Replaced or refreshed by someone else in the meantime: judge the item as it is now.
          case WriteResult.ConditionFailed(Some(current)) => resolve(a, current, replaces - 1)
          // DynamoDB deleted the expired item between our read and our put: the key is free.
          case WriteResult.ConditionFailed(None) => claim(a, replaces - 1)
        }
    }

  /** The condition of the replace: the stored `expiresAt` is `<= now` (expired), and the item is
    * still the one that was read (version, creation time, expiry and starting request). A live
    * session fails the first clause; a replaced or refreshed one fails the others.
    */
  private def replaceCondition(existing: SessionRecord, now: Long): Condition =
    Condition.And(
      Condition.And(
        Condition.AttributeAtMost(TtlAttribute, now),
        Condition.AttributeEquals(TtlAttribute, AttrValue.n(existing.expiresAt))
      ),
      Condition.And(
        Condition.And(
          Condition.AttributeEquals("version", AttrValue.n(existing.version)),
          Condition.AttributeEquals("createdAt", AttrValue.n(existing.createdAt))
        ),
        Condition.AttributeEquals("startedBy", AttrValue.S(existing.startedBy))
      )
    )

  /** Judges a live (unexpired) existing session. */
  private def judge(
      a: Attempt,
      existingItem: DynamoItem,
      existing: SessionRecord
  ): Either[StorageError, Begun] =
    if existing.principal != a.request.principal ||
      existing.requestDigest != a.request.requestDigest
    then
      Left(
        StorageError.ConflictingContent(
          where(a.table, existing.sessionId),
          existingItem.contentHash,
          a.item.contentHash
        )
      )
    else if existing.startedBy == a.request.requestId && existing.status == SessionStatus.Received &&
      existing.version == 1L
    then Right(Begun.Started(existing)()) // this request's own earlier write (lost acknowledgement)
    else Right(Begun.Replay(existing)())

  /** The session with this ID, judged against the caller's clock `now` (epoch seconds):
    * [[SessionLookup.Live]], [[SessionLookup.Expired]] (the item is still stored; `expiresAt <=
    * now`) or [[SessionLookup.NotFound]]. `NotFound` means "no such session now": it may never have
    * existed, or it expired and DynamoDB removed it; it does not say whether the key was used. A
    * service treats `Expired` and `NotFound` the same way, and uses only `Live`. A malformed stored
    * item is an error, never skipped.
    */
  def get(
      store: DynamoStore,
      layout: LedgerLayout,
      sessionId: String,
      now: Long
  ): Either[StorageError, SessionLookup] =
    for
      _ <- Either.cond(
        isSessionId(sessionId),
        (),
        StorageError.InvalidArgument(s"malformed session ID ${ObjectStoreRules.show(sessionId)}")
      )
      _ <- checkNow(now)
      table <- layout.querySessionTable
      found <- store.get(table, key(sessionId))
      lookup <- found match
        case None => Right(SessionLookup.NotFound)
        case Some(item) =>
          decode(item, layout, table).map(r =>
            if isExpired(r, now) then SessionLookup.Expired(r) else SessionLookup.Live(r)
          )
    yield lookup

  /** RECEIVED to PLANNED. The plan is checked with core's validator first. The session records the
    * plan's hash, version, limits, data run, snapshot and prompt and model versions, and never the
    * question.
    */
  def recordPlan(
      store: DynamoStore,
      layout: LedgerLayout,
      current: SessionRecord,
      plan: QueryPlan,
      now: Long
  ): Either[StorageError, Transition] =
    for
      _ <- Either.cond(current != null, (), StorageError.InvalidArgument("session is missing"))
      ref <- planRef(plan)
      _ <- Either.cond(
        ref.queryId == current.queryId,
        (),
        StorageError.Invalid(
          "query plan",
          Vector("queryId: is not the session's incarnation query ID (SessionRecord.queryId)")
        )
      )
      t <- transition(store, layout, current, SessionStatus.Planned, planAttrs(ref), now)
    yield t

  private def planRef(plan: QueryPlan): Either[StorageError, PlanRef] =
    if plan == null then Left(StorageError.InvalidArgument("query plan is missing"))
    else
      Validation.validate(plan) match
        case Left(es) => Left(StorageError.Invalid("query plan", es.map(_.toString)))
        case Right(p) =>
          val problems = Vector.newBuilder[String]
          if !QueryId.isValid(p.queryId) then
            problems += "queryId: not a core incarnation query ID (qi:v1:...)"
          if !SnapshotLabel.isValidSet(p.provenance.snapshot) then
            problems += "provenance.snapshot: not a snapshot label or label set"
          if p.operations.size > Bounds.MaxPlanOperations then
            problems += s"operations: more than ${Bounds.MaxPlanOperations}"
          if p.windows.size > Bounds.MaxPlanWindows then
            problems += s"windows: more than ${Bounds.MaxPlanWindows}"
          val found = problems.result()
          if found.nonEmpty then Left(StorageError.Invalid("query plan", found))
          else
            Right(
              PlanRef(
                p.queryId,
                p.planVersion,
                planHash(p),
                p.limits.graphLimit,
                p.limits.vectorLimit,
                p.limits.maxPathDepth,
                p.provenance.runId,
                p.provenance.snapshot,
                p.provenance.promptVersion,
                p.provenance.modelVersion,
                p.operations.map(_.wire),
                p.windows.map(_.key)
              )
            )

  /** PLANNED to ANSWERED. Before anything is written:
    *   - the response passes core's validator (claims cite evidence, prompt and model versions are
    *     present);
    *   - it answers the query the session planned;
    *   - the evidence bundle it names is recorded in this deployment's EvidenceBundle table, for
    *     the same query AND under this session ID (bound by (sessionId, queryId), D-21 Q1: the
    *     bundle item records the session ID that recorded it as index-only provenance,
    *     `originSessionId`, not in the S3 object; a bundle recorded under another session ID cannot
    *     back this answer). The query ID is the incarnation query ID ([[SessionRecord.queryId]],
    *     D-05), and the plan the session recorded carries exactly that ID, so the bundle is bound
    *     to one incarnation: a later incarnation of the same session ID has another query ID, hence
    *     another bundle ID and S3 key, and cannot be backed by the earlier incarnation's bundle;
    *   - every evidence ID a claim cites is in that bundle.
    * The session then records the bundle ID, the response hash and its S3 location, the
    * verification status and the prompt and model versions, never the answer text.
    */
  def recordAnswer(
      store: DynamoStore,
      layout: LedgerLayout,
      current: SessionRecord,
      response: AnswerResponse,
      answerLocation: String,
      now: Long
  ): Either[StorageError, Transition] =
    for
      plan <- current.plan.toRight(
        StorageError.InvalidArgument("the session has no plan, so it cannot be answered")
      )
      checked <- Validation
        .validate(response)
        .left
        .map(es => StorageError.Invalid("answer response", es.map(_.toString)))
      loc <- S3Location.parse(answerLocation)
      _ <- Either.cond(
        loc.uri == answerLocation && loc.prefix.nonEmpty,
        (),
        StorageError.InvalidArgument("the answer location must be a full s3:// object location")
      )
      _ <- Either.cond(
        checked.queryId == plan.queryId,
        (),
        StorageError.Invalid("answer response", Vector("queryId: differs from the session's plan"))
      )
      bundle <- EvidenceBundles.getRecord(store, layout, checked.evidenceBundleId)
      stored <- bundle.toRight(
        StorageError.NotFound(
          s"evidence bundle ${ObjectStoreRules.show(checked.evidenceBundleId)}"
        )
      )
      _ <- Either.cond(
        stored.queryId == checked.queryId,
        (),
        StorageError.Invalid(
          "answer response",
          Vector("evidenceBundleId: the bundle belongs to another query")
        )
      )
      _ <- Either.cond(
        stored.sessionId == current.sessionId,
        (),
        StorageError.Invalid(
          "answer response",
          Vector("evidenceBundleId: the bundle was recorded for another session")
        )
      )
      known = stored.evidenceIds.toSet
      unknown = checked.claims.flatMap(_.evidenceIds).distinct.filterNot(known.contains)
      _ <- Either.cond(
        unknown.isEmpty,
        (),
        StorageError.Invalid(
          "answer response",
          unknown.map(id =>
            s"a claim cites evidence ${ObjectStoreRules.show(id)} that is not in the bundle"
          )
        )
      )
      prompt <- checked.provenance.promptVersion.toRight(
        StorageError.Invalid("answer response", Vector("provenance.promptVersion: missing"))
      )
      model <- checked.provenance.modelVersion.toRight(
        StorageError.Invalid("answer response", Vector("provenance.modelVersion: missing"))
      )
      ref = AnswerRef(
        checked.evidenceBundleId,
        answerHash(checked),
        answerLocation,
        checked.verificationStatus,
        prompt,
        model
      )
      t <- transition(store, layout, current, SessionStatus.Answered, answerAttrs(ref), now)
    yield terminal(store, layout, t)

  /** After a terminal write: the session change is committed, so re-ensuring the query-ID lookup
    * never fails the call; its outcome is `Transition.queryRef`.
    */
  private def terminal(store: DynamoStore, layout: LedgerLayout, t: Transition): Transition =
    t.withQueryRef(QueryRefs.ensureStatus(store, layout, t.sessionRecord))

  /** RECEIVED or PLANNED to FAILED. `failureCode` is a short code token chosen by the service,
    * never free text and never model reasoning.
    */
  def recordFailure(
      store: DynamoStore,
      layout: LedgerLayout,
      current: SessionRecord,
      failureCode: String,
      now: Long
  ): Either[StorageError, Transition] =
    for
      _ <- Either.cond(
        IdSyntax.isVersionToken(failureCode),
        (),
        StorageError.InvalidArgument("failure code is not a code token (1 to 64 safe characters)")
      )
      t <- transition(
        store,
        layout,
        current,
        SessionStatus.Failed,
        Map("failureCode" -> AttrValue.S(failureCode)),
        now
      )
    yield terminal(store, layout, t)

  /** Reports the pipeline stage the job is in (P-2: "running, with the current stage"). Allowed on
    * a RECEIVED or PLANNED session only; the status does not change, the version moves by one and
    * `updatedAt` is set. Monotonic: a stage must come strictly after the recorded one in core's
    * `QueryStage` order (RESOLVE, PLAN, RETRIEVE, SYNTHESIZE, VERIFY); an earlier stage is refused,
    * and the stage the session already records is `AlreadyApplied` with no write. A final session
    * (ANSWERED or FAILED) refuses it. Like every transition it is one version-match conditional
    * update, so a stale writer gets `StaleState` and a lost acknowledgement is recognised.
    */
  def recordStage(
      store: DynamoStore,
      layout: LedgerLayout,
      current: SessionRecord,
      stage: QueryStage,
      now: Long
  ): Either[StorageError, Transition] =
    for
      _ <- Either.cond(current != null, (), StorageError.InvalidArgument("session is missing"))
      _ <- Either.cond(stage != null, (), StorageError.InvalidArgument("stage is missing"))
      _ <- Either.cond(
        !current.status.isTerminal,
        (),
        StorageError.InvalidArgument(
          s"a ${current.status.wire} session is final; its stage can no longer change"
        )
      )
      _ <- current.stage match
        case Some(s) if s.ordinal > stage.ordinal =>
          Left(
            StorageError.InvalidArgument(
              s"stage ${stage.wire} comes before the recorded stage ${s.wire}"
            )
          )
        case _ => Right(())
      t <-
        if current.stage.contains(stage) then Right(Transition.AlreadyApplied(current)())
        else
          advance(
            store,
            layout,
            current,
            current.status,
            Map("stage" -> AttrValue.S(stage.wire)),
            now
          )
    yield t

  /** One version-match conditional update to a new status. */
  private def transition(
      store: DynamoStore,
      layout: LedgerLayout,
      current: SessionRecord,
      to: SessionStatus,
      change: Map[String, AttrValue],
      now: Long
  ): Either[StorageError, Transition] =
    for
      _ <- Either.cond(current != null, (), StorageError.InvalidArgument("session is missing"))
      _ <- Either.cond(
        current.status.canGoTo(to),
        (),
        StorageError.InvalidArgument(
          s"a ${current.status.wire} session cannot become ${to.wire}"
        )
      )
      t <- advance(store, layout, current, to, change, now)
    yield t

  /** One version-match conditional update. The condition names the version and status the caller
    * holds; the change sets the status (the same one for a stage report), the next version, the
    * given references and `updatedAt`.
    *
    * `updatedAt` is `max(now, the recorded last change)`, so it never moves backwards. It is the
    * one value that can differ between a call and its retry after a lost acknowledgement (the retry
    * has a later clock), so the lost-acknowledgement check ignores it: the other values (status,
    * the next version, the references) must all be on the stored item, and they cannot already be
    * there unless this change was applied.
    */
  private def advance(
      store: DynamoStore,
      layout: LedgerLayout,
      current: SessionRecord,
      to: SessionStatus,
      change: Map[String, AttrValue],
      now: Long
  ): Either[StorageError, Transition] =
    for
      _ <- checkNow(now)
      table <- layout.querySessionTable
      _ <- Either.cond(
        current.environment == layout.environment && current.runScope == layout.runScope,
        (),
        StorageError.ScopeMismatch(
          s"dynamodb table ${table.name} (session)",
          s"${layout.environment.wire}/${layout.runScope.wire}",
          s"${current.environment.wire}/${current.runScope.wire}"
        )
      )
      _ <- Either.cond(
        !isExpired(current, now),
        (),
        StorageError.StaleState(where(table, current.sessionId), "an unexpired session", "expired")
      )
      identity = change ++ Map(
        "status" -> AttrValue.S(to.wire),
        "version" -> AttrValue.n(current.version + 1)
      )
      set = identity + ("updatedAt" -> AttrValue.n(math.max(now, current.lastChange)))
      condition = Condition.And(
        Condition.And(
          Condition.AttributeEquals("version", AttrValue.n(current.version)),
          Condition.AttributeEquals("status", AttrValue.S(current.status.wire))
        ),
        // The expiry check above used the caller's copy of `current`; this clause makes the
        // stored value the same one (D-21 n3).
        Condition.AttributeEquals(TtlAttribute, AttrValue.n(current.expiresAt))
      )
      out <- store.update(table, key(current.sessionId), set, condition).flatMap {
        case WriteResult.Applied(item) => decode(item, layout, table).map(Transition.Applied(_)())
        case WriteResult.ConditionFailed(None) =>
          Left(StorageError.NotFound(where(table, current.sessionId)))
        case WriteResult.ConditionFailed(Some(existing)) =>
          decode(existing, layout, table).flatMap { found =>
            if identity.forall((n, v) => existing.attributes.get(n).contains(v)) then
              Right(Transition.AlreadyApplied(found)())
            else
              Left(
                StorageError.StaleState(
                  where(table, current.sessionId),
                  s"${current.status.wire} version ${current.version}",
                  s"${found.status.wire} version ${found.version}"
                )
              )
          }
      }
    yield out
