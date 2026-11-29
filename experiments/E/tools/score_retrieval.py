#!/usr/bin/env python3
"""Experiment E retrieval metrics (experiment-engineer): recall@k, MRR, nDCG@k per mode and query type, with percentile
bootstrap confidence intervals over queries and paired mode comparisons. Local, stdlib only; reads a labels directory
(E-RELEVANCE-v1) and a results run directory (E-RESULTS-v1); writes derived tables into a NEW directory.

Usage:
  python experiments/E/tools/score_retrieval.py --labels-dir experiments/E/labels/E-RELEVANCE-v1 \
      --results-dir experiments/E/raw/<run id> --out experiments/E/derived/<run id> \
      [--level key|entity] [--loaded-keys FILE] [--key-map FILE.jsonl] [--ks 1,3,5,10] [--bootstrap 1000] [--seed 20261126]

Definitions (as experiments/E/manifest.yaml): relevant = grade >= 1. recall@k = relevant items in the top k / all relevant
items (so it is capped below 1 when a query has more than k relevant items). MRR = mean of 1/rank of the first relevant
item (0 when none). nDCG@k: gain 2^grade - 1, discount log2(rank + 1), divided by the ideal DCG of the query's grades.
A query with an error, an abstention or no result line scores 0 and is flagged (never dropped). A query with no relevant
item left (after --loaded-keys) is excluded and listed.
--level entity: the ranked keys and the labels are collapsed to (index type, entity id) through key-index.jsonl (first rank
of an entity counts, grade = best grade of its keys); use it to compare windows-agnostic entity retrieval.
--loaded-keys: file with one vector key per line (the keys actually loaded); relevant items not loaded are removed from the
qrels before scoring, so a partial load is not scored as a miss.
--key-map: JSONL {"from": label key, "to": runner key}, applied to the labels (use if the vector key format changes).
Bootstrap: percentile interval (2.5 and 97.5) of the mean over queries resampled with replacement, seeded and deterministic;
paired comparisons resample the same queries for both modes. Types are small (30 to 60 queries): read the intervals, not the
point values. Exit codes: 0 ok; 2 usage/input error.
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import random
import statistics
import sys
from collections import defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import retrieval_contract as C  # noqa: E402


class ScoreError(Exception):
    pass


# ---------------------------------------------------------------- metrics (pure)
def dcg(grades: list[int], k: int) -> float:
    return sum((2 ** g - 1) / math.log2(i + 2) for i, g in enumerate(grades[:k]))


def query_metrics(ranked: list[str], rel: dict[str, int], ks) -> dict:
    relevant = {x for x, g in rel.items() if g >= 1}
    out = {}
    for k in ks:
        hits = sum(1 for x in ranked[:k] if x in relevant)
        out[f"recall@{k}"] = hits / len(relevant)
        ideal = dcg(sorted(rel.values(), reverse=True), k)
        out[f"ndcg@{k}"] = dcg([rel.get(x, 0) for x in ranked[:k]], k) / ideal if ideal > 0 else 0.0
    out["mrr"] = next((1.0 / i for i, x in enumerate(ranked, 1) if x in relevant), 0.0)
    return out


def _rng(seed: int, tag: str) -> random.Random:
    return random.Random(int(hashlib.sha256(f"{seed}|{tag}".encode()).hexdigest()[:16], 16))


def bootstrap_ci(values: list[float], B: int, seed: int, tag: str = "") -> tuple[float, float]:
    n = len(values)
    if n == 0:
        return (float("nan"), float("nan"))
    if n == 1 or B <= 0:
        return (values[0], values[0]) if n == 1 else (statistics.fmean(values),) * 2
    rng = _rng(seed, tag)
    means = sorted(sum(values[int(rng.random() * n)] for _ in range(n)) / n for _ in range(B))
    return (means[int(B * 0.025)], means[min(B - 1, math.ceil(B * 0.975) - 1)])


def paired_ci(a: list[float], b: list[float], B: int, seed: int, tag: str = "") -> tuple[float, float]:
    return bootstrap_ci([x - y for x, y in zip(a, b)], B, seed, tag)


def pctl(xs: list[float], p: float) -> float:
    s = sorted(xs)
    return s[max(0, math.ceil(p * len(s)) - 1)] if s else float("nan")


CAVEAT = ("(1) graph-only replays the label rules: the labels (build_relevance_labels.py) and the graph-only retriever share the same rules, so graph-only scores "
          "are a CEILING / ORACLE, not evidence for H1 or for retrieval quality. E-RELEVANCE-v1's labels manifest.json predates this disclosure and is unchanged (immutable). "
          "(2) structural labels over graph-generated summaries; lexical-overlap types (see labels manifest leakage.probe_per_type) are ceiling checks. "
          "(3) The runtime fused mode (RetrievalMode.FUSED, 'fused') is NOT EVALUATED in Experiment E (" + C.NOT_EVALUATED_MODES["fused"] + "), so the runtime-fused hypothesis is NOT EVALUATED. "
          "'rank-fusion' (reciprocal rank fusion " + C.RRF_VERSION + f", k={C.RRF_K}, listDepth {C.RRF_LIST_DEPTH}) is THE evaluated fused method; it is evaluation-only and "
          "EXPLORATORY, so H1-type claims restated against it are exploratory, never reported as the runtime FUSED. "
          "(4) A mode with no ok line is skipped and listed as NOT EVALUATED; it never enters the paired-difference table.")


# ---------------------------------------------------------------- loading
def verify_labels(d: Path) -> None:
    sums = d / "SHA256SUMS"
    if not sums.is_file():
        raise ScoreError(f"{sums} missing")
    listed: set[str] = set()
    for line in sums.read_text(encoding="utf-8").splitlines():
        digest, _, name = line.partition("  ")
        listed.add(name)
        if hashlib.sha256((d / name).read_bytes()).hexdigest() != digest:
            raise ScoreError(f"label file {name} does not match SHA256SUMS (labels are versioned and immutable)")
    extra = sorted(p.name for p in d.iterdir() if p.name != "SHA256SUMS" and p.name not in listed)
    if extra:
        raise ScoreError(f"labels directory holds files not listed in SHA256SUMS: {extra} (labels are versioned and immutable)")


def load_labels(d: Path, key_map: dict[str, str], loaded: set[str] | None):
    queries = {q["query_id"]: q for q in C.read_jsonl(d / "queries.jsonl")}
    qrels = {r["query_id"]: r for r in C.read_jsonl(d / "qrels.jsonl")}
    kidx = {}
    for r in C.read_jsonl(d / "key-index.jsonl"):
        kidx[key_map.get(r["key"], r["key"])] = (r["index_type"], r["entity_id"])
    rel = {}
    for qid, r in qrels.items():
        rel[qid] = {key_map.get(it["key"], it["key"]): it["grade"] for it in r["relevant"]}
    removed = {}
    if loaded is not None:
        for qid in rel:
            gone = sorted(k for k in rel[qid] if k not in loaded)
            if gone:
                removed[qid] = len(gone)
                rel[qid] = {k: g for k, g in rel[qid].items() if k in loaded}
    return queries, rel, kidx, removed


def collapse(ranked: list[str], rel: dict[str, int], kidx: dict) -> tuple[list[str], dict[str, int], int]:
    unknown = 0
    def ent(k):
        nonlocal unknown
        if k not in kidx:
            unknown += 1
            return ("?", k)
        return kidx[k]
    seen, r2 = set(), []
    for k in ranked:
        e = ent(k)
        if e not in seen:
            seen.add(e)
            r2.append("|".join(e))
    g2 = {}
    for k, g in rel.items():
        e = "|".join(ent(k))
        g2[e] = max(g, g2.get(e, 0))
    return r2, g2, unknown


# ---------------------------------------------------------------- main scoring
def score(labels_dir: Path, results_dir: Path, level="key", loaded=None, key_map=None, ks=(1, 3, 5, 10), B=1000, seed=20261126):
    verify_labels(labels_dir)
    queries, rel, kidx, removed = load_labels(labels_dir, key_map or {}, loaded)
    meta = json.loads((results_dir / "run-meta.json").read_text(encoding="utf-8"))
    C.validate_meta(meta)
    files = {f.stem[len("results-"):]: f for f in sorted(results_dir.glob("results-*.jsonl"))}
    if not files:
        raise ScoreError("no results-<mode>.jsonl in the results directory")
    scoreable = sorted(q for q in queries if any(g >= 1 for g in rel.get(q, {}).values()))
    excluded = sorted(set(queries) - set(scoreable))
    names = [f"recall@{k}" for k in ks] + [f"ndcg@{k}" for k in ks] + ["mrr"]
    per_q, flags, unknown_keys = [], defaultdict(dict), 0
    loaded_rows, not_evaluated = {}, {}
    for mode, f in files.items():
        rows = {}
        for r in C.read_jsonl(f):
            C.validate_result(r, meta["run_id"])
            if r["mode"] != mode:
                raise ScoreError(f"{f.name} holds a line of mode {r['mode']}")
            if r["query_id"] in rows:
                raise ScoreError(f"{mode}: query {r['query_id']} appears twice")
            if r["query_id"] not in queries:
                raise ScoreError(f"{mode}: unknown query {r['query_id']}")
            rows[r["query_id"]] = r
        n_ok = sum(1 for r in rows.values() if r["status"] == "ok")
        if n_ok == 0:     # all-error / all-abstained / empty: scoring it would report a fabricated 0 as a result
            not_evaluated[mode] = (f"NOT EVALUATED: zero ok lines ({len(rows)} lines, "
                                   f"{sum(r['status'] == 'error' for r in rows.values())} error, {sum(r['status'] == 'abstained' for r in rows.values())} abstained)")
            continue
        loaded_rows[mode] = rows
    for md in meta["modes"]:
        if md not in files:
            not_evaluated[md] = "NOT EVALUATED: declared in the run meta but no results file"
    if not loaded_rows:
        raise ScoreError(f"no mode has an ok line: {not_evaluated}")
    files = {m: f for m, f in files.items() if m in loaded_rows}
    for mode in files:
        rows = loaded_rows[mode]
        for qid in scoreable:
            r = rows.get(qid)
            flag = "MISSING" if r is None else ("ERROR" if r["status"] == "error" else ("ABSTAINED" if r["status"] == "abstained" else ""))
            ranked = [x["key"] for x in r["ranked"]] if r and r["status"] == "ok" else []
            g = rel[qid]
            if level == "entity":
                ranked, g, u = collapse(ranked, g, kidx)
                unknown_keys += u
            m = query_metrics(ranked, g, ks)
            per_q.append(dict(mode=mode, query_id=qid, type=queries[qid]["type"], flag=flag, latency_ms=(r["latency_ms"] if r else None), **m))
    # aggregation
    agg, lat = [], []
    types = sorted({q["type"] for q in queries.values()})
    for mode in files:
        for t in types + ["ALL"]:
            rows = [x for x in per_q if x["mode"] == mode and (t == "ALL" or x["type"] == t)]
            if not rows:
                continue
            d = {"mode": mode, "mode_label": C.MODE_LABELS.get(mode, mode), "mode_version": C.MODE_VERSIONS.get(mode, "n/a"), "type": t, "queries": len(rows), "errors": sum(x["flag"] == "ERROR" for x in rows),
                 "abstained": sum(x["flag"] == "ABSTAINED" for x in rows), "missing": sum(x["flag"] == "MISSING" for x in rows)}
            for n in names:
                vals = [x[n] for x in rows]
                lo, hi = bootstrap_ci(vals, B, seed, f"{mode}|{t}|{n}")
                d[n], d[n + "_ci_lo"], d[n + "_ci_hi"] = statistics.fmean(vals), lo, hi
            agg.append(d)
        ok = [x["latency_ms"] for x in per_q if x["mode"] == mode and x["flag"] == "" and x["latency_ms"] is not None]
        lat.append({"mode": mode, "ok_queries": len(ok), "latency_median_ms": statistics.median(ok) if ok else float("nan"), "latency_p95_ms": pctl(ok, 0.95)})
    paired = []
    modes = list(files)
    for i, ma in enumerate(modes):
        for mb in modes[i + 1:]:
            for t in types + ["ALL"]:
                A = {x["query_id"]: x for x in per_q if x["mode"] == ma and (t == "ALL" or x["type"] == t)}
                Bm = {x["query_id"]: x for x in per_q if x["mode"] == mb and (t == "ALL" or x["type"] == t)}
                common = sorted(set(A) & set(Bm))
                if not common:
                    continue
                cnt = {f"{k}_{s}": sum(1 for q in common if src[q]["flag"] == fl)
                       for s, src in (("a", A), ("b", Bm)) for k, fl in (("errors", "ERROR"), ("missing", "MISSING"), ("abstained", "ABSTAINED"))}
                for n in [f"recall@{ks[-1]}", f"ndcg@{ks[-1]}", "mrr"]:
                    a, b = [A[q][n] for q in common], [Bm[q][n] for q in common]
                    lo, hi = paired_ci(a, b, B, seed, f"{ma}-{mb}|{t}|{n}")
                    paired.append({"mode_a": ma, "mode_b": mb, "type": t, "metric": n, "queries": len(common), **cnt,
                                   "mean_diff_a_minus_b": statistics.fmean(a) - statistics.fmean(b), "ci_lo": lo, "ci_hi": hi})
    notes = {"labels_version": json.loads((labels_dir / "manifest.json").read_text(encoding="utf-8"))["version"], "label_class": "structural",
             "human_labels": "none (human-labels.jsonl empty)", "reviewed_by": None, "run_id": meta["run_id"], "run_label": meta["label"],
             "level": level, "ks": list(ks), "bootstrap_B": B, "seed": seed, "queries_scored": len(scoreable), "excluded_no_relevant_item": excluded,
             "relevant_items_removed_as_not_loaded": removed, "loaded_keys_filter": loaded is not None, "unknown_keys_at_entity_level": unknown_keys,
             "modes": modes, "anchors_used": meta["anchors_used"], "embedding": meta["embedding"], "graph_run_id": meta["graph_run_id"],
             "vector_run_id": meta["vector_run_id"], "repo_commit": meta["repo_commit"],
             "mode_labels": {m: C.MODE_LABELS[m] for m in modes}, "mode_versions": {m: C.MODE_VERSIONS[m] for m in modes},
             "mode_definitions": {m: C.MODE_DEFINITIONS[m] for m in modes},
             "modes_not_evaluated": {**{m: r for m, r in C.NOT_EVALUATED_MODES.items()}, **not_evaluated},
             "fused_runtime_hypothesis": "NOT EVALUATED (" + C.NOT_EVALUATED_MODES["fused"] + ")",
             "caveat": CAVEAT}
    return per_q, agg, lat, paired, notes


def write_csv(p: Path, rows: list[dict]) -> None:
    if not rows:
        C.write_new(p, "")
        return
    cols = list(rows[0])
    with p.open("x", encoding="utf-8", newline="") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(cols)
        for r in rows:
            w.writerow([("" if r[c] is None else (f"{r[c]:.6f}" if isinstance(r[c], float) else r[c])) for c in cols])


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--labels-dir", required=True, type=Path)
    ap.add_argument("--results-dir", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--level", choices=("key", "entity"), default="key")
    ap.add_argument("--loaded-keys", type=Path)
    ap.add_argument("--key-map", type=Path)
    ap.add_argument("--ks", default="1,3,5,10")
    ap.add_argument("--bootstrap", type=int, default=1000)
    ap.add_argument("--seed", type=int, default=20261126)
    a = ap.parse_args(argv)
    try:
        res, out = a.results_dir.resolve(), a.out.resolve()
        if res == out or res in out.parents:
            raise ScoreError("--out must not be inside the raw results directory")
        if out.exists() and (not out.is_dir() or any(out.iterdir())):
            raise ScoreError(f"refusing to write into existing non-empty path {a.out} (derived outputs of another run are never overwritten)")
        ks = tuple(int(x) for x in a.ks.split(","))
        loaded = {l.strip() for l in a.loaded_keys.read_text(encoding="utf-8").splitlines() if l.strip()} if a.loaded_keys else None
        kmap = {r["from"]: r["to"] for r in C.read_jsonl(a.key_map)} if a.key_map else None
        per_q, agg, lat, paired, notes = score(a.labels_dir, a.results_dir, a.level, loaded, kmap, ks, a.bootstrap, a.seed)
        out.mkdir(parents=True, exist_ok=True)
        write_csv(out / "e_per_query.csv", per_q)
        write_csv(out / "e_per_mode_type.csv", agg)
        write_csv(out / "e_latency.csv", lat)
        write_csv(out / "e_paired.csv", paired)
        C.write_new(out / "e_notes.json", json.dumps(notes, indent=2, sort_keys=True) + "\n")
    except (ScoreError, C.ContractError, OSError, KeyError, ValueError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    print(f"scored {notes['queries_scored']} queries, modes={notes['modes']}, excluded={len(notes['excluded_no_relevant_item'])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
