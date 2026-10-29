package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError
import scholarchain.storage.vectors.VectorFixtures.*

/** S4a: the metadata split and the service size limits (law 2, law 3). */
class VectorMetadataSpec extends AnyFunSuite:

  private val run = vectorRun()
  private val manifest = S3VectorsManifestReader
    .parse(ujson.write(manifestJson(run.run, run.rows.size.toLong)))
    .fold(e => fail(e.message), identity)
  private val records: Vector[SummaryRecord] =
    SummaryDecoder.decode(manifest, run.rows).fold(e => fail(e.message), _.records)

  private def record(t: String): SummaryRecord = records.find(_.documentType == t).get

  private def meta(r: SummaryRecord, limits: VectorLimits = VectorLimits.Default) =
    VectorMetadata.of(r, Model, limits)

  test(
    "the metadata of a record is the compact filterable part plus the non-filterable references"
  ) {
    val m = meta(record("researcher-profile")).fold(e => fail(e.message), identity)
    val j = m.toJson
    assert(
      j.value.keySet == (VectorMetadataSchema.FilterableKeys ++ VectorMetadataSchema.NonFilterableKeys).toSet
    )
    assert(m.filterableJson.value.keySet == VectorMetadataSchema.FilterableKeys.toSet)
    assert(m.nonFilterableJson.value.keySet == VectorMetadataSchema.NonFilterableKeys.toSet)
    assert(j("documentType").str == "researcher-profile" && j("windowKey").str == Window)
    assert(j("runId").str == run.run.runId && j("embeddingModelId").str == Model.modelId)
    assert(j("embeddingModelVersion").str == Model.modelVersion)
    assert(j("textHash").str == record("researcher-profile").textHash)
    assert(j("evidenceIds").arr.map(_.str).toVector == record("researcher-profile").evidenceIds)
  }

  test("law 2: no long text in vector metadata; the summary text is never a metadata value") {
    records.foreach { r =>
      val m = meta(r).fold(e => fail(e.message), identity)
      val s = ujson.write(m.toJson)
      assert(!m.toJson.value.contains("text"))
      assert(!s.contains(r.text), "the text is stored in ordinary S3, not in the vector")
      assert(m.totalBytes < 2048, s"${m.totalBytes} bytes for a fixture record")
    }
  }

  test("the filterable and non-filterable key sets are disjoint and within the key limits") {
    val f = VectorMetadataSchema.FilterableKeys
    val n = VectorMetadataSchema.NonFilterableKeys
    assert(f.toSet.intersect(n.toSet).isEmpty)
    assert(f.size + n.size <= VectorLimits.Default.maxMetadataKeys)
    assert(n.size <= VectorLimits.Default.maxNonFilterableKeys)
    assert((f ++ n).forall(k => k.length >= 1 && k.length <= 63))
    assert(VectorMetadataSchema.AllKeys == f ++ n)
  }

  test("runId is filterable (the query side filters on the current run), evidence is not") {
    assert(VectorMetadataSchema.FilterableKeys.contains("runId"))
    assert(VectorMetadataSchema.FilterableKeys.contains("embeddingModelVersion"))
    assert(VectorMetadataSchema.NonFilterableKeys.contains("evidenceIds"))
  }

  test("the overwritten keys are exactly the manifest's overwrittenMetadataColumns") {
    assert(VectorMetadataSchema.OverwrittenKeys == manifest.overwrittenMetadataColumns)
    assert(VectorMetadataSchema.KeyBoundKeys == manifest.keyBoundMetadataColumns)
    val m = meta(record("community")).fold(e => fail(e.message), identity)
    assert(m.overwrittenJson.value.keySet == VectorMetadataSchema.OverwrittenKeys.toSet)
    assert(m.overwrittenJson("runId").str == run.run.runId)
  }

  test("a paper or topic has no windowKey key at all") {
    List("paper", "topic").foreach { t =>
      val j = meta(record(t)).fold(e => fail(e.message), identity).toJson
      assert(!j.value.contains("windowKey"), t)
    }
  }

  test("serialization round trip through JSON text") {
    records.foreach { r =>
      val m = meta(r).fold(e => fail(e.message), identity)
      val back = VectorMetadata.fromJson(ujson.read(ujson.write(m.toJson)).asInstanceOf[ujson.Obj])
      assert(back == Right(m), r.documentType)
    }
  }

  test("filterable metadata over 2 KB is refused, not truncated") {
    // a CJK character takes 3 bytes: fields within their caps in characters can still pass 2 KB
    val cjk = Character.toString(0x4e2d)
    val wide = cjk * 256
    val r = record("researcher-profile").copy(
      entityId = wide,
      sourceVersion = wide,
      metricVersion = cjk * 128
    )
    val e = meta(r)
    e match
      case Left(StorageError.TooLarge(what, actual, limit)) =>
        assert(limit == 2048L && actual > 2048L && what.contains("filterable"))
      case other => fail(s"expected TooLarge, got $other")
  }

  test("total metadata over 40 KB is refused, even when the filterable part fits") {
    val ids = Vector.fill(200)("e" * 256) // about 51 KB of evidence references
    val r = record("paper").copy(evidenceIds = ids)
    meta(r) match
      case Left(StorageError.TooLarge(what, actual, limit)) =>
        assert(limit == 40960L && actual > 40960L && what.contains("vector metadata"))
      case other => fail(s"expected TooLarge, got $other")
    // just below the limit it is accepted
    val ok = record("paper").copy(evidenceIds = Vector.fill(100)("e" * 256))
    assert(meta(ok).isRight)
  }

  test("the size limits come from VectorLimits (tightened limits refuse the same record)") {
    val tight = VectorLimits.Default.copy(maxFilterableMetadataBytes = 200)
    assert(meta(
      record("researcher-profile"),
      tight
    ).left.exists(_.isInstanceOf[StorageError.TooLarge]))
    val fewKeys = VectorLimits.Default.copy(maxMetadataKeys = 5)
    assert(meta(record("researcher-profile"), fewKeys).left.exists(_.message.contains("keys")))
  }

  test("a field over its character cap is Invalid") {
    val r = record("researcher-profile").copy(entityId = "e" * 257)
    assert(meta(r).left.exists(_.isInstanceOf[StorageError.Invalid]))
    val longModel = EmbeddingModelIdentity
      .of("m" * 128, "v" * 128, 8, DistanceMetric.Cosine)
      .fold(e => fail(e.message), identity)
    assert(VectorMetadata.of(record("paper"), longModel).isRight)
    val e = record("paper").copy(evidenceIds = Vector("x" * 257))
    assert(meta(e).left.exists(_.message.contains("evidenceIds[0]")))
  }

  test("the embedding model id and version are always stored (law 3)") {
    val other = EmbeddingModelIdentity
      .of("other-model", "v2", 8, DistanceMetric.Cosine)
      .fold(e => fail(e.message), identity)
    val a = VectorMetadata.of(record("paper"), Model).fold(e => fail(e.message), identity)
    val b = VectorMetadata.of(record("paper"), other).fold(e => fail(e.message), identity)
    assert(a.embeddingModelId == "test-embed-model" && a.embeddingModelVersion == "v1")
    assert(b.embeddingModelId == "other-model" && b.embeddingModelVersion == "v2")
    assert(
      a.overwrittenJson == b.overwrittenJson,
      "a model change does not touch the overwritten part"
    )
    assert(a.toJson != b.toJson)
  }

  test("malformed stored metadata is refused: missing, unknown, blank and wrongly typed keys") {
    val good = meta(record("researcher-profile")).fold(e => fail(e.message), identity).toJson
    def bad(f: ujson.Obj => Unit): Vector[String] =
      val o = ujson.read(ujson.write(good)).asInstanceOf[ujson.Obj]
      f(o)
      VectorMetadata.fromJson(o) match
        case Left(StorageError.Invalid(_, ps)) => ps
        case other => fail(s"expected Invalid, got $other")
    VectorMetadataSchema.AllKeys.filterNot(_ == "windowKey").foreach { k =>
      assert(bad(_.value.remove(k)).exists(p => p.contains(k) && p.contains("missing")), k)
    }
    assert(bad(_("surprise") = 1).exists(_.contains("unknown key")))
    assert(bad(_("runId") = 5).exists(_.contains("must be a string")))
    assert(bad(_("runId") = "").exists(_.contains("blank")))
    assert(bad(_("evidenceIds") = "x").exists(_.contains("must be an array")))
    assert(bad(_("evidenceIds") = ujson.Arr(1)).exists(_.contains("non-blank strings")))
    assert(bad(_("windowKey") = 3).exists(_.contains("windowKey")))
    // an over-limit stored object is refused by fromJson too
    val big = ujson.read(ujson.write(good)).asInstanceOf[ujson.Obj]
    big("entityId") = "e" * 3000
    assert(VectorMetadata.fromJson(big).isLeft)
  }

  test(
    "filters: each requested filter maps to an existing Spark column, or is reported as absent"
  ) {
    // researcher: entityId of researcher-profile documents; year window: windowKey; document type;
    // community: entityId of community documents; topic: entityId of topic documents.
    val filterable = VectorMetadataSchema.FilterableKeys.toSet
    val provided = Map(
      "researcher" -> ("entityId", "researcher-profile"),
      "year window" -> ("windowKey", "researcher-profile, community, collaboration-path"),
      "document type" -> ("documentType", "all"),
      "community" -> ("entityId", "community"),
      "topic" -> ("entityId", "topic")
    )
    provided.values.foreach((col, _) => assert(filterable.contains(col), col))
    // Spark's summaries table has no column for these, so no metadata key is invented for them
    val absent = Set("source", "institution", "year", "topic of a non-topic document")
    assert(absent.forall(k => !filterable.contains(k)))
    assert(!SummaryColumns.All.exists(c => c == "year" || c == "institution" || c == "source"))
  }

  test("vector keys are bounded to the service limit (1,024 characters) and are chunk IDs") {
    records.foreach { r =>
      assert(r.vectorKey.length <= VectorLimits.Default.maxVectorKeyChars)
      assert(scholarchain.core.ids.ChunkId.isValid(r.vectorKey))
    }
  }
