package scholarchain.storage.neptune.read

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.ids.{CanonicalOrder, ResearcherId}
import scholarchain.core.model.YearWindow
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.NeptuneFixtures
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ReadFixtures.*

/** The closed template set: query text is a constant, values travel only as parameters, and every
  * invalid request is refused with zero executor calls.
  */
class GraphQuerySpec extends AnyFunSuite:

  private val Win = NeptuneFixtures.Window

  private def printable(s: String): Boolean = s.forall(c => c >= 0x20 && c <= 0x7e)

  private val Placeholder = "\\$[A-Za-z_][A-Za-z0-9_]*".r

  /** Strings that would be dangerous if they ever reached query text. */
  private val Payloads = Vector(
    "x' OR 1=1",
    "}) MATCH (n) DETACH DELETE n //",
    "`backtick` $limit $window",
    "a\" RETURN 1 //",
    "R1}) DELETE (x",
    "\\u0027; MATCH (n) SET n.x = 1",
    "{`~id`: 'x'}"
  )

  // ------------------------------------------------------------------ the templates

  test(
    "there are exactly sixteen templates: the scope read, the run read, four queries, the page query, the name " +
      "lookup and eight rank templates; ids unique"
  ) {
    assert(GraphTemplate.All.size == 16)
    assert(GraphTemplate.All.map(_.id).distinct.size == 16)
    assert(GraphTemplate.Ranking.size == 8)
    assert(GraphTemplate.All.take(2) == Vector(
      GraphTemplate.RecordedScope,
      GraphTemplate.CurrentRun
    ))
    assert(GraphTemplate.RecordedScope.parameterNames.isEmpty)
    assert(GraphTemplate.CurrentRun.parameterNames.isEmpty)
  }

  test("n2: the run read is current-run-v2 (four fields), the old v1 id is gone") {
    assert(GraphTemplate.CurrentRun.id == "current-run-v2")
    assert(!GraphTemplate.All.exists(_.id == "current-run-v1"))
    Vector("runId", "windowsJson", "generation", "loadToken").foreach(f =>
      assert(GraphTemplate.CurrentRun.text.contains(s"AS $f"), f)
    )
  }

  test("every data template filters on the current run by a parameter, never a literal") {
    val data = GraphTemplate.All.drop(2)
    assert(data.size == 14)
    data.foreach { t =>
      assert(t.parameterNames.contains("runId"), t.id)
      assert(t.text.contains("prov_runId = $runId"), t.id)
    }
    // Researcher nodes and COAUTHORED_WITH edges are what is filtered: every node and edge variable
    assert(GraphQueryText.ResearcherById.contains("r.prov_runId = $runId"))
    Vector("r.prov_runId", "c.prov_runId", "e.prov_runId").foreach(f =>
      assert(GraphQueryText.CoauthorsInWindow.contains(s"$f = $$runId"), f)
    )
    Vector("a.prov_runId", "b.prov_runId", "e.prov_runId").foreach(f =>
      assert(GraphQueryText.CoauthorEdgeBetween.contains(s"$f = $$runId"), f)
    )
    assert(GraphQueryText.CoauthorNeighbourhood.contains("x.prov_runId = $runId"))
    assert(
      GraphQueryText.CoauthorNeighbourhood.contains("y IN nodes(p) WHERE y.prov_runId = $runId")
    )
  }

  test("each template's declared parameters are exactly its $placeholders") {
    GraphTemplate.All.foreach { t =>
      val found = Placeholder.findAllIn(t.text).map(_.drop(1)).toSet
      assert(found == t.parameterNames, s"${t.id}: $found vs ${t.parameterNames}")
      assert(t.parameterNames.size <= GraphQueryLimits.MaxParameters)
    }
  }

  test(
    "a template holds no string literal, no backtick and no semicolon: values are placeholders"
  ) {
    GraphTemplate.All.foreach { t =>
      assert(!t.text.exists(c => "'\"`;{}".contains(c)), t.id)
      assert(t.text.forall(c => c >= 0x20 && c <= 0x7e), t.id)
      assert(t.text.length <= 2048, t.id)
    }
  }

  test("a template is read-only: it starts with MATCH and holds no write or procedure keyword") {
    val writers =
      "(?i).*\\b(create|merge|delete|detach|set|remove|call|load|drop|foreach|unwind)\\b.*"
    GraphTemplate.All.foreach { t =>
      assert(t.text.startsWith("MATCH "), t.id)
      assert(!t.text.matches(writers), t.id)
    }
  }

  test("every template is bounded: a LIMIT, and the neighbourhood depth literal is the code cap") {
    GraphTemplate.All.foreach(t => assert(t.text.contains(" LIMIT "), t.id))
    assert(GraphQueryText.CoauthorNeighbourhood.contains(s"*1..${GraphQueryLimits.MaxDepth}]"))
    assert(GraphQueryText.CoauthorsInWindow.endsWith("LIMIT $limit"))
    assert(GraphQueryText.CoauthorNeighbourhood.endsWith("LIMIT $limit"))
    assert(GraphQueryText.ResearcherById.endsWith("LIMIT 1"))
    assert(GraphQueryText.CoauthorEdgeBetween.endsWith("LIMIT 1"))
  }

  test("the text of a rendered query is the template constant, whatever the request holds") {
    val a = ResearcherId.unlinked(IdentityPolicy, M11).toOption.get
    val rendered = Vector(
      render(ResearcherLookup(a)),
      render(CoauthorsQuery(a, Win)),
      render(CoauthorEdgeQuery(a, R2, Win)),
      render(NeighbourhoodQuery(a, Win))
    ).map(_.fold(e => fail(e.message), identity))
    rendered.foreach { r =>
      assert(r.text eq r.template.text)
      assert(r.parameters.keySet == r.template.parameterNames)
      // no parameter value occurs in the text
      r.parameters.values.foreach {
        case QueryParam.Text(v) => assert(!r.text.contains(v), v)
        case QueryParam.Whole(_) => ()
      }
    }
  }

  test("hostile values bound to every parameter of every template stay out of the text") {
    // a rank template is bound only through its window text (see NameAndRankTemplatesSpec)
    GraphTemplate.All.filterNot(_.windowed).foreach { t =>
      Payloads.foreach { p =>
        val params = t.parameterNames.map(n => n -> (QueryParam.Text(p): QueryParam)).toMap
        val r = GraphQueries.bind(t, params, 1000L, 1).fold(e => fail(e.message), identity)
        assert(r.text == t.text, s"${t.id} changed for $p")
        assert(r.text eq t.text)
        r.parameters.values.foreach(v => assert(v == QueryParam.Text(p)))
        // the JSON the adapter sends carries the payload as data only
        val json = ujson.read(r.parametersJson).obj
        assert(json.keySet == t.parameterNames)
        assert(json.values.forall(_.str == p))
      }
    }
  }

  test("the parameter map is checked: names, count, size and control characters") {
    val t = GraphTemplate.CoauthorsInWindow
    val ok = Map[String, QueryParam](
      "researcherId" -> QueryParam.Text("a"),
      "window" -> QueryParam.Text("2010-2014"),
      "limit" -> QueryParam.Whole(5),
      "runId" -> QueryParam.Text("run:v1:x")
    )
    assert(GraphQueries.bind(t, ok, 1000L, 5).isRight)
    // missing and extra parameters
    assert(GraphQueries.bind(t, ok - "limit", 1000L, 5).isLeft)
    assert(GraphQueries.bind(t, ok + ("extra" -> QueryParam.Text("x")), 1000L, 5).isLeft)
    assert(GraphQueries.bind(t, ok.map((k, v) => (k + "X") -> v), 1000L, 5).isLeft)
    // too large a text
    val big =
      ok.updated("researcherId", QueryParam.Text("a" * (GraphQueryLimits.MaxParameterChars + 1)))
    assert(GraphQueries.bind(t, big, 1000L, 5).left.exists(_.isInstanceOf[StorageError.TooLarge]))
    assert(
      GraphQueries.bind(t, ok.updated("researcherId", QueryParam.Text("a" * 256)), 1000L, 5).isRight
    )
    // control characters
    Vector("a\nb", "a\u0000b", "a\tb", "a\rb", "a\u007fb").foreach { v =>
      val r = GraphQueries.bind(t, ok.updated("researcherId", QueryParam.Text(v)), 1000L, 5)
      assert(r.left.exists(_.isInstanceOf[StorageError.InvalidArgument]), v)
      assert(r.left.exists(e => printable(e.message)))
    }
  }

  // ------------------------------------------------------------------ validation: zero executor calls

  private lazy val sharedTarget = loaded()._2

  private def refused(f: ExecutorGraphReadPort => Either[StorageError, Any]): StorageError =
    val exec = executorOver(sharedTarget)
    val port = openPort(exec)
    val result = f(port)
    assert(
      exec.callCount == 2,
      "after the scope read and the run read at open, the executor must not be called for an invalid request"
    )
    result match
      case Left(e) =>
        assert(printable(e.message), s"message is not printable ASCII: ${e.message}")
        e
      case Right(v) => fail(s"expected a refusal, got $v")

  private val BadIds = Vector(
    "",
    " ",
    "R1",
    "x' OR 1=1",
    "}) MATCH (n) DETACH DELETE n //",
    "scr:v2:zz",
    "scr:v2:" + ("0" * 64) + "\n",
    "scr:v1:" + ("0" * 64),
    "orcid:0000-0002-1825-0097",
    "line1\nline2",
    "back`tick",
    "a" * 5000,
    "scr:v2:\u202E\u0000\ud800"
  )

  test("a malformed researcher ID is refused by every query, with zero executor calls") {
    BadIds.foreach { bad =>
      refused(_.researcher(ResearcherLookup(bad)))
      refused(_.coauthors(CoauthorsQuery(bad, Win)))
      refused(_.coauthorEdge(CoauthorEdgeQuery(bad, R2, Win)))
      refused(_.coauthorEdge(CoauthorEdgeQuery(R1, bad, Win)))
      refused(_.neighbourhood(NeighbourhoodQuery(bad, Win)))
    }
    refused(_.researcher(ResearcherLookup(null)))
    refused(_.coauthors(CoauthorsQuery(null, Win)))
  }

  test("a malformed window is refused, with zero executor calls") {
    val badWindows = Vector(
      YearWindow(2014, 2010),
      YearWindow(99, 2010),
      YearWindow(2010, 20150),
      YearWindow(-1, 5),
      YearWindow(0, 0),
      null
    )
    badWindows.foreach { w =>
      refused(_.coauthors(CoauthorsQuery(R1, w)))
      refused(_.coauthorEdge(CoauthorEdgeQuery(R1, R2, w)))
      refused(_.neighbourhood(NeighbourhoodQuery(R1, w)))
      if w != null then refused(_.researcher(ResearcherLookup(R1, Some(w))))
    }
  }

  test("a coauthor edge needs two different researchers") {
    refused(_.coauthorEdge(CoauthorEdgeQuery(R1, R1, Win)))
  }

  test("limit, depth and timeout caps are enforced, never clamped") {
    import GraphQueryLimits.*
    assert(refused(_.coauthors(CoauthorsQuery(
      R1,
      Win,
      limit = 0
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(refused(_.coauthors(CoauthorsQuery(
      R1,
      Win,
      limit = -3
    ))).isInstanceOf[StorageError.InvalidArgument])
    assert(
      refused(_.coauthors(CoauthorsQuery(R1, Win, limit = MaxResults + 1)))
        .isInstanceOf[StorageError.TooLarge]
    )
    refused(_.coauthors(CoauthorsQuery(R1, Win, limit = Int.MaxValue)))
    refused(_.neighbourhood(NeighbourhoodQuery(R1, Win, limit = MaxResults + 1)))
    refused(_.neighbourhood(NeighbourhoodQuery(R1, Win, maxDepth = 0)))
    assert(
      refused(_.neighbourhood(NeighbourhoodQuery(R1, Win, maxDepth = MaxDepth + 1)))
        .isInstanceOf[StorageError.TooLarge]
    )
    refused(_.researcher(ResearcherLookup(R1, timeoutMillis = MinTimeoutMillis - 1)))
    refused(_.researcher(ResearcherLookup(R1, timeoutMillis = 0L)))
    refused(_.researcher(ResearcherLookup(R1, timeoutMillis = MaxTimeoutMillis + 1)))
    refused(_.coauthorEdge(CoauthorEdgeQuery(R1, R2, Win, timeoutMillis = Long.MaxValue)))
    // the caps themselves are accepted
    assert(render(CoauthorsQuery(R1, Win, limit = MaxResults)).isRight)
    assert(render(NeighbourhoodQuery(R1, Win, maxDepth = MaxDepth)).isRight)
    assert(render(ResearcherLookup(R1, timeoutMillis = MaxTimeoutMillis)).isRight)
    assert(render(ResearcherLookup(R1, timeoutMillis = MinTimeoutMillis)).isRight)
  }

  test("the budget travels with the rendered query: timeout, row bound and the limit parameter") {
    val c =
      render(CoauthorsQuery(R1, Win, limit = 7, timeoutMillis = 1234L)).toOption.get
    assert(c.timeoutMillis == 1234L && c.maxRows == 7)
    assert(c.parameters("limit") == QueryParam.Whole(7))
    val e = render(CoauthorEdgeQuery(R1, R2, Win)).toOption.get
    assert(e.maxRows == 1)
    val r = render(ResearcherLookup(R1)).toOption.get
    assert(r.maxRows == 1 && r.timeoutMillis == GraphQueryLimits.DefaultTimeoutMillis)
  }

  test("the edge query uses the stored direction: the canonically smaller ID first") {
    val (lo, hi) = CanonicalOrder.pair(R1, R2).toOption.get
    val forward = render(CoauthorEdgeQuery(R1, R2, Win)).toOption.get
    val backward = render(CoauthorEdgeQuery(R2, R1, Win)).toOption.get
    assert(forward.parameters == backward.parameters)
    assert(forward.parameters("researcherA") == QueryParam.Text(lo))
    assert(forward.parameters("researcherB") == QueryParam.Text(hi))
  }

  test("the window travels as its digits-only key") {
    val r = render(CoauthorsQuery(R1, Win)).toOption.get
    assert(r.parameters("window") == QueryParam.Text("2010-2014"))
  }

  test("a refusal message never carries raw control or non-ASCII text") {
    BadIds.foreach { bad =>
      val e = render(ResearcherLookup(bad)).left.getOrElse(fail("expected a refusal"))
      assert(printable(e.message), e.message)
      assert(e.message.length < 400)
    }
  }
