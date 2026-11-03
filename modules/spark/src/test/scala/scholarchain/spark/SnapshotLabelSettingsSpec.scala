package scholarchain.spark

import java.nio.file.{Files, Path}

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.SnapshotLabel
import scholarchain.spark.config.SparkJobSettings
import scholarchain.spark.testkit.{Fixture, LocalSpark}

/** The Spark job's `snapshot` follows the one shared core snapshot-label rule (Phase 7 D-12 item 3,
  * review Q2): `SparkJobSettings.validate` applies `SnapshotLabel.parse`, so an invalid label is a
  * configuration error before any input is read or any output is written (exit 2), reported with
  * the other settings errors, and the message shows the value only escaped (D-09 m2).
  *
  * Hand-checkable expectations:
  *   - accepted: the Fixture label `fixture-snap`, the PipelineSpec second label `fixture-snap-2`,
  *     the RunScopeSpec label `snap-1`, a dataset date `2026-09-01`, `v1.2_x`, a single character,
  *     and exactly 64 characters;
  *   - rejected, each with exactly one error `snapshot: snapshot label must match <Pattern>` (no
  *     value shown, D-C4): empty, blank, a space inside, a tab, a control character (U+0007), a
  *     format character (U+200B, U+FEFF), a no-break space (U+00A0), non-ASCII letters and digits
  *     (U+00E9, U+FF21 fullwidth A, U+0661 Arabic-Indic one, U+1D7CE mathematical bold zero),
  *     leading `.`, `-`, `_`, 65 characters, and the snapshot-set label `a+b`;
  *   - every rejection message is printable ASCII and never contains the raw non-ASCII value;
  *   - an invalid snapshot and another invalid field give both errors (merged, as before);
  *   - `main`'s composition never runs the job: execute not called, exit 2, no output or checkpoint
  *     directory.
  */
class SnapshotLabelSettingsSpec extends AnyFunSuite:
  private val root = LocalSpark.tempDir("snapshot-label")
  private val written = Fixture.write(root.resolve("in"), root.resolve("out"))
  private val job = written.settings

  private def str(cps: Int*): String = cps.map(cp => new String(Character.toChars(cp))).mkString

  // Phase 11 D-C4: the message names the rule only; the rejected value is never shown.
  private def expected(@annotation.unused v: String): String =
    s"snapshot: snapshot label must match ${SnapshotLabel.Pattern}"

  test("valid snapshot labels, including the fixture labels, are accepted") {
    assert(job.snapshot == Fixture.Snapshot)
    Seq(
      Fixture.Snapshot,
      "fixture-snap-2",
      "snap-1",
      "2026-09-01",
      "v1.2_x",
      "s",
      "a" * 64
    ).foreach { l =>
      val s = job.copy(snapshot = l)
      assert(SparkJobSettings.validate(s) == Right(s), l)
    }
    // The accepted set is exactly the core rule: one character past each accepted boundary is
    // refused (64 accepted, 65 refused; `fixture-snap` accepted, `fixture-snap+x` refused).
    assert(SparkJobSettings.validate(job.copy(snapshot = "a" * 65)).isLeft)
    assert(SparkJobSettings.validate(job.copy(snapshot = Fixture.Snapshot + "+x")).isLeft)
  }

  private val invalid: Seq[(String, String)] = Seq(
    "empty" -> "",
    "blank" -> "   ",
    "inner space" -> "fixture snap",
    "tab" -> ("snap" + str(0x09)),
    "control U+0007" -> ("snap" + str(0x07)),
    "format U+200B" -> ("snap" + str(0x200b) + "x"),
    "format U+FEFF" -> (str(0xfeff) + "snap"),
    "no-break space U+00A0" -> ("snap" + str(0xa0) + "1"),
    "Latin e-acute U+00E9" -> ("caf" + str(0xe9)),
    "fullwidth A U+FF21" -> (str(0xff21) + "snap"),
    "Arabic-Indic one U+0661" -> ("snap-" + str(0x661)),
    "mathematical bold zero U+1D7CE" -> ("snap-" + str(0x1d7ce)),
    "leading dot" -> ".snap",
    "leading hyphen" -> "-snap",
    "leading underscore" -> "_snap",
    "65 characters" -> ("a" * 65),
    "snapshot-set label" -> "a+b"
  )

  test("invalid snapshot labels are rejected with one escaped error") {
    invalid.foreach { (what, l) =>
      val got = SparkJobSettings.validate(job.copy(snapshot = l))
      assert(got == Left(Vector(expected(l))), what)
      val msg = got.left.toOption.get.head
      assert(msg.forall(c => c >= 0x20 && c <= 0x7e), s"$what: message not printable ASCII")
      if l.nonEmpty then assert(!msg.contains(l), what)
    }
    assert(SparkJobSettings.validate(job.copy(snapshot = null)) ==
      Left(Vector(s"snapshot: snapshot label must match ${SnapshotLabel.Pattern}")))
  }

  test("an invalid snapshot is merged with the other settings errors") {
    val got = SparkJobSettings.validate(job.copy(snapshot = "a+b", attempt = 0))
    assert(got == Left(Vector("attempt must be >= 1", expected("a+b"))))
  }

  test("an invalid snapshot read from the settings file fails main before any output (exit 2)") {
    val outRoot = Path.of(job.outputRoot)
    val checkpoints = Path.of(job.checkpointDir)
    Seq("a+b", str(0xff21) + "snap", "snap" + str(0x200b)).foreach { l =>
      val text = upickle.default.write(job.copy(snapshot = l))
      var executed = 0
      val result = SparkAnalytics.runConfigured(
        text,
        Right(written.config),
        cfg => {
          executed += 1
          SparkAnalytics.runChecked(LocalSpark.session, cfg)
        }
      )
      assert(executed == 0, l)
      assert(result == Left(Vector(expected(l))), l)
      assert(SparkAnalytics.exitCode(result) == SparkAnalytics.ConfigurationErrorExit)
      assert(!Files.exists(outRoot), outRoot)
      assert(!Files.exists(checkpoints), checkpoints)
    }
  }
