package scholarchain.storage.cli

import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigError, ConfigValues, DeploymentEnvironment}
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.storage.StorageError
import scholarchain.storage.cli.LoaderTestKit.{Capture, FakeAdapters}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.vectors.{
  EmbedderService,
  InMemoryEmbeddingWorkQueue,
  InMemoryVectorStore,
  QueueFixtures,
  VectorFixtures,
  VectorIndexType
}
import scholarchain.storage.vectors.VectorFixtures.VectorRun

/** FIXTURE data: the embedder service and the enqueue mode as ECS entry points, over the fakes. */
class EmbedderMainSpec extends AnyFunSuite:

  private val QueueUrl = "https://sqs.xx-test-1.amazonaws.com/000000000000/sc-test-embedding-work"
  private val QueueKey = "stores.embedding_queue_url"

  private def withQueue: Either[Vector[ConfigError], ConfigValues] =
    LoaderTestKit.config(extra = Map(QueueKey -> QueueUrl))

  private final class Dep(
      provision: Boolean = true,
      queueAdapter: Boolean = true,
      verify: () => Either[StorageError, Unit] = () => Right(())
  ):
    val v: VectorRun = VectorFixtures.vectorRun()
    val layout = VectorFixtures.layout()
    val admin = VectorFixtures.admin()
    if provision then VectorFixtures.provision(admin, layout)
    val vectors = new InMemoryVectorStore(layout.allIndexes.toSet, VectorFixtures.Model.dimension)
    val embedder = new DeterministicTextEmbedder(VectorFixtures.Model)
    val queue = new InMemoryEmbeddingWorkQueue(
      QueueFixtures.config(maxDepth = 50),
      () => Instant.now()
    )
    val ad = new FakeAdapters(
      LoaderTestKit.combinedStore(v.run),
      rows = Right(v.source),
      vectorStore = Some((vectors, admin)),
      model = Some(embedder),
      queueParts = Option.when(queueAdapter)(WorkQueueParts(queue, verify))
    )

    def runLoader(): Int =
      RunLoaderMain.run(
        Seq("--output-root", v.run.outputRoot, "--with-summary-texts"),
        LoaderTestKit.config(),
        () => ad,
        new Capture().out,
        RetryPolicy.NoWait
      )

    def enqueue(cap: Capture, extra: Seq[String] = Seq("--max-items", "5")): Int =
      EnqueueMain.run(
        Seq("--output-root", v.run.outputRoot) ++ extra,
        withQueue,
        () => ad,
        cap.out,
        RetryPolicy.NoWait
      )

    def embed(
        cap: Capture,
        args: Seq[String] = Seq("--idle-exit-seconds", "0"),
        config: Either[Vector[ConfigError], ConfigValues] = withQueue,
        onStart: (EmbedderService, Int) => Unit = (_, _) => ()
    ): Int =
      EmbedderMain.run(args, config, () => ad, cap.out, RetryPolicy.NoWait, onStart)

    def stored: Int = VectorIndexType.values.map(t => vectors.keys(layout.indexRef(t)).size).sum

  // ------------------------------------------------------------------ arguments

  test("embedder arguments: defaults, both flag forms, ranges, repeats") {
    val d = EmbedderArgs.parse(Seq.empty).toOption.get
    assert(d.concurrency == 2 && d.receiveBatch == 5 && d.waitSeconds == 10)
    assert(d.visibilitySeconds == 300 && d.maxReceiveCount == 3 && d.idleExitSeconds.isEmpty)
    assert(d.graceSeconds == 25)
    val a = EmbedderArgs.parse(Seq("--concurrency=3", "--receive-batch", "10")).toOption.get
    assert(a.concurrency == 3 && a.receiveBatch == 10)
    Seq(
      Seq("--concurrency", "0"),
      Seq("--concurrency", "9"),
      Seq("--receive-batch", "11"),
      Seq("--wait-seconds", "21"),
      Seq("--max-receive-count", "0"),
      Seq("--concurrency", "2", "--concurrency", "3"),
      Seq("--concurrency"),
      Seq("--bogus", "1"),
      Seq("positional")
    ).foreach(args => assert(EmbedderArgs.parse(args).isLeft, args.mkString(" ")))
  }

  test("a bad argument exits 3 and builds nothing") {
    val d = new Dep
    val cap = new Capture
    assert(d.embed(cap, Seq("--bogus")) == LoaderExit.Usage, cap.all)
    assert(d.ad.built == 0)
  }

  test("the recorded role is derived from the account and the deployment names only") {
    val ref = EmbedderMain.recordedRole("000000000000", DeploymentEnvironment.Dev, RunScope.Bounded)
    // pinned to the Terraform role `${name_prefix}-embedder-task` (modules/iam/main.tf)
    assert(
      ref.toOption.get.reference ==
        "arn:aws:iam::000000000000:role/scholarchain-dev-bounded-embedder-task"
    )
    assert(
      EmbedderMain.recordedRole(
        "not-an-account",
        DeploymentEnvironment.Dev,
        RunScope.Bounded
      ).isLeft
    )
  }

  // ------------------------------------------------------------------ configuration and wiring

  test("without the queue URL the task exits 2, names the key, and builds nothing") {
    val d = new Dep
    val cap = new Capture
    assert(d.embed(cap, config = LoaderTestKit.config()) == LoaderExit.Config, cap.all)
    assert(cap.stderr.contains(QueueKey) && d.ad.built == 0)
  }

  test("an adapter set without a work queue exits 4") {
    val d = new Dep(queueAdapter = false)
    val cap = new Capture
    assert(d.embed(cap) == LoaderExit.Adapters, cap.all)
    assert(cap.stderr.contains("work queue") && d.embedder.calls == 0)
  }

  test("a missing index is refused (exit 5) before any message is received") {
    val d = new Dep(provision = false)
    val cap = new Capture
    assert(d.embed(cap) == LoaderExit.Refused, cap.all)
    assert(cap.stderr.contains("Terraform") && d.queue.receives == 0)
  }

  test("a queue that does not match the flags is refused (exit 5) before any receive") {
    val d = new Dep(verify =
      () => Left(StorageError.Invalid("embedding work queue configuration", Vector("mismatch")))
    )
    val cap = new Capture
    assert(d.embed(cap) == LoaderExit.Refused, cap.all)
    assert(cap.stderr.contains("work queue") && d.queue.receives == 0)
  }

  test("the queue spec carries the flags: URL from configuration, poison back-off for bad bodies") {
    val d = new Dep
    assert(d.embed(
      new Capture,
      Seq("--idle-exit-seconds", "0", "--poison-backoff-seconds", "7")
    ) == 0)
    val spec = d.ad.queueSpec.get
    assert(spec.queueUrl == QueueUrl && spec.deadLetterQueueUrl.isEmpty)
    assert(spec.malformedBackoffSeconds.contains(7) && spec.waitSeconds == 10)
    assert(spec.config.maxReceiveCount == 3 && spec.config.visibilityTimeout.getSeconds == 300)
  }

  // ------------------------------------------------------------------ enqueue, then embed

  test(
    "enqueue then embed through the entry points: exit 0, five vectors, counts only in the log"
  ) {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val q = new Capture
    assert(d.enqueue(q) == LoaderExit.Ok, q.all)
    assert(q.stdout.contains("enqueued=5") && q.stdout.contains(s"run=${d.v.run.runId}"), q.stdout)
    val cap = new Capture
    assert(d.embed(cap) == LoaderExit.Ok, cap.all)
    assert(d.stored == 5 && d.embedder.calls == 5 && d.queue.acks == 5)
    assert(cap.stdout.contains("started concurrency=2"), cap.stdout)
    assert(cap.stdout.contains("metrics received=5"), cap.stdout)
    assert(cap.stdout.contains("embedded=5") && cap.stdout.contains("poisoned=0"), cap.stdout)
    assert(cap.stdout.contains("stopped reason=idle"), cap.stdout)
    assert(!(q.all + cap.all).contains("Researcher profile text"))
    assert(d.ad.closed >= 1)
  }

  test("enqueue is bounded by --max-items and a rerun does not enqueue what is stored") {
    val d = new Dep
    assert(d.runLoader() == LoaderExit.Ok)
    val first = new Capture
    assert(d.enqueue(first, Seq("--max-items", "2")) == LoaderExit.Ok, first.all)
    assert(first.stdout.contains("enqueued=2") && d.queue.sent == 2)
    assert(d.embed(new Capture) == LoaderExit.Ok && d.stored == 2)
    val again = new Capture
    assert(d.enqueue(again, Seq("--max-items", "5")) == LoaderExit.Ok, again.all)
    assert(again.stdout.contains("alreadyStored=2") && again.stdout.contains("enqueued=3"))
    assert(d.embed(new Capture) == LoaderExit.Ok && d.stored == 5)
    val none = new Capture
    assert(d.enqueue(none, Seq("--max-items", "5")) == LoaderExit.Ok, none.all)
    assert(none.stdout.contains("enqueued=0") && none.stdout.contains("alreadyStored=5"))
    assert(d.embedder.calls == 5)
  }

  test("enqueue arguments: --max-items is required and bounded; exit 3, nothing built") {
    val d = new Dep
    Seq(Seq.empty, Seq("--max-items", "0"), Seq("--max-items", "20001"), Seq("--max-items", "x"))
      .foreach { extra =>
        val cap = new Capture
        assert(d.enqueue(cap, extra) == LoaderExit.Usage, extra.mkString(" "))
      }
    assert(d.ad.built == 0)
  }

  test("enqueue without the summary texts is refused (exit 5) and sends nothing") {
    val d = new Dep
    val cap = new Capture
    assert(d.enqueue(cap) == LoaderExit.Refused, cap.all)
    assert(d.queue.sent == 0)
  }

  test("enqueue without a queue adapter exits 4; with a missing index exits 5") {
    val none = new Dep(queueAdapter = false)
    assert(none.runLoader() == LoaderExit.Ok)
    assert(none.enqueue(new Capture) == LoaderExit.Adapters)
    val missing = new Dep(provision = false)
    assert(missing.runLoader() == LoaderExit.Ok)
    val cap = new Capture
    assert(missing.enqueue(cap) == LoaderExit.Refused, cap.all)
    assert(missing.queue.sent == 0)
  }

  // ------------------------------------------------------------------ SIGTERM

  test("SIGTERM: the shutdown hook stops the service, which exits 0 and says why") {
    val d = new Dep
    val cap = new Capture
    val code = d.embed(
      cap,
      args = Seq.empty,
      onStart = (svc, _) =>
        val t = new Thread(() =>
          Thread.sleep(300)
          svc.stop()
        )
        t.start()
    )
    assert(code == LoaderExit.Ok, cap.all)
    assert(cap.stdout.contains("stopped reason=stopped"), cap.stdout)
  }
