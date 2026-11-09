package scholarchain.storage.tables

import java.io.{ByteArrayInputStream, IOException}
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}

import scala.collection.mutable
import scala.util.control.NonFatal

import org.apache.parquet.ParquetReadOptions
import org.apache.parquet.conf.PlainParquetConfiguration
import org.apache.parquet.example.data.Group
import org.apache.parquet.example.data.simple.convert.GroupRecordConverter
import org.apache.parquet.hadoop.ParquetFileReader
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.apache.parquet.io.{ColumnIOFactory, DelegatingSeekableInputStream, InputFile}
import org.apache.parquet.io.SeekableInputStream
import org.apache.parquet.schema.{LogicalTypeAnnotation, MessageType, PrimitiveType, Type}
import org.apache.parquet.schema.LogicalTypeAnnotation.{
  IntLogicalTypeAnnotation,
  ListLogicalTypeAnnotation,
  MapKeyValueTypeAnnotation,
  MapLogicalTypeAnnotation,
  StringLogicalTypeAnnotation
}
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName
import org.apache.parquet.schema.Type.Repetition

import scholarchain.storage.StorageError

/** The rows of one Parquet part file, as JSON objects (the decoding half of
  * [[ParquetGraphRowSource]]).
  *
  * The whole file is parsed from memory through an in-memory `InputFile`: nothing here opens a
  * local file or a Hadoop file system, and the Parquet configuration is the plain one
  * (`PlainParquetConfiguration`), not a Hadoop `Configuration` read from disk. Rows are
  * materialized through parquet-mr's `GroupRecordConverter` and then walked against the file
  * schema.
  *
  * Value mapping (every schema column is present in every row):
  *   - BINARY with the string annotation becomes a JSON string (strict UTF-8, malformed bytes are a
  *     refusal), INT32 and INT64 a JSON number, FLOAT and DOUBLE a JSON number, BOOLEAN a JSON
  *     boolean. A JSON number is a double, so an INT64 beyond 2^53 in magnitude is refused rather
  *     than rounded. A FLOAT keeps its shortest decimal form (`0.1f` becomes `0.1`).
  *   - an absent optional field is JSON null; a struct is an object; LIST (the standard 3-level
  *     form and the legacy 2-level forms) is an array; a MAP with string keys is an object (a
  *     duplicate key is a refusal).
  *   - INT96, decimals, timestamps, dates, narrower integers, BINARY without the string annotation,
  *     fixed-length binary, a non-string map key and a repeated field outside LIST or MAP are
  *     refused.
  *
  * Only SNAPPY and UNCOMPRESSED column chunks are accepted. A refusal names a fixed condition and
  * never a data value. snappy-java, which parquet-mr uses for SNAPPY, extracts its native library
  * to `java.io.tmpdir` the first time it is used; this object sets no system property.
  */
object ParquetRowDecoder:

  /** The codecs a part file may use. Spark writes SNAPPY; the other codecs would need further
    * native or pure-Java libraries and are refused.
    */
  val AcceptedCodecs: Set[CompressionCodecName] =
    Set(CompressionCodecName.SNAPPY, CompressionCodecName.UNCOMPRESSED)

  /** The widest whole number a JSON number (a double) holds exactly. */
  val MaxExactLong: Long = 1L << 53

  /** The columns (in file order, top level only) and the rows of one decoded file. */
  final case class Decoded(columns: Vector[String], schema: MessageType, rows: Vector[ujson.Obj])

  private final class Refuse(val text: String)
      extends RuntimeException(text, null, false, false)

  private def refuse(text: String): Nothing = throw new Refuse(text)

  /** Decodes `bytes`.
    *
    * @param what
    *   how the table is named in a refusal (already safe to print)
    * @param maxRows
    *   the most rows this file may hold; a file with more is refused before any row is built
    * @param maxUncompressedBytes
    *   the most uncompressed column-chunk bytes (from the footer) this file may declare
    */
  def decode(
      what: String,
      bytes: Array[Byte],
      maxRows: Long,
      maxUncompressedBytes: Long
  ): Either[StorageError, Decoded] =
    try Right(decodeUnchecked(bytes, maxRows, maxUncompressedBytes))
    catch
      case r: Refuse => Left(StorageError.Invalid(what, Vector(r.text)))
      case NonFatal(_) =>
        Left(StorageError.Invalid(what, Vector("a part file is not a readable Parquet file")))

  private def decodeUnchecked(
      bytes: Array[Byte],
      maxRows: Long,
      maxUncompressedBytes: Long
  ): Decoded =
    val options = ParquetReadOptions.builder(new PlainParquetConfiguration()).build()
    val reader = ParquetFileReader.open(new BytesInputFile(bytes), options)
    try
      val footer = reader.getFooter
      val schema = footer.getFileMetaData.getSchema
      val blocks = reader.getRowGroups
      var uncompressed = 0L
      blocks.forEach { b =>
        b.getColumns.forEach { c =>
          if !AcceptedCodecs.contains(c.getCodec) then
            refuse("a part file uses a compression codec other than SNAPPY or UNCOMPRESSED")
          uncompressed += math.max(0L, c.getTotalUncompressedSize)
        }
      }
      if uncompressed > maxUncompressedBytes then
        refuse("a part file declares more uncompressed data than the bound allows")
      if reader.getRecordCount > maxRows then
        refuse("the part files hold more rows than the manifest's rowCount")
      val columns = Vector.tabulate(schema.getFieldCount)(i => schema.getType(i).getName)
      if columns.distinct.size != columns.size then refuse("a part file repeats a column name")
      val readers = Vector.tabulate(schema.getFieldCount)(i => field(schema.getType(i)))
      val columnIO = new ColumnIOFactory(footer.getFileMetaData.getCreatedBy).getColumnIO(schema)
      val out = Vector.newBuilder[ujson.Obj]
      var pages = reader.readNextRowGroup()
      while pages != null do
        val converter = new GroupRecordConverter(schema)
        val recordReader = columnIO.getRecordReader(pages, converter)
        var i = 0L
        val n = pages.getRowCount
        while i < n do
          val g = recordReader.read()
          val o = ujson.Obj()
          var c = 0
          while c < readers.size do
            o.value(columns(c)) = readers(c).value(g, c)
            c += 1
          out += o
          i += 1
        pages = reader.readNextRowGroup()
      Decoded(columns, schema, out.result())
    finally reader.close()

  // ------------------------------------------------------------------------------ schema walk

  /** Reads occurrence `i` of field `fi` of a parent group. */
  private type Node = (Group, Int, Int) => ujson.Value

  /** The optional-aware value of field `fi` of `parent`: JSON null when it is absent. */
  private final class Field(node: Node):
    def value(parent: Group, fi: Int): ujson.Value =
      if parent.getFieldRepetitionCount(fi) == 0 then ujson.Null else node(parent, fi, 0)

  private def field(t: Type): Field =
    if t.getRepetition == Repetition.REPEATED then
      refuse("a part file has a repeated field outside a LIST or MAP")
    Field(node(t))

  private def utf8(g: Group, fi: Int, i: Int): String =
    val buf = g.getBinary(fi, i).toByteBuffer
    try
      StandardCharsets.UTF_8.newDecoder
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(buf)
        .toString
    catch case _: CharacterCodingException => refuse("a string value is not valid UTF-8")

  private val unsupported = "a part file has a column of an unsupported Parquet type"

  private def node(t: Type): Node =
    if t.isPrimitive then primitive(t.asPrimitiveType)
    else
      t.getLogicalTypeAnnotation match
        case null => struct(t.asGroupType)
        case _: ListLogicalTypeAnnotation => list(t.asGroupType)
        case _: MapLogicalTypeAnnotation | _: MapKeyValueTypeAnnotation => map(t.asGroupType)
        case _ => refuse(unsupported)

  private def primitive(p: PrimitiveType): Node =
    val annotation = p.getLogicalTypeAnnotation
    p.getPrimitiveTypeName match
      case PrimitiveTypeName.BINARY =>
        annotation match
          case _: StringLogicalTypeAnnotation =>
            (g: Group, fi: Int, i: Int) => ujson.Str(utf8(g, fi, i))
          case _ => refuse(unsupported)
      case PrimitiveTypeName.INT32 =>
        if annotation == null || isInt(annotation, 32) then
          (g: Group, fi: Int, i: Int) => ujson.Num(g.getInteger(fi, i).toDouble)
        else refuse(unsupported)
      case PrimitiveTypeName.INT64 =>
        if annotation == null || isInt(annotation, 64) then
          (g: Group, fi: Int, i: Int) =>
            val v = g.getLong(fi, i)
            if v > MaxExactLong || v < -MaxExactLong then
              refuse("a whole number is beyond 2^53 and cannot be held exactly")
            ujson.Num(v.toDouble)
        else refuse(unsupported)
      case PrimitiveTypeName.FLOAT if annotation == null =>
        (g: Group, fi: Int, i: Int) =>
          ujson.Num(java.lang.Float.toString(g.getFloat(fi, i)).toDouble)
      case PrimitiveTypeName.DOUBLE if annotation == null =>
        (g: Group, fi: Int, i: Int) => ujson.Num(g.getDouble(fi, i))
      case PrimitiveTypeName.BOOLEAN if annotation == null =>
        (g: Group, fi: Int, i: Int) => ujson.Bool(g.getBoolean(fi, i))
      case _ => refuse(unsupported)

  private def isInt(a: LogicalTypeAnnotation, width: Int): Boolean = a match
    case i: IntLogicalTypeAnnotation => i.isSigned && i.getBitWidth == width
    case _ => false

  private def struct(g: org.apache.parquet.schema.GroupType): Node =
    val names = Vector.tabulate(g.getFieldCount)(i => g.getType(i).getName)
    if names.distinct.size != names.size then refuse("a part file repeats a field name in a struct")
    val fields = Vector.tabulate(g.getFieldCount)(i => field(g.getType(i)))
    (parent: Group, fi: Int, i: Int) =>
      val inner = parent.getGroup(fi, i)
      val o = ujson.Obj()
      var c = 0
      while c < fields.size do
        o.value(names(c)) = fields(c).value(inner, c)
        c += 1
      o

  /** LIST, by the Parquet backward-compatibility rules: the list group has one repeated field `r`.
    * A primitive `r` is the element (2-level); a group `r` with more than one field, or with one
    * field named `array` or `<list>_tuple`, is the element itself (legacy 2-level); otherwise `r`
    * is the wrapper of the standard 3-level form and its one field is the element.
    */
  private def list(g: org.apache.parquet.schema.GroupType): Node =
    if g.getFieldCount != 1 || g.getType(0).getRepetition != Repetition.REPEATED then
      refuse(unsupported)
    val r = g.getType(0)
    val twoLevel =
      r.isPrimitive || {
        val rg = r.asGroupType
        rg.getFieldCount != 1 || rg.getName == "array" || rg.getName == g.getName + "_tuple"
      }
    if twoLevel then
      val element = node(r)
      (parent: Group, fi: Int, i: Int) =>
        val lg = parent.getGroup(fi, i)
        val n = lg.getFieldRepetitionCount(0)
        val a = ujson.Arr()
        var j = 0
        while j < n do
          a.value += element(lg, 0, j)
          j += 1
        a
    else
      val wrapper = r.asGroupType
      val inner = wrapper.getType(0)
      val element = field(inner)
      (parent: Group, fi: Int, i: Int) =>
        val lg = parent.getGroup(fi, i)
        val n = lg.getFieldRepetitionCount(0)
        val a = ujson.Arr()
        var j = 0
        while j < n do
          a.value += element.value(lg.getGroup(0, j), 0)
          j += 1
        a

  private def map(g: org.apache.parquet.schema.GroupType): Node =
    if g.getFieldCount != 1 || g.getType(0).getRepetition != Repetition.REPEATED ||
      g.getType(0).isPrimitive
    then refuse(unsupported)
    val kv = g.getType(0).asGroupType
    if kv.getFieldCount != 2 then refuse(unsupported)
    val key = kv.getType(0)
    if !key.isPrimitive || key.getRepetition != Repetition.REQUIRED ||
      key.asPrimitiveType.getPrimitiveTypeName != PrimitiveTypeName.BINARY ||
      !key.getLogicalTypeAnnotation.isInstanceOf[StringLogicalTypeAnnotation]
    then refuse("a part file has a map whose keys are not strings")
    val value = field(kv.getType(1))
    (parent: Group, fi: Int, i: Int) =>
      val mg = parent.getGroup(fi, i)
      val n = mg.getFieldRepetitionCount(0)
      val o = ujson.Obj()
      val seen = mutable.HashSet.empty[String]
      var j = 0
      while j < n do
        val entry = mg.getGroup(0, j)
        val k = utf8(entry, 0, 0)
        if !seen.add(k) then refuse("a part file has a map with a duplicate key")
        o.value(k) = value.value(entry, 1)
        j += 1
      o

  // ------------------------------------------------------------------------- in-memory input

  private final class Positioned(bytes: Array[Byte]) extends ByteArrayInputStream(bytes):
    def position: Int = pos
    def moveTo(p: Int): Unit = pos = p

  private final class BytesStream private (in: Positioned, length: Int)
      extends DelegatingSeekableInputStream(in):
    def getPos(): Long = in.position.toLong
    def seek(newPos: Long): Unit =
      if newPos < 0 || newPos > length then throw new IOException("seek out of range")
      in.moveTo(newPos.toInt)

  private object BytesStream:
    def apply(bytes: Array[Byte]): SeekableInputStream =
      new BytesStream(new Positioned(bytes), bytes.length)

  private final class BytesInputFile(bytes: Array[Byte]) extends InputFile:
    def getLength(): Long = bytes.length.toLong
    def newStream(): SeekableInputStream = BytesStream(bytes)
