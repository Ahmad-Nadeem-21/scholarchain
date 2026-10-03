package scholarchain.tests.adversarial

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.nio.file.Path

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.WorkRecord
import scholarchain.core.validation.Validators.given
import scholarchain.hadoop.common.{JobNames, JobResult, SettingKeys}
import scholarchain.hadoop.dblp.{DblpExtractJob, DblpRecordScanner, RawDblpRecord}
import scholarchain.tests.support.{LocalMr, MrFixture, SyntheticOrcids}

/** Phase 4 repair-05: the layout dataset-engineer observed in the real DBLP file, rebuilt as a
  * SYNTHETIC fixture (no real name, key, or iD): `encoding="ISO-8859-1"`, `<!DOCTYPE dblp SYSTEM
  * "dblp.dtd">` with named entities resolved through the configured DTD, `publtype="encyclopedia"`
  * on every record, most record start tags directly after the previous end tag on the same line
  * (`</incollection><incollection mdate=... key=...>`), Latin-1 bytes in names and titles, and bare
  * ORCID iDs, some ending in `X`. Every split point of the scanner and every split size of the
  * MapReduce job must give the same records.
  */
class DblpRealLayoutSpec extends AnyFunSuite:
  LocalMr.init()

  private val N = 36
  private val elements = MrFixture.elements.split(",").toSet
  private val digitIds = SyntheticOrcids.endingInDigit(70000000000000L, N)
  private val xIds = SyntheticOrcids.endingInX(80000000000000L, N)

  /** The iD of author `a` (0 or 1) of record `i`: every third record's first author ends in X. */
  private def orcid(i: Int, a: Int): Option[String] =
    if a == 1 && i % 4 == 0 then None
    else if a == 0 && i % 3 == 0 then Some(xIds(i))
    else Some(digitIds(i))

  private def record(i: Int): String =
    val authors = (0 to 1).map { a =>
      val name = if a == 0 then s"Zo&euml; &Aring;ngström$i" else s"Péll R&uuml;skin$i"
      orcid(i, a).fold(s"<author>$name</author>")(o => s"""<author orcid="$o">$name</author>""")
    }.mkString
    s"""<incollection mdate="2024-0${1 + i % 9}-1${i % 10}" key="reference/synth/Entry$i" """ +
      s"""publtype="encyclopedia">$authors<title>Synthétic Entry $i.</title>""" +
      s"""<pages>${i}-${i + 2}</pages><year>20${10 + i % 10}</year>""" +
      s"""<booktitle>Encyclopedia of Synthetic Things</booktitle>""" +
      s"""<ee>https://doi.org/10.99999/synth.$i</ee><url>db/reference/synth/synth.html#Entry$i</url>""" +
      "</incollection>"

  /** Records joined mostly on one line (like 19296 of 22224 real start tags), sometimes on a new
    * line.
    */
  private val text: String =
    val body = (0 until N).map(record).zipWithIndex.map { (r, i) =>
      if i == 0 || i % 7 == 0 then "\n" + r else r
    }.mkString
    "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<!DOCTYPE dblp SYSTEM \"dblp.dtd\">\n<dblp>" +
      body + "\n</dblp>\n"

  private val bytes: Array[Byte] = text.getBytes(ISO_8859_1)

  private val dtd =
    "<!ELEMENT dblp (incollection)*>\n<!ENTITY euml \"&#235;\">\n<!ENTITY Aring \"&#197;\">\n" +
      "<!ENTITY uuml \"&#252;\">\n"

  private def split(start: Long, end: Long): Vector[RawDblpRecord] =
    val s = DblpRecordScanner.forSplit(new ByteArrayInputStream(bytes), start, end, elements, 65536)
    Iterator.continually(s.next()).takeWhile(_.isDefined).flatten.toVector

  private def sig(rs: Vector[RawDblpRecord]) =
    rs.map(r => (r.offset, r.element, new String(r.bytes, ISO_8859_1), r.complete))

  private lazy val whole = split(0L, bytes.length.toLong)

  test("the fixture has the observed layout: same-line start tags, Latin-1 bytes, X iDs") {
    assert(text.contains("</incollection><incollection mdate="))
    val sameLine = "</incollection><incollection ".r.findAllMatchIn(text).size
    assert(sameLine == N - 1 - (1 until N).count(_ % 7 == 0))
    assert(sameLine.toDouble / N > 0.8)
    assert(bytes.contains(0xe9.toByte) && bytes.contains(0xf6.toByte))
    assert(!new String(bytes, ISO_8859_1).contains("Ã")) // not UTF-8 encoded
    assert(xIds.forall(_.endsWith("X")))
  }

  test("whole-file scan: exactly the N records, each complete, in order") {
    assert(whole.size == N)
    assert(whole.forall(r => r.complete && r.element == "incollection"))
    val keys = whole.map(r =>
      """key="([^"]*)"""".r.findFirstMatchIn(new String(r.bytes, ISO_8859_1)).get.group(1)
    )
    assert(keys == (0 until N).map(i => s"reference/synth/Entry$i"))
  }

  test("every two-way split point gives exactly the whole-file records") {
    val expected = sig(whole)
    val bad = (1 until bytes.length).filter { c =>
      sig(split(0L, c.toLong) ++ split(c.toLong, bytes.length.toLong)) != expected
    }
    assert(bad.isEmpty, s"split points that change the records: ${bad.take(20)}")
  }

  test("three-way splits around every same-line boundary (cuts within 16 bytes) are exact") {
    val expected = sig(whole)
    val boundaries =
      "><incollection".r.findAllMatchIn(new String(bytes, ISO_8859_1)).map(_.start).toVector
    assert(boundaries.nonEmpty)
    val bad =
      for
        b <- boundaries
        x <- (b - 16) to (b + 16)
        d <- 1 to 4
        y = x + d
        if x > 0 && y < bytes.length &&
          sig(split(0L, x.toLong) ++ split(x.toLong, y.toLong) ++ split(
            y.toLong,
            bytes.length.toLong
          )) !=
          expected
      yield (x, y)
    assert(bad.isEmpty, s"split pairs that change the records: ${bad.take(20)}")
  }

  private def runJob(tag: String, maxSplit: Option[Long]): (Path, JobResult) =
    val root = MrFixture.tempDir(tag)
    val in = MrFixture.writeBytes(root.resolve("in/dblp.xml"), bytes)
    val d = MrFixture.write(root.resolve("in/dblp.dtd"), dtd)
    val c = MrFixture.conf(root, "real-layout", MrFixture.settings(reducers = 2))
    c.set(SettingKeys.input(DblpExtractJob.InputKind), in.toUri.toString)
    c.set(SettingKeys.DblpDtdPath, d.toUri.toString)
    maxSplit.foreach(m => c.setLong("mapreduce.input.fileinputformat.split.maxsize", m))
    (MrFixture.jobDir(root, "real-layout", JobNames.DblpExtract), DblpExtractJob.run(c))

  private lazy val jobRuns: Vector[(Option[Long], (Path, JobResult))] =
    Vector(None, Some(1013L), Some(331L)).zipWithIndex.map((m, i) =>
      m -> runJob(s"real-layout-$i", m)
    )

  test(
    "dblp-extract accepts every record: names, titles, entities, and ORCID iDs decoded exactly"
  ) {
    val (dir, r) = jobRuns.head._2
    assert(MrFixture.required(r) == MrFixture.req(input = N, accepted = N, rejected = 0))
    assert(MrFixture.flags(dir).isEmpty, MrFixture.flags(dir).map(_.message))
    val works = MrFixture.lines(dir, "works")
      .map(l => WireCodec.decode[WorkRecord](l).fold(e => fail(e.toString), identity))
      .map(w => w.sourceRecordId -> w).toMap
    assert(works.size == N)
    (0 until N).foreach { i =>
      val w = works(s"reference/synth/Entry$i")
      assert(w.title == s"Synthétic Entry $i.")
      assert(w.recordType.contains("incollection"))
      assert(w.authors.map(_.rawName) ==
        Vector(s"Zoë Ångström$i", s"Péll Rüskin$i"))
      assert(w.authors.map(_.orcid) == Vector(orcid(i, 0), orcid(i, 1)), s"record $i")
    }
  }

  test("split sizes 331, 1013, and whole-file give byte-identical job output") {
    val (dir0, r0) = jobRuns.head._2
    val base = MrFixture.files(dir0)
    jobRuns.tail.foreach { case (m, (dir, r)) =>
      val other = MrFixture.files(dir)
      assert(other.keySet == base.keySet, s"split.maxsize=$m")
      val differing = base.keySet.filter(k => !java.util.Arrays.equals(base(k), other(k)))
      assert(differing.isEmpty, s"split.maxsize=$m: $differing")
      assert(MrFixture.required(r) == MrFixture.required(r0), s"split.maxsize=$m")
    }
  }

  test("the fixture really is split: split.maxsize 331 and 1013 give several input splits") {
    // Otherwise the byte-identity test above would compare single-split runs only.
    val root = MrFixture.tempDir("real-layout-splits")
    val in = MrFixture.writeBytes(root.resolve("dblp.xml"), bytes)
    def splits(max: Long): Int =
      val job = org.apache.hadoop.mapreduce.Job.getInstance(LocalMr.conf())
      job.getConfiguration.setLong("mapreduce.input.fileinputformat.split.maxsize", max)
      org.apache.hadoop.mapreduce.lib.input.FileInputFormat
        .addInputPath(job, new org.apache.hadoop.fs.Path(in.toUri))
      new scholarchain.hadoop.dblp.DblpXmlInputFormat().getSplits(job).size
    assert(splits(331L) > 10)
    assert(splits(1013L) > 3)
    assert(splits(Long.MaxValue) == 1)
  }

  test("works decode with core strict decoding as UTF-8 JSON (Latin-1 is never leaked)") {
    val (dir, _) = jobRuns.head._2
    val raw = MrFixture.files(dir).filter(_._1.startsWith("works/")).values.toVector
    raw.foreach(b => assert(new String(b, UTF_8).getBytes(UTF_8).sameElements(b)))
  }
