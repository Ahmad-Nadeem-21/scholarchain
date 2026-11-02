package scholarchain.rag.embedding

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.EmbeddingModelSettings
import scholarchain.core.ids.{ChunkId, ContentHash}
import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.{
  DeterministicTextEmbedder,
  ModelCallError,
  ModelCallLimits,
  TextEmbedder
}
import scholarchain.rag.TestSupport.model
import scholarchain.rag.templates.SummaryTemplate
import scholarchain.storage.StorageError

class EmbeddingSpec extends AnyFunSuite:
  private def vec(e: TextEmbedder, text: String): Vector[Float] =
    e.embedChecked(text).fold(err => fail(err.message), identity)

  private def cosine(a: Vector[Float], b: Vector[Float]): Double =
    val dot = a.zip(b).map((x, y) => x.toDouble * y).sum
    dot / (math.sqrt(a.map(x => x.toDouble * x).sum) * math.sqrt(b.map(x => x.toDouble * x).sum))

  private val fake = new HashingTextEmbedder(model())

  // ------------------------------------------------------------------ the similarity fake

  test("hashing embedder: deterministic, right size, unit length") {
    val a = vec(fake, "Deep learning researchers at ICML")
    assert(a == vec(fake, "Deep learning researchers at ICML"))
    assert(a.size == 512)
    assert(math.abs(a.map(x => x.toDouble * x).sum - 1.0) < 1e-5)
    assert(vec(new HashingTextEmbedder(model()), "Deep learning researchers at ICML") == a)
  }

  test("hashing embedder: texts that share words are near, unrelated texts are far") {
    val base = "database query optimization researchers publishing at SIGMOD and VLDB"
    val near = "researchers publishing query optimization papers at SIGMOD and VLDB"
    val far = "quantum chemistry spectroscopy of organic molecules"
    val (b, n, f) = (vec(fake, base), vec(fake, near), vec(fake, far))
    assert(cosine(b, n) > 0.6, cosine(b, n))
    assert(cosine(b, f) < 0.2, cosine(b, f))
    assert(cosine(b, n) > cosine(b, f) + 0.4)
  }

  test("hashing embedder: case and punctuation do not matter, word order mostly does not") {
    val a = vec(fake, "Deep Learning, ICML!")
    assert(cosine(a, vec(fake, "deep learning icml")) > 0.999)
    assert(cosine(a, vec(fake, "icml learning deep")) > 0.7)
  }

  test("hashing embedder: another model version or ID gives other vectors") {
    val v1 = vec(fake, "deep learning")
    val v2 = vec(new HashingTextEmbedder(model(version = "v2")), "deep learning")
    val other = vec(new HashingTextEmbedder(model(id = "other-embed")), "deep learning")
    assert(v1 != v2 && v1 != other)
    assert(cosine(v1, v2) < 0.5)
  }

  test(
    "hashing embedder: the core SHA-256 fake does not preserve similarity (why this one exists)"
  ) {
    val sha = new DeterministicTextEmbedder(model())
    val a = "database query optimization researchers publishing at SIGMOD and VLDB"
    val b = "researchers publishing query optimization papers at SIGMOD and VLDB"
    assert(cosine(vec(sha, a), vec(sha, b)) < 0.3)
    assert(cosine(vec(fake, a), vec(fake, b)) > 0.6)
  }

  test("hashing embedder: bounds and degenerate input are InvalidInput, never a vector") {
    assert(fake.embed("").left.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(fake.embed(null).left.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(fake.embed("!!! ... ???").left.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    val small = new HashingTextEmbedder(model(), ModelCallLimits.of(10, 10, 10, 10).toOption.get)
    assert(small.embed("a" * 11).left.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
    assert(small.embed("a" * 10).isRight)
    val ignoring = new HashingTextEmbedder(model(), ignoredTokens = Set("the"))
    assert(ignoring.embed("the the").isLeft)
  }

  test("hashing embedder: tokens are NFKC lower-case letter and digit runs") {
    assert(HashingTextEmbedder.tokens("Zoë O'Neil-2020 ＡＢＣ") ==
      Vector("zoë", "o", "neil", "2020", "abc"))
  }

  // ------------------------------------------------------------------ versioning

  test("decide: no vector embeds, same fingerprint reuses, any identity change re-embeds") {
    val cur = model()
    assert(EmbeddingVersioning.decide(None, cur) == ReembedDecision.EmbedNew)
    assert(EmbeddingVersioning.decide(Some(cur.fingerprint), cur) == ReembedDecision.Reuse)
    Seq(
      model(version = "v2"),
      model(id = "other-embed"),
      model(dimension = 256),
      model(metric = EmbeddingDistanceMetric.Euclidean)
    ).foreach { changed =>
      EmbeddingVersioning.decide(Some(changed.fingerprint), cur) match
        case ReembedDecision.Reembed(reason) =>
          assert(reason.contains(changed.fingerprint) && reason.contains(cur.fingerprint))
        case other => fail(s"expected Reembed for ${changed.fingerprint}, got $other")
    }
  }

  test("a model version change keeps every summaryId but forces re-embedding of each vector") {
    val text = "Researcher profile. Name: source_name=\"Alice Ames\"."
    val id = ChunkId.of(
      "scr:v2:alice",
      SummaryTemplate.FormatVersion,
      "researcher-profile",
      None,
      ContentHash.of(text)
    ).toOption.get
    val v1 = model(version = "v1")
    val v2 = model(version = "v2")
    val store = Map(id -> v1.fingerprint) // what the loader stored
    // The ID is the same under both models (no model input in ChunkId) ...
    assert(ChunkId.of(
      "scr:v2:alice",
      SummaryTemplate.FormatVersion,
      "researcher-profile",
      None,
      ContentHash.of(text)
    ).toOption.contains(id))
    // ... so the stored fingerprint is what says the vector is stale.
    assert(EmbeddingVersioning.decide(store.get(id), v1) == ReembedDecision.Reuse)
    assert(EmbeddingVersioning.decide(store.get(id), v2).isInstanceOf[ReembedDecision.Reembed])
  }

  test("template version and model version are independent") {
    val text = "same text"
    val idV1 = ChunkId.of(
      "scr:v2:alice",
      "spark-summary-format-v1",
      "researcher-profile",
      None,
      ContentHash.of(text)
    ).toOption.get
    val idV2 = ChunkId.of(
      "scr:v2:alice",
      "spark-summary-format-v2",
      "researcher-profile",
      None,
      ContentHash.of(text)
    ).toOption.get
    assert(idV1 != idV2) // a template bump re-keys
    assert(!model().fingerprint.contains(SummaryTemplate.FormatVersion))
    assert(model(version = "v2").fingerprint != model().fingerprint)
    assert(model().fingerprint == "test-embed@v1/512/cosine")
  }

  test("pinFromSettings: the identity comes from configuration and is validated by core") {
    val s = EmbeddingModelSettings("test-embed", "v1", 512, EmbeddingDistanceMetric.Cosine)
    assert(EmbeddingVersioning.pinFromSettings(s) == Right(model()))
    assert(EmbeddingVersioning.pinFromSettings(s.copy(dimension = 0)).isLeft)
    assert(EmbeddingVersioning.pinFromSettings(s.copy(modelId = "")).isLeft)
    assert(EmbeddingVersioning.pinFromSettings(null).isLeft)
  }

  test("pinned query embedder: refuses an embedder of any other identity, no fallback") {
    val ok = PinnedQueryEmbedder.of(fake, model())
    assert(ok.isRight)
    val q = ok.toOption.get.embedQuery("deep learning").toOption.get
    assert(q.model == model() && q.vector.size == 512)
    Seq(
      model(version = "v2"),
      model(dimension = 256),
      model(metric = EmbeddingDistanceMetric.Euclidean)
    )
      .foreach { other =>
        val r = PinnedQueryEmbedder.of(new HashingTextEmbedder(other), model())
        // P-7 probe 1a: the construction-time mismatch is the SAME typed error the port raises
        // at query time, with both identities, not a bare string
        assert(
          r.left.toOption.contains(
            StorageError.EmbeddingModelMismatch(model().fingerprint, other.fingerprint)
          ),
          other.fingerprint
        )
        assert(r.left.toOption.flatMap(ModelMismatch.from).exists(m =>
          m.expected == model().fingerprint && m.actual == other.fingerprint
        ))
      }
    assert(PinnedQueryEmbedder.of(
      null,
      model()
    ).left.exists(_.isInstanceOf[StorageError.InvalidArgument]))
  }

  test("pinned query embedder: model errors surface as typed errors") {
    val p = PinnedQueryEmbedder.of(fake, model()).toOption.get
    assert(p.embedQuery("").left.exists(_.isInstanceOf[ModelCallError.InvalidInput]))
  }
end EmbeddingSpec
