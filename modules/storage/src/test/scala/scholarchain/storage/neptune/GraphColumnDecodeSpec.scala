package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.ColumnDisposition.*
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.s3.S3Location

/** The decoder follows the column contract (D-31): each STORE column produces its property, each
  * IGNORE column is dropped, an unlisted, missing or null-in-a-non-nullable column is refused, and
  * every cross-check and range rule refuses a run that breaks it.
  */
class GraphColumnDecodeSpec extends AnyFunSuite:

  private def decodeRun(nr: NeptuneRun): Either[StorageError, DecodedGraph] =
    val manifest = NeptuneManifestReader
      .parse(ujson.write(manifestJson(nr.run, nr.tables)))
      .fold(e => fail(e.message), identity)
    val root = S3Location.parse(nr.run.outputRoot).fold(e => fail(e.message), identity)
    new GraphRunDecoder(nr.run.runId, Fixtures.Snapshot).decode(manifest, root, nr.rows)

  private def decodeEdited(edit: Tables => Tables) = decodeRun(neptuneRun(edit = edit))

  private def graphOf(edit: Tables => Tables): DecodedGraph =
    decodeEdited(edit).fold(e => fail(e.message), identity)

  private def problems(r: Either[StorageError, DecodedGraph]): Vector[String] = r match
    case Left(StorageError.Invalid(_, ps)) => ps
    case Left(other) => fail(s"expected Invalid, got ${other.message}")
    case Right(_) => fail("expected a refusal, got a graph")

  private def refused(edit: Tables => Tables): Vector[String] = problems(decodeEdited(edit))

  /** The problems of a run, or none when it decodes. */
  private def problemsOrNone(edit: Tables => Tables): Vector[String] = decodeEdited(edit) match
    case Left(StorageError.Invalid(_, ps)) => ps
    case Left(other) => fail(other.message)
    case Right(_) => Vector.empty

  private def editRow(table: String, idx: Int)(f: ujson.Obj => Unit)(t: Tables): Tables =
    val row = copyRow(t(table)(idx))
    f(row)
    t.updated(table, t(table).updated(idx, row))

  private def set(table: String, idx: Int, key: String, value: ujson.Value)(t: Tables): Tables =
    editRow(table, idx)(_(key) = value)(t)

  private def drop(table: String, idx: Int, key: String)(t: Tables): Tables =
    editRow(table, idx)(_.value.remove(key))(t)

  private def all(edits: (Tables => Tables)*)(t: Tables): Tables =
    edits.foldLeft(t)((acc, f) => f(acc))

  private lazy val runRef = neptuneRun().run

  // Row positions in the fixture: researchers R1 (two mentions), R2, R3; mentions M11, M12, M21,
  // M22 in that order; the RESOLVES_TO rows follow the mentions; one metrics row per researcher.
  private val Res = "nodes/researchers"
  private val Men = "nodes/author_mentions"
  private val Wk = "nodes/works"
  private val Rt = "edges/resolves_to"
  private val Met = "metrics/researcher"

  /** The fixture with every nullable column that carries a stored property filled in. */
  private def populated(t: Tables): Tables =
    all(
      editRow(Wk, 0)(r => { r("doi") = "10.1000/sc.1"; r("arxivId") = "2101.00001" }),
      editRow(Men, 0)(_("orcid") = "0000-0002-1825-0097"),
      editRow("nodes/institutions", 0)(_("rorId") = "https://ror.org/05gq02987"),
      editRow(Met, 0) { r =>
        r("bridgeScore") = 0.5
        r("bridgeMethod") = "participation-coefficient-v1"
      }
    )(t)

  // ------------------------------------------------------------------ STORE columns

  private def propertySets(g: DecodedGraph, t: TableColumns): Vector[Set[String]] =
    val label = t.spec.label.get
    if t.spec.isNode then
      g.nodes.filter(_.nodeType.wire == label).map(
        _.properties.keySet.filterNot(_.startsWith("m_")).toSet
      )
    else if t.spec.isEdge then
      g.edges.filter(_.edgeType.wire == label).map(_.properties.keySet.toSet)
    else
      val prefix = s"m_${Window.startYear}_${Window.endYear}_"
      g.nodes.filter(_.nodeType == NodeType.Researcher).map(
        _.properties.keySet.filter(_.startsWith(prefix)).map(_.stripPrefix(prefix)).toSet
      )

  test("every STORE column of every loaded table produces its property") {
    val g = graphOf(populated)
    val derivedFromProvenance = (GraphColumnContract.ProvenanceProperties :+ "policyVersion").toSet
    GraphColumnContract.All.foreach { t =>
      val sets = propertySets(g, t)
      assert(sets.nonEmpty, s"${t.name}: the run has no records for this table")
      t.rules.flatMap(r => r.stored.map(r -> _)).foreach { (rule, s) =>
        val holding = sets.count(_.contains(s.property))
        if rule.nullable then assert(holding >= 1, s"${t.name}.${rule.column} -> ${s.property}")
        else assert(holding == sets.size, s"${t.name}.${rule.column} -> ${s.property}")
        s.also.filterNot(derivedFromProvenance.contains).foreach(p =>
          assert(sets.exists(_.contains(p)), s"${t.name}.${rule.column} also -> $p")
        )
      }
      t.loaderProperties.foreach(p => assert(sets.forall(_.contains(p)), s"${t.name}: $p"))
      // and nothing is written that the contract does not declare
      val declared = t.storedProperties.toSet
      sets.flatten.toSet.foreach(p =>
        assert(declared.contains(p), s"${t.name} wrote undeclared $p")
      )
    }
  }

  test("the new researcher properties carry the Spark values") {
    val r1 = graphOf(identity).nodes.find(_.id == R1).get.properties
    assert(r1("mentionCount") == Whole(2) && r1("identityStatus") == Text("LINKED"))
    assert(r1("sourceDatasetsJson") == Text("""["dblp"]"""))
    val r2 = graphOf(identity).nodes.find(_.id == R2).get.properties
    assert(r2("mentionCount") == Whole(1) && r2("identityStatus") == Text("NO_CANDIDATE"))
  }

  test("a mention stores the dataset its work came from, and a work stores its source datasets") {
    val g = graphOf(identity)
    g.nodes.filter(_.nodeType == NodeType.AuthorMention).foreach(n =>
      assert(n.properties("workSource") == Text("dblp"))
    )
    val edited = graphOf(set(Wk, 0, "sourceDatasets", ujson.Arr("dblp", "openalex")))
    assert(edited.nodes.find(_.id == W1).get.properties("sourceDatasetsJson") ==
      Text("""["dblp","openalex"]"""))
  }

  test("the new per-window metrics are stored under m_<start>_<end>_") {
    val p = graphOf(identity).nodes.find(_.id == R1).get.properties
    val w = s"m_2010_2014_"
    assert(p(w + "componentSize") == Whole(3) && p(w + "inLargestComponent") == Flag(true))
    assert(p(w + "communitySize") == Whole(3))
    assert(p(w + "crossCommunityDegree") == Whole(0) && p(w + "crossCommunityWeight") == Whole(0))
    assert(p(w + "otherCommunitiesConnected") == Whole(0))
    assert(p(w + "maximumTeamWorkCount") == Whole(1) && p(w + "oversizeWorkCount") == Whole(0))
    assert(p(w + "maximumTeamWorkIdsJson") == Text(s"""["$W1"]"""))
    // communitySize is absent exactly when communityId is
    val noCommunity = graphOf(editRow(Met, 0) { r =>
      r("communityId") = ujson.Null
      r("communitySize") = ujson.Null
    }).nodes.find(_.id == R1).get.properties
    assert(!noCommunity.contains(w + "communityId") && !noCommunity.contains(w + "communitySize"))
  }

  // ------------------------------------------------------------------ IGNORE columns

  test("no IGNORE column is stored, and its value reaches no property") {
    val sentinel = "SENTINEL-IGNORED"
    val edits = all(
      // mentionIds is read strictly now (m1): the same IDs in another order are still valid
      set(Res, 0, "mentionIds", ujson.Arr(M21, M11)),
      set(Res, 0, "anchorKind", sentinel),
      set(Res, 0, "anchorKey", sentinel),
      set(Res, 0, "nameVariants", ujson.Arr(sentinel)),
      set(Wk, 0, "venueId", sentinel),
      set(Wk, 0, "topicIds", ujson.Arr(sentinel)),
      set(Wk, 0, "primaryProvenance", ujson.Obj("x" -> sentinel)),
      set(Men, 0, "affiliationIds", ujson.Arr(sentinel))
    )
    val g = graphOf(edits)
    val cells = (g.nodes.flatMap(_.properties.values) ++ g.edges.flatMap(_.properties.values))
      .map { case Text(v) => v; case other => other.cell }
    assert(!cells.exists(_.contains(sentinel)), "an ignored value was stored")
    for
      t <- GraphColumnContract.All
      rule <- t.rules
      reason <- Some(rule.disposition).collect { case Ignore(r) => r }
    do
      // the records of this table only: a column ignored on a node can be stored on a relationship
      val names = propertySets(g, t).flatten.toSet
      assert(!names.contains(rule.column), s"${t.name}.${rule.column} was stored: $reason")
      assert(!names.contains(rule.column + "Json"), s"${t.name}.${rule.column}Json was stored")
  }

  test("the ignored mention resolution columns are stored only on RESOLVES_TO") {
    val g = graphOf(identity)
    val mention = g.nodes.find(_.id == M11).get.properties
    Vector("researcherId", "clusterSize", "resolutionStatus", "matchOutcome", "confidence").foreach(
      c =>
        assert(!mention.contains(c), c)
    )
    val edge =
      g.edges.find(e => e.edgeType == EdgeType.ResolvesTo && e.fromId == M11).get.properties
    assert(edge("matchOutcome") == Text("ACCEPTED") && edge("resolutionStatus") == Text("LINKED"))
    assert(edge("confidence") == Real(0.9))
  }

  // ------------------------------------------------------------------ hashes

  test("hashes are deterministic, follow every stored value, and ignore every ignored one") {
    val base = graphOf(identity)
    assert(base.nodes.map(_.contentHash) == graphOf(identity).nodes.map(_.contentHash))
    def hashes(g: DecodedGraph) = (g.nodes.map(n => n.id -> n.contentHash) ++
      g.edges.map(e => e.id -> e.contentHash)).toMap
    val before = hashes(base)
    // an ignored column changes nothing
    val ignoredChanged = hashes(graphOf(all(
      set(Res, 0, "anchorKey", "other-anchor"),
      set(Res, 0, "mentionIds", ujson.Arr(M21, M11)),
      set(Men, 0, "affiliationIds", ujson.Arr("y"))
    )))
    assert(ignoredChanged == before)
    // a stored column changes only its own node
    def changed(edit: Tables => Tables): Set[String] =
      val after = hashes(graphOf(edit))
      before.keySet.filter(k => after(k) != before(k))
    assert(changed(set(Res, 0, "sourceDatasets", ujson.Arr("dblp", "openalex"))) == Set(R1))
    assert(changed(set(Men, 1, "workSource", "openalex")) == Set(M12))
    assert(changed(set(Wk, 1, "sourceDatasets", ujson.Arr("crossref"))) == Set(W2))
    assert(changed(set(Met, 2, "componentSize", 4)) == Set(R3))
    assert(changed(set(Met, 2, "inLargestComponent", false)) == Set(R3))
    assert(changed(set(Met, 1, "oversizeWorkCount", 1)) == Set(R2))
  }

  // ------------------------------------------------------------------ the gate, through the decoder

  test("an unlisted column is refused in every loaded table") {
    GraphColumnContract.All.foreach { t =>
      val ps = refused(set(t.name, 0, "surprise", 1))
      assert(
        ps.exists(m => m.contains("surprise") && m.contains("unknown column")),
        s"${t.name}: $ps"
      )
    }
  }

  test(
    "a missing column is refused, and so is a null in a non-nullable one; a nullable may be null"
  ) {
    GraphColumnContract.All.foreach { t =>
      t.rules.foreach { rule =>
        val gone = refused(drop(t.name, 0, rule.column))
        assert(
          gone.exists(m => m.contains(s"[0].${rule.column}: is missing")),
          s"${t.name}.${rule.column}: $gone"
        )
        val nulled = problemsOrNone(set(t.name, 0, rule.column, ujson.Null))
        val nullComplaint = nulled.exists(_.contains(s"[0].${rule.column}: must not be null"))
        if rule.nullable then assert(!nullComplaint, s"${t.name}.${rule.column}: $nulled")
        else assert(nullComplaint, s"${t.name}.${rule.column}: $nulled")
      }
    }
  }

  test("a row the gate refuses is not decoded further, and every row's problems are reported") {
    val ps = refused(all(
      set(Res, 0, "surprise", 1),
      drop(Wk, 0, "title"),
      set(Men, 0, "clusterSize", ujson.Null)
    ))
    // the three rows are skipped, so relationships that name them are reported too
    assert(ps.exists(_.contains("nodes/researchers[0].\"surprise\": unknown column")), ps.toString)
    assert(ps.exists(_.contains("nodes/works[0].title: is missing")), ps.toString)
    assert(
      ps.exists(_.contains("nodes/author_mentions[0].clusterSize: must not be null")),
      ps.toString
    )
    assert(ps.size >= 3)
  }

  // ------------------------------------------------------------------ bad values

  test("a researcher with a bad identity status, mention count or source datasets is refused") {
    def bad(key: String, value: ujson.Value)(contains: String) =
      val ps = refused(set(Res, 1, key, value))
      assert(ps.exists(_.contains(contains)), s"$key=$value: $ps")
    bad("identityStatus", "BOGUS")("identityStatus")
    bad("identityStatus", "linked")("identityStatus")
    bad("identityStatus", 1)("identityStatus")
    bad("mentionCount", 0)("mentionCount")
    bad("mentionCount", -1)("mentionCount")
    bad("mentionCount", 1.5)("mentionCount")
    bad("mentionCount", "1")("mentionCount")
    bad("sourceDatasets", ujson.Arr())("sourceDatasets")
    bad("sourceDatasets", ujson.Arr("openalex", "dblp"))("sorted")
    bad("sourceDatasets", ujson.Arr("dblp", "dblp"))("sorted")
    bad("sourceDatasets", ujson.Arr("bogus"))("unknown")
    bad("sourceDatasets", "dblp")("sourceDatasets")
    bad("sourceDatasets", ujson.Arr(1))("sourceDatasets")
  }

  test(
    "the sourceDatasets cap is the number of SourceType values, for Researchers and Works (D-32)"
  ) {
    import scholarchain.core.model.SourceType
    val names = SourceType.values.map(_.wire).sorted.toVector
    assert(GraphColumnContract.MaxSourceDatasets == SourceType.values.length)
    assert(names.size >= 5, "the cap follows the enum, whatever its size")
    // one of each dataset is accepted
    val full = ujson.Arr.from(names.map(ujson.Str(_)))
    val g =
      graphOf(t0 => set(Wk, 0, "sourceDatasets", full)(set(Res, 1, "sourceDatasets", full)(t0)))
    assert(g.nodes.find(_.id == R2).get.properties("sourceDatasetsJson") == Text(ujson.write(full)))
    assert(g.nodes.find(_.id == W1).get.properties("sourceDatasetsJson") == Text(ujson.write(full)))
    // one more entry than there are datasets (so a repeat) is over the cap, on both node kinds
    val over = ujson.Arr.from((names :+ names.last).map(ujson.Str(_)))
    val limit = s"names ${names.size + 1} source datasets, over the limit of ${names.size}"
    assert(refused(set(Res, 1, "sourceDatasets", over)).exists(_.contains(limit)))
    assert(refused(set(Wk, 0, "sourceDatasets", over)).exists(_.contains(limit)))
  }

  test("a work with bad source datasets is refused") {
    Vector[ujson.Value](
      ujson.Arr(),
      ujson.Arr("b", "a"),
      ujson.Arr("dblp", "dblp"),
      "dblp"
    ).foreach(v =>
      assert(
        refused(set(Wk, 0, "sourceDatasets", v)).exists(_.contains("sourceDatasets")),
        v.toString
      )
    )
  }

  test(
    "a mention with a bad workSource, status, outcome, confidence, size or researcher is refused"
  ) {
    def bad(key: String, value: ujson.Value)(contains: String) =
      val ps = refused(set(Men, 1, key, value))
      assert(ps.exists(_.contains(contains)), s"$key=$value: $ps")
    bad("workSource", "bogus")("workSource")
    bad("workSource", 1)("workSource")
    bad("mentionSource", "bogus")("mentionSource")
    bad("resolutionStatus", "RESOLVED")("resolutionStatus")
    bad("matchOutcome", "MAYBE")("matchOutcome")
    bad("confidence", 1.5)("confidence")
    bad("confidence", -0.1)("confidence")
    bad("confidence", "0.5")("confidence")
    bad("clusterSize", 0)("clusterSize")
    bad("clusterSize", -2)("clusterSize")
    bad("clusterSize", 1.5)("clusterSize")
    bad("researcherId", "orcid:0000-0002-1825-0097")("researcherId")
    bad("researcherId", 5)("researcherId")
  }

  test("a RESOLVES_TO relationship with a status outside the closed set is refused") {
    val ps = refused(set(Rt, 1, "resolutionStatus", "RESOLVED"))
    assert(
      ps.exists(m => m.contains("resolutionStatus") && m.contains("unknown status")),
      ps.toString
    )
  }

  // ------------------------------------------------------------------ cross-checks

  test("C1: a mention without a RESOLVES_TO relationship, or with two, is refused") {
    val none = refused(t => t.updated(Rt, t(Rt).patch(1, Nil, 1)))
    assert(none.exists(m => m.contains("has no RESOLVES_TO")), none.toString)
    val extra = edgeRow(
      runRef,
      EdgeType.ResolvesTo,
      M11,
      R2,
      Vector(M11),
      Seq(
        "matchOutcome" -> ujson.Str("ACCEPTED"),
        "resolutionStatus" -> ujson.Str("LINKED"),
        "confidence" -> ujson.Num(0.9)
      )
    )
    val two = refused(t => t.updated(Rt, t(Rt) :+ extra))
    assert(two.exists(m => m.contains("2 RESOLVES_TO")), two.toString)
  }

  test(
    "C1: a mention whose researcherId is not the end of its RESOLVES_TO relationship is refused"
  ) {
    val ps = refused(set(Men, 1, "researcherId", R3))
    assert(ps.exists(m => m.contains("is not the end of its RESOLVES_TO")), ps.toString)
  }

  test(
    "C2: mentionCount must equal the clusterSize of its mentions and the mentions that resolve"
  ) {
    // (mentionIds is made to agree with the count here, so the cross-check itself is what refuses)
    val count = refused(all(
      set(Res, 0, "mentionCount", 3),
      set(Res, 0, "mentionIds", ujson.Arr(M11, M21, M12))
    ))
    assert(
      count.exists(m => m.contains("mentionCount 3") && m.contains("mention(s) resolve")),
      count.toString
    )
    assert(count.exists(_.contains("differs from the clusterSize")), count.toString)
    val one = refused(all(
      set(Res, 1, "mentionCount", 2),
      set(Res, 1, "mentionIds", ujson.Arr(M12, M11))
    ))
    assert(one.exists(_.contains("but 1 mention(s) resolve")), one.toString)
    // and a count that disagrees with mentionIds alone is refused by the row itself (m1)
    val alone = refused(set(Res, 0, "mentionCount", 3))
    assert(alone.exists(_.contains("2 mention ID(s) but mentionCount is 3")), alone.toString)
    val size = refused(set(Men, 0, "clusterSize", 3))
    assert(size.exists(_.contains("differs from the clusterSize of 1 mention(s)")), size.toString)
  }

  test("C2 (m1): mentionIds is read strictly: distinct valid IDs, mentionCount of them") {
    def bad(value: ujson.Value)(contains: String) =
      val ps = refused(set(Res, 0, "mentionIds", value))
      assert(ps.exists(_.contains(contains)), s"mentionIds=$value: $ps")
      assert(ps.forall(_.forall(c => c >= 0x20 && c <= 0x7e)), ps.toString)
    // the fixture's own list is accepted, in either order
    assert(problemsOrNone(set(Res, 0, "mentionIds", ujson.Arr(M11, M21))).isEmpty)
    assert(problemsOrNone(set(Res, 0, "mentionIds", ujson.Arr(M21, M11))).isEmpty)
    // the shape
    bad(ujson.Str(M11))("mentionIds")
    bad(ujson.Null)("mentionIds: must not be null")
    bad(ujson.Arr(M11, 5))("mentionIds")
    bad(ujson.Obj("a" -> 1))("mentionIds")
    // each element is a valid mention ID, once
    bad(ujson.Arr(M11, "not-a-mention"))("malformed mention ID")
    bad(ujson.Arr(M11, ""))("mentionIds: must contain only non-blank strings")
    bad(ujson.Arr(M11, "mnt:v1:" + "0" * 31))("malformed mention ID")
    bad(ujson.Arr(M11, M11))("duplicate mention IDs")
    // the size is mentionCount
    bad(ujson.Arr(M11))("1 mention ID(s) but mentionCount is 2")
    bad(ujson.Arr(M11, M21, M12))("3 mention ID(s) but mentionCount is 2")
    bad(ujson.Arr())("0 mention ID(s) but mentionCount is 2")
  }

  test(
    "C2 (m1): the mentionIds set is exactly the mentions whose RESOLVES_TO ends at the researcher"
  ) {
    // the size is right (2), but M12 resolves to R2 and M21 is left out
    val swapped = refused(set(Res, 0, "mentionIds", ujson.Arr(M11, M12)))
    assert(
      swapped.exists(m =>
        m.contains(s"Researcher") && m.contains("lacks 1 mention(s) that resolve to it")
      ),
      swapped.toString
    )
    assert(
      swapped.exists(_.contains("names 1 mention(s) that do not resolve to it")),
      swapped.toString
    )
    // a mention that does not exist at all
    val ghost = MentionIdOf("dblp:journals/sc/Ghost99", 1)
    val unknown = refused(set(Res, 0, "mentionIds", ujson.Arr(M11, ghost)))
    assert(
      unknown.exists(_.contains("names 1 mention(s) that do not resolve to it")),
      unknown.toString
    )
    // another researcher listing a mention of R1
    val stolen = refused(set(Res, 1, "mentionIds", ujson.Arr(M21)))
    assert(
      stolen.exists(_.contains("names 1 mention(s) that do not resolve to it")),
      stolen.toString
    )
    assert(stolen.exists(_.contains("lacks 1 mention(s) that resolve to it")), stolen.toString)
  }

  private def MentionIdOf(work: String, position: Int): String =
    scholarchain.core.ids.MentionId.of(work, position).fold(m => fail(m), identity)

  test("D-32: each window lists the optional metrics it holds, sorted") {
    val w = "m_2010_2014_"
    def present(edit: Tables => Tables, id: String = R1) =
      graphOf(edit).nodes.find(_.id == id).get.properties(w + "presentOptionalJson")
    // the fixture row has communityId, communitySize and coreness
    assert(present(identity) == Text("""["communityId","communitySize","coreness"]"""))
    // all five
    assert(
      present(populated) ==
        Text("""["bridgeMethod","bridgeScore","communityId","communitySize","coreness"]""")
    )
    // none
    val none = editRow(Met, 0) { r =>
      r("communityId") = ujson.Null
      r("communitySize") = ujson.Null
      r("coreness") = ujson.Null
    }
    assert(present(none) == Text("[]"))
    // only the pair that is present
    val bridge = editRow(Met, 0) { r =>
      r("communityId") = ujson.Null
      r("communitySize") = ujson.Null
      r("coreness") = ujson.Null
      r("bridgeScore") = 0.25
      r("bridgeMethod") = "participation-coefficient-v1"
    }
    assert(present(bridge) == Text("""["bridgeMethod","bridgeScore"]"""))
    // the list always matches the optional properties the node holds for the window
    val g = graphOf(populated).nodes.find(_.id == R1).get.properties
    val listed = ujson.read(g(w + "presentOptionalJson").cell).arr.map(_.str).toSet
    assert(listed == GraphColumnContract.OptionalWindowMetrics.filter(n => g.contains(w + n)).toSet)
    assert(
      GraphColumnContract.OptionalWindowMetrics == GraphColumnContract.OptionalWindowMetrics.sorted
    )
  }

  test("D-34: every window written for a researcher names the run that wrote it") {
    val more = graphOf(t =>
      t.updated("metrics/researcher", t(Met) ++ Vector(metricsRow(runRef, R1, window = Window2)))
    )
    val r1 = more.nodes.find(_.id == R1).get.properties
    assert(r1("m_2010_2014_runId") == Text(runRef.runId), "the window the run keeps")
    assert(r1("m_2015_2019_runId") == Text(runRef.runId), "a second window")
    // a researcher without a window of its own gets none of that window's keys, runId included
    val r2 = more.nodes.find(_.id == R2).get.properties
    assert(r2("m_2010_2014_runId") == Text(runRef.runId))
    assert(!r2.keys.exists(_.startsWith("m_2015_2019_")), r2.keys.toString)
    // the run ID is the manifest's, not a Spark column: a row cannot supply one
    val extra = refused(set(Met, 0, "runId", runRef.runId))
    assert(extra.exists(_.contains("unknown column")), extra.toString)
  }

  test("D-32: the pointer's windows are those of the metrics and of the coauthor edges") {
    val g = graphOf(identity)
    assert(g.windows == Vector(WindowKey) && g.pointerWindows == Vector(WindowKey))
    val more = graphOf(t =>
      t.updated("metrics/researcher", t(Met) ++ Vector(metricsRow(runRef, R1, window = Window2)))
    )
    assert(more.windows == Vector(WindowKey, Window2.key))
    assert(more.pointerWindows == Vector(WindowKey, Window2.key))
    // the 33rd window of metrics and edges together is refused
    val many =
      (0 until 33).toVector.map(i => scholarchain.core.model.YearWindow(2000 + i, 2000 + i))
    val ps = refused(t =>
      t.updated(Met, t(Met) ++ many.map(w => metricsRow(runRef, R1, window = w)))
    )
    assert(ps.exists(_.contains("span 34 windows, over the limit of 32")), ps.toString)
  }

  test("C4: the resolution fields of a mention must equal those on its RESOLVES_TO relationship") {
    val outcome = refused(set(Rt, 0, "matchOutcome", "REJECTED"))
    assert(outcome.exists(_.contains("matchOutcome differs")), outcome.toString)
    val status = refused(set(Rt, 0, "resolutionStatus", "CONFLICT_CANDIDATE"))
    assert(status.exists(_.contains("resolutionStatus differs")), status.toString)
    val confidence = refused(set(Rt, 0, "confidence", 0.5))
    assert(confidence.exists(_.contains("confidence differs")), confidence.toString)
    val onMention = refused(set(Men, 0, "confidence", 0.4))
    assert(onMention.exists(_.contains("confidence differs")), onMention.toString)
  }

  test("C5: mentionSource must equal the provenance source dataset") {
    val ps = refused(set(Men, 0, "mentionSource", "openalex"))
    assert(
      ps.exists(m => m.contains("mentionSource") && m.contains("provenance source dataset")),
      ps.toString
    )
  }

  test("C6: identityStatus, mentionCount, clusterSize and resolutionStatus must agree") {
    val multi = refused(set(Res, 0, "identityStatus", "NO_CANDIDATE"))
    assert(multi.exists(_.contains("does not fit 2 mentions")), multi.toString)
    val lone = refused(set(Res, 1, "identityStatus", "LINKED"))
    assert(lone.exists(_.contains("needs more than one mention")), lone.toString)
    val other = refused(set(Res, 1, "identityStatus", "UNRESOLVED_CANDIDATE"))
    assert(other.exists(_.contains("is not the status of its only mention")), other.toString)
    val linkedAlone = refused(set(Men, 1, "resolutionStatus", "LINKED"))
    assert(linkedAlone.exists(_.contains("does not fit clusterSize 1")), linkedAlone.toString)
    val notLinked = refused(set(Men, 0, "resolutionStatus", "NO_CANDIDATE"))
    assert(notLinked.exists(_.contains("does not fit clusterSize 2")), notLinked.toString)
    // the other statuses a lone researcher may have are accepted when its mention agrees
    Vector("CONFLICT_CANDIDATE", "UNRESOLVED_CANDIDATE", "REJECTED_ONLY", "NO_CANDIDATE").foreach {
      s =>
        val ok = problemsOrNone(all(
          set(Res, 1, "identityStatus", s),
          set(Men, 1, "resolutionStatus", s),
          set(Rt, 1, "resolutionStatus", s)
        ))
        assert(ok.isEmpty, s"$s: $ok")
    }
    assert(problemsOrNone(set(
      Res,
      0,
      "identityStatus",
      "LINKED_WITH_INTERNAL_DISAGREEMENT"
    )).isEmpty)
  }

  test("C7: component and community sizes") {
    def bad(edit: Tables => Tables)(contains: String) =
      val ps = refused(edit)
      assert(ps.exists(_.contains(contains)), s"$contains: $ps")
    bad(set(Met, 0, "componentSize", 0))("componentSize: must be at least 1")
    bad(set(Met, 0, "communitySize", 0))("communitySize: must be at least 1")
    bad(set(Met, 0, "communitySize", ujson.Null))("communitySize: must be present exactly when")
    bad(editRow(Met, 0)(_("communityId") =
      ujson.Null
    ))("communitySize: must be present exactly when")
    bad(set(Met, 0, "componentSize", -1))("componentSize")
    bad(set(Met, 0, "componentSize", "3"))("componentSize")
    bad(set(Met, 0, "communitySize", "3"))("communitySize")
    bad(set(Met, 0, "inLargestComponent", "true"))("inLargestComponent")
    bad(set(Met, 0, "inLargestComponent", ujson.Null))("inLargestComponent")
  }

  test("C7: cross-community counts stay within C and W, other communities within the degree") {
    def bad(edit: Tables => Tables)(contains: String) =
      val ps = refused(edit)
      assert(ps.exists(_.contains(contains)), s"$contains: $ps")
    // the fixture rows have C = 1, W = 2.0 and P = 2
    bad(set(
      Met,
      0,
      "crossCommunityDegree",
      2
    ))("crossCommunityDegree: 2 is over distinctCoauthorCount 1")
    bad(set(Met, 0, "crossCommunityWeight", 3))("crossCommunityWeight: 3 is over weightedDegree")
    bad(set(
      Met,
      0,
      "otherCommunitiesConnected",
      1
    ))("otherCommunitiesConnected: 1 is over crossCommunityDegree 0")
    bad(set(Met, 0, "oversizeWorkCount", 3))("oversizeWorkCount: 3 is over publicationCount 2")
    bad(set(Met, 0, "maximumTeamWorkCount", 0))("maximumTeamWorkCount: must be at least 1")
    bad(set(Met, 0, "crossCommunityDegree", -1))("crossCommunityDegree")
    bad(set(Met, 0, "oversizeWorkCount", 1.5))("oversizeWorkCount")
    // the limits themselves are accepted
    val edge = all(
      set(Met, 0, "crossCommunityDegree", 1),
      set(Met, 0, "crossCommunityWeight", 2),
      set(Met, 0, "otherCommunitiesConnected", 1),
      set(Met, 0, "oversizeWorkCount", 2)
    )
    assert(problemsOrNone(edge).isEmpty)
  }

  test("D3: the works behind M must be loaded Work nodes, in at most 8192 characters") {
    val missing = refused(set(Met, 0, "maximumTeamWorkIds", ujson.Arr("dblp:journals/sc/Gone99")))
    assert(
      missing.exists(m => m.contains("maximum-team work") && m.contains("not loaded Work")),
      missing.toString
    )
    val many = ujson.Arr.from((1 to 400).map(i => ujson.Str(s"dblp:journals/sc/Many$i")))
    assert(ujson.write(many).length > GraphDecodeLimits.MaxTextChars)
    val long = refused(set(Met, 0, "maximumTeamWorkIds", many))
    assert(long.exists(_.contains("longer than 8192")), long.toString)
    // two works are fine when both are loaded
    val two = graphOf(set(Met, 0, "maximumTeamWorkIds", ujson.Arr(W1, W2)))
    assert(
      two.nodes.find(_.id == R1).get.properties("m_2010_2014_maximumTeamWorkIdsJson") ==
        Text(s"""["$W1","$W2"]""")
    )
  }
