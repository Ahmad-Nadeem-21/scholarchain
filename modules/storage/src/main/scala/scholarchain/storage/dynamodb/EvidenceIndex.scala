package scholarchain.storage.dynamodb

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{BundleId, ContentHash, EvidenceId, QueryId}
import scholarchain.core.model.{EvidenceItem, EvidenceType, RunScope}
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{ObjectStore, RuntimeKeys, ObjectStoreRules}

/** Which list of a bundle an evidence item sits in (core keeps graph evidence and semantic context
  * apart).
  */
enum EvidenceList(val wire: String):
  case Graph extends EvidenceList("graph")
  case Semantic extends EvidenceList("semantic")

/** One evidence-index item: a pointer from an evidence ID to ONE bundle that contains it, plus the
  * fields a reader needs to scope and check the lookup. It holds no evidence text and no copy of
  * the item: the item itself is read from the integrity-checked bundle ([[EvidenceIndex.get]]).
  *
  * @param sessionId
  *   the session that recorded the bundle (`originSessionId` of the bundle item); the reader finds
  *   the principal through that session
  * @param position
  *   the item's index in its list inside the bundle
  * @param itemHash
  *   `sha256:` of the canonical form of the bundle item's compact entry (everything but the text);
  *   [[EvidenceIndex.get]] recomputes it from the loaded bundle, so an index item that no longer
  *   describes the stored item is an `IntegrityFailure`
  */
final case class EvidenceIndexRecord(
    evidenceId: String,
    bundleId: String,
    sessionId: String,
    queryId: String,
    evidenceType: EvidenceType,
    list: EvidenceList,
    position: Int,
    itemHash: String,
    textHash: Option[String],
    runScope: RunScope,
    environment: DeploymentEnvironment
):
  def toItem: DynamoItem =
    import AttrValue.S
    DynamoItem(
      Map(
        EvidenceBundles.PartitionKey -> S(EvidenceIndex.partitionOf(evidenceId)),
        EvidenceBundles.SortKey -> S(EvidenceIndex.sortOf(bundleId)),
        "recordVersion" -> S(EvidenceIndex.Version),
        "runScope" -> S(runScope.wire),
        "environment" -> S(environment.wire),
        "evidenceId" -> S(evidenceId),
        "targetBundleId" -> S(bundleId),
        "queryId" -> S(queryId),
        EvidenceBundles.SessionAttribute -> S(sessionId),
        "evidenceType" -> S(evidenceType.wire),
        "evidenceList" -> S(list.wire),
        "position" -> AttrValue.n(position.toLong),
        "itemHash" -> S(itemHash)
      ) ++ textHash.map("textHash" -> S(_))
    )

object EvidenceIndexRecord:
  def fromItem(item: DynamoItem): Either[StorageError, EvidenceIndexRecord] =
    val r = new ItemReader(item, EvidenceIndex.attributeNames)
    val pk = r.text(EvidenceBundles.PartitionKey)
    val sk = r.text(EvidenceBundles.SortKey)
    val recordVersion = r.text("recordVersion")
    val scopeText = r.text("runScope")
    val envText = r.text("environment")
    val evidenceId = r.text("evidenceId")
    val bundleId = r.text("targetBundleId")
    val queryId = r.text("queryId")
    val sessionId = r.text(EvidenceBundles.SessionAttribute)
    val typeText = r.text("evidenceType")
    val listText = r.text("evidenceList")
    val position = r.whole("position")
    val itemHash = r.text("itemHash")
    val textHash = r.optText("textHash")

    if evidenceId.nonEmpty && !EvidenceId.isValid(evidenceId) then
      r.problem("evidenceId: not a core evidence ID")
    if bundleId.nonEmpty && !BundleId.isValid(bundleId) then
      r.problem("targetBundleId: not a core evidence bundle ID")
    if pk.nonEmpty && evidenceId.nonEmpty && pk != EvidenceIndex.partitionOf(evidenceId) then
      r.problem("bundleId: the partition key is not the index key of the evidence ID")
    if sk.nonEmpty && bundleId.nonEmpty && sk != EvidenceIndex.sortOf(bundleId) then
      r.problem("sk: the sort key is not the index key of the bundle ID")
    if recordVersion.nonEmpty && recordVersion != EvidenceIndex.Version then
      r.problem(s"recordVersion: ${r.show(recordVersion)} is not ${EvidenceIndex.Version}")
    val scope = RunScope.parse(scopeText).toOption
    if scopeText.nonEmpty && scope.isEmpty then
      r.problem(s"runScope: ${r.show(scopeText)} is not bounded or full")
    val env = DeploymentEnvironment.values.find(_.wire == envText)
    if envText.nonEmpty && env.isEmpty then
      r.problem(s"environment: ${r.show(envText)} is not dev or staging")
    if sessionId.nonEmpty && !QuerySessions.isSessionId(sessionId) then
      r.problem(s"${EvidenceBundles.SessionAttribute}: not a query session ID")
    if queryId.nonEmpty && !QueryId.isValid(queryId) then
      r.problem("queryId: not a core incarnation query ID (qi:v1:...)")
    val evidenceType = EvidenceType.values.find(_.wire == typeText)
    if typeText.nonEmpty && evidenceType.isEmpty then
      r.problem(s"evidenceType: ${r.show(typeText)} is not an evidence type")
    val list = EvidenceList.values.find(_.wire == listText)
    if listText.nonEmpty && list.isEmpty then
      r.problem(s"evidenceList: ${r.show(listText)} is not graph or semantic")
    if position >= EvidenceBundles.Bounds.MaxEvidenceItems then
      r.problem(s"position: not below ${EvidenceBundles.Bounds.MaxEvidenceItems}")
    if itemHash.nonEmpty && !ContentHash.isValid(itemHash) then
      r.problem("itemHash: not a sha256 content hash")
    textHash.foreach(h => if !ContentHash.isValid(h) then r.problem("textHash: not a sha256 hash"))

    val problems = r.problems
    if problems.nonEmpty then Left(StorageError.Invalid("evidence index item", problems))
    else
      Right(
        EvidenceIndexRecord(
          evidenceId,
          bundleId,
          sessionId,
          queryId,
          evidenceType.get,
          list.get,
          position.toInt,
          itemHash,
          textHash,
          scope.get,
          env.get
        )
      )

/** One evidence item as the Evidence API serves it: the item with its text and full provenance
  * (read from the integrity-checked bundle), and where it was found.
  */
final case class EvidenceView(
    evidenceId: String,
    bundleId: String,
    sessionId: String,
    queryId: String,
    list: EvidenceList,
    position: Int,
    item: EvidenceItem
)

/** What [[EvidenceIndex.get]] found for one caller.
  *   - `Found`: a bundle of one of the caller's live sessions holds the evidence.
  *   - `Expired`: the caller's own session that recorded it has passed its retention (`expiresAt <=
  *     now`) and no live session of the caller holds it. Services treat it like `NotFound`, or
  *     report "expired" to the owner only.
  *   - `NotFound`: no index item, or none that the caller owns. The two are not told apart, so a
  *     caller cannot learn that another principal holds the evidence.
  */
enum EvidenceLookup:
  case Found(view: EvidenceView)
  case Expired(bundleId: String, sessionId: String)
  case NotFound

/** The evidence index (P-4, Phase 10): `GET /v1/evidence/{evidenceId}` needs to go from an evidence
  * ID to the bundle that holds it, and the bundle table is keyed by bundle ID only. The index lives
  * in the SAME table (no new table, no new index, no new IAM action) under a distinct key prefix.
  *
  * Keys. Partition `bundleId` (the table's partition attribute, as Terraform declares it) holds
  * `evidx#v1#<evidenceId>`; sort `sk` holds `bundle#<bundleId>`. A real bundle ID is `evb:v1:<hex>`
  * ([[BundleId.isValid]]), so the prefix can never collide with a bundle item, the table's scope
  * item (`scholarchain-target`) or `getRecord`, which refuses a non-bundle ID. The pointer to the
  * bundle is the attribute `targetBundleId`. Access patterns: `Query` of one partition (all bundles
  * of an evidence ID, at most [[Bounds.MaxBundlesPerEvidence]]), and one conditional `PutItem` per
  * evidence ID when a bundle is recorded. No scan, no secondary index.
  *
  * One item per (evidence ID, bundle), not one per evidence ID. An evidence ID is derived from the
  * content of the evidence, so the same ID legitimately appears in bundles of different queries,
  * recorded by different sessions of different principals. A first-bundle-only index would make the
  * second principal's lookup resolve to the first principal's bundle, and the lookup could not be
  * scoped to the caller. A bounded list keeps every pointer; [[get]] picks the caller's.
  *
  * Bound. At most [[Bounds.MaxBundlesPerEvidence]] bundles per evidence ID.
  * [[EvidenceBundles.record]] refuses a bundle that would add a pointer past the bound (`TooLarge`,
  * before any write) rather than drop it: a bundle without a reachable index would leave evidence
  * an answer cites unservable. The check is a read before the writes, so concurrent recorders can
  * pass the bound together; reads accept up to [[Bounds.MaxReadItems]] items and fail closed beyond
  * that.
  *
  * Write-once and idempotent. Each item is written with `attribute_not_exists` on its partition and
  * sort key; the same item again is `Unchanged`; a different item under the same key is
  * `ConflictingContent` (the module's rule) and nothing is overwritten. The item holds no clock
  * value. Index items are written AFTER the bundle item, and again on every repeat of `record`, so
  * a crash between the two is repaired by a rerun.
  *
  * Retention. NO TTL, same as the bundle item they point at (audit grade, law 6). Whether a caller
  * can still SEE the evidence is decided at read time by the retention of the recording session
  * ([[get]]), which the Evidence API needs anyway for principal scoping. Retiring bundles is a
  * deletion plan a human approves; it must retire their index items with them.
  *
  * Size. An index item is a few hundred bytes. The compact content stays in the bundle; the item
  * keeps only a hash of it.
  */
object EvidenceIndex:
  val Version: String = "dynamodb-evidence-index-v1"
  val PartitionPrefix: String = "evidx#v1#"
  val SortPrefix: String = "bundle#"

  object Bounds:
    /** Most bundles one evidence ID may be indexed in. */
    val MaxBundlesPerEvidence: Int = 32

    /** Most index items a read accepts for one evidence ID (slack for concurrent recorders). */
    val MaxReadItems: Int = 64

  private val Names: Set[String] = Set(
    EvidenceBundles.PartitionKey,
    EvidenceBundles.SortKey,
    "recordVersion",
    "runScope",
    "environment",
    "evidenceId",
    "targetBundleId",
    "queryId",
    EvidenceBundles.SessionAttribute,
    "evidenceType",
    "evidenceList",
    "position",
    "itemHash",
    "textHash"
  )

  private[dynamodb] def attributeNames: Set[String] = Names

  def partitionOf(evidenceId: String): String = PartitionPrefix + evidenceId
  def sortOf(bundleId: String): String = SortPrefix + bundleId
  def key(evidenceId: String, bundleId: String): ItemKey =
    ItemKey(partitionOf(evidenceId), Some(sortOf(bundleId)))

  /** Hash of the compact entry of an evidence item (the text is not part of it). */
  def itemHash(e: EvidenceItem): String =
    val entry = BundleRecord.entry(e) match
      case AttrValue.M(m) => m
      case _ => Map.empty[String, AttrValue]
    DynamoItem(entry).contentHash

  /** The index records of a recorded bundle, graph evidence first, in bundle order. */
  def recordsFor(rec: BundleRecord): Vector[EvidenceIndexRecord] =
    def of(items: Vector[EvidenceItem], list: EvidenceList) =
      items.zipWithIndex.map((e, i) =>
        EvidenceIndexRecord(
          e.evidenceId,
          rec.bundleId,
          rec.sessionId,
          rec.queryId,
          e.evidenceType,
          list,
          i,
          itemHash(e),
          e.textHash,
          rec.runScope,
          rec.environment
        )
      )
    of(rec.bundle.graphEvidence, EvidenceList.Graph) ++
      of(rec.bundle.semanticContext, EvidenceList.Semantic)

  private def where(table: TableDef, evidenceId: String, bundleId: String): String =
    s"dynamodb://${table.name}/${partitionOf(evidenceId)}#${sortOf(bundleId)}"

  private def foldE[A, B](xs: Vector[A])(f: A => Either[StorageError, B]) =
    xs.foldLeft[Either[StorageError, Vector[B]]](Right(Vector.empty))((acc, x) =>
      acc.flatMap(v => f(x).map(v :+ _))
    )

  private def decode(
      item: DynamoItem,
      layout: LedgerLayout,
      table: TableDef
  ): Either[StorageError, EvidenceIndexRecord] =
    EvidenceIndexRecord.fromItem(item).flatMap { r =>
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

  /** Every check that can run before the first write: each item fits the port's limits, and no
    * evidence ID would go past [[Bounds.MaxBundlesPerEvidence]]. Reads only.
    */
  private[dynamodb] def checkBeforeWrite(
      store: DynamoStore,
      table: TableDef,
      records: Vector[EvidenceIndexRecord]
  ): Either[StorageError, Unit] =
    for
      _ <- foldE(records)(r => DynamoRules.checkItem(table, r.toItem, store.limits))
      _ <- foldE(records)(r => checkRoom(store, table, r))
    yield ()

  private def checkRoom(
      store: DynamoStore,
      table: TableDef,
      r: EvidenceIndexRecord
  ): Either[StorageError, Unit] =
    DynamoOps
      .listPartition(
        store,
        table,
        partitionOf(r.evidenceId),
        Bounds.MaxReadItems,
        Some(SortCondition.BeginsWith(SortPrefix))
      )
      .flatMap { existing =>
        val present = existing.exists(_.str(EvidenceBundles.SortKey).contains(sortOf(r.bundleId)))
        if !present && existing.size >= Bounds.MaxBundlesPerEvidence then
          Left(
            StorageError.TooLarge(
              s"bundles indexing evidence ${ObjectStoreRules.show(r.evidenceId)}",
              existing.size.toLong + 1,
              Bounds.MaxBundlesPerEvidence.toLong
            )
          )
        else Right(())
      }

  /** Writes the index items of a recorded bundle, each write-once. `Created` when any item was
    * written, `Unchanged` when all were already there.
    */
  private[dynamodb] def write(
      store: DynamoStore,
      table: TableDef,
      records: Vector[EvidenceIndexRecord]
  ): Either[StorageError, DynamoLoadOutcome] =
    foldE(records) { r =>
      val item = r.toItem
      store.putIfAbsent(table, item).flatMap {
        case WriteResult.Applied(_) => Right(DynamoLoadOutcome.Created)
        case WriteResult.ConditionFailed(Some(existing)) if existing == item =>
          Right(DynamoLoadOutcome.Unchanged)
        case WriteResult.ConditionFailed(Some(existing)) =>
          Left(
            StorageError.ConflictingContent(
              where(table, r.evidenceId, r.bundleId),
              existing.contentHash,
              item.contentHash
            )
          )
        case WriteResult.ConditionFailed(None) =>
          Left(
            StorageError.IntegrityFailure(
              s"${where(table, r.evidenceId, r.bundleId)}: a conditional put failed with no item"
            )
          )
      }
    }.map(outcomes =>
      if outcomes.contains(DynamoLoadOutcome.Created) then DynamoLoadOutcome.Created
      else DynamoLoadOutcome.Unchanged
    )

  /** Every index pointer of an evidence ID in this deployment, in bundle ID order (at most
    * [[Bounds.MaxReadItems]]; more is `TooLarge`). No session or principal check: this is for
    * operators and tests. A malformed item, or one of another scope, is an error and never skipped.
    */
  def bundlesOf(
      store: DynamoStore,
      layout: LedgerLayout,
      evidenceId: String
  ): Either[StorageError, Vector[EvidenceIndexRecord]] =
    for
      _ <- Either.cond(
        EvidenceId.isValid(evidenceId),
        (),
        StorageError.InvalidArgument(s"malformed evidence ID ${ObjectStoreRules.show(evidenceId)}")
      )
      table <- layout.evidenceBundleTable
      items <- DynamoOps.listPartition(
        store,
        table,
        partitionOf(evidenceId),
        Bounds.MaxReadItems,
        Some(SortCondition.BeginsWith(SortPrefix))
      )
      records <- foldE(items)(decode(_, layout, table))
      _ <- Either.cond(
        records.forall(_.evidenceId == evidenceId),
        (),
        StorageError.IntegrityFailure(
          s"${table.name}: an index item sits under another evidence ID's partition"
        )
      )
    yield records

  /** The evidence `evidenceId` for the caller `principal` (P-4). The caller sees it only through a
    * bundle that one of ITS sessions recorded:
    *   1. the index pointers of the evidence ID are listed (at most [[Bounds.MaxReadItems]]);
    *   2. each pointer's recording session is read; a session whose principal is not `principal` is
    *      ignored, and a session that is gone is ignored too (its principal can no longer be shown,
    *      so nothing is served);
    *   3. the first pointer (bundle ID order) with a LIVE session of the caller is served through
    *      [[EvidenceBundles.load]], so the object's size and SHA-256, the bundle ID, and the match
    *      with the stored record are all checked; the item at the indexed position must carry the
    *      same evidence ID and the indexed `itemHash`, or the lookup is an `IntegrityFailure`;
    *   4. with no live session but an expired one of the caller, the result is `Expired`.
    *
    * @param now
    *   the caller's clock, epoch seconds (the session expiry test, `expiresAt <= now`)
    */
  def get(
      store: DynamoStore,
      objects: ObjectStore,
      layout: LedgerLayout,
      s3: RuntimeKeys,
      evidenceId: String,
      principal: String,
      now: Long
  ): Either[StorageError, EvidenceLookup] =
    for
      _ <- Either.cond(
        QuerySessions.isToken(principal),
        (),
        StorageError.InvalidArgument("principal is not a valid principal token")
      )
      pointers <- bundlesOf(store, layout, evidenceId)
      owned <- foldE(pointers) { p =>
        QuerySessions.get(store, layout, p.sessionId, now).map {
          case SessionLookup.Live(s) if s.principal == principal => Some((p, true))
          case SessionLookup.Expired(s) if s.principal == principal => Some((p, false))
          case _ => None
        }
      }.map(_.flatten)
      out <- owned.find(_._2) match
        case Some((p, _)) => serve(store, objects, layout, s3, p).map(EvidenceLookup.Found(_))
        case None =>
          Right(owned.headOption match
            case Some((p, _)) => EvidenceLookup.Expired(p.bundleId, p.sessionId)
            case None => EvidenceLookup.NotFound)
    yield out

  private def serve(
      store: DynamoStore,
      objects: ObjectStore,
      layout: LedgerLayout,
      s3: RuntimeKeys,
      p: EvidenceIndexRecord
  ): Either[StorageError, EvidenceView] =
    def broken(why: String) =
      StorageError.IntegrityFailure(
        s"evidence ${ObjectStoreRules.show(p.evidenceId)} in bundle " +
          s"${ObjectStoreRules.show(p.bundleId)}: $why"
      )
    for
      loaded <- EvidenceBundles.loadRecorded(store, objects, layout, s3, p.bundleId)
      pair <- loaded.toRight(broken("the index points at a bundle that is not recorded"))
      (rec, bundle) = pair
      _ <- Either.cond(
        rec.sessionId == p.sessionId && rec.queryId == p.queryId,
        (),
        broken("the index and the bundle name different sessions or queries")
      )
      items = if p.list == EvidenceList.Graph then bundle.graphEvidence else bundle.semanticContext
      item <- items.lift(p.position).toRight(broken("the indexed position is outside the bundle"))
      _ <- Either.cond(
        item.evidenceId == p.evidenceId && itemHash(item) == p.itemHash &&
          item.evidenceType == p.evidenceType,
        (),
        broken("the bundle item differs from what the index recorded")
      )
    yield EvidenceView(p.evidenceId, p.bundleId, p.sessionId, p.queryId, p.list, p.position, item)
