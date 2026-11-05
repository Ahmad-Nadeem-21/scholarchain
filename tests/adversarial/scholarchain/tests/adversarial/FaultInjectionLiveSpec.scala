package scholarchain.tests.adversarial

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.{
  AttrValue,
  DynamoItem,
  DynamoStore,
  ItemKey,
  RetryPolicy,
  RetryingDynamoStore,
  TableDef,
  WriteResult
}
import scholarchain.storage.neptune.read.{GraphQueryExecutor, RenderedQuery}
import scholarchain.storage.vectors.VectorQueryExecutor
import scholarchain.tests.integration.RequiresAws

/** T-C categories 15 to 17, the LIVE variants (Nov 17-19 session). Every test carries the tag
  * `scholarchain.RequiresAws`, which `sbt check` excludes (`-l scholarchain.RequiresAws` in
  * build.sbt), and needs the explicit opt-in `SCHOLARCHAIN_FAULT_LIVE=1`; without it the test is
  * CANCELED before any client is built, so nothing here can make an AWS call by accident. The fake
  * versions of the same scenarios (timeouts, throttles, ConditionalCheckFailed-equivalents,
  * transient-then-success, permanent errors) run in `PortFaultInjectionSpec`,
  * `ServicesFaultPathsSpec` and `ServicesStoreFailureSpec`.
  *
  * What the Nov 17-19 session must provide (names only, the human supplies the values):
  *
  *   - a deployed dev stack: Neptune (reader role), the DynamoDB ledger tables, the vector bucket
  *     with the run's indexes, all created by Terraform (`infra/terraform`, dev), and a least-
  *     privilege profile `AWS_PROFILE` plus `SCHOLARCHAIN_AWS_REGION`;
  *   - the real adapters behind `LiveAdapters` below (a Neptune HTTP/Gremlin or openCypher
  *     `GraphQueryExecutor`, the AWS SDK `DynamoStore`, the S3 Vectors `VectorQueryExecutor`). They
  *     are linked into the services build (`wiring/AwsWiring.scala`; `Main` exits 3 only when no
  *     config is supplied, via `Main.run`), but this spec does not build them yet, so
  *     `LiveAdapters` answers `Left` today and the tests cancel with that reason;
  *   - `SCHOLARCHAIN_FAULT_LIVE=1` and the caps `SCHOLARCHAIN_FAULT_MAX_CALLS` (at most 200) and
  *     `SCHOLARCHAIN_FAULT_MAX_COST_USD` (at most 2), both checked before the first call;
  *   - for the Neptune test, a query that really exceeds a very small server-side timeout;
  *   - for the throttle test, a quota low enough to be reached by the bounded burst (a dedicated
  *     small index), or the test records "no throttle observed" and passes only its control half.
  *
  * Approved command (names only):
  * {{{
  * cd <repository root> && mkdir <sbt lock directory> && { \
  *   AWS_PROFILE=<least-privilege profile> SCHOLARCHAIN_AWS_REGION=<region> \
  *   SCHOLARCHAIN_FAULT_LIVE=1 SCHOLARCHAIN_FAULT_MAX_CALLS=<n> SCHOLARCHAIN_FAULT_MAX_COST_USD=<usd> \
  *   sbt "crossModuleTests/testOnly *FaultInjectionLiveSpec -- -n scholarchain.RequiresAws"; \
  *   rc=$?; rmdir <sbt lock directory>; }
  * }}}
  */
object LiveAdapters:
  val OptInVar = "SCHOLARCHAIN_FAULT_LIVE"

  def optedIn(env: Map[String, String]): Boolean = env.get(OptInVar).contains("1")

  /** The caps, refused above their maximum or when unset. */
  def caps(env: Map[String, String]): Either[String, (Int, Double)] =
    for
      calls <- env.get("SCHOLARCHAIN_FAULT_MAX_CALLS").flatMap(_.toIntOption)
        .filter(n => n >= 1 && n <= 200).toRight("SCHOLARCHAIN_FAULT_MAX_CALLS must be 1 to 200")
      usd <- env.get("SCHOLARCHAIN_FAULT_MAX_COST_USD").flatMap(_.toDoubleOption)
        .filter(d => d > 0 && d <= 2.0).toRight("SCHOLARCHAIN_FAULT_MAX_COST_USD must be in (0, 2]")
    yield (calls, usd)

  private val NotLinked =
    "this spec does not build the real AWS adapter yet (adapters are linked in services; Main exits 3 when no config is supplied); " +
      "this live test is for the Nov 17-19 session"

  def neptune(env: Map[String, String]): Either[String, GraphQueryExecutor] = Left(NotLinked)
  def dynamo(env: Map[String, String]): Either[String, (DynamoStore, TableDef)] = Left(NotLinked)
  def vectors(env: Map[String, String]): Either[String, VectorQueryExecutor] = Left(NotLinked)

class FaultInjectionLiveSpec extends AnyFunSuite:
  private val env: Map[String, String] = sys.env

  private def gate(): (Int, Double) =
    assume(LiveAdapters.optedIn(env), s"${LiveAdapters.OptInVar}=1 is not set: no AWS call is made")
    LiveAdapters.caps(env).fold(m => fail(m), identity)

  /** Counts the calls that reach the real executor (the cap is enforced by refusing past it). */
  private final class Capped[A](max: Int, f: () => A):
    val calls = new AtomicInteger(0)
    def next(): Either[StorageError, A] =
      if calls.incrementAndGet() > max then
        Left(StorageError.InvalidArgument("the live call cap was reached"))
      else Right(f())

  test(
    "15. LIVE (Nov 17-19): a Neptune query that exceeds its server-side timeout is a Transient error, retried within the policy, and the port keeps working",
    RequiresAws
  ) {
    val (maxCalls, _) = gate()
    val exec = LiveAdapters.neptune(env).fold(m => cancel(m), identity)
    val seen = new AtomicInteger(0)
    val counting = new GraphQueryExecutor:
      def connection = exec.connection
      def execute(q: RenderedQuery) =
        assert(seen.incrementAndGet() <= maxCalls, "the live call cap was reached")
        exec.execute(q)
    // the query text and its 1 ms timeout come from the session's prepared heavy query: the
    // executor must map Neptune's TimeLimitExceededException to StorageError.Transient
    val heavy = sys.env.get("SCHOLARCHAIN_FAULT_HEAVY_QUERY_ID")
      .getOrElse(cancel(
        "SCHOLARCHAIN_FAULT_HEAVY_QUERY_ID (a template that exceeds 1 ms) is not set"
      ))
    assert(heavy.nonEmpty && (counting.connection eq exec.connection))
    // expected, once wired: Left(Transient) after exactly RetryPolicy.maxAttempts executor calls,
    // then a cheap query on the same port succeeds (the connection is not poisoned)
    cancel("wire the heavy query when the adapter exists (Nov 17-19)")
  }

  test(
    "16. LIVE (Nov 17-19): two concurrent QuerySessions.begin for one key on a real DynamoDB table give one Started and one Replay; ConditionalCheckFailed carries the old item",
    RequiresAws
  ) {
    val (maxCalls, _) = gate()
    val (store, table) = LiveAdapters.dynamo(env).fold(m => cancel(m), identity)
    val pool = Executors.newFixedThreadPool(2)
    try
      val item =
        DynamoItem(Map(table.schema.partitionKey -> AttrValue.S(s"live-fault-${System.nanoTime}")))
      val start = new CountDownLatch(1)
      val calls = new AtomicInteger(0)
      val results = (1 to 2).map { _ =>
        pool.submit(new java.util.concurrent.Callable[Either[StorageError, WriteResult]]:
          def call() =
            start.await()
            assert(calls.incrementAndGet() <= maxCalls)
            store.putIfAbsent(table, item))
      }
      start.countDown()
      val outcomes = results.map(_.get(30, TimeUnit.SECONDS))
      val applied = outcomes.count(_.exists(_.isInstanceOf[WriteResult.Applied]))
      val failed = outcomes.collect { case Right(WriteResult.ConditionFailed(Some(existing))) =>
        existing
      }
      assert(applied == 1 && failed.size == 1, outcomes.toString)
      assert(
        failed.head == item,
        "the failed condition did not carry the stored item (ReturnValuesOnConditionCheckFailure)"
      )
      // a retried update after a lost acknowledgement is recognised through the same item
      val retrying = new RetryingDynamoStore(store, RetryPolicy.Default)
      val key = ItemKey(table.schema.keyOf(item).toOption.get.partition, None)
      assert(retrying.get(table, key).exists(_.contains(item)))
    finally pool.shutdownNow()
  }

  test(
    "17. LIVE (Nov 17-19): a burst of S3 Vectors queries meets a throttle, which is a Transient error, retried with backoff and bounded by the call cap",
    RequiresAws
  ) {
    val (maxCalls, _) = gate()
    val exec = LiveAdapters.vectors(env).fold(m => cancel(m), identity)
    val throttled = new AtomicInteger(0)
    val capped = new Capped[Unit](maxCalls, () => ())
    // expected, once wired: a burst of parallel queries (at most maxCalls in all) either never
    // throttles (record it: the control half), or every throttled call is StorageError.Transient
    // with no response text in the message, and a retry under RetryPolicy.Default succeeds or is
    // counted exhausted; hits of a throttled-then-retried query equal those of an unthrottled one
    assert(exec.connection != null && capped.next().isRight && throttled.get == 0)
    cancel("wire the burst when the adapter exists (Nov 17-19)")
  }
