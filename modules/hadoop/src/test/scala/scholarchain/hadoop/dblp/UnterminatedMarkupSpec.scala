package scholarchain.hadoop.dblp

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 4 repair-03 (D11). Human-approved decision (Phase 4, repair-03): "reject and count". An
  * unterminated top-level comment, CDATA section, PI, or declaration is returned once, by the split
  * that contains its `<`, and rejected with UNTERMINATED_MARKUP; the records before it are
  * processed normally.
  */
class UnterminatedMarkupSpec extends AnyFunSuite:
  LocalHadoop.init()

  private val elements = PipelineFixture.elements.split(",").toSet

  /** What DblpRecordReader returns for one split: its records, then its unterminated markup. */
  private def split(bytes: Array[Byte], start: Int, end: Int, max: Int) =
    val s = DblpRecordScanner.forSplit(new ByteArrayInputStream(bytes), start, end, elements, max)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector ++ s.unterminatedMarkup

  /** Records only, from `next()`. */
  private def records(bytes: Array[Byte]) =
    val s = DblpRecordScanner.forSplit(
      new ByteArrayInputStream(bytes),
      0,
      bytes.length,
      elements,
      1 << 20
    )
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def view(rs: Vector[RawDblpRecord]) =
    rs.map(r => (r.offset, r.element, new String(r.bytes, UTF_8), r.complete))

  private val kept = "<article key=\"j/x/Kept\"><title>K</title></article>\n"
  private val lost = "<article key=\"j/x/Lost\"><title>L</title></article>\n</dblp>\n"
  private val head = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<dblp>\n" + kept

  private val openers = Vector("<!-- truncated\n", "<![CDATA[ truncated\n", "<?pi truncated\n")

  test("the reader returns unterminated top-level markup once, after the records, at every split") {
    openers.foreach { opener =>
      val text = head + opener + lost
      val bytes = text.getBytes(UTF_8)
      val whole = split(bytes, 0, bytes.length, 1 << 20)
      val at = head.length.toLong
      assert(whole.map(r => (r.offset, r.element, r.complete)) ==
        Vector((text.indexOf("<article").toLong, "article", true), (at, "", false)))
      assert(new String(whole(1).bytes, UTF_8) == opener + lost)
      // `next()` itself returns records only; the markup is reported separately.
      assert(records(bytes).map(_.element) == Vector("article"))
      assert(DblpRecordScanner.isUnterminatedMarkup(whole(1).bytes, whole(1).bytes.length))
      assert(!DblpRecordScanner.isUnterminatedMarkup(whole(0).bytes, whole(0).bytes.length))
      (0 to bytes.length).foreach { cut =>
        val parts = split(bytes, 0, cut, 1 << 20) ++ split(bytes, cut, bytes.length, 1 << 20)
        assert(view(parts) == view(whole), s"${opener.trim}: cut at $cut")
      }
      // The kept bytes are bounded by the record bound.
      assert(split(bytes, 0, bytes.length, 10)(1).bytes.length == 10)
    }
  }

  test("closed markup and markup open inside a record are not reported as unterminated") {
    val closed = (head + "<!-- fine -->\n" + lost).getBytes(UTF_8)
    assert(split(closed, 0, closed.length, 1 << 20).map(_.element) == Vector("article", "article"))
    val inRecord = (head + "<article key=\"j/x/Open\"><title><!-- open </title>\n").getBytes(UTF_8)
    val rs = split(inRecord, 0, inRecord.length, 1 << 20)
    assert(rs.map(r => (r.element, r.complete)) == Vector(("article", true), ("article", false)))
  }

  test("through dblp-extract: one UNTERMINATED_MARKUP reject, counted, identical for tiny splits") {
    openers.foreach { opener =>
      val bytes = (head + opener + lost).getBytes(UTF_8)
      val (r, dir) = run(bytes, Map.empty)
      val (rs, dirS) = run(bytes, Map("mapreduce.input.fileinputformat.split.maxsize" -> "7"))
      Vector((r, dir), (rs, dirS)).foreach { (res, d) =>
        assert(Counters.Required.map(c => c.toString -> res.counters(c.toString)).toMap == Map(
          "INPUT_RECORDS" -> 2L,
          "ACCEPTED_RECORDS" -> 1L,
          "REJECTED_RECORDS" -> 1L,
          "DUPLICATE_RECORDS" -> 0L,
          "CONFLICT_RECORDS" -> 0L,
          "OVERSIZE_BLOCKS" -> 0L,
          "OVERSIZE_AUTHOR_TEAMS" -> 0L,
          "EMITTED_PAIRS" -> 0L,
          "MISSING_KEY_RECORDS" -> 0L,
          "SCHEMA_FAILURE_RECORDS" -> 1L
        ))
        val rej = PipelineFixture.lines(d, "rejects").map(RejectRecord.decode)
        assert(rej.map(x => (x.reasonCode, x.inputOffset, x.sourceRecordId)) ==
          Vector((ReasonCode.UNTERMINATED_MARKUP, Some(head.length.toLong), None)))
        assert(rej.head.raw == opener + lost)
        assert(PipelineFixture.lines(d, "works")
          .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString), identity))
          .map(_.sourceRecordId) == Vector("j/x/Kept"))
      }
      // Each run has its own run ID (the split setting is part of it); everything else is equal.
      def logical(d: Path) =
        PipelineFixture.lines(d, "rejects").map(RejectRecord.decode).map(_.copy(runId = ""))
      assert(logical(dirS) == logical(dir))
    }
  }

  private var runs = 0

  private def run(bytes: Array[Byte], extra: Map[String, String]): (JobResult, Path) =
    runs += 1
    val root = PipelineFixture.tempDir(s"unterminated-$runs")
    val file = root.resolve("in").resolve("u.xml")
    Files.createDirectories(file.getParent)
    Files.write(file, bytes)
    val s = PipelineFixture.settings() ++ extra
    val conf = LocalHadoop.conf()
    s.foreach((k, v) => conf.set(k, v))
    conf.set(SettingKeys.input(DblpExtractJob.InputKind), file.toUri.toString)
    val runId = PipelineFixture.runId(Vector(SourceType.Dblp -> file), s)
    conf.set(SettingKeys.RunIdKey, runId)
    conf.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    val r = DblpExtractJob.run(conf)
    (r, root.resolve("out").resolve(JobSupport.runSegment(runId)).resolve(JobNames.DblpExtract))
