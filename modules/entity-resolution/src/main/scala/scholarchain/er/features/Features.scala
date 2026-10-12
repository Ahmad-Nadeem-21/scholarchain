package scholarchain.er.features

import scala.collection.immutable.TreeMap

import scholarchain.core.model.WorkRecord
import scholarchain.er.ids.{ExactIdentifiers, IdComparison, IdNamespace, IdRules}
import scholarchain.er.model.{ErContext, MentionRef}
import scholarchain.er.normalize.{ErNormalize, PersonName}

/** Feature names of `er-features-v1` and `er-features-v2`. Every feature value is finite and in [0,
  * 1]. A feature is present only when both records carry its inputs; an absent feature means "not
  * comparable" and contributes nothing to the score. Absent is never 0.
  */
object FeatureNames:
  // Researcher (MENTION_MENTION) features.
  val NameJaroWinkler = "name.jaro_winkler"
  val NameSurnameEqual = "name.surname_equal"
  val NameGivenCompatibility = "name.given_compatibility"
  val NameOrderSwapped = "name.order_swapped"
  val AuthorPositionEqual = "author.position_equal"
  val CoauthorOverlap = "coauthor.overlap"
  val AffiliationIdOverlap = "affiliation.id_overlap"
  val AffiliationNameSimilarity = "affiliation.name_similarity"
  val WorkTitleSimilarity = "work.title_similarity"
  val WorkYearCloseness = "work.year_closeness"
  val WorkVenueCompatibility = "work.venue_compatibility"
  val WorkSame = "work.same"
  val WorkLinked = "work.linked"
  val CitationOverlap = "citation.overlap"

  // Researcher features added by er-features-v2 (profile-asserted identifiers as features).
  val IdAssertedAgree = "id.asserted.agree"
  val IdAssertedDisagree = "id.asserted.disagree"

  // Work (WORK_WORK) features.
  val TitleSimilarity = "title.similarity"
  val YearCloseness = "year.closeness"
  val VenueCompatibility = "venue.compatibility"
  val AuthorsOverlap = "authors.overlap"
  val FirstAuthorMatch = "authors.first_author_match"
  val AuthorsCountRatio = "authors.count_ratio"
  val RepositoryAgree = "id.repository.agree"

  /** Recorded on every decision, never weighted directly (it shrinks the score, see Scorer). */
  val SourceReliability = "source.reliability"

  /** Recorded per namespace: `id.agree.<ns>` = 1 and `id.disagree.<ns>` = 1. Informational. */
  def idAgree(ns: IdNamespace): String = s"id.agree.${ns.wire}"
  def idDisagree(ns: IdNamespace): String = s"id.disagree.${ns.wire}"

  /** er-features-v1 researcher features. */
  val ResearcherV1: Vector[String] = Vector(
    NameJaroWinkler,
    NameSurnameEqual,
    NameGivenCompatibility,
    NameOrderSwapped,
    AuthorPositionEqual,
    CoauthorOverlap,
    AffiliationIdOverlap,
    AffiliationNameSimilarity,
    WorkTitleSimilarity,
    WorkYearCloseness,
    WorkVenueCompatibility,
    WorkSame,
    WorkLinked,
    CitationOverlap
  )

  /** er-features-v2 researcher features (v1 plus the asserted-identifier features). */
  val Researcher: Vector[String] = ResearcherV1 ++ Vector(IdAssertedAgree, IdAssertedDisagree)

  val Work: Vector[String] = Vector(
    TitleSimilarity,
    YearCloseness,
    VenueCompatibility,
    AuthorsOverlap,
    FirstAuthorMatch,
    AuthorsCountRatio,
    RepositoryAgree,
    CitationOverlap
  )

/** Parameters of the feature definitions that are policy data, not code (MatchPolicy
  * `featureParams`). Every default is the er-features-v1 definition.
  *
  * @param affiliationStopWords
  *   er-features-v2 (review-03 R1): generic institutional and function words removed from both
  *   printed affiliation names before `affiliation.name_similarity` is computed. Entries are single
  *   `ErNormalize.text` tokens. Empty is the er-features-v1 definition (no removal, and the v1
  *   comparability rule).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class FeatureParams(affiliationStopWords: Vector[String] = Vector.empty)
    derives upickle.default.ReadWriter

/** Feature functions of `er-features-v1`. Definitions:
  *
  * Names use ErNormalize.name (homonym suffix dropped, `Family, Given` reordered).
  *   - `name.jaro_winkler`: Jaro-Winkler of the two full normalized names.
  *   - `name.surname_equal`: 1 when the family tokens are equal; 0.5 when one family token occurs
  *     among the other's non-first tokens (compound family names such as `angstrom voel`); else 0.
  *   - `name.given_compatibility` (initials): given tokens are compared in order up to the shorter
  *     list; a pair is compatible when equal, or when one is a single letter equal to the other's
  *     first letter. Any incompatible pair gives 0. All pairs equal and equal counts give 1; all
  *     equal with differing counts give 0.8; any initial-only pair gives 0.6. Absent when either
  *     name has no given token.
  *   - `name.order_swapped`: 1 when the token multisets are equal but the order differs (name order
  *     variants such as family-first writing); 0 otherwise. Present for any two non-empty names.
  *   - `author.position_equal` (author order): present only when the two mentions sit on different
  *     records of the same work (`work.linked` = 1): 1 when the 1-based positions are equal.
  *   - `coauthor.overlap`: Jaccard of the two mentions' coauthor keys (`surname|initial`, or the
  *     surname for one-token names) taken from the other positions of each work. Absent when either
  *     mention has no coauthor.
  *   - `affiliation.id_overlap`: 1 when the mentions share an affiliation ID, 0 when both carry IDs
  *     but none is shared. `affiliation.name_similarity`: best token Jaccard over all pairs of
  *     printed affiliation names. Each is absent when either side has none (affiliation
  *     compatibility; missing affiliations are common and are not negative).
  *   - `work.title_similarity`, `work.year_closeness`, `work.venue_compatibility`: the work
  *     features below, applied to the two mentions' works.
  *   - `work.same`: 1 when both mentions are on the same work record (two author slots of one
  *     paper), else 0.
  *   - `work.linked`: 1 when the mentions are on different work records that share an authoritative
  *     work identifier and disagree on none; else 0.
  *   - `citation.overlap` (citation neighborhood): Jaccard of the works' cited-work sets; absent
  *     when either work has no known references (absent is not negative). No current source
  *     contract carries references, so it is absent everywhere today.
  *   - er-features-v2 only, `id.asserted.agree` / `id.asserted.disagree`: 1 when, in a
  *     person-identity namespace where both sides carry a value and at least one side's values
  *     include a profile-asserted one, the values share one (agree) or share none (disagree);
  *     absent otherwise. Profile assertions are third-party claims, so in v2 they are evidence for
  *     the score only and never decide EXACT_ID on their own.
  *   - er-features-v2 `work.linked` also holds for works that agree only on arXiv with a DOI on one
  *     side (ExactIdentifiers.arxivOnlyAgreement): the same work or a preprint and its version of
  *     record, which share their author list either way.
  *   - er-features-v2 asserted DBLP values count only when they resolve to one DBLP person key
  *     (ExactIdentifiers.dblpPersonKey); DBLP name lists are not identifiers (review A3).
  *   - er-features-v2 `affiliation.name_similarity` (review-03 R1): the policy's
  *     `featureParams.affiliationStopWords` (generic institutional and function words such as
  *     "university", "of", "department") are removed from each printed affiliation name's tokens
  *     first. Two names are comparable only when both keep at least one token; the feature is the
  *     best token Jaccard over the comparable pairs, and absent when no pair is comparable (an
  *     affiliation made only of generic words names no institution, so it is "not comparable",
  *     neither 0 nor positive). "University of Oxford" vs "University of Cambridge" is therefore 0,
  *     not 0.5. With an empty list (er-features-v1) every pair with any token is comparable.
  *
  * Works use ErNormalize.title (markup removed):
  *   - `title.similarity`: max(1 - normalized Levenshtein distance, token Jaccard).
  *   - `year.closeness`: 1 / (1 + |year1 - year2|); absent when either year is missing.
  *   - `venue.compatibility`: when both venue IDs exist in the same namespace, 1 if equal else 0;
  *     otherwise the abbreviation-aware containment of the venue-name tokens (stop words and digits
  *     removed; `synth j collab stud` matches `synthetic journal of collaboration studies`). Absent
  *     when no comparison is possible.
  *   - `authors.overlap`: Jaccard of the works' author keys (`surname|initial`).
  *   - `authors.first_author_match`: 1 when the first authors' family tokens are equal.
  *   - `authors.count_ratio`: smaller author count / larger author count.
  *   - `id.repository.agree`: 1 when the works share a normalized repository URL, 0 when both carry
  *     repository URLs and share none.
  *   - `citation.overlap`: as above.
  */
object Features:
  import FeatureNames.*

  private def flag(x: Boolean): Double = if x then 1.0 else 0.0

  private val VenueStopWords =
    Set("of", "the", "and", "on", "in", "for", "a", "an", "proceedings", "proc")

  /** Coauthor/author key of a name: `surname|initial`, or the surname alone for one-token names. */
  def authorKey(n: PersonName): Option[String] = n.surnameInitialKey.orElse(n.surname)

  def surnameScore(a: PersonName, b: PersonName): Double =
    (a.surname, b.surname) match
      case (Some(x), Some(y)) if x == y => 1.0
      case (Some(x), Some(y)) if a.tokens.drop(1).contains(y) || b.tokens.drop(1).contains(x) =>
        0.5
      case _ => 0.0

  /** Given-name compatibility as defined above; None when either has no given token. */
  def givenCompatibility(a: PersonName, b: PersonName): Option[Double] =
    val (ga, gb) = (a.givenNames, b.givenNames)
    if ga.isEmpty || gb.isEmpty then None
    else
      val pairs = ga.zip(gb)
      def compatible(x: String, y: String) =
        x == y || (x.length == 1 && y.startsWith(x)) || (y.length == 1 && x.startsWith(y))
      if !pairs.forall(compatible) then Some(0.0)
      else if pairs.exists((x, y) => x != y) then Some(0.6)
      else if ga.size == gb.size then Some(1.0)
      else Some(0.8)

  /** Names are compatible for deterministic rules: equal family token and given names compatible
    * (or both without given names).
    */
  def namesCompatible(a: PersonName, b: PersonName, givenMin: Double): Boolean =
    !a.isEmpty && !b.isEmpty && surnameScore(a, b) == 1.0 &&
      givenCompatibility(
        a,
        b
      ).forall(_ >= givenMin) && (a.givenNames.isEmpty == b.givenNames.isEmpty)

  def titleSimilarity(a: String, b: String): Option[Double] =
    val (x, y) = (ErNormalize.title(a), ErNormalize.title(b))
    if x.isEmpty || y.isEmpty then None
    else
      val jac = Similarity.jaccard(ErNormalize.tokens(x).toSet, ErNormalize.tokens(y).toSet)
      Some(math.max(Similarity.levenshteinRatio(x, y), jac.getOrElse(0.0)))

  def yearCloseness(a: Option[Int], b: Option[Int]): Option[Double] =
    for x <- a; y <- b yield 1.0 / (1.0 + math.abs(x - y))

  def venueTokens(name: String): Vector[String] =
    ErNormalize.tokens(ErNormalize.title(name))
      .filterNot(t => VenueStopWords(t) || t.forall(Character.isDigit))

  def venueCompatibility(a: WorkRecord, b: WorkRecord): Option[Double] =
    def ns(id: String) = id.takeWhile(_ != ':')
    (a.venueId, b.venueId) match
      case (Some(x), Some(y)) if ns(x) == ns(y) => Some(flag(x == y))
      case _ =>
        for
          x <- a.venueName
          y <- b.venueName
          c <- Similarity.abbreviationContainment(venueTokens(x), venueTokens(y))
        yield c

  def citationOverlap(ctx: ErContext, a: String, b: String): Option[Double] =
    for
      x <- ctx.citations.get(a).filter(_.nonEmpty)
      y <- ctx.citations.get(b).filter(_.nonEmpty)
      j <- Similarity.jaccard(x, y)
    yield j

  private def authorKeys(w: WorkRecord): Set[String] =
    w.authors.flatMap(m => authorKey(ErNormalize.name(m.rawName))).toSet

  /** Work features of two work records. */
  def work(ctx: ErContext, a: WorkRecord, b: WorkRecord, rules: IdRules): TreeMap[String, Double] =
    val firstA = a.authors.headOption.flatMap(m => ErNormalize.name(m.rawName).surname)
    val firstB = b.authors.headOption.flatMap(m => ErNormalize.name(m.rawName).surname)
    val repoA = ExactIdentifiers.ofWork(a, rules).get(IdNamespace.Repository)
    val repoB = ExactIdentifiers.ofWork(b, rules).get(IdNamespace.Repository)
    val counts = (a.authors.size, b.authors.size)
    TreeMap.from(
      Vector(
        titleSimilarity(a.title, b.title).map(TitleSimilarity -> _),
        yearCloseness(a.year, b.year).map(YearCloseness -> _),
        venueCompatibility(a, b).map(VenueCompatibility -> _),
        Similarity.jaccard(authorKeys(a), authorKeys(b)).map(AuthorsOverlap -> _),
        (for x <- firstA; y <- firstB yield flag(x == y)).map(FirstAuthorMatch -> _),
        Option.when(counts._1 > 0 && counts._2 > 0)(
          AuthorsCountRatio -> math.min(counts._1, counts._2).toDouble /
            math.max(counts._1, counts._2)
        ),
        Option.when(repoA.nonEmpty && repoB.nonEmpty)(
          RepositoryAgree -> flag(repoA.intersect(repoB).nonEmpty)
        ),
        citationOverlap(ctx, a.workId, b.workId).map(CitationOverlap -> _)
      ).flatten
    )

  /** Two different work records share an authoritative identifier and disagree on none, or (when
    * `rules.versionOf`) they agree only on arXiv with a DOI on one side
    * (ExactIdentifiers.arxivOnlyAgreement): then they are the same work or a preprint and its
    * version of record, and either way they share their author list.
    */
  def worksLinked(a: WorkRecord, b: WorkRecord, rules: IdRules): Boolean =
    a.workId != b.workId && {
      val (ia, ib) = (ExactIdentifiers.ofWork(a, rules), ExactIdentifiers.ofWork(b, rules))
      val c = ExactIdentifiers.compare(ia, ib)
      (c.hasAgreement && !c.hasDisagreement) ||
      (rules.versionOf && ExactIdentifiers.arxivOnlyAgreement(a.workId, ia, b.workId, ib).isDefined)
    }

  private def coauthorKeys(r: MentionRef): Set[String] =
    r.work.authors.filter(_.position != r.mention.position)
      .flatMap(m => authorKey(ErNormalize.name(m.rawName))).toSet

  /** `affiliation.name_similarity` of two lists of printed affiliation names (definition above).
    */
  def affiliationNameSimilarity(
      a: Vector[String],
      b: Vector[String],
      params: FeatureParams
  ): Option[Double] =
    val stop = params.affiliationStopWords.toSet
    def toks(x: String) = ErNormalize.tokens(ErNormalize.text(x)).toSet.diff(stop)
    val (ta, tb) = (a.map(toks), b.map(toks))
    val scores =
      for
        x <- ta
        y <- tb
        if stop.isEmpty || (x.nonEmpty && y.nonEmpty)
        j <- Similarity.jaccard(x, y)
      yield j
    scores.maxOption

  /** Researcher features of two author mentions. */
  def researcher(
      ctx: ErContext,
      a: MentionRef,
      b: MentionRef,
      rules: IdRules,
      params: FeatureParams
  ): TreeMap[String, Double] =
    val na = ErNormalize.name(a.mention.rawName)
    val nb = ErNormalize.name(b.mention.rawName)
    val sameWork = a.work.workId == b.work.workId
    val linked = worksLinked(a.work, b.work, rules)
    val asserted =
      if rules.profileIdsAuthoritative then IdComparison(Vector.empty, Vector.empty)
      else
        ExactIdentifiers.compareAsserted(
          ExactIdentifiers.mentionIds(a, ctx, rules),
          ExactIdentifiers.mentionIds(b, ctx, rules)
        )
    val (ca, cb) = (coauthorKeys(a), coauthorKeys(b))
    val (aa, ab) = (a.mention.affiliationIds.toSet, b.mention.affiliationIds.toSet)
    val affNames =
      affiliationNameSimilarity(a.mention.affiliationNames, b.mention.affiliationNames, params)
    val bothNames = !na.isEmpty && !nb.isEmpty
    TreeMap.from(
      Vector(
        Option.when(bothNames)(NameJaroWinkler -> Similarity.jaroWinkler(na.full, nb.full)),
        Option.when(bothNames)(NameSurnameEqual -> surnameScore(na, nb)),
        givenCompatibility(na, nb).map(NameGivenCompatibility -> _),
        Option.when(bothNames)(
          NameOrderSwapped -> flag(na.tokens != nb.tokens && na.tokens.sorted == nb.tokens.sorted)
        ),
        Option.when(linked)(
          AuthorPositionEqual -> flag(a.mention.position == b.mention.position)
        ),
        Option.when(ca.nonEmpty && cb.nonEmpty)(Similarity.jaccard(ca, cb).getOrElse(0.0))
          .map(CoauthorOverlap -> _),
        Option.when(
          aa.nonEmpty && ab.nonEmpty
        )(AffiliationIdOverlap -> flag(aa.intersect(ab).nonEmpty)),
        affNames.map(AffiliationNameSimilarity -> _),
        titleSimilarity(a.work.title, b.work.title).map(WorkTitleSimilarity -> _),
        yearCloseness(a.work.year, b.work.year).map(WorkYearCloseness -> _),
        venueCompatibility(a.work, b.work).map(WorkVenueCompatibility -> _),
        Some(WorkSame -> flag(sameWork)),
        Some(WorkLinked -> flag(linked)),
        citationOverlap(ctx, a.work.workId, b.work.workId).map(CitationOverlap -> _),
        Option.when(asserted.agree.nonEmpty)(IdAssertedAgree -> 1.0),
        Option.when(asserted.disagree.nonEmpty)(IdAssertedDisagree -> 1.0)
      ).flatten
    )

  /** Informational identifier features (`id.agree.<ns>`, `id.disagree.<ns>`). */
  def identifierFeatures(c: IdComparison): TreeMap[String, Double] =
    TreeMap.from(c.agree.map(ns => idAgree(ns) -> 1.0) ++ c.disagree.map(ns =>
      idDisagree(ns) -> 1.0
    ))
