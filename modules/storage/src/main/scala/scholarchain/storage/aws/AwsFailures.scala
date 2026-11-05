package scholarchain.storage.aws

import java.time.Duration

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** Shared client options of the S3 and S3 Vectors adapters (the DynamoDB adapter has its own, with
  * the same values). One wire attempt per port call: the SDK's own retries are off, and the port
  * level retry (a `Retrying...` decorator, or the loader's bounded policy) is the only retry layer.
  */
private[storage] object AwsClientOptions:
  val MinCallTimeoutMs: Int = 100
  val MaxCallTimeoutMs: Int = 600000

  def clientOverride(callTimeoutMs: Int): ClientOverrideConfiguration =
    val timeout = Duration.ofMillis(callTimeoutMs.toLong)
    ClientOverrideConfiguration
      .builder()
      .apiCallTimeout(timeout)
      .apiCallAttemptTimeout(timeout)
      .retryStrategy(AwsRetryStrategy.doNotRetry())
      .build()

  /** The problems of the settings, listed; none is defaulted. An account ID, when given, is the
    * expected bucket owner (12 digits).
    */
  def check(aws: AwsSettings, callTimeoutMs: Int): Vector[String] =
    Vector(
      Option.when(aws == null || aws.region == null || aws.region.isEmpty)("aws.region is missing"),
      Option.when(callTimeoutMs < MinCallTimeoutMs || callTimeoutMs > MaxCallTimeoutMs)(
        s"the call timeout must be in [$MinCallTimeoutMs, $MaxCallTimeoutMs] ms"
      ),
      Option.when(
        aws != null && aws.accountId != null && aws.accountId.nonEmpty &&
          !aws.accountId.matches("^[0-9]{12}$")
      )("aws.account_id is not 12 digits")
    ).flatten

/** Classification of an SDK failure for the adapters in this package.
  *
  * No-echo rule (D-C4): a message carries the operation, the configured resource name (bucket,
  * index; configuration, not data), the exception class, the HTTP status and the service error code
  * through [[ObjectStoreRules.show]]. It never carries the exception's own message, which can quote
  * keys or values, and never an object key, a metadata value or a vector.
  */
private[storage] object AwsFailures:

  enum Kind:
    case Transient, Denied, Permanent

  final case class Facts(kind: Kind, cls: String, status: Option[Int], code: String)

  private val AccessCodes: Set[String] = Set(
    "AccessDenied",
    "AccessDeniedException",
    "AllAccessDisabled",
    "InvalidAccessKeyId",
    "SignatureDoesNotMatch",
    "UnrecognizedClientException",
    "ExpiredToken",
    "ExpiredTokenException",
    "InvalidToken",
    "AccountProblem",
    "InvalidSignatureException",
    "MissingAuthenticationToken"
  )

  private def codeOf(e: AwsServiceException): String =
    Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("none")

  private def causedByIo(e: Throwable): Boolean =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(10)
      .exists(_.isInstanceOf[java.io.IOException])

  /** @param transientCodes
    *   service error codes a retry may cure, besides 5xx, 429 and throttling
    */
  def describe(e: Throwable, transientCodes: Set[String]): Facts =
    val cls = e.getClass.getSimpleName
    e match
      case s: AwsServiceException =>
        val c = codeOf(s)
        val st = s.statusCode()
        val kind =
          if transientCodes.contains(c) || st >= 500 || st == 429 || s.isThrottlingException then
            Kind.Transient
          else if AccessCodes.contains(c) || st == 401 || st == 403 then Kind.Denied
          else Kind.Permanent
        Facts(kind, cls, Some(st), c)
      case _: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException =>
        Facts(Kind.Transient, cls, None, "timeout")
      case c: SdkClientException if causedByIo(c) =>
        Facts(Kind.Transient, cls, None, "no-response")
      case _ => Facts(Kind.Permanent, cls, None, "client-side")

  /** The message of a failure: operation, resource and the three facts. */
  def text(op: String, resource: String, f: Facts): String =
    val status = f.status.fold("none")(_.toString)
    val base = s"$op on ${ObjectStoreRules.show(resource)} failed: ${f.cls}, status $status, " +
      s"code ${ObjectStoreRules.show(f.code)}"
    f.kind match
      case Kind.Denied => base + " (access denied; permanent)"
      case _ => base

  def error(f: Facts, message: String): StorageError =
    f.kind match
      case Kind.Transient => StorageError.Transient(message)
      case _ => StorageError.InvalidArgument(message)
