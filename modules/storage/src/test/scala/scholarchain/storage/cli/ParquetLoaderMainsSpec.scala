package scholarchain.storage.cli

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.Fixtures
import scholarchain.storage.cli.LoaderTestKit.{Capture, FakeAdapters}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.s3.S3Location
import scholarchain.storage.tables.{ParquetGraphRowSource, ParquetTestKit}
import scholarchain.storage.vectors.{InMemoryVectorStore, VectorFixtures}
import scholarchain.core.modelcall.DeterministicTextEmbedder

/** The three loader entry points with the Parquet reader wired: the Spark tables are real Parquet
  * files (written by parquet-mr) in the fake object store, read through [[ParquetGraphRowSource]].
  * None of them exits with [[LoaderExit.NoTableReader]] any more.
  */
class ParquetLoaderMainsSpec extends AnyFunSuite:

  test("the graph loader loads Parquet tables to the same graph as the in-memory rows: exit 0") {
    val nr = NeptuneFixtures.neptuneRun()
    val store = LoaderTestKit.combinedStore(nr.run)
    val root = S3Location.parse(nr.run.outputRoot).toOption.get
    ParquetTestKit.upload(store, root, nr.tables)
    val viaParquet = new FakeAdapters(store, rows = Right(new ParquetGraphRowSource(store)))
    val cap = new Capture
    val code = GraphLoaderMain.run(
      Seq("--output-root", nr.run.outputRoot),
      LoaderTestKit.config(),
      () => viaParquet,
      cap.out,
      RetryPolicy.NoWait
    )
    assert(code == LoaderExit.Ok, cap.all)
    val inMemory = new FakeAdapters(
      LoaderTestKit.combinedStore(nr.run),
      rows = Right(nr.rows)
    )
    assert(
      GraphLoaderMain.run(
        Seq("--output-root", nr.run.outputRoot),
        LoaderTestKit.config(),
        () => inMemory,
        new Capture().out,
        RetryPolicy.NoWait
      ) == LoaderExit.Ok
    )
    assert(viaParquet.graphTarget.nodeCount > 0 && viaParquet.graphTarget.edgeCount > 0)
    assert(viaParquet.graphTarget.nodeCount == inMemory.graphTarget.nodeCount)
    assert(viaParquet.graphTarget.edgeCount == inMemory.graphTarget.edgeCount)
  }

  test("the Parquet reader returns exactly the rows the fixtures hold, for every fixture table") {
    val nr = NeptuneFixtures.neptuneRun()
    val store = LoaderTestKit.combinedStore(nr.run)
    val root = S3Location.parse(nr.run.outputRoot).toOption.get
    ParquetTestKit.upload(store, root, nr.tables)
    val reader = new ParquetGraphRowSource(store)
    nr.tables.foreach { (name, rows) =>
      val t = ParquetTestKit.table(name, rows.size.toLong)
      val read = reader.rows(root, t).fold(e => fail(e.message), identity)
      assert(read.toSet == rows.toSet, name)
      assert(read.size == rows.size, name)
    }
  }

  test("a rerun over Parquet writes nothing and exits 0") {
    val nr = NeptuneFixtures.neptuneRun()
    val store = LoaderTestKit.combinedStore(nr.run)
    ParquetTestKit.upload(store, S3Location.parse(nr.run.outputRoot).toOption.get, nr.tables)
    val ad = new FakeAdapters(store, rows = Right(new ParquetGraphRowSource(store)))
    def go() = GraphLoaderMain.run(
      Seq("--output-root", nr.run.outputRoot),
      LoaderTestKit.config(),
      () => ad,
      new Capture().out,
      RetryPolicy.NoWait
    )
    assert(go() == LoaderExit.Ok)
    val writes = ad.graphTarget.writeCalls
    assert(go() == LoaderExit.Ok)
    assert(ad.graphTarget.writeCalls == writes)
  }

  test("a table whose Parquet rows do not match the manifest's rowCount exits 5, writes nothing") {
    val nr = NeptuneFixtures.neptuneRun()
    val store = LoaderTestKit.combinedStore(nr.run)
    val root = S3Location.parse(nr.run.outputRoot).toOption.get
    ParquetTestKit.upload(
      store,
      root,
      nr.tables.updated("nodes/works", nr.tables("nodes/works").take(1))
    )
    val ad = new FakeAdapters(store, rows = Right(new ParquetGraphRowSource(store)))
    val cap = new Capture
    val code = GraphLoaderMain.run(
      Seq("--output-root", nr.run.outputRoot),
      LoaderTestKit.config(),
      () => ad,
      cap.out,
      RetryPolicy.NoWait
    )
    assert(code == LoaderExit.Refused, cap.all)
    assert(ad.graphTarget.nodeCount == 0)
    assert(cap.stderr.contains("number of rows"), cap.stderr)
  }

  test("the run loader with --with-summary-texts and the vector loader work over Parquet") {
    val v = VectorFixtures.vectorRun()
    val store = LoaderTestKit.combinedStore(v.run)
    val root = S3Location.parse(v.run.outputRoot).toOption.get
    ParquetTestKit.upload(store, root, Map("semantic/summaries" -> v.rows))
    val layout = VectorFixtures.layout()
    val admin = VectorFixtures.admin()
    VectorFixtures.provision(admin, layout)
    val vectors = new InMemoryVectorStore(layout.allIndexes.toSet, VectorFixtures.Model.dimension)
    val embedder = new DeterministicTextEmbedder(VectorFixtures.Model)
    val ad = new FakeAdapters(
      store,
      rows = Right(new ParquetGraphRowSource(store)),
      vectorStore = Some((vectors, admin)),
      model = Some(embedder)
    )
    val runCap = new Capture
    val runCode = RunLoaderMain.run(
      Seq("--output-root", v.run.outputRoot, "--with-summary-texts"),
      LoaderTestKit.config(),
      () => ad,
      runCap.out,
      RetryPolicy.NoWait
    )
    assert(runCode == LoaderExit.Ok, runCap.all)
    assert(
      runCap.stdout.contains(s"summaryTexts=total:${v.rows.size}/created:${v.rows.size}"),
      runCap.stdout
    )
    assert(!runCap.all.contains("Researcher profile text"))
    val cap = new Capture
    val code = VectorLoaderMain.run(
      Seq("--output-root", v.run.outputRoot),
      LoaderTestKit.config(),
      () => ad,
      cap.out,
      RetryPolicy.NoWait
    )
    assert(code == LoaderExit.Ok, cap.all)
    assert(embedder.calls == v.rows.size)
    assert(cap.stdout.contains("pointerStep=Advanced"), cap.stdout)
    assert(ad.objectStore.keys(Fixtures.CuratedBucket).exists(_.contains("/summaries/")))
  }
