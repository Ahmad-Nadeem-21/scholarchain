package scholarchain.storage.contract

import scholarchain.core.modelcall.{ModelCallError, TextEmbedder}
import scholarchain.storage.contract.Capability.*

/** What [[TextEmbedderContract]] needs from an embedder under test. */
trait EmbedderHarness:
  def embedder: TextEmbedder

  /** The next `n` calls fail with a transient service fault ([[Capability.FaultInjection]]). The
    * fault carries a marker the embedder must never echo.
    */
  def failTransient(n: Int): Unit = throw new UnsupportedOperationException("failTransient")

  /** The next `n` calls fail with a permanent refusal ([[Capability.FaultInjection]]). */
  def failPermanent(n: Int): Unit = throw new UnsupportedOperationException("failPermanent")

  /** The marker inside the injected faults. */
  def faultMarker: String = "SECRET-DETAIL"

  /** Releases held resources. */
  def cleanup(): Unit = ()

/** The [[TextEmbedder]] contract (core `modelcall`) as a reusable suite, for the embedders that
  * call a real model (A1 noted storage had none): the Titan embedder runs it over a stub wire in
  * `sbt check` and, behind `RequiresAws`, over Bedrock.
  *
  * What it pins: the answer has exactly `model.dimension` finite values; the same text gives the
  * same direction and different texts differ; the answer is unit length (the embedder asks for a
  * normalized embedding); an empty or missing text is `InvalidInput`, never retryable; a transient
  * fault is `Transient` and a refusal `Permanent`, and neither carries the input text or the
  * service message.
  */
abstract class TextEmbedderContract extends ContractSuite:

  protected def newHarness(): EmbedderHarness

  private def cosine(a: Vector[Float], b: Vector[Float]): Double =
    val dot = a.zip(b).map((x, y) => x.toDouble * y).sum
    val na = math.sqrt(a.map(x => x.toDouble * x).sum)
    val nb = math.sqrt(b.map(x => x.toDouble * x).sum)
    dot / (na * nb)

  private def modelError[A](e: Either[ModelCallError, A]): ModelCallError =
    e.fold(identity, a => fail(s"expected an error, got $a"))

  contractTest("an embedding has exactly the model's dimension and only finite values") {
    val e = newHarness().embedder
    val v = e.embedChecked("graph theory of scholarly collaboration").fold(
      x => fail(s"unexpected error: $x"),
      identity
    )
    assert(v.size == e.model.dimension)
    assert(v.forall(f => !f.isNaN && !f.isInfinite))
    assert(e.model.dimension >= 1 && e.model.modelId.nonEmpty)
  }

  contractTest("the same text gives the same direction; different texts differ") {
    val e = newHarness().embedder
    def emb(t: String) = e.embedChecked(t).fold(x => fail(s"unexpected error: $x"), identity)
    val a1 = emb("coauthor networks in computer science")
    val a2 = emb("coauthor networks in computer science")
    val b = emb("protein folding with transformers")
    assert(cosine(a1, a2) > 0.999, "the same text twice")
    assert(a1 != b && cosine(a1, b) < 0.999, "another text")
  }

  contractTest("the embedding is unit length, as requested") {
    val v = newHarness().embedder.embedChecked("normalised").fold(
      x => fail(s"unexpected error: $x"),
      identity
    )
    val norm = math.sqrt(v.map(f => f.toDouble * f).sum)
    assert(math.abs(norm - 1.0) < 0.01, s"norm $norm")
  }

  contractTest("an empty, blank or missing text is InvalidInput and not retryable") {
    val e = newHarness().embedder
    Vector("", "   ", null).foreach { t =>
      modelError(e.embed(t)) match
        case ModelCallError.InvalidInput(_) => ()
        case other => fail(s"expected InvalidInput, got $other")
    }
    assert(!modelError(e.embed("")).retryable)
  }

  contractTest(
    "a transient fault is Transient and a refusal Permanent; neither echoes text or service message",
    FaultInjection
  ) {
    val h = newHarness()
    val text = "TEXT-THAT-MUST-NOT-LEAK"
    h.failTransient(1)
    val t = modelError(h.embedder.embed(text))
    assert(t.isInstanceOf[ModelCallError.Transient] && t.retryable)
    h.failPermanent(1)
    val p = modelError(h.embedder.embed(text))
    assert(p.isInstanceOf[ModelCallError.Permanent] && !p.retryable)
    val shown = Vector(t, p).map(_.toString).mkString(" ")
    assert(!shown.contains(text) && !shown.contains(h.faultMarker), shown)
    assert(h.embedder.embedChecked(text).isRight, "the fault was one-shot")
  }
