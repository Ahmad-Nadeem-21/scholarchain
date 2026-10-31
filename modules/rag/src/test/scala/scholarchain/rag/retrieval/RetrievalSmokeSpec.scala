package scholarchain.rag.retrieval

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.EmbeddingDistanceMetric
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.rag.TestSupport.model
import scholarchain.rag.embedding.HashingTextEmbedder

/** Retrieval smoke tests with known neighbours (semantic retrieval only; graph retrieval is
  * evaluated separately and exactly, from the graph store). Exact search runs over the similarity
  * fake's vectors in test code; no storage type is used.
  */
class RetrievalSmokeSpec extends AnyFunSuite:
  private val similar = new HashingTextEmbedder(model())
  private val sha = new DeterministicTextEmbedder(model())

  test("the fixture corpus is in the golden grammar") {
    assert(SmokeCorpus.offGrammar.isEmpty, SmokeCorpus.offGrammar)
    assert(SmokeCorpus.documents.map(_._1).distinct.size == SmokeCorpus.documents.size)
  }

  test("known neighbours: exact rank orders hold with the similarity-preserving fake") {
    assert(SmokeCorpus.violations(similar) == Vector.empty)
  }

  test("exact orders, spelled out") {
    val ml = SmokeCorpus.ranking(similar, SmokeCorpus.mlQuery).map(_.id)
    assert(ml.filter(SmokeCorpus.profileIds.contains).take(3) == Vector("ml-a", "ml-b", "ml-c"))
    val noA = SmokeCorpus.ranking(similar, SmokeCorpus.mlQuery, Set("ml-a")).map(_.id)
    assert(noA.filter(SmokeCorpus.profileIds.contains).take(2) == Vector("ml-b", "ml-c"))
    val db = SmokeCorpus.ranking(similar, SmokeCorpus.dbQuery).map(_.id)
    assert(db.filter(SmokeCorpus.profileIds.contains).take(2) == Vector("db-a", "db-b"))
    // Distances are strictly increasing along the three ML profiles.
    val d = SmokeCorpus.ranking(similar, SmokeCorpus.mlQuery).filter(h =>
      SmokeCorpus.profileIds.contains(h.id)
    )
    assert(d.take(3).map(_.distance).sliding(2).forall(w => w(0) < w(1)))
  }

  test(
    "negative controls: a removed neighbour is absent, and an area without documents has no near hit"
  ) {
    val without = SmokeCorpus.ranking(similar, SmokeCorpus.mlQuery, Set("ml-a")).map(_.id)
    assert(!without.contains("ml-a"))
    assert(without.head != "ml-a")
    val own = SmokeCorpus.ranking(similar, SmokeCorpus.mlQuery).head.distance
    val marine = SmokeCorpus.ranking(similar, SmokeCorpus.marineQuery).head.distance
    assert(marine > own + 0.05, s"marine best $marine, own best $own")
    // A database query must not rank an ML profile first, and the blank profile is never first.
    assert(!Set(
      "ml-a",
      "ml-b",
      "ml-c",
      "blank"
    ).contains(SmokeCorpus.ranking(similar, SmokeCorpus.dbQuery).head.id))
    assert(SmokeCorpus.ranking(similar, SmokeCorpus.mlQuery).head.id != "blank")
  }

  test("probe built in: with the core SHA-256 fake the same expectations FAIL") {
    val v = SmokeCorpus.violations(sha)
    assert(v.size >= 3, v)
    assert(v.exists(_.startsWith("Q1")) && v.exists(_.startsWith("Q2")))
  }

  test("exact search: cosine and euclidean agree on the best neighbour of unit vectors") {
    val m = model()
    val e = model(metric = EmbeddingDistanceMetric.Euclidean)
    val corpus =
      SmokeCorpus.documents.map((id, _, text) => id -> similar.embedChecked(text).toOption.get)
    val q = similar.embedChecked(SmokeCorpus.mlQuery).toOption.get
    val c = ExactSearch.rank(m, q, corpus)
    val u = ExactSearch.rank(e, q, corpus)
    assert(c.map(_.id) == u.map(_.id))
    assert(c.head.distance >= 0.0 && c.sliding(2).forall(w => w(0).distance <= w(1).distance))
  }

  test("exact search: ties break by ID and the result is the whole corpus") {
    val m = model(dimension = 4)
    val v = Vector(1.0f, 0.0f, 0.0f, 0.0f)
    val r =
      ExactSearch.rank(m, v, Vector("b" -> v, "a" -> v, "c" -> Vector(0.0f, 1.0f, 0.0f, 0.0f)))
    assert(r.map(_.id) == Vector("a", "b", "c") && math.abs(r.last.distance - 1.0) < 1e-9)
  }
end RetrievalSmokeSpec
