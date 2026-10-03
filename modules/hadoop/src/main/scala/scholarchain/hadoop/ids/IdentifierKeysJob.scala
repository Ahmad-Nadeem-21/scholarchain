package scholarchain.hadoop.ids

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.TextInputFormat

import upickle.default.ReadWriter

import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.teams.WorkLinesMapper

/** Exact-identifier group: every work or mention that carries one normalized identifier.
  *
  * HADOOP-INTERNAL INTERMEDIATE (`hadoop-identifier-group-v1`). It is join preparation, not a match
  * decision, and it is not a cross-module contract: entity resolution consumes core MatchCandidate
  * records from the match-candidates job (whose `work-doi` and `mention-orcid` families pair the
  * same exact identifiers).
  */
final case class IdentifierGroup(
    groupSchemaVersion: String,
    namespace: String,
    value: String,
    runId: String,
    sources: Vector[String],
    members: Vector[MemberRef]
) derives ReadWriter

object IdentifierKeys:
  val SchemaVersion = "hadoop-identifier-group-v1"

  /** Namespaces of source work IDs that are joined exactly: a work's own ID in that namespace and
    * the IDs it lists in `externalIds` (for example S2 `externalids.DBLP` under `dblp`).
    */
  val SourceWorkNamespaces: Vector[String] = Vector("dblp", "openalex", "s2")

  /** `(namespace, normalized value)` of the work's own source ID and its `externalIds`, for the
    * namespaces above, distinct and sorted.
    */
  def sourceWorkIds(w: WorkRecord): Vector[(String, String)] =
    val own = SourceWorkNamespaces.find(ns => w.workId.startsWith(ns + ":"))
      .map(ns => ns -> w.workId.drop(ns.length + 1))
    val listed = w.externalIds.toVector.filter((k, _) => SourceWorkNamespaces.contains(k))
    (own.toVector ++ listed).distinct.sorted

  /** Exact identifier keys of one work. Values are already normalized by the core ID functions
    * (WorkId.normalizeDoi, WorkId.normalize, ResearcherId.normalizeOrcid) when the work was built,
    * so equal identifiers give equal keys.
    *   - `doi`, `arxiv`, `dblp`, `openalex`, `s2`: work-level; the member is the work.
    *   - `orcid`: mention-level; the member is the author mention.
    */
  def of(w: WorkRecord): Vector[(String, String, MemberRef)] =
    def work = MemberRef(
      "work",
      w.workId,
      w.workId,
      w.source,
      w.sourceRecordId,
      w.provenance.snapshot,
      None,
      w.title
    )
    val workKeys = w.doi.toVector.map(d => ("doi", d, work)) ++
      w.arxivId.toVector.map(a => ("arxiv", a, work)) ++
      sourceWorkIds(w).map((ns, v) => (ns, v, work))
    val mentionKeys = w.authors.flatMap { m =>
      m.orcid.map(o =>
        (
          "orcid",
          o,
          MemberRef(
            "mention",
            m.mentionId,
            w.workId,
            w.source,
            w.sourceRecordId,
            w.provenance.snapshot,
            Some(m.position),
            m.rawName
          )
        )
      )
    }
    workKeys ++ mentionKeys

/** Job 3 mapper. Output: `idkey\t<namespace>\t<value>` → MemberRef JSON. */
class IdentifierKeysMapper extends WorkLinesMapper:
  protected def onWork(w: WorkRecord, ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    IdentifierKeys.of(w).foreach { (ns, v, m) =>
      ctx.write(Keys.of("idkey", ns, v), new Text(upickle.default.write(m)))
      Counters.inc(ctx, Counter.IDENTIFIER_KEYS_EMITTED)
    }

/** Job 3 reducer. Per identifier: a group with two or more distinct members is written to
  * `identifier-groups/namespace=<ns>/`; a lone member is counted (IDENTIFIER_SINGLETONS); a group
  * above `identifiers.max-group-size` is reported in `oversize-identifier-groups/` without its
  * members (OVERSIZE_BLOCKS). Within a group, several distinct works of one source sharing a DOI or
  * arXiv ID, or one ORCID on two mentions of the same work, is a conflict: it is counted and
  * flagged (IDENTIFIER_COLLISION_WITHIN_SOURCE); nothing is merged or dropped.
  */
class IdentifierKeysReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var out: JsonOutputs = null
  private var runId = ""
  private var cap = 0

  override def setup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out = JsonOutputs(ctx)
    Counters.register(ctx)
    runId = ctx.getConfiguration.get(SettingKeys.RunIdKey)
    cap = CommonSettings.orThrow(IdentifierKeysJob.cap(ctx.getConfiguration))

  override def cleanup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit = out.close()

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      ctx: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    Keys.kind(key) match
      case "idkey" => group(key, values, ctx)
      case "reject" | "flag" =>
        ProblemWriter.writeAll(out, ctx, values.asScala.map(_.toString).toVector)
      case other => throw new IllegalStateException(s"unknown shuffle key kind '$other'")

  private def group(
      key: Text,
      values: java.lang.Iterable[Text],
      ctx: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    val parts = key.toString.split(Keys.Sep)
    val (ns, value) = (parts(1), parts.drop(2).mkString(Keys.Sep.toString))
    val g = BoundedGroup.collect(values, cap)
    if g.overflow then
      Counters.inc(ctx, Counter.OVERSIZE_BLOCKS)
      val sources = g.distinct.map(upickle.default.read[MemberRef](_).source.wire)
      val report =
        OversizeGroup.of(JobNames.IdentifierKeys, ns, value, runId, cap, g.valuesSeen, sources)
      out.write(s"oversize-identifier-groups/namespace=$ns", upickle.default.write(report))
    else
      Counters.inc(ctx, Counter.DUPLICATE_RECORDS, g.valuesSeen - g.distinct.size)
      val members = g.distinct.map(upickle.default.read[MemberRef](_))
      if members.size == 1 then Counters.inc(ctx, Counter.IDENTIFIER_SINGLETONS)
      else
        val sources = members.map(_.source.wire).distinct.sorted
        out.write(
          s"identifier-groups/namespace=$ns",
          upickle.default.write(IdentifierGroup(
            IdentifierKeys.SchemaVersion,
            ns,
            value,
            runId,
            sources,
            members
          ))
        )
        Counters.inc(ctx, Counter.IDENTIFIER_GROUPS_WRITTEN)
        collisions(ns, value, members).foreach { (src, snapshot, msg, raw) =>
          Counters.inc(ctx, Counter.CONFLICT_RECORDS)
          val r = RejectRecord(
            JobNames.IdentifierKeys,
            Disposition.FLAGGED,
            ReasonCode.IDENTIFIER_COLLISION_WITHIN_SOURCE,
            msg,
            src,
            snapshot,
            runId,
            None,
            Some(s"$ns:$value"),
            raw
          )
          ProblemWriter.write(out, ctx, RejectRecord.encode(r))
        }

  private def collisions(ns: String, value: String, members: Vector[MemberRef])
      : Vector[(SourceType, String, String, String)] =
    val groups =
      if ns == "orcid" then
        members.groupBy(m => (m.source, m.workId)).toVector
          .map { case ((s, _), ms) => (s, ms) }
      else members.groupBy(_.source).toVector
    groups.collect {
      case (src, ms) if ms.map(_.id).distinct.size > 1 =>
        val sorted = ms.sortBy(_.id)
        (
          src,
          sorted.head.snapshot,
          s"$ns '$value' is carried by ${sorted.size} distinct ${sorted.head.memberType}s of " +
            s"${src.wire}: ${sorted.map(_.id).mkString(", ")}",
          upickle.default.write(sorted)
        )
    }.sortBy(c => (c._1.wire, c._3))

/** Job 3, `identifier-keys`: curated works → exact-identifier groups (DOI, arXiv, DBLP key,
  * OpenAlex work, S2 paper, ORCID).
  */
object IdentifierKeysJob:
  def cap(conf: Configuration): Either[Vector[String], Int] =
    val r = SettingsReader(conf)
    val n = r.posInt(SettingKeys.MaxIdentifierGroupSize)
    r.result(n)

  def run(conf: Configuration): JobResult =
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val r = SettingsReader(conf)
    val reducers = r.posInt(SettingKeys.reducers(JobNames.IdentifierKeys))
    val inputs = r.list(SettingKeys.input("curated-works"))
    CommonSettings.orThrow(r.result(()))
    CommonSettings.orThrow(cap(conf))
    val out = JobSupport.outputDir(common, JobNames.IdentifierKeys)
    JobSupport.guard(conf, out) match
      case JobSupport.GuardResult.AlreadyComplete =>
        JobSupport.skipped(JobNames.IdentifierKeys, out)
      case JobSupport.GuardResult.Run =>
        val job = JobSupport.newJob(conf, JobNames.IdentifierKeys, common, reducers, out)
        job.getConfiguration.set(JobNames.Key, JobNames.IdentifierKeys)
        job.setInputFormatClass(classOf[TextInputFormat])
        JobSupport.addInputs(job, inputs)
        job.setMapperClass(classOf[IdentifierKeysMapper])
        job.setReducerClass(classOf[IdentifierKeysReducer])
        JobSupport.run(job, JobNames.IdentifierKeys, out)
