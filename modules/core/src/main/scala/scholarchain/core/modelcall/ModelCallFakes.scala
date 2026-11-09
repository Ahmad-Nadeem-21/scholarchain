package scholarchain.core.modelcall

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import scala.collection.mutable

/** A deterministic in-process embedder for tests: the same text under the same model ID and version
  * always gives the same vector, and another model version gives another one. It calls nothing
  * outside the process, keeps no clock, and is thread-safe. It counts its calls so a test can say
  * exactly how many embeddings a load asked for.
  *
  * Vectors are derived from SHA-256 and carry no meaning: similar texts are not near each other. A
  * test that needs similarity uses another fake (rag adds one).
  *
  * Test hooks, none of them part of the port: `calls`, `texts`, `failNext`, `rejectText`,
  * `answerWrongSizeFor`. The text bounds of `limits` apply: an empty text or one longer than
  * `limits.maxEmbeddingChars` is `InvalidInput`, and no vector is made.
  */
final class DeterministicTextEmbedder(
    val model: EmbeddingModelIdentity,
    val limits: ModelCallLimits = ModelCallLimits.ForTests
) extends TextEmbedder:
  private val lock = new Object
  private var count = 0
  private val seen = mutable.ArrayBuffer.empty[String]
  private var faults = 0
  private var fault: ModelCallError = ModelCallError.Transient("embedding model is throttling")
  private val rejected = mutable.Map.empty[String, ModelCallError]
  private val wrongSize = mutable.Set.empty[String]

  /** Every `embed` call, including the ones that failed. */
  def calls: Int = lock.synchronized(count)

  /** The text of every call, in order. */
  def texts: Vector[String] = lock.synchronized(seen.toVector)

  /** The next `n` calls fail with `error` (transient by default) before they do anything else. */
  def failNext(
      n: Int,
      error: ModelCallError = ModelCallError.Transient("embedding model is throttling")
  ): Unit =
    lock.synchronized {
      faults = n
      fault = error
    }

  /** Every call for exactly this text fails with `error`. */
  def rejectText(text: String, error: ModelCallError): Unit =
    lock.synchronized { rejected(text) = error }

  /** Every call for exactly this text returns a vector of the wrong size (`dimension + 1`). */
  def answerWrongSizeFor(text: String): Unit = lock.synchronized { wrongSize += text }

  def embed(text: String): Either[ModelCallError, Vector[Float]] = lock.synchronized {
    count += 1
    seen += text
    if faults > 0 then
      faults -= 1
      Left(fault)
    else if text == null || text.isEmpty then
      Left(ModelCallError.InvalidInput("text to embed is empty"))
    else if text.length > limits.maxEmbeddingChars then
      Left(
        ModelCallError.InvalidInput(
          s"text has ${text.length} characters, the limit is ${limits.maxEmbeddingChars}"
        )
      )
    else
      rejected.get(text) match
        case Some(e) => Left(e)
        case None =>
          val size = if wrongSize.contains(text) then model.dimension + 1 else model.dimension
          Right(DeterministicTextEmbedder.vectorFor(model, text, size))
  }

object DeterministicTextEmbedder:
  /** `size` floats in [-1, 1] derived from SHA-256 of model ID, model version and text. */
  def vectorFor(model: EmbeddingModelIdentity, text: String, size: Int): Vector[Float] =
    val seed = s"${model.modelId}|${model.modelVersion}|$text".getBytes(UTF_8)
    val out = Vector.newBuilder[Float]
    var block = 0
    var produced = 0
    while produced < size do
      val md = MessageDigest.getInstance("SHA-256")
      md.update(seed)
      md.update(ByteBuffer.allocate(4).putInt(block).array())
      val digest = md.digest()
      var i = 0
      while i + 4 <= digest.length && produced < size do
        val n = ByteBuffer.wrap(digest, i, 4).getInt
        out += (n.toDouble / Int.MaxValue.toDouble).toFloat
        produced += 1
        i += 4
      block += 1
    out.result()

/** A deterministic in-process LLM for tests. With no script it answers `fake-llm:` plus 16 hex
  * characters of SHA-256 over model ID, version, system text, prompt, `maxOutputTokens` and
  * temperature, so equal requests give equal answers and a changed model version changes the
  * answer. It calls nothing outside the process and is thread-safe.
  *
  * "Tokens" are whitespace-separated words here. An answer longer than `request.maxOutputTokens`
  * words is cut to that many and marked `truncated`, so the bound holds even for a long script.
  * `usage` is always reported (input words of system and prompt, output words of the answer).
  *
  * Test hooks, none of them part of the port: `calls`, `requests`, `answer`, `failNext`,
  * `rejectPrompt`.
  */
final class DeterministicLlm(val model: LlmModelIdentity) extends LlmPort:
  private val lock = new Object
  private var count = 0
  private val seen = mutable.ArrayBuffer.empty[LlmRequest]
  private var faults = 0
  private var fault: ModelCallError = ModelCallError.Transient("llm is throttling")
  private val rejected = mutable.Map.empty[String, ModelCallError]
  private val scripted = mutable.Map.empty[String, String]

  /** Every `complete` call, including the ones that failed. */
  def calls: Int = lock.synchronized(count)

  /** Every request received, in order. */
  def requests: Vector[LlmRequest] = lock.synchronized(seen.toVector)

  /** The structured-output spec of every request received, in order (`None` for a plain request).
    */
  def structuredOutputs: Vector[Option[StructuredOutputSpec]] =
    lock.synchronized(seen.toVector.map(_.structuredOutput))

  /** Every call whose prompt is exactly `prompt` answers `text` (still cut to the token bound). */
  def answer(prompt: String, text: String): Unit = lock.synchronized { scripted(prompt) = text }

  /** The next `n` calls fail with `error` (transient by default) before they do anything else. */
  def failNext(
      n: Int,
      error: ModelCallError = ModelCallError.Transient("llm is throttling")
  ): Unit =
    lock.synchronized {
      faults = n
      fault = error
    }

  /** Every call whose prompt is exactly `prompt` fails with `error`. */
  def rejectPrompt(prompt: String, error: ModelCallError): Unit =
    lock.synchronized { rejected(prompt) = error }

  private def words(s: String): Vector[String] = s.split("\\s+").toVector.filter(_.nonEmpty)

  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] = lock.synchronized {
    count += 1
    if request == null then Left(ModelCallError.InvalidInput("request is missing"))
    else
      seen += request
      if faults > 0 then
        faults -= 1
        Left(fault)
      else
        rejected.get(request.prompt) match
          case Some(e) => Left(e)
          case None =>
            val full =
              scripted.getOrElse(request.prompt, DeterministicLlm.defaultAnswer(model, request))
            val ws = words(full)
            val truncated = ws.size > request.maxOutputTokens
            val text = if truncated then ws.take(request.maxOutputTokens).mkString(" ") else full
            val usage = TokenUsage(
              words(request.system.getOrElse("")).size + words(request.prompt).size,
              words(text).size
            )
            Right(LlmResponse(text, model, Some(usage), truncated))
  }

object DeterministicLlm:
  def defaultAnswer(model: LlmModelIdentity, request: LlmRequest): String =
    val md = MessageDigest.getInstance("SHA-256")
    // Length-prefixed fields, so that no two different requests share a byte string.
    val material = Vector(
      model.modelId,
      model.modelVersion,
      request.system.fold("-")("+" + _),
      request.prompt,
      request.maxOutputTokens.toString,
      request.temperature.toString
    ).map(s => s"${s.length}:$s").mkString("|")
    val hex = md.digest(material.getBytes(UTF_8)).take(8).map(b => f"${b & 0xff}%02x").mkString
    s"fake-llm:$hex"
