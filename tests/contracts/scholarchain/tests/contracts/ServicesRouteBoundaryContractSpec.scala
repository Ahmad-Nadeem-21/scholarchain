package scholarchain.tests.contracts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.tests.support.MrFixture

/** Phase 10 gate, "routes do not embed retrieval algorithms" (T1, item 10). The main sources of
  * `modules/services` may import from `rag` and `storage` only what is listed here, file by file,
  * each with the reason. The list was derived from the imports present when this test was written
  * (10b), and the test fails in both directions: an import that is not listed (new coupling), and a
  * listed import that is gone (the list must stay a record of the truth).
  *
  * Three further rules hold for every services main file, comments excluded:
  *   - no storage query-building or store-client identifier is named (query text, rendered queries,
  *     templates, executors, connections): a route reaches the graph only through the typed port
  *     methods (`ResearcherLookup`, `CoauthorsPageQuery`), and no Cypher keyword sequence is
  *     written;
  *   - no `rag` algorithm package other than the public API below is imported by any file: graph
  *     retrieval, resolution, verification, templates and chunking stay inside `rag`;
  *   - the stage agents and the semantic retriever (the pieces of the pipeline) are imported only
  *     by `ServiceComposition`, the composition root; routes and application services never
  *     construct them.
  *
  * Non-vacuity: every rule is shown to fire on a planted source, and the real tree is shown to have
  * imports of each kind (so the scan cannot pass on an empty parse).
  */
class ServicesRouteBoundaryContractSpec extends AnyFunSuite:
  private val root: Path =
    MrFixture.repoRoot.resolve("modules/services/src/main/scala/scholarchain/services")
  private val CompositionFile = "ServiceComposition.scala"

  /** The second composition root (A6 routing decision): it builds the concrete AWS-backed ports, so
    * it alone may name the executor and connection types and import `VectorSession`. Exactly this
    * path and exactly these names are exempt; every other file, including any other file under
    * `wiring/`, is held to the full rules.
    */
  private val AwsWiringFile = "wiring/AwsWiring.scala"
  private val OfflineMainFile = "offline/OfflineRetrievalServiceMain.scala"
  private val WiringExemptIdentifiers: Set[String] = Set(
    "ExecutorGraphReadPort",
    "ExecutorVectorQueryPort",
    "GraphQueryExecutor",
    "ReadOnlyGraphConnection",
    "VectorQueryExecutor"
  )
  private val WiringExemptRagImports: Set[String] = Set("scholarchain.rag.runtime.VectorSession")

  // ---------------------------------------------------------------- the allowed set

  private val rag = "scholarchain.rag."
  private val st = "scholarchain.storage."

  /** file (relative to the services package) -> import -> why that file needs it. */
  private val Allowed: Map[String, Map[String, String]] = Map(
    CompositionFile -> Map(
      s"${rag}evaluation.EvaluationBounds" -> "composition root: bounds of the retrieval-evaluation route, from configuration",
      s"${rag}evaluation.RetrievalEvaluator" -> "composition root: builds rag's evaluator over the pipeline's own stages (route enabled by configuration only)",
      s"${rag}answer.AnswerSynthesisAgent" -> "composition root: builds the synthesis stage the pipeline runs",
      s"${rag}embedding.PinnedQueryEmbedder" -> "composition root: pins the query embedder to the configured model",
      s"${rag}evidence.EvidenceBuilderAgent" -> "composition root: builds the evidence stage",
      s"${rag}graph.GraphSession" -> "ServicePorts: the type the graph open function returns",
      s"${rag}pipeline.ObjectStoreAnswerArchive" -> "composition root: the pipeline's answer archive over the object store port",
      s"${rag}pipeline.PipelineClock" -> "composition root: injects the service clock into the pipeline",
      s"${rag}pipeline.PipelineStores" -> "composition root: hands the store ports to the pipeline",
      s"${rag}pipeline.QueryPipeline" -> "composition root: the one pipeline all queries run through",
      s"${rag}pipeline.QueryRefWarning" -> "public pipeline hook type for P2-M1 visibility (metric and log); phase-11 R-R4/S-9s",
      s"${rag}pipeline.RuntimeLimits" -> "composition root: bounds the stages from configuration",
      s"${rag}plan.QueryPlannerAgent" -> "composition root: builds the planner stage",
      s"${rag}prompt.PromptLibrary" -> "composition root: loads the versioned prompts from the classpath",
      s"${rag}retrieval.SemanticRetriever" -> "composition root: wires the semantic retriever over the vector provider",
      s"${rag}runtime.PortRefresher" -> "port refresh (P-6): the provider every query and graph route reads from",
      s"${rag}runtime.RefreshOutcome" -> "result of opening the ports now",
      s"${rag}runtime.RuntimeHealth" -> "readiness input written by the refresher and the pipeline",
      s"${rag}runtime.VectorSession" -> "ServicePorts: the type the vector open function returns",
      s"${rag}semantic.SemanticContextAgent" -> "composition root: builds the semantic stage",
      s"${rag}semantic.SemanticContextBounds" -> "composition root: bounds the semantic stage from configuration",
      s"${st}StorageError" -> "typed error of the port open functions",
      s"${st}dynamodb.DynamoStore" -> "ServicePorts: the DynamoDB port",
      s"${st}dynamodb.LedgerLayout" -> "table layout, passed to the pipeline and the reads",
      s"${st}s3.ObjectStore" -> "ServicePorts: the ordinary S3 port",
      s"${st}s3.RuntimeKeys" -> "runtime key layout, passed to the pipeline and the reads",
      s"${st}vectors.EmbeddingTextSource" -> "ServicePorts: reads the text a vector hit points at"
    ),
    "graph/GraphRoutes.scala" -> Map(
      s"${rag}graph.GraphSession" -> "the session whose port the route calls and whose served windows it checks",
      s"${rag}runtime.PortRefresher" -> "the current graph session (refreshed outside the request)",
      s"${st}StorageError" -> "maps a typed port error to the API error",
      s"${st}neptune.read.CoauthorPage" -> "the page the port returns (cursor opaque)",
      s"${st}neptune.read.CoauthorView" -> "one neighbour, rendered to JSON",
      s"${st}neptune.read.CoauthorsPageQuery" -> "typed request to the port: no query text",
      s"${st}neptune.read.GraphQueryLimits" -> "the port's timeout range, a constant, not query building",
      s"${st}neptune.read.ResearcherLookup" -> "typed request to the port: no query text",
      s"${st}neptune.read.ResearcherView" -> "the node the port returns, rendered to JSON",
      s"${st}neptune.read.WindowMetricsView" -> "metrics the port returns, rendered field by field"
    ),
    "ops/OpsRoutes.scala" -> Map(
      s"${rag}prompt.PromptLibrary" -> "readiness: the required prompts are loaded",
      s"${rag}runtime.RuntimeHealth" -> "readiness: the health signal of the ports"
    ),
    "resilience/PortRefreshScheduler.scala" -> Map(
      s"${rag}runtime.PortRefresher" -> "the timer drives the refresher's tick",
      s"${rag}runtime.RefreshOutcome" -> "the tick's result"
    ),
    "query/QueryModel.scala" -> Map(
      s"${rag}json.StrictJson" -> "bounded strict JSON parse of the untrusted request body",
      s"${st}dynamodb.JobPhase" -> "job state names in the reply"
    ),
    "query/QueryService.scala" -> Map(
      s"${rag}answer.Abstentions" -> "the reason code that maps to 422 (a constant)",
      s"${rag}pipeline.PipelineResult" -> "the pipeline's result, mapped to a reply",
      s"${rag}pipeline.QueryPipeline" -> "the single entry point: run(request)",
      s"${rag}pipeline.QueryRequest" -> "the pipeline's request, built from the validated body",
      s"${st}StorageError" -> "typed port errors mapped to API errors",
      s"${st}dynamodb.DynamoStore" -> "session lookup for async replays",
      s"${st}dynamodb.JobPhase" -> "job state in the reply",
      s"${st}dynamodb.LedgerLayout" -> "table layout for the session lookup",
      s"${st}dynamodb.QuerySessions" -> "session lookup and the stored-answer hash",
      s"${st}dynamodb.SessionLookup" -> "result of the session lookup",
      s"${st}dynamodb.SessionRecord" -> "the stored session",
      s"${st}dynamodb.SessionStatus" -> "session status in a replay",
      s"${st}s3.ObjectRef" -> "locates the stored answer",
      s"${st}s3.ObjectStore" -> "reads the stored answer back",
      s"${st}s3.S3Location" -> "parses the stored answer's location"
    ),
    "query/Jobs.scala" -> Map(
      s"${st}dynamodb.JobPhase" -> "job state in the reply",
      s"${st}dynamodb.SessionRecord" -> "a job is a session"
    ),
    "read/StoreReads.scala" -> Map(
      s"${st}dynamodb.DynamoStore" -> "the read side's store port",
      s"${st}dynamodb.LedgerLayout" -> "table layout",
      s"${st}dynamodb.QuerySessions" -> "ID shape check and session lookup",
      s"${st}dynamodb.SessionLookup" -> "live or expired",
      s"${st}dynamodb.SessionRecord" -> "the stored session",
      s"${st}s3.ObjectStore" -> "the read side's object port",
      s"${st}s3.RuntimeKeys" -> "runtime key layout"
    ),
    "evidence/EvidenceRoute.scala" -> Map(
      s"${st}dynamodb.EvidenceIndex" -> "the principal-scoped evidence lookup",
      s"${st}dynamodb.EvidenceLookup" -> "found, expired or missing",
      s"${st}dynamodb.EvidenceView" -> "the item to render"
    ),
    "explain/ExplainRoute.scala" -> Map(
      s"${st}dynamodb.EvidenceBundles" -> "loads the integrity-checked stored bundle",
      s"${st}dynamodb.JobPhase" -> "status in the reply",
      s"${st}dynamodb.PlanRef" -> "the stored plan reference, rendered",
      s"${st}dynamodb.QueryLookup" -> "found, expired or missing incarnation",
      s"${st}dynamodb.QuerySessions" -> "lookupByQueryId: the incarnation's session and audit",
      s"${st}dynamodb.SessionRecord" -> "the stored session"
    ),
    "evaluation/EvaluationRoute.scala" -> Map(
      s"${rag}evaluation.EvaluationFailure" -> "rag's typed failure of an evaluation, mapped to a fixed ApiError",
      s"${rag}evaluation.EvaluationRequest" -> "the request rag's evaluator takes",
      s"${rag}evaluation.PlanSource" -> "rag's planner-or-scripted-plan choice",
      s"${rag}evaluation.RankedEvidence" -> "rag's ranked evidence entry, written to the response",
      s"${rag}evaluation.RankedId" -> "rag's ranked identifier entry, written to the response",
      s"${rag}evaluation.RankedList" -> "rag's ranked identifier list, written to the response",
      s"${rag}evaluation.RetrievalEvaluation" -> "rag's evaluation result, written to the response",
      s"${rag}evaluation.RetrievalEvaluator" -> "the evaluator the route calls; read-only, no synthesis",
      s"${rag}evaluation.RetrievalMode" -> "GRAPH_ONLY, VECTOR_ONLY, FUSED",
      s"${rag}json.StrictJson" -> "strict parse of the optional scripted plan body"
    ),
    "auth/ApiKeyAuth.scala" -> Map(
      s"${st}dynamodb.QuerySessions" -> "the principal format is storage's own check"
    ),
    AwsWiringFile -> Map(
      s"${rag}graph.GraphSession" -> "the type the graph open function returns",
      s"${rag}runtime.VectorSession" -> "the type the vector open function returns; imported only by the two composition files",
      s"${st}StorageError" -> "typed error of the port open functions",
      s"${st}aws.NeptuneAdapters" -> "composition root: NeptuneAdapters.reader, the read-only graph adapter",
      s"${st}aws.S3Adapters" -> "composition root: the ordinary S3 adapter",
      s"${st}aws.SecretSource" -> "composition root: the secret source the key reader uses",
      s"${st}aws.SecretsAdapters" -> "composition root: the Secrets Manager adapter",
      s"${st}aws.VectorAdapters" -> "composition root: the read-only vector adapters",
      s"${st}dynamodb.DynamoAdapters" -> "composition root: the DynamoDB adapter",
      s"${st}dynamodb.DynamoStore" -> "the DynamoDB port the factory returns",
      s"${st}dynamodb.LedgerLayout" -> "table layout passed to the ports",
      s"${st}dynamodb.RetryPolicy" -> "the one retry layer per port",
      s"${st}modelcall.BedrockLlmPort" -> "composition root: the Bedrock model port",
      s"${st}modelcall.SdkConverseClient" -> "composition root: the Bedrock Converse client",
      s"${st}modelcall.TitanTextEmbedder" -> "composition root: the Titan query embedder",
      s"${st}neptune.CredentialRef" -> "reader credential reference passed to the connection",
      s"${st}neptune.GraphEndpoint" -> "read endpoint of the graph connection",
      s"${st}neptune.GraphScope" -> "graph scope of the read-only connection",
      s"${st}neptune.ReadOnlyGraphConnection" -> "the read-only connection type; there is no writer variant here",
      s"${st}neptune.ReaderCredential" -> "the reader (not writer) credential",
      s"${st}neptune.read.ExecutorGraphReadPort" -> "composition root: the graph read port over the executor",
      s"${st}neptune.read.GraphQueryExecutor" -> "composition root: the executor type the factory returns; no query text is written",
      s"${st}s3.ObjectStore" -> "the ordinary S3 port the factory returns",
      s"${st}s3.RuntimeKeys" -> "runtime key layout passed to the ports",
      s"${st}vectors.DynamoVectorPointerReader" -> "composition root: pointer reader over the DynamoDB port",
      s"${st}vectors.ExecutorVectorQueryPort" -> "composition root: the vector query port over the executor",
      s"${st}vectors.ObjectStoreEmbeddingTextSource" -> "composition root: embedding text source over the object port",
      // offline Experiment E ledger-admitting vector executor and port builder moved here by human decision 6 (only AwsWiring may name the executors)
      s"${st}vectors.RawVectorHit" -> "offline Experiment E ledger-admitting vector executor and port builder moved here by human decision 6 (only AwsWiring may name the executors)",
      s"${st}vectors.RenderedVectorQuery" -> "offline Experiment E ledger-admitting vector executor and port builder moved here by human decision 6 (only AwsWiring may name the executors)",
      s"${st}vectors.VectorLimits" -> "offline Experiment E ledger-admitting vector executor and port builder moved here by human decision 6 (only AwsWiring may name the executors)",
      s"${st}vectors.VectorPointerReader" -> "offline Experiment E ledger-admitting vector executor and port builder moved here by human decision 6 (only AwsWiring may name the executors)",
      s"${st}vectors.VectorQueryPort" -> "offline Experiment E ledger-admitting vector executor and port builder moved here by human decision 6 (only AwsWiring may name the executors)",
      s"${st}vectors.ReadOnlyVectorConnection" -> "the read-only vector connection type",
      s"${st}vectors.VectorIndexAdmin" -> "the describe-only index admin",
      s"${st}vectors.VectorLayout" -> "vector index layout",
      s"${st}vectors.VectorQueryBounds" -> "bounds of the vector query from configuration",
      s"${st}vectors.VectorQueryExecutor" -> "composition root: the vector executor type the factory returns",
      s"${st}vectors.VectorReaderCredential" -> "the reader credential of the vector connection"
    ),
    // composition root for the offline Experiment E retriever (Phase 16 v2, review-07 M1 option a): builds the S3 Vectors read side and Titan embedder under the phase16-v2 spend ledger and quota lock; human decision on the sbt check failure
    OfflineMainFile -> {
      val m =
        "composition root for the offline Experiment E retriever (Phase 16 v2, review-07 M1 option a): builds the S3 Vectors read side and Titan embedder under the phase16-v2 spend ledger and quota lock; human decision on the sbt check failure"
      Map(
        s"${rag}offline.api.OfflinePorts" -> m,
        s"${rag}offline.api.OfflineRetrievalApp" -> m,
        s"${rag}offline.api.PortsFactory" -> m,
        s"${rag}offline.api.PortsRequest" -> m,
        s"${rag}offline.api.Refusal" -> m,
        s"${rag}offline.api.SpendHook" -> m,
        s"${rag}offline.api.VectorPorts" -> m,
        s"${st}StorageError" -> m,
        s"${st}aws.AwsProfileName" -> m,
        // opt-in to the redacted SDK cause chain for the laptop offline retriever only (human decision 1 on review-13)
        s"${st}aws.FailureRedaction" -> "opt-in to the redacted SDK cause chain for the laptop offline retriever only (human decision 1 on review-13)",
        s"${st}aws.VectorAdapters" -> m,
        s"${st}cli.LocalLoadConfig" -> m,
        s"${st}cli.LocalLoadEvidence" -> m,
        s"${st}cli.LocalLoadSettings" -> m,
        s"${st}dynamodb.RetryPolicy" -> m,
        s"${st}modelcall.Billing" -> m,
        s"${st}modelcall.RequestBudget" -> m,
        s"${st}modelcall.TitanTextEmbedder" -> m,
        s"${st}modelcall.TokenCountingEmbedder" -> m,
        s"${st}neptune.CredentialRef" -> m,
        s"${st}s3.RuntimeKeys" -> m,
        s"${st}spend.QuotaLock" -> m,
        s"${st}spend.SpendActivity" -> m,
        s"${st}spend.SpendBudget" -> m,
        s"${st}spend.SpendLedger" -> m,
        s"${st}spend.SpendPaths" -> m,
        s"${st}spend.SpendRecord" -> m,
        s"${st}vectors.LoadPricing" -> m,
        s"${st}vectors.ReadOnlyVectorConnection" -> m,
        s"${st}vectors.TokenEstimator" -> m,
        s"${st}vectors.VectorLayout" -> m,
        s"${st}vectors.VectorPointerReader" -> m,
        s"${st}vectors.VectorQueryBounds" -> m,
        s"${st}vectors.VectorQueryPort" -> m,
        s"${st}vectors.VectorReaderCredential" -> m,
        s"${st}vectors.VectorRunPointer" -> m
      )
    },
    "resilience/Resilience.scala" -> Map(
      s"${st}StorageError" -> "which storage errors are transient"
    ),
    "resilience/GuardedPorts.scala" -> Map(
      s"${st}StorageError" -> "port signatures",
      s"${st}dynamodb.AttrValue" -> "DynamoStore signature (decorator passes through)",
      s"${st}dynamodb.Condition" -> "DynamoStore signature",
      s"${st}dynamodb.DynamoItem" -> "DynamoStore signature",
      s"${st}dynamodb.DynamoLimits" -> "DynamoStore signature",
      s"${st}dynamodb.DynamoStore" -> "the port being decorated",
      s"${st}dynamodb.ItemKey" -> "DynamoStore signature",
      s"${st}dynamodb.QueryPage" -> "DynamoStore signature",
      s"${st}dynamodb.SortCondition" -> "DynamoStore signature",
      s"${st}dynamodb.TableDef" -> "DynamoStore signature",
      s"${st}dynamodb.WriteResult" -> "DynamoStore signature",
      s"${st}neptune.read.*" -> "GraphReadPort decorator names every typed query and view of the port; the identifier rule below shows no query-building name is used",
      s"${st}s3.ListPage" -> "ObjectStore signature",
      s"${st}s3.ObjectHead" -> "ObjectStore signature",
      s"${st}s3.ObjectRef" -> "ObjectStore signature",
      s"${st}s3.ObjectStore" -> "the port being decorated",
      s"${st}s3.ObjectStoreLimits" -> "ObjectStore signature",
      s"${st}s3.PutOutcome" -> "ObjectStore signature",
      s"${st}s3.StoredObject" -> "ObjectStore signature",
      s"${st}vectors.EmbeddingTextSource" -> "the text port being decorated",
      s"${st}vectors.EmbeddingWorkItem" -> "EmbeddingTextSource signature",
      s"${st}vectors.VectorQuery" -> "VectorQueryPort signature",
      s"${st}vectors.VectorQueryPort" -> "the port being decorated",
      s"${st}vectors.VectorQueryResult" -> "VectorQueryPort signature"
    )
  )

  /** Public rag API a route or application service may use (everything else in `rag` is the
    * retrieval, resolution, verification and rendering inside the pipeline).
    */
  private val PublicRag: Set[String] = Set(
    s"${rag}pipeline.QueryPipeline",
    s"${rag}pipeline.PipelineResult",
    s"${rag}pipeline.QueryRequest",
    s"${rag}runtime.PortRefresher",
    s"${rag}runtime.RefreshOutcome",
    s"${rag}runtime.RuntimeHealth",
    s"${rag}graph.GraphSession",
    s"${rag}prompt.PromptLibrary",
    s"${rag}json.StrictJson",
    s"${rag}answer.Abstentions",
    // rag's retrieval evaluator is its own public API for the evaluation route (services-v3)
    s"${rag}evaluation.EvaluationFailure",
    s"${rag}evaluation.EvaluationRequest",
    s"${rag}evaluation.PlanSource",
    s"${rag}evaluation.RankedEvidence",
    s"${rag}evaluation.RankedId",
    s"${rag}evaluation.RankedList",
    s"${rag}evaluation.RetrievalEvaluation",
    s"${rag}evaluation.RetrievalEvaluator",
    s"${rag}evaluation.RetrievalMode",
    // exactly the documented "public offline-evaluation API for the services composition root"
    // (OfflineRetrievalApi.scala, Phase 16 v2 review-07 M1 option a); no rag.offline internals, no wildcard
    s"${rag}offline.api.OfflineRetrievalApp",
    s"${rag}offline.api.PortsFactory",
    s"${rag}offline.api.PortsRequest",
    s"${rag}offline.api.OfflinePorts",
    s"${rag}offline.api.VectorPorts",
    s"${rag}offline.api.SpendHook",
    s"${rag}offline.api.Refusal"
  )

  /** Algorithm packages no services file may import from, except the named public types above. */
  private val AlgorithmPackages: Vector[String] =
    Vector("graph", "resolve", "verify", "templates", "chunking").map(p => s"$rag$p.")

  private val ForbiddenIdentifiers: Vector[String] = Vector(
    "GraphQueryText",
    "RenderedQuery",
    "GraphTemplate",
    "QueryParam",
    "GraphQueryExecutor",
    "ExecutorGraphReadPort",
    "ReadOnlyGraphConnection",
    "GraphQuery",
    "RankTexts",
    "ExecutorVectorQueryPort",
    "VectorQueryExecutor",
    "DeterministicRetrieval",
    "CollaborationMetricsAgent",
    "CommunityAnalystAgent",
    "PathFinderAgent",
    "ResearcherReads",
    "ResearcherResolver",
    "ClaimVerifier",
    "MetricGuard",
    "VerificationRules",
    "SummaryTemplate"
  )

  // ---------------------------------------------------------------- the scan

  private val ImportRe =
    """(?m)^[ \t]*import[ \t]+(scholarchain\.(?:rag|storage)(?:\.[A-Za-z0-9_]+)*?)(?:\.\{([^}]*)\}|\.(\*)|\.([A-Za-z0-9_]+))[ \t]*$""".r

  /** Fully qualified imports of `scholarchain.rag` and `scholarchain.storage` in `src`. */
  def importsOf(src: String): Vector[String] =
    ImportRe.findAllMatchIn(src).toVector.flatMap { m =>
      val base = m.group(1)
      Option(m.group(2)) match
        case Some(names) =>
          names.split(",").toVector.map(_.trim).filter(_.nonEmpty).map(n => s"$base.$n")
        case None => Vector(s"$base.${Option(m.group(3)).getOrElse(m.group(4))}")
    }

  def stripComments(src: String): String =
    src.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)(^|\\s)//.*$", "$1")

  def identifierHits(src: String, names: Vector[String]): Vector[String] =
    val code = stripComments(src)
    names.filter(n => s"\\b${java.util.regex.Pattern.quote(n)}\\b".r.findFirstIn(code).isDefined)

  def cypherHits(src: String): Vector[String] =
    val code = stripComments(src)
    Vector("""\bMATCH\s*\(""", """\bRETURN\s+\w""", """\bWHERE\s+\w+\.""", """\bMERGE\s*\(""")
      .filter(re => re.r.findFirstIn(code).isDefined)

  /** Problems of one file against its allowed imports. */
  def problems(file: String, src: String, allowed: Map[String, String]): Vector[String] =
    val imports = importsOf(src)
    val notListed = imports.filterNot(allowed.contains).map(i => s"$file: import not allowed: $i")
    val stale = allowed.keys.toVector.sorted.filterNot(imports.contains)
      .map(i => s"$file: allowed import not present (stale entry): $i")
    val algo = imports.filter(i =>
      AlgorithmPackages.exists(i.startsWith) && !PublicRag.contains(i)
    ).map(i => s"$file: imports retrieval/verification internals: $i")
    val composition =
      if file == CompositionFile then Vector.empty
      else
        imports.filter(i =>
          i.startsWith(rag) && !PublicRag.contains(i) &&
            !(file == AwsWiringFile && WiringExemptRagImports.contains(i))
        ).map(i => s"$file: only the composition root may import $i")
    val identifiers = identifierHits(src, ForbiddenIdentifiers)
      .filterNot(n => file == AwsWiringFile && WiringExemptIdentifiers.contains(n))
    notListed ++ stale ++ algo ++ composition ++
      identifiers.map(n => s"$file: names $n") ++
      cypherHits(src).map(n => s"$file: writes query text ($n)")

  private def files: Vector[(String, String)] =
    val s = Files.walk(root)
    try
      s.iterator.asScala.filter(p => Files.isRegularFile(p) && p.toString.endsWith(".scala"))
        .map(p =>
          root.relativize(p).toString.replace('\\', '/') -> new String(Files.readAllBytes(p), UTF_8)
        )
        .toVector.sortBy(_._1)
    finally s.close()

  // ---------------------------------------------------------------- tests

  test("the services main tree is where the test looks, and the scan sees real imports") {
    assert(Files.isDirectory(root))
    val fs = files
    assert(fs.size >= 20, fs.map(_._1).toString)
    val all = fs.flatMap((_, s) => importsOf(s))
    assert(
      all.exists(_.startsWith(rag)) && all.exists(_.startsWith(st)),
      "the import parser found nothing"
    )
    assert(fs.exists((n, s) => n == CompositionFile && importsOf(s).size >= 20))
  }

  test(
    "every rag and storage import of services main is on the justified list, and every listed import is still there"
  ) {
    val fs = files.toMap
    val unlisted = fs.keySet.filter(f => importsOf(fs(f)).nonEmpty && !Allowed.contains(f))
    assert(unlisted.isEmpty, s"files with imports and no entry: $unlisted")
    val missing = Allowed.keySet.filterNot(fs.contains)
    assert(missing.isEmpty, s"entries for files that do not exist: $missing")
    val all = Allowed.toVector.sortBy(_._1).flatMap((f, allowed) => problems(f, fs(f), allowed))
    assert(all.isEmpty, all.mkString("\n"))
    assert(
      Allowed.values.forall(_.values.forall(_.trim.length >= 10)),
      "every entry needs a reason"
    )
  }

  test(
    "routes and application services import nothing from rag that is not the public pipeline, refresher, health, prompt and JSON API"
  ) {
    val offenders =
      for
        (f, src) <- files
        if f != CompositionFile
        i <- importsOf(src)
        if i.startsWith(rag) && !PublicRag.contains(i) &&
          !(f == AwsWiringFile && WiringExemptRagImports.contains(i))
      yield s"$f: $i"
    assert(offenders.isEmpty, offenders.mkString("\n"))
  }

  test("no services main file names a storage query-building identifier or writes query text") {
    val bad = files.flatMap((f, s) =>
      identifierHits(s, ForbiddenIdentifiers)
        .filterNot(n => f == AwsWiringFile && WiringExemptIdentifiers.contains(n))
        .map(n => s"$f: $n") ++ cypherHits(s).map(n => s"$f: $n")
    )
    assert(bad.isEmpty, bad.mkString("\n"))
  }

  // ---------------------------------------------------------------- non-vacuity

  private val route = Map(s"${rag}pipeline.QueryPipeline" -> "the pipeline entry point")

  test(
    "control: a planted rag internals import, a planted query-text identifier and planted Cypher are all reported"
  ) {
    val clean = "package x\nimport scholarchain.rag.pipeline.QueryPipeline\nobject A\n"
    assert(problems("Route.scala", clean, route).isEmpty)
    val internals = clean + "import scholarchain.rag.graph.DeterministicRetrieval\n"
    val p1 = problems("Route.scala", internals, route)
    assert(
      p1.exists(_.contains("import not allowed")) && p1.exists(_.contains("internals")),
      p1.toString
    )
    assert(p1.exists(_.contains("names DeterministicRetrieval")) || p1.exists(
      _.contains("only the composition root")
    ))
    val agent = clean + "import scholarchain.rag.plan.QueryPlannerAgent\n"
    assert(problems("Route.scala", agent, route).exists(_.contains("only the composition root")))
    assert(problems(
      CompositionFile,
      agent,
      route + (s"${rag}plan.QueryPlannerAgent" -> "wiring in the root")
    )
      .isEmpty)
    val query =
      clean + "import scholarchain.storage.neptune.read.GraphQueryText\nval q = GraphQueryText.ResearcherById\n"
    val p2 = problems("Route.scala", query, route)
    assert(
      p2.exists(_.contains("names GraphQueryText")) && p2.exists(_.contains("import not allowed")),
      p2.toString
    )
    val cypher = clean + """val q = "MATCH (n:Researcher) WHERE n.id = 1 RETURN n""" + "\"\n"
    assert(problems("Route.scala", cypher, route).exists(_.contains("writes query text")))
    val brace = "import scholarchain.rag.verify.{ClaimVerifier, MetricGuard}\n"
    assert(importsOf(brace) == Vector(s"${rag}verify.ClaimVerifier", s"${rag}verify.MetricGuard"))
    // a listed import that disappears is reported as stale
    assert(problems("Route.scala", "package x\n", route).exists(_.contains("stale entry")))
    // comments do not count
    assert(identifierHits(
      "// GraphQueryText\n/* RenderedQuery */\nval a = 1\n",
      ForbiddenIdentifiers
    ).isEmpty)
    // and a wildcard is recorded as such
    assert(
      importsOf("import scholarchain.storage.neptune.read.*\n") == Vector(s"${st}neptune.read.*")
    )
    // a multi-line brace list is read whole
    val multi = "import scholarchain.storage.dynamodb.{\n  A,\n  B\n}\n"
    assert(importsOf(multi) == Vector(s"${st}dynamodb.A", s"${st}dynamodb.B"))
  }

  test(
    "planted: a rag.offline internal (or wildcard) import in a services main file is still reported"
  ) {
    val m = Map(s"${rag}offline.api.OfflineRetrievalApp" -> "documented public offline API")
    val ok = "import scholarchain.rag.offline.api.OfflineRetrievalApp\n"
    assert(problems("offline/X.scala", ok, m).isEmpty)
    for bad <- Vector(
        "scholarchain.rag.offline.OfflineRetriever",
        "scholarchain.rag.offline.*",
        "scholarchain.rag.offline.api.*",
        "scholarchain.rag.offline.api.InternalThing"
      )
    do
      val p = problems("offline/X.scala", ok + s"import $bad\n", m)
      assert(p.exists(_.contains(s"import not allowed: $bad")), s"$bad: $p")
      assert(p.exists(_.contains(s"only the composition root may import $bad")), s"$bad: $p")
    // and listing it in a justified-list does not make it public
    val listed = m + (s"${rag}offline.OfflineRetriever" -> "listed but not on the public API")
    assert(
      problems("offline/X.scala", ok + "import scholarchain.rag.offline.OfflineRetriever\n", listed)
        .exists(_.contains("only the composition root"))
    )
  }

  // ---------------------------------------------------------------- the AwsWiring exemption

  private val wiringAllowed = Allowed(AwsWiringFile)
  private val wiringImports: String =
    wiringAllowed.keys.toVector.sorted.map(i => s"import $i").mkString("\n") + "\n"
  private val wiringBody =
    "object W { val a: ExecutorGraphReadPort = ???; val b: ReadOnlyGraphConnection = ???; " +
      "val c: GraphQueryExecutor = ???; val d: ExecutorVectorQueryPort = ???; val e: VectorQueryExecutor = ??? }\n"

  test("control: AwsWiring.scala alone may name the executors and import VectorSession") {
    val src = "package x\n" + wiringImports + wiringBody
    val p = problems(AwsWiringFile, src, wiringAllowed)
    assert(p.isEmpty, p.toString)
  }

  test("planted: the same identifiers or VectorSession in any other services file still fail") {
    val src = "package x\n" + wiringImports + wiringBody
    for other <- Vector("wiring/OtherWiring.scala", "wiring/AwsWiring2.scala", "routes/Any.scala")
    do
      val p = problems(other, src, wiringAllowed)
      for n <- WiringExemptIdentifiers do
        assert(p.exists(_.contains(s"names $n")), s"$other: $n in $p")
      assert(
        p.exists(
          _.contains("only the composition root may import scholarchain.rag.runtime.VectorSession")
        ),
        s"$other: $p"
      )
    // the composition root keeps the identifier rule too
    val pc = problems(CompositionFile, src, wiringAllowed)
    assert(pc.exists(_.contains("names ExecutorGraphReadPort")), pc.toString)
    // VectorSession alone, listed, in a non-exempt file
    val vs = "import scholarchain.rag.runtime.VectorSession\n"
    val m = Map(s"${rag}runtime.VectorSession" -> "listed but not allowed outside roots")
    assert(problems("wiring/Other.scala", vs, m).exists(_.contains("only the composition root")))
    assert(problems(AwsWiringFile, vs, m).isEmpty)
    // the exemption covers those identifiers only: a query-building name still fails in AwsWiring
    for n <-
        Vector("GraphQueryText", "RenderedQuery", "GraphTemplate", "QueryParam", "ResearcherReads")
    do
      val p =
        problems(
          AwsWiringFile,
          "package x\n" + wiringImports + s"object W { val q = $n }\n",
          wiringAllowed
        )
      assert(p.exists(_.contains(s"names $n")), p.toString)
    // no other rag import is exempt, and query text is still refused
    val extra = "package x\n" + wiringImports + "import scholarchain.rag.plan.QueryPlannerAgent\n"
    assert(problems(
      AwsWiringFile,
      extra,
      wiringAllowed
    ).exists(_.contains("only the composition root may import")))
    val cy = "package x\n" + wiringImports + "object W { val q = \"MATCH (n) RETURN n\" }\n"
    assert(problems(AwsWiringFile, cy, wiringAllowed).exists(_.contains("writes query text")))
  }

  test(
    "planted: a new import in AwsWiring.scala that is not listed fails, and a removed one is stale"
  ) {
    val base = "package x\n" + wiringImports
    val added = base + "import scholarchain.storage.neptune.NeptuneLoader\n"
    assert(
      problems(AwsWiringFile, added, wiringAllowed)
        .exists(_.contains("import not allowed: scholarchain.storage.neptune.NeptuneLoader"))
    )
    val addedRag = base + "import scholarchain.rag.pipeline.QueryPipeline\n"
    assert(
      problems(AwsWiringFile, addedRag, wiringAllowed)
        .exists(_.contains("import not allowed: scholarchain.rag.pipeline.QueryPipeline"))
    )
    val removed = base.replace("import scholarchain.storage.aws.S3Adapters\n", "")
    assert(
      problems(AwsWiringFile, removed, wiringAllowed).exists(
        _.contains("allowed import not present (stale entry): scholarchain.storage.aws.S3Adapters")
      )
    )
  }

  /** Runtime is read-only and fake-free: names that must never appear in code (comments excluded).
    */
  def readOnlyViolations(src: String): Vector[String] =
    val code = stripComments(src)
    Vector(
      "NeptuneAdapters.loader" -> """\bNeptuneAdapters\s*\.\s*(loader\b|\{[^}]*\bloader\b)""",
      "a loader factory" -> """\bloader\b""",
      "a Writer connection or credential" -> """\b\w*Writer\w*\b""",
      "VectorAdapters.writeSide" -> """\bwriteSide\b""",
      "a storage InMemory fake" -> """\bInMemory\w*"""
    ).collect { case (label, re) if re.r.findFirstIn(code).isDefined => label }

  test("AwsWiring.scala never names the Neptune loader, a Writer, writeSide, or an InMemory fake") {
    val src = new String(Files.readAllBytes(root.resolve(AwsWiringFile)), UTF_8)
    val v = readOnlyViolations(src)
    assert(v.isEmpty, v.toString)
    // non-vacuity: the file builds the reader, and a comment that mentions the loader is skipped
    assert("""\bNeptuneAdapters\.reader\b""".r.findFirstIn(stripComments(src)).isDefined)
    assert(src.contains("never the loader"))
  }

  test("planted: each read-only violation in AwsWiring-like source is reported") {
    val cases = Vector(
      "val l = NeptuneAdapters.loader(aws)" -> "NeptuneAdapters.loader",
      "import scholarchain.storage.aws.NeptuneAdapters.{reader, loader}" -> "NeptuneAdapters.loader",
      "val c: WriterCredential = ???" -> "Writer",
      "val c = NeptuneWriterConnection(x)" -> "Writer",
      "val c = VectorWriterCredential(x)" -> "Writer",
      "val w = VectorAdapters.writeSide(x)" -> "writeSide",
      "val s = new InMemoryDynamoStore" -> "InMemory",
      "val s = InMemoryObjectStore()" -> "InMemory"
    )
    for (code, label) <- cases do
      val v = readOnlyViolations("object W { " + code + " }\n")
      assert(v.exists(_.contains(label)), s"$code -> $v")
    assert(readOnlyViolations("object W { val r = NeptuneAdapters.reader(a, b, c) }").isEmpty)
    assert(readOnlyViolations("// NeptuneAdapters.loader InMemoryX WriterY\nobject W\n").isEmpty)
  }
