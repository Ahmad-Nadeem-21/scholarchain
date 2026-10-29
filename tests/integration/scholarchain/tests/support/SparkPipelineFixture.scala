package scholarchain.tests.support

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.util.Random

import scholarchain.core.config.{ConfigLoader, ConfigValues}
import scholarchain.core.ids.{
  AnchorMention,
  CanonicalOrder,
  ContentHash,
  MentionId,
  ResearcherAnchor,
  ResearcherId
}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.er.ErVersions
import scholarchain.er.model.{
  EntityKind,
  ErDecision,
  ErRelation,
  MatchPath,
  MemberProvenance,
  PairKey,
  RelationType
}
import scholarchain.hadoop.teams.PairExpansion
import scholarchain.spark.config.{InputPaths, PathQuery, SparkJobSettings}

/** Builds upstream inputs for the Spark job in their real on-disk shapes, from the real upstream
  * producers where they are linkable from the tests/ tree:
  *   - works: core WorkRecord JSON lines (core codec);
  *   - teams, pairs, oversize-teams: Hadoop's own PairExpansion (the code TeamPairMapper runs),
  *     encoded exactly as TeamPairMapper encodes them;
  *   - er-decisions: entity resolution's own `ErDecision` envelope (`er-decision-v2`), written with
  *     upickle exactly as ErIo.writeLines writes it.
  * So the Spark job is tested against what its producers emit, not against a hand copy.
  *
  * Bad lines are added on purpose by the specs. Every file goes under tests/target/.
  */
object SparkPipelineFixture:
  val Snapshot = "adv-spark-snap"
  val UpstreamRun: String = "run:v1:" + "b" * 32
  val GraphPolicy = "graph-adv-v1"
  val IdentityPolicy = "identity-adv-v1"
  val Venue = "dblp-venue:conf/adv"

  val MetricVersion = "metrics-adv-v1"

  def m(work: String, pos: Int): String = MentionId.of(work, pos).toOption.get

  /** Core anchor input of one mention: its ID, its WORK's source dataset (the person-key namespace,
    * core anchor rule 1), and its source-native author ID.
    */
  def anchorMention(w: WorkRecord, a: AuthorMention): AnchorMention =
    AnchorMention(a.mentionId, w.provenance.sourceDataset, a.sourceAuthorId)

  /** Expected scheme-v2 identities of one whole run, derived ONLY through the core contract (Phase
    * 6 repair-05; replaces the v1 `ResearcherId.scholarchain` helper).
    *
    * @param clusters
    *   every identity cluster of the run, in a fixed order (each mention exactly once)
    * @param anchors
    *   `ResearcherAnchor.assign(clusters)`: contested keys counted over the whole run
    * @param ids
    *   `ResearcherId.anchored(IdentityPolicy, anchor)` per cluster
    * @param contested
    *   `ResearcherAnchor.contestedKeys(clusters)`
    */
  final case class Identities(
      clusters: Vector[Vector[String]],
      anchors: Vector[ResearcherAnchor],
      ids: Vector[String],
      contested: Set[String]
  ):
    private val byMention: Map[String, Int] =
      clusters.zipWithIndex.flatMap((c, i) => c.map(_ -> i)).toMap

    def idOf(mentionId: String): String = ids(byMention(mentionId))
    def anchorOf(mentionId: String): ResearcherAnchor = anchors(byMention(mentionId))

    /** Researcher ID -> the mention IDs of its cluster. */
    def membersById: Map[String, Set[String]] = ids.zip(clusters.map(_.toSet)).toMap

    /** Researcher ID -> its anchor. */
    def anchorById: Map[String, ResearcherAnchor] = ids.zip(anchors).toMap

  /** The core rule over every mention of `works`: the `linked` clusters as given (what entity
    * resolution ACCEPTED), every other mention as its own singleton cluster. Singleton IDs are also
    * checked against `ResearcherId.unlinked` (the core UNRESOLVED-authorship identity).
    */
  def identities(works: Vector[WorkRecord], linked: Vector[Vector[String]]): Identities =
    val all = works.flatMap(w => w.authors.map(a => a.mentionId -> anchorMention(w, a)))
    val byId = all.toMap
    require(byId.size == all.size, "a mention ID occurs twice in the fixture works")
    val listed = linked.flatten
    require(listed.distinct.size == listed.size, "a mention is in two linked clusters")
    require(listed.forall(byId.contains), "a linked cluster names an unknown mention")
    val listedSet = listed.toSet
    val singles = all.map(_._1).filterNot(listedSet).map(Vector(_))
    val clusters = linked ++ singles
    val input = clusters.map(_.map(byId))
    val anchors =
      ResearcherAnchor.assign(input).fold(e => throw new IllegalArgumentException(e), identity)
    val ids = anchors.map(a =>
      ResearcherId.anchored(
        IdentityPolicy,
        a
      ).fold(e => throw new IllegalArgumentException(e), identity)
    )
    singles.zip(ids.drop(linked.size)).foreach { (c, id) =>
      require(ResearcherId.unlinked(IdentityPolicy, c.head) == Right(id), s"singleton ${c.head}")
    }
    require(ids.distinct.size == ids.size, "two clusters received one researcher ID")
    Identities(clusters, anchors, ids, ResearcherAnchor.contestedKeys(input))

  /** One author slot: printed name, source author key, affiliation IDs. */
  final case class Slot(name: String, key: String, affiliations: Vector[String] = Vector.empty)

  private def prov(ds: SourceType, rec: String, kind: RecordKind) =
    Provenance(
      ds,
      rec,
      Snapshot,
      UpstreamRun,
      kind.current,
      Some("hadoop-normalize-v2"),
      None,
      None,
      Some(ContentHash.of(rec))
    )

  def work(
      id: String,
      year: Option[Int],
      slots: Vector[Slot],
      title: String = "",
      topicIds: Vector[String] = Vector.empty
  ): WorkRecord =
    val ds = if id.startsWith("openalex:") then SourceType.OpenAlex else SourceType.Dblp
    val rec = id.dropWhile(_ != ':').drop(1)
    val t = if title.isEmpty then s"Title of $rec" else title
    val authors = slots.zipWithIndex.map { (s, i) =>
      AuthorMention(
        m(id, i + 1),
        id,
        i + 1,
        s.name,
        s.name.toLowerCase(java.util.Locale.ROOT),
        Some(s.key),
        None,
        s.affiliations.map(_ => "Example Institute"),
        s.affiliations,
        prov(ds, rec, RecordKind.AuthorMention)
      )
    }
    WorkRecord(
      id,
      ds,
      rec,
      Some("inproceedings"),
      t,
      t.toLowerCase(java.util.Locale.ROOT),
      year,
      if ds == SourceType.Dblp then Some(Venue) else None,
      Some("Adv Conf"),
      None,
      None,
      Vector.empty,
      Vector.empty,
      Map.empty,
      authors,
      topicIds,
      None,
      prov(ds, rec, RecordKind.Work)
    )

  /** Hadoop job 6 output lines for one work, as TeamPairMapper writes them. */
  final case class Job6(teams: Vector[String], pairs: Vector[String], oversize: Vector[String])

  def job6(w: WorkRecord, maxTeam: Int): Job6 =
    val team = PairExpansion.team(w, UpstreamRun).map(t => WireCodec.encode(t)).toVector
    PairExpansion.expand(w, UpstreamRun, maxTeam) match
      case Left(over) => Job6(team, Vector.empty, Vector(upickle.default.write(over)))
      case Right(ps) => Job6(team, ps.map(p => WireCodec.encode(p)), Vector.empty)

  /** One entity-resolution decision row, built with the ER module's own envelope type. */
  def decision(
      ctype: MatchCandidateType,
      x: String,
      y: String,
      outcome: MatchOutcome,
      path: MatchPath,
      relation: Option[ErRelation] = None
  ): ErDecision =
    val (l, r) = if CanonicalOrder.compare(x, y) < 0 then (x, y) else (y, x)
    val key = PairKey(ctype, l, r)
    val (target, candidates) = outcome match
      case MatchOutcome.Accepted | MatchOutcome.Rejected => (Some(r), Vector(r))
      case MatchOutcome.Conflict => (None, Vector(l, r))
      case MatchOutcome.Unresolved => (None, Vector(r))
    val d = MatchDecision(
      l,
      target,
      candidates,
      Map("score" -> 0.5),
      Vector(s"path:${path.wire}"),
      outcome,
      if outcome == MatchOutcome.Accepted then 0.97 else 0.5,
      Vector(if relation.isDefined then "version-of" else "fixture"),
      "er-policy-v2",
      "2026-01-01T00:00:00Z",
      Provenance(
        SourceType.Scholarchain,
        l,
        Snapshot,
        UpstreamRun,
        RecordKind.MatchDecision.current,
        Some("er-policy-v2"),
        None,
        None,
        None
      )
    )
    def member(id: String) =
      MemberProvenance(id, SourceType.Dblp, id, Snapshot, UpstreamRun, id, None)
    ErDecision(
      ErVersions.DecisionEnvelope,
      key.id,
      key,
      EntityKind.of(ctype),
      path,
      Vector.empty,
      Vector.empty,
      member(l),
      member(r),
      Some(0.5),
      d,
      relation
    )

  def decisionLine(d: ErDecision): String = upickle.default.write(d)

  def versionOf(preprint: String, record: String): ErDecision =
    decision(
      MatchCandidateType.WorkWork,
      preprint,
      record,
      MatchOutcome.Rejected,
      MatchPath.ExactId,
      Some(ErRelation(RelationType.VersionOf, preprint, record))
    )

  /** The lines of every input kind, before they are laid out on disk. */
  final case class Lines(
      works: Vector[String],
      teams: Vector[String],
      pairs: Vector[String],
      oversize: Vector[String],
      venues: Vector[String],
      decisions: Vector[String]
  )

  def venueLine: String =
    WireCodec.encode(
      scholarchain.core.model.Venue(
        Venue,
        "Adv Conf",
        Some("conference"),
        prov(SourceType.Dblp, "conf/adv", RecordKind.Venue)
      )
    )

  /** Writes `lines` into `parts` files per directory (Hadoop's `part-r-NNNNN` names plus
    * `_SUCCESS`); with a seed, the line order is shuffled first.
    */
  private def writeDir(dir: Path, lines: Vector[String], parts: Int, seed: Option[Long]): Path =
    Files.createDirectories(dir)
    val ordered = seed.fold(lines)(s => new Random(s).shuffle(lines))
    val n = math.max(1, parts)
    (0 until n).foreach { i =>
      val chunk = ordered.zipWithIndex.collect { case (l, j) if j % n == i => l }
      Files.write(
        dir.resolve(f"part-r-$i%05d"),
        chunk.map(_ + "\n").mkString.getBytes(UTF_8)
      )
    }
    Files.write(dir.resolve("_SUCCESS"), Array.emptyByteArray)
    dir

  /** Core configuration through the real core loader (reference layer plus environment layer).
    * `extraEnv` adds or overrides environment variables, e.g. `SCHOLARCHAIN_RUN_SCOPE` (Phase 7,
    * D-04 m2); without it `run.scope` comes from the reference default (`bounded`).
    */
  def coreConfig(
      windows: String,
      maxPathDepth: Int,
      extraEnv: Map[String, String] = Map.empty
  ): ConfigValues =
    coreConfigEither(windows, maxPathDepth, extraEnv) match
      case Right(v) => v
      case Left(es) => throw new IllegalArgumentException(es.mkString("; "))

  /** As coreConfig, but returns the loader's errors instead of throwing. */
  def coreConfigEither(
      windows: String,
      maxPathDepth: Int,
      extraEnv: Map[String, String]
  ): Either[Vector[scholarchain.core.config.ConfigError], ConfigValues] =
    val base = Map(
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> windows,
      "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> GraphPolicy,
      "SCHOLARCHAIN_IDENTITY_POLICY_VERSION" -> IdentityPolicy,
      "SCHOLARCHAIN_BRIDGE_ALGORITHM" -> "participation-coefficient-v1",
      "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> "1",
      "SCHOLARCHAIN_BRIDGE_RANDOM_SEED" -> "1",
      "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH" -> maxPathDepth.toString
    )
    ConfigLoader.load(base ++ extraEnv, ConfigLoader.readReference().toOption.get, None)

  /** Lays the inputs out under `root` and returns job settings that point at them. */
  def write(
      root: Path,
      outputRoot: Path,
      lines: Lines,
      queries: Vector[PathQuery],
      parts: Int = 1,
      seed: Option[Long] = None
  ): SparkJobSettings =
    def kind(k: String, ls: Vector[String]) =
      writeDir(
        root.resolve("hadoop").resolve(k).resolve("dataset=dblp").resolve(s"snapshot=$Snapshot"),
        ls,
        parts,
        seed
      )
      root.resolve("hadoop").resolve(k)
    val works = kind("works", lines.works)
    val teams = kind("teams", lines.teams)
    val pairs = kind("pairs", lines.pairs)
    val oversize = kind("oversize-teams", lines.oversize)
    val venues = kind("venues", lines.venues)
    val er = writeDir(root.resolve("er"), lines.decisions, parts, seed)
    SparkJobSettings(
      settingsVersion = SparkJobSettings.Version,
      codeVersion = "0000000000000000000000000000000000000000",
      attempt = 1,
      snapshot = Snapshot,
      inputs = InputPaths(
        works = Vector(works.toString),
        teams = Vector(teams.toString),
        pairs = Vector(pairs.toString),
        oversizeTeams = Vector(oversize.toString),
        venues = Vector(venues.toString),
        institutions = Vector.empty,
        topics = Vector.empty,
        erDecisions = Vector(er.toString)
      ),
      outputRoot = outputRoot.toString,
      checkpointDir = root.resolve("checkpoints").toString,
      shufflePartitions = 4,
      metricVersion = MetricVersion,
      checkpointInterval = 2,
      maxIdentityIterations = 30,
      maxComponentIterations = 30,
      maxCommunityIterations = 30,
      maxCoreIterations = 30,
      representativeWorkLimit = 1,
      pathQueries = queries,
      pathSampleSources = 100,
      pathSampleSeed = 7L,
      pathSampleMaxDepth = 10,
      summaryTopK = 2,
      // spark-job-settings-v2 limits (Phase 7 D-06 b): spark-engineer's recommended values.
      maxPathQueries = RecommendedMaxPathQueries,
      maxInputFiles = RecommendedMaxInputFiles
    )

  /** spark-engineer's recommended per-run limits (repair-02-spark.md, NIT-3). */
  val RecommendedMaxPathQueries: Int = 100
  val RecommendedMaxInputFiles: Int = 10000

  /** Every file under `dir` with its size and modification time (for "nothing rewritten"). */
  def fileStates(dir: Path): Map[String, (Long, Long)] =
    val s = Files.walk(dir)
    try
      import scala.jdk.CollectionConverters.*
      s.iterator.asScala.filter(Files.isRegularFile(_)).map(p =>
        dir.relativize(p).toString.replace('\\', '/') ->
          (Files.size(p), Files.getLastModifiedTime(p).toMillis)
      ).toMap
    finally s.close()
