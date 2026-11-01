package scholarchain.storage.modelcall

import java.time.Duration

import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient
import software.amazon.awssdk.services.bedrockruntime.model.{ConverseRequest, ConverseResponse}

import scholarchain.core.config.{AwsSettings, RuntimeBounds}

/** The real [[ConverseClient]] over `BedrockRuntimeClient`. Building it makes no network call and
  * reads no credential: the SDK resolves credentials lazily, on the first call, through its default
  * provider chain (environment, profile, role). No key is accepted or stored here.
  *
  * Bounds: the Region is `aws.region` and the timeout is `runtime.stage_timeout_ms`, both from core
  * configuration. The SDK makes ONE attempt (`doNotRetry`) and the timeout covers the whole call,
  * so a retry is always the caller's bounded policy for a `Transient` error, and a call counter in
  * a harness counts every wire call.
  */
final class SdkConverseClient private (underlying: BedrockRuntimeClient) extends ConverseClient:
  def converse(request: ConverseRequest): ConverseResponse = underlying.converse(request)

  /** Releases the HTTP resources. */
  def close(): Unit = underlying.close()

object SdkConverseClient:
  def fromConfig(
      aws: AwsSettings,
      bounds: RuntimeBounds
  ): Either[Vector[String], SdkConverseClient] =
    if aws == null || aws.region == null || aws.region.isEmpty then
      Left(Vector("aws.region is missing"))
    else if bounds == null || bounds.stageTimeoutMs < 1 then
      Left(Vector("runtime.stage_timeout_ms must be at least 1"))
    else
      val timeout = Duration.ofMillis(bounds.stageTimeoutMs.toLong)
      val override_ = ClientOverrideConfiguration
        .builder()
        .apiCallTimeout(timeout)
        .apiCallAttemptTimeout(timeout)
        .retryStrategy(AwsRetryStrategy.doNotRetry())
        .build()
      val client = BedrockRuntimeClient
        .builder()
        .region(Region.of(aws.region))
        .overrideConfiguration(override_)
        .build()
      Right(new SdkConverseClient(client))
