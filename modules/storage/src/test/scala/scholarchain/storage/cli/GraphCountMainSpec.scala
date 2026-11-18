package scholarchain.storage.cli

import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{AwsSettings, ConfigError, ConfigValues}
import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.aws.BulkStaging
import scholarchain.storage.cli.LoaderTestKit.Capture
import scholarchain.storage.dynamodb.{DynamoStore, RetryPolicy}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphRowSource,
  GraphScope,
  GraphTarget,
  InMemoryGraphTarget,
  ReadOnlyGraphConnection,
  WriterGraphConnection
}
import scholarchain.storage.neptune.read.*
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectRef, ObjectStore}
import scholarchain.storage.vectors.WriterVectorConnection

/** FIXTURE: the graph count program for the S2 restore gate (D-08 item 1), over a graph the real
  * loader filled, with a fake count executor. No network.
  */
class GraphCountMainSpec extends AnyFunSuite:

  private val ReaderArn = "arn:aws:iam::000000000000:role/sc-test-api-read"
  private val Out =
    s"s3://${Fixtures.CuratedBucket}/graph/env=dev/scope=bounded/counts/restored.tsv"

  private def config(
      extra: Map[String, String] = Map.empty,
      without: Set[String] = Set.empty
  ): Either[Vector[ConfigError], ConfigValues] =
    // the count program is read-only: the writer role is not set
    LoaderTestKit.config(
      without = Set("stores.neptune_writer_role_arn") ++ without,
      extra = Map(CountConfig.ReaderKey -> ReaderArn) ++ extra
    )

  /** What the fake count executor does for a query: answer, or fail, and move the clock. */
  private final class Counts(
      truth: Map[(String, String), Long],
      behaviour: (CountQuery, Long) => Option[Either[StorageError, Long]] = (_, _) => None,
      val now: AtomicLong = new AtomicLong(0L)
  ) extends GraphCountExecutor:
    val connection: ReadOnlyGraphConnection = ReadFixtures.readerConnection
    val calls = ArrayBuffer.empty[(CountQuery, Long)]
    def count(q: CountQuery, timeoutMillis: Long): Either[StorageError, Long] =
      calls += (q -> timeoutMillis)
      behaviour(q, timeoutMillis).getOrElse(Right(truth.getOrElse((q.kind.wire, q.label), 0L)))

  /** Adapters that build only the reader (and S3 for `--output`). */
  private final class CountAdapters(
      parts: Either[Vector[String], GraphReaderParts],
      val store: InMemoryObjectStore =
        new InMemoryObjectStore(Set(Fixtures.CuratedBucket, Fixtures.RawBucket))
  ) extends LoaderAdapters:
    var closed = 0
    var readerConnection: Option[ReadOnlyGraphConnection] = None
    var built = 0
    private def none[A]: Either[Vector[String], A] = Left(Vector("not used by the count program"))
    def objects(aws: AwsSettings, t: Int) =
      built += 1
      Right(store)
    def dynamo(aws: AwsSettings, t: Int): Either[Vector[String], DynamoStore] = none
    def graph(
        aws: AwsSettings,
        c: WriterGraphConnection,
        s: BulkStaging,
        b: CredentialRef,
        t: Int
    ): Either[Vector[String], GraphTarget] = none
    def vectors(aws: AwsSettings, c: WriterVectorConnection, t: Int) = none
    def embedder(
        aws: AwsSettings,
        m: EmbeddingModelIdentity,
        t: Int
    ): Either[Vector[String], TextEmbedder] =
      none
    override def graphReader(aws: AwsSettings, c: ReadOnlyGraphConnection, t: Int) =
      built += 1
      readerConnection = Some(c)
      parts
    def tableReader(): Either[String, GraphRowSource] = Left("not used")
    def close(): Unit = closed += 1

  /** The loaded fixture graph, the query executor over it, and the true per-label counts. */
  private final class World(
      behaviour: (CountQuery, Long) => Option[Either[StorageError, Long]] = (_, _) => None,
      target: InMemoryGraphTarget = ReadFixtures.loaded()._2,
      now: AtomicLong = new AtomicLong(0L)
  ):
    val inventory = target.inventory.toOption.get
    val truth: Map[(String, String), Long] =
      NodeType.values.toVector.map(t =>
        ("node", t.wire) -> inventory.nodes.values.count(_.nodeType == t).toLong
      ).toMap ++
        EdgeType.values.toVector.map(t =>
          ("edge", t.wire) -> inventory.edges.values.count(_.edgeType == t).toLong
        ).toMap
    val queries = new InMemoryGraphQueryExecutor(target, ReadFixtures.readerConnection)
    val counts = new Counts(truth, behaviour, now)
    val adapters = new CountAdapters(Right(GraphReaderParts(queries, counts)))

    def run(
        args: Seq[String] = Seq.empty,
        cfg: Either[Vector[ConfigError], ConfigValues] = config(),
        cap: Capture = new Capture
    ): (Int, Capture) =
      val code = GraphCountMain.run(
        args,
        cfg,
        () => adapters,
        cap.out,
        RetryPolicy.NoWait,
        () => now.get
      )
      (code, cap)

  private def expectedTsv(truth: Map[(String, String), Long]): String =
    GraphCounts.All.map(q =>
      s"${q.kind.wire}\t${q.label}\t${truth((q.kind.wire, q.label))}"
    ).mkString(
      "",
      "\n",
      "\n"
    )

  // ------------------------------------------------------------------ the output

  test("the TSV is exact: node labels then edge types, enum order, one tab-separated line each") {
    val w = new World
    val (code, cap) = w.run()
    assert(code == LoaderExit.Ok, cap.all)
    assert(cap.stdout == expectedTsv(w.truth), cap.stdout)
    val lines = cap.stdout.split("\n").toVector
    assert(lines.size == 16)
    assert(lines.map(_.split("\t", -1).length).forall(_ == 3))
    // the fixture graph is not empty: some counts are real, some labels are zero
    assert(w.truth.values.exists(_ > 0) && w.truth.values.exists(_ == 0))
    // diagnostics are on stderr only: the run and counts, never on stdout
    assert(cap.stderr.contains("run=run:v1:"), cap.stderr)
    assert(!cap.stdout.contains("scholarchain-graph-count"))
  }

  test("the label set is closed: exactly the graph model's wire names, sent once each, no more") {
    val w = new World
    val (code, _) = w.run()
    assert(code == LoaderExit.Ok)
    val sent = w.counts.calls.map(c => (c._1.kind.wire, c._1.label)).toVector
    val closed =
      NodeType.values.toVector.map(t => ("node", t.wire)) ++
        EdgeType.values.toVector.map(t => ("edge", t.wire))
    assert(sent == closed)
    // the graph's own bookkeeping nodes are not counted
    assert(!sent.exists(s => s._2 == "ScopeClaim" || s._2 == "RunPointer"))
    assert(w.counts.calls.forall(_._1.text.startsWith("MATCH ")))
  }

  test("the program is read-only: a reader connection, no writer role, no write method") {
    val w = new World
    assert(w.run()._1 == LoaderExit.Ok)
    assert(w.adapters.readerConnection.exists(_.toString.contains("<redacted>")))
    assert(w.adapters.built == 1, "only the reader was built (no S3 client without --output)")
    assert(w.adapters.closed == 1)
    assert(classOf[GraphCountExecutor].getMethods.map(_.getName).toSet == Set(
      "connection",
      "count"
    ))
    // a configuration that carries the writer role is refused, by key, before anything is built
    val w2 = new World
    val cap = new Capture
    val code = w2.run(
      cfg = LoaderTestKit.config(extra = Map(CountConfig.ReaderKey -> ReaderArn)),
      cap = cap
    )._1
    assert(code == LoaderExit.Config, cap.all)
    assert(cap.stderr.contains(CountConfig.WriterKey) && w2.adapters.built == 0)
  }

  test("the per-query time budget is 120 s by default and --query-timeout-seconds lowers it") {
    val w = new World
    w.run()
    assert(w.counts.calls.forall(_._2 == 120000L))
    val w2 = new World
    w2.run(Seq("--query-timeout-seconds", "5"))
    assert(w2.counts.calls.forall(_._2 == 5000L))
  }

  test("--output writes the same TSV to the object, prints none to stdout, and never overwrites") {
    val w = new World
    val (code, cap) = w.run(Seq("--output", Out))
    assert(code == LoaderExit.Ok, cap.all)
    assert(cap.stdout.isEmpty)
    val ref = ObjectRef(Fixtures.CuratedBucket, "graph/env=dev/scope=bounded/counts/restored.tsv")
    val stored = w.adapters.store.get(ref, 1024L * 1024L).toOption.flatten.get
    assert(stored.text == expectedTsv(w.truth))
    // the same content again is a no-op success
    assert(w.run(Seq("--output", Out))._1 == LoaderExit.Ok)
    // a different content at the same key is refused
    val changed = new World(behaviour = (q, _) => Option.when(q.label == "Work")(Right(999999L)))
    assert(
      changed.adapters.store.putIfAbsent(ref, "other\n".getBytes, "text/plain", Map.empty).isRight
    )
    val (code2, cap2) = changed.run(Seq("--output", Out))
    assert(code2 == LoaderExit.Refused, cap2.all)
  }

  // ------------------------------------------------------------------ timeouts and failures

  test("a query that times out ends non-zero, retries a bounded number of times, writes nothing") {
    val timeout = StorageError.Transient("graph query timed out")
    val w = new World(behaviour = (q, _) => Option.when(q.label == "Venue")(Left(timeout)))
    val (code, cap) = w.run(Seq("--output", Out))
    assert(code == LoaderExit.Transient, cap.all)
    assert(cap.stdout.isEmpty)
    assert(
      w.counts.calls.count(_._1.label == "Venue") == RetryPolicy.NoWait.maxAttempts,
      "bounded: the policy's attempts, no more"
    )
    // the labels after the failing one were never asked
    assert(!w.counts.calls.exists(_._1.label == "Topic"))
    val ref = ObjectRef(Fixtures.CuratedBucket, "graph/env=dev/scope=bounded/counts/restored.tsv")
    assert(w.adapters.store.head(ref) == Right(None), "no partial object")
    assert(cap.stderr.contains("count of node Venue failed"), cap.stderr)
  }

  test("a failure on stdout mode prints no partial TSV") {
    val w = new World(behaviour =
      (q, _) => Option.when(q.label == "COAUTHORED_WITH")(Left(StorageError.Transient("t")))
    )
    val (code, cap) = w.run()
    assert(code == LoaderExit.Transient && cap.stdout.isEmpty, cap.all)
  }

  test("the total time budget bounds the whole run, and no query gets more than what is left") {
    val now = new AtomicLong(0L)
    // every call fails after 4 s of (fake) time
    val w = new World(
      behaviour = (_, _) =>
        now.addAndGet(4000L)
        Some(Left(StorageError.Transient("slow")))
      ,
      now = now
    )
    val (code, cap) = w.run(Seq("--max-total-seconds", "10"))
    assert(code == LoaderExit.Transient, cap.all)
    // 4 s, 8 s, then 2 s left: a third call with 2000 ms, then 0 s left: the budget is used up
    assert(w.counts.calls.size == 3, w.counts.calls.map(_._2).toString)
    assert(w.counts.calls.map(_._2).toVector == Vector(10000L, 6000L, 2000L))
    assert(cap.stdout.isEmpty)
  }

  test("a non-transient answer (not a count) is refused with exit 5 and is not retried") {
    val bad = StorageError.Invalid("neptune count result", Vector("a count answers with one row"))
    val w = new World(behaviour = (q, _) => Option.when(q.label == "Work")(Left(bad)))
    val (code, cap) = w.run()
    assert(code == LoaderExit.Refused, cap.all)
    assert(w.counts.calls.count(_._1.label == "Work") == 1)
    assert(cap.stdout.isEmpty)
  }

  test("a graph recorded for another scope, or with no pointer, is refused before any count") {
    // no pointer: a claimed graph that was never loaded
    val scope = GraphScope(
      scholarchain.core.config.DeploymentEnvironment.Dev,
      scholarchain.core.model.RunScope.Bounded
    )
    val unloaded = new InMemoryGraphTarget()
    assert(unloaded.claimScope(scope).isRight)
    val a = new World(target = unloaded)
    val (c1, cap1) = a.run()
    assert(c1 == LoaderExit.Refused, cap1.all)
    assert(a.counts.calls.isEmpty)
    // another run scope than the configuration's
    val full = GraphScope(
      scholarchain.core.config.DeploymentEnvironment.Dev,
      scholarchain.core.model.RunScope.Full
    )
    val other = new InMemoryGraphTarget()
    assert(other.claimScope(full).isRight)
    val b = new World(target = other)
    val (c2, cap2) = b.run()
    assert(c2 == LoaderExit.Refused, cap2.all)
    assert(b.counts.calls.isEmpty)
    // an empty graph that records nothing at all
    val c = new World(target = new InMemoryGraphTarget())
    assert(c.run()._1 == LoaderExit.Refused && c.counts.calls.isEmpty)
  }

  // ------------------------------------------------------------------ arguments and configuration

  test("arguments: defaults, ranges, repeats, and the output location") {
    val d = CountArgs.parse(Seq.empty).toOption.get
    assert(d.output.isEmpty && d.queryTimeoutMs == 120000L && d.totalMs == 1200000L)
    Seq(
      Seq("--query-timeout-seconds", "0"),
      Seq("--query-timeout-seconds", "121"),
      Seq("--max-total-seconds", "9"),
      Seq("--max-total-seconds", "3601"),
      Seq("--output", "not-a-uri"),
      Seq("--output", s"s3://${Fixtures.CuratedBucket}"),
      Seq("--output", Out, "--output", Out),
      Seq("--bogus", "1"),
      Seq("--query-timeout-seconds")
    ).foreach(a => assert(CountArgs.parse(a).isLeft, a.mkString(" ")))
    assert(CountArgs.parse(Seq("--output", Out, "--max-total-seconds", "60")).isRight)
    val w = new World
    val cap = new Capture
    assert(w.run(Seq("--bogus"), cap = cap)._1 == LoaderExit.Usage)
    assert(w.adapters.built == 0)
  }

  test("a missing reader role or endpoint is a configuration error by key; nothing is built") {
    val w = new World
    val cap = new Capture
    val code = w.run(
      cfg = LoaderTestKit.config(without = Set("stores.neptune_writer_role_arn")),
      cap = cap
    )._1
    assert(code == LoaderExit.Config, cap.all)
    assert(cap.stderr.contains(CountConfig.ReaderKey) && w.adapters.built == 0)
    val cap2 = new Capture
    val code2 = w.run(cfg = config(without = Set("stores.neptune_endpoint")), cap = cap2)._1
    assert(code2 == LoaderExit.Config && cap2.stderr.contains("stores.neptune_endpoint"))
    val cap3 = new Capture
    val code3 =
      w.run(cfg = config(extra = Map(CountConfig.ReaderKey -> "not-an-arn")), cap = cap3)._1
    assert(code3 == LoaderExit.Config, cap3.all)
    assert(!cap3.all.contains("not-an-arn"), "the value is never echoed")
  }

  test("a reader that cannot be built exits 4 and names the setting, not a value") {
    val w = new World
    val failing = new CountAdapters(Left(Vector("aws.region is missing")))
    val cap = new Capture
    val code = GraphCountMain.run(Seq.empty, config(), () => failing, cap.out, RetryPolicy.NoWait)
    assert(code == LoaderExit.Adapters, cap.all)
    assert(failing.closed == 1 && w.counts.calls.isEmpty)
  }

  test("the default adapter set builds no reader unless it overrides graphReader") {
    val plain = new LoaderTestKit.FakeAdapters(new InMemoryObjectStore(Set(Fixtures.CuratedBucket)))
    val cap = new Capture
    val code = GraphCountMain.run(Seq.empty, config(), () => plain, cap.out, RetryPolicy.NoWait)
    assert(code == LoaderExit.Adapters, cap.all)
  }

  test("ObjectStore is only used to write the optional output: no S3 client without --output") {
    val w = new World
    w.run()
    assert(w.adapters.store.isInstanceOf[ObjectStore] && w.adapters.built == 1)
  }
