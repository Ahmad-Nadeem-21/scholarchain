package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import upickle.default.{Reader, Writer}

import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.Validator
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.blocking.Block
import scholarchain.hadoop.common.{
  JobResult,
  OversizeGroup,
  RejectRecord,
  RunInputs,
  RunInputsRecord,
  SettingKeys
}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.ids.IdentifierGroup
import scholarchain.hadoop.sources.{
  CrossrefWorks,
  OpenAlexAuthors,
  OpenAlexWorks,
  OrcidRecords,
  SemanticScholarAuthors,
  SemanticScholarPapers
}
import scholarchain.hadoop.teams.OversizeTeam
import scholarchain.tests.support.{LocalMr, MrFixture}

/** Phase 4 repair-05, core #5 across the boundary: core now rejects unknown JSON keys on decode
  * (`@allowUnknownKeys(false)`, nested records included). Every output kind the hadoop pipeline
  * writes is read back here. Core record kinds must decode under core's strict decoding AND equal
  * core's own encoding of the decoded value as a JSON value, which states explicitly that hadoop
  * writes no extra key and drops none. Hadoop-owned kinds must round-trip through their own format.
  *
  * Inputs: the synthetic samples under datasets/samples (every source kind) plus a giant DBLP team,
  * with small caps so oversize teams, blocks, and identifier groups are produced too.
  */
class HadoopOutputStrictDecodeSpec extends AnyFunSuite:
  LocalMr.init()

  private val tag = "strict-decode"
  private lazy val root: Path = MrFixture.tempDir(tag)

  private lazy val results: Vector[JobResult] =
    val samples = MrFixture.repoRoot.resolve("datasets/samples")
    val giant = (1 to 12).map(i => s"<author>Giant Member$i</author>").mkString
    val extra = MrFixture.write(
      root.resolve("in/extra.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
        s"""<article key="journals/sd/Giant">$giant<author>Alda Quorvane</author><title>Synthetic Coauthorship Ledgers for Collaboration Studies.</title><year>2019</year><journal>Synth. J. Collab. Stud.</journal></article>""" +
        "\n</dblp>\n"
    )
    val c = MrFixture.conf(
      root,
      tag,
      MrFixture.settings(reducers = 2, maxTeam = 4, maxBlock = 3, maxGroup = 2)
    )
    c.set(
      SettingKeys.input(DblpExtractJob.InputKind),
      Vector(samples.resolve("dblp/sample.xml"), extra).map(_.toUri.toString).mkString(",")
    )
    Vector(
      OpenAlexWorks.inputKind -> "openalex/works.jsonl",
      OpenAlexAuthors.inputKind -> "openalex/authors.jsonl",
      CrossrefWorks.inputKind -> "crossref/works.jsonl",
      OrcidRecords.inputKind -> "orcid/records.jsonl",
      SemanticScholarPapers.inputKind -> "semantic_scholar/papers.jsonl",
      SemanticScholarAuthors.inputKind -> "semantic_scholar/authors.jsonl"
    ).foreach((k, f) => c.set(SettingKeys.input(k), samples.resolve(f).toUri.toString))
    HadoopPipeline.run(c, MrFixture.allJobs)

  private def runDir = MrFixture.runDir(root, tag)

  /** (job, kind) → every JSON line of that output kind. */
  private lazy val outputs: Map[(String, String), Vector[String]] =
    val _ = results
    MrFixture.allJobs.flatMap { job =>
      val dir = MrFixture.jobDir(root, tag, job)
      MrFixture.files(dir).toVector
        .filter(_._1.split('/').last.startsWith("part-"))
        .groupBy(_._1.split('/').head)
        .map((kind, fs) =>
          (job, kind) -> fs.sortBy(_._1).flatMap((_, b) =>
            new String(b, UTF_8).split("\n").toVector.filter(_.nonEmpty)
          )
        )
    }.toMap

  /** Strict core decode, then core's own encoding must equal the written line as a JSON value. */
  private def core[A: Reader: Writer](line: String)(using Validator[A]): Option[String] =
    WireCodec.decode[A](line) match
      case Left(es) => Some(s"core decode failed: ${es.mkString("; ")}")
      case Right(a) =>
        val canon = ujson.read(WireCodec.encode(a))
        val written = ujson.read(line)
        Option.when(canon != written)(s"written JSON differs from core's encoding: $canon")

  /** Hadoop-owned format: decode with its own reader and re-encode to the same JSON value. */
  private def own[A: Reader: Writer](line: String): Option[String] =
    scala.util.Try(upickle.default.read[A](line)).toEither match
      case Left(e) => Some(s"decode failed: ${e.getMessage}")
      case Right(a) =>
        Option.when(ujson.read(upickle.default.write(a)) != ujson.read(line))("re-encoding differs")

  private val coreKinds: Map[String, String => Option[String]] = Map(
    "works" -> core[WorkRecord],
    "mentions" -> core[AuthorMention],
    "profiles" -> core[SourceAuthorProfile],
    "venues" -> core[Venue],
    "institutions" -> core[Institution],
    "topics" -> core[Topic],
    "teams" -> core[PublicationMentionTeam],
    "pairs" -> core[CoauthorPairCandidate],
    "match-candidates" -> core[MatchCandidate]
  )

  private val ownKinds: Map[String, String => Option[String]] = Map(
    "rejects" -> own[RejectRecord],
    "flags" -> own[RejectRecord],
    "blocks" -> own[Block],
    "oversize-blocks" -> own[OversizeGroup],
    "oversize-identifier-groups" -> own[OversizeGroup],
    "identifier-groups" -> own[IdentifierGroup],
    "oversize-teams" -> own[OversizeTeam]
  )

  test("the run produces every core output kind (so the check below covers all of them)") {
    val kinds = outputs.filter(_._2.nonEmpty).keySet.map(_._2)
    assert(coreKinds.keySet.subsetOf(kinds), s"missing: ${coreKinds.keySet.diff(kinds)}")
    assert(
      Set("flags", "blocks", "oversize-blocks", "oversize-teams").subsetOf(kinds),
      s"kinds: $kinds"
    )
    assert(kinds.contains("identifier-groups") || kinds.contains("oversize-identifier-groups"))
  }

  test("every output kind is known: hadoop writes no output kind outside the contracts") {
    val unknown = outputs.keySet.map(_._2).diff(coreKinds.keySet ++ ownKinds.keySet)
    assert(unknown.isEmpty, s"unknown output kinds: $unknown")
  }

  test(
    "every core-kind line decodes strictly and equals core's encoding (no extra, none missing)"
  ) {
    val bad = outputs.toVector.sortBy(_._1).flatMap { case ((job, kind), lines) =>
      coreKinds.get(kind).toVector.flatMap(check =>
        lines.flatMap(l => check(l).map(p => s"$job/$kind: $p in ${l.take(160)}"))
      )
    }
    info(
      outputs.toVector.sortBy(_._1).map { case ((j, k), ls) => s"$j/$k=${ls.size}" }.mkString(", ")
    )
    assert(bad.isEmpty, bad.take(10).mkString("\n"))
  }

  test("core's strict decoding is really active on hadoop output: an added key is rejected") {
    val samples = coreKinds.keySet.toVector.sorted.flatMap(k =>
      outputs.collectFirst { case ((_, `k`), ls) if ls.nonEmpty => k -> ls.head }
    )
    assert(samples.size == coreKinds.size)
    val stillAccepted = samples.flatMap { (k, line) =>
      val top = ujson.read(line)
      top.obj("hadoopExtra") = ujson.Str("x")
      val nested = ujson.read(line)
      nested("provenance").obj("hadoopExtra") = ujson.Str("x")
      Vector("top" -> ujson.write(top), "provenance" -> ujson.write(nested)).collect {
        case (where, json) if coreKinds(k)(json).isEmpty => s"$k ($where)"
      }
    }
    assert(stillAccepted.isEmpty, s"extra keys accepted: $stillAccepted")
  }

  test("every hadoop-owned line round-trips through its own format") {
    val bad = outputs.toVector.sortBy(_._1).flatMap { case ((job, kind), lines) =>
      ownKinds.get(kind).toVector.flatMap(check =>
        lines.flatMap(l => check(l).map(p => s"$job/$kind: $p in ${l.take(160)}"))
      )
    }
    assert(bad.isEmpty, bad.take(10).mkString("\n"))
  }

  test("_RUN_INPUTS.json round-trips through hadoop-run-inputs-v1 with no extra key") {
    val _ = results
    val text = new String(Files.readAllBytes(runDir.resolve(RunInputs.FileName)), UTF_8)
    assert(own[RunInputsRecord](text).isEmpty)
    assert(ujson.read(text).obj.keySet == Set(
      "recordSchemaVersion",
      "runId",
      "inputs",
      "snapshots",
      "settingsDigest",
      "digestedSettings"
    ))
  }
