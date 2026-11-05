package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{CanonicalOrder, ContentHash, MentionId, RunId, WorkId, WorkNamespace}
import scholarchain.core.model.{
  MatchDecision,
  MatchOutcome,
  Provenance,
  RecordKind,
  RunScope,
  SourceType
}
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*

/** The EntityLinkCache table: keys, outcomes kept distinct, serialization, scope, and the
  * idempotent-or-conflict rule of its conditional writes.
  */
class EntityLinkCacheSpec extends AnyFunSuite:
  import Fixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val RunIdText = RunId.of(runManifest())
  private val OtherRunId = RunId.of(runManifest(attempt = 2))

  private def mention(name: String, pos: Int): String =
    val w = ok(
      WorkId.fromSource(WorkNamespace.Dblp, s"journals/test/$name").left.map(m =>
        StorageError.InvalidArgument(m)
      )
    )
    ok(MentionId.of(w, pos).left.map(m => StorageError.InvalidArgument(m)))

  private val M1 = mention("Alpha01", 1)
  private val M2 = mention("Beta02", 2)
  private val M3 = mention("Gamma03", 1)
  private val M4 = mention("Delta04", 3)

  /** The pair in canonical order: the smaller member is the decision's `sourceId`. */
  private def pair(a: String, b: String): (String, String) =
    CanonicalOrder.pair(a, b).fold(m => fail(m), identity)

  private def decision(
      a: String = M1,
      b: String = M2,
      outcome: MatchOutcome = MatchOutcome.Accepted,
      confidence: Double = 0.93,
      policy: String = "er-test-v1",
      snapshot: String = Snapshot,
      runId: String = RunIdText,
      decidedAt: String = "2024-06-02T00:00:00Z",
      inputs: String = "inputs"
  ): MatchDecision =
    val (l, r) = pair(a, b)
    val decided = outcome == MatchOutcome.Accepted || outcome == MatchOutcome.Rejected
    MatchDecision(
      sourceId = l,
      targetId = Option.when(decided)(r),
      candidateIds = Vector(l, r),
      features = Map("name_similarity" -> 0.92, "coauthor_overlap" -> 0.1),
      rulesFired = Vector("path:probabilistic"),
      decision = outcome,
      confidence = confidence,
      reasonCodes = Vector("score-above-threshold"),
      policyVersion = policy,
      decidedAt = decidedAt,
      provenance = Provenance(
        SourceType.Scholarchain,
        l,
        snapshot,
        runId,
        RecordKind.MatchDecision.current,
        Some(policy),
        None,
        None,
        Some(ContentHash.of(inputs))
      )
    )

  private val L = ledgerLayout()
  private val Table = ledgerLayout().entityLinkCacheTable.fold(e => fail(e.message), identity)

  private def stored(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("entityId").exists(_ != "scholarchain-target"))

  // ------------------------------------------------------------------ keys and shape

  test("a decision is stored twice, under each member, with explicit string keys") {
    val s = ledgerStore()
    val d = decision()
    val r = ok(EntityLinkCache.record(s, L, d))
    assert(r.outcome == DynamoLoadOutcome.Created && r.targetScope == LedgerScope.Result.Claimed)
    assert(r.source == DynamoLoadOutcome.Created && r.peer == DynamoLoadOutcome.Created)
    val items = stored(s)
    assert(items.size == 2 && s.writeCount == 3, "two link items and the scope item")
    val (l, rr) = pair(M1, M2)
    assert(items.map(_.str("entityId").get).toSet == Set(l, rr))
    assert(Table.schema == KeySchema("entityId", Some("sk")))
    val bySide = items.map(i => i.str("side").get -> i).toMap
    assert(bySide("source").str("entityId").contains(l))
    assert(bySide("source").str("sk").contains(s"er-test-v1#$rr"))
    assert(bySide("peer").str("entityId").contains(rr))
    assert(bySide("peer").str("sk").contains(s"er-test-v1#$l"))
    assert(items.forall(_.str("recordVersion").contains("dynamodb-entity-link-v1")))
  }

  test("either member finds the pair's decision; it round-trips exactly") {
    val s = ledgerStore()
    val d = decision()
    ok(EntityLinkCache.record(s, L, d))
    val (l, rr) = pair(M1, M2)
    val fromLeft = ok(EntityLinkCache.lookup(s, L, l, rr, "er-test-v1")).cachedRecord.get
    val fromRight = ok(EntityLinkCache.lookup(s, L, rr, l, "er-test-v1")).cachedRecord.get
    assert(fromLeft.decision == d && fromRight.decision == d)
    assert(fromLeft.side == LinkSide.Source && fromRight.side == LinkSide.Peer)
    assert(fromLeft.entityId == l && fromRight.entityId == rr)
    assert(ok(EntityLinkCache.lookup(s, L, l, rr, "other-policy-v9")) == LinkLookup.NotCached)
    assert(ok(EntityLinkCache.lookup(s, L, l, M3, "er-test-v1")) == LinkLookup.NotCached)
  }

  test("all four outcomes stay distinct and none is collapsed or promoted") {
    val s = ledgerStore()
    val cases = List(
      (M2, MatchOutcome.Accepted, 0.97),
      (M3, MatchOutcome.Rejected, 0.12),
      (M4, MatchOutcome.Unresolved, 0.0),
      (mention("Eps05", 1), MatchOutcome.Conflict, 0.0)
    )
    cases.foreach((b, o, c) => ok(EntityLinkCache.record(s, L, decision(M1, b, o, c))))
    val all = ok(EntityLinkCache.decisionsFor(s, L, M1, None, 100))
    assert(all.size == 4)
    assert(all.map(_.decision.decision).toSet == MatchOutcome.values.toSet)
    cases.foreach { (b, o, c) =>
      val r = ok(EntityLinkCache.lookup(s, L, M1, b, "er-test-v1")).cachedRecord.get
      assert(r.decision.decision == o && r.decision.confidence == c)
      val decided = o == MatchOutcome.Accepted || o == MatchOutcome.Rejected
      assert(r.decision.targetId.isDefined == decided, s"$o names a target only when decided")
    }
  }

  test("a new policy version is a new key: both decisions coexist and neither overwrites") {
    val s = ledgerStore()
    ok(EntityLinkCache.record(s, L, decision(policy = "er-test-v1")))
    ok(EntityLinkCache.record(
      s,
      L,
      decision(policy = "er-test-v2", outcome = MatchOutcome.Rejected)
    ))
    val both = ok(EntityLinkCache.decisionsFor(s, L, M1, None, 100))
    assert(both.map(_.decision.policyVersion) == Vector("er-test-v1", "er-test-v2"))
    assert(both.map(_.decision.decision) == Vector(MatchOutcome.Accepted, MatchOutcome.Rejected))
    val v2 = ok(EntityLinkCache.decisionsFor(s, L, M1, Some("er-test-v2"), 100))
    assert(v2.size == 1 && v2.head.decision.decision == MatchOutcome.Rejected)
    assert(
      ok(EntityLinkCache.decisionsFor(s, L, M1, Some("er-test-v"), 100)).isEmpty,
      "a policy prefix without the separator matches nothing"
    )
  }

  test("no TTL attribute, no secondary index: the item holds only the documented attributes") {
    val s = ledgerStore()
    ok(EntityLinkCache.record(s, L, decision()))
    val names = stored(s).flatMap(_.attributes.keys).toSet
    assert(!names.exists(n => n.toLowerCase.contains("ttl") || n.toLowerCase.contains("expire")))
    assert(names.size == 23, names.toVector.sorted.toString)
  }

  // ------------------------------------------------------------------ idempotency and conflicts

  test("the same decision again is Unchanged and writes nothing") {
    val s = ledgerStore()
    val d = decision()
    ok(EntityLinkCache.record(s, L, d))
    val writes = s.writeCount
    val again = ok(EntityLinkCache.record(s, L, d))
    assert(again.outcome == DynamoLoadOutcome.Unchanged)
    assert(again.targetScope == LedgerScope.Result.Verified)
    assert(s.writeCount == writes)
  }

  test("the same decision from another run at another time is Unchanged and the original is kept") {
    val s = ledgerStore()
    ok(EntityLinkCache.record(s, L, decision()))
    val before = stored(s)
    val later = decision(runId = OtherRunId, decidedAt = "2025-01-01T00:00:00Z")
    assert(ok(EntityLinkCache.record(s, L, later)).outcome == DynamoLoadOutcome.Unchanged)
    assert(stored(s) == before, "the first run's runId and decidedAt stay")
    val (l, r) = pair(M1, M2)
    val kept = ok(EntityLinkCache.lookup(s, L, l, r, "er-test-v1")).cachedRecord.get.decision
    assert(kept.provenance.runId == RunIdText && kept.decidedAt == "2024-06-02T00:00:00Z")
  }

  test(
    "a changed decision under the same key and policy version is a conflict, never an overwrite"
  ) {
    val variants = List(
      "outcome" -> decision(outcome = MatchOutcome.Rejected),
      "confidence" -> decision(confidence = 0.5),
      "input digest" -> decision(inputs = "different inputs"),
      "snapshot" -> decision(snapshot = "2025-01-01")
    )
    variants.foreach { (what, changed) =>
      val s = ledgerStore()
      ok(EntityLinkCache.record(s, L, decision()))
      val before = stored(s)
      val e = err(EntityLinkCache.record(s, L, changed))
      assert(e.isInstanceOf[StorageError.ConflictingContent], what)
      assert(stored(s) == before, s"$what: the stored items are untouched")
    }
  }

  test("a crash between the two items is repaired by a rerun") {
    val s = ledgerStore()
    val d = decision()
    ok(LedgerScope.verifyOrClaim(s, L))
    val source = LinkRecord(LinkSide.Source, RunScope.Bounded, DeploymentEnvironment.Dev, d)
    ok(s.put(Table, source.toItem, Condition.AttributeNotExists("entityId")))
    val r = ok(EntityLinkCache.record(s, L, d))
    assert(r.source == DynamoLoadOutcome.Unchanged && r.peer == DynamoLoadOutcome.Created)
    assert(r.outcome == DynamoLoadOutcome.Created && stored(s).size == 2)
  }

  test("a peer item that disagrees is a conflict and is not replaced") {
    val s = ledgerStore()
    val d = decision()
    ok(LedgerScope.verifyOrClaim(s, L))
    val other = LinkRecord(
      LinkSide.Peer,
      RunScope.Bounded,
      DeploymentEnvironment.Dev,
      decision(outcome = MatchOutcome.Rejected)
    )
    ok(s.put(Table, other.toItem, Condition.AttributeNotExists("entityId")))
    val e = err(EntityLinkCache.record(s, L, d))
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    assert(stored(s).contains(other.toItem))
  }

  test("a lost acknowledgement on a link write is recognised on retry") {
    val inner = ledgerStore()
    val r = new RetryingDynamoStore(inner, RetryPolicy.NoWait)
    inner.injectLostAcknowledgements(2) // the scope claim, then the source item
    val report = ok(EntityLinkCache.record(r, L, decision()))
    assert(report.source == DynamoLoadOutcome.Unchanged, "the retry found its own source item")
    assert(report.peer == DynamoLoadOutcome.Created)
    assert(r.retries == 2 && stored(inner).size == 2 && inner.writeCount == 3)
  }

  test("concurrent identical records: two link items, one Created per item") {
    val s = ledgerStore()
    val d = decision()
    val results = concurrently(8)(() => ok(EntityLinkCache.record(s, L, d)))
    assert(results.count(_.source == DynamoLoadOutcome.Created) == 1)
    assert(results.count(_.peer == DynamoLoadOutcome.Created) == 1)
    assert(s.writeCount == 3 && stored(s).size == 2)
  }

  test("concurrent conflicting decisions: exactly one wins, the others are conflicts") {
    val s = ledgerStore()
    val variants = Vector(
      decision(outcome = MatchOutcome.Accepted),
      decision(outcome = MatchOutcome.Rejected)
    )
    val next = new java.util.concurrent.atomic.AtomicInteger(0)
    val results = concurrently(8)(() =>
      EntityLinkCache.record(s, L, variants(next.getAndIncrement() % 2))
    )
    val wins = results.collect { case Right(r) => r }
    val losses = results.collect { case Left(e) => e }
    assert(wins.size == 4 && losses.size == 4, results.toString)
    assert(losses.forall(_.isInstanceOf[StorageError.ConflictingContent]))
    assert(stored(s).map(_.str("decision").get).distinct.size == 1, "one decision won both items")
    assert(wins.count(_.source == DynamoLoadOutcome.Created) == 1)
    assert(s.writeCount == 3 && stored(s).size == 2)
  }

  // ------------------------------------------------------------------ validation

  test("an invalid decision is refused before anything is written, even the scope claim") {
    val (l, r) = pair(M1, M2)
    val good = decision()
    val prov = good.provenance
    val bad = List(
      "three candidates" -> good.copy(candidateIds = Vector(l, r, M3)),
      "no other candidate" -> good.copy(candidateIds = Vector(l)),
      "duplicate candidate" -> good.copy(candidateIds = Vector(l, r, r)),
      "decided against the wrong target" -> good.copy(
        targetId = Some(M3),
        candidateIds = Vector(l, r, M3)
      ),
      "undecided names a target" -> decision(outcome =
        MatchOutcome.Unresolved
      ).copy(targetId = Some(r)),
      "confidence above one" -> good.copy(confidence = 1.5),
      "confidence NaN" -> good.copy(confidence = Double.NaN),
      "no reason code" -> good.copy(reasonCodes = Vector.empty),
      "unknown id kind" -> good.copy(sourceId = "free text", candidateIds = Vector("free text", r)),
      "bad policy version" -> good.copy(policyVersion = "has space"),
      "bad snapshot label" -> good.copy(provenance = prov.copy(snapshot = "bad snapshot")),
      "snapshot label with empty member" -> good.copy(provenance = prov.copy(snapshot = "a++b")),
      "wrong provenance schema" -> good.copy(provenance =
        prov.copy(schemaVersion = "match-decision-v0")
      ),
      "malformed run id" -> good.copy(provenance = prov.copy(runId = "run-1")),
      "bad decidedAt" -> good.copy(decidedAt = "yesterday"),
      "too many features" -> good.copy(features = (1 to 65).map(i => s"f$i" -> 0.5).toMap)
    )
    bad.foreach { (what, d) =>
      val s = ledgerStore()
      val e = err(EntityLinkCache.record(s, L, d))
      assert(e.isInstanceOf[StorageError.Invalid], s"$what: ${e.message}")
      assert(s.writeCount == 0, s"$what: nothing is written, not even the scope item")
    }
  }

  test("a snapshot label set from both members is accepted") {
    val s = ledgerStore()
    val d = decision(snapshot = "2024-06-01+2025-01-01")
    assert(ok(EntityLinkCache.record(s, L, d)).outcome == DynamoLoadOutcome.Created)
  }

  test("a feature name over the attribute-name limit is refused before any write") {
    val s = ledgerStore()
    val d = decision().copy(features = Map("f" * 300 -> 0.5))
    assert(err(EntityLinkCache.record(s, L, d)).isInstanceOf[StorageError])
    assert(s.writeCount == 0)
  }

  test("lookups validate their arguments and are bounded") {
    val s = ledgerStore()
    assert(err(EntityLinkCache.lookup(
      s,
      L,
      "free text",
      M1,
      "er-test-v1"
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(EntityLinkCache.lookup(
      s,
      L,
      M1,
      M2,
      "bad version"
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(EntityLinkCache.decisionsFor(
      s,
      L,
      M1,
      None,
      0
    )).isInstanceOf[StorageError.InvalidArgument])
    List(M2, M3, M4).foreach(b => ok(EntityLinkCache.record(s, L, decision(M1, b))))
    assert(ok(EntityLinkCache.decisionsFor(s, L, M1, None, 3)).size == 3)
    assert(err(EntityLinkCache.decisionsFor(s, L, M1, None, 2)).isInstanceOf[StorageError.TooLarge])
  }

  // ------------------------------------------------------------------ serialization

  test("an item survives toItem and fromItem unchanged, with exact doubles") {
    val d = decision(confidence = 0.1 + 0.2).copy(features = Map("x" -> 1.0e-9, "y" -> 123456.789))
    val rec = LinkRecord(LinkSide.Peer, RunScope.Full, DeploymentEnvironment.Staging, d)
    assert(ok(LinkRecord.fromItem(rec.toItem)) == rec)
    assert(DynamoRules.itemSize(rec.toItem, DynamoLimits.Default).toOption.get < 4096)
  }

  test("a missing, extra or mistyped attribute makes the item unreadable") {
    val good =
      LinkRecord(LinkSide.Source, RunScope.Bounded, DeploymentEnvironment.Dev, decision()).toItem
    val attrs = good.attributes
    val broken = List(
      "missing confidence" -> DynamoItem(attrs - "confidence"),
      "missing provenance dataset" -> DynamoItem(attrs - "provSourceDataset"),
      "missing policy version" -> DynamoItem(attrs - "policyVersion"),
      "extra attribute" -> DynamoItem(attrs + ("note" -> S("x"))),
      "confidence as text" -> DynamoItem(attrs + ("confidence" -> S("0.9"))),
      "candidates not a list" -> DynamoItem(attrs + ("candidateIds" -> S("a,b"))),
      "feature not a number" -> DynamoItem(attrs + ("features" -> M(Map("a" -> S("x"))))),
      "unknown outcome" -> DynamoItem(attrs + ("decision" -> S("MAYBE"))),
      "lower-case outcome" -> DynamoItem(attrs + ("decision" -> S("accepted"))),
      "unknown side" -> DynamoItem(attrs + ("side" -> S("both"))),
      "unknown scope" -> DynamoItem(attrs + ("runScope" -> S("both"))),
      "unknown environment" -> DynamoItem(attrs + ("environment" -> S("prod"))),
      "unknown record version" -> DynamoItem(
        attrs + ("recordVersion" -> S("dynamodb-entity-link-v0"))
      ),
      "unknown dataset" -> DynamoItem(attrs + ("provSourceDataset" -> S("wikipedia"))),
      "blank reason in list" -> DynamoItem(attrs + ("reasonCodes" -> AttrValue.L(Vector(S(" "))))),
      "partition does not match the side" -> DynamoItem(attrs + ("side" -> S("peer"))),
      "sort key does not match the decision" -> DynamoItem(attrs + ("sk" -> S("er-test-v1#other"))),
      "decided without a target" -> DynamoItem(attrs - "targetId")
    )
    broken.foreach { (what, item) =>
      val e = err(LinkRecord.fromItem(item))
      assert(e.isInstanceOf[StorageError.Invalid], s"$what: ${e.message}")
    }
  }

  test("an unreadable stored item is reported by a lookup, never skipped") {
    val s = ledgerStore()
    ok(EntityLinkCache.record(s, L, decision()))
    val (l, r) = pair(M1, M2)
    ok(s.update(
      Table,
      EntityLinkCache.key(l, r, "er-test-v1"),
      Map("confidence" -> S("high")),
      Condition.AttributeExists("entityId")
    ))
    assert(err(EntityLinkCache.lookup(s, L, l, r, "er-test-v1")).isInstanceOf[StorageError.Invalid])
    assert(err(EntityLinkCache.decisionsFor(s, L, l, None, 10)).isInstanceOf[StorageError.Invalid])
  }

  test("error text about stored attributes is escaped, plain ASCII") {
    val good =
      LinkRecord(LinkSide.Source, RunScope.Bounded, DeploymentEnvironment.Dev, decision()).toItem
    val rlo = new String(Character.toChars(0x202e))
    val e = err(LinkRecord.fromItem(DynamoItem(good.attributes + (s"x${rlo}y\n" -> S("v")))))
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
    assert(e.message.contains("unknown attribute"))
  }

  // ------------------------------------------------------------------ scope (D-05)

  test("bounded and full use different tables, and a table records its own scope") {
    val full = ledgerLayout(RunScope.Full)
    val tf = full.entityLinkCacheTable.fold(e => fail(e.message), identity)
    assert(tf.name != Table.name)
    val s = ledgerStore()
    ok(EntityLinkCache.record(s, L, decision()))
    ok(EntityLinkCache.record(s, full, decision()))
    assert(s.items(tf).count(_.str("entityId").exists(_ != "scholarchain-target")) == 2)
    val scopeItem = ok(s.get(Table, ItemKey("scholarchain-target", Some("scope")))).get
    assert(
      scopeItem.str("runScope").contains("bounded") && scopeItem.str("environment").contains("dev")
    )
    assert(scopeItem.attributes.keySet == Set(
      "entityId",
      "sk",
      "recordVersion",
      "environment",
      "runScope"
    ))
  }

  test("a table whose recorded scope differs is refused with no link written") {
    val s = ledgerStore()
    ok(s.put(
      Table,
      LedgerScope.itemFor(EntityLinkCache.Schema, DeploymentEnvironment.Dev, RunScope.Full),
      Condition.AttributeNotExists("entityId")
    ))
    val e = err(EntityLinkCache.record(s, L, decision()))
    assert(e.isInstanceOf[StorageError.ScopeMismatch])
    assert(stored(s).isEmpty && s.writeCount == 1)
  }

  test("an item recorded under another scope or environment is refused on read") {
    val s = ledgerStore()
    val d = decision()
    ok(LedgerScope.verifyOrClaim(s, L))
    val (l, r) = pair(M1, M2)
    val foreign = LinkRecord(LinkSide.Source, RunScope.Full, DeploymentEnvironment.Dev, d)
    ok(s.put(Table, foreign.toItem, Condition.AttributeNotExists("entityId")))
    assert(err(EntityLinkCache.lookup(
      s,
      L,
      l,
      r,
      "er-test-v1"
    )).isInstanceOf[StorageError.ScopeMismatch])
    val s2 = ledgerStore()
    ok(LedgerScope.verifyOrClaim(s2, L))
    val staging = LinkRecord(LinkSide.Source, RunScope.Bounded, DeploymentEnvironment.Staging, d)
    ok(s2.put(Table, staging.toItem, Condition.AttributeNotExists("entityId")))
    assert(err(EntityLinkCache.lookup(
      s2,
      L,
      l,
      r,
      "er-test-v1"
    )).isInstanceOf[StorageError.ScopeMismatch])
  }

  // ------------------------------------------------------------------ D-19: lookup and crash window

  /** Behaves like `inner`, except that the put of a peer-side link item throws, as a process crash
    * would: the call never returns and nothing after it runs. The source item, written first, is
    * already stored.
    */
  private final class SimulatedCrash extends RuntimeException("simulated crash between the puts")

  private final class CrashOnPeerPut(inner: InMemoryDynamoStore) extends DynamoStore:
    var crashes = 0
    def limits: DynamoLimits = inner.limits
    def put(
        table: TableDef,
        item: DynamoItem,
        condition: Condition
    ): Either[StorageError, WriteResult] =
      if item.str("side").contains("peer") then
        crashes += 1
        throw new SimulatedCrash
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

  test("a lookup that finds nothing is NotCached, not a REJECTED decision and not 'no link'") {
    val s = ledgerStore()
    val (l, r) = pair(M1, M2)
    val absent = ok(EntityLinkCache.lookup(s, L, l, r, "er-test-v1"))
    assert(absent == LinkLookup.NotCached && absent.cachedRecord.isEmpty)
    ok(EntityLinkCache.record(s, L, decision(outcome = MatchOutcome.Rejected, confidence = 0.12)))
    val rejected = ok(EntityLinkCache.lookup(s, L, l, r, "er-test-v1"))
    rejected match
      case LinkLookup.Cached(rec) =>
        assert(rec.decision.decision == MatchOutcome.Rejected && rec.decision.targetId.contains(r))
      case LinkLookup.NotCached => fail("a REJECTED decision is a stored outcome, not absence")
    assert(absent != rejected, "absence and a REJECTED decision are different answers")
    assert(
      ok(EntityLinkCache.lookup(s, L, l, r, "er-test-v2")) == LinkLookup.NotCached,
      "another policy version has nothing cached: NotCached, although v1 holds a REJECTED"
    )
    val stranger = ok(EntityLinkCache.lookup(s, L, l, M3, "er-test-v1"))
    assert(stranger == LinkLookup.NotCached, "a pair never recorded is NotCached")
    assert(ok(EntityLinkCache.decisionsFor(s, L, M4, None, 10)).isEmpty)
  }

  test("NotCached carries no outcome: absence cannot be read as an outcome by the type") {
    assertCompiles("val c: Option[LinkRecord] = LinkLookup.NotCached.cachedRecord")
    assertDoesNotCompile("val d = LinkLookup.NotCached.decision")
    assertDoesNotCompile("val o: MatchOutcome = LinkLookup.NotCached.outcome")
    assertDoesNotCompile("val r = LinkLookup.NotCached.record")
  }

  test("a crash between the two puts leaves the peer side not cached, and a rerun repairs it") {
    val inner = ledgerStore()
    val crashing = new CrashOnPeerPut(inner)
    val d = decision()
    val (l, r) = pair(M1, M2)
    intercept[SimulatedCrash](EntityLinkCache.record(crashing, L, d))
    assert(crashing.crashes == 1)
    assert(stored(inner).map(_.str("side").get) == Vector("source"), "only the first put landed")
    // the window: the smaller member finds its decision, the other member finds NOTHING CACHED
    assert(
      ok(EntityLinkCache.lookup(inner, L, l, r, "er-test-v1")).cachedRecord.map(_.decision)
        .contains(d)
    )
    assert(ok(EntityLinkCache.lookup(inner, L, r, l, "er-test-v1")) == LinkLookup.NotCached)
    assert(ok(EntityLinkCache.decisionsFor(inner, L, r, None, 10)).isEmpty)
    // a rerun of the same write, with a healthy store, repairs the missing side
    val before = inner.writeCount
    val rerun = ok(EntityLinkCache.record(inner, L, d))
    assert(rerun.source == DynamoLoadOutcome.Unchanged, "the source item is not rewritten")
    assert(rerun.peer == DynamoLoadOutcome.Created, "the missing peer item is written")
    assert(rerun.outcome == DynamoLoadOutcome.Created)
    assert(rerun.targetScope == LedgerScope.Result.Verified)
    assert(inner.writeCount == before + 1, "exactly one write: no duplicate, no conflict")
    assert(stored(inner).size == 2)
    val repaired = ok(EntityLinkCache.lookup(inner, L, r, l, "er-test-v1")).cachedRecord.get
    assert(repaired.decision == d && repaired.side == LinkSide.Peer)
    assert(ok(EntityLinkCache.decisionsFor(inner, L, r, None, 10)).map(_.decision) == Vector(d))
    // and a further rerun changes nothing
    val again = ok(EntityLinkCache.record(inner, L, d))
    assert(again.outcome == DynamoLoadOutcome.Unchanged && inner.writeCount == before + 1)
  }

  test("a crash before the first put leaves nothing cached, and a rerun writes both sides") {
    val inner = ledgerStore()
    val d = decision()
    val (l, r) = pair(M1, M2)
    // the crash comes after the scope claim but before any link item: the table holds no link
    ok(LedgerScope.verifyOrClaim(inner, L))
    assert(ok(EntityLinkCache.lookup(inner, L, l, r, "er-test-v1")) == LinkLookup.NotCached)
    assert(ok(EntityLinkCache.lookup(inner, L, r, l, "er-test-v1")) == LinkLookup.NotCached)
    val rerun = ok(EntityLinkCache.record(inner, L, d))
    assert(rerun.source == DynamoLoadOutcome.Created && rerun.peer == DynamoLoadOutcome.Created)
    assert(stored(inner).size == 2)
  }

  // ------------------------------------------------------------------ atomic pair write (D-19 item 2)

  /** A fake that offers [[AtomicPairWrite]]. `answer` decides what the transaction reports; when it
    * says `Right(true)` the fake applies both items (the transaction's effect), when `Right(false)`
    * or `Left` it writes nothing (all-or-nothing).
    */
  private final class PairStore(answer: => Either[StorageError, Boolean])
      extends InMemoryDynamoStore(Set(Table))
      with AtomicPairWrite:
    var pairCalls = 0

    def putPairIfAbsent(
        table: TableDef,
        first: DynamoItem,
        second: DynamoItem
    ): Either[StorageError, Boolean] =
      pairCalls += 1
      val a = answer
      if a == Right(true) then
        ok(put(table, first, Condition.AttributeNotExists("entityId")))
        ok(put(table, second, Condition.AttributeNotExists("entityId")))
      a

  test("a store with an atomic pair write records a fresh decision in one transaction") {
    val s = new PairStore(Right(true))
    val r = ok(EntityLinkCache.record(s, L, decision()))
    assert(s.pairCalls == 1)
    assert(r.source == DynamoLoadOutcome.Created && r.peer == DynamoLoadOutcome.Created)
    assert(stored(s).size == 2)
  }

  test("when the transaction finds an item, the two conditional puts decide as before") {
    val s = new PairStore(Right(false))
    val d = decision()
    val first = ok(EntityLinkCache.record(s, L, d))
    assert(first.outcome == DynamoLoadOutcome.Created && stored(s).size == 2)
    val again = ok(EntityLinkCache.record(s, L, d))
    assert(s.pairCalls == 2)
    assert(again.outcome == DynamoLoadOutcome.Unchanged, "an identical decision is a no-op")
    val changed = decision(outcome = MatchOutcome.Rejected)
    assert(err(EntityLinkCache.record(s, L, changed)).isInstanceOf[StorageError.ConflictingContent])
    assert(stored(s).size == 2, "the conflict left the stored items untouched")
  }

  test("a half-written pair is repaired by the conditional puts after a refused transaction") {
    val s = new PairStore(Right(false))
    val d = decision()
    ok(LedgerScope.verifyOrClaimIn(s, Table, L.environment, L.runScope))
    val (l, _) = pair(M1, M2)
    val source = LinkRecord(LinkSide.Source, L.runScope, L.environment, d).toItem
    ok(s.putIfAbsent(Table, source))
    assert(stored(s).size == 1 && stored(s).head.str("entityId").contains(l))
    val r = ok(EntityLinkCache.record(s, L, d))
    assert(r.source == DynamoLoadOutcome.Unchanged && r.peer == DynamoLoadOutcome.Created)
    assert(stored(s).size == 2)
  }

  test("a transient error of the transaction is returned, nothing is written, a rerun records it") {
    var failing = true
    val s = new PairStore(if failing then Left(StorageError.Transient("busy")) else Right(true))
    val d = decision()
    val e = err(EntityLinkCache.record(s, L, d))
    assert(e.transient && stored(s).isEmpty)
    failing = false
    assert(ok(EntityLinkCache.record(s, L, d)).outcome == DynamoLoadOutcome.Created)
    assert(stored(s).size == 2)
  }

  test("the retry decorator without an atomic inner store reports Right(false), writing nothing") {
    val inner = ledgerStore()
    val r = new RetryingDynamoStore(inner, RetryPolicy.NoWait)
    val d = decision()
    val items = Vector(LinkSide.Source, LinkSide.Peer)
      .map(LinkRecord(_, L.runScope, L.environment, d).toItem)
    assert(ok(r.putPairIfAbsent(Table, items(0), items(1))) == false)
    assert(stored(inner).isEmpty)
    // the plain path through the decorator still records the decision
    assert(ok(EntityLinkCache.record(r, L, d)).outcome == DynamoLoadOutcome.Created)
  }

  test("the retry decorator retries a transient pair transaction, then gives up after the bound") {
    val d = decision()
    val items = Vector(LinkSide.Source, LinkSide.Peer)
      .map(LinkRecord(_, L.runScope, L.environment, d).toItem)
    val flaky = new PairStore(Left(StorageError.Transient("busy")))
    val r = new RetryingDynamoStore(flaky, RetryPolicy.NoWait)
    assert(err(r.putPairIfAbsent(Table, items(0), items(1))).transient)
    assert(flaky.pairCalls == 4 && r.retries == 3 && r.exhaustedCalls == 1)
  }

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
