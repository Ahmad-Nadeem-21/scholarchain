package scholarchain.hadoop.common

import scala.collection.mutable

import org.apache.hadoop.io.Text

import upickle.default.ReadWriter

import scholarchain.core.model.SourceType

/** The values of one reduce key, collected with a hard memory bound.
  *
  * @param distinct
  *   distinct values in sorted order; all of them when `overflow` is false, otherwise the `cap + 1`
  *   smallest in that order
  * @param valuesSeen
  *   every value read for the key, duplicates included
  * @param overflow
  *   more than `cap` distinct values were seen; the group is oversize
  */
final case class BoundedGroup(distinct: Vector[String], valuesSeen: Long, overflow: Boolean)

object BoundedGroup:
  /** Reads every value (so counts are exact) but keeps at most `cap + 1` distinct values: the
    * smallest ones in string order. Which values are kept depends only on the set of values, never
    * on the order the shuffle delivers them in or on the reducer count (Phase 4 repair-02; before,
    * the first `cap + 1` in arrival order were kept, which made the oversize sample depend on input
    * order).
    */
  def collect(values: java.lang.Iterable[Text], cap: Int): BoundedGroup =
    val keep = cap.toLong + 1
    val kept = mutable.TreeSet.empty[String]
    var seen = 0L
    val it = values.iterator()
    while it.hasNext do
      val v = it.next().toString
      seen += 1
      if kept.size < keep then kept += v
      else if v < kept.last && !kept.contains(v) then
        kept -= kept.last
        kept += v
    BoundedGroup(kept.toVector, seen, kept.size.toLong > cap)

/** A reference to a work or an author mention inside a group (identifier group or block). */
final case class MemberRef(
    memberType: String,
    id: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    snapshot: String,
    position: Option[Int],
    label: String
) derives ReadWriter

/** Report for a group larger than its configured cap. Members are not listed (that is the point of
  * the cap); the size and the per-source count of a deterministic sample are: the `cap + 1`
  * distinct members whose serialized form sorts first. Format owned by hadoop-engineer
  * (`hadoop-oversize-group-v2`; v2 in Phase 4 repair-02 because the sample changed from "first in
  * arrival order" to this order-independent rule).
  */
final case class OversizeGroup(
    reportSchemaVersion: String,
    job: String,
    family: String,
    key: String,
    runId: String,
    cap: Int,
    valuesSeen: Long,
    sampledMemberSourceCounts: Map[String, Int]
) derives ReadWriter

object OversizeGroup:
  val SchemaVersion = "hadoop-oversize-group-v2"

  /** @param sampledSources
    *   source dataset wire names of the sampled members (see BoundedGroup.collect)
    */
  def of(
      job: String,
      family: String,
      key: String,
      runId: String,
      cap: Int,
      valuesSeen: Long,
      sampledSources: Vector[String]
  ): OversizeGroup =
    val counts = scala.collection.immutable.TreeMap.from(
      sampledSources.groupBy(identity).view.mapValues(_.size)
    )
    OversizeGroup(SchemaVersion, job, family, key, runId, cap, valuesSeen, counts)
