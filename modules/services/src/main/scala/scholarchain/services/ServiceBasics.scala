package scholarchain.services

import java.security.SecureRandom

/** The clock the services read, injected so a test is deterministic. Wall-clock milliseconds are
  * used for port refresh and session timestamps; `nanoTime` measures elapsed time and deadlines.
  */
trait ServiceClock:
  def epochMillis(): Long
  def nanoTime(): Long
  def epochSeconds(): Long = epochMillis() / 1000L

object ServiceClock:
  val system: ServiceClock = new ServiceClock:
    def epochMillis(): Long = System.currentTimeMillis()
    def nanoTime(): Long = System.nanoTime()

/** Where request IDs, trace IDs, span IDs and attempt IDs come from. */
trait IdSource:
  /** A request ID generated for a request that did not bring a well-formed `X-Request-Id`. */
  def requestId(): String

  /** A 32 lowercase-hex W3C trace ID that is not all zeros. */
  def traceId(): String

  /** A 16 lowercase-hex W3C span ID that is not all zeros. */
  def spanId(): String

  /** An ID unique to one received HTTP request, always generated here and never taken from the
    * client. It is the `requestId` storage records on a query session (`startedBy`): storage treats
    * a repeat with the SAME request ID as the same request's lost acknowledgement and lets it start
    * again, so a client-chosen `X-Request-Id` must never reach it.
    */
  def attemptId(): String

object IdSource:
  private val random = new SecureRandom()

  private def hex(bytes: Int): String =
    val b = new Array[Byte](bytes)
    random.nextBytes(b)
    b.map(x => f"${x & 0xff}%02x").mkString

  private def nonZero(bytes: Int): String =
    Iterator.continually(hex(bytes)).find(h => h.exists(_ != '0')).get

  val secure: IdSource = new IdSource:
    def requestId(): String = "req-" + hex(12)
    def traceId(): String = nonZero(16)
    def spanId(): String = nonZero(8)
    def attemptId(): String = "att-" + hex(16)

/** The request bounds, read from configuration (`services.max_question_chars`,
  * `services.max_request_body_bytes`, `services.session_retention_seconds`). Core checks their
  * relations: the question fits the planner prompt budget, and the body limit covers the worst case
  * of a question written as JSON unicode escapes (6 bytes per character).
  *
  * @param maxQuestionChars
  *   longest accepted question, in UTF-16 code units
  * @param maxBodyBytes
  *   largest accepted request body; larger is refused with 413 before the body is read
  * @param sessionTtlSeconds
  *   retention of a query session, which is also the idempotency window
  */
final case class ServiceLimits(maxQuestionChars: Int, maxBodyBytes: Int, sessionTtlSeconds: Long)

object ServiceLimits:
  def of(config: scholarchain.core.config.ServicesConfig): ServiceLimits =
    val s = config.services
    ServiceLimits(s.maxQuestionChars, s.maxRequestBodyBytes, s.sessionRetentionSeconds.toLong)
