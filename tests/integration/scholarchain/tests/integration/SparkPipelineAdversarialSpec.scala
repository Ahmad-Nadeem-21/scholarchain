package scholarchain.tests.integration

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions as SF
import org.apache.spark.sql.functions.col
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{
  AnchorKind,
  CanonicalOrder,
  ChunkId,
  CommunityId,
  ComponentId,
  ContentHash,
  PathId,
  ResearcherAnchor,
  ResearcherId
}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.*
import scholarchain.er.model.MatchPath
import scholarchain.hadoop.teams.PairExpansion
import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.{EffectiveConfig, PathQuery}
import scholarchain.spark.pipeline.Summaries
import scholarchain.tests.support.{MrFixture, SparkLocal, SparkPipelineFixture}
import scholarchain.tests.support.SparkPipelineFixture.*

/** Phase 6 follow-up (test-engineer): end-to-end local Spark runs of scholarchain.spark over an
  * adversarial fixture whose every expected value is derived by hand below. Upstream lines come
  * from Hadoop's PairExpansion and from entity resolution's ErDecision envelope (cross-module).
  *
  * {{{
  *  work   year  authors (researcher letters; '*' = several mentions of one researcher)
  *  P01    2010  A, B          A's mention carries affiliation openalex:I999 (no institution row)
  *  P02    2012  B, A          reversed author order
  *  P03    2013  A, B
  *  P04    2009  A, B          in no window
  *  P05    none  A, C          no year: pair dropped (no_year)
  *  P06    2011  S             single author
  *  P07    2011  A, G01..G29   30 authors > max team 6: Hadoop reports it oversize (no pairs)
  *  P08    2014  F1..F6        exactly max team: 15 expanded pairs (K6)
  *  P09    2015  X*, X*, B     ER ACCEPTED the two X slots: self-pair dropped, X-B counts once
  *  P10    2015  Z1, Z2        same source key, ER REJECTED: two people, pair kept
  *  P11    2016  U1, Q         U1 = "Ålice Ames" (NFC)
  *  P12    2016  U2, Q         U2 = "Ålice Ames" (NFD); U1-U2 UNRESOLVED
  *  P13    2016  U3, Q         U3 = Cyrillic "Аlice Ames"; U1-U3 CONFLICT; all three share a key
  *  P14a   2013  B, D          preprint of P14b (ER REJECTED + VERSION_OF): distinct works
  *  P14b   2014  B, D
  *  P16    2011  D, H
  *  P17    2012  H, J
  *  P18    2012  J, K          J's mention here carries H's source key "Hal Hart" (contested)
  *  P19    2011  B, D          ER REJECTED (probabilistic) B@P01 ~ B@P19 inside B's ACCEPTED chain
  * }}}
  * Windows 2010-2012 (W1), 2013-2015 (W2), 2014-2016 (W3, overlaps W2), 2020-2021 (W4, empty).
  * query.max_path_depth = 3; representativeWorkLimit = 1.
  *
  * Researcher IDs are scheme v2 (`scr:v2:`, Phase 6 repair-04/05). Every expected ID is derived by
  * the core contract (`ResearcherAnchor.assign` over the run's clusters, then
  * `ResearcherId.anchored`; singletons also equal `ResearcherId.unlinked`), never pasted. The key
  * "Hal Hart" is carried by two linked clusters (H and J), so it is contested over the whole run: H
  * falls back to its smallest mention ID and J anchors on "Joy Jett". A's six mentions repeat one
  * key, which must not contest itself.
  */
class SparkPipelineAdversarialSpec extends AnyFunSuite:
  private lazy val spark = SparkLocal.session
  private lazy val root: Path = MrFixture.tempDir("spark-pipeline")

  private val MaxTeam = 6
  private val Windows = "2010-2012,2013-2015,2014-2016,2020-2021"
  private val MaxDepth = 3
  private val W1 = "2010-2012"
  private val W2 = "2013-2015"
  private val W3 = "2014-2016"
  private val W4 = "2020-2021"

  private def w(n: String) = s"dblp:conf/adv/$n"
  private val P01 = w("P01")
  private val P02 = w("P02")
  private val P03 = w("P03")
  private val P04 = w("P04")
  private val P05 = w("P05")
  private val P06 = w("P06")
  private val P07 = w("P07")
  private val P08 = w("P08")
  private val P09 = w("P09")
  private val P10 = w("P10")
  private val P11 = w("P11")
  private val P12 = w("P12")
  private val P13 = w("P13")
  private val P14a = w("P14a")
  private val P14b = w("P14b")
  private val P16 = w("P16")
  private val P17 = w("P17")
  private val P18 = w("P18")
  private val P19 = w("P19")
  private val P20 = w("P20")
  private val Ghost = w("GHOST")
  private val Nope = w("NOPE")

  private def slot(n: String) = Slot(n, n)
  private val sA = Slot("Ada Ames", "Ada Ames")
  private val sB = slot("Ben Bell")
  private val sC = slot("Cy Cole")
  private val sD = slot("Dee Dunn")
  private val sH = slot("Hal Hart")
  private val sJ = slot("Joy Jett")
  private val sK = slot("Kit King")
  private val sS = slot("Sol Solo")
  private val sQ = slot("Quinn Quay")
  private val UKey = "Alice Ames 0001"
  private val NameNfc = "Ålice Ames"
  private val NameNfd = "A\u030Alice Ames"
  private val NameCyrillic = "Аlice Ames"

  private val goodWorks: Vector[WorkRecord] = Vector(
    work(P01, Some(2010), Vector(sA.copy(affiliations = Vector("openalex:I999")), sB)),
    work(P02, Some(2012), Vector(sB, sA)),
    work(P03, Some(2013), Vector(sA, sB)),
    work(P04, Some(2009), Vector(sA, sB)),
    work(P05, None, Vector(sA, sC)),
    work(P06, Some(2011), Vector(sS)),
    work(P07, Some(2011), sA +: (1 to 29).map(i => slot(f"Gus G$i%02d")).toVector),
    work(P08, Some(2014), (1 to 6).map(i => slot(s"Fay F$i")).toVector),
    work(P09, Some(2015), Vector(slot("Xu Xia"), slot("X. Xia"), sB)),
    work(P10, Some(2015), Vector(slot("Zed Zane"), slot("Zed Zane"))),
    work(P11, Some(2016), Vector(Slot(NameNfc, UKey), sQ)),
    work(P12, Some(2016), Vector(Slot(NameNfd, UKey), sQ)),
    work(P13, Some(2016), Vector(Slot(NameCyrillic, UKey), sQ)),
    work(P14a, Some(2013), Vector(sB, sD)),
    work(P14b, Some(2014), Vector(sB, sD)),
    work(P16, Some(2011), Vector(sD, sH)),
    work(P17, Some(2012), Vector(sH, sJ)),
    work(P18, Some(2012), Vector(Slot("Joy Jett", "Hal Hart"), sK)),
    work(P19, Some(2011), Vector(sB, sD))
  )

  // Identity clusters entity resolution ACCEPTED (the decisions below); every other mention is
  // its own singleton cluster.
  private val clA = Vector(m(P01, 1), m(P02, 2), m(P03, 1), m(P04, 1), m(P05, 1), m(P07, 1))
  private val clB = Vector(
    m(P01, 2),
    m(P02, 1),
    m(P03, 2),
    m(P04, 2),
    m(P09, 3),
    m(P14a, 1),
    m(P14b, 1),
    m(P19, 1)
  )
  private val clD = Vector(m(P14a, 2), m(P14b, 2), m(P16, 1), m(P19, 2))
  private val clH = Vector(m(P16, 2), m(P17, 1))
  private val clJ = Vector(m(P17, 2), m(P18, 1))
  private val clX = Vector(m(P09, 1), m(P09, 2))
  private val clQ = Vector(m(P11, 2), m(P12, 2), m(P13, 2))

  // Researchers: the core anchor contract over the whole run (contested keys run-wide).
  private val ident: Identities = identities(goodWorks, Vector(clA, clB, clD, clH, clJ, clX, clQ))
  private def single(mentionId: String): String =
    ResearcherId.unlinked(IdentityPolicy, mentionId).toOption.get
  private val A = ident.idOf(clA.head)
  private val B = ident.idOf(clB.head)
  private val C = single(m(P05, 2))
  private val D = ident.idOf(clD.head)
  private val H = ident.idOf(clH.head)
  private val J = ident.idOf(clJ.head)
  private val K = single(m(P18, 2))
  private val S = single(m(P06, 1))
  private val G = (1 to 29).map(i => single(m(P07, i + 1))).toVector
  private val F = (1 to 6).map(i => single(m(P08, i))).toVector
  private val X = ident.idOf(clX.head)
  private val Z1 = single(m(P10, 1))
  private val Z2 = single(m(P10, 2))
  private val U1 = single(m(P11, 1))
  private val U2 = single(m(P12, 1))
  private val U3 = single(m(P13, 1))
  private val Q = ident.idOf(clQ.head)

  private val MM = MatchCandidateType.MentionMention
  private def accept(x: String, y: String) =
    decision(MM, x, y, MatchOutcome.Accepted, MatchPath.Probabilistic)

  private val goodDecisions: Vector[String] = (Vector(
    // A
    accept(m(P01, 1), m(P02, 2)),
    accept(m(P01, 1), m(P03, 1)),
    accept(m(P03, 1), m(P04, 1)),
    accept(m(P04, 1), m(P05, 1)),
    accept(m(P05, 1), m(P07, 1)),
    // B
    accept(m(P01, 2), m(P02, 1)),
    accept(m(P02, 1), m(P03, 2)),
    accept(m(P03, 2), m(P04, 2)),
    accept(m(P04, 2), m(P09, 3)),
    accept(m(P09, 3), m(P14a, 1)),
    accept(m(P14a, 1), m(P14b, 1)),
    accept(m(P14b, 1), m(P19, 1)),
    // M1 flag-and-audit: a probabilistic REJECTED pair inside B's ACCEPTED chain. The cluster is
    // kept (never split) and the pair is surfaced as an internal disagreement.
    decision(MM, m(P01, 2), m(P19, 1), MatchOutcome.Rejected, MatchPath.Probabilistic),
    // D, H, J
    accept(m(P14a, 2), m(P14b, 2)),
    accept(m(P14b, 2), m(P16, 1)),
    accept(m(P16, 1), m(P19, 2)),
    accept(m(P16, 2), m(P17, 1)),
    accept(m(P17, 2), m(P18, 1)),
    // X: two slots on P09 are one person
    decision(MM, m(P09, 1), m(P09, 2), MatchOutcome.Accepted, MatchPath.DeterministicBibliographic),
    // Z1 and Z2 share a source key but ER decided they are two people
    decision(MM, m(P10, 1), m(P10, 2), MatchOutcome.Rejected, MatchPath.Probabilistic),
    // Q
    accept(m(P11, 2), m(P12, 2)),
    accept(m(P12, 2), m(P13, 2)),
    // U1 ~ U2 undecided, U1 ~ U3 conflict: never merged
    decision(MM, m(P11, 1), m(P12, 1), MatchOutcome.Unresolved, MatchPath.Probabilistic),
    decision(MM, m(P11, 1), m(P13, 1), MatchOutcome.Conflict, MatchPath.ExactId),
    // Preprint and version of record
    versionOf(P14a, P14b)
  ) :+ accept(m(P06, 1), m(Nope, 1))).map(decisionLine)

  private def dropField(json: String, path: String*): String =
    val v = ujson.read(json)
    val parent = path.init.foldLeft(v)((x, k) => x(k))
    parent.obj.remove(path.last)
    ujson.write(v)

  private def lines: Lines =
    val p20a = work(P20, Some(2011), Vector(slot("Vic Vale"), slot("Wes Wu")))
    val p20b = work(P20, Some(2011), Vector(slot("Vic Vale"), slot("Wes Wu")), "Another title")
    val ghost = work(Ghost, Some(2011), Vector(slot("Gil Ghost"), slot("Hob Host")))
    val good6 = goodWorks.map(job6(_, MaxTeam))
    val p20Job = job6(p20a, MaxTeam)
    val p01Pair = ujson.read(job6(goodWorks.head, MaxTeam).pairs.head)
    val swapped = ujson.Obj.from(p01Pair.obj.toSeq.map {
      case ("mentionA", _) => "mentionA" -> p01Pair("mentionB")
      case ("mentionB", _) => "mentionB" -> p01Pair("mentionA")
      case ("positionA", _) => "positionA" -> p01Pair("positionB")
      case ("positionB", _) => "positionB" -> p01Pair("positionA")
      case kv => kv
    })
    val (ma, mb) = (m(P06, 1), m(P06, 2))
    val (pa, pb) =
      if CanonicalOrder.compare(ma, mb) < 0 then ((ma, 1), (mb, 2)) else ((mb, 2), (ma, 1))
    val bogus = CoauthorPairCandidate(
      P06,
      Some(2011),
      pa._1,
      pb._1,
      pa._2,
      pb._2,
      2,
      false,
      Provenance(
        SourceType.Dblp,
        "conf/adv/P06",
        Snapshot,
        UpstreamRun,
        RecordKind.CoauthorPairCandidate.current,
        Some("hadoop-normalize-v2"),
        None,
        None,
        Some(ContentHash.of("conf/adv/P06"))
      )
    )
    // A Hadoop oversize report for P08 (as if the max team were 5), then stripped of its run ID.
    val p08Oversize = upickle.default.write(
      PairExpansion.expand(goodWorks.find(_.workId == P08).get, UpstreamRun, 5).swap.toOption.get
    )
    Lines(
      works = goodWorks.map(x => WireCodec.encode(x)) ++ Vector(
        WireCodec.encode(goodWorks.find(_.workId == P06).get), // identical duplicate
        WireCodec.encode(p20a),
        WireCodec.encode(p20b), // conflicting duplicate of P20
        """{"workId":"dblp:conf/adv/BAD","title":"no provenance"}""",
        """{not json"""
      ),
      teams = good6.flatMap(_.teams) ++ p20Job.teams :+
        dropField(good6.head.teams.head, "provenance"),
      pairs = good6.flatMap(_.pairs) ++ p20Job.pairs ++ job6(ghost, MaxTeam).pairs ++ Vector(
        ujson.write(swapped),
        WireCodec.encode(bogus)
      ),
      oversize = good6.flatMap(_.oversize) :+ dropField(p08Oversize, "runId"),
      venues = Vector(venueLine),
      decisions = goodDecisions ++ Vector(
        """{"schemaVersion":"er-decision-v1"}""",
        // Would merge K into D if it were accepted without provenance.
        dropField(decisionLine(accept(m(P18, 2), m(P16, 1))), "decision", "provenance")
      )
    )

  private val queries = Vector(
    PathQuery("q-cap", m(P01, 2), m(P18, 1)),
    PathQuery("q-over", m(P01, 1), m(P18, 1)),
    PathQuery("q-self", m(P16, 1), D),
    PathQuery("q-apart", m(P01, 1), m(P08, 1)),
    PathQuery("q-unknown", m(P01, 1), m(Nope, 1)),
    PathQuery("q-merged", m(P09, 1), m(P09, 2))
  )

  private lazy val cfg1: EffectiveConfig =
    val s = SparkPipelineFixture.write(root.resolve("in1"), root.resolve("out1"), lines, queries)
    EffectiveConfig.of(s, coreConfig(Windows, MaxDepth)).toOption.get
  private lazy val run1: RunOutcome = SparkAnalytics.run(spark, cfg1)

  // Phase 7 (D-04 m1): run2 also runs under a different snapshot label, so the per-record
  // `snapshotId` column really differs between run1 and run2 and the volatile handling of it is
  // exercised, not satisfied by coincidence.
  private val Snapshot2 = Snapshot + "-shuffled"
  private lazy val cfg2: EffectiveConfig =
    val s = SparkPipelineFixture.write(
      root.resolve("in2"),
      root.resolve("out2"),
      lines,
      queries,
      parts = 3,
      seed = Some(20261012L)
    ).copy(snapshot = Snapshot2)
    EffectiveConfig.of(s, coreConfig(Windows, MaxDepth)).toOption.get

  private def table(name: String, o: RunOutcome = run1): DataFrame =
    spark.read.parquet(s"${o.outputDir}/$name")
  private def text(name: String): String = textOf(run1, name)
  private def textOf(o: RunOutcome, name: String): String =
    new String(Files.readAllBytes(Path.of(o.outputDir).resolve(name)), UTF_8)
  private def s3vectors(o: RunOutcome): ujson.Value =
    ujson.read(textOf(o, "load-manifests/s3vectors.json"))
  private def manifestOf(o: RunOutcome, target: String): ujson.Value =
    ujson.read(textOf(o, s"load-manifests/$target.json"))

  /** The four load manifests (D-05: every one carries `runScope` and `runScopeRule`). */
  private val ManifestTargets = Vector("neptune", "s3", "s3vectors", "dynamodb")

  /** The D-05 refusal rule as Spark writes it (spark-load-manifest-v3), quoted here so that a
    * changed rule text fails as a contract change.
    */
  private val ScopeRule =
    "Refuse this run unless its runScope equals the runScope recorded on the target (Neptune " +
      "graph, DynamoDB tables, S3 Vectors index, S3 load target); bounded and full runs never " +
      "share a target. runScope is never part of any stable entity, edge, chunk or summary ID " +
      "or key; it IS part of the run ID (via configDigest), and therefore of run-scoped keys " +
      "such as DynamoDB {runId} and output/checkpoint paths."

  /** The pre-D-09 wording, which wrongly claimed runScope is never part of any ID; it must not
    * reappear in any manifest.
    */
  private val RetiredScopePhrase = "never part of any key or ID"
  private val OverwrittenCols =
    Vector("runId", "snapshotId", "sourceVersion", "metricVersion", "evidenceIds")
  private val KeyBoundCols = Vector("documentType", "entityId", "windowKey")
  private def pair(x: String, y: String) =
    if CanonicalOrder.compare(x, y) < 0 then (x, y) else (y, x)
  private def strs(r: Row, c: String): Vector[String] =
    r.getAs[scala.collection.Seq[String]](c).toVector

  // ---------------------------------------------------------------------------------- run

  test("the adversarial fixture run completes with zero invariant failures") {
    assert(run1.status == "COMPLETE", run1.invariants.filter(_._2 > 0))
    assert(run1.exitCode == 0)
    assert(run1.invariants.nonEmpty && run1.invariants.values.forall(_ == 0L))
    assert(text(SparkAnalytics.CompletionMarker).trim == run1.runId)
  }

  // ---------------------------------------------------------------------------------- identity

  test("confusable, NFC and NFD names sharing one key stay separate unless ER accepted") {
    val ids = table("nodes/researchers").select("researcherId").collect().map(_.getString(0))
    val expected = Set(A, B, C, D, H, J, K, S, X, Z1, Z2, U1, U2, U3, Q) ++ G ++ F
    assert(expected.size == 50)
    assert(ids.toSet == expected && ids.length == 50)
    val names = table("nodes/researchers").select("researcherId", "displayName").collect()
      .map(r => r.getString(0) -> r.getString(1)).toMap
    assert(names(U1) == NameNfc && names(U2) == NameNfd && names(U3) == NameCyrillic)
    val status = table("nodes/author_mentions").select("mentionId", "resolutionStatus").collect()
      .map(r => r.getString(0) -> r.getString(1)).toMap
    assert(status.size == 70)
    assert(status(m(P11, 1)) == "CONFLICT_CANDIDATE")
    assert(status(m(P12, 1)) == "UNRESOLVED_CANDIDATE")
    assert(status(m(P13, 1)) == "CONFLICT_CANDIDATE")
    assert(status(m(P10, 1)) == "REJECTED_ONLY" && status(m(P10, 2)) == "REJECTED_ONLY")
    // The provenance-less decision K~D and the decision naming an unknown mention merged nothing.
    assert(status(m(P18, 2)) == "NO_CANDIDATE" && status(m(P06, 1)) == "NO_CANDIDATE")
    assert(status(m(P09, 1)) == "LINKED" && status(m(P09, 2)) == "LINKED")
  }

  test("UNRESOLVED and CONFLICT mentions are attributed only to their own unlinked identity") {
    val a = table("edges/authorship_records").collect()
      .map(r => r.getAs[String]("mentionId") -> r).toMap
    assert(a.size == 70)
    Seq(m(P11, 1), m(P12, 1), m(P13, 1)).foreach { mid =>
      assert(a(mid).getAs[String]("matchOutcome") == "UNRESOLVED", mid)
      // Scheme v2 own singleton (core ResearcherId.unlinked); never the legacy v1 provisional ID,
      // and never the identity of the key they share ("Alice Ames 0001").
      assert(a(mid).getAs[String]("researcherId") ==
        ResearcherId.unlinked(IdentityPolicy, mid).toOption.get)
      assert(a(mid).getAs[String]("researcherId") !=
        ResearcherId.provisional(IdentityPolicy, mid).toOption.get)
    }
    assert(a(m(P09, 2)).getAs[String]("matchOutcome") == "ACCEPTED")
    assert(a(m(P09, 2)).getAs[String]("researcherId") == X)
  }

  test("VERSION_OF works stay two canonical works and the relation is recorded") {
    val works = table("nodes/works").select("canonicalWorkId", "memberCount").collect()
      .map(r => r.getString(0) -> r.getInt(1)).toMap
    assert(works.get(P14a).contains(1) && works.get(P14b).contains(1))
    assert(works.size == goodWorks.size)
    val rel = table("edges/work_relations").collect()
    assert(rel.length == 1)
    assert(rel.head.getAs[String]("relationType") == "VERSION_OF")
    assert(rel.head.getAs[String]("fromWorkId") == P14a)
    assert(rel.head.getAs[String]("toWorkId") == P14b)
    assert(rel.head.getAs[String]("outcome") == "REJECTED")
  }

  test("cross-module: Spark researcher IDs and anchors equal core ResearcherAnchor.assign") {
    // Fixture sanity, through core only: the run exercises a contested key and a repeated key.
    val hal = ResearcherAnchor.personKey(SourceType.Dblp, "Hal Hart").toOption.get
    val ada = ResearcherAnchor.personKey(SourceType.Dblp, "Ada Ames").toOption.get
    assert(ident.contested == Set(hal))
    // H's only key is contested, so H falls back to one of its own mention IDs.
    assert(ident.anchorOf(clH.head).kind == AnchorKind.Mention)
    assert(clH.contains(ident.anchorOf(clH.head).key))
    assert(ident.anchorOf(clA.head) == ResearcherAnchor(AnchorKind.PersonKey, ada))
    assert(ident.anchorOf(clJ.head).kind == AnchorKind.PersonKey)
    assert(ident.anchorOf(clJ.head).key != hal)
    // Spark output: one row per expected cluster, with core's ID and core's anchor.
    val rows = table("nodes/researchers").collect()
    assert(rows.length == ident.ids.size)
    val got = rows.map { r =>
      r.getAs[String]("researcherId") ->
        (r.getAs[String]("anchorKind"), r.getAs[String]("anchorKey"), strs(r, "mentionIds").toSet)
    }.toMap
    assert(got.keySet == ident.ids.toSet)
    ident.anchorById.foreach { (id, a) =>
      val (kind, key, mentions) = got(id)
      assert(kind == a.kind.wire && key == a.key, s"anchor of $id")
      assert(mentions == ident.membersById(id), s"members of $id")
    }
    val contested = table("identity/contested_person_keys").collect()
      .map(r => r.getAs[String]("personKey") -> r.getAs[Long]("linkedClusters")).toMap
    assert(contested == Map(hal -> 2L))
  }

  test("run invariant: no researcher ID is shared across clusters and no v1 ID is written") {
    Seq(
      "identity_researcher_id_not_anchored",
      "identity_researcher_id_shared_by_clusters",
      "researcher_id_not_anchored"
    ).foreach(k => assert(run1.invariants.get(k).contains(0L), s"$k: ${run1.invariants.get(k)}"))
    // Independently from the written tables: every mention's researcher is the one of its own
    // expected cluster, so one ID never names two clusters ...
    val byResearcher = table("nodes/author_mentions").select("mentionId", "researcherId").collect()
      .groupMap(_.getString(1))(_.getString(0)).view.mapValues(_.toSet).toMap
    assert(byResearcher == ident.membersById)
    // ... and every researcher ID in every table that carries one is scheme v2 (no mixed run).
    def ids(t: String, c: String): Vector[String] =
      val df = table(t)
      df.schema(c).dataType match
        case _: org.apache.spark.sql.types.ArrayType =>
          df.select(org.apache.spark.sql.functions.explode(col(c))).collect().map(_.getString(0))
            .toVector
        case _ => df.select(c).collect().map(_.getString(0)).toVector
    val all = Seq(
      "nodes/researchers" -> "researcherId",
      "nodes/author_mentions" -> "researcherId",
      "edges/authorship_records" -> "researcherId",
      "edges/coauthor" -> "researcherA",
      "edges/coauthor" -> "researcherB",
      "teams/publication_teams" -> "researcherIds",
      "metrics/researcher" -> "researcherId",
      "components/members" -> "researcherId",
      "communities/members" -> "researcherId",
      "communities/members" -> "communitySeed",
      "paths/results" -> "nodes",
      "identity/internal_disagreements" -> "researcherId"
    ).flatMap((t, c) => ids(t, c).map(t -> _))
    assert(all.nonEmpty)
    val bad = all.filterNot((_, id) => ResearcherId.isAnchored(id))
    assert(bad.isEmpty, bad.take(5))
    assert(!all.exists(_._2.startsWith("scr:v1:")))
  }

  test("M1 flag-and-audit: a REJECTED pair inside an ACCEPTED chain is surfaced, not split") {
    val d = table("identity/internal_disagreements").collect()
    assert(d.length == 1)
    val (l, r) = pair(m(P01, 2), m(P19, 1))
    assert(d.head.getAs[String]("leftId") == l && d.head.getAs[String]("rightId") == r)
    assert(d.head.getAs[String]("outcome") == MatchOutcome.Rejected.wire)
    assert(d.head.getAs[String]("matchPath") == MatchPath.Probabilistic.wire)
    assert(d.head.getAs[String]("researcherId") == B)
    val status = table("nodes/researchers").select("researcherId", "identityStatus").collect()
      .map(x => x.getString(0) -> x.getString(1)).toMap
    assert(status(B) == "LINKED_WITH_INTERNAL_DISAGREEMENT")
    Seq(A, D, H, J, X, Q).foreach(x => assert(status(x) == "LINKED", x))
    val counters = ujson.read(text("run/run-metrics.json"))("counters")
    assert(counters("identity.internal_disagreements").num == 1.0)
    assert(counters("identity.internal_disagreements.REJECTED.PROBABILISTIC").num == 1.0)
  }

  // ---------------------------------------------------------------------------------- graph

  private type E = (String, String, String, Long, Int, Int, Vector[String])
  private def e(win: String, x: String, y: String, n: Long, f: Int, l: Int, rep: String): E =
    val (a, b) = pair(x, y)
    (win, a, b, n, f, l, Vector(rep))
  private def k6(win: String): Set[E] =
    (for i <- F.indices; j <- (i + 1) until F.size yield e(win, F(i), F(j), 1, 2014, 2014, P08))
      .toSet

  /** Hand-derived coauthor edges of every window. */
  private lazy val expectedEdges: Set[E] =
    Set(
      // W1: P01 (2010) and P02 (2012, reversed order) collapse into one edge of weight 2.
      e(W1, A, B, 2, 2010, 2012, P01),
      e(W1, B, D, 1, 2011, 2011, P19),
      e(W1, D, H, 1, 2011, 2011, P16),
      e(W1, H, J, 1, 2012, 2012, P17),
      e(W1, J, K, 1, 2012, 2012, P18),
      e(W2, A, B, 1, 2013, 2013, P03),
      e(W2, X, B, 1, 2015, 2015, P09),
      e(W2, B, D, 2, 2013, 2014, P14a),
      e(W2, Z1, Z2, 1, 2015, 2015, P10),
      e(W3, X, B, 1, 2015, 2015, P09),
      e(W3, B, D, 1, 2014, 2014, P14b),
      e(W3, Z1, Z2, 1, 2015, 2015, P10),
      e(W3, U1, Q, 1, 2016, 2016, P11),
      e(W3, U2, Q, 1, 2016, 2016, P12),
      e(W3, U3, Q, 1, 2016, 2016, P13)
    ) ++ k6(W2) ++ k6(W3)

  /** Hand-derived vertices (researchers with a dated publication) of every non-empty window. */
  private lazy val expectedVertices: Map[String, Set[String]] = Map(
    W1 -> (Set(A, B, D, H, J, K, S) ++ G),
    W2 -> (Set(A, B, X, D, Z1, Z2) ++ F),
    W3 -> (Set(B, D, X, Z1, Z2, U1, U2, U3, Q) ++ F)
  )

  /** Connected components of a window, computed here from the hand-derived edges and vertices. */
  private def expectedComponents(win: String): Map[String, Set[String]] =
    val adj = expectedEdges.toVector.filter(_._1 == win)
      .flatMap(x => Vector(x._2 -> x._3, x._3 -> x._2)).groupMap(_._1)(_._2)
    expectedVertices(win).map { v =>
      var seen = Set(v)
      var frontier = Set(v)
      while frontier.nonEmpty do
        frontier = frontier.flatMap(adj.getOrElse(_, Vector.empty)) -- seen
        seen ++= frontier
      v -> seen
    }.toMap

  private def yearWindow(win: String): YearWindow =
    val years = win.split('-').map(_.toInt)
    YearWindow(years(0), years(1))

  test(
    "coauthor edges: exact set, canonical order, summed weights, inclusive years, capped works"
  ) {
    val got: Set[E] = table("edges/coauthor").collect().map { r =>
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
    val expected = expectedEdges
    assert(expected.size == 45)
    assert(got.size == 45 && got == expected)
    got.foreach(x => assert(CanonicalOrder.compare(x._2, x._3) < 0, x))
    def support(win: String, x: String, y: String) =
      val (a, b) = pair(x, y)
      table("edges/coauthor_support").join(
        table("edges/coauthor").where(col("researcherA") === a && col("researcherB") === b &&
          col("windowKey") === win).select("edgeId"),
        Seq("edgeId")
      ).select("workId").collect().map(_.getString(0)).sorted.toVector
    assert(support(W1, A, B) == Vector(P01, P02))
    assert(support(W2, B, D) == Vector(P14a, P14b))
    assert(support(W2, X, B) == Vector(P09))
  }

  test("dropped pairs: one identity self-pair and one year-less pair, counted and never emitted") {
    val dropped = table("graph/dropped_pairs").collect()
    val byReason = dropped.groupBy(_.getAs[String]("dropReason")).view.mapValues(_.length).toMap
    assert(byReason == Map("self_pair_identity_resolution" -> 1, "no_year" -> 1))
    val self = dropped.find(_.getAs[String]("dropReason") == "self_pair_identity_resolution").get
    assert(self.getAs[String]("workId") == P09)
    assert(self.getAs[String]("researcherA") == X && self.getAs[String]("researcherB") == X)
    val noYear = dropped.find(_.getAs[String]("dropReason") == "no_year").get
    assert(noYear.getAs[String]("workId") == P05)
    val counters = ujson.read(text("run/run-metrics.json"))("counters")
    assert(counters("graph.pairs_dropped.self_pair_identity_resolution").num == 1.0)
    assert(counters("graph.pairs_dropped.no_year").num == 1.0)
    assert(counters("graph.same_source_author_pairs_kept_rejected").num == 1.0)
    assert(counters("identity.canonical_works_without_year").num == 1.0)
  }

  // ---------------------------------------------------------------------------------- metrics

  private lazy val metrics: Map[(String, String), Row] =
    table("metrics/researcher").collect()
      .map(r => (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) -> r).toMap

  /** P, C, T, M, W, responsible works (capped at 1), their full count, oversize works, coreness. */
  private def check(
      win: String,
      r: String,
      p: Long,
      c: Long,
      t: Long,
      mm: Long,
      wd: Double,
      mWork: String,
      mCount: Int,
      oversize: Long,
      core: Int
  ): Unit =
    val x = metrics((win, r))
    val tag = s"$win $r"
    assert(x.getAs[Long]("publicationCount") == p, s"P $tag")
    assert(x.getAs[Long]("distinctCoauthorCount") == c, s"C $tag")
    assert(x.getAs[Long]("totalCoauthorOccurrences") == t, s"T $tag")
    assert(math.abs(x.getAs[Double]("averageCoauthorsPerPaper") - t.toDouble / p) < 1e-12, tag)
    assert(x.getAs[Long]("maximumCoauthorsOnOnePaper") == mm, s"M $tag")
    assert(x.getAs[Double]("weightedDegree") == wd, s"W $tag")
    assert(strs(x, "maximumTeamWorkIds") == Vector(mWork), s"M works $tag")
    assert(x.getAs[Int]("maximumTeamWorkCount") == mCount, s"M work count $tag")
    assert(x.getAs[Long]("oversizeWorkCount") == oversize, s"oversize $tag")
    assert(x.getAs[Int]("coreness") == core, s"coreness $tag")

  test("metrics: giant oversize team counts in P, T, M but not C or W, with a visible gap") {
    // A in W1: P01, P02 (team 2) and P07 (team 30): T = 1 + 1 + 29 = 31, M = 29 on P07.
    check(W1, A, 3, 1, 31, 29, 2.0, P07, 1, 1, 1)
    G.foreach(g => check(W1, g, 1, 0, 29, 29, 0.0, P07, 1, 1, 0))
    G.foreach(g => assert(metrics((W1, g)).getAs[Any]("bridgeScore") == null))
    val pairCounter = ujson.read(text("run/run-metrics.json"))("counters")("metrics.oversize_teams")
    assert(pairCounter.num == 1.0)
  }

  test("metrics: single-author paper counts P with C = T = M = 0 and no bridge score") {
    check(W1, S, 1, 0, 0, 0, 0.0, P06, 1, 0, 0)
    assert(metrics((W1, S)).getAs[Any]("bridgeScore") == null)
    assert(metrics((W1, S)).getAs[Any]("bridgeMethod") == null)
  }

  test("metrics: every researcher-window row matches the hand-derived P, C, T, M, W") {
    check(W1, B, 3, 2, 3, 1, 3.0, P01, 3, 0, 1)
    check(W1, D, 2, 2, 2, 1, 2.0, P16, 2, 0, 1)
    check(W1, H, 2, 2, 2, 1, 2.0, P16, 2, 0, 1)
    check(W1, J, 2, 2, 2, 1, 2.0, P17, 2, 0, 1)
    check(W1, K, 1, 1, 1, 1, 1.0, P18, 1, 0, 1)
    check(W2, A, 1, 1, 1, 1, 1.0, P03, 1, 0, 1)
    // B in W2: P03, P09 (X counted once), P14a, P14b; coauthors A, X, D; B-D has weight 2.
    check(W2, B, 4, 3, 4, 1, 4.0, P03, 4, 0, 1)
    check(W2, X, 1, 1, 1, 1, 1.0, P09, 1, 0, 1)
    check(W2, D, 2, 1, 2, 1, 2.0, P14a, 2, 0, 1)
    check(W2, Z1, 1, 1, 1, 1, 1.0, P10, 1, 0, 1)
    check(W2, Z2, 1, 1, 1, 1, 1.0, P10, 1, 0, 1)
    F.foreach(f => check(W2, f, 1, 5, 5, 5, 5.0, P08, 1, 0, 5))
    check(W3, B, 2, 2, 2, 1, 2.0, P09, 2, 0, 1)
    check(W3, D, 1, 1, 1, 1, 1.0, P14b, 1, 0, 1)
    check(W3, X, 1, 1, 1, 1, 1.0, P09, 1, 0, 1)
    F.foreach(f => check(W3, f, 1, 5, 5, 5, 5.0, P08, 1, 0, 5))
    check(W3, U1, 1, 1, 1, 1, 1.0, P11, 1, 0, 1)
    check(W3, U2, 1, 1, 1, 1, 1.0, P12, 1, 0, 1)
    check(W3, U3, 1, 1, 1, 1, 1.0, P13, 1, 0, 1)
    check(W3, Q, 3, 3, 3, 1, 3.0, P11, 3, 0, 1)
    assert(metrics.size == 36 + 12 + 15)
    assert(!metrics.keySet.exists(_._2 == C), "C has only a year-less work")
    assert(!metrics.keySet.exists(_._1 == W4), "W4 has no work")
    assert(!metrics.contains((W3, A)))
  }

  test("bridge score equals 1 - sum (k_is / k_i)^2 recomputed from written communities and edges") {
    val comm = table("communities/members").collect()
      .map(r =>
        (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) ->
          r.getAs[String]("communityId")
      ).toMap
    val ends = table("edges/coauthor").collect().toVector.flatMap { r =>
      val (win, a, b, n) = (
        r.getAs[String]("windowKey"),
        r.getAs[String]("researcherA"),
        r.getAs[String]("researcherB"),
        r.getAs[Long]("jointPublicationCount").toDouble
      )
      Vector((win, a, b, n), (win, b, a, n))
    }
    val byVertex = ends.groupBy(x => (x._1, x._2))
    metrics.foreach { (key, row) =>
      byVertex.get(key) match
        case None => assert(row.getAs[Any]("bridgeScore") == null, key)
        case Some(es) =>
          val k = es.map(_._4).sum
          val perComm = es.groupBy(x => comm((x._1, x._3))).values.map(_.map(_._4).sum)
          val expected = 1.0 - perComm.map(s => (s / k) * (s / k)).sum
          assert(math.abs(row.getAs[Double]("bridgeScore") - expected) < 1e-12, key)
          assert(row.getAs[String]("bridgeMethod") == "participation-coefficient-v1")
    }
  }

  test("windows: inclusive boundaries, overlapping windows, and an empty window") {
    val s = table("windows/summary").collect().map(r => r.getAs[String]("windowKey") -> r).toMap
    def v(win: String, c: String) = s(win).getAs[Any](c)
    assert(s.keySet == Set(W1, W2, W3, W4))
    // W1: path A-B-D-H-J-K, S and 29 G researchers isolated.
    assert(v(W1, "vertices") == 36L && v(W1, "edges") == 5L && v(W1, "components") == 31L)
    assert(v(W1, "singletons") == 30L && v(W1, "largestComponentSize") == 6L)
    assert(v(W1, "largestComponentFraction") == 6.0 / 36.0)
    assert(v(W2, "vertices") == 12L && v(W2, "edges") == 19L && v(W2, "components") == 3L)
    assert(v(W2, "totalWeight") == 20L && v(W2, "largestComponentFraction") == 0.5)
    assert(v(W3, "vertices") == 15L && v(W3, "edges") == 21L && v(W3, "components") == 4L)
    assert(v(W4, "vertices") == 0L && v(W4, "edges") == 0L && v(W4, "components") == 0L)
    assert(v(W4, "largestComponentFraction") == null)
    // The overlap year 2014 (P08) is in both W2 and W3.
    assert(metrics.contains((W2, F.head)) && metrics.contains((W3, F.head)))
  }

  // ------------------------------------------------------------- cross-module graph IDs (m1)

  test("cross-module: metrics componentId is core ComponentId.ofMembers of the component") {
    expectedVertices.foreach { (win, vs) =>
      assert(metrics.keySet.filter(_._1 == win).map(_._2) == vs, win)
      val comps = expectedComponents(win)
      vs.foreach { r =>
        val want = ComponentId.ofMembers(yearWindow(win), GraphPolicy, comps(r)).toOption.get
        assert(metrics((win, r)).getAs[String]("componentId") == want, s"$win $r")
        assert(metrics((win, r)).getAs[Long]("componentSize") == comps(r).size.toLong, s"$win $r")
      }
    }
    val summary = table("components/summary").collect()
      .map(r => (r.getAs[String]("windowKey"), r.getAs[String]("componentId"))).toSet
    val want = expectedVertices.keySet.flatMap(win =>
      expectedComponents(win).values.toSet.map(ms =>
        (win, ComponentId.ofMembers(yearWindow(win), GraphPolicy, ms).toOption.get)
      )
    )
    assert(want.size == 31 + 3 + 4)
    assert(summary == want)
    val members = table("components/members").collect()
      .map(r =>
        (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) ->
          r.getAs[String]("componentId")
      ).toMap
    assert(members.keySet == metrics.keySet)
    members.foreach((k, id) => assert(metrics(k).getAs[String]("componentId") == id, k))
  }

  test("cross-module: metrics communityId is core CommunityId.of(window, policy, version, label)") {
    val members = table("communities/members").collect()
      .map(r =>
        (r.getAs[String]("windowKey"), r.getAs[String]("researcherId")) ->
          (r.getAs[String]("communityId"), r.getAs[String]("communitySeed"))
      ).toMap
    assert(members.keySet == metrics.keySet)
    members.foreach { case ((win, r), (cid, seed)) =>
      // The label is a researcher (vertex) of the same window graph.
      assert(expectedVertices(win).contains(seed), s"$win $r seed $seed")
      assert(
        cid == CommunityId.of(yearWindow(win), GraphPolicy, MetricVersion, seed).toOption.get,
        s"$win $r"
      )
      assert(metrics((win, r)).getAs[String]("communityId") == cid, s"$win $r")
      assert(metrics((win, r)).getAs[String]("metricVersion") == MetricVersion, s"$win $r")
    }
    // A community lies inside one component (components are hand-derived above).
    members.groupMap((k, v) => (k._1, v._1))((k, _) => k._2).foreach { case ((win, cid), rs) =>
      val comps = expectedComponents(win)
      assert(rs.map(comps).toSet.size == 1, s"$win $cid")
    }
    table("communities/summary").collect().foreach { r =>
      val win = r.getAs[String]("windowKey")
      assert(
        r.getAs[String]("communityId") == CommunityId.of(
          yearWindow(win),
          GraphPolicy,
          MetricVersion,
          r.getAs[String]("communitySeed")
        ).toOption.get,
        win
      )
    }
  }

  test("cross-module: path evidence IDs are core PathId.of(window, policy, nodes)") {
    val res = table("paths/results").collect()
    assert(res.length == 24)
    res.foreach { r =>
      val win = r.getAs[String]("windowKey")
      if r.isNullAt(r.fieldIndex("nodes")) then
        assert(r.isNullAt(r.fieldIndex("pathId")), r)
      else
        assert(
          r.getAs[String]("pathId") ==
            PathId.of(yearWindow(win), GraphPolicy, strs(r, "nodes")).toOption.get,
          r
        )
    }
    val byQ = res.map(r =>
      (r.getAs[String]("queryId"), r.getAs[String]("windowKey")) -> r.getAs[String]("pathId")
    ).toMap
    // Hand-derived nodes (see the paths test), IDs computed by core.
    val cap = PathId.of(yearWindow(W1), GraphPolicy, Vector(B, D, H, J)).toOption.get
    assert(byQ(("q-cap", W1)) == cap)
    Seq(W1, W2, W3).foreach(x =>
      assert(byQ(("q-self", x)) == PathId.of(yearWindow(x), GraphPolicy, Vector(D)).toOption.get, x)
    )
    Seq(W2, W3).foreach(x =>
      assert(
        byQ(("q-merged", x)) == PathId.of(yearWindow(x), GraphPolicy, Vector(X)).toOption.get,
        x
      )
    )
    // Hops cite the path they belong to.
    val hopIds = table("paths/hops").select("pathId").distinct().collect().map(_.getString(0))
    assert(hopIds.toSet == Set(cap))
  }

  // ---------------------------------------------------------------------------------- paths

  test("paths: cap boundary, depth exceeded, self, not connected, unknown, not in window") {
    val got = table("paths/results").collect().map(r =>
      (r.getAs[String]("queryId"), r.getAs[String]("windowKey")) -> r
    ).toMap
    assert(got.size == 24)
    def st(q: String, win: String) = got((q, win)).getAs[String]("status")
    def found(q: String, win: String) =
      val r = got((q, win))
      (r.getAs[String]("status"), r.getAs[Int]("length"), strs(r, "nodes"))
    assert(found("q-cap", W1) == ("FOUND", 3, Vector(B, D, H, J)))
    Seq(W2, W3, W4).foreach(x => assert(st("q-cap", x) == "NOT_IN_WINDOW", x))
    assert(st("q-over", W1) == "DEPTH_EXCEEDED")
    assert(got(("q-over", W1)).getAs[Any]("nodes") == null)
    Seq(W2, W3, W4).foreach(x => assert(st("q-over", x) == "NOT_IN_WINDOW", x))
    Seq(W1, W2, W3).foreach(x => assert(found("q-self", x) == ("FOUND", 0, Vector(D)), x))
    assert(st("q-self", W4) == "NOT_IN_WINDOW")
    assert(st("q-apart", W2) == "NOT_CONNECTED")
    Seq(W1, W3, W4).foreach(x => assert(st("q-apart", x) == "NOT_IN_WINDOW", x))
    Seq(W1, W2, W3, W4).foreach(x => assert(st("q-unknown", x) == "UNKNOWN_ENDPOINT", x))
    Seq(W2, W3).foreach(x => assert(found("q-merged", x) == ("FOUND", 0, Vector(X)), x))
    got.values.foreach(r => assert(r.getAs[Int]("maxDepth") == MaxDepth))
    val hops = table("paths/hops").where(col("queryId") === "q-cap").orderBy("hop").collect()
    assert(hops.map(h => (h.getAs[String]("fromId"), h.getAs[String]("toId"))).toVector ==
      Vector((B, D), (D, H), (H, J)))
    assert(hops.forall(_.getAs[String]("edgeId") != null))
    assert(table("paths/hops").where(col("queryId") =!= "q-cap").count() == 0L)
  }

  test("sampled path-length estimates per window, including the empty window") {
    val est = table("paths/length_estimates").collect()
      .map(r => r.getAs[String]("windowKey") -> r).toMap
    def chk(win: String, sources: Long, pairs: Long, avg: Double, eff: Int) =
      val r = est(win)
      assert(r.getAs[Long]("sampledSources") == sources, win)
      assert(r.getAs[Long]("reachablePairs") == pairs, win)
      assert(math.abs(r.getAs[Double]("averagePathLength") - avg) < 1e-12, win)
      assert(r.getAs[Int]("effectiveDiameter90") == eff, win)
      assert(!r.getAs[Boolean]("truncatedAtMaxDepth"), win)
    // W1 path of 6: pairs 10, 8, 6, 4, 2 at d = 1..5 -> 30 pairs, sum 70, 90% at d = 4.
    chk(W1, 36, 30, 70.0 / 30.0, 4)
    // W2: star of 4 (6 at d1, 6 at d2), K6 (30 at d1), Z pair (2 at d1).
    chk(W2, 12, 44, 50.0 / 44.0, 2)
    // W3: X-B-D (4, 2), K6 (30), Z (2), Q star of 4 (6, 6).
    chk(W3, 15, 50, 58.0 / 50.0, 2)
    val empty = est(W4)
    assert(empty.getAs[Long]("sampledSources") == 0L && empty.getAs[Long]("reachablePairs") == 0L)
    assert(empty.getAs[Any]("averagePathLength") == null)
  }

  // ---------------------------------------------------------------------------------- temporal

  test("temporal comparisons state unequal-length, overlapping, and gap limitations") {
    val cmp = table("temporal/comparisons").collect()
      .map(r =>
        (r.getAs[String]("fromWindow"), r.getAs[String]("toWindow"), r.getAs[String]("limitations"))
      ).toSet
    assert(cmp == Set(
      (W1, W2, "community-labels"),
      (W2, W3, "overlapping,community-labels"),
      (W3, W4, "unequal-length,gap,community-labels")
    ))
    val ch = table("temporal/changes").collect()
      .map(r =>
        (r.getAs[String]("fromWindow"), r.getAs[String]("researcherId")) -> r
      ).toMap
    val f1 = ch((W2, F.head))
    assert(f1.getAs[Boolean]("inFrom") && f1.getAs[Boolean]("inTo"))
    assert(f1.getAs[Double]("deltaP") == 0.0 && f1.getAs[Double]("deltaC") == 0.0)
    val a = ch((W1, A))
    assert(a.getAs[Boolean]("inFrom") && a.getAs[Boolean]("inTo"))
    assert(a.getAs[Double]("deltaP") == -2.0 && a.getAs[Double]("deltaM") == -28.0)
    // m8 (repair-04): Q is in W3 but not in W4, so every delta is NULL (absent is not 0).
    val q = ch((W3, Q))
    assert(q.getAs[Boolean]("inFrom") && !q.getAs[Boolean]("inTo"))
    assert(q.getAs[Long]("fromP") == 3L && q.isNullAt(q.fieldIndex("toP")))
    Seq("deltaP", "deltaC", "deltaT", "deltaA", "deltaM", "deltaW").foreach { d =>
      assert(q.isNullAt(q.fieldIndex(d)), s"$d of a researcher absent from the to-window")
    }
    // The reverse side: a researcher absent from the FROM window also has NULL deltas (X is in
    // W2 and W3 but not in W1).
    val x = ch((W1, X))
    assert(!x.getAs[Boolean]("inFrom") && x.getAs[Boolean]("inTo"))
    Seq("deltaP", "deltaC", "deltaT", "deltaA", "deltaM", "deltaW").foreach { d =>
      assert(x.isNullAt(x.fieldIndex(d)), s"$d of a researcher absent from the from-window")
    }
  }

  // ---------------------------------------------------------------------------------- rejects

  test("rejects: malformed, provenance-less, conflicting, and dangling records counted by reason") {
    val got = table("rejects").groupBy("stage", "reason").count().collect()
      .map(r => (r.getString(0), r.getString(1)) -> r.getLong(2)).toMap
    assert(got == Map(
      // works: no provenance, not JSON; teams: no provenance; pairs: members not canonical;
      // decisions: er-decision-v1, nested MatchDecision without provenance; oversize: no run ID.
      ("input", "decode_failed") -> 7L,
      ("input", "conflicting_duplicate") -> 1L, // P20 in two different contents
      ("identity", "er_decision_unknown_mention") -> 1L,
      ("graph", "pair_unknown_work") -> 2L, // P20 (rejected) and GHOST
      ("graph", "pair_unknown_mention") -> 1L, // P06 has no second author
      ("metrics", "team_unknown_work") -> 1L, // P20
      ("export", "affiliated_with_endpoint_missing") -> 1L // openalex:I999 has no node
    ))
    val byKind = table("rejects").where(col("reason") === "decode_failed")
      .groupBy("recordKind").count().collect().map(r => r.getString(0) -> r.getLong(1)).toMap
    assert(byKind == Map(
      "works" -> 2L,
      "teams" -> 1L,
      "pairs" -> 1L,
      "er-decisions" -> 2L,
      "oversize-teams" -> 1L
    ))
    assert(table("edges/affiliated_with").count() == 0L)
    val counters = ujson.read(text("run/run-metrics.json"))("counters")
    assert(counters("input.works.identical_duplicates_collapsed").num == 1.0)
    // The P08 report without provenance was not used: F researchers have no oversize work.
    assert(metrics((W2, F.head)).getAs[Long]("oversizeWorkCount") == 0L)
  }

  // ---------------------------------------------------------------------------------- run record

  test("run metrics record convergence of every iterative algorithm, including LPA") {
    val m = ujson.read(text("run/run-metrics.json"))
    val its = m("iterations").arr.toVector
    val algs = its.map(_("algorithm").str).toSet
    assert(Set(
      "connected-components",
      "work-identity-components",
      "label-propagation",
      "k-core-h-index",
      "bidirectional-bfs"
    ).subsetOf(algs))
    its.filter(i => i("algorithm").str != "bidirectional-bfs").foreach { i =>
      assert(i("converged").bool, i)
      assert(i("changes").arr.last.num == 0.0, i)
      assert(i("changes").arr.size == i("iterations").num.toInt, i)
    }
    assert(m("counters")("communities.not_converged").num == 0.0)
    assert(m("windows").arr.map(_("rule").str).toSet == Set("inclusive"))
  }

  test("a rerun of the same configuration is ALREADY_COMPLETE and rewrites nothing") {
    val dir = Path.of(run1.outputDir)
    val before = fileStates(dir)
    val again = SparkAnalytics.run(spark, cfg1)
    assert(again.status == "ALREADY_COMPLETE" && again.exitCode == 0)
    assert(again.runId == run1.runId)
    assert(fileStates(dir) == before)
  }

  test("shuffled input lines in several part files give the same logical outputs") {
    val run2 = SparkAnalytics.run(spark, cfg2)
    assert(run2.status == "COMPLETE" && run2.runId != run1.runId)
    // review-report-05 MIN-C (D-02): summaryId is NOT volatile. It depends only on the entity, the
    // document type, the summary format version and the text, so the same text in a shuffled,
    // re-partitioned input keeps its key. sourceVersion (metadata) digests the input files and
    // stays volatile. Phase 7 (D-04 m1): `snapshotId` is per-record run metadata like `runId`;
    // run2 uses another snapshot label (Snapshot2), so it differs for real and must be dropped.
    assert(cfg2.job.snapshot == Snapshot2 && cfg1.job.snapshot == Snapshot)
    def snapIds(o: RunOutcome) =
      table("semantic/summaries", o).select("snapshotId").distinct().collect()
        .map(_.getString(0)).toSet
    assert(snapIds(run1) == Set(Snapshot) && snapIds(run2) == Set(Snapshot2))
    val volatile = Set("provenance", "runId", "source", "snapshot", "snapshotId", "sourceVersion")
    def rows(o: RunOutcome, t: String) =
      val df = table(t, o)
      df.drop(df.columns.filter(volatile.contains).toIndexedSeq*).collect().map(_.toString)
        .sorted.toVector
    LogicalTables.foreach { t =>
      val (x, y) = (rows(run1, t), rows(run2, t))
      assert(x.nonEmpty || t == "edges/affiliated_with", t)
      assert(x == y, t)
    }
    def texts(o: RunOutcome) =
      table("semantic/summaries", o).select("documentType", "entityId", "windowKey", "text")
        .collect().map(_.toString).sorted.toVector
    assert(texts(run1) == texts(run2))
  }

  /** Every logical output table: equal across runs whose inputs are logically equal, once the
    * volatile run-metadata columns are dropped.
    */
  private val LogicalTables: Seq[String] = Seq(
    "nodes/researchers",
    "nodes/author_mentions",
    "nodes/works",
    "edges/authorship_records",
    "edges/authored",
    "edges/coauthor",
    "edges/coauthor_support",
    "edges/work_relations",
    "identity/internal_disagreements",
    "identity/contested_person_keys",
    "graph/dropped_pairs",
    "teams/publication_teams",
    "metrics/researcher",
    "metrics/researcher_works",
    "components/members",
    "components/summary",
    "communities/members",
    "communities/summary",
    "communities/cross_edges",
    "paths/results",
    "paths/hops",
    "paths/length_histogram",
    "paths/length_estimates",
    "temporal/changes",
    "temporal/comparisons",
    "windows/summary",
    "semantic/summaries", // with summaryId (MIN-C)
    "rejects"
  )

  test("summaryId: stable across snapshots for identical text, new when the text changes (D-02)") {
    // review-report-05 MIN-C, cross-module. A third run over the same fixture under a different
    // snapshot label, with one source title changed (P03). Documents whose text is unchanged keep
    // their summaryId across the two snapshots; documents whose text changed get a new one. Every
    // key is derived here through core (ChunkId over the entity ID, Spark's summary format
    // version, the document type and the core ContentHash of the text) and through Spark's own
    // helper, never pasted.
    val _ = run1
    val retitled = work(P03, Some(2013), Vector(sA, sB), "Retitled P03 for MIN-C")
    val base = lines
    // Precondition: works line 3 is P03 as the main fixture encodes it.
    assert(base.works(2) == WireCodec.encode(goodWorks(2)) && goodWorks(2).workId == P03)
    val changed = base.copy(works = base.works.updated(2, WireCodec.encode(retitled)))
    val settings3 = SparkPipelineFixture
      .write(root.resolve("in3"), root.resolve("out3"), changed, queries)
      .copy(snapshot = Snapshot + "-2")
    assert(settings3.snapshot != Snapshot)
    val cfg3 = EffectiveConfig.of(settings3, coreConfig(Windows, MaxDepth)).toOption.get
    val run3 = SparkAnalytics.run(spark, cfg3)
    assert(run3.status == "COMPLETE", run3.invariants.filter(_._2 > 0))
    assert(run3.invariants.get("summary_id_duplicate").contains(0L))

    def docs(o: RunOutcome): Map[(String, String, Option[String]), (String, String)] =
      table(
        "semantic/summaries",
        o
      ).select("documentType", "entityId", "windowKey", "summaryId", "text")
        .collect().map(r =>
          (r.getString(0), r.getString(1), Option(r.getString(2))) -> (
            r.getString(3),
            r.getString(4)
          )
        ).toMap
    val (a, b) = (docs(run1), docs(run3))
    assert(a.nonEmpty && a.keySet == b.keySet, (a.keySet diff b.keySet, b.keySet diff a.keySet))

    def derived(k: (String, String, Option[String]), text: String): String =
      val viaCore =
        ChunkId.of(k._2, Summaries.FormatVersion, k._1, None, ContentHash.of(text)).toOption.get
      val viaSpark = Summaries.summaryId(k._2, k._1, ContentHash.of(text)).toOption.get
      assert(viaCore == viaSpark, k)
      viaCore

    var same = 0
    var differ = 0
    a.foreach { case (k, (id1, text1)) =>
      val (id3, text3) = b(k)
      assert(id1 == derived(k, text1), k)
      assert(id3 == derived(k, text3), k)
      if text1 == text3 then
        same += 1
        assert(id3 == id1, s"identical text, different snapshot, new key: $k")
      else
        differ += 1
        assert(id3 != id1, s"changed text kept its key: $k")
    }
    // Both branches are exercised: most documents are unchanged, and the retitled P03 paper
    // document (at least) changed.
    assert(same > 0 && differ > 0, (same, differ))
    val p03 = b.collect { case (k, (_, t)) if k._1 == "paper" && t.contains("Retitled P03") => k }
    assert(p03.size == 1, b.keys.filter(_._1 == "paper"))
    assert(!a(p03.head)._2.contains("Retitled P03"))
    // Snapshot is metadata only: the provenance of run3's rows carries the new label.
    assert(
      table("semantic/summaries", run3).where(col("provenance.snapshot") =!= settings3.snapshot)
        .count() == 0L
    )

    // Phase 7 (D-04 m1): run3's per-record run metadata is run3's own, on every record (no NULL),
    // and its s3vectors manifest declares it as overwritten metadata under the new snapshot.
    val s3 = table("semantic/summaries", run3)
    assert(s3.count() == b.size.toLong)
    assert(s3.where(col("runId").isNull || col("runId") =!= run3.runId).count() == 0L)
    assert(
      s3.where(col("snapshotId").isNull || col("snapshotId") =!= settings3.snapshot).count() == 0L
    )
    val man3 = s3vectors(run3)
    assert(man3("manifestVersion").str == "spark-load-manifest-v3")
    assert(man3("runId").str == run3.runId)
    assert(man3("runScope").str == "bounded") // reference default: no SCHOLARCHAIN_RUN_SCOPE
    assert(man3("snapshotId").str == settings3.snapshot)
    assert(man3("snapshotIdRule").str.contains("provenance only, never identity or a key"))
    // D-05: all four manifests of run3 carry the run scope and its refusal rule.
    ManifestTargets.foreach { t =>
      val j = manifestOf(run3, t)
      assert(j("runScope").str == "bounded" && j("runScopeRule").str == ScopeRule, t)
      assert(!j("runScopeRule").str.contains(RetiredScopePhrase), t)
      assert(j("runId").str == run3.runId, t)
    }
    assert(man3("overwrittenMetadataColumns").arr.map(_.str).toVector == OverwrittenCols)
    // What a loader must overwrite really changed for an unchanged key: for a document whose text
    // (so whose summaryId) is the same in run1 and run3, runId and snapshotId differ.
    def meta(o: RunOutcome) =
      table("semantic/summaries", o).select("summaryId", "runId", "snapshotId").collect()
        .map(r => r.getString(0) -> (r.getString(1), r.getString(2))).toMap
    val (m1, m3) = (meta(run1), meta(run3))
    val shared = m1.keySet intersect m3.keySet
    assert(shared.size == same, (shared.size, same))
    shared.foreach { id =>
      assert(m1(id) == (run1.runId, Snapshot), id)
      assert(m3(id) == (run3.runId, settings3.snapshot), id)
    }
  }

  // ---------------------------------------------------------------------------------- run scope

  // Phase 7 Step 1b follow-up (test-engineer), human decision D-04 m1/m2, D-02. The same inputs
  // and the same job settings as run1 (same input dirs, same output root, same snapshot label);
  // only `run.scope` differs, set through the real core loader's environment layer
  // (SCHOLARCHAIN_RUN_SCOPE=full). run1 itself has no SCHOLARCHAIN_RUN_SCOPE: the reference
  // default `bounded` applies.
  private val FullEnv = Map("SCHOLARCHAIN_RUN_SCOPE" -> "full")
  private lazy val cfgFull: EffectiveConfig =
    EffectiveConfig.of(cfg1.job, coreConfig(Windows, MaxDepth, FullEnv)).toOption.get
  private lazy val runFull: RunOutcome =
    val _ = run1 // the bounded run exists first, in the same output root
    SparkAnalytics.run(spark, cfgFull)

  test("run scope: a full run of the bounded run's inputs gets its own run ID and directory") {
    assert(cfg1.runScope == RunScope.Bounded && cfgFull.runScope == RunScope.Full)
    assert(cfgFull.job == cfg1.job, "only the run scope may differ")
    assert(cfgFull.digest != cfg1.digest)
    assert(cfgFull.summaryConfigDigest == cfg1.summaryConfigDigest)
    val boundedDir = Path.of(run1.outputDir)
    val before = fileStates(boundedDir)
    val full = runFull
    // Not ALREADY_COMPLETE under the bounded run's ID: scope is run identity.
    assert(full.status == "COMPLETE" && full.exitCode == 0, full.invariants.filter(_._2 > 0))
    assert(full.runId != run1.runId)
    assert(full.outputDir != run1.outputDir)
    assert(!full.outputDir.startsWith(run1.outputDir) && !run1.outputDir.startsWith(full.outputDir))
    // The full run neither rewrote nor added a file inside the bounded run's directory.
    assert(fileStates(boundedDir) == before)
    // Each run's records and manifest carry its own run ID.
    Seq(run1, full).foreach { o =>
      assert(s3vectors(o)("runId").str == o.runId)
      assert(table("semantic/summaries", o).where(col("runId") =!= o.runId).count() == 0L)
    }
    // A rerun of the full configuration is ALREADY_COMPLETE under the FULL run's ID.
    val again = SparkAnalytics.run(spark, cfgFull)
    assert(again.status == "ALREADY_COMPLETE" && again.runId == full.runId)
  }

  test("run scope is in no key: bounded and full runs give identical rows and summaryIds") {
    // Same inputs, same snapshot label: only the run ID (and provenance, which holds it) differs.
    // sourceVersion is NOT dropped: the scope must not reach it (summaryConfigDigest, D-02).
    val volatile = Set("provenance", "runId")
    def rows(o: RunOutcome, t: String) =
      val df = table(t, o)
      df.drop(df.columns.filter(volatile.contains).toIndexedSeq*).collect().map(_.toString)
        .sorted.toVector
    LogicalTables.foreach { t =>
      val (x, y) = (rows(run1, t), rows(runFull, t))
      assert(x.nonEmpty || t == "edges/affiliated_with", t)
      assert(x == y, t)
    }
    type Doc = (String, String, Option[String])
    def docs(o: RunOutcome): Map[Doc, (String, String, String, String)] =
      table("semantic/summaries", o)
        .select(
          "documentType",
          "entityId",
          "windowKey",
          "summaryId",
          "text",
          "sourceVersion",
          "snapshotId"
        )
        .collect().map(r =>
          (r.getString(0), r.getString(1), Option(r.getString(2))) ->
            (r.getString(3), r.getString(4), r.getString(5), r.getString(6))
        ).toMap
    val (b, f) = (docs(run1), docs(runFull))
    assert(b.nonEmpty && b.keySet == f.keySet, (b.keySet diff f.keySet, f.keySet diff b.keySet))
    b.foreach { case (k, (id, txt, sv, snap)) =>
      val (idF, txtF, svF, snapF) = f(k)
      assert(idF == id, s"summaryId depends on the run scope: $k")
      assert(txtF == txt, k)
      assert(svF == sv, s"sourceVersion depends on the run scope: $k")
      assert(snap == Snapshot && snapF == Snapshot, k)
      // The key is the core derivation over (entity, type, text) only.
      val derived =
        ChunkId.of(k._2, Summaries.FormatVersion, k._1, None, ContentHash.of(txt)).toOption.get
      assert(id == derived, k)
    }
    def metrics(o: RunOutcome) = ujson.read(textOf(o, "run/run-metrics.json"))
    val (mb, mf) = (metrics(run1), metrics(runFull))
    assert(mb("summarySourceVersion").str == mf("summarySourceVersion").str)
    assert(mb("summaryConfigDigest").str == mf("summaryConfigDigest").str)
    assert(mb("configDigest").str != mf("configDigest").str)
  }

  test("manifest runScope is exactly a core RunScope wire string and parses with RunScope.parse") {
    assert(RunScope.values.map(_.wire).toVector == Vector("bounded", "full"))
    Seq(run1 -> RunScope.Bounded, runFull -> RunScope.Full).foreach { (o, scope) =>
      val j = s3vectors(o)
      val s = j("runScope").str
      assert(s == scope.wire && s == RunScope.render(scope), (o.runId, s))
      assert(RunScope.parse(s) == Right(scope), s)
      assert(j("manifestVersion").str == "spark-load-manifest-v3")
      // `snapshotId` is an s3vectors field only (D-05); the other three manifests are checked
      // for its absence in the D-05 test below.
      assert(j("snapshotId").str == Snapshot)
      assert(j("runStatus").str == "COMPLETE" && j("loadable").bool)
      // Run metrics record the same scope as the manifest.
      assert(ujson.read(textOf(o, "run/run-metrics.json"))("runScope").str == s)
    }
    // The two scopes never share a manifest value, so a loader keyed on (runScope, environment)
    // can tell them apart.
    assert(s3vectors(run1)("runScope").str != s3vectors(runFull)("runScope").str)
  }

  test("D-05: all four manifests carry runScope and the rule; DynamoDB keys on runId only") {
    Seq(run1 -> RunScope.Bounded, runFull -> RunScope.Full).foreach { (o, scope) =>
      ManifestTargets.foreach { t =>
        val j = manifestOf(o, t)
        assert(j("target").str == t && j("manifestVersion").str == "spark-load-manifest-v3", t)
        assert(j("runId").str == o.runId, t)
        assert(j("runScope").str == scope.wire, (t, j("runScope")))
        assert(RunScope.parse(j("runScope").str) == Right(scope), t)
        assert(j("runScopeRule").str == ScopeRule, t)
        assert(!j("runScopeRule").str.contains(RetiredScopePhrase), t)
        // snapshotId and its rule are s3vectors fields only (provenance, never identity or a key).
        val snapFields = Set("snapshotId", "snapshotIdRule").intersect(j.obj.keySet.toSet)
        if t == "s3vectors" then
          assert(snapFields == Set("snapshotId", "snapshotIdRule"), t)
          assert(j("snapshotId").str == Snapshot)
          assert(j("snapshotIdRule").str.contains("provenance only, never identity or a key"))
        else assert(snapFields.isEmpty, (t, snapFields))
        // runScope is never a per-table field or a column a loader keys on.
        j.obj.get("tables").foreach(_.arr.foreach { e =>
          assert(!e.obj.contains("runScope"), (t, e))
          assert(!e.obj.get("idColumn").contains(ujson.Str("runScope")), (t, e))
        })
      }
      // The DynamoDB run record: key {runId} only, runScope an attribute, conditional write.
      val items = manifestOf(o, "dynamodb")("items").arr
      val records = items.filter(_("role").str == "run-record")
      assert(records.size == 1, items)
      val rec = records.head
      assert(rec("key").obj.keySet.toSet == Set("runId") && rec("key")("runId").str == o.runId)
      assert(rec("attributes")("runScope").str == scope.wire)
      assert(rec("attributes")("status").str == "COMPLETE")
      assert(rec("condition").str == "attribute_not_exists(runId)")
      assert(!rec("key").obj.contains("runScope"))
    }
    // A loader comparing a target's recorded scope with the manifest sees different values for
    // the two runs in every manifest.
    ManifestTargets.foreach(t =>
      assert(manifestOf(run1, t)("runScope").str != manifestOf(runFull, t)("runScope").str, t)
    )
  }

  // ------------------------------------------------------------------ limits (NIT-3, D-06 b)

  /** Visible input files under the configured inputs, counted HERE from the directory tree
    * (independent of InputDigests): regular files whose name and every directory below the
    * configured path do not start with `_` or `.` (Hadoop `_SUCCESS`, `.crc` are skipped).
    */
  private def visibleFiles(roots: Vector[String]): Int =
    import scala.jdk.CollectionConverters.*
    roots.map { r =>
      val root = Path.of(r)
      val s = Files.walk(root)
      try
        s.iterator.asScala.filter(Files.isRegularFile(_)).count { p =>
          root.relativize(p).iterator.asScala.forall { seg =>
            val n = seg.toString
            !n.startsWith("_") && !n.startsWith(".")
          }
        }
      finally s.close()
    }.sum

  test("maxInputFiles through main's seam: the exact count runs, one fewer exits 2, no output") {
    val _ = run1
    val roots = cfg1.job.inputs.all.map(_._2)
    val n = visibleFiles(roots)
    // Hand count: works, teams, pairs, oversize-teams, venues (one part file each, parts = 1) and
    // the ER decisions file; `_SUCCESS` markers are not inputs.
    assert(n == 6, n)
    val env = coreConfigEither(Windows, MaxDepth, Map.empty)
    val dir = Path.of(run1.outputDir)
    val before = fileStates(dir)
    var executed = 0
    def execute(c: EffectiveConfig) =
      executed += 1
      SparkAnalytics.runChecked(spark, c)

    // At the limit: listing passes and the job runs; it finds run1's directory complete.
    val atLimit = cfg1.job.copy(maxInputFiles = n)
    val ok = SparkAnalytics.runConfigured(upickle.default.write(atLimit), env, execute)
    assert(executed == 1)
    assert(ok.map(o => (o.status, o.runId)) == Right(("ALREADY_COMPLETE", run1.runId)), ok)
    assert(SparkAnalytics.exitCode(ok) == 0)
    assert(fileStates(dir) == before)

    // One fewer, into fresh output and checkpoint locations (operational keys: same run ID).
    val out = root.resolve("out-limit-files")
    val ckpt = root.resolve("ckpt-limit-files")
    val under = cfg1.job.copy(
      maxInputFiles = n - 1,
      outputRoot = out.toString,
      checkpointDir = ckpt.toString
    )
    val refused = SparkAnalytics.runConfigured(upickle.default.write(under), env, execute)
    assert(executed == 2, "the limit is found by the job's listing, after configuration")
    assert(SparkAnalytics.exitCode(refused) == 2, refused)
    val errs = refused.left.toOption.getOrElse(fail(s"over the limit ran: $refused"))
    assert(errs.size == 1 && errs.head.startsWith(s"inputs: more than maxInputFiles = ${n - 1} "))
    // The last configured input with a file (er-decisions) is the one that passes the limit.
    assert(errs.head.contains("inputs.er-decisions"), errs)
    assert(!Files.exists(out) && !Files.exists(ckpt), (out, ckpt))
    assert(fileStates(dir) == before)
  }

  test("maxInputFiles counts files over every input together (three part files per input)") {
    // cfg2 lays each input out in three part files: 5 Hadoop kinds x 3 + ER x 3 = 18.
    val roots = cfg2.job.inputs.all.map(_._2)
    val n = visibleFiles(roots)
    assert(n == 18, n)
    val env = coreConfigEither(Windows, MaxDepth, Map.empty)
    // n - 3 is passed while listing the 6th input (er-decisions holds files 16-18): the count is
    // per run, not per input path (each input alone holds only 3).
    Seq(n - 1 -> "inputs.er-decisions", n - 3 -> "inputs.er-decisions", 3 -> "inputs.teams")
      .foreach { (limit, at) =>
        val out = root.resolve(s"out-limit-$limit")
        val ckpt = root.resolve(s"ckpt-limit-$limit")
        val s = cfg2.job.copy(
          maxInputFiles = limit,
          outputRoot = out.toString,
          checkpointDir = ckpt.toString
        )
        val r = SparkAnalytics.runConfigured(
          upickle.default.write(s),
          env,
          c => SparkAnalytics.runChecked(spark, c)
        )
        assert(SparkAnalytics.exitCode(r) == 2, (limit, r))
        val errs = r.left.toOption.getOrElse(fail(s"limit $limit ran: $r"))
        assert(errs.size == 1 && errs.head.contains(at), (limit, errs))
        assert(!Files.exists(out) && !Files.exists(ckpt), limit)
      }
  }

  test("maxPathQueries through main's seam: the exact count runs, one fewer exits 2 unrun") {
    val _ = run1
    val env = coreConfigEither(Windows, MaxDepth, Map.empty)
    val q = cfg1.job.pathQueries.size
    assert(q == queries.size && q == 6)
    var executed = 0
    def execute(c: EffectiveConfig) =
      executed += 1
      SparkAnalytics.runChecked(spark, c)
    val dir = Path.of(run1.outputDir)
    val before = fileStates(dir)
    val ok = SparkAnalytics.runConfigured(
      upickle.default.write(cfg1.job.copy(maxPathQueries = q)),
      env,
      execute
    )
    assert(executed == 1)
    assert(ok.map(o => (o.status, o.runId)) == Right(("ALREADY_COMPLETE", run1.runId)), ok)
    val out = root.resolve("out-limit-queries")
    val ckpt = root.resolve("ckpt-limit-queries")
    val refused = SparkAnalytics.runConfigured(
      upickle.default.write(
        cfg1.job.copy(
          maxPathQueries = q - 1,
          outputRoot = out.toString,
          checkpointDir = ckpt.toString
        )
      ),
      env,
      execute
    )
    // A settings error: found before the core layers or the job (execute is not called).
    assert(executed == 1, "the job ran on a path-query limit error")
    assert(refused == Left(Vector(s"pathQueries: $q queries exceed maxPathQueries = ${q - 1}")))
    assert(SparkAnalytics.exitCode(refused) == 2)
    assert(!Files.exists(out) && !Files.exists(ckpt))
    assert(fileStates(dir) == before)
  }

  test("every manifest metadata column is a column of every summaries record, non-null") {
    Seq(run1, runFull).foreach { o =>
      val j = s3vectors(o)
      val keyBound = j("keyBoundMetadataColumns").arr.map(_.str).toVector
      val overwritten = j("overwrittenMetadataColumns").arr.map(_.str).toVector
      assert(keyBound == KeyBoundCols && overwritten == OverwrittenCols)
      assert(j("metadataColumns").arr.map(_.str).toVector == keyBound ++ overwritten)
      assert(keyBound.toSet.intersect(overwritten.toSet).isEmpty)
      // The key and the text are not metadata, and the run scope is no per-record column.
      Seq(j("keyColumn").str, j("textColumn").str, "runScope").foreach(c =>
        assert(!(keyBound ++ overwritten).contains(c), c)
      )
      // The loader finds the table through the manifest, as a real loader does.
      val entries = j("tables").arr.filter(_("name").str == "semantic/summaries")
      assert(entries.size == 1, j("tables"))
      val e = entries.head
      assert(e("schemaVersion").str == "spark-semantic-summary-v2")
      assert(e("idColumn").str == "summaryId" && e("partitionColumns").arr.isEmpty)
      val df = spark.read.parquet(s"${j("outputRoot").str}/${e("path").str}")
      val n = df.count()
      assert(n > 0 && e("rowCount").num.toLong == n)
      assert(!df.columns.contains("runScope"))
      (keyBound ++ overwritten).foreach(c => assert(df.columns.contains(c), (c, df.columns.toSeq)))
      // Documented rule: windowKey is NULL exactly for paper and topic documents.
      (keyBound ++ overwritten).filter(_ != "windowKey").foreach { c =>
        assert(df.where(col(c).isNull).count() == 0L, s"NULL $c in ${o.runId}")
      }
      Seq("documentType", "entityId", "runId", "snapshotId", "sourceVersion", "metricVersion")
        .foreach(c =>
          assert(
            df.where(SF.trim(col(c)) === "")
              .count() == 0L,
            s"blank $c"
          )
        )
      val unwindowed = col("documentType").isin("paper", "topic")
      assert(df.where(col("windowKey").isNull && !unwindowed).count() == 0L)
      assert(df.where(col("windowKey").isNotNull && unwindowed).count() == 0L)
      // Both branches of the rule are exercised by this fixture.
      assert(df.where(unwindowed).count() > 0L && df.where(!unwindowed).count() > 0L)
      // Each document lists the IDs it was built from: non-empty, no NULL element.
      assert(df.where(SF.size(col("evidenceIds")) === 0).count() == 0L)
      assert(df.where(SF.expr("exists(evidenceIds, x -> x IS NULL)"))
        .count() == 0L)
      // Overwritten values are this run's: run ID, snapshot, metric version, and the source
      // version `<summarySourceVersion>#<window or all-years>` from run metrics.
      val ssv = ujson.read(textOf(o, "run/run-metrics.json"))("summarySourceVersion").str
      assert(df.where(col("runId") =!= o.runId).count() == 0L)
      assert(df.where(col("snapshotId") =!= j("snapshotId").str).count() == 0L)
      assert(df.where(col("metricVersion") =!= MetricVersion).count() == 0L)
      val expectedSv = SF.concat(
        SF.lit(ssv + "#"),
        SF.coalesce(
          col("windowKey"),
          SF.lit("all-years")
        )
      )
      assert(df.where(col("sourceVersion") =!= expectedSv).count() == 0L)
    }
  }

  test("an explicit bounded scope, and a padded ' full ', name the same runs as before") {
    val explicitBounded = EffectiveConfig
      .of(cfg1.job, coreConfig(Windows, MaxDepth, Map("SCHOLARCHAIN_RUN_SCOPE" -> "bounded")))
      .toOption.get
    assert(explicitBounded.digest == cfg1.digest, "the config source must not change run identity")
    val dir = Path.of(run1.outputDir)
    val before = fileStates(dir)
    val again = SparkAnalytics.run(spark, explicitBounded)
    assert(again.status == "ALREADY_COMPLETE" && again.runId == run1.runId)
    assert(fileStates(dir) == before)
    // The loader strips leading and trailing U+0020 only (core rule since Phase 7 D-06 a), so
    // " full " is the full scope, not a third one.
    val padded = EffectiveConfig
      .of(cfg1.job, coreConfig(Windows, MaxDepth, Map("SCHOLARCHAIN_RUN_SCOPE" -> " full ")))
      .toOption.get
    assert(padded.runScope == RunScope.Full && padded.digest == cfgFull.digest)
  }
