package scholarchain.storage.dynamodb

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{
  IdSyntax,
  MentionId,
  ResearcherId,
  SnapshotLabel,
  SourceAuthorKey,
  WorkId
}
import scholarchain.core.model.{MatchDecision, MatchOutcome, RunScope}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError

/** Which member of the decided pair an EntityLinkCache item is stored under. */
enum LinkSide(val wire: String):
  /** Stored under the decision's `sourceId`. */
  case Source extends LinkSide("source")

  /** Stored under the other member, so a lookup by either member is one partition read. */
  case Peer extends LinkSide("peer")

/** The answer of a single-pair [[EntityLinkCache.lookup]]. Two cases, deliberately not an `Option`
  * of a decision and not a nullable outcome:
  *   - `NotCached`: the cache holds nothing for the pair under that policy version. It carries no
  *     outcome and no confidence. It is NOT a REJECTED decision and NOT "no link".
  *   - `Cached(record)`: a stored decision, with any of the four outcomes. A REJECTED decision is a
  *     `Cached`, because "these records are not the same" is something entity resolution decided
  *     and recorded, not an absence of knowledge.
  *
  * There is no accessor that turns `NotCached` into an outcome, so a caller has to match on the two
  * cases and cannot read absence as REJECTED.
  */
enum LinkLookup:
  case NotCached
  case Cached(record: LinkRecord)

  /** The stored record, or `None` when nothing is cached. `None` is "not cached", not "no link". */
  def cachedRecord: Option[LinkRecord] = this match
    case NotCached => None
    case Cached(r) => Some(r)

/** The EntityLinkCache table: the entity-resolution decisions the runtime reads when it must show
  * why two records were (or were not) treated as the same.
  *
  * What it holds. Entity resolution decides pairs: two works or two author mentions
  * ([[MatchDecision]] with both members as candidate IDs and the canonically smaller one as
  * `sourceId`). Any decision with exactly one candidate besides `sourceId` fits, for example a
  * mention decided against one researcher. The cache stores each such decision as core defines it,
  * with all four outcomes (ACCEPTED, REJECTED, UNRESOLVED, CONFLICT) kept distinct. It never
  * resolves, merges or collapses outcomes.
  *
  * Access patterns, and the keys that serve them (no scan, no secondary index):
  *   1. the decision for a given pair and policy version: `GetItem(entityId = A, sk = policy#B)`;
  *   2. every decision that involves one record, for one policy version or all of them:
  *      `Query(entityId = A, sk begins_with policy#)` or `Query(entityId = A)`.
  *
  * Pattern 2 must work for both members of a pair, so each decision is stored as two items: the
  * `source` item under the smaller member and the `peer` item under the other one. They are written
  * in that order by two independent conditional puts with the same deterministic content (apart
  * from `entityId`, `sk` and `side`); a crash between them leaves one item, and a rerun writes the
  * other. A store that offers [[AtomicPairWrite]] (the SDK adapter, with `TransactWriteItems`)
  * writes a fresh pair in one transaction first; when an item already exists it writes nothing and
  * the two conditional puts decide as above, so the repair and conflict rules do not change. This
  * is deliberate denormalisation instead of a global secondary index: it costs one more small item
  * per decision, needs no index in Terraform, and keeps every read strongly consistent (a GSI read
  * is eventually consistent). It is not a second source of truth, because the durable source of
  * every decision is entity resolution's own output in ordinary S3.
  *
  * Keys: partition `entityId` (S, a core work ID, mention ID, source author key or researcher ID),
  * sort `sk` (S, `<policyVersion>#<otherMemberId>`). A policy version is a version token, which has
  * no `#`, so the first `#` ends the version. A new policy version never overwrites an older one.
  * No `runScope` in any key (D-05); the table name carries it and each table has a scope item.
  *
  * TTL: none. The table is a read-optimised projection, but it is the only place the runtime reads
  * identity-match evidence from, so an expiring item would silently turn an answered question into
  * "unknown". Items never go stale: a key contains the policy version, so a decision is immutable.
  * Retiring a policy version is a deletion plan a human approves, not an expiry.
  *
  * Idempotency and conflicts. Every write is `attribute_not_exists(entityId)`. Under one key
  * (entity, policy version, other member):
  *   - the same decision again is `Unchanged`, even from another run or at another time: the
  *     comparison ignores `decidedAt` and `provRunId` (when and by which run the decision was
  *     made), and the stored item, with its original run and time, is kept;
  *   - a different decision (outcome, target, confidence, features, rules, reason codes, input
  *     digest, snapshot or any other attribute) is a `ConflictingContent` error and the stored item
  *     is left untouched. A changed decision must be published under a new policy version.
  */
object EntityLinkCache:
  val LogicalName: String = "entity-link-cache"
  val PartitionKey: String = "entityId"
  val SortKey: String = "sk"
  val Schema: KeySchema = KeySchema(PartitionKey, Some(SortKey))
  val Version: String = "dynamodb-entity-link-v1"

  /** Format bounds (the 400 KB item limit is enforced separately by the port). */
  val MaxFeatures: Int = 64
  val MaxRulesFired: Int = 32
  val MaxReasonCodes: Int = 32

  /** Attributes that say when and by which run a decision was made; they are not part of what the
    * decision is, so they are ignored when two items are compared.
    */
  private val ProvenanceOnly: Set[String] = Set("decidedAt", "provRunId")

  private val Names: Set[String] = Set(
    PartitionKey,
    SortKey,
    "recordVersion",
    "side",
    "runScope",
    "environment",
    "sourceId",
    "targetId",
    "candidateIds",
    "features",
    "rulesFired",
    "decision",
    "confidence",
    "reasonCodes",
    "policyVersion",
    "decidedAt"
  ) ++ ProvenanceAttrs.Full

  private[dynamodb] def attributeNames: Set[String] = Names

  def sortKey(policyVersion: String, otherMemberId: String): String =
    s"$policyVersion#$otherMemberId"

  /** True for a core ID of a kind entity resolution decides about, or a source author key. */
  def isMember(id: String): Boolean =
    WorkId.isValid(id) || MentionId.isValid(id) || SourceAuthorKey.isValid(id) ||
      ResearcherId.isValid(id)

  /** Checks that a decision can be cached and returns the other member of its pair. Core's own
    * validation runs first (confidence range, finite features, at least one reason code, a target
    * for ACCEPTED and REJECTED, provenance). On top of it the cache requires exactly one candidate
    * besides `sourceId` (entity resolution's pairwise decisions, `candidateIds` = both members, and
    * a mention decided against one researcher both fit) and refuses an undecided outcome that names
    * a target. A decision with several other candidates has no single key and is refused.
    */
  def check(d: MatchDecision): Either[StorageError, String] =
    val problems = Vector.newBuilder[String]
    Validation.validate(d).left.foreach(es => problems ++= es.map(_.toString))
    if problems.result().isEmpty then
      val others = d.candidateIds.filterNot(_ == d.sourceId)
      if d.candidateIds.distinct.size != d.candidateIds.size || others.size != 1 then
        problems += "candidateIds: a cached decision has exactly one candidate besides sourceId"
      else
        val peer = others.head
        if !isMember(d.sourceId) then problems += "sourceId: is not a known ID kind"
        if !isMember(peer) then problems += "candidateIds: the other member is not a known ID kind"
        val decided = d.decision == MatchOutcome.Accepted || d.decision == MatchOutcome.Rejected
        if decided && !d.targetId.contains(peer) then
          problems += "targetId: must be the other member of the pair"
        if !decided && d.targetId.nonEmpty then
          problems += s"targetId: ${d.decision.wire} must not name a target"
      if !IdSyntax.isVersionToken(d.policyVersion) then
        problems += "policyVersion: not a version token"
      if !SnapshotLabel.isValidSet(d.provenance.snapshot) then
        problems += "provenance.snapshot: not a snapshot label or label set"
      if d.features.size > MaxFeatures then problems += s"features: more than $MaxFeatures"
      if d.rulesFired.size > MaxRulesFired then problems += s"rulesFired: more than $MaxRulesFired"
      if d.reasonCodes.size > MaxReasonCodes then
        problems += s"reasonCodes: more than $MaxReasonCodes"
    val found = problems.result()
    if found.nonEmpty then Left(StorageError.Invalid("entity link decision", found))
    else Right(d.candidateIds.find(_ != d.sourceId).get)

  /** The cache key for `entityId` and the pair's other member under a policy version. */
  def key(entityId: String, otherMemberId: String, policyVersion: String): ItemKey =
    ItemKey(entityId, Some(sortKey(policyVersion, otherMemberId)))

  private def comparable(item: DynamoItem): Map[String, AttrValue] =
    item.attributes -- ProvenanceOnly

  /** What recording a decision did. */
  final case class Report(
      table: String,
      targetScope: LedgerScope.Result,
      source: DynamoLoadOutcome,
      peer: DynamoLoadOutcome
  ):
    /** `Created` when either item was written, otherwise `Unchanged`. */
    def outcome: DynamoLoadOutcome =
      if source == DynamoLoadOutcome.Created || peer == DynamoLoadOutcome.Created then
        DynamoLoadOutcome.Created
      else DynamoLoadOutcome.Unchanged

  /** Records one decision (both items). Nothing is written until the decision is valid and the
    * table's scope is verified or claimed. See the object comment for the conflict rule.
    */
  def record(
      store: DynamoStore,
      layout: LedgerLayout,
      decision: MatchDecision
  ): Either[StorageError, Report] =
    for
      _ <- check(decision)
      table <- layout.entityLinkCacheTable
      source = LinkRecord(LinkSide.Source, layout.runScope, layout.environment, decision)
      peer = LinkRecord(LinkSide.Peer, layout.runScope, layout.environment, decision)
      // both items are checked against the port's limits before anything is written
      _ <- DynamoRules.checkItem(table, source.toItem, store.limits)
      _ <- DynamoRules.checkItem(table, peer.toItem, store.limits)
      claim <- LedgerScope.verifyOrClaimIn(store, table, layout.environment, layout.runScope)
      // D-19 item 2: a store that can write the pair as one transaction does so first. It writes
      // both items or neither. When it reports that an item already exists (nothing written), or
      // the store has no such capability, the two conditional puts below run unchanged: they
      // classify each item (identical, a missing side to repair, or a conflict).
      atomic <- store match
        case a: AtomicPairWrite => a.putPairIfAbsent(table, source.toItem, peer.toItem)
        case _ => Right(false)
      report <-
        if atomic then
          Right(Report(table.name, claim, DynamoLoadOutcome.Created, DynamoLoadOutcome.Created))
        else
          for
            s <- write(store, table, source)
            p <- write(store, table, peer)
          yield Report(table.name, claim, s, p)
    yield report

  private def write(
      store: DynamoStore,
      table: TableDef,
      record: LinkRecord
  ): Either[StorageError, DynamoLoadOutcome] =
    val item = record.toItem
    store.putIfAbsent(table, item).flatMap {
      case WriteResult.Applied(_) => Right(DynamoLoadOutcome.Created)
      case WriteResult.ConditionFailed(Some(existing))
          if comparable(existing) == comparable(item) =>
        Right(DynamoLoadOutcome.Unchanged)
      case WriteResult.ConditionFailed(Some(existing)) =>
        Left(
          StorageError.ConflictingContent(
            s"dynamodb://${table.name}/${record.entityId}/${record.sort}",
            existing.contentHash,
            item.contentHash
          )
        )
      case WriteResult.ConditionFailed(None) =>
        Left(
          StorageError.IntegrityFailure(
            s"dynamodb://${table.name}/${record.entityId}/${record.sort}: " +
              "a conditional put failed with no item"
          )
        )
    }

  /** Looks up the decision about the pair (`entityId`, `otherMemberId`) under `policyVersion`.
    * Either member can be asked for. A malformed stored item is an error, never skipped.
    *
    * `LinkLookup.NotCached` means "this cache holds nothing for the pair under this policy
    * version". It does not mean "no link": the pair may be undecided, may not have been written yet
    * (the two items of a decision are written one after the other, so after a crash only one side
    * may exist until the decision is recorded again, [[record]]), or may never have been
    * considered. A decision that two records are NOT the same is a stored outcome,
    * `LinkLookup.Cached` holding a REJECTED decision, and is never absence. A caller that needs "no
    * link" must read a REJECTED record; it must never infer it from `NotCached`.
    */
  def lookup(
      store: DynamoStore,
      layout: LedgerLayout,
      entityId: String,
      otherMemberId: String,
      policyVersion: String
  ): Either[StorageError, LinkLookup] =
    for
      _ <- checkLookup(entityId, Some(otherMemberId), Some(policyVersion))
      table <- layout.entityLinkCacheTable
      found <- store.get(table, key(entityId, otherMemberId, policyVersion))
      result <- found match
        case None => Right(LinkLookup.NotCached)
        case Some(item) => decode(item, layout, table).map(LinkLookup.Cached(_))
    yield result

  /** Every decision that involves `entityId`, in policy-version then other-member order, for one
    * policy version or for all. Outcomes are returned as stored; nothing is merged. Stops with
    * `TooLarge` when more than `maxItems` exist. An empty result means "nothing is cached for this
    * entity", never "this entity has no links" (see [[lookup]]).
    */
  def decisionsFor(
      store: DynamoStore,
      layout: LedgerLayout,
      entityId: String,
      policyVersion: Option[String],
      maxItems: Int
  ): Either[StorageError, Vector[LinkRecord]] =
    for
      _ <- checkLookup(entityId, None, policyVersion)
      _ <- Either.cond(
        maxItems >= 1,
        (),
        StorageError.InvalidArgument("maxItems must be at least 1")
      )
      table <- layout.entityLinkCacheTable
      items <- DynamoOps.listPartition(
        store,
        table,
        entityId,
        maxItems,
        policyVersion.map(p => SortCondition.BeginsWith(p + "#"))
      )
      records <- items.foldLeft[Either[StorageError, Vector[LinkRecord]]](Right(Vector.empty))(
        (acc, i) => acc.flatMap(v => decode(i, layout, table).map(v :+ _))
      )
    yield records

  private def checkLookup(
      entityId: String,
      other: Option[String],
      policyVersion: Option[String]
  ): Either[StorageError, Unit] =
    val bad = Vector(
      Option.when(!isMember(entityId))("entity ID is not a known ID kind"),
      other.filterNot(isMember).map(_ => "other member is not a known ID kind"),
      policyVersion.filterNot(IdSyntax.isVersionToken).map(_ =>
        "policy version is not a version token"
      )
    ).flatten
    Either.cond(bad.isEmpty, (), StorageError.InvalidArgument(bad.mkString("; ")))

  private def decode(
      item: DynamoItem,
      layout: LedgerLayout,
      table: TableDef
  ): Either[StorageError, LinkRecord] =
    LinkRecord.fromItem(item).flatMap { r =>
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

/** One cached decision as stored under one member of its pair. `toItem` and `fromItem` are inverse;
  * `fromItem` accepts exactly the attributes `toItem` writes, so an item with a missing, extra or
  * mistyped attribute, or a decision that no longer passes [[EntityLinkCache.check]], is refused.
  */
final case class LinkRecord(
    side: LinkSide,
    runScope: RunScope,
    environment: DeploymentEnvironment,
    decision: MatchDecision
):
  /** The other member of the pair, as seen from the smaller one. */
  private def peerId: String = decision.candidateIds.find(_ != decision.sourceId).getOrElse("")

  /** The partition this item is stored under. */
  def entityId: String = side match
    case LinkSide.Source => decision.sourceId
    case LinkSide.Peer => peerId

  /** The member of the pair that is not `entityId`. */
  def otherMemberId: String = side match
    case LinkSide.Source => peerId
    case LinkSide.Peer => decision.sourceId

  def sort: String = EntityLinkCache.sortKey(decision.policyVersion, otherMemberId)

  def toItem: DynamoItem =
    import AttrValue.S
    val d = decision
    DynamoItem(
      Map(
        EntityLinkCache.PartitionKey -> S(entityId),
        EntityLinkCache.SortKey -> S(sort),
        "recordVersion" -> S(EntityLinkCache.Version),
        "side" -> S(side.wire),
        "runScope" -> S(runScope.wire),
        "environment" -> S(environment.wire),
        "sourceId" -> S(d.sourceId),
        "candidateIds" -> AttrValue.L(d.candidateIds.map(S(_))),
        "features" -> AttrValue.M(d.features.map((k, v) => k -> AttrValue.N(BigDecimal(v)))),
        "rulesFired" -> AttrValue.L(d.rulesFired.map(S(_))),
        "decision" -> S(d.decision.wire),
        "confidence" -> AttrValue.N(BigDecimal(d.confidence)),
        "reasonCodes" -> AttrValue.L(d.reasonCodes.map(S(_))),
        "policyVersion" -> S(d.policyVersion),
        "decidedAt" -> S(d.decidedAt)
      ) ++ d.targetId.map("targetId" -> S(_)) ++ ProvenanceAttrs.toAttrs(d.provenance)
    )

object LinkRecord:
  def fromItem(item: DynamoItem): Either[StorageError, LinkRecord] =
    val r = new ItemReader(item, EntityLinkCache.attributeNames)
    val entity = r.text(EntityLinkCache.PartitionKey)
    val sk = r.text(EntityLinkCache.SortKey)
    val version = r.text("recordVersion")
    val sideText = r.text("side")
    val scopeText = r.text("runScope")
    val envText = r.text("environment")
    val sourceId = r.text("sourceId")
    val target = r.optText("targetId")
    val candidates = r.textList("candidateIds")
    val features = r.realMap("features")
    val rules = r.textList("rulesFired")
    val outcomeText = r.text("decision")
    val confidence = r.real("confidence")
    val reasons = r.textList("reasonCodes")
    val policy = r.text("policyVersion")
    val decidedAt = r.text("decidedAt")
    val prov = ProvenanceAttrs.read(r)

    if version.nonEmpty && version != EntityLinkCache.Version then
      r.problem(s"recordVersion: ${r.show(version)} is not ${EntityLinkCache.Version}")
    val side = LinkSide.values.find(_.wire == sideText)
    if sideText.nonEmpty && side.isEmpty then
      r.problem(s"side: ${r.show(sideText)} is not source or peer")
    val scope = RunScope.parse(scopeText).toOption
    if scopeText.nonEmpty && scope.isEmpty then
      r.problem(s"runScope: ${r.show(scopeText)} is not bounded or full")
    val env = DeploymentEnvironment.values.find(_.wire == envText)
    if envText.nonEmpty && env.isEmpty then
      r.problem(
        s"environment: ${r.show(envText)} is not " +
          DeploymentEnvironment.values.map(_.wire).mkString(" or ")
      )
    val outcome = MatchOutcome.values.find(_.wire == outcomeText)
    if outcomeText.nonEmpty && outcome.isEmpty then
      r.problem(s"decision: ${r.show(outcomeText)} is not a match outcome")

    val early = r.problems
    if early.nonEmpty then Left(StorageError.Invalid("entity link item", early))
    else
      val d = MatchDecision(
        sourceId,
        target,
        candidates,
        features,
        rules,
        outcome.get,
        confidence,
        reasons,
        policy,
        decidedAt,
        prov
      )
      val record = LinkRecord(side.get, scope.get, env.get, d)
      val late = Vector.newBuilder[String]
      EntityLinkCache.check(d).left.foreach {
        case StorageError.Invalid(_, ps) => late ++= ps
        case e => late += e.message
      }
      if entity != record.entityId then
        late += s"${EntityLinkCache.PartitionKey}: ${r.show(entity)} does not match the decision"
      if sk != record.sort then
        late += s"${EntityLinkCache.SortKey}: ${r.show(sk)} does not match the decision"
      val found = late.result()
      if found.nonEmpty then Left(StorageError.Invalid("entity link item", found))
      else Right(record)
