package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{InputKind, InputSnapshot, SnapshotLabel}

/** Phase 7 D-13 item 1: the one core type for Spark's `RunInput.snapshot` form `<label>#<kind>`.
  * Every non-ASCII, control, and format character below is built from its code point; this source
  * file is ASCII only.
  */
class InputSnapshotSpec extends AnyFunSuite:

  private def cp(c: Int): String = new String(Character.toChars(c))

  private val labels = Vector(
    "2024-06-01",
    "2026-09-01",
    "dblp.xml.2026-09-01",
    "synthetic-sample",
    "fixture-snap",
    "snap_v1",
    "a",
    "0",
    "A" * 64
  )

  /** The kind strings Spark's InputPaths.all emits today, in its order. */
  private val sparkKinds = Vector(
    "works",
    "teams",
    "pairs",
    "oversize-teams",
    "venues",
    "institutions",
    "topics",
    "er-decisions"
  )

  private def printableAscii(s: String): Boolean = s.forall(c => c >= 0x20 && c <= 0x7e)

  private def rejected(s: String): String =
    val r = InputSnapshot.parse(s)
    assert(r.isLeft, s)
    assert(!InputSnapshot.isValid(s), s)
    val msg = r.left.toOption.get
    assert(printableAscii(msg), msg)
    msg

  test("the kind set is closed and its wire strings are frozen") {
    assert(InputKind.values.map(_.wire).toVector == sparkKinds)
    assert(InputKind.values.map(_.wire).distinct.length == InputKind.values.length)
    assert(InputSnapshot.Separator == '#')
  }

  test("render is byte-identical to Spark's interpolation for every kind and label") {
    for l <- labels; k <- InputKind.values do
      val spark = s"$l#${k.wire}"
      val ours = InputSnapshot.render(l, k)
      assert(ours == spark)
      assert(ours.getBytes("UTF-8").sameElements(spark.getBytes("UTF-8")))
  }

  test("parse(render(l, k)) round-trips every kind and label") {
    for l <- labels; k <- InputKind.values do
      val r = InputSnapshot.parse(InputSnapshot.render(l, k))
      assert(r == InputSnapshot.of(l, k), (l, k))
      assert(r.map(x => (x.label, x.kind)) == Right((l, k)), (l, k))
  }

  test("render(parse(s)) == s for every accepted string") {
    for l <- labels; k <- sparkKinds do
      val s = l + "#" + k
      assert(InputSnapshot.parse(s).map(_.rendered) == Right(s), s)
  }

  test("kind parse is exact and case-sensitive") {
    sparkKinds.foreach(k => assert(InputKind.parse(k).map(_.wire) == Right(k), k))
    Vector("Works", "WORKS", "er_decisions", "oversize_teams", "work", " works", "").foreach(k =>
      assert(InputKind.parse(k).isLeft, k)
    )
    assert(InputKind.parse(null).isLeft)
  }

  test("a missing, doubled, or misplaced separator is rejected") {
    Vector("2024-06-01", "2024-06-01works", "2024-06-01#works#teams", "a##works", "#", "##", "")
      .foreach(rejected)
    assert(rejected("2024-06-01").contains("exactly one '#'"))
    assert(InputSnapshot.parse(null).isLeft)
  }

  test("empty label, empty kind, unknown kind, and wrong-case kind are rejected") {
    assert(rejected("#works").contains("label"))
    assert(rejected("2024-06-01#").contains("kind"))
    assert(rejected("2024-06-01#profiles").contains("kind"))
    assert(rejected("2024-06-01#candidates").contains("kind"))
    assert(rejected("2024-06-01#Works").contains("kind"))
    assert(rejected("2024-06-01#ER-DECISIONS").contains("kind"))
  }

  test("a snapshot-set label is not a plain label and is rejected") {
    assert(SnapshotLabel.isValidSet("a+b"))
    assert(rejected("a+b#works").contains("label"))
    assert(InputSnapshot.of("a+b", InputKind.Works).isLeft)
    assert(InputSnapshot.of("", InputKind.Works).isLeft)
    assert(InputSnapshot.of("2024-06-01", InputKind.Works).map(_.rendered) ==
      Right("2024-06-01#works"))
  }

  test("non-ASCII, control, and format characters in either part are rejected and never echoed") {
    val bad = Vector(0xe9, 0x0661, 0xff21, 0x1d7ce, 0x200b, 0x200e, 0xfeff, 0x00, 0x09, 0x0a, 0x7f)
    bad.foreach { c =>
      val ch = cp(c)
      Vector(
        "snap" + ch + "#works",
        ch + "snap#works",
        "snap#works" + ch,
        "snap#" + ch + "works",
        "snap#wo" + ch + "rks"
      ).foreach { s =>
        val msg = rejected(s)
        assert(!msg.contains(ch), f"U+$c%04X")
      }
    }
    val msg = rejected("snap#works" + cp(0x200b))
    assert(!msg.contains("u200B") && !msg.contains(cp(0x200b)), msg)
  }
