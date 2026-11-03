package scholarchain.storage.dynamodb

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{BundleId, ContentHash, QueryId, SnapshotLabel}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{EvidenceBundle, EvidenceItem, EvidenceType, RunScope}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError
import scholarchain.storage.s3.{
  RuntimeKeys,
  RuntimeZone,
  ObjectHash,
  ObjectStore,
  ObjectStoreRules,
  PutOutcome,
  S3Location,
  TargetScope
}

/** One EvidenceBundle table item as a typed value: the evidence chain of one answer, without any
  * evidence text, plus the reference and hash of the full bundle in ordinary S3.
  *
  * `bundle` is core's [[EvidenceBundle]] with every `text` removed ([[EvidenceBundles.stripText]]);
  * what remains of each [[EvidenceItem]] is its ID, type, work, subjects, source URI, chunk, graph
  * path, score, text hash, attributes and provenance. `toItem` and `fromItem` are inverse;
  * `fromItem` accepts exactly the attributes `toItem` writes and runs core's own bundle validator
  * (IDs, graph versus semantic typing, bundle ID derived from the query and the evidence IDs).
  *
  * @param sessionId
  *   the ID of the query session that recorded the bundle: index-only provenance stored on the
  *   bundle item as `originSessionId`, not present in the S3 object and never part of the bundle
  *   ID. [[QuerySessions.recordAnswer]] refuses a bundle whose `sessionId` is not the answering
  *   session ID (D-21 Q1), so a bundle recorded under another session ID cannot back the answer.
  *   The binding is per session ID, not per incarnation: after retention, the next session with the
  *   same ID (same principal and Idempotency-Key) can be backed by the earlier session's bundle for
  *   the same query ID, which has the same principal, key and evidence (D-22 m-3). It is a plain
  *   string: the bundle does not depend on the session item or its lifetime
  * @param location
  *   `s3://bucket/key` of the full bundle JSON
  * @param bundleHash
  *   `sha256:<hex>` of the exact bytes at `location`
  * @param sizeBytes
  *   length of those bytes
  */
final case class BundleRecord(
    bundle: EvidenceBundle,
    sessionId: String,
    location: String,
    bundleHash: String,
    sizeBytes: Long,
    runScope: RunScope,
    environment: DeploymentEnvironment
):
  def bundleId: String = bundle.bundleId
  def queryId: String = bundle.queryId

  def evidenceIds: Vector[String] =
    (bundle.graphEvidence ++ bundle.semanticContext).map(_.evidenceId)

  def toItem: DynamoItem =
    import AttrValue.S
    DynamoItem(
      Map(
        EvidenceBundles.PartitionKey -> S(bundle.bundleId),
        EvidenceBundles.SortKey -> S(EvidenceBundles.BundleSort),
        "recordVersion" -> S(EvidenceBundles.Version),
        "runScope" -> S(runScope.wire),
        "environment" -> S(environment.wire),
        "queryId" -> S(bundle.queryId),
        EvidenceBundles.SessionAttribute -> S(sessionId),
        "researcherIds" -> AttrValue.L(bundle.researcherIds.map(S(_))),
        "graphEvidence" -> AttrValue.L(bundle.graphEvidence.map(BundleRecord.entry)),
        "semanticContext" -> AttrValue.L(bundle.semanticContext.map(BundleRecord.entry)),
        "evidenceCount" -> AttrValue.n(evidenceIds.size.toLong),
        "location" -> S(location),
        "bundleHash" -> S(bundleHash),
        "sizeBytes" -> AttrValue.n(sizeBytes)
      ) ++ ProvenanceAttrs.toAttrs(bundle.provenance)
    )

object BundleRecord:
  private val EntryNames: Set[String] = Set(
    "evidenceId",
    "evidenceType",
    "workId",
    "subjectIds",
    "sourceUri",
    "chunkId",
    "graphPath",
    "score",
    "textHash",
    "attributes",
    "provenance"
  )

  /** One evidence item as a nested map. The text is never written. */
  private[dynamodb] def entry(e: EvidenceItem): AttrValue =
    import AttrValue.S
    AttrValue.M(
      Map(
        "evidenceId" -> S(e.evidenceId),
        "evidenceType" -> S(e.evidenceType.wire),
        "subjectIds" -> AttrValue.L(e.subjectIds.map(S(_))),
        "sourceUri" -> S(e.sourceUri),
        "attributes" -> AttrValue.M(e.attributes.map((k, v) => k -> S(v))),
        "provenance" -> AttrValue.M(ProvenanceAttrs.toAttrs(e.provenance))
      ) ++ e.workId.map("workId" -> S(_)) ++ e.chunkId.map("chunkId" -> S(_)) ++
        e.graphPath.map(p => "graphPath" -> AttrValue.L(p.map(S(_)))) ++
        e.score.map(s => "score" -> AttrValue.N(BigDecimal(s))) ++
        e.textHash.map("textHash" -> S(_))
    )

  private def readEntry(
      entry: DynamoItem,
      path: String,
      parent: ItemReader
  ): Option[EvidenceItem] =
    val e = new ItemReader(entry, EntryNames)
    val id = e.text("evidenceId")
    val typeText = e.text("evidenceType")
    val work = e.optText("workId")
    val subjects = e.textList("subjectIds")
    val uri = e.text("sourceUri")
    val chunk = e.optText("chunkId")
    val graphPath = e.optTextList("graphPath")
    val score = e.optReal("score")
    val textHash = e.optText("textHash")
    val attributes = e.stringMap("attributes")
    val prov = entry.attributes.get("provenance") match
      case Some(AttrValue.M(m)) =>
        val pr = new ItemReader(DynamoItem(m), ProvenanceAttrs.Full)
        val p = ProvenanceAttrs.read(pr)
        pr.problems.foreach(x => e.problem(s"provenance.$x"))
        Some(p)
      case Some(_) => e.problem("provenance: must be a map"); None
      case None => e.problem("provenance: is missing"); None
    val evidenceType = EvidenceType.values.find(_.wire == typeText)
    if typeText.nonEmpty && evidenceType.isEmpty then
      e.problem(s"evidenceType: ${e.show(typeText)} is not an evidence type")
    e.problems.foreach(x => parent.problem(s"$path.$x"))
    for t <- evidenceType; p <- prov
    yield EvidenceItem(
      id,
      t,
      work,
      subjects,
      uri,
      chunk,
      graphPath,
      score,
      None,
      textHash,
      attributes,
      p
    )

  private def readEntries(r: ItemReader, name: String): Vector[EvidenceItem] =
    r.mapList(name).zipWithIndex.flatMap((m, i) => readEntry(m, s"$name[$i]", r))

  def fromItem(item: DynamoItem): Either[StorageError, BundleRecord] =
    val r = new ItemReader(item, EvidenceBundles.attributeNames)
    val bundleId = r.text(EvidenceBundles.PartitionKey)
    val sk = r.text(EvidenceBundles.SortKey)
    val recordVersion = r.text("recordVersion")
    val scopeText = r.text("runScope")
    val envText = r.text("environment")
    val queryId = r.text("queryId")
    val sessionId = r.text(EvidenceBundles.SessionAttribute)
    val researchers = r.textList("researcherIds")
    val graph = readEntries(r, "graphEvidence")
    val semantic = readEntries(r, "semanticContext")
    val count = r.whole("evidenceCount")
    val location = r.text("location")
    val hash = r.text("bundleHash")
    val size = r.whole("sizeBytes")
    val prov = ProvenanceAttrs.read(r)

    if sk.nonEmpty && sk != EvidenceBundles.BundleSort then
      r.problem(s"sk: ${r.show(sk)} is not ${EvidenceBundles.BundleSort}")
    if recordVersion.nonEmpty && recordVersion != EvidenceBundles.Version then
      r.problem(s"recordVersion: ${r.show(recordVersion)} is not ${EvidenceBundles.Version}")
    val scope = RunScope.parse(scopeText).toOption
    if scopeText.nonEmpty && scope.isEmpty then
      r.problem(s"runScope: ${r.show(scopeText)} is not bounded or full")
    val env = DeploymentEnvironment.values.find(_.wire == envText)
    if envText.nonEmpty && env.isEmpty then
      r.problem(
        s"environment: ${r.show(envText)} is not " +
          DeploymentEnvironment.values.map(_.wire).mkString(" or ")
      )
    if sessionId.nonEmpty && !QuerySessions.isSessionId(sessionId) then
      r.problem(s"${EvidenceBundles.SessionAttribute}: not a query session ID")
    if queryId.nonEmpty && !QueryId.isValid(queryId) then
      r.problem("queryId: not a core incarnation query ID (qi:v1:...)")
    if hash.nonEmpty && !ContentHash.isValid(hash) then
      r.problem("bundleHash: not a sha256 content hash")
    if location.nonEmpty then
      S3Location.parse(location) match
        case Left(e) => r.problem(s"location: ${e.message}")
        case Right(l) =>
          if l.uri != location || l.prefix.isEmpty then
            r.problem("location: must be a full s3:// object location")
    if count != (graph.size + semantic.size).toLong then
      r.problem("evidenceCount: differs from the number of evidence entries")

    val shell = EvidenceBundle(bundleId, queryId, researchers, graph, semantic, prov)
    if r.problems.isEmpty then
      Validation.validate(shell).left.foreach(es => es.foreach(e => r.problem(e.toString)))
    val problems = r.problems
    if problems.nonEmpty then Left(StorageError.Invalid("evidence bundle item", problems))
    else Right(BundleRecord(shell, sessionId, location, hash, size, scope.get, env.get))

/** What [[EvidenceBundles.record]] did. */
final case class BundleReport(
    table: String,
    location: String,
    dynamoScope: LedgerScope.Result,
    s3Scope: TargetScope.Result,
    objectOutcome: DynamoLoadOutcome,
    itemOutcome: DynamoLoadOutcome,
    indexOutcome: DynamoLoadOutcome = DynamoLoadOutcome.Unchanged
):
  /** `Created` when the S3 object, the table item or any evidence-index item was written, otherwise
    * `Unchanged`.
    */
  def outcome: DynamoLoadOutcome =
    if Vector(objectOutcome, itemOutcome, indexOutcome).contains(DynamoLoadOutcome.Created) then
      DynamoLoadOutcome.Created
    else DynamoLoadOutcome.Unchanged

/** The EvidenceBundle table: the durable audit record of the evidence behind an answer.
  *
  * What it holds. For every answer, one record of the evidence chain: for each evidence item its
  * ID, type, work (source record) ID, subject (canonical researcher) IDs, source URI, chunk ID,
  * graph path (edge and node IDs), retrieval score, the SHA-256 of its text, its attributes (the
  * metric reference or the match confidence, as core carries them) and its provenance (dataset,
  * source record, snapshot, run, schema, policy, prompt and model versions). Graph evidence and
  * semantic context stay in separate lists, as in core. It never holds model reasoning: the record
  * has no free-text field except bounded attribute values, and an item with any attribute outside
  * the documented set is refused on read.
  *
  * Long text stays out. The evidence text lives, with the rest of the bundle, as one JSON object in
  * ordinary S3 ([[KeyLayout.evidenceBundle]], written once). The table item holds that object's
  * location, its `bundleHash` and size, and the per-item `textHash`. [[load]] reads the object back
  * and refuses it when its bytes do not match the hash. The item is therefore small whatever the
  * text length, and the 400 KB item limit is reached only by an unusually large evidence chain,
  * which is then refused ([[StorageError.TooLarge]]) instead of truncated.
  *
  * Access patterns, and the keys that serve them (no scan, no secondary index):
  *   1. the bundle behind an answer: `GetItem(bundleId, sk = "bundle")`. The bundle ID is core's
  *      `BundleId.of(queryId, evidence IDs)`, so it is derived from content;
  *   2. the bundles that hold an evidence ID: `Query` of the partition `evidx#v1#<evidenceId>`, the
  *      write-once [[EvidenceIndex]] items that [[record]] writes after the bundle item (same
  *      table, distinct key prefix, no TTL; see [[EvidenceIndex]] for keys, bound and scoping).
  *
  * "Which bundles belong to this query" is answered through the [[QuerySessions]] item (it names
  * the bundle ID), not by an index.
  *
  * Keys: partition `bundleId` (S), sort `sk` (S, always `bundle` today; the sort key keeps the
  * table shape the same as every other table and leaves room for per-evidence child items).
  *
  * TTL: none, and no expiry attribute. This is audit. It is also independent of the session's
  * lifetime: a session points at a bundle ID, and the bundle records only the ID string of the
  * session that recorded it (`originSessionId`, provenance; not part of the bundle ID, no reference
  * that needs the session item to exist). That ID binds the bundle to one session ID:
  * [[QuerySessions.recordAnswer]] accepts a bundle only for the session ID that recorded it.
  *
  * Query ID (D-05). A bundle's `queryId` must be a core incarnation query ID (`qi:v1:...`,
  * `QueryId.forIncarnation(sessionId, createdAt)`, exposed as `SessionRecord.queryId`); a legacy
  * `qs:` session ID or any other text is refused on write and on read. Because the bundle ID is
  * `BundleId.of(queryId, evidence IDs)`, two incarnations of one session ID with the same evidence
  * get different bundle IDs and S3 keys and never collide; the same evidence recorded again for the
  * same incarnation is `Unchanged`, or `ConflictingContent` if the content differs. Retiring
  * bundles is a deletion plan a human approves.
  *
  * Authority. The S3 object is the full record; this table is its index and integrity anchor, not a
  * second copy of the truth: every field here is derived from the object except `originSessionId`,
  * which is index-only provenance that is not in the S3 object, and [[load]] checks the two against
  * each other.
  *
  * Idempotency and conflicts. The write order is (1) scope checks, (2) the S3 object with
  * `If-None-Match`, (3) the table item with `attribute_not_exists(bundleId)`. A crash after (2)
  * leaves an unreferenced object, and a rerun writes the item. The same bundle again is `Unchanged`
  * in both places. Different content under the same bundle ID (the same evidence IDs with a
  * different score, attribute or text) is `ConflictingContent`, from S3 or from the table, and
  * nothing is overwritten. The item holds no clock value, so equality is exact.
  */
object EvidenceBundles:
  val LogicalName: String = "evidence-bundle"
  val PartitionKey: String = "bundleId"
  val SortKey: String = "sk"
  val BundleSort: String = "bundle"
  val Schema: KeySchema = KeySchema(PartitionKey, Some(SortKey))
  val Version: String = "dynamodb-evidence-bundle-v1"

  /** The attribute that names the session that recorded the bundle (D-21 Q1). */
  val SessionAttribute: String = "originSessionId"

  /** ScholarChain bounds on one bundle (the 400 KB item limit is enforced separately by the port).
    * A bundle over a bound is refused whole, never cut.
    */
  object Bounds:
    val MaxEvidenceItems: Int = 128
    val MaxResearchers: Int = 64
    val MaxSubjectIds: Int = 32
    val MaxGraphPathNodes: Int = 64
    val MaxAttributes: Int = 16
    val MaxAttributeNameBytes: Int = 64
    val MaxAttributeValueBytes: Int = 512
    val MaxSourceUriBytes: Int = 1024
    val MaxBundleBytes: Long = 8L * 1024 * 1024

  private val Names: Set[String] = Set(
    PartitionKey,
    SortKey,
    "recordVersion",
    "runScope",
    "environment",
    "queryId",
    SessionAttribute,
    "researcherIds",
    "graphEvidence",
    "semanticContext",
    "evidenceCount",
    "location",
    "bundleHash",
    "sizeBytes"
  ) ++ ProvenanceAttrs.Full

  private[dynamodb] def attributeNames: Set[String] = Names

  def key(bundleId: String): ItemKey = ItemKey(bundleId, Some(BundleSort))

  /** The same bundle with every evidence text removed. Text hashes stay. */
  def stripText(b: EvidenceBundle): EvidenceBundle =
    b.copy(
      graphEvidence = b.graphEvidence.map(_.copy(text = None)),
      semanticContext = b.semanticContext.map(_.copy(text = None))
    )

  private def utf8(s: String): Int = s.getBytes(UTF_8).length

  private def plain(s: String, maxBytes: Int): Boolean =
    s != null && s.trim.nonEmpty && !s.exists(c => c < ' ' || c == 0x7f) && utf8(s) <= maxBytes

  /** Core's validation plus the storage bounds. Nothing is written for an invalid bundle. */
  def check(b: EvidenceBundle): Either[StorageError, Unit] =
    if b == null then Left(StorageError.InvalidArgument("evidence bundle is missing"))
    else
      Validation.validate(b) match
        case Left(es) => Left(StorageError.Invalid("evidence bundle", es.map(_.toString)))
        case Right(_) =>
          val p = Vector.newBuilder[String]
          val items = b.graphEvidence ++ b.semanticContext
          if items.size > Bounds.MaxEvidenceItems then
            p += s"evidence: ${items.size} items, over ${Bounds.MaxEvidenceItems}"
          if b.researcherIds.size > Bounds.MaxResearchers then
            p += s"researcherIds: more than ${Bounds.MaxResearchers}"
          if !QueryId.isValid(b.queryId) then
            p += "queryId: not a core incarnation query ID (qi:v1:...); a legacy qs: ID is refused"
          if !SnapshotLabel.isValidSet(b.provenance.snapshot) then
            p += "provenance.snapshot: not a snapshot label or label set"
          items.zipWithIndex.foreach { (e, i) =>
            val at = s"evidence[$i]"
            if e.subjectIds.size > Bounds.MaxSubjectIds then
              p += s"$at.subjectIds: more than ${Bounds.MaxSubjectIds}"
            if e.graphPath.exists(_.size > Bounds.MaxGraphPathNodes) then
              p += s"$at.graphPath: more than ${Bounds.MaxGraphPathNodes} nodes"
            if !plain(e.sourceUri, Bounds.MaxSourceUriBytes) then
              p += s"$at.sourceUri: too long or has a control character"
            if e.attributes.size > Bounds.MaxAttributes then
              p += s"$at.attributes: more than ${Bounds.MaxAttributes}"
            e.attributes.toVector.sortBy(_._1).foreach { (k, v) =>
              if k == null || k.isEmpty || utf8(k) > Bounds.MaxAttributeNameBytes then
                p += s"$at.attributes: a name is empty or over ${Bounds.MaxAttributeNameBytes} bytes"
              if v == null || utf8(v) > Bounds.MaxAttributeValueBytes then
                p +=
                  s"$at.attributes: a value is over ${Bounds.MaxAttributeValueBytes} bytes"
            }
            if !SnapshotLabel.isValidSet(e.provenance.snapshot) then
              p += s"$at.provenance.snapshot: not a snapshot label or label set"
          }
          val found = p.result()
          if found.nonEmpty then Left(StorageError.Invalid("evidence bundle", found)) else Right(())

  private def sameDeployment(layout: LedgerLayout, s3: RuntimeKeys): Either[StorageError, Unit] =
    if layout.environment != s3.environment then
      Left(
        StorageError.ScopeMismatch(
          "evidence bundle deployment (environment)",
          layout.environment.wire,
          s3.environment.wire
        )
      )
    else if layout.runScope != s3.runScope then
      Left(
        StorageError.ScopeMismatch(
          "evidence bundle deployment (runScope)",
          layout.runScope.wire,
          s3.runScope.wire
        )
      )
    else Right(())

  /** The exact bytes stored in S3 for a bundle: core's JSON, text included. */
  def objectBytes(b: EvidenceBundle): Array[Byte] = WireCodec.encode(b).getBytes(UTF_8)

  /** Records one bundle for the session `sessionId`: the full JSON in ordinary S3 and the index
    * item in the table. Every check (core validation, bounds, the S3 object size, the item against
    * the port's 400 KB limit, the deployment of both layouts) runs before the first write,
    * including the scope claims.
    */
  def record(
      store: DynamoStore,
      objects: ObjectStore,
      layout: LedgerLayout,
      s3: RuntimeKeys,
      sessionId: String,
      bundle: EvidenceBundle
  ): Either[StorageError, BundleReport] =
    for
      _ <- sameDeployment(layout, s3)
      _ <- Either.cond(
        QuerySessions.isSessionId(sessionId),
        (),
        StorageError.InvalidArgument(
          s"malformed session ID ${ObjectStoreRules.show(sessionId)}"
        )
      )
      _ <- check(bundle)
      bytes = objectBytes(bundle)
      _ <- Either.cond(
        bytes.length.toLong <= Bounds.MaxBundleBytes,
        (),
        StorageError.TooLarge("evidence bundle bytes", bytes.length.toLong, Bounds.MaxBundleBytes)
      )
      ref <- s3.evidenceBundle(bundle.bundleId)
      table <- layout.evidenceBundleTable
      rec = BundleRecord(
        stripText(bundle),
        sessionId,
        ref.uri,
        ObjectHash.of(bytes),
        bytes.length.toLong,
        layout.runScope,
        layout.environment
      )
      item = rec.toItem
      _ <- DynamoRules.checkItem(table, item, store.limits)
      indexRecords = EvidenceIndex.recordsFor(rec)
      _ <- EvidenceIndex.checkBeforeWrite(store, table, indexRecords)
      dynamoScope <- LedgerScope.verifyOrClaimIn(
        store,
        table,
        layout.environment,
        layout.runScope
      )
      s3Scope <- TargetScope.verifyOrClaim(objects, s3, RuntimeZone.Reports)
      put <- objects.putIfAbsent(ref, bytes, "application/json", Map.empty)
      stored <- writeItem(store, table, item)
      indexed <- EvidenceIndex.write(store, table, indexRecords)
    yield BundleReport(table.name, ref.uri, dynamoScope, s3Scope, outcomeOf(put), stored, indexed)

  private def outcomeOf(put: PutOutcome): DynamoLoadOutcome = put match
    case PutOutcome.Created(_) => DynamoLoadOutcome.Created
    case PutOutcome.Unchanged(_) => DynamoLoadOutcome.Unchanged

  private def writeItem(
      store: DynamoStore,
      table: TableDef,
      item: DynamoItem
  ): Either[StorageError, DynamoLoadOutcome] =
    val id = item.str(PartitionKey).getOrElse("")
    val where = s"dynamodb://${table.name}/$id"
    store.putIfAbsent(table, item).flatMap {
      case WriteResult.Applied(_) => Right(DynamoLoadOutcome.Created)
      case WriteResult.ConditionFailed(Some(existing)) if existing == item =>
        Right(DynamoLoadOutcome.Unchanged)
      case WriteResult.ConditionFailed(Some(existing)) =>
        Left(StorageError.ConflictingContent(where, existing.contentHash, item.contentHash))
      case WriteResult.ConditionFailed(None) =>
        Left(StorageError.IntegrityFailure(s"$where: a conditional put failed with no item"))
    }

  private def decode(
      item: DynamoItem,
      layout: LedgerLayout,
      table: TableDef
  ): Either[StorageError, BundleRecord] =
    BundleRecord.fromItem(item).flatMap { r =>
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

  /** The index record of a bundle, or `None`. A malformed stored item is an error, never skipped.
    */
  def getRecord(
      store: DynamoStore,
      layout: LedgerLayout,
      bundleId: String
  ): Either[StorageError, Option[BundleRecord]] =
    for
      _ <- Either.cond(
        BundleId.isValid(bundleId),
        (),
        StorageError.InvalidArgument(s"malformed bundle ID ${ObjectStoreRules.show(bundleId)}")
      )
      table <- layout.evidenceBundleTable
      found <- store.get(table, key(bundleId))
      record <- found match
        case None => Right(None)
        case Some(item) => decode(item, layout, table).map(Some(_))
    yield record

  /** The full bundle, text included, or `None` when no record exists. The S3 object must be where
    * this deployment puts it, must have exactly the recorded size and SHA-256, and must decode to a
    * bundle that passes core's validator, has the same bundle ID, and carries the same evidence IDs
    * and text hashes as the index record. Any disagreement is an `IntegrityFailure`.
    */
  def load(
      store: DynamoStore,
      objects: ObjectStore,
      layout: LedgerLayout,
      s3: RuntimeKeys,
      bundleId: String
  ): Either[StorageError, Option[EvidenceBundle]] =
    loadRecorded(store, objects, layout, s3, bundleId).map(_.map(_._2))

  /** As [[load]], with the index record the bundle was checked against (the evidence index needs
    * the recording session and query).
    */
  private[dynamodb] def loadRecorded(
      store: DynamoStore,
      objects: ObjectStore,
      layout: LedgerLayout,
      s3: RuntimeKeys,
      bundleId: String
  ): Either[StorageError, Option[(BundleRecord, EvidenceBundle)]] =
    for
      _ <- sameDeployment(layout, s3)
      found <- getRecord(store, layout, bundleId)
      out <- found match
        case None => Right(None)
        case Some(rec) => loadObject(objects, s3, rec).map(b => Some((rec, b)))
    yield out

  private def loadObject(
      objects: ObjectStore,
      s3: RuntimeKeys,
      rec: BundleRecord
  ): Either[StorageError, EvidenceBundle] =
    for
      ref <- s3.evidenceBundle(rec.bundleId)
      _ <- Either.cond(
        ref.uri == rec.location,
        (),
        StorageError.IntegrityFailure(
          s"evidence bundle ${ObjectStoreRules.show(rec.bundleId)} points at an unexpected location"
        )
      )
      got <- objects.get(ref, Bounds.MaxBundleBytes)
      obj <- got.toRight(StorageError.NotFound(ref.uri))
      _ <- Either.cond(
        obj.bytes.length.toLong == rec.sizeBytes && ObjectHash.of(obj.bytes) == rec.bundleHash,
        (),
        StorageError.IntegrityFailure(
          s"${ref.uri}: the stored bytes do not match the recorded size and hash"
        )
      )
      bundle <- WireCodec
        .decode[EvidenceBundle](new String(obj.bytes, UTF_8))
        .left
        .map(es => StorageError.Invalid("evidence bundle object", es.map(_.toString)))
      _ <- Either.cond(
        stripText(bundle) == rec.bundle,
        (),
        StorageError.IntegrityFailure(
          s"${ref.uri}: the object and the index record describe different evidence"
        )
      )
    yield bundle
