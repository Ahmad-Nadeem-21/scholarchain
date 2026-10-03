package scholarchain.tests.adversarial

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobNames, ReasonCode, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.ids.IdentifierGroup
import scholarchain.hadoop.sources.{CrossrefWorks, OpenAlexWorks, SemanticScholarPapers}
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.req

/** Duplicate and conflicting IDs across input files, mappers, and sources, through dblp-extract,
  * source-normalize, and identifier-keys on LocalJobRunner.
  */
class DuplicateIdSpec extends AnyFunSuite:
  LocalMr.init()

  private val tag = "dup-ids"

  private lazy val run: (Path, Map[String, Map[String, Long]]) =
    val root = MrFixture.tempDir("dup-ids")
    val decl = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n"
    val dup = """<article key="j/x/Dup"><author>A B</author><title>Same.</title></article>"""
    val a = MrFixture.write(
      root.resolve("in/dblp/a.xml"),
      decl + dup + "\n" +
        """<article key="j/x/Clash"><author>A B</author><title>One.</title></article>
          |<article key="journals/x/Linked"><author>L K</author><title>Linked.</title><ee>https://doi.org/10.5555/SHARED</ee></article>
          |</dblp>
          |""".stripMargin
    )
    val b = MrFixture.write(
      root.resolve("in/dblp/b.xml"),
      decl + dup + "\n" +
        """<article key="j/x/Clash"><author>A B</author><title>Two.</title></article>
          |</dblp>
          |""".stripMargin
    )
    val cr = MrFixture.write(
      root.resolve("in/crossref.jsonl"),
      Vector(
        """{"DOI": "10.5555/shared", "title": ["Linked."]}""",
        """{"DOI": "10.5555/cr-clash", "title": ["First title"]}""",
        """{"DOI": "10.5555/CR-CLASH", "title": ["Second title"]}"""
      ).mkString("", "\n", "\n")
    )
    val oa = MrFixture.write(
      root.resolve("in/openalex.jsonl"),
      Vector(
        """{"id": "https://openalex.org/W10", "doi": "https://doi.org/10.5555/SHARED", "title": "Linked."}""",
        """{"id": "W11", "doi": "doi:10.5555/shared", "title": "Linked, again."}"""
      ).mkString("", "\n", "\n")
    )
    val s2 = MrFixture.write(
      root.resolve("in/s2.jsonl"),
      Vector(
        """{"corpusid": 21, "title": "Linked.", "externalids": {"DOI": "10.5555/shared", "DBLP": "journals/x/Linked"}}""",
        """{"corpusid": 22, "title": "Linked copy.", "externalids": {"DBLP": " journals/x/Linked "}}""",
        """{"corpusid": 23, "title": "Bad link.", "externalids": {"DBLP": "bad key"}}"""
      ).mkString("", "\n", "\n")
    )
    val conf = MrFixture.conf(root, tag, MrFixture.settings())
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), s"${a.toUri},${b.toUri}")
    conf.set(SettingKeys.input(CrossrefWorks.inputKind), cr.toUri.toString)
    conf.set(SettingKeys.input(OpenAlexWorks.inputKind), oa.toUri.toString)
    conf.set(SettingKeys.input(SemanticScholarPapers.inputKind), s2.toUri.toString)
    val results = HadoopPipeline.run(
      conf,
      Vector(JobNames.DblpExtract, JobNames.SourceNormalize, JobNames.IdentifierKeys)
    )
    (root, results.map(r => r.jobName -> r.counters).toMap)

  private def dir(job: String) = MrFixture.jobDir(run._1, tag, job)
  private def c(job: String) = run._2(job)
  private def reqOf(job: String) =
    scholarchain.hadoop.common.Counters.Required
      .map(x => x.toString -> c(job).getOrElse(x.toString, -1L)).toMap

  test("a DBLP key duplicated across two input files is accepted once and counted as duplicate") {
    // a.xml: Dup, Clash(One), Linked; b.xml: Dup, Clash(Two).
    assert(reqOf(JobNames.DblpExtract) == req(5, 2, 2, conflict = 1, duplicate = 1))
    val keys = MrFixture.lines(dir(JobNames.DblpExtract), "works")
      .map(l => ujson.read(l)("sourceRecordId").str).sorted
    assert(keys == Vector("j/x/Dup", "journals/x/Linked"))
  }

  test("a conflicting DBLP duplicate rejects every version and accepts none") {
    val rej = MrFixture.rejects(dir(JobNames.DblpExtract))
    assert(rej.map(r => (r.reasonCode, r.sourceRecordId)) ==
      Vector.fill(2)((ReasonCode.CONFLICTING_DUPLICATE, Some("j/x/Clash"))))
    assert(rej.map(r => ujson.read(r.raw)("title").str).sorted == Vector("One.", "Two."))
  }

  test("Crossref DOIs that differ only in case are one work key; different content conflicts") {
    assert(reqOf(JobNames.SourceNormalize) == req(8, 6, 2, conflict = 1))
    val rej = MrFixture.rejects(dir(JobNames.SourceNormalize))
    assert(rej.map(r => (r.reasonCode, r.sourceRecordId)).toSet ==
      Set((ReasonCode.CONFLICTING_DUPLICATE, Some("10.5555/cr-clash"))))
    assert(rej.size == 2)
  }

  test("a malformed S2 -> DBLP link is dropped with a flag; the paper is kept") {
    val flags = MrFixture.flags(dir(JobNames.SourceNormalize))
    assert(flags.map(f => (f.reasonCode, f.sourceRecordId)) ==
      Vector((ReasonCode.MALFORMED_IDENTIFIER_DROPPED, Some("23"))))
    assert(c(JobNames.SourceNormalize)("FLAGGED_RECORDS") == 1)
  }

  private lazy val groups: Vector[IdentifierGroup] =
    MrFixture.lines(dir(JobNames.IdentifierKeys), "identifier-groups")
      .map(upickle.default.read[IdentifierGroup](_))

  test("one DOI across four sources (case and resolver variants) forms one exact-ID group") {
    val g = groups.filter(_.namespace == "doi")
    assert(g.map(_.value) == Vector("10.5555/shared"))
    assert(g.head.members.map(_.id).sorted == Vector(
      "dblp:journals/x/Linked",
      "doi:10.5555/shared",
      "openalex:W10",
      "openalex:W11",
      "s2:21"
    ))
    assert(g.head.sources == Vector("crossref", "dblp", "openalex", "semantic_scholar"))
  }

  test("S2 externalids.DBLP links S2 papers to the DBLP work by exact DBLP key") {
    val g = groups.filter(_.namespace == "dblp")
    assert(g.map(_.value) == Vector("journals/x/Linked"))
    assert(g.head.members.map(_.id).sorted == Vector("dblp:journals/x/Linked", "s2:21", "s2:22"))
  }

  test("identifier-keys: within-source collisions are flagged and counted, nothing merged") {
    assert(reqOf(JobNames.IdentifierKeys) == req(8, 0, 0, conflict = 2))
    assert(c(JobNames.IdentifierKeys)("IDENTIFIER_KEYS_EMITTED") == 14)
    assert(c(JobNames.IdentifierKeys)("IDENTIFIER_GROUPS_WRITTEN") == 2)
    assert(c(JobNames.IdentifierKeys)("IDENTIFIER_SINGLETONS") == 6)
    val flags = MrFixture.flags(dir(JobNames.IdentifierKeys))
    assert(flags.map(f => (f.reasonCode, f.sourceDataset.wire, f.sourceRecordId)).sortBy(_._3) ==
      Vector(
        (
          ReasonCode.IDENTIFIER_COLLISION_WITHIN_SOURCE,
          "semantic_scholar",
          Some("dblp:journals/x/Linked")
        ),
        (ReasonCode.IDENTIFIER_COLLISION_WITHIN_SOURCE, "openalex", Some("doi:10.5555/shared"))
      ))
  }
