package scholarchain.storage.modelcall

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.bedrockruntime.model.InvokeModelResponse

import scholarchain.core.modelcall.ModelCallError

/** Review m4: an answer the embedder refuses is still billed, and its tokens are carried out. */
class TitanBillingSpec extends AnyFunSuite:

  private def reply(body: String): InvokeModelResponse =
    InvokeModelResponse.builder().body(SdkBytes.fromUtf8String(body)).build()

  private def answering(body: String): InvokeModelWire = _ => reply(body)

  private def embedder(wire: InvokeModelWire) = TitanFixtures.embedder(wire, 2)

  test("a usable answer is Counted with the reported tokens") {
    val a = embedder(answering("""{"embedding": [0.6, 0.8], "inputTextTokenCount": 7}"""))
      .embedBilled("x")
    assert(a.result.isRight && a.billing == Billing.Counted(7))
  }

  test("a wrong-size or not-normalized answer is an error but its tokens are still billed") {
    val wrongSize = embedder(answering("""{"embedding": [1, 0, 0], "inputTextTokenCount": 9}"""))
      .embedBilled("x")
    assert(wrongSize.result.left.exists(_.isInstanceOf[ModelCallError.Permanent]))
    assert(wrongSize.billing == Billing.Counted(9))
    val notUnit = embedder(answering("""{"embedding": [3, 4], "inputTextTokenCount": 11}"""))
      .embedBilled("x")
    assert(notUnit.result.isLeft && notUnit.billing == Billing.Counted(11))
  }

  test("an answer with no readable count was still billed: AnsweredUncounted, never NotBilled") {
    Vector(
      """{"embedding": [3, 4]}""",
      """{"embedding": [0.6, 0.8], "inputTextTokenCount": -1}""",
      """{"embedding": [0.6, 0.8], "inputTextTokenCount": 1.5}""",
      """[1, 0]""",
      "not json"
    ).foreach { b =>
      val a = embedder(answering(b)).embedBilled("x")
      assert(a.billing == Billing.AnsweredUncounted, b)
    }
    val over = TitanTextEmbedder.fromWire(
      TitanFixtures.modelOf(2),
      answering("""{"embedding": [0.6, 0.8], "inputTextTokenCount": 1}"""),
      TitanLimits(100, 10, 0.01)
    ).toOption.get
    assert(over.embedBilled("x").billing == Billing.AnsweredUncounted)
  }

  test("no answer, or an input that was never sent, is not billed") {
    val wire = new FakeInvokeWire
    wire.failNext(FakeInvokeWire.throttled)
    assert(TitanFixtures.embedder(wire).embedBilled("x").billing == Billing.NotBilled)
    wire.failNext(FakeInvokeWire.validation)
    assert(TitanFixtures.embedder(wire).embedBilled("x").billing == Billing.NotBilled)
    assert(TitanFixtures.embedder(wire).embedBilled("   ").billing == Billing.NotBilled)
    assert(TitanFixtures.embedder(wire).embedBilled("x" * 40000).billing == Billing.NotBilled)
  }

  test("embedCounted and embed give the same result as before") {
    val e = embedder(answering("""{"embedding": [0.6, 0.8], "inputTextTokenCount": 7}"""))
    assert(e.embedCounted("x").toOption.get.inputTokens == 7)
    assert(e.embed("x").isRight)
  }
