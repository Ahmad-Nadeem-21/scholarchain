package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.s3.S3Location

/** Row decoding and cross-table validation: serialization, malformed rows, duplicate IDs, and the
  * COAUTHORED_WITH endpoint and evidence rules.
  */
class GraphRunDecoderSpec extends AnyFunSuite:

  private def decodeRun(nr: NeptuneRun, rows: InMemoryGraphRowSource = null) =
    val manifest = NeptuneManifestReader
      .parse(ujson.write(manifestJson(nr.run, nr.tables)))
      .fold(e => fail(e.message), identity)
    val root = S3Location.parse(nr.run.outputRoot).fold(e => fail(e.message), identity)
    new GraphRunDecoder(nr.run.runId, Fixtures.Snapshot)
      .decode(manifest, root, if rows == null then nr.rows else rows)

  private def decodeEdited(edit: Tables => Tables) = decodeRun(neptuneRun(edit = edit))

  private def good: DecodedGraph =
    decodeRun(neptuneRun()).fold(e => fail(e.message), identity)

  private def problems(r: Either[StorageError, DecodedGraph]): Vector[String] = r match
    case Left(StorageError.Invalid(_, ps)) => ps
    case Left(other) => fail(s"expected Invalid, got ${other.message}")
    case Right(_) => fail("expected a refusal, got a graph")

  /** Replaces one field of one row of one table. */
  private def setField(table: String, idx: Int, key: String, value: ujson.Value)(
      t: Tables
  ): Tables =
    val row = copyRow(t(table)(idx))
    row(key) = value
    t.updated(table, t(table).updated(idx, row))

  private def dropField(table: String, idx: Int, key: String)(t: Tables): Tables =
    val row = copyRow(t(table)(idx))
    row.value.remove(key)
    t.updated(table, t(table).updated(idx, row))

  private def addRow(table: String, row: ujson.Obj)(t: Tables): Tables =
    t.updated(table, t(table) :+ row)

  private def ofTable(table: String)(f: Vector[ujson.Obj] => Vector[ujson.Obj])(t: Tables): Tables =
    t.updated(table, f(t(table)))

  // ------------------------------------------------------------------ the valid graph

  test("a valid export decodes to typed nodes and relationships with the Spark IDs verbatim") {
    val g = good
    assert(
      g.nodes.size == 12 && g.edges.size == 15,
      s"${g.nodes.size} nodes, ${g.edges.size} edges"
    )
    assert(g.nodes.map(_.id).toSet == Set(
      R1,
      R2,
      R3,
      W1,
      W2,
      M11,
      M12,
      M21,
      M22,
      Venue1,
      Inst1,
      Topic1
    ))
    assert(g.nodes.count(_.nodeType == NodeType.Researcher) == 3)
    assert(g.nodes.count(_.nodeType == NodeType.AuthorMention) == 4)
    val byType = g.edges.groupBy(_.edgeType).view.mapValues(_.size).toMap
    assert(
      byType == Map(
        EdgeType.Authored -> 4,
        EdgeType.ResolvesTo -> 4,
        EdgeType.PublishedIn -> 2,
        EdgeType.HasTopic -> 2,
        EdgeType.AffiliatedWith -> 1,
        EdgeType.CoauthoredWith -> 2
      )
    )
    assert(g.rowCounts.toMap.get("nodes/researchers").contains(3L))
    assert(g.windows == Vector(WindowKey))
  }

  test("Spark's edge IDs are used verbatim: ge: for graph edges, cae: for coauthor edges") {
    val nr = neptuneRun()
    val g = decodeRun(nr).fold(e => fail(e.message), identity)
    val sparkIds = NeptuneTables.All.flatMap(spec =>
      nr.tables(spec.name).flatMap(_.value.get("edgeId")).map(_.str)
    ).toSet
    assert(g.edges.map(_.id).toSet == sparkIds)
    assert(g.edges.filter(_.edgeType == EdgeType.CoauthoredWith).forall(_.id.startsWith("cae:v1:")))
    assert(
      g.edges.filterNot(_.edgeType == EdgeType.CoauthoredWith).forall(_.id.startsWith("ge:v1:"))
    )
    assert(g.nodes.filter(_.nodeType == NodeType.Researcher).forall(_.id.startsWith("scr:v2:")))
  }

  test("a COAUTHORED_WITH edge carries count, years, window, policy and an evidence pointer") {
    val e = good.edges
      .filter(_.edgeType == EdgeType.CoauthoredWith)
      .find(_.properties("firstCollaborationYear") == Whole(2011))
      .get
    val p = e.properties
    assert(p("jointPublicationCount") == Whole(1) && p("firstCollaborationYear") == Whole(2011))
    assert(p("lastCollaborationYear") == Whole(2011))
    assert(p("windowStart") == Whole(2010) && p("windowEnd") == Whole(2014))
    assert(p("window") == Text(WindowKey) && p("policyVersion") == Text("graph-test-v1"))
    assert(p("evidenceKey") == Text(e.id), "the key into the support table is the edge ID")
    assert(
      p("evidenceTable").asInstanceOf[Text].value.endsWith("/edges/coauthor_support")
    )
    val works = ujson.read(p("representativeWorkIdsJson").asInstanceOf[Text].value).arr.map(_.str)
    assert(works.nonEmpty && works.forall(Set(W1, W2).contains))
    assert(e.fromId < e.toId, "canonical pair ordering: the edge starts at the smaller ID")
    assert(p("prov_runId").isInstanceOf[Text] && p.contains("prov_snapshot"))
  }

  test("researcher metrics become per-window Researcher properties, and only those") {
    val r1 = good.nodes.find(_.id == R1).get
    val p = r1.properties
    val w = s"m_2010_2014_"
    assert(p(w + "publicationCount") == Whole(2) && p(w + "distinctCoauthorCount") == Whole(1))
    assert(p(w + "totalCoauthorOccurrences") == Whole(2) && p(
      w + "maximumCoauthorsOnOnePaper"
    ) == Whole(1))
    assert(p(w + "averageCoauthorsPerPaper") == Real(1.0) && p(w + "weightedDegree") == Real(2.0))
    assert(p(w + "componentId").asInstanceOf[Text].value.startsWith("cmp:v1:"))
    assert(p(w + "communityId").asInstanceOf[Text].value.startsWith("cmty:v1:"))
    assert(p(w + "coreness") == Whole(1) && p(w + "metricVersion") == Text(MetricVersion))
    assert(!p.contains(w + "bridgeScore"), "an absent bridge score is absent, not defaulted")
    assert(p("displayName") == Text("Pell Ruskin") && p("prov_snapshot") == Text(Fixtures.Snapshot))
    assert(good.nodes.filter(
      _.nodeType != NodeType.Researcher
    ).forall(_.properties.keys.forall(!_.startsWith("m_"))))
  }

  test("relationship evidence stays inline but bounded, with a pointer to the full list") {
    val many = (1 to 25).map(i => s"mnt:v1:${"%032x".format(i)}").toVector
    val g = decodeEdited { t =>
      t.updated(
        "edges/affiliated_with",
        Vector(edgeRow(neptuneRunRef, EdgeType.AffiliatedWith, R1, Inst1, many))
      )
    }
    val e =
      g.fold(x => fail(x.message), identity).edges.find(_.edgeType == EdgeType.AffiliatedWith).get
    assert(
      e.properties("evidenceCount") == Whole(25) && e.properties("evidenceTruncated") == Flag(true)
    )
    assert(ujson.read(
      e.properties("evidenceIdsJson").asInstanceOf[Text].value
    ).arr.size == GraphDecodeLimits.MaxInlineEvidenceIds)
    assert(e.properties("evidenceKey") == Text(e.id))
  }

  // the edge above needs a run for its provenance; any run id works because the check is per run
  private lazy val neptuneRunRef = neptuneRun().run

  // ------------------------------------------------------------------ missing provenance, malformed rows

  test("a row without provenance is rejected, not defaulted") {
    val core = problems(decodeEdited(dropField("nodes/researchers", 0, "provenance")))
    assert(core.exists(_.contains("provenance")), core.toString)
    val local = problems(decodeEdited(dropField("nodes/works", 0, "provenance")))
    assert(local.exists(_.contains("provenance")), local.toString)
    val edge = problems(decodeEdited(dropField("edges/authored", 0, "provenance")))
    assert(edge.exists(_.contains("provenance")))
    val co = problems(decodeEdited(setField("edges/coauthor", 0, "provenance", ujson.Null)))
    assert(co.exists(_.contains("provenance")))
  }

  test("a null provenance is rejected as missing") {
    assert(problems(decodeEdited(setField("nodes/venues", 0, "provenance", ujson.Null))).nonEmpty)
    assert(problems(decodeEdited(setField(
      "metrics/researcher",
      0,
      "provenance",
      ujson.Null
    ))).nonEmpty)
  }

  test("a row with a missing column, an unknown column, or a wrongly typed column is rejected") {
    assert(problems(decodeEdited(dropField("nodes/works", 0, "title"))).exists(_.contains("title")))
    assert(problems(decodeEdited(setField(
      "nodes/works",
      0,
      "surprise",
      1
    ))).exists(_.contains("surprise")))
    assert(problems(decodeEdited(setField(
      "nodes/works",
      0,
      "year",
      "2011"
    ))).exists(_.contains("year")))
    assert(problems(decodeEdited(setField(
      "edges/authored",
      0,
      "maxConfidence",
      7
    ))).exists(_.contains("maxConfidence")))
    assert(problems(decodeEdited(setField(
      "edges/resolves_to",
      0,
      "matchOutcome",
      "MAYBE"
    ))).exists(_.contains("matchOutcome")))
    assert(problems(decodeEdited(setField("nodes/researchers", 0, "extra", 1))).nonEmpty)
    assert(problems(decodeEdited(dropField("nodes/researchers", 0, "displayName"))).nonEmpty)
  }

  test("every problem is reported together, not only the first") {
    val ps = problems(
      decodeEdited(t =>
        setField("nodes/works", 0, "title", ujson.Null)(
          setField("nodes/works", 1, "year", "x")(dropField("nodes/venues", 0, "name")(t))
        )
      )
    )
    assert(ps.size >= 3, ps.toString)
  }

  test("malformed IDs are rejected: researcher not scr:v2, work, mention, edge") {
    val orcid = problems(decodeEdited(setField(
      "nodes/researchers",
      0,
      "researcherId",
      "orcid:0000-0002-1825-0097"
    )))
    assert(orcid.exists(m => m.contains("researcherId") && m.contains("scr:v2")), orcid.toString)
    assert(problems(decodeEdited(setField(
      "nodes/works",
      0,
      "canonicalWorkId",
      "not a work"
    ))).nonEmpty)
    assert(problems(decodeEdited(setField(
      "nodes/author_mentions",
      0,
      "mentionId",
      "mnt:bad"
    ))).nonEmpty)
    assert(problems(decodeEdited(setField("edges/authored", 0, "edgeId", "ge:bad"))).nonEmpty)
  }

  test("text with a control character, or over the length bound, is rejected") {
    assert(problems(decodeEdited(setField(
      "nodes/works",
      0,
      "title",
      "bad\u0000title"
    ))).exists(_.contains("control")))
    val long = "x" * (GraphDecodeLimits.MaxTextChars + 1)
    assert(problems(decodeEdited(setField(
      "nodes/works",
      0,
      "title",
      long
    ))).exists(_.contains("longer")))
  }

  test("rows must be this run's: another run, another snapshot, or another source is rejected") {
    val other = RunIdOther
    def prov(f: ujson.Value => Unit)(t: Tables): Tables =
      val row = copyRow(t("nodes/researchers")(0))
      f(row("provenance"))
      t.updated("nodes/researchers", t("nodes/researchers").updated(0, row))
    assert(problems(decodeEdited(prov(o => o("runId") = other))).exists(_.contains("runId")))
    assert(
      problems(decodeEdited(prov(o => o("snapshot") = "2020-01-01"))).exists(_.contains("snapshot"))
    )
    assert(
      problems(
        decodeEdited(prov(o => o("sourceDataset") = "dblp"))
      ).exists(_.contains("sourceDataset"))
    )
    assert(problems(decodeEdited(setField("nodes/works", 0, "provenance", ujson.Obj()))).nonEmpty)
  }

  private lazy val RunIdOther = scholarchain.core.ids.RunId.of(Fixtures.runManifest(attempt = 7))

  test("a table whose row count differs from the manifest is rejected") {
    val nr = neptuneRun()
    val short = nr.rows.withTable("nodes/venues", Vector.empty)
    val ps = problems(decodeRun(nr, short))
    assert(ps.exists(m => m.contains("nodes/venues") && m.contains("manifest says")), ps.toString)
  }

  test("a table the source does not hold is a NotFound, not a partial load") {
    val nr = neptuneRun()
    decodeRun(nr, nr.rows.without("edges/coauthor")) match
      case Left(_: StorageError.NotFound) => succeed
      case other => fail(s"wrong result: $other")
  }

  // ------------------------------------------------------------------ duplicate IDs

  test("a duplicate node ID is rejected, also across two node tables") {
    val dupResearcher = problems(decodeEdited(ofTable("nodes/researchers")(rs => rs :+ rs.head)))
    assert(dupResearcher.exists(_.contains("more than once")), dupResearcher.toString)
    // a Topic whose ID is the Institution's ID: valid for its own table, a duplicate across tables
    val clash = copyRow(topicRow())
    clash("topicId") = Inst1
    val across = problems(decodeEdited(addRow("nodes/topics", clash)))
    assert(across.exists(_.contains("more than once")), across.toString)
  }

  test("a duplicate relationship ID is rejected") {
    val ps = problems(decodeEdited(ofTable("edges/authored")(es => es :+ es.head)))
    assert(ps.exists(_.contains("more than once")), ps.toString)
    val co = problems(decodeEdited(ofTable("edges/coauthor")(es => es :+ es.head)))
    assert(co.exists(_.contains("more than once")), co.toString)
  }

  // ------------------------------------------------------------------ relationship endpoints

  test("a relationship whose endpoint is not a loaded node of the right type is rejected") {
    val unknownWork = "dblp:journals/sc/Gone99"
    val ps = problems(
      decodeEdited(
        addRow(
          "edges/published_in",
          edgeRow(neptuneRunRef, EdgeType.PublishedIn, unknownWork, Venue1, Vector(unknownWork))
        )
      )
    )
    assert(ps.exists(m => m.contains("PUBLISHED_IN") && m.contains("start")), ps.toString)
    val wrongType = problems(
      decodeEdited(
        addRow(
          "edges/has_topic",
          edgeRow(neptuneRunRef, EdgeType.HasTopic, W1, Venue1, Vector(W1))
        )
      )
    )
    assert(wrongType.exists(m => m.contains("HAS_TOPIC") && m.contains("end")), wrongType.toString)
  }

  // ------------------------------------------------------------------ COAUTHORED_WITH validation

  test("a coauthor edge whose endpoint is not a loaded Researcher node is rejected") {
    val stranger = {
      val m =
        scholarchain.core.ids.MentionId.of("dblp:journals/sc/Zeta13", 1).fold(identity, identity)
      scholarchain.core.ids.ResearcherId.unlinked(IdentityPolicy, m).fold(identity, identity)
    }
    val ps = problems(
      decodeEdited(
        ofTable("edges/coauthor")(es =>
          es :+ coauthorRow(
            neptuneRunRef,
            R1,
            stranger,
            Vector(W1),
            count = 1,
            first = 2011,
            last = 2011
          )
        )
      )
    )
    assert(
      ps.exists(m => m.contains("COAUTHORED_WITH") && m.contains("not a loaded Researcher")),
      ps.toString
    )
  }

  test("a coauthor edge with a non-canonical order, a self pair, or a forged ID is rejected") {
    val self = problems(
      decodeEdited(t =>
        setField("edges/coauthor", 0, "researcherB", t("edges/coauthor")(0)("researcherA").str)(
          t
        )
      )
    )
    assert(self.nonEmpty, "researcherA == researcherB is a self-pair")
    val order = problems(
      decodeEdited(t =>
        setField("edges/coauthor", 0, "researcherB", t("edges/coauthor")(0)("researcherA").str)(
          setField("edges/coauthor", 0, "researcherA", t("edges/coauthor")(0)("researcherB").str)(t)
        )
      )
    )
    assert(
      order.exists(m => m.contains("InvalidPairOrder") || m.contains("canonically")),
      order.toString
    )
    val forged =
      problems(decodeEdited(setField("edges/coauthor", 0, "edgeId", "cae:v1:" + "0" * 32)))
    assert(forged.nonEmpty)
  }

  test("a coauthor edge with first > last, zero count, or years outside the window is rejected") {
    assert(problems(decodeEdited(setField(
      "edges/coauthor",
      0,
      "firstCollaborationYear",
      2013
    ))).nonEmpty)
    assert(problems(decodeEdited(setField(
      "edges/coauthor",
      0,
      "jointPublicationCount",
      0
    ))).nonEmpty)
    assert(problems(decodeEdited(setField(
      "edges/coauthor",
      0,
      "lastCollaborationYear",
      2030
    ))).nonEmpty)
  }

  test(
    "a coauthor edge without evidence, or with evidence that is not a loaded Work, is rejected"
  ) {
    val none =
      problems(decodeEdited(setField("edges/coauthor", 0, "representativeWorkIds", ujson.Arr())))
    assert(
      none.exists(m => m.contains("supporting work") || m.contains("representativeWorkIds")),
      none.toString
    )
    val missing = problems(
      decodeEdited(setField(
        "edges/coauthor",
        0,
        "representativeWorkIds",
        ujson.Arr("dblp:journals/sc/Gone99")
      ))
    )
    assert(
      missing.exists(m => m.contains("evidence work") && m.contains("not loaded Work")),
      missing.toString
    )
    val nullEvidence =
      problems(decodeEdited(dropField("edges/coauthor", 0, "representativeWorkIds")))
    assert(nullEvidence.nonEmpty)
  }

  test("a coauthor edge whose windowKey disagrees with its window is rejected") {
    val ps = problems(decodeEdited(setField("edges/coauthor", 0, "windowKey", "1999-2000")))
    assert(ps.exists(_.contains("windowKey")), ps.toString)
    assert(problems(decodeEdited(dropField(
      "edges/coauthor",
      0,
      "windowKey"
    ))).exists(_.contains("windowKey")))
  }

  // ------------------------------------------------------------------ metrics

  test("a metrics row for a researcher that is not loaded is rejected") {
    val stranger = scholarchain.core.ids.ResearcherId
      .unlinked(
        IdentityPolicy,
        scholarchain.core.ids.MentionId.of("dblp:journals/sc/Zeta13", 1).fold(identity, identity)
      )
      .fold(identity, identity)
    val ps = problems(
      decodeEdited(ofTable("metrics/researcher")(ms => ms :+ metricsRow(neptuneRunRef, stranger)))
    )
    assert(ps.exists(_.contains("not a loaded Researcher")), ps.toString)
  }

  test("two metrics rows for the same researcher and window are rejected") {
    val ps = problems(decodeEdited(ofTable("metrics/researcher")(ms => ms :+ ms.head)))
    assert(ps.exists(_.contains("repeat")), ps.toString)
  }

  test("more metric windows than the bound are rejected") {
    val ps = problems(
      decodeEdited { t =>
        val rows = (0 to GraphDecodeLimits.MaxMetricWindows).toVector.map { i =>
          val row = copyRow(t("metrics/researcher")(0))
          // a metrics row of another window: change the window and its key, nothing else
          row("window") = ujson.Obj("startYear" -> (1980 + i), "endYear" -> (1980 + i))
          row("windowKey") = s"${1980 + i}-${1980 + i}"
          row
        }
        t.updated("metrics/researcher", rows)
      }
    )
    assert(ps.exists(m => m.contains("windows") || m.contains("limit")), ps.toString)
  }

  test("a metrics windowKey that disagrees with its window is rejected") {
    assert(problems(decodeEdited(setField(
      "metrics/researcher",
      0,
      "windowKey",
      "2000-2001"
    ))).exists(_.contains("windowKey")))
  }

  // ------------------------------------------------------------------ messages

  test("values from rows are shown in problems only as printable ASCII") {
    val ps = problems(
      decodeEdited(setField("edges/authored", 0, "edgeId", "ge:v1:\u202Ebidi\u0007"))
    )
    val message = StorageError.Invalid("tables", ps).message
    assert(message.forall(c => c >= 0x20 && c <= 0x7e), message)
  }
