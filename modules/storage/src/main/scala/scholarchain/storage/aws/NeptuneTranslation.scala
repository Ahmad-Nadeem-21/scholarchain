package scholarchain.storage.aws

import java.time.Duration

import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  GetLoaderJobStatusRequest,
  StartLoaderJobRequest
}

import scholarchain.storage.StorageError
import scholarchain.storage.neptune.{BulkLoadRequest, PropValue}
import scholarchain.storage.s3.ObjectStoreRules

/** The constant statements of the loader path, one string literal each (a compile-time constant).
  * Nothing here is built from a value: every runtime value is a `$name` parameter, bound in the
  * parameter JSON of `ExecuteOpenCypherQuery`. The read templates stay in `GraphQueryText`.
  *
  * Fixed IDs: the scope claim and the run pointer are single nodes with a code-constant ID
  * ([[NeptuneStatements.ClaimId]], [[NeptuneStatements.PointerId]]), written with the Neptune
  * custom-ID form `` `~id` ``. Neptune keeps vertex IDs unique, so two writers cannot make two
  * claims or two pointers. These IDs are not Spark identifiers and cannot collide with them
  * (`scr:`, `dblp:`, `openalex:` and the like).
  */
object NeptuneStatements:
  final val ClaimId: String = "scholarchain:scope-claim"
  final val PointerId: String = "scholarchain:run-pointer"

  /** Conditional create of the one scope claim. `ON CREATE SET` runs only when the node is new, so
    * an existing claim is never overwritten; the row returned is what the graph records (the new
    * claim or the one that was already there), and the caller compares it with the scope it wanted.
    */
  final val ClaimScope: String =
    "MERGE (s:ScopeClaim {`~id`: $claimId}) " +
      "ON CREATE SET s.environment = $environment, s.runScope = $runScope " +
      "RETURN s.environment AS environment, s.runScope AS runScope"

  private final val PointerColumns: String =
    "RETURN p.runId AS runId, p.windowsJson AS windowsJson, p.generation AS generation, " +
      "p.loadToken AS loadToken"

  /** The first pointer (`expected = None`): created only if the fixed-ID node is absent. */
  final val PointerCreate: String =
    "MERGE (p:RunPointer {`~id`: $pointerId}) " +
      "ON CREATE SET p.runId = $runId, p.windowsJson = $windowsJson, " +
      "p.generation = $generation, p.loadToken = $loadToken " + PointerColumns

  /** The compare-and-set. One statement, one transaction: the MATCH/WHERE on the expected
    * generation and the SET happen in the same mutation query, so the check and the write cannot be
    * separated by another writer. No row comes back when the generation differs (or the node is
    * absent).
    */
  final val PointerAdvance: String =
    "MATCH (p:RunPointer) WHERE id(p) = $pointerId AND p.generation = $expectedGeneration " +
      "SET p.runId = $runId, p.windowsJson = $windowsJson, " +
      "p.generation = $generation, p.loadToken = $loadToken " + PointerColumns

  // ---- inventory and the pre-write checks (reads)

  private final val NodeColumns: String =
    "RETURN id(n) AS id, labels(n) AS labels, properties(n) AS props"
  private final val EdgeColumns: String =
    "RETURN id(e) AS id, type(e) AS type, id(a) AS fromId, id(b) AS toId, properties(e) AS props"

  final val NodePage: String =
    "MATCH (n) WHERE id(n) > $after " + NodeColumns + " ORDER BY id(n) ASC LIMIT $pageSize"
  final val EdgePage: String =
    "MATCH (a)-[e]->(b) WHERE id(e) > $after " + EdgeColumns +
      " ORDER BY id(e) ASC LIMIT $pageSize"
  final val NodeLookup: String = "MATCH (n) WHERE id(n) IN $ids " + NodeColumns
  final val EdgeLookup: String = "MATCH (a)-[e]->(b) WHERE id(e) IN $ids " + EdgeColumns

  /** Labels of the two control nodes; they are not model nodes and never appear in an inventory. */
  val ControlLabels: Set[String] = Set("ScopeClaim", "RunPointer")

  /** Every statement of this object, for tests that pin the closed set. */
  val All: Vector[String] =
    Vector(ClaimScope, PointerCreate, PointerAdvance, NodePage, EdgePage, NodeLookup, EdgeLookup)

/** Failure mapping of the Neptune adapters (the shared [[AwsFailures]] with Neptune's codes). */
private[storage] object NeptuneFailures:
  /** Codes a retry may cure (besides 5xx, 429 and the SDK's throttling flag). A write conflict
    * (`ConcurrentModificationException`) is transient: the statements are idempotent or
    * compare-and-set, so the caller's bounded retry is safe. Malformed queries, constraint
    * violations, read-only violations and access denial are permanent.
    */
  val TransientCodes: Set[String] = Set(
    "ConcurrentModificationException",
    "TooManyRequestsException",
    "ThrottlingException",
    "TimeLimitExceededException",
    "ServerShutdownException",
    "InternalFailureException",
    "MemoryLimitExceededException",
    "QueryLimitExceededException",
    "ClientTimeoutException"
  )

  def failure(op: String, e: Throwable): StorageError =
    val f = AwsFailures.describe(e, TransientCodes)
    AwsFailures.error(f, AwsFailures.text("neptune " + op, "graph", f))

/** Pure request builders and result converters of the Neptune adapters. */
private[storage] object NeptuneTranslation:

  def queryRequest(
      text: String,
      parametersJson: Option[String],
      timeoutMillis: Long
  ): ExecuteOpenCypherQueryRequest =
    val timeout = Duration.ofMillis(timeoutMillis)
    val config = AwsRequestOverrideConfiguration
      .builder()
      .apiCallTimeout(timeout)
      .apiCallAttemptTimeout(timeout)
      .build()
    val b = ExecuteOpenCypherQueryRequest.builder().openCypherQuery(text)
    parametersJson.foreach(p => b.parameters(p))
    b.overrideConfiguration(config).build()

  // ---- results

  /** A document as JSON. A number is a JSON number (precision beyond 2^53 is not kept; the counters
    * and generations the graph stores are far below it).
    */
  def toJson(d: Document): ujson.Value =
    if d == null || d.isNull then ujson.Null
    else if d.isString then ujson.Str(d.asString)
    else if d.isBoolean then ujson.Bool(d.asBoolean)
    else if d.isNumber then ujson.Num(d.asNumber.doubleValue)
    else if d.isList then ujson.Arr.from(d.asList.asScala.toVector.map(toJson))
    else if d.isMap then
      ujson.Obj.from(d.asMap.asScala.toVector.map((k, v) => k -> toJson(v)))
    else ujson.Null

  /** The `results` document must be a list of rows; anything else is refused. */
  def rows(results: Document, what: String): Either[StorageError, Vector[ujson.Value]] =
    if results == null || !results.isList then
      Left(
        StorageError.Invalid(
          s"neptune result $what",
          Vector("the results are missing or are not a list of rows")
        )
      )
    else Right(results.asList.asScala.toVector.map(toJson))

  /** The Document rows (typed numbers kept), for the inventory. */
  def documentRows(results: Document, what: String): Either[StorageError, Vector[Document]] =
    if results == null || !results.isList then
      Left(
        StorageError.Invalid(
          s"neptune result $what",
          Vector("the results are missing or are not a list of rows")
        )
      )
    else Right(results.asList.asScala.toVector)

  /** A stored property value as a [[PropValue]]. A number whose text has no fraction or exponent is
    * a whole number (`Long`); otherwise a double. A null, list or map is not a model value.
    */
  def propValue(d: Document): Option[PropValue] =
    if d == null then None
    else if d.isString then Some(PropValue.Text(d.asString))
    else if d.isBoolean then Some(PropValue.Flag(d.asBoolean))
    else if d.isNumber then
      val n = d.asNumber
      val text = n.stringValue
      val fractional = text.exists(c => c == '.' || c == 'e' || c == 'E') ||
        text.contains("Infinity") || text.contains("NaN")
      if fractional then Some(PropValue.Real(n.doubleValue))
      else scala.util.Try(n.bigDecimalValue.longValueExact).toOption.map(PropValue.Whole(_))
    else None

  // ---- bulk loader

  def startLoaderRequest(
      req: BulkLoadRequest,
      roleArn: String,
      region: String
  ): StartLoaderJobRequest =
    StartLoaderJobRequest
      .builder()
      .source(req.source)
      .format(req.format)
      .iamRoleArn(roleArn)
      .s3BucketRegion(region)
      .mode(req.mode)
      .parallelism(req.parallelism)
      .failOnError(java.lang.Boolean.valueOf(req.failOnError))
      .updateSingleCardinalityProperties(
        java.lang.Boolean.valueOf(req.updateSingleCardinalityProperties)
      )
      .userProvidedEdgeIds(java.lang.Boolean.valueOf(req.userProvidedEdgeIds))
      .queueRequest(java.lang.Boolean.valueOf(req.queueRequest))
      .build()

  def statusRequest(loadId: String): GetLoaderJobStatusRequest =
    GetLoaderJobStatusRequest
      .builder()
      .loadId(loadId)
      .details(java.lang.Boolean.FALSE)
      .errors(java.lang.Boolean.FALSE)
      .build()

  /** What a loader job's status means for the caller. */
  enum LoadState:
    case Running, Done
    case Retry(status: String)
    case Failed(status: String, denied: Boolean)

  private val Running = Set("LOAD_NOT_STARTED", "LOAD_IN_PROGRESS", "LOAD_IN_QUEUE")
  private val RetryStatuses =
    Set("LOAD_DATA_DEADLOCK", "LOAD_COMMITTED_W_WRITE_CONFLICTS", "LOAD_S3_READ_ERROR")
  private val DeniedStatuses = Set("LOAD_S3_ACCESS_DENIED_ERROR")

  /** `payload.overallStatus.status` of a Get-Status response. Absent or not a string is refused. */
  def statusOf(payload: Document): Either[StorageError, String] =
    val s =
      for
        p <- Option(payload).filter(_.isMap)
        o <- Option(p.asMap.get("overallStatus")).filter(_.isMap)
        st <- Option(o.asMap.get("status")).filter(_.isString)
      yield st.asString
    s.toRight(
      StorageError.Invalid(
        "neptune loader status",
        Vector("payload.overallStatus.status is missing or not a string")
      )
    )

  def classify(status: String): LoadState =
    if status == "LOAD_COMPLETED" then LoadState.Done
    else if Running.contains(status) then LoadState.Running
    else if RetryStatuses.contains(status) then LoadState.Retry(status)
    else LoadState.Failed(status, DeniedStatuses.contains(status))

  def shown(s: String): String = ObjectStoreRules.show(s.take(64))
