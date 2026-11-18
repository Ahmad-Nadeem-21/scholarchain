#!/usr/bin/env python3
"""Experiment A, M3: record live answers for the known-neighbour researchers (experiment-engineer).

The HUMAN runs this against the deployed dev API after the loaders finished. It reads
run/known-neighbours.json (spark-known-neighbours-v1) and writes two raw JSONL files that
collect_a.py compares offline:
  retrieval/neighbour-responses.jsonl   GET /v1/graph/nodes/{id}/neighbors?window=YYYY-YYYY&limit=N
  retrieval/semantic-probes.jsonl       POST /v1/query about the researcher's profile (model calls: bounded by --max-semantic)
The API URL and token come from SCHOLARCHAIN_API_URL and SCHOLARCHAIN_API_TOKEN; neither is written.
Output files are created exclusively (never overwritten). Read-only against the service except the
query POSTs, each with its own Idempotency-Key.

Usage:
  python experiments/A/tools/neighbour_probe.py --known experiments/A/raw/<s>/sizes/n100000/known-neighbours.json \
      --out experiments/A/raw/<s>/retrieval --label REAL-DATA [--limit 20] [--max-semantic 10]
Self-test: experiments/A/tests/test_neighbour_probe.py (FIXTURE, local stub).
Exit codes: 0 done; 2 usage or environment error. Failed calls are recorded, never dropped.
"""
from __future__ import annotations

import argparse
import json
import os
import secrets
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "load-tests"))
import query_load  # noqa: E402  (reuses the bounded client; no secrets are written)

LABELS = ("REAL-DATA", "FIXTURE")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--known", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", required=True, choices=LABELS)
    ap.add_argument("--limit", type=int, default=20)
    ap.add_argument("--max-semantic", type=int, default=10)
    ap.add_argument("--timeout-s", type=float, default=60.0)
    a = ap.parse_args(argv)
    url, token = os.environ.get("SCHOLARCHAIN_API_URL", ""), os.environ.get("SCHOLARCHAIN_API_TOKEN", "")
    if not url or not token:
        print("error: SCHOLARCHAIN_API_URL and SCHOLARCHAIN_API_TOKEN must be set", file=sys.stderr)
        return 2
    if not 1 <= a.limit <= 100 or not 0 <= a.max_semantic <= 20:
        print("error: --limit 1..100 and --max-semantic 0..20", file=sys.stderr)
        return 2
    kn = json.loads(a.known.read_text(encoding="utf-8"))
    wins = {w["key"]: f'{w["startYear"]}-{w["endYear"]}' for w in kn["windows"]}
    a.out.mkdir(parents=True, exist_ok=True)
    cl = query_load.Client(url, token, a.timeout_s)
    sem_left = a.max_semantic
    with (a.out / "neighbour-responses.jsonl").open("x", encoding="utf-8") as fn, \
            (a.out / "semantic-probes.jsonl").open("x", encoding="utf-8") as fs:
        for res in kn["researchers"]:
            rid = res["researcherId"]
            for w in res["windows"]:
                win = wins.get(w["windowKey"], w["windowKey"])
                rec = {"label": a.label, "researcherId": rid, "window": win, "start_utc": query_load.utc_now()}
                try:
                    st, hdr, body, nb = cl.call("GET", f"/v1/graph/nodes/{rid}/neighbors?window={win}&limit={a.limit}", None,
                                                {"X-Request-Id": f"probe-{secrets.token_hex(8)}"})
                    rec.update(status=st, request_id=hdr.get("x-request-id"), body=body)
                except Exception as e:
                    rec.update(status=None, error_class=type(e).__name__)
                rec["end_utc"] = query_load.utc_now()
                fn.write(json.dumps(rec, ensure_ascii=False) + "\n")
                fn.flush()
                exp = w.get("profileSummaryId")
                if sem_left > 0 and exp:
                    sem_left -= 1
                    q = {"id": f"probe-{rid}-{win}",
                         "question": f'Summarise the collaboration profile of {res.get("displayName") or rid} between {win.split("-")[0]} and {win.split("-")[1]}.'}
                    body2, status2, err = None, None, None
                    try:
                        key = secrets.token_hex(16)     # one model-backed call per probe; the key is not written
                        t0 = time.monotonic()
                        status2, _h, body2, _n = cl.call("POST", "/v1/query", {"question": q["question"], "mode": "sync"},
                                                         {"Idempotency-Key": key, "X-Request-Id": f"probe-{secrets.token_hex(8)}"})
                        job = body2.get("jobId") if isinstance(body2, dict) else None
                        while status2 == 202 and job and time.monotonic() - t0 < 120:
                            time.sleep(1.0)
                            status2, _h, body2, _n = cl.call("GET", f"/v1/jobs/{job}/result", None, {})
                    except Exception as e:
                        err = type(e).__name__
                    fs.write(json.dumps({"label": a.label, "researcherId": rid, "window": win, "expectedSummaryId": exp,
                                         "question_id": q["id"], "status": status2, "error_class": err, "body": body2},
                                        ensure_ascii=False) + "\n")
                    fs.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
