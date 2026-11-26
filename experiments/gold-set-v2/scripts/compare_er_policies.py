"""GOLD-SET-V2: ER policy comparison, er-policy-v2 versus er-policy-v3 (Phase 16 change set 2, P16-CS2-X1).

Reads the HUMAN labels from experiments/gold-set-v2/labels/ (read only; this script never writes there) and the two
decision files, and reports per policy: precision, recall, F1, the confusion table, the unresolved rate, metrics by match path
(also by kind and by partition), and every pair whose outcome or match path changed between v2 and v3.

  python experiments/gold-set-v2/scripts/compare_er_policies.py --v3-run-dir <new n10000 v3 run dir> [--out DIR]

If no label file is present it prints "labels not present" and exits 0 having read and written nothing else.
Labels: *.csv (a completed copy of GOLD-SET-V2-sheet.csv: columns pairId and label; UTF-8, BOM allowed) or *.jsonl
(objects with pairId and label). label is SAME / DIFFERENT / UNSURE (= MATCH / NON_MATCH / AMBIGUOUS; the MATCH names are
accepted too). A blank label means "not labeled yet": the script refuses to compute unless --allow-partial is given.
Metrics conventions are experiments/eval/scripts/evallib.er_metrics (positive class MATCH; UNRESOLVED and CONFLICT are
abstentions that lower recall, never precision; AMBIGUOUS gold is excluded and counted separately).
No AWS call, no model call, no pipeline run. The output directory must not exist (raw results are never overwritten).
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
GS = HERE.parent
REPO = GS.parent.parent
sys.path.insert(0, str(REPO / "experiments/eval/scripts"))
from evallib import er_metrics, md_table, sha256_file, write_json, write_text  # noqa: E402

LABEL_MAP = {"SAME": "MATCH", "DIFFERENT": "NON_MATCH", "UNSURE": "AMBIGUOUS",
             "MATCH": "MATCH", "NON_MATCH": "NON_MATCH", "AMBIGUOUS": "AMBIGUOUS"}
OUTCOMES = ["ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT", "ABSENT"]
V2_RUN_ID = "run:v1:03aa19cf03437758a0da587d01b59ee5"
V3_POLICY = "er-policy-v3"
DEFAULT_V2 = REPO / ".ops/rehearsal/er-out/decisions.jsonl"
DEFAULT_LABELS = GS / "labels"
DEFAULT_KEY = GS / "GOLD-SET-V2-key.jsonl"
MANIFEST = GS / "manifest.yaml"
PAIR_RE = re.compile(r'"pairId"\s*:\s*"([^"]+)"')


class LabelsError(Exception):
    pass


def find_label_files(d: Path):
    if not d.is_dir():
        return []
    return sorted(p for p in d.iterdir() if p.is_file() and p.suffix.lower() in (".csv", ".jsonl"))


def _norm_label(raw, where):
    s = (raw or "").strip().upper()
    if s == "":
        return None
    if s not in LABEL_MAP:
        raise LabelsError(f"{where}: label {raw!r} is not one of SAME/DIFFERENT/UNSURE (MATCH/NON_MATCH/AMBIGUOUS)")
    return LABEL_MAP[s]


def load_labels(files):
    """-> (labels {pairId: MATCH|NON_MATCH|AMBIGUOUS}, blank pairIds, sources {pairId: file name})."""
    labels, blank, src = {}, [], {}
    for f in files:
        rows = []
        if f.suffix.lower() == ".csv":
            with open(f, encoding="utf-8-sig", newline="") as fh:
                rd = csv.DictReader(fh)
                if not rd.fieldnames or "pairId" not in rd.fieldnames or "label" not in rd.fieldnames:
                    raise LabelsError(f"{f.name}: needs columns pairId and label")
                rows = [(i + 2, r["pairId"], r["label"]) for i, r in enumerate(rd)]
        else:
            with open(f, encoding="utf-8-sig") as fh:
                for i, line in enumerate(fh, 1):
                    if line.strip():
                        o = json.loads(line)
                        rows.append((i, o.get("pairId"), o.get("label")))
        for ln, pid, raw in rows:
            where = f"{f.name}:{ln}"
            if not pid:
                raise LabelsError(f"{where}: empty pairId")
            lab = _norm_label(raw, where)
            if lab is None:
                if pid not in labels and pid not in blank:
                    blank.append(pid)
                continue
            if pid in labels and labels[pid] != lab:
                raise LabelsError(f"{where}: pairId {pid} labelled {lab} but {src[pid]} says {labels[pid]}")
            labels[pid] = lab
            src[pid] = f.name
    blank = [p for p in blank if p not in labels]
    return labels, blank, src


def load_key(path: Path):
    key = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            if line.strip():
                o = json.loads(line)
                key[o["pairId"]] = o
    return key


def read_decisions(path: Path, wanted: set):
    """Stream a decisions.jsonl; keep only the wanted pairIds. -> (rows {pairId: dict}, lines read, first provenance)."""
    rows, n, first = {}, 0, None
    with open(path, encoding="utf-8") as f:
        for line in f:
            if not line.strip():
                continue
            n += 1
            m = PAIR_RE.search(line[:400])
            o = None
            if m is None:
                o = json.loads(line)
                pid = o["pairId"]
            else:
                pid = m.group(1)
            if first is None:
                o = o or json.loads(line)
                first = (o["decision"].get("provenance") or {})
                first = dict(runId=first.get("runId"), policyVersion=o["decision"].get("policyVersion"))
            if pid in wanted:
                o = o or json.loads(line)
                d = o["decision"]
                if pid in rows:
                    raise ValueError(f"{path.name}: duplicate pairId {pid}")
                rows[pid] = dict(outcome=d["decision"], path=o.get("matchPath"), score=o.get("score"),
                                 reasons=list(d.get("reasonCodes") or []), rules=list(d.get("rulesFired") or []),
                                 policy=d.get("policyVersion"), runId=(d.get("provenance") or {}).get("runId"))
    return rows, n, first


def _outcome(rows, pid):
    r = rows.get(pid)
    return r["outcome"] if r else "ABSENT"


def confusion(gold_outcome_pairs):
    t = {g: {o: 0 for o in OUTCOMES} for g in ("MATCH", "NON_MATCH", "AMBIGUOUS")}
    for g, o in gold_outcome_pairs:
        t[g][o if o in OUTCOMES else "ABSENT"] += 1
    return t


def metrics_block(items, policy_rows):
    """items: [(pairId, gold)] -> er_metrics + confusion + absent count for one policy."""
    pairs = [(g, _outcome(policy_rows, p)) for p, g in items]
    m = er_metrics(pairs)
    m["confusion"] = confusion(pairs)
    m["absent"] = sum(1 for _, o in pairs if o == "ABSENT")
    m["n"] = len(pairs)
    return m


def slices(labels, key, policy_rows):
    """Metrics for ALL, by kind, by partition, by match path (the policy's own path) and by kind+path."""
    items = [(p, g) for p, g in sorted(labels.items())]

    def path_of(p):
        r = policy_rows.get(p)
        return r["path"] if r else "ABSENT"

    groups = {"ALL": items}
    for p, g in items:
        k = key[p]
        groups.setdefault(f"kind={k['entityKind']}", []).append((p, g))
        groups.setdefault(f"partition={k['partition']}", []).append((p, g))
        groups.setdefault(f"path={path_of(p)}", []).append((p, g))
        groups.setdefault(f"kind={k['entityKind']}|path={path_of(p)}", []).append((p, g))
    return {name: metrics_block(v, policy_rows) for name, v in sorted(groups.items())}


def classify(gold, o2, o3):
    """Effect of the change for one labelled pair: improved / regressed / neutral (with the reason)."""
    if gold == "AMBIGUOUS":
        return "neutral (gold AMBIGUOUS)"

    def verdict(o):
        if o == "ACCEPTED":
            return "right" if gold == "MATCH" else "wrong"
        if o == "REJECTED":
            return "right" if gold == "NON_MATCH" else "wrong"
        return "abstain"
    v2, v3 = verdict(o2), verdict(o3)
    rank = {"wrong": 0, "abstain": 1, "right": 2}
    if v2 == v3:
        return f"neutral (both {v2})"
    return "improved" if rank[v3] > rank[v2] else "regressed"


def changed_pairs(labels, key, r2, r3):
    out = []
    for p in sorted(labels):
        a, b = r2.get(p), r3.get(p)
        o2, o3 = _outcome(r2, p), _outcome(r3, p)
        p2, p3 = (a or {}).get("path"), (b or {}).get("path")
        if o2 == o3 and p2 == p3:
            continue
        out.append(dict(pairId=p, kind=key[p]["entityKind"], partition=key[p]["partition"], gold=labels[p],
                        v2_outcome=o2, v2_path=p2, v2_score=(a or {}).get("score"), v2_reasons=(a or {}).get("reasons"),
                        v3_outcome=o3, v3_path=p3, v3_score=(b or {}).get("score"), v3_reasons=(b or {}).get("reasons"),
                        v3_rules=(b or {}).get("rules"), effect=classify(labels[p], o2, o3)))
    return out


def compare(labels, key, r2, r3):
    unknown = sorted(set(labels) - set(key))
    if unknown:
        raise LabelsError(f"{len(unknown)} labelled pairId(s) are not in GOLD-SET-V2-key.jsonl, e.g. {unknown[:3]}")
    res = dict(labelled_pairs=len(labels), label_counts=dict(Counter(labels.values())),
               v2=slices(labels, key, r2), v3=slices(labels, key, r3), changed=changed_pairs(labels, key, r2, r3))
    res["changed_summary"] = dict(Counter(c["effect"] for c in res["changed"]), total=len(res["changed"]))
    return res


def render_md(res, meta):
    def row(name, m):
        return [name, m["n"], m["tp"], m["fp"], m["tn"], m["fn"], m["precision"], m["recall"], m["f1"], m["unresolved_rate"], m["conflict_rate"], m["coverage"], m["ambiguous"], m["absent"]]
    hdr = ["slice", "n", "TP", "FP", "TN", "FN", "precision", "recall", "F1", "unresolved rate", "conflict rate", "coverage", "AMBIGUOUS gold", "absent"]
    md = ["# GOLD-SET-V2: er-policy-v2 vs er-policy-v3\n",
          f"Labelled pairs: {res['labelled_pairs']} {res['label_counts']}; v2 run {meta['v2']['runId']} ({meta['v2']['policyVersion']}); "
          f"v3 run {meta['v3']['runId']} ({meta['v3']['policyVersion']}).\n",
          "Positive class MATCH. UNRESOLVED and CONFLICT are abstentions (lower recall and coverage, not precision). AMBIGUOUS gold is excluded from P/R/F1. "
          "A pair absent from a decisions file counts as no decision (lowers recall).\n"]
    for pol in ("v2", "v3"):
        md.append(f"\n## {pol}: metrics by slice\n\n" + md_table(hdr, [row(n, m) for n, m in res[pol].items()]))
        c = res[pol]["ALL"]["confusion"]
        md.append(f"\n### {pol}: confusion (rows gold, columns outcome), ALL\n\n" +
                  md_table(["gold"] + OUTCOMES, [[g] + [c[g][o] for o in OUTCOMES] for g in c]))
    md.append(f"\n## Pairs whose outcome or match path changed ({res['changed_summary']['total']}): {res['changed_summary']}\n\n" +
              md_table(["pairId", "kind", "partition", "gold", "v2 outcome/path", "v3 outcome/path", "v3 reasons", "effect"],
                       [[c["pairId"], c["kind"], c["partition"], c["gold"], f"{c['v2_outcome']}/{c['v2_path']}",
                         f"{c['v3_outcome']}/{c['v3_path']}", ", ".join(c["v3_reasons"] or []), c["effect"]] for c in res["changed"]]))
    return "\n".join(md)


def resolve_v3_file(p: Path) -> Path:
    for c in (p, p / "decisions.jsonl", p / "er-out" / "decisions.jsonl"):
        if c.is_file():
            return c
    raise SystemExit(f"no decisions.jsonl found at {p} (looked at the path itself, <path>/decisions.jsonl, <path>/er-out/decisions.jsonl)")


def manifest_v2_sha():
    m = re.search(r'decisions_sha256:\s*"([0-9a-f]{64})"', MANIFEST.read_text(encoding="utf-8"))
    return m.group(1) if m else None


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--v3-run-dir", required=True, help="the new v3 n10000 run directory (or its er-out dir, or the decisions.jsonl itself)")
    ap.add_argument("--v2-decisions", default=str(DEFAULT_V2))
    ap.add_argument("--labels-dir", default=str(DEFAULT_LABELS))
    ap.add_argument("--key", default=str(DEFAULT_KEY))
    ap.add_argument("--out", help="output directory (must not exist); default experiments/gold-set-v2/compare/<v3 run dir name>/raw")
    ap.add_argument("--allow-partial", action="store_true", help="compute on the labelled subset even if some sheet rows are still blank")
    ap.add_argument("--skip-v2-sha", action="store_true", help="do not hash the 861 MB v2 decisions file against the manifest")
    a = ap.parse_args(argv)

    files = find_label_files(Path(a.labels_dir))
    if not files:
        print(f"labels not present: no *.csv or *.jsonl under {Path(a.labels_dir).as_posix()}; nothing computed")
        return 0
    try:
        labels, blank, src = load_labels(files)
    except LabelsError as e:
        print(f"LABEL ERROR: {e}", file=sys.stderr)
        return 2
    if not labels:
        print("labels not present: the label files contain no filled-in label; nothing computed")
        return 0
    key = load_key(Path(a.key))
    if blank and not a.allow_partial:
        print(f"REFUSE: {len(blank)} sheet rows have a blank label ({len(labels)} filled); finish labelling or pass --allow-partial", file=sys.stderr)
        return 3
    v3path = resolve_v3_file(Path(a.v3_run_dir))
    out = Path(a.out) if a.out else GS / "compare" / (Path(a.v3_run_dir).resolve().name or "v3") / "raw"
    if out.exists():
        print(f"REFUSE: {out} already exists (raw results are never overwritten)", file=sys.stderr)
        return 4
    v2path = Path(a.v2_decisions)
    if not v2path.is_file():
        print(f"v2 decisions not found: {v2path}", file=sys.stderr)
        return 5
    v2sha = None
    if not a.skip_v2_sha:
        v2sha = sha256_file(v2path)
        if v2sha != manifest_v2_sha():
            print(f"REFUSE: v2 decisions sha256 {v2sha} differs from manifest.yaml decisions_sha256", file=sys.stderr)
            return 6
    wanted = set(labels)
    r2, n2, f2 = read_decisions(v2path, wanted)
    r3, n3, f3 = read_decisions(v3path, wanted)
    if f2["runId"] != V2_RUN_ID:
        print(f"REFUSE: v2 file runId {f2['runId']} is not {V2_RUN_ID}", file=sys.stderr)
        return 7
    if f3["policyVersion"] != V3_POLICY:
        print(f"REFUSE: v3 file policyVersion {f3['policyVersion']!r} is not {V3_POLICY}", file=sys.stderr)
        return 8
    try:
        res = compare(labels, key, r2, r3)
    except LabelsError as e:
        print(f"LABEL ERROR: {e}", file=sys.stderr)
        return 2
    meta = dict(v2=dict(file=v2path.name, decisions_read=n2, sha256_checked=v2sha, **f2),
                v3=dict(file=str(v3path.relative_to(REPO)) if v3path.is_relative_to(REPO) else v3path.name, decisions_read=n3,
                        sha256=sha256_file(v3path), **f3),
                label_files={f.name: sha256_file(f) for f in files}, blank_labels=len(blank), partial=bool(blank),
                key_sha256=sha256_file(Path(a.key)), pairs_missing_from_v2=sorted(wanted - set(r2)), pairs_missing_from_v3=sorted(wanted - set(r3)))
    res["meta"] = meta
    write_json(out / "gold_v2_vs_v3.json", res)
    write_text(out / "gold_v2_vs_v3.md", render_md(res, meta))
    write_text(out / "SHA256SUMS", "".join(f"{sha256_file(p)}  {p.name}\n" for p in sorted(out.iterdir()) if p.name != "SHA256SUMS"))
    print(f"compared {len(labels)} labelled pairs; changed {res['changed_summary']['total']}; wrote {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
