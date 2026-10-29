package scholarchain.tests.support

import java.io.{FileNotFoundException, IOException}
import java.net.URI

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FSDataInputStream, FSDataOutputStream, FileStatus, FileSystem, Path}
import org.apache.hadoop.fs.permission.FsPermission
import org.apache.hadoop.util.Progressable

/** Test-only Hadoop FileSystem for the `s3a` scheme, backed by a local directory (test-engineer,
  * Phase 7 m3). It lets the real Spark job write a run whose `outputRoot` is a genuine
  * `s3a://<bucket>/<prefix>` URI, exactly as on EMR, so the load manifests Spark writes name an S3
  * output root that storage's loader accepts without any hand edit of manifest JSON.
  *
  * `s3a://<bucket>/<key>` is stored at `<root>/<bucket>/<key>`, where `<root>` is the configuration
  * value of [[TestS3aLocalFs.RootKey]]. Every operation translates its paths explicitly and returns
  * statuses with `s3a://` paths; there is no fall-through to the local file system with an `s3a`
  * path. The inner file system is the permission-less local file system of [[LocalMr]] (no
  * permission or owner calls, so it runs on Windows without Hadoop native binaries). It contacts no
  * network and links no AWS SDK. Production code never uses it.
  */
class TestS3aLocalFs extends FileSystem:
  private val inner = new TestPermissionlessRawLocalFs
  private var bucket: String = ""
  private var fsUri: URI = URI.create("s3a://unset")
  private var localRoot: String = ""
  private var workingDir: Path = new Path("s3a://unset/")

  override def getScheme: String = "s3a"

  override def initialize(name: URI, conf: Configuration): Unit =
    super.initialize(name, conf)
    setConf(conf)
    val root = conf.get(TestS3aLocalFs.RootKey)
    if root == null || root.isEmpty then
      throw new IOException(s"${TestS3aLocalFs.RootKey} is not set")
    if name.getAuthority == null then throw new IOException(s"no bucket in $name")
    bucket = name.getAuthority
    fsUri = URI.create(s"s3a://$bucket")
    workingDir = new Path(s"s3a://$bucket/")
    localRoot = java.nio.file.Paths.get(root).toAbsolutePath.toUri.getPath.stripSuffix("/")
    inner.initialize(URI.create("file:///"), conf)

  override def getUri: URI = fsUri

  private def bucketBase: String = s"$localRoot/$bucket"

  private def toLocal(p: Path): Path =
    val u = makeQualified(p).toUri
    if u.getScheme != "s3a" || u.getAuthority != bucket then
      throw new IOException(s"$p is not in s3a://$bucket")
    val key = Option(u.getPath).getOrElse("/")
    new Path("file", null, bucketBase + (if key.isEmpty then "/" else key))

  private def toS3(local: Path): Path =
    val lp = local.toUri.getPath.stripSuffix("/")
    if lp == bucketBase then new Path("s3a", bucket, "/")
    else if lp.startsWith(bucketBase + "/") then
      new Path("s3a", bucket, lp.substring(bucketBase.length))
    else throw new IOException(s"$local is outside $bucketBase")

  private def back(s: FileStatus): FileStatus =
    new FileStatus(
      s.getLen,
      s.isDirectory,
      s.getReplication.toInt,
      s.getBlockSize,
      s.getModificationTime,
      s.getAccessTime,
      s.getPermission,
      s.getOwner,
      s.getGroup,
      toS3(s.getPath)
    )

  override def open(f: Path, bufferSize: Int): FSDataInputStream =
    inner.open(toLocal(f), bufferSize)

  override def create(
      f: Path,
      permission: FsPermission,
      overwrite: Boolean,
      bufferSize: Int,
      replication: Short,
      blockSize: Long,
      progress: Progressable
  ): FSDataOutputStream =
    inner.create(toLocal(f), permission, overwrite, bufferSize, replication, blockSize, progress)

  override def append(f: Path, bufferSize: Int, progress: Progressable): FSDataOutputStream =
    inner.append(toLocal(f), bufferSize, progress)

  override def rename(src: Path, dst: Path): Boolean = inner.rename(toLocal(src), toLocal(dst))

  override def delete(f: Path, recursive: Boolean): Boolean = inner.delete(toLocal(f), recursive)

  override def listStatus(f: Path): Array[FileStatus] =
    val local = toLocal(f)
    if !inner.exists(local) then throw new FileNotFoundException(s"$f does not exist")
    inner.listStatus(local).map(back)

  override def setWorkingDirectory(dir: Path): Unit = workingDir = makeQualified(dir)

  override def getWorkingDirectory: Path = workingDir

  override def mkdirs(f: Path, permission: FsPermission): Boolean =
    inner.mkdirs(toLocal(f), permission)

  override def getFileStatus(f: Path): FileStatus = back(inner.getFileStatus(toLocal(f)))

  override def close(): Unit =
    try inner.close()
    finally super.close()

object TestS3aLocalFs:
  /** Hadoop configuration key naming the local directory that backs every `s3a://` bucket. */
  val RootKey: String = "scholarchain.test.s3a.local-root"

  /** Points the `s3a` scheme of `conf` at this file system, backed by `root`. Only `s3a` changes;
    * `file:` and every other scheme are left as they were.
    */
  def install(conf: Configuration, root: java.nio.file.Path): Unit =
    conf.set("fs.s3a.impl", classOf[TestS3aLocalFs].getName)
    conf.setBoolean("fs.s3a.impl.disable.cache", true)
    conf.set(RootKey, root.toAbsolutePath.toString)
    // Hadoop's committer factory for s3a would name the S3A committers (hadoop-aws, not on this
    // classpath); the classic file output committer is what a local run uses.
    conf.set(
      "mapreduce.outputcommitter.factory.scheme.s3a",
      "org.apache.hadoop.mapreduce.lib.output.FileOutputCommitterFactory"
    )
