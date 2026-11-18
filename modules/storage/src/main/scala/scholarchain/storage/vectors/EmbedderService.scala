package scholarchain.storage.vectors

import java.time.{Duration, Instant}
import java.util.concurrent.{CountDownLatch, Executors, ThreadFactory, TimeUnit}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong, AtomicReference}

import scala.annotation.tailrec
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import scholarchain.core.modelcall.{ModelCallError, TextEmbedder}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.s3.ObjectStoreRules

/** How one embedder task works. None of these is a deployment value: the entry point reads them
  * from flags (see `EmbedderArgs`) and the working defaults here are the ones the task sizing in
  * the Phase 15 report assumes.
  *
  * @param concurrency
  *   worker threads inside one task, 1 to [[EmbedderSettings.MaxConcurrency]]. Each thread holds at
  *   most one received batch, so memory is bounded by `concurrency * receiveBatch` texts (a summary
  *   text is at most `SummaryDecoder.MaxTextBytes`, 256 KiB, and a few KiB in practice)
  * @param receiveBatch
  *   messages per `ReceiveMessage`, 1 to 10; also the most vectors in one `PutVectors` call
  * @param transientBackoff
  *   how long a message stays hidden, and a worker pauses, after a transient fault outlasted the
  *   bounded retries (Bedrock throttling, S3 Vectors or S3 faults). The message is not deleted
  * @param poisonBackoff
  *   how long a message that cannot be done (bad text, key conflict, model refusal) stays hidden
  *   before its next delivery. It is never deleted: SQS redrive moves it to the dead-letter queue
  *   after `maxReceiveCount` receives
  * @param emptyPollPause
  *   pause of a worker after a receive that returned nothing (the long poll already waited)
  * @param idleExit
  *   exit when no batch was received for this long and none is being handled; `None` runs until
  *   [[EmbedderService.stop]] (service mode)
  * @param maxConsecutiveReceiveFailures
  *   consecutive failed receives (each already retried by the queue decorator) after which the task
  *   stops with that error, so ECS restarts it instead of the task spinning against a dead queue
  */
final case class EmbedderSettings(
    concurrency: Int,
    receiveBatch: Int,
    transientBackoff: Duration,
    poisonBackoff: Duration,
    emptyPollPause: Duration,
    idleExit: Option[Duration],
    maxConsecutiveReceiveFailures: Int,
    metricsEvery: Duration
)

object EmbedderSettings:
  val MaxConcurrency: Int = 8

  val Default: EmbedderSettings = EmbedderSettings(
    concurrency = 2,
    receiveBatch = 5,
    transientBackoff = Duration.ofSeconds(10),
    poisonBackoff = Duration.ofSeconds(20),
    emptyPollPause = Duration.ofSeconds(1),
    idleExit = None,
    maxConsecutiveReceiveFailures = 20,
    metricsEvery = Duration.ofSeconds(30)
  )

  def check(s: EmbedderSettings, limits: QueueLimits = QueueLimits.Default): Vector[String] =
    if s == null then Vector("embedder settings are missing")
    else
      Option.when(s.concurrency < 1 || s.concurrency > MaxConcurrency)(
        s"concurrency is outside 1..$MaxConcurrency"
      ).toVector ++
        Option.when(s.receiveBatch < 1 || s.receiveBatch > limits.maxBatch)(
          s"receive batch is outside 1..${limits.maxBatch}"
        ).toVector ++
        Option.when(s.transientBackoff.isNegative || s.transientBackoff.getSeconds > 3600)(
          "transient back-off is outside 0..3600 seconds"
        ).toVector ++
        Option.when(s.poisonBackoff.isNegative || s.poisonBackoff.getSeconds > 3600)(
          "poison back-off is outside 0..3600 seconds"
        ).toVector ++
        Option.when(s.emptyPollPause.isNegative || s.emptyPollPause.getSeconds > 60)(
          "empty-poll pause is outside 0..60 seconds"
        ).toVector ++
        Option.when(s.idleExit.exists(_.isNegative))("idle exit is negative").toVector ++
        Option.when(s.maxConsecutiveReceiveFailures < 1)(
          "max consecutive receive failures must be at least 1"
        ).toVector ++
        Option.when(s.metricsEvery.isNegative || s.metricsEvery.isZero)(
          "metrics interval must be positive"
        ).toVector

/** Counters of one embedder task. Thread-safe; a snapshot is one log line (identifiers and counts
  * only, never a text, a vector or a secret).
  */
final class EmbedderMetrics:
  private val received_ = new AtomicLong
  private val redelivered_ = new AtomicLong
  private val embedded_ = new AtomicLong
  private val reused_ = new AtomicLong
  private val unchanged_ = new AtomicLong
  private val putCalls_ = new AtomicLong
  private val putVectors_ = new AtomicLong
  private val acked_ = new AtomicLong
  private val poisoned_ = new AtomicLong
  private val transientAborts_ = new AtomicLong
  private val shutdownReleased_ = new AtomicLong
  private val renewals_ = new AtomicLong
  private val retries_ = new AtomicLong
  private val embedCalls_ = new AtomicLong
  private val ackFailures_ = new AtomicLong
  private val receiveFailures_ = new AtomicLong
  private val latencySum = new AtomicLong
  private val latencyMax_ = new AtomicLong
  private val latencyCount = new AtomicLong
  private val embedSum = new AtomicLong
  private val embedMax_ = new AtomicLong
  private val codes = new java.util.concurrent.ConcurrentHashMap[String, AtomicLong]

  def received: Long = received_.get
  def redelivered: Long = redelivered_.get

  /** Vectors newly embedded and put. */
  def embedded: Long = embedded_.get

  /** Vectors rewritten with the STORED embedding (only the metadata differed). */
  def reused: Long = reused_.get

  /** Messages acknowledged without a write: the stored vector already was what the message says. */
  def unchanged: Long = unchanged_.get
  def putCalls: Long = putCalls_.get
  def putVectors: Long = putVectors_.get
  def acked: Long = acked_.get

  /** Messages left in the queue because they cannot be done (never deleted). */
  def poisoned: Long = poisoned_.get

  /** Messages given back with a back-off after a transient fault outlasted the retries. */
  def transientAborts: Long = transientAborts_.get

  /** Messages released at once because the task is stopping. */
  def shutdownReleased: Long = shutdownReleased_.get
  def leaseRenewals: Long = renewals_.get
  def retries: Long = retries_.get
  def embedCalls: Long = embedCalls_.get
  def ackFailures: Long = ackFailures_.get
  def receiveFailures: Long = receiveFailures_.get
  def latencyMaxMs: Long = latencyMax_.get
  def poisonCodes: Map[String, Long] = codes.asScala.view.mapValues(_.get).toMap

  private[vectors] def gotMessages(n: Int, redeliveredN: Int): Unit =
    received_.addAndGet(n.toLong)
    redelivered_.addAndGet(redeliveredN.toLong)
  private[vectors] def didEmbed(ms: Long): Unit =
    embedded_.incrementAndGet()
    embedSum.addAndGet(ms)
    embedMax_.accumulateAndGet(ms, math.max(_, _))
  private[vectors] def didReuse(): Unit = reused_.incrementAndGet()
  private[vectors] def didSkip(): Unit = unchanged_.incrementAndGet()
  private[vectors] def didPut(vectors: Int): Unit =
    putCalls_.incrementAndGet()
    putVectors_.addAndGet(vectors.toLong)
  private[vectors] def didAck(latencyMs: Long): Unit =
    acked_.incrementAndGet()
    latencyCount.incrementAndGet()
    latencySum.addAndGet(latencyMs)
    latencyMax_.accumulateAndGet(latencyMs, math.max(_, _))
  private[vectors] def didPoison(code: String): Unit =
    poisoned_.incrementAndGet()
    codes.computeIfAbsent(code, _ => new AtomicLong).incrementAndGet()
  private[vectors] def didTransientAbort(): Unit = transientAborts_.incrementAndGet()
  private[vectors] def didShutdownRelease(): Unit = shutdownReleased_.incrementAndGet()
  private[vectors] def didRenew(n: Int): Unit = renewals_.addAndGet(n.toLong)
  private[vectors] def didRetry(): Unit = retries_.incrementAndGet()
  private[vectors] def didEmbedCall(): Unit = embedCalls_.incrementAndGet()
  private[vectors] def didFailAck(): Unit = ackFailures_.incrementAndGet()
  private[vectors] def didFailReceive(): Unit = receiveFailures_.incrementAndGet()

  /** One line, `key=value` pairs. */
  def line: String =
    val n = latencyCount.get
    val avg = if n == 0 then 0L else latencySum.get / n
    val e = embedded_.get
    val eAvg = if e == 0 then 0L else embedSum.get / e
    val poison =
      if codes.isEmpty then "none"
      else poisonCodes.toVector.sortBy(_._1).map((k, v) => s"$k:$v").mkString(",")
    s"received=$received redelivered=$redelivered embedded=$embedded reused=$reused " +
      s"unchanged=$unchanged embedCalls=$embedCalls putCalls=$putCalls putVectors=$putVectors " +
      s"acked=$acked poisoned=$poisoned poisonCodes=$poison transientAborts=$transientAborts " +
      s"shutdownReleased=$shutdownReleased leaseRenewals=$leaseRenewals retries=$retries " +
      s"ackFailures=$ackFailures receiveFailures=$receiveFailures latencyAvgMs=$avg " +
      s"latencyMaxMs=$latencyMaxMs embedAvgMs=$eAvg embedMaxMs=${embedMax_.get}"

/** Why [[EmbedderService.run]] returned. `fatal` is set when the task stopped on an error that
  * retrying the same message cannot cure (a missing index, access denied, a dead queue).
  */
final case class EmbedderOutcome(reason: String, fatal: Option[StorageError])

/** Restricts the text source to the summary-text prefix of this deployment's curated bucket. The
  * message is data from a queue: a `textRef` that names another bucket or prefix is refused
  * ([[StorageError.InvalidArgument]], so the message is left to the dead-letter queue) and nothing
  * is read.
  */
final class ScopedEmbeddingTextSource(
    inner: EmbeddingTextSource,
    bucket: String,
    keyPrefix: String
) extends EmbeddingTextSource:
  def text(item: EmbeddingWorkItem): Either[StorageError, String] =
    if item.textRef.bucket != bucket || !item.textRef.key.startsWith(keyPrefix) then
      Left(
        StorageError.InvalidArgument(
          s"the text of ${ObjectStoreRules.show(item.summaryId)} is outside this deployment's " +
            "summary text prefix"
        )
      )
    else inner.text(item)

/** The embedding work CONSUMER of the Phase 15 `embedder` ECS service: it long-polls the work
  * queue, and for each message writes the vector the batch loader ([[S3VectorsRunLoader]]) would
  * have written for that summary, with the same key, the same metadata and the same decision rules
  * (D-03), then deletes the message.
  *
  * Per message (a version 2 work item: references plus the compact vector metadata):
  *   1. made for another embedding model, or without metadata: poison (law 3);
  *   2. `GetVectors` for its key. A stored vector with the same key-bound metadata, text hash and
  *      model and EQUAL metadata: acknowledged, no embedding call, no put (the redelivery after a
  *      task kill, or a duplicate message, costs nothing). Same model and only the overwritten
  *      metadata differs: put again with the STORED embedding. Another model ID or version, or no
  *      stored vector: embed. A stored vector whose key-bound metadata or text hash differs, or
  *      whose metadata cannot be read: poison, and it is never overwritten (law 3);
  *   3. embed: the text is read from ordinary S3 by `textRef` (hash-checked), then embedded through
  *      the core [[TextEmbedder]] (Titan v2), retrying `Transient` only under [[RetryPolicy]];
  *   4. the vectors of one received batch are written with ONE `PutVectors` call per index (halving
  *      the batch to find a vector the index refuses), and each message is acknowledged only after
  *      its put succeeded. A put replaces a key completely, so a repeated put cannot duplicate or
  *      corrupt a vector.
  *
  * What happens to a message that cannot be done:
  *   - poison (a bad or foreign text, a hash or key conflict, a model refusal, a vector the index
  *     refuses, a body the strict reader refused in the queue adapter): NOT deleted. Its lease is
  *     cut to `poisonBackoff` and the queue's redrive policy moves it to the dead-letter queue
  *     after `maxReceiveCount` receives. There is no local retry loop: a message is attempted once
  *     per delivery;
  *   - a transient fault that outlasted the bounded retries: not deleted, hidden for
  *     `transientBackoff`, the rest of the batch is given back the same way and the worker pauses;
  *     it is never counted as poison (it can still reach the dead-letter queue by receive count,
  *     which is the redrive policy's decision, not this code's);
  *   - an error that is not about one message (index missing, access denied, scope mismatch): the
  *     task stops with it (`fatal`), the batch is released at once.
  *
  * Slow calls: a lease is extended (`changeLease` to the full visibility timeout) for every message
  * the batch still holds whenever half the visibility timeout has passed since the last extension,
  * checked before each message and before the put.
  *
  * Shutdown ([[stop]], called by the SIGTERM hook): no further receive; messages already embedded
  * are written and acknowledged; messages not started are released at once (lease 0), so no message
  * waits out its lease; a call in flight finishes within the per-call timeout.
  *
  * Logging: identifiers (summary IDs, codes) and counts only. A text, a vector, a receipt handle or
  * a credential is never written.
  */
final class EmbedderService(
    queue: EmbeddingWorkQueue,
    embedder: TextEmbedder,
    texts: EmbeddingTextSource,
    vectors: VectorWritePort,
    layout: VectorLayout,
    settings: EmbedderSettings = EmbedderSettings.Default,
    retry: RetryPolicy = RetryPolicy.Default,
    clock: () => Instant = () => Instant.now(),
    log: String => Unit = _ => (),
    sleep: Long => Unit = ms => Thread.sleep(ms)
):
  val metrics: EmbedderMetrics = new EmbedderMetrics

  private val model = embedder.model
  private val stopping = new AtomicBoolean(false)

  // set by the idle exit: workers stop taking NEW work, a batch already received is finished (not
  // released, which is what `stopping` means)
  private val idle = new AtomicBoolean(false)
  private val fatalRef = new AtomicReference[Option[StorageError]](None)
  private val reasonRef = new AtomicReference[String]("stopped")
  private val finished = new CountDownLatch(1)
  private val activeBatches = new AtomicInteger(0)
  private val consecutiveReceiveFailures = new AtomicInteger(0)
  private val lastActive = new AtomicReference[Instant](clock())

  /** Asks the service to stop (idempotent, safe from a shutdown hook). */
  def stop(): Unit = stop("stopped")

  private def stop(reason: String): Unit =
    if stopping.compareAndSet(false, true) then reasonRef.set(reason)

  def isStopping: Boolean = stopping.get

  /** The error the service stopped on, if it was not asked to stop. */
  def fatal: Option[StorageError] = fatalRef.get

  /** Waits until [[run]] has returned; false on timeout. */
  def awaitStopped(timeoutMillis: Long): Boolean =
    finished.await(timeoutMillis, TimeUnit.MILLISECONDS)

  // ------------------------------------------------------------------ the loop

  /** Runs `settings.concurrency` workers until [[stop]], the idle exit or a fatal error. Logs the
    * metrics line every `metricsEvery` and once more at the end.
    */
  def run(): EmbedderOutcome =
    val problems = EmbedderSettings.check(settings, queue.config.limits)
    if problems.nonEmpty then
      finished.countDown()
      EmbedderOutcome("invalid settings", Some(StorageError.Invalid("embedder settings", problems)))
    else
      val threadNumber = new AtomicInteger(0)
      val factory: ThreadFactory = (r: Runnable) =>
        val t = new Thread(r, s"embedder-worker-${threadNumber.incrementAndGet()}")
        t.setDaemon(true)
        t
      val pool = Executors.newFixedThreadPool(settings.concurrency, factory)
      val done = new CountDownLatch(settings.concurrency)
      try
        (1 to settings.concurrency).foreach { _ =>
          val task: Runnable = () =>
            try workerLoop()
            catch
              case NonFatal(e) =>
                fatalRef.compareAndSet(
                  None,
                  Some(StorageError.IntegrityFailure(
                    s"embedder worker failed (${e.getClass.getSimpleName})"
                  ))
                )
                stop("worker failed")
            finally done.countDown()
          pool.execute(task)
        }
        var nextMetrics = clock().plus(settings.metricsEvery)
        while !done.await(200, TimeUnit.MILLISECONDS) do
          if !clock().isBefore(nextMetrics) then
            log(s"metrics ${metrics.line}")
            nextMetrics = clock().plus(settings.metricsEvery)
        log(s"metrics ${metrics.line}")
        EmbedderOutcome(reasonRef.get, fatalRef.get)
      finally
        pool.shutdown()
        finished.countDown()

  private def workerLoop(): Unit =
    while !stopping.get && !idle.get do
      val n = pollOnce()
      if n == 0 && !stopping.get && !idle.get then
        settings.idleExit match
          case Some(d)
              if activeBatches.get == 0 &&
                !Duration.between(lastActive.get, clock()).minus(d).isNegative =>
            if idle.compareAndSet(false, true) then
              reasonRef.updateAndGet(r => if r == "stopped" then "idle" else r)
              ()
          case _ => pause(settings.emptyPollPause)

  /** One receive and the handling of what it returned. Returns the number of messages received. A
    * failed receive returns 0. Safe to call from several threads.
    */
  def pollOnce(): Int =
    if stopping.get then 0
    else
      queue.receive(settings.receiveBatch) match
        case Left(e) =>
          metrics.didFailReceive()
          log(s"receive failed ${e.getClass.getSimpleName}: ${e.message.take(200)}")
          if consecutiveReceiveFailures.incrementAndGet() >= settings.maxConsecutiveReceiveFailures
          then
            fatalRef.compareAndSet(None, Some(e))
            stop("receive keeps failing")
          else pause(settings.transientBackoff)
          0
        case Right(batch) =>
          consecutiveReceiveFailures.set(0)
          if batch.nonEmpty then
            activeBatches.incrementAndGet()
            try handleBatch(batch)
            finally
              activeBatches.decrementAndGet()
              lastActive.set(clock())
          batch.size

  private def pause(d: Duration): Unit =
    var left = d.toMillis
    while left > 0 && !stopping.get do
      val slice = math.min(left, 100L)
      sleep(slice)
      left -= slice

  // ------------------------------------------------------------------ one batch

  /** What preparing one message came to. */
  private enum Prepared:
    case Ready(vector: VectorToPut, fresh: Boolean)
    case Unchanged
    case Poison(code: String, detail: String)
    case Retry(error: StorageError)
    case Fatal(error: StorageError)

  private final class Renewal(var last: Instant)

  private def handleBatch(batch: Vector[ReceivedWork]): Unit =
    metrics.gotMessages(batch.size, batch.count(_.redelivered))
    val receivedAt = clock()
    val renewal = new Renewal(receivedAt)
    val open = mutable.LinkedHashSet.from(batch)
    val ready = mutable.ArrayBuffer.empty[(ReceivedWork, VectorToPut)]
    var degraded = false
    val it = batch.iterator
    while it.hasNext do
      val r = it.next()
      if degraded then
        open -= r
        backOff(r)
      else if stopping.get then
        open -= r
        releaseForShutdown(r)
      else
        renewIfDue(open.toVector, renewal)
        prepare(r) match
          case Prepared.Ready(v, fresh) =>
            if !fresh then metrics.didReuse()
            ready += (r -> v)
          case Prepared.Unchanged =>
            open -= r
            metrics.didSkip()
            ack(r, receivedAt)
          case Prepared.Poison(code, detail) =>
            open -= r
            poison(r, code, detail)
          case Prepared.Retry(e) =>
            open -= r
            degraded = true
            log(
              s"transient fault outlasted the retries ${e.getClass.getSimpleName}: ${e.message.take(200)}"
            )
            backOff(r)
          case Prepared.Fatal(e) =>
            open -= r
            fatalRef.compareAndSet(None, Some(e))
            stop("fatal storage error")
            log(s"fatal ${e.getClass.getSimpleName}: ${e.message.take(200)}")
            releaseForShutdown(r)
    if ready.nonEmpty then
      renewIfDue(open.toVector, renewal)
      flush(ready.toVector, receivedAt)
    if degraded then pause(settings.transientBackoff)

  private def renewIfDue(open: Vector[ReceivedWork], renewal: Renewal): Unit =
    val timeout = queue.config.visibilityTimeout
    val every = timeout.dividedBy(2)
    val now = clock()
    if open.nonEmpty && !every.isZero && !Duration.between(
        renewal.last,
        now
      ).minus(every).isNegative
    then
      var renewed = 0
      open.foreach { r =>
        queue.changeLease(r.receipt, timeout) match
          case Right(_) => renewed += 1
          case Left(e) => log(s"lease renewal failed ${e.getClass.getSimpleName}")
      }
      metrics.didRenew(renewed)
      renewal.last = now

  // ------------------------------------------------------------------ one message

  private def aboutOneVector(e: StorageError): Boolean = e match
    case _: StorageError.InvalidArgument | _: StorageError.Invalid | _: StorageError.TooLarge =>
      true
    case _ => false

  private def code(e: StorageError): String = e.getClass.getSimpleName

  private def prepare(r: ReceivedWork): Prepared =
    val item = r.item
    try
      if item.model != model then
        Prepared.Poison(
          "ModelMismatch",
          s"work is for model ${ObjectStoreRules.show(item.model.fingerprint)}, not " +
            ObjectStoreRules.show(model.fingerprint)
        )
      else
        item.metadata match
          case None =>
            Prepared.Poison("NoMetadata", "the work item carries no vector metadata (version 1)")
          case Some(md) =>
            val ref = layout.indexRef(item.indexType)
            retrying(vectors.get(ref, Vector(item.vectorKey))) match
              case Left(e) if e.transient => Prepared.Retry(e)
              case Left(e) if aboutOneVector(e) => Prepared.Poison(code(e), e.message)
              case Left(e) => Prepared.Fatal(e)
              case Right(found) => decide(item, md, found.find(_.key == item.vectorKey))
    catch
      case NonFatal(e) =>
        Prepared.Poison("Unexpected", s"unexpected failure (${e.getClass.getSimpleName})")

  /** The rules of the batch loader, for one key ([[VectorDecision]]). */
  private def decide(
      item: EmbeddingWorkItem,
      md: VectorMetadata,
      stored: Option[StoredVector]
  ): Prepared =
    VectorDecision.of(item.vectorKey, md, model, stored) match
      case VectorDecision.New | VectorDecision.Reembed => embedNew(item, md)
      case VectorDecision.Unchanged => Prepared.Unchanged
      case VectorDecision.Rewrite(e) =>
        Prepared.Ready(VectorToPut(item.vectorKey, e, md), fresh = false)
      case VectorDecision.Conflict(c, d) => Prepared.Poison(c, d)

  private def embedNew(item: EmbeddingWorkItem, md: VectorMetadata): Prepared =
    retrying(texts.text(item)) match
      case Left(e) if e.transient => Prepared.Retry(e)
      case Left(e) => Prepared.Poison(code(e), e.message)
      case Right(text) =>
        embedWithRetry(text) match
          case Left(e: ModelCallError.Transient) =>
            Prepared.Retry(StorageError.Transient(e.message))
          case Left(ModelCallError.Permanent(m)) =>
            Prepared.Poison("EmbedRefused", StorageError.ascii(m).take(200))
          case Left(ModelCallError.InvalidInput(m)) =>
            Prepared.Poison("EmbedInvalidInput", StorageError.ascii(m).take(200))
          case Right(v) => Prepared.Ready(VectorToPut(item.vectorKey, v, md), fresh = true)

  private def embedWithRetry(text: String): Either[ModelCallError, Vector[Float]] =
    @tailrec
    def loop(attempt: Int): Either[ModelCallError, Vector[Float]] =
      metrics.didEmbedCall()
      val t0 = clock()
      val answer = embedder.embedChecked(text)
      val ms = Duration.between(t0, clock()).toMillis
      answer match
        case Left(_: ModelCallError.Transient) if attempt < retry.maxAttempts =>
          metrics.didRetry()
          retry.sleep(retry.delayBefore(attempt))
          loop(attempt + 1)
        case Right(_) =>
          metrics.didEmbed(ms)
          answer
        case other => other
    loop(1)

  // ------------------------------------------------------------------ writing

  private def flush(ready: Vector[(ReceivedWork, VectorToPut)], receivedAt: Instant): Unit =
    ready.groupBy(_._1.item.indexType).toVector.sortBy(_._1.wire).foreach { (t, group) =>
      val ref = layout.indexRef(t)
      // one vector per key in a put; a second message for the same key with the same vector is
      // answered by the same put, one with another vector waits for its next delivery
      val first = mutable.LinkedHashMap.empty[String, VectorToPut]
      group.foreach { (_, v) => if !first.contains(v.key) then first(v.key) = v }
      val (owners, others) = group.partition((_, v) => first.get(v.key).contains(v))
      others.foreach((r, _) => backOff(r))
      val outcome = putIsolating(ref, first.values.toVector)
      owners.foreach { (r, v) =>
        outcome.get(v.key) match
          case Some(None) => ack(r, receivedAt)
          case Some(Some(Left(_))) =>
            if fatalRef.get.isDefined then releaseForShutdown(r) else backOff(r)
          case Some(Some(Right((c, d)))) => poison(r, c, d)
          case None => backOff(r)
      }
    }

  /** key -> None (stored) | Some(Left(transient)) | Some(Right(code, detail)) (refused) */
  private type PutResult = Option[Either[StorageError, (String, String)]]

  private def putIsolating(
      ref: VectorIndexRef,
      batch: Vector[VectorToPut]
  ): Map[String, PutResult] =
    retrying {
      metrics.didPut(batch.size)
      vectors.put(ref, batch)
    } match
      case Right(_) => batch.map(_.key -> (None: PutResult)).toMap
      case Left(e) if e.transient =>
        batch.map(_.key -> (Some(Left(e)): PutResult)).toMap
      case Left(e) if aboutOneVector(e) && batch.size > 1 =>
        val (a, b) = batch.splitAt(batch.size / 2)
        putIsolating(ref, a) ++ putIsolating(ref, b)
      case Left(e) if aboutOneVector(e) =>
        Map(batch.head.key -> (Some(Right((code(e), e.message))): PutResult))
      case Left(e) =>
        fatalRef.compareAndSet(None, Some(e))
        stop("fatal storage error")
        log(s"fatal ${e.getClass.getSimpleName}: ${e.message.take(200)}")
        batch.map(_.key -> (Some(Left(e)): PutResult)).toMap

  // ------------------------------------------------------------------ fates of a message

  private def ack(r: ReceivedWork, receivedAt: Instant): Unit =
    queue.ack(r.receipt) match
      case Right(_) => metrics.didAck(Duration.between(receivedAt, clock()).toMillis)
      case Left(e) =>
        // the vector is written (or already was); a redelivery finds it unchanged and acknowledges
        metrics.didFailAck()
        log(s"ack failed ${e.getClass.getSimpleName}")

  private def poison(r: ReceivedWork, c: String, detail: String): Unit =
    metrics.didPoison(c)
    log(
      s"poison code=$c summary=${ObjectStoreRules.show(r.item.summaryId)} " +
        s"receive=${r.receiveCount} detail=${StorageError.ascii(detail).take(200)}"
    )
    lease(r, settings.poisonBackoff)

  private def backOff(r: ReceivedWork): Unit =
    metrics.didTransientAbort()
    lease(r, settings.transientBackoff)

  private def releaseForShutdown(r: ReceivedWork): Unit =
    metrics.didShutdownRelease()
    lease(r, Duration.ZERO)

  /** Never a delete: the message becomes visible again after `d` (at once for zero). */
  private def lease(r: ReceivedWork, d: Duration): Unit =
    val done = if d.isZero then queue.release(r.receipt) else queue.changeLease(r.receipt, d)
    done.left.foreach(e => log(s"lease change failed ${e.getClass.getSimpleName}"))

  @tailrec
  private def retrying[A](call: => Either[StorageError, A], attempt: Int = 1)
      : Either[StorageError, A] =
    call match
      case Left(e) if e.transient && attempt < retry.maxAttempts =>
        metrics.didRetry()
        retry.sleep(retry.delayBefore(attempt))
        retrying(call, attempt + 1)
      case other => other
