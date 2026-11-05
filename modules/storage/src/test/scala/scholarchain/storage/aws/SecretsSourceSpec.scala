package scholarchain.storage.aws

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.services.secretsmanager.model.{
  DecryptionFailureException,
  GetSecretValueRequest,
  GetSecretValueResponse,
  ResourceNotFoundException,
  SecretsManagerException
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy

/** The Secrets Manager secret source with no network, over a stub wire. Runs in `sbt check`. */
class SecretsSourceSpec extends AnyFunSuite:

  private val Arn =
    "arn:aws:secretsmanager:us-east-1:123456789012:secret:scholarchain/dev/api-keys-AbC123"
  private val Marker = "TOP-SECRET-VALUE-0123456789"

  private def details(code: String) =
    AwsErrorDetails.builder().errorCode(code).errorMessage(Marker).serviceName("secretsmanager")
      .build()

  private def notFound: AwsServiceException =
    ResourceNotFoundException.builder().statusCode(400).message(Marker)
      .awsErrorDetails(details("ResourceNotFoundException")).build()
  private def decryption: AwsServiceException =
    DecryptionFailureException.builder().statusCode(400).message(Marker)
      .awsErrorDetails(details("DecryptionFailure")).build()
  private def denied: AwsServiceException =
    SecretsManagerException.builder().statusCode(400).message(Marker)
      .awsErrorDetails(details("AccessDeniedException")).build()
  private def throttled: AwsServiceException =
    SecretsManagerException.builder().statusCode(400).message(Marker)
      .awsErrorDetails(details("ThrottlingException")).build()
  private def internal: AwsServiceException =
    SecretsManagerException.builder().statusCode(500).message(Marker)
      .awsErrorDetails(details("InternalServiceError")).build()

  private final class Stub(answers: List[() => GetSecretValueResponse]) extends SecretsWire:
    var seen: Vector[GetSecretValueRequest] = Vector.empty
    private var rest = answers
    def getSecretValue(request: GetSecretValueRequest): GetSecretValueResponse =
      seen :+= request
      val next = rest.headOption.getOrElse(() => fail("unexpected extra call"))
      rest = rest.drop(1)
      next()

  private def text(s: String): () => GetSecretValueResponse =
    () => GetSecretValueResponse.builder().secretString(s).build()
  private def binary(b: Array[Byte]): () => GetSecretValueResponse =
    () => GetSecretValueResponse.builder().secretBinary(SdkBytes.fromByteArray(b)).build()
  private def boom(e: AwsServiceException): () => GetSecretValueResponse = () => throw e

  private def source(stub: SecretsWire, max: Int = 65536) = new SdkSecretSource(stub, Arn, max)

  private def err(e: Either[StorageError, SecretValue]): StorageError =
    e.fold(identity, _ => fail("expected an error"))

  test("GetSecretValue is called once, by the configured ARN, with no version or stage") {
    val stub = new Stub(List(text(Marker)))
    val v = source(stub).read().toOption.get
    assert(new String(v.bytes, "UTF-8") == Marker && v.size == Marker.length)
    assert(stub.seen.size == 1)
    val r = stub.seen.head
    assert(r.secretId == Arn && r.versionId == null && r.versionStage == null)
  }

  test("a binary secret is returned as its bytes") {
    val raw = Array[Byte](1, 2, 3, -4)
    assert(source(new Stub(List(binary(raw)))).read().toOption.get.bytes.toVector == raw.toVector)
  }

  test("the value never shows in toString, and equality does not leak through hashCode") {
    val v = source(new Stub(List(text(Marker)))).read().toOption.get
    assert(v.toString == "SecretValue(redacted)" && !v.toString.contains(Marker))
    assert(v == SecretValue.of(Marker.getBytes("UTF-8")) && v != SecretValue.of("other".getBytes))
    assert(v.hashCode == 0)
  }

  test("bytes returns a copy: changing it changes nothing inside") {
    val v = source(new Stub(List(text("abcdef")))).read().toOption.get
    v.bytes(0) = 0
    assert(new String(v.bytes, "UTF-8") == "abcdef")
  }

  test("an empty, missing or over-long value is refused, without the value") {
    assert(err(source(new Stub(List(text("")))).read()).isInstanceOf[StorageError.InvalidArgument])
    assert(
      err(source(new Stub(List(() => GetSecretValueResponse.builder().build()))).read())
        .isInstanceOf[StorageError.InvalidArgument]
    )
    err(source(new Stub(List(text(Marker))), max = 5).read()) match
      case StorageError.TooLarge(_, actual, limit) => assert(actual == Marker.length && limit == 5)
      case other => fail(s"expected TooLarge, got $other")
  }

  test("errors carry the operation, the secret name, class, status and code; never the message") {
    def run(e: AwsServiceException) = err(source(new Stub(List(boom(e)))).read())
    assert(run(notFound).isInstanceOf[StorageError.NotFound])
    assert(run(throttled).isInstanceOf[StorageError.Transient])
    assert(run(internal).isInstanceOf[StorageError.Transient])
    assert(run(denied).isInstanceOf[StorageError.InvalidArgument])
    assert(run(denied).message.contains("access denied; permanent"))
    assert(run(decryption).isInstanceOf[StorageError.InvalidArgument])
    Vector(notFound, throttled, internal, denied, decryption).foreach { e =>
      val m = run(e).message
      assert(!m.contains(Marker) && !m.contains("123456789012"), m)
      assert(m.contains("scholarchain/dev/api-keys-AbC123"), m)
    }
    val other = err(source(new Stub(List(() => throw new IllegalStateException(Marker)))).read())
    assert(!other.message.contains(Marker))
  }

  test("the retry decorator retries Transient only, within its bound") {
    val stub = new Stub(List(boom(throttled), boom(internal), text("v-ok")))
    val s = SecretsAdapters.retrying(source(stub), RetryPolicy.NoWait)
    assert(s.read().isRight && s.retries == 2 && stub.seen.size == 3)
    val denyStub = new Stub(List(boom(denied)))
    val d = SecretsAdapters.retrying(source(denyStub), RetryPolicy.NoWait)
    assert(d.read().isLeft && denyStub.seen.size == 1 && d.retries == 0)
    val always = new Stub(List.fill(4)(boom(throttled)))
    val a = SecretsAdapters.retrying(source(always), RetryPolicy.NoWait)
    assert(a.read().isLeft && always.seen.size == 4)
  }

  test("the factory checks the ARN, its Region and account, the timeout and the size bound") {
    val aws = AwsSettings("us-east-1", "123456789012")
    def problems(arn: String = Arn, a: AwsSettings = aws, t: Int = 5000, m: Int = 65536) =
      SecretsAdapters.check(a, arn, t, m)
    assert(problems().isEmpty)
    assert(problems(arn = null).nonEmpty)
    assert(problems(arn = "arn:aws:s3:::bucket").nonEmpty)
    assert(problems(arn = Arn.replace("us-east-1", "eu-west-1")).exists(_.contains("Region")))
    assert(problems(arn =
      Arn.replace("123456789012", "999999999999")
    ).exists(_.contains("account")))
    assert(
      problems(a = AwsSettings("us-east-1", "")).isEmpty,
      "no account configured: no account check"
    )
    assert(problems(t = 10).nonEmpty)
    assert(problems(m = 0).nonEmpty && problems(m = 65537).nonEmpty)
    assert(SecretsAdapters.fromConfig(aws, "nope", 5000).isLeft)
    assert(SecretsAdapters.secretName("junk") == "unknown-secret")
  }

  test("the wire seam has GetSecretValue only") {
    val names = classOf[SecretsWire].getMethods.map(_.getName).toSet
    assert(names == Set("getSecretValue"))
  }
