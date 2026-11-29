package scholarchain.rag.offline

import scholarchain.storage.vectors.VectorHit

/** The vector side of a session: the shared embedding service and the S3 Vectors searcher. */
final class VectorSide(
    val embeddings: QueryEmbeddingService,
    val searcher: SemanticSearcher,
    val vectorRunId: String
)

/** The three retrieval modes of Experiment E for offline laptop use, behind one call.
  *
  *   - GRAPH_ONLY: one allowlisted graph operation over the local run's tables
  *     ([[GraphOnlyRetriever]]). No model, no AWS call.
  *   - VECTOR_ONLY: the query text is embedded (the run's model, shared and rate limited) and the
  *     index of the query's document type is searched, filtered to the pinned vector run.
  *   - RANK_FUSION ("rank-fusion (exploratory)"): both lists, ranked together by reciprocal rank
  *     fusion ([[RankFusion]]; the method, its version `rrf-v1`, `k` and the list depth come from
  *     the versioned settings). It is not the runtime FUSED mode.
  *   - FUSED: the runtime's evidence-bundle path (`RetrievalMode.FUSED`) through a
  *     [[FusedBundlePort]]. The ranked keys are the bundle's own order as that port returns it; rag
  *     adds no score and no fusion. Without a port the mode refuses.
  *
  * Graph-only replays the label rules of the relevance-label builder (structural circularity), so
  * its scores are a ceiling. Every graph-only and rank-fusion result says so in its notes.
  *
  * Nothing here calls an LLM. The graph operation is chosen by the query type from a closed list,
  * and the query text only ever reaches the embedding model, as data. A failure is a `Left` the
  * caller records as an error line; an empty answer is an abstention, never a guess.
  *
  * Every retrieval carries its provenance in `notes`: retriever and settings versions, the graph
  * run and the vector run, the embedding cache outcome, the fusion version and parameters, hits the
  * port dropped, and for a fused list the rank each item had in each list.
  */
final class OfflineRetriever(
    settings: OfflineSettings,
    graph: Option[GraphOnlyRetriever],
    graphRunId: String,
    vector: Option[VectorSide],
    indexNames: Vector[String],
    fusedPort: Option[FusedBundlePort] = None
):
  def meta: RetrieverMeta =
    RetrieverMeta(
      settings.retrieverName,
      settings.retrieverVersion,
      cloud = vector.isDefined,
      anchorsUsed = true,
      indexes = indexNames,
      embedding = vector.map(v =>
        val m = v.embeddings.model
        (m.modelId, m.modelVersion, m.dimension)
      )
    )

  /** Session counters, for the end-of-run report. */
  def stats: ujson.Obj =
    val e = vector.map(_.embeddings.stats)
    ujson.Obj(
      "embeddingRequests" -> e.fold(0)(_.requests),
      "embeddingCacheHits" -> e.fold(0)(_.cacheHits),
      "embeddingWireCalls" -> e.fold(0)(_.wireCalls),
      "embeddingRetries" -> e.fold(0)(_.retries),
      "embeddingFailures" -> e.fold(0)(_.failures)
    )

  def retrieve(q: OfflineQuery, mode: OfflineMode, k: Int): Either[String, Retrieval] =
    if k < 1 || k > settings.limits.maxK then
      Left(s"k $k is outside 1..${settings.limits.maxK}")
    else
      mode match
        case OfflineMode.GraphOnly => graphOnly(q, k)
        case OfflineMode.VectorOnly => vectorOnly(q, k)
        case OfflineMode.RankFusion => rankFusion(q, k)
        case OfflineMode.Fused => runtimeFused(q, k)

  private def base(mode: OfflineMode): ujson.Obj =
    ujson.Obj(
      "retriever" -> settings.retrieverName,
      "retrieverVersion" -> settings.retrieverVersion,
      "configVersion" -> settings.configVersion,
      "mode" -> mode.wire,
      "modeLabel" -> mode.label,
      "graphRunId" -> graphRunId
    )

  /** Said in the notes of every result that depends on the graph-only list. */
  private val CeilingNote: String =
    "graph-only replays the label rules (structural circularity): its scores are a ceiling, " +
      "not a measure of retrieval quality"

  private def graphPart(r: GraphRanking, depth: Int): ujson.Obj =
    ujson.Obj(
      "operation" -> r.op.fold[ujson.Value](ujson.Null)(o => ujson.Str(o.wire)),
      "abstainReason" -> r.abstainReason.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "entitiesWithoutVector" -> r.noKey,
      "facts" -> r.facts,
      // the exact counts that ordered the list, from the graph tables
      "evidence" -> ujson.Arr.from(
        r.items.take(depth).map(i =>
          ujson.Obj(
            "key" -> i.key,
            "entity" -> i.entityId,
            "count" -> ujson.Num(i.strength.toDouble)
          )
        )
      )
    )

  private def needGraph: Either[String, GraphOnlyRetriever] =
    graph.toRight("graph retrieval is not available: no local graph run was loaded")

  private def needVector: Either[String, VectorSide] =
    vector.toRight("vector retrieval is not available in this session (no vector ports)")

  private def graphOnly(q: OfflineQuery, k: Int): Either[String, Retrieval] =
    needGraph.map { g =>
      val r = g.rank(q, k)
      val ranked = r.items.zipWithIndex.map((it, i) =>
        RankedKey(it.key, 1.0 / (i + 1).toDouble, "graph-rank-reciprocal")
      )
      Retrieval(
        ranked,
        None,
        AwsCalls(0, 0),
        ranked.isEmpty,
        with_(
          base(OfflineMode.GraphOnly),
          "graph" -> graphPart(r, k),
          "ceilingNote" -> CeilingNote
        )
      )
    }

  private def semantic(
      v: VectorSide,
      q: OfflineQuery,
      topK: Int
  ): Either[String, (EmbeddedQuery, SemanticResult)] =
    for
      e <- v.embeddings.embed(q.text).left.map(err => s"embedding failed: ${err.message}")
      s <- v.searcher.search(q.targetIndex, e, q.windowKey, topK)
    yield (e, s)

  private def vectorPart(e: EmbeddedQuery, s: SemanticResult, v: VectorSide): ujson.Obj =
    ujson.Obj(
      "vectorRunId" -> v.vectorRunId,
      "embeddingModel" -> e.model.fingerprint,
      "embeddingCache" -> (if e.cacheHit then "hit" else "miss"),
      "embeddingOriginalLatencyMs" -> e.originalLatencyMs,
      "windowFilter" -> s.windowFilter.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "hitsServed" -> s.hits.size,
      "dropped" -> ujson.Obj(
        "otherRun" -> s.dropped.otherRun,
        "otherModel" -> s.dropped.otherModel,
        "outsideRequest" -> s.dropped.outsideRequest,
        "malformed" -> s.dropped.malformed
      )
    )

  private def info(e: EmbeddedQuery): EmbeddingInfo =
    EmbeddingInfo(e.model.modelId, e.model.modelVersion, e.model.dimension, e.latencyMs)

  private def vectorOnly(q: OfflineQuery, k: Int): Either[String, Retrieval] =
    needVector.flatMap { v =>
      semantic(v, q, k).map { (e, s) =>
        val kind = s"vector-distance-${e.model.metric.wire}"
        val ranked = s.hits.map((h: VectorHit) => RankedKey(h.key, h.distance, kind))
        Retrieval(
          ranked,
          Some(info(e)),
          AwsCalls(e.wireCalls, s.wireCalls),
          ranked.isEmpty,
          with_(base(OfflineMode.VectorOnly), "vector" -> vectorPart(e, s, v))
        )
      }
    }

  private def runtimeFused(q: OfflineQuery, k: Int): Either[String, Retrieval] =
    if k < 1 || k > settings.limits.maxK then Left(s"k $k is outside 1..${settings.limits.maxK}")
    else
      fusedPort.toRight(
        "fused (the runtime evidence-bundle path) is not evaluated in Experiment E: needs " +
          "offline adapters for the graph-read, resolver and text ports (no FusedBundlePort is " +
          "wired); use rank-fusion for the exploratory fusion"
      ).flatMap(_.retrieve(q, k))

  private def rankFusion(q: OfflineQuery, k: Int): Either[String, Retrieval] =
    val f = settings.fusion
    for
      g <- needGraph
      v <- needVector
      es <- semantic(v, q, f.listDepth)
    yield
      val (e, s) = es
      val gr = g.rank(q, f.listDepth)
      val fused = RankFusion.rrf(
        Vector("graph" -> gr.items.map(_.key), "vector" -> s.hits.map(_.key)),
        f.rrfK,
        f.listDepth,
        k
      )
      val ranked = fused.map(i => RankedKey(i.key, i.score, f.version))
      val notes = base(OfflineMode.RankFusion)
      notes("ceilingNote") = CeilingNote
      notes("fusion") = ujson.Obj(
        "method" -> f.method,
        "version" -> f.version,
        "rrfK" -> f.rrfK,
        "listDepth" -> f.listDepth,
        "contributions" -> ujson.Arr.from(
          fused.map(i =>
            ujson.Obj(
              "key" -> i.key,
              "graphRank" -> i.ranks.get("graph").fold[ujson.Value](ujson.Null)(ujson.Num(_)),
              "vectorRank" -> i.ranks.get("vector").fold[ujson.Value](ujson.Null)(ujson.Num(_))
            )
          )
        )
      )
      notes("graph") = graphPart(gr, k)
      notes("vector") = vectorPart(e, s, v)
      Retrieval(
        ranked,
        Some(info(e)),
        AwsCalls(e.wireCalls, s.wireCalls),
        ranked.isEmpty,
        notes
      )

  private def with_(o: ujson.Obj, parts: (String, ujson.Value)*): ujson.Obj =
    parts.foreach((k, v) => o(k) = v)
    o
