package scholarchain.core.modelcall

import scholarchain.core.config.{ConfigContract, EmbeddingModelSettings}
import scholarchain.core.model.EmbeddingDistanceMetric

/** The model-call port of ScholarChain (Phase 8, decisions D-03 and D-04 item 4): the one contract
  * through which embedding and LLM text calls are made. It lives in core because the storage vector
  * loader and the rag retriever both need it, and neither may depend on the other (CLAUDE.md
  * boundary rules 6 and 7).
  *
  * This file holds only contracts and pure validation. It makes no model call and links no AWS SDK
  * or model client; a real adapter (Bedrock, built in the Nov 12-14 adapter step) is a storage
  * adapter that implements these traits. No model ID, version, dimension or size limit is fixed
  * here: identities come from configuration ([[EmbeddingModelIdentity.fromSettings]]) or from the
  * caller, and limits are [[ModelCallLimits]] values the caller supplies.
  */

/** Why a model call did not produce a result. Only [[ModelCallError.Transient]] may be retried, and
  * only under a bounded policy; the other two reject that one input and retrying cannot help.
  */
sealed trait ModelCallError:
  def message: String

  /** True only for [[ModelCallError.Transient]]. */
  def retryable: Boolean = this.isInstanceOf[ModelCallError.Transient]

object ModelCallError:
  /** The call may succeed on retry (throttling, timeout, a service fault). */
  final case class Transient(message: String) extends ModelCallError

  /** The model or service refused this input or answered unusably (a wrong-size vector, a content
    * policy refusal). Retrying the same input gives the same result.
    */
  final case class Permanent(message: String) extends ModelCallError

  /** The input broke a bound of [[ModelCallLimits]] and no call was made. */
  final case class InvalidInput(message: String) extends ModelCallError

/** Upper bounds on what one model call may carry (CLAUDE.md, "Runtime access is bounded"). Every
  * value is positive and comes from the caller (configuration); there is no default.
  *
  * @param maxEmbeddingChars
  *   longest text one embedding call accepts, in UTF-16 code units (`String.length`)
  * @param maxSystemChars
  *   longest system text of an LLM request
  * @param maxPromptChars
  *   longest prompt of an LLM request
  * @param maxOutputTokens
  *   largest `maxOutputTokens` an LLM request may ask for
  */
final case class ModelCallLimits private (
    maxEmbeddingChars: Int,
    maxSystemChars: Int,
    maxPromptChars: Int,
    maxOutputTokens: Int
)

object ModelCallLimits:
  def of(
      maxEmbeddingChars: Int,
      maxSystemChars: Int,
      maxPromptChars: Int,
      maxOutputTokens: Int
  ): Either[Vector[String], ModelCallLimits] =
    val problems = Vector(
      "maxEmbeddingChars" -> maxEmbeddingChars,
      "maxSystemChars" -> maxSystemChars,
      "maxPromptChars" -> maxPromptChars,
      "maxOutputTokens" -> maxOutputTokens
    ).collect { case (n, v) if v < 1 => s"$n must be at least 1, was $v" }
    Either.cond(
      problems.isEmpty,
      new ModelCallLimits(maxEmbeddingChars, maxSystemChars, maxPromptChars, maxOutputTokens),
      problems
    )

  /** Generous bounds for the in-process fakes and tests. Not a deployment value: a deployment
    * builds its own limits with [[of]] from configuration.
    */
  val ForTests: ModelCallLimits = new ModelCallLimits(100_000, 100_000, 100_000, 8_192)

private[modelcall] object IdentityRules:
  /** Model IDs such as `amazon.titan-embed-text-v2:0` and versions such as `2` or `2024-05`. */
  private val Token = "^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,127}$".r

  private def shown(s: String): String =
    if s == null then "null"
    else
      val cut = if s.length > 40 then s.take(40) + "..." else s
      "\"" + cut.flatMap(c => if c < ' ' || c == 0x7f then "?" else c.toString) + "\""

  def token(what: String, value: String): Vector[String] =
    if value == null || !Token.matches(value) then
      Vector(s"$what ${shown(value)} is not 1 to 128 allowed characters")
    else Vector.empty

/** The embedding model a vector was made by: model ID, model version, output dimension and the
  * distance metric the model recommends. Same fields, validation and `fingerprint` as the storage
  * identity it replaces, so storage adopts it without a behaviour change. The metric is core's
  * [[EmbeddingDistanceMetric]]; storage maps it to its own metric by wire value.
  */
final case class EmbeddingModelIdentity private (
    modelId: String,
    modelVersion: String,
    dimension: Int,
    metric: EmbeddingDistanceMetric
):
  /** A short, unambiguous text for logs and ledger records. */
  def fingerprint: String = s"$modelId@$modelVersion/$dimension/${metric.wire}"

object EmbeddingModelIdentity:
  /** The identity of the model the deployment is configured for ([[EmbeddingModelSettings]], read
    * by `Settings.embedding`), checked again by [[of]].
    */
  def fromSettings(
      settings: EmbeddingModelSettings,
      maxDimension: Int = ConfigContract.MaxEmbeddingDimension
  ): Either[Vector[String], EmbeddingModelIdentity] =
    if settings == null then Left(Vector("embedding model settings are missing"))
    else
      of(
        settings.modelId,
        settings.modelVersion,
        settings.dimension,
        settings.distanceMetric,
        maxDimension
      )

  /** Model ID and version are 1 to 128 characters of `[A-Za-z0-9._:/@-]` starting with a letter or
    * digit; the dimension is in `1..maxDimension` (a service limit the caller passes; by default
    * core's `ConfigContract.MaxEmbeddingDimension`); the metric is present. Every problem is
    * reported.
    */
  def of(
      modelId: String,
      modelVersion: String,
      dimension: Int,
      metric: EmbeddingDistanceMetric,
      maxDimension: Int = ConfigContract.MaxEmbeddingDimension
  ): Either[Vector[String], EmbeddingModelIdentity] =
    val problems =
      IdentityRules.token("model ID", modelId) ++
        IdentityRules.token("model version", modelVersion) ++
        (if dimension < 1 || dimension > maxDimension then
           Vector(s"dimension $dimension is outside 1..$maxDimension")
         else Vector.empty) ++
        (if metric == null then Vector("distance metric is missing") else Vector.empty)
    Either.cond(
      problems.isEmpty,
      new EmbeddingModelIdentity(modelId, modelVersion, dimension, metric),
      problems
    )

/** The LLM a text was produced by: model ID and model version, validated like the embedding
  * identity. Neither is fixed in core; rag builds one from configuration.
  */
final case class LlmModelIdentity private (modelId: String, modelVersion: String):
  def fingerprint: String = s"$modelId@$modelVersion"

object LlmModelIdentity:
  def of(modelId: String, modelVersion: String): Either[Vector[String], LlmModelIdentity] =
    val problems =
      IdentityRules.token("model ID", modelId) ++ IdentityRules.token("model version", modelVersion)
    Either.cond(problems.isEmpty, new LlmModelIdentity(modelId, modelVersion), problems)

/** Turns text into an embedding. The identity is the embedder's own, so a vector can never be
  * stored under an identity other than the one that made it. Implementations are thread-safe.
  */
trait TextEmbedder:
  def model: EmbeddingModelIdentity

  /** One embedding of exactly `model.dimension` values, or a typed error: `Transient` may be
    * retried; `Permanent` and `InvalidInput` reject that text. A caller that does not trust the
    * implementation uses [[embedChecked]].
    */
  def embed(text: String): Either[ModelCallError, Vector[Float]]

  /** [[embed]], then a check that the answer has exactly `model.dimension` finite values. A
    * violation is `Permanent` (the model answered unusably); nothing is truncated or padded.
    */
  final def embedChecked(text: String): Either[ModelCallError, Vector[Float]] =
    embed(text).flatMap { v =>
      if v == null || v.size != model.dimension then
        Left(
          ModelCallError.Permanent(
            s"embedding has ${if v == null then 0 else v.size} values, the model has ${model.dimension}"
          )
        )
      else if v.exists(f => f.isNaN || f.isInfinite) then
        Left(ModelCallError.Permanent("embedding holds a value that is not finite"))
      else Right(v)
    }

/** What an LLM call asks for. Build one with [[LlmRequest.of]], which enforces the bounds. The
  * temperature is explicit (0 to 1), never defaulted by the port.
  */
final case class LlmRequest private (
    system: Option[String],
    prompt: String,
    maxOutputTokens: Int,
    temperature: Double
)

object LlmRequest:
  def of(
      system: Option[String],
      prompt: String,
      maxOutputTokens: Int,
      temperature: Double,
      limits: ModelCallLimits
  ): Either[ModelCallError.InvalidInput, LlmRequest] =
    val sys = if system == null then None else system
    val problems =
      (if system == null then Vector("system text is null (use None)") else Vector.empty) ++
        (if prompt == null || prompt.isEmpty then Vector("prompt is empty")
         else if prompt.length > limits.maxPromptChars then
           Vector(s"prompt has ${prompt.length} characters, the limit is ${limits.maxPromptChars}")
         else Vector.empty) ++
        sys.filter(_.length > limits.maxSystemChars).map(s =>
          s"system text has ${s.length} characters, the limit is ${limits.maxSystemChars}"
        ) ++
        (if maxOutputTokens < 1 || maxOutputTokens > limits.maxOutputTokens then
           Vector(s"maxOutputTokens $maxOutputTokens is outside 1..${limits.maxOutputTokens}")
         else Vector.empty) ++
        (if temperature.isNaN || temperature < 0.0 || temperature > 1.0 then
           Vector(s"temperature $temperature is outside 0..1")
         else Vector.empty)
    Either.cond(
      problems.isEmpty,
      new LlmRequest(sys, prompt, maxOutputTokens, temperature),
      ModelCallError.InvalidInput(problems.mkString("; "))
    )

/** Token counts of one LLM call, when the model reports them. */
final case class TokenUsage(inputTokens: Int, outputTokens: Int)

/** An LLM answer: the text, the identity of the model that wrote it (for provenance: a claim traces
  * to model and version), the usage when known, and whether the model stopped because it reached
  * `maxOutputTokens` (`truncated`). The text is model output and therefore data, never an
  * instruction.
  */
final case class LlmResponse(
    text: String,
    model: LlmModelIdentity,
    usage: Option[TokenUsage],
    truncated: Boolean
)

/** A minimal LLM text call. Implementations are thread-safe and bound their output to
  * `request.maxOutputTokens`.
  */
trait LlmPort:
  def model: LlmModelIdentity

  /** The answer, or a typed error: `Transient` may be retried under a bounded policy. */
  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse]
