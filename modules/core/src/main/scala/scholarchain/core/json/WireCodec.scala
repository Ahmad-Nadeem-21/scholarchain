package scholarchain.core.json

import scala.util.control.NonFatal

import upickle.default.{Reader, Writer}

import scholarchain.core.validation.{ErrorCode, ValidationError, Validator}

/** JSON wire codec for every core record (uPickle, the project's one JSON library).
  *
  * Wire rules (schema version 1 of every record):
  *   - Field names are the Scala field names (camelCase). Every field is always written.
  *   - `Option` fields are written as the value or JSON `null`; a missing key is a decode error.
  *   - Enums are written as their frozen `wire` string.
  *   - `Map[String, _]` fields are JSON objects.
  *   - A key that is not a field of the record is a decode error (DecodeError), at the top level
  *     and inside every nested record; nothing is silently dropped. Map-field keys are data and
  *     stay free. This tightens the reader only: every valid record's JSON is unchanged, so no
  *     schema version changes (Phase 4 repair-05).
  *
  * `decode` is the only sanctioned way to read a record from the wire: it rejects a missing or null
  * `provenance` with MissingProvenance before structural decoding, then decodes, then runs the
  * record's validator. Nothing is defaulted.
  */
object WireCodec:
  def encode[A: Writer](a: A): String = upickle.default.write(a)
  def encodePretty[A: Writer](a: A): String = upickle.default.write(a, indent = 2)
  def toJson[A: Writer](a: A): ujson.Value = upickle.default.writeJs(a)

  def decode[A: Reader](json: String)(using v: Validator[A]): Either[Vector[ValidationError], A] =
    parse(json).flatMap(decodeValue[A])

  def decodeValue[A: Reader](value: ujson.Value)(using
      v: Validator[A]
  ): Either[Vector[ValidationError], A] =
    for
      _ <- provenancePresent(value, v.requiresProvenance)
      a <- read[A](value)
      _ <- { val es = v.errors(a, "$"); if es.isEmpty then Right(()) else Left(es) }
    yield a

  private def parse(json: String): Either[Vector[ValidationError], ujson.Value] =
    try Right(ujson.read(json))
    catch case NonFatal(e) => Left(Vector(ValidationError("$", ErrorCode.DecodeError, msg(e))))

  private def read[A: Reader](value: ujson.Value): Either[Vector[ValidationError], A] =
    try Right(upickle.default.read[A](value))
    catch case NonFatal(e) => Left(Vector(ValidationError("$", ErrorCode.DecodeError, msg(e))))

  private def provenancePresent(
      value: ujson.Value,
      required: Boolean
  ): Either[Vector[ValidationError], Unit] =
    if !required then Right(())
    else
      value match
        case o: ujson.Obj =>
          o.value.get("provenance") match
            case Some(_: ujson.Obj) => Right(())
            case _ =>
              Left(
                Vector(
                  ValidationError(
                    "$.provenance",
                    ErrorCode.MissingProvenance,
                    "record has no provenance object; records without provenance are rejected"
                  )
                )
              )
        case _ =>
          Left(Vector(ValidationError(
            "$",
            ErrorCode.DecodeError,
            "a record must be a JSON object"
          )))

  private def msg(e: Throwable): String =
    Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
