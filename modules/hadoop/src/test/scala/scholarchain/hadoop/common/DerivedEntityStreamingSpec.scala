package scholarchain.hadoop.common

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.Venue
import scholarchain.hadoop.dblp.DblpExtractJob
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 4 repair-05, finding #2: EntityReducer streams the values of derived-entity keys (venue,
  * institution, topic), holding only their distinct contents and a count. The conflict and flag
  * semantics and the bytes written do not change and do not depend on value order.
  */
class DerivedEntityStreamingSpec extends AnyFunSuite:
  LocalHadoop.init()

  /** An Iterable whose iterator may be taken once: a second pass (materialising) fails. */
  private final class OnePass(n: Long, value: Long => String) extends Iterable[String]:
    private var used = false
    def iterator: Iterator[String] =
      assert(!used, "values were iterated twice")
      used = true
      Iterator.iterate(0L)(_ + 1).takeWhile(_ < n).map(value)

  test("DistinctCount reads a million values in one pass and keeps only the distinct ones") {
    val n = 1000000L
    val same = "{\"v\":\"Hot J.\"}"
    def v(i: Long) = if i % 250000 == 7 then s"{\"v\":\"Hot J ${i % 3}\"}" else same
    val fwd = DistinctCount.of(new OnePass(n, v).iterator)
    val rev = DistinctCount.of(new OnePass(n, i => v(n - 1 - i)).iterator)
    assert(fwd.count == n)
    assert(fwd.distinct == Vector(
      same,
      "{\"v\":\"Hot J 0\"}",
      "{\"v\":\"Hot J 1\"}",
      "{\"v\":\"Hot J 2\"}"
    ).sorted)
    assert(fwd == rev)
  }

  test("DistinctCount of identical values is one value and the full count") {
    assert(DistinctCount.of(Iterator.fill(100000)("x")) == DistinctCount(Vector("x"), 100000L))
  }

  private def hotXml(order: Vector[Int]): String =
    val recs = order.map { i =>
      val journal = if i % 1000 == 0 then "Hot J" else "Hot J."
      s"""<article key="journals/hot/P$i"><author>A B</author><title>T$i.</title><journal>$journal</journal></article>"""
    }
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + recs.mkString("\n") + "\n</dblp>\n"

  private def run(tag: String, order: Vector[Int]): (JobResult, Path) =
    val root = PipelineFixture.tempDir(tag)
    val xml = root.resolve("in/hot.xml")
    Files.createDirectories(xml.getParent)
    Files.writeString(xml, hotXml(order), UTF_8)
    val conf = PipelineFixture.sampleConf(root)
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, root.resolve(JobSupport.runSegment(conf.get(SettingKeys.RunIdKey))))

  test("3000 works on one hot venue key: one venue, one conflict flag, same bytes in any order") {
    val ids = (1 to 3000).toVector
    val (a, dirA) = run("hot-venue-a", ids)
    val (b, dirB) = run("hot-venue-b", ids.reverse)
    assert(a.counters("ACCEPTED_RECORDS") == 3000)
    assert(a.counters("DERIVED_ENTITIES_WRITTEN") == 1)
    assert(a.counters("DERIVED_ENTITY_DUPLICATES_MERGED") == 2999)
    assert(a.counters("CONFLICT_RECORDS") == 1 && a.counters("FLAGGED_RECORDS") == 1)
    assert(a.counters == b.counters)
    val venues = PipelineFixture.lines(dirA.resolve(JobNames.DblpExtract), "venues")
      .map(upickle.default.read[Venue](_))
    // The smallest JSON in sorted order is kept ("Hot J" sorts before "Hot J.").
    assert(venues.map(v => (v.venueId, v.name)) == Vector(("dblp-venue:journals/hot", "Hot J")))
    val flags = PipelineFixture.lines(dirA.resolve(JobNames.DblpExtract), "flags")
      .map(RejectRecord.decode)
    assert(flags.map(f => (f.reasonCode, f.sourceRecordId)) ==
      Vector((ReasonCode.DERIVED_ENTITY_CONFLICT, Some("dblp-venue:journals/hot"))))
    assert(ujson.read(flags.head.raw).arr.size == 2)
    for sub <- Vector("venues", "flags") do
      val fa = PipelineFixture.files(dirA.resolve(JobNames.DblpExtract).resolve(sub))
      val fb = PipelineFixture.files(dirB.resolve(JobNames.DblpExtract).resolve(sub))
      assert(fa.keySet == fb.keySet)
      fa.foreach((k, v) => assert(java.util.Arrays.equals(v, fb(k)), s"$sub/$k"))
  }
