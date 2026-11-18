#!/usr/bin/env python3
"""FIXTURE self-test of load-tests/query_load.py against a local stub server (no network beyond
127.0.0.1, no AWS). Nothing here is a result.

Run: python load-tests/tests/test_query_load.py
"""
import json
import os
import re
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parent))
import query_load  # noqa: E402
from stub_server import TOKEN, make_server  # noqa: E402

ROOT = HERE.parents[1]


def write_plan(d: Path, qs, **over):
    q = d / "q.json"
    q.write_text(json.dumps(qs), encoding="utf-8")
    plan = {"levels": [1, 3], "requests_per_level": 6, "mode": "sync", "questions_file": str(q), "request_timeout_s": 5,
            "poll": {"interval_s": 0.01, "max_wait_s": 5}, "pause_between_levels_s": 0,
            "llm_cost_per_call_usd_estimate": 0.0, "llm_spend_cap_usd": 1.0,
            "stop": {"max_error_rate": 0.2, "min_requests_before_error_check": 4}}
    plan.update(over)
    p = d / "plan.json"
    p.write_text(json.dumps(plan), encoding="utf-8")
    return p


def run(cmd, plan, out, extra=()):
    return query_load.main([cmd, "--plan", str(plan), "--out", str(out), "--label", "FIXTURE", *extra])


def lines(out):
    return [json.loads(x) for x in (Path(out) / "requests.jsonl").read_text(encoding="utf-8").splitlines()]


class QueryLoad(unittest.TestCase):
    def setUp(self):
        self.srv = make_server()
        host, port = self.srv.server_address
        os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
        os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN

    def tearDown(self):
        self.srv.shutdown()

    def test_run_levels_records_and_no_secrets(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            plan = write_plan(d, [{"id": "a", "question": "hello"}, {"id": "s", "question": "SLOW"}, {"id": "x", "question": "ABSTAIN"}])
            self.assertEqual(run("run", plan, d / "out"), 0)
            recs = lines(d / "out")
            self.assertEqual(len(recs), 12)
            self.assertEqual({r["level"] for r in recs}, {1, 3})
            self.assertTrue(all(r["ok"] for r in recs))
            slow = [r for r in recs if r["question_id"] == "s"]
            self.assertTrue(slow and all(r["first_status"] == 202 and r["polls"] >= 1 and r["final_status"] == 200 for r in slow))
            self.assertTrue(any(r.get("abstention_reason_code") == "NO_EVIDENCE" for r in recs))
            self.assertTrue(all(r["response_trace_id"] == r["sent_trace_id"] and r["response_request_id"] == r["sent_request_id"] for r in recs))
            text = (d / "out" / "requests.jsonl").read_text() + (d / "out" / "run-meta.json").read_text()
            self.assertNotIn(TOKEN, text)
            self.assertNotIn(os.environ["SCHOLARCHAIN_API_URL"], text)
            self.assertEqual(len({r["idempotency_key_sha256_12"] for r in recs}), 12)  # one key per request
            meta = json.loads((d / "out" / "run-meta.json").read_text())
            self.assertEqual(meta["levels_completed"], [1, 3])
            self.assertIsNone(meta["abort_reason"])

    def test_refuses_over_hard_maxima(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            qs = [{"id": "a", "question": "hello"}]
            self.assertEqual(run("run", write_plan(d, qs, levels=[1, 26]), d / "o1"), 2)
            self.assertEqual(run("run", write_plan(d, qs, requests_per_level=51), d / "o2"), 2)
            self.assertEqual(self.srv.state["hits"], 0)

    def test_does_not_overwrite_raw(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            plan = write_plan(d, [{"id": "a", "question": "hello"}])
            self.assertEqual(run("run", plan, d / "out"), 0)
            self.assertEqual(run("run", plan, d / "out"), 2)

    def test_missing_env_refused(self):
        os.environ.pop("SCHOLARCHAIN_API_TOKEN")
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            self.assertEqual(run("run", write_plan(d, [{"id": "a", "question": "q"}]), d / "o"), 2)

    def test_replay(self):
        with tempfile.TemporaryDirectory() as t:
            d = Path(t)
            plan = write_plan(d, [{"id": "a", "question": "hello"}, {"id": "b", "question": "again"}])
            self.assertEqual(run("replay", plan, d / "out", ["--count", "2"]), 0)
            recs = lines(d / "out")
            self.assertEqual([r["kind"] for r in recs], ["replay-first", "replay-second"] * 2)
            self.assertTrue(all(r["replay_header"] == "true" for r in recs if r["kind"] == "replay-second"))
            self.assertTrue(all(r["replay_header"] is None for r in recs if r["kind"] == "replay-first"))
            self.assertEqual(self.srv.state["hits"], 4)


class QueryLoadFailures(unittest.TestCase):
    def test_aborts_on_error_rate_and_keeps_output(self):
        srv = make_server(mode="fail")
        try:
            host, port = srv.server_address
            os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
            os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[1], requests_per_level=50)
                self.assertEqual(run("run", plan, d / "out"), 4)
                recs = lines(d / "out")
                self.assertTrue(0 < len(recs) < 50)           # stopped early, failures kept
                self.assertTrue(all(not r["ok"] for r in recs))
                meta = json.loads((d / "out" / "run-meta.json").read_text())
                self.assertTrue(meta["abort_reason"])
        finally:
            srv.shutdown()

    def test_aborts_on_llm_spend_cap(self):
        srv = make_server()
        try:
            host, port = srv.server_address
            os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
            os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[1], requests_per_level=20,
                                  llm_cost_per_call_usd_estimate=0.1, llm_spend_cap_usd=0.5)
                self.assertEqual(run("run", plan, d / "out"), 4)
                self.assertEqual(len(lines(d / "out")), 5)
        finally:
            srv.shutdown()


class LlmCapAndThrottle(unittest.TestCase):
    def _srv(self, **kw):
        srv = make_server(**kw)
        host, port = srv.server_address
        os.environ["SCHOLARCHAIN_API_URL"] = f"http://{host}:{port}"
        os.environ["SCHOLARCHAIN_API_TOKEN"] = TOKEN
        return srv

    def test_limits_formula(self):
        base = {"levels": [1, 5, 10, 25]}
        self.assertIsNone(query_load.llm_limits({**base, "bedrock_rpm_quota": "TBD-human"})["cap"])
        # 0.8 * 600 * 4.5 / (60 * 3) = 12
        lim = query_load.llm_limits({**base, "bedrock_rpm_quota": 600})
        self.assertEqual(lim["derived_cap"], 12)
        self.assertEqual([x["effective_inflight"] for x in lim["levels"]], [1, 5, 10, 12])
        self.assertEqual([x["quota_bound"] for x in lim["levels"]], [False, False, False, True])  # 25*3*60/4.5 = 1000 > 600
        self.assertEqual(lim["levels"][3]["required_rpm_uncapped"], 1000.0)
        # spike 7: about 60 calls/min gives floor(0.8*60*4.5/180) = 1, minimum 1
        self.assertEqual(query_load.llm_limits({**base, "bedrock_rpm_quota": 60})["cap"], 1)
        self.assertEqual(lim["max_query_starts_per_min"], 160)   # floor(0.8 * 600 / 3)
        # an explicit cap overrides the derived one
        self.assertEqual(query_load.llm_limits({**base, "bedrock_rpm_quota": 600, "max_inflight_llm": 5})["cap"], 5)
        # a plan whose implied call rate exceeds the quota is refused (starts 300/min x 3 calls = 900 > 600)
        with self.assertRaises(query_load.PlanError):
            query_load.llm_limits({**base, "bedrock_rpm_quota": 600, "max_inflight_llm": 25, "max_query_starts_per_min": 300})
        with self.assertRaises(query_load.PlanError):
            query_load.llm_limits({**base, "bedrock_rpm_quota": 2})   # cannot afford one query a minute
        with self.assertRaises(query_load.PlanError):
            query_load.llm_limits({**base, "bedrock_rpm_quota": -1})
        with self.assertRaises(query_load.PlanError):
            query_load.llm_limits({**base, "max_inflight_llm": 26})

    def test_nova_20_rpm_quota_cap_one_and_five_starts_per_minute(self):
        plan = json.loads((ROOT / "load-tests" / "plans" / "D-plan.json").read_text())
        lim = query_load.llm_limits(plan)
        self.assertEqual((lim["bedrock_rpm_quota"], lim["derived_cap"], lim["max_query_starts_per_min"]), (20.0, 1, 5))
        # one in-flight query alone would be about 40 calls/min (twice the quota); pacing holds it to 5 x 3 = 15
        self.assertEqual(lim["levels"][-1]["implied_rpm_capped"], 40.0)
        self.assertEqual(lim["implied_model_calls_per_min"], 15.0)
        self.assertTrue(all(x["expected_queries_per_min"] == 5 for x in lim["levels"] if x["level"] >= 1))
        self.assertTrue(all(x["quota_bound"] for x in lim["levels"][1:]))
        # an explicit starts rate above the quota is refused
        with self.assertRaises(query_load.PlanError):
            query_load.llm_limits({**plan, "max_query_starts_per_min": 8})

    def test_real_data_refuses_plan_above_quota(self):
        srv = self._srv()
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "q"}], bedrock_rpm_quota=20, max_query_starts_per_min=10)
                rc = query_load.main(["run", "--plan", str(plan), "--out", str(d / "o"), "--label", "REAL-DATA"])
                self.assertEqual(rc, 2)
                self.assertEqual(srv.state["hits"], 0)
        finally:
            srv.shutdown()

    def test_pacing_spaces_starts_across_clients_and_records_wait(self):
        srv = self._srv()
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                # 300 starts/min = one start per 0.2 s, 4 clients, 8 requests
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[4], requests_per_level=8, max_query_starts_per_min=300)
                self.assertEqual(run("run", plan, d / "out"), 0)
                recs = lines(d / "out")
                from datetime import datetime
                ts = sorted(datetime.strptime(r["start_utc"], "%Y-%m-%dT%H:%M:%S.%fZ").timestamp() for r in recs)
                gaps = [b - a for a, b in zip(ts, ts[1:])]
                self.assertGreaterEqual(min(gaps), 0.15)
                self.assertGreater(max(r["paced_wait_ms"] for r in recs), 500)
                self.assertTrue(all("paced_wait_ms" in r and "cap_wait_ms" in r for r in recs))
                self.assertLess(max(r["total_ms"] for r in recs), 500)     # latency excludes the paced wait
                st = json.loads((d / "out" / "run-meta.json").read_text())["level_stats"]["4"]
                self.assertEqual(st["max_query_starts_per_min"], 300)
        finally:
            srv.shutdown()

    def test_no_pause_after_last_level(self):
        import time
        srv = self._srv()
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[1, 1, 1], requests_per_level=1, pause_between_levels_s=1)
                t0 = time.monotonic()
                self.assertEqual(run("run", plan, d / "out"), 0)
                el = time.monotonic() - t0
                self.assertGreaterEqual(el, 2.0)    # two pauses between three levels
                self.assertLess(el, 2.9)            # but none after the last level
        finally:
            srv.shutdown()

    def test_request_timeout_must_exceed_model_deadlines(self):
        base = {"levels": [1], "requests_per_level": 1}
        with tempfile.TemporaryDirectory() as t:
            p = Path(t) / "p.json"
            p.write_text(json.dumps({**base, "request_timeout_s": 60, "planner_deadline_s": 30, "synthesis_deadline_s": 30}))
            with self.assertRaises(query_load.PlanError):
                query_load.load_plan(p)
            p.write_text(json.dumps({**base, "request_timeout_s": 90, "planner_deadline_s": 30, "synthesis_deadline_s": 30}))
            query_load.load_plan(p)
        plan = json.loads((ROOT / "load-tests" / "plans" / "D-plan.json").read_text())
        self.assertGreater(plan["request_timeout_s"], plan["planner_deadline_s"] + plan["synthesis_deadline_s"])

    def test_real_data_refused_without_quota_or_cap(self):
        srv = self._srv()
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "q"}])
                rc = query_load.main(["run", "--plan", str(plan), "--out", str(d / "o"), "--label", "REAL-DATA"])
                self.assertEqual(rc, 2)
                self.assertEqual(srv.state["hits"], 0)
        finally:
            srv.shutdown()

    def test_inflight_cap_enforced(self):
        srv = self._srv(delay_s=0.05)
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[6], requests_per_level=12, max_inflight_llm=2)
                self.assertEqual(run("run", plan, d / "out"), 0)
                self.assertEqual(srv.state["max_inflight"], 2)
                meta = json.loads((d / "out" / "run-meta.json").read_text())
                st = meta["level_stats"]["6"]
                self.assertEqual((st["max_inflight_observed"], st["inflight_cap_effective"]), (2, 2))
                self.assertEqual(meta["llm_limits"]["cap"], 2)
                self.assertTrue(any(r["cap_wait_ms"] > 0 for r in lines(d / "out")))
        finally:
            srv.shutdown()

    def test_no_cap_allows_full_concurrency(self):
        srv = self._srv(delay_s=0.1)
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[4], requests_per_level=8)
                self.assertEqual(run("run", plan, d / "out"), 0)
                self.assertGreater(srv.state["max_inflight"], 2)
        finally:
            srv.shutdown()

    def test_http_429_is_measured_not_an_error(self):
        srv = self._srv(throttle_every=2, throttle_as="429")      # 50 percent throttled, above the 20 percent error stop
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[1], requests_per_level=12)
                self.assertEqual(run("run", plan, d / "out"), 0)   # no abort
                recs = lines(d / "out")
                thr = [r for r in recs if r["throttled"]]
                self.assertEqual(len(recs), 12)
                self.assertEqual(len(thr), 6)
                self.assertTrue(all(r["throttle_class"] == "http_status" and r["final_status"] == 429 and not r["ok"] for r in thr))
                st = json.loads((d / "out" / "run-meta.json").read_text())["level_stats"]["1"]
                self.assertEqual((st["throttled"], st["throttle_rate"], st["non_throttle_errors"]), (6, 0.5, 0))
        finally:
            srv.shutdown()

    def test_abstention_planner_model_failed_is_throttle_class(self):
        srv = self._srv(throttle_every=3, throttle_as="abstain")
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[1], requests_per_level=9)
                self.assertEqual(run("run", plan, d / "out"), 0)
                thr = [r for r in lines(d / "out") if r["throttled"]]
                self.assertEqual(len(thr), 3)
                self.assertTrue(all(r["throttle_class"] == "abstention_reason" and r["ok"] for r in thr))
        finally:
            srv.shutdown()

    def test_custom_throttle_set_and_non_throttle_errors_still_stop(self):
        srv = self._srv(mode="fail")   # 503 on every query
        try:
            with tempfile.TemporaryDirectory() as t:
                d = Path(t)
                # 503 not in the configured throttle set: it is an error and the error-rate stop fires
                plan = write_plan(d, [{"id": "a", "question": "hello"}], levels=[1], requests_per_level=50, throttle_statuses=[429])
                self.assertEqual(run("run", plan, d / "o1"), 4)
                m = json.loads((d / "o1" / "run-meta.json").read_text())
                self.assertIn("error rate", m["abort_reason"][0])
                self.assertEqual(m["level_stats"]["1"]["throttled"], 0)
                # default set includes 503: not an error, but the throttle-rate ceiling stops a pure outage
                plan2 = write_plan(d, [{"id": "a", "question": "hello"}], levels=[1], requests_per_level=50)
                self.assertEqual(run("run", plan2, d / "o2"), 4)
                m2 = json.loads((d / "o2" / "run-meta.json").read_text())
                self.assertIn("throttle rate", m2["abort_reason"][0])
                self.assertTrue(all(r["throttled"] for r in lines(d / "o2")))
        finally:
            srv.shutdown()


class ManifestAgreement(unittest.TestCase):
    def test_plan_matches_D_manifest(self):
        plan = json.loads((ROOT / "load-tests" / "plans" / "D-plan.json").read_text())
        manifest = (ROOT / "experiments" / "D" / "manifest.yaml").read_text(encoding="utf-8")
        lv = re.search(r"^\s*levels: \[([0-9, ]+)\]", manifest, re.M)
        n = re.search(r"^\s*requests_per_level: (\d+)", manifest, re.M)
        self.assertIsNotNone(lv, "manifest must state 'levels: [..]'")
        self.assertEqual([int(x) for x in lv.group(1).split(",")], plan["levels"])
        self.assertEqual(int(n.group(1)), plan["requests_per_level"])
        self.assertLessEqual(max(plan["levels"]), query_load.HARD_MAX_CONCURRENCY)
        self.assertEqual(query_load.llm_limits(plan)["max_query_starts_per_min"], 5)
        self.assertRegex(manifest, r"(?m)^\s*max_query_starts_per_min_derived: 5\b")
        for key in ("bedrock_rpm_quota", "llm_calls_per_query", "mean_query_latency_s", "quota_utilisation"):
            m = re.search(r"^\s*" + key + r": (\S+)", manifest, re.M)
            self.assertIsNotNone(m, f"manifest must state {key}")
            v = m.group(1).strip('",')
            pv = plan[key]
            self.assertEqual(v, pv if isinstance(pv, str) else str(pv), key)
        query_load.llm_limits(plan)


if __name__ == "__main__":
    unittest.main()
