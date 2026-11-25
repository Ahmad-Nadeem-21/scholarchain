"""Freeze every input of the Phase 16 evaluation (run ONCE, before any result is computed).

* Copies small inputs into experiments/eval/raw/ (never overwrites: an existing destination
  with different bytes is an error, because raw files are immutable).
* Records pointer + sha256 + size in raw/POINTERS.tsv for inputs that are too large, are
  gitignored local data, or already live in an immutable committed raw tree.
* Writes raw/SHA256SUMS for every copied file (verify: `cd raw && sha256sum -c SHA256SUMS`).

Usage:
  python experiments/eval/scripts/freeze.py --resolve-dir <dir with decisions.jsonl,errors.jsonl,summary.json> \
         --resolve-log <resolve.log>
Reads only. No AWS call, no model call.
"""
from __future__ import annotations

import argparse
import json
import re
import shutil
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import RAW, REPO, rel, sha256_file, write_json  # noqa: E402

ER = "modules/entity-resolution"

COPIES = [  # (group, repo-relative source, raw-relative destination)
    ("g1", f"{ER}/gold/queue/er-review-queue-v2.jsonl", "g1_er/queue-v2/er-review-queue-v2.jsonl"),
    ("g1", f"{ER}/gold/queue/er-review-queue-v2.strata.jsonl", "g1_er/queue-v2/er-review-queue-v2.strata.jsonl"),
    ("g1", f"{ER}/gold/queue/er-review-queue-v2.manifest.json", "g1_er/queue-v2/er-review-queue-v2.manifest.json"),
    ("g1", f"{ER}/src/main/resources/scholarchain/entity-resolution/policy/er-policy-v2.json", "g1_er/policy/er-policy-v2.json"),
    ("g1", f"{ER}/eval-results/gold-er-policy-v2/eval-report.json", "g1_er/phase5-holdout-eval/eval-report.json"),
    ("g1", f"{ER}/eval-results/gold-er-policy-v2/eval-summary.txt", "g1_er/phase5-holdout-eval/eval-summary.txt"),
    ("g1", "experiments/A/raw/LOCAL-REHEARSAL/er/summary.json", "g1_er/real-n10000/summary.json"),
    ("g1", "experiments/A/raw/LOCAL-REHEARSAL/er/er-run.log", "g1_er/real-n10000/er-run.log"),
    ("g2", ".ops/gate-spark.log", "g2_graph/gate-spark.log"),
    ("g3", "tests/resources/phase9/benchmark-part1.json", "g3_retrieval/benchmark-part1.json"),
    ("g3", "tests/resources/phase9/benchmark-part2.json", "g3_retrieval/benchmark-part2.json"),
    ("g3", "docs/agent-runs/phase-09/test-report-02-t2.md", "g3_retrieval/phase9-test-report-02-t2.md"),
    ("g4", "tests/target/bedrock-spike/spike-2026-11-18T032904812249900Z.json", "g4_answers/spike-nova-v5-fix.json"),
    ("g4", "tests/resources/phase9/benchmark-part1.json", "g4_answers/benchmark-part1.json"),
    ("g4", "experiments/D/questions-d-v1.json", "g4_answers/questions-d-v1.json"),
    ("g7", ".claude/.last-test-run", "g7_repro/last-test-run-marker.txt"),
]

# Pointer-only inputs: committed immutable raw trees, or too large / local-only.
POINTERS = [  # (group, repo-relative path, note)
    ("g1", ".ops/rehearsal/er-out/decisions.jsonl", "real n10000 ER decisions run:v1:03aa19cf03437758a0da587d01b59ee5; 861 MB; gitignored local"),
    ("g2", "experiments/A/raw/LOCAL-REHEARSAL/spark-v2/run/run-stats.json", "Spark v2 run stats (committed)"),
    ("g2", "experiments/A/raw/LOCAL-REHEARSAL/spark-v2/run/run-manifest.json", "Spark v2 run manifest (committed)"),
    ("g2", "experiments/A/raw/LOCAL-REHEARSAL/README.md", "rehearsal record (committed)"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/cw-emr-H-CoreNodesRunning.json", "EMR scale-out series"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/cw-emr-H-CoreNodesRequested.json", "EMR scale-out series"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/cw-emr-H-ContainerPending.json", "EMR scale-out series"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/cw-emr-H-ContainerAllocated.json", "EMR scale-out series"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/emr-H-steps.json", "EMR step times"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/emr-H-describe.json", "EMR cluster record"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/timeline.txt", "session timeline incl. recorded cost note"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/pipeline-dev-c88028a22be4-20261123T052749Z/pipeline-evidence.env", "Step Functions execution evidence"),
    ("g5", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/experiments/exp-a-emr-c88028a22be4-20261123T052728Z/run-record.env", "experiment record"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/hadoop/hadoop-run.log", "n10000 local Hadoop log"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-v1/spark-start.txt", "epoch start"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-v1/spark-end.txt", "epoch end"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-template-rerun/spark-template-start.txt", "epoch start"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-template-rerun/spark-template-end.txt", "epoch end"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-v2/spark-v2-start.txt", "epoch start"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-v2/spark-v2-end.txt", "epoch end"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-v1/run/run-stats.json", "stage durations"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-template-rerun/run/run-stats.json", "stage durations"),
    ("g5", "experiments/A/raw/LOCAL-REHEARSAL/spark-v2/run/run-stats.json", "stage durations"),
    ("g5", "experiments/A/local-n100000/raw/timings.tsv", "n100000 local timings"),
    ("g5", "experiments/A/local-n100000/raw/exit-codes.tsv", "n100000 exit codes"),
    ("g5", "experiments/A/local-n100000/raw/hadoop-run.log", "n100000 Hadoop log"),
    ("g5", "experiments/A/local-n100000/raw/er-run.log", "n100000 ER failure log"),
    ("g5", "experiments/A/local-n100000/raw/disk-usage-kib.txt", "n100000 disk usage"),
    ("g5", "experiments/A/local-n100000/raw/hadoop-stage-success-mtimes.tsv", "n100000 stage mtimes"),
    ("g5", "experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md", "ECS no-load observation"),
    ("g5", "docs/agent-runs/phase-15/decisions.md", "D-38..D-43 (human)"),
    ("g7", "docs/agent-runs/phase-15/decisions.md", "D-42 record of the full sbt check (human)"),
    ("g7", "docs/agent-runs/phase-15/human-gate-close-draft.md", "close draft citing the full sbt check"),
    ("g7", "reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md", "Phase 14 deployment record with plan checksums"),
    ("g7", "reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md", "verify record"),
    ("g7", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/plan-session/apply-record.env", "teardown apply record"),
    ("g7", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/plan-session/plan-manifest.env", "teardown plan manifest"),
    ("g7", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/experiments/exp-a-emr-c88028a22be4-20261123T052728Z/run-record.env", "approved manifest sha"),
    ("g7", "experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/pipeline-dev-c88028a22be4-20261123T052749Z/approved-bundle.txt", "approved pipeline bundle"),
    ("g7", "experiments/A/raw/LOCAL-REHEARSAL/README.md", "bounded-pipeline replay record (local)"),
    ("g7", "experiments/A/raw/LOCAL-REHEARSAL/SHA256SUMS", "rehearsal checksums"),
]


def copy_immutable(src: Path, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.exists():
        if sha256_file(dst) != sha256_file(src):
            raise SystemExit(f"IMMUTABLE VIOLATION: {dst} exists with different bytes")
        return
    shutil.copyfile(src, dst)


def gold_overlap_probe(decisions: Path, gold_files) -> dict:
    ids, men = set(), set()
    n_gold = 0
    for f in gold_files:
        for line in open(f, encoding="utf-8"):
            if line.strip():
                x = json.loads(line)
                n_gold += 1
                ids.add(x["queueItemId"])
                men.add(x["leftId"])
                men.add(x["rightId"])
    pair_hits, men_hits, n = set(), set(), 0
    mre = re.compile(r"mnt:v1:[0-9a-f]{32}")
    with open(decisions, encoding="utf-8") as f:
        for line in f:
            n += 1
            i = line.find('"pairId":"')
            pid = line[i + 10:i + 49]
            if pid in ids:
                pair_hits.add(pid)
            j = line.find('"pair":{')
            for m in mre.findall(line[j:j + 220])[:2]:
                if m in men:
                    men_hits.add(m)
    return {
        "probe": "gold-overlap-v1",
        "decisions_file": rel(decisions),  # the actual input, repository-relative (v1 was frozen with a hardcoded literal; see v2)
        "decisions_sha256": sha256_file(decisions),
        "decisions_bytes": decisions.stat().st_size,
        "decision_rows_scanned": n,
        "gold_pairs": n_gold,
        "gold_pairIds_found_in_decisions": len(pair_hits),
        "gold_mention_ids_distinct": len(men),
        "gold_mention_ids_found_as_pair_endpoints": len(men_hits),
    }


def id_shape(x: str) -> str:
    """Identifier shape: the lower-case scheme before the first ':' (mnt, dblp, doi, openalex, s2, crossref, ...)."""
    m = re.match(r"^([A-Za-z0-9_-]+):", x)
    return m.group(1).lower() if m else "other"


def gold_overlap_probe_v2(decisions: Path, gold_files) -> dict:
    """Overlap of the gold set with a decisions file, covering EVERY identifier shape and reporting mention IDs
    (RESEARCHER pairs) and work IDs (WORK pairs) separately. A gold ID counts as found when it is an endpoint
    (pair.leftId or pair.rightId) of any decision row. Parses each row as JSON (no substring search)."""
    gold_ids, men, works = set(), {}, {}
    n_gold = 0
    for f in gold_files:
        for line in open(f, encoding="utf-8"):
            if not line.strip():
                continue
            x = json.loads(line)
            n_gold += 1
            gold_ids.add(x["queueItemId"])
            bucket = men if x["entityKind"] == "RESEARCHER" else works
            for k in ("leftId", "rightId"):
                bucket[x[k]] = id_shape(x[k])
    pair_hits, hit_ids, n = set(), set(), 0
    every = {**men, **works}
    with open(decisions, encoding="utf-8") as f:
        for line in f:
            if not line.strip():
                continue
            n += 1
            d = json.loads(line)
            if d["pairId"] in gold_ids:
                pair_hits.add(d["pairId"])
            for k in ("leftId", "rightId"):
                v = d["pair"][k]
                if v in every:
                    hit_ids.add(v)

    def block(bucket):
        shapes = sorted(set(bucket.values()))
        return {"distinct": len(bucket), "found_as_pair_endpoints": sum(1 for i in bucket if i in hit_ids),
                "by_shape": {s: {"distinct": sum(1 for i, sh in bucket.items() if sh == s),
                                 "found": sum(1 for i, sh in bucket.items() if sh == s and i in hit_ids)} for s in shapes}}
    return {
        "probe": "gold-overlap-v2",
        "decisions_file": rel(decisions),
        "decisions_sha256": sha256_file(decisions),
        "decisions_bytes": decisions.stat().st_size,
        "decision_rows_scanned": n,
        "gold_pairs": n_gold,
        "gold_pairIds_found_in_decisions": len(pair_hits),
        "mention_ids": block(men),
        "work_ids": block(works),
        "all_ids": {"distinct": len(every), "found_as_pair_endpoints": sum(1 for i in every if i in hit_ids)},
        "method": "each decisions row parsed as JSON; endpoint = pair.leftId or pair.rightId; shape = scheme before the first ':'; "
                  "mention IDs = endpoints of RESEARCHER gold pairs, work IDs = endpoints of WORK gold pairs",
        "supersedes": "gold-overlap-probe.json (v1; matched only the mnt:v1: shape and recorded a hardcoded decisions_file). v1 is kept unchanged.",
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--resolve-dir", required=True)
    ap.add_argument("--resolve-log", required=True)
    a = ap.parse_args()
    if (RAW / "SHA256SUMS").exists():
        raise SystemExit("raw/ is already frozen (raw/SHA256SUMS exists). raw/ is append-only: add files with "
                         "scripts/addendum_v1_1.py (or a later addendum script); never rerun freeze.py.")

    gold_src = REPO / ER / "gold/labels"
    gold_files = sorted(gold_src.glob("er-gold-labels-ahmad-*.jsonl"))
    if not gold_files:
        raise SystemExit("no gold label files found")
    copies = list(COPIES)
    for gf in gold_files:
        copies.append(("g1", f"{ER}/gold/labels/{gf.name}", f"g1_er/gold-labels-v1/{gf.name}"))
    rd = Path(a.resolve_dir)
    for name in ("decisions.jsonl", "errors.jsonl", "summary.json"):
        copies.append(("g1", str(rd / name), f"g1_er/synthetic-sample-resolve-v2/{name}"))
    copies.append(("g1", a.resolve_log, "g1_er/synthetic-sample-resolve-v2/resolve.log"))

    sums = []
    for _g, src, dst in copies:
        sp = Path(src)
        if not sp.is_absolute():
            sp = REPO / src
        if not sp.exists():
            raise SystemExit(f"missing input: {sp}")
        copy_immutable(sp, RAW / dst)

    # Gold-set version record, computed from the frozen copy.
    labels = []
    for gf in sorted((RAW / "g1_er/gold-labels-v1").glob("*.jsonl")):
        for line in open(gf, encoding="utf-8"):
            if line.strip():
                labels.append(json.loads(line))
    concat = "".join(open(f, encoding="utf-8", newline="").read()
                     for f in sorted((RAW / "g1_er/gold-labels-v1").glob("*.jsonl")))
    import hashlib
    gold_version = {
        "name": "er-gold-set-v1",
        "files": len(list((RAW / "g1_er/gold-labels-v1").glob("*.jsonl"))),
        "pairs": len(labels),
        "by_label": {k: sum(1 for x in labels if x["label"] == k) for k in sorted({x["label"] for x in labels})},
        "by_kind": {k: sum(1 for x in labels if x["entityKind"] == k) for k in sorted({x["entityKind"] for x in labels})},
        "labelers": sorted({x["labeler"] for x in labels}),
        "concatenated_sha256": hashlib.sha256(concat.encode("utf-8")).hexdigest(),
        "target_pairs": 200,
        "target_met": len(labels) >= 200,
        "note": "Frozen copy of modules/entity-resolution/gold/labels/ (human-owned, never edited). Work order named 5 files (01-05); the directory holds 17 files, all frozen.",
    }
    write_json(RAW / "g1_er/GOLD-SET-V1.json", gold_version)

    bench = json.load(open(RAW / "g4_answers/benchmark-part1.json", encoding="utf-8"))
    qd = json.load(open(RAW / "g4_answers/questions-d-v1.json", encoding="utf-8"))
    write_json(RAW / "g4_answers/BENCHMARK-V1.json", {
        "name": bench["benchmarkVersion"],
        "questions": len(bench["questions"]),
        "target_questions": 30,
        "target_met": len(bench["questions"]) >= 30,
        "note": "Benchmark part 1 (tests/resources/phase9/benchmark-part1.json). experiments/D/questions-d-v1.json is a different set (experiment D, PROPOSED, not approved).",
        "experiment_d_questions_d_v1": len(qd),
    })

    # Real-run overlap probe (pointer data is local-only; probe result is frozen).
    real = REPO / ".ops/rehearsal/er-out/decisions.jsonl"
    probe_path = RAW / "g1_er/real-n10000/gold-overlap-probe.json"
    if real.exists() and not probe_path.exists():
        write_json(probe_path, gold_overlap_probe(real, gold_files))

    # Pointer table.
    rows = ["id\tgroup\tpath\tbytes\tsha256\tnote"]
    for i, (g, p, note) in enumerate(POINTERS, 1):
        pp = REPO / p
        if not pp.exists():
            rows.append(f"P{i:03d}\t{g}\t{p}\tMISSING\tMISSING\t{note}")
            continue
        sha = json.load(open(probe_path))["decisions_sha256"] if p.endswith("er-out/decisions.jsonl") and probe_path.exists() else sha256_file(pp)
        rows.append(f"P{i:03d}\t{g}\t{p}\t{pp.stat().st_size}\t{sha}\t{note}")
    pt = RAW / "POINTERS.tsv"
    if not pt.exists():
        pt.write_text("\n".join(rows) + "\n", encoding="utf-8", newline="\n")

    # Spark v2 parquet run: per-file index (the run is 190 MB, kept local).
    run_dir = REPO / ".ops/rehearsal/curated/graph-v2/env=dev/scope=bounded/size=n10000/run=run_v1_640666acad851b6bff49e24cb06fa7b7"
    idx = RAW / "g2_graph/spark-v2-run-file-index.tsv"
    if run_dir.exists() and not idx.exists():
        lines = ["path\tbytes\tsha256"]
        for f in sorted(p for p in run_dir.rglob("*") if p.is_file() and not p.name.startswith(".")):
            lines.append(f"{f.relative_to(run_dir).as_posix()}\t{f.stat().st_size}\t{sha256_file(f)}")
        idx.parent.mkdir(parents=True, exist_ok=True)
        idx.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")

    # docs/agent-runs (md + commit.txt, excluding phase-16 which is this session's own output).
    src_root = REPO / "docs/agent-runs"
    for f in sorted(src_root.rglob("*")):
        if not f.is_file() or "phase-16" in f.relative_to(src_root).parts[:1]:
            continue
        if f.suffix == ".md" or f.name == "commit.txt":
            copy_immutable(f, RAW / "g6_factory/agent-runs" / f.relative_to(src_root))

    # SHA256SUMS over everything physically under raw/ (except itself).
    all_files = sorted(p for p in RAW.rglob("*") if p.is_file() and p.name != "SHA256SUMS")
    (RAW / "SHA256SUMS").write_text(
        "".join(f"{sha256_file(p)}  {p.relative_to(RAW).as_posix()}\n" for p in all_files),
        encoding="utf-8", newline="\n")
    print(f"froze {len(all_files)} files under {RAW}")


if __name__ == "__main__":
    main()
