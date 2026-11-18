#!/usr/bin/env python3
"""FIXTURE self-test for experiments/A/tools/emr_phase_cost.py. Not a result.
Run: python experiments/A/tests/test_emr_phase_cost.py
"""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "tools" / "emr_phase_cost.py"


class Cost(unittest.TestCase):
    def test_two_definitions(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            for n, nih in (("H", 80), ("S", 160)):
                (d / f"{n}.json").write_text(json.dumps({"Cluster": {"NormalizedInstanceHours": nih, "ReleaseLabel": "x", "Status": {"State": "TERMINATED"}}}))
            args = [sys.executable, str(TOOL), "--cluster", f"H={d/'H.json'}", "--cluster", f"S={d/'S.json'}",
                    "--hours-since-deploy", "3", "--out", str(d / "o" / "c.json"), "--label", "FIXTURE"]
            r = subprocess.run(args, capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stderr)
            o = json.loads((d / "o" / "c.json").read_text())
            # 240 units / 8 = 30 instance-hours x 0.24 = 7.20
            self.assertEqual(o["definitions"]["emr_clusters_only"], 7.2)
            self.assertEqual(o["definitions"]["session_cumulative"], round(7.2 + 0.36 * 3 + 0.5, 2))
            self.assertTrue(o["stop_rule_exceeded"]["emr_clusters_only"])

    def test_no_overwrite(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            (d / "H.json").write_text(json.dumps({"Cluster": {"NormalizedInstanceHours": 8}}))
            args = [sys.executable, str(TOOL), "--cluster", f"H={d/'H.json'}", "--hours-since-deploy", "1", "--out", str(d / "c.json"), "--label", "FIXTURE"]
            self.assertEqual(subprocess.run(args, capture_output=True).returncode, 0)
            self.assertNotEqual(subprocess.run(args, capture_output=True).returncode, 0)   # exclusive create: raw is never overwritten


    def test_duplicate_cluster_and_negative_hours_refused(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            (d / "H.json").write_text(json.dumps({"Cluster": {"NormalizedInstanceHours": 8}}))
            base = [sys.executable, str(TOOL), "--cluster", f"H={d/'H.json'}", "--label", "FIXTURE"]
            dup = subprocess.run(base + ["--cluster", f"H={d/'H.json'}", "--hours-since-deploy", "1", "--out", str(d / "a.json")], capture_output=True)
            neg = subprocess.run(base + ["--hours-since-deploy", "-1", "--out", str(d / "b.json")], capture_output=True)
            self.assertEqual((dup.returncode, neg.returncode), (2, 2))
            self.assertFalse((d / "a.json").exists() or (d / "b.json").exists())


if __name__ == "__main__":
    unittest.main()
