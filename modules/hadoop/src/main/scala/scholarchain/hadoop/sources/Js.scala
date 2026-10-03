package scholarchain.hadoop.sources

import scala.util.control.NonFatal

import scholarchain.hadoop.common.{Problem, ReasonCode}

/** Typed access to source JSON. A missing key and JSON `null` both mean "absent". A value of the
  * wrong JSON type is a MALFORMED_FIELD problem, never a silent default.
  */
object Js:
  type R[A] = Either[Problem, A]

  def parseObject(line: String): R[ujson.Obj] =
    try
      ujson.read(line) match
        case o: ujson.Obj => Right(o)
        case _ => Left(Problem(ReasonCode.MALFORMED_SYNTAX, "line is not a JSON object", None))
    catch
      case NonFatal(e) =>
        Left(Problem(ReasonCode.MALFORMED_SYNTAX, s"invalid JSON: ${e.getMessage}", None))

  private def bad(path: String, want: String, v: ujson.Value, id: Option[String]): Problem =
    Problem(
      ReasonCode.MALFORMED_FIELD,
      s"$path: expected $want, got ${v.getClass.getSimpleName}",
      id
    )

  def get(o: ujson.Obj, name: String): Option[ujson.Value] =
    o.value.get(name).filter(_ != ujson.Null)

  def str(o: ujson.Obj, name: String, id: Option[String] = None): R[Option[String]] =
    get(o, name) match
      case None => Right(None)
      case Some(ujson.Str(s)) => Right(Some(s).filter(_.trim.nonEmpty))
      case Some(v) => Left(bad(name, "a string", v, id))

  def int(o: ujson.Obj, name: String, id: Option[String] = None): R[Option[Int]] =
    get(o, name) match
      case None => Right(None)
      case Some(ujson.Num(n)) if n.isWhole && n.abs < Int.MaxValue => Right(Some(n.toInt))
      case Some(v) => Left(bad(name, "an integer", v, id))

  /** 2^53: every integer below it is exactly representable as a JSON number read into a Double. */
  val MaxExactInteger: Double = 9007199254740992.0

  /** A string, or a non-negative integer rendered as a string (for numeric source IDs).
    *
    * ujson reads JSON numbers as Doubles, so an integer at or above 2^53 may already have been
    * rounded (9007199254740993 reads as 9007199254740992). Such an ID is rejected as
    * MALFORMED_FIELD, never rounded: two different large IDs must not become one work ID (Phase 4
    * repair-02). The same ID given as a JSON string is kept exactly.
    */
  def idString(o: ujson.Obj, name: String, id: Option[String] = None): R[Option[String]] =
    get(o, name) match
      case None => Right(None)
      case Some(ujson.Str(s)) => Right(Some(s.trim).filter(_.nonEmpty))
      case Some(ujson.Num(n)) if n.isWhole && n >= 0 && n < MaxExactInteger =>
        Right(Some(n.toLong.toString))
      case Some(ujson.Num(n)) if n.isWhole && n >= MaxExactInteger =>
        Left(Problem(
          ReasonCode.MALFORMED_FIELD,
          s"$name: integer ID at or above 2^53 cannot be read exactly from a JSON number; " +
            "give it as a JSON string",
          id
        ))
      case Some(v) => Left(bad(name, "a string or integer ID", v, id))

  def obj(o: ujson.Obj, name: String, id: Option[String] = None): R[Option[ujson.Obj]] =
    get(o, name) match
      case None => Right(None)
      case Some(v: ujson.Obj) => Right(Some(v))
      case Some(v) => Left(bad(name, "an object", v, id))

  def arr(o: ujson.Obj, name: String, id: Option[String] = None): R[Vector[ujson.Value]] =
    get(o, name) match
      case None => Right(Vector.empty)
      case Some(ujson.Arr(xs)) => Right(xs.toVector)
      case Some(v) => Left(bad(name, "an array", v, id))

  def objs(o: ujson.Obj, name: String, id: Option[String] = None): R[Vector[ujson.Obj]] =
    arr(o, name, id).flatMap { xs =>
      sequence(xs.zipWithIndex.map {
        case (x: ujson.Obj, _) => Right(x)
        case (x, i) => Left(bad(s"$name[$i]", "an object", x, id))
      })
    }

  def strings(o: ujson.Obj, name: String, id: Option[String] = None): R[Vector[String]] =
    arr(o, name, id).flatMap { xs =>
      sequence(xs.zipWithIndex.map {
        case (ujson.Str(s), _) => Right(s)
        case (x, i) => Left(bad(s"$name[$i]", "a string", x, id))
      })
    }

  def sequence[A](xs: Vector[R[A]]): R[Vector[A]] =
    xs.collectFirst { case Left(p) => p }.toLeft(xs.collect { case Right(a) => a })
