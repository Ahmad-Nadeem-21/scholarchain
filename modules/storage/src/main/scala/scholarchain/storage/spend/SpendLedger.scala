package scholarchain.storage.spend

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.Instant

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.storage.StorageError

/** The one budget this ledger guards (work order P16-V2-S2, human decision m1). */
object SpendBudget:
  /** The budget identifier written on every line; a line of another budget is refused on read. */
  val Id: String = "phase16-v2"

  /** The most the budget may ever be. It is the default and a ceiling: [[SpendLedger.open]] refuses
    * a higher cap, so raising it needs a code change.
    */
  val MaxUsd: BigDecimal = BigDecimal("0.50")

  /** Where the ledger lives unless a `--spend-ledger` flag says otherwise, relative to the
    * REPOSITORY ROOT (see [[SpendPaths]]): [[defaultPath]] anchors it there, whatever the working
    * directory is.
    */
  val DefaultPath: String = ".ops/aws-spend/phase16-v2-spend.jsonl"

  /** The absolute default ledger path, anchored at the repository root found upward from the
    * working directory. Throws `IllegalStateException` with a clear message when no root is found
    * (never falls back to the working directory); use [[SpendPaths.defaultLedger]] for an `Either`.
    */
  def defaultPath: Path =
    SpendPaths.defaultLedger().fold(m => throw new IllegalStateException(m), identity)

/** What kind of AWS spend a line records. */
enum SpendActivity(val wire: String):
  case VectorLoad extends SpendActivity("vector-load")
  case Retrieval extends SpendActivity("retrieval")

object SpendActivity:
  def parse(wire: String): Option[SpendActivity] = values.find(_.wire == wire)

/** One charge, billed or estimated, to put on the ledger.
  *
  * @param activity
  *   which program spent it
  * @param kind
  *   what the charge is, a short lowercase tag such as `titan-billed`, `titan-unusable-billed`,
  *   `s3vectors-put`, `s3vectors-storage-month`, `s3vectors-query`
  * @param runDir
  *   the output directory of the run that incurred it (the loader's `--out-dir`, the retriever's
  *   output directory)
  * @param tokens
  *   Titan input tokens billed (0 for a charge that is not a Titan call)
  * @param calls
  *   the number of API calls the charge covers
  * @param usd
  *   the amount, exact, in US dollars (never negative)
  * @param loadKey
  *   for the loader: the identity of what is being loaded (vector bucket, indexes, model ID and
  *   version, see the loader); it lets a second out-directory for the same load be recognised
  */
final case class SpendRecord(
    activity: SpendActivity,
    kind: String,
    runDir: String,
    tokens: Long,
    calls: Long,
    usd: BigDecimal,
    loadKey: Option[String] = None
)

/** A line as read back, with its timestamp. */
final case class StoredSpend(record: SpendRecord, at: String)

/** The persistent spend ledger of the USD 0.50 budget `phase16-v2` (human decision m1).
  *
  * It is append-only JSON lines, one per charge, and it is the ONE place the cap is checked
  * against: the total is the sum over ALL activities (vector load, retrieval) and ALL run
  * directories, so a new output directory cannot reset it. The loader's per-directory
  * `ledger.jsonl` stays what it was (resume state); this file is the money.
  *
  * Use from another module (the retrieval entry point):
  * {{{
  * val lock   = QuotaLock.tryAcquire(QuotaLock.defaultPath, "retrieval")   // live runs only
  * val ledger = SpendLedger.open(SpendBudget.defaultPath).toOption.get
  * ledger.admit(estimatedUsd)                  // Left(reason) = do not make the call
  * ledger.record(SpendRecord(SpendActivity.Retrieval, "titan-billed", outDir, tokens, 1, usd))
  * ledger.total
  * }}}
  *
  * Thread safe inside one JVM. Across processes the caller must hold the [[QuotaLock]] for the
  * whole live run; the in-memory total is a snapshot taken at [[SpendLedger.open]] or [[refresh]]
  * plus this instance's own records. [[record]] never refuses: money already spent is a fact, so a
  * record is always written, even when it takes the total over the cap (then [[admit]] refuses
  * everything).
  */
final class SpendLedger private (
    val path: Path,
    val capUsd: BigDecimal,
    now: () => String,
    initial: Vector[StoredSpend]
):
  private var lines: Vector[StoredSpend] = initial
  private var sum: BigDecimal = initial.map(_.record.usd).sum

  def budgetId: String = SpendBudget.Id

  /** The cumulative spend of the budget across every activity and run directory, in USD. */
  def total: BigDecimal = synchronized(sum)

  /** The cumulative spend of one activity. */
  def totalFor(activity: SpendActivity): BigDecimal =
    synchronized(lines.filter(_.record.activity == activity).map(_.record.usd).sum)

  /** What is left under the cap (never negative). */
  def remaining: BigDecimal = synchronized((capUsd - sum).max(BigDecimal(0)))

  /** Every line read or written so far, oldest first. */
  def entries: Vector[StoredSpend] = synchronized(lines)

  /** The distinct run directories of load lines with this `loadKey`. */
  def loadDirs(loadKey: String): Set[String] = synchronized(
    lines.filter(l => l.record.loadKey.contains(loadKey)).map(_.record.runDir).toSet
  )

  /** The Titan input tokens recorded for one run directory (lines whose kind starts with `titan`).
    */
  def titanTokensOf(runDir: String): Long = synchronized(
    lines.filter(l => l.record.runDir == runDir && l.record.kind.startsWith("titan"))
      .map(_.record.tokens).sum
  )

  /** Asks whether `extraUsd` more may be spent: `Left(reason)` when the cumulative total plus
    * `extraUsd` would pass the cap. Writes nothing (a check, not a held reservation); call it
    * before each billed call, with the call's estimated cost, and [[record]] the real charge after
    * it.
    */
  def admit(extraUsd: BigDecimal): Either[String, Unit] = synchronized {
    if extraUsd < 0 then Left("a negative amount cannot be admitted")
    else
      val projected = sum + extraUsd
      if projected > capUsd then
        Left(
          s"spend cap reached: the cumulative spend of budget $budgetId would be USD " +
            s"${projected.setScale(8, BigDecimal.RoundingMode.UP)}, over the cap of USD $capUsd " +
            s"(USD ${sum.setScale(8, BigDecimal.RoundingMode.UP)} already recorded in $path)"
        )
      else Right(())
  }

  /** Appends one charge. One `write` of one line, so a crash loses at most the line in flight. */
  def record(r: SpendRecord): Either[StorageError, Unit] = synchronized {
    SpendLedger.validate(r) match
      case Some(problem) => Left(StorageError.InvalidArgument(problem))
      case None =>
        try
          val at = now()
          Option(path.toAbsolutePath.getParent).foreach(p => Files.createDirectories(p))
          SpendLedger.repairTail(path, at)
          Files.write(
            path,
            (ujson.write(SpendLedger.toJson(r, at)) + "\n").getBytes(UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND
          )
          lines = lines :+ StoredSpend(r, at)
          sum += r.usd
          Right(())
        catch
          case NonFatal(_) =>
            Left(StorageError.Transient("the spend ledger could not be written"))
  }

  /** Re-reads the file (after acquiring the [[QuotaLock]], when another process may have written).
    */
  def refresh(): Either[StorageError, Unit] = synchronized {
    SpendLedger.read(path).map { l =>
      lines = l
      sum = l.map(_.record.usd).sum
    }
  }

object SpendLedger:
  private val KindPattern = "[a-z0-9][a-z0-9-]{0,39}".r

  /** Opens the ledger at `path` (a missing file is an empty ledger and is not created). The cap may
    * be lowered but never raised above [[SpendBudget.MaxUsd]]. A line of another budget, or a line
    * that does not parse (the last line of the file excepted, which a crash can cut short), is a
    * refusal: a damaged ledger is never read as "nothing spent".
    */
  def open(
      path: Path,
      capUsd: BigDecimal = SpendBudget.MaxUsd,
      now: () => String = () => Instant.now().toString
  ): Either[StorageError, SpendLedger] =
    if capUsd <= 0 || capUsd > SpendBudget.MaxUsd then
      Left(
        StorageError.InvalidArgument(
          s"the spend cap must be above 0 and at most USD ${SpendBudget.MaxUsd}"
        )
      )
    else read(path).map(l => new SpendLedger(path, capUsd, now, l))

  /** Makes the file end on a line break before an append (review-08 finding 6), so a record is
    * never glued to a cut-off last line (which would make the ledger fail closed on the next open).
    *
    *   - a last line that is complete but lacks its line break (it parses): a line break is added.
    *   - a last line that is cut off (does not parse): the fragment is MOVED ASIDE to a sidecar
    *     `<ledger>.corrupt-<timestamp>` (never deleted, kept for a human) and the ledger is cut
    *     back to its last complete line. A newline alone would not do: the fragment would become a
    *     damaged middle line and the next open would fail closed. Only the fragment, never a
    *     complete line, leaves the ledger.
    *
    * Conservative counting: a fragment never parsed, so its amount was never in the total and is
    * not counted. It was the line in flight when a crash happened; the loader re-derives Titan
    * spend from its own directory ledger (the `titan-reconciled` record), so that loss is covered
    * there. A retrieval line lost this way is unrecoverable, hence the sidecar for a human. Throws
    * when the repair cannot be done, so [[SpendLedger.record]] refuses to append.
    */
  private[spend] def repairTail(path: Path, at: String): Unit =
    if Files.exists(path) then
      val bytes = Files.readAllBytes(path)
      val nl = '\n'.toByte
      if bytes.nonEmpty && bytes.last != nl then
        val cut = bytes.lastIndexWhere(_ == nl) + 1
        val tail = new String(bytes, cut, bytes.length - cut, UTF_8)
        val complete = tail.trim.isEmpty ||
          scala.util.Try(parseLine(tail.stripSuffix("\r"))).isSuccess
        if complete then Files.write(path, Array(nl), StandardOpenOption.APPEND)
        else
          val stamp = at.replaceAll("[^0-9A-Za-z]", "")
          val side = path.resolveSibling(path.getFileName.toString + ".corrupt-" + stamp)
          Files.write(side, bytes.slice(cut, bytes.length), StandardOpenOption.CREATE_NEW)
          val ch = java.nio.channels.FileChannel.open(path, StandardOpenOption.WRITE)
          try ch.truncate(cut.toLong)
          finally ch.close()

  private[spend] def validate(r: SpendRecord): Option[String] =
    if r.runDir == null || r.runDir.trim.isEmpty then Some("a spend record needs a run directory")
    else if r.runDir.length > 1000 then Some("the run directory of a spend record is too long")
    else if KindPattern.pattern.matcher(r.kind).matches() == false then
      Some("the kind of a spend record must be a short lowercase tag")
    else if r.tokens < 0 || r.calls < 0 then Some("tokens and calls cannot be negative")
    else if r.usd < 0 then Some("the amount of a spend record cannot be negative")
    else if r.loadKey.exists(k => k.isEmpty || k.length > 1000) then
      Some("the load key of a spend record is empty or too long")
    else None

  private[spend] def toJson(r: SpendRecord, at: String): ujson.Obj =
    val o = ujson.Obj(
      "budgetId" -> SpendBudget.Id,
      "activity" -> r.activity.wire,
      "kind" -> r.kind,
      "runDir" -> r.runDir,
      "tokens" -> ujson.Num(r.tokens.toDouble),
      "calls" -> ujson.Num(r.calls.toDouble),
      "usd" -> r.usd.bigDecimal.toPlainString,
      "at" -> at
    )
    r.loadKey.foreach(k => o("loadKey") = k)
    o

  private def parseLine(line: String): StoredSpend =
    val o = ujson.read(line).obj
    require(o("budgetId").str == SpendBudget.Id, "another budget")
    val activity = SpendActivity.parse(o("activity").str).getOrElse(
      throw new IllegalArgumentException("unknown activity")
    )
    val r = SpendRecord(
      activity,
      o("kind").str,
      o("runDir").str,
      o("tokens").num.toLong,
      o("calls").num.toLong,
      BigDecimal(o("usd").str),
      o.value.get("loadKey").map(_.str)
    )
    require(validate(r).isEmpty, "invalid record")
    StoredSpend(r, o("at").str)

  /** The lines of the file at `path`, or an empty ledger when there is no file. */
  def read(path: Path): Either[StorageError, Vector[StoredSpend]] =
    if !Files.exists(path) then Right(Vector.empty)
    else if !Files.isRegularFile(path) then
      Left(StorageError.IntegrityFailure("the spend ledger path is not a regular file"))
    else
      try
        val text = new String(Files.readAllBytes(path), UTF_8)
        val lines = text.split("\n", -1).toVector.map(_.stripSuffix("\r"))
          .filter(_.trim.nonEmpty)
        val out = mutable.ArrayBuffer.empty[StoredSpend]
        var bad: Option[StorageError] = None
        lines.zipWithIndex.foreach { (line, i) =>
          if bad.isEmpty then
            try out += parseLine(line)
            catch
              case NonFatal(_) =>
                // a crash can cut the LAST line short; a damaged earlier line is never skipped
                if i != lines.size - 1 || text.endsWith("\n") then
                  bad = Some(
                    StorageError.IntegrityFailure(
                      s"the spend ledger line ${i + 1} is not a valid line of budget ${SpendBudget.Id}"
                    )
                  )
        }
        bad.toLeft(out.toVector)
      catch case NonFatal(_) => Left(StorageError.Transient("the spend ledger could not be read"))
