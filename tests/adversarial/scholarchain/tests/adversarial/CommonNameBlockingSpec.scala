package scholarchain.tests.adversarial

import java.nio.file.Path

import org.apache.hadoop.io.Text
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{MatchCandidate, SourceType, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.blocking.{Block, BlockingJob}
import scholarchain.hadoop.common.{BoundedGroup, JobNames, OversizeGroup, SettingKeys}
import scholarchain.hadoop.matching.MatchCandidateJob
import scholarchain.tests.support.{LocalMr, MrFixture}
import scholarchain.tests.support.MrFixture.{req, required}

/** Common names: many mentions of one name. Blocks above `blocking.max-block-size` are reported in
  * `oversize-blocks/` and never emitted; counters are exact; reducers keep at most cap + 1 values.
  */
class CommonNameBlockingSpec extends AnyFunSuite:
  LocalMr.init()

  private val nameFamilies = "mention-normalized-name,mention-surname-initial"

  private def blockingConf(root: Path, tag: String, inputs: Seq[Path], cap: Int, reducers: Int) =
    val c = MrFixture.conf(
      root,
      tag,
      MrFixture.settings(reducers = reducers, maxBlock = cap) +
        (SettingKeys.BlockingFamilies -> nameFamilies)
    )
    c.set(SettingKeys.input("curated-works"), inputs.map(_.toUri.toString).mkString(","))
    c

  private val tag = "common-names"

  /** 30 x "Wei Zhang" (above cap 10), 10 x "Li Na" (exactly the cap, one line duplicated), and 11 x
    * "Jun Wang" (cap + 1). Each work has one author.
    */
  private lazy val blockingRun =
    val root = MrFixture.tempDir("common-names")
    val wei = (1 to 30).map(i => MrFixture.dblpWork(s"wz$i", Some(2020), "Wei Zhang"))
    val li = (1 to 10).map(i => MrFixture.dblpWork(s"ln$i", Some(2020), "Li Na"))
    val jun = (1 to 11).map(i => MrFixture.dblpWork(s"jw$i", Some(2020), "Jun Wang"))
    val in =
      MrFixture.writeCurated(root.resolve("in"), SourceType.Dblp, wei ++ li ++ jun :+ li.head)
    val r = BlockingJob.run(blockingConf(root, tag, Seq(in), cap = 10, reducers = 3))
    (root, r)

  private def blockingDir = MrFixture.jobDir(blockingRun._1, tag, JobNames.Blocking)

  test("blocking: exact counters for blocks below, at, and above the cap") {
    val r = blockingRun._2
    assert(required(r) == req(52, 0, 0, duplicate = 2, oversizeBlock = 4))
    assert(r.counters("BLOCK_KEYS_EMITTED") == 104)
    assert(r.counters("OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED") == 30 + 30 + 11 + 11)
    assert(r.counters("BLOCKS_WRITTEN") == 2)
  }

  test("blocking: blocks above the cap are reported with their true size and never emitted") {
    val reports = MrFixture.lines(blockingDir, "oversize-blocks")
      .map(upickle.default.read[OversizeGroup](_))
    assert(reports.map(o => (o.family, o.key, o.valuesSeen, o.cap)).sortBy(_._2) == Vector(
      ("mention-normalized-name", "jun wang", 11L, 10),
      ("mention-surname-initial", "wang|j", 11L, 10),
      ("mention-normalized-name", "wei zhang", 30L, 10),
      ("mention-surname-initial", "zhang|w", 30L, 10)
    ))
    assert(reports.forall(o => o.sampledMemberSourceCounts.values.sum == o.cap + 1))
    val blocks = MrFixture.lines(blockingDir, "blocks").map(upickle.default.read[Block](_))
    assert(blocks.map(b => (b.key, b.size, b.members.size)).sortBy(_._1) ==
      Vector(("li na", 10, 10), ("na|l", 10, 10)))
    assert(!blocks.exists(b => Set("wei zhang", "zhang|w", "jun wang", "wang|j").contains(b.key)))
  }

  test(
    "match-candidates over the bounded blocks: k(k-1)/2 per block and nothing for common names"
  ) {
    val root = blockingRun._1
    val c = MrFixture.conf(root, tag, MrFixture.settings(maxBlock = 10))
    c.set(
      SettingKeys.input(MatchCandidateJob.InputKind),
      blockingDir.resolve("blocks").toUri.toString
    )
    val r = MatchCandidateJob.run(c)
    assert(required(r) == req(2, 90, 0))
    val cands =
      MrFixture.lines(MrFixture.jobDir(root, tag, JobNames.MatchCandidates), "match-candidates")
        .map(l => WireCodec.decode[MatchCandidate](l).fold(es => fail(es.mkString("; ")), identity))
    assert(cands.size == 90)
    assert(cands.map(_.blockingKey).toSet == Set("li na", "na|l"))
    assert(cands.forall(x => x.features("name.normalized.equal") == 1.0))
  }

  test("a reducer keeps at most cap + 1 distinct values of a 200 000-value key, counts exact") {
    val values = new java.util.ArrayList[Text]()
    (1 to 200000).foreach(i => values.add(new Text(f"member-$i%07d")))
    val g = BoundedGroup.collect(values, 10)
    assert(g.overflow)
    assert(g.valuesSeen == 200000L)
    assert(g.distinct.size == 11)
  }

  test(
    "the oversize report of a mixed-source block does not depend on input order or reducer count"
  ) {
    val root = MrFixture.tempDir("oversize-order")
    val dblp: Seq[WorkRecord] =
      (1 to 3).map(i => MrFixture.dblpWork(s"cw$i", Some(2021), "Chen Wei"))
    val s2: Seq[WorkRecord] = (1 to 3).map(i => MrFixture.s2Work(s"9$i", Some(2021), "Chen Wei"))
    val dIn = MrFixture.writeCurated(root.resolve("in-dblp"), SourceType.Dblp, dblp)
    val sIn = MrFixture.writeCurated(root.resolve("in-s2"), SourceType.SemanticScholar, s2)
    def reports(sub: String, inputs: Seq[Path], reducers: Int) =
      val r = root.resolve(sub)
      BlockingJob.run(blockingConf(r, "oversize-order", inputs, cap = 2, reducers = reducers))
      MrFixture.lines(
        MrFixture.jobDir(r, "oversize-order", JobNames.Blocking),
        "oversize-blocks"
      ).sorted
    val a = reports("a", Seq(dIn, sIn), 1)
    val b = reports("b", Seq(sIn, dIn), 1)
    val c = reports("c", Seq(sIn, dIn), 3)
    assert(a.size == 2)
    assert(a == b, s"input order changed the oversize report:\n$a\n$b")
    assert(a == c, s"reducer count changed the oversize report:\n$a\n$c")
  }
