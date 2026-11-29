package scholarchain.rag.offline

/** The allowlist of graph operations the offline retriever can run. A query type selects exactly
  * one; a type that is not here abstains. There is no free-form operation, no query language and no
  * text from the query inside an operation: an operation takes the typed anchors (entity IDs) and
  * the window key, and it reads the in-memory tables of one local run.
  */
enum GraphOp(val wire: String, val queryType: String, val targetIndex: String):
  case ProfileLookup
      extends GraphOp("PROFILE_LOOKUP", "researcher_name", "researcher-profile-v1")
  case CoauthorsInWindow
      extends GraphOp("COAUTHORS_IN_WINDOW", "researcher_coauthors", "researcher-profile-v1")
  case TopicSummary
      extends GraphOp("TOPIC_SUMMARY", "topic_lookup", "topic-institution-summary-v1")
  case ResearchersByTopic
      extends GraphOp("RESEARCHERS_BY_TOPIC", "topic_researchers", "researcher-profile-v1")
  case ResearchersByVenue
      extends GraphOp("RESEARCHERS_BY_VENUE", "venue_researchers", "researcher-profile-v1")
  case CommunityOf
      extends GraphOp("COMMUNITY_OF", "community_of_researcher", "collaboration-community-v1")
  case PathConnectors
      extends GraphOp("PATH_CONNECTORS", "path_endpoints", "researcher-profile-v1")

object GraphOp:
  def forQueryType(queryType: String): Option[GraphOp] = values.find(_.queryType == queryType)

/** One graph item with its vector key and the deterministic count that ordered it. */
final case class GraphItem(key: String, strength: Long, entityId: String)

/** What a graph lookup gave: the items best first, or the reason there is none, and counts of what
  * it left out (an entity with no vector key, a window it has no data for).
  *
  * @param op
  *   the operation that ran (None when none applied)
  * @param noKey
  *   entities found in the graph that have no vector in the key index (not retrievable, skipped)
  * @param facts
  *   a compact deterministic summary of what the operation read (for the provenance note)
  */
final case class GraphRanking(
    op: Option[GraphOp],
    items: Vector[GraphItem],
    abstainReason: Option[String],
    noKey: Int,
    facts: ujson.Obj
)

/** Deterministic graph retrieval over one local run: the same query on the same run gives the same
  * list, with no clock, no randomness and no model. Exact counts come from the graph tables; the
  * result carries vector keys (summary IDs), found through the key index.
  *
  * Limits: a lookup returns at most `depth` items, and a path lookup follows at most `searchDepth`
  * coauthor hops (the offline settings, at most 2: endpoints and their common coauthors).
  */
final class GraphOnlyRetriever(
    graph: LocalGraphIndex,
    keyIndex: KeyIndex,
    searchDepth: Int
):
  def rank(q: OfflineQuery, depth: Int): GraphRanking =
    GraphOp.forQueryType(q.queryType) match
      case None =>
        none(None, s"query type '${q.queryType}' has no allowlisted graph operation")
      case Some(op) if op.targetIndex != q.targetIndex =>
        none(Some(op), s"operation ${op.wire} does not serve index ${q.targetIndex}")
      case Some(op) =>
        run(op, q, depth).fold(
          reason => none(Some(op), reason),
          done => done
        )

  private def none(op: Option[GraphOp], reason: String): GraphRanking =
    GraphRanking(op, Vector.empty, Some(reason), 0, ujson.Obj())

  private def anchor(q: OfflineQuery, kind: String, n: Int = 1): Either[String, Vector[String]] =
    val ids = q.anchors.filter(_.kind == kind).map(_.id).distinct
    if ids.size == n then Right(ids)
    else Left(s"the query has ${ids.size} $kind anchor(s), the operation needs $n")

  private def window(q: OfflineQuery): Either[String, String] =
    q.windowKey.toRight("the operation needs filters.windowKey")

  private def keyed(
      op: GraphOp,
      ranked: Vector[(String, Long)],
      indexType: String,
      window: Option[String],
      depth: Int,
      facts: ujson.Obj
  ): GraphRanking =
    val withKey = ranked.flatMap((entity, strength) =>
      keyIndex.key(indexType, entity, window).map(k => GraphItem(k, strength, entity))
    )
    val dedup = withKey.distinctBy(_.key)
    GraphRanking(
      Some(op),
      dedup.take(depth),
      if dedup.isEmpty then Some("the graph has no entity with a vector for this query") else None,
      ranked.size - withKey.size,
      facts
    )

  private def run(op: GraphOp, q: OfflineQuery, depth: Int): Either[String, GraphRanking] =
    op match
      case GraphOp.ProfileLookup =>
        anchor(q, "researcher").map { r =>
          // every window the key index holds a profile for, in window-key order
          val windows = keyIndex.windows.filter(w => q.windowKey.forall(_ == w))
          val found = windows.flatMap(w =>
            keyIndex.key(op.targetIndex, r.head, Some(w)).map(k => (w, GraphItem(k, 1L, r.head)))
          )
          GraphRanking(
            Some(op),
            found.map(_._2).take(depth),
            if found.isEmpty then Some("the researcher has no profile vector") else None,
            0,
            ujson.Obj(
              "researcher" -> r.head,
              "windows" -> ujson.Arr.from(found.map((w, _) => ujson.Str(w)))
            )
          )
        }
      case GraphOp.CoauthorsInWindow =>
        for
          r <- anchor(q, "researcher")
          w <- window(q)
        yield
          val co = graph.coauthorsOf(r.head, w)
          keyed(
            op,
            co,
            op.targetIndex,
            Some(w),
            depth,
            ujson.Obj("researcher" -> r.head, "window" -> w, "coauthors" -> co.size)
          )
      case GraphOp.TopicSummary =>
        anchor(q, "topic").map(t =>
          keyed(
            op,
            Vector((t.head, 1L)),
            op.targetIndex,
            None,
            depth,
            ujson.Obj("topic" -> t.head, "works" -> graph.worksOfTopic(t.head).size)
          )
        )
      case GraphOp.ResearchersByTopic =>
        for
          t <- anchor(q, "topic")
          w <- window(q)
        yield
          val works = graph.worksOfTopic(t.head)
          val by = graph.researchersByWorks(works, w).map((r, n) => (r, n.toLong))
          keyed(
            op,
            by,
            op.targetIndex,
            Some(w),
            depth,
            ujson.Obj(
              "topic" -> t.head,
              "window" -> w,
              "works" -> works.size,
              "researchers" -> by.size
            )
          )
      case GraphOp.ResearchersByVenue =>
        for
          v <- anchor(q, "venue")
          w <- window(q)
        yield
          val works = graph.worksOfVenue(v.head)
          val by = graph.researchersByWorks(works, w).map((r, n) => (r, n.toLong))
          keyed(
            op,
            by,
            op.targetIndex,
            Some(w),
            depth,
            ujson.Obj(
              "venue" -> v.head,
              "window" -> w,
              "works" -> works.size,
              "researchers" -> by.size
            )
          )
      case GraphOp.CommunityOf =>
        for
          r <- anchor(q, "researcher")
          w <- window(q)
          c <- graph.communityOf(r.head, w)
            .toRight(s"the researcher has no community in window $w")
        yield keyed(
          op,
          Vector((c, 1L)),
          op.targetIndex,
          Some(w),
          depth,
          ujson.Obj("researcher" -> r.head, "window" -> w, "communityId" -> c)
        )
      case GraphOp.PathConnectors =>
        for
          ends <- anchor(q, "researcher", 2)
          w <- window(q)
        yield
          val Vector(a, b) = ends
          val na = graph.coauthorsOf(a, w).toMap
          val nb = graph.coauthorsOf(b, w).toMap
          val direct = na.contains(b)
          val connectors =
            if direct || searchDepth < 2 then Vector.empty
            else
              (na.keySet intersect nb.keySet).toVector
                .map(c => (c, na(c) + nb(c)))
                .sortBy((c, n) => (-n, c))
          // endpoints first (the path's two ends), then the connecting coauthors by joint papers
          val ranked = Vector((a, Long.MaxValue), (b, Long.MaxValue)) ++ connectors
          keyed(
            op,
            ranked,
            op.targetIndex,
            Some(w),
            depth,
            ujson.Obj(
              "endpoints" -> ujson.Arr(a, b),
              "window" -> w,
              "directlyConnected" -> direct,
              "connectors" -> connectors.size,
              "searchDepth" -> searchDepth
            )
          )
