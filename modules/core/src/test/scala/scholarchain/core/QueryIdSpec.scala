package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.*

class QueryIdSpec extends AnyFunSuite:
  private val s1 = "qs:v1:0123456789abcdef0123456789abcdef"
  private val s2 = "qs:v1:fedcba9876543210fedcba9876543210"

  private def q(s: String, t: Long): String =
    QueryId.forIncarnation(s, t).fold(m => fail(m), identity)

  test("frozen known-answer vectors") {
    assert(q(s1, 0L) == "qi:v1:5bc4ba73b7165b313ad29a3dada150c1")
    assert(q(s1, 1700000000000L) == "qi:v1:5c8a8c4361dd8395ab6b5e7ce423d15d")
    assert(q(s2, 1700000000000L) == "qi:v1:2e2611f54acd2a27abd9bebabf9d9dfa")
  }

  test("deterministic and sensitive to each input") {
    assert(q(s1, 5L) == q(s1, 5L))
    assert(q(s1, 5L) != q(s1, 6L))
    assert(q(s1, 5L) != q(s2, 5L))
  }

  test("produced IDs are valid, URL-safe, bounded, and not legacy") {
    val id = q(s1, 1700000000000L)
    assert(QueryId.isValid(id) && QueryId.parse(id) == Right(id))
    assert(id.length == 38 && id.matches("[a-z0-9:]+"))
    assert(!QueryId.isLegacy(id))
    assert(QueryId.isLegacy(s1) && !QueryId.isValid(s1))
  }

  test("forIncarnation refuses malformed inputs") {
    assert(QueryId.forIncarnation("q1", 1L).isLeft)
    assert(QueryId.forIncarnation("", 1L).isLeft)
    assert(QueryId.forIncarnation(null, 1L).isLeft)
    assert(QueryId.forIncarnation("qs:v1:XYZ", 1L).isLeft)
    assert(QueryId.forIncarnation(s1.toUpperCase, 1L).isLeft)
    assert(QueryId.forIncarnation(s1, -1L).isLeft)
  }

  test("parse refuses malformed query IDs") {
    val good = q(s1, 1L)
    val bad = Seq(
      null,
      "",
      " ",
      s1,
      good.toUpperCase,
      good + "0",
      good.dropRight(1),
      good + "\n",
      " " + good,
      good.replace("qi:v1:", "qi:v2:"),
      good.replace("qi:v1:", "qi:v1:../"),
      "qi:v1:" + "g" * 32,
      "evb:v1:" + good.drop(6)
    )
    bad.foreach { b =>
      assert(QueryId.parse(b).isLeft, s"accepted '$b'")
      assert(!QueryId.isValid(b))
    }
  }

  test("query ID, session ID and DOI refusals never echo the input (P1-N5, D-C4)") {
    val sentinel = "AKIAHOSTILE0123456789SECRETPASTE/wJalrXUtnFEMI"
    val pieces = Vector("AKIAHOSTILE", "0123456789SECRET", "SECRETPASTE", "wJalrXUtnFEMI")
    val msgs = Vector(
      QueryId.parse(sentinel),
      QueryId.parse("qi:v1:" + sentinel),
      QueryId.forIncarnation(sentinel, 1L),
      WorkId.normalizeDoi(sentinel),
      WorkId.normalizeDoi("10." + sentinel),
      WorkId.fromSource(WorkNamespace.Doi, sentinel),
      WorkId.fromSource(WorkNamespace.OpenAlex, sentinel),
      WorkId.fromSource(WorkNamespace.Arxiv, sentinel),
      WorkId.fromSource(WorkNamespace.SemanticScholar, sentinel),
      WorkId.fromSource(WorkNamespace.Dblp, sentinel.replace("/", " "))
    )
    msgs.foreach { r =>
      val m = r.left.getOrElse(fail(s"accepted the sentinel: $r"))
      pieces.foreach(p => assert(!m.contains(p), s"echoes $p: $m"))
    }
    assert(msgs.size == 10)
  }

  test("two incarnations with the same evidence get different bundle IDs") {
    val ev =
      Vector("ev:v1:c5e1605c6cc700f51cf5a560f9a7325c", "ev:v1:c1513afa1c32c0d1ef7121c4f9e2324f")
    val b1 = BundleId.of(q(s1, 1L), ev)
    val b2 = BundleId.of(q(s1, 2L), ev)
    assert(b1.isRight && b2.isRight && b1 != b2)
    assert(b1 == BundleId.of(q(s1, 1L), ev.reverse))
  }
