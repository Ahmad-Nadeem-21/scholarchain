#!/usr/bin/env python3
"""FIXTURE self-test of experiments/E/tools/score_retrieval.py, retrieval_contract.py and run_retrieval.py with hand-computed
values on synthetic data. Not a result. Run: python -m unittest discover -s experiments/E/tests -v
"""
import contextlib
import hashlib
import io
import json
import math
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

TOOLS = Path(__file__).resolve().parents[1] / "tools"
sys.path.insert(0, str(TOOLS))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import retrieval_contract as C  # noqa: E402
import run_retrieval as RR  # noqa: E402
import score_retrieval as S  # noqa: E402


def jl(p: Path, rows):
    p.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8", newline="\n")


def make_labels(d: Path):
    d.mkdir(parents=True)
    Q = [("q1", "A", {"a": 3, "b": 1}), ("q2", "A", {"x": 1}), ("q3", "B", {}), ("q4", "B", {"y": 2, "z": 2})]
    jl(d / "queries.jsonl", [{"query_id": q, "type": t, "text": f"text {q}", "target_index": "researcher-profile-v1", "filters": {"windowKey": None}, "anchors": []} for q, t, _ in Q])
    jl(d / "qrels.jsonl", [{"query_id": q, "relevant": [{"key": k, "grade": g} for k, g in r.items()]} for q, _, r in Q])
    jl(d / "key-index.jsonl", [{"key": k, "index_type": "idx", "entity_id": e, "window_key": w}
                                for k, e, w in [("a", "EA", "w1"), ("a2", "EA", "w2"), ("b", "EB", "w1"), ("x", "EX", "w1"), ("y", "EY", "w1"), ("z", "EZ", "w1"), ("q", "EQ", "w1"), ("zz", "EZZ", "w1")]])
    (d / "manifest.json").write_text(json.dumps({"version": "FIXTURE-v1"}), encoding="utf-8")
    sums = "".join(f"{hashlib.sha256((d / n).read_bytes()).hexdigest()}  {n}\n" for n in ["key-index.jsonl", "manifest.json", "qrels.jsonl", "queries.jsonl"])
    (d / "SHA256SUMS").write_text(sums, encoding="utf-8", newline="\n")


def res(mode, qid, keys, status="ok", lat=10.0, run="r1"):
    emb = None if mode == "graph-only" else {"model_id": "m", "model_version": "1", "dimension": 8, "latency_ms": 1.0}
    return {"schema": C.RESULTS_SCHEMA, "run_id": run, "query_id": qid, "mode": mode, "status": status, "error": "boom" if status == "error" else None,
            "latency_ms": lat, "k": 10, "ranked": [{"rank": i, "key": k, "score": 1.0 / i, "score_kind": "t"} for i, k in enumerate(keys, 1)], "embedding": emb,
            "aws_calls": {"embedding": 0 if emb is None else 1, "query_vectors": 0 if emb is None else 1}, "notes": None}


def make_run(d: Path, run="r1"):
    d.mkdir(parents=True)
    meta = {"schema": C.META_SCHEMA, "run_id": run, "label": "FIXTURE", "labels_version": "FIXTURE-v1", "labels_sha256sums_sha256": "x", "queries_sha256": "x", "k": 10,
            "modes": ["rank-fusion", "vector-only"], "repo_commit": "c", "graph_run_id": "g", "vector_run_id": "v", "indexes": [], "embedding": None, "anchors_used": False,
            "retriever": {"name": "fx"}, "planned_calls": {}, "started_at_utc": "t"}
    (d / "run-meta.json").write_text(json.dumps(meta), encoding="utf-8")
    jl(d / "results-rank-fusion.jsonl", [res("rank-fusion", "q1", ["z", "a", "b"], lat=100), res("rank-fusion", "q2", [], status="error", lat=300),
                                    res("rank-fusion", "q4", ["y", "q", "z"], lat=200)])
    jl(d / "results-vector-only.jsonl", [res("vector-only", "q1", ["a", "b"], lat=50), res("vector-only", "q2", ["x"], lat=60)])  # q4 missing


class Metrics(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.d = Path(self.t.name)
        make_labels(self.d / "labels")
        make_run(self.d / "run")

    def tearDown(self):
        self.t.cleanup()

    def score(self, **kw):
        return S.score(self.d / "labels", self.d / "run", B=kw.pop("B", 200), **kw)

    def pq(self, per_q, mode, qid):
        return next(x for x in per_q if x["mode"] == mode and x["query_id"] == qid)

    def test_hand_computed_values(self):
        per_q, agg, lat, paired, notes = self.score()
        x = self.pq(per_q, "rank-fusion", "q1")        # ranked z,a,b ; relevant a:3 b:1
        self.assertAlmostEqual(x["recall@1"], 0.0)
        self.assertAlmostEqual(x["recall@3"], 1.0)
        self.assertAlmostEqual(x["mrr"], 0.5)
        self.assertAlmostEqual(x["ndcg@3"], (7 / math.log2(3) + 1 / math.log2(4)) / (7 + 1 / math.log2(3)), places=9)
        y = self.pq(per_q, "rank-fusion", "q4")        # ranked y,q,z ; relevant y:2 z:2
        self.assertAlmostEqual(y["recall@1"], 0.5)
        self.assertAlmostEqual(y["recall@3"], 1.0)
        self.assertAlmostEqual(y["mrr"], 1.0)
        self.assertAlmostEqual(y["ndcg@3"], (3 + 3 / 2) / (3 + 3 / math.log2(3)), places=9)
        v = self.pq(per_q, "vector-only", "q1")  # a,b -> perfect
        self.assertAlmostEqual(v["ndcg@3"], 1.0)
        self.assertAlmostEqual(v["mrr"], 1.0)

    def test_errors_missing_exclusions_and_aggregates(self):
        per_q, agg, lat, paired, notes = self.score()
        self.assertEqual(self.pq(per_q, "rank-fusion", "q2")["flag"], "ERROR")
        self.assertEqual(self.pq(per_q, "rank-fusion", "q2")["mrr"], 0.0)
        self.assertEqual(self.pq(per_q, "vector-only", "q4")["flag"], "MISSING")
        self.assertEqual(notes["excluded_no_relevant_item"], ["q3"])
        self.assertEqual(notes["queries_scored"], 3)
        a = next(r for r in agg if r["mode"] == "rank-fusion" and r["type"] == "A")
        self.assertEqual((a["queries"], a["errors"]), (2, 1))
        self.assertAlmostEqual(a["mrr"], 0.25)                    # (0.5 + 0) / 2
        self.assertLessEqual(a["mrr_ci_lo"], a["mrr"])
        self.assertGreaterEqual(a["mrr_ci_hi"], a["mrr"])
        al = next(r for r in agg if r["mode"] == "rank-fusion" and r["type"] == "ALL")
        self.assertEqual(al["queries"], 3)
        lt = next(r for r in lat if r["mode"] == "rank-fusion")
        self.assertEqual((lt["ok_queries"], lt["latency_median_ms"]), (2, 150.0))   # error line excluded from latency
        p = next(r for r in paired if r["type"] == "ALL" and r["metric"] == "mrr")
        self.assertEqual(p["mode_a"], "rank-fusion")
        self.assertAlmostEqual(p["mean_diff_a_minus_b"], (0.5 + 0 + 1.0) / 3 - (1.0 + 1.0 + 0) / 3)

    def test_entity_level_and_loaded_and_keymap(self):
        make_run_entity = self.d / "run2"
        make_run(make_run_entity, "r1")
        jl(make_run_entity / "results-rank-fusion.jsonl", [res("rank-fusion", "q1", ["a2", "a", "b"])])    # a2 is another window of entity EA
        (make_run_entity / "results-vector-only.jsonl").unlink()
        per_q, *_ = S.score(self.d / "labels", make_run_entity, level="key", B=10)
        self.assertEqual(self.pq(per_q, "rank-fusion", "q1")["mrr"], 1 / 2)
        per_q, *_, notes = S.score(self.d / "labels", make_run_entity, level="entity", B=10)
        x = self.pq(per_q, "rank-fusion", "q1")        # entity EA (first rank 1), EB rank 2 (a duplicate entity collapses)
        self.assertEqual((x["mrr"], x["recall@3"]), (1.0, 1.0))
        # not-loaded relevant keys are removed instead of counted as misses
        per_q, *_, notes = S.score(self.d / "labels", make_run_entity, loaded={"a", "x", "y", "z"}, B=10)
        self.assertEqual(notes["relevant_items_removed_as_not_loaded"], {"q1": 1})
        self.assertEqual(self.pq(per_q, "rank-fusion", "q1")["recall@3"], 1.0)    # only a is relevant now, and it is retrieved
        per_q, *_ = S.score(self.d / "labels", make_run_entity, key_map={"a": "A-NEW", "b": "B-NEW"}, B=10)
        self.assertEqual(self.pq(per_q, "rank-fusion", "q1")["recall@3"], 0.0)

    def test_bootstrap_properties(self):
        self.assertEqual(S.bootstrap_ci([0.5] * 12, 300, 1), (0.5, 0.5))
        vals = [0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0, 1.0, 0.0, 0.0]
        lo, hi = S.bootstrap_ci(vals, 500, 7, "t")
        self.assertEqual((lo, hi), S.bootstrap_ci(vals, 500, 7, "t"))      # deterministic
        self.assertLessEqual(lo, 0.5)
        self.assertGreaterEqual(hi, 0.5)
        self.assertLess(lo, hi)
        self.assertEqual(S.paired_ci([0.2, 0.9, 0.4], [0.2, 0.9, 0.4], 100, 1), (0.0, 0.0))
        self.assertTrue(math.isnan(S.bootstrap_ci([], 10, 1)[0]))

    def test_cli_new_dir_only_and_label_tamper(self):
        out = self.d / "derived"
        args = ["--labels-dir", str(self.d / "labels"), "--results-dir", str(self.d / "run"), "--out", str(out), "--bootstrap", "50"]
        self.assertEqual(S.main(args), 0)
        first = {p.name: p.read_bytes() for p in out.iterdir()}
        self.assertEqual(sorted(first), ["e_latency.csv", "e_notes.json", "e_paired.csv", "e_per_mode_type.csv", "e_per_query.csv"])
        self.assertEqual(S.main(args), 2)                                    # existing non-empty out is refused
        self.assertEqual(first, {p.name: p.read_bytes() for p in out.iterdir()})
        self.assertEqual(S.main(args[:5] + [str(self.d / "run" / "derived")]), 2)   # inside the raw directory
        S.main(args[:5] + [str(self.d / "derived2"), "--bootstrap", "50"])
        self.assertEqual(first["e_per_query.csv"], (self.d / "derived2" / "e_per_query.csv").read_bytes())   # reproducible
        (self.d / "labels" / "qrels.jsonl").write_text("{}\n")
        self.assertEqual(S.main(args[:5] + [str(self.d / "derived3")]), 2)   # labels no longer match SHA256SUMS


class ZeroOkAndPairedCounts(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.d = Path(self.t.name)
        make_labels(self.d / "labels")
        make_run(self.d / "run")

    def tearDown(self):
        self.t.cleanup()

    def test_zero_ok_mode_skipped_and_listed_and_not_paired(self):
        run = self.d / "run"
        m = json.loads((run / "run-meta.json").read_text())
        m["modes"] = ["graph-only", "rank-fusion", "vector-only"]
        (run / "run-meta.json").write_text(json.dumps(m))
        jl(run / "results-graph-only.jsonl", [res("graph-only", q, [], status="error") for q in ("q1", "q2", "q4")])   # all error: zero ok
        per_q, agg, lat, paired, notes = S.score(self.d / "labels", run, B=20)
        self.assertEqual(notes["modes"], ["rank-fusion", "vector-only"])
        self.assertIn("NOT EVALUATED", notes["modes_not_evaluated"]["graph-only"])
        self.assertIn("zero ok lines", notes["modes_not_evaluated"]["graph-only"])
        self.assertFalse(any(x["mode"] == "graph-only" for x in per_q + agg + lat))
        self.assertFalse(any("graph-only" in (p["mode_a"], p["mode_b"]) for p in paired))
        self.assertTrue(paired)

    def test_declared_mode_without_file_and_all_modes_zero_ok(self):
        run = self.d / "run"
        m = json.loads((run / "run-meta.json").read_text())
        m["modes"] = ["rank-fusion", "vector-only", "graph-only"]
        (run / "run-meta.json").write_text(json.dumps(m))
        notes = S.score(self.d / "labels", run, B=10)[4]
        self.assertIn("no results file", notes["modes_not_evaluated"]["graph-only"])
        jl(run / "results-rank-fusion.jsonl", [res("rank-fusion", "q1", [], status="error")])
        jl(run / "results-vector-only.jsonl", [res("vector-only", "q1", [], status="abstained")])
        with self.assertRaises(S.ScoreError):
            S.score(self.d / "labels", run, B=10)
        out = self.d / "derived"
        self.assertEqual(S.main(["--labels-dir", str(self.d / "labels"), "--results-dir", str(run), "--out", str(out), "--bootstrap", "10"]), 2)
        self.assertFalse(out.exists())

    def test_paired_rows_carry_error_missing_abstained_counts(self):
        _, _, _, paired, _ = S.score(self.d / "labels", self.d / "run", B=20)
        row = next(p for p in paired if p["type"] == "ALL" and p["metric"] == "mrr")
        self.assertEqual(row["mode_a"], "rank-fusion")
        self.assertEqual(row["queries"], 3)
        # a = rank-fusion: q2 error; b = vector-only: q4 missing
        self.assertEqual((row["errors_a"], row["missing_a"], row["abstained_a"]), (1, 0, 0))
        self.assertEqual((row["errors_b"], row["missing_b"], row["abstained_b"]), (0, 1, 0))
        self.assertTrue(all(k in p for p in paired for k in ("errors_a", "missing_a", "errors_b", "missing_b")))


class Caveats(unittest.TestCase):
    def test_caveat_labels_and_unlisted_label_file(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            make_labels(d / "labels")
            make_run(d / "run")
            m = json.loads((d / "run" / "run-meta.json").read_text())
            m["modes"] = ["rank-fusion", "vector-only", "graph-only"]
            (d / "run" / "run-meta.json").write_text(json.dumps(m))
            jl(d / "run" / "results-graph-only.jsonl", [res("graph-only", "q1", ["a", "b"])])
            _, agg, _, _, notes = S.score(d / "labels", d / "run", B=20)
            self.assertIn("CEILING / ORACLE", notes["caveat"])
            self.assertIn("graph-only replays the label rules", notes["caveat"])
            self.assertIn("EXPLORATORY", notes["caveat"])
            self.assertEqual(notes["mode_labels"]["rank-fusion"], "rank-fusion (exploratory)")
            self.assertEqual(notes["mode_versions"]["rank-fusion"], "rrf-v1")
            self.assertIn("k=60", notes["mode_definitions"]["rank-fusion"])
            self.assertIn("listDepth 50", notes["mode_definitions"]["rank-fusion"])
            self.assertIn("NOT EVALUATED", notes["modes_not_evaluated"]["fused"])
            self.assertIn("NOT EVALUATED", notes["fused_runtime_hypothesis"])
            self.assertTrue(any(r["mode"] == "rank-fusion" and r["mode_label"] == "rank-fusion (exploratory)" for r in agg))
            (d / "labels" / "extra.jsonl").write_text("{}\n")
            with self.assertRaises(S.ScoreError):
                S.verify_labels(d / "labels")


class Contract(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.d = Path(self.t.name)

    def tearDown(self):
        self.t.cleanup()

    def meta(self, **kw):
        m = {"schema": C.META_SCHEMA, "run_id": "r1", "label": "FIXTURE", "labels_version": "v", "labels_sha256sums_sha256": "x", "queries_sha256": "x", "k": 10,
             "modes": list(C.MODES), "repo_commit": "c", "graph_run_id": "g", "vector_run_id": "v", "indexes": [], "embedding": None, "anchors_used": False,
             "retriever": {}, "planned_calls": {}, "started_at_utc": "t"}
        m.update(kw)
        return m

    def test_validator_rejects_bad_lines(self):
        C.validate_result(res("rank-fusion", "q", ["a", "b"]))
        for bad in [dict(res("rank-fusion", "q", ["a"]), mode="nope"), dict(res("rank-fusion", "q", ["a", "a"])), dict(res("rank-fusion", "q", ["a"]), latency_ms=-1),
                    dict(res("rank-fusion", "q", ["a"]), embedding=None), dict(res("graph-only", "q", ["a"]), embedding={"model_id": "m", "model_version": "1", "dimension": 1}),
                    dict(res("rank-fusion", "q", ["a"]), k=0), res("rank-fusion", "q", ["a"], status="error"), dict(res("rank-fusion", "q", [], status="abstained"), ranked=[{"rank": 1, "key": "a", "score": 1, "score_kind": "t"}])]:
            with self.assertRaises(C.ContractError, msg=str(bad)[:80]):
                C.validate_result(bad)
        r = res("rank-fusion", "q", ["a", "b"])
        r["ranked"][1]["rank"] = 3
        with self.assertRaises(C.ContractError):
            C.validate_result(r)
        r = res("rank-fusion", "q", ["a"])
        r["ranked"][0]["score"] = float("nan")
        with self.assertRaises(C.ContractError):
            C.validate_result(r)

    def test_writer_refuses_overwrite_and_duplicates(self):
        out = self.d / "run"
        w = C.RunWriter(out, self.meta())
        w.write(res("graph-only", "q1", ["a"]))
        with self.assertRaises(C.ContractError):
            w.write(res("graph-only", "q1", ["b"]))
        w.close()
        with self.assertRaises(C.ContractError):
            C.RunWriter(out, self.meta())
        with self.assertRaises(C.ContractError):
            C.RunWriter(self.d / "run3", self.meta(label="PRODUCTION"))

    def test_planned_calls(self):
        self.assertEqual(C.MODES, ("graph-only", "vector-only", "rank-fusion"))
        self.assertNotIn("fused", C.MODES)
        p = RR.planned_calls(293, list(C.MODES))
        self.assertEqual((p["embedding_calls_max"], p["embedding_calls_min_if_cached"], p["query_vectors_calls_max"]), (586, 293, 586))
        p2 = RR.planned_calls(293, ["graph-only", "vector-only"])
        self.assertEqual((p2["embedding_calls_max"], p2["embedding_calls_min_if_cached"], p2["query_vectors_calls_max"]), (293, 293, 293))
        self.assertEqual(RR.planned_calls(10, ["graph-only"])["embedding_calls_max"], 0)


    def test_notes_must_be_object_or_null_and_rank_fusion_mode(self):
        C.validate_result(dict(res("rank-fusion", "q", ["a"]), notes={"plan": "scripted"}))
        C.validate_result(dict(res("rank-fusion", "q", ["a"]), notes=None))
        with self.assertRaises(C.ContractError):
            C.validate_result(dict(res("rank-fusion", "q", ["a"]), notes="a string"))
        with self.assertRaises(C.ContractError):
            C.validate_result(dict(res("rank-fusion", "q", ["a"]), embedding=None))       # rank-fusion ok line needs the embedding provenance
        with self.assertRaises(C.ContractError):
            C.validate_result(res("rrf", "q", ["a"]))

    def test_fused_is_not_a_valid_mode(self):
        fused_ok = dict(res("rank-fusion", "q", ["a"]), mode="fused")      # an ok line claiming the runtime mode
        with self.assertRaisesRegex(C.ContractError, "NOT EVALUATED"):
            C.validate_result(fused_ok)
        with self.assertRaisesRegex(C.ContractError, "NOT EVALUATED"):
            C.validate_result(dict(res("graph-only", "q", [], status="error"), mode="fused"))
        with self.assertRaisesRegex(C.ContractError, "NOT EVALUATED"):
            C.validate_meta(self.meta(modes=["graph-only", "fused"]))
        w = C.RunWriter(self.d / "runf", self.meta(modes=["graph-only"]))
        with self.assertRaises(C.ContractError):
            w.write(fused_ok)
        w.close()


class Runner(unittest.TestCase):
    def setUp(self):
        self.t = tempfile.TemporaryDirectory()
        self.d = Path(self.t.name)
        make_labels(self.d / "labels")
        sys.modules["fx_retr"] = type(sys)("fx_retr")

        class Ok:
            def meta(self):
                return {"name": "fx", "version": "1", "cloud": False, "anchors_used": True, "indexes": ["i"], "embedding": {"model_id": "m", "model_version": "1", "dimension": 8}}

            def retrieve(self, q, mode, k):
                emb = None if mode == "graph-only" else {"model_id": "m", "model_version": "1", "dimension": 8, "latency_ms": 1.0}
                return {"ranked": [{"key": "a", "score": 0.9, "score_kind": "fixture"}][:k], "embedding": emb,
                        "aws_calls": {"embedding": 0 if emb is None else 1, "query_vectors": 0 if emb is None else 1}}

        class Cloud(Ok):
            def meta(self):
                return dict(super().meta(), cloud=True)

        class Boom(Ok):
            def retrieve(self, q, mode, k):
                raise RuntimeError("down")

        sys.modules["fx_retr"].Ok, sys.modules["fx_retr"].Cloud, sys.modules["fx_retr"].Boom = Ok, Cloud, Boom

    def tearDown(self):
        self.t.cleanup()
        sys.modules.pop("fx_retr", None)

    def args(self, cls, out, *extra):
        return ["--queries", str(self.d / "labels/queries.jsonl"), "--labels-dir", str(self.d / "labels"), "--retriever", f"fx_retr:{cls}",
                "--graph-run-id", "g", "--vector-run-id", "v", "--out", str(self.d / out), "--label", "FIXTURE", *extra]

    def test_run_writes_contract_files_and_scores(self):
        self.assertEqual(RR.main(self.args("Ok", "run-a")), 0)
        run = self.d / "run-a"
        self.assertEqual(sorted(p.name for p in run.iterdir()), ["results-graph-only.jsonl", "results-rank-fusion.jsonl", "results-vector-only.jsonl", "run-end.json", "run-meta.json"])
        self.assertEqual(len(C.read_jsonl(run / "results-rank-fusion.jsonl")), 4)
        m = json.loads((run / "run-meta.json").read_text())
        self.assertEqual((m["run_id"], m["anchors_used"], m["planned_calls"]["embedding_calls_max"]), ("run-a", True, 8))
        self.assertEqual(m["modes"], ["graph-only", "vector-only", "rank-fusion"])        # fused is not in the default modes
        self.assertIn("NOT EVALUATED", m["modes_not_evaluated"]["fused"])
        self.assertEqual(m["mode_versions"]["rank-fusion"], "rrf-v1")
        self.assertEqual(S.main(["--labels-dir", str(self.d / "labels"), "--results-dir", str(run), "--out", str(self.d / "derived"), "--bootstrap", "20"]), 0)
        self.assertEqual(RR.main(self.args("Ok", "run-a")), 2)       # existing run dir: refused, raw never overwritten

    def test_fused_refused_with_reason_and_not_default(self):
        buf = io.StringIO()
        with contextlib.redirect_stderr(buf):
            self.assertEqual(RR.main(self.args("Ok", "run-f", "--modes", "graph-only", "fused")), 2)
        self.assertIn("NOT EVALUATED", buf.getvalue())
        self.assertIn("offline adapters", buf.getvalue())
        self.assertFalse((self.d / "run-f").exists())          # nothing written
        self.assertEqual(RR.main(self.args("Ok", "run-f", "--modes", "fused", "--dry-run")), 2)

    def test_run_meta_records_profile_name_and_least_privilege_false(self):
        with mock.patch.dict(os.environ, {"AWS_PROFILE": "scholarchain", "AWS_SECRET_ACCESS_KEY": "SECRET-DO-NOT-RECORD"}):
            self.assertEqual(RR.main(self.args("Ok", "run-p", "--modes", "graph-only")), 0)
        txt = (self.d / "run-p/run-meta.json").read_text()
        m = json.loads(txt)
        self.assertEqual((m["aws_profile"], m["least_privilege"]), ("scholarchain", False))
        self.assertIn("no least-privilege profile exists", m["least_privilege_note"])
        self.assertIn("limitations.md", m["least_privilege_note"])
        self.assertNotIn("SECRET-DO-NOT-RECORD", txt)
        env = {k: v for k, v in os.environ.items() if k != "AWS_PROFILE"}
        with mock.patch.dict(os.environ, env, clear=True):
            self.assertEqual(RR.main(self.args("Ok", "run-q", "--modes", "graph-only")), 0)
        m = json.loads((self.d / "run-q/run-meta.json").read_text())
        self.assertEqual((m["aws_profile"], m["least_privilege"]), (None, False))

    def test_cloud_needs_approval_dry_run_and_error_lines_kept(self):
        self.assertEqual(RR.main(self.args("Cloud", "run-b")), 2)
        self.assertFalse((self.d / "run-b").exists())
        self.assertEqual(RR.main(self.args("Cloud", "run-b", "--dry-run")), 0)
        self.assertFalse((self.d / "run-b").exists())
        self.assertEqual(RR.main(self.args("Cloud", "run-b", "--approved-by", "D-fixture")), 0)
        self.assertEqual(json.loads((self.d / "run-b/run-meta.json").read_text())["approved_by"], "D-fixture")
        self.assertEqual(RR.main(self.args("Boom", "run-c", "--modes", "rank-fusion")), 0)       # 4 queries: no stop (needs 15 calls)
        rows = C.read_jsonl(self.d / "run-c/results-rank-fusion.jsonl")
        self.assertEqual([r["status"] for r in rows], ["error"] * 4)
        self.assertTrue(all("RuntimeError" in r["error"] for r in rows))


if __name__ == "__main__":
    unittest.main()
