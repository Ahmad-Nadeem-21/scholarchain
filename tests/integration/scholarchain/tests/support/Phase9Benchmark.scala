package scholarchain.tests.support

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import scholarchain.core.ids.{ContentHash, EvidenceId, QueryId}
import scholarchain.core.json.WireCodec
import scholarchain.core.modelcall.DeterministicTextEmbedder
import scholarchain.core.model.{
  CollaborationMetric,
  EvidenceItem,
  EvidenceType,
  VerificationStatus,
  YearWindow
}
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.rag.resolve.OperationReadiness
import scholarchain.rag.verify.ClaimVerdict
import scholarchain.storage.dynamodb.{QuerySessions, SessionStatus}
import scholarchain.storage.neptune.read.{RankByMetricQuery, ResearcherLookup}

/** One benchmark question with its expectations (benchmark part 1 gives the plan and resolution,
  * part 2 the retrieval, answer and audit).
  */
final case class BenchEntry(
    id: String,
    json: ujson.Value,
    question: String,
    plannerOutput: ujson.Value,
    expectedOps: Vector[String],
    refusalCode: Option[String],
    readiness: Vector[(String, String, Vector[String])],
    resolvedPeople: Vector[String],
    isExtra: Boolean
):
  def expect: ujson.Value = json("expect")
  def kind: String = expect("kind").str
  def synthesis: Vector[ujson.Value] =
    json.obj.get("synthesis").map(_.arr.toVector).getOrElse(Vector.empty)
  def runtimeEnv: Map[String, String] =
    json.obj.get("runtime").map(_.obj.toMap.map((k, v) => k -> v.str)).getOrElse(Map.empty)

final case class BenchCategory(name: String, problems: Vector[String]):
  def ok: Boolean = problems.isEmpty

final case class BenchScore(id: String, categories: Vector[BenchCategory]):
  def category(name: String): BenchCategory = categories.find(_.name == name).get
  def ok: Boolean = categories.forall(_.ok)

/** Benchmark part 2 (test-engineer T2): loading, running and scoring. Used by `BenchmarkPart2Spec`
  * and `GroundednessSpec`; a run of the whole benchmark is cached per JVM.
  */
object Phase9Benchmark:
  val Categories: Vector[String] =
    Vector("planning", "resolution", "graph", "semantic", "verification", "abstention", "audit")

  private def read(name: String): ujson.Value =
    ujson.read(
      Files.readString(
        MrFixture.repoRoot.resolve("tests").resolve("resources").resolve("phase9").resolve(name),
        UTF_8
      )
    )

  lazy val part1: ujson.Value = read("benchmark-part1.json")
  lazy val part2: ujson.Value = read("benchmark-part2.json")

  private def resolvedOf(names: ujson.Value): Vector[String] =
    names.obj.values.toVector.filter(_("outcome").str == "RESOLVED").flatMap(
      _("people").arr.map(_.str)
    ).distinct

  lazy val entries: Vector[BenchEntry] = part2("entries").arr.toVector.map { j =>
    val id = j("id").str
    j.obj.get("extra") match
      case Some(x) if x.obj.contains("refusalCode") =>
        // an extra question whose scripted plan the planner must refuse (no readiness, no evidence)
        BenchEntry(
          id,
          j,
          x("question").str,
          x("plannerOutput"),
          Vector.empty,
          Some(x("refusalCode").str),
          Vector.empty,
          Vector.empty,
          true
        )
      case Some(x) =>
        BenchEntry(
          id,
          j,
          x("question").str,
          x("plannerOutput"),
          x("expectedOps").arr.map(_.str).toVector,
          None,
          x("readiness").arr.toVector.map(r =>
            (r("operation").str, r("status").str, r("people").arr.map(_.str).toVector)
          ),
          x.obj.get("resolvedPeople").map(_.arr.map(_.str).toVector).getOrElse(
            x("readiness").arr.toVector.flatMap(_("people").arr.map(_.str)).distinct
          ),
          true
        )
      case None =>
        val q = part1("questions").arr.find(_("id").str == id)
          .getOrElse(throw new IllegalStateException(s"no part-1 question $id"))
        val plan = q("expectedPlan")
        if plan("outcome").str == "REFUSED" then
          BenchEntry(
            id,
            j,
            q("question").str,
            q("plannerOutput"),
            Vector.empty,
            Some(plan("failureCode").str),
            Vector.empty,
            Vector.empty,
            false
          )
        else
          val res = q("expectedResolution")
          BenchEntry(
            id,
            j,
            q("question").str,
            q("plannerOutput"),
            plan("operations").arr.map(_.str).toVector,
            None,
            res("readiness").arr.toVector.map(r =>
              (r("operation").str, r("status").str, r("people").arr.map(_.str).toVector)
            ),
            resolvedOf(res("names")),
            false
          )
  }

  def spec(e: BenchEntry): RunSpec =
    RunSpec(
      queryId = s"q-t2-${e.id.toLowerCase}",
      question = e.question,
      plannerReply = ujson.write(e.plannerOutput),
      // when the synthesis stage did not run the claims are not called: the scorer then reports the
      // real outcome (for example an abstention) instead of a harness error
      claims =
        view => view.fold(Vector.empty[ujson.Obj])(v => e.synthesis.map(ClaimScript.claim(_, v))),
      env = e.runtimeEnv
    )

  /** Every entry run once, in order. A run that throws is kept as the exception. */
  lazy val outcomes: Map[String, Either[Throwable, Outcome]] =
    entries.map { e =>
      e.id -> (try Right(Phase9Pipeline.run(spec(e)))
      catch case t: Throwable => Left(t))
    }.toMap

  // ------------------------------------------------------------------ expected semantic context

  private def windowOf(key: String): YearWindow =
    val Array(a, b) = key.split("-")
    YearWindow(a.toInt, b.toInt)

  /** The community ID the real read port stores for `person` in `window` (not rag). */
  def communityOf(person: String, window: String): String =
    Phase9Graph.port().researcher(
      ResearcherLookup(Descriptors.person(person), Some(windowOf(window)))
    ) match
      case Right(Some(v)) =>
        v.metrics.find(_.window == windowOf(window)).flatMap(_.communityId).getOrElse(
          throw new AssertionError(s"$person has no community in $window")
        )
      case other => throw new AssertionError(s"researcher read: $other")

  /** The Spark summary rows one semantic CALL can return, before its top-K cut: the rows of the
    * selector's document type that match its filters. A selector that matches no row is a mistake
    * of the benchmark, not an empty expectation.
    */
  def candidates(sel: ujson.Value): Vector[ujson.Obj] =
    val dt = sel("documentType").str
    val entity = sel.obj.get("entity").map(_.str)
    val communityOfP = sel.obj.get("communityOf").map(_.str)
    val window = sel.obj.get("window").map(_.str)
    val topic = sel.obj.get("topic").map(_.str)
    val found = Phase9Graph.summaryRows.filter { r =>
      r("documentType").str == dt &&
      entity.forall(e => e == "*" || r("entityId").str == Descriptors.person(e)) &&
      communityOfP.forall(p => r("entityId").str == communityOf(p, window.get)) &&
      window.forall(w => r("windowKey").strOpt.contains(w)) &&
      topic.forall(t => r("evidenceIds").arr.exists(_.str == t))
    }
    require(
      found.nonEmpty,
      s"the semantic selector ${ujson.write(sel)} matches no Spark summary row"
    )
    found

  private def cosineDistance(a: Vector[Float], b: Vector[Float]): Double =
    val dot = a.zip(b).map((x, y) => x.toDouble * y).sum
    val na = math.sqrt(a.map(x => x.toDouble * x).sum)
    val nb = math.sqrt(b.map(x => x.toDouble * x).sum)
    1.0 - dot / (na * nb)

  private def vectorOf(text: String): Vector[Float] =
    DeterministicTextEmbedder.vectorFor(Phase9Vectors.model, text, Phase9Vectors.model.dimension)

  /** The semantic descriptors an entry should retrieve, computed WITHOUT rag or storage: each
    * selector is one vector call that returns the `topK` rows nearest to the question (cosine
    * distance between core's deterministic embeddings of the question and of the row's text, ties
    * by summary ID); the calls' rows are merged, nearest first, and cut at the configured item
    * bound.
    */
  def semanticExpected(e: BenchEntry): Vector[String] =
    val lim = Phase9Support.limits(e.runtimeEnv)
    val topK = lim.planLimits.vectorLimit
    val maxItems =
      math.min(lim.runtime.maxSemanticEvidenceItems, Phase9Vectors.ragBounds().semanticMaxItems)
    val q = vectorOf(e.question)
    def dist(r: ujson.Obj): Double = cosineDistance(q, vectorOf(r("text").str))
    val perCall = e.json("semantic").arr.toVector.map { sel =>
      candidates(sel).sortBy(r => (dist(r), r("summaryId").str)).take(topK)
    }
    val merged = perCall.flatten.distinctBy(_("summaryId").str)
      .sortBy(r => (dist(r), r("summaryId").str)).take(maxItems)
    merged.map(r =>
      s"sem|${r("documentType").str}|${r("entityId").str}|${r("windowKey").strOpt.getOrElse("-")}"
    )

  // ------------------------------------------------------------------ scoring

  private def isIdentity(e: EvidenceItem): Boolean = e.evidenceType == EvidenceType.IdentityMatch

  /** The contract of every graph evidence item: ID, hash and run. */
  private def itemProblems(e: EvidenceItem): Vector[String] =
    val hash = e.text.map(ContentHash.of)
    val rebuilt =
      EvidenceId.of(e.evidenceType, e.provenance.sourceRecordId, e.provenance.runId, e.textHash)
    Vector(
      Option.when(e.textHash != hash)(s"${e.evidenceId}: textHash is not the hash of the text"),
      Option.when(!rebuilt.contains(e.evidenceId))(
        s"${e.evidenceId}: not EvidenceId.of(type, basis, run, textHash)"
      ),
      Option.when(e.provenance.runId != Phase9Graph.runId)(s"${e.evidenceId}: another graph run"),
      Option.when(e.score.isDefined)(s"${e.evidenceId}: a graph item has a score")
    ).flatten

  private def rankingOracle(e: EvidenceItem): Vector[String] =
    if e.attributes.get("evidenceKind").contains("RANKING") then
      val metric = CollaborationMetric.values.find(_.wire == e.attributes("metric")).get
      val w = windowOf(e.attributes("window"))
      val limit = e.attributes("limit").toInt
      Phase9Graph.port().rankByMetric(RankByMetricQuery(metric, w, limit)) match
        case Right(r) =>
          val stored = r.rows.map(x => x.researcherId -> x.value)
          val rows = ujson.read(e.text.get)("rows").arr.toVector
            .map(x => x("researcherId").str -> x("value").num)
          Vector(
            Option.when(stored != rows)(s"${e.evidenceId}: rows differ from storage's ranking")
          ).flatten
        case Left(err) => Vector(s"ranking oracle: ${err.message}")
    else Vector.empty

  /** Expected summary text with its placeholders resolved from the fixture and the bundle:
    *   - `{id:key}` the canonical ID of the fixture person;
    *   - `{who:key}` the person as the answer shows one whose stored name is in the evidence: the
    *     graph's own display name (`Phase9Graph.displayName`) and the ID, "Name (id)";
    *   - `{ev:descriptor}` the evidence ID of the bundle item the descriptor names.
    */
  private def withIds(text: String, graph: Vector[EvidenceItem]): String =
    val ids = "\\{id:([a-zA-Z0-9]+)\\}".r.replaceAllIn(
      text,
      m => scala.util.matching.Regex.quoteReplacement(Descriptors.person(m.group(1)))
    )
    val who = "\\{who:([a-zA-Z0-9]+)\\}".r.replaceAllIn(
      ids,
      m =>
        scala.util.matching.Regex.quoteReplacement(
          s"${Phase9Graph.displayName(m.group(1))} (${Descriptors.person(m.group(1))})"
        )
    )
    "\\{ev:([^}]+)\\}".r.replaceAllIn(
      who,
      m =>
        val want = Descriptors.expected(m.group(1))
        val found = graph.filter(i => Descriptors.matches(want, Descriptors.ofItem(i)))
        scala.util.matching.Regex.quoteReplacement(found match
          case Vector(one) => one.evidenceId
          case other => s"<${other.size} items for ${m.group(1)}>")
    )

  def scoreOf(e: BenchEntry, o: Outcome): BenchScore =
    val result = o.result
    val bundle = o.bundle
    val graphItems = bundle.fold(Vector.empty[EvidenceItem])(_.graphEvidence)
    val semItems = bundle.fold(Vector.empty[EvidenceItem])(_.semanticContext)

    // planning
    val planning = e.refusalCode match
      case Some(code) =>
        result match
          case a: PipelineResult.Abstained if a.abstention.reasonCode == code =>
            Vector.empty
          case other =>
            Vector(s"expected a refused plan ($code), got ${other.getClass.getSimpleName}")
      case None =>
        o.build match
          case None => Vector("no evidence build, so no plan operations")
          case Some(b) =>
            val ops = b.operations.map(_.operation.wire)
            Vector(
              Option.when(ops != e.expectedOps)(s"operations $ops, expected ${e.expectedOps}")
            ).flatten

    // resolution (readiness per operation, and the identity evidence)
    val resolution =
      if e.refusalCode.isDefined then Vector.empty
      else
        val actual = o.build.fold(Vector.empty[(String, String, Vector[String])])(
          _.operations.map { op =>
            op.readiness match
              case Some(OperationReadiness.Ready(x, rs)) => (x.wire, "READY", rs)
              case Some(OperationReadiness.NeedsClarification(x, _)) =>
                (x.wire, "NEEDS_CLARIFICATION", Vector.empty)
              case Some(OperationReadiness.SameResearcher(x, id)) =>
                (x.wire, "SAME_RESEARCHER", Vector(id))
              case Some(OperationReadiness.NotSupported(x, _)) =>
                (x.wire, "NOT_SUPPORTED", Vector.empty)
              case None => (op.operation.wire, "NONE", Vector.empty)
          }
        )
        val expected = e.readiness.map((op, st, ps) => (op, st, ps.map(Descriptors.person)))
        val identityActual = graphItems.filter(isIdentity).map(Descriptors.ofItem)
        val identityExpected = e.json("identity").arr.toVector.map(x => Descriptors.expected(x.str))
        Vector(
          Option.when(actual != expected)(s"readiness $actual, expected $expected"),
          Option.when(!Descriptors.sameSet(identityExpected, identityActual))(
            s"identity evidence $identityActual, expected $identityExpected"
          )
        ).flatten

    // deterministic graph retrieval
    val graphActual = graphItems.filterNot(isIdentity)
    val actualGraph = graphActual.map(Descriptors.ofItem)
    val graphAlts: Vector[Vector[String]] =
      e.json.obj.get("graphAlt").map(_.arr.toVector.map(_.arr.toVector.map(x =>
        Descriptors.expected(x.str)
      )))
        .getOrElse(Vector(e.json("graph").arr.toVector.map(x => Descriptors.expected(x.str))))
    val graph =
      Vector(
        Option.when(!graphAlts.exists(Descriptors.sameSet(_, actualGraph)))(
          s"graph evidence $actualGraph, expected one of $graphAlts"
        )
      ).flatten ++ graphItems.flatMap(itemProblems) ++ graphActual.flatMap(rankingOracle)

    // semantic retrieval
    val semExpected = semanticExpected(e)
    val semActual = semItems.map(Descriptors.ofSemantic)
    val semantic =
      Vector(
        Option.when(!Descriptors.sameSet(semExpected, semActual))(
          s"semantic context $semActual, expected $semExpected"
        )
      ).flatten ++ semItems.flatMap { i =>
        Vector(
          Option.when(!i.attributes.get("usage").contains("CONTEXT_ONLY"))(
            s"${i.evidenceId}: usage is not CONTEXT_ONLY"
          ),
          Option.when(!i.evidenceType.isSemantic)(s"${i.evidenceId}: not a semantic type")
        ).flatten
      }

    // verification
    val ex = e.expect
    val verification: Vector[String] = result match
      case a: PipelineResult.Answered =>
        val verdicts = a.verification.fold(Vector.empty[ClaimVerdict])(_.verdicts)
        val claimProblems = ex.obj.get("claims").fold(Vector.empty[String]) { cs =>
          val want = cs.arr.toVector
          if want.size != verdicts.size then
            Vector(s"${verdicts.size} claims, expected ${want.size}")
          else
            want.zip(verdicts).zipWithIndex.flatMap { case ((w, v), i) =>
              val codes = v.findings.map(_.code)
              Vector(
                Option.when(v.status.wire != w("status").str)(
                  s"claim $i: ${v.status.wire} (${codes.mkString(",")}), expected ${w("status").str}"
                ),
                Option.when(!w("codes").arr.forall(c => codes.contains(c.str)))(
                  s"claim $i: codes $codes lack ${w("codes").arr.map(_.str)}"
                )
              ).flatten
            }
        }
        val summary = a.answer.summary
        claimProblems ++ Vector(
          ex.obj.get("overall").flatMap(o =>
            Option.when(a.answer.verificationStatus.wire != o.str)(
              s"overall ${a.answer.verificationStatus.wire}, expected ${o.str}"
            )
          ),
          ex.obj.get("systemCodes").flatMap(c =>
            Option.when(a.statements.map(_.code) != c.arr.map(_.str).toVector)(
              s"system statements ${a.statements.map(_.code)}, expected ${c.arr.map(_.str)}"
            )
          )
        ).flatten ++ ex.obj.get("summaryHas").fold(Vector.empty[String])(
          _.arr.toVector.map(x => withIds(x.str, graphItems)).filterNot(summary.contains).map(s =>
            s"summary lacks '$s'"
          )
        ) ++ ex.obj.get("summaryLacks").fold(Vector.empty[String])(
          _.arr.toVector.map(x => withIds(x.str, graphItems)).filter(summary.contains).map(s =>
            s"summary holds '$s'"
          )
        )
      case _ => Vector.empty

    // abstention / answer kind
    val abstention: Vector[String] =
      (result, e.kind) match
        case (a: PipelineResult.Abstained, "ABSTAINED") =>
          Vector(
            Option.when(!ex.obj.get("reason").exists(_.str == a.abstention.reasonCode))(
              s"reason ${a.abstention.reasonCode}, expected ${ex.obj.get("reason").map(_.str)}"
            )
          ).flatten
        case (_: PipelineResult.Answered, "ANSWERED") => Vector.empty
        case (other, kind) => Vector(s"expected $kind, got ${other.getClass.getSimpleName}")

    BenchScore(
      e.id,
      Vector(
        BenchCategory("planning", planning),
        BenchCategory("resolution", resolution),
        BenchCategory("graph", graph),
        BenchCategory("semantic", semantic),
        BenchCategory("verification", verification),
        BenchCategory("abstention", abstention),
        BenchCategory("audit", auditProblems(e, o))
      )
    )

  lazy val scores: Vector[BenchScore] = entries.map { e =>
    outcomes(e.id) match
      case Right(o) => scoreOf(e, o)
      case Left(t) =>
        BenchScore(e.id, Categories.map(c => BenchCategory(c, Vector(s"the run threw: $t"))))
  }

  // ------------------------------------------------------------------ the audit

  private val MetricVersion = SparkPipelineFixture.MetricVersion

  /** The audit read back with `QueryAudits.getAudit` holds the expected fields. */
  def auditProblems(e: BenchEntry, o: Outcome): Vector[String] =
    val p = Vector.newBuilder[String]
    def check(ok: Boolean, m: => String): Unit = if !ok then p += m
    val rig = o.rig
    (o.audit, o.sessionId) match
      case (None, Some(sid)) =>
        check(e.refusalCode.isDefined, "no audit although a plan was stored")
        check(rig.storedAudit(sid).isEmpty, "an audit was stored without a plan")
        check(rig.session(sid).status == SessionStatus.Failed, "session is not FAILED")
      case (Some(a), Some(sid)) =>
        val stored = rig.storedAudit(sid)
        check(stored.contains(a), "the stored audit differs from the returned one")
        check(
          a.queryId.startsWith("qi:v1:") && a.queryId != sid &&
            QueryId.forIncarnation(sid, rig.session(sid).createdAt) == Right(a.queryId),
          s"queryId ${a.queryId} is not the session's own incarnation ID"
        )
        check(a.sessionId.contains(sid), "sessionId")
        check(a.graphRunId.contains(Phase9Graph.runId), "graphRunId")
        val bundle =
          o.build.filter(b => b.bundle.graphEvidence.nonEmpty || b.bundle.semanticContext.nonEmpty)
        val expectedPeople = e.resolvedPeople.map(Descriptors.person).sorted
        check(
          a.researcherIds.sorted == expectedPeople,
          s"researcherIds ${a.researcherIds.sorted}, expected $expectedPeople"
        )
        val ids = bundle.fold(Vector.empty[String])(b =>
          (b.bundle.graphEvidence ++ b.bundle.semanticContext).map(_.evidenceId)
        )
        check(a.evidenceIds == ids, s"evidenceIds ${a.evidenceIds.size}, bundle ${ids.size}")
        check(a.evidenceBundleId == bundle.map(_.bundle.bundleId), "evidenceBundleId")
        val mv = bundle.fold(Set.empty[String])(
          _.bundle.graphEvidence.flatMap(_.attributes.get("metricVersion")).toSet
        )
        check(a.metricVersions.toSet == mv, s"metricVersions ${a.metricVersions}, evidence $mv")
        val usesMetrics = bundle.exists(_.bundle.graphEvidence.exists(i =>
          i.attributes.get("evidenceKind").exists(k => k == "GRAPH_METRIC" || k == "RANKING")
        ))
        if usesMetrics then
          check(mv == Set(MetricVersion), s"metric versions $mv, expected $MetricVersion")
        val stages = a.stages.map(_.stage.wire)
        check(stages.contains("PLAN") && stages.contains("RESOLVE"), s"stages $stages")
        // a reply the closed schema refuses (SYNTHESIS_OUTPUT_REJECTED) is never verified
        val synthRefused = o.result match
          case ab: PipelineResult.Abstained => ab.abstention.reasonCode.startsWith("SYNTHESIS_")
          case _ => false
        check(
          stages.contains("SYNTHESIZE") == o.synthesisPrompt.isDefined &&
            stages.contains("VERIFY") == (o.synthesisPrompt.isDefined && !synthRefused),
          s"stages $stages, synthesis ran: ${o.synthesisPrompt.isDefined}"
        )
        a.stages.foreach { s =>
          val model = s.stage.wire == "PLAN" || s.stage.wire == "SYNTHESIZE"
          check(s.modelId.isDefined == model, s"stage ${s.stage.wire}: modelId ${s.modelId}")
        }
        val text = WireCodec.encode(a)
        val secrets = Vector(e.question) ++ bundle.fold(Vector.empty[String])(b =>
          (b.bundle.graphEvidence ++ b.bundle.semanticContext).flatMap(_.text).filter(_.length > 20)
        )
        secrets.foreach(s => check(!text.contains(s), s"the audit holds text: ${s.take(40)}"))
        o.result match
          case ans: PipelineResult.Answered =>
            check(
              a.verificationStatus.contains(ans.answer.verificationStatus),
              "verificationStatus"
            )
            check(a.answerHash.contains(QuerySessions.answerHash(ans.answer)), "answerHash")
            val c = ans.answer.claims.map(_.verificationStatus)
            def n(s: VerificationStatus) = c.count(_ == s)
            check(
              a.verificationCounts.verified == n(VerificationStatus.Verified) &&
                a.verificationCounts.partiallySupported == n(
                  VerificationStatus.PartiallySupported
                ) &&
                a.verificationCounts.unsupported == n(VerificationStatus.Unsupported) &&
                a.verificationCounts.conflicting == n(VerificationStatus.Conflicting),
              s"verificationCounts ${a.verificationCounts}"
            )
            check(
              a.abstentionReason.isEmpty,
              s"abstentionReason ${a.abstentionReason} on an answer"
            )
            val promptV =
              if o.synthesisPrompt.isDefined then "answer-synthesis-v5" else "query-planner-v4"
            check(
              a.provenance.promptVersion.contains(promptV),
              s"promptVersion ${a.provenance.promptVersion}"
            )
            check(rig.session(sid).status == SessionStatus.Answered, "session is not ANSWERED")
          case ab: PipelineResult.Abstained =>
            check(
              a.verificationStatus.isEmpty && a.answerHash.isEmpty,
              "verification or hash on an abstention"
            )
            val reason = a.abstentionReason.getOrElse("")
            check(
              reason.startsWith(ab.abstention.reasonCode) && reason.forall(_ < 128) &&
                reason.getBytes(UTF_8).length <= 1024,
              s"abstentionReason '$reason'"
            )
            check(rig.session(sid).status == SessionStatus.Failed, "session is not FAILED")
            check(rig.session(sid).failureCode.contains(ab.abstention.reasonCode), "failureCode")
          case _ => ()
        check(a.provenance.runId == Phase9Graph.runId, "provenance.runId")
        check(a.provenance.modelVersion.forall(_ == "v1"), "modelVersion")
      case (_, None) => p += "the query has no session"
    p.result()

  // ------------------------------------------------------------------ groundedness (decision D-05)

  private val MetricKeys: Map[CollaborationMetric, Vector[String]] = Map(
    CollaborationMetric.PublicationCount -> Vector("publicationCount"),
    CollaborationMetric.DistinctCoauthorCount -> Vector("distinctCoauthorCount"),
    CollaborationMetric.TotalCoauthorOccurrences -> Vector("totalCoauthorOccurrences"),
    CollaborationMetric.AverageCoauthorsPerPaper -> Vector("averageCoauthorsPerPaper"),
    CollaborationMetric.MaximumCoauthorsOnOnePaper -> Vector("maximumCoauthorsOnOnePaper"),
    CollaborationMetric.WeightedDegree -> Vector("weightedDegree"),
    CollaborationMetric.ConnectedComponent -> Vector("componentId", "componentSize"),
    CollaborationMetric.Community -> Vector("communityId", "communitySize"),
    CollaborationMetric.Bridge -> Vector("bridgeScore"),
    CollaborationMetric.KCore -> Vector("coreness")
  )

  /** The oracle for the displayed number (decision D-06, finding F1; review m6). It is written from
    * the documented precision table and small-magnitude rule, NOT from `ClaimDisplay` or
    * `ValueCompare`, and it is the ONE rounding policy of groundedness rule 2 (the declared value
    * agrees with the stored one) and rule 4 (the displayed number):
    *
    *   - the shown text is computed from the STORED value only: an integer metric (P, C, T, M,
    *     coreness, component and community sizes, counts) shows the whole number; A shows 2 places,
    *     W 3 places and the bridge score 4 places, rounded half-up, with the trailing zeros kept
    *     (`1.5` is shown as `1.50`); a TEMPORAL difference and a ranking's first value use the
    *     places of their metric;
    *   - a nonzero stored value that would round to zero is shown at 3 significant digits with the
    *     trailing zeros stripped (0.0004567 as `0.000457`), so it never displays as zero; a form
    *     longer than 40 characters has no shown text;
    *   - a declared value agrees (decision D-07) when it is a canonical numeral (no sign but a
    *     minus, no leading zero, no negative zero, no exponent) and EITHER has no more places than
    *     the shown text and the same number as it (precision form), OR has the same number as the
    *     exact stored value with no more places than that value has once its trailing zeros are
    *     dropped, and at most 18 (exact form). A TEMPORAL exact value is the BigDecimal difference
    *     of the two stored texts. The model's spelling never decides the shown text.
    */
  object StoredNumbers:
    import java.math.{BigDecimal as JBD, MathContext, RoundingMode}

    val Places: Map[CollaborationMetric, Int] = Map(
      CollaborationMetric.AverageCoauthorsPerPaper -> 2,
      CollaborationMetric.WeightedDegree -> 3,
      CollaborationMetric.Bridge -> 4
    )
    val SignificantDigits = 3
    val MaxShownChars = 40
    private val Canonical = "^-?(0|[1-9][0-9]*)(\\.[0-9]+)?$".r

    def parse(text: String): Option[JBD] = scala.util.Try(new JBD(text.trim)).toOption

    /** The stored double as the decimal its shortest text spells (what the evidence attribute
      * holds).
      */
    def ofDouble(d: Double): JBD = new JBD(java.lang.Double.toString(d))

    def places(text: String): Int =
      val i = text.indexOf('.')
      if i < 0 then 0 else text.length - i - 1

    def shown(metric: Option[CollaborationMetric], stored: JBD): Option[String] =
      val text: Option[String] = metric.flatMap(Places.get) match
        case None =>
          Option.when(stored.stripTrailingZeros.scale <= 0)(stored.toBigInteger.toString)
        case Some(p) =>
          val fixed = stored.setScale(p, RoundingMode.HALF_UP)
          if fixed.signum == 0 && stored.signum != 0 then
            Some(
              stored.round(new MathContext(SignificantDigits, RoundingMode.HALF_UP))
                .stripTrailingZeros.toPlainString
            )
          else Some(fixed.toPlainString)
      text.filter(_.length <= MaxShownChars)

    /** Places of the exact stored value once its trailing zeros are dropped (decision D-07). */
    def storedPlaces(stored: JBD): Int = math.max(0, stored.stripTrailingZeros.scale)

    val MaxExactPlaces = 18

    def agrees(metric: Option[CollaborationMetric], declared: String, stored: JBD): Boolean =
      shown(metric, stored).exists { s =>
        Canonical.matches(declared) &&
        !(declared.startsWith("-") && new JBD(declared).signum == 0) && {
          val d = new JBD(declared)
          // precision form: the shown value at the documented precision
          val atPrecision = places(declared) <= places(s) && d.compareTo(new JBD(s)) == 0
          // exact form (D-07): the exact stored value, no more places than it has
          val exact = places(declared) <= MaxExactPlaces &&
            places(declared) <= storedPlaces(stored) && d.compareTo(stored) == 0
          atPrecision || exact
        }
      }

    /** Agreement with a stored attribute text: a stored token that is not a number (a component or
      * community ID) must be copied exactly.
      */
    def agreesText(metric: Option[CollaborationMetric], declared: String, storedText: String)
        : Boolean =
      parse(storedText) match
        case Some(bd) => agrees(metric, declared, bd)
        case None => declared == storedText

    /** The shown text of a stored attribute text (a non-numeric token is shown as it is). */
    def shownText(metric: Option[CollaborationMetric], storedText: String): Option[String] =
      parse(storedText) match
        case Some(bd) => shown(metric, bd)
        case None => Some(storedText)
  end StoredNumbers

  private def numEqual(
      metric: Option[CollaborationMetric],
      declared: String,
      stored: String
  ): Boolean = StoredNumbers.agreesText(metric, declared, stored)

  private def attr(i: EvidenceItem, k: String): Option[String] = i.attributes.get(k)
  private def kindOf(i: EvidenceItem): String = i.attributes.getOrElse("evidenceKind", "")

  private def rowsOf(i: EvidenceItem): Vector[ujson.Value] =
    if kindOf(i) != "RANKING" then Vector.empty
    else scala.util.Try(ujson.read(i.text.get)("rows").arr.toVector).getOrElse(Vector.empty)

  /** Groundedness rule 2 (decision D-05): every typed slot a VERIFIED claim fills equals the stored
    * value, compared with the bundle's own evidence (attributes, ranking rows, stored path), not
    * with the verifier's code. A claim has no text, so there is no number in a sentence to check;
    * what remains is the slots: the value (a number word such as "two" is not a number and is a
    * problem), the metric version, the window, the rank position of EACH named researcher against
    * its stored position, the hop count, the joint count, the shortest flag, the path nodes, the
    * temporal windows, the identity stance and the limitation code. Returns every violation.
    */
  def storedValueProblems(v: ClaimVerdict, graph: Map[String, EvidenceItem]): Vector[String] =
    val c = v.claim
    val cited = c.evidenceIds.flatMap(graph.get)
    val wire = c.claimType.wire
    val tag = s"claim ${v.index} ($wire)"
    val window = c.window.map(_.key)
    def windowOk(i: EvidenceItem) = window.forall(w => attr(i, "window").contains(w))
    def about(i: EvidenceItem) = c.researcherIds.exists(r => attr(i, "researcherId").contains(r))
    val p = Vector.newBuilder[String]

    wire match
      case "METRIC" | "TEAM_SIZE" | "BRIDGE" | "KCORE" | "COMPONENT" | "COMMUNITY" =>
        val keys = c.metric.flatMap(MetricKeys.get).getOrElse(Vector.empty)
        val items = cited.filter(i => about(i) && windowOk(i))
        val stored = items.flatMap(i => keys.flatMap(attr(i, _)))
        c.value match
          case None => p += s"$tag: a measure claim declares no value"
          case Some(value) =>
            if stored.isEmpty then p += s"$tag: no stored value in the cited evidence"
            else if !stored.exists(numEqual(c.metric, value, _)) then
              p += s"$tag: declared $value, stored ${stored.mkString(",")}"
            if stored.nonEmpty && stored.forall(s => scala.util.Try(BigDecimal(s)).isSuccess) &&
              scala.util.Try(BigDecimal(value)).isFailure
            then
              p += s"$tag: declared value '$value' is not a number (stored ${stored.mkString(",")})"
        c.metricVersion.foreach { mv =>
          val versions = items.flatMap(attr(_, "metricVersion"))
          if !versions.contains(mv) then
            p += s"$tag: declared metric version $mv, stored ${versions.mkString(",")}"
        }
      case "RANKING" =>
        val rankItems = cited.filter(i =>
          kindOf(i) == "RANKING" && c.metric.forall(m => attr(i, "metric").contains(m.wire)) &&
            windowOk(i)
        )
        val rows = rankItems.flatMap(rowsOf)
        if rows.isEmpty then p += s"$tag: no cited ranking of the declared metric and window"
        else
          val positions =
            if c.rankPositions.isEmpty then c.researcherIds.indices.map(_ + 1).toVector
            else c.rankPositions
          if positions.size != c.researcherIds.size then
            p += s"$tag: ${positions.size} positions for ${c.researcherIds.size} researchers"
          c.researcherIds.zip(positions).foreach { (rid, pos) =>
            rows.find(_("researcherId").str == rid) match
              case None => p += s"$tag: researcher $rid is not in the cited ranking"
              case Some(r) =>
                val at = r("position").num.toInt
                if at != pos then
                  p += s"$tag: researcher $rid declared at rank position $pos, stored $at"
          }
          c.value.foreach { x =>
            val head =
              c.researcherIds.headOption.flatMap(h => rows.find(_("researcherId").str == h))
            if !head.exists(r =>
                StoredNumbers.agrees(c.metric, x, StoredNumbers.ofDouble(r("value").num))
              )
            then
              p += s"$tag: value $x is not the stored value of the first listed researcher"
          }
      case "COAUTHOR" =>
        val pair = c.researcherIds.toSet
        val edges = cited.filter(i =>
          kindOf(i) == "COAUTHOR_EDGE" &&
            Set(
              attr(i, "researcherA").getOrElse(""),
              attr(i, "researcherB").getOrElse("")
            ) == pair &&
            windowOk(i)
        )
        val stored = edges.flatMap(attr(_, "jointPublicationCount"))
        c.jointCount match
          case None => p += s"$tag: no joint count declared"
          case Some(n) =>
            if stored.isEmpty then p += s"$tag: no stored edge for the declared pair and window"
            else if !stored.exists(numEqual(None, n.toString, _)) then
              p += s"$tag: declared joint count $n, stored ${stored.mkString(",")}"
      case "PATH" =>
        val paths = cited.filter(i =>
          kindOf(i) == "PATH_RESULT" &&
            i.graphPath.exists(q => q == c.pathNodes || q == c.pathNodes.reverse) && windowOk(i)
        )
        if paths.isEmpty then
          p += s"$tag: the declared nodes and window are not a cited stored path"
        else
          c.hopCount match
            case None => p += s"$tag: no hop count declared"
            case Some(n) =>
              val stored = paths.flatMap(attr(_, "hopCount"))
              if !stored.exists(numEqual(None, n.toString, _)) then
                p += s"$tag: declared $n hop(s), stored ${stored.mkString(",")}"
          if c.shortest.contains(true) && !paths.exists(attr(
              _,
              "shortestGuaranteed"
            ).contains("true"))
          then p += s"$tag: declared shortest, the stored path does not guarantee it"
      case "NO_PATH_WITHIN_BOUNDS" | "NO_PATH_EXISTS" =>
        val bounds = cited.filter(i =>
          kindOf(i) == "PATH_SEARCH_BOUNDS" &&
            Set(attr(i, "sourceId").getOrElse(""), attr(i, "targetId").getOrElse("")) ==
            c.pathNodes.toSet && windowOk(i)
        )
        if bounds.isEmpty then p += s"$tag: no cited search of the declared endpoints and window"
        else if wire == "NO_PATH_EXISTS" &&
          !bounds.exists(attr(_, "searchOutcome").exists(_.startsWith("NO_PATH_EXISTS")))
        then p += s"$tag: the stored search does not prove that no path exists"
      case "TEMPORAL" =>
        val keys = c.metric.flatMap(MetricKeys.get).getOrElse(Vector.empty)
        val byWindow = cited.filter(i => kindOf(i) == "GRAPH_METRIC" && about(i)).flatMap(i =>
          for
            w <- attr(i, "window")
            s <- keys.headOption.flatMap(attr(i, _))
            bd <- StoredNumbers.parse(s)
          yield w -> bd
        ).toMap
        if byWindow.size != 2 then p += s"$tag: needs two windows, found ${byWindow.keys}"
        else
          val ordered = byWindow.toVector.sortBy(_._1.split("-")(0).toInt)
          if !c.baseWindow.map(_.key).contains(ordered(0)._1) ||
            !c.window.map(_.key).contains(ordered(1)._1)
          then
            p += s"$tag: windows ${c.baseWindow.map(_.key)} to ${window}, stored ${ordered.map(_._1)}"
          val diff = ordered(1)._2.subtract(ordered(0)._2)
          if !c.value.exists(StoredNumbers.agrees(c.metric, _, diff)) then
            p += s"$tag: declared ${c.value}, difference ${diff.toPlainString}"
      case "IDENTITY" =>
        c.researcherIds.foreach { rid =>
          val items = cited.filter(i =>
            i.evidenceType == EvidenceType.IdentityMatch && i.subjectIds.contains(rid)
          )
          if items.isEmpty then p += s"$tag: no cited identity item for $rid"
          else if !items.exists(attr(_, "resolutionOutcome").contains("RESOLVED")) then
            p += s"$tag: the identity of $rid is not resolved"
          else if c.identityStance.exists(_.wire == "CERTAIN") &&
            items.exists(attr(_, "identityConfidence").contains("LOW"))
          then p += s"$tag: certain identity declared for the low-confidence $rid"
        }
      case "LIMITATION" =>
        c.limitationCode.map(_.wire) match
          case Some("WINDOW_COVERAGE") =>
            if !graph.values.exists(i => attr(i, "window").exists(w => window.contains(w))) then
              p += s"$tag: no evidence item is about the declared window ${window}"
          case Some("VALUE_NOT_COMPUTED") =>
            if !cited.exists(_.attributes.contains("notComputed")) then
              p += s"$tag: no cited item says a value was not computed"
          case Some("SEARCH_HIT_BOUND") =>
            if !cited.exists(i => kindOf(i) == "PATH_SEARCH_BOUNDS") then
              p += s"$tag: no cited search-bounds item"
          case _ => ()
      case _ => ()
    p.result()

  // ---- rule 4: the displayed lines are templates over verified slots (decision D-05)

  /** The pieces of the documented answer vocabulary that the oracle pins itself (decision D-05 item
    * 3), written from the ClaimDisplay documentation and not read from rag.
    */
  object Vocabulary:
    val NoteText: Map[String, String] = Map(
      "Breadth" -> "Note: collaboration breadth (C) counts distinct coauthors; it does not say how often they work together (intensity: W, T) or how large the teams are (team size: A, M).",
      "Intensity" -> "Note: collaboration intensity (W, T) reflects repeated joint work; it is not the number of distinct coauthors (breadth: C).",
      "TeamSize" -> "Note: team size (A, M) describes authors per paper; it says nothing about how many people a researcher works with overall (breadth: C).",
      "Connectivity" -> "Note: connectivity (component, path) shows whether researchers are linked, not how strongly they collaborate (intensity: W, T).",
      "Bridge" -> "Note: a bridge score is a stored measure of a researcher's role between communities; a high direct degree does not mean a high bridge score."
    )
    val ContextLabel: String =
      "Descriptive context (retrieved text, not a stored fact and not evidence for any number, edge, path or metric)"
    val MetricLabel: Map[CollaborationMetric, String] = Map(
      CollaborationMetric.PublicationCount -> "publication count (P)",
      CollaborationMetric.DistinctCoauthorCount -> "distinct coauthor count (C, collaboration breadth)",
      CollaborationMetric.TotalCoauthorOccurrences -> "total coauthor occurrences (T, collaboration intensity)",
      CollaborationMetric.AverageCoauthorsPerPaper -> "average coauthors per paper (A, team size)",
      CollaborationMetric.MaximumCoauthorsOnOnePaper -> "maximum coauthors on one paper (M, team size)",
      CollaborationMetric.WeightedDegree -> "weighted degree (W, collaboration intensity)",
      CollaborationMetric.ConnectedComponent -> "connected component",
      CollaborationMetric.ShortestPath -> "shortest path",
      CollaborationMetric.Community -> "community",
      CollaborationMetric.Bridge -> "bridge score",
      CollaborationMetric.KCore -> "k-core coreness"
    )
    val GroupOfMetric: Map[CollaborationMetric, String] = Map(
      CollaborationMetric.DistinctCoauthorCount -> "Breadth",
      CollaborationMetric.WeightedDegree -> "Intensity",
      CollaborationMetric.TotalCoauthorOccurrences -> "Intensity",
      CollaborationMetric.AverageCoauthorsPerPaper -> "TeamSize",
      CollaborationMetric.MaximumCoauthorsOnOnePaper -> "TeamSize",
      CollaborationMetric.ConnectedComponent -> "Connectivity",
      CollaborationMetric.ShortestPath -> "Connectivity",
      CollaborationMetric.Bridge -> "Bridge"
    )
    val GroupOfType: Map[String, String] = Map(
      "PATH" -> "Connectivity",
      "NO_PATH_WITHIN_BOUNDS" -> "Connectivity",
      "NO_PATH_EXISTS" -> "Connectivity",
      "COMPONENT" -> "Connectivity",
      "BRIDGE" -> "Bridge",
      "TEAM_SIZE" -> "TeamSize"
    )
    val MissingEvidenceCodes: Set[String] = Set(
      "NO_EVIDENCE_CITED",
      "NO_FITTING_EVIDENCE",
      "NOT_COMPUTED",
      "RESEARCHER_NOT_IN_EVIDENCE",
      "PATH_ENDPOINTS_NOT_IN_EVIDENCE",
      "NO_PATH_EVIDENCE_MISSING",
      "SEMANTIC_ONLY_SUPPORT",
      "FABRICATED_EVIDENCE_ID",
      "LIMITATION_NOT_IN_EVIDENCE"
    )

    def limitationPhrase(c: scholarchain.rag.answer.SynthClaim): Option[String] =
      c.limitationCode.map(_.wire).flatMap {
        case "WINDOW_COVERAGE" => c.window.map(w => s"the evidence covers the window ${w.key}.")
        case "WINDOW_NOT_SERVED" =>
          Some("the time window asked about is not covered by the stored evidence.")
        case "VALUE_NOT_COMPUTED" => Some("a requested value was not computed for this run.")
        case "SEARCH_HIT_BOUND" =>
          Some("a path search stopped at its bounds, so it does not show that no path exists.")
        case "EVIDENCE_INCOMPLETE" =>
          Some("the evidence does not cover everything the question asks.")
        case "CONTEXT_NOT_FACT" => Some("descriptive context is retrieved text, not a stored fact.")
        case _ => None
      }
  end Vocabulary

  private val SafeToken = "[A-Za-z0-9:_.\\-]{1,200}"
  private val NamePattern = "[\\p{L}][\\p{L}\\p{M}'’.\\- ]{0,79}"

  /** The stored display names the evidence carries (identity candidates and ranking rows), shown
    * only in the documented plain personal-name shape.
    */
  private def storedNames(graph: Vector[EvidenceItem]): Map[String, String] =
    val pairs = graph.filter(i =>
      i.text.forall(t => i.textHash.contains(ContentHash.of(t))) && !i.evidenceType.isSemantic
    ).flatMap { i =>
      val j = i.text.flatMap(t => scala.util.Try(ujson.read(t)).toOption)
      j.toVector.flatMap { x =>
        val cand = scala.util.Try(
          (x("candidate")("researcherId").str, x("candidate")("displayName").str)
        ).toOption.toVector
        val rows = scala.util.Try(x("rows").arr.toVector.map(r =>
          (r("researcherId").str, r("displayName").str)
        )).getOrElse(Vector.empty)
        cand ++ rows
      }
    }
    pairs.filter((id, n) => id.matches(SafeToken) && n.matches(NamePattern))
      .groupBy(_._1).view.mapValues(_.head._2).toMap

  private def whoLine(names: Map[String, String], id: String): String =
    if !id.matches(SafeToken) then "(unshown identifier)"
    else names.get(id).fold(id)(n => s"$n ($id)")

  /** The quote of a CONTEXT line (decision D-06, review m2): the stored summary after the
    * documented sanitation, written here from the documentation of the quote and not from
    * `BundleFacts`:
    *   1. NFKC normalization;
    *   2. every format character (`Cf`: bidi marks and overrides, isolates, zero-width characters,
    *      the byte order mark, the soft hyphen) is dropped;
    *   3. every quote mark (ASCII double quote, backquote, U+2018 to U+201F, guillemets) becomes an
    *      apostrophe;
    *   4. square and angle brackets (and their look-alikes) become round brackets;
    *   5. every colon becomes " -";
    *   6. (T-B, review report-04 finding 1: an ALLOW-LIST replaces the old list of characters to
    *      replace) only these remain: letters (`Lu`, `Ll`, `Lt`, `Lo`), decimal digits (`Nd`),
    *      modifier letters (`Lm`) outside the Spacing Modifier Letters and Modifier Tone Letters
    *      blocks, the ASCII characters `' ()-.,;!?%+/&_`, and at most two combining marks (`Mn`,
    *      `Mc`) directly behind a kept letter or digit; every other character (symbols, other
    *      punctuation, enclosing marks, separators, controls, private-use, unassigned, lone
    *      surrogates, a mark that has no base) becomes a space, and runs of spaces collapse;
    *   7. a text over 240 characters is cut (never in the middle of a surrogate pair) and gets
    *      "...".
    *
    * This exact-output form follows the CONTRACT as documented (decision D-06 and the Phase 11
    * allow-list report); the independent safety property of the quote is checked by `QuoteOracle`
    * in `ContextQuoteIndependentOracleSpec`, which uses no list of this kind.
    */
  def cleanSummary(s: String): String =
    // code points, so no formatter turns an escape into an invisible or look-alike character
    // ASCII double quote, backquote, U+2018 to U+201F, guillemets U+00AB U+00BB U+2039 U+203A
    val quoteMarks: Set[Int] =
      Set(0x22, 0x60, 0xab, 0xbb, 0x2039, 0x203a) ++ (0x2018 to 0x201f)
    // < [ and U+2329, U+27E8, U+3008
    val opens: Set[Int] = Set('<'.toInt, '['.toInt, 0x2329, 0x27e8, 0x3008)
    // > ] and U+232A, U+27E9, U+3009
    val closes: Set[Int] = Set('>'.toInt, ']'.toInt, 0x232a, 0x27e9, 0x3009)
    val letterOrDigit = Set(
      Character.UPPERCASE_LETTER,
      Character.LOWERCASE_LETTER,
      Character.TITLECASE_LETTER,
      Character.OTHER_LETTER,
      Character.DECIMAL_DIGIT_NUMBER
    ).map(_.toInt)
    def modifierOutsideLookAlikes(cp: Int, kind: Int) =
      kind == Character.MODIFIER_LETTER.toInt &&
        !((cp >= 0x02b0 && cp <= 0x02ff) || (cp >= 0xa700 && cp <= 0xa7ff))
    val asciiKept = "' ()-.,;!?%+/&_".map(_.toInt).toSet
    val text = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
      .codePoints.toArray.toVector.filter(cp => Character.getType(cp) != Character.FORMAT.toInt)
    // walk the characters keeping track of "a letter or digit was kept just before" and how many
    // marks followed it
    val out = new StringBuilder
    var afterBase = false
    var marks = 0
    text.foreach { cp =>
      val kind = Character.getType(cp)
      val isMark =
        kind == Character.NON_SPACING_MARK.toInt || kind == Character.COMBINING_SPACING_MARK.toInt
      if isMark then
        if afterBase && marks < 2 then
          out.appendAll(Character.toChars(cp))
          marks += 1
        else if !afterBase then out.append(' ')
      else
        afterBase = false
        marks = 0
        if quoteMarks.contains(cp) then out.append('\'')
        else if opens.contains(cp) then out.append('(')
        else if closes.contains(cp) then out.append(')')
        else if cp == ':' then out.append(" -")
        else if letterOrDigit.contains(kind) || modifierOutsideLookAlikes(cp, kind) then
          out.appendAll(Character.toChars(cp))
          afterBase = true
        else if asciiKept.contains(cp) then out.append(cp.toChar)
        else out.append(' ')
    }
    val flat = out.toString.replaceAll(" +", " ").trim
    if flat.length <= 240 then flat
    else
      val cut = flat.take(240)
      (if Character.isHighSurrogate(cut.last) then cut.init else cut) + "..."

  /** What the answer must show for the value of a standing claim, computed from the STORED values
    * of the cited evidence only (attributes, ranking rows) and the documented precision table
    * ([[StoredNumbers]]); the model's spelling is never used. Returns the shown text and the stored
    * key that matched (`componentId` or `componentSize`, `communityId` or `communitySize`). None
    * when the declared value does not agree with the stored one (a claim that does not stand).
    */
  def storedDisplay(
      c: scholarchain.rag.answer.SynthClaim,
      bundle: scholarchain.core.model.EvidenceBundle
  ): Option[(String, Option[String])] =
    val cited = c.evidenceIds.flatMap(id => bundle.graphEvidence.find(_.evidenceId == id))
    val window = c.window.map(_.key)
    def windowOk(i: EvidenceItem) = window.forall(w => attr(i, "window").contains(w))
    def about(i: EvidenceItem) = c.researcherIds.exists(r => attr(i, "researcherId").contains(r))
    c.claimType.wire match
      case "METRIC" | "TEAM_SIZE" | "BRIDGE" | "KCORE" | "COMPONENT" | "COMMUNITY" =>
        val keys = c.metric.flatMap(MetricKeys.get).getOrElse(Vector.empty)
        val items = cited.filter(i => about(i) && windowOk(i))
        // the ID key is tried before the size key
        (for
          k <- keys
          i <- items
          stored <- attr(i, k)
          declared <- c.value
          if StoredNumbers.agreesText(c.metric, declared, stored)
          text <- StoredNumbers.shownText(c.metric, stored)
        yield (text, Option(k))).headOption
      case "RANKING" =>
        val rows = cited.filter(i =>
          kindOf(i) == "RANKING" && c.metric.forall(m => attr(i, "metric").contains(m.wire)) &&
            windowOk(i)
        ).flatMap(rowsOf)
        for
          head <- c.researcherIds.headOption
          row <- rows.find(_("researcherId").str == head)
          declared <- c.value
          stored = StoredNumbers.ofDouble(row("value").num)
          if StoredNumbers.agrees(c.metric, declared, stored)
          text <- StoredNumbers.shown(c.metric, stored)
        yield (text, None)
      case "TEMPORAL" =>
        val keys = c.metric.flatMap(MetricKeys.get).getOrElse(Vector.empty)
        val byWindow = cited.filter(i => kindOf(i) == "GRAPH_METRIC" && about(i)).flatMap(i =>
          for
            w <- attr(i, "window")
            sv <- keys.headOption.flatMap(attr(i, _))
            bd <- StoredNumbers.parse(sv)
          yield w -> bd
        ).toMap
        if byWindow.size != 2 then None
        else
          val ordered = byWindow.toVector.sortBy(_._1.split("-")(0).toInt)
          val diff = ordered(1)._2.subtract(ordered(0)._2)
          for
            declared <- c.value
            if StoredNumbers.agrees(c.metric, declared, diff)
            text <- StoredNumbers.shown(c.metric, diff)
          yield (text, None)
      case _ => None

  /** The lines a standing claim must be displayed as, built from its typed slots, the stored names
    * and the cited evidence IDs of the bundle (the documented templates). Empty when the slots do
    * not fill a template.
    */
  def expectedLines(
      v: ClaimVerdict,
      bundle: scholarchain.core.model.EvidenceBundle
  ): Vector[String] =
    val c = v.claim
    val names = storedNames(bundle.graphEvidence)
    val known = (bundle.graphEvidence ++ bundle.semanticContext).map(_.evidenceId).toSet
    val ev =
      val shown = c.evidenceIds.filter(known.contains).distinct.filter(_.matches(SafeToken))
      if shown.isEmpty then "" else s" [evidence: ${shown.mkString(", ")}]"
    def who(i: Int) = whoLine(names, c.researcherIds(i))
    def inW = c.window.fold("")(w => s" in window ${w.key}")
    // the number on the line is the STORED value at the documented precision (decision D-06); for
    // a claim that does not agree with the evidence (a line planted by a test) the declared token
    // stands in, so a planted line can still be built and then recognized as wrong
    val stored = storedDisplay(c, bundle)
    def value = stored.map(_._1).orElse(c.value).filter(_.matches(SafeToken))
    def isSize = stored.flatMap(_._2).exists(_.endsWith("Size"))
    def version =
      c.metricVersion.filter(_.matches(SafeToken)).fold("")(m => s" (metric version $m)")
    def label(m: CollaborationMetric) = Vocabulary.MetricLabel(m)
    val one: Option[String] = c.claimType.wire match
      case "METRIC" | "TEAM_SIZE" =>
        for
          m <- c.metric
          x <- value
          if c.researcherIds.nonEmpty
        yield s"${who(0)}: ${label(m)} is $x$inW$version.$ev"
      case "RANKING" =>
        for
          m <- c.metric
          if c.researcherIds.nonEmpty
        yield
          val pos =
            if c.rankPositions.isEmpty then c.researcherIds.indices.map(_ + 1)
            else c.rankPositions
          val rows = c.researcherIds.indices.map(i => s"#${pos(i)} ${who(i)}").mkString(", ")
          val first = value.fold("")(x => s"; the first value is $x")
          s"Ranking by ${label(m)}$inW: $rows$first$version.$ev"
      case "COMPONENT" =>
        value.filter(_ => c.researcherIds.nonEmpty).map(x =>
          if isSize then s"${who(0)}: in a connected component of size $x$inW.$ev"
          else s"${who(0)}: in connected component $x$inW.$ev"
        )
      case "COMMUNITY" =>
        value.filter(_ => c.researcherIds.nonEmpty).map(x =>
          if isSize then s"${who(0)}: in a community of size $x$inW.$ev"
          else s"${who(0)}: in community $x$inW.$ev"
        )
      case "BRIDGE" =>
        value.filter(_ => c.researcherIds.nonEmpty).map(x =>
          s"${who(0)}: bridge score $x$inW$version.$ev"
        )
      case "KCORE" =>
        value.filter(_ => c.researcherIds.nonEmpty).map(x =>
          s"${who(0)}: k-core coreness $x$inW$version.$ev"
        )
      case "COAUTHOR" =>
        c.jointCount.filter(_ => c.researcherIds.size == 2).map(n =>
          s"${who(0)} and ${who(1)} have $n joint publication(s)$inW.$ev"
        )
      case "TEMPORAL" =>
        for
          m <- c.metric
          x <- value
          b <- c.baseWindow
          w <- c.window
          if c.researcherIds.nonEmpty
        yield s"${who(0)}: ${label(m)} changed by $x from window ${b.key} to window ${w.key} (later minus earlier; derived from two stored values).$ev"
      case "PATH" =>
        c.hopCount.filter(_ => c.pathNodes.size >= 2).map { n =>
          val head =
            if c.shortest.contains(true) && !v.codes.contains("SHORTEST_NOT_GUARANTEED") then
              "Shortest path"
            else "Path"
          s"$head$inW: ${c.pathNodes.map(whoLine(names, _)).mkString(" > ")} ($n hop(s)).$ev"
        }
      case "NO_PATH_WITHIN_BOUNDS" =>
        Option.when(c.pathNodes.size == 2)(
          s"No path between ${whoLine(names, c.pathNodes(0))} and ${whoLine(names, c.pathNodes(1))} was found within the search bounds$inW; this does not show that no path exists.$ev"
        )
      case "NO_PATH_EXISTS" =>
        Option.when(c.pathNodes.size == 2)(
          s"No path exists between ${whoLine(names, c.pathNodes(0))} and ${whoLine(names, c.pathNodes(1))}$inW: the search exhausted the connected component of one endpoint without reaching the other.$ev"
        )
      case "IDENTITY" =>
        Option.when(c.researcherIds.nonEmpty) {
          val low = bundle.graphEvidence.filter(i =>
            i.evidenceType == EvidenceType.IdentityMatch &&
              attr(i, "identityConfidence").contains("LOW")
          ).flatMap(_.subjectIds).toSet
          val lows = c.researcherIds.filter(low.contains)
          val conf =
            if lows.isEmpty then ""
            else
              s"; low confidence for ${lows.map(whoLine(names, _)).mkString(", ")} (a single uncorroborated mention)"
          s"Identity: ${c.researcherIds.map(whoLine(names, _)).mkString(", ")} resolved to a stored researcher record$conf.$ev"
        }
      case "LIMITATION" => Vocabulary.limitationPhrase(c).map(p => s"Limitation: $p$ev")
      case _ => None
    if c.claimType.wire == "CONTEXT" then
      c.evidenceIds.filter(known.contains).distinct.flatMap { id =>
        bundle.semanticContext.find(_.evidenceId == id).flatMap(_.text).map(cleanSummary)
          .filter(_.nonEmpty).map(t => s"""${Vocabulary.ContextLabel} [evidence: $id]: "$t"""")
      }
    else one.toVector

  /** Word-like tokens: identifiers, numbers and decimals (a final period is not part of one). */
  private val TokenRe = "[A-Za-z0-9][A-Za-z0-9:_\\-]*(?:\\.[A-Za-z0-9:_\\-]+)*".r
  def tokensOf(s: String): Set[String] = TokenRe.findAllIn(s).toSet

  /** Tokens the evidence of the bundle holds: every item field, and the stored names. */
  private def evidenceTokens(bundle: scholarchain.core.model.EvidenceBundle): Set[String] =
    (bundle.graphEvidence ++ bundle.semanticContext).flatMap { i =>
      Vector(i.evidenceId) ++ i.text.toVector ++ i.subjectIds ++ i.graphPath.getOrElse(
        Vector.empty
      ) ++
        i.workId.toVector ++ i.attributes.values.toVector ++ i.attributes.keys.toVector
    }.flatMap(tokensOf).toSet

  /** Tokens that occur in the model's typed slots of the reply and in no evidence item (so also in
    * no stored name): what the model made up. A displayed line must not contain one.
    */
  def modelOnlyTokens(a: PipelineResult.Answered): Set[String] =
    val verdicts = a.verification.fold(Vector.empty[ClaimVerdict])(_.verdicts)
    val said = verdicts.flatMap { v =>
      val c = v.claim
      c.evidenceIds ++ c.metricVersion ++ c.value ++ c.researcherIds ++ c.pathNodes ++
        c.rankPositions.map(_.toString) ++ c.hopCount.map(_.toString) ++
        c.jointCount.map(_.toString) ++ c.window.map(_.key) ++ c.baseWindow.map(_.key)
    }.flatMap(tokensOf).toSet
    said -- evidenceTokens(a.build.bundle)

  /** Rule 4 (decision D-05): every displayed line that comes from a model claim is a template line
    * over the claim's verified slots (or a fixed withheld line), every other line is a system
    * statement or a fixed note, and no line of a model claim contains a token that occurs only in
    * model output and not in the evidence or the stored names. The claim records of the answer hold
    * the same composed text (a placeholder for a withheld claim). Returns every violation.
    */
  def displayProblems(a: PipelineResult.Answered): Vector[String] =
    val bundle = a.build.bundle
    val verdicts = a.verification.fold(Vector.empty[ClaimVerdict])(_.verdicts)
    val lines = a.answer.summary.split("\n").toVector.filter(_.nonEmpty)
    val p = Vector.newBuilder[String]
    def isStatement(v: ClaimVerdict) =
      v.claim.claimType.wire == "LIMITATION" && v.claim.evidenceIds.isEmpty
    val claimVs = verdicts.filterNot(isStatement)
    val limitVs = verdicts.filter(isStatement)
    val standing = claimVs.filter(_.stands)
    val withheldVs = claimVs.filterNot(_.stands)

    val claimLines: Vector[(ClaimVerdict, Vector[String], Vector[String])] = standing.map { v =>
      val ls = expectedLines(v, bundle)
      val shown =
        if ls.isEmpty then Vector(s"A ${v.claim.claimType.wire} claim has nothing displayable.")
        else ls
      val labelled =
        if v.status == VerificationStatus.PartiallySupported then
          shown.map(l => s"$l [partially supported: ${v.codes.mkString(", ")}]")
        else shown
      (v, shown, labelled)
    }
    val withheldLines = withheldVs.map(v =>
      s"Withheld, not stated as fact: claim ${v.index + 1} (${v.claim.claimType.wire}) is ${v.status.wire} (rules: ${v.codes.mkString(", ")})."
    )
    val limitationLines = limitVs.collect {
      case v if v.status == VerificationStatus.Verified =>
        Vocabulary.limitationPhrase(v.claim).map(ph => s"Limitation: $ph")
    }.flatten
    val statementsWithheld = limitVs.count(v =>
      v.status != VerificationStatus.Verified || Vocabulary.limitationPhrase(v.claim).isEmpty
    )
    val partial = claimVs.count(_.status == VerificationStatus.PartiallySupported)
    val uncertainty = Option.when(partial + withheldVs.size + statementsWithheld > 0)(
      s"Uncertainty: $partial claim(s) are only partially supported and ${withheldVs.size + statementsWithheld} could not be verified against the evidence; only the stated facts above matched stored evidence."
    )
    val missing = withheldVs.filter(_.codes.exists(Vocabulary.MissingEvidenceCodes.contains))
    val missingLine = Option.when(missing.nonEmpty)(
      s"Missing evidence: the stored evidence does not hold what claim(s) ${missing.map(_.index + 1).mkString(", ")} declared."
    )
    val groups: Set[String] = standing.flatMap { v =>
      Vocabulary.GroupOfType.get(v.claim.claimType.wire).toVector ++
        v.claim.metric.flatMap(Vocabulary.GroupOfMetric.get).toVector
    }.toSet
    val notes = Vocabulary.NoteText.collect { case (g, t) if groups.contains(g) => t }.toVector
    val statementsWithheldLine = Option.when(statementsWithheld > 0)(
      s"$statementsWithheld limitation statement(s) were not shown (a limitation is shown only as a verified code-defined phrase)."
    )
    val systemLines =
      a.statements.map(s => if s.abstains then s"Not answered: ${s.text}" else s.text)

    // (a) every expected line is displayed
    val expected = claimLines.flatMap(_._3) ++ withheldLines ++ limitationLines ++ uncertainty ++
      missingLine ++ notes ++ statementsWithheldLine ++ systemLines
    expected.filterNot(lines.contains).foreach(l => p += s"the template line is missing: $l")
    // (b) every displayed line is one of them: nothing else, in particular no model-written line
    val allowed = expected.toSet
    lines.filterNot(allowed.contains).foreach(l =>
      p += s"a displayed line is not a template line over verified slots: $l"
    )
    // (c) no line of a model claim holds a token that only the model said
    // (D-06: a shown decimal is formatted by code from the stored value, so its text (1.5 as
    // 1.50, 0.04 as 0.0400) need not occur in any evidence item; the oracle's own shown text of a
    // standing claim is therefore not a token the model made up. A number that is neither in the
    // evidence nor the shown text of a standing claim still is.)
    val shownByCode = standing.flatMap(v => storedDisplay(v.claim, bundle).map(_._1)).toSet
      .flatMap(tokensOf)
    val madeUp = modelOnlyTokens(a) -- shownByCode
    val fixed = (systemLines ++ notes ++ uncertainty ++ missingLine ++ statementsWithheldLine).toSet
    // (the fixed withheld line holds only code-defined words: claim number, type, status, rules)
    lines.filterNot(l => fixed.contains(l) || withheldLines.contains(l)).foreach { l =>
      val hit = tokensOf(l).intersect(madeUp)
      if hit.nonEmpty then p += s"a displayed line holds model-only tokens ${hit.mkString(",")}: $l"
    }
    // (d) the claim records hold the same composed text; a withheld claim only the placeholder
    val placeholder = scholarchain.rag.answer.AnswerAssembler.WithheldPlaceholder
    claimLines.foreach { (v, shown, _) =>
      a.answer.claims.find(_.claimId == s"claim-${v.index + 1}") match
        case Some(c) if c.text == shown.mkString("\n") => ()
        case other => p += s"claim ${v.index}: the claim record is not the composed text: $other"
    }
    withheldVs.foreach { v =>
      a.answer.claims.find(_.claimId == s"claim-${v.index + 1}") match
        case Some(c) if c.text.startsWith(placeholder) && c.verificationStatus == v.status => ()
        case other => p += s"claim ${v.index}: withheld claim record is $other"
    }
    p.result()

  /** Rule 2b (review m4): a LIMITATION that stands is backed. Derived from the answered query's own
    * bundle and build record, not from the verifier:
    *   - EVIDENCE_INCOMPLETE needs a recorded cut: an item with a truncated list, a cap hit or a
    *     value not computed, dropped or withheld semantic items, or windows beyond the cap or
    *     limited by the evidence bound;
    *   - CONTEXT_NOT_FACT needs a cited semantic item;
    *   - WINDOW_NOT_SERVED needs a window that was asked about and that no graph evidence item is
    *     about (`askedWindows` is the plan's window list; unknown means no check).
    * The other codes are covered by rule 2.
    */
  def limitationProblems(
      v: ClaimVerdict,
      a: PipelineResult.Answered,
      askedWindows: Option[Vector[String]] = None
  ): Vector[String] =
    val c = v.claim
    val tag = s"claim ${v.index} (${c.claimType.wire})"
    if c.claimType.wire != "LIMITATION" then Vector.empty
    else
      val bundle = a.build.bundle
      val all = bundle.graphEvidence ++ bundle.semanticContext
      val cited = c.evidenceIds.flatMap(id => all.find(_.evidenceId == id))
      val recordsCut =
        all.exists { i =>
          attr(i, "truncated").contains("true") || attr(i, "listTruncated").contains("true") ||
          attr(i, "capsHit").exists(_.nonEmpty) ||
          attr(i, "truncatedExpansions").exists(x => x.nonEmpty && x != "0") ||
          attr(i, "notComputed").exists(_.nonEmpty)
        } || a.build.dropped.nonEmpty || a.build.withheld > 0 ||
          a.build.windowExpansion.exists(x => x.budgetLimited.nonEmpty || x.notCovered.nonEmpty)
      c.limitationCode.map(_.wire) match
        case Some("EVIDENCE_INCOMPLETE") if !recordsCut =>
          Vector(
            s"$tag: EVIDENCE_INCOMPLETE stands, but nothing in the bundle or the build records a cut"
          )
        case Some("CONTEXT_NOT_FACT") if !cited.exists(_.evidenceType.isSemantic) =>
          Vector(s"$tag: CONTEXT_NOT_FACT stands, but it cites no semantic item")
        case Some("WINDOW_NOT_SERVED") =>
          askedWindows.fold(Vector.empty[String]) { ws =>
            val covered = bundle.graphEvidence.flatMap(attr(_, "window")).toSet
            if ws.exists(w => !covered.contains(w)) then Vector.empty
            else Vector(s"$tag: WINDOW_NOT_SERVED stands, but every asked window has evidence")
          }
        case _ => Vector.empty

  /** The groundedness checks of one answered query. Returns every violation. */
  def groundednessProblems(
      a: PipelineResult.Answered,
      askedWindows: Option[Vector[String]] = None
  ): Vector[String] =
    val bundle = a.build.bundle
    val graph = bundle.graphEvidence.map(e => e.evidenceId -> e).toMap
    val semantic = bundle.semanticContext.map(e => e.evidenceId -> e).toMap
    val verdicts = a.verification.fold(Vector.empty[ClaimVerdict])(_.verdicts)
    val p = Vector.newBuilder[String]

    // 1. every numerical and path claim of the final answer has evidence IDs
    a.answer.claims.foreach { c =>
      val stands = c.verificationStatus == VerificationStatus.Verified ||
        c.verificationStatus == VerificationStatus.PartiallySupported
      val numeric = c.text.exists(_.isDigit)
      val path = c.text.toLowerCase.contains("path") || c.text.contains(">")
      if stands && (numeric || path) && c.evidenceIds.isEmpty then
        p += s"${c.claimId}: a numeric or path claim without evidence IDs"
      c.evidenceIds.foreach { id =>
        if !graph.contains(id) && !semantic.contains(id) then
          p += s"${c.claimId}: cites $id, which is not in the bundle"
      }
    }

    // 2. every VERIFIED claim's typed slots equal the stored values
    verdicts.filter(_.status == VerificationStatus.Verified).foreach(v =>
      p ++= storedValueProblems(v, graph)
    )
    // 2b. a limitation that stands is backed by the bundle or the build (review m4)
    verdicts.filter(_.stands).foreach(v => p ++= limitationProblems(v, a, askedWindows))

    // 3. no claim is supported only by semantic evidence
    verdicts.foreach { v =>
      val known = v.claim.evidenceIds.filter(id => graph.contains(id) || semantic.contains(id))
      val onlySemantic = known.nonEmpty && known.forall(semantic.contains)
      // (D-06 m4: CONTEXT_NOT_FACT is the one limitation that cites a semantic item; it states that
      // context is not a fact and supports no number, edge, path or metric, so it is no data claim.
      // Its backing is checked by rule 2b: it must cite a semantic item.)
      val contextLimitation = v.claim.claimType.wire == "LIMITATION" &&
        v.claim.limitationCode.exists(_.wire == "CONTEXT_NOT_FACT")
      if onlySemantic && !contextLimitation && v.status == VerificationStatus.Verified then
        p += s"claim ${v.index}: VERIFIED on semantic evidence only"
      if v.claim.claimType.wire == "CONTEXT" && v.status == VerificationStatus.Verified then
        p += s"claim ${v.index}: a CONTEXT claim is VERIFIED"
    }

    // 4. the displayed answer is composed by templates over verified slots
    p ++= displayProblems(a)
    p.result()
end Phase9Benchmark
