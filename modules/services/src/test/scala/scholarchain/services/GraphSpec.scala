package scholarchain.services

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.StorageError

/** The graph exploration API over fakes. */
class GraphSpec extends AnyFunSuite with SpecSupport:
  import TestKit.*
  import Calls.*

  private val hub = rid(HubId)
  private def neighbors(rig: Rig, query: String, id: String = hub, auth: String = QueryKey) =
    get(rig, s"/v1/graph/nodes/$id/neighbors?$query", auth)

  private def ids(page: ujson.Value): Vector[String] =
    page("neighbors").arr.map(_("nodeId").str).toVector

  test("a node shows identity facts and every metric of its served windows, separately") {
    withRig(new Rig()) { rig =>
      val r = get(rig, s"/v1/graph/nodes/${rid(1)}")
      assert(r.status == 200, r.body)
      val j = r.json
      assert(j("nodeId").str == rid(1) && j("displayName").str == "Alda Quorvane")
      assert(j("identity")("status").str == "LINKED")
      assert(j("runId").str == RunId)
      val ms = j("metrics").arr.toVector
      assert(ms.map(_("window").str) == Vector("2015-2019", "2020-2024"))
      val m = ms.head
      // P, C, W, components, communities, bridge and k-core stay fields of their own
      assert(m("publicationCount").num == 5 && m("distinctCoauthorCount").num == 3)
      Vector(
        "weightedDegree",
        "componentId",
        "communityId",
        "bridgeScore",
        "coreness",
        "totalCoauthorOccurrences",
        "maximumCoauthorsOnOnePaper"
      ).foreach(k => assert(m.obj.contains(k), k))
      assert(!m.obj.contains("score"), "no combined score")
      assert(j("links")("neighbors").str == s"/v1/graph/nodes/${rid(1)}/neighbors")

      val one = get(rig, s"/v1/graph/nodes/${rid(1)}?window=2020-2024").json
      assert(one("metrics").arr.map(_("window").str).toVector == Vector("2020-2024"))
    }
  }

  test("node errors: unknown 404, malformed 400, unserved window 422, bad window 400, extra 400") {
    withRig(new Rig()) { rig =>
      assertTypedError(get(rig, s"/v1/graph/nodes/${rid(99)}"), 404, "NOT_FOUND")
      val calls = rig.faultyGraph.totalCalls
      assertTypedError(get(rig, "/v1/graph/nodes/not-a-node"), 400, "VALIDATION_FAILED")
      assertTypedError(
        get(rig, s"/v1/graph/nodes/${rid(1)}?window=2000-2004"),
        422,
        "WINDOW_NOT_SERVED"
      )
      assertTypedError(
        get(rig, s"/v1/graph/nodes/${rid(1)}?window=2019-2015"),
        400,
        "VALIDATION_FAILED"
      )
      assertTypedError(get(rig, s"/v1/graph/nodes/${rid(1)}?window=x"), 400, "VALIDATION_FAILED")
      assertTypedError(get(rig, s"/v1/graph/nodes/${rid(1)}?depth=2"), 400, "VALIDATION_FAILED")
      assert(rig.faultyGraph.totalCalls == calls, "invalid input never reaches the port")
      assertTypedError(get(rig, s"/v1/graph/nodes/${rid(1)}", auth = OtherKey), 403, "FORBIDDEN")
      assertTypedError(
        Http.send(rig.base, "GET", s"/v1/graph/nodes/${rid(1)}"),
        401,
        "UNAUTHORIZED"
      )
    }
  }

  test("the neighbour pages chain: ascending, complete, no repeat, next only while more remain") {
    withRig(new Rig()) { rig =>
      val p1 = neighbors(rig, "window=2015-2019&limit=3")
      assert(p1.status == 200, p1.body)
      val j1 = p1.json
      assert(
        j1("depth").num == 1 && j1("limit").num == 3 && j1("edgeType").str == "COAUTHORED_WITH"
      )
      assert(j1("nodeId").str == hub && j1("window").str == "2015-2019" && j1("runId").str == RunId)
      assert(ids(j1).size == 3 && j1.obj.contains("next"))

      val j2 = neighbors(rig, s"window=2015-2019&limit=3&cursor=${j1("next").str}").json
      assert(ids(j2).size == 3 && j2.obj.contains("next"))
      val j3 = neighbors(rig, s"window=2015-2019&limit=3&cursor=${j2("next").str}").json
      assert(ids(j3).size == 1)
      assert(!j3.obj.contains("next"), "no next on the last page")

      val all = ids(j1) ++ ids(j2) ++ ids(j3)
      assert(all == PagerIds.map(rid), "every coauthor once, in ascending ID order")
      assert(all == all.sorted)
      val edge = j1("neighbors")(0)("edge")
      assert(edge("type").str == "COAUTHORED_WITH" && edge("window").str == "2015-2019")
      assert(edge("jointPublicationCount").num >= 1 && edge("policyVersion").str.nonEmpty)
      assert(edge("evidence")("table").str.nonEmpty && edge("evidence")("key").str.nonEmpty)
      assert(j1("neighbors")(0)("displayName").str.startsWith("Pager"))
    }
  }

  test(
    "limit defaults to the configured page, is capped at the configured maximum and is validated"
  ) {
    val env = Map(
      "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_DEFAULT" -> "2",
      "SCHOLARCHAIN_SERVICES_GRAPH_PAGE_MAX" -> "4"
    )
    withRig(new Rig(env)) { rig =>
      val none = neighbors(rig, "window=2015-2019").json
      assert(none("limit").num == 2 && ids(none).size == 2 && none.obj.contains("next"))
      val capped = neighbors(rig, "window=2015-2019&limit=100").json
      assert(capped("limit").num == 4 && ids(capped).size == 4)
      val exact = neighbors(rig, "window=2015-2019&limit=4").json
      assert(exact("limit").num == 4)
      Vector("0", "-1", "abc", "1.5", "", "99999999999").foreach { bad =>
        assertTypedError(neighbors(rig, s"window=2015-2019&limit=$bad"), 400, "VALIDATION_FAILED")
      }
    }
  }

  test(
    "the default limit and the maximum come from services.graph_page_default and graph_page_max"
  ) {
    withRig(new Rig()) { rig =>
      val j = neighbors(rig, "window=2015-2019").json
      val s = rig.config.services
      assert(j("limit").num == s.graphPageDefault && s.graphPageDefault == 25)
      assert(neighbors(rig, "window=2015-2019&limit=1000").json("limit").num == s.graphPageMax)
    }
  }

  test("a tampered, foreign or invented cursor is 400 and never skips or repeats rows") {
    withRig(new Rig()) { rig =>
      val next = neighbors(rig, "window=2015-2019&limit=3").json("next").str
      val flipped = next.updated(next.length - 1, if next.last == 'a' then 'b' else 'a')
      val middle = next.updated(next.length / 2, if next(next.length / 2) == 'A' then 'B' else 'A')
      Vector(flipped, middle, "garbage", next.take(10), next + "x", "cc1.e30.00").foreach { c =>
        val r = neighbors(rig, s"window=2015-2019&limit=3&cursor=$c")
        assertTypedError(r, 400, "VALIDATION_FAILED")
        assert(!r.body.contains(c) || c.length < 4, "the cursor is not echoed")
      }
      // a cursor of another window, another node, and an over-long value
      assertTypedError(
        neighbors(rig, s"window=2020-2024&limit=3&cursor=$next"),
        400,
        "VALIDATION_FAILED"
      )
      assertTypedError(
        neighbors(rig, s"window=2015-2019&limit=3&cursor=$next", id = rid(1)),
        400,
        "VALIDATION_FAILED"
      )
      assertTypedError(
        neighbors(rig, s"window=2015-2019&cursor=${"a" * 1025}"),
        400,
        "VALIDATION_FAILED"
      )
      assertTypedError(neighbors(rig, "window=2015-2019&cursor="), 400, "VALIDATION_FAILED")
      // the real cursor still works afterwards
      assert(neighbors(rig, s"window=2015-2019&limit=3&cursor=$next").status == 200)
    }
  }

  test("the cursor is passed to the port exactly as the client sent it") {
    withRig(new Rig()) { rig =>
      val next = neighbors(rig, "window=2015-2019&limit=2").json("next").str
      val before = rig.faultyGraph.calls("coauthorsPage")
      assert(neighbors(rig, s"window=2015-2019&limit=2&cursor=$next").status == 200)
      assert(rig.faultyGraph.calls("coauthorsPage") == before + 1)
      assert(next.startsWith("cc1."), "the opaque value is storage's, unchanged by the route")
    }
  }

  test(
    "edge types are a closed set, depth is fixed, window is required, and unknown input is 400"
  ) {
    withRig(new Rig()) { rig =>
      assert(neighbors(rig, "window=2015-2019&edgeType=COAUTHORED_WITH").status == 200)
      val calls = rig.faultyGraph.totalCalls
      Vector(
        "window=2015-2019&edgeType=CITES",
        "window=2015-2019&edgeType=coauthored_with",
        "window=2015-2019&edgeType=",
        "window=2015-2019&depth=2",
        "window=2015-2019&limit=2&limit=3",
        "limit=3",
        "window=2015-2019&cypher=MATCH"
      ).foreach(q => assertTypedError(neighbors(rig, q), 400, "VALIDATION_FAILED"))
      assertTypedError(neighbors(rig, "window=2015-2019", id = "x"), 400, "VALIDATION_FAILED")
      assertTypedError(neighbors(rig, "window=2000-2004"), 422, "WINDOW_NOT_SERVED")
      assert(rig.faultyGraph.totalCalls == calls, "no invalid request reaches the graph")
      assert(neighbors(rig, "window=2015-2019", id = rid(99)).json("neighbors").arr.isEmpty)
      assertTypedError(neighbors(rig, "window=2015-2019", auth = OtherKey), 403, "FORBIDDEN")
    }
  }

  test("a node with no coauthors in the window is an empty page") {
    withRig(new Rig()) { rig =>
      val j = neighbors(rig, "window=2020-2024", id = rid(1)).json
      assert(j("neighbors").arr.isEmpty && !j.obj.contains("next"))
    }
  }

  test("a down graph is 503 and a hanging graph times out, on both graph routes") {
    withRig(new Rig()) { rig =>
      rig.faultyGraph.failAll = true
      Vector(s"/v1/graph/nodes/$hub", s"/v1/graph/nodes/$hub/neighbors?window=2015-2019").foreach {
        p =>
          val r = get(rig, p)
          assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
          assert(r.header("retry-after").nonEmpty)
          assert(!r.body.contains("secret-downstream-detail"))
      }
    }
    withRig(new Rig()) { rig =>
      rig.faultyGraph.failWith = Some(StorageError.IntegrityFailure("graph row mismatch: hidden"))
      val broken = get(rig, s"/v1/graph/nodes/$hub")
      assertTypedError(broken, 500, "INTEGRITY_FAILURE")
      assert(!broken.body.contains("hidden"))
    }
    val env = ShortTimeouts
    withRig(new Rig(env)) { rig =>
      val hang = new CountDownLatch(1)
      rig.faultyGraph.hang = Some(hang)
      try
        Vector(s"/v1/graph/nodes/$hub", s"/v1/graph/nodes/$hub/neighbors?window=2015-2019").foreach(
          p =>
            assertTypedError(get(rig, p), 503, "DOWNSTREAM_UNAVAILABLE")
        )
      finally hang.countDown()
    }
  }

  test("a graph that was never opened is 503 on the graph routes") {
    withRig(new Rig(graphOpens = false)) { rig =>
      assertTypedError(get(rig, s"/v1/graph/nodes/$hub"), 503, "DOWNSTREAM_UNAVAILABLE")
    }
  }

  test("the query timeout handed to the graph is the call timeout, inside storage's range") {
    val b = scholarchain.services.graph.GraphApiBounds(25, 100, 30000L)
    assert(b.queryTimeoutMs == 30000L)
    assert(scholarchain.services.graph.GraphApiBounds(25, 100, 50L).queryTimeoutMs == 100L)
    assert(scholarchain.services.graph.GraphApiBounds(25, 100, 99999L).queryTimeoutMs == 30000L)
  }
