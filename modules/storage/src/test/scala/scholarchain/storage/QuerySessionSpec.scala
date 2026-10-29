package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DeploymentEnvironment, QueryBounds}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.RunScope
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectStoreRules}

/** The QuerySession table: Idempotency-Key handling, the status lifecycle with version-match
  * updates, serialization, scope, limits and concurrency.
  */
class QuerySessionSpec extends AnyFunSuite:
  import EvidenceFixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val L = Fixtures.ledgerLayout()
  private val S3L = Fixtures.layout()
  private val Table = ok(L.querySessionTable)
  private val Rlo = new String(Character.toChars(0x202e))
  private val Accent = "caf" + new String(Character.toChars(0xe9))
  private val Now = 1_750_000_000L
  private val Ttl = 3600L
  private val Bounds = QueryBounds(100, 30, 6)

  private def request(
      key: String = "key-1",
      requestId: String = "req-1",
      digest: String = ContentHash.of("request one"),
      principal: String = "user-1",
      ttl: Long = Ttl,
      budgets: Map[String, Long] = Map("tokens" -> 4000L)
  ): SessionRequest = SessionRequest(principal, key, requestId, digest, Bounds, budgets, ttl)

  private def sessions(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("sessionId").exists(_ != "scholarchain-target"))

  private def begun(s: DynamoStore, r: SessionRequest = request(), now: Long = Now) =
    ok(QuerySessions.begin(s, L, r, now))

  private def started(s: DynamoStore, r: SessionRequest = request()): SessionRecord =
    begun(s, r) match
      case Begun.Started(rec) => rec
      case other => fail(s"expected Started, got $other")

  /** The session ID of the default request (user-1, key-1). */
  private val Sid = ok(QuerySessions.sessionIdFor("user-1", "key-1"))
  private val OtherSid = ok(QuerySessions.sessionIdFor("user-2", "key-2"))

  /** The stored session, which must be live at `now`. */
  private def live(s: DynamoStore, id: String, now: Long = Now + 1): SessionRecord =
    ok(QuerySessions.get(s, L, id, now)) match
      case SessionLookup.Live(r) => r
      case other => fail(s"expected Live, got $other")

  /** A recorded bundle, so that an answer can point at it. */
  private def withBundle(s: InMemoryDynamoStore) =
    val b = standardBundle()
    val objects = new InMemoryObjectStore(Set(
      Fixtures.RawBucket,
      Fixtures.CuratedBucket,
      Fixtures.ArtifactBucket
    ))
    ok(EvidenceBundles.record(s, objects, L, S3L, Sid, b))
    b

  private val AnswerAt = "s3://sc-test-artifacts/answers/qry-test-1.json"

  // ------------------------------------------------------------------ shape and keys

  test("a new request is one item with explicit keys, a TTL attribute and no question text") {
    val s = Fixtures.ttlLedgerStore()
    val rec = started(s)
    val items = sessions(s)
    assert(items.size == 1)
    val item = items.head
    assert(item.str("sessionId").contains(rec.sessionId) && item.str("sk").contains("session"))
    assert(rec.sessionId.startsWith("qs:v1:") && QuerySessions.isSessionId(rec.sessionId))
    assert(item.str("status").contains("RECEIVED") && item.num("version").contains(BigDecimal(1)))
    assert(item.num("expiresAt").contains(BigDecimal(Now + Ttl)))
    assert(item.str("runScope").contains("bounded") && item.str("environment").contains("dev"))
    assert(item.num("boundGraphLimit").contains(BigDecimal(100)))
    assert(!item.attributes.keySet.exists(_.toLowerCase.contains("question")))
    assert(ok(SessionRecord.fromItem(item)) == rec)
  }

  test("the session ID is a function of principal and key, and hides both") {
    val a = ok(QuerySessions.sessionIdFor("user-1", "key-1"))
    assert(a == ok(QuerySessions.sessionIdFor("user-1", "key-1")))
    assert(a != ok(QuerySessions.sessionIdFor("user-2", "key-1")))
    assert(a != ok(QuerySessions.sessionIdFor("user-1", "key-2")))
    assert(!a.contains("user-1") && !a.contains("key-1"))
    Seq("", " ", "a b", "k\u0000", "x" * 300, Accent).foreach(k =>
      assert(QuerySessions.sessionIdFor("user-1", k).isLeft, s"key ${k.length} chars")
    )
    assert(QuerySessions.sessionIdFor("bad principal", "key-1").isLeft)
  }

  // ------------------------------------------------------------------ idempotency

  test("the same key and request again is a Replay: no second execution, no write") {
    val s = Fixtures.ttlLedgerStore()
    val first = started(s)
    val writes = s.writeCount
    begun(s, request(requestId = "req-2")) match
      case Begun.Replay(r) => assert(r == first)
      case other => fail(s"expected Replay, got $other")
    assert(s.writeCount == writes && sessions(s).size == 1)
  }

  test("a Replay of an answered session returns the stored answer reference, not a new run") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r0 = started(s)
    val r1 = ok(QuerySessions.recordPlan(s, L, r0, plan(), Now + 1)).sessionRecord
    val r2 = ok(QuerySessions.recordAnswer(s, L, r1, answer(b), AnswerAt, Now + 2)).sessionRecord
    begun(s, request(requestId = "req-9"), Now + 3) match
      case Begun.Replay(r) =>
        assert(r == r2 && r.status == SessionStatus.Answered)
        assert(r.answer.exists(a => a.bundleId == b.bundleId && a.location == AnswerAt))
      case other => fail(s"expected Replay, got $other")
  }

  test("the same key with a different request is a conflict and the session is untouched") {
    val s = Fixtures.ttlLedgerStore()
    started(s)
    val before = sessions(s)
    val e = err(
      QuerySessions.begin(s, L, request(requestId = "req-2", digest = ContentHash.of("other")), Now)
    )
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    assert(sessions(s) == before)
  }

  test("another caller with the same key gets its own session") {
    val s = Fixtures.ttlLedgerStore()
    val a = started(s)
    val b = started(s, request(principal = "user-2"))
    assert(a.sessionId != b.sessionId && sessions(s).size == 2)
  }

  // ------------------------------------------------------------------ after retention (D-21 M1)

  private val AfterTtl = Now + Ttl
  private val OtherDigest = ContentHash.of("another request")

  private def startedAt(s: DynamoStore, r: SessionRequest, now: Long): SessionRecord =
    begun(s, r, now) match
      case Begun.Started(rec) => rec
      case other => fail(s"expected Started, got $other")

  test("after retention the key is free: an expired item is replaced and the call is Started") {
    val s = Fixtures.ttlLedgerStore()
    val old = started(s)
    val r = startedAt(s, request(requestId = "req-2", digest = OtherDigest), AfterTtl)
    // the new-session shape: a brand new RECEIVED session under the same session ID
    assert(r.sessionId == old.sessionId && r.status == SessionStatus.Received && r.version == 1L)
    assert(r.createdAt == AfterTtl && r.expiresAt == AfterTtl + Ttl)
    assert(r.startedBy == "req-2" && r.requestDigest == OtherDigest)
    assert(r.plan.isEmpty && r.answer.isEmpty && r.failureCode.isEmpty)
    assert(sessions(s) == Vector(r.toItem), "exactly one item, the new session")
    assert(live(s, r.sessionId, AfterTtl + 1) == r)
    // and it is a live session now: the same request again is a Replay
    begun(s, request(requestId = "req-3", digest = OtherDigest), AfterTtl + 1) match
      case Begun.Replay(x) => assert(x == r)
      case other => fail(s"expected Replay, got $other")
  }

  test("the outcome is identical whether or not DynamoDB has deleted the expired item") {
    def outcome(deleteFirst: Boolean, req: SessionRequest) =
      val s = Fixtures.ttlLedgerStore()
      val old = started(s)
      if deleteFirst then
        assert(s.simulateTtlDeletion(Table, QuerySessions.key(old.sessionId), AfterTtl))
        assert(sessions(s).isEmpty)
      val b = begun(s, req, AfterTtl)
      (b, sessions(s), live(s, old.sessionId, AfterTtl + 1))
    Seq(
      request(requestId = "req-2"),
      request(requestId = "req-2", digest = OtherDigest),
      request(requestId = "req-1") // even the very request ID that started the old session
    ).foreach { req =>
      val present = outcome(deleteFirst = false, req)
      val deleted = outcome(deleteFirst = true, req)
      assert(present._1.isInstanceOf[Begun.Started])
      assert(present == deleted, s"before and after TTL deletion must agree for $req")
    }
  }

  test("TTL deletion never removes a live session, and the live key is never replaced") {
    val s = Fixtures.ttlLedgerStore()
    val rec = started(s)
    assert(!s.simulateTtlDeletion(Table, QuerySessions.key(rec.sessionId), AfterTtl - 1))
    val before = sessions(s)
    val writes = s.writeCount
    // one second before expiry: same request is a Replay, another digest is a conflict
    begun(s, request(requestId = "req-2"), AfterTtl - 1) match
      case Begun.Replay(r) => assert(r == rec)
      case other => fail(s"expected Replay, got $other")
    val c =
      QuerySessions.begin(s, L, request(requestId = "req-3", digest = OtherDigest), AfterTtl - 1)
    assert(err(c).isInstanceOf[StorageError.ConflictingContent])
    assert(sessions(s) == before && s.writeCount == writes, "a live session is untouched")
    // the boundary: expired exactly at expiresAt (one definition, expiresAt <= now)
    assert(ok(QuerySessions.get(s, L, rec.sessionId, AfterTtl - 1)) == SessionLookup.Live(rec))
    assert(ok(QuerySessions.get(s, L, rec.sessionId, AfterTtl)) == SessionLookup.Expired(rec))
    assert(err(QuerySessions.recordPlan(s, L, rec, plan(), AfterTtl)).isInstanceOf[
      StorageError.StaleState
    ])
    startedAt(s, request(requestId = "req-4"), AfterTtl)
  }

  test("an expired session in any status frees its key, answered or failed included") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    ok(QuerySessions.recordAnswer(s, L, r1, answer(b), AnswerAt, Now + 2))
    val r = startedAt(s, request(requestId = "req-2"), AfterTtl)
    assert(r.status == SessionStatus.Received && r.answer.isEmpty && r.plan.isEmpty)
  }

  test("two begins racing to replace the same expired item: one Started, the other Replay") {
    val s = Fixtures.ttlLedgerStore()
    started(s)
    val results = concurrently(8) { i =>
      ok(QuerySessions.begin(s, L, request(requestId = s"req-$i"), AfterTtl))
    }
    assert(results.count(_.isInstanceOf[Begun.Started]) == 1, results.toString)
    assert(results.count(_.isInstanceOf[Begun.Replay]) == 7)
    assert(sessions(s).size == 1)
    val winner = results.collectFirst { case Begun.Started(r) => r }.get
    assert(sessions(s) == Vector(winner.toItem))
  }

  test("a rival that replaced the expired item first wins: Replay for the same request, conflict") {
    Seq(
      ("same digest", request(requestId = "req-2"), true),
      ("other digest", request(requestId = "req-2", digest = OtherDigest), false)
    ).foreach { (name, loserRequest, replays) =>
      val inner = Fixtures.ttlLedgerStore()
      val old = started(inner)
      val rival = request(requestId = "req-rival")
      val racing = new RacingStore(inner, () => startedAt(inner, rival, AfterTtl))
      val out = QuerySessions.begin(racing, L, loserRequest, AfterTtl)
      assert(racing.fired, name)
      if replays then
        out match
          case Right(Begun.Replay(r)) =>
            assert(r.startedBy == "req-rival" && r.createdAt == AfterTtl)
          case other => fail(s"$name: expected Replay, got $other")
      else assert(out.left.exists(_.isInstanceOf[StorageError.ConflictingContent]), name)
      assert(sessions(inner).size == 1 && live(
        inner,
        old.sessionId,
        AfterTtl
      ).startedBy == "req-rival")
    }
  }

  test("a session refreshed between the read and the replace is not clobbered") {
    // the rival replaces the item with a session that is live at the loser's clock
    val inner = Fixtures.ttlLedgerStore()
    started(inner)
    val racing =
      new RacingStore(inner, () => startedAt(inner, request(requestId = "req-rival"), AfterTtl))
    val out = QuerySessions.begin(racing, L, request(requestId = "req-2"), AfterTtl)
    assert(out.exists(_.isInstanceOf[Begun.Replay]) && sessions(inner).size == 1)
    assert(sessions(inner).head.str("startedBy").contains("req-rival"))
  }

  test("TTL deletes the item between the read and the replace: the key is simply free") {
    val inner = Fixtures.ttlLedgerStore()
    val old = started(inner)
    val racing = new RacingStore(
      inner,
      () => assert(inner.simulateTtlDeletion(Table, QuerySessions.key(old.sessionId), AfterTtl))
    )
    val out = QuerySessions.begin(racing, L, request(requestId = "req-2"), AfterTtl)
    assert(racing.fired && out.exists(_.isInstanceOf[Begun.Started]), out.toString)
    assert(sessions(inner).size == 1 && live(inner, old.sessionId, AfterTtl).startedBy == "req-2")
  }

  test("an expired item that keeps changing: begin gives up after MaxReplaces, StaleState (m-1)") {
    val inner = Fixtures.ttlLedgerStore()
    val old = started(inner)
    // Before every replace a rival writes a fresh item that is still expired at the caller's clock
    // but has another version and starting request, so the replace condition fails each time.
    val churn = new ChurningStore(inner, Table, MaxChurn)
    val out = QuerySessions.begin(churn, L, request(requestId = "req-2"), AfterTtl)
    assert(out.left.exists(_.isInstanceOf[StorageError.StaleState]), out.toString)
    assert(churn.replaceAttempts == 3, s"replace attempts: ${churn.replaceAttempts}")
    assert(!churn.overrun, "the loop must stop on its own, not be stopped by the test")
    // the last stored item is the rival's, untouched by the caller, and still expired
    val last = sessions(inner).head
    assert(sessions(inner).size == 1 && last.str("startedBy").contains("rival-3"))
    assert(last.num("version").contains(BigDecimal(old.version + 3)))
    assert(ok(QuerySessions.get(inner, L, old.sessionId, AfterTtl)).isInstanceOf[
      SessionLookup.Expired
    ])
  }

  test("a lost acknowledgement on the replace itself still starts exactly once") {
    val s = Fixtures.ttlLedgerStore()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    started(s)
    val writes = s.writeCount
    s.injectLostAcknowledgements(1)
    val rec = startedAt(r, request(requestId = "req-2"), AfterTtl)
    assert(rec.createdAt == AfterTtl && rec.startedBy == "req-2")
    assert(s.writeCount == writes + 1 && sessions(s) == Vector(rec.toItem))
  }

  test("expiry is judged before the own-write rule: a lost-ack retry after expiry is a new start") {
    val s = Fixtures.ttlLedgerStore()
    ok(LedgerScope.verifyOrClaimIn(s, Table, DeploymentEnvironment.Dev, RunScope.Bounded))
    s.injectLostAcknowledgements(1)
    assert(err(QuerySessions.begin(s, L, request(), Now)).transient)
    val lost = sessions(s).head
    // the retry carries the same request ID but arrives after the retention
    val r = startedAt(s, request(), AfterTtl)
    assert(
      r.createdAt == AfterTtl && r.expiresAt == AfterTtl + Ttl,
      "the M1 contract, not the old item"
    )
    assert(sessions(s) == Vector(r.toItem) && sessions(s) != Vector(lost))
    // within the retention the same lost-ack retry is still its own write
    val s2 = Fixtures.ttlLedgerStore()
    ok(LedgerScope.verifyOrClaimIn(s2, Table, DeploymentEnvironment.Dev, RunScope.Bounded))
    s2.injectLostAcknowledgements(1)
    assert(err(QuerySessions.begin(s2, L, request(), Now)).transient)
    assert(startedAt(s2, request(), AfterTtl - 1).createdAt == Now)
  }

  test("get judges against the caller's clock; Expired and NotFound carry no live record") {
    val s = Fixtures.ttlLedgerStore()
    val rec = started(s)
    val key = QuerySessions.key(rec.sessionId)
    assert(ok(QuerySessions.get(s, L, rec.sessionId, Now)).liveRecord.contains(rec))
    val expired = ok(QuerySessions.get(s, L, rec.sessionId, AfterTtl + 100))
    assert(expired == SessionLookup.Expired(rec) && expired.liveRecord.isEmpty)
    assert(s.simulateTtlDeletion(Table, key, AfterTtl))
    val gone = ok(QuerySessions.get(s, L, rec.sessionId, AfterTtl + 100))
    assert(gone == SessionLookup.NotFound && gone.liveRecord.isEmpty)
    assert(expired.liveRecord == gone.liveRecord, "a service treats the two the same")
  }

  test("a status change cannot slip through on an altered expiresAt (D-21 n3)") {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    val stored = sessions(s)
    val writes = s.writeCount
    // the caller's copy says the session lives on; the stored value says it has expired
    val tampered = r0.copy(expiresAt = r0.expiresAt + 1000)
    val e = err(QuerySessions.recordPlan(s, L, tampered, plan(), AfterTtl))
    assert(e.isInstanceOf[StorageError.StaleState], e.message)
    assert(sessions(s) == stored && s.writeCount == writes)
    val f = err(QuerySessions.recordFailure(s, L, tampered, "late_failure", AfterTtl))
    assert(f.isInstanceOf[StorageError.StaleState])
    assert(sessions(s) == stored)
  }

  test("a lost acknowledgement on begin: the retry of the same request is Started, not Replay") {
    val s = Fixtures.ttlLedgerStore()
    ok(LedgerScope.verifyOrClaimIn(s, Table, DeploymentEnvironment.Dev, RunScope.Bounded))
    s.injectLostAcknowledgements(1)
    assert(err(QuerySessions.begin(s, L, request(), Now)).transient)
    assert(sessions(s).size == 1, "the write did take effect")
    begun(s, request()) match
      case Begun.Started(r) => assert(r.version == 1L)
      case other => fail(s"the caller's own write must be recognised, got $other")
    // a different HTTP request (new request ID) for the same key is a Replay
    begun(s, request(requestId = "req-2")) match
      case Begun.Replay(_) => ()
      case other => fail(s"expected Replay, got $other")
  }

  test("through the retry decorator a lost acknowledgement on begin still starts once") {
    val s = Fixtures.ttlLedgerStore()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    s.injectLostAcknowledgements(1)
    begun(r) match
      case Begun.Started(_) => ()
      case other => fail(s"expected Started, got $other")
    assert(sessions(s).size == 1)
  }

  test("concurrent requests with one key: exactly one Started, the others Replay") {
    val s = Fixtures.ttlLedgerStore()
    ok(LedgerScope.verifyOrClaimIn(s, Table, DeploymentEnvironment.Dev, RunScope.Bounded))
    val results = concurrently(8) { i =>
      ok(QuerySessions.begin(s, L, request(requestId = s"req-$i"), Now))
    }
    assert(results.count(_.isInstanceOf[Begun.Started]) == 1)
    assert(results.count(_.isInstanceOf[Begun.Replay]) == 7)
    assert(sessions(s).size == 1)
  }

  // ------------------------------------------------------------------ lifecycle

  test("RECEIVED -> PLANNED -> ANSWERED: each step is one version-match update") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r0 = started(s)
    val w0 = s.writeCount
    val p = ok(QuerySessions.recordPlan(s, L, r0, plan(), Now + 1))
    val r1 = p match
      case Transition.Applied(r) => r
      case other => fail(s"expected Applied, got $other")
    assert(r1.status == SessionStatus.Planned && r1.version == 2L && s.writeCount == w0 + 1)
    val pr = r1.plan.get
    assert(pr.planHash == QuerySessions.planHash(plan()) && pr.graphLimit == 100)
    assert(pr.queryId == QueryId && pr.promptVersion.contains("planner-v1"))
    val a = ok(QuerySessions.recordAnswer(s, L, r1, answer(b), AnswerAt, Now + 2))
    val r2 = a.sessionRecord
    assert(a.isInstanceOf[Transition.Applied])
    assert(r2.status == SessionStatus.Answered && r2.version == 3L && r2.plan == r1.plan)
    val ans = r2.answer.get
    assert(ans.bundleId == b.bundleId && ans.location == AnswerAt)
    assert(ans.answerHash == QuerySessions.answerHash(answer(b)))
    assert(ans.promptVersion == "synth-v1" && ans.modelVersion == "model-test-v1")
    // what is stored is what was returned
    assert(ok(QuerySessions.get(s, L, r2.sessionId, Now + 3)) == SessionLookup.Live(r2))
    // the question and the answer text are not in the item
    val text = sessions(s).head.toString
    assert(!text.contains("distinct coauthors") && !text.contains("Who has the most"))
  }

  test("RECEIVED or PLANNED -> FAILED with a code; final states accept nothing further") {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    val f = ok(QuerySessions.recordFailure(s, L, r0, "planner_timeout", Now + 1)).sessionRecord
    assert(f.status == SessionStatus.Failed && f.failureCode.contains("planner_timeout"))
    val w = s.writeCount
    assert(err(QuerySessions.recordPlan(
      s,
      L,
      f,
      plan(),
      Now + 2
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(QuerySessions.recordFailure(
      s,
      L,
      f,
      "again",
      Now + 2
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(s.writeCount == w, "refused transitions write nothing")
    // from PLANNED
    val s2 = Fixtures.ttlLedgerStore()
    val p = ok(QuerySessions.recordPlan(s2, L, started(s2), plan(), Now + 1)).sessionRecord
    assert(ok(QuerySessions.recordFailure(
      s2,
      L,
      p,
      "answer_refused",
      Now + 2
    )).sessionRecord.status == SessionStatus.Failed)
    // a failure code is a token, not free text
    val s3 = Fixtures.ttlLedgerStore()
    val e =
      err(QuerySessions.recordFailure(s3, L, started(s3), "the model said it could not", Now + 1))
    assert(e.isInstanceOf[StorageError.InvalidArgument])
  }

  test("a RECEIVED session cannot be answered and a PLANNED one cannot be planned again") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r0 = started(s)
    assert(err(QuerySessions.recordAnswer(
      s,
      L,
      r0,
      answer(b),
      AnswerAt,
      Now + 1
    )).isInstanceOf[StorageError.InvalidArgument])
    val r1 = ok(QuerySessions.recordPlan(s, L, r0, plan(), Now + 1)).sessionRecord
    val w = s.writeCount
    assert(err(QuerySessions.recordPlan(
      s,
      L,
      r1,
      plan(),
      Now + 2
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(s.writeCount == w)
  }

  test(
    "repeating a change that applied is AlreadyApplied; a different change from the old state is stale"
  ) {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    ok(QuerySessions.recordPlan(s, L, r0, plan(), Now + 1))
    val w = s.writeCount
    val again = ok(QuerySessions.recordPlan(s, L, r0, plan(), Now + 1))
    assert(again.isInstanceOf[Transition.AlreadyApplied] && again.sessionRecord.version == 2L)
    assert(s.writeCount == w, "nothing is written twice")
    val other = err(QuerySessions.recordPlan(s, L, r0, plan(graphLimit = 50), Now + 1))
    assert(other.isInstanceOf[StorageError.StaleState])
    val failed = err(QuerySessions.recordFailure(s, L, r0, "late_failure", Now + 1))
    assert(failed.isInstanceOf[StorageError.StaleState])
    assert(live(s, r0.sessionId).status == SessionStatus.Planned)
  }

  test("a lost acknowledgement on an update is recognised: Applied once, version +1 once") {
    val s = Fixtures.ttlLedgerStore()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    val r0 = started(r)
    val w = s.writeCount
    s.injectLostAcknowledgements(1)
    val t = ok(QuerySessions.recordPlan(r, L, r0, plan(), Now + 1))
    assert(t.sessionRecord.version == 2L && r.recognisedWrites == 1)
    assert(s.writeCount == w + 1)
  }

  test("concurrent updates from one state: one winner, the rest StaleState or AlreadyApplied") {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    val results = concurrently(8) { i =>
      if i % 2 == 0 then QuerySessions.recordPlan(s, L, r0, plan(), Now + 1)
      else QuerySessions.recordFailure(s, L, r0, "failed_fast", Now + 1)
    }
    val applied = results.collect { case Right(t: Transition.Applied) => t }
    assert(applied.size == 1, s"exactly one winner, got $results")
    assert(results.collect { case Left(_: StorageError.StaleState) => 1 }.nonEmpty)
    val finalState = live(s, r0.sessionId)
    assert(finalState.version == 2L)
    assert(finalState.status == applied.head.sessionRecord.status)
  }

  test("an expired session accepts no status change") {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    val w = s.writeCount
    val e = err(QuerySessions.recordPlan(s, L, r0, plan(), Now + Ttl))
    assert(e.isInstanceOf[StorageError.StaleState] && s.writeCount == w)
  }

  test("an update of a session that no longer exists is NotFound") {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    val ghost = r0.copy(sessionId = ok(QuerySessions.sessionIdFor("user-1", "never-written")))
    assert(err(QuerySessions.recordPlan(
      s,
      L,
      ghost,
      plan(),
      Now + 1
    )).isInstanceOf[StorageError.NotFound])
  }

  // ------------------------------------------------------------------ answer checks

  test("an answer is refused, with nothing written, unless its bundle is recorded and cited") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val w = s.writeCount
    val unrecorded = standardBundle(queryId = "qry-test-1", text = "different chunk text")
    val cases = Vector(
      "bundle not recorded" -> answer(unrecorded),
      "claim cites evidence outside the bundle" ->
        answer(b, cites = Vector(unrecorded.semanticContext.head.evidenceId)),
      "no prompt version" -> answer(b, prompt = None),
      "no model version" -> answer(b, model = None),
      "answers another query" -> answer(b, queryId = Some("qry-other"))
    )
    cases.foreach { (name, a) =>
      val e = QuerySessions.recordAnswer(s, L, r1, a, AnswerAt, Now + 2)
      assert(e.isLeft, name)
    }
    // the outside-evidence case is an Invalid answer that names the escaped outside ID
    val outside = unrecorded.semanticContext.head.evidenceId
    val e = err(QuerySessions.recordAnswer(s, L, r1, cases(1)._2, AnswerAt, Now + 2))
    assert(e.isInstanceOf[StorageError.Invalid])
    assert(e.message.contains(ObjectStoreRules.show(outside)), e.message)
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
    Seq("not a location", "s3://bucket", "http://x/y").foreach(loc =>
      assert(QuerySessions.recordAnswer(s, L, r1, answer(b), loc, Now + 2).isLeft, loc)
    )
    assert(s.writeCount == w)
    assert(live(s, r1.sessionId).status == SessionStatus.Planned)
  }

  test("a bundle recorded for another query cannot back this session's answer") {
    val s = Fixtures.ttlLedgerStore()
    val other = standardBundle(queryId = "qry-test-2")
    val objects = new InMemoryObjectStore(Set(
      Fixtures.ArtifactBucket,
      Fixtures.RawBucket,
      Fixtures.CuratedBucket
    ))
    ok(EvidenceBundles.record(s, objects, L, S3L, Sid, other))
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val forged = answer(other, queryId = Some(QueryId))
    val e = err(QuerySessions.recordAnswer(s, L, r1, forged, AnswerAt, Now + 2))
    assert(e.isInstanceOf[StorageError.Invalid])
  }

  test("every cited evidence ID must be in the bundle: second claim, second ID (D-21 m3)") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val w = s.writeCount
    val outside = standardBundle(text = "different chunk text").semanticContext.head.evidenceId
    assert(!b.semanticContext.exists(_.evidenceId == outside))
    val base = answer(b)
    val ids = b.graphEvidence.map(_.evidenceId)
    val first = base.claims.head.copy(claimId = "claim-1", evidenceIds = Vector(ids(0), ids(1)))
    val second = base.claims.head.copy(claimId = "claim-2", evidenceIds = Vector(ids(2), outside))
    val e = err(
      QuerySessions.recordAnswer(
        s,
        L,
        r1,
        base.copy(claims = Vector(first, second)),
        AnswerAt,
        Now + 2
      )
    )
    assert(e.isInstanceOf[StorageError.Invalid], e.message)
    assert(e.message.contains(ObjectStoreRules.show(outside)), e.message)
    assert(!e.message.contains(ObjectStoreRules.show(ids(2))), "only the outside ID is named")
    assert(s.writeCount == w)
    // the same two claims with every ID inside the bundle are accepted
    val inside = second.copy(evidenceIds = Vector(ids(2), b.semanticContext.head.evidenceId))
    val good = base.copy(claims = Vector(first, inside))
    val t = ok(QuerySessions.recordAnswer(s, L, r1, good, AnswerAt, Now + 2))
    assert(t.isInstanceOf[Transition.Applied])
  }

  test("an answer that cites a semanticContext ID is accepted (not only graph evidence)") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val chunk = b.semanticContext.head.evidenceId
    val t =
      ok(QuerySessions.recordAnswer(s, L, r1, answer(b, cites = Vector(chunk)), AnswerAt, Now + 2))
    assert(t.sessionRecord.status == SessionStatus.Answered)
  }

  test("a bundle recorded by another session with the same query ID cannot back this answer") {
    val s = Fixtures.ttlLedgerStore()
    val objects = new InMemoryObjectStore(Set(
      Fixtures.ArtifactBucket,
      Fixtures.RawBucket,
      Fixtures.CuratedBucket
    ))
    val b = standardBundle()
    // the other session (user-2) recorded the bundle for the same query ID first
    ok(EvidenceBundles.record(s, objects, L, S3L, OtherSid, b))
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val w = s.writeCount
    val e = err(QuerySessions.recordAnswer(s, L, r1, answer(b), AnswerAt, Now + 2))
    assert(e.isInstanceOf[StorageError.Invalid] && e.message.contains("another session"), e.message)
    assert(s.writeCount == w && live(s, r1.sessionId).status == SessionStatus.Planned)
    // this session cannot take the bundle over either: the same bundle ID is another session's
    val take = EvidenceBundles.record(s, objects, L, S3L, Sid, b)
    assert(err(take).isInstanceOf[StorageError.ConflictingContent])
  }

  test("a bundle recorded by the answering session backs its answer") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    assert(ok(EvidenceBundles.getRecord(s, L, b.bundleId)).get.sessionId == Sid)
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val t = ok(QuerySessions.recordAnswer(s, L, r1, answer(b), AnswerAt, Now + 2))
    assert(t.sessionRecord.answer.exists(_.bundleId == b.bundleId))
  }

  // ------------------------------------------------------------------ validation and limits

  test("an invalid request is refused before any write, even the scope claim") {
    val s = Fixtures.ttlLedgerStore()
    val good = request()
    val bad = Vector(
      "principal" -> good.copy(principal = "has space"),
      "key" -> good.copy(idempotencyKey = ""),
      "request id" -> good.copy(requestId = "a b"),
      "digest" -> good.copy(requestDigest = "sha256:xyz"),
      "ttl too short" -> good.copy(ttlSeconds = 1),
      "ttl too long" -> good.copy(ttlSeconds = QuerySessions.Bounds.MaxTtlSeconds + 1),
      "zero graph bound" -> good.copy(bounds = QueryBounds(0, 30, 6)),
      "negative budget" -> good.copy(budgets = Map("tokens" -> -1L)),
      "bad budget name" -> good.copy(budgets = Map("Tokens!" -> 1L)),
      "too many budgets" -> good.copy(budgets = (1 to 17).map(i => s"b$i" -> 1L).toMap)
    )
    bad.foreach((n, r) => assert(QuerySessions.begin(s, L, r, Now).isLeft, n))
    assert(QuerySessions.begin(s, L, good, -1).isLeft)
    assert(QuerySessions.begin(s, L, null, Now).isLeft)
    assert(s.writeCount == 0)
  }

  test("an item over the port's size limit is refused with zero writes") {
    val tiny = DynamoLimits.Default.copy(maxItemBytes = 200)
    val s = new InMemoryDynamoStore(Fixtures.allTables(L).toSet, tiny)
    val e = err(QuerySessions.begin(s, L, request(), Now))
    assert(e.isInstanceOf[StorageError.TooLarge])
    assert(s.writeCount == 0)
  }

  test("a table whose recorded scope differs is refused and no session is written") {
    val s = Fixtures.ttlLedgerStore()
    ok(s.put(
      Table,
      LedgerScope.itemFor(QuerySessions.Schema, DeploymentEnvironment.Dev, RunScope.Full),
      Condition.AttributeNotExists("sessionId")
    ))
    val e = err(QuerySessions.begin(s, L, request(), Now))
    assert(e.isInstanceOf[StorageError.ScopeMismatch])
    assert(sessions(s).isEmpty && s.writeCount == 1)
  }

  test("bounded and full sessions live in different tables") {
    val s = Fixtures.ttlLedgerStore()
    val full = Fixtures.ledgerLayout(RunScope.Full)
    ok(QuerySessions.begin(s, L, request(), Now))
    ok(QuerySessions.begin(s, full, request(), Now))
    assert(ok(full.querySessionTable).name != Table.name)
    assert(s.items(ok(full.querySessionTable)).size == 2, "scope item and one session")
  }

  test("a session recorded under another scope or environment is refused on read") {
    val s = Fixtures.ttlLedgerStore()
    val rec = started(s)
    val foreign = rec.copy(
      sessionId = ok(QuerySessions.sessionIdFor("user-9", "key-9")),
      runScope = RunScope.Full
    )
    ok(s.put(Table, foreign.toItem, Condition.AttributeNotExists("sessionId")))
    assert(err(QuerySessions.get(
      s,
      L,
      foreign.sessionId,
      Now
    )).isInstanceOf[StorageError.ScopeMismatch])
    val staging = rec.copy(
      sessionId = ok(QuerySessions.sessionIdFor("user-8", "key-8")),
      environment = DeploymentEnvironment.Staging
    )
    ok(s.put(Table, staging.toItem, Condition.AttributeNotExists("sessionId")))
    assert(err(QuerySessions.get(
      s,
      L,
      staging.sessionId,
      Now
    )).isInstanceOf[StorageError.ScopeMismatch])
  }

  test("get of an unknown session is NotFound; a malformed ID or clock is refused") {
    val s = Fixtures.ttlLedgerStore()
    val nobody = ok(QuerySessions.sessionIdFor("user-1", "nobody"))
    assert(ok(QuerySessions.get(s, L, nobody, Now)) == SessionLookup.NotFound)
    assert(QuerySessions.get(s, L, "not-a-session", Now).isLeft)
    assert(QuerySessions.get(s, L, "scholarchain-target", Now).isLeft)
    assert(QuerySessions.get(s, L, nobody, -1).isLeft)
  }

  // ------------------------------------------------------------------ serialization

  test("an item survives toItem and fromItem unchanged, at every status") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r0 = started(s)
    val r1 = ok(QuerySessions.recordPlan(s, L, r0, plan(), Now + 1)).sessionRecord
    val r2 = ok(QuerySessions.recordAnswer(s, L, r1, answer(b), AnswerAt, Now + 2)).sessionRecord
    val s2 = Fixtures.ttlLedgerStore()
    val f = ok(QuerySessions.recordFailure(s2, L, started(s2), "x_1", Now))
    assert(ok(SessionRecord.fromItem(f.sessionRecord.toItem)) == f.sessionRecord)
    Seq(r0, r1, r2).foreach(r => assert(ok(SessionRecord.fromItem(r.toItem)) == r))
    assert(f.sessionRecord.failureCode.contains("x_1"))
  }

  test("a missing, extra, mistyped or inconsistent attribute makes the item unreadable") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val attrs = r1.toItem.attributes
    def item(m: Map[String, AttrValue]) = DynamoItem(m)
    val bad = Vector(
      "missing status" -> item(attrs - "status"),
      "missing version" -> item(attrs - "version"),
      "missing expiry" -> item(attrs - "expiresAt"),
      "extra attribute" -> item(attrs + ("question" -> S("who?"))),
      "version as text" -> item(attrs + ("version" -> S("2"))),
      "unknown status" -> item(attrs + ("status" -> S("DONE"))),
      "lower-case status" -> item(attrs + ("status" -> S("planned"))),
      "unknown scope" -> item(attrs + ("runScope" -> S("both"))),
      "unknown environment" -> item(attrs + ("environment" -> S("prod"))),
      "unknown record version" -> item(attrs + ("recordVersion" -> S("v0"))),
      "wrong sort key" -> item(attrs + ("sk" -> S("other"))),
      "bad session id" -> item(attrs + ("sessionId" -> S("free text"))),
      "bad digest" -> item(attrs + ("requestDigest" -> S("sha256:00"))),
      "expiry before creation" -> item(attrs + ("expiresAt" -> AttrValue.n(1))),
      "version zero" -> item(attrs + ("version" -> AttrValue.n(0))),
      "planned without plan hash" -> item(attrs - "planHash"),
      "planned with failure code" -> item(attrs + ("failureCode" -> S("x"))),
      "planned with partial answer" -> item(attrs + ("bundleId" -> S("x"))),
      "bad budget name" -> item(attrs + ("budgets" -> M(Map("Bad Name" -> AttrValue.n(1))))),
      "fractional bound" -> item(attrs + ("boundPathDepth" -> N(BigDecimal("1.5"))))
    )
    bad.foreach((n, i) => assert(SessionRecord.fromItem(i).isLeft, n))
  }

  test("a stored malformed session is reported by get, never skipped; text is escaped ASCII") {
    val s = Fixtures.ttlLedgerStore()
    val rec = started(s)
    val hostile = S("D" + Rlo + "ONE")
    ok(s.update(
      Table,
      QuerySessions.key(rec.sessionId),
      Map("status" -> hostile),
      Condition.AttributeExists("sessionId")
    ))
    val e = err(QuerySessions.get(s, L, rec.sessionId, Now))
    assert(e.isInstanceOf[StorageError.Invalid])
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
  }

  test("hostile principal and key text is escaped in error messages") {
    val e = err(QuerySessions.sessionIdFor("us" + Rlo + "er\n", "k\u0000ey"))
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
  }

  /** Runs `rival` once, just before the first put that is not the write-once claim (that is, the
    * replace of an expired session). It models a second caller that acts between this caller's read
    * and its replace.
    */
  private final class RacingStore(inner: InMemoryDynamoStore, rival: () => Unit)
      extends DynamoStore:
    @volatile var fired = false
    def limits: DynamoLimits = inner.limits

    def put(t: TableDef, i: DynamoItem, c: Condition): Either[StorageError, WriteResult] =
      c match
        case Condition.AttributeNotExists(_) => ()
        case _ =>
          if !fired then
            fired = true
            rival()
      inner.put(t, i, c)

    def get(t: TableDef, k: ItemKey): Either[StorageError, Option[DynamoItem]] = inner.get(t, k)

    def update(
        t: TableDef,
        k: ItemKey,
        set: Map[String, AttrValue],
        c: Condition
    ): Either[StorageError, WriteResult] = inner.update(t, k, set, c)

    def query(
        t: TableDef,
        p: String,
        sort: Option[SortCondition],
        pageSize: Int,
        startAfter: Option[ItemKey]
    ): Either[StorageError, QueryPage] = inner.query(t, p, sort, pageSize, startAfter)

  /** The most replace attempts the churning store lets through before it aborts the run. A bounded
    * `begin` makes 3; an unbounded one would loop forever, so the store throws past this number and
    * the test fails instead of hanging.
    */
  private val MaxChurn = 10

  /** Before every replace put (a put that is not the write-once claim) a rival rewrites the stored
    * item with a new version and starting request, keeping it expired. It counts the replace
    * attempts, and past `limit` it records an overrun and throws.
    */
  private final class ChurningStore(inner: InMemoryDynamoStore, table: TableDef, limit: Int)
      extends DynamoStore:
    @volatile var replaceAttempts = 0
    @volatile var overrun = false
    def limits: DynamoLimits = inner.limits

    def put(t: TableDef, i: DynamoItem, c: Condition): Either[StorageError, WriteResult] =
      c match
        case Condition.AttributeNotExists(_) => ()
        case _ =>
          replaceAttempts += 1
          if replaceAttempts > limit then
            overrun = true
            throw new AssertionError(s"more than $limit replace attempts: the loop is unbounded")
          val at = QuerySessions.key(i.str("sessionId").get)
          val current = ok(SessionRecord.fromItem(ok(inner.get(table, at)).get))
          val next = current.copy(
            version = current.version + 1,
            startedBy = s"rival-$replaceAttempts"
          )
          ok(inner.put(table, next.toItem, Condition.AttributeExists("sessionId")))
      inner.put(t, i, c)

    def get(t: TableDef, k: ItemKey): Either[StorageError, Option[DynamoItem]] = inner.get(t, k)

    def update(
        t: TableDef,
        k: ItemKey,
        set: Map[String, AttrValue],
        c: Condition
    ): Either[StorageError, WriteResult] = inner.update(t, k, set, c)

    def query(
        t: TableDef,
        p: String,
        sort: Option[SortCondition],
        pageSize: Int,
        startAfter: Option[ItemKey]
    ): Either[StorageError, QueryPage] = inner.query(t, p, sort, pageSize, startAfter)

  private def concurrently[A](n: Int)(f: Int => A): Vector[A] =
    val pool = Executors.newFixedThreadPool(n)
    val start = new CountDownLatch(1)
    try
      val fs = (1 to n).map(i =>
        pool.submit(new Callable[A]:
          def call() =
            start.await()
            f(i))
      )
      start.countDown()
      fs.map(_.get()).toVector
    finally pool.shutdownNow()
