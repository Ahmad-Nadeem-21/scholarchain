package scholarchain.er

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

/** Phase 7 Q-c (D-11 item 4, D-13 item 3): no file anywhere below
  * `modules/entity-resolution/src/test` holds a literal invisible or non-printable code point. Such
  * characters in fixtures are built from code points (`new String(Character.toChars(0x200b))`), so
  * that a reviewer sees them. Modelled on core's CodePointGuardSpec.
  *
  * Forbidden literals (Java `Character.getType`): CONTROL (Cc) other than LF, CR, and TAB; FORMAT
  * (Cf); LINE_SEPARATOR (Zl); PARAGRAPH_SEPARATOR (Zp); SPACE_SEPARATOR (Zs) other than U+0020;
  * SURROGATE (Cs, an unpaired surrogate); PRIVATE_USE (Co); UNASSIGNED (Cn, including the
  * noncharacters U+FFFE and U+FFFF). Every file must also be well-formed UTF-8. Printable letters,
  * marks, digits, and symbols in any script are allowed.
  *
  * Each violation is reported as `path:line:U+XXXX`.
  */
class ErCodePointGuardSpec extends AnyFunSuite:

  private val SelfName = "ErCodePointGuardSpec.scala"

  /** The entity-resolution test tree; the build runs these tests from the repository root (not
    * forked). The fallback is for a run from the module directory.
    */
  private lazy val testRoot: Path =
    Vector(Paths.get("modules", "entity-resolution", "src", "test"), Paths.get("src", "test"))
      .find(p => Files.isRegularFile(p.resolve(Paths.get("scala", "scholarchain", "er", SelfName))))
      .getOrElse(
        fail("modules/entity-resolution/src/test not found from " + Paths.get("").toAbsolutePath)
      )

  private def forbidden(cp: Int): Boolean =
    Character.getType(cp).toByte match
      case Character.CONTROL => cp != '\n' && cp != '\r' && cp != '\t'
      case Character.FORMAT | Character.LINE_SEPARATOR | Character.PARAGRAPH_SEPARATOR => true
      case Character.SPACE_SEPARATOR => cp != ' '
      case Character.SURROGATE | Character.PRIVATE_USE | Character.UNASSIGNED => true
      case _ => false

  /** Violations in `text`, as (line, code point). Line numbers count LF from 1. */
  private def violations(text: String): Vector[(Int, Int)] =
    val out = Vector.newBuilder[(Int, Int)]
    var line = 1
    var i = 0
    while i < text.length do
      val cp = text.codePointAt(i)
      if cp == '\n' then line += 1
      else if forbidden(cp) then out += (line -> cp)
      i += Character.charCount(cp)
    out.result()

  private def strictUtf8(bytes: Array[Byte]): Either[String, String] =
    val dec = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    try Right(dec.decode(ByteBuffer.wrap(bytes)).toString)
    catch case e: CharacterCodingException => Left(e.toString)

  private def files(root: Path): Vector[Path] =
    val s = Files.walk(root)
    try s.iterator.asScala.filter(p => Files.isRegularFile(p)).toVector.sortBy(_.toString)
    finally s.close()

  private def report(root: Path): Vector[String] =
    files(root).flatMap { f =>
      val name = f.toString.replace('\\', '/')
      strictUtf8(Files.readAllBytes(f)) match
        case Left(m) => Vector(s"$name: not well-formed UTF-8 ($m)")
        case Right(text) => violations(text).map((l, cp) => f"$name:$l:U+$cp%04X")
    }

  test("guard self-check: the classifier flags exactly the forbidden classes") {
    val flagged = Vector(
      0x00,
      0x1f,
      0x7f,
      0x85,
      0xad,
      0x200b,
      0x202e,
      0x2028,
      0x2029,
      0xa0,
      0x2003,
      0x3000,
      0xd800,
      0xdc00,
      0xe000,
      0xfffe,
      0xffff,
      0xe0001
    )
    flagged.foreach(cp => assert(forbidden(cp), f"U+$cp%04X"))
    val allowed = Vector(
      '\n'.toInt,
      '\r'.toInt,
      '\t'.toInt,
      ' '.toInt,
      'a'.toInt,
      0xe9,
      0x0301,
      0x0664,
      0x4e2d,
      0x1f600,
      0x10000
    )
    allowed.foreach(cp => assert(!forbidden(cp), f"U+$cp%04X"))
    val sample = "a\n" + "b" + new String(Character.toChars(0x200b)) + "\n" + "c" +
      new String(Character.toChars(0xad))
    assert(violations(sample) == Vector(2 -> 0x200b, 3 -> 0xad))
  }

  test("no literal invisible or non-printable code point in the entity-resolution test tree") {
    val root = testRoot
    val found = report(root)
    assert(found.isEmpty, found.mkString("forbidden literal code points:\n", "\n", ""))
    // The walk really covered this tree (not a silently empty or different directory): it saw this
    // file, the normalizer fixtures, and the frozen Phase 4 sample resources.
    val names = files(root).map(_.getFileName.toString).toSet
    assert(
      Set(SelfName, "ErNormalizeSpec.scala", "works.jsonl", "match-candidates.jsonl")
        .subsetOf(names),
      names
    )
  }
