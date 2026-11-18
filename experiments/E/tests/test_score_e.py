#!/usr/bin/env python3
"""FIXTURE self-test for experiments/E/tools/score_e.py with hand-computed values. Not a result.
Run: python experiments/E/tests/test_score_e.py
"""
import json
import math
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "tools" / "score_e.py"


class ScoreE(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        d = Path(self.t.name)
        self.res, self.out = d / "raw", d / "out"
        self.res.mkdir()
        (self.res / "METADATA.json").write_text(json.dumps({"label": "FIXTURE"}))
        self.qrels = d / "qrels.json"
        self.qrels.write_text(json.dumps({"version": "fx", "reviewed_by": "fixture", "questions": {
            "q1": {"relevant": {"a": 3, "b": 1}}, "q2": {"relevant": {"x": 1}}, "q3": {"relevant": {}}}}))
        (self.res / "results-fused.jsonl").write_text("\n".join(json.dumps(x) for x in [
            {"question_id": "q1", "mode": "fused", "latency_ms": 100, "ranked": [{"id": "z"}, {"id": "a"}, {"id": "b"}]},
            {"question_id": "q2", "mode": "fused", "latency_ms": 300, "error": "timeout", "ranked": []}]) + "\n")

    def tearDown(self):
        self.t.cleanup()

    def run_tool(self, *extra):
        return subprocess.run([sys.executable, str(TOOL), "--qrels", str(self.qrels), "--results", str(self.res), "--out", str(self.out), *extra], capture_output=True, text=True)

    def test_hand_computed(self):
        r = self.run_tool()
        self.assertEqual(r.returncode, 0, r.stderr)
        rows = {l.split(",")[2]: l.split(",") for l in (self.out / "e_per_question.csv").read_text().splitlines()[1:]}
        hdr = (self.out / "e_per_question.csv").read_text().splitlines()[0].split(",")
        g = lambda q, m: float(rows[q][hdr.index(m)])
        # q1: ranked z,a,b; relevant {a:3,b:1}
        self.assertAlmostEqual(g("q1", "recall@1"), 0.0)
        self.assertAlmostEqual(g("q1", "recall@3"), 1.0)
        self.assertAlmostEqual(g("q1", "precision@3"), 2 / 3, places=4)
        self.assertAlmostEqual(g("q1", "rr"), 0.5)
        dcg = 7 / math.log2(3) + 1 / math.log2(4)
        ideal = 7 / math.log2(2) + 1 / math.log2(3)
        self.assertAlmostEqual(g("q1", "ndcg@3"), dcg / ideal, places=4)
        # q2 errored: counted as zero and flagged; q3 has no relevant item: excluded, listed
        self.assertEqual(rows["q2"][-1], "ERROR")
        self.assertNotIn("q3", rows)
        notes = json.loads((self.out / "e_notes.json").read_text())
        self.assertEqual(notes["excluded_no_relevant"], ["q3"])
        self.assertEqual(notes["modes"]["fused"]["errors"], ["q2"])
        self.assertEqual(notes["label"], "FIXTURE")

    def test_unreviewed_qrels_refused(self):
        self.qrels.write_text(json.dumps({"version": "fx", "questions": {}}))
        self.assertEqual(self.run_tool().returncode, 2)

    def test_out_inside_raw_refused(self):
        self.out = self.res / "derived"
        self.assertEqual(self.run_tool().returncode, 2)


if __name__ == "__main__":
    unittest.main()
