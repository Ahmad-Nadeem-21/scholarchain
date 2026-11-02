package scholarchain.storage.neptune.read

import scala.collection.mutable.ArrayBuffer

import scholarchain.core.model.{EdgeType, NodeType}
import scholarchain.storage.StorageError
import scholarchain.storage.neptune.{
  GraphEdgeRecord,
  GraphNodeRecord,
  InMemoryGraphTarget,
  PropValue,
  ReadOnlyGraphConnection
}

/** An in-process executor for contract tests: no network, no SDK, no AWS. It answers the closed set
  * of templates from an [[InMemoryGraphTarget]] (the same graph the loader tests fill) and, like a
  * real adapter, uses only `template` and `parameters` of the [[RenderedQuery]]; it never parses
  * the query text. Rows have the shape Neptune's openCypher endpoint returns: a node column holds
  * `~id`, `~entityType`, `~labels` and `~properties`; other columns are plain values.
  *
  * It models what each template's text says (filters, order, `LIMIT $limit`, hop count over
  * COAUTHORED_WITH edges inside one window). It is not a Cypher engine: agreement with a live
  * Neptune is for the bounded AWS integration profile to show.
  *
  * Counters: `callCount` is every `execute` call, whether answered or refused; `received` holds the
  * queries it saw. `failNext(n)` makes the next `n` calls return a transient error first.
  */
final class InMemoryGraphQueryExecutor(
    graph: InMemoryGraphTarget,
    val connection: ReadOnlyGraphConnection
) extends GraphQueryExecutor:
  private val lock = new Object
  private var calls = 0
  private var faults = 0
  private val seen = ArrayBuffer.empty[RenderedQuery]

  def callCount: Int = lock.synchronized(calls)
  def received: Vector[RenderedQuery] = lock.synchronized(seen.toVector)
  def failNext(n: Int): Unit = lock.synchronized { faults = n }

  def execute(query: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
    lock.synchronized {
      calls += 1
      seen += query
      if faults > 0 then
        faults -= 1
        Left(StorageError.Transient("graph query endpoint is throttling"))
      else answer(query)
    }

  // ------------------------------------------------------------------ evaluation

  private def text(q: RenderedQuery, name: String): String = q.parameters(name) match
    case QueryParam.Text(v) => v
    case QueryParam.Whole(v) => v.toString

  private def whole(q: RenderedQuery, name: String): Int = q.parameters(name) match
    case QueryParam.Whole(v) => v.toInt
    case QueryParam.Text(v) => v.toInt

  private def jsonValue(v: PropValue): ujson.Value = v match
    case PropValue.Text(s) => ujson.Str(s)
    case PropValue.Whole(n) => ujson.Num(n.toDouble)
    case PropValue.Real(d) => ujson.Num(d)
    case PropValue.Flag(b) => ujson.Bool(b)

  private def nodeJson(n: GraphNodeRecord): ujson.Value =
    ujson.Obj(
      "~id" -> n.id,
      "~entityType" -> "node",
      "~labels" -> ujson.Arr(n.nodeType.wire),
      "~properties" -> ujson.Obj.from(n.properties.toVector.map((k, v) => k -> jsonValue(v)))
    )

  /** The COAUTHORED_WITH relationships the run `runId` produced (`e.prov_runId = $runId`) whose two
    * endpoints are Researcher nodes of that run too (`r.prov_runId`, `c.prov_runId`), as every data
    * template says.
    */
  private def coauthorEdges(runId: String): Either[StorageError, Vector[GraphEdgeRecord]] =
    graph.inventory.map(
      _.edges.toVector.sortBy(_._1).collect {
        case (id, e) if e.edgeType == EdgeType.CoauthoredWith => graph.edge(id)
      }.flatten.filter(e =>
        derivedBy(e.properties, runId) && servedResearcher(e.fromId, runId) &&
          servedResearcher(e.toId, runId)
      )
    )

  private def derivedBy(
      props: scala.collection.immutable.SortedMap[String, PropValue],
      runId: String
  ) =
    props.get("prov_runId").contains(PropValue.Text(runId))

  private def servedResearcher(id: String, runId: String): Boolean =
    graph.node(id).exists(n => n.nodeType == NodeType.Researcher && derivedBy(n.properties, runId))

  private def prop(e: GraphEdgeRecord, name: String): Option[PropValue] = e.properties.get(name)

  private def inWindow(e: GraphEdgeRecord, window: String): Boolean =
    prop(e, "window").contains(PropValue.Text(window))

  private def count(e: GraphEdgeRecord): Long = prop(e, "jointPublicationCount") match
    case Some(PropValue.Whole(n)) => n
    case _ => 0L

  private def linkColumns(e: GraphEdgeRecord): Vector[(String, ujson.Value)] =
    def col(name: String): ujson.Value = prop(e, name).fold[ujson.Value](ujson.Null)(jsonValue)
    Vector(
      "edgeId" -> ujson.Str(e.id),
      "window" -> col("window"),
      "jointPublicationCount" -> col("jointPublicationCount"),
      "firstCollaborationYear" -> col("firstCollaborationYear"),
      "lastCollaborationYear" -> col("lastCollaborationYear"),
      "policyVersion" -> col("policyVersion"),
      "representativeWorkIdsJson" -> col("representativeWorkIdsJson"),
      "evidenceTable" -> col("evidenceTable"),
      "evidenceKey" -> col("evidenceKey")
    )

  private def displayName(id: String): ujson.Value =
    graph.node(id).flatMap(_.properties.get("displayName")).fold[ujson.Value](ujson.Null)(jsonValue)

  private def answer(q: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
    q.template match
      case GraphTemplate.RecordedScope =>
        // the scope the loader recorded in the target (`claimScope`), as the one ScopeClaim row
        graph.recordedScope.map(
          _.map(s =>
            ujson.Obj(
              "environment" -> s.environment.wire,
              "runScope" -> s.runScope.wire
            ): ujson.Value
          ).toVector
        )
      case GraphTemplate.CurrentRun =>
        // the pointer the loader advanced as its last step, as the one RunPointer row
        graph.currentPointer.map(
          _.map(p =>
            ujson.Obj(
              "runId" -> p.runId,
              "windowsJson" -> p.windowsJson,
              "generation" -> ujson.Num(p.generation.toDouble),
              "loadToken" -> p.loadToken
            ): ujson.Value
          ).toVector
        )
      case GraphTemplate.ResearcherById =>
        val runId = text(q, "runId")
        Right(
          graph.node(text(q, "researcherId")).filter(n =>
            n.nodeType == NodeType.Researcher && derivedBy(n.properties, runId)
          ).map(n => ujson.Obj("r" -> nodeJson(n)): ujson.Value).toVector
        )
      case GraphTemplate.CoauthorsInWindow =>
        val me = text(q, "researcherId")
        val window = text(q, "window")
        coauthorEdges(text(q, "runId")).map(
          _.filter(e => inWindow(e, window) && (e.fromId == me || e.toId == me))
            .map(e => (e, if e.fromId == me then e.toId else e.fromId))
            .sortBy((e, other) => (-count(e), other))
            .take(whole(q, "limit"))
            .map { (e, other) =>
              ujson.Obj.from(
                Vector(
                  "edgeId" -> ujson.Str(e.id),
                  "coauthorId" -> ujson.Str(other),
                  "coauthorName" -> displayName(other)
                ) ++ linkColumns(e).tail
              ): ujson.Value
            }
        )
      case GraphTemplate.CoauthorsPage =>
        // ORDER BY id(c) ASC with `id(c) > $after` (the empty string for the first page) and
        // LIMIT $fetchLimit: the same total order the template's text says
        val me = text(q, "researcherId")
        val window = text(q, "window")
        val after = text(q, "after")
        coauthorEdges(text(q, "runId")).map(
          _.filter(e => inWindow(e, window) && (e.fromId == me || e.toId == me))
            .map(e => (e, if e.fromId == me then e.toId else e.fromId))
            .filter((_, other) => other > after)
            .sortBy((_, other) => other)
            .take(whole(q, "fetchLimit"))
            .map { (e, other) =>
              ujson.Obj.from(
                Vector(
                  "edgeId" -> ujson.Str(e.id),
                  "coauthorId" -> ujson.Str(other),
                  "coauthorName" -> displayName(other)
                ) ++ linkColumns(e).tail
              ): ujson.Value
            }
        )
      case GraphTemplate.CoauthorEdgeBetween =>
        val a = text(q, "researcherA")
        val b = text(q, "researcherB")
        val window = text(q, "window")
        coauthorEdges(text(q, "runId")).map(
          _.filter(e => e.fromId == a && e.toId == b && inWindow(e, window))
            .take(1)
            .map { e =>
              ujson.Obj.from(
                Vector(
                  "edgeId" -> ujson.Str(e.id),
                  "researcherA" -> ujson.Str(e.fromId),
                  "researcherB" -> ujson.Str(e.toId)
                ) ++ linkColumns(e).tail
              ): ujson.Value
            }
        )
      case GraphTemplate.CoauthorNeighbourhood =>
        val me = text(q, "researcherId")
        val window = text(q, "window")
        val maxDepth = whole(q, "maxDepth")
        val runId = text(q, "runId")
        coauthorEdges(runId).map { all0 =>
          // every node on the path must be of the run too, the start node included
          val all = if servedResearcher(me, runId) then all0 else Vector.empty
          val adjacent = all.filter(inWindow(_, window)).flatMap(e =>
            Vector(e.fromId -> e.toId, e.toId -> e.fromId)
          ).groupMap(_._1)(_._2)
          // breadth-first: the first time a researcher is reached is its shortest hop count
          var seenIds = Set(me)
          var frontier = Vector(me)
          val found = ArrayBuffer.empty[(String, Int)]
          var hops = 0
          while hops < maxDepth && frontier.nonEmpty do
            hops += 1
            val next = frontier.flatMap(adjacent.getOrElse(_, Vector.empty)).distinct.filterNot(
              seenIds.contains
            )
            next.foreach(id => found += (id -> hops))
            seenIds = seenIds ++ next
            frontier = next
          found.toVector.sortBy((id, h) => (h, id)).take(whole(q, "limit")).map { (id, h) =>
            ujson.Obj(
              "neighbourId" -> id,
              "displayName" -> displayName(id),
              "hops" -> h
            ): ujson.Value
          }
        }
      case GraphTemplate.MentionsByNormalizedName => mentionsByName(q)
      case other =>
        other.rank match
          case Some(spec) => rankRows(q, spec)
          case None =>
            Left(StorageError.InvalidArgument(s"the fake executor has no answer for ${other.id}"))

  // ------------------------------------------------------------------ mentions by normalized name

  private def textProp(props: scala.collection.immutable.SortedMap[String, PropValue], n: String) =
    props.get(n) match
      case Some(PropValue.Text(s)) => Some(s)
      case _ => None

  private def column(
      props: scala.collection.immutable.SortedMap[String, PropValue],
      name: String
  ): ujson.Value = props.get(name).fold[ujson.Value](ujson.Null)(jsonValue)

  /** `MentionsByNormalizedName`: AuthorMention nodes with the name, their RESOLVES_TO relationships
    * of the run to Researcher nodes of the run, grouped by researcher. Lists keep discovery order
    * (mention ID order), as `collect(DISTINCT ...)` does not promise a sorted one; the decoder
    * sorts. Affiliations are the researcher's own AFFILIATED_WITH relationships of the run.
    */
  private def mentionsByName(q: RenderedQuery): Either[StorageError, Vector[ujson.Value]] =
    val name = text(q, "normalizedName")
    val runId = text(q, "runId")
    val fetch = whole(q, "fetchLimit")
    graph.inventory.map { inv =>
      def edgesOf(t: EdgeType): Vector[GraphEdgeRecord] =
        inv.edges.toVector.sortBy(_._1).collect {
          case (id, e) if e.edgeType == t => graph.edge(id)
        }.flatten
      val triples = edgesOf(EdgeType.ResolvesTo).flatMap { t =>
        val mention = graph.node(t.fromId).filter(m =>
          m.nodeType == NodeType.AuthorMention &&
            m.properties.get("normalizedName").contains(PropValue.Text(name))
        )
        val researcher = graph.node(t.toId).filter(r =>
          r.nodeType == NodeType.Researcher && derivedBy(r.properties, runId)
        )
        if derivedBy(t.properties, runId) then
          for m <- mention; r <- researcher yield (m, t, r)
        else None
      }.sortBy(_._1.id)
      val affiliated = edgesOf(EdgeType.AffiliatedWith).filter(a =>
        derivedBy(a.properties, runId) &&
          graph.node(a.toId).exists(_.nodeType == NodeType.Institution)
      )
      triples.groupBy(_._3.id).toVector.map { (rid, ts) =>
        val r = ts.head._3
        val ms = ts.map(_._1)
        val es = ts.map(_._2)
        val confidences = es.flatMap(_.properties.get("confidence")).collect {
          case PropValue.Real(d) => d
        }
        def strs(xs: Vector[Option[String]]): ujson.Value =
          ujson.Arr.from(xs.flatten.distinct.map(ujson.Str(_)))
        val row: ujson.Value = ujson.Obj.from(
          Vector(
            "researcherId" -> ujson.Str(rid),
            "displayName" -> column(r.properties, "displayName"),
            "identityStatus" -> column(r.properties, "identityStatus"),
            "identityPolicyVersion" -> column(r.properties, "identityPolicyVersion"),
            "researcherMentionCount" -> column(r.properties, "mentionCount"),
            "nameMentionCount" -> ujson.Num(ms.map(_.id).distinct.size.toDouble),
            "sourceAuthorIds" -> strs(ms.map(m => textProp(m.properties, "sourceAuthorId"))),
            "orcids" -> strs(ms.map(m => textProp(m.properties, "orcid"))),
            "resolutionStatuses" -> strs(es.map(e => textProp(e.properties, "resolutionStatus"))),
            "matchOutcomes" -> strs(es.map(e => textProp(e.properties, "matchOutcome"))),
            "resolutionPolicyVersions" -> strs(es.map(e =>
              textProp(e.properties, "policyVersion")
            )),
            "minConfidence" -> confidences.minOption.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
            "maxConfidence" -> confidences.maxOption.fold[ujson.Value](ujson.Null)(ujson.Num(_)),
            "affiliationIds" -> ujson.Arr.from(
              affiliated.filter(_.fromId == rid).map(_.toId).distinct.map(ujson.Str(_))
            )
          )
        )
        (ms.map(_.id).distinct.size, rid, row)
      }.sortBy((n, rid, _) => (-n, rid)).take(fetch).map(_._3)
    }

  // ------------------------------------------------------------------ rank by metric

  /** The rank templates. The window travels in the text (a property name cannot be a parameter),
    * and this executor does not parse text: it reads `windowKey`, the window of the closed-map copy
    * the query carries, and checks the text names that window's properties. The optional metrics
    * are tested as the text says: `presentOptionalJson CONTAINS $presentNeedle`.
    */
  private def rankRows(
      q: RenderedQuery,
      spec: RankSpec
  ): Either[StorageError, Vector[ujson.Value]] =
    q.windowKey match
      case None => Left(StorageError.InvalidArgument("a rank query carries its window"))
      case Some(key) =>
        val digits = key.replace('-', '_')
        if !q.text.contains(s"r.m_${digits}_${spec.property} ") || q.text.contains("@window@") then
          Left(StorageError.InvalidArgument("the rank text does not name the carried window"))
        else
          val runId = text(q, "runId")
          val fetch = whole(q, "fetchLimit")
          def p(name: String) = s"m_${digits}_$name"
          graph.inventory.map { inv =>
            val researchers =
              inv.nodes.toVector.sortBy(_._1).flatMap((id, _) => graph.node(id)).filter(n =>
                n.nodeType == NodeType.Researcher && derivedBy(n.properties, runId) &&
                  n.properties.get(p("runId")).contains(PropValue.Text(runId))
              )
            def present(n: GraphNodeRecord, needleName: String): Boolean =
              textProp(
                n.properties,
                p("presentOptionalJson")
              ).exists(_.contains(text(q, needleName)))
            val rows = researchers.filter { n =>
              !spec.optional || (present(
                n,
                "presentNeedle"
              ) && n.properties.contains(p(spec.property)))
            }.map { n =>
              val value = n.properties.get(p(spec.property)).collect {
                case PropValue.Whole(v) => v.toDouble
                case PropValue.Real(v) => v
              }
              (n, value)
            }
            // ORDER BY metricValue DESC, researcherId ASC (a missing value sorts last, as in Cypher)
            rows.sortBy((n, v) => (v.isEmpty, -v.getOrElse(0.0), n.id)).take(fetch).map { (n, v) =>
              ujson.Obj.from(
                Vector(
                  "researcherId" -> ujson.Str(n.id),
                  "displayName" -> column(n.properties, "displayName"),
                  "metricValue" -> v.fold[ujson.Value](ujson.Null)(ujson.Num(_))
                ) ++ spec.companion.map { c =>
                  "bridgeMethod" ->
                    (if present(n, "methodNeedle") then column(n.properties, p(c)) else ujson.Null)
                } ++ Vector("metricVersion" -> column(n.properties, p("metricVersion")))
              ): ujson.Value
            }
          }
