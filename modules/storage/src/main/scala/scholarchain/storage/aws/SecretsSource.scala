package scholarchain.storage.aws

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Arrays

import scala.util.control.NonFatal

import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import software.amazon.awssdk.services.secretsmanager.model.{
  GetSecretValueRequest,
  GetSecretValueResponse,
  ResourceNotFoundException
}

import scholarchain.core.config.AwsSettings
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy

/** The one Secrets Manager wire call the secret source makes: `GetSecretValue`. There is no create,
  * put, update, rotate, tag, policy or delete call here: secrets are Terraform artifacts, and a
  * value is set by a human outside agent sessions. Exactly ONE wire attempt, throwing the SDK's
  * exception on failure.
  */
trait SecretsWire:
  def getSecretValue(request: GetSecretValueRequest): GetSecretValueResponse

/** [[SecretsWire]] over a `SecretsManagerClient`. Building it makes no call. */
final class SdkSecretsWire(client: SecretsManagerClient) extends SecretsWire:
  def getSecretValue(request: GetSecretValueRequest): GetSecretValueResponse =
    client.getSecretValue(request)

  /** Releases the HTTP resources. */
  def close(): Unit = client.close()

/** The bytes of a secret. It never prints them: `toString` is fixed text, `equals` compares in
  * constant time, and the only way to the bytes is [[bytes]], which returns a fresh copy. The
  * caller owns what it does with them and is expected to hash or parse them at once and keep
  * nothing.
  */
final class SecretValue private (private val data: Array[Byte]):
  def size: Int = data.length
  def bytes: Array[Byte] = data.clone()
  override def toString: String = "SecretValue(redacted)"
  override def equals(o: Any): Boolean = o match
    case s: SecretValue => java.security.MessageDigest.isEqual(s.data, data)
    case _ => false
  override def hashCode(): Int = 0

object SecretValue:
  def of(bytes: Array[Byte]): SecretValue = new SecretValue(bytes.clone())

/** Where a service reads a secret from. The adapter holds no cache: how long a value may be reused
  * is the caller's policy (the API key store caches, bounded, in `services`).
  */
trait SecretSource:
  /** The current value (`AWSCURRENT`) of the one configured secret. Never logs, echoes or puts the
    * value, or any part of it, in an error.
    */
  def read(): Either[StorageError, SecretValue]

/** [[SecretSource]] over Secrets Manager `GetSecretValue`, by the configured secret ARN
  * (`services.api_auth_secret_arn`) and nothing else: no version ID, no write call.
  *
  * The value is `SecretString` as UTF-8, or `SecretBinary`; a response with neither, or with more
  * than `maxBytes` bytes (the service's own ceiling is 65,536 bytes,
  * https://docs.aws.amazon.com/secretsmanager/latest/userguide/reference_limits.html), is refused.
  * Errors carry the operation, the secret NAME (the last ARN segment; configuration, not the
  * value), the exception class, the status and the error code: never the SDK's own message.
  * Throttling and 5xx are `Transient`; a missing secret is `NotFound`; access denied, a KMS
  * decryption failure and everything else are permanent. Needs `secretsmanager:GetSecretValue` on
  * the secret, and `kms:Decrypt` on its key.
  */
final class SdkSecretSource(
    wire: SecretsWire,
    secretArn: String,
    maxBytes: Int,
    onClose: () => Unit = () => ()
) extends SecretSource:
  private val name = SecretsAdapters.secretName(secretArn)

  def close(): Unit = onClose()

  def read(): Either[StorageError, SecretValue] =
    try
      val r = wire.getSecretValue(GetSecretValueRequest.builder().secretId(secretArn).build())
      val string = Option(r.secretString())
      val binary = Option(r.secretBinary()).map(_.asByteArray())
      val bytes = string.map(_.getBytes(UTF_8)).orElse(binary)
      bytes match
        case None => Left(StorageError.InvalidArgument(s"secret $name holds no value"))
        case Some(b) if b.isEmpty => Left(StorageError.InvalidArgument(s"secret $name is empty"))
        case Some(b) if b.length > maxBytes =>
          Arrays.fill(b, 0.toByte)
          Left(StorageError.TooLarge(s"secret $name bytes", b.length.toLong, maxBytes.toLong))
        case Some(b) =>
          val v = SecretValue.of(b)
          Arrays.fill(b, 0.toByte)
          Right(v)
    catch
      case _: ResourceNotFoundException => Left(StorageError.NotFound(s"secret $name"))
      case NonFatal(e) =>
        val f = AwsFailures.describe(e, SecretsAdapters.TransientCodes)
        Left(AwsFailures.error(f, AwsFailures.text("secretsmanager GetSecretValue", name, f)))

/** Bounded retry of `StorageError.Transient` results and nothing else (law 7); the only retry layer
  * above [[SdkSecretSource]]. Reading is safe to repeat.
  */
final class RetryingSecretSource(inner: SecretSource, policy: RetryPolicy) extends SecretSource:
  private val retried = new java.util.concurrent.atomic.AtomicInteger(0)

  def retries: Int = retried.get

  def read(): Either[StorageError, SecretValue] =
    @scala.annotation.tailrec
    def loop(attempt: Int): Either[StorageError, SecretValue] =
      inner.read() match
        case Left(e) if e.transient && attempt < policy.maxAttempts =>
          retried.incrementAndGet()
          policy.sleep(policy.delayBefore(attempt))
          loop(attempt + 1)
        case other => other
    loop(1)

/** Builds the secret source from configuration. Nothing here reads a secret or makes a call: the
  * SDK resolves credentials lazily. The secret ARN must be a Secrets Manager ARN in the configured
  * Region and account (when given).
  */
object SecretsAdapters:
  val ServiceMaxBytes: Int = 65536

  val TransientCodes: Set[String] =
    Set("ThrottlingException", "InternalServiceError", "RequestTimeout")

  private val SecretArn =
    "^arn:aws(?:-[a-z]+)*:secretsmanager:([a-z0-9-]+):([0-9]{12}):secret:([A-Za-z0-9/_+=.@-]+)$".r

  /** The secret's name part (with its random suffix), or a placeholder for text that is no ARN. */
  def secretName(arn: String): String = arn match
    case SecretArn(_, _, n) => n
    case _ => "unknown-secret"

  def check(
      aws: AwsSettings,
      secretArn: String,
      callTimeoutMs: Int,
      maxBytes: Int
  ): Vector[String] =
    val region = if aws == null || aws.region == null then "" else aws.region
    AwsClientOptions.check(aws, callTimeoutMs) ++
      (secretArn match
        case null => Vector("the secret ARN is missing")
        case SecretArn(r, account, _) =>
          Option.when(r != region)(
            "the secret ARN is in another Region than aws.region"
          ).toVector ++
            Option.when(
              aws != null && aws.accountId != null && aws.accountId.nonEmpty &&
                aws.accountId != account
            )("the secret ARN is in another account than aws.account_id").toVector
        case _ => Vector("the secret ARN is not a Secrets Manager secret ARN")) ++
      Option.when(maxBytes < 1 || maxBytes > ServiceMaxBytes)(
        s"maxBytes is outside 1..$ServiceMaxBytes"
      ).toVector

  def fromConfig(
      aws: AwsSettings,
      secretArn: String,
      callTimeoutMs: Int,
      maxBytes: Int = ServiceMaxBytes
  ): Either[Vector[String], SdkSecretSource] =
    val problems = check(aws, secretArn, callTimeoutMs, maxBytes)
    if problems.nonEmpty then Left(problems)
    else
      val client = SecretsManagerClient
        .builder()
        .region(Region.of(aws.region))
        .overrideConfiguration(AwsClientOptions.clientOverride(callTimeoutMs))
        .build()
      Right(new SdkSecretSource(
        new SdkSecretsWire(client),
        secretArn,
        maxBytes,
        () => client.close()
      ))

  def retrying(
      source: SecretSource,
      policy: RetryPolicy = RetryPolicy.Default
  ): RetryingSecretSource =
    new RetryingSecretSource(source, policy)
