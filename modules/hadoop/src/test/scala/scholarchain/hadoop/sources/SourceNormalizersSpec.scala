package scholarchain.hadoop.sources

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{RecordKind, SourceAuthorNamespace, SourceAuthorProfile, SourceType}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{ReasonCode, SourceContext}
import scholarchain.hadoop.testkit.{PipelineFixture, Works}

class SourceNormalizersSpec extends AnyFunSuite:
  private def ctx(ds: SourceType) = SourceContext(ds, PipelineFixture.Snapshot, Works.runId)
  private def lines(rel: String) =
    Files.readAllLines(PipelineFixture.sample(rel), UTF_8).asScala.toVector.filter(_.nonEmpty)
  private def ok(n: WorkNormalizer, line: String) =
    n.normalize(line, ctx(n.dataset)).fold(p => fail(p.toString), identity)
  private def okProfile(n: ProfileNormalizer, line: String) =
    n.normalize(line, ctx(n.dataset)).fold(p => fail(p.toString), identity)
  private def reason(n: SourceNormalizer, line: String) =
    n.normalize(line, ctx(n.dataset)).left.toOption.map(_.reason)

  test("OpenAlex works: IDs, DOI, type, venue, ordered authorships, ORCID, institutions, topics") {
    val n = ok(OpenAlexWorks, lines("openalex/works.jsonl").head)
    val w = n.work
    assert(w.workId == "openalex:W0000000001" && w.sourceRecordId == "W0000000001")
    assert(w.doi.contains("10.99999/scholarchain-synthetic.0001"))
    assert(w.year.contains(2019) && w.venueId.contains("openalex:S0000000001"))
    assert(w.venueName.contains("Synthetic Journal of Collaboration Studies"))
    assert(w.recordType.contains("article"))
    assert(w.topicIds == Vector("openalex:T0000000001"))
    assert(w.authors.map(a => (a.position, a.rawName, a.sourceAuthorId, a.orcid)) == Vector(
      (1, "Alda Quorvane", Some("A0000000001"), Some("0000-0000-0000-001X")),
      (2, "B. Tamarind", Some("A0000000002"), None),
      (3, "Zoe Angstrom-Voel", Some("A0000000003"), Some("0000-0000-0000-0028"))
    ))
    assert(w.authors.head.affiliationNames == Vector("Synthetic Institute of Graph Studies"))
    assert(w.authors.map(_.affiliationIds) ==
      Vector(Vector("openalex:I0000000001"), Vector(), Vector("openalex:I0000000002")))
    assert(n.derived.map(d => (d.kind, d.id)).toSet == Set(
      ("venue", "openalex:S0000000001"),
      ("institution", "openalex:I0000000001"),
      ("institution", "openalex:I0000000002"),
      ("topic", "openalex:T0000000001")
    ))
    assert(n.flags.isEmpty)
  }

  test("OpenAlex works: a malformed source ID keeps the venue name, drops the ID with a flag") {
    val n = ok(
      OpenAlexWorks,
      """{"id":"W9","title":"T","primary_location":{"source":{"id":"https://openalex.org/X1","display_name":"V"}}}"""
    )
    assert(n.work.venueId.isEmpty && n.work.venueName.contains("V"))
    assert(n.flags.map(_._1) == Vector(ReasonCode.MALFORMED_IDENTIFIER_DROPPED))
    assert(n.derived.isEmpty)
  }

  test("Crossref works: DOI key, type, container title, date-parts year, names, ORCID") {
    val w = ok(CrossrefWorks, lines("crossref/works.jsonl").head).work
    assert(w.workId == "doi:10.99999/scholarchain-synthetic.0001" && w.year.contains(2019))
    assert(w.recordType.contains("journal-article"))
    assert(w.venueName.contains("Synthetic Journal of Collaboration Studies") && w.venueId.isEmpty)
    assert(w.authors.map(_.rawName) == Vector(
      "Alda Quorvane",
      "Bexley Tamarind",
      "Zoë Ångström-Vœl"
    ))
    assert(w.authors.head.orcid.contains("0000-0000-0000-001X"))
    assert(w.authors(2).normalizedName == "zoe angstrom voel")
  }

  test("Semantic Scholar papers: corpus ID key, DOI and arXiv, DBLP key, venue, author IDs") {
    val ws = lines("semantic_scholar/papers.jsonl").map(l => ok(SemanticScholarPapers, l).work)
    assert(ws.map(_.workId) == Vector("s2:900000001", "s2:900000002", "s2:900000003"))
    assert(ws(1).doi.isEmpty && ws(1).arxivId.contains("9999.00001"))
    assert(ws.map(_.externalIds) == Vector(
      Map("dblp" -> "journals/scsynth/QuorvaneTA19"),
      Map("dblp" -> "conf/scsynthconf/RuskinT21"),
      Map()
    ))
    assert(ws.map(_.venueName) ==
      Vector(
        Some("Synthetic Journal of Collaboration Studies"),
        Some("SCSYNTHCONF"),
        Some("SCSYNTHCONF")
      ))
    assert(ws.forall(_.recordType.isEmpty))
    assert(ws(2).authors.map(_.sourceAuthorId) == Vector(Some("900000102"), Some("900000101")))
  }

  test("numeric source IDs are exact below 2^53 and rejected at or above it, never rounded") {
    // Phase 4 repair-02 (D1).
    def id(raw: String) =
      SemanticScholarPapers.normalize(
        s"""{"corpusid": $raw, "title": "T"}""",
        ctx(SourceType.SemanticScholar)
      )
        .map(_.work.workId)
    assert(id("9007199254740991") == Right("s2:9007199254740991"))
    assert(id("12345") == Right("s2:12345"))
    Seq("9007199254740992", "9007199254740993", "12345678901234567890", "1e300").foreach { big =>
      assert(id(big).left.map(_.reason) == Left(ReasonCode.MALFORMED_FIELD), big)
    }
    // The same ID as a JSON string is kept exactly.
    assert(id("\"9007199254740993\"") == Right("s2:9007199254740993"))
  }

  test("Semantic Scholar papers: a malformed DBLP key is dropped with a flag") {
    val n = ok(
      SemanticScholarPapers,
      """{"corpusid":7,"title":"T","externalids":{"DBLP":"has space"}}"""
    )
    assert(n.work.externalIds.isEmpty)
    assert(n.flags.map(_._1) == Vector(ReasonCode.MALFORMED_IDENTIFIER_DROPPED))
  }

  test("OpenAlex authors become valid source author profiles") {
    val ps = lines("openalex/authors.jsonl").map(okProfile(OpenAlexAuthors, _))
    assert(ps.size == 4)
    val a = ps.head.profile
    assert(a.profileKey == "openalex-author:A0000000001" && a.sourceAuthorId == "A0000000001")
    assert(a.namespace == SourceAuthorNamespace.OpenAlex)
    assert(a.displayName == "Alda Quorvane" && a.nameVariants == Vector("A. Quorvane"))
    assert(a.externalIds == Map("orcid" -> Vector("0000-0000-0000-001X")))
    assert(a.affiliationIds == Vector("openalex:I0000000001"))
    assert(a.affiliationNames == Vector("Synthetic Institute of Graph Studies"))
    assert(a.provenance.sourceDataset == SourceType.OpenAlex)
    assert(a.provenance.schemaVersion == RecordKind.SourceAuthorProfile.current)
    assert(ps.head.derived.map(d => (d.kind, d.id)) == Vector((
      "institution",
      "openalex:I0000000001"
    )))
    assert(ps(1).profile.externalIds.isEmpty)
    ps.foreach(p =>
      assert(WireCodec.decode[SourceAuthorProfile](WireCodec.encode(p.profile)) == Right(p.profile))
    )
  }

  test("Semantic Scholar authors keep ORCID and every DBLP person name") {
    val ps = lines("semantic_scholar/authors.jsonl").map(okProfile(SemanticScholarAuthors, _))
    assert(ps.map(_.profile.profileKey) ==
      Vector(
        "s2-author:900000101",
        "s2-author:900000102",
        "s2-author:900000103",
        "s2-author:900000104"
      ))
    assert(ps.head.profile.externalIds ==
      Map("dblp" -> Vector("Alda Quorvane"), "orcid" -> Vector("0000-0000-0000-001X")))
    assert(ps(2).profile.externalIds.isEmpty && ps(2).profile.nameVariants.isEmpty)
    assert(ps(3).profile.externalIds == Map("dblp" -> Vector("Pell Ruskin 0002")))
  }

  test("ORCID records: iD key, given + family name, employers") {
    val ps = lines("orcid/records.jsonl").map(okProfile(OrcidRecords, _))
    val p = ps.head.profile
    assert(p.profileKey == "orcid-record:0000-0000-0000-001X")
    assert(p.namespace == SourceAuthorNamespace.Orcid && p.displayName == "Alda Quorvane")
    assert(p.affiliationNames == Vector("Synthetic Institute of Graph Studies"))
    assert(ps(1).profile.displayName == "Zoë Ångström-Vœl")
    assert(ps(2).profile.affiliationNames.isEmpty)
    assert(ps.forall(_.profile.provenance.sourceDataset == SourceType.Orcid))
  }

  test("profile rejects: missing key, malformed key, no name, malformed ORCID is a flag") {
    assert(reason(OpenAlexAuthors, """{"display_name":"A"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(OpenAlexAuthors, """{"id":"W1","display_name":"A"}""")
      .contains(ReasonCode.MALFORMED_KEY))
    assert(reason(OpenAlexAuthors, """{"id":"A1"}""").contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(SemanticScholarAuthors, """{"authorid":"a-b","name":"A"}""")
      .contains(ReasonCode.MALFORMED_KEY))
    assert(reason(OrcidRecords, """{"orcid-identifier":{"path":"0000-0000-0000-0002"}}""")
      .contains(ReasonCode.MALFORMED_KEY))
    assert(reason(OrcidRecords, """{"orcid-identifier":{"path":"0000-0000-0000-001X"}}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(OrcidRecords, """{"person":{}}""").contains(ReasonCode.MISSING_KEY))
    val flagged = okProfile(
      SemanticScholarAuthors,
      """{"authorid":"1","name":"A","externalids":{"ORCID":"0000-0000-0000-0002"}}"""
    )
    assert(flagged.profile.externalIds.isEmpty)
    assert(flagged.flags.map(_._1) == Vector(ReasonCode.MALFORMED_IDENTIFIER_DROPPED))
  }

  test("malformed JSON, missing keys, and wrongly typed fields are rejected with reasons") {
    assert(reason(OpenAlexWorks, "{not json").contains(ReasonCode.MALFORMED_SYNTAX))
    assert(reason(OpenAlexWorks, "[1,2]").contains(ReasonCode.MALFORMED_SYNTAX))
    assert(reason(OpenAlexWorks, """{"title":"T"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(OpenAlexWorks, """{"id":"https://openalex.org/X1","title":"T"}""")
      .contains(ReasonCode.MALFORMED_KEY))
    assert(reason(OpenAlexWorks, """{"id":"W1","title":"T","publication_year":"2019"}""")
      .contains(ReasonCode.MALFORMED_FIELD))
    assert(reason(
      CrossrefWorks,
      """{"DOI":"10.1234/x"}"""
    ).contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(
      CrossrefWorks,
      """{"DOI":"not-a-doi","title":["T"]}"""
    ).contains(ReasonCode.MALFORMED_KEY))
    assert(reason(SemanticScholarPapers, """{"title":"T"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(
      SemanticScholarPapers,
      """{"corpusid":1,"title":"T","authors":[{"authorId":"9"}]}"""
    )
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(OpenAlexAuthors, "{oops").contains(ReasonCode.MALFORMED_SYNTAX))
  }

  test("a malformed ORCID is dropped from the mention with a flag; the work is kept") {
    val n = ok(
      CrossrefWorks,
      """{"DOI":"10.1234/x","title":["T"],"author":[{"given":"A","family":"B","ORCID":"0000-0000-0000-0002"}]}"""
    )
    assert(n.work.authors.head.orcid.isEmpty)
    assert(n.flags.map(_._1) == Vector(ReasonCode.MALFORMED_IDENTIFIER_DROPPED))
  }
