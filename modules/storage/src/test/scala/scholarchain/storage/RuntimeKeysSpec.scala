package scholarchain.storage

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{DataPlaneSettings, DeploymentEnvironment}
import scholarchain.core.ids.{BundleId, ChunkId, ContentHash, RunId}
import scholarchain.core.model.RunScope
import scholarchain.storage.s3.*

class RuntimeKeysSpec extends AnyFunSuite:
  import Fixtures.*

  private val data = DataPlaneSettings(CuratedBucket, ArtifactBucket, "sc-test-vectors", "sc")
  private val runId: String = RunId.of(runManifest())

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

  private val bundleId: String =
    BundleId
      .of(EvidenceFixtures.qi(1), Vector("ev:1", "ev:2"))
      .fold(m => fail(m), identity)

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private val combos =
    for
      env <- DeploymentEnvironment.values.toList
      scope <- RunScope.values.toList
    yield (env, scope)

  test("runtime keys are byte-identical to the batch KeyLayout keys, across zones") {
    combos.foreach { (env, scope) =>
      val batch = layout(scope, env)
      val rt = ok(RuntimeKeys.from(data, env, scope))
      assert(rt.environment == env && rt.runScope == scope)
      RuntimeZone.values.foreach { z =>
        assert(rt.bucketFor(z) == batch.bucketFor(z.storageZone))
        assert(ok(rt.runPrefix(z, runId)) == ok(batch.runPrefix(z.storageZone, runId)))
        assert(
          ok(rt.runScoped(z, runId, "a/b.json")) ==
            ok(batch.runScoped(z.storageZone, runId, "a/b.json"))
        )
        assert(
          ok(rt.stable(z, "kind", "n.txt")) == ok(batch.stable(z.storageZone, "kind", "n.txt"))
        )
        assert(ok(rt.scopeMarker(z)) == ok(batch.scopeMarker(z.storageZone)))
      }
      assert(ok(rt.summaryText(summaryId)) == ok(batch.summaryText(summaryId)))
      assert(ok(rt.evidenceBundle(bundleId)) == ok(batch.evidenceBundle(bundleId)))
      assert(ok(rt.answer("a1.json")) == ok(batch.stable(
        StorageZone.Reports,
        "answers",
        "a1.json"
      )))
      assert(ok(batch.answer("a1.json")) == ok(rt.answer("a1.json")))
    }
  }

  test("the runtime zones are exactly semantic-context, reports and runs; there is no raw zone") {
    assert(
      RuntimeZone.values.map(_.storageZone.wire).toList ==
        List("semantic-context", "reports", "runs")
    )
    assert(!RuntimeZone.values.exists(_.storageZone == StorageZone.Raw))
  }

  test("the runtime layout never uses a raw bucket") {
    val rt = ok(RuntimeKeys.from(data, DeploymentEnvironment.Dev, RunScope.Bounded))
    val buckets = RuntimeZone.values.toList.map(rt.bucketFor)
    assert(buckets.toSet == Set(CuratedBucket, ArtifactBucket))
    assert(!buckets.contains(RawBucket))
  }

  test("the runtime layout does not compile raw-zone accessors") {
    def rt: RuntimeKeys = ok(RuntimeKeys.from(data, DeploymentEnvironment.Dev, RunScope.Bounded))
    assert(rt.runScope == RunScope.Bounded)
    assertDoesNotCompile("""rt.raw("d", "2024-06-01", "x")""")
    assertDoesNotCompile("rt.bucketFor(StorageZone.Raw)")
    assertDoesNotCompile("rt.stable(StorageZone.Raw, \"k\", \"n\")")
  }

  test("malformed buckets and ids are refused with typed errors") {
    val bad = data.copy(curatedBucket = "Bad_Bucket")
    assert(RuntimeKeys.from(bad, DeploymentEnvironment.Dev, RunScope.Bounded).isLeft)
    val rt = ok(RuntimeKeys.from(data, DeploymentEnvironment.Dev, RunScope.Bounded))
    assert(rt.summaryText("nope").isLeft)
    assert(rt.evidenceBundle("nope").isLeft)
    assert(rt.answer("../x").isLeft)
  }

  test("a KeyLayout is usable wherever runtime keys are needed") {
    val k: RuntimeKeys = layout()
    assert(ok(k.evidenceBundle(bundleId)).bucket == ArtifactBucket)
  }
