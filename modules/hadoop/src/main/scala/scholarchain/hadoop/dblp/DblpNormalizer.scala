package scholarchain.hadoop.dblp

import scholarchain.core.ids.{VenueId, WorkId, WorkNamespace}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{RecordKind, Venue}
import scholarchain.hadoop.common.*

/** Maps one parsed DBLP record to core records.
  *
  * Field mapping (format facts are UNVERIFIED against dblp.dtd; see datasets/schemas/dblp-xml.md):
  *   - `key` → `dblp:<key>` work ID and `sourceRecordId`; missing → MISSING_KEY.
  *   - record element name must be in the selected types (otherwise UNSUPPORTED_RECORD_TYPE); it is
  *     kept as `recordType`.
  *   - exactly one `title` → title (multi-line titles collapsed); none or several → reject.
  *   - at most one `year` (four digits) → year; absent → None.
  *   - `author` children in document order → mentions at positions 1..n; the DBLP author string
  *     (with any homonym suffix) is `sourceAuthorId`; the suffix is removed from the normalized
  *     name only.
  *   - the `author` attribute `orcid` (VERIFIED in the DTD; value form UNVERIFIED) → the mention's
  *     `orcid`, normalized by core `ResearcherId.normalizeOrcid`, which accepts a bare iD and the
  *     `https://orcid.org/` and `http://orcid.org/` forms. A malformed or empty value keeps the
  *     mention without an iD and flags the record MALFORMED_IDENTIFIER_DROPPED (a flag, not a
  *     schema failure). Human-approved decision (Phase 4, repair-05). `editor` ORCIDs are not read
  *     (editors are not mentions).
  *   - `ee` links on doi.org / dx.doi.org → DOI; on arxiv.org/abs → arXiv ID. Several distinct
  *     values → IDENTIFIER_CONFLICT flag and the field stays empty (never a guess).
  *   - every `ee` → `eeLinks`, every `url` → `urls`, as given and in source order.
  *   - `journal` (or `booktitle`) → `venueName`. The venue ID is core `VenueId.fromDblpKey(key)`
  *     (`dblp-venue:<key without its last segment>`), set only when a venue name exists. A Venue
  *     record is emitted when both exist. A key with no stream prefix gives no venue ID, and a
  *     person record (`www`/`person` element or `homepages/` key) never gives one. The DTD's
  *     `stream` child is not read yet (deferred to a later phase).
  *   - `crossref`, `mdate`, `pages`, `editor`: the core WorkRecord has no field for them; they stay
  *     in the raw record, whose hash is `provenance.contentHash`.
  */
object DblpNormalizer:
  private val DoiLink = "(?i)^https?://(dx\\.)?doi\\.org/(.+)$".r
  private val ArxivLink = "(?i)^https?://arxiv\\.org/abs/(.+)$".r

  def normalize(
      rec: DblpRecord,
      raw: String,
      ctx: SourceContext,
      selectedTypes: Set[String]
  ): Either[Problem, Normalized] =
    val key = rec.key.map(_.trim).filter(_.nonEmpty)
    key match
      case None =>
        Left(Problem(ReasonCode.MISSING_KEY, s"<${rec.recordType}> has no key attribute", None))
      case Some(k) if !selectedTypes.contains(rec.recordType) =>
        Left(Problem(
          ReasonCode.UNSUPPORTED_RECORD_TYPE,
          s"record type <${rec.recordType}> is not in the selected DBLP types",
          Some(k)
        ))
      case Some(k) =>
        for
          workId <- WorkId.fromSource(WorkNamespace.Dblp, k).left
            .map(e => Problem(ReasonCode.MALFORMED_KEY, e, Some(k)))
          title <- single("title", rec.titles, k, required = true).map(_.getOrElse(""))
          yearRaw <- single("year", rec.years, k, required = false)
          year <- WorkBuilder.year(yearRaw, k)
          venueName <- single(
            "journal/booktitle",
            (rec.journals ++ rec.booktitles).distinct,
            k,
            required = false
          )
          mentions <- authors(rec, k)
          result <- build(rec, raw, ctx, k, workId, title, year, venueName, mentions)
        yield result

  /** Element names of DBLP person records (datasets/schemas/dblp-xml.md, Q2 item 5 and "Other
    * conventions": person records are `www` elements, keyed `homepages/...`; the DTD also lists
    * `person`). A DBLP format fact, not a threshold.
    */
  val PersonRecordTypes: Set[String] = Set("www", "person")

  /** Key prefix of DBLP person records (same source). */
  val PersonKeyPrefix = "homepages/"

  /** A person record never yields a venue ID or Venue, whatever its children: "key minus last
    * segment" of `homepages/45/123` is a numeric bucket, not a venue stream.
    */
  def isPersonRecord(recordType: String, key: String): Boolean =
    PersonRecordTypes.contains(recordType) || key.startsWith(PersonKeyPrefix)

  private def single(
      field: String,
      values: Vector[String],
      key: String,
      required: Boolean
  ): Either[Problem, Option[String]] =
    values.filter(_.nonEmpty).distinct match
      case Vector() if required =>
        Left(Problem(ReasonCode.MISSING_REQUIRED_FIELD, s"no <$field>", Some(key)))
      case Vector() => Right(None)
      case Vector(v) => Right(Some(v))
      case vs =>
        Left(Problem(
          ReasonCode.MALFORMED_FIELD,
          s"${vs.size} different <$field> values",
          Some(key)
        ))

  private def authors(rec: DblpRecord, key: String): Either[Problem, Vector[MentionInput]] =
    val ms = rec.authors.zipWithIndex.map { (n, i) =>
      MentionInput(
        rawName = n,
        normalizedName = TextNorm.normalize(TextNorm.stripDblpHomonymSuffix(n)),
        sourceAuthorId = Some(n),
        orcidRaw = rec.authorOrcid(i),
        affiliationNames = Vector.empty,
        affiliationIds = Vector.empty
      )
    }
    ms.zipWithIndex
      .map((m, i) => WorkBuilder.mentionOrProblem(i + 1, m.rawName, m.normalizedName, key))
      .collectFirst { case Left(p) => p }
      .toLeft(ms)

  private def build(
      rec: DblpRecord,
      raw: String,
      ctx: SourceContext,
      key: String,
      workId: String,
      title: String,
      year: Option[Int],
      venueName: Option[String],
      mentions: Vector[MentionInput]
  ): Either[Problem, Normalized] =
    val flags = Flags()
    val dois = rec.ees.collect { case DoiLink(_, d) => d }
    val arxivs = rec.ees.collect { case ArxivLink(a) => a }
    def one(kind: String, normalized: Vector[String]): Option[String] =
      normalized.distinct match
        case Vector() => None
        case Vector(v) => Some(v)
        case vs =>
          flags += ReasonCode.IDENTIFIER_CONFLICT ->
            s"${vs.size} different $kind values: ${vs.mkString(", ")}"
          None
    val doi = one("DOI", dois.flatMap(d => WorkBuilder.doi(Some(d), flags)))
    val arxiv = one("arXiv", arxivs.flatMap(a => WorkBuilder.arxiv(Some(a), flags)))
    // A present but empty `orcid` attribute is not an iD: the mention is kept without one and the
    // record is flagged (WorkBuilder flags a non-empty malformed value the same way).
    rec.authorOrcids.zipWithIndex.foreach {
      case (Some(""), i) =>
        flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> s"author ${i + 1}: empty orcid attribute"
      case _ => ()
    }
    val venueId =
      if isPersonRecord(rec.recordType, key) then None
      else venueName.flatMap(_ => VenueId.fromDblpKey(key).toOption)
    val venue =
      for
        name <- venueName
        id <- venueId
      yield Venue(
        venueId = id,
        name = name,
        venueType = Some(if rec.journals.nonEmpty then "dblp-journal" else "dblp-booktitle"),
        // Provenance of the venue itself (its source-native stream key and the hash of its own
        // name), so that the same venue read from many works deduplicates to one record.
        provenance = ctx.provenance(RecordKind.Venue, id.stripPrefix("dblp-venue:"), name)
      )
    val in = WorkInput(
      workId = workId,
      sourceRecordId = key,
      recordType = Some(rec.recordType),
      title = title,
      year = year,
      venueId = venueId,
      venueName = venueName,
      doi = doi,
      arxivId = arxiv,
      eeLinks = rec.ees,
      urls = rec.urls,
      externalIds = Map.empty,
      topicIds = Vector.empty,
      mentions = mentions
    )
    WorkBuilder.build(ctx, in, raw).map { (work, buildFlags) =>
      Normalized(
        work,
        venue.toVector.map(v => Derived("venue", v.venueId, WireCodec.encode(v))),
        flags.result() ++ buildFlags
      )
    }
