package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.{EvidenceBundle, RunScope}
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*
import scholarchain.storage.s3.InMemoryObjectStore

/** The EvidenceBundle table: write-once audit records, long text in ordinary S3, and the
  * idempotent-or-conflict rule of its writes.
  */
class EvidenceBundleSpec extends AnyFunSuite:
  import EvidenceFixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val L = Fixtures.ledgerLayout()
  private val S3L = Fixtures.layout()
  private val Table = ok(L.evidenceBundleTable)

  private def bundles(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("recordVersion").contains(EvidenceBundles.Version))

  private def indexItems(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("recordVersion").contains(EvidenceIndex.Version))

  private val Sid = ok(QuerySessions.sessionIdFor("user-1", "key-1"))
  private val OtherSid = ok(QuerySessions.sessionIdFor("user-2", "key-2"))

  private def record(
      s: DynamoStore,
      o: InMemoryObjectStore,
      b: EvidenceBundle,
      sid: String = Sid
  ) =
    EvidenceBundles.record(s, o, L, S3L, sid, b)

  // ------------------------------------------------------------------ shape and keys

  test("one bundle is one small item with explicit keys; the text is only in ordinary S3") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    val r = ok(record(s, o, b))
    assert(
      r.objectOutcome == DynamoLoadOutcome.Created && r.itemOutcome == DynamoLoadOutcome.Created
    )
    assert(r.outcome == DynamoLoadOutcome.Created)
    val item = bundles(s).head
    assert(item.str("bundleId").contains(b.bundleId) && item.str("sk").contains("bundle"))
    assert(!item.toString.contains(ChunkText), "the evidence text is not in the table item")
    assert(item.attributes.keySet.forall(n => n != "text" && n != "evidenceText"))
    assert(!item.attributes.contains("expiresAt") && !item.attributes.contains("ttl"), "no TTL")
    assert(!item.attributes.contains("sessionId"), "the bundle has no session key attribute")
    assert(item.str("originSessionId").contains(Sid), "provenance: the recording session")
    assert(item.num("evidenceCount").contains(BigDecimal(4)))
    val chunk = b.semanticContext.head
    assert(item.toString.contains(chunk.textHash.get), "the text hash stays")
    assert(item.toString.contains(R1) && item.toString.contains(W1))
    assert(item.toString.contains("er-test-v1") && item.toString.contains("embed-test-v1"))
    // the S3 object holds the full bundle
    val ref = ok(S3L.evidenceBundle(b.bundleId))
    assert(r.location == ref.uri)
    val bytes = ok(o.get(ref, 1_000_000L)).get.bytes
    assert(new String(bytes, "UTF-8").contains(ChunkText))
    assert(item.str("bundleHash").contains(scholarchain.storage.s3.ObjectHash.of(bytes)))
    assert(item.num("sizeBytes").contains(BigDecimal(bytes.length)))
  }

  test("load returns the full bundle, text included; an unknown bundle is None") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    ok(record(s, o, b))
    assert(ok(EvidenceBundles.load(s, o, L, S3L, b.bundleId)).contains(b))
    val other = standardBundle(queryId = "qry-unknown")
    assert(ok(EvidenceBundles.load(s, o, L, S3L, other.bundleId)).isEmpty)
    assert(ok(EvidenceBundles.getRecord(
      s,
      L,
      b.bundleId
    )).get.bundle == EvidenceBundles.stripText(b))
    assert(EvidenceBundles.load(s, o, L, S3L, "not-a-bundle").isLeft)
  }

  // ------------------------------------------------------------------ idempotency and conflicts

  test("recording the same bundle again is Unchanged in S3 and in the table, with no write") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    ok(record(s, o, b))
    val dw = s.writeCount
    val ow = o.writeCount
    val again = ok(record(s, o, b))
    assert(again.objectOutcome == DynamoLoadOutcome.Unchanged)
    assert(
      again.itemOutcome == DynamoLoadOutcome.Unchanged && again.outcome == DynamoLoadOutcome.Unchanged
    )
    assert(s.writeCount == dw && o.writeCount == ow)
  }

  test("the same bundle ID with different evidence content is a conflict and nothing changes") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    ok(record(s, o, b))
    val dw = s.writeCount
    val ow = o.writeCount
    val before = bundles(s)
    // same evidence IDs (so the same bundle ID), another score on the identity match
    val altered = b.copy(graphEvidence =
      b.graphEvidence.map(e =>
        if e.score.isDefined then e.copy(score = Some(0.5)) else e
      )
    )
    assert(altered.bundleId == b.bundleId)
    val e = err(record(s, o, altered))
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    // text changed without its hash: core refuses it before any write
    val retexted =
      b.copy(semanticContext = b.semanticContext.map(c => c.copy(text = Some("changed"))))
    assert(err(record(s, o, retexted)).isInstanceOf[StorageError.Invalid])
    assert(s.writeCount == dw && o.writeCount == ow && bundles(s) == before)
    assert(ok(EvidenceBundles.load(s, o, L, S3L, b.bundleId)).contains(b))
  }

  test("a different item already in the table is a conflict even when the S3 object matches") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    val rec = BundleRecord(
      EvidenceBundles.stripText(b),
      Sid,
      "s3://elsewhere/key.json",
      ContentHash.of("x"),
      1L,
      RunScope.Bounded,
      DeploymentEnvironment.Dev
    )
    ok(LedgerScope.verifyOrClaimIn(s, Table, DeploymentEnvironment.Dev, RunScope.Bounded))
    ok(s.put(Table, rec.toItem, Condition.AttributeNotExists("bundleId")))
    val e = err(record(s, o, b))
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    assert(bundles(s) == Vector(rec.toItem))
  }

  test("a bundle is bound to the session that recorded it; another session gets a conflict") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    ok(record(s, o, b))
    val before = bundles(s)
    val ow = o.writeCount
    val e = err(record(s, o, b, OtherSid))
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    assert(bundles(s) == before && o.writeCount == ow)
    assert(ok(EvidenceBundles.getRecord(s, L, b.bundleId)).get.sessionId == Sid)
    // the same session recording again is Unchanged
    assert(ok(record(s, o, b)).outcome == DynamoLoadOutcome.Unchanged)
  }

  test("a malformed session ID is refused with zero writes") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    Seq("", "free text", "scholarchain-target").foreach { bad =>
      assert(err(record(s, o, standardBundle(), bad)).isInstanceOf[StorageError.InvalidArgument])
    }
    assert(s.writeCount == 0 && o.writeCount == 0)
  }

  test("a crash after the S3 object and before the table item is repaired by a rerun") {
    val inner = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    val crashing = new CrashOnBundlePut(inner)
    intercept[SimulatedCrash](record(crashing, o, b))
    assert(bundles(inner).isEmpty, "no index item: the bundle is not visible")
    assert(ok(EvidenceBundles.getRecord(inner, L, b.bundleId)).isEmpty)
    val before = inner.writeCount
    val rerun = ok(record(inner, o, b))
    assert(rerun.objectOutcome == DynamoLoadOutcome.Unchanged)
    assert(rerun.itemOutcome == DynamoLoadOutcome.Created)
    // the bundle item, then the write-once index item of each of the four evidence IDs
    assert(inner.writeCount == before + 1 + 4)
    assert(rerun.indexOutcome == DynamoLoadOutcome.Created)
    assert(ok(EvidenceBundles.load(inner, o, L, S3L, b.bundleId)).contains(b))
  }

  test("a lost acknowledgement on the item write is recognised on retry") {
    val s = Fixtures.ledgerStore()
    val r = new RetryingDynamoStore(s, RetryPolicy.NoWait)
    val o = Fixtures.targetStore()
    ok(LedgerScope.verifyOrClaimIn(r, Table, DeploymentEnvironment.Dev, RunScope.Bounded))
    s.injectLostAcknowledgements(1)
    val rep = ok(record(r, o, standardBundle()))
    // the retry of a put meets its own identical item: Unchanged, never a conflict, never doubled
    assert(rep.itemOutcome == DynamoLoadOutcome.Unchanged)
    assert(r.retries == 1 && bundles(s).size == 1)
    assert(ok(EvidenceBundles.getRecord(s, L, standardBundle().bundleId)).isDefined)
  }

  test("concurrent identical records: one Created per place, no conflict") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    val results = concurrently(8)(() => record(s, o, b))
    val reports = results.map(ok)
    assert(reports.count(_.objectOutcome == DynamoLoadOutcome.Created) == 1)
    assert(reports.count(_.itemOutcome == DynamoLoadOutcome.Created) == 1)
    assert(bundles(s).size == 1)
  }

  test("concurrent conflicting records of one bundle ID: exactly one wins") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    val variants = (1 to 6).map(i =>
      b.copy(graphEvidence =
        b.graphEvidence.map(e =>
          if e.score.isDefined then e.copy(score = Some(i / 10.0)) else e
        )
      )
    )
    val pool = Executors.newFixedThreadPool(6)
    val start = new CountDownLatch(1)
    val results =
      try
        val fs = variants.map(v =>
          pool.submit(new Callable[Either[StorageError, BundleReport]]:
            def call() =
              start.await()
              record(s, o, v))
        )
        start.countDown()
        fs.map(_.get()).toVector
      finally pool.shutdownNow()
    assert(results.count(_.exists(_.objectOutcome == DynamoLoadOutcome.Created)) == 1)
    assert(results.count(_.left.exists(_.isInstanceOf[StorageError.ConflictingContent])) == 5)
    assert(bundles(s).size == 1)
  }

  // ------------------------------------------------------------------ sizes and bounds

  test("a very long evidence text stays in S3 and the item stays small") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val long = "lorem ipsum " * 100_000 // about 1.2 MB, three times the 400 KB item limit
    val b = standardBundle(text = long)
    val r = ok(record(s, o, b))
    val item = bundles(s).head
    assert(r.outcome == DynamoLoadOutcome.Created)
    assert(item.toString.length < 20_000, s"item is ${item.toString.length} characters")
    assert(ok(EvidenceBundles.load(s, o, L, S3L, b.bundleId)).contains(b))
  }

  test("an evidence chain whose index item would pass the item limit is refused with zero writes") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val attrs = (1 to 16).map(i => s"a$i" -> ("v" * 512)).toMap
    val items = (1 to 100).map(n => metric(n, attrs)).toVector
    val b = bundleOf(QueryId, items, Vector.empty)
    val e = err(record(s, o, b))
    assert(e.isInstanceOf[StorageError.TooLarge], e.message)
    assert(s.writeCount == 0 && o.writeCount == 0)
  }

  test("a bundle object over the bundle byte bound is refused with zero writes") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val huge = "x" * (EvidenceBundles.Bounds.MaxBundleBytes.toInt + 10)
    val e = err(record(s, o, standardBundle(text = huge)))
    assert(e.isInstanceOf[StorageError.TooLarge] || e.isInstanceOf[StorageError.Invalid], e.message)
    assert(s.writeCount == 0 && o.writeCount == 0)
  }

  test("bundles that break a storage bound or core's rules are refused before any write") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val good = standardBundle()
    val m0 = metric()
    val bad = Vector(
      "bundle ID not derived from the evidence" -> good.copy(bundleId =
        standardBundle("qry-other").bundleId
      ),
      "too many evidence items" ->
        bundleOf(QueryId, (1 to 129).map(n => metric(n)).toVector, Vector.empty),
      "too many attributes" ->
        bundleOf(QueryId, Vector(metric(0, (1 to 17).map(i => s"a$i" -> "1").toMap)), Vector.empty),
      "attribute value too long" ->
        bundleOf(QueryId, Vector(metric(0, Map("metric" -> ("v" * 513)))), Vector.empty),
      "control character in a source URI" ->
        bundleOf(QueryId, Vector(m0.copy(sourceUri = "metrics:\u0007x")), Vector.empty),
      "bad snapshot label" ->
        good.copy(provenance = good.provenance.copy(snapshot = "bad snapshot")),
      "blank query ID" -> good.copy(queryId = " ")
    )
    bad.foreach((n, b) => assert(record(s, o, b).isLeft, n))
    assert(EvidenceBundles.check(null).isLeft)
    assert(s.writeCount == 0 && o.writeCount == 0)
  }

  // ------------------------------------------------------------------ scope

  test(
    "a table whose recorded scope differs is refused and nothing is written after the claim check"
  ) {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    ok(s.put(
      Table,
      LedgerScope.itemFor(EvidenceBundles.Schema, DeploymentEnvironment.Dev, RunScope.Full),
      Condition.AttributeNotExists("bundleId")
    ))
    val e = err(record(s, o, standardBundle()))
    assert(e.isInstanceOf[StorageError.ScopeMismatch])
    assert(bundles(s).isEmpty && s.writeCount == 1 && o.writeCount == 0)
  }

  test("a ledger layout and a key layout of different deployments are refused with zero writes") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    val wrongEnv =
      EvidenceBundles.record(s, o, L, Fixtures.layout(env = DeploymentEnvironment.Staging), Sid, b)
    assert(err(wrongEnv).isInstanceOf[StorageError.ScopeMismatch])
    val wrongScope = EvidenceBundles.record(s, o, L, Fixtures.layout(scope = RunScope.Full), Sid, b)
    assert(err(wrongScope).isInstanceOf[StorageError.ScopeMismatch])
    assert(s.writeCount == 0 && o.writeCount == 0)
  }

  test("bounded and full use different tables; the record keeps the object key stable") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val full = Fixtures.ledgerLayout(RunScope.Full)
    assert(ok(full.evidenceBundleTable).name != Table.name)
    ok(record(s, o, standardBundle()))
    ok(EvidenceBundles.record(
      s,
      Fixtures.targetStore(),
      full,
      Fixtures.layout(scope = RunScope.Full),
      Sid,
      standardBundle()
    ))
    val fullItems = s.items(ok(full.evidenceBundleTable))
    // the full table: the scope item, the bundle item and its four evidence-index items
    assert(bundles(s).size == 1 && fullItems.size == 2 + 4)
    assert(indexItems(s).size == 4)
  }

  test("a record stored under another scope or environment is refused on read") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    ok(record(s, o, b))
    val foreign = BundleRecord(
      EvidenceBundles.stripText(standardBundle("qry-foreign")),
      Sid,
      "s3://sc-test-artifacts/y",
      ContentHash.of("z"),
      1L,
      RunScope.Full,
      DeploymentEnvironment.Dev
    )
    ok(s.put(Table, foreign.toItem, Condition.AttributeNotExists("bundleId")))
    assert(err(EvidenceBundles.getRecord(
      s,
      L,
      foreign.bundleId
    )).isInstanceOf[StorageError.ScopeMismatch])
  }

  // ------------------------------------------------------------------ integrity on read

  test("load refuses an object whose bytes differ from the recorded hash") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    ok(record(s, o, b))
    // a different store that holds other bytes at the same key
    val tampered = Fixtures.targetStore()
    val ref = ok(S3L.evidenceBundle(b.bundleId))
    Fixtures.write(tampered, ref, "{\"tampered\":true}")
    val e = err(EvidenceBundles.load(s, tampered, L, S3L, b.bundleId))
    assert(e.isInstanceOf[StorageError.IntegrityFailure])
    // an object that is missing is NotFound, not None
    val empty = Fixtures.targetStore()
    assert(err(EvidenceBundles.load(
      s,
      empty,
      L,
      S3L,
      b.bundleId
    )).isInstanceOf[StorageError.NotFound])
  }

  // ------------------------------------------------------------------ serialization

  test("an item survives toItem and fromItem unchanged, with exact scores") {
    val b = EvidenceBundles.stripText(standardBundle())
    val rec = BundleRecord(
      b,
      Sid,
      "s3://sc-test-artifacts/k.json",
      ContentHash.of("o"),
      10L,
      RunScope.Bounded,
      DeploymentEnvironment.Dev
    )
    assert(ok(BundleRecord.fromItem(rec.toItem)) == rec)
    assert(rec.evidenceIds.size == 4)
  }

  test("a missing, extra, mistyped or inconsistent attribute makes the item unreadable") {
    val b = EvidenceBundles.stripText(standardBundle())
    val rec = BundleRecord(
      b,
      Sid,
      "s3://sc-test-artifacts/k.json",
      ContentHash.of("o"),
      10L,
      RunScope.Bounded,
      DeploymentEnvironment.Dev
    )
    val attrs = rec.toItem.attributes
    def item(m: Map[String, AttrValue]) = DynamoItem(m)
    val bad = Vector(
      "missing location" -> item(attrs - "location"),
      "missing hash" -> item(attrs - "bundleHash"),
      "missing origin session" -> item(attrs - "originSessionId"),
      "bad origin session" -> item(attrs + ("originSessionId" -> S("free text"))),
      "missing provenance" -> item(attrs - "provSourceDataset"),
      "extra attribute" -> item(attrs + ("reasoning" -> S("hidden chain of thought"))),
      "expiry attribute" -> item(attrs + ("expiresAt" -> AttrValue.n(1))),
      "bad hash" -> item(attrs + ("bundleHash" -> S("sha256:00"))),
      "location not s3" -> item(attrs + ("location" -> S("http://x/y"))),
      "location without key" -> item(attrs + ("location" -> S("s3://bucket"))),
      "count differs" -> item(attrs + ("evidenceCount" -> AttrValue.n(3))),
      "size as text" -> item(attrs + ("sizeBytes" -> S("10"))),
      "unknown scope" -> item(attrs + ("runScope" -> S("both"))),
      "unknown environment" -> item(attrs + ("environment" -> S("prod"))),
      "unknown record version" -> item(attrs + ("recordVersion" -> S("v0"))),
      "wrong sort key" -> item(attrs + ("sk" -> S("other"))),
      "bundle ID does not match the evidence" -> item(
        attrs + ("bundleId" -> S(standardBundle("qry-z").bundleId))
      ),
      "evidence not a list" -> item(attrs + ("graphEvidence" -> S("x"))),
      "evidence entry not a map" -> item(attrs + ("graphEvidence" -> AttrValue.L(Vector(S("x")))))
    )
    bad.foreach((n, i) => assert(BundleRecord.fromItem(i).isLeft, n))
  }

  test("an unknown or malformed attribute inside an evidence entry is refused") {
    val b = EvidenceBundles.stripText(standardBundle())
    val rec = BundleRecord(
      b,
      Sid,
      "s3://sc-test-artifacts/k.json",
      ContentHash.of("o"),
      10L,
      RunScope.Bounded,
      DeploymentEnvironment.Dev
    )
    val attrs = rec.toItem.attributes
    val AttrValue.L(entries) = attrs("graphEvidence"): @unchecked
    val AttrValue.M(first) = entries.head: @unchecked
    def with0(m: Map[String, AttrValue]) =
      DynamoItem(attrs + ("graphEvidence" -> AttrValue.L(AttrValue.M(m) +: entries.tail)))
    assert(BundleRecord.fromItem(with0(first + ("text" -> S("the full text")))).isLeft)
    assert(BundleRecord.fromItem(with0(first + ("evidenceType" -> S("OPINION")))).isLeft)
    assert(BundleRecord.fromItem(with0(first - "provenance")).isLeft)
    assert(BundleRecord.fromItem(with0(first - "evidenceId")).isLeft)
  }

  test("a stored malformed item is reported by getRecord, never skipped; text is plain ASCII") {
    val s = Fixtures.ledgerStore()
    val o = Fixtures.targetStore()
    val b = standardBundle()
    ok(record(s, o, b))
    val hostile = S("s3://x/" + new String(Character.toChars(0x202e)))
    ok(s.update(
      Table,
      EvidenceBundles.key(b.bundleId),
      Map("location" -> hostile),
      Condition.AttributeExists("bundleId")
    ))
    val e = err(EvidenceBundles.getRecord(s, L, b.bundleId))
    assert(e.isInstanceOf[StorageError.Invalid])
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
  }

  // ------------------------------------------------------------------ helpers

  private final class SimulatedCrash extends RuntimeException("simulated crash after the S3 object")

  /** Throws on the put of a bundle item, as a crash would, after the S3 object is already stored.
    */
  private final class CrashOnBundlePut(inner: InMemoryDynamoStore) extends DynamoStore:
    def limits: DynamoLimits = inner.limits
    def put(
        table: TableDef,
        item: DynamoItem,
        condition: Condition
    ): Either[StorageError, WriteResult] =
      if item.str("recordVersion").contains(EvidenceBundles.Version) then throw new SimulatedCrash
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

  private def concurrently[A](n: Int)(f: () => A): Vector[A] =
    val pool = Executors.newFixedThreadPool(n)
    val start = new CountDownLatch(1)
    try
      val fs = (1 to n).map(_ =>
        pool.submit(new Callable[A]:
          def call() =
            start.await()
            f())
      )
      start.countDown()
      fs.map(_.get()).toVector
    finally pool.shutdownNow()
