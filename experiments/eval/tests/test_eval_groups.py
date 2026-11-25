"""Fixture tests for the Phase 16 evaluation scripts, added in DRAFT v1.1 (review P16-R1, finding m1 and the M2 repair).

Covers: the group 6 verdict/severity parser (including the two raw cases that broke v1), the group 1 CONFLICT and WORK
cases, crosscheck_phase5, the leakage-scan scope, the group 2 integrity/duplicate/orphan/support/audit functions on a tiny
synthetic table, the group 4 spike tallies and Cohen's kappa, the group 5 and group 7 pure parsers, the gold-overlap probe,
path helpers, and the results hasher.

  python -m unittest discover -s experiments/eval/tests -v
Stdlib plus pandas (group 2 tests are skipped when pandas is absent). No AWS, no model call, no real data except two
FROZEN raw review reports (experiments/eval/raw/g6_factory/agent-runs/...), which are the cases the M2 repair is about.
"""
import json
import random
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
SCRIPTS = HERE.parent / "scripts"
RAW = HERE.parent / "raw"
sys.path.insert(0, str(SCRIPTS))

import eval_g1_er as g1  # noqa: E402
import eval_g2_graph as g2  # noqa: E402
import eval_g4_answers as g4  # noqa: E402
import eval_g5_perf as g5  # noqa: E402
import eval_g6_factory as g6  # noqa: E402
import eval_g7_repro as g7  # noqa: E402
import evallib  # noqa: E402
import freeze  # noqa: E402
import hash_results  # noqa: E402

try:
    import pandas as pd
except ImportError:  # pragma: no cover
    pd = None


def raw_lines(rel_path: str, first: int, last: int) -> str:
    """Lines first..last (1-based, inclusive) of a frozen raw file."""
    lines = (RAW / rel_path).read_text(encoding="utf-8").splitlines()
    return "\n".join(lines[first - 1:last])


# ---------------------------------------------------------------- group 6
class FactoryParser(unittest.TestCase):
    def test_raw_case_finding_id_is_not_a_count_and_multipart_is_ambiguous(self):
        # phase-05/review-report-02.md:13-17 : "...and nit 14 are closed" and Part A REQUEST_CHANGES / Part B APPROVE
        text = raw_lines("g6_factory/agent-runs/phase-05/review-report-02.md", 13, 17)
        self.assertIn("nit 14", text)
        self.assertIn("Part B verdict: APPROVE", text)
        self.assertEqual(g6.line_pairs(text.splitlines()[1]), [])  # 'nit 14' is an identifier, not a count
        r = g6.parse_review(text)
        self.assertIsNotNone(r["reason"])  # two distinct verdict tokens: multi-part
        self.assertIn("multi-part", r["reason"])
        self.assertIsNone(r["severity"])  # never nit=14
        self.assertIsNotNone(r["severity_reason"])

    def test_raw_case_whole_file_phase05_is_ambiguous_not_plain_request_changes(self):
        r = g6.parse_review((RAW / "g6_factory/agent-runs/phase-05/review-report-02.md").read_text(encoding="utf-8"))
        self.assertIn("multi-part", r["reason"])
        self.assertIsNone(r["severity"])

    def test_raw_case_spelled_out_counts_and_nit_reference(self):
        # phase-02/review-report.md:10-11 : "Four minor findings and four nits ... (and nit 8)"
        l10 = raw_lines("g6_factory/agent-runs/phase-02/review-report.md", 10, 10)
        l11 = raw_lines("g6_factory/agent-runs/phase-02/review-report.md", 11, 11)
        pairs = dict(g6.line_pairs(l10))
        self.assertEqual((pairs.get("minor"), pairs.get("nit")), (4, 4))
        self.assertEqual(g6.line_pairs(l11), [])  # "(and nit 8)" is a finding ID
        r = g6.parse_review((RAW / "g6_factory/agent-runs/phase-02/review-report.md").read_text(encoding="utf-8"))
        self.assertEqual(r["verdict"], "APPROVE")
        # "no critical or major findings" states no number, so critical and major are simply absent (0 in the totals)
        self.assertEqual(r["severity"], {"minor": 4, "nit": 4})
        self.assertIsNone(r["reason"])

    def test_noisy_lines_are_not_counts(self):
        for ln in ["Findings 1-8, 11, 12, 13 and nit 14 are closed.",
                   "fix findings 1-3 (and nit 8) before acceptance",
                   "n3(b) is correct, with one nit.",  # a single label in running prose is a partial statement
                   "see minor 3 in repair-01 and major 2 in repair-02 for details",
                   "MAJ-1, MIN-1, NIT-3 are resolved"]:
            self.assertEqual(g6.line_pairs(ln), [], ln)

    def test_count_shaped_contexts(self):
        self.assertEqual(dict(g6.line_pairs("Verdict: APPROVE. 0 critical, 0 major, 4 minor, 1 nit.")), {"critical": 0, "major": 0, "minor": 4, "nit": 1})
        self.assertEqual(dict(g6.line_pairs("Critical 0, major 2, minor 14 (new), nit 6 (new).")), {"critical": 0, "major": 2, "minor": 14, "nit": 6})
        self.assertEqual(dict(g6.line_pairs("minor: 3, nit: 2")), {"minor": 3, "nit": 2})
        self.assertEqual(dict(g6.line_pairs("Two minor gaps and four nits remain")), {"minor": 2, "nit": 4})
        self.assertEqual(dict(g6.line_pairs("Four new minors and three nits are listed")), {"minor": 4, "nit": 3})
        self.assertEqual(dict(g6.line_pairs("Twenty minor and one nit")), {"minor": 20, "nit": 1})

    def test_verdict_section_spans_lines_up_to_the_next_heading(self):
        txt = ("# Report\n\n## Verdict\n\nAPPROVE.\n\nNothing else here.\n\nCounts: 0 critical, 2 major, 3 minor, 4 nit.\n\n"
               "## Findings\n\nREQUEST_CHANGES is mentioned here but is outside the section. Also 9 minor, 9 nit.\n")
        r = g6.parse_review(txt)
        self.assertEqual(r["verdict"], "APPROVE")
        self.assertIsNone(r["reason"])  # the REQUEST_CHANGES token sits after the next heading
        self.assertEqual(r["severity"], {"critical": 0, "major": 2, "minor": 3, "nit": 4})  # counts four lines below the verdict heading, not the ones after the next heading
        # a later verdict token INSIDE the section makes it multi-part
        r2 = g6.parse_review("## Verdict\n\nAPPROVE for part A.\n\nREQUEST_CHANGES for part B.\n\n## Next\n")
        self.assertIn("multi-part", r2["reason"])

    def test_conflicting_counts_are_withheld(self):
        r = g6.parse_review("Verdict: APPROVE. Remaining: 3 minor findings and 4 nits. Two minors are fail-closed and 1 nit is cosmetic.")
        self.assertIsNone(r["severity"])
        self.assertIn("conflicting", r["severity_reason"])

    def test_repeated_identical_count_is_not_double_counted(self):
        r = g6.parse_review("Verdict: APPROVE. 2 minor findings and 3 nits.\nSummary: 2 minor and 3 nit.")
        self.assertEqual(r["severity"], {"minor": 2, "nit": 3})

    def test_verdict_without_token_and_without_verdict_line(self):
        self.assertIn("no APPROVE", g6.parse_review("Verdict: pending.")["reason"])
        self.assertEqual(g6.parse_review("nothing here")["reason"], "no line mentions a verdict")

    def test_existing_fixtures_still_parse(self):
        r = g6.parse_review("**Verdict: REQUEST_CHANGES.** Critical 0, major 2, minor 14, nit 6.")
        self.assertEqual((r["verdict"], r["severity"]), ("REQUEST_CHANGES", {"critical": 0, "major": 2, "minor": 14, "nit": 6}))


# ---------------------------------------------------------------- group 1
class ErConflictAndWork(unittest.TestCase):
    def test_conflict_is_an_abstention_not_a_decision(self):
        m = evallib.er_metrics([("MATCH", "ACCEPTED"), ("MATCH", "CONFLICT"), ("NON_MATCH", "CONFLICT"), ("NON_MATCH", "REJECTED")])
        self.assertEqual((m["tp"], m["fp"], m["tn"], m["fn"]), (1, 0, 1, 0))
        self.assertEqual((m["conflict_match"], m["conflict_non_match"]), (1, 1))
        self.assertAlmostEqual(m["precision"], 1.0)
        self.assertAlmostEqual(m["recall"], 0.5)  # the conflicted MATCH counts as missed
        self.assertAlmostEqual(m["coverage"], 0.5)
        self.assertAlmostEqual(m["conflict_rate"], 0.5)
        self.assertAlmostEqual(m["unresolved_rate"], 0.0)

    def test_work_kind_join_confusion_and_errors(self):
        gold = {"erp:w1": dict(label="MATCH", entityKind="WORK"), "erp:w2": dict(label="NON_MATCH", entityKind="WORK"),
                "erp:w3": dict(label="MATCH", entityKind="WORK"), "erp:w4": dict(label="MATCH", entityKind="WORK")}
        base = dict(kind="WORK", path="EXACT_ID", score=None, reasons=[], left="dblp:a", right="doi:b", left_src="dblp:a", right_src="crossref:b")
        dec = {"erp:w1": dict(base, outcome="ACCEPTED"), "erp:w2": dict(base, outcome="ACCEPTED"), "erp:w3": dict(base, outcome="CONFLICT")}
        rows, probes = g1.join(gold, dec, {"erp:w1": dict(partition="holdout", origin="hadoop-candidate")})
        self.assertEqual([p["id"] for p in probes], ["erp:w4"])  # never produced by blocking: a probe, not a decision
        self.assertEqual(len(rows), 3)
        cm = g1.confusion(rows)
        self.assertEqual(cm["MATCH"], {"ACCEPTED": 1, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": 1})
        self.assertEqual(cm["NON_MATCH"]["ACCEPTED"], 1)
        e = g1.error_lists(rows)
        self.assertEqual(e["false_positives_total"], 1)
        self.assertEqual(e["false_positives"][0]["pairId"], "erp:w2")
        self.assertEqual(e["missed_matches_abstained_total"], 1)  # the CONFLICT MATCH
        self.assertEqual(e["false_negatives_total"], 0)
        m = g1.metrics_for(rows)
        self.assertEqual(m["conflict_match"], 1)
        self.assertAlmostEqual(m["precision"], 0.5)
        self.assertAlmostEqual(m["recall"], 0.5)  # 1 TP over 2 gold MATCH pairs decided-or-abstained


class Crosscheck(unittest.TestCase):
    ROWS = [dict(partition="holdout", kind="RESEARCHER", origin="hadoop-candidate", gold=g, outcome=o, path="PROBABILISTIC", score=s)
            for g, o, s in (("MATCH", "ACCEPTED", 0.95), ("NON_MATCH", "REJECTED", 0.1), ("MATCH", "UNRESOLVED", 0.5), ("AMBIGUOUS", "UNRESOLVED", 0.4))]

    def report(self, tp=1, policy="er-policy-v2"):
        return {"policyVersion": policy, "partitions": [{"partition": "holdout", "kinds": [{
            "entityKind": "RESEARCHER",
            "overall": dict(labeled=4, ambiguous=1, tp=tp, fp=0, tn=1, fn=0, unresolvedMatch=1, unresolvedNonMatch=0),
            "acceptSweep": [dict(acceptThreshold=0.9, precision=1.0, recall=0.5)]}]}]}

    def write(self, rep):
        d = tempfile.mkdtemp()
        p = Path(d) / "eval-report.json"
        p.write_text(json.dumps(rep), encoding="utf-8")
        return p

    def test_match_when_counts_and_sweep_agree(self):
        r = g1.crosscheck_phase5(self.ROWS, self.write(self.report()))["RESEARCHER"]
        self.assertTrue(r["match"])
        self.assertTrue(r["sweep_matches_recorded_precision_recall"])

    def test_mismatch_is_a_failure_when_applicable(self):
        r = g1.crosscheck_phase5(self.ROWS, self.write(self.report(tp=2)))["RESEARCHER"]
        self.assertFalse(r["match"])
        self.assertEqual(r["mine"]["tp"], 1)
        self.assertEqual(r["recorded"]["tp"], 2)

    def test_mismatch_with_other_policy_is_not_applicable(self):
        p = self.write(self.report(tp=2, policy="er-policy-v2"))
        app = g1.crosscheck_applicable(p, "er-policy-v3")
        self.assertFalse(app["applicable"])
        self.assertIn("NOT APPLICABLE", app["status"])
        r = g1.crosscheck_phase5(self.ROWS, p, applicable=app["applicable"])["RESEARCHER"]
        self.assertIsNone(r["match"])  # not a failure, not a pass
        self.assertFalse(r["informational_match"])
        self.assertTrue(g1.crosscheck_applicable(p, "er-policy-v2")["applicable"])


class LeakageScope(unittest.TestCase):
    def test_scan_covers_exactly_the_documented_suffixes(self):
        with tempfile.TemporaryDirectory() as d:
            src = Path(d) / "src"
            src.mkdir()
            (src / "a.conf").write_text("see erp:v1:needle1\n", encoding="utf-8")
            (src / "b.md").write_text("mnt:v1:needle2\n", encoding="utf-8")
            (src / "c.yaml").write_text("erp:v1:needle1\n", encoding="utf-8")  # not scanned
            pol = Path(d) / "p.json"
            pol.write_text('{"policyVersion": "x"}', encoding="utf-8")
            gold = {"q": dict(queueItemId="erp:v1:needle1", leftId="mnt:v1:needle2", rightId="mnt:v1:zzz", notes=None)}
            lk = g1.leakage_check(gold, src, pol)
        self.assertEqual(lk["files_scanned"], 2)  # .conf and .md, not .yaml
        self.assertEqual({h["file"].split("/")[-1] for h in lk["hits"]}, {"a.conf", "b.md"})
        for suffix in g1.LEAK_SUFFIXES:
            self.assertIn(suffix, lk["scope"])  # the text names every suffix the filter reads


class GoldOverlapProbeV2(unittest.TestCase):
    def test_all_shapes_and_mention_work_split(self):
        with tempfile.TemporaryDirectory() as d:
            gf = Path(d) / "g.jsonl"
            gf.write_text("\n".join(json.dumps(x) for x in [
                dict(queueItemId="erp:1", entityKind="RESEARCHER", leftId="mnt:v1:a", rightId="mnt:v1:b"),
                dict(queueItemId="erp:2", entityKind="WORK", leftId="dblp:k1", rightId="doi:10.1/x"),
                dict(queueItemId="erp:3", entityKind="WORK", leftId="openalex:W1", rightId="s2:abc")]) + "\n", encoding="utf-8")
            df = Path(d) / "decisions.jsonl"
            df.write_text("\n".join(json.dumps(x) for x in [
                dict(pairId="erp:zzz", pair=dict(leftId="mnt:v1:a", rightId="mnt:v1:q")),
                dict(pairId="erp:yyy", pair=dict(leftId="doi:10.1/x", rightId="crossref:c")),
                dict(pairId="erp:2", pair=dict(leftId="dblp:k1", rightId="doi:10.1/x"))]) + "\n", encoding="utf-8")
            pr = freeze.gold_overlap_probe_v2(df, [gf])
        self.assertEqual(pr["gold_pairs"], 3)
        self.assertEqual(pr["gold_pairIds_found_in_decisions"], 1)
        self.assertEqual((pr["mention_ids"]["distinct"], pr["mention_ids"]["found_as_pair_endpoints"]), (2, 1))
        self.assertEqual((pr["work_ids"]["distinct"], pr["work_ids"]["found_as_pair_endpoints"]), (4, 2))
        self.assertEqual(pr["work_ids"]["by_shape"]["doi"], {"distinct": 1, "found": 1})
        self.assertEqual(pr["work_ids"]["by_shape"]["s2"], {"distinct": 1, "found": 0})
        self.assertEqual(pr["all_ids"], {"distinct": 6, "found_as_pair_endpoints": 3})
        self.assertNotIn(":\\", pr["decisions_file"])  # a repository-relative path or a bare name, never a drive path
        self.assertEqual(freeze.id_shape("openalex:W1"), "openalex")
        self.assertEqual(freeze.id_shape("nocolon"), "other")


# ---------------------------------------------------------------- group 2
@unittest.skipIf(pd is None, "pandas not installed")
class GraphFixture(unittest.TestCase):
    """A 3-researcher, 3-work, 3-edge synthetic graph with deliberate defects (hand-computed expectations)."""

    def tables(self):
        w = lambda a, b: dict(startYear=a, endYear=b)
        return dict(
            researchers=pd.DataFrame(dict(researcherId=["R1", "R2", "R3"], displayName=["A", "B", "C"])),
            works=pd.DataFrame(dict(canonicalWorkId=["W1", "W2", "W3"], year=[2011, 2012, 2020], title=["t1", "t2", "t3"])),
            source_works=pd.DataFrame(dict(workId=["S1", "S2", "S3", "S9"], canonicalWorkId=["W1", "W2", "W3", "Wx"],
                                           source=["dblp", "dblp", "openalex", "dblp"], sourceRecordId=["k1", "k2", "o3", "k9"])),
            author_mentions=pd.DataFrame(dict(mentionId=["M1", "M2", "M3", "M4"])),
            authorship=pd.DataFrame(dict(workId=["S1", "S1", "S2", "S2", "S3", "S3"], researcherId=["R1", "R2", "R1", "R2", "R1", "R2"],
                                         mentionId=["M1", "M2", "M3", "M4", "M1", "M2"])),
            authored=pd.DataFrame(dict(fromId=["R1", "R2", "Rx"], toId=["W1", "W1", "W2"], edgeId=["A1", "A2", "A3"])),
            resolves_to=pd.DataFrame(dict(fromId=["M1", "M2", "M3", "M4"], toId=["R1", "R2", "R1", "R2"])),
            coauthor=pd.DataFrame(dict(edgeId=["E1", "E2", "E3"], researcherA=["R1", "R1", "R1"], researcherB=["R2", "R2", "R3"],
                                       windowKey=["w1", "w2", "w1"], jointPublicationCount=[2, 1, 3],
                                       window=[w(2010, 2014), w(2015, 2019), w(2010, 2014)],
                                       provenance=[dict(runId="run:fx", policyVersion="p1")] * 3)),
            support=pd.DataFrame(dict(edgeId=["E1", "E1", "E2", "E3", "Ex"], workId=["W1", "W2", "W3", "W1", "W1"])))

    def test_integrity(self):
        res = g2.integrity(self.tables())
        self.assertEqual(res["coauthor.researcherA -> researchers"], dict(rows=3, violations=0, violation_rate=0.0))
        self.assertEqual(res["coauthor_support.edgeId -> coauthor.edgeId"]["violations"], 1)
        self.assertEqual(res["coauthor_support.edgeId -> coauthor.edgeId"]["rows"], 5)
        self.assertEqual(res["source_works.canonicalWorkId -> works"]["violations"], 1)  # Wx
        self.assertEqual(res["authored.fromId -> researchers"]["violations"], 1)  # Rx
        self.assertEqual(res["authorship_records.workId -> source_works.workId"]["violations"], 0)
        self.assertAlmostEqual(res["authored.fromId -> researchers"]["violation_rate"], 1 / 3)

    def test_duplicates_union_is_not_double_counted(self):
        t = self.tables()
        t["coauthor"] = pd.DataFrame(dict(edgeId=["E1", "E1", "E2", "E4", "E5"], researcherA=["R1", "R1", "R1", "R2", "R1"],
                                          researcherB=["R2", "R2", "R2", "R1", "R1"], windowKey=["w1", "w1", "w2", "w3", "w4"]))
        t["support"] = pd.DataFrame(dict(edgeId=["E1", "E1"], workId=["W1", "W1"]))
        t["authored"] = pd.DataFrame(dict(fromId=["R1", "R1"], toId=["W1", "W1"], edgeId=["A1", "A2"]))
        t["resolves_to"] = pd.DataFrame(dict(fromId=["M1", "M1"], toId=["R1", "R1"]))
        t["researchers"] = pd.DataFrame(dict(researcherId=["R1", "R1"]))
        d = g2.duplicates(t)
        self.assertEqual(d["coauthor rows"], 5)
        self.assertEqual(d["coauthor rows violating canonical order (researcherA >= researcherB)"], 2)  # (R2,R1) and the self-loop
        self.assertEqual(d["coauthor self-loops (A == B)"], 1)
        self.assertEqual(d["coauthor duplicate edgeId rows"], 1)
        self.assertEqual(d["coauthor duplicate (researcherA, researcherB, windowKey) rows"], 1)
        # the same second E1 row is flagged by both criteria: it is ONE row (the v1 sum reported 2 of 5)
        self.assertEqual(d["coauthor rows duplicated on edgeId or on (researcherA, researcherB, windowKey), each row once"], 1)
        self.assertAlmostEqual(d["duplicate_rate_edge_rows"], 0.2)
        self.assertEqual(d["coauthor_support duplicate (edgeId, workId) rows"], 1)
        self.assertEqual(d["authored duplicate (fromId, toId) rows"], 1)
        self.assertEqual(d["resolves_to duplicate fromId rows"], 1)
        self.assertEqual(d["researchers duplicate researcherId"], 1)

    def test_orphans(self):
        o = g2.orphans(self.tables())
        self.assertEqual(o["researchers without any authorship record"], 1)  # R3
        self.assertEqual(o["researchers without any resolves_to edge"], 1)
        self.assertEqual(o["researchers without any AUTHORED edge"], 1)
        self.assertEqual(o["researchers in no coauthor edge (any window)"], 0)
        self.assertEqual(o["works without any AUTHORED edge"], 1)  # W3
        self.assertEqual(o["author mentions without a resolves_to edge"], 0)
        self.assertEqual(o["coauthor edge rows without any support row"], 0)
        self.assertEqual(o["coauthor_support rows whose edge is missing"], 1)  # Ex
        self.assertAlmostEqual(o["rates"]["researchers without authorship"], 1 / 3)

    def test_support(self):
        s = g2.support_rate(self.tables())
        self.assertEqual(s["edge_rows"], 3)
        self.assertEqual(s["edges_with_ge1_verified_support"], 1)  # E1 only: E2's work is outside its window, E3's author R3 has no authorship
        self.assertAlmostEqual(s["support_rate"], 1 / 3)
        self.assertEqual(s["edges_all_support_rows_verified"], 1)
        self.assertEqual(s["edges_jointPublicationCount_equals_support_rows"], 2)  # E3 says 3, has 1 support row
        self.assertEqual(s["support_rows"], 5)
        self.assertEqual(s["support_rows_verified"], 2)
        self.assertEqual({x["edgeId"] for x in s["unverified_support_row_examples"]}, {"E2", "E3"})

    def test_audit_sampler_is_deterministic_and_traces(self):
        t = self.tables()
        with mock.patch.object(g2, "SAMPLE", 3):
            a = g2.provenance_audit(t, "run:fx")
            b = g2.provenance_audit(t, "run:fx")
            other = g2.provenance_audit(t, "run:other")
        self.assertEqual([e["edgeId"] for e in a["edges"]], [e["edgeId"] for e in b["edges"]])
        self.assertEqual([e["edgeId"] for e in a["edges"]], random.Random(g2.SEED).sample(sorted(["E1", "E2", "E3"]), 3))
        traced = {e["edgeId"]: e["traced"] for e in a["edges"]}
        self.assertEqual(traced, {"E1": True, "E2": True, "E3": False})  # E3: R3 has no mention on the supporting work
        self.assertEqual(a["traced"], 2)
        self.assertEqual(other["traced"], 0)  # a different run id fails every edge
        with mock.patch.object(g2, "SAMPLE", 2):
            self.assertEqual(len(g2.provenance_audit(t, "run:fx")["edges"]), 2)


# ---------------------------------------------------------------- group 4
class AnswersTallies(unittest.TestCase):
    SPIKE = {
        "calls": [dict(stage="PLAN", schemaValid=True, attempt=1), dict(stage="PLAN", schemaValid=False, attempt=2),
                  dict(stage="SYNTHESIZE", schemaValid=True, attempt=1)],
        "totals": {"byStage": {"PLAN": dict(calls=2, schemaValid=1, schemaValidRate=0.5), "SYNTHESIZE": dict(calls=1, schemaValid=1, schemaValidRate=1.0)}},
        "questions": [
            dict(id="Q1", state="ANSWERED", reasonCode=None, claims=[dict(status="VERIFIED", codes=[], claimType="METRIC"),
                                                                        dict(status="UNSUPPORTED", codes=["SEMANTIC_ONLY_SUPPORT"], claimType="TEXT")]),
            dict(id="Q2", state="ABSTAINED", reasonCode="NO_EVIDENCE", claims=[]),
            dict(id="Q3", state="ANSWERED", reasonCode=None, claims=[dict(status="VERIFIED", codes=[], claimType="METRIC")])],
        "verification": {"claimsByStatus": {"VERIFIED": 2, "UNSUPPORTED": 1}, "claimsByCode": {"SEMANTIC_ONLY_SUPPORT": 1}}}
    PART2 = {"Q1": {"expect": {"kind": "ANSWERED", "reason": None}}, "Q2": {"expect": {"kind": "ABSTAINED", "reason": "NO_EVIDENCE"}},
             "Q3": {"expect": {"kind": "ABSTAINED", "reason": "NO_EVIDENCE"}}}

    def test_tallies(self):
        t = g4.spike_tallies(self.SPIKE, self.PART2)
        self.assertEqual((t["stage"]["PLAN"]["calls"], t["stage"]["PLAN"]["schema_valid"], t["stage"]["PLAN"]["retries"]), (2, 1, 1))
        self.assertAlmostEqual(t["stage"]["PLAN"]["rate"], 0.5)
        self.assertTrue(t["stage"]["PLAN"]["matches_recorded"])
        cb = t["claim_block"]
        self.assertEqual((cb["total"], cb["by_status"], cb["by_code"]), (3, {"VERIFIED": 2, "UNSUPPORTED": 1}, {"SEMANTIC_ONLY_SUPPORT": 1}))
        self.assertAlmostEqual(cb["support_rate_verified_over_all"], 2 / 3)
        self.assertTrue(cb["matches_recorded"])
        self.assertEqual(cb["questions_with_claims"], 2)
        self.assertEqual(len(cb["unsupported_or_partial"]), 1)
        ab = t["abst_block"]
        self.assertEqual((ab["questions"], ab["answered"], ab["abstained"]), (3, 2, 1))
        self.assertAlmostEqual(ab["agreement_with_fixture_expectation"], 2 / 3)  # Q3 disagrees with the fixture expectation

    def test_mismatch_with_recorded_totals_is_reported(self):
        bad = json.loads(json.dumps(self.SPIKE))
        bad["verification"]["claimsByStatus"] = {"VERIFIED": 3}
        bad["totals"]["byStage"]["PLAN"]["schemaValid"] = 2
        t = g4.spike_tallies(bad, self.PART2)
        self.assertFalse(t["claim_block"]["matches_recorded"])
        self.assertFalse(t["stage"]["PLAN"]["matches_recorded"])

    def test_question_without_expectation_has_no_agreement(self):
        t = g4.spike_tallies(self.SPIKE, {})
        self.assertIsNone(t["abst_block"]["agreement_with_fixture_expectation"])


class RatingsKappa(unittest.TestCase):
    def test_cohens_kappa_hand_computed(self):
        self.assertAlmostEqual(g4.cohens_kappa([(1, 1), (1, 1), (0, 0), (0, 1)]), 0.5)  # po 0.75, pe 0.5*0.75 + 0.5*0.25 = 0.5
        self.assertAlmostEqual(g4.cohens_kappa([(1, 0), (0, 1)]), -1.0)  # systematic disagreement
        self.assertAlmostEqual(g4.cohens_kappa([(0, 0), (1, 1)]), 1.0)
        self.assertIsNone(g4.cohens_kappa([(1, 1), (1, 1)]))  # chance agreement 1: undefined, never a fake 1.0
        self.assertIsNone(g4.cohens_kappa([]))

    def rows(self, a, b):
        out = []
        for i, (x, y) in enumerate(zip(a, b), 1):
            for rater, v in (("a", x), ("b", y)):
                out.append(dict(question_id=f"Q{i}", rater=rater, groundedness=str(v), correctness="", completeness="", clarity="", abstention_appropriate=""))
        return out

    def test_two_raters_give_kappa(self):
        agg = g4.aggregate_ratings(self.rows([1, 1, 0, 0], [1, 1, 0, 1]))
        k = agg["inter_rater_agreement"]["groundedness"]["a|b"]
        self.assertEqual(k["items"], 4)
        self.assertAlmostEqual(k["kappa"], 0.5)
        self.assertIsNone(agg["inter_rater_agreement"]["correctness"]["a|b"]["kappa"])  # no items rated
        self.assertEqual(agg["questions_rated"], 4)

    def test_one_rater_is_not_computed(self):
        rows = [r for r in self.rows([1, 0], [1, 1]) if r["rater"] == "a"]
        self.assertIn("NOT COMPUTED", g4.aggregate_ratings(rows)["inter_rater_agreement"])

    def test_three_raters_all_pairs(self):
        rows = self.rows([1, 0, 1], [1, 0, 0])
        rows += [dict(question_id=f"Q{i}", rater="c", groundedness=str(v), correctness="", completeness="", clarity="", abstention_appropriate="") for i, v in enumerate([1, 0, 1], 1)]
        self.assertEqual(sorted(g4.aggregate_ratings(rows)["inter_rater_agreement"]["groundedness"]), ["a|b", "a|c", "b|c"])

    def test_files_are_counted_not_rows(self):
        with tempfile.TemporaryDirectory() as d:
            for name in ("r1.csv", "r2.csv"):
                (Path(d) / name).write_text("question_id,rater,groundedness\nQ1,a,1\nQ2,a,2\nQ3,a,1\n", encoding="utf-8")
            rows, files = g4.load_ratings(Path(d))
        self.assertEqual((len(files), len(rows)), (2, 6))
        self.assertEqual(g4.load_ratings(Path(d) / "missing"), ([], []))


# ---------------------------------------------------------------- groups 5 and 7
class PerfParsers(unittest.TestCase):
    def test_parse_hadoop(self):
        log = ["[info] noise", "[info] [", '[info]   {"job": "dblp-extract", "counters": {"INPUT_RECORDS": 5}},',
               '[info]   {"job": "blocking", "counters": {"BLOCKS_WRITTEN": 2}}', "[info] ]", "CLI-RESULT exit=0 argc=3 elapsedMs=1234"]
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "h.log"
            p.write_text("\n".join(log), encoding="utf-8")
            counters, ms, ex = g5.parse_hadoop(p)
        self.assertEqual(counters, {"dblp-extract": {"INPUT_RECORDS": 5}, "blocking": {"BLOCKS_WRITTEN": 2}})
        self.assertEqual((ms, ex), (1234, 0))

    def test_series_helpers(self):
        self.assertEqual(g5.distinct_path([(0, 2.0), (1, 2.0), (2, 3.0), (3, 4.0), (4, 2.0)]), [2, 3, 4, 2])
        self.assertEqual(g5.first_change([(0, 0), (1, 3), (2, 5)], lambda v: v > 0), (1, 3))
        self.assertEqual(g5.first_change([(0, 0)], lambda v: v > 0), (None, None))

    def test_timeline_failures_and_cost_line(self):
        lines = ["2026-11-21T07:54:36Z S6 EMR execution FAILED after 479 s", "2026-11-23T05:58:38Z EMR exec FAILED after 1679s",
                 "2026-11-23T21:27:37Z cost check: Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0"]
        f = g5.exec_failures(lines, "t.txt")
        self.assertEqual(f, [dict(at="2026-11-23T05:58:38Z", seconds=1679, cite="t.txt:2")])
        self.assertEqual(g5.parse_cost_line(lines[2]), dict(cap=2.0, gross=28.2, ceiling=30.06))
        self.assertEqual(g5.parse_cost_line("no numbers"), dict(cap=None, gross=None, ceiling=None))

    def test_s2_tables(self):
        lines = ["| Designed samples | **467** (`duration_s=14000`) | meta |", "| Captured samples | **72**, numbered | index |",
                 "| scholarchain-dev-bounded-api | 1 / 1 / 0 | 72 of 72 |", "| scholarchain-dev-bounded-embedding-worker | 0 / 0 / 0 | 72 of 72 |"]
        o = g5.parse_s2(lines, "r.md")
        self.assertEqual((o["designed_samples"], o["captured_samples"]), (467, 72))
        self.assertEqual(o["designed_samples_source"], "r.md:1")
        self.assertEqual(o["services_desired_running_pending"]["api"], dict(desired=1, running=1, pending=0, source="r.md:3"))
        self.assertEqual(o["services_desired_running_pending"]["embedding-worker"]["desired"], 0)


class ReproParsers(unittest.TestCase):
    def test_defects_heading_and_items(self):
        md = ["# T", "## Defects found locally BEFORE any AWS spend: three (x)", "", "1. **a**", "2. **b**", "3. **c**", "## Next", "4. not counted"]
        self.assertEqual(g7.parse_defects(md), (3, (2, "three")))
        self.assertEqual(g7.parse_defects(["nothing"]), (0, None))
        self.assertEqual(g7.WORDS["three"], 3)

    def test_grep_line_and_envfile(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "x.env"
            p.write_text("# c\na=1\nb=x=y\nnoeq\n", encoding="utf-8")
            self.assertEqual(g7.envfile(p), {"a": "1", "b": "x=y"})
            self.assertEqual(evallib.grep_line(p, r"^b=")[0], 3)
            self.assertEqual(evallib.grep_line(p, r"zzz"), (None, None))
            self.assertEqual(evallib.grep_line(p, r"a=", start=2), (2, "a=1"))


# ---------------------------------------------------------------- paths and hashing
class PathsAndHashing(unittest.TestCase):
    def test_rel_never_returns_an_absolute_path(self):
        inside = evallib.REPO / "experiments/eval/raw/POINTERS.tsv"
        self.assertEqual(evallib.rel(inside), "experiments/eval/raw/POINTERS.tsv")
        outside = Path(tempfile.gettempdir()) / "some-file.json"
        self.assertEqual(evallib.rel(outside), "some-file.json")

    def test_verify_pointer(self):
        ent = next(iter(evallib.pointer_entries().items()))
        path, (pid, sha) = ent
        ok = evallib.verify_pointer(path, actual_sha=sha)
        self.assertTrue(ok["verified"])
        self.assertEqual(ok["pointer"], pid)
        self.assertFalse(evallib.verify_pointer(path, actual_sha="0" * 64)["verified"])
        self.assertIsNone(evallib.verify_pointer("not/a/pointer.txt", actual_sha="x")["pointer"])

    def test_hash_results_skips_rerun_dirs(self):
        R = hash_results.RESULTS
        with mock.patch.object(Path, "is_file", return_value=True):
            self.assertTrue(hash_results.hashed(R / "g1_er/x.json"))
            self.assertFalse(hash_results.hashed(R / "g1_er_rerun/x.json"))
            self.assertFalse(hash_results.hashed(R / "SHA256SUMS"))
            self.assertFalse(hash_results.hashed(R / "g1_er/__pycache__/x.pyc"))


if __name__ == "__main__":
    unittest.main()
