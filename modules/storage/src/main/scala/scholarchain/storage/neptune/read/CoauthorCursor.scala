package scholarchain.storage.neptune.read

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

import scala.util.Try

import scholarchain.core.ids.{Digest, ResearcherId, RunId}
import scholarchain.storage.StorageError

/** The opaque cursor of the `coauthors-page-v1` keyset read (P-5, Phase 10).
  *
  * What it carries: the run it was issued for, the window key, the researcher whose coauthors are
  * paged, and the last coauthor researcher ID the previous page ended on (`after`). Nothing else.
  * The next page asks for coauthors whose ID sorts strictly after `after`, so the page chain is a
  * stable total order by coauthor researcher ID and does not depend on offsets or on how many rows
  * earlier pages held.
  *
  * Format: `cc1.<base64url(JSON)>.<32 hex>`. The hex is the first 128 bits of a domain-separated
  * SHA-256 of the JSON. It is an integrity check (a cursor that was cut, edited or invented fails),
  * not a secret: nothing here needs one. A forged cursor cannot widen access, because the run,
  * window and researcher it names are compared with the request and the run the port is pinned to
  * ([[GraphQueries.render]]), and `after` only ever becomes a bound query parameter. A cursor from
  * another run, window or researcher is refused, never silently reset to the first page.
  *
  * Refusals are `StorageError.InvalidArgument` whose text never echoes the cursor.
  */
object CoauthorCursor:
  val Prefix: String = "cc1."
  val MaxChars: Int = 1024
  private val Domain = "scholarchain/coauthors-cursor/v1"
  private val WindowKey = "^[0-9]{4}-[0-9]{4}$".r
  private val Keys = Set("v", "run", "window", "researcher", "after")

  final case class Fields(runId: String, window: String, researcherId: String, after: String)

  private def sum(payload: String): String =
    Digest.sha256Hex(s"$Domain\n$payload".getBytes(UTF_8)).take(32)

  def encode(f: Fields): String =
    val payload = ujson.write(
      ujson.Obj(
        "v" -> 1,
        "run" -> f.runId,
        "window" -> f.window,
        "researcher" -> f.researcherId,
        "after" -> f.after
      )
    )
    Prefix + Base64.getUrlEncoder.withoutPadding.encodeToString(payload.getBytes(UTF_8)) + "." +
      sum(payload)

  private def bad: StorageError =
    StorageError.InvalidArgument("cursor is malformed or was altered")

  def decode(text: String): Either[StorageError, Fields] =
    if text == null || text.length > MaxChars || !text.startsWith(Prefix) then Left(bad)
    else
      text.drop(Prefix.length).split("\\.", -1).toVector match
        case Vector(body, checksum) =>
          val parsed =
            for
              bytes <- Try(Base64.getUrlDecoder.decode(body)).toOption
              payload = new String(bytes, UTF_8)
              if sum(payload) == checksum
              json <- Try(ujson.read(payload)).toOption
              obj <- json.objOpt
              if obj.value.keySet == Keys
              v <- obj.value("v").numOpt
              if v == 1.0
              run <- obj.value("run").strOpt
              window <- obj.value("window").strOpt
              researcher <- obj.value("researcher").strOpt
              after <- obj.value("after").strOpt
              if RunId.isValid(run) && WindowKey.matches(window) &&
                ResearcherId.isAnchored(researcher) && ResearcherId.isAnchored(after)
            yield Fields(run, window, researcher, after)
          parsed.toRight(bad)
        case _ => Left(bad)
