package scholarchain.er

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{SourceAuthorNamespace, SourceType}
import scholarchain.er.ErFixtures.*
import scholarchain.er.features.{FeatureNames as F, Features, Similarity}
import scholarchain.er.ids.{ExactIdentifiers, IdNamespace}
import scholarchain.er.model.ErContext
import scholarchain.er.normalize.ErNormalize

class FeaturesSpec extends AnyFunSuite:

  test("similarities: Jaro-Winkler, Levenshtein ratio, Jaccard, abbreviation containment") {
    assert(math.abs(Similarity.jaroWinkler("martha", "marhta") - 0.9611) < 1e-3)
    assert(Similarity.jaroWinkler("abc", "abc") == 1.0 && Similarity.jaroWinkler("", "x") == 0.0)
    assert(Similarity.levenshteinRatio("kitten", "sitting") == 1.0 - 3.0 / 7)
    assert(Similarity.jaccard(Set.empty[Int], Set.empty[Int]).isEmpty)
    assert(Similarity.jaccard(Set(1, 2), Set(2, 3)).contains(1.0 / 3))
    assert(Similarity.abbreviationContainment(
      Vector("synth", "j", "collab", "stud"),
      Vector("synthetic", "journal", "collaboration", "studies")
    ).contains(1.0))
    assert(Similarity.abbreviationContainment(Vector(), Vector("a")).isEmpty)
  }

  test(
    "given-name compatibility (initials): full, initial-only, differing counts, incompatible, absent"
  ) {
    def g(a: String, b: String) =
      Features.givenCompatibility(ErNormalize.name(a), ErNormalize.name(b))
    assert(g("Bexley Tamarind", "Bexley Tamarind").contains(1.0))
    assert(g("B. Tamarind", "Bexley Tamarind").contains(0.6))
    assert(g("John R. Smith", "John Smith").contains(0.8))
    assert(g("John Ronald Smith", "John Smith").contains(0.8))
    assert(g("Paul Ruskin", "Pell Ruskin").contains(0.0))
    assert(g("Q. Ruskin", "Pell Ruskin").contains(0.0))
    assert(g("Ruskin", "Pell Ruskin").isEmpty)
  }

  test("surname score: equal 1, compound family token 0.5, different 0") {
    def s(a: String, b: String) = Features.surnameScore(ErNormalize.name(a), ErNormalize.name(b))
    assert(s("Zoe Angstrom-Voel", "Zoë Ångström-Vœl") == 1.0)
    assert(s("Z. Angstrom", "Zoe Angstrom Voel") == 0.5)
    assert(s("Alda Quorvane", "Alda Ruskin") == 0.0)
  }

  private val w1 = work(
    "dblp:journals/x/A19",
    SourceType.Dblp,
    "Synthetic Ledgers.",
    Some(2019),
    Vector(
      A("Alda Quorvane", Some("Alda Quorvane")),
      A("Bexley Tamarind", Some("Bexley Tamarind"))
    ),
    doi = Some("10.99999/a"),
    venueId = Some("dblp-venue:journals/x"),
    venueName = Some("Synth. J.")
  )
  private val w1oa = work(
    "openalex:W1",
    SourceType.OpenAlex,
    "Synthetic ledgers",
    Some(2019),
    Vector(
      A("A. Quorvane", Some("A1"), affIds = Vector("openalex:I1")),
      A("B. Tamarind", Some("A2"))
    ),
    doi = Some("10.99999/a"),
    venueId = Some("openalex:S1"),
    venueName = Some("Synthetic Journal")
  )
  private val solo = work(
    "doi:10.99999/solo",
    SourceType.Crossref,
    "Unrelated Topic",
    None,
    Vector(A("Alda Quorvane"))
  )
  private val c: ErContext = ctx(Vector(w1, w1oa, solo))

  test(
    "researcher features: linked works give author.position_equal; single authors give no coauthor overlap"
  ) {
    val f = Features.researcher(
      c,
      c.mentions(mention(w1, 1)),
      c.mentions(mention(w1oa, 1)),
      policy.idRules,
      policy.featureParams
    )
    assert(f(F.WorkLinked) == 1.0 && f(F.AuthorPositionEqual) == 1.0 && f(F.WorkSame) == 0.0)
    assert(f(F.CoauthorOverlap) == 1.0)
    assert(f(F.NameGivenCompatibility) == 0.6)
    assert(f(F.WorkVenueCompatibility) == 1.0)
    assert(!f.contains(F.AffiliationIdOverlap) && !f.contains(F.CitationOverlap))
    val g = Features.researcher(
      c,
      c.mentions(mention(w1, 1)),
      c.mentions(mention(solo, 1)),
      policy.idRules,
      policy.featureParams
    )
    assert(!g.contains(F.CoauthorOverlap), "absent (not comparable), never 0")
    assert(!g.contains(F.AuthorPositionEqual) && !g.contains(F.WorkYearCloseness))
    assert(g(F.WorkLinked) == 0.0)
    val same =
      Features.researcher(
        c,
        c.mentions(mention(w1, 1)),
        c.mentions(mention(w1, 2)),
        policy.idRules,
        policy.featureParams
      )
    assert(same(F.WorkSame) == 1.0)
    assert(f.values.forall(v => v >= 0.0 && v <= 1.0))
  }

  test("citation overlap is absent without references and computed when both works have them") {
    val withRefs = ErContext(
      c.works,
      c.mentions,
      c.profiles,
      Map(w1.workId -> Set("doi:10.1/x", "doi:10.1/y"), w1oa.workId -> Set("doi:10.1/x"))
    )
    assert(Features.work(withRefs, w1, w1oa, policy.idRules)(F.CitationOverlap) == 0.5)
    assert(!Features.work(c, w1, w1oa, policy.idRules).contains(F.CitationOverlap))
  }

  test("work features: title, year, venue (abbreviations across namespaces), authors") {
    val f = Features.work(c, w1, w1oa, policy.idRules)
    assert(f(F.TitleSimilarity) == 1.0 && f(F.YearCloseness) == 1.0)
    assert(f(F.VenueCompatibility) == 1.0)
    assert(
      f(F.AuthorsOverlap) == 1.0 && f(F.FirstAuthorMatch) == 1.0 && f(F.AuthorsCountRatio) == 1.0
    )
    val g = Features.work(c, w1, solo, policy.idRules)
    assert(!g.contains(F.YearCloseness) && !g.contains(F.VenueCompatibility))
    assert(Features.yearCloseness(Some(2019), Some(2021)).contains(1.0 / 3))
  }

  test("work identifiers come from fields, ee links, work-ID namespace, and externalIds") {
    val w = work(
      "s2:900000002",
      SourceType.SemanticScholar,
      "T",
      Some(2021),
      Vector(A("X Y")),
      arxiv = Some("9999.00001"),
      externalIds = Map("dblp" -> "conf/x/R21"),
      eeLinks = Vector("https://doi.org/10.99999/B", "https://github.com/o/r")
    )
    val ids = ExactIdentifiers.ofWork(w)
    assert(ids.get(IdNamespace.Doi) == Set("10.99999/b"))
    assert(ids.get(IdNamespace.Arxiv) == Set("9999.00001"))
    assert(ids.get(IdNamespace.DblpKey) == Set("conf/x/R21"))
    assert(ids.get(IdNamespace.S2Paper) == Set("900000002"))
    assert(ids.get(IdNamespace.Repository) == Set("github.com/o/r"))
  }

  test("mention identifiers join the source author profile and the ORCID record") {
    val s2 = work(
      "s2:9",
      SourceType.SemanticScholar,
      "T",
      Some(2021),
      Vector(A("Pell Ruskin", Some("900000104")))
    )
    val p = profile(
      SourceAuthorNamespace.SemanticScholar,
      "900000104",
      "Pell Ruskin",
      Map("dblp" -> Vector("Pell Ruskin 0002"), "orcid" -> Vector("0000-0000-0000-001X"))
    )
    val cc = ctx(Vector(s2), Vector(p))
    val ids = ExactIdentifiers.ofMention(cc.mentions(mention(s2, 1)), cc)
    assert(ids.get(IdNamespace.S2Author) == Set("900000104"))
    assert(ids.get(IdNamespace.DblpPerson) == Set("Pell Ruskin 0002"))
    assert(ids.get(IdNamespace.Orcid) == Set("0000-0000-0000-001X"))
  }

  test(
    "identifier comparison: shared value agrees, disjoint values disagree, repository is not authoritative"
  ) {
    val a = scholarchain.er.ids.IdSet(Map(
      IdNamespace.Doi -> Set("10.1/a"),
      IdNamespace.Repository -> Set("r1")
    ))
    val b = scholarchain.er.ids.IdSet(Map(
      IdNamespace.Doi -> Set("10.1/a", "10.1/z"),
      IdNamespace.Repository -> Set("r2")
    ))
    val cmp = ExactIdentifiers.compare(a, b)
    assert(cmp.agree == Vector(IdNamespace.Doi) && cmp.disagree == Vector(IdNamespace.Repository))
    assert(cmp.hasAgreement && !cmp.hasDisagreement)
  }

  // ---------------------------------------------------------------- er-normalize-v2 / er-features-v2

  test("F3: a 10.48550 arXiv DOI is classified as arXiv under er-normalize-v2, as a DOI under v1") {
    val u = "https://doi.org/10.48550/arXiv.2101.00001"
    assert(ErNormalize.classifyLink(u, arxivDoiAsArxiv = true) ==
      ErNormalize.LinkKind.Arxiv("2101.00001"))
    assert(ErNormalize.classifyLink(u) == ErNormalize.LinkKind.Doi("10.48550/arxiv.2101.00001"))
    assert(ErNormalize.classifyLink("https://doi.org/10.99999/j", arxivDoiAsArxiv = true) ==
      ErNormalize.LinkKind.Doi("10.99999/j"))
    val w = work(
      "doi:10.48550/arxiv.2101.00001",
      SourceType.Crossref,
      "T",
      Some(2021),
      Vector(A("X Y")),
      doi = Some("10.48550/arXiv.2101.00001")
    )
    val v2 = ExactIdentifiers.ofWork(w, policy.idRules)
    assert(v2.get(IdNamespace.Arxiv) == Set("2101.00001") && v2.get(IdNamespace.Doi).isEmpty)
    assert(ExactIdentifiers.ofWork(w, policyV1.idRules).get(IdNamespace.Doi).nonEmpty)
  }

  test("minor 8 / decision 2: mention identifiers split into record-stated and profile-asserted") {
    val s2 = work(
      "s2:9",
      SourceType.SemanticScholar,
      "T",
      Some(2021),
      Vector(A("Pell Ruskin", Some("900000104")))
    )
    val p = profile(
      SourceAuthorNamespace.SemanticScholar,
      "900000104",
      "Pell Ruskin",
      Map("dblp" -> Vector("Pell Ruskin 0002"))
    )
    val cc = ctx(Vector(s2), Vector(p))
    val ids = ExactIdentifiers.mentionIds(cc.mentions(mention(s2, 1)), cc)
    assert(ids.stated.get(IdNamespace.S2Author) == Set("900000104"))
    assert(ids.stated.get(IdNamespace.DblpPerson).isEmpty)
    assert(ids.asserted == Vector(scholarchain.er.ids.AssertedId(
      IdNamespace.DblpPerson,
      "Pell Ruskin 0002",
      "s2-author:900000104"
    )))
    assert(ids.authoritative(policy.idRules).get(IdNamespace.DblpPerson).isEmpty)
    assert(ids.authoritative(policyV1.idRules).get(IdNamespace.DblpPerson).nonEmpty)
  }

  test("er-features-v2: asserted identifiers are features (agree / disagree), absent under v1") {
    val s2 = work(
      "s2:9",
      SourceType.SemanticScholar,
      "T",
      Some(2021),
      Vector(A("Pell Ruskin", Some("900000104")))
    )
    val db1 = work(
      "dblp:conf/x/A",
      SourceType.Dblp,
      "U",
      Some(2021),
      Vector(A("Pell Ruskin 0002", Some("Pell Ruskin 0002")))
    )
    val db2 = work(
      "dblp:conf/x/B",
      SourceType.Dblp,
      "V",
      Some(2021),
      Vector(A("Pell Ruskin 0001", Some("Pell Ruskin 0001")))
    )
    val p = profile(
      SourceAuthorNamespace.SemanticScholar,
      "900000104",
      "Pell Ruskin",
      Map("dblp" -> Vector("Pell Ruskin 0002"))
    )
    val cc = ctx(Vector(s2, db1, db2), Vector(p))
    def f(o: scholarchain.core.model.WorkRecord, rules: scholarchain.er.ids.IdRules) =
      Features.researcher(
        cc,
        cc.mentions(mention(s2, 1)),
        cc.mentions(mention(o, 1)),
        rules,
        policy.featureParams
      )
    assert(f(db1, policy.idRules).get(F.IdAssertedAgree).contains(1.0))
    assert(f(db2, policy.idRules).get(F.IdAssertedDisagree).contains(1.0))
    assert(!f(db1, policyV1.idRules).contains(F.IdAssertedAgree))
  }

  test(
    "review A1: arXiv-only agreement with one-sided DOI is a relation only with preprint evidence"
  ) {
    val vor = work(
      "doi:10.99999/j",
      SourceType.Crossref,
      "T",
      Some(2022),
      Vector(A("X Y")),
      doi = Some("10.99999/j"),
      eeLinks = Vector("https://doi.org/10.48550/arXiv.2101.00001")
    )
    val pre = work(
      "s2:5",
      SourceType.SemanticScholar,
      "T",
      Some(2021),
      Vector(A("X Y")),
      arxiv = Some("2101.00001")
    )
    def ids(w: scholarchain.core.model.WorkRecord) = ExactIdentifiers.ofWork(w, policy.idRules)
    val (a, b) = (ids(vor), ids(pre))
    // The shape alone: same work or preprint and version of record, undecidable.
    assert(ExactIdentifiers.arxivOnlyAgreement(vor.workId, a, pre.workId, b) ==
      Some(scholarchain.er.ids.ArxivOnlyAgreement(vor.workId, pre.workId)))
    assert(ExactIdentifiers.preprintEvidence(pre).isEmpty)
    assert(ExactIdentifiers.workRelation(vor, a, pre, b).isEmpty, "a missing DOI is no evidence")
    // Each kind of positive preprint evidence on the DOI-less side gives the relation.
    val corrVenue = pre.copy(venueName = Some("CoRR"))
    val arxivVenue = pre.copy(venueName = Some("arXiv preprint"))
    val corrKey = pre.copy(externalIds = Map("dblp" -> "journals/corr/abs-2101-00001"))
    val arxivDoi = pre.copy(eeLinks = Vector("https://doi.org/10.48550/arXiv.2101.00001"))
    val arxivRec = pre.copy(workId = "arxiv:2101.00001")
    Vector(
      corrVenue -> "preprint-evidence:preprint-venue",
      arxivVenue -> "preprint-evidence:preprint-venue",
      corrKey -> "preprint-evidence:dblp-corr-key",
      arxivDoi -> "preprint-evidence:arxiv-doi",
      arxivRec -> "preprint-evidence:arxiv-record"
    ).foreach { (p, code) =>
      assert(ExactIdentifiers.preprintEvidence(p) == Vector(code), code)
      assert(
        ExactIdentifiers.workRelation(vor, a, p, ids(p)) ==
          Some(scholarchain.er.ids.WorkRelation.VersionOf(p.workId, vor.workId)),
        code
      )
    }
    // A journal venue or a non-CoRR DBLP key is not preprint evidence.
    assert(ExactIdentifiers.preprintEvidence(pre.copy(venueName =
      Some("Synthetic Journal")
    )).isEmpty)
    assert(ExactIdentifiers.preprintEvidence(
      pre.copy(externalIds = Map("dblp" -> "journals/synth/Y21"))
    ).isEmpty)
    val both = corrVenue.copy(doi = Some("10.99999/j"))
    assert(ExactIdentifiers.workRelation(vor, a, both, ids(both)).isEmpty)
    // work.linked holds for the shape with or without evidence (same author list either way).
    assert(Features.worksLinked(vor, pre, policy.idRules))
  }

  test("review-03 R1: affiliation.name_similarity ignores the policy's generic affiliation words") {
    import scholarchain.er.features.FeatureParams
    val v2 = policy.featureParams
    val v1 = policyV1.featureParams
    def s(a: Vector[String], b: Vector[String], p: FeatureParams) =
      Features.affiliationNameSimilarity(a, b, p)
    val ox = Vector("University of Oxford")
    val cam = Vector("University of Cambridge")
    // Generic words removed: two different institutions share nothing.
    assert(s(ox, cam, v2).contains(0.0))
    assert(s(ox, cam, v1).contains(0.5), "er-features-v1 definition unchanged")
    // Accents and case fold before removal (ErNormalize.text), in any language of the list.
    assert(s(Vector("Universität Stuttgart"), Vector("Universite de Stuttgart"), v2).contains(1.0))
    // Only generic words on both sides, or on one side: not comparable, so absent.
    assert(s(Vector("The University"), Vector("Department of the Faculty"), v2).isEmpty)
    assert(s(Vector("University"), Vector("University of Oxford"), v2).isEmpty)
    // The best comparable pair counts; a generic-only name in a list is skipped.
    assert(s(Vector("University", "Oxford Internet Institute"), ox, v2).contains(0.5))
    assert(s(Vector.empty, ox, v2).isEmpty)
    // The list is policy data: the code holds no literal list, and v1 has none.
    assert(v1.affiliationStopWords.isEmpty)
    assert(Vector("university", "of", "department", "the", "and").forall(
      v2.affiliationStopWords.contains
    ))
    assert(s(ox, cam, FeatureParams(Vector("of"))).contains(1.0 / 3))
  }
