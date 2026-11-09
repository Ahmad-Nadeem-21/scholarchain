package scholarchain.storage.modelcall

import software.amazon.awssdk.core.exception.SdkClientException

import scholarchain.storage.StorageError

/** Recognises an [[SdkClientException]] caused by credential resolution (Phase 14, M2 task B): the
  * credentials-provider chain failing, an SSO profile whose modules are not on the classpath, an
  * expired token, no provider. Retrying cannot cure these, so they are `Permanent`.
  *
  * The SDK has no distinct exception class for this, so detection also looks at the SDK's fixed
  * message wording along the cause chain. A message is used ONLY to classify and is never copied
  * into an error: the text names the simple class names of the chain, nothing else.
  */
object CredentialFailure:

  private val MaxChain = 8
  private val MaxText = 200

  private val Markers = Vector("unable to load credentials", "failed to load credentials")

  private def chain(e: Throwable): Vector[Throwable] =
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile(_ != null)
      .take(MaxChain)
      .toVector

  private def credentialLike(t: Throwable): Boolean =
    val msg = Option(t.getMessage).getOrElse("").toLowerCase(java.util.Locale.ROOT)
    Markers.exists(msg.contains) ||
    (msg.contains("credentials") && (msg.contains("sso") || msg.contains("expired") ||
      msg.contains("provider"))) ||
    t.getClass.getName.startsWith("software.amazon.awssdk.services.sso")

  /** True for an SDK client fault whose cause chain shows a credential-resolution failure. */
  def isCredentialFailure(e: Throwable): Boolean =
    e.isInstanceOf[SdkClientException] && chain(e).exists(credentialLike)

  /** Fixed-form ASCII text naming only the class chain, bounded. */
  def describe(e: Throwable): String =
    val names = chain(e).map { t =>
      val n = t.getClass.getSimpleName
      if n.isEmpty then "anonymous" else n
    }
    val text =
      "credentials could not be resolved (permanent, not retried); cause classes: " +
        names.mkString(" <- ")
    StorageError.ascii(text.take(MaxText))
