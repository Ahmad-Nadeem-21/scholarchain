package scholarchain.core.ids

import scholarchain.core.config.ConfigText

/** Kind of one configured Spark input (Phase 7 D-13 item 1). The set is closed: it is exactly the
  * input kinds Spark's `InputPaths.all` emits (`modules/spark/.../config/SparkJobSettings.scala`),
  * in that order. Each case has a frozen, case-sensitive `wire` string; a Scala rename never
  * changes it.
  */
enum InputKind(val wire: String):
  case Works extends InputKind("works")
  case Teams extends InputKind("teams")
  case Pairs extends InputKind("pairs")
  case OversizeTeams extends InputKind("oversize-teams")
  case Venues extends InputKind("venues")
  case Institutions extends InputKind("institutions")
  case Topics extends InputKind("topics")
  case ErDecisions extends InputKind("er-decisions")

object InputKind:
  /** The kind whose wire string is exactly `s` (case-sensitive); otherwise Left, escaped. */
  def parse(s: String): Either[String, InputKind] =
    if s == null then Left("input kind is null")
    else
      values.find(_.wire == s).toRight(
        s"input kind must be one of ${values.map(_.wire).mkString(", ")}, got " +
          ConfigText.escape(s)
      )

/** The input-snapshot form `<label>#<kind>` of `RunInput.snapshot` (Phase 7 D-13 item 1).
  *
  * '''What it is.''' A validator and renderer over the existing `RunInput.snapshot` string field.
  * It changes no record, wire format, schema version, or run ID derivation: [[render]] is
  * byte-identical to Spark's current interpolation `s"$snapshot#$kind"` (`InputDigests.compute`),
  * so adopting it leaves every Spark run manifest and run ID unchanged.
  *
  * '''Rule.''' Exactly one `#` ([[Separator]]). The part before it is a plain snapshot label
  * ([[SnapshotLabel.parse]]; a `+` snapshot-set label is refused). The part after it is the exact,
  * case-sensitive wire string of one [[InputKind]]. `#` is in neither alphabet, so the split is
  * unambiguous, and an accepted string is printable ASCII.
  *
  * '''Other `RunInput.snapshot` shapes (not covered here).''' The Spark stage is the only producer
  * of this `#kind` form. The entity-resolution CLI (`ErCli` via `ErRun.manifest`) writes the plain
  * `--snapshot` value into every one of its `RunInput.snapshot` fields (one per input: works,
  * profiles, candidates; the kind is not in the string), and today checks only that it is present,
  * not that it is a plain label. Hadoop writes no `RunInput` (its run-input record is the separate
  * `RunInputsRecord` in `modules/hadoop`). A consumer validating `RunInput.snapshot` across stages
  * must therefore decide per stage which shape it expects; this type does not accept the plain
  * form.
  *
  * Laws: `parse(render(l, k)) == Right(InputSnapshot(l, k))` for every plain label `l` and kind
  * `k`, and `parse(s).map(_.rendered) == Right(s)` for every accepted `s`.
  *
  * Error messages show the offending value only through `ConfigText.escape`.
  */
final case class InputSnapshot private (label: String, kind: InputKind):
  /** This value's string form, `render(label, kind)`. */
  def rendered: String = InputSnapshot.render(label, kind)

object InputSnapshot:

  /** Separator between the label and the kind. */
  val Separator: Char = '#'

  /** `s"$label#${kind.wire}"`, exactly. `label` is not checked here (it matches Spark's current
    * interpolation byte for byte); use [[of]] or [[parse]] to validate.
    */
  def render(label: String, kind: InputKind): String = s"$label#${kind.wire}"

  /** The input snapshot of a plain label and a kind; Left (escaped) when `label` is not plain. */
  def of(label: String, kind: InputKind): Either[String, InputSnapshot] =
    SnapshotLabel.parse(label).map(l => new InputSnapshot(l, kind))

  /** True when `s` is a valid `<label>#<kind>` string. */
  def isValid(s: String): Boolean = parse(s).isRight

  /** The (label, kind) of `s`, or Left with an escaped, printable-ASCII message. */
  def parse(s: String): Either[String, InputSnapshot] =
    if s == null then Left("input snapshot is null")
    else
      val parts = s.split(java.util.regex.Pattern.quote(Separator.toString), -1).toVector
      if parts.size != 2 then
        Left(
          s"input snapshot must be <label>$Separator<kind> with exactly one '$Separator', got " +
            ConfigText.escape(s)
        )
      else
        for
          l <- SnapshotLabel.parse(parts(0)).left.map(e => s"input snapshot label: $e")
          k <- InputKind.parse(parts(1)).left.map(e => s"input snapshot kind: $e")
        yield new InputSnapshot(l, k)
