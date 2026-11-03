package scholarchain.tests.adversarial

import java.util.concurrent.atomic.AtomicInteger

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.services.ServiceClock
import scholarchain.services.resilience.{Downstream, Resilience}
import scholarchain.storage.StorageError
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.ReadOnlyGraphConnection
import scholarchain.storage.neptune.read.*
import scholarchain.storage.vectors.{
  ExecutorVectorQueryPort,
  RawVectorHit,
  ReadOnlyVectorConnection,
  RenderedVectorQuery,
  VectorLimits,
  VectorQuery,
  VectorQueryExecutor
}
import scholarchain.tests.support.*

/** T-C categories 15 (Neptune timeout) and 17 (S3 Vectors throttling or transient failure), at the
  * port level against fault-injecting executors. No AWS call; the live variants are in
  * `FaultInjectionLiveSpec` (tagged RequiresAws, Nov 17-19 session).
  *
  * The fakes return exactly what the real adapters are specified to return: a timeout, a throttle,
  * a 5xx is `StorageError.Transient`; everything else is final. The tests count the attempts the
  * real `ExecutorGraphReadPort` / `ExecutorVectorQueryPort` make, the waits they ask for (recorded,
  * never slept), and the counters they expose.
  */
class PortFaultInjectionSpec extends AnyFunSuite:

  private val Timeout = "TimeLimitExceededException: the query ran longer than the time limit"
  private val Throttle = "ThrottlingException: rate exceeded"

  // ------------------------------------------------------------------ graph

  /** Passes calls through until armed; once armed, call n (1-based, counted from arming) fails with
    * `script(n)` when it returns a value, else goes to the inner executor.
    */
  private final class FaultyGraph(inner: GraphQueryExecutor) extends GraphQueryExecutor:
    @volatile var armed = false
    @volatile var script: Int => Option[StorageError] = _ => None
    val armedCalls = new AtomicInteger(0)
    def connection: ReadOnlyGraphConnection = inner.connection
    def execute(q: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
      if !armed then inner.execute(q)
      else
        val n = armedCalls.incrementAndGet()
        script(n) match
          case Some(e) => Left(e)
          case None => inner.execute(q)

  private final class Sleeps:
    val ms = scala.collection.mutable.ArrayBuffer.empty[Long]
    def record(m: Long): Unit = ms.synchronized { ms += m }
    def policy(attempts: Int = 4, base: Long = 50L, max: Long = 800L): RetryPolicy =
      RetryPolicy(attempts, base, max, record)
    def all: Vector[Long] = ms.synchronized(ms.toVector)

  private val alice = Phase9Graph.id("alice")
  private def lookup = ResearcherLookup(alice)

  private def openGraph(
      policy: RetryPolicy
  ): (FaultyGraph, ExecutorGraphReadPort) =
    val f = new FaultyGraph(Phase9Graph.executor())
    val p = ExecutorGraphReadPort.open(f, Phase9Graph.Scope, policy)
      .fold(e => fail(e.message), identity)
    (f, p)

  test("15. control: the unfaulted read returns the researcher and makes exactly one call") {
    val (f, p) = openGraph(new Sleeps().policy())
    f.armed = true
    val r = p.researcher(lookup).fold(e => fail(e.message), identity)
    assert(r.exists(_.researcherId == alice), r.toString)
    assert(f.armedCalls.get == 1 && p.retries == 0 && p.exhaustedCalls == 0)
  }

  for k <- 1 to 3 do
    test(s"15. $k timeouts then success: retried $k times, then the same view as the control") {
      val s = new Sleeps
      val (f, p) = openGraph(s.policy())
      val control = p.researcher(lookup).toOption.get
      f.armed = true
      f.script = n => if n <= k then Some(StorageError.Transient(Timeout)) else None
      val r = p.researcher(lookup).fold(e => fail(e.message), identity)
      assert(r == control, "a read that needed retries returned a different view")
      assert(f.armedCalls.get == k + 1, s"${f.armedCalls.get} executor calls")
      assert(p.retries == k && p.exhaustedCalls == 0, s"retries ${p.retries}")
      // exponential backoff from the policy, doubling, each wait at most the cap
      assert(s.all == (1 to k).map(i => math.min(800L, 50L << (i - 1))).toVector, s.all.toString)
    }

  test(
    "15. a timeout on every attempt: exactly maxAttempts calls, bounded waits, a Transient Left"
  ) {
    val s = new Sleeps
    val (f, p) = openGraph(s.policy(attempts = 4, base = 50L, max = 120L))
    f.armed = true
    f.script = _ => Some(StorageError.Transient(Timeout))
    val r = p.researcher(lookup)
    r match
      case Left(StorageError.Transient(_)) => ()
      case other => fail(s"expected the transient error, got $other")
    assert(f.armedCalls.get == 4, s"${f.armedCalls.get} executor calls, policy allows 4")
    assert(p.retries == 3 && p.exhaustedCalls == 1)
    assert(s.all == Vector(50L, 100L, 120L), s"waits ${s.all}: the third is capped at 120")
    // a second logical read starts a fresh budget, it does not inherit the exhausted one
    f.armedCalls.set(0)
    p.researcher(lookup)
    assert(f.armedCalls.get == 4 && p.exhaustedCalls == 2)
  }

  test("15. a permanent error is not retried and is not reported as exhaustion") {
    val s = new Sleeps
    val (f, p) = openGraph(s.policy())
    f.armed = true
    f.script = _ => Some(StorageError.IntegrityFailure("malformed row"))
    assert(p.researcher(lookup).left.exists(_.isInstanceOf[StorageError.IntegrityFailure]))
    assert(f.armedCalls.get == 1 && p.retries == 0 && p.exhaustedCalls == 0 && s.all.isEmpty)
  }

  test(
    "15. a transient fault that persists on the scope read keeps the port from opening, bounded"
  ) {
    val s = new Sleeps
    val f = new FaultyGraph(Phase9Graph.executor())
    f.armed = true
    f.script = _ => Some(StorageError.Transient(Timeout))
    val r = ExecutorGraphReadPort.open(f, Phase9Graph.Scope, s.policy())
    assert(r.left.exists(_.isInstanceOf[StorageError.Transient]), r.toString)
    assert(f.armedCalls.get == 4, s"${f.armedCalls.get} calls to open a port that cannot open")
  }

  test("15. a fault on the pointer read (the second open read) also refuses the port") {
    val f = new FaultyGraph(Phase9Graph.executor())
    f.armed = true
    // the scope read is call 1; every later call (the pointer read and its retries) times out
    f.script = n => if n >= 2 then Some(StorageError.Transient(Timeout)) else None
    val r = ExecutorGraphReadPort.open(f, Phase9Graph.Scope, new Sleeps().policy())
    assert(r.left.exists(_.isInstanceOf[StorageError.Transient]), r.toString)
    assert(f.armedCalls.get == 1 + 4, s"${f.armedCalls.get} calls")
  }

  test("15. each read kind retries on its own: a timeout on one read does not use up the next") {
    val (f, p) = openGraph(new Sleeps().policy())
    f.armed = true
    f.script = n => if n <= 2 then Some(StorageError.Transient(Timeout)) else None
    assert(p.researcher(lookup).isRight)
    assert(f.armedCalls.get == 3)
    f.armedCalls.set(0)
    f.script = n => if n <= 3 then Some(StorageError.Transient(Timeout)) else None
    assert(p.researcher(lookup).isRight, "the second read had its own full budget")
    assert(f.armedCalls.get == 4 && p.retries == 5 && p.exhaustedCalls == 0)
  }

  // ---- the multiplication risk of the Phase 10 human gate (services retries x port retries)

  private def serviceLayer(sleeps: Sleeps): Resilience =
    val cfg = ServicesRig.config()
    new Resilience(cfg.services, 5000L, ServiceClock.system, sleeps.record)

  test(
    "15. retry multiplication: services retry_max_attempts x port maxAttempts is the hard bound on executor calls"
  ) {
    val cfg = ServicesRig.config()
    val outer = cfg.services.retryMaxAttempts
    assert(outer == 3, s"the reference retry_max_attempts is $outer")
    val portSleeps = new Sleeps
    val (f, p) = openGraph(portSleeps.policy(attempts = 4))
    f.armed = true
    f.script = _ => Some(StorageError.Transient(Timeout))
    val outerSleeps = new Sleeps
    val res = serviceLayer(outerSleeps)
    try
      val r = res.storage(Downstream.Graph, idempotentRead = true)(p.researcher(lookup))
      assert(r.left.exists(_.isInstanceOf[StorageError.Transient]), r.toString)
    finally res.close()
    // One logical read of a dead graph costs outer x inner executor calls. The count is pinned
    // here so that a change to either layer has to revisit the product (phase-10 human gate:
    // "3x3 graph retry multiplication"; the real port defaults to 4 attempts, so it is 3 x 4).
    assert(f.armedCalls.get == outer * 4, s"${f.armedCalls.get} executor calls for one read")
    assert(outerSleeps.all.size == outer - 1, s"outer waits ${outerSleeps.all}")
    assert(portSleeps.all.size == outer * 3)
    // and the cost in waiting stays small next to the stage timeout (30 s in the reference)
    val waited = portSleeps.all.sum + outerSleeps.all.sum
    assert(waited < cfg.runtime.stageTimeoutMs, s"$waited ms of backoff for one logical read")
    // each logical read counts `outer` failures against the breaker: still closed after the first
    // read (3 < the reference threshold of 5)
    assert(cfg.services.breakerFailureThreshold == 5)
    assert(res.breaker(Downstream.Graph).view.gauge == 0, "open after only three failures")
  }

  test(
    "15. retry multiplication: with the services layer at one attempt the port alone bounds it"
  ) {
    val (f, p) = openGraph(new Sleeps().policy(attempts = 4))
    f.armed = true
    f.script = _ => Some(StorageError.Transient(Timeout))
    val cfg = ServicesRig.config(Map(ServicesRig.svc("RETRY_MAX_ATTEMPTS", 1)))
    val res = new Resilience(cfg.services, 5000L, ServiceClock.system, _ => ())
    try res.storage(Downstream.Graph, idempotentRead = true)(p.researcher(lookup))
    finally res.close()
    assert(f.armedCalls.get == 4)
  }

  // ------------------------------------------------------------------ vectors

  private final class FaultyVectors(inner: VectorQueryExecutor) extends VectorQueryExecutor:
    @volatile var script: Int => Option[StorageError] = _ => None
    val calls = new AtomicInteger(0)
    def connection: ReadOnlyVectorConnection = inner.connection
    def limits: VectorLimits = inner.limits
    def query(request: RenderedVectorQuery): Either[StorageError, Vector[RawVectorHit]] =
      val n = calls.incrementAndGet()
      script(n) match
        case Some(e) => Left(e)
        case None => inner.query(request)

  private val runModel = Phase9Vectors.model

  private def profileQuery(topK: Int = 10): VectorQuery =
    val v = new DeterministicTextEmbedder(runModel).embedChecked("graph mining collaboration")
      .fold(e => fail(e.toString), identity)
    VectorQuery("researcher-profile", v, runModel, topK)

  private def openVectors(): (FaultyVectors, ExecutorVectorQueryPort) =
    val holder = new Array[FaultyVectors](1)
    val port = Phase9Vectors.standard.openPort { exec =>
      holder(0) = new FaultyVectors(exec)
      holder(0)
    }
    (holder(0), port)

  test("17. control: the unthrottled vector query returns hits with one executor call") {
    val (f, p) = openVectors()
    val r = p.query(profileQuery()).fold(e => fail(e.message), identity)
    assert(r.hits.nonEmpty)
    assert(f.calls.get == 1 && p.retries == 0 && p.exhaustedCalls == 0)
  }

  for k <- 1 to 3 do
    test(s"17. $k throttles then success: the same hits as the control, $k retries counted") {
      val (f, p) = openVectors()
      val control = p.query(profileQuery()).toOption.get
      f.calls.set(0)
      f.script = n => if n <= k then Some(StorageError.Transient(Throttle)) else None
      val r = p.query(profileQuery()).fold(e => fail(e.message), identity)
      assert(r == control, "a query that needed retries returned different hits")
      assert(f.calls.get == k + 1, s"${f.calls.get} calls")
      assert(p.retries == k && p.exhaustedCalls == 0)
    }

  test("17. throttled on every attempt: maxAttempts calls, a Transient Left, no hits invented") {
    val (f, p) = openVectors()
    f.script = _ => Some(StorageError.Transient(Throttle))
    val r = p.query(profileQuery())
    assert(r.left.exists(_.isInstanceOf[StorageError.Transient]), r.toString)
    assert(f.calls.get == 4, s"${f.calls.get} calls, the policy allows 4")
    assert(p.retries == 3 && p.exhaustedCalls == 1)
  }

  test("17. a permanent vector error (index missing) is not retried") {
    val (f, p) = openVectors()
    f.script = _ => Some(StorageError.IndexMissing("sc-p9-vectors/researcher-profile"))
    val r = p.query(profileQuery())
    assert(r.left.exists(_.isInstanceOf[StorageError.IndexMissing]), r.toString)
    assert(f.calls.get == 1 && p.retries == 0 && p.exhaustedCalls == 0)
  }

  test(
    "17. the default backoff is bounded: the longest total wait is far below the stage timeout"
  ) {
    val d = RetryPolicy.Default
    val total = (1 until d.maxAttempts).map(d.delayBefore).sum
    assert(d.maxAttempts == 4 && total == 50L + 100L + 200L, s"total $total ms")
    val cfg = ServicesRig.config()
    assert(total * cfg.services.retryMaxAttempts < cfg.runtime.stageTimeoutMs)
    // and no valid policy can wait longer than (attempts - 1) x its cap
    for a <- 1 to 10; base <- Seq(0L, 1L, 500L); cap <- Seq(base, base + 7, 100000L) do
      val p = RetryPolicy(a, base, cap, _ => ())
      assert((1 until a).map(p.delayBefore).sum <= (a - 1).toLong * cap, s"$a/$base/$cap")
  }

  // ---- pipeline: throttled semantic store, graph facts stand, nothing fabricated

  private def e14 = Phase9Benchmark.entries.find(_.id == "E14").get

  private def runE14(
      script: Int => Option[StorageError]
  ): (Outcome, FaultyVectors, ExecutorVectorQueryPort) =
    val d = Phase9Vectors.standard
    val holder = new Array[FaultyVectors](1)
    val port = d.openPort { exec =>
      holder(0) = new FaultyVectors(exec)
      holder(0).script = script
      holder(0)
    }
    val spec = Phase9Benchmark.spec(e14)
    val o = Phase9Pipeline.run(
      spec.copy(
        queryId = "q-tc-throttle",
        claims = v => spec.claims(v).take(1),
        semantic = Some((_, lim, clock) => d.agentOver(port, runModel, lim, clock = clock))
      )
    )
    (o, holder(0), port)

  private def semanticIds(o: Outcome): Vector[String] =
    o.bundle.get.semanticContext.map(_.toString)

  test(
    "17. pipeline: a vector store throttled on every attempt keeps the verified graph claim, invents no context, and retries each call exactly maxAttempts times"
  ) {
    val (control, cf, _) = runE14(_ => None)
    assert(semanticIds(control).nonEmpty && cf.calls.get >= 1, "non-vacuity: control has context")
    val (o, f, p) = runE14(_ => Some(StorageError.Transient(Throttle)))
    val a = o.result match
      case a: PipelineResult.Answered => a
      case other => fail(s"the graph answer was lost: ${other.getClass.getSimpleName}")
    assert(p.exhaustedCalls >= 1, "no vector call was exhausted: the fault was not hit")
    assert(
      f.calls.get == 4 * p.exhaustedCalls,
      s"${f.calls.get} calls, ${p.exhaustedCalls} exhausted"
    )
    assert(p.retries == 3 * p.exhaustedCalls)
    assert(semanticIds(o).isEmpty, "semantic items appeared without a vector hit")
    assert(!a.answer.summary.contains(Throttle), "the downstream error text reached the answer")
    val v = a.verification.get.verdicts
    assert(v.size == 1 && v.head.status.wire == "VERIFIED", v.map(_.status).toString)
  }

  test(
    "17. KNOWN DEFECT D-C1 (rag-engineer): a throttled vector store drops the semantic context silently; the answer states no limitation"
  ) {
    // Only an embedding-model mismatch gets a "Limitation:" line today (Abstentions.semanticLimitation).
    // A transient outage of the semantic tier omits the context with nothing in the answer to tell a
    // reader that the context is missing because of an outage.
    val (o, _, p) = runE14(_ => Some(StorageError.Transient(Throttle)))
    assert(p.exhaustedCalls >= 1)
    val a = o.result.asInstanceOf[PipelineResult.Answered]
    assert(
      a.answer.summary.contains("Limitation:"),
      s"no limitation is stated although the semantic store was down: ${a.answer.summary}"
    )
  }

  test(
    "17. pipeline: two throttles then success serves the same semantic context as an unthrottled run"
  ) {
    val (control, _, _) = runE14(_ => None)
    val (o, f, p) = runE14(n => if n <= 2 then Some(StorageError.Transient(Throttle)) else None)
    assert(semanticIds(control).nonEmpty, "non-vacuity: the unthrottled run serves context")
    assert(semanticIds(o) == semanticIds(control))
    assert(p.retries == 2 && p.exhaustedCalls == 0, s"retries ${p.retries}")
    assert(f.calls.get >= 3)
    assert(!o.result.asInstanceOf[PipelineResult.Answered].answer.summary.contains("Limitation:"))
  }

  test("17. pipeline: a permanent vector error degrades the same way and is never retried") {
    val (o, f, p) = runE14(_ => Some(StorageError.IntegrityFailure("damaged index")))
    assert(o.result.isInstanceOf[PipelineResult.Answered], o.result.getClass.getSimpleName)
    assert(semanticIds(o).isEmpty)
    assert(f.calls.get >= 1, "the fault was not hit")
    assert(p.retries == 0 && p.exhaustedCalls == 0, s"retries ${p.retries}")
  }

  // keep the unused-import check honest: the metric type is part of the pinned model
  test("17. the run's embedding model is cosine (non-vacuity of the shared fixture)") {
    assert(runModel.metric == EmbeddingDistanceMetric.Cosine)
  }
