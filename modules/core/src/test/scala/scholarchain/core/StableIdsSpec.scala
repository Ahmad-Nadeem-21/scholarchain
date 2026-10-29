package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.*
import scholarchain.core.model.*

class StableIdsSpec extends AnyFunSuite:
  import Fixtures.*

  // ------------------------------------------------------------ frozen formulas
  // Known-answer vectors. A change here is an ID-scheme change: it needs a new `vN` prefix.

  test("frozen ID vectors: ID formulas are unchanged") {
    assert(runId == "run:v1:7e36b5607eabbe3410136b46ff6d40c9")
    assert(MentionId.of(w1, 1) == Right("mnt:v1:f163e9519457fd977d28d46900bd0f29"))
    assert(MentionId.of(w1, 2) == Right("mnt:v1:5c896c424c991bf681122b14c75c79c1"))
    assert(
      CoauthorEdgeId.of(r1, r2, YearWindow(2015, 2026), "graph-v1") ==
        Right("cae:v1:b9f32fed672b1be6e85f01107fd72705")
    )
    assert(
      ResearcherId.scholarchain("id-v1", Vector("dblp-person:Pell Ruskin 0002")) ==
        Right("scr:v1:297ff5f5a4279fe95aa6ef2e8d0a6bd6")
    )
    assert(
      ResearcherId.scholarchain("id-v1", Vector("dblp-person:Pell Ruskin 0001")) ==
        Right("scr:v1:7794369b69571f6651c7dc80618eb435")
    )
    assert(graphEdge.edgeId == "ge:v1:67566d8131c64b479b1748f840a8d49c")
    assert(chunkId == "chk:v1:acaffedd134d786f715462e6a3919430")
    assert(chunkEvidence.evidenceId == "ev:v1:c1513afa1c32c0d1ef7121c4f9e2324f")
    assert(metricEvidence.evidenceId == "ev:v1:c5e1605c6cc700f51cf5a560f9a7325c")
    assert(bundle.bundleId == "evb:v1:7e99f168fa3d675fd79156b5c6280618")
    assert(matchCandidate.candidateId == "mc:v1:9f4c83cfa90b14cb76cf7571e302846a")
    assert(
      ContentHash.of(chunkText) ==
        "sha256:c64b04e9baa27d9ee16cbd94ca83cc2119f6de11af491c04f97a1de8c604fba0"
    )
  }

  test("field encoding is length-prefixed, so separators inside values cannot collide") {
    assert(Digest.fields("d", Seq("a|b")) != Digest.fields("d", Seq("a", "b")))
    assert(Digest.fields("d", Seq("ab", "c")) != Digest.fields("d", Seq("a", "bc")))
    assert(Digest.fields("d", Seq("x")) != Digest.fields("e", Seq("x")))
    assert(new String(Digest.encode("d", Seq("ab")), "UTF-8") == "1:d;2:ab;")
  }

  // ------------------------------------------------------------ work IDs

  test("work ID is namespace plus normalized authoritative source ID") {
    assert(WorkId.fromSource(WorkNamespace.Dblp, "journals/scsynth/QuorvaneTA19") ==
      Right("dblp:journals/scsynth/QuorvaneTA19"))
    assert(WorkId.fromSource(WorkNamespace.OpenAlex, "https://openalex.org/W0000000001") ==
      Right("openalex:W0000000001"))
    assert(WorkId.fromSource(
      WorkNamespace.Arxiv,
      "arXiv:9999.00001v2"
    ) == Right("arxiv:9999.00001"))
    assert(WorkId.fromSource(WorkNamespace.SemanticScholar, "900000001") == Right("s2:900000001"))
  }

  test(
    "DOI normalization folds case and resolver prefixes (ORCID sample lists an upper-case DOI)"
  ) {
    val expected = Right("doi:10.99999/scholarchain-synthetic.0002")
    assert(WorkId.fromSource(WorkNamespace.Doi, "10.99999/SCHOLARCHAIN-SYNTHETIC.0002") == expected)
    assert(WorkId.fromSource(
      WorkNamespace.Doi,
      "https://doi.org/10.99999/scholarchain-synthetic.0002"
    ) == expected)
    assert(WorkId.fromSource(
      WorkNamespace.Doi,
      " doi:10.99999/scholarchain-synthetic.0002 "
    ) == expected)
  }

  test("malformed work IDs are rejected") {
    assert(WorkId.fromSource(WorkNamespace.Doi, "11.1234/x").isLeft)
    assert(WorkId.fromSource(WorkNamespace.OpenAlex, "A0000000001").isLeft)
    assert(WorkId.fromSource(WorkNamespace.Dblp, "has space").isLeft)
    assert(!WorkId.isValid("doi:10.99999/UPPER"))
    assert(!WorkId.isValid("unknown:abc"))
    assert(!WorkId.isValid("scw:v1:xyz"))
    assert(WorkId.isValid(w1))
  }

  test("fallback work ID is deterministic and versioned") {
    val a = WorkId.fallback("an undated note", None, Vector("zoe angstrom-voel"), "work-v1")
    val b = WorkId.fallback("an undated note", None, Vector("zoe angstrom-voel"), "work-v1")
    val c = WorkId.fallback("an undated note", None, Vector("zoe angstrom-voel"), "work-v2")
    assert(a == b)
    assert(a != c)
    assert(a.exists(WorkId.isValid))
    assert(WorkId.fallback(" ", None, Vector.empty, "work-v1").isLeft)
  }

  // ------------------------------------------------------------ researcher IDs

  test("ORCID iDs: synthetic sample iDs pass the MOD 11-2 check, a wrong check character fails") {
    for o <- Seq("0000-0000-0000-001X", "0000-0000-0000-0028", "0000-0000-0000-0036") do
      assert(ResearcherId.fromOrcid(o) == Right(s"orcid:$o"))
    assert(ResearcherId.fromOrcid("0000-0000-0000-0011").isLeft)
    assert(ResearcherId.fromOrcid("0000-0000-0000-001x") == Right("orcid:0000-0000-0000-001X"))
    assert(ResearcherId.fromOrcid("https://orcid.org/0000-0000-0000-0028") == Right(
      "orcid:0000-0000-0000-0028"
    ))
    assert(!ResearcherId.isValid("orcid:0000-0000-0000-0011"))
  }

  test("researcher ID prefers a validated external ID, otherwise a versioned ScholarChain ID") {
    assert(ResearcherId.isValid(r1) && r1.startsWith("orcid:"))
    assert(ResearcherId.isValid(r2) && r2 == "openalex:A0000000002")
    assert(ResearcherId.isValid(r5) && r5.startsWith("scr:v1:"))
    assert(!ResearcherId.isValid("s2:900000101"))
    assert(!ResearcherId.isValid("scr:v1:ABC"))
  }

  test(
    "ScholarChain identity ID: anchor order irrelevant, policy version and homonyms distinguish"
  ) {
    val a = ResearcherId.scholarchain("id-v1", Vector("x:1", "y:2"))
    assert(a == ResearcherId.scholarchain("id-v1", Vector("y:2", "x:1", "x:1")))
    assert(a != ResearcherId.scholarchain("id-v2", Vector("x:1", "y:2")))
    assert(
      ResearcherId.scholarchain("id-v1", Vector("dblp-person:Pell Ruskin 0001")) !=
        ResearcherId.scholarchain("id-v1", Vector("dblp-person:Pell Ruskin 0002"))
    )
    assert(ResearcherId.scholarchain("id-v1", Vector.empty).isLeft)
    assert(ResearcherId.scholarchain("bad version", Vector("x:1")).isLeft)
  }

  test("provisional mention identity: singleton scr: ID anchored on the mention ID only") {
    val p = ResearcherId.provisional("er-v1", mention1.mentionId)
    assert(p == ResearcherId.scholarchain("er-v1", Vector(mention1.mentionId)))
    assert(p.exists(id => id.startsWith("scr:v1:") && ResearcherId.isValid(id)))
    assert(p == ResearcherId.provisional("er-v1", mention1.mentionId)) // deterministic
    assert(p != ResearcherId.provisional("er-v1", mention2.mentionId))
    assert(p != ResearcherId.provisional("er-v2", mention1.mentionId))
    assert(ResearcherId.provisional("er-v1", "mnt:v1:short").isLeft)
    assert(ResearcherId.provisional("bad version", mention1.mentionId).isLeft)
  }

  // ------------------------------------------------------------ pairs and edges

  test("canonical order is UTF-8 byte order (code-point order), not UTF-16 order") {
    // Built from code points, so this source holds no literal noncharacter (Phase 7 D-09, m1).
    val bmpMax = new String(Character.toChars(0xffff)) // U+FFFF (noncharacter, Cn)
    val supplementary = new String(Character.toChars(0x10000)) // U+10000
    assert(bmpMax.compareTo(supplementary) > 0) // Java's UTF-16 order disagrees
    assert(CanonicalOrder.compare(bmpMax, supplementary) < 0)
    assert(CanonicalOrder.compare("a", "ab") < 0)
    assert(CanonicalOrder.pair("b", "a") == Right(("a", "b")))
    assert(CanonicalOrder.pair("a", "a").isLeft)
  }

  test("coauthor edge ID: argument order irrelevant; window and policy version matter") {
    val w = YearWindow(2015, 2026)
    val ab = CoauthorEdgeId.of(r1, r2, w, "graph-v1")
    assert(ab == CoauthorEdgeId.of(r2, r1, w, "graph-v1"))
    assert(ab != CoauthorEdgeId.of(r1, r2, YearWindow(2000, 2026), "graph-v1"))
    assert(ab != CoauthorEdgeId.of(r1, r2, w, "graph-v2"))
    assert(ab.exists(CoauthorEdgeId.isValid))
  }

  test("coauthor edge ID rejects self-pairs, malformed researcher IDs, and inverted windows") {
    val w = YearWindow(2015, 2026)
    assert(CoauthorEdgeId.of(r1, r1, w, "graph-v1").isLeft)
    assert(CoauthorEdgeId.of(r1, "Alda Quorvane", w, "graph-v1").isLeft)
    assert(CoauthorEdgeId.of(r1, r2, YearWindow(2026, 2015), "graph-v1").isLeft)
  }

  test(
    "graph edge ID: undirected endpoints canonicalized, directed order kept, evidence order irrelevant"
  ) {
    val e1 = GraphEdgeId.of(EdgeType.CoauthoredWith, r1, r2, "graph-v1", Vector("ev:a", "ev:b"))
    assert(e1 == GraphEdgeId.of(
      EdgeType.CoauthoredWith,
      r2,
      r1,
      "graph-v1",
      Vector("ev:b", "ev:a")
    ))
    val d1 = GraphEdgeId.of(EdgeType.Authored, r1, w1, "graph-v1", Vector("ev:a"))
    val d2 = GraphEdgeId.of(EdgeType.Authored, w1, r1, "graph-v1", Vector("ev:a"))
    assert(d1 != d2)
    assert(GraphEdgeId.of(EdgeType.Authored, r1, w1, "graph-v1", Vector.empty).isLeft)
    assert(GraphEdgeId.of(EdgeType.CoauthoredWith, r1, r1, "graph-v1", Vector("ev:a")).isLeft)
  }

  // ------------------------------------------------------------ venue IDs (Phase 4 repair-01)

  test("venue ID: DBLP stream key from a record key, OpenAlex source ID normalized") {
    assert(
      VenueId.fromDblpKey("journals/scsynth/QuorvaneTA19") == Right("dblp-venue:journals/scsynth")
    )
    assert(
      VenueId.fromDblpKey(" conf/scsynthconf/RuskinT21 ") == Right("dblp-venue:conf/scsynthconf")
    )
    assert(
      VenueId.fromSource(VenueNamespace.OpenAlex, "https://openalex.org/S0000000001") ==
        Right("openalex:S0000000001")
    )
    assert(
      VenueId.fromSource(VenueNamespace.OpenAlex, "s0000000001") == Right("openalex:S0000000001")
    )
    assert(VenueId.isValid("dblp-venue:journals/scsynth"))
    assert(VenueId.isValid("openalex:S0000000001"))
  }

  test("venue ID: malformed or unstreamable inputs are rejected") {
    assert(VenueId.fromDblpKey("QuorvaneTA19").isLeft) // no stream prefix
    assert(VenueId.fromDblpKey("journals//X").isLeft)
    assert(VenueId.fromDblpKey("has space/x").isLeft)
    assert(VenueId.fromSource(VenueNamespace.OpenAlex, "W0000000001").isLeft)
    assert(VenueId.fromSource(VenueNamespace.DblpStream, "journals/").isLeft)
    assert(!VenueId.isValid("dblp:journals/scsynth"))
    assert(!VenueId.isValid("openalex:I0000000001"))
    assert(!VenueId.isValid("dblp-venue: journals/scsynth"))
    assert(!VenueId.isValid(null))
  }

  // ------------------------------------------------------------ source author keys

  test("source author key: namespaced, normalized, distinct from work and researcher IDs") {
    import SourceAuthorNamespace.*
    assert(SourceAuthorKey.of(OpenAlex, "https://openalex.org/A0000000001") ==
      Right("openalex-author:A0000000001"))
    assert(SourceAuthorKey.of(SemanticScholar, " 900000101 ") == Right("s2-author:900000101"))
    assert(SourceAuthorKey.of(Orcid, "https://orcid.org/0000-0000-0000-001x") ==
      Right("orcid-record:0000-0000-0000-001X"))
    assert(SourceAuthorKey.of(
      DblpPerson,
      "Pell Ruskin 0002"
    ) == Right("dblp-person:Pell Ruskin 0002"))
    for k <-
        Seq("openalex-author:A0000000001", "s2-author:900000101", "dblp-person:Pell Ruskin 0002")
    do
      assert(SourceAuthorKey.isValid(k), k)
      assert(!ResearcherId.isValid(k) && !WorkId.isValid(k), k)
  }

  test("source author key: malformed IDs are rejected") {
    import SourceAuthorNamespace.*
    assert(SourceAuthorKey.of(OpenAlex, "W0000000001").isLeft)
    assert(SourceAuthorKey.of(SemanticScholar, "9-9").isLeft)
    assert(SourceAuthorKey.of(Orcid, "0000-0000-0000-0011").isLeft)
    assert(SourceAuthorKey.of(DblpPerson, "  ").isLeft)
    assert(SourceAuthorKey.of(DblpPerson, "a\nb").isLeft)
    assert(!SourceAuthorKey.isValid("openalex:A0000000001"))
    assert(!SourceAuthorKey.isValid("orcid-record:0000-0000-0000-001x"))
  }

  // ------------------------------------------------------------ match candidate IDs

  private val mcArgs =
    ("mention-normalized-name", "alda quorvane", "features-v1")

  test("match candidate ID: argument order irrelevant; type, block, and feature version matter") {
    val (f, k, v) = mcArgs
    val m1 = mention1.mentionId
    val m2 = oaMention1.mentionId
    val base = MatchCandidateId.of(MatchCandidateType.MentionMention, m1, m2, f, k, v)
    assert(base == MatchCandidateId.of(MatchCandidateType.MentionMention, m2, m1, f, k, v))
    assert(base != MatchCandidateId.of(MatchCandidateType.MentionMention, m1, m2, "other", k, v))
    assert(base != MatchCandidateId.of(MatchCandidateType.MentionMention, m1, m2, f, "alda", v))
    assert(base != MatchCandidateId.of(MatchCandidateType.MentionMention, m1, m2, f, k, "fv-2"))
    assert(base.exists(MatchCandidateId.isValid))
    assert(base == Right(matchCandidate.candidateId))
  }

  test("match candidate ID: self-pairs, wrong member kinds, and blank inputs are rejected") {
    val (f, k, v) = mcArgs
    val m1 = mention1.mentionId
    assert(MatchCandidateId.of(MatchCandidateType.MentionMention, m1, m1, f, k, v).isLeft)
    assert(MatchCandidateId.of(MatchCandidateType.WorkWork, m1, w1, f, k, v).isLeft)
    assert(MatchCandidateId.of(MatchCandidateType.MentionMention, w1, oaW1, f, k, v).isLeft)
    assert(MatchCandidateId.of(MatchCandidateType.WorkWork, w1, oaW1, f, " ", v).isLeft)
    assert(MatchCandidateId.of(MatchCandidateType.WorkWork, w1, oaW1, "bad family", k, v).isLeft)
    assert(MatchCandidateId.of(MatchCandidateType.WorkWork, w1, oaW1, f, k, "").isLeft)
    assert(MatchCandidateId.of(MatchCandidateType.WorkWork, w1, oaW1, f, k, v).isRight)
  }

  // ------------------------------------------------------------ chunk, evidence, run

  test("chunk ID depends on entity, source version, document type, ordinal, and text hash") {
    val h = ContentHash.of("t")
    val base = ChunkId.of(w1, "2024-06-01", "abstract", None, h)
    assert(base == ChunkId.of(w1, "2024-06-01", "abstract", None, h))
    assert(base != ChunkId.of(w1, "2024-06-01", "abstract", Some(0), h))
    assert(base != ChunkId.of(w1, "2024-06-02", "abstract", None, h))
    assert(base != ChunkId.of(w1, "2024-06-01", "profile", None, h))
    assert(base != ChunkId.of(w1, "2024-06-01", "abstract", None, ContentHash.of("u")))
    assert(ChunkId.of(w1, "2024-06-01", "abstract", None, "md5:abc").isLeft)
  }

  test("evidence ID depends on type, basis, source version, and content hash") {
    val a = EvidenceId.of(EvidenceType.Metric, "x", "metrics-v1", None)
    assert(a != EvidenceId.of(EvidenceType.Community, "x", "metrics-v1", None))
    assert(a != EvidenceId.of(EvidenceType.Metric, "x", "metrics-v2", None))
    assert(a != EvidenceId.of(EvidenceType.Metric, "x", "metrics-v1", Some(ContentHash.of("t"))))
    assert(EvidenceId.of(EvidenceType.Metric, " ", "metrics-v1", None).isLeft)
  }

  test(
    "run ID is timestamp-independent: same manifest, same ID; input order irrelevant; attempt matters"
  ) {
    val second = runManifest.inputs.head.copy(sourceDataset = SourceType.OpenAlex, uri = "s3://x/y")
    val m = runManifest.copy(inputs = runManifest.inputs :+ second)
    assert(RunId.of(m) == RunId.of(m.copy(inputs = m.inputs.reverse)))
    assert(RunId.of(runManifest) == RunId.of(runManifest.copy()))
    assert(RunId.of(runManifest) != RunId.of(runManifest.copy(attempt = 2)))
    assert(RunId.of(runManifest) != RunId.of(runManifest.copy(codeVersion = "1" * 40)))
    assert(RunId.isValid(RunId.of(m)))
  }

  test("bundle ID is independent of evidence order") {
    assert(BundleId.of("q", Vector("ev:a", "ev:b")) == BundleId.of("q", Vector("ev:b", "ev:a")))
    assert(BundleId.of("q", Vector("ev:a")) != BundleId.of("r", Vector("ev:a")))
  }
