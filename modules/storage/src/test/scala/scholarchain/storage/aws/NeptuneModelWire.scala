package scholarchain.storage.aws

import scala.collection.immutable.SortedMap
import scala.collection.mutable.ArrayBuffer
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.awscore.exception.{AwsErrorDetails, AwsServiceException}
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  ExecuteOpenCypherQueryResponse,
  GetLoaderJobStatusRequest,
  GetLoaderJobStatusResponse,
  NeptunedataException,
  StartLoaderJobRequest,
  StartLoaderJobResponse
}

import scholarchain.core.config.DeploymentEnvironment
import scholarchain.core.model.{EdgeType, NodeType, RunScope}
import scholarchain.storage.neptune.*
import scholarchain.storage.neptune.read.*
import scholarchain.storage.s3.{ObjectStore, S3Location}

/** An exception as the Neptune data API would raise it. The message is a marker (`SECRET-DETAIL`)
  * that the adapter must never echo.
  */
object NeptuneErrors:
  def service(status: Int, code: String): AwsServiceException =
    NeptunedataException
      .builder()
      .statusCode(status)
      .message("SECRET-DETAIL")
      .awsErrorDetails(
        AwsErrorDetails.builder().errorCode(code).errorMessage("SECRET-DETAIL").serviceName(
          "neptune-db"
        ).build()
      )
      .build()

/** Document builders for model results (a whole number keeps its text `2`, a double `2.0`). */
object Docs:
  def ofJson(v: ujson.Value): Document = v match
    case ujson.Str(s) => Document.fromString(s)
    case ujson.Bool(b) => Document.fromBoolean(b)
    case ujson.Null => Document.fromNull()
    case ujson.Num(d) =>
      if d == d.toLong.toDouble && math.abs(d) < 9e15 then Document.fromNumber(d.toLong)
      else Document.fromNumber(d)
    case ujson.Arr(xs) => Document.fromList(xs.toVector.map(ofJson).asJava)
    case ujson.Obj(m) => Document.fromMap(m.toMap.view.mapValues(ofJson).toMap.asJava)

  def ofProp(p: PropValue): Document = p match
    case PropValue.Text(s) => Document.fromString(s)
    case PropValue.Whole(n) => Document.fromNumber(n)
    case PropValue.Real(d) => Document.fromNumber(d)
    case PropValue.Flag(b) => Document.fromBoolean(b)

  def map(entries: (String, Document)*): Document = Document.fromMap(entries.toMap.asJava)

  def props(p: SortedMap[String, PropValue]): Document =
    Document.fromMap(p.toMap.view.mapValues(ofProp).toMap.asJava)

/** A model of the Neptune data API behind the wire seam, over the in-memory graph. It is what lets
  * the READ contract and the WRITE contract run against the real adapter code with no network.
  *
  * It answers the CLOSED set of statements the adapters send, recognised by their exact constant
  * text, and applies their parameters:
  *   - the read templates: rebuilt as [[RenderedQuery]] and answered by the in-memory executor;
  *   - the scope claim, the first pointer (create if absent) and the pointer compare-and-set (the
  *     generation in `$expectedGeneration` is compared here, so a wrong parameter shows);
  *   - the inventory pages and the lookups;
  *   - `StartLoaderJob`: reads the staged CSV files under `source` and merges them into the graph
  *     (an empty cell is an absent property, the documented loader behaviour, Q1) and
  *     `GetLoaderJobStatus` replays `statuses`, then `LOAD_COMPLETED`.
  * An unknown statement is refused with a 400, so a statement that is not in the closed set fails
  * the test. It models documented behaviour; whether Neptune agrees is for the live spec.
  *
  * Test hooks: `failNext(n)` makes the next `n` calls of any kind raise a transient service error
  * first; `beforeStatement` runs before each openCypher statement is answered (to move the pointer
  * under the adapter's feet); `statements` and `loaderStarts` record what was sent.
  */
final class NeptuneModelWire(
    val graph: InMemoryGraphTarget,
    objects: ObjectStore,
    var emptyCellIsAbsent: Boolean = true
) extends NeptuneLoaderWire:

  private val lock = new Object
  private var faults = 0
  private var nextLoad = 0
  val statements = ArrayBuffer.empty[(String, ujson.Obj)]
  val loaderStarts = ArrayBuffer.empty[StartLoaderJobRequest]
  val requests = ArrayBuffer.empty[ExecuteOpenCypherQueryRequest]
  var statuses: List[String] = Nil
  var statusFailures: Int = 0
  var beforeStatement: (String, ujson.Obj) => Unit = (_, _) => ()
  var afterStatement: (String, ujson.Obj) => Unit = (_, _) => ()
  var failLoad: Boolean = false
  var statusCalls: Int = 0
  var startError: Option[RuntimeException] = None

  private val exec = new InMemoryGraphQueryExecutor(
    graph,
    new ReadOnlyGraphConnection(
      GraphEndpoint.parse("graph.example.internal:8182").toOption.get,
      ReaderCredential(
        CredentialRef.parse("arn:aws:iam::123456789012:role/scholarchain-test-read").toOption.get
      )
    )
  )

  def failNext(n: Int): Unit = lock.synchronized { faults = n }

  def queryCalls: Int = lock.synchronized(statements.size)

  private def fault(): Unit = lock.synchronized {
    if faults > 0 then
      faults -= 1
      throw NeptuneErrors.service(500, "ConcurrentModificationException")
  }

  private def response(rows: Vector[Document]): ExecuteOpenCypherQueryResponse =
    ExecuteOpenCypherQueryResponse.builder().results(Document.fromList(rows.asJava)).build()

  private def refuse(): Nothing = throw NeptuneErrors.service(400, "MalformedQueryException")

  // ------------------------------------------------------------------ openCypher

  def executeOpenCypher(request: ExecuteOpenCypherQueryRequest): ExecuteOpenCypherQueryResponse =
    lock.synchronized {
      requests += request
      fault()
      val text = request.openCypherQuery()
      val params: ujson.Obj =
        Option(
          request.parameters()
        ).map(s => ujson.read(s).asInstanceOf[ujson.Obj]).getOrElse(ujson.Obj())
      statements += ((text, params))
      beforeStatement(text, params)
      val rows = answer(text, params)
      // a statement that was applied but whose acknowledgement never arrives
      afterStatement(text, params)
      response(rows)
    }

  private def str(p: ujson.Obj, k: String): String = p(k).str
  private def lng(p: ujson.Obj, k: String): Long = p(k).num.toLong

  private def pointerDoc(p: RunPointer): Document =
    Docs.map(
      "runId" -> Document.fromString(p.runId),
      "windowsJson" -> Document.fromString(p.windowsJson),
      "generation" -> Document.fromNumber(p.generation),
      "loadToken" -> Document.fromString(p.loadToken)
    )

  private def pointerOf(p: ujson.Obj): RunPointer =
    RunPointer
      .of(
        str(p, "runId"),
        ujson.read(str(p, "windowsJson")).arr.map(_.str).toVector,
        lng(p, "generation"),
        str(p, "loadToken")
      )
      .toOption
      .get

  private def scopeOf(p: ujson.Obj): GraphScope =
    GraphScope(
      DeploymentEnvironment.values.find(_.wire == str(p, "environment")).get,
      RunScope.values.find(_.wire == str(p, "runScope")).get
    )

  private def scopeDocs(): Vector[Document] =
    graph.recordedScope.toOption.flatten.toVector.map(s =>
      Docs.map(
        "environment" -> Document.fromString(s.environment.wire),
        "runScope" -> Document.fromString(s.runScope.wire)
      )
    )

  private def answer(text: String, p: ujson.Obj): Vector[Document] =
    if text == GraphQueryText.RecordedScope then scopeDocs()
    else if text == GraphQueryText.CurrentRun then
      graph.currentPointer.toOption.flatten.toVector.map(pointerDoc)
    else if text == NeptuneStatements.ClaimScope then
      assert(str(p, "claimId") == NeptuneStatements.ClaimId)
      if graph.recordedScope.toOption.flatten.isEmpty then graph.claimScope(scopeOf(p))
      scopeDocs()
    else if text == NeptuneStatements.PointerCreate then
      assert(str(p, "pointerId") == NeptuneStatements.PointerId)
      if graph.currentPointer.toOption.flatten.isEmpty then
        graph.advancePointer(graph.recordedScope.toOption.flatten.get, None, pointerOf(p))
      graph.currentPointer.toOption.flatten.toVector.map(pointerDoc)
    else if text == NeptuneStatements.PointerAdvance then
      assert(str(p, "pointerId") == NeptuneStatements.PointerId)
      val stored = graph.currentPointer.toOption.flatten
      // MATCH ... WHERE p.generation = $expectedGeneration: no row when it differs
      if stored.exists(_.generation == lng(p, "expectedGeneration")) then
        graph.advancePointer(graph.recordedScope.toOption.flatten.get, stored, pointerOf(p))
        graph.currentPointer.toOption.flatten.toVector.map(pointerDoc)
      else Vector.empty
    else if text == NeptuneStatements.NodePage then
      nodes().filter(_._1 > str(p, "after")).take(lng(p, "pageSize").toInt).map(_._2)
    else if text == NeptuneStatements.EdgePage then
      edges().filter(_._1 > str(p, "after")).take(lng(p, "pageSize").toInt).map(_._2)
    else if text == NeptuneStatements.NodeLookup then
      val ids = p("ids").arr.map(_.str).toSet
      nodes().filter(x => ids.contains(x._1)).map(_._2)
    else if text == NeptuneStatements.EdgeLookup then
      val ids = p("ids").arr.map(_.str).toSet
      edges().filter(x => ids.contains(x._1)).map(_._2)
    else readTemplate(text, p)

  private def nodes(): Vector[(String, Document)] =
    val inv = graph.inventory.toOption.get
    val records = inv.nodes.keys.toVector.sorted.map(id => graph.node(id).get)
    val model = records.map(n =>
      n.id -> Docs.map(
        "id" -> Document.fromString(n.id),
        "labels" -> Document.fromList(Vector(Document.fromString(n.nodeType.wire)).asJava),
        "props" -> Docs.props(n.properties)
      )
    )
    // the two control nodes are in the graph too, and must be skipped by the adapter
    val control = Vector(
      NeptuneStatements.ClaimId -> "ScopeClaim",
      NeptuneStatements.PointerId -> "RunPointer"
    ).filter { case (_, label) =>
      if label == "ScopeClaim" then graph.recordedScope.toOption.flatten.isDefined
      else graph.currentPointer.toOption.flatten.isDefined
    }.map { case (id, label) =>
      id -> Docs.map(
        "id" -> Document.fromString(id),
        "labels" -> Document.fromList(Vector(Document.fromString(label)).asJava),
        "props" -> Docs.map()
      )
    }
    (model ++ control).sortBy(_._1)

  private def edges(): Vector[(String, Document)] =
    val inv = graph.inventory.toOption.get
    inv.edges.keys.toVector.sorted.map(id => graph.edge(id).get).map(e =>
      e.id -> Docs.map(
        "id" -> Document.fromString(e.id),
        "type" -> Document.fromString(e.edgeType.wire),
        "fromId" -> Document.fromString(e.fromId),
        "toId" -> Document.fromString(e.toId),
        "props" -> Docs.props(e.properties)
      )
    )

  private def readTemplate(text: String, p: ujson.Obj): Vector[Document] =
    val plain = GraphTemplate.All.filterNot(_.windowed).find(_.text == text).map(t => (t, None))
    val ranked =
      graph.currentPointer.toOption.flatten.flatMap { ptr =>
        RankTexts.of(ptr).all.collectFirst {
          case ((t, w), txt) if txt == text => (t, Some(w))
        }
      }
    val (template, window) = plain.orElse(ranked).getOrElse(refuse())
    val params = SortedMap.from(p.value.toVector.map {
      case (k, ujson.Str(s)) => k -> QueryParam.Text(s)
      case (k, ujson.Num(n)) => k -> QueryParam.Whole(n.toLong)
      case _ => refuse()
    })
    assert(params.keySet == template.parameterNames, s"parameters of ${template.id}")
    val q = new RenderedQuery(template, text, params, 5000L, 100000, window)
    exec.execute(q) match
      case Right(rows) => rows.map(Docs.ofJson)
      case Left(e) => throw NeptuneErrors.service(500, "InternalFailureException")

  // ------------------------------------------------------------------ bulk loader

  def startLoaderJob(request: StartLoaderJobRequest): StartLoaderJobResponse =
    lock.synchronized {
      fault()
      startError.foreach(e => throw e)
      loaderStarts += request
      nextLoad += 1
      val id = s"load-$nextLoad"
      if !failLoad then applyFiles(request.source())
      StartLoaderJobResponse.builder().status("200 OK").payload(Map("loadId" -> id).asJava).build()
    }

  def getLoaderJobStatus(request: GetLoaderJobStatusRequest): GetLoaderJobStatusResponse =
    lock.synchronized {
      fault()
      statusCalls += 1
      if statusFailures > 0 then
        statusFailures -= 1
        throw NeptuneErrors.service(500, "InternalFailureException")
      val st = statuses.headOption.getOrElse(if failLoad then "LOAD_FAILED" else "LOAD_COMPLETED")
      if statuses.nonEmpty then statuses = statuses.tail
      GetLoaderJobStatusResponse
        .builder()
        .status("200 OK")
        .payload(
          Docs.map("overallStatus" -> Docs.map("status" -> Document.fromString(st)))
        )
        .build()
    }

  private def applyFiles(source: String): Unit =
    val loc = S3Location.parse(source).toOption.get
    var token: Option[String] = None
    val files = ArrayBuffer.empty[String]
    var more = true
    while more do
      val page = objects.list(loc.bucket, loc.prefix + "/", token, 1000).toOption.get
      files ++= page.entries.map(_.ref.key)
      token = page.nextToken
      more = token.isDefined
    val nodeRecs = ArrayBuffer.empty[GraphNodeRecord]
    val edgeRecs = ArrayBuffer.empty[GraphEdgeRecord]
    files.sorted.foreach { key =>
      val ref = scholarchain.storage.s3.ObjectRef.of(loc.bucket, key).toOption.get
      val text = new String(objects.get(ref, 1L << 24).toOption.get.get.bytes, "UTF-8")
      val rows = NeptuneModelWire.parseCsv(text)
      val header = rows.head
      val cols = header.zipWithIndex
      val isNode = header.contains(":LABEL")
      def cell(row: Vector[String], name: String) = row(header.indexOf(name))
      val propCols = cols.filter(c => !c._1.startsWith(":"))
      rows.tail.foreach { row =>
        val props = SortedMap.from(propCols.flatMap { (h, i) =>
          val Array(name, tpe) = h.split(":", 2)
          val raw = row(i)
          if raw.isEmpty && emptyCellIsAbsent then None
          else
            val v = tpe match
              case "String" => PropValue.Text(raw)
              case "Long" => PropValue.Whole(raw.toLong)
              case "Double" => PropValue.Real(raw.toDouble)
              case "Bool" => PropValue.Flag(raw == "true")
              case other => throw new AssertionError(s"column type $other")
            Some(name -> v)
        })
        if isNode then
          nodeRecs += GraphNodeRecord(
            NodeType.values.find(_.wire == cell(row, ":LABEL")).get,
            cell(row, ":ID"),
            props
          )
        else
          edgeRecs += GraphEdgeRecord(
            EdgeType.values.find(_.wire == cell(row, ":TYPE")).get,
            cell(row, ":ID"),
            cell(row, ":START_ID"),
            cell(row, ":END_ID"),
            props
          )
      }
    }
    graph.upsert(
      graph.recordedScope.toOption.flatten.get,
      GraphWriteBatch(nodeRecs.toVector, edgeRecs.toVector)
    ) match
      case Right(_) => ()
      case Left(e) => throw new AssertionError(s"model load failed: ${e.message}")

object NeptuneModelWire:
  /** RFC 4180: quoted fields, doubled quotes, `\n` inside quotes. */
  def parseCsv(text: String): Vector[Vector[String]] =
    val rows = ArrayBuffer.empty[Vector[String]]
    var row = ArrayBuffer.empty[String]
    val cur = new StringBuilder
    var quoted = false
    var i = 0
    while i < text.length do
      val c = text.charAt(i)
      if quoted then
        if c == '"' then
          if i + 1 < text.length && text.charAt(i + 1) == '"' then
            cur += '"'
            i += 1
          else quoted = false
        else cur += c
      else if c == '"' then quoted = true
      else if c == ',' then
        row += cur.toString
        cur.clear()
      else if c == '\n' then
        row += cur.toString
        cur.clear()
        rows += row.toVector
        row = ArrayBuffer.empty[String]
      else cur += c
      i += 1
    rows.toVector
