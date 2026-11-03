package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.hadoop.blocking.BlockingJob
import scholarchain.hadoop.dblp.DblpReaderSettings

/** Settings readers use core's `ConfigText` hygiene (Phase 7 D-13 item 4, D-41 item 3): strip
  * surrounding U+0020 only, reject control and other non-printable characters instead of trimming
  * them, accept ASCII digits only for numbers.
  */
class SettingsHygieneSpec extends AnyFunSuite:

  private val Key = "scholarchain.hadoop.test-key"

  private def reader(value: String): SettingsReader =
    val conf = Configuration(false)
    conf.set(Key, value)
    SettingsReader(conf)

  private def cp(c: Int): String = String(Character.toChars(c))

  private val edgeBad = Seq("\t", cp(0x07), "\n", "\r", cp(0x0b), cp(0x0c))
  private val embeddedBad = Seq(
    cp(0x00),
    cp(0x07),
    cp(0x85),
    cp(0x200b),
    cp(0xa0),
    cp(0x202e),
    cp(0xfeff)
  )

  /** All bad variants: leading/trailing edge control characters and embedded ones. */
  private val bad: Seq[String] =
    edgeBad.flatMap(c => Seq(c + "ab", "ab" + c, c + "ab" + c)) ++
      embeddedBad.map(c => "a" + c + "b") ++
      embeddedBad.map(c => "ab" + c) ++
      embeddedBad.map(c => c + "ab")

  private def assertRejected(label: String, errs: Vector[String]): Unit =
    assert(errs.nonEmpty, s"$label accepted")
    val msg = errs.mkString("; ")
    assert(msg.contains(Key), s"$label: no key in $msg")
    assert(msg.forall(c => c >= 0x20 && c < 0x7f), s"$label: non-printable-ASCII message: $msg")

  private def errsOf(r: SettingsReader): Vector[String] =
    r.result(()).left.getOrElse(Vector.empty)

  test("str rejects control and non-printable characters at edges and inside") {
    for v <- bad do
      val r = reader(v)
      r.str(Key)
      assertRejected(s"str ${v.map(_.toInt)}", errsOf(r))
  }

  test("str reports a hygiene failure once, not also as missing") {
    val r = reader("\tab")
    r.str(Key)
    val es = errsOf(r)
    assert(es.size == 1 && !es.head.contains("missing"), s"$es")
  }

  test("optStr rejects them too, and reports the error") {
    for v <- bad do
      val r = reader(v)
      assert(r.optStr(Key).isEmpty)
      assertRejected(s"optStr ${v.map(_.toInt)}", errsOf(r))
  }

  test("list rejects them in any element and at the edges of the whole value") {
    for v <- bad do
      for form <- Seq(v, "ok," + v, v + ",ok", "ok," + v + ",more") do
        val r = reader(form)
        r.list(Key)
        assertRejected(s"list ${form.map(_.toInt)}", errsOf(r))
  }

  test("posInt, posLong, runId and snapshot reject them") {
    for v <- bad do
      val r1 = reader(v); r1.posInt(Key); assertRejected("posInt", errsOf(r1))
      val r2 = reader(v); r2.posLong(Key); assertRejected("posLong", errsOf(r2))
      val r3 = reader(v); r3.runId(Key); assertRejected("runId", errsOf(r3))
      val r4 = reader(v); r4.snapshot(Key); assertRejected("snapshot", errsOf(r4))
  }

  test("surrounding U+0020 is still stripped, for every reader and list element") {
    val r = reader("  abc  ")
    assert(r.str(Key) == "abc")
    assert(r.optStr(Key).contains("abc"))
    assert(errsOf(r).isEmpty)
    assert(reader(" 12 ").posInt(Key) == 12)
    assert(reader(" 12 ").posLong(Key) == 12L)
    val l = reader("  a , b ,  c  ")
    assert(l.list(Key) == Vector("a", "b", "c"))
    assert(errsOf(l).isEmpty)
    assert(reader("   ").optStr(Key).isEmpty)
  }

  test("a blank value is still reported as missing") {
    val r = reader("   ")
    r.str(Key)
    assert(errsOf(r).exists(_.contains("required setting is missing")))
  }

  test("numbers accept ASCII digits only") {
    for v <-
        Seq("+5", "-5", "0", cp(0x0661), "1" + cp(0x0662), cp(0xff11) + cp(0xff12), "1_0", "1.0")
    do
      val r = reader(v)
      assert(r.posInt(Key) == 0, s"posInt accepted ${v.map(_.toInt)}")
      assertRejected(s"posInt ${v.map(_.toInt)}", errsOf(r))
      val r2 = reader(v)
      assert(r2.posLong(Key) == 0L, s"posLong accepted ${v.map(_.toInt)}")
      assertRejected(s"posLong ${v.map(_.toInt)}", errsOf(r2))
    assert(reader("0042").posInt(Key) == 42)
  }

  test("error messages name the key and the reason and never echo the rejected value") {
    val secret = "zq" + cp(0x07) + "xj\""
    val r = reader(secret)
    r.str(Key)
    val msg = errsOf(r).mkString
    assert(msg.contains(Key) && msg.contains("forbidden"), msg)
    assertNoEcho(msg, secret)
  }

  private def assertNoEcho(msg: String, value: String): Unit =
    assert(!msg.contains(value), s"raw value echoed: $msg")
    assert(!msg.contains("zq") && !msg.contains("xj"), s"value fragment echoed: $msg")
    assert(!msg.contains("\\u0007"), s"escaped value echoed: $msg")

  test("numeric and run ID failures name the key and never echo the rejected value") {
    for v <- Seq("zq+9xj", "zq" + cp(0x0661) + "xj", "zq1.0xj") do
      val r1 = reader(v); r1.posInt(Key)
      val m1 = errsOf(r1).mkString("; ")
      assert(m1.contains(Key) && m1.contains("positive integer"), m1)
      assertNoEcho(m1, v)
      val r2 = reader(v); r2.posLong(Key)
      val m2 = errsOf(r2).mkString("; ")
      assert(m2.contains(Key) && m2.contains("positive integer"), m2)
      assertNoEcho(m2, v)
      val r3 = reader(v); r3.runId(Key)
      val m3 = errsOf(r3).mkString("; ")
      assert(m3.contains(Key) && m3.contains("malformed run ID"), m3)
      assertNoEcho(m3, v)
  }

  private val Sentinel = "zq" + cp(0x2603) + "xj"

  private def confOf(key: String, value: String): Configuration =
    val conf = Configuration(false)
    conf.set(key, value)
    conf

  test("dblp.record-elements failures name the key and position, never the value") {
    val r = DblpReaderSettings.read(
      confOf(SettingKeys.DblpRecordElements, "article,zq9xj")
    )
    val msg = r.left.getOrElse(Vector.empty).mkString("; ")
    assert(msg.contains(SettingKeys.DblpRecordElements) && msg.contains("position 1"), msg)
    assertNoEcho(msg, "zq9xj")
    assert(!msg.contains("9"), msg)
  }

  test("blocking.key-families failures name the key and position, never the value") {
    val r = BlockingJob.settings(
      confOf(SettingKeys.BlockingFamilies, "zqfooxj")
    )
    val msg = r.left.getOrElse(Vector.empty).mkString("; ")
    assert(msg.contains(SettingKeys.BlockingFamilies) && msg.contains("position 0"), msg)
    assert(msg.contains("unknown blocking family"), msg)
    assertNoEcho(msg, "zqfooxj")
    assert(!msg.contains("foo"), msg)
  }

  test("SettingsReader.snapshot names the key and the rule, never the value") {
    val r = reader("zq" + cp(0x2603) + "xj")
    r.snapshot(Key)
    val msg = errsOf(r).mkString("; ")
    assert(msg.contains(Key) && msg.contains("snapshot label must match"), msg)
    assertNoEcho(msg, Sentinel)
    val r2 = reader("zq/xj")
    r2.snapshot(Key)
    val msg2 = errsOf(r2).mkString("; ")
    assert(msg2.contains(Key) && msg2.contains("snapshot label must match"), msg2)
    assertNoEcho(msg2, "zq/xj")
  }
