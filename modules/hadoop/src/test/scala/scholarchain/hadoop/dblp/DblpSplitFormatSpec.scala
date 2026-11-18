package scholarchain.hadoop.dblp

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.zip.GZIPOutputStream

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.mapreduce.{Job, TaskAttemptID, TaskType}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}
import org.apache.hadoop.mapreduce.task.TaskAttemptContextImpl
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.{SourceType, WorkRecord}
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.*
import scholarchain.hadoop.testkit.{LocalHadoop, PipelineFixture}

/** Phase 15 hadoop-h5 (decision D-07 item 7): the DBLP subsets are uploaded UNCOMPRESSED, so
  * several mappers read one file. These tests drive the real DblpXmlInputFormat and
  * DblpRecordReader with FileSplits of an uncompressed file of the real record shape (prologue with
  * DOCTYPE and entity declarations used by later splits, multiline titles, entity references,
  * multi-byte UTF-8, comments and CDATA), and check that the union over all splits equals the
  * whole-file parse: each record exactly once, none lost.
  */
class DblpSplitFormatSpec extends AnyFunSuite:
  LocalHadoop.init()

  private val dir: Path = PipelineFixture.tempDir("split-format")

  private def conf(extra: Map[String, String] = Map.empty): Configuration =
    val c = LocalHadoop.conf()
    (PipelineFixture.settings() ++ extra).foreach((k, v) => c.set(k, v))
    c

  /** Real-shape prologue (DOCTYPE with internal subset: entities, comments mentioning records). */
  private def prologue(fillerEntities: Int = 0): String =
    val filler = (0 until fillerEntities)
      .map(i => f"<!ENTITY filler$i%05d \"${"v" * 40}\">\n")
      .mkString
    "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE dblp [\n" +
      "<!-- <article key=\"dtd/Ghost\"> is only a comment -->\n" +
      filler +
      "<!ENTITY uuml \"&#252;\">\n<!ENTITY ouml \"&#246;\">\n<!ENTITY eacute \"&#233;\">\n]>\n"

  /** One record: multiline title, entity references, multi-byte author names (2, 3 and 4 byte). */
  private def record(i: Int, extraTitle: String = ""): String =
    val kind = if i % 3 == 0 then "inproceedings" else "article"
    val venue = if kind == "article" then "journal" else "booktitle"
    s"""<$kind mdate="2024-01-01" key="j/split/R$i">
       |<author>M&uuml;ller $i</author>
       |<author>Zoë 李雷 😀 $i</author>
       |<title>Split &eacute;tude
       |of record $i &ouml;$extraTitle.</title>
       |<year>${2015 + i % 9}</year>
       |<$venue>Venue $i</$venue>
       |</$kind>
       |""".stripMargin

  private def body(n: Int): String =
    (0 until n).map { i =>
      val sep = if i % 7 == 0 then "<!-- <article key=\"c/Ghost\"></article> -->\n" else ""
      sep + record(i)
    }.mkString

  private def file(name: String, text: String): (Path, Array[Byte]) =
    val bytes = text.getBytes(UTF_8)
    val p = dir.resolve(name)
    Files.write(p, bytes)
    (p, bytes)

  private def readSplit(c: Configuration, split: FileSplit): Vector[(Long, Vector[Byte])] =
    val ctx = new TaskAttemptContextImpl(c, new TaskAttemptID("jt", 1, TaskType.MAP, 0, 0))
    val rr = new DblpXmlInputFormat().createRecordReader(split, ctx)
    rr.initialize(split, ctx)
    try
      val out = Vector.newBuilder[(Long, Vector[Byte])]
      while rr.nextKeyValue() do
        val v = rr.getCurrentValue
        out += ((rr.getCurrentKey.get, java.util.Arrays.copyOf(v.getBytes, v.getLength).toVector))
      out.result()
    finally rr.close()

  private def formatSplits(c: Configuration, p: Path): Vector[FileSplit] =
    val job = Job.getInstance(c)
    FileInputFormat.addInputPath(job, new org.apache.hadoop.fs.Path(p.toUri))
    new DblpXmlInputFormat().getSplits(job).asScala.toVector.map(_.asInstanceOf[FileSplit])

  private def whole(c: Configuration, p: Path, length: Long) =
    readSplit(c, new FileSplit(new org.apache.hadoop.fs.Path(p.toUri), 0, length, null))

  test("isSplitable: true for uncompressed .xml, false for .xml.gz") {
    val c = conf()
    val (xml, _) = file("a.xml", prologue() + "<dblp>\n" + body(2) + "</dblp>\n")
    val gz = dir.resolve("a.xml.gz")
    Files.write(gz, gzip(Files.readAllBytes(xml)))
    val fmt = new DblpXmlInputFormat
    val m = classOf[DblpXmlInputFormat].getDeclaredMethod(
      "isSplitable",
      classOf[org.apache.hadoop.mapreduce.JobContext],
      classOf[org.apache.hadoop.fs.Path]
    )
    m.setAccessible(true)
    val jc = Job.getInstance(c)
    assert(m.invoke(fmt, jc, new org.apache.hadoop.fs.Path(xml.toUri)) == java.lang.Boolean.TRUE)
    assert(m.invoke(fmt, jc, new org.apache.hadoop.fs.Path(gz.toUri)) == java.lang.Boolean.FALSE)
    // Through getSplits: a tiny split size cuts the .xml into many splits and the .xml.gz into one.
    val small = conf(Map("mapreduce.input.fileinputformat.split.maxsize" -> "64"))
    assert(formatSplits(small, xml).size > 10)
    assert(formatSplits(small, gz).size == 1)
  }

  /** FileInputFormat.getSplits: a chunk is cut while remaining/splitSize > 1.1 (SPLIT_SLOP). */
  private def expectedSplits(length: Long, size: Long): Int =
    var remaining = length
    var n = 0
    while remaining.toDouble / size > 1.1 do
      n += 1
      remaining -= size
    if remaining > 0 then n += 1
    n

  private def gzip(b: Array[Byte]): Array[Byte] =
    val bo = new ByteArrayOutputStream()
    val g = new GZIPOutputStream(bo)
    g.write(b); g.close()
    bo.toByteArray

  private val text = prologue(fillerEntities = 20) + "<dblp>\n" + body(40) + "</dblp>\n"
  private val (xmlPath, xmlBytes) = file("real-shape.xml", text)

  test("union over the splits of the real input format equals the whole-file parse, exactly once") {
    val c0 = conf()
    val all = whole(c0, xmlPath, xmlBytes.length.toLong)
    assert(all.size == 40)
    assert(all.map(_._1).distinct.size == 40)
    all.foreach { (off, bytes) =>
      assert(xmlBytes.slice(off.toInt, off.toInt + bytes.size).toVector == bytes)
      assert(bytes.head == '<'.toByte)
    }
    // Entities, multiline titles and multi-byte names are in the record bytes untouched.
    val first = new String(all.head._2.toArray, UTF_8)
    assert(first.contains("&uuml;") && first.contains("\n") && first.contains("李"))
    Seq(97, 256, 1000, 1024, 4099, 8192, 65536, 1 << 20).foreach { size =>
      val c = conf(Map("mapreduce.input.fileinputformat.split.maxsize" -> size.toString))
      val splits = formatSplits(c, xmlPath)
      val expected = expectedSplits(xmlBytes.length.toLong, size.toLong)
      assert(
        splits.size == expected,
        s"split size $size: ${splits.size} splits, expected $expected"
      )
      val union = splits.flatMap(readSplit(c, _))
      assert(union == all, s"split size $size")
      assert(union.map(_._1).distinct.size == union.size, s"duplicates at split size $size")
    }
  }

  test("a FileSplit cut at every byte (inside tags, entity references, multi-byte characters)") {
    val (p, bytes) = file(
      "small.xml",
      prologue() + "<dblp>\n" + body(4) + "</dblp>\n"
    )
    val c = conf()
    val all = whole(c, p, bytes.length.toLong)
    assert(all.size == 4)
    val fp = new org.apache.hadoop.fs.Path(p.toUri)
    val len = bytes.length.toLong
    val inEntity = new String(bytes, UTF_8).indexOf("&uuml;")
    val inMulti = new String(bytes, UTF_8).getBytes(UTF_8).indexOfSlice("李".getBytes(UTF_8))
    assert(inEntity > 0 && inMulti > 0)
    val bad = (0L to len).filter { cut =>
      val parts =
        readSplit(c, new FileSplit(fp, 0, cut, null)) ++
          readSplit(c, new FileSplit(fp, cut, len - cut, null))
      parts != all
    }
    assert(bad.isEmpty, s"cuts that lose or duplicate records: ${bad.take(20)}")
    // Cut points strictly inside the 3-byte character and inside the prologue are among the above.
    assert(inMulti + 1 < len && inEntity + 2 < len)
  }

  test("the dblp-extract job over uncompressed splits: each record accepted once, same works") {
    def runJob(tag: String, extra: Map[String, String]) =
      val root = PipelineFixture.tempDir(tag)
      val c = conf(extra)
      c.set(SettingKeys.input(DblpExtractJob.InputKind), xmlPath.toUri.toString)
      val s = PipelineFixture.settings() ++ extra
      c.set(SettingKeys.RunIdKey, PipelineFixture.runId(Vector(SourceType.Dblp -> xmlPath), s))
      c.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
      val r = DblpExtractJob.run(c)
      val out = root.resolve("out").resolve(JobSupport.runSegment(c.get(SettingKeys.RunIdKey)))
        .resolve(JobNames.DblpExtract)
      val ws = PipelineFixture.lines(out, "works")
        .map(l => WireCodec.decode[WorkRecord](l).fold(es => fail(es.mkString("; ")), identity))
      (r, ws.map(w => (w.sourceRecordId, w.title, w.authors.map(_.rawName))).sortBy(_._1))
    val (r0, w0) = runJob("split-job-whole", Map.empty)
    assert(r0.counters("INPUT_RECORDS") == 40 && r0.counters("ACCEPTED_RECORDS") == 40)
    assert(w0.size == 40)
    assert(w0.head._3.exists(_.contains("ü")) || w0.exists(_._3.exists(_.contains("ü"))))
    Seq(1000, 4099).foreach { size =>
      val (r, w) = runJob(
        s"split-job-$size",
        Map("mapreduce.input.fileinputformat.split.maxsize" -> size.toString)
      )
      assert(r.counters("INPUT_RECORDS") == 40, s"size $size")
      assert(r.counters("ACCEPTED_RECORDS") == 40, s"size $size")
      assert(r.counters("REJECTED_RECORDS") == 0, s"size $size")
      assert(w == w0, s"size $size")
    }
  }

  test("a gzip file is read whole by one reader: every record once, same as uncompressed") {
    val c = conf(Map("mapreduce.input.fileinputformat.split.maxsize" -> "512"))
    val gz = dir.resolve("real-shape.xml.gz")
    Files.write(gz, gzip(xmlBytes))
    val splits = formatSplits(c, gz)
    assert(splits.size == 1)
    val got = splits.flatMap(readSplit(c, _))
    assert(got == whole(conf(), xmlPath, xmlBytes.length.toLong))
  }

  test("a prologue near the 64 KiB cap: entities declared at its end serve every later split") {
    val pro = prologue(fillerEntities = 900) // about 60 KB of declarations
    val full = pro + "<dblp>\n" + body(30) + "</dblp>\n"
    val proBytes = pro.getBytes(UTF_8).length
    assert(proBytes > 55000 && proBytes < 65536, s"prologue is $proBytes bytes")
    val (p, bytes) = file("big-prologue.xml", full)
    val c = conf(Map(
      "mapreduce.input.fileinputformat.split.maxsize" -> "4096",
      SettingKeys.DblpMaxPrologueBytes -> "65536"
    ))
    val splits = formatSplits(c, p)
    assert(splits.size > 15)
    assert(splits.exists(s =>
      s.getStart > 0 && s.getStart < proBytes
    )) // boundaries in the prologue
    val union = splits.flatMap(readSplit(c, _))
    assert(union == whole(conf(), p, bytes.length.toLong))
    assert(union.size == 30)
    val root = PipelineFixture.tempDir("big-prologue-job")
    c.set(SettingKeys.input(DblpExtractJob.InputKind), p.toUri.toString)
    val s = PipelineFixture.settings() ++ Map(
      "mapreduce.input.fileinputformat.split.maxsize" -> "4096"
    )
    c.set(SettingKeys.RunIdKey, PipelineFixture.runId(Vector(SourceType.Dblp -> p), s))
    c.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    val r = DblpExtractJob.run(c)
    assert(r.counters("INPUT_RECORDS") == 30 && r.counters("ACCEPTED_RECORDS") == 30)
    assert(r.counters("REJECTED_RECORDS") == 0)
    // One byte over the cap: the entity subset cannot be decided, so the job fails, not guesses.
    val over = prologue(fillerEntities = 1500) + "<dblp>\n" + body(3) + "</dblp>\n"
    val (p2, _) = file("over-prologue.xml", over)
    val c2 = conf(Map(SettingKeys.DblpMaxPrologueBytes -> "65536"))
    c2.set(SettingKeys.input(DblpExtractJob.InputKind), p2.toUri.toString)
    val s2 = PipelineFixture.settings()
    c2.set(SettingKeys.RunIdKey, PipelineFixture.runId(Vector(SourceType.Dblp -> p2), s2))
    c2.set(SettingKeys.OutputRoot, PipelineFixture.tempDir("over-prologue-job").toUri.toString)
    assert(scala.util.Try(DblpExtractJob.run(c2)).isFailure)
  }

  test("the 1 MiB record cap: a record of exactly the cap is accepted, one byte more is rejected") {
    val cap = 1 << 20
    def sized(key: String, total: Int): String =
      val fixed = s"<article key=\"$key\"><title>".length + "</title></article>".length
      // multiline filler: many short lines, as a very long title would be
      val n = total - fixed
      val line = "word word word word\n"
      val filler = (line * (n / line.length)) + ("x" * (n % line.length))
      s"<article key=\"$key\"><title>$filler</title></article>"
    val exact = sized("j/cap/Exact", cap)
    val over = sized("j/cap/Over", cap + 1)
    assert(exact.getBytes(UTF_8).length == cap && over.getBytes(UTF_8).length == cap + 1)
    val txt = prologue() + "<dblp>\n" + record(1) + exact + "\n" +
      record(2) + over + "\n" + record(3) + "</dblp>\n"
    val (p, bytes) = file("cap.xml", txt)
    val extra = Map(
      SettingKeys.DblpMaxRecordBytes -> cap.toString,
      "mapreduce.input.fileinputformat.split.maxsize" -> "300000"
    )
    val c = conf(extra)
    val splits = formatSplits(c, p)
    assert(splits.size >= 7)
    val union = splits.flatMap(readSplit(c, _))
    assert(union.map(_._1).distinct.size == 5 && union.size == 5)
    assert(union.map(_._2.size) == Vector(
      record(1).getBytes(UTF_8).length - 1,
      cap,
      record(2).getBytes(UTF_8).length - 1,
      cap, // the oversize record is cut at exactly the cap
      record(3).getBytes(UTF_8).length - 1
    ))
    assert(bytes.length > 2 * cap)
    val root = PipelineFixture.tempDir("cap-job")
    c.set(SettingKeys.input(DblpExtractJob.InputKind), p.toUri.toString)
    val s = PipelineFixture.settings() ++ extra
    c.set(SettingKeys.RunIdKey, PipelineFixture.runId(Vector(SourceType.Dblp -> p), s))
    c.set(SettingKeys.OutputRoot, root.resolve("out").toUri.toString)
    val r = DblpExtractJob.run(c)
    assert(r.counters("INPUT_RECORDS") == 5)
    val rej = PipelineFixture.lines(
      root.resolve("out").resolve(JobSupport.runSegment(c.get(SettingKeys.RunIdKey)))
        .resolve(JobNames.DblpExtract),
      "rejects"
    ).map(RejectRecord.decode)
    assert(rej.map(x => (x.reasonCode, x.sourceRecordId)) ==
      Vector((ReasonCode.RECORD_TOO_LARGE, Some("j/cap/Over"))))
    assert(r.counters("ACCEPTED_RECORDS") == 4 && r.counters("REJECTED_RECORDS") == 1)
  }
