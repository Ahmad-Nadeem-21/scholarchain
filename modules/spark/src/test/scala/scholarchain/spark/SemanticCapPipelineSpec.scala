package scholarchain.spark

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.functions.{col, input_file_name}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.spark.config.{EffectiveConfig, SparkJobSettings}
import scholarchain.spark.testkit.{Fixture, LocalSpark}
import scholarchain.spark.testkit.Fixture.*

/** FIXTURE (not real data): end-to-end local runs over the Fixture graph for the Phase 15 evidence
  * additions: the per-type semantic cap, `run/run-stats.json` (M1, M9) and
  * `run/known-neighbours.json` (M3).
  *
  * Hand-derived numbers (window metrics are PipelineSpec's): per researcher, (window, P, C, W):
  * {{{
  *   Bob    Early 3 3 4     Alice Early 2 2 3     Carol Early 2 3 3     Hank  Early 1 1 1
  *   Dave   Early 1 1 1, Late 1 2 2               Erin1/Erin2/Frank5  Late 1 1 1
  *   Grace  Late 2 1 1      Ivan/Judy/Ken  Late 1 0 0
  * }}}
  * Researcher order = (sum W desc, sum P desc, researcherId): Bob (4, 3); Alice, Carol, Dave (3, 2
  * each, by ID); Grace (1, 2); Hank, Erin1, Erin2, Frank5 (1, 1); Ivan, Judy, Ken (0, 1). 12
  * researchers have 13 profile rows (Dave has two).
  *
  * Graph counts: COAUTHORED_WITH rows 8 (Early 5 with joint publications 2+1+1+1+1 = 6; Late 3 with
  * 3), 8 distinct pairs, active researchers Early 5 and Late 8, 14 Researcher nodes, 8 Work nodes.
  *
  * Capped run (profile 1, paper 2, community 1, topic 1, path 1): the single kept researcher is Bob
  * (Early). Kept papers: those with a kept author, ordered by ID: W1, W2 (W3 is cut). The kept
  * community is Bob's Early community. The topic (on W1, W2) and the one found path stay.
  */
class SemanticCapPipelineSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session

  private val Alice = researcher(m(W1, 1), m(W1o, 1), m(W2, 1), m(W6, 1))
  private val Bob = researcher(m(W1, 2), m(W1o, 2), m(W2, 2), m(W3, 1))
  private val Carol = researcher(m(W1, 3), m(W7, 3))
  private val Dave = researcher(m(W3, 2), m(W4, 3))
  private val Hank = researcher(m(W7, 1), m(W7, 2))
  private val Erin1 = researcher(m(W4, 1))
  private val Erin2 = researcher(m(W4, 2))
  private val Frank5 = researcher(m(W5, 1))
  private val Grace = researcher(m(W5, 2), m(W8, 1))
  private val Ivan = researcher(m(W8, 2))
  private val Judy = researcher(m(W8, 3))
  private val Ken = researcher(m(W8, 4))
  private val Early = "2020-2021"
  private val Late = "2022-2023"

  /** researcher -> (window, P, C, W) rows, by hand. */
  private val hand: Map[String, Vector[(String, Long, Long, Double)]] = Map(
    Bob -> Vector((Early, 3L, 3L, 4.0)),
    Alice -> Vector((Early, 2L, 2L, 3.0)),
    Carol -> Vector((Early, 2L, 3L, 3.0)),
    Dave -> Vector((Early, 1L, 1L, 1.0), (Late, 1L, 2L, 2.0)),
    Hank -> Vector((Early, 1L, 1L, 1.0)),
    Erin1 -> Vector((Late, 1L, 1L, 1.0)),
    Erin2 -> Vector((Late, 1L, 1L, 1.0)),
    Frank5 -> Vector((Late, 1L, 1L, 1.0)),
    Grace -> Vector((Late, 2L, 1L, 1.0)),
    Ivan -> Vector((Late, 1L, 0L, 0.0)),
    Judy -> Vector((Late, 1L, 0L, 0.0)),
    Ken -> Vector((Late, 1L, 0L, 0.0))
  )
  private val order: Vector[String] =
    hand.keys.toVector.sortBy(r => (-hand(r).map(_._4).sum, -hand(r).map(_._2).sum, r))

  private def runFixture(tag: String, f: SparkJobSettings => SparkJobSettings): RunOutcome =
    val root = LocalSpark.tempDir(tag)
    val w = Fixture.write(root.resolve("in"), root.resolve("out"))
    val cfg = EffectiveConfig.of(f(w.settings), w.config).toOption.get
    val o = SparkAnalytics.run(spark, cfg)
    cfgs(o.runId) = cfg
    o

  private val cfgs = scala.collection.concurrent.TrieMap.empty[String, EffectiveConfig]

  private def table(o: RunOutcome, name: String): DataFrame =
    spark.read.parquet(s"${o.outputDir}/$name")
  private def json(o: RunOutcome, name: String): ujson.Value =
    ujson.read(new String(Files.readAllBytes(Path.of(o.outputDir).resolve(name)), UTF_8))
  private def exists(o: RunOutcome, name: String): Boolean =
    Files.exists(Path.of(o.outputDir).resolve(name))

  private val Caps = Map(
    "researcher-profile" -> 1,
    "paper" -> 2,
    "community" -> 1,
    "topic" -> 1,
    "collaboration-path" -> 1
  )

  private lazy val uncapped: RunOutcome =
    runFixture(
      "cap-none",
      _.copy(knownNeighbourCount = 2, emitRunStats = true, writeRunPointer = true)
    )
  private lazy val capped: RunOutcome =
    runFixture(
      "cap-a",
      _.copy(
        maxSummariesPerType = Caps,
        emitRunStats = true,
        // Part-size knob (storage request): at most 2 rows per Parquet part file, with the
        // recommended 16 MiB target and 64 MiB hard ceiling (no fixture part comes near them).
        exportMaxRecordsPerFile = 2,
        exportPartTargetBytes = 16L * 1024 * 1024,
        exportPartHardBytes = 64L * 1024 * 1024
      )
    )
  private lazy val cappedAgain: RunOutcome =
    runFixture(
      "cap-b",
      // A different snapshot label (another run) and another shuffle partition count.
      j => j.copy(maxSummariesPerType = Caps, snapshot = "fixture-snap-2", shufflePartitions = 3)
    )

  private def docKeys(o: RunOutcome): Set[(String, String, String, String)] =
    table(o, "semantic/summaries").select("documentType", "entityId", "windowKey", "summaryId")
      .collect().map(r => (r.getString(0), r.getString(1), r.getString(2), r.getString(3))).toSet

  test("without the Phase 15 settings nothing new is written and no cap counter exists") {
    val plain = runFixture("cap-plain", j => j)
    assert(plain.status == "COMPLETE")
    assert(!exists(plain, "run/run-stats.json") && !exists(plain, "run/known-neighbours.json"))
    assert(!plain.counters.keys.exists(_.contains("_cap")))
    assert(!plain.invariants.contains("summary_cap_exceeded"))
    assert(!json(plain, "run/run-metrics.json")("operationalSettings").obj.contains(
      "job.emitRunStats"
    ))
  }

  test(
    "capped run: per-type limits hold, kept documents are connected and are the hand-derived ones"
  ) {
    assert(capped.status == "COMPLETE", capped.invariants.filter(_._2 > 0))
    assert(capped.invariants("summary_cap_exceeded") == 0L)
    assert(capped.invariants("summary_cap_selection_mismatch") == 0L)
    val docs = table(capped, "semantic/summaries").collect()
    val byType = docs.groupBy(_.getAs[String]("documentType")).view.mapValues(_.length).toMap
    assert(byType == Map(
      "researcher-profile" -> 1,
      "paper" -> 2,
      "community" -> 1,
      "topic" -> 1,
      "collaboration-path" -> 1
    ))
    byType.foreach((t, n) => assert(n <= Caps(t), t))
    val of = (t: String) => docs.filter(_.getAs[String]("documentType") == t)
    // The one kept researcher is the top-degree one (Bob, Early); his works W1 and W2 are the
    // kept papers (three works have a kept author; ID order cuts W3).
    assert(of("researcher-profile").map(r =>
      (r.getAs[String]("entityId"), r.getAs[String]("windowKey"))
    ).toSeq ==
      Seq((Bob, Early)))
    assert(of("paper").map(_.getAs[String]("entityId")).toSet == Set(W1, W2))
    // Bob's Early community.
    val bobCommunity = table(capped, "metrics/researcher")
      .where(col("researcherId") === Bob && col("windowKey") === Early)
      .select("communityId").collect().head.getString(0)
    assert(of("community").map(_.getAs[String]("entityId")).toSeq == Seq(bobCommunity))
    assert(of("topic").map(_.getAs[String]("entityId")).toSeq == Seq(Topic1))
    // The tables other than semantic/summaries are not capped.
    assert(table(capped, "metrics/researcher").count() == 13L)
    assert(table(capped, "nodes/researchers").count() == 14L)
    assert(json(
      capped,
      "load-manifests/s3vectors.json"
    )("tables").arr.map(_("rowCount").num).toVector ==
      Vector(6.0))
  }

  test("capped-out counts are reported, per type, and are before - after") {
    val communities = table(capped, "communities/summary").count()
    val expected = Map(
      "researcher-profile" -> (13L, 1L),
      "paper" -> (8L, 2L),
      "community" -> (communities, 1L),
      "topic" -> (1L, 1L),
      "collaboration-path" -> (1L, 1L)
    )
    expected.foreach { case (t, (before, after)) =>
      assert(capped.counters(s"summaries.before_cap.$t") == before, t)
      assert(capped.counters(s"summaries.after_cap.$t") == after, t)
      assert(capped.counters(s"summaries.capped_out.$t") == before - after, t)
      assert(capped.counters(s"summaries.$t") == after, t)
    }
    assert(communities > 1L) // the cap really cut communities
    val stats = json(capped, "run/run-stats.json")("summaries")
    assert(stats("capConfigured").bool)
    val perType = stats("perType")
    expected.foreach { case (t, (before, after)) =>
      assert(perType(t)("beforeCap").num == before.toDouble, t)
      assert(perType(t)("afterCap").num == after.toDouble, t)
      assert(perType(t)("cappedOut").num == (before - after).toDouble, t)
      assert(perType(t)("cap").num == Caps(t).toDouble, t)
    }
    assert(stats("totalAfterCap").num == 6.0)
    assert(stats("totalCappedOut").num == (12 + 6 + (communities - 1)).toDouble)
    assert(stats("capRule").str == scholarchain.spark.pipeline.SemanticCap.Rule)
  }

  test("the selection is deterministic across runs, snapshots, and partitionings") {
    val (a, b) = (docKeys(capped), docKeys(cappedAgain))
    assert(cappedAgain.status == "COMPLETE" && cappedAgain.runId != capped.runId)
    assert(a.size == 6 && a == b) // same documents and same summaryIds
  }

  test("every kept document is an unchanged document of the uncapped run (same text and key)") {
    assert(uncapped.status == "COMPLETE")
    def all(o: RunOutcome) =
      table(o, "semantic/summaries").select("summaryId", "text").collect()
        .map(r => r.getString(0) -> r.getString(1)).toMap
    val (full, kept) = (all(uncapped), all(capped))
    assert(full.size == 13 + 8 + 1 + 1 + table(uncapped, "communities/summary").count().toInt)
    kept.foreach((id, text) => assert(full.get(id).contains(text), id))
    // Uncapped: nothing is capped out and the facts say so.
    val perType = json(uncapped, "run/run-stats.json")("summaries")("perType")
    SemanticCapTypes.foreach { t =>
      assert(perType(t)("cappedOut").num == 0.0 && perType(t)("cap") == ujson.Null, t)
      assert(perType(t)("beforeCap").num == perType(t)("afterCap").num, t)
    }
    assert(perType("researcher-profile")("afterCap").num == 13.0)
    assert(perType("paper")("afterCap").num == 8.0)
  }

  private val SemanticCapTypes = scholarchain.spark.pipeline.SemanticCap.DocumentTypes

  test("run stats: COAUTHORED_WITH counts total and per window, node counts per label (M1, M9)") {
    val s = json(uncapped, "run/run-stats.json")
    assert(s("statsVersion").str == "spark-run-stats-v1" && s("runId").str == uncapped.runId)
    val co = s("coauthoredWith")
    assert(co("edgeRows").num == 8.0 && co("distinctResearcherPairs").num == 8.0)
    val w = co("perWindow").arr.map(x => x("windowKey").str -> x).toMap
    assert(w.keySet == Set(Early, Late))
    assert(w(Early)("edgeRows").num == 5.0 && w(Early)("jointPublicationsSum").num == 6.0)
    assert(w(Early)("activeResearchers").num == 5.0)
    assert(w(Late)("edgeRows").num == 3.0 && w(Late)("jointPublicationsSum").num == 3.0)
    assert(w(Late)("activeResearchers").num == 8.0)
    assert(w(Early)("rule").str == "inclusive")
    val nodes = s("nodeCounts")
    assert(nodes("Researcher").num == 14.0 && nodes("Work").num == 8.0)
    assert(nodes("AuthorMention").num == 24.0 && nodes("Topic").num == 1.0)
    assert(s("edgeCounts")("COAUTHORED_WITH").num == 8.0)
    assert(s("stageDurations")("stages").num > 0)
    assert(s("stageDurations")("sumStageDurationMs").num >= 0)
    assert(s("collectorMustAdd").arr.nonEmpty)
  }

  test("known neighbours: the top researchers with hand-checked windows, coauthors, and topics") {
    val f = json(uncapped, "run/known-neighbours.json")
    assert(f("version").str == "spark-known-neighbours-v1")
    assert(f("provenance")("label").str == "derived-from-spark-output")
    assert(f("provenance")("runId").str == uncapped.runId)
    assert(f("provenance")("snapshot").str == Snapshot && f("topK").num == 3.0)
    val rs = f("researchers").arr
    assert(rs.map(_("researcherId").str).toVector == order.take(2))
    assert(rs.map(_("rank").num.toInt).toVector == Vector(1, 2))
    assert(order.head == Bob)
    // P, C, W of every listed window equal the hand table.
    rs.foreach { r =>
      val id = r("researcherId").str
      val got = r("windows").arr.map(x =>
        (
          x("windowKey").str,
          x("publicationCount").num.toLong,
          x("distinctCoauthorCount").num.toLong,
          x("weightedDegree").num
        )
      ).toVector
      assert(got == hand(id), id)
      r("windows").arr.foreach(x => assert(x("coauthorsTruncated").bool == false))
    }
    // Bob (Early): coauthors Alice (2 joint), then Carol and Dave (1 each) by researcher ID;
    // topics: Graph Mining on W1 and W2.
    val bob = rs.head("windows").arr.head
    assert(bob("topCoauthors").arr.map(c =>
      (c("researcherId").str, c("jointPublicationCount").num)
    ).toVector ==
      Vector((Alice, 2.0)) ++ Vector(Carol, Dave).sorted.map(_ -> 1.0))
    assert(bob("coauthorsListed").num == 3.0)
    assert(bob("topCoauthors").arr.head("displayName").str == "Alice Ames")
    assert(bob("topTopics").arr.map(t =>
      (t("topicId").str, t("name").str, t("workCount").num)
    ).toVector ==
      Vector((Topic1, "Graph Mining", 2.0)))
    // Component, community, and the profile's summaryId agree with the written tables.
    val metrics = table(uncapped, "metrics/researcher")
      .where(col("researcherId") === Bob && col("windowKey") === Early).collect().head
    assert(bob("communityId").str == metrics.getAs[String]("communityId"))
    assert(bob("componentId").str == metrics.getAs[String]("componentId"))
    val profile = table(uncapped, "semantic/summaries")
      .where(col("documentType") === "researcher-profile" && col("entityId") === Bob).collect().head
    assert(bob("profileSummaryId").str == profile.getAs[String]("summaryId"))
  }

  test("known neighbours of the second researcher match the hand table in each window") {
    val second = order(1)
    assert(Set(Alice, Carol, Dave).contains(second))
    val f = json(uncapped, "run/known-neighbours.json")("researchers").arr(1)
    assert(f("researcherId").str == second)
    val expectedWindows = hand(second).map(_._1)
    assert(f("windows").arr.map(_("windowKey").str).toVector == expectedWindows)
  }

  test("run pointer: settings-derived path names the run directory; rerun refreshes it") {
    val cfg = cfgs(uncapped.runId)
    val p = Path.of(SparkAnalytics.pointerPath(
      cfg.job.outputRoot,
      cfg.runScope.wire,
      cfg.job.snapshot,
      cfg.job.attempt
    ))
    assert(p.toString.replace('\\', '/').endsWith(
      s"/_pointers/scope=bounded/snapshot=$Snapshot/attempt=1.json"
    ))
    def read = ujson.read(new String(Files.readAllBytes(p), UTF_8))
    val first = read
    assert(first("pointerVersion").str == "spark-run-pointer-v1")
    assert(first("runId").str == uncapped.runId && first("outputDir").str == uncapped.outputDir)
    assert(first("status").str == "COMPLETE" && first("configDigest").str == cfg.digest)
    assert(first("runManifest").str == s"${uncapped.outputDir}/run/run-manifest.json")
    // A second call finds the finished run and refreshes the pointer with the same run directory.
    val again = SparkAnalytics.run(spark, cfg)
    assert(again.status == "ALREADY_COMPLETE" && again.runId == uncapped.runId)
    val second = read
    assert(second("status").str == "ALREADY_COMPLETE" && second("runId") == first("runId"))
    // Without the setting nothing is written outside the run directory.
    val plainCfg = cfgs(capped.runId)
    assert(!Files.exists(Path.of(plainCfg.job.outputRoot).resolve("_pointers")))
  }

  test("part-size knob: at most 2 rows per part file, sizes measured and checked, rows unchanged") {
    // edges/coauthor: 8 rows over 2 window partitions (5 + 3), so at least ceil(5/2) + ceil(3/2)
    // = 5 part files; nodes/author_mentions: 24 rows, so at least 12.
    def perFile(name: String): Map[String, Long] =
      table(capped, name).select(input_file_name().as("f")).groupBy("f").count().collect()
        .map(r => r.getString(0) -> r.getLong(1)).toMap
    val edges = perFile("edges/coauthor")
    assert(edges.values.sum == 8L && edges.values.max <= 2L && edges.size >= 5)
    val mentions = perFile("nodes/author_mentions")
    assert(mentions.values.sum == 24L && mentions.values.max <= 2L && mentions.size >= 12)
    // The checks ran and passed: no table over the hard ceiling or the target.
    assert(capped.invariants("export_part_over_hard_ceiling") == 0L)
    assert(capped.counters("export.parts_over_target") == 0L)
    val parts = json(capped, "run/run-stats.json")("exportParts")
    assert(parts("maxRecordsPerFile").num == 2.0 && parts("hardBytes").num == 67108864.0)
    val byTable = parts("tables").arr.map(t => t("table").str -> t).toMap
    assert(byTable("edges/coauthor")("parts").num.toInt >= 5)
    assert(byTable("nodes/author_mentions")("parts").num.toInt >= 12)
    assert(
      parts("largestPartBytes").num > 0.0 && parts("largestPartBytes").num < 16.0 * 1024 * 1024
    )
    assert(
      byTable.keySet == json(capped, "run/run-metrics.json")("tables").arr.map(_("name").str).toSet
    )
  }
