package scholarchain.storage.tables

import java.io.ByteArrayOutputStream
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}

import scholarchain.storage.StorageError
import scholarchain.storage.manifest.ManifestTable
import scholarchain.storage.neptune.GraphRowSource
import scholarchain.storage.s3.{
  KeySegments,
  ObjectListing,
  ObjectStore,
  ObjectStoreOps,
  ObjectStoreRules,
  S3Location
}

/** Bounds of one table read. They are structural constants, not configuration (a configuration key
  * would be a human decision; the backlog item is `storage.table_read_*` keys from core).
  *
  * @param maxRows
  *   the most rows one table may hold (the manifest's `rowCount` over this is refused before any
  *   object is read)
  * @param maxTableBytes
  *   the most stored (compressed) bytes of all part files of one table
  * @param maxObjects
  *   the most objects under one table path, markers included
  * @param maxObjectBytes
  *   the most bytes of one part file; the store's own `limits.maxObjectBytes` applies as well
  * @param maxUncompressedObjectBytes
  *   the most uncompressed column-chunk bytes one part file may declare in its footer
  */
final case class ParquetBounds(
    maxRows: Long,
    maxTableBytes: Long,
    maxObjects: Int,
    maxObjectBytes: Long,
    maxUncompressedObjectBytes: Long
)

object ParquetBounds:
  val Default: ParquetBounds = ParquetBounds(
    maxRows = 2_000_000L,
    maxTableBytes = 256L * 1024 * 1024,
    maxObjects = 10_000,
    maxObjectBytes = 64L * 1024 * 1024,
    maxUncompressedObjectBytes = 512L * 1024 * 1024
  )

  /** Bounds for a streamed read ([[ParquetGraphRowSource.foreachChunk]]): the table is never held,
    * so the table-level limits are far higher; the per-file limits are unchanged because one part
    * file is still decoded whole.
    */
  val Streaming: ParquetBounds = ParquetBounds(
    maxRows = 20_000_000L,
    maxTableBytes = 4L * 1024 * 1024 * 1024,
    maxObjects = 10_000,
    maxObjectBytes = 64L * 1024 * 1024,
    maxUncompressedObjectBytes = 512L * 1024 * 1024
  )

/** The production [[GraphRowSource]]: reads the Spark Parquet tables of a run through the ordinary
  * S3 object port (never a Hadoop file system or `s3a`).
  *
  * Layout accepted below `<root>/<table.path>/`:
  *   - part files `part-*.parquet` (Spark's `part-00000-<uuid>-c000.snappy.parquet`), directly
  *     there for an unpartitioned table, or below `<column>=<value>/` directories (one level per
  *     entry of `table.partitionColumns`, in that order) for a partitioned one;
  *   - ignored: `_SUCCESS` and `_RUN_SUCCESS` at the table root, and any `.crc` file;
  *   - anything else under the path is a refusal (fixed text).
  *
  * A partition column is added to every row of its files, last, as a JSON string restored from the
  * directory name (percent-decoded; the value must be non-empty, valid UTF-8 and not Hive's null
  * placeholder). A file that also holds a column of that name is refused.
  *
  * The rows are exactly the files' rows, in key order: no column is added (except partition
  * columns), renamed or dropped. Each file is read whole into memory, decoded by
  * [[ParquetRowDecoder]] and dropped; the rows of the table are held together (bounded by
  * [[ParquetBounds]]). After the last file the row count must equal `table.rowCount`. Every refusal
  * is a fixed text that names the table and never a data value; a store fault passes through
  * unchanged, so a throttled or timed-out read is `Transient` and the caller's bounded retry
  * applies.
  */
final class ParquetGraphRowSource(
    store: ObjectStore,
    bounds: ParquetBounds = ParquetBounds.Default,
    streamBounds: ParquetBounds = ParquetBounds.Streaming
) extends GraphRowSource:

  import ParquetGraphRowSource.*

  /** Streams the table one part file at a time (the memory held is one part file and its rows, not
    * the table). The same checks as [[rows]] apply, with the larger `streamBounds`: row count and
    * stored bytes of the whole table are bounded, and the rows delivered must equal the manifest's
    * `rowCount` once the last file is read. A part file is one chunk. `f` runs once per file and
    * stops the read with `Left`.
    */
  override def foreachChunk(root: S3Location, table: ManifestTable)(
      f: Vector[ujson.Obj] => Either[StorageError, Unit]
  ): Either[StorageError, Long] =
    val what = s"table ${ObjectStoreRules.show(table.name)}"
    for
      _ <- KeySegments.relative(table.path)
      _ <- Either.cond(
        table.partitionColumns.forall(c => PartitionName.matches(c)) &&
          table.partitionColumns.distinct.size == table.partitionColumns.size,
        (),
        StorageError.Invalid(what, Vector("the manifest names a malformed partition column"))
      )
      _ <- Either.cond(
        table.rowCount <= streamBounds.maxRows,
        (),
        StorageError.TooLarge(s"rows of $what", table.rowCount, streamBounds.maxRows)
      )
      base = if root.prefix.isEmpty then table.path else s"${root.prefix}/${table.path}"
      listed <- ObjectStoreOps.listAll(store, root.bucket, base + "/", streamBounds.maxObjects)
      parts <- classify(what, base + "/", listed, table.partitionColumns)
      total = parts.map(_.listing.sizeBytes).sum
      _ <- Either.cond(
        total <= streamBounds.maxTableBytes,
        (),
        StorageError.TooLarge(s"stored bytes of $what", total, streamBounds.maxTableBytes)
      )
      count <- streamParts(what, table, parts, f)
      _ <- Either.cond(
        count == table.rowCount,
        (),
        StorageError.Invalid(
          what,
          Vector("the part files do not hold the number of rows the manifest declares")
        )
      )
    yield count

  private def streamParts(
      what: String,
      table: ManifestTable,
      parts: Vector[Part],
      f: Vector[ujson.Obj] => Either[StorageError, Unit]
  ): Either[StorageError, Long] =
    val maxBytes = math.min(streamBounds.maxObjectBytes, store.limits.maxObjectBytes)
    var count = 0L
    var firstSchema: Option[org.apache.parquet.schema.MessageType] = None
    var failure: Option[StorageError] = None
    val it = parts.iterator
    while failure.isEmpty && it.hasNext do
      val part = it.next()
      store.get(part.listing.ref, maxBytes) match
        case Left(e) => failure = Some(e)
        case Right(None) => failure = Some(StorageError.NotFound(part.listing.ref.uri))
        case Right(Some(obj)) =>
          ParquetRowDecoder.decode(
            what,
            obj.bytes,
            table.rowCount - count,
            streamBounds.maxUncompressedObjectBytes
          ) match
            case Left(e) => failure = Some(e)
            case Right(d) =>
              if firstSchema.exists(_ != d.schema) then
                failure = Some(
                  StorageError.Invalid(what, Vector("the part files do not share one schema"))
                )
              else if part.partitions.exists((c, _) => d.columns.contains(c)) then
                failure = Some(
                  StorageError.Invalid(
                    what,
                    Vector("a part file also holds a column named like a partition column")
                  )
                )
              else
                firstSchema = Some(d.schema)
                d.rows.foreach(r => part.partitions.foreach((c, v) => r.value(c) = ujson.Str(v)))
                count += d.rows.size
                f(d.rows) match
                  case Left(e) => failure = Some(e)
                  case Right(_) => ()
    failure.toLeft(count)

  def rows(root: S3Location, table: ManifestTable): Either[StorageError, Vector[ujson.Obj]] =
    val what = s"table ${ObjectStoreRules.show(table.name)}"
    def invalid(text: String): Either[StorageError, Nothing] =
      Left(StorageError.Invalid(what, Vector(text)))
    for
      _ <- KeySegments.relative(table.path)
      _ <- Either.cond(
        table.partitionColumns.forall(c => PartitionName.matches(c)) &&
          table.partitionColumns.distinct.size == table.partitionColumns.size,
        (),
        StorageError.Invalid(what, Vector("the manifest names a malformed partition column"))
      )
      _ <- Either.cond(
        table.rowCount <= bounds.maxRows,
        (),
        StorageError.TooLarge(s"rows of $what", table.rowCount, bounds.maxRows)
      )
      base = if root.prefix.isEmpty then table.path else s"${root.prefix}/${table.path}"
      listed <- ObjectStoreOps.listAll(store, root.bucket, base + "/", bounds.maxObjects)
      parts <- classify(what, base + "/", listed, table.partitionColumns)
      total = parts.map(_.listing.sizeBytes).sum
      _ <- Either.cond(
        total <= bounds.maxTableBytes,
        (),
        StorageError.TooLarge(s"stored bytes of $what", total, bounds.maxTableBytes)
      )
      rows <- readAll(what, table, parts)
      _ <-
        if rows.size.toLong == table.rowCount then Right(())
        else invalid("the part files do not hold the number of rows the manifest declares")
    yield rows

  private def classify(
      what: String,
      prefix: String,
      listed: Vector[ObjectListing],
      partitions: Vector[String]
  ): Either[StorageError, Vector[Part]] =
    val unexpected: Option[StorageError] = Some(
      StorageError.Invalid(what, Vector("an unexpected object is stored under the table path"))
    )
    val acc = Vector.newBuilder[Part]
    var failure: Option[StorageError] = None
    listed.foreach { l =>
      if failure.isEmpty then
        val rel = l.ref.key.stripPrefix(prefix)
        val segs = rel.split("/", -1).toVector
        val file = segs.last
        val dirs = segs.init
        if file.endsWith(".crc") && !file.isEmpty then ()
        else if dirs.isEmpty && IgnoredMarkers.contains(file) then ()
        else if PartFile.matches(file) then
          if dirs.size != partitions.size then
            failure = Some(
              StorageError.Invalid(
                what,
                Vector("a part file is not at the partition depth the manifest declares")
              )
            )
          else
            val values = dirs.zip(partitions).map { (dir, column) =>
              val expected = column + "="
              if !dir.startsWith(expected) then None
              else decodeValue(dir.substring(expected.length))
            }
            if values.exists(_.isEmpty) then
              failure = Some(
                StorageError.Invalid(
                  what,
                  Vector("a partition directory does not match the manifest's partition columns")
                )
              )
            else acc += Part(l, partitions.zip(values.flatten))
        else failure = unexpected
    }
    failure.toLeft(acc.result())

  private def readAll(
      what: String,
      table: ManifestTable,
      parts: Vector[Part]
  ): Either[StorageError, Vector[ujson.Obj]] =
    val maxBytes = math.min(bounds.maxObjectBytes, store.limits.maxObjectBytes)
    val out = Vector.newBuilder[ujson.Obj]
    var count = 0L
    var firstSchema: Option[org.apache.parquet.schema.MessageType] = None
    var failure: Option[StorageError] = None
    val it = parts.iterator
    while failure.isEmpty && it.hasNext do
      val part = it.next()
      store.get(part.listing.ref, maxBytes) match
        case Left(e) => failure = Some(e)
        case Right(None) => failure = Some(StorageError.NotFound(part.listing.ref.uri))
        case Right(Some(obj)) =>
          ParquetRowDecoder.decode(
            what,
            obj.bytes,
            table.rowCount - count,
            bounds.maxUncompressedObjectBytes
          ) match
            case Left(e) => failure = Some(e)
            case Right(d) =>
              if firstSchema.exists(_ != d.schema) then
                failure = Some(
                  StorageError.Invalid(what, Vector("the part files do not share one schema"))
                )
              else if part.partitions.exists((c, _) => d.columns.contains(c)) then
                failure = Some(
                  StorageError.Invalid(
                    what,
                    Vector("a part file also holds a column named like a partition column")
                  )
                )
              else
                firstSchema = Some(d.schema)
                d.rows.foreach { r =>
                  part.partitions.foreach((c, v) => r.value(c) = ujson.Str(v))
                  out += r
                }
                count += d.rows.size
    failure.toLeft(out.result())

object ParquetGraphRowSource:
  private val PartFile = "^part-[^/]+\\.parquet$".r
  private val PartitionName = "^[A-Za-z0-9_]+$".r
  private val IgnoredMarkers = Set("_SUCCESS", "_RUN_SUCCESS")

  /** Hive's placeholder for a null partition value. */
  private val NullPartition = "__HIVE_DEFAULT_PARTITION__"

  private final case class Part(listing: ObjectListing, partitions: Vector[(String, String)])

  /** Percent-decodes a partition directory value (Spark escapes special characters as `%XX`; a `+`
    * is a plain plus). `None` for an empty value, Hive's null placeholder, a malformed escape,
    * bytes that are not UTF-8 or a control character.
    */
  private[tables] def decodeValue(raw: String): Option[String] =
    val bytes = new ByteArrayOutputStream
    var i = 0
    var ok = raw.nonEmpty && raw != NullPartition
    while ok && i < raw.length do
      val c = raw.charAt(i)
      if c == '%' then
        if i + 2 < raw.length && isHex(raw.charAt(i + 1)) && isHex(raw.charAt(i + 2)) then
          bytes.write(Integer.parseInt(raw.substring(i + 1, i + 3), 16))
          i += 3
        else ok = false
      else
        val s = raw.codePointAt(i)
        bytes.write(new String(Character.toChars(s)).getBytes(StandardCharsets.UTF_8))
        i += Character.charCount(s)
    if !ok then None
    else
      try
        val text = StandardCharsets.UTF_8.newDecoder
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray))
          .toString
        if text.isEmpty || text.exists(ch => ch < ' ' || ch == 0x7f) then None else Some(text)
      catch case _: CharacterCodingException => None

  private def isHex(c: Char): Boolean =
    (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
