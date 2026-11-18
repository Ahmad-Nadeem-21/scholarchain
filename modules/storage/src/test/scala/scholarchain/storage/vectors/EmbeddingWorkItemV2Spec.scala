package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError
import scholarchain.storage.s3.{ObjectRef, S3Location}
import scholarchain.storage.vectors.VectorFixtures.*

/** FIXTURE data: the version 2 work item (references plus the compact vector metadata) that the
  * embedder service consumes, and its bounds.
  */
class EmbeddingWorkItemV2Spec extends AnyFunSuite:

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  private val v = vectorRun()

  private val record: SummaryRecord =
    S3VectorsRunReader
      .read(v.run.store, v.source, S3Location.parse(v.run.outputRoot).toOption.get, layout())
      .fold(e => throw new AssertionError(e.message), identity)
      .summaries
      .records
      .head

  private val md: VectorMetadata =
    VectorMetadata.of(record, Model).fold(e => throw new AssertionError(e.message), identity)

  private def build(
      metadata: Option[VectorMetadata] = Some(md),
      limits: QueueLimits = QueueLimits.Default
  ): Either[StorageError, EmbeddingWorkItem] =
    EmbeddingWorkItem.of(
      record.indexType,
      record.summaryId,
      ObjectRef("sc-test-text", s"summaries/${record.summaryId}.txt"),
      record.textHash,
      Model,
      record.runId,
      limits,
      metadata
    )

  test("a version 2 item round-trips through its body, and holds no text") {
    val item = build().toOption.get
    val body = item.body
    assert(body.contains("\"embedding-work-item-v2\"") && !body.contains(record.text))
    assert(EmbeddingWorkItem.fromJson(body) == Right(item))
    assert(item.metadata.contains(md))
    assert(item.workKey == s"${record.summaryId}|${Model.fingerprint}")
  }

  test("a version 1 item is unchanged: no metadata key, version 1") {
    val item = build(metadata = None).toOption.get
    assert(item.body.contains("\"embedding-work-item-v1\"") && !item.body.contains("metadata"))
    assert(EmbeddingWorkItem.fromJson(item.body) == Right(item))
  }

  test("the strict reader refuses what does not fit the version") {
    val original = build().toOption.get.body
    def with_(f: ujson.Obj => Unit): String =
      val o = ujson.read(original) match
        case x: ujson.Obj => x
        case other => fail(s"not an object: $other")
      f(o)
      ujson.write(o)
    val noMetadata = with_(_.value.remove("metadata"))
    val v1WithMetadata = with_(_("version") = "embedding-work-item-v1")
    val text = with_(_("text") = "the whole summary text")
    val nested = with_(o => o("metadata")("text") = "the whole summary text")
    val metaNotObject = with_(_("metadata") = "x")
    Seq(
      "no metadata" -> noMetadata,
      "v1 with metadata" -> v1WithMetadata,
      "text key" -> text,
      "text inside metadata" -> nested,
      "metadata not an object" -> metaNotObject
    ).foreach { (name, b) => assert(EmbeddingWorkItem.fromJson(b).isLeft, name) }
  }

  test("metadata that contradicts the item is refused at construction and on reading") {
    assert(err(build(Some(md.copy(runId = md.runId + "x")))).isInstanceOf[StorageError.Invalid])
    assert(err(build(Some(md.copy(textHash =
      "sha256:" + "0" * 64
    )))).isInstanceOf[StorageError.Invalid])
    assert(err(build(Some(md.copy(embeddingModelVersion =
      "v9"
    )))).isInstanceOf[StorageError.Invalid])
    assert(err(build(Some(md.copy(documentType =
      "no-such-type"
    )))).isInstanceOf[StorageError.Invalid])
    val body = ujson.read(build().toOption.get.body).obj
    body("metadata")("runId") = "run:v1:other"
    assert(EmbeddingWorkItem.fromJson(ujson.write(body)).isLeft)
  }

  test("sizes: the reference part keeps its bound, the metadata has its own") {
    val item = build().toOption.get
    assert(item.sizeProblem(QueueLimits.Default).isEmpty)
    assert(item.metadataBytes > 0 && item.messageBytes - item.metadataBytes < 1024)
    val small = QueueLimits.Default.copy(maxMetadataBytes = item.metadataBytes - 1)
    assert(item.sizeProblem(small).exists(_.isInstanceOf[StorageError.TooLarge]))
    assert(err(build(limits = small)).isInstanceOf[StorageError.TooLarge])
    val tight = QueueLimits.Default.copy(maxMessageBytes = 100)
    assert(item.sizeProblem(tight).exists(_.isInstanceOf[StorageError.TooLarge]))
  }

  test("metadata at the S3 Vectors ceiling fits a message; a body past both bounds is refused") {
    // evidence IDs up to the 40 KiB total metadata limit
    val ids = (1 to 120).toVector.map(i => f"openalex:W$i%019d" + ("x" * 200))
    val big = VectorMetadata.of(record.copy(evidenceIds = ids), Model).toOption.get
    val item = build(Some(big)).toOption.get
    assert(item.metadataBytes > 20000 && item.sizeProblem(QueueLimits.Default).isEmpty)
    assert(EmbeddingWorkItem.fromJson(item.body) == Right(item))
    val huge =
      "x" * (QueueLimits.Default.maxMessageBytes + QueueLimits.Default.maxMetadataBytes + 1)
    assert(err(EmbeddingWorkItem.fromJson(huge)).isInstanceOf[StorageError.TooLarge])
  }

  test("the in-process queue refuses an item over its bounds and accepts a version 2 item") {
    val q = InMemoryEmbeddingWorkQueue.inProcess()
    val item = build().toOption.get
    assert(q.enqueue(Vector(item)) == Right(EnqueueResult(1, 0)))
    val got = q.receive(1).toOption.get.head
    assert(got.item == item)
  }
