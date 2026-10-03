package scholarchain.hadoop.testkit

import org.apache.hadoop.fs.{FileStatus, LocalFileSystem, Path, RawLocalFileSystem}
import org.apache.hadoop.fs.permission.FsPermission

/** Test-only local file system for running Hadoop's LocalJobRunner on developer machines that have
  * no Hadoop native binaries (for example Windows without winutils.exe). It is the stock
  * RawLocalFileSystem with permission and owner changes turned into no-ops and file statuses
  * reported without shelling out for permissions. Data reads and writes are unchanged.
  *
  * It is never used by production code: production jobs run on EMR with the cluster's file systems.
  * Tests select it with `fs.file.impl` (see LocalHadoop).
  */
class PermissionlessRawLocalFs extends RawLocalFileSystem:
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

class PermissionlessLocalFs extends LocalFileSystem(new PermissionlessRawLocalFs)
