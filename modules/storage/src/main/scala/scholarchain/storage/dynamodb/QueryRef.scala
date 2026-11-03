package scholarchain.storage.dynamodb

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.QueryId
import scholarchain.core.model.{QueryAudit, RunScope}
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** The write-once lookup item from an incarnation query ID to its session (Phase 11, D-05 option A,
  * S-6). The query ID `qi:v1:...` is a one-way hash of (session ID, `createdAt`), so
  * `GET /v1/explain/{queryId}` cannot find the session from the ID alone. This item is the way
  * back.
  *
  * Layout, in the query-session table, which has free string keys (partition attribute `sessionId`,
  * sort attribute `sk`; no key-schema change, no new table, index or IAM action):
  *
  * | Part                      | Value                                                                                                                                                       |
  * |:--------------------------|:------------------------------------------------------------------------------------------------------------------------------------------------------------|
  * | partition `sessionId`     | the query ID `qi:v1:<hex>` (the attribute is named for the session items; here it holds the query ID, which can never equal a session ID or the scope item) |
  * | sort `sk`                 | `query-ref#v1` (the session item uses `session`, audits use `audit#v1#...`)                                                                                 |
  * | `recordVersion`           | `dynamodb-query-ref-v1`                                                                                                                                     |
  * | `targetSessionId`         | the session ID `qs:v1:...` (the pointer)                                                                                                                    |
  * | `createdAt`               | the session incarnation's creation time (epoch seconds)                                                                                                     |
  * | `expiresAt`               | the session's `expiresAt`: the same TTL attribute and value                                                                                                 |
  * | `runScope`, `environment` | the table's scope, checked on read like the session item                                                                                                    |
  *
  * Nothing else: no question, no principal, no digest. A few hundred bytes.
  *
  * @param queryId
  *   the incarnation query ID; must equal `QueryId.forIncarnation(sessionId, createdAt)`
  */
final case class QueryRef(
    queryId: String,
    sessionId: String,
    runScope: RunScope,
    environment: DeploymentEnvironment,
    createdAt: Long,
    expiresAt: Long
):
  def toItem: DynamoItem =
    import AttrValue.S
    DynamoItem(
      Map(
        QuerySessions.PartitionKey -> S(queryId),
        QuerySessions.SortKey -> S(QueryRef.Sort),
        "recordVersion" -> S(QueryRef.Version),
        "targetSessionId" -> S(sessionId),
        "runScope" -> S(runScope.wire),
        "environment" -> S(environment.wire),
        "createdAt" -> AttrValue.n(createdAt),
        QuerySessions.TtlAttribute -> AttrValue.n(expiresAt)
      )
    )

object QueryRef:
  val Sort: String = "query-ref#v1"
  val Version: String = "dynamodb-query-ref-v1"

  private val Names: Set[String] = Set(
    QuerySessions.PartitionKey,
    QuerySessions.SortKey,
    "recordVersion",
    "targetSessionId",
    "runScope",
    "environment",
    "createdAt",
    QuerySessions.TtlAttribute
  )

  private[dynamodb] def attributeNames: Set[String] = Names

  def key(queryId: String): ItemKey = ItemKey(queryId, Some(Sort))

  /** The lookup of a session incarnation. A record built by `begin` or `fromItem` always works. */
  def of(record: SessionRecord): QueryRef =
    QueryRef(
      record.queryId,
      record.sessionId,
      record.runScope,
      record.environment,
      record.createdAt,
      record.expiresAt
    )

  /** The strict inverse of `toItem`. An item whose query ID is not the one derived from its own
    * session ID and creation time is refused: a lookup cannot point at a session it does not belong
    * to.
    */
  def fromItem(item: DynamoItem): Either[StorageError, QueryRef] =
    val r = new ItemReader(item, Names)
    val queryId = r.text(QuerySessions.PartitionKey)
    val sk = r.text(QuerySessions.SortKey)
    val recordVersion = r.text("recordVersion")
    val sessionId = r.text("targetSessionId")
    val scopeText = r.text("runScope")
    val envText = r.text("environment")
    val createdAt = r.whole("createdAt")
    val expiresAt = r.whole(QuerySessions.TtlAttribute)
    if queryId.nonEmpty && !QueryId.isValid(queryId) then
      r.problem(s"sessionId: ${r.show(queryId)} is not a query ID (qi:v1:...)")
    if sk.nonEmpty && sk != Sort then r.problem(s"sk: ${r.show(sk)} is not $Sort")
    if recordVersion.nonEmpty && recordVersion != Version then
      r.problem(s"recordVersion: ${r.show(recordVersion)} is not $Version")
    if sessionId.nonEmpty && !QuerySessions.isSessionId(sessionId) then
      r.problem(s"targetSessionId: ${r.show(sessionId)} is not a query session ID")
    val scope = RunScope.parse(scopeText).toOption
    if scopeText.nonEmpty && scope.isEmpty then
      r.problem(s"runScope: ${r.show(scopeText)} is not bounded or full")
    val env = DeploymentEnvironment.values.find(_.wire == envText)
    if envText.nonEmpty && env.isEmpty then
      r.problem(s"environment: ${r.show(envText)} is not a deployment environment")
    if expiresAt <= createdAt then r.problem("expiresAt: must be after createdAt")
    if QueryId.isValid(queryId) && QuerySessions.isSessionId(sessionId) &&
      !QueryId.forIncarnation(sessionId, createdAt).contains(queryId)
    then r.problem("sessionId: is not the incarnation query ID of targetSessionId and createdAt")
    val problems = r.problems
    if problems.nonEmpty then Left(StorageError.Invalid("query reference item", problems))
    else Right(QueryRef(queryId, sessionId, scope.get, env.get, createdAt, expiresAt))

/** Whether the query-ID lookup item ([[QueryRef]]) was in place after a storage call. Data, not an
  * error: storage has no logger, and a missing lookup must not fail a query. Callers count
  * [[warning]] (`Some` means `GET /v1/explain/{queryId}` may be 404 until a later call repairs it).
  *   - `Present`: the item was already stored, identical.
  *   - `Written`: this call wrote it (a repair, or the first write).
  *   - `NotWritten`: it is not known to be stored. `transient = true`: the store failed after its
  *     bounded retries; a later call will try again. `transient = false`: a different item is under
  *     the key, or the scope or size is wrong; it needs a person.
  *   - `NotChecked`: this call did not look (a value built outside storage).
  */
enum QueryRefStatus:
  case Present
  case Written
  case NotWritten(reason: String, transient: Boolean)
  case NotChecked

  /** `Some(reason)` when the lookup is not known to be stored; callers log or count it. */
  def warning: Option[String] = this match
    case NotWritten(r, t) =>
      Some(s"query reference not written (${if t then "transient" else "integrity"}): $r")
    case _ => None

object QueryRefStatus:
  private[dynamodb] def of(o: DynamoLoadOutcome): QueryRefStatus = o match
    case DynamoLoadOutcome.Created => Written
    case _ => Present

/** What [[QueryRefs.lookup]] found for a query ID, judged against the caller's clock. `Expired` and
  * `NotFound` are the same to a service (404): they differ only by whether DynamoDB has deleted the
  * items yet. Only `Live` may be used.
  *
  * @param audit
  *   the incarnation's audit ([[QueryAudits.getAudit]]), `None` while the session is not final
  */
enum QueryLookup:
  case Live(record: SessionRecord, audit: Option[QueryAudit])
  case Expired
  case NotFound

  def liveRecord: Option[SessionRecord] = this match
    case Live(r, _) => Some(r)
    case _ => None

/** Query ID to session, for `GET /v1/explain/{queryId}`.
  *
  * Writes. [[QuerySessions.begin]] writes the lookup item after the session item, only when the
  * call returns `Started` (a new incarnation, or the caller's own earlier write after a lost
  * acknowledgement). A `Replay` writes nothing. One conditional put (`attribute_not_exists` on the
  * key): the same item again is `Unchanged`; a different item under the key is `ConflictingContent`
  * (nothing is overwritten). The item is a pure function of the session record, so a repeat can
  * only differ if something was tampered with.
  *
  * Order and crashes. The session is written first: the lookup is an index of a session, and an
  * index entry with no session would be an orphan. A crash between the two writes leaves a session
  * with no lookup. That never blocks the query, because the session ID (job ID) is the key of
  * everything else: `begin` still returns `Started`, the work runs, and `GET /v1/jobs/{id}` works.
  * Only `explain` by query ID says "not found" for that incarnation until a repair.
  *
  * Repair. The lookup is re-ensured (a read, and one put-if-absent only if it is missing) on every
  * path a query passes after `begin`, whatever the request ID: a `Replay` of a live session (a
  * client retry, which has a new request ID), `recordAnswer` and `recordFailure` (the terminal
  * writes), and a lost-acknowledgement `Started`. The outcome is data, not an exception: see
  * [[QueryRefStatus]] on `Begun.queryRef` and `Transition.queryRef`. A transient store failure on
  * the lookup write is not an error of `begin` (the retrying store has already retried within its
  * bound); an integrity failure (a different item under the key), a scope or size problem is an
  * error of `begin`, and on the later paths (the session change is already committed) it is
  * reported as `NotWritten(transient = false)`. A different existing item is never replaced.
  * [[ensure]] can also be called with the record at any time.
  *
  * Reads. [[lookup]]. TTL: the item carries the session's `expiresAt` in the same TTL attribute, so
  * both expire together.
  */
object QueryRefs:

  private def where(table: TableDef, queryId: String): String =
    s"dynamodb://${table.name}/${ObjectStoreRules.show(queryId)}"

  /** Writes the lookup of `record` if it is not there. `Created` when this call wrote it,
    * `Unchanged` when exactly this item was already stored. Writes nothing for an invalid record.
    */
  def ensure(
      store: DynamoStore,
      layout: LedgerLayout,
      record: SessionRecord
  ): Either[StorageError, DynamoLoadOutcome] =
    for
      _ <- Either.cond(record != null, (), StorageError.InvalidArgument("session is missing"))
      table <- layout.querySessionTable
      _ <- Either.cond(
        record.environment == layout.environment && record.runScope == layout.runScope,
        (),
        StorageError.ScopeMismatch(
          s"dynamodb table ${table.name} (query reference)",
          s"${layout.environment.wire}/${layout.runScope.wire}",
          s"${record.environment.wire}/${record.runScope.wire}"
        )
      )
      item = QueryRef.of(record).toItem
      _ <- DynamoRules.checkItem(table, item, store.limits)
      out <- store.putIfAbsent(table, item).flatMap {
        case WriteResult.Applied(_) => Right(DynamoLoadOutcome.Created)
        case WriteResult.ConditionFailed(Some(existing)) if existing == item =>
          Right(DynamoLoadOutcome.Unchanged)
        case WriteResult.ConditionFailed(Some(existing)) =>
          Left(
            StorageError.ConflictingContent(
              where(table, record.queryId),
              existing.contentHash,
              item.contentHash
            )
          )
        case WriteResult.ConditionFailed(None) =>
          Left(
            StorageError.IntegrityFailure(
              s"${where(table, record.queryId)}: a conditional put failed with no item"
            )
          )
      }
    yield out

  /** What `begin` calls: [[ensureStatus]], except that an integrity, scope or size failure is an
    * error of `begin` (as before). A transient failure is not an error (see the object comment: a
    * missing lookup must not block the query); it is reported as [[QueryRefStatus.NotWritten]] on
    * the `Begun`.
    */
  private[dynamodb] def ensureForBegin(
      store: DynamoStore,
      layout: LedgerLayout,
      record: SessionRecord
  ): Either[StorageError, QueryRefStatus] =
    check(store, layout, record) match
      case Right(o) => Right(QueryRefStatus.of(o))
      case Left(e) if e.transient => Right(QueryRefStatus.NotWritten(e.message, transient = true))
      case Left(e) => Left(e)

  /** The repair step run on every path a query passes after `begin` (a `Replay`, `recordAnswer`,
    * `recordFailure`): never an error. The session is already stored (or its terminal state is
    * already committed), so a failure here must not fail the call; it is returned as data.
    *
    * Cost: one `GetItem` when the reference exists (the normal case, no write); one conditional put
    * only when it is missing.
    */
  private[dynamodb] def ensureStatus(
      store: DynamoStore,
      layout: LedgerLayout,
      record: SessionRecord
  ): QueryRefStatus =
    check(store, layout, record) match
      case Right(o) => QueryRefStatus.of(o)
      case Left(e) => QueryRefStatus.NotWritten(e.message, e.transient)

  /** [[ensure]] preceded by a read, so that the common case (the reference is there) costs a read
    * and no write.
    */
  private def check(
      store: DynamoStore,
      layout: LedgerLayout,
      record: SessionRecord
  ): Either[StorageError, DynamoLoadOutcome] =
    if record == null then ensure(store, layout, record)
    else
      layout.querySessionTable.flatMap { table =>
        store.get(table, QueryRef.key(record.queryId)).flatMap {
          case Some(found) if found == QueryRef.of(record).toItem =>
            Right(DynamoLoadOutcome.Unchanged)
          case _ => ensure(store, layout, record)
        }
      }

  /** The session of a query ID, or why there is none.
    *
    *   1. `QueryId.parse`: a malformed ID, a legacy `qs:` ID or any other text is `NotFound` with
    *      no store call (a legacy ID never named an incarnation);
    *   1. read the lookup item; none is `NotFound`; a malformed, foreign-scope or mis-keyed item is
    *      an error (never skipped); a lookup that has expired (`expiresAt <= now`) is `Expired`
    *      without reading the session (its session ID may belong to a newer incarnation);
    *   1. read the session by the pointer; none is `NotFound`;
    *   1. verify `QueryId.forIncarnation(session.sessionId, session.createdAt) == queryId` and that
    *      the session's `expiresAt` equals the lookup's; otherwise `IntegrityFailure` (the pointer
    *      names a session that is not this incarnation);
    *   1. an expired session is `Expired`; a live one is `Live` with its audit.
    *
    * The caller still checks the principal on `record.principal` (not done here).
    */
  def lookup(
      store: DynamoStore,
      layout: LedgerLayout,
      queryId: String,
      now: Long
  ): Either[StorageError, QueryLookup] =
    if !QueryId.isValid(queryId) then Right(QueryLookup.NotFound)
    else
      for
        _ <- Either.cond(
          now >= 0 && now <= QuerySessions.Bounds.MaxEpochSeconds,
          (),
          StorageError.InvalidArgument("now is not epoch seconds in a sane range")
        )
        table <- layout.querySessionTable
        found <- store.get(table, QueryRef.key(queryId))
        out <- found match
          case None => Right(QueryLookup.NotFound)
          case Some(item) => resolve(store, layout, table, queryId, item, now)
      yield out

  private def resolve(
      store: DynamoStore,
      layout: LedgerLayout,
      table: TableDef,
      queryId: String,
      item: DynamoItem,
      now: Long
  ): Either[StorageError, QueryLookup] =
    QueryRef.fromItem(item).flatMap { ref =>
      if ref.queryId != queryId then
        Left(
          StorageError.IntegrityFailure(
            s"${where(table, queryId)}: the stored item belongs to another query ID"
          )
        )
      else if ref.environment != layout.environment then
        Left(
          StorageError.ScopeMismatch(
            s"dynamodb table ${table.name} (environment)",
            layout.environment.wire,
            ref.environment.wire
          )
        )
      else if ref.runScope != layout.runScope then
        Left(
          StorageError.ScopeMismatch(
            s"dynamodb table ${table.name} (runScope)",
            layout.runScope.wire,
            ref.runScope.wire
          )
        )
      else if now >= ref.expiresAt then Right(QueryLookup.Expired)
      else
        QuerySessions.get(store, layout, ref.sessionId, now).flatMap {
          case SessionLookup.NotFound => Right(QueryLookup.NotFound)
          // The key was taken over by a later incarnation: this one is over, whatever this
          // caller's clock says (callers' clocks can differ by a little).
          case SessionLookup.Live(r) if r.createdAt > ref.createdAt => Right(QueryLookup.Expired)
          case SessionLookup.Expired(r) if r.createdAt > ref.createdAt =>
            Right(QueryLookup.Expired)
          case SessionLookup.Expired(r) => verified(table, ref, r).map(_ => QueryLookup.Expired)
          case SessionLookup.Live(r) =>
            for
              _ <- verified(table, ref, r)
              audit <- QueryAudits.getAudit(store, layout, r.sessionId, now)
            yield QueryLookup.Live(r, audit)
        }
    }

  private def verified(
      table: TableDef,
      ref: QueryRef,
      session: SessionRecord
  ): Either[StorageError, Unit] =
    val derived = QueryId.forIncarnation(session.sessionId, session.createdAt)
    if !derived.contains(ref.queryId) || session.expiresAt != ref.expiresAt then
      Left(
        StorageError.IntegrityFailure(
          s"${where(table, ref.queryId)}: the pointed-to session is not this query's incarnation"
        )
      )
    else Right(())
