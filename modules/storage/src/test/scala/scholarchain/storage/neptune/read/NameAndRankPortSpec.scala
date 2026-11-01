package scholarchain.storage.neptune.read

import scala.collection.immutable.SortedMap

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.CollaborationMetric
import scholarchain.storage.{Fixtures, StorageError}
import scholarchain.storage.dynamodb.RetryPolicy
import scholarchain.storage.neptune.{
  GraphWriteBatch,
  InMemoryGraphTarget,
  NeptuneFixtures,
  PropValue,
  RunPointer
}
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.read.ReadFixtures.*

/** The name lookup and the metric ranking end to end: the real loader fills the in-memory graph,
  * the in-memory executor answers the templates, the port decodes strictly. Plus the refusals the
  * decoder owes (missing or malformed columns, duplicates, wrong order, too many rows).
  */
class NameAndRankPortSpec extends AnyFunSuite:

  private val Win = NeptuneFixtures.Window
  private val Policy = "graph-test-v1"
  private val OtherRun = "run:v1:" + "d" * 32
  private val Pell = "pell ruskin"
  private val Quorvane = "quorvane tal"
  private val Sered = "sered vask"
  private val MetricVersionName = NeptuneFixtures.MetricVersion

  private def ok[A](e: Either[StorageError, A]): A = e.fold(x => fail(x.message), identity)

  private def printable(s: String): Boolean = s.forall(c => c >= 0x20 && c <= 0x7e)

  private def newPort(target: InMemoryGraphTarget) =
    val exec = executorOver(target)
    (exec, openPort(exec))

  private def byId(ids: String*): Vector[String] = ids.toVector.sorted

  // ------------------------------------------------------------------ fixture graphs

  private def replaceRow(tables: Tables, table: String, index: Int)(f: ujson.Obj => Unit): Tables =
    val row = copyRow(tables(table)(index))
    f(row)
    tables.updated(table, tables(table).updated(index, row))

  /** The base fixture: R1 has two mentions named "Pell Ruskin", R2 and R3 one each. */
  private lazy val base = loaded()

  /** Three researchers share the name "Pell Ruskin": R1 with two mentions, R2 and R3 with one. */
  private def sharedName(tables: Tables): Tables =
    val mentions = tables("nodes/author_mentions")
    tables.updated(
      "nodes/author_mentions",
      mentions
        .updated(1, mentionRow(M12, W1, 2, "Pell Ruskin", R2, 1))
        .updated(3, mentionRow(M22, W2, 2, "Pell Ruskin", R3, 1))
    )

  private lazy val shared = loaded(neptuneRun(edit = sharedName))

  /** R2's lone mention is a CONFLICT_CANDIDATE and R3's a REJECTED_ONLY one, all through the real
    * loader (mention, RESOLVES_TO and researcher agree, as the loader requires).
    */
  private def unresolvedKinds(tables: Tables): Tables =
    def set(status: String, outcome: String, confidence: Double)(o: ujson.Obj): Unit =
      o("resolutionStatus") = status
      o("matchOutcome") = outcome
      o("confidence") = ujson.Num(confidence)
    var t = tables
    t = replaceRow(t, "nodes/author_mentions", 1)(set("CONFLICT_CANDIDATE", "CONFLICT", 0.4))
    t = replaceRow(t, "edges/resolves_to", 1)(set("CONFLICT_CANDIDATE", "CONFLICT", 0.4))
    t = replaceRow(t, "nodes/researchers", 1)(_("identityStatus") = "CONFLICT_CANDIDATE")
    t = replaceRow(t, "nodes/author_mentions", 3)(set("REJECTED_ONLY", "REJECTED", 0.3))
    t = replaceRow(t, "edges/resolves_to", 3)(set("REJECTED_ONLY", "REJECTED", 0.3))
    replaceRow(t, "nodes/researchers", 2)(_("identityStatus") = "REJECTED_ONLY")

  private lazy val kinds = loaded(neptuneRun(edit = unresolvedKinds))

  /** Different metric values per researcher, so that the rank order is not all ties: P and T: R2 4,
    * R3 3, R1 2. W: R3 5.0, R1 and R2 2.0. Coreness: R2 7, R1 3, R3 none. Bridge: R2 0.75, R1 0.25,
    * R3 none (the pair bridgeScore and bridgeMethod is both present or both not).
    */
  private def rankedMetrics(run: Fixtures.SparkRun, tables: Tables): Tables =
    def set(f: ujson.Obj => Unit)(o: ujson.Obj): Unit = f(o)
    var t = tables
    t = t.updated(
      "metrics/researcher",
      Vector(metricsRow(run, R1), metricsRow(run, R2), metricsRow(run, R3, coreness = false))
    )
    t = replaceRow(t, "metrics/researcher", 0)(set { o =>
      o("coreness") = 3
      o("bridgeScore") = 0.25
      o("bridgeMethod") = "bridge-test-v1"
    })
    t = replaceRow(t, "metrics/researcher", 1)(set { o =>
      o("publicationCount") = 4
      o("totalCoauthorOccurrences") = 4
      o("coreness") = 7
      o("bridgeScore") = 0.75
      o("bridgeMethod") = "bridge-test-v1"
    })
    replaceRow(t, "metrics/researcher", 2)(set { o =>
      o("publicationCount") = 3
      o("totalCoauthorOccurrences") = 3
      o("weightedDegree") = 5.0
    })

  private lazy val ranked = loaded(neptuneRun(editWithRun = rankedMetrics))

  private def edgeIdOf(nr: NeptuneRun, table: String, index: Int): String =
    nr.tables(table)(index)("edgeId").str

  private def upsertNode(target: InMemoryGraphTarget, id: String)(
      f: SortedMap[String, PropValue] => SortedMap[String, PropValue]
  ): Unit =
    val n = target.node(id).getOrElse(fail(s"no node $id"))
    ok(target.upsert(
      LoadedScope,
      GraphWriteBatch(Vector(n.copy(properties = f(n.properties))), Vector.empty)
    ))

  private def upsertEdge(target: InMemoryGraphTarget, id: String)(
      f: SortedMap[String, PropValue] => SortedMap[String, PropValue]
  ): Unit =
    val e = target.edge(id).getOrElse(fail(s"no edge $id"))
    ok(target.upsert(
      LoadedScope,
      GraphWriteBatch(Vector.empty, Vector(e.copy(properties = f(e.properties))))
    ))

  private def name(q: String, limit: Int = GraphQueryLimits.DefaultResults) =
    MentionsByNormalizedNameQuery(q, limit)

  private def rank(m: CollaborationMetric, limit: Int = GraphQueryLimits.DefaultResults) =
    RankByMetricQuery(m, Win, limit)

  // ------------------------------------------------------------------ the name lookup

  test("name: one candidate, with the identity facts, the resolution facts and the lists") {
    val (_, port) = newPort(base._2)
    val found = ok(port.candidatesByNormalizedName(name(Pell)))
    assert(found.normalizedName == Pell && found.limit == 25 && !found.truncated)
    assert(found.candidates.map(_.researcherId) == Vector(R1))
    val c = found.candidates.head
    val node = base._2.node(R1).get
    assert(c.displayName == "Pell Ruskin" && c.displayName == node.properties("displayName").cell)
    assert(c.identityStatus == "LINKED" && c.identityPolicyVersion == IdentityPolicy)
    assert(c.researcherMentionCount == 2 && c.nameMentionCount == 2)
    assert(
      c.resolution == ResolutionSummary(
        Vector("LINKED"),
        Vector("ACCEPTED"),
        Vector(Policy),
        0.9,
        0.9
      )
    )
    assert(c.sourceAuthorIds == BoundedIds(Vector("Pell Ruskin"), 1))
    assert(c.orcids == BoundedIds(Vector.empty, 0) && !c.orcids.truncated)
    assert(c.affiliationIds == BoundedIds(Vector(Inst1), 1))
  }

  test("name: an unresolved identity is returned with its status, not filtered") {
    val (_, port) = newPort(base._2)
    val found = ok(port.candidatesByNormalizedName(name(Quorvane)))
    assert(found.candidates.map(_.researcherId) == Vector(R2))
    val c = found.candidates.head
    assert(c.identityStatus == "NO_CANDIDATE" && c.researcherMentionCount == 1)
    assert(c.nameMentionCount == 1)
    assert(
      c.resolution == ResolutionSummary(
        Vector("NO_CANDIDATE"),
        Vector("UNRESOLVED"),
        Vector(Policy),
        0.0,
        0.0
      )
    )
    // the graph stores affiliation on the researcher, and R2 has none: reported as an empty list
    assert(c.affiliationIds == BoundedIds(Vector.empty, 0))
  }

  test("name: conflict and rejected-only identities come back as candidates with their outcomes") {
    val (_, port) = newPort(kinds._2)
    val conflict = ok(port.candidatesByNormalizedName(name(Quorvane))).candidates.head
    assert(conflict.researcherId == R2 && conflict.identityStatus == "CONFLICT_CANDIDATE")
    assert(
      conflict.resolution == ResolutionSummary(
        Vector("CONFLICT_CANDIDATE"),
        Vector("CONFLICT"),
        Vector(Policy),
        0.4,
        0.4
      )
    )
    val rejected = ok(port.candidatesByNormalizedName(name(Sered))).candidates.head
    assert(rejected.researcherId == R3 && rejected.identityStatus == "REJECTED_ONLY")
    assert(
      rejected.resolution == ResolutionSummary(
        Vector("REJECTED_ONLY"),
        Vector("REJECTED"),
        Vector(Policy),
        0.3,
        0.3
      )
    )
  }

  test("name: a name nothing resolves from gives no candidates, not an error and not truncated") {
    val (_, port) = newPort(base._2)
    val found = ok(port.candidatesByNormalizedName(name("nobody by this name")))
    assert(found.candidates.isEmpty && !found.truncated)
    // the name is compared exactly: neither case nor a prefix matches
    assert(ok(port.candidatesByNormalizedName(name("Pell Ruskin"))).candidates.isEmpty)
    assert(ok(port.candidatesByNormalizedName(name("pell"))).candidates.isEmpty)
  }

  test("name: several candidates are all returned, most mentions first, ties by researcher ID") {
    val (exec, port) = newPort(shared._2)
    val found = ok(port.candidatesByNormalizedName(name(Pell)))
    assert(found.candidates.map(_.researcherId) == R1 +: byId(R2, R3))
    assert(found.candidates.map(_.nameMentionCount) == Vector(2, 1, 1))
    assert(!found.truncated)
    // none is chosen, merged or dropped: the unresolved ones keep their own status
    assert(found.candidates.map(_.identityStatus) == Vector(
      "LINKED",
      "NO_CANDIDATE",
      "NO_CANDIDATE"
    ))
    assert(found.candidates.forall(_.sourceAuthorIds.values == Vector("Pell Ruskin")))
    // the executor was asked for one row more than the limit
    val sent = exec.received.last
    assert(sent.parameters("fetchLimit") == QueryParam.Whole(26) && sent.maxRows == 26)
  }

  test("name: a limit below the candidate count cuts the list and says so") {
    val (exec, port) = newPort(shared._2)
    val one = ok(port.candidatesByNormalizedName(name(Pell, limit = 1)))
    assert(one.candidates.map(_.researcherId) == Vector(R1) && one.truncated && one.limit == 1)
    val two = ok(port.candidatesByNormalizedName(name(Pell, limit = 2)))
    assert(two.candidates.map(_.researcherId) == R1 +: byId(R2, R3).take(1) && two.truncated)
    val three = ok(port.candidatesByNormalizedName(name(Pell, limit = 3)))
    assert(three.candidates.size == 3 && !three.truncated)
    val more = ok(port.candidatesByNormalizedName(name(Pell, limit = 4)))
    assert(more.candidates.size == 3 && !more.truncated)
    assert(exec.received.last.parameters("fetchLimit") == QueryParam.Whole(5))
  }

  test(
    "name: only the current run counts; a relationship or a researcher of another run does not"
  ) {
    val (nr, target) = loaded()
    val (_, port) = newPort(target)
    assert(ok(port.candidatesByNormalizedName(name(Pell))).candidates.head.nameMentionCount == 2)
    // the second mention's RESOLVES_TO now says another run wrote it
    upsertEdge(target, edgeIdOf(nr, "edges/resolves_to", 2))(
      _.updated("prov_runId", PropValue.Text(OtherRun))
    )
    val after = ok(port.candidatesByNormalizedName(name(Pell))).candidates.head
    assert(after.nameMentionCount == 1 && after.researcherMentionCount == 2)
    // R3's node is of another run: the candidate is gone, though its mention and edge remain
    upsertNode(target, R3)(_.updated("prov_runId", PropValue.Text(OtherRun)))
    assert(ok(port.candidatesByNormalizedName(name(Sered))).candidates.isEmpty)
    // an affiliation of another run is not reported
    upsertEdge(target, edgeIdOf(nr, "edges/affiliated_with", 0))(
      _.updated("prov_runId", PropValue.Text(OtherRun))
    )
    assert(
      ok(port.candidatesByNormalizedName(name(Pell))).candidates.head.affiliationIds ==
        BoundedIds(Vector.empty, 0)
    )
  }

  test("name and rank: a pointer of another run finds none of this run's rows, the real one does") {
    val exec = executorOver(ranked._2)
    val other = ok(RunPointer.of(OtherRun, Vector(Win.key), 1L, "token-other-run"))
    val queries = Vector[GraphQuery](
      name(Pell),
      rank(CollaborationMetric.PublicationCount),
      rank(CollaborationMetric.KCore),
      rank(CollaborationMetric.Bridge)
    )
    queries.foreach { q =>
      assert(ok(exec.execute(ok(GraphQueries.render(q, other)))).isEmpty, q.toString)
    }
    Vector(name(Pell), rank(CollaborationMetric.PublicationCount)).foreach { q =>
      assert(ok(exec.execute(ok(GraphQueries.render(q, LoadedPointer)))).nonEmpty, q.toString)
    }
  }

  // ------------------------------------------------------------------ the ranking

  private val AllIds = byId(R1, R2, R3)

  test("rank: each rankable metric orders by value descending, then researcher ID ascending") {
    val (_, port) = newPort(ranked._2)
    def order(m: CollaborationMetric) =
      ok(port.rankByMetric(rank(m))).rows.map(r => r.researcherId -> r.value)
    assert(order(CollaborationMetric.PublicationCount) == Vector(R2 -> 4.0, R3 -> 3.0, R1 -> 2.0))
    assert(order(CollaborationMetric.TotalCoauthorOccurrences) == Vector(
      R2 -> 4.0,
      R3 -> 3.0,
      R1 -> 2.0
    ))
    // ties keep the researcher ID order
    assert(order(CollaborationMetric.DistinctCoauthorCount) == AllIds.map(_ -> 1.0))
    assert(order(CollaborationMetric.AverageCoauthorsPerPaper) == AllIds.map(_ -> 1.0))
    assert(order(CollaborationMetric.MaximumCoauthorsOnOnePaper) == AllIds.map(_ -> 1.0))
    assert(order(CollaborationMetric.WeightedDegree) == (R3 -> 5.0) +: byId(R1, R2).map(_ -> 2.0))
    // optional metrics: researchers without the metric in this window are not rows at all
    assert(order(CollaborationMetric.KCore) == Vector(R2 -> 7.0, R1 -> 3.0))
    assert(order(CollaborationMetric.Bridge) == Vector(R2 -> 0.75, R1 -> 0.25))
  }

  test(
    "rank: rows carry the position, the display name, the metric version and the bridge method"
  ) {
    val (_, port) = newPort(ranked._2)
    val p = ok(port.rankByMetric(rank(CollaborationMetric.PublicationCount)))
    assert(p.metric == CollaborationMetric.PublicationCount && p.window == Win && !p.truncated)
    assert(p.rows.map(_.position) == Vector(1, 2, 3))
    p.rows.foreach { r =>
      assert(r.metricVersion == MetricVersionName && r.bridgeMethod.isEmpty)
      assert(r.displayName == ranked._2.node(r.researcherId).get.properties("displayName").cell)
    }
    val b = ok(port.rankByMetric(rank(CollaborationMetric.Bridge)))
    assert(b.rows.map(_.bridgeMethod) == Vector(Some("bridge-test-v1"), Some("bridge-test-v1")))
    assert(b.rows.forall(_.metricVersion == MetricVersionName))
  }

  test("rank: a limit below the row count cuts the list and says so; the cap itself does not") {
    val (exec, port) = newPort(ranked._2)
    val top = ok(port.rankByMetric(rank(CollaborationMetric.PublicationCount, limit = 2)))
    assert(top.rows.map(_.researcherId) == Vector(R2, R3) && top.truncated && top.limit == 2)
    val exact = ok(port.rankByMetric(rank(CollaborationMetric.PublicationCount, limit = 3)))
    assert(exact.rows.size == 3 && !exact.truncated)
    assert(exec.received.last.parameters("fetchLimit") == QueryParam.Whole(4))
    val all = ok(port.rankByMetric(rank(CollaborationMetric.PublicationCount, limit = 100)))
    assert(all.rows.size == 3 && !all.truncated)
  }

  test("rank: a missing optional metric is excluded, never counted as zero") {
    val (_, port) = newPort(base._2)
    // the base fixture has coreness for everyone and no bridge score for anyone
    assert(ok(port.rankByMetric(rank(CollaborationMetric.KCore))).rows.size == 3)
    val bridge = ok(port.rankByMetric(rank(CollaborationMetric.Bridge)))
    assert(bridge.rows.isEmpty && !bridge.truncated)
    val (_, rankedPort) = newPort(ranked._2)
    val core = ok(rankedPort.rankByMetric(rank(CollaborationMetric.KCore)))
    assert(!core.rows.exists(_.researcherId == R3))
  }

  test("rank: an optional value an older run left behind is not ranked (the present list rules)") {
    val (_, target) = loaded()
    val (_, port) = newPort(target)
    val m = "m_2010_2014_"
    // the node holds a bridge score, but the window's present list does not name it
    upsertNode(target, R1)(
      _.updated(m + "bridgeScore", PropValue.Real(9.9))
        .updated(m + "bridgeMethod", PropValue.Text("stale-v0"))
    )
    assert(ok(port.rankByMetric(rank(CollaborationMetric.Bridge))).rows.isEmpty)
    // and a coreness value is not ranked when the list omits it
    upsertNode(target, R2)(
      _.updated(m + "presentOptionalJson", PropValue.Text("""["communityId","communitySize"]"""))
    )
    val core = ok(port.rankByMetric(rank(CollaborationMetric.KCore))).rows.map(_.researcherId)
    assert(core == byId(R1, R3))
  }

  test(
    "rank: a window written by another run (m_<w>_runId) or a researcher of another run is out"
  ) {
    val (_, target) = loaded()
    val (_, port) = newPort(target)
    val p = rank(CollaborationMetric.PublicationCount)
    assert(ok(port.rankByMetric(p)).rows.map(_.researcherId) == AllIds)
    upsertNode(target, R1)(_.updated("m_2010_2014_runId", PropValue.Text(OtherRun)))
    assert(ok(port.rankByMetric(p)).rows.map(_.researcherId) == byId(R2, R3))
    upsertNode(target, R2)(_.updated("prov_runId", PropValue.Text(OtherRun)))
    assert(ok(port.rankByMetric(p)).rows.map(_.researcherId) == Vector(R3))
    upsertNode(target, R3)(_.updated("m_2010_2014_runId", PropValue.Text(OtherRun)))
    assert(ok(port.rankByMetric(p)).rows.isEmpty)
  }

  test("rank: a window outside the run is refused, with no query, for every rankable metric") {
    val (exec, port) = newPort(ranked._2)
    val sent = exec.callCount
    val e = port.rankByMetric(RankByMetricQuery(CollaborationMetric.WeightedDegree, Window2))
    assert(e.left.exists(_.isInstanceOf[StorageError.WindowNotServed]))
    assert(exec.callCount == sent)
  }

  // ------------------------------------------------------------------ the executor sees constants

  test("reads never change the graph; the executor sees the closed-map text and constants") {
    val (_, target) = loaded()
    val (exec, port) = newPort(target)
    val before = (target.writeCalls, target.recordsChanged, target.nodeCount, target.edgeCount)
    port.candidatesByNormalizedName(name("x' OR 1=1 //"))
    port.candidatesByNormalizedName(name(Pell))
    port.rankByMetric(rank(CollaborationMetric.PublicationCount))
    port.rankByMetric(rank(CollaborationMetric.Bridge))
    assert((target.writeCalls, target.recordsChanged, target.nodeCount, target.edgeCount) == before)
    val data = exec.received.drop(2)
    assert(data.map(_.template) == Vector(
      GraphTemplate.MentionsByNormalizedName,
      GraphTemplate.MentionsByNormalizedName,
      GraphTemplate.RankPublicationCount,
      GraphTemplate.RankBridge
    ))
    data.take(2).foreach(q => assert(q.text eq GraphTemplate.MentionsByNormalizedName.text))
    val texts = RankTexts.of(port.pointer)
    data.drop(2).foreach(q =>
      assert(texts.textFor(q.template, Win.key).contains(q.text) && q.windowKey == Some(Win.key))
    )
    data.foreach { q =>
      assert(q.parameters("runId") == QueryParam.Text(port.pointer.runId))
      assert(!q.text.contains(port.pointer.runId) && printable(q.text))
    }
    // the hostile name is only a parameter value
    assert(data.head.parameters("normalizedName") == QueryParam.Text("x' OR 1=1 //"))
    assert(!data.head.text.contains("1=1"))
  }

  test("a transient failure of either read is retried under the bounded policy, then answered") {
    val (exec, port) = newPort(shared._2)
    exec.failNext(2)
    assert(ok(port.candidatesByNormalizedName(name(Pell))).candidates.size == 3)
    assert(port.retries == 2)
    exec.failNext(1)
    assert(ok(port.rankByMetric(rank(CollaborationMetric.PublicationCount))).rows.size == 3)
    assert(port.retries == 3)
    val stuck = new StubExecutor(Left(StorageError.Transient("throttled")))
    val stuckPort = openPort(stuck)
    assert(stuckPort.candidatesByNormalizedName(name(Pell)).left.exists(_.transient))
    assert(stuck.calls == RetryPolicy.NoWait.maxAttempts)
    assert(
      stuckPort.rankByMetric(rank(CollaborationMetric.PublicationCount)).left.exists(_.transient)
    )
    assert(stuckPort.exhaustedCalls == 2)
    val broken = new StubExecutor(Left(StorageError.IntegrityFailure("boom")))
    assert(
      openPort(broken).candidatesByNormalizedName(name(Pell)) == Left(
        StorageError.IntegrityFailure("boom")
      )
    )
    assert(broken.calls == 1)
  }

  // ------------------------------------------------------------------ strict decoding: names

  private def validNameRows: Vector[ujson.Value] =
    ok(executorOver(base._2).execute(ok(render(name(Pell)))))

  private def sharedRows: Vector[ujson.Value] =
    ok(executorOver(shared._2).execute(ok(render(name(Pell)))))

  private def copies(rows: Vector[ujson.Value]): Vector[ujson.Obj] = rows.map(r => copyRow(r.obj))

  private def stubPort(rows: Vector[ujson.Value]) =
    val stub = new StubExecutor(Right(rows))
    (stub, openPort(stub))

  private def assertInvalid[A](r: Either[StorageError, A], what: String): Unit = r match
    case Left(StorageError.Invalid(_, problems)) =>
      assert(problems.nonEmpty && problems.size <= ResultDecoder.MaxProblems + 1, what)
      assert(r.left.exists(e => printable(e.message)), what)
    case other => fail(s"$what: expected StorageError.Invalid, got $other")

  private val NameColumns = Vector(
    "researcherId",
    "displayName",
    "identityStatus",
    "identityPolicyVersion",
    "researcherMentionCount",
    "nameMentionCount",
    "sourceAuthorIds",
    "orcids",
    "resolutionStatuses",
    "matchOutcomes",
    "resolutionPolicyVersions",
    "minConfidence",
    "maxConfidence",
    "affiliationIds"
  )

  test("name: the stub path decodes valid rows, so the refusals below are the mutations' doing") {
    assert(validNameRows.size == 1 && sharedRows.size == 3)
    assert(stubPort(validNameRows)._2.candidatesByNormalizedName(name(Pell)).isRight)
    assert(
      stubPort(sharedRows)._2.candidatesByNormalizedName(name(Pell)).exists(_.candidates.size == 3)
    )
  }

  test("name: a missing or null column, in any row, refuses the result") {
    NameColumns.foreach { col =>
      val removed = copies(sharedRows); removed.last.value.remove(col)
      assertInvalid(stubPort(removed)._2.candidatesByNormalizedName(name(Pell)), s"missing $col")
      val nulled = copies(sharedRows); nulled.head(col) = ujson.Null
      assertInvalid(stubPort(nulled)._2.candidatesByNormalizedName(name(Pell)), s"null $col")
    }
  }

  test("name: wrong types, unknown values, contradictions and unknown columns refuse the result") {
    def mutate(label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validNameRows); f(rows.head)
      assertInvalid(stubPort(rows)._2.candidatesByNormalizedName(name(Pell)), label)
    mutate("unknown column")(_("extra") = "x")
    mutate("researcher id")(_("researcherId") = "R1")
    mutate("researcher id injection")(_("researcherId") = "x' OR 1=1")
    mutate("old researcher id scheme")(_("researcherId") = "scr:v1:" + "0" * 64)
    mutate("name blank")(_("displayName") = " ")
    mutate("name number")(_("displayName") = 5)
    mutate("status outside the set")(_("identityStatus") = "BOGUS")
    mutate("status number")(_("identityStatus") = 1)
    mutate("policy blank")(_("identityPolicyVersion") = "")
    mutate("researcher count zero")(_("researcherMentionCount") = 0)
    mutate("researcher count negative")(_("researcherMentionCount") = -1)
    mutate("researcher count fraction")(_("researcherMentionCount") = 1.5)
    mutate("researcher count text")(_("researcherMentionCount") = "2")
    mutate("name count zero")(_("nameMentionCount") = 0)
    mutate("name count over the researcher's")(_("nameMentionCount") = 3)
    mutate("name count text")(_("nameMentionCount") = "2")
    mutate("statuses empty")(_("resolutionStatuses") = ujson.Arr())
    mutate("statuses unknown")(_("resolutionStatuses") = ujson.Arr("BOGUS"))
    mutate("statuses repeated")(_("resolutionStatuses") = ujson.Arr("LINKED", "LINKED"))
    mutate("statuses not strings")(_("resolutionStatuses") = ujson.Arr(1))
    mutate("statuses not an array")(_("resolutionStatuses") = "LINKED")
    mutate("more statuses than mentions")(
      _("resolutionStatuses") = ujson.Arr("LINKED", "NO_CANDIDATE", "CONFLICT_CANDIDATE")
    )
    mutate("outcomes empty")(_("matchOutcomes") = ujson.Arr())
    mutate("outcomes unknown")(_("matchOutcomes") = ujson.Arr("MAYBE"))
    mutate("policies repeated")(_("resolutionPolicyVersions") = ujson.Arr(Policy, Policy))
    mutate("policies blank entry")(_("resolutionPolicyVersions") = ujson.Arr(" "))
    mutate("min over max")(r => { r("minConfidence") = 0.95; r("maxConfidence") = 0.9 })
    mutate("max over one")(_("maxConfidence") = 1.5)
    mutate("min below zero")(_("minConfidence") = -0.1)
    mutate("confidence text")(_("minConfidence") = "0.9")
    mutate("source ids repeated")(_("sourceAuthorIds") = ujson.Arr("a", "a"))
    mutate("source ids blank entry")(_("sourceAuthorIds") = ujson.Arr(" "))
    mutate("orcids number")(_("orcids") = ujson.Arr(5))
    mutate("affiliation malformed")(_("affiliationIds") = ujson.Arr("not an id"))
    mutate("affiliation injection")(_("affiliationIds") = ujson.Arr("x' OR 1=1"))
    mutate("affiliations repeated")(_("affiliationIds") = ujson.Arr(Inst1, Inst1))
    assertInvalid(
      stubPort(validNameRows :+ ujson.Str("x"))._2.candidatesByNormalizedName(name(Pell)),
      "string row"
    )
    assertInvalid(
      stubPort(Vector(ujson.Null))._2.candidatesByNormalizedName(name(Pell)),
      "null row"
    )
  }

  test("name: a repeated candidate, rows out of order and rows over the bound are refused") {
    val rows = copies(sharedRows)
    assertInvalid(
      stubPort(rows ++ Vector(copyRow(rows(1))))._2.candidatesByNormalizedName(name(Pell, 25)),
      "repeated candidate"
    )
    // the template orders by name mention count descending, then ID: any other order is refused
    assertInvalid(
      stubPort(rows.reverse)._2.candidatesByNormalizedName(name(Pell)),
      "reversed"
    )
    assertInvalid(
      stubPort(Vector(rows(0), rows(2), rows(1)))._2.candidatesByNormalizedName(name(Pell)),
      "ties out of ID order"
    )
    // the request allows limit + 1 rows; one more is a result the query could not produce
    assertInvalid(
      stubPort(rows)._2.candidatesByNormalizedName(name(Pell, 1)),
      "three rows for a limit of one"
    )
    val twoRows = stubPort(rows.take(2))._2.candidatesByNormalizedName(name(Pell, 1))
    assert(twoRows.exists(r => r.truncated && r.candidates.size == 1))
  }

  test("name: every identity status and resolution status the graph knows decodes unfiltered") {
    for
      identity <- scholarchain.storage.neptune.GraphColumnContract.IdentityStatuses
      resolution <-
        scholarchain.storage.neptune.GraphColumnContract.ResolutionStatuses.toVector.sorted
    do
      val rows = copies(validNameRows)
      rows.head("identityStatus") = identity
      rows.head("resolutionStatuses") = ujson.Arr(resolution)
      val c = ok(stubPort(rows)._2.candidatesByNormalizedName(name(Pell))).candidates
      assert(c.size == 1 && c.head.identityStatus == identity)
      assert(c.head.resolution.statuses == Vector(resolution))
    val outcomes = scholarchain.core.model.MatchOutcome.values.map(_.wire).toVector.sorted
    val rows = copies(validNameRows)
    rows.head("matchOutcomes") = ujson.Arr.from(outcomes)
    rows.head("nameMentionCount") = ujson.Num(4)
    rows.head("researcherMentionCount") = ujson.Num(4)
    val c = ok(stubPort(rows)._2.candidatesByNormalizedName(name(Pell))).candidates.head
    assert(c.resolution.outcomes == outcomes)
  }

  test("name: a long per-candidate list is cut to the bound, sorted, and reported as cut") {
    val rows = copies(validNameRows)
    val ids = (30 to 1 by -1).map(i => f"author-$i%02d").toVector
    rows.head("sourceAuthorIds") = ujson.Arr.from(ids.map(ujson.Str(_)))
    val c = ok(stubPort(rows)._2.candidatesByNormalizedName(name(Pell))).candidates.head
    assert(c.sourceAuthorIds.values == ids.sorted.take(GraphQueryLimits.MaxListedIds))
    assert(c.sourceAuthorIds.totalDistinct == 30 && c.sourceAuthorIds.truncated)
    assert(!c.orcids.truncated)
  }

  // ------------------------------------------------------------------ strict decoding: ranking

  private def validRankRows(m: CollaborationMetric): Vector[ujson.Value] =
    ok(executorOver(ranked._2).execute(ok(render(rank(m)))))

  private val P = CollaborationMetric.PublicationCount
  private val W = CollaborationMetric.WeightedDegree

  test("rank: the stub path decodes valid rows, so the refusals below are the mutations' doing") {
    Vector(P, W, CollaborationMetric.Bridge, CollaborationMetric.KCore).foreach { m =>
      assert(stubPort(validRankRows(m))._2.rankByMetric(rank(m)).isRight, m.wire)
    }
  }

  test("rank: a missing or null column, in any row, refuses the result") {
    Vector(
      P -> Vector("researcherId", "displayName", "metricValue", "metricVersion"),
      CollaborationMetric.Bridge ->
        Vector("researcherId", "displayName", "metricValue", "metricVersion", "bridgeMethod")
    ).foreach { (m, columns) =>
      columns.foreach { col =>
        val removed = copies(validRankRows(m)); removed.last.value.remove(col)
        assertInvalid(stubPort(removed)._2.rankByMetric(rank(m)), s"${m.wire} missing $col")
        // a bridge method may be null (the window records none); everything else may not
        if col != "bridgeMethod" then
          val nulled = copies(validRankRows(m)); nulled.head(col) = ujson.Null
          assertInvalid(stubPort(nulled)._2.rankByMetric(rank(m)), s"${m.wire} null $col")
      }
    }
    val nullMethod = copies(validRankRows(CollaborationMetric.Bridge))
    nullMethod.head("bridgeMethod") = ujson.Null
    val r = ok(stubPort(nullMethod)._2.rankByMetric(rank(CollaborationMetric.Bridge)))
    assert(r.rows.head.bridgeMethod.isEmpty && r.rows(1).bridgeMethod.isDefined)
  }

  test("rank: wrong types, bad values, unknown columns and foreign columns refuse the result") {
    def mutate(m: CollaborationMetric, label: String)(f: ujson.Obj => Unit): Unit =
      val rows = copies(validRankRows(m)); f(rows.head)
      assertInvalid(stubPort(rows)._2.rankByMetric(rank(m)), s"${m.wire} $label")
    mutate(P, "unknown column")(_("extra") = 1)
    mutate(P, "bridge column on a count ranking")(_("bridgeMethod") = "x")
    mutate(P, "value text")(_("metricValue") = "4")
    mutate(P, "value negative")(_("metricValue") = -1)
    mutate(P, "count fraction")(_("metricValue") = 1.5)
    mutate(P, "value null")(_("metricValue") = ujson.Null)
    mutate(P, "id")(_("researcherId") = "R2")
    mutate(P, "id injection")(_("researcherId") = "}) MATCH (n) DETACH DELETE n //")
    mutate(P, "name blank")(_("displayName") = " ")
    mutate(P, "version blank")(_("metricVersion") = "")
    mutate(P, "version number")(_("metricVersion") = 1)
    mutate(W, "ratio text")(_("metricValue") = "5.0")
    mutate(W, "ratio null")(_("metricValue") = ujson.Null)
    mutate(CollaborationMetric.Bridge, "method number")(_("bridgeMethod") = 3)
    mutate(CollaborationMetric.Bridge, "method blank")(_("bridgeMethod") = " ")
    assertInvalid(
      stubPort(validRankRows(P) :+ ujson.Str("x"))._2.rankByMetric(rank(P)),
      "string row"
    )
  }

  test("rank: a repeated researcher, rows out of order and rows over the bound are refused") {
    val rows = copies(validRankRows(P))
    assertInvalid(stubPort(rows :+ copyRow(rows.head))._2.rankByMetric(rank(P)), "repeated")
    assertInvalid(stubPort(rows.reverse)._2.rankByMetric(rank(P)), "ascending values")
    val ties = copies(validRankRows(CollaborationMetric.DistinctCoauthorCount))
    assertInvalid(
      stubPort(ties.reverse)._2.rankByMetric(rank(CollaborationMetric.DistinctCoauthorCount)),
      "ties out of ID order"
    )
    assertInvalid(stubPort(rows)._2.rankByMetric(rank(P, 1)), "three rows for a limit of one")
    val cut = ok(stubPort(rows.take(2))._2.rankByMetric(rank(P, 1)))
    assert(cut.truncated && cut.rows.map(_.position) == Vector(1))
  }
