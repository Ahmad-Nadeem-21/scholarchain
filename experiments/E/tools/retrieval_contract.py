#!/usr/bin/env python3
"""Experiment E retrieval contract (experiment-engineer): schemas, validators and the no-overwrite results writer.
Stdlib only. No retrieval logic, no AWS client, no model call lives here.

QUERY FILE (input)  experiments/E/labels/E-RELEVANCE-v1/queries.jsonl, one JSON object per line:
  {query_id, type, rule_id, label_class, text, target_index, filters:{windowKey|null}, stratum, anchors:[{kind,id}], leakage_probe}
  `target_index` is the S3 Vectors index (document type) the answer lives in; `filters.windowKey` is a filter the
  retriever may apply (windowed documents). `anchors` are the ids of the entities the query names: OPTIONAL scripted plan
  input for the resolver stage; a runner that uses them must say so (run-meta anchors_used=true).

RESULTS (output)  <run dir>/results-<mode>.jsonl, mode in {graph-only, vector-only, rank-fusion}; exactly one line per
(query_id, mode); a failed query is a line with status "error" (never omitted, never retried silently):
  {"schema":"E-RESULTS-v1","run_id":str,"query_id":str,"mode":str,
   "status":"ok"|"error"|"abstained","error":str|null,"latency_ms":number,"k":int,
   "ranked":[{"rank":1,"key":str,"score":number,"score_kind":str}, ...],   # rank 1..n contiguous, n <= k, keys unique
   "embedding":null | {"model_id":str,"model_version":str,"dimension":int,"latency_ms":number},
   "aws_calls":{"embedding":int,"query_vectors":int},
   "notes":object|null}                                                    # notes is a JSON object (as the rag retriever writes it) or null, never a string
  `key` is the S3 Vectors vector key = summaryId (key-index.jsonl). graph-only: embedding null and aws_calls all 0.
  vector-only and rank-fusion status "ok" need an embedding block with model id and version (provenance of the query vector).
MODES (exact strings): graph-only; vector-only; rank-fusion = THE evaluated fused method: reciprocal rank fusion rrf-v1 (k=60, listDepth 50) of the
  graph-only and vector-only ranked lists, EVALUATION-ONLY and EXPLORATORY (reported as "rank-fusion (exploratory)").
  `fused` (the runtime evidence-bundle path RetrievalMode.FUSED) is NOT EVALUATED in Experiment E (NOT_EVALUATED_MODES): it is not a valid mode, and a
  result line or run meta that claims it is rejected whatever its status, with the reason.

RUN META (written FIRST, before any result)  <run dir>/run-meta.json: see REQUIRED_META.
The run directory must not exist or must be empty; a result file is never overwritten or appended to (corrections are a new run).
"""
from __future__ import annotations

import json
import math
from pathlib import Path

RESULTS_SCHEMA = "E-RESULTS-v1"
META_SCHEMA = "E-RETRIEVAL-RUN-META-v1"
MODES = ("graph-only", "vector-only", "rank-fusion")
NOT_EVALUATED_MODES = {"fused": "NOT EVALUATED: needs offline adapters for the graph-read, resolver and text ports; out of time"}
RRF_VERSION, RRF_K, RRF_LIST_DEPTH = "rrf-v1", 60, 50
MODE_LABELS = {"graph-only": "graph-only", "vector-only": "vector-only", "rank-fusion": "rank-fusion (exploratory)"}
MODE_VERSIONS = {"graph-only": "n/a", "vector-only": "n/a", "rank-fusion": RRF_VERSION}
MODE_DEFINITIONS = {
    "graph-only": "local graph retrieval over the label-rule graph tables (CEILING / ORACLE, see caveat)",
    "vector-only": "query embedding then QueryVectors on the query's target index",
    "rank-fusion": f"reciprocal rank fusion {RRF_VERSION}: score(d) = sum over the graph-only and vector-only lists of 1/(k + rank) with k={RRF_K}, "
                   f"listDepth {RRF_LIST_DEPTH} (each list taken to that depth); evaluation-only and exploratory, NOT the runtime RetrievalMode.FUSED"}
STATUSES = ("ok", "error", "abstained")
LABELS = ("REAL-DATA (LOCAL)", "FIXTURE")
REQUIRED_META = ("schema", "run_id", "label", "labels_version", "labels_sha256sums_sha256", "queries_sha256", "k", "modes", "repo_commit",
                 "graph_run_id", "vector_run_id", "indexes", "embedding", "anchors_used", "retriever", "planned_calls", "started_at_utc")


class ContractError(Exception):
    pass


def validate_query(q: dict) -> None:
    for f in ("query_id", "type", "text", "target_index", "filters", "anchors"):
        if f not in q:
            raise ContractError(f"query missing '{f}': {q.get('query_id')}")
    if not isinstance(q["text"], str) or not q["text"].strip():
        raise ContractError(f"query {q['query_id']} has empty text")


def validate_result(r: dict, run_id: str | None = None) -> None:
    qid = r.get("query_id")
    def bad(msg):
        raise ContractError(f"{qid}/{r.get('mode')}: {msg}")
    if r.get("schema") != RESULTS_SCHEMA:
        bad(f"schema must be {RESULTS_SCHEMA}")
    if run_id is not None and r.get("run_id") != run_id:
        bad("run_id differs from the run meta")
    if r.get("mode") in NOT_EVALUATED_MODES:
        bad(f"mode {r['mode']} cannot appear in results: {NOT_EVALUATED_MODES[r['mode']]}")
    if r.get("mode") not in MODES:
        bad(f"mode must be one of {MODES}")
    st = r.get("status")
    if st not in STATUSES:
        bad(f"status must be one of {STATUSES}")
    lat = r.get("latency_ms")
    if not isinstance(lat, (int, float)) or isinstance(lat, bool) or not math.isfinite(lat) or lat < 0:
        bad("latency_ms must be a finite number >= 0")
    k = r.get("k")
    if not isinstance(k, int) or isinstance(k, bool) or k < 1:
        bad("k must be a positive integer")
    ranked = r.get("ranked")
    if not isinstance(ranked, list):
        bad("ranked must be a list")
    if st == "error" and not r.get("error"):
        bad("status error needs an error message")
    if st in ("error", "abstained") and ranked:
        bad(f"status {st} must have an empty ranked list")
    if len(ranked) > k:
        bad(f"{len(ranked)} results exceed k={k}")
    seen = set()
    for i, it in enumerate(ranked, 1):
        if not isinstance(it, dict) or it.get("rank") != i:
            bad(f"rank must be {i} at position {i}")
        key = it.get("key")
        if not isinstance(key, str) or not key:
            bad(f"rank {i} has no key")
        if key in seen:
            bad(f"key {key} repeated")
        seen.add(key)
        sc = it.get("score")
        if not isinstance(sc, (int, float)) or isinstance(sc, bool) or not math.isfinite(sc):
            bad(f"rank {i} score must be a finite number")
        if not it.get("score_kind"):
            bad(f"rank {i} has no score_kind")
    if r.get("notes") is not None and not isinstance(r["notes"], dict):
        bad("notes must be an object or null")
    calls = r.get("aws_calls")
    if not (isinstance(calls, dict) and all(isinstance(calls.get(x), int) and calls[x] >= 0 for x in ("embedding", "query_vectors"))):
        bad("aws_calls needs integer embedding and query_vectors")
    emb = r.get("embedding")
    if r["mode"] == "graph-only":
        if emb is not None or calls["embedding"] or calls["query_vectors"]:
            bad("graph-only must have embedding null and zero AWS calls")
    elif st == "ok":
        if not (isinstance(emb, dict) and emb.get("model_id") and emb.get("model_version") and isinstance(emb.get("dimension"), int)):
            bad("vector-only/rank-fusion ok result needs embedding {model_id, model_version, dimension}")


def validate_meta(m: dict) -> None:
    miss = [f for f in REQUIRED_META if f not in m]
    if miss:
        raise ContractError(f"run meta missing {miss}")
    if m["schema"] != META_SCHEMA:
        raise ContractError(f"meta schema must be {META_SCHEMA}")
    if m["label"] not in LABELS:
        raise ContractError(f"label must be one of {LABELS}")
    for md in m["modes"]:
        if md in NOT_EVALUATED_MODES:
            raise ContractError(f"mode {md} cannot be declared: {NOT_EVALUATED_MODES[md]}")
    if any(md not in MODES for md in m["modes"]):
        raise ContractError("unknown mode in meta")


def write_new(p: Path, text: str) -> None:
    """Create a file that must not exist yet (mode x); never overwrites."""
    with p.open("x", encoding="utf-8", newline="\n") as f:
        f.write(text)


def require_new_dir(d: Path) -> None:
    if d.exists() and (not d.is_dir() or any(d.iterdir())):
        raise ContractError(f"refusing to write into existing non-empty path {d} (a correction is a new run directory)")


class RunWriter:
    """Writes one run directory: meta first, then validated result lines. Opening a file that exists is refused."""

    def __init__(self, out: Path, meta: dict):
        validate_meta(meta)
        require_new_dir(out)
        out.mkdir(parents=True, exist_ok=True)
        self.out, self.meta = out, meta
        self._files = {}
        self._seen = set()
        write_new(out / "run-meta.json", json.dumps(meta, indent=2, sort_keys=True) + "\n")

    def write(self, result: dict) -> None:
        validate_result(result, self.meta["run_id"])
        if result["mode"] not in self.meta["modes"]:
            raise ContractError(f"mode {result['mode']} not declared in meta")
        key = (result["query_id"], result["mode"])
        if key in self._seen:
            raise ContractError(f"duplicate result for {key}")
        self._seen.add(key)
        f = self._files.get(result["mode"])
        if f is None:
            f = self._files[result["mode"]] = (self.out / f"results-{result['mode']}.jsonl").open("x", encoding="utf-8", newline="\n")
        f.write(json.dumps(result, sort_keys=True, ensure_ascii=False) + "\n")
        f.flush()

    def close(self) -> None:
        for f in self._files.values():
            f.close()


def snippet(text, limit: int = 300) -> str:
    """Bounded, single-line rendering of offending text for error messages."""
    s = str(text).replace("\r", "\\r").replace("\n", "\\n")
    return s if len(s) <= limit else s[:limit] + f"...[truncated, {len(s)} chars]"


def read_jsonl(p: Path) -> list[dict]:
    """One JSON value per non-blank line. A bad line raises ContractError naming the file, the 1-based line number and the line."""
    rows = []
    for n, l in enumerate(p.read_text(encoding="utf-8").splitlines(), 1):
        if not l.strip():
            continue
        try:
            rows.append(json.loads(l))
        except json.JSONDecodeError as e:
            raise ContractError(f"{p} line {n}: not valid JSON ({e.msg}: column {e.colno}, char {e.pos}); offending line: {snippet(l)!r}") from e
    return rows
