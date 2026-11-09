package scholarchain.storage.neptune

import scala.collection.mutable.ArrayBuffer

import scholarchain.storage.StorageError
import scholarchain.storage.manifest.ManifestTable
import scholarchain.storage.s3.S3Location

/** Reads the rows of one Spark table as JSON objects (column name to value; a Parquet null is JSON
  * null; a struct is an object; an array is an array). This is the read side the loader needs from
  * Spark's Parquet tables.
  *
  * The production adapter is [[scholarchain.storage.tables.ParquetGraphRowSource]] (Spark's snappy
  * Parquet tables, read through the S3 object port). Contract tests use the in-memory
  * implementation below. An adapter must return every row of the table, in any order, with every
  * column present, and must not add or rename columns (a partition column restored from its
  * directory name is the one allowed addition: Spark does not store it in the files).
  */
trait GraphRowSource:
  def rows(root: S3Location, table: ManifestTable): Either[StorageError, Vector[ujson.Obj]]

/** Rows held in memory, keyed by table name. Records what was read. */
final class InMemoryGraphRowSource(tables: Map[String, Vector[ujson.Obj]]) extends GraphRowSource:
  val reads: ArrayBuffer[String] = ArrayBuffer.empty

  def rows(root: S3Location, table: ManifestTable): Either[StorageError, Vector[ujson.Obj]] =
    reads += table.name
    tables.get(table.name).toRight(StorageError.NotFound(s"${root.uri}/${table.path}"))

  /** The same source with one table replaced (a test edits one table and keeps the rest). */
  def withTable(name: String, rows: Vector[ujson.Obj]): InMemoryGraphRowSource =
    new InMemoryGraphRowSource(tables.updated(name, rows))

  /** The same source with one table removed. */
  def without(name: String): InMemoryGraphRowSource =
    new InMemoryGraphRowSource(tables - name)

  def rowsOf(name: String): Vector[ujson.Obj] = tables.getOrElse(name, Vector.empty)
