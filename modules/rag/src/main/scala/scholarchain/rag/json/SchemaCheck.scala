package scholarchain.rag.json

import java.util.regex.Pattern

/** A small, strict checker for the JSON Schema files under `prompts/schemas/`. The build has no
  * schema library and gets none (no new dependency), so rag checks model output against the schema
  * FILE itself, which stays the one definition.
  *
  * Fail-closed in two ways:
  *   - [[SchemaCheck.compile]] refuses a schema that uses a keyword this checker does not
  *     implement, or an object schema that is not closed (`additionalProperties: false`). A schema
  *     can therefore never silently weaken to "anything goes".
  *   - [[SchemaCheck.check]] reports every violation of a value, and a string with a control or
  *     line-separator character is a violation wherever it occurs.
  *
  * Supported keywords: type (one name or a list), const, enum, required, properties,
  * additionalProperties (false only), items, minItems, maxItems, uniqueItems, minLength, maxLength
  * (both in code points), minimum, maximum, pattern (java.util.regex `find`, so anchor it); plus
  * annotations `$schema`, `$id`, `title`, `description`, `x-schemaVersion`.
  */
object SchemaCheck:

  /** One violation. `keyword` is the schema keyword that failed (or `control-character`). `path` is
    * a JSON path in the checked value; it can contain a key chosen by the model, so it is escaped
    * and cut by [[show]] and is for logs and tests, never for a prompt.
    */
  final case class Violation(path: String, keyword: String, message: String)

  private val Annotations =
    Set("$schema", "$id", "title", "description", "x-schemaVersion")
  private val Keywords = Annotations ++ Set(
    "type",
    "const",
    "enum",
    "required",
    "properties",
    "additionalProperties",
    "items",
    "minItems",
    "maxItems",
    "uniqueItems",
    "minLength",
    "maxLength",
    "minimum",
    "maximum",
    "pattern"
  )

  /** A schema that [[compile]] accepted. Only `compile` creates one. */
  final class Compiled private[SchemaCheck] (val schema: ujson.Value)

  /** Refuses a schema with an unsupported keyword, an open object schema, or a malformed keyword
    * value. Every problem is reported.
    */
  def compile(schema: ujson.Value): Either[Vector[String], Compiled] =
    val problems = Vector.newBuilder[String]
    def node(n: ujson.Value, path: String): Unit = n match
      case ujson.Obj(fields) =>
        fields.keys.filterNot(Keywords.contains).foreach(k =>
          problems += s"$path: unsupported schema keyword '${show(k)}'"
        )
        val types = fields.get("type") match
          case Some(ujson.Str(t)) => Vector(t)
          case Some(ujson.Arr(ts)) => ts.collect { case ujson.Str(t) => t }.toVector
          case _ => Vector.empty
        if types.contains("object") && !fields.get("additionalProperties").contains(ujson.False)
        then problems += s"$path: an object schema must set additionalProperties to false"
        fields.get("additionalProperties").foreach {
          case ujson.False => ()
          case _ => problems += s"$path: additionalProperties must be false"
        }
        fields.get("properties").foreach {
          case ujson.Obj(ps) => ps.foreach((k, v) => node(v, s"$path.properties.${show(k)}"))
          case _ => problems += s"$path: properties must be an object"
        }
        fields.get("items").foreach(node(_, s"$path.items"))
        fields.get("pattern").foreach {
          case ujson.Str(p) =>
            try Pattern.compile(p)
            catch case _: Exception => problems += s"$path: pattern does not compile"
          case _ => problems += s"$path: pattern must be a string"
        }
        fields.get("required").foreach {
          case ujson.Arr(rs) if rs.forall(_.isInstanceOf[ujson.Str]) => ()
          case _ => problems += s"$path: required must be a list of strings"
        }
      case _ => problems += s"$path: a schema must be a JSON object"
    node(schema, "$")
    val ps = problems.result()
    Either.cond(ps.isEmpty, new Compiled(schema), ps)

  /** Every violation of `value` against the compiled schema; empty means the value is valid. */
  def check(compiled: Compiled, value: ujson.Value): Vector[Violation] =
    validate(compiled.schema, value, "$")

  /** Escapes (ASCII only) and cuts text that came from model output, for messages and logs. */
  def show(s: String, max: Int = 40): String =
    val cut = if s.length > max then s.take(max) + "..." else s
    cut.flatMap(c => if c >= ' ' && c <= '~' then c.toString else f"\\u${c.toInt}%04x")

  private def isControl(c: Char): Boolean =
    c < 0x20 || (c >= 0x7f && c <= 0x9f) || c == 0x2028 || c == 0x2029

  private def typeMatches(t: String, v: ujson.Value): Boolean = (t, v) match
    case ("string", _: ujson.Str) => true
    case ("number", _: ujson.Num) => true
    case ("integer", ujson.Num(x)) => x == math.rint(x) && !x.isInfinite
    case ("boolean", _: ujson.Bool) => true
    case ("null", ujson.Null) => true
    case ("object", _: ujson.Obj) => true
    case ("array", _: ujson.Arr) => true
    case _ => false

  private def validate(schema: ujson.Value, value: ujson.Value, path: String): Vector[Violation] =
    val s = schema.obj
    val out = Vector.newBuilder[Violation]
    def bad(keyword: String, message: String): Unit = out += Violation(path, keyword, message)

    s.get("type").foreach { t =>
      val allowed = t match
        case ujson.Str(x) => Vector(x)
        case ujson.Arr(xs) => xs.collect { case ujson.Str(x) => x }.toVector
        case _ => Vector.empty
      if !allowed.exists(typeMatches(_, value)) then
        bad("type", s"expected ${allowed.mkString("|")}")
    }
    s.get("const").foreach(c => if c != value then bad("const", "not the required constant"))
    s.get("enum").foreach {
      case ujson.Arr(options) =>
        if !options.contains(value) then bad("enum", "not one of the allowed values")
      case _ => bad("enum", "malformed enum")
    }
    value match
      case ujson.Str(x) =>
        if x.exists(isControl) then bad("control-character", "a control or separator character")
        val cps = x.codePointCount(0, x.length)
        s.get("minLength").foreach(m =>
          if cps < m.num then bad("minLength", s"shorter than ${m.num.toInt}")
        )
        s.get("maxLength").foreach(m =>
          if cps > m.num then bad("maxLength", s"longer than ${m.num.toInt}")
        )
        s.get("pattern").foreach(p =>
          if !Pattern.compile(p.str).matcher(x).find() then bad("pattern", "does not match")
        )
      case ujson.Num(x) =>
        s.get("minimum").foreach(m => if x < m.num then bad("minimum", s"below ${m.num}"))
        s.get("maximum").foreach(m => if x > m.num then bad("maximum", s"above ${m.num}"))
      case ujson.Obj(fields) =>
        val props = s.get("properties").map(_.obj).getOrElse(Map.empty[String, ujson.Value])
        s.get("required").toVector.flatMap(_.arr.map(_.str)).filterNot(fields.contains).foreach(r =>
          bad("required", s"missing required key '$r'")
        )
        if s.get("additionalProperties").contains(ujson.False) then
          fields.keys.filterNot(props.contains).foreach(k =>
            out += Violation(
              s"$path.${show(k)}",
              "additionalProperties",
              "a key the schema does not allow"
            )
          )
        fields.foreach((k, v) =>
          if k.exists(isControl) then
            out += Violation(path, "control-character", "a key with a control character")
          props.get(k).foreach(sub => out ++= validate(sub, v, s"$path.${show(k)}"))
        )
      case ujson.Arr(xs) =>
        s.get("minItems").foreach(m =>
          if xs.size < m.num then bad("minItems", s"fewer than ${m.num.toInt} items")
        )
        s.get("maxItems").foreach(m =>
          if xs.size > m.num then bad("maxItems", s"more than ${m.num.toInt} items")
        )
        if s.get("uniqueItems").contains(ujson.True) && xs.distinct.size != xs.size then
          bad("uniqueItems", "items are not distinct")
        s.get("items").foreach(item =>
          xs.zipWithIndex.foreach((x, i) => out ++= validate(item, x, s"$path[$i]"))
        )
      case _ => ()
    out.result()
end SchemaCheck
