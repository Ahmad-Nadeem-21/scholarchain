#!/usr/bin/env python3
"""Experiment E scorer (experiment-engineer): Recall@K, Precision@K, MRR, nDCG@K per retrieval mode.
Local only, standard library only. Reads raw results and the versioned qrels; writes derived tables.

Usage:
  python experiments/E/tools/score_e.py --qrels experiments/E/qrels-e-v1.json --results experiments/E/raw/S2 --out experiments/E/derived/S2 [--label REAL-DATA]

Inputs
  qrels:   {"version": "...", "reviewed_by": "<name/role, independent of the prompt under evaluation>",
            "questions": {"<question_id>": {"relevant": {"<id>": <grade 0..3>, ...}}}}
  results: <dir>/results-<mode>.jsonl, lines {question_id, mode, latency_ms, ranked: [{id, score}], error}
Label: read from <results>/METADATA.json "label" unless --label is given; REAL-DATA or FIXTURE only.
Exit codes: 0 ok; 2 usage/input error (qrels not reviewed, label missing, out inside results).
"""
from __future__ import annotations

import argparse
import csv
import json
import math
import statistics
import sys
from pathlib import Path

KS = (1, 3, 5, 10)
LABELS = ("REAL-DATA", "FIXTURE")


def dcg(grades: list[int], k: int) -> float:
    return sum((2 ** g - 1) / math.log2(i + 2) for i, g in enumerate(grades[:k]))


def score_question(ranked: list[str], rel: dict[str, int]) -> dict:
    relevant = {i for i, g in rel.items() if g >= 1}
    out = {}
    for k in KS:
        top = ranked[:k]
        hits = sum(1 for i in top if i in relevant)
        out[f"recall@{k}"] = hits / len(relevant)
        out[f"precision@{k}"] = hits / k
        ideal = dcg(sorted(rel.values(), reverse=True), k)
        out[f"ndcg@{k}"] = dcg([rel.get(i, 0) for i in top], k) / ideal if ideal > 0 else 0.0
    rr = 0.0
    for pos, i in enumerate(ranked, 1):
        if i in relevant:
            rr = 1.0 / pos
            break
    out["rr"] = rr
    return out


def pctl(xs: list[float], p: float) -> float:
    if not xs:
        return float("nan")
    s = sorted(xs)
    return s[max(0, math.ceil(p * len(s)) - 1)]


def write_csv(path: Path, header, rows):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(header)
        w.writerows(rows)


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--qrels", required=True, type=Path)
    ap.add_argument("--results", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--label", choices=LABELS)
    a = ap.parse_args(argv)
    res_dir, out = a.results.resolve(), a.out.resolve()
    if res_dir == out or res_dir in out.parents:
        print("error: --out must not be inside the raw results directory", file=sys.stderr)
        return 2
    qrels = json.loads(a.qrels.read_text(encoding="utf-8"))
    if not qrels.get("reviewed_by"):
        print("error: qrels has no 'reviewed_by' (law 8: labels need independent review)", file=sys.stderr)
        return 2
    label = a.label
    if label is None:
        mp = res_dir / "METADATA.json"
        label = json.loads(mp.read_text(encoding="utf-8")).get("label") if mp.is_file() else None
    if label not in LABELS:
        print(f"error: label must be one of {LABELS} (METADATA.json or --label)", file=sys.stderr)
        return 2
    qs = qrels["questions"]
    scoreable = {q: v["relevant"] for q, v in qs.items() if any(g >= 1 for g in v.get("relevant", {}).values())}
    excluded = sorted(set(qs) - set(scoreable))
    files = sorted(res_dir.glob("results-*.jsonl"))
    if not files:
        print("error: no results-<mode>.jsonl in the results directory", file=sys.stderr)
        return 2
    per_q, per_mode, notes = [], [], {"label": label, "qrels_version": qrels.get("version"), "reviewed_by": qrels.get("reviewed_by"),
                                       "excluded_no_relevant": excluded, "modes": {}}
    metric_names = [f"{m}@{k}" for m in ("recall", "precision", "ndcg") for k in KS] + ["rr"]
    for f in files:
        mode = f.stem[len("results-"):]
        rows = {}
        for line in f.read_text(encoding="utf-8").splitlines():
            if line.strip():
                r = json.loads(line)
                rows[r["question_id"]] = r
        agg = {m: [] for m in metric_names}
        lat, errors, missing = [], [], []
        for q, rel in sorted(scoreable.items()):
            r = rows.get(q)
            if r is None:
                missing.append(q)
                s = score_question([], rel)       # no result counts as zero, and is listed
            elif r.get("error"):
                errors.append(q)
                s = score_question([], rel)
            else:
                s = score_question([x["id"] for x in r.get("ranked", [])], rel)
                if r.get("latency_ms") is not None:
                    lat.append(float(r["latency_ms"]))
            per_q.append([label, mode, q] + [round(s[m], 4) for m in metric_names] + [r.get("latency_ms", "") if r else "", "ERROR" if q in errors else ("MISSING" if q in missing else "")])
            for m in metric_names:
                agg[m].append(s[m])
        per_mode.append([label, mode, len(scoreable)] + [round(statistics.fmean(agg[m]), 4) if agg[m] else "" for m in metric_names] +
                        [round(statistics.median(lat), 1) if lat else "", round(pctl(lat, 0.95), 1) if lat else "", len(errors), len(missing)])
        notes["modes"][mode] = {"questions_scored": len(scoreable), "errors": errors, "missing": missing}
    hdr_q = ["label", "mode", "question_id"] + metric_names + ["latency_ms", "flag"]
    hdr_m = ["label", "mode", "questions"] + [("mrr" if m == "rr" else m) for m in metric_names] + ["latency_median_ms", "latency_p95_ms", "errors", "missing"]
    write_csv(out / "e_per_question.csv", hdr_q, per_q)
    write_csv(out / "e_per_mode.csv", hdr_m, per_mode)
    (out / "e_notes.json").write_text(json.dumps(notes, indent=2) + "\n", encoding="utf-8")
    print(f"label={label} modes={[f.stem[8:] for f in files]} scoreable={len(scoreable)} excluded={len(excluded)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
