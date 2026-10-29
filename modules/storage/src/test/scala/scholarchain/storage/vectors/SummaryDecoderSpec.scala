package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.vectors.VectorFixtures.*

/** S4a: the decoder of `semantic/summaries` rows and the key model (D-02). */
class SummaryDecoderSpec extends AnyFunSuite:

  private val base = vectorRun()
  private val manifest: S3VectorsLoadManifest =
    S3VectorsManifestReader
      .parse(ujson.write(manifestJson(base.run, base.rows.size.toLong)))
      .fold(e => fail(e.message), identity)

  private def decode(rows: Vector[ujson.Obj], rowCount: Option[Long] = None) =
    val m =
      rowCount.fold(manifest)(n => manifest.copy(summaries = manifest.summaries.copy(rowCount = n)))
    SummaryDecoder.decode(m, rows)

  private def one(edit: ujson.Obj => Unit): DecodedSummaries =
    val rows = base.rows.map(copyRow)
    edit(rows.head)
    decode(rows).fold(e => fail(e.message), identity)

  private def rejectOf(d: DecodedSummaries): SummaryReject =
    assert(d.rejectedTotal == 1 && d.records.size == 4, s"${d.rejectedTotal} rejected")
    d.rejected.head.reason

  test("the five document types decode, each to its index type, in summaryId order") {
    val d = decode(base.rows).fold(e => fail(e.message), identity)
    assert(d.rejectedTotal == 0 && d.rejected.isEmpty && d.records.size == 5)
    assert(d.records.map(_.summaryId) == d.records.map(_.summaryId).sorted)
    assert(d.records.map(_.indexType).toSet == VectorIndexType.values.toSet)
    val profile = d.records.find(_.documentType == "researcher-profile").get
    assert(profile.windowKey.contains(
      Window
    ) && profile.entityId == scholarchain.storage.neptune.NeptuneFixtures.R1)
    assert(d.records.find(_.documentType == "paper").get.windowKey.isEmpty)
    assert(d.records.find(_.documentType == "topic").get.windowKey.isEmpty)
  }

  test("the vector key is the summaryId verbatim, and it is the core ChunkId of the record") {
    val d = decode(base.rows).fold(e => fail(e.message), identity)
    d.records.foreach { r =>
      val row = base.rows.find(_("summaryId").str == r.summaryId).get
      assert(r.vectorKey == row("summaryId").str, "taken verbatim from the row")
      assert(
        ChunkId.of(
          r.entityId,
          FormatVersion,
          r.documentType,
          None,
          r.textHash
        ) == Right(r.vectorKey)
      )
    }
  }

  test("serialization round trip: a record written back to a row decodes to the same record") {
    val d = decode(base.rows).fold(e => fail(e.message), identity)
    val rewritten = d.records.map { r =>
      val doc = Docs.find(x => x.entityId == r.entityId && x.documentType == r.documentType).get
      row(doc, r.runId, r.snapshotId, r.sourceVersion, r.metricVersion)
    }
    assert(decode(rewritten).map(_.records) == Right(d.records))
    // and through JSON text, as a reader of the Parquet-as-JSON rows would see it
    val viaText = rewritten.map(r => ujson.read(ujson.write(r)).asInstanceOf[ujson.Obj])
    assert(decode(viaText).map(_.records) == Right(d.records))
  }

  test("a record whose summaryId is not the key of its entity, type and text is rejected") {
    // a well-formed chunk ID, but of other text: it is in no row of the table
    val other = ChunkId
      .of(Docs.head.entityId, FormatVersion, "researcher-profile", None, ContentHash.of("other"))
      .fold(m => fail(m), identity)
    val r = rejectOf(one(_("summaryId") = other))
    assert(r.code == RejectCode.KeyMismatch && r.column.contains("summaryId"))
    assert(r.message.contains("expected"))
  }

  test(
    "a summaryId that is not a chunk ID at all is rejected, and a key is never recomputed into place"
  ) {
    val d = one(_("summaryId") = "not-a-key")
    assert(rejectOf(d).code == RejectCode.KeyMismatch)
    assert(!d.records.exists(_.summaryId == "not-a-key"))
  }

  test(
    "changed text under the old key is rejected (a key never silently refers to different text)"
  ) {
    val d = one(_("text") = "Different text, same key and same hash.")
    assert(rejectOf(d).code == RejectCode.TextHashMismatch)
  }

  test("a text hash that is not a sha256 content hash is rejected") {
    assert(rejectOf(one(_("textHash") = "md5:abc")).code == RejectCode.Malformed)
  }

  test("a text hash and key rebuilt for edited text are accepted only if consistent") {
    val doc = Docs.head.copy(text = "Edited text.")
    val rebuilt = row(doc, base.run.runId)
    val d = decode(rebuilt +: base.rows.tail).fold(e => fail(e.message), identity)
    assert(d.rejectedTotal == 0)
    assert(d.records.exists(r =>
      r.text == "Edited text." && r.textHash == ContentHash.of("Edited text.")
    ))
    assert(
      !d.records.exists(_.summaryId == base.rows.head("summaryId").str),
      "the text change is a new key"
    )
  }

  test("an unknown document type is rejected") {
    val r = rejectOf(one(_("documentType") = "institution"))
    assert(r.code == RejectCode.UnknownDocumentType)
  }

  test("every column is required: a missing one rejects the record with a typed reason") {
    SummaryColumns.All.toVector.sorted.foreach { c =>
      val d = one(_.value.remove(c))
      val r = rejectOf(d)
      assert(r.code == RejectCode.MissingColumn && r.column.contains(c), s"$c -> $r")
    }
  }

  test("a null in a required column is rejected; windowKey and nothing else may be null") {
    List(
      "summaryId",
      "documentType",
      "entityId",
      "text",
      "textHash",
      "evidenceIds",
      "sourceVersion",
      "metricVersion",
      "runId",
      "snapshotId"
    )
      .foreach { c =>
        val r = rejectOf(one(_(c) = ujson.Null))
        assert(r.code == RejectCode.NullValue && r.column.contains(c), s"$c -> $r")
      }
  }

  test("blank and wrongly typed values are rejected") {
    List("entityId", "sourceVersion", "metricVersion", "runId", "snapshotId").foreach { c =>
      assert(rejectOf(one(_(c) = "  ")).code == RejectCode.Blank, c)
      assert(rejectOf(one(_(c) = 7)).code == RejectCode.WrongType, c)
    }
    assert(rejectOf(one(_("evidenceIds") = "scr:v2:x")).code == RejectCode.WrongType)
    assert(rejectOf(one(_("evidenceIds") = ujson.Arr(1))).code == RejectCode.WrongType)
    assert(rejectOf(one(_("evidenceIds") = ujson.Arr(" "))).code == RejectCode.Blank)
    assert(rejectOf(one(_("provenance") = "x")).code == RejectCode.WrongType)
  }

  test("fields over their caps are rejected, not truncated") {
    assert(rejectOf(one(_("sourceVersion") = "v" * 257)).code == RejectCode.TooLong)
    assert(rejectOf(one(_("metricVersion") = "m" * 129)).code == RejectCode.TooLong)
    assert(rejectOf(one(_("evidenceIds") = ujson.Arr("e" * 257))).code == RejectCode.TooLong)
    assert(rejectOf(one(_("windowKey") = "2010-2014-x")).code == RejectCode.TooLong)
  }

  test("an empty evidence list is allowed") {
    val d = one(_("evidenceIds") = ujson.Arr())
    assert(d.rejectedTotal == 0)
  }

  test("a window on a paper or topic, or none on a profile, community or path, is rejected") {
    val withWindow = base.rows.map(copyRow)
    val paperIdx = withWindow.indexWhere(_("documentType").str == "paper")
    withWindow(paperIdx)("windowKey") = Window
    assert(rejectOf(decode(withWindow).fold(
      e => fail(e.message),
      identity
    )).code == RejectCode.WindowMismatch)
    List("researcher-profile", "community", "collaboration-path").foreach { t =>
      val rows = base.rows.map(copyRow)
      rows.find(_("documentType").str == t).get("windowKey") = ujson.Null
      val r = rejectOf(decode(rows).fold(e => fail(e.message), identity))
      assert(r.code == RejectCode.WindowMismatch, t)
    }
  }

  test("a malformed window key is rejected") {
    List("2014-2010", "20-30", "2010_2014", "abcd-efgh").foreach { w =>
      val r = rejectOf(one(_("windowKey") = w))
      assert(r.column.contains("windowKey"), w)
    }
  }

  test("a record of another run, or another snapshot, is rejected (also inside provenance)") {
    val otherRun = "run:v1:" + "0" * 32
    assert(rejectOf(one(_("runId") = otherRun)).code == RejectCode.RunMismatch)
    assert(rejectOf(one(_("snapshotId") = "2020-01-01")).code == RejectCode.RunMismatch)
    assert(rejectOf(one(_("provenance")("runId") = otherRun)).code == RejectCode.RunMismatch)
    assert(rejectOf(one(_("provenance")("snapshot") = "2020-01-01")).code == RejectCode.RunMismatch)
    assert(rejectOf(one(_("provenance")("contentHash") =
      ContentHash.of("x")
    )).code == RejectCode.RunMismatch)
    assert(rejectOf(one(_("provenance").obj.remove("contentHash"))).code == RejectCode.RunMismatch)
  }

  test("an unknown column is rejected: the record schema is pinned") {
    val r = rejectOf(one(_("extraColumn") = 1))
    assert(r.code == RejectCode.UnknownColumn && r.message.contains("extraColumn"))
  }

  test("a duplicate summaryId refuses the whole run, not just the second row") {
    val rows = base.rows.map(copyRow)
    val dup = copyRow(rows.head)
    val e = decode(rows :+ dup).left.getOrElse(fail("a duplicate was accepted"))
    // row count must also match: give the manifest one more row so only the duplicate is at fault
    val withCount =
      decode(rows :+ dup, rowCount = Some(6L)).left.getOrElse(fail("a duplicate was accepted"))
    assert(e.isInstanceOf[StorageError.IntegrityFailure])
    assert(withCount.isInstanceOf[StorageError.Invalid])
    assert(withCount.message.contains("more than once") && withCount.message.contains(
      rows.head("summaryId").str
    ))
  }

  test("a duplicate of a rejected row is still a duplicate") {
    val rows = base.rows.map(copyRow)
    val a = copyRow(rows.head)
    a("text") = "tampered"
    val e = decode(rows :+ a, rowCount = Some(6L))
    assert(e.left.exists(_.isInstanceOf[StorageError.Invalid]), e.toString)
  }

  test("the decoded order does not depend on the row order") {
    val forward = decode(base.rows).map(_.records)
    val reversed = decode(base.rows.reverse).map(_.records)
    assert(forward == reversed && forward.isRight)
  }

  test("the row count must be the manifest's rowCount, and is bounded") {
    val short = decode(base.rows.drop(1))
    assert(short.left.exists(_.isInstanceOf[StorageError.IntegrityFailure]), short.toString)
    val big = SummaryDecoder.decode(manifest, base.rows, maxRows = 3)
    assert(big.left.exists(_.isInstanceOf[StorageError.TooLarge]), big.toString)
  }

  test("an over-long text is rejected") {
    val big = "x" * (SummaryDecoder.MaxTextBytes + 1)
    val doc = Docs.head.copy(text = big)
    val rows = row(doc, base.run.runId) +: base.rows.tail
    val d = decode(rows).fold(e => fail(e.message), identity)
    assert(d.rejectedTotal == 1 && d.rejected.head.reason.code == RejectCode.TooLong)
  }

  test("only the first rejects keep their detail, but the total is exact") {
    val n = SummaryDecoder.MaxRetainedRejects + 20
    val rows = (1 to n).toVector.map { i =>
      val doc = Docs.head.copy(entityId = Docs.head.entityId, text = s"text $i")
      val r = row(doc, base.run.runId)
      r("runId") = "run:v1:" + "0" * 32
      r
    }
    val m = manifest.copy(summaries = manifest.summaries.copy(rowCount = n.toLong))
    val d = SummaryDecoder.decode(m, rows).fold(e => fail(e.message), identity)
    assert(d.records.isEmpty && d.rejectedTotal == n)
    assert(d.rejected.size == SummaryDecoder.MaxRetainedRejects)
    assert(d.rejected.head.row == 0 && d.rejected.forall(_.reason.code == RejectCode.RunMismatch))
  }

  test("reject messages are printable ASCII even for hostile values") {
    val bidi = Character.toString(0x202e)
    val d = one(_("documentType") = s"inst${bidi}itution\u0000")
    val m = rejectOf(d).message
    assert(m.nonEmpty && m.forall(c => c >= 0x20 && c <= 0x7e), m)
  }

  test("the fixture run has the snapshot the manifest names") {
    assert(manifest.snapshotId == Fixtures.Snapshot)
  }
