package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.QueryBounds
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.*
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*
import scholarchain.storage.s3.InMemoryObjectStore

/** The session as the asynchronous job (P-2, P-3, Phase 10): queued, running with a stage,
  * completed with the answer location, failed with a typed code; timestamps; monotonic, conditional
  * and idempotent transitions; and what `/v1/explain/{queryId}` can read.
  */
class QuerySessionJobStateSpec extends AnyFunSuite:
  import EvidenceFixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val L = Fixtures.ledgerLayout()
  private val S3L = Fixtures.layout()
  private val Now = 1_750_000_000L
  private val Ttl = 3600L
  private val Sid = ok(QuerySessions.sessionIdFor("user-1", "key-1"))
  private val AnswerAt = "s3://sc-test-artifacts/answers/qry-test-1.json"

  private val Request = SessionRequest(
    "user-1",
    "key-1",
    "req-1",
    ContentHash.of("request one"),
    QueryBounds(100, 30, 6),
    Map("tokens" -> 4000L),
    Ttl
  )

  private def started(s: DynamoStore): SessionRecord =
    ok(QuerySessions.begin(s, L, Request, Now)) match
      case Begun.Started(r) => r
      case other => fail(s"expected Started, got $other")

  private def stored(s: DynamoStore, now: Long = Now + 1): SessionRecord =
    ok(QuerySessions.get(s, L, Sid, now)).liveRecord.getOrElse(fail("session is not live"))

  private def stage(s: DynamoStore, r: SessionRecord, st: QueryStage, now: Long) =
    ok(QuerySessions.recordStage(s, L, r, st, now))

  private def withBundle(s: DynamoStore): EvidenceBundle =
    val b = standardBundle()
    val objects = new InMemoryObjectStore(
      Set(Fixtures.RawBucket, Fixtures.CuratedBucket, Fixtures.ArtifactBucket)
    )
    ok(EvidenceBundles.record(s, objects, L, S3L, Sid, b))
    b

  // ------------------------------------------------------------------ the job lifecycle

  test("probe P-2: queued, running with a stage, completed with the answer location") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r0 = started(s)
    assert(r0.phase == JobPhase.Queued && r0.status == SessionStatus.Received)
    assert(r0.stage.isEmpty && r0.updatedAt.isEmpty && r0.lastChange == Now)

    val t1 = stage(s, r0, QueryStage.Resolve, Now + 1)
    val r1 = t1.sessionRecord
    assert(t1.isInstanceOf[Transition.Applied])
    assert(r1.phase == JobPhase.Running && r1.status == SessionStatus.Received)
    assert(
      r1.stage.contains(QueryStage.Resolve) && r1.version == 2 && r1.updatedAt.contains(Now + 1)
    )

    val r2 = ok(QuerySessions.recordPlan(s, L, r1, plan(), Now + 2)).sessionRecord
    assert(r2.phase == JobPhase.Running && r2.status == SessionStatus.Planned)
    assert(r2.stage.contains(QueryStage.Resolve), "the stage survives the status change")
    assert(r2.version == 3 && r2.lastChange == Now + 2)

    val r3 = stage(s, r2, QueryStage.Retrieve, Now + 3).sessionRecord
    val r4 = stage(s, r3, QueryStage.Synthesize, Now + 4).sessionRecord
    assert(r4.status == SessionStatus.Planned && r4.stage.contains(QueryStage.Synthesize))

    val r5 = ok(QuerySessions.recordAnswer(s, L, r4, answer(b), AnswerAt, Now + 5)).sessionRecord
    assert(r5.phase == JobPhase.Completed && r5.phase.isFinal)
    assert(r5.answer.exists(a => a.location == AnswerAt && a.bundleId == b.bundleId))
    assert(r5.stage.contains(QueryStage.Synthesize) && r5.updatedAt.contains(Now + 5))
    assert(r5.createdAt == Now && r5.expiresAt == Now + Ttl, "the other timestamps are unchanged")
    assert(stored(s) == r5, "what a job-status read sees is what the last transition returned")
  }

  test("a failed job carries a typed error code, the last stage and the failure time") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = stage(s, started(s), QueryStage.Resolve, Now + 1).sessionRecord
    val failed = ok(QuerySessions.recordFailure(s, L, r1, "model_timeout", Now + 7)).sessionRecord
    assert(failed.phase == JobPhase.Failed && failed.phase.isFinal)
    assert(failed.failureCode.contains("model_timeout") && failed.answer.isEmpty)
    assert(failed.stage.contains(QueryStage.Resolve) && failed.updatedAt.contains(Now + 7))
    assert(stored(s) == failed)
    assert(err(QuerySessions.recordFailure(
      s,
      L,
      r1,
      "not a code!",
      Now + 8
    )).isInstanceOf[StorageError.InvalidArgument])
  }

  test("the job ID is the session ID: derived from the principal and the Idempotency-Key") {
    val s = Fixtures.ttlLedgerStore()
    assert(started(s).sessionId == Sid)
  }

  // ------------------------------------------------------------------ monotonic

  test("a stage only moves forward: an earlier stage is refused, the same stage is a no-op") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = stage(s, started(s), QueryStage.Retrieve, Now + 1).sessionRecord
    val writes = s.writeCount
    val before = s.items(ok(L.querySessionTable))
    assert(err(QuerySessions.recordStage(
      s,
      L,
      r1,
      QueryStage.Resolve,
      Now + 2
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(QuerySessions.recordStage(
      s,
      L,
      r1,
      QueryStage.Plan,
      Now + 2
    )).isInstanceOf[StorageError.InvalidArgument])
    ok(QuerySessions.recordStage(s, L, r1, QueryStage.Retrieve, Now + 2)) match
      case Transition.AlreadyApplied(r) => assert(r == r1)
      case other => fail(s"expected AlreadyApplied, got $other")
    assert(s.writeCount == writes && s.items(ok(L.querySessionTable)) == before)
    // skipping a stage forward is fine: a stage that did not run is simply not reported
    assert(stage(s, r1, QueryStage.Verify, Now + 3).sessionRecord.stage.contains(QueryStage.Verify))
  }

  test("updatedAt never moves backwards, even with a clock that is behind") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = stage(s, started(s), QueryStage.Resolve, Now + 10).sessionRecord
    val r2 = ok(QuerySessions.recordPlan(s, L, r1, plan(), Now + 3)).sessionRecord
    assert(r2.updatedAt.contains(Now + 10) && r2.version == 3)
  }

  test("a final session accepts no stage, no plan, no answer and no second failure") {
    val s = Fixtures.ttlLedgerStore()
    val b = withBundle(s)
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val done = ok(QuerySessions.recordAnswer(s, L, r1, answer(b), AnswerAt, Now + 2)).sessionRecord
    val failed = {
      val s2 = Fixtures.ttlLedgerStore()
      ok(QuerySessions.recordFailure(s2, L, started(s2), "boom", Now + 1)).sessionRecord -> s2
    }
    val writes = s.writeCount
    Vector(
      "stage after answered" -> QuerySessions.recordStage(s, L, done, QueryStage.Verify, Now + 3),
      "failure after answered" -> QuerySessions.recordFailure(s, L, done, "boom", Now + 3),
      "plan after answered" -> QuerySessions.recordPlan(s, L, done, plan(), Now + 3),
      "answer after answered" -> QuerySessions.recordAnswer(
        s,
        L,
        done,
        answer(b),
        AnswerAt,
        Now + 3
      )
    ).foreach((label, r) => assert(err(r).isInstanceOf[StorageError.InvalidArgument], label))
    val (failedRec, s2) = failed
    val w2 = s2.writeCount
    Vector(
      "stage after failed" -> QuerySessions.recordStage(
        s2,
        L,
        failedRec,
        QueryStage.Verify,
        Now + 3
      ),
      "plan after failed" -> QuerySessions.recordPlan(s2, L, failedRec, plan(), Now + 3),
      "second failure" -> QuerySessions.recordFailure(s2, L, failedRec, "again", Now + 3)
    ).foreach((label, r) => assert(err(r).isInstanceOf[StorageError.InvalidArgument], label))
    assert(s.writeCount == writes && s2.writeCount == w2, "refused with zero writes")
  }

  test("a stage report on an expired session is refused") {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    val writes = s.writeCount
    val e = err(QuerySessions.recordStage(s, L, r0, QueryStage.Resolve, Now + Ttl))
    assert(e.isInstanceOf[StorageError.StaleState], e.message)
    assert(s.writeCount == writes)
  }

  // ------------------------------------------------------------------ conditional and idempotent

  test(
    "two writers from the same version: one wins, the loser is stale, an identical one is a no-op"
  ) {
    val s = Fixtures.ttlLedgerStore()
    val r0 = started(s)
    val a = stage(s, r0, QueryStage.Resolve, Now + 1)
    assert(a.isInstanceOf[Transition.Applied])
    val writes = s.writeCount
    // another stage from the stale copy: the stored version moved on
    assert(err(QuerySessions.recordStage(
      s,
      L,
      r0,
      QueryStage.Plan,
      Now + 2
    )).isInstanceOf[StorageError.StaleState])
    // a failure from the stale copy is stale too
    assert(err(QuerySessions.recordFailure(
      s,
      L,
      r0,
      "boom",
      Now + 2
    )).isInstanceOf[StorageError.StaleState])
    // the same stage from the stale copy is the first writer's change: recognised, not applied twice
    stage(s, r0, QueryStage.Resolve, Now + 2) match
      case Transition.AlreadyApplied(r) => assert(r == a.sessionRecord)
      case other => fail(s"expected AlreadyApplied, got $other")
    assert(s.writeCount == writes)
    assert(stored(s) == a.sessionRecord, "the later clock did not change updatedAt")
  }

  test(
    "a lost acknowledgement is recognised: inside one call by the retrying store, across calls by the values"
  ) {
    val inner = Fixtures.ttlLedgerStore()
    val r = new RetryingDynamoStore(inner, RetryPolicy.NoWait)
    val r0 = started(r)
    inner.injectLostAcknowledgements(1)
    val t = stage(r, r0, QueryStage.Resolve, Now + 1)
    assert(t.isInstanceOf[Transition.Applied] && r.retries == 1 && r.recognisedWrites == 1)
    assert(stored(inner).version == 2)
    // the caller never saw the answer and calls again later with the same copy and a later clock
    stage(r, r0, QueryStage.Resolve, Now + 50) match
      case Transition.AlreadyApplied(x) => assert(x.version == 2 && x.updatedAt.contains(Now + 1))
      case other => fail(s"expected AlreadyApplied, got $other")
    assert(stored(inner).version == 2, "applied once")
  }

  test("the same lost-acknowledgement rule holds for the final transitions") {
    val inner = Fixtures.ttlLedgerStore()
    val r0 = started(inner)
    val f1 = ok(QuerySessions.recordFailure(inner, L, r0, "boom", Now + 1))
    assert(f1.isInstanceOf[Transition.Applied])
    ok(QuerySessions.recordFailure(inner, L, r0, "boom", Now + 90)) match
      case Transition.AlreadyApplied(x) => assert(x.updatedAt.contains(Now + 1))
      case other => fail(s"expected AlreadyApplied, got $other")
    // a different code from the stale copy is a conflict, not a recognition
    assert(err(QuerySessions.recordFailure(
      inner,
      L,
      r0,
      "other",
      Now + 90
    )).isInstanceOf[StorageError.StaleState])
  }

  // ------------------------------------------------------------------ serialization

  test("a session with a stage and a timestamp survives toItem and fromItem") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = ok(QuerySessions.recordPlan(
      s,
      L,
      stage(s, started(s), QueryStage.Resolve, Now + 1).sessionRecord,
      plan(),
      Now + 2
    )).sessionRecord
    val item = s.items(ok(L.querySessionTable)).find(_.str("sessionId").contains(Sid)).get
    assert(
      item.str("stage").contains("RESOLVE") && item.num("updatedAt").contains(BigDecimal(Now + 2))
    )
    assert(ok(SessionRecord.fromItem(item)) == r1)
    assert(ok(SessionRecord.fromItem(r1.toItem)) == r1)
  }

  test("a session item written before the new attributes still reads, with the defaults") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val legacy = DynamoItem(
      r1.toItem.attributes -- Vector("stage", "updatedAt", "planOperations", "planWindows")
    )
    val read = ok(SessionRecord.fromItem(legacy))
    assert(read.stage.isEmpty && read.updatedAt.isEmpty && read.lastChange == Now)
    assert(read.plan.exists(p => p.operations.isEmpty && p.windows.isEmpty))
    assert(read.phase == JobPhase.Running)
  }

  test("a stage, timestamp or plan summary that breaks its rule makes the item unreadable") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = ok(QuerySessions.recordPlan(
      s,
      L,
      stage(s, started(s), QueryStage.Resolve, Now + 1).sessionRecord,
      plan(),
      Now + 2
    )).sessionRecord
    val attrs = r1.toItem.attributes
    def item(m: Map[String, AttrValue]) = DynamoItem(m)
    val bad = Vector(
      "unknown stage" -> item(attrs + ("stage" -> S("THINKING"))),
      "stage as number" -> item(attrs + ("stage" -> AttrValue.n(1))),
      "updatedAt before createdAt" -> item(attrs + ("updatedAt" -> AttrValue.n(Now - 1))),
      "updatedAt as text" -> item(attrs + ("updatedAt" -> S("later"))),
      "updatedAt out of range" -> item(
        attrs + ("updatedAt" -> AttrValue.n(QuerySessions.Bounds.MaxEpochSeconds + 1))
      ),
      "unknown operation" -> item(
        attrs + ("planOperations" -> AttrValue.L(Vector(S("DROP_TABLE"))))
      ),
      "operations not a list" -> item(attrs + ("planOperations" -> S("x"))),
      "too many operations" -> item(
        attrs + ("planOperations" -> AttrValue.L(Vector.fill(17)(S("DIRECT_COAUTHORS"))))
      ),
      "bad window key" -> item(attrs + ("planWindows" -> AttrValue.L(Vector(S("2015"))))),
      "too many windows" -> item(
        attrs + ("planWindows" -> AttrValue.L(Vector.fill(9)(S("2015-2019"))))
      ),
      "plan summary without a plan" -> item(
        (attrs -- Vector(
          "queryId",
          "planVersion",
          "planHash",
          "planGraphLimit",
          "planVectorLimit",
          "planMaxPathDepth",
          "planRunId",
          "planSnapshot",
          "planPromptVersion",
          "planModelVersion"
        ))
      )
    )
    bad.foreach((n, i) => assert(SessionRecord.fromItem(i).isLeft, n))
    // the PLANNED shape also needs its plan: dropping the status-dependent data is refused too
    assert(SessionRecord.fromItem(item(attrs + ("status" -> S("ANSWERED")))).isLeft)
  }

  test("the plan summary names the operations and windows, never the question") {
    val s = Fixtures.ttlLedgerStore()
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val p = r1.plan.get
    assert(p.operations == Vector("RESEARCHER_RANKING", "BRIDGE_RANKING"))
    assert(p.windows == Vector("2015-2026"))
    assert(!r1.toItem.toString.contains("most distinct coauthors"))
  }

  // ------------------------------------------------------------------ what /v1/explain/{queryId} reads

  private def audit(b: EvidenceBundle, response: AnswerResponse): QueryAudit =
    def st(q: QueryStage, model: Boolean, ms: Long) = StageAudit(
      q,
      ms,
      0,
      Option.when(model)(100),
      Option.when(model)(20),
      Option.when(model)("model-test-v1"),
      Option.when(model)("2024-05"),
      Option.when(model)("synth-v1"),
      Option.when(model)("answer-schema-v1")
    )
    QueryAudit(
      queryId = QueryId,
      sessionId = Some(Sid),
      planHash = QuerySessions.planHash(plan()),
      researcherIds = Vector(R1),
      evidenceBundleId = Some(b.bundleId),
      evidenceIds = (b.graphEvidence ++ b.semanticContext).map(_.evidenceId),
      metricVersions = Vector("metrics-v1"),
      graphRunId = Some(RunIdText),
      stages = Vector(
        st(QueryStage.Resolve, false, 10),
        st(QueryStage.Plan, true, 800),
        st(QueryStage.Retrieve, false, 30),
        st(QueryStage.Synthesize, true, 2000),
        st(QueryStage.Verify, true, 40)
      ),
      totalLatencyMs = 3000,
      verificationStatus = Some(VerificationStatus.Verified),
      verificationCounts = VerificationCounts(1, 0, 0, 0),
      answerHash = Some(QuerySessions.answerHash(response)),
      abstentionReason = None,
      provenance =
        prov(
          RecordKind.QueryAudit,
          QueryId,
          prompt = Some("synth-v1"),
          model = Some("model-test-v1")
        )
    )

  test("probe P-3: the session and the audit, read by session ID, hold everything explain needs") {
    val s = Fixtures.ttlLedgerStore()
    val objects = new InMemoryObjectStore(
      Set(Fixtures.RawBucket, Fixtures.CuratedBucket, Fixtures.ArtifactBucket)
    )
    val b = standardBundle()
    ok(EvidenceBundles.record(s, objects, L, S3L, Sid, b))
    val r1 = ok(QuerySessions.recordPlan(s, L, started(s), plan(), Now + 1)).sessionRecord
    val response = answer(b)
    ok(QuerySessions.recordAnswer(s, L, r1, response, AnswerAt, Now + 2))
    ok(QueryAudits.recordAudit(s, L, Sid, audit(b, response), Now + 3))

    // the session: principal (for scoping), plan reference, answer reference, versions, timestamps
    val session = stored(s, Now + 4)
    assert(session.principal == "user-1" && session.sessionId == Sid)
    val plan0 = session.plan.get
    assert(plan0.queryId == QueryId && plan0.planHash == QuerySessions.planHash(plan()))
    assert(plan0.planVersion.nonEmpty && plan0.promptVersion.contains("planner-v1"))
    assert(plan0.modelVersion.contains("model-test-v1") && plan0.runId == RunIdText)
    assert(plan0.operations.nonEmpty && plan0.windows == Vector("2015-2026"))
    val ans = session.answer.get
    assert(ans.promptVersion == "synth-v1" && ans.modelVersion == "model-test-v1")
    assert(ans.verification == VerificationStatus.Verified && ans.bundleId == b.bundleId)
    assert(session.createdAt == Now && session.lastChange == Now + 2)

    // the audit, by the same ID: stages, evidence IDs, counters and verification
    val a = ok(QueryAudits.getAudit(s, L, Sid, Now + 4)).get
    assert(a.stages.map(_.stage) == QueryStage.values.toVector)
    assert(a.stages.forall(x => x.latencyMs >= 0 && x.retryCount >= 0))
    assert(a.stages.filter(_.stage.mayUseModel).forall(x =>
      x.inputTokens.isDefined && x.promptVersion.isDefined
    ))
    assert(a.evidenceIds == (b.graphEvidence ++ b.semanticContext).map(_.evidenceId))
    assert(
      a.verificationCounts.total == 1 && a.verificationStatus.contains(VerificationStatus.Verified)
    )
    assert(a.metricVersions == Vector("metrics-v1") && a.graphRunId.contains(RunIdText))

    // score components: the bundle behind the answer, integrity-checked
    val loaded = ok(EvidenceBundles.load(s, objects, L, S3L, ans.bundleId)).get
    assert(loaded.graphEvidence.exists(e =>
      e.score.contains(0.93) && e.attributes("confidence") == "0.93"
    ))
    assert(loaded.graphEvidence.exists(_.attributes.contains("metric")))
    // each cited evidence ID resolves through the index for the owner and for nobody else
    val cited = response.claims.flatMap(_.evidenceIds).head
    assert(ok(EvidenceIndex.get(
      s,
      objects,
      L,
      S3L,
      cited,
      "user-1",
      Now + 4
    )).isInstanceOf[EvidenceLookup.Found])
    assert(ok(EvidenceIndex.get(
      s,
      objects,
      L,
      S3L,
      cited,
      "user-2",
      Now + 4
    )) == EvidenceLookup.NotFound)
  }
