package scholarchain.tests.support

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileStatus, LocalFileSystem, Path, RawLocalFileSystem}
import org.apache.hadoop.fs.permission.FsPermission

/** Test-only harness for Hadoop's LocalJobRunner, owned by test-engineer (under tests/).
  *
  * Modeled on the hadoop module's test-only testkit (which is not on this project's classpath). On
  * Linux `init()` changes nothing. On Windows without Hadoop native binaries,
  * `org.apache.hadoop.fs.Path` is initialized with the real OS name, then
  * `org.apache.hadoop.util.Shell` is initialized while `os.name` reads as a non-Windows system (so
  * Shell takes its portable Java paths), and `os.name` is restored immediately. Production code
  * never uses this.
  */
object LocalMr:
  private val isWindows: Boolean =
    Option(System.getProperty("os.name")).exists(_.startsWith("Windows"))

  private lazy val initialized: Boolean =
    if isWindows then
      val loader = getClass.getClassLoader
      Class.forName("org.apache.hadoop.fs.Path", true, loader)
      val real = System.getProperty("os.name")
      System.setProperty("os.name", "ScholarChainCrossModuleTest")
      try Class.forName("org.apache.hadoop.util.Shell", true, loader)
      finally System.setProperty("os.name", real)
    true

  def init(): Unit = { val _ = initialized }

  /** Local job runner, local file system, and (on Windows) no permission calls. */
  def conf(): Configuration =
    init()
    val c = new Configuration()
    c.set("mapreduce.framework.name", "local")
    c.set("fs.defaultFS", "file:///")
    if isWindows then
      c.set("fs.file.impl", classOf[TestPermissionlessLocalFs].getName)
      c.setBoolean("fs.file.impl.disable.cache", true)
    c

/** RawLocalFileSystem with permission and owner changes as no-ops (test only). */
class TestPermissionlessRawLocalFs extends RawLocalFileSystem:
  override def setPermission(p: Path, permission: FsPermission): Unit = ()
  override def setOwner(p: Path, username: String, groupname: String): Unit = ()
  override def mkdirs(f: Path, permission: FsPermission): Boolean = super.mkdirs(f)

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

  override def getFileStatus(f: Path): FileStatus = plain(super.getFileStatus(f))
  override def getFileLinkStatus(f: Path): FileStatus = plain(super.getFileLinkStatus(f))
  override def listStatus(f: Path): Array[FileStatus] = super.listStatus(f).map(plain)

class TestPermissionlessLocalFs extends LocalFileSystem(new TestPermissionlessRawLocalFs)
