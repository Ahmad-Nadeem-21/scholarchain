#!/usr/bin/env python3
"""FIXTURE self-test: neighbour_probe.py against the local stub, then collect_a.py's M3 comparison.
Run: python experiments/A/tests/test_neighbour_probe.py   (nothing here is a result)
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
sys.path.insert(0, str(ROOT / "experiments" / "A" / "tools"))
from stub_server import TOKEN, make_server  # noqa: E402
import neighbour_probe  # noqa: E402

COLLECT = ROOT / "experiments" / "A" / "tools" / "collect_a.py"


class Probe(unittest.TestCase):
    def test_probe_then_compare(self):
        nb = {"r1": [{"nodeId": "a", "edge": {"jointPublicationCount": 3}}, {"nodeId": "b", "edge": {"jointPublicationCount": 1}}]}
        srv = make_server(neighbours=nb)
        try:
            host, port = srv.server_address
            os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
            os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN
            with tempfile.TemporaryDirectory() as t:
                raw = Path(t) / "raw"
                (raw / "sizes" / "n1").mkdir(parents=True)
                kn = {"windows": [{"key": "w1", "startYear": 2015, "endYear": 2018}], "researchers": [
                    {"researcherId": "r1", "displayName": "Ada", "windows": [{"windowKey": "w1", "startYear": 2015, "endYear": 2018, "profileSummaryId": "S1",
                                                                              "coauthorsTruncated": False,
                                                                              "topCoauthors": [{"researcherId": "a", "jointPublicationCount": 3}, {"researcherId": "b", "jointPublicationCount": 1}]}]}]}
                (raw / "sizes" / "n1" / "known-neighbours.json").write_text(json.dumps(kn))
                (raw / "METADATA.json").write_text(json.dumps({"label": "FIXTURE", "commit_sha": "0", "dataset_snapshot": "f", "config_version": "f",
                                                               "resource_limits": {}, "start_utc": "x", "end_utc": "y", "region": "us-east-1", "run_ids": []}))
                rc = neighbour_probe.main(["--known", str(raw / "sizes/n1/known-neighbours.json"), "--out", str(raw / "retrieval"), "--label", "FIXTURE", "--max-semantic", "1"])
                self.assertEqual(rc, 0)
                self.assertNotIn(TOKEN, (raw / "retrieval" / "neighbour-responses.jsonl").read_text())
                # build the checksum file, then compare offline
                import hashlib
                sums = [f"{hashlib.sha256(p.read_bytes()).hexdigest()}  {p.relative_to(raw).as_posix()}" for p in sorted(raw.rglob('*')) if p.is_file()]
                (raw / "SHA256SUMS").write_text("\n".join(sums) + "\n")
                r = subprocess.run([sys.executable, str(COLLECT), "--raw", str(raw), "--out", str(Path(t) / "out")], capture_output=True, text=True)
                self.assertEqual(r.returncode, 0, r.stderr)
                s = json.loads((Path(t) / "out" / "m3_summary.json").read_text())
                self.assertEqual(s["neighbours"]["pass"], 1)
                self.assertEqual(s["semantic"]["cases"], 1)
                self.assertEqual(s["semantic"]["miss"], 1)    # the stub never returns S1: a miss is reported, not hidden
        finally:
            srv.shutdown()


if __name__ == "__main__":
    unittest.main()
