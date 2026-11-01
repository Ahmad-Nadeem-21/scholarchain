package scholarchain.storage.neptune.read

import scala.collection.immutable.SortedMap

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{CollaborationMetric, YearWindow}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.{GraphColumnContract, NeptuneFixtures, RunPointer}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ReadFixtures.*

/** The two Phase 9 templates as text and as bound queries: `mentions-by-normalized-name-v1` and the
  * eight `rank-by-metric-v1` templates. Constant text, values only as parameters, the closed map of
  * rank texts, validation with zero executor calls.
  */
class NameAndRankTemplatesSpec extends AnyFunSuite:

  private val Win = NeptuneFixtures.Window
  private val Name = "pell ruskin"

  private def printable(s: String): Boolean = s.forall(c => c >= 0x20 && c <= 0x7e)

  private def ok[A](e: Either[StorageError, A]): A = e.fold(x => fail(x.message), identity)

  private val Placeholder = "\\$[A-Za-z_][A-Za-z0-9_]*".r

  /** Strings that would be dangerous if they ever reached query text. Each is a valid
    * already-normalized name (printable, trimmed, no control character), so each reaches the
    * binding step.
    */
  private val Payloads = Vector(
    "x' OR 1=1 //",
    "$runId",
    "}) MATCH (n) DETACH DELETE n //",
    "`backtick` $fetchLimit $normalizedName",
    "a\" RETURN 1 //",
    "{`~id`: 'x'}",
    "pell ruskin\\u0027; MATCH (n) SET n.x = 1"
  )

  private def rankOf(t: GraphTemplate): RankSpec = t.rank.getOrElse(fail(s"${t.id} is not ranking"))

  // ------------------------------------------------------------------ the name template

  test("the name template: id, parameters, run pinning on the relationship and the researcher") {
    val t = GraphTemplate.MentionsByNormalizedName
    assert(t.id == "mentions-by-normalized-name-v1" && !t.windowed)
    assert(t.parameterNames == Set("normalizedName", "fetchLimit", "runId"))
    Vector("t.prov_runId = $runId", "r.prov_runId = $runId", "a.prov_runId = $runId").foreach(c =>
      assert(t.text.contains(c), c)
    )
    assert(t.text.contains("m.normalizedName = $normalizedName"))
    assert(t.text.contains("(m:AuthorMention)-[t:RESOLVES_TO]->(r:Researcher)"))
    assert(t.text.contains("(r)-[a:AFFILIATED_WITH]->(i:Institution)"))
    assert(t.text.endsWith("ORDER BY nameMentionCount DESC, researcherId ASC LIMIT $fetchLimit"))
  }

  test("the name template filters on nothing but the name and the run: no status is dropped") {
    val equalities =
      "\\b[a-z]\\.[A-Za-z_]+ = \\$[A-Za-z]+".r.findAllIn(GraphQueryText.MentionsByNormalizedName)
    assert(
      equalities.toSet == Set(
        "m.normalizedName = $normalizedName",
        "t.prov_runId = $runId",
        "r.prov_runId = $runId",
        "a.prov_runId = $runId"
      )
    )
    val text = GraphQueryText.MentionsByNormalizedName
    Vector("<>", " NOT ", " OR ", " IN ", "confidence >", "confidence <").foreach(c =>
      assert(!text.contains(c), c)
    )
    // every resolution fact is returned, not tested
    Vector(
      "t.resolutionStatus",
      "t.matchOutcome",
      "t.policyVersion",
      "min(t.confidence)",
      "max(t.confidence)",
      "r.identityStatus",
      "r.identityPolicyVersion"
    ).foreach(c => assert(text.contains(c), c))
  }

  test("a name request is bound as a parameter only; the limit travels with one extra row") {
    val r = ok(render(MentionsByNormalizedNameQuery(Name, limit = 7, timeoutMillis = 1234L)))
    assert(r.template == GraphTemplate.MentionsByNormalizedName)
    assert(r.text eq GraphTemplate.MentionsByNormalizedName.text)
    assert(r.windowKey.isEmpty)
    assert(
      r.parameters == SortedMap[String, QueryParam](
        "fetchLimit" -> QueryParam.Whole(8),
        "normalizedName" -> QueryParam.Text(Name),
        "runId" -> QueryParam.Text(LoadedPointer.runId)
      )
    )
    assert(r.maxRows == 8 && r.timeoutMillis == 1234L)
    assert(!r.text.contains(Name))
  }

  test("injection: hostile names travel only as the parameter value; the text never changes") {
    Payloads.foreach { p =>
      val r = ok(render(MentionsByNormalizedNameQuery(p)))
      assert(r.text eq GraphTemplate.MentionsByNormalizedName.text, p)
      assert(r.text == GraphQueryText.MentionsByNormalizedName, p)
      assert(p.contains("$") || !r.text.contains(p), p)
      assert(r.parameters("normalizedName") == QueryParam.Text(p))
      val json = ujson.read(r.parametersJson).obj
      assert(json("normalizedName").str == p && json.keySet == r.template.parameterNames, p)
    }
  }

  // ------------------------------------------------------------------ name validation: zero calls

  private lazy val sharedTarget = loaded()._2

  private def refused(f: ExecutorGraphReadPort => Either[StorageError, Any]): StorageError =
    val exec = executorOver(sharedTarget)
    val port = openPort(exec)
    val result = f(port)
    assert(exec.callCount == 2, "no query is sent for an invalid request")
    result match
      case Left(e) =>
        assert(printable(e.message), s"message is not printable ASCII: ${e.message}")
        assert(e.message.length < 400)
        e
      case Right(v) => fail(s"expected a refusal, got $v")

  private def char(code: Int): String = String.valueOf(code.toChar)

  test("a name that is not a bounded, trimmed, control-free string is refused before any query") {
    val bad = Vector(
      null,
      "",
      " ",
      "   ",
      " pell ruskin",
      "pell ruskin ",
      "pell\nruskin",
      "pell\rruskin",
      "pell\truskin",
      "pell" + char(0) + "ruskin",
      "pell" + char(0x7f) + "ruskin",
      "pell" + char(0x85) + "ruskin",
      "pell" + char(0x2028) + "ruskin",
      "pell" + char(0x2029) + "ruskin",
      "pell" + char(0xd800) + "ruskin",
      "pell" + char(0xdc00) + "ruskin",
      "pell ruskin" + char(0xd83d)
    )
    bad.foreach { n =>
      assert(
        refused(_.candidatesByNormalizedName(MentionsByNormalizedNameQuery(n)))
          .isInstanceOf[StorageError.InvalidArgument],
        String.valueOf(n)
      )
    }
    val tooLong = "a" * (GraphQueryLimits.MaxNormalizedNameChars + 1)
    assert(
      refused(_.candidatesByNormalizedName(MentionsByNormalizedNameQuery(tooLong)))
        .isInstanceOf[StorageError.TooLarge]
    )
    refused(_.candidatesByNormalizedName(MentionsByNormalizedNameQuery("a" * 100000)))
  }

  test("valid names are accepted: the cap itself, non-ASCII letters, a surrogate pair, quotes") {
    val good = Vector(
      "a" * GraphQueryLimits.MaxNormalizedNameChars,
      Name,
      "m" + char(0xfc) + "ller",
      "a" + new String(Character.toChars(0x1f600)),
      "o'brien",
      "x"
    )
    good.foreach(n => assert(render(MentionsByNormalizedNameQuery(n)).isRight, n))
  }

  test("the limit and timeout caps of the name request are enforced, never clamped") {
    import GraphQueryLimits.*
    assert(
      refused(_.candidatesByNormalizedName(MentionsByNormalizedNameQuery(Name, limit = 0)))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      refused(_.candidatesByNormalizedName(
        MentionsByNormalizedNameQuery(Name, limit = MaxResults + 1)
      )).isInstanceOf[StorageError.TooLarge]
    )
    refused(_.candidatesByNormalizedName(MentionsByNormalizedNameQuery(Name, limit = -1)))
    refused(_.candidatesByNormalizedName(
      MentionsByNormalizedNameQuery(Name, timeoutMillis = MinTimeoutMillis - 1)
    ))
    refused(_.candidatesByNormalizedName(
      MentionsByNormalizedNameQuery(Name, timeoutMillis = MaxTimeoutMillis + 1)
    ))
    val atCap = ok(render(MentionsByNormalizedNameQuery(Name, limit = MaxResults)))
    assert(atCap.maxRows == MaxResults + 1)
  }

  // ------------------------------------------------------------------ the rank templates

  private val Rankable: Set[CollaborationMetric] = Set(
    CollaborationMetric.PublicationCount,
    CollaborationMetric.DistinctCoauthorCount,
    CollaborationMetric.TotalCoauthorOccurrences,
    CollaborationMetric.AverageCoauthorsPerPaper,
    CollaborationMetric.MaximumCoauthorsOnOnePaper,
    CollaborationMetric.WeightedDegree,
    CollaborationMetric.Bridge,
    CollaborationMetric.KCore
  )

  private val NotRankable: Set[CollaborationMetric] = Set(
    CollaborationMetric.ConnectedComponent,
    CollaborationMetric.ShortestPath,
    CollaborationMetric.Community
  )

  test("there is one rank template per rankable metric, and every other core metric is refused") {
    assert(GraphTemplate.Ranking.flatMap(_.rank).map(_.metric).toSet == Rankable)
    assert(GraphTemplate.Ranking.size == Rankable.size)
    // a metric added to core is noticed here and must be classified
    assert(CollaborationMetric.values.toSet == Rankable ++ NotRankable)
    Rankable.foreach(m => assert(GraphTemplate.rankingOf(m).isDefined, m.wire))
    NotRankable.foreach(m => assert(GraphTemplate.rankingOf(m).isEmpty, m.wire))
    GraphTemplate.Ranking.foreach(t => assert(t.id.startsWith("rank-by-metric-v1:"), t.id))
  }

  test("a non-rankable metric, a missing metric and a missing window are refused, zero calls") {
    NotRankable.foreach { m =>
      val e = refused(_.rankByMetric(RankByMetricQuery(m, Win)))
      assert(e.isInstanceOf[StorageError.InvalidArgument], m.wire)
      assert(e.message.contains(m.wire) && e.message.contains("PUBLICATION_COUNT"), e.message)
    }
    assert(
      refused(_.rankByMetric(RankByMetricQuery(
        null,
        Win
      ))).isInstanceOf[StorageError.InvalidArgument]
    )
    refused(_.rankByMetric(RankByMetricQuery(CollaborationMetric.PublicationCount, null)))
    refused(_.rankByMetric(RankByMetricQuery(
      CollaborationMetric.PublicationCount,
      YearWindow(99, 5)
    )))
  }

  test(
    "a rank text is the template with the window slot filled from the closed map, nothing else"
  ) {
    GraphTemplate.Ranking.foreach { t =>
      val spec = rankOf(t)
      val slot = GraphQueryText.WindowSlot
      assert(!t.text.exists(_.isDigit), s"${t.id}: the skeleton holds no digits")
      assert(t.text.contains(s"r.m_${slot}_${spec.property} AS metricValue"), t.id)
      assert(t.text.contains(s"r.prov_runId = $$runId AND r.m_${slot}_runId = $$runId"), t.id)
      assert(t.text.contains(s"r.m_${slot}_metricVersion AS metricVersion"), t.id)
      assert(t.text.endsWith("ORDER BY metricValue DESC, researcherId ASC LIMIT $fetchLimit"), t.id)
      // the slot is only ever the middle of a property name
      assert(
        t.text.count(_ == '@') == slot.count(_ == '@') * t.text.split(slot, -1).length.-(1),
        t.id
      )
      assert(t.text.split(slot, -1).dropRight(1).forall(_.endsWith("m_")), t.id)
      assert(t.text.split(slot, -1).drop(1).forall(_.startsWith("_")), t.id)
      // optional metrics are tested against the window's own present list
      assert(t.text.contains("presentOptionalJson CONTAINS $presentNeedle") == spec.optional, t.id)
      assert(t.text.contains("IS NOT NULL") == spec.optional, t.id)
      assert(t.parameterNames.contains("presentNeedle") == spec.optional, t.id)
      assert(t.parameterNames.contains("methodNeedle") == spec.companion.isDefined, t.id)
    }
  }

  test("rank properties are the loader's: each is a stored researcher-metric property") {
    val stored = GraphColumnContract.ResearcherMetrics.storedProperties.toSet
    GraphTemplate.Ranking.foreach { t =>
      val spec = rankOf(t)
      assert(stored.contains(spec.property), spec.property)
      spec.companion.foreach(c => assert(stored.contains(c), c))
      assert(
        GraphColumnContract.OptionalWindowMetrics.contains(spec.property) == spec.optional,
        spec.property
      )
      spec.companion.foreach(c =>
        assert(GraphColumnContract.OptionalWindowMetrics.contains(c), c)
      )
    }
    assert(stored.contains(GraphColumnContract.RunIdProperty))
    assert(stored.contains(GraphColumnContract.PresentOptionalProperty))
    assert(stored.contains("metricVersion"))
  }

  test("the closed map has one text per rank template and served window, built from digits only") {
    val ranks = RankTexts.of(LoadedPointer)
    assert(ranks.all.size == GraphTemplate.Ranking.size)
    ranks.all.foreach { case ((t, key), text) =>
      assert(key == "2010-2014" && ranks.textFor(t, key) == Some(text))
      assert(!text.contains("@"), t.id)
      assert(text.replace("m_2010_2014_", "m_@window@_") == t.text, t.id)
      assert(text.contains(s"r.m_2010_2014_${rankOf(t).property} AS metricValue"), t.id)
    }
    assert(ranks.textFor(GraphTemplate.RankPublicationCount, Window2.key).isEmpty)
    // two windows: a text per (template, window), all different
    val two =
      ok(RunPointer.of(LoadedPointer.runId, Vector(Win.key, Window2.key), 1L, "token-two-windows"))
    val both = RankTexts.of(two)
    assert(both.all.size == 2 * GraphTemplate.Ranking.size)
    assert(both.all.map(_._2).distinct.size == both.all.size)
    assert(both.textFor(GraphTemplate.RankWeightedDegree, Window2.key).exists(
      _.contains("r.m_2015_2019_weightedDegree AS metricValue")
    ))
  }

  test("a window key that is not dddd-dddd never enters the closed map, whatever it holds") {
    val hostile = Vector(
      "2010-2014'; MATCH (n) DETACH DELETE n //",
      "20a0-2014",
      "2010-2014\n",
      "2010-2014 ",
      "2010_2014",
      "m_2010_2014_runId = 1 //",
      "2010-2014" + char(0x2028),
      new String(Character.toChars(0x1d7d8)) + "10-2014"
    )
    val map = RankTexts.keyed("2010-2014" +: hostile)
    assert(map.all.map(_._1._2).toSet == Set("2010-2014"))
    assert(map.all.size == GraphTemplate.Ranking.size)
    hostile.foreach(h => GraphTemplate.Ranking.foreach(t => assert(map.textFor(t, h).isEmpty, h)))
    assert(RankTexts.keyed(hostile).all.isEmpty)
  }

  test("a rank request is bound to the closed-map text; limit, run and needles are parameters") {
    val r = ok(render(RankByMetricQuery(CollaborationMetric.PublicationCount, Win, limit = 5)))
    assert(r.template == GraphTemplate.RankPublicationCount)
    assert(r.windowKey == Some(Win.key))
    assert(RankTexts.of(LoadedPointer).textFor(r.template, Win.key).contains(r.text))
    assert(r.text.contains("r.m_2010_2014_publicationCount AS metricValue"))
    assert(
      r.parameters == SortedMap[String, QueryParam](
        "fetchLimit" -> QueryParam.Whole(6),
        "runId" -> QueryParam.Text(LoadedPointer.runId)
      )
    )
    assert(r.maxRows == 6)
    val bridge = ok(render(RankByMetricQuery(CollaborationMetric.Bridge, Win)))
    assert(bridge.parameters("presentNeedle") == QueryParam.Text("\"bridgeScore\""))
    assert(bridge.parameters("methodNeedle") == QueryParam.Text("\"bridgeMethod\""))
    val core = ok(render(RankByMetricQuery(CollaborationMetric.KCore, Win)))
    assert(core.parameters("presentNeedle") == QueryParam.Text("\"coreness\""))
    assert(!core.parameters.contains("methodNeedle"))
  }

  test("every rank request renders for every rankable metric, and the text is the map's") {
    val ranks = RankTexts.of(LoadedPointer)
    Rankable.foreach { m =>
      val r = ok(render(RankByMetricQuery(m, Win)))
      assert(ranks.textFor(r.template, Win.key).contains(r.text), m.wire)
      assert(r.parameters.keySet == r.template.parameterNames, m.wire)
      assert(printable(r.text) && r.text.length <= 2048, m.wire)
    }
  }

  test("a window the run does not serve is refused for a rank request, before any query") {
    val exec = executorOver(sharedTarget)
    val port = openPort(exec)
    val sent = exec.callCount
    Rankable.foreach { m =>
      port.rankByMetric(RankByMetricQuery(m, Window2)) match
        case Left(e: StorageError.WindowNotServed) =>
          assert(e.window == Window2.key && e.servedWindows == Vector(Win.key), e.toString)
          assert(printable(e.message))
        case other => fail(s"${m.wire}: expected a WindowNotServed refusal, got $other")
    }
    assert(exec.callCount == sent)
  }

  test("rank limit and timeout caps are enforced, never clamped") {
    import GraphQueryLimits.*
    val p = CollaborationMetric.PublicationCount
    assert(
      refused(_.rankByMetric(RankByMetricQuery(p, Win, limit = 0)))
        .isInstanceOf[StorageError.InvalidArgument]
    )
    assert(
      refused(_.rankByMetric(RankByMetricQuery(p, Win, limit = MaxResults + 1)))
        .isInstanceOf[StorageError.TooLarge]
    )
    refused(_.rankByMetric(RankByMetricQuery(p, Win, limit = Int.MaxValue)))
    refused(_.rankByMetric(RankByMetricQuery(p, Win, timeoutMillis = MinTimeoutMillis - 1)))
    refused(_.rankByMetric(RankByMetricQuery(p, Win, timeoutMillis = MaxTimeoutMillis + 1)))
    assert(ok(render(RankByMetricQuery(p, Win, limit = MaxResults))).maxRows == MaxResults + 1)
  }

  test(
    "a rank template cannot be bound without its window text; texts of another run are refused"
  ) {
    val t = GraphTemplate.RankPublicationCount
    val params = Map[String, QueryParam](
      "fetchLimit" -> QueryParam.Whole(2),
      "runId" -> QueryParam.Text("run:v1:x")
    )
    assert(GraphQueries.bind(t, params, 1000L, 2).left.exists(_.message.contains("window")))
    val other =
      ok(RunPointer.of(LoadedPointer.runId, Vector(Window2.key), 1L, "token-other-windows"))
    val q = RankByMetricQuery(CollaborationMetric.PublicationCount, Win)
    assert(GraphQueries.render(q, LoadedPointer, RankTexts.of(other)).isLeft)
    assert(GraphQueries.render(q, LoadedPointer, null).isLeft)
    assert(GraphQueries.render(q, null, RankTexts.of(LoadedPointer)).isLeft)
  }

  test("injection: hostile values bound to every parameter of a rank text leave the text alone") {
    val ranks = RankTexts.of(LoadedPointer)
    GraphTemplate.Ranking.foreach { t =>
      val text = ranks.textFor(t, Win.key).getOrElse(fail("no text"))
      Payloads.foreach { p =>
        val params = t.parameterNames.map(n => n -> (QueryParam.Text(p): QueryParam)).toMap
        val r = ok(GraphQueries.bindText(t, text, Some(Win.key), params, 1000L, 1))
        assert(r.text eq text, s"${t.id} changed for $p")
        assert(p.contains("$") || !r.text.contains(p), p)
        val json = ujson.read(r.parametersJson).obj
        assert(json.keySet == t.parameterNames && json.values.forall(_.str == p))
      }
    }
  }

  test("every new template is read-only, bounded and holds no literal, brace or semicolon") {
    val writers =
      "(?i).*\\b(create|merge|delete|detach|set|remove|call|load|drop|foreach|unwind)\\b.*"
    (GraphTemplate.MentionsByNormalizedName +: GraphTemplate.Ranking).foreach { t =>
      assert(t.text.startsWith("MATCH "), t.id)
      assert(!t.text.matches(writers), t.id)
      assert(t.text.contains(" LIMIT $fetchLimit"), t.id)
      assert(!t.text.exists(c => "'\"`;{}".contains(c)), t.id)
      assert(printable(t.text), t.id)
      val found = Placeholder.findAllIn(t.text).map(_.drop(1)).toSet
      assert(found == t.parameterNames, s"${t.id}: $found")
    }
  }
