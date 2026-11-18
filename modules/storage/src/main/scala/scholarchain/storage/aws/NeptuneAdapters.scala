package scholarchain.storage.aws

import java.net.URI

import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.neptunedata.NeptunedataClient

import scholarchain.core.config.AwsSettings
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphEndpoint,
  GraphScope,
  GraphTarget,
  GraphTargetLimits,
  ReadOnlyGraphConnection,
  RetryingGraphTarget,
  WriterGraphConnection
}
import scholarchain.storage.neptune.read.{ExecutorGraphReadPort, GraphReaderParts, GraphReadPort}
import scholarchain.storage.StorageError

/** Builds the real Neptune adapters from configuration. Nothing here reads a secret or makes a
  * call: the SDK resolves credentials lazily through its default provider chain (the ECS task
  * role), and signs every request with SigV4 for the `neptune-db` service. Region from
  * `aws.region`; the endpoint and port come from the connection ([[GraphEndpoint]], parsed from
  * `SCHOLARCHAIN_NEPTUNE_ENDPOINT`), never from code. The request goes to `https://host:port`.
  *
  * The two factories are separate and share no write path:
  *   - [[reader]] builds only a [[SdkGraphQueryExecutor]] over a [[NeptuneQueryWire]] (one query
  *     call). The type it takes is [[ReadOnlyGraphConnection]]; a writer connection does not
  *     type-check. The executor offers no write method and refuses a text with a write clause.
  *   - [[loader]] builds the [[SdkGraphTarget]] over a [[NeptuneLoaderWire]]. It takes a
  *     [[WriterGraphConnection]], which only code inside `scholarchain.storage` can make.
  *
  * As for the vector adapters, the connection records which role the process is meant to run as;
  * the adapter uses the process's own credentials, so the Terraform role split (reader with
  * `neptune-db:ReadDataViaQuery` only, loader with the write and loader actions) is what enforces
  * it.
  */
object NeptuneAdapters:
  def check(aws: AwsSettings, callTimeoutMs: Int): Vector[String] =
    AwsClientOptions.check(aws, callTimeoutMs)

  private def client(
      aws: AwsSettings,
      endpoint: GraphEndpoint,
      callTimeoutMs: Int
  ): NeptunedataClient =
    NeptunedataClient
      .builder()
      .region(Region.of(aws.region))
      .endpointOverride(URI.create(s"https://${endpoint.host}:${endpoint.port}"))
      .overrideConfiguration(AwsClientOptions.clientOverride(callTimeoutMs))
      .build()

  /** The read-only executor for the runtime. */
  def reader(
      aws: AwsSettings,
      connection: ReadOnlyGraphConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], SdkGraphQueryExecutor] =
    val problems = check(aws, callTimeoutMs) ++
      Option.when(connection == null)("the reader connection is missing")
    if problems.nonEmpty then Left(problems)
    else
      val c = client(aws, connection.endpoint, callTimeoutMs)
      Right(new SdkGraphQueryExecutor(new SdkNeptuneQueryWire(c), connection, () => c.close()))

  /** The two read-only executors over ONE client: the template executor (scope claim and run
    * pointer) and the count executor (the S2 restore gate). `callTimeoutMs` is the client's default
    * call timeout; each count call carries its own per-query timeout, which takes precedence.
    * Closing either executor closes the shared client (once is enough; a second close is harmless).
    */
  def readerParts(
      aws: AwsSettings,
      connection: ReadOnlyGraphConnection,
      callTimeoutMs: Int
  ): Either[Vector[String], (GraphReaderParts, () => Unit)] =
    val problems = check(aws, callTimeoutMs) ++
      Option.when(connection == null)("the reader connection is missing")
    if problems.nonEmpty then Left(problems)
    else
      val c = client(aws, connection.endpoint, callTimeoutMs)
      val wire = new SdkNeptuneQueryWire(c)
      val close = () => c.close()
      Right(
        (
          GraphReaderParts(
            new SdkGraphQueryExecutor(wire, connection, close),
            new SdkGraphCountExecutor(wire, connection, close)
          ),
          close
        )
      )

  /** The read port over the real executor: checks the graph's recorded scope and pins the current
    * run when it opens (see [[ExecutorGraphReadPort.open]]). Reopen it after each completed load.
    */
  def openReadPort(
      executor: SdkGraphQueryExecutor,
      expected: GraphScope,
      policy: RetryPolicy = RetryPolicy.Default
  ): Either[StorageError, GraphReadPort] =
    ExecutorGraphReadPort.open(executor, expected, policy)

  /** The loader target. `bulkLoadRole` is the IAM role ARN associated with the cluster that reads
    * the staging prefix (contract 4.2, 7.3); it travels in the `StartLoaderJob` request and is
    * never logged.
    */
  def loader(
      aws: AwsSettings,
      connection: WriterGraphConnection,
      staging: BulkStaging,
      bulkLoadRole: CredentialRef,
      callTimeoutMs: Int,
      limits: GraphTargetLimits = GraphTargetLimits.Default,
      poll: LoadPollPolicy = LoadPollPolicy.Default
  ): Either[Vector[String], SdkGraphTarget] =
    val problems = check(aws, callTimeoutMs) ++
      Option.when(connection == null)("the writer connection is missing") ++
      Option.when(staging == null)("the bulk staging location is missing") ++
      Option.when(bulkLoadRole == null)("the bulk-load role is missing")
    if problems.nonEmpty then Left(problems)
    else
      val c = client(aws, connection.endpoint, callTimeoutMs)
      Right(
        new SdkGraphTarget(
          new SdkNeptuneLoaderWire(c),
          connection,
          staging,
          bulkLoadRole,
          aws.region,
          limits,
          queryTimeoutMillis = callTimeoutMs.toLong,
          poll = poll,
          onClose = () => c.close()
        )
      )

  /** The one retry layer above [[SdkGraphTarget]], which makes one wire attempt per call. */
  def retrying(
      target: GraphTarget,
      policy: RetryPolicy = RetryPolicy.Default
  ): RetryingGraphTarget =
    new RetryingGraphTarget(target, policy)
