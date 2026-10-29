package scholarchain.storage

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

/** m5 of the S3 review: a hostile character (a bidirectional override such as U+202E, a zero-width
  * or other format character, an unpaired surrogate, a private-use or unassigned code point, a
  * control character other than tab, line feed and carriage return) must never sit raw in a storage
  * source file, where a reader cannot see it. A test that needs one writes it as a `\uXXXX` escape.
  * This is the storage counterpart of core's hygiene guard.
  *
  * Every character class below is written as an escape in this file, and the file is itself
  * scanned.
  */
class SourceCodePointGuardSpec extends AnyFunSuite:

  /** Why a code point may not appear raw in a source file, or None when it may. */
  private def forbidden(cp: Int): Option[String] =
    if cp == '\t' || cp == '\n' || cp == '\r' then None
    else
      Character.getType(cp).toByte match
        case Character.CONTROL => Some("control character")
        case Character.FORMAT => Some("format character (bidirectional, zero-width, ...)")
        case Character.LINE_SEPARATOR => Some("line separator")
        case Character.PARAGRAPH_SEPARATOR => Some("paragraph separator")
        case Character.SPACE_SEPARATOR if cp != ' ' => Some("non-ASCII space")
        case Character.SURROGATE => Some("unpaired surrogate")
        case Character.PRIVATE_USE => Some("private-use character")
        case Character.UNASSIGNED => Some("unassigned code point")
        case _ => None

  /** The storage module's source directory, found from the working directory (the repository root
    * under sbt, or the module directory). A missing directory fails the test: a guard that scans
    * nothing must not pass.
    */
  private def sourceRoot: Path =
    Vector("modules/storage/src", "src").map(Paths.get(_)).find(Files.isDirectory(_)).getOrElse(
      fail(s"storage sources not found from ${Paths.get("").toAbsolutePath}")
    )

  private def scalaFiles: Vector[Path] =
    val stream = Files.walk(sourceRoot)
    try stream.iterator().asScala.filter(_.toString.endsWith(".scala")).toVector.sortBy(_.toString)
    finally stream.close()

  test("the classifier flags the characters the review named, written here as escapes") {
    Vector(0x202e, 0x200b, 0x200d, 0x2066, 0x2069, 0x2060, 0xfeff, 0x0000, 0x001f, 0x007f, 0x00a0)
      .foreach(cp => assert(forbidden(cp).isDefined, f"U+$cp%04X"))
    Vector('a'.toInt, ' '.toInt, '\n'.toInt, '\t'.toInt, 0x00e9, 0x00f6).foreach(cp =>
      assert(forbidden(cp).isEmpty, f"U+$cp%04X")
    )
  }

  test("no storage source file holds a raw hostile code point") {
    val files = scalaFiles
    assert(files.size > 40, s"only ${files.size} files scanned")
    val found = files.flatMap { f =>
      val text = new String(Files.readAllBytes(f), UTF_8)
      var line = 1
      val hits = Vector.newBuilder[String]
      text.codePoints().toArray.foreach { cp =>
        if cp == '\n' then line += 1
        forbidden(cp).foreach(why => hits += f"$f:$line U+$cp%04X $why")
      }
      hits.result()
    }
    assert(found.isEmpty, found.mkString("\n"))
  }
