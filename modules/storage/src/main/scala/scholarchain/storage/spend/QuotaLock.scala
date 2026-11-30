package scholarchain.storage.spend

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.{FileChannel, FileLock, OverlappingFileLockException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.time.Instant

import scala.util.control.NonFatal

/** Why the quota lock could not be taken. */
enum QuotaLockRefusal(val message: String):
  /** Another process (or another holder in this JVM) holds it. `holder` is what that holder wrote
    * about itself, when it could be read.
    */
  case Busy(path: String, holder: Option[String])
      extends QuotaLockRefusal(
        s"another live run holds the Titan quota lock $path" +
          holder.fold("")(h => s" ($h)") +
          ": a second live loader or retriever would share the 60 requests per minute Titan quota; " +
          "wait for it to finish. The lock belongs to the running process, not to the file: a " +
          "file left by a process that has exited never blocks, so if the recorded pid is not " +
          "running this refusal means another process (or a stale handle in this JVM) holds it; " +
          "end that process and retry. Do not delete the file while a holder is alive"
      )

  /** The lock file could not be created or opened. */
  case Unavailable(path: String)
      extends QuotaLockRefusal(s"the Titan quota lock file $path could not be opened")

/** An exclusive, operating-system level lock on one file, held for the whole of a LIVE run of the
  * vector load or of the retrieval, so that two live processes never run at once and never share
  * the 60 requests per minute Titan Text Embeddings V2 quota (human decision m3). The per-process
  * 55 per minute limiter cannot do that across processes; this lock can.
  *
  * It is `FileChannel.tryLock`, an advisory-or-mandatory lock the OS drops when the process ends,
  * even on a crash or a kill: there is no stale lock to clean up. Dry runs never take it.
  *
  * Only a one-byte region at offset 0 is locked; the holder note (pid, program, start time) is
  * written after it, so another process can read it on every platform (Windows refuses a read of a
  * locked region).
  *
  * {{{
  * QuotaLock.tryAcquire(QuotaLock.defaultPath, "retrieval") match
  *   case Left(refusal) => // print refusal.message, exit 5
  *   case Right(lock)   => try { ...live run... } finally lock.close()
  * }}}
  */
final class QuotaLock private (val path: Path, channel: FileChannel, lock: FileLock)
    extends AutoCloseable:
  @volatile private var open = true

  /** True until [[close]]. */
  def isHeld: Boolean = open && lock.isValid

  /** Releases the lock. Idempotent. The file is left in place (it is never deleted). */
  override def close(): Unit = synchronized {
    if open then
      open = false
      try lock.release()
      catch case NonFatal(_) => ()
      try channel.close()
      catch case NonFatal(_) => ()
  }

object QuotaLock:
  /** Where the lock file lives unless a `--quota-lock` flag says otherwise, relative to the
    * REPOSITORY ROOT like [[SpendBudget.DefaultPath]] ([[defaultPath]] anchors it there).
    */
  val DefaultPath: String = ".ops/aws-spend/titan-quota.lock"

  /** The absolute default lock path anchored at the repository root; throws `IllegalStateException`
    * when no root is found (no fallback to the working directory). Use [[SpendPaths.defaultLock]]
    * for an `Either`.
    */
  def defaultPath: Path =
    SpendPaths.defaultLock().fold(m => throw new IllegalStateException(m), identity)

  private val NoteOffset = 1L
  private val MaxNote = 200

  /** Takes the lock without waiting. `program` is a short label for the holder note (for example
    * `vector-load` or `retrieval`); the note carries the process ID and the start time, never a
    * credential. Creates the parent directory and the file when they are missing.
    */
  def tryAcquire(path: Path, program: String): Either[QuotaLockRefusal, QuotaLock] =
    val abs = path.toAbsolutePath
    try
      Option(abs.getParent).foreach(p => Files.createDirectories(p))
      val channel = FileChannel.open(
        abs,
        StandardOpenOption.CREATE,
        StandardOpenOption.READ,
        StandardOpenOption.WRITE
      )
      val acquired =
        try Option(channel.tryLock(0L, 1L, false))
        catch
          case _: OverlappingFileLockException => None // this JVM already holds it
          case e: IOException =>
            channel.close()
            throw e
      acquired match
        case None =>
          channel.close()
          Left(QuotaLockRefusal.Busy(abs.toString, holderNote(abs)))
        case Some(lock) =>
          writeNote(channel, program)
          Right(new QuotaLock(abs, channel, lock))
    catch case NonFatal(_) => Left(QuotaLockRefusal.Unavailable(abs.toString))

  private def writeNote(channel: FileChannel, program: String): Unit =
    try
      val label = program.filter(c => c >= 0x20 && c <= 0x7e).take(40)
      val note = s"pid=${ProcessHandle.current().pid()} program=$label since=${Instant.now()}"
      channel.truncate(NoteOffset)
      channel.write(ByteBuffer.wrap(note.getBytes(UTF_8)), NoteOffset)
      channel.force(false)
    catch case NonFatal(_) => () // the note is a courtesy; the lock is what counts

  private def holderNote(path: Path): Option[String] =
    // positional read after the locked byte: a plain read of the whole file would fail on Windows,
    // which refuses to read a region another handle has locked
    try
      val ch = FileChannel.open(path, StandardOpenOption.READ)
      try
        val buf = ByteBuffer.allocate(MaxNote)
        val n = ch.read(buf, NoteOffset)
        if n <= 0 then None
        else
          Some(new String(buf.array(), 0, n, UTF_8).filter(c => c >= 0x20 && c <= 0x7e).trim)
            .filter(_.nonEmpty)
      finally ch.close()
    catch case NonFatal(_) => None
