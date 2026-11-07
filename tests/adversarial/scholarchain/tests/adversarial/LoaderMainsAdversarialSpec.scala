package scholarchain.tests.adversarial

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{
  AwsSettings,
  ConfigContract,
  ConfigError,
  ConfigLoader,
  ConfigValues,
  DeploymentEnvironment
}
import scholarchain.core.model.RunScope
import scholarchain.core.modelcall.{EmbeddingModelIdentity, TextEmbedder}
import scholarchain.storage.aws.BulkStaging
import scholarchain.storage.cli.{
  GraphLoaderMain,
  LoaderAdapters,
  LoaderExit,
  LoaderOut,
  RunLoaderMain,
  VectorLoaderMain,
  VectorWriteParts
}
import scholarchain.storage.dynamodb.{InMemoryDynamoStore, LedgerLayout, RetryPolicy}
import scholarchain.storage.neptune.{
  CredentialRef,
  GraphRowSource,
  GraphTarget,
  InMemoryGraphRowSource,
  InMemoryGraphTarget,
  WriterGraphConnection
}
import scholarchain.storage.s3.{InMemoryObjectStore, ObjectRef, S3Location}
import scholarchain.storage.vectors.WriterVectorConnection
import scholarchain.tests.support.MrFixture

/** Phase 13 work order 13-T1: adversarial tests of the three loader entry points
  * (`scholarchain.storage.cli.{Run,Graph,Vector}LoaderMain`) over fakes. No AWS call is made.
  *
  * Inputs are the committed smoke fixture (`modules/spark/src/test/resources/smoke-fixture`, read
  * only) copied into an in-memory object store, so the loaders see the real Spark manifests.
  * Hostile arguments, a manifest read from a location other than its own `outputRoot`, a manifest
  * of another run scope, oversize manifests, log-forging identifiers, store faults and reruns are
  * each one test. The documented exit-code table is `LoaderExit` (0 ok, 2 config, 3 usage, 4
  * adapters, 5 refused, 6 transient, 7 stale, 8 no reader, 9 unexpected, 10 ledger failed).
  *
  * Canary strings stand for secrets and record text: they must never reach stdout or stderr.
  */
class LoaderMainsAdversarialSpec extends AnyFunSuite:

  private val Canary = "ZQXCANARY"
  private val Raw = "sc-adv-raw"
  private val Curated = "sc-adv-curated"
  private val Artifact = "sc-adv-artifacts"
  private val Prefix = "sc-adv"
  private val FixtureBucket = "scholarchain-smoke-fixture"
  private val FixtureRoot =
    "s3://scholarchain-smoke-fixture/smoke/run=run_v1_cc61ff46fbb1725c1387a76863150b2d"

  // ------------------------------------------------------------------ fixture access

  private lazy val fixtureDir: Path =
    val base = MrFixture.repoRoot.resolve("modules/spark/src/test/resources/smoke-fixture")
    assert(Files.isDirectory(base), s"smoke fixture missing: $base")
    val s = Files.list(base)
    try
      s.iterator.asScala.find(p =>
        Files.isDirectory(p) && p.getFileName.toString.startsWith("run=")
      ).getOrElse(fail("the smoke fixture has no run= directory"))
    finally s.close()

  private val SmallFiles = Vector(
    "load-manifests/s3.json",
    "load-manifests/dynamodb.json",
    "load-manifests/neptune.json",
    "load-manifests/s3vectors.json",
    "run/run-manifest.json",
    "run/run-metrics.json",
    "_RUN_SUCCESS"
  )

  private def fixtureBytes(rel: String): Array[Byte] = Files.readAllBytes(fixtureDir.resolve(rel))

  /** The fixture files (minus `drop`, with `edit` applied) uploaded below `root`. */
  private def uploaded(
      root: String,
      edit: Map[String, Array[Byte] => Array[Byte]] = Map.empty,
      drop: Set[String] = Set.empty
  ): InMemoryObjectStore =
    val loc = S3Location.parse(root).toOption.get
    val store = new InMemoryObjectStore(Set(Raw, Curated, Artifact, loc.bucket))
    SmallFiles.filterNot(drop).foreach { rel =>
      val bytes = edit.get(rel).fold(fixtureBytes(rel))(f => f(fixtureBytes(rel)))
      store.putIfAbsent(loc.child(rel).toOption.get, bytes, "application/json", Map.empty)
        .fold(e => fail(e.message), identity)
    }
    store

  private def replaced(from: String, to: String): Array[Byte] => Array[Byte] =
    b =>
      val s = new String(b, UTF_8)
      assert(s.contains(from), s"fixture no longer contains $from")
      s.replace(from, to).getBytes(UTF_8)

  private def writtenKeys(s: InMemoryObjectStore, buckets: String*): Vector[String] =
    buckets.toVector.flatMap(b => s.keys(b).map(k => s"$b/$k"))

  // ------------------------------------------------------------------ rig

  private val reference: String =
    ConfigLoader.readReference().fold(es => throw new AssertionError(es.mkString), identity)

  private def envVar(key: String): String = ConfigContract.byName(key).envVar

  private val baseEnv: Map[String, String] = Map(
    "environment" -> "dev",
    "run.scope" -> "bounded",
    "aws.region" -> "xx-test-1",
    "aws.account_id" -> "000000000000",
    "storage.raw_bucket" -> Raw,
    "storage.curated_bucket" -> Curated,
    "storage.artifact_bucket" -> Artifact,
    "stores.vector_bucket" -> "sc-adv-vectors",
    "stores.dynamodb_table_prefix" -> Prefix,
    "stores.neptune_endpoint" -> "neptune.example:8182",
    "stores.neptune_writer_role_arn" -> "arn:aws:iam::000000000000:role/sc-adv-graph-loader",
    "stores.neptune_bulk_load_role_arn" -> "arn:aws:iam::000000000000:role/sc-adv-bulk",
    "models.embedding_model_id" -> "adv-embed-model",
    "models.embedding_model_version" -> "v1",
    "models.embedding_dimension" -> "8",
    "models.embedding_distance_metric" -> "cosine"
  ).map((k, v) => envVar(k) -> v)

  private def config(
      without: Set[String] = Set.empty,
      extra: Map[String, String] = Map.empty
  ): Either[Vector[ConfigError], ConfigValues] =
    ConfigLoader.load(
      baseEnv -- without.map(envVar) ++ extra.map((k, v) => envVar(k) -> v),
      reference,
      None
    )

  private final class Capture:
    private val o = new ByteArrayOutputStream
    private val e = new ByteArrayOutputStream
    val out: LoaderOut =
      new LoaderOut(new PrintStream(o, true, UTF_8), new PrintStream(e, true, UTF_8))
    // println ends lines with the platform separator (CRLF on Windows); normalise it.
    def stdout: String = new String(o.toByteArray, UTF_8).replace("\r\n", "\n")
    def stderr: String = new String(e.toByteArray, UTF_8).replace("\r\n", "\n")
    def all: String = stdout + stderr

  private def dynamoStore(): InMemoryDynamoStore =
    new InMemoryDynamoStore(
      (for
        s <- RunScope.values.toVector
        e <- DeploymentEnvironment.values.toVector
        t <- new LedgerLayout(Prefix, e, s).allTables.toOption.get
      yield t).toSet
    )

  private final class Rig(
      val objects: InMemoryObjectStore,
      val dynamo: InMemoryDynamoStore = dynamoStore(),
      val rows: Either[String, GraphRowSource] = Left("no table reader in this test"),
      val objectsProblem: Option[Vector[String]] = None,
      val buildThrows: Boolean = false
  ) extends LoaderAdapters:
    val target = new InMemoryGraphTarget()
    val base: Int = objects.writeCount
    var built = 0
    var closed = 0
    def objects(aws: AwsSettings, t: Int) =
      built += 1
      objectsProblem.toLeft(objects)
    def dynamo(aws: AwsSettings, t: Int) =
      built += 1
      Right(dynamo)
    def graph(
        aws: AwsSettings,
        c: WriterGraphConnection,
        s: BulkStaging,
        bulk: CredentialRef,
        t: Int
    ) =
      built += 1
      Right(target: GraphTarget)
    def vectors(aws: AwsSettings, c: WriterVectorConnection, t: Int) =
      built += 1
      Left(Vector("no vector store in this test"))
    def embedder(aws: AwsSettings, m: EmbeddingModelIdentity, t: Int) =
      built += 1
      Left(Vector("no embedder in this test")): Either[Vector[String], TextEmbedder]
    def tableReader() = rows
    def close(): Unit = closed += 1

  private enum Which:
    case Run, Graph, Vector

  private def invoke(
      which: Which,
      args: Seq[String],
      rig: Rig,
      cfg: Either[Vector[ConfigError], ConfigValues] = config()
  ): (Int, Capture) =
    val cap = new Capture
    val ad = () =>
      if rig.buildThrows then throw new RuntimeException(s"$Canary adapter boom") else rig
    val code = which match
      case Which.Run => RunLoaderMain.run(args, cfg, ad, cap.out, RetryPolicy.NoWait)
      case Which.Graph => GraphLoaderMain.run(args, cfg, ad, cap.out, RetryPolicy.NoWait)
      case Which.Vector => VectorLoaderMain.run(args, cfg, ad, cap.out, RetryPolicy.NoWait)
    (code, cap)

  private def runFixture(
      rig: Rig,
      root: String = FixtureRoot,
      cfg: Either[Vector[ConfigError], ConfigValues] = config()
  ) =
    invoke(Which.Run, Seq("--output-root", root), rig, cfg)

  // ------------------------------------------------------------------ 1. hostile arguments

  private val hostileRoots: Vector[(String, String)] = Vector(
    "parent segment inside the prefix" -> s"s3://$FixtureBucket/smoke/../other/run=x",
    "parent segment first" -> s"s3://$FixtureBucket/../run=x",
    "parent segment last" -> s"s3://$FixtureBucket/smoke/run=x/..",
    "dot segment" -> s"s3://$FixtureBucket/./run=x",
    "empty segment" -> s"s3://$FixtureBucket/smoke//run=x",
    "newline in the prefix" -> s"s3://$FixtureBucket/smoke/run=x\n$Canary",
    "NUL in the prefix" -> s"s3://$FixtureBucket/smoke/run=x\u0000$Canary",
    "carriage return in the prefix" -> s"s3://$FixtureBucket/smoke/run=x\r$Canary",
    "file scheme" -> s"file:///tmp/$Canary/run=x",
    "http scheme" -> s"http://$Canary.example/run=x",
    "https scheme" -> s"https://$Canary.example/run=x",
    "ftp scheme" -> s"ftp://$Canary.example/run=x",
    "local absolute path" -> s"/tmp/$Canary/run=x",
    "windows path" -> s"C:\\$Canary\\run=x",
    "relative path" -> s"$Canary/run=x",
    "scheme without bucket" -> "s3://",
    "scheme with slash only" -> "s3:///run=x",
    "upper-case bucket" -> s"s3://Bad_Bucket_$Canary/run=x",
    "empty value" -> "",
    "whitespace value" -> "   ",
    "oversize value" -> (s"s3://$FixtureBucket/" + ("a" * 2000))
  )

  for which <- Which.values; (label, root) <- hostileRoots do
    test(
      s"$which loader: hostile --output-root ($label) is a usage error, nothing is built or echoed"
    ) {
      val rig = new Rig(uploaded(FixtureRoot))
      val (code, cap) = invoke(which, Seq("--output-root", root), rig)
      assert(code == LoaderExit.Usage, s"exit $code; ${cap.all}")
      assert(rig.built == 0, "an adapter was built for a refused argument")
      assert(!cap.all.contains(Canary), s"the hostile argument was echoed: ${cap.all}")
      assert(!cap.all.exists(c => c == '\u0000' || c == '\r' || c == '\u001b'), cap.all)
      assert(
        cap.stdout.isEmpty && cap.stderr.linesIterator.size == 1,
        s"expected exactly one stderr line: ${cap.all}"
      )
    }

  // Backslash and percent are legal S3 key characters (S3 keys have no path semantics), so these are
  // not usage errors; they must not load anything, write anything or crash.
  for
    which <- Which.values;
    (label, root) <- Vector(
      "backslash traversal" -> s"s3://$FixtureBucket/smoke\\..\\run=x",
      "percent-encoded traversal" -> s"s3://$FixtureBucket/%2e%2e/run=x"
    )
  do
    test(
      s"$which loader: literal-key look-alike traversal ($label) loads nothing and never crashes"
    ) {
      val rig = new Rig(uploaded(FixtureRoot))
      val (code, cap) = invoke(which, Seq("--output-root", root), rig)
      assert(
        Set(LoaderExit.Usage, LoaderExit.Refused, LoaderExit.NoTableReader).contains(code),
        s"exit $code; ${cap.all}"
      )
      assert(rig.objects.writeCount == rig.base && rig.dynamo.writeCount == 0)
      assert(!cap.all.exists(c => c == '\r' || c == '\u001b' || c == '\u0000'))
    }

  for
    which <- Which.values;
    (label, args) <- Vector(
      "no arguments" -> Seq.empty[String],
      "flag without value" -> Seq("--output-root"),
      "flag followed by another flag" -> Seq("--output-root", "--with-summary-texts"),
      "flag given twice" -> Seq("--output-root", FixtureRoot, "--output-root", FixtureRoot),
      "equals form given twice" -> Seq(
        s"--output-root=$FixtureRoot",
        s"--output-root=$FixtureRoot"
      ),
      "unknown flag" -> Seq("--output-root", FixtureRoot, s"--$Canary"),
      "positional extra" -> Seq("--output-root", FixtureRoot, Canary),
      "flag typo" -> Seq("--output_root", FixtureRoot)
    )
  do
    test(s"$which loader: malformed arguments ($label) exit 3 without echo") {
      val rig = new Rig(uploaded(FixtureRoot))
      val (code, cap) = invoke(which, args, rig)
      assert(code == LoaderExit.Usage, s"exit $code; ${cap.all}")
      assert(rig.built == 0)
      assert(!cap.all.contains(Canary), cap.all)
    }

  for which <- Seq(Which.Graph, Which.Vector) do
    test(s"$which loader refuses --with-summary-texts (a RunLoader-only flag) with exit 3") {
      val rig = new Rig(uploaded(FixtureRoot))
      val (code, cap) =
        invoke(which, Seq("--output-root", FixtureRoot, "--with-summary-texts"), rig)
      assert(code == LoaderExit.Usage, s"exit $code; ${cap.all}")
      assert(rig.built == 0)
    }

  test(
    "an s3a:// or s3n:// alias of the manifest's own location loads it; an s3:// rerun is unchanged"
  ) {
    // The three schemes name the same bucket and key (Hadoop aliases); the loader treats them so.
    for scheme <- Seq("s3a", "s3n") do
      val rig = new Rig(uploaded(FixtureRoot))
      val (code, cap) = runFixture(rig, FixtureRoot.replace("s3://", s"$scheme://"))
      assert(code == LoaderExit.Ok, s"$scheme exit $code; ${cap.all}")
      val s3Writes = rig.objects.writeCount
      val (again, cap2) = runFixture(rig)
      assert(again == LoaderExit.Ok && cap2.stdout.contains("outcome=Unchanged"), cap2.all)
      assert(rig.objects.writeCount == s3Writes, s"$scheme then s3 rewrote objects")
  }

  // ------------------------------------------------------------------ 2. configuration

  test("a missing bulk-load role key makes the graph loader exit 2 naming the key, no value") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = invoke(
      Which.Graph,
      Seq("--output-root", FixtureRoot),
      rig,
      config(without = Set("stores.neptune_bulk_load_role_arn"))
    )
    assert(code == LoaderExit.Config, s"exit $code; ${cap.all}")
    assert(cap.stderr.contains("stores.neptune_bulk_load_role_arn"), cap.all)
    assert(!cap.all.contains("sc-adv-graph-loader"), "another key's value leaked: " + cap.all)
    assert(rig.built == 0)
  }

  test("the run loader needs no Neptune or embedding key") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = runFixture(
      rig,
      cfg = config(without =
        Set(
          "stores.neptune_endpoint",
          "stores.neptune_writer_role_arn",
          "stores.neptune_bulk_load_role_arn",
          "models.embedding_model_id",
          "models.embedding_model_version",
          "models.embedding_dimension",
          "models.embedding_distance_metric"
        )
      )
    )
    assert(code == LoaderExit.Ok, cap.all)
  }

  test("the vector loader without the embedding keys exits 2 naming keys only") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = invoke(
      Which.Vector,
      Seq("--output-root", FixtureRoot),
      rig,
      config(without = Set("models.embedding_model_id", "models.embedding_dimension"))
    )
    assert(code == LoaderExit.Config, s"exit $code; ${cap.all}")
    assert(cap.stderr.contains("models.embedding_model_id"), cap.all)
    assert(cap.stderr.contains("models.embedding_dimension"), cap.all)
    assert(!cap.all.contains("adv-embed-model"), cap.all)
  }

  for (key, bad) <- Vector(
      "aws.account_id" -> s"$Canary-not-12-digits",
      "aws.region" -> s"$Canary region!",
      "environment" -> s"prod-$Canary",
      "run.scope" -> s"all-$Canary",
      "stores.dynamodb_table_prefix" -> s"bad prefix $Canary"
    )
  do
    test(s"an invalid $key exits 2 and the invalid value is never echoed") {
      val rig = new Rig(uploaded(FixtureRoot))
      val (code, cap) = runFixture(rig, cfg = config(extra = Map(key -> bad)))
      assert(code == LoaderExit.Config, s"exit $code; ${cap.all}")
      assert(!cap.all.contains(Canary), cap.all)
      assert(rig.built == 0, "an adapter was built from an invalid configuration")
      assert(rig.objects.writeCount == rig.base)
    }

  test(
    "a key present in the process environment as a secret-looking value is not printed on error"
  ) {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = invoke(
      Which.Graph,
      Seq("--output-root", FixtureRoot),
      rig,
      config(extra = Map("stores.neptune_writer_role_arn" -> s"not-an-arn-$Canary"))
    )
    assert(code == LoaderExit.Config, s"exit $code; ${cap.all}")
    assert(cap.stderr.contains("stores.neptune_writer_role_arn"), cap.all)
    assert(!cap.all.contains(Canary), cap.all)
  }

  // ------------------------------------------------------------------ 3. manifests

  test("the real smoke fixture loads through the run loader, and a rerun writes nothing") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (c1, cap1) = runFixture(rig)
    assert(c1 == LoaderExit.Ok, cap1.all)
    assert(cap1.stdout.contains("outcome=Created"), cap1.stdout)
    val s3Writes = rig.objects.writeCount
    val dyWrites = rig.dynamo.writeCount
    assert(s3Writes > 0 && dyWrites >= 1, s"s3 $s3Writes dynamo $dyWrites")
    val (c2, cap2) = runFixture(rig)
    assert(c2 == LoaderExit.Ok, cap2.all)
    assert(cap2.stdout.contains("outcome=Unchanged"), cap2.stdout)
    assert(rig.objects.writeCount == s3Writes, "a rerun wrote to S3")
    assert(rig.dynamo.writeCount == dyWrites, "a rerun wrote to DynamoDB")
    assert(rig.closed == 2, s"adapters closed ${rig.closed} times for 2 runs")
  }

  test(
    "manifests whose outputRoot differs from the location they are read at are refused (5), no writes"
  ) {
    val other =
      "s3://scholarchain-smoke-other/elsewhere/run=run_v1_cc61ff46fbb1725c1387a76863150b2d"
    val rig = new Rig(uploaded(other)) // files copied unchanged: they still name FixtureRoot
    val (code, cap) = runFixture(rig, other)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0)
    assert(
      writtenKeys(rig.objects, Raw, Curated, Artifact).isEmpty,
      writtenKeys(rig.objects, Raw, Curated, Artifact).toString
    )
  }

  test(
    "only the s3 manifest retargeted while the dynamodb manifest still names the old root: refused, no ledger write"
  ) {
    val other =
      "s3://scholarchain-smoke-other/elsewhere/run=run_v1_cc61ff46fbb1725c1387a76863150b2d"
    val rig = new Rig(
      uploaded(other, edit = Map("load-manifests/s3.json" -> replaced(FixtureRoot, other)))
    )
    val (code, cap) = runFixture(rig, other)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0, "the run record was written from a mismatched manifest")
  }

  test("a root that holds no manifests exits 5 (not found), never 9") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = runFixture(rig, FixtureRoot + "_absent")
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0)
  }

  test("a bounded run is refused by a full-scope loader (5) and nothing is written") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = runFixture(rig, cfg = config(extra = Map("run.scope" -> "full")))
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0)
    assert(writtenKeys(rig.objects, Raw, Curated, Artifact).isEmpty)
  }

  test("a manifest claiming scope full is refused by a bounded loader (5), nothing is written") {
    val rig = new Rig(
      uploaded(
        FixtureRoot,
        edit = Map(
          "load-manifests/s3.json" -> replaced(
            "\"runScope\": \"bounded\"",
            "\"runScope\": \"full\""
          )
        )
      )
    )
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0)
    assert(writtenKeys(rig.objects, Raw, Curated, Artifact).isEmpty)
  }

  test("a dynamodb manifest of another scope than the s3 manifest never writes a run record") {
    val rig = new Rig(
      uploaded(
        FixtureRoot,
        edit = Map(
          "load-manifests/dynamodb.json" ->
            ((b: Array[Byte]) =>
              new String(b, UTF_8).replace("\"runScope\": \"bounded\"", "\"runScope\": \"full\"")
                .getBytes(UTF_8)
            )
        )
      )
    )
    val (code, cap) = runFixture(rig)
    assert(code != LoaderExit.Ok && code != LoaderExit.Unexpected, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0, "a run record of the wrong scope was written")
  }

  test("a loader environment of staging writes nothing under an env=dev key") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = runFixture(rig, cfg = config(extra = Map("environment" -> "staging")))
    info(s"staging exit $code ${cap.all.take(300)}")
    val keys = writtenKeys(rig.objects, Raw, Curated, Artifact)
    assert(!keys.exists(_.contains("env=dev")), keys.toString)
  }

  test("an incomplete run (no _RUN_SUCCESS marker) is refused (5), nothing is written") {
    val rig = new Rig(uploaded(FixtureRoot, drop = Set("_RUN_SUCCESS")))
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0)
    assert(writtenKeys(rig.objects, Raw, Curated, Artifact).isEmpty)
  }

  test("a manifest with runStatus FAILED is refused (5), nothing is written") {
    val rig = new Rig(
      uploaded(
        FixtureRoot,
        edit = Map(
          "load-manifests/s3.json" -> replaced(
            "\"runStatus\": \"COMPLETE\"",
            "\"runStatus\": \"FAILED\""
          )
        )
      )
    )
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(writtenKeys(rig.objects, Raw, Curated, Artifact).isEmpty)
  }

  test(
    "an oversize s3 manifest (over the manifest byte cap) is refused (5), never 9 and never loaded"
  ) {
    val pad = Array.fill[Byte](5 * 1024 * 1024)(' '.toByte)
    val rig = new Rig(
      uploaded(FixtureRoot, edit = Map("load-manifests/s3.json" -> (b => b ++ pad)))
    )
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0)
    assert(cap.all.length < 2000, s"output length ${cap.all.length}")
  }

  test("run metrics of another run ID are refused and no run record is written") {
    val rig = new Rig(
      uploaded(
        FixtureRoot,
        edit = Map(
          "run/run-metrics.json" -> replaced(
            "\"runId\": \"run:v1:cc61ff46fbb1725c1387a76863150b2d\"",
            "\"runId\": \"run:v1:00000000000000000000000000000000\""
          )
        )
      )
    )
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0, "a run record was written from foreign metrics")
  }

  test("a truncated manifest (invalid JSON) is refused (5), never 9") {
    val rig = new Rig(
      uploaded(
        FixtureRoot,
        edit = Map("load-manifests/s3.json" -> (b => b.take(b.length / 2)))
      )
    )
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.dynamo.writeCount == 0)
  }

  test("a manifest carrying a log-forging runId cannot forge or inject output lines") {
    val forged = "run:v1:\\nscholarchain-run-loader: loaded run=FORGED \\u001b[31m" + Canary
    val rig = new Rig(
      uploaded(
        FixtureRoot,
        edit = Map(
          "load-manifests/s3.json" ->
            replaced(
              "\"runId\": \"run:v1:cc61ff46fbb1725c1387a76863150b2d\"",
              s"\"runId\": \"$forged\""
            )
        )
      )
    )
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(!cap.all.contains('\u001b'), "an escape character reached the output")
    assert(!cap.all.contains('\r'))
    val lines = cap.all.linesIterator.filter(_.nonEmpty).toVector
    assert(
      lines.forall(_.startsWith("scholarchain-run-loader: ")),
      s"a manifest value started its own line: $lines"
    )
    assert(
      !lines.exists(_.startsWith("scholarchain-run-loader: loaded run=FORGED")),
      lines.toString
    )
    assert(cap.stdout.isEmpty, "a refusal wrote a success line: " + cap.stdout)
  }

  // ------------------------------------------------------------------ 4. exit codes, faults, secrets

  test(
    "exit 4: a store client that cannot be built; nothing is written, only a setting name is printed"
  ) {
    val rig = new Rig(
      uploaded(FixtureRoot),
      objectsProblem = Some(Vector(s"aws.region is not usable"))
    )
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Adapters, s"exit $code; ${cap.all}")
    assert(cap.stderr.contains("aws.region"), cap.all)
    assert(rig.dynamo.writeCount == 0)
    assert(rig.closed == 1, "adapters were not closed after a build failure")
  }

  test("exit 9: an unexpected exception prints only its class name, never its message") {
    val rig = new Rig(uploaded(FixtureRoot), buildThrows = true)
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Unexpected, s"exit $code; ${cap.all}")
    assert(cap.stderr.contains("RuntimeException"), cap.all)
    assert(!cap.all.contains(Canary), cap.all)
  }

  test("exit 8: graph and vector loaders without a Parquet reader read and write nothing") {
    for which <- Seq(Which.Graph, Which.Vector) do
      val rig = new Rig(uploaded(FixtureRoot))
      val before = rig.objects.writeCount
      val (code, cap) = invoke(which, Seq("--output-root", FixtureRoot), rig)
      assert(code == LoaderExit.NoTableReader, s"$which exit $code; ${cap.all}")
      assert(rig.objects.writeCount == before && rig.dynamo.writeCount == 0, which.toString)
      assert(rig.target.currentPointer.toOption.flatten.isEmpty, "graph pointer moved")
  }

  test("exit 8: the run loader with --with-summary-texts and no reader writes nothing") {
    val rig = new Rig(uploaded(FixtureRoot))
    val (code, cap) = invoke(
      Which.Run,
      Seq("--output-root", FixtureRoot, "--with-summary-texts"),
      rig
    )
    assert(code == LoaderExit.NoTableReader, s"exit $code; ${cap.all}")
    assert(rig.objects.writeCount == rig.base && rig.dynamo.writeCount == 0)
  }

  test(
    "exit 5 then 0: a permanent ledger fault after the S3 step is reported, a rerun completes it"
  ) {
    val s3 = uploaded(FixtureRoot)
    val broken = new Rig(s3, dynamo = new InMemoryDynamoStore(Set.empty))
    val (c1, cap1) = runFixture(broken)
    assert(c1 != LoaderExit.Ok && c1 != LoaderExit.Unexpected, s"exit $c1; ${cap1.all}")
    val afterFirst = s3.writeCount
    val healed = new Rig(s3)
    val (c2, cap2) = runFixture(healed)
    assert(c2 == LoaderExit.Ok, cap2.all)
    assert(healed.dynamo.writeCount >= 1, "the rerun did not write the missing run record")
    assert(s3.writeCount == afterFirst, "the rerun rewrote S3 objects that already existed")
  }

  test("exit 6: a transient ledger fault that outlasts the bounded retry") {
    val dy = dynamoStore()
    dy.injectTransientFaults(1000)
    val rig = new Rig(uploaded(FixtureRoot), dynamo = dy)
    val (code, cap) = runFixture(rig)
    assert(code == LoaderExit.Transient, s"exit $code; ${cap.all}")
    assert(dy.callCount < 200, s"unbounded retry: ${dy.callCount} store calls")
  }

  test(
    "no loader output ever carries an ARN, an endpoint, a bucket secret or a table prefix value"
  ) {
    val rig = new Rig(uploaded(FixtureRoot))
    val all =
      for
        which <- Which.values.toVector
        args = Seq("--output-root", FixtureRoot)
      yield invoke(which, args, rig)._2.all
    val joined = all.mkString("\n")
    for secretish <- Vector(
        "arn:aws:iam",
        "neptune.example",
        "sc-adv-bulk",
        "sc-adv-graph-loader",
        "000000000000",
        "adv-embed-model"
      )
    do assert(!joined.contains(secretish), s"$secretish leaked: $joined")
  }

  // ------------------------------------------------------------------ 5. run -> graph -> vector

  test(
    "run, graph, vector in order over the smoke fixture: run loads and reruns clean; graph and vector refuse without a reader and change nothing"
  ) {
    val rig = new Rig(uploaded(FixtureRoot))
    val args = Seq("--output-root", FixtureRoot)
    val (r1, _) = invoke(Which.Run, args, rig)
    assert(r1 == LoaderExit.Ok)
    val snapshot = (rig.objects.writeCount, rig.dynamo.writeCount)
    for _ <- 1 to 2 do
      assert(invoke(Which.Graph, args, rig)._1 == LoaderExit.NoTableReader)
      assert(invoke(Which.Vector, args, rig)._1 == LoaderExit.NoTableReader)
      assert(invoke(Which.Run, args, rig)._1 == LoaderExit.Ok)
    assert((rig.objects.writeCount, rig.dynamo.writeCount) == snapshot, "a rerun changed state")
    assert(rig.closed == 7, s"every invocation must close its adapters; closed ${rig.closed}")
  }

  test(
    "graph loader with a reader that has none of the tables exits 5 (not 9) and leaves the target untouched"
  ) {
    val rig = new Rig(
      uploaded(FixtureRoot),
      rows = Right(new InMemoryGraphRowSource(Map.empty))
    )
    val args = Seq("--output-root", FixtureRoot)
    assert(invoke(Which.Run, args, rig)._1 == LoaderExit.Ok)
    val (code, cap) = invoke(Which.Graph, args, rig)
    assert(code == LoaderExit.Refused, s"exit $code; ${cap.all}")
    assert(rig.target.currentPointer.toOption.flatten.isEmpty, "the pointer moved on a failed load")
    val (again, _) = invoke(Which.Graph, args, rig)
    assert(again == code, "a rerun of a refused load changed its answer")
  }
