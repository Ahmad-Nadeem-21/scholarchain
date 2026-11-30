"""Group 1 (G1) v2: entity resolution, two clearly separated blocks. Owner: experiment-engineer. No AWS, no model call, no ER run.

Human decision (P16-V2-X5, 2026-11-29), verbatim: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics as a
policy-logic check and real-data label-free ER statistics; real-data precision/recall NOT MEASURED. The sheet remains in the
repo for future labelling."

  Block A  SYNTHETIC GOLD (GOLD-SET-V1, 168 pairs): precision, recall, F1, confusion, by match path. "Policy-logic check on
           synthetic data, not real-data accuracy." Reuses eval_g1_er.py (load_gold / load_decisions / join / metrics_for).
  Block B  REAL-DATA LABEL-FREE ER statistics from the frozen n10000 runs (er-policy-v2 and er-policy-v3, same 413,699
           candidates): counts, rates, score bands, reason codes, v2 -> v3 deltas. NO precision, recall, F1, TP/FP/TN/FN.

Modes (raw/ is created once and never overwritten; results are written to a directory that must not exist):
  python experiments/eval/scripts/eval_g1_v2.py freeze    # copy small inputs, hash the two big decisions files -> g1-v2/raw/ (+ SHA256SUMS)
  python experiments/eval/scripts/eval_g1_v2.py analyze   # stream the decisions files, write g1-v2/results/ (+ SHA256SUMS)
Options: --raw-dir, --out, --repo-root (defaults: experiments/eval/g1-v2/raw, .../results, the repository).
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import sys
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import eval_g1_er as g1  # noqa: E402
from evallib import EVAL_DIR, RAW, REPO, md_table, ratio, rel, sha256_file, write_json, write_text  # noqa: E402

G1V2 = EVAL_DIR / "g1-v2"
DEFAULT_RAW = G1V2 / "raw"
DEFAULT_OUT = G1V2 / "results"
OUTCOMES = ["ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT"]
BAND_EDGES = [0.0, 0.2, 0.5, 0.7, 0.85, 0.9, 0.95, 1.0]
NOT_MEASURED = "real-data precision/recall: NOT MEASURED — GOLD-SET-V2 unlabelled (human decision, time)"
SYNTH_LABEL = "policy-logic check on synthetic data, not real-data accuracy"
FORBIDDEN_KEYS = {"precision", "recall", "f1", "tp", "fp", "tn", "fn", "accuracy"}
V2_SPEC = dict(label="v2", policy="er-policy-v2", run_id="run:v1:03aa19cf03437758a0da587d01b59ee5",
               decisions=".ops/rehearsal/er-out/decisions.jsonl", summary=".ops/rehearsal/er-out/summary.json",
               expected_sha_file="experiments/gold-set-v2/manifest.yaml", spark_stats="experiments/A/raw/LOCAL-REHEARSAL/spark-v2/run/run-stats.json")
V3_SPEC = dict(label="v3", policy="er-policy-v3", run_id="run:v1:6041600639e130dbc343bbbc9ff1cfba",
               decisions=".ops/er-v3-n10000-20261126T043241Z/er-out/decisions.jsonl", summary=".ops/er-v3-n10000-20261126T043241Z/er-out/summary.json",
               expected_sha_file="experiments/A/local-v3-n10000/raw/outputs.sha256", spark_stats="experiments/A/local-v3-n10000/raw/spark-run-stats.json")
M1_V2 = "experiments/eval/m1/v2-frozen/raw/g2_m1_results.json"
M1_V3 = "experiments/eval/m1/v3-n10000-20261126T043241Z/raw/g2_m1_results.json"
G2_V2 = "experiments/eval/results/g2_graph/g2_graph_results.json"


# ---------------------------------------------------------------- statistics (pure functions, unit-tested)
def band_label(score):
    if score is None:
        return "no-score"
    if score < BAND_EDGES[0] or score > BAND_EDGES[-1]:
        return "out-of-range"
    for i in range(len(BAND_EDGES) - 1):
        lo, hi = BAND_EDGES[i], BAND_EDGES[i + 1]
        last = i == len(BAND_EDGES) - 2
        if lo <= score < hi or (last and score == hi):
            return f"[{lo:g},{hi:g}{']' if last else ')'}"
    return "out-of-range"


def reason_family(code: str) -> str:
    """Collapse per-pair identifiers out of a reason code so that codes can be counted.
    component-violation:<type>:<pairId> -> component-violation:<type> (id-disagree keeps its id kind);
    component-violations:<N> -> component-violations:N; everything else unchanged."""
    if code.startswith("component-violations:"):
        return "component-violations:N"
    if code.startswith("component-violation:"):
        parts = code.split(":")
        if len(parts) >= 3 and parts[1] == "id-disagree":
            return "component-violation:id-disagree:" + parts[2]
        return ":".join(parts[:2])
    return code


class RunStats:
    """Accumulates label-free statistics of one decisions file. add() takes one er-decision-v2 record (a dict)."""

    def __init__(self):
        self.total = 0
        self.kind_outcome = Counter()
        self.path_outcome = Counter()          # (kind, path, outcome)
        self.candidate_type = Counter()
        self.band = Counter()                  # (kind, path, band, outcome)
        self.reasons = Counter()               # (kind, outcome, family)
        self.reasons_all = Counter()           # family -> number of decisions carrying it (once per decision)
        self.component_conflict = Counter()    # (kind, path, outcome) for decisions with reason component-conflict
        self.component_violation_decisions = 0
        self.policy_versions = Counter()
        self.run_ids = Counter()
        self.distinct_pair_ids = set()

    def add(self, d):
        kind, path = d["entityKind"], d["matchPath"]
        dec = d["decision"]
        out = dec["decision"]
        self.total += 1
        self.distinct_pair_ids.add(d["pairId"])
        self.kind_outcome[(kind, out)] += 1
        self.path_outcome[(kind, path, out)] += 1
        self.candidate_type[d["pair"].get("candidateType", "(absent)")] += 1
        self.band[(kind, path, band_label(d.get("score")), out)] += 1
        fams = sorted({reason_family(c) for c in dec.get("reasonCodes", [])})
        for f in fams:
            self.reasons[(kind, out, f)] += 1
            self.reasons_all[f] += 1
        if "component-conflict" in fams:
            self.component_conflict[(kind, path, out)] += 1
        if any(f.startswith("component-violation") for f in fams):
            self.component_violation_decisions += 1
        self.policy_versions[dec.get("policyVersion")] += 1
        self.run_ids[dec.get("provenance", {}).get("runId")] += 1
        return fams

    def kinds(self):
        return sorted({k for k, _ in self.kind_outcome})

    def result(self):
        kinds = self.kinds()
        outcome_all = {o: sum(self.kind_outcome[(k, o)] for k in kinds) for o in OUTCOMES}
        by_kind = {k: {o: self.kind_outcome[(k, o)] for o in OUTCOMES} for k in kinds}
        by_kind_total = {k: sum(v.values()) for k, v in by_kind.items()}
        paths = sorted({(k, p) for k, p, _ in self.path_outcome})
        by_path = {f"{k}/{p}": dict({o: self.path_outcome[(k, p, o)] for o in OUTCOMES},
                                    total=sum(self.path_outcome[(k, p, o)] for o in OUTCOMES)) for k, p in paths}
        for v in by_path.values():
            v["unresolved_rate"] = ratio(v["UNRESOLVED"], v["total"])
            v["conflict_rate"] = ratio(v["CONFLICT"], v["total"])
        band_order = [f"[{BAND_EDGES[i]:g},{BAND_EDGES[i + 1]:g}{']' if i == len(BAND_EDGES) - 2 else ')'}" for i in range(len(BAND_EDGES) - 1)]
        bands = {}
        for k, p in paths:
            row = {}
            seen = {b for kk, pp, b, _ in self.band if kk == k and pp == p}
            for b in band_order + sorted(seen - set(band_order)):
                cnt = {o: self.band[(k, p, b, o)] for o in OUTCOMES}
                if sum(cnt.values()):
                    row[b] = dict(cnt, total=sum(cnt.values()))
            bands[f"{k}/{p}"] = row
        reasons_by = {}
        for (k, o, f), n in self.reasons.items():
            reasons_by.setdefault(f"{k}/{o}", {})[f] = n
        reasons_by = {key: dict(sorted(v.items(), key=lambda kv: (-kv[1], kv[0]))) for key, v in sorted(reasons_by.items())}
        cc = {f"{k}/{p}/{o}": n for (k, p, o), n in sorted(self.component_conflict.items())}
        return dict(
            decisions=self.total, distinct_pair_ids=len(self.distinct_pair_ids),
            candidate_type_counts=dict(sorted(self.candidate_type.items())),
            outcome_overall=outcome_all, outcome_by_kind=by_kind, decisions_by_kind=by_kind_total,
            outcome_by_kind_and_match_path=by_path,
            unresolved_rate=dict({k: ratio(by_kind[k]["UNRESOLVED"], by_kind_total[k]) for k in kinds},
                                 ALL=ratio(outcome_all["UNRESOLVED"], self.total)),
            conflict_rate=dict({k: ratio(by_kind[k]["CONFLICT"], by_kind_total[k]) for k in kinds},
                               ALL=ratio(outcome_all["CONFLICT"], self.total)),
            score_bands_by_kind_and_match_path=bands, score_band_edges=BAND_EDGES,
            score_band_rule="half-open [lo,hi), lower edge included; the top band [0.95,1] includes 1.0; no-score = decision without a score",
            reason_code_frequencies_overall=dict(sorted(self.reasons_all.items(), key=lambda kv: (-kv[1], kv[0]))),
            reason_code_frequencies_by_kind_and_outcome=reasons_by,
            reason_code_rule="a code counts once per decision; per-pair ids are collapsed (component-violation:<type>:<pairId> -> component-violation:<type>; "
                             "component-violations:<N> -> component-violations:N)",
            component_consistency_downgrades=dict(
                decisions_with_reason_component_conflict=sum(self.component_conflict.values()),
                by_kind_path_outcome=cc,
                decisions_with_any_component_violation_reason=self.component_violation_decisions,
                definition="decisions whose reasonCodes include 'component-conflict' (the decision was changed because its connected component "
                           "contains a rejected-by-rule or id-disagree pair); counted from the decisions file, not from the run summary"),
            policy_versions=dict(self.policy_versions), provenance_run_ids=dict(self.run_ids))


def new_pair_map():
    return {}


def transitions(v2_map, v3_iter_items):
    """v2_map: pairId -> (kind, path, outcome, score, reason-families tuple).
    v3_iter_items: iterable of (pairId, kind, path, outcome, score, families tuple).
    Returns the v2 -> v3 comparison for the pairs present in both files."""
    trans = Counter()
    changed_reasons_v3, changed_reasons_v2 = Counter(), Counter()
    score_changed = kind_path_changed = both = 0
    v3_ids = set()
    only_v3 = 0
    for pid, kind, path, out, score, fams in v3_iter_items:
        v3_ids.add(pid)
        old = v2_map.get(pid)
        if old is None:
            only_v3 += 1
            continue
        both += 1
        if (old[0], old[1]) != (kind, path):
            kind_path_changed += 1
        if (old[3] is None) != (score is None) or (score is not None and abs(old[3] - score) > 1e-12):
            score_changed += 1
        trans[(kind, path, old[2], out)] += 1
        if old[2] != out:
            for f in fams:
                changed_reasons_v3[f] += 1
            for f in old[4]:
                changed_reasons_v2[f] += 1
    only_v2 = sum(1 for p in v2_map if p not in v3_ids)
    moved = {f"{k}/{p}": {} for k, p, _, _ in trans}
    stay = {}
    for (k, p, a, b), n in sorted(trans.items()):
        if a != b:
            moved[f"{k}/{p}"][f"{a}->{b}"] = n
        else:
            stay[f"{k}/{p}/{a}"] = n
    moved = {k: v for k, v in moved.items() if v}
    total_changed = sum(n for v in moved.values() for n in v.values())
    return dict(
        pairs_in_both=both, pairs_only_in_v2=only_v2, pairs_only_in_v3=only_v3,
        pairs_with_changed_outcome=total_changed, outcome_changes_by_kind_and_match_path=moved,
        pairs_with_changed_kind_or_match_path=kind_path_changed, pairs_with_changed_score=score_changed,
        unchanged_outcome_counts_by_kind_path_outcome=stay,
        v3_reason_codes_on_changed_pairs=dict(sorted(changed_reasons_v3.items(), key=lambda kv: (-kv[1], kv[0]))),
        v2_reason_codes_on_changed_pairs=dict(sorted(changed_reasons_v2.items(), key=lambda kv: (-kv[1], kv[0]))))


def delta_counts(a, b):
    """b - a over the outcome_overall and outcome_by_kind_and_match_path counts of two RunStats results."""
    d_all = {o: b["outcome_overall"][o] - a["outcome_overall"][o] for o in OUTCOMES}
    keys = sorted(set(a["outcome_by_kind_and_match_path"]) | set(b["outcome_by_kind_and_match_path"]))
    z = {o: 0 for o in OUTCOMES}
    d_path = {}
    for k in keys:
        x, y = a["outcome_by_kind_and_match_path"].get(k, z), b["outcome_by_kind_and_match_path"].get(k, z)
        dd = {o: y.get(o, 0) - x.get(o, 0) for o in OUTCOMES}
        if any(dd.values()):
            d_path[k] = dd
    return dict(outcome_overall=d_all, outcome_by_kind_and_match_path_nonzero=d_path)


def stream_decisions(path: Path, stats: RunStats, collect=None):
    """One pass over a decisions file: sha256 of the bytes, line count, stats. collect(d, fams) is called per record."""
    h = hashlib.sha256()
    n_bytes = lines = 0
    with open(path, "rb") as f:
        for raw in f:
            h.update(raw)
            n_bytes += len(raw)
            s = raw.strip()
            if not s:
                continue
            d = json.loads(s.decode("utf-8"))
            lines += 1
            fams = stats.add(d)
            if collect:
                collect(d, fams)
    return dict(sha256=h.hexdigest(), bytes=n_bytes, records=lines)


# ---------------------------------------------------------------- block A
def block_a(raw_er: Path, strata_path: Path, policy_path: Path, gold_dir: Path, decisions_path: Path, summary_path: Path, prior_results: Path | None):
    gold, files = g1.load_gold(gold_dir)
    strata = {x["queueItemId"]: x for x in g1.read_jsonl(strata_path)} if strata_path.exists() else {}
    decisions = g1.load_decisions(decisions_path)
    rows, probes = g1.join(gold, decisions, strata)
    cand = [r for r in rows if r["origin"] in ("hadoop-candidate", "unknown")]
    kinds = sorted({r["kind"] for r in cand})
    summ = json.load(open(summary_path, encoding="utf-8"))
    blk = dict(
        label="SYNTHETIC GOLD (GOLD-SET-V1): " + SYNTH_LABEL,
        policy_versions_evaluated=dict(
            **{"er-policy-v2": "evaluated: decisions regenerated with ResolveCli er-policy-v2 on the committed Phase 4 synthetic sample"},
            **{"er-policy-v3": "NOT EVALUATED on the synthetic set: no er-policy-v3 decisions exist for the GOLD-SET-V1 sample, and this work order "
                               "allows no ER run. v3 is covered on the real data by block B (label-free) and by the pinned PolicyV3Spec replay "
                               "(18 accepted / 12 conflict)."}),
        source_files=dict(gold_labels=rel(gold_dir), gold_files=len(files), gold_pairs=len(gold), strata=rel(strata_path),
                          decisions=rel(decisions_path), decisions_sha256=sha256_file(decisions_path), decisions_rows=len(decisions),
                          decisions_summary=rel(summary_path), decisions_policy_version=summ.get("policyVersion"), policy_file=rel(policy_path)),
        gold_label_counts=dict(Counter(g["label"] for g in gold.values())),
        gold_kind_counts=dict(Counter(g["entityKind"] for g in gold.values())),
        candidate_pairs_joined=len(cand), probe_pairs_not_decided=len(probes),
        metrics_by_kind={k: g1.metrics_for([r for r in cand if r["kind"] == k]) for k in kinds},
        metrics_all_kinds=g1.metrics_for(cand),
        metrics_by_kind_and_match_path={k: {p: g1.metrics_for([r for r in cand if r["kind"] == k and r["path"] == p])
                                            for p in sorted({r["path"] for r in cand if r["kind"] == k})} for k in kinds},
        confusion_gold_by_outcome=dict({k: g1.confusion([r for r in cand if r["kind"] == k]) for k in kinds}, ALL=g1.confusion(cand)),
        error_totals=dict((k, v) for k, v in g1.error_lists(cand).items() if k.endswith("_total")),
        convention="positive class MATCH; UNRESOLVED and CONFLICT are abstentions (lower recall and coverage, not precision); AMBIGUOUS excluded from "
                   "precision/recall/F1; recall denominator = all gold MATCH pairs (same as eval_g1_er.py and Evaluator.scala)",
        caveat="N=168 synthetic pairs drawn from the committed Phase 4 sample; the sample is a constructed mixture (see queue strata), so these numbers "
               "check that the policy logic behaves as designed on constructed cases. They say nothing about accuracy on real DBLP/OpenAlex/Crossref data.",
        real_data_overlap="0 of 168 gold pairs are decided in the real-data run (experiments/eval/raw/g1_er/real-n10000/gold-overlap-probe-v2.json)")
    if prior_results and prior_results.exists():
        old = json.load(open(prior_results, encoding="utf-8"))
        same = (old["overall_by_kind"] == json.loads(json.dumps(blk["metrics_by_kind"])) and old["by_match_path"] == json.loads(json.dumps(blk["metrics_by_kind_and_match_path"]))
                and old["confusion_matrix"] == json.loads(json.dumps(blk["confusion_gold_by_outcome"])))
        blk["agrees_with_prior_frozen_result"] = dict(file=rel(prior_results), sha256=sha256_file(prior_results), metrics_confusion_identical=same)
    return blk


# ---------------------------------------------------------------- freeze
def read_expected_sha(spec, repo: Path):
    f = repo / spec["expected_sha_file"]
    text = f.read_text(encoding="utf-8")
    if f.name == "manifest.yaml":
        m = re.search(r'decisions_sha256:\s*"([0-9a-f]{64})"', text)
        return m.group(1) if m else None
    for line in text.splitlines():
        m = re.match(r"([0-9a-f]{64}) \*?(?:\./)?er-out/decisions\.jsonl$", line.strip())
        if m:
            return m.group(1)
    return None


def freeze(raw_dir: Path, repo: Path):
    if raw_dir.exists():
        raise SystemExit(f"REFUSE: {raw_dir} already exists (raw results are never overwritten)")
    raw_dir.mkdir(parents=True)
    try:
        _freeze_into(raw_dir, repo)
    except SystemExit:
        shutil.rmtree(raw_dir)  # a failed freeze leaves no partial raw/ directory (this call created the directory, just above)
        raise


def _freeze_into(raw_dir: Path, repo: Path):
    lines = ["label\tpath\tbytes\tsha256\texpected_sha256\texpected_source\tmatches_expected"]
    for spec in (V2_SPEC, V3_SPEC):
        shutil.copyfile(repo / spec["summary"], raw_dir / f"er-summary-{spec['label']}.json")
        p = repo / spec["decisions"]
        sha = sha256_file(p)
        exp = read_expected_sha(spec, repo)
        if exp is None or sha != exp:
            raise SystemExit(f"EVIDENCE MISMATCH: {spec['decisions']} sha256 {sha} != expected {exp} ({spec['expected_sha_file']})")
        lines.append(f"decisions-{spec['label']}\t{spec['decisions']}\t{p.stat().st_size}\t{sha}\t{exp}\t{spec['expected_sha_file']}\tyes")
    write_text(raw_dir / "input-pointers.tsv", "\n".join(lines) + "\n")
    sums = "".join(f"{sha256_file(p)}  {p.name}\n" for p in sorted(raw_dir.iterdir()) if p.name != "SHA256SUMS")
    write_text(raw_dir / "SHA256SUMS", sums)
    print(f"froze {raw_dir}")


def load_pointers(raw_dir: Path):
    rows = [ln.split("\t") for ln in (raw_dir / "input-pointers.tsv").read_text(encoding="utf-8").splitlines()[1:]]
    return {r[0]: dict(path=r[1], bytes=int(r[2]), sha256=r[3], expected_sha256=r[4], expected_source=r[5]) for r in rows}


def verify_raw(raw_dir: Path):
    """Every file in raw/ must match raw/SHA256SUMS, and raw/ must hold no file that SHA256SUMS does not list."""
    sums = raw_dir / "SHA256SUMS"
    if not sums.exists():
        raise SystemExit(f"RAW CHANGED: {raw_dir}/SHA256SUMS is missing")
    listed = {}
    for ln in sums.read_text(encoding="utf-8").splitlines():
        if ln.strip():
            sha, _, name = ln.partition("  ")
            listed[name] = sha
    present = {p.name for p in raw_dir.iterdir() if p.name != "SHA256SUMS"}
    if present != set(listed):
        raise SystemExit(f"RAW CHANGED: files differ from SHA256SUMS (unlisted {sorted(present - set(listed))}, missing {sorted(set(listed) - present)})")
    for name, sha in listed.items():
        if sha256_file(raw_dir / name) != sha:
            raise SystemExit(f"RAW CHANGED: {name} differs from SHA256SUMS")


# ---------------------------------------------------------------- analyze
def analyze(raw_dir: Path, out: Path, repo: Path):
    if out.exists():
        raise SystemExit(f"REFUSE: {out} already exists (results are never overwritten; use --out for a rerun)")
    verify_raw(raw_dir)
    ptr = load_pointers(raw_dir)
    stats, files = {}, {}
    v2_map = {}

    def keep_v2(d, fams):
        dec = d["decision"]
        v2_map[d["pairId"]] = (d["entityKind"], d["matchPath"], dec["decision"], d.get("score"), tuple(fams))

    v3_items = []

    def keep_v3(d, fams):
        v3_items.append((d["pairId"], d["entityKind"], d["matchPath"], d["decision"]["decision"], d.get("score"), tuple(fams)))

    for spec, keep in ((V2_SPEC, keep_v2), (V3_SPEC, keep_v3)):
        p = repo / spec["decisions"]
        st = RunStats()
        info = stream_decisions(p, st, keep)
        pt = ptr["decisions-" + spec["label"]]
        if info["sha256"] != pt["sha256"] or info["bytes"] != pt["bytes"]:
            raise SystemExit(f"EVIDENCE CHANGED since freeze: {spec['decisions']} sha256 {info['sha256']} != {pt['sha256']}")
        exp_now = read_expected_sha(spec, repo)
        if exp_now is None or info["sha256"] != exp_now or pt["expected_sha256"] != exp_now:
            raise SystemExit(f"EVIDENCE MISMATCH: {spec['decisions']} sha256 {info['sha256']} != expected {exp_now} ({spec['expected_sha_file']}); pointer expected {pt['expected_sha256']}")
        stats[spec["label"]] = st.result()
        files[spec["label"]] = dict(file=spec["decisions"], sha256=info["sha256"], bytes=info["bytes"], records=info["records"],
                                    sha256_equals_frozen_pointer=True, expected_sha256_source=spec["expected_sha_file"])
    trans = transitions(v2_map, v3_items)
    delta = delta_counts(stats["v2"], stats["v3"])

    summaries = {}
    for spec in (V2_SPEC, V3_SPEC):
        f = raw_dir / f"er-summary-{spec['label']}.json"
        s = json.load(open(f, encoding="utf-8"))
        recount = Counter()
        for c in s["counts"]:
            recount[(c["entityKind"], c["matchPath"], c["outcome"])] += c["count"]
        mine = stats[spec["label"]]
        agree = all(recount[(k.split("/")[0], k.split("/")[1], o)] == v[o] for k, v in mine["outcome_by_kind_and_match_path"].items() for o in OUTCOMES) \
            and sum(recount.values()) == mine["decisions"]
        if not agree:
            raise SystemExit(f"SUMMARY DISAGREES: the counts in {rel(f)} differ from the counts recomputed from {spec['decisions']}; no result is written")
        summaries[spec["label"]] = dict(
            file=rel(f), sha256=sha256_file(f), runId=s["runId"], policyVersion=s["policyVersion"], candidates=s["candidates"], decisions=s["decisions"],
            errors=s["errors"], inputErrors=s["inputErrors"], unresolvedRate=s["unresolvedRate"], conflictRate=s["conflictRate"],
            componentViolations=s["componentViolations"], componentDowngradedEdges=s["componentDowngradedEdges"],
            counts_in_summary_equal_counts_recomputed_from_decisions=agree)

    def jload(p):
        return json.load(open(repo / p, encoding="utf-8"))

    sp2, sp3 = jload(V2_SPEC["spark_stats"]), jload(V3_SPEC["spark_stats"])
    m1a, m1b = jload(M1_V2), jload(M1_V3)
    g2 = jload(G2_V2)
    spark = {"v2": dict(source=V2_SPEC["spark_stats"], runId=sp2["runId"], nodeCounts=sp2["nodeCounts"], coauthoredWith_distinctResearcherPairs=sp2["coauthoredWith"]["distinctResearcherPairs"],
                        researchers_table_rows_check=dict(source=G2_V2, researchers=g2["table_row_counts"]["researchers"], works=g2["table_row_counts"]["works"])),
             "v3": dict(source=V3_SPEC["spark_stats"], runId=sp3["runId"], nodeCounts=sp3["nodeCounts"], coauthoredWith_distinctResearcherPairs=sp3["coauthoredWith"]["distinctResearcherPairs"])}
    m1 = {
        "v2": dict(source=M1_V2, spark_run_id=m1a["run_id"], duplicate_doi_clusters=m1a["duplicate_doi_clusters"], excess_works=m1a["excess_works"], canonical_works=m1a["canonical_works"],
                   excess_support_rows_ALL=m1a["coauthored_with_inflation"]["ALL"]["excess_support_rows"], excess_support_rows_2015_2023=m1a["coauthored_with_inflation"]["2015-2023"]["excess_support_rows"]),
        "v3": dict(source=M1_V3, spark_run_id=m1b["run_id"], duplicate_doi_clusters=m1b["duplicate_doi_clusters"], excess_works=m1b["excess_works"], canonical_works=m1b["canonical_works"],
                   excess_support_rows_ALL=m1b["coauthored_with_inflation"]["ALL"]["excess_support_rows"], excess_support_rows_2015_2023=m1b["coauthored_with_inflation"]["2015-2023"]["excess_support_rows"]),
        "note": "ALL sums three overlapping windows and equals 2 x the 2015-2023 count (see experiments/A/local-v3-n10000/results.md); the 2015-2023 figure is the one without double counting."}
    for k in ("v2", "v3"):
        m1[k]["file_sha256"] = sha256_file(repo / m1[k]["source"])

    prior = repo / "experiments/eval/results/g1_er/g1_er_results.json"
    a = block_a(RAW / "g1_er", RAW / "g1_er/queue-v2/er-review-queue-v2.strata.jsonl", RAW / "g1_er/policy/er-policy-v2.json", RAW / "g1_er/gold-labels-v1",
                RAW / "g1_er/synthetic-sample-resolve-v2/decisions.jsonl", RAW / "g1_er/synthetic-sample-resolve-v2/summary.json", prior)
    b = dict(
        label="REAL-DATA LABEL-FREE ER STATISTICS (frozen n10000 runs; no gold labels used)",
        measured_accuracy_status=NOT_MEASURED,
        runs=dict(v2=dict(policy=V2_SPEC["policy"], run_id=V2_SPEC["run_id"], **files["v2"]), v3=dict(policy=V3_SPEC["policy"], run_id=V3_SPEC["run_id"], **files["v3"])),
        er_run_summaries=summaries, statistics=stats, v2_to_v3=dict(count_deltas_v3_minus_v2=delta, pairwise_transitions=trans),
        canonical_entities_from_spark_outputs=spark, m1_duplicate_doi=m1,
        note="Outcome shares, score bands and reason codes describe what the policy decided; they say nothing about whether the decisions are correct.")
    res = dict(schema="g1-v2/1", group=1, status="G1 v2: block A synthetic gold (policy-logic check) + block B real-data label-free statistics",
               human_decision="GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics as a policy-logic check and real-data label-free ER statistics; "
                              "real-data precision/recall NOT MEASURED. The sheet remains in the repo for future labelling. (2026-11-29)",
               real_data_accuracy_status=NOT_MEASURED,
               supersedes="Supersedes the framing of experiments/eval/results/g1_er/ (G1 PRELIMINARY, 'NOT EVALUATED against gold'); those files stay frozen and unchanged. "
                          "Block A numbers equal g1_er_results.json (see block A agrees_with_prior_frozen_result).",
               block_a_synthetic_gold=a, block_b_real_data_label_free=b)
    write_json(out / "g1_v2_results.json", res)
    write_text(out / "g1_v2_tables.md", render_md(res))
    sums = "".join(f"{sha256_file(p)}  {p.name}\n" for p in sorted(out.iterdir()) if p.name != "SHA256SUMS")
    write_text(out / "SHA256SUMS", sums)
    print(f"g1-v2: v2 decisions={stats['v2']['decisions']} v3 decisions={stats['v3']['decisions']} changed={trans['pairs_with_changed_outcome']} wrote {out}")


def render_md(res):
    a, b = res["block_a_synthetic_gold"], res["block_b_real_data_label_free"]
    md = ["# G1 v2: entity resolution\n", f"**{res['real_data_accuracy_status']}**\n", f"Human decision: {res['human_decision']}\n", f"{res['supersedes']}\n"]
    md.append("## Block A: SYNTHETIC GOLD (GOLD-SET-V1), " + SYNTH_LABEL + "\n")
    md.append(f"Policy: er-policy-v2 only. er-policy-v3: {a['policy_versions_evaluated']['er-policy-v3']}\n")
    sf = a["source_files"]
    md.append(f"Sources: gold `{sf['gold_labels']}` ({sf['gold_pairs']} pairs, {sf['gold_files']} files); decisions `{sf['decisions']}` (sha256 {sf['decisions_sha256']}, "
              f"{sf['decisions_rows']} rows, policy {sf['decisions_policy_version']}); strata `{sf['strata']}`; policy `{sf['policy_file']}`.\n")
    hdr = ["slice", "labeled", "ambiguous", "TP", "FP", "TN", "FN", "unres. MATCH", "unres. NON_MATCH", "conflict", "precision", "recall", "F1", "coverage"]
    row = lambda n, m: [n, m["labeled"], m["ambiguous"], m["tp"], m["fp"], m["tn"], m["fn"], m["unresolved_match"], m["unresolved_non_match"],
                        m["conflict_match"] + m["conflict_non_match"], m["precision"], m["recall"], m["f1"], m["coverage"]]
    rows = [row(k, m) for k, m in a["metrics_by_kind"].items()] + [row("ALL kinds", a["metrics_all_kinds"])]
    md.append(md_table(hdr, rows))
    md.append("\nBy match path\n\n" + md_table(hdr, [row(f"{k}/{p}", m) for k, pp in a["metrics_by_kind_and_match_path"].items() for p, m in pp.items()]))
    md.append("\nConfusion (gold x outcome)\n")
    for k, cm in a["confusion_gold_by_outcome"].items():
        md.append(f"\n{k}\n\n" + md_table(["gold"] + OUTCOMES, [[g] + [cm[g][o] for o in OUTCOMES] for g in cm]))
    if "agrees_with_prior_frozen_result" in a:
        ag = a["agrees_with_prior_frozen_result"]
        md.append(f"\nAgrees with prior frozen `{ag['file']}` (sha256 {ag['sha256']}): {ag['metrics_confusion_identical']}\n")
    md.append(f"\nCaveat: {a['caveat']}\n")
    md.append("\n## Block B: REAL-DATA LABEL-FREE ER statistics (n10000, 413,699 candidates; no labels)\n")
    md.append(f"{b['measured_accuracy_status']}\n")
    for lab in ("v2", "v3"):
        r = b["runs"][lab]
        md.append(f"- {lab}: {r['policy']}, `{r['run_id']}`, `{r['file']}` sha256 {r['sha256']}, {r['records']} records\n")
    st = b["statistics"]
    md.append("\n### Outcomes overall and by kind\n")
    rows = []
    for lab in ("v2", "v3"):
        s = st[lab]
        rows.append([lab, "ALL", s["decisions"]] + [s["outcome_overall"][o] for o in OUTCOMES] + [s["unresolved_rate"]["ALL"], s["conflict_rate"]["ALL"]])
        for k, v in s["outcome_by_kind"].items():
            rows.append([lab, k, s["decisions_by_kind"][k]] + [v[o] for o in OUTCOMES] + [s["unresolved_rate"][k], s["conflict_rate"][k]])
    md.append(md_table(["run", "kind", "decisions"] + OUTCOMES + ["unresolved rate", "conflict rate"], rows))
    md.append("\n### Outcomes by kind and match path\n")
    rows = []
    for lab in ("v2", "v3"):
        for k, v in st[lab]["outcome_by_kind_and_match_path"].items():
            rows.append([lab, k, v["total"]] + [v[o] for o in OUTCOMES] + [v["unresolved_rate"], v["conflict_rate"]])
    md.append(md_table(["run", "kind/path", "decisions"] + OUTCOMES + ["unresolved rate", "conflict rate"], rows))
    md.append("\n### Score bands by kind/path (decisions per band; outcome split in the JSON)\n")
    for lab in ("v2", "v3"):
        rows = [[lab, kp, band, v["total"]] + [v[o] for o in OUTCOMES] for kp, bb in st[lab]["score_bands_by_kind_and_match_path"].items() for band, v in bb.items()]
        md.append(md_table(["run", "kind/path", "band", "total"] + OUTCOMES, rows))
    md.append("\n### Component-consistency downgrades\n")
    rows = []
    for lab in ("v2", "v3"):
        c = st[lab]["component_consistency_downgrades"]
        sm = b["er_run_summaries"][lab]
        rows.append([lab, c["decisions_with_reason_component_conflict"], c["decisions_with_any_component_violation_reason"], sm["componentViolations"], sm["componentDowngradedEdges"]])
    md.append(md_table(["run", "decisions with reason component-conflict", "decisions with any component-violation reason", "summary componentViolations", "summary componentDowngradedEdges"], rows))
    md.append("\n### Reason-code frequencies (decisions carrying the code), top 25 per run\n")
    for lab in ("v2", "v3"):
        top = list(st[lab]["reason_code_frequencies_overall"].items())[:25]
        md.append(f"\n{lab}\n\n" + md_table(["reason code", "decisions"], top))
    for code in ("duplicate-source-record",):
        md.append(f"\n`{code}`: v2 {st['v2']['reason_code_frequencies_overall'].get(code, 0)}, v3 {st['v3']['reason_code_frequencies_overall'].get(code, 0)} decisions.\n")
    t = b["v2_to_v3"]
    md.append("\n### v2 to v3 (same 413,699 candidates)\n")
    md.append(md_table(["outcome", "v3 - v2"], [[o, t["count_deltas_v3_minus_v2"]["outcome_overall"][o]] for o in OUTCOMES]))
    tr = t["pairwise_transitions"]
    md.append(f"\nPairs in both: {tr['pairs_in_both']}; only v2: {tr['pairs_only_in_v2']}; only v3: {tr['pairs_only_in_v3']}; changed outcome: {tr['pairs_with_changed_outcome']}; "
              f"changed kind/path: {tr['pairs_with_changed_kind_or_match_path']}; changed score: {tr['pairs_with_changed_score']}.\n")
    md.append("\n" + md_table(["kind/path", "transition", "pairs"], [[kp, tt, n] for kp, v in tr["outcome_changes_by_kind_and_match_path"].items() for tt, n in v.items()]))
    md.append("\n### Canonical entities (Spark outputs) and M1 duplicate-DOI\n")
    sp = b["canonical_entities_from_spark_outputs"]
    md.append(md_table(["run", "Researcher", "Work", "AuthorMention", "source"], [[k, sp[k]["nodeCounts"]["Researcher"], sp[k]["nodeCounts"]["Work"], sp[k]["nodeCounts"]["AuthorMention"], sp[k]["source"]] for k in ("v2", "v3")]))
    m = b["m1_duplicate_doi"]
    md.append("\n" + md_table(["run", "duplicate-DOI clusters", "excess works", "excess support rows ALL", "excess support rows 2015-2023", "source"],
                              [[k, m[k]["duplicate_doi_clusters"], m[k]["excess_works"], m[k]["excess_support_rows_ALL"], m[k]["excess_support_rows_2015_2023"], m[k]["source"]] for k in ("v2", "v3")]))
    md.append(f"\n{m['note']}\n")
    md.append(f"\n{b['note']}\n")
    return "\n".join(md)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("mode", choices=["freeze", "analyze"])
    ap.add_argument("--raw-dir", default=str(DEFAULT_RAW))
    ap.add_argument("--out", default=str(DEFAULT_OUT))
    ap.add_argument("--repo-root", default=str(REPO))
    a = ap.parse_args(argv)
    if a.mode == "freeze":
        freeze(Path(a.raw_dir), Path(a.repo_root))
    else:
        analyze(Path(a.raw_dir), Path(a.out), Path(a.repo_root))


if __name__ == "__main__":
    main()
