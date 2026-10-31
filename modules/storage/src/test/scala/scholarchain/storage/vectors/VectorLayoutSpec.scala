package scholarchain.storage.vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.RunScope
import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.storage.StorageError
import scholarchain.storage.vectors.VectorFixtures.*

/** S4a: index names, the document-type mapping, naming rules and the service limits. */
class VectorLayoutSpec extends AnyFunSuite:

  private def err[A](e: Either[StorageError, A]): StorageError =
    e.fold(identity, a => fail(s"expected a refusal, got $a"))

  test("there are exactly the five index types, with the Phase 7 names") {
    assert(
      VectorIndexType.values.toVector.map(_.wire) == Vector(
        "researcher-profile-v1",
        "collaboration-community-v1",
        "paper-abstract-v1",
        "collaboration-path-v1",
        "topic-institution-summary-v1"
      )
    )
    assert(VectorIndexType.values.size == 5)
  }

  test("an index is named <type>-<env>-<scope>, for every environment and scope") {
    val l = layout(RunScope.Bounded, DeploymentEnvironment.Dev)
    assert(l.indexName(VectorIndexType.ResearcherProfile) == "researcher-profile-v1-dev-bounded")
    assert(
      l.indexName(VectorIndexType.TopicInstitutionSummary) ==
        "topic-institution-summary-v1-dev-bounded"
    )
    assert(
      layout(RunScope.Full, DeploymentEnvironment.Staging)
        .indexName(VectorIndexType.PaperAbstract) == "paper-abstract-v1-staging-full"
    )
    assert(l.indexRef(VectorIndexType.PaperAbstract).bucket == VectorBucket)
  }

  test("bounded and full runs, and dev and staging, never share an index name") {
    val names =
      for
        s <- RunScope.values.toVector
        e <- DeploymentEnvironment.values.toVector
        t <- VectorIndexType.values.toVector
      yield layout(s, e).indexName(t)
    assert(names.size == 20 && names.distinct.size == 20)
  }

  test("every composed name passes the service naming rules (3 to 63 of a-z 0-9 - .)") {
    for
      s <- RunScope.values.toVector
      e <- DeploymentEnvironment.values.toVector
      ref <- layout(s, e).allIndexes
    do
      assert(VectorNaming.checkIndex(ref.name).isRight, ref.name)
      assert(ref.name.length <= 63 && ref.name.length >= 3)
  }

  test("a bad vector bucket name fails when the layout is built, before any store call") {
    List(
      "Upper-Case",
      "under_score",
      "-leading",
      "trailing-",
      "ab",
      "a" * 64,
      "has space",
      "dot.ted",
      "",
      null
    ).foreach { b =>
      val e = err(VectorLayout.checked(b, DeploymentEnvironment.Dev, RunScope.Bounded))
      assert(e.isInstanceOf[StorageError.InvalidArgument], s"$b -> $e")
      assert(e.message.contains("vector bucket name"), e.message)
    }
    assert(VectorLayout.checked("abc", DeploymentEnvironment.Dev, RunScope.Bounded).isRight)
    assert(
      VectorLayout.checked("a" * 63, DeploymentEnvironment.Dev, RunScope.Bounded).isRight
    )
  }

  test("a configured bucket (stores.vector_bucket) is validated by from()") {
    assert(
      VectorLayout
        .from(storeSettings("bad_bucket"), DeploymentEnvironment.Dev, RunScope.Bounded)
        .isLeft
    )
    val l = VectorLayout
      .from(storeSettings(VectorBucket), DeploymentEnvironment.Staging, RunScope.Full)
      .fold(e => fail(e.message), identity)
    assert(l.bucket == VectorBucket && l.environment == DeploymentEnvironment.Staging)
  }

  test("an index name with an illegal character, length or edge character is refused") {
    List("Upper", "has_underscore", "-x-", "x-", "ab", "a" * 64, "sp ace", "", null).foreach { n =>
      assert(VectorNaming.checkIndex(n).isLeft, String.valueOf(n))
    }
    List("abc", "a.b-c", "a" * 63, "researcher-profile-v1-dev-bounded").foreach { n =>
      assert(VectorNaming.checkIndex(n).isRight, n)
    }
  }

  test("the document type decides the index; an unknown type is refused, never defaulted") {
    val mapping = Vector(
      "researcher-profile" -> VectorIndexType.ResearcherProfile,
      "community" -> VectorIndexType.CollaborationCommunity,
      "collaboration-path" -> VectorIndexType.CollaborationPath,
      "paper" -> VectorIndexType.PaperAbstract,
      "topic" -> VectorIndexType.TopicInstitutionSummary
    )
    mapping.foreach((d, t) => assert(VectorIndexType.forDocumentType(d) == Right(t), d))
    List("institution", "Paper", "", "researcher_profile", null, "paper ").foreach { d =>
      val e = err(VectorIndexType.forDocumentType(d))
      assert(e.isInstanceOf[StorageError.InvalidArgument], String.valueOf(d))
      assert(e.message.forall(c => c >= 0x20 && c <= 0x7e), e.message)
    }
  }

  test("windowed document types are researcher profiles, communities and paths only") {
    assert(
      VectorIndexType.values.filter(VectorIndexType.isWindowed).toSet == Set(
        VectorIndexType.ResearcherProfile,
        VectorIndexType.CollaborationCommunity,
        VectorIndexType.CollaborationPath
      )
    )
  }

  test("the run pointer is ONE item for all five indexes, with one reserved sort key (D-39)") {
    val l = layout()
    assert(l.pointerSortKey == "vector-pointer#current-run")
    assert(l.pointerSortKey.startsWith(VectorLayout.PointerSortKeyPrefix))
    // it does not depend on the index type, and bounded and full deployments use their own tables
    assert(layout(RunScope.Full).pointerSortKey == l.pointerSortKey)
    val methods = classOf[VectorLayout].getMethods.filter(_.getName == "pointerSortKey")
    assert(methods.forall(_.getParameterCount == 0), "no per-index pointer key")
  }

  test("the claim of an index names the deployment's environment, scope and index type") {
    val c =
      layout(RunScope.Full, DeploymentEnvironment.Staging).claimFor(VectorIndexType.PaperAbstract)
    assert(
      c == IndexScopeClaim(
        "s3v-index-scope-v1",
        "staging",
        "full",
        "paper-abstract-v1"
      )
    )
    assert(IndexScopeClaim.fromTags(c.toTags) == Right(Some(c)))
  }

  test("the documented S3 Vectors limits are pinned (aws docs, read 2026-10-28)") {
    val l = VectorLimits.Default
    assert(l.maxFilterableMetadataBytes == 2048 && l.maxTotalMetadataBytes == 40960)
    assert(l.maxMetadataKeys == 50 && l.maxNonFilterableKeys == 10)
    assert(l.maxPutBatch == 500 && l.maxDeleteBatch == 500 && l.maxGetBatch == 100)
    assert(l.maxTopK == 10000 && l.maxFilterConstraints == 100 && l.maxQueryPage == 100)
    assert(l.maxRequestPayloadBytes == 20L * 1024 * 1024)
    assert(l.maxDimension == 4096 && l.maxVectorKeyChars == 1024)
  }

  test("an embedding model identity carries id, version, dimension and metric, all validated") {
    val m =
      EmbeddingModels.of("amazon.titan-embed-text-v2:0", "2", 1024, EmbeddingDistanceMetric.Cosine)
        .fold(e => fail(e.message), identity)
    assert(m.fingerprint == "amazon.titan-embed-text-v2:0@2/1024/cosine")
    assert(EmbeddingModels.of("m", "v", 1, EmbeddingDistanceMetric.Euclidean).isRight)
    assert(EmbeddingModels.of("m", "v", 4096, EmbeddingDistanceMetric.Euclidean).isRight)
    assert(EmbeddingModels.of("m", "v", 0, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModels.of("m", "v", 4097, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModels.of("", "v", 8, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModels.of("m", "", 8, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModels.of("m m", "v", 8, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModels.of(null, "v", 8, EmbeddingDistanceMetric.Cosine).isLeft)
    assert(EmbeddingModels.of("m" * 129, "v", 8, EmbeddingDistanceMetric.Cosine).isLeft)
  }
