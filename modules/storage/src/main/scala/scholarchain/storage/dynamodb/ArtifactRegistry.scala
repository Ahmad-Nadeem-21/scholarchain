package scholarchain.storage.dynamodb

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{ContentHash, IdSyntax, RunId, SnapshotLabel}
import scholarchain.core.model.{Provenance, RunScope, SourceType}
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{KeyLayout, KeySegments, RegisteredArtifact, S3Location, S3RunRecord}
import scholarchain.storage.s3.StorageZone

/** The ArtifactRegistry table: a lookup index of the artifacts (S3 objects and run outputs) a run
  * produced, with the content hash, location, size, scope and provenance of each.
  *
  * Access patterns, and the keys that serve them (no scan, no secondary index):
  *   1. one artifact of a run: `GetItem(runId, sk = artifactId)`;
  *   2. every artifact of a run, or the ones below a path: `Query(runId)` with an optional
  *      `sk begins_with <path>/`.
  *
  * Keys: partition `runId` (S, a core run ID), sort `sk` (S, the artifact ID). The artifact ID is
  * the artifact's path relative to the run (safe segments joined by `/`, [[KeySegments.relative]]);
  * it is unique within a run, so a run's artifact is addressed by (run, artifact ID). There is no
  * "latest artifact called X across runs" lookup: it is not an access pattern of this phase, and a
  * global secondary index for it would be a table to provision for no reader. If one appears, it is
  * added to the design then, not guessed now.
  *
  * No TTL: the registry is the durable lookup for run outputs and evidence; expiry would silently
  * lose a path to a result. Removal is a human-approved deletion plan.
  *
  * Authority (no second source of truth). The bytes in ordinary S3 and their `sha256` are the truth
  * about content. For artifacts the S3 loader registered, `runs/.../index/s3-run-record.json`
  * ([[S3RunRecord]]) is the authoritative record of what was loaded. This registry is a derived
  * lookup index: [[fromS3RunRecord]] builds its entries mechanically from that record, so it holds
  * no fact the record does not hold. When the two disagree the S3 record and the object win, and
  * the registry entry is wrong; entries are never edited, and a corrected entry needs a human
  * approved deletion plan.
  *
  * Idempotency and conflicts. Registration is `attribute_not_exists(runId)` on the (run, artifact)
  * key. The same descriptor again is `Unchanged`. A different descriptor under the same key is a
  * `ConflictingContent` error and the stored entry is untouched: a different content hash is the
  * main case, and any other changed attribute (location, size, scope, provenance) is refused the
  * same way, because the registry must not drift from what was first recorded.
  */
object ArtifactRegistry:
  val LogicalName: String = "artifact-registry"
  val PartitionKey: String = "runId"
  val SortKey: String = "sk"
  val Schema: KeySchema = KeySchema(PartitionKey, Some(SortKey))
  val Version: String = "dynamodb-artifact-record-v1"

  private val ContentType = "^[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*/[A-Za-z0-9][A-Za-z0-9!#$&^_.+-]*$".r

  private val Names: Set[String] = Set(
    PartitionKey,
    SortKey,
    "recordVersion",
    "location",
    "contentHash",
    "sizeBytes",
    "contentType",
    "schemaVersion",
    "runScope",
    "environment",
    "snapshot",
    "sourceUri",
    "provSourceDataset",
    "provSourceRecordId",
    "provPolicyVersion",
    "provPromptVersion",
    "provModelVersion"
  )

  def key(runId: String, artifactId: String): ItemKey = ItemKey(runId, Some(artifactId))

  /** Checks a descriptor. Provenance must agree with the attributes it repeats (run, snapshot,
    * schema version, content hash), because the item stores each of them once.
    */
  def check(a: ArtifactRecord): Either[StorageError, Unit] =
    val p = Vector.newBuilder[String]
    if !RunId.isValid(a.runId) then p += "runId: not a core run ID"
    KeySegments.relative(a.artifactId).left.foreach(e => p += s"artifactId: ${e.message}")
    S3Location.parse(a.location) match
      case Left(e) => p += s"location: ${e.message}"
      case Right(loc) =>
        if a.location != loc.uri then
          p += "location: must use the s3:// scheme without a trailing slash"
        if !loc.prefix.endsWith("/" + a.artifactId) then
          p += "location: must end with the artifact ID"
    if !ContentHash.isValid(a.contentHash) then p += "contentHash: not a sha256 content hash"
    if a.sizeBytes < 0 then p += "sizeBytes: negative"
    if a.contentType == null || !ContentType.matches(a.contentType) || a.contentType.length > 127
    then
      p += "contentType: not a media type"
    if !IdSyntax.isVersionToken(a.schemaVersion) then p += "schemaVersion: not a version token"
    SnapshotLabel.parse(a.snapshot).left.foreach(m => p += s"snapshot: $m")
    if a.sourceUri == null || a.sourceUri.trim.isEmpty || a.sourceUri.exists(_ < ' ') then
      p += "sourceUri: blank or has a control character"
    val v = a.provenance
    if v == null then p += "provenance: missing"
    else
      if v.sourceRecordId == null || v.sourceRecordId.trim.isEmpty then
        p += "provenance.sourceRecordId: blank"
      if v.runId != a.runId then p += "provenance.runId: differs from runId"
      if v.snapshot != a.snapshot then p += "provenance.snapshot: differs from snapshot"
      if v.schemaVersion != a.schemaVersion then
        p += "provenance.schemaVersion: differs from schemaVersion"
      if !v.contentHash.contains(a.contentHash) then
        p += "provenance.contentHash: must equal contentHash"
      Vector(
        "policyVersion" -> v.policyVersion,
        "promptVersion" -> v.promptVersion,
        "modelVersion" -> v.modelVersion
      ).foreach((n, x) =>
        if x.exists(!IdSyntax.isVersionToken(_)) then p += s"provenance.$n: not a version token"
      )
    val found = p.result()
    if found.nonEmpty then Left(StorageError.Invalid("artifact descriptor", found)) else Right(())

  /** A registry entry that was derived from S1's S3 run record. The only producer is
    * [[ArtifactRegistry.fromS3RunRecord]]: the constructor is private to the object
    * `ArtifactRegistry`, so no other code in the package or elsewhere can build one, and
    * [[ArtifactRegistry.register]] and [[ArtifactRegistry.registerAll]] accept nothing else (D-21
    * Q2, n-1). The registry therefore cannot hold a fact that the S3 record does not hold. The
    * entry is still checked ([[ArtifactRegistry.check]]) when it is registered.
    *
    * @param record
    *   the descriptor, exactly as derived
    */
  final class DerivedArtifact private[ArtifactRegistry] (val record: ArtifactRecord):
    override def toString: String =
      s"DerivedArtifact(${record.runId}/${record.artifactId})"

    override def equals(other: Any): Boolean = other match
      case d: DerivedArtifact => d.record == record
      case _ => false

    override def hashCode: Int = record.hashCode

  /** Descriptors for the artifacts the S3 loader registered for a run, built from its load record.
    * This is the only way to obtain a [[DerivedArtifact]], and so the only way to register an
    * entry. The record must belong to `s3`'s environment and run scope, and every artifact key must
    * lie below the run's prefix in the runs zone. The record's own file is not an entry (it cannot
    * hold its own hash).
    */
  def fromS3RunRecord(
      record: S3RunRecord,
      s3: KeyLayout
  ): Either[StorageError, Vector[DerivedArtifact]] =
    for
      scope <- RunScope
        .parse(record.runScope)
        .left
        .map(m => StorageError.Invalid("s3 run record", Vector(s"runScope: $m")))
      env <- DeploymentEnvironment.values
        .find(_.wire == record.environment)
        .toRight(StorageError.Invalid("s3 run record", Vector("environment: unknown")))
      _ <- Either.cond(
        env == s3.environment,
        (),
        StorageError.ScopeMismatch("s3 run record (environment)", s3.environment.wire, env.wire)
      )
      _ <- Either.cond(
        scope == s3.runScope,
        (),
        StorageError.ScopeMismatch("s3 run record (runScope)", s3.runScope.wire, scope.wire)
      )
      prefix <- s3.runPrefix(StorageZone.Runs, record.runId)
      out <- record.artifacts.foldLeft[Either[StorageError, Vector[DerivedArtifact]]](
        Right(Vector.empty)
      ) { (acc, a) =>
        acc.flatMap { v =>
          if !a.key.startsWith(prefix) then
            Left(
              StorageError.Invalid(
                "s3 run record",
                Vector("artifact key is not below the run prefix in the runs zone")
              )
            )
          else Right(v :+ new DerivedArtifact(describe(record, scope, env, prefix, a)))
        }
      }
    yield out

  private def describe(
      record: S3RunRecord,
      scope: RunScope,
      env: DeploymentEnvironment,
      prefix: String,
      a: RegisteredArtifact
  ): ArtifactRecord =
    ArtifactRecord(
      runId = record.runId,
      artifactId = a.key.drop(prefix.length),
      location = a.uri,
      contentHash = a.contentHash,
      sizeBytes = a.sizeBytes,
      contentType = a.contentType,
      schemaVersion = a.provenance.schemaVersion,
      runScope = scope,
      environment = env,
      snapshot = record.snapshot,
      sourceUri = a.sourceUri,
      provenance = a.provenance
    )

  /** What registering a set of artifacts did. */
  final case class Report(
      table: String,
      targetScope: LedgerScope.Result,
      created: Vector[String],
      unchanged: Vector[String]
  )

  /** Registers one artifact derived from S1's S3 run record ([[fromS3RunRecord]]). */
  def register(
      store: DynamoStore,
      layout: LedgerLayout,
      artifact: DerivedArtifact
  ): Either[StorageError, DynamoLoadOutcome] =
    if artifact == null then Left(missingArtifact)
    else
      registerAll(store, layout, Vector(artifact)).map(r =>
        if r.created.nonEmpty then DynamoLoadOutcome.Created else DynamoLoadOutcome.Unchanged
      )

  private def missingArtifact: StorageError =
    StorageError.InvalidArgument("a derived artifact is missing")

  /** Registers artifacts. Every descriptor is validated, and checked against the layout's scope and
    * environment, before the table's scope is claimed and before anything is written. It then stops
    * at the first conflict; entries written before it stay (nothing is deleted).
    */
  def registerAll(
      store: DynamoStore,
      layout: LedgerLayout,
      derived: Vector[DerivedArtifact]
  ): Either[StorageError, Report] =
    if derived == null || derived.contains(null) then Left(missingArtifact)
    else registerChecked(store, layout, derived)

  private def registerChecked(
      store: DynamoStore,
      layout: LedgerLayout,
      derived: Vector[DerivedArtifact]
  ): Either[StorageError, Report] =
    val artifacts = derived.map(_.record)
    for
      _ <- artifacts.foldLeft[Either[StorageError, Unit]](Right(()))((acc, a) =>
        acc.flatMap(_ => check(a)).flatMap(_ => sameScope(a, layout))
      )
      _ <- Either.cond(
        artifacts.map(a => (a.runId, a.artifactId)).distinct.size == artifacts.size,
        (),
        StorageError.InvalidArgument("the same artifact appears twice in one registration")
      )
      table <- layout.artifactRegistryTable
      _ <- artifacts.foldLeft[Either[StorageError, Unit]](Right(()))((acc, a) =>
        acc.flatMap(_ => DynamoRules.checkItem(table, a.toItem, store.limits).map(_ => ()))
      )
      claim <- LedgerScope.verifyOrClaimIn(store, table, layout.environment, layout.runScope)
      outcomes <- artifacts.sortBy(a => (a.runId, a.artifactId)).foldLeft[
        Either[StorageError, Vector[(ArtifactRecord, DynamoLoadOutcome)]]
      ](Right(Vector.empty))((acc, a) =>
        acc.flatMap(v => write(store, table, a).map(o => v :+ (a -> o)))
      )
    yield Report(
      table.name,
      claim,
      outcomes.collect { case (a, DynamoLoadOutcome.Created) => a.artifactId },
      outcomes.collect { case (a, DynamoLoadOutcome.Unchanged) => a.artifactId }
    )

  private def sameScope(a: ArtifactRecord, layout: LedgerLayout): Either[StorageError, Unit] =
    if a.environment != layout.environment then
      Left(
        StorageError.ScopeMismatch(
          "artifact descriptor (environment)",
          layout.environment.wire,
          a.environment.wire
        )
      )
    else if a.runScope != layout.runScope then
      Left(
        StorageError.ScopeMismatch(
          "artifact descriptor (runScope)",
          layout.runScope.wire,
          a.runScope.wire
        )
      )
    else Right(())

  private def write(
      store: DynamoStore,
      table: TableDef,
      a: ArtifactRecord
  ): Either[StorageError, DynamoLoadOutcome] =
    val item = a.toItem
    val where = s"dynamodb://${table.name}/${a.runId}/${a.artifactId}"
    store.putIfAbsent(table, item).flatMap {
      case WriteResult.Applied(_) => Right(DynamoLoadOutcome.Created)
      case WriteResult.ConditionFailed(Some(existing)) if existing == item =>
        Right(DynamoLoadOutcome.Unchanged)
      case WriteResult.ConditionFailed(Some(existing)) =>
        Left(StorageError.ConflictingContent(where, existing.contentHash, item.contentHash))
      case WriteResult.ConditionFailed(None) =>
        Left(StorageError.IntegrityFailure(s"$where: a conditional put failed with no item"))
    }

  /** One artifact of a run, or `None`. A malformed stored item is an error, never skipped. */
  def get(
      store: DynamoStore,
      layout: LedgerLayout,
      runId: String,
      artifactId: String
  ): Either[StorageError, Option[ArtifactRecord]] =
    for
      _ <- checkLookup(runId, Some(artifactId))
      table <- layout.artifactRegistryTable
      found <- store.get(table, key(runId, artifactId))
      record <- found match
        case None => Right(None)
        case Some(item) => decode(item, layout, table).map(Some(_))
    yield record

  /** The artifacts of a run in artifact-ID order, optionally only those below `directory` (a
    * relative path, without trailing slash). Stops with `TooLarge` beyond `maxItems`.
    */
  def listRun(
      store: DynamoStore,
      layout: LedgerLayout,
      runId: String,
      directory: Option[String],
      maxItems: Int
  ): Either[StorageError, Vector[ArtifactRecord]] =
    for
      _ <- checkLookup(runId, directory)
      _ <-
        Either.cond(maxItems >= 1, (), StorageError.InvalidArgument("maxItems must be at least 1"))
      table <- layout.artifactRegistryTable
      items <- DynamoOps.listPartition(
        store,
        table,
        runId,
        maxItems,
        directory.map(d => SortCondition.BeginsWith(d + "/"))
      )
      records <- items.foldLeft[Either[StorageError, Vector[ArtifactRecord]]](Right(Vector.empty))(
        (acc, i) => acc.flatMap(v => decode(i, layout, table).map(v :+ _))
      )
    yield records

  private def checkLookup(runId: String, path: Option[String]): Either[StorageError, Unit] =
    if !RunId.isValid(runId) then Left(StorageError.InvalidArgument("malformed run ID"))
    else
      path.map(KeySegments.relative) match
        case Some(Left(e)) => Left(e)
        case _ => Right(())

  private def decode(
      item: DynamoItem,
      layout: LedgerLayout,
      table: TableDef
  ): Either[StorageError, ArtifactRecord] =
    ArtifactRecord.fromItem(item).flatMap { r =>
      if r.environment != layout.environment then
        Left(
          StorageError.ScopeMismatch(
            s"dynamodb table ${table.name} (environment)",
            layout.environment.wire,
            r.environment.wire
          )
        )
      else if r.runScope != layout.runScope then
        Left(
          StorageError.ScopeMismatch(
            s"dynamodb table ${table.name} (runScope)",
            layout.runScope.wire,
            r.runScope.wire
          )
        )
      else Right(r)
    }

  private[dynamodb] def attributeNames: Set[String] = Names

/** One registered artifact.
  *
  * @param artifactId
  *   path relative to the run, unique within the run
  * @param location
  *   `s3://bucket/key` of the object; the key ends with `artifactId`
  * @param contentHash
  *   `sha256:<hex>` of the object bytes
  * @param schemaVersion
  *   the artifact's own schema version (`provenance.schemaVersion`)
  * @param snapshot
  *   the run's plain snapshot label (provenance, never a key)
  * @param sourceUri
  *   where the artifact was produced or read from
  * @param provenance
  *   core provenance; `runId`, `snapshot`, `schemaVersion` and `contentHash` must equal the fields
  *   above, and are stored once
  */
final case class ArtifactRecord(
    runId: String,
    artifactId: String,
    location: String,
    contentHash: String,
    sizeBytes: Long,
    contentType: String,
    schemaVersion: String,
    runScope: RunScope,
    environment: DeploymentEnvironment,
    snapshot: String,
    sourceUri: String,
    provenance: Provenance
):
  def toItem: DynamoItem =
    import AttrValue.S
    val v = provenance
    DynamoItem(
      Map(
        ArtifactRegistry.PartitionKey -> S(runId),
        ArtifactRegistry.SortKey -> S(artifactId),
        "recordVersion" -> S(ArtifactRegistry.Version),
        "location" -> S(location),
        "contentHash" -> S(contentHash),
        "sizeBytes" -> AttrValue.n(sizeBytes),
        "contentType" -> S(contentType),
        "schemaVersion" -> S(schemaVersion),
        "runScope" -> S(runScope.wire),
        "environment" -> S(environment.wire),
        "snapshot" -> S(snapshot),
        "sourceUri" -> S(sourceUri),
        "provSourceDataset" -> S(v.sourceDataset.wire),
        "provSourceRecordId" -> S(v.sourceRecordId)
      ) ++ v.policyVersion.map("provPolicyVersion" -> S(_)) ++
        v.promptVersion.map("provPromptVersion" -> S(_)) ++
        v.modelVersion.map("provModelVersion" -> S(_))
    )

object ArtifactRecord:
  def fromItem(item: DynamoItem): Either[StorageError, ArtifactRecord] =
    val r = new ItemReader(item, ArtifactRegistry.attributeNames)
    val runId = r.text(ArtifactRegistry.PartitionKey)
    val artifactId = r.text(ArtifactRegistry.SortKey)
    val version = r.text("recordVersion")
    val location = r.text("location")
    val hash = r.text("contentHash")
    val size = r.whole("sizeBytes")
    val contentType = r.text("contentType")
    val schema = r.text("schemaVersion")
    val scopeText = r.text("runScope")
    val envText = r.text("environment")
    val snapshot = r.text("snapshot")
    val sourceUri = r.text("sourceUri")
    val datasetText = r.text("provSourceDataset")
    val sourceRecordId = r.text("provSourceRecordId")
    val policy = r.optText("provPolicyVersion")
    val prompt = r.optText("provPromptVersion")
    val model = r.optText("provModelVersion")

    if version.nonEmpty && version != ArtifactRegistry.Version then
      r.problem(s"recordVersion: ${r.show(version)} is not ${ArtifactRegistry.Version}")
    val scope = RunScope.parse(scopeText).toOption
    if scopeText.nonEmpty && scope.isEmpty then
      r.problem(s"runScope: ${r.show(scopeText)} is not bounded or full")
    val env = DeploymentEnvironment.values.find(_.wire == envText)
    if envText.nonEmpty && env.isEmpty then
      r.problem(
        s"environment: ${r.show(envText)} is not " +
          DeploymentEnvironment.values.map(_.wire).mkString(" or ")
      )
    val dataset = SourceType.parse(datasetText).toOption
    if datasetText.nonEmpty && dataset.isEmpty then
      r.problem(s"provSourceDataset: ${r.show(datasetText)} is unknown")

    val early = r.problems
    if early.nonEmpty then Left(StorageError.Invalid("artifact item", early))
    else
      val record = ArtifactRecord(
        runId,
        artifactId,
        location,
        hash,
        size,
        contentType,
        schema,
        scope.get,
        env.get,
        snapshot,
        sourceUri,
        Provenance(
          dataset.get,
          sourceRecordId,
          snapshot,
          runId,
          schema,
          policy,
          prompt,
          model,
          Some(hash)
        )
      )
      ArtifactRegistry.check(record).map(_ => record)
