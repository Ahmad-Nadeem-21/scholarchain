package scholarchain.storage.tables

import java.io.ByteArrayOutputStream

import org.apache.parquet.example.data.Group
import org.apache.parquet.example.data.simple.SimpleGroupFactory
import org.apache.parquet.hadoop.example.ExampleParquetWriter
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.apache.parquet.io.{OutputFile, PositionOutputStream}
import org.apache.parquet.schema.{MessageType, MessageTypeParser}

import scholarchain.storage.manifest.ManifestTable
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectRef, S3Location}

/** Test helpers: Parquet files written with parquet-mr's own writer into memory (no file system),
  * and a ujson-to-Parquet writer that infers a schema from the rows.
  */
object ParquetTestKit:

  private final class MemoryOutput(sink: ByteArrayOutputStream) extends OutputFile:
    private def stream: PositionOutputStream = new PositionOutputStream:
      private var pos = 0L
      def getPos(): Long = pos
      def write(b: Int): Unit =
        sink.write(b)
        pos += 1
      override def write(b: Array[Byte], off: Int, len: Int): Unit =
        sink.write(b, off, len)
        pos += len
    def create(blockSizeHint: Long): PositionOutputStream = stream
    def createOrOverwrite(blockSizeHint: Long): PositionOutputStream = stream
    def supportsBlockSize(): Boolean = false
    def defaultBlockSize(): Long = 0L

  /** One Parquet file for `schemaText` holding the groups `fill` builds. */
  def write(
      schemaText: String,
      codec: CompressionCodecName = CompressionCodecName.SNAPPY
  )(fill: SimpleGroupFactory => Seq[Group]): Array[Byte] =
    val schema: MessageType = MessageTypeParser.parseMessageType(schemaText)
    val sink = new ByteArrayOutputStream
    val writer = ExampleParquetWriter.builder(new MemoryOutput(sink))
      .withType(schema)
      .withCompressionCodec(codec)
      .build()
    try fill(new SimpleGroupFactory(schema)).foreach(writer.write)
    finally writer.close()
    sink.toByteArray

  // ------------------------------------------------------------ schema inferred from ujson rows

  private sealed trait T
  private case object TStr extends T
  private case object TBool extends T
  private case object TLong extends T
  private case object TDouble extends T
  private final case class TList(element: T) extends T
  private final case class TStruct(fields: Vector[(String, T)]) extends T

  private def infer(values: Seq[ujson.Value]): T =
    val present = values.filter(_ != ujson.Null)
    present.headOption match
      case None => TStr
      case Some(_: ujson.Str) => TStr
      case Some(_: ujson.Bool) => TBool
      case Some(_: ujson.Num) =>
        if present.forall(v => v.num.isWhole) then TLong else TDouble
      case Some(_: ujson.Arr) => TList(infer(present.flatMap(_.arr)))
      case Some(_: ujson.Obj) =>
        val keys = present.flatMap(_.obj.keys).distinct.toVector
        TStruct(keys.map(k => k -> infer(present.map(_.obj.getOrElse(k, ujson.Null)))))
      case Some(other) => throw new IllegalArgumentException(s"unsupported $other")

  private def render(name: String, t: T): String = t match
    case TStr => s"optional binary $name (STRING);"
    case TBool => s"optional boolean $name;"
    case TLong => s"optional int64 $name;"
    case TDouble => s"optional double $name;"
    case TStruct(fs) =>
      s"optional group $name { ${fs.map((k, ft) => render(k, ft)).mkString(" ")} }"
    case TList(e) =>
      s"optional group $name (LIST) { repeated group list { ${render("element", e)} } }"

  private def fill(g: Group, name: String, t: T, v: ujson.Value): Unit =
    if v != ujson.Null then
      t match
        case TStr => g.append(name, v.str)
        case TBool => g.append(name, v.bool)
        case TLong => g.append(name, v.num.toLong)
        case TDouble => g.append(name, v.num)
        case TStruct(fs) =>
          val sub = g.addGroup(name)
          fs.foreach((k, ft) => fill(sub, k, ft, v.obj.getOrElse(k, ujson.Null)))
        case TList(e) =>
          val l = g.addGroup(name)
          v.arr.foreach(x => fill(l.addGroup("list"), "element", e, x))

  /** A SNAPPY Parquet file holding `rows`; the schema is inferred from them (whole numbers become
    * INT64, others DOUBLE, an always-null column a string). Needs at least one row.
    */
  def fromJson(rows: Vector[ujson.Obj]): Array[Byte] =
    val keys = rows.flatMap(_.value.keys).distinct
    val types = keys.map(k => k -> infer(rows.map(_.value.getOrElse(k, ujson.Null))))
    val text = s"message spark_schema { ${types.map((k, t) => render(k, t)).mkString(" ")} }"
    write(text) { f =>
      rows.map { r =>
        val g = f.newGroup()
        types.foreach((k, t) => fill(g, k, t, r.value.getOrElse(k, ujson.Null)))
        g
      }
    }

  /** Stores every non-empty table below the run's output root as one Spark-named part file plus a
    * `_SUCCESS` marker, the way Spark lays it out.
    */
  def upload(
      store: InMemoryObjectStore,
      root: S3Location,
      tables: Map[String, Vector[ujson.Obj]]
  ): Unit =
    tables.foreach { (path, rows) =>
      if rows.nonEmpty then
        put(store, root, s"$path/part-00000-test-c000.snappy.parquet", fromJson(rows))
        put(store, root, s"$path/_SUCCESS", Array.emptyByteArray)
    }

  def put(store: InMemoryObjectStore, root: S3Location, rel: String, bytes: Array[Byte]): Unit =
    store.putIfAbsent(
      ObjectRef(root.bucket, s"${root.prefix}/$rel"),
      bytes,
      "application/octet-stream",
      Map.empty
    ).fold(e => throw new AssertionError(e.message), identity)
    ()

  def table(
      path: String,
      rows: Long,
      partitions: Vector[String] = Vector.empty
  ): ManifestTable =
    ManifestTable(path, path, rows, partitions, "spark-table-v1", "node", None, None, None, None)
