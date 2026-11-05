package scholarchain.storage.aws

import scala.util.control.NonFatal

import scholarchain.storage.StorageError
import scholarchain.storage.neptune.read.{GraphQueryExecutor, RenderedQuery}
import scholarchain.storage.neptune.ReadOnlyGraphConnection

/** The real [[GraphQueryExecutor]]: the closed read templates sent to Neptune as openCypher over
  * HTTPS, signed with SigV4 by the SDK (`ExecuteOpenCypherQuery`, service `neptune-db`).
  *
  * It sends exactly two things from a [[RenderedQuery]]: the template's constant `text` and the
  * parameter JSON (`parameters`). No value is ever written into text; `RenderedQuery` can be made
  * only inside `scholarchain.storage` and only by `GraphQueries`, which checks and binds every
  * request.
  *
  * Defence in depth, because the runtime must be read-only: the executor refuses (before any call)
  * a text that does not start with `MATCH` or that holds a write clause or a procedure call. The
  * runtime role holds `neptune-db:ReadDataViaQuery` only, so the service refuses a write as well.
  *
  * Results are the `results` rows as JSON; a missing or non-list `results` is refused
  * (`StorageError.Invalid`). The row count and shape are checked by the read port, as for any
  * executor. One wire attempt per call: only the port's bounded policy retries.
  */
final class SdkGraphQueryExecutor(
    wire: NeptuneQueryWire,
    val connection: ReadOnlyGraphConnection,
    onClose: () => Unit = () => ()
) extends GraphQueryExecutor:

  def close(): Unit = onClose()

  def execute(query: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
    SdkGraphQueryExecutor.readOnlyText(query.text).flatMap { _ =>
      val params = Option.when(query.parameters.nonEmpty)(query.parametersJson)
      try
        val response = wire.executeOpenCypher(
          NeptuneTranslation.queryRequest(query.text, params, query.timeoutMillis)
        )
        NeptuneTranslation.rows(response.results(), query.template.id)
      catch case NonFatal(e) => Left(NeptuneFailures.failure("ExecuteOpenCypherQuery", e))
    }

object SdkGraphQueryExecutor:
  private val WriteWord =
    "(?i)\\b(create|merge|set|delete|detach|remove|drop|foreach|call|load)\\b".r

  /** A read text starts with `MATCH` and holds none of the write clauses or `CALL`. */
  def readOnlyText(text: String): Either[StorageError, String] =
    if text == null || !text.startsWith("MATCH ") then
      Left(StorageError.InvalidArgument("the runtime graph path sends read templates only"))
    else if WriteWord.findFirstIn(text).isDefined then
      Left(
        StorageError.InvalidArgument("the runtime graph path refuses a text with a write clause")
      )
    else Right(text)
