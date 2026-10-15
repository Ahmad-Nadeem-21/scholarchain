package scholarchain.spark.testkit

import java.nio.file.{Files, Path}

import org.apache.hadoop.fs.{FileStatus, LocalFileSystem, Path as HPath, RawLocalFileSystem}
import org.apache.hadoop.fs.permission.FsPermission
import org.apache.spark.sql.SparkSession

/** Test harness for Spark local mode.
  *
  * On Linux (EMR, CI) nothing special happens. On a Windows developer machine without Hadoop's
  * native binaries (winutils.exe, hadoop.dll), Hadoop's `Shell` and local permission calls fail.
  * `init()` initializes `org.apache.hadoop.util.Shell` while `os.name` reads as a non-Windows,
  * non-Linux system, so Shell takes its portable Java code paths, and restores `os.name` at once.
  * `org.apache.hadoop.fs.Path` is initialized first with the real OS name, so drive-letter paths
  * keep working. Together with PermissionlessLocalFs this lets real Spark jobs read and write local
  * Parquet. The same technique is used by the Hadoop module's test kit; it is copied, not linked,
  * because sparkAnalytics must not depend on hadoop (CLAUDE.md boundary rule 2). Production code
  * never uses this object.
  */
object LocalSpark:
  private val isWindows: Boolean =
    Option(System.getProperty("os.name")).exists(_.startsWith("Windows"))

  private lazy val initialized: Boolean =
    if isWindows then
      val loader = getClass.getClassLoader
      Class.forName("org.apache.hadoop.fs.Path", true, loader)
      val real = System.getProperty("os.name")
      System.setProperty("os.name", "ScholarChainLocalTest")
      try Class.forName("org.apache.hadoop.util.Shell", true, loader)
      finally System.setProperty("os.name", real)
    true

  /** One shared local session per test JVM (forked tests). Two cores, few shuffle partitions. */
  lazy val session: SparkSession =
    val _ = initialized
    val b = SparkSession.builder()
      .master("local[2]")
      .appName("scholarchain-spark-tests")
      .config("spark.ui.enabled", "false")
      .config("spark.sql.shuffle.partitions", "4")
      .config("spark.default.parallelism", "4")
      .config("spark.sql.session.timeZone", "UTC")
      .config("spark.driver.host", "127.0.0.1")
      .config("spark.driver.bindAddress", "127.0.0.1")
      // Spark 4 session artifact isolation gives each task an ExecutorClassLoader that asks the
      // driver's artifact file server for every class Janino probes. On Windows that loopback
      // stream intermittently never completes and a task hangs forever (Phase 6 review m1). No
      // test here adds session artifacts, so isolation is switched off for the test session only.
      .config("spark.sql.artifact.isolation.enabled", "false")
    val withFs =
      if isWindows then
        b.config("spark.hadoop.fs.file.impl", classOf[PermissionlessLocalFs].getName)
          .config("spark.hadoop.fs.file.impl.disable.cache", "true")
      else b
    val s = withFs.getOrCreate()
    s.sparkContext.setLogLevel("WARN")
    s

  /** A fresh directory under the module's target tree (never outside the repository build dir). */
  def tempDir(prefix: String): Path =
    val base = Path.of("target", "spark-test-runs").toAbsolutePath
    Files.createDirectories(base)
    Files.createTempDirectory(base, prefix)

/** RawLocalFileSystem with permission and owner changes as no-ops (test only). */
class PermissionlessRawLocalFs extends RawLocalFileSystem:
  override def setPermission(p: HPath, permission: FsPermission): Unit = ()
  override def setOwner(p: HPath, username: String, groupname: String): Unit = ()
  override def mkdirs(f: HPath, permission: FsPermission): Boolean = super.mkdirs(f)

  private def plain(s: FileStatus): FileStatus =
    new FileStatus(
      s.getLen,
      s.isDirectory,
      s.getReplication.toInt,
      s.getBlockSize,
      s.getModificationTime,
      s.getAccessTime,
      if s.isDirectory then FsPermission.getDirDefault else FsPermission.getFileDefault,
      "local",
      "local",
      s.getPath
    )

  override def getFileStatus(f: HPath): FileStatus = plain(super.getFileStatus(f))
  override def getFileLinkStatus(f: HPath): FileStatus = plain(super.getFileLinkStatus(f))
  override def listStatus(f: HPath): Array[FileStatus] = super.listStatus(f).map(plain)

class PermissionlessLocalFs extends LocalFileSystem(new PermissionlessRawLocalFs)
