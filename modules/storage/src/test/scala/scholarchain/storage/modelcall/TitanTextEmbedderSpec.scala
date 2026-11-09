package scholarchain.storage.modelcall

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.{ApiCallTimeoutException, SdkClientException}
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse

import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.*
import scholarchain.storage.contract.{EmbedderHarness, TextEmbedderContract}

private[modelcall] object TitanFixtures:
  val ModelId = "amazon.titan-embed-text-v2:0"
  val Dim = 1024

  def modelOf(dim: Int = Dim, modelId: String = ModelId): EmbeddingModelIdentity =
    EmbeddingModelIdentity.of(modelId, "2024-04", dim, EmbeddingDistanceMetric.Cosine)
      .fold(p => throw new AssertionError(p.mkString("; ")), identity)

  def embedder(wire: InvokeModelWire, dim: Int = Dim): TitanTextEmbedder =
    TitanTextEmbedder.fromWire(
      modelOf(dim),
      wire,
      gate = new FakeThrottleClock().gate()
    ).fold(
      p => throw new AssertionError(p.mkString("; ")),
      identity
    )

/** The Titan embedder over a stub wire: the shared [[TextEmbedderContract]], no network. */
class TitanTextEmbedderContractSpec extends TextEmbedderContract:
  protected def newHarness(): EmbedderHarness = new EmbedderHarness:
    private val wire = new FakeInvokeWire
    val embedder: TextEmbedder = TitanFixtures.embedder(wire)
    override def failTransient(n: Int): Unit =
      wire.failNext(Seq.fill(n)(FakeInvokeWire.throttled)*)
    override def failPermanent(n: Int): Unit =
      wire.failNext(Seq.fill(n)(FakeInvokeWire.validation)*)

/** Request shape, response validation, error mapping and no-echo of the Titan embedder. */
class TitanTextEmbedderSpec extends AnyFunSuite:

  private def reply(body: String): InvokeModelResponse =
    InvokeModelResponse.builder().body(SdkBytes.fromUtf8String(body)).build()

  private def wireAnswering(body: String): InvokeModelWire = _ => reply(body)

  private def unit(dim: Int): String =
    val v = Vector.tabulate(dim)(i => if i == 0 then 1.0 else 0.0)
    ujson.write(ujson.Arr.from(v.map(ujson.Num(_))))

  private def err(e: Either[ModelCallError, ?]): ModelCallError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  test("the request is the documented Titan V2 body, with the configured model and dimension") {
    val wire = new FakeInvokeWire
    val e = TitanFixtures.embedder(wire, 256)
    assert(e.embed("hello graph").isRight)
    val r = wire.requests.head
    assert(r.modelId == TitanFixtures.ModelId)
    assert(r.contentType == "application/json" && r.accept == "application/json")
    val body = ujson.read(r.body().asUtf8String()).obj
    assert(body.keySet == Set("inputText", "dimensions", "normalize"))
    assert(body("inputText").str == "hello graph")
    assert(body("dimensions").num.toInt == 256 && body("normalize").bool)
  }

  test("the answer is the embedding and the token count; the dimension is checked") {
    val wire = new FakeInvokeWire
    val r = TitanFixtures.embedder(wire).embedCounted("one two three").toOption.get
    assert(r.vector.size == 1024 && r.inputTokens == 3)
  }

  test("a wrong dimension is refused, not truncated or padded") {
    val body = s"""{"embedding": ${unit(512)}, "inputTextTokenCount": 4}"""
    val e = TitanFixtures.embedder(wireAnswering(body))
    err(e.embed("x")) match
      case ModelCallError.Permanent(m) => assert(m.contains("512") && m.contains("1024"))
      case other => fail(s"expected Permanent, got $other")
  }

  test("a value that is not finite as a float, a non-number or a missing field is refused") {
    def run(body: String) = err(TitanFixtures.embedder(wireAnswering(body), 2).embed("x"))
    Vector(
      """{"embedding": [1e300, 0], "inputTextTokenCount": 1}""",
      """{"embedding": [1, "a"], "inputTextTokenCount": 1}""",
      """{"embedding": [1, null], "inputTextTokenCount": 1}""",
      """{"inputTextTokenCount": 1}""",
      """{"embedding": [1, 0]}""",
      """{"embedding": [1, 0], "inputTextTokenCount": -1}""",
      """{"embedding": [1, 0], "inputTextTokenCount": 1.5}""",
      """[1, 0]""",
      "not json"
    ).foreach(b => assert(run(b).isInstanceOf[ModelCallError.Permanent], b))
  }

  test("an answer that is not unit length is refused (the service ignored normalize)") {
    val e = TitanFixtures.embedder(
      wireAnswering("""{"embedding": [3, 4], "inputTextTokenCount": 1}"""),
      2
    )
    err(e.embed("x")) match
      case ModelCallError.Permanent(m) => assert(m.contains("not normalized"))
      case other => fail(s"expected Permanent, got $other")
    val ok = TitanFixtures.embedder(
      wireAnswering("""{"embedding": [0.6, 0.8], "inputTextTokenCount": 1}"""),
      2
    )
    assert(ok.embed("x").isRight)
  }

  test("a body over the size bound is refused unread") {
    val small = TitanLimits(100, 10, 0.01)
    val e = TitanTextEmbedder
      .fromWire(
        TitanFixtures.modelOf(2),
        wireAnswering("""{"embedding": [1, 0], "inputTextTokenCount": 1}"""),
        small
      )
      .toOption.get
    assert(err(e.embed("x")).isInstanceOf[ModelCallError.Permanent])
  }

  test("text over the bound is InvalidInput and no call is made") {
    val wire = new FakeInvokeWire
    val e = TitanTextEmbedder
      .fromWire(TitanFixtures.modelOf(), wire, TitanLimits(10, 1024 * 1024, 0.01)).toOption.get
    assert(err(e.embed("x" * 11)).isInstanceOf[ModelCallError.InvalidInput])
    assert(e.embed("x" * 10).isRight)
    assert(wire.requests.size == 1)
  }

  test("only the Titan V2 family is built; a missing wire or a bad limit is a problem") {
    val wire = new FakeInvokeWire
    val other = TitanFixtures.modelOf(modelId = "cohere.embed-english-v3")
    assert(TitanTextEmbedder.fromWire(other, wire).isLeft)
    assert(TitanTextEmbedder.fromWire(null, wire).isLeft)
    assert(TitanTextEmbedder.fromWire(TitanFixtures.modelOf(), null).isLeft)
    assert(TitanTextEmbedder.fromWire(
      TitanFixtures.modelOf(),
      wire,
      TitanLimits(0, 1, 0.01)
    ).isLeft)
    assert(TitanTextEmbedder.fromWire(TitanFixtures.modelOf(), wire).isRight)
  }

  test("failures map like the Converse port: throttling, timeouts and network are Transient") {
    def run(e: => Throwable) =
      err(TitanFixtures.embedder(_ => throw e).embed("TEXT-MUST-NOT-LEAK"))
    assert(run(FakeInvokeWire.throttled).isInstanceOf[ModelCallError.Transient])
    assert(run(ApiCallTimeoutException.create(1000)).isInstanceOf[ModelCallError.Transient])
    assert(
      run(SdkClientException.create("connection reset")).isInstanceOf[ModelCallError.Transient]
    )
    assert(run(FakeInvokeWire.validation).isInstanceOf[ModelCallError.Permanent])
    assert(run(new IllegalStateException("boom")).isInstanceOf[ModelCallError.Permanent])
    val shown = run(FakeInvokeWire.validation).toString
    assert(!shown.contains("SECRET-DETAIL") && !shown.contains("TEXT-MUST-NOT-LEAK"), shown)
  }

  test("the embedder is the configured identity and a call makes one wire attempt") {
    val wire = new FakeInvokeWire
    wire.failNext(FakeInvokeWire.throttled)
    val e = TitanFixtures.embedder(wire)
    assert(e.model.modelId == TitanFixtures.ModelId && e.model.dimension == 1024)
    assert(e.embed("x").isLeft)
    assert(wire.requests.size == 1, "no hidden retry")
  }
