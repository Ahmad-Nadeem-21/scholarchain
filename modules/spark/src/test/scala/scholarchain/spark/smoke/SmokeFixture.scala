package scholarchain.spark.smoke

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scholarchain.core.config.{ConfigLoader, ConfigValues}
import scholarchain.core.ids.{CanonicalOrder, ContentHash, MentionId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.spark.config.{InputPaths, PathQuery, SparkJobSettings}

/** Upstream inputs of the Phase 14 smoke fixture: a tiny, SYNTHETIC set of Hadoop-shaped outputs
  * (works, teams, pairs, venues, topics, institutions) and entity-resolution decisions, in the
  * exact on-disk shapes Spark reads. Every name is clearly synthetic ("... Testfixture"), every
  * source record ID contains "smoke", and no real person or publication is described. The `dblp`
  * and `openalex` source types are only the slots the identity anchors require; the README of the
  * fixture states that the data is synthetic.
  *
  * {{{
  *   S1  2020  Alma, Boris, Cleo        (Alma carries an affiliation)
  *   S2  2021  Alma, Boris
  *   S3  2021  Alma, Dario
  *   S6  2020  Cleo, Dario
  *   S4  2022  Alma, Elin, "D. Testfixture"   (ER: UNRESOLVED against Dario; stays separate)
  *   S5  2023  Alma, Elin, Farid
  * }}}
  *
  * Hand-derived expectations (window 2020-2021 "Early", 2022-2023 "Late"): Early edges A-B (2 joint
  * works S1, S2), A-C (S1), B-C (S1), A-D (S3), C-D (S6); Late edges A-E (S4, S5), A-F (S5), E-F
  * (S5), A-X (S4), E-X (S4) where X is the unresolved "D. Testfixture". Alma: P=3, C=3 in Early;
  * P=2, C=3 in Late.
  */
object SmokeFixture:
  val Snapshot = "smoke-fixture-1"
  val UpstreamRun: String = "run:v1:" + "5ca1ab1e" * 4
  val GraphPolicy = "graph-policy-smoke-v1"
  val IdentityPolicy = "identity-policy-smoke-v1"
  val Windows = "2020-2021,2022-2023"
  val MaxPathDepth = 3
  val CodeVersion: String = "0" * 40
  val MaxTeam = 5

  /** Relative to the working directory, and constant on purpose: the input paths are part of the
    * run identity (summary config digest), so a fixed relative root makes the run ID independent of
    * the machine.
    */
  val WorkDir = "target/smoke-fixture-gen"

  val VenueId = "dblp-venue:conf/smoke"
  val TopicId = "openalex:T9000001"
  val InstId = "openalex:I9000001"

  val Alma = "Alma Testfixture"
  val Boris = "Boris Testfixture"
  val Cleo = "Cleo Testfixture"
  val Dario = "Dario Testfixture"
  val Elin = "Elin Testfixture"
  val Farid = "Farid Testfixture"
  val DarioInitial = "D. Testfixture"

  def workId(n: Int): String = s"dblp:conf/smoke/s$n"
  def m(work: Int, pos: Int): String = MentionId.of(workId(work), pos).toOption.get

  /** (work number, year, author slots in order). */
  val works: Vector[(Int, Int, Vector[String])] = Vector(
    (1, 2020, Vector(Alma, Boris, Cleo)),
    (2, 2021, Vector(Alma, Boris)),
    (3, 2021, Vector(Alma, Dario)),
    (6, 2020, Vector(Cleo, Dario)),
    (4, 2022, Vector(Alma, Elin, DarioInitial)),
    (5, 2023, Vector(Alma, Elin, Farid))
  )

  private def prov(rec: String, kind: RecordKind, ds: SourceType = SourceType.Dblp) =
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

  def workRecord(n: Int, year: Int, names: Vector[String]): WorkRecord =
    val id = workId(n)
    val rec = id.drop("dblp:".length)
    val authors = names.zipWithIndex.map { (name, i) =>
      val affiliated = n == 1 && name == Alma
      AuthorMention(
        m(n, i + 1),
        id,
        i + 1,
        name,
        name.toLowerCase,
        Some(name),
        None,
        if affiliated then Vector("Synthetic Fixture Institute") else Vector.empty,
        if affiliated then Vector(InstId) else Vector.empty,
        prov(rec, RecordKind.AuthorMention)
      )
    }
    WorkRecord(
      id,
      SourceType.Dblp,
      rec,
      Some("inproceedings"),
      s"SYNTHETIC smoke-fixture work $n on collaboration",
      s"synthetic smoke-fixture work $n on collaboration",
      Some(year),
      Some(VenueId),
      Some("Synthetic Smoke Fixture Conference"),
      None,
      None,
      Vector.empty,
      Vector.empty,
      Map.empty,
      authors,
      if n == 1 || n == 2 || n == 5 then Vector(TopicId) else Vector.empty,
      None,
      prov(rec, RecordKind.Work)
    )

  def workRecords: Vector[WorkRecord] = works.map((n, y, a) => workRecord(n, y, a))

  def team(w: WorkRecord): PublicationMentionTeam =
    PublicationMentionTeam(
      w.workId,
      w.year,
      w.authors.map(_.mentionId),
      w.authors.size,
      w.provenance.copy(schemaVersion = RecordKind.PublicationMentionTeam.current)
    )

  def pairs(w: WorkRecord): Vector[CoauthorPairCandidate] =
    val ms = w.authors
    for
      i <- ms.indices.toVector
      j <- (i + 1) until ms.size
    yield
      val (a, b) =
        if CanonicalOrder.compare(ms(i).mentionId, ms(j).mentionId) < 0 then (ms(i), ms(j))
        else (ms(j), ms(i))
      CoauthorPairCandidate(
        w.workId,
        w.year,
        a.mentionId,
        b.mentionId,
        a.position,
        b.position,
        ms.size,
        a.sourceAuthorId == b.sourceAuthorId,
        w.provenance.copy(schemaVersion = RecordKind.CoauthorPairCandidate.current)
      )

  /** One `er-decision-v2` line (the shape entity resolution writes). */
  def decision(x: String, y: String, outcome: MatchOutcome, path: String): String =
    val (l, r) = if CanonicalOrder.compare(x, y) < 0 then (x, y) else (y, x)
    val (target, candidates) = outcome match
      case MatchOutcome.Accepted | MatchOutcome.Rejected => (Some(r), Vector(r))
      case MatchOutcome.Conflict => (None, Vector(l, r))
      case MatchOutcome.Unresolved => (None, Vector(r))
    val d = MatchDecision(
      l,
      target,
      candidates,
      Map("score" -> 0.5),
      Vector(s"path:$path"),
      outcome,
      if outcome == MatchOutcome.Accepted then 0.97 else 0.5,
      Vector("smoke-fixture"),
      "er-policy-smoke-v1",
      "2026-01-01T00:00:00Z",
      Provenance(
        SourceType.Scholarchain,
        l,
        Snapshot,
        UpstreamRun,
        RecordKind.MatchDecision.current,
        Some("er-policy-smoke-v1"),
        None,
        None,
        None
      )
    )
    ujson.write(ujson.Obj(
      "schemaVersion" -> "er-decision-v2",
      "pairId" -> s"erp:v1:${ContentHash.of(l + r).drop(7).take(32)}",
      "pair" -> ujson.Obj("candidateType" -> "MENTION_MENTION", "leftId" -> l, "rightId" -> r),
      "entityKind" -> "RESEARCHER",
      "matchPath" -> path,
      "candidateIds" -> ujson.Arr(),
      "blockingFamilies" -> ujson.Arr(),
      "score" -> 0.5,
      "decision" -> WireCodec.toJson(d)
    ))

  /** ACCEPTED decisions chaining every person's mentions across works (the identity stage links
    * only what ER accepted), plus one UNRESOLVED pair that must stay unmerged.
    */
  def decisions: Vector[String] =
    val chains = Vector(Alma, Boris, Cleo, Dario, Elin, Farid).flatMap { name =>
      val ms = works.sortBy(_._1).flatMap((n, _, authors) =>
        authors.indexOf(name) match
          case -1 => None
          case i => Some(m(n, i + 1))
      )
      ms.zip(ms.drop(1)).map((a, b) =>
        decision(a, b, MatchOutcome.Accepted, "DETERMINISTIC_BIBLIOGRAPHIC")
      )
    }
    chains :+ decision(m(3, 2), m(4, 3), MatchOutcome.Unresolved, "PROBABILISTIC")

  private def writeLines(dir: Path, lines: Seq[String]): Path =
    Files.createDirectories(dir)
    Files.write(dir.resolve("part-r-00000"), lines.map(_ + "\n").mkString.getBytes(UTF_8))
    Files.write(dir.resolve("_SUCCESS"), Array.emptyByteArray)
    dir

  private def partitioned(root: String, kind: String, ds: SourceType, lines: Seq[String]): String =
    val dir = Path.of(root, "hadoop", kind, s"dataset=${ds.wire}", s"snapshot=$Snapshot")
    writeLines(dir, lines)
    s"$root/hadoop/$kind"

  def coreConfig: ConfigValues =
    val env = Map(
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> Windows,
      "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> GraphPolicy,
      "SCHOLARCHAIN_IDENTITY_POLICY_VERSION" -> IdentityPolicy,
      "SCHOLARCHAIN_BRIDGE_ALGORITHM" -> "participation-coefficient-v1",
      "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> "1",
      "SCHOLARCHAIN_BRIDGE_RANDOM_SEED" -> "1",
      "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH" -> MaxPathDepth.toString
    )
    ConfigLoader.load(env, ConfigLoader.readReference().toOption.get, None).toOption.get

  /** Writes the inputs under `root` (a relative path string) and returns the job settings. */
  def writeInputs(root: String): SparkJobSettings =
    val ws = workRecords
    val worksDir = partitioned(root, "works", SourceType.Dblp, ws.map(WireCodec.encode(_)))
    val teamsDir =
      partitioned(root, "teams", SourceType.Dblp, ws.map(w => WireCodec.encode(team(w))))
    val pairsDir = partitioned(
      root,
      "pairs",
      SourceType.Dblp,
      ws.flatMap(w => pairs(w).map(p => WireCodec.encode(p)))
    )
    val venuesDir = partitioned(
      root,
      "venues",
      SourceType.Dblp,
      Seq(WireCodec.encode(
        Venue(
          VenueId,
          "Synthetic Smoke Fixture Conference",
          Some("conference"),
          prov("conf/smoke", RecordKind.Venue)
        )
      ))
    )
    val topicsDir = partitioned(
      root,
      "topics",
      SourceType.OpenAlex,
      Seq(WireCodec.encode(
        Topic(
          TopicId,
          "Synthetic Collaboration Topic",
          prov("T9000001", RecordKind.Topic, SourceType.OpenAlex)
        )
      ))
    )
    val instDir = partitioned(
      root,
      "institutions",
      SourceType.OpenAlex,
      Seq(WireCodec.encode(
        Institution(
          InstId,
          "Synthetic Fixture Institute",
          None,
          None,
          prov("I9000001", RecordKind.Institution, SourceType.OpenAlex)
        )
      ))
    )
    val erDir = Path.of(root, "er")
    Files.createDirectories(erDir)
    Files.write(
      erDir.resolve("decisions.jsonl"),
      decisions.map(_ + "\n").mkString.getBytes(UTF_8)
    )
    SparkJobSettings(
      settingsVersion = SparkJobSettings.Version,
      codeVersion = CodeVersion,
      attempt = 1,
      snapshot = Snapshot,
      inputs = InputPaths(
        works = Vector(worksDir),
        teams = Vector(teamsDir),
        pairs = Vector(pairsDir),
        oversizeTeams = Vector.empty,
        venues = Vector(venuesDir),
        institutions = Vector(instDir),
        topics = Vector(topicsDir),
        erDecisions = Vector(s"$root/er/decisions.jsonl")
      ),
      outputRoot = s"$root/out",
      checkpointDir = s"$root/checkpoints",
      // One shuffle partition keeps the exported file count (and so the fixture size) minimal;
      // it is an operational setting that changes no ID, value or run identity.
      shufflePartitions = 1,
      metricVersion = "metrics-smoke-v1",
      checkpointInterval = 2,
      maxIdentityIterations = 20,
      maxComponentIterations = 20,
      maxCommunityIterations = 20,
      maxCoreIterations = 20,
      representativeWorkLimit = 3,
      pathQueries = Vector(
        PathQuery("boris-dario", m(1, 2), m(3, 2)),
        PathQuery("alma-farid", m(1, 1), m(5, 3))
      ),
      pathSampleSources = 10,
      pathSampleSeed = 7L,
      pathSampleMaxDepth = 4,
      summaryTopK = 3,
      maxPathQueries = 100,
      maxInputFiles = 10000
    )
