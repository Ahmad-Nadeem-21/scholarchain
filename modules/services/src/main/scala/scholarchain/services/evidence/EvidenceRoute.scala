package scholarchain.services.evidence

import scholarchain.core.ids.EvidenceId
import scholarchain.core.model.{EvidenceItem, Provenance}
import scholarchain.services.auth.Permission
import scholarchain.services.http.*
import scholarchain.services.query.QueryErrors
import scholarchain.services.read.StoreReads
import scholarchain.storage.dynamodb.{EvidenceIndex, EvidenceLookup, EvidenceView}

/** JSON shape of one evidence item. The text is cut at `maxContentChars` (never in the middle of a
  * surrogate pair) and says so; the full text stays in the stored bundle.
  */
object EvidenceJson:
  private def opt(v: Option[String]): ujson.Value = v.fold[ujson.Value](ujson.Null)(ujson.Str(_))

  def provenance(p: Provenance): ujson.Value =
    ujson.Obj(
      "sourceDataset" -> p.sourceDataset.toString,
      "sourceRecordId" -> p.sourceRecordId,
      "snapshot" -> p.snapshot,
      "runId" -> p.runId,
      "schemaVersion" -> p.schemaVersion,
      "policyVersion" -> opt(p.policyVersion),
      "promptVersion" -> opt(p.promptVersion),
      "modelVersion" -> opt(p.modelVersion),
      "contentHash" -> opt(p.contentHash)
    )

  def cut(text: String, max: Int): (String, Boolean) =
    if text.length <= max then (text, false)
    else
      val head = text.take(max)
      (if head.nonEmpty && Character.isHighSurrogate(head.last) then head.init else head, true)

  def view(v: EvidenceView, maxContentChars: Int): ujson.Value =
    val item: EvidenceItem = v.item
    val content = item.text.map(cut(_, maxContentChars))
    ujson.Obj(
      "evidenceId" -> item.evidenceId,
      "evidenceType" -> item.evidenceType.wire,
      "queryId" -> v.queryId,
      "bundleId" -> v.bundleId,
      "list" -> v.list.wire,
      "position" -> v.position,
      "sourceUri" -> item.sourceUri,
      "workId" -> opt(item.workId),
      "subjectIds" -> ujson.Arr.from(item.subjectIds.map(ujson.Str(_))),
      "graphPath" -> item.graphPath.fold[ujson.Value](ujson.Null)(p =>
        ujson.Arr.from(p.map(ujson.Str(_)))
      ),
      "textPointer" -> opt(item.chunkId),
      "score" -> item.score.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
      "content" -> content.fold[ujson.Value](ujson.Null) { (text, truncated) =>
        ujson.Obj(
          "text" -> text,
          "truncated" -> truncated,
          "textHash" -> opt(item.textHash)
        )
      },
      "provenance" -> provenance(item.provenance)
    )

/** `GET /v1/evidence/{evidenceId}`.
  *
  * The evidence is read through `EvidenceIndex.get` for the calling principal, so the caller sees
  * it only through a bundle that one of its own sessions recorded; the bundle is read back through
  * the integrity-checked loader.
  *
  *   - 200: the item with its provenance (source dataset, source record ID, snapshot, run ID,
  *     schema and policy versions, content hash, as present), the source URI, the graph path or the
  *     text pointer, and the supporting text cut at `rag.semantic_max_item_chars`;
  *   - 400: the ID is not an evidence ID (checked before any port call);
  *   - 404: no such evidence, or evidence only another principal holds (the two are one answer);
  *   - 410 `EXPIRED`: the caller's own evidence whose session passed its retention. Choice of 410
  *     over a 404 with a code: the caller is told something true that only it may know, and the
  *     status is not a guess. Storage removes expired items some time after expiry, so the same URL
  *     answers 404 later; a client treats both as gone;
  *   - 500 `INTEGRITY_FAILURE`: the stored bundle failed a hash or consistency check; the response
  *     says no more than that;
  *   - 503 `DOWNSTREAM_UNAVAILABLE` (with `Retry-After`) when a store is down or its breaker is
  *     open.
  */
final class EvidenceRoute(reads: StoreReads, maxContentChars: Int) extends Route:
  val method = "GET"
  val pattern = "/v1/evidence/{evidenceId}"
  val auth: AuthRequirement = AuthRequirement.Needs(Permission.Read)

  def handle(ctx: RequestContext, req: ApiRequest): Either[ApiFailure, ApiResponse] =
    val id = req.pathParams("evidenceId")
    for
      principal <- ctx.principal.toRight(ApiFailure.unauthorized)
      _ <- Either.cond(
        EvidenceId.isValid(id),
        (),
        ApiFailure.invalid("The ID is not an evidence ID.")
      )
      found <- EvidenceIndex
        .get(reads.dynamo, reads.objects, reads.ledger, reads.keys, id, principal.keyId, reads.now)
        .left
        .map(QueryErrors.fromRead(_))
      out <- found match
        case EvidenceLookup.Found(v) =>
          Right(ApiResponse.json(200, EvidenceJson.view(v, maxContentChars)))
        case EvidenceLookup.Expired(_, _) => Left(ApiFailure.of(ApiError.Gone))
        case EvidenceLookup.NotFound => Left(ApiFailure.of(ApiError.NotFound))
    yield out
