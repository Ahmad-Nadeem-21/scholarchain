package scholarchain.tests.support

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

/** Text helpers for the architecture (source-scanning) tests: walk Scala sources and blank out
  * comments and string literals so a scan sees only code. Newlines are always preserved, so line
  * numbers stay valid.
  */
object SourceScan:

  /** Every `.scala` file below `root`, excluding build output, sorted. Empty when `root` is not a
    * directory.
    */
  def scalaFiles(root: Path): Vector[Path] =
    if !Files.isDirectory(root) then Vector.empty
    else
      val s = Files.walk(root)
      try
        s.iterator.asScala
          .filter(Files.isRegularFile(_))
          .filter(_.toString.endsWith(".scala"))
          .filterNot(p => root.relativize(p).iterator.asScala.exists(_.toString == "target"))
          .toVector
          .sortBy(_.toString)
      finally s.close()

  def read(p: Path): String = new String(Files.readAllBytes(p), UTF_8)

  /** `src` with comments blanked (and, when `blankStrings`, the contents of string literals too). A
    * deliberately small lexer: line and nested block comments, `"..."`, `"""..."""`, and char
    * literals. Interpolated strings are treated as plain strings.
    */
  def code(src: String, blankStrings: Boolean): String =
    val out = new StringBuilder(src.length)
    var i = 0
    val n = src.length
    def blank(c: Char): Char = if c == '\n' then '\n' else ' '
    while i < n do
      val c = src.charAt(i)
      if c == '/' && i + 1 < n && src.charAt(i + 1) == '/' then
        while i < n && src.charAt(i) != '\n' do
          out.append(' ')
          i += 1
      else if c == '/' && i + 1 < n && src.charAt(i + 1) == '*' then
        var depth = 1
        out.append("  ")
        i += 2
        while i < n && depth > 0 do
          if src.startsWith("/*", i) then
            depth += 1
            out.append("  ")
            i += 2
          else if src.startsWith("*/", i) then
            depth -= 1
            out.append("  ")
            i += 2
          else
            out.append(blank(src.charAt(i)))
            i += 1
      else if src.startsWith("\"\"\"", i) then
        out.append("\"\"\"")
        i += 3
        while i < n && !src.startsWith("\"\"\"", i) do
          out.append(if blankStrings then blank(src.charAt(i)) else src.charAt(i))
          i += 1
        if i < n then
          out.append("\"\"\"")
          i += 3
      else if c == '"' then
        out.append('"')
        i += 1
        while i < n && src.charAt(i) != '"' && src.charAt(i) != '\n' do
          if src.charAt(i) == '\\' && i + 1 < n then
            out.append(if blankStrings then "  " else src.substring(i, i + 2))
            i += 2
          else
            out.append(if blankStrings then ' ' else src.charAt(i))
            i += 1
        if i < n && src.charAt(i) == '"' then
          out.append('"')
          i += 1
      else if c == '\'' && i + 2 < n && src.charAt(i + 2) == '\'' && src.charAt(i + 1) != '\\' then
        out.append("' '")
        i += 3
      else if c == '\'' && i + 3 < n && src.charAt(i + 1) == '\\' && src.charAt(i + 3) == '\'' then
        out.append("'  '")
        i += 4
      else
        out.append(c)
        i += 1
    out.toString
