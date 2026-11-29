package scholarchain.storage.spend

import java.nio.file.{Files, Path, Paths}

import scala.util.control.NonFatal

/** Where the spend ledger and the quota lock live (review-08 finding 2, human decision).
  *
  * The ledger is the one place the USD 0.50 cap is checked, so it must be the same file whatever
  * directory a program is started from. The defaults are therefore ANCHORED at the repository root
  * (the nearest directory, searching upward from the working directory, that holds both `build.sbt`
  * and `.git`), and an explicit path must be absolute. There is no fallback to the working
  * directory: when no root is found the program refuses.
  */
object SpendPaths:
  /** The nearest ancestor of `from` (itself included) holding `build.sbt` and `.git`. */
  def findRepoRoot(from: Path): Either[String, Path] =
    try
      var dir: Path = from.toAbsolutePath.normalize
      var found: Option[Path] = None
      while found.isEmpty && dir != null do
        if Files.isRegularFile(dir.resolve("build.sbt")) && Files.exists(dir.resolve(".git")) then
          found = Some(dir)
        else dir = dir.getParent
      found.toRight(
        s"the repository root (a directory holding build.sbt and .git) was not found above " +
          s"${from.toAbsolutePath.normalize}; run from inside the repository, or pass an absolute " +
          "--spend-ledger and --quota-lock"
      )
    catch case NonFatal(_) => Left("the repository root could not be searched for")

  private def cwd: Path = Paths.get("").toAbsolutePath

  /** `relative` (a path below the repository root) as an absolute path anchored at the root found
    * from `from`.
    */
  def anchored(relative: String, from: Path): Either[String, Path] =
    findRepoRoot(from).map(_.resolve(relative).normalize)

  /** The default ledger path, absolute, anchored at the repository root. */
  def defaultLedger(from: Path = cwd): Either[String, Path] =
    anchored(SpendBudget.DefaultPath, from)

  /** The default quota lock path, absolute, anchored at the repository root. */
  def defaultLock(from: Path = cwd): Either[String, Path] =
    anchored(QuotaLock.DefaultPath, from)

  /** An explicitly passed `--spend-ledger` or `--quota-lock` value: it must be an absolute path (a
    * relative one would silently start a second budget or a second lock when the program is
    * launched from another directory).
    */
  def resolveExplicit(raw: String): Either[String, Path] =
    if raw == null || raw.trim.isEmpty then Left("the path is empty")
    else
      try
        val p = Paths.get(raw)
        if p.isAbsolute then Right(p.normalize)
        else
          Left(
            s"the path '$raw' is relative; give an absolute path (a relative ledger or lock would " +
              "depend on the directory the program is started from and could start a second budget)"
          )
      catch case NonFatal(_) => Left("the path is not a valid file path")

  /** The explicit value when given (absolute, else refused), else the anchored default. */
  def resolve(
      explicit: Option[String],
      default: Path => Either[String, Path],
      from: Path = cwd
  ): Either[String, Path] =
    explicit match
      case Some(raw) => resolveExplicit(raw)
      case None => default(from)
