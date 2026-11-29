package scholarchain.storage.spend

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit

import org.scalatest.funsuite.AnyFunSuite

class QuotaLockSpec extends AnyFunSuite:

  private def lockFile(): Path =
    val dir = Files.createTempDirectory("sc-lock-").resolve("deep")
    Files.createDirectories(dir)
    dir.resolve("q.lock")

  /** A separate JVM that tries the lock, reports LOCKED or BUSY on its first line and, when it got
    * it, keeps it until its standard input closes. Plain JDK source (java 11+ runs a .java file).
    */
  private final class Child(lock: Path):
    private val src = Files.createTempDirectory("sc-child-").resolve("H.java")
    Files.write(
      src,
      """import java.nio.channels.*;
        |import java.nio.file.*;
        |public class H {
        |  public static void main(String[] a) throws Exception {
        |    FileChannel c = FileChannel.open(Paths.get(a[0]), StandardOpenOption.CREATE,
        |        StandardOpenOption.READ, StandardOpenOption.WRITE);
        |    FileLock l = null;
        |    try { l = c.tryLock(0, 1, false); } catch (OverlappingFileLockException e) { }
        |    System.out.println(l == null ? "BUSY" : "LOCKED");
        |    System.out.flush();
        |    if (l != null) { System.in.read(); }
        |  }
        |}
        |""".stripMargin.getBytes(UTF_8)
    )
    private val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    private val proc = new ProcessBuilder(javaBin, src.toString, lock.toString)
      .redirectErrorStream(true).start()
    val first: String =
      new java.io.BufferedReader(new java.io.InputStreamReader(proc.getInputStream, UTF_8))
        .readLine()
    def release(): Unit =
      proc.getOutputStream.close()
      assert(proc.waitFor(30, TimeUnit.SECONDS), "the child did not exit")
    def kill(): Unit =
      proc.destroyForcibly()
      proc.waitFor(30, TimeUnit.SECONDS)

  test("the default lock path is the documented one") {
    assert(QuotaLock.DefaultPath == ".ops/aws-spend/titan-quota.lock")
  }

  test("a second acquire in the same JVM is refused as busy, with the holder note") {
    val f = lockFile()
    val first = QuotaLock.tryAcquire(f, "vector-load").toOption.get
    assert(first.isHeld)
    QuotaLock.tryAcquire(f, "retrieval") match
      case Left(b: QuotaLockRefusal.Busy) =>
        assert(b.message.contains("another live run holds the Titan quota lock"), b.message)
        assert(b.holder.exists(h => h.contains("program=vector-load") && h.contains("pid=")))
      case other => fail(s"expected Busy, got $other")
    first.close()
  }

  test("closing releases it, and a close is idempotent") {
    val f = lockFile()
    val first = QuotaLock.tryAcquire(f, "a").toOption.get
    first.close()
    first.close()
    assert(!first.isHeld)
    val second = QuotaLock.tryAcquire(f, "b")
    assert(second.isRight)
    second.toOption.get.close()
  }

  test("a lock file in a directory that cannot be created is Unavailable, not an exception") {
    val blocker = Files.createTempFile("sc-blocker-", ".txt")
    val r = QuotaLock.tryAcquire(blocker.resolve("x/q.lock"), "a")
    assert(r.left.toOption.exists(_.isInstanceOf[QuotaLockRefusal.Unavailable]), r.toString)
  }

  test("ANOTHER PROCESS cannot take a lock this process holds") {
    val f = lockFile()
    val mine = QuotaLock.tryAcquire(f, "vector-load").toOption.get
    val child = new Child(f)
    try assert(child.first == "BUSY", child.first)
    finally child.kill()
    mine.close()
  }

  test("this process is refused while ANOTHER PROCESS holds the lock, and gets it when it exits") {
    val f = lockFile()
    val child = new Child(f)
    assert(child.first == "LOCKED", child.first)
    try
      QuotaLock.tryAcquire(f, "retrieval") match
        case Left(_: QuotaLockRefusal.Busy) => ()
        case other => fail(s"expected Busy while the child holds it, got $other")
    finally child.release()
    val after = QuotaLock.tryAcquire(f, "retrieval")
    assert(after.isRight, "the OS dropped the lock when the child exited")
    after.toOption.get.close()
  }

  test("a killed holder leaves no stale lock") {
    val f = lockFile()
    val child = new Child(f)
    assert(child.first == "LOCKED")
    child.kill()
    // the OS releases a dead process's lock; on Windows that can trail the exit by a moment
    val deadline = System.nanoTime() + 10L * 1000000000L
    var after = QuotaLock.tryAcquire(f, "x")
    while after.isLeft && System.nanoTime() < deadline do
      Thread.sleep(100)
      after = QuotaLock.tryAcquire(f, "x")
    assert(after.isRight, after.toString)
    after.toOption.get.close()
  }
