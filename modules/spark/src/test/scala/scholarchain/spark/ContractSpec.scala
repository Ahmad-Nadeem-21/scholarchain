package scholarchain.spark

import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{
  CanonicalOrder,
  CoauthorEdgeId,
  CommunityId,
  ComponentId,
  ResearcherId
}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{MatchOutcome, YearWindow}
import scholarchain.spark.config.{EffectiveConfig, SparkJobSettings}
import scholarchain.spark.io.{CoreValidation, Decoders}
import scholarchain.spark.pipeline.{LoadManifests, StageMetricsListener, Temporal}
import scholarchain.spark.testkit.Fixture

/** Settings, input decoding, and core-rule delegation (no Spark session needed). */
class ContractSpec extends AnyFunSuite:
  private val written =
    Fixture.write(
      Path.of("target", "contract-fixture").toAbsolutePath,
      Path.of("target", "contract-out").toAbsolutePath
    )

  test("settings round-trip and validation reports every problem") {
    val json = upickle.default.write(written.settings)
    assert(SparkJobSettings.parse(json) == Right(written.settings))
    val bad = written.settings.copy(
      attempt = 0,
      metricVersion = "bad version",
      maxCoreIterations = 0,
      inputs = written.settings.inputs.copy(works = Vector.empty)
    )
    val errs = SparkJobSettings.validate(bad).left.toOption.get
    assert(errs.exists(_.contains("attempt")) && errs.exists(_.contains("metricVersion")))
    assert(errs.exists(_.contains("maxCoreIterations")) && errs.exists(_.contains("works")))
    assert(SparkJobSettings.parse("""{"settingsVersion":"spark-job-settings-v1"}""").isLeft)
  }

  test("effective config: windows and bridge algorithm come from core config; digest is stable") {
    val cfg = EffectiveConfig.of(written.settings, written.config).toOption.get
    assert(cfg.windows == Vector(YearWindow(2020, 2021), YearWindow(2022, 2023)))
    assert(cfg.maxPathDepth == 2 && cfg.digest == cfg.copy().digest)
    assert(cfg.digest != cfg.copy(maxPathDepth = 3).digest)
    val other = Fixture.coreConfig("2020-2021", 2)
    val noBridge = scholarchain.core.config.ConfigValues(other.entries.updated(
      "bridge.algorithm",
      scholarchain.core.config.ConfigEntry(
        Some("betweenness-v9"),
        scholarchain.core.config.ConfigSource.Environment
      )
    ))
    assert(EffectiveConfig.of(written.settings, noBridge).left.toOption.get
      .exists(_.contains("not implemented")))
  }

  test("decoders: core records validated, provenance required, upstream formats checked") {
    val w = Fixture.workRecords.head
    assert(Decoders.decode(Decoders.Works, WireCodec.encode(w)).map(_._1) == Right(w.workId))
    val noProv = ujson.read(WireCodec.encode(w)).obj
    noProv.remove("provenance")
    assert(Decoders.decode(Decoders.Works, ujson.write(noProv)).left.toOption.get
      .contains("MissingProvenance"))
    val d = Fixture.decision(
      "MENTION_MENTION",
      Fixture.m(Fixture.W1, 1),
      Fixture.m(Fixture.W2, 1),
      MatchOutcome.Accepted,
      "EXACT_ID"
    )
    assert(Decoders.decode(Decoders.ErDecisions, d).isRight)
    val swapped = ujson.read(d)
    val pair = swapped("pair").obj
    val l = pair("leftId")
    pair("leftId") = pair("rightId")
    pair("rightId") = l
    assert(Decoders.decode(Decoders.ErDecisions, ujson.write(swapped)).left.toOption.get
      .contains("not canonical"))
    assert(Decoders.decode(
      Decoders.OversizeTeams,
      """{"reportSchemaVersion":"hadoop-oversize-team-v0"}"""
    ).isLeft)
  }

  test("er-decision matchPath: the four ER values flow through; anything else is decode_failed") {
    // Hand-transcribed from entity resolution's MatchPath (ErDecision.scala:23-36), not linked.
    assert(Decoders.ErMatchPaths ==
      Vector("EXACT_ID", "DETERMINISTIC_BIBLIOGRAPHIC", "PROBABILISTIC", "LLM_ADJUDICATED"))
    assert(Decoders.ErRulePaths.forall(Decoders.ErMatchPaths.contains))
    def line(path: String) = Fixture.decision(
      "MENTION_MENTION",
      Fixture.m(Fixture.W1, 1),
      Fixture.m(Fixture.W2, 1),
      MatchOutcome.Unresolved,
      path
    )
    Decoders.ErMatchPaths.foreach { p =>
      val out = Decoders.decode(Decoders.ErDecisions, line(p))
      assert(out.map(o => ujson.read(o._2)("matchPath").str) == Right(p), p)
    }
    val bad = Seq("BOGUS_PATH", "exact_id", "EXACT_ID ", "Probabilistic", "a.b.c", "x" * 500)
    bad.foreach { p =>
      val err = Decoders.decode(Decoders.ErDecisions, line(p)).left.toOption
      assert(err.exists(_.contains("unknown matchPath")), p)
      assert(err.exists(_.contains(s"'${p.take(200)}")), p)
    }
    // Required for every outcome: null, absent, blank, and non-string values are rejected too.
    // Edits the parsed line in place (`.obj` is the live field map of the parsed value).
    def edited(f: scala.collection.mutable.Map[String, ujson.Value] => Unit) =
      val v = ujson.read(line("EXACT_ID"))
      f(v.obj)
      Decoders.decode(Decoders.ErDecisions, ujson.write(v))
    val asNull = edited(_.update("matchPath", ujson.Null))
    assert(asNull.left.toOption.exists(_.contains("missing matchPath")), asNull)
    val absent = edited { fields =>
      fields.remove("matchPath")
      ()
    }
    assert(absent.left.toOption.exists(_.contains("missing matchPath")), absent)
    val blank = edited(_.update("matchPath", ujson.Str("")))
    assert(blank.left.toOption.exists(_.contains("unknown matchPath ''")), blank)
    val number = edited(_.update("matchPath", ujson.Num(3)))
    assert(number.left.toOption.exists(_.contains("must be a string")), number)
  }

  test("core validation rejects an edge whose ID does not match the core formula") {
    val (a, b) = CanonicalOrder.pair(
      "orcid:0000-0002-1825-0097",
      ResearcherId.unlinked(Fixture.IdentityPolicy, Fixture.m(Fixture.W1, 1)).toOption.get
    ).toOption.get
    val id = CoauthorEdgeId.of(a, b, YearWindow(2020, 2021), "g-v1").toOption.get
    def edge(edgeId: String) = ujson.write(ujson.Obj(
      "edgeId" -> edgeId,
      "researcherA" -> a,
      "researcherB" -> b,
      "window" -> ujson.Obj("startYear" -> 2020, "endYear" -> 2021),
      "jointPublicationCount" -> 1,
      "firstCollaborationYear" -> 2020,
      "lastCollaborationYear" -> 2020,
      "representativeWorkIds" -> ujson.Arr(Fixture.W1),
      "policyVersion" -> "g-v1",
      "provenance" -> ujson.Obj(
        "sourceDataset" -> "scholarchain",
        "sourceRecordId" -> Fixture.W1,
        "snapshot" -> "s",
        "runId" -> Fixture.UpstreamRun,
        "schemaVersion" -> "coauthor-edge-v1",
        "policyVersion" -> "g-v1",
        "promptVersion" -> ujson.Null,
        "modelVersion" -> ujson.Null,
        "contentHash" -> ujson.Null
      )
    ))
    assert(CoreValidation.check(CoreValidation.CoauthorEdgeKind, edge(id)) == null)
    assert(CoreValidation.check(CoreValidation.CoauthorEdgeKind, edge("cae:v1:" + "0" * 32))
      .contains("IdMismatch"))
  }

  test("config digest: logical settings only; location and performance settings are recorded") {
    val cfg = EffectiveConfig.of(written.settings, written.config).toOption.get
    val job = cfg.job
    val operational = Seq(
      job.copy(outputRoot = "s3://elsewhere/out"),
      job.copy(checkpointDir = "hdfs:///ckpt"),
      job.copy(shufflePartitions = 999),
      job.copy(checkpointInterval = 1),
      // Manifest fields: they change the run ID through the manifest, not through the digest.
      job.copy(attempt = 7),
      job.copy(codeVersion = "1111111111111111111111111111111111111111")
    )
    operational.foreach(j => assert(cfg.copy(job = j).digest == cfg.digest, j))
    // Bridge sample size and seed are unused by the exact participation coefficient.
    val other = Fixture.coreConfig("2020-2021,2022-2023", 2)
    def withCore(k: String, v: String) = scholarchain.core.config.ConfigValues(
      other.entries.updated(
        k,
        scholarchain.core.config.ConfigEntry(
          Some(v),
          scholarchain.core.config.ConfigSource.Environment
        )
      )
    )
    val seeded = EffectiveConfig.of(job, withCore("bridge.random_seed", "99")).toOption.get
    val sized = EffectiveConfig.of(job, withCore("bridge.sample_size", "50")).toOption.get
    assert(seeded.digest == cfg.digest && sized.digest == cfg.digest)
    assert(seeded.operationalJson("core.bridge.random_seed").str == "99")
    // Logical settings change it.
    assert(cfg.copy(job = job.copy(representativeWorkLimit = 3)).digest != cfg.digest)
    assert(cfg.copy(job = job.copy(metricVersion = "metrics-test-v2")).digest != cfg.digest)
    assert(cfg.copy(job = job.copy(summaryTopK = 9)).digest != cfg.digest)
    val op = cfg.operationalJson
    assert(op("job.outputRoot").str == job.outputRoot)
    assert(op("job.shufflePartitions").num == job.shufflePartitions.toDouble)
    assert(!cfg.canonicalJson.contains(job.outputRoot.replace("\\", "\\\\")))
  }

  test("researcher-metrics: v2 needs core graph IDs; superseded v1 stays readable") {
    val w = YearWindow(2020, 2021)
    val r = ResearcherId.unlinked(Fixture.IdentityPolicy, Fixture.m(Fixture.W1, 1)).toOption.get
    val cmp = ComponentId.ofMembers(w, "g-v1", Seq(r)).toOption.get
    val cmty = CommunityId.of(w, "g-v1", "m-v1", r).toOption.get
    def metrics(version: String, componentId: String, communityId: String) =
      ujson.write(ujson.Obj(
        "researcherId" -> r,
        "window" -> ujson.Obj("startYear" -> 2020, "endYear" -> 2021),
        "publicationCount" -> 1,
        "distinctCoauthorCount" -> 0,
        "totalCoauthorOccurrences" -> 0,
        "averageCoauthorsPerPaper" -> 0.0,
        "maximumCoauthorsOnOnePaper" -> 0,
        "maximumTeamWorkIds" -> ujson.Arr(Fixture.W1),
        "weightedDegree" -> 0.0,
        "componentId" -> componentId,
        "communityId" -> communityId,
        "bridgeScore" -> ujson.Null,
        "bridgeMethod" -> ujson.Null,
        "coreness" -> 0,
        "metricVersion" -> "m-v1",
        "provenance" -> ujson.Obj(
          "sourceDataset" -> "scholarchain",
          "sourceRecordId" -> r,
          "snapshot" -> "s",
          "runId" -> Fixture.UpstreamRun,
          "schemaVersion" -> version,
          "policyVersion" -> "g-v1",
          "promptVersion" -> ujson.Null,
          "modelVersion" -> ujson.Null,
          "contentHash" -> ujson.Null
        )
      ))
    val kind = CoreValidation.ResearcherMetricsKind
    assert(CoreValidation.check(kind, metrics("researcher-metrics-v2", cmp, cmty)) == null)
    assert(CoreValidation.check(kind, metrics("researcher-metrics-v2", "cc:1", cmty)) != null)
    assert(CoreValidation.check(kind, metrics("researcher-metrics-v1", "cc:1", "community:17")) ==
      null)
  }

  test("run metrics list a bounded number of stages, the ones with the most shuffle bytes") {
    val l = StageMetricsListener()
    (1 to 150).foreach(i =>
      l.record(StageMetricsListener.StageRow(i, s"s$i", 1, i.toLong, 0L, 0L, 0L, 0L, 0L))
    )
    val j = l.toJson(100)
    assert(j("stages").num == 150.0 && j("stagesListed").num == 100.0)
    assert(j("stagesOmitted").num == 50.0)
    assert(j("stageList").arr.map(_("stageId").num.toInt).toVector == (51 to 150).toVector)
    assert(j("shuffleReadBytes").num == (1 to 150).sum.toDouble)
    assert(StageMetricsListener.StageListLimit == 100)
  }

  test("load manifests state the run status and require the completion marker") {
    def manifest(status: String) = ujson.read(LoadManifests.of(
      "neptune",
      Fixture.UpstreamRun,
      "out",
      "bounded",
      Vector.empty,
      ujson.Obj(),
      status,
      "_RUN_SUCCESS"
    ))
    val ok = manifest("COMPLETE")
    assert(ok("runStatus").str == "COMPLETE" && ok("loadable").bool)
    assert(ok("requiresCompletionMarker").bool && ok("completionMarker").str == "_RUN_SUCCESS")
    val bad = manifest("COMPLETED_WITH_INVARIANT_FAILURES")
    assert(bad("runStatus").str == "COMPLETED_WITH_INVARIANT_FAILURES" && !bad("loadable").bool)
  }

  test("temporal limitations name unequal lengths, overlaps, and gaps") {
    assert(Temporal.limitations(YearWindow(2010, 2014), YearWindow(2015, 2019)) ==
      Vector("community-labels"))
    assert(Temporal.limitations(YearWindow(2010, 2014), YearWindow(2013, 2020)) ==
      Vector("unequal-length", "overlapping", "community-labels"))
    assert(Temporal.limitations(YearWindow(2010, 2011), YearWindow(2014, 2015)) ==
      Vector("gap", "community-labels"))
  }
