package scholarchain.storage.aws

import scala.util.control.NonFatal

import scholarchain.storage.StorageError
import scholarchain.storage.neptune.ReadOnlyGraphConnection
import scholarchain.storage.neptune.read.{CountQuery, GraphCountExecutor}

/** The real [[GraphCountExecutor]]: a closed count text sent to Neptune as openCypher over HTTPS
  * (`ExecuteOpenCypherQuery`, SigV4), read-only like [[SdkGraphQueryExecutor]]: it refuses, before
  * any call, a text that does not start with `MATCH` or holds a write clause. It sends the constant
  * text and no parameters. The wire type is [[NeptuneQueryWire]], which has no write call.
  *
  * The answer must be exactly one row with a whole, non-negative `c`; anything else is
  * `StorageError.Invalid`. Failures map like every Neptune call (no SDK message is echoed).
  */
final class SdkGraphCountExecutor(
    wire: NeptuneQueryWire,
    val connection: ReadOnlyGraphConnection,
    onClose: () => Unit = () => ()
) extends GraphCountExecutor:

  def close(): Unit = onClose()

  def count(query: CountQuery, timeoutMillis: Long): Either[StorageError, Long] =
    SdkGraphQueryExecutor.readOnlyText(query.text).flatMap { _ =>
      try
        val response = wire.executeOpenCypher(
          NeptuneTranslation.queryRequest(query.text, None, timeoutMillis)
        )
        NeptuneTranslation.rows(response.results(), "count").flatMap(SdkGraphCountExecutor.single)
      catch case NonFatal(e) => Left(NeptuneFailures.failure("ExecuteOpenCypherQuery", e))
    }

object SdkGraphCountExecutor:
  /** 2^53: the largest whole number a JSON double keeps exactly. */
  private val MaxExact: Double = 9007199254740992.0

  private[aws] def single(rows: Vector[ujson.Value]): Either[StorageError, Long] =
    def bad(why: String) =
      Left(StorageError.Invalid("neptune count result", Vector(why)))
    rows match
      case Vector(o: ujson.Obj) =>
        o.value.get("c") match
          case Some(ujson.Num(n)) if n >= 0 && n <= MaxExact && n == math.floor(n) =>
            Right(n.toLong)
          case _ => bad("the row has no whole non-negative count `c`")
      case _ => bad("a count answers with exactly one row")
