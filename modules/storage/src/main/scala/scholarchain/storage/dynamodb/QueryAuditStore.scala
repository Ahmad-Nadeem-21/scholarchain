package scholarchain.storage.dynamodb

import java.nio.charset.StandardCharsets.UTF_8

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{ContentHash, QueryId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{QueryAudit, RunScope}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** The QueryAudit item of one session, as a typed value. `toItem` and `fromItem` are inverse;
  * `fromItem` accepts exactly the attributes `toItem` writes.
  *
  * The audit is stored as core's own JSON in one string attribute (`auditJson`), so the stored
  * shape cannot drift from the core wire contract (`query-audit-v1`), plus a few plain attributes
  * that make the item checkable without parsing (`queryId`, `planHash`, `auditHash`). It holds
  * hashes and identifiers only; core's contract has no field for answer text or prompts.
  *
  * @param expiresAt
  *   epoch seconds, copied from the session ([[QueryAudits]] explains why)
  * @param createdAt
  *   the `createdAt` of the session incarnation this audit belongs to, epoch seconds. It is carried
  *   only in the sort key (`audit#v1#<createdAt>`), not as a separate attribute
  */
final case class AuditRecord(
    audit: QueryAudit,
    sessionId: String,
    runScope: RunScope,
    environment: DeploymentEnvironment,
    expiresAt: Long,
    createdAt: Long
):
  /** The exact JSON stored, which is core's encoding of the audit. */
  def json: String = WireCodec.encode(audit)

  def toItem: DynamoItem =
    import AttrValue.S
    val text = json
    DynamoItem(
      Map(
        QuerySessions.PartitionKey -> S(sessionId),
        QuerySessions.SortKey -> S(QueryAudits.sortKeyFor(createdAt)),
        "recordVersion" -> S(QueryAudits.Version),
        "runScope" -> S(runScope.wire),
        "environment" -> S(environment.wire),
        "queryId" -> S(audit.queryId),
        "planHash" -> S(audit.planHash),
        "auditHash" -> S(ContentHash.of(text)),
        "auditJson" -> S(text),
        QuerySessions.TtlAttribute -> AttrValue.n(expiresAt)
      )
    )

object AuditRecord:
  def fromItem(item: DynamoItem): Either[StorageError, AuditRecord] =
    val r = new ItemReader(item, QueryAudits.attributeNames)
    val sessionId = r.text(QuerySessions.PartitionKey)
    val sk = r.text(QuerySessions.SortKey)
    val recordVersion = r.text("recordVersion")
    val scopeText = r.text("runScope")
    val envText = r.text("environment")
    val queryId = r.text("queryId")
    val planHash = r.text("planHash")
    val auditHash = r.text("auditHash")
    val json = r.text("auditJson")
    val expiresAt = r.whole(QuerySessions.TtlAttribute)

    if sessionId.nonEmpty && !QuerySessions.isSessionId(sessionId) then
      r.problem(s"sessionId: ${r.show(sessionId)} is not a query session ID")
    val generation = QueryAudits.generationOf(sk)
    if sk.nonEmpty && generation.isEmpty then
      r.problem(s"sk: ${r.show(sk)} is not ${QueryAudits.AuditSort}#<session createdAt>")
    if recordVersion.nonEmpty && recordVersion != QueryAudits.Version then
      r.problem(s"recordVersion: ${r.show(recordVersion)} is not ${QueryAudits.Version}")
    val scope = RunScope.parse(scopeText).toOption
    if scopeText.nonEmpty && scope.isEmpty then
      r.problem(s"runScope: ${r.show(scopeText)} is not bounded or full")
    val env = DeploymentEnvironment.values.find(_.wire == envText)
    if envText.nonEmpty && env.isEmpty then
      r.problem(
        s"environment: ${r.show(envText)} is not " +
          DeploymentEnvironment.values.map(_.wire).mkString(" or ")
      )
    if planHash.nonEmpty && !ContentHash.isValid(planHash) then
      r.problem("planHash: not a sha256 content hash")
    if queryId.nonEmpty && !QueryId.isValid(queryId) then
      r.problem("queryId: not a core incarnation query ID (qi:v1:...)")
    if auditHash.nonEmpty && !ContentHash.isValid(auditHash) then
      r.problem("auditHash: not a sha256 content hash")
    if json.nonEmpty && auditHash.nonEmpty && ContentHash.of(json) != auditHash then
      r.problem("auditJson: does not match auditHash")

    // Only a clean envelope is worth decoding: core's decoder runs its validator on the audit.
    val audit =
      if r.problems.nonEmpty || json.isEmpty then None
      else
        WireCodec.decode[QueryAudit](json) match
          case Left(es) =>
            es.foreach(e => r.problem(s"auditJson: ${e.toString}"))
            None
          case Right(a) =>
            if a.sessionId != Some(sessionId) then
              r.problem("auditJson: sessionId differs from the item key")
            if a.queryId != queryId then r.problem("auditJson: queryId differs from the item")
            if a.planHash != planHash then r.problem("auditJson: planHash differs from the item")
            if WireCodec.encode(a) != json then
              r.problem("auditJson: is not the canonical encoding of the audit")
            Some(a)

    val problems = r.problems
    if problems.nonEmpty || audit.isEmpty then
      Left(StorageError.Invalid("query audit item", problems))
    else Right(AuditRecord(audit.get, sessionId, scope.get, env.get, expiresAt, generation.get))

/** The QueryAudit of a session, stored beside it.
  *
  * Placement. Same table and same partition as the session ([[QuerySessions]]), its own sort key
  * `audit#v1#<createdAt>` ([[sortKeyFor]]; the session is `session`), where `<createdAt>` is the
  * decimal epoch-second `createdAt` stored in the session item of the incarnation being audited.
  * The sort key is a free string in the table (Terraform declares `sk` as type S), so no table,
  * index or permission change is needed. Access patterns, no scan and no index: one
  * `GetItem(sessionId, "session")` then `GetItem(sessionId, "audit#v1#<createdAt>")`, and one
  * conditional `PutItem`. The audit is looked up by the session ID only.
  *
  * Incarnations. The session ID is a function of (principal, Idempotency-Key). After the session
  * expires, `QuerySessions.begin` may start a new incarnation under the same ID (new `createdAt`).
  * Each incarnation has its own audit item, so the first incarnation's audit never conflicts with
  * the second's. Items written under the older bare `audit#v1` key are no longer read or written;
  * they carry the session's TTL and expire with it (no cleanup action).
  *
  * Order. The audit is written after the session is terminal (ANSWERED or FAILED), never before.
  * Reason: every cross-check below compares the audit with what the session finally recorded (plan
  * reference, answer reference). Writing earlier would let an audit describe an outcome the session
  * may never reach, and a write-once item could not be corrected. A session that has no plan
  * reference (a request that failed before planning) has nothing to audit and is refused.
  *
  * Write-once per incarnation. One `PutItem` with `attribute_not_exists(sessionId)` on the
  * generation-scoped key. The same audit again for the same incarnation is `Unchanged` (no write);
  * a different audit for the same incarnation is `ConflictingContent` and the stored one is never
  * changed. The only clock value in the item is the session's `expiresAt`, which is fixed per
  * incarnation, so equality is exact.
  *
  * Cross-checks (all before the write; a failure writes nothing):
  *   - core validation of the audit, and storage bounds (below);
  *   - `audit.sessionId` is present and equals the session ID; the session is live (not expired);
  *   - the session is ANSWERED or FAILED and has a plan reference;
  *   - `audit.queryId` and `audit.planHash` equal the session's `PlanRef`;
  *   - ANSWERED: `audit.answerHash`, `audit.evidenceBundleId` and `audit.verificationStatus` equal
  *     the `AnswerRef`'s, and every `audit.evidenceIds` entry is an evidence ID of that recorded
  *     bundle;
  *   - FAILED: the session holds no answer, so `audit.answerHash` must be absent, and the audit
  *     must say why in `abstentionReason` (core already requires an outcome; storage makes the
  *     reason explicit). The session's `failureCode` stays on the session; the audit does not copy
  *     it.
  *
  * Size. The item is the audit JSON plus a few short attributes. Bounds refuse an audit that could
  * be large ([[Bounds]]); then the item is checked against the port's item limit (400 KB by
  * default), and an over-size item is `TooLarge`. Nothing is truncated.
  *
  * Retention. The item carries the session's `expiresAt` as its TTL attribute, so it lives as long
  * as its incarnation. Because the key is generation-scoped, an audit that outlives its session
  * (DynamoDB deletes expired items late) cannot conflict with the next incarnation's audit.
  * Consequence, to be decided by a human if longer audit retention is needed: this audit is not a
  * durable archive. Durable audit evidence is the evidence bundle table (no TTL) and the answer
  * object in ordinary S3.
  *
  * Read. [[getAudit]] reads the session item first and uses its `createdAt` to pick the audit of
  * the live generation. An expired or missing session reads as no audit (the session's own
  * `expiresAt <= now` rule), so an audit of an earlier incarnation is never returned.
  */
object QueryAudits:
  /** The prefix of every audit sort key. The full key is [[sortKeyFor]]. */
  val AuditSort: String = "audit#v1"
  val Version: String = "dynamodb-query-audit-v1"

  /** ScholarChain bounds on one audit. Over a bound the audit is refused whole, never cut. */
  object Bounds:
    val MaxResearchers: Int = 64
    val MaxEvidenceIds: Int = 128
    val MaxMetricVersions: Int = 16
    val MaxReasonBytes: Int = 1024

  private val Names: Set[String] = Set(
    QuerySessions.PartitionKey,
    QuerySessions.SortKey,
    "recordVersion",
    "runScope",
    "environment",
    "queryId",
    "planHash",
    "auditHash",
    "auditJson",
    QuerySessions.TtlAttribute
  )

  private[dynamodb] def attributeNames: Set[String] = Names

  /** `audit#v1#<createdAt>`: the sort key of the audit of the session incarnation created at
    * `createdAt` (epoch seconds, as stored in the session item).
    */
  def sortKeyFor(createdAt: Long): String = s"$AuditSort#$createdAt"

  /** The generation in a sort key written by [[sortKeyFor]], or `None` for any other text. */
  private[dynamodb] def generationOf(sk: String): Option[Long] =
    val prefix = AuditSort + "#"
    if !sk.startsWith(prefix) then None
    else
      val digits = sk.substring(prefix.length)
      if digits.nonEmpty && digits.length <= 18 && digits.forall(c => c >= '0' && c <= '9') &&
        sortKeyFor(digits.toLong) == sk
      then Some(digits.toLong)
      else None

  def key(sessionId: String, createdAt: Long): ItemKey =
    ItemKey(sessionId, Some(sortKeyFor(createdAt)))

  private def where(table: TableDef, sessionId: String): String =
    s"dynamodb://${table.name}/$sessionId#audit"

  private def utf8(s: String): Int = s.getBytes(UTF_8).length

  /** Core's validation plus the storage bounds. */
  def check(a: QueryAudit): Either[StorageError, Unit] =
    if a == null then Left(StorageError.InvalidArgument("query audit is missing"))
    else
      Validation.validate(a) match
        case Left(es) => Left(StorageError.Invalid("query audit", es.map(_.toString)))
        case Right(_) =>
          val p = Vector.newBuilder[String]
          if a.researcherIds.size > Bounds.MaxResearchers then
            p += s"researcherIds: more than ${Bounds.MaxResearchers}"
          if a.evidenceIds.size > Bounds.MaxEvidenceIds then
            p += s"evidenceIds: more than ${Bounds.MaxEvidenceIds}"
          if a.metricVersions.size > Bounds.MaxMetricVersions then
            p += s"metricVersions: more than ${Bounds.MaxMetricVersions}"
          if !QueryId.isValid(a.queryId) then
            p += "queryId: not a core incarnation query ID (qi:v1:...)"
          a.abstentionReason.foreach(x =>
            if utf8(x) > Bounds.MaxReasonBytes then
              p += s"abstentionReason: over ${Bounds.MaxReasonBytes} bytes"
          )
          if !scholarchain.core.ids.SnapshotLabel.isValidSet(a.provenance.snapshot) then
            p += "provenance.snapshot: not a snapshot label or label set"
          val found = p.result()
          if found.nonEmpty then Left(StorageError.Invalid("query audit", found)) else Right(())

  private def invalid(text: String): StorageError =
    StorageError.Invalid("query audit", Vector(text))

  /** Writes the audit of a terminal session, once. See [[QueryAudits]] for every rule.
    *
    * @param now
    *   the caller's clock, epoch seconds (the session's expiry test)
    * @return
    *   `Created` when this call wrote the item, `Unchanged` when exactly this audit was already
    *   stored
    */
  def recordAudit(
      store: DynamoStore,
      layout: LedgerLayout,
      sessionId: String,
      audit: QueryAudit,
      now: Long
  ): Either[StorageError, DynamoLoadOutcome] =
    for
      _ <- check(audit)
      _ <- Either.cond(
        audit.sessionId.contains(sessionId),
        (),
        invalid("sessionId: must be present and equal to the session being audited")
      )
      table <- layout.querySessionTable
      lookup <- QuerySessions.get(store, layout, sessionId, now)
      session <- lookup match
        case SessionLookup.Live(r) => Right(r)
        case SessionLookup.Expired(r) =>
          Left(StorageError.StaleState(where(table, sessionId), "an unexpired session", "expired"))
        case SessionLookup.NotFound => Left(StorageError.NotFound(where(table, sessionId)))
      _ <- Either.cond(
        session.status.isTerminal,
        (),
        invalid(
          s"the session is ${session.status.wire}; an audit is written after ANSWERED or FAILED"
        )
      )
      plan <- session.plan.toRight(invalid("the session has no plan, so there is nothing to audit"))
      _ <- Either.cond(
        audit.queryId == plan.queryId,
        (),
        invalid("queryId: differs from the session's plan")
      )
      _ <- Either.cond(
        audit.planHash == plan.planHash,
        (),
        invalid("planHash: differs from the session's plan")
      )
      _ <- session.answer match
        case Some(ref) => checkAnswered(store, layout, audit, ref)
        case None => checkFailed(audit)
      rec = AuditRecord(
        audit,
        sessionId,
        layout.runScope,
        layout.environment,
        session.expiresAt,
        session.createdAt
      )
      item = rec.toItem
      _ <- DynamoRules.checkItem(table, item, store.limits)
      out <- store.putIfAbsent(table, item).flatMap {
        case WriteResult.Applied(_) => Right(DynamoLoadOutcome.Created)
        case WriteResult.ConditionFailed(Some(existing)) if existing == item =>
          Right(DynamoLoadOutcome.Unchanged)
        case WriteResult.ConditionFailed(Some(existing)) =>
          Left(
            StorageError.ConflictingContent(
              where(table, sessionId),
              existing.contentHash,
              item.contentHash
            )
          )
        case WriteResult.ConditionFailed(None) =>
          Left(
            StorageError.IntegrityFailure(
              s"${where(table, sessionId)}: a conditional put failed with no item"
            )
          )
      }
    yield out

  private def checkAnswered(
      store: DynamoStore,
      layout: LedgerLayout,
      audit: QueryAudit,
      ref: AnswerRef
  ): Either[StorageError, Unit] =
    val problems = Vector(
      Option.unless(audit.answerHash.contains(ref.answerHash))(
        "answerHash: differs from the session's answer"
      ),
      Option.unless(audit.evidenceBundleId.contains(ref.bundleId))(
        "evidenceBundleId: differs from the session's answer"
      ),
      Option.unless(audit.verificationStatus.contains(ref.verification))(
        "verificationStatus: differs from the session's answer"
      )
    ).flatten
    if problems.nonEmpty then Left(StorageError.Invalid("query audit", problems))
    else
      EvidenceBundles.getRecord(store, layout, ref.bundleId).flatMap {
        case None =>
          Left(
            StorageError.NotFound(s"evidence bundle ${ObjectStoreRules.show(ref.bundleId)}")
          )
        case Some(bundle) =>
          val known = bundle.evidenceIds.toSet
          val unknown = audit.evidenceIds.filterNot(known.contains)
          if unknown.isEmpty then Right(())
          else
            Left(
              StorageError.Invalid(
                "query audit",
                unknown.map(id =>
                  s"evidenceIds: ${ObjectStoreRules.show(id)} is not in the session's bundle"
                )
              )
            )
      }

  private def checkFailed(audit: QueryAudit): Either[StorageError, Unit] =
    val problems = Vector(
      Option.when(audit.answerHash.isDefined)(
        "answerHash: the session failed and holds no answer"
      ),
      Option.when(audit.abstentionReason.isEmpty)(
        "abstentionReason: a failed session's audit must say why there is no answer"
      )
    ).flatten
    if problems.isEmpty then Right(()) else Left(StorageError.Invalid("query audit", problems))

  /** The audit of the live incarnation of a session, or `None` when there is none (never written,
    * or the session is expired or gone). The session item is read first for its `createdAt`. An
    * expired item is treated as absent, with the session's own rule (`expiresAt <= now`). A
    * malformed stored item, or one whose key and content disagree, or one from another environment
    * or run scope, is an error and never skipped.
    */
  def getAudit(
      store: DynamoStore,
      layout: LedgerLayout,
      sessionId: String,
      now: Long
  ): Either[StorageError, Option[QueryAudit]] =
    for
      _ <- Either.cond(
        QuerySessions.isSessionId(sessionId),
        (),
        StorageError.InvalidArgument(s"malformed session ID ${ObjectStoreRules.show(sessionId)}")
      )
      _ <- Either.cond(
        now >= 0 && now <= QuerySessions.Bounds.MaxEpochSeconds,
        (),
        StorageError.InvalidArgument("now is not epoch seconds in a sane range")
      )
      table <- layout.querySessionTable
      lookup <- QuerySessions.get(store, layout, sessionId, now)
      found <- lookup match
        case SessionLookup.Live(session) =>
          store.get(table, key(sessionId, session.createdAt))
        case _ => Right(None) // expired or gone: no audit, as for the session
      out <- found match
        case None => Right(None)
        case Some(item) =>
          AuditRecord.fromItem(item).flatMap { r =>
            if r.sessionId != sessionId then
              Left(
                StorageError.IntegrityFailure(
                  s"${where(table, sessionId)}: the stored item belongs to another session"
                )
              )
            else if r.environment != layout.environment then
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
            else if now >= r.expiresAt then Right(None)
            else Right(Some(r.audit))
          }
    yield out
