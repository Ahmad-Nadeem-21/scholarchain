#!/usr/bin/env python3
"""FIXTURE self-test for experiments/A/tools/collect_a.py. Builds a synthetic raw directory in a
temporary folder (label FIXTURE) and checks the derived tables. Nothing here is a result.

Run: python experiments/A/tests/test_collect_a.py
"""
import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

TOOL = Path(__file__).resolve().parents[1] / "tools" / "collect_a.py"


def sha(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest()


def build_raw(root: Path) -> None:
    def w(rel, obj):
        p = root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(obj if isinstance(obj, str) else json.dumps(obj), encoding="utf-8")

    w("METADATA.json", {"label": "FIXTURE", "commit_sha": "0" * 40, "dataset_snapshot": "fixture", "config_version": "fixture",
                        "resource_limits": {}, "start_utc": "2026-01-01T00:00:00Z", "end_utc": "2026-01-01T01:00:00Z",
                        "region": "us-east-1", "run_ids": ["fixture"]})
    for size, edges in (("n10", 5), ("n30", 20)):
        w(f"sizes/{size}/run-stats.json", {
            "coauthoredWith": {"edgeRows": edges, "distinctResearcherPairs": edges - 1,
                               "perWindow": [{"windowKey": "w1", "startYear": 2015, "endYear": 2018, "edgeRows": edges, "jointPublicationsSum": edges + 1, "activeResearchers": 7}]},
            "nodeCounts": {"Researcher": 7}, "edgeCounts": {"COAUTHORED_WITH": edges},
            "summaries": {"perType": {"paper": {"beforeCap": 9, "afterCap": 4, "cappedOut": 5, "cap": 4}}, "totalBeforeCap": 9, "totalAfterCap": 4, "totalCappedOut": 5},
            "stageDurations": {"sumMs": 1000, "longest": [{"stageId": 3, "ms": 400}]}, "elapsedMsAtWrite": 5000, "exportParts": {"largestPartBytes": 123}})
        w(f"sizes/{size}/run-metrics.json", {"stageMetrics": {"stages": 4, "tasks": 40, "shuffleReadBytes": 10, "shuffleWriteBytes": 11}})
        w(f"sizes/{size}/er-summary.json", {"decisions": {"accepted": 3, "rejected": 1}, "candidates": 4})
        w(f"sizes/{size}/hadoop-counters/dblp-extract.txt",
          "\n".join(f"scholarchain.{k}={i}" for i, k in enumerate(
              ["INPUT_RECORDS", "ACCEPTED_RECORDS", "REJECTED_RECORDS", "DUPLICATE_RECORDS", "CONFLICT_RECORDS", "OVERSIZE_BLOCKS", "OVERSIZE_AUTHOR_TEAMS", "EMITTED_PAIRS", "MISSING_KEY_RECORDS"], 10)))
    w("sizes/n30/known-neighbours.json", {
        "version": "spark-known-neighbours-v1", "windows": [{"key": "w1", "startYear": 2015, "endYear": 2018}],
        "researchers": [
            {"researcherId": "r1", "windows": [{"windowKey": "w1", "coauthorsTruncated": False, "topCoauthors": [
                {"researcherId": "a", "jointPublicationCount": 3}, {"researcherId": "b", "jointPublicationCount": 1}]}]},
            {"researcherId": "r2", "windows": [{"windowKey": "w1", "coauthorsTruncated": False, "topCoauthors": [
                {"researcherId": "c", "jointPublicationCount": 2}]}]},
            {"researcherId": "r3", "windows": [{"windowKey": "w1", "coauthorsTruncated": False, "topCoauthors": [
                {"researcherId": "d", "jointPublicationCount": 2}]}]}]})
    lines = [
        {"researcherId": "r1", "window": "2015-2018", "status": 200, "body": {"neighbors": [
            {"nodeId": "a", "edge": {"jointPublicationCount": 3}}, {"nodeId": "b", "edge": {"jointPublicationCount": 1}}, {"nodeId": "z", "edge": {"jointPublicationCount": 1}}]}},
        {"researcherId": "r2", "window": "2015-2018", "status": 200, "body": {"neighbors": [{"nodeId": "c", "edge": {"jointPublicationCount": 9}}]}},
    ]  # r3 has no response
    w("retrieval/neighbour-responses.jsonl", "\n".join(json.dumps(x) for x in lines) + "\n")
    w("retrieval/semantic-probes.jsonl", "\n".join(json.dumps(x) for x in [
        {"researcherId": "r1", "window": "2015-2018", "status": 200, "expectedSummaryId": "S1", "body": {"evidence": ["S1"]}},
        {"researcherId": "r2", "window": "2015-2018", "status": 200, "expectedSummaryId": "S2", "body": {"evidence": ["S9"]}}]) + "\n")
    w("emr/list-steps-H.json", {"Steps": [{"Id": "s-1", "Name": "hadoop n10", "Status": {"State": "COMPLETED", "Timeline": {"StartDateTime": "2026-01-01T00:10:00Z", "EndDateTime": "2026-01-01T00:20:00Z"}}}]})
    w("emr/describe-cluster-H.json", {"Cluster": {"ReleaseLabel": "emr-7.14.0", "Status": {"State": "TERMINATED", "Timeline": {"CreationDateTime": "2026-01-01T00:00:00Z", "ReadyDateTime": "2026-01-01T00:05:00Z", "EndDateTime": "2026-01-01T00:30:00Z"}}, "NormalizedInstanceHours": 12}})
    w("loaders/vector-load.json", {"vectorsWritten": 4})
    sums = [f"{sha(p)}  {p.relative_to(root).as_posix()}" for p in sorted(root.rglob("*")) if p.is_file()]
    (root / "SHA256SUMS").write_text("\n".join(sums) + "\n", encoding="utf-8")


def run(raw: Path, out: Path):
    return subprocess.run([sys.executable, str(TOOL), "--raw", str(raw), "--out", str(out)], capture_output=True, text=True)


class CollectA(unittest.TestCase):
    def test_tables_and_m3(self):
        with tempfile.TemporaryDirectory() as t:
            raw, out = Path(t) / "raw", Path(t) / "out"
            build_raw(raw)
            r = run(raw, out)
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
            m9 = (out / "m9_coauthored_with.csv").read_text().splitlines()
            self.assertIn("FIXTURE,n30,TOTAL,,,20,,,19", m9)
            self.assertIn("FIXTURE,n10,w1,2015,2018,5,6,7,", m9)
            s = json.loads((out / "m3_summary.json").read_text())
            self.assertEqual(s["neighbours"], {"cases": 3, "pass": 1, "tie_ambiguous": 0, "fail": 1, "no_response": 1})
            self.assertEqual(s["semantic"]["hit"], 1)
            self.assertEqual(s["semantic"]["miss"], 1)
            h = (out / "m1_hadoop_counters.csv").read_text().splitlines()
            self.assertTrue(any(line.endswith("SCHEMA_FAILURE_RECORDS") for line in h[1:]), "missing required counter must be reported")
            self.assertIn("FIXTURE,H,s-1,hadoop n10,COMPLETED,2026-01-01T00:10:00+00:00,2026-01-01T00:20:00+00:00,600.0,", (out / "m1_emr_steps.csv").read_text())
            self.assertIn("300.0", (out / "m1_emr_clusters.csv").read_text())

    def test_tamper_is_reported_not_hidden(self):
        with tempfile.TemporaryDirectory() as t:
            raw, out = Path(t) / "raw", Path(t) / "out"
            build_raw(raw)
            (raw / "sizes/n10/run-stats.json").write_text("{}", encoding="utf-8")
            r = run(raw, out)
            self.assertEqual(r.returncode, 3)
            integ = json.loads((out / "integrity.json").read_text())
            self.assertEqual(integ["mismatch"], ["sizes/n10/run-stats.json"])
            self.assertFalse((out / "m9_coauthored_with.csv").exists())

    def test_out_inside_raw_refused(self):
        with tempfile.TemporaryDirectory() as t:
            raw = Path(t) / "raw"
            build_raw(raw)
            self.assertEqual(run(raw, raw / "derived").returncode, 2)

    def test_unlabelled_refused(self):
        with tempfile.TemporaryDirectory() as t:
            raw = Path(t) / "raw"
            build_raw(raw)
            m = json.loads((raw / "METADATA.json").read_text())
            m["label"] = "MAYBE"
            (raw / "METADATA.json").write_text(json.dumps(m), encoding="utf-8")
            self.assertEqual(run(raw, Path(t) / "o").returncode, 2)


if __name__ == "__main__":
    unittest.main()
