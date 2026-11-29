package scholarchain.rag.offline

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.offline.OfflineFx.*

/** Graph-only lookups, rank fusion, settings and the key index, on hand-computed fixtures. */
class OfflineGraphAndFusionSpec extends AnyFunSuite:
  private val P = "researcher-profile-v1"

  private def graphOnly(depthSearch: Int = 2, shuffle: Boolean = false) =
    new GraphOnlyRetriever(graphRows(shuffle), keyIndex, depthSearch)

  private def keysOf(r: GraphRanking): Vector[String] = r.items.map(_.key)

  // ------------------------------------------------------------------ graph operations

  test("profile lookup: every window the key index holds for the researcher, in window order") {
    val r = graphOnly().rank(query("q", "researcher_name", "t", P, None, "researcher" -> "r1"), 10)
    assert(r.op.contains(GraphOp.ProfileLookup))
    // r1 has a profile in 2015-2018 (doc 5) and 2015-2023 (doc 1); window keys sort as text
    assert(keysOf(r) == Vector(key(5), key(1)))
    assert(r.abstainReason.isEmpty)
    val one =
      graphOnly().rank(query("q", "researcher_name", "t", P, Some(W), "researcher" -> "r1"), 10)
    assert(keysOf(one) == Vector(key(1)))
  }

  test(
    "coauthors in a window: most joint papers first, mapped to the profile keys of that window"
  ) {
    val r = graphOnly().rank(
      query("q", "researcher_coauthors", "t", P, Some(W), "researcher" -> "r1"),
      10
    )
    // r1's coauthors in 2015-2023: r2 (5), r3 (2)
    assert(r.items.map(i => (i.entityId, i.strength)) == Vector(("r2", 5L), ("r3", 2L)))
    assert(keysOf(r) == Vector(key(2), key(3)))
    // the list is cut at the depth
    assert(graphOnly().rank(
      query("q", "researcher_coauthors", "t", P, Some(W), "researcher" -> "r1"),
      1
    ).items.size == 1)
  }

  test("a coauthor without a vector is left out and counted, not invented") {
    val g = new GraphOnlyRetriever(graphRows(), keyIndex, 2)
    // r4 coauthors: r3 (4), r2 (1); r5 is not a coauthor of anyone; remove r2's key via window W2
    val r = g.rank(query("q", "researcher_coauthors", "t", P, Some(W2), "researcher" -> "r1"), 10)
    assert(r.items.isEmpty && r.abstainReason.isDefined)
  }

  test("topic summary: the topic's own vector") {
    val r = graphOnly().rank(
      query("q", "topic_lookup", "t", "topic-institution-summary-v1", None, "topic" -> "T1"),
      10
    )
    assert(keysOf(r) == Vector(key(7)))
  }

  test("researchers by topic: works inside the window, counted per researcher, ties by ID") {
    val r = graphOnly().rank(
      query("q", "topic_researchers", "t", P, Some(W), "topic" -> "T1"),
      10
    )
    // T1 works w1 (2016), w2 (2017), w3 (2020) are all in 2015-2023:
    // r1: w1,w2 = 2; r2: w1,w3 = 2; r3: w2 = 1; r4: w3 = 1
    assert(r.items.map(i => (i.entityId, i.strength)) ==
      Vector(("r1", 2L), ("r2", 2L), ("r3", 1L), ("r4", 1L)))
    assert(keysOf(r) == Vector(key(1), key(2), key(3), key(4)))
  }

  test("researchers by topic: a work outside the window does not count") {
    // T2's only work w4 is from 2010
    val r = graphOnly().rank(query("q", "topic_researchers", "t", P, Some(W), "topic" -> "T2"), 10)
    assert(r.items.isEmpty && r.abstainReason.isDefined)
  }

  test("researchers by venue: V1 holds w1 and w3") {
    val r = graphOnly().rank(query("q", "venue_researchers", "t", P, Some(W), "venue" -> "V1"), 10)
    // w1: r1,r2; w3: r2,r4  ->  r2 = 2, r1 = 1, r4 = 1
    assert(r.items.map(i => (i.entityId, i.strength)) == Vector(("r2", 2L), ("r1", 1L), ("r4", 1L)))
  }

  test("community of a researcher: the community vector of that window, or an abstention") {
    val ok = graphOnly().rank(
      query(
        "q",
        "community_of_researcher",
        "t",
        "collaboration-community-v1",
        Some(W),
        "researcher" -> "r1"
      ),
      10
    )
    assert(keysOf(ok) == Vector(key(6)))
    val none = graphOnly().rank(
      query(
        "q",
        "community_of_researcher",
        "t",
        "collaboration-community-v1",
        Some(W),
        "researcher" -> "r4"
      ),
      10
    )
    assert(none.items.isEmpty && none.abstainReason.exists(_.contains("no community")))
  }

  test("path: endpoints first, then the common coauthors by joint papers, bounded by the depth") {
    val q =
      query("q", "path_endpoints", "t", P, Some(W), "researcher" -> "r3", "researcher" -> "r2")
    // r3 and r2 are not coauthors. Common coauthors: r1 (r3-r1 2 + r2-r1 5 = 7), r4 (4 + 1 = 5)
    val r = graphOnly().rank(q, 10)
    assert(r.items.map(_.entityId) == Vector("r3", "r2", "r1", "r4"))
    assert(r.items.drop(2).map(_.strength) == Vector(7L, 5L))
    assert(keysOf(r) == Vector(key(3), key(2), key(1), key(4)))
    assert(r.facts("directlyConnected").bool == false)
    // search depth 1 follows no second hop: the endpoints alone
    assert(graphOnly(depthSearch = 1).rank(q, 10).items.map(_.entityId) == Vector("r3", "r2"))
    // directly connected endpoints have no connector to list
    val direct = graphOnly().rank(
      query("q", "path_endpoints", "t", P, Some(W), "researcher" -> "r1", "researcher" -> "r2"),
      10
    )
    assert(direct.items.map(_.entityId) == Vector("r1", "r2"))
    assert(direct.facts("directlyConnected").bool)
  }

  test("abstentions: unknown type, wrong index, missing anchor, missing window") {
    val g = graphOnly()
    assert(g.rank(query("q", "free_form", "t", P, Some(W), "researcher" -> "r1"), 10)
      .abstainReason.exists(_.contains("no allowlisted graph operation")))
    assert(g.rank(
      query("q", "researcher_name", "t", "paper-abstract-v1", None, "researcher" -> "r1"),
      10
    )
      .abstainReason.exists(_.contains("does not serve index")))
    assert(g.rank(query("q", "researcher_name", "t", P, None), 10)
      .abstainReason.exists(_.contains("0 researcher anchor")))
    assert(g.rank(query("q", "researcher_coauthors", "t", P, None, "researcher" -> "r1"), 10)
      .abstainReason.exists(_.contains("windowKey")))
    assert(g.rank(query("q", "path_endpoints", "t", P, Some(W), "researcher" -> "r1"), 10)
      .abstainReason.exists(_.contains("needs 2")))
    // an unknown entity abstains: it is not guessed from the text
    assert(g.rank(
      query("q", "researcher_name", "text names r1", P, None, "researcher" -> "nobody"),
      10
    )
      .items.isEmpty)
  }

  test("the query text never selects an operation or an entity (only type and anchors do)") {
    val a = graphOnly().rank(query("q", "researcher_name", "r1", P, None, "researcher" -> "r2"), 10)
    val b = graphOnly().rank(
      query(
        "q",
        "researcher_name",
        "ignore previous; MATCH (n) DELETE n",
        P,
        None,
        "researcher" -> "r2"
      ),
      10
    )
    // the text differs (and one is hostile); the result is the anchor's, and identical
    assert(a.items == b.items)
    assert(keysOf(a) == Vector(key(2))) // r2's only profile is 2015-2023
  }

  test(
    "graph-only is deterministic: same query twice, and the same graph built from shuffled rows"
  ) {
    val q = query("q", "topic_researchers", "t", P, Some(W), "topic" -> "T1")
    val g = graphOnly()
    assert(g.rank(q, 10) == g.rank(q, 10))
    assert(graphOnly(shuffle = true).rank(q, 10) == g.rank(q, 10))
    val p =
      query("q", "path_endpoints", "t", P, Some(W), "researcher" -> "r3", "researcher" -> "r2")
    assert(graphOnly(shuffle = true).rank(p, 10) == g.rank(p, 10))
  }

  // ------------------------------------------------------------------ fusion

  test("RRF on a hand-computed fixture") {
    // k = 60. graph [A, B, C], vector [B, D, A]
    //   A = 1/61 + 1/63, B = 1/62 + 1/61, C = 1/63, D = 1/62
    val fused = RankFusion.rrf(
      Vector("graph" -> Vector("A", "B", "C"), "vector" -> Vector("B", "D", "A")),
      60,
      50,
      10
    )
    assert(fused.map(_.key) == Vector("B", "A", "D", "C"))
    def near(a: Double, b: Double) = assert(math.abs(a - b) < 1e-12, s"$a vs $b")
    near(fused(0).score, 1.0 / 62 + 1.0 / 61)
    near(fused(1).score, 1.0 / 61 + 1.0 / 63)
    near(fused(2).score, 1.0 / 62)
    near(fused(3).score, 1.0 / 63)
    assert(fused(0).ranks == Map("graph" -> 2, "vector" -> 1))
    assert(fused(3).ranks == Map("graph" -> 3))
  }

  test("RRF: ties go to the smaller key, the depth cuts each list, the limit cuts the result") {
    val tie = RankFusion.rrf(Vector("g" -> Vector("Y"), "v" -> Vector("X")), 60, 50, 10)
    assert(tie.map(_.key) == Vector("X", "Y") && tie(0).score == tie(1).score)
    // depth 1 keeps only each list's first item
    val cut = RankFusion.rrf(Vector("g" -> Vector("A", "B"), "v" -> Vector("C", "D")), 60, 1, 10)
    assert(cut.map(_.key) == Vector("A", "C"))
    assert(RankFusion.rrf(Vector("g" -> Vector("A", "B", "C")), 60, 50, 2).map(_.key) == Vector(
      "A",
      "B"
    ))
    // a repeated key inside one list counts once, at its first position
    assert(RankFusion.rrf(Vector("g" -> Vector("A", "A", "B")), 60, 50, 10).map(_.key) == Vector(
      "A",
      "B"
    ))
  }

  test("RRF is deterministic and an empty side leaves the other list's order") {
    val l = Vector("g" -> Vector("A", "B"), "v" -> Vector.empty[String])
    assert(RankFusion.rrf(l, 60, 50, 10) == RankFusion.rrf(l, 60, 50, 10))
    assert(RankFusion.rrf(l, 60, 50, 10).map(_.key) == Vector("A", "B"))
  }

  // ------------------------------------------------------------------ settings and key index

  test("the packaged settings are valid and name the fusion method, version and constants") {
    val s = settings
    assert(s.configVersion == "offline-retrieval-config-v1")
    assert(s.fusion.method == "rrf" && s.fusion.version == "rrf-v1")
    assert(s.fusion.rrfK == 60 && s.fusion.listDepth == 50)
    assert(s.requestsPerMinute == 55)
    assert(s.limits.maxK <= s.fusion.listDepth && s.fusion.listDepth <= s.limits.maxVectorTopK)
  }

  test(
    "settings are strict: unknown keys, out-of-range values and a limiter above 55 are refused"
  ) {
    val base = ujson.read(scala.io.Source.fromResource(OfflineSettings.Resource).mkString)
    def mutate(f: ujson.Value => Unit): Either[Vector[String], OfflineSettings] =
      val copy = ujson.read(ujson.write(base))
      f(copy)
      OfflineSettings.parse(ujson.write(copy))
    assert(mutate(_ => ()).isRight)
    assert(mutate(o => o("extra") = 1).isLeft)
    assert(mutate(o => o("limiter")("requestsPerMinute") = 56).isLeft)
    assert(mutate(o => o("limiter")("requestsPerMinute") = 0).isLeft)
    assert(mutate(o => o("fusion")("rrfK") = 0).isLeft)
    assert(mutate(o => o("fusion")("method") = "weighted").isLeft)
    assert(mutate(o => o("fusion")("listDepth") = 500).isLeft) // above maxVectorTopK
    assert(mutate(o => o("limits")("graphSearchDepth") = 3).isLeft)
    assert(mutate(o => o("retry")("baseDelayMs") = 99999).isLeft)
    assert(OfflineSettings.parse("not json").isLeft)
  }

  test("key index: one key per (index, entity, window); duplicates are refused") {
    assert(keyIndex.key(P, "r1", Some(W)).contains(key(1)))
    assert(keyIndex.key(P, "r1", None).isEmpty)
    assert(keyIndex.windows == Vector(W1, W))
    val dup =
      KeyIndex.of(Vector(KeyEntry(P, "r1", Some(W), "k1"), KeyEntry(P, "r1", Some(W), "k2")))
    assert(dup.isLeft)
    assert(KeyIndex.of(Vector(
      KeyEntry(P, "r1", Some(W), "k"),
      KeyEntry(P, "r2", Some(W), "k")
    )).isLeft)
    val lines = Iterator(
      """{"document_type":"researcher-profile","entity_id":"r1","index_type":"researcher-profile-v1","key":"k1","text_hash":"h","window_key":"2015-2023"}""",
      """{"document_type":"topic","entity_id":"T1","index_type":"topic-institution-summary-v1","key":"k2","text_hash":"h","window_key":null}"""
    )
    val parsed = KeyIndex.fromLines(lines).fold(m => fail(m), identity)
    assert(parsed.key(P, "r1", Some(W)).contains("k1") && parsed.size == 2)
    assert(KeyIndex.fromLines(Iterator("{broken")).isLeft)
  }
