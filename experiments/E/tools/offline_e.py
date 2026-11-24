#!/usr/bin/env python3
"""Experiment E OFFLINE harness (experiment-engineer, D-39 B3). Standard library only, no network, no AWS, no model call.

Offline Phase 16 run of "graph-only vs vector-only vs fused" against the LOCAL graph (Spark v2 outputs of the local
REAL-DATA run) and LOCAL vectors. This tool does the harness work around the retrieval itself:
  extract-questions  turn the 28 questions of tests/resources/phase9/benchmark-part1.json into the questions file
                     format of run_e.py (id, question, id_kind, scripted plan = the file's plannerOutput). id_kind is NOT
                     guessed: it comes from a human-supplied overlay {"R01": "researchers", ...}; without it id_kind is null
                     and `check` refuses the file.
  check              validate every required input and print the problems (exit 2 when any): questions file, reviewed qrels,
                     the vector-source descriptor (must name a LOCAL source and declare cloud_call_made false), the local
                     graph run directory.
  convert            validate the output of the offline retrieval driver (one JSON line per question and mode, contract
                     below) and write the raw files score_e.py reads: results-<mode>.jsonl, METADATA.json, plus a verbatim
                     copy of the driver output. Missing or duplicate (question, mode) pairs are listed, never dropped.
Scoring is unchanged: experiments/E/tools/score_e.py (Recall@K, Precision@K, nDCG@K, MRR; K in 1,3,5,10), with the metric
definitions of experiments/E/manifest.yaml. No threshold is invented here.

THE RETRIEVAL DRIVER IS NOT PART OF THIS TOOL. It would be a JVM entry point over scholarchain.rag.evaluation.RetrievalEvaluator
with in-memory storage ports filled from the local Spark v2 outputs and the local vectors; no such entry point exists
(BLOCKED-ON rag-engineer, see manifest.yaml offline.blocked). Its output contract, one JSON object per line:
  {"question_id": "R01", "mode": "graph-only|vector-only|fused", "latency_ms": 12.3, "ranked": [{"id": "...", "score": null}],
   "error": null|"CODE", "graphRunId": "...", "vectorRunId": "...", "planOrigin": "SCRIPTED", "vectorSourceSha256": "..."}
Exit codes: 0 ok; 2 usage or input problem (nothing written by `check`; `convert` writes only after validation).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

MODES = ("graph-only", "vector-only", "fused")
KINDS = ("researchers", "works", "summaries")
LABELS = ("REAL-DATA", "FIXTURE")
LOCAL_VECTOR_KINDS = ("local-precomputed-file", "local-embedding-model")
FIXTURE_ONLY_VECTOR_KINDS = ("deterministic-test-embedder",)
CLOUD_MARKERS = ("bedrock", "titan", "amazon.", "amazonaws", "s3vectors")


def sha256_bytes(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def sha256_file(p: Path) -> str:
    return sha256_bytes(p.read_bytes())


# ----------------------------------------------------------------------------------------------- questions

def extract_questions(benchmark: dict, id_kinds: dict | None = None) -> list[dict]:
    """The questions of the benchmark file as run_e.py questions. Every question is kept; a question whose expected plan is
    not PLANNED (the benchmark expects a refusal) is flagged retrieval_scoreable=false so it is listed and not scored."""
    id_kinds = id_kinds or {}
    out = []
    for q in benchmark["questions"]:
        outcome = q["expectedPlan"]["outcome"]
        out.append({
            "id": q["id"], "question": q["question"], "category": q.get("category"),
            "id_kind": id_kinds.get(q["id"]),
            "plan": q["plannerOutput"],
            "expected_plan_outcome": outcome,
            "retrieval_scoreable": outcome == "PLANNED",
            "names_in_question": list(q["plannerOutput"].get("researcherNames") or []),
        })
    return out


def check_questions(qs, label: str) -> list[str]:
    p = []
    if not isinstance(qs, list) or not qs:
        return ["questions: must be a non-empty list"]
    ids = [q.get("id") for q in qs]
    if len(set(ids)) != len(ids):
        p.append("questions: duplicate ids")
    for q in qs:
        if not q.get("id") or not q.get("question"):
            p.append(f"questions: entry without id or question: {q.get('id')}")
        if q.get("retrieval_scoreable", True) and q.get("id_kind") not in KINDS:
            p.append(f"questions: {q.get('id')} has no id_kind in {KINDS} (needs the human overlay; never guessed)")
    return p


# ----------------------------------------------------------------------------------------------- qrels

def check_qrels(qrels: dict, qs: list[dict]) -> list[str]:
    p = []
    if not qrels.get("reviewed_by"):
        p.append("qrels: no 'reviewed_by' (law 8: labels are independently reviewed; the scorer refuses them too)")
    known = {q["id"] for q in qs}
    extra = sorted(set(qrels.get("questions", {})) - known)
    if extra:
        p.append(f"qrels: ids not in the questions file: {extra}")
    return p


# ----------------------------------------------------------------------------------------------- vector source

def check_vector_source(desc: dict | None, label: str) -> list[str]:
    """The vector source must be named concretely and be local. A source that made or needs a cloud model call is refused."""
    if desc is None:
        return ["vector source: descriptor missing (REQUIRED input, decision of the human: no local embedding model or precomputed vector file exists in the repository)"]
    p = []
    kind = desc.get("kind")
    if kind in FIXTURE_ONLY_VECTOR_KINDS:
        if label != "FIXTURE":
            p.append(f"vector source: kind {kind!r} is a hash-based test embedder with no semantic meaning; allowed only with label FIXTURE")
    elif kind not in LOCAL_VECTOR_KINDS:
        p.append(f"vector source: kind must be one of {LOCAL_VECTOR_KINDS}, got {kind!r}")
    if desc.get("cloud_call_made") is not False:
        p.append("vector source: cloud_call_made must be false (no Bedrock or other cloud embedding call, at indexing or at query time)")
    if desc.get("query_embedding_requires_cloud") is not False:
        p.append("vector source: query_embedding_requires_cloud must be false (the question is embedded locally with the same model)")
    for key in ("embedding_model_id", "embedding_model_version", "dimension", "vectors_sha256", "decision_ref"):
        if desc.get(key) in (None, "", 0) or str(desc.get(key)).startswith("TBD"):
            p.append(f"vector source: {key} missing or TBD")
    blob = json.dumps(desc).lower()
    hit = [m for m in CLOUD_MARKERS if m in blob]
    if hit:
        p.append(f"vector source: descriptor mentions cloud markers {hit}")
    return p


# ----------------------------------------------------------------------------------------------- driver output

def parse_driver_lines(text: str) -> tuple[list[dict], list[str]]:
    rows, problems = [], []
    for n, line in enumerate(text.splitlines(), 1):
        if not line.strip():
            continue
        try:
            r = json.loads(line)
        except json.JSONDecodeError as e:
            problems.append(f"driver output line {n}: not JSON ({e.msg})")
            continue
        if r.get("mode") not in MODES:
            problems.append(f"driver output line {n}: mode {r.get('mode')!r} not in {MODES}")
        if not r.get("question_id"):
            problems.append(f"driver output line {n}: no question_id")
        if not isinstance(r.get("ranked", []), list):
            problems.append(f"driver output line {n}: ranked is not a list")
        rows.append(r)
    return rows, problems


def check_provenance_fields(rows: list[dict], desc: dict | None) -> list[str]:
    """Reject (never default) rows lacking run provenance. graphRunId: every row. vectorRunId: vector-only and fused.
    vectorSourceSha256: every non-graph-only row, and it must equal the descriptor's vectors_sha256."""
    p = []
    for n, r in enumerate(rows, 1):
        tag = f"row {n} (question {r.get('question_id')!r}, mode {r.get('mode')!r})"
        mode = r.get("mode")
        if not r.get("graphRunId"):
            p.append(f"driver output {tag}: graphRunId missing or empty")
        if mode != "graph-only":
            if not r.get("vectorRunId"):
                p.append(f"driver output {tag}: vectorRunId missing or empty")
            sha = r.get("vectorSourceSha256")
            if not sha:
                p.append(f"driver output {tag}: vectorSourceSha256 missing or empty")
            elif desc is not None and sha != desc.get("vectors_sha256"):
                p.append(f"driver output {tag}: vectorSourceSha256 {sha!r} differs from the descriptor's vectors_sha256")
    return p


def check_run_ids(rows: list[dict], graph_run_dir: str | None) -> tuple[list[str], str | None, str | None]:
    """One graphRunId for all rows, one vectorRunId among vector-only/fused rows, and the graphRunId must equal the runId in
    <graph-run-dir>/run/run-stats.json. Returns (problems, graph_run_id, vector_run_id)."""
    p = []
    gids = sorted({r["graphRunId"] for r in rows if r.get("graphRunId")})
    vids = sorted({r["vectorRunId"] for r in rows if r.get("mode") != "graph-only" and r.get("vectorRunId")})
    if len(gids) > 1:
        p.append(f"driver output: more than one distinct graphRunId: {gids}")
    if len(vids) > 1:
        p.append(f"driver output: more than one distinct vectorRunId among vector-only/fused rows: {vids}")
    if not graph_run_dir:
        p.append("graph run: --graph-run-dir is required")
    else:
        stats = Path(graph_run_dir) / "run" / "run-stats.json"
        if not stats.is_file():
            p.append(f"graph run: {stats} missing (not a Spark run directory)")
        else:
            try:
                local_id = json.loads(stats.read_text(encoding="utf-8")).get("runId")
            except (json.JSONDecodeError, AttributeError):
                local_id = None
            if not local_id:
                p.append(f"graph run: no runId in {stats}")
            elif gids and gids != [local_id]:
                p.append(f"driver output: graphRunId {gids} does not match the local graph run runId {local_id!r} ({stats})")
    return p, (gids[0] if len(gids) == 1 else None), (vids[0] if len(vids) == 1 else None)


def convert(driver_path: Path, questions_path: Path, out: Path, label: str, vector_source_path: Path,
            graph_run_dir: str | None = None) -> int:
    qs_raw = questions_path.read_bytes()
    qs = json.loads(qs_raw)
    desc = json.loads(vector_source_path.read_text(encoding="utf-8")) if vector_source_path.is_file() else None
    problems = check_questions(qs, label) + check_vector_source(desc, label)
    text = driver_path.read_text(encoding="utf-8")
    rows, pr = parse_driver_lines(text)
    problems += pr
    scoreable = [q["id"] for q in qs if q.get("retrieval_scoreable", True)]
    unknown = sorted({r["question_id"] for r in rows if r.get("question_id") and r["question_id"] not in {q["id"] for q in qs}})
    if unknown:
        problems.append(f"driver output: question ids not in the questions file: {unknown}")
    seen: dict[tuple, int] = {}
    for r in rows:
        k = (r.get("question_id"), r.get("mode"))
        seen[k] = seen.get(k, 0) + 1
    dup = sorted(k for k, c in seen.items() if c > 1)
    if dup:
        problems.append(f"driver output: duplicate (question, mode) lines: {dup}")
    problems += check_provenance_fields(rows, desc)
    rid_problems, graph_run_id, vector_run_id = check_run_ids(rows, graph_run_dir)
    problems += rid_problems
    if out.exists() and any(out.iterdir()):
        problems.append("out exists and is not empty: raw results are never overwritten")
    if problems:
        for x in problems:
            print("error: " + x, file=sys.stderr)
        return 2
    out.mkdir(parents=True, exist_ok=True)
    missing = {}
    for m in MODES:
        by_q = {r["question_id"]: r for r in rows if r["mode"] == m}
        missing[m] = [q for q in scoreable if q not in by_q]
        with (out / f"results-{m}.jsonl").open("x", encoding="utf-8") as f:
            for q in scoreable:
                if q in by_q:
                    f.write(json.dumps(by_q[q], ensure_ascii=False) + "\n")
    with (out / "driver-output.jsonl").open("x", encoding="utf-8", newline="") as f:
        f.write(text)
    meta = {
        "label": label, "experiment": "E", "run_kind": "OFFLINE (local graph, local vectors, no AWS)",
        "questions_sha256": sha256_bytes(qs_raw), "questions_file": str(questions_path).replace("\\", "/"),
        "driver_output_sha256": sha256_bytes(text.encode("utf-8")),
        "vector_source": desc, "vector_source_sha256": sha256_file(vector_source_path),
        "graph_run_dir": graph_run_dir, "graph_run_id": graph_run_id, "vector_run_id": vector_run_id,
        "scoreable_questions": scoreable,
        "not_scoreable_listed": [q["id"] for q in qs if not q.get("retrieval_scoreable", True)],
        "missing_pairs_listed_not_dropped": missing,
    }
    with (out / "METADATA.json").open("x", encoding="utf-8") as f:
        json.dump(meta, f, indent=2, ensure_ascii=False)
        f.write("\n")
    print(f"converted: label={label} scoreable={len(scoreable)} missing={ {m: len(v) for m, v in missing.items()} }")
    return 0


# ----------------------------------------------------------------------------------------------- CLI

def cmd_check(a) -> int:
    problems = []
    qs = None
    if not a.questions or not a.questions.is_file():
        problems.append(f"questions: file missing: {a.questions}")
    else:
        qs = json.loads(a.questions.read_text(encoding="utf-8"))
        problems += check_questions(qs, a.label)
    if not a.qrels or not a.qrels.is_file():
        problems.append(f"qrels: file missing: {a.qrels} (REQUIRED, authored or independently reviewed by the human)")
    elif qs:
        problems += check_qrels(json.loads(a.qrels.read_text(encoding="utf-8")), qs)
    desc = json.loads(a.vector_source.read_text(encoding="utf-8")) if a.vector_source and a.vector_source.is_file() else None
    problems += check_vector_source(desc, a.label)
    if not a.graph_run_dir or not Path(a.graph_run_dir).is_dir():
        problems.append(f"graph: local Spark v2 run directory missing: {a.graph_run_dir}")
    elif not (Path(a.graph_run_dir) / "run" / "run-stats.json").is_file():
        problems.append(f"graph: {a.graph_run_dir}/run/run-stats.json missing (not a Spark run directory)")
    for x in problems:
        print("MISSING/INVALID: " + x)
    print(f"check: {len(problems)} problem(s)")
    return 2 if problems else 0


def cmd_extract(a) -> int:
    bench = json.loads(a.benchmark.read_text(encoding="utf-8"))
    kinds = json.loads(a.id_kinds.read_text(encoding="utf-8")) if a.id_kinds else None
    qs = extract_questions(bench, kinds)
    if a.out.exists():
        print("error: --out exists; never overwritten", file=sys.stderr)
        return 2
    a.out.parent.mkdir(parents=True, exist_ok=True)
    with a.out.open("x", encoding="utf-8") as f:
        json.dump(qs, f, indent=2, ensure_ascii=False)
        f.write("\n")
    print(f"extracted {len(qs)} questions, scoreable {sum(q['retrieval_scoreable'] for q in qs)}, with id_kind {sum(q['id_kind'] is not None for q in qs)}, benchmarkVersion {bench.get('benchmarkVersion')}")
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    e = sub.add_parser("extract-questions")
    e.add_argument("--benchmark", required=True, type=Path)
    e.add_argument("--id-kinds", type=Path)
    e.add_argument("--out", required=True, type=Path)
    c = sub.add_parser("check")
    c.add_argument("--questions", type=Path)
    c.add_argument("--qrels", type=Path)
    c.add_argument("--vector-source", type=Path)
    c.add_argument("--graph-run-dir")
    c.add_argument("--label", required=True, choices=LABELS)
    v = sub.add_parser("convert")
    v.add_argument("--driver-output", required=True, type=Path)
    v.add_argument("--questions", required=True, type=Path)
    v.add_argument("--vector-source", required=True, type=Path)
    v.add_argument("--graph-run-dir", required=True)
    v.add_argument("--out", required=True, type=Path)
    v.add_argument("--label", required=True, choices=LABELS)
    a = ap.parse_args(argv)
    if a.cmd == "extract-questions":
        return cmd_extract(a)
    if a.cmd == "check":
        return cmd_check(a)
    return convert(a.driver_output, a.questions, a.out, a.label, a.vector_source, a.graph_run_dir)


if __name__ == "__main__":
    sys.exit(main())
