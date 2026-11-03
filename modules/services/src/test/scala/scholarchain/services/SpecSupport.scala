package scholarchain.services

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.dynamodb.QuerySessions

/** Helpers the API specs share. */
trait SpecSupport:
  self: AnyFunSuite =>
  import TestKit.*

  def withRig[A](rig: => Rig)(body: Rig => A): A =
    val r = rig
    try body(r)
    finally r.close()

  /** The session (job) ID of a principal and key. It is NOT the query ID. */
  def sessionIdOf(principal: String, key: String): String =
    QuerySessions.sessionIdFor(principal, key).toOption.get

  /** The incarnation query ID (`qi:`) of the stored session of a principal and key. */
  def queryIdOf(rig: Rig, principal: String, key: String): String =
    QuerySessions
      .get(rig.dynamo, rig.ledger, sessionIdOf(principal, key), System.currentTimeMillis() / 1000L)
      .fold(e => fail(e.message), identity)
      .queryId
      .getOrElse(fail(s"no session for $principal / $key"))

  /** A typed error: status and code, and the trace and request IDs of the response inside it. */
  def assertTypedError(r: Reply, status: Int, code: String): ujson.Value =
    assert(r.status == status, r.body)
    val e = r.json("error")
    assert(e("code").str == code, r.body)
    assert(e("traceId").str == r.header("x-trace-id").get)
    assert(e("requestId").str == r.header("x-request-id").get)
    e

  /** Runs one synchronous query and returns its (200) body. */
  def answered(rig: Rig, key: String, auth: String = QueryKey): ujson.Value =
    val r = Http.post(rig, CommunityQuestion, key, auth)
    assert(r.status == 200, r.body)
    r.json

  def allKeys(v: ujson.Value): Set[String] = v match
    case o: ujson.Obj => o.value.keySet.toSet ++ o.value.values.flatMap(allKeys)
    case a: ujson.Arr => a.value.flatMap(allKeys).toSet
    case _ => Set.empty

  val HoursInMs: Long = 3600L * 1000L

  /** A 300 ms call timeout, so a hanging port is cut off quickly (the sync wait may not exceed the
    * request limit, so it is lowered too).
    */
  val ShortTimeouts: Map[String, String] = Map(
    "SCHOLARCHAIN_SERVICES_REQUEST_TIMEOUT_MS" -> "300",
    "SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS" -> "300",
    "SCHOLARCHAIN_SERVICES_SYNC_WAIT_MS" -> "100"
  )
