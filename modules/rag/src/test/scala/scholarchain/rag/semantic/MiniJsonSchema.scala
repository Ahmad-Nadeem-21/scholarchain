package scholarchain.rag.semantic

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

/** A small JSON Schema checker for the keywords the schema files under `prompts/schemas/` use:
  * type, const, enum, required, properties, additionalProperties=false, items, pattern, minLength,
  * minimum. It exists because the build has no schema library; it returns every violation with its
  * path.
  */
object MiniJsonSchema:
  def validate(schema: ujson.Value, value: ujson.Value, path: String = "$"): Vector[String] =
    val s = schema.obj
    val typeProblems = s.get("type").toVector.flatMap { t =>
      val allowed = t match
        case ujson.Str(x) => Vector(x)
        case ujson.Arr(xs) => xs.map(_.str).toVector
        case _ => Vector.empty
      if allowed.exists(typeMatches(_, value)) then Vector.empty
      else Vector(s"$path: expected ${allowed.mkString("|")}")
    }
    val constProblems = s.get("const").toVector.collect {
      case c if c != value => s"$path: expected constant ${ujson.write(c)}"
    }
    val enumProblems = s.get("enum").toVector.collect {
      case e if !e.arr.contains(value) => s"$path: not one of ${ujson.write(e)}"
    }
    val stringProblems = value match
      case ujson.Str(x) =>
        s.get("pattern").toVector.collect {
          case p if !x.matches(p.str) => s"$path: does not match ${p.str}"
        } ++ s.get("minLength").toVector.collect {
          case m if x.length < m.num => s"$path: shorter than ${m.num.toInt}"
        }
      case _ => Vector.empty
    val numberProblems = value match
      case ujson.Num(x) =>
        s.get("minimum").toVector.collect { case m if x < m.num => s"$path: below ${m.num}" }
      case _ => Vector.empty
    val objectProblems = value match
      case ujson.Obj(fields) =>
        val props =
          s.get("properties").map(_.obj).getOrElse(scala.collection.mutable.LinkedHashMap.empty[
            String,
            ujson.Value
          ])
        s.get("required").toVector.flatMap(_.arr.map(_.str)).filterNot(fields.contains)
          .map(r => s"$path: missing required $r") ++
          (if s.get("additionalProperties").contains(ujson.False) then
             fields.keys.filterNot(props.contains).map(k =>
               s"$path: unexpected property $k"
             ).toVector
           else Vector.empty) ++
          fields.toVector.flatMap((k, v) =>
            props.get(k).toVector.flatMap(validate(_, v, s"$path.$k"))
          )
      case _ => Vector.empty
    val arrayProblems = value match
      case ujson.Arr(xs) =>
        s.get("items").toVector.flatMap(item =>
          xs.zipWithIndex.toVector.flatMap((x, i) => validate(item, x, s"$path[$i]"))
        )
      case _ => Vector.empty
    typeProblems ++ constProblems ++ enumProblems ++ stringProblems ++ numberProblems ++
      objectProblems ++ arrayProblems

  private def typeMatches(t: String, v: ujson.Value): Boolean = (t, v) match
    case ("string", _: ujson.Str) => true
    case ("number", _: ujson.Num) => true
    case ("integer", ujson.Num(x)) => x == math.rint(x)
    case ("boolean", _: ujson.Bool) => true
    case ("null", ujson.Null) => true
    case ("object", _: ujson.Obj) => true
    case ("array", _: ujson.Arr) => true
    case _ => false

  /** Finds `prompts/schemas/<file>` by walking up from the working directory. */
  def loadSchema(file: String): ujson.Value =
    var dir: Path = Paths.get(sys.props("user.dir")).toAbsolutePath
    var found: Option[Path] = None
    while found.isEmpty && dir != null do
      val candidate = dir.resolve("prompts").resolve("schemas").resolve(file)
      if Files.isRegularFile(candidate) then found = Some(candidate)
      else dir = dir.getParent
    ujson.read(new String(
      Files.readAllBytes(found.getOrElse(sys.error(s"schema $file not found"))),
      UTF_8
    ))
end MiniJsonSchema
