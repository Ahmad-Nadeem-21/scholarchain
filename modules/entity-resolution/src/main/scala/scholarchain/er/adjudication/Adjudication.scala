package scholarchain.er.adjudication

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}

import scala.util.Try
import scala.util.control.NonFatal

import upickle.default.ReadWriter
import upickle.implicits.allowUnknownKeys

import scholarchain.core.ids.{ContentHash, Digest, IdSyntax}
import scholarchain.er.ErVersions

/** One side of an adjudication request: a read-only summary of a source record. Record text is
  * untrusted data; the prompt says so, and nothing the model returns can change it.
  *
  * `identifiers` are the identifiers that decide EXACT_ID under the policy (record-stated ones
  * under er-policy-v2); `assertedIdentifiers` (er-policy-v2) are values only a source author
  * profile asserts. The field is omitted when empty, so v1 requests are unchanged.
  */
@allowUnknownKeys(false)
final case class AdjRecord(
    recordId: String,
    source: String,
    sourceRecordId: String,
    name: Option[String],
    position: Option[Int],
    workTitle: String,
    year: Option[Int],
    venue: Option[String],
    coauthors: Vector[String],
    affiliations: Vector[String],
    identifiers: Vector[String],
    assertedIdentifiers: Vector[String] = Vector.empty
) derives ReadWriter

/** The data an adjudicator sees. `allowedTargetIds` holds the only identifier a verdict may name.
  */
@allowUnknownKeys(false)
final case class AdjudicationRequest(
    schemaVersion: String,
    pairId: String,
    entityKind: String,
    left: AdjRecord,
    right: AdjRecord,
    features: Map[String, Double],
    citableFields: Vector[String],
    allowedTargetIds: Vector[String]
) derives ReadWriter:
  def json: String = upickle.default.write(this)
  def inputHash: String = ContentHash.of(json)

  /** Every identifier-like value present in the request. */
  def knownIdentifiers: Set[String] =
    (Vector(pairId) ++ allowedTargetIds ++ Vector(left, right).flatMap { r =>
      val ids = r.identifiers ++ r.assertedIdentifiers
      Vector(r.recordId, r.sourceRecordId) ++ ids ++ ids.map(i => i.substring(i.indexOf(':') + 1))
    }).toSet

enum Verdict(val wire: String):
  case Accept extends Verdict("accept")
  case Reject extends Verdict("reject")
  case Abstain extends Verdict("abstain")

/** A response that passed AdjudicationSchema.validate. */
final case class AdjudicationResponse(
    pairId: String,
    verdict: Verdict,
    targetId: Option[String],
    citedFields: Vector[String]
):
  def json: String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> ErVersions.AdjudicationSchema,
        "pairId" -> pairId,
        "verdict" -> verdict.wire,
        "targetId" -> targetId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "citedFields" -> ujson.Arr.from(citedFields.map(ujson.Str(_)))
      )
    )

/** Strict JSON schema `er-adjudication-v1` for a model response.
  *
  * {{{
  * { "schemaVersion": "er-adjudication-v1",
  *   "pairId":        <the request's pairId>,
  *   "verdict":       "accept" | "reject" | "abstain",
  *   "targetId":      <the request's single allowed target ID> for accept/reject; null for abstain,
  *   "citedFields":   [ <names from the request's citableFields>, at most 12, distinct ] }
  * }}}
  *
  * Exactly these five keys; any other key (for example an attempt to return edited record fields)
  * is a violation. accept and reject must cite at least one field. Every string anywhere in the
  * response that looks like an identifier (hashed `xx:v1:<hex>` IDs, ORCID iDs, DOIs, namespaced
  * work/author IDs) must be one the request contains: the model can never introduce an identifier.
  * A response longer than the policy's `maxResponseChars` is rejected unparsed. Violations make the
  * pair stay UNRESOLVED; they are never repaired or defaulted.
  */
object AdjudicationSchema:
  val Keys: Set[String] = Set("schemaVersion", "pairId", "verdict", "targetId", "citedFields")
  val MaxCitedFields: Int = 12

  private val IdLike = Vector(
    """[a-z]{2,8}:v1:[0-9a-f]{32}""".r,
    """\b[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9Xx]\b""".r,
    """\b10\.[0-9]{4,9}/[^\s"]+""".r,
    """\b(?:dblp|openalex|s2|doi|arxiv|orcid|openalex-author|s2-author|dblp-person|orcid-record):[^\s"]+""".r
  )

  private def strings(v: ujson.Value): Vector[String] = v match
    case ujson.Str(s) => Vector(s)
    case ujson.Arr(xs) => xs.toVector.flatMap(strings)
    case ujson.Obj(kv) => kv.toVector.flatMap((k, x) => k +: strings(x))
    case _ => Vector.empty

  /** Identifier-like substrings of `s` that are not known to the request. */
  def unknownIdentifiers(s: String, known: Set[String]): Vector[String] =
    IdLike.flatMap(_.findAllIn(s).toVector).distinct.filterNot(known.contains)

  def validate(
      raw: String,
      req: AdjudicationRequest,
      maxChars: Int
  ): Either[String, AdjudicationResponse] =
    if raw == null then Left("empty-response")
    else if raw.length > maxChars then Left(s"response-too-long:${raw.length}>$maxChars")
    else
      Try(ujson.read(raw)).toOption match
        case None => Left("not-json")
        case Some(o: ujson.Obj) =>
          val keys = o.value.keySet.toSet
          val extra = keys.diff(Keys)
          val missing = Keys.diff(keys)
          val unknownIds = strings(o).flatMap(unknownIdentifiers(_, req.knownIdentifiers))
          def str(k: String): Option[String] = o.value.get(k).collect { case ujson.Str(s) => s }
          if extra.nonEmpty then Left(s"unexpected-keys:${extra.toVector.sorted.mkString(",")}")
          else if missing.nonEmpty then
            Left(s"missing-keys:${missing.toVector.sorted.mkString(",")}")
          else if unknownIds.nonEmpty then
            Left(s"identifier-not-in-candidates:${unknownIds.mkString(",")}")
          else if !str("schemaVersion").contains(ErVersions.AdjudicationSchema) then
            Left("wrong-schema-version")
          else if !str("pairId").contains(req.pairId) then Left("pair-id-mismatch")
          else
            val verdict = str("verdict").flatMap(v => Verdict.values.find(_.wire == v))
            val target = o.value("targetId") match
              case ujson.Null => Right(None)
              case ujson.Str(s) => Right(Some(s))
              case _ => Left("target-id-not-string")
            val cited = o.value("citedFields") match
              case ujson.Arr(xs) if xs.forall(_.isInstanceOf[ujson.Str]) =>
                Right(xs.toVector.map(_.str))
              case _ => Left("cited-fields-not-string-array")
            (verdict, target, cited) match
              case (None, _, _) => Left("invalid-verdict")
              case (_, Left(e), _) => Left(e)
              case (_, _, Left(e)) => Left(e)
              case (Some(v), Right(t), Right(c)) =>
                if c.distinct.size != c.size || c.size > MaxCitedFields then
                  Left("cited-fields-duplicate-or-too-many")
                else if !c.forall(req.citableFields.contains) then Left("cited-field-not-citable")
                else
                  v match
                    case Verdict.Abstain =>
                      Either.cond(
                        t.isEmpty,
                        AdjudicationResponse(req.pairId, v, None, c),
                        "abstain-with-target"
                      )
                    case _ =>
                      if !t.exists(req.allowedTargetIds.contains) then
                        Left("target-id-not-in-candidates")
                      else if c.isEmpty then Left("verdict-without-cited-fields")
                      else Right(AdjudicationResponse(req.pairId, v, t, c))
        case Some(_) => Left("not-a-json-object")

/** The model port. Implementations live behind this trait; tests use a deterministic fake. The
  * module ships no live client: a real client needs an approved dependency and configuration (model
  * ID from configuration, credentials from Secrets Manager), which are outside this phase.
  */
trait AdjudicationModel:
  /** Version token of the model behind the port, from configuration; never hardcoded here. */
  def modelVersion: String

  /** One completion. Left is a transport or model error (the pair stays UNRESOLVED). */
  def complete(prompt: String, maxResponseChars: Int): Either[String, String]

/** The versioned prompt template. `{{REQUEST_JSON}}` is replaced by the request JSON. */
final case class PromptTemplate(version: String, text: String):
  def render(req: AdjudicationRequest): String = text.replace("{{REQUEST_JSON}}", req.json)

object PromptTemplate:
  val ResourceDir: String = "scholarchain/entity-resolution/prompts"

  def load(version: String = ErVersions.AdjudicationPrompt): Either[String, PromptTemplate] =
    val name = s"$ResourceDir/$version.txt"
    Option(getClass.getClassLoader.getResourceAsStream(name)) match
      case None => Left(s"prompt resource '$name' not found")
      case Some(in) =>
        try
          val t = new String(in.readAllBytes(), UTF_8)
          Either.cond(
            t.contains("{{REQUEST_JSON}}"),
            PromptTemplate(version, t),
            s"prompt '$name' has no {{REQUEST_JSON}} slot"
          )
        finally in.close()

/** Cache key: input hash, prompt version, model version, and policy version. */
final case class CacheKey(
    inputHash: String,
    promptVersion: String,
    modelVersion: String,
    policyVersion: String
):
  def digest: String =
    Digest.fields(
      "scholarchain/er-adjudication-cache/v1",
      Seq(inputHash, promptVersion, modelVersion, policyVersion)
    )

@allowUnknownKeys(false)
final case class CacheEntry(
    key: String,
    inputHash: String,
    promptVersion: String,
    modelVersion: String,
    policyVersion: String,
    response: String
) derives ReadWriter

/** Adjudication cache. Only schema-valid responses are stored. */
trait AdjudicationCache:
  def get(key: CacheKey): Option[String]
  def put(key: CacheKey, validResponseJson: String): Unit

final class InMemoryAdjudicationCache extends AdjudicationCache:
  private val m = scala.collection.mutable.Map.empty[String, String]
  def get(key: CacheKey): Option[String] = m.get(key.digest)
  def put(key: CacheKey, validResponseJson: String): Unit = m(key.digest) = validResponseJson
  def size: Int = m.size

/** Append-only JSONL cache file. A malformed line fails `open` (never skipped silently). */
final class FileAdjudicationCache private (path: Path, init: Map[String, String])
    extends AdjudicationCache:
  private val m = scala.collection.mutable.Map.from(init)
  def get(key: CacheKey): Option[String] = m.get(key.digest)
  def put(key: CacheKey, validResponseJson: String): Unit =
    val e = CacheEntry(
      key.digest,
      key.inputHash,
      key.promptVersion,
      key.modelVersion,
      key.policyVersion,
      validResponseJson
    )
    Files.write(
      path,
      (upickle.default.write(e) + "\n").getBytes(UTF_8),
      StandardOpenOption.CREATE,
      StandardOpenOption.APPEND
    )
    m(key.digest) = validResponseJson

object FileAdjudicationCache:
  def open(path: Path): Either[String, FileAdjudicationCache] =
    try
      val lines =
        if Files.exists(path) then
          new String(Files.readAllBytes(path), UTF_8).linesIterator
            .filter(_.trim.nonEmpty).toVector
        else Vector.empty
      val entries = lines.zipWithIndex.map((l, i) =>
        Try(upickle.default.read[CacheEntry](l)).toEither.left.map(_ =>
          s"cache line ${i + 1} is malformed"
        )
      )
      entries.collectFirst { case Left(e) => e } match
        case Some(e) => Left(e)
        case None =>
          val es = entries.collect { case Right(e) => e }
          val bad = es.find(e =>
            CacheKey(e.inputHash, e.promptVersion, e.modelVersion, e.policyVersion).digest != e.key
          )
          bad match
            case Some(e) => Left(s"cache entry ${e.key} does not match its key fields")
            case None => Right(FileAdjudicationCache(path, es.map(e => e.key -> e.response).toMap))
    catch case NonFatal(t) => Left(s"cannot open cache '$path': ${t.getMessage}")

/** Result of consulting the adjudicator for one pair. */
enum AdjudicationOutcome:
  case Decided(response: AdjudicationResponse, modelVersion: String, fromCache: Boolean)
  case Invalid(reason: String, modelVersion: String)
  case ModelError(reason: String, modelVersion: String)
  case BudgetExhausted
  case PromptTooLarge(chars: Int)
  case Disabled

/** Bounded adjudication: at most `policy.llm.maxCallsPerRun` model calls per instance (cache hits
  * are free), prompts and responses bounded in size, and one attempt per pair (no retries).
  */
final class Adjudicator(
    model: Option[AdjudicationModel],
    cache: AdjudicationCache,
    prompt: PromptTemplate,
    policyVersion: String,
    enabled: Boolean,
    maxCalls: Int,
    maxPromptChars: Int,
    maxResponseChars: Int
):
  private var calls = 0
  def callsMade: Int = calls

  def adjudicate(req: AdjudicationRequest): AdjudicationOutcome =
    model match
      case None => AdjudicationOutcome.Disabled
      case Some(_) if !enabled => AdjudicationOutcome.Disabled
      case Some(m) if !IdSyntax.isVersionToken(m.modelVersion) =>
        AdjudicationOutcome.ModelError("malformed-model-version", "invalid")
      case Some(m) =>
        val key = CacheKey(req.inputHash, prompt.version, m.modelVersion, policyVersion)
        cache.get(key).flatMap(r =>
          AdjudicationSchema.validate(r, req, maxResponseChars).toOption
        ) match
          case Some(resp) => AdjudicationOutcome.Decided(resp, m.modelVersion, fromCache = true)
          case None =>
            val text = prompt.render(req)
            if text.length > maxPromptChars then AdjudicationOutcome.PromptTooLarge(text.length)
            else if calls >= maxCalls then AdjudicationOutcome.BudgetExhausted
            else
              calls += 1
              val raw =
                try m.complete(text, maxResponseChars)
                catch case NonFatal(t) => Left(s"model-exception:${t.getClass.getSimpleName}")
              raw match
                case Left(e) => AdjudicationOutcome.ModelError(e, m.modelVersion)
                case Right(r) =>
                  AdjudicationSchema.validate(r, req, maxResponseChars) match
                    case Left(why) => AdjudicationOutcome.Invalid(why, m.modelVersion)
                    case Right(resp) =>
                      cache.put(key, resp.json)
                      AdjudicationOutcome.Decided(resp, m.modelVersion, fromCache = false)
