#!/usr/bin/env python3
"""Experiment D load generator (experiment-engineer). Standard library only.

Closed-loop, bounded: for each concurrency level of the plan, N worker threads send POST /v1/query
back to back until the level's request budget is used up. Every request has its own Idempotency-Key.
A 202 reply (job accepted) is followed by polling GET /v1/jobs/{jobId}/result until 200, the poll
budget, or a hard error; the request latency is the time to the FINAL answer, and the first reply's
latency is recorded as well.

The target is never in the plan: the API URL and the bearer token come from environment variables at
run time (SCHOLARCHAIN_API_URL, SCHOLARCHAIN_API_TOKEN). Neither is written to any output. The
Idempotency-Key is not written either (it is the secret half of a session identity, services
Observability); a 12-hex-character SHA-256 prefix is recorded instead.

Usage:
  python load-tests/query_load.py run    --plan load-tests/plans/D-plan.json --out experiments/D/raw/<session>/load --label REAL-DATA
  python load-tests/query_load.py replay --plan load-tests/plans/D-plan.json --out experiments/F/raw/<session>/replay --label REAL-DATA --count 3

LLM concurrency cap and throttles (exp-x4): every query is LLM-bearing (about 3 model calls). The number of
requests in flight is capped at max_inflight_llm (plan), or, when the plan gives the Bedrock request quota
bedrock_rpm_quota (human, Service Quotas), at
    floor(quota_utilisation * bedrock_rpm_quota * mean_query_latency_s / (60 * llm_calls_per_query))   (minimum 1)
i.e. client concurrency x calls per query / mean query latency must stay at or below quota_utilisation x quota.
A concurrency cap alone cannot keep a low quota: one in-flight query of about 3 calls per 4.5 s is about 40 calls/min.
So query STARTS are also paced across all clients (fixed inter-arrival, 60 / max_query_starts_per_min seconds):
    max_query_starts_per_min = floor(quota_utilisation * bedrock_rpm_quota / llm_calls_per_query)   (20 rpm -> 5)
paced_wait_ms is recorded per request, separately from cap_wait_ms and from latency (total_ms excludes both).
A plan whose implied model call rate, min(cap * calls * 60 / latency, starts_per_min * calls), exceeds the quota is refused.
Clients above the cap wait client-side (cap_wait_ms is recorded; total_ms excludes the wait). With no quota and
no explicit cap, a REAL-DATA run is refused (exit 2). The hard ceiling of 25 clients is unchanged.
Throttle attribution (storage-engineer s5): the deployed api exposes no throttle counter. A 429/503 status is a throttle.
PLANNER_MODEL_FAILED (error code or abstention reasonCode) is only a throttle CANDIDATE here; experiments/D/tools/analyze_d.py
confirms it per level against the CloudWatch AWS/Bedrock InvocationThrottles sum of the level window and counts it as an error
when that sum is 0. The live error stop treats candidates as throttles (the throttle-rate stop bounds them).
A request classified as throttled (HTTP status in throttle_statuses, error code in throttle_error_codes, or
abstention reasonCode in throttle_reason_codes) gets throttled=true and throttle_class; it is a measured result
(throttle count and rate per level in run-meta.json), is not counted by the error-rate stop rule, and is kept.
A separate stop (stop.max_throttle_rate, default 0.8) prevents an outage that answers 503 from running on.

Raw output (created exclusively, never overwritten; the directory must be new or empty):
  requests.jsonl   one JSON object per request attempt (UTC timestamps, status, latencies, IDs)
  run-meta.json    label, plan sha256, command line (no secrets), start/end UTC, levels run, abort reason
Exit codes: 0 completed; 2 usage, plan or environment error; 4 aborted by a stop condition (output kept).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import secrets
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

HARD_MAX_CONCURRENCY = 25       # D-01 decision 11
HARD_MAX_REQUESTS_PER_LEVEL = 50
LABELS = ("REAL-DATA", "FIXTURE")
DEFAULT_THROTTLE_STATUSES = (429, 503)
# TBD-storage-engineer: confirm the exact code. PLANNER_MODEL_FAILED after ThrottlingException 429 is the code seen in spike 7;
# it can also mean a non-throttle model failure, so throttle_class separates it from an HTTP-level throttle.
DEFAULT_THROTTLE_ERROR_CODES = ("PLANNER_MODEL_FAILED",)
DEFAULT_THROTTLE_REASON_CODES = ("PLANNER_MODEL_FAILED",)


def utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


class PlanError(ValueError):
    pass


def load_plan(path: Path) -> tuple[dict, str]:
    raw = path.read_bytes()
    plan = json.loads(raw)
    levels = plan.get("levels")
    if not isinstance(levels, list) or not levels or not all(isinstance(x, int) and x >= 1 for x in levels):
        raise PlanError("plan.levels must be a non-empty list of positive integers")
    if max(levels) > HARD_MAX_CONCURRENCY:
        raise PlanError(f"plan.levels exceeds the hard maximum concurrency {HARD_MAX_CONCURRENCY}")
    n = plan.get("requests_per_level")
    if not isinstance(n, int) or n < 1 or n > HARD_MAX_REQUESTS_PER_LEVEL:
        raise PlanError(f"plan.requests_per_level must be 1..{HARD_MAX_REQUESTS_PER_LEVEL}")
    for k in ("hard_max_concurrency", "hard_max_requests_per_level"):
        if k in plan and plan[k] > (HARD_MAX_CONCURRENCY if "concurrency" in k else HARD_MAX_REQUESTS_PER_LEVEL):
            raise PlanError(f"plan.{k} is above the hard maximum")
    stop = plan.get("stop", {})
    if not (0 < stop.get("max_error_rate", 0.2) <= 1):
        raise PlanError("plan.stop.max_error_rate must be in (0,1]")
    if plan.get("mode", "sync") not in ("sync", "async"):
        raise PlanError("plan.mode must be sync or async")
    if not (0 < stop.get("max_throttle_rate", 0.8) <= 1):
        raise PlanError("plan.stop.max_throttle_rate must be in (0,1]")
    llm_limits(plan)   # validates the quota fields
    # storage-engineer s5: per-call backoff 0.5-1, 1-2, 2-4, 4-8 s (capped), wait cap 10 s, planner deadline 30 s. A client
    # timeout below the worst-case model wait would turn a slow throttled query into a client error.
    worst = _num(plan, "planner_deadline_s", 30) + _num(plan, "synthesis_deadline_s", 30)
    if "request_timeout_s" in plan and _num(plan, "request_timeout_s", 60) <= worst and "planner_deadline_s" in plan:
        raise PlanError(f"plan.request_timeout_s must exceed planner_deadline_s + synthesis_deadline_s ({worst:g} s)")
    return plan, sha256_bytes(raw)


def _num(plan: dict, key: str, default: float) -> float:
    v = plan.get(key, default)
    if isinstance(v, bool) or not isinstance(v, (int, float)) or v <= 0:
        raise PlanError(f"plan.{key} must be a positive number")
    return float(v)


def llm_limits(plan: dict) -> dict:
    """Derive and validate the LLM in-flight cap from the Bedrock request quota.

    required_rpm(level) = level * llm_calls_per_query * 60 / mean_query_latency_s   (closed loop: one query in
    flight per client, so the model call rate is clients * calls per query / query latency).
    derived cap = max(1, floor(quota_utilisation * quota * mean_query_latency_s / (60 * calls))).
    bedrock_rpm_quota is a positive number, or null / a "TBD-..." string while the human has not reported it."""
    q = plan.get("bedrock_rpm_quota")
    if q is None or (isinstance(q, str) and q.startswith("TBD")):
        quota = None
    elif isinstance(q, bool) or not isinstance(q, (int, float)) or q <= 0:
        raise PlanError("plan.bedrock_rpm_quota must be a positive number, null or a TBD-* string")
    else:
        quota = float(q)
    calls = _num(plan, "llm_calls_per_query", 3)
    lat = _num(plan, "mean_query_latency_s", 4.5)
    util = _num(plan, "quota_utilisation", 0.8)
    if util > 1:
        raise PlanError("plan.quota_utilisation must be at most 1")
    explicit = plan.get("max_inflight_llm")
    if explicit is not None and (not isinstance(explicit, int) or isinstance(explicit, bool) or not 1 <= explicit <= HARD_MAX_CONCURRENCY):
        raise PlanError(f"plan.max_inflight_llm must be an integer 1..{HARD_MAX_CONCURRENCY}")
    derived = max(1, math.floor(util * quota * lat / (60 * calls))) if quota else None
    cap = explicit if explicit is not None else derived
    explicit_starts = plan.get("max_query_starts_per_min")
    if explicit_starts is not None and (isinstance(explicit_starts, bool) or not isinstance(explicit_starts, (int, float)) or explicit_starts <= 0):
        raise PlanError("plan.max_query_starts_per_min must be a positive number or null")
    derived_starts = math.floor(util * quota / calls) if quota else None
    if quota and derived_starts < 1 and explicit_starts is None:
        raise PlanError(f"bedrock_rpm_quota {quota:g} is too low for even one query per minute at {calls:g} calls and utilisation {util:g}")
    starts = explicit_starts if explicit_starts is not None else derived_starts
    cap_rpm = cap * calls * 60 / lat if cap else None
    pace_rpm = starts * calls if starts else None
    implied = min(x for x in (cap_rpm, pace_rpm) if x is not None) if (cap_rpm or pace_rpm) else None
    if quota and implied is not None and implied > quota + 1e-9:
        raise PlanError(f"plan implies {implied:.0f} model calls/min (cap {cap}, starts/min {starts}), above bedrock_rpm_quota {quota:g}")
    levels = []
    for lv in plan["levels"]:
        req = lv * calls * 60 / lat
        eff = min(lv, cap) if cap else lv
        lv_cap_q = eff * 60 / lat                          # queries/min the in-flight limit alone would allow
        qpm = min(lv_cap_q, starts) if starts else lv_cap_q
        levels.append({"level": lv, "required_rpm_uncapped": round(req, 1),
                       "quota_bound": bool(quota and req > quota), "effective_inflight": eff,
                       "implied_rpm_capped": round(eff * calls * 60 / lat, 1),
                       "expected_queries_per_min": round(qpm, 2), "implied_rpm_paced": round(qpm * calls, 1)})
    return {"bedrock_rpm_quota": quota, "llm_calls_per_query": calls, "mean_query_latency_s": lat, "quota_utilisation": util,
            "derived_cap": derived, "explicit_cap": explicit, "cap": cap,
            "derived_max_query_starts_per_min": derived_starts, "max_query_starts_per_min": starts,
            "implied_model_calls_per_min": round(implied, 1) if implied is not None else None, "levels": levels}


class Pacer:
    """Fixed inter-arrival pacing of query starts across all clients. wait() returns the paced wait in ms,
    or None if the run was aborted while waiting."""

    def __init__(self, per_min):
        self.interval = 60.0 / per_min if per_min else 0.0
        self.lock = threading.Lock()
        self.next = 0.0

    def wait(self, abort: threading.Event):
        if not self.interval:
            return 0.0
        with self.lock:
            now = time.monotonic()
            slot = max(now, self.next)
            self.next = slot + self.interval
        if abort.wait(max(0.0, slot - now)):
            return None
        return round((time.monotonic() - now) * 1000, 1)


def classify_throttle(rec: dict, plan: dict) -> str | None:
    """Return the throttle class of one raw record, or None. Classes: http_status, error_code, abstention_reason."""
    sts = set(plan.get("throttle_statuses", DEFAULT_THROTTLE_STATUSES))
    codes = set(plan.get("throttle_error_codes", DEFAULT_THROTTLE_ERROR_CODES))
    reasons = set(plan.get("throttle_reason_codes", DEFAULT_THROTTLE_REASON_CODES))
    if rec.get("final_status") in sts:
        return "http_status"
    if rec.get("error_code") in codes:
        return "error_code"
    if rec.get("abstention_reason_code") in reasons:
        return "abstention_reason"
    return None


def load_questions(plan: dict, base: Path) -> list[dict]:
    qp = Path(plan["questions_file"])
    qp = qp if qp.is_absolute() else base / qp
    qs = json.loads(qp.read_text(encoding="utf-8"))
    if not isinstance(qs, list) or not qs or not all(isinstance(q, dict) and q.get("id") and q.get("question") for q in qs):
        raise PlanError("questions_file must be a JSON list of {id, question}")
    return qs


class Client:
    def __init__(self, base_url: str, token: str, timeout_s: float):
        self.base = base_url.rstrip("/")
        self.token = token
        self.timeout = timeout_s

    def call(self, method: str, path: str, body: dict | None, headers: dict) -> tuple[int, dict, object, int]:
        data = json.dumps(body).encode("utf-8") if body is not None else None
        h = {"Authorization": f"Bearer {self.token}", "Accept": "application/json", **headers}
        if data is not None:
            h["Content-Type"] = "application/json"
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=h)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as r:
                payload = r.read()
                return r.status, {k.lower(): v for k, v in r.headers.items()}, _json(payload), len(payload)
        except urllib.error.HTTPError as e:
            payload = e.read()
            return e.code, {k.lower(): v for k, v in e.headers.items()}, _json(payload), len(payload)


def _json(b: bytes):
    try:
        return json.loads(b)
    except Exception:
        return None


def one_request(client: Client, plan: dict, q: dict, level: int, seq: int, worker: int, kind: str = "query",
                idem: str | None = None) -> dict:
    """One query attempt; returns the raw record (no secrets)."""
    idem = idem or secrets.token_hex(16)
    request_id = f"load-{secrets.token_hex(8)}"
    trace_id = secrets.token_hex(16)
    sent = {"X-Request-Id": request_id, "Idempotency-Key": idem,
            "traceparent": f"00-{trace_id}-{secrets.token_hex(8)}-01"}
    rec = {"kind": kind, "level": level, "seq": seq, "worker": worker, "question_id": q["id"],
           "idempotency_key_sha256_12": sha256_bytes(idem.encode())[:12], "sent_request_id": request_id,
           "sent_trace_id": trace_id, "start_utc": utc_now()}
    t0 = time.monotonic()
    poll = plan.get("poll", {"interval_s": 1.0, "max_wait_s": 120})
    polls = 0
    try:
        status, hdr, body, nbytes = client.call("POST", "/v1/query", {"question": q["question"], "mode": plan.get("mode", "sync")}, sent)
        rec["first_status"] = status
        rec["first_latency_ms"] = round((time.monotonic() - t0) * 1000, 1)
        rec["replay_header"] = hdr.get("idempotent-replay")
        rec["response_request_id"] = hdr.get("x-request-id")
        tp = hdr.get("traceparent", "")
        rec["response_trace_id"] = tp.split("-")[1] if tp.count("-") >= 3 else None
        job = body.get("jobId") if isinstance(body, dict) else None
        deadline = t0 + poll.get("max_wait_s", 120)
        while status == 202 and job and time.monotonic() < deadline:
            time.sleep(poll.get("interval_s", 1.0))
            polls += 1
            status, hdr, body, nbytes = client.call("GET", f"/v1/jobs/{job}/result", None, {"X-Request-Id": request_id})
        if status == 202:
            rec["error_class"] = "POLL_TIMEOUT"
        rec["final_status"] = status
        rec["bytes"] = nbytes
        if isinstance(body, dict):
            rec["outcome"] = body.get("status") if isinstance(body.get("status"), str) else None
            ab = body.get("abstention")
            rec["abstention_reason_code"] = ab.get("reasonCode") if isinstance(ab, dict) else None
            err = body.get("error")
            if isinstance(err, dict):
                rec["error_code"] = err.get("code")
    except Exception as e:  # network error, timeout: kept, classified, never dropped
        rec["final_status"] = None
        rec["error_class"] = type(e).__name__
    rec["polls"] = polls
    rec["total_ms"] = round((time.monotonic() - t0) * 1000, 1)
    rec["end_utc"] = utc_now()
    fs = rec.get("final_status")
    rec["ok"] = bool(fs == 200 and not rec.get("error_class"))
    tc = classify_throttle(rec, plan)
    rec["throttled"] = tc is not None
    rec["throttle_class"] = tc
    return rec


class Sink:
    def __init__(self, path: Path, token: str):
        self.f = path.open("x", encoding="utf-8")   # exclusive create: raw files are never overwritten
        self.lock = threading.Lock()
        self.token = token

    def write(self, rec: dict) -> None:
        line = json.dumps(rec, ensure_ascii=False)
        if self.token and self.token in line:
            raise RuntimeError("secret detected in output record; aborting")
        with self.lock:
            self.f.write(line + "\n")
            self.f.flush()

    def close(self):
        self.f.close()


def run_levels(client, plan, questions, sink, label, abort: threading.Event, reason: list, level_stats: dict | None = None) -> list[int]:
    stop = plan.get("stop", {})
    max_err = stop.get("max_error_rate", 0.2)
    max_thr = stop.get("max_throttle_rate", 0.8)
    min_n = stop.get("min_requests_before_error_check", 10)
    cost_per = float(plan.get("llm_cost_per_call_usd_estimate", 0.0))
    cap_usd = float(plan.get("llm_spend_cap_usd", 1e9))
    lim = llm_limits(plan)
    cap = lim["cap"]
    pacer = Pacer(lim["max_query_starts_per_min"])
    level_stats = level_stats if level_stats is not None else {}
    total_sent = [0]
    done_levels = []
    qi = [0]
    for li, level in enumerate(plan["levels"]):
        n = plan["requests_per_level"]
        eff = min(level, cap) if cap else level
        sem = threading.BoundedSemaphore(eff)
        counter = {"next": 0, "done": 0, "bad": 0, "throttled": 0, "inflight": 0, "max_inflight": 0}
        lock = threading.Lock()

        def worker(w: int):
            while not abort.is_set():
                with lock:
                    if counter["next"] >= n:
                        return
                    seq = counter["next"]
                    counter["next"] += 1
                    q = questions[qi[0] % len(questions)]
                    qi[0] += 1
                    total_sent[0] += 1
                    if total_sent[0] * cost_per > cap_usd:
                        reason.append(f"estimated LLM spend would exceed the cap {cap_usd} USD at request {total_sent[0]}")
                        abort.set()
                        return
                paced = pacer.wait(abort)
                if paced is None:
                    return
                tw = time.monotonic()
                with sem:
                    wait_ms = round((time.monotonic() - tw) * 1000, 1)
                    with lock:
                        counter["inflight"] += 1
                        counter["max_inflight"] = max(counter["max_inflight"], counter["inflight"])
                    try:
                        rec = one_request(client, plan, q, level, seq, w)
                    finally:
                        with lock:
                            counter["inflight"] -= 1
                rec["cap_wait_ms"] = wait_ms
                rec["paced_wait_ms"] = paced
                rec["label"] = label
                sink.write(rec)
                with lock:
                    counter["done"] += 1
                    thr = bool(rec.get("throttled"))
                    counter["throttled"] += 1 if thr else 0
                    counter["bad"] += 0 if (rec["ok"] or thr) else 1   # classified throttles are measured, not errors
                    if counter["done"] >= min_n and not abort.is_set():
                        if counter["bad"] / counter["done"] > max_err:
                            reason.append(f"error rate {counter['bad']}/{counter['done']} (throttles excluded) above {max_err} at level {level}")
                            abort.set()
                        elif counter["throttled"] / counter["done"] > max_thr:
                            reason.append(f"throttle rate {counter['throttled']}/{counter['done']} above {max_thr} at level {level}")
                            abort.set()

        ts = [threading.Thread(target=worker, args=(i,), daemon=True) for i in range(level)]
        for t in ts:
            t.start()
        for t in ts:
            t.join()
        d = counter["done"]
        level_stats[str(level)] = {"requests": d, "throttled": counter["throttled"],
                                   "throttle_rate": round(counter["throttled"] / d, 4) if d else None,
                                   "non_throttle_errors": counter["bad"], "inflight_cap_effective": eff, "max_query_starts_per_min": lim["max_query_starts_per_min"],
                                   "max_inflight_observed": counter["max_inflight"]}
        if abort.is_set():
            break
        done_levels.append(level)
        if li != len(plan["levels"]) - 1:
            time.sleep(plan.get("pause_between_levels_s", 0))
    return done_levels


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["run", "replay"])
    ap.add_argument("--plan", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", required=True, choices=LABELS)
    ap.add_argument("--count", type=int, default=3, help="replay: number of questions to send twice with the same key (max 10)")
    a = ap.parse_args(argv)
    url, token = os.environ.get("SCHOLARCHAIN_API_URL", ""), os.environ.get("SCHOLARCHAIN_API_TOKEN", "")
    if not url or not token:
        print("error: SCHOLARCHAIN_API_URL and SCHOLARCHAIN_API_TOKEN must be set in the environment", file=sys.stderr)
        return 2
    try:
        plan, plan_sha = load_plan(a.plan)
        questions = load_questions(plan, Path.cwd())
    except (PlanError, OSError, ValueError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    limits = llm_limits(plan)
    if a.cmd == "run" and a.label == "REAL-DATA" and limits["cap"] is None and limits["max_query_starts_per_min"] is None:
        print("error: REAL-DATA run needs plan.bedrock_rpm_quota or plan.max_inflight_llm / max_query_starts_per_min; all are unset", file=sys.stderr)
        return 2
    if a.out.exists() and any(a.out.iterdir()):
        print("error: --out exists and is not empty; raw results are never overwritten (use a new directory)", file=sys.stderr)
        return 2
    a.out.mkdir(parents=True, exist_ok=True)
    client = Client(url, token, float(plan.get("request_timeout_s", 60)))
    sink = Sink(a.out / "requests.jsonl", token)
    abort, reason = threading.Event(), []
    start = utc_now()
    levels_done: list[int] = []
    level_stats: dict = {}
    try:
        if a.cmd == "run":
            levels_done = run_levels(client, plan, questions, sink, a.label, abort, reason, level_stats)
        else:
            for i, q in enumerate(questions[:max(1, min(a.count, 10))]):
                key = secrets.token_hex(16)
                for k in ("replay-first", "replay-second"):
                    rec = one_request(client, plan, q, 1, i, 0, kind=k, idem=key)
                    rec["label"] = a.label
                    sink.write(rec)
    except RuntimeError as e:
        reason.append(str(e))
    finally:
        sink.close()
    meta = {"label": a.label, "command": a.cmd, "plan": str(a.plan).replace("\\", "/"), "plan_sha256": plan_sha,
            "start_utc": start, "end_utc": utc_now(), "levels_completed": levels_done,
            "levels_planned": plan["levels"], "requests_per_level": plan["requests_per_level"],
            "abort_reason": reason or None, "llm_limits": limits, "level_stats": level_stats, "client": {"python": sys.version.split()[0]},
            "note": "API URL and token are read from the environment and are not recorded"}
    with (a.out / "run-meta.json").open("x", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)
        f.write("\n")
    return 4 if reason else 0


if __name__ == "__main__":
    sys.exit(main())
