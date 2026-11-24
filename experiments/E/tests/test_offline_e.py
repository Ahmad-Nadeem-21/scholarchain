#!/usr/bin/env python3
"""FIXTURE self-test for experiments/E/tools/offline_e.py (offline, no network, no AWS). Not a result.
Run: python experiments/E/tests/test_offline_e.py
"""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve()
TOOL = HERE.parents[1] / "tools" / "offline_e.py"
SCORE = HERE.parents[1] / "tools" / "score_e.py"
BENCH = HERE.parents[3] / "tests" / "resources" / "phase9" / "benchmark-part1.json"

sys.path.insert(0, str(TOOL.parent))
import offline_e  # noqa: E402

VEC = {"kind": "local-precomputed-file", "embedding_model_id": "fixture-local-model", "embedding_model_version": "v0",
       "dimension": 4, "vectors_sha256": "ab" * 32, "decision_ref": "fixture-decision", "cloud_call_made": False,
       "query_embedding_requires_cloud": False}


def mini_bench():
    def q(i, outcome, names):
        return {"id": i, "question": f"question {i}", "category": "c", "plannerOutput": {"operations": ["RESEARCHER_RANKING"], "researcherNames": names},
                "expectedPlan": {"outcome": outcome}}
    return {"benchmarkVersion": "fx", "questions": [q("Q1", "PLANNED", []), q("Q2", "PLANNED", ["A B"]), q("Q3", "REFUSED", [])]}


class Extract(unittest.TestCase):
    def test_flags_and_overlay(self):
        qs = offline_e.extract_questions(mini_bench(), {"Q1": "researchers", "Q2": "works"})
        self.assertEqual([q["id"] for q in qs], ["Q1", "Q2", "Q3"])
        self.assertEqual([q["retrieval_scoreable"] for q in qs], [True, True, False])
        self.assertEqual([q["id_kind"] for q in qs], ["researchers", "works", None])
        self.assertEqual(qs[1]["names_in_question"], ["A B"])
        self.assertEqual(qs[0]["plan"]["operations"], ["RESEARCHER_RANKING"])

    def test_id_kind_never_guessed(self):
        qs = offline_e.extract_questions(mini_bench())
        problems = offline_e.check_questions(qs, "FIXTURE")
        self.assertEqual(len(problems), 2)          # Q1 and Q2 need the overlay; Q3 is not scoreable
        self.assertTrue(all("id_kind" in p for p in problems))

    @unittest.skipUnless(BENCH.is_file(), "repository benchmark file not present")
    def test_real_benchmark_file_has_28(self):
        qs = offline_e.extract_questions(json.loads(BENCH.read_text(encoding="utf-8")))
        self.assertEqual(len(qs), 28)
        self.assertEqual(sum(q["retrieval_scoreable"] for q in qs), 25)
        self.assertEqual(sum(1 for q in qs if not q["names_in_question"]), 6)


class VectorSource(unittest.TestCase):
    def test_missing_is_a_required_input(self):
        p = offline_e.check_vector_source(None, "REAL-DATA")
        self.assertEqual(len(p), 1)
        self.assertIn("REQUIRED", p[0])

    def test_valid_local_passes(self):
        self.assertEqual(offline_e.check_vector_source(dict(VEC), "REAL-DATA"), [])

    def test_cloud_is_refused(self):
        for bad in ({"cloud_call_made": True}, {"cloud_call_made": None}, {"embedding_model_id": "amazon.titan-embed-text-v2:0"},
                    {"kind": "bedrock"}, {"query_embedding_requires_cloud": True}):
            self.assertTrue(offline_e.check_vector_source({**VEC, **bad}, "REAL-DATA"), bad)

    def test_tbd_is_refused(self):
        self.assertTrue(any("decision_ref" in x for x in offline_e.check_vector_source({**VEC, "decision_ref": "TBD-human"}, "REAL-DATA")))

    def test_hash_embedder_only_for_fixture(self):
        d = {**VEC, "kind": "deterministic-test-embedder"}
        self.assertTrue(offline_e.check_vector_source(d, "REAL-DATA"))
        self.assertEqual(offline_e.check_vector_source(d, "FIXTURE"), [])


class ConvertAndScore(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        d = Path(self.t.name)
        self.d = d
        qs = offline_e.extract_questions(mini_bench(), {"Q1": "researchers", "Q2": "researchers"})
        self.qf = d / "questions.json"
        self.qf.write_text(json.dumps(qs))
        self.vf = d / "vector-source.json"
        self.vf.write_text(json.dumps(VEC))
        self.grd = d / "graphrun"
        (self.grd / "run").mkdir(parents=True)
        (self.grd / "run" / "run-stats.json").write_text(json.dumps({"runId": "run:g"}))
        rows = []
        for m in offline_e.MODES:
            rows.append({"question_id": "Q1", "mode": m, "latency_ms": 5.0, "ranked": [{"id": "x"}, {"id": "a"}], "graphRunId": "run:g", "vectorRunId": "run:v", "vectorSourceSha256": VEC["vectors_sha256"]})
        rows.append({"question_id": "Q2", "mode": "graph-only", "latency_ms": 7.0, "ranked": [{"id": "b"}], "graphRunId": "run:g"})
        rows.append({"question_id": "Q2", "mode": "fused", "latency_ms": 9.0, "ranked": [], "error": "TIMEOUT", "graphRunId": "run:g", "vectorRunId": "run:v", "vectorSourceSha256": VEC["vectors_sha256"]})
        # Q2 vector-only deliberately absent: must be listed, not dropped
        self.drv = d / "driver.jsonl"
        self.drv.write_text("\n".join(json.dumps(r) for r in rows) + "\n")

    def tearDown(self):
        self.t.cleanup()

    def run_cli(self, *args):
        return subprocess.run([sys.executable, str(TOOL), *args], capture_output=True, text=True)

    def convert_args(self, out):
        return ["convert", "--driver-output", str(self.drv), "--questions", str(self.qf), "--vector-source", str(self.vf), "--out", str(out), "--label", "FIXTURE", "--graph-run-dir", str(self.grd)]

    def test_convert_then_score(self):
        out = self.d / "raw"
        r = self.run_cli(*self.convert_args(out))
        self.assertEqual(r.returncode, 0, r.stderr)
        meta = json.loads((out / "METADATA.json").read_text())
        self.assertEqual(meta["missing_pairs_listed_not_dropped"]["vector-only"], ["Q2"])
        self.assertEqual(meta["not_scoreable_listed"], ["Q3"])
        self.assertEqual(len((out / "results-graph-only.jsonl").read_text().splitlines()), 2)
        self.assertEqual(len((out / "results-vector-only.jsonl").read_text().splitlines()), 1)
        self.assertEqual((out / "driver-output.jsonl").read_text(), self.drv.read_text())
        qrels = self.d / "qrels.json"
        qrels.write_text(json.dumps({"version": "fx", "reviewed_by": "fixture", "questions": {"Q1": {"relevant": {"a": 1}}, "Q2": {"relevant": {"b": 1}}}}))
        s = subprocess.run([sys.executable, str(SCORE), "--qrels", str(qrels), "--results", str(out), "--out", str(self.d / "derived")], capture_output=True, text=True)
        self.assertEqual(s.returncode, 0, s.stderr)
        lines = (self.d / "derived" / "e_per_mode.csv").read_text().splitlines()
        hdr = lines[0].split(",")
        rows = {l.split(",")[1]: l.split(",") for l in lines[1:]}
        g = lambda mode, col: rows[mode][hdr.index(col)]
        self.assertEqual(float(g("graph-only", "recall@1")), 0.5)     # Q1 miss at 1, Q2 hit at 1
        self.assertEqual(float(g("graph-only", "mrr")), 0.75)         # (1/2 + 1) / 2
        self.assertEqual(g("fused", "errors"), "1")                   # Q2 error counted, listed
        self.assertEqual(g("vector-only", "missing"), "1")            # Q2 missing counted, listed

    def test_never_overwrites(self):
        out = self.d / "raw"
        self.assertEqual(self.run_cli(*self.convert_args(out)).returncode, 0)
        r = self.run_cli(*self.convert_args(out))
        self.assertEqual(r.returncode, 2)
        self.assertIn("never overwritten", r.stderr)

    def test_duplicate_pair_refused(self):
        self.drv.write_text(self.drv.read_text() + json.dumps({"question_id": "Q1", "mode": "fused", "ranked": [], "graphRunId": "run:g", "vectorRunId": "run:v", "vectorSourceSha256": VEC["vectors_sha256"]}) + "\n")
        r = self.run_cli(*self.convert_args(self.d / "raw"))
        self.assertEqual(r.returncode, 2)
        self.assertIn("duplicate", r.stderr)
        self.assertFalse((self.d / "raw").exists())

    def test_vector_hash_mismatch_refused(self):
        self.drv.write_text(json.dumps({"question_id": "Q1", "mode": "vector-only", "ranked": [], "graphRunId": "run:g", "vectorRunId": "run:v", "vectorSourceSha256": "00" * 32}) + "\n")
        r = self.run_cli(*self.convert_args(self.d / "raw"))
        self.assertEqual(r.returncode, 2)
        self.assertIn("vectorSourceSha256", r.stderr)

    def _one_row(self, mode, *drop):
        r = {"question_id": "Q1", "mode": mode, "ranked": [], "graphRunId": "run:g", "vectorRunId": "run:v", "vectorSourceSha256": VEC["vectors_sha256"]}
        for k in drop:
            r.pop(k, None)
        self.drv.write_text(json.dumps(r) + "\n")
        return self.run_cli(*self.convert_args(self.d / "raw"))

    def test_missing_vector_hash_refused(self):
        for mode in ("vector-only", "fused"):
            r = self._one_row(mode, "vectorSourceSha256")
            self.assertEqual(r.returncode, 2, mode)
            self.assertIn("vectorSourceSha256 missing", r.stderr)
            self.assertFalse((self.d / "raw").exists())

    def test_missing_graph_run_id_refused(self):
        for mode in offline_e.MODES:
            r = self._one_row(mode, "graphRunId")
            self.assertEqual(r.returncode, 2, mode)
            self.assertIn("graphRunId missing", r.stderr)

    def test_missing_vector_run_id_refused(self):
        for mode in ("vector-only", "fused"):
            r = self._one_row(mode, "vectorRunId")
            self.assertEqual(r.returncode, 2, mode)
            self.assertIn("vectorRunId missing", r.stderr)

    def test_graph_only_needs_no_vector_fields(self):
        r = self._one_row("graph-only", "vectorRunId", "vectorSourceSha256")
        self.assertEqual(r.returncode, 0, r.stderr)

    def _rows_with(self, **over):
        rows = [json.loads(l) for l in self.drv.read_text().splitlines()]
        rows.append({**rows[0], "question_id": "Q2", **over})
        self.drv.write_text("\n".join(json.dumps(r) for r in rows) + "\n")

    def test_two_graph_run_ids_refused(self):
        self.drv.write_text("\n".join(l for l in self.drv.read_text().splitlines() if '"Q1"' in l) + "\n")
        self._rows_with(mode="graph-only", graphRunId="run:other")
        r = self.run_cli(*self.convert_args(self.d / "raw"))
        self.assertEqual(r.returncode, 2)
        self.assertIn("more than one distinct graphRunId", r.stderr)
        self.assertFalse((self.d / "raw").exists())

    def test_two_vector_run_ids_refused(self):
        self.drv.write_text("\n".join(l for l in self.drv.read_text().splitlines() if '"Q1"' in l) + "\n")
        self._rows_with(mode="fused", vectorRunId="run:v2")
        r = self.run_cli(*self.convert_args(self.d / "raw"))
        self.assertEqual(r.returncode, 2)
        self.assertIn("more than one distinct vectorRunId", r.stderr)
        self.assertFalse((self.d / "raw").exists())

    def test_graph_run_dir_required(self):
        args = self.convert_args(self.d / "raw")[:-2]
        r = self.run_cli(*args)
        self.assertEqual(r.returncode, 2)          # argparse refuses
        self.assertFalse((self.d / "raw").exists())

    def test_graph_run_id_mismatch_refused(self):
        (self.grd / "run" / "run-stats.json").write_text(json.dumps({"runId": "run:different"}))
        r = self.run_cli(*self.convert_args(self.d / "raw"))
        self.assertEqual(r.returncode, 2)
        self.assertIn("does not match the local graph run", r.stderr)
        self.assertFalse((self.d / "raw").exists())

    def test_graph_run_stats_missing_refused(self):
        (self.grd / "run" / "run-stats.json").unlink()
        r = self.run_cli(*self.convert_args(self.d / "raw"))
        self.assertEqual(r.returncode, 2)
        self.assertIn("run-stats.json", r.stderr)
        self.assertFalse((self.d / "raw").exists())

    def test_both_ids_recorded(self):
        out = self.d / "raw"
        self.assertEqual(self.run_cli(*self.convert_args(out)).returncode, 0)
        meta = json.loads((out / "METADATA.json").read_text())
        self.assertEqual((meta["graph_run_id"], meta["vector_run_id"]), ("run:g", "run:v"))

    def test_missing_vector_source_refused(self):
        self.vf.unlink()
        r = self.run_cli(*self.convert_args(self.d / "raw"))
        self.assertEqual(r.returncode, 2)
        self.assertIn("descriptor missing", r.stderr)
        self.assertFalse((self.d / "raw").exists())

    def test_check_reports_every_missing_input(self):
        r = self.run_cli("check", "--questions", str(self.d / "nope.json"), "--qrels", str(self.d / "nope-qrels.json"),
                         "--vector-source", str(self.d / "nope-vec.json"), "--graph-run-dir", str(self.d / "nope-run"), "--label", "REAL-DATA")
        self.assertEqual(r.returncode, 2)
        for frag in ("questions: file missing", "qrels: file missing", "descriptor missing", "Spark v2 run directory missing"):
            self.assertIn(frag, r.stdout)

    def test_check_passes_on_complete_fixture(self):
        run = self.d / "run"
        (run / "run").mkdir(parents=True)
        (run / "run" / "run-stats.json").write_text("{}")
        qrels = self.d / "qrels.json"
        qrels.write_text(json.dumps({"version": "fx", "reviewed_by": "fixture", "questions": {"Q1": {"relevant": {"a": 1}}}}))
        r = self.run_cli("check", "--questions", str(self.qf), "--qrels", str(qrels), "--vector-source", str(self.vf), "--graph-run-dir", str(run), "--label", "FIXTURE")
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("0 problem(s)", r.stdout)

    def test_qrels_without_reviewer_flagged(self):
        qs = json.loads(self.qf.read_text())
        self.assertTrue(any("reviewed_by" in p for p in offline_e.check_qrels({"questions": {}}, qs)))


if __name__ == "__main__":
    unittest.main(verbosity=2)
