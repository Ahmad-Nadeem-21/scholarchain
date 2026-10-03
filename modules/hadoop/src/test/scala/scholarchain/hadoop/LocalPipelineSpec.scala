package scholarchain.hadoop

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.hadoop.mapreduce.Job
import org.apache.hadoop.mapreduce.lib.input.FileInputFormat
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{MentionId, VenueId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.blocking.{Block, BlockingKeys}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.dblp.{DblpExtractJob, DblpXmlInputFormat}
import scholarchain.hadoop.matching.{MatchCandidateJob, MatchFeatures}
import scholarchain.hadoop.teams.{OversizeTeam, PairExpansion, TeamPairJob}
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture, Works}

/** Runs the real MapReduce jobs with Hadoop's LocalJobRunner over the committed samples. */
class LocalPipelineSpec extends AnyFunSuite:
  LocalHadoop.init()

  private def runAll(root: Path, extra: Map[String, String] = Map.empty) =
    val conf = PipelineFixture.sampleConf(root, extra)
    (conf.get(SettingKeys.RunIdKey), HadoopPipeline.run(conf, HadoopPipeline.Stages))

  private def runDir(root: Path, runId: String) = root.resolve(JobSupport.runSegment(runId))

  private lazy val first: (Path, String, Vector[JobResult]) =
    val root = PipelineFixture.tempDir("pipeline-a")
    val (runId, results) = runAll(root)
    println("LOCAL-PIPELINE-REPORT\n" + HadoopPipeline.report(results))
    (root, runId, results)

  private def counters(job: String): Map[String, Long] =
    first._3.find(_.jobName == job).get.counters

  private def required(c: Map[String, Long]): Map[String, Long] =
    Counters.Required.map(r => r.toString -> c.getOrElse(r.toString, -1L)).toMap

  private def req(
      input: Long,
      accepted: Long,
      rejected: Long,
      conflict: Long = 0,
      pairs: Long = 0,
      duplicate: Long = 0,
      missingKey: Long = 0,
      schema: Long = 0,
      oversizeBlock: Long = 0,
      oversizeTeam: Long = 0
  ) =
    Map(
      "INPUT_RECORDS" -> input,
      "ACCEPTED_RECORDS" -> accepted,
      "REJECTED_RECORDS" -> rejected,
      "DUPLICATE_RECORDS" -> duplicate,
      "CONFLICT_RECORDS" -> conflict,
      "OVERSIZE_BLOCKS" -> oversizeBlock,
      "OVERSIZE_AUTHOR_TEAMS" -> oversizeTeam,
      "EMITTED_PAIRS" -> pairs,
      "MISSING_KEY_RECORDS" -> missingKey,
      "SCHEMA_FAILURE_RECORDS" -> schema
    )

  private def candidates(dir: Path): Vector[MatchCandidate] =
    PipelineFixture.lines(dir, "match-candidates/match-candidates")
      .map(l => WireCodec.decode[MatchCandidate](l).fold(es => fail(es.mkString("; ")), identity))

  test("the sample pipeline runs six real MapReduce jobs with the expected counters") {
    val (_, _, results) = first
    assert(results.map(_.jobName) == HadoopPipeline.Stages)
    assert(results.size == 6 && results.forall(!_.skipped))
    // dblp-extract: 5 publications + 1 www person record (unsupported); 3+2+2+1+3 = 11 mentions.
    assert(required(counters(JobNames.DblpExtract)) == req(6, 5, 1))
    assert(counters(JobNames.DblpExtract)("UNSUPPORTED_RECORDS") == 1)
    assert(counters(JobNames.DblpExtract)("MENTIONS_WRITTEN") == 11)
    assert(counters(JobNames.DblpExtract)("DERIVED_ENTITIES_WRITTEN") == 2)
    // source-normalize: 3 OpenAlex + 3 Crossref + 3 S2 works and 4 + 4 + 3 author profiles, all
    // accepted; OpenAlex source S0000000002 has two display names (one flagged conflict).
    assert(required(counters(JobNames.SourceNormalize)) == req(20, 20, 0, conflict = 1))
    assert(counters(JobNames.SourceNormalize)("PROFILES_WRITTEN") == 11)
    assert(counters(JobNames.SourceNormalize)("MENTIONS_WRITTEN") == 20)
    assert(counters(JobNames.SourceNormalize)("FLAGGED_RECORDS") == 1)
    assert(counters(JobNames.SourceNormalize).getOrElse("UNSUPPORTED_RECORDS", 0L) == 0)
    // identifier-keys: 11 DOI + 1 arXiv + 5 ORCID + 13 source work IDs (5 dblp + 3 openalex + 3 s2
    // own IDs, 2 S2 externalids.DBLP) = 30 keys. Groups: DOI 0001/0002/0003, ORCID 001X, and the
    // DBLP keys QuorvaneTA19 and RuskinT21 (DBLP work + S2 paper) = 6; 12 singletons.
    assert(required(counters(JobNames.IdentifierKeys)) == req(14, 0, 0))
    assert(counters(JobNames.IdentifierKeys)("IDENTIFIER_KEYS_EMITTED") == 30)
    assert(counters(JobNames.IdentifierKeys)("IDENTIFIER_GROUPS_WRITTEN") == 6)
    assert(counters(JobNames.IdentifierKeys)("IDENTIFIER_SINGLETONS") == 12)
    // blocking: 31 name + 31 surname-initial + 5 ORCID + 14 title + 13 title-year + 11 DOI keys.
    assert(required(counters(JobNames.Blocking)) == req(14, 0, 0))
    assert(counters(JobNames.Blocking)("BLOCK_KEYS_EMITTED") == 105)
    assert(counters(JobNames.Blocking)("BLOCKS_WRITTEN") == 22)
    assert(counters(JobNames.Blocking)("BLOCK_SINGLETONS") == 6)
    // match-candidates: sum of k(k-1)/2 over the 22 blocks:
    // names 36+36+10+3+1+1, surname-initial 45+55+10+10, ORCID 6, title 13, title-year 13, DOI 12.
    assert(required(counters(JobNames.MatchCandidates)) == req(22, 251, 0))
    assert(counters(JobNames.MatchCandidates)("MATCH_CANDIDATES_GENERATED") == 251)
    assert(counters(JobNames.MatchCandidates)("MATCH_CANDIDATES_WRITTEN") == 251)
    // team-pairs: DBLP 3+1+1+0+3, OpenAlex 3+1+1, Crossref 3+1+0, S2 3+1+1 = 22 pairs, all written;
    // the DBLP pair of the repeated "Bexley Tamarind" is written with sameSourceAuthor = true.
    assert(required(counters(JobNames.TeamPairs)) == req(14, 22, 0, pairs = 22))
    assert(counters(JobNames.TeamPairs)("PAIRS_WRITTEN") == 22)
    assert(counters(JobNames.TeamPairs)("PAIRS_SAME_SOURCE_AUTHOR") == 1)
    assert(counters(JobNames.TeamPairs)("TEAMS_WRITTEN") == 14)
    assert(counters(JobNames.TeamPairs)("TEAMS_SINGLE_AUTHOR") == 2)
  }

  test("every accepted record decodes through the core codec and carries full provenance") {
    val (root, runId, _) = first
    val dir = runDir(root, runId)
    def check[A: upickle.default.Reader](sub: String, prov: A => Provenance)(using
        scholarchain.core.validation.Validator[A]
    ): Vector[A] =
      val ls = PipelineFixture.lines(dir, sub)
      ls.map { l =>
        val a = WireCodec.decode[A](l).fold(es => fail(s"$sub: ${es.mkString("; ")}"), identity)
        val p = prov(a)
        assert(p.runId == runId && p.snapshot == PipelineFixture.Snapshot)
        assert(p.sourceRecordId.nonEmpty)
        assert(p.contentHash.isDefined && p.policyVersion.contains(TextNorm.Version))
        a
      }
    def source[A](xs: Vector[A], prov: A => Provenance) =
      xs.foreach(x => assert(prov(x).sourceDataset != SourceType.Scholarchain))
      xs.size
    assert(source(check[WorkRecord]("dblp-extract/works", _.provenance), _.provenance) == 5)
    assert(source(check[AuthorMention]("dblp-extract/mentions", _.provenance), _.provenance) == 11)
    assert(source(check[Venue]("dblp-extract/venues", _.provenance), _.provenance) == 2)
    assert(source(check[WorkRecord]("source-normalize/works", _.provenance), _.provenance) == 9)
    assert(source(
      check[AuthorMention]("source-normalize/mentions", _.provenance),
      _.provenance
    ) == 20)
    assert(source(
      check[SourceAuthorProfile]("source-normalize/profiles", _.provenance),
      _.provenance
    ) == 11)
    assert(source(check[Venue]("source-normalize/venues", _.provenance), _.provenance) == 2)
    assert(source(
      check[Institution]("source-normalize/institutions", _.provenance),
      _.provenance
    ) == 2)
    assert(source(check[Topic]("source-normalize/topics", _.provenance), _.provenance) == 2)
    assert(source(
      check[PublicationMentionTeam]("team-pairs/teams", _.provenance),
      _.provenance
    ) == 14)
    assert(source(
      check[CoauthorPairCandidate]("team-pairs/pairs", _.provenance),
      _.provenance
    ) == 22)
    val mc = check[MatchCandidate]("match-candidates/match-candidates", _.provenance)
    assert(mc.size == 251)
    // Derived across sources: dataset `scholarchain`, primary input = left member.
    assert(mc.forall(c =>
      c.provenance.sourceDataset == SourceType.Scholarchain && c.provenance.sourceRecordId == c.leftId
    ))
  }

  test("v2 work fields are filled from the sources") {
    val (root, runId, _) = first
    val dir = runDir(root, runId)
    val ws = (PipelineFixture.lines(dir, "dblp-extract/works") ++
      PipelineFixture.lines(dir, "source-normalize/works")).map(upickle.default.read[WorkRecord](_))
    val byId = ws.map(w => w.workId -> w).toMap
    val d = byId("dblp:journals/scsynth/QuorvaneTA19")
    assert(d.recordType.contains("article") && d.venueName.contains("Synth. J. Collab. Stud."))
    assert(d.eeLinks == Vector("https://doi.org/10.99999/scholarchain-synthetic.0001"))
    assert(d.urls == Vector("db/journals/scsynth/scsynth7.html#QuorvaneTA19"))
    assert(ws.flatMap(_.venueId).forall(VenueId.isValid))
    assert(byId("s2:900000001").externalIds == Map("dblp" -> "journals/scsynth/QuorvaneTA19"))
    assert(byId("openalex:W0000000002").topicIds == Vector("openalex:T0000000002"))
    assert(
      byId("openalex:W0000000001").authors.head.affiliationIds == Vector("openalex:I0000000001")
    )
    assert(byId("doi:10.99999/scholarchain-synthetic.0002").venueName
      .contains("Proceedings of SCSYNTHCONF 2021"))
    ws.foreach(w => assert(w.authors.map(_.position) == (1 to w.authors.size).toVector))
  }

  test("rejects and flags are visible, versioned, and carry run, snapshot, and input location") {
    val (root, runId, _) = first
    val dir = runDir(root, runId)
    val dblp = PipelineFixture.lines(dir, "dblp-extract/rejects").map(RejectRecord.decode)
    assert(dblp.map(r => (r.reasonCode, r.sourceRecordId, r.inputFile)) ==
      Vector((ReasonCode.UNSUPPORTED_RECORD_TYPE, Some("homepages/00/0001"), Some("sample.xml"))))
    assert(PipelineFixture.lines(dir, "source-normalize/rejects").isEmpty)
    val flags = PipelineFixture.lines(dir, "source-normalize/flags").map(RejectRecord.decode)
    assert(flags.map(f => (f.reasonCode, f.sourceRecordId)) ==
      Vector((ReasonCode.DERIVED_ENTITY_CONFLICT, Some("openalex:S0000000002"))))
    assert(PipelineFixture.lines(dir, "team-pairs/rejects").isEmpty)
    assert(PipelineFixture.lines(dir, "match-candidates/rejects").isEmpty)
    (dblp ++ flags).foreach { r =>
      assert(r.rejectSchemaVersion == RejectRecord.SchemaVersion)
      assert(r.runId == runId && r.snapshot == PipelineFixture.Snapshot)
    }
  }

  test("pairs carry positions; the repeated DBLP author is a pair with sameSourceAuthor = true") {
    val (root, runId, _) = first
    val dir = runDir(root, runId)
    val pairs = PipelineFixture.lines(dir, "team-pairs/pairs")
      .map(upickle.default.read[CoauthorPairCandidate](_))
    pairs.foreach(p =>
      assert(MentionId.of(p.workId, p.positionA).toOption.contains(p.mentionA) &&
        MentionId.of(p.workId, p.positionB).toOption.contains(p.mentionB))
    )
    val same = pairs.filter(_.sameSourceAuthor)
    assert(same.map(p => (p.workId, p.positionA min p.positionB, p.positionA max p.positionB)) ==
      Vector(("dblp:conf/scsynthconf/TamarindTQ22", 1, 2)))
    val teams = PipelineFixture.lines(dir, "team-pairs/teams")
      .map(upickle.default.read[PublicationMentionTeam](_))
    assert(teams.find(_.workId == "dblp:conf/scsynthconf/TamarindTQ22").map(_.teamSize).contains(3))
  }

  test("match candidates: mechanical features, no score or decision, exact-ID agreement visible") {
    val (root, runId, _) = first
    val mc = candidates(runDir(root, runId))
    assert(mc.forall(_.featureVersion == MatchFeatures.Version))
    val byFamily = mc.groupBy(_.blockingFamily).view.mapValues(_.size).toMap
    assert(byFamily == Map(
      "mention-normalized-name" -> 87,
      "mention-surname-initial" -> 120,
      "mention-orcid" -> 6,
      "work-normalized-title" -> 13,
      "work-normalized-title-year" -> 13,
      "work-doi" -> 12
    ))
    // The DBLP work and the S2 paper that lists its DBLP key, paired by DOI.
    val c = mc.find(c =>
      c.blockingFamily == "work-doi" &&
        Set(c.leftId, c.rightId) == Set("dblp:journals/scsynth/QuorvaneTA19", "s2:900000001")
    ).get
    assert(c.candidateType == MatchCandidateType.WorkWork)
    assert(c.features("doi.equal") == 1.0 && c.features("dblp_key.equal") == 1.0)
    assert(c.features("title.normalized.equal") == 1.0 && c.features("year.delta") == 0.0)
    // "B. Tamarind" (OpenAlex) and "Bexley Tamarind" share a surname-initial block, not a name block.
    val surname = mc.filter(_.blockingKey == "tamarind|b")
    assert(surname.size == 55)
    assert(surname.exists(_.features.get("name.normalized.equal").contains(0.0)))
    assert(surname.forall(_.features.get("initials.compatible").contains(1.0)))
  }

  test("Unicode from DBLP entity references is written as UTF-8") {
    val (root, runId, _) = first
    val works = PipelineFixture.lines(runDir(root, runId), "dblp-extract/works")
      .map(upickle.default.read[WorkRecord](_))
    assert(works.exists(_.title.contains("Müller-Style")))
    assert(works.flatMap(_.authors).exists(_.rawName == "Zoë Ångström-Vœl"))
  }

  test("observed stage statistics (team size, pair expansion, blocking group, candidates)") {
    val (root, runId, _) = first
    val dir = runDir(root, runId)
    val works = (PipelineFixture.lines(dir, "dblp-extract/works") ++
      PipelineFixture.lines(dir, "source-normalize/works")).map(upickle.default.read[WorkRecord](_))
    val maxTeam = works.map(_.authors.size).max
    val maxPairs = works.map(w => PairExpansion.pairCount(w.authors.size)).max
    val blocks = PipelineFixture.lines(dir, "blocking/blocks").map(upickle.default.read[Block](_))
    val largest = blocks.maxBy(b => (b.size, b.family, b.key))
    val mc = candidates(dir)
    println(s"LOCAL-RUN-STATS maxTeamSize=$maxTeam largestPairExpansion=$maxPairs " +
      s"largestBlock=${largest.size} (${largest.family}: '${largest.key}') blocks=${blocks.size} " +
      s"matchCandidates=${mc.size} features=${mc.flatMap(_.features.keys).distinct.sorted.mkString(",")}")
    assert(maxTeam == 3 && maxPairs == 3)
    assert(largest.size == 11 && largest.key == "tamarind|b")
    // The two DBLP Pell Ruskin homonyms share a name block (a candidate, not a merge).
    assert(blocks.exists(b => b.key == "pell ruskin" && b.size == 3))
  }

  test("a second run over the same inputs into a new root writes byte-identical output") {
    val (rootA, runA, _) = first
    val rootB = PipelineFixture.tempDir("pipeline-b")
    val (runB, resultsB) = runAll(rootB)
    assert(runA == runB)
    assert(resultsB.map(_.counters) == first._3.map(_.counters))
    val a = PipelineFixture.files(runDir(rootA, runA))
    val b = PipelineFixture.files(runDir(rootB, runB))
    assert(a.keySet == b.keySet)
    assert(a.keySet.exists(_.startsWith("match-candidates/match-candidates/")))
    a.foreach((k, v) => assert(java.util.Arrays.equals(v, b(k)), k))
  }

  test("rerunning into the same output path skips completed jobs and changes nothing") {
    val (root, runId, _) = first
    val before = PipelineFixture.files(runDir(root, runId))
    val (_, again) = runAll(root)
    assert(again.size == 6 && again.forall(_.skipped))
    val after = PipelineFixture.files(runDir(root, runId))
    assert(before.keySet == after.keySet)
    before.foreach((k, v) => assert(java.util.Arrays.equals(v, after(k)), k))
  }

  test("a partial output directory without _SUCCESS is refused, not overwritten") {
    val root = PipelineFixture.tempDir("partial")
    val conf = PipelineFixture.sampleConf(root)
    val out = runDir(root, conf.get(SettingKeys.RunIdKey)).resolve(JobNames.DblpExtract)
    Files.createDirectories(out)
    Files.writeString(out.resolve("leftover"), "x")
    val e = intercept[IllegalStateException](DblpExtractJob.run(conf))
    assert(e.getMessage.contains("without _SUCCESS"))
    assert(Files.readString(out.resolve("leftover")) == "x")
  }

  test("DBLP read in many small splits gives the same logical output as whole-file reading") {
    val root = PipelineFixture.tempDir("splits")
    val conf = PipelineFixture.sampleConf(
      root,
      Map(
        "mapreduce.input.fileinputformat.split.maxsize" -> "256",
        SettingKeys.reducers(JobNames.DblpExtract) -> "1"
      )
    )
    // Split size and reducer count are execution tuning, not inputs: same run ID as run A.
    val (rootA, runId, _) = first
    conf.set(SettingKeys.RunIdKey, runId)
    val job = Job.getInstance(conf)
    FileInputFormat.addInputPath(
      job,
      new org.apache.hadoop.fs.Path(PipelineFixture.sample("dblp/sample.xml").toUri)
    )
    val splits = new DblpXmlInputFormat().getSplits(job).size
    assert(splits >= 10, s"expected many splits, got $splits")
    val r = DblpExtractJob.run(conf)
    assert(required(r.counters) == required(counters(JobNames.DblpExtract)))
    def logical(root: Path) =
      Vector("works", "mentions", "venues", "rejects").map(s =>
        PipelineFixture.lines(runDir(root, runId).resolve(JobNames.DblpExtract), s).sorted
      )
    assert(logical(root) == logical(rootA))
  }

  test("team-pairs MR on hand-checkable teams of 1, 2, 3, 4, and an oversize 6") {
    val root = PipelineFixture.tempDir("teams")
    val ws = Vector(
      Works.work("t1", Some(2020), "A"),
      Works.work("t2", Some(2020), "A", "B"),
      Works.work("t3", Some(2021), "A", "B", "C"),
      Works.work("t4", None, "A", "B", "C", "D"),
      Works.work("t6", Some(2022), "A", "B", "C", "D", "E", "F")
    )
    val in = root.resolve(s"works/dataset=dblp/snapshot=${PipelineFixture.Snapshot}")
    Files.createDirectories(in)
    Files.writeString(
      in.resolve("part-r-00000"),
      (ws :+ ws(2)).map(WireCodec.encode(_)).mkString("", "\n", "\n"),
      UTF_8
    ) // t3 twice
    val conf = LocalHadoop.conf()
    PipelineFixture.settings(maxTeam = 5).foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.RunIdKey, Works.runId)
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    conf.set(SettingKeys.input(TeamPairJob.InputKind), root.resolve("works").toUri.toString)
    val r = TeamPairJob.run(conf)
    // 0 + 1 + 3 + 6 pairs, plus t3's 3 pairs again from the duplicate line; t6 is oversize.
    // Duplicates: t3's 3 pairs and t3's team.
    assert(required(r.counters) ==
      req(6, 10, 0, pairs = 13, duplicate = 4, oversizeTeam = 1))
    assert(r.counters("OVERSIZE_TEAM_PAIRS_NOT_EXPANDED") == 15)
    assert(r.counters("TEAMS_WRITTEN") == 5)
    val outDir =
      root.resolve("out").resolve(JobSupport.runSegment(Works.runId)).resolve(JobNames.TeamPairs)
    val pairs =
      PipelineFixture.lines(outDir, "pairs").map(upickle.default.read[CoauthorPairCandidate](_))
    val byWork = pairs.groupBy(_.workId)
    def positionsOf(w: WorkRecord) =
      byWork.getOrElse(w.workId, Vector.empty).map(p =>
        (p.positionA min p.positionB, p.positionA max p.positionB)
      ).toSet
    assert(positionsOf(ws(0)) == Set())
    assert(positionsOf(ws(1)) == Set((1, 2)))
    assert(positionsOf(ws(2)) == Set((1, 2), (1, 3), (2, 3)))
    assert(positionsOf(ws(3)) == Set((1, 2), (1, 3), (1, 4), (2, 3), (2, 4), (3, 4)))
    assert(byWork(ws(3).workId).forall(p => p.year.isEmpty && p.teamSize == 4))
    assert(pairs.forall(p => MentionId.isValid(p.mentionA) && p.provenance.runId == Works.runId))
    val teams =
      PipelineFixture.lines(outDir, "teams").map(upickle.default.read[PublicationMentionTeam](_))
    assert(teams.map(t => t.workId -> t.teamSize).toMap ==
      ws.map(w => w.workId -> w.authors.size).toMap)
    val over =
      PipelineFixture.lines(outDir, "oversize-teams").map(upickle.default.read[OversizeTeam](_))
    assert(over.map(o => (o.workId, o.teamSize, o.pairsNotExpanded)) == Vector((
      ws(4).workId,
      6,
      15L
    )))
  }

  test("an oversize blocking group is counted and reported, never silently dropped") {
    val root = PipelineFixture.tempDir("blocks")
    val conf = PipelineFixture.sampleConf(root, Map(SettingKeys.MaxBlockSize -> "4"))
    val results = HadoopPipeline.run(
      conf,
      Vector(JobNames.DblpExtract, JobNames.SourceNormalize, JobNames.Blocking)
    )
    val c = results.find(_.jobName == JobNames.Blocking).get.counters
    // Blocks larger than 4: names "alda quorvane" (9), "bexley tamarind" (9), "zoe angstrom voel"
    // (5); surname-initial "quorvane|a" (10), "tamarind|b" (11), "voel|z" (5), "ruskin|p" (5).
    assert(c("OVERSIZE_BLOCKS") == 7)
    assert(c("OVERSIZE_BLOCK_MEMBERS_NOT_EMITTED") == 54)
    val dir = runDir(root, conf.get(SettingKeys.RunIdKey)).resolve(JobNames.Blocking)
    val reports =
      PipelineFixture.lines(dir, "oversize-blocks").map(upickle.default.read[OversizeGroup](_))
    assert(reports.map(r => (r.key, r.valuesSeen)).toSet == Set(
      ("alda quorvane", 9L),
      ("bexley tamarind", 9L),
      ("zoe angstrom voel", 5L),
      ("quorvane|a", 10L),
      ("tamarind|b", 11L),
      ("voel|z", 5L),
      ("ruskin|p", 5L)
    ))
    assert(PipelineFixture.lines(dir, "blocks").map(upickle.default.read[Block](_))
      .forall(_.size <= 4))
  }

  test("match-candidates MR: duplicate block lines, bad lines, and blocks above the cap") {
    val (rootA, runA, _) = first
    val blocks = PipelineFixture.lines(runDir(rootA, runA), "blocking/blocks")
    val two = blocks.find(l =>
      val b = upickle.default.read[Block](l)
      b.family == "work-normalized-title" && b.size == 2
    ).get
    val big = blocks.find(l => upickle.default.read[Block](l).key == "tamarind|b").get
    val v1 = two.replace(s"\"${BlockingKeys.SchemaVersion}\"", "\"hadoop-block-v1\"")
    assert(v1 != two)
    val root = PipelineFixture.tempDir("mc")
    val in = root.resolve("blocks")
    Files.createDirectories(in)
    Files.writeString(
      in.resolve("part-r-00000"),
      Vector(two, two, "not json", v1, big).mkString("", "\n", "\n"),
      UTF_8
    )
    val conf = LocalHadoop.conf()
    PipelineFixture.settings(maxBlock = 10).foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.RunIdKey, Works.runId)
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    conf.set(SettingKeys.input(MatchCandidateJob.InputKind), in.toUri.toString)
    val r = MatchCandidateJob.run(conf)
    // 5 lines: the 2-member block twice (1 candidate, 1 duplicate), 2 rejects, 1 block of 11 > 10.
    assert(required(r.counters) ==
      req(5, 1, 2, duplicate = 1, schema = 2, oversizeBlock = 1))
    assert(r.counters("MATCH_CANDIDATES_GENERATED") == 2)
    val out =
      root.resolve(
        "out"
      ).resolve(JobSupport.runSegment(Works.runId)).resolve(JobNames.MatchCandidates)
    val reports =
      PipelineFixture.lines(out, "oversize-blocks").map(upickle.default.read[OversizeGroup](_))
    assert(reports.map(o => (o.key, o.valuesSeen, o.cap)) == Vector(("tamarind|b", 11L, 10)))
    val rejects = PipelineFixture.lines(out, "rejects").map(RejectRecord.decode)
    assert(rejects.map(_.reasonCode).toSet == Set(ReasonCode.CONTRACT_VALIDATION_FAILED))
    // Relative to the input root (the parent of the input directory `blocks`), repair-03 D12.
    assert(rejects.forall(_.inputFile.contains("blocks/part-r-00000")))
  }

  test("DBLP rejects through MapReduce: unterminated, undeclared entity, missing key, duplicates") {
    val root = PipelineFixture.tempDir("bad-dblp")
    val xml = root.resolve("bad.xml")
    Files.writeString(
      xml,
      """<?xml version="1.0" encoding="UTF-8"?>
        |<dblp>
        |<article key="j/x/Ok"><author>A B</author><title>Fine.</title><year>2020</year></article>
        |<article key="j/x/Dup"><author>A B</author><title>Same.</title></article>
        |<article key="j/x/Dup"><author>A B</author><title>Same.</title></article>
        |<article key="j/x/Clash"><title>One.</title></article>
        |<article key="j/x/Clash"><title>Two.</title></article>
        |<article><author>A B</author><title>No key.</title></article>
        |<article key="j/x/Ent"><title>&nbsp;</title></article>
        |<article key="j/x/Open"><title>Never closed.</title>
        |</dblp>
        |""".stripMargin,
      UTF_8
    )
    val conf = PipelineFixture.sampleConf(root)
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), xml.toUri.toString)
    val r = DblpExtractJob.run(conf)
    // 8 records; Ok and one Dup accepted; Dup duplicate counted; Clash conflict rejects both
    // versions; missing key; undeclared entity and unterminated record are schema failures.
    assert(required(r.counters) ==
      req(8, 2, 5, conflict = 1, duplicate = 1, missingKey = 1, schema = 2))
    val dir = runDir(root, conf.get(SettingKeys.RunIdKey)).resolve(JobNames.DblpExtract)
    val reasons = PipelineFixture.lines(dir, "rejects").map(RejectRecord.decode)
      .map(r => (r.reasonCode, r.sourceRecordId)).sortBy(_.toString)
    assert(reasons == Vector(
      (ReasonCode.CONFLICTING_DUPLICATE, Some("j/x/Clash")),
      (ReasonCode.CONFLICTING_DUPLICATE, Some("j/x/Clash")),
      (ReasonCode.MALFORMED_SYNTAX, Some("j/x/Ent")),
      (ReasonCode.MALFORMED_SYNTAX, Some("j/x/Open")),
      (ReasonCode.MISSING_KEY, None)
    ).sortBy(_.toString))
  }

  test("a missing required setting fails before any job starts and names the keys") {
    val conf = LocalHadoop.conf()
    val e = intercept[IllegalArgumentException](HadoopPipeline.run(conf, HadoopPipeline.Stages))
    assert(e.getMessage.contains(SettingKeys.RunIdKey))
    assert(e.getMessage.contains(SettingKeys.OutputRoot))
    assert(e.getMessage.contains(SettingKeys.IntermediateCodec))
  }
