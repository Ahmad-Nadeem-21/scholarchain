package scholarchain.tests.adversarial

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{MatchCandidate, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.blocking.Block
import scholarchain.hadoop.common.{Disposition, JobNames, JobResult, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.tests.support.{LocalMr, MrFixture, SyntheticOrcids}

/** Phase 4 repair-05: DBLP `<author orcid="...">` in every form the work order names. Each record
  * carries one form. A malformed or empty value is flagged (MALFORMED_IDENTIFIER_DROPPED, counted
  * only in FLAGGED_RECORDS) and the mention is kept without an iD; accepted forms are normalized by
  * core, feed the `mention-orcid` blocking family, and decide `orcid.equal`.
  *
  * Accepted forms per the human-approved decision (modules/hadoop/README.md): a bare iD and the
  * `https://orcid.org/` and `http://orcid.org/` URL forms. `orcid.org/` without a scheme is not in
  * that list and is expected to be flagged.
  */
class DblpOrcidFormsSpec extends AnyFunSuite:
  LocalMr.init()

  private val tag = "orcid-forms"

  private val id1 = SyntheticOrcids.of("000000021825009") // 0000-0002-1825-0097
  private val idX = SyntheticOrcids.endingInX(31000000000000L, 1).head
  private val badCheck = SyntheticOrcids.badCheck("000000021825009")
  private val shortId = "0000-0002-1825"

  /** (key, author orcid attribute or None, expected normalized orcid of the "Orc Person" mention).
    */
  private val cases: Vector[(String, Option[String], Option[String])] = Vector(
    ("Bare", Some(id1), Some(id1)),
    ("LowerX", Some(idX.toLowerCase), Some(idX)),
    ("UpperX", Some(idX), Some(idX)),
    ("Https", Some(s"https://orcid.org/$id1"), Some(id1)),
    ("Http", Some(s"http://orcid.org/$id1"), Some(id1)),
    ("HttpsUpperHost", Some(s"HTTPS://ORCID.ORG/$id1"), Some(id1)),
    ("NoScheme", Some(s"orcid.org/$id1"), None),
    ("Spaces", Some(s"   $id1 \t "), Some(id1)),
    ("BadCheck", Some(badCheck), None),
    ("Length", Some(shortId), None),
    ("Empty", Some(""), None),
    ("Blank", Some("   "), None),
    ("Absent", None, None)
  )

  private def authorTag(name: String, orcid: Option[String]) =
    orcid.fold(s"<author>$name</author>")(o => s"""<author orcid="$o">$name</author>""")

  private lazy val root: Path = MrFixture.tempDir("orcid-forms")

  private lazy val results: Vector[JobResult] =
    val recs = cases.map { (k, o, _) =>
      s"""<article key="journals/oc/$k">${authorTag(
          "Orc Person",
          o
        )}<title>Orcid $k.</title><year>2021</year></article>"""
    } ++ Vector(
      // Two authors: position 1 has a bad check character, position 2 a valid iD.
      s"""<article key="journals/oc/Two">${authorTag("Other Person", Some(badCheck))}${authorTag(
          "Orc Person",
          Some(id1)
        )}<title>Orcid Two.</title><year>2021</year></article>""",
      // An editor's orcid is not read: no flag, editors are not mentions.
      s"""<proceedings key="conf/oc/Editor"><editor orcid="not-an-orcid">Ed Itor</editor><title>Orcid Editor.</title><year>2021</year></proceedings>"""
    )
    val file = MrFixture.write(
      root.resolve("in/dblp.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + recs.mkString("\n") + "\n</dblp>\n"
    )
    val c =
      MrFixture.conf(root, tag, MrFixture.settings(reducers = 2, maxTeam = 10, maxBlock = 20))
    c.set(SettingKeys.input(DblpExtractJob.InputKind), file.toUri.toString)
    HadoopPipeline.run(c, Vector(JobNames.DblpExtract, JobNames.Blocking, JobNames.MatchCandidates))

  /** The job directory of `n`, after the pipeline has run (forces `results`). */
  private def job(n: String) =
    val _ = results
    MrFixture.jobDir(root, tag, n)
  private def counters(n: String) = results.find(_.jobName == n).get.counters

  private lazy val works: Map[String, WorkRecord] =
    MrFixture.lines(job(JobNames.DblpExtract), "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(e => fail(e.toString), identity))
      .map(w => w.sourceRecordId -> w).toMap

  test("the synthetic iDs are well formed (independent MOD 11-2 check)") {
    assert(id1 == "0000-0002-1825-0097")
    assert(idX.endsWith("X") && idX.length == 19)
    assert(badCheck != id1 && badCheck.take(18) == id1.take(18))
  }

  test("every ORCID form keeps its record and its mention; the iD is exactly the expected one") {
    cases.foreach { (k, _, expected) =>
      val w = works.getOrElse(s"journals/oc/$k", fail(s"work journals/oc/$k missing"))
      assert(w.authors.size == 1, k)
      assert(w.authors.head.rawName == "Orc Person", k)
      assert(w.authors.head.orcid == expected, k)
    }
    val two = works("journals/oc/Two")
    assert(two.authors.map(a => (a.position, a.rawName, a.orcid)) ==
      Vector((1, "Other Person", None), (2, "Orc Person", Some(id1))))
    val ed = works("conf/oc/Editor")
    assert(ed.authors.isEmpty)
    assert(works.size == cases.size + 2)
  }

  test("malformed and empty ORCID values raise exactly one flag each, with the exact message") {
    val flags = MrFixture.flags(job(JobNames.DblpExtract))
    val got =
      flags.map(f => (f.sourceRecordId.getOrElse(""), f.reasonCode.toString, f.message)).sorted
    val expected = Vector(
      ("journals/oc/Blank", "MALFORMED_IDENTIFIER_DROPPED", "author 1: empty orcid attribute"),
      ("journals/oc/Empty", "MALFORMED_IDENTIFIER_DROPPED", "author 1: empty orcid attribute"),
      (
        "journals/oc/BadCheck",
        "MALFORMED_IDENTIFIER_DROPPED",
        s"author 1: ORCID iD '$badCheck' fails the MOD 11-2 check character"
      ),
      (
        "journals/oc/Length",
        "MALFORMED_IDENTIFIER_DROPPED",
        s"author 1: malformed ORCID iD '$shortId'"
      ),
      (
        "journals/oc/NoScheme",
        "MALFORMED_IDENTIFIER_DROPPED",
        s"author 1: malformed ORCID iD 'orcid.org/$id1'"
      ),
      (
        "journals/oc/Two",
        "MALFORMED_IDENTIFIER_DROPPED",
        s"author 1: ORCID iD '$badCheck' fails the MOD 11-2 check character"
      )
    ).sorted
    assert(got == expected)
    assert(flags.forall(_.disposition == Disposition.FLAGGED))
    assert(MrFixture.rejects(job(JobNames.DblpExtract)).isEmpty)
  }

  test("dblp-extract counters: flags count only as FLAGGED_RECORDS, never as schema failures") {
    val c = counters(JobNames.DblpExtract)
    assert(MrFixture.required(results.find(_.jobName == JobNames.DblpExtract).get) ==
      MrFixture.req(input = cases.size + 2, accepted = cases.size + 2, rejected = 0))
    assert(c("FLAGGED_RECORDS") == 6)
    assert(c("MENTIONS_WRITTEN") == cases.size + 2)
  }

  private def blocks(family: String): Vector[Block] =
    MrFixture.lines(job(JobNames.Blocking), s"blocks/family=$family")
      .map(upickle.default.read[Block](_))

  private def mentionIdsOf(keys: String*): Set[String] =
    keys.flatMap(k => works(s"journals/oc/$k").authors.filter(_.rawName == "Orc Person"))
      .map(_.mentionId).toSet

  test("mention-orcid blocking groups every accepted form of one iD under the normalized iD") {
    val bs = blocks("mention-orcid").map(b => b.key -> b.members.map(_.ref.id).toSet).toMap
    assert(bs.keySet == Set(id1, idX))
    assert(bs(id1) == mentionIdsOf("Bare", "Https", "Http", "HttpsUpperHost", "Spaces", "Two"))
    assert(bs(idX) == mentionIdsOf("LowerX", "UpperX"))
  }

  private lazy val candidates: Vector[MatchCandidate] =
    MrFixture.lines(job(JobNames.MatchCandidates), "match-candidates")
      .map(l => WireCodec.decode[MatchCandidate](l).fold(e => fail(e.toString), identity))

  test("orcid.equal is 1 for the same iD, 0 for different iDs, and absent when a side has none") {
    val withId = Map(
      id1 -> mentionIdsOf("Bare", "Https", "Http", "HttpsUpperHost", "Spaces", "Two"),
      idX -> mentionIdsOf("LowerX", "UpperX")
    )
    def idOf(m: String) = withId.collectFirst { case (k, ms) if ms.contains(m) => k }
    val byName = candidates.filter(c =>
      c.blockingFamily == "mention-normalized-name" && c.blockingKey == "orc person"
    )
    // 14 "Orc Person" mentions: the 13 single-author records plus position 2 of Two.
    assert(byName.size == 14 * 13 / 2)
    byName.foreach { c =>
      val expected = (idOf(c.leftId), idOf(c.rightId)) match
        case (Some(a), Some(b)) => Some(if a == b then 1.0 else 0.0)
        case _ => None
      assert(c.features.get("orcid.equal") == expected, c)
    }
    val byOrcid = candidates.filter(_.blockingFamily == "mention-orcid")
    assert(byOrcid.size == 6 * 5 / 2 + 1)
    assert(byOrcid.forall(_.features.get("orcid.equal").contains(1.0)))
  }
