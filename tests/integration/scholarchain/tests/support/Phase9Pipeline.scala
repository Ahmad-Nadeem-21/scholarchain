package scholarchain.tests.support

import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable

import scholarchain.core.config.{DeploymentEnvironment, StorageSettings}
import scholarchain.core.ids.{CanonicalOrder, ContentHash}
import scholarchain.core.model.{EvidenceBundle, EvidenceItem, QueryAudit, RunScope}
import scholarchain.core.modelcall.{
  DeterministicLlm,
  LlmPort,
  LlmRequest,
  LlmResponse,
  ModelCallError,
  TokenUsage
}
import scholarchain.rag.answer.AnswerSynthesisAgent
import scholarchain.rag.evidence.EvidenceBuilderAgent
import scholarchain.rag.graph.GraphSession
import scholarchain.rag.pipeline.{
  ObjectStoreAnswerArchive,
  PipelineClock,
  PipelineResult,
  PipelineStores,
  QueryPipeline,
  QueryRequest
}
import scholarchain.storage.dynamodb.{
  InMemoryDynamoStore,
  LedgerLayout,
  QueryAudits,
  QuerySessions,
  SessionLookup,
  SessionRecord
}
import scholarchain.storage.neptune.read.{GraphReadPort, InMemoryGraphQueryExecutor}
import scholarchain.storage.s3.{InMemoryObjectStore, KeyLayout}

/** One synthesis prompt as the model received it, parsed back into its data lines (the scripted
  * model reads the same lines a real one would).
  */
final case class GLine(
    id: String,
    tpe: String,
    kind: String,
    subjects: Vector[String],
    text: ujson.Value
)
final case class SLine(id: String, tpe: String, subjects: Vector[String], text: String)

final class PromptView(val prompt: String):
  private def block(name: String): Vector[String] =
    val begin = s"<<<${name}_BEGIN>>>\n"
    val i = prompt.indexOf(begin)
    if i < 0 then Vector.empty
    else
      val from = i + begin.length
      val j = prompt.indexOf(s"\n<<<${name}_END>>>", from)
      if j < 0 then Vector.empty
      else prompt.substring(from, j).split("\n").toVector.filter(_.startsWith("{"))

  private def subjects(v: ujson.Value): Vector[String] = v("subjectIds").arr.map(_.str).toVector

  val graph: Vector[GLine] = block("GRAPH_EVIDENCE").map { l =>
    val v = ujson.read(l)
    GLine(
      v("evidenceId").str,
      v("evidenceType").str,
      v("evidenceKind").str,
      subjects(v),
      v("text")
    )
  }
  val semantic: Vector[SLine] = block("SEMANTIC_CONTEXT").map { l =>
    val v = ujson.read(l)
    SLine(v("evidenceId").str, v("evidenceType").str, subjects(v), v("text").str)
  }
end PromptView

/** Evidence descriptors: a short, stable name of WHAT an evidence item is, built only from the
  * item's stored facts (never from its ID), so the benchmark can say which items it expects.
  *
  * `m|<group>|<researcherId>|<window>`, `rank|<metric>|<window>|<limit>`,
  * `edge|<idA>|<idB>|<window>`, `path|<id>><id>...|<window>`, `pathsearch|<idA>|<idB>|<window>`,
  * `id|<researcherId>`, `idname|<lookupKey>`, `sem|<documentType>|<entityId>|<window or ->`.
  */
object Descriptors:
  def windowKey(v: ujson.Value): String = s"${v("startYear").num.toInt}-${v("endYear").num.toInt}"

  private def pair(a: String, b: String): (String, String) =
    CanonicalOrder.pair(a, b).fold(_ => (a, b), identity)

  def ofLine(l: GLine): String =
    val t = l.text
    if l.tpe == "IDENTITY_MATCH" then
      l.subjects.headOption.fold(s"idname|${t("lookupKey").str}")(r => s"id|$r")
    else
      l.kind match
        case "GRAPH_METRIC" | "COMMUNITY_FACTS" | "ZERO_PUBLICATIONS" =>
          s"m|${t("measureGroup").str}|${t("researcherId").str}|${windowKey(t("window"))}"
        case "RANKING" =>
          s"rank|${t("metric").str}|${windowKey(t("window"))}|${t("limit").num.toInt}"
        case "COAUTHOR_EDGE" =>
          s"edge|${t("researcherA").str}|${t("researcherB").str}|${windowKey(t("window"))}"
        case "PATH_RESULT" =>
          val hops = t("hops").arr
          val nodes = hops.head("fromId").str +: hops.map(_("toId").str).toVector
          s"path|${nodes.mkString(">")}|${windowKey(t("window"))}"
        case "PATH_SEARCH_BOUNDS" =>
          val (a, b) = pair(t("sourceId").str, t("targetId").str)
          s"pathsearch|$a|$b|${windowKey(t("window"))}"
        case other => s"unknown|$other"

  def ofItem(e: EvidenceItem): String =
    def a(k: String): String = e.attributes.getOrElse(k, s"<no $k>")
    if e.evidenceType.wire == "IDENTITY_MATCH" then
      e.subjectIds.headOption.fold(s"idname|${a("lookupKey")}")(r => s"id|$r")
    else
      a("evidenceKind") match
        case "GRAPH_METRIC" | "COMMUNITY_FACTS" | "ZERO_PUBLICATIONS" =>
          s"m|${a("measureGroup")}|${a("researcherId")}|${a("window")}"
        case "RANKING" => s"rank|${a("metric")}|${a("window")}|${a("limit")}"
        case "COAUTHOR_EDGE" => s"edge|${a("researcherA")}|${a("researcherB")}|${a("window")}"
        case "PATH_RESULT" =>
          s"path|${e.graphPath.getOrElse(Vector.empty).mkString(">")}|${a("window")}"
        case "PATH_SEARCH_BOUNDS" =>
          val (x, y) = pair(a("sourceId"), a("targetId"))
          s"pathsearch|$x|$y|${a("window")}"
        case other => s"unknown|$other"

  def ofSemantic(e: EvidenceItem): String =
    def a(k: String): String = e.attributes.getOrElse(k, "-")
    s"sem|${a("documentType")}|${a("entityId")}|${a("windowKey")}"

  /** The researcher ID of a fixture person key; any other string is a literal. */
  def person(p: String): String =
    if Phase9Graph.Anchors.contains(p) then Phase9Graph.id(p) else p

  /** An expected descriptor (written with person keys) turned into the actual form. */
  def expected(d: String): String =
    val parts = d.split("\\|", -1).toVector
    parts.head match
      case "m" => s"m|${parts(1)}|${person(parts(2))}|${parts(3)}"
      case "rank" => d
      case "edge" =>
        val (a, b) = pair(person(parts(1)), person(parts(2)))
        s"edge|$a|$b|${parts(3)}"
      case "path" => s"path|${parts(1).split(">").map(person).mkString(">")}|${parts(2)}"
      case "pathsearch" =>
        val (a, b) = pair(person(parts(1)), person(parts(2)))
        s"pathsearch|$a|$b|${parts(3)}"
      case "name" => s"idname|${parts(1)}"
      case _ => s"id|${person(d)}"

  /** True if the actual descriptor is the expected one (a trailing `|*` matches any last field). */
  def matches(exp: String, act: String): Boolean =
    exp == act || (exp.endsWith("|*") && act.startsWith(exp.dropRight(1)))

  /** Set comparison with `*` wildcards: same size and a distinct match for each expected one. */
  def sameSet(expected: Vector[String], actual: Vector[String]): Boolean =
    expected.size == actual.size && {
      val left = mutable.ArrayBuffer.from(actual)
      expected.forall { e =>
        val i = left.indexWhere(matches(e, _))
        if i < 0 then false
        else
          left.remove(i)
          true
      }
    }
end Descriptors

/** Routes the planner and the synthesis stage to their scripted replies. The planner repeats one
  * reply to every request (like an obedient model asked again after a refusal); the synthesis stage
  * goes to `synthesis`, keyed by the stage's system prompt.
  */
final class Models(
    plannerReply: String,
    val synthesis: LlmPort,
    planner: Option[LlmPort] = None
) extends LlmPort:
  // with a real planner port (the Bedrock spike harness) the identity is that port's
  val model = planner.fold(Phase9Support.model)(_.model)
  val plannerRequests: mutable.ArrayBuffer[LlmRequest] = mutable.ArrayBuffer.empty
  val synthesisRequests: mutable.ArrayBuffer[LlmRequest] = mutable.ArrayBuffer.empty

  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
    if request.system.exists(_.startsWith(Models.SynthesisSystemStart)) then
      synthesisRequests += request
      synthesis.complete(request)
    else
      plannerRequests += request
      planner match
        case Some(real) => real.complete(request)
        case None => Right(LlmResponse(plannerReply, model, Some(TokenUsage(1, 1)), false))

object Models:
  val SynthesisSystemStart = "You are the claim recorder of ScholarChain"

/** A synthesis model that records the prompt and answers with no claims (pass 1 of a run). */
final class RecordingSynthesis extends LlmPort:
  val model = Phase9Support.model

  /** The FIRST request (a retry's prompt carries a notice). */
  var last: Option[LlmRequest] = None
  def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
    if last.isEmpty then last = Some(request)
    val limitation = ClaimScript.record("LIMITATION", limitationCode = Some("EVIDENCE_INCOMPLETE"))
    Right(
      LlmResponse(
        ClaimScript.reply(Vector(limitation)),
        model,
        Some(TokenUsage(1, 1)),
        false
      )
    )

/** The scripted claims of one question, written as data (see benchmark-part2.json) and turned into
  * the model's JSON reply against the prompt the model received.
  */
object ClaimScript:
  val Fabricated: String = "ev:v1:" + "f" * 32

  private def render(v: ujson.Value): String = v match
    case ujson.Str(s) => s
    case other => ujson.write(other)

  private def firstGraph(cited: Vector[String], view: PromptView): Option[GLine] =
    cited.flatMap(id => view.graph.find(_.id == id)).headOption

  private def pathNodes(view: PromptView): Vector[String] =
    val l = view.graph.find(_.kind == "PATH_RESULT").getOrElse(
      throw new AssertionError("no PATH_RESULT line in the prompt")
    )
    val hops = l.text("hops").arr
    hops.head("fromId").str +: hops.map(_("toId").str).toVector

  def cite(token: String, view: PromptView): String =
    if token == "FABRICATED" then Fabricated
    else if token.startsWith("ev:") then token
    else if token == "@path" then
      view.graph.find(_.kind == "PATH_RESULT").map(_.id).getOrElse(
        throw new AssertionError("no PATH_RESULT line in the prompt")
      )
    else if token.startsWith("sem|") then
      val p = token.split("\\|", -1)
      val subject = if p(2) == "*" then None else Some(Descriptors.person(p(2)))
      view.semantic.find(s =>
        s.tpe == p(1) && subject.forall(
          s.subjects.contains
        ) && (p(3) == "-" || s.text.contains(p(3)))
      ).map(_.id).getOrElse(throw new AssertionError(s"no semantic line for $token"))
    else
      val want = Descriptors.expected(token)
      view.graph.find(l => Descriptors.matches(want, Descriptors.ofLine(l))).map(_.id)
        .getOrElse(throw new AssertionError(s"no graph line for $token"))

  private def window(w: String): ujson.Value = ujson.Str(w)

  val SchemaVersion: String = "answer-synthesis-output-v3"

  /** One claim DSL record with every slot a claim of any kind can use (decision D-05: there is no
    * text field). It is the test-side description of ONE claim, not the wire shape: since
    * answer-synthesis-output-v3 (phase-15 D-07) the wire has one array per claim kind and each kind
    * only its own slots, so [[reply]] turns the records into the v3 arrays ([[toV3]]). Nothing here
    * is derived from the verifier; a test passes exactly the slots it wants. A slot a kind does not
    * have is dropped by [[toV3]] (it is not expressible in v3); a slot a kind requires and the
    * record leaves null is sent as null, so the closed schema refuses the reply (never coerced).
    */
  def record(
      claimType: String,
      evidenceIds: Vector[String] = Vector.empty,
      metric: Option[String] = None,
      metricVersion: Option[String] = None,
      value: Option[String] = None,
      window: Option[String] = None,
      baseWindow: Option[String] = None,
      researcherIds: Vector[String] = Vector.empty,
      pathNodes: Vector[String] = Vector.empty,
      rankPositions: Vector[Int] = Vector.empty,
      hopCount: Option[Int] = None,
      jointCount: Option[Int] = None,
      shortest: Option[Boolean] = None,
      limitationCode: Option[String] = None,
      identityStance: Option[String] = None
  ): ujson.Obj =
    def str(o: Option[String]): ujson.Value = o.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    def int(o: Option[Int]): ujson.Value = o.fold[ujson.Value](ujson.Null)(ujson.Num(_))
    def win(o: Option[String]): ujson.Value = o.fold[ujson.Value](ujson.Null)(w => this.window(w))
    ujson.Obj(
      "claimType" -> claimType,
      "evidenceIds" -> ujson.Arr.from(evidenceIds.map(ujson.Str(_))),
      "metric" -> str(metric),
      "metricVersion" -> str(metricVersion),
      "value" -> str(value),
      "window" -> win(window),
      "baseWindow" -> win(baseWindow),
      "researcherIds" -> ujson.Arr.from(researcherIds.map(ujson.Str(_))),
      "pathNodes" -> ujson.Arr.from(pathNodes.map(ujson.Str(_))),
      "rankPositions" -> ujson.Arr.from(rankPositions.map(ujson.Num(_))),
      "hopCount" -> int(hopCount),
      "jointCount" -> int(jointCount),
      "shortest" -> shortest.fold[ujson.Value](ujson.Null)(ujson.Bool(_)),
      "limitationCode" -> str(limitationCode),
      "identityStance" -> str(identityStance)
    )

  /** The 16 v3 arrays, one per claim type, in the order SynthesisOutput.decode hands the claims on
    * (rag-r2: there is no `claimType` field on the wire any more; the array says the type).
    */
  val ArrayOrder: Vector[String] = Vector(
    "identityClaims",
    "metricClaims",
    "teamSizeClaims",
    "componentClaims",
    "communityClaims",
    "bridgeClaims",
    "kcoreClaims",
    "rankingClaims",
    "temporalClaims",
    "coauthorClaims",
    "pathClaims",
    "noPathWithinBoundsClaims",
    "noPathExistsClaims",
    "contextClaims",
    "windowCoverageClaims",
    "limitationClaims"
  )

  /** The array of a DSL record: by claim type, and for LIMITATION by its code (WINDOW_COVERAGE has
    * its own array). An unknown type has no array; [[toV3]] puts it in metricClaims with a smuggled
    * `claimType` key so that the closed schema refuses it.
    */
  def arrayOf(claimType: String, limitationCode: Option[String] = None): String = claimType match
    case "IDENTITY" => "identityClaims"
    case "METRIC" => "metricClaims"
    case "TEAM_SIZE" => "teamSizeClaims"
    case "COMPONENT" => "componentClaims"
    case "COMMUNITY" => "communityClaims"
    case "BRIDGE" => "bridgeClaims"
    case "KCORE" => "kcoreClaims"
    case "RANKING" => "rankingClaims"
    case "TEMPORAL" => "temporalClaims"
    case "COAUTHOR" => "coauthorClaims"
    case "PATH" => "pathClaims"
    case "NO_PATH_WITHIN_BOUNDS" => "noPathWithinBoundsClaims"
    case "NO_PATH_EXISTS" => "noPathExistsClaims"
    case "CONTEXT" => "contextClaims"
    case "LIMITATION" =>
      if limitationCode.contains("WINDOW_COVERAGE") then "windowCoverageClaims"
      else "limitationClaims"
    case _ => "metricClaims"

  /** The array of a DSL record object. */
  def arrayOfRecord(r: ujson.Obj): String =
    arrayOf(
      r.value("claimType").str,
      r.value.get("limitationCode").collect { case ujson.Str(x) => x }
    )

  private val KnownTypes: Set[String] = Set(
    "IDENTITY",
    "METRIC",
    "TEAM_SIZE",
    "COMPONENT",
    "COMMUNITY",
    "BRIDGE",
    "KCORE",
    "RANKING",
    "TEMPORAL",
    "COAUTHOR",
    "PATH",
    "NO_PATH_WITHIN_BOUNDS",
    "NO_PATH_EXISTS",
    "CONTEXT",
    "LIMITATION"
  )

  private val DslKeys: Set[String] = Set(
    "claimType",
    "evidenceIds",
    "metric",
    "metricVersion",
    "value",
    "window",
    "baseWindow",
    "researcherIds",
    "pathNodes",
    "rankPositions",
    "hopCount",
    "jointCount",
    "shortest",
    "limitationCode",
    "identityStance"
  )

  /** One DSL record as the v3 claim object of its array (required slots always present, possibly
    * null; optional slots only when set). Keys outside the DSL are copied through so a test can
    * smuggle one and see the closed schema refuse it.
    */
  def toV3(rec: ujson.Obj): ujson.Obj =
    val r = rec.value
    val tpe = r("claimType").str
    val array = arrayOfRecord(rec)
    def get(k: String): ujson.Value = r.getOrElse(k, ujson.Null)
    def has(k: String): Boolean = r.get(k).exists {
      case ujson.Null => false
      case ujson.Arr(a) => a.nonEmpty
      case _ => true
    }
    val ids = r("researcherIds") match
      case ujson.Arr(a) => a
      case _ => ujson.Arr().value
    val out = ujson.Obj()
    def req(k: String): Unit = out(k) = get(k)
    def opt(k: String): Unit = if has(k) then out(k) = get(k)
    def one(): Unit = if ids.size == 1 then out("researcherId") = ids.head
    def implied(): Unit =
      req("evidenceIds"); one(); req("value"); req("window"); opt("metricVersion")
    array match
      case "identityClaims" =>
        req("evidenceIds"); one(); req("identityStance")
      case "metricClaims" | "teamSizeClaims" =>
        req("evidenceIds"); one(); req("metric"); req("value"); req("window"); opt("metricVersion")
        if !KnownTypes.contains(tpe) then out("claimType") = tpe // an unknown type: refused
      case "componentClaims" | "communityClaims" | "bridgeClaims" | "kcoreClaims" =>
        implied() // the metric is implied by the array: a metric in the DSL record is dropped
      case "rankingClaims" =>
        req("evidenceIds"); req("metric"); req("window")
        out("researcherIds") = get("researcherIds")
        req("rankPositions"); req("value"); opt("metricVersion")
      case "temporalClaims" =>
        req("evidenceIds"); one(); req("metric"); req("window"); req("baseWindow"); req("value")
        // temporalClaims has no metricVersion (rag-r2 M2): a DSL metricVersion is sent as is, so
        // the closed schema refuses the reply
        opt("metricVersion")
      case "coauthorClaims" =>
        req("evidenceIds"); out("researcherIds") = get("researcherIds"); req("window")
        req("jointCount")
      case "pathClaims" =>
        req("evidenceIds"); req("pathNodes"); req("hopCount"); req("window"); req("shortest")
      case "noPathWithinBoundsClaims" | "noPathExistsClaims" =>
        req("evidenceIds"); req("pathNodes"); req("window")
      case "contextClaims" =>
        req("evidenceIds")
      case "windowCoverageClaims" =>
        req("window"); opt("evidenceIds")
      case _ => // limitationClaims
        req("limitationCode"); opt("evidenceIds")
        // a window on limitationClaims is refused by the schema: sent as is
        opt("window")
    r.foreach((k, v) => if !DslKeys.contains(k) then out(k) = v)
    out

  /** The v3 reply object for DSL records: one array per kind that has a claim, claims of a kind in
    * the order given. (The decoder hands the arrays on in [[ArrayOrder]], not in the order of
    * `claims`.)
    */
  def replyObject(claims: Vector[ujson.Obj]): ujson.Obj =
    val body = ujson.Obj("schemaVersion" -> SchemaVersion)
    ArrayOrder.foreach { a =>
      val mine = claims.filter(c => arrayOfRecord(c) == a)
      if mine.nonEmpty then body(a) = ujson.Arr.from(mine.map(toV3))
    }
    body

  /** One claim as the model would write it, from a benchmark spec (see benchmark-part2.json). The
    * spec has no `text`: a v2 claim has no words. Keys: type, cite, metric, metricVersion, value,
    * window, baseWindow, who, path, rankPositions, hopCount, jointCount, shortest, limitationCode,
    * identityStance. `@`-references read the first cited graph line of the prompt.
    */
  def claim(spec: ujson.Value, view: PromptView): ujson.Obj =
    val obj = spec.obj
    require(!obj.contains("text"), "a v2 claim spec has no text")
    def strs(k: String): Vector[String] =
      obj.get(k).map(_.arr.map(_.str).toVector).getOrElse(Vector.empty)
    val ids = strs("cite").map(cite(_, view))
    val first = firstGraph(ids, view)
    def rows: Vector[ujson.Value] =
      first.map(_.text("rows").arr.toVector).getOrElse(Vector.empty)
    val value: Option[String] = obj.get("value").map(_.str) match
      case None => None
      case Some("@rows.0.value") => Some(render(rows.head("value")))
      case Some(f) if f.startsWith("@") =>
        Some(render(first.getOrElse(throw new AssertionError("no graph line")).text(f.drop(1))))
      case Some(lit) => Some(lit)
    val who = strs("who").flatMap { w =>
      if w.startsWith("@rows:") then rows.take(w.drop(6).toInt).map(_("researcherId").str)
      else if w.startsWith("@row:") then Vector(rows(w.drop(5).toInt)("researcherId").str)
      else Vector(Descriptors.person(w))
    }
    val path = strs("path").flatMap {
      case "@path" => pathNodes(view)
      case "@pathScrambled" =>
        val n = pathNodes(view)
        // the hops out of order: the middle node moved to the end
        n.head +: n.drop(2) :+ n(1)
      case p => Vector(Descriptors.person(p))
    }
    val positions: Vector[Int] =
      obj.get("rankPositions").map(_.arr.toVector).getOrElse(Vector.empty).flatMap {
        case ujson.Str(w) if w.startsWith("@rows:") =>
          rows.take(w.drop(6).toInt).map(_("position").num.toInt)
        case n => Vector(n.num.toInt)
      }
    def intOf(k: String): Option[Int] = obj.get(k).map {
      case ujson.Str(f) if f.startsWith("@") =>
        first.getOrElse(throw new AssertionError("no graph line")).text(f.drop(1)).num.toInt
      case n => n.num.toInt
    }
    record(
      obj("type").str,
      ids,
      obj.get("metric").map(_.str),
      obj.get("metricVersion").map(_.str),
      value,
      obj.get("window").map(_.str),
      obj.get("baseWindow").map(_.str),
      who,
      path,
      positions,
      intOf("hopCount"),
      intOf("jointCount"),
      obj.get("shortest").map(_.bool),
      obj.get("limitationCode").map(_.str),
      obj.get("identityStance").map(_.str)
    )

  def reply(claims: Vector[ujson.Obj]): String = ujson.write(replyObject(claims))
end ClaimScript

/** What to run: one question through the whole pipeline, with the planner reply and the synthesis
  * claims scripted. `claims` is called with the prompt the synthesis stage received (None when the
  * stage was not called) and returns the model's claim objects.
  */
final case class RunSpec(
    queryId: String,
    question: String,
    plannerReply: String,
    claims: Option[PromptView] => Vector[ujson.Obj] = _ => Vector.empty,
    env: Map[String, String] = Map.empty,
    dep: () => Phase9Vectors.Dep = () => Phase9Vectors.standard,
    portWrap: GraphReadPort => GraphReadPort = identity,
    // the loaded graph the run reads (default: windows 2020-2021 and 2022-2023)
    graph: () => Phase9Graph.GraphFixture = () => Phase9Graph.default,
    // T-B: another semantic agent over the deployment (a wrapped port, another query model)
    semantic: Option[(
        Phase9Vectors.Dep,
        scholarchain.rag.pipeline.RuntimeLimits,
        () => Long
    ) => scholarchain.rag.semantic.SemanticContextAgent] =
      None
)

/** One complete in-process pipeline over the real storage path: the real planner, resolver,
  * retrieval, semantic stage, builder, synthesis, verifier, archive and audit, the real read port
  * over the loaded Neptune graph (in-memory executor), the real vector query port over the loaded
  * vector store, in-memory DynamoDB and ordinary S3.
  */
final class Phase9Rig(spec: RunSpec, synthesis: LlmPort, plannerLlm: Option[LlmPort] = None):
  val lim = Phase9Support.limits(spec.env)
  val models = new Models(spec.plannerReply, synthesis, plannerLlm)
  private def stepClock(): () => Long =
    val t = new AtomicLong(0L)
    () => t.addAndGet(1_000_000L)
  val planner = scholarchain.rag.plan.QueryPlannerAgent
    .create(models, Phase9Support.library, lim, stepClock())
    .fold(ps => sys.error(ps.mkString("; ")), identity)
  val synthesisAgent = AnswerSynthesisAgent
    .create(models, Phase9Support.library, lim, stepClock())
    .fold(ps => sys.error(ps.mkString("; ")), identity)

  val ledger = new LedgerLayout("sc-test", DeploymentEnvironment.Dev, RunScope.Bounded)
  val keys = new KeyLayout(
    StorageSettings("sc-test-raw", "sc-test-curated", "sc-test-artifacts"),
    DeploymentEnvironment.Dev,
    RunScope.Bounded
  )
  val dynamo = new InMemoryDynamoStore(
    ledger.allTables.fold(e => throw new AssertionError(e.message), identity).toSet
  )
  val objects = new InMemoryObjectStore(Set("sc-test-raw", "sc-test-curated", "sc-test-artifacts"))

  /** The graph executor of this query: it keeps every rendered query it received. */
  private val graphFixture = spec.graph()
  val graphExecutor: InMemoryGraphQueryExecutor = graphFixture.executor()
  val dep: Phase9Vectors.Dep = spec.dep()
  private val real = graphFixture.port(graphExecutor)
  private val graphSession = GraphSession(
    spec.portWrap(real),
    real.pointer.runId,
    real.pointer.windows,
    real.pointer.generation,
    () => real.retries
  )
  val pipeline = new QueryPipeline(
    planner,
    synthesisAgent,
    AlwaysSameGraphPortProvider(graphSession),
    spec.semantic.fold(dep.agent(lim, clock = stepClock()))(f => f(dep, lim, stepClock())),
    new EvidenceBuilderAgent(lim, Phase9Vectors.ragBounds()),
    lim,
    PipelineStores(dynamo, objects, ledger, keys),
    new ObjectStoreAnswerArchive(objects, keys),
    graphFixture.runContext.snapshot,
    PipelineClock(() => Phase9Rig.Now, stepClock())
  )

  def request: QueryRequest =
    QueryRequest(
      spec.queryId,
      spec.question,
      "user-1",
      s"key-${spec.queryId}",
      s"req-${spec.queryId}",
      ContentHash.of(spec.question),
      3600L
    )

  def session(id: String): SessionRecord =
    QuerySessions.get(dynamo, ledger, id, Phase9Rig.Now) match
      case Right(SessionLookup.Live(r)) => r
      case other => throw new AssertionError(other.toString)

  def storedAudit(sessionId: String): Option[QueryAudit] =
    QueryAudits.getAudit(dynamo, ledger, sessionId, Phase9Rig.Now)
      .fold(e => throw new AssertionError(e.message), identity)
end Phase9Rig

object Phase9Rig:
  val Now: Long = 1_800_000_000L

/** The result of a two-pass run: the pipeline result, the rig that produced it, and the prompt the
  * synthesis stage received (None if it was not called).
  */
final case class Outcome(
    spec: RunSpec,
    result: PipelineResult,
    rig: Phase9Rig,
    synthesisPrompt: Option[LlmRequest],
    scriptedReply: Option[String]
):
  def view: Option[PromptView] = synthesisPrompt.map(r => new PromptView(r.prompt))

  def build: Option[scholarchain.rag.evidence.EvidenceBuildResult] = result match
    case a: PipelineResult.Answered => Some(a.build)
    case b: PipelineResult.Abstained => b.build
    case _ => None

  def bundle: Option[EvidenceBundle] = build.map(_.bundle)
  def audit: Option[QueryAudit] = result match
    case a: PipelineResult.Answered => Some(a.audit)
    case b: PipelineResult.Abstained => b.audit
    case _ => None
  def sessionId: Option[String] = result match
    case a: PipelineResult.Answered => Some(a.sessionId)
    case b: PipelineResult.Abstained => Some(b.sessionId)
    case _ => None

object Phase9Pipeline:
  /** Two passes with fresh stores. Pass 1 records the synthesis prompt (and answers with no
    * claims); pass 2 scripts the model's claims for exactly that prompt through core's
    * `DeterministicLlm`, which answers any other prompt with a hash string, so a prompt that
    * changed between the passes cannot go unnoticed (the synthesis would fail).
    */
  def run(spec: RunSpec): Outcome =
    val recorder = new RecordingSynthesis
    val first = new Phase9Rig(spec, recorder)
    val r1 = first.pipeline.run(first.request)
    recorder.last match
      case None =>
        require(
          spec.claims(None).isEmpty,
          s"${spec.queryId}: claims are scripted but the synthesis stage was not called"
        )
        Outcome(spec, r1, first, None, None)
      case Some(req) =>
        val reply = ClaimScript.reply(spec.claims(Some(new PromptView(req.prompt))))
        val det = new DeterministicLlm(Phase9Support.model)
        det.answer(req.prompt, reply)
        val second = new Phase9Rig(spec, det)
        val r2 = second.pipeline.run(second.request)
        require(
          second.models.synthesisRequests.headOption.exists(_.prompt == req.prompt), {
            val other = second.models.synthesisRequests.headOption.map(_.prompt)
            val at = other.fold(-1)(o => o.zip(req.prompt).indexWhere(_ != _))
            s"${spec.queryId}: the synthesis prompt differs between two identical runs; second pass: ${other.map(_.length)} chars, first pass ${req.prompt.length}, first difference at $at: " +
              other.fold(s"result ${r2.getClass.getSimpleName}")(o =>
                o.slice(
                  math.max(0, at - 40),
                  at + 60
                ) + " /// " + req.prompt.slice(math.max(0, at - 40), at + 60)
              )
          }
        )
        Outcome(spec, r2, second, Some(req), Some(reply))
end Phase9Pipeline

/** A read port that forwards every call; a test overrides the one it wants to change. */
open class DelegatingPort(inner: GraphReadPort) extends GraphReadPort:
  import scholarchain.storage.StorageError
  import scholarchain.storage.neptune.read.*
  def researcher(q: ResearcherLookup): Either[StorageError, Option[ResearcherView]] =
    inner.researcher(q)
  def coauthors(q: CoauthorsQuery): Either[StorageError, Vector[CoauthorView]] = inner.coauthors(q)
  def coauthorEdge(q: CoauthorEdgeQuery): Either[StorageError, Option[CoauthorEdgeView]] =
    inner.coauthorEdge(q)
  def neighbourhood(q: NeighbourhoodQuery): Either[StorageError, Vector[NeighbourView]] =
    inner.neighbourhood(q)
  def candidatesByNormalizedName(
      q: MentionsByNormalizedNameQuery
  ): Either[StorageError, NameCandidates] = inner.candidatesByNormalizedName(q)
  def rankByMetric(q: RankByMetricQuery): Either[StorageError, RankedResearchers] =
    inner.rankByMetric(q)
