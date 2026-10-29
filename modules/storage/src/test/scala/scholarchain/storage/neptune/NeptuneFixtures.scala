package scholarchain.storage.neptune

import scholarchain.core.ids.{
  CanonicalOrder,
  CoauthorEdgeId,
  CommunityId,
  ComponentId,
  GraphEdgeId,
  MentionId,
  ResearcherId,
  RunId
}
import scholarchain.core.json.WireCodec
import scholarchain.core.model.{
  CanonicalResearcher,
  CoauthorEdge,
  EdgeType,
  Institution,
  Provenance,
  RecordKind,
  ResearcherMetrics,
  SourceType,
  Topic,
  Venue,
  YearWindow
}
import scholarchain.storage.Fixtures
import scholarchain.storage.Fixtures.SparkRun
import scholarchain.storage.manifest.LoadManifests

/** A small, valid Spark `neptune` export in memory, shaped like Spark's tables. All names are
  * fictional. IDs are produced with the real core ID functions, so they are real `scr:v2`, `cae:`,
  * `ge:`, `cmp:` and `cmty:` IDs. Tests edit one table or one row and reload.
  */
object NeptuneFixtures:
  val IdentityPolicy = "identity-test-v1"
  val MetricVersion = "metric-test-v1"
  val Window: YearWindow = YearWindow(2010, 2014)
  val WindowKey: String = Window.key

  private def ok[A](e: Either[String, A]): A = e.fold(m => throw new AssertionError(m), identity)

  val W1 = "dblp:journals/sc/Alpha11"
  val W2 = "dblp:journals/sc/Beta12"
  val M11: String = ok(MentionId.of(W1, 1))
  val M12: String = ok(MentionId.of(W1, 2))
  val M21: String = ok(MentionId.of(W2, 1))
  val M22: String = ok(MentionId.of(W2, 2))
  val R1: String = ok(ResearcherId.unlinked(IdentityPolicy, M11))
  val R2: String = ok(ResearcherId.unlinked(IdentityPolicy, M12))
  val R3: String = ok(ResearcherId.unlinked(IdentityPolicy, M22))
  val Venue1 = "dblp-venue:journals/sc"
  val Inst1 = "openalex:I0000000001"
  val Topic1 = "openalex:T10001"

  /** Table name to rows. */
  type Tables = Map[String, Vector[ujson.Obj]]

  def provenance(
      runId: String,
      snapshot: String,
      schema: String,
      source: SourceType = SourceType.Scholarchain,
      recordId: String = "rec",
      policy: Option[String] = Some("graph-test-v1")
  ): Provenance = Provenance(source, recordId, snapshot, runId, schema, policy, None, None, None)

  private def obj(v: ujson.Value): ujson.Obj = v match
    case o: ujson.Obj => o
    case other => throw new AssertionError(s"not an object: $other")

  /** A deep copy of a row, so a test can edit it (also nested objects) without touching the
    * original.
    */
  def copyRow(r: ujson.Obj): ujson.Obj = obj(ujson.read(ujson.write(r)))

  /** An upstream (pass-through) provenance: another run and the source dataset. */
  private def upstream(schema: String): Provenance =
    provenance(
      RunId.of(Fixtures.runManifest(attempt = 9)),
      "2024-05-01",
      schema,
      SourceType.Dblp,
      policy = None
    )

  /** A researcher row with all 12 columns Spark writes: the six core fields plus `mentionIds`,
    * `mentionCount`, `identityStatus`, `sourceDatasets`, `anchorKind` and `anchorKey`.
    */
  def researcherRow(
      run: SparkRun,
      id: String,
      name: String,
      mentionIds: Vector[String],
      status: String
  ): ujson.Obj =
    val o = obj(WireCodec.toJson(CanonicalResearcher(
      id,
      name,
      Vector.empty,
      Map("dblp" -> name),
      IdentityPolicy,
      provenance(
        run.runId,
        Fixtures.Snapshot,
        RecordKind.CanonicalResearcher.current,
        recordId = id,
        policy = Some(IdentityPolicy)
      )
    )))
    o("mentionIds") = ujson.Arr.from(mentionIds.sorted.map(ujson.Str(_)))
    o("mentionCount") = mentionIds.size
    o("identityStatus") = status
    o("sourceDatasets") = ujson.Arr("dblp")
    o("anchorKind") = "mention"
    o("anchorKey") = mentionIds.min
    o

  def workRow(run: SparkRun, id: String, title: String, year: Int): ujson.Obj =
    ujson.Obj(
      "canonicalWorkId" -> id,
      "title" -> title,
      "normalizedTitle" -> title.toLowerCase,
      "year" -> year,
      "yearFromOtherMember" -> false,
      "recordType" -> "article",
      "venueId" -> Venue1,
      "venueName" -> "Journal of Sc",
      "doi" -> ujson.Null,
      "arxivId" -> ujson.Null,
      "memberWorkIds" -> ujson.Arr(id),
      "memberCount" -> 1,
      "sourceDatasets" -> ujson.Arr("dblp"),
      "topicIds" -> ujson.Arr(Topic1),
      "primaryMentionCount" -> 2,
      "primaryProvenance" -> WireCodec.toJson(upstream("work-v2")),
      "provenance" -> WireCodec.toJson(
        provenance(
          run.runId,
          Fixtures.Snapshot,
          "spark-canonical-work-v1",
          recordId = id,
          policy = Some(IdentityPolicy)
        )
      )
    )

  /** What Spark knows of a mention's resolution (the values of `resolutionStatus`, `matchOutcome`
    * and `confidence`, which RESOLVES_TO repeats). A mention that shares its researcher with
    * another (`clusterSize` above 1) is LINKED and ACCEPTED; a lone one has no candidate.
    */
  def resolution(clusterSize: Int): (String, String, Double) =
    if clusterSize > 1 then ("LINKED", "ACCEPTED", 0.9) else ("NO_CANDIDATE", "UNRESOLVED", 0.0)

  /** A mention row with all 16 columns Spark writes. */
  def mentionRow(
      id: String,
      workId: String,
      position: Int,
      name: String,
      researcherId: String,
      clusterSize: Int
  ): ujson.Obj =
    val (status, outcome, confidence) = resolution(clusterSize)
    ujson.Obj(
      "mentionId" -> id,
      "workId" -> workId,
      "position" -> position,
      "rawName" -> name,
      "normalizedName" -> name.toLowerCase,
      "sourceAuthorId" -> name,
      "orcid" -> ujson.Null,
      "affiliationIds" -> ujson.Arr(Inst1),
      "mentionSource" -> "dblp",
      "workSource" -> "dblp",
      "researcherId" -> researcherId,
      "clusterSize" -> clusterSize,
      "resolutionStatus" -> status,
      "matchOutcome" -> outcome,
      "confidence" -> confidence,
      "provenance" -> WireCodec.toJson(upstream("author-mention-v2"))
    )

  def venueRow(): ujson.Obj =
    obj(WireCodec.toJson(Venue(Venue1, "Journal of Sc", Some("journal"), upstream("venue-v1"))))

  def institutionRow(): ujson.Obj =
    obj(WireCodec.toJson(
      Institution(Inst1, "Institute of Sc", None, Some("NL"), upstream("institution-v1"))
    ))

  def topicRow(): ujson.Obj =
    obj(WireCodec.toJson(Topic(Topic1, "Graph theory", upstream("topic-v1"))))

  def edgeRow(
      run: SparkRun,
      edgeType: EdgeType,
      from: String,
      to: String,
      evidence: Vector[String],
      extra: Seq[(String, ujson.Value)] = Nil
  ): ujson.Obj =
    val id = ok(GraphEdgeId.of(edgeType, from, to, "graph-test-v1", evidence))
    val o = ujson.Obj(
      "edgeId" -> id,
      "fromId" -> from,
      "toId" -> to,
      "evidenceIds" -> ujson.Arr.from(evidence.map(ujson.Str(_))),
      "edgeType" -> edgeType.wire,
      "provenance" -> WireCodec.toJson(
        provenance(run.runId, Fixtures.Snapshot, "spark-graph-edge-v1", recordId = evidence.head)
      )
    )
    extra.foreach((k, v) => o(k) = v)
    o

  def coauthorRow(
      run: SparkRun,
      a: String,
      b: String,
      works: Vector[String],
      count: Long = 2,
      first: Int = 2011,
      last: Int = 2012
  ): ujson.Obj =
    val (x, y) = ok(CanonicalOrder.pair(a, b))
    val id = ok(CoauthorEdgeId.of(x, y, Window, "graph-test-v1"))
    val o = obj(WireCodec.toJson(CoauthorEdge(
      id,
      x,
      y,
      Window,
      count,
      first,
      last,
      works,
      "graph-test-v1",
      provenance(
        run.runId,
        Fixtures.Snapshot,
        RecordKind.CoauthorEdge.current,
        recordId = works.head
      )
    )))
    o("windowKey") = WindowKey
    o

  /** A second window, for tests where a later run drops a whole window. */
  val Window2: YearWindow = YearWindow(2015, 2019)

  /** Metrics of one researcher in one window. `community` and `coreness` switch the optional
    * `communityId` and `coreness` metrics on or off, so a test can drop an optional metric.
    */
  def metricsRow(
      run: SparkRun,
      id: String,
      seed: String = R1,
      window: YearWindow = Window,
      community: Boolean = true,
      coreness: Boolean = true
  ): ujson.Obj =
    val o = obj(WireCodec.toJson(ResearcherMetrics(
      id,
      window,
      2L,
      1L,
      2L,
      1.0,
      1L,
      Vector(W1),
      2.0,
      ok(ComponentId.of(window, "graph-test-v1", seed)),
      if community then Some(ok(CommunityId.of(window, "graph-test-v1", MetricVersion, seed)))
      else None,
      None,
      None,
      if coreness then Some(1) else None,
      MetricVersion,
      provenance(run.runId, Fixtures.Snapshot, RecordKind.ResearcherMetrics.current, recordId = id)
    )))
    o("windowKey") = window.key
    // the eight Spark columns the core record does not have
    o("componentSize") = 3
    o("inLargestComponent") = true
    o("communitySize") = if community then ujson.Num(3) else ujson.Null
    o("crossCommunityDegree") = 0
    o("crossCommunityWeight") = 0
    o("otherCommunitiesConnected") = 0
    o("maximumTeamWorkCount") = 1
    o("oversizeWorkCount") = 0
    o

  /** The valid fixture graph for `run`: 3 researchers, 2 works, 4 mentions, a venue, an institution
    * and a topic; AUTHORED x4, RESOLVES_TO x4, PUBLISHED_IN x2, HAS_TOPIC x2, AFFILIATED_WITH x1,
    * COAUTHORED_WITH x2; researcher metrics for the three researchers in one window.
    */
  def graph(run: SparkRun): Tables =
    def e(
        t: EdgeType,
        from: String,
        to: String,
        ev: Vector[String],
        extra: Seq[(String, ujson.Value)] = Nil
    ) =
      edgeRow(run, t, from, to, ev, extra)
    // R1 has two mentions (M11, M21); R2 and R3 have one each
    val resolve = (m: String, r: String, clusterSize: Int) =>
      val (status, outcome, confidence) = resolution(clusterSize)
      e(
        EdgeType.ResolvesTo,
        m,
        r,
        Vector(m),
        Seq[(String, ujson.Value)](
          "matchOutcome" -> ujson.Str(outcome),
          "resolutionStatus" -> ujson.Str(status),
          "confidence" -> ujson.Num(confidence)
        )
      )
    val authored = (r: String, w: String, ms: Vector[String]) =>
      e(
        EdgeType.Authored,
        r,
        w,
        ms,
        Seq[(String, ujson.Value)](
          "matchOutcomes" -> ujson.Arr("ACCEPTED"),
          "maxConfidence" -> ujson.Num(0.9)
        )
      )
    Map(
      "nodes/researchers" -> Vector(
        researcherRow(run, R1, "Pell Ruskin", Vector(M11, M21), "LINKED"),
        researcherRow(run, R2, "Quorvane Tal", Vector(M12), "NO_CANDIDATE"),
        researcherRow(run, R3, "Sered Vask", Vector(M22), "NO_CANDIDATE")
      ),
      "nodes/works" -> Vector(
        workRow(run, W1, "On Sc Graphs", 2011),
        workRow(run, W2, "More Sc Graphs", 2012)
      ),
      "nodes/author_mentions" -> Vector(
        mentionRow(M11, W1, 1, "Pell Ruskin", R1, 2),
        mentionRow(M12, W1, 2, "Quorvane Tal", R2, 1),
        mentionRow(M21, W2, 1, "Pell Ruskin", R1, 2),
        mentionRow(M22, W2, 2, "Sered Vask", R3, 1)
      ),
      "nodes/venues" -> Vector(venueRow()),
      "nodes/institutions" -> Vector(institutionRow()),
      "nodes/topics" -> Vector(topicRow()),
      "edges/authored" -> Vector(
        authored(R1, W1, Vector(M11)),
        authored(R2, W1, Vector(M12)),
        authored(R1, W2, Vector(M21)),
        authored(R3, W2, Vector(M22))
      ),
      "edges/resolves_to" -> Vector(
        resolve(M11, R1, 2),
        resolve(M12, R2, 1),
        resolve(M21, R1, 2),
        resolve(M22, R3, 1)
      ),
      "edges/published_in" -> Vector(
        e(EdgeType.PublishedIn, W1, Venue1, Vector(W1)),
        e(EdgeType.PublishedIn, W2, Venue1, Vector(W2))
      ),
      "edges/has_topic" -> Vector(
        e(EdgeType.HasTopic, W1, Topic1, Vector(W1)),
        e(EdgeType.HasTopic, W2, Topic1, Vector(W2))
      ),
      "edges/affiliated_with" -> Vector(e(EdgeType.AffiliatedWith, R1, Inst1, Vector(M11, M21))),
      "edges/coauthor" -> Vector(
        coauthorRow(run, R1, R2, Vector(W1), count = 1, first = 2011, last = 2011),
        coauthorRow(run, R1, R3, Vector(W2), count = 1, first = 2012, last = 2012)
      ),
      "metrics/researcher" -> Vector(metricsRow(run, R1), metricsRow(run, R2), metricsRow(run, R3)),
      // listed in neptune.json since v3 (role evidence); never read, so no rows are needed
      "edges/coauthor_support" -> Vector.empty,
      "components/members" -> Vector.empty,
      "communities/members" -> Vector.empty
    )

  /** The `neptune.json` object for `tables` (Spark's exact fields). */
  def manifestJson(
      run: SparkRun,
      tables: Tables,
      scope: String = "bounded",
      status: String = "COMPLETE",
      loadable: Boolean = true,
      runFilePaths: (String, String) = DefaultRunFiles
  ): ujson.Obj =
    ujson.Obj(
      "manifestVersion" -> LoadManifests.Version,
      "target" -> "neptune",
      "runId" -> run.runId,
      "outputRoot" -> run.outputRoot,
      "tables" -> ujson.Arr.from(NeptuneTables.All.map(spec => tableJson(spec, tables))),
      "runScope" -> scope,
      "runScopeRule" -> Fixtures.SparkRunScopeRule,
      "runStatus" -> status,
      "loadable" -> loadable,
      "completionMarker" -> "_RUN_SUCCESS",
      "requiresCompletionMarker" -> true,
      "loadRule" -> "load only when runStatus is COMPLETE and the completion marker exists in outputRoot",
      "runFiles" -> ujson.Obj("runManifest" -> runFilePaths._1, "runMetrics" -> runFilePaths._2),
      "note" -> "fixture"
    )

  /** Where Spark writes the run files (`run/run-manifest.json`, `run/run-metrics.json`). */
  val DefaultRunFiles: (String, String) = ("run/run-manifest.json", "run/run-metrics.json")

  private def tableJson(spec: NeptuneTableSpec, tables: Tables): ujson.Value =
    def opt(o: Option[String]): ujson.Value = o.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    ujson.Obj(
      "name" -> spec.name,
      "path" -> spec.name,
      "format" -> "parquet",
      "rowCount" -> ujson.Num(tables.getOrElse(spec.name, Vector.empty).size.toDouble),
      "partitionColumns" -> ujson.Arr(),
      "schemaVersion" -> "spark-table-v1",
      "role" -> spec.role,
      "label" -> opt(spec.label),
      "idColumn" -> spec.idColumn,
      "fromColumn" -> opt(spec.fromColumn),
      "toColumn" -> opt(spec.toColumn)
    )

  /** A Spark run with a `neptune.json` written into its source store, and the rows. */
  final case class NeptuneRun(run: SparkRun, tables: Tables, rows: InMemoryGraphRowSource)

  def neptuneRun(
      scope: String = "bounded",
      status: String = "COMPLETE",
      loadable: Boolean = true,
      withMarker: Boolean = true,
      attempt: Int = 1,
      metricsSnapshot: String = Fixtures.Snapshot,
      inputSnapshots: Vector[String] = Fixtures.RealInputSnapshots,
      edit: Tables => Tables = identity,
      manifestEdit: ujson.Obj => Unit = _ => (),
      runFilePaths: (String, String) = DefaultRunFiles,
      editWithRun: (SparkRun, Tables) => Tables = (_, t) => t
  ): NeptuneRun =
    val run = Fixtures.sparkRun(
      scope = scope,
      status = status,
      loadable = loadable,
      withMarker = withMarker,
      attempt = attempt,
      metricsSnapshot = metricsSnapshot,
      inputSnapshots = inputSnapshots,
      runFilePaths = runFilePaths
    )
    val tables = editWithRun(run, edit(graph(run)))
    val m = manifestJson(run, tables, scope, status, loadable, runFilePaths)
    manifestEdit(m)
    Fixtures.write(
      run.store,
      run.key("load-manifests/neptune.json"),
      ujson.write(m, indent = 2) + "\n"
    )
    NeptuneRun(run, tables, new InMemoryGraphRowSource(tables))
