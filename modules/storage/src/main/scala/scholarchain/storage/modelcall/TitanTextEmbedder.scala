package scholarchain.storage.modelcall

import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient
import software.amazon.awssdk.services.bedrockruntime.model.{
  InvokeModelRequest,
  InvokeModelResponse
}

import scholarchain.core.config.AwsSettings
import scholarchain.core.modelcall.*
import scholarchain.storage.aws.AwsClientOptions
import scala.util.control.NonFatal

/** The one Bedrock Runtime call the Titan embedder makes: `InvokeModel`. A test stubs it, so the
  * embedder is exercised without a network. Exactly ONE wire attempt, throwing the SDK's exception
  * on failure.
  */
trait InvokeModelWire:
  def invokeModel(request: InvokeModelRequest): InvokeModelResponse

/** [[InvokeModelWire]] over a `BedrockRuntimeClient`. Building it makes no call. */
final class SdkInvokeModelWire(client: BedrockRuntimeClient) extends InvokeModelWire:
  def invokeModel(request: InvokeModelRequest): InvokeModelResponse = client.invokeModel(request)

  /** Releases the HTTP resources. */
  def close(): Unit = client.close()

/** Bounds of one Titan call.
  *
  * @param maxInputChars
  *   ScholarChain's own bound on the input text. The model's documented context window is 8K tokens
  *   (https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-amazon-titan-text-embeddings-v2.html);
  *   32,768 characters stays under it at about four characters per token, and the service refuses
  *   anything longer with a validation error (`Permanent`)
  * @param maxResponseBytes
  *   a response body over this is refused unread (1,024 floats are about 25 KB of JSON)
  * @param normTolerance
  *   how far from 1 the Euclidean norm of the answer may be, since the request asks for a
  *   normalized embedding; a bigger gap means the service ignored the request
  */
final case class TitanLimits(maxInputChars: Int, maxResponseBytes: Int, normTolerance: Double)

object TitanLimits:
  val Default: TitanLimits = TitanLimits(32768, 1024 * 1024, 0.01)

/** An embedding and what the call cost in input tokens (`inputTextTokenCount`; the model is billed
  * per input token).
  */
final case class TitanEmbedding(vector: Vector[Float], inputTokens: Int)

/** A [[TextEmbedder]] over Amazon Titan Text Embeddings V2 through Bedrock `InvokeModel` (Phase 12
  * A5, decision D-04; spike confirmed 1,024 dimensions, norm 1.000000).
  *
  * Request body: `{"inputText": <text>, "dimensions": <model.dimension>, "normalize": true}`, with
  * content type and accept `application/json`. The model ID is the configured
  * `models.embedding_model_id`, the dimension is `models.embedding_dimension`; nothing is hardcoded
  * here but the wire format of this model family, and a model ID of another family is refused when
  * the embedder is built.
  *
  * Response: `embedding` (an array of numbers) and `inputTextTokenCount`. The answer is refused
  * (`Permanent`) unless it has exactly `model.dimension` values, each finite as a 32-bit float, and
  * a Euclidean norm within `normTolerance` of 1. Nothing is truncated, padded or rescaled.
  *
  * Errors are values. Failures map like the Converse port ([[BedrockLlmPort.mapFailure]]):
  * throttling, 5xx, timeouts and network faults are `Transient`; validation, access and the rest
  * `Permanent`. Messages carry only the exception class, the status and the error code, never the
  * text or a vector. This class has no logger and makes one wire attempt per call: the caller's
  * bounded policy is the only retry layer.
  */
final class TitanTextEmbedder private[modelcall] (
    val model: EmbeddingModelIdentity,
    wire: InvokeModelWire,
    limits: TitanLimits,
    onClose: () => Unit,
    gate: ThrottleGate
) extends TokenCountingEmbedder:

  def close(): Unit = onClose()

  /** Throttle counters of this embedder (a measured result for the load experiment). */
  def throttleStats: ThrottleStats = gate.stats

  def embed(text: String): Either[ModelCallError, Vector[Float]] = embedCounted(text).map(_.vector)

  /** [[embed]] with the token count of the call. */
  override def embedCounted(text: String): Either[ModelCallError, TitanEmbedding] =
    embedBilled(text).result

  /** [[embedCounted]] with the billing of the call: an answer the embedder refuses (wrong size, not
    * normalized, a missing count) is still an answer the service billed, so its tokens are carried
    * here instead of being lost with the error.
    */
  override def embedBilled(text: String): TitanAnswer =
    if text == null || text.trim.isEmpty then
      TitanAnswer(
        Left(ModelCallError.InvalidInput("the text to embed is empty")),
        Billing.NotBilled
      )
    else if text.length > limits.maxInputChars then
      TitanAnswer(
        Left(
          ModelCallError.InvalidInput(
            s"the text has ${text.length} characters, the limit is ${limits.maxInputChars}"
          )
        ),
        Billing.NotBilled
      )
    else
      val request = TitanTextEmbedder.request(model, text)
      gate.run(wire.invokeModel(request)) match
        case Left(e) => TitanAnswer(Left(e), Billing.NotBilled)
        case Right(response) =>
          TitanAnswer(
            TitanTextEmbedder.parse(response, model, limits),
            TitanTextEmbedder.billingOf(response, limits)
          )

object TitanTextEmbedder:
  /** The model family this adapter speaks. */
  val ModelFamily: String = "amazon.titan-embed-text-v2"

  /** The embedder for `model`, or the problems. A model ID outside the Titan V2 family is refused:
    * another family has another request format.
    */
  def fromWire(
      model: EmbeddingModelIdentity,
      wire: InvokeModelWire,
      limits: TitanLimits = TitanLimits.Default,
      onClose: () => Unit = () => (),
      gate: ThrottleGate = ThrottleGate.system()
  ): Either[Vector[String], TitanTextEmbedder] =
    val problems =
      (if model == null then Vector("embedding model identity is missing")
       else if !model.modelId.startsWith(ModelFamily) then
         Vector(s"model ID is not in the Titan Text Embeddings V2 family ($ModelFamily)")
       else Vector.empty) ++
        (if wire == null then Vector("invoke wire is missing") else Vector.empty) ++
        (if gate == null then Vector("throttle gate is missing") else Vector.empty) ++
        (if limits == null || limits.maxInputChars < 1 || limits.maxResponseBytes < 1 ||
           limits.normTolerance <= 0
         then Vector("Titan limits are missing or not positive")
         else Vector.empty)
    if problems.nonEmpty then Left(problems)
    else Right(new TitanTextEmbedder(model, wire, limits, onClose, gate))

  /** The real embedder: builds the client (Region from `aws.region`, one attempt per call, the call
    * timeout in `[100, 600000]` ms) and wraps it. Makes no call and reads no credential.
    */
  def fromConfig(
      aws: AwsSettings,
      model: EmbeddingModelIdentity,
      callTimeoutMs: Int,
      limits: TitanLimits = TitanLimits.Default
  ): Either[Vector[String], TitanTextEmbedder] =
    val problems = AwsClientOptions.check(aws, callTimeoutMs)
    if problems.nonEmpty then Left(problems)
    else
      val client = BedrockRuntimeClient
        .builder()
        .region(Region.of(aws.region))
        .overrideConfiguration(AwsClientOptions.clientOverride(callTimeoutMs))
        .build()
      fromWire(model, new SdkInvokeModelWire(client), limits, () => client.close()) match
        case Right(e) => Right(e)
        case Left(p) =>
          client.close()
          Left(p)

  /** The request for `text`. Pure; public so a test can see exactly what would be sent. */
  def request(model: EmbeddingModelIdentity, text: String): InvokeModelRequest =
    val body = ujson.write(
      ujson.Obj("inputText" -> text, "dimensions" -> model.dimension, "normalize" -> true)
    )
    InvokeModelRequest
      .builder()
      .modelId(model.modelId)
      .contentType("application/json")
      .accept("application/json")
      .body(SdkBytes.fromUtf8String(body))
      .build()

  /** What an `InvokeModel` answer cost, read leniently: the token count is taken from the body
    * whenever the body is a JSON object with a whole, non-negative `inputTextTokenCount`, whatever
    * else is wrong with the answer. An answer without a readable count is `AnsweredUncounted`.
    */
  def billingOf(response: InvokeModelResponse, limits: TitanLimits): Billing =
    if response == null then Billing.NotBilled
    else if response.body() == null then Billing.AnsweredUncounted
    else
      val bytes = response.body().asByteArray()
      if bytes.length > limits.maxResponseBytes then Billing.AnsweredUncounted
      else
        try
          ujson.read(bytes) match
            case o: ujson.Obj =>
              o.value.get("inputTextTokenCount") match
                case Some(ujson.Num(n)) if n.isWhole && n >= 0 && n <= Int.MaxValue =>
                  Billing.Counted(n.toInt)
                case _ => Billing.AnsweredUncounted
            case _ => Billing.AnsweredUncounted
        catch case NonFatal(_) => Billing.AnsweredUncounted

  /** The typed result for an `InvokeModel` answer; every refusal is `Permanent`. */
  def parse(
      response: InvokeModelResponse,
      model: EmbeddingModelIdentity,
      limits: TitanLimits
  ): Either[ModelCallError, TitanEmbedding] =
    def bad(why: String): Either[ModelCallError, TitanEmbedding] =
      Left(ModelCallError.Permanent(s"the embedding answer is unusable: $why"))
    if response == null || response.body() == null then bad("no response body")
    else
      val bytes = response.body().asByteArray()
      if bytes.length > limits.maxResponseBytes then bad("the body is over the size bound")
      else
        val parsed =
          try
            ujson.read(bytes) match
              case o: ujson.Obj => Some(o)
              case _ => None
          catch case NonFatal(_) => None
        parsed match
          case None => bad("the body is not a JSON object")
          case Some(o) =>
            o.value.get("embedding") match
              case Some(ujson.Arr(values)) =>
                val nums = values.toVector.map {
                  case ujson.Num(d) => Some(d)
                  case _ => None
                }
                if nums.exists(_.isEmpty) then bad("the embedding holds a non-number")
                else
                  val doubles = nums.flatten
                  if doubles.size != model.dimension then
                    bad(s"${doubles.size} values, the model is configured for ${model.dimension}")
                  else
                    val floats = doubles.map(_.toFloat)
                    if floats.exists(f => f.isNaN || f.isInfinite) then
                      bad("a value is not finite")
                    else
                      val norm = math.sqrt(floats.map(f => f.toDouble * f.toDouble).sum)
                      if math.abs(norm - 1.0) > limits.normTolerance then
                        bad("the embedding is not normalized as requested")
                      else
                        val tokens = o.value.get("inputTextTokenCount") match
                          case Some(ujson.Num(n)) if n.isWhole && n >= 0 && n <= Int.MaxValue =>
                            Some(n.toInt)
                          case _ => None
                        tokens match
                          case Some(t) => Right(TitanEmbedding(floats, t))
                          case None => bad("inputTextTokenCount is missing or not a count")
              case _ => bad("the embedding field is missing")
