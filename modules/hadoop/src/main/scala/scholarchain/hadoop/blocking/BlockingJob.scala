package scholarchain.hadoop.blocking

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.io.{LongWritable, NullWritable, Text}
import org.apache.hadoop.mapreduce.{Mapper, Reducer}
import org.apache.hadoop.mapreduce.lib.input.TextInputFormat

import upickle.default.ReadWriter

import scholarchain.core.model.{AuthorMention, WorkRecord}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.teams.WorkLinesMapper

/** The fields of a block member that match-feature construction reads, copied from the curated
  * WorkRecord (and AuthorMention for mention members). HADOOP-INTERNAL; part of `hadoop-block-v3`.
  *
  * @param normalizedName
  *   the mention's normalized name (mention members only)
  * @param sourceAuthorId
  *   the mention's source author key (mention members only)
  * @param orcid
  *   the mention's ORCID iD (mention members only)
  * @param dblpKey
  *   the work's DBLP key: the work ID's value for `dblp:` works, else `externalIds("dblp")`
  * @param coauthorNames
  *   distinct sorted normalized names of the work's authors; for a mention member, the authors at
  *   the other positions (a repeated name at another position stays). None (JSON `null`) for a
  *   mention member whose work has more than `pairs.max-team-size` authors: the coauthor context is
  *   omitted, so the feature `coauthor.shared_names` is absent ("not comparable"). Phase 4
  *   repair-05: n mention members each carrying n - 1 names made the blocking map output grow with
  *   the square of the team size.
  */
final case class MemberContext(
    normalizedName: Option[String],
    sourceAuthorId: Option[String],
    orcid: Option[String],
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    dblpKey: Option[String],
    coauthorNames: Option[Vector[String]]
) derives ReadWriter

/** One member of a block: its reference (ID, work, source, snapshot, position) and its context. */
final case class BlockMember(ref: MemberRef, context: MemberContext) derives ReadWriter

/** A bounded candidate block. HADOOP-INTERNAL INTERMEDIATE (`hadoop-block-v3`), not a cross-module
  * contract and not a match decision. Input of the match-candidates job. v3 (Phase 4 repair-05):
  * `MemberContext.coauthorNames` became optional (omitted above the team-size bound).
  */
final case class Block(
    blockSchemaVersion: String,
    family: String,
    key: String,
    runId: String,
    size: Int,
    sources: Vector[String],
    members: Vector[BlockMember]
) derives ReadWriter

/** Blocking-key families implemented here. Each is mechanical: exact equality of a string that the
  * core contract already carries in normalized form, or of a fixed projection of it. They are NOT
  * the entity-resolution blocking policy, which entity-resolution-engineer owns (Phase 5). Which
  * families run is chosen by configuration (`scholarchain.hadoop.blocking.key-families`).
  *
  * Baseline: the six families below, including the three exact-key families
  * `mention-surname-initial`, `mention-orcid`, and `work-doi`. Human-approved decision (Phase 4,
  * repair-02): Phase 4 baseline, not match policy; entity-resolution may replace it in Phase 5.
  */
enum BlockingFamily(val wire: String, val memberType: String):
  /** Author mentions with an identical `normalizedName`. */
  case MentionNormalizedName extends BlockingFamily("mention-normalized-name", "mention")

  /** Author mentions with the same last name token and first letter of the first token of their
    * `normalizedName` (key `<last token>|<first letter>`); names with one token emit no key.
    */
  case MentionSurnameInitial extends BlockingFamily("mention-surname-initial", "mention")

  /** Author mentions carrying the same ORCID iD. */
  case MentionOrcid extends BlockingFamily("mention-orcid", "mention")

  /** Works with an identical `normalizedTitle`. */
  case WorkNormalizedTitle extends BlockingFamily("work-normalized-title", "work")

  /** Works with an identical `normalizedTitle` and year (works without a year emit no key). */
  case WorkNormalizedTitleYear extends BlockingFamily("work-normalized-title-year", "work")

  /** Works carrying the same DOI. */
  case WorkDoi extends BlockingFamily("work-doi", "work")

object BlockingFamily:
  def parse(s: String): Either[String, BlockingFamily] =
    values.find(_.wire == s).toRight(
      s"unknown blocking family (implemented: ${values.map(_.wire).mkString(", ")})"
    )

object BlockingKeys:
  val SchemaVersion = "hadoop-block-v3"

  /** `<last token>|<first letter of first token>` of a normalized name, or None for one token. */
  def surnameInitial(normalizedName: String): Option[String] =
    val tokens = normalizedName.split(' ').toVector.filter(_.nonEmpty)
    Option.when(tokens.size >= 2)(s"${tokens.last}|${tokens.head.take(1)}")

  private def sortedDistinct(xs: Vector[String]): Vector[String] = xs.distinct.sorted

  def dblpKey(w: WorkRecord): Option[String] =
    if w.workId.startsWith("dblp:") then Some(w.workId.stripPrefix("dblp:"))
    else w.externalIds.get("dblp")

  /** The work member of `w`. Its coauthor list is linear in the team size, and a work emits at most
    * three work members (one per work family), so it is always carried.
    */
  def workMember(w: WorkRecord): BlockMember =
    BlockMember(
      MemberRef(
        "work",
        w.workId,
        w.workId,
        w.source,
        w.sourceRecordId,
        w.provenance.snapshot,
        None,
        w.title
      ),
      MemberContext(
        None,
        None,
        None,
        w.normalizedTitle,
        w.year,
        w.venueId,
        w.doi,
        w.arxivId,
        dblpKey(w),
        Some(sortedDistinct(w.authors.map(_.normalizedName)))
      )
    )

  /** A mention member with its complete coauthor context (the work's other authors), whatever the
    * team size. The blocking job uses `of` with the configured bound instead.
    */
  def mentionMember(w: WorkRecord, m: AuthorMention): BlockMember =
    mentionMember(w, m, withCoauthors = true)

  /** Whether the mention members of `w` carry their coauthor context: only when the team has at
    * most `maxTeamContext` authors (the `pairs.max-team-size` bound). Above it, each mention member
    * is O(1) in the team size, so the mention members of one work are O(n) together, not O(n^2).
    */
  def carriesCoauthorContext(w: WorkRecord, maxTeamContext: Int): Boolean =
    w.authors.size <= maxTeamContext

  private def mentionMember(w: WorkRecord, m: AuthorMention, withCoauthors: Boolean)
      : BlockMember =
    BlockMember(
      MemberRef(
        "mention",
        m.mentionId,
        w.workId,
        w.source,
        w.sourceRecordId,
        w.provenance.snapshot,
        Some(m.position),
        m.rawName
      ),
      MemberContext(
        Some(m.normalizedName),
        m.sourceAuthorId,
        m.orcid,
        w.normalizedTitle,
        w.year,
        w.venueId,
        w.doi,
        w.arxivId,
        dblpKey(w),
        Option.when(withCoauthors)(
          sortedDistinct(w.authors.filter(_.position != m.position).map(_.normalizedName))
        )
      )
    )

  /** Block keys of `w` with complete coauthor context for every team size (no bound). For tests and
    * tools; the blocking job always uses the bounded overload below.
    */
  def of(
      w: WorkRecord,
      families: Vector[BlockingFamily]
  ): Vector[(BlockingFamily, String, BlockMember)] = of(w, families, w.authors.size)

  /** Block keys of `w`. Mention members carry their coauthor context only when the team has at most
    * `maxTeamContext` authors (carriesCoauthorContext). So the members built for one work hold O(n
    * * min(n, maxTeamContext)) names in total: bounded by the configuration, never O(n^2) for an
    * oversize team. Members are built once per work and shared by the mention families.
    */
  def of(
      w: WorkRecord,
      families: Vector[BlockingFamily],
      maxTeamContext: Int
  ): Vector[(BlockingFamily, String, BlockMember)] =
    val withCoauthors = carriesCoauthorContext(w, maxTeamContext)
    lazy val work = workMember(w)
    lazy val mentions = w.authors.map(m => (m, mentionMember(w, m, withCoauthors)))
    families.flatMap {
      case f @ BlockingFamily.MentionNormalizedName =>
        mentions.map((m, b) => (f, m.normalizedName, b))
      case f @ BlockingFamily.MentionSurnameInitial =>
        mentions.flatMap((m, b) => surnameInitial(m.normalizedName).map(k => (f, k, b)))
      case f @ BlockingFamily.MentionOrcid =>
        mentions.flatMap((m, b) => m.orcid.map(o => (f, o, b)))
      case f @ BlockingFamily.WorkNormalizedTitle => Vector((f, w.normalizedTitle, work))
      case f @ BlockingFamily.WorkNormalizedTitleYear =>
        w.year.toVector.map(y => (f, s"${w.normalizedTitle}|$y", work))
      case f @ BlockingFamily.WorkDoi => w.doi.toVector.map(d => (f, d, work))
    }.filter(_._2.trim.nonEmpty)

/** Job 4 mapper. Output: `block\t<family>\t<key>` → BlockMember JSON.
  *
  * A work with more than `pairs.max-team-size` authors gets mention members without coauthor
  * context (Phase 4 repair-05). When a mention family is configured, such a work is counted in
  * COAUTHOR_CONTEXT_OMITTED_WORKS and its mentions in COAUTHOR_CONTEXT_OMITTED_MENTIONS.
  */
class BlockingMapper extends WorkLinesMapper:
  private var settings: BlockingSettings = null

  override def setup(ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    super.setup(ctx)
    settings = CommonSettings.orThrow(BlockingJob.settings(ctx.getConfiguration))

  protected def onWork(w: WorkRecord, ctx: Mapper[LongWritable, Text, Text, Text]#Context): Unit =
    val mentionFamilies = settings.families.exists(_.memberType == "mention")
    if mentionFamilies && w.authors.nonEmpty &&
      !BlockingKeys.carriesCoauthorContext(w, settings.maxTeamContext)
    then
      Counters.inc(ctx, Counter.COAUTHOR_CONTEXT_OMITTED_WORKS)
      Counters.inc(ctx, Counter.COAUTHOR_CONTEXT_OMITTED_MENTIONS, w.authors.size.toLong)
    BlockingKeys.of(w, settings.families, settings.maxTeamContext).foreach { (f, k, m) =>
      ctx.write(Keys.of("block", f.wire, k), new Text(upickle.default.write(m)))
      Counters.inc(ctx, Counter.BLOCK_KEYS_EMITTED)
    }

/** Job 4 reducer. A block with two or more distinct members and at most `blocking.max-block-size`
  * members is written to `blocks/family=<f>/`. A larger block is not expanded: it is counted
  * (OVERSIZE_BLOCKS, OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED) and reported in
  * `oversize-blocks/family=<f>/`. The reducer never holds more than cap + 1 members of a key.
  */
class BlockingReducer extends Reducer[Text, Text, NullWritable, Text]:
  private var out: JsonOutputs = null
  private var runId = ""
  private var cap = 0

  override def setup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit =
    out = JsonOutputs(ctx)
    Counters.register(ctx)
    runId = ctx.getConfiguration.get(SettingKeys.RunIdKey)
    cap = CommonSettings.orThrow(BlockingJob.settings(ctx.getConfiguration)).maxBlock

  override def cleanup(ctx: Reducer[Text, Text, NullWritable, Text]#Context): Unit = out.close()

  override def reduce(
      key: Text,
      values: java.lang.Iterable[Text],
      ctx: Reducer[Text, Text, NullWritable, Text]#Context
  ): Unit =
    Keys.kind(key) match
      case "block" =>
        val parts = key.toString.split(Keys.Sep)
        val (family, blockKey) = (parts(1), parts.drop(2).mkString(Keys.Sep.toString))
        val g = BoundedGroup.collect(values, cap)
        if g.overflow then
          Counters.inc(ctx, Counter.OVERSIZE_BLOCKS)
          Counters.inc(ctx, Counter.OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED, g.valuesSeen)
          val sources = g.distinct.map(upickle.default.read[BlockMember](_).ref.source.wire)
          out.write(
            s"oversize-blocks/family=$family",
            upickle.default.write(
              OversizeGroup.of(
                JobNames.Blocking,
                family,
                blockKey,
                runId,
                cap,
                g.valuesSeen,
                sources
              )
            )
          )
        else
          Counters.inc(ctx, Counter.DUPLICATE_RECORDS, g.valuesSeen - g.distinct.size)
          val members = g.distinct.map(upickle.default.read[BlockMember](_))
          if members.size == 1 then Counters.inc(ctx, Counter.BLOCK_SINGLETONS)
          else
            Counters.inc(ctx, Counter.BLOCKS_WRITTEN)
            out.write(
              s"blocks/family=$family",
              upickle.default.write(Block(
                BlockingKeys.SchemaVersion,
                family,
                blockKey,
                runId,
                members.size,
                members.map(_.ref.source.wire).distinct.sorted,
                members
              ))
            )
      case "reject" | "flag" =>
        ProblemWriter.writeAll(out, ctx, values.asScala.map(_.toString).toVector)
      case other => throw new IllegalStateException(s"unknown shuffle key kind '$other'")

/** Settings of the blocking job.
  *
  * @param maxBlock
  *   `blocking.max-block-size`
  * @param maxTeamContext
  *   `pairs.max-team-size`, reused as the bound on per-mention coauthor context (Phase 4
  *   repair-05): a team too large to expand into pairs is also too large to repeat its author list
  *   on each of its mentions. One setting keeps the two team-size bounds consistent.
  */
final case class BlockingSettings(
    families: Vector[BlockingFamily],
    maxBlock: Int,
    maxTeamContext: Int
)

/** Job 4, `blocking`: curated works → bounded candidate blocks. */
object BlockingJob:
  def settings(conf: Configuration): Either[Vector[String], BlockingSettings] =
    val r = SettingsReader(conf)
    val fams = r.list(SettingKeys.BlockingFamilies).zipWithIndex.flatMap { (s, i) =>
      BlockingFamily.parse(s) match
        case Right(f) => Some(f)
        case Left(e) =>
          r.check(false, s"${SettingKeys.BlockingFamilies}: entry at position $i: $e"); None
    }
    val cap = maxBlock(r)
    val team = r.posInt(SettingKeys.MaxTeamSize)
    r.result(BlockingSettings(fams, cap, team))

  /** `blocking.max-block-size`: at least 2. Shared with the match-candidates job. */
  def maxBlock(r: SettingsReader): Int =
    val cap = r.posInt(SettingKeys.MaxBlockSize)
    r.check(cap == 0 || cap >= 2, s"${SettingKeys.MaxBlockSize}: must be at least 2")
    cap

  def run(conf: Configuration): JobResult =
    val common = CommonSettings.orThrow(CommonSettings.read(conf))
    val r = SettingsReader(conf)
    val reducers = r.posInt(SettingKeys.reducers(JobNames.Blocking))
    val inputs = r.list(SettingKeys.input("curated-works"))
    CommonSettings.orThrow(r.result(()))
    CommonSettings.orThrow(settings(conf))
    val out = JobSupport.outputDir(common, JobNames.Blocking)
    JobSupport.guard(conf, out) match
      case JobSupport.GuardResult.AlreadyComplete => JobSupport.skipped(JobNames.Blocking, out)
      case JobSupport.GuardResult.Run =>
        val job = JobSupport.newJob(conf, JobNames.Blocking, common, reducers, out)
        job.getConfiguration.set(JobNames.Key, JobNames.Blocking)
        job.setInputFormatClass(classOf[TextInputFormat])
        JobSupport.addInputs(job, inputs)
        job.setMapperClass(classOf[BlockingMapper])
        job.setReducerClass(classOf[BlockingReducer])
        JobSupport.run(job, JobNames.Blocking, out)
