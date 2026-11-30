package scholarchain.storage.aws

import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

import scala.jdk.CollectionConverters.*

/** Values the failure text must never show (the bucket, the account ID, endpoints). A program
  * registers its configured values once, at start; [[CauseChain]] replaces each with
  * `<configured-value>` before any SDK message is printed. Process-wide and add-only.
  */
object FailureRedaction:
  private val MinLength = 4
  private val known = ConcurrentHashMap.newKeySet[String]()
  private val causeChainOn = new java.util.concurrent.atomic.AtomicBoolean(false)

  /** Registers settings values to hide. Null, empty and very short values are ignored. */
  def register(values: Iterable[String]): Unit =
    values.foreach(v => if v != null && v.trim.length >= MinLength then known.add(v.trim))

  /** The process-level opt-in for the redacted cause chain, for LAPTOP mains only
    * (`LocalVectorLoadMain` and the offline retrieval main). Default OFF: without this call no
    * store adapter ever echoes exception text (D-C4). It also registers the configured values to
    * hide (vector bucket, account ID, endpoints). Never call it from the services runtime or any
    * ECS entry point. Process-wide, add-only for the registrations, and it cannot be undone by
    * production code.
    */
  def enableForLaptopMain(register: Iterable[String] = Nil): Unit =
    this.register(register)
    causeChainOn.set(true)

  /** True once a laptop main opted in. */
  private[storage] def causeChainEnabled: Boolean = causeChainOn.get()

  private[aws] def registered: Vector[String] =
    known.asScala.toVector.sortBy(v => -v.length) // longest first, so a prefix cannot split one

  /** Test hook: forgets every registered value and switches the opt-in off. */
  private[storage] def clear(): Unit =
    known.clear()
    causeChainOn.set(false)

/** A bounded, redacted rendering of an exception's cause chain, for the one case where the SDK's
  * class and status carry no information: a client-side failure such as an unresolvable credentials
  * provider ("status none, client-side"). Attached only after a laptop main opted in with
  * [[FailureRedaction.enableForLaptopMain]]; otherwise never.
  *
  * Approach (the message of an SDK exception can quote anything):
  *   1. at most [[MaxLevels]] levels (the exception, then its causes), each at most
  *      [[MaxLevelChars]] characters (a longer level keeps its first [[HeadChars]] and its tail);
  *   2. every value registered with [[FailureRedaction]] (bucket, account ID, endpoint) and every
  *      extra value the caller passes (the resource name) becomes `<configured-value>`;
  *   3. patterns: ARNs, 12-digit account IDs, URLs, AWS host names, access key IDs, `key=value`
  *      pairs whose key names a token, secret, password or key, long token-like runs (40 or more
  *      base64 characters), the user's home directory;
  *   4. non-ASCII and control characters are dropped, whitespace is collapsed.
  * A level is `ClassSimpleName: message` (the class alone when there is no message).
  */
private[storage] object CauseChain:
  val MaxLevels = 5
  val MaxLevelChars = 1000

  /** A level longer than [[MaxLevelChars]] keeps its first [[HeadChars]] and the rest of the budget
    * from its END, joined by [[Gap]]: the SDK's credentials-chain message puts the long provider
    * list first and the per-provider reasons last.
    */
  val HeadChars = 300
  val Gap = " ... "

  /** Separates the one-line summary from the cause levels inside a
    * [[scholarchain.storage.StorageError]] message; the loader prints each level on its own line.
    */
  val Sep = " || cause: "

  private val Arn =
    Pattern.compile("arn:[A-Za-z0-9-]*:[A-Za-z0-9-]*:[A-Za-z0-9-]*:[0-9]*:[^\\s,;\"')]+")
  private val Url = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://[^\\s,;\"')]+")
  private val Host =
    Pattern.compile("[A-Za-z0-9.-]+\\.(?:amazonaws\\.com|amazonaws\\.com\\.cn|api\\.aws|on\\.aws)")
  private val Account = Pattern.compile("(?<![0-9])[0-9]{12}(?![0-9])")
  private val KeyId = Pattern.compile("\\b(?:AKIA|ASIA|AIDA|AROA)[A-Z0-9]{12,}\\b")
  private val Secretish = Pattern.compile(
    "(?i)\\b([A-Za-z_.-]*(?:token|secret|password|passwd|accesskey|access_key|credential|session)[A-Za-z_.-]*)(?<!Provider)(?<!Providers)\\s*[=:]\\s*\\S+"
  )
  private val LongRun = Pattern.compile("[A-Za-z0-9+/_=-]{40,}")

  private def redact(text: String, extra: Seq[String]): String =
    val values = (FailureRedaction.registered ++ extra.filter(v => v != null && v.trim.length >= 4))
      .map(_.trim).distinct.sortBy(v => -v.length)
    var s = text
    values.foreach(v => s = s.replace(v, "<configured-value>"))
    Option(System.getProperty("user.home")).filter(_.length >= 4).foreach { h =>
      s = s.replace(h, "<home>").replace(h.replace('\\', '/'), "<home>")
    }
    s = Arn.matcher(s).replaceAll("<arn>")
    s = Url.matcher(s).replaceAll("<url>")
    s = Host.matcher(s).replaceAll("<aws-host>")
    s = KeyId.matcher(s).replaceAll("<key-id>")
    s = Secretish.matcher(s).replaceAll("$1=<redacted>")
    s = Account.matcher(s).replaceAll("<account-id>")
    s = LongRun.matcher(s).replaceAll("<redacted>")
    s

  /** A resource string for a failure head line: every registered value becomes `<configured-value>`
    * and any 12-digit account ID `<account-id>`.
    */
  def maskResource(resource: String): String =
    var s = resource
    FailureRedaction.registered.foreach(v => s = s.replace(v, "<configured-value>"))
    Account.matcher(s).replaceAll("<account-id>")

  private def clean(s: String): String =
    s.filter(c => c >= 0x20 && c <= 0x7e).replaceAll("\\s+", " ").trim

  private def cut(line: String): String =
    if line.length <= MaxLevelChars then line
    else line.take(HeadChars) + Gap + line.takeRight(MaxLevelChars - HeadChars - Gap.length)

  /** The levels, outermost first. `extra` are more values to hide (for example the resource). */
  def levels(e: Throwable, extra: Seq[String] = Nil): Vector[String] =
    val seen = new java.util.IdentityHashMap[Throwable, Boolean]()
    Iterator
      .iterate(e)(_.getCause)
      .takeWhile { t =>
        val fresh = t != null && !seen.containsKey(t)
        if fresh then seen.put(t, true)
        fresh
      }
      .take(MaxLevels)
      .map { t =>
        val cls = Option(t.getClass.getSimpleName).filter(_.nonEmpty).getOrElse("anonymous")
        val msg = Option(t.getMessage).map(m => redact(clean(m), extra)).getOrElse("")
        val line = if msg.isEmpty then cls else s"$cls: $msg"
        cut(line)
      }
      .toVector

  /** `Sep` followed by the levels joined with `Sep`; empty when there is nothing to show. */
  def suffix(e: Throwable, extra: Seq[String] = Nil): String =
    levels(e, extra).zipWithIndex.map((l, i) => s"$Sep${i + 1}: $l").mkString
