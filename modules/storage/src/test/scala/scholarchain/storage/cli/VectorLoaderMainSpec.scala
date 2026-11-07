package scholarchain.storage.cli

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigError, ConfigValues}
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.storage.cli.LoaderTestKit.{Capture, FakeAdapters}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.vectors.{InMemoryVectorStore, VectorFixtures}
import scholarchain.storage.vectors.VectorFixtures.VectorRun

/** The vector loader entry point over the fakes, after the run loader wrote the summary texts. */
class VectorLoaderMainSpec extends AnyFunSuite:

  private final class Deployment(provision: Boolean = true, rows: Boolean = true):
    val v: VectorRun = VectorFixtures.vectorRun()
    val layout = VectorFixtures.layout()
    val admin = VectorFixtures.admin()
    if provision then VectorFixtures.provision(admin, layout)
    val vectors = new InMemoryVectorStore(layout.allIndexes.toSet, VectorFixtures.Model.dimension)
    val embedder = new DeterministicTextEmbedder(VectorFixtures.Model)
    val ad = new FakeAdapters(
      LoaderTestKit.combinedStore(v.run),
      rows = if rows then Right(v.source) else Left("no table reader in this test"),
      vectorStore = Some((vectors, admin)),
      model = Some(embedder)
    )

    def runLoader(): Int =
      RunLoaderMain.run(
        Seq("--output-root", v.run.outputRoot, "--with-summary-texts"),
        LoaderTestKit.config(),
        () => ad,
        new Capture().out,
        RetryPolicy.NoWait
      )

    def load(
        cap: Capture,
        config: Either[Vector[ConfigError], ConfigValues] = LoaderTestKit.config()
    ): Int =
      VectorLoaderMain.run(
        Seq("--output-root", v.run.outputRoot),
        config,
        () => ad,
        cap.out,
        RetryPolicy.NoWait
      )

  test(
    "after the run loader wrote the texts, the load embeds, puts and moves the pointer: exit 0"
  ) {
    val d = new Deployment()
    assert(d.runLoader() == LoaderExit.Ok)
    val cap = new Capture
    assert(d.load(cap) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == d.v.rows.size, "one embedding per summary")
    assert(cap.stdout.contains(s"loaded run=${d.v.run.runId}"), cap.stdout)
    assert(cap.stdout.contains("rejected=0"), cap.stdout)
    assert(cap.stdout.contains("pointerStep=Advanced"), cap.stdout)
    assert(d.ad.closed >= 1)
    // no summary text and no model output reaches the log
    assert(!cap.all.contains("Researcher profile text"))
  }

  test("a rerun of the same run makes no embedding call, no put and no pointer change") {
    val d = new Deployment()
    assert(d.runLoader() == LoaderExit.Ok)
    assert(d.load(new Capture) == LoaderExit.Ok)
    val calls = d.embedder.calls
    val puts = d.vectors.putCalls
    val cap = new Capture
    assert(d.load(cap) == LoaderExit.Ok, cap.all)
    assert(d.embedder.calls == calls && d.vectors.putCalls == puts)
    assert(cap.stdout.contains("embedCalls=0 putCalls=0"), cap.stdout)
    assert(cap.stdout.contains("pointerStep=AlreadyCurrent"), cap.stdout)
  }

  test("without the summary texts the load is refused (exit 5) and the pointer is not moved") {
    val d = new Deployment()
    val cap = new Capture
    assert(d.load(cap) == LoaderExit.Refused, cap.all)
    assert(cap.stderr.contains("ledger="), cap.stderr)
  }

  test("a missing index is refused with exit 5 and names Terraform") {
    val d = new Deployment(provision = false)
    assert(d.runLoader() == LoaderExit.Ok)
    val cap = new Capture
    assert(d.load(cap) == LoaderExit.Refused, cap.all)
    assert(cap.stderr.contains("Terraform"), cap.stderr)
    assert(d.embedder.calls == 0 && d.vectors.putCalls == 0)
  }

  test("no table reader exits 8 and builds nothing") {
    val d = new Deployment(rows = false)
    val cap = new Capture
    assert(d.load(cap) == LoaderExit.NoTableReader, cap.all)
    assert(d.ad.built == 0 && d.embedder.calls == 0)
  }

  test("a missing embedding key exits 2 by key and builds nothing") {
    val d = new Deployment()
    val cap = new Capture
    val code = d.load(cap, LoaderTestKit.config(without = Set("models.embedding_dimension")))
    assert(code == LoaderExit.Config, cap.all)
    assert(cap.stderr.contains("models.embedding_dimension") && d.ad.built == 0)
  }

  test("an embedding dimension outside the allowed range is a configuration error") {
    val d = new Deployment()
    val cap = new Capture
    val code = d.load(cap, LoaderTestKit.config(extra = Map("models.embedding_dimension" -> "0")))
    assert(code == LoaderExit.Config, cap.all)
    assert(d.ad.built == 0)
  }

  test("the recorded role is derived from the account and the deployment names only") {
    val c = LoaderConfig.common(LoaderTestKit.config().toOption.get).toOption.get
    val ref = VectorLoaderMain.recordedRole(c).toOption.get
    assert(
      ref.reference == "arn:aws:iam::000000000000:role/scholarchain-dev-bounded-vector-loader-task"
    )
    assert(ref.toString == "CredentialRef(<redacted>)")
  }

  test("the vector loader uses the in-process queue: no queue URL is read") {
    val d = new Deployment()
    assert(d.runLoader() == LoaderExit.Ok)
    val cfg = LoaderTestKit.config(without = Set("stores.embedding_queue_url"))
    assert(d.load(new Capture, cfg) == LoaderExit.Ok)
  }
