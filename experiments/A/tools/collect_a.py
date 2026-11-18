#!/usr/bin/env python3
"""Experiment A collector (experiment-engineer). LOCAL ONLY: reads already-downloaded raw files.

It makes no network call and imports nothing outside the Python standard library. It never writes
inside the raw directory; derived tables go to --out. Every derived file carries the label of the raw
directory (METADATA.json "label": REAL-DATA or FIXTURE, rule M5).

Usage:
  python experiments/A/tools/collect_a.py --raw experiments/A/raw/<session-id> --out experiments/A/derived/<session-id>

Exit codes: 0 ok; 2 usage/layout error; 3 integrity failure (a raw file differs from SHA256SUMS or
is missing); the derived tables are still written when --keep-going is given, and the integrity
result is recorded in integrity.json either way (failures are never hidden).

Raw layout (see experiments/A/manifest.yaml, evidence.layout):
  METADATA.json, SHA256SUMS, timeline.txt
  sizes/<label>/run-stats.json            spark-run-stats-v1        (M1, M9)
  sizes/<label>/run-metrics.json          spark-run-metrics-v1      (shuffle, tasks)
  sizes/<label>/known-neighbours.json     spark-known-neighbours-v1 (M3 expectations)
  sizes/<label>/er-summary.json           entity-resolution summary (keys read leniently)
  sizes/<label>/hadoop-counters/<stage>.txt   NAME=VALUE lines (source TBD-hadoop-engineer; provisional parser)
  emr/list-steps-<cluster>.json, emr/describe-cluster-<cluster>.json
  loaders/*.json                          loader outputs (vector counts are read leniently)
  retrieval/neighbour-responses.jsonl, retrieval/semantic-probes.jsonl   (M3 observations)
"""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

LABELS = ("REAL-DATA", "FIXTURE")
HADOOP_REQUIRED = (
    "INPUT_RECORDS", "ACCEPTED_RECORDS", "REJECTED_RECORDS", "DUPLICATE_RECORDS", "CONFLICT_RECORDS",
    "OVERSIZE_BLOCKS", "OVERSIZE_AUTHOR_TEAMS", "EMITTED_PAIRS", "MISSING_KEY_RECORDS",
    "SCHEMA_FAILURE_RECORDS",
)
HADOOP_EXTRA = ("PAIRS_WRITTEN", "FLAGGED_RECORDS", "TEAMS_WRITTEN", "PAIRS_SAME_SOURCE_AUTHOR")


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_json(p: Path):
    with p.open("r", encoding="utf-8") as f:
        return json.load(f)


def write_csv(path: Path, header: list[str], rows: list[list]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="") as f:
        w = csv.writer(f, lineterminator="\n")
        w.writerow(header)
        for r in rows:
            w.writerow(r)


def parse_time(v):
    """ISO-8601 string or epoch seconds -> aware UTC datetime, else None."""
    if v is None:
        return None
    if isinstance(v, (int, float)):
        return datetime.fromtimestamp(float(v), tz=timezone.utc)
    s = str(v).strip().replace("Z", "+00:00")
    try:
        d = datetime.fromisoformat(s)
    except ValueError:
        return None
    return d if d.tzinfo else d.replace(tzinfo=timezone.utc)


def secs(a, b):
    return "" if a is None or b is None else round((b - a).total_seconds(), 3)


# ---------------------------------------------------------------- integrity
def verify_integrity(raw: Path) -> dict:
    sums = raw / "SHA256SUMS"
    result = {"checked": 0, "ok": 0, "mismatch": [], "missing": [], "unlisted": [], "sums_file_present": sums.is_file()}
    if not sums.is_file():
        return result
    listed = set()
    for line in sums.read_text(encoding="utf-8").splitlines():
        m = re.match(r"^([0-9a-fA-F]{64}) [ *](.+)$", line.strip())
        if not m:
            continue
        digest, rel = m.group(1).lower(), m.group(2).strip()
        listed.add(rel)
        p = raw / rel
        result["checked"] += 1
        if not p.is_file():
            result["missing"].append(rel)
        elif sha256_file(p) != digest:
            result["mismatch"].append(rel)
        else:
            result["ok"] += 1
    for p in sorted(raw.rglob("*")):
        if p.is_file() and p.name != "SHA256SUMS":
            rel = p.relative_to(raw).as_posix()
            if rel not in listed:
                result["unlisted"].append(rel)
    return result


# ---------------------------------------------------------------- hadoop counters (provisional parser)
COUNTER_RE = re.compile(r"^\s*(?:[A-Za-z0-9_.]*[.:])?([A-Z][A-Z_]+)\s*[=:\s]\s*(\d+)\s*$")


def parse_counters(p: Path) -> dict[str, int]:
    out: dict[str, int] = {}
    for line in p.read_text(encoding="utf-8", errors="replace").splitlines():
        m = COUNTER_RE.match(line)
        if m:
            out[m.group(1)] = int(m.group(2))
    return out


# ---------------------------------------------------------------- tables
def flatten_numbers(obj, prefix="", depth=0, out=None):
    out = {} if out is None else out
    if isinstance(obj, dict) and depth < 3:
        for k, v in obj.items():
            flatten_numbers(v, f"{prefix}{k}.", depth + 1, out)
    elif isinstance(obj, (int, float)) and not isinstance(obj, bool):
        out[prefix[:-1]] = obj
    return out


def table_sizes(raw: Path, outdir: Path, label: str) -> dict:
    sizes = sorted(p.name for p in (raw / "sizes").glob("*") if p.is_dir()) if (raw / "sizes").is_dir() else []
    info = {"sizes": sizes, "missing": []}
    hadoop_rows, edge_rows, spark_rows, summ_rows, er_rows, nodes_rows = [], [], [], [], [], []
    for s in sizes:
        d = raw / "sizes" / s
        # Hadoop counters per stage
        cdir = d / "hadoop-counters"
        if cdir.is_dir():
            for f in sorted(cdir.glob("*.txt")):
                c = parse_counters(f)
                row = [label, s, f.stem] + [c.get(k, "") for k in HADOOP_REQUIRED + HADOOP_EXTRA]
                row.append(";".join(k for k in HADOOP_REQUIRED if k not in c))
                hadoop_rows.append(row)
        else:
            info["missing"].append(f"{s}/hadoop-counters")
        # ER summary (lenient)
        ep = d / "er-summary.json"
        if ep.is_file():
            for k, v in sorted(flatten_numbers(load_json(ep)).items()):
                er_rows.append([label, s, k, v])
        else:
            info["missing"].append(f"{s}/er-summary.json")
        # Spark run stats
        rp = d / "run-stats.json"
        if rp.is_file():
            st = load_json(rp)
            cw = st.get("coauthoredWith", {})
            edge_rows.append([label, s, "TOTAL", "", "", cw.get("edgeRows", ""), "", "", cw.get("distinctResearcherPairs", "")])
            for w in cw.get("perWindow", []):
                edge_rows.append([label, s, w.get("windowKey", ""), w.get("startYear", ""), w.get("endYear", ""),
                                  w.get("edgeRows", ""), w.get("jointPublicationsSum", ""),
                                  w.get("activeResearchers", ""), ""])
            for kind in ("nodeCounts", "edgeCounts"):
                for lab, n in sorted(st.get(kind, {}).items()):
                    nodes_rows.append([label, s, kind, lab, n])
            sm = st.get("summaries", {})
            for t, c in sorted(sm.get("perType", {}).items()):
                summ_rows.append([label, s, t, c.get("beforeCap", ""), c.get("afterCap", ""), c.get("cappedOut", ""), c.get("cap", "")])
            summ_rows.append([label, s, "TOTAL", sm.get("totalBeforeCap", ""), sm.get("totalAfterCap", ""), sm.get("totalCappedOut", ""), ""])
            sd = st.get("stageDurations", {})
            ep_ms = st.get("elapsedMsAtWrite", "")
            spark_rows.append([label, s, "elapsedMsAtWrite", ep_ms])
            for k, v in sorted(flatten_numbers(sd).items()):
                spark_rows.append([label, s, f"stageDurations.{k}", v])
            for k, v in sorted(flatten_numbers(st.get("exportParts", {})).items()):
                spark_rows.append([label, s, f"exportParts.{k}", v])
        else:
            info["missing"].append(f"{s}/run-stats.json")
        # Spark run metrics (shuffle, tasks)
        mp = d / "run-metrics.json"
        if mp.is_file():
            sm = load_json(mp).get("stageMetrics", {})
            for k in ("stages", "tasks", "shuffleReadBytes", "shuffleWriteBytes", "shuffleRecordsRead", "shuffleRecordsWritten", "stagesOmitted"):
                spark_rows.append([label, s, f"stageMetrics.{k}", sm.get(k, "")])
        else:
            info["missing"].append(f"{s}/run-metrics.json")
    write_csv(outdir / "m1_hadoop_counters.csv", ["label", "size", "stage"] + list(HADOOP_REQUIRED + HADOOP_EXTRA) + ["missing_required"], hadoop_rows)
    write_csv(outdir / "m1_er_summary.csv", ["label", "size", "key", "value"], er_rows)
    write_csv(outdir / "m9_coauthored_with.csv", ["label", "size", "window", "startYear", "endYear", "edgeRows", "jointPublicationsSum", "activeResearchers", "distinctResearcherPairs"], edge_rows)
    write_csv(outdir / "m1_spark_stats.csv", ["label", "size", "metric", "value"], spark_rows)
    write_csv(outdir / "m1_summaries_vectors_expected.csv", ["label", "size", "documentType", "beforeCap", "afterCap", "cappedOut", "cap"], summ_rows)
    write_csv(outdir / "m1_graph_counts.csv", ["label", "size", "kind", "graphLabel", "rows"], nodes_rows)
    return info


def table_emr(raw: Path, outdir: Path, label: str) -> None:
    rows = []
    prov = []
    for f in sorted((raw / "emr").glob("list-steps-*.json")) if (raw / "emr").is_dir() else []:
        cluster = f.stem[len("list-steps-"):]
        for st in load_json(f).get("Steps", []):
            tl = st.get("Status", {}).get("Timeline", {})
            a, b = parse_time(tl.get("StartDateTime")), parse_time(tl.get("EndDateTime"))
            rows.append([label, cluster, st.get("Id", ""), st.get("Name", ""), st.get("Status", {}).get("State", ""),
                         a.isoformat() if a else "", b.isoformat() if b else "", secs(a, b),
                         st.get("Status", {}).get("FailureDetails", {}).get("Reason", "") if isinstance(st.get("Status", {}).get("FailureDetails"), dict) else ""])
    for f in sorted((raw / "emr").glob("describe-cluster-*.json")) if (raw / "emr").is_dir() else []:
        cluster = f.stem[len("describe-cluster-"):]
        c = load_json(f).get("Cluster", {})
        tl = c.get("Status", {}).get("Timeline", {})
        cr, rd, en = (parse_time(tl.get(k)) for k in ("CreationDateTime", "ReadyDateTime", "EndDateTime"))
        prov.append([label, cluster, c.get("ReleaseLabel", ""), cr.isoformat() if cr else "", rd.isoformat() if rd else "",
                     en.isoformat() if en else "", secs(cr, rd), secs(rd, en), secs(cr, en),
                     c.get("Status", {}).get("State", ""), c.get("NormalizedInstanceHours", "")])
    write_csv(outdir / "m1_emr_steps.csv", ["label", "cluster", "stepId", "name", "state", "startUtc", "endUtc", "durationS", "failureReason"], rows)
    write_csv(outdir / "m1_emr_clusters.csv", ["label", "cluster", "release", "createdUtc", "readyUtc", "endedUtc", "provisionS", "readyToEndS", "createdToEndS", "state", "normalizedInstanceHours"], prov)


def table_vectors(raw: Path, outdir: Path, label: str) -> None:
    rows = []
    for f in sorted((raw / "loaders").glob("*.json")) if (raw / "loaders").is_dir() else []:
        for k, v in sorted(flatten_numbers(load_json(f)).items()):
            rows.append([label, f.name, k, v])
    write_csv(outdir / "m1_loader_numbers.csv", ["label", "file", "key", "value"], rows)


# ---------------------------------------------------------------- M3
def read_jsonl(p: Path) -> list[dict]:
    out = []
    for i, line in enumerate(p.read_text(encoding="utf-8").splitlines(), 1):
        if line.strip():
            try:
                out.append(json.loads(line))
            except json.JSONDecodeError:
                out.append({"_parse_error": True, "_line": i})
    return out


def body_text(rec) -> str:
    return json.dumps(rec.get("body", ""), ensure_ascii=False)


def m3(raw: Path, outdir: Path, label: str, loader_size: str | None) -> dict:
    summary = {"label": label, "neighbours": {"cases": 0, "pass": 0, "tie_ambiguous": 0, "fail": 0, "no_response": 0},
               "semantic": {"cases": 0, "hit": 0, "miss": 0, "no_response": 0}, "notes": []}
    sizes = sorted(p.name for p in (raw / "sizes").glob("*") if p.is_dir()) if (raw / "sizes").is_dir() else []
    size = loader_size or (sizes[-1] if sizes else None)
    kn_path = raw / "sizes" / size / "known-neighbours.json" if size else None
    if not kn_path or not kn_path.is_file():
        summary["notes"].append("known-neighbours.json missing for the loader size: M3 not computed")
        (outdir / "m3_summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        return summary
    kn = load_json(kn_path)
    wmeta = {w["key"]: f'{w["startYear"]}-{w["endYear"]}' for w in kn.get("windows", [])}
    resp_path = raw / "retrieval" / "neighbour-responses.jsonl"
    responses = {}
    if resp_path.is_file():
        for r in read_jsonl(resp_path):
            responses[(r.get("researcherId"), r.get("window"))] = r
    else:
        summary["notes"].append("retrieval/neighbour-responses.jsonl missing")
    rows = []
    for res in kn.get("researchers", []):
        rid = res["researcherId"]
        for w in res.get("windows", []):
            win = wmeta.get(w["windowKey"], w["windowKey"])
            exp = {c["researcherId"]: c["jointPublicationCount"] for c in w.get("topCoauthors", [])}
            truncated = bool(w.get("coauthorsTruncated"))
            summary["neighbours"]["cases"] += 1
            r = responses.get((rid, win))
            if r is None or r.get("status") != 200 or not isinstance(r.get("body"), dict):
                summary["neighbours"]["no_response"] += 1
                rows.append([label, size, rid, win, len(exp), "", "", "", "", "NO_RESPONSE", r.get("status", "") if r else ""])
                continue
            got = {n["nodeId"]: n.get("edge", {}).get("jointPublicationCount") for n in r["body"].get("neighbors", [])}
            overlap = set(exp) & set(got)
            joint_ok = all(exp[k] == got[k] for k in overlap)
            union = set(exp) | set(got)
            jac = round(len(overlap) / len(union), 4) if union else 1.0
            covered = set(exp) <= set(got) and joint_ok
            status = "PASS" if covered else "FAIL"
            if not covered and truncated and joint_ok and exp:
                # Expected list was cut at topK: members missing from the response are only acceptable when
                # they tie with the weakest expected member (the cut order among ties is not part of the contract).
                missing = set(exp) - set(got)
                weakest = min(exp.values())
                if missing and all(exp[k] == weakest for k in missing) and len(got) < len(exp) + len(missing):
                    status = "TIE_AMBIGUOUS"
            key = {"PASS": "pass", "FAIL": "fail", "TIE_AMBIGUOUS": "tie_ambiguous"}[status]
            summary["neighbours"][key] += 1
            rows.append([label, size, rid, win, len(exp), len(got), len(overlap), jac, joint_ok, status, 200])
    write_csv(outdir / "m3_neighbours.csv", ["label", "size", "researcherId", "window", "expectedN", "returnedN", "overlapN", "jaccard", "jointCountsAgree", "status", "http"], rows)

    # semantic probes: expected profileSummaryId must appear in the response body (weaker than a rank test)
    sem_path = raw / "retrieval" / "semantic-probes.jsonl"
    srows = []
    if sem_path.is_file():
        for r in read_jsonl(sem_path):
            summary["semantic"]["cases"] += 1
            exp_id = r.get("expectedSummaryId")
            if r.get("status") != 200:
                summary["semantic"]["no_response"] += 1
                srows.append([label, r.get("researcherId", ""), r.get("window", ""), exp_id, "NO_RESPONSE", r.get("status", "")])
            elif exp_id and exp_id in body_text(r):
                summary["semantic"]["hit"] += 1
                srows.append([label, r.get("researcherId", ""), r.get("window", ""), exp_id, "HIT", 200])
            else:
                summary["semantic"]["miss"] += 1
                srows.append([label, r.get("researcherId", ""), r.get("window", ""), exp_id, "MISS", 200])
    else:
        summary["notes"].append("retrieval/semantic-probes.jsonl missing")
    write_csv(outdir / "m3_semantic.csv", ["label", "researcherId", "window", "expectedSummaryId", "result", "http"], srows)
    (outdir / "m3_summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    return summary


# ---------------------------------------------------------------- main
def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--raw", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--loader-size", default=None, help="size label whose known-neighbours.json is the M3 expectation (default: last size)")
    ap.add_argument("--keep-going", action="store_true", help="write tables even if integrity fails (still exits 3)")
    a = ap.parse_args(argv)
    raw, out = a.raw.resolve(), a.out.resolve()
    if not raw.is_dir():
        print(f"error: raw directory not found: {raw}", file=sys.stderr)
        return 2
    if raw == out or raw in out.parents:
        print("error: --out must not be inside the raw directory (raw files are immutable)", file=sys.stderr)
        return 2
    meta_p = raw / "METADATA.json"
    if not meta_p.is_file():
        print("error: METADATA.json missing (commit SHA, snapshot, config, limits, times, Region, run IDs, label)", file=sys.stderr)
        return 2
    meta = load_json(meta_p)
    label = meta.get("label")
    if label not in LABELS:
        print(f"error: METADATA.json label must be one of {LABELS}, got {label!r}", file=sys.stderr)
        return 2
    required = ("commit_sha", "dataset_snapshot", "config_version", "resource_limits", "start_utc", "end_utc", "region", "run_ids")
    absent = [k for k in required if k not in meta]
    out.mkdir(parents=True, exist_ok=True)
    integ = verify_integrity(raw)
    integ["metadata_missing_fields"] = absent
    (out / "integrity.json").write_text(json.dumps(integ, indent=2) + "\n", encoding="utf-8")
    bad = bool(integ["mismatch"] or integ["missing"] or not integ["sums_file_present"])
    if bad and not a.keep_going:
        print("integrity failure; see integrity.json (use --keep-going to still write tables)", file=sys.stderr)
        return 3
    info = table_sizes(raw, out, label)
    table_emr(raw, out, label)
    table_vectors(raw, out, label)
    m3s = m3(raw, out, label, a.loader_size)
    (out / "collect_info.json").write_text(json.dumps({
        "label": label, "raw": raw.name, "sizes": info["sizes"], "missing_inputs": info["missing"],
        "m3": m3s, "metadata": {k: meta.get(k) for k in required},
        "generated_by": "experiments/A/tools/collect_a.py",
    }, indent=2) + "\n", encoding="utf-8")
    print(f"label={label} sizes={info['sizes']} missing_inputs={len(info['missing'])} integrity_ok={not bad} m3={json.dumps(m3s)}")
    return 3 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
