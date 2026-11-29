package scholarchain.rag.offline

/** The dry run: what a real run would call, computed with no AWS client and no AWS call.
  *
  * Counts (per run of the given queries and modes):
  *   - embeddings: one per DISTINCT query text when any vector mode runs (vector-only and
  *     rank-fusion share the vector, so the second mode costs none); the upper bound without
  *     sharing is one per query per vector mode;
  *   - QueryVectors: one per query per vector mode (the port may retry a transient failure, which
  *     the session cap bounds);
  *   - index descriptions: five, once, when the session opens its port (read only).
  * The expected time is the embeddings at the shared limiter rate, nothing else (QueryVectors is
  * not rate limited by this program).
  *
  * The graph probe runs the graph-only mode over every query locally (no AWS) so a human sees how
  * many queries the graph can answer, and a second run gives the same numbers.
  */
object OfflineDryRun:
  def plan(
      queries: Vector[OfflineQuery],
      modes: Vector[OfflineMode],
      settings: OfflineSettings,
      k: Int,
      probe: Option[OfflineRetriever]
  ): ujson.Obj =
    // `fused` (the runtime evidence-bundle path) is counted as no call: it needs a FusedBundlePort
    // that is not wired offline yet, so it refuses before any call
    val vectorModes = modes.count(m => m.usesVectors && m != OfflineMode.Fused)
    val distinct = queries.map(_.text).distinct.size
    val embeddings = if vectorModes > 0 then distinct else 0
    val queryVectors = queries.size * vectorModes
    val minutes = math.ceil(embeddings.toDouble / settings.requestsPerMinute * 100.0) / 100.0
    val out = ujson.Obj(
      "dryRun" -> true,
      "awsCallsMadeByThisDryRun" -> 0,
      "queries" -> queries.size,
      "k" -> k,
      "modes" -> ujson.Arr.from(modes.map(m => ujson.Str(m.wire))),
      "modeLabels" -> ujson.Arr.from(modes.map(m => ujson.Str(m.label))),
      "graphOnlyNote" ->
        "graph-only replays the label rules (structural circularity): its scores are a ceiling",
      "planned" -> ujson.Obj(
        "embeddingCalls" -> embeddings,
        "embeddingCallsWithoutSharing" -> queries.size * vectorModes,
        "queryVectorsCalls" -> queryVectors,
        "indexDescribeCalls" -> (if vectorModes > 0 then 5 else 0),
        "expectedEmbeddingMinutesAt" -> ujson.Obj(
          "requestsPerMinute" -> settings.requestsPerMinute,
          "minutes" -> minutes
        )
      ),
      "sessionCaps" -> ujson.Obj(
        "maxEmbeddingCalls" -> settings.limits.maxEmbeddingCallsPerSession,
        "maxQueryVectorsCalls" -> settings.limits.maxQueryVectorsCallsPerSession
      ),
      "fusion" -> ujson.Obj(
        "method" -> settings.fusion.method,
        "version" -> settings.fusion.version,
        "rrfK" -> settings.fusion.rrfK,
        "listDepth" -> settings.fusion.listDepth
      ),
      "retriever" -> ujson.Obj(
        "name" -> settings.retrieverName,
        "version" -> settings.retrieverVersion,
        "configVersion" -> settings.configVersion
      )
    )
    probe.foreach { r =>
      val byType = queries.groupBy(_.queryType).toVector.sortBy(_._1).map { (tpe, qs) =>
        val results = qs.map(q => r.retrieve(q, OfflineMode.GraphOnly, k))
        tpe -> ujson.Obj(
          "queries" -> qs.size,
          "answered" -> results.count(_.exists(!_.abstained)),
          "abstained" -> results.count(_.exists(_.abstained)),
          "errors" -> results.count(_.isLeft)
        )
      }
      out("graphProbe") = ujson.Obj.from(byType)
    }
    out
