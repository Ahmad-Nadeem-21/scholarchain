package scholarchain.core.ids

import scholarchain.core.config.ConfigText

/** The one shared snapshot-label rule (Phase 7 D-12 item 3, review Q2).
  *
  * A snapshot label names one source dataset snapshot (for example `2026-09-01`, taken from the
  * dataset manifest's `SNAPSHOT_DATE`) or one run's input snapshot (for example a Spark job's
  * configured `snapshot`). Labels appear in output paths, in S3 object user metadata (printable
  * ASCII only), and in `Provenance.snapshot`, so a label is:
  *
  *   - ASCII only: the first character is an ASCII letter or digit, the rest are ASCII letters,
  *     digits, `.`, `_`, or `-`;
  *   - free of whitespace, control, and format characters (none is in the allowed set);
  *   - 1 to [[MaxLength]] (64) characters.
  *
  * The pattern is [[Pattern]], identical to Hadoop's existing check (`IdSyntax.isVersionToken`), so
  * a producer that already enforces that rule keeps its behaviour when it adopts this one. The
  * character classes are plain ASCII ranges and the pattern is compiled without
  * `UNICODE_CHARACTER_CLASS`, so non-ASCII letters and digits (Arabic-Indic, fullwidth,
  * mathematical) never match.
  *
  * '''Snapshot sets (derived labels).''' A derived record built from members of more than one
  * snapshot carries a snapshot-set label: the members' distinct labels, sorted (String order, which
  * for ASCII labels is byte order) and joined with `+`. Producers: Hadoop
  * `MatchFeatures.snapshotLabel` (MatchCandidate provenance) and entity-resolution
  * `Resolver.snapshotLabel` (decision provenance), both
  * `Vector(a, b).distinct.sorted.mkString("+")`. When both members share one label, the set is that
  * single label. `+` is not in the plain-label alphabet, so a set label is never mistaken for a
  * plain label, and it is never valid where a plain label is required (output path segments, run
  * configuration). [[combine]] builds a set label and [[parseSet]] checks one; a set has 1 to
  * [[MaxSetMembers]] members.
  *
  * '''Provenance validation (decision, D-12 item 3).''' Core `Validation.provenance` still checks
  * only that `snapshot` is non-blank; it does not apply this rule yet. Reasons: (1) derived records
  * (MatchCandidate, entity-resolution decisions) legitimately carry `+` set labels, so the plain
  * rule would reject them; (2) Spark (`SparkJobSettings.validate`) and the entity-resolution CLI
  * (`--snapshot`) accept any non-blank label today, so records they already wrote under the current
  * schema versions could carry labels that this rule rejects, and narrowing what a v1/v2 record may
  * hold would change the field's meaning without a schema-version change. Producers adopt [[parse]]
  * at their configuration boundary first; tightening provenance validation (to [[isValidSet]]) is a
  * later, separately reviewed contract change.
  *
  * Error messages show the offending value only through `ConfigText.escape` (D-09 m2).
  */
object SnapshotLabel:

  /** The plain-label pattern (whole-string match). */
  val Pattern: String = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}"

  /** Longest plain label, in characters (all ASCII, so also in bytes). */
  val MaxLength: Int = 64

  /** Separator of a snapshot-set label's members. */
  val SetSeparator: Char = '+'

  /** Most members a snapshot-set label may have (a format bound, not a tunable threshold). */
  val MaxSetMembers: Int = 8

  private val Compiled = java.util.regex.Pattern.compile(Pattern)

  /** True when `s` is a plain snapshot label. */
  def isValid(s: String): Boolean = s != null && Compiled.matcher(s).matches()

  /** `s` unchanged when it is a plain snapshot label; otherwise Left with an escaped message. */
  def parse(s: String): Either[String, String] =
    if isValid(s) then Right(s)
    else Left(s"snapshot label must match $Pattern, got ${shown(s)}")

  /** True when `s` is a snapshot-set label: 1 to MaxSetMembers plain labels, strictly ascending,
    * joined with `+`. A single plain label is a set of one.
    */
  def isValidSet(s: String): Boolean = parseSet(s).isRight

  /** `s` unchanged when it is a snapshot-set label; otherwise Left with an escaped message. */
  def parseSet(s: String): Either[String, String] =
    if s == null then Left("snapshot-set label is null")
    else
      val members = s.split(java.util.regex.Pattern.quote(SetSeparator.toString), -1).toVector
      if members.size > MaxSetMembers then
        Left(s"snapshot-set label has more than $MaxSetMembers members, got ${shown(s)}")
      else
        members.find(m => !isValid(m)) match
          case Some(m) =>
            Left(s"snapshot-set member must match $Pattern, got ${shown(m)} in ${shown(s)}")
          case None =>
            if members.zip(members.drop(1)).exists((a, b) => a.compareTo(b) >= 0) then
              Left(s"snapshot-set members must be distinct and sorted, got ${shown(s)}")
            else Right(s)

  /** The snapshot-set label of `labels`: distinct, sorted, joined with `+`. Every label must be a
    * plain label, and there must be 1 to MaxSetMembers distinct labels. For two members this equals
    * `Vector(a, b).distinct.sorted.mkString("+")`, the existing producers' formula.
    */
  def combine(labels: Iterable[String]): Either[String, String] =
    val xs = labels.toVector
    xs.find(l => !isValid(l)) match
      case Some(bad) => Left(s"snapshot label must match $Pattern, got ${shown(bad)}")
      case None =>
        val distinct = xs.distinct.sorted
        if distinct.isEmpty then Left("snapshot-set label needs at least one label")
        else if distinct.size > MaxSetMembers then
          Left(s"snapshot-set label has more than $MaxSetMembers members (${distinct.size})")
        else Right(distinct.mkString(SetSeparator.toString))

  private def shown(s: String): String = if s == null then "null" else ConfigText.escape(s)
