package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import org.scalatest.funsuite.AnyFunSuite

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

  test("error messages show the value escaped") {
    val r = reader("a" + cp(0x07) + "b\"")
    r.str(Key)
    val msg = errsOf(r).mkString
    assert(msg.contains("\\u0007") && msg.contains(Key))
  }
