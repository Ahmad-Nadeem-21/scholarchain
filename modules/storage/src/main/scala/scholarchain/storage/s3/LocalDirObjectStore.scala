package scholarchain.storage.s3

import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.storage.StorageError

/** A READ-ONLY [[ObjectStore]] over a local directory: a copy of one Spark run (for example made
  * with `aws s3 sync`), addressed with the bucket and key prefix the run's manifest names
  * (`outputRoot`). Used only by the priority-keys program to read a run from disk.
  *
  * The one write, `putIfAbsent`, is refused. A key is mapped below the directory only after it
  * passes the segment rules, so no `..` or absolute path can leave it; a symbolic link or a
  * directory is not an object; a file over `limits.maxObjectBytes` is `TooLarge`.
  *
  * @param dir
  *   the directory that holds what lives at `s3://bucket/prefix/`
  */
final class LocalDirObjectStore(dir: Path, bucket: String, prefix: String) extends ObjectStore:
  def limits: ObjectStoreLimits = ObjectStoreLimits.Default

  private val root = dir.toAbsolutePath.normalize()
  private val MaxHashBytes = 16L * 1024 * 1024
  private val MaxListed = 100000

  private def file(ref: ObjectRef): Either[StorageError, Path] =
    val key = ref.key
    val rel =
      if ref.bucket != bucket then None
      else if prefix.isEmpty then Some(key)
      else if key.startsWith(prefix + "/") then Some(key.substring(prefix.length + 1))
      else None
    rel.filter(r =>
      r.nonEmpty && r.split("/", -1).forall(s =>
        s.nonEmpty && s != "." && s != ".." && !s.contains("\\")
      )
    ) match
      case None => Left(StorageError.InvalidArgument("the key is outside the local run directory"))
      case Some(r) =>
        val p = root.resolve(r).normalize()
        if p.startsWith(root) then Right(p)
        else Left(StorageError.InvalidArgument("the key is outside the local run directory"))

  def putIfAbsent(
      ref: ObjectRef,
      bytes: Array[Byte],
      contentType: String,
      userMetadata: Map[String, String]
  ): Either[StorageError, PutOutcome] =
    Left(StorageError.InvalidArgument("the local run store is read-only"))

  private def regular(p: Path): Boolean =
    Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)

  private def headOf(ref: ObjectRef, p: Path): ObjectHead =
    val size = Files.size(p)
    val hash = if size <= MaxHashBytes then ObjectHash.of(Files.readAllBytes(p)) else ""
    ObjectHead(ref, size, hash, "application/octet-stream", Map.empty)

  def head(ref: ObjectRef): Either[StorageError, Option[ObjectHead]] =
    file(ref).flatMap { p =>
      try Right(Option.when(regular(p))(headOf(ref, p)))
      catch case NonFatal(_) => Left(StorageError.Transient("local run read"))
    }

  def get(ref: ObjectRef, maxBytes: Long): Either[StorageError, Option[StoredObject]] =
    file(ref).flatMap { p =>
      try
        if !regular(p) then Right(None)
        else
          val size = Files.size(p)
          val bound = math.min(maxBytes, limits.maxObjectBytes)
          if size > bound then Left(StorageError.TooLarge("local run object", size, bound))
          else Right(Some(StoredObject(headOf(ref, p), Files.readAllBytes(p))))
      catch case NonFatal(_) => Left(StorageError.Transient("local run read"))
    }

  def list(
      bucketName: String,
      keyPrefix: String,
      continuation: Option[String],
      pageSize: Int
  ): Either[StorageError, ListPage] =
    if bucketName != bucket then Left(StorageError.InvalidArgument("unknown local bucket"))
    else if pageSize < 1 || pageSize > limits.maxListPageSize then
      Left(StorageError.InvalidArgument("page size is outside the listing limit"))
    else
      try
        val base = if prefix.isEmpty then "" else prefix + "/"
        val stream = Files.walk(root)
        val all =
          try
            stream
              .iterator()
              .asScala
              .filter(regular)
              .take(MaxListed + 1)
              .map(p => base + root.relativize(p).toString.replace("\\", "/"))
              .filter(_.startsWith(keyPrefix))
              .toVector
              .sorted
          finally stream.close()
        if all.size > MaxListed then
          Left(StorageError.TooLarge("local listing", all.size.toLong, MaxListed.toLong))
        else
          val after = continuation.fold(all)(t => all.filter(_ > t))
          val page = after.take(pageSize)
          val next = Option.when(after.size > page.size)(page.last)
          Right(ListPage(
            page.map(k =>
              ObjectListing(ObjectRef(bucket, k), Files.size(root.resolve(k.stripPrefix(base))))
            ),
            next
          ))
      catch case NonFatal(_) => Left(StorageError.Transient("local run read"))
