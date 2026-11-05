package scholarchain.storage.dynamodb

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.core.exception.{
  ApiCallAttemptTimeoutException,
  ApiCallTimeoutException,
  SdkClientException
}
import software.amazon.awssdk.services.dynamodb.model.{
  ConditionalCheckFailedException,
  ResourceNotFoundException,
  TransactionCanceledException
}

import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** Maps SDK failures to the port's [[StorageError]] classes.
  *
  * No-echo rule (D-C4): a message carries only the operation, the table name (configuration, not
  * data), the exception class, the HTTP status and the service error code. It never carries the
  * exception's own message, which for DynamoDB can quote item keys and attribute values, and never
  * an item, a key or a value. The error code is shown through [[ObjectStoreRules.show]], so a
  * hostile or unexpected code cannot add control characters.
  *
  * Classes:
  *   - transient (the only retryable class): throttling, provisioned-throughput and request-limit
  *     errors, transaction conflicts, 5xx and 429 responses, and a call that got no response (a
  *     timeout, or an I/O failure under it);
  *   - permanent: validation, a missing table, access denied, an expired or unrecognised
  *     credential, an idempotency mismatch, any other 4xx, a client-side configuration failure such
  *     as missing credentials, and anything this mapping does not recognise.
  */
private[storage] object DynamoErrors:

  private val TransientCodes: Set[String] = Set(
    "ThrottlingException",
    "ProvisionedThroughputExceededException",
    "RequestLimitExceeded",
    "InternalServerError",
    "ServiceUnavailable",
    "TransactionConflictException",
    "TransactionInProgressException",
    "RequestTimeout",
    "RequestTimeoutException"
  )

  private val AccessCodes: Set[String] = Set(
    "AccessDeniedException",
    "UnrecognizedClientException",
    "ExpiredTokenException",
    "InvalidSignatureException",
    "IncompleteSignature",
    "MissingAuthenticationToken",
    "UnauthorizedOperation"
  )

  /** Cancellation reason codes of a cancelled transaction that a retry may cure. */
  private val TransientReasons: Set[String] = Set(
    "ThrottlingError",
    "ProvisionedThroughputExceeded",
    "TransactionConflict",
    "RequestLimitExceeded",
    "InternalServerError"
  )

  private def show(s: String): String = ObjectStoreRules.show(s)

  private def head(op: String, table: TableDef): String =
    s"dynamodb $op on table ${show(table.name)}"

  private def code(e: AwsServiceException): String =
    Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("none")

  private def causedByIo(e: Throwable): Boolean =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(10)
      .exists(_.isInstanceOf[java.io.IOException])

  /** The error for an exception thrown by one wire call. A failed condition is NOT handled here: it
    * is an outcome, not an error ([[conditionFailedItem]]).
    */
  def fromThrowable(op: String, table: TableDef, e: Throwable): StorageError =
    val cls = e.getClass.getSimpleName
    e match
      case _: ResourceNotFoundException =>
        StorageError.InvalidArgument(
          s"${head(op, table)} failed: no such table (ResourceNotFoundException, status 400)"
        )
      case s: AwsServiceException =>
        val c = code(s)
        val status = s.statusCode()
        val text = s"${head(op, table)} failed: $cls, status $status, code ${show(c)}"
        if TransientCodes.contains(c) || status >= 500 || status == 429 || s.isThrottlingException
        then StorageError.Transient(text)
        else if AccessCodes.contains(c) || status == 401 || status == 403 then
          StorageError.InvalidArgument(s"$text (access denied; permanent)")
        else if c == "ValidationException" && oversize(s) then
          // The service did not say how large the merged item was; one over the limit is shown.
          StorageError.TooLarge(
            "item bytes after the update (the service did not report the size)",
            DynamoLimits.Default.maxItemBytes.toLong + 1,
            DynamoLimits.Default.maxItemBytes.toLong
          )
        else StorageError.InvalidArgument(text)
      case _: ApiCallTimeoutException | _: ApiCallAttemptTimeoutException =>
        StorageError.Transient(s"${head(op, table)} failed: $cls (timeout)")
      case c: SdkClientException if causedByIo(c) =>
        StorageError.Transient(s"${head(op, table)} failed: $cls (no response from the service)")
      case _ =>
        StorageError.InvalidArgument(s"${head(op, table)} failed: $cls (client side; permanent)")

  /** True when a ValidationException says an item is over the size limit. The service text is only
    * read here, to classify; it is never part of the returned message.
    */
  private def oversize(e: AwsServiceException): Boolean =
    val m = Option(e.awsErrorDetails()).flatMap(d => Option(d.errorMessage())).getOrElse("")
    m.contains("Item size")

  /** The item a failed condition carries (`ReturnValuesOnConditionCheckFailure=ALL_OLD`), or `None`
    * when there was no item.
    */
  def conditionFailedItem(
      e: ConditionalCheckFailedException
  ): Either[StorageError, Option[DynamoItem]] =
    if e.hasItem && !e.item().isEmpty then DynamoTranslation.itemFromSdk(e.item()).map(Some(_))
    else Right(None)

  /** The outcome of a cancelled `TransactWriteItems`, from its per-action cancellation reasons.
    *   - `Right(false)`: a condition failed (an item already exists) and, the transaction being
    *     all-or-nothing, nothing was written. Not an error.
    *   - transient: a conflict, throttling or a server fault on any action;
    *   - anything else is a permanent error.
    * A transient reason wins over a failed condition, so that a retry can find out the real state.
    */
  def transactionCancelled(
      op: String,
      table: TableDef,
      e: TransactionCanceledException
  ): Either[StorageError, Boolean] =
    val codes =
      Option(e.cancellationReasons()).fold(Vector.empty[String])(
        _.asScala.toVector.map(r => Option(r.code()).getOrElse("None"))
      )
    val text =
      s"${head(op, table)} was cancelled: TransactionCanceledException, status " +
        s"${e.statusCode()}, reasons ${codes.map(show).mkString("[", ", ", "]")}"
    if codes.exists(TransientReasons.contains) then Left(StorageError.Transient(text))
    else if codes.contains("ConditionalCheckFailed") then Right(false)
    else Left(StorageError.InvalidArgument(text))
