package scholarchain.tests.adversarial

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.hadoop.common.{Accepted, JobNames, Normalized, Problem, ReasonCode, SettingKeys}
import scholarchain.hadoop.sources.{
  CrossrefWorks,
  OpenAlexAuthors,
  OpenAlexWorks,
  OrcidRecords,
  SemanticScholarAuthors,
  SemanticScholarPapers,
  SourceNormalizeJob,
  SourceNormalizer
}
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Missing, null, blank, and wrongly typed fields in each JSON-lines source. Every line must be
  * accepted per contract or rejected with a reason; nothing is defaulted.
  */
class SourceMissingFieldsSpec extends AnyFunSuite:
  LocalMr.init()

  private def run(nz: SourceNormalizer, line: String): Either[Problem, Accepted] =
    nz.normalize(line, MrFixture.ctx(nz.dataset))

  private def reason(nz: SourceNormalizer, line: String): Option[ReasonCode] =
    run(nz, line).left.toOption.map(_.reason)

  private def work(nz: SourceNormalizer, line: String): WorkRecord =
    run(nz, line) match
      case Right(n: Normalized) => n.work
      case other => fail(s"expected an accepted work, got $other")

  // ------------------------------------------------------------------ OpenAlex works

  private val oaAuthor =
    """{"author": {"id": "https://openalex.org/A1", "display_name": "Alda Q"}, "raw_author_name": "Alda Q", "institutions": []}"""

  test("OpenAlex works: absent, null, and blank id are MISSING_KEY") {
    assert(reason(OpenAlexWorks, """{"title": "T"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(OpenAlexWorks, """{"id": null, "title": "T"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(OpenAlexWorks, """{"id": "  ", "title": "T"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(
      OpenAlexWorks,
      """{"id": 7, "title": "T"}"""
    ).contains(ReasonCode.MALFORMED_FIELD))
    assert(reason(
      OpenAlexWorks,
      """{"id": "W12x", "title": "T"}"""
    ).contains(ReasonCode.MALFORMED_KEY))
  }

  test(
    "OpenAlex works: no title and no display_name is MISSING_REQUIRED_FIELD; null equals absent"
  ) {
    assert(reason(OpenAlexWorks, """{"id": "W1"}""").contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(OpenAlexWorks, """{"id": "W1", "title": null, "display_name": null}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(OpenAlexWorks, """{"id": "W1", "title": ""}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(work(OpenAlexWorks, """{"id": "W1", "title": null, "display_name": "Shown"}""").title ==
      "Shown")
  }

  test("OpenAlex works: absent or null year is None; a string year is MALFORMED_FIELD") {
    assert(work(OpenAlexWorks, """{"id": "W1", "title": "T"}""").year.isEmpty)
    assert(work(
      OpenAlexWorks,
      """{"id": "W1", "title": "T", "publication_year": null}"""
    ).year.isEmpty)
    assert(reason(OpenAlexWorks, """{"id": "W1", "title": "T", "publication_year": "2019"}""")
      .contains(ReasonCode.MALFORMED_FIELD))
    assert(reason(OpenAlexWorks, """{"id": "W1", "title": "T", "publication_year": 2019.5}""")
      .contains(ReasonCode.MALFORMED_FIELD))
  }

  test("OpenAlex works: no authorships is zero mentions; a nameless authorship rejects the work") {
    assert(work(OpenAlexWorks, """{"id": "W1", "title": "T"}""").authors.isEmpty)
    assert(work(OpenAlexWorks, s"""{"id": "W1", "title": "T", "authorships": [$oaAuthor]}""")
      .authors.map(_.rawName) == Vector("Alda Q"))
    assert(reason(
      OpenAlexWorks,
      """{"id": "W1", "title": "T", "authorships": [{"author": null, "raw_author_name": null}]}"""
    ).contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(OpenAlexWorks, """{"id": "W1", "title": "T", "authorships": {}}""")
      .contains(ReasonCode.MALFORMED_FIELD))
  }

  test("a year outside four digits is rejected, never clamped or defaulted") {
    assert(run(OpenAlexWorks, """{"id": "W1", "title": "T", "publication_year": 99999}""").isLeft)
    assert(run(OpenAlexWorks, """{"id": "W1", "title": "T", "publication_year": 0}""").isLeft)
    assert(run(
      CrossrefWorks,
      """{"DOI": "10.1234/x", "title": ["T"], "issued": {"date-parts": [[1e12]]}}"""
    ).isLeft)
  }

  // ------------------------------------------------------------------ Crossref

  test("Crossref: absent, null, and blank DOI are MISSING_KEY; a malformed DOI is MALFORMED_KEY") {
    assert(reason(CrossrefWorks, """{"title": ["T"]}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(
      CrossrefWorks,
      """{"DOI": null, "title": ["T"]}"""
    ).contains(ReasonCode.MISSING_KEY))
    assert(reason(
      CrossrefWorks,
      """{"DOI": "", "title": ["T"]}"""
    ).contains(ReasonCode.MISSING_KEY))
    assert(reason(CrossrefWorks, """{"DOI": "not-a-doi", "title": ["T"]}""")
      .contains(ReasonCode.MALFORMED_KEY))
  }

  test("Crossref: empty, blank, null, and wrongly typed titles never become a default title") {
    assert(reason(
      CrossrefWorks,
      """{"DOI": "10.1234/x"}"""
    ).contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(CrossrefWorks, """{"DOI": "10.1234/x", "title": []}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(CrossrefWorks, """{"DOI": "10.1234/x", "title": ["", "  "]}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(CrossrefWorks, """{"DOI": "10.1234/x", "title": null}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(CrossrefWorks, """{"DOI": "10.1234/x", "title": "T"}""")
      .contains(ReasonCode.MALFORMED_FIELD))
    assert(reason(CrossrefWorks, """{"DOI": "10.1234/x", "title": [7]}""")
      .contains(ReasonCode.MALFORMED_FIELD))
  }

  test("Crossref: issued absent or empty is no year; a non-numeric year part is MALFORMED_FIELD") {
    assert(work(CrossrefWorks, """{"DOI": "10.1234/x", "title": ["T"]}""").year.isEmpty)
    assert(work(
      CrossrefWorks,
      """{"DOI": "10.1234/x", "title": ["T"], "issued": {"date-parts": [[]]}}"""
    )
      .year.isEmpty)
    assert(reason(
      CrossrefWorks,
      """{"DOI": "10.1234/x", "title": ["T"], "issued": {"date-parts": [[null]]}}"""
    ).contains(ReasonCode.MALFORMED_FIELD))
    assert(reason(
      CrossrefWorks,
      """{"DOI": "10.1234/x", "title": ["T"], "issued": {"date-parts": [["2019"]]}}"""
    ).contains(ReasonCode.MALFORMED_FIELD))
  }

  test("Crossref: an author with no given, family, or name rejects the work") {
    assert(reason(
      CrossrefWorks,
      """{"DOI": "10.1234/x", "title": ["T"], "author": [{"sequence": "first"}]}"""
    )
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(work(
      CrossrefWorks,
      """{"DOI": "10.1234/x", "title": ["T"], "author": [{"family": "Solo"}]}"""
    )
      .authors.map(_.rawName) == Vector("Solo"))
  }

  // ------------------------------------------------------------------ ORCID

  test("ORCID: missing identifier or path is MISSING_KEY; a bad check digit is MALFORMED_KEY") {
    assert(reason(OrcidRecords, """{"person": {}}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(OrcidRecords, """{"orcid-identifier": null}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(
      OrcidRecords,
      """{"orcid-identifier": {"path": null}}"""
    ).contains(ReasonCode.MISSING_KEY))
    // 15 zeros have check character '1', so ...0002 fails the MOD 11-2 check
    assert(reason(OrcidRecords, """{"orcid-identifier": {"path": "0000-0000-0000-0002"}}""")
      .contains(ReasonCode.MALFORMED_KEY))
  }

  test("ORCID: no name is MISSING_REQUIRED_FIELD; a given name alone is the display name") {
    val id = """"orcid-identifier": {"path": "0000-0000-0000-001X"}"""
    assert(reason(OrcidRecords, s"{$id}").contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(OrcidRecords, s"""{$id, "person": {"name": {"given-names": {"value": " "}}}}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    run(
      OrcidRecords,
      s"""{$id, "person": {"name": {"given-names": {"value": "Alda"}, "family-name": null}}}"""
    ) match
      case Right(p: scholarchain.hadoop.common.NormalizedProfile) =>
        assert(p.profile.displayName == "Alda")
        assert(p.profile.profileKey == "orcid-record:0000-0000-0000-001X")
      case other => fail(s"expected a profile, got $other")
  }

  // ------------------------------------------------------------------ Semantic Scholar

  test(
    "S2 papers: absent, null, empty corpusid are MISSING_KEY; fractional or negative are malformed"
  ) {
    assert(reason(SemanticScholarPapers, """{"title": "T"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(
      SemanticScholarPapers,
      """{"corpusid": null, "title": "T"}"""
    ).contains(ReasonCode.MISSING_KEY))
    assert(reason(
      SemanticScholarPapers,
      """{"corpusid": "", "title": "T"}"""
    ).contains(ReasonCode.MISSING_KEY))
    assert(reason(SemanticScholarPapers, """{"corpusid": 1.5, "title": "T"}""")
      .contains(ReasonCode.MALFORMED_FIELD))
    assert(reason(SemanticScholarPapers, """{"corpusid": -3, "title": "T"}""")
      .contains(ReasonCode.MALFORMED_FIELD))
  }

  test("S2 papers: a numeric corpusid above 2^53 is kept exactly or rejected, never rounded") {
    val big = "9007199254740993" // 2^53 + 1, not representable as a double
    run(SemanticScholarPapers, s"""{"corpusid": $big, "title": "T"}""") match
      case Right(n: Normalized) => assert(n.work.workId == s"s2:$big")
      case Right(other) => fail(s"unexpected $other")
      case Left(_) => succeed
  }

  test("S2 papers: two different large corpusids never collapse to one work ID") {
    def id(raw: String) = run(SemanticScholarPapers, s"""{"corpusid": $raw, "title": "T"}""") match
      case Right(n: Normalized) => Some(n.work.workId)
      case _ => None
    val a = id("12345678901234567891")
    val b = id("12345678901234567890")
    assert(a.isEmpty || b.isEmpty || a != b, s"distinct corpus IDs gave one work ID: $a")
  }

  test("S2 papers: missing title rejects; null year is None; nameless author rejects") {
    assert(reason(
      SemanticScholarPapers,
      """{"corpusid": 5}"""
    ).contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(work(
      SemanticScholarPapers,
      """{"corpusid": 5, "title": "T", "year": null}"""
    ).year.isEmpty)
    assert(reason(
      SemanticScholarPapers,
      """{"corpusid": 5, "title": "T", "authors": [{"authorId": "1", "name": null}]}"""
    ).contains(ReasonCode.MISSING_REQUIRED_FIELD))
  }

  test("S2 authors and OpenAlex authors: missing key and missing name are distinct reasons") {
    assert(reason(SemanticScholarAuthors, """{"name": "N"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(
      SemanticScholarAuthors,
      """{"authorid": "77"}"""
    ).contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(reason(SemanticScholarAuthors, """{"authorid": "7 7", "name": "N"}""")
      .contains(ReasonCode.MALFORMED_KEY))
    assert(reason(OpenAlexAuthors, """{"display_name": "N"}""").contains(ReasonCode.MISSING_KEY))
    assert(reason(OpenAlexAuthors, """{"id": "https://openalex.org/A9"}""")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
  }

  test("non-object and broken JSON lines are MALFORMED_SYNTAX for every source") {
    val nzs = Vector(
      OpenAlexWorks,
      OpenAlexAuthors,
      CrossrefWorks,
      OrcidRecords,
      SemanticScholarPapers,
      SemanticScholarAuthors
    )
    for nz <- nzs; line <- Vector("[]", "\"text\"", "{\"id\": ", "", "null") do
      assert(reason(nz, line).contains(ReasonCode.MALFORMED_SYNTAX), s"${nz.inputKind}: '$line'")
  }

  // ------------------------------------------------------------------ through MapReduce

  test("source-normalize MR: per-source missing fields give exact counters and visible rejects") {
    val root = MrFixture.tempDir("src-missing")
    val oa = MrFixture.write(
      root.resolve("in/openalex.jsonl"),
      Vector(
        s"""{"id": "W1", "title": "Ok", "authorships": [$oaAuthor]}""",
        """{"title": "No id"}""",
        """{"id": "W2"}""",
        """{"id": "W3", "title": "T", "publication_year": "2019"}"""
      ).mkString("", "\n", "\n")
    )
    val cr = MrFixture.write(
      root.resolve("in/crossref.jsonl"),
      Vector(
        """{"DOI": "10.1234/ok", "title": ["Ok"]}""",
        """{"DOI": null, "title": ["No DOI"]}""",
        """{"DOI": "10.1234/notitle", "title": []}"""
      ).mkString("", "\n", "\n")
    )
    val s2 = MrFixture.write(
      root.resolve("in/s2.jsonl"),
      Vector(
        """{"corpusid": 11, "title": "Ok", "year": null}""",
        """{"title": "No corpus id"}""",
        """not json at all"""
      ).mkString("", "\n", "\n")
    )
    val orcid = MrFixture.write(
      root.resolve("in/orcid.jsonl"),
      Vector(
        """{"orcid-identifier": {"path": "0000-0000-0000-001X"}, "person": {"name": {"family-name": {"value": "Q"}}}}""",
        """{"person": {"name": {"family-name": {"value": "Q"}}}}"""
      ).mkString("", "\n", "\n")
    )
    val conf = MrFixture.conf(root, "src-missing", MrFixture.settings())
    conf.set(SettingKeys.input(OpenAlexWorks.inputKind), oa.toUri.toString)
    conf.set(SettingKeys.input(CrossrefWorks.inputKind), cr.toUri.toString)
    conf.set(SettingKeys.input(SemanticScholarPapers.inputKind), s2.toUri.toString)
    conf.set(SettingKeys.input(OrcidRecords.inputKind), orcid.toUri.toString)
    val r = SourceNormalizeJob.run(conf)
    // 12 lines: accepted W1, 10.1234/ok, s2 11, ORCID 001X = 4. Missing key: 4 (one per source).
    // Schema failures: W2 no title, W3 string year, Crossref empty title, S2 bad JSON = 4.
    assert(required(r) == req(12, 4, 8, missingKey = 4, schema = 4))
    val dir: Path = MrFixture.jobDir(root, "src-missing", JobNames.SourceNormalize)
    val rej = MrFixture.rejects(dir)
    assert(rej.size == 8)
    assert(rej.groupBy(_.sourceDataset).view.mapValues(_.size).toMap == Map(
      SourceType.OpenAlex -> 3,
      SourceType.Crossref -> 2,
      SourceType.SemanticScholar -> 2,
      SourceType.Orcid -> 1
    ))
    assert(rej.count(_.reasonCode == ReasonCode.MISSING_KEY) == 4)
    assert(rej.forall(x => x.inputFile.isDefined && x.inputOffset.isDefined && x.raw.nonEmpty))
    val accepted = MrFixture.lines(dir, "works").size + MrFixture.lines(dir, "profiles").size
    assert(accepted == 4)
  }
