package scholarchain.tests.integration

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.VerificationStatus
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.storage.neptune.read.ResearcherLookup
import scholarchain.tests.support.{
  DelegatingPort,
  Descriptors,
  ClaimScript,
  Phase9Benchmark,
  Phase9Graph,
  Phase9Pipeline,
  Phase9Support
}

/** Benchmark-query suite, part 2 (test-engineer, Phase 9 T2).
  *
  * Each of the 28 questions of part 1 (and the T2-only questions E01 to E20) runs end to end
  * through `QueryPipeline` over the real storage path: the real Neptune loader and read port, the
  * real vector loader and query port (both fed by ONE real Spark run), in-memory DynamoDB and
  * ordinary S3, and `DeterministicLlm` scripted for synthesis (the planner repeats the scripted
  * plan of part 1). Part 1 scores planning and resolution; part 2 scores, separately:
  *
  *   - planning and resolution (reusing part 1's expected plans and readiness);
  *   - deterministic graph retrieval (the set of graph evidence items);
  *   - semantic retrieval (the set of semantic context items), never mixed with the graph score;
  *   - verification (per-claim status and rule codes, overall status, summary labelling);
  *   - abstention (answer or abstention kind, reason code);
  *   - the audit read back with `QueryAudits.getAudit`.
  *
  * Expected evidence is written as descriptors (what the item states), never as IDs.
  */
class BenchmarkPart2Spec extends AnyFunSuite:

  private val entries = Phase9Benchmark.entries

  // ------------------------------------------------------------------ the data file

  test("data: both prompt versions and hashes are the real manifest's") {
    val p = Phase9Benchmark.part2("prompts")
    Vector("planner" -> "query-planner", "synthesis" -> "answer-synthesis").foreach { (k, id) =>
      val spec = Phase9Support.library.get(id).get
      assert(p(k)("id").str == id && p(k)("version").str == spec.version, k)
      assert(p(k)("promptSha256").str == spec.promptSha256, k)
    }
    assert(
      Phase9Support.library.get("answer-synthesis").get.promptSha256 ==
        "sha256:66279951d8f51cfd7bdb5697527724307c49dd9942be4a6594abde93e82e9b16"
    )
  }

  test("data: every question of part 1 is run, once, and the T2-only questions are E01 to E20") {
    val part1 = Phase9Benchmark.part1("questions").arr.map(_("id").str).toVector
    val ids = entries.map(_.id)
    assert(ids.distinct == ids)
    assert(part1.size == 28 && part1.forall(ids.contains), part1.filterNot(ids.contains))
    assert(ids.filter(_.startsWith("E")) == (1 to 20).map(i => f"E$i%02d").toVector)
    assert(entries.size == 48)
  }

  test("data: the benchmark covers answers, abstentions and every kind of bad claim") {
    val kinds = entries.map(_.kind).groupBy(identity).view.mapValues(_.size).toMap
    // D-03 turned eight abstentions (Q-R1, Q-W1) into answers: 29 answered, 11 abstained
    assert(kinds("ANSWERED") >= 25 && kinds("ABSTAINED") >= 10, kinds)
    val codes = entries.flatMap(_.json("expect").obj.get("claims").toVector.flatMap(_.arr)).flatMap(
      _("codes").arr.map(_.str)
    ).toSet
    Vector(
      "VALUE_MISMATCH", // a wrong value
      // MISSING_DECLARATION (a measure claim with no value) is no longer reachable through a model
      // reply: answer-synthesis-output-v3 requires `value`, so such a reply is refused as a whole
      // (E18 expects SYNTHESIS_OUTPUT_REJECTED); the rule stays in the verifier (rag unit tests)
      "EVIDENCE_TYPE_MISFIT", // COMMUNITY evidence for a k-core claim
      "SEMANTIC_ONLY_SUPPORT", // vector-only support for a metric
      "FABRICATED_EVIDENCE_ID", // a fabricated evidence ID
      "PATH_MISMATCH", // a path hop out of order
      "NO_PATH_EVIDENCE_MISSING", // "no path exists" with no search item the model was shown
      "RANK_POSITION_MISMATCH", // a rank position bound to the wrong researcher
      "RANK_ORDER_MISMATCH", // rank positions in the wrong order
      "HOP_COUNT_MISMATCH", // a wrong hop count
      "JOINT_COUNT_MISMATCH" // a wrong joint publication count
    ).foreach(c => assert(codes.contains(c), s"no benchmark claim expects $c"))
    // the v3 form of the missing-value claim: the whole reply is refused by the closed schema
    assert(
      entries.find(_.id == "E18").exists(e =>
        e.kind == "ABSTAINED" && e.expect("reason").str == "SYNTHESIS_OUTPUT_REJECTED"
      ),
      "E18 must expect SYNTHESIS_OUTPUT_REJECTED"
    )
  }

  test("data: the semantic selectors each match rows of the real Spark run") {
    val rows = Phase9Graph.summaryRows
    val types = rows.map(_("documentType").str).groupBy(identity).view.mapValues(_.size).toMap
    info(s"Spark summary rows by document type: ${types.toVector.sorted}")
    Vector("researcher-profile", "community", "topic", "collaboration-path").foreach(t =>
      assert(types.contains(t), s"the Spark run wrote no $t summary: $types")
    )
    entries.flatMap(_.json("semantic").arr).foreach(sel =>
      assert(Phase9Benchmark.candidates(sel).nonEmpty)
    )
  }

  // ------------------------------------------------------------------ oracles written by hand

  test("oracle: values written by hand from the fixture works equal the stored values") {
    val oracle = Phase9Benchmark.part2("oracles")("stored").arr.toVector
    assert(oracle.nonEmpty)
    // The items come from a real run of T01 (Alice, both windows), E01, E02 and D02
    val items = entries.flatMap(e =>
      Phase9Benchmark.outcomes(
        e.id
      ).toOption.toVector.flatMap(_.bundle.toVector).flatMap(_.graphEvidence)
    )
    val byDescriptor = items.map(i => Descriptors.ofItem(i) -> i).toMap
    oracle.foreach { o =>
      val d = Descriptors.expected(o("descriptor").str)
      val item = byDescriptor.getOrElse(d, fail(s"no evidence item $d was retrieved"))
      val actual = item.attributes.getOrElse(o("field").str, fail(s"no ${o("field").str} in $d"))
      assert(
        BigDecimal(actual) == BigDecimal(o("value").str),
        s"$d ${o("field").str}: stored $actual, expected by hand ${o("value").str}"
      )
    }
  }

  // ------------------------------------------------------------------ one test per question

  entries.foreach { e =>
    test(s"benchmark part 2 ${e.id}: ${e.json.obj.get("extra").fold(e.id)(_("category").str)}") {
      val score = Phase9Benchmark.scores.find(_.id == e.id).get
      val failures = score.categories.filterNot(_.ok)
      assert(
        failures.isEmpty,
        failures.map(c => s"${c.name}: ${c.problems.mkString(" | ")}").mkString("\n")
      )
    }
  }

  // ------------------------------------------------------------------ totals

  test(
    "totals: planning, resolution, graph retrieval, semantic retrieval, verification, abstention, audit"
  ) {
    val scores = Phase9Benchmark.scores
    // each category counts the questions it applies to
    val outcomes = Phase9Benchmark.outcomes
    def has(e: scholarchain.tests.support.BenchEntry) = e.synthesis.nonEmpty
    val byId = entries.map(e => e.id -> e).toMap
    def score(name: String, take: scholarchain.tests.support.BenchEntry => Boolean): (Int, Int) =
      val ids = scores.filter(s => take(byId(s.id)))
      (ids.count(_.category(name).ok), ids.size)
    val rows = Vector(
      "planning" -> score("planning", _ => true),
      "resolution" -> score("resolution", _.refusalCode.isEmpty),
      "graph retrieval (deterministic)" -> score("graph", _ => true),
      "semantic retrieval" -> score("semantic", _ => true),
      "verification" -> score("verification", has),
      "abstention / answer kind" -> score("abstention", _ => true),
      "audit read back" -> score("audit", _ => true)
    )
    rows.foreach((n, r) => println(s"BENCHMARK part2: $n ${r._1}/${r._2}"))
    val answered =
      outcomes.values.count(_.toOption.exists(_.result.isInstanceOf[PipelineResult.Answered]))
    println(
      s"BENCHMARK part2: questions=${entries.size} answered=$answered abstained=${entries.size - answered}"
    )
    val verified = entries.filter(has).flatMap(e =>
      outcomes(e.id).toOption.toVector.flatMap(_.result match
        case a: PipelineResult.Answered =>
          a.verification.toVector.flatMap(_.verdicts.map(_.status.wire))
        case _ => Vector.empty)
    )
    println(
      s"BENCHMARK part2: scripted claims by status ${verified.groupBy(identity).view.mapValues(_.size).toVector.sorted}"
    )
    scores.filterNot(_.ok).foreach(s =>
      println(s"BENCHMARK part2 FAIL ${s.id}: ${s.categories.filterNot(_.ok).map(c =>
          s"${c.name}: ${c.problems.mkString("; ")}"
        ).mkString(" || ")}")
    )
    rows.foreach((n, r) => assert(r._1 == r._2, s"$n ${r._1}/${r._2}"))
  }

  test(
    "totals: graph retrieval and semantic retrieval are separate scores over the same questions"
  ) {
    val scores = Phase9Benchmark.scores
    val graph = scores.map(_.category("graph").ok)
    val semantic = scores.map(_.category("semantic").ok)
    assert(graph.size == semantic.size && graph.size == entries.size)
    // the two columns are different data: some question has graph evidence and no semantic context,
    // and some has semantic context and no graph evidence
    val graphOnly =
      entries.count(e => e.json("graph").arr.nonEmpty && e.json("semantic").arr.isEmpty)
    val semanticOnly =
      entries.count(e => e.json("graph").arr.isEmpty && e.json("semantic").arr.nonEmpty)
    assert(graphOnly >= 5 && semanticOnly >= 2, (graphOnly, semanticOnly))
  }

  test("totals: two runs of the whole benchmark give the same scores, answers and audits") {
    // spot check of determinism over all answered questions, run again from scratch
    val again = entries.filter(_.kind == "ANSWERED").map(e =>
      e.id -> Phase9Pipeline.run(Phase9Benchmark.spec(e))
    )
    again.foreach { (id, o2) =>
      val o1 = Phase9Benchmark.outcomes(id).toOption.get
      (o1.result, o2.result) match
        case (a: PipelineResult.Answered, b: PipelineResult.Answered) =>
          assert(a.answer == b.answer, id)
          assert(a.build.bundle == b.build.bundle, id)
          assert(a.audit.copy(totalLatencyMs = 0) == b.audit.copy(totalLatencyMs = 0), id)
        case other => fail(s"$id: $other")
    }
  }

  // ------------------------------------------------------------------ non-vacuity of the scorer

  test(
    "CONTROL benchmark part 2: an expectation that is wrong in any one category is scored as a failure"
  ) {
    val d01 = entries.find(_.id == "D01").get
    val o = Phase9Benchmark.outcomes("D01").toOption.get
    def mutate(f: ujson.Value => Unit): scholarchain.tests.support.BenchEntry =
      val j = ujson.read(ujson.write(d01.json))
      f(j)
      d01.copy(json = j)
    val good = Phase9Benchmark.scoreOf(d01, o)
    assert(good.ok, good.categories.filterNot(_.ok))
    // graph: one expected edge missing
    val g = Phase9Benchmark.scoreOf(mutate(j => j("graph") = j("graph").arr.drop(1)), o)
    assert(!g.category("graph").ok && g.category("semantic").ok)
    // semantic: a context item expected that was never retrieved
    val s = Phase9Benchmark.scoreOf(
      mutate(j => j("semantic") = ujson.Arr(ujson.Obj("documentType" -> "topic", "entity" -> "*"))),
      o
    )
    assert(!s.category("semantic").ok && s.category("graph").ok)
    // verification: a claim expected to be CONFLICTING
    val v = Phase9Benchmark.scoreOf(
      mutate { j =>
        val ex = j("expect").obj
        ex("claims") = ujson.Arr(
          ujson.Obj("status" -> "CONFLICTING", "codes" -> ujson.Arr()),
          ujson.Obj("status" -> "VERIFIED", "codes" -> ujson.Arr())
        )
      },
      o
    )
    assert(!v.category("verification").ok)
    // abstention: an answer expected to be an abstention
    val a = Phase9Benchmark.scoreOf(
      mutate(j => j("expect") = ujson.Obj("kind" -> "ABSTAINED", "reason" -> "NO_EVIDENCE")),
      o
    )
    assert(!a.category("abstention").ok)
    // planning: wrong operations
    val p = Phase9Benchmark.scoreOf(d01.copy(expectedOps = Vector("SHORTEST_PATH")), o)
    assert(!p.category("planning").ok)
    // resolution: a wrong researcher
    val r = Phase9Benchmark.scoreOf(
      d01.copy(readiness = Vector(("DIRECT_COAUTHORS", "READY", Vector("alice")))),
      o
    )
    assert(!r.category("resolution").ok)
    // audit: the audit of another query (renee's) read against carla's expectations
    val other = Phase9Benchmark.outcomes("D02").toOption.get
    val aud = Phase9Benchmark.auditProblems(d01, other)
    assert(aud.exists(_.startsWith("researcherIds")), aud)
    assert(Phase9Benchmark.auditProblems(d01, o).isEmpty)
  }

  test(
    "CONTROL benchmark part 2: the descriptor of an item is not its ID (two runs, same descriptors)"
  ) {
    val b1 = Phase9Benchmark.outcomes("D01").toOption.get.bundle.get
    val b2 = Phase9Benchmark.outcomes("I01").toOption.get.bundle.get
    assert(b1.bundleId != b2.bundleId)
    assert(Descriptors.sameSet(Vector("edge|a|b|2020-2021"), Vector("edge|a|b|2020-2021")))
    assert(!Descriptors.sameSet(Vector("edge|a|b|2020-2021"), Vector("edge|a|c|2020-2021")))
    assert(Descriptors.sameSet(
      Vector("rank|WEIGHTED_DEGREE|2022-2023|*"),
      Vector("rank|WEIGHTED_DEGREE|2022-2023|100")
    ))
  }

  // ------------------------------------------------------------------ decided rule Q-R2

  test(
    "Q-R2 decided: a served window with no metrics row (P = 0) is answered, citing the P = 0 item with its run and window"
  ) {
    // Q-R2 (decisions D-03 item 4): 'no publications in the window' is the ZERO_PUBLICATIONS item.
    // It has no metricVersion; it carries the graph run ID and the window instead. The fixture has
    // no linked researcher missing from a served window in a question of the benchmark, so the port
    // drops one researcher's window-1 row, the exact shape the read port documents for P = 0.
    val e = entries.find(_.id == "E01").get
    val gus = Descriptors.person("gus")
    val w1 = scholarchain.core.model.YearWindow(2020, 2021)
    val question = "What is the largest team Gus Gale has worked in between 2020 and 2021?"
    val plan = ujson.write(
      Phase9Support.reply(
        Seq("MAXIMUM_TEAM_SIZE"),
        names = Seq("Gus Gale"),
        windows = Seq((2020, 2021))
      )
    )
    val zeroClaim = ujson.read(
      """{"type":"METRIC","cite":["m|zero-publications|gus|2020-2021"],"metric":"PUBLICATION_COUNT","value":"0","window":"2020-2021","who":["gus"]}"""
    )
    val base = Phase9Benchmark.spec(e).copy(
      question = question,
      plannerReply = plan,
      claims = view => Vector(ClaimScript.claim(zeroClaim, view.get))
    )
    val o = Phase9Pipeline.run(
      base.copy(
        queryId = "q-t3-qr2",
        portWrap = inner =>
          new DelegatingPort(inner):
            override def researcher(q: ResearcherLookup) =
              super.researcher(q).map(_.map(v =>
                if v.researcherId == gus then v.copy(metrics = v.metrics.filterNot(_.window == w1))
                else v
              ))
      )
    )
    val a = o.result match
      case a: PipelineResult.Answered => a
      case other => fail(s"expected an answer, got $other")
    // the P = 0 item: kind, researcher, window, run, statement; no metric version
    val zeros = a.build.bundle.graphEvidence.filter(
      _.attributes.get("evidenceKind").contains("ZERO_PUBLICATIONS")
    )
    assert(zeros.size == 1, zeros.map(Descriptors.ofItem))
    val z = zeros.head
    assert(Descriptors.ofItem(z) == s"m|zero-publications|$gus|2020-2021")
    assert(z.attributes.get("researcherId").contains(gus))
    assert(z.attributes.get("window").contains("2020-2021"))
    assert(z.attributes.get("graphRunId").contains(Phase9Graph.runId))
    assert(z.provenance.runId == Phase9Graph.runId)
    assert(z.attributes.get("publicationCount").contains("0"))
    assert(!z.attributes.contains("metricVersion"))
    // the only metric item of the bundle is this one: the dropped row is not made up
    assert(
      a.build.bundle.graphEvidence.filter(_.evidenceType.wire == "METRIC") == zeros,
      a.build.bundle.graphEvidence.map(Descriptors.ofItem)
    )
    // the claim is VERIFIED and cites exactly that item
    val verdict = a.verification.get.verdicts.head
    assert(verdict.status == VerificationStatus.Verified, verdict.findings.toString)
    assert(verdict.claim.evidenceIds == Vector(z.evidenceId))
    assert(a.answer.claims.exists(c =>
      c.verificationStatus == VerificationStatus.Verified && c.evidenceIds == Vector(z.evidenceId)
    ))
    // the displayed line is the template over the verified slots: the stored name of the
    // researcher (the bundle holds the identity item) with the ID, the P = 0 item cited
    assert(a.build.bundle.graphEvidence.exists(_.subjectIds.contains(gus)))
    assert(
      a.answer.summary.contains(
        s"${Phase9Graph.displayName("gus")} ($gus): publication count (P) is 0 in window 2020-2021. [evidence: ${z.evidenceId}]"
      ),
      a.answer.summary
    )
    // the audit lists the item and no metric version for it
    assert(a.audit.evidenceIds.contains(z.evidenceId))
    assert(a.audit.graphRunId.contains(Phase9Graph.runId))
    assert(Phase9Benchmark.groundednessProblems(a).isEmpty)
  }
end BenchmarkPart2Spec
