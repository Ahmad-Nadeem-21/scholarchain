package scholarchain.services.read

import scholarchain.services.ServiceClock
import scholarchain.services.auth.Principal
import scholarchain.services.http.{ApiError, ApiFailure}
import scholarchain.services.query.QueryErrors
import scholarchain.storage.dynamodb.{
  DynamoStore,
  LedgerLayout,
  QuerySessions,
  SessionLookup,
  SessionRecord
}
import scholarchain.storage.s3.{ObjectStore, RuntimeKeys}

/** The read side the job, evidence and explain routes share: the stores behind their ports, the
  * ledger layout, the runtime key layout and the clock. It holds the one rule every read follows: a
  * resource that belongs to another principal is "not found".
  */
final class StoreReads(
    val dynamo: DynamoStore,
    val objects: ObjectStore,
    val ledger: LedgerLayout,
    val keys: RuntimeKeys,
    clock: ServiceClock
):
  /** Epoch seconds, the clock every session expiry test uses. */
  def now: Long = clock.epochSeconds()

  /** The session `sessionId` of `principal`.
    *   - a malformed ID is a 400 (the shape of an ID is public, so nothing leaks) and no port is
    *     called;
    *   - another principal's session, and a session that does not exist, are both `NOT_FOUND`;
    *   - the caller's own session past its retention is `EXPIRED` (410). DynamoDB removes an
    *     expired item some time after `expiresAt`, so the same URL later answers 404: a client
    *     treats both as gone.
    */
  def ownSession(principal: Principal, sessionId: String): Either[ApiFailure, SessionRecord] =
    if !QuerySessions.isSessionId(sessionId) then
      Left(ApiFailure.invalid("The ID is not a query ID."))
    else
      QuerySessions.get(dynamo, ledger, sessionId, now).left.map(QueryErrors.fromRead(_)).flatMap {
        case SessionLookup.Live(r) if r.principal == principal.keyId => Right(r)
        case SessionLookup.Expired(r) if r.principal == principal.keyId =>
          Left(ApiFailure.of(ApiError.Gone))
        case _ => Left(ApiFailure.of(ApiError.NotFound))
      }
