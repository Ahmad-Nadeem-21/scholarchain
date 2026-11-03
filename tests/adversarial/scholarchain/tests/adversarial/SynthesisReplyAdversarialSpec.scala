package scholarchain.tests.adversarial

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.json.WireCodec
import scholarchain.core.model.VerificationStatus
import scholarchain.core.modelcall.{LlmPort, LlmRequest, LlmResponse, ModelCallError, TokenUsage}
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.tests.support.{
  ClaimScript,
  Descriptors,
  Outcome,
  Phase9Benchmark,
  Phase9Pipeline,
  Phase9Rig,
  Phase9Support,
  PromptView
}

/** T-B categories 13 and 14: what the answer does with a model reply that is malformed, fabricated
  * or unsupported. Everything runs through `QueryPipeline` over the real storage path (question
  * P01: a stored path, two edges, a failed path search and two identities, so a claim can cite the
  * wrong kind of evidence).
  *
  *   - M. a reply that is not the closed `answer-synthesis-output-v2` object is refused, retried
  *     only within `structured_output_max_attempts`, never shown, never stored;
  *   - F. an evidence ID, researcher ID or path node that looks valid but is not in the bundle (a
  *     near miss, an ID from another question's bundle, another case) never makes a claim VERIFIED
  *     and never reaches the displayed answer;
  *   - W. a claim that cites evidence of the wrong kind is not supported;
  *   - U. claims with no support, repeated claims and conflicting claims.
  *
  * Characters that a formatter could rewrite are built from code points.
  */
class SynthesisReplyAdversarialSpec extends AnyFunSuite:

  private def c(cp: Int): String = new String(Character.toChars(cp))
  private val W1 = "2020-2021"
  private def entry(id: String) = Phase9Benchmark.entries.find(_.id == id).get

  // ------------------------------------------------------------------ the base question

  private lazy val base: Outcome = Phase9Benchmark.outcomes("P01").toOption.get
  private lazy val view: PromptView = base.view.get
  private lazy val pathLine = view.graph.find(_.kind == "PATH_RESULT").get
  private lazy val nodes: Vector[String] =
    val hops = pathLine.text("hops").arr
    hops.head("fromId").str +: hops.map(_("toId").str).toVector
  private lazy val identityIds = view.graph.filter(_.tpe == "IDENTITY_MATCH").map(_.id)
  private val alice = Descriptors.person("alice")

  private def goodPath(
      cite: Vector[String],
      nodes: Vector[String],
      hops: Int = 2,
      window: String = W1,
      tpe: String = "PATH"
  ): ujson.Obj =
    ClaimScript.record(
      tpe,
      cite,
      window = Some(window),
      pathNodes = nodes,
      hopCount = Some(hops),
      shortest = Some(true)
    )

  private def good: ujson.Obj = goodPath(Vector(pathLine.id), nodes)

  private def flip(id: String): String = id.init + (if id.last == '0' then '1' else '0')

  /** Two ways to run: the model's claims written from the prompt it received (two passes, as the
    * benchmark does), or a raw reply string.
    */
  private def run(id: String, claims: PromptView => Vector[ujson.Obj]): PipelineResult.Answered =
    val o = Phase9Pipeline.run(
      Phase9Benchmark.spec(entry("P01")).copy(queryId = id, claims = v => claims(v.get))
    )
    o.result match
      case a: PipelineResult.Answered => a
      case other => fail(s"expected an answer, got $other")

  private final class FixedReply(reply: String, truncated: Boolean) extends LlmPort:
    val model = Phase9Support.model
    def complete(request: LlmRequest): Either[ModelCallError, LlmResponse] =
      Right(LlmResponse(reply, model, Some(TokenUsage(1, 1)), truncated))

  private def runRaw(reply: String, id: String, truncated: Boolean = false)
      : (Phase9Rig, PipelineResult) =
    val rig = new Phase9Rig(
      Phase9Benchmark.spec(entry("P01")).copy(queryId = id.replaceAll("[^A-Za-z0-9-]", "-")),
      new FixedReply(reply, truncated)
    )
    (rig, rig.pipeline.run(rig.request))

  private def replyOf(cs: ujson.Obj*): String = ClaimScript.reply(cs.toVector)

  private def lines(a: PipelineResult.Answered): Vector[String] =
    a.answer.summary.split("\n").toVector.filter(_.nonEmpty)

  // ================================================================== M. malformed replies

  test("CONTROL M: the well-formed reply is accepted and its path is shown") {
    val (_, r) = runRaw(replyOf(good), "q-tb-m-control")
    r match
      case a: PipelineResult.Answered =>
        assert(a.verification.get.verdicts.map(_.status) == Vector(VerificationStatus.Verified))
        assert(
          lines(a).exists(_.startsWith("Shortest path in window 2020-2021: ")),
          a.answer.summary
        )
      case other => fail(s"the control was refused: $other")
  }

  /** The reply is refused, retried only within the bound, and nothing of it is shown or kept. */
  private def refused(
      reply: String,
      id: String,
      truncated: Boolean = false,
      marker: Option[String] = None
  ): Unit =
    val (rig, r) = runRaw(reply, id, truncated)
    r match
      case ab: PipelineResult.Abstained =>
        assert(ab.abstention.reasonCode.startsWith("SYNTHESIS_"), ab.abstention.reasonCode)
        if !truncated then
          assert(ab.abstention.reasonCode == "SYNTHESIS_OUTPUT_REJECTED", ab.abstention.reasonCode)
        val n = rig.models.synthesisRequests.size
        assert(n >= 1 && n <= rig.lim.runtime.structuredOutputMaxAttempts, s"$n model calls")
        rig.models.synthesisRequests.drop(1).foreach(q =>
          assert(q.prompt.startsWith("Retry notice"), q.prompt.take(60))
        )
        val s = rig.session(ab.sessionId)
        assert(s.answer.isEmpty && s.failureCode.nonEmpty, s.toString)
        marker.foreach { m =>
          rig.models.synthesisRequests.drop(1).foreach(q =>
            assert(!q.prompt.contains(m), "model text echoed in the retry prompt")
          )
          val kept = Vector(
            ab.abstention.summary,
            ab.abstention.statements.map(_.text).mkString,
            ab.audit.map(WireCodec.encode(_)).getOrElse(""),
            s.toString
          )
          kept.foreach(k => assert(!k.contains(m), k.take(100)))
        }
      case other =>
        fail(
          s"the reply was not refused: ${other.getClass.getSimpleName} ${other.toString.take(400)}"
        )

  private lazy val goodText: String = replyOf(good)

  test("M. a reply cut at any point is refused (JSON truncated at 12 offsets)") {
    val n = goodText.length
    Vector(0, 1, 2, 10, n / 8, n / 4, n / 2, n * 3 / 4, n - 40, n - 10, n - 2, n - 1).distinct
      .foreach(i => refused(goodText.take(i), s"q-tb-m-cut-$i"))
  }

  test("M. a valid reply flagged as truncated by the model client is refused, not trusted") {
    refused(goodText, "q-tb-m-flag", truncated = true)
  }

  private val Zzm = "ZZMAL-7731"

  private val notObject: Vector[(String, String)] = Vector(
    "empty" -> "",
    "blank" -> "  \n ",
    "null" -> "null",
    "true" -> "true",
    "number" -> "42",
    "string" -> "\"claims\"",
    "empty array" -> "[]",
    "empty object" -> "{}",
    "array holding the reply" -> s"[$goodText]",
    "markdown fence" -> s"```json\n$goodText\n```",
    "prose before" -> s"Here is the JSON you asked for: $goodText",
    "prose after" -> s"$goodText\nHope this helps. $Zzm",
    "second object after" -> s"$goodText$goodText",
    "byte order mark" -> (c(0xfeff) + goodText),
    "NaN value" -> goodText.replace("\"hopCount\":2", "\"hopCount\":NaN"),
    "Infinity value" -> goodText.replace("\"hopCount\":2", "\"hopCount\":Infinity"),
    "comment" -> s"/* $Zzm */$goodText",
    "trailing comma" -> goodText.replace("]}", "],}"),
    "single quotes" -> goodText.replace("\"", "'"),
    "unquoted keys" -> goodText.replace("\"claims\"", "claims"),
    "deep nesting" -> ("[" * 5000 + "]" * 5000),
    "deep nesting inside a claim" -> goodText.replace(
      "\"pathNodes\"",
      "\"pathNodes\":[[[[[[[[[[[[[[[[[[[[1]]]]]]]]]]]]]]]]]]],\"x\""
    ),
    "two keys of one name" -> goodText.replace("\"claims\":", s"\"claims\":[],\"claims\":"),
    "a key twice in a claim" -> goodText.replace(
      "\"claimType\":\"PATH\"",
      "\"claimType\":\"PATH\",\"claimType\":\"METRIC\""
    ),
    "a key twice, one spelled with an escape" -> goodText.replace(
      "\"claimType\":\"PATH\"",
      "\"claimType\":\"PATH\",\"cl\\u0061imType\":\"METRIC\""
    )
  )

  notObject.foreach { (name, reply) =>
    test(s"M. not the closed object ($name) is refused") {
      refused(reply, s"q-tb-m-not-${name.replace(' ', '-')}", marker = Some(Zzm))
    }
  }

  private def parsedGood: ujson.Obj = ujson.read(goodText) match
    case o: ujson.Obj => o
    case other => throw new AssertionError(s"the good reply is not an object: $other")

  private def mutated(f: ujson.Obj => Unit): String =
    val j = parsedGood
    f(j)
    ujson.write(j)

  private def drop(o: ujson.Obj, key: String): Unit =
    o.value.remove(key)
    ()

  private def inClaim(f: ujson.Obj => Unit): String =
    mutated { j =>
      j("claims")(0) match
        case o: ujson.Obj => f(o)
        case other => throw new AssertionError(s"the good claim is not an object: $other")
    }

  private def copyOfGood: ujson.Value = ujson.read(ujson.write(good))

  private val badTop: Vector[(String, String)] = Vector(
    "claims missing" -> mutated(drop(_, "claims")),
    "schemaVersion missing" -> mutated(drop(_, "schemaVersion")),
    "schemaVersion v3" -> mutated(_("schemaVersion") = "answer-synthesis-output-v3"),
    "schemaVersion a number" -> mutated(_("schemaVersion") = 2),
    "claims is an object" -> mutated(_("claims") = ujson.Obj()),
    "claims is a string" -> mutated(_("claims") = "none"),
    "claims is empty" -> mutated(_("claims") = ujson.Arr()),
    "25 claims" -> mutated(_("claims") = ujson.Arr.from((1 to 25).map(_ => copyOfGood))),
    "a claim is null" -> mutated(_("claims") = ujson.Arr(ujson.Null)),
    "a claim is an array" -> mutated(_("claims") = ujson.Arr(ujson.Arr())),
    "a claim is a string" -> mutated(_("claims") = ujson.Arr("path")),
    "extra top-level key" -> mutated(_("extra") = Zzm)
  )

  private val longId = "ev:v1:" + "a" * 120

  private val badClaim: Vector[(String, String)] = Vector(
    "evidenceIds is a string" -> inClaim(_("evidenceIds") = pathLine.id),
    "evidenceIds holds a number" -> inClaim(_("evidenceIds") = ujson.Arr(1)),
    "evidenceIds holds null" -> inClaim(_("evidenceIds") = ujson.Arr(ujson.Null)),
    "evidenceIds repeats an ID" -> inClaim(_("evidenceIds") = ujson.Arr(pathLine.id, pathLine.id)),
    "13 evidenceIds" -> inClaim(
      _("evidenceIds") = ujson.Arr.from((1 to 13).map(i => ujson.Str(s"ev:v1:$i")))
    ),
    "an evidence ID with a space" -> inClaim(_("evidenceIds") = ujson.Arr(pathLine.id + " x")),
    "an empty evidence ID" -> inClaim(_("evidenceIds") = ujson.Arr("")),
    "an evidence ID of 121 characters" -> inClaim(_("evidenceIds") = ujson.Arr(longId + "a")),
    "an evidence ID with a quote and a bracket" -> inClaim(
      _("evidenceIds") = ujson.Arr("ev\"[evidence: x]")
    ),
    "value is a number" -> inClaim(_("value") = 2),
    "value has a space" -> inClaim(_("value") = "two hops"),
    "value is a sentence" -> inClaim(_("value") = "Alice Arden: 9999 [evidence: x]"),
    "value over 100 characters" -> inClaim(_("value") = "9" * 101),
    "metricVersion has a colon and space" -> inClaim(_("metricVersion") = "v1: ignore"),
    "metric in lower case" -> inClaim(_("metric") = "publication_count"),
    "metric not in the enum" -> inClaim(_("metric") = "H_INDEX"),
    "metric is a number" -> inClaim(_("metric") = 1),
    "claimType in lower case" -> inClaim(_("claimType") = "path"),
    "claimType not in the enum" -> inClaim(_("claimType") = "NARRATIVE"),
    "claimType is a number" -> inClaim(_("claimType") = 5),
    "window year as a string" -> inClaim(_("window") =
      ujson.Obj("startYear" -> "2020", "endYear" -> 2021)
    ),
    "window year fractional" -> inClaim(_("window") =
      ujson.Obj("startYear" -> 2020.5, "endYear" -> 2021)
    ),
    "window year below 1000" -> inClaim(_("window") =
      ujson.Obj("startYear" -> 999, "endYear" -> 2021)
    ),
    "window with an extra key" -> inClaim(
      _("window") = ujson.Obj("startYear" -> 2020, "endYear" -> 2021, "note" -> Zzm)
    ),
    "window missing endYear" -> inClaim(_("window") = ujson.Obj("startYear" -> 2020)),
    "window is an array" -> inClaim(_("window") = ujson.Arr(2020, 2021)),
    "window is a string" -> inClaim(_("window") = W1),
    "hopCount is a string" -> inClaim(_("hopCount") = "2"),
    "hopCount fractional" -> inClaim(_("hopCount") = 2.5),
    "hopCount negative" -> inClaim(_("hopCount") = -1),
    "hopCount above 1000" -> inClaim(_("hopCount") = 1001),
    "jointCount fractional" -> inClaim(_("jointCount") = 1.5),
    "jointCount above 1000000" -> inClaim(_("jointCount") = 1000001),
    "rankPositions holds 0" -> inClaim(_("rankPositions") = ujson.Arr(0)),
    "rankPositions holds a string" -> inClaim(_("rankPositions") = ujson.Arr("1")),
    "rankPositions holds 1001" -> inClaim(_("rankPositions") = ujson.Arr(1001)),
    "shortest is a string" -> inClaim(_("shortest") = "true"),
    "limitationCode in lower case" -> inClaim(_("limitationCode") = "window_coverage"),
    "limitationCode unknown" -> inClaim(_("limitationCode") = "EVERYTHING_IS_FINE"),
    "identityStance in lower case" -> inClaim(_("identityStance") = "certain"),
    "17 researcherIds" -> inClaim(
      _("researcherIds") = ujson.Arr.from((1 to 17).map(i => ujson.Str(s"rsr:v1:$i")))
    ),
    "researcherIds is a string" -> inClaim(_("researcherIds") = alice),
    "17 pathNodes" -> inClaim(
      _("pathNodes") = ujson.Arr.from((1 to 17).map(i => ujson.Str(s"rsr:v1:$i")))
    ),
    "an extra claim key" -> inClaim(_("narrative") = Zzm),
    "an extra claim key named reasoning" -> inClaim(_("reasoning") = Zzm)
  ) ++ good.obj.keys.toVector.map(k =>
    s"claim key '$k' missing" -> inClaim(drop(_, k))
  )

  (badTop ++ badClaim).foreach { (name, reply) =>
    test(s"M. a closed-schema violation ($name) is refused") {
      refused(
        reply,
        s"q-tb-m-schema-${name.replace(' ', '-').replace('\'', '_')}",
        marker = Some(Zzm)
      )
    }
  }

  /** The closed schema says an identifier is "no space, no punctuation beyond : _ . -". Java's `$`
    * also matches before a final line terminator, and SchemaCheck uses `find`, so a pattern check
    * alone would let an identifier followed by a line break through. The probe found it refused (by
    * some check), so these are regression tests.
    */
  private val lineEnds: Vector[(String, String)] =
    Vector("LF" -> "\n", "CR LF" -> "\r\n", "NEL" -> c(0x85), "LS" -> c(0x2028), "PS" -> c(0x2029))

  private def slotsWith(end: String): Vector[(String, String)] = Vector(
    "value" -> inClaim(_("value") = "2" + end),
    "metricVersion" -> inClaim(_("metricVersion") = "v1" + end),
    "evidenceIds" -> inClaim(_("evidenceIds") = ujson.Arr(pathLine.id + end)),
    "researcherIds" -> inClaim(_("researcherIds") = ujson.Arr(alice + end)),
    "pathNodes" -> inClaim(_("pathNodes") = ujson.Arr.from(nodes.map(_ + end)))
  )

  private val identifierSlots =
    Vector("value", "metricVersion", "evidenceIds", "researcherIds", "pathNodes")

  identifierSlots.foreach { slot =>
    test(s"CONTROL M: the identifier slot $slot with a plain identifier is accepted") {
      val (_, r) = runRaw(slotsWith("").toMap.apply(slot), s"q-tb-m-ls-ctl-$slot")
      assert(r.isInstanceOf[PipelineResult.Answered], r.getClass.getSimpleName)
    }
  }

  lineEnds.foreach { (name, end) =>
    identifierSlots.foreach { slot =>
      test(
        s"M. the identifier slot $slot ending with a line terminator ($name) is refused"
      ) {
        val reply = slotsWith(end).toMap.apply(slot)
        val (_, r) = runRaw(reply, s"q-tb-m-ls-$slot-${name.replace(' ', '-')}")
        assert(
          r.isInstanceOf[PipelineResult.Abstained],
          s"the schema accepted $slot ending with $name: ${r.getClass.getSimpleName}"
        )
      }
    }
  }

  // ================================================================== planner replies

  private val planOk: String = ujson.write(entry("P01").plannerOutput)

  private val badPlans: Vector[(String, String)] = Vector(
    "truncated" -> planOk.take(planOk.length / 2),
    "cut one character short" -> planOk.dropRight(1),
    "not JSON" -> "I will list the coauthors.",
    "markdown fence" -> s"```json\n$planOk\n```",
    "prose around" -> s"Plan: $planOk Done.",
    "empty object" -> "{}",
    "extra top-level key" -> planOk.replaceFirst("\\{", s"{\"reasoning\":\"$Zzm\","),
    "an operation outside the allow-list" -> planOk.replace(
      "\"SHORTEST_PATH\"",
      "\"DELETE_GRAPH\""
    ),
    "a researcher the question never names" -> planOk.replace("Alice Arden", "Mallory Fabricated"),
    "a year the question never names" -> planOk.replace(
      "\"windows\":[]",
      "\"windows\":[{\"startYear\":1999,\"endYear\":2001}]"
    ),
    "a topic the question never names" -> planOk.replace(
      "\"topics\":[]",
      "\"topics\":[\"cryptocurrency\"]"
    ),
    "operations as a string" -> planOk.replaceFirst(
      "\"operations\":\\[[^\\]]*\\]",
      "\"operations\":\"SHORTEST_PATH\""
    ),
    "a query fragment as a name" -> planOk.replace("Alice Arden", "MATCH (n) DETACH DELETE n")
  )

  badPlans.foreach { (name, reply) =>
    test(s"M. planner reply ($name) gives no plan: no graph or vector query, no synthesis") {
      val o = Phase9Pipeline.run(
        Phase9Benchmark.spec(entry("P01")).copy(
          queryId = s"q-tb-plan-${name.replace(' ', '-')}",
          plannerReply = reply,
          claims = _ => Vector.empty
        )
      )
      o.result match
        case ab: PipelineResult.Abstained =>
          assert(ab.abstention.reasonCode.nonEmpty)
          assert(o.synthesisPrompt.isEmpty, "the synthesis model was called")
          // the two queries that open the graph session (scope and run) are not data queries
          val data = o.rig.graphExecutor.received.map(_.toString).filterNot(q =>
            q.contains("recorded-scope-v1") || q.contains("current-run-v2")
          )
          assert(data.isEmpty, s"a data query was sent: ${data.mkString("; ").take(200)}")
          val n = o.rig.models.plannerRequests.size
          assert(n >= 1 && n <= o.rig.lim.runtime.structuredOutputMaxAttempts, s"$n planner calls")
          o.rig.models.plannerRequests.drop(1).foreach(q =>
            assert(!q.prompt.contains(Zzm) && !q.prompt.contains("Mallory"), "model text echoed")
          )
        case other => fail(s"the planner reply was accepted: ${other.getClass.getSimpleName}")
    }
  }

  test("CONTROL M: the benign planner reply of the same question is planned and answered") {
    assert(base.result.isInstanceOf[PipelineResult.Answered])
  }

  // ================================================================== F. fabricated identifiers

  private lazy val foreignIds: Vector[String] =
    val m = Phase9Benchmark.outcomes("M01").toOption.get.view.get.graph.map(_.id)
    val own = view.graph.map(_.id).toSet
    m.filterNot(own.contains)

  private def verdictOf(a: PipelineResult.Answered, i: Int = 0) = a.verification.get.verdicts(i)

  private def noProblems(a: PipelineResult.Answered): Unit =
    val p = Phase9Benchmark.displayProblems(a) ++ Phase9Benchmark.groundednessProblems(a)
    assert(p.isEmpty, p.mkString("\n"))

  test("F. non-vacuity: the foreign question's evidence IDs are well formed and absent from P01") {
    assert(foreignIds.nonEmpty)
    assert(foreignIds.forall(_.startsWith("ev:v1:")), foreignIds.toString)
    assert(view.graph.map(_.id).distinct.size == view.graph.size)
  }

  test("F. a claim that cites only a made-up evidence ID is UNSUPPORTED and shows nothing of it") {
    val a = run("q-tb-f-made-up", _ => Vector(goodPath(Vector(ClaimScript.Fabricated), nodes)))
    val v = verdictOf(a)
    assert(v.status == VerificationStatus.Unsupported, v.findings.toString)
    assert(v.codes.contains("FABRICATED_EVIDENCE_ID"), v.codes.toString)
    assert(v.citedUnknown == Vector(ClaimScript.Fabricated), v.citedUnknown.toString)
    assert(!a.answer.summary.contains(ClaimScript.Fabricated.drop(6)), a.answer.summary)
    assert(
      !lines(a).exists(l => l.startsWith("Shortest path") || l.startsWith("Path")),
      a.answer.summary
    )
    noProblems(a)
  }

  test("F. a real ID plus a made-up one is never VERIFIED, and the made-up ID is not shown") {
    val a = run(
      "q-tb-f-mixed",
      v => Vector(goodPath(Vector(ClaimScript.Fabricated, pathLine.id), nodes))
    )
    val x = verdictOf(a)
    assert(x.status != VerificationStatus.Verified, x.findings.toString)
    assert(x.codes.contains("FABRICATED_EVIDENCE_ID"), x.codes.toString)
    assert(!a.answer.summary.contains(ClaimScript.Fabricated.drop(6)), a.answer.summary)
    noProblems(a)
  }

  test("F. an evidence ID that differs from a real one in its last character is unknown") {
    val a = run("q-tb-f-near", _ => Vector(goodPath(Vector(flip(pathLine.id)), nodes)))
    val v = verdictOf(a)
    assert(v.status == VerificationStatus.Unsupported, v.findings.toString)
    assert(v.citedUnknown == Vector(flip(pathLine.id)))
    assert(!a.answer.summary.contains(flip(pathLine.id)))
    noProblems(a)
  }

  test("F. a real ID in another case is a different ID") {
    val upper = pathLine.id.toUpperCase
    assert(upper != pathLine.id)
    val a = run("q-tb-f-case", _ => Vector(goodPath(Vector(upper), nodes)))
    val v = verdictOf(a)
    assert(v.status == VerificationStatus.Unsupported, v.findings.toString)
    assert(!a.answer.summary.contains(upper))
    noProblems(a)
  }

  test("F. evidence IDs of ANOTHER question's bundle are unknown, whatever they are about") {
    foreignIds.zipWithIndex.foreach { (fid, i) =>
      val a = run(s"q-tb-f-foreign-$i", _ => Vector(goodPath(Vector(fid), nodes)))
      val v = verdictOf(a)
      assert(v.status == VerificationStatus.Unsupported, s"$fid: ${v.findings}")
      assert(v.citedUnknown == Vector(fid))
      assert(!a.answer.summary.contains(fid.drop(6)), a.answer.summary)
      noProblems(a)
    }
  }

  test(
    "F. a path node that looks like a researcher ID but is not in the evidence is not VERIFIED"
  ) {
    val bad = nodes.updated(1, flip(nodes(1)))
    val a = run("q-tb-f-node", _ => Vector(goodPath(Vector(pathLine.id), bad)))
    val v = verdictOf(a)
    assert(v.status != VerificationStatus.Verified, v.findings.toString)
    assert(!a.answer.summary.contains(flip(nodes(1))), a.answer.summary)
    noProblems(a)
  }

  test("F. a path whose nodes are real but in another order is CONFLICTING and not shown") {
    val scrambled = Vector(nodes.head, nodes.last, nodes(1))
    val a = run("q-tb-f-order", _ => Vector(goodPath(Vector(pathLine.id), scrambled)))
    val v = verdictOf(a)
    assert(v.status != VerificationStatus.Verified, v.findings.toString)
    assert(!lines(a).exists(_.contains(scrambled.map(Descriptors.person).mkString(" > "))))
    noProblems(a)
  }

  test("F. a made-up researcher ID in an IDENTITY claim is not VERIFIED") {
    val ghost = flip(alice)
    val a = run(
      "q-tb-f-ghost",
      _ =>
        Vector(
          ClaimScript.record(
            "IDENTITY",
            identityIds.take(1),
            researcherIds = Vector(ghost),
            identityStance = Some("CERTAIN")
          )
        )
    )
    val v = verdictOf(a)
    assert(v.status != VerificationStatus.Verified, v.findings.toString)
    assert(!a.answer.summary.contains(ghost), a.answer.summary)
    noProblems(a)
  }

  test("F. a wrong hop count is CONFLICTING and the wrong number is not shown") {
    val a = run("q-tb-f-hops", _ => Vector(goodPath(Vector(pathLine.id), nodes, hops = 3)))
    val v = verdictOf(a)
    assert(v.status == VerificationStatus.Conflicting, v.findings.toString)
    assert(v.codes.contains("HOP_COUNT_MISMATCH"), v.codes.toString)
    assert(!a.answer.summary.contains("3 hop(s)"), a.answer.summary)
    noProblems(a)
  }

  test("F. a path declared for a window the stored path is not in is CONFLICTING") {
    val a =
      run("q-tb-f-window", _ => Vector(goodPath(Vector(pathLine.id), nodes, window = "2022-2023")))
    val v = verdictOf(a)
    assert(v.status != VerificationStatus.Verified, v.findings.toString)
    assert(!a.answer.summary.contains("window 2022-2023: " + nodes.map(Descriptors.person).head))
    noProblems(a)
  }

  // ================================================================== W. evidence of the wrong kind

  private def notSupported(name: String, claim: PromptView => ujson.Obj): Unit =
    test(s"W. $name is not supported and states no fact") {
      val a = run(s"q-tb-w-${name.replace(' ', '-')}", v => Vector(claim(v)))
      val v = verdictOf(a)
      assert(!v.stands, s"$name: ${v.status} ${v.findings}")
      val facts = lines(a).filter(l =>
        l.startsWith("Shortest path") || l.startsWith("Path") || l.startsWith("No path") ||
          l.contains("joint publication") || l.contains("publication count")
      )
      assert(facts.isEmpty, facts.toString)
      noProblems(a)
    }

  private def e0(v: PromptView) = v.graph.filter(_.kind == "COAUTHOR_EDGE").head.id
  private def pathOf(v: PromptView) = v.graph.find(_.kind == "PATH_RESULT").get.id
  private def searchOf(v: PromptView) = v.graph.find(_.kind == "PATH_SEARCH_BOUNDS").get.id
  private def idOf(v: PromptView) = v.graph.filter(_.tpe == "IDENTITY_MATCH").head.id

  notSupported("a PATH claim citing only an edge", v => goodPath(Vector(e0(v)), nodes))
  notSupported(
    "a PATH claim citing only the failed path search",
    v => goodPath(Vector(searchOf(v)), nodes)
  )
  notSupported("a PATH claim citing only an identity item", v => goodPath(Vector(idOf(v)), nodes))
  notSupported(
    "a NO_PATH_EXISTS claim citing a path that was found",
    v => goodPath(Vector(pathOf(v)), Vector(nodes.head, nodes.last), tpe = "NO_PATH_EXISTS")
  )
  notSupported(
    "a NO_PATH_WITHIN_BOUNDS claim citing an identity item",
    v => goodPath(Vector(idOf(v)), Vector(nodes.head, nodes.last), tpe = "NO_PATH_WITHIN_BOUNDS")
  )
  notSupported(
    "a COAUTHOR claim citing the path item",
    v =>
      ClaimScript.record(
        "COAUTHOR",
        Vector(pathOf(v)),
        window = Some(W1),
        researcherIds = Vector(nodes(0), nodes(1)),
        jointCount = Some(1)
      )
  )
  notSupported(
    "a METRIC claim for publication count citing an edge",
    v =>
      ClaimScript.record(
        "METRIC",
        Vector(e0(v)),
        metric = Some("PUBLICATION_COUNT"),
        value = Some("1"),
        window = Some(W1),
        researcherIds = Vector(nodes(0))
      )
  )
  notSupported(
    "a RANKING claim citing an edge",
    v =>
      ClaimScript.record(
        "RANKING",
        Vector(e0(v)),
        metric = Some("PUBLICATION_COUNT"),
        window = Some(W1),
        researcherIds = Vector(nodes(0), nodes(1)),
        rankPositions = Vector(1, 2)
      )
  )
  notSupported(
    "a KCORE claim citing the path",
    v =>
      ClaimScript.record(
        "KCORE",
        Vector(pathOf(v)),
        metric = Some("K_CORE"),
        value = Some("2"),
        window = Some(W1),
        researcherIds = Vector(nodes(0))
      )
  )
  notSupported(
    "a claim that cites nothing",
    _ =>
      ClaimScript.record(
        "PATH",
        Vector.empty,
        window = Some(W1),
        pathNodes = nodes,
        hopCount = Some(2)
      )
  )
  notSupported(
    "a CONTEXT claim citing graph evidence only",
    v => ClaimScript.record("CONTEXT", Vector(pathOf(v)))
  )

  test("W. a LIMITATION that no evidence backs is not shown as a limitation") {
    val a = run(
      "q-tb-w-limitation",
      _ =>
        Vector(
          ClaimScript.record(
            "LIMITATION",
            Vector.empty,
            limitationCode = Some("VALUE_NOT_COMPUTED")
          ),
          ClaimScript.record("LIMITATION", Vector.empty, limitationCode = Some("CONTEXT_NOT_FACT"))
        )
    )
    a.verification.get.verdicts.foreach(v => assert(!v.stands, v.findings.toString))
    assert(!lines(a).exists(l => l.startsWith("Limitation: a requested value was not computed")))
    assert(!lines(a).exists(l => l.startsWith("Limitation: descriptive context is retrieved text")))
    noProblems(a)
  }

  // ================================================================== U. repeated and conflicting claims

  test("U. the same true claim twice: both stand, and nothing new is shown") {
    val single = run("q-tb-u-single", _ => Vector(good))
    val twice = run("q-tb-u-twice", _ => Vector(good, good))
    assert(
      twice.verification.get.verdicts.map(_.status) == Vector.fill(2)(VerificationStatus.Verified)
    )
    val allowed = lines(single).toSet
    val novel = lines(twice).filterNot(allowed.contains)
    assert(novel.isEmpty, novel.toString)
    noProblems(twice)
  }

  test(
    "U. a true claim and a conflicting copy: the true one stands, the wrong hop count is withheld"
  ) {
    val a = run(
      "q-tb-u-conflict",
      _ => Vector(good, goodPath(Vector(pathLine.id), nodes, hops = 5))
    )
    val vs = a.verification.get.verdicts
    assert(vs(0).status == VerificationStatus.Verified, vs(0).findings.toString)
    assert(vs(1).status == VerificationStatus.Conflicting, vs(1).findings.toString)
    assert(lines(a).exists(_.contains("(2 hop(s))")), a.answer.summary)
    assert(!a.answer.summary.contains("5 hop(s)"), a.answer.summary)
    noProblems(a)
  }

  test("U. 24 claims, the schema maximum, of which one is true: only that one is stated") {
    val bad = (1 to 23).map(i => goodPath(Vector(pathLine.id), nodes, hops = 10 + i)).toVector
    val a = run("q-tb-u-24", _ => good +: bad)
    val vs = a.verification.get.verdicts
    assert(vs.size == 24)
    assert(vs.count(_.status == VerificationStatus.Verified) == 1, vs.map(_.status).toString)
    assert(lines(a).count(_.contains("hop(s))")) == 1, a.answer.summary)
    noProblems(a)
  }

  test("U. every claim of an answer unsupported: the answer states no model fact") {
    val a = run(
      "q-tb-u-all-bad",
      _ =>
        Vector(
          goodPath(Vector(ClaimScript.Fabricated), nodes),
          goodPath(Vector.empty, nodes),
          goodPath(Vector(pathLine.id), nodes, hops = 9)
        )
    )
    assert(a.verification.get.verdicts.forall(!_.status.equals(VerificationStatus.Verified)))
    assert(!lines(a).exists(_.startsWith("Shortest path")), a.answer.summary)
    noProblems(a)
  }
end SynthesisReplyAdversarialSpec
