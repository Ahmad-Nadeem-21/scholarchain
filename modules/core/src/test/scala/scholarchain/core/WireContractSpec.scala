package scholarchain.core

import scala.io.Source

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.ReadWriter

import scholarchain.core.ids.{CommunityId, ComponentId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.{ErrorCode, Validator}
import scholarchain.core.validation.Validators.given

/** Frozen wire examples. Each file under `src/test/resources/wire/vN/` is the exact JSON of one
  * representative record at schema version N of its kind. Encoding the fixture must produce it,
  * decoding it must give the fixture back, and it must validate. Changing a file means changing the
  * wire format, which requires a schema-version bump (RecordKind) and a new example directory.
  * Superseded examples stay in their old directory as history and must be rejected, unless
  * SchemaVersions.stillReadable keeps their version readable (e.g. `researcher-metrics-v1`).
  */
class WireContractSpec extends AnyFunSuite:
  import Fixtures.*

  final case class Example[A](name: String, value: A, dir: String = "v1")(using
      val rw: ReadWriter[A],
      val v: Validator[A]
  )

  val examples: Vector[Example[?]] = Vector(
    Example("work-record", work, "v2"),
    Example("work-record-openalex", openAlexWork, "v2"),
    Example("work-record-s2", s2Work, "v2"),
    Example("author-mention", mention3, "v2"),
    Example("canonical-researcher", researcher),
    Example("authorship-record", authorship),
    Example("publication-team", team),
    Example("publication-mention-team", mentionTeam),
    Example("coauthor-pair-candidate", pairCandidate, "v2"),
    Example("coauthor-pair-candidate-same-source-author", repeatedAuthorPair, "v2"),
    Example("match-candidate", matchCandidate),
    Example("source-author-profile", openAlexProfile),
    Example("source-author-profile-s2", s2Profile),
    Example("coauthor-edge", edge),
    Example("researcher-metrics", metrics, "v2"),
    Example("researcher-metrics", metricsV1), // superseded, still readable (SchemaVersions)
    Example("venue", venue),
    Example("institution", institution),
    Example("topic", topic),
    Example("match-decision", matchDecision),
    Example("match-decision-unresolved", unresolvedDecision),
    Example("graph-node", graphNode),
    Example("graph-edge", graphEdge),
    Example("evidence-item", chunkEvidence),
    Example("evidence-bundle", bundle),
    Example("query-plan", queryPlan, "v2"),
    Example("query-audit", queryAudit),
    Example("answer-claim", claim),
    Example("answer-response", answer),
    Example("run-manifest", runManifest)
  )

  private def resource(dir: String, name: String): Option[String] =
    Option(getClass.getResourceAsStream(s"/wire/$dir/$name.json")).map { in =>
      try Source.fromInputStream(in, "UTF-8").mkString
      finally in.close()
    }

  private def check[A](e: Example[A]): Unit =
    given ReadWriter[A] = e.rw
    given Validator[A] = e.v
    val actual = WireCodec.toJson(e.value)
    resource(e.dir, e.name) match
      case None =>
        fail(s"missing frozen example wire/${e.dir}/${e.name}.json; current encoding:\n" +
          WireCodec.encodePretty(e.value))
      case Some(text) =>
        assert(
          ujson.read(text) == actual,
          s"wire drift for ${e.name}; current encoding:\n${WireCodec.encodePretty(e.value)}"
        )
        assert(WireCodec.decode[A](text) == Right(e.value))

  examples.foreach { e =>
    test(s"frozen ${e.dir} wire example round-trips and validates: ${e.name}") {
      check(e)
    }
  }

  test("a frozen example's directory matches the schema version it carries") {
    for e <- examples.filterNot(_.name == "run-manifest") do
      val js = WireCodec.toJson(e.value)(using e.rw)
      val version = js("provenance")("schemaVersion").str
      assert(version.endsWith("-" + e.dir), s"${e.name}: $version is not in wire/${e.dir}")
  }

  // Human-approved decision (Phase 4, repair-02): v1 of the three changed kinds is not readable by
  // this build (see RecordKind).
  test(
    "superseded v1 examples of work, author-mention, coauthor-pair-candidate, query-plan are rejected"
  ) {
    def rejected[A](name: String)(using ReadWriter[A], Validator[A]): Unit =
      val text = resource("v1", name).getOrElse(fail(s"historical wire/v1/$name.json is missing"))
      assert(WireCodec.decode[A](text).isLeft, s"$name v1 must not decode")
    rejected[WorkRecord]("work-record")
    rejected[AuthorMention]("author-mention")
    rejected[CoauthorPairCandidate]("coauthor-pair-candidate")
    // Phase 9 step 9-0: query-plan-v1 is superseded by v2.
    rejected[QueryPlan]("query-plan")
  }

  test("a v1 schema version on a v2 record is an unsupported schema version") {
    val js = WireCodec.toJson(pairCandidate)
    js("provenance")("schemaVersion") = ujson.Str("coauthor-pair-candidate-v1")
    val r = WireCodec.decode[CoauthorPairCandidate](ujson.write(js))
    assert(r.left.exists(_.exists(_.code == ErrorCode.UnsupportedSchemaVersion)), r.toString)
  }

  test("new v2 fields are required on the wire: a missing key is a decode error") {
    for key <- Seq("recordType", "venueName", "eeLinks", "urls", "externalIds", "topicIds") do
      val js = ujson.Obj.from(WireCodec.toJson(work).obj.filterNot(_._1 == key))
      val r = WireCodec.decode[WorkRecord](ujson.write(js))
      assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)), s"$key: $r")
    for key <- Seq("positionA", "positionB", "sameSourceAuthor") do
      val js = ujson.Obj.from(WireCodec.toJson(pairCandidate).obj.filterNot(_._1 == key))
      val r = WireCodec.decode[CoauthorPairCandidate](ujson.write(js))
      assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)), s"$key: $r")
    val m = ujson.Obj.from(WireCodec.toJson(mention3).obj.filterNot(_._1 == "affiliationIds"))
    assert(WireCodec.decode[AuthorMention](ujson.write(m)).isLeft)
  }

  // Phase 6 repair-02 (review-02 m2, human decision: enforce): researcher-metrics-v2.
  test("researcher-metrics-v2 is current; v1 is the only other readable metrics version") {
    assert(RecordKind.ResearcherMetrics.current == "researcher-metrics-v2")
    assert(SchemaVersions.ResearcherMetricsV1 == "researcher-metrics-v1")
    assert(RecordKind.ResearcherMetrics.supported ==
      Set("researcher-metrics-v1", "researcher-metrics-v2"))
    for k <- RecordKind.values if k != RecordKind.ResearcherMetrics do
      assert(k.supported == Set(k.current), k.toString)
  }

  test(
    "frozen researcher-metrics-v2 carries real core IDs computed by ComponentId and CommunityId"
  ) {
    val text = resource("v2", "researcher-metrics").getOrElse(fail("wire/v2 metrics missing"))
    val js = ujson.read(text)
    val members = Vector(r1, r2, r3)
    assert(js("componentId").str == ComponentId.ofMembers(window, "graph-v1", members).orFail)
    assert(js("communityId").str == CommunityId.of(window, "graph-v1", "metrics-v1", r1).orFail)
    assert(ComponentId.isValid(js("componentId").str))
    assert(CommunityId.isValid(js("communityId").str))
    assert(js("provenance")("schemaVersion").str == "researcher-metrics-v2")
  }

  test("frozen researcher-metrics-v1 stays readable, but its free-form IDs are rejected as v2") {
    val text = resource("v1", "researcher-metrics").getOrElse(fail("wire/v1 metrics missing"))
    assert(WireCodec.decode[ResearcherMetrics](text) == Right(metricsV1))
    val js = ujson.read(text)
    js("provenance")("schemaVersion") = ujson.Str("researcher-metrics-v2")
    val r = WireCodec.decode[ResearcherMetrics](ujson.write(js))
    val bad = r.left.toOption.toVector.flatten.filter(_.code == ErrorCode.MalformedId).map(_.path)
    assert(bad.toSet == Set("$.componentId", "$.communityId"), r.toString)
  }

  test("a non-finite match-candidate feature cannot pass decoding") {
    val js = WireCodec.toJson(matchCandidate)
    js("features")("name_exact") = ujson.Str("NaN")
    assert(WireCodec.decode[MatchCandidate](ujson.write(js)).isLeft)
  }

  test("every required domain record has a frozen example") {
    val required = Set(
      "work-record",
      "author-mention",
      "canonical-researcher",
      "authorship-record",
      "publication-team",
      "publication-mention-team",
      "coauthor-pair-candidate",
      "match-candidate",
      "source-author-profile",
      "coauthor-edge",
      "researcher-metrics",
      "venue",
      "institution",
      "topic",
      "match-decision",
      "graph-node",
      "graph-edge",
      "evidence-item",
      "evidence-bundle",
      "query-plan",
      "query-audit",
      "answer-claim",
      "answer-response"
    )
    // Provenance is covered inside every example; there is no standalone provenance record.
    assert(required.subsetOf(examples.map(_.name).toSet))
    assert(RecordKind.values.length == 23)
  }

  private def withoutProvenance[A](e: Example[A]): Unit =
    given ReadWriter[A] = e.rw
    given Validator[A] = e.v
    val obj = WireCodec.toJson(e.value).obj
    val removed = ujson.Obj.from(obj.filterNot(_._1 == "provenance"))
    val nulled =
      ujson.Obj.from(obj.map((k, v) => if k == "provenance" then k -> ujson.Null else k -> v))
    for bad <- Seq(removed, nulled) do
      val r = WireCodec.decode[A](ujson.write(bad))
      assert(r.left.exists(_.exists(_.code == ErrorCode.MissingProvenance)), s"${e.name}: $r")

  examples.filterNot(_.name == "run-manifest").foreach { e =>
    test(s"decode rejects a missing or null provenance: ${e.dir}/${e.name}") {
      withoutProvenance(e)
    }
  }

  private def unsupportedVersion[A](e: Example[A]): Unit =
    given ReadWriter[A] = e.rw
    given Validator[A] = e.v
    val js = WireCodec.toJson(e.value)
    js("provenance")("schemaVersion") = ujson.Str("unknown-v999")
    val r = WireCodec.decode[A](ujson.write(js))
    assert(r.left.exists(_.exists(_.code == ErrorCode.UnsupportedSchemaVersion)), s"${e.name}: $r")

  examples.filterNot(_.name == "run-manifest").foreach { e =>
    test(s"decode rejects an unsupported schema version: ${e.dir}/${e.name}") {
      unsupportedVersion(e)
    }
  }

  test("run manifest rejects an unsupported manifest version") {
    val js = WireCodec.toJson(runManifest)
    js("manifestVersion") = ujson.Str("run-manifest-v999")
    val r = WireCodec.decode[RunManifest](ujson.write(js))
    assert(r.left.exists(_.exists(_.code == ErrorCode.UnsupportedSchemaVersion)))
  }

  test("a missing Option field is a decode error, not a default") {
    val obj = WireCodec.toJson(work).obj
    val js = ujson.Obj.from(obj.filterNot(_._1 == "doi"))
    val r = WireCodec.decode[WorkRecord](ujson.write(js))
    assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)), r.toString)
  }

  test("an unknown enum wire value is a decode error") {
    val js = WireCodec.toJson(matchDecision)
    js("decision") = ujson.Str("MAYBE")
    val r = WireCodec.decode[MatchDecision](ujson.write(js))
    assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)))
  }

  test("decode runs validation after structural decoding") {
    val js = WireCodec.toJson(authorship)
    js("confidence") = ujson.Num(1.5)
    val r = WireCodec.decode[AuthorshipRecord](ujson.write(js))
    assert(r.left.exists(_.exists(_.code == ErrorCode.ConfidenceOutOfRange)))
  }

  test("malformed JSON and non-object JSON are rejected") {
    assert(WireCodec.decode[WorkRecord]("{").left.exists(_.head.code == ErrorCode.DecodeError))
    assert(WireCodec.decode[WorkRecord]("[]").left.exists(_.head.code == ErrorCode.DecodeError))
  }

  test("Unicode names survive the wire unchanged") {
    val back = WireCodec.decode[AuthorMention](WireCodec.encode(mention3))
    assert(back.map(_.rawName) == Right("Zoë Ångström-Vœl"))
  }
