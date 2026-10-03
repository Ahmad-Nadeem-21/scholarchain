package scholarchain.hadoop.common

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.io.{NullWritable, Text}
import org.apache.hadoop.mapreduce.{Reducer, TaskInputOutputContext}

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{SourceAuthorProfile, SourceType, WorkRecord}

/** Map-side emission helpers shared by the ingestion jobs. */
object Emit:
  type Ctx = TaskInputOutputContext[?, ?, Text, Text]

  def work(ctx: Ctx, w: WorkRecord): Unit =
    ctx.write(Keys.of("work", w.workId), new Text(WireCodec.encode(w)))

  def profile(ctx: Ctx, p: SourceAuthorProfile): Unit =
    ctx.write(Keys.of("profile", p.profileKey), new Text(WireCodec.encode(p)))

  /** A derived entity (venue, institution, topic) keyed by its ID. */
  def derived(ctx: Ctx, kind: String, id: String, json: String): Unit =
    ctx.write(Keys.of(kind, id), new Text(json))

  /** Routes a reject or flag through the shuffle so that it is written by a reducer in a
    * deterministic order, and counts it by category. `ordinal` separates several flags raised for
    * one input record.
    */
  def problem(ctx: Ctx, r: RejectRecord, ordinal: Int): Unit =
    val kind = if r.disposition == Disposition.REJECTED then "reject" else "flag"
    ctx.write(
      Keys.of(
        kind,
        r.sourceDataset.wire,
        r.inputFile.getOrElse(""),
        Keys.offset(r.inputOffset.getOrElse(0L)),
        r.reasonCode.toString,
        r.sourceRecordId.getOrElse(""),
        ordinal.toString
      ),
      new Text(RejectRecord.encode(r))
    )
    categoryCounter(r).foreach(Counters.inc(ctx, _))

  /** The category counter of a reject or flag. Conflicts count as CONFLICT_RECORDS whether the
    * record was rejected or flagged. Every other category describes why a record was NOT accepted,
    * so it applies to rejects only: a flag on an accepted record (for example
    * MALFORMED_IDENTIFIER_DROPPED) counts only in FLAGGED_RECORDS, never as a schema failure, so
    * the schema-failure and missing-key counters count rejected records only (Phase 4 repair-02).
    */
  def categoryCounter(r: RejectRecord): Option[Counter] =
    r.reasonCode match
      case ReasonCode.IDENTIFIER_CONFLICT | ReasonCode.IDENTIFIER_COLLISION_WITHIN_SOURCE |
          ReasonCode.CONFLICTING_DUPLICATE | ReasonCode.DERIVED_ENTITY_CONFLICT =>
        Some(Counter.CONFLICT_RECORDS)
      case _ if r.disposition == Disposition.FLAGGED => None
      case ReasonCode.MISSING_KEY => Some(Counter.MISSING_KEY_RECORDS)
      case ReasonCode.UNSUPPORTED_RECORD_TYPE => Some(Counter.UNSUPPORTED_RECORDS)
      case _ => Some(Counter.SCHEMA_FAILURE_RECORDS)

/** Writes rejects and flags (shared by every reducer). */
object ProblemWriter:
  def write(out: JsonOutputs, ctx: TaskInputOutputContext[?, ?, ?, ?], json: String): Unit =
    val r = RejectRecord.decode(json)
    val dir = if r.disposition == Disposition.REJECTED then "rejects" else "flags"
    out.write(OutputDirs.of(dir, r.sourceDataset, r.snapshot), json)
    Counters.inc(
      ctx,
      if r.disposition == Disposition.REJECTED then Counter.REJECTED_RECORDS
      else Counter.FLAGGED_RECORDS
    )

  /** Writes every reject or flag routed to one shuffle key, in sorted order. Identical values are
    * NOT merged (Phase 4 repair-03, D12): each was counted in its category at map time, so each
    * gets its own line and the counters reconcile with the lines. Distinct inputs never share a key
    * (the locator is unique per input file, see InputRoot); identical lines can only come from an
    * input path that was listed twice, and then both reads are accounted for.
    */
  def writeAll(
      out: JsonOutputs,
      ctx: TaskInputOutputContext[?, ?, ?, ?],
      values: Seq[String]
  ): Unit =
    values.sorted.foreach(write(out, ctx, _))

/** Duplicate and conflict rule shared by every reducer that writes keyed core records (works,
  * profiles, teams, pairs, match candidates).
  *
  * Identical copies under one key are written once and counted as DUPLICATE_RECORDS. Different
  * contents under one key are a conflict: CONFLICT_RECORDS is incremented once for the key and
  * every version goes to `rejects/` with CONFLICTING_DUPLICATE; none is accepted. `distinct` must
  * be sorted, so the output does not depend on shuffle order.
  */
object KeyedRecords:
  /** What a reducer needs to know about one record version to place it. */
  final case class Placement(dataset: SourceType, snapshot: String, sourceRecordId: String)

  def write(
      out: JsonOutputs,
      ctx: TaskInputOutputContext[?, ?, ?, ?],
      jobName: String,
      runId: String,
      what: String,
      key: String,
      all: Vector[String],
      distinct: Vector[String],
      place: String => Placement,
      accept: String => Unit
  ): Unit =
    Counters.inc(ctx, Counter.DUPLICATE_RECORDS, (all.size - distinct.size).toLong)
    if distinct.size == 1 then accept(distinct.head)
    else
      Counters.inc(ctx, Counter.CONFLICT_RECORDS)
      distinct.foreach { json =>
        val p = place(json)
        val r = RejectRecord(
          jobName,
          Disposition.REJECTED,
          ReasonCode.CONFLICTING_DUPLICATE,
          s"$what $key occurs with ${distinct.size} different contents; none accepted",
          p.dataset,
          p.snapshot,
          runId,
          None,
          Some(p.sourceRecordId),
          json
        )
        ProblemWriter.write(out, ctx, RejectRecord.encode(r))
      }

/** The values of one reduce key read in a single pass: their distinct contents in sorted order and
  * how many values there were. Memory is proportional to the distinct contents only, not to the
  * number of values, and the result does not depend on the order of the values.
  */
final case class DistinctCount(distinct: Vector[String], count: Long)

object DistinctCount:
  def of(values: Iterator[String]): DistinctCount =
    val kept = scala.collection.mutable.TreeSet.empty[String]
    var n = 0L
    values.foreach { v =>
      n += 1
      kept += v
    }
    DistinctCount(kept.toVector, n)

/** Reducer of the two ingestion jobs (dblp-extract, source-normalize).
  *
  * Input: `work\t<workId>` → WorkRecord JSON; `profile\t<profileKey>` → SourceAuthorProfile JSON;
  * `venue|institution|topic\t<id>` → entity JSON; `reject|flag\t...` → RejectRecord JSON.
  *
  * Output (JSON lines, partitioned by dataset and snapshot): `works/`, `mentions/` (one
  * AuthorMention per line: the author-paper records keyed by mention ID and work ID), `profiles/`,
  * `venues/`, `institutions/`, `topics/`, `rejects/`, `flags/`.
  *
  * Duplicate rule for works and profiles: see KeyedRecords. A derived entity with different content
  * keeps the smallest JSON (deterministic) and raises a DERIVED_ENTITY_CONFLICT flag listing all
  * versions. Values are sorted before use, so the output does not depend on shuffle order.
  */
class EntityReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var out: JsonOutputs = null
  private var jobName: String = ""
  private var runId: String = ""

  override def setup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out = JsonOutputs(ctx)
    Counters.register(ctx)
    jobName = ctx.getConfiguration.get(JobNames.Key)
    runId = ctx.getConfiguration.get(SettingKeys.RunIdKey)

  override def cleanup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit = out.close()

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      ctx: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val id = key.toString.drop(Keys.kind(key).length + 1)
    Keys.kind(key) match
      // Derived-entity keys are naturally hot (every `journals/corr/*` record emits the same venue
      // key), so their values are streamed: only the distinct contents and a count are held
      // (Phase 4 repair-05).
      case k @ ("venue" | "institution" | "topic") =>
        derivedEntities(k, id, DistinctCount.of(values.asScala.iterator.map(_.toString)), ctx)
      case _ => keyed(key, id, values.asScala.map(_.toString).toVector, ctx)

  /** Work, profile, reject, and flag keys: one key is one source record, so its values are few. */
  private def keyed(
      key: Text,
      id: String,
      all: Vector[String],
      ctx: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val distinct = all.distinct.sorted
    Keys.kind(key) match
      case "work" =>
        def placement(json: String) =
          val w = upickle.default.read[WorkRecord](json)
          KeyedRecords.Placement(w.source, w.provenance.snapshot, w.sourceRecordId)
        def accept(json: String): Unit =
          val w = upickle.default.read[WorkRecord](json)
          out.write(OutputDirs.of("works", w.source, w.provenance.snapshot), json)
          w.authors.foreach(m =>
            out.write(
              OutputDirs.of("mentions", w.source, w.provenance.snapshot),
              WireCodec.encode(m)
            )
          )
          Counters.inc(ctx, Counter.ACCEPTED_RECORDS)
          Counters.inc(ctx, Counter.MENTIONS_WRITTEN, w.authors.size.toLong)
        KeyedRecords.write(
          out,
          ctx,
          jobName,
          runId,
          "work ID",
          id,
          all,
          distinct,
          placement,
          accept
        )
      case "profile" =>
        def placement(json: String) =
          val p = upickle.default.read[SourceAuthorProfile](json)
          KeyedRecords.Placement(
            p.provenance.sourceDataset,
            p.provenance.snapshot,
            p.provenance.sourceRecordId
          )
        def accept(json: String): Unit =
          val p = placement(json)
          out.write(OutputDirs.of("profiles", p.dataset, p.snapshot), json)
          Counters.inc(ctx, Counter.ACCEPTED_RECORDS)
          Counters.inc(ctx, Counter.PROFILES_WRITTEN)
        KeyedRecords.write(
          out,
          ctx,
          jobName,
          runId,
          "profile key",
          id,
          all,
          distinct,
          placement,
          accept
        )
      case "reject" | "flag" => ProblemWriter.writeAll(out, ctx, all)
      case other => throw new IllegalStateException(s"unknown shuffle key kind '$other'")

  private def derivedEntities(
      kind: String,
      id: String,
      values: DistinctCount,
      ctx: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val distinct = values.distinct
    val chosen = distinct.head
    val prov = ujson.read(chosen)("provenance")
    val ds = SourceType.parse(prov("sourceDataset").str).fold(
      e => throw IllegalStateException(e),
      identity
    )
    val snapshot = prov("snapshot").str
    out.write(OutputDirs.of(kind + "s", ds, snapshot), chosen)
    Counters.inc(ctx, Counter.DERIVED_ENTITIES_WRITTEN)
    Counters.inc(ctx, Counter.DERIVED_ENTITY_DUPLICATES_MERGED, values.count - 1)
    if distinct.size > 1 then
      Counters.inc(ctx, Counter.CONFLICT_RECORDS)
      val r = RejectRecord(
        jobName,
        Disposition.FLAGGED,
        ReasonCode.DERIVED_ENTITY_CONFLICT,
        s"$kind $id has ${distinct.size} different contents; kept the first in sorted order",
        ds,
        snapshot,
        runId,
        None,
        Some(id),
        ujson.write(ujson.Arr.from(distinct.map(ujson.read(_))))
      )
      ProblemWriter.write(out, ctx, RejectRecord.encode(r))

object JobNames:
  /** Internal: set by each job builder so tasks can stamp rejects with the job name. */
  val Key = "scholarchain.hadoop.internal.job-name"
  val DblpExtract = "dblp-extract"
  val SourceNormalize = "source-normalize"
  val IdentifierKeys = "identifier-keys"
  val Blocking = "blocking"
  val TeamPairs = "team-pairs"
  val MatchCandidates = "match-candidates"
