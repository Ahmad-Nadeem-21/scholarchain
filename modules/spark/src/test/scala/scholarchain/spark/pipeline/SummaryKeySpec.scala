package scholarchain.spark.pipeline

import org.apache.spark.sql.{DataFrame, Row}
import org.apache.spark.sql.types.{StringType, StructField, StructType}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.core.model.{RunInput, SourceType}
import scholarchain.spark.testkit.Frames

/** The summaryId key (human decision D-02, Phase 6 repair-09), on hand-built documents.
  *
  * Expected key, by hand: core ChunkId.of(entityId, "spark-summary-format-v1", documentType, None,
  * ContentHash.of(text)). Nothing derived from the config digest, the inputs, the snapshot, or the
  * metric version is in it; `sourceVersion` and `metricVersion` are metadata columns.
  *
  * Each test also states the old (pre-D-02) formula, ChunkId.of(entityId, `<ssv>#<window>`,
  * documentType, None, textHash), and shows that it gives the opposite answer, so the test fails on
  * the old formula.
  */
class SummaryKeySpec extends AnyFunSuite:
  private val Schema = StructType(Seq(
    StructField("documentType", StringType, false),
    StructField("entityId", StringType, false),
    StructField("gk", StringType, true),
    StructField("text", StringType, false)
  ))

  private def docs(rows: (String, String, String, String)*): DataFrame =
    Frames.of(Schema, rows.map((t, e, g, x) => Row(t, e, g, x)))

  private val Alice = "res:alice"
  private val Bob = "res:bob"
  private val Early = "2020-2021"
  private val Late = "2022-2023"
  private val aliceEarly = "Researcher profile. Window: 2020-2021. Publications (P): 2."
  private val aliceLate = "Researcher profile. Window: 2022-2023. Publications (P): 1."
  private val paper = "Work dblp:conf/t/W1: source_title=\"Graphs\"."
  private val base = docs(
    ("researcher-profile", Alice, Early, aliceEarly),
    ("researcher-profile", Alice, Late, aliceLate),
    ("researcher-profile", Bob, Early, "Researcher profile. Window: 2020-2021. P: 3."),
    ("paper", "dblp:conf/t/W1", null, paper)
  )

  private val ConfigA = "sha256:" + "a" * 64
  private val ConfigB = "sha256:" + "b" * 64
  private def inputs(snapshot: String, institutions: String): Vector[RunInput] = Vector(
    RunInput(SourceType.Scholarchain, s"$snapshot#works", "/in/works", "sha256:" + "1" * 64),
    RunInput(SourceType.Scholarchain, s"$snapshot#institutions", "/in/inst", institutions)
  )
  // Two snapshots; the only changed input is the institutions file (not used by any summary).
  private val ssvA =
    InputDigests.summarySourceVersion(ConfigA, inputs("2024-06-01", "sha256:" + "2" * 64))
  private val ssvB =
    InputDigests.summarySourceVersion(ConfigA, inputs("2024-07-01", "sha256:" + "3" * 64))
  // A config-only change (for example the metric version, which is in the logical digest).
  private val ssvC =
    InputDigests.summarySourceVersion(ConfigB, inputs("2024-06-01", "sha256:" + "2" * 64))

  /** (documentType, entityId, gk) -> (summaryId, sourceVersion, metricVersion, textHash). */
  private def keys(df: DataFrame): Map[(String, String, String), (String, String, String, String)] =
    df.select(
      "documentType",
      "entityId",
      "gk",
      "summaryId",
      "sourceVersion",
      "metricVersion",
      "textHash"
    )
      .collect()
      .map(r =>
        (r.getString(0), r.getString(1), r.getString(2)) ->
          (r.getString(3), r.getString(4), r.getString(5), r.getString(6))
      ).toMap

  private def oldKey(entity: String, ssv: String, gk: String, docType: String, text: String) =
    ChunkId.of(
      entity,
      s"$ssv#${Option(gk).getOrElse("all-years")}",
      docType,
      None,
      ContentHash.of(text)
    )

  test("the format version is the documented constant and the key is the D-02 formula") {
    assert(Summaries.FormatVersion == "spark-summary-format-v1")
    val k = keys(Summaries.keyed(base, ssvA, "metrics-v1"))
    assert(k.size == 4)
    k.foreach { case ((t, e, _), (id, _, _, hash)) =>
      val expected =
        ChunkId.of(e, "spark-summary-format-v1", t, None, hash).toOption.get
      assert(id == expected, (t, e))
      assert(Summaries.summaryId(e, t, hash) == Right(expected))
    }
    assert(k(("researcher-profile", Alice, Early))._4 == ContentHash.of(aliceEarly))
  }

  test("same text in a new snapshot with one unrelated input file changed keeps the summaryId") {
    assert(ssvA != ssvB)
    val a = keys(Summaries.keyed(base, ssvA, "metrics-v1"))
    val b = keys(Summaries.keyed(base, ssvB, "metrics-v1"))
    assert(a.keySet == b.keySet)
    a.foreach { case (k, (id, sv, _, _)) =>
      assert(b(k)._1 == id, k)
      // The metadata column follows the new snapshot.
      assert(sv == s"$ssvA#${Option(k._3).getOrElse("all-years")}" && b(k)._2 != sv, k)
    }
    // The old formula re-keyed this unchanged text.
    assert(oldKey(Alice, ssvA, Early, "researcher-profile", aliceEarly) !=
      oldKey(Alice, ssvB, Early, "researcher-profile", aliceEarly))
  }

  test("changed text gives a different summaryId") {
    val changed = docs(("researcher-profile", Alice, Early, aliceEarly + " Coreness: 2."))
    val before =
      keys(Summaries.keyed(base, ssvA, "metrics-v1"))(("researcher-profile", Alice, Early))
    val after =
      keys(Summaries.keyed(changed, ssvA, "metrics-v1"))(("researcher-profile", Alice, Early))
    assert(after._1 != before._1 && after._4 != before._4)
    assert(after._2 == before._2) // same metadata, so the key change comes from the text alone
  }

  test("a metadata-only change (metricVersion, config-derived sourceVersion) keeps the key") {
    // Same text, other metadata. (In a full run a metricVersion change also changes community
    // IDs inside profile and community text; that is a text change, covered by the test above.)
    val a = keys(Summaries.keyed(base, ssvA, "metrics-v1"))
    val c = keys(Summaries.keyed(base, ssvC, "metrics-v2"))
    assert(ssvA != ssvC)
    a.foreach { case (k, (id, sv, mv, hash)) =>
      val (id2, sv2, mv2, hash2) = c(k)
      assert(id2 == id && hash2 == hash, k)
      assert(mv == "metrics-v1" && mv2 == "metrics-v2", k)
      assert(sv2 == s"$ssvC#${Option(k._3).getOrElse("all-years")}" && sv2 != sv, k)
    }
    assert(oldKey(Bob, ssvA, Early, "researcher-profile", "x") !=
      oldKey(Bob, ssvC, Early, "researcher-profile", "x"))
  }

  test("run metadata (runId, snapshotId) is per-record metadata and never changes the key") {
    // Phase 7 (D-04 m1, D-02): two runs that differ only in run ID and snapshot label (and run
    // scope, which is not a record column at all) give identical summaryIds, textHashes and
    // sourceVersions for identical text; only the two run-metadata columns differ.
    def recs(runId: String, snap: String) =
      Summaries.withRunMetadata(Summaries.keyed(base, ssvA, "metrics-v1"), runId, snap)
        .select("documentType", "entityId", "gk", "summaryId", "textHash", "runId", "snapshotId")
        .collect().map(r =>
          (r.getString(0), r.getString(1), r.getString(2)) ->
            (r.getString(3), r.getString(4), r.getString(5), r.getString(6))
        ).toMap
    val a = recs("run:v1:" + "a" * 32, "snap-bounded")
    val b = recs("run:v1:" + "b" * 32, "snap-full")
    assert(a.size == 4 && a.keySet == b.keySet)
    a.foreach { case (k, (id, hash, run, snap)) =>
      val (id2, hash2, run2, snap2) = b(k)
      assert(id2 == id && hash2 == hash, k)
      assert(id == Summaries.summaryId(k._2, k._1, hash).toOption.get, k)
      assert(run == "run:v1:" + "a" * 32 && run2 == "run:v1:" + "b" * 32, k)
      assert(snap == "snap-bounded" && snap2 == "snap-full", k)
    }
    // The run-metadata columns are exactly the two the manifest names besides the D-02 metadata.
    assert(Summaries.OverwrittenMetadataColumns ==
      Vector("runId", "snapshotId", "sourceVersion", "metricVersion", "evidenceIds"))
    assert(Summaries.SchemaVersion == "spark-semantic-summary-v2")
  }

  test("a summaryFormatVersion bump changes every key") {
    val v1 = keys(Summaries.keyed(base, ssvA, "metrics-v1"))
    val v2 = keys(Summaries.keyed(base, ssvA, "metrics-v1", "spark-summary-format-v2"))
    v1.foreach { case (k, (id, _, _, hash)) =>
      assert(v2(k)._1 != id && v2(k)._4 == hash, k)
      assert(v2(k)._1 == Summaries.summaryId(
        k._2,
        k._1,
        hash,
        "spark-summary-format-v2"
      ).toOption.get)
    }
  }

  test("keys stay unique per window; a duplicate key is counted by the invariant helper") {
    val k = keys(Summaries.keyed(base, ssvA, "metrics-v1"))
    // Alice's two windows: the window is in the text, so the keys differ.
    assert(k(("researcher-profile", Alice, Early))._1 != k(("researcher-profile", Alice, Late))._1)
    assert(Summaries.duplicateKeys(Summaries.keyed(base, ssvA, "metrics-v1")) == 0L)
    // Hand-built: one entity, type, and text in two windows would share one key. The run fails
    // this as invariant `summary_id_duplicate` instead of writing two rows under one key.
    val clash = docs(
      ("researcher-profile", Alice, Early, "same text"),
      ("researcher-profile", Alice, Late, "same text"),
      ("researcher-profile", Bob, Early, "same text")
    )
    assert(Summaries.duplicateKeys(Summaries.keyed(clash, ssvA, "metrics-v1")) == 1L)
  }
