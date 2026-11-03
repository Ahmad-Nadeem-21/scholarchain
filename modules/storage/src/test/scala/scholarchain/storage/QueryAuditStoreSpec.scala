package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.QueryBounds
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.*
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*
import scholarchain.storage.s3.InMemoryObjectStore

/** The QueryAudit item beside the session: write-once, cross-checked against the terminal session,
  * strictly decoded.
  */
class QueryAuditStoreSpec extends AnyFunSuite:
  import EvidenceFixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val L = Fixtures.ledgerLayout()
  private val S3L = Fixtures.layout()
  private val Table = ok(L.querySessionTable)
  private val Now = 1_750_000_000L
  private val Ttl = 3600L
  private val Sid = ok(QuerySessions.sessionIdFor("user-1", "key-1"))
  private val OtherSid = ok(QuerySessions.sessionIdFor("user-2", "key-2"))
  private val AnswerAt = "s3://sc-test-artifacts/answers/qry-test-1.json"
  private val AuditAt = Now + 10

  private val Request = SessionRequest(
    "user-1",
    "key-1",
    "req-1",
    ContentHash.of("request one"),
    QueryBounds(100, 30, 6),
    Map("tokens" -> 4000L),
    Ttl
  )

  private def stage(
      s: QueryStage,
      model: Boolean,
      ms: Long = 10
  ): StageAudit =
    StageAudit(
      s,
      ms,
      0,
      Option.when(model)(100),
      Option.when(model)(20),
      Option.when(model)("model-test-v1"),
      Option.when(model)("2024-05"),
      Option.when(model)("synth-v1"),
      Option.when(model)("answer-schema-v1")
    )

  private val Stages = Vector(
    stage(QueryStage.Resolve, model = false),
    stage(QueryStage.Plan, model = true, 800),
    stage(QueryStage.Retrieve, model = false),
    stage(QueryStage.Synthesize, model = true, 2000),
    stage(QueryStage.Verify, model = true)
  )

  private val Bundle = standardBundle()
  private val Response = answer(Bundle)
  private val BundleIds = (Bundle.graphEvidence ++ Bundle.semanticContext).map(_.evidenceId)

  private def auditProv = prov(
    RecordKind.QueryAudit,
    QueryId,
    prompt = Some("synth-v1"),
    model = Some("model-test-v1")
  )

  /** The audit of the answered session. */
  private def answeredAudit: QueryAudit =
    QueryAudit(
      queryId = QueryId,
      sessionId = Some(Sid),
      planHash = QuerySessions.planHash(plan()),
      researcherIds = Vector(R1),
      evidenceBundleId = Some(Bundle.bundleId),
      evidenceIds = BundleIds,
      metricVersions = Vector("metrics-v1"),
      graphRunId = Some(RunIdText),
      stages = Stages,
      totalLatencyMs = 3000,
      verificationStatus = Some(VerificationStatus.Verified),
      verificationCounts = VerificationCounts(1, 0, 0, 0),
      answerHash = Some(QuerySessions.answerHash(Response)),
      abstentionReason = None,
      provenance = auditProv
    )

  /** The audit of a session that failed after planning. */
  private def failedAudit: QueryAudit =
    answeredAudit.copy(
      evidenceBundleId = None,
      evidenceIds = Vector.empty,
      graphRunId = None,
      stages = Stages.take(2),
      totalLatencyMs = 900,
      verificationStatus = None,
      verificationCounts = VerificationCounts(0, 0, 0, 0),
      answerHash = None,
      abstentionReason = Some("the planner model timed out")
    )

  private def newStore(): TtlFakeStore = Fixtures.ttlLedgerStore()

  private def auditItems(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("sk").exists(_.startsWith(QueryAudits.AuditSort)))

  private def planned(s: DynamoStore): SessionRecord =
    val r0 = ok(QuerySessions.begin(s, L, Request, Now)).sessionRecord
    ok(QuerySessions.recordPlan(s, L, r0, plan(), Now + 1)).sessionRecord

  /** Session ANSWERED, with its bundle recorded. */
  private def answered(s: InMemoryDynamoStore): SessionRecord =
    val objects = new InMemoryObjectStore(
      Set(Fixtures.RawBucket, Fixtures.CuratedBucket, Fixtures.ArtifactBucket)
    )
    ok(EvidenceBundles.record(s, objects, L, S3L, Sid, Bundle))
    ok(QuerySessions.recordAnswer(s, L, planned(s), Response, AnswerAt, Now + 2)).sessionRecord

  private def failedAfterPlan(s: DynamoStore): SessionRecord =
    ok(QuerySessions.recordFailure(s, L, planned(s), "model_timeout", Now + 2)).sessionRecord

  private def record(s: DynamoStore, a: QueryAudit, id: String = Sid, now: Long = AuditAt) =
    QueryAudits.recordAudit(s, L, id, a, now)

  /** Refused with this error class and with no write at all. */
  private def refused(s: InMemoryDynamoStore, a: QueryAudit, id: String = Sid, now: Long = AuditAt)(
      check: StorageError => Boolean
  ): Unit =
    val writes = s.writeCount
    val e = err(record(s, a, id, now))
    assert(check(e), s"unexpected error class: $e")
    assert(s.writeCount == writes, "a refused audit must write nothing")
    assert(auditItems(s).isEmpty)

  private def invalid(e: StorageError, text: String): Boolean = e match
    case StorageError.Invalid(_, ps) => ps.exists(_.contains(text))
    case _ => false

  // ------------------------------------------------------------------ happy path and keys

  test("begin, plan, answer, audit, read: one item beside the session with its own sort key") {
    val s = newStore()
    val session = answered(s)
    val writes = s.writeCount
    assert(ok(record(s, answeredAudit)) == DynamoLoadOutcome.Created)
    assert(s.writeCount == writes + 1)
    val items = auditItems(s)
    assert(items.size == 1)
    val item = items.head
    assert(item.str("sessionId").contains(Sid) && item.str("sk").contains(s"audit#v1#$Now"))
    assert(item.num("expiresAt").contains(BigDecimal(session.expiresAt)))
    assert(item.str("recordVersion").contains("dynamodb-query-audit-v1"))
    assert(ok(AuditRecord.fromItem(item)).audit == answeredAudit)
    assert(ok(QueryAudits.getAudit(s, L, Sid, AuditAt)).contains(answeredAudit))
    // the session item is untouched and still decodes as a session
    assert(
      ok(QuerySessions.get(s, L, Sid, AuditAt)).liveRecord.contains(session)
    )
  }

  test("a session with no audit reads as None") {
    val s = newStore()
    answered(s)
    assert(ok(QueryAudits.getAudit(s, L, Sid, AuditAt)).isEmpty)
  }

  test("a failed session after planning takes an abstention audit with no answer hash") {
    val s = newStore()
    failedAfterPlan(s)
    assert(ok(record(s, failedAudit)) == DynamoLoadOutcome.Created)
    assert(ok(QueryAudits.getAudit(s, L, Sid, AuditAt)).contains(failedAudit))
  }

  // ------------------------------------------------------------------ idempotency and conflict

  test("the same audit again is Unchanged and writes nothing") {
    val s = newStore()
    answered(s)
    ok(record(s, answeredAudit))
    val writes = s.writeCount
    assert(ok(record(s, answeredAudit)) == DynamoLoadOutcome.Unchanged)
    assert(s.writeCount == writes && auditItems(s).size == 1)
  }

  test("a lost acknowledgement is recovered as an idempotent replay") {
    val s = newStore()
    answered(s)
    s.injectLostAcknowledgements(1)
    assert(err(record(s, answeredAudit)).isInstanceOf[StorageError.Transient])
    assert(ok(record(s, answeredAudit)) == DynamoLoadOutcome.Unchanged)
  }

  test("a different audit for the same session is ConflictingContent and the first stays") {
    val s = newStore()
    answered(s)
    ok(record(s, answeredAudit))
    val before = auditItems(s)
    val writes = s.writeCount
    val e = err(record(s, answeredAudit.copy(totalLatencyMs = 3001)))
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    assert(s.writeCount == writes && auditItems(s) == before)
    assert(ok(QueryAudits.getAudit(s, L, Sid, AuditAt)).contains(answeredAudit))
  }

  test("two different audits race for one session: exactly one wins, the other conflicts") {
    val s = newStore()
    answered(s)
    val a = answeredAudit
    val b = answeredAudit.copy(totalLatencyMs = 3500)
    val pool = Executors.newFixedThreadPool(2)
    try
      val start = new CountDownLatch(1)
      def task(x: QueryAudit) = new Callable[Either[StorageError, DynamoLoadOutcome]]:
        def call() =
          start.await()
          record(s, x)
      val fa = pool.submit(task(a))
      val fb = pool.submit(task(b))
      start.countDown()
      val results = Vector(fa.get(), fb.get())
      assert(results.count(_ == Right(DynamoLoadOutcome.Created)) == 1)
      assert(results.count(_.left.exists(_.isInstanceOf[StorageError.ConflictingContent])) == 1)
      val winner = ok(QueryAudits.getAudit(s, L, Sid, AuditAt)).get
      assert(Vector(a, b).contains(winner) && auditItems(s).size == 1)
    finally pool.shutdownNow()
  }

  // ------------------------------------------------------------------ cross-checks, zero writes

  test("core validation failure is refused") {
    val s = newStore()
    answered(s)
    refused(s, answeredAudit.copy(planHash = "sha256:abc"))(_.isInstanceOf[StorageError.Invalid])
  }

  test("the audit must carry the session ID, and it must be the session's") {
    val s = newStore()
    answered(s)
    refused(s, answeredAudit.copy(sessionId = None))(invalid(_, "sessionId"))
    refused(s, answeredAudit.copy(sessionId = Some(OtherSid)))(invalid(_, "sessionId"))
  }

  test("queryId and planHash must equal the session's plan") {
    val s = newStore()
    answered(s)
    refused(s, answeredAudit.copy(queryId = qi(902)))(invalid(_, "queryId"))
    refused(s, answeredAudit.copy(planHash = ContentHash.of("another plan")))(
      invalid(_, "planHash")
    )
  }

  test("an answered session: answer hash, bundle, verification and evidence must match") {
    val s = newStore()
    answered(s)
    refused(s, answeredAudit.copy(answerHash = Some(ContentHash.of("another answer"))))(
      invalid(_, "answerHash")
    )
    refused(
      s,
      answeredAudit.copy(evidenceBundleId = Some(standardBundle(qi(902)).bundleId))
    )(invalid(_, "evidenceBundleId"))
    refused(
      s,
      answeredAudit.copy(
        verificationStatus = Some(VerificationStatus.Unsupported),
        verificationCounts = VerificationCounts(0, 0, 1, 0)
      )
    )(invalid(_, "verificationStatus"))
    refused(s, answeredAudit.copy(evidenceIds = BundleIds :+ metric(7).evidenceId))(
      invalid(_, "not in the session's bundle")
    )
  }

  test("a failed session: no answer hash allowed, an abstention reason is required") {
    val s = newStore()
    failedAfterPlan(s)
    refused(
      s,
      failedAudit.copy(
        answerHash = Some(ContentHash.of("an answer")),
        verificationStatus = None
      )
    )(invalid(_, "answerHash"))
    // core's own outcome rule fires first for an audit with neither outcome field
    refused(s, failedAudit.copy(abstentionReason = None))(_.isInstanceOf[StorageError.Invalid])
  }

  test("an audit for a failed session that has an answer hash and a reason is still refused") {
    val s = newStore()
    failedAfterPlan(s)
    refused(
      s,
      failedAudit.copy(answerHash = Some(ContentHash.of("x")), abstentionReason = Some("why"))
    )(invalid(_, "answerHash"))
  }

  test("a session without a plan has nothing to audit") {
    val s = newStore()
    val r0 = ok(QuerySessions.begin(s, L, Request, Now)).sessionRecord
    ok(QuerySessions.recordFailure(s, L, r0, "bad_request", Now + 1))
    refused(s, failedAudit)(invalid(_, "no plan"))
  }

  test("an audit is written after the session is terminal, not before") {
    val s = newStore()
    planned(s)
    refused(s, answeredAudit)(invalid(_, "PLANNED"))
    val s2 = newStore()
    ok(QuerySessions.begin(s2, L, Request, Now))
    refused(s2, answeredAudit)(invalid(_, "RECEIVED"))
  }

  test("no session, or an expired one, is refused") {
    val s = newStore()
    answered(s)
    refused(s, answeredAudit.copy(sessionId = Some(OtherSid)), OtherSid)(
      _.isInstanceOf[StorageError.NotFound]
    )
    refused(s, answeredAudit, Sid, Now + Ttl)(_.isInstanceOf[StorageError.StaleState])
  }

  test("a malformed session ID is refused before any read") {
    val s = newStore()
    refused(s, answeredAudit, "not-a-session")(invalid(_, "sessionId"))
  }

  test("an audit over the storage bounds is refused whole") {
    val s = newStore()
    failedAfterPlan(s)
    refused(
      s,
      failedAudit.copy(abstentionReason = Some("x" * 1025))
    )(invalid(_, "abstentionReason"))
    refused(s, failedAudit.copy(metricVersions = (1 to 17).toVector.map(i => s"metrics-v$i")))(
      invalid(_, "metricVersions")
    )
  }

  // ------------------------------------------------------------------ size

  test("an item over the port's item limit is TooLarge and nothing is written or cut") {
    val full = failedAudit.copy(abstentionReason = Some("x" * 1024))
    val size = ok(
      DynamoRules.itemSize(
        AuditRecord(full, Sid, L.runScope, L.environment, Now + Ttl, Now).toItem,
        DynamoLimits.Default
      )
    )
    val limits = DynamoLimits.Default.copy(maxItemBytes = (size - 1).toInt)
    val s = new TtlFakeStore(Set(Table), limits)
    failedAfterPlan(s)
    val writes = s.writeCount
    err(record(s, full)) match
      case StorageError.TooLarge(_, actual, limit) =>
        assert(actual == size && limit == size - 1)
      case other => fail(s"expected TooLarge, got $other")
    assert(s.writeCount == writes && auditItems(s).isEmpty)
  }

  test("a full-size audit within every bound fits the default 400 KB item limit by a wide margin") {
    val big = answeredAudit.copy(
      researcherIds = Vector(R1),
      abstentionReason = Some("x" * 1024)
    )
    val size = ok(
      DynamoRules.itemSize(
        AuditRecord(big, Sid, L.runScope, L.environment, Now + Ttl, Now).toItem,
        DynamoLimits.Default
      )
    )
    assert(size < 20 * 1024, s"typical audit item is $size bytes")
  }

  // ------------------------------------------------------------------ strict decode

  /** Stores the audit item, plus the live session (created at `Now`) that getAudit reads first. */
  private def stored(s: InMemoryDynamoStore, item: DynamoItem): Unit =
    ok(QuerySessions.begin(s, L, Request, Now))
    ok(QuerySessions.begin(s, L, Request.copy(principal = "user-2", idempotencyKey = "key-2"), Now))
    ok(s.putIfAbsent(Table, item))
    ()

  private def good: DynamoItem =
    AuditRecord(answeredAudit, Sid, L.runScope, L.environment, Now + Ttl, Now).toItem

  /** The item with new JSON and a hash that matches it, so only the content is wrong. */
  private def withJson(json: String): DynamoItem =
    DynamoItem(
      good.attributes ++ Map("auditJson" -> S(json), "auditHash" -> S(ContentHash.of(json)))
    )

  private def readFails(item: DynamoItem, text: String): Unit =
    val s = newStore()
    stored(s, item)
    err(QueryAudits.getAudit(s, L, Sid, AuditAt)) match
      case StorageError.Invalid(_, ps) =>
        assert(ps.exists(_.contains(text)), s"expected a problem with '$text', got $ps")
      case other => fail(s"expected Invalid, got $other")

  test("a stored item is read back exactly") {
    val s = newStore()
    stored(s, good)
    assert(ok(QueryAudits.getAudit(s, L, Sid, AuditAt)).contains(answeredAudit))
  }

  test("an unknown attribute is refused") {
    readFails(DynamoItem(good.attributes + ("extra" -> S("x"))), "unknown attribute")
  }

  test("a missing attribute and a wrong type are refused") {
    readFails(DynamoItem(good.attributes - "auditHash"), "auditHash: is missing")
    readFails(DynamoItem(good.attributes + ("expiresAt" -> S("soon"))), "expiresAt")
  }

  test("a wrong record version is refused") {
    readFails(
      DynamoItem(good.attributes + ("recordVersion" -> S("dynamodb-query-audit-v2"))),
      "recordVersion"
    )
  }

  test("a wrong record kind inside the JSON is refused") {
    val json = good.str("auditJson").get.replace("\"query-audit-v1\"", "\"query-plan-v2\"")
    assert(json != good.str("auditJson").get)
    readFails(withJson(json), "auditJson")
  }

  test("an unknown key inside the JSON is refused") {
    val json = good.str("auditJson").get.replaceFirst("\\{", "{\"answerText\":\"leak\",")
    readFails(withJson(json), "auditJson")
  }

  test("JSON that is not the canonical encoding is refused") {
    val pretty = ujson.write(ujson.read(good.str("auditJson").get), indent = 2)
    readFails(withJson(pretty), "canonical")
  }

  test("a hash that does not match the JSON is refused") {
    readFails(
      DynamoItem(good.attributes + ("auditHash" -> S(ContentHash.of("other")))),
      "does not match auditHash"
    )
  }

  test("an item whose key and content disagree is refused") {
    val other = DynamoItem(good.attributes + ("sessionId" -> S(OtherSid)))
    val s = newStore()
    stored(s, other)
    err(QueryAudits.getAudit(s, L, OtherSid, AuditAt)) match
      case StorageError.Invalid(_, ps) => assert(ps.exists(_.contains("sessionId")))
      case x => fail(s"expected Invalid, got $x")
    readFails(DynamoItem(good.attributes + ("queryId" -> S(qi(902)))), "queryId")
    readFails(
      DynamoItem(good.attributes + ("planHash" -> S(ContentHash.of("p")))),
      "planHash"
    )
  }

  test("an item from another environment or run scope is a ScopeMismatch") {
    val s = newStore()
    stored(s, DynamoItem(good.attributes + ("environment" -> S("staging"))))
    assert(err(QueryAudits.getAudit(s, L, Sid, AuditAt)).isInstanceOf[StorageError.ScopeMismatch])
    val s2 = newStore()
    stored(s2, DynamoItem(good.attributes + ("runScope" -> S("full"))))
    assert(err(QueryAudits.getAudit(s2, L, Sid, AuditAt)).isInstanceOf[StorageError.ScopeMismatch])
  }

  test("an expired audit reads as absent, with the session's rule") {
    val s = newStore()
    stored(s, good)
    assert(ok(QueryAudits.getAudit(s, L, Sid, Now + Ttl - 1)).isDefined)
    assert(ok(QueryAudits.getAudit(s, L, Sid, Now + Ttl)).isEmpty)
  }

  // ------------------------------------------------------------------ incarnations (D-C5)

  private val Later = Now + Ttl + 5

  /** The second incarnation has its own query ID, so its plan, bundle, answer and audit differ. */
  private val Query2 = incarnationOf(Sid, Later)
  private val Bundle2 = standardBundle(Query2)
  private val Response2 = answer(Bundle2)

  private def answeredAudit2: QueryAudit =
    answeredAudit.copy(
      queryId = Query2,
      planHash = QuerySessions.planHash(plan(Query2)),
      evidenceBundleId = Some(Bundle2.bundleId),
      answerHash = Some(QuerySessions.answerHash(Response2)),
      provenance = prov(
        RecordKind.QueryAudit,
        Query2,
        prompt = Some("synth-v1"),
        model = Some("model-test-v1")
      )
    )

  /** A second incarnation of the same (principal, key): begins after the first one expired. */
  private def answeredSecondIncarnation(s: InMemoryDynamoStore): SessionRecord =
    val objects = new InMemoryObjectStore(
      Set(Fixtures.RawBucket, Fixtures.CuratedBucket, Fixtures.ArtifactBucket)
    )
    ok(EvidenceBundles.record(s, objects, L, S3L, Sid, Bundle2))
    val begun = ok(QuerySessions.begin(s, L, Request.copy(requestId = "req-2"), Later))
    assert(begun.isInstanceOf[Begun.Started] && begun.queryId == Query2)
    val planned2 =
      ok(QuerySessions.recordPlan(s, L, begun.sessionRecord, plan(Query2), Later + 1))
    ok(
      QuerySessions.recordAnswer(s, L, planned2.sessionRecord, Response2, AnswerAt, Later + 2)
    ).sessionRecord

  test("two incarnations of one session ID each get their own write-once audit") {
    val s = newStore()
    val first = answered(s)
    assert(ok(record(s, answeredAudit)) == DynamoLoadOutcome.Created)
    val second = answeredSecondIncarnation(s)
    assert(second.createdAt != first.createdAt)
    // Before the fix this was ConflictingContent: the new incarnation's audit has a new expiresAt.
    assert(ok(record(s, answeredAudit2, now = Later + 3)) == DynamoLoadOutcome.Created)
    val keys = auditItems(s).flatMap(_.str("sk")).toSet
    assert(keys == Set(s"audit#v1#${first.createdAt}", s"audit#v1#${second.createdAt}"))
  }

  test("the same incarnation: same audit is Unchanged, a different audit conflicts") {
    val s = newStore()
    answered(s)
    answeredSecondIncarnation(s)
    assert(ok(record(s, answeredAudit2, now = Later + 3)) == DynamoLoadOutcome.Created)
    val writes = s.writeCount
    assert(ok(record(s, answeredAudit2, now = Later + 4)) == DynamoLoadOutcome.Unchanged)
    assert(s.writeCount == writes)
    val e = err(record(s, answeredAudit2.copy(totalLatencyMs = 3001), now = Later + 4))
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    assert(s.writeCount == writes)
  }

  test("a lost acknowledgement in the second incarnation is an idempotent replay") {
    val s = newStore()
    answered(s)
    ok(record(s, answeredAudit))
    answeredSecondIncarnation(s)
    s.injectLostAcknowledgements(1)
    assert(err(record(s, answeredAudit2, now = Later + 3)).isInstanceOf[StorageError.Transient])
    assert(ok(record(s, answeredAudit2, now = Later + 3)) == DynamoLoadOutcome.Unchanged)
  }

  test("getAudit returns the audit of the live generation, never an earlier one") {
    val s = newStore()
    answered(s)
    val firstAudit = answeredAudit
    ok(record(s, firstAudit))
    answeredSecondIncarnation(s)
    // the second incarnation has no audit yet: the first one's must not be returned
    assert(ok(QueryAudits.getAudit(s, L, Sid, Later + 3)).isEmpty)
    val secondAudit = answeredAudit2.copy(totalLatencyMs = 4000)
    ok(record(s, secondAudit, now = Later + 3))
    assert(ok(QueryAudits.getAudit(s, L, Sid, Later + 4)).contains(secondAudit))
    assert(secondAudit != firstAudit)
  }

  test("getAudit reads as absent once the session has expired") {
    val s = newStore()
    answered(s)
    ok(record(s, answeredAudit))
    assert(ok(QueryAudits.getAudit(s, L, Sid, Now + Ttl - 1)).isDefined)
    assert(ok(QueryAudits.getAudit(s, L, Sid, Now + Ttl)).isEmpty)
    assert(ok(QueryAudits.getAudit(s, L, Sid, Now + Ttl + 100)).isEmpty)
  }

  test("an old bare audit#v1 item is not read as an audit") {
    val s = newStore()
    answered(s)
    val bare = DynamoItem(good.attributes + ("sk" -> S("audit#v1")))
    ok(s.putIfAbsent(Table, bare))
    assert(ok(QueryAudits.getAudit(s, L, Sid, AuditAt)).isEmpty)
  }

  test("decoding refuses a malformed generation in the sort key") {
    for sk <- Vector("audit#v1", "audit#v1#", "audit#v1#x", "audit#v1#007", "audit#v1#-1") do
      err(AuditRecord.fromItem(DynamoItem(good.attributes + ("sk" -> S(sk))))) match
        case StorageError.Invalid(_, ps) => assert(ps.exists(_.contains("sk:")), s"$sk: $ps")
        case x => fail(s"expected Invalid for $sk, got $x")
  }

  test("the audit item carries no answer text, prompt or question") {
    val s = newStore()
    answered(s)
    ok(record(s, answeredAudit))
    val all = auditItems(s).head.toString
    assert(!all.contains(Response.summary))
    assert(!all.contains(plan().question))
    assert(!auditItems(s).head.attributes.keySet.exists(k => k.toLowerCase.contains("question")))
  }
