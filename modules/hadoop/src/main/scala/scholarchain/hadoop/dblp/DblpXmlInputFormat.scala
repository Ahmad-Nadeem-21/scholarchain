package scholarchain.hadoop.dblp

import java.io.InputStream

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.apache.hadoop.io.{LongWritable, Text}
import org.apache.hadoop.io.compress.CompressionCodecFactory
import org.apache.hadoop.mapreduce.{InputSplit, JobContext, RecordReader, TaskAttemptContext}
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, FileSplit}

import scholarchain.hadoop.common.{CommonSettings, SettingKeys, SettingsReader}

/** Settings of the DBLP reader. */
final case class DblpReaderSettings(
    recordElements: Set[String],
    maxRecordBytes: Int,
    maxPrologueBytes: Int
)

object DblpReaderSettings:
  def read(conf: Configuration): Either[Vector[String], DblpReaderSettings] =
    val r = SettingsReader(conf)
    val elements = r.list(SettingKeys.DblpRecordElements)
    elements.zipWithIndex.foreach((e, i) =>
      r.check(
        e.matches("[A-Za-z]+"),
        s"${SettingKeys.DblpRecordElements}: element at position $i must be letters only"
      )
    )
    val max = r.posInt(SettingKeys.DblpMaxRecordBytes)
    val prologue = r.posInt(SettingKeys.DblpMaxPrologueBytes)
    r.result(DblpReaderSettings(elements.toSet, max, prologue))

/** Input format for DBLP XML. Key: byte offset of the record's `<` in the (decompressed) file.
  * Value: the raw record bytes as UTF-8 text, from the start tag through the end tag (or as far as
  * the record could be read; see DblpRecordScanner).
  *
  * Uncompressed files are split by the standard FileInputFormat rules. Each split's reader lexes
  * the file from byte 0 (DblpRecordScanner.forSplit), so a split that begins inside a comment or
  * CDATA section is read correctly, and returns only the records whose `<` lies in its byte range.
  * Compressed files (for example `.xml.gz`) are not splittable and are read whole by one mapper.
  *
  * After the split's last record, a split that owns unterminated top-level markup returns it as one
  * more value (bytes starting `<!` or `<?`), which the mapper rejects with UNTERMINATED_MARKUP.
  *
  * The value holds the record's raw bytes; the mapper decodes them strictly with the file's
  * declared encoding (DblpEncoding).
  */
class DblpXmlInputFormat extends FileInputFormat[LongWritable, Text]:
  override def createRecordReader(
      split: InputSplit,
      ctx: TaskAttemptContext
  ): RecordReader[LongWritable, Text] = new DblpRecordReader

  /** The input files of `job` as the input format lists them (sorted by path, so that anything
    * derived from the list is deterministic).
    */
  def inputFiles(job: JobContext): Vector[Path] =
    listStatus(job).asScala.map(_.getPath).toVector.sortBy(_.toString)

  override protected def isSplitable(ctx: JobContext, file: Path): Boolean =
    new CompressionCodecFactory(ctx.getConfiguration).getCodec(file) == null

class DblpRecordReader extends RecordReader[LongWritable, Text]:
  private var scanner: DblpRecordScanner = null
  private var stream: InputStream = null
  private var start = 0L
  private var end = 0L
  private val key = new LongWritable()
  private val value = new Text()

  override def initialize(split: InputSplit, ctx: TaskAttemptContext): Unit =
    val conf = ctx.getConfiguration
    val settings = CommonSettings.orThrow(DblpReaderSettings.read(conf))
    val fileSplit = split.asInstanceOf[FileSplit]
    val path = fileSplit.getPath
    val fs = path.getFileSystem(conf)
    val codec = new CompressionCodecFactory(conf).getCodec(path)
    val raw = fs.open(path)
    if codec == null then
      start = fileSplit.getStart
      end = start + fileSplit.getLength
      stream = raw
    else
      start = 0L
      end = Long.MaxValue
      stream = codec.createInputStream(raw)
    // Read from byte 0 in both cases: the lexical state at `start` depends on the bytes before it.
    scanner = DblpRecordScanner.forSplit(
      new java.io.BufferedInputStream(stream, 1 << 16),
      start,
      end,
      settings.recordElements,
      settings.maxRecordBytes
    )

  private var markupReported = false

  /** The split's records, then its unterminated top-level markup, if any (DblpRecordScanner). */
  override def nextKeyValue(): Boolean =
    val next = scanner.next().orElse {
      if markupReported then None
      else
        markupReported = true
        scanner.unterminatedMarkup
    }
    next match
      case Some(r) =>
        key.set(r.offset)
        value.set(r.bytes)
        true
      case None => false

  override def getCurrentKey: LongWritable = key
  override def getCurrentValue: Text = value

  override def getProgress: Float =
    if end == Long.MaxValue || end == start then 0f
    else math.max(0f, math.min(1f, (scanner.position - start).toFloat / (end - start).toFloat))

  override def close(): Unit = if stream != null then stream.close()
