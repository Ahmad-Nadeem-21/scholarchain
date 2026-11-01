package scholarchain.core

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.io.Source

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.ReadWriter

import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.{ErrorCode, Validator}
import scholarchain.core.validation.Validators.given

/** Phase 4 repair-05 (#5): a JSON key that is not a field of the target record is a decode error.
  * Nothing on the wire is silently dropped, at the top level or in any nested record. Map-typed
  * fields hold data, so their keys stay free.
  */
class RecordStrictnessSpec extends AnyFunSuite:
  import Fixtures.*

  final case class Example[A](name: String, value: A)(using
      val rw: ReadWriter[A],
      val v: Validator[A]
  )

  /** Fields whose JSON objects are Maps (data keys), not records (field-name keys). */
  private val MapFields = Set("externalIds", "features", "properties", "attributes")

  private val examples: Vector[Example[?]] = Vector(
    Example("work-record", work),
    Example("work-record-openalex", openAlexWork),
    Example("work-record-s2", s2Work),
    Example("author-mention", mention3),
    Example("canonical-researcher", researcher),
    Example("authorship-record", authorship),
    Example("publication-team", team),
    Example("publication-mention-team", mentionTeam),
    Example("coauthor-pair-candidate", pairCandidate),
    Example("match-candidate", matchCandidate),
    Example("source-author-profile", openAlexProfile),
    Example("coauthor-edge", edge),
    Example("researcher-metrics", metrics),
    Example("venue", venue),
    Example("institution", institution),
    Example("topic", topic),
    Example("match-decision", matchDecision),
    Example("graph-node", graphNode),
    Example("graph-edge", graphEdge),
    Example("evidence-item", chunkEvidence),
    Example("evidence-bundle", bundle),
    Example("query-plan", queryPlan),
    Example("query-audit", queryAudit),
    Example("answer-claim", claim),
    Example("answer-response", answer),
    Example("run-manifest", runManifest)
  )

  private type Step = Either[String, Int]

  /** Path and owning field name of every JSON object inside `v` (the root has owner ""). */
  private def objects(
      v: ujson.Value,
      path: Vector[Step],
      owner: String
  ): Vector[(Vector[Step], String)] =
    v match
      case o: ujson.Obj =>
        (path, owner) +: o.value.toVector.flatMap((k, c) => objects(c, path :+ Left(k), k))
      case a: ujson.Arr =>
        a.value.toVector.zipWithIndex.flatMap((c, i) => objects(c, path :+ Right(i), owner))
      case _ => Vector.empty

  private def at(v: ujson.Value, path: Vector[Step]): ujson.Value =
    path.foldLeft(v)((cur, s) => s.fold(k => cur(k), i => cur(i)))

  private def show(path: Vector[Step]): String =
    "$" + path.map(_.fold(k => s".$k", i => s"[$i]")).mkString

  private def injectEverywhere[A](e: Example[A]): Unit =
    given ReadWriter[A] = e.rw
    given Validator[A] = e.v
    val base = WireCodec.toJson(e.value)
    val targets = objects(base, Vector.empty, "")
    assert(targets.nonEmpty)
    for (path, owner) <- targets do
      val js = ujson.read(ujson.write(base))
      at(js, path).obj("unknownField") = ujson.Num(1)
      val r = WireCodec.decode[A](ujson.write(js))
      val where = s"${e.name} at ${show(path)}"
      // Never silently dropped: the decoded value can never equal the original.
      assert(r != Right(e.value), s"$where: unknown key was silently dropped")
      if !MapFields.contains(owner) then
        assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)), s"$where: $r")

  examples.foreach { e =>
    test(s"an unknown key in any record object is a decode error: ${e.name}") {
      injectEverywhere(e)
    }
  }

  test("the injection covers every nested record class") {
    val owners = examples.flatMap { e =>
      objects(WireCodec.toJson(e.value)(using e.rw), Vector.empty, "").map(_._2)
    }.toSet
    for f <- Seq("provenance", "authors", "window", "limits", "inputs", "graphEvidence", "claims")
    do assert(owners.contains(f), s"no example has a nested '$f' object")
  }

  // ---------------------------------------------------------------- frozen negative examples

  private def negative(name: String): String =
    val in = getClass.getResourceAsStream(s"/wire/negative/$name.json")
    assert(in != null, s"missing frozen negative example wire/negative/$name.json")
    try Source.fromInputStream(in, "UTF-8").mkString
    finally in.close()

  /** The frozen file is rejected, and removing exactly the injected key makes it decode to the
    * fixture, so the unknown key is the file's only defect.
    */
  private def frozenNegative[A](name: String, expected: A, path: Vector[Step], key: String)(using
      ReadWriter[A],
      Validator[A]
  ): Unit =
    val text = negative(name)
    val r = WireCodec.decode[A](text)
    assert(r.left.exists(_.exists(_.code == ErrorCode.DecodeError)), s"$name: $r")
    assert(r.left.exists(_.exists(_.message.contains(key))), s"$name does not name '$key': $r")
    val js = ujson.read(text)
    assert(at(js, path).obj.remove(key).isDefined, s"$name has no '$key' at ${show(path)}")
    assert(WireCodec.decode[A](ujson.write(js)) == Right(expected), name)

  test("frozen negative: match-candidate with a top-level score is rejected") {
    frozenNegative("match-candidate-unknown-key", matchCandidate, Vector.empty, "score")
  }

  test("frozen negative: unknown key inside a nested AuthorMention is rejected") {
    frozenNegative(
      "work-record-unknown-key-in-author-mention",
      work,
      Vector(Left("authors"), Right(1)),
      "researcherId"
    )
  }

  test("frozen negative: unknown key inside Provenance is rejected") {
    frozenNegative(
      "canonical-researcher-unknown-key-in-provenance",
      researcher,
      Vector(Left("provenance")),
      "reviewer"
    )
  }

  test("frozen negative: unknown key inside a YearWindow is rejected") {
    frozenNegative(
      "coauthor-edge-unknown-key-in-window",
      edge,
      Vector(Left("window")),
      "inclusive"
    )
  }

  // ---------------------------------------------------------------- what strictness must not break

  test("Map-field keys are data: a new feature name decodes and is kept") {
    val js = WireCodec.toJson(matchCandidate)
    js("features")("score") = ujson.Num(0.5)
    val r = WireCodec.decode[MatchCandidate](ujson.write(js))
    assert(r.map(_.features.get("score")) == Right(Some(0.5)), r.toString)
  }

  test("a field name used as a Map key is still data") {
    val js = WireCodec.toJson(researcher)
    js("externalIds")("provenance") = ujson.Str("x")
    val r = WireCodec.decode[CanonicalResearcher](ujson.write(js))
    assert(r.map(_.externalIds.get("provenance")) == Right(Some("x")), r.toString)
  }

  test("None Option fields written as null still decode under strict keys") {
    val js = WireCodec.toJson(work)
    assert(js("arxivId") == ujson.Null && js("provenance")("contentHash") == ujson.Null)
    assert(WireCodec.decode[WorkRecord](ujson.write(js)) == Right(work))
  }

  test("every record class in Records.scala carries @allowUnknownKeys(false)") {
    val file = CoreSources.mainScala.resolve("scholarchain/core/model/Records.scala")
    val lines = new String(Files.readAllBytes(file), UTF_8).linesIterator.toVector
    val classes = lines.zipWithIndex.filter(_._1.startsWith("final case class "))
    assert(classes.size >= 27, s"only ${classes.size} record classes found")
    val bare = classes.collect {
      case (l, i) if i == 0 || lines(i - 1).trim != "@allowUnknownKeys(false)" => l
    }
    assert(bare.isEmpty, s"record classes without strict decoding: ${bare.mkString("; ")}")
  }
