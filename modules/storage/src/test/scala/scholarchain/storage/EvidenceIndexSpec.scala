package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.QueryBounds
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{EvidenceBundle, RunScope}
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*
import scholarchain.storage.s3.InMemoryObjectStore

/** The evidence index (P-4, Phase 10): evidence ID to bundle, in the bundle table, write-once. */
class EvidenceIndexSpec extends AnyFunSuite:
  import EvidenceFixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val L = Fixtures.ledgerLayout()
  private val S3L = Fixtures.layout()
  private val Table = ok(L.evidenceBundleTable)
  private val Now = 1_750_000_000L
  private val Ttl = 3600L

  private def indexItems(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("recordVersion").contains(EvidenceIndex.Version))

  private def bundleItems(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("recordVersion").contains(EvidenceBundles.Version))

  private def request(principal: String, key: String) = SessionRequest(
    principal,
    key,
    s"req-$key",
    ContentHash.of(s"request $key"),
    QueryBounds(100, 30, 6),
    Map("tokens" -> 4000L),
    Ttl
  )

  /** Starts the session of (principal, key) and returns its ID. */
  private def session(s: DynamoStore, principal: String, key: String, now: Long = Now): String =
    ok(QuerySessions.begin(s, L, request(principal, key), now)).sessionRecord.sessionId

  private def record(s: DynamoStore, o: InMemoryObjectStore, b: EvidenceBundle, sid: String) =
    EvidenceBundles.record(s, o, L, S3L, sid, b)

  private def get(
      s: DynamoStore,
      o: InMemoryObjectStore,
      evidenceId: String,
      principal: String,
      now: Long = Now + 10
  ) = EvidenceIndex.get(s, o, L, S3L, evidenceId, principal, now)

  private val Standard = standardBundle()
  private val ChunkId = Standard.semanticContext.head.evidenceId
  private val MetricId = Standard.graphEvidence.head.evidenceId
  private val AllIds = (Standard.graphEvidence ++ Standard.semanticContext).map(_.evidenceId)

  // ------------------------------------------------------------------ shape

  test(
    "probe P-4: recording a bundle writes one write-once index item per evidence ID, and get reads it back"
  ) {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    val r = ok(record(s, o, Standard, sid))
    assert(r.indexOutcome == DynamoLoadOutcome.Created && r.outcome == DynamoLoadOutcome.Created)

    val items = indexItems(s)
    assert(items.size == 4 && bundleItems(s).size == 1, "one index item per evidence ID")
    items.foreach { i =>
      // explicit keys, in the bundle table's own key attributes, under a distinct prefix
      assert(i.str("bundleId").exists(_.startsWith("evidx#v1#ev:v1:")))
      assert(i.str("sk").contains("bundle#" + Standard.bundleId))
      assert(i.str("targetBundleId").contains(Standard.bundleId))
      assert(i.str("originSessionId").contains(sid) && i.str("queryId").contains(QueryId))
      // compact: no text, no copy of the item, no TTL
      assert(!i.toString.contains(ChunkText))
      assert(!i.attributes.contains("expiresAt") && !i.attributes.contains("ttl"), "no TTL")
      assert(!i.attributes.contains("graphEvidence") && !i.attributes.contains("provenance"))
      assert(ok(DynamoRules.itemSize(i, s.limits)) < 1024)
    }
    assert(items.map(_.str("evidenceId").get).toSet == AllIds.toSet)

    val found = ok(get(s, o, ChunkId, "user-1")) match
      case EvidenceLookup.Found(v) => v
      case other => fail(s"expected Found, got $other")
    assert(found.bundleId == Standard.bundleId && found.sessionId == sid)
    assert(found.queryId == QueryId && found.list == EvidenceList.Semantic && found.position == 0)
    // the single item with its text and full provenance, read through the integrity-checked load
    assert(found.item == Standard.semanticContext.head)
    assert(found.item.text.contains(ChunkText) && found.item.provenance.modelVersion.isDefined)
    val metric = ok(get(s, o, MetricId, "user-1")) match
      case EvidenceLookup.Found(v) => v
      case other => fail(s"expected Found, got $other")
    assert(metric.list == EvidenceList.Graph && metric.item == Standard.graphEvidence.head)
  }

  test("an unknown evidence ID is NotFound; a malformed one or a bad principal is refused") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    ok(record(s, o, Standard, sid))
    val unknown = standardBundle().graphEvidence.head.evidenceId.dropRight(1) +
      (if MetricId.last == 'a' then "b" else "a")
    assert(ok(get(s, o, unknown, "user-1")) == EvidenceLookup.NotFound)
    Seq("", "not-an-evidence-id", "evb:v1:" + "0" * 32, "x' OR 1=1").foreach { bad =>
      assert(err(get(s, o, bad, "user-1")).isInstanceOf[StorageError.InvalidArgument], bad)
    }
    assert(err(get(s, o, ChunkId, "bad principal")).isInstanceOf[StorageError.InvalidArgument])
    assert(err(get(s, o, ChunkId, "user-1", -1)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("the index keys cannot collide with a bundle item, and getRecord never reads one") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    ok(record(s, o, Standard, session(s, "user-1", "key-1")))
    val pk = EvidenceIndex.partitionOf(ChunkId)
    assert(!scholarchain.core.ids.BundleId.isValid(pk))
    assert(err(EvidenceBundles.getRecord(s, L, pk)).isInstanceOf[StorageError.InvalidArgument])
    assert(ok(EvidenceBundles.getRecord(s, L, Standard.bundleId)).isDefined)
  }

  // ------------------------------------------------------------------ idempotency and conflicts

  test("recording the same bundle again writes nothing and reports Unchanged") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    ok(record(s, o, Standard, sid))
    val before = indexItems(s)
    val writes = s.writeCount
    val again = ok(record(s, o, Standard, sid))
    assert(
      again.indexOutcome == DynamoLoadOutcome.Unchanged && again.outcome == DynamoLoadOutcome.Unchanged
    )
    assert(s.writeCount == writes && indexItems(s) == before)
  }

  test(
    "an index item that already maps the evidence to different content is a conflict; nothing is overwritten"
  ) {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    ok(record(s, o, Standard, sid))
    val key = EvidenceIndex.key(ChunkId, Standard.bundleId)
    ok(s.update(
      Table,
      key,
      Map("itemHash" -> S(ContentHash.of("other"))),
      Condition.AttributeExists("bundleId")
    ))
    val before = s.items(Table)
    val e = err(record(s, o, Standard, sid))
    assert(e.isInstanceOf[StorageError.ConflictingContent], e.message)
    assert(s.items(Table) == before, "nothing was overwritten")
    // and the lookup no longer trusts that item
    assert(err(get(s, o, ChunkId, "user-1")).isInstanceOf[StorageError.IntegrityFailure])
  }

  test("a crash after the bundle item and before the index is repaired by a rerun") {
    val inner = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(inner, "user-1", "key-1")
    intercept[SimulatedCrash](record(new CrashOnIndexPut(inner), o, Standard, sid))
    assert(bundleItems(inner).size == 1 && indexItems(inner).isEmpty)
    assert(ok(get(inner, o, ChunkId, "user-1")) == EvidenceLookup.NotFound, "not indexed yet")
    val before = inner.writeCount
    val rerun = ok(record(inner, o, Standard, sid))
    assert(rerun.itemOutcome == DynamoLoadOutcome.Unchanged)
    assert(rerun.indexOutcome == DynamoLoadOutcome.Created)
    assert(inner.writeCount == before + 4 && indexItems(inner).size == 4)
    assert(ok(get(inner, o, ChunkId, "user-1")).isInstanceOf[EvidenceLookup.Found])
  }

  test("lost acknowledgements on the bundle and index writes are recognised on retry") {
    val s = Fixtures.ledgerStore()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    ok(LedgerScope.verifyOrClaimIn(
      r,
      Table,
      scholarchain.core.config.DeploymentEnvironment.Dev,
      RunScope.Bounded
    ))
    s.injectLostAcknowledgements(5) // the bundle item and the four index items
    val rep = ok(record(r, o, Standard, sid))
    assert(
      rep.itemOutcome == DynamoLoadOutcome.Unchanged && rep.indexOutcome == DynamoLoadOutcome.Unchanged
    )
    assert(r.retries == 5 && indexItems(s).size == 4 && bundleItems(s).size == 1)
  }

  test("concurrent identical records write each index item once") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
    val start = new java.util.concurrent.CountDownLatch(1)
    val results =
      try
        val fs = (1 to 8).map(_ =>
          pool.submit(new java.util.concurrent.Callable[Either[StorageError, BundleReport]]:
            def call() =
              start.await()
              record(s, o, Standard, sid))
        )
        start.countDown()
        fs.map(_.get()).toVector
      finally pool.shutdownNow()
    results.foreach(ok)
    assert(indexItems(s).size == 4 && bundleItems(s).size == 1)
  }

  // ------------------------------------------------------------------ the same evidence in several bundles

  test(
    "the same evidence in bundles of two principals: each caller gets its own bundle, a third gets NotFound"
  ) {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid1 = session(s, "user-1", "key-1")
    val sid2 = session(s, "user-2", "key-2")
    val b1 = standardBundle("qry-one")
    val b2 = standardBundle("qry-two")
    assert(b1.bundleId != b2.bundleId && b1.graphEvidence.map(_.evidenceId) == b2.graphEvidence.map(
      _.evidenceId
    ))
    ok(record(s, o, b1, sid1))
    ok(record(s, o, b2, sid2))
    assert(indexItems(s).size == 8)
    val pointers = ok(EvidenceIndex.bundlesOf(s, L, ChunkId))
    assert(pointers.map(_.bundleId) == Vector(b1.bundleId, b2.bundleId).sorted)
    assert(pointers.map(_.sessionId).toSet == Set(sid1, sid2))
    def bundleFor(principal: String) = ok(get(s, o, ChunkId, principal)) match
      case EvidenceLookup.Found(v) => Some(v.bundleId)
      case EvidenceLookup.NotFound => None
      case other => fail(s"unexpected $other")
    assert(bundleFor("user-1").contains(b1.bundleId))
    assert(bundleFor("user-2").contains(b2.bundleId))
    assert(bundleFor("user-3").isEmpty, "a principal with no session of its own sees nothing")
  }

  test(
    "an expired session of the caller is Expired; other callers still see NotFound; a live one wins"
  ) {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid1 = session(s, "user-1", "key-1")
    ok(record(s, o, Standard, sid1))
    // before the end of the retention
    assert(ok(get(s, o, ChunkId, "user-1", Now + Ttl - 1)).isInstanceOf[EvidenceLookup.Found])
    // at expiresAt (the one definition: expiresAt <= now) the owner is told, nobody else
    assert(ok(get(s, o, ChunkId, "user-1", Now + Ttl)) == EvidenceLookup.Expired(
      Standard.bundleId,
      sid1
    ))
    assert(ok(get(s, o, ChunkId, "user-2", Now + Ttl)) == EvidenceLookup.NotFound)
    // the same caller has a newer live session whose bundle holds the same evidence: it is served
    val later = Now + Ttl + 100
    val sid1b = session(s, "user-1", "key-1b", later)
    val b2 = standardBundle("qry-later")
    ok(record(s, o, b2, sid1b))
    ok(get(s, o, ChunkId, "user-1", later + 1)) match
      case EvidenceLookup.Found(v) => assert(v.bundleId == b2.bundleId && v.sessionId == sid1b)
      case other => fail(s"expected the live session's bundle, got $other")
  }

  test("a pointer whose session is gone shows nothing to anyone") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    // the recording session was never stored (or was removed by TTL): its principal is unknown
    val ghost = ok(QuerySessions.sessionIdFor("ghost", "key-g"))
    ok(record(s, o, Standard, ghost))
    assert(ok(get(s, o, ChunkId, "ghost")) == EvidenceLookup.NotFound)
    assert(ok(get(s, o, ChunkId, "user-1")) == EvidenceLookup.NotFound)
  }

  // ------------------------------------------------------------------ bounds

  test(
    "an evidence ID is indexed in at most MaxBundlesPerEvidence bundles; the next bundle is refused before any write"
  ) {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    val max = EvidenceIndex.Bounds.MaxBundlesPerEvidence
    (1 to max).foreach(i => ok(record(s, o, standardBundle(s"qry-$i"), sid)))
    assert(ok(EvidenceIndex.bundlesOf(s, L, ChunkId)).size == max)
    val writes = s.writeCount
    val owrites = o.writeCount
    val e = err(record(s, o, standardBundle(s"qry-${max + 1}"), sid))
    assert(e.isInstanceOf[StorageError.TooLarge], e.message)
    assert(s.writeCount == writes && o.writeCount == owrites, "zero writes")
    // a bundle that is already indexed is still Unchanged at the bound
    assert(ok(record(s, o, standardBundle("qry-1"), sid)).outcome == DynamoLoadOutcome.Unchanged)
    // the bundle bound of core's evidence count still applies
    assert(EvidenceBundles.Bounds.MaxEvidenceItems == 128)
  }

  test("a bundle of the maximum evidence count writes one small index item per ID") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val sid = session(s, "user-1", "key-1")
    val items = (1 to EvidenceBundles.Bounds.MaxEvidenceItems).map(n => metric(n)).toVector
    val b = bundleOf(QueryId, items, Vector.empty)
    ok(record(s, o, b, sid))
    assert(indexItems(s).size == 128)
    assert(indexItems(s).forall(i => ok(DynamoRules.itemSize(i, s.limits)) < 1024))
  }

  // ------------------------------------------------------------------ integrity on read

  test("a lookup refuses an index item that no longer describes the stored bundle") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    ok(record(s, o, Standard, session(s, "user-1", "key-1")))
    val key = EvidenceIndex.key(ChunkId, Standard.bundleId)
    ok(s.update(
      Table,
      key,
      Map("position" -> AttrValue.n(1)),
      Condition.AttributeExists("bundleId")
    ))
    assert(err(get(s, o, ChunkId, "user-1")).isInstanceOf[StorageError.IntegrityFailure])
    ok(s.update(
      Table,
      key,
      Map("position" -> AttrValue.n(200)),
      Condition.AttributeExists("bundleId")
    ))
    // 200 is refused on read by the item rules (it is over the bundle bound), never served
    assert(err(get(s, o, ChunkId, "user-1")).isInstanceOf[StorageError.Invalid])
  }

  test(
    "a lookup refuses a bundle object whose bytes differ from the record, and reports a missing one"
  ) {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    ok(record(s, o, Standard, session(s, "user-1", "key-1")))
    val tampered = Fixtures.targetStore()
    Fixtures.write(tampered, ok(S3L.evidenceBundle(Standard.bundleId)), "{\"tampered\":true}")
    assert(err(get(s, tampered, ChunkId, "user-1")).isInstanceOf[StorageError.IntegrityFailure])
    assert(err(get(
      s,
      Fixtures.targetStore(),
      ChunkId,
      "user-1"
    )).isInstanceOf[StorageError.NotFound])
  }

  test("an index item of another scope is refused, never skipped") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    ok(record(s, o, Standard, session(s, "user-1", "key-1")))
    val foreign = ok(EvidenceIndex.bundlesOf(s, L, ChunkId)).head.copy(
      bundleId = standardBundle("qry-foreign").bundleId,
      runScope = RunScope.Full
    )
    ok(s.putIfAbsent(Table, foreign.toItem))
    assert(err(EvidenceIndex.bundlesOf(s, L, ChunkId)).isInstanceOf[StorageError.ScopeMismatch])
  }

  test("bounded and full deployments keep separate indexes") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val full = Fixtures.ledgerLayout(RunScope.Full)
    ok(EvidenceBundles.record(
      s,
      o,
      full,
      Fixtures.layout(scope = RunScope.Full),
      ok(QuerySessions.sessionIdFor("user-1", "key-1")),
      Standard
    ))
    assert(ok(EvidenceIndex.bundlesOf(s, L, ChunkId)).isEmpty)
    assert(ok(EvidenceIndex.bundlesOf(s, full, ChunkId)).size == 1)
  }

  // ------------------------------------------------------------------ serialization

  private val RecordOne: EvidenceIndexRecord =
    EvidenceIndex.recordsFor(
      BundleRecord(
        EvidenceBundles.stripText(Standard),
        ok(QuerySessions.sessionIdFor("user-1", "key-1")),
        "s3://sc-test-artifacts/k.json",
        ContentHash.of("o"),
        10L,
        RunScope.Bounded,
        scholarchain.core.config.DeploymentEnvironment.Dev
      )
    ).last

  test("an index item survives toItem and fromItem unchanged") {
    assert(ok(EvidenceIndexRecord.fromItem(RecordOne.toItem)) == RecordOne)
    assert(RecordOne.textHash.isDefined && RecordOne.list == EvidenceList.Semantic)
    val noText = EvidenceIndex.recordsFor(
      BundleRecord(
        EvidenceBundles.stripText(Standard),
        RecordOne.sessionId,
        "s3://sc-test-artifacts/k.json",
        ContentHash.of("o"),
        10L,
        RunScope.Bounded,
        scholarchain.core.config.DeploymentEnvironment.Dev
      )
    ).head
    assert(noText.textHash.isEmpty && ok(EvidenceIndexRecord.fromItem(noText.toItem)) == noText)
  }

  test("a missing, extra, mistyped or inconsistent attribute makes the index item unreadable") {
    val attrs = RecordOne.toItem.attributes
    def item(m: Map[String, AttrValue]) = DynamoItem(m)
    val bad = Vector(
      "missing target" -> item(attrs - "targetBundleId"),
      "missing hash" -> item(attrs - "itemHash"),
      "missing session" -> item(attrs - "originSessionId"),
      "bad session" -> item(attrs + ("originSessionId" -> S("free text"))),
      "extra attribute" -> item(attrs + ("text" -> S("the full text"))),
      "expiry attribute" -> item(attrs + ("expiresAt" -> AttrValue.n(1))),
      "bad hash" -> item(attrs + ("itemHash" -> S("sha256:00"))),
      "bad text hash" -> item(attrs + ("textHash" -> S("sha256:00"))),
      "partition is not this evidence ID" -> item(
        attrs + ("bundleId" -> S("evidx#v1#ev:v1:" + "0" * 32))
      ),
      "partition is a bundle ID" -> item(attrs + ("bundleId" -> S(Standard.bundleId))),
      "sort key is not this bundle" -> item(attrs + ("sk" -> S("bundle#evb:v1:" + "0" * 32))),
      "unknown type" -> item(attrs + ("evidenceType" -> S("OPINION"))),
      "unknown list" -> item(attrs + ("evidenceList" -> S("other"))),
      "position as text" -> item(attrs + ("position" -> S("0"))),
      "position negative" -> item(attrs + ("position" -> AttrValue.n(-1))),
      "position over the bound" -> item(attrs + ("position" -> AttrValue.n(128))),
      "unknown scope" -> item(attrs + ("runScope" -> S("both"))),
      "unknown environment" -> item(attrs + ("environment" -> S("prod"))),
      "unknown record version" -> item(attrs + ("recordVersion" -> S("v0")))
    )
    bad.foreach((n, i) => assert(EvidenceIndexRecord.fromItem(i).isLeft, n))
  }

  // ------------------------------------------------------------------ helpers

  private final class SimulatedCrash extends RuntimeException("simulated crash before the index")

  /** Throws on the put of an index item, as a crash would, after the bundle item is stored. */
  private final class CrashOnIndexPut(inner: InMemoryDynamoStore) extends DynamoStore:
    def limits: DynamoLimits = inner.limits
    def put(
        table: TableDef,
        item: DynamoItem,
        condition: Condition
    ): Either[StorageError, WriteResult] =
      if item.str("recordVersion").contains(EvidenceIndex.Version) then throw new SimulatedCrash
      else inner.put(table, item, condition)
    def get(table: TableDef, key: ItemKey): Either[StorageError, Option[DynamoItem]] =
      inner.get(table, key)
    def update(
        table: TableDef,
        key: ItemKey,
        set: Map[String, AttrValue],
        condition: Condition
    ): Either[StorageError, WriteResult] = inner.update(table, key, set, condition)
    def query(
        table: TableDef,
        partition: String,
        sort: Option[SortCondition],
        pageSize: Int,
        startAfter: Option[ItemKey]
    ): Either[StorageError, QueryPage] = inner.query(table, partition, sort, pageSize, startAfter)
