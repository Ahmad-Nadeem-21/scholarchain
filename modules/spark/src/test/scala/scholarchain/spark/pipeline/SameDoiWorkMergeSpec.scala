package scholarchain.spark.pipeline

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.apache.spark.sql.DataFrame

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{MatchOutcome, SourceType, WorkRecord}
import scholarchain.spark.{RunOutcome, SparkAnalytics}
import scholarchain.spark.config.{EffectiveConfig, InputPaths}
import scholarchain.spark.testkit.{Fixture, LocalSpark}
import scholarchain.spark.testkit.Fixture.{Slot, m}

/** P16-CS2-K1 (m1-diagnosis, feature test 6): one paper recorded by four sources (Crossref, DBLP,
  * and two OpenAlex records sharing one DOI), same authors Alice and Bob, all in 2020.
  *
  * Spark merges works only on ACCEPTED WORK_WORK decisions. Hand-derived expectations:
  *   - ACCEPTED on all 6 work pairs: one cluster, so 1 canonical work (3 non-primary), and the
  *     Alice-Bob edge has jointPublicationCount 1 with exactly 1 support row. The 3 non-primary
  *     works' pairs are dropped as non_primary_work (3 works x 1 pair).
  *   - CONFLICT on all 6 work pairs (what er-policy-v2 emitted for same-source OpenAlex duplicates,
  *     so they were never merged): 4 canonical works, and the edge is inflated to weight 4 with 4
  *     support rows. The 4 follows from this fixture, where all 4 works carry the pair; the
  *     production inflation observed in the data was weight 3 where it should be 1.
  *
  * Mention decisions (ACCEPTED, all 6 pairs per author) are identical in both runs, so the only
  * difference between the runs is the work decision outcome.
  */
class SameDoiWorkMergeSpec extends AnyFunSuite:
  private lazy val spark = LocalSpark.session

  private val Cr = "doi:10.1000/same"
  private val Db = "dblp:conf/t/Same"
  private val Oa1 = "openalex:W2001"
  private val Oa2 = "openalex:W2002"
  private val Ids = Vector(Cr, Db, Oa1, Oa2)
  private val Doi = "10.1000/same"

  private def work(id: String): WorkRecord =
    val base = Fixture.workRecord(
      id,
      Some(2020),
      Vector(Slot("Alice Ames", "Alice Ames"), Slot("Bob Bell", "Bob Bell"))
    ).copy(doi = Some(Doi))
    if id.startsWith("doi:") then
      base.copy(
        source = SourceType.Crossref,
        authors = base.authors.map(a => a.copy(sourceAuthorId = None)),
        provenance = base.provenance.copy(sourceDataset = SourceType.Crossref)
      )
    else base

  private def pairsOf[A](xs: Vector[A]): Vector[(A, A)] =
    for
      i <- xs.indices.toVector
      j <- (i + 1) until xs.size
    yield (xs(i), xs(j))

  private def decisions(workOutcome: MatchOutcome): Vector[String] =
    val workLines = pairsOf(Ids).map((x, y) =>
      Fixture.decision("WORK_WORK", x, y, workOutcome, "EXACT_ID")
    )
    val mentionLines = Vector(1, 2).flatMap(pos =>
      pairsOf(Ids).map((x, y) =>
        Fixture.decision(
          "MENTION_MENTION",
          m(x, pos),
          m(y, pos),
          MatchOutcome.Accepted,
          "PROBABILISTIC"
        )
      )
    )
    workLines ++ mentionLines

  private def lines(dir: Path, ls: Seq[String]): String =
    Files.createDirectories(dir)
    Files.write(dir.resolve("part-r-00000"), ls.map(_ + "\n").mkString.getBytes(UTF_8))
    dir.toString

  private def run(tag: String, workOutcome: MatchOutcome): (RunOutcome, String) =
    val root = LocalSpark.tempDir(s"same-doi-$tag")
    val in = root.resolve("in")
    val ws = Ids.map(work)
    val base = Fixture.write(root.resolve("unused"), root.resolve("out"))
    val er = Files.createDirectories(in.resolve("er")).resolve("decisions.jsonl")
    Files.write(er, decisions(workOutcome).map(_ + "\n").mkString.getBytes(UTF_8))
    val settings = base.settings.copy(
      inputs = InputPaths(
        works = Vector(lines(in.resolve("works"), ws.map(WireCodec.encode(_)))),
        teams =
          Vector(lines(in.resolve("teams"), ws.map(w => WireCodec.encode(Fixture.team(w))))),
        pairs = Vector(lines(
          in.resolve("pairs"),
          // Hadoop's rule (PairExpansion.sameSourceAuthor): a missing key is never "the same
          // author", unlike the test kit's naive None == None.
          ws.flatMap(w =>
            Fixture.pairs(w).map(p => WireCodec.encode(p.copy(sameSourceAuthor = false)))
          )
        )),
        oversizeTeams = Vector.empty,
        venues = Vector.empty,
        institutions = Vector.empty,
        topics = Vector.empty,
        erDecisions = Vector(er.toString)
      ),
      outputRoot = root.resolve("out").toString,
      checkpointDir = root.resolve("checkpoints").toString,
      pathQueries = Vector.empty
    )
    val cfg = EffectiveConfig.of(settings, Fixture.coreConfig("2020-2021", 2)).toOption.get
    val outcome = SparkAnalytics.run(spark, cfg)
    (outcome, outcome.outputDir)

  private def table(dir: String, name: String): DataFrame = spark.read.parquet(s"$dir/$name")

  private lazy val accepted = run("accepted", MatchOutcome.Accepted)
  private lazy val conflict = run("conflict", MatchOutcome.Conflict)

  private def edgeAndSupport(dir: String): (Seq[Long], Long) =
    val weights = table(dir, "edges/coauthor").collect().toSeq
      .map(_.getAs[Long]("jointPublicationCount"))
    (weights, table(dir, "edges/coauthor_support").count())

  test("ACCEPTED WORK_WORK on all 6 pairs: 1 canonical work, shared-author edge weight 1") {
    val (o, dir) = accepted
    assert(o.status == "COMPLETE", o.invariants.filter(_._2 > 0))
    assert(table(dir, "nodes/researchers").count() == 2L)
    val cw = table(dir, "nodes/works").collect()
    assert(cw.length == 1, cw.toSeq)
    assert(cw.head.getAs[Int]("memberCount") == 4)
    val (weights, support) = edgeAndSupport(dir)
    assert(weights == Seq(1L))
    assert(support == 1L)
    val dropped = table(dir, "graph/dropped_pairs").groupBy("dropReason").count().collect()
      .map(r => r.getString(0) -> r.getLong(1)).toMap
    assert(dropped == Map("non_primary_work" -> 3L))
  }

  test("CONFLICT WORK_WORK on all 6 pairs: 4 canonical works, edge inflated to weight 4") {
    val (o, dir) = conflict
    assert(o.status == "COMPLETE", o.invariants.filter(_._2 > 0))
    assert(table(dir, "nodes/researchers").count() == 2L)
    assert(table(dir, "nodes/works").count() == 4L)
    val (weights, support) = edgeAndSupport(dir)
    assert(weights == Seq(4L))
    assert(support == 4L)
  }
