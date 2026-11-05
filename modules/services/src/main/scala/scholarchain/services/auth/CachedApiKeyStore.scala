package scholarchain.services.auth

import java.util.Arrays

import scala.util.control.NonFatal

import scholarchain.services.ServiceClock

/** One read of the secret that holds the API keys: its bytes, or a fixed text that says only that
  * the read failed. The production implementation adapts storage's `SecretSource`
  * (`wiring/AwsWiring.scala`); this file knows nothing of Secrets Manager.
  */
trait KeySecretReader:
  def read(): Either[String, Array[Byte]]

/** The API key store over a [[KeySecretReader]] with a bounded cache.
  *
  * '''Secret format''' (the value a human puts in the Secrets Manager secret, outside agent
  * sessions; it holds hashes, never a key's secret half):
  * {{{
  * {"keys":[{"keyId":"alice","sha256":"<64 lowercase hex>","permissions":["query","read"]}]}
  * }}}
  * Between 1 and [[CachedApiKeyStore.MaxKeys]] keys; key IDs are distinct; every permission is one
  * of `query`, `read`, `audit`, `metrics`. A secret that does not match is refused as a whole (no
  * partial key set), so a typo never silently drops or widens a key.
  *
  * '''Cache.''' The parsed key set of the one secret is kept for `ttlMs` (the cache holds one
  * entry, so its size is the key-count bound above). When the entry is older, one caller re-reads
  * the secret while the others wait on the lock and then see the fresh entry. A failed read is
  * remembered for `failureHoldMs`: requests in that time fail at once (the verifier answers 503)
  * instead of each waiting for another doomed read. A failed or malformed read DROPS the cached
  * keys: once the TTL has passed no old key set is served, so a revoked key is not kept alive by an
  * outage (fail closed).
  *
  * '''No echo.''' Errors are fixed texts. Neither the secret bytes nor any key is logged, returned
  * or placed in an exception; the byte buffer is zeroed after parsing.
  *
  * @param ttlMs
  *   how long a good key set is reused; the wiring passes `services.port_refresh_interval_ms` (core
  *   has no key of its own for this, see the report)
  * @param failureHoldMs
  *   how long a failed read is remembered; the wiring passes `services.retry_backoff_max_ms`
  */
final class CachedApiKeyStore(
    reader: KeySecretReader,
    ttlMs: Long,
    failureHoldMs: Long,
    clock: ServiceClock
) extends ApiKeyStore:
  require(ttlMs > 0, "ttlMs must be above 0")
  require(failureHoldMs >= 0, "failureHoldMs must be 0 or more")

  private var cached: Option[(Vector[StoredApiKey], Long)] = None
  private var failedAtNanos: Option[Long] = None
  private var reads = 0

  /** How many times the secret was read (for tests and metrics). */
  def secretReads: Int = synchronized(reads)

  def keys(): Either[String, Vector[StoredApiKey]] = synchronized {
    val now = clock.nanoTime()
    cached.filter((_, until) => now < until) match
      case Some((ks, _)) => Right(ks)
      case None =>
        cached = None
        if failedAtNanos.exists(at => (now - at) / 1000000L < failureHoldMs) then
          Left(CachedApiKeyStore.Unreadable)
        else refresh(now)
  }

  private def refresh(now: Long): Either[String, Vector[StoredApiKey]] =
    reads += 1
    val result =
      try
        reader.read() match
          case Left(_) => Left(CachedApiKeyStore.Unreadable)
          case Right(bytes) =>
            try CachedApiKeyStore.parse(bytes)
            finally Arrays.fill(bytes, 0.toByte)
      catch case NonFatal(_) => Left(CachedApiKeyStore.Unreadable)
    result match
      case Right(ks) =>
        failedAtNanos = None
        cached = Some((ks, now + ttlMs * 1000000L))
        Right(ks)
      case Left(e) =>
        failedAtNanos = Some(now)
        Left(e)

object CachedApiKeyStore:
  /** Most keys one secret may hold: a format bound that also bounds the cache. */
  val MaxKeys: Int = 64

  val Unreadable = "the key secret could not be read"
  val Malformed = "the key secret is malformed"

  /** The key set of a secret's bytes, or [[Malformed]]. */
  def parse(bytes: Array[Byte]): Either[String, Vector[StoredApiKey]] =
    try
      val root = ujson.read(bytes)
      val arr = root.obj("keys").arr.toVector
      val parsed = arr.map { k =>
        val o = k.obj
        val perms = o("permissions").arr.toVector.map(p => Permission.parse(p.str))
        if perms.isEmpty || perms.exists(_.isEmpty) then Left(Malformed)
        else
          StoredApiKey
            .of(o("keyId").str, o("sha256").str, perms.flatten.toSet)
            .left
            .map(_ => Malformed)
      }
      val keys = parsed.collect { case Right(k) => k }
      if arr.isEmpty || arr.size > MaxKeys || keys.size != arr.size then Left(Malformed)
      else if keys.map(_.keyId).distinct.size != keys.size then Left(Malformed)
      else Right(keys)
    catch case NonFatal(_) => Left(Malformed)
