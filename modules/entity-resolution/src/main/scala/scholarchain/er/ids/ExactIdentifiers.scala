package scholarchain.er.ids

import scholarchain.core.ids.SourceAuthorKey
import scholarchain.core.model.{SourceAuthorNamespace, SourceType, WorkRecord}
import scholarchain.er.model.{ErContext, MentionRef}
import scholarchain.er.normalize.ErNormalize

/** Exact-identifier namespaces.
  *
  * @param authoritative
  *   an identifier that names exactly one entity: agreement is sufficient for an exact-ID match,
  *   and disagreement (both sides carry values, none shared) is evidence that the two records are
  *   different entities. When authoritative namespaces both agree and disagree, or disagree while
  *   other evidence says "same", the outcome is CONFLICT, never a silent merge. Repository URLs are
  *   not authoritative: several works can share one repository and one work can cite several, so a
  *   repository only supports (feature `id.repository.agree`).
  * @param personIdentity
  *   a namespace that names one person (ORCID, DBLP person, OpenAlex author, S2 author)
  */
enum IdNamespace(val wire: String, val forWorks: Boolean, val authoritative: Boolean):
  case Doi extends IdNamespace("doi", true, true)
  case Arxiv extends IdNamespace("arxiv", true, true)
  case DblpKey extends IdNamespace("dblp", true, true)
  case OpenAlexWork extends IdNamespace("openalex", true, true)
  case S2Paper extends IdNamespace("s2", true, true)
  case Repository extends IdNamespace("repository", true, false)
  case Orcid extends IdNamespace("orcid", false, true)
  case DblpPerson extends IdNamespace("dblp-person", false, true)
  case OpenAlexAuthor extends IdNamespace("openalex-author", false, true)
  case S2Author extends IdNamespace("s2-author", false, true)

  def personIdentity: Boolean = !forWorks

/** Identifier values per namespace for one record. Values are er-normalize normalized. */
final case class IdSet(values: Map[IdNamespace, Set[String]]):
  def get(ns: IdNamespace): Set[String] = values.getOrElse(ns, Set.empty)
  def all: Set[String] = values.values.flatten.toSet
  def ++(o: IdSet): IdSet =
    IdSet((values.keySet ++ o.values.keySet).map(ns => ns -> (get(ns) ++ o.get(ns))).toMap)

  /** Person-identity namespaces holding more than one distinct value (an internally ambiguous
    * record, for example a profile that conflates two people).
    */
  def multiValuedPersonNamespaces: Vector[IdNamespace] =
    IdNamespace.values.toVector.filter(ns => ns.personIdentity && get(ns).size > 1)

  /** `<namespace>:<value>` strings, sorted. */
  def wireStrings: Vector[String] =
    values.toVector.flatMap((ns, vs) => vs.toVector.map(v => s"${ns.wire}:$v")).sorted

/** An identifier a source author profile asserts for a mention, with the asserting profile. */
final case class AssertedId(namespace: IdNamespace, value: String, profileKey: String)

/** A mention's identifiers, split by where they come from.
  *
  * @param stated
  *   identifiers on the record itself: the mention's ORCID iD, its own source author key (DBLP
  *   person, OpenAlex author, S2 author), and the iD of the ORCID record joined through that ORCID
  * @param asserted
  *   identifiers present only because the mention's source author profile asserts them
  */
final case class MentionIds(stated: IdSet, asserted: Vector[AssertedId]):
  def assertedSet: IdSet =
    IdSet(asserted.groupMap(_.namespace)(_.value).view.mapValues(_.toSet).toMap)

  /** Stated and asserted values together (the er-features-v1 identifier set). */
  def full: IdSet = stated ++ assertedSet

  /** The identifiers that decide EXACT_ID under `rules`. */
  def authoritative(rules: IdRules): IdSet = if rules.profileIdsAuthoritative then full else stated

/** Identifier rules of a policy generation (see MatchPolicy.idRules).
  *
  * @param arxivDoiAsArxiv
  *   er-normalize-v2: a `10.48550/arXiv.<id>` DOI is the arXiv identifier `<id>`
  * @param profileIdsAuthoritative
  *   er-features-v1: profile-asserted identifiers decide EXACT_ID like record-stated ones
  * @param versionOf
  *   detect the preprint / version-of-record relation between works (positive preprint evidence
  *   required on the preprint side, see ExactIdentifiers.workRelation)
  * @param assertedDblpRequiresKey
  *   a profile-asserted DBLP value counts as a person identifier only when it resolves to one DBLP
  *   person key (ExactIdentifiers.dblpPersonKey): a key known in the snapshot, a value carrying a
  *   DBLP homonym number (` 0001`; a person key by DBLP's own convention even when the snapshot
  *   lacks its record), or a name that maps to exactly one key in the snapshot. Other values (for
  *   example the DBLP name lists of Semantic Scholar authors) are not identifiers (review A3,
  *   wording corrected in review-03 N2)
  */
final case class IdRules(
    arxivDoiAsArxiv: Boolean,
    profileIdsAuthoritative: Boolean,
    versionOf: Boolean,
    assertedDblpRequiresKey: Boolean = false
)

object IdRules:
  /** The er-policy-v1 rules. */
  val V1: IdRules =
    IdRules(arxivDoiAsArxiv = false, profileIdsAuthoritative = true, versionOf = false)

/** Result of comparing two identifier sets. */
final case class IdComparison(agree: Vector[IdNamespace], disagree: Vector[IdNamespace]):
  def authoritativeAgree: Vector[IdNamespace] = agree.filter(_.authoritative)
  def authoritativeDisagree: Vector[IdNamespace] = disagree.filter(_.authoritative)
  def hasAgreement: Boolean = authoritativeAgree.nonEmpty
  def hasDisagreement: Boolean = authoritativeDisagree.nonEmpty

/** Typed relation between two distinct work records. */
enum WorkRelation:
  /** `preprintId` is a preprint whose version of record is `versionOfRecordId`. */
  case VersionOf(preprintId: String, versionOfRecordId: String)

/** Two distinct work records whose only authoritative agreement is arXiv, where exactly one side
  * carries a DOI and any disagreement is only between record keys. They are the same work or a
  * preprint and its version of record; the identifiers alone cannot tell which.
  */
final case class ArxivOnlyAgreement(doiSideId: String, noDoiSideId: String)

/** Exact-identifier extraction and comparison.
  *
  * Work identifiers: DOI (the `doi` field and DOI resolver links in `eeLinks`/`urls`), arXiv (field
  * and arxiv.org links; under er-normalize-v2 also `10.48550/arXiv.<id>` DOIs), DBLP key (a `dblp:`
  * work ID or `externalIds("dblp")`), OpenAlex work (`openalex:` work ID or
  * `externalIds("openalex")`), Semantic Scholar paper (`s2:` work ID or `externalIds("s2")`),
  * repository URL (code-host links in `eeLinks`/`urls`).
  *
  * Mention identifiers: stated ones (the mention's own ORCID iD and source author key) and asserted
  * ones (`orcid`, `dblp`, `openalex`, `s2`/`semantic_scholar` values of its source author profile,
  * the profile whose key is SourceAuthorKey.of(source namespace, source author ID), or the ORCID
  * record joined through the mention's iD). Under er-features-v1 both kinds are authoritative;
  * under er-features-v2 only stated identifiers are, and asserted ones are features. A value that
  * does not normalize is ignored, never guessed.
  */
object ExactIdentifiers:
  private def put(m: Map[IdNamespace, Set[String]], ns: IdNamespace, v: Option[String]) =
    v.fold(m)(x => m.updated(ns, m.getOrElse(ns, Set.empty) + x))

  private def putLink(m: Map[IdNamespace, Set[String]], k: ErNormalize.LinkKind) = k match
    case ErNormalize.LinkKind.Doi(d) => put(m, IdNamespace.Doi, Some(d))
    case ErNormalize.LinkKind.Arxiv(a) => put(m, IdNamespace.Arxiv, Some(a))
    case ErNormalize.LinkKind.Repository(r) => put(m, IdNamespace.Repository, Some(r))
    case ErNormalize.LinkKind.Other => m

  /** Work identifiers under er-policy-v1 rules. */
  def ofWork(w: WorkRecord): IdSet = ofWork(w, IdRules.V1)

  def ofWork(w: WorkRecord, rules: IdRules): IdSet =
    val ad = rules.arxivDoiAsArxiv
    var m = Map.empty[IdNamespace, Set[String]]
    w.doi.flatMap(ErNormalize.doi).foreach(d => m = putLink(m, ErNormalize.workDoi(d, ad)))
    m = put(m, IdNamespace.Arxiv, w.arxivId.flatMap(ErNormalize.arxiv))
    (w.eeLinks ++ w.urls).foreach(u => m = putLink(m, ErNormalize.classifyLink(u, ad)))
    val i = w.workId.indexOf(':')
    val (prefix, rest) =
      if i > 0 then (w.workId.substring(0, i), w.workId.substring(i + 1)) else ("", "")
    prefix match
      case "dblp" => m = put(m, IdNamespace.DblpKey, ErNormalize.dblpKey(rest))
      case "openalex" => m = put(m, IdNamespace.OpenAlexWork, ErNormalize.openAlexWork(rest))
      case "s2" => m = put(m, IdNamespace.S2Paper, ErNormalize.semanticScholar(rest))
      case "doi" => ErNormalize.doi(rest).foreach(d => m = putLink(m, ErNormalize.workDoi(d, ad)))
      case "arxiv" => m = put(m, IdNamespace.Arxiv, ErNormalize.arxiv(rest))
      case _ => ()
    m = put(m, IdNamespace.DblpKey, w.externalIds.get("dblp").flatMap(ErNormalize.dblpKey))
    m = put(
      m,
      IdNamespace.OpenAlexWork,
      w.externalIds.get("openalex").flatMap(ErNormalize.openAlexWork)
    )
    m = put(m, IdNamespace.S2Paper, w.externalIds.get("s2").flatMap(ErNormalize.semanticScholar))
    IdSet(m)

  private def sourceNamespace(s: SourceType): Option[SourceAuthorNamespace] = s match
    case SourceType.Dblp => Some(SourceAuthorNamespace.DblpPerson)
    case SourceType.OpenAlex => Some(SourceAuthorNamespace.OpenAlex)
    case SourceType.SemanticScholar => Some(SourceAuthorNamespace.SemanticScholar)
    case SourceType.Orcid => Some(SourceAuthorNamespace.Orcid)
    case _ => None

  /** The source author profile keys a mention links to (own source key, and its ORCID record). */
  def profileKeys(ref: MentionRef): Vector[String] =
    val own =
      for
        ns <- sourceNamespace(ref.work.source)
        id <- ref.mention.sourceAuthorId
        key <- SourceAuthorKey.of(ns, id).toOption
      yield key
    val orcidRecord = ref.mention.orcid.flatMap(ErNormalize.orcid)
      .flatMap(o => SourceAuthorKey.of(SourceAuthorNamespace.Orcid, o).toOption)
    (own.toVector ++ orcidRecord.toVector).distinct

  /** A mention's stated and profile-asserted identifiers. */
  def mentionIds(ref: MentionRef, ctx: ErContext): MentionIds =
    var m = Map.empty[IdNamespace, Set[String]]
    m = put(m, IdNamespace.Orcid, ref.mention.orcid.flatMap(ErNormalize.orcid))
    val sid = ref.mention.sourceAuthorId
    ref.work.source match
      case SourceType.Dblp =>
        m = put(m, IdNamespace.DblpPerson, sid.flatMap(ErNormalize.dblpPerson))
      case SourceType.OpenAlex =>
        m = put(m, IdNamespace.OpenAlexAuthor, sid.flatMap(ErNormalize.openAlexAuthor))
      case SourceType.SemanticScholar =>
        m = put(m, IdNamespace.S2Author, sid.flatMap(ErNormalize.semanticScholar))
      case _ => ()
    val asserted = Vector.newBuilder[AssertedId]
    profileKeys(ref).flatMap(k => ctx.profiles.get(k).map(k -> _)).foreach { (key, p) =>
      // The ORCID record joined through the mention's own iD restates that iD.
      if p.namespace == SourceAuthorNamespace.Orcid then
        m = put(m, IdNamespace.Orcid, ErNormalize.orcid(p.sourceAuthorId))
      def values(keys: String*): Vector[String] =
        keys.toVector.flatMap(p.externalIds.getOrElse(_, Vector.empty))
      def add(ns: IdNamespace, f: String => Option[String], keys: String*): Unit =
        values(keys*).flatMap(f).foreach(v => asserted += AssertedId(ns, v, key))
      add(IdNamespace.Orcid, ErNormalize.orcid, "orcid")
      add(IdNamespace.DblpPerson, ErNormalize.dblpPerson, "dblp")
      add(IdNamespace.OpenAlexAuthor, ErNormalize.openAlexAuthor, "openalex")
      add(IdNamespace.S2Author, ErNormalize.semanticScholar, "s2", "semantic_scholar")
    }
    MentionIds(IdSet(m), asserted.result().distinct)

  /** Stated and asserted identifiers together (the er-features-v1 set; also the blocking keys). */
  def ofMention(ref: MentionRef, ctx: ErContext): IdSet = mentionIds(ref, ctx).full

  /** Namespaces where both sides carry values: shared value = agree, no shared value = disagree. */
  def compare(a: IdSet, b: IdSet): IdComparison =
    val both = IdNamespace.values.toVector.filter(ns => a.get(ns).nonEmpty && b.get(ns).nonEmpty)
    val (agree, disagree) = both.partition(ns => a.get(ns).intersect(b.get(ns)).nonEmpty)
    IdComparison(agree, disagree)

  /** Comparison of person namespaces that involve an asserted value: both sides carry values
    * (stated or asserted) and not both sides only stated ones, which the authoritative comparison
    * already decides.
    */
  def compareAsserted(a: MentionIds, b: MentionIds): IdComparison =
    val (fa, fb) = (a.full, b.full)
    val ns = IdNamespace.values.toVector.filter(n =>
      n.personIdentity && fa.get(n).nonEmpty && fb.get(n).nonEmpty &&
        !(a.stated.get(n).nonEmpty && b.stated.get(n).nonEmpty)
    )
    val (agree, disagree) = ns.partition(n => fa.get(n).intersect(fb.get(n)).nonEmpty)
    IdComparison(agree, disagree)

  /** Record-key namespaces: a preprint and its version of record are distinct records, so their
    * record keys may disagree without contradicting the relation. Under er-policy-v3 this is also
    * the set of namespaces whose disagreement the `duplicateSourceRecord` rule may exempt, only
    * when the DOI agrees and title, year, and authors corroborate (pairwise and in components).
    */
  val RecordKeyNamespaces: Set[IdNamespace] =
    Set(IdNamespace.DblpKey, IdNamespace.OpenAlexWork, IdNamespace.S2Paper)

  /** The arXiv-only agreement shape (see ArxivOnlyAgreement), or None. */
  def arxivOnlyAgreement(aId: String, a: IdSet, bId: String, b: IdSet): Option[ArxivOnlyAgreement] =
    val c = compare(a, b)
    val (da, db) = (a.get(IdNamespace.Doi).nonEmpty, b.get(IdNamespace.Doi).nonEmpty)
    Option.when(
      aId != bId && c.authoritativeAgree == Vector(IdNamespace.Arxiv) && da != db &&
        c.authoritativeDisagree.forall(RecordKeyNamespaces)
    )(if da then ArxivOnlyAgreement(aId, bId) else ArxivOnlyAgreement(bId, aId))

  /** DBLP key prefix of the arXiv CoRR mirror. */
  val DblpCorrPrefix: String = "journals/corr/"

  /** Venue-name tokens that name the arXiv preprint server (CoRR is DBLP's name for it). */
  val PreprintVenueTokens: Set[String] = Set("corr", "arxiv")

  /** Positive evidence that a record IS a preprint, as reason codes (empty when there is none):
    *   - `preprint-evidence:arxiv-doi`: the record itself carries an arXiv DOI (`10.48550/arXiv.`)
    *     in its DOI field, its DOI-prefixed work ID, or a DOI link;
    *   - `preprint-evidence:arxiv-record`: the record comes from arXiv (`arxiv:` work ID);
    *   - `preprint-evidence:dblp-corr-key`: its DBLP key is a CoRR key (`journals/corr/`);
    *   - `preprint-evidence:preprint-venue`: its venue name contains the token `corr` or `arxiv`.
    * Carrying an arXiv ID or an arxiv.org link is NOT such evidence: versions of record list their
    * arXiv preprint too. A missing DOI is NOT such evidence either (review A1): sources such as
    * Semantic Scholar often omit DOIs on the version of record.
    */
  def preprintEvidence(w: WorkRecord): Vector[String] =
    val i = w.workId.indexOf(':')
    val (prefix, rest) =
      if i > 0 then (w.workId.substring(0, i), w.workId.substring(i + 1)) else ("", "")
    val dois = (w.doi.toVector ++ Option.when(prefix == "doi")(rest).toVector ++
      (w.eeLinks ++ w.urls).filter(_.toLowerCase(java.util.Locale.ROOT).contains("doi.org/")))
      .flatMap(ErNormalize.doi)
    val dblpKeys = (Option.when(prefix == "dblp")(rest).toVector ++ w.externalIds.get("dblp"))
      .flatMap(ErNormalize.dblpKey)
    val venue = w.venueName.toVector.flatMap(v => ErNormalize.tokens(ErNormalize.title(v)))
    Vector(
      Option.when(dois.exists(_.startsWith(ErNormalize.ArxivDoiPrefix)))("arxiv-doi"),
      Option.when(prefix == "arxiv")("arxiv-record"),
      Option.when(dblpKeys.exists(_.startsWith(DblpCorrPrefix)))("dblp-corr-key"),
      Option.when(venue.exists(PreprintVenueTokens))("preprint-venue")
    ).flatten.map("preprint-evidence:" + _)

  /** VERSION_OF when the pair has the arXiv-only agreement shape AND the side without a DOI carries
    * positive preprint evidence (preprintEvidence). Without that evidence there is no relation: the
    * pair is the same work or a preprint and its version of record, undecidable from identifiers
    * (the resolver gives UNRESOLVED, `arxiv-only-agreement`).
    */
  def workRelation(a: WorkRecord, ia: IdSet, b: WorkRecord, ib: IdSet): Option[WorkRelation] =
    arxivOnlyAgreement(a.workId, ia, b.workId, ib).flatMap { s =>
      val pre = if s.noDoiSideId == a.workId then a else b
      Option.when(preprintEvidence(pre).nonEmpty)(WorkRelation.VersionOf(pre.workId, s.doiSideId))
    }

  /** The DBLP person key a profile-asserted DBLP value names, or None: the value itself when it is
    * a DBLP person key known in the snapshot (a DBLP mention's source author ID or a DBLP person
    * profile's ID) or carries a DBLP homonym number (` 0001`, a disambiguated key by DBLP's own
    * convention); else the one key whose DBLP profile display name, name variant, or DBLP mention
    * name equals the value. A value naming no key, or several keys, is not an identifier.
    */
  def dblpPersonKey(value: String, ctx: ErContext): Option[String] =
    ErNormalize.dblpPerson(value).flatMap { v =>
      if ctx.dblpPersonKeys(v) || ErNormalize.hasDblpHomonymNumber(v) then Some(v)
      else ctx.dblpNameKeys.get(v).filter(_.size == 1).map(_.head)
    }

  /** A mention's identifiers under `rules`: with `assertedDblpRequiresKey`, asserted DBLP values
    * are replaced by the DBLP person key they resolve to, and dropped when they resolve to none.
    */
  def mentionIds(ref: MentionRef, ctx: ErContext, rules: IdRules): MentionIds =
    val raw = mentionIds(ref, ctx)
    if !rules.assertedDblpRequiresKey then raw
    else
      raw.copy(asserted = raw.asserted.flatMap { a =>
        if a.namespace != IdNamespace.DblpPerson then Vector(a)
        else dblpPersonKey(a.value, ctx).map(k => a.copy(value = k)).toVector
      }.distinct)
