package scholarchain.storage.vectors

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DeploymentEnvironment, VectorLoadSettings}
import scholarchain.core.ids.ContentHash
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.{
  DeterministicTextEmbedder,
  EmbeddingModelIdentity,
  ModelCallError,
  TextEmbedder
}
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.dynamodb.{
  AttrValue,
  Condition,
  DynamoItem,
  DynamoStore,
  InMemoryDynamoStore,
  ItemKey,
  LedgerLayout,
  LedgerOutcome,
  RetryPolicy,
  SortCondition,
  TableDef,
  WriteResult
}
import scholarchain.storage.neptune.{NeptuneFixtures, PointerStep}
import scholarchain.storage.s3.{
  InMemoryObjectStore,
  ObjectStoreSummaryTextCheck,
  S3LoadReport,
  S3RunLoader,
  SummaryTextCheck
}
import scholarchain.storage.vectors.VectorFixtures.*

/** S4b: the S3 Vectors loader, end to end against the in-memory index, the in-memory DynamoDB fake
  * and a deterministic embedder that counts its calls. No AWS, no model call, no SDK.
  *
  * Tests (a) to (g) are the ones the Phase 6 binding decisions D-02 to D-04 require; the others pin
  * the pointer, the retry policy, rejected vectors, the ledger and the absence of a delete.
  */
class S3VectorsRunLoaderSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val AllTypes = VectorIndexType.values.toVector

  /** A test interposer on the DynamoDB port, for pointer writes and pointer reads. */
  private final class Wrapped(val inner: InMemoryDynamoStore) extends DynamoStore:
    var failPointerReads = false

    /** Pointer write calls and pointer read calls that reached the store (a counted call is counted
      * even when a fault is injected into it).
      */
    var pointerWrites = 0
    var pointerReads = 0
    var onPointerWrite
        : (ItemKey, () => Either[StorageError, WriteResult]) => Either[StorageError, WriteResult] =
      (_, run) => run()
    def limits = inner.limits
    private def pointer(k: ItemKey) = k.sort.exists(_.startsWith(VectorLayout.PointerSortKeyPrefix))
    def put(t: TableDef, item: DynamoItem, c: Condition) =
      val key = ItemKey(
        item.str("runId").getOrElse(""),
        item.str("sk")
      )
      if pointer(key) then
        pointerWrites += 1
        onPointerWrite(key, () => inner.put(t, item, c))
      else inner.put(t, item, c)
    def get(t: TableDef, k: ItemKey) =
      if pointer(k) then pointerReads += 1
      if failPointerReads && pointer(k) then
        Left(StorageError.IntegrityFailure("injected read fault"))
      else inner.get(t, k)
    def update(t: TableDef, k: ItemKey, set: Map[String, AttrValue], c: Condition) =
      if pointer(k) then
        pointerWrites += 1
        onPointerWrite(k, () => inner.update(t, k, set, c))
      else inner.update(t, k, set, c)
    def query(
        t: TableDef,
        p: String,
        s: Option[SortCondition],
        n: Int,
        after: Option[ItemKey]
    ) = inner.query(t, p, s, n, after)

  /** One deployment's stores. */
  private final class Env(
      val l: VectorLayout = layout(),
      val ledgerLayout: LedgerLayout = Fixtures.ledgerLayout(),
      limits: VectorLimits = VectorLimits.Default,
      createIndexes: Boolean = true,
      val model: EmbeddingModelIdentity = Model
  ):
    val admin: InMemoryVectorIndexAdmin = VectorFixtures.admin()
    // Terraform's part (D-39 item 4): the loader itself can only verify
    if createIndexes then provision(admin, l, model)
    val vectors = new InMemoryVectorStore(l.allIndexes.toSet, model.dimension, limits)
    val inner: InMemoryDynamoStore = Fixtures.ledgerStore()
    val dyn = new Wrapped(inner)
    val embedder = new DeterministicTextEmbedder(model)
    val dynLedger = new DynamoVectorLoadLedger(inner, ledgerLayout, RetryPolicy.NoWait)

    /** The ordinary-S3 target of the S3 load (D-40 item 2), with the keys of this deployment. */
    val textKeys = Fixtures.layout(l.runScope, l.environment)
    val textStore: InMemoryObjectStore = Fixtures.targetStore()
    val realTexts: SummaryTextCheck = new ObjectStoreSummaryTextCheck(textStore, textKeys)

    /** The S3 load of `v` with the summary-text writer. */
    def loadTexts(v: VectorRun): Either[StorageError, S3LoadReport] =
      new S3RunLoader(
        v.run.store,
        textStore,
        textKeys,
        Some(new S3VectorsSummaryTexts(v.run.store, v.source, l.runScope))
      ).load(v.run.outputRoot)

    def loader(
        v: VectorRun,
        embedder: TextEmbedder = this.embedder,
        retry: RetryPolicy = RetryPolicy.NoWait,
        ledger: VectorLoadLedger = dynLedger,
        tokens: () => String = () => VectorRunPointer.freshToken(),
        maxInventory: Int = S3VectorsRunLoader.MaxInventoryPerIndex,
        texts: SummaryTextCheck = assumeTexts(l),
        maxRejects: Int = 0
    ) =
      new S3VectorsRunLoader(
        v.run.store,
        v.source,
        l,
        admin,
        vectors,
        embedder,
        dyn,
        ledgerLayout,
        ledger,
        texts,
        retry,
        loadTokens = tokens,
        maxInventory = maxInventory,
        settings = VectorLoadSettings(maxRejects)
      )

    def load(v: VectorRun): VectorLoadAttempt = loader(v).load(v.run.outputRoot)

    /** The ONE shared current-run pointer of all five indexes. */
    def pointer: Option[VectorRunPointer] =
      ok(VectorRunPointers.read(inner, ledgerLayout, l))

    def index(t: VectorIndexType): VectorIndexRef = l.indexRef(t)

    def storedMeta(t: VectorIndexType, key: String): VectorMetadata =
      val sv = vectors.stored(index(t), key).getOrElse(fail(s"$key is not in ${t.wire}"))
      ok(VectorMetadata.fromJson(ujson.Obj.from(sv.metadata.obj), VectorLimits.Default))

    def embeddingOf(t: VectorIndexType, key: String): Vector[Float] =
      vectors.stored(index(t), key).flatMap(_.embedding).getOrElse(fail(s"no embedding for $key"))

    /** Everything an index holds, metadata hashes by key, read through the port. */
    def inventory(t: VectorIndexType): Map[String, String] =
      def page(token: Option[String], acc: Map[String, String]): Map[String, String] =
        val p = ok(vectors.list(index(t), token, 500))
        val all = acc ++ p.vectors.map(v => v.key -> InventoryVector.hashOf(v.metadata))
        p.next.fold(all)(n => page(Some(n), all))
      page(None, Map.empty)

    def untouched(): Unit =
      assert(embedder.calls == 0, "no embedding call")
      assert(vectors.putCalls == 0 && vectors.vectorsPut == 0, "no put")
      assert(vectors.listCalls == 0 && vectors.getCalls == 0, "no read of an index")
      assert(inner.writeCount == 0, "no ledger or pointer write")

  private def keyOf(d: Doc): String = row(d, "x")("summaryId").str

  private def keyOf(r: VectorRun, documentType: String): String =
    r.rows.find(_.value("documentType").str == documentType).get("summaryId").str

  private def typeOf(documentType: String): VectorIndexType =
    ok(VectorIndexType.forDocumentType(documentType))

  private val ResearcherDoc: Doc = Docs.head
  private val TopicDoc: Doc = Docs.last

  /** A researcher-profile doc for another researcher (more vectors in one index). */
  private def researcher(id: String, text: String): Doc =
    Doc("researcher-profile", id, Some(Window), text, Vector(id))

  private def withDocs(extra: Vector[Doc]): SparkRunEdit =
    run => rows => rows ++ extra.map(row(_, run.runId))

  private type SparkRunEdit = Fixtures.SparkRun => Vector[ujson.Obj] => Vector[ujson.Obj]

  private def replaceDoc(documentType: String, doc: Doc): SparkRunEdit =
    run =>
      rows =>
        rows.map(r =>
          if r.value("documentType").str == documentType then row(doc, run.runId) else r
        )

  /** An index entry as an older load or another tool would have left it. */
  private def entry(
      t: VectorIndexType,
      key: String,
      entityId: String,
      text: String,
      runId: String,
      model: EmbeddingModelIdentity = Model
  ): VectorToPut =
    val meta = VectorMetadata(
      t.documentType,
      entityId,
      if VectorIndexType.isWindowed(t) then Some(Window) else None,
      runId,
      Fixtures.Snapshot,
      "src-digest#all-years",
      MetricVersion,
      model.modelId,
      model.modelVersion,
      Vector(entityId),
      ContentHash.of(text)
    )
    VectorToPut(key, DeterministicTextEmbedder.vectorFor(model, text, model.dimension), meta)

  private val OldRun = vectorRun(attempt = 7).run.runId

  // ------------------------------------------------------------------ the first load

  test("first load: each record is embedded once and put once, every pointer is generation 1") {
    val e = new Env
    val v = vectorRun()
    val a = e.load(v)
    val r = ok(a.result)
    assert(r.runId == v.run.runId)
    assert(r.counts == IndexChangeCounts(
      created = 5,
      reembedded = 0,
      metadataRewritten = 0,
      unchanged = 0
    ))
    assert(r.embedCalls == 5 && e.embedder.calls == 5 && r.storedEmbeddingReads == 0)
    assert(r.putCalls == 5 && e.vectors.vectorsPut == 5 && r.retries == 0)
    assert(r.rejected.isEmpty && r.rejectedTotal == 0 && r.deletionPlan.isEmpty)
    // ONE pointer for all five indexes, generation 1, recording the embedding model (D-39)
    val p = e.pointer.getOrElse(fail("no pointer"))
    assert(p.runId == v.run.runId && p.generation == 1L && p.model == Model)
    assert(r.pointer == p && r.previousPointer.isEmpty && r.pointerStep == PointerStep.Advanced)
    assert(e.dyn.pointerWrites == 1, "the pointer is written exactly once, not once per index")
    // law 3: the model identity is stored with every vector, the run's own ID is on every vector
    v.rows.foreach { row =>
      val t = typeOf(row.value("documentType").str)
      val m = e.storedMeta(t, row("summaryId").str)
      assert(m.runId == v.run.runId)
      assert(m.embeddingModelId == Model.modelId && m.embeddingModelVersion == Model.modelVersion)
      assert(e.embeddingOf(t, row("summaryId").str).size == Model.dimension)
    }
    assert(a.ledger.isInstanceOf[LedgerOutcome.Recorded])
  }

  // ------------------------------------------------------------------ (e) the unchanged rerun

  test(
    "e: an identical rerun of the same run makes no embedding, no read, no put, no pointer or ledger write"
  ) {
    val e = new Env
    val v = vectorRun()
    ok(e.load(v).result)
    val tokens = e.pointer
    val pointerWrites = e.dyn.pointerWrites
    val embeds = e.embedder.calls
    val puts = e.vectors.putCalls
    val gets = e.vectors.getCalls
    val writes = e.inner.writeCount
    val r = ok(e.load(v).result)
    assert(r.embedCalls == 0 && e.embedder.calls == embeds)
    assert(r.putCalls == 0 && e.vectors.putCalls == puts)
    assert(r.storedEmbeddingReads == 0 && e.vectors.getCalls == gets)
    assert(r.counts == IndexChangeCounts(0, 0, 0, 5))
    assert(r.deletionPlan.isEmpty, "zero deletes: nothing outside the run")
    assert(e.vectors.keys(e.index(typeOf("topic"))).size == 1)
    assert(e.pointer == tokens, "generation and token untouched")
    assert(e.dyn.pointerWrites == pointerWrites, "no pointer call at all")
    assert(r.pointerStep == PointerStep.AlreadyCurrent)
    assert(e.inner.writeCount == writes, "the ledger writes nothing for an unchanged rerun")
  }

  // ------------------------------------------------------------------ a new run, unchanged text

  test(
    "a new run with unchanged text: no embedding, metadata put with the stored embedding, pointer advanced"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val before = v1.rows.map { row =>
      val t = typeOf(row.value("documentType").str)
      (t, row("summaryId").str, e.embeddingOf(t, row("summaryId").str))
    }
    val old = e.pointer.get
    val v2 = vectorRun(attempt = 2)
    assert(v2.run.runId != v1.run.runId)
    val embeds = e.embedder.calls
    val r = ok(e.load(v2).result)
    assert(e.embedder.calls == embeds && r.embedCalls == 0, "text unchanged: no embedding")
    assert(r.counts == IndexChangeCounts(0, 0, 5, 0))
    assert(r.storedEmbeddingReads == 5 && r.putCalls == 5)
    assert(r.deletionPlan.isEmpty, "zero deletes: the same keys")
    before.foreach { (t, key, emb) =>
      assert(
        e.embeddingOf(t, key) == emb,
        "the whole vector was rewritten with the stored embedding"
      )
      assert(e.storedMeta(t, key).runId == v2.run.runId)
    }
    val p = e.pointer.get
    assert(p.runId == v2.run.runId && p.generation == 2L && p.loadToken != old.loadToken)
    assert(r.previousPointer.contains(old) && r.pointerStep == PointerStep.Advanced)
  }

  // ------------------------------------------------------------------ (a) metadata only

  test("a: a metadata-only change updates the metadata and makes no embedding call") {
    val e = new Env
    ok(e.load(vectorRun()).result)
    // same attempt, so the same run ID; sourceVersion, metricVersion and evidence differ
    def changed: SparkRunEdit = _ =>
      rows =>
        rows.map { r =>
          val c = copyRow(r)
          c("sourceVersion") = "src-digest#other-years"
          c("metricVersion") = "metrics-other"
          c("evidenceIds") = ujson.Arr.from(
            (r(
              "evidenceIds"
            ).arr.map(_.str).toVector :+ NeptuneFixtures.R3).distinct.map(ujson.Str(_))
          )
          c
        }
    val v = vectorRun(edit = changed)
    val embeds = e.embedder.calls
    val r = ok(e.load(v).result)
    assert(e.embedder.calls == embeds && r.embedCalls == 0)
    assert(r.counts == IndexChangeCounts(0, 0, 5, 0))
    val key = keyOf(v, "researcher-profile")
    val m = e.storedMeta(VectorIndexType.ResearcherProfile, key)
    assert(m.sourceVersion == "src-digest#other-years" && m.metricVersion == "metrics-other")
    assert(m.evidenceIds.contains(NeptuneFixtures.R3))
    assert(r.pointer.generation == 2L, "a load that put anything stores a new generation")
  }

  // ------------------------------------------------------------------ (f) overwritten on load

  test(
    "f: runId, snapshotId, sourceVersion, metricVersion and evidenceIds of reused vectors are overwritten"
  ) {
    val e = new Env
    val v = vectorRun(attempt = 2)
    // an index as an older run left it: every overwritten column differs, the keys are the same
    v.rows.foreach { row =>
      val t = typeOf(row.value("documentType").str)
      val fresh = entry(t, row("summaryId").str, row("entityId").str, row("text").str, OldRun)
      val stale = fresh.metadata.copy(
        snapshotId = "snap-old",
        sourceVersion = "old-src",
        metricVersion = "old-metric",
        evidenceIds = Vector(NeptuneFixtures.R3)
      )
      e.vectors.seed(e.index(t), Vector(fresh.copy(metadata = stale)))
    }
    val r = ok(e.load(v).result)
    assert(r.embedCalls == 0 && r.counts.metadataRewritten == 5)
    v.rows.foreach { row =>
      val t = typeOf(row.value("documentType").str)
      val m = e.storedMeta(t, row("summaryId").str)
      assert(m.runId == v.run.runId, "runId")
      assert(m.snapshotId == row("snapshotId").str, "snapshotId")
      assert(m.sourceVersion == row("sourceVersion").str, "sourceVersion")
      assert(m.metricVersion == row("metricVersion").str, "metricVersion")
      assert(m.evidenceIds == row("evidenceIds").arr.map(_.str).toVector, "evidenceIds")
    }
    // the run ID of every vector in the index is this run's (D-32 lesson)
    AllTypes.foreach(t =>
      e.vectors.keys(e.index(t)).foreach(k => assert(e.storedMeta(t, k).runId == v.run.runId))
    )
  }

  // ------------------------------------------------------------------ (b) text change

  test(
    "b: a text change gives a new key that is embedded and put; the old key stays and is planned for deletion"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val oldKey = keyOf(v1, "topic")
    val revised = TopicDoc.copy(text = "Topic summary text, revised.")
    val v2 = vectorRun(attempt = 2, edit = replaceDoc("topic", revised))
    val newKey = keyOf(v2, "topic")
    assert(newKey != oldKey)
    val embeds = e.embedder.calls
    val r = ok(e.load(v2).result)
    assert(e.embedder.calls == embeds + 1 && r.embedCalls == 1, "only the new text is embedded")
    assert(e.embedder.texts.last == revised.text)
    val topic = VectorIndexType.TopicInstitutionSummary
    val keys = e.vectors.keys(e.index(topic))
    assert(keys.toSet == Set(oldKey, newKey), "the old key stays in the index")
    assert(e.storedMeta(topic, newKey).runId == v2.run.runId)
    assert(e.storedMeta(topic, oldKey).runId == v1.run.runId, "the old vector is left as it is")
    val sec = r.deletionPlan.sections.find(_.indexType == topic).get
    assert(sec.deletions.map(_.key) == Vector(oldKey))
    assert(sec.deletions.head.storedRunId.contains(v1.run.runId))
    assert(r.deletionPlan.requiresHumanApproval && r.deletionPlan.deletions.size == 1)
    assert(r.counts == IndexChangeCounts(
      created = 1,
      reembedded = 0,
      metadataRewritten = 4,
      unchanged = 0
    ))
    // the plan's digests are of the real states
    val hashes = e.inventory(topic)
    assert(sec.beforeCount == 1 && sec.afterLoadCount == 2 && sec.expectedAfterCount == 1)
    assert(sec.afterLoadDigest == VectorInventoryDigest.of(hashes))
    assert(sec.expectedAfterDigest == VectorInventoryDigest.of(hashes - oldKey))
    assert(sec.beforeDigest == VectorInventoryDigest.of(Map(oldKey -> hashes(oldKey))))
    val json = r.deletionPlan.toJson
    assert(json("planVersion").str == VectorDeletionPlan.Version)
    assert(json("requiresHumanApproval").bool)
    assert(json("indexes").arr.size == 5)
  }

  // ------------------------------------------------------------------ (c) another model

  test("c: another embedding model version re-embeds every vector and stores the new identity") {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val key = keyOf(v1, "researcher-profile")
    val before = e.embeddingOf(VectorIndexType.ResearcherProfile, key)
    val m2 = ok(EmbeddingModels.of(Model.modelId, "v2", Model.dimension, Model.metric))
    val e2 = new DeterministicTextEmbedder(m2)
    val v2 = vectorRun(attempt = 2)
    val r = ok(e.loader(v2, embedder = e2).load(v2.run.outputRoot).result)
    assert(e2.calls == 5 && r.embedCalls == 5 && r.storedEmbeddingReads == 0)
    assert(r.counts == IndexChangeCounts(0, 5, 0, 0))
    val m = e.storedMeta(VectorIndexType.ResearcherProfile, key)
    assert(m.embeddingModelVersion == "v2" && m.embeddingModelId == Model.modelId)
    assert(e.embeddingOf(VectorIndexType.ResearcherProfile, key) != before)
  }

  test("c: another embedding model ID re-embeds as well") {
    val e = new Env
    ok(e.load(vectorRun(attempt = 1)).result)
    val m2 = ok(EmbeddingModels.of(
      "other-model",
      Model.modelVersion,
      Model.dimension,
      Model.metric
    ))
    val e2 = new DeterministicTextEmbedder(m2)
    val v2 = vectorRun(attempt = 2)
    val r = ok(e.loader(v2, embedder = e2).load(v2.run.outputRoot).result)
    assert(r.counts.reembedded == 5 && e2.calls == 5)
  }

  test("c: an index of another dimension is refused before any write (the model does not fit)") {
    val e = new Env
    val m2 = ok(EmbeddingModels.of("big", "v1", Model.dimension * 2, Model.metric))
    val e2 = new DeterministicTextEmbedder(m2)
    val v = vectorRun()
    val a = e.loader(v, embedder = e2).load(v.run.outputRoot)
    assert(a.result.isLeft)
    e.untouched()
    assert(e2.calls == 0)
  }

  // ------------------------------------------------------------------ (d) the gate

  test(
    "d: no deletion plan, no write and no embedding unless the manifest is COMPLETE with its marker"
  ) {
    val bad = Vector(
      "not complete" -> vectorRun(status = "COMPLETED_WITH_INVARIANT_FAILURES", loadable = false),
      "not loadable" -> vectorRun(manifestEdit = o => o("loadable") = false),
      "no marker" -> vectorRun(withMarker = false)
    )
    bad.foreach { (name, v) =>
      val e = new Env
      // the index already holds a key that this run does not contain
      e.vectors.seed(
        e.index(VectorIndexType.TopicInstitutionSummary),
        Vector(entry(
          VectorIndexType.TopicInstitutionSummary,
          "orphan",
          NeptuneFixtures.Topic1,
          "old",
          OldRun
        ))
      )
      val a = e.loader(v).load(v.run.outputRoot)
      // either NotLoadable (the gate) or Invalid (a manifest that contradicts itself): never a load
      assert(a.result.isLeft, name)
      if name != "not loadable" then
        assert(err(a.result).isInstanceOf[StorageError.NotLoadable], name)
      assert(a.rejections.isEmpty)
      assert(e.embedder.calls == 0 && e.vectors.putCalls == 0 && e.vectors.vectorsPut == 0, name)
      assert(e.vectors.listCalls == 0, s"$name: no inventory, so no deletion plan can exist")
      assert(e.pointer.isEmpty, name)
    }
    // the COMPLETE run with its marker does produce a plan for the same orphan
    val e = new Env
    e.vectors.seed(
      e.index(VectorIndexType.TopicInstitutionSummary),
      Vector(entry(
        VectorIndexType.TopicInstitutionSummary,
        "orphan",
        NeptuneFixtures.Topic1,
        "old",
        OldRun
      ))
    )
    val r = ok(e.load(vectorRun()).result)
    assert(r.deletionPlan.deletions.map(_.key) == Vector("orphan"))
    assert(r.deletionPlan.requiresHumanApproval)
  }

  // ------------------------------------------------------------------ (g) scope

  test("g: a run of another scope is refused with zero writes and zero embeds") {
    val e = new Env(layout(RunScope.Full), Fixtures.ledgerLayout(RunScope.Full))
    val v = vectorRun(scope = "bounded")
    val a = e.loader(v).load(v.run.outputRoot)
    err(a.result) match
      case m: StorageError.ScopeMismatch => assert(m.expected == "full" && m.recorded == "bounded")
      case other => fail(s"expected ScopeMismatch, got $other")
    e.untouched()
    assert(v.source.reads.isEmpty)
    assert(a.ledger.isInstanceOf[LedgerOutcome.NotRecorded])
  }

  test(
    "g: a ledger layout of another environment or scope than the vector layout is refused before anything is read"
  ) {
    val v = vectorRun()
    val envMix = new Env(layout(), Fixtures.ledgerLayout(env = DeploymentEnvironment.Staging))
    assert(err(envMix.load(v).result).isInstanceOf[StorageError.ScopeMismatch])
    envMix.untouched()
    val scopeMix = new Env(layout(), Fixtures.ledgerLayout(scope = RunScope.Full))
    assert(err(scopeMix.load(v).result).isInstanceOf[StorageError.ScopeMismatch])
    scopeMix.untouched()
    assert(v.source.reads.isEmpty)
  }

  test(
    "g: an index that is missing, unclaimed or claimed for another scope is refused before any write"
  ) {
    val v = vectorRun()
    val missing = new Env(createIndexes = false)
    err(missing.load(v).result) match
      case m: StorageError.IndexMissing => assert(m.index == missing.l.indexRef(AllTypes.head).show)
      case other => fail(s"expected IndexMissing, got $other")
    assert(missing.admin.indexNames.isEmpty, "the loader never creates an index")
    missing.untouched()

    val unclaimed = new Env(createIndexes = false)
    AllTypes.foreach(t =>
      unclaimed.admin.adopt(
        VectorIndexInfo(
          unclaimed.l.indexRef(t),
          Model.dimension,
          DistanceMetric.of(Model.metric),
          VectorMetadataSchema.NonFilterableKeys,
          Map.empty
        )
      )
    )
    assert(err(unclaimed.load(v).result).isInstanceOf[StorageError.TargetNotClaimed])
    unclaimed.untouched()

    val other = new Env(createIndexes = false)
    val full = layout(RunScope.Full)
    AllTypes.foreach(t =>
      other.admin.adopt(
        VectorIndexInfo(
          other.l.indexRef(t),
          Model.dimension,
          DistanceMetric.of(Model.metric),
          VectorMetadataSchema.NonFilterableKeys,
          full.claimFor(t).toTags
        )
      )
    )
    assert(err(other.load(v).result).isInstanceOf[StorageError.ScopeMismatch])
    other.untouched()
  }

  // ------------------------------------------------------------------ key-bound metadata

  test(
    "a stored vector under a run key with other key-bound metadata is refused before any write"
  ) {
    val e = new Env
    val v = vectorRun()
    val key = keyOf(v, "researcher-profile")
    val t = VectorIndexType.ResearcherProfile
    // same key, another entity: a key must never refer to different data
    e.vectors.seed(
      e.index(t),
      Vector(entry(t, key, NeptuneFixtures.R2, ResearcherDoc.text, OldRun))
    )
    val a = e.load(v)
    assert(err(a.result).isInstanceOf[StorageError.IntegrityFailure])
    assert(e.embedder.calls == 0 && e.vectors.putCalls == 0 && e.vectors.vectorsPut == 0)
    assert(e.pointer.isEmpty)
    // a stored text hash that differs is refused the same way
    val e2 = new Env
    e2.vectors.seed(
      e2.index(t),
      Vector(entry(t, key, ResearcherDoc.entityId, "other text", OldRun))
    )
    assert(err(e2.load(v).result).isInstanceOf[StorageError.IntegrityFailure])
    assert(e2.vectors.putCalls == 0)
  }

  test(
    "a stored vector under a run key whose metadata cannot be read is refused, not overwritten"
  ) {
    val e = new Env
    val v = vectorRun()
    val key = keyOf(v, "topic")
    e.vectors.seedRaw(
      e.index(VectorIndexType.TopicInstitutionSummary),
      key,
      ujson.Obj("junk" -> "x")
    )
    assert(err(e.load(v).result).isInstanceOf[StorageError.IntegrityFailure])
    assert(e.vectors.putCalls == 0 && e.embedder.calls == 0)
  }

  test(
    "a stored vector outside the run with unreadable metadata is listed in the plan with only its key"
  ) {
    val e = new Env
    val t = VectorIndexType.TopicInstitutionSummary
    e.vectors.seedRaw(e.index(t), "foreign", ujson.Obj("junk" -> "x"))
    val r = ok(e.load(vectorRun()).result)
    val d = r.deletionPlan.deletions.find(_.key == "foreign").get
    assert(d.documentType.isEmpty && d.entityId.isEmpty && d.storedRunId.isEmpty)
    assert(e.vectors.keys(e.index(t)).contains("foreign"))
  }

  // ------------------------------------------------------------------ pointer: last, read order, CAS

  test(
    "the shared pointer is advanced last and all-or-nothing: a failure on ANY index leaves it on the previous run for all five"
  ) {
    AllTypes.zipWithIndex.foreach { (failing, i) =>
      val k = i + 1
      val e = new Env
      val v1 = vectorRun(attempt = 1)
      ok(e.load(v1).result)
      val before = e.pointer
      assert(before.exists(p => p.runId == v1.run.runId && p.generation == 1L))
      val writesBefore = e.dyn.pointerWrites
      val v2 = vectorRun(attempt = 2)
      // the k-th put of the second load (the k-th index; one record each) fails permanently, not
      // about one vector
      e.vectors.failPutCall(e.vectors.putCalls + k, StorageError.IntegrityFailure("injected"))
      val a = e.load(v2)
      assert(err(a.result).isInstanceOf[StorageError.IntegrityFailure], failing.wire)
      assert(e.pointer == before, s"no pointer moved when index $k (${failing.wire}) failed")
      assert(e.dyn.pointerWrites == writesBefore, "not even a pointer write was attempted")
      // visible failure: the first k-1 indexes already carry the new run ID, recorded in the ledger
      val rec = ok(e.dynLedger.get(v2.run.runId)).get
      assert(rec.status == VectorLoadRecord.Failed)
      assert(rec.lastFailure.get.step == s"put-${failing.wire}-batch-1")
      assert(rec.pointerBefore == VectorPointerState.Known(v1.run.runId, 1L))
      assert(rec.pointerAfter == rec.pointerBefore, "the shared pointer stayed on the previous run")
      a.ledger match
        case LedgerOutcome.Recorded(status, _, _) => assert(status == "FAILED")
        case other => fail(s"expected a recorded failure, got $other")
      // recovery is a rerun of the same run: only the vectors still carrying the old run ID are put
      val r = ok(e.load(v2).result)
      assert(r.counts == IndexChangeCounts(0, 0, 5 - (k - 1), k - 1), r.counts.toString)
      assert(r.embedCalls == 0)
      val after = e.pointer.get
      assert(after.runId == v2.run.runId && after.generation == 2L)
      val rec2 = ok(e.dynLedger.get(v2.run.runId)).get
      assert(rec2.status == VectorLoadRecord.Loaded && rec2.failureCount == 1L)
    }
  }

  test(
    "a rejected vector holds the whole previous run: the shared pointer does not move (D-39 item 3)"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val before = e.pointer
    val writes = e.dyn.pointerWrites
    val extra = researcher(NeptuneFixtures.R2, "Profile of the second researcher.")
    val v2 = vectorRun(attempt = 2, edit = withDocs(Vector(extra)))
    val badKey = v2.rows.find(_.value("entityId").str == NeptuneFixtures.R2).get("summaryId").str
    e.vectors.poison(badKey)
    val a = e.load(v2)
    assert(err(a.result).isInstanceOf[StorageError.IntegrityFailure])
    assert(a.rejections.map(_.key) == Vector(Some(badKey)))
    assert(e.pointer == before && e.dyn.pointerWrites == writes)
    // the other four indexes were written in full; they are still not served
    assert(e.vectors.keys(e.index(VectorIndexType.TopicInstitutionSummary)).nonEmpty)
  }

  test(
    "the pointer is read once before any inventory: a pointer that moves between the two makes the advance fail"
  ) {
    val e = new Env
    val v = vectorRun()
    var readsAtFirstList = -1
    var hooked = false
    e.vectors.beforeList = () =>
      if !hooked then
        hooked = true
        readsAtFirstList = e.dyn.pointerReads
        // another load completes between the loader's pointer read and its inventory read
        val other =
          ok(VectorRunPointer.next(
            None,
            OldRun,
            VectorRunPointer.freshToken(),
            Model,
            Vector.empty
          ))
        assert(ok(VectorRunPointers.advance(
          e.inner,
          e.ledgerLayout,
          e.l,
          None,
          other
        )) == PointerStep.Advanced)
    val a = e.load(v)
    assert(readsAtFirstList == 1, "exactly one pointer read happened before the first inventory")
    err(a.result) match
      case s: StorageError.StaleState => assert(s.where.contains("vector run pointer"))
      case other => fail(s"expected StaleState, got $other")
    assert(e.pointer.get.runId == OldRun, "the other load's pointer was not overwritten")
    val rec = ok(e.dynLedger.get(v.run.runId)).get
    assert(rec.status == VectorLoadRecord.Failed)
    assert(rec.lastFailure.get.step == "advance-pointer")
  }

  test("a successful load reads the pointer once and writes it once") {
    val e = new Env
    ok(e.load(vectorRun()).result)
    assert(e.dyn.pointerReads == 1 && e.dyn.pointerWrites == 1)
  }

  test(
    "ABA: a pointer that went A to B and back to the same run ID is another generation and is not overwritten"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val a1 = e.pointer.get
    val v3 = vectorRun(attempt = 3)
    var hooked = false
    e.vectors.beforeList = () =>
      if !hooked then
        hooked = true
        val other = vectorRun(attempt = 2).run.runId
        val b = ok(VectorRunPointer.next(
          Some(a1),
          other,
          VectorRunPointer.freshToken(),
          Model,
          a1.windows
        ))
        ok(VectorRunPointers.advance(e.inner, e.ledgerLayout, e.l, Some(a1), b))
        // and back to the first run ID, one generation later
        val back =
          ok(VectorRunPointer.next(
            Some(b),
            a1.runId,
            VectorRunPointer.freshToken(),
            Model,
            a1.windows
          ))
        ok(VectorRunPointers.advance(e.inner, e.ledgerLayout, e.l, Some(b), back))
    val a = e.load(v3)
    assert(err(a.result).isInstanceOf[StorageError.StaleState])
    val now = e.pointer.get
    assert(
      now.runId == a1.runId && now.generation == 3L,
      "run ID equals the one read, generation does not"
    )
  }

  test("the next pointer must be exactly one generation above the expected one") {
    val e = new Env
    ok(e.load(vectorRun(attempt = 1)).result)
    val p1 = e.pointer.get
    val skip = ok(VectorRunPointer.of(OldRun, p1.generation + 2, "token-skip-1", Model))
    assert(
      err(VectorRunPointers.advance(e.inner, e.ledgerLayout, e.l, Some(p1), skip))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    val firstOfAll = ok(VectorRunPointer.of(OldRun, 1L, "token-first-1", Model))
    assert(
      err(VectorRunPointers.advance(e.inner, e.ledgerLayout, e.l, None, firstOfAll))
        .isInstanceOf[StorageError.StaleState],
      "an existing pointer is never replaced by a first-generation put"
    )
    assert(e.pointer.contains(p1))
  }

  test("a lost acknowledgement of the pointer advance is recognised by generation and token") {
    val e = new Env
    ok(e.load(vectorRun(attempt = 1)).result)
    val v2 = vectorRun(attempt = 2)
    var calls = 0
    e.dyn.onPointerWrite = (_, run) =>
      calls += 1
      if calls == 1 then
        run()
        Left(StorageError.Transient("lost acknowledgement"))
      else Left(StorageError.Transient("still throttled"))
    val r = ok(e.load(v2).result)
    assert(calls >= 2, "the first call applied, the rest failed")
    assert(r.pointerStep == PointerStep.AlreadyCurrent)
    assert(e.pointer.get.generation == 2L && e.pointer.get.runId == v2.run.runId)
    assert(r.pointer == e.pointer.get)
  }

  test(
    "a transient pointer failure that is not our own write stays an error and overwrites nothing"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val a1 = e.pointer.get
    val v2 = vectorRun(attempt = 2)
    var first = true
    e.dyn.onPointerWrite = (_, run) =>
      if first then
        first = false
        // another load wins the race and then the acknowledgement of OUR call fails
        val other =
          ok(VectorRunPointer.next(Some(a1), OldRun, "other-load-token", Model, Vector.empty))
        ok(VectorRunPointers.advance(e.inner, e.ledgerLayout, e.l, Some(a1), other))
      Left(StorageError.Transient("throttled"))
    val a = e.load(v2)
    assert(a.result.isLeft)
    val now = e.pointer.get
    assert(now.loadToken == "other-load-token" && now.runId == OldRun)
  }

  test(
    "a pointer write that fails for good leaves the pointer absent, the ledger names the step, and a rerun completes it"
  ) {
    val e = new Env
    val v = vectorRun()
    e.dyn.onPointerWrite = (_, _) => Left(StorageError.IntegrityFailure("injected"))
    val a = e.load(v)
    assert(a.result.isLeft)
    assert(e.pointer.isEmpty, "all five indexes hold the run but none is served")
    val rec = ok(e.dynLedger.get(v.run.runId)).get
    assert(rec.lastFailure.get.step == "advance-pointer")
    assert(rec.pointerBefore == VectorPointerState.Absent)
    assert(rec.pointerAfter == VectorPointerState.Absent)
    // a rerun of the same run completes it without any embedding or put
    e.dyn.onPointerWrite = (_, run) => run()
    val r = ok(e.load(v).result)
    assert(r.putCalls == 0 && r.embedCalls == 0 && r.counts.unchanged == 5)
    assert(e.pointer.get.generation == 1L && e.pointer.get.runId == v.run.runId)
  }

  test("a model change is recorded in the pointer; the pointer names the model of the run") {
    val e = new Env
    ok(e.load(vectorRun(attempt = 1)).result)
    assert(e.pointer.get.model == Model)
    val m2 = ok(EmbeddingModels.of(Model.modelId, "v2", Model.dimension, Model.metric))
    val v2 = vectorRun(attempt = 2)
    ok(e.loader(v2, embedder = new DeterministicTextEmbedder(m2)).load(v2.run.outputRoot).result)
    assert(e.pointer.get.model == m2 && e.pointer.get.generation == 2L)
  }

  test(
    "the pointer item is strict: unknown attributes, a wrong scope, a broken model and a wrong sort key are refused"
  ) {
    val e = new Env
    val v = vectorRun()
    ok(e.load(v).result)
    val p = e.pointer.get
    val good = VectorRunPointers.toItem(e.l, p)
    assert(VectorRunPointers.fromItem(e.l, good) == Right(p))
    def invalid(item: DynamoItem) =
      assert(err(VectorRunPointers.fromItem(e.l, item)).isInstanceOf[StorageError.Invalid])
    invalid(DynamoItem(good.attributes + ("extra" -> AttrValue.S("x"))))
    invalid(DynamoItem(good.attributes + ("generation" -> AttrValue.S("1"))))
    invalid(DynamoItem(good.attributes - "embeddingMetric"))
    invalid(DynamoItem(good.attributes + ("embeddingMetric" -> AttrValue.S("dot"))))
    invalid(DynamoItem(good.attributes + ("embeddingDimension" -> AttrValue.n(0L))))
    invalid(DynamoItem(good.attributes + ("embeddingDimension" -> AttrValue.n(4097L))))
    invalid(DynamoItem(good.attributes + ("embeddingModelId" -> AttrValue.S("bad id"))))
    invalid(DynamoItem(good.attributes + ("sk" -> AttrValue.S("vector-pointer#paper-abstract-v1"))))
    invalid(DynamoItem(good.attributes + ("recordVersion" -> AttrValue.S("s3v-run-pointer-v1"))))
    val other = DynamoItem(good.attributes + ("runScope" -> AttrValue.S("full")))
    assert(err(VectorRunPointers.fromItem(e.l, other)).isInstanceOf[StorageError.ScopeMismatch])
    val env = DynamoItem(good.attributes + ("environment" -> AttrValue.S("staging")))
    assert(err(VectorRunPointers.fromItem(e.l, env)).isInstanceOf[StorageError.ScopeMismatch])
  }

  // ------------------------------------------------------------------ retry (law 7)

  test("transient put faults are retried with 50, 100, 200 ms back-off and counted") {
    val e = new Env
    val delays = ArrayBuffer.empty[Long]
    val policy = RetryPolicy(4, 50L, 800L, ms => delays += ms)
    val v = vectorRun()
    e.vectors.injectPutFaults(3)
    val r = ok(e.loader(v, retry = policy).load(v.run.outputRoot).result)
    assert(delays.toVector == Vector(50L, 100L, 200L))
    assert(r.retries == 3 && r.putCalls == 8 && e.vectors.vectorsPut == 5)
  }

  test(
    "a fault that is still transient after the last attempt aborts the load and is not a rejected vector"
  ) {
    val e = new Env
    val delays = ArrayBuffer.empty[Long]
    val v = vectorRun()
    e.vectors.injectPutFaults(4)
    val a =
      e.loader(v, retry = RetryPolicy(4, 50L, 800L, ms => delays += ms)).load(v.run.outputRoot)
    assert(err(a.result).isInstanceOf[StorageError.Transient])
    assert(e.vectors.putCalls == 4 && delays.size == 3, "four attempts, three waits, then stop")
    assert(a.rejections.isEmpty)
    assert(e.pointer.isEmpty)
  }

  test("a permanent error is not retried") {
    val e = new Env
    val v = vectorRun()
    e.vectors.injectPutFaults(1, StorageError.IntegrityFailure("permanent"))
    val a = e.load(v)
    assert(err(a.result).isInstanceOf[StorageError.IntegrityFailure])
    assert(e.vectors.putCalls == 1)
  }

  test("transient embedding faults are retried and every call is counted") {
    val e = new Env
    val v = vectorRun()
    e.embedder.failNext(2)
    val r = ok(e.load(v).result)
    assert(r.embedCalls == 7 && e.embedder.calls == 7 && r.retries == 2)
    assert(r.counts.created == 5)
  }

  // ------------------------------------------------------------------ rejected vectors

  test(
    "a vector the index refuses for good is narrowed down, recorded as rejected and blocks the pointer"
  ) {
    val e = new Env
    val extra = Vector(
      researcher(NeptuneFixtures.R2, "Profile of the second researcher."),
      researcher(NeptuneFixtures.R3, "Profile of the third researcher.")
    )
    val v = vectorRun(edit = withDocs(extra))
    val bad = keyOf(extra(0))
    val badKey = v.rows.find(_.value("entityId").str == NeptuneFixtures.R2).get("summaryId").str
    assert(bad.nonEmpty)
    e.vectors.poison(badKey)
    val a = e.load(v)
    assert(err(a.result).isInstanceOf[StorageError.IntegrityFailure])
    assert(a.rejections.map(_.key) == Vector(Some(badKey)))
    assert(a.rejections.head.stage == RejectStage.Put)
    assert(a.rejections.head.indexType.contains(VectorIndexType.ResearcherProfile))
    assert(!e.vectors.keys(e.index(VectorIndexType.ResearcherProfile)).contains(badKey))
    assert(
      e.vectors.keys(e.index(VectorIndexType.ResearcherProfile)).size == 2,
      "the others were put"
    )
    assert(e.pointer.isEmpty, "a rejected vector blocks every pointer")
    val rec = ok(e.dynLedger.get(v.run.runId)).get
    assert(rec.status == VectorLoadRecord.Failed && rec.rejectedVectors == 1L)
    assert(rec.lastFailure.get.step == "rejected-vectors")
  }

  test(
    "an embedding the embedder refuses for good, or returns in the wrong size, is rejected and not put"
  ) {
    val e = new Env
    val v = vectorRun()
    e.embedder.rejectText(TopicDoc.text, ModelCallError.Permanent("text refused"))
    e.embedder.answerWrongSizeFor(ResearcherDoc.text)
    val a = e.load(v)
    assert(a.result.isLeft)
    assert(a.rejections.map(_.stage).toSet == Set(RejectStage.Embed))
    assert(a.rejections.size == 2)
    assert(e.vectors.vectorsPut == 3)
    assert(e.pointer.isEmpty)
  }

  test(
    "a record the decoder rejects is reported, does not stop the others, and its key is never planned for deletion"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val key = keyOf(v1, "researcher-profile")
    def breakFirst: SparkRunEdit = _ =>
      rows =>
        val bad = copyRow(rows.head)
        bad.value.remove("evidenceIds")
        bad +: rows.tail
    val v2 = vectorRun(attempt = 2, edit = breakFirst)
    // D-40 item 1: a reject only lets the pointer advance within the configured tolerance
    val r = ok(e.loader(v2, maxRejects = 1).load(v2.run.outputRoot).result)
    assert(r.rejectedTotal == 1 && r.rejected.size == 1)
    assert(r.rejected.head.stage == RejectStage.Decode)
    assert(r.rejected.head.key.contains(key))
    assert(r.counts.metadataRewritten == 4)
    val sec = r.deletionPlan.sections.find(_.indexType == VectorIndexType.ResearcherProfile).get
    assert(sec.deletions.isEmpty && sec.keptRejected == Vector(key))
    assert(e.vectors.keys(e.index(VectorIndexType.ResearcherProfile)) == Vector(key))
  }

  /** `n` extra paper rows (distinct texts, so distinct keys) that the decoder rejects. */
  private def brokenPapers(n: Int, dropKey: Boolean = false): SparkRunEdit =
    run =>
      rows =>
        rows ++ (1 to n).map { i =>
          val bad = row(
            Doc("paper", NeptuneFixtures.W1, None, s"Broken paper $i.", Vector.empty),
            run.runId
          )
          bad.value.remove("evidenceIds")
          if dropKey && i == 1 then bad.value.remove("summaryId")
          bad
        }

  test(
    "m1: exactly MaxDecodeRejects rejects are tolerated and every key stays out of the deletion plan"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1, edit = brokenPapers(S3VectorsRunLoader.MaxDecodeRejects))
    val keys = v1.rows
      .filter(_.value.contains("summaryId"))
      .filter(!_.value.contains("evidenceIds"))
      .map(_("summaryId").str)
      .toSet
    assert(keys.size == S3VectorsRunLoader.MaxDecodeRejects)
    // an older load left these keys in the paper index
    val t = typeOf("paper")
    e.vectors.seed(
      e.index(t),
      keys.toVector.sorted.map(k => entry(t, k, NeptuneFixtures.W1, "old", OldRun))
    )
    val r = ok(
      e.loader(v1, maxRejects = S3VectorsRunLoader.MaxDecodeRejects).load(v1.run.outputRoot).result
    )
    assert(r.rejectedTotal == S3VectorsRunLoader.MaxDecodeRejects)
    assert(r.rejected.flatMap(_.key).toSet == keys)
    val sec = r.deletionPlan.sections.find(_.indexType == t).get
    assert(sec.keptRejected.toSet == keys, "every rejected key is kept out of the plan")
    assert(sec.deletions.forall(d => !keys.contains(d.key)))
  }

  test(
    "m1: more rejects than the decoder retains refuse the load with zero writes and zero embeds"
  ) {
    val e = new Env
    val v = vectorRun(edit = brokenPapers(S3VectorsRunLoader.MaxDecodeRejects + 1))
    val a = e.load(v)
    err(a.result) match
      case t: StorageError.TooLarge =>
        assert(t.actual == S3VectorsRunLoader.MaxDecodeRejects + 1L)
        assert(t.limit == S3VectorsRunLoader.MaxDecodeRejects.toLong)
      case other => fail(s"expected TooLarge, got $other")
    e.untouched()
    assert(e.pointer.isEmpty)
  }

  test("m1: a rejected record without a readable summaryId refuses the load with zero writes") {
    val e = new Env
    val v = vectorRun(edit = brokenPapers(1, dropKey = true))
    val a = e.load(v)
    err(a.result) match
      case i: StorageError.Invalid => assert(i.problems.exists(_.contains("no readable summaryId")))
      case other => fail(s"expected Invalid, got $other")
    e.untouched()
    assert(e.pointer.isEmpty)
  }

  // ------------------------------------------------------------------ D-40 item 1: the tolerance

  /** The first row loses `evidenceIds`: the decoder rejects it (it has a readable summaryId). */
  private def oneDecodeReject: SparkRunEdit = _ =>
    rows =>
      val bad = copyRow(rows.head)
      bad.value.remove("evidenceIds")
      bad +: rows.tail

  /** The paper row carries 200 evidence IDs of 256 characters: over the 40 KB metadata limit, so
    * the decoder accepts it and the metadata check rejects it.
    */
  private def oversizedPaper: SparkRunEdit = _ =>
    rows =>
      rows.map { r =>
        if r.value("documentType").str == "paper" then
          val c = copyRow(r)
          c("evidenceIds") = ujson.Arr.from(Vector.fill(200)(ujson.Str("e" * 256)))
          c
        else r
      }

  private def withTolerance(e: Env, v: VectorRun, maxRejects: Int): VectorLoadAttempt =
    e.loader(v, maxRejects = maxRejects).load(v.run.outputRoot)

  test(
    "D-40 item 1: the default tolerance is 0, so one decode reject refuses the load before any write"
  ) {
    val e = new Env
    val v = vectorRun(edit = oneDecodeReject)
    val a = e.load(v)
    err(a.result) match
      case t: StorageError.TooLarge => assert(t.actual == 1L && t.limit == 0L, t.toString)
      case other => fail(s"expected TooLarge, got $other")
    e.untouched()
    assert(e.pointer.isEmpty)
    assert(a.ledger.isInstanceOf[LedgerOutcome.NotRecorded])
    assert(a.rejections.map(_.stage) == Vector(RejectStage.Decode), "the reject is still reported")
  }

  test(
    "D-40 item 1: with a tolerance of 1 one decode reject lets the pointer advance; the reject stays in the report and the ledger and its old key is kept"
  ) {
    val e = new Env
    val v1 = vectorRun(attempt = 1)
    ok(e.load(v1).result)
    val key = keyOf(v1, "researcher-profile")
    val v2 = vectorRun(attempt = 2, edit = oneDecodeReject)
    val a = withTolerance(e, v2, 1)
    val r = ok(a.result)
    assert(r.pointer.runId == v2.run.runId && r.pointerStep == PointerStep.Advanced)
    assert(e.pointer.get.runId == v2.run.runId)
    assert(r.rejectedTotal == 1 && r.rejected.map(_.stage) == Vector(RejectStage.Decode))
    assert(r.rejected.head.key.contains(key))
    val sec = r.deletionPlan.sections.find(_.indexType == VectorIndexType.ResearcherProfile).get
    assert(sec.deletions.isEmpty && sec.keptRejected == Vector(key), "its old key is not proposed")
    val rec = ok(e.dynLedger.get(v2.run.runId)).get
    assert(rec.status == VectorLoadRecord.Loaded && rec.rejectedVectors == 1L)
  }

  test("D-40 item 1: a metadata reject counts too, and is known before anything is written") {
    val e = new Env
    val v = vectorRun(edit = oversizedPaper)
    val a = e.load(v)
    err(a.result) match
      case t: StorageError.TooLarge => assert(t.actual == 1L && t.limit == 0L, t.toString)
      case other => fail(s"expected TooLarge, got $other")
    assert(a.rejections.map(_.stage) == Vector(RejectStage.Metadata))
    e.untouched()
    assert(e.pointer.isEmpty)
    // one more than the data has: within the tolerance the load goes through
    val b = withTolerance(e, v, 1)
    val r = ok(b.result)
    assert(r.rejected.map(_.stage) == Vector(RejectStage.Metadata) && r.rejectedTotal == 1)
    assert(r.counts.created == 4, "the rejected record became no vector")
    assert(e.pointer.get.runId == v.run.runId)
  }

  test(
    "D-40 item 1: embed rejects above the tolerance hold the pointer (ledger FAILED); at the tolerance it advances"
  ) {
    def rejecting(e: Env, texts: String*): Unit =
      texts.foreach(t => e.embedder.rejectText(t, ModelCallError.Permanent("text refused")))

    // above: two NEW texts the embedder refuses, tolerance 1
    val over = new Env
    val v1 = vectorRun(attempt = 1)
    ok(over.load(v1).result)
    val before = over.pointer
    val extra = Vector(
      researcher(NeptuneFixtures.R2, "Profile two, refused."),
      researcher(NeptuneFixtures.R3, "Profile three, refused.")
    )
    rejecting(over, extra(0).text, extra(1).text)
    val v2 = vectorRun(attempt = 2, edit = withDocs(extra))
    val a = withTolerance(over, v2, 1)
    assert(err(a.result).isInstanceOf[StorageError.IntegrityFailure])
    assert(a.rejections.map(_.stage).toSet == Set(RejectStage.Embed) && a.rejections.size == 2)
    assert(over.pointer == before, "the pointer is not advanced")
    val rec = ok(over.dynLedger.get(v2.run.runId)).get
    assert(rec.status == VectorLoadRecord.Failed && rec.rejectedVectors == 2L)
    assert(rec.lastFailure.get.step == "rejected-vectors")

    // at the tolerance: the same two rejects, tolerance 2, a fresh deployment
    val at = new Env
    rejecting(at, TopicDoc.text, ResearcherDoc.text)
    val v = vectorRun()
    val b = withTolerance(at, v, 2)
    val r = ok(b.result)
    assert(r.rejectedTotal == 2 && r.rejected.map(_.stage).toSet == Set(RejectStage.Embed))
    assert(at.pointer.get.runId == v.run.runId, "at the tolerance the pointer advances")
    assert(r.counts.created == 3)
    val rec2 = ok(at.dynLedger.get(v.run.runId)).get
    assert(rec2.status == VectorLoadRecord.Loaded && rec2.rejectedVectors == 2L)
  }

  test(
    "D-40 item 1: a put reject above the tolerance holds the pointer, at it the pointer advances, and rejects of different stages add up"
  ) {
    val extra = Vector(
      researcher(NeptuneFixtures.R2, "Profile of the second researcher."),
      researcher(NeptuneFixtures.R3, "Profile of the third researcher.")
    )
    def keyFor(v: VectorRun, entity: String) =
      v.rows.find(_.value("entityId").str == entity).get("summaryId").str

    val e = new Env
    val v = vectorRun(edit = withDocs(extra))
    e.vectors.poison(keyFor(v, NeptuneFixtures.R2))
    // one put reject, tolerance 0: held
    val held = withTolerance(e, v, 0)
    assert(held.result.isLeft && e.pointer.isEmpty)
    // the same reject, tolerance 1: advances (the other vectors are already there: a rerun)
    val ok1 = ok(withTolerance(e, v, 1).result)
    assert(ok1.rejectedTotal == 1 && ok1.rejected.head.stage == RejectStage.Put)
    assert(e.pointer.get.runId == v.run.runId)

    // a decode reject plus a put reject are two against a tolerance of 1: held, nothing advanced
    val f = new Env
    val v2 = vectorRun(edit = r => rows => withDocs(extra)(r)(oneDecodeReject(r)(rows)))
    f.vectors.poison(keyFor(v2, NeptuneFixtures.R2))
    val mixed = withTolerance(f, v2, 1)
    assert(mixed.result.isLeft, "1 decode + 1 put = 2 > 1")
    assert(mixed.rejections.map(_.stage).toSet == Set(RejectStage.Decode, RejectStage.Put))
    assert(f.pointer.isEmpty)
    assert(ok(withTolerance(f, v2, 2).result).rejectedTotal == 2)
    assert(f.pointer.get.runId == v2.run.runId)
  }

  test("D-40 item 1: a tolerance outside 0..MaxDecodeRejects is refused before anything happens") {
    val e = new Env
    val v = vectorRun()
    Vector(-1, S3VectorsRunLoader.MaxDecodeRejects + 1).foreach { n =>
      val a = withTolerance(e, v, n)
      assert(err(a.result).isInstanceOf[StorageError.InvalidArgument])
    }
    e.untouched()
  }

  // ------------------------------------------------------------------ batches and bounds

  test("puts and stored-embedding reads stay within the batch limits") {
    val limits = VectorLimits.Default.copy(maxPutBatch = 2, maxGetBatch = 2)
    val extra = Vector(
      researcher(NeptuneFixtures.R2, "Profile of the second researcher."),
      researcher(NeptuneFixtures.R3, "Profile of the third researcher.")
    )
    val e = new Env(limits = limits)
    val v1 = vectorRun(attempt = 1, edit = withDocs(extra))
    val r1 = ok(e.load(v1).result)
    val rp = r1.indexes.find(_.indexType == VectorIndexType.ResearcherProfile).get
    assert(rp.records == 3 && rp.putBatches == 2, "three vectors in batches of two")
    assert(e.vectors.acceptedPuts.forall(_._2.size <= 2))
    val v2 = vectorRun(attempt = 2, edit = withDocs(extra))
    val gets = e.vectors.getCalls
    val r2 = ok(e.load(v2).result)
    assert(r2.embedCalls == 0 && r2.counts.metadataRewritten == 7)
    assert(
      e.vectors.getCalls - gets == 2 + 4,
      "ceil(3/2) reads for the profiles, one each for the others"
    )
  }

  test("a listing over the inventory bound is refused before any write") {
    val e = new Env
    val t = VectorIndexType.TopicInstitutionSummary
    e.vectors.seed(
      e.index(t),
      Vector.tabulate(3)(i => entry(t, s"orphan-$i", NeptuneFixtures.Topic1, s"old $i", OldRun))
    )
    val v = vectorRun()
    val a = e.loader(v, maxInventory = 2).load(v.run.outputRoot)
    assert(err(a.result).isInstanceOf[StorageError.TooLarge])
    assert(e.vectors.putCalls == 0 && e.embedder.calls == 0)
  }

  test("an inventory larger than one page is read in full and planned in full") {
    val e = new Env
    val t = VectorIndexType.TopicInstitutionSummary
    e.vectors.seed(
      e.index(t),
      Vector.tabulate(1100)(i =>
        entry(t, f"orphan-$i%05d", NeptuneFixtures.Topic1, s"old $i", OldRun)
      )
    )
    val r = ok(e.load(vectorRun()).result)
    assert(e.vectors.listCalls >= 3 + 4, "three pages for the big index, one per other index")
    val sec = r.deletionPlan.sections.find(_.indexType == t).get
    assert(sec.beforeCount == 1100 && sec.deletions.size == 1100 && sec.expectedAfterCount == 1)
  }

  // ------------------------------------------------------------------ the ledger

  test("a successful load is LOADED in the ledger with the pointer before and after") {
    val e = new Env
    val v = vectorRun()
    val a = e.load(v)
    ok(a.result)
    val rec = ok(e.dynLedger.get(v.run.runId)).get
    assert(rec.status == VectorLoadRecord.Loaded && rec.failureCount == 0L)
    assert(rec.pointerBefore == VectorPointerState.Absent)
    assert(rec.pointerAfter == VectorPointerState.Known(v.run.runId, 1L))
    val last = ok(e.dynLedger.latestAttempt).get
    assert(last.outcome == VectorLoadRecord.Loaded && last.attemptRunId == v.run.runId)
    assert(VectorLastAttempt.sortKey(
      e.l.environment,
      e.l.runScope
    ).startsWith("last-attempt#s3vectors#"))
  }

  test(
    "a failed load records FAILED and the per-target last attempt; a pointer that cannot be read is Unknown"
  ) {
    val e = new Env
    val v = vectorRun()
    e.vectors.beforeList = () => e.dyn.failPointerReads = true
    e.vectors.failPutCall(1, StorageError.IntegrityFailure("injected"))
    val a = e.load(v)
    assert(a.result.isLeft)
    val rec = ok(e.dynLedger.get(v.run.runId)).get
    assert(rec.status == VectorLoadRecord.Failed && rec.failureCount == 1L)
    assert(rec.pointerBefore == VectorPointerState.Absent)
    assert(rec.pointerAfter == VectorPointerState.Unknown)
    val last = ok(e.dynLedger.latestAttempt).get
    assert(last.outcome == VectorLoadRecord.Failed && last.failedStep.contains(
      "put-researcher-profile-v1-batch-1"
    ))
  }

  test("a load refused before its first write is not recorded; a loader with no ledger says so") {
    val e = new Env
    val v = vectorRun(withMarker = false)
    val a = e.load(v)
    assert(a.result.isLeft && a.ledger.isInstanceOf[LedgerOutcome.NotRecorded])
    assert(ok(e.dynLedger.latestAttempt).isEmpty)
    val ok2 = vectorRun()
    val b = e.loader(ok2, ledger = VectorLoadLedger.NoVectorLedgerForTests).load(ok2.run.outputRoot)
    ok(b.result)
    assert(b.ledger == LedgerOutcome.NotConfigured)
    assert(ok(e.dynLedger.get(ok2.run.runId)).isEmpty, "the no-op ledger wrote nothing")
  }

  test("a ledger that throws does not replace the load's own result") {
    val e = new Env
    val boom = new VectorLoadLedger:
      def recordFailure(f: VectorLoadFailure) = throw new IllegalStateException("boom")
      def recordLoaded(s: VectorLoadSuccess) = throw new IllegalStateException("boom")
    val v = vectorRun()
    val a = e.loader(v, ledger = boom).load(v.run.outputRoot)
    ok(a.result)
    assert(a.ledger.isInstanceOf[LedgerOutcome.Failed])
  }

  test("the ledger is a required constructor parameter: the loader has no default for it") {
    val ctor = classOf[S3VectorsRunLoader].getConstructors.head
    assert(ctor.getParameterCount >= 13)
    // the Scala default getters exist for retry, clock, loadTokens, maxInventory, the reject
    // tolerance (default 0, fail closed) and the in-process work queue only: the ledger and the
    // text check have none
    val defaults = S3VectorsRunLoader.getClass.getMethods.map(
      _.getName
    ).filter(_.startsWith("$lessinit$greater$default$"))
    assert(defaults.length == 6, defaults.toList.toString)
  }

  // ------------------------------------------------------------------ the ports

  test("the vector write port and its fake have no delete, remove, clear, truncate or purge") {
    val bad =
      Set("delete", "remove", "clear", "truncate", "drop", "purge", "destroy", "wipe", "erase")
    val port = classOf[VectorWritePort].getMethods.map(_.getName.toLowerCase).toSet
    val fake = classOf[InMemoryVectorStore].getMethods.map(_.getName.toLowerCase).toSet
    val loader = classOf[S3VectorsRunLoader].getMethods.map(_.getName.toLowerCase).toSet
    assert(port.forall(n => !bad.exists(n.contains)), port.toString)
    assert(fake.forall(n => !bad.exists(n.contains)), fake.toString)
    assert(loader.forall(n => !bad.exists(n.contains)), loader.toString)
    assert(port == Set("limits", "put", "list", "get"))
  }

  test("the in-memory index applies the service rules") {
    val l = layout()
    val s = new InMemoryVectorStore(l.allIndexes.toSet, Model.dimension)
    val t = VectorIndexType.TopicInstitutionSummary
    val ref = l.indexRef(t)
    def one(key: String, run: String = OldRun) = entry(t, key, NeptuneFixtures.Topic1, "t", run)
    assert(err(s.put(ref, Vector.empty)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.put(
      ref,
      Vector.tabulate(501)(i => one(s"k$i"))
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.put(ref, Vector(one("a"), one("a")))).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.put(
      ref,
      Vector(one("a").copy(embedding = Vector(1f)))
    )).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.put(
      VectorIndexRef("b", "nope"),
      Vector(one("a"))
    )).isInstanceOf[StorageError.NotFound])
    assert(s.size(ref) == 0, "a refused put changes nothing")
    ok(s.put(ref, Vector(one("a"))))
    val replacement = one("a", "run_v1_" + "1" * 32)
    ok(s.put(ref, Vector(replacement)))
    assert(s.size(ref) == 1 && s.stored(ref, "a").get.metadata == replacement.metadata.toJson)
    assert(ok(s.list(ref, None, 10)).vectors.forall(_.embedding.isEmpty), "a listing has no data")
    assert(ok(s.get(ref, Vector("a", "missing"))).map(_.key) == Vector("a"))
    assert(err(s.get(ref, Vector.empty)).isInstanceOf[StorageError.InvalidArgument])
    assert(err(s.list(ref, None, 1001)).isInstanceOf[StorageError.InvalidArgument])
  }

  test("the loader stores exactly the vector the core embedder gives for each text (D-03)") {
    val e = new Env
    val v = vectorRun()
    ok(e.load(v).result)
    v.rows.foreach { row =>
      val t = typeOf(row.value("documentType").str)
      val want = DeterministicTextEmbedder.vectorFor(Model, row("text").str, Model.dimension)
      assert(e.embeddingOf(t, row("summaryId").str) == want)
    }
    assert(e.embedder.calls == 5)
  }

  // ------------------------------------------------------------------ topic format flags (D-05)

  /** The sample shows each reference quoted and escaped (hostile text is data). */
  private def shown(s: String): String = scholarchain.storage.s3.ObjectStoreRules.show(s)

  private def paperDoc(i: Int, evidence: Vector[String]): Doc =
    Doc("paper", NeptuneFixtures.W1, None, s"Topic flag paper $i.", evidence)

  test(
    "d05: unrecognised topic references and truncated records are counted and flagged, never rejected"
  ) {
    val e = new Env
    val many = (1 to 20).toVector.map(i => s"openalex:T$i")
    val extra = Vector(
      paperDoc(1, Vector(NeptuneFixtures.W1, "openalex:T1", "openalex:t3", "wikidata:T5")),
      paperDoc(
        2,
        Vector("openalex:T" + "9" * 21, "openalex:Tabc", "openalex:V12", "doi:10.1000/x")
      ),
      paperDoc(3, many)
    )
    val v = vectorRun(edit = withDocs(extra))
    val r = ok(e.load(v).result)
    // paper 1: openalex:t3, wikidata:T5; paper 2: the 21-digit one and openalex:Tabc; the venue,
    // the DOI and the work ID are not topic references
    assert(r.unrecognisedTopicReferences == 4)
    assert(
      r.unrecognisedTopicSample == Vector(
        "openalex:T" + "9" * 21,
        "openalex:Tabc",
        "openalex:t3",
        "wikidata:T5"
      ).sorted.map(shown)
    )
    assert(r.topicTruncatedRecords == 1, "only the 20-topic paper is cut at 16")
    // flags, not rejects: nothing rejected, tolerance 0 untouched, the pointer advanced
    assert(r.rejected.isEmpty && r.rejectedTotal == 0)
    assert(r.pointerStep == PointerStep.Advanced && e.pointer.exists(_.runId == v.run.runId))
    assert(r.counts.created == 8)
  }

  test("d05: a clean run reports zero flags; the sample is sorted, distinct and bounded") {
    assert(ok(new Env().load(vectorRun()).result).unrecognisedTopicReferences == 0)
    val bad = (1 to 30).toVector.map(i => f"wikidata:T$i%02d")
    val extra = Vector(paperDoc(1, bad), paperDoc(2, bad.take(3)))
    val r = ok(new Env().load(vectorRun(edit = withDocs(extra))).result)
    assert(r.unrecognisedTopicReferences == 33, "counted per record, distinct within a record")
    assert(
      r.unrecognisedTopicSample == bad.sorted.take(S3VectorsRunLoader.MaxTopicSample).map(shown)
    )
    assert(r.unrecognisedTopicSample.size == 20)
  }

  test("d05: a topic document whose entityId fails the format is a reference; not a reject") {
    val e = new Env
    val doc = Doc("topic", "wikidata:Q42", None, "Odd topic text.", Vector("wikidata:Q42"))
    val v = vectorRun(edit = replaceDoc("topic", doc))
    val r = ok(e.load(v).result)
    assert(r.unrecognisedTopicReferences == 1)
    assert(r.unrecognisedTopicSample == Vector(shown("wikidata:Q42")))
    assert(r.rejectedTotal == 0)
  }
