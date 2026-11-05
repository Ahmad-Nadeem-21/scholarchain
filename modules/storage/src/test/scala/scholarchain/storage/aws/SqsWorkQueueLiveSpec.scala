package scholarchain.storage.aws

import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.exceptions.TestCanceledException

import scholarchain.core.config.AwsSettings
import scholarchain.storage.contract.{
  Capability,
  EmbeddingWorkQueueContract,
  QueueHarness,
  RequiresAws
}
import scholarchain.storage.vectors.{EmbeddingWorkQueue, QueueConfig}

/** Shared state of the live SQS spec: the settings, and the scratch queues handed out one per
  * harness. Nothing is built before the opt-in and the settings pass, and building a client makes
  * no call (credentials are resolved lazily by the SDK).
  */
private[aws] object LiveSqs:
  private val next = new AtomicInteger(0)

  lazy val settings: Either[Vector[String], LiveAwsConfig.SqsConfig] =
    LiveAwsConfig.sqs(sys.env.get)

  private def cancel(why: String): Nothing = throw new TestCanceledException(why, 0)

  /** The next unused scratch queue, verified against the configuration of the case. */
  def queue(cfg: QueueConfig): SqsEmbeddingWorkQueue =
    val s = settings.fold(p => cancel("live SQS spec not run: " + p.mkString("; ")), identity)
    val i = next.getAndIncrement()
    if i >= s.queueUrls.size then
      cancel(
        s"live SQS spec: scratch queue ${i + 1} is needed and only ${s.queueUrls.size} are listed"
      )
    val q = SqsAdapters
      .workQueue(AwsSettings(s.region, ""), s.queueUrls(i), s.deadUrl, cfg, s.timeoutMs, 2)
      .fold(p => cancel("live SQS spec: " + p.mkString("; ")), identity)
    q.verify().fold(e => cancel("live SQS spec: " + e.message), identity)
    q

/** The embedding work queue port contract run against the REAL SQS adapter
  * ([[SqsEmbeddingWorkQueue]]) in AWS.
  *
  * It is tagged `scholarchain.RequiresAws` (excluded by `sbt check`) and refuses to run unless
  * `SCHOLARCHAIN_LIVE_SQS=1` and the Region and the scratch queues come from the environment
  * ([[LiveAwsConfig.sqs]]). It is NOT run by the work order that wrote it. A human enables it for a
  * bounded dev run:
  * {{{
  * export SCHOLARCHAIN_LIVE_SQS=1 SCHOLARCHAIN_AWS_REGION=&lt;region&gt;
  * export SCHOLARCHAIN_LIVE_SQS_QUEUE_URLS=&lt;url1,url2,...&gt;   # 12 scratch queues, 'test' in the name
  * export SCHOLARCHAIN_LIVE_SQS_DLQ_URL=&lt;optional dead-letter queue URL&gt;
  * sbt 'set storage / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-n", "scholarchain.RequiresAws", "-oD"))' "storage/testOnly *SqsWorkQueueLiveSpec"
  * }}}
  *
  * Each case takes the next queue, because the port has no purge (law 10) and the cases assume an
  * empty queue. Infrastructure provisions about 12 scratch standard queues with a visibility
  * timeout of 30 s, a redrive policy of maxReceiveCount 3 and an 8 KiB size cap (the spec's
  * `verify` refuses a queue that differs). Messages the cases leave behind expire with the queue's
  * retention or are removed by a Terraform replacement of the scratch queues (a human decision with
  * an inventory, escalation rule 2).
  *
  * Capabilities, honestly: only `PureRules`. Not declared: `Counters`, `FaultInjection`,
  * `ControllableClock` (a lease is 30 s), `TinyLimits` (the queue's redrive and depth are fixed),
  * `PendingDedupe` and `StrictReceipts` (a standard queue has neither). Depth is approximate and
  * eventually consistent: a depth assertion that fails right after a send or receive may need a
  * settle time (live-check item).
  */
class SqsWorkQueueLiveSpec extends EmbeddingWorkQueueContract:
  override def contractTags: Seq[org.scalatest.Tag] = Seq(RequiresAws)

  override def capabilities: Set[Capability] = Set(Capability.PureRules)

  protected def newHarness(cfg: QueueConfig): QueueHarness =
    val q = LiveSqs.queue(cfg)
    new QueueHarness:
      def queue: EmbeddingWorkQueue = q
      def implementationClass: Class[?] = classOf[SqsEmbeddingWorkQueue]
      override def cleanup(): Unit = q.close()
