#!/usr/bin/env python3
"""FIXTURE self-test: run_e.py against the local stub, then score_e.py on its output. Not a result.
Run: python experiments/E/tests/test_run_e.py
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "load-tests" / "tests"))
sys.path.insert(0, str(ROOT / "experiments" / "E" / "tools"))
from stub_server import TOKEN, make_server  # noqa: E402
import run_e  # noqa: E402

SCORE = ROOT / "experiments" / "E" / "tools" / "score_e.py"


class RunE(unittest.TestCase):
    def test_run_then_score(self):
        srv = make_server()
        try:
            host, port = srv.server_address
            os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
            os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                (d / "q.json").write_text(json.dumps([
                    {"id": "q1", "question": "who", "id_kind": "researchers", "plan": {"schemaVersion": "x"}},
                    {"id": "q2", "question": "BAD", "id_kind": "researchers"}]))
                out = d / "raw"
                self.assertEqual(run_e.main(["--questions", str(d / "q.json"), "--out", str(out), "--label", "FIXTURE", "--k", "2"]), 0)
                fused = [json.loads(x) for x in (out / "results-fused.jsonl").read_text().splitlines()]
                self.assertEqual([x["ranked"] for x in fused[:1]], [[{"id": "a", "score": 1.0}, {"id": "z", "score": 0.5}]])
                self.assertEqual(fused[0]["planOrigin"], "SCRIPTED")
                self.assertEqual(fused[1]["error"], "VALIDATION_FAILED")      # kept, not dropped
                self.assertNotIn(TOKEN, "".join(p.read_text() for p in out.glob("*")))
                self.assertEqual(run_e.main(["--questions", str(d / "q.json"), "--out", str(out), "--label", "FIXTURE"]), 2)   # no overwrite
                (d / "qrels.json").write_text(json.dumps({"version": "fx", "reviewed_by": "fixture", "questions": {"q1": {"relevant": {"a": 3, "b": 1}}, "q2": {"relevant": {"a": 1}}}}))
                (out / "METADATA.json").write_text(json.dumps({"label": "FIXTURE"}))
                r = subprocess.run([sys.executable, str(SCORE), "--qrels", str(d / "qrels.json"), "--results", str(out), "--out", str(d / "derived")], capture_output=True, text=True)
                self.assertEqual(r.returncode, 0, r.stderr)
                rows = (d / "derived" / "e_per_mode.csv").read_text().splitlines()
                self.assertEqual(len(rows), 4)                                  # header + three modes
                notes = json.loads((d / "derived" / "e_notes.json").read_text())
                self.assertEqual(notes["modes"]["fused"]["errors"], ["q2"])
                big = [{"id": f"q{i}", "question": "x", "id_kind": "researchers"} for i in range(61)]
                (d / "big.json").write_text(json.dumps(big))
                self.assertEqual(run_e.main(["--questions", str(d / "big.json"), "--out", str(d / "o2"), "--label", "FIXTURE", "--max-questions", "500"]), 2)
                self.assertFalse((d / "o2").exists())
        finally:
            srv.shutdown()


if __name__ == "__main__":
    unittest.main()
