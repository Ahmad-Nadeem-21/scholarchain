package scholarchain.core

import scala.io.Source

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.ReadWriter

import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.{ErrorCode, Validator}
import scholarchain.core.validation.Validators.given

/** Frozen wire examples. Each file under `src/test/resources/wire/v1/` is the exact v1 JSON of one
  * representative record. Encoding the fixture must produce it, decoding it must give the fixture
  * back, and it must validate. Changing a file means changing the wire format, which requires a
  * schema-version bump (RecordKind) and a new example directory.
  */
class WireContractSpec extends AnyFunSuite:
  import Fixtures.*

  final case class Example[A](name: String, value: A)(using
      val rw: ReadWriter[A],
      val v: Validator[A]
  )

  val examples: Vector[Example[?]] = Vector(
    Example("work-record", work),
    Example("author-mention", mention3),
    Example("canonical-researcher", researcher),
    Example("authorship-record", authorship),
    Example("publication-team", team),
    Example("coauthor-pair-candidate", pairCandidate),
    Example("coauthor-edge", edge),
    Example("researcher-metrics", metrics),
    Example("venue", venue),
    Example("institution", institution),
    Example("topic", topic),
    Example("match-decision", matchDecision),
    Example("match-decision-unresolved", unresolvedDecision),
    Example("graph-node", graphNode),
    Example("graph-edge", graphEdge),
    Example("evidence-item", chunkEvidence),
    Example("evidence-bundle", bundle),
    Example("query-plan", queryPlan),
    Example("answer-claim", claim),
    Example("answer-response", answer),
    Example("run-manifest", runManifest)
  )

  private def resource(name: String): Option[String] =
    Option(getClass.getResourceAsStream(s"/wire/v1/$name.json")).map { in =>
      try Source.fromInputStream(in, "UTF-8").mkString
      finally in.close()
    }

  private def check[A](e: Example[A]): Unit =
    given ReadWriter[A] = e.rw
    given Validator[A] = e.v
    val actual = WireCodec.toJson(e.value)
    resource(e.name) match
      case None =>
        fail(s"missing frozen example wire/v1/${e.name}.json; current encoding:\n" +
          WireCodec.encodePretty(e.value))
      case Some(text) =>
        assert(
          ujson.read(text) == actual,
          s"wire drift for ${e.name}; current encoding:\n${WireCodec.encodePretty(e.value)}"
        )
        assert(WireCodec.decode[A](text) == Right(e.value))

  examples.foreach { e =>
    test(s"frozen v1 wire example round-trips and validates: ${e.name}") {
      check(e)
    }
  }

  test("every one of the 20 required domain records has a frozen example") {
    val required = Set(
      "work-record",
      "author-mention",
      "canonical-researcher",
      "authorship-record",
      "publication-team",
      "coauthor-pair-candidate",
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
      "answer-claim",
      "answer-response"
    )
    // Provenance is covered inside every example; there is no standalone provenance record.
    assert(required.subsetOf(examples.map(_.name).toSet))
    assert(RecordKind.values.length == 19)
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
    test(s"decode rejects a missing or null provenance: ${e.name}") {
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
    test(s"decode rejects an unsupported schema version: ${e.name}") {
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
