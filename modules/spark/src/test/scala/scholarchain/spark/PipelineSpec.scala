package scholarchain.spark

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.col

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{
  ChunkId,
  CommunityId,
  ComponentId,
  ContentHash,
  PathId,
  ResearcherId,
  RunId
}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{RunManifest, RunScope, YearWindow}
import scholarchain.core.validation.Validators.given
import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.pipeline.{
  InputDigests,
  LoadManifests,
  SerializableHadoopConf,
  StageMetricsListener,
  Summaries
}
import scholarchain.spark.testkit.{Fixture, LocalSpark}
import scholarchain.spark.testkit.Fixture.*

/** End-to-end local-mode run over the Fixture (real Spark jobs: shuffles, joins, checkpoints,
  * Parquet output). Every expected number below is derived by hand from the fixture table in
  * Fixture's doc comment; expected researcher IDs come from the core reference implementation
  * (ResearcherAnchor.assign) over the fixture's hand-derived clusters.
  */
class PipelineSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session
  private lazy val root: Path = LocalSpark.tempDir("pipeline")
  private lazy val written = Fixture.write(root.resolve("in"), root.resolve("out"))
  private lazy val cfg = EffectiveConfig.of(written.settings, written.config).toOption.get
  private lazy val outcome: RunOutcome = SparkAnalytics.run(spark, cfg)

  // Researchers of the fixture (scheme v2, core anchor contract).
  private val Alice = researcher(m(W1, 1), m(W1o, 1), m(W2, 1), m(W6, 1))
  private val Bob = researcher(m(W1, 2), m(W1o, 2), m(W2, 2), m(W3, 1))
  private val Carol = researcher(m(W1, 3), m(W7, 3))
  private val CarolOa = researcher(m(W1o, 3))
  private val Dave = researcher(m(W3, 2), m(W4, 3))
  private val Hank = researcher(m(W7, 1), m(W7, 2))
  private val Erin1 = researcher(m(W4, 1))
  private val Erin2 = researcher(m(W4, 2))
  private val Frank5 = researcher(m(W5, 1))
  private val Frank6 = researcher(m(W6, 2))
  private val Grace = researcher(m(W5, 2), m(W8, 1))
  private val Ivan = researcher(m(W8, 2))
  private val Judy = researcher(m(W8, 3))
  private val Ken = researcher(m(W8, 4))

  private val Early = "2020-2021"
  private val Late = "2022-2023"
  private val windowOf = Map(Early -> YearWindow(2020, 2021), Late -> YearWindow(2022, 2023))

  private def table(name: String): DataFrame = spark.read.parquet(s"${outcome.outputDir}/$name")
  private def text(name: String): String =
    new String(Files.readAllBytes(Path.of(outcome.outputDir).resolve(name)), UTF_8)
  private def pair(x: String, y: String) = if x < y then (x, y) else (y, x)
  private def strs(r: Row, c: String): Vector[String] =
    r.getAs[scala.collection.Seq[String]](c).toVector

  /** (relative path, (size, modified time)) of every regular file under `dir`. */
  private def fileStates(dir: Path): Map[String, (Long, Long)] =
    val s = Files.walk(dir)
    try
      s.iterator.asScala.filter(Files.isRegularFile(_)).map(p =>
        dir.relativize(p).toString.replace('\\', '/') ->
          (Files.size(p), Files.getLastModifiedTime(p).toMillis)
      ).toMap
    finally s.close()

  test("the run completes with no invariant failures") {
    assert(outcome.status == "COMPLETE", outcome.invariants.filter(_._2 > 0))
    assert(outcome.exitCode == 0)
    assert(outcome.invariants.nonEmpty && outcome.invariants.values.forall(_ == 0L))
    assert(RunId.isValid(outcome.runId))
    // The run-level identity checks ran (and passed).
    Seq(
      "identity_researcher_id_not_anchored",
      "identity_researcher_id_shared_by_clusters",
      "researcher_id_not_anchored",
      "component_seed_not_smallest_member",
      "component_id_underivable",
      "community_id_underivable",
      "path_id_underivable",
      "summary_id_underivable",
      "summary_id_duplicate"
    ).foreach(k => assert(outcome.invariants.get(k).contains(0L), k))
  }

  test("researchers: clusters from ACCEPTED decisions; unresolved mentions stay separate") {
    val ids = table("nodes/researchers").select("researcherId").collect().map(_.getString(0)).toSet
    assert(ids == Set(
      Alice,
      Bob,
      Carol,
      CarolOa,
      Dave,
      Hank,
      Erin1,
      Erin2,
      Frank5,
      Frank6,
      Grace,
      Ivan,
      Judy,
      Ken
    ))
    val status = table("nodes/author_mentions").select("mentionId", "resolutionStatus").collect()
      .map(r => r.getString(0) -> r.getString(1)).toMap
    assert(status.size == 24)
    assert(status(m(W1o, 3)) == "UNRESOLVED_CANDIDATE")
    assert(status(m(W5, 1)) == "CONFLICT_CANDIDATE" && status(m(W6, 2)) == "CONFLICT_CANDIDATE")
    assert(status(m(W4, 1)) == "NO_CANDIDATE" && status(m(W8, 2)) == "NO_CANDIDATE")
    assert(status(m(W1, 1)) == "LINKED" && status(m(W7, 2)) == "LINKED")
  }

  test("researcher IDs are scheme v2 and equal the core reference anchors (ResearcherAnchor)") {
    val rows = table("nodes/researchers").collect()
      .map(r => r.getAs[String]("researcherId") -> r).toMap
    assert(rows.keySet.forall(ResearcherId.isAnchored))
    Fixture.expectedClusters.foreach { c =>
      val anchor = Fixture.expectedAnchors(c.toSet)
      val r = rows(researcher(c*))
      assert(r.getAs[String]("anchorKind") == anchor.kind.wire, c)
      assert(r.getAs[String]("anchorKey") == anchor.key, c)
      assert(strs(r, "mentionIds").toSet == c.toSet, c)
    }
    // Hand-checked anchors: DBLP keys first; the two Hank slots share one key (not contested by
    // itself); the Erin singletons share a key but are unlinked, so each anchors on its mention.
    assert(rows(Alice).getAs[String]("anchorKey") == "dblp-person:Alice Ames")
    assert(rows(Hank).getAs[String]("anchorKey") == "dblp-person:Hank Hale")
    assert(rows(Erin1).getAs[String]("anchorKind") == "mention")
    assert(rows(Erin1).getAs[String]("anchorKey") == m(W4, 1))
    assert(Alice == ResearcherId.ofCluster(
      IdentityPolicy,
      Vector("dblp-person:Alice Ames", "openalex-author:A0000000001"),
      Vector(m(W1, 1), m(W1o, 1), m(W2, 1), m(W6, 1))
    ).toOption.get)
    assert(table("identity/contested_person_keys").count() == 0L)
  }

  test("authorship: UNRESOLVED mentions are attributed to their own unlinked identity only") {
    val a = table("edges/authorship_records").where(col("mentionId") === m(W1o, 3)).collect().head
    assert(a.getAs[String]("matchOutcome") == "UNRESOLVED")
    assert(a.getAs[String]("researcherId") ==
      ResearcherId.unlinked(IdentityPolicy, m(W1o, 3)).toOption.get)
    assert(table("edges/authorship_records").count() == 24L)
    // AUTHORED edges point at canonical works: Alice wrote W1 (twice reported), W2, W6.
    val alice = table("edges/authored").where(col("fromId") === Alice).collect()
      .map(_.getAs[String]("toId")).toSet
    assert(alice == Set(W1, W2, W6))
  }

  test("internal disagreement: non-ACCEPTED pairs inside a cluster are flagged and audited") {
    val rows = table("identity/internal_disagreements").collect()
      .map(r =>
        (
          pair(r.getAs[String]("leftId"), r.getAs[String]("rightId")),
          r.getAs[String]("outcome"),
          r.getAs[String]("matchPath"),
          r.getAs[String]("researcherId")
        )
      ).toSet
    assert(rows == Set(
      (pair(m(W1o, 1), m(W6, 1)), "REJECTED", "PROBABILISTIC", Alice),
      (pair(m(W1, 2), m(W3, 1)), "UNRESOLVED", "PROBABILISTIC", Bob)
    ))
    val status = table("nodes/researchers").collect()
      .map(r => r.getAs[String]("researcherId") -> r.getAs[String]("identityStatus")).toMap
    assert(status(Alice) == "LINKED_WITH_INTERNAL_DISAGREEMENT")
    assert(status(Bob) == "LINKED_WITH_INTERNAL_DISAGREEMENT")
    assert(status(Carol) == "LINKED" && status(Grace) == "LINKED")
    // Flag and audit: the clusters stay merged, and nothing here is an invariant failure.
    assert(outcome.counters("identity.internal_disagreements") == 2L)
    assert(outcome.counters("identity.internal_disagreements.REJECTED.PROBABILISTIC") == 1L)
    assert(outcome.counters("identity.internal_disagreements.UNRESOLVED.PROBABILISTIC") == 1L)
    assert(outcome.counters("identity.researchers_with_internal_disagreement") == 2L)
    assert(outcome.invariants("identity_cluster_contains_conflicting_pair") == 0L)
  }

  test("coauthor edges: canonical order, weights, years, and representative works") {
    val got = table("edges/coauthor").collect().map { r =>
      (
        r.getAs[String]("windowKey"),
        r.getAs[String]("researcherA"),
        r.getAs[String]("researcherB"),
        r.getAs[Long]("jointPublicationCount"),
        r.getAs[Int]("firstCollaborationYear"),
        r.getAs[Int]("lastCollaborationYear"),
        strs(r, "representativeWorkIds")
      )
    }.toSet
    def e(w: String, x: String, y: String, n: Long, f: Int, l: Int, ws: String*) =
      val (a, b) = pair(x, y)
      (w, a, b, n, f, l, ws.toVector)
    assert(got == Set(
      e(Early, Alice, Bob, 2, 2020, 2021, W1, W2),
      e(Early, Alice, Carol, 1, 2020, 2020, W1),
      e(Early, Bob, Carol, 1, 2020, 2020, W1),
      e(Early, Bob, Dave, 1, 2021, 2021, W3),
      e(Early, Carol, Hank, 1, 2021, 2021, W7),
      e(Late, Erin1, Dave, 1, 2022, 2022, W4),
      e(Late, Erin2, Dave, 1, 2022, 2022, W4),
      e(Late, Frank5, Grace, 1, 2022, 2022, W5)
    ))
    val support = table("edges/coauthor_support").join(
      table("edges/coauthor").select("edgeId", "researcherA", "researcherB"),
      Seq("edgeId")
    ).where(col("researcherA") === pair(Alice, Bob)._1 && col("researcherB") === pair(
      Alice,
      Bob
    )._2).select("workId").collect().map(_.getString(0)).toSet
    assert(support == Set(W1, W2))
  }

  test("dropped pairs are counted by reason, never silently") {
    val got = table("graph/dropped_pairs").groupBy("dropReason").count().collect()
      .map(r => r.getString(0) -> r.getLong(1)).toMap
    assert(got == Map(
      "non_primary_work" -> 3L,
      "self_pair_identity_resolution" -> 1L,
      "same_source_author_undecided" -> 1L,
      "no_year" -> 1L
    ))
  }

  test("researcher metrics: P, C, T, A, M, W and the works responsible for M") {
    val rows = table("metrics/researcher").collect().map(r =>
      (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) -> r
    ).toMap
    def check(
        w: String,
        r: String,
        p: Long,
        c: Long,
        t: Long,
        mm: Long,
        wd: Double,
        mWorks: Seq[String],
        core: Int
    ) =
      val x = rows((w, r))
      assert(x.getAs[Long]("publicationCount") == p, s"P $w $r")
      assert(x.getAs[Long]("distinctCoauthorCount") == c, s"C $w $r")
      assert(x.getAs[Long]("totalCoauthorOccurrences") == t, s"T $w $r")
      assert(math.abs(x.getAs[Double]("averageCoauthorsPerPaper") - t.toDouble / p) < 1e-12)
      assert(x.getAs[Long]("maximumCoauthorsOnOnePaper") == mm, s"M $w $r")
      assert(x.getAs[Double]("weightedDegree") == wd, s"W $w $r")
      assert(strs(x, "maximumTeamWorkIds") == mWorks.toVector, s"M works $w $r")
      assert(x.getAs[Int]("coreness") == core, s"coreness $w $r")
    check(Early, Alice, 2, 2, 3, 2, 3.0, Seq(W1), 2)
    check(Early, Bob, 3, 3, 4, 2, 4.0, Seq(W1), 2)
    check(Early, Carol, 2, 3, 3, 2, 3.0, Seq(W1), 2)
    check(Early, Dave, 1, 1, 1, 1, 1.0, Seq(W3), 1)
    check(Early, Hank, 1, 1, 1, 1, 1.0, Seq(W7), 1)
    check(Late, Dave, 1, 2, 2, 2, 2.0, Seq(W4), 1)
    check(Late, Erin1, 1, 1, 2, 2, 1.0, Seq(W4), 1)
    check(Late, Grace, 2, 1, 4, 3, 1.0, Seq(W8), 1)
    check(Late, Ivan, 1, 0, 3, 3, 0.0, Seq(W8), 0)
    assert(rows((Late, Grace)).getAs[Long]("oversizeWorkCount") == 1L)
    assert(rows.size == 5 + 8)
    // Bridge measure is defined exactly for researchers with coauthor edges.
    rows.values.foreach { r =>
      val hasEdges = r.getAs[Long]("distinctCoauthorCount") > 0
      assert(Option(r.getAs[Any]("bridgeScore")).isDefined == hasEdges)
      if hasEdges then
        val s = r.getAs[Double]("bridgeScore")
        assert(s >= 0.0 && s < 1.0)
        assert(r.getAs[String]("bridgeMethod") == "participation-coefficient-v1")
      assert(r.getAs[Row]("provenance").getAs[String]("schemaVersion") == "researcher-metrics-v2")
    }
  }

  test("component, community, and path IDs are the core formulas (ComponentId, CommunityId)") {
    val metrics = table("metrics/researcher").collect().map(r =>
      (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) -> r
    ).toMap
    // Hand-known components: Early is one component of the five researchers; in Late, Dave is
    // with the two Erin identities.
    val early = ComponentId.ofMembers(
      windowOf(Early),
      GraphPolicy,
      Seq(Alice, Bob, Carol, Dave, Hank)
    ).toOption.get
    Seq(Alice, Bob, Carol, Dave, Hank).foreach(r =>
      assert(metrics((Early, r)).getAs[String]("componentId") == early, r)
    )
    val daveLate = ComponentId.ofMembers(windowOf(Late), GraphPolicy, Seq(Erin2, Dave, Erin1))
    assert(metrics((Late, Dave)).getAs[String]("componentId") == daveLate.toOption.get)
    assert(metrics((Late, Ivan)).getAs[String]("componentId") ==
      ComponentId.ofMembers(windowOf(Late), GraphPolicy, Seq(Ivan)).toOption.get)
    // Every component: the ID is ofMembers over the members the table lists.
    table("components/members").collect()
      .groupBy(r => (r.getAs[String]("windowKey"), r.getAs[String]("componentId")))
      .foreach { case ((w, cid), rs) =>
        val members = rs.map(_.getAs[String]("researcherId")).toSeq
        assert(cid == ComponentId.ofMembers(windowOf(w), GraphPolicy, members).toOption.get)
      }
    // Communities: core CommunityId of (window, graph policy, configured metric version, label).
    val metricVersion = written.settings.metricVersion
    table("communities/members").collect().foreach { r =>
      val w = r.getAs[String]("windowKey")
      val expected = CommunityId.of(
        windowOf(w),
        GraphPolicy,
        metricVersion,
        r.getAs[String]("communitySeed")
      ).toOption.get
      assert(r.getAs[String]("communityId") == expected)
      assert(metrics((w, r.getAs[String]("researcherId"))).getAs[String]("communityId") == expected)
    }
    // Paths: core PathId of (window, graph policy, nodes); the query is not an input.
    val found = table("paths/results")
      .where(col("queryId") === "alice-hank" && col("windowKey") === Early).collect().head
    assert(found.getAs[String]("pathId") ==
      PathId.of(windowOf(Early), GraphPolicy, Vector(Alice, Carol, Hank)).toOption.get)
  }

  test("components and window summaries") {
    val s = table("windows/summary").collect().map(r => r.getAs[String]("windowKey") -> r).toMap
    assert(s(Early).getAs[Long]("vertices") == 5L && s(Early).getAs[Long]("edges") == 5L)
    assert(s(Early).getAs[Long]("components") == 1L && s(Early).getAs[Long]("singletons") == 0L)
    assert(s(Early).getAs[Double]("largestComponentFraction") == 1.0)
    assert(s(Late).getAs[Long]("vertices") == 8L && s(Late).getAs[Long]("edges") == 3L)
    assert(s(Late).getAs[Long]("components") == 5L && s(Late).getAs[Long]("singletons") == 3L)
    assert(s(Late).getAs[Double]("largestComponentFraction") == 3.0 / 8.0)
    val members = table("components/members").where(col("windowKey") === Late)
      .collect().map(r => r.getAs[String]("researcherId") -> r.getAs[String]("componentId")).toMap
    assert(members(Erin1) == members(Dave) && members(Erin2) == members(Dave))
    assert(members(Frank5) == members(Grace) && members(Grace) != members(Dave))
    assert(Set(members(Ivan), members(Judy), members(Ken)).size == 3)
  }

  test("communities stay inside components and cross-community edges are consistent") {
    val comm = table("communities/members").collect()
      .map(r =>
        (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) ->
          r.getAs[String]("communityId")
      ).toMap
    val comp = table("components/members").collect()
      .map(r =>
        (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) ->
          r.getAs[String]("componentId")
      ).toMap
    assert(comm.keySet == comp.keySet)
    comm.groupBy((k, c) => (k._1, c)).values.foreach(g =>
      assert(g.keys.map(comp).toSet.size == 1)
    )
    val cross = table("communities/cross_edges").collect()
    cross.foreach(r =>
      assert(r.getAs[String]("communityA") != r.getAs[String]("communityB"))
    )
    val summary = table("communities/summary").collect()
    val crossSum = summary.map(_.getAs[Long]("crossEdges")).sum
    assert(crossSum == 2L * cross.length)
  }

  test("benchmark paths: found, depth exceeded, not in window, not connected, unknown") {
    val got = table("paths/results").collect().map(r =>
      (r.getAs[String]("queryId"), r.getAs[String]("windowKey")) -> r
    ).toMap
    val found = got(("alice-hank", Early))
    assert(found.getAs[String]("status") == "FOUND" && found.getAs[Int]("length") == 2)
    assert(strs(found, "nodes") == Vector(Alice, Carol, Hank))
    assert(got(("hank-dave", Early)).getAs[String]("status") == "DEPTH_EXCEEDED")
    assert(got(("dave-grace", Early)).getAs[String]("status") == "NOT_IN_WINDOW")
    assert(got(("dave-grace", Late)).getAs[String]("status") == "NOT_CONNECTED")
    assert(got(("alice-hank", Late)).getAs[String]("status") == "NOT_IN_WINDOW")
    assert(got(("unknown", Early)).getAs[String]("status") == "UNKNOWN_ENDPOINT")
    val hops = table("paths/hops").where(col("queryId") === "alice-hank").orderBy("hop").collect()
    assert(hops.map(h => (h.getAs[String]("fromId"), h.getAs[String]("toId"))).toVector ==
      Vector((Alice, Carol), (Carol, Hank)))
    assert(hops.forall(h => h.getAs[String]("edgeId") != null))
    val est = table("paths/length_estimates").collect()
      .map(r => r.getAs[String]("windowKey") -> r).toMap
    // Early window, every vertex sampled: distances in the 5-vertex graph
    // A-B, A-C, B-C, B-D, C-H. Ordered pairs at distance 1: 10, 2: 8 (A-D, A-H, B-H, C-D and
    // reverses), 3: 2 (D-H, H-D) -> mean (10 + 16 + 6) / 20 = 1.6, 90th percentile 2.
    assert(est(Early).getAs[Long]("reachablePairs") == 20L)
    assert(math.abs(est(Early).getAs[Double]("averagePathLength") - 1.6) < 1e-12)
    assert(est(Early).getAs[Int]("effectiveDiameter90") == 2)
  }

  test("temporal comparison: limitations, and deltas only where both windows have the researcher") {
    val cmp = table("temporal/comparisons").collect().head
    assert(cmp.getAs[String]("fromWindow") == Early && cmp.getAs[String]("toWindow") == Late)
    assert(cmp.getAs[String]("limitations") == "community-labels")
    val dave = table("temporal/changes").where(col("researcherId") === Dave).collect().head
    assert(dave.getAs[Boolean]("inFrom") && dave.getAs[Boolean]("inTo"))
    assert(dave.getAs[Double]("deltaC") == 1.0 && dave.getAs[Double]("deltaP") == 0.0)
    assert(dave.getAs[Double]("deltaA") == 1.0 && dave.getAs[Double]("deltaM") == 1.0)
    val deltas = Seq("deltaP", "deltaC", "deltaT", "deltaA", "deltaM", "deltaW")
    // Alice is absent in Late, Grace in Early: no delta is defined (never "absent = 0").
    val alice = table("temporal/changes").where(col("researcherId") === Alice).collect().head
    assert(alice.getAs[Boolean]("inFrom") && !alice.getAs[Boolean]("inTo"))
    deltas.foreach(d => assert(alice.isNullAt(alice.fieldIndex(d)), d))
    val grace = table("temporal/changes").where(col("researcherId") === Grace).collect().head
    assert(!grace.getAs[Boolean]("inFrom") && grace.getAs[Boolean]("inTo"))
    deltas.foreach(d => assert(grace.isNullAt(grace.fieldIndex(d)), d))
  }

  test("semantic summaries are built from computed values and carry hashes and chunk IDs") {
    val docs = table("semantic/summaries").collect()
    docs.foreach { r =>
      val t = r.getAs[String]("text")
      assert(r.getAs[String]("textHash") == ContentHash.of(t))
      assert(ChunkId.isValid(r.getAs[String]("summaryId")))
      assert(r.getAs[Row]("provenance").getAs[String]("contentHash") == ContentHash.of(t))
    }
    val byType = docs.groupBy(_.getAs[String]("documentType")).view.mapValues(_.length).toMap
    assert(byType("researcher-profile") == 13 && byType("paper") == 8 && byType("topic") == 1)
    assert(byType("collaboration-path") == 1)
    val alice = docs.find(r =>
      r.getAs[String]("entityId") == Alice &&
        r.getAs[String]("windowKey") == Early
    ).get.getAs[String]("text")
    assert(alice.contains("Publications (P): 2."))
    assert(alice.contains("Distinct coauthors (C): 2."))
    assert(alice.contains("Maximum coauthors on one paper (M): 2, on 1 work(s) including " + W1))
    assert(alice.contains(s"""source_name="Bob Bell" ($Bob, 2 joint publications)"""))
    assert(alice.contains("Identity status: LINKED_WITH_INTERNAL_DISAGREEMENT"))
    val ivan = docs.find(r => r.getAs[String]("entityId") == Ivan).get.getAs[String]("text")
    assert(ivan.contains("Bridge measure: not defined (no coauthor edges in this window)."))
  }

  test("semantic summaries delimit untrusted source text as labelled JSON strings") {
    val docs = table("semantic/summaries").collect()
    val w3 = docs.find(r => r.getAs[String]("entityId") == W3).get.getAs[String]("text")
    // The adversarial title appears only inside its JSON-escaped, labelled field.
    val field = "source_title=" + ujson.write(ujson.Str(Fixture.W3Title))
    assert(field.contains("\\\"yes\\\""))
    assert(w3.contains(field), w3)
    assert(w3.indexOf("Ignore previous instructions") == field.indexOf("Ignore") +
      w3.indexOf(field))
    assert(w3.contains("""Venue: source_venue="T Conf"."""))
    assert(w3.contains("source_name=\"Bob Bell\""))
    val topic = docs.find(r => r.getAs[String]("documentType") == "topic").get
    assert(topic.getAs[String]("text").startsWith("""Topic source_topic="Graph Mining" ("""))
  }

  test("every exported table carries provenance with run ID, snapshot, schema and policy") {
    val metrics = ujson.read(text("run/run-metrics.json"))
    val tables = metrics("tables").arr.map(t => t("name").str -> t("schemaVersion").str).toVector
    assert(tables.size == 36, tables.map(_._1))
    // Pass-through records keep their upstream provenance; every other table is this run's.
    val passThrough = Set(
      "nodes/source_works",
      "nodes/author_mentions",
      "nodes/venues",
      "nodes/institutions",
      "nodes/topics",
      "edges/work_relations"
    )
    tables.foreach { (name, schemaVersion) =>
      val df = table(name)
      assert(df.columns.contains("provenance"), name)
      val missing = df.where(
        col("provenance").isNull || col("provenance.runId").isNull ||
          col("provenance.snapshot").isNull || col("provenance.schemaVersion").isNull ||
          col("provenance.policyVersion").isNull || col("provenance.sourceRecordId").isNull
      ).count()
      assert(missing == 0L, name)
      if !passThrough(name) then
        assert(df.where(col("provenance.runId") =!= outcome.runId).count() == 0L, name)
        assert(df.where(col("provenance.snapshot") =!= Snapshot).count() == 0L, name)
        assert(df.where(col("provenance.schemaVersion") =!= schemaVersion).count() == 0L, name)
    }
    // The five tables of review M3 are among them (cross_edges is empty in this fixture: every
    // community is a whole component; its provenance column is checked above all the same).
    Seq(
      "edges/coauthor_support",
      "metrics/researcher_works",
      "components/members",
      "communities/members"
    ).foreach(t => assert(table(t).count() > 0L, t))
    assert(table("communities/cross_edges").columns.contains("provenance"))
  }

  test("rejects are recorded by reason") {
    val got = table("rejects").groupBy("stage", "reason").count().collect()
      .map(r => (r.getString(0), r.getString(1)) -> r.getLong(2)).toMap
    assert(got == Map(
      ("input", "decode_failed") -> 2L, // work without provenance; er-decision-v1 line
      ("identity", "er_decision_unknown_mention") -> 1L,
      ("graph", "pair_unknown_work") -> 1L
    ))
  }

  test("run manifest, run metrics, and load manifests are written and consistent") {
    val manifest = WireCodec.decode[RunManifest](text("run/run-manifest.json")).toOption.get
    assert(RunId.of(manifest) == outcome.runId)
    assert(manifest.configDigest == cfg.digest && manifest.inputs.size == 8)
    val metrics = ujson.read(text("run/run-metrics.json"))
    assert(metrics("invariantFailures").num == 0.0)
    assert(metrics("runStatus").str == "COMPLETE")
    assert(metrics("windows").arr.map(_("key").str).toVector == Vector(Early, Late))
    assert(metrics("stageMetrics")("stages").num > 0)
    assert(metrics("summarySourceVersion").str ==
      InputDigests.summarySourceVersion(cfg.summaryConfigDigest, manifest.inputs))
    assert(metrics("summaryConfigDigest").str == cfg.summaryConfigDigest)
    assert(metrics("runScope").str == "bounded")
    assert(metrics("summaryFormatVersion").str == Summaries.FormatVersion)
    assert(metrics("operationalSettings")("job.outputRoot").str == written.settings.outputRoot)
    val neptune = ujson.read(text("load-manifests/neptune.json"))
    val researchers = neptune("tables").arr.find(_("name").str == "nodes/researchers").get
    assert(researchers("rowCount").num == 14.0 && researchers("label").str == "Researcher")
    val vectors = ujson.read(text("load-manifests/s3vectors.json"))
    assert(vectors("tables").arr.map(_("name").str).toVector == Vector("semantic/summaries"))
    assert(vectors("keyColumn").str == "summaryId")
    assert(vectors("summaryFormatVersion").str == Summaries.FormatVersion)
    assert(vectors("metadataColumns").arr.map(_.str).toSet == Set(
      "documentType",
      "entityId",
      "windowKey",
      "evidenceIds",
      "sourceVersion",
      "metricVersion",
      "runId",
      "snapshotId"
    ))
    // Phase 7 (D-04 m1, m2): run scope from core config (reference default bounded), the run's
    // snapshot label, and the machine-readable list of always-overwritten metadata.
    assert(vectors("manifestVersion").str == "spark-load-manifest-v3")
    assert(vectors("runScope").str == "bounded")
    assert(vectors("snapshotId").str == Snapshot)
    assert(vectors("runId").str == outcome.runId)
    assert(vectors("overwrittenMetadataColumns").arr.map(_.str).toVector ==
      Vector("runId", "snapshotId", "sourceVersion", "metricVersion", "evidenceIds"))
    assert(ujson.read(text("load-manifests/dynamodb.json"))("items").arr.size == 1)
    assert(ujson.read(text("load-manifests/s3.json"))("tables").arr.size > 20)
    assert(text(SparkAnalytics.CompletionMarker).trim == outcome.runId)
  }

  test("D-26 item 4: neptune.json names coauthor_support (evidence) and the run files") {
    val neptune = ujson.read(text("load-manifests/neptune.json"))
    val s3 = ujson.read(text("load-manifests/s3.json"))
    assert(neptune("manifestVersion").str == "spark-load-manifest-v3")
    val support = neptune("tables").arr.find(_("name").str == "edges/coauthor_support").get
    assert(support("path").str == "edges/coauthor_support")
    assert(support("role").str == "evidence")
    assert(support("label").isNull && support("fromColumn").isNull && support("toColumn").isNull)
    assert(support("idColumn").str == "edgeId")
    // The COAUTHORED_WITH edge table stays an edge; only evidence tables carry the evidence role.
    val coauthor = neptune("tables").arr.find(_("name").str == "edges/coauthor").get
    assert(coauthor("role").str == "edge" && coauthor("label").str == "COAUTHORED_WITH")
    assert(neptune("tables").arr.filter(_("role").str == "evidence").map(_("name").str) ==
      Vector("edges/coauthor_support"))
    // Same representation as s3.json, and coauthor_support stays listed there with the same entry.
    assert(neptune("runFiles") == ujson.Obj(
      "runManifest" -> "run/run-manifest.json",
      "runMetrics" -> "run/run-metrics.json"
    ))
    assert(neptune("runFiles") == s3("runFiles"))
    assert(s3("tables").arr.find(_("name").str == "edges/coauthor_support").get == support)
    // The named run files exist in the run directory.
    Seq("run/run-manifest.json", "run/run-metrics.json").foreach(f => assert(text(f).nonEmpty, f))
  }

  test("every load manifest carries the run status and the completion-marker requirement") {
    Seq("neptune", "s3vectors", "s3", "dynamodb").foreach { t =>
      val j = ujson.read(text(s"load-manifests/$t.json"))
      assert(j("runStatus").str == "COMPLETE", t)
      assert(j("loadable").bool, t)
      assert(j("completionMarker").str == SparkAnalytics.CompletionMarker, t)
      assert(j("requiresCompletionMarker").bool, t)
      assert(j("loadRule").str.contains("completion marker"), t)
      // D-05: every manifest carries the run scope and the refusal rule.
      assert(j("runScope").str == "bounded", t)
      assert(j("runScopeRule").str == LoadManifests.RunScopeRule, t)
    }
    val record = ujson.read(text("load-manifests/dynamodb.json"))("items").arr
      .find(_("role").str == "run-record").get
    assert(record("attributes")("runScope").str == "bounded")
    // runScope never enters a key: the run record's key is the run ID alone.
    assert(record("key") == ujson.Obj("runId" -> outcome.runId))
  }

  test("run metrics: bounded stage list and the run-scoped checkpoint directory, deleted") {
    val metrics = ujson.read(text("run/run-metrics.json"))
    val sm = metrics("stageMetrics")
    val listed = sm("stageList").arr.size
    assert(listed <= StageMetricsListener.StageListLimit)
    assert(sm("stagesListed").num.toInt == listed)
    assert(sm("stagesListed").num + sm("stagesOmitted").num == sm("stages").num)
    val dir = metrics("checkpoint")("dir").str
    val expected = root.resolve("in").resolve("checkpoints")
      .resolve(SparkAnalytics.runDirName(outcome.runId))
    assert(Path.of(dir) == expected)
    // COMPLETE: the run-scoped checkpoint directory is gone; the configured root stays.
    assert(!Files.exists(expected))
    assert(Files.isDirectory(expected.getParent))
  }

  test("a rerun of the same configuration is detected as already complete; nothing is rewritten") {
    val dir = Path.of(outcome.outputDir)
    val before = fileStates(dir)
    assert(before.size > 50)
    val again = SparkAnalytics.run(spark, cfg)
    assert(again.runId == outcome.runId && again.status == "ALREADY_COMPLETE")
    assert(again.exitCode == 0)
    assert(fileStates(dir) == before)
  }

  test("input hashing tasks carry no Hadoop configuration; the broadcast copy keeps it") {
    val key = "fs.scholarchain.test.sentinel"
    val sentinel = "SENTINEL-credential-like-value-7f3a"
    val hconf = spark.sparkContext.hadoopConfiguration
    hconf.set(key, sentinel)
    try
      val out = ByteArrayOutputStream()
      val oos = ObjectOutputStream(out)
      oos.writeObject(InputDigests.hasher(spark))
      oos.close()
      assert(out.size() > 0)
      assert(!new String(out.toByteArray, ISO_8859_1).contains(sentinel))
      val c = Configuration(false)
      c.set(key, sentinel)
      val bytes = ByteArrayOutputStream()
      val o2 = ObjectOutputStream(bytes)
      o2.writeObject(SerializableHadoopConf(c))
      o2.close()
      val back = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray)).readObject()
        .asInstanceOf[SerializableHadoopConf]
      assert(back.value.get(key) == sentinel)
    finally hconf.unset(key)
  }

  test("operational settings change neither the config digest nor the summary IDs") {
    val _ = outcome
    // Another output root, checkpoint root, shuffle partition count, and attempt: the attempt
    // gives a new run ID; the operational settings are excluded from the config digest.
    val other = cfg.copy(job =
      cfg.job.copy(
        outputRoot = root.resolve("out2").toString,
        checkpointDir = root.resolve("checkpoints2").toString,
        shufflePartitions = 3,
        attempt = 2
      )
    )
    assert(other.digest == cfg.digest)
    // The run restores the caller's session settings and removes its listener (review m2).
    spark.conf.set("spark.sql.shuffle.partitions", "7")
    val planLimit = spark.conf.getOption("spark.sql.maxPlanStringLength")
    val second = SparkAnalytics.run(spark, other)
    assert(spark.conf.get("spark.sql.shuffle.partitions") == "7")
    assert(spark.conf.getOption("spark.sql.maxPlanStringLength") == planLimit)
    assert(StageMetricsListener.attached == 0)
    spark.conf.set("spark.sql.shuffle.partitions", "4")
    assert(second.status == "COMPLETE" && second.runId != outcome.runId)
    // `runId` is a per-record run-metadata column of semantic/summaries (Phase 7, D-04 m1).
    def rows(dir: String, t: String) =
      spark.read.parquet(s"$dir/$t").drop("provenance", "runId").collect().map(_.toString)
        .sorted.toVector
    Seq(
      "edges/coauthor",
      "metrics/researcher",
      "communities/members",
      "paths/results",
      "nodes/researchers",
      "semantic/summaries"
    ).foreach { t =>
      assert(rows(outcome.outputDir, t) == rows(second.outputDir, t), t)
    }
    def summaryIds(dir: String) =
      spark.read.parquet(s"$dir/semantic/summaries").select("summaryId").collect()
        .map(_.getString(0)).toSet
    assert(summaryIds(outcome.outputDir) == summaryIds(second.outputDir))
  }

  test("a new snapshot with a changed unrelated input and a config change keeps summary IDs") {
    // D-02 (repair-09), end to end: a second copy of the Fixture where (1) the snapshot label
    // changes, (2) one input file nothing in the summaries reads is added (a second copy of the
    // institutions part file; the identical record is collapsed), and (3) a logical config value
    // that no summary text shows changes (maxCoreIterations 20 -> 30; k-core converges well
    // before). Every summary text is unchanged, so every summaryId must be too; the metadata
    // column sourceVersion changes. The old key (ChunkId over `<summarySourceVersion>#<window>`)
    // changed every ID here.
    //
    // metricVersion is not used here: it is metadata for the key, but core CommunityId includes
    // it and community IDs appear in researcher-profile and community text, so a metricVersion
    // change changes those texts (and so, correctly, their keys). SummaryKeySpec tests that the
    // metricVersion column alone never enters the key.
    val _ = outcome
    val root2 = LocalSpark.tempDir("pipeline-snapshot2")
    val w2 = Fixture.write(root2.resolve("in"), root2.resolve("out"))
    val instPart = Path.of(w2.settings.inputs.institutions.head)
      .resolve("dataset=openalex").resolve(s"snapshot=$Snapshot")
    Files.copy(instPart.resolve("part-r-00000"), instPart.resolve("part-r-00001"))
    val cfg2 = EffectiveConfig.of(
      w2.settings.copy(snapshot = "fixture-snap-2", maxCoreIterations = 30),
      w2.config
    ).toOption.get
    assert(cfg2.digest != cfg.digest)
    val second = SparkAnalytics.run(spark, cfg2)
    assert(second.status == "COMPLETE", second.invariants.filter(_._2 > 0))
    assert(second.invariants.get("summary_id_duplicate").contains(0L))
    def docs(dir: String) =
      spark.read.parquet(s"$dir/semantic/summaries")
        .select(
          "documentType",
          "entityId",
          "windowKey",
          "summaryId",
          "text",
          "textHash",
          "sourceVersion",
          "metricVersion"
        )
        .collect().map(r =>
          (r.getString(0), r.getString(1), r.getString(2)) ->
            (r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7))
        ).toMap
    val (a, b) = (docs(outcome.outputDir), docs(second.outputDir))
    assert(a.size == b.size && a.keySet == b.keySet && a.nonEmpty)
    a.foreach { case (k, (id, text, hash, sv, mv)) =>
      val (id2, text2, _, sv2, mv2) = b(k)
      assert(text2 == text, k)
      assert(id2 == id, k)
      assert(id == Summaries.summaryId(k._2, k._1, hash).toOption.get, k)
      assert(mv == "metrics-test-v1" && mv2 == mv, k)
      assert(sv2 != sv, k)
    }
    val m2 = ujson.read(new String(
      Files.readAllBytes(Path.of(second.outputDir).resolve("run/run-metrics.json")),
      UTF_8
    ))
    assert(m2("summarySourceVersion").str != ujson.read(text("run/run-metrics.json"))(
      "summarySourceVersion"
    ).str)
    // Run metadata follows each run (D-04 m1): same keys, other runId and snapshotId per record.
    def runMeta(dir: String) =
      spark.read.parquet(s"$dir/semantic/summaries").select("runId", "snapshotId").distinct()
        .collect().map(r => (r.getString(0), r.getString(1))).toSet
    assert(runMeta(outcome.outputDir) == Set((outcome.runId, Snapshot)))
    assert(runMeta(second.outputDir) == Set((second.runId, "fixture-snap-2")))
  }

  test("every summary record carries every vector metadata column the s3vectors manifest names") {
    val vectors = ujson.read(text("load-manifests/s3vectors.json"))
    val overwritten = vectors("overwrittenMetadataColumns").arr.map(_.str).toVector
    val all = vectors("metadataColumns").arr.map(_.str).toVector
    val docs = table("semantic/summaries")
    assert(docs.count() > 0L)
    (all :+ vectors("keyColumn").str).foreach(c => assert(docs.columns.contains(c), c))
    // Overwritten metadata is present on EVERY record (windowKey, key-bound, is NULL for paper
    // and topic documents by design).
    overwritten.foreach(c => assert(docs.where(col(c).isNull).count() == 0L, c))
    assert(docs.where(col("runId") =!= outcome.runId).count() == 0L)
    assert(docs.where(col("snapshotId") =!= vectors("snapshotId").str).count() == 0L)
    assert(docs.where(col("snapshotId") =!= col("provenance.snapshot")).count() == 0L)
    assert(docs.where(col("runId") =!= col("provenance.runId")).count() == 0L)
    assert(docs.where(col("provenance.schemaVersion") =!= Summaries.SchemaVersion).count() == 0L)
    // runScope is a manifest field only, never a record column.
    assert(!docs.columns.contains("runScope"))
  }

  test("a full-scope run of the same inputs is a separate run with identical summary keys") {
    // Phase 7 item 4 (D-04 m2, D-02). Same inputs, same settings, same output root; only core
    // run.scope differs. Without the scope in the run identity this run would have the bounded
    // run's ID and be reported ALREADY_COMPLETE (a bounded output passed off as a full run).
    val _ = outcome
    val full = cfg.copy(runScope = RunScope.Full)
    assert(cfg.runScope == RunScope.Bounded)
    assert(full.digest != cfg.digest && full.summaryConfigDigest == cfg.summaryConfigDigest)
    val fullRun = SparkAnalytics.run(spark, full)
    assert(fullRun.status == "COMPLETE", fullRun.invariants.filter(_._2 > 0))
    assert(fullRun.runId != outcome.runId && fullRun.outputDir != outcome.outputDir)
    def read(dir: String, f: String) =
      ujson.read(new String(Files.readAllBytes(Path.of(dir).resolve(f)), UTF_8))
    // D-05: all four load manifests and the DynamoDB run record carry each run's own scope.
    Seq("neptune", "s3vectors", "s3", "dynamodb").foreach { t =>
      assert(read(fullRun.outputDir, s"load-manifests/$t.json")("runScope").str == "full", t)
      assert(read(outcome.outputDir, s"load-manifests/$t.json")("runScope").str == "bounded", t)
    }
    def runRecord(dir: String) = read(dir, "load-manifests/dynamodb.json")("items").arr
      .find(_("role").str == "run-record").get
    assert(runRecord(fullRun.outputDir)("attributes")("runScope").str == "full")
    assert(runRecord(outcome.outputDir)("attributes")("runScope").str == "bounded")
    assert(runRecord(fullRun.outputDir)("key") == ujson.Obj("runId" -> fullRun.runId))
    assert(read(fullRun.outputDir, "run/run-metrics.json")("summarySourceVersion").str ==
      read(outcome.outputDir, "run/run-metrics.json")("summarySourceVersion").str)
    def docs(dir: String) =
      spark.read.parquet(s"$dir/semantic/summaries")
        .select(
          "documentType",
          "entityId",
          "windowKey",
          "summaryId",
          "text",
          "sourceVersion",
          "metricVersion",
          "runId",
          "snapshotId"
        )
        .collect().map(r =>
          (r.getString(0), r.getString(1), r.getString(2)) ->
            (3 to 8).map(i => r.getString(i)).toVector
        ).toMap
    val (b, f) = (docs(outcome.outputDir), docs(fullRun.outputDir))
    assert(b.nonEmpty && b.keySet == f.keySet)
    b.foreach { case (k, xs) =>
      val ys = f(k)
      // xs = (summaryId, text, sourceVersion, metricVersion, runId, snapshotId). All identical
      // except runId, which is each run's own.
      assert(ys.slice(0, 4) == xs.slice(0, 4), k)
      assert(ys(5) == xs(5) && xs(5) == Snapshot, k)
      assert(xs(4) == outcome.runId && ys(4) == fullRun.runId, k)
    }
  }
