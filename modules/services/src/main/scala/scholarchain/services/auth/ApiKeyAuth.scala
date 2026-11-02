package scholarchain.services.auth

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

import scholarchain.storage.dynamodb.QuerySessions

/** What a key may do. A key lists the permissions it holds; a route names the one it needs.
  *   - `Query`: start and read queries (`POST /v1/query`);
  *   - `Read`: read evidence, graph and job state;
  *   - `Audit`: read the explain/audit record of a query;
  *   - `Metrics`: scrape `/metrics`.
  */
enum Permission(val wire: String):
  case Query extends Permission("query")
  case Read extends Permission("read")
  case Audit extends Permission("audit")
  case Metrics extends Permission("metrics")

object Permission:
  def parse(wire: String): Option[Permission] = values.find(_.wire == wire)

/** The caller, derived from the verified key ID and nothing the client sends. It is the principal
  * storage keys query sessions by, so two callers that choose the same Idempotency-Key never share
  * a session. Its format is whatever storage accepts as a principal: the check is storage's own
  * (`QuerySessions.sessionIdFor`), not a copy of its pattern.
  */
final class Principal private (val keyId: String):
  override def equals(o: Any): Boolean = o match
    case p: Principal => p.keyId == keyId
    case _ => false
  override def hashCode(): Int = keyId.hashCode
  override def toString: String = s"Principal($keyId)"

object Principal:
  private val ProbeKey = "principal-format-check"

  def of(keyId: String): Option[Principal] =
    Option.when(keyId != null && QuerySessions.sessionIdFor(keyId, ProbeKey).isRight)(
      new Principal(keyId)
    )

/** A verified caller. */
final case class Authenticated(principal: Principal, permissions: Set[Permission])

/** Why a request is not authenticated. The API answers every case but [[Unavailable]] with the same
  * 401 body, so a caller cannot tell a wrong key from an unknown one.
  */
enum AuthFailure:
  case Missing, Malformed, Unknown, WrongSecret
  case Unavailable

/** The authentication port. The production verifier (backed by the Secrets Manager secret named by
  * `services.api_auth_secret_arn`) arrives with the adapters; [[HashedApiKeyVerifier]] is the
  * comparison logic it will use over an [[ApiKeyStore]].
  */
trait ApiKeyVerifier:
  def verify(bearerToken: String): Either[AuthFailure, Authenticated]

/** One stored key: its public ID, the SHA-256 of its secret part, and what it may do. The secret
  * itself is never stored or held after a request is verified.
  */
final class StoredApiKey private (
    val keyId: String,
    private[auth] val secretSha256: Array[Byte],
    val permissions: Set[Permission]
):
  override def toString: String = s"StoredApiKey($keyId)"

object StoredApiKey:
  /** `sha256Hex` is 64 lowercase hex characters. */
  def of(
      keyId: String,
      sha256Hex: String,
      permissions: Set[Permission]
  ): Either[String, StoredApiKey] =
    if !ApiKeys.KeyIdPattern.matches(Option(keyId).getOrElse("")) || Principal.of(keyId).isEmpty
    then Left("the key ID is not acceptable")
    else if sha256Hex == null || !"^[0-9a-f]{64}$".r.matches(sha256Hex) then
      Left("the secret hash is not 64 lowercase hex characters")
    else if permissions == null || permissions.isEmpty then Left("a key needs a permission")
    else Right(new StoredApiKey(keyId, ApiKeys.fromHex(sha256Hex), permissions))

/** Where stored keys come from (the adapter reads and caches the Secrets Manager secret). A failure
  * is `Left`, and the verifier then fails closed.
  */
trait ApiKeyStore:
  def keys(): Either[String, Vector[StoredApiKey]]

object ApiKeys:
  /** A bearer token is `<keyId>~<secret>`; `~` cannot appear in a key ID, so the split is exact. */
  val KeyIdPattern = "^[A-Za-z0-9][A-Za-z0-9._:@-]{0,63}$".r
  val SecretPattern = "^[A-Za-z0-9_-]{32,128}$".r
  val MaxTokenChars = 256

  def sha256(secret: String): Array[Byte] =
    MessageDigest.getInstance("SHA-256").digest(secret.getBytes(UTF_8))

  def sha256Hex(secret: String): String = sha256(secret).map(b => f"${b & 0xff}%02x").mkString

  private[auth] def fromHex(hex: String): Array[Byte] =
    hex.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  /** The bearer token of an `Authorization` header value: exactly `Bearer <token>`. */
  def bearerOf(headerValue: String): Either[AuthFailure, String] =
    if headerValue == null then Left(AuthFailure.Missing)
    else
      val prefix = "Bearer "
      if headerValue.length <= prefix.length ||
        !headerValue.regionMatches(true, 0, prefix, 0, prefix.length)
      then Left(AuthFailure.Malformed)
      else
        val token = headerValue.substring(prefix.length)
        if token.length > MaxTokenChars || token.exists(c => c <= ' ' || c > '~') then
          Left(AuthFailure.Malformed)
        else Right(token)

/** Verifies a bearer token against stored SHA-256 hashes in constant time.
  *
  * The token's key ID selects one stored key; the secret part is hashed and compared with
  * `MessageDigest.isEqual`, which does not stop at the first differing byte. An unknown key ID is
  * compared against a fixed dummy hash, so the time does not tell a known ID from an unknown one.
  * SHA-256 (no salt, no stretching) is right for this use because the secret is a long random
  * machine-generated value, not a password.
  *
  * There is no bypass: a missing store, an empty store, an unreadable store or a malformed token
  * never authenticates.
  */
final class HashedApiKeyVerifier(store: ApiKeyStore) extends ApiKeyVerifier:
  private val dummy: Array[Byte] = ApiKeys.sha256("no-such-key")

  def verify(bearerToken: String): Either[AuthFailure, Authenticated] =
    parse(bearerToken) match
      case None => Left(AuthFailure.Malformed)
      case Some((keyId, secret)) =>
        store.keys() match
          case Left(_) => Left(AuthFailure.Unavailable)
          case Right(all) =>
            val presented = ApiKeys.sha256(secret)
            all.find(_.keyId == keyId) match
              case None =>
                MessageDigest.isEqual(presented, dummy)
                Left(AuthFailure.Unknown)
              case Some(key) =>
                if !MessageDigest.isEqual(presented, key.secretSha256) then
                  Left(AuthFailure.WrongSecret)
                else
                  Principal.of(key.keyId) match
                    case Some(p) => Right(Authenticated(p, key.permissions))
                    case None => Left(AuthFailure.Malformed)

  private def parse(token: String): Option[(String, String)] =
    if token == null then None
    else
      token.indexOf('~') match
        case i if i > 0 =>
          val id = token.substring(0, i)
          val secret = token.substring(i + 1)
          Option.when(ApiKeys.KeyIdPattern.matches(id) && ApiKeys.SecretPattern.matches(secret))(
            (id, secret)
          )
        case _ => None
