package scholarchain.storage.dynamodb

import scholarchain.core.config.{DeploymentEnvironment, StoreSettings}
import scholarchain.core.ids.{ContentHash, RunId, SnapshotLabel}
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{KeySegments, ObjectStoreRules}

/** Where the DynamoDB tables of one deployment live. A table name is
  * `<prefix>-<env>-<scope>-<logical name>` ([[TableNames]]): the prefix comes from core
  * configuration (`stores.dynamodb_table_prefix`), the environment and the run scope from the
  * loader's deployment. Bounded and full runs therefore use different tables (D-05), and each table
  * also records its own scope inside ([[LedgerScope]]), so a misconfigured prefix is caught too.
  *
  * Use [[LedgerLayout.checked]] or [[LedgerLayout.from]] to build a layout: they validate every
  * composed table name against the DynamoDB naming rules before any store call (D-18 item 3). The
  * constructor stays open for tests; each table accessor re-validates its own name.
  */
final class LedgerLayout(
    val tablePrefix: String,
    val environment: DeploymentEnvironment,
    val runScope: RunScope
):
  private def table(logical: String, schema: KeySchema): Either[StorageError, TableDef] =
    TableNames.of(tablePrefix, environment, runScope, logical).map(TableDef(_, schema))

  def runLedgerTable: Either[StorageError, TableDef] =
    table(RunLedger.LogicalName, RunLedger.Schema)

  def entityLinkCacheTable: Either[StorageError, TableDef] =
    table(EntityLinkCache.LogicalName, EntityLinkCache.Schema)

  def artifactRegistryTable: Either[StorageError, TableDef] =
    table(ArtifactRegistry.LogicalName, ArtifactRegistry.Schema)

  def querySessionTable: Either[StorageError, TableDef] =
    table(QuerySessions.LogicalName, QuerySessions.Schema)

  def evidenceBundleTable: Either[StorageError, TableDef] =
    table(EvidenceBundles.LogicalName, EvidenceBundles.Schema)

  /** Every table of this deployment, or the first invalid name. */
  def allTables: Either[StorageError, Vector[TableDef]] =
    for
      a <- runLedgerTable
      b <- entityLinkCacheTable
      c <- artifactRegistryTable
      d <- querySessionTable
      e <- evidenceBundleTable
    yield Vector(a, b, c, d, e)

object LedgerLayout:
  /** Builds a layout and validates every composed table name (3 to 255 characters from
    * `[a-zA-Z0-9_.-]`, non-empty prefix). A bad prefix is refused here, before any store call.
    */
  def checked(
      prefix: String,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): Either[StorageError, LedgerLayout] =
    val l = new LedgerLayout(prefix, environment, runScope)
    l.allTables.map(_ => l)

  def from(
      stores: StoreSettings,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): Either[StorageError, LedgerLayout] =
    checked(stores.dynamodbTablePrefix, environment, runScope)

/** The RunLedger table: one item per loaded run, plus one scope item per table.
  *
  * Keys, and why:
  *   - partition key `runId` (S). Spark's `dynamodb.json` declares the run record's key as
  *     `{runId}` and its condition as `attribute_not_exists(runId)`, so the partition key attribute
  *     is named `runId`. A run is looked up by its run ID, so every access is a single-partition
  *     read and no scan is ever needed.
  *   - sort key `sk` (S). The run record is `sk = "run-record"`. The sort key leaves room for more
  *     items about the same run (audit entries, per-attempt state) in the same partition, read with
  *     one Query, without a second table. [[DynamoRunLoader]] writes only the run record and the
  *     scope item. The graph load status (`sk = "load#neptune"`, D-33 item 1) is the second item
  *     kind of a run's partition; [[DynamoGraphLoadLedger]] writes it, and it changes neither the
  *     run record, nor the key schema, nor the scope item.
  *   - the scope item is `runId = "scholarchain-target"`, `sk = "scope"`. The partition value is
  *     not a valid run ID ([[RunId.isValid]]), so it cannot collide with a run.
  *
  * No global or local secondary index: every access pattern is by run ID. There is no TTL: a run
  * record is the audit trail of a load and is not disposable (law 6).
  */
object RunLedger:
  val LogicalName: String = "run-ledger"
  val PartitionKey: String = "runId"
  val SortKey: String = "sk"
  val Schema: KeySchema = KeySchema(PartitionKey, Some(SortKey))

  val RunRecordSort: String = "run-record"
  val ScopeSort: String = "scope"
  val TargetPartition: String = "scholarchain-target"

  /** Spark's declared condition text (`dynamodb.json`, item `condition`). The manifest reader
    * accepts exactly this string and the loader implements it as
    * `Condition.AttributeNotExists(runId)`.
    */
  val SparkRunRecordCondition: String = "attribute_not_exists(runId)"

  def key(runId: String): ItemKey = ItemKey(runId, Some(RunRecordSort))

  /** The run record of `runId`, or `None`. A malformed stored item is an error, never skipped. */
  def get(
      store: DynamoStore,
      layout: LedgerLayout,
      runId: String
  ): Either[StorageError, Option[RunRecord]] =
    for
      table <- layout.runLedgerTable
      _ <- Either.cond(
        RunId.isValid(runId),
        (),
        StorageError.InvalidArgument(s"malformed run ID ${ObjectStoreRules.show(runId)}")
      )
      found <- store.get(table, key(runId))
      record <- found match
        case None => Right(None)
        case Some(item) => RunRecord.fromItem(item).map(Some(_))
    yield record

/** The run record as a typed value. `toItem` and `fromItem` are inverse; `fromItem` accepts exactly
  * the attributes `toItem` writes, so an item with a missing, extra or mistyped attribute is
  * refused.
  *
  * The record holds no timestamp: loading the same run twice produces the same item, so a reload is
  * a no-op. Provenance carried: the run ID, the run's snapshot label (a plain [[SnapshotLabel]],
  * provenance only, never a key), the code version and config digest that produced the run, the
  * graph policy version, where the load manifest was read from and the `sha256` of its exact bytes,
  * and the `sha256` of both run files.
  *
  * @param attempt
  *   the run manifest's attempt number
  * @param invariantFailures
  *   always 0 for a loadable run; kept because Spark declares it
  */
final case class RunRecord(
    runId: String,
    stage: String,
    status: String,
    runScope: RunScope,
    environment: DeploymentEnvironment,
    codeVersion: String,
    configDigest: String,
    graphPolicyVersion: String,
    attempt: Long,
    invariantFailures: Long,
    snapshot: String,
    outputRoot: String,
    runManifest: String,
    runMetrics: String,
    runManifestHash: String,
    runMetricsHash: String,
    loadManifestUri: String,
    loadManifestHash: String
):
  def toItem: DynamoItem =
    import AttrValue.S
    DynamoItem(
      Map(
        RunLedger.PartitionKey -> S(runId),
        RunLedger.SortKey -> S(RunLedger.RunRecordSort),
        "recordVersion" -> S(RunRecord.Version),
        "stage" -> S(stage),
        "status" -> S(status),
        "runScope" -> S(runScope.wire),
        "environment" -> S(environment.wire),
        "codeVersion" -> S(codeVersion),
        "configDigest" -> S(configDigest),
        "graphPolicyVersion" -> S(graphPolicyVersion),
        "attempt" -> AttrValue.n(attempt),
        "invariantFailures" -> AttrValue.n(invariantFailures),
        "snapshot" -> S(snapshot),
        "outputRoot" -> S(outputRoot),
        "runManifest" -> S(runManifest),
        "runMetrics" -> S(runMetrics),
        "runManifestHash" -> S(runManifestHash),
        "runMetricsHash" -> S(runMetricsHash),
        "loadManifestUri" -> S(loadManifestUri),
        "loadManifestHash" -> S(loadManifestHash)
      )
    )

object RunRecord:
  val Version: String = "dynamodb-run-record-v1"

  private val Names: Set[String] = Set(
    RunLedger.PartitionKey,
    RunLedger.SortKey,
    "recordVersion",
    "stage",
    "status",
    "runScope",
    "environment",
    "codeVersion",
    "configDigest",
    "graphPolicyVersion",
    "attempt",
    "invariantFailures",
    "snapshot",
    "outputRoot",
    "runManifest",
    "runMetrics",
    "runManifestHash",
    "runMetricsHash",
    "loadManifestUri",
    "loadManifestHash"
  )

  def fromItem(item: DynamoItem): Either[StorageError, RunRecord] =
    val problems = Vector.newBuilder[String]
    def show(s: String) = ObjectStoreRules.show(s)
    def text(name: String): String = item.attributes.get(name) match
      case Some(AttrValue.S(s)) if s.trim.nonEmpty => s
      case Some(AttrValue.S(_)) => problems += s"$name: is blank"; ""
      case Some(_) => problems += s"$name: must be a string"; ""
      case None => problems += s"$name: is missing"; ""
    def whole(name: String): Long = item.attributes.get(name) match
      case Some(AttrValue.N(d)) if d.isWhole && d >= 0 && d.isValidLong => d.toLong
      case Some(_) => problems += s"$name: must be a non-negative whole number"; 0L
      case None => problems += s"$name: is missing"; 0L

    item.attributes.keys.toVector.filterNot(Names.contains).sorted.foreach(k =>
      problems += s"${show(k)}: unknown attribute"
    )
    val runId = text(RunLedger.PartitionKey)
    val sk = text(RunLedger.SortKey)
    val version = text("recordVersion")
    val stage = text("stage")
    val status = text("status")
    val scopeText = text("runScope")
    val envText = text("environment")
    val code = text("codeVersion")
    val digest = text("configDigest")
    val policy = text("graphPolicyVersion")
    val attempt = whole("attempt")
    val invariants = whole("invariantFailures")
    val snapshot = text("snapshot")
    val outputRoot = text("outputRoot")
    val rm = text("runManifest")
    val mt = text("runMetrics")
    val rmHash = text("runManifestHash")
    val mtHash = text("runMetricsHash")
    val lmUri = text("loadManifestUri")
    val lmHash = text("loadManifestHash")

    if sk.nonEmpty && sk != RunLedger.RunRecordSort then
      problems += s"sk: ${show(sk)} is not ${RunLedger.RunRecordSort}"
    if version.nonEmpty && version != Version then
      problems += s"recordVersion: ${show(version)} is not $Version"
    if runId.nonEmpty && !RunId.isValid(runId) then problems += s"runId: malformed ${show(runId)}"
    if snapshot.nonEmpty then
      SnapshotLabel.parse(snapshot).left.foreach(m => problems += s"snapshot: $m")
    Vector(
      "configDigest" -> digest,
      "runManifestHash" -> rmHash,
      "runMetricsHash" -> mtHash,
      "loadManifestHash" -> lmHash
    ).foreach { (n, v) =>
      if v.nonEmpty && !ContentHash.isValid(v) then problems += s"$n: not a sha256 content hash"
    }
    Vector("runManifest" -> rm, "runMetrics" -> mt).foreach { (n, v) =>
      if v.nonEmpty then KeySegments.relative(v).left.foreach(e => problems += s"$n: ${e.message}")
    }
    val scope = RunScope.parse(scopeText) match
      case Right(s) => s
      case Left(_) =>
        if scopeText.nonEmpty then
          problems += s"runScope: ${show(scopeText)} is not bounded or full"
        RunScope.Bounded
    val env = DeploymentEnvironment.values.find(_.wire == envText) match
      case Some(e) => e
      case None =>
        if envText.nonEmpty then
          problems += s"environment: ${show(envText)} is not " +
            DeploymentEnvironment.values.map(_.wire).mkString(" or ")
        DeploymentEnvironment.Dev

    val found = problems.result()
    if found.nonEmpty then Left(StorageError.Invalid("dynamodb run record", found))
    else
      Right(
        RunRecord(
          runId,
          stage,
          status,
          scope,
          env,
          code,
          digest,
          policy,
          attempt,
          invariants,
          snapshot,
          outputRoot,
          rm,
          mt,
          rmHash,
          mtHash,
          lmUri,
          lmHash
        )
      )

/** How a DynamoDB load target records its run scope (human decision D-05).
  *
  * A load target is one RunLedger table in one environment. It records `(environment, runScope)` in
  * one scope item (`runId = "scholarchain-target"`, `sk = "scope"`), written once with
  * `attribute_not_exists(runId)` and never replaced. Every load calls [[verifyOrClaim]] before it
  * writes the run record: a run whose environment or scope differs from the scope item is refused
  * with no write. The table name already carries environment and scope ([[TableNames]]); the scope
  * item is the second, independent line of defence.
  */
object LedgerScope:
  val Version: String = "dynamodb-target-scope-v1"

  private def names(schema: KeySchema): Set[String] =
    Set(
      schema.partitionKey,
      schema.sortKey.getOrElse(""),
      "recordVersion",
      "environment",
      "runScope"
    )

  enum Result:
    /** The scope item was absent and this call wrote it. */
    case Claimed

    /** The scope item was present and agrees with this load. */
    case Verified

  private val ScopeKey: ItemKey = ItemKey(RunLedger.TargetPartition, Some(RunLedger.ScopeSort))

  def itemFor(layout: LedgerLayout): DynamoItem = itemFor(layout.environment, layout.runScope)

  def itemFor(environment: DeploymentEnvironment, runScope: RunScope): DynamoItem =
    itemFor(RunLedger.Schema, environment, runScope)

  /** The scope item for a table with the given key attribute names (every ScholarChain table with a
    * scope item has a string partition key and a string sort key).
    */
  def itemFor(
      schema: KeySchema,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): DynamoItem =
    import AttrValue.S
    DynamoItem(
      Map(
        schema.partitionKey -> S(RunLedger.TargetPartition),
        schema.sortKey.getOrElse("sk") -> S(RunLedger.ScopeSort),
        "recordVersion" -> S(Version),
        "environment" -> S(environment.wire),
        "runScope" -> S(runScope.wire)
      )
    )

  /** (environment, runScope) as recorded; strict about every attribute. */
  private def parse(
      item: DynamoItem,
      where: String,
      schema: KeySchema
  ): Either[StorageError, (String, String)] =
    val problems = Vector.newBuilder[String]
    def show(s: String) = ObjectStoreRules.show(s)
    def text(name: String): String = item.attributes.get(name) match
      case Some(AttrValue.S(s)) => s
      case Some(_) => problems += s"$name: must be a string"; ""
      case None => problems += s"$name: is missing"; ""
    val pkName = schema.partitionKey
    val skName = schema.sortKey.getOrElse("sk")
    item.attributes.keys.toVector.filterNot(names(schema).contains).sorted.foreach(k =>
      problems += s"${show(k)}: unknown attribute"
    )
    val pk = text(pkName)
    val sk = text(skName)
    val version = text("recordVersion")
    val env = text("environment")
    val scope = text("runScope")
    if pk.nonEmpty && pk != RunLedger.TargetPartition then
      problems += s"$pkName: ${show(pk)} is not the scope partition"
    if sk.nonEmpty && sk != RunLedger.ScopeSort then
      problems += s"$skName: ${show(sk)} is not ${RunLedger.ScopeSort}"
    if version.nonEmpty && version != Version then
      problems += s"recordVersion: ${show(version)} is not $Version"
    if env.nonEmpty && !DeploymentEnvironment.values.exists(_.wire == env) then
      problems += s"environment: ${show(env)} is not " +
        DeploymentEnvironment.values.map(_.wire).mkString(" or ")
    if scope.nonEmpty && RunScope.parse(scope).isLeft then
      problems += s"runScope: ${show(scope)} is not bounded or full"
    val found = problems.result()
    if found.nonEmpty then Left(StorageError.Invalid(where, found)) else Right((env, scope))

  private def compare(
      recorded: (String, String),
      environment: DeploymentEnvironment,
      runScope: RunScope,
      where: String
  ): Either[StorageError, Unit] =
    if recorded._1 != environment.wire then
      Left(StorageError.ScopeMismatch(where + " (environment)", environment.wire, recorded._1))
    else if recorded._2 != runScope.wire then
      Left(StorageError.ScopeMismatch(where + " (runScope)", runScope.wire, recorded._2))
    else Right(())

  private def whereOf(table: TableDef): String = s"dynamodb table ${table.name}"

  /** Read-only check: the table must already record this layout's scope and environment. */
  def verify(store: DynamoStore, layout: LedgerLayout): Either[StorageError, Unit] =
    layout.runLedgerTable.flatMap(verifyIn(store, _, layout.environment, layout.runScope))

  /** Verifies the scope item, or writes it when the table has none. Never replaces it. */
  def verifyOrClaim(store: DynamoStore, layout: LedgerLayout): Either[StorageError, Result] =
    layout.runLedgerTable.flatMap(
      verifyOrClaimIn(store, _, layout.environment, layout.runScope)
    )

  /** [[verify]] for an explicit table (the table name is otherwise derived from the layout). */
  private[storage] def verifyIn(
      store: DynamoStore,
      table: TableDef,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): Either[StorageError, Unit] =
    store.get(table, ScopeKey).flatMap {
      case None => Left(StorageError.TargetNotClaimed(whereOf(table)))
      case Some(item) =>
        parse(item, whereOf(table), table.schema).flatMap(
          compare(_, environment, runScope, whereOf(table))
        )
    }

  /** [[verifyOrClaim]] for an explicit table. The conditional put is the only write. */
  private[storage] def verifyOrClaimIn(
      store: DynamoStore,
      table: TableDef,
      environment: DeploymentEnvironment,
      runScope: RunScope
  ): Either[StorageError, Result] =
    val where = whereOf(table)
    if table.schema.sortKey.isEmpty then
      return Left(StorageError.InvalidArgument(s"$where needs a sort key for its scope item"))
    def judge(item: DynamoItem) =
      parse(item, where, table.schema)
        .flatMap(compare(_, environment, runScope, where))
        .map(_ => Result.Verified)
    store.get(table, ScopeKey).flatMap {
      case Some(item) => judge(item)
      case None =>
        store
          .putIfAbsent(table, itemFor(table.schema, environment, runScope))
          .flatMap {
            case WriteResult.Applied(_) => Right(Result.Claimed)
            // Another loader claimed the table between our read and our put: judge its item.
            case WriteResult.ConditionFailed(Some(item)) => judge(item)
            case WriteResult.ConditionFailed(None) =>
              Left(StorageError.IntegrityFailure(s"$where: a conditional put failed with no item"))
          }
    }
