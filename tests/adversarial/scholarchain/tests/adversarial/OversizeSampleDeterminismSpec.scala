package scholarchain.tests.adversarial

import java.nio.file.Path

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.io.Text
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.WorkRecord
import scholarchain.hadoop.blocking.BlockingJob
import scholarchain.hadoop.common.{BoundedGroup, JobNames, OversizeGroup, SettingKeys}
import scholarchain.tests.support.{LocalMr, MrFixture}

/** The repair-02 oversize sample (`hadoop-oversize-group-v2`): BoundedGroup keeps the cap + 1
  * smallest distinct values, so the sample and its per-source counts must not depend on input
  * order, duplicates, or the reducer count.
  */
class OversizeSampleDeterminismSpec extends AnyFunSuite:
  LocalMr.init()

  private def collect(values: Seq[String], cap: Int): BoundedGroup =
    BoundedGroup.collect(values.map(new Text(_)).asJava, cap)

  test("every permutation of a group with duplicates gives the same bounded sample for every cap") {
    val values = Vector("m", "c", "x", "c", "a", "m", "b")
    val distinct = values.distinct.sorted
    (0 to 7).foreach { cap =>
      val expected = BoundedGroup(distinct.take(cap + 1), values.size.toLong, distinct.size > cap)
      values.permutations.foreach(p => assert(collect(p, cap) == expected, s"cap $cap order $p"))
    }
  }

  test("ties: identical values count in valuesSeen but occupy one sample slot") {
    val values = Vector.fill(50)("same") ++ Vector("zeta", "alpha")
    assert(collect(values, 1) == BoundedGroup(Vector("alpha", "same"), 52L, true))
    assert(collect(values.reverse, 1) == BoundedGroup(Vector("alpha", "same"), 52L, true))
    assert(collect(values, 2) == BoundedGroup(Vector("alpha", "same", "zeta"), 52L, true))
    assert(collect(values, 3) == BoundedGroup(Vector("alpha", "same", "zeta"), 52L, false))
  }

  test("the sample uses string order, so values differing only in a late character are stable") {
    val rnd = new scala.util.Random(20261002L)
    val values =
      (1 to 400).map(i => f"""{"id":"m$i%04d","src":"${if i % 3 == 0 then "s2" else "dblp"}"}""")
    val expected = values.sorted.take(11).toVector
    (1 to 30).foreach { _ =>
      val g = collect(rnd.shuffle(values ++ values.take(37)), 10)
      assert(g.distinct == expected && g.valuesSeen == 437L && g.overflow)
    }
  }

  test("cap 0 keeps exactly one value, the smallest, in every order") {
    val values = Vector("q", "b", "z", "b")
    values.permutations.foreach(p => assert(collect(p, 0) == BoundedGroup(Vector("b"), 4L, true)))
  }

  // ------------------------------------------------------------------ through the blocking job

  /** 40 DBLP and 23 S2 works whose single author has the same name: one oversize block per
    * name-based family at cap 5.
    */
  private val allWorks: Vector[WorkRecord] =
    (1 to 40).map(i =>
      MrFixture.dblpWork(f"ov$i%02d", Some(2000 + i % 7), "Common Name")
    ).toVector ++
      (1 to 23).map(i => MrFixture.s2Work(s"9$i", Some(2001), "Common Name")).toVector

  private def runBlocking(
      tag: String,
      reducers: Int,
      chunks: Vector[Vector[WorkRecord]],
      root: Path
  ) =
    val in = root.resolve("in")
    chunks.zipWithIndex.foreach { (ws, i) =>
      val bySource = ws.groupBy(_.source)
      bySource.foreach((ds, part) => MrFixture.writeCurated(in, ds, part, f"part-r-$i%05d"))
    }
    val c = MrFixture.conf(root, tag, MrFixture.settings(reducers = reducers, maxBlock = 5))
    c.set(SettingKeys.input("curated-works"), in.toUri.toString)
    val r = BlockingJob.run(c)
    val dir = MrFixture.jobDir(root, tag, JobNames.Blocking)
    val reports = MrFixture.lines(dir, "oversize-blocks")
      .map(upickle.default.read[OversizeGroup](_))
      .sortBy(g => (g.family, g.key))
    (r, reports)

  test("oversize-block reports are identical across input orders and 1, 2, 3, 5, 8 reducers") {
    val rnd = new scala.util.Random(7L)
    val runs = Vector(1, 2, 3, 5, 8).map { n =>
      val shuffled = rnd.shuffle(allWorks)
      val chunks = shuffled.grouped(math.max(1, shuffled.size / (n + 1))).toVector
      val root = MrFixture.tempDir(s"oversize-r$n")
      runBlocking("oversize-det", n, chunks, root)
    }
    val (r0, reports0) = runs.head
    assert(reports0.map(g => (g.family, g.key, g.valuesSeen)) == Vector(
      ("mention-normalized-name", "common name", 63L),
      ("mention-surname-initial", "name|c", 63L)
    ))
    reports0.foreach { g =>
      assert(g.reportSchemaVersion == "hadoop-oversize-group-v2" && g.cap == 5)
      assert(g.sampledMemberSourceCounts.values.sum == 6)
    }
    assert(r0.counters("OVERSIZE_BLOCKS") == 2)
    runs.zipWithIndex.tail.foreach { case ((r, reports), i) =>
      assert(reports == reports0, s"run $i")
      assert(r.counters("OVERSIZE_BLOCKS") == r0.counters("OVERSIZE_BLOCKS"), s"run $i")
      assert(
        r.counters("OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED") ==
          r0.counters("OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED"),
        s"run $i"
      )
    }
  }
