package scholarchain.er

import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.ConfigText
import scholarchain.er.ErFixtures.sampleDir
import scholarchain.er.cli.{ErCli, GoldEvalCli, QueueCli, ResolveCli}

/** Phase 7 D-13 item 3: every ER CLI checks `--snapshot` with core `SnapshotLabel.parse` before any
  * output is written. An invalid label is a usage error (exit 1), and the message shows the value
  * only escaped (printable ASCII). Valid labels pass unchanged into the run inputs.
  */
class SnapshotLabelCliSpec extends AnyFunSuite:
  private def cp(c: Int): String = new String(Character.toChars(c))

  private def inputs(snapshot: String) = Array(
    "--works",
    sampleDir.resolve("works.jsonl").toString,
    "--profiles",
    sampleDir.resolve("profiles.jsonl").toString,
    "--candidates",
    sampleDir.resolve("match-candidates.jsonl").toString,
    "--snapshot",
    snapshot,
    "--code-version",
    "test",
    "--decided-at",
    "2026-10-03T00:00:00Z",
    "--policy",
    "er-policy-v2"
  )

  /** Labels currently in use (fixtures, committed queue manifests, README commands) and other plain
    * labels at the edges of the rule.
    */
  private val valid = Vector(
    "synthetic-sample",
    "2026-09-01",
    "a",
    "Z",
    "9",
    "dblp.2026_09-01",
    "a" * 64
  )

  /** (description, label) of labels the rule rejects. */
  private val invalid = Vector(
    "empty" -> "",
    "non-ASCII letter (e acute)" -> ("snap" + cp(0xe9)),
    "Arabic-Indic digit" -> ("2026" + cp(0x0664)),
    "fullwidth letter" -> (cp(0xff21) + "bc"),
    "astral symbol" -> ("a" + cp(0x1f600)),
    "inner space" -> "a b",
    "leading space" -> " a",
    "trailing space" -> "a ",
    "tab" -> ("a" + cp(0x09) + "b"),
    "line feed" -> ("a" + cp(0x0a)),
    "no-break space" -> ("a" + cp(0xa0) + "b"),
    "NUL" -> ("a" + cp(0x00)),
    "DEL" -> ("a" + cp(0x7f)),
    "zero width space" -> ("a" + cp(0x200b) + "b"),
    "soft hyphen" -> ("a" + cp(0xad) + "b"),
    "right-to-left override" -> (cp(0x202e) + "ab"),
    "leading dot" -> ".a",
    "leading hyphen" -> "-a",
    "leading underscore" -> "_a",
    "slash" -> "a/b",
    "65 characters" -> ("a" * 65),
    "snapshot-set label" -> "2026-09-01+synthetic-sample",
    "quote and backslash" -> ("a" + cp(0x22) + cp(0x5c) + "b")
  )

  private def printableAscii(s: String): Boolean =
    s.forall(c => c == '\n' || c == '\r' || (c >= 0x20 && c <= 0x7e))

  private def nonexistentOut(): Path =
    Files.createTempDirectory("er-snapshot").resolve("never-created")

  test("snapshotOf accepts plain labels unchanged") {
    valid.foreach { s =>
      val a = ErCli.parse(Array("--snapshot", s)).toOption.get
      assert(ErCli.snapshotOf(a) == Right(s), s)
    }
  }

  test(
    "snapshotOf rejects invalid labels with a printable-ASCII message that never echoes the value"
  ) {
    invalid.foreach { (what, s) =>
      val a = ErCli.parse(Array("--snapshot", s)).toOption.get
      ErCli.snapshotOf(a) match
        case Right(v) => fail(s"$what: accepted ${ConfigText.escape(v)}")
        case Left(e) =>
          assert(e.startsWith("--snapshot: snapshot label must match"), s"$what: $e")
          assert(!e.contains("got"), s"$what: $e")
          if s.nonEmpty then
            assert(!e.contains(s), s"$what: raw value echoed: ${ConfigText.escape(e)}")
            assert(!e.contains(ConfigText.escape(s)), s"$what: escaped value echoed: $e")
          assert(printableAscii(e), s"$what: ${ConfigText.escape(e)}")
    }
    // A distinctive rejected value appears in no form (raw, escaped, or as a fragment).
    val marker = "SecretLabel" + cp(0x200b) + "Zq"
    val m = ErCli.snapshotOf(ErCli.parse(Array("--snapshot", marker)).toOption.get)
    assert(m.left.exists(e => !e.contains("SecretLabel") && !e.contains("u200B")), m)
    assert(ErCli.snapshotOf(ErCli.Args(Map.empty)) == Left("missing --snapshot"))
  }

  test("other ER CLI argument errors name the option and rule but never echo the rejected value") {
    val secret = "TopSecret9"
    val bad = ErCli.parse(Array(secret, "x"))
    assert(bad.left.exists(e => !e.contains(secret)), bad)
    val a = ErCli.parse(inputs("synthetic-sample").patch(
      inputs("synthetic-sample").indexOf("2026-10-03T00:00:00Z"),
      Array(secret),
      1
    ))
    val loaded = ErCli.load(a.toOption.get)
    assert(loaded.left.exists(e => e.contains("--decided-at") && !e.contains(secret)), loaded)
    val labelsArg = Array(
      "--labels",
      "x",
      "--queue",
      "q.jsonl",
      "--strata",
      "s.jsonl",
      "--manifest",
      "m.json",
      "--include-calibration",
      secret
    )
    val (_, gm) = GoldEvalCli.run(inputs("synthetic-sample") ++ labelsArg ++ Array(
      "--output",
      nonexistentOut().toString
    ))
    assert(gm.contains("--include-calibration") && !gm.contains(secret), gm)
    val guarded = ErCli.parse(Array("--works", "gold/labels/" + secret + "/w.jsonl")).toOption.get
    val g = guarded.safePath("works")
    assert(g.left.exists(e => e.contains("--works") && !e.contains(secret)), g)
    val p = scholarchain.er.policy.MatchPolicy.fromResource(secret + "-missing")
    assert(p.left.exists(_.forall(!_.contains(secret))), p)
  }

  test("ResolveCli accepts every valid label and records it unchanged as the run input snapshot") {
    valid.foreach { s =>
      val a = ErCli.parse(inputs(s)).toOption.get
      val l = ErCli.load(a).fold(e => fail(s"$s: $e"), identity)
      assert(l.snapshot == s)
      val out = Files.createTempDirectory("er-snapshot-ok")
      val (code, msg) = ResolveCli.run(inputs(s) ++ Array("--output", out.toString))
      assert(code == 0, s"$s: $msg")
    }
  }

  test("ResolveCli rejects every invalid label (exit 1) before writing any output") {
    invalid.foreach { (what, s) =>
      val out = nonexistentOut()
      val (code, msg) = ResolveCli.run(inputs(s) ++ Array("--output", out.toString))
      assert(code == 1, s"$what: $msg")
      assert(msg.startsWith("ResolveCli: --snapshot: snapshot label must match"), s"$what: $msg")
      assert(printableAscii(msg), s"$what: ${ConfigText.escape(msg)}")
      assert(!Files.exists(out), s"$what: output was created")
    }
  }

  test("QueueCli and GoldEvalCli reject an invalid label (exit 1) before writing any output") {
    val bad = "a" + cp(0x202e) + "b"
    val qOut = nonexistentOut()
    val (qc, qm) =
      QueueCli.run(inputs(bad) ++ Array("--minimum", "150", "--output", qOut.toString))
    assert(qc == 1 && qm.startsWith("QueueCli: --snapshot: "), qm)
    assert(printableAscii(qm) && !Files.exists(qOut), ConfigText.escape(qm))

    // GoldEvalCli checks its queue files and labels first; give it a minimal valid set.
    val qdir = Files.createTempDirectory("er-snapshot-queue")
    val queueArgs = Array("--minimum", "150", "--output", qdir.toString)
    val (okc, okm) = QueueCli.run(inputs("synthetic-sample") ++ queueArgs)
    assert(okc == 0, okm)
    val labels = Files.createTempDirectory("er-snapshot-synthetic-labels")
    Files.writeString(labels.resolve("synthetic.jsonl"), "")
    val Q = ErVersions.ReviewQueue
    val gOut = nonexistentOut()
    val (gc, gm) = GoldEvalCli.run(
      inputs(bad) ++ Array(
        "--queue",
        qdir.resolve(s"$Q.jsonl").toString,
        "--strata",
        qdir.resolve(s"$Q.strata.jsonl").toString,
        "--manifest",
        qdir.resolve(s"$Q.manifest.json").toString,
        "--labels",
        labels.toString,
        "--output",
        gOut.toString
      )
    )
    assert(gc == 1 && gm.contains("--snapshot: snapshot label must match"), gm)
    assert(printableAscii(gm) && !Files.exists(gOut), ConfigText.escape(gm))
  }

  test("the QueueCli manifest records the validated label") {
    val out = Files.createTempDirectory("er-snapshot-manifest")
    val (code, msg) =
      QueueCli.run(inputs("2026-09-01") ++ Array("--minimum", "150", "--output", out.toString))
    assert(code == 0, msg)
    val m = ujson.read(
      Files.readString(out.resolve(s"${ErVersions.ReviewQueue}.manifest.json"))
    )
    assert(m("snapshot").str == "2026-09-01")
  }
