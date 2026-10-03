package scholarchain.hadoop.testkit

import org.apache.hadoop.conf.Configuration

/** Test harness for Hadoop's LocalJobRunner.
  *
  * On Linux (EMR, CI) `init()` changes nothing. On a Windows developer machine without Hadoop's
  * native binaries (winutils.exe, hadoop.dll), the LocalJobRunner fails inside `Shell` and
  * `NativeIO.Windows`. `init()` then initializes `org.apache.hadoop.util.Shell` while the `os.name`
  * property reads as a non-Windows, non-Linux system, so Shell takes its portable Java code paths,
  * and restores `os.name` immediately afterwards. `org.apache.hadoop.fs.Path` is initialized first,
  * with the real OS name, so Windows drive-letter paths keep working. Together with
  * PermissionlessLocalFs this lets the real MapReduce jobs run locally. Production code never uses
  * this object.
  */
object LocalHadoop:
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

  def init(): Unit = { val _ = initialized }

  /** A local-mode configuration: local job runner, local file system, no permission calls. */
  def conf(): Configuration =
    init()
    val c = new Configuration()
    c.set("mapreduce.framework.name", "local")
    c.set("fs.defaultFS", "file:///")
    if isWindows then
      c.set("fs.file.impl", classOf[PermissionlessLocalFs].getName)
      c.setBoolean("fs.file.impl.disable.cache", true)
    c
