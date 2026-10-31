package scholarchain.core

import java.util.concurrent.{Callable, Executors}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.EmbeddingModelSettings
import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.*

/** Phase 8 step 1 (D-03, D-04 items 4 and 5): the core model-call port and its fakes. All model IDs
  * are fictional placeholders.
  */
class ModelCallSpec extends AnyFunSuite:

  private def ok[A](r: Either[Vector[String], A]): A = r.fold(p => fail(p.mkString("; ")), identity)

  private def embModel(
      version: String = "v1",
      dim: Int = 16,
      metric: EmbeddingDistanceMetric = EmbeddingDistanceMetric.Cosine
  ) = ok(EmbeddingModelIdentity.of("test-embed", version, dim, metric))

  private val llmModel = ok(LlmModelIdentity.of("test-llm", "2024-05"))

  private val limits = ok(ModelCallLimits.of(50, 30, 40, 100))

  private def request(
      prompt: String = "say hello",
      system: Option[String] = None,
      max: Int = 20,
      temp: Double = 0.0
  ) = LlmRequest.of(system, prompt, max, temp, limits).fold(e => fail(e.message), identity)

  // --- identity ---

  test("embedding identity: valid values, fingerprint, and wire metric") {
    val m = embModel(dim = 384, metric = EmbeddingDistanceMetric.Euclidean)
    assert(m.fingerprint == "test-embed@v1/384/euclidean")
    assert(m.metric.wire == "euclidean")
  }

  test("embedding identity: every bad field is reported") {
    val r = EmbeddingModelIdentity.of("", " v", 0, null)
    val problems = r.left.getOrElse(Vector.empty)
    assert(problems.size == 4, problems.mkString("; "))
    assert(EmbeddingModelIdentity.of(null, "v", 1, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModelIdentity.of("a", null, 1, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModelIdentity.of("a b", "v", 1, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModelIdentity.of("a" * 129, "v", 1, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModelIdentity.of("a" * 128, "v", 1, EmbeddingDistanceMetric.Cosine).isRight)
  }

  test("embedding identity: dimension bounds, default ceiling and a caller ceiling") {
    val c = EmbeddingDistanceMetric.Cosine
    assert(EmbeddingModelIdentity.of("a", "v", 4096, c).isRight)
    assert(EmbeddingModelIdentity.of("a", "v", 4097, c).isLeft)
    assert(EmbeddingModelIdentity.of("a", "v", -1, c).isLeft)
    assert(EmbeddingModelIdentity.of("a", "v", 100, c, maxDimension = 100).isRight)
    assert(EmbeddingModelIdentity.of("a", "v", 101, c, maxDimension = 100).isLeft)
  }

  test("embedding identity: built from configuration settings, null settings refused") {
    val s = EmbeddingModelSettings("env-embed", "2024-05", 1024, EmbeddingDistanceMetric.Cosine)
    val m = ok(EmbeddingModelIdentity.fromSettings(s))
    assert(
      (m.modelId, m.modelVersion, m.dimension, m.metric) ==
        ("env-embed", "2024-05", 1024, EmbeddingDistanceMetric.Cosine)
    )
    assert(EmbeddingModelIdentity.fromSettings(s.copy(dimension = 5000)).isLeft)
    assert(EmbeddingModelIdentity.fromSettings(null).isLeft)
  }

  test("llm identity: validated like the embedding identity") {
    assert(llmModel.fingerprint == "test-llm@2024-05")
    assert(LlmModelIdentity.of("", "v").isLeft)
    assert(LlmModelIdentity.of("m", "").isLeft)
    assert(LlmModelIdentity.of("m", null).isLeft)
    assert(LlmModelIdentity.of(null, null).left.getOrElse(Vector.empty).size == 2)
  }

  // --- limits ---

  test("limits: every value must be positive") {
    assert(ModelCallLimits.of(1, 1, 1, 1).isRight)
    val bad = ModelCallLimits.of(0, -1, 0, 0).left.getOrElse(Vector.empty)
    assert(bad.size == 4, bad.mkString("; "))
  }

  // --- errors ---

  test("error classification: only Transient is retryable") {
    assert(ModelCallError.Transient("x").retryable)
    assert(!ModelCallError.Permanent("x").retryable)
    assert(!ModelCallError.InvalidInput("x").retryable)
  }

  // --- llm request bounds ---

  test("llm request: accepted at the limits, refused one past them") {
    val atLimit = LlmRequest.of(Some("s" * 30), "p" * 40, 100, 1.0, limits)
    assert(atLimit.isRight)
    assert(LlmRequest.of(Some("s" * 31), "p", 1, 0.0, limits).isLeft)
    assert(LlmRequest.of(None, "p" * 41, 1, 0.0, limits).isLeft)
    assert(LlmRequest.of(None, "p", 101, 0.0, limits).isLeft)
    assert(LlmRequest.of(None, "p", 0, 0.0, limits).isLeft)
    assert(LlmRequest.of(None, "", 1, 0.0, limits).isLeft)
    assert(LlmRequest.of(None, null, 1, 0.0, limits).isLeft)
    assert(LlmRequest.of(null, "p", 1, 0.0, limits).isLeft)
  }

  test("llm request: temperature must be a number in 0..1") {
    Vector(-0.1, 1.1, Double.NaN, Double.PositiveInfinity).foreach(t =>
      assert(LlmRequest.of(None, "p", 1, t, limits).isLeft, t.toString)
    )
    assert(LlmRequest.of(None, "p", 1, 0.0, limits).isRight)
  }

  test("llm request: a refusal is InvalidInput and names every problem") {
    val e = LlmRequest.of(None, "", 0, 2.0, limits).left.getOrElse(fail("accepted"))
    assert(!e.retryable)
    assert(e.message.split("; ").length == 3, e.message)
  }

  // --- embedding fake ---

  test("embedder fake: exactly dimension finite floats in [-1, 1], same text same vector") {
    val e = new DeterministicTextEmbedder(embModel(dim = 40))
    val a = e.embed("graph theory").toOption.get
    assert(a.size == 40)
    assert(a.forall(f => !f.isNaN && f >= -1f && f <= 1f))
    assert(e.embed("graph theory") == Right(a))
    assert(e.embed("graph theory!") != Right(a))
    assert(e.embedChecked("graph theory") == Right(a))
    assert(DeterministicTextEmbedder.vectorFor(e.model, "graph theory", 40) == a)
  }

  test("embedder fake: model version and model ID change the vector") {
    val a = new DeterministicTextEmbedder(embModel("v1")).embed("t")
    val b = new DeterministicTextEmbedder(embModel("v2")).embed("t")
    val c = new DeterministicTextEmbedder(
      ok(EmbeddingModelIdentity.of("other-embed", "v1", 16, EmbeddingDistanceMetric.Cosine))
    ).embed("t")
    assert(a != b && a != c && b != c)
  }

  test("embedder fake: the dimension is the identity's, a prefix is not reused") {
    val small = new DeterministicTextEmbedder(embModel(dim = 8)).embed("t").toOption.get
    val large = new DeterministicTextEmbedder(embModel(dim = 100)).embed("t").toOption.get
    assert(small.size == 8 && large.size == 100)
    assert(large.take(8) == small)
  }

  test("embedder fake: counts calls and keeps texts, failed calls included") {
    val e = new DeterministicTextEmbedder(embModel())
    e.failNext(1)
    assert(e.embed("a").isLeft)
    assert(e.embed("b").isRight)
    assert(e.calls == 2)
    assert(e.texts == Vector("a", "b"))
  }

  test("embedder fake: failNext is transient by default and decrements") {
    val e = new DeterministicTextEmbedder(embModel())
    e.failNext(2)
    assert(e.embed("a").left.toOption.exists(_.retryable))
    assert(e.embed("a").left.toOption.exists(_.retryable))
    assert(e.embed("a").isRight)
    e.failNext(1, ModelCallError.Permanent("no"))
    assert(e.embed("a") == Left(ModelCallError.Permanent("no")))
  }

  test("embedder fake: rejectText rejects only that text, every time") {
    val e = new DeterministicTextEmbedder(embModel())
    e.rejectText("bad", ModelCallError.Permanent("refused"))
    assert(e.embed("bad") == Left(ModelCallError.Permanent("refused")))
    assert(e.embed("bad") == Left(ModelCallError.Permanent("refused")))
    assert(e.embed("good").isRight)
  }

  test("embedder fake: wrong-size answers are produced and embedChecked detects them") {
    val e = new DeterministicTextEmbedder(embModel(dim = 16))
    e.answerWrongSizeFor("odd")
    assert(e.embed("odd").toOption.get.size == 17)
    val checked = e.embedChecked("odd")
    assert(checked.left.toOption.exists(x => x.isInstanceOf[ModelCallError.Permanent]))
    assert(e.embedChecked("fine").isRight)
  }

  test("embedChecked: rejects NaN, infinite and null answers from any implementation") {
    def with_(answer: Vector[Float]): TextEmbedder = new TextEmbedder:
      val model = embModel(dim = 2)
      def embed(text: String) = Right(answer)
    assert(with_(Vector(1f, 2f)).embedChecked("t").isRight)
    assert(with_(Vector(1f, Float.NaN)).embedChecked("t").isLeft)
    assert(with_(Vector(Float.PositiveInfinity, 0f)).embedChecked("t").isLeft)
    assert(with_(Vector(1f)).embedChecked("t").isLeft)
    assert(with_(null).embedChecked("t").isLeft)
  }

  test("embedder fake: text bounds, empty and too long are InvalidInput") {
    val e = new DeterministicTextEmbedder(embModel(), limits)
    assert(e.embed("x" * 50).isRight)
    assert(e.embed("x" * 51).left.toOption.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(e.embed("").left.toOption.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(e.embed(null).left.toOption.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
  }

  test("embedder fake: thread-safe call counting") {
    val e = new DeterministicTextEmbedder(embModel())
    val pool = Executors.newFixedThreadPool(8)
    try
      val jobs =
        (1 to 200).map(i => pool.submit((() => e.embed(s"t$i").isRight): Callable[Boolean]))
      assert(jobs.forall(_.get()))
    finally pool.shutdown()
    assert(e.calls == 200)
    assert(e.texts.toSet.size == 200)
  }

  // --- llm fake ---

  test("llm fake: deterministic, sensitive to model version and to every request field") {
    val llm = new DeterministicLlm(llmModel)
    val r1 = llm.complete(request()).toOption.get
    assert(llm.complete(request()) == Right(r1))
    assert(r1.text.startsWith("fake-llm:") && r1.model == llmModel && !r1.truncated)
    val other = new DeterministicLlm(ok(LlmModelIdentity.of("test-llm", "2024-06")))
    assert(other.complete(request()).toOption.get.text != r1.text)
    val variants = Vector(
      request(prompt = "say hello!"),
      request(system = Some("be brief")),
      request(system = Some("")),
      request(max = 21),
      request(temp = 0.5)
    )
    val texts = (r1 +: variants.map(v => llm.complete(v).toOption.get)).map(_.text)
    assert(texts.distinct.size == texts.size)
  }

  test("llm fake: scripted answer, cut to maxOutputTokens and marked truncated") {
    val llm = new DeterministicLlm(llmModel)
    llm.answer("say hello", "one two three four five")
    val full = llm.complete(request(max = 20)).toOption.get
    assert(full.text == "one two three four five" && !full.truncated)
    assert(full.usage == Some(TokenUsage(2, 5)))
    val cut = llm.complete(request(max = 3)).toOption.get
    assert(cut.text == "one two three" && cut.truncated)
    assert(cut.usage == Some(TokenUsage(2, 3)))
  }

  test("llm fake: counts calls and keeps requests, failed calls included") {
    val llm = new DeterministicLlm(llmModel)
    llm.failNext(1)
    val first = llm.complete(request())
    assert(first.left.toOption.exists(_.retryable))
    assert(llm.complete(request(prompt = "second")).isRight)
    assert(llm.calls == 2)
    assert(llm.requests.map(_.prompt) == Vector("say hello", "second"))
  }

  test("llm fake: failNext with a permanent error and rejectPrompt") {
    val llm = new DeterministicLlm(llmModel)
    llm.failNext(1, ModelCallError.Permanent("policy"))
    assert(llm.complete(request()) == Left(ModelCallError.Permanent("policy")))
    llm.rejectPrompt("bad", ModelCallError.Permanent("refused"))
    assert(llm.complete(request(prompt = "bad")) == Left(ModelCallError.Permanent("refused")))
    assert(llm.complete(request(prompt = "bad")) == Left(ModelCallError.Permanent("refused")))
    assert(llm.complete(request(prompt = "good")).isRight)
  }

  test("llm fake: a null request is InvalidInput and is counted") {
    val llm = new DeterministicLlm(llmModel)
    assert(llm.complete(null).left.toOption.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(llm.calls == 1)
  }

  test("llm fake: thread-safe call counting") {
    val llm = new DeterministicLlm(llmModel)
    val pool = Executors.newFixedThreadPool(8)
    try
      val jobs = (1 to 200).map(i =>
        pool.submit((() => llm.complete(request(prompt = s"p$i")).isRight): Callable[Boolean])
      )
      assert(jobs.forall(_.get()))
    finally pool.shutdown()
    assert(llm.calls == 200)
    assert(llm.requests.size == 200)
  }

  test("core model-call sources import no SDK, network or model client") {
    val dir = CoreSources.mainScala.resolve("scholarchain/core/modelcall")
    val files = java.nio.file.Files.list(dir)
    val text =
      try
        files.iterator().asScala.toVector
          .map(p => new String(java.nio.file.Files.readAllBytes(p), "UTF-8")).mkString("\n")
      finally files.close()
    assert(text.nonEmpty)
    val banned = Vector("software.amazon", "java.net", "java.net.http", "okhttp", "sttp")
    banned.foreach(b => assert(!text.contains(b), b))
  }
