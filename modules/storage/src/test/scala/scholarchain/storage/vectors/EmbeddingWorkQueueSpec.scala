package scholarchain.storage.vectors

import java.time.Duration

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.modelcall.{EmbeddingModelIdentity, ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectRef
import scholarchain.storage.vectors.VectorFixtures.*

/** Work items for the queue tests: references only, built from the fixture documents. */
object QueueFixtures:
  lazy val RunId: String = vectorRun().run.runId

  /** A document of the given type with distinct text, so its summary ID is its own. */
  def doc(i: Int, documentType: String = "paper"): Doc =
    Doc(
      documentType,
      s"dblp:journals/sc/Gen$i",
      None,
      s"Generated summary text number $i.",
      Vector()
    )

  def summaryId(d: Doc): String = row(d, RunId)("summaryId").str

  def refOf(id: String): ObjectRef = ObjectRef("sc-test-text", s"summaries/$id.txt")

  def item(
      d: Doc,
      model: EmbeddingModelIdentity = Model,
      textHash: Option[String] = None
  ): EmbeddingWorkItem =
    val id = summaryId(d)
    EmbeddingWorkItem
      .of(
        VectorIndexType.forDocumentType(d.documentType).toOption.get,
        id,
        refOf(id),
        textHash.getOrElse(row(d, RunId)("textHash").str),
        model,
        RunId
      )
      .fold(e => throw new AssertionError(e.message), identity)

  def items(n: Int): Vector[EmbeddingWorkItem] = (1 to n).toVector.map(i => item(doc(i)))

  /** An embedder that throws on one text (a consumer failure), and is the inner one otherwise. */
  def throwingOn(inner: TextEmbedder, poison: String): TextEmbedder = new TextEmbedder:
    def model: EmbeddingModelIdentity = inner.model
    def embed(text: String): Either[ModelCallError, Vector[Float]] =
      if text == poison then throw new IllegalStateException("poison") else inner.embed(text)

  /** A queue config, or an assertion error. */
  def config(
      maxDepth: Int = 50,
      maxReceiveCount: Int = 3,
      visibility: Duration = Duration.ofSeconds(30),
      limits: QueueLimits = QueueLimits.Default
  ): QueueConfig =
    QueueConfig.of(maxDepth, maxReceiveCount, visibility, limits)
      .fold(e => throw new AssertionError(e.message), identity)

/** The embedding work item and the queue configuration. The queue behaviour itself (enqueue, lease,
  * ack, release, dead letters) is the reusable `EmbeddingWorkQueueContract`, run against the
  * in-process fake by `InMemoryEmbeddingWorkQueueContractSpec`.
  */
class EmbeddingWorkQueueSpec extends AnyFunSuite:
  import QueueFixtures.*

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  // ------------------------------------------------------------------ the work item

  test("a work item holds references only: a JSON round trip, and no text key is accepted") {
    val i = item(doc(1))
    val j = i.toJson
    assert(j.value.keySet == Set(
      "version",
      "indexType",
      "summaryId",
      "textRef",
      "textHash",
      "modelId",
      "modelVersion",
      "dimension",
      "metric",
      "runId"
    ))
    assert(!i.body.contains(doc(1).text), "the text is never in the message")
    assert(EmbeddingWorkItem.fromJson(i.body) == Right(i))
    // a body that carries the text (or anything else) is refused, not ignored
    val withText = ujson.read(i.body).asInstanceOf[ujson.Obj]
    withText("text") = doc(1).text
    assert(err(EmbeddingWorkItem.fromJson(ujson.write(withText))).message.contains("unknown key"))
  }

  test("a work item is small: far under the message bound, which is far under the SQS limit") {
    val i = item(doc(1))
    assert(i.messageBytes < 1024, s"${i.messageBytes} bytes")
    assert(QueueLimits.Default.maxMessageBytes < 1048576)
    val tight = QueueLimits.Default.copy(maxMessageBytes = 100)
    val id = summaryId(doc(1))
    val e = EmbeddingWorkItem.of(
      VectorIndexType.PaperAbstract,
      id,
      refOf(id),
      row(doc(1), RunId)("textHash").str,
      Model,
      RunId,
      tight
    )
    assert(e.left.exists(_.isInstanceOf[StorageError.TooLarge]))
    assert(err(EmbeddingWorkItem.fromJson(i.body, tight)).isInstanceOf[StorageError.TooLarge])
  }

  test("a work item is validated: summary ID, hash, run ID, text reference and model") {
    val id = summaryId(doc(1))
    val hash = row(doc(1), RunId)("textHash").str
    def make(
        sid: String = id,
        h: String = hash,
        run: String = RunId,
        ref: ObjectRef = refOf(id),
        model: EmbeddingModelIdentity = Model
    ) = EmbeddingWorkItem.of(VectorIndexType.PaperAbstract, sid, ref, h, model, run)
    assert(make().isRight)
    assert(make(sid = "not-a-summary-id").isLeft)
    assert(make(h = "md5:abc").isLeft)
    assert(make(run = "run 1").isLeft)
    assert(make(ref = ObjectRef("", "")).isLeft)
    assert(make(ref = null).isLeft)
    assert(make(model = null).isLeft)
  }

  test("the work key is the vector key plus the model fingerprint") {
    val a = item(doc(1))
    val other = modelOf(Model.modelId, "v2", Model.dimension)
    val b = item(doc(1), other)
    assert(a.workKey == s"${a.summaryId}|${Model.fingerprint}")
    assert(a.workKey != b.workKey && a.vectorKey == b.vectorKey)
  }

  test("queue configuration is validated against the documented SQS limits") {
    def c(d: Int, m: Int, v: Duration) = QueueConfig.of(d, m, v)
    assert(c(10, 3, Duration.ofSeconds(30)).isRight)
    assert(c(0, 3, Duration.ofSeconds(30)).isLeft)
    assert(c(120001, 3, Duration.ofSeconds(30)).isLeft)
    assert(c(10, 0, Duration.ofSeconds(30)).isLeft)
    assert(c(10, 1001, Duration.ofSeconds(30)).isLeft)
    assert(c(10, 3, Duration.ofSeconds(43201)).isLeft)
    assert(c(10, 3, Duration.ofSeconds(-1)).isLeft)
    assert(c(10, 3, null).isLeft)
    assert(c(10, 3, Duration.ofSeconds(43200)).isRight && c(10, 1000, Duration.ZERO).isRight)
  }
