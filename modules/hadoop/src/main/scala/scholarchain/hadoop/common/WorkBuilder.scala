package scholarchain.hadoop.common

import scala.collection.immutable.TreeMap
import scala.collection.mutable

import scholarchain.core.ids.{ContentHash, MentionId, ResearcherId, WorkId, WorkNamespace}
import scholarchain.core.model.*
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given

/** Run-level context of one source dataset. */
final case class SourceContext(dataset: SourceType, snapshot: String, runId: String):
  def provenance(kind: RecordKind, sourceRecordId: String, raw: String): Provenance =
    Provenance(
      sourceDataset = dataset,
      sourceRecordId = sourceRecordId,
      snapshot = snapshot,
      runId = runId,
      schemaVersion = kind.current,
      policyVersion = Some(TextNorm.Version),
      promptVersion = None,
      modelVersion = None,
      contentHash = Some(ContentHash.of(raw))
    )

/** Why one input record could not be accepted. */
final case class Problem(reason: ReasonCode, message: String, sourceRecordId: Option[String])

/** A derived entity (venue, institution, topic) as shuffle kind, ID, and core JSON. */
final case class Derived(kind: String, id: String, json: String)

/** Flags raised while building one record: reason and message. */
type Flags = mutable.Builder[(ReasonCode, String), Vector[(ReasonCode, String)]]

object Flags:
  def apply(): Flags = Vector.newBuilder[(ReasonCode, String)]

/** One accepted input record with its derived entities and any flags raised while building it. */
sealed trait Accepted:
  def sourceRecordId: String
  def derived: Vector[Derived]
  def flags: Vector[(ReasonCode, String)]

/** An accepted work. */
final case class Normalized(
    work: WorkRecord,
    derived: Vector[Derived],
    flags: Vector[(ReasonCode, String)]
) extends Accepted:
  def sourceRecordId: String = work.sourceRecordId

/** An accepted source author profile (OpenAlex author, Semantic Scholar author, ORCID record). */
final case class NormalizedProfile(
    profile: SourceAuthorProfile,
    derived: Vector[Derived],
    flags: Vector[(ReasonCode, String)]
) extends Accepted:
  def sourceRecordId: String = profile.provenance.sourceRecordId

/** One author slot as read from a source, before IDs are assigned. */
final case class MentionInput(
    rawName: String,
    normalizedName: String,
    sourceAuthorId: Option[String],
    orcidRaw: Option[String],
    affiliationNames: Vector[String],
    affiliationIds: Vector[String]
)

/** Every source field of one work, before IDs are assigned and the record is validated.
  *
  * @param externalIds
  *   other source work IDs by namespace; values for `dblp`, `openalex`, `s2` must already be
  *   WorkId-normalized
  */
final case class WorkInput(
    workId: String,
    sourceRecordId: String,
    recordType: Option[String],
    title: String,
    year: Option[Int],
    venueId: Option[String],
    venueName: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    eeLinks: Vector[String],
    urls: Vector[String],
    externalIds: Map[String, String],
    topicIds: Vector[String],
    mentions: Vector[MentionInput]
)

object WorkBuilder:
  /** Builds and validates a WorkRecord. Positions are 1-based in source order, so `authors` is in
    * position order. A malformed ORCID is not carried over (the mention is kept) and raises a
    * MALFORMED_IDENTIFIER_DROPPED flag. List fields are trimmed, blank entries dropped, and ID
    * lists made distinct in source order. `externalIds` is written in key order (TreeMap), so the
    * JSON is byte-deterministic. A record that fails core validation is a
    * CONTRACT_VALIDATION_FAILED problem.
    */
  def build(
      ctx: SourceContext,
      in: WorkInput,
      raw: String
  ): Either[Problem, (WorkRecord, Vector[(ReasonCode, String)])] =
    val flags = Flags()
    val built = in.mentions.zipWithIndex.map { (m, i) =>
      val position = i + 1
      val orcid = m.orcidRaw.map(_.trim).filter(_.nonEmpty).flatMap { o =>
        ResearcherId.normalizeOrcid(o) match
          case Right(v) => Some(v)
          case Left(err) =>
            flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> s"author $position: $err"
            None
      }
      MentionId.of(in.workId, position).map { mid =>
        AuthorMention(
          mentionId = mid,
          workId = in.workId,
          position = position,
          rawName = m.rawName,
          normalizedName = m.normalizedName,
          sourceAuthorId = m.sourceAuthorId.map(_.trim).filter(_.nonEmpty),
          orcid = orcid,
          affiliationNames = cleanList(m.affiliationNames),
          affiliationIds = cleanList(m.affiliationIds).distinct,
          provenance = ctx.provenance(RecordKind.AuthorMention, in.sourceRecordId, raw)
        )
      }
    }
    built.collectFirst { case Left(e) => e } match
      case Some(e) =>
        Left(Problem(ReasonCode.CONTRACT_VALIDATION_FAILED, e, Some(in.sourceRecordId)))
      case None =>
        val work = WorkRecord(
          workId = in.workId,
          source = ctx.dataset,
          sourceRecordId = in.sourceRecordId,
          recordType = in.recordType.map(_.trim).filter(_.nonEmpty),
          title = in.title,
          normalizedTitle = TextNorm.normalize(in.title),
          year = in.year,
          venueId = in.venueId,
          venueName = in.venueName.map(TextNorm.collapseWhitespace).filter(_.nonEmpty),
          doi = in.doi,
          arxivId = in.arxivId,
          eeLinks = cleanList(in.eeLinks),
          urls = cleanList(in.urls),
          externalIds = TreeMap.from(in.externalIds),
          authors = built.collect { case Right(m) => m },
          topicIds = cleanList(in.topicIds).distinct,
          abstractTextRef = None,
          provenance = ctx.provenance(RecordKind.Work, in.sourceRecordId, raw)
        )
        Validation.validate(work) match
          case Right(w) => Right((w, flags.result()))
          case Left(es) =>
            Left(Problem(
              ReasonCode.CONTRACT_VALIDATION_FAILED,
              es.map(_.toString).mkString("; "),
              Some(in.sourceRecordId)
            ))

  /** Trimmed, non-blank entries in source order. */
  def cleanList(xs: Vector[String]): Vector[String] = xs.map(_.trim).filter(_.nonEmpty)

  /** A blank or whitespace-only normalized name is a missing name. */
  def mentionOrProblem(
      position: Int,
      rawName: String,
      normalizedName: String,
      sourceRecordId: String
  ): Either[Problem, Unit] =
    if rawName.trim.isEmpty || normalizedName.isEmpty then
      Left(Problem(
        ReasonCode.MISSING_REQUIRED_FIELD,
        s"author $position has no usable name",
        Some(sourceRecordId)
      ))
    else Right(())

  /** Normalizes a DOI if present; a malformed one is dropped with a flag. */
  def doi(raw: Option[String], flags: Flags): Option[String] =
    raw.map(_.trim).filter(_.nonEmpty).flatMap { d =>
      WorkId.normalizeDoi(d) match
        case Right(v) => Some(v)
        case Left(err) => flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> err; None
    }

  /** Normalizes an arXiv ID if present; a malformed one is dropped with a flag. */
  def arxiv(raw: Option[String], flags: Flags): Option[String] =
    raw.map(_.trim).filter(_.nonEmpty).flatMap { a =>
      WorkId.normalize(WorkNamespace.Arxiv, a) match
        case Right(v) => Some(v)
        case Left(err) => flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> err; None
    }

  /** A source work ID in another namespace (for example S2 `externalids.DBLP`), normalized with the
    * core WorkId function; a malformed one is dropped with a flag.
    */
  def externalWorkId(ns: WorkNamespace, raw: Option[String], flags: Flags)
      : Option[(String, String)] =
    raw.map(_.trim).filter(_.nonEmpty).flatMap { v =>
      WorkId.normalize(ns, v) match
        case Right(n) => Some(ns.prefix -> n)
        case Left(err) => flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> err; None
    }

  /** Parses a calendar year; anything but four digits is a MALFORMED_FIELD problem. */
  def year(raw: Option[String], sourceRecordId: String): Either[Problem, Option[Int]] =
    raw.map(_.trim) match
      case None => Right(None)
      case Some(y) if y.matches("[0-9]{4}") => Right(Some(y.toInt))
      case Some(y) =>
        Left(Problem(
          ReasonCode.MALFORMED_FIELD,
          s"year '$y' is not a four-digit year",
          Some(sourceRecordId)
        ))
