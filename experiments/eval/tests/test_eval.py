"""Self-test of the evaluation metric functions against hand-computed fixtures.

  python -m unittest discover -s experiments/eval/tests -v
Stdlib only. No AWS, no model call, no real data.
"""
import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "scripts"))

import eval_g1_er as g1  # noqa: E402
import eval_g3_retrieval as g3  # noqa: E402
import eval_g4_answers as g4  # noqa: E402
import eval_g6_factory as g6  # noqa: E402
import evallib  # noqa: E402

EXP = json.load(open(HERE / "fixtures/expected.json", encoding="utf-8"))


class ErMetrics(unittest.TestCase):
    def setUp(self):
        gold, _ = g1.load_gold(HERE / "fixtures/gold")
        dec = g1.load_decisions(HERE / "fixtures/er_decisions.jsonl")
        self.gold, self.dec = gold, dec
        self.rows, self.probes = g1.join(gold, dec, {})

    def test_overall_counts_and_rates(self):
        m = g1.metrics_for(self.rows)
        for k, v in EXP["er_overall"].items():
            if isinstance(v, float):
                self.assertAlmostEqual(m[k], v, places=9, msg=k)
            else:
                self.assertEqual(m[k], v, k)

    def test_probe_is_not_a_decision(self):
        self.assertEqual([p["id"] for p in self.probes], EXP["er_probe_ids"])

    def test_confusion_matrix(self):
        cm = g1.confusion(self.rows)
        self.assertEqual(cm["MATCH"], {"ACCEPTED": 1, "REJECTED": 1, "UNRESOLVED": 1, "CONFLICT": 0})
        self.assertEqual(cm["NON_MATCH"], {"ACCEPTED": 1, "REJECTED": 1, "UNRESOLVED": 0, "CONFLICT": 0})
        self.assertEqual(cm["AMBIGUOUS"]["UNRESOLVED"], 1)

    def test_error_lists(self):
        e = g1.error_lists(self.rows)
        self.assertEqual(e["false_positives_total"], 1)
        self.assertEqual(e["false_positives"][0]["pairId"], "erp:v1:fx02")
        self.assertEqual(e["false_positives"][0]["left_source"], "dblp:L2")
        self.assertEqual(e["false_negatives"][0]["pairId"], "erp:v1:fx04")
        self.assertEqual(e["missed_matches_abstained_total"], 1)

    def test_sweep(self):
        s = {x["accept_threshold"]: x for x in g1.sweep(self.rows, 0.2)}[0.9]
        for k, v in EXP["er_sweep_at_0.90"].items():
            self.assertAlmostEqual(s[k], v, places=9, msg=k)

    def test_undefined_rates_are_none_not_zero(self):
        m = evallib.er_metrics([("MATCH", "UNRESOLVED")])
        self.assertIsNone(m["precision"])
        self.assertEqual(m["recall"], 0.0)
        self.assertIsNone(m["f1"])
        self.assertEqual(m["coverage"], 0.0)


class Retrieval(unittest.TestCase):
    def test_metrics(self):
        run = {"k": [2], "questions": [
            {"id": "q1", "relevant": ["a", "b"], "results": {"graph": ["a", "x", "b"]}},
            {"id": "q2", "relevant": ["c"], "results": {"graph": ["y", "c"]}}]}
        sc = g3.score_run(run)["graph"]
        self.assertAlmostEqual(g3.recall_at_k(["a", "x", "b"], ["a", "b"], 2), EXP["retrieval"]["q1_recall_at_2"])
        self.assertAlmostEqual(g3.precision_at_k(["a", "x", "b"], ["a", "b"], 2), EXP["retrieval"]["q1_precision_at_2"])
        self.assertAlmostEqual(g3.reciprocal_rank(["a", "x", "b"], ["a", "b"]), EXP["retrieval"]["q1_mrr"])
        self.assertAlmostEqual(g3.reciprocal_rank(["y", "c"], ["c"]), EXP["retrieval"]["q2_mrr"])
        self.assertAlmostEqual(sc["mrr"], 0.75)
        self.assertEqual(sc["questions_scored"], 2)

    def test_empty_relevant_is_none(self):
        self.assertIsNone(g3.recall_at_k(["a"], [], 1))


class Factory(unittest.TestCase):
    def test_review_parsing(self):
        for key in ("review_line", "review_line_alt"):
            r = g6.parse_review(EXP[key]["text"])
            self.assertEqual(r["verdict"], EXP[key]["verdict"])
            self.assertEqual(r["severity"], EXP[key]["severity"])
            self.assertIsNone(r["reason"])

    def test_multi_verdict_is_ambiguous(self):
        r = g6.parse_review("Verdict: REQUEST_CHANGES for part A; part B APPROVE.")
        self.assertIsNotNone(r["reason"])

    def test_manual_changes(self):
        txt = "## 3. Manual changes\n\nNone to the repo.\n\n## 4. Next\n"
        self.assertEqual(g6.manual_changes(txt)[1:3], (0, True))
        txt = "## Manual changes\n- one\n- two\n## Next\n"
        self.assertEqual(g6.manual_changes(txt)[1], 2)
        self.assertIsNone(g6.manual_changes("## Something else\n"))

    def test_blocked_on_pattern(self):
        self.assertTrue(g6.RX["blocked_status"].search("**STATUS:** BLOCKED-ON rag-engineer"))
        self.assertTrue(g6.RX["blocked_status"].search("STATUS: BLOCKED-ON"))
        self.assertFalse(g6.RX["blocked_status"].search("STATUS: COMPLETE (not BLOCKED-ON anything)"))


class Ratings(unittest.TestCase):
    def test_aggregate(self):
        rows = [dict(question_id="R01", rater="a", groundedness="2", correctness="", completeness="1", clarity="2", abstention_appropriate="1"),
                dict(question_id="B01", rater="a", groundedness="1", correctness="2", completeness="", clarity="", abstention_appropriate="")]
        a = g4.aggregate_ratings(rows)
        self.assertAlmostEqual(a["groundedness"]["mean"], EXP["ratings"]["groundedness_mean"])
        self.assertEqual(a["questions_rated"], EXP["ratings"]["questions_rated"])
        self.assertEqual(a["correctness"]["n"], 1)


if __name__ == "__main__":
    unittest.main()
