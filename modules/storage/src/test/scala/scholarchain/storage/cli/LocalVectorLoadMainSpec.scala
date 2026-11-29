package scholarchain.storage.cli

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.collection.mutable.ArrayBuffer

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.AwsSettings
import scholarchain.core.modelcall.{
  DeterministicTextEmbedder,
  EmbeddingModelIdentity,
  ModelCallError,
  TextEmbedder
}
import scholarchain.storage.Fixtures
import scholarchain.storage.aws.BulkStaging
import scholarchain.storage.cli.LoaderTestKit.Capture
import scholarchain.storage.dynamodb.DynamoStore
import scholarchain.storage.modelcall.{
  Billing,
  RequestBudget,
  TitanAnswer,
  TitanEmbedding,
  TokenCountingEmbedder
}
import scholarchain.storage.spend.{
  QuotaLock,
  SpendActivity,
  SpendBudget,
  SpendLedger,
  SpendPaths,
  SpendRecord
}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphRowSource,
  GraphTarget,
  WriterGraphConnection
}
import scholarchain.storage.s3.ObjectStore
import scholarchain.storage.vectors.{
  InMemoryVectorStore,
  LoadJournal,
  LoadRetry,
  VectorFixtures,
  VectorIndexAdmin,
  WriterVectorConnection
}

/** The laptop vector load over fakes: a run directory on disk (manifest naming a `file://` root),
  * the in-memory vector store and a counting fake embedder. No AWS client exists in any test here.
  */
class LocalVectorLoadMainSpec extends AnyFunSuite:

  /** Reports a fixed token count per call, over the deterministic fake. */
  private class TokenFake(val inner: DeterministicTextEmbedder, tokens: Int)
      extends TokenCountingEmbedder:
    def model: EmbeddingModelIdentity = inner.model
    def embed(text: String): Either[ModelCallError, Vector[Float]] = inner.embed(text)
    def embedCounted(text: String): Either[ModelCallError, TitanEmbedding] =
      inner.embed(text).map(v => TitanEmbedding(v, tokens))

  private final class Adapters(
      store: InMemoryVectorStore,
      admin: VectorIndexAdmin,
      embedder: TextEmbedder
  ) extends LoaderAdapters:
    var built = 0
    var closed = 0
    private def no[A]: Either[Vector[String], A] = Left(Vector("not used by the laptop load"))
    def objects(aws: AwsSettings, t: Int): Either[Vector[String], ObjectStore] = no
    def dynamo(aws: AwsSettings, t: Int): Either[Vector[String], DynamoStore] = no
    def graph(
        aws: AwsSettings,
        c: WriterGraphConnection,
        s: BulkStaging,
        b: CredentialRef,
        t: Int
    ): Either[Vector[String], GraphTarget] = no
    def vectors(aws: AwsSettings, c: WriterVectorConnection, t: Int) =
      built += 1
      Right(VectorWriteParts(store, admin))
    def embedder(aws: AwsSettings, m: EmbeddingModelIdentity, t: Int) =
      built += 1
      Right(embedder)
    def tableReader(): Either[String, GraphRowSource] = Left("not used")
    def close(): Unit = closed += 1

  private final class Setup(
      provision: Boolean = true,
      tokensPerCall: Int = 100,
      docs: Option[Vector[ujson.Obj]] = None
  ):
    val v = VectorFixtures.vectorRun()
    val rows: Vector[ujson.Obj] = docs.getOrElse(v.rows)
    val layout = VectorFixtures.layout()
    val admin = VectorFixtures.admin()
    if provision then VectorFixtures.provision(admin, layout)
    val store = new InMemoryVectorStore(layout.allIndexes.toSet, VectorFixtures.Model.dimension)
    val inner = new DeterministicTextEmbedder(VectorFixtures.Model)
    val embedder = new TokenFake(inner, tokensPerCall)
    val adapters = new Adapters(store, admin, embedder)
    val runDir: Path = Files.createTempDirectory("sc-run-")
    val outDir: Path = Files.createTempDirectory("sc-out-").resolve("load")
    private val ops = Files.createTempDirectory("sc-ops-")
    val spendFile: Path = ops.resolve("aws-spend/phase16-v2-spend.jsonl")
    val lockFile: Path = ops.resolve("aws-spend/titan-quota.lock")
    def spendLines: Vector[ujson.Value] =
      if !Files.exists(spendFile) then Vector.empty
      else
        new String(Files.readAllBytes(spendFile), UTF_8).linesIterator.filter(_.nonEmpty)
          .map(l => ujson.read(l)).toVector

    // the run on disk: a manifest that names a file:// root (as a locally written Spark run does)
    private val manifest =
      VectorFixtures.manifestJson(v.run, rows.size.toLong)
    manifest("outputRoot") = "file:///C:/somewhere/else/" + v.run.outputRoot.split("/").last
    Files.createDirectories(runDir.resolve("load-manifests"))
    val manifestFile: Path = runDir.resolve("load-manifests/s3vectors.json")
    Files.write(manifestFile, ujson.write(manifest, indent = 2).getBytes(UTF_8))
    Files.write(runDir.resolve("_RUN_SUCCESS"), Array.emptyByteArray)
    val manifestBytes: Array[Byte] = Files.readAllBytes(manifestFile)

    val sleeps = ArrayBuffer.empty[Long]
    val budgetRates = ArrayBuffer.empty[Int]
    private var now = 0L
    private def budget(n: Int) =
      budgetRates += n
      RequestBudget.of(n, 60000L, () => now, ms => { sleeps += ms; now += ms })

    def runtime(
        retry: LoadRetry = LoadRetry.NoWait,
        profile: Option[String] = Some("sc-dev"),
        pricing: scholarchain.storage.vectors.LoadPricing =
          scholarchain.storage.vectors.LoadPricing.RecordedUnverified
    ) =
      LocalVectorLoadMain.Runtime(
        now = () => "2026-11-26T00:00:00Z",
        retry = retry,
        budget = budget,
        profileName = () => profile,
        rowsOf = _ => v.source.withTable("semantic/summaries", rows),
        pricing = pricing
      )

    def call(
        extra: Seq[String] = Seq.empty,
        cap: Capture = new Capture,
        config: Map[String, String] = Map.empty,
        rt: LocalVectorLoadMain.Runtime = runtime(),
        ad: Adapters = adapters,
        newLedger: Boolean = true
    ): (Int, Capture) =
      val own =
        if extra.contains("--resume-from") then Seq("--run-dir", runDir.toString)
        else Seq("--run-dir", runDir.toString, "--out-dir", outDir.toString)
      val code = LocalVectorLoadMain.run(
        own ++ Seq("--spend-ledger", spendFile.toString, "--quota-lock", lockFile.toString) ++
          (if newLedger then Seq("--new-spend-ledger") else Seq.empty) ++ extra,
        LoaderTestKit.config(extra = config),
        () => ad,
        cap.out,
        rt
      )
      (code, cap)

    def lines(file: String): Vector[ujson.Value] =
      val f = outDir.resolve(file)
      if !Files.exists(f) then Vector.empty
      else
        new String(Files.readAllBytes(f), UTF_8).linesIterator.filter(_.nonEmpty)
          .map(l => ujson.read(l)).toVector

  // ---------------------------------------------------------------- arguments

  test("the rate defaults to 55 per minute and a value above 55 is refused with no override") {
    assert(LocalLoadArgs.parse(Seq("--run-dir", "r", "--out-dir", "o")).toOption.get
      .requestsPerMinute == 55)
    for bad <- Seq("56", "60", "6000", "0") do
      val parsed = LocalLoadArgs.parse(
        Seq("--run-dir", "r", "--out-dir", "o", "--max-requests-per-minute", bad)
      )
      assert(parsed.isLeft, bad)
    assert(
      LocalLoadArgs.parse(
        Seq("--run-dir", "r", "--out-dir", "o", "--max-requests-per-minute", "55")
      ).isRight
    )
    // no override flag exists
    assert(LocalLoadArgs.parse(Seq(
      "--run-dir",
      "r",
      "--out-dir",
      "o",
      "--allow-over-quota"
    )).isLeft)
  }

  test("the main program hands the budget factory 55 by default and refuses 56 before any work") {
    val s = new Setup
    val (code, cap) = s.call(Seq("--dry-run"))
    assert(code == LoaderExit.Ok, cap.all)
    val (bad, c2) = s.call(Seq("--dry-run", "--max-requests-per-minute", "56"))
    assert(bad == LoaderExit.Usage, c2.all)
    assert(s.adapters.built == 0)
  }

  test("the cost cap defaults to USD 0.50 and a higher cap is refused") {
    val d = LocalLoadArgs.parse(Seq("--run-dir", "r", "--out-dir", "o")).toOption.get
    assert(d.maxCostUsd == BigDecimal("0.50"))
    assert(LocalLoadArgs.parse(Seq(
      "--run-dir",
      "r",
      "--out-dir",
      "o",
      "--max-cost-usd",
      "0.51"
    )).isLeft)
    assert(LocalLoadArgs.parse(Seq(
      "--run-dir",
      "r",
      "--out-dir",
      "o",
      "--max-cost-usd",
      "0"
    )).isLeft)
    assert(LocalLoadArgs.parse(Seq("--run-dir", "r", "--out-dir", "o", "--max-cost-usd", "0.25"))
      .toOption.get.maxCostUsd == BigDecimal("0.25"))
  }

  // ---------------------------------------------------------------- dry run

  test("a dry run builds no client, makes no call, writes nothing and prints the plan") {
    val s = new Setup
    val (code, cap) = s.call(Seq("--dry-run"))
    assert(code == LoaderExit.Ok, cap.all)
    assert(s.adapters.built == 0, "no client was constructed")
    assert(s.inner.calls == 0)
    assert(s.store.vectorsPut == 0 && s.store.listCalls == 0)
    assert(!Files.exists(s.outDir), "a dry run writes no file")
    val out = cap.stdout
    assert(out.contains("profile=sc-dev"), out)
    assert(out.contains("region=xx-test-1"), out)
    s.layout.allIndexes.foreach(i => assert(out.contains(s"index ${i.name} units=1"), out))
    assert(out.contains("expectedDuration="), out)
    assert(out.contains("totalUsd="), out)
    assert(out.contains("rate=55/min"), out)
    assert(out.contains("plan vectors=5") && out.contains("deselectedByMaxVectors=0"), out)
    assert(!out.contains("AKIA") && !out.toLowerCase.contains("secret"), "no credential is printed")
    assert(!out.contains("Researcher profile text"), "no summary text is printed")
    assert(Files.readAllBytes(s.manifestFile).sameElements(s.manifestBytes), "the run is read only")
  }

  test("a dry run whose estimate is over the cap exits 5 and still calls nothing") {
    val s = new Setup
    val (code, cap) = s.call(Seq("--dry-run", "--max-cost-usd", "0.0000001"))
    assert(code == LoaderExit.Refused, cap.all)
    assert(s.adapters.built == 0)
  }

  // ---------------------------------------------------------------- load, provenance, resume

  test("a load embeds and puts every summary into its own index, with provenance on each vector") {
    val s = new Setup
    val (code, cap) = s.call()
    assert(code == LoaderExit.Ok, cap.all)
    assert(s.inner.calls == 5)
    s.layout.allIndexes.foreach(i => assert(s.store.size(i) == 1, i.name))
    val summaryIds = s.rows.map(_.value("summaryId").str).toSet
    val keys = s.layout.allIndexes.flatMap(s.store.keys).toSet
    assert(keys == summaryIds, "the vector key is the summaryId, verbatim")
    val any =
      s.store.stored(s.layout.allIndexes.head, s.store.keys(s.layout.allIndexes.head).head).get
    val md = any.metadata.obj
    assert(md("runId").str == s.v.run.runId)
    assert(md("snapshotId").str == Fixtures.Snapshot)
    assert(md("embeddingModelId").str == "test-embed-model")
    assert(md("embeddingModelVersion").str == "v1")
    assert(md("textHash").str.nonEmpty && md("evidenceIds").arr.nonEmpty)
    assert(!md.value.contains("text"), "no text in the metadata")
    // windowKey is stored (filterable) on the windowed types and absent on the others
    def metaOf(t: scholarchain.storage.vectors.VectorIndexType) =
      val ix = s.layout.indexRef(t)
      s.store.stored(ix, s.store.keys(ix).head).get.metadata.obj
    assert(
      metaOf(scholarchain.storage.vectors.VectorIndexType.ResearcherProfile).contains("windowKey")
    )
    assert(
      !metaOf(scholarchain.storage.vectors.VectorIndexType.PaperAbstract).contains("windowKey")
    )
    val ledger = s.lines(LoadJournal.LedgerFile)
    assert(ledger.count(_("t").str == "embedded") == 5 && ledger.count(_("t").str == "put") == 5)
    assert(s.lines(LoadJournal.UnitsFile).size == 5)
    val summary = ujson.read(Files.readAllBytes(s.outDir.resolve(LoadJournal.SummaryFile))).obj
    assert(summary("stop").str == "completed" && summary("indexes").arr.size == 5)
    assert(s.adapters.closed == 1)
  }

  test("resume: the same command run again embeds nothing, puts nothing and exits 0") {
    val s = new Setup
    assert(s.call()._1 == LoaderExit.Ok)
    val calls = s.inner.calls
    val puts = s.store.putCalls
    val ledgerBefore = s.lines(LoadJournal.LedgerFile).size
    val (code, cap) = s.call()
    assert(code == LoaderExit.Ok, cap.all)
    assert(s.inner.calls == calls, "no embedding call on resume")
    assert(s.store.putCalls == puts, "no put on resume")
    assert(s.lines(LoadJournal.LedgerFile).size == ledgerBefore, "the ledger did not grow")
    assert(cap.stdout.contains("nothing to do"), cap.stdout)
    // the dry run of the resumed state shows everything already done
    val (_, dry) = s.call(Seq("--dry-run"))
    assert(dry.stdout.contains("toEmbed=0 alreadyInLedger=5"), dry.stdout)
  }

  test("resume after a partial load embeds only what is missing") {
    val s = new Setup(tokensPerCall = 3000000)
    // the cap stops the load after the first vector (see the mid-run test); resume with a higher cap
    val (first, _) = s.call(Seq("--max-cost-usd", "0.05", "--planned-queries", "0"))
    assert(first == LoaderExit.Refused)
    assert(s.inner.calls == 1 && s.store.vectorsPut == 1)
    val (second, cap) = s.call(Seq("--max-cost-usd", "0.50", "--planned-queries", "0"))
    assert(second == LoaderExit.Ok, cap.all)
    assert(s.inner.calls == 5, "four more calls, none for the vector already loaded")
    assert(s.store.vectorsPut == 5)
  }

  test("a changed embedding model version re-embeds (a vector never silently keeps an old model)") {
    val s = new Setup
    assert(s.call()._1 == LoaderExit.Ok)
    // the configuration and the embedder both say version 2; the indexes still verify (same
    // dimension and metric)
    val v2 = new DeterministicTextEmbedder(VectorFixtures.modelOf("test-embed-model", "v2", 8))
    val ad2 = new Adapters(s.store, s.admin, new TokenFake(v2, 100))
    val (code, cap) = s.call(config = Map("models.embedding_model_version" -> "v2"), ad = ad2)
    assert(code == LoaderExit.Ok, cap.all)
    assert(v2.calls == 5, "every vector is embedded again under the new version")
    val md = s.store.stored(s.layout.allIndexes.head, s.store.keys(s.layout.allIndexes.head).head)
      .get.metadata.obj
    assert(md("embeddingModelVersion").str == "v2")
  }

  // ---------------------------------------------------------------- rate limit

  test("every Titan call takes a slot of the 55 per minute budget, about 1.09 s apart") {
    val s = new Setup
    val (code, cap) = s.call()
    assert(code == LoaderExit.Ok, cap.all)
    assert(s.budgetRates.toSeq == Seq(55), "the budget is built with the default rate")
    assert(s.sleeps.size == 4, s"first call is free, then one wait each: ${s.sleeps}")
    s.sleeps.foreach(ms => assert(ms >= 1090L && ms <= 1092L, ms.toString))
  }

  // ---------------------------------------------------------------- cost

  test("pre-flight: an estimate over the cap refuses with no client, no call and no file") {
    val s = new Setup
    val (code, cap) = s.call(Seq("--max-cost-usd", "0.0000001"))
    assert(code == LoaderExit.Refused, cap.all)
    assert(s.adapters.built == 0 && s.inner.calls == 0 && s.store.vectorsPut == 0)
    assert(!Files.exists(s.outDir))
    assert(cap.stderr.contains("over the cap"), cap.stderr)
  }

  test("mid-run: the load stops, with no further call, once the billed tokens reach the cap") {
    // each call bills 3,000,000 tokens = USD 0.06; the pre-flight estimate (7 tokens each) is tiny
    val s = new Setup(tokensPerCall = 3000000)
    val (code, cap) = s.call(Seq("--max-cost-usd", "0.05", "--planned-queries", "0"))
    assert(code == LoaderExit.Refused, cap.all)
    assert(s.inner.calls == 1, "the second call was refused before it was made")
    assert(s.store.vectorsPut == 1, "the vector already embedded was still put")
    assert(cap.stdout.contains("stop=cost-cap"), cap.stdout)
    val summary = ujson.read(Files.readAllBytes(s.outDir.resolve(LoadJournal.SummaryFile))).obj
    assert(summary("cumulativeTokens").num.toLong == 3000000L)
  }

  test(
    "spend of earlier runs counts: a resumed load whose ledger is already over the cap refuses"
  ) {
    val s = new Setup(tokensPerCall = 3000000)
    assert(s.call(Seq("--max-cost-usd", "0.05", "--planned-queries", "0"))._1 == LoaderExit.Refused)
    val before = s.inner.calls
    val (code, cap) = s.call(Seq("--max-cost-usd", "0.05", "--planned-queries", "0"))
    assert(code == LoaderExit.Refused, cap.all)
    assert(s.inner.calls == before)
  }

  // ---------------------------------------------------------------- rejects and retries

  test(
    "a vector the store refuses is recorded as rejected and the rest still load within tolerance"
  ) {
    val s = new Setup
    val victim = s.rows.head.value("summaryId").str
    s.store.poison(victim)
    val (code, cap) = s.call(Seq("--max-rejects", "1"))
    assert(code == LoaderExit.Ok, cap.all)
    assert(s.store.vectorsPut == 4)
    val rejected = s.lines(LoadJournal.RejectedFile)
    assert(rejected.size == 1)
    assert(rejected.head("stage").str == "put" && rejected.head("key").str == victim)
    val ledgerPuts = s.lines(LoadJournal.LedgerFile).filter(_("t").str == "put").map(_("key").str)
    assert(!ledgerPuts.contains(victim), "a rejected vector is not in the ledger")
    assert(cap.stdout.contains("rejected=1"), cap.stdout)
  }

  test("more rejects than the tolerance stop the load (default tolerance 0 fails closed)") {
    val s = new Setup
    s.store.poison(s.rows.head.value("summaryId").str)
    val (code, cap) = s.call()
    assert(code == LoaderExit.Refused, cap.all)
    assert(cap.stdout.contains("stop=reject-tolerance"), cap.stdout)
  }

  test("a permanent embedding refusal is recorded as a rejected vector at stage embed") {
    val s = new Setup
    val doc = VectorFixtures.Docs.head
    s.inner.rejectText(doc.text, ModelCallError.Permanent("the model refused this input"))
    val (code, cap) = s.call(Seq("--max-rejects", "1"))
    assert(code == LoaderExit.Ok, cap.all)
    val rejected = s.lines(LoadJournal.RejectedFile)
    assert(rejected.map(_("stage").str) == Vector("embed"))
    assert(s.store.vectorsPut == 4)
  }

  test("transient faults are retried, each retry recorded with its reason and attempt number") {
    val s = new Setup
    s.inner.failNext(2)
    s.store.injectPutFaults(1)
    val (code, cap) = s.call()
    assert(code == LoaderExit.Ok, cap.all)
    val retries = s.lines(LoadJournal.RetriesFile)
    assert(retries.count(_("stage").str == "embed") == 2)
    assert(retries.filter(_("stage").str == "embed").map(_("attempt").num.toInt) == Vector(1, 2))
    assert(retries.count(_("stage").str == "put") == 1)
    assert(retries.forall(_("reason").str.nonEmpty))
    assert(s.store.vectorsPut == 5)
    assert(cap.stdout.contains("retries=3"), cap.stdout)
  }

  test("retry is bounded: a persistent transient fault gives up after 4 attempts and rejects") {
    val s = new Setup
    s.inner.failNext(1000)
    val (code, cap) = s.call()
    assert(code == LoaderExit.Refused, cap.all)
    assert(s.inner.calls == 4, "four attempts for the first vector, then the load stopped")
    val retries = s.lines(LoadJournal.RetriesFile)
    assert(retries.map(_("attempt").num.toInt) == Vector(1, 2, 3))
    assert(s.lines(LoadJournal.RejectedFile).head("code").str == "TransientExhausted")
  }

  // ---------------------------------------------------------------- refusals

  test("an embedder whose identity differs from the configured model is refused before any call") {
    val s = new Setup
    val other = new DeterministicTextEmbedder(VectorFixtures.modelOf("test-embed-model", "v9", 8))
    val ad = new Adapters(s.store, s.admin, new TokenFake(other, 100))
    val (code, cap) = s.call(ad = ad)
    assert(code == LoaderExit.Config, cap.all)
    assert(other.calls == 0 && s.store.vectorsPut == 0)
  }

  test("a missing index is a refusal before any embedding call (an index is never created here)") {
    val s = new Setup(provision = false)
    val (code, cap) = s.call()
    assert(code == LoaderExit.Refused, cap.all)
    assert(s.inner.calls == 0 && s.store.vectorsPut == 0)
  }

  test("a run directory that is not a run is refused with a usage-level exit, nothing built") {
    val s = new Setup
    Files.delete(s.manifestFile)
    val (code, _) = s.call()
    assert(code == LoaderExit.Refused)
    assert(s.adapters.built == 0)
  }

  test("a run whose scope is not the deployment's scope is refused by the load gate") {
    val s = new Setup
    val (code, cap) = s.call(config = Map("run.scope" -> "full"))
    assert(code != LoaderExit.Ok, cap.all)
    assert(s.adapters.built == 0 && s.inner.calls == 0)
  }

  test("--max-vectors keeps a deterministic share of each index") {
    val s = new Setup
    val (_, dry) = s.call(Seq("--dry-run", "--max-vectors", "3"))
    assert(dry.stdout.contains("plan vectors=3"), dry.stdout)
    assert(dry.stdout.contains("deselectedByMaxVectors=2"), dry.stdout)
    val (_, again) = s.call(Seq("--dry-run", "--max-vectors", "3"))
    assert(dry.stdout == again.stdout)
  }

  test("a missing configuration key is exit 2 and names the key only") {
    val s = new Setup
    val cap = new Capture
    val code = LocalVectorLoadMain.run(
      Seq("--run-dir", s.runDir.toString, "--out-dir", s.outDir.toString),
      LoaderTestKit.config(without = Set("stores.vector_bucket")),
      () => s.adapters,
      cap.out,
      s.runtime()
    )
    assert(code == LoaderExit.Config)
    assert(cap.stderr.contains("stores.vector_bucket"), cap.stderr)
  }

  // ---------------------------------------------------------------- journal

  test("a ledger whose last line was cut by a crash is read; a damaged earlier line is refused") {
    val dir = Files.createTempDirectory("sc-journal-")
    val good =
      """{"t":"put","index":"b/i","key":"k1","textHash":"h","modelId":"m","modelVersion":"1"}"""
    Files.write(dir.resolve(LoadJournal.LedgerFile), (good + "\n{\"t\":\"pu").getBytes(UTF_8))
    assert(LoadJournal.read(dir).toOption.get.puts.size == 1)
    Files.write(dir.resolve(LoadJournal.LedgerFile), ("{bad\n" + good + "\n").getBytes(UTF_8))
    assert(LoadJournal.read(dir).isLeft)
    assert(LoadJournal.read(dir.resolve("absent")).toOption.get.puts.isEmpty)
  }

  test("a key already loaded for other text is rejected, never overwritten (law 3)") {
    val s = new Setup
    assert(s.call()._1 == LoaderExit.Ok)
    // forge a ledger that says the first key was loaded for other text
    val ledger = s.outDir.resolve(LoadJournal.LedgerFile)
    val lines = new String(Files.readAllBytes(ledger), UTF_8).linesIterator.toVector
    val forged = lines.map { l =>
      val o = ujson.read(l)
      if o("t").str == "put" then o("textHash") = "sha256:other"
      ujson.write(o)
    }
    Files.write(ledger, (forged.mkString("\n") + "\n").getBytes(UTF_8))
    val puts = s.store.putCalls
    val (code, cap) = s.call(Seq("--max-rejects", "10"))
    assert(code == LoaderExit.Ok, cap.all)
    assert(s.store.putCalls == puts)
    assert(s.lines(LoadJournal.RejectedFile).forall(_("code").str == "KeyTextChanged"))
    assert(s.lines(LoadJournal.RejectedFile).size == 5)
  }

  // ================================================================ P16-V2-S2

  /** A billing embedder: every call is an answer the embedder refuses (unusable) but bills. */
  private final class UnusableFake(
      val inner: DeterministicTextEmbedder,
      billing: Billing,
      okEvery: Int = 0
  ) extends TokenCountingEmbedder:
    var calls = 0
    def model: EmbeddingModelIdentity = inner.model
    def embed(text: String): Either[ModelCallError, Vector[Float]] =
      embedCounted(text).map(_.vector)
    def embedCounted(text: String): Either[ModelCallError, TitanEmbedding] =
      embedBilled(text).result
    override def embedBilled(text: String): TitanAnswer =
      calls += 1
      if okEvery > 0 && calls % okEvery == 0 then
        TitanAnswer(inner.embed(text).map(v => TitanEmbedding(v, 10)), Billing.Counted(10))
      else
        TitanAnswer(
          Left(ModelCallError.Permanent("the embedding answer is unusable: test")),
          billing
        )

  private def sum(xs: Vector[ujson.Value], f: ujson.Value => Boolean, k: String): Double =
    xs.filter(f).map(_(k).num).sum

  // ---- m1: the persistent, cross-run spend ledger

  test(
    "every charge of a load is on the spend ledger: Titan per call, PUT and storage per put call"
  ) {
    val s = new Setup(tokensPerCall = 1000)
    val (code, cap) = s.call()
    assert(code == LoaderExit.Ok, cap.all)
    val l = s.spendLines
    assert(l.forall(o => o("budgetId").str == "phase16-v2" && o("activity").str == "vector-load"))
    assert(l.count(_("kind").str == "titan-billed") == 5)
    assert(sum(l, _("kind").str == "titan-billed", "tokens") == 5000.0)
    assert(l.count(_("kind").str == "s3vectors-put") == 5, "one put call per index (5 indexes)")
    assert(l.count(_("kind").str == "s3vectors-storage-month") == 5)
    assert(l.forall(_("runDir").str == s.outDir.toAbsolutePath.normalize.toString))
    assert(l.forall(_("loadKey").str.contains("model=test-embed-model@v1")))
    val total = l.map(o => BigDecimal(o("usd").str)).sum
    val summary = ujson.read(Files.readAllBytes(s.outDir.resolve(LoadJournal.SummaryFile))).obj
    assert(BigDecimal(summary("spendLedgerTotalUsd").str) >= total - BigDecimal("0.000001"))
    assert(summary("spendLedger").str == s.spendFile.toAbsolutePath.normalize.toString)
  }

  test(
    "the cap is ledger-wide: spend of the RETRIEVAL in another directory counts against a load"
  ) {
    val s = new Setup
    val l = SpendLedger.open(s.spendFile).toOption.get
    assert(l.record(SpendRecord(
      SpendActivity.Retrieval,
      "titan-billed",
      "/other/retrieval",
      0,
      1,
      BigDecimal("0.499999")
    )).isRight)
    val (code, cap) = s.call()
    assert(code == LoaderExit.Refused, cap.all)
    assert(cap.stderr.contains("over the cap"), cap.stderr)
    assert(s.adapters.built == 0 && s.inner.calls == 0 && !Files.exists(s.outDir))
  }

  test("the cap is ledger-wide: a fresh --out-dir cannot reset it (another load's spend counts)") {
    val s = new Setup
    val l = SpendLedger.open(s.spendFile).toOption.get
    l.record(SpendRecord(
      SpendActivity.VectorLoad,
      "titan-billed",
      "/old/out",
      0,
      1,
      BigDecimal("0.5"),
      Some("another-load")
    ))
    val (code, cap) = s.call()
    assert(code == LoaderExit.Refused, cap.all)
    assert(s.adapters.built == 0 && s.inner.calls == 0)
    // the dry run says the same and exits 5
    assert(s.call(Seq("--dry-run"))._1 == LoaderExit.Refused)
  }

  test(
    "a deleted spend ledger does not hide what the directory ledger billed: it is charged and recorded"
  ) {
    val s = new Setup(tokensPerCall = 1000)
    assert(s.call()._1 == LoaderExit.Ok)
    Files.delete(s.spendFile)
    val (code, dry) = s.call(Seq("--dry-run"))
    assert(code == LoaderExit.Ok, dry.all)
    assert(dry.stdout.contains("unrecordedInDirLedgerTokens=5000"), dry.stdout)
    // a resumed live run with something to do records it before any call
    val s2 = new Setup(tokensPerCall = 1000)
    assert(s2.call(Seq("--max-vectors", "3"))._1 == LoaderExit.Ok)
    Files.delete(s2.spendFile)
    val (c2, cap2) = s2.call()
    assert(c2 == LoaderExit.Ok, cap2.all)
    val rec = s2.spendLines.filter(_("kind").str == "titan-reconciled")
    assert(rec.size == 1 && rec.head("tokens").num.toLong == 3000L, rec.toString)
  }

  test("a second --out-dir for the same load is refused unless --resume-from names the first") {
    val s = new Setup(tokensPerCall = 3000000)
    assert(s.call(Seq("--max-cost-usd", "0.05", "--planned-queries", "0"))._1 == LoaderExit.Refused)
    val first = s.outDir
    val second = Files.createTempDirectory("sc-out2-").resolve("load")
    val calls = s.inner.calls
    val args = Seq(
      "--run-dir",
      s.runDir.toString,
      "--out-dir",
      second.toString,
      "--spend-ledger",
      s.spendFile.toString,
      "--quota-lock",
      s.lockFile.toString,
      "--planned-queries",
      "0"
    )
    val cap = new Capture
    val code =
      LocalVectorLoadMain.run(args, LoaderTestKit.config(), () => s.adapters, cap.out, s.runtime())
    assert(code == LoaderExit.Refused, cap.all)
    assert(cap.stderr.contains("--resume-from"), cap.stderr)
    assert(cap.stderr.contains(first.toAbsolutePath.normalize.toString), cap.stderr)
    assert(s.inner.calls == calls && !Files.exists(second), "nothing was called or written")
    // the dry run refuses too
    val dry = new Capture
    assert(LocalVectorLoadMain.run(
      args :+ "--dry-run",
      LoaderTestKit.config(),
      () => s.adapters,
      dry.out,
      s.runtime()
    ) == LoaderExit.Refused)
    // --resume-from the first directory continues in it (and --out-dir is not needed)
    val (ok, c3) = s.call(Seq(
      "--resume-from",
      first.toString,
      "--max-cost-usd",
      "0.50",
      "--planned-queries",
      "0"
    ))
    assert(ok == LoaderExit.Ok, c3.all)
    assert(s.inner.calls == 5, "the missing vectors were embedded in the first directory")
    assert(s.lines(LoadJournal.LedgerFile).count(_("t").str == "put") == 5)
  }

  test("--out-dir and --resume-from must name the same directory; a missing one is refused") {
    val a = LocalLoadArgs.parse(Seq("--run-dir", "r", "--out-dir", "o", "--resume-from", "p"))
    assert(a.isLeft && a.left.toOption.get.contains("different directories"))
    assert(LocalLoadArgs.parse(Seq(
      "--run-dir",
      "r",
      "--out-dir",
      "o",
      "--resume-from",
      "o"
    )).isRight)
    assert(LocalLoadArgs.parse(Seq(
      "--run-dir",
      "r",
      "--resume-from",
      "o"
    )).toOption.get.outDir == "o")
    assert(LocalLoadArgs.parse(Seq("--run-dir", "r")).isLeft)
    val s = new Setup
    val (code, cap) = s.call(Seq("--resume-from", s.outDir.resolve("absent").toString))
    assert(code == LoaderExit.Refused && s.adapters.built == 0, cap.all)
  }

  test(
    "the spend ledger and the lock default to .ops/aws-spend/ and are overridden by flags only"
  ) {
    assert(SpendBudget.DefaultPath == ".ops/aws-spend/phase16-v2-spend.jsonl")
    assert(QuotaLock.DefaultPath == ".ops/aws-spend/titan-quota.lock")
    val s = new Setup
    val (_, cap) = s.call(Seq("--dry-run"))
    assert(cap.stdout.contains(s"spend ledger=${s.spendFile.toAbsolutePath.normalize}"), cap.stdout)
    assert(
      cap.stdout.contains(s"quota lock file=${s.lockFile.toAbsolutePath.normalize}"),
      cap.stdout
    )
    assert(cap.stdout.contains("NOTE no spend ledger exists at that path"), cap.stdout)
    assert(LocalLoadArgs.parse(Seq(
      "--run-dir",
      "r",
      "--out-dir",
      "o"
    )).toOption.get.spendLedger.isEmpty)
  }

  // ---- m3: the cross-process quota lock

  test("a live run refuses with exit 5 while another live process holds the quota lock") {
    val s = new Setup
    val held = QuotaLock.tryAcquire(s.lockFile, "retrieval").toOption.get
    try
      val (code, cap) = s.call()
      assert(code == LoaderExit.Refused, cap.all)
      assert(cap.stderr.contains("another live run holds the Titan quota lock"), cap.stderr)
      assert(cap.stderr.contains("program=retrieval"), cap.stderr)
      assert(s.adapters.built == 0 && s.inner.calls == 0 && s.store.vectorsPut == 0)
      assert(!Files.exists(s.outDir) && s.spendLines.isEmpty)
    finally held.close()
  }

  test("a dry run does not take the lock and is not blocked by it") {
    val s = new Setup
    val held = QuotaLock.tryAcquire(s.lockFile, "retrieval").toOption.get
    try
      val (code, cap) = s.call(Seq("--dry-run"))
      assert(code == LoaderExit.Ok, cap.all)
    finally held.close()
    val fresh = new Setup
    val (c2, _) = fresh.call(Seq("--dry-run"))
    assert(c2 == LoaderExit.Ok)
    assert(!Files.exists(fresh.lockFile), "a dry run never creates the lock file")
  }

  test("a live run holds the lock for its whole length and releases it afterwards") {
    val s = new Setup
    var heldDuring: Option[Boolean] = None
    val spy = new TokenFake(s.inner, 100):
      override def embedCounted(text: String) =
        if heldDuring.isEmpty then heldDuring = Some(QuotaLock.tryAcquire(s.lockFile, "spy").isLeft)
        super.embedCounted(text)
    val (code, cap) = s.call(ad = new Adapters(s.store, s.admin, spy))
    assert(code == LoaderExit.Ok, cap.all)
    assert(heldDuring.contains(true), "the lock was held while a Titan call was made")
    val after = QuotaLock.tryAcquire(s.lockFile, "after")
    assert(after.isRight, "released at the end")
    after.toOption.get.close()
    assert(cap.stdout.contains("quota lock taken"), cap.stdout)
  }

  test("the lock is released when the run is refused after taking it (a missing index)") {
    val s = new Setup(provision = false)
    assert(s.call()._1 == LoaderExit.Refused)
    val after = QuotaLock.tryAcquire(s.lockFile, "after")
    assert(after.isRight)
    after.toOption.get.close()
  }

  // ---- m4: tokens billed for unusable answers

  test("an unusable but billed Titan answer is charged to both ledgers and to the guard") {
    val s = new Setup
    val bad = new UnusableFake(s.inner, Billing.Counted(500))
    val (code, cap) = s.call(Seq("--max-rejects", "10"), ad = new Adapters(s.store, s.admin, bad))
    assert(code == LoaderExit.Ok || code == LoaderExit.Refused, cap.all)
    val unusable = s.spendLines.filter(_("kind").str == "titan-unusable-billed")
    assert(unusable.size == 5 && unusable.forall(_("tokens").num == 500.0), unusable.toString)
    val dirLedger = s.lines(LoadJournal.LedgerFile).filter(_("t").str == "unusable")
    assert(dirLedger.size == 5 && dirLedger.forall(_("tokens").num == 500.0))
    assert(LoadJournal.read(s.outDir).toOption.get.billedTokens == 2500L, "resume counts them")
    val summary = ujson.read(Files.readAllBytes(s.outDir.resolve(LoadJournal.SummaryFile))).obj
    assert(summary("tokensThisRun").num.toLong == 2500L && summary(
      "cumulativeTokens"
    ).num.toLong == 2500L)
    assert(s.lines(LoadJournal.RejectedFile).size == 5)
  }

  test("unusable answers bill toward the cap: the load stops although no vector was usable") {
    val s = new Setup
    val bad = new UnusableFake(s.inner, Billing.Counted(3000000)) // USD 0.06 each
    val (code, cap) = s.call(
      Seq("--max-cost-usd", "0.05", "--planned-queries", "0", "--max-rejects", "10"),
      ad = new Adapters(s.store, s.admin, bad)
    )
    assert(code == LoaderExit.Refused, cap.all)
    assert(bad.calls == 1, "the second call was refused before it was made")
    assert(cap.stdout.contains("stop=cost-cap"), cap.stdout)
    assert(s.spendLines.exists(_("kind").str == "titan-unusable-billed"))
  }

  test("an answer with no readable count is charged the loader's own token estimate") {
    val s = new Setup
    val bad = new UnusableFake(s.inner, Billing.AnsweredUncounted)
    s.call(Seq("--max-rejects", "10"), ad = new Adapters(s.store, s.admin, bad))
    val est = s.spendLines.filter(_("kind").str == "titan-unusable-estimated")
    assert(est.size == 5 && est.forall(_("tokens").num > 0), est.toString)
    assert(
      s.lines(LoadJournal.LedgerFile).filter(_("t").str == "unusable").forall(_("estimated").bool)
    )
  }

  test("an answer that was never billed (throttled, refused before sending) is not charged") {
    val s = new Setup
    val none = new UnusableFake(s.inner, Billing.NotBilled)
    s.call(Seq("--max-rejects", "10"), ad = new Adapters(s.store, s.admin, none))
    assert(s.spendLines.forall(!_("kind").str.startsWith("titan")))
    assert(s.lines(LoadJournal.LedgerFile).forall(_("t").str != "unusable"))
  }

  test(
    "an embedder that cannot count is charged the estimate for a permanent refusal (an answer)"
  ) {
    val s = new Setup
    s.inner.rejectText(VectorFixtures.Docs.head.text, ModelCallError.Permanent("refused"))
    val plain = new Adapters(s.store, s.admin, s.inner)
    s.call(Seq("--max-rejects", "1"), ad = plain)
    assert(s.spendLines.count(_("kind").str == "titan-unusable-estimated") == 1)
  }

  // ---- m5, m6: honest prices, credentials

  test(
    "the dry run prints the price sources, says the prices are UNVERIFIED, and the PUT assumption"
  ) {
    val s = new Setup
    val (code, cap) = s.call(Seq("--dry-run", "--put-batch", "7"))
    assert(code == LoaderExit.Ok, cap.all)
    val out = cap.stdout
    assert(out.contains("https://aws.amazon.com/bedrock/pricing/"), out)
    assert(out.contains("https://aws.amazon.com/s3/pricing/"), out)
    assert(out.contains("prices UNVERIFIED - human re-check required"), out)
    assert(out.contains("verifiedOn=none"), out)
    assert(out.contains("at most 7 vectors"), out)
    assert(out.contains("at least 131072 logical bytes"), out)
    assert(out.contains("LoadCost.putCallBillableBytes"), out)
    assert(out.contains("putCalls=5"), out)
  }

  test(
    "verified prices print the date and no UNVERIFIED warning; a matching Region has no warning"
  ) {
    val s = new Setup
    val ok = scholarchain.storage.vectors.LoadPricing.RecordedUnverified.copy(
      verifiedOn = Some(java.time.LocalDate.of(2026, 11, 27)),
      region = "xx-test-1"
    )
    val (_, cap) = s.call(Seq("--dry-run"), rt = s.runtime(pricing = ok))
    assert(cap.stdout.contains("verified by a human on 2026-11-27"), cap.stdout)
    assert(!cap.stdout.contains("UNVERIFIED") && !cap.stdout.contains(
      "not the region the prices are for"
    ))
  }

  test("a configured Region other than the one the prices are for is warned about") {
    val s = new Setup // the test configuration says xx-test-1, the prices are for us-east-1
    val (code, cap) = s.call(Seq("--dry-run"))
    assert(code == LoaderExit.Ok)
    assert(
      cap.stdout.contains("region xx-test-1 is not the region the prices are for (us-east-1)"),
      cap.stdout
    )
  }

  test("the banner says the caller's own profile credentials are used and no role is assumed") {
    val s = new Setup
    val (_, cap) = s.call(Seq("--dry-run"))
    val out = cap.stdout
    assert(out.contains("caller's own profile credentials"), out)
    assert(out.contains("No role is assumed"), out)
    assert(out.contains("provenance label only"), out)
    assert(
      out.contains("least-privilege") && out.contains("InvokeModel") && out.contains("PutVectors"),
      out
    )
  }

  test("the banner prints no vector bucket name, only the name of the variable that holds it") {
    val s = new Setup
    val (_, cap) = s.call(Seq("--dry-run"))
    val all = cap.stdout + cap.stderr
    assert(!all.contains(scholarchain.storage.vectors.VectorFixtures.VectorBucket), all)
    assert(all.contains("SCHOLARCHAIN_VECTOR_BUCKET (set)"), all)
  }

  test("the summary calls the role an intendedRole label, never an assumed one") {
    val s = new Setup
    assert(s.call()._1 == LoaderExit.Ok)
    val summary = ujson.read(Files.readAllBytes(s.outDir.resolve(LoadJournal.SummaryFile))).obj
    assert(summary("credentialSource").str == "caller-profile")
    assert(summary("intendedRole").str.contains("vector-loader-task"))
    assert(summary("intendedRoleNote").str.contains("no role is assumed"))
    assert(!summary.value.contains("roleArn") && !summary.value.contains("assumedRole"))
    assert(summary("pricesVerifiedOn") == ujson.Null && summary("pricesRegion").str == "us-east-1")
  }

  // ---- review-08 finding 2: anchored defaults, absolute explicit paths, first-use flag

  test("a relative --spend-ledger or --quota-lock is refused as a usage error") {
    for flag <- Seq("--spend-ledger", "--quota-lock") do
      val r = LocalLoadArgs.parse(Seq("--run-dir", "r", "--out-dir", "o", flag, "rel/x"))
      assert(r.isLeft && r.left.toOption.get.contains(flag), r.toString)
    val s = new Setup
    val cap = new Capture
    val code = LocalVectorLoadMain.run(
      Seq(
        "--run-dir",
        s.runDir.toString,
        "--out-dir",
        s.outDir.toString,
        "--spend-ledger",
        "x.jsonl"
      ),
      LoaderTestKit.config(),
      () => s.adapters,
      cap.out,
      s.runtime()
    )
    assert(code == LoaderExit.Usage && s.adapters.built == 0, cap.all)
  }

  test("the default ledger and lock resolve to the same files from a subdirectory working dir") {
    val root = Files.createTempDirectory("sc-anchor-")
    Files.write(root.resolve("build.sbt"), Array.emptyByteArray)
    Files.createDirectories(root.resolve(".git"))
    val sub = Files.createDirectories(root.resolve("modules/x/y"))
    val absRoot = root.toAbsolutePath.normalize
    def dry(cwd: Path): String =
      val s = new Setup
      val cap = new Capture
      val code = LocalVectorLoadMain.run(
        Seq("--dry-run", "--run-dir", s.runDir.toString, "--out-dir", s.outDir.toString),
        LoaderTestKit.config(),
        () => s.adapters,
        cap.out,
        s.runtime().copy(cwd = () => cwd)
      )
      assert(code == LoaderExit.Ok, cap.all)
      cap.stdout
    for cwd <- Seq(root, sub) do
      val out = dry(cwd)
      assert(out.contains(s"spend ledger=${absRoot.resolve(SpendBudget.DefaultPath)}"), out)
      assert(out.contains(s"quota lock file=${absRoot.resolve(QuotaLock.DefaultPath)}"), out)
    assert(!Files.exists(absRoot.resolve(SpendBudget.DefaultPath)), "a dry run writes nothing")
  }

  test("a default path with no repository root is refused and nothing is built") {
    val lone = Files.createTempDirectory("sc-lone-")
    if SpendPaths.findRepoRoot(lone).isLeft then
      val s = new Setup
      val cap = new Capture
      val code = LocalVectorLoadMain.run(
        Seq("--run-dir", s.runDir.toString, "--out-dir", s.outDir.toString),
        LoaderTestKit.config(),
        () => s.adapters,
        cap.out,
        s.runtime().copy(cwd = () => lone)
      )
      assert(code == LoaderExit.Refused && s.adapters.built == 0, cap.all)
      assert(cap.stderr.contains("repository root"), cap.stderr)
  }

  test("a live run with no ledger file is refused without --new-spend-ledger, allowed with it") {
    val s = new Setup
    val (c1, cap1) = s.call(newLedger = false)
    assert(c1 == LoaderExit.Refused, cap1.all)
    assert(cap1.stderr.contains("--new-spend-ledger"), cap1.stderr)
    assert(s.adapters.built == 0 && s.inner.calls == 0 && !Files.exists(s.spendFile))
    val (c2, cap2) = s.call()
    assert(c2 == LoaderExit.Ok, cap2.all)
    assert(Files.exists(s.spendFile))
    // once the ledger exists the flag is no longer needed
    val (c3, cap3) = s.call(newLedger = false)
    assert(c3 == LoaderExit.Ok, cap3.all)
  }

  test("a dry run with no ledger reports it, tells how to pass the flag, and does not refuse") {
    val s = new Setup
    val (code, cap) = s.call(Seq("--dry-run"), newLedger = false)
    assert(code == LoaderExit.Ok, cap.all)
    assert(cap.stdout.contains("existing=false") && cap.stdout.contains("--new-spend-ledger"))
  }

  // ---- human decision 4: the profile is named and declared not least-privilege

  test("the banner and summary.json name the profile and say it is not least-privilege") {
    val s = new Setup
    val (code, cap) = s.call()
    assert(code == LoaderExit.Ok, cap.all)
    assert(cap.stdout.contains("leastPrivilege=false"), cap.stdout)
    val summary = ujson.read(Files.readAllBytes(s.outDir.resolve(LoadJournal.SummaryFile))).obj
    assert(summary("awsProfile").str == "sc-dev")
    assert(summary("leastPrivilege").bool == false)
    assert(summary("leastPrivilegeNote").str.contains("docs/limitations.md section 10"))
    val s2 = new Setup
    val (_, capNone) = s2.call(Seq("--dry-run"), rt = s2.runtime(profile = None))
    assert(capNone.stdout.contains("AWS_PROFILE not set"))
  }
