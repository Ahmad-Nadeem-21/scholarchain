package scholarchain.storage.cli

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError

/** Arguments, exit codes, configuration views and source hygiene of the three loader entry points.
  */
class LoaderArgsAndConfigSpec extends AnyFunSuite:
  private val Root = "s3://sc-test-curated/graph/env=dev/scope=bounded/run=run_v1_abc"

  test("--output-root takes a value, as two words or with =") {
    assert(LoaderArgs.parse(Seq("--output-root", Root), false) == Right(LoaderArgs(Root, false)))
    assert(LoaderArgs.parse(Seq(s"--output-root=$Root"), false) == Right(LoaderArgs(Root, false)))
  }

  test("--with-summary-texts is accepted only where allowed") {
    assert(
      LoaderArgs.parse(Seq("--output-root", Root, "--with-summary-texts"), true) ==
        Right(LoaderArgs(Root, true))
    )
    assert(
      LoaderArgs.parse(Seq("--with-summary-texts", "--output-root", Root), true) ==
        Right(LoaderArgs(Root, true))
    )
    assert(LoaderArgs.parse(Seq("--output-root", Root, "--with-summary-texts"), false).isLeft)
  }

  test("a missing, repeated, unknown or malformed argument is refused") {
    val bad = Vector(
      Seq.empty[String],
      Seq("--output-root"),
      Seq("--output-root", "--with-summary-texts"),
      Seq("--output-root", Root, "--output-root", Root),
      Seq("--output-root", Root, s"--output-root=$Root"),
      Seq("--output-root", Root, "--delete"),
      Seq(Root),
      Seq("--output-root", "https://example.com/x"),
      Seq("--output-root", "s3://"),
      Seq("--output-root", "s3://UPPER_BUCKET/x"),
      Seq("--output-root", "")
    )
    bad.foreach(a => assert(LoaderArgs.parse(a, true).isLeft, a.toString))
  }

  test("an argument is never repeated in a refusal") {
    val sentinel = "AKIAEXAMPLESECRETVALUE0123"
    Vector(
      Seq("--output-root", sentinel),
      Seq("--output-root", Root, sentinel),
      Seq(s"--output-root=$sentinel", sentinel),
      Seq(sentinel)
    ).foreach { a =>
      val msg = LoaderArgs.parse(a, true).left.getOrElse(fail("expected a refusal"))
      assert(!msg.contains(sentinel), msg)
    }
  }

  test("exit codes are distinct and a storage error maps to its documented code") {
    assert(LoaderExit.All.distinct.size == LoaderExit.All.size)
    assert(LoaderExit.of(StorageError.Transient("x")) == LoaderExit.Transient)
    assert(LoaderExit.of(StorageError.StaleState("w", "a", "b")) == LoaderExit.Stale)
    Vector[StorageError](
      StorageError.NotFound("s3://b/k"),
      StorageError.NotLoadable("r"),
      StorageError.ScopeMismatch("w", "a", "b"),
      StorageError.ConflictingContent("u", "h1", "h2"),
      StorageError.IntegrityFailure("x"),
      StorageError.IndexMissing("b/i"),
      StorageError.Invalid("m", Vector("p")),
      StorageError.InvalidArgument("x")
    ).foreach(e => assert(LoaderExit.of(e) == LoaderExit.Refused, e.toString))
  }

  test("the graph view reads the bulk-load role (stores.neptune_bulk_load_role_arn)") {
    val s = LoaderConfig.graph(LoaderTestKit.config().toOption.get).toOption.get
    assert(s.bulkLoadRoleArn == LoaderTestKit.BulkArn)
    assert(s.writerRoleArn == LoaderTestKit.WriterArn)
    assert(s.bulkLoadRoleArn != s.writerRoleArn)
  }

  test("a missing key is reported by key, with every missing key together, and no value") {
    val v = LoaderTestKit
      .config(without = Set("stores.neptune_bulk_load_role_arn", "stores.neptune_endpoint"))
      .toOption
      .get
    val keys = LoaderConfig.graph(v).left.getOrElse(Vector.empty).map(_.key)
    assert(keys.contains("stores.neptune_bulk_load_role_arn"), keys.toString)
    assert(keys.contains("stores.neptune_endpoint"), keys.toString)
  }

  test("the run view needs neither Neptune nor embedding keys; the vector view needs the model") {
    val noNeptune = LoaderTestKit.config(without =
      Set(
        "stores.neptune_endpoint",
        "stores.neptune_writer_role_arn",
        "stores.neptune_bulk_load_role_arn",
        "models.embedding_model_id"
      )
    ).toOption.get
    assert(LoaderConfig.run(noNeptune).isRight)
    assert(
      LoaderConfig.vector(noNeptune).left.getOrElse(Vector.empty).map(_.key) ==
        Vector("models.embedding_model_id")
    )
  }

  test("the vector view reads the model and the reject tolerance") {
    val v = LoaderTestKit.config(extra = Map("storage.vector_max_rejects" -> "3")).toOption.get
    val s = LoaderConfig.vector(v).toOption.get
    assert(s.maxRejects == 3)
    assert(s.embedding.modelId == "test-embed-model" && s.embedding.dimension == 8)
  }

  // ------------------------------------------------------------------ source hygiene

  private def cliSources: Vector[(String, String)] =
    val dir: Path =
      Vector(
        "modules/storage/src/main/scala/scholarchain/storage/cli",
        "src/main/scala/scholarchain/storage/cli"
      )
        .map(Paths.get(_))
        .find(Files.isDirectory(_))
        .getOrElse(fail("cli sources not found"))
    val s = Files.list(dir)
    try
      s.iterator().asScala.toVector.sortBy(_.toString).map(p =>
        p.getFileName.toString -> new String(Files.readAllBytes(p), UTF_8)
      )
    finally s.close()

  private def code(text: String): String =
    text.linesIterator.filterNot(l => l.trim.startsWith("*") || l.trim.startsWith("/**")).mkString(
      "\n"
    )

  test("no entry point reads the environment itself; the core loader is the one source") {
    val files = cliSources
    assert(files.size >= 5, files.map(_._1).toString)
    files.foreach { (name, text) =>
      Vector("sys.env", "getenv", "sys.props", "System.getProperty").foreach(bad =>
        assert(!code(text).contains(bad), s"$name reads $bad")
      )
    }
    val mains = files.filter(_._1.endsWith("Main.scala"))
    // the three loaders, the embedder service, the enqueue mode, the graph count program, the
    // priority keys program and the laptop vector load
    assert(mains.size == 8, mains.map(_._1).toString)
    mains.foreach((n, t) => assert(code(t).contains("ConfigLoader.loadFromSystem()"), n))
  }

  test("only main methods exit the JVM, and nothing logs a configuration value") {
    cliSources.foreach { (name, text) =>
      val c = code(text)
      assert(!c.contains("println(") || name == "LoaderCommon.scala", s"$name prints directly")
      assert(!c.contains("LoggerFactory"), name)
      val exits = c.linesIterator.filter(_.contains("sys.exit")).size
      // the laptop load exits only through LoaderOut.terminate, the one exit in LoaderCommon
      val expected =
        if name == "LocalVectorLoadMain.scala" then 0
        else if name.endsWith("Main.scala") || name == "LoaderCommon.scala" then 1
        else 0
      assert(exits == expected, s"$name: $exits exits")
    }
  }

  test("the production adapters hand out a table reader and need no network to be released") {
    val ad = new AwsLoaderAdapters
    val reader = ad.tableReader()
    assert(reader.isRight)
    // no S3 client was built, so a read is refused (a fixed text) and touches no network
    val table = scholarchain.storage.tables.ParquetTestKit.table("t", 0)
    val root = scholarchain.storage.s3.S3Location("sc-test-spark-out", "run=x")
    val r = reader.toOption.get.rows(root, table)
    assert(r.left.exists(_.message.contains("before the S3 client was built")), r.toString)
    ad.close()
    ad.close()
  }

  test("the deferred reader uses the store the adapters built and caches one retry layer") {
    val store = new scholarchain.storage.s3.InMemoryObjectStore(Set("sc-test-spark-out"))
    val root = scholarchain.storage.s3.S3Location("sc-test-spark-out", "run=x")
    val table = scholarchain.storage.tables.ParquetTestKit.table("t", 0)
    val reader = new DeferredRowSource(() => Some(store))
    assert(reader.rows(root, table) == Right(Vector.empty))
    assert(reader.rows(root, table) == Right(Vector.empty))
  }
