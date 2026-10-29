package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.SourceType

/** Hadoop adopts core's shared snapshot-label rule (Phase 7 D-12 item 3). */
class SnapshotSettingSpec extends AnyFunSuite:

  private def read(value: Option[String]): Either[Vector[String], String] =
    val conf = Configuration(false)
    value.foreach(conf.set(SettingKeys.snapshot(SourceType.Dblp), _))
    CommonSettings.snapshot(conf, SourceType.Dblp)

  private def cp(cp: Int): String = String(Character.toChars(cp))

  test("valid labels are accepted unchanged") {
    for l <- Seq("2026-09-01", "a", "S1.v_2", "0", "A" * 64) do assert(read(Some(l)) == Right(l))
  }

  test("a label is trimmed like every setting") {
    assert(read(Some("  2026-09-01 ")) == Right("2026-09-01"))
  }

  test("a missing label reports only the missing key, once") {
    val Left(es) = read(None): @unchecked
    assert(es.size == 1 && es.head.contains("required setting is missing"))
  }

  test("invalid labels are rejected with an escaped, printable-ASCII message") {
    val bad = Seq(
      "A" * 65,
      "-lead",
      "a b",
      "a/b",
      "a" + cp(0x0661), // Arabic-Indic digit
      "a" + cp(0xff11), // fullwidth digit
      "caf" + cp(0xe9), // non-ASCII letter
      "a" + cp(0x1d7ce) // supplementary-plane mathematical digit
    )
    for l <- bad do
      val r = read(Some(l))
      assert(r.isLeft, s"accepted ${l.map(_.toInt)}")
      val msg = r.left.toOption.get.mkString("; ")
      assert(msg.contains(SettingKeys.snapshot(SourceType.Dblp)))
      assert(msg.contains("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))
      assert(msg.forall(c => c >= 0x20 && c < 0x7f), s"non-printable-ASCII message: $msg")
  }

  // Updated for D-41: these used to reach the label pattern (BEL inside was kept by String.trim
  // only at the edges); the settings reader now rejects them first, naming the key, once.
  test("labels with control or format characters are rejected by the reader, not the pattern") {
    val bad = Seq(
      "a" + cp(0x0007) + "b", // control
      "a" + cp(0x200b), // zero-width space (format)
      "a" + cp(0x202e) // right-to-left override (format)
    )
    for l <- bad do
      val Left(es) = read(Some(l)): @unchecked
      assert(es.size == 1, s"$es")
      assert(es.head.contains(SettingKeys.snapshot(SourceType.Dblp)))
      assert(es.head.forall(c => c >= 0x20 && c < 0x7f), s"non-printable-ASCII message: ${es.head}")
  }
