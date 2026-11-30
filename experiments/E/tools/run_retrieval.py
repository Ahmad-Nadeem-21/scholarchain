#!/usr/bin/env python3
"""Experiment E offline retrieval runner SKELETON (experiment-engineer). It contains NO retrieval logic and NO AWS client.
rag-engineer supplies a Retriever (retrieval logic over the local graph output and S3 Vectors); storage-engineer's ports sit
behind it. This script only: validates the query file, plans and prints the call counts, calls the Retriever once per
(query, mode), times each call, and writes contract-valid results (see retrieval_contract.py) into a NEW run directory.

Usage:
  python experiments/E/tools/run_retrieval.py --queries experiments/E/labels/E-RELEVANCE-v1/queries.jsonl \
     --labels-dir experiments/E/labels/E-RELEVANCE-v1 --retriever <module>:<Class> --graph-run-id <run id> --vector-run-id <run id> \
     --out experiments/E/raw/E-RETRIEVAL-<run id> --label "REAL-DATA (LOCAL)" --k 10 [--modes graph-only vector-only rank-fusion] \
     [--limit N] [--approved-by "<human decision ref>"] [--dry-run]

Retriever protocol (duck-typed; the class is constructed with no arguments, the human's environment supplies credentials):
  meta() -> {"name": str, "version": str, "cloud": bool, "anchors_used": bool,
             "indexes": [S3 Vectors index names], "embedding": {"model_id","model_version","dimension"} | None}
  retrieve(query: dict, mode: str, k: int) -> {"ranked": [{"key","score","score_kind"}, ...],   # best first, at most k
             "embedding": None | {"model_id","model_version","dimension","latency_ms"},
             "aws_calls": {"embedding": int, "query_vectors": int}, "abstained": bool (optional), "notes": object (optional, else null)}
  It raises on failure; the runner records the exception as a status "error" line and goes on (no retry, no hiding).
  Retrievers must not call a planner model when `anchors_used` is true, and must not tune anything during a run.

Stop condition (from experiments/E/manifest.yaml): if more than 20 percent of the first 15 calls of a mode fail, the mode
is stopped, the lines written so far stay, and the exit code is 3.
Human-run activity: a retriever whose meta() has cloud=true needs --approved-by (a decision reference); the run then makes
AWS calls, which are a human-run, capped activity requiring approval. Implemented guards: storage's persistent
`phase16-v2` SpendLedger (USD 0.50 across the vector load and retrieval, all out dirs), the retriever's spend hook in the services entry point
scholarchain.services.offline.OfflineRetrievalServiceMain, and the cross-process Titan quota lock. Ledger and lock defaults are absolute under the repository
root (dir holding build.sbt and .git): <root>/.ops/aws-spend/phase16-v2-spend.jsonl and <root>/.ops/aws-spend/titan-quota.lock. Explicit
--spend-ledger/--quota-lock/--out-dir (or -Dscholarchain.offline.spendLedger|quotaLock|outDir) must be absolute (relative: exit 3); no repo
root: exit 5. A live session with a missing ledger is refused (exit 5) unless --new-spend-ledger / -Dscholarchain.offline.newSpendLedger=true
(first-ever use only). A live session needs an out dir (exit 3 without). -D paths go via SCHOLARCHAIN_E_JAVA_OPTS and cannot contain spaces.
Each QueryVectors wire call, retries included, is admitted against the cap before it is made.
--dry-run makes no retriever call and prints the planned counts.
Modes: graph-only, vector-only and rank-fusion (RRF rrf-v1, k=60, listDepth 50: THE evaluated fused method, exploratory). The runtime
RetrievalMode.FUSED (`fused`) is NOT EVALUATED: it is not in the default modes and --modes fused is refused (exit 2) with the reason.
run-meta.json records the AWS profile NAME (AWS_PROFILE, name only) and least_privilege=false (no least-privilege profile exists).
Exit codes: 0 ok; 2 usage/contract error; 3 a mode stopped on the error-rate condition.
"""
from __future__ import annotations

import argparse
import hashlib
import importlib
import json
import os
import subprocess
import sys
import time
import traceback
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import retrieval_contract as C  # noqa: E402


def sha256_file(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest()


def planned_calls(n_queries: int, modes: list[str]) -> dict:
    """Upper bound of AWS calls: vector-only and rank-fusion each embed the query and run one QueryVectors call per query
    (the retriever may cache the query embedding across modes in one process: then embeddings = n_queries). graph-only makes none.
    Full three-mode run of 293 queries: 586 embeddings uncached or 293 cached, 586 QueryVectors."""
    vec_modes = [m for m in modes if m != "graph-only"]
    return {"queries": n_queries, "modes": modes, "queries_per_mode": {m: n_queries for m in modes},
            "embedding_calls_max": n_queries * len(vec_modes), "embedding_calls_min_if_cached": n_queries if vec_modes else 0,
            "query_vectors_calls_max": n_queries * len(vec_modes)}


def git_commit() -> str:
    try:
        return subprocess.run(["git", "rev-parse", "HEAD"], capture_output=True, text=True, timeout=20).stdout.strip() or "UNKNOWN"
    except Exception:  # noqa: BLE001
        return "UNKNOWN"


def load_retriever(spec: str):
    mod, _, cls = spec.partition(":")
    if not mod or not cls:
        raise C.ContractError("--retriever must be <module>:<Class>")
    return getattr(importlib.import_module(mod), cls)()


LEAST_PRIVILEGE_NOTE = ("no least-privilege profile exists; the human's admin SSO profile is used (existing disclosed limitation: docs/limitations.md section 10, "
                        "Phase 15 D-24, docs/agent-runs/phase-15/decisions.md:615)")


def aws_profile_meta() -> dict:
    """Profile NAME only (never a credential or key) from AWS_PROFILE, and the disclosed least_privilege=false."""
    return {"aws_profile": os.environ.get("AWS_PROFILE") or None, "least_privilege": False, "least_privilege_note": LEAST_PRIVILEGE_NOTE}


def utc() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def report_failure(e: BaseException, stage: str, out: Path) -> None:
    """Print, to stderr, where a startup failure happened (stage), what it was, for a JSON parse error the source and the offending
    text (bounded), the full traceback for every exception that is not a plain ContractError, and the state of the OUT directory."""
    if isinstance(e, json.JSONDecodeError):
        hint = ""
        if stage.startswith(("retriever", "constructing")):
            hint = ("\n  The retriever child's stdout must carry protocol JSON lines only (logs belong on stderr). A line such as "
                    "'01:42:28 WARN ...' on stdout parses as the number 01 followed by extra data: 'Extra data: line 1 column 3 (char 2)'.")
        print(f"error: {stage}: not valid JSON: {e.msg}: line {e.lineno} column {e.colno} (char {e.pos}); offending text: {C.snippet(e.doc)!r}{hint}", file=sys.stderr)
    else:
        print(f"error: {stage}: {type(e).__name__}: {e}", file=sys.stderr)
    if not isinstance(e, C.ContractError):
        traceback.print_exception(type(e), e, e.__traceback__, file=sys.stderr)
    if out.exists():
        print(f"OUT {out} exists: kept as is (nothing is deleted); inspect run-meta.json and any results files in it", file=sys.stderr)
    else:
        print(f"OUT {out} was not created: no run-meta, no results, no AWS spend were recorded by this runner", file=sys.stderr)


def close_quietly(retr) -> None:
    close = getattr(retr, "close", None)
    if callable(close):
        try:
            close()
        except Exception:  # noqa: BLE001
            pass


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--queries", required=True, type=Path)
    ap.add_argument("--labels-dir", required=True, type=Path)
    ap.add_argument("--retriever", required=True)
    ap.add_argument("--graph-run-id", required=True)
    ap.add_argument("--vector-run-id", required=True)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", required=True, choices=C.LABELS)
    ap.add_argument("--k", type=int, default=10)
    ap.add_argument("--modes", nargs="+", default=list(C.MODES), choices=list(C.MODES) + list(C.NOT_EVALUATED_MODES))
    ap.add_argument("--limit", type=int, default=None, help="first N queries only (pilot)")
    ap.add_argument("--approved-by", default=None)
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args(argv)
    refused = [m for m in a.modes if m in C.NOT_EVALUATED_MODES]
    if refused:
        print("error: " + "; ".join(f"mode {m} refused: {C.NOT_EVALUATED_MODES[m]}" for m in refused), file=sys.stderr)
        return 2
    stage = "reading queries"
    retr = None
    try:
        queries = C.read_jsonl(a.queries)
        stage = "validating queries"
        for q in queries:
            C.validate_query(q)
        if a.limit is not None:
            queries = queries[: a.limit]
        modes = [m for m in C.MODES if m in a.modes]
        plan = planned_calls(len(queries), modes)
        print("planned:", json.dumps(plan, sort_keys=True))
        if a.dry_run:
            return 0
        stage = "checking the output directory"
        C.require_new_dir(a.out)
        stage = f"constructing the retriever {a.retriever} (starts its child process)"
        retr = load_retriever(a.retriever)
        stage = "retriever handshake (meta request: first protocol read)"
        rm = retr.meta()
        stage = "checking the retriever meta"
        if rm.get("cloud") and not a.approved_by:
            raise C.ContractError("this retriever makes cloud calls: --approved-by <human decision ref> is required")
        run_id = a.out.name
        stage = f"reading {a.labels_dir / 'manifest.json'}"
        labels_version = json.loads((a.labels_dir / "manifest.json").read_text(encoding="utf-8"))["version"]
        stage = "building the run meta"
        meta = {"schema": C.META_SCHEMA, "run_id": run_id, "label": a.label, "labels_version": labels_version,
                "labels_sha256sums_sha256": sha256_file(a.labels_dir / "SHA256SUMS"), "queries_sha256": sha256_file(a.queries), "k": a.k, "modes": modes,
                "repo_commit": git_commit(), "graph_run_id": a.graph_run_id, "vector_run_id": a.vector_run_id, "indexes": rm["indexes"],
                "embedding": rm.get("embedding"), "anchors_used": bool(rm["anchors_used"]), "retriever": {"name": rm["name"], "version": rm["version"], "spec": a.retriever},
                "planned_calls": plan, "approved_by": a.approved_by, **aws_profile_meta(),
                "mode_definitions": {m: C.MODE_DEFINITIONS[m] for m in modes}, "mode_versions": {m: C.MODE_VERSIONS[m] for m in modes},
                "modes_not_evaluated": dict(C.NOT_EVALUATED_MODES), "started_at_utc": utc(), "limit": a.limit}
        stage = "writing run-meta.json (creates the output directory)"
        w = C.RunWriter(a.out, meta)
    except Exception as e:  # noqa: BLE001  (reported with source, stage and traceback; exit code 2 as before)
        report_failure(e, stage, a.out)
        close_quietly(retr)
        return 2
    rc = 0
    for mode in modes:
        errs = 0
        for i, q in enumerate(queries, 1):
            t0 = time.perf_counter()
            res = {"schema": C.RESULTS_SCHEMA, "run_id": run_id, "query_id": q["query_id"], "mode": mode, "k": a.k, "error": None, "notes": None}
            try:
                out = retr.retrieve(q, mode, a.k)
                res.update(status="abstained" if out.get("abstained") else "ok", ranked=[dict(rank=j, **it) for j, it in enumerate(out["ranked"], 1)],
                           embedding=out.get("embedding"), aws_calls=out["aws_calls"], notes=out.get("notes"))
            except Exception as e:  # noqa: BLE001  (recorded, not hidden)
                errs += 1
                msg = f"{type(e).__name__}: {e}"
                if isinstance(e, json.JSONDecodeError):
                    msg = f"retriever response for query {q['query_id']} (mode {mode}) is not valid JSON: {type(e).__name__}: {e}; offending text: {C.snippet(e.doc)!r}"
                    print(f"error: {msg}\n  the retriever's protocol stream may be out of step; later answers of this session are suspect\n{traceback.format_exc()}", file=sys.stderr)
                res.update(status="error", error=msg[:500], ranked=[], embedding=None, aws_calls={"embedding": 0, "query_vectors": 0})
            res["latency_ms"] = round((time.perf_counter() - t0) * 1000.0, 3)
            try:
                w.write(res)
            except C.ContractError as e:   # a contract-invalid answer is recorded as an error line, not dropped
                errs += 1 if res["status"] != "error" else 0
                res.update(status="error", error=f"ContractError: {e}"[:500], ranked=[], embedding=None, aws_calls={"embedding": 0, "query_vectors": 0})
                w.write(res)
            if i == 15 and errs > 3:
                print(f"STOP: {errs} of the first 15 calls of mode {mode} failed", file=sys.stderr)
                rc = 3
                break
    w.close()
    end = {"ended_at_utc": utc(), "exit_code": rc}
    C.write_new(a.out / "run-end.json", json.dumps(end, sort_keys=True) + "\n")
    return rc


if __name__ == "__main__":
    sys.exit(main())
