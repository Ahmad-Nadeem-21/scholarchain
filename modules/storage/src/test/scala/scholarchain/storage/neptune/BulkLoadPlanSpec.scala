package scholarchain.storage.neptune

import scala.collection.immutable.SortedMap

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.Fixtures
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.NeptuneFixtures.*
import scholarchain.storage.neptune.PropValue.*
import scholarchain.storage.s3.S3Location

/** The bulk-load file plan, the property model, and the content hashes. */
class BulkLoadPlanSpec extends AnyFunSuite:

  private def ok[A](e: Either[StorageError, A]): A =
    e.fold(x => fail(s"unexpected error: ${x.message}"), identity)

  private val Prefix = "s3://sc-test-artifacts/graph/env=dev/scope=bounded/run=r/neptune-bulk"

  private def graph(nr: NeptuneRun = neptuneRun()): DecodedGraph =
    ok(
      new GraphRunDecoder(nr.run.runId, Fixtures.Snapshot).decode(
        ok(NeptuneManifestReader.parse(ujson.write(manifestJson(nr.run, nr.tables)))),
        ok(S3Location.parse(nr.run.outputRoot)),
        nr.rows
      )
    )

  private def fullBatch(g: DecodedGraph = graph()): GraphWriteBatch =
    ok(GraphDelta.compute(GraphInventory.Empty, g)).batch

  private def props(entries: (String, PropValue)*) = ok(GraphProps.of(entries))

  test("one node file per label and one relationship file per type, with the openCypher headers") {
    val plan = ok(BulkLoadPlan.of("run:v1:x", Prefix, fullBatch()))
    val keys = plan.files.map(_.relativeKey).toSet
    assert(
      keys == Set(
        "nodes/AuthorMention/part-00000.csv",
        "nodes/Institution/part-00000.csv",
        "nodes/Researcher/part-00000.csv",
        "nodes/Topic/part-00000.csv",
        "nodes/Venue/part-00000.csv",
        "nodes/Work/part-00000.csv",
        "relationships/AFFILIATED_WITH/part-00000.csv",
        "relationships/AUTHORED/part-00000.csv",
        "relationships/COAUTHORED_WITH/part-00000.csv",
        "relationships/HAS_TOPIC/part-00000.csv",
        "relationships/PUBLISHED_IN/part-00000.csv",
        "relationships/RESOLVES_TO/part-00000.csv"
      )
    )
    assert(plan.nodeRows == 12 && plan.relationshipRows == 15)
    val researchers = plan.files.find(_.label == "Researcher").get
    val header = researchers.content.linesIterator.next()
    assert(header.startsWith(":ID,:LABEL,displayName:String,"), header)
    assert(header.contains("m_2010_2014_publicationCount:Long") && header.contains(
      "m_2010_2014_weightedDegree:Double"
    ))
    val first = researchers.content.linesIterator.drop(1).next()
    assert(first.startsWith("scr:v2:") && first.contains(",Researcher,"))
    val edges = plan.files.find(_.label == "COAUTHORED_WITH").get
    val eh = edges.content.linesIterator.next()
    assert(eh.startsWith(":ID,:START_ID,:END_ID,:TYPE,evidenceKey:String,"), eh)
    assert(eh.contains("jointPublicationCount:Long") && eh.contains("firstCollaborationYear:Long"))
    assert(eh.contains("window:String") && eh.contains("evidenceKey:String"))
    val er = edges.content.linesIterator.drop(1).next()
    assert(er.startsWith("cae:v1:") && er.contains(",COAUTHORED_WITH,"))
  }

  test("the relationship file carries the Spark edge ID, the endpoints and the type verbatim") {
    val g = graph()
    val plan = ok(BulkLoadPlan.of("run:v1:x", Prefix, fullBatch(g)))
    val coauthor = g.edges.filter(_.edgeType == EdgeType.CoauthoredWith).sortBy(_.id)
    val rows =
      plan.files.find(_.label == "COAUTHORED_WITH").get.content.linesIterator.drop(1).toVector
    assert(rows.size == 2)
    coauthor.zip(rows).foreach { (e, line) =>
      assert(line.startsWith(s"${e.id},${e.fromId},${e.toId},COAUTHORED_WITH,"), line)
    }
  }

  test("the request follows the Neptune loader reference: opencypher, user edge IDs, bounded") {
    val r = ok(BulkLoadPlan.of("run:v1:x", Prefix, fullBatch())).request
    assert(r.format == "opencypher" && r.userProvidedEdgeIds && r.source == Prefix)
    assert(r.updateSingleCardinalityProperties && r.failOnError)
    assert(r.mode == "NEW" && r.parallelism == "MEDIUM" && !r.queueRequest)
  }

  test("CSV fields with a comma, a quote or a line break are quoted and quotes are doubled") {
    assert(BulkLoadPlan.csvField("plain") == "plain")
    assert(BulkLoadPlan.csvField("a,b") == "\"a,b\"")
    assert(BulkLoadPlan.csvField("say \"hi\"") == "\"say \"\"hi\"\"\"")
    assert(BulkLoadPlan.csvField("line1\nline2") == "\"line1\nline2\"")
    assert(BulkLoadPlan.csvField(" padded") == "\" padded\"")
    val node =
      GraphNodeRecord(NodeType.Topic, "openalex:T1", props("name" -> Text("Graphs, \"big\" ones")))
    val plan = ok(BulkLoadPlan.of("run:v1:x", Prefix, GraphWriteBatch(Vector(node), Vector.empty)))
    assert(
      plan.files.head.content == ":ID,:LABEL,name:String\nopenalex:T1,Topic,\"Graphs, \"\"big\"\" ones\"\n"
    )
  }

  test("a node missing a property that another has gets an empty cell, not a default") {
    val a = GraphNodeRecord(
      NodeType.Venue,
      "dblp-venue:a",
      props("name" -> Text("A"), "venueType" -> Text("journal"))
    )
    val b = GraphNodeRecord(NodeType.Venue, "dblp-venue:b", props("name" -> Text("B")))
    val plan = ok(BulkLoadPlan.of("r", Prefix, GraphWriteBatch(Vector(b, a), Vector.empty)))
    assert(
      plan.files.head.content == ":ID,:LABEL,name:String,venueType:String\ndblp-venue:a,Venue,A,journal\ndblp-venue:b,Venue,B,\n"
    )
  }

  test("files are split at the row bound and records are sorted by ID") {
    val ns = (1 to 5).toVector.map(i =>
      GraphNodeRecord(NodeType.Topic, s"openalex:T$i", props("name" -> Text(s"t$i")))
    )
    val plan =
      ok(BulkLoadPlan.of("r", Prefix, GraphWriteBatch(ns.reverse, Vector.empty), rowsPerFile = 2))
    assert(plan.files.map(_.relativeKey) == Vector(
      "nodes/Topic/part-00000.csv",
      "nodes/Topic/part-00001.csv",
      "nodes/Topic/part-00002.csv"
    ))
    assert(plan.files.map(_.rows) == Vector(2, 2, 1))
    assert(plan.files.head.content.linesIterator.drop(1).next().startsWith("openalex:T1,"))
    assert(BulkLoadPlan.of("r", Prefix, GraphWriteBatch(ns, Vector.empty), rowsPerFile = 0).isLeft)
  }

  test("the plan does not depend on the input order") {
    val b = fullBatch()
    val shuffled = GraphWriteBatch(b.nodes.reverse, b.edges.reverse)
    val x = ok(BulkLoadPlan.of("r", Prefix, b))
    val y = ok(BulkLoadPlan.of("r", Prefix, shuffled))
    assert(x.files.map(f => f.relativeKey -> f.contentHash) == y.files.map(f =>
      f.relativeKey -> f.contentHash
    ))
  }

  test("a property with two value types inside one label is refused") {
    val a = GraphNodeRecord(NodeType.Topic, "openalex:T1", props("n" -> Whole(1)))
    val b = GraphNodeRecord(NodeType.Topic, "openalex:T2", props("n" -> Text("x")))
    assert(BulkLoadPlan.of("r", Prefix, GraphWriteBatch(Vector(a, b), Vector.empty)).isLeft)
  }

  test("an empty delta gives an empty plan") {
    val plan = ok(BulkLoadPlan.of("r", Prefix, GraphWriteBatch(Vector.empty, Vector.empty)))
    assert(plan.isEmpty && plan.nodeRows == 0)
  }

  test("the plan's JSON lists the files with hashes and no bodies") {
    val json = ok(BulkLoadPlan.of("run:v1:x", Prefix, fullBatch())).toJson
    assert(json("planVersion").str == "neptune-bulk-load-plan-v1" && json("files").arr.size == 12)
    assert(json("files")(0)("contentHash").str.startsWith("sha256:"))
    assert(!ujson.write(json).contains(":START_ID"), "file bodies are not in the plan JSON")
    assert(json("request")("format").str == "opencypher")
  }

  test("property names must be safe column headers, and a duplicate name is refused") {
    assert(
      GraphProps.isValidName("m_2010_2014_publicationCount") && GraphProps.isValidName("prov_runId")
    )
    List("has space", "a,b", "a:b", "9lead", "", "a\nb", "xéy").foreach(n =>
      assert(!GraphProps.isValidName(n), n)
    )
    assert(GraphProps.of(Seq("a b" -> Text("x"))).isLeft)
    assert(GraphProps.of(Seq("a" -> Text("x"), "a" -> Text("y"))).isLeft)
    assert(GraphProps.of(Seq(
      "b" -> Whole(1),
      "a" -> Flag(true)
    )).map(_.keys.toVector) == Right(Vector("a", "b")))
  }

  test("content hashes change with any property, type or endpoint, and not with property order") {
    val n1 =
      GraphNodeRecord(NodeType.Topic, "openalex:T1", props("a" -> Text("x"), "b" -> Whole(1)))
    val n2 =
      GraphNodeRecord(NodeType.Topic, "openalex:T1", props("b" -> Whole(1), "a" -> Text("x")))
    assert(n1.contentHash == n2.contentHash && n1.contentHash.startsWith("sha256:"))
    assert(n1.contentHash != n1.copy(properties =
      props("a" -> Text("y"), "b" -> Whole(1))
    ).contentHash)
    assert(n1.contentHash != n1.copy(properties =
      props("a" -> Text("x"), "b" -> Real(1.0))
    ).contentHash)
    assert(n1.contentHash != n1.copy(nodeType = NodeType.Venue).contentHash)
    val e =
      GraphEdgeRecord(EdgeType.HasTopic, "ge:v1:" + "1" * 32, W1, "openalex:T1", SortedMap.empty)
    assert(e.contentHash != e.copy(toId = "openalex:T2").contentHash)
    assert(e.contentHash != e.copy(edgeType = EdgeType.PublishedIn).contentHash)
    assert(n1.contentHash != e.contentHash)
  }

  test("the inventory digest does not depend on order and changes with any hash") {
    val a = InventoryNode(NodeType.Topic, "sha256:a")
    val b = InventoryNode(NodeType.Venue, "sha256:b")
    val i1 = GraphInventory(Map("x" -> a, "y" -> b), Map.empty)
    val i2 = GraphInventory(Map("y" -> b, "x" -> a), Map.empty)
    assert(InventoryDigest.of(i1) == InventoryDigest.of(i2))
    assert(InventoryDigest.of(i1) != InventoryDigest.of(GraphInventory(
      Map("x" -> a, "y" -> b.copy(contentHash = "sha256:c")),
      Map.empty
    )))
  }
