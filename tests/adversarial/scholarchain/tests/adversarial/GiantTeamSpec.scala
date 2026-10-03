package scholarchain.tests.adversarial

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, MentionId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{CoauthorPairCandidate, PublicationMentionTeam, SourceType}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.HadoopPipeline
import scholarchain.hadoop.common.{JobNames, SettingKeys}
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.teams.{OversizeTeam, PairExpansion, TeamPairJob}
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Giant author teams: n(n-1)/2 expansion, the oversize threshold, positions versus mention IDs,
  * and repeated authors.
  */
class GiantTeamSpec extends AnyFunSuite:
  LocalMr.init()

  private def names(n: Int) = (1 to n).map(i => s"Author$i Surname$i")

  private def expandOk(n: Int, max: Int): Vector[CoauthorPairCandidate] =
    val w = MrFixture.dblpWork(s"team$n", Some(2020), names(n)*)
    PairExpansion.expand(w, MrFixture.ctxRun, max).fold(o => fail(s"oversize: $o"), identity)

  test("hand-checkable pair counts n(n-1)/2 for n = 0..12 at the boundary max = n") {
    (0 to 12).foreach { n =>
      val pairs = expandOk(n, math.max(n, 2))
      assert(pairs.size == n * (n - 1) / 2, s"n = $n")
      val positions =
        pairs.map(p => (p.positionA min p.positionB, p.positionA max p.positionB)).toSet
      assert(positions == (for i <- 1 to n; j <- i + 1 to n yield (i, j)).toSet, s"n = $n")
    }
  }

  test("every pair's positions derive its mention IDs and the pair is canonically ordered") {
    val w = MrFixture.dblpWork("pos", Some(2019), names(25)*)
    val pairs = PairExpansion.expand(w, MrFixture.ctxRun, 25).toOption.get
    assert(pairs.size == 300)
    pairs.foreach { p =>
      assert(MentionId.of(w.workId, p.positionA) == Right(p.mentionA))
      assert(MentionId.of(w.workId, p.positionB) == Right(p.mentionB))
      assert(CanonicalOrder.compare(p.mentionA, p.mentionB) < 0)
      assert(p.teamSize == 25 && p.workId == w.workId && p.year.contains(2019))
      assert(WireCodec.decode[CoauthorPairCandidate](WireCodec.encode(p)) == Right(p))
    }
    assert(pairs.map(p => (p.mentionA, p.mentionB)).distinct.size == 300)
  }

  test(
    "a team of max + 1 is oversize: reported with its pair count and every mention, not expanded"
  ) {
    val n = 101
    val w = MrFixture.dblpWork("over", Some(2020), names(n)*)
    PairExpansion.expand(w, MrFixture.ctxRun, 100) match
      case Right(ps) => fail(s"expanded ${ps.size} pairs above the threshold")
      case Left(o) =>
        assert(o.teamSize == n && o.maxTeamSize == 100 && o.pairsNotExpanded == 5050L)
        assert(o.mentionIds == w.authors.map(_.mentionId))
    assert(PairExpansion.expand(w, MrFixture.ctxRun, 101).map(_.size) == Right(5050))
    val team = PairExpansion.team(w, MrFixture.ctxRun).get
    assert(team.teamSize == n && team.mentionIds.size == n)
  }

  test("pair count arithmetic does not overflow for very large teams") {
    assert(PairExpansion.pairCount(100000) == 4999950000L)
    assert(PairExpansion.pairCount(Int.MaxValue) == Int.MaxValue.toLong * (Int.MaxValue - 1) / 2)
  }

  test(
    "the same DBLP author twice yields one flagged pair; homonym suffixes are not the same author"
  ) {
    val w = MrFixture.work(
      SourceType.Dblp,
      "dblp:adv/Repeat",
      "adv/Repeat",
      "Repeat",
      Some(2020),
      Vector(
        "Bexley Tamarind" -> Some("Bexley Tamarind"),
        "Pell Ruskin 0001" -> Some("Pell Ruskin 0001"),
        "Bexley Tamarind" -> Some("Bexley Tamarind"),
        "Pell Ruskin 0002" -> Some("Pell Ruskin 0002"),
        "Bexley Tamarind" -> Some("Bexley Tamarind")
      )
    )
    val pairs = PairExpansion.expand(w, MrFixture.ctxRun, 10).toOption.get
    assert(pairs.size == 10)
    val flagged = pairs.filter(_.sameSourceAuthor)
      .map(p => (p.positionA min p.positionB, p.positionA max p.positionB)).toSet
    assert(flagged == Set((1, 3), (1, 5), (3, 5)))
  }

  test("a mention with no source author ID is never flagged as the same source author") {
    val w = MrFixture.s2Work("777", Some(2020), "Same Name", "Same Name")
    val pairs = PairExpansion.expand(w, MrFixture.ctxRun, 10).toOption.get
    assert(pairs.map(_.sameSourceAuthor) == Vector(false))
  }

  // ------------------------------------------------------------------ through MapReduce

  test(
    "team-pairs MR: 200 authors at max 200 expand to 19 900 pairs; 201 is oversize with a team"
  ) {
    val root = MrFixture.tempDir("giant-mr")
    val at = MrFixture.dblpWork("at200", Some(2020), names(200)*)
    val over = MrFixture.dblpWork("over201", Some(2020), names(201)*)
    val dup = MrFixture.dblpWork("dupauthor", None, "X Y", "Z W", "X Y")
    val in = MrFixture.writeCurated(root.resolve("in"), SourceType.Dblp, Seq(at, over, dup))
    val c = MrFixture.conf(root, "giant-mr", MrFixture.settings(maxTeam = 200, reducers = 3))
    c.set(SettingKeys.input(TeamPairJob.InputKind), in.toUri.toString)
    val r = TeamPairJob.run(c)
    assert(required(r) == req(3, 19900 + 3, 0, pairs = 19900 + 3, oversizeTeam = 1))
    assert(r.counters("PAIRS_WRITTEN") == 19903)
    assert(r.counters("PAIRS_SAME_SOURCE_AUTHOR") == 1)
    assert(r.counters("OVERSIZE_TEAM_PAIRS_NOT_EXPANDED") == 201L * 200 / 2)
    assert(r.counters("TEAMS_WRITTEN") == 3)
    val dir = MrFixture.jobDir(root, "giant-mr", JobNames.TeamPairs)
    val pairs = MrFixture.lines(dir, "pairs")
      .map(l => WireCodec.decode[CoauthorPairCandidate](l).fold(es => fail(es.mkString), identity))
    assert(pairs.groupBy(_.workId).view.mapValues(_.size).toMap ==
      Map(at.workId -> 19900, dup.workId -> 3))
    assert(pairs.filter(_.sameSourceAuthor).map(p =>
      (p.workId, p.positionA min p.positionB, p.positionA max p.positionB)
    ) == Vector((dup.workId, 1, 3)))
    val teams = MrFixture.lines(dir, "teams")
      .map(l => WireCodec.decode[PublicationMentionTeam](l).fold(es => fail(es.mkString), identity))
    assert(teams.map(t => t.workId -> t.teamSize).toMap ==
      Map(at.workId -> 200, over.workId -> 201, dup.workId -> 3))
    val reports = MrFixture.lines(dir, "oversize-teams").map(upickle.default.read[OversizeTeam](_))
    assert(reports.map(o => (o.workId, o.teamSize, o.pairsNotExpanded)) ==
      Vector((over.workId, 201, 20100L)))
  }

  test("a 1000-author DBLP record flows from XML to an oversize team report") {
    val root = MrFixture.tempDir("giant-xml")
    val authors = (1 to 1000).map(i => s"<author>Mëmber$i Ñame$i</author>").mkString
    val xml = MrFixture.write(
      root.resolve("giant.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" +
        s"""<article key="journals/x/Giant">$authors<title>Big Science.</title><year>2022</year></article>
           |<article key="journals/x/Small"><author>A B</author><author>C D</author><title>Small.</title><year>2022</year></article>
           |</dblp>
           |""".stripMargin
    )
    val tag = "giant-xml"
    val c = MrFixture.conf(root, tag, MrFixture.settings(maxTeam = 999))
    c.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    val results = HadoopPipeline.run(c, Vector(JobNames.DblpExtract, JobNames.TeamPairs))
    val ex = results.find(_.jobName == JobNames.DblpExtract).get
    assert(required(ex) == req(2, 2, 0))
    assert(ex.counters("MENTIONS_WRITTEN") == 1002)
    val tp = results.find(_.jobName == JobNames.TeamPairs).get
    assert(required(tp) == req(2, 1, 0, pairs = 1, oversizeTeam = 1))
    assert(tp.counters("OVERSIZE_TEAM_PAIRS_NOT_EXPANDED") == 499500L)
    val dir: Path = MrFixture.jobDir(root, tag, JobNames.TeamPairs)
    val report = MrFixture.lines(dir, "oversize-teams").map(upickle.default.read[OversizeTeam](_))
    assert(report.map(o => (o.sourceRecordId, o.teamSize, o.mentionIds.size)) ==
      Vector(("journals/x/Giant", 1000, 1000)))
  }
