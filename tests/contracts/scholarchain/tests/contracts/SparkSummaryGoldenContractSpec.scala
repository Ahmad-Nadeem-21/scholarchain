package scholarchain.tests.contracts

import java.nio.file.Files

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.*
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.templates.{
  GoldenDocument,
  GoldenInputs,
  SummaryGoldenSet,
  SummaryGoldens,
  SummaryTemplate
}
import scholarchain.spark.config.EffectiveConfig
import scholarchain.spark.pipeline.{
  Analytics,
  CoauthorGraph,
  Identity,
  PathStage,
  RunContext,
  Summaries
}
import scholarchain.tests.support.{MrFixture, SparkLocal}
import scholarchain.tests.support.SparkPipelineFixture
import scholarchain.tests.support.SparkPipelineFixture.Lines

/** Phase 8 step 4, task 2 (decision D-04 Q1): the ONE-RENDERER CONTRACT.
  *
  * Spark's `Summaries` is the only renderer of summary text. rag owns the template spec and the
  * golden texts (`spark-summary-format-v1`), which rag derived BY HAND and never compared with
  * Spark. This spec closes that gap: it builds DataFrames from rag's `inputs.json`, runs Spark's
  * real `Summaries.run` with k = `inputs.summaryTopK` (3), and compares every golden document with
  * the Spark row of the same (documentType, entityId, windowKey, queryId) byte for byte: `text`,
  * `textHash` and `summaryId`.
  *
  * It also checks that Spark produced no row the goldens do not name, that the manifest's
  * `noDocument` entries produced nothing, and that every Spark output text parses under rag's
  * `SummaryTemplate.parse`.
  *
  * Neither side is changed here: a mismatch is reported per document with the exact first
  * difference, for the orchestrator to route (rag: golden wrong; spark: renderer).
  */
class SparkSummaryGoldenContractSpec extends AnyFunSuite:
  private lazy val spark = SparkLocal.session

  private val goldens: SummaryGoldenSet = SummaryGoldens.load() match
    case Right(g) => g
    case Left(ps) => throw new IllegalStateException("golden set: " + ps.mkString("; "))

  private val inputs: GoldenInputs = goldens.inputs

  // ------------------------------------------------------------------ DataFrames from inputs.json

  private def s(n: String, nullable: Boolean = false) = StructField(n, StringType, nullable)
  private def i(n: String, nullable: Boolean = false) = StructField(n, IntegerType, nullable)
  private def l(n: String, nullable: Boolean = false) = StructField(n, LongType, nullable)
  private def d(n: String, nullable: Boolean = false) = StructField(n, DoubleType, nullable)
  private def b(n: String) = StructField(n, BooleanType, false)
  private def a(n: String, nullable: Boolean = false) =
    StructField(n, ArrayType(StringType, false), nullable)

  private def frame(schema: StructType, rows: Seq[Row]): DataFrame =
    spark.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)

  private def opt[A](v: Option[A]): Any = v.orNull.asInstanceOf[Any]

  private lazy val researchers = frame(
    StructType(Seq(s("researcherId"), s("displayName"), s("identityStatus"), l("mentionCount"))),
    inputs.researchers.map(r =>
      Row(r.researcherId, r.displayName, r.identityStatus, r.mentionCount)
    )
  )

  private lazy val canonicalWorks = frame(
    StructType(Seq(
      s("canonicalWorkId"),
      s("title"),
      i("year", true),
      s("venueName", true),
      a("topicIds"),
      a("memberWorkIds")
    )),
    inputs.canonicalWorks.map(w =>
      Row(
        w.canonicalWorkId,
        w.title,
        opt(w.year),
        opt(w.venueName),
        w.topicIds.toSeq,
        w.memberWorkIds.toSeq
      )
    )
  )

  private lazy val workMap = frame(
    StructType(Seq(s("workId"), s("canonicalWorkId"), b("isPrimary"))),
    inputs.workMap.map(w => Row(w.workId, w.canonicalWorkId, w.isPrimary))
  )

  private lazy val authorship = frame(
    StructType(Seq(s("workId"), s("researcherId"), i("position"))),
    inputs.authorship.map(x => Row(x.workId, x.researcherId, x.position))
  )

  private lazy val edges = frame(
    StructType(Seq(
      s("gk"),
      s("edgeId"),
      s("researcherA"),
      s("researcherB"),
      l("jointPublicationCount")
    )),
    inputs.edges.map(e =>
      Row(e.gk, e.edgeId, e.researcherA, e.researcherB, e.jointPublicationCount)
    )
  )

  private lazy val metrics = frame(
    StructType(Seq(
      s("gk"),
      s("researcherId"),
      StructField("window", StructType(Seq(i("startYear"), i("endYear"))), false),
      l("publicationCount"),
      l("distinctCoauthorCount"),
      l("totalCoauthorOccurrences"),
      d("averageCoauthorsPerPaper"),
      l("maximumCoauthorsOnOnePaper"),
      l("maximumTeamWorkCount"),
      a("maximumTeamWorkIds"),
      d("weightedDegree"),
      s("componentId"),
      l("componentSize"),
      b("inLargestComponent"),
      s("communityId"),
      l("communitySize"),
      i("coreness"),
      d("bridgeScore", true),
      s("bridgeMethod", true),
      l("otherCommunitiesConnected")
    )),
    inputs.metrics.map(m =>
      Row(
        m.gk,
        m.researcherId,
        Row(m.window.startYear, m.window.endYear),
        m.publicationCount,
        m.distinctCoauthorCount,
        m.totalCoauthorOccurrences,
        m.averageCoauthorsPerPaper,
        m.maximumCoauthorsOnOnePaper,
        m.maximumTeamWorkCount,
        m.maximumTeamWorkIds.toSeq,
        m.weightedDegree,
        m.componentId,
        m.componentSize,
        m.inLargestComponent,
        m.communityId,
        m.communitySize,
        m.coreness,
        opt(m.bridgeScore),
        opt(m.bridgeMethod),
        m.otherCommunitiesConnected
      )
    )
  )

  private lazy val metricWorks = frame(
    StructType(Seq(s("gk"), s("researcherId"), s("workId"))),
    inputs.metricWorks.map(w => Row(w.gk, w.researcherId, w.workId))
  )

  private lazy val communities = frame(
    StructType(Seq(
      s("gk"),
      s("communityId"),
      l("size"),
      l("internalEdges"),
      l("internalWeight"),
      l("crossEdges"),
      l("crossWeight"),
      s("componentId")
    )),
    inputs.communities.map(c =>
      Row(
        c.gk,
        c.communityId,
        c.size,
        c.internalEdges,
        c.internalWeight,
        c.crossEdges,
        c.crossWeight,
        c.componentId
      )
    )
  )

  private lazy val communityMembers = frame(
    StructType(Seq(s("gk"), s("researcherId"), s("communityId"))),
    inputs.communityMembers.map(m => Row(m.gk, m.researcherId, m.communityId))
  )

  private lazy val windowSummary = frame(
    StructType(Seq(s("gk"), i("startYear"), i("endYear"))),
    inputs.windows.map(w => Row(w.gk, w.startYear, w.endYear))
  )

  private lazy val pathResults = frame(
    StructType(Seq(
      s("queryId"),
      s("gk"),
      s("sourceResearcherId"),
      s("targetResearcherId"),
      s("status"),
      i("length", true),
      a("nodes", true),
      i("maxDepth"),
      s("pathId", true)
    )),
    inputs.pathResults.map(p =>
      Row(
        p.queryId,
        p.gk,
        p.sourceResearcherId,
        p.targetResearcherId,
        p.status,
        opt(p.length),
        p.nodes.map(_.toSeq).orNull,
        p.maxDepth,
        opt(p.pathId)
      )
    )
  )

  private lazy val pathHops = frame(
    StructType(Seq(
      s("pathId"),
      s("queryId"),
      s("gk"),
      i("hop"),
      s("fromId"),
      s("toId"),
      s("edgeId"),
      l("jointPublicationCount"),
      i("firstCollaborationYear"),
      i("lastCollaborationYear"),
      a("representativeWorkIds")
    )),
    inputs.pathHops.map(h =>
      Row(
        h.pathId,
        h.queryId,
        h.gk,
        h.hop,
        h.fromId,
        h.toId,
        h.edgeId,
        h.jointPublicationCount,
        h.firstCollaborationYear,
        h.lastCollaborationYear,
        h.representativeWorkIds.toSeq
      )
    )
  )

  private lazy val topics = frame(
    StructType(Seq(s("topicId"), s("name"))),
    inputs.topics.map(t => Row(t.topicId, t.name))
  )

  // ------------------------------------------------------------------ Spark's real Summaries.run

  private final case class SparkRow(
      documentType: String,
      entityId: String,
      windowKey: Option[String],
      queryId: Option[String],
      text: String,
      textHash: String,
      summaryId: String
  ):
    def key: Key = (documentType, entityId, windowKey, queryId)

  private type Key = (String, String, Option[String], Option[String])

  private val QueryOfPath = "^Collaboration path \\S+ for query (\\S+) in window ".r

  private lazy val ctx: RunContext =
    val root = MrFixture.tempDir("spark-summary-golden")
    val lines =
      Lines(Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty, Vector.empty)
    val base =
      SparkPipelineFixture.write(root.resolve("in"), root.resolve("out"), lines, Vector.empty)
    val settings = base.copy(summaryTopK = inputs.summaryTopK)
    val windows = inputs.windows.map(_.gk).mkString(",")
    val values = SparkPipelineFixture.coreConfig(windows, 4)
    val cfg = EffectiveConfig.of(settings, values) match
      case Right(c) => c
      case Left(es) => throw new IllegalArgumentException(es.mkString("; "))
    val checkpoints = root.resolve("checkpoints")
    Files.createDirectories(checkpoints)
    spark.sparkContext.setCheckpointDir(checkpoints.toString)
    RunContext(
      spark,
      cfg,
      "test-run-summary-golden",
      root.resolve("out").toString,
      checkpoints.toString,
      "ssv:golden"
    )

  private lazy val sparkRows: Vector[SparkRow] =
    val empty = spark.emptyDataFrame
    val identity = Identity.Result(
      mentions = empty,
      workMap = workMap,
      canonicalWorks = canonicalWorks,
      sourceWorks = empty,
      researchers = researchers,
      authorship = authorship,
      workRelations = empty,
      researcherDecisions = empty,
      clusters = empty,
      contestedKeys = empty,
      internalDisagreements = empty
    )
    val graph = CoauthorGraph.Result(
      pairWorks = empty,
      edges = edges,
      support = empty,
      dropped = empty,
      windows = empty
    )
    val analytics = Analytics.Result(
      metrics = metrics,
      metricWorks = metricWorks,
      publicationTeams = empty,
      componentMembers = empty,
      components = empty,
      communityMembers = communityMembers,
      communities = communities,
      crossCommunityEdges = empty,
      windowSummary = windowSummary
    )
    val paths = PathStage.Result(
      results = pathResults,
      hops = pathHops,
      lengthHistogram = empty,
      lengthEstimates = empty
    )
    val out = Summaries.run(ctx, identity, graph, analytics, paths, topics)
    out.select("documentType", "entityId", "gk", "text", "textHash", "summaryId").collect()
      .toVector.map { r =>
        val tpe = r.getString(0)
        val text = r.getString(3)
        val q =
          if tpe == "collaboration-path" then QueryOfPath.findPrefixMatchOf(text).map(_.group(1))
          else None
        SparkRow(
          tpe,
          r.getString(1),
          Option(r.getString(2)),
          q,
          text,
          r.getString(4),
          r.getString(5)
        )
      }

  private lazy val byKey: Map[Key, Vector[SparkRow]] = sparkRows.groupBy(_.key)

  private def goldenKey(g: GoldenDocument): Key =
    (g.entry.documentType, g.entry.entityId, g.entry.windowKey, g.entry.queryId)

  /** First differing position with a window of both texts, for the report. */
  private def diff(expected: String, actual: String): String =
    val n = math.min(expected.length, actual.length)
    val at = (0 until n).find(k => expected.charAt(k) != actual.charAt(k)).getOrElse(n)
    def around(t: String) =
      val from = math.max(0, at - 30)
      "\"" + t.substring(from, math.min(t.length, at + 60)) + "\""
    s"first difference at char $at (golden length ${expected.length}, spark length ${actual.length})\n" +
      s"  golden: ${around(expected)}\n  spark : ${around(actual)}"

  // ------------------------------------------------------------------ tests

  test("p8 inputs: the golden set loads, k is 3, and the format version is Spark's") {
    assert(inputs.summaryTopK == 3)
    assert(goldens.documents.size == 24, goldens.documents.map(_.entry.name))
    assert(SummaryTemplate.FormatVersion == Summaries.FormatVersion)
    assert(SummaryTemplate.SparkSchemaVersion == Summaries.SchemaVersion)
    assert(ctx.cfg.job.summaryTopK == 3, "Spark ran with the golden k")
  }

  goldens.documents.foreach { g =>
    test(s"p8 one renderer: golden ${g.entry.name} equals Spark's row byte for byte") {
      val rows = byKey.getOrElse(goldenKey(g), Vector.empty)
      assert(
        rows.size == 1,
        s"${g.entry.name}: Spark produced ${rows.size} rows for ${goldenKey(g)}"
      )
      val row = rows.head
      val problems = Vector.newBuilder[String]
      if row.text != g.text then problems += "text differs: " + diff(g.text, row.text)
      if row.textHash != g.textHash then
        problems += s"textHash: golden ${g.textHash}, spark ${row.textHash}"
      g.summaryId match
        case Right(id) =>
          if row.summaryId != id then problems += s"summaryId: golden $id, spark ${row.summaryId}"
        case Left(m) => problems += s"golden summaryId underivable: $m"
      val ps = problems.result()
      assert(ps.isEmpty, s"${g.entry.name} (${g.entry.documentType}):\n" + ps.mkString("\n"))
    }
  }

  test("p8 one renderer: Spark produced no row the goldens do not name, and no duplicate key") {
    val goldenKeys = goldens.documents.map(goldenKey).toSet
    val extra = byKey.keySet -- goldenKeys
    assert(extra.isEmpty, s"Spark rows without a golden: $extra")
    assert(byKey.values.forall(_.size == 1), byKey.filter(_._2.size > 1).keySet)
    assert(sparkRows.size == goldens.documents.size, s"${sparkRows.size} rows")
    assert(sparkRows.map(_.summaryId).distinct.size == sparkRows.size, "summaryIds are unique")
    assert(ctx.invariantFailures == 0L, ctx.invariants.filter(_._2 > 0))
  }

  test("p8 one renderer: every noDocument entry produces nothing") {
    assert(goldens.manifest.noDocument.size == 3, goldens.manifest.noDocument.map(_.kind))
    goldens.manifest.noDocument.foreach { n =>
      n.kind match
        case "path-query" =>
          val Array(queryId, window) = n.subject.split("@", 2)
          val hits = sparkRows.filter(r =>
            r.documentType == "collaboration-path" && r.queryId.contains(queryId) &&
              r.windowKey.contains(window)
          )
          assert(hits.isEmpty, s"${n.subject}: ${hits.map(_.summaryId)}")
          // and the query is in the input, so the absence is a decision of Summaries, not of the fixture
          assert(inputs.pathResults.exists(p => p.queryId == queryId && p.gk == window))
        case "work" =>
          val hits = sparkRows.filter(r => r.documentType == "paper" && r.entityId == n.subject)
          assert(hits.isEmpty, s"${n.subject}: ${hits.map(_.summaryId)}")
          assert(inputs.workMap.exists(w => w.workId == n.subject && !w.isPrimary))
        case "researcher" =>
          val ids = n.subject.split(",").map(_.trim).toVector
          assert(ids.size == 5)
          ids.foreach { id =>
            val hits =
              sparkRows.filter(r => r.documentType == "researcher-profile" && r.entityId == id)
            assert(hits.isEmpty, s"$id: ${hits.map(_.summaryId)}")
            assert(inputs.researchers.exists(_.researcherId == id))
          }
        case other => fail(s"unknown noDocument kind $other")
    }
  }

  test("p8 template: every Spark output text parses under rag's SummaryTemplate.parse") {
    assert(sparkRows.nonEmpty)
    sparkRows.foreach { r =>
      val tpe = SummaryTemplate.DocumentType.parse(r.documentType)
        .fold(m => fail(s"${r.entityId}: $m"), identity)
      val fields = SummaryTemplate.parse(tpe, r.text)
      assert(
        fields.isDefined,
        s"${r.documentType} ${r.entityId}: Spark's text does not parse: ${r.text}"
      )
    }
    assert(sparkRows.map(_.documentType).toSet == Set(
      "researcher-profile",
      "community",
      "collaboration-path",
      "paper",
      "topic"
    ))
  }
