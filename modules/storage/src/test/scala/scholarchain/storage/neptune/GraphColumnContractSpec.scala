package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.neptune.ColumnDisposition.*
import scholarchain.storage.neptune.NeptuneFixtures.*

/** The column contract between Spark's `neptune` tables and the graph (D-31): it covers the 13
  * loaded tables, every column has one disposition, the names are consistent, the fixtures carry
  * exactly the contract's columns, and the gate refuses what the contract does not allow.
  */
class GraphColumnContractSpec extends AnyFunSuite:

  private val loaded = NeptuneTables.All.filter(_.loaded)
  private lazy val tables: Tables = neptuneRun().tables

  // ------------------------------------------------------------------ the contract itself

  test("there is one contract per loaded table, in manifest order, and none for the others") {
    assert(GraphColumnContract.All.map(_.spec) == loaded)
    assert(loaded.size == 13)
    NeptuneTables.All.filterNot(_.loaded).foreach(s =>
      assert(GraphColumnContract.get(s.name).isEmpty, s.name)
    )
    intercept[IllegalArgumentException](GraphColumnContract.columns("components/members"))
    assert(GraphColumnContract.columns("nodes/researchers").head == "researcherId")
  }

  test("the contract lists 128 columns, with Spark's per-table counts") {
    val counts = GraphColumnContract.All.map(t => t.name -> t.columns.size)
    assert(
      counts == Vector(
        "nodes/researchers" -> 12,
        "nodes/works" -> 17,
        "nodes/author_mentions" -> 16,
        "nodes/venues" -> 4,
        "nodes/institutions" -> 5,
        "nodes/topics" -> 3,
        "edges/authored" -> 8,
        "edges/resolves_to" -> 9,
        "edges/published_in" -> 6,
        "edges/has_topic" -> 6,
        "edges/affiliated_with" -> 6,
        "edges/coauthor" -> 11,
        "metrics/researcher" -> 25
      )
    )
    assert(counts.map(_._2).sum == 128)
  }

  test("every column is classified once: unique names, and the ID and endpoint columns match") {
    GraphColumnContract.All.foreach { t =>
      assert(t.columns.distinct == t.columns, s"${t.name}: a column is listed twice")
      assert(
        t.rules.collect { case ColumnRule(c, Id, _, _) => c } == Vector(t.spec.idColumn),
        t.name
      )
      val endpoints = t.rules.collect { case ColumnRule(c, Endpoint, _, _) => c }
      assert(endpoints == t.spec.fromColumn.toVector ++ t.spec.toColumn.toVector, t.name)
    }
  }

  test("Ignore and Validated need a reason; a stored property needs a valid name") {
    intercept[IllegalArgumentException](Ignore(""))
    intercept[IllegalArgumentException](Ignore("  "))
    intercept[IllegalArgumentException](Validated(""))
    intercept[IllegalArgumentException](Store("bad name", PropKind.Text))
    intercept[IllegalArgumentException](Store("ok", PropKind.Text, Vector("also,bad")))
    GraphColumnContract.All.flatMap(_.rules).foreach(_.disposition match
      case Ignore(r) => assert(r.trim.length > 10, "a reason says something")
      case Validated(r) => assert(r.trim.length > 10, "a reason says something")
      case _ => ())
  }

  test("stored property names are unique within a table and per node label") {
    GraphColumnContract.All.foreach { t =>
      assert(t.storedProperties.distinct == t.storedProperties, s"${t.name}: ${t.storedProperties}")
    }
    // a Researcher node holds its own table's properties and the metrics, prefixed per window
    val researcher = GraphColumnContract.Researchers.storedProperties
    val metrics = GraphColumnContract.ResearcherMetrics.storedProperties.map("m_2010_2014_" + _)
    assert((researcher ++ metrics).distinct.size == researcher.size + metrics.size)
    // each node label has one table, except Researcher (two) which was checked above
    val labels = GraphColumnContract.All.filter(_.spec.isNode).map(_.spec.label)
    assert(labels.distinct == labels)
  }

  test("no stored property clashes with prov_*, m_* or evidence*") {
    GraphColumnContract.All.foreach { t =>
      t.rules.foreach { rule =>
        val isProvenance = rule.column == "provenance"
        val isEvidence = rule.column == "evidenceIds"
        rule.stored.foreach { s =>
          if !isProvenance then
            s.properties.foreach(p =>
              assert(!p.startsWith("prov_"), s"${t.name}.${rule.column} -> $p")
            )
          s.properties.foreach(p =>
            assert(!p.startsWith("m_"), s"${t.name}.${rule.column} -> $p")
          )
          if !isEvidence then
            s.properties.foreach(p =>
              assert(!p.startsWith("evidence"), s"${t.name}.${rule.column} -> $p")
            )
        }
      }
      // loader properties come from no column: the evidence pointer of a relationship table, and
      // the per-window present list of the metrics table (D-32)
      t.loaderProperties.foreach(p =>
        assert(
          (p.startsWith("evidence") && t.spec.isEdge) ||
            (p == GraphColumnContract.PresentOptionalProperty && t.windowed) ||
            (p == GraphColumnContract.RunIdProperty && t.windowed),
          s"${t.name}: $p"
        )
      )
    }
    val provenanceRules = GraphColumnContract.All.flatMap(_.rules).filter(_.column == "provenance")
    provenanceRules.flatMap(_.stored).foreach(s =>
      assert(s.properties.forall(p => p.startsWith("prov_") || p == "policyVersion"))
    )
    assert(GraphColumnContract.ProvenanceProperties.forall(_.startsWith("prov_")))
  }

  test("the 21 columns the pin found refused are classified: 12 stored and 9 ignored") {
    def d(table: TableColumns, column: String) = table.rule(column).get.disposition
    val stored = Vector(
      GraphColumnContract.Researchers -> "mentionCount",
      GraphColumnContract.Researchers -> "identityStatus",
      GraphColumnContract.Researchers -> "sourceDatasets",
      GraphColumnContract.AuthorMentions -> "workSource"
    ) ++ Vector(
      "componentSize",
      "inLargestComponent",
      "communitySize",
      "crossCommunityDegree",
      "crossCommunityWeight",
      "otherCommunitiesConnected",
      "maximumTeamWorkCount",
      "oversizeWorkCount"
    ).map(GraphColumnContract.ResearcherMetrics -> _)
    assert(stored.size == 12)
    stored.foreach((t, c) => assert(d(t, c).isInstanceOf[Store], s"${t.name}.$c"))
    val ignored = Vector(
      GraphColumnContract.Researchers -> "anchorKind",
      GraphColumnContract.Researchers -> "anchorKey",
      GraphColumnContract.Researchers -> "mentionIds"
    ) ++ Vector(
      "mentionSource",
      "researcherId",
      "clusterSize",
      "resolutionStatus",
      "matchOutcome",
      "confidence"
    ).map(GraphColumnContract.AuthorMentions -> _)
    assert(ignored.size == 9)
    ignored.foreach((t, c) => assert(d(t, c).isInstanceOf[Ignore], s"${t.name}.$c"))
    // D2 and D3
    assert(d(GraphColumnContract.Works, "sourceDatasets") == Store(
      "sourceDatasetsJson",
      PropKind.Text
    ))
    assert(
      d(GraphColumnContract.ResearcherMetrics, "maximumTeamWorkIds") ==
        Store("maximumTeamWorkIdsJson", PropKind.Text)
    )
    // D1 and D4
    assert(d(GraphColumnContract.AuthorMentions, "affiliationIds").isInstanceOf[Ignore])
  }

  test("a windowed table has 23 per-window properties: 18 always present and 5 optional") {
    val m = GraphColumnContract.ResearcherMetrics
    // 21 from columns, and the present list and the window's run ID the loader adds
    assert(m.windowed && m.storedProperties.size == 23)
    assert(m.loaderProperties == Vector("presentOptionalJson", "runId"))
    assert(GraphColumnContract.RunIdProperty == "runId")
    // the run ID is a loader property, not a Spark column
    assert(!m.columns.contains("runId") && !m.rules.exists(
      _.stored.exists(_.properties.contains("runId"))
    ))
    val optional = m.rules.filter(r => r.stored.nonEmpty && r.nullable).map(_.column)
    assert(optional.toSet == Set(
      "communityId",
      "bridgeScore",
      "bridgeMethod",
      "coreness",
      "communitySize"
    ))
    // the present list names exactly those five, sorted, and is not itself optional
    assert(GraphColumnContract.OptionalWindowMetrics.toSet == optional.toSet)
    assert(GraphColumnContract.OptionalWindowMetrics == optional.sorted)
    assert(!optional.contains("presentOptionalJson"))
  }

  test("the identity status set is closed at six values and the resolution set at five") {
    assert(GraphColumnContract.IdentityStatuses.size == 6)
    assert(GraphColumnContract.IdentityStatuses.toSet.size == 6)
    assert(GraphColumnContract.ResolutionStatuses.size == 5)
    assert(
      GraphColumnContract.ResolutionStatuses.subsetOf(GraphColumnContract.IdentityStatuses.toSet)
    )
  }

  test("sourceDatasets are one to SourceType.values.size sorted, distinct, known dataset names") {
    val check = GraphColumnContract.checkSourceDatasets
    val every = scholarchain.core.model.SourceType.values.map(_.wire).sorted.toVector
    assert(GraphColumnContract.MaxSourceDatasets == every.size)
    assert(check(Vector("dblp")).isEmpty)
    assert(check(Vector("dblp", "openalex")).isEmpty)
    assert(check(Vector.empty).exists(_.contains("at least one")))
    assert(check(Vector("openalex", "dblp")).exists(_.contains("sorted")))
    assert(check(Vector("dblp", "dblp")).exists(_.contains("sorted")))
    assert(check(Vector("dblp", "bogus")).exists(_.contains("unknown")))
    // one of each dataset is the most there can be (D-32 item 2: the cap is the enum, not a literal)
    assert(check(every).isEmpty)
    val over = check(every :+ every.last)
    assert(
      over.exists(m => m.contains("limit") && m.contains(s"limit of ${every.size}")),
      over.toString
    )
    assert(GraphColumnContract.sourceDatasetsJson(Vector(
      "dblp",
      "openalex"
    )) == """["dblp","openalex"]""")
  }

  // ------------------------------------------------------------------ the fixtures follow the contract

  test("the fixture rows carry exactly the contract's columns, for every loaded table") {
    GraphColumnContract.All.foreach { t =>
      val rows = tables(t.name)
      assert(rows.nonEmpty, s"${t.name}: the fixture has no rows")
      rows.foreach(r => assert(r.value.keySet == t.columnSet, s"${t.name}: ${r.value.keySet}"))
    }
  }

  test("every fixture row passes the gate") {
    GraphColumnContract.All.foreach { t =>
      tables(t.name).zipWithIndex.foreach((r, i) =>
        assert(GraphColumnContract.gate(t, r, s"${t.name}[$i]").isEmpty, t.name)
      )
    }
  }

  // ------------------------------------------------------------------ the gate

  test("the gate refuses an unlisted column, in every table") {
    GraphColumnContract.All.foreach { t =>
      val row = copyRow(tables(t.name).head)
      row("surprise") = 1
      val ps = GraphColumnContract.gate(t, row, s"${t.name}[0]")
      assert(
        ps.size == 1 && ps.head.contains("surprise") && ps.head.contains("unknown column"),
        ps.toString
      )
    }
  }

  test("the gate refuses a missing column, nullable or not, and a null in a non-nullable column") {
    GraphColumnContract.All.foreach { t =>
      t.rules.foreach { rule =>
        val missing = copyRow(tables(t.name).head)
        missing.value.remove(rule.column)
        val m = GraphColumnContract.gate(t, missing, "r")
        assert(m == Vector(s"r.${rule.column}: is missing"), s"${t.name}.${rule.column}: $m")

        val nulled = copyRow(tables(t.name).head)
        nulled(rule.column) = ujson.Null
        val n = GraphColumnContract.gate(t, nulled, "r")
        if rule.nullable then assert(n.isEmpty, s"${t.name}.${rule.column} may be null: $n")
        else
          assert(
            n == Vector(s"r.${rule.column}: must not be null"),
            s"${t.name}.${rule.column}: $n"
          )
      }
    }
  }

  test(
    "the gate reports every problem of a row, and coreRow keeps only the core record's columns"
  ) {
    val t = GraphColumnContract.Researchers
    val row = copyRow(tables(t.name).head)
    row("surprise") = 1
    row.value.remove("displayName")
    row("identityStatus") = ujson.Null
    assert(GraphColumnContract.gate(t, row, "r").size == 3)
    val core = GraphColumnContract.coreRow(t, tables(t.name).head)
    assert(
      core.value.keySet == Set(
        "researcherId",
        "displayName",
        "nameVariants",
        "externalIds",
        "identityPolicyVersion",
        "provenance"
      )
    )
    val metricsCore = GraphColumnContract.coreRow(
      GraphColumnContract.ResearcherMetrics,
      tables("metrics/researcher").head
    )
    assert(!metricsCore.value.contains("windowKey") && !metricsCore.value.contains("componentSize"))
    assert(metricsCore.value.contains("maximumTeamWorkIds") && metricsCore.value.contains("window"))
  }
