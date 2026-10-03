package scholarchain.hadoop.common

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.io.Text
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType

/** Phase 4 repair-02 (D2 and D9). */
class BoundedGroupSpec extends AnyFunSuite:
  private def group(values: Seq[String], cap: Int): BoundedGroup =
    BoundedGroup.collect(values.map(new Text(_)).asJava, cap)

  test("the kept sample of an oversize group does not depend on arrival order") {
    val values = Vector("d1", "d2", "d3", "s1", "s2", "s3", "d1", "s2")
    val expected = BoundedGroup(Vector("d1", "d2", "d3"), 8L, overflow = true)
    values.permutations.foreach(p => assert(group(p, 2) == expected, p))
  }

  test("a group of exactly cap distinct values is complete; duplicates are counted") {
    assert(group(Vector("b", "a", "b", "a"), 2) == BoundedGroup(Vector("a", "b"), 4L, false))
    assert(group(Vector("c", "b", "a"), 2) == BoundedGroup(Vector("a", "b", "c"), 3L, true))
    assert(group(Vector("only"), 1) == BoundedGroup(Vector("only"), 1L, false))
  }

  test("the oversize report counts the sources of the order-independent sample") {
    // 3 DBLP + 3 S2 mentions of one name, cap 2: before the fix the counts followed arrival order.
    val members = (1 to 3).map(i => s"""{"source":"dblp","id":"d$i"}""") ++
      (1 to 3).map(i => s"""{"source":"semantic_scholar","id":"s$i"}""")
    val reports = Vector(members, members.reverse).map { vs =>
      val g = group(vs, 2)
      val sources = g.distinct.map(v => ujson.read(v)("source").str)
      OversizeGroup.of("blocking", "f", "k", "run", 2, g.valuesSeen, sources)
    }
    assert(reports.distinct.size == 1)
    assert(reports.head.sampledMemberSourceCounts == Map("dblp" -> 3))
    assert(reports.head.reportSchemaVersion == "hadoop-oversize-group-v2")
  }

  private def problem(d: Disposition, r: ReasonCode) =
    RejectRecord("j", d, r, "m", SourceType.Dblp, "s", "run", None, Some("id"), "raw")

  test("a flag on an accepted record is never counted as a schema failure") {
    import Disposition.*
    assert(Emit.categoryCounter(problem(FLAGGED, ReasonCode.MALFORMED_IDENTIFIER_DROPPED)).isEmpty)
    assert(Emit.categoryCounter(problem(FLAGGED, ReasonCode.IDENTIFIER_CONFLICT)) ==
      Some(Counter.CONFLICT_RECORDS))
    assert(Emit.categoryCounter(problem(REJECTED, ReasonCode.MALFORMED_FIELD)) ==
      Some(Counter.SCHEMA_FAILURE_RECORDS))
    assert(Emit.categoryCounter(problem(REJECTED, ReasonCode.INVALID_ENCODING)) ==
      Some(Counter.SCHEMA_FAILURE_RECORDS))
    assert(Emit.categoryCounter(problem(REJECTED, ReasonCode.MISSING_KEY)) ==
      Some(Counter.MISSING_KEY_RECORDS))
    assert(Emit.categoryCounter(problem(REJECTED, ReasonCode.UNSUPPORTED_RECORD_TYPE)) ==
      Some(Counter.UNSUPPORTED_RECORDS))
  }
