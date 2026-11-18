package scholarchain.er.io

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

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

  def lines(path: Path): Vector[(Path, Int, String)] =
    dataFiles(path).flatMap { f =>
      new String(Files.readAllBytes(f), UTF_8).linesIterator.zipWithIndex
        .filter(_._1.trim.nonEmpty).map((l, i) => (f, i + 1, l)).toVector
    }

  /** Decodes every line with the core codec; returns records and per-line errors. */
  def readRecords[A: Reader](path: Path)(using Validator[A]): (Vector[A], Vector[String]) =
    lines(path).partitionMap((f, n, l) =>
      WireCodec.decode[A](l).left.map(es => s"${f.getFileName}:$n: ${es.mkString("; ")}")
    ).swap

  /** Decodes module-local JSON lines (strict ReadWriters). */
  def readJsonLines[A: Reader](path: Path): (Vector[A], Vector[String]) =
    lines(path).partitionMap((f, n, l) =>
      try Right(upickle.default.read[A](l))
      catch case NonFatal(t) => Left(s"${f.getFileName}:$n: ${t.getMessage}")
    ).swap

  def writeLines[A: Writer](path: Path, xs: Vector[A]): Unit =
    Option(path.getParent).foreach(Files.createDirectories(_))
    Files.write(path, xs.map(x => upickle.default.write(x) + "\n").mkString.getBytes(UTF_8))

  def writeText(path: Path, text: String): Unit =
    Option(path.getParent).foreach(Files.createDirectories(_))
    Files.write(path, text.getBytes(UTF_8))

  /** `sha256:<hex>` over the concatenated bytes of the data files under `path`, in sorted order. */
  def digest(path: Path): String =
    val parts = dataFiles(path).map(f => ContentHash.of(new String(Files.readAllBytes(f), UTF_8)))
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
