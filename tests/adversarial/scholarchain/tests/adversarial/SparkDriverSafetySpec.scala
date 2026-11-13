package scholarchain.tests.adversarial

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** Static scan for driver-side collection calls (`.collect`, `.first`, `.head`, `.take`, `.tail`)
  * in Scala sources, aware of the call's receiver (Phase 6 repair-05, review-report.md m6).
  *
  * How it works:
  *   - Comments and the contents of string and character literals are blanked first (offsets and
  *     line numbers are kept; code inside `${...}` interpolations stays code). The WHOLE joined
  *     source is scanned, so a call without parentheses (Scala 3 auto-application of `df.collect`)
  *     and a call whose receiver chain is split across lines are both found. Since repair-10
  *     (review-report-04 MIN-1) a call is found in every lexical form: `.name`, `. name`,
  *     `./* c */name`, a trailing dot with the name on the next line, a backticked `` .`name` ``,
  *     and alphanumeric infix or postfix (`df take 5`, `df collect ()`; not after a keyword such as
  *     `val` or `def`, which declares the name instead of calling it).
  *   - For each hit the receiver chain is read backwards from the dot (identifiers, `.` selections,
  *     balanced `(...)`, `[...]`, `{...}` groups, across line breaks).
  *   - A heuristic type rule marks a hit "proven Scala" when the receiver looks like a Scala
  *     collection or string: the chain starts at a Scala-collection constructor (`Vector(...)`,
  *     `Seq.empty`, ...), a string literal, or an explicit conversion (`.toVector`, ...), or the
  *     textually nearest declaration of its root identifier before the call has a Scala-collection
  *     type, an untyped `val` with a proven right-hand side, or a `case ...ujson.Str(v) =>`
  *     binding; and every later call keeps a collection.
  *
  * What is actually guaranteed (repair-10, review-report-04 MAJ-1). The type rule is NOT a proof:
  * it ignores scope (a pattern binding leaking past its case body, the nearest declaration in
  * another method, forward references, aliases, extensions), so on its own it can mistake a Dataset
  * for a Scala collection. The guarantee therefore comes from two pinned, reviewed lists that
  * `SparkDriverSafetySpec` checks both ways (no unlisted call, no stale entry, exact count per
  * entry, exact total per file):
  *   - every call the type rule does NOT mark as Scala is treated as a driver collection (fail
  *     closed) and must match the reviewed allowlist of bounded driver collections;
  *   - every call the type rule DOES mark as Scala must match the reviewed list of excluded calls,
  *     each with a reason why its receiver is a Scala value. A new exclusion fails until a reviewer
  *     has read it, whatever made the type rule accept it.
  *
  * Accepted residual risk (review-report-05 NIT-A; human decision D-03 item 2). An exclusion that
  * is already pinned still passes when an edit changes what its receiver means (for example, the
  * `v` in `Decoders.matchPath` becomes a Dataset parameter) while the file, receiver, exact chain
  * and count stay identical. The same holds for an allowlisted entry. Reviewers must therefore
  * re-check every pinned and allowlisted entry of a file whenever that file changes. The files with
  * pinned exclusions are `io/Decoders.scala`, `pipeline/RunReport.scala`,
  * `pipeline/RunContext.scala`, `config/SparkJobSettings.scala`, `pipeline/Anchors.scala`,
  * `pipeline/Export.scala`, `pipeline/KnownNeighbours.scala` and `pipeline/Summaries.scala` (under
  * modules/spark/src/main/scala/scholarchain/spark/).
  */
object DriverCollectionScan:
  final case class Call(
      file: String,
      line: Int,
      method: String,
      receiver: String,
      chain: String,
      scalaCollection: Boolean
  )

  /** One reviewed call: file suffix (matched at a `/` boundary), receiver, exact normalized chain,
    * occurrences in that file, and why it is safe. Used for both reviewed lists.
    */
  final case class Pin(file: String, receiver: String, chain: String, count: Int, why: String)

  /** The collecting methods whose receiver decides whether the call is safe. Since repair-12
    * (review-report-05 MIN-B) this includes the driver-returning RDD and Dataset actions `reduce`,
    * `fold`, `aggregate`, `treeAggregate` and `treeReduce`: an unproven receiver fails closed
    * against the allowlist, and a receiver the type rule proves to be a Scala value must match the
    * pinned exclusion list (for example the Scala `Seq[DataFrame].reduce` in `Anchors.scala`).
    */
  private val CollectingNames =
    "collect|first|head|take|tail|treeAggregate|treeReduce|aggregate|reduce|fold"

  /** Driver-transfer APIs that are never allowed, whatever the receiver (Spark 4.0.0, the pinned
    * version: Dataset `toLocalIterator`, `collectAsList`, `takeAsList`, `show`; RDD and
    * PairRDDFunctions `collectAsMap`, `countByValue`, `countByValueApprox`, `countByKey`,
    * `countByKeyApprox`, `takeOrdered`, `takeSample`, `top`, `lookup`; AsyncRDDActions
    * `collectAsync`, `takeAsync`; SparkContext `runJob`, `submitJob`, which return one result per
    * partition to the driver; PySpark's `toPandas` for good measure; since repair-12,
    * review-report-05 MIN-B, the physical-plan actions `SparkPlan.executeCollect`, `executeTake`,
    * `executeToIterator` and their siblings `executeCollectPublic`, `executeCollectIterator`,
    * `executeTail`; since Phase 7 (Phase 6 backlog, review-report-06 unverified question 2, human
    * decision 2026-10-15) the DeveloperApi `SparkContext.runApproximateJob`, which returns a
    * driver-side result combined from per-partition results by an evaluator). Longer names come
    * first so that an alternation never stops at a prefix.
    */
  private val ForbiddenNames = Vector(
    "runApproximateJob",
    "toLocalIterator",
    "collectAsList",
    "takeAsList",
    "toPandas",
    "show",
    "collectAsMap",
    "collectAsync",
    "countByValueApprox",
    "countByValue",
    "countByKeyApprox",
    "countByKey",
    "takeOrdered",
    "takeSample",
    "takeAsync",
    "top",
    "lookup",
    "runJob",
    "submitJob",
    "executeCollectIterator",
    "executeCollectPublic",
    "executeCollect",
    "executeToIterator",
    "executeTake",
    "executeTail"
  ).mkString("|")

  /** Collection accumulators gather executor values on the driver without bound; a custom
    * `AccumulatorV2` can do the same. Forbidden in any form.
    */
  private val ForbiddenBare =
    """\b(?:CollectionAccumulator|collectionAccumulator|AccumulatorV2)\b""".r
  private val RddCollect = """\.\s*rdd\s*\.\s*`?collect\b""".r

  /** `.name`, with whitespace (blanked comments included, line breaks included) between the dot and
    * the name, and an optional backticked name.
    */
  private def dotForm(names: String) = s"""\\.\\s*(?:`($names)`|($names)\\b)""".r

  /** Alphanumeric infix or postfix: an operand end, spaces on the same line, the name, then an
    * argument start or the line end. A keyword before the name (`val take`, `def head`) is filtered
    * out in `hits`.
    */
  private def infixForm(names: String) =
    s"""(?m)(?<=[\\w$$)\\]}`"])[ \\t]+(?:`($names)`|($names)\\b)(?=[ \\t]*(?:[\\w$$("'{\\[`-]|$$))""".r

  /** Leading infix (repair-12, review-report-05 MIN-B): a line that starts with a backticked name
    * followed by spaces and an operand. Scala 3 reads it as an infix call on the expression that
    * ends the previous line (`val x = df` then `` `take` 5 ``). The receiver chain is read back
    * from the end of the previous non-blank line, across blank and comment-only lines.
    */
  private def leadingForm(names: String) = s"""(?m)^[ \\t]*`($names)`(?=[ \\t]+\\S)""".r

  /** Root packages a Spark source may import from (repair-12, review-report-05 MIN-B). An `import`
    * or `export` whose first path element is a lowercase (or backticked) name outside this set
    * imports the members of a VALUE (`import df.*` then a bare `collect()`, or
    * `import df.{collect as grab}` then `grab()`), which the call scan cannot see. Such imports are
    * flagged by `valueImports` and fail unless they are listed and reviewed.
    */
  val PackageRoots: Set[String] =
    Set("scala", "java", "javax", "org", "scholarchain", "upickle", "ujson")

  private val ScalaTypes = Set(
    "Vector",
    "Seq",
    "IndexedSeq",
    "List",
    "Set",
    "Map",
    "Array",
    "Iterable",
    "Option",
    "ArrayBuffer",
    "ListBuffer",
    "String",
    "Range"
  )

  /** Single-field extractors whose field type is fixed by the library, so a name bound by
    * `case ...X(name)... =>` has exactly that type. `ujson.Str` is `case class Str(value: String)`
    * in ujson (the pinned uPickle JSON AST), so `case Some(ujson.Str(v)) =>` proves `v: String`.
    * Only the fully qualified spelling counts, and only inside a `case` pattern (before its `=>`
    * and before any guard `if`); a constructor call `ujson.Str(v)` in an expression or guard proves
    * nothing (repair-08).
    */
  private val PatternExtractors: Map[String, String] = Map("ujson.Str" -> "String")
  private val Constructors =
    Set("Vector", "Seq", "IndexedSeq", "List", "Set", "Map", "Array", "Iterable", "Option", "Some")
  private val ConstructorMethods = Set("empty", "fill", "tabulate", "range", "from")
  private val Conversions =
    Set("toVector", "toSeq", "toList", "toIndexedSeq", "toSet", "toMap", "toArray", "toBuffer")
  private val Preserving = Conversions ++ Set(
    "map",
    "flatMap",
    "filter",
    "filterNot",
    "withFilter",
    "collect",
    "sortBy",
    "sortWith",
    "sorted",
    "reverse",
    "distinct",
    "distinctBy",
    "zipWithIndex",
    "zip",
    "take",
    "takeWhile",
    "takeRight",
    "drop",
    "dropWhile",
    "dropRight",
    "slice",
    "view",
    "flatten",
    "tail",
    "init",
    "groupBy",
    "keys",
    "values",
    "iterator",
    "padTo",
    "appended",
    "prepended",
    "concat",
    "updated"
  )
  private val Keywords = Set(
    "if",
    "then",
    "else",
    "match",
    "yield",
    "do",
    "return",
    "val",
    "var",
    "def",
    "case",
    "new",
    "while",
    "for",
    "try",
    "catch",
    "finally",
    "throw",
    "with",
    "extends",
    "using"
  )

  /** Words after which a name is declared or introduced, not called infix. */
  private val InfixKeywords = Keywords ++ Set(
    "end",
    "lazy",
    "override",
    "private",
    "protected",
    "final",
    "sealed",
    "abstract",
    "implicit",
    "inline",
    "opaque",
    "transparent",
    "type",
    "class",
    "object",
    "trait",
    "enum",
    "package",
    "import",
    "export",
    "given",
    "extension",
    "derives",
    "infix",
    "open"
  )

  private def isIdent(c: Char): Boolean = c.isLetterOrDigit || c == '_' || c == '$'

  // ------------------------------------------------------------------ literal and comment blanking

  /** `src` with comments and literal contents replaced by spaces (newlines kept; quote characters
    * kept; code inside `${...}` interpolations kept).
    */
  def strip(src: String): String =
    val out = src.toCharArray.clone()
    val n = src.length
    def blank(i: Int): Unit = if i < n && out(i) != '\n' then out(i) = ' '

    def blockComment(start: Int): Int =
      var i = start + 2
      var depth = 1
      blank(start)
      blank(start + 1)
      while i < n && depth > 0 do
        if src(i) == '/' && i + 1 < n && src(i + 1) == '*' then
          depth += 1; blank(i); blank(i + 1); i += 2
        else if src(i) == '*' && i + 1 < n && src(i + 1) == '/' then
          depth -= 1; blank(i); blank(i + 1); i += 2
        else
          blank(i); i += 1
      i

    /** Scans a string literal whose opening quote is at `start`; returns the index after it. */
    def string(start: Int, interp: Boolean): Int =
      val triple = src.startsWith("\"\"\"", start)
      var i = if triple then start + 3 else start + 1
      var done = false
      while i < n && !done do
        val c = src(i)
        if triple && src.startsWith("\"\"\"", i) then
          var j = i + 3
          while j < n && src(j) == '"' do j += 1
          (i until j - 3).foreach(blank)
          i = j
          done = true
        else if !triple && c == '"' then
          i += 1; done = true
        else if !triple && c == '\n' then done = true // unterminated: stop at the line end
        else if !triple && !interp && c == '\\' then
          blank(i); blank(i + 1); i += 2
        else if interp && c == '$' && i + 1 < n && src(i + 1) == '{' then
          blank(i); blank(i + 1)
          val close = code(i + 2, inInterp = true)
          blank(close)
          i = close + 1
        else if interp && c == '\\' then
          blank(i); blank(i + 1); i += 2
        else
          blank(i); i += 1
      i

    /** Character literal at `i` (`'x'`, `'\n'`, `'A'`): its end index, or -1. */
    def charLiteral(i: Int): Int =
      if i + 2 < n && src(i + 1) != '\\' && src(i + 2) == '\'' then i + 3
      else if i + 3 < n && src(i + 1) == '\\' then
        val close = src.indexOf('\'', i + 3)
        if close > 0 && close - i <= 8 then close + 1 else -1
      else -1

    /** Code from `start`; in an interpolation, returns the index of the closing `}`. */
    def code(start: Int, inInterp: Boolean): Int =
      var i = start
      var depth = 0
      var result = -1
      while i < n && result < 0 do
        val c = src(i)
        if c == '/' && i + 1 < n && src(i + 1) == '/' then
          while i < n && src(i) != '\n' do
            blank(i); i += 1
        else if c == '/' && i + 1 < n && src(i + 1) == '*' then i = blockComment(i)
        else if c == '"' then i = string(i, interp = i > 0 && isIdent(src(i - 1)))
        else if c == '\'' && charLiteral(i) > 0 then
          val e = charLiteral(i)
          (i + 1 until e - 1).foreach(blank)
          i = e
        else if inInterp && c == '{' then
          depth += 1; i += 1
        else if inInterp && c == '}' && depth == 0 then result = i
        else if inInterp && c == '}' then
          depth -= 1; i += 1
        else i += 1
      if result >= 0 then result else n

    code(0, inInterp = false)
    new String(out)

  // ------------------------------------------------------------------ chain reading

  /** One element of a receiver chain: an identifier (or literal/group root) and its argument
    * groups.
    */
  final case class Seg(name: String, groups: Int, kind: String) // kind: ident | literal | group

  private val Opens = Map(')' -> '(', ']' -> '[', '}' -> '{')
  private val Closes = Map('(' -> ')', '[' -> ']', '{' -> '}')

  private def openBack(s: String, close: Int): Int =
    var depth = 0
    var i = close
    var found = -1
    while i >= 0 && found < 0 do
      val c = s(i)
      if Opens.contains(c) then depth += 1
      else if Closes.contains(c) then
        depth -= 1
        if depth == 0 then found = i
      i -= 1
    found

  private def closeFwd(s: String, open: Int): Int =
    var depth = 0
    var i = open
    var found = -1
    while i < s.length && found < 0 do
      val c = s(i)
      if Closes.contains(c) then depth += 1
      else if Opens.contains(c) then
        depth -= 1
        if depth == 0 then found = i
      i += 1
    found

  private def wsBack(s: String, j: Int): Int =
    var k = j
    while k > 0 && s(k - 1).isWhitespace do k -= 1
    k

  /** Reads the chain that ends just before `end` (exclusive) backwards. Returns its start index and
    * its segments in source order (empty when nothing can be read).
    */
  def chainBack(s: String, end: Int): (Int, Vector[Seg]) =
    var j = end
    var start = end
    var segs = List.empty[Seg]
    var go = true
    while go do
      var k = j
      var groups = 0
      var lastGroupBrace = false
      var more = true
      while more && k > 0 && Opens.contains(s(k - 1)) do
        val o = openBack(s, k - 1)
        if o < 0 then more = false
        else
          lastGroupBrace = s(k - 1) == '}'
          groups += 1
          k = o
          // `xs.map { ... }`: a brace group may follow its method name after spaces.
          if lastGroupBrace then
            val w = wsBack(s, k)
            if w > 0 && isIdent(s(w - 1)) then k = w
      var name = ""
      var kind = "group"
      if k > 0 && isIdent(s(k - 1)) then
        var b = k
        while b > 0 && isIdent(s(b - 1)) do b -= 1
        val word = s.substring(b, k)
        if !Keywords.contains(word) then
          name = word; kind = "ident"; k = b
      else if k > 0 && s(k - 1) == '"' && groups == 0 then
        val open = s.lastIndexOf('"', k - 2)
        if open >= 0 then
          var b = open
          while b > 0 && isIdent(s(b - 1)) do b -= 1 // interpolator
          name = "\"\""; kind = "literal"; k = b
      if kind == "group" && groups == 0 then go = false
      else
        segs = Seg(name, groups, kind) :: segs
        start = k
        val w = wsBack(s, k)
        if kind != "group" && w > 1 && s(w - 1) == '.' && s(w - 2) != '.' then j = wsBack(s, w - 1)
        else go = false
    (start, segs.toVector)

  /** End index (exclusive) of the expression chain starting at `p0`, or -1 when it is not a plain
    * chain that fills the rest of its line.
    */
  private def chainFwd(s: String, p0: Int): Int =
    val n = s.length
    def wsFwd(i: Int): Int =
      var k = i
      while k < n && s(k).isWhitespace do k += 1
      k
    var p = wsFwd(p0)
    var end = -1
    var go = true
    while go do
      var q = p
      if q < n && s(q) == '"' then
        val c = s.indexOf('"', q + 1)
        q = if c < 0 then -1 else c + 1
      else if q < n && isIdent(s(q)) then
        val b = q
        while q < n && isIdent(s(q)) do q += 1
        if Keywords.contains(s.substring(b, q)) then q = -1
      else if q < n && Closes.contains(s(q)) then
        val c = closeFwd(s, q)
        q = if c < 0 then -1 else c + 1
      else q = -1
      if q < 0 then go = false
      else
        var more = true
        while more do
          val r = if q < n && (s(q) == '(' || s(q) == '[') then q
          else {
            var t = q
            while t < n && s(t) == ' ' do t += 1
            if t < n && s(t) == '{' then t else -1
          }
          if r >= 0 then
            val c = closeFwd(s, r)
            if c < 0 then more = false else q = c + 1
          else more = false
        end = q
        val r = wsFwd(q)
        if r + 1 < n && s(r) == '.' && isIdent(s(r + 1)) then p = r + 1 else go = false
    if end < 0 then -1
    else
      var t = end
      while t < n && (s(t) == ' ' || s(t) == '\t' || s(t) == '\r') do t += 1
      if t >= n || s(t) == '\n' || s(t) == '}' then end else -1

  // ------------------------------------------------------------------ type context

  private def typeHead(t: String): String =
    t.trim.takeWhile(c => c != '[' && c != ' ').split('.').lastOption.getOrElse("")

  private def isScalaType(t: String): Boolean = ScalaTypes.contains(typeHead(t))

  /** Nearest declaration of `name` before `off`: Right(Some(type)) / Left(rhs start) for an untyped
    * val, Right(None) for a declaration of unknown type, or None when there is none.
    */
  private def nearestDecl(s: String, name: String, off: Int): Option[Either[Int, Option[String]]] =
    val q = java.util.regex.Pattern.quote(name)
    val valDecl = s"""\\b(?:val|var)\\s+$q\\s*(?::\\s*([^=\\n]+?))?\\s*=(?![>=])""".r
    val param =
      s"""[(,]\\s*(?:val\\s+|var\\s+|using\\s+)?$q\\s*:\\s*([A-Za-z_][\\w.]*(?:\\[[^\\n]*?\\])?)""".r
    val untyped = s"""(?:\\b$q\\s*=>|[(,]\\s*$q\\s*[,)]|\\bcase\\s+$q\\b|\\b$q\\s*<-)""".r
    type D = (Int, Either[Int, Option[String]])
    // Pattern bindings through a known single-field extractor (repair-08): `case ...X(name)... =>`
    // where X's only field has a known declared type. Each match is keyed by the position of the
    // `(` before `name`, which is where the generic `untyped` rule also matches; that generic
    // (unknown-type) match is dropped for exactly those positions and no other.
    val extracted: Vector[D] = PatternExtractors.toVector.flatMap { (extractor, fieldType) =>
      val ex = extractor.split('.').map(java.util.regex.Pattern.quote).mkString("\\s*\\.\\s*")
      val pat =
        s"""\\bcase\\b(?:(?!=>|\\bif\\b)[^\\n])*?(?<![\\w.$$])$ex\\s*(\\()\\s*$q\\s*\\)(?:(?!\\bif\\b)[^\\n])*?=>""".r
      pat.findAllMatchIn(s).filter(_.start(1) < off).map { m =>
        val d: Either[Int, Option[String]] = Right(Some(fieldType))
        (m.start(1), d)
      }
    }
    val extractedAt = extracted.map(_._1).toSet
    val vals: Vector[D] = valDecl.findAllMatchIn(s).filter(_.start < off).map { m =>
      val d: Either[Int, Option[String]] =
        if m.group(1) == null then Left(m.end) else Right(Some(m.group(1)))
      (m.start, d)
    }.toVector
    val params: Vector[D] = param.findAllMatchIn(s).filter(_.start < off).map { m =>
      val d: Either[Int, Option[String]] = Right(Some(m.group(1)))
      (m.start, d)
    }.toVector
    val unknown: Vector[D] = untyped.findAllMatchIn(s)
      .filter(m => m.start < off && !extractedAt.contains(m.start)).map { m =>
        val d: Either[Int, Option[String]] = Right(None)
        (m.start, d)
      }.toVector
    (vals ++ params ++ extracted ++ unknown).sortBy(_._1).lastOption.map(_._2)

  /** Return types of every `def name` in the file. */
  private def defTypes(s: String, name: String): Vector[Option[String]] =
    val q = java.util.regex.Pattern.quote(name)
    s"""\\bdef\\s+$q\\b""".r.findAllMatchIn(s).map { m =>
      var i = m.end
      var more = true
      while more do
        while i < s.length && s(i) == ' ' do i += 1
        if i < s.length && (s(i) == '(' || s(i) == '[') then
          val c = closeFwd(s, i)
          if c < 0 then more = false else i = c + 1
        else more = false
      while i < s.length && s(i) == ' ' do i += 1
      if i < s.length && s(i) == ':' then
        val eq = s.indexOf('=', i)
        if eq < 0 then None else Some(s.substring(i + 1, eq))
      else None
    }.toVector

  private def rootIsScala(s: String, root: Seg, off: Int, depth: Int): Boolean =
    if depth > 6 then false
    else if root.kind == "literal" then true
    else if root.kind != "ident" then false
    else
      def viaDef: Boolean =
        val ts = defTypes(s, root.name)
        ts.nonEmpty && ts.forall(_.exists(isScalaType))
      if root.groups > 0 then viaDef
      else
        nearestDecl(s, root.name, off) match
          case Some(Right(Some(t))) => isScalaType(t)
          case Some(Right(None)) => false
          case Some(Left(rhs)) =>
            val e = chainFwd(s, rhs)
            e > 0 && {
              val (st, segs) = chainBack(s, e)
              segs.nonEmpty && isScalaChain(s, segs, st, depth + 1)
            }
          case None => viaDef

  /** True when the value of the chain `segs` (starting at `off`) is proven a Scala collection. */
  def isScalaChain(s: String, segs: Vector[Seg], off: Int, depth: Int = 0): Boolean =
    if segs.isEmpty then false
    else
      val names = segs.map(_.name)
      val conv = names.lastIndexWhere(Conversions.contains)
      val origin =
        if conv > 0 then Some(conv)
        else
          val root = segs.head
          if root.kind == "ident" && Constructors.contains(root.name) && root.groups > 0 then
            Some(0)
          else if root.kind == "ident" && Constructors.contains(root.name) && segs.size > 1 &&
            ConstructorMethods.contains(segs(1).name)
          then Some(1)
          else if rootIsScala(s, root, off, depth) then Some(0)
          else None
      origin.exists(o => names.drop(o + 1).forall(Preserving.contains))

  // ------------------------------------------------------------------ scan

  private def normalize(t: String): String = t.replaceAll("\\s+", " ").replace(" .", ".")

  /** One lexical call of a name in `names`: `at` is the dot (dot form) or the first space before
    * the name (infix form); `end` is the index after the name (and its closing backtick).
    */
  private final case class Hit(at: Int, end: Int, method: String, infix: Boolean)

  private def hits(s: String, names: String): Vector[Hit] =
    def name(m: scala.util.matching.Regex.Match) = Option(m.group(1)).getOrElse(m.group(2))
    val dots = dotForm(names).findAllMatchIn(s).map(m => Hit(m.start, m.end, name(m), false))
    val infix = infixForm(names).findAllMatchIn(s).filter { m =>
      var b = m.start
      while b > 0 && isIdent(s(b - 1)) do b -= 1
      !InfixKeywords.contains(s.substring(b, m.start))
    }.map(m => Hit(m.start, m.end, name(m), true))
    // Leading infix: the hit starts at the end of the previous non-blank line. A previous line
    // ending in `.` is the trailing-dot form, already found by `dotForm`.
    val leading = leadingForm(names).findAllMatchIn(s).flatMap { m =>
      val at = wsBack(s, m.start)
      Option.when(!(at > 0 && s(at - 1) == '.'))(Hit(at, m.end, m.group(1), true))
    }
    (dots ++ infix ++ leading).toVector.sortBy(_.at)

  private def lineOf(src: String, at: Int): Int = src.substring(0, at).count(_ == '\n') + 1

  /** Every collecting call in one file's source. The chain is the normalized receiver chain, then
    * `.` (dot form, whatever whitespace, comment, or backticks it was written with) or a single
    * space (infix form), then the method name.
    */
  def scan(file: String, src: String): Vector[Call] =
    val s = strip(src)
    hits(s, CollectingNames).map { h =>
      val end = if h.infix then h.at else wsBack(s, h.at)
      val (start, segs) = chainBack(s, end)
      val receiverSegs = segs.takeWhile(_.groups == 0)
      val receiver =
        if segs.isEmpty then "<none>"
        else if receiverSegs.isEmpty then "<expr>"
        else receiverSegs.map(_.name).mkString(".")
      val sep = if h.infix then " " else "."
      val chain =
        if segs.isEmpty then sep + h.method
        else normalize(src.substring(start, end)) + sep + h.method
      Call(file, lineOf(src, h.at), h.method, receiver, chain, isScalaChain(s, segs, start))
    }

  def forbidden(file: String, src: String): Vector[String] =
    val s = strip(src)
    val named = hits(s, ForbiddenNames).map(h => (h.at, normalize(s.substring(h.at, h.end)).trim))
    val bare = (ForbiddenBare.findAllMatchIn(s) ++ RddCollect.findAllMatchIn(s))
      .map(m => (m.start, normalize(m.matched))).toVector
    (named ++ bare).sortBy(_._1).map((at, text) => s"$file:${lineOf(src, at)}: $text")

  /** Splits an import clause on commas outside braces. */
  private def selectors(clause: String): Vector[String] =
    val out = Vector.newBuilder[String]
    var depth = 0
    var from = 0
    clause.indices.foreach { i =>
      clause(i) match
        case '{' => depth += 1
        case '}' => depth -= 1
        case ',' if depth == 0 =>
          out += clause.substring(from, i); from = i + 1
        case _ => ()
    }
    out += clause.substring(from)
    out.result()

  /** Every `import` or `export` selector whose root is a lowercase or backticked name outside
    * `PackageRoots`, as `file:line: import <selector>` (comments and strings are blanked first). A
    * clause runs to `;`, to an unmatched `}`, or to a line end that does not follow a comma.
    */
  def valueImports(file: String, src: String): Vector[String] =
    val s = strip(src)
    """\b(import|export)\b""".r.findAllMatchIn(s).toVector.flatMap { m =>
      var i = m.end
      var depth = 0
      var done = false
      val b = new StringBuilder
      while i < s.length && !done do
        val c = s(i)
        if c == '{' then depth += 1
        else if c == '}' then depth -= 1
        if depth < 0 || (depth == 0 && c == ';') then done = true
        else if depth == 0 && c == '\n' && !b.toString.trim.endsWith(",") then done = true
        else
          b += c; i += 1
      selectors(b.toString).flatMap { sel =>
        val t = sel.trim
        val ticked = t.startsWith("`")
        val root = if ticked then t.slice(1, t.indexOf('`', 1)) else t.takeWhile(isIdent)
        val valueLike = ticked || (root.nonEmpty && !root.head.isUpper)
        Option.when(t.nonEmpty && valueLike && !PackageRoots.contains(root))(
          s"$file:${lineOf(src, m.start)}: ${m.group(1)} ${normalize(t)}"
        )
      }
    }

  // ------------------------------------------------------------------ reviewed lists

  /** `file` (relative to the source root, `/`-separated) is `pin` or ends with `/` + `pin`: a
    * path-boundary suffix match, so `xpipeline/Identity.scala` never matches
    * `pipeline/Identity.scala` (review-report-04 NIT-2).
    */
  def fileMatches(file: String, pin: String): Boolean = file == pin || file.endsWith("/" + pin)

  def covers(p: Pin, c: Call): Boolean =
    fileMatches(c.file, p.file) && c.receiver == p.receiver && c.chain == p.chain

  def show(c: Call): String = s"${c.file}:${c.line}: [${c.receiver}] ${c.chain}"

  /** Checks `calls` against one reviewed list both ways. Empty when every call matches an entry,
    * every entry matches exactly `count` calls (0 is a stale entry), no entry is listed twice, and
    * every file's call total equals the sum of its entries' counts.
    */
  def checkPinned(calls: Vector[Call], pins: Vector[Pin], what: String): Vector[String] =
    val unlisted =
      calls.filterNot(c => pins.exists(covers(_, c))).map(c => s"unreviewed $what: ${show(c)}")
    val dupes = pins.groupBy(p => (p.file, p.receiver, p.chain)).collect {
      case (k, ps) if ps.size > 1 => s"$what listed ${ps.size} times: $k"
    }.toVector.sorted
    val counts = pins.flatMap { p =>
      val n = calls.count(covers(p, _))
      Option.when(n != p.count)(
        s"$what ${p.file} [${p.receiver}] ${p.chain}: found $n, listed ${p.count} (${p.why})"
      )
    }
    val perFile = calls.groupBy(_.file).toVector.sortBy(_._1).flatMap { (f, cs) =>
      val expected = pins.filter(p => fileMatches(f, p.file)).map(_.count).sum
      Option.when(cs.size != expected)(s"$f: ${cs.size} ${what}s, $expected listed")
    }
    unlisted ++ dupes ++ counts ++ perFile

  /** Both reviewed lists: calls the type rule leaves as driver collections against `allowed`, calls
    * it marks as Scala against `excluded`.
    */
  def audit(calls: Vector[Call], allowed: Vector[Pin], excluded: Vector[Pin]): Vector[String] =
    val (proven, driver) = calls.partition(_.scalaCollection)
    checkPinned(driver, allowed, "driver collection") ++
      checkPinned(proven, excluded, "proven-Scala exclusion")

/** Phase 6 follow-up (test-engineer), receiver-aware since repair-05: static driver-safety guard
  * over modules/spark/src/main.
  *
  * The module promises that nothing graph-sized reaches the driver (README, "Partitioning and
  * shuffle boundaries"). Every driver-side collection in the production sources is listed here with
  * its file, receiver, the exact call chain, how many times it occurs in that file, and why its row
  * count is bounded. A new or changed call fails this test until a reviewer has looked at it and
  * the allowlist is extended (test-engineer owns this list).
  */
class SparkDriverSafetySpec extends AnyFunSuite:
  import DriverCollectionScan.*

  private val mainRoot: Path = MrFixture.repoRoot.resolve("modules/spark/src/main/scala")

  /** One reviewed driver collection: file suffix, receiver, exact normalized chain (whitespace
    * collapsed, receiver through the collecting method), occurrences in that file, row bound and
    * why.
    */
  private type Allowed = Pin
  private val Allowed = Pin

  private val allowed: Vector[Allowed] = Vector(
    Allowed(
      "io/Inputs.scala",
      "grouped",
      """grouped.where(col("variants") === 1).agg(coalesce(sum(col("copies") - 1), lit(0L))).first""",
      1,
      "global aggregate without grouping: exactly one row"
    ),
    Allowed(
      "pipeline/CoauthorGraph.scala",
      "dropped",
      """dropped.groupBy("dropReason").count().collect""",
      1,
      "one row per drop reason: at most 4 (the four literal reasons in CoauthorGraph's `when` chain)"
    ),
    Allowed(
      "pipeline/Identity.scala",
      "mentions",
      """mentions.groupBy("resolutionStatus").count().collect""",
      1,
      "one row per resolution status: at most 5 (the literal statuses Identity assigns)"
    ),
    // NEW in repair-04 (M1 flag-and-audit), CHANGED in Phase 6 repair-08 (spark-engineer
    // repair-06 rejects unknown ER match paths). Rows = distinct (outcome, matchPath) pairs among
    // internal disagreements: outcome is a decoded core MatchOutcome other than ACCEPTED (at most
    // 3) and matchPath is one of the 4 ER match paths (Decoders.ErMatchPaths), so at most
    // 3 x 4 = 12 rows. The bound is now enforced, not assumed: Decoders.matchPath rejects any
    // other value as decode_failed, and this chain filters again with isin(KnownPaths) before the
    // groupBy. Tested by modules/spark/src/test/scala/scholarchain/spark/MatchPathRejectSpec.scala
    // (18 distinct bad values; at most 12 rows; fixed counter names).
    Allowed(
      "pipeline/Identity.scala",
      "internalDisagreements",
      """internalDisagreements.where(col("matchPath").isin(KnownPaths*)).groupBy("outcome", "matchPath").count().collect""",
      1,
      "one row per (non-ACCEPTED outcome, known match path): at most 3 x 4 = 12, enforced by isin(KnownPaths) and the decoder"
    ),
    // CHANGED in repair-04 (m7: one broadcast Hadoop configuration, hashing through `hash`).
    // `all` is the driver-side Vector of input file paths already listed on the driver, so the
    // collected rows are exactly one (path, hash) pair per input file: bounded by the input file
    // count the driver already holds, never by record or graph size.
    // NIT-A re-check (Phase 7 repair round, test-engineer, after spark-engineer repair-02 NIT-3):
    // `compute` now takes `listed: Vector[Listed]`, the Right of `InputDigests.list(conf, inputs,
    // maxFiles)`, and `all = listed.flatMap(_._3).distinct`. `list` stops listing at the first
    // file past `maxInputFiles` (SparkJobSettings, in [1, 100000]) and returns a Left instead
    // (exit 2, before the run ID exists), so the bound is now a HARD per-run bound:
    // all.size <= maxInputFiles. Same receiver, chain and count; the pin stands, and the bound is
    // tested end to end in tests/integration SparkPipelineAdversarialSpec ("maxInputFiles").
    Allowed(
      "pipeline/InputDigests.scala",
      "spark.sparkContext",
      """spark.sparkContext.parallelize(all, math.max(1, math.min(parallelism, all.size))).map(f => hash(f)).collect""",
      1,
      "one (path, hash) pair per input file in the driver-side list `all`, at most maxInputFiles"
    ),
    Allowed(
      "pipeline/PathStage.scala",
      "results",
      """results.groupBy("status").count().collect""",
      1,
      "one row per path status: at most 5 (FOUND, DEPTH_EXCEEDED, NOT_IN_WINDOW, NOT_CONNECTED, UNKNOWN_ENDPOINT)"
    ),
    Allowed(
      "pipeline/RunReport.scala",
      "analytics.windowSummary",
      """analytics.windowSummary.orderBy("startYear", "endYear").collect""",
      1,
      "one row per configured window"
    ),
    Allowed(
      "pipeline/RunReport.scala",
      "analytics.metrics",
      """analytics.metrics.groupBy("gk").agg(distAggs.head, distAggs.tail*).orderBy("gk").collect""",
      1,
      "metric distributions grouped by window: one row per configured window"
    ),
    Allowed(
      "pipeline/RunReport.scala",
      "analytics.communities",
      """analytics.communities.groupBy(col("gk"), bucket.as("sizeAtLeast")).agg(count(lit(1)).as("communities")).orderBy("gk", "sizeAtLeast").collect""",
      1,
      "log2 size buckets per window: windows x log2(largest community size)"
    ),
    Allowed(
      "pipeline/RunReport.scala",
      "analytics.components",
      """analytics.components.groupBy(col("gk"), bucket.as("sizeAtLeast")).agg(count(lit(1)).as("components")).orderBy("gk", "sizeAtLeast").collect""",
      1,
      "log2 size buckets per window: windows x log2(largest component size)"
    ),
    Allowed(
      "pipeline/RunReport.scala",
      "paths.results",
      """paths.results.select("queryId", "gk", "status", "length", "pathId").orderBy("queryId", "gk").collect""",
      1,
      "configured benchmark queries x configured windows"
    ),
    Allowed(
      "pipeline/RunReport.scala",
      "paths.lengthEstimates",
      """paths.lengthEstimates.orderBy("gk").collect""",
      1,
      "one row per configured window"
    ),
    Allowed(
      "pipeline/Summaries.scala",
      "out",
      """out.groupBy("documentType").count().collect""",
      1,
      "one row per document type: at most 5 (the literal document types Summaries writes)"
    ),
    // NEW in Phase 15 change set 1 (spark-engineer spark-k1; reviewed by test-engineer test-t2).
    // RunStats.write (run/run-stats.json): `graph.windows` is the window frame (one row per
    // configured window, at most core graph.max_windows, ceiling 1024), left-joined to a groupBy
    // on gk (unique) and to windowSummary (one row per window); the left joins add no rows, so the
    // collected rows are exactly one per configured window.
    Allowed(
      "pipeline/RunStats.scala",
      "graph.windows",
      """graph.windows.join( edges.groupBy("gk").agg( count(lit(1)).as("edges"), sum("jointPublicationCount").cast("long").as("joint") ), Seq("gk"), "left" ).join(analytics.windowSummary.select("gk", "vertices"), Seq("gk"), "left").select( col("gk"), col("startYear"), col("endYear"), coalesce(col("edges"), lit(0L)).as("edges"), coalesce(col("joint"), lit(0L)).as("joint"), coalesce(col("vertices"), lit(0L)).as("vertices") ).orderBy("startYear", "endYear").collect""",
      1,
      "left joins onto the window frame add no rows: one row per configured window, at most core graph.max_windows"
    ),
    // RunStats.write: `val tables = ex.tables.toVector` is the exporter's driver-side list of
    // written tables (a Scala Vector, one entry per exported table, a fixed set); `find` returns an
    // Option and `Option.fold` maps one value. No Spark action runs.
    Allowed(
      "pipeline/RunStats.scala",
      "tables",
      """tables.find(_.name == "edges/coauthor").fold""",
      1,
      "tables is the Scala Vector ex.tables.toVector; find gives an Option, Option.fold maps one value; no action"
    ),
    // KnownNeighbours.write (run/known-neighbours.json). n = knownNeighbourCount is validated in
    // [0, KnownNeighbourCeiling = 200] by SparkJobSettings and `require(n >= 1)` here; the seed
    // frame is `.limit(n)`, so the seeds are at most 200 rows.
    Allowed(
      "pipeline/KnownNeighbours.scala",
      "seeds",
      """seeds.orderBy(col("s1").desc, col("s2").desc, col("researcherId").asc).collect""",
      1,
      "seeds is scores.orderBy(...).limit(n): at most knownNeighbourCount rows, ceiling 200 (SparkJobSettings.KnownNeighbourCeiling)"
    ),
    // One metrics row per (researcher, window) and the researcher set is left_semi-joined to the
    // seeds (at most 200): at most 200 x windows rows, windows at most graph.max_windows (1024).
    Allowed(
      "pipeline/KnownNeighbours.scala",
      "analytics.metrics",
      """analytics.metrics.join(seedIds, "researcherId", "left_semi").select( "researcherId", "gk", "publicationCount", "distinctCoauthorCount", "weightedDegree", "componentId", "communityId", "communitySize", "coreness" ).collect""",
      1,
      "metrics is unique per (researcherId, gk); left_semi to at most 200 seeds: at most 200 x configured windows rows"
    ),
    // Phase 15 test-t3 / test-t6: the top-k collects. `k = math.min(summaryTopK,
    // SummaryTopKCeiling)` with SparkJobSettings.SummaryTopKCeiling = 100 (also validated:
    // summaryTopK > 100 is rejected), and `rk <= k` per (gk, researcherId) partition over the
    // left_semi'd seeds (at most 200): at most 200 x windows (graph.max_windows <= 1024) x 100
    // rows. Since spark-k3 the PRODUCT is bounded too: EffectiveConfig.of refuses a run whose
    // knownNeighbourCount x windows x summaryTopK exceeds SparkJobSettings.KnownNeighbourRowCeiling
    // = 100000L (SparkJobSettings.scala:205, check at :605-610), so each collect holds at most
    // 100,000 rows.
    Allowed(
      "pipeline/KnownNeighbours.scala",
      "ends",
      """ends.withColumn( "rk", row_number().over( Window.partitionBy("gk", "researcherId").orderBy(col("joint").desc, col("coauthor")) ) ).where(col("rk") <= k).collect""",
      1,
      "rk <= k per (gk, seed), k clamped to SummaryTopKCeiling 100; knownNeighbourCount x windows x summaryTopK <= KnownNeighbourRowCeiling 100000 (EffectiveConfig.of): at most 100,000 rows"
    ),
    Allowed(
      "pipeline/KnownNeighbours.scala",
      "analytics.metricWorks",
      """analytics.metricWorks.select("gk", "researcherId", "workId").join(seedIds, "researcherId", "left_semi").join( identity.canonicalWorks.select(col("canonicalWorkId").as("workId"), col("topicIds")), "workId" ).select(col("gk"), col("researcherId"), explode(col("topicIds")).as("topicId")).join(topicNames, "topicId").groupBy("gk", "researcherId", "topicId", "topicName").agg(count(lit(1)).as("works")).withColumn( "rk", row_number().over( Window.partitionBy("gk", "researcherId").orderBy(col("works").desc, col("topicId")) ) ).where(col("rk") <= k).collect""",
      1,
      "rk <= k per (gk, seed), k clamped to SummaryTopKCeiling 100; knownNeighbourCount x windows x summaryTopK <= KnownNeighbourRowCeiling 100000 (EffectiveConfig.of): at most 100,000 rows"
    ),
    // One researcher-profile document per (researcher, window) (entityId, gk); left_semi to the
    // seeds: at most 200 x windows rows. A seed with no profile adds no row.
    Allowed(
      "pipeline/KnownNeighbours.scala",
      "summaries",
      """summaries.where(col("documentType") === "researcher-profile").join(seedIds.select(col("researcherId").as("entityId")), "entityId", "left_semi").select("entityId", "gk", "summaryId").collect""",
      1,
      "at most one researcher-profile summary per (seed, window): at most 200 x configured windows rows"
    ),
    // `profileIds` is the Scala Map built from the collect above; Map.get gives an Option and
    // Option.fold maps one value (a JSON cell). Not a Spark action. (No `not an action:` prefix:
    // the receiver `profileIds` has no explicit Either/Option type, so the n4 mechanical rule
    // would reject it.)
    Allowed(
      "pipeline/KnownNeighbours.scala",
      "profileIds",
      "profileIds.get(( id, gk )).fold",
      1,
      "profileIds is a Scala Map[(String, String), String]; Map.get gives an Option, Option.fold maps one value; no action"
    ),
    // Summaries.recordCapCounts: `selections` and `caps` are Scala Maps keyed by the at most 5
    // document types; Map.get gives an Option and Option.fold maps one value into a JSON cell.
    Allowed(
      "pipeline/Summaries.scala",
      "selections",
      "selections.get(t).fold",
      1,
      "selections is a Scala Map[String, SemanticCap.Selection] (at most 5 document types); Option.fold maps one value; no action"
    ),
    Allowed(
      "pipeline/Summaries.scala",
      "caps",
      "caps.get(t).fold",
      1,
      "caps is a Scala Map[String, Int] (at most 5 document types, validated by SparkJobSettings); Option.fold maps one value; no action"
    ),
    // NEW in repair-12 (review-report-05 MIN-B: `fold` is now a receiver-typed collecting name).
    // None of the entries below is a driver collection. Each receiver is the `Either` that a core
    // ID or validation function returns, and the type rule cannot prove it is a Scala value, so
    // the call fails closed and is listed here after review. `Either.fold` maps one Left or Right
    // to one value. In Udfs it runs inside a UDF's `call` on one row's inputs. No Spark action
    // runs, and no data reaches the driver. Each core signature was checked against
    // modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala.
    Allowed(
      "common/Udfs.scala",
      "CanonicalOrder",
      "CanonicalOrder.pair(x, y).fold",
      1,
      "not an action: core CanonicalOrder.pair returns Either[String, (String, String)]; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "CoauthorEdgeId",
      "CoauthorEdgeId.of(a, b, YearWindow(start.intValue, end.intValue), policy).fold",
      1,
      "not an action: core CoauthorEdgeId.of returns an Either; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "GraphEdgeId",
      "GraphEdgeId.of(t, from, to, policy, seq(evidence)).fold",
      1,
      "not an action: core GraphEdgeId.of returns an Either; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "ChunkId",
      "ChunkId.of(entity, formatVersion, docType, None, hash).fold",
      1,
      "not an action: core ChunkId.of returns an Either; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "ResearcherAnchor",
      "ResearcherAnchor.choose(raw(keys), raw(mentions)).fold",
      1,
      "not an action: core ResearcherAnchor.choose returns an Either; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "ResearcherId",
      "ResearcherId.ofCluster(policy, raw(keys), raw(mentions)).fold",
      1,
      "not an action: core ResearcherId.ofCluster returns an Either; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "ResearcherId",
      "ResearcherId.unlinked(policy, mentionId).fold",
      1,
      "not an action: core ResearcherId.unlinked returns Either[String, String]; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "ComponentId",
      "ComponentId.of(window(start, end), policy, seed).fold",
      1,
      "not an action: core ComponentId.of returns an Either; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "CommunityId",
      "CommunityId.of(window(start, end), policy, metric, label).fold",
      1,
      "not an action: core CommunityId.of returns an Either; Either.fold per UDF row"
    ),
    Allowed(
      "common/Udfs.scala",
      "PathId",
      "PathId.of(window(start, end), policy, raw(nodes)).fold",
      1,
      "not an action: core PathId.of returns an Either; Either.fold per UDF row"
    ),
    // CoreValidation.check: `val r: Either[Vector[ValidationError], Any] = kind match ...` is the
    // result of decoding ONE JSON string (WireCodec.decode); `r.fold(errs, _ => null)`.
    Allowed(
      "io/Decoders.scala",
      "r",
      "r.fold",
      1,
      "not an action: r is the explicitly typed Either[Vector[ValidationError], Any] of one decode"
    )
  )

  /** Phase 6 repair-10 (review-report-04 MAJ-1, human decision 1): every call in
    * modules/spark/src/main that the type rule excludes as "proven Scala collection or String" is
    * pinned here by (file, receiver, exact chain, count), with the reviewer's reason. Checked both
    * ways like the allowlist: an exclusion not listed here fails, an entry that matches no
    * exclusion fails (stale), counts and per-file totals must match. The type rule is a filter, not
    * a proof; this list is the control. Each reason below was checked against the source.
    *
    * Accepted residual risk (review-report-05 NIT-A, D-03 item 2): an entry here still passes if
    * its receiver changes meaning while file, receiver, chain and count stay identical. Whenever
    * one of the pinned files changes, re-check its entries below against the new source. The pinned
    * files are io/Decoders.scala, pipeline/RunReport.scala, pipeline/RunContext.scala,
    * config/SparkJobSettings.scala, pipeline/Anchors.scala, pipeline/Export.scala,
    * pipeline/KnownNeighbours.scala and pipeline/Summaries.scala. The NIT-C test shows the
    * boundary: a second, colliding call is caught ("found 2, listed 1").
    */
  private val excluded: Vector[Pin] = Vector(
    // Decoders.matchPath: `case Some(ujson.Str(v)) =>` binds v to ujson.Str's only field,
    // `value: String`; `v.take(MaxEchoedValue)` is StringOps.take on that String (echo cap of an
    // unknown matchPath value). No other `v` is in scope in that case body.
    Pin(
      "io/Decoders.scala",
      "v",
      "v.take",
      1,
      "v is the String bound by `case Some(ujson.Str(v))` in matchPath; StringOps.take"
    ),
    // RunReport.rowJson: `r: Row` is ONE row already on the driver; `r.schema.fieldNames` is a
    // Scala Array[String] of column names, `.toIndexedSeq.zipWithIndex` a Scala IndexedSeq;
    // `.collect { case ... }` is the Scala partial-function map over the field names.
    Pin(
      "pipeline/RunReport.scala",
      "r.schema.fieldNames.toIndexedSeq.zipWithIndex",
      "r.schema.fieldNames.toIndexedSeq.zipWithIndex.collect",
      1,
      "field names of one driver-side Row: Array[String].toIndexedSeq, Scala collect"
    ),
    // RunReport: `val metricCols = Seq(...)` and `val distAggs = metricCols.flatMap(...)` is a
    // Scala Seq[Column] of aggregate expressions; `.head` / `.tail` split it into the varargs of
    // `agg(first, rest*)`. No data moves.
    Pin(
      "pipeline/RunReport.scala",
      "distAggs",
      "distAggs.head",
      1,
      "distAggs is a Scala Seq[Column] (metricCols.flatMap over a Seq literal); agg's first argument"
    ),
    Pin(
      "pipeline/RunReport.scala",
      "distAggs",
      "distAggs.tail",
      1,
      "distAggs is a Scala Seq[Column] (metricCols.flatMap over a Seq literal); agg's varargs rest"
    ),
    // RunContext.toJson: `val s = snapshot()` with `def snapshot(): Vector[StageRow]` (stage
    // metrics held by the listener); `sortBy` keeps a Vector; `.take(limit)` is Vector.take.
    Pin(
      "pipeline/RunContext.scala",
      "s",
      "s.sortBy(r => (-(r.shuffleReadBytes + r.shuffleWriteBytes), r.stageId)).take",
      1,
      "s = snapshot(): Vector[StageRow], sortBy keeps a Vector; Vector.take(limit)"
    ),
    // NEW in Phase 15 change set 1 (reviewed by test-engineer test-t2). RunContext.durationJson:
    // `val s = snapshot()` with `def snapshot(): Vector[StageRow]` (stage rows held by the
    // listener); `sortBy` keeps a Vector; `.take(limit)` is Vector.take, limit defaulting to
    // StageMetricsListener.StageListLimit. Same shape as toJson above.
    Pin(
      "pipeline/RunContext.scala",
      "s",
      "s.sortBy(r => (-r.durationMs, r.stageId)).take",
      1,
      "s = snapshot(): Vector[StageRow], sortBy keeps a Vector; Vector.take(StageListLimit)"
    ),
    // KnownNeighbours.write, `def str(r: Row, c: String)`: `r` is ONE Row already on the driver;
    // `Option(r.getAs[String](c))` is a Scala Option over one cell; Option.fold maps it to JSON.
    Pin(
      "pipeline/KnownNeighbours.scala",
      "<expr>",
      "Option(r.getAs[String](c)).fold",
      1,
      "Option over one driver-side Row cell; Option.fold maps one value"
    ),
    // Summaries.run: `profileSel`, `communitySel`, `pathSel`, `paperSel` and `topicSel` are the
    // results of the local `def cap(...): Option[SemanticCap.Selection]`. Each `xSel.fold(a)(b)`
    // picks one DataFrame PLAN (the uncapped frame or its restriction): it builds a query plan and
    // moves no row. Counts: profileSel 2 (restrict, keptResearchers), paperSel 2 (restrict,
    // keptPapers), the others 1.
    Pin(
      "pipeline/Summaries.scala",
      "profileSel",
      "profileSel.fold",
      2,
      "Option[SemanticCap.Selection] from cap(); Option.fold picks a DataFrame plan, no row moves"
    ),
    Pin(
      "pipeline/Summaries.scala",
      "communitySel",
      "communitySel.fold",
      1,
      "Option[SemanticCap.Selection] from cap(); Option.fold picks a DataFrame plan, no row moves"
    ),
    Pin(
      "pipeline/Summaries.scala",
      "pathSel",
      "pathSel.fold",
      1,
      "Option[SemanticCap.Selection] from cap(); Option.fold picks a DataFrame plan, no row moves"
    ),
    Pin(
      "pipeline/Summaries.scala",
      "paperSel",
      "paperSel.fold",
      2,
      "Option[SemanticCap.Selection] from cap(); Option.fold picks a DataFrame plan, no row moves"
    ),
    Pin(
      "pipeline/Summaries.scala",
      "topicSel",
      "topicSel.fold",
      1,
      "Option[SemanticCap.Selection] from cap(); Option.fold picks a DataFrame plan, no row moves"
    ),
    // SparkJobSettings.EffectiveConfig.of: `Vector(g, b, q)` is a Scala Vector of three Eithers
    // (config section results); `.collect { case Left(es) => es }` is the Scala partial map.
    // NIT-A re-check (Phase 7 Step 1b, test-engineer): EffectiveConfig.of now also reads the run
    // scope (`val scope = Settings.runScope(values).left.map(fmt)`), but `scope` is NOT in this
    // Vector: its errors come from a `scope match` into `scopeErrs`, appended after `.flatten`.
    // `Vector(g, b, q)` is still exactly the graph, bridge and query-bounds Eithers (all
    // `Either[Vector[String], _]` from core Settings), so the pin and its count of 1 stand.
    // NIT-A re-check (Phase 7 repair round, after spark-engineer repair-02): EffectiveConfig.of
    // now also runs the core value check over every key (`Settings.checkAllValues(values) match`
    // into `hygieneErrs`). Like the scope, it sits OUTSIDE `Vector(g, b, q)`: the expression is
    // `(Vector(g, b, q).collect { case Left(es) => es }.flatten ++ scopeErrs ++ hygieneErrs)
    // .distinct`, and `distinct` is not a collecting name. SparkJobSettings.validate's new limit
    // checks add no collecting call. The pin and its count of 1 stand.
    Pin(
      "config/SparkJobSettings.scala",
      "<expr>",
      "Vector(g, b, q).collect",
      1,
      "Vector(...) constructor of three config Eithers; Scala collect"
    ),
    // NEW in repair-12 (review-report-05 MIN-B: `reduce` and `fold` are now receiver-typed
    // collecting names).
    // Anchors.nonAnchored: `def nonAnchored(sources: Seq[(DataFrame, String)])`; `sources.map`
    // keeps a Scala Seq[DataFrame] (one projection per (frame, column) pair given by the caller);
    // `.reduce(_.unionByName(_))` is Scala Seq.reduce, building ONE union plan on the driver. It
    // is not Dataset.reduce or RDD.reduce, and no data moves.
    Pin(
      "pipeline/Anchors.scala",
      "sources",
      """sources.map { (df, c) => df.schema(c).dataType match case _: org.apache.spark.sql.types.ArrayType => df.select(explode(col(c)).as("id")) case _ => df.select(col(c).as("id")) }.reduce""",
      1,
      "sources is a Scala Seq[(DataFrame, String)] parameter; Seq.reduce(_.unionByName(_)) unions plans, not an action"
    ),
    // Decoders (ER decision encoding): `def opt(x: Option[String]): ujson.Value =
    // x.fold(ujson.Null)(ujson.Str(_))`, Option.fold on one driver- or row-local value.
    Pin(
      "io/Decoders.scala",
      "x",
      "x.fold",
      1,
      "x is the Option[String] parameter of the local def opt; Option.fold"
    ),
    // Export.toJson: `def opt(o: Option[String]): ujson.Value = o.fold(ujson.Null)(ujson.Str(_))`.
    Pin(
      "pipeline/Export.scala",
      "o",
      "o.fold",
      1,
      "o is the Option[String] parameter of the local def opt; Option.fold"
    ),
    // RunContext.provenance: `policy: Option[String]` parameter;
    // `policy.fold(lit(null).cast("string"))(lit(_))` picks one Column expression. No data moves.
    Pin(
      "pipeline/RunContext.scala",
      "policy",
      "policy.fold",
      1,
      "policy is the Option[String] parameter of provenance; Option.fold to a literal Column"
    )
  )

  private lazy val sources: Vector[(String, String)] =
    val s = Files.walk(mainRoot)
    try
      s.iterator.asScala.filter(_.toString.endsWith(".scala")).toVector.sortBy(_.toString).map {
        p =>
          mainRoot.relativize(p).toString.replace('\\', '/') ->
            new String(Files.readAllBytes(p), UTF_8).replace("\r\n", "\n")
      }
    finally s.close()

  private lazy val calls: Vector[Call] = sources.flatMap((f, src) => scan(f, src))
  private lazy val driverCalls: Vector[Call] = calls.filterNot(_.scalaCollection)
  private lazy val provenCalls: Vector[Call] = calls.filter(_.scalaCollection)

  test("every driver-side collection in modules/spark/src/main is allowlisted as bounded") {
    assert(sources.nonEmpty, s"no source found under $mainRoot")
    assert(driverCalls.nonEmpty, "the scan found no driver collection at all")
    val unexpected = driverCalls.filterNot(c => allowed.exists(covers(_, c)))
    assert(
      unexpected.isEmpty,
      unexpected.map(show).mkString("unreviewed driver collection: ", "; ", "")
    )
    // Each entry occurs exactly `count` times in its file (a stale entry would hide a moved call,
    // a second copy of an allowed chain is a new, unreviewed call).
    allowed.foreach { a =>
      val n = driverCalls.count(covers(a, _))
      assert(
        n == a.count,
        s"${a.file} [${a.receiver}] ${a.chain}: found $n, allowed ${a.count} (${a.why})"
      )
    }
    // Count per file: the file's driver collections are exactly its allowlisted ones.
    driverCalls.groupBy(_.file).foreach { (f, cs) =>
      val expected = allowed.filter(a => fileMatches(f, a.file)).map(_.count).sum
      assert(cs.size == expected, s"$f: ${cs.size} driver collections, $expected allowlisted")
    }
  }

  test(
    "every call excluded as proven Scala in modules/spark/src/main is pinned and reviewed (MAJ-1)"
  ) {
    assert(provenCalls.nonEmpty, "the scan excluded nothing; the pinned list would be all stale")
    val problems = checkPinned(provenCalls, excluded, "proven-Scala exclusion")
    assert(problems.isEmpty, problems.mkString("; "))
    // The whole production audit (both lists) is clean, and the two lists are exactly the scan.
    assert(audit(calls, allowed, excluded).isEmpty, audit(calls, allowed, excluded).mkString("; "))
    assert(calls.size == allowed.map(_.count).sum + excluded.map(_.count).sum, calls.map(show))
  }

  // ------------------------------------------------------------------ Phase 7: n4 (non-actions)

  private val NotAnAction = "not an action:"

  /** Top-level objects of core's StableIds.scala (the core ID functions a receiver may name). */
  private lazy val coreIdObjects: Set[String] =
    val p = MrFixture.repoRoot.resolve(
      "modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala"
    )
    val src = new String(Files.readAllBytes(p), UTF_8)
    """(?m)^object (\w+)""".r.findAllMatchIn(src).map(_.group(1)).toSet

  /** review-report-06 n4: the mechanical rule for allowlist entries whose reason starts with
    * `not an action:`. Each must call `fold` (Either.fold or Option.fold, which map one value) on a
    * receiver that is EITHER a core ID object (a top-level object of core StableIds.scala, imported
    * from `scholarchain.core.ids` and not redeclared in that file) whose chain starts with that
    * object, OR a name declared in that file with an explicit `Either[` or `Option[` type. An RDD
    * `fold` (a real action) or any other method can then not hide under the prefix.
    */
  def nonActionProblems(
      entries: Vector[Pin],
      coreObjects: Set[String],
      sourceOf: String => Option[String]
  ): Vector[String] =
    entries.filter(_.why.startsWith(NotAnAction)).flatMap { p =>
      val src = sourceOf(p.file).getOrElse("")
      val name = java.util.regex.Pattern.quote(p.receiver)
      val core = coreObjects.contains(p.receiver) && p.chain.startsWith(p.receiver + ".") &&
        src.contains("import scholarchain.core.ids") &&
        !s"""(?m)^\\s*(?:private\\s+)?(?:object|class|val|def)\\s+$name\\b""".r.findFirstIn(src)
          .isDefined
      val typed =
        s"""\\b$name\\s*:\\s*(?:Either|Option)\\[""".r.findFirstIn(src).isDefined
      Vector(
        Option.when(sourceOf(p.file).isEmpty)(s"${p.file}: no such source"),
        Option.when(
          !p.chain.endsWith(".fold")
        )(s"${p.file} [${p.receiver}] ${p.chain}: not a fold"),
        Option.when(!core && !typed)(
          s"${p.file} [${p.receiver}] ${p.chain}: receiver is neither a core ID object nor " +
            "explicitly typed Either or Option"
        )
      ).flatten
    }

  private def sourceOf(file: String): Option[String] =
    sources.find((f, _) => fileMatches(f, file)).map(_._2)

  test("n4: every `not an action:` allowlist entry is an Either or Option fold (mechanical rule)") {
    val marked = allowed.filter(_.why.startsWith(NotAnAction))
    // The Phase 6 repair-12 entries: nine core-ID folds in Udfs.scala and the typed `r` in
    // Decoders.scala. A new entry is checked by the same rule.
    assert(marked.size == 11, marked.map(_.chain))
    assert(coreIdObjects.contains("ChunkId") && coreIdObjects.contains("CanonicalOrder"))
    val problems = nonActionProblems(allowed, coreIdObjects, sourceOf)
    assert(problems.isEmpty, problems.mkString("; "))
  }

  test("n4: the non-action rule rejects an RDD fold, another method, and an untyped receiver") {
    val src = Map(
      "pipeline/X.scala" -> (
        "import scholarchain.core.ids.*\nobject X:\n" +
          "  def f(rows: RDD[Int], e: Either[String, Int]) =\n" +
          "    rows.fold(0)(_ + _); e.fold(_ => 0, identity); ChunkId.of(a).collect\n"
      ),
      "pipeline/Shadow.scala" ->
        "import scholarchain.core.ids.*\nobject ChunkId:\n  def of(x: Any): Any = x\n"
    )
    def why(s: String) = s"$NotAnAction probe $s"
    val entries = Vector(
      Pin("pipeline/X.scala", "rows", "rows.fold", 1, why("RDD fold")),
      Pin("pipeline/X.scala", "e", "e.fold", 1, why("typed Either")),
      Pin("pipeline/X.scala", "ChunkId", "ChunkId.of(a).collect", 1, why("collect")),
      Pin("pipeline/X.scala", "ChunkId", "ChunkId.of(a).fold", 1, why("core object")),
      Pin("pipeline/Shadow.scala", "ChunkId", "ChunkId.of(a).fold", 1, why("shadowed object")),
      Pin("pipeline/Missing.scala", "e", "e.fold", 1, why("no file")),
      Pin("pipeline/X.scala", "rows", "rows.fold", 1, "bounded: a reason without the prefix")
    )
    val got = nonActionProblems(entries, Set("ChunkId"), src.get)
    assert(
      got == Vector(
        "pipeline/X.scala [rows] rows.fold: receiver is neither a core ID object nor explicitly " +
          "typed Either or Option",
        "pipeline/X.scala [ChunkId] ChunkId.of(a).collect: not a fold",
        "pipeline/Shadow.scala [ChunkId] ChunkId.of(a).fold: receiver is neither a core ID " +
          "object nor explicitly typed Either or Option",
        "pipeline/Missing.scala: no such source",
        "pipeline/Missing.scala [e] e.fold: receiver is neither a core ID object nor explicitly " +
          "typed Either or Option"
      ),
      got
    )
  }

  test("RunContext.scala `.take(limit)` is excluded by type context: its receiver is a Vector") {
    val take = calls.filter(c => c.file.endsWith("pipeline/RunContext.scala") && c.method == "take")
    // two: toJson and (Phase 15) durationJson, both over `val s = snapshot()`
    assert(take.size == 2, take.map(show))
    // `s` is `val s = snapshot()` and `def snapshot(): Vector[StageRow]`; `sortBy` keeps a Vector.
    take.foreach { t =>
      assert(t.receiver == "s" && t.chain.startsWith("s.sortBy("), show(t))
      assert(t.scalaCollection, show(t))
    }
  }

  test("no unbounded driver transfer API is used anywhere in modules/spark/src/main") {
    val hits = sources.flatMap((f, src) => forbidden(f, src))
    assert(hits.isEmpty, hits.mkString("; "))
  }

  /** Reviewed imports from a value (see `DriverCollectionScan.PackageRoots`). Empty: no Spark main
    * source imports or exports the members of a value. A new one fails until it is reviewed and
    * listed here as its exact `file:line: import <selector>` text.
    */
  private val reviewedValueImports: Vector[String] = Vector.empty

  test("MIN-B: no unreviewed import or export from a value in modules/spark/src/main") {
    val found = sources.flatMap((f, src) => valueImports(f, src))
    assert(found == reviewedValueImports, found.mkString("; "))
  }

  test(
    "MIN-B: Anchors.scala `.reduce(_.unionByName(_))` is excluded: its receiver is a Scala Seq"
  ) {
    val r = calls.filter(c => c.file.endsWith("pipeline/Anchors.scala") && c.method == "reduce")
    assert(r.size == 1, r.map(show))
    // `def nonAnchored(sources: Seq[(DataFrame, String)])`; `map` keeps a Seq; Seq.reduce unions
    // the per-column DataFrames into one plan on the driver. No data moves.
    assert(r.head.receiver == "sources", show(r.head))
    assert(r.head.chain.startsWith("sources.map { (df, c) =>"), show(r.head))
    assert(r.head.chain.endsWith("}.reduce"), show(r.head))
    assert(r.head.scalaCollection, show(r.head))
    assert(excluded.exists(covers(_, r.head)), show(r.head))
  }

  test("graph algorithms collect nothing: only counts and emptiness checks reach the driver") {
    val algo = driverCalls.filter(_.file == "scholarchain/spark/graph/Algorithms.scala")
    assert(sources.exists(_._1 == "scholarchain/spark/graph/Algorithms.scala"))
    assert(algo.isEmpty, algo.map(show).mkString("; "))
  }

  // ------------------------------------------------------------------ detector self-tests

  private val synthetic: String =
    """package x
      |
      |import org.apache.spark.sql.{DataFrame, SparkSession}
      |
      |object Probe:
      |  def snapshot(): Vector[Int] = Vector(3, 1, 2)
      |
      |  def run(spark: SparkSession, df: DataFrame, limit: Int): Unit =
      |    val a = df.take(5)
      |    val b = df.collect()
      |    val c = df.first()
      |    val d = df.collect
      |    val e = df
      |      .where("x > 1")
      |      .select("x")
      |      .collect()
      |    val f = df.head
      |    val g = spark.read.parquet("p").tail(3)
      |    val h = Vector(df).head.collect()
      |    val rows = df.take(3).toVector
      |    val i = rows.head
      |    // df.collect() in a comment is not a call
      |    val j = "df.collect() in a string is not a call"
      |    val s = snapshot()
      |    val listed = s.sortBy(x => -x)
      |      .take(limit).sortBy(identity)
      |    val k = Vector(1, 2).collect { case v if v > 1 => v }
      |    val l = Seq.empty[Int].take(1)
      |    val m = s"${df.first()} interpolated code is code"
      |    val t = df
      |    val n = t.take(1)
      |""".stripMargin

  private lazy val probe: Vector[Call] = scan("Probe.scala", synthetic)

  test("detector: Dataset take, collect, first, head, tail are caught with and without parens") {
    val caught = probe.filterNot(_.scalaCollection).map(c => (c.line, c.method)).toSet
    assert(caught.contains((9, "take")), probe.map(show)) // df.take(5)
    assert(caught.contains((10, "collect")), probe.map(show)) // df.collect()
    assert(caught.contains((11, "first")), probe.map(show)) // df.first()
    assert(caught.contains((12, "collect")), probe.map(show)) // df.collect (auto-application)
    assert(caught.contains((17, "head")), probe.map(show)) // df.head
    assert(caught.contains((18, "tail")), probe.map(show)) // spark.read.parquet(...).tail(3)
    assert(caught.contains((20, "take")), probe.map(show)) // df.take(3).toVector
    assert(caught.contains((29, "first")), probe.map(show)) // inside ${...}
    assert(caught.contains((31, "take")), probe.map(show)) // t is a DataFrame alias
  }

  test(
    "detector: a Dataset collect whose chain is split across lines is caught with its receiver"
  ) {
    val c = probe.find(_.line == 16).getOrElse(fail(probe.map(show).mkString("; ")))
    assert(c.method == "collect" && !c.scalaCollection, show(c))
    assert(c.receiver == "df", show(c))
    assert(c.chain == """df.where("x > 1").select("x").collect""", show(c))
  }

  test("detector: an element taken out of a Scala collection is not a proven collection") {
    val c = probe.filter(x => x.line == 19 && x.method == "collect")
    assert(c.size == 1 && !c.head.scalaCollection, c.map(show)) // Vector(df).head.collect()
  }

  test("detector: proven Scala collections, comments, and strings are not driver collections") {
    val excluded = probe.filter(_.scalaCollection).map(c => (c.line, c.method)).toSet
    assert(
      excluded == Set(
        (19, "head"), // Vector(df).head: the receiver is a Vector constructor
        (21, "head"), // rows = df.take(3).toVector
        (26, "take"), // s = snapshot(): Vector[Int], then sortBy (split across lines)
        (27, "collect"), // Vector(1, 2).collect { ... }
        (28, "take") // Seq.empty[Int].take(1)
      ),
      probe.map(show)
    )
    assert(!probe.exists(c => c.line == 22 || c.line == 23), probe.map(show))
    // Everything else the scan saw is a driver collection: nothing silently disappears.
    assert(probe.size == excluded.size + 11, probe.map(show))
  }

  // ------------------------------------------------------------------ repair-08: pattern bindings

  test("Decoders.scala `v.take(...)` is excluded by type context: `v` is bound by ujson.Str") {
    val take = calls.filter(c => c.file.endsWith("io/Decoders.scala") && c.method == "take")
    assert(take.size == 1, take.map(show))
    // `case Some(ujson.Str(v)) =>` binds `v: String` (ujson.Str is `case class Str(value: String)`).
    assert(take.head.receiver == "v" && take.head.chain == "v.take", show(take.head))
    assert(take.head.scalaCollection, show(take.head))
  }

  /** The `Decoders.scala:62` shape, `if v.<size> > Max then v.take(Max) ... else ...`, with `v`
    * bound in different ways. Not compiled: it is scanner input only. Every case uses the same
    * constant name as production (`MaxEchoedValue`), so no exclusion can come from the constant.
    */
  private val echoSynthetic: String =
    """package y
      |
      |import org.apache.spark.rdd.RDD
      |import org.apache.spark.sql.{Dataset, Row}
      |
      |object EchoProbe:
      |  private val MaxEchoedValue = 200
      |
      |  def str(o: ujson.Obj): Either[String, String] =
      |    o.value.get("p") match
      |      case Some(ujson.Str(v)) =>
      |        val shown = if v.length > MaxEchoedValue then v.take(MaxEchoedValue) + "..." else v
      |        Left(shown)
      |      case _ => Left("none")
      |
      |  def ds(v: Dataset[Row]): Any =
      |    val shown = if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[Row]
      |    shown
      |
      |  def rdd(n: Int): Any =
      |    val v: RDD[String] = null
      |    val shown = if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[String]
      |    shown
      |
      |  def opt(o: Option[Dataset[Row]]): Any =
      |    o match
      |      case Some(v) => if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[Row]
      |      case None => ()
      |
      |  def other(o: Any): Any =
      |    o match
      |      case Wrapper(v) => if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[Row]
      |      case _ => ()
      |
      |  def shadow(o: ujson.Obj, d: Dataset[Row]): Any =
      |    o.value.get("p") match
      |      case Some(ujson.Str(v)) =>
      |        val v = d
      |        if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[Row]
      |      case _ => ()
      |
      |  def expr(v: Dataset[Row]): Any =
      |    val j = ujson.Str(v)
      |    if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[Row]
      |
      |  def guard(o: Any, v: Dataset[Row]): Any =
      |    o match
      |      case _ if ujson.Str(v) != null => if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[Row]
      |      case _ => ()
      |
      |  def unqualified(o: Any): Any =
      |    o match
      |      case Str(v) => if v.count() > MaxEchoedValue then v.take(MaxEchoedValue) else Array.empty[Row]
      |      case _ => ()
      |""".stripMargin

  private lazy val echo: Vector[Call] = scan("EchoProbe.scala", echoSynthetic)

  test("detector: a String bound by `case Some(ujson.Str(v)) =>` is excluded (Decoders shape)") {
    val c = echo.filter(_.line == 12)
    assert(c.size == 1, echo.map(show))
    assert(
      c.head.method == "take" && c.head.receiver == "v" && c.head.chain == "v.take",
      show(c.head)
    )
    assert(c.head.scalaCollection, show(c.head))
  }

  test("detector: Dataset/RDD `v.take(MaxEchoedValue)` in the Decoders shape is still caught") {
    val takes = echo.filter(_.method == "take")
    val caught = takes.filterNot(_.scalaCollection).map(_.line).toSet
    assert(caught.contains(17), echo.map(show)) // v: Dataset[Row] parameter
    assert(caught.contains(22), echo.map(show)) // val v: RDD[String]
    assert(caught.contains(27), echo.map(show)) // case Some(v): binding of unknown type
    assert(caught.contains(32), echo.map(show)) // case Wrapper(v): extractor of unknown field type
    assert(caught.contains(39), echo.map(show)) // nearer `val v = d` (Dataset) shadows ujson.Str(v)
    assert(caught.contains(44), echo.map(show)) // ujson.Str(v) as an expression proves nothing
    assert(caught.contains(48), echo.map(show)) // ujson.Str(v) inside a case guard proves nothing
    assert(caught.contains(53), echo.map(show)) // unqualified Str(v) is not the known extractor
    // Exactly one take in the whole probe is excluded: the proven String on line 12.
    assert(takes.size == 9, echo.map(show))
    assert(takes.filter(_.scalaCollection).map(_.line) == Vector(12), echo.map(show))
    assert(echo.forall(_.method == "take"), echo.map(show))
  }

  // ------------------------------------------------------------------ repair-10: MAJ-1 probes
  //
  // review-report-04 section 6.2, counter-examples 1-3. Each source holds a real Dataset action
  // that the scope-blind type rule wrongly marks as a Scala collection. The precondition assertion
  // documents that misclassification; the point of each test is that the pinned exclusion list
  // (and the full audit with the production allowlist) still FAILS on it. Scanner input only.

  private def lineWith(src: String, text: String): Int =
    val i = src.linesIterator.indexWhere(_.contains(text))
    assert(i >= 0, s"probe source has no line containing $text")
    i + 1

  private def assertPinnedListCatches(file: String, src: String, marker: String, method: String) =
    val cs = scan(file, src)
    val line = lineWith(src, marker)
    val hit = cs.filter(c => c.line == line && c.method == method)
    assert(hit.size == 1, cs.map(show))
    // Precondition (MAJ-1): the type rule wrongly excludes this Dataset action as Scala.
    assert(hit.head.scalaCollection, show(hit.head))
    // The pinned exclusion list does not cover it, so the check fails, naming the call.
    val pinned = checkPinned(cs.filter(_.scalaCollection), excluded, "proven-Scala exclusion")
    assert(pinned.contains(s"unreviewed proven-Scala exclusion: ${show(hit.head)}"), pinned)
    // And the full audit (both production lists) fails on the same call.
    val all = audit(cs, allowed, excluded)
    assert(all.contains(s"unreviewed proven-Scala exclusion: ${show(hit.head)}"), all)

  private val leakCaseBinding: String =
    """package z
      |
      |import org.apache.spark.sql.{Dataset, Row}
      |
      |object Leak1:
      |  def f(v: Dataset[Row], o: ujson.Value): Array[Row] =
      |    o match
      |      case ujson.Str(v) => println(v.length)
      |      case _ => ()
      |    v.take(1000000)
      |""".stripMargin

  private val leakAcrossMethods: String =
    """package z
      |
      |import org.apache.spark.sql.{DataFrame, Row, SparkSession}
      |
      |object Stage:
      |  private lazy val rows: DataFrame = SparkSession.active.table("edges")
      |  private def parse(o: ujson.Obj) = o.value.get("p") match
      |    case Some(ujson.Str(rows)) => rows.trim
      |    case _ => ""
      |  def run(): Array[Row] = rows.collect()
      |""".stripMargin

  private val leakForwardReference: String =
    """package z
      |
      |import org.apache.spark.sql.{DataFrame, Row, SparkSession}
      |
      |object Fwd:
      |  def a(): Int =
      |    val df = Vector(1, 2)
      |    df.size
      |  def run(): Array[Row] = df.collect()
      |  lazy val df: DataFrame = SparkSession.active.table("edges")
      |""".stripMargin

  test("MAJ-1 counter-example 1: a `case ujson.Str(v)` binding leaking past its case body") {
    assertPinnedListCatches("z/Leak1.scala", leakCaseBinding, "v.take(1000000)", "take")
    // The review's literal text has `println(v)` in the case body. There the generic untyped rule
    // happens to see `(v)` as a later binding of unknown type, so the call stays a driver
    // collection; the probe above uses `println(v.length)` so that the type rule really does
    // exclude it. Either way the audit with both production lists fails on the call.
    val literal = leakCaseBinding.replace("println(v.length)", "println(v)")
    val cs = scan("z/Leak1.scala", literal)
    val line = lineWith(literal, "v.take(1000000)")
    assert(cs.count(_.line == line) == 1, cs.map(show))
    val all = audit(cs, allowed, excluded)
    assert(all.exists(p => p.startsWith("unreviewed ") && p.contains("z/Leak1.scala:" + line)), all)
  }

  test("MAJ-1 counter-example 2: the nearest declaration wins across methods") {
    assertPinnedListCatches("z/Stage.scala", leakAcrossMethods, "rows.collect()", "collect")
  }

  test("MAJ-1 counter-example 3: a forward reference to a DataFrame member") {
    assertPinnedListCatches("z/Fwd.scala", leakForwardReference, "df.collect()", "collect")
  }

  test("pinned lists: stale entries, extra copies, and per-file totals fail both ways") {
    val pin = Pin("pipeline/A.scala", "xs", "xs.take", 1, "probe")
    val one = Call("scholarchain/spark/pipeline/A.scala", 3, "take", "xs", "xs.take", true)
    assert(checkPinned(Vector(one), Vector(pin), "proven-Scala exclusion").isEmpty)
    // Stale: the entry matches no call.
    assert(
      checkPinned(Vector.empty, Vector(pin), "proven-Scala exclusion") ==
        Vector("proven-Scala exclusion pipeline/A.scala [xs] xs.take: found 0, listed 1 (probe)")
    )
    // A second copy of a pinned chain is a new, unreviewed call: count and file total both fail.
    val two = Vector(one, one.copy(line = 9))
    assert(
      checkPinned(two, Vector(pin), "proven-Scala exclusion") == Vector(
        "proven-Scala exclusion pipeline/A.scala [xs] xs.take: found 2, listed 1 (probe)",
        "scholarchain/spark/pipeline/A.scala: 2 proven-Scala exclusions, 1 listed"
      )
    )
    // The same entry twice is rejected even when the counts would add up.
    assert(
      checkPinned(two, Vector(pin, pin), "proven-Scala exclusion").exists(
        _.startsWith("proven-Scala exclusion listed 2 times")
      )
    )
    // audit routes a call by the type rule's verdict: an excluded call is not checked against the
    // allowlist, and a driver call is not checked against the exclusion list.
    assert(audit(Vector(one), Vector(pin), Vector.empty).nonEmpty)
    assert(audit(Vector(one.copy(scalaCollection = false)), Vector.empty, Vector(pin)).nonEmpty)
    assert(audit(Vector(one.copy(scalaCollection = false)), Vector(pin), Vector.empty).isEmpty)
  }

  // ------------------------------------------------------------------ repair-10: NIT-2

  test("NIT-2: a pinned file matches only at a `/` path boundary") {
    assert(fileMatches("scholarchain/spark/pipeline/Identity.scala", "pipeline/Identity.scala"))
    assert(fileMatches("pipeline/Identity.scala", "pipeline/Identity.scala"))
    assert(!fileMatches("scholarchain/spark/xpipeline/Identity.scala", "pipeline/Identity.scala"))
    assert(!fileMatches("scholarchain/spark/pipeline/XIdentity.scala", "pipeline/Identity.scala"))
    val pin = Pin("pipeline/Identity.scala", "m", "m.collect", 1, "probe")
    val near =
      Call("scholarchain/spark/xpipeline/Identity.scala", 1, "collect", "m", "m.collect", false)
    assert(!covers(pin, near))
    assert(covers(pin, near.copy(file = "scholarchain/spark/pipeline/Identity.scala")))
    // In the per-file total too: the xpipeline call is unreviewed, the pin is stale, and the
    // xpipeline file's total is 0 listed, not 1.
    assert(
      checkPinned(Vector(near), Vector(pin), "driver collection") == Vector(
        "unreviewed driver collection: scholarchain/spark/xpipeline/Identity.scala:1: [m] m.collect",
        "driver collection pipeline/Identity.scala [m] m.collect: found 0, listed 1 (probe)",
        "scholarchain/spark/xpipeline/Identity.scala: 1 driver collections, 0 listed"
      )
    )
  }

  // ------------------------------------------------------------------ repair-10: MIN-1 lexical forms

  /** Builds a probe source from snippets; returns the source and each snippet's first line. */
  private def assemble(header: String, snippets: Vector[String]): (String, Vector[Int]) =
    val headerLines = header.count(_ == '\n')
    val starts = snippets.scanLeft(headerLines + 1)((l, s) => l + s.count(_ == '\n') + 1).init
    (header + snippets.mkString("\n") + "\n", starts)

  private val lexHeader =
    """package w
      |
      |import org.apache.spark.sql.DataFrame
      |
      |object LexProbe:
      |  def run(df: DataFrame): Unit =
      |""".stripMargin

  /** Each snippet holds one Dataset action written in a form the repair-05 regex missed. */
  private val lexForms: Vector[(String, String, String)] = Vector(
    ("    val a = df. collect()", "collect", "df.collect"), // space after the dot
    ("    val b = df./* c */collect()", "collect", "df.collect"), // comment after the dot
    ("    val c = df.\n      collect()", "collect", "df.collect"), // trailing dot, next line
    ("    val d = df.\n      // note\n      first()", "first", "df.first"), // comment line between
    ("    val e = df.`collect`()", "collect", "df.collect"), // backticked name
    ("    val f = df.`take`(2)", "take", "df.take"), // backticked name
    ("    val g = df take 5", "take", "df take"), // alphanumeric infix
    ("    val h = df collect ()", "collect", "df collect"), // infix with a spaced unit argument
    ("    val i = df head", "head", "df head"), // postfix
    ("    val j = df tail 2", "tail", "df tail"), // infix
    ("    val k = df `first` ()", "first", "df first") // backticked infix
  )

  test("MIN-1: Dataset actions in every lexical form are caught as driver collections") {
    val (src, starts) = assemble(lexHeader, lexForms.map(_._1))
    val cs = scan("w/LexProbe.scala", src)
    assert(cs.size == lexForms.size, cs.map(show))
    lexForms.zip(starts).foreach { case ((snippet, method, chain), line) =>
      val c = cs.filter(_.line == line)
      assert(c.size == 1, s"$snippet: ${cs.map(show)}")
      assert(
        c.head.method == method && c.head.receiver == "df" && c.head.chain == chain,
        show(c.head)
      )
      assert(!c.head.scalaCollection, show(c.head))
    }
    // None of them is allowlisted, so the audit fails on every one.
    val problems = audit(cs, allowed, excluded)
    assert(
      problems.count(
        _.startsWith("unreviewed driver collection: w/LexProbe.scala:")
      ) == lexForms.size,
      problems
    )
  }

  test("MIN-1: a keyword before the name declares it; that is not an infix call") {
    val src =
      """package w
        |
        |object NotCalls:
        |  val take = 3
        |  def head: Int = 1
        |  private lazy val first = 2
        |  def f(xs: List[Int]): Int = xs match
        |    case first :: rest => first
        |    case _ => 0
        |  def g(c: Boolean): Int = if c then take else head
        |  def tail(n: Int): Int = n
        |  override def collect: Int = 0
        |end NotCalls
        |""".stripMargin
    assert(scan("w/NotCalls.scala", src).isEmpty, scan("w/NotCalls.scala", src).map(show))
    assert(forbidden("w/NotCalls.scala", src).isEmpty)
  }

  private val forbiddenHeader =
    """package v
      |
      |object ForbiddenProbe:
      |  def run(rdd: RDD[(String, Int)], df: DataFrame, sc: SparkContext): Unit =
      |""".stripMargin

  /** (snippet, flagged): every flagged snippet must give exactly one forbidden hit on its line. */
  private val forbiddenForms: Vector[(String, Boolean)] = Vector(
    ("    val a = rdd.collectAsMap()", true),
    ("    val b = rdd.countByValue()", true),
    ("    val c = rdd.countByKey()", true),
    ("    val d = rdd.takeOrdered(3)", true),
    ("    val e = rdd.top(3)", true),
    ("    val f = rdd.takeSample(false, 3)", true),
    ("    val g = rdd.lookup(\"k\")", true),
    ("    val h = rdd.countByValueApprox(10L)", true),
    ("    val i = rdd.countByKeyApprox(10L)", true),
    ("    val j = rdd.collectAsync()", true),
    ("    val k = rdd.takeAsync(3)", true),
    ("    val l = sc.runJob(rdd, (it: Iterator[(String, Int)]) => it.size)", true),
    ("    val m = sc.submitJob(rdd, p, ps, h, r)", true),
    // Phase 7 (Phase 6 backlog): SparkContext.runApproximateJob, in the dot and infix forms.
    ("    val m2 = sc.runApproximateJob(rdd, f, ev, 1000L)", true),
    ("    val m3 = sc.\n      runApproximateJob(rdd, f, ev, 1000L)", true),
    ("    val m4 = sc runApproximateJob (rdd, f, ev, 1000L)", true),
    ("    val runApproximateJobs = 0", false), // a longer identifier is not the API
    ("    val n = sc.collectionAccumulator[String](\"acc\")", true),
    ("    val o = new CollectionAccumulator[String]", true),
    ("    class Acc extends AccumulatorV2[Int, Int]", true),
    ("    val p = df.toLocalIterator()", true),
    ("    val q = df.collectAsList()", true),
    ("    val r = df.takeAsList(3)", true),
    ("    val s = df.show()", true),
    ("    val t = df. collectAsMap()", true), // space after the dot
    ("    val u = rdd./* c */countByValue()", true), // comment after the dot
    ("    val v = rdd.\n      top(2)", true), // trailing dot
    ("    val w = rdd.`takeOrdered`(2)", true), // backticked
    ("    val x = rdd takeOrdered 2", true), // infix
    ("    val y = rdd countByKey ()", true), // infix, spaced unit argument
    ("    val z = df.rdd.collect()", true), // RDD collect
    ("    // rdd.collectAsMap() in a comment", false),
    ("    val s2 = \"rdd.top(3) in a string\"", false),
    ("    val topK = 3", false), // a longer identifier is not `top`
    ("    def lookup(k: String): Int = 0", false) // a declaration, not a call
  )

  test("MIN-1: every forbidden driver-transfer API is caught in every lexical form") {
    val (src, starts) = assemble(forbiddenHeader, forbiddenForms.map(_._1))
    val found = forbidden("v/ForbiddenProbe.scala", src)
    val expected = forbiddenForms.zip(starts).collect { case ((_, true), l) => l }
    val lines = found.map(_.stripPrefix("v/ForbiddenProbe.scala:").takeWhile(_ != ':').toInt)
    assert(lines == expected, found.mkString("; "))
  }

  // ------------------------------------------------------------------ repair-12: MIN-B

  /** The pinned Anchors.nonAnchored chain (the only pin in pipeline/Anchors.scala). */
  private lazy val AnchorsChain: String =
    excluded.filter(_.file == "pipeline/Anchors.scala") match
      case Vector(p) => p.chain
      case ps => fail(s"expected exactly one Anchors pin, found ${ps.size}")

  private val reduceHeader =
    """package u
      |
      |import org.apache.spark.rdd.RDD
      |import org.apache.spark.sql.{DataFrame, Dataset}
      |
      |object ReduceProbe:
      |""".stripMargin

  /** (snippet, method, receiver, chain). Every receiver is a Dataset or an RDD. */
  private val reduceForms: Vector[(String, String, String, String)] = Vector(
    // A plain Dataset `reduce(_.unionByName(_))`: only the final step of the Anchors shape, on a
    // Dataset receiver (Phase 7, review-report-06 n1: corrected comment). The full `map { ... }
    // .reduce` shape on a Dataset is form `k` below; over an RDD it is form `b`.
    (
      "  def a(sources: Dataset[DataFrame]): DataFrame = sources.reduce(_.unionByName(_))",
      "reduce",
      "sources",
      "sources.reduce"
    ),
    // The Anchors.scala:106-111 shape (`map { ... }.reduce`) over an RDD.
    (
      "  def b(sources: RDD[(DataFrame, String)]): DataFrame =\n    sources.map { (df, c) =>\n      df.select(c)\n    }.reduce(_.unionByName(_))",
      "reduce",
      "sources",
      "sources.map { (df, c) => df.select(c) }.reduce"
    ),
    ("  def c(rows: RDD[Int]): Int = rows.fold(0)(_ + _)", "fold", "rows", "rows.fold"),
    ("  def d(rows: Dataset[Int]): Int = rows.reduce(_ + _)", "reduce", "rows", "rows.reduce"),
    (
      "  def e(rows: RDD[Int]): Int = rows.aggregate(0)(_ + _, _ + _)",
      "aggregate",
      "rows",
      "rows.aggregate"
    ),
    (
      "  def f(rows: RDD[Int]): Int = rows.treeAggregate(0)(_ + _, _ + _)",
      "treeAggregate",
      "rows",
      "rows.treeAggregate"
    ),
    (
      "  def g(rows: RDD[Int]): Int = rows.treeReduce(_ + _)",
      "treeReduce",
      "rows",
      "rows.treeReduce"
    ),
    ("  def h(rows: RDD[Int]): Int = rows.`fold`(0)(_ + _)", "fold", "rows", "rows.fold"),
    ("  def i(rows: RDD[Int]): Int = rows reduce (_ + _)", "reduce", "rows", "rows reduce"),
    (
      "  def j(rows: RDD[Int]): Int = rows.\n    aggregate(0)(_ + _, _ + _)",
      "aggregate",
      "rows",
      "rows.aggregate"
    ),
    // Phase 7 (review-report-06 n1): EXACTLY the Anchors.nonAnchored `map { ... }.reduce` text,
    // with a `Dataset[(DataFrame, String)]` receiver instead of the Scala Seq parameter. Its
    // normalized chain equals the pinned Anchors chain character for character; only the
    // receiver's declared type differs.
    (
      "  def k(sources: Dataset[(DataFrame, String)]): DataFrame =\n" +
        "    sources.map { (df, c) =>\n" +
        "      df.schema(c).dataType match\n" +
        "        case _: org.apache.spark.sql.types.ArrayType => df.select(explode(col(c)).as(\"id\"))\n" +
        "        case _ => df.select(col(c).as(\"id\"))\n" +
        "    }.reduce(_.unionByName(_))",
      "reduce",
      "sources",
      AnchorsChain
    )
  )

  test("MIN-B: Dataset and RDD reduce, fold, aggregate, treeAggregate, treeReduce are caught") {
    val (src, starts) = assemble(reduceHeader, reduceForms.map(_._1))
    val cs = scan("u/ReduceProbe.scala", src)
    assert(cs.size == reduceForms.size, cs.map(show))
    reduceForms.zip(starts).foreach { case ((snippet, method, receiver, chain), first) =>
      val c = cs.filter(x => x.line >= first && x.line < first + snippet.count(_ == '\n') + 1)
      assert(c.size == 1, s"$snippet: ${cs.map(show)}")
      assert(
        c.head.method == method && c.head.receiver == receiver && c.head.chain == chain,
        show(c.head)
      )
      // A driver collection, not a proven Scala value: it must match the allowlist, and does not.
      assert(!c.head.scalaCollection, show(c.head))
    }
    val problems = audit(cs, allowed, excluded)
    assert(
      problems.count(_.startsWith("unreviewed driver collection: u/ReduceProbe.scala:")) ==
        reduceForms.size,
      problems
    )
  }

  test("MIN-B: a Scala Seq reduce in the Anchors shape outside the pinned file still fails") {
    // The type rule proves this receiver a Scala Seq, as in Anchors.scala; the pinned entry is for
    // pipeline/Anchors.scala only, so the same call anywhere else is an unreviewed exclusion.
    val src =
      """package u
        |
        |import org.apache.spark.sql.DataFrame
        |
        |object SeqReduce:
        |  def nonAnchored(sources: Seq[(DataFrame, String)]): DataFrame =
        |    sources.map { (df, c) =>
        |      df.select(c)
        |    }.reduce(_.unionByName(_))
        |""".stripMargin
    val cs = scan("u/pipeline/SeqReduce.scala", src)
    assert(cs.size == 1 && cs.head.method == "reduce" && cs.head.scalaCollection, cs.map(show))
    val problems = audit(cs, allowed, excluded)
    assert(problems.contains(s"unreviewed proven-Scala exclusion: ${show(cs.head)}"), problems)
  }

  test("n1: the Anchors `map { ... }.reduce` on a Dataset, inside the real Anchors.scala, fails") {
    // review-report-06 n1, the case the Phase 6 work order asked about: the pinned Anchors text,
    // same file, same receiver name, same normalized chain as the pin, but the receiver is a
    // Dataset parameter. The type rule must not prove it Scala, so it is an (unlisted) driver
    // collection, and the audit names it, although an identical chain is pinned as an exclusion.
    val (file, real) = sources.find((f, _) => fileMatches(f, "pipeline/Anchors.scala"))
      .getOrElse(fail(s"pipeline/Anchors.scala not found under $mainRoot"))
    val k = reduceForms.last
    assert(k._4 == AnchorsChain)
    val appended = real + "\nobject AnchorsN1Probe:\n" + k._1 + "\n"
    val cs = scan(file, appended)
    val added = cs.filter(_.line > real.count(_ == '\n') + 1)
    assert(added.size == 1, added.map(show))
    val c = added.head
    assert(c.method == "reduce" && c.receiver == "sources" && c.chain == AnchorsChain, show(c))
    assert(!c.scalaCollection, show(c))
    // The real call in the same file is still the pinned Scala Seq exclusion.
    assert(checkPinned(
      scan(file, real).filter(_.scalaCollection),
      excluded.filter(p =>
        fileMatches(file, p.file)
      ),
      "x"
    ).isEmpty)
    val all = sources.flatMap((f, src) => scan(f, if f == file then appended else src))
    assert(
      audit(all, allowed, excluded) == Vector(
        s"unreviewed driver collection: ${show(c)}",
        s"$file: 1 driver collections, 0 listed"
      ),
      audit(all, allowed, excluded)
    )
  }

  private val executeHeader =
    """package t
      |
      |object ExecuteProbe:
      |  def run(plan: SparkPlan): Unit =
      |""".stripMargin

  /** (snippet, flagged): every flagged snippet must give exactly one forbidden hit on its line. */
  private val executeForms: Vector[(String, Boolean)] = Vector(
    ("    val a = plan.executeCollect()", true),
    ("    val b = plan.executeTake(3)", true),
    ("    val c = plan.executeToIterator()", true),
    ("    val d = plan. executeCollect()", true), // space after the dot
    ("    val e = plan./* c */executeTake(2)", true), // comment after the dot
    ("    val f = plan.\n      executeToIterator()", true), // trailing dot
    ("    val g = plan.`executeCollect`()", true), // backticked
    ("    val h = plan.`executeToIterator`()", true), // backticked
    ("    val i = plan executeTake 2", true), // infix
    ("    val j = plan executeToIterator ()", true), // infix, spaced unit argument
    ("    val k = plan `executeCollect` ()", true), // backticked infix
    ("    val l = plan\n      `executeTake` 2", true), // leading backticked infix
    ("    val m = plan.executeCollectPublic()", true),
    ("    val n = plan.executeTail(1)", true),
    ("    // plan.executeCollect() in a comment", false),
    ("    val s = \"plan.executeTake(3) in a string\"", false),
    ("    val executeCollectCount = 3", false), // a longer identifier
    ("    def executeTake(n: Int): Int = n", false) // a declaration, not a call
  )

  test(
    "MIN-B: SparkPlan executeCollect, executeTake, executeToIterator are forbidden in all forms"
  ) {
    val (src, starts) = assemble(executeHeader, executeForms.map(_._1))
    val found = forbidden("t/ExecuteProbe.scala", src)
    val expected = executeForms.zip(starts).collect { case ((_, true), l) => l }
    val lines = found.map(_.stripPrefix("t/ExecuteProbe.scala:").takeWhile(_ != ':').toInt)
    assert(lines == expected, found.mkString("; "))
    // Not a collecting name: the call scan does not double-report them.
    assert(scan("t/ExecuteProbe.scala", src).isEmpty, scan("t/ExecuteProbe.scala", src).map(show))
  }

  test("MIN-B: a leading backticked infix call on a new line is caught with its receiver") {
    val snippets = Vector(
      ("    val a = df\n      `take` 5", "take", "df take"),
      (
        "    val b = df.where(\"x > 1\")\n      `collect` ()",
        "collect",
        """df.where("x > 1") collect"""
      ),
      ("    val c = df\n      // a comment line\n\n      `first` ()", "first", "df first"),
      ("    val d = df\n      `reduce` ((x, y) => x)", "reduce", "df reduce"),
      ("    val e = df.\n      `head`(2)", "head", "df.head") // trailing dot: the dot form, once
    )
    val (src, starts) = assemble(lexHeader, snippets.map(_._1))
    val cs = scan("w/LeadingProbe.scala", src)
    assert(cs.size == snippets.size, cs.map(show))
    snippets.zip(starts).foreach { case ((snippet, method, chain), line) =>
      val c = cs.filter(_.line == line)
      assert(c.size == 1, s"$snippet: ${cs.map(show)}")
      assert(
        c.head.method == method && c.head.receiver == "df" && c.head.chain == chain,
        show(c.head)
      )
      assert(!c.head.scalaCollection, show(c.head))
    }
    val problems = audit(cs, allowed, excluded)
    assert(
      problems.count(_.startsWith("unreviewed driver collection: w/LeadingProbe.scala:")) ==
        snippets.size,
      problems
    )
    // A backticked name that does not start a line, or has no operand after it, is not this form.
    val notLeading =
      """package w
        |
        |object NotLeading:
        |  def f(x: Int): Int = x match
        |    case `take` => 1
        |    case _ => 0
        |  val take = 1
        |  val y =
        |    `take`
        |""".stripMargin
    assert(scan("w/NotLeading.scala", notLeading).isEmpty)
  }

  test("MIN-B: imports and exports from a value are flagged; package imports are not") {
    val src =
      """package w
        |
        |import org.apache.spark.sql.{DataFrame, SparkSession}
        |import scala.jdk.CollectionConverters.*
        |import Helpers.*
        |
        |object ImportProbe:
        |  def a(df: DataFrame): Unit =
        |    import df.*
        |    val rows = collect()
        |  def b(df: DataFrame): Unit =
        |    import df.{collect as grab}
        |    val rows = grab()
        |  def c(df: DataFrame): Unit =
        |    import org.apache.spark.sql.functions.col, df.{take as t}
        |    t(5)
        |  def d(df: DataFrame): Unit = { import df.*; first() }
        |  def e(df: DataFrame): Unit =
        |    import `df`.head
        |  def f(spark: SparkSession): Unit =
        |    import spark.implicits.*
        |  class E(df: DataFrame):
        |    export df.*
        |  // import df.* in a comment
        |  val s = "import df.* in a string"
        |""".stripMargin
    assert(
      valueImports("w/ImportProbe.scala", src) == Vector(
        "w/ImportProbe.scala:9: import df.*",
        "w/ImportProbe.scala:12: import df.{collect as grab}",
        "w/ImportProbe.scala:15: import df.{take as t}",
        "w/ImportProbe.scala:17: import df.*",
        "w/ImportProbe.scala:19: import `df`.head",
        "w/ImportProbe.scala:21: import spark.implicits.*",
        "w/ImportProbe.scala:23: export df.*"
      ),
      valueImports("w/ImportProbe.scala", src)
    )
    // The bare calls after such an import have no receiver for the call scan to read: only the
    // import check catches them.
    val bare = scan("w/ImportProbe.scala", src).map(_.line).toSet
    assert(!bare.contains(10) && !bare.contains(13) && !bare.contains(16), bare)
  }

  // ------------------------------------------------------------------ Phase 7: n2 (NIT-A notes)

  /** This spec's own source text (the NIT-A residual-risk notes live in its scaladoc). */
  private lazy val ownSource: String =
    val p = MrFixture.repoRoot.resolve(
      "tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala"
    )
    new String(Files.readAllBytes(p), UTF_8).replace("\r\n", "\n")

  // Split so that this definition is not itself found as a note in the spec's own source.
  private val NoteStart = "Accepted residual risk (" + "review-report-05 NIT-A"
  private val PinnedFileName = """\b(?:[a-z]+/)+[A-Z]\w*\.scala\b""".r

  /** The file names each NIT-A note lists: one set per note, in source order. A note runs from its
    * opening words to the end of its scaladoc (the next `*` `/`).
    */
  def noteFileSets(src: String): Vector[Set[String]] =
    Iterator.iterate(src.indexOf(NoteStart))(i => src.indexOf(NoteStart, i + 1))
      .takeWhile(_ >= 0).map { i =>
        val end = src.indexOf("*/", i)
        val note = src.substring(i, if end < 0 then src.length else end)
        PinnedFileName.findAllIn(note).toSet
      }.toVector

  test("NIT-A: the pinned files named in both residual-risk notes are exactly the pinned list's") {
    // review-report-06 n2: derived from this spec's own doc text, not from a copied literal. A
    // new pinned file (or a file dropped from the list) fails here until BOTH notes name it.
    val sets = noteFileSets(ownSource)
    assert(sets.size == 2, s"expected the object note and the list note, found ${sets.size}")
    val pinnedFiles = excluded.map(_.file).toSet
    sets.zipWithIndex.foreach { (s, i) =>
      assert(s == pinnedFiles, s"note ${i + 1} names $s; the pinned list has $pinnedFiles")
    }
    // The set itself, as reviewed in Phase 6 repair-12 and re-checked in Phase 7.
    assert(
      pinnedFiles == Set(
        "io/Decoders.scala",
        "pipeline/RunReport.scala",
        "pipeline/RunContext.scala",
        "config/SparkJobSettings.scala",
        "pipeline/Anchors.scala",
        "pipeline/Export.scala",
        "pipeline/KnownNeighbours.scala",
        "pipeline/Summaries.scala"
      ),
      excluded.map(_.file).distinct
    )
  }

  test("NIT-A: the note parser sees a file missing from one note, or a third note") {
    val pinned = "a/B.scala and pipeline/C.scala"
    val doc1 = s"/** $NoteStart). The files are $pinned. */"
    val doc2 = s"/** $NoteStart). The pinned files are a/B.scala. */"
    assert(noteFileSets(doc1 + "\n" + doc1) == Vector.fill(2)(Set("a/B.scala", "pipeline/C.scala")))
    assert(noteFileSets(doc1 + "\n" + doc2)(1) == Set("a/B.scala"))
    assert(noteFileSets(doc1 + doc1 + doc2).size == 3)
    // Text after the note's scaladoc is not part of it.
    assert(noteFileSets(doc2 + " x/Y.scala") == Vector(Set("a/B.scala")))
  }

  // ------------------------------------------------------------------ repair-12: NIT-C

  test("NIT-C: a misclassified Dataset `v.take` appended to the real Decoders.scala collides") {
    val (file, real) = sources.find((f, _) => fileMatches(f, "io/Decoders.scala")).getOrElse(
      fail(s"io/Decoders.scala not found under $mainRoot")
    )
    // The pinned-files check that used to sit here is its own NIT-A test since Phase 7
    // (review-report-06 n2): "NIT-A: the pinned files named in both residual-risk notes ...".
    val pins = excluded.filter(p => fileMatches(file, p.file))
    val pin = pins.find(p => p.receiver == "v" && p.chain == "v.take").getOrElse(fail("no v pin"))
    // Baseline: the real file matches its pinned entries exactly.
    assert(checkPinned(scan(file, real).filter(_.scalaCollection), pins, "x").isEmpty)
    // A Dataset `v` shadowed by an earlier `case ujson.Str(v)` binding (MAJ-1 counter-example 1):
    // the scope-blind type rule proves the Dataset action a String, with the pinned key.
    val appended = real + """
      |object DecodersNitCProbe:
      |  def leak(v: org.apache.spark.sql.Dataset[org.apache.spark.sql.Row], o: ujson.Value): Any =
      |    o match
      |      case ujson.Str(v) => println(v.length)
      |      case _ => ()
      |    v.take(1000000)
      |""".stripMargin
    val cs = scan(file, appended)
    val added = cs.filter(_.line > real.count(_ == '\n'))
    assert(added.size == 1, added.map(show))
    assert(added.head.receiver == "v" && added.head.chain == "v.take", show(added.head))
    assert(added.head.scalaCollection, show(added.head)) // precondition: misclassified
    val listed = pins.map(_.count).sum
    val want = Vector(
      s"proven-Scala exclusion io/Decoders.scala [v] v.take: found 2, listed 1 (${pin.why})",
      s"$file: ${listed + 1} proven-Scala exclusions, $listed listed"
    )
    assert(checkPinned(cs.filter(_.scalaCollection), pins, "proven-Scala exclusion") == want)
    // The full production audit (every source, both lists) with this one file changed reports
    // exactly the count mismatch and the per-file total, and nothing else.
    val all = sources.flatMap((f, src) => scan(f, if f == file then appended else src))
    assert(audit(all, allowed, excluded) == want, audit(all, allowed, excluded))
  }
