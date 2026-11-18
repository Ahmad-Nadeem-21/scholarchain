#!/usr/bin/env python3
"""Experiment D analysis (experiment-engineer): per-level latency, throughput and error tables from the
raw requests.jsonl written by load-tests/query_load.py. Local only, standard library only; raw files are
only read. Every derived file carries the label from <raw>/../METADATA.json or --label.

Usage:
  python experiments/D/tools/analyze_d.py --raw experiments/D/raw/S2 --out experiments/D/derived/S2 [--label REAL-DATA]
      [--bedrock-json experiments/D/raw/S2/cloudwatch/bedrock.json]
--bedrock-json is the get-metric-data export of the bedrock group (labels "<ModelId>.InvocationThrottles.Sum"; names
UNVERIFIED until the human's LIST step). Per level its InvocationThrottles are summed over the level window
(minute of the first start .. last end). A throttle CANDIDATE (PLANNER_MODEL_FAILED as error code or abstention
reasonCode) is counted as a throttle only if that sum is above 0; otherwise it is an error (storage-engineer s5).
Without the file candidates stay in the throttle column and throttle_attribution is UNCONFIRMED.
Reads <raw>/load/requests.jsonl and <raw>/load/run-meta.json.

Definitions (stated again in the output notes file):
  ok            final HTTP status 200 and no client error class (ABSTAINED answers are 200 and count as ok;
                their share is reported separately)
  latency       total_ms (time to the FINAL answer, polling included) of ok requests; first_latency_ms is the
                time to the first reply
  percentile    nearest-rank on the ok latencies; with n=50, p99 is the 50th value of 50 sorted (the maximum),
                nearest-rank ceil(0.99*50)=50, so p99 equals the maximum at this sample size
  throughput    ok requests / (latest end - earliest start) of the level, in requests per second
  throttled     raw field throttled=true (classified by query_load.py: HTTP status, error code or abstention reasonCode
                in the plan's throttle sets). Throttles are a MEASURED result: counted and rated per level, by class
  error rate    (requests - ok - throttled-not-ok) / requests: failures that are not classified throttles
  latency/throughput use ok requests that are not throttled. total_ms (p50/p95 columns) EXCLUDES the client waits;
                end_to_end_* = total_ms + paced_wait_ms + cap_wait_ms (what a client feels); paced_wait_* is the pacing wait
Exit codes: 0 ok; 2 input error.
"""
from __future__ import annotations

import argparse
import csv
import json
import math
import sys
from datetime import datetime
from pathlib import Path

LABELS = ("REAL-DATA", "FIXTURE")


def parse(ts: str) -> datetime:
    return datetime.fromisoformat(ts.replace("Z", "+00:00"))


def pct(xs, p):
    if not xs:
        return ""
    s = sorted(xs)
    return round(s[max(0, math.ceil(p * len(s)) - 1)], 1)


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--raw", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", choices=LABELS)
    ap.add_argument("--bedrock-json", type=Path)
    a = ap.parse_args(argv)
    raw, out = a.raw.resolve(), a.out.resolve()
    if raw == out or raw in out.parents:
        print("error: --out must not be inside the raw directory", file=sys.stderr)
        return 2
    rp = raw / "load" / "requests.jsonl"
    mp = raw / "load" / "run-meta.json"
    if not rp.is_file() or not mp.is_file():
        print("error: load/requests.jsonl and load/run-meta.json are required", file=sys.stderr)
        return 2
    meta = json.loads(mp.read_text(encoding="utf-8"))
    label = a.label or meta.get("label")
    if label not in LABELS:
        print(f"error: label must be one of {LABELS}", file=sys.stderr)
        return 2
    recs = [json.loads(x) for x in rp.read_text(encoding="utf-8").splitlines() if x.strip()]
    levels = sorted({r["level"] for r in recs})
    cw_points = None
    if a.bedrock_json:
        cw_points = []
        for res in json.loads(a.bedrock_json.read_text(encoding="utf-8")).get("MetricDataResults", []):
            if str(res.get("Label", "")).endswith(".InvocationThrottles.Sum"):
                cw_points += [(parse(t), v) for t, v in zip(res.get("Timestamps", []), res.get("Values", []))]
    rows = []
    for lv in levels:
        rs = [r for r in recs if r["level"] == lv and r.get("kind", "query") == "query"]
        thr = [r for r in rs if r.get("throttled")]
        t0 = min(parse(r["start_utc"]) for r in rs)
        t1 = max(parse(r["end_utc"]) for r in rs)
        cw_sum, attribution, demoted = "", "UNCONFIRMED", []
        if cw_points is not None:
            lo = t0.replace(second=0, microsecond=0)
            cw_sum = sum(v for t, v in cw_points if lo <= t <= t1)
            attribution = "CONFIRMED" if cw_sum > 0 else "NO_BEDROCK_THROTTLES"
            if cw_sum == 0:   # candidates are errors when Bedrock reports no throttle in the level window
                demoted = [r for r in thr if r.get("throttle_class") != "http_status"]
                thr = [r for r in thr if r.get("throttle_class") == "http_status"]
        ok = [r for r in rs if r["ok"] and not r.get("throttled")]
        errs = [r for r in rs if not r["ok"] and not r.get("throttled")] + demoted
        tclass = {}
        for r in thr:
            tclass[r.get("throttle_class") or "UNKNOWN"] = tclass.get(r.get("throttle_class") or "UNKNOWN", 0) + 1
        ls = (meta.get("level_stats") or {}).get(str(lv), {})
        waits = [r["cap_wait_ms"] for r in rs if "cap_wait_ms" in r]
        paced = [r["paced_wait_ms"] for r in rs if r.get("paced_wait_ms") is not None]
        e2e = [r["total_ms"] + r.get("paced_wait_ms", 0) + r.get("cap_wait_ms", 0) for r in ok]
        lat = [r["total_ms"] for r in ok]
        first = [r["first_latency_ms"] for r in ok if "first_latency_ms" in r]
        wall = (t1 - t0).total_seconds()
        abst = sum(1 for r in ok if r.get("outcome") == "ABSTAINED")
        acc = sum(1 for r in ok if r.get("first_status") == 202)
        codes = {}
        for r in errs:
            if True:
                k = str(r.get("final_status") or r.get("error_class") or "UNKNOWN")
                if r in demoted:
                    k = "DEMOTED_" + str(r.get("abstention_reason_code") or r.get("error_code"))
                codes[k] = codes.get(k, 0) + 1
        rows.append([label, lv, meta.get("requests_per_level", ""), len(rs), len(ok), len(errs),
                     round(len(errs) / len(rs), 4), pct(lat, 0.50), pct(lat, 0.95), pct(lat, 0.99),
                     round(max(lat), 1) if lat else "", round(sum(lat) / len(lat), 1) if lat else "",
                     pct(first, 0.50), pct(first, 0.95), round(len(ok) / wall, 3) if wall > 0 else "",
                     round(wall, 2), round(abst / len(ok), 4) if ok else "", round(acc / len(ok), 4) if ok else "",
                     t0.isoformat(), t1.isoformat(), json.dumps(codes, sort_keys=True), len(thr),
                     round(len(thr) / len(rs), 4), json.dumps(tclass, sort_keys=True), ls.get("inflight_cap_effective", ""),
                     ls.get("max_inflight_observed", ""), round(max(waits), 1) if waits else "", cw_sum, attribution,
                     pct(paced, 0.50), pct(paced, 0.95), pct(e2e, 0.50), pct(e2e, 0.95)])
    out.mkdir(parents=True, exist_ok=True)
    with (out / "d_levels.csv").open("w", encoding="utf-8", newline="") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(["label", "level", "planned_requests", "requests", "ok", "failed", "error_rate", "p50_ms", "p95_ms", "p99_ms",
                    "max_ms", "mean_ms", "first_p50_ms", "first_p95_ms", "throughput_rps", "level_wall_s", "abstain_share",
                    "async_202_share", "start_utc", "end_utc", "failure_codes", "throttled", "throttle_rate", "throttle_classes",
                    "inflight_cap", "max_inflight_observed", "max_cap_wait_ms", "bedrock_invocation_throttles_in_window",
                    "throttle_attribution", "paced_wait_p50_ms", "paced_wait_p95_ms", "end_to_end_p50_ms", "end_to_end_p95_ms"])
        w.writerows(rows)
    planned = meta.get("levels_planned", [])
    notes = {"label": label, "levels_planned": planned, "levels_with_data": levels,
             "levels_completed_per_meta": meta.get("levels_completed"), "abort_reason": meta.get("abort_reason"),
             "levels_without_data": [x for x in planned if x not in levels],
             "plan_sha256": meta.get("plan_sha256"), "run_start_utc": meta.get("start_utc"), "run_end_utc": meta.get("end_utc"),
             "llm_limits": meta.get("llm_limits"), "generated_by": "experiments/D/tools/analyze_d.py"}
    (out / "d_notes.json").write_text(json.dumps(notes, indent=2) + "\n", encoding="utf-8")
    print(f"label={label} levels={levels} requests={len(recs)} abort={meta.get('abort_reason')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
