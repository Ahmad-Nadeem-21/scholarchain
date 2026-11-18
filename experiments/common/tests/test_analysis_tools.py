#!/usr/bin/env python3
"""FIXTURE self-test for experiments/D/tools/analyze_d.py and experiments/common/summarize_cw.py.
analyze_d is fed by a real run of load-tests/query_load.py against the local stub (127.0.0.1 only).
Nothing here is a result.   Run: python experiments/common/tests/test_analysis_tools.py
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "load-tests"))
sys.path.insert(0, str(ROOT / "load-tests" / "tests"))
import query_load  # noqa: E402
from stub_server import TOKEN, make_server  # noqa: E402

ANALYZE = ROOT / "experiments" / "D" / "tools" / "analyze_d.py"
SUMM = ROOT / "experiments" / "common" / "summarize_cw.py"


def py(script, *args):
    return subprocess.run([sys.executable, str(script), *args], capture_output=True, text=True)


class Tools(unittest.TestCase):
    def test_load_then_analyze(self):
        srv = make_server()
        try:
            host, port = srv.server_address
            os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
            os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                (d / "q.json").write_text(json.dumps([{"id": "a", "question": "hi"}, {"id": "b", "question": "ABSTAIN"}]))
                (d / "plan.json").write_text(json.dumps({"levels": [1, 2], "requests_per_level": 10, "questions_file": str(d / "q.json"),
                                                        "poll": {"interval_s": 0.01, "max_wait_s": 5}, "stop": {"max_error_rate": 0.2}}))
                raw = d / "raw"
                rc = query_load.main(["run", "--plan", str(d / "plan.json"), "--out", str(raw / "load"), "--label", "FIXTURE"])
                self.assertEqual(rc, 0)
                r = py(ANALYZE, "--raw", str(raw), "--out", str(d / "derived"))
                self.assertEqual(r.returncode, 0, r.stderr)
                rows = (d / "derived" / "d_levels.csv").read_text().splitlines()
                self.assertEqual(len(rows), 3)
                hdr = rows[0].split(",")
                first = dict(zip(hdr, rows[1].split(",")))
                self.assertEqual((first["label"], first["level"], first["requests"], first["ok"], first["failed"]), ("FIXTURE", "1", "10", "10", "0"))
                self.assertEqual(float(first["abstain_share"]), 0.5)
                self.assertEqual(first["p99_ms"], first["max_ms"])   # nearest rank at n=10 and n=50 is the maximum
                self.assertEqual(py(ANALYZE, "--raw", str(raw), "--out", str(raw / "x")).returncode, 2)
        finally:
            srv.shutdown()

    def _throttled_run(self, d):
        srv = make_server(throttle_every=2, throttle_as="abstain")   # PLANNER_MODEL_FAILED abstention on every 2nd query
        try:
            host, port = srv.server_address
            os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
            os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN
            (d / "q.json").write_text(json.dumps([{"id": "a", "question": "hi"}]))
            (d / "plan.json").write_text(json.dumps({"levels": [1], "requests_per_level": 10, "questions_file": str(d / "q.json"),
                                                    "poll": {"interval_s": 0.01, "max_wait_s": 5}, "stop": {"max_error_rate": 0.2}}))
            self.assertEqual(query_load.main(["run", "--plan", str(d / "plan.json"), "--out", str(d / "raw" / "load"), "--label", "FIXTURE"]), 0)
        finally:
            srv.shutdown()
        return d / "raw"

    def _cw(self, d, values):
        recs = [json.loads(x) for x in (d / "raw" / "load" / "requests.jsonl").read_text().splitlines()]
        ts = sorted(r["start_utc"] for r in recs)[0][:16] + ":00Z"
        (d / "bedrock.json").write_text(json.dumps({"MetricDataResults": [
            {"Label": "amazon.nova-pro-v1:0.InvocationThrottles.Sum", "Timestamps": [ts], "Values": values}]}))
        return d / "bedrock.json"

    def test_planner_model_failed_is_throttle_only_if_bedrock_throttled(self):
        for bedrock_throttles, want in ((3.0, ("5", "0", "CONFIRMED")), (0.0, ("0", "5", "NO_BEDROCK_THROTTLES"))):
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                raw = self._throttled_run(d)
                r = py(ANALYZE, "--raw", str(raw), "--out", str(d / "derived"), "--bedrock-json", str(self._cw(d, [bedrock_throttles])))
                self.assertEqual(r.returncode, 0, r.stderr)
                rows = (d / "derived" / "d_levels.csv").read_text().splitlines()
                row = dict(zip(rows[0].split(","), next(__import__("csv").reader([rows[1]]))))
                self.assertEqual((row["throttled"], row["failed"], row["throttle_attribution"]), want)
                self.assertEqual(row["ok"], "5")
        with tempfile.TemporaryDirectory() as t:     # no CloudWatch file: candidates stay throttles, flagged UNCONFIRMED
            d = Path(t)
            raw = self._throttled_run(d)
            self.assertEqual(py(ANALYZE, "--raw", str(raw), "--out", str(d / "derived")).returncode, 0)
            rows = (d / "derived" / "d_levels.csv").read_text().splitlines()
            row = dict(zip(rows[0].split(","), rows[1].split(",")))
            self.assertEqual((row["throttled"], row["failed"], row["throttle_attribution"]), ("5", "0", "UNCONFIRMED"))

    def test_summarize_cw_drain_and_events(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            (d / "cw.json").write_text(json.dumps({"MetricDataResults": [
                {"Id": "m1", "Label": "visible", "Timestamps": ["2026-01-01T00:00:00Z", "2026-01-01T00:01:00Z", "2026-01-01T00:02:00Z", "2026-01-01T00:03:00Z"], "Values": [0, 5000, 100, 0]},
                {"Id": "m2", "Label": "inflight", "Timestamps": ["2026-01-01T00:00:00Z", "2026-01-01T00:01:00Z", "2026-01-01T00:02:00Z", "2026-01-01T00:03:00Z"], "Values": [0, 10, 40, 0]}]}))
            (d / "poll.jsonl").write_text("\n".join(json.dumps(x) for x in [
                {"utc": "2026-01-01T00:00:00Z", "data": [{"n": "embedder", "d": 0, "r": 0, "p": 0}]},
                {"utc": "2026-01-01T00:01:30Z", "data": [{"n": "embedder", "d": 4, "r": 1, "p": 3}]},
                {"utc": "2026-01-01T00:06:00Z", "data": [{"n": "embedder", "d": 0, "r": 0, "p": 0}]}]) + "\n")
            r = py(SUMM, "--cw", str(d / "cw.json"), "--poll", str(d / "poll.jsonl"), "--out", str(d / "o"), "--label", "FIXTURE",
                   "--drain", "visible,inflight", "--first-above", "embedder.r:0")
            self.assertEqual(r.returncode, 0, r.stderr)
            dv = json.loads((d / "o" / "derived_events.json").read_text())
            self.assertEqual(dv["drain"]["peak_total"], 5010)
            self.assertEqual(dv["drain"]["seconds_peak_to_drained"], 120.0)
            self.assertEqual(dv["first_above"]["embedder.r:0"], "2026-01-01T00:01:30+00:00")
            ev = (d / "o" / "series_events.csv").read_text()
            self.assertIn("embedder.d,2026-01-01T00:01:30+00:00,0.0,4.0", ev)
            self.assertIn("embedder.d,2026-01-01T00:06:00+00:00,4.0,0.0", ev)


if __name__ == "__main__":
    unittest.main()
