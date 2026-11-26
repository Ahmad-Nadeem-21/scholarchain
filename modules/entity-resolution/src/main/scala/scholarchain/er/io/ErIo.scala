package scholarchain.er.io

import java.io.{
  BufferedReader,
  BufferedWriter,
  InputStreamReader,
  OutputStream,
  OutputStreamWriter,
  Reader as JReader
}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.{DigestOutputStream, MessageDigest}
import java.util.HexFormat

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import upickle.default.{Reader, Writer}

import scholarchain.core.ids.{ContentHash, Digest, RunId}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{RunInput, RunManifest, SchemaVersions, SourceType}
import scholarchain.core.validation.Validator
import scholarchain.er.policy.MatchPolicy

/** File input and output for the ER tools. Inputs are untrusted data: every record goes through the
  * core codec (strict decode plus validation, provenance required). A bad line is an error with its
  * location, never skipped silently.
  *
  * Reads and writes are streamed (SF-1, SF-2): a data file is read line by line through a buffered
  * reader and an output file is written through a buffered writer, so no file is ever held as one
  * `String` (a JVM String holds at most 2^30 - 1 chars, whatever the heap size).
  */
object ErIo:

  /** The data files under `path`: the file itself, or every regular file below a directory such
    * that no path component below `path` starts with `.` or `_` or ends with `.crc` (Hadoop part
    * files; `_SUCCESS`, `.part-0.crc`, `_temporary/...` are skipped), sorted.
    */
  def dataFiles(path: Path): Vector[Path] =
    if Files.isRegularFile(path) then Vector(path)
    else if !Files.isDirectory(path) then Vector.empty
    else
      val s = Files.walk(path)
      try
        s.iterator.asScala.filter(Files.isRegularFile(_)).filter { p =>
          // Every component below `path` is checked, so a part file under a Hadoop `_temporary/`
          // or `_logs/` directory (or a hidden directory) is not data either.
          path.relativize(p).iterator.asScala.map(_.toString).forall { n =>
            !n.startsWith(".") && !n.startsWith("_") && !n.endsWith(".crc")
          }
        }.toVector.sortBy(_.toString)
      finally s.close()

  /** Characters per buffer when streaming a data file or an output file. */
  val BufferChars: Int = 65536

  /** Streams every non-blank line of `reader` to `f` as (1-based line number, line), one line at a
    * time. Lines end at `\n`, `\r\n`, or `\r` (the rule of the former whole-file split), and a line
    * holding only whitespace (`String.trim` empty) is not reported but is counted. The reader is
    * read in chunks of `bufferChars`; at most one line is held. This is the test seam for "the file
    * is never materialized as one String" (SF-1).
    */
  def foreachLineOf(reader: JReader, bufferChars: Int = BufferChars)(
      f: (Int, String) => Unit
  ): Unit =
    val br = new BufferedReader(reader, bufferChars)
    var n = 0
    var l = br.readLine()
    while l != null do
      n += 1
      if l.trim.nonEmpty then f(n, l)
      l = br.readLine()

  /** Streams the non-blank lines of every data file under `path` (sorted order) to `f` as (file,
    * line number, line). Malformed UTF-8 is replaced by U+FFFD, as the former `new String(bytes,
    * UTF_8)` did.
    */
  def foreachLine(path: Path, bufferChars: Int = BufferChars)(
      f: (Path, Int, String) => Unit
  ): Unit =
    dataFiles(path).foreach { file =>
      val in = Files.newInputStream(file)
      try foreachLineOf(new InputStreamReader(in, UTF_8), bufferChars)((n, l) => f(file, n, l))
      finally in.close()
    }

  def lines(path: Path): Vector[(Path, Int, String)] =
    val b = Vector.newBuilder[(Path, Int, String)]
    foreachLine(path)((f, n, l) => b += ((f, n, l)))
    b.result()

  private def decodeAll[A](path: Path)(
      decode: String => Either[String, A]
  ): (Vector[A], Vector[String]) =
    val ok = Vector.newBuilder[A]
    val bad = Vector.newBuilder[String]
    foreachLine(path)((f, n, l) =>
      decode(l) match
        case Right(a) => ok += a
        case Left(e) => bad += s"${f.getFileName}:$n: $e"
    )
    (ok.result(), bad.result())

  /** Decodes every line with the core codec; returns records and per-line errors. */
  def readRecords[A: Reader](path: Path)(using Validator[A]): (Vector[A], Vector[String]) =
    decodeAll(path)(l => WireCodec.decode[A](l).left.map(_.mkString("; ")))

  /** Decodes module-local JSON lines (strict ReadWriters). */
  def readJsonLines[A: Reader](path: Path): (Vector[A], Vector[String]) =
    decodeAll(path)(l =>
      try Right(upickle.default.read[A](l))
      catch case NonFatal(t) => Left(t.getMessage)
    )

  /** Writes one JSON line per element to `out` through a buffered UTF-8 writer. The bytes equal
    * `xs.map(x => write(x) + "\n").mkString.getBytes(UTF_8)` without building that String. The
    * stream is flushed, not closed.
    */
  def writeLinesTo[A: Writer](out: OutputStream, xs: IterableOnce[A]): Unit =
    val w = new BufferedWriter(new OutputStreamWriter(out, UTF_8), BufferChars)
    xs.iterator.foreach { x =>
      w.write(upickle.default.write(x))
      w.write('\n')
    }
    w.flush()

  def writeLines[A: Writer](path: Path, xs: IterableOnce[A]): Unit =
    Option(path.getParent).foreach(Files.createDirectories(_))
    val out = Files.newOutputStream(path)
    try writeLinesTo(out, xs)
    finally out.close()

  def writeText(path: Path, text: String): Unit =
    Option(path.getParent).foreach(Files.createDirectories(_))
    Files.write(path, text.getBytes(UTF_8))

  /** `sha256:<hex>` of the UTF-8 re-encoding of the decoded file, streamed in chunks: equal to
    * `ContentHash.of(new String(bytes, UTF_8))` (also for malformed input, which is replaced the
    * same way), without that String.
    */
  def fileHash(file: Path): String =
    val md = MessageDigest.getInstance("SHA-256")
    val in = Files.newInputStream(file)
    try
      val r = new InputStreamReader(in, UTF_8)
      val w = new OutputStreamWriter(
        new DigestOutputStream(OutputStream.nullOutputStream(), md),
        UTF_8
      )
      val buf = new Array[Char](BufferChars)
      var n = r.read(buf)
      while n >= 0 do
        w.write(buf, 0, n)
        n = r.read(buf)
      w.flush()
    finally in.close()
    "sha256:" + HexFormat.of().formatHex(md.digest())

  /** `sha256:<hex>` over the concatenated bytes of the data files under `path`, in sorted order. */
  def digest(path: Path): String =
    val parts = dataFiles(path).map(fileHash)
    "sha256:" + Digest.sha256Hex(parts.mkString("\n").getBytes(UTF_8))

/** ER run identity: a core RunManifest whose ID derives from the code version, the policy digest,
  * the policy version, the input digests, and the attempt. No clock is involved.
  */
object ErRun:
  val Stage: String = "entity-resolution"

  def manifest(
      codeVersion: String,
      policy: MatchPolicy,
      inputs: Vector[(String, String, Path)],
      attempt: Int
  ): RunManifest =
    RunManifest(
      manifestVersion = SchemaVersions.RunManifest,
      stage = Stage,
      codeVersion = codeVersion,
      configDigest = ContentHash.of(upickle.default.write(policy)),
      policyVersion = Some(policy.policyVersion),
      inputs = inputs.map((snapshot, uri, p) =>
        RunInput(SourceType.Scholarchain, snapshot, uri, ErIo.digest(p))
      ),
      attempt = attempt
    )

  def runId(m: RunManifest): String = RunId.of(m)
