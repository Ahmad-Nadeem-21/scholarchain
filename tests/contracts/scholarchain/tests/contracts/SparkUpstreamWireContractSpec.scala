package scholarchain.tests.contracts

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ConfigLoader
import scholarchain.core.model.{MatchCandidateType, MatchOutcome, YearWindow}
import scholarchain.er.model.MatchPath
import scholarchain.hadoop.teams.PairExpansion
import scholarchain.spark.config.{EffectiveConfig, InputPaths, PathQuery, SparkJobSettings}
import scholarchain.spark.io.Decoders
import scholarchain.spark.pipeline.Temporal
import scholarchain.tests.support.SparkPipelineFixture.*

/** Phase 6 follow-up (test-engineer): Spark reads Hadoop and entity-resolution outputs as DATA
  * (CLAUDE.md boundary rule 2). These tests feed Spark's decoders the bytes the producing modules'
  * own code writes, and check that malformed or provenance-less variants are refused, never
  * defaulted. Also: job settings, core window configuration, and temporal limitation labels.
  */
class SparkUpstreamWireContractSpec extends AnyFunSuite:
  private val W = "dblp:conf/wire/W1"
  private def eight = work(W, Some(2022), (1 to 8).map(i => Slot(s"Au Thor$i", s"k$i")).toVector)
  private def edit(json: String)(f: ujson.Value => Unit): String =
    val v = ujson.read(json)
    f(v)
    ujson.write(v)

  test("a Hadoop oversize report, written as TeamPairMapper writes it, decodes in Spark") {
    val over = PairExpansion.expand(eight, UpstreamRun, 6).swap.toOption.get
    val got = Decoders.decode(Decoders.OversizeTeams, upickle.default.write(over))
    assert(got.isRight, got)
    val (key, json) = got.toOption.get
    val v = ujson.read(json)
    assert(key == W)
    assert(v("teamSize").num == 8.0 && v("maxTeamSize").num == 6.0)
    assert(v("pairsNotExpanded").num == 28.0)
    assert(v("provenance")("runId").str == UpstreamRun)
    assert(v("provenance")("sourceDataset").str == "dblp")
    assert(v("provenance")("snapshot").str == Snapshot)
  }

  test("an oversize report without run ID, or of an unknown version, is rejected") {
    val line = upickle.default.write(PairExpansion.expand(eight, UpstreamRun, 6).swap.toOption.get)
    val noRun = edit(line)(_.obj.remove("runId"))
    val blankRun = edit(line)(v => v("runId") = ujson.Str("  "))
    val v2 = edit(line)(v => v("reportSchemaVersion") = ujson.Str("hadoop-oversize-team-v2"))
    assert(Decoders.decode(Decoders.OversizeTeams, noRun).left.toOption.get.contains("runId"))
    assert(Decoders.decode(Decoders.OversizeTeams, blankRun).isLeft)
    assert(Decoders.decode(Decoders.OversizeTeams, v2).left.toOption.get.contains("version"))
  }

  test("Hadoop team and pair lines decode; a pair with swapped members is rejected") {
    val w = work(W, Some(2022), Vector(Slot("A A", "a"), Slot("B B", "b"), Slot("C C", "c")))
    val j = job6(w, 6)
    assert(j.pairs.size == 3 && j.oversize.isEmpty)
    assert(Decoders.decode(Decoders.Teams, j.teams.head).map(_._1) == Right(W))
    j.pairs.foreach { p =>
      val v = ujson.read(p)
      assert(Decoders.decode(Decoders.Pairs, p).map(_._1) ==
        Right(s"$W|${v("mentionA").str}|${v("mentionB").str}"))
      val swapped = edit(p) { x =>
        val (a, b) = (x("mentionA").str, x("mentionB").str)
        val (pa, pb) = (x("positionA").num, x("positionB").num)
        x("mentionA") = ujson.Str(b)
        x("mentionB") = ujson.Str(a)
        x("positionA") = ujson.Num(pb)
        x("positionB") = ujson.Num(pa)
      }
      assert(Decoders.decode(Decoders.Pairs, swapped).isLeft)
    }
  }

  test("a team line without provenance is rejected, not defaulted") {
    val w = work(W, Some(2022), Vector(Slot("A A", "a"), Slot("B B", "b")))
    val t = job6(w, 6).teams.head
    assert(Decoders.decode(Decoders.Teams, edit(t)(_.obj.remove("provenance"))).isLeft)
    assert(Decoders.decode(Decoders.Teams, edit(t)(_("provenance").obj.remove("runId"))).isLeft)
  }

  private val Pre = "dblp:conf/wire/Pre"
  private val Rec = "dblp:conf/wire/Rec"

  test("an er-decision-v2 envelope from the ER module decodes with its VERSION_OF relation") {
    val got = Decoders.decode(Decoders.ErDecisions, decisionLine(versionOf(Pre, Rec)))
    assert(got.isRight, got)
    val (key, json) = got.toOption.get
    val v = ujson.read(json)
    val (l, r) = if Pre < Rec then (Pre, Rec) else (Rec, Pre)
    assert(key == s"WORK_WORK|$l|$r")
    assert(v("outcome").str == "REJECTED" && v("entityKind").str == "WORK")
    assert(v("relationType").str == "VERSION_OF")
    assert(v("relationFrom").str == Pre && v("relationTo").str == Rec)
    assert(v("matchPath").str == "EXACT_ID")
  }

  test("ER decisions: non-canonical, kind-mismatched, or foreign relation refused") {
    val line = decisionLine(versionOf(Pre, Rec))
    val swapped = edit(line) { v =>
      val (a, b) = (v("pair")("leftId").str, v("pair")("rightId").str)
      v("pair")("leftId") = ujson.Str(b)
      v("pair")("rightId") = ujson.Str(a)
    }
    assert(Decoders.decode(Decoders.ErDecisions, swapped).left.toOption.get.contains("canonical"))
    val kind = edit(line)(v => v("entityKind") = ujson.Str("RESEARCHER"))
    assert(Decoders.decode(Decoders.ErDecisions, kind).left.toOption.get.contains("entity kind"))
    val foreign = edit(line)(v => v("relation")("toId") = ujson.Str("dblp:conf/wire/Other"))
    assert(
      Decoders.decode(Decoders.ErDecisions, foreign).left.toOption.get.contains("another record")
    )
    val mention = decisionLine(decision(
      MatchCandidateType.MentionMention,
      m(W, 1),
      m(W, 2),
      MatchOutcome.Accepted,
      MatchPath.Probabilistic
    ))
    val mixed = edit(mention)(v => v("pair")("candidateType") = ujson.Str("WORK_WORK"))
    assert(Decoders.decode(Decoders.ErDecisions, mention).isRight)
    assert(Decoders.decode(Decoders.ErDecisions, mixed).isLeft)
  }

  test("an ER decision whose nested MatchDecision lacks provenance is refused") {
    val line = decisionLine(decision(
      MatchCandidateType.MentionMention,
      m(W, 1),
      m(W, 2),
      MatchOutcome.Accepted,
      MatchPath.Probabilistic
    ))
    assert(Decoders.decode(Decoders.ErDecisions, edit(line)(_("decision").obj.remove("provenance")))
      .isLeft)
    assert(Decoders.decode(Decoders.ErDecisions, "{not json").isLeft)
    assert(Decoders.decode(Decoders.ErDecisions, "[1,2]").isLeft)
  }

  // ------------------------------------------------------------------ configuration

  private val job = SparkJobSettings(
    settingsVersion = SparkJobSettings.Version,
    codeVersion = "0000000000000000000000000000000000000000",
    attempt = 1,
    snapshot = Snapshot,
    inputs = InputPaths(
      Vector("w"),
      Vector("t"),
      Vector("p"),
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector("e")
    ),
    outputRoot = "out",
    checkpointDir = "ckpt",
    shufflePartitions = 4,
    metricVersion = "metrics-v1",
    checkpointInterval = 2,
    maxIdentityIterations = 10,
    maxComponentIterations = 10,
    maxCommunityIterations = 10,
    maxCoreIterations = 10,
    representativeWorkLimit = 2,
    pathQueries = Vector(PathQuery("q1", "a", "b")),
    pathSampleSources = 5,
    pathSampleSeed = 1L,
    pathSampleMaxDepth = 4,
    summaryTopK = 3,
    maxPathQueries = RecommendedMaxPathQueries,
    maxInputFiles = RecommendedMaxInputFiles
  )

  test("job settings v2: either limit missing, or a v1 settingsVersion, is refused") {
    val json = upickle.default.write(job)
    assert(SparkJobSettings.parse(json) == Right(job))
    Seq("maxPathQueries", "maxInputFiles").foreach { k =>
      val got = SparkJobSettings.parse(edit(json)(_.obj.remove(k)))
      assert(got.isLeft, s"settings without $k parsed as $got")
      assert(got.left.toOption.get.exists(_.contains(k)), (k, got))
    }
    // A complete v1 file (v1 had no limits): both refusals hold, it can never parse.
    val v1 = edit(json) { v =>
      v("settingsVersion") = ujson.Str("spark-job-settings-v1")
      v.obj.remove("maxPathQueries")
      v.obj.remove("maxInputFiles")
    }
    assert(SparkJobSettings.parse(v1).isLeft)
    // The version check alone: a v1 label on otherwise valid v2 content is still refused.
    val relabelled = edit(json)(_("settingsVersion") = ujson.Str("spark-job-settings-v1"))
    assert(
      SparkJobSettings.parse(relabelled) ==
        Left(Vector("settingsVersion must be spark-job-settings-v2"))
    )
  }

  test("job settings: unknown keys, zero caps, blank endpoints, duplicates are refused") {
    val json = upickle.default.write(job)
    assert(SparkJobSettings.parse(json) == Right(job))
    assert(SparkJobSettings.parse(edit(json)(_("surprise") = ujson.Num(1))).isLeft)
    assert(SparkJobSettings.parse(edit(json)(_.obj.remove("summaryTopK"))).isLeft)
    assert(SparkJobSettings.validate(job.copy(shufflePartitions = 0)).isLeft)
    assert(SparkJobSettings.validate(job.copy(representativeWorkLimit = 0)).isLeft)
    assert(SparkJobSettings.validate(job.copy(pathQueries = Vector(PathQuery("q1", " ", "b"))))
      .isLeft)
    assert(SparkJobSettings.validate(
      job.copy(pathQueries = Vector(PathQuery("q1", "a", "b"), PathQuery("q1", "c", "d")))
    ).isLeft)
    assert(SparkJobSettings.validate(
      job.copy(inputs = job.inputs.copy(teams = Vector("w")))
    ).isLeft) // the same path listed for two kinds
    assert(SparkJobSettings.validate(job.copy(inputs = job.inputs.copy(erDecisions = Vector.empty)))
      .isLeft)
  }

  private def effective(windows: String, bridge: String): Either[Vector[String], EffectiveConfig] =
    val env = Map(
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> windows,
      "SCHOLARCHAIN_GRAPH_POLICY_VERSION" -> GraphPolicy,
      "SCHOLARCHAIN_IDENTITY_POLICY_VERSION" -> IdentityPolicy,
      "SCHOLARCHAIN_BRIDGE_ALGORITHM" -> bridge,
      "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE" -> "1",
      "SCHOLARCHAIN_BRIDGE_RANDOM_SEED" -> "1",
      "SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT" -> "100",
      "SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH" -> "3"
    )
    ConfigLoader.load(env, ConfigLoader.readReference().toOption.get, None)
      .left.map(_.map(_.toString)).flatMap(v => EffectiveConfig.of(job, v))

  test("core windows: duplicate, reversed, malformed; unsupported bridge method") {
    val ok = effective("2014-2016,2010-2012,2013-2015", "participation-coefficient-v1")
    assert(ok.map(_.windows.map(_.key)) == Right(Vector("2010-2012", "2013-2015", "2014-2016")))
    assert(ok.map(_.maxPathDepth) == Right(3))
    assert(effective("2010-2012,2010-2012", "participation-coefficient-v1").isLeft)
    assert(effective("2015-2013", "participation-coefficient-v1").isLeft)
    assert(effective("2015", "participation-coefficient-v1").isLeft)
    val bc = effective("2010-2012", "betweenness-sampled-v1")
    assert(bc.isLeft && bc.left.toOption.get.exists(_.contains("not implemented")), bc)
  }

  test("the config digest changes with any job or core value") {
    val a = effective("2010-2012", "participation-coefficient-v1").toOption.get
    val b = a.copy(job = a.job.copy(representativeWorkLimit = 3))
    val c = a.copy(maxPathDepth = 4)
    assert(Set(a.digest, b.digest, c.digest).size == 3)
    assert(a.digest == effective("2010-2012", "participation-coefficient-v1").toOption.get.digest)
  }

  test("temporal limitations: adjacent, single-year, nested, overlapping, and gapped windows") {
    def lim(a: (Int, Int), b: (Int, Int)) =
      Temporal.limitations(YearWindow(a._1, a._2), YearWindow(b._1, b._2)).mkString(",")
    assert(lim((2010, 2012), (2013, 2015)) == "community-labels")
    assert(lim((2012, 2012), (2013, 2013)) == "community-labels")
    assert(lim((2010, 2020), (2012, 2013)) == "unequal-length,overlapping,community-labels")
    assert(lim((2013, 2015), (2015, 2017)) == "overlapping,community-labels")
    assert(lim((2010, 2011), (2013, 2014)) == "gap,community-labels")
    assert(lim((2010, 2010), (2012, 2014)) == "unequal-length,gap,community-labels")
  }
