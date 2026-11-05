package scholarchain.storage.modelcall

import scala.collection.mutable.ArrayBuffer

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.bedrockruntime.model.{
  InvokeModelRequest,
  InvokeModelResponse,
  ThrottlingException,
  ValidationException
}

/** A model of the Titan Text Embeddings V2 `InvokeModel` answer behind [[InvokeModelWire]]: it
  * reads the request body as the real service would (`inputText`, `dimensions`, `normalize`),
  * answers a deterministic embedding of exactly `dimensions` values (unit length when `normalize`
  * is true) and a token count, and records every request. Test hooks: `failNext` (SDK exceptions
  * whose message is a marker the adapter must never echo) and `answerWith` (a raw body, for
  * malformed answers).
  */
final class FakeInvokeWire extends InvokeModelWire:
  private val lock = new Object
  private val recorded = ArrayBuffer.empty[InvokeModelRequest]
  private var faults = List.empty[AwsServiceException]
  private var raw: Option[String] = None

  def requests: Vector[InvokeModelRequest] = lock.synchronized(recorded.toVector)
  def failNext(errors: AwsServiceException*): Unit = lock.synchronized { faults = errors.toList }
  def answerWith(body: Option[String]): Unit = lock.synchronized { raw = body }

  def invokeModel(request: InvokeModelRequest): InvokeModelResponse = lock.synchronized {
    recorded += request
    faults match
      case e :: rest =>
        faults = rest
        throw e
      case Nil =>
        val body = raw.getOrElse {
          val in = ujson.read(request.body().asUtf8String()).obj
          val text = in("inputText").str
          val dim = in("dimensions").num.toInt
          val normalize = in("normalize").bool
          val v = FakeInvokeWire.vectorOf(text, dim, normalize)
          ujson.write(
            ujson.Obj(
              "embedding" -> ujson.Arr.from(v.map(f => ujson.Num(f.toDouble))),
              "inputTextTokenCount" -> text.split("\\s+").length
            )
          )
        }
        InvokeModelResponse.builder().body(SdkBytes.fromUtf8String(body))
          .contentType("application/json").build()
  }

object FakeInvokeWire:
  def vectorOf(text: String, dim: Int, normalize: Boolean): Vector[Float] =
    val rnd = new java.util.Random(text.hashCode.toLong * 31L + dim)
    val raw = Vector.fill(dim)(rnd.nextGaussian())
    val norm = math.sqrt(raw.map(x => x * x).sum)
    raw.map(x => (if normalize then x / norm else x).toFloat)

  private def details(code: String) =
    AwsErrorDetails.builder().errorCode(code).errorMessage("SECRET-DETAIL")
      .serviceName("bedrock-runtime").build()

  def throttled: AwsServiceException =
    ThrottlingException.builder().statusCode(429).message("SECRET-DETAIL")
      .awsErrorDetails(details("ThrottlingException")).build()

  def validation: AwsServiceException =
    ValidationException.builder().statusCode(400).message("SECRET-DETAIL")
      .awsErrorDetails(details("ValidationException")).build()
