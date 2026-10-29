package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.ids.{ChunkId, ContentHash, RunId}
import scholarchain.core.model.RunScope
import scholarchain.storage.s3.*

class KeyLayoutSpec extends AnyFunSuite:
  import Fixtures.*

  private val runId: String = RunId.of(runManifest())
  private val runDir: String = "run=" + runId.replace(':', '_')

  private val summaryId: String =
    ChunkId
      .of(
        "scr:v2:0123456789abcdef0123456789abcdef",
        "spark-summary-format-v1",
        "researcher-profile",
        None,
        ContentHash.of("text")
      )
      .fold(m => fail(m), identity)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  test("buckets come from configuration: raw, curated family, artifact family") {
    val l = layout()
    assert(l.bucketFor(StorageZone.Raw) == RawBucket)
    List(StorageZone.Curated, StorageZone.Graph, StorageZone.SemanticContext).foreach(z =>
      assert(l.bucketFor(z) == CuratedBucket)
    )
    List(StorageZone.Reports, StorageZone.Logs, StorageZone.Runs).foreach(z =>
      assert(l.bucketFor(z) == ArtifactBucket)
    )
  }

  test("every zone has its own prefix family") {
    assert(StorageZone.values.map(_.wire).toSeq ==
      Seq("raw", "curated", "graph", "semantic-context", "reports", "logs", "runs"))
  }

  test("run-scoped keys carry environment, scope and the Spark run directory name") {
    val ref = ok(layout().runScoped(StorageZone.Graph, runId, "export/edges.csv"))
    assert(ref.bucket == CuratedBucket)
    assert(ref.key == s"graph/env=dev/scope=bounded/$runDir/export/edges.csv")
    val full = ok(layout(
      RunScope.Full,
      DeploymentEnvironment.Staging
    ).runScoped(StorageZone.Logs, runId, "a.log"))
    assert(full.key == s"logs/env=staging/scope=full/$runDir/a.log")
    assert(full.bucket == ArtifactBucket)
  }

  test("the run directory segment equals the one Spark writes (run ID with ':' as '_')") {
    assert(KeySegments.idSegment(runId) == runId.replace(':', '_'))
    assert(ok(layout().runPrefix(StorageZone.Runs, runId)).endsWith(s"/$runDir/"))
  }

  test("run-scoped keys differ between bounded and full for the same run ID") {
    val b = ok(layout(RunScope.Bounded).runScoped(StorageZone.Runs, runId, "x.json"))
    val f = ok(layout(RunScope.Full).runScoped(StorageZone.Runs, runId, "x.json"))
    assert(b.key != f.key)
    assert(b.key.contains("scope=bounded") && f.key.contains("scope=full"))
  }

  test("stable keys never contain the run scope, a run ID or a snapshot label") {
    val keys = List(RunScope.Bounded, RunScope.Full).map(s =>
      ok(layout(s).summaryText(summaryId)).key
    )
    assert(keys.distinct.size == 1, "a stable key must be identical for both scopes")
    val k = keys.head
    assert(!k.contains("scope=") && !k.contains("bounded") && !k.contains("full"))
    assert(!k.contains("run=") && !k.contains(Snapshot))
    assert(k == s"semantic-context/env=dev/summaries/${summaryId.replace(':', '_')}.txt")
    val generic = ok(layout(RunScope.Full).stable(StorageZone.Curated, "profiles", "p1.json"))
    assert(generic.key == "curated/env=dev/profiles/p1.json")
  }

  test(
    "a summary key is a function of the summary ID alone (same ID, same key; new text, new key)"
  ) {
    val other = ChunkId
      .of(
        "scr:v2:0123456789abcdef0123456789abcdef",
        "spark-summary-format-v1",
        "researcher-profile",
        None,
        ContentHash.of("other text")
      )
      .fold(m => fail(m), identity)
    val l = layout()
    assert(ok(l.summaryText(summaryId)) == ok(l.summaryText(summaryId)))
    assert(ok(l.summaryText(summaryId)).key != ok(l.summaryText(other)).key)
  }

  test("keys are deterministic: the same inputs give the same key every time") {
    val a =
      (1 to 3).map(_ => ok(layout().runScoped(StorageZone.Runs, runId, "run/run-metrics.json")).key)
    assert(a.distinct.size == 1)
  }

  test("raw keys follow the dataset manifest template and do not include env or scope") {
    val ref = ok(layout().raw("dblp", "2024-06-01", "dblp.xml.gz"))
    assert(ref.bucket == RawBucket)
    assert(ref.key == "raw/dblp/snapshot_date=2024-06-01/dblp.xml.gz")
    assert(layout().raw("dblp", "20240601", "x").isLeft)
    assert(layout().raw("db/lp", "2024-06-01", "x").isLeft)
  }

  test("a malformed run ID, a raw run-scoped key, and unsafe relative paths are refused") {
    val l = layout()
    assert(l.runScoped(StorageZone.Runs, "run:v1:short", "a").isLeft)
    assert(l.runScoped(StorageZone.Runs, null, "a").isLeft)
    assert(l.runScoped(StorageZone.Raw, runId, "a").isLeft)
    assert(l.stable(StorageZone.Raw, "k", "n").isLeft)
    List("", "/a", "a/", "a//b", "../a", "a/../b", "a b", "a?b", "a:b", "a\\b").foreach(p =>
      assert(l.runScoped(StorageZone.Runs, runId, p).isLeft, s"path '$p'")
    )
    assert(l.summaryText("chk:v1:nothex").isLeft)
  }

  test("a key that would exceed 1024 bytes is refused") {
    val segs = Seq.fill(5)("s" * 250).mkString("/")
    assert(layout().runScoped(StorageZone.Runs, runId, segs).isLeft)
  }

  test("the scope marker key is per bucket and environment, with no scope in it") {
    val a = ok(layout(RunScope.Bounded).scopeMarker(StorageZone.Runs))
    val b = ok(layout(RunScope.Full).scopeMarker(StorageZone.Runs))
    assert(a == b)
    assert(a.key == "scholarchain-target/env=dev/scope.json")
    assert(ok(layout(env =
      DeploymentEnvironment.Staging
    ).scopeMarker(StorageZone.Runs)).key != a.key)
  }

  test("S3 locations: s3, s3a and s3n parse alike; others and malformed values are refused") {
    val want = S3Location("sc-test-spark-out", "outputs/run=x")
    List(
      "s3://sc-test-spark-out/outputs/run=x",
      "s3a://sc-test-spark-out/outputs/run=x/",
      "s3n://sc-test-spark-out/outputs/run=x"
    )
      .foreach(u => assert(S3Location.parse(u) == Right(want), u))
    assert(want.uri == "s3://sc-test-spark-out/outputs/run=x")
    List("hdfs://nn/x", "file:///tmp/x", "/tmp/x", "s3://", "s3://UPPER/x", "s3://b/a//b", null)
      .foreach(u => assert(S3Location.parse(u).isLeft, String.valueOf(u)))
    assert(want.child("load-manifests/s3.json").map(_.key) == Right(
      "outputs/run=x/load-manifests/s3.json"
    ))
    assert(want.child("../x").isLeft)
  }
