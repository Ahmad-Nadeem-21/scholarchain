package scholarchain.hadoop.dblp

import java.io.FileInputStream

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{MentionId, RunId, VenueId}
import scholarchain.core.model.{RecordKind, RunInput, RunManifest, SchemaVersions, SourceType}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.PipelineFixture

class DblpParseSpec extends AnyFunSuite:
  private val runId = RunId.of(RunManifest(
    SchemaVersions.RunManifest,
    "hadoop",
    "test",
    "sha256:" + "0" * 64,
    None,
    Vector(RunInput(SourceType.Dblp, "s", "u", "sha256:" + "1" * 64)),
    1
  ))
  private val ctx = SourceContext(SourceType.Dblp, PipelineFixture.Snapshot, runId)
  private val selected = PipelineFixture.selected.split(",").toSet

  private val sampleEntities =
    val in = new FileInputStream(PipelineFixture.sample("dblp/sample.xml").toFile)
    try DblpEntities.parseDeclarations(DblpEntities.internalSubset(in, 65536).toOption.get)
    finally in.close()
  private val parser = DblpRecordParser(DblpEntities.subset(sampleEntities))

  private def normalize(xml: String): Either[Problem, Normalized] =
    parser.parse(xml).left.map(e => Problem(ReasonCode.MALFORMED_SYNTAX, e, None))
      .flatMap(DblpNormalizer.normalize(_, xml, ctx, selected))

  test("the sample's internal DTD subset declares exactly its five entities") {
    assert(sampleEntities.map(_._1).toSet == Set("uuml", "ouml", "euml", "Aring", "oelig"))
  }

  test("external, parameter, and markup-bearing entity declarations are ignored") {
    val decls = DblpEntities.parseDeclarations(
      """<!ENTITY ok "&#252;"> <!ENTITY xxe SYSTEM "file:///etc/passwd">
        |<!ENTITY % pe "x"> <!ENTITY lol "&ok;&ok;"> <!ENTITY tag "<b>">""".stripMargin
    )
    assert(decls == Vector("ok" -> "&#252;"))
  }

  test("entity references, multi-line titles, and author order are decoded") {
    val r = parser.parse(
      """<inproceedings key="conf/x/Y21"><author>Zo&euml; &Aring;ngstr&ouml;m-V&oelig;l</author>
        |<author>Alda Quorvane</author><title>Bounded Blocking for M&uuml;ller-Style
        |Name Variants.</title><year>2021</year></inproceedings>""".stripMargin
    ).toOption.get
    assert(r.authors == Vector("Zoë Ångström-Vœl", "Alda Quorvane"))
    assert(r.titles == Vector("Bounded Blocking for Müller-Style Name Variants."))
    assert(r.years == Vector("2021"))
  }

  test("an undeclared entity or an external entity reference fails the parse") {
    assert(parser.parse("<article key=\"a\"><title>&nbsp;</title></article>").isLeft)
    val withXxe = DblpRecordParser(DblpEntities.subset(
      DblpEntities.parseDeclarations("""<!ENTITY xxe SYSTEM "file:///etc/passwd">""")
    ))
    assert(withXxe.parse("<article key=\"a\"><title>&xxe;</title></article>").isLeft)
  }

  test("a sample-shaped article becomes a valid WorkRecord with ordered mentions and a venue") {
    val n = normalize(
      """<article mdate="2024-01-15" key="journals/scsynth/QuorvaneTA19">
        |<author>Alda Quorvane</author><author>Pell Ruskin 0001</author>
        |<title>Synthetic Ledgers.</title><year>2019</year><journal>Synth. J.</journal>
        |<ee>https://doi.org/10.99999/ABC.0001</ee><url>db/x.html</url></article>""".stripMargin
    ).toOption.get
    val w = n.work
    assert(w.workId == "dblp:journals/scsynth/QuorvaneTA19")
    assert(w.doi.contains("10.99999/abc.0001"))
    assert(w.year.contains(2019))
    assert(w.venueId.contains("dblp-venue:journals/scsynth"))
    assert(VenueId.isValid(w.venueId.get))
    assert(w.venueName.contains("Synth. J."))
    assert(w.recordType.contains("article"))
    assert(w.eeLinks == Vector("https://doi.org/10.99999/ABC.0001"))
    assert(w.urls == Vector("db/x.html"))
    assert(w.externalIds.isEmpty && w.topicIds.isEmpty)
    assert(w.provenance.schemaVersion == RecordKind.Work.current)
    assert(w.authors.forall(_.affiliationIds.isEmpty))
    assert(w.authors.map(a => (a.position, a.rawName, a.normalizedName, a.sourceAuthorId)) ==
      Vector(
        (1, "Alda Quorvane", "alda quorvane", Some("Alda Quorvane")),
        (2, "Pell Ruskin 0001", "pell ruskin", Some("Pell Ruskin 0001"))
      ))
    assert(w.authors.map(_.mentionId) == Vector(1, 2).map(p =>
      MentionId.of(w.workId, p).toOption.get
    ))
    assert(w.provenance.sourceDataset == SourceType.Dblp)
    assert(w.provenance.runId == runId)
    assert(w.provenance.snapshot == PipelineFixture.Snapshot)
    assert(w.provenance.contentHash.isDefined)
    assert(n.derived.map(_.kind) == Vector("venue"))
    assert(n.flags.isEmpty)
  }

  test("ee and url lists keep every entry in source order; booktitle is the venue name") {
    val w = normalize(
      """<inproceedings key="conf/x/Y21"><author>A B</author><title>T</title>
        |<booktitle>CONFX</booktitle><ee>https://example.org/b</ee><ee>https://example.org/a</ee>
        |<url>db/conf/x/y.html#Y21</url></inproceedings>""".stripMargin
    ).toOption.get.work
    assert(w.eeLinks == Vector("https://example.org/b", "https://example.org/a"))
    assert(w.urls == Vector("db/conf/x/y.html#Y21"))
    assert(w.recordType.contains("inproceedings"))
    assert(w.venueName.contains("CONFX") && w.venueId.contains("dblp-venue:conf/x"))
  }

  test("a key without a stream prefix keeps the venue name but gets no venue ID or Venue") {
    val n = normalize(
      "<article key=\"Solo\"><author>A B</author><title>T</title><journal>J</journal></article>"
    ).toOption.get
    assert(n.work.venueName.contains("J") && n.work.venueId.isEmpty)
    assert(n.derived.isEmpty)
  }

  test("a record without journal or booktitle has neither venue name nor venue ID") {
    val w = normalize("<article key=\"j/x/N\"><author>A B</author><title>T</title></article>")
      .toOption.get.work
    assert(w.venueName.isEmpty && w.venueId.isEmpty)
  }

  test("a missing year is kept as None, not defaulted") {
    val w = normalize("<article key=\"j/x/A\"><author>A B</author><title>T</title></article>")
      .toOption.get.work
    assert(w.year.isEmpty)
  }

  test("reject reasons: missing key, unsupported type, no title, conflicting or malformed year") {
    def reason(xml: String) = normalize(xml).left.toOption.map(_.reason)
    assert(reason("<article><title>T</title></article>").contains(ReasonCode.MISSING_KEY))
    assert(reason("<www key=\"homepages/1\"><title>Home Page</title></www>")
      .contains(ReasonCode.UNSUPPORTED_RECORD_TYPE))
    assert(reason("<article key=\"j/x/A\"><author>A</author></article>")
      .contains(ReasonCode.MISSING_REQUIRED_FIELD))
    assert(
      reason("<article key=\"j/x/A\"><title>T</title><year>2019</year><year>2020</year></article>")
        .contains(ReasonCode.MALFORMED_FIELD)
    )
    assert(reason("<article key=\"j/x/A\"><title>T</title><year>19x9</year></article>")
      .contains(ReasonCode.MALFORMED_FIELD))
    assert(reason("<article key=\"has space\"><title>T</title></article>")
      .contains(ReasonCode.MALFORMED_KEY))
  }

  test("two different DOIs raise an IDENTIFIER_CONFLICT flag and leave doi empty") {
    val n = normalize(
      """<article key="j/x/A"><title>T</title><ee>https://doi.org/10.1234/a</ee>
        |<ee>https://doi.org/10.1234/b</ee><ee>https://arxiv.org/abs/2101.00001v2</ee></article>""".stripMargin
    ).toOption.get
    assert(n.work.doi.isEmpty)
    assert(n.work.arxivId.contains("2101.00001"))
    assert(n.flags.map(_._1) == Vector(ReasonCode.IDENTIFIER_CONFLICT))
  }

  test("author orcid attributes: bare iD and orcid.org URLs are normalized into the mention") {
    // 0000-0002-1825-0097 is ORCID's documented example iD (valid MOD 11-2 check character).
    val n = normalize(
      """<article key="j/x/O"><author orcid="0000-0002-1825-0097">A B</author>
        |<author orcid="https://orcid.org/0000-0002-1825-0097">C D</author>
        |<author orcid=" http://orcid.org/0000-0002-1825-0097 ">E F</author>
        |<author>G H</author><editor orcid="0000-0002-1825-0097">E D</editor>
        |<title>T</title></article>""".stripMargin
    ).toOption.get
    assert(n.work.authors.map(_.orcid) ==
      Vector.fill(3)(Some("0000-0002-1825-0097")) :+ None)
    assert(n.flags.isEmpty)
  }

  test("a malformed or empty orcid keeps the mention and raises a flag, not a reject") {
    val n = normalize(
      """<article key="j/x/O"><author orcid="0000-0002-1825-0098">A B</author>
        |<author orcid="not-an-orcid">C D</author><author orcid="">E F</author>
        |<author orcid="0000-0002-1825-0097">G H</author><title>T</title></article>""".stripMargin
    ).toOption.get
    assert(n.work.authors.map(a => (a.position, a.orcid)) ==
      Vector((1, None), (2, None), (3, None), (4, Some("0000-0002-1825-0097"))))
    assert(n.flags.map(_._1).toSet == Set(ReasonCode.MALFORMED_IDENTIFIER_DROPPED))
    assert(n.flags.map(_._2).sorted == Vector(
      "author 1: ORCID iD '0000-0002-1825-0098' fails the MOD 11-2 check character",
      "author 2: malformed ORCID iD 'not-an-orcid'",
      "author 3: empty orcid attribute"
    ).sorted)
    // A flag on an accepted record counts only in FLAGGED_RECORDS, never as a schema failure.
    val flag = RejectRecord(
      "dblp-extract",
      Disposition.FLAGGED,
      ReasonCode.MALFORMED_IDENTIFIER_DROPPED,
      "m",
      SourceType.Dblp,
      "s",
      runId,
      None,
      Some("j/x/O"),
      "<raw>"
    )
    assert(Emit.categoryCounter(flag).isEmpty)
  }

  test("person records (www, person, homepages/ keys) never yield a venue ID or Venue") {
    val withPersons = selected ++ Set("www", "person")
    def norm(xml: String) =
      parser.parse(xml).left.map(e => Problem(ReasonCode.MALFORMED_SYNTAX, e, None))
        .flatMap(DblpNormalizer.normalize(_, xml, ctx, withPersons)).toOption.get
    val cases = Vector(
      "<www key=\"homepages/45/123\"><author>P Q</author><title>Home Page</title>" +
        "<journal>J</journal></www>",
      "<person key=\"homepages/45/124\"><author>P Q</author><title>Home Page</title>" +
        "<booktitle>B</booktitle></person>",
      "<www key=\"x/45/125\"><author>P Q</author><title>Home Page</title><journal>J</journal></www>",
      "<article key=\"homepages/45/126\"><author>P Q</author><title>T</title><journal>J</journal>" +
        "</article>"
    )
    cases.foreach { xml =>
      val n = norm(xml)
      assert(n.work.venueId.isEmpty, xml)
      assert(n.derived.isEmpty, xml)
    }
    assert(DblpNormalizer.isPersonRecord("www", "a/b/c"))
    assert(!DblpNormalizer.isPersonRecord("article", "journals/x/Y"))
  }

  test("a proceedings record with editors only is accepted with zero author mentions") {
    val w = normalize(
      "<proceedings key=\"conf/x/2021\"><editor>E F</editor><title>Proc.</title></proceedings>"
    )
      .toOption.get.work
    assert(w.authors.isEmpty)
  }
