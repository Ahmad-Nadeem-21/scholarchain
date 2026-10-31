package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.storage.StorageError
import scholarchain.storage.vectors.VectorFixtures.*

/** S4a, reworked in S4c (D-39 item 4): the index scope claim (D-03 item 3, D-04 m2, D-05). A
  * mismatch or a missing claim is refused before any write or query. Nothing here creates an index:
  * the guard only verifies what Terraform made (the tests stand in for Terraform with `adopt`).
  */
class VectorIndexGuardSpec extends AnyFunSuite:

  private val T = VectorIndexType.ResearcherProfile

  private def info(
      l: VectorLayout,
      t: VectorIndexType = T,
      tags: Option[Map[String, String]] = None,
      dimension: Int = Model.dimension,
      metric: DistanceMetric = DistanceMetric.of(Model.metric),
      nonFilterable: Vector[String] = VectorMetadataSchema.NonFilterableKeys
  ): VectorIndexInfo =
    VectorIndexInfo(
      l.indexRef(t),
      dimension,
      metric,
      nonFilterable,
      tags.getOrElse(l.claimFor(t).toTags)
    )

  test("an index made to the spec (as Terraform makes it) is verified") {
    val a = admin()
    val l = layout()
    provision(a, l)
    VectorIndexType.values.foreach(t =>
      assert(VectorIndexGuard.verify(a, l, t, Model) == Right(()))
    )
    assert(VectorIndexGuard.verifyAll(a, l, Model) == Right(()))
    assert(a.indexNames.size == 5 && a.indexNames.distinct.size == 5)
  }

  test("the spec states name, dimension, metric, non-filterable keys and the four claim tags") {
    val l = layout(RunScope.Full, DeploymentEnvironment.Staging)
    val s = VectorIndexSpec.of(l, VectorIndexType.PaperAbstract, Model)
    assert(s.ref == VectorIndexRef(VectorBucket, "paper-abstract-v1-staging-full"))
    assert(s.dimension == Model.dimension && s.metric == DistanceMetric.of(Model.metric))
    assert(s.nonFilterableKeys == Vector("evidenceIds", "textHash"))
    assert(
      s.tags == Map(
        "scholarchain:claim-version" -> "s3v-index-scope-v1",
        "scholarchain:environment" -> "staging",
        "scholarchain:run-scope" -> "full",
        "scholarchain:index-type" -> "paper-abstract-v1"
      )
    )
    assert(VectorIndexSpec.all(l, Model).map(_.ref.name).distinct.size == 5)
  }

  test("an absent index is IndexMissing, naming the expected index; nothing is created") {
    val a = admin()
    val l = layout()
    val e = VectorIndexGuard.verify(a, l, T, Model)
    e match
      case Left(m: StorageError.IndexMissing) =>
        assert(m.index == l.indexRef(T).show)
        assert(m.message.contains("researcher-profile-v1-dev-bounded"))
        assert(m.message.contains("Terraform"))
      case other => fail(s"expected IndexMissing, got $other")
    assert(a.indexNames.isEmpty, "verify created nothing")
    // verifyAll stops at the first missing index and names it
    val b = admin()
    assert(VectorIndexGuard.verifyAll(
      b,
      l,
      Model
    ).left.exists(_.isInstanceOf[StorageError.IndexMissing]))
    assert(b.indexNames.isEmpty)
  }

  test("an index made outside with no claim is refused and never claimed afterwards") {
    val a = admin()
    val l = layout()
    a.adopt(info(l, tags = Some(Map.empty)))
    val e = VectorIndexGuard.verify(a, l, T, Model)
    assert(e.left.exists(_.isInstanceOf[StorageError.TargetNotClaimed]), e.toString)
    assert(a.describe(l.indexRef(T)).toOption.flatten.exists(_.tags.isEmpty))
  }

  test("a claim for another run scope is a scope mismatch (bounded and full never share)") {
    val a = admin()
    val bounded = layout(RunScope.Bounded)
    val full = layout(RunScope.Full)
    // a full-scope claim sitting on the index that the bounded deployment will open
    a.adopt(info(bounded, tags = Some(full.claimFor(T).toTags)))
    val e = VectorIndexGuard.verify(a, bounded, T, Model)
    e match
      case Left(m: StorageError.ScopeMismatch) =>
        assert(m.expected == "bounded" && m.recorded == "full" && m.where.contains("runScope"))
      case other => fail(s"expected ScopeMismatch, got $other")
  }

  test("a claim for another environment is a scope mismatch") {
    val a = admin()
    val dev = layout(env = DeploymentEnvironment.Dev)
    val staging = layout(env = DeploymentEnvironment.Staging)
    a.adopt(info(dev, tags = Some(staging.claimFor(T).toTags)))
    val e = VectorIndexGuard.verify(a, dev, T, Model)
    e match
      case Left(m: StorageError.ScopeMismatch) =>
        assert(m.expected == "dev" && m.recorded == "staging" && m.where.contains("environment"))
      case other => fail(s"expected ScopeMismatch, got $other")
  }

  test("a claim for another index type is a scope mismatch") {
    val a = admin()
    val l = layout()
    a.adopt(info(l, tags = Some(l.claimFor(VectorIndexType.PaperAbstract).toTags)))
    val e = VectorIndexGuard.verify(a, l, T, Model)
    assert(e.left.exists(_.isInstanceOf[StorageError.ScopeMismatch]), e.toString)
  }

  test("a partial, unknown-version or unparseable claim is Invalid") {
    val l = layout()
    val good = l.claimFor(T).toTags
    val partial = good - IndexScopeClaim.RunScopeTag
    val badVersion = good.updated(IndexScopeClaim.VersionTag, "s3v-index-scope-v0")
    val badEnv = good.updated(IndexScopeClaim.EnvironmentTag, "prod")
    val badScope = good.updated(IndexScopeClaim.RunScopeTag, "everything")
    val badType = good.updated(IndexScopeClaim.IndexTypeTag, "nonsense-v9")
    List(partial, badVersion, badEnv, badScope, badType).foreach { tags =>
      val a = admin()
      a.adopt(info(l, tags = Some(tags)))
      val e = VectorIndexGuard.verify(a, l, T, Model)
      assert(e.left.exists(_.isInstanceOf[StorageError.Invalid]), tags.toString)
    }
  }

  test("unrelated tags do not count as a claim") {
    val l = layout()
    val a = admin()
    a.adopt(info(l, tags = Some(Map("team" -> "search"))))
    val e = VectorIndexGuard.verify(a, l, T, Model)
    assert(e.left.exists(_.isInstanceOf[StorageError.TargetNotClaimed]), e.toString)
  }

  test("dimension, distance metric and non-filterable keys must match (they are immutable)") {
    val l = layout()
    def check(i: VectorIndexInfo) =
      val a = admin()
      a.adopt(i)
      VectorIndexGuard.verify(a, l, T, Model)
    val wrongDim = check(info(l, dimension = 16))
    val wrongMetric = check(info(l, metric = DistanceMetric.Euclidean))
    val wrongKeys = check(info(l, nonFilterable = Vector("textHash")))
    List(wrongDim, wrongMetric, wrongKeys).foreach { r =>
      assert(r.left.exists(_.isInstanceOf[StorageError.Invalid]), r.toString)
    }
    assert(wrongDim.left.exists(_.message.contains("dimension is 16")))
    assert(wrongMetric.left.exists(_.message.contains("distance metric")))
    assert(wrongKeys.left.exists(_.message.contains("non-filterable keys")))
    assert(check(info(l)).isRight)
  }

  test("a missing vector bucket is NotFound, not created") {
    val a = new InMemoryVectorIndexAdmin(Set("some-other-bucket"))
    val e = VectorIndexGuard.verify(a, layout(), T, Model)
    assert(e.left.exists(_.isInstanceOf[StorageError.NotFound]), e.toString)
    assert(a.indexNames.isEmpty)
  }

  test("a transient describe is passed on untouched for the caller's bounded retry") {
    val flaky = new VectorIndexAdmin:
      def describe(ref: VectorIndexRef) = Left(StorageError.Transient("throttled"))
    val e = VectorIndexGuard.verify(flaky, layout(), T, Model)
    assert(e.left.exists(_.transient))
  }
