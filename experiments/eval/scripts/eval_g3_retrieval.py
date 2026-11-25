"""Group 3: retrieval. STATUS: PRELIMINARY.

Real-data S3-Vectors-only and fused retrieval are NOT EVALUATED (no real-data vectors were loaded; only
19 fixture vectors exist, Phase 14). This script (a) reports the existing graph-only / fixture retrieval
evidence with its evidence class, and (b) is the harness that scores a frozen retrieval run once one exists:

  python experiments/eval/scripts/eval_g3_retrieval.py --run FILE.json

FILE.json (frozen output of a retrieval run; this script makes no AWS or model call):
  {"run": "<id>", "evidence_class": "REAL-DATA (LOCAL)", "k": [1,5,10],
   "questions": [{"id": "q1", "relevant": ["ev:a", "ev:b"],
                  "results": {"graph": ["ev:a", ...], "vector": [...], "fused": [...]}}]}
Relevance labels must be versioned and independently reviewed (law 8); this script never creates them.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import RAW, RESULTS, md_table, ratio, rel, write_json, write_text  # noqa: E402


def recall_at_k(ranked, relevant, k):
    rel = set(relevant)
    return ratio(len(rel & set(ranked[:k])), len(rel))


def precision_at_k(ranked, relevant, k):
    top = ranked[:k]
    return ratio(len(set(top) & set(relevant)), len(top))


def reciprocal_rank(ranked, relevant):
    rel = set(relevant)
    for i, x in enumerate(ranked, 1):
        if x in rel:
            return 1.0 / i
    return 0.0


def score_run(run: dict):
    ks = run.get("k", [1, 5, 10])
    modes = sorted({m for q in run["questions"] for m in q["results"]})
    out = {}
    for m in modes:
        qs = [q for q in run["questions"] if m in q["results"] and q["relevant"]]
        row = {"questions_scored": len(qs), "mrr": ratio(sum(reciprocal_rank(q["results"][m], q["relevant"]) for q in qs), len(qs))}
        for k in ks:
            r = [recall_at_k(q["results"][m], q["relevant"], k) for q in qs]
            p = [precision_at_k(q["results"][m], q["relevant"], k) for q in qs]
            row[f"recall@{k}"] = ratio(sum(x for x in r if x is not None), len(r))
            row[f"precision@{k}"] = ratio(sum(x for x in p if x is not None), len([x for x in p if x is not None]))
        out[m] = row
    return out


def existing_evidence():
    b1 = json.load(open(RAW / "g3_retrieval/benchmark-part1.json", encoding="utf-8"))
    b2 = json.load(open(RAW / "g3_retrieval/benchmark-part2.json", encoding="utf-8"))
    rep = (RAW / "g3_retrieval/phase9-test-report-02-t2.md").read_text(encoding="utf-8").splitlines()
    recorded = {}
    for ln in rep:
        m = re.match(r"\|\s*([^|]+?)\s*\|\s*(\d+)/(\d+)\s*\|\s*$", ln)
        if m:
            recorded[m.group(1).strip()] = f"{m.group(2)}/{m.group(3)}"
    e = b2["entries"]
    has_g = sum(1 for x in e if x.get("graph"))
    has_s = sum(1 for x in e if x.get("semantic"))
    # The FROZEN copy (listed in raw/SHA256SUMS), never the live docs/ file.
    p15 = (RAW / "g6_factory/agent-runs/phase-15/prompt.md").read_text(encoding="utf-8").splitlines()
    vec_line = next((i + 1 for i, ln in enumerate(p15) if "19 vectors" in ln), None)
    return dict(
        evidence_class="FIXTURE (scripted claims, in-process fixture graph and embeddings; docs/evidence-classes.md)",
        benchmark_part1=dict(version=b1["benchmarkVersion"], questions=len(b1["questions"]),
                             retrieval_columns="TODO-T2 in part 1 (graph and semantic retrieval are scored in part 2)"),
        benchmark_part2=dict(version=b2["benchmarkVersion"], entries=len(e), entries_with_expected_graph_descriptors=has_g,
                             entries_with_expected_semantic_descriptors=has_s),
        recorded_phase9_t2_scores_as_recorded=recorded,
        recorded_note="Scores are copied from docs/agent-runs/phase-09/test-report-02-t2.md (2026-10-31, benchmark of 40 questions at that time: "
                      "28 from part 1 plus E01-E12). The benchmark has since grown to %d entries (E01-E20 and re-pinning in Phase 15 D-10); "
                      "these recorded scores were NOT re-run in Phase 16 and the per-suite result of the 2026-11-23 full sbt check is not recorded." % len(e),
        fixture_vectors=dict(count=19, source=f"as recorded (experiments/eval/raw/g6_factory/agent-runs/phase-15/prompt.md:{vec_line}, frozen copy of docs/agent-runs/phase-15/prompt.md): '19 vectors (fixture only)'",
                             verified_line_found=vec_line is not None),
        graph_only_real_data="NOT EVALUATED: the real-data graph exists locally (Spark v2 run) but no retrieval run with relevance labels over it was executed and no versioned relevance labels exist (D-40 item 5: Experiment E deferred).",
        vector_only_real_data="NOT EVALUATED: no real-data vectors were loaded (the only vector evidence is 19 fixture vectors in Phase 14, and a dimension-8 test-embedder rehearsal of 9,000 rows in memory, class FIXTURE).",
        fused_real_data="NOT EVALUATED: depends on both of the above.",
        s3_vector_target="Course-spec target of at least 10,000 vectors in S3 Vectors: NOT MET (docs/evidence-classes.md, Phase 8 table).")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run", default=None, help="frozen retrieval run JSON (see module docstring)")
    ap.add_argument("--out", default=str(RESULTS / "g3_retrieval"))
    a = ap.parse_args()
    res = dict(group=3, status="PRELIMINARY",
               status_reason="no real-data vectors were loaded; real-data retrieval modes are NOT EVALUATED and the harness awaits a frozen run",
               existing_evidence=existing_evidence())
    if a.run:
        run = json.load(open(a.run, encoding="utf-8"))
        res["scored_run"] = dict(run=run.get("run"), evidence_class=run.get("evidence_class"), file=rel(a.run), scores=score_run(run))
    else:
        res["scored_run"] = "NOT EVALUATED: no --run supplied; no real-data retrieval run exists yet"
    out = Path(a.out)
    write_json(out / "g3_retrieval_results.json", res)
    ee = res["existing_evidence"]
    md = ["# Group 3: retrieval (PRELIMINARY)\n",
          "Real-data S3-Vectors-only and fused retrieval: **NOT EVALUATED** (no real-data vectors loaded; only 19 fixture vectors, Phase 14).\n",
          "\n## Existing evidence (class FIXTURE), as recorded\n",
          md_table(["item", "value"], [["benchmark part 1 questions", ee["benchmark_part1"]["questions"]],
                                      ["benchmark part 2 entries", ee["benchmark_part2"]["entries"]],
                                      ["part 2 entries with graph descriptors", ee["benchmark_part2"]["entries_with_expected_graph_descriptors"]],
                                      ["part 2 entries with semantic descriptors", ee["benchmark_part2"]["entries_with_expected_semantic_descriptors"]]] +
                   [[f"recorded (Phase 9 T2): {k}", v] for k, v in ee["recorded_phase9_t2_scores_as_recorded"].items()])]
    write_text(out / "g3_retrieval_tables.md", "\n".join(md))
    print("g3: existing evidence written; scored_run:", "yes" if a.run else "none")


if __name__ == "__main__":
    main()
