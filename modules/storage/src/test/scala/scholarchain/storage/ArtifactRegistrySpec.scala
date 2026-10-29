package scholarchain.storage

import java.util.concurrent.{Callable, CountDownLatch, Executors}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{ContentHash, RunId}
import scholarchain.core.model.{Provenance, RunScope, SourceType}
import scholarchain.storage.dynamodb.*
import scholarchain.storage.dynamodb.AttrValue.*
import scholarchain.storage.s3.*

/** The ArtifactRegistry table: keys, idempotent registration, conflicts, serialization, scope, and
  * its derivation from the S3 run record (the registry is an index, not a second source of truth).
  */
class ArtifactRegistrySpec extends AnyFunSuite:
  import Fixtures.*

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val RunIdText = RunId.of(runManifest())
  private val OtherRun = RunId.of(runManifest(attempt = 2))
  private val L = ledgerLayout()
  private val Table = L.artifactRegistryTable.fold(e => fail(e.message), identity)

  private def artifact(
      id: String = "run/run-manifest.json",
      text: String = "manifest bytes",
      runId: String = RunIdText,
      scope: RunScope = RunScope.Bounded,
      env: DeploymentEnvironment = DeploymentEnvironment.Dev
  ): ArtifactRecord =
    val hash = ContentHash.of(text)
    ArtifactRecord(
      runId = runId,
      artifactId = id,
      location = s"s3://$ArtifactBucket/runs/x/$id",
      contentHash = hash,
      sizeBytes = text.length.toLong,
      contentType = "application/json",
      schemaVersion = "run-manifest-v1",
      runScope = scope,
      environment = env,
      snapshot = Snapshot,
      sourceUri = s"s3://$SparkBucket/out/$id",
      provenance = Provenance(
        SourceType.Scholarchain,
        id,
        Snapshot,
        runId,
        "run-manifest-v1",
        Some("graph-test-v1"),
        None,
        None,
        Some(hash)
      )
    )

  /** The only way to a registrable entry is the S3 run record (D-21 Q2). This builds a record that
    * carries exactly the fields of `a` and derives the entry from it, as the S1 loader's record
    * would. A descriptor that derivation itself refuses (for example a malformed run ID) is a Left.
    */
  private def derive(a: ArtifactRecord): Either[StorageError, ArtifactRegistry.DerivedArtifact] =
    val s3 = layout(a.runScope, a.environment)
    s3.runPrefix(StorageZone.Runs, a.runId).flatMap { prefix =>
      val rec = S3RunRecord(
        recordVersion = S3RunRecord.Version,
        runId = a.runId,
        runScope = a.runScope.wire,
        environment = a.environment.wire,
        outputRoot = s"s3://$SparkBucket/out",
        loadManifestUri = s"s3://$SparkBucket/out/s3-manifest.json",
        loadManifestHash = ContentHash.of("manifest"),
        runStatus = "SUCCEEDED",
        completionMarker = "_RUN_SUCCESS",
        snapshot = a.snapshot,
        inputSnapshots = Vector.empty,
        artifacts = Vector(
          RegisteredArtifact(
            key = prefix + a.artifactId,
            uri = a.location,
            contentHash = a.contentHash,
            sizeBytes = a.sizeBytes,
            contentType = a.contentType,
            sourceUri = a.sourceUri,
            provenance = a.provenance
          )
        ),
        tables = Vector.empty
      )
      ArtifactRegistry.fromS3RunRecord(rec, s3).map(_.head)
    }

  private def derived(
      id: String = "run/run-manifest.json",
      text: String = "manifest bytes",
      runId: String = RunIdText,
      scope: RunScope = RunScope.Bounded,
      env: DeploymentEnvironment = DeploymentEnvironment.Dev
  ): ArtifactRegistry.DerivedArtifact = ok(derive(artifact(id, text, runId, scope, env)))

  private def stored(s: InMemoryDynamoStore) =
    s.items(Table).filter(_.str("runId").exists(_ != "scholarchain-target"))

  // ------------------------------------------------------------------ keys and shape

  test("an artifact is addressed by run (partition) and artifact ID (sort)") {
    val s = ledgerStore()
    val a = artifact()
    assert(ok(ArtifactRegistry.register(s, L, ok(derive(a)))) == DynamoLoadOutcome.Created)
    assert(Table.schema == KeySchema("runId", Some("sk")))
    val item = stored(s).head
    assert(
      item.str("runId").contains(RunIdText) && item.str("sk").contains("run/run-manifest.json")
    )
    assert(ok(ArtifactRegistry.get(s, L, RunIdText, "run/run-manifest.json")).contains(a))
    assert(ok(ArtifactRegistry.get(s, L, RunIdText, "run/other.json")).isEmpty)
    assert(ok(ArtifactRegistry.get(s, L, OtherRun, "run/run-manifest.json")).isEmpty)
    assert(s.writeCount == 2, "the artifact and the scope item")
  }

  test("run-level facts are stored once: no duplicated run, snapshot, schema or hash attributes") {
    val s = ledgerStore()
    ok(ArtifactRegistry.register(s, L, derived()))
    val names = stored(s).head.attributes.keySet
    assert(!names.exists(n => n.toLowerCase.contains("ttl") || n.toLowerCase.contains("expire")))
    assert(!names.contains("provRunId") && !names.contains("provSnapshot"))
    assert(!names.contains("provSchemaVersion") && !names.contains("provContentHash"))
    assert(names.size == 15, names.toVector.sorted.toString)
  }

  test(
    "a run's artifacts list in artifact-ID order, only that run's, optionally below a directory"
  ) {
    val s = ledgerStore()
    val ids = List(
      "run/run-metrics.json",
      "run/run-manifest.json",
      "graph/edges/part-0.parquet",
      "index/rec.json"
    )
    ok(ArtifactRegistry.registerAll(s, L, ids.map(derived(_)).toVector))
    ok(ArtifactRegistry.register(s, L, derived("run/run-manifest.json", runId = OtherRun)))
    val all = ok(ArtifactRegistry.listRun(s, L, RunIdText, None, 100))
    assert(all.map(_.artifactId) == ids.sorted)
    val run = ok(ArtifactRegistry.listRun(s, L, RunIdText, Some("run"), 100))
    assert(run.map(_.artifactId) == Vector("run/run-manifest.json", "run/run-metrics.json"))
    assert(
      ok(ArtifactRegistry.listRun(s, L, RunIdText, Some("ru"), 100)).isEmpty,
      "a directory, not a text prefix"
    )
    assert(ok(ArtifactRegistry.listRun(s, L, OtherRun, None, 100)).size == 1)
    assert(err(ArtifactRegistry.listRun(
      s,
      L,
      RunIdText,
      None,
      3
    )).isInstanceOf[StorageError.TooLarge])
    assert(err(ArtifactRegistry.listRun(
      s,
      L,
      RunIdText,
      None,
      0
    )).isInstanceOf[StorageError.InvalidArgument])
  }

  test("a large run lists across query pages without loss") {
    val s = ledgerStore()
    val items = (1 to 25).map(i => artifact(f"data/part-$i%03d.parquet", s"bytes $i")).toVector
    ok(ArtifactRegistry.registerAll(s, L, items.map(i => ok(derive(i)))))
    val back = ok(ArtifactRegistry.listRun(s, L, RunIdText, Some("data"), 100))
    assert(back.map(_.artifactId) == items.map(_.artifactId).sorted)
  }

  // ------------------------------------------------------------------ idempotency and conflicts

  test("registering the same descriptor again is Unchanged and writes nothing") {
    val s = ledgerStore()
    ok(ArtifactRegistry.register(s, L, derived()))
    val writes = s.writeCount
    assert(ok(ArtifactRegistry.register(s, L, derived())) == DynamoLoadOutcome.Unchanged)
    val report = ok(ArtifactRegistry.registerAll(s, L, Vector(derived(), derived("run/b.json"))))
    assert(
      report.unchanged == Vector("run/run-manifest.json") && report.created == Vector("run/b.json")
    )
    assert(report.targetScope == LedgerScope.Result.Verified)
    assert(s.writeCount == writes + 1)
  }

  test("a different content hash under the same key is a conflict and the original stays") {
    val s = ledgerStore()
    ok(ArtifactRegistry.register(s, L, derived()))
    val before = stored(s)
    val e = err(ArtifactRegistry.register(s, L, derived(text = "other bytes")))
    assert(e.isInstanceOf[StorageError.ConflictingContent])
    assert(stored(s) == before)
    assert(ok(ArtifactRegistry.get(
      s,
      L,
      RunIdText,
      "run/run-manifest.json"
    )).get.contentHash == ContentHash.of("manifest bytes"))
  }

  test("the same hash with a changed descriptor attribute is also a conflict") {
    val base = artifact()
    val changed = List(
      "location" -> base.copy(location = s"s3://$ArtifactBucket/elsewhere/${base.artifactId}"),
      "size" -> base.copy(sizeBytes = base.sizeBytes + 1),
      "content type" -> base.copy(contentType = "text/plain"),
      "source URI" -> base.copy(sourceUri = "s3://other/place"),
      "provenance dataset" -> base.copy(provenance =
        base.provenance.copy(sourceDataset = SourceType.Dblp)
      )
    )
    changed.foreach { (what, c) =>
      val s = ledgerStore()
      ok(ArtifactRegistry.register(s, L, ok(derive(base))))
      val before = stored(s)
      assert(
        err(ArtifactRegistry.register(
          s,
          L,
          ok(derive(c))
        )).isInstanceOf[StorageError.ConflictingContent],
        what
      )
      assert(stored(s) == before, what)
    }
  }

  test("registerAll stops at the first conflict; entries before it stay and nothing is deleted") {
    val s = ledgerStore()
    ok(ArtifactRegistry.register(s, L, derived("run/b.json")))
    val batch = Vector(
      derived("run/a.json"),
      derived("run/b.json", text = "changed"),
      derived("run/c.json")
    )
    assert(err(ArtifactRegistry.registerAll(
      s,
      L,
      batch
    )).isInstanceOf[StorageError.ConflictingContent])
    assert(
      stored(s).map(_.str("sk").get) == Vector("run/a.json", "run/b.json"),
      "a.json stays; c.json never written"
    )
  }

  test("a lost acknowledgement on a registration is recognised on retry") {
    val inner = ledgerStore()
    val r = new RetryingDynamoStore(inner, RetryPolicy.NoWait)
    inner.injectLostAcknowledgements(2) // the scope claim, then the artifact
    assert(ok(ArtifactRegistry.register(r, L, derived())) == DynamoLoadOutcome.Unchanged)
    assert(r.retries == 2 && stored(inner).size == 1 && inner.writeCount == 2)
  }

  test("concurrent identical registrations: one Created") {
    val s = ledgerStore()
    val results = concurrently(8)(() => ok(ArtifactRegistry.register(s, L, derived())))
    assert(results.count(_ == DynamoLoadOutcome.Created) == 1)
    assert(s.writeCount == 2)
  }

  test("concurrent conflicting registrations: one wins and the rest are conflicts") {
    val s = ledgerStore()
    val next = new java.util.concurrent.atomic.AtomicInteger(0)
    val results = concurrently(8)(() =>
      ArtifactRegistry.register(s, L, derived(text = s"bytes ${next.getAndIncrement() % 2}"))
    )
    assert(results.count(_.isRight) == 4 && results.collect { case Left(e) => e }.size == 4)
    assert(
      results.collect { case Left(e) => e }.forall(_.isInstanceOf[StorageError.ConflictingContent])
    )
    assert(s.writeCount == 2)
  }

  // ------------------------------------------------------------------ validation

  test("an invalid descriptor is refused before anything is written, even the scope claim") {
    val a = artifact()
    val p = a.provenance
    val bad = List(
      "run ID" -> a.copy(runId = "run-1", provenance = p.copy(runId = "run-1")),
      "empty artifact ID" -> a.copy(artifactId = ""),
      "dot-dot segment" -> a.copy(artifactId = "../x"),
      "empty segment" -> a.copy(artifactId = "a//b"),
      "trailing slash" -> a.copy(artifactId = "a/"),
      "location not ending in the artifact ID" -> a.copy(location =
        s"s3://$ArtifactBucket/runs/x/other.json"
      ),
      "s3a scheme" -> a.copy(location = s"s3a://$ArtifactBucket/runs/x/${a.artifactId}"),
      "not an S3 location" -> a.copy(location = "https://example.org/x/run/run-manifest.json"),
      "bad hash" -> a.copy(contentHash = "md5:abc"),
      "negative size" -> a.copy(sizeBytes = -1),
      "bad content type" -> a.copy(contentType = "json"),
      "bad schema version" -> a.copy(
        schemaVersion = "has space",
        provenance = p.copy(schemaVersion = "has space")
      ),
      "bad snapshot" -> a.copy(
        snapshot = "bad snapshot",
        provenance = p.copy(snapshot = "bad snapshot")
      ),
      "snapshot set where a plain label is required" -> a.copy(
        snapshot = "a+b",
        provenance = p.copy(snapshot = "a+b")
      ),
      "blank source URI" -> a.copy(sourceUri = " "),
      "provenance run differs" -> a.copy(provenance = p.copy(runId = OtherRun)),
      "provenance snapshot differs" -> a.copy(provenance = p.copy(snapshot = "2020-01-01")),
      "provenance schema differs" -> a.copy(provenance = p.copy(schemaVersion = "other-v1")),
      "provenance hash differs" -> a.copy(provenance =
        p.copy(contentHash = Some(ContentHash.of("x")))
      ),
      "provenance hash absent" -> a.copy(provenance = p.copy(contentHash = None)),
      "blank provenance record ID" -> a.copy(provenance = p.copy(sourceRecordId = " ")),
      "bad policy version" -> a.copy(provenance = p.copy(policyVersion = Some("bad version")))
    )
    bad.foreach { (what, d) =>
      val s = ledgerStore()
      // the descriptor itself is invalid
      assert(err(ArtifactRegistry.check(d)).isInstanceOf[StorageError.Invalid], what)
      // and registration refuses it: derivation may already refuse it (a Left), otherwise the
      // register step does; either way nothing is written
      derive(d) match
        case Left(_) => ()
        case Right(x) if ArtifactRegistry.check(x.record).isLeft =>
          val e = err(ArtifactRegistry.register(s, L, x))
          assert(e.isInstanceOf[StorageError.Invalid], s"$what: ${e.message}")
        case Right(_) =>
          // derivation takes the schema version from the provenance, so these cannot differ
          assert(what == "provenance schema differs", what)
      assert(s.writeCount == 0, s"$what: nothing written")
    }
  }

  test("a descriptor for another scope or environment is refused with no write") {
    val s = ledgerStore()
    val full = err(ArtifactRegistry.register(s, L, derived(scope = RunScope.Full)))
    assert(full.isInstanceOf[StorageError.ScopeMismatch])
    val staging =
      err(ArtifactRegistry.register(s, L, derived(env = DeploymentEnvironment.Staging)))
    assert(staging.isInstanceOf[StorageError.ScopeMismatch])
    assert(s.writeCount == 0)
  }

  test("the same artifact twice in one registration is refused") {
    val s = ledgerStore()
    assert(err(ArtifactRegistry.registerAll(
      s,
      L,
      Vector(derived(), derived())
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(s.writeCount == 0)
  }

  test("lookups validate run ID and artifact ID") {
    val s = ledgerStore()
    assert(err(ArtifactRegistry.get(
      s,
      L,
      "run-1",
      "a.json"
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(ArtifactRegistry.get(
      s,
      L,
      RunIdText,
      "../a"
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(ArtifactRegistry.listRun(
      s,
      L,
      RunIdText,
      Some("a//b"),
      10
    )).isInstanceOf[StorageError.InvalidArgument])
  }

  // ------------------------------------------------------------------ serialization

  test("a descriptor survives toItem and fromItem unchanged, with optional provenance versions") {
    val a = artifact()
    val full = a.copy(provenance =
      a.provenance.copy(promptVersion = Some("prompt-v1"), modelVersion = Some("model-v2"))
    )
    assert(ok(ArtifactRecord.fromItem(a.toItem)) == a)
    assert(ok(ArtifactRecord.fromItem(full.toItem)) == full)
    assert(a.toItem.num("sizeBytes").contains(BigDecimal(a.sizeBytes)))
  }

  test("a missing, extra or mistyped attribute makes the item unreadable") {
    val attrs = artifact().toItem.attributes
    val broken = List(
      "missing hash" -> DynamoItem(attrs - "contentHash"),
      "missing location" -> DynamoItem(attrs - "location"),
      "missing dataset" -> DynamoItem(attrs - "provSourceDataset"),
      "extra attribute" -> DynamoItem(attrs + ("note" -> S("x"))),
      "duplicated provenance run" -> DynamoItem(attrs + ("provRunId" -> S(RunIdText))),
      "size as text" -> DynamoItem(attrs + ("sizeBytes" -> S("10"))),
      "fractional size" -> DynamoItem(attrs + ("sizeBytes" -> N(BigDecimal("1.5")))),
      "negative size" -> DynamoItem(attrs + ("sizeBytes" -> N(BigDecimal(-1)))),
      "unknown scope" -> DynamoItem(attrs + ("runScope" -> S("both"))),
      "unknown environment" -> DynamoItem(attrs + ("environment" -> S("prod"))),
      "unknown record version" -> DynamoItem(
        attrs + ("recordVersion" -> S("dynamodb-artifact-record-v0"))
      ),
      "unknown dataset" -> DynamoItem(attrs + ("provSourceDataset" -> S("wikipedia"))),
      "malformed hash" -> DynamoItem(attrs + ("contentHash" -> S("sha256:xyz"))),
      "location disagrees with the sort key" -> DynamoItem(attrs + ("sk" -> S("run/other.json")))
    )
    broken.foreach { (what, item) =>
      assert(err(ArtifactRecord.fromItem(item)).isInstanceOf[StorageError.Invalid], what)
    }
  }

  test("an unreadable stored item is reported by a lookup, never skipped") {
    val s = ledgerStore()
    ok(ArtifactRegistry.register(s, L, derived()))
    ok(s.update(
      Table,
      ArtifactRegistry.key(RunIdText, "run/run-manifest.json"),
      Map("sizeBytes" -> S("big")),
      Condition.AttributeExists("runId")
    ))
    assert(err(ArtifactRegistry.get(
      s,
      L,
      RunIdText,
      "run/run-manifest.json"
    )).isInstanceOf[StorageError.Invalid])
    assert(err(ArtifactRegistry.listRun(
      s,
      L,
      RunIdText,
      None,
      10
    )).isInstanceOf[StorageError.Invalid])
  }

  test("error text about stored attributes is escaped, plain ASCII") {
    val rlo = new String(Character.toChars(0x202e))
    val item = DynamoItem(artifact().toItem.attributes + (s"x${rlo}y\n" -> S("v")))
    val e = err(ArtifactRecord.fromItem(item))
    assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
  }

  // ------------------------------------------------------------------ scope (D-05)

  test("bounded and full use different tables and each table records its scope") {
    val full = ledgerLayout(RunScope.Full)
    val tf = full.artifactRegistryTable.fold(e => fail(e.message), identity)
    assert(tf.name != Table.name)
    val s = ledgerStore()
    ok(ArtifactRegistry.register(s, L, derived()))
    ok(ArtifactRegistry.register(s, full, derived(scope = RunScope.Full)))
    assert(s.items(tf).size == 2 && s.items(Table).size == 2)
    val scopeItem = ok(s.get(tf, ItemKey("scholarchain-target", Some("scope")))).get
    assert(scopeItem.str("runScope").contains("full"))
  }

  test("a table whose recorded scope differs is refused with no artifact written") {
    val s = ledgerStore()
    ok(s.put(
      Table,
      LedgerScope.itemFor(ArtifactRegistry.Schema, DeploymentEnvironment.Dev, RunScope.Full),
      Condition.AttributeNotExists("runId")
    ))
    assert(err(ArtifactRegistry.register(
      s,
      L,
      derived()
    )).isInstanceOf[StorageError.ScopeMismatch])
    assert(stored(s).isEmpty && s.writeCount == 1)
  }

  test("an item recorded under another scope is refused on read") {
    val s = ledgerStore()
    ok(LedgerScope.verifyOrClaim(s, L))
    ok(s.put(Table, artifact(scope = RunScope.Full).toItem, Condition.AttributeNotExists("runId")))
    assert(err(ArtifactRegistry.get(
      s,
      L,
      RunIdText,
      "run/run-manifest.json"
    )).isInstanceOf[StorageError.ScopeMismatch])
  }

  // ------------------------------------------------------------------ relation to the S3 run record

  private def loadedS3(run: SparkRun, l: KeyLayout) =
    val target = targetStore()
    ok(new S3RunLoader(run.store, target, l).load(run.outputRoot))
    val ref = ok(l.runScoped(StorageZone.Runs, run.runId, "index/s3-run-record.json"))
    val rec = upickle.default.read[S3RunRecord](ok(target.get(ref, 1 << 20)).get.text)
    (target, rec)

  test("entries for S1 artifacts are derived from the S3 run record and agree with the objects") {
    val run = sparkRun()
    val s3 = layout()
    val (target, rec) = loadedS3(run, s3)
    val fromRecord = ok(ArtifactRegistry.fromS3RunRecord(rec, s3))
    val entries = fromRecord.map(_.record)
    assert(entries.map(_.artifactId) == Vector("run/run-manifest.json", "run/run-metrics.json"))
    val dyn = ledgerStore()
    val lay = ledgerLayout()
    val report = ok(ArtifactRegistry.registerAll(dyn, lay, fromRecord))
    assert(report.created.size == 2)
    entries.foreach { d =>
      val ref = ok(s3.runScoped(StorageZone.Runs, run.runId, d.artifactId))
      val obj = ok(target.get(ref, 1 << 20)).get
      assert(obj.head.contentHash == d.contentHash, "the registry holds what the object holds")
      assert(d.location == ref.uri && d.sizeBytes == obj.bytes.length.toLong)
      assert(d.runId == run.runId && d.snapshot == rec.snapshot)
      assert(ok(ArtifactRegistry.get(dyn, lay, run.runId, d.artifactId)).contains(d))
    }
    // registering again from the same record is a no-op
    assert(ok(ArtifactRegistry.registerAll(dyn, lay, fromRecord)).created.isEmpty)
  }

  test("only an entry derived from the S3 run record can be registered (D-21 Q2)") {
    // the positive control: the same call compiles with a derived entry
    assertCompiles("ArtifactRegistry.register(ledgerStore(), L, derived())")
    assertCompiles("ArtifactRegistry.registerAll(ledgerStore(), L, Vector(derived()))")
    // a plain descriptor, or a hand-built wrapper, does not compile
    assertDoesNotCompile("ArtifactRegistry.register(ledgerStore(), L, artifact())")
    assertDoesNotCompile("ArtifactRegistry.registerAll(ledgerStore(), L, Vector(artifact()))")
    // No other code can build one, not even code inside the package scholarchain.storage.dynamodb
    // (DerivedArtifactProbe compiles from there). The error must be the constructor's access
    // error, and the positive controls show the type check itself finds the class.
    import scala.compiletime.testing.typeCheckErrors
    assert(DerivedArtifactProbe.control.isEmpty)
    val direct = DerivedArtifactProbe.construct
    assert(
      direct.nonEmpty && direct.forall(_.message.contains("cannot be accessed")),
      direct.map(_.message).toString
    )
    // a subclass is refused twice over: the class is final, and the constructor is not accessible
    val sub = DerivedArtifactProbe.constructSubclass.map(_.message)
    assert(
      sub.exists(_.contains("cannot be accessed")) && sub.exists(_.contains("final")),
      sub.toString
    )
    // and from outside the package, the same refusal; the positive controls type-check
    assert(typeCheckErrors("ArtifactRegistry.register(ledgerStore(), L, derived())").isEmpty)
    assert(typeCheckErrors("val x: ArtifactRegistry.DerivedArtifact = derived()").isEmpty)
    val outside = typeCheckErrors("new ArtifactRegistry.DerivedArtifact(artifact())")
    assert(outside.nonEmpty && outside.forall(_.message.contains("cannot be accessed")))
    // the wrapper holds the descriptor exactly as derived
    val d = derived()
    assert(d.record == artifact())
  }

  test("a null entry or a null collection is InvalidArgument, never an NPE (D-23 nit 4)") {
    val s = ledgerStore()
    val none: ArtifactRegistry.DerivedArtifact = null
    val nullVector: Vector[ArtifactRegistry.DerivedArtifact] = null
    val withNull = Vector(derived(), none)
    assert(err(ArtifactRegistry.register(s, L, none)).isInstanceOf[StorageError.InvalidArgument])
    assert(
      err(ArtifactRegistry.registerAll(s, L, nullVector)).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(ArtifactRegistry.registerAll(
        s,
        L,
        Vector(none)
      )).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      err(ArtifactRegistry.registerAll(s, L, withNull)).isInstanceOf[StorageError.InvalidArgument]
    )
    assert(s.writeCount == 0 && s.callCount == 0, "refused before any store call")
    // positive control: a valid entry still registers
    assert(ok(ArtifactRegistry.register(s, L, derived())) == DynamoLoadOutcome.Created)
  }

  test("a run record for another environment or scope, or with a key outside the run, is refused") {
    val run = sparkRun()
    val s3 = layout()
    val (_, rec) = loadedS3(run, s3)
    assert(err(ArtifactRegistry.fromS3RunRecord(
      rec,
      layout(RunScope.Full)
    )).isInstanceOf[StorageError.ScopeMismatch])
    assert(err(ArtifactRegistry.fromS3RunRecord(
      rec,
      layout(env = DeploymentEnvironment.Staging)
    )).isInstanceOf[StorageError.ScopeMismatch])
    val stray =
      rec.copy(artifacts = rec.artifacts.map(_.copy(key = "elsewhere/run/run-manifest.json")))
    assert(err(ArtifactRegistry.fromS3RunRecord(stray, s3)).isInstanceOf[StorageError.Invalid])
    val badScope = rec.copy(runScope = "both")
    assert(err(ArtifactRegistry.fromS3RunRecord(badScope, s3)).isInstanceOf[StorageError.Invalid])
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
