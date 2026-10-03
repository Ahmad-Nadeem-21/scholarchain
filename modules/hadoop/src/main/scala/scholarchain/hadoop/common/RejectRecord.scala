package scholarchain.hadoop.common

import upickle.default.ReadWriter

import scholarchain.core.ids.ContentHash
import scholarchain.core.model.SourceType

/** Why a record was rejected or flagged. Wire names are frozen within `hadoop-reject-v1`; new codes
  * may be added, existing ones are never renamed or reused.
  *
  * Phase 4 repair-01 removed two codes that are no longer produced and were never part of an
  * accepted phase output: UNSUPPORTED_NO_CORE_CONTRACT (author profiles now have the core
  * SourceAuthorProfile contract) and SAME_SOURCE_AUTHOR_PAIR (such pairs are written to `pairs/`
  * with `sameSourceAuthor = true`; Human-approved decision (Phase 4, repair-01)).
  */
enum ReasonCode:
  /** The record has no source key (DBLP `key`, OpenAlex `id`, Crossref `DOI`, S2 `corpusid`). */
  case MISSING_KEY

  /** The source key is present but not a valid identifier in its namespace. */
  case MALFORMED_KEY

  /** XML or JSON did not parse, or used an undeclared entity. */
  case MALFORMED_SYNTAX

  /** A field required by the core contract is missing or blank (for example a title). */
  case MISSING_REQUIRED_FIELD

  /** A field is present but has the wrong type or shape (for example a non-numeric year). */
  case MALFORMED_FIELD

  /** The built record failed core validation. */
  case CONTRACT_VALIDATION_FAILED

  /** A record type this pipeline does not ingest (for example DBLP `www`). */
  case UNSUPPORTED_RECORD_TYPE

  /** The record reader hit the configured maximum record size before the closing tag. */
  case RECORD_TOO_LARGE

  /** The record's bytes are not valid in the file's encoding (strict decoding; added in Phase 4
    * repair-02, additive within `hadoop-reject-v1`).
    */
  case INVALID_ENCODING

  /** The file declares an encoding the reader does not support (added in Phase 4 repair-02,
    * additive within `hadoop-reject-v1`).
    */
  case UNSUPPORTED_ENCODING

  /** A comment, CDATA section, processing instruction, or declaration outside every record is never
    * closed, so it runs to the end of the file; the reject holds the construct and what it
    * swallowed, up to the maximum record size (added in Phase 4 repair-03, additive within
    * `hadoop-reject-v1`).
    */
  case UNTERMINATED_MARKUP

  /** The same key occurs more than once with different content. */
  case CONFLICTING_DUPLICATE

  /** Flag: an identifier inside an accepted record was malformed and was not carried over. */
  case MALFORMED_IDENTIFIER_DROPPED

  /** Flag: one record carries several different values for a single-valued identifier. */
  case IDENTIFIER_CONFLICT

  /** Flag: one derived entity ID (venue, institution, topic) has different content. */
  case DERIVED_ENTITY_CONFLICT

  /** Flag: an exact identifier is shared by several distinct works of one source. */
  case IDENTIFIER_COLLISION_WITHIN_SOURCE

object ReasonCode:
  given ReadWriter[ReasonCode] =
    upickle.default.readwriter[String].bimap[ReasonCode](_.toString, ReasonCode.valueOf)

enum Disposition:
  /** The record was not written to any accepted output. */
  case REJECTED

  /** The record (or the record it belongs to) was accepted; this notes a problem with it. */
  case FLAGGED

object Disposition:
  given ReadWriter[Disposition] =
    upickle.default.readwriter[String].bimap[Disposition](_.toString, Disposition.valueOf)

/** Versioned reject and flag record. Owned by hadoop-engineer (reject-record format).
  *
  * @param inputFile
  *   path of the input file relative to the job's input root (see InputRoot; Phase 4 repair-03,
  *   previously the base name, which did not tell apart files with the same name in different
  *   directories). Never an absolute machine path when the inputs share a root, so reruns from
  *   another directory give identical output.
  * @param inputOffset
  *   byte offset of the record in the input file, when the record came from a file
  * @param raw
  *   the raw record text, or the derived JSON when the problem was found after parsing
  */
final case class RejectRecord(
    rejectSchemaVersion: String,
    job: String,
    disposition: Disposition,
    reasonCode: ReasonCode,
    message: String,
    sourceDataset: SourceType,
    snapshot: String,
    runId: String,
    inputFile: Option[String],
    inputOffset: Option[Long],
    sourceRecordId: Option[String],
    rawContentHash: String,
    raw: String
) derives ReadWriter

object RejectRecord:
  val SchemaVersion = "hadoop-reject-v1"

  def apply(
      job: String,
      disposition: Disposition,
      reason: ReasonCode,
      message: String,
      ds: SourceType,
      snapshot: String,
      runId: String,
      locator: Option[(String, Long)],
      sourceRecordId: Option[String],
      raw: String
  ): RejectRecord =
    RejectRecord(
      SchemaVersion,
      job,
      disposition,
      reason,
      message,
      ds,
      snapshot,
      runId,
      locator.map(_._1),
      locator.map(_._2),
      sourceRecordId,
      ContentHash.of(raw),
      raw
    )

  def encode(r: RejectRecord): String = upickle.default.write(r)
  def decode(s: String): RejectRecord = upickle.default.read[RejectRecord](s)
