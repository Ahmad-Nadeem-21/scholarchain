package scholarchain.core

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ConfigText
import scholarchain.core.ids.{IdSyntax, InputKind, InputSnapshot, SnapshotLabel}

/** Phase 7 D-12 item 3 (review Q2): the one shared snapshot-label rule. Every non-ASCII, control,
  * and format character below is built from its code point; this source file is ASCII only.
  */
class SnapshotLabelSpec extends AnyFunSuite:

  private def cp(c: Int): String = new String(Character.toChars(c))

  /** Every producer shape found in the repository (main code, fixtures, manifest, wire). */
  private val producerLabels = Vector(
    "2024-06-01", // core wire examples and Fixtures.snapshot
    "2026-09-01", // dataset manifest SNAPSHOT_DATE shape (dblp monthly release date)
    "dblp.xml.2026-09-01", // dblp per-snapshot DOI suffix shape
    "synthetic-sample", // hadoop and entity-resolution sample runs
    "adv-snap", // tests/adversarial
    "fixture-snap", // spark testkit Fixture.Snapshot
    "fixture-snap-2",
    "golden-snap-1",
    "golden-snap-2",
    "snap-1",
    "snap-2",
    "snap-bounded",
    "snap-full",
    "snap_v1",
    "a",
    "0",
    "A" * 64
  )

  test("pattern constant and length bound are the documented contract") {
    assert(SnapshotLabel.Pattern == "[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
    assert(SnapshotLabel.MaxLength == 64)
    assert(SnapshotLabel.SetSeparator == '+')
    assert(SnapshotLabel.MaxSetMembers == 8)
  }

  test("every producer label shape is a valid plain label") {
    producerLabels.foreach { l =>
      assert(SnapshotLabel.isValid(l), l)
      assert(SnapshotLabel.parse(l) == Right(l), l)
    }
  }

  test("the rule agrees with Hadoop's existing check (IdSyntax.isVersionToken)") {
    val corpus = producerLabels ++ Vector(
      "",
      " ",
      "-a",
      ".a",
      "_a",
      "a b",
      "a+b",
      "a#b",
      "a/b",
      "A" * 65,
      "a" + cp(0x0661),
      "a" + cp(0xe9),
      "a" + cp(0x200b),
      "a" + cp(0x0a)
    )
    corpus.foreach(s => assert(SnapshotLabel.isValid(s) == IdSyntax.isVersionToken(s), s))
  }

  test("empty, null, leading punctuation, and over-long labels are rejected") {
    val bad = Vector("", "-snap", ".snap", "_snap", "A" * 65, "2024-06-01" + "x" * 55)
    bad.foreach(s => assert(!SnapshotLabel.isValid(s), s))
    assert(!SnapshotLabel.isValid(null))
    assert(SnapshotLabel.parse(null).isLeft)
  }

  test("ASCII punctuation outside . _ - is rejected (paths, sets, inputs, metadata)") {
    Vector("a/b", "a\\b", "a+b", "a#b", "a:b", "a=b", "a,b", "a\"b", "a'b", "a*b", "a?b", "a%b")
      .foreach(s => assert(!SnapshotLabel.isValid(s), s))
  }

  test("whitespace is rejected (ASCII and Unicode)") {
    Vector(0x20, 0x09, 0x0a, 0x0d, 0x0b, 0x0c, 0xa0, 0x1680, 0x2003, 0x202f, 0x3000).foreach { c =>
      Vector(s"snap${cp(c)}1", s"snap${cp(c)}", s"${cp(c)}snap").foreach { s =>
        assert(!SnapshotLabel.isValid(s), ConfigText.escape(s))
      }
    }
  }

  test("non-ASCII digits are rejected") {
    // Arabic-Indic, extended Arabic-Indic, Devanagari, fullwidth, mathematical bold (supplementary)
    Vector(0x0661, 0x06f1, 0x0967, 0xff11, 0x1d7cf).foreach { c =>
      assert(Character.isDigit(c))
      Vector(s"2024-06-0${cp(c)}", cp(c), s"${cp(c)}snap").foreach { s =>
        assert(!SnapshotLabel.isValid(s), ConfigText.escape(s))
      }
    }
  }

  test("non-ASCII letters are rejected") {
    // e-acute, Cyrillic a, Greek alpha, fullwidth A, CJK, mathematical bold A (supplementary)
    Vector(0xe9, 0x0430, 0x03b1, 0xff21, 0x4e00, 0x1d400).foreach { c =>
      assert(Character.isLetter(c))
      Vector(s"snap${cp(c)}", cp(c), s"${cp(c)}snap").foreach { s =>
        assert(!SnapshotLabel.isValid(s), ConfigText.escape(s))
      }
    }
  }

  test("control, format, separator, and noncharacter code points are rejected") {
    Vector(
      0x00,
      0x1f,
      0x7f,
      0x85,
      0x9f,
      0xad,
      0x200b,
      0x200d,
      0x202e,
      0x2066,
      0xfeff,
      0x2028,
      0x2029,
      0xe000,
      0xfffe,
      0xffff,
      0xe0041
    ).foreach { c =>
      Vector(s"snap${cp(c)}1", s"snap${cp(c)}", s"${cp(c)}snap").foreach { s =>
        assert(!SnapshotLabel.isValid(s), ConfigText.escape(s))
      }
    }
  }

  test("a trailing line terminator is rejected (whole-string match, not find)") {
    assert(!SnapshotLabel.isValid("2024-06-01" + cp(0x0a)))
    assert(!SnapshotLabel.isValid("2024-06-01" + cp(0x0d) + cp(0x0a)))
  }

  test("parse errors name the pattern and never contain the value, raw or escaped") {
    val rlo = cp(0x202e)
    val Left(m) = SnapshotLabel.parse(s"snap${rlo}1"): @unchecked
    assert(m.contains(SnapshotLabel.Pattern))
    assert(!m.contains("u202E") && !m.contains("snap1") && !m.contains(rlo))
    assert(ConfigText.firstForbidden(m).isEmpty)
    val Left(m2) = SnapshotLabel.parse("a" + cp(0x0661)): @unchecked
    assert(m2.forall(c => c >= 0x20 && c <= 0x7e), ConfigText.escape(m2))
    assert(SnapshotLabel.parse(null) == SnapshotLabel.parse("!"))
  }

  // ---------------------------------------------------------------- snapshot sets

  /** The existing producers' formula: hadoop MatchFeatures and entity-resolution Resolver. */
  private def producerSet(a: String, b: String): String = Vector(a, b).distinct.sorted.mkString("+")

  test("combine equals the producers' two-member formula for every producer label pair") {
    for a <- producerLabels; b <- producerLabels do
      val got = SnapshotLabel.combine(Vector(a, b))
      assert(got == Right(producerSet(a, b)), s"$a $b")
      assert(SnapshotLabel.isValidSet(producerSet(a, b)), s"$a $b")
  }

  test("a shared label is a set of one; combined shapes are valid sets but not plain labels") {
    assert(SnapshotLabel.combine(Vector("2024-06-01", "2024-06-01")) == Right("2024-06-01"))
    assert(SnapshotLabel.isValidSet("2024-06-01"))
    val two = "2024-06-01+synthetic-sample"
    assert(SnapshotLabel.combine(Vector("synthetic-sample", "2024-06-01")) == Right(two))
    assert(SnapshotLabel.isValidSet(two))
    assert(!SnapshotLabel.isValid(two))
    val max = (1 to SnapshotLabel.MaxSetMembers).map(i => s"s$i").sorted
    assert(SnapshotLabel.isValidSet(max.mkString("+")))
  }

  test("malformed sets are rejected") {
    val tooMany = (1 to SnapshotLabel.MaxSetMembers + 1).map(i => s"s$i").sorted.mkString("+")
    Vector(
      "",
      "+",
      "a+",
      "+a",
      "a++b",
      "a+a", // not distinct
      "b+a", // not sorted
      "a+b c",
      "a+-b",
      s"a+b${cp(0x0661)}",
      s"a+b${cp(0x200b)}",
      "a+" + "A" * 65,
      tooMany
    ).foreach(s => assert(!SnapshotLabel.isValidSet(s), ConfigText.escape(s)))
    assert(!SnapshotLabel.isValidSet(null))
    assert(SnapshotLabel.parseSet(null).isLeft)
  }

  test("combine rejects invalid members, an empty input, and too many members") {
    assert(SnapshotLabel.combine(Vector.empty).isLeft)
    assert(SnapshotLabel.combine(Vector("a", "b c")).isLeft)
    assert(SnapshotLabel.combine(Vector("a+b", "c")).isLeft)
    assert(SnapshotLabel.combine(Vector("a", null)).isLeft)
    val many = (1 to SnapshotLabel.MaxSetMembers + 1).map(i => s"s$i")
    assert(SnapshotLabel.combine(many).isLeft)
  }

  test("set errors never contain the value, raw or escaped") {
    val zw = cp(0x200b)
    Vector(s"a+b$zw", s"b$zw+a", s"b+a$zw").foreach { s =>
      val Left(m) = SnapshotLabel.parseSet(s): @unchecked
      assert(!m.contains(zw), ConfigText.escape(m))
      assert(!m.contains("u200B"), m)
    }
    val Left(c) = SnapshotLabel.combine(Vector(s"a$zw")): @unchecked
    assert(!c.contains(zw) && !c.contains("u200B"))
  }

  /** Phase 11 P1-M1 / D-C4: a credential-shaped value pasted into a snapshot setting. */
  private val Sentinel = "AKIAHOSTILE0123456789SECRETPASTE/wJalrXUtnFEMI"
  private val Pieces = Vector("AKIAHOSTILE", "0123456789SECRET", "SECRETPASTE", "wJalrXUtnFEMI")

  private def noEcho(m: String, where: String): Unit =
    Pieces.foreach(p => assert(!m.contains(p), s"$where echoes $p: $m"))

  test("a pasted secret is never echoed by parse, parseSet, combine, or InputSnapshot") {
    val member = "AKIAHOSTILE0123456789SECRETPASTE" // plain-label shaped, valid member alphabet
    val lefts = Vector(
      "parse" -> SnapshotLabel.parse(Sentinel),
      "parse member" -> SnapshotLabel.parse("0123456789SECRET/x"),
      "parseSet bad member" -> SnapshotLabel.parseSet(s"a+$Sentinel"),
      "parseSet unsorted" -> SnapshotLabel.parseSet(s"$member+AKIA"),
      "parseSet duplicate" -> SnapshotLabel.parseSet(s"$member+$member"),
      "parseSet too many" -> SnapshotLabel.parseSet(
        (1 to SnapshotLabel.MaxSetMembers).map(i => s"$member$i").mkString("+") + s"+$member"
      ),
      "combine bad" -> SnapshotLabel.combine(Vector("a", Sentinel)),
      "InputSnapshot.of" -> InputSnapshot.of(Sentinel, InputKind.Works).left.map(identity),
      "InputSnapshot.parse label" -> InputSnapshot.parse(Sentinel + "#works").left.map(identity),
      "InputSnapshot.parse kind" -> InputSnapshot.parse("a#" + Sentinel).left.map(identity),
      "InputSnapshot.parse separator" -> InputSnapshot.parse(Sentinel).left.map(identity),
      "InputKind.parse" -> InputKind.parse(Sentinel)
    )
    lefts.foreach { (what, r) =>
      val m = r.left.getOrElse(fail(s"$what accepted the sentinel"))
      noEcho(m, what)
    }
    assert(lefts.size == 12)
  }

  test("every frozen wire example's provenance snapshot is a valid plain label") {
    val root = CoreSources.repoRoot.resolve("modules/core/src/test/resources/wire")
    val files =
      Vector("v1", "v2").flatMap { d =>
        val s = Files.list(root.resolve(d))
        try s.iterator.asScala.filter(_.toString.endsWith(".json")).toVector
        finally s.close()
      }
    assert(files.nonEmpty)
    def snapshots(v: ujson.Value): Vector[String] = v match
      case o: ujson.Obj =>
        o.value.toVector.flatMap {
          case ("snapshot", ujson.Str(s)) => Vector(s)
          case (_, x) => snapshots(x)
        }
      case a: ujson.Arr => a.value.toVector.flatMap(snapshots)
      case _ => Vector.empty
    val found = files.flatMap(f => snapshots(ujson.read(new String(Files.readAllBytes(f), UTF_8))))
    assert(found.nonEmpty)
    found.foreach(s => assert(SnapshotLabel.isValid(s), ConfigText.escape(s)))
  }
