package scholarchain.er

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.model.{MatchOutcome, SourceType}
import scholarchain.er.ErFixtures.*
import scholarchain.er.model.{EntityKind, ErDecision, MatchPath}
import scholarchain.er.policy.{MatchPolicy, ResolutionResult, Resolver}

/** Runs the policies over the frozen Phase 4 sample (251 MatchCandidates from the synthetic
  * samples). These are observed outcomes, NOT gold results: no labels are involved. The outcome
  * tables are pinned (review minor 11), so any behavior change to either policy fails here.
  */
class Phase4SampleSpec extends AnyFunSuite:
  private lazy val (c, candidates) = sample
  private lazy val (groups, bad) = Resolver.consolidate(candidates)
  private def run(p: MatchPolicy): ResolutionResult = resolver(c, p = p).resolveAll(groups)
  private lazy val result = run(policy)
  private lazy val resultV1 = run(policyV1)

  private def table(ds: Vector[ErDecision]): Map[String, Int] =
    ds.groupMapReduce(d =>
      s"${d.entityKind.wire}/${d.matchPath.wire}/${d.decision.decision.wire}"
    )(_ => 1)(_ + _)

  private def stats(name: String, ds: Vector[ErDecision]): String =
    def rate(k: Option[EntityKind]) =
      val xs = ds.filter(d => k.forall(_ == d.entityKind))
      xs.count(_.decision.decision == MatchOutcome.Unresolved).toDouble / xs.size
    f"ER-SAMPLE-STATS $name pairs=${ds.size} " +
      table(ds).toVector.sorted.map((k, n) => s"$k=$n").mkString(" ") +
      f" unresolvedRate.researcher=${rate(Some(EntityKind.Researcher))}%.4f" +
      f" unresolvedRate.work=${rate(Some(EntityKind.Work))}%.4f unresolvedRate.all=${rate(None)}%.4f"

  test("251 candidates consolidate into 133 pairs and every pair is decided without error") {
    assert(candidates.size == 251 && bad.isEmpty)
    assert(groups.size == 133)
    Vector(result, resultV1).foreach { r =>
      assert(r.errors.isEmpty && r.decisions.size == 133)
      assert(r.decisions.flatMap(_.candidateIds).toSet.size == 251)
    }
  }

  test("minor 11: the frozen er-policy-v1 outcome table is pinned (dispatch #1 report)") {
    println(stats("er-policy-v1", resultV1.decisions))
    assert(table(resultV1.decisions) == Map(
      "RESEARCHER/EXACT_ID/ACCEPTED" -> 48,
      "RESEARCHER/EXACT_ID/REJECTED" -> 2,
      "RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC/ACCEPTED" -> 21,
      "RESEARCHER/PROBABILISTIC/ACCEPTED" -> 2,
      "RESEARCHER/PROBABILISTIC/UNRESOLVED" -> 47,
      "WORK/EXACT_ID/ACCEPTED" -> 13
    ))
  }

  test("minor 11: the er-policy-v2 outcome table is pinned (observed, not tuned)") {
    println(stats("er-policy-v2", result.decisions))
    assert(table(result.decisions) == Map(
      "RESEARCHER/EXACT_ID/ACCEPTED" -> 21,
      "RESEARCHER/EXACT_ID/REJECTED" -> 1,
      "RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC/ACCEPTED" -> 29,
      "RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC/UNRESOLVED" -> 4,
      "RESEARCHER/PROBABILISTIC/ACCEPTED" -> 4,
      "RESEARCHER/PROBABILISTIC/REJECTED" -> 1,
      "RESEARCHER/PROBABILISTIC/UNRESOLVED" -> 60,
      "WORK/EXACT_ID/ACCEPTED" -> 13
    ))
  }

  test("review A5: er-policy-v1 is frozen in outcomes only; its runs write the current envelope") {
    assert(resultV1.decisions.forall(d => d.schemaVersion == ErVersions.DecisionEnvelope))
    assert(resultV1.decisions.forall(_.relation.isEmpty))
    assert(resultV1.decisions.forall(_.decision.policyVersion == "er-policy-v1"))
  }

  test("review A4: the run reports the post-pass violation and downgrade counts") {
    println(
      s"ER-SAMPLE-POSTPASS er-policy-v2 violations=${result.componentViolations} " +
        s"downgradedEdges=${result.componentDowngradedEdges}"
    )
    assert(resultV1.componentViolations == 0 && resultV1.componentDowngradedEdges == 0)
    assert(result.componentDowngradedEdges ==
      result.decisions.count(_.decision.reasonCodes.contains("component-conflict")))
  }

  test("the DBLP Pell Ruskin homonyms (0001, 0002) are never accepted as one person") {
    val names = c.mentions.view.mapValues(_.mention.sourceAuthorId).toMap
    val homonymPairs = result.decisions.filter(d =>
      Set(names.get(d.pair.leftId).flatten, names.get(d.pair.rightId).flatten) ==
        Set(Some("Pell Ruskin 0001"), Some("Pell Ruskin 0002"))
    )
    assert(homonymPairs.nonEmpty)
    assert(homonymPairs.forall(_.decision.decision != MatchOutcome.Accepted))
  }

  test("CONFLICT and UNRESOLVED outcomes never carry a target (no silent merge)") {
    result.decisions.filter(d =>
      d.decision.decision == MatchOutcome.Conflict || d.decision.decision == MatchOutcome.Unresolved
    ).foreach(d => assert(d.decision.targetId.isEmpty))
  }

  test("every decision traces to its source records, snapshot, Phase 4 run, and policy") {
    result.decisions.foreach { d =>
      Vector(d.left, d.right).foreach { m =>
        assert(m.sourceDataset != SourceType.Scholarchain && m.sourceRecordId.nonEmpty)
        assert(
          m.snapshot == "synthetic-sample" && m.runId == "run:v1:aa2577283d060cc4d4153d33bb0d652c"
        )
      }
      assert(d.decision.provenance.policyVersion.contains("er-policy-v2"))
      assert(d.decision.provenance.snapshot == "synthetic-sample")
      assert(d.schemaVersion == "er-decision-v2")
    }
  }

  test("the Crossref-only work (DOI .0099) is not accepted as the same work as anything") {
    val id = "doi:10.99999/scholarchain-synthetic.0099"
    assert(!result.decisions.exists(d =>
      d.entityKind == EntityKind.Work && d.decision.decision == MatchOutcome.Accepted &&
        (d.pair.leftId == id || d.pair.rightId == id)
    ))
  }

  test("F4 on the sample: no ACCEPTED component spans a pair the pipeline REJECTED by rule") {
    val acc = result.decisions.filter(_.decision.decision == MatchOutcome.Accepted)
    val parent = scala.collection.mutable.Map.empty[String, String]
    def find(x: String): String =
      val p = parent.getOrElse(x, x)
      if p == x then x else find(p)
    acc.foreach(d => parent(find(d.pair.leftId)) = find(d.pair.rightId))
    result.decisions.filter(d =>
      d.decision.decision == MatchOutcome.Rejected &&
        (d.matchPath == MatchPath.ExactId || d.matchPath == MatchPath.DeterministicBibliographic)
    ).foreach(d => assert(find(d.pair.leftId) != find(d.pair.rightId), d.pairId))
  }

  test("a second run over the same inputs gives identical decisions") {
    assert(run(policy) == result)
  }
