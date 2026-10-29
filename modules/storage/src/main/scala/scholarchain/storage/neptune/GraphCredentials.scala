package scholarchain.storage.neptune

import scholarchain.storage.StorageError
import scholarchain.storage.s3.ObjectStoreRules

/** A reference to a credential, never the credential itself: the ARN of an IAM role the process
  * assumes, or of a Secrets Manager secret it reads at run time (CLAUDE.md, secrets rule). The only
  * accepted shape is an ARN, so a pasted access key, token or password is refused, and `toString`
  * never shows the reference (it may appear in logs). The string is available as `reference` for
  * the one adapter that resolves it.
  */
final class CredentialRef private (val reference: String):
  override def toString: String = "CredentialRef(<redacted>)"
  override def equals(other: Any): Boolean = other match
    case c: CredentialRef => c.reference == reference
    case _ => false
  override def hashCode: Int = reference.hashCode

object CredentialRef:
  val MaxChars: Int = 512

  private val Shape =
    ("^arn:aws(-[a-z]+)*:(iam|secretsmanager):[a-z0-9-]*:[0-9]{12}:" +
      "(role/[A-Za-z0-9/_+=.@-]{1,256}|secret:[A-Za-z0-9/_+=.@-]{1,256})$").r

  /** The refusal message never repeats the text: it may be key material. */
  def parse(text: String): Either[StorageError, CredentialRef] =
    if text == null || text.length > MaxChars || !Shape.matches(text) then
      Left(
        StorageError.InvalidArgument(
          "malformed credential reference: expected an IAM role ARN or a Secrets Manager secret ARN"
        )
      )
    else Right(new CredentialRef(text))

/** The credential type of the RUNTIME (read) path. It is the only credential the read port, the
  * query layer and their executors accept. It maps to an IAM role that holds only
  * `neptune-db:ReadDataViaQuery` (the policy itself is infra-engineer's, Phase 12 backlog, D-28
  * item 4).
  */
final class ReaderCredential private (val ref: CredentialRef):
  override def toString: String = "ReaderCredential(<redacted>)"

object ReaderCredential:
  def apply(ref: CredentialRef): ReaderCredential = new ReaderCredential(ref)

/** The credential type of the LOADER path, the only writer (D-25 item 5). It is unrelated to
  * [[ReaderCredential]] (neither is a subtype of the other), and it can be created only inside the
  * `scholarchain.storage` package, so rag and services cannot make one.
  */
final class WriterCredential private (val ref: CredentialRef):
  override def toString: String = "WriterCredential(<redacted>)"

object WriterCredential:
  private[storage] def apply(ref: CredentialRef): WriterCredential = new WriterCredential(ref)

/** Where a Neptune cluster listens: a lower-case host name and a port. It comes from configuration
  * (`SCHOLARCHAIN_NEPTUNE_ENDPOINT`), never from code.
  */
final class GraphEndpoint private (val host: String, val port: Int):
  override def toString: String = s"$host:$port"
  override def equals(other: Any): Boolean = other match
    case e: GraphEndpoint => e.host == host && e.port == port
    case _ => false
  override def hashCode: Int = host.hashCode * 31 + port

object GraphEndpoint:
  val DefaultPort: Int = 8182
  private val HostShape = "^[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?$".r

  /** `host` or `host:port`. */
  def parse(text: String): Either[StorageError, GraphEndpoint] =
    if text == null then Left(StorageError.InvalidArgument("graph endpoint is missing"))
    else
      val (host, portText) = text.lastIndexOf(':') match
        case -1 => (text, None)
        case i => (text.substring(0, i), Some(text.substring(i + 1)))
      val port = portText.fold(Option(DefaultPort))(p =>
        if p.nonEmpty && p.length <= 5 && p.forall(c => c >= '0' && c <= '9') then
          Some(p.toInt).filter(n => n >= 1 && n <= 65535)
        else None
      )
      if !HostShape.matches(host) || port.isEmpty then
        Left(
          StorageError.InvalidArgument(
            s"malformed graph endpoint ${ObjectStoreRules.show(text.take(64))}"
          )
        )
      else Right(new GraphEndpoint(host, port.get))

/** Everything the RUNTIME path needs to reach the graph: an endpoint and a read-only credential. A
  * writer credential does not type-check here.
  */
final class ReadOnlyGraphConnection(val endpoint: GraphEndpoint, val credential: ReaderCredential):
  override def toString: String = s"ReadOnlyGraphConnection($endpoint, <redacted>)"

/** What the LOADER path needs to write to the graph. Only code inside `scholarchain.storage` can
  * construct it, and it takes only a [[WriterCredential]].
  */
final class WriterGraphConnection private[storage] (
    val endpoint: GraphEndpoint,
    val credential: WriterCredential
):
  override def toString: String = s"WriterGraphConnection($endpoint, <redacted>)"

/** A graph write target that holds its writer connection: what a real Neptune adapter for the
  * loader implements. The loader accepts a [[GraphTarget]]; no read-only type is one, so a reader
  * connection cannot be turned into a target the loader accepts.
  */
trait CredentialedGraphTarget extends GraphTarget:
  def connection: WriterGraphConnection
