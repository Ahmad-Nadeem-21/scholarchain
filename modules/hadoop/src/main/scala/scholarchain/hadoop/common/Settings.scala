package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration

import scholarchain.core.config.ConfigText
import scholarchain.core.ids.{RunId, SnapshotLabel}
import scholarchain.core.model.SourceType

/** Job settings. Every value comes from the Hadoop Configuration (set with `-D key=value` by the
  * caller, for example an approved EMR step or a local test). Nothing here has a default: a missing
  * or malformed required key fails the job before it starts, listing every problem.
  *
  * Production code never hardcodes thresholds, partition counts, paths, run IDs, or snapshots.
  */
object SettingKeys:
  val Prefix = "scholarchain.hadoop."
  val RunIdKey = Prefix + "run-id"
  val OutputRoot = Prefix + "output-root"
  def snapshot(ds: SourceType): String = Prefix + "snapshot." + ds.wire
  def reducers(job: String): String = Prefix + "reducers." + job
  def input(kind: String): String = Prefix + "input." + kind
  val IntermediateCodec = Prefix + "intermediate-codec"
  val DblpRecordElements = Prefix + "dblp.record-elements"
  val DblpSelectedTypes = Prefix + "dblp.selected-types"
  val DblpMaxRecordBytes = Prefix + "dblp.max-record-bytes"
  val DblpMaxPrologueBytes = Prefix + "dblp.max-prologue-bytes"
  val DblpDtdPath = Prefix + "dblp.dtd-path"
  val MaxTeamSize = Prefix + "pairs.max-team-size"
  val MaxBlockSize = Prefix + "blocking.max-block-size"
  val BlockingFamilies = Prefix + "blocking.key-families"
  val MaxIdentifierGroupSize = Prefix + "identifiers.max-group-size"

/** Collects every configuration error instead of stopping at the first one. */
final class SettingsReader(conf: Configuration):
  private val errs = Vector.newBuilder[String]
  private def fail(m: String): Unit = errs += m

  /** Character hygiene is core's `ConfigText` (Phase 7 D-06 a, D-41): only surrounding U+0020 is
    * removed; a value holding a control, format, non-ASCII-space, or other non-printable character
    * anywhere is rejected, never trimmed. Left is reported once, with the key and the escaped
    * value. Right is the stripped value, possibly empty.
    */
  private def cleaned(key: String): Option[String] =
    Option(conf.get(key)).flatMap { raw =>
      ConfigText.clean(raw) match
        case Right(v) => Some(v)
        case Left(m) => fail(s"$key: $m"); None
    }

  def str(key: String): String =
    Option(conf.get(key)) match
      case None => fail(s"$key: required setting is missing"); ""
      case Some(_) =>
        cleaned(key) match
          case Some(v) if v.nonEmpty => v
          case Some(_) => fail(s"$key: required setting is missing"); ""
          case None => "" // hygiene failure already reported

  def optStr(key: String): Option[String] = cleaned(key).filter(_.nonEmpty)

  /** Positive integers are written with ASCII digits 0-9 only (D-11 item 3): no sign, no non-ASCII
    * digit (Java's own parsers accept Arabic-Indic and fullwidth digits).
    */
  private def asciiDigits(v: String): Boolean = v.nonEmpty && v.forall(c => c >= '0' && c <= '9')

  def posInt(key: String): Int =
    val v = str(key)
    v.toIntOption match
      case Some(n) if n > 0 && asciiDigits(v) => n
      case _ if v.isEmpty => 0
      case _ =>
        fail(
          s"$key: must be a positive integer written with ASCII digits 0-9, got ${ConfigText.escape(v)}"
        ); 0

  def posLong(key: String): Long =
    val v = str(key)
    v.toLongOption match
      case Some(n) if n > 0 && asciiDigits(v) => n
      case _ if v.isEmpty => 0L
      case _ =>
        fail(
          s"$key: must be a positive integer written with ASCII digits 0-9, got ${ConfigText.escape(v)}"
        ); 0L

  def list(key: String): Vector[String] =
    val v = str(key)
    // `str` already rejected any forbidden character in the whole value, so elements are clean.
    val xs = v.split(",").toVector.map(ConfigText.stripSpaces).filter(_.nonEmpty)
    if v.nonEmpty && xs.isEmpty then fail(s"$key: empty list")
    if xs.distinct.size != xs.size then fail(s"$key: duplicate entries")
    xs

  def runId(key: String): String =
    val v = str(key)
    if v.nonEmpty && !RunId.isValid(v) then fail(s"$key: malformed run ID ${ConfigText.escape(v)}")
    v

  /** Snapshot labels appear in output paths, so they must be path-safe version tokens. */
  def snapshot(key: String): String =
    val v = str(key)
    // The nonEmpty guard stays: `str` already reported a missing key, and the pattern would add a
    // second, redundant error for the same empty value.
    if v.nonEmpty then SnapshotLabel.parse(v).left.foreach(m => fail(s"$key: $m"))
    v

  def check(cond: Boolean, m: => String): Unit = if !cond then fail(m)

  def result[A](a: => A): Either[Vector[String], A] =
    val es = errs.result()
    if es.isEmpty then Right(a) else Left(es)

/** Settings shared by every job. */
final case class CommonSettings(
    runId: String,
    outputRoot: String,
    intermediateCodec: String
)

object CommonSettings:
  def read(conf: Configuration): Either[Vector[String], CommonSettings] =
    val r = SettingsReader(conf)
    val run = r.runId(SettingKeys.RunIdKey)
    val root = r.str(SettingKeys.OutputRoot)
    val codec = r.str(SettingKeys.IntermediateCodec)
    r.result(CommonSettings(run, root, codec))

  /** Reads one source dataset's snapshot label. */
  def snapshot(conf: Configuration, ds: SourceType): Either[Vector[String], String] =
    val r = SettingsReader(conf)
    val s = r.snapshot(SettingKeys.snapshot(ds))
    r.result(s)

  def orThrow[A](e: Either[Vector[String], A]): A =
    e.fold(es => throw new IllegalArgumentException(es.mkString("; ")), identity)
