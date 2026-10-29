package scholarchain.spark.pipeline

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.functions.*
import org.apache.spark.sql.types.*
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{AnchorMention, MentionId, ResearcherAnchor, ResearcherId}
import scholarchain.core.model.SourceType
import scholarchain.spark.testkit.Frames

/** Known identity graph for the scheme-v2 anchor rule: Spark's distributed anchors and researcher
  * IDs (Anchors) must equal the core reference implementation, ResearcherAnchor.assign, plus
  * ResearcherId.anchored over its output (review-02 m4, test-engineer request mirrored here).
  *
  * Clusters (label: mentions as (work source, sourceAuthorId)):
  * {{{
  *   C1 linked : dblp "Pell Ruskin 0002", dblp " Pell<nbsp> Ruskin 0002" (normalized-equal: one key,
  *               never contested by itself), openalex "A123"
  *               -> keys {dblp-person:Pell Ruskin 0002, openalex-author:A123}; anchor dblp-person
  *   C2 linked : dblp "Ann Lee", openalex "https://openalex.org/a777"
  *   C3 linked : dblp "Ann Lee", semantic_scholar "999"
  *               -> "dblp-person:Ann Lee" is contested (C2 and C3): C2 anchors openalex-author:A777,
  *                  C3 anchors s2-author:999
  *   C4 linked : crossref "x" (no anchor namespace), dblp with no ID -> keyless: smallest mention
  *   C5 linked : dblp "Bo Wu", dblp "Bo Wu " ; C6 linked: dblp "Bo Wu", dblp "Bo  Wu"
  *               -> "dblp-person:Bo Wu" contested; both fall back to their smallest mention
  *   S1 single : dblp "Pell Ruskin 0002" (same key as C1; singletons never contest) -> mention
  *   S2 single : openalex "not-an-id" (does not normalize) -> mention
  *   S3 single : crossref, no ID -> mention
  * }}}
  */
class AnchorSpec extends AnyFunSuite:
  private val Policy = "identity-anchor-test-v1"
  // U+00A0 (no-break space), built from its code point so the source holds no invisible literal.
  private val Nbsp: String = new String(Character.toChars(0xa0))
  private def mid(work: Int, pos: Int): String =
    MentionId.of(f"dblp:conf/anchor/P$work%02d", pos).toOption.get

  private val ds = Map(
    "dblp" -> SourceType.Dblp,
    "openalex" -> SourceType.OpenAlex,
    "semantic_scholar" -> SourceType.SemanticScholar,
    "crossref" -> SourceType.Crossref
  )

  /** (cluster label, mention ID, source dataset wire, sourceAuthorId) */
  private val rows: Vector[(String, String, String, Option[String])] = Vector(
    ("C1", mid(1, 1), "dblp", Some("Pell Ruskin 0002")),
    ("C1", mid(2, 1), "dblp", Some(" Pell" + Nbsp + " Ruskin 0002")),
    ("C1", mid(3, 1), "openalex", Some("A123")),
    ("C2", mid(4, 1), "dblp", Some("Ann Lee")),
    ("C2", mid(5, 1), "openalex", Some("https://openalex.org/a777")),
    ("C3", mid(6, 1), "dblp", Some("Ann Lee")),
    ("C3", mid(7, 1), "semantic_scholar", Some("999")),
    ("C4", mid(8, 1), "crossref", Some("x")),
    ("C4", mid(9, 1), "dblp", None),
    ("C5", mid(10, 1), "dblp", Some("Bo Wu")),
    ("C5", mid(11, 1), "dblp", Some("Bo Wu ")),
    ("C6", mid(12, 1), "dblp", Some("Bo Wu")),
    ("C6", mid(13, 1), "dblp", Some("Bo  Wu")),
    ("S1", mid(14, 1), "dblp", Some("Pell Ruskin 0002")),
    ("S2", mid(15, 1), "openalex", Some("not-an-id")),
    ("S3", mid(16, 1), "crossref", None)
  )

  private val labels = rows.map(_._1).distinct

  private val Schema = StructType(Seq(
    StructField("label", StringType, false),
    StructField("mentionId", StringType, false),
    StructField("sourceDataset", StringType, false),
    StructField("sourceAuthorId", StringType, true)
  ))

  private def frame(rs: Vector[(String, String, String, Option[String])]): DataFrame =
    Frames.of(Schema, rs.map((l, m, s, a) => Row(l, m, s, a.orNull)))

  /** Core reference: ResearcherAnchor.assign over the same clusters, by label. */
  private lazy val reference: Map[String, ResearcherAnchor] =
    val clusters = labels.map(l =>
      rows.filter(_._1 == l).map((_, m, s, a) => AnchorMention(m, ds(s), a))
    )
    labels.zip(ResearcherAnchor.assign(clusters).fold(e => fail(e), identity)).toMap

  private lazy val result = Anchors.run(frame(rows), Policy)
  private lazy val got: Map[String, Row] =
    result.clusters.collect().map(r => r.getAs[String]("label") -> r).toMap

  test("anchors and researcher IDs equal ResearcherAnchor.assign and ResearcherId.anchored") {
    assert(got.keySet == labels.toSet)
    labels.foreach { l =>
      val r = got(l)
      val a = reference(l)
      assert(r.getAs[String]("anchorKind") == a.kind.wire, l)
      assert(r.getAs[String]("anchorKey") == a.key, l)
      assert(r.getAs[String]("researcherId") == ResearcherId.anchored(Policy, a).toOption.get, l)
      assert(ResearcherId.isAnchored(r.getAs[String]("researcherId")), l)
    }
  }

  test("hand-checked anchors: contested keys fall through; repeated keys do not contest") {
    def anchor(l: String) = (got(l).getAs[String]("anchorKind"), got(l).getAs[String]("anchorKey"))
    assert(anchor("C1") == ("person-key", "dblp-person:Pell Ruskin 0002"))
    assert(anchor("C2") == ("person-key", "openalex-author:A777"))
    assert(anchor("C3") == ("person-key", "s2-author:999"))
    assert(anchor("C4") == ("mention", Seq(mid(8, 1), mid(9, 1)).min))
    assert(anchor("C5") == ("mention", Seq(mid(10, 1), mid(11, 1)).min))
    assert(anchor("C6") == ("mention", Seq(mid(12, 1), mid(13, 1)).min))
    assert(anchor("S1") == ("mention", mid(14, 1)))
    assert(anchor("S2") == ("mention", mid(15, 1)))
    assert(anchor("S3") == ("mention", mid(16, 1)))
    // Singletons use ResearcherId.unlinked.
    Seq("S1" -> mid(14, 1), "S2" -> mid(15, 1), "S3" -> mid(16, 1)).foreach((l, m) =>
      assert(got(l).getAs[String]("researcherId") == ResearcherId.unlinked(Policy, m).toOption.get)
    )
    // The run-wide contested set equals the core one.
    val contested = result.contested.collect()
      .map(r => r.getAs[String]("personKey") -> r.getAs[Long]("linkedClusters")).toMap
    assert(contested == Map("dblp-person:Ann Lee" -> 2L, "dblp-person:Bo Wu" -> 2L))
    val coreContested = ResearcherAnchor.contestedKeys(labels.map(l =>
      rows.filter(_._1 == l).map((_, m, s, a) => AnchorMention(m, ds(s), a))
    ))
    assert(contested.keySet == coreContested)
    // C1's two normalized-equal DBLP keys are one key.
    assert(got("C1").getAs[scala.collection.Seq[String]]("personKeys").toVector ==
      Vector("dblp-person:Pell Ruskin 0002", "openalex-author:A123"))
  }

  test("contested keys are computed over the whole run, not per partition or cluster subset") {
    // C2 alone would anchor on its DBLP key; only with C3 in the same run is it contested.
    val alone = Anchors.run(frame(rows.filter(_._1 == "C2")), Policy).clusters.collect().head
    assert(alone.getAs[String]("anchorKey") == "dblp-person:Ann Lee")
    assert(got("C2").getAs[String]("anchorKey") == "openalex-author:A777")
  }

  test("run checks: v1 IDs and IDs shared by two clusters are counted (m3, m4)") {
    assert(Anchors.checks(result.clusters) == (0L, 0L))
    val c1 = got("C1").getAs[String]("researcherId")
    val v1 = ResearcherId.provisional(Policy, mid(16, 1)).toOption.get
    val schema = StructType(Seq(
      StructField("label", StringType, false),
      StructField("researcherId", StringType, true)
    ))
    val doctored = result.clusters.select("label", "researcherId")
      .unionByName(Frames.of(schema, Seq(Row("CX", c1), Row("CY", v1))))
    assert(Anchors.checks(doctored) == (1L, 1L))
    val ids = Frames.of(
      StructType(Seq(StructField("ids", ArrayType(StringType, true), true))),
      Seq(Row(Seq(c1, v1)), Row(Seq(c1)))
    )
    assert(Anchors.nonAnchored(Seq(ids -> "ids", doctored -> "researcherId")) == 1L)
    assert(Anchors.nonAnchored(Seq(result.clusters -> "researcherId")) == 0L)
  }
