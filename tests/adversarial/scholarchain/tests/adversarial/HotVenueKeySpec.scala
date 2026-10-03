package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

import scala.util.Random

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.Venue
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{EntityReducer, JobNames, ReasonCode, RejectRecord, SettingKeys}
import scholarchain.hadoop.dblp.{DblpExtractJob, DblpExtractMapper}
import scholarchain.tests.support.{LocalMr, MrFixture, TaskHarness}

/** Phase 4 repair-05, hadoop #2: derived entities are streamed through DistinctCount. A hot venue
  * key (every `journals/corr/...` record emits `dblp-venue:journals/corr`) with 400 values and four
  * conflicting display names must give the same venue line, the same DERIVED_ENTITY_CONFLICT flag,
  * and the same merged counts for every record order, value order, and reducer count.
  */
class HotVenueKeySpec extends AnyFunSuite:
  LocalMr.init()

  private val N = 400
  private val VenueId = "dblp-venue:journals/corr"
  // Conflicting display names: 392 x "CoRR", 5 x "Computing Research Repository", 2 x "corr",
  // 1 x "CORR". Sorted distinct versions are what the flag lists.
  private def journal(i: Int): String =
    if i % 80 == 7 then "Computing Research Repository"
    else if i == 13 || i == 211 then "corr"
    else if i == 399 then "CORR"
    else "CoRR"

  private def record(i: Int) =
    s"""<article key="journals/corr/abs-$i"><author>Hot Author$i</author><title>Hot $i.</title><year>2020</year><journal>${journal(
        i
      )}</journal></article>"""

  private def file(root: Path, seed: Int): Path =
    val order = if seed == 0 then (1 to N).toVector else new Random(seed).shuffle((1 to N).toVector)
    MrFixture.write(
      root.resolve(s"in-$seed/dblp.xml"),
      "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + order.map(record).mkString("\n") +
        "\n</dblp>\n"
    )

  private final case class Outcome(
      venues: Vector[String],
      conflictFlags: Vector[String],
      written: Long,
      merged: Long,
      conflicts: Long,
      flagged: Long
  )

  private def outcome(root: Path, tag: String, reducers: Int, seed: Int): Outcome =
    val c = MrFixture.conf(root, tag, MrFixture.settings(reducers = reducers))
    c.set(SettingKeys.input(DblpExtractJob.InputKind), file(root, seed).toUri.toString)
    val r = DblpExtractJob.run(c)
    val dir = MrFixture.jobDir(root, tag, JobNames.DblpExtract)
    Outcome(
      MrFixture.lines(dir, "venues").sorted,
      MrFixture.lines(dir, "flags").filter(
        RejectRecord.decode(_).reasonCode == ReasonCode.DERIVED_ENTITY_CONFLICT
      ).sorted,
      r.counters("DERIVED_ENTITIES_WRITTEN"),
      r.counters("DERIVED_ENTITY_DUPLICATES_MERGED"),
      r.counters("CONFLICT_RECORDS"),
      r.counters("FLAGGED_RECORDS")
    )

  private lazy val runs: Vector[((Int, Int), Outcome)] =
    Vector((0, 1), (0, 3), (17, 1), (17, 2), (99, 5), (99, 3)).map { (seed, reducers) =>
      val root = MrFixture.tempDir(s"hot-venue-$seed-$reducers")
      // One tag (one run ID) for every run: the run ID is part of every record.
      (seed, reducers) -> outcome(root, "hot-venue", reducers, seed)
    }

  test("one venue line, one conflict flag, and exact merged counts for the hot key") {
    val o = runs.head._2
    assert(o.venues.size == 1)
    val v = WireCodec.decode[Venue](o.venues.head).fold(e => fail(e.toString), identity)
    assert(v.venueId == VenueId)
    assert(o.written == 1L)
    assert(o.merged == (N - 1).toLong)
    assert(o.conflicts == 1L)
    assert(o.flagged == 1L)
    assert(o.conflictFlags.size == 1)
    val flag = RejectRecord.decode(o.conflictFlags.head)
    assert(flag.sourceRecordId.contains(VenueId))
    val versions = ujson.read(flag.raw).arr.map(_("name").str).toVector
    assert(versions.sorted == Vector(
      "CORR",
      "CoRR",
      "Computing Research Repository",
      "corr"
    ).sorted)
    // The kept venue is the first version in sorted JSON order, and it is one of the versions.
    val distinctJson = ujson.read(flag.raw).arr.map(ujson.write(_)).toVector
    assert(distinctJson == distinctJson.sorted)
    assert(ujson.read(o.venues.head) == ujson.read(distinctJson.head))
  }

  test("record order and reducer count (1, 2, 3, 5) never change the venue, flag, or counts") {
    val base = runs.head._2
    val differing = runs.tail.collect { case (k, o) if o != base => s"$k: $o" }
    assert(differing.isEmpty, differing.mkString("\n"))
  }

  test("EntityReducer gives the same bytes for 50 permutations of the hot key's 400 values") {
    val root = MrFixture.tempDir("hot-venue-perm")
    val c = MrFixture.conf(root, "hot-venue-perm", MrFixture.settings())
    val f = file(root, 0)
    val mc = TaskHarness.jobConf(c, JobNames.DblpExtract, root.resolve("job"))
    val mapped = TaskHarness.map(
      new DblpExtractMapper,
      mc,
      f,
      TaskHarness.dblpRecords(f, MrFixture.elements.split(",").toSet, 65536)
    )
    val hot = mapped.grouped.filter(_._1 == s"venue\t$VenueId")
    assert(hot.size == 1 && hot.head._2.size == N && hot.head._2.distinct.size == 4)
    val outs = (0 until 50).map { s =>
      val g = hot.map((k, vs) => k -> (if s == 0 then vs else new Random(s).shuffle(vs)))
      TaskHarness.reduce(new EntityReducer, mc, g, root.resolve(s"r$s"))
    }
    val bad = outs.zipWithIndex.tail.collect {
      case (o, i) if !outs.head.sameAs(o) => s"$i: ${outs.head.describeDiff(o)}"
    }
    assert(bad.isEmpty, bad.mkString("\n"))
    assert(outs.head.counters("DERIVED_ENTITY_DUPLICATES_MERGED") == (N - 1).toLong)
    assert(new String(outs.head.files.find(_._1.startsWith("venues/")).get._2, UTF_8)
      .split("\n").count(_.nonEmpty) == 1)
  }
