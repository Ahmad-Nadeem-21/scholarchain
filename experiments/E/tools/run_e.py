#!/usr/bin/env python3
"""Experiment E runner (experiment-engineer; the HUMAN runs it during S2 with the evaluation route enabled).

For each benchmark question and each retrieval mode it makes ONE call to POST /v1/evaluation/retrieval (services-v3,
retrieval-evaluation-response-v1) and writes the ranked identifiers in the format score_e.py reads:
  <out>/results-graph-only.jsonl, results-vector-only.jsonl, results-fused.jsonl   {question_id, mode, latency_ms, ranked:[{id,score}], error, ...}
  <out>/responses-<mode>.jsonl                                                    the full response bodies (raw evidence)
  <out>/run-meta.json                                                             label, questions sha256, k, modes, start/end UTC
One call per mode makes the per-mode latency a plain client-side measurement (the response has no timing).

Questions file (versioned, TBD-human; law 8: not produced by the prompt under evaluation without independent review):
  [{"id": "E01", "question": "...", "id_kind": "researchers|works|summaries", "plan": {planner-output-v2 object, optional}}, ...]
RECOMMENDATION (rag-r6 / services-v3): give every question a scripted `plan`. The route then skips the planner model, so the
modes are compared on retrieval alone and the result does not depend on planner behaviour or its cost, and the qrels can be
keyed on researcher, work or summary identifiers (the id_kind). The route is read-only: no Idempotency-Key, no synthesis call.

URL and token come from SCHOLARCHAIN_API_URL and SCHOLARCHAIN_API_TOKEN (never written). The route exists only when the api
runs with SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED=true (a plan.sh --set-var services_evaluation_enabled=true session).
Usage:
  python experiments/E/tools/run_e.py --questions experiments/E/questions-e-v1.json --out experiments/E/raw/S2 --label REAL-DATA --k 10
Exit codes: 0 done (errors are recorded, not dropped); 2 usage/environment error; 4 stopped: error rate above --max-error-rate
after 15 calls of a mode (the data so far is kept).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import secrets
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "load-tests"))
import query_load  # noqa: E402

MODES = (("graph-only", "GRAPH_ONLY"), ("vector-only", "VECTOR_ONLY"), ("fused", "FUSED"))
KINDS = ("researchers", "works", "summaries")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--questions", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", required=True, choices=("REAL-DATA", "FIXTURE"))
    ap.add_argument("--k", type=int, default=10)
    ap.add_argument("--max-error-rate", type=float, default=0.2)
    ap.add_argument("--timeout-s", type=float, default=60.0)
    ap.add_argument("--max-questions", type=int, default=60, help="hard cap on the number of questions (the E manifest has 30; cost bound)")
    a = ap.parse_args(argv)
    url, token = os.environ.get("SCHOLARCHAIN_API_URL", ""), os.environ.get("SCHOLARCHAIN_API_TOKEN", "")
    if not url or not token:
        print("error: SCHOLARCHAIN_API_URL and SCHOLARCHAIN_API_TOKEN must be set", file=sys.stderr)
        return 2
    raw = a.questions.read_bytes()
    qs = json.loads(raw)
    if not isinstance(qs, list) or not qs or not all(q.get("id") and q.get("question") and q.get("id_kind") in KINDS for q in qs):
        print("error: questions must be a non-empty list of {id, question, id_kind in researchers|works|summaries[, plan]}", file=sys.stderr)
        return 2
    if len(qs) > min(a.max_questions, 60):
        print(f"error: {len(qs)} questions exceed the cap {min(a.max_questions, 60)} (manifest: 30)", file=sys.stderr)
        return 2
    if not 1 <= a.k <= 100:
        print("error: --k 1..100", file=sys.stderr)
        return 2
    if a.out.exists() and any(a.out.iterdir()):
        print("error: --out exists and is not empty; raw results are never overwritten", file=sys.stderr)
        return 2
    a.out.mkdir(parents=True, exist_ok=True)
    cl = query_load.Client(url, token, a.timeout_s)
    start, stopped = query_load.utc_now(), None
    files = {m: ((a.out / f"results-{m}.jsonl").open("x", encoding="utf-8"), (a.out / f"responses-{m}.jsonl").open("x", encoding="utf-8")) for m, _ in MODES}
    try:
        for m, wire in MODES:
            calls = errs = 0
            for q in qs:
                body = {"question": q["question"], "modes": [wire], "k": a.k}
                if q.get("plan"):
                    body["plan"] = q["plan"]
                rid = f"evalrun-{secrets.token_hex(8)}"
                t0, rec, resp = time.monotonic(), {"question_id": q["id"], "mode": m, "label": a.label, "sent_request_id": rid, "start_utc": query_load.utc_now()}, None
                try:
                    st, hdr, resp, _ = cl.call("POST", "/v1/evaluation/retrieval", body, {"X-Request-Id": rid})
                    rec["http_status"] = st
                    rec["response_request_id"] = hdr.get("x-request-id")
                    r0 = (resp or {}).get("results", [{}])[0] if isinstance(resp, dict) else {}
                    if st == 200 and r0:
                        lst = (r0.get(q["id_kind"]) or {}).get("items", [])
                        rec["ranked"] = [{"id": it["id"], "score": it.get("score")} for it in sorted(lst, key=lambda x: x.get("rank", 0))]
                        rec["queryId"], rec["graphRunId"], rec["vectorRunId"], rec["planOrigin"] = (r0.get(k) for k in ("queryId", "graphRunId", "vectorRunId", "planOrigin"))
                        rec["abstentionReason"] = r0.get("abstentionReason")
                    else:
                        rec["error"] = (resp.get("error", {}).get("code") if isinstance(resp, dict) else None) or f"HTTP_{st}"
                except Exception as e:
                    rec["error"] = type(e).__name__
                rec["latency_ms"] = round((time.monotonic() - t0) * 1000, 1)
                rec["end_utc"] = query_load.utc_now()
                line = json.dumps(rec, ensure_ascii=False)
                if token in line:
                    raise RuntimeError("secret detected in output")
                files[m][0].write(line + "\n")
                files[m][0].flush()
                files[m][1].write(json.dumps({"question_id": q["id"], "mode": m, "http_status": rec.get("http_status"), "body": resp}, ensure_ascii=False) + "\n")
                files[m][1].flush()
                calls += 1
                errs += 1 if rec.get("error") else 0
                if calls >= 15 and errs / calls > a.max_error_rate:
                    stopped = f"mode {m}: {errs}/{calls} errors above {a.max_error_rate}"
                    break
            if stopped:
                break
    finally:
        for f1, f2 in files.values():
            f1.close()
            f2.close()
    meta = {"label": a.label, "questions_sha256": hashlib.sha256(raw).hexdigest(), "questions_file": str(a.questions).replace("\\", "/"),
            "k": a.k, "modes": [m for m, _ in MODES], "start_utc": start, "end_utc": query_load.utc_now(), "stopped": stopped,
            "note": "API URL and token come from the environment and are not recorded"}
    with (a.out / "run-meta.json").open("x", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)
        f.write("\n")
    return 4 if stopped else 0


if __name__ == "__main__":
    sys.exit(main())
