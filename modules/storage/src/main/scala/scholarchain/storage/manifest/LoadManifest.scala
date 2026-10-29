package scholarchain.storage.manifest

import scala.collection.mutable.ArrayBuffer
import scala.util.control.NonFatal

import scholarchain.core.ids.{ContentHash, RunId}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{KeyLayout, KeySegments, ObjectStore, ObjectStoreRules, S3Location}

/** What the storage loaders know about the Spark load manifests (`spark-load-manifest-v3`). The
  * storage module cannot depend on the Spark module, so the contract is restated here. The storage
  * unit tests pin this reader only against a hand-written fixture (`Fixtures.s3ManifestJson`) that
  * was copied from Spark's `LoadManifests.of` by reading, not against Spark's real output. The
  * cross-module pin is `SparkStorageLoadContractSpec` (test-engineer, in the top-level tests tree,
  * `tests/contracts/scholarchain/tests/contracts/`): it feeds Spark's real `s3.json` and the real
  * run files into this reader and into `S3RunLoader`.
  */
object LoadManifests:
  /** v3 (D-27 item 2): `neptune.json` lists `edges/coauthor_support` (role `evidence`) and
    * `runFiles`. A v2 manifest is refused by all three readers (S3, DynamoDB, Neptune).
    */
  val Version: String = "spark-load-manifest-v3"
  val Complete: String = "COMPLETE"
  val S3Target: String = "s3"
  val DynamoTarget: String = "dynamodb"

  /** The completion marker's file name. It is pinned here (Spark `SparkAnalytics.scala:48`,
    * `CompletionMarker = "_RUN_SUCCESS"`): a manifest that names another marker is refused, and the
    * marker gate always looks for exactly this name, never for a name the manifest supplies (D-12
    * m2).
    */
  val CompletionMarker: String = "_RUN_SUCCESS"

  /** The run-scope sentence every manifest's `runScopeRule` must contain, verbatim (D-05, m3). */
  val RunScopeSentence: String =
    "runScope is never part of any stable entity, edge, chunk or summary ID or key; it IS part " +
      "of the run ID (via configDigest), and therefore of run-scoped keys such as DynamoDB " +
      "{runId} and output/checkpoint paths."

  /** Path of the S3 load manifest below a run's output root. */
  val S3ManifestPath: String = "load-manifests/s3.json"

  /** Path of the DynamoDB load manifest below a run's output root. */
  val DynamoManifestPath: String = "load-manifests/dynamodb.json"

  /** Upper bound for reading a manifest (a manifest lists tens of tables; this is a sanity cap). */
  val MaxManifestBytes: Long = 4L * 1024 * 1024

/** One exported table as the manifest lists it (Spark `TableEntry.toJson`). Tables stay where Spark
  * wrote them; the S3 loader records pointers to them and never copies Parquet through the port.
  */
final case class ManifestTable(
    name: String,
    path: String,
    rowCount: Long,
    partitionColumns: Vector[String],
    schemaVersion: String,
    role: String,
    label: Option[String],
    idColumn: Option[String],
    fromColumn: Option[String],
    toColumn: Option[String]
)

/** The fields every load manifest carries. */
final case class LoadManifestHeader(
    manifestVersion: String,
    target: String,
    runId: String,
    outputRoot: String,
    runScope: RunScope,
    runScopeRule: String,
    runStatus: String,
    loadable: Boolean,
    completionMarker: String,
    requiresCompletionMarker: Boolean,
    loadRule: String,
    tables: Vector[ManifestTable]
)

/** `load-manifests/s3.json`: the common fields plus the two run files to register. */
final case class S3LoadManifest(
    header: LoadManifestHeader,
    runManifestPath: String,
    runMetricsPath: String
)

/** The run-record item of `load-manifests/dynamodb.json` (Spark `RunReport`): its key, the
  * attributes Spark declares, and the condition Spark requires for the write. Every field is
  * validated by [[LoadManifestReader.parseDynamo]]; none is defaulted.
  */
final case class DynamoRunRecordDecl(
    role: String,
    keyRunId: String,
    stage: String,
    status: String,
    runScope: RunScope,
    codeVersion: String,
    configDigest: String,
    graphPolicyVersion: String,
    attempt: Long,
    invariantFailures: Long,
    runManifest: String,
    runMetrics: String,
    condition: String
)

/** `load-manifests/dynamodb.json`: the common fields (without `tables`) plus the run-record item.
  */
final case class DynamoLoadManifest(header: LoadManifestHeader, runRecord: DynamoRunRecordDecl)

/** Collects every problem of one JSON object instead of stopping at the first. Used by the manifest
  * readers; a missing key, a null where a value is required, and a wrong JSON type are all
  * problems.
  */
private[storage] final class JsonFields(json: ujson.Obj, path: String):
  val problems: ArrayBuffer[String] = ArrayBuffer.empty

  private def p(name: String): String = s"$path.$name"
  def pathOf(name: String): String = p(name)
  private def bad(name: String, why: String): Unit = problems += s"${p(name)}: $why"

  private def raw(name: String): Option[ujson.Value] =
    json.value.get(name) match
      case None =>
        bad(name, "is missing")
        None
      case other => other

  def str(name: String): String = raw(name) match
    case Some(ujson.Str(s)) if s.trim.nonEmpty => s
    case Some(ujson.Str(_)) => bad(name, "is blank"); ""
    case Some(_) => bad(name, "must be a string"); ""
    case None => ""

  /** Present as a string or JSON null; a missing key is still a problem. */
  def optStr(name: String): Option[String] = raw(name) match
    case Some(ujson.Str(s)) if s.trim.nonEmpty => Some(s)
    case Some(ujson.Str(_)) => bad(name, "is blank"); None
    case Some(ujson.Null) => None
    case Some(_) => bad(name, "must be a string or null"); None
    case None => None

  def bool(name: String): Boolean = raw(name) match
    case Some(ujson.Bool(b)) => b
    case Some(_) => bad(name, "must be a boolean"); false
    case None => false

  def nonNegativeLong(name: String): Long = raw(name) match
    case Some(ujson.Num(d)) if d >= 0 && d == math.rint(d) && d < 9.0e15 => d.toLong
    case Some(_) => bad(name, "must be a non-negative whole number"); 0L
    case None => 0L

  /** A non-negative whole number or JSON null; a missing key is still a problem. */
  def optNonNegativeLong(name: String): Option[Long] = raw(name) match
    case Some(ujson.Num(d)) if d >= 0 && d == math.rint(d) && d < 9.0e15 => Some(d.toLong)
    case Some(ujson.Null) => None
    case Some(_) => bad(name, "must be a non-negative whole number or null"); None
    case None => None

  private def isInt(d: Double): Boolean =
    d == math.rint(d) && d >= Int.MinValue.toDouble && d <= Int.MaxValue.toDouble

  /** A whole number that fits an Int, or a problem. */
  def wholeInt(name: String): Int = raw(name) match
    case Some(ujson.Num(d)) if isInt(d) => d.toInt
    case Some(_) => bad(name, "must be a whole number"); 0
    case None => 0

  /** A whole number that fits an Int or JSON null; a missing key is still a problem. */
  def optWholeInt(name: String): Option[Int] = raw(name) match
    case Some(ujson.Num(d)) if isInt(d) => Some(d.toInt)
    case Some(ujson.Null) => None
    case Some(_) => bad(name, "must be a whole number or null"); None
    case None => None

  /** A finite number, or a problem (JSON has no NaN or infinity, but a reader may yield one). */
  def finiteDouble(name: String): Double = raw(name) match
    case Some(ujson.Num(d)) if !d.isNaN && !d.isInfinite => d
    case Some(_) => bad(name, "must be a finite number"); 0.0
    case None => 0.0

  def strings(name: String): Vector[String] = raw(name) match
    case Some(ujson.Arr(xs)) =>
      xs.toVector.flatMap {
        case ujson.Str(s) if s.trim.nonEmpty => Some(s)
        case _ => bad(name, "must contain only non-blank strings"); None
      }
    case Some(_) => bad(name, "must be an array"); Vector.empty
    case None => Vector.empty

  def objects(name: String): Vector[ujson.Obj] = raw(name) match
    case Some(ujson.Arr(xs)) =>
      xs.toVector.flatMap {
        case o: ujson.Obj => Some(o)
        case _ => bad(name, "must contain only objects"); None
      }
    case Some(_) => bad(name, "must be an array"); Vector.empty
    case None => Vector.empty

  def obj(name: String): Option[ujson.Obj] = raw(name) match
    case Some(o: ujson.Obj) => Some(o)
    case Some(_) => bad(name, "must be an object"); None
    case None => None

  /** Unknown keys are drift from the contract; none is silently dropped. */
  def noOtherKeys(allowed: Set[String]): Unit =
    json.value.keys.toVector.filterNot(allowed.contains).sorted.foreach(k =>
      problems += s"${p(ObjectStoreRules.show(k))}: unknown field"
    )

/** Reader and validator of the load manifests (the shared fields, and `s3.json`). */
object LoadManifestReader:
  private val CommonKeys: Set[String] = Set(
    "manifestVersion",
    "target",
    "runId",
    "outputRoot",
    "tables",
    "runScope",
    "runScopeRule",
    "runStatus",
    "loadable",
    "completionMarker",
    "requiresCompletionMarker",
    "loadRule"
  )
  private val TableKeys: Set[String] = Set(
    "name",
    "path",
    "format",
    "rowCount",
    "partitionColumns",
    "schemaVersion",
    "role",
    "label",
    "idColumn",
    "fromColumn",
    "toColumn"
  )

  private[storage] def parseObject(text: String, what: String): Either[StorageError, ujson.Obj] =
    parseJson(text, what)

  private def parseJson(text: String, what: String): Either[StorageError, ujson.Obj] =
    try
      ujson.read(text) match
        case o: ujson.Obj => Right(o)
        case _ => Left(StorageError.Invalid(what, Vector("must be a JSON object")))
    catch
      case NonFatal(e) =>
        Left(
          StorageError.Invalid(
            what,
            Vector(ObjectStoreRules.show(Option(e.getMessage).getOrElse("not valid JSON")))
          )
        )

  /** Parses the shared fields of a manifest object. `expectedTarget` and `extraKeys` come from the
    * concrete manifest. Returns the problems found in this object; the caller adds its own.
    */
  private[storage] def readHeader(
      f: JsonFields,
      expectedTarget: String,
      tablesRequired: Boolean = true
  ): LoadManifestHeader =
    val version = f.str("manifestVersion")
    val target = f.str("target")
    val runId = f.str("runId")
    val outputRoot = f.str("outputRoot")
    val scopeText = f.str("runScope")
    val rule = f.str("runScopeRule")
    val status = f.str("runStatus")
    val loadable = f.bool("loadable")
    val marker = f.str("completionMarker")
    val requires = f.bool("requiresCompletionMarker")
    val loadRule = f.str("loadRule")
    val tables =
      if !tablesRequired then Vector.empty
      else
        f.objects("tables").zipWithIndex.map { (t, i) =>
          readTable(t, s"${f.pathOf("tables")}[$i]", f)
        }

    if version.nonEmpty && version != LoadManifests.Version then
      f.problems += s"$$.manifestVersion: ${ObjectStoreRules.show(version)} is not ${LoadManifests.Version}"
    if target.nonEmpty && target != expectedTarget then
      f.problems += s"$$.target: ${ObjectStoreRules.show(target)} is not $expectedTarget"
    if runId.nonEmpty && !RunId.isValid(runId) then
      f.problems += s"$$.runId: malformed run ID ${ObjectStoreRules.show(runId)}"
    val scope =
      if scopeText.isEmpty then RunScope.Bounded
      else
        RunScope.parse(scopeText) match
          case Right(s) => s
          case Left(_) =>
            f.problems += s"$$.runScope: must be exactly one of " +
              s"${RunScope.values.map(_.wire).mkString(", ")}, got ${ObjectStoreRules.show(scopeText)}"
            RunScope.Bounded
    if rule.nonEmpty && !rule.contains(LoadManifests.RunScopeSentence) then
      f.problems += "$.runScopeRule: does not contain the required run-scope sentence"
    if marker.nonEmpty && marker != LoadManifests.CompletionMarker then
      f.problems +=
        s"$$.completionMarker: ${ObjectStoreRules.show(marker)} is not ${LoadManifests.CompletionMarker}"
    if outputRoot.nonEmpty then
      S3Location.parse(outputRoot).left.foreach(e => f.problems += s"$$.outputRoot: ${e.message}")
    if !requires then
      f.problems += "$.requiresCompletionMarker: a manifest may not waive the completion marker"
    if status.nonEmpty && loadable != (status == LoadManifests.Complete) then
      f.problems += s"$$.loadable: $loadable is inconsistent with runStatus ${ObjectStoreRules.show(status)}"

    LoadManifestHeader(
      version,
      target,
      runId,
      outputRoot,
      scope,
      rule,
      status,
      loadable,
      marker,
      requires,
      loadRule,
      tables
    )

  private def readTable(t: ujson.Obj, path: String, parent: JsonFields): ManifestTable =
    val f = new JsonFields(t, path)
    val name = f.str("name")
    val tablePath = f.str("path")
    val format = f.str("format")
    val rows = f.nonNegativeLong("rowCount")
    val parts = f.strings("partitionColumns")
    val schema = f.str("schemaVersion")
    val role = f.str("role")
    val label = f.optStr("label")
    val id = f.optStr("idColumn")
    val from = f.optStr("fromColumn")
    val to = f.optStr("toColumn")
    f.noOtherKeys(TableKeys)
    if tablePath.nonEmpty then
      KeySegments.relative(tablePath).left.foreach(e => f.problems += s"$path.path: ${e.message}")
    if format.nonEmpty && format != "parquet" then
      f.problems += s"$path.format: ${ObjectStoreRules.show(format)} is not parquet"
    parent.problems ++= f.problems
    ManifestTable(name, tablePath, rows, parts, schema, role, label, id, from, to)

  /** Reads the `runFiles` object (`runManifest`, `runMetrics`) of a load manifest: both present,
    * non-blank strings, no other key, each a safe relative path. A missing object or entry is a
    * problem on `f`. Returns the two paths when the object is present (a missing entry is `""`).
    */
  private[storage] def readRunFiles(f: JsonFields): Option[(String, String)] =
    f.obj("runFiles").map { fo =>
      val ff = new JsonFields(fo, "$.runFiles")
      val a = ff.str("runManifest")
      val b = ff.str("runMetrics")
      ff.noOtherKeys(Set("runManifest", "runMetrics"))
      Vector(a, b).filter(_.nonEmpty).foreach(pth =>
        KeySegments.relative(pth).left.foreach(e => ff.problems += s"$$.runFiles: ${e.message}")
      )
      f.problems ++= ff.problems
      (a, b)
    }

  /** Parses `load-manifests/s3.json`. Every problem is reported, none is defaulted. */
  def parseS3(text: String): Either[StorageError, S3LoadManifest] =
    parseJson(text, "load-manifests/s3.json").flatMap { o =>
      val f = new JsonFields(o, "$")
      val header = readHeader(f, LoadManifests.S3Target)
      val (rm, rt) = readRunFiles(f).getOrElse(("", ""))
      f.noOtherKeys(CommonKeys + "runFiles")
      if f.problems.isEmpty then Right(S3LoadManifest(header, rm, rt))
      else Left(StorageError.Invalid("load-manifests/s3.json", f.problems.toVector))
    }

/** Reader of `load-manifests/dynamodb.json`, kept next to the shared reader above. */
object DynamoManifestReader:
  private val Keys: Set[String] = Set(
    "manifestVersion",
    "target",
    "runId",
    "outputRoot",
    "items",
    "runScope",
    "runScopeRule",
    "runStatus",
    "loadable",
    "completionMarker",
    "requiresCompletionMarker",
    "loadRule"
  )
  private val ItemKeys: Set[String] = Set("role", "key", "attributes", "condition")
  private val AttributeKeys: Set[String] = Set(
    "stage",
    "status",
    "runScope",
    "codeVersion",
    "configDigest",
    "graphPolicyVersion",
    "attempt",
    "invariantFailures",
    "runManifest",
    "runMetrics"
  )

  val RunRecordRole: String = "run-record"

  /** The only condition text the reader accepts for the run record (Spark `RunReport`). */
  val RunRecordCondition: String = "attribute_not_exists(runId)"

  private def show(s: String): String = ObjectStoreRules.show(s)

  /** Parses `load-manifests/dynamodb.json`. The manifest has `items` where the others have
    * `tables`, so a `tables` key is an unknown field. It must hold exactly one item, the
    * `run-record`, whose key is `{runId}` with this manifest's run ID, whose attributes are exactly
    * the ten Spark declares, and whose condition is exactly `attribute_not_exists(runId)`. Every
    * problem is reported, none is defaulted.
    */
  def parse(text: String): Either[StorageError, DynamoLoadManifest] =
    LoadManifestReader.parseObject(text, LoadManifests.DynamoManifestPath).flatMap { o =>
      val f = new JsonFields(o, "$")
      val header =
        LoadManifestReader.readHeader(f, LoadManifests.DynamoTarget, tablesRequired = false)
      val items = f.objects("items")
      if items.size != 1 then
        f.problems += s"$$.items: must hold exactly one item (the run record), found ${items.size}"
      val decl = items.headOption.map(readRunRecord(_, header, f))
      f.noOtherKeys(Keys)
      (decl, f.problems.isEmpty) match
        case (Some(d), true) => Right(DynamoLoadManifest(header, d))
        case _ => Left(StorageError.Invalid(LoadManifests.DynamoManifestPath, f.problems.toVector))
    }

  private def readRunRecord(
      item: ujson.Obj,
      header: LoadManifestHeader,
      parent: JsonFields
  ): DynamoRunRecordDecl =
    val path = "$.items[0]"
    val f = new JsonFields(item, path)
    val role = f.str("role")
    val condition = f.str("condition")
    val keyRunId = f.obj("key").map { k =>
      val kf = new JsonFields(k, s"$path.key")
      val id = kf.str("runId")
      kf.noOtherKeys(Set("runId"))
      f.problems ++= kf.problems
      id
    }.getOrElse("")
    val attrs = f.obj("attributes").map(new JsonFields(_, s"$path.attributes"))
    val a = attrs.getOrElse(new JsonFields(ujson.Obj(), s"$path.attributes"))
    val present = attrs.isDefined
    val stage = if present then a.str("stage") else ""
    val status = if present then a.str("status") else ""
    val scopeText = if present then a.str("runScope") else ""
    val code = if present then a.str("codeVersion") else ""
    val digest = if present then a.str("configDigest") else ""
    val policy = if present then a.str("graphPolicyVersion") else ""
    val attempt = if present then a.nonNegativeLong("attempt") else 0L
    val invariants = if present then a.nonNegativeLong("invariantFailures") else 0L
    val rm = if present then a.str("runManifest") else ""
    val mt = if present then a.str("runMetrics") else ""
    if present then a.noOtherKeys(AttributeKeys)
    f.problems ++= a.problems
    f.noOtherKeys(ItemKeys)

    if role.nonEmpty && role != RunRecordRole then
      f.problems += s"$path.role: ${show(role)} is not $RunRecordRole"
    if keyRunId.nonEmpty && header.runId.nonEmpty && keyRunId != header.runId then
      f.problems += s"$path.key.runId: ${show(keyRunId)} is not the manifest runId"
    if condition.nonEmpty && condition != RunRecordCondition then
      f.problems += s"$path.condition: ${show(condition)} is not $RunRecordCondition"
    if status.nonEmpty && status != header.runStatus then
      f.problems += s"$path.attributes.status: ${show(status)} is not the manifest runStatus"
    val scope =
      if scopeText.isEmpty then header.runScope
      else
        RunScope.parse(scopeText) match
          case Right(s) =>
            if s != header.runScope then
              f.problems += s"$path.attributes.runScope: ${show(scopeText)} is not the manifest runScope"
            s
          case Left(_) =>
            f.problems += s"$path.attributes.runScope: must be exactly one of " +
              s"${RunScope.values.map(_.wire).mkString(", ")}, got ${show(scopeText)}"
            header.runScope
    if digest.nonEmpty && !ContentHash.isValid(digest) then
      f.problems += s"$path.attributes.configDigest: not a sha256 content hash"
    Vector("runManifest" -> rm, "runMetrics" -> mt).foreach { (n, v) =>
      if v.nonEmpty then
        KeySegments.relative(v).left.foreach(e =>
          f.problems += s"$path.attributes.$n: ${e.message}"
        )
    }
    parent.problems ++= f.problems
    DynamoRunRecordDecl(
      role,
      keyRunId,
      stage,
      status,
      scope,
      code,
      digest,
      policy,
      attempt,
      invariants,
      rm,
      mt,
      condition
    )

/** The gate every loader applies before it writes anything (Phase 6 review m4, D-05). */
object LoadGate:
  /** Status gate: `runStatus` must be COMPLETE and `loadable` true. */
  def checkStatus(h: LoadManifestHeader): Either[StorageError, Unit] =
    if h.runStatus != LoadManifests.Complete then
      Left(StorageError.NotLoadable(s"runStatus is ${ObjectStoreRules.show(h.runStatus)}"))
    else if !h.loadable then Left(StorageError.NotLoadable("loadable is false"))
    else Right(())

  /** Scope gate: the manifest's `runScope` must equal the scope this loader is deployed for. */
  def checkScope(h: LoadManifestHeader, layout: KeyLayout): Either[StorageError, Unit] =
    checkScope(h, layout.runScope)

  /** The same gate for a loader that has a run scope but no S3 key layout (DynamoDB). */
  def checkScope(h: LoadManifestHeader, runScope: RunScope): Either[StorageError, Unit] =
    if h.runScope == runScope then Right(())
    else
      Left(
        StorageError.ScopeMismatch(
          s"run ${h.runId}",
          runScope.wire,
          h.runScope.wire
        )
      )

  /** Location gate: the manifest must sit in the output root it names, and that root must be
    * Spark's run directory for the run ID (`run=<run ID with ':' as '_'>`). A copied or edited
    * manifest is refused. (The S3 and DynamoDB loaders carry private copies of this check; sharing
    * them is the S2a gap-2 cleanup, left for later so those loaders stay untouched.)
    */
  def checkLocation(root: S3Location, h: LoadManifestHeader): Either[StorageError, Unit] =
    for
      named <- S3Location.parse(h.outputRoot)
      _ <- Either.cond(
        named == root,
        (),
        StorageError.IntegrityFailure(
          s"manifest names outputRoot ${named.uri} but was read from ${root.uri}"
        )
      )
      expectedDir = "run=" + KeySegments.idSegment(h.runId)
      _ <- Either.cond(
        root.prefix.split("/").lastOption.contains(expectedDir),
        (),
        StorageError.IntegrityFailure(
          s"outputRoot ${root.uri} does not end in the run directory '$expectedDir'"
        )
      )
    yield ()

  /** Marker gate: `_RUN_SUCCESS` ([[LoadManifests.CompletionMarker]]) must exist in `outputRoot` of
    * the source store. The name is the pinned constant; the manifest's own `completionMarker` is
    * never used to choose which object to look for (D-12 m2).
    */
  def checkMarker(h: LoadManifestHeader, source: ObjectStore): Either[StorageError, Unit] =
    for
      root <- S3Location.parse(h.outputRoot)
      ref <- root.child(LoadManifests.CompletionMarker)
      found <- source.head(ref)
      _ <- found.toRight[StorageError](
        StorageError.NotLoadable(s"completion marker ${ref.uri} does not exist")
      )
    yield ()

  /** Status, then scope, then marker. Stops at the first refusal. */
  def admit(
      h: LoadManifestHeader,
      layout: KeyLayout,
      source: ObjectStore
  ): Either[StorageError, Unit] = admit(h, layout.runScope, source)

  /** Status, then scope, then marker, for a loader whose scope is a plain [[RunScope]]. */
  def admit(
      h: LoadManifestHeader,
      runScope: RunScope,
      source: ObjectStore
  ): Either[StorageError, Unit] =
    for
      _ <- checkStatus(h)
      _ <- checkScope(h, runScope)
      _ <- checkMarker(h, source)
    yield ()
