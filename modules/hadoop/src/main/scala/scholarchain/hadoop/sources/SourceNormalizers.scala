package scholarchain.hadoop.sources

import scala.collection.immutable.TreeMap

import scholarchain.core.ids.{
  ResearcherId,
  SourceAuthorKey,
  VenueId,
  VenueNamespace,
  WorkId,
  WorkNamespace
}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  Institution,
  RecordKind,
  SourceAuthorNamespace,
  SourceAuthorProfile,
  SourceType,
  Topic,
  Venue
}
import scholarchain.core.validation.Validation
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*

/** One normalizer per selected enrichment dataset and file kind.
  *
  * The upstream formats are UNVERIFIED (datasets/dataset-manifest.yaml). Each normalizer follows
  * the committed synthetic samples under datasets/samples/ and its schema note: one JSON object per
  * line, field names as in the sample, and author order = array order. Anything that does not match
  * is rejected with a reason code, never defaulted.
  */
trait SourceNormalizer:
  def dataset: SourceType

  /** Configuration input kind, e.g. `openalex-works` (input paths: `input.<kind>`). */
  def inputKind: String
  def normalize(line: String, ctx: SourceContext): Either[Problem, Accepted]

/** A normalizer whose records are works. */
trait WorkNormalizer extends SourceNormalizer:
  def normalize(line: String, ctx: SourceContext): Either[Problem, Normalized]

/** A normalizer whose records are source author profiles. */
trait ProfileNormalizer extends SourceNormalizer:
  def namespace: SourceAuthorNamespace
  def normalize(line: String, ctx: SourceContext): Either[Problem, NormalizedProfile]

object SourceNormalizers:
  val all: Vector[SourceNormalizer] = Vector(
    OpenAlexWorks,
    OpenAlexAuthors,
    CrossrefWorks,
    OrcidRecords,
    SemanticScholarPapers,
    SemanticScholarAuthors
  )
  def byKind(kind: String): SourceNormalizer =
    all.find(_.inputKind == kind).getOrElse(throw IllegalArgumentException(s"unknown kind $kind"))

  private[sources] def withId(p: Problem, id: Option[String]): Problem =
    if p.sourceRecordId.isEmpty then p.copy(sourceRecordId = id) else p

  private[sources] def required[A](v: Option[A], what: String, id: String): Either[Problem, A] =
    v.toRight(Problem(ReasonCode.MISSING_REQUIRED_FIELD, s"no $what", Some(id)))

  /** Builds the work and attaches flags; shared tail of every work normalizer. */
  private[sources] def finish(
      ctx: SourceContext,
      in: WorkInput,
      raw: String,
      derived: Vector[Derived],
      flags: Vector[(ReasonCode, String)]
  ): Either[Problem, Normalized] =
    WorkBuilder.build(ctx, in, raw).map((w, buildFlags) =>
      Normalized(w, derived, flags ++ buildFlags)
    )

  private[sources] def checkedMentions(
      ms: Vector[MentionInput],
      id: String
  ): Either[Problem, Vector[MentionInput]] =
    ms.zipWithIndex
      .map((m, i) => WorkBuilder.mentionOrProblem(i + 1, m.rawName, m.normalizedName, id))
      .collectFirst { case Left(p) => p }
      .toLeft(ms)

  /** Validates a built profile. Lists are cleaned (trimmed, blanks dropped, distinct in source
    * order) and `externalIds` is a TreeMap, so the JSON is byte-deterministic.
    */
  private[sources] def profile(
      ctx: SourceContext,
      ns: SourceAuthorNamespace,
      sourceAuthorId: String,
      displayName: String,
      nameVariants: Vector[String],
      externalIds: Vector[(String, Vector[String])],
      affiliationIds: Vector[String],
      affiliationNames: Vector[String],
      raw: String,
      derived: Vector[Derived],
      flags: Vector[(ReasonCode, String)]
  ): Either[Problem, NormalizedProfile] =
    val sid = Some(sourceAuthorId)
    for
      key <- SourceAuthorKey.of(ns, sourceAuthorId).left
        .map(e => Problem(ReasonCode.MALFORMED_KEY, e, sid))
      p = SourceAuthorProfile(
        profileKey = key,
        namespace = ns,
        sourceAuthorId = sourceAuthorId,
        displayName = TextNorm.collapseWhitespace(displayName),
        nameVariants = WorkBuilder.cleanList(nameVariants).distinct,
        externalIds = TreeMap.from(
          externalIds
            .map((k, vs) => k -> WorkBuilder.cleanList(vs).distinct)
            .filter(_._2.nonEmpty)
        ),
        affiliationIds = WorkBuilder.cleanList(affiliationIds).distinct,
        affiliationNames = WorkBuilder.cleanList(affiliationNames).distinct,
        provenance = ctx.provenance(RecordKind.SourceAuthorProfile, sourceAuthorId, raw)
      )
      valid <- Validation.validate(p).left.map(es =>
        Problem(ReasonCode.CONTRACT_VALIDATION_FAILED, es.map(_.toString).mkString("; "), sid)
      )
    yield NormalizedProfile(valid, derived, flags)

  /** Normalizes an ORCID iD for a profile's `externalIds`; a malformed one is dropped and flagged.
    */
  private[sources] def orcid(raw: Option[String], flags: Flags): Option[String] =
    raw.map(_.trim).filter(_.nonEmpty).flatMap { o =>
      ResearcherId.normalizeOrcid(o) match
        case Right(v) => Some(v)
        case Left(err) => flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> err; None
    }

/** Shared OpenAlex helpers: short IDs and `{id, display_name}` entities. */
object OpenAlexEntities:
  private val Prefix = "(?i)^https://openalex\\.org/".r
  def shortId(s: String): String = Prefix.replaceFirstIn(s.trim, "")

  /** An `{id, display_name}` entity whose short ID must be `<letter><digits>`. A malformed ID is
    * dropped with a flag; a missing ID or name means there is nothing to emit.
    */
  def entity(
      e: ujson.Obj,
      letter: String,
      flags: Flags,
      sid: Option[String]
  ): Either[Problem, Option[(String, String)]] =
    for
      rawId <- Js.str(e, "id", sid)
      name <- Js.str(e, "display_name", sid)
    yield (rawId.map(shortId), name) match
      case (Some(s), Some(n)) if s.matches(s"^$letter[0-9]+$$") => Some((s"openalex:$s", n))
      case (Some(s), _) if !s.matches(s"^$letter[0-9]+$$") =>
        flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> s"malformed OpenAlex ID '$s'"; None
      case _ => None

  /** Institutions of an OpenAlex list (`institutions[]`, `last_known_institutions[]`): their
    * namespaced IDs, printed names, and derived Institution records.
    */
  def institutions(
      insts: Vector[ujson.Obj],
      ctx: SourceContext,
      flags: Flags,
      sid: Option[String]
  ): Either[Problem, (Vector[String], Vector[String], Vector[Derived])] =
    Js.sequence(insts.map(i =>
      for
        e <- entity(i, "I", flags, sid)
        ror <- Js.str(i, "ror", sid)
        name <- Js.str(i, "display_name", sid)
      yield (e, ror, name)
    )).map { xs =>
      val derived = xs.flatMap { (e, ror, _) =>
        e.map { (iid, n) =>
          val inst = Institution(
            iid,
            n,
            ror,
            None,
            ctx.provenance(RecordKind.Institution, iid.stripPrefix("openalex:"), n)
          )
          Derived("institution", iid, WireCodec.encode(inst))
        }
      }
      (xs.flatMap(_._1.map(_._1)), xs.flatMap(_._3), derived)
    }

/** OpenAlex work objects (sample shape: `id`, `doi`, `title`/`display_name`, `publication_year`,
  * `type`, `primary_location.source`, `authorships[]`, `topics[]`).
  */
object OpenAlexWorks extends WorkNormalizer:
  import SourceNormalizers.*
  import OpenAlexEntities.*
  val dataset = SourceType.OpenAlex
  val inputKind = "openalex-works"

  def normalize(line: String, ctx: SourceContext): Either[Problem, Normalized] =
    Js.parseObject(line).flatMap { o =>
      Js.str(o, "id") match
        case Left(p) => Left(p)
        case Right(None) => Left(Problem(ReasonCode.MISSING_KEY, "no id", None))
        case Right(Some(rawId)) =>
          WorkId.normalize(WorkNamespace.OpenAlex, rawId) match
            case Left(e) => Left(Problem(ReasonCode.MALFORMED_KEY, e, Some(rawId)))
            case Right(native) => work(o, native, line, ctx).left.map(withId(_, Some(native)))
    }

  private def work(o: ujson.Obj, id: String, raw: String, ctx: SourceContext) =
    val flags = Flags()
    val sid = Some(id)
    for
      title0 <- Js.str(o, "title", sid)
      display <- Js.str(o, "display_name", sid)
      title <- required(title0.orElse(display), "title", id)
      year <- Js.int(o, "publication_year", sid)
      recordType <- Js.str(o, "type", sid)
      doiRaw <- Js.str(o, "doi", sid)
      venue <- venueOf(o, ctx, flags, sid)
      authorships <- Js.objs(o, "authorships", sid)
      authored <- Js.sequence(authorships.map(a => authorship(a, ctx, flags, sid)))
      mentions <- checkedMentions(authored.map(_._1), id)
      topics <- Js.objs(o, "topics", sid).flatMap(ts =>
        Js.sequence(ts.map(t => entity(t, "T", flags, sid)))
      )
      result <- finish(
        ctx,
        WorkInput(
          workId = s"openalex:$id",
          sourceRecordId = id,
          recordType = recordType,
          title = title,
          year = year,
          venueId = venue._1,
          venueName = venue._2,
          doi = WorkBuilder.doi(doiRaw, flags),
          arxivId = None,
          eeLinks = Vector.empty,
          urls = Vector.empty,
          externalIds = Map.empty,
          topicIds = topics.flatten.map(_._1),
          mentions = mentions
        ),
        raw,
        venue._3.toVector.map(v => Derived("venue", v.venueId, WireCodec.encode(v))) ++
          authored.flatMap(_._2) ++
          topics.flatten.map { (tid, name) =>
            val t =
              Topic(tid, name, ctx.provenance(RecordKind.Topic, tid.stripPrefix("openalex:"), name))
            Derived("topic", t.topicId, WireCodec.encode(t))
          },
        flags.result()
      )
    yield result

  /** `primary_location.source`: venue ID (core VenueId, OpenAlex namespace), printed name, and the
    * derived Venue when both exist. A malformed source ID is dropped with a flag; the name is kept.
    */
  private def venueOf(o: ujson.Obj, ctx: SourceContext, flags: Flags, sid: Option[String])
      : Either[Problem, (Option[String], Option[String], Option[Venue])] =
    for
      loc <- Js.obj(o, "primary_location", sid)
      src <- loc.fold[Either[Problem, Option[ujson.Obj]]](Right(None))(Js.obj(_, "source", sid))
      rawId <- src.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "id", sid))
      name <- src.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "display_name", sid))
    yield
      val vid = rawId.flatMap { r =>
        VenueId.fromSource(VenueNamespace.OpenAlex, r) match
          case Right(v) => Some(v)
          case Left(err) => flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> err; None
      }
      val venue =
        for
          v <- vid
          n <- name
        yield Venue(v, n, None, ctx.provenance(RecordKind.Venue, v.stripPrefix("openalex:"), n))
      (vid, name, venue)

  private def authorship(a: ujson.Obj, ctx: SourceContext, flags: Flags, sid: Option[String])
      : Either[Problem, (MentionInput, Vector[Derived])] =
    for
      author <- Js.obj(a, "author", sid)
      authorId <- author.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "id", sid))
      display <-
        author.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "display_name", sid))
      orcid <- author.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "orcid", sid))
      rawName <- Js.str(a, "raw_author_name", sid)
      insts <- Js.objs(a, "institutions", sid)
      inst <- institutions(insts, ctx, flags, sid)
    yield
      val sourceAuthorId = authorId.flatMap { s =>
        ResearcherId.fromOpenAlex(s) match
          case Right(v) => Some(v.stripPrefix("openalex:"))
          case Left(err) => flags += ReasonCode.MALFORMED_IDENTIFIER_DROPPED -> err; None
      }
      val name = rawName.orElse(display).getOrElse("")
      val (instIds, instNames, derived) = inst
      (
        MentionInput(name, TextNorm.normalize(name), sourceAuthorId, orcid, instNames, instIds),
        derived
      )

/** OpenAlex author objects → SourceAuthorProfile (sample shape: `id`, `orcid`, `display_name`,
  * `display_name_alternatives[]`, `last_known_institutions[]`). `works_count` and `updated_date`
  * have no profile field; they stay in the raw record (content hash).
  */
object OpenAlexAuthors extends ProfileNormalizer:
  import SourceNormalizers.*
  import OpenAlexEntities.*
  val dataset = SourceType.OpenAlex
  val inputKind = "openalex-authors"
  val namespace = SourceAuthorNamespace.OpenAlex

  def normalize(line: String, ctx: SourceContext): Either[Problem, NormalizedProfile] =
    Js.parseObject(line).flatMap { o =>
      Js.str(o, "id") match
        case Left(p) => Left(p)
        case Right(None) => Left(Problem(ReasonCode.MISSING_KEY, "no id", None))
        case Right(Some(rawId)) =>
          SourceAuthorKey.normalize(namespace, rawId) match
            case Left(e) => Left(Problem(ReasonCode.MALFORMED_KEY, e, Some(rawId)))
            case Right(id) => author(o, id, line, ctx).left.map(withId(_, Some(id)))
    }

  private def author(o: ujson.Obj, id: String, raw: String, ctx: SourceContext) =
    val flags = Flags()
    val sid = Some(id)
    for
      name <- Js.str(o, "display_name", sid).flatMap(required(_, "display_name", id))
      alternatives <- Js.strings(o, "display_name_alternatives", sid)
      orcidRaw <- Js.str(o, "orcid", sid)
      insts <- Js.objs(o, "last_known_institutions", sid)
      inst <- institutions(insts, ctx, flags, sid)
      orcidValue = orcid(orcidRaw, flags)
      result <- profile(
        ctx,
        namespace,
        id,
        name,
        alternatives,
        orcidValue.toVector.map(v => "orcid" -> Vector(v)),
        inst._1,
        inst._2,
        raw,
        inst._3,
        flags.result()
      )
    yield result

/** Semantic Scholar author records → SourceAuthorProfile (sample shape: `authorid`,
  * `externalids.{ORCID, DBLP[]}`, `name`, `aliases[]`). S2 lists DBLP person names as an array;
  * they are kept under `dblp` in source order. `papercount` stays in the raw record.
  */
object SemanticScholarAuthors extends ProfileNormalizer:
  import SourceNormalizers.*
  val dataset = SourceType.SemanticScholar
  val inputKind = "s2-authors"
  val namespace = SourceAuthorNamespace.SemanticScholar

  def normalize(line: String, ctx: SourceContext): Either[Problem, NormalizedProfile] =
    Js.parseObject(line).flatMap { o =>
      Js.idString(o, "authorid") match
        case Left(p) => Left(p)
        case Right(None) => Left(Problem(ReasonCode.MISSING_KEY, "no authorid", None))
        case Right(Some(rawId)) =>
          SourceAuthorKey.normalize(namespace, rawId) match
            case Left(e) => Left(Problem(ReasonCode.MALFORMED_KEY, e, Some(rawId)))
            case Right(id) => author(o, id, line, ctx).left.map(withId(_, Some(id)))
    }

  private def author(o: ujson.Obj, id: String, raw: String, ctx: SourceContext) =
    val flags = Flags()
    val sid = Some(id)
    for
      name <- Js.str(o, "name", sid).flatMap(required(_, "name", id))
      aliases <- Js.strings(o, "aliases", sid)
      ext <- Js.obj(o, "externalids", sid)
      orcidRaw <- ext.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "ORCID", sid))
      dblp <- ext.fold[Either[Problem, Vector[String]]](Right(Vector.empty))(
        Js.strings(_, "DBLP", sid)
      )
      orcidValue = orcid(orcidRaw, flags)
      result <- profile(
        ctx,
        namespace,
        id,
        name,
        aliases,
        orcidValue.toVector.map(v => "orcid" -> Vector(v)) :+ ("dblp" -> dblp),
        Vector.empty,
        Vector.empty,
        raw,
        Vector.empty,
        flags.result()
      )
    yield result

/** ORCID records → SourceAuthorProfile (sample shape: `orcid-identifier.path`,
  * `person.name.{given-names,family-name}.value`, employment organization names). The display name
  * is given and family name joined by one space. The record's works list has no profile field; it
  * stays in the raw record (content hash). ORCID `uri` is redundant with the iD.
  */
object OrcidRecords extends ProfileNormalizer:
  import SourceNormalizers.*
  val dataset = SourceType.Orcid
  val inputKind = "orcid-records"
  val namespace = SourceAuthorNamespace.Orcid

  def normalize(line: String, ctx: SourceContext): Either[Problem, NormalizedProfile] =
    Js.parseObject(line).flatMap { o =>
      Js.obj(o, "orcid-identifier")
        .flatMap(_.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "path"))) match
        case Left(p) => Left(p)
        case Right(None) => Left(Problem(ReasonCode.MISSING_KEY, "no orcid-identifier.path", None))
        case Right(Some(rawId)) =>
          SourceAuthorKey.normalize(namespace, rawId) match
            case Left(e) => Left(Problem(ReasonCode.MALFORMED_KEY, e, Some(rawId)))
            case Right(id) => record(o, id, line, ctx).left.map(withId(_, Some(id)))
    }

  /** `<parent>.<name>.value` as an optional string. */
  private def valueOf(parent: Option[ujson.Obj], name: String, sid: Option[String]) =
    parent.fold[Either[Problem, Option[ujson.Obj]]](Right(None))(Js.obj(_, name, sid))
      .flatMap(_.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "value", sid)))

  private def record(o: ujson.Obj, id: String, raw: String, ctx: SourceContext) =
    val sid = Some(id)
    for
      person <- Js.obj(o, "person", sid)
      nameObj <-
        person.fold[Either[Problem, Option[ujson.Obj]]](Right(None))(Js.obj(_, "name", sid))
      given0 <- valueOf(nameObj, "given-names", sid)
      family <- valueOf(nameObj, "family-name", sid)
      displayName <- required(
        Some(Vector(given0, family).flatten.map(_.trim).filter(_.nonEmpty).mkString(" "))
          .filter(_.nonEmpty),
        "person.name",
        id
      )
      employers <- employments(o, sid)
      result <- profile(
        ctx,
        namespace,
        id,
        displayName,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        employers,
        raw,
        Vector.empty,
        Vector.empty
      )
    yield result

  /** `activities-summary.employments.affiliation-group[].summaries[].employment-summary
    * .organization.name`, in source order.
    */
  private def employments(o: ujson.Obj, sid: Option[String]): Either[Problem, Vector[String]] =
    def objOpt(p: Option[ujson.Obj], n: String) =
      p.fold[Either[Problem, Option[ujson.Obj]]](Right(None))(Js.obj(_, n, sid))
    for
      act <- Js.obj(o, "activities-summary", sid)
      emp <- objOpt(act, "employments")
      groups <- emp.fold[Either[Problem, Vector[ujson.Obj]]](Right(Vector.empty))(
        Js.objs(_, "affiliation-group", sid)
      )
      summaries <- Js.sequence(groups.map(Js.objs(_, "summaries", sid))).map(_.flatten)
      names <- Js.sequence(summaries.map { s =>
        for
          es <- Js.obj(s, "employment-summary", sid)
          org <- objOpt(es, "organization")
          n <- org.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, "name", sid))
        yield n
      })
    yield names.flatten

/** Crossref work objects (sample shape: `DOI`, `type`, `title[]`, `container-title[]`,
  * `issued.date-parts`, `author[]` with `given`/`family`/`name`, `ORCID`, `affiliation[].name`).
  * `container-title` gives `venueName` (the first non-blank entry, as printed); Crossref gives no
  * venue identifier, so there is no venue ID.
  */
object CrossrefWorks extends WorkNormalizer:
  import SourceNormalizers.*
  val dataset = SourceType.Crossref
  val inputKind = "crossref-works"

  def normalize(line: String, ctx: SourceContext): Either[Problem, Normalized] =
    Js.parseObject(line).flatMap { o =>
      Js.str(o, "DOI") match
        case Left(p) => Left(p)
        case Right(None) => Left(Problem(ReasonCode.MISSING_KEY, "no DOI", None))
        case Right(Some(rawDoi)) =>
          WorkId.normalizeDoi(rawDoi) match
            case Left(e) => Left(Problem(ReasonCode.MALFORMED_KEY, e, Some(rawDoi)))
            case Right(doi) => work(o, doi, line, ctx).left.map(withId(_, Some(doi)))
    }

  private def work(o: ujson.Obj, doi: String, raw: String, ctx: SourceContext) =
    val flags = Flags()
    val sid = Some(doi)
    for
      titles <- Js.strings(o, "title", sid)
      title <- required(titles.map(_.trim).find(_.nonEmpty), "title", doi)
      containers <- Js.strings(o, "container-title", sid)
      recordType <- Js.str(o, "type", sid)
      year <- yearOf(o, sid)
      authors <- Js.objs(o, "author", sid)
      ms <- Js.sequence(authors.map(a => mention(a, sid)))
      mentions <- checkedMentions(ms, doi)
      result <- finish(
        ctx,
        WorkInput(
          workId = s"doi:$doi",
          sourceRecordId = doi,
          recordType = recordType,
          title = title,
          year = year,
          venueId = None,
          venueName = containers.map(_.trim).find(_.nonEmpty),
          doi = Some(doi),
          arxivId = None,
          eeLinks = Vector.empty,
          urls = Vector.empty,
          externalIds = Map.empty,
          topicIds = Vector.empty,
          mentions = mentions
        ),
        raw,
        Vector.empty,
        flags.result()
      )
    yield result

  /** `issued.date-parts[0][0]` when present; it must be an integer. */
  private def yearOf(o: ujson.Obj, sid: Option[String]): Either[Problem, Option[Int]] =
    Js.obj(o, "issued", sid).flatMap {
      case None => Right(None)
      case Some(issued) =>
        Js.arr(issued, "date-parts", sid).flatMap { dateParts =>
          dateParts.headOption match
            case None => Right(None)
            case Some(ujson.Arr(parts)) if parts.isEmpty => Right(None)
            case Some(ujson.Arr(parts)) =>
              parts.head match
                case ujson.Num(n) if n.isWhole => Right(Some(n.toInt))
                case v =>
                  Left(Problem(ReasonCode.MALFORMED_FIELD, s"issued.date-parts year: $v", sid))
            case Some(v) =>
              Left(Problem(ReasonCode.MALFORMED_FIELD, s"issued.date-parts[0]: $v", sid))
        }
    }

  private def mention(a: ujson.Obj, sid: Option[String]): Either[Problem, MentionInput] =
    for
      givenName <- Js.str(a, "given", sid)
      family <- Js.str(a, "family", sid)
      name <- Js.str(a, "name", sid)
      orcid <- Js.str(a, "ORCID", sid)
      affs <- Js.objs(a, "affiliation", sid)
      affNames <- Js.sequence(affs.map(Js.str(_, "name", sid)))
    yield
      val raw = name.getOrElse(Vector(givenName, family).flatten.mkString(" "))
      MentionInput(raw, TextNorm.normalize(raw), None, orcid, affNames.flatten, Vector.empty)

/** Semantic Scholar paper records (sample shape: `corpusid`, `externalids.{DOI,ArXiv,DBLP}`,
  * `title`, `authors[].{authorId,name}`, `year`, `venue`). `externalids.DBLP` becomes
  * `externalIds("dblp")` (WorkId-normalized; malformed → dropped with a flag); `venue` becomes
  * `venueName`. The sample has no record type, so `recordType` is None.
  */
object SemanticScholarPapers extends WorkNormalizer:
  import SourceNormalizers.*
  val dataset = SourceType.SemanticScholar
  val inputKind = "s2-papers"

  def normalize(line: String, ctx: SourceContext): Either[Problem, Normalized] =
    Js.parseObject(line).flatMap { o =>
      Js.idString(o, "corpusid") match
        case Left(p) => Left(p)
        case Right(None) => Left(Problem(ReasonCode.MISSING_KEY, "no corpusid", None))
        case Right(Some(rawId)) =>
          WorkId.normalize(WorkNamespace.SemanticScholar, rawId) match
            case Left(e) => Left(Problem(ReasonCode.MALFORMED_KEY, e, Some(rawId)))
            case Right(id) => work(o, id, line, ctx).left.map(withId(_, Some(id)))
    }

  private def work(o: ujson.Obj, id: String, raw: String, ctx: SourceContext) =
    val flags = Flags()
    val sid = Some(id)
    def extStr(ext: Option[ujson.Obj], name: String) =
      ext.fold[Either[Problem, Option[String]]](Right(None))(Js.str(_, name, sid))
    for
      title <- Js.str(o, "title", sid).flatMap(required(_, "title", id))
      year <- Js.int(o, "year", sid)
      venue <- Js.str(o, "venue", sid)
      ext <- Js.obj(o, "externalids", sid)
      doiRaw <- extStr(ext, "DOI")
      arxivRaw <- extStr(ext, "ArXiv")
      dblpRaw <- extStr(ext, "DBLP")
      authors <- Js.objs(o, "authors", sid)
      ms <- Js.sequence(authors.map { a =>
        for
          aid <- Js.idString(a, "authorId", sid)
          name <- Js.str(a, "name", sid)
        yield MentionInput(
          name.getOrElse(""),
          TextNorm.normalize(name.getOrElse("")),
          aid,
          None,
          Vector.empty,
          Vector.empty
        )
      })
      mentions <- checkedMentions(ms, id)
      result <- finish(
        ctx,
        WorkInput(
          workId = s"s2:$id",
          sourceRecordId = id,
          recordType = None,
          title = title,
          year = year,
          venueId = None,
          venueName = venue,
          doi = WorkBuilder.doi(doiRaw, flags),
          arxivId = WorkBuilder.arxiv(arxivRaw, flags),
          eeLinks = Vector.empty,
          urls = Vector.empty,
          externalIds = WorkBuilder.externalWorkId(WorkNamespace.Dblp, dblpRaw, flags).toMap,
          topicIds = Vector.empty,
          mentions = mentions
        ),
        raw,
        Vector.empty,
        flags.result()
      )
    yield result
