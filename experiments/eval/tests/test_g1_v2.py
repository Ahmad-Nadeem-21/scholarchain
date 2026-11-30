"""Self-test of the G1 v2 statistics (scripts/eval_g1_v2.py) against a small hand-computed fixture.

  python -m unittest discover -s experiments/eval/tests -v
Stdlib only. No AWS, no model call, no real data.
"""
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scripts"))

import eval_g1_v2 as g  # noqa: E402

EXP = json.load(open(HERE / "fixtures/expected.json", encoding="utf-8"))
REAL_RESULTS = HERE.parent / "g1-v2/results/g1_v2_results.json"


def rec(pid, kind, path, outcome, score, reasons, ctype=None):
    return {"pairId": pid, "entityKind": kind, "matchPath": path, "score": score,
            "pair": {"candidateType": ctype or ("WORK_WORK" if kind == "WORK" else "MENTION_MENTION")},
            "decision": {"decision": outcome, "reasonCodes": reasons, "policyVersion": "px", "provenance": {"runId": "run:fx"}}}


V2 = [rec("p1", "RESEARCHER", "EXACT_ID", "ACCEPTED", 0.96, ["id-agree:orcid"]),
      rec("p2", "RESEARCHER", "EXACT_ID", "REJECTED", 0.30, ["id-disagree:orcid"]),
      rec("p3", "RESEARCHER", "PROBABILISTIC", "UNRESOLVED", 0.60, ["score-in-llm-band"]),
      rec("p4", "RESEARCHER", "PROBABILISTIC", "CONFLICT", 0.95,
          ["component-conflict", "component-violation:rejected-by-rule:erp:v1:aa", "component-violations:12"]),
      rec("p5", "WORK", "EXACT_ID", "CONFLICT", 1.0, ["id-conflict"]),
      rec("p6", "WORK", "EXACT_ID", "CONFLICT", 0.85, ["id-conflict"])]
V3 = [dict(r) for r in V2]
V3[4] = rec("p5", "WORK", "EXACT_ID", "ACCEPTED", 1.0, ["duplicate-source-record"])
V3.append(rec("p7", "WORK", "EXACT_ID", "ACCEPTED", None, ["id-agree:doi"]))


def run(records):
    s = g.RunStats()
    for r in records:
        s.add(r)
    return s


def fams(r):
    return tuple(sorted({g.reason_family(c) for c in r["decision"]["reasonCodes"]}))


class Bands(unittest.TestCase):
    def test_edges(self):
        self.assertEqual(g.band_label(0.0), "[0,0.2)")
        self.assertEqual(g.band_label(0.2), "[0.2,0.5)")
        self.assertEqual(g.band_label(0.8499999), "[0.7,0.85)")
        self.assertEqual(g.band_label(0.85), "[0.85,0.9)")
        self.assertEqual(g.band_label(0.95), "[0.95,1]")
        self.assertEqual(g.band_label(1.0), "[0.95,1]")
        self.assertEqual(g.band_label(None), "no-score")
        self.assertEqual(g.band_label(1.2), "out-of-range")

    def test_reason_family(self):
        self.assertEqual(g.reason_family("component-violation:id-disagree:orcid"), "component-violation:id-disagree:orcid")
        self.assertEqual(g.reason_family("component-violation:rejected-by-rule:erp:v1:abc"), "component-violation:rejected-by-rule")
        self.assertEqual(g.reason_family("component-violation:conflict-pair:erp:v1:abc"), "component-violation:conflict-pair")
        self.assertEqual(g.reason_family("component-violations:19"), "component-violations:N")
        self.assertEqual(g.reason_family("id-agree:orcid"), "id-agree:orcid")


class Stats(unittest.TestCase):
    def setUp(self):
        self.v2, self.v3 = run(V2).result(), run(V3).result()

    def test_outcomes(self):
        self.assertEqual(self.v2["decisions"], 6)
        self.assertEqual(self.v2["distinct_pair_ids"], 6)
        self.assertEqual(self.v2["outcome_overall"], {"ACCEPTED": 1, "REJECTED": 1, "UNRESOLVED": 1, "CONFLICT": 3})
        self.assertEqual(self.v2["outcome_by_kind"]["RESEARCHER"], {"ACCEPTED": 1, "REJECTED": 1, "UNRESOLVED": 1, "CONFLICT": 1})
        self.assertEqual(self.v2["outcome_by_kind"]["WORK"], {"ACCEPTED": 0, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": 2})
        self.assertEqual(self.v2["candidate_type_counts"], {"MENTION_MENTION": 4, "WORK_WORK": 2})

    def test_rates(self):
        self.assertAlmostEqual(self.v2["unresolved_rate"]["ALL"], 1 / 6)
        self.assertAlmostEqual(self.v2["unresolved_rate"]["RESEARCHER"], 0.25)
        self.assertEqual(self.v2["unresolved_rate"]["WORK"], 0.0)
        self.assertAlmostEqual(self.v2["conflict_rate"]["ALL"], 0.5)
        self.assertEqual(self.v2["conflict_rate"]["WORK"], 1.0)
        pr = self.v2["outcome_by_kind_and_match_path"]["RESEARCHER/PROBABILISTIC"]
        self.assertEqual((pr["total"], pr["unresolved_rate"], pr["conflict_rate"]), (2, 0.5, 0.5))

    def test_bands(self):
        b = self.v2["score_bands_by_kind_and_match_path"]
        self.assertEqual(b["RESEARCHER/EXACT_ID"]["[0.95,1]"]["ACCEPTED"], 1)
        self.assertEqual(b["RESEARCHER/EXACT_ID"]["[0.2,0.5)"]["REJECTED"], 1)
        self.assertEqual(b["RESEARCHER/PROBABILISTIC"]["[0.5,0.7)"]["UNRESOLVED"], 1)
        self.assertEqual(b["RESEARCHER/PROBABILISTIC"]["[0.95,1]"]["CONFLICT"], 1)
        self.assertEqual(b["WORK/EXACT_ID"]["[0.85,0.9)"]["total"], 1)
        self.assertEqual(self.v3["score_bands_by_kind_and_match_path"]["WORK/EXACT_ID"]["no-score"]["ACCEPTED"], 1)

    def test_reasons_and_components(self):
        self.assertEqual(self.v2["reason_code_frequencies_overall"]["id-conflict"], 2)
        self.assertEqual(self.v2["reason_code_frequencies_overall"]["component-violations:N"], 1)
        self.assertEqual(self.v2["reason_code_frequencies_by_kind_and_outcome"]["WORK/CONFLICT"], {"id-conflict": 2})
        c = self.v2["component_consistency_downgrades"]
        self.assertEqual(c["decisions_with_reason_component_conflict"], 1)
        self.assertEqual(c["by_kind_path_outcome"], {"RESEARCHER/PROBABILISTIC/CONFLICT": 1})
        self.assertEqual(c["decisions_with_any_component_violation_reason"], 1)
        self.assertNotIn("duplicate-source-record", self.v2["reason_code_frequencies_overall"])
        self.assertEqual(self.v3["reason_code_frequencies_overall"]["duplicate-source-record"], 1)


class V2ToV3(unittest.TestCase):
    def test_transitions_and_deltas(self):
        v2_map = {r["pairId"]: (r["entityKind"], r["matchPath"], r["decision"]["decision"], r["score"], fams(r)) for r in V2}
        items = [(r["pairId"], r["entityKind"], r["matchPath"], r["decision"]["decision"], r["score"], fams(r)) for r in V3]
        t = g.transitions(v2_map, items)
        self.assertEqual((t["pairs_in_both"], t["pairs_only_in_v2"], t["pairs_only_in_v3"], t["pairs_with_changed_outcome"]), (6, 0, 1, 1))
        self.assertEqual(t["outcome_changes_by_kind_and_match_path"], {"WORK/EXACT_ID": {"CONFLICT->ACCEPTED": 1}})
        self.assertEqual(t["unchanged_outcome_counts_by_kind_path_outcome"]["WORK/EXACT_ID/CONFLICT"], 1)
        self.assertEqual(t["v3_reason_codes_on_changed_pairs"], {"duplicate-source-record": 1})
        self.assertEqual(t["v2_reason_codes_on_changed_pairs"], {"id-conflict": 1})
        self.assertEqual(t["pairs_with_changed_score"], 0)
        d = g.delta_counts(run(V2).result(), run(V3).result())
        self.assertEqual(d["outcome_overall"], {"ACCEPTED": 2, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": -1})
        self.assertEqual(d["outcome_by_kind_and_match_path_nonzero"], {"WORK/EXACT_ID": {"ACCEPTED": 2, "REJECTED": 0, "UNRESOLVED": 0, "CONFLICT": -1}})


class NoPrecisionRecallInRealBlock(unittest.TestCase):
    def keys(self, o):
        if isinstance(o, dict):
            for k, v in o.items():
                yield k
                yield from self.keys(v)
        elif isinstance(o, list):
            for v in o:
                yield from self.keys(v)

    def test_runstats_result_has_no_accuracy_fields(self):
        ks = {k.lower() for k in self.keys(run(V3).result())}
        self.assertFalse(ks & g.FORBIDDEN_KEYS, ks & g.FORBIDDEN_KEYS)

    def test_frozen_real_block(self):
        if not REAL_RESULTS.exists():
            self.skipTest("g1-v2 results not generated yet")
        res = json.load(open(REAL_RESULTS, encoding="utf-8"))
        b = res["block_b_real_data_label_free"]
        ks = {k.lower() for k in self.keys(b)}
        self.assertFalse(ks & g.FORBIDDEN_KEYS, ks & g.FORBIDDEN_KEYS)
        self.assertEqual(b["measured_accuracy_status"], g.NOT_MEASURED)
        self.assertEqual(res["real_data_accuracy_status"], g.NOT_MEASURED)
        a = res["block_a_synthetic_gold"]
        self.assertIn("precision", a["metrics_all_kinds"])
        self.assertIn("synthetic data, not real-data accuracy", a["label"])
        md = (REAL_RESULTS.parent / "g1_v2_tables.md").read_text(encoding="utf-8")
        part_b = md.split("## Block B", 1)[1]
        for w in ("| precision |", "| recall |", "| TP |", "| FP |", "| F1 |"):
            self.assertNotIn(w, part_b)


class BlockAFixture(unittest.TestCase):
    def test_metrics_match_hand_computed(self):
        with tempfile.TemporaryDirectory() as t:
            summ = Path(t) / "summary.json"
            summ.write_text(json.dumps({"policyVersion": "er-policy-fx"}), encoding="utf-8")
            a = g.block_a(HERE, HERE / "nonexistent-strata.jsonl", HERE / "fixtures/expected.json", HERE / "fixtures/gold",
                          HERE / "fixtures/er_decisions.jsonl", summ, None)
        for k, v in EXP["er_overall"].items():
            if isinstance(v, float):
                self.assertAlmostEqual(a["metrics_all_kinds"][k], v, places=9, msg=k)
            else:
                self.assertEqual(a["metrics_all_kinds"][k], v, k)
        self.assertIn("NOT EVALUATED", a["policy_versions_evaluated"]["er-policy-v3"])


class FreezeRefusesOverwrite(unittest.TestCase):
    def test_existing_raw_dir_refused(self):
        with tempfile.TemporaryDirectory() as t:
            with self.assertRaises(SystemExit):
                g.freeze(Path(t), Path(t))


# ---------------------------------------------------------------- refusal paths (review-15 finding 7)
import hashlib  # noqa: E402
from collections import Counter  # noqa: E402


def sha_of(p):
    return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def write_jsonl(p, recs):
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text("".join(json.dumps(r) + "\n" for r in recs), encoding="utf-8", newline="\n")


def summary_for(recs, bump=0):
    c = Counter((r["entityKind"], r["matchPath"], r["decision"]["decision"]) for r in recs)
    counts = [{"entityKind": k, "matchPath": m, "outcome": o, "count": n} for (k, m, o), n in sorted(c.items())]
    if bump:
        counts[0]["count"] += bump
    return {"counts": counts}


def make_repo(root, bump=0, v2_expected_wrong=False):
    """A tiny repository with the two decisions files, their summaries and the two expected-sha files at the paths the specs name."""
    for spec, recs in ((g.V2_SPEC, V2), (g.V3_SPEC, V3)):
        write_jsonl(root / spec["decisions"], recs)
        (root / spec["summary"]).parent.mkdir(parents=True, exist_ok=True)
        (root / spec["summary"]).write_text(json.dumps(summary_for(recs, bump if spec["label"] == "v2" else 0)), encoding="utf-8")
    sha2, sha3 = sha_of(root / g.V2_SPEC["decisions"]), sha_of(root / g.V3_SPEC["decisions"])
    m = root / g.V2_SPEC["expected_sha_file"]
    m.parent.mkdir(parents=True, exist_ok=True)
    m.write_text('version: "GOLD-SET-V2"\ndecisions_sha256: "%s"\n' % ("0" * 64 if v2_expected_wrong else sha2), encoding="utf-8")
    o = root / g.V3_SPEC["expected_sha_file"]
    o.parent.mkdir(parents=True, exist_ok=True)
    o.write_text("%s *./er-out/decisions.jsonl\n" % sha3, encoding="utf-8")
    return root


class ReadExpectedSha(unittest.TestCase):
    def test_manifest_and_outputs_sha_and_missing(self):
        with tempfile.TemporaryDirectory() as t:
            root = make_repo(Path(t))
            self.assertEqual(g.read_expected_sha(g.V2_SPEC, root), sha_of(root / g.V2_SPEC["decisions"]))
            self.assertEqual(g.read_expected_sha(g.V3_SPEC, root), sha_of(root / g.V3_SPEC["decisions"]))
            (root / g.V2_SPEC["expected_sha_file"]).write_text('version: "x"\n', encoding="utf-8")
            self.assertIsNone(g.read_expected_sha(g.V2_SPEC, root))
            (root / g.V3_SPEC["expected_sha_file"]).write_text("%s *./other.jsonl\n" % ("a" * 64), encoding="utf-8")
            self.assertIsNone(g.read_expected_sha(g.V3_SPEC, root))


class FreezeRefusals(unittest.TestCase):
    def test_freeze_ok_then_second_freeze_refused(self):
        with tempfile.TemporaryDirectory() as t:
            root = make_repo(Path(t))
            raw = Path(t) / "out/raw"
            g.freeze(raw, root)
            self.assertTrue((raw / "SHA256SUMS").exists())
            with self.assertRaises(SystemExit) as cm:
                g.freeze(raw, root)
            self.assertIn("REFUSE", str(cm.exception))

    def test_freeze_mismatch_refused_and_leaves_no_partial_raw_dir(self):
        with tempfile.TemporaryDirectory() as t:
            root = make_repo(Path(t), v2_expected_wrong=True)
            raw = Path(t) / "out/raw"
            with self.assertRaises(SystemExit) as cm:
                g.freeze(raw, root)
            self.assertIn("EVIDENCE MISMATCH", str(cm.exception))
            self.assertFalse(raw.exists())

    def test_freeze_missing_expected_sha_refused(self):
        with tempfile.TemporaryDirectory() as t:
            root = make_repo(Path(t))
            (root / g.V3_SPEC["expected_sha_file"]).write_text("", encoding="utf-8")
            with self.assertRaises(SystemExit) as cm:
                g.freeze(Path(t) / "out/raw", root)
            self.assertIn("EVIDENCE MISMATCH", str(cm.exception))


class AnalyzeRefusals(unittest.TestCase):
    def frozen(self, t, **kw):
        root = make_repo(Path(t), **kw)
        raw = Path(t) / "out/raw"
        g.freeze(raw, root)
        return root, raw

    def test_existing_out_refused(self):
        with tempfile.TemporaryDirectory() as t:
            root, raw = self.frozen(t)
            out = Path(t) / "out/results"
            out.mkdir(parents=True)
            with self.assertRaises(SystemExit) as cm:
                g.analyze(raw, out, root)
            self.assertIn("REFUSE", str(cm.exception))

    def test_raw_file_changed_refused_before_any_decisions_read(self):
        with tempfile.TemporaryDirectory() as t:
            root, raw = self.frozen(t)
            f = raw / "er-summary-v2.json"
            f.write_text(f.read_text(encoding="utf-8") + " ", encoding="utf-8")
            with self.assertRaises(SystemExit) as cm:
                g.analyze(raw, Path(t) / "out/results", root)
            self.assertIn("RAW CHANGED", str(cm.exception))

    def test_unlisted_raw_file_and_missing_sums_refused(self):
        with tempfile.TemporaryDirectory() as t:
            root, raw = self.frozen(t)
            (raw / "extra.txt").write_text("x", encoding="utf-8")
            with self.assertRaises(SystemExit) as cm:
                g.analyze(raw, Path(t) / "out/results", root)
            self.assertIn("RAW CHANGED", str(cm.exception))
            (raw / "extra.txt").unlink()
            (raw / "SHA256SUMS").unlink()
            with self.assertRaises(SystemExit) as cm2:
                g.analyze(raw, Path(t) / "out/results", root)
            self.assertIn("RAW CHANGED", str(cm2.exception))

    def test_decisions_changed_since_freeze_refused(self):
        with tempfile.TemporaryDirectory() as t:
            root, raw = self.frozen(t)
            f = root / g.V3_SPEC["decisions"]
            f.write_text(f.read_text(encoding="utf-8") + "\n", encoding="utf-8")  # same records, different bytes
            with self.assertRaises(SystemExit) as cm:
                g.analyze(raw, Path(t) / "out/results", root)
            self.assertIn("EVIDENCE CHANGED", str(cm.exception))

    def test_expected_sha_changed_after_freeze_refused(self):
        with tempfile.TemporaryDirectory() as t:
            root, raw = self.frozen(t)
            (root / g.V2_SPEC["expected_sha_file"]).write_text('decisions_sha256: "%s"\n' % ("1" * 64), encoding="utf-8")
            with self.assertRaises(SystemExit) as cm:
                g.analyze(raw, Path(t) / "out/results", root)
            self.assertIn("EVIDENCE MISMATCH", str(cm.exception))

    def test_summary_that_disagrees_with_recount_stops_the_run(self):
        with tempfile.TemporaryDirectory() as t:
            root, raw = self.frozen(t, bump=1)
            out = Path(t) / "out/results"
            with self.assertRaises(SystemExit) as cm:
                g.analyze(raw, out, root)
            self.assertIn("SUMMARY DISAGREES", str(cm.exception))
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()
