"""Group 1: entity resolution against the human gold set. STATUS: PRELIMINARY.

Parameterised so the same script re-runs with a 200-pair gold set and a 100k integrated run:
  --gold-dir DIR        directory of er-gold-labels-*.jsonl (er-gold-label-v1)
  --decisions FILE      er-decision-v2 JSONL of the run the gold set was drawn from
  --strata FILE         optional review-queue strata (partition, origin) for the gold set
  --real-decisions FILE optional: an integrated real-data run; gold overlap is recomputed
  --real-summary FILE   summary.json of the integrated run (unlabelled aggregate rates)
  --real-probe FILE     frozen overlap probe, used when --real-decisions is not given (default: probe v2 when present, else v1)
  --policy FILE         the er-policy JSON the decisions were made with (default raw/g1_er/policy/er-policy-v2.json)
  --recorded-eval FILE  the Phase 5 evaluator report to cross-check against (default: the frozen er-policy-v2 hold-out report);
                        with a different policy version the cross-check is reported "not applicable", not as a failure
  --er-src DIR          modules/entity-resolution/src/main for the read-only leakage check
No model call, no AWS call. Gold labels are read, never written.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import (RAW, REPO, RESULTS, er_metrics, md_table, ratio, read_jsonl, rel,  # noqa: E402
                     sha256_file, verify_pointer, write_json, write_text)

OUTCOMES = ["ACCEPTED", "REJECTED", "UNRESOLVED", "CONFLICT"]
LEAK_SUFFIXES = (".scala", ".json", ".txt", ".conf", ".md")  # the leakage scan reads exactly these file types
SWEEP = [round(0.25 + 0.05 * i, 2) for i in range(15)]  # 0.25 .. 0.95


def load_gold(gold_dir: Path):
    gold = {}
    files = sorted(gold_dir.glob("er-gold-labels-*.jsonl"))
    for f in files:
        for x in read_jsonl(f):
            if x["queueItemId"] in gold:
                raise SystemExit(f"duplicate gold label for {x['queueItemId']}")
            gold[x["queueItemId"]] = x
    return gold, files


def load_decisions(path: Path):
    out = {}
    for d in read_jsonl(path):
        dec = d["decision"]
        out[d["pairId"]] = dict(
            kind=d["entityKind"], path=d["matchPath"], outcome=dec["decision"],
            score=d.get("score"), reasons=dec.get("reasonCodes", []),
            left=d["pair"]["leftId"], right=d["pair"]["rightId"],
            left_src=f'{d["left"]["sourceDataset"]}:{d["left"]["sourceRecordId"]}',
            right_src=f'{d["right"]["sourceDataset"]}:{d["right"]["sourceRecordId"]}')
    return out


def join(gold, decisions, strata):
    rows, probes = [], []
    for qid, g in sorted(gold.items()):
        s = strata.get(qid, {})
        if qid in decisions:
            d = decisions[qid]
            row = dict(d)
            row.update(id=qid, gold=g["label"], kind=g["entityKind"], partition=s.get("partition", "unknown"),
                       origin=s.get("origin", "unknown"))
            rows.append(row)
        else:
            probes.append(dict(id=qid, gold=g["label"], kind=g["entityKind"], origin=s.get("origin", "unknown"),
                               partition=s.get("partition", "unknown"), strata_outcome=s.get("outcome")))
    return rows, probes


def metrics_for(rows):
    return er_metrics((r["gold"], r["outcome"]) for r in rows)


def confusion(rows):
    m = {g: {o: 0 for o in OUTCOMES} for g in ("MATCH", "NON_MATCH", "AMBIGUOUS")}
    for r in rows:
        m[r["gold"]][r["outcome"]] += 1
    return m


def sweep(rows, reject_t):
    """Accept iff score >= t; reject iff score < reject_t; otherwise unresolved. Applied to
    scored probabilistic pairs only (deterministic paths decide by rule, not by score)."""
    pool = [r for r in rows if r["path"] in ("PROBABILISTIC", "LLM_ADJUDICATED") and r["score"] is not None
            and r["gold"] in ("MATCH", "NON_MATCH")]
    out = []
    n_match = sum(1 for r in pool if r["gold"] == "MATCH")
    for t in SWEEP:
        tp = sum(1 for r in pool if r["gold"] == "MATCH" and r["score"] >= t)
        fp = sum(1 for r in pool if r["gold"] == "NON_MATCH" and r["score"] >= t)
        dec = sum(1 for r in pool if r["score"] >= t or r["score"] < reject_t)
        out.append(dict(accept_threshold=t, reject_threshold=reject_t, pairs=len(pool),
                        precision=ratio(tp, tp + fp), recall=ratio(tp, n_match), coverage=ratio(dec, len(pool)),
                        tp=tp, fp=fp))
    return out


def error_lists(rows, limit=10):
    fp = [r for r in rows if r["gold"] == "NON_MATCH" and r["outcome"] == "ACCEPTED"]
    fn = [r for r in rows if r["gold"] == "MATCH" and r["outcome"] == "REJECTED"]
    miss = [r for r in rows if r["gold"] == "MATCH" and r["outcome"] in ("UNRESOLVED", "CONFLICT")]
    keep = lambda r: dict(pairId=r["id"], kind=r["kind"], path=r["path"], outcome=r["outcome"], gold=r["gold"],
                          score=r["score"], reasons=r["reasons"], left=r["left"], right=r["right"],
                          left_source=r["left_src"], right_source=r["right_src"])
    return dict(false_positives=[keep(r) for r in fp[:limit]], false_positives_total=len(fp),
                false_negatives=[keep(r) for r in fn[:limit]], false_negatives_total=len(fn),
                missed_matches_abstained_first10=[keep(r) for r in sorted(miss, key=lambda r: r["id"])[:limit]],
                missed_matches_abstained_total=len(miss))


def crosscheck_applicable(recorded_path: Path, policy_version: str):
    """The recorded Phase 5 report is for one policy version. A comparison against decisions made with a different
    policy is not a check at all, so a mismatch there must be reported as 'not applicable', never as a failure."""
    rep = json.load(open(recorded_path, encoding="utf-8"))
    rec = rep.get("policyVersion")
    return dict(applicable=rec == policy_version, recorded_policy_version=rec, run_policy_version=policy_version,
                status=("APPLICABLE: recorded report and this run use the same policy version" if rec == policy_version else
                        f"NOT APPLICABLE: the recorded Phase 5 report is for {rec}, this run uses {policy_version}; "
                        "differences below are informational and are not failures"))


def crosscheck_phase5(rows, recorded_path: Path, applicable: bool = True):
    """Compare hold-out RESEARCHER/WORK counts with the Phase 5 evaluator report (recorded).
    With applicable=False the same comparison is computed but 'match' is None (not applicable) and the outcome goes to
    'informational_match'."""
    rep = json.load(open(recorded_path, encoding="utf-8"))
    res = {}
    for k in rep["partitions"][0]["kinds"]:
        mine = metrics_for([r for r in rows if r["partition"] == "holdout" and r["kind"] == k["entityKind"]
                            and r["origin"] == "hadoop-candidate"])
        rec = k["overall"]
        # The recorded 'labeled' includes AMBIGUOUS pairs; ours excludes them (labeled = MATCH + NON_MATCH).
        mine["labeled_incl_ambiguous"] = mine["labeled"] + mine["ambiguous"]
        pairs = [("tp", "tp"), ("fp", "fp"), ("tn", "tn"), ("fn", "fn"), ("unresolved_match", "unresolvedMatch"),
                 ("unresolved_non_match", "unresolvedNonMatch"), ("ambiguous", "ambiguous"),
                 ("labeled_incl_ambiguous", "labeled")]
        same_counts = all(mine[a] == rec[b] for a, b in pairs)
        res[k["entityKind"]] = {"match": same_counts if applicable else None,
                                "mine": {a: mine[a] for a, _ in pairs}, "recorded": {b: rec[b] for _, b in pairs}}
        if not applicable:
            res[k["entityKind"]]["informational_match"] = same_counts
        sw = sweep([r for r in rows if r["partition"] == "holdout" and r["kind"] == k["entityKind"]], 0.2)
        rs = {round(s["acceptThreshold"], 2): s for s in k["acceptSweep"]}
        same = True
        for s in sw:
            r = rs.get(s["accept_threshold"])
            if r is None:
                continue
            for a, b in (("precision", "precision"), ("recall", "recall")):
                if (s[a] is None) != (r[b] is None) or (s[a] is not None and abs(s[a] - r[b]) > 1e-9):
                    same = False
        res[k["entityKind"]]["sweep_matches_recorded_precision_recall" if applicable else "informational_sweep_matches_recorded_precision_recall"] = same
    return res


def leakage_check(gold, er_src: Path, policy_json: Path):
    """Read-only. Do gold identifiers or distinctive gold-note text appear in the entity-resolution
    production sources or in the policy/threshold files?"""
    needles = {}
    for g in gold.values():
        for k in ("queueItemId", "leftId", "rightId"):
            needles[g[k]] = k
    name_tokens = set()
    for g in gold.values():
        for m in re.findall(r"\b([A-Z][a-z]{2,}(?: [A-Z][a-z]{2,})+)\b", g.get("notes") or ""):
            name_tokens.add(m)
    scanned, hits = [], []
    for p in sorted(er_src.rglob("*")):
        if not p.is_file() or p.suffix not in LEAK_SUFFIXES:
            continue
        text = p.read_text(encoding="utf-8", errors="replace")
        scanned.append(rel(p))
        for n, kind in needles.items():
            if n in text:
                hits.append(dict(file=rel(p), needle=n, kind=kind))
        for t in sorted(name_tokens):
            if t in text:
                hits.append(dict(file=rel(p), needle=t, kind="gold-note-name"))
    policy = json.load(open(policy_json, encoding="utf-8"))
    calib_keys = [k for k in json.dumps(policy).lower().split('"') if "calibrat" in k or "gold" in k]
    return dict(files_scanned=len(scanned), gold_ids_checked=len(needles), gold_note_name_phrases_checked=len(name_tokens),
                hits=hits, leakage_found=bool(hits), policy_keys_mentioning_calibration_or_gold=calib_keys,
                scope="read-only text scan of every file under modules/entity-resolution/src/main/** with a suffix in "
                      f"{', '.join(LEAK_SUFFIXES)} for the gold queueItemIds, mention IDs and capitalised multi-word names from the gold notes",
                limits="Text scan only. It cannot show that the policy weights were not tuned by eye on gold results; "
                       "weights are hand-set constants in er-policy-v2.json and no calibration code reads the labels "
                       "directory (see NoLabelLeakageSpec / LabelPathGuard names in the repository, not re-run here).")


def real_run(summary_path, probe_path, real_decisions, gold_dir):
    out = {"status": "NOT EVALUATED against gold", "reason": None}
    summ = json.load(open(summary_path, encoding="utf-8")) if summary_path and Path(summary_path).exists() else None
    if real_decisions and Path(real_decisions).exists():
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        from freeze import gold_overlap_probe_v2  # noqa: WPS433
        probe = gold_overlap_probe_v2(Path(real_decisions), sorted(Path(gold_dir).glob("er-gold-labels-*.jsonl")))
        # The decisions file was just hashed by the probe; compare with the frozen pointer entry when it has one.
        pointer = verify_pointer(probe["decisions_file"], actual_sha=probe["decisions_sha256"])
        pointer["how"] = "sha256 computed by the overlap probe over the file that was read"
    else:
        probe = json.load(open(probe_path, encoding="utf-8"))
        # The 861 MB file is not re-read; the sha256 recorded in the frozen probe is compared with raw/POINTERS.tsv.
        pointer = verify_pointer(probe["decisions_file"], actual_sha=probe["decisions_sha256"])
        pointer["how"] = f"sha256 recorded in the frozen probe {rel(probe_path)}; the decisions file was not re-read (pass --real-decisions to re-hash it)"
    if pointer["pointer"] is not None and not pointer["verified"]:
        raise SystemExit(f"EVIDENCE CHANGED since freeze: {pointer['path']} sha256 {pointer['actual_sha256']} != POINTERS.tsv {pointer['expected_sha256']}")
    out["pointer_check"] = pointer
    out["overlap_probe"] = probe
    v2 = probe.get("probe") == "gold-overlap-v2"
    if v2:
        mi, wi = probe["mention_ids"], probe["work_ids"]
        shapes = lambda b: ", ".join(f"{k} {v['found']}/{v['distinct']}" for k, v in b["by_shape"].items())
        id_text = (f"mention IDs (RESEARCHER pairs) {mi['found_as_pair_endpoints']} of {mi['distinct']} found as pair endpoints ({shapes(mi)}); "
                   f"work IDs (WORK pairs) {wi['found_as_pair_endpoints']} of {wi['distinct']} found as pair endpoints ({shapes(wi)})")
    else:
        id_text = (f"probe v1 (mnt:v1: shape only, mention IDs and work IDs not separated): {probe['gold_mention_ids_found_as_pair_endpoints']} of "
                   f"{probe['gold_mention_ids_distinct']} distinct gold endpoint IDs found")
    if probe["gold_pairIds_found_in_decisions"] == 0:
        out["reason"] = (f"0 of {probe['gold_pairs']} gold pairs are decided in the real-data run "
                         f"({probe['decision_rows_scanned']} decisions scanned); {id_text}. The gold set was drawn from the synthetic Phase 4 sample "
                         "(queue manifest snapshot 'synthetic-sample'), so it cannot score real-data decisions.")
    else:
        out["status"] = "PARTIAL: gold overlaps the real-data run"
        out["reason"] = f"{probe['gold_pairIds_found_in_decisions']} gold pairs found; {id_text}"
    if summ:
        ct = Counter()
        for c in summ["counts"]:
            ct[(c["entityKind"], c["matchPath"], c["outcome"])] += c["count"]
        out["unlabelled_aggregates"] = dict(runId=summ["runId"], policyVersion=summ["policyVersion"], decisions=summ["decisions"],
                                            unresolvedRate=summ["unresolvedRate"], conflictRate=summ["conflictRate"],
                                            componentViolations=summ["componentViolations"],
                                            counts=[dict(kind=k[0], path=k[1], outcome=k[2], count=v) for k, v in sorted(ct.items())])
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--gold-dir", default=str(RAW / "g1_er/gold-labels-v1"))
    ap.add_argument("--strata", default=str(RAW / "g1_er/queue-v2/er-review-queue-v2.strata.jsonl"))
    ap.add_argument("--decisions", default=str(RAW / "g1_er/synthetic-sample-resolve-v2/decisions.jsonl"))
    ap.add_argument("--recorded-eval", default=str(RAW / "g1_er/phase5-holdout-eval/eval-report.json"))
    ap.add_argument("--policy", default=str(RAW / "g1_er/policy/er-policy-v2.json"))
    ap.add_argument("--real-summary", default=str(RAW / "g1_er/real-n10000/summary.json"))
    v2 = RAW / "g1_er/real-n10000/gold-overlap-probe-v2.json"
    ap.add_argument("--real-probe", default=str(v2 if v2.exists() else RAW / "g1_er/real-n10000/gold-overlap-probe.json"))
    ap.add_argument("--real-decisions", default=None)
    ap.add_argument("--er-src", default=str(REPO / "modules/entity-resolution/src/main"))
    ap.add_argument("--target-pairs", type=int, default=200)
    ap.add_argument("--out", default=str(RESULTS / "g1_er"))
    a = ap.parse_args()

    gold, files = load_gold(Path(a.gold_dir))
    strata = {x["queueItemId"]: x for x in read_jsonl(Path(a.strata))} if a.strata and Path(a.strata).exists() else {}
    decisions = load_decisions(Path(a.decisions))
    rows, probes = join(gold, decisions, strata)
    policy = json.load(open(a.policy, encoding="utf-8"))
    reject_t = policy["researcher"]["rejectThreshold"]
    cand = [r for r in rows if r["origin"] in ("hadoop-candidate", "unknown")]

    res = dict(
        group=1, status="PRELIMINARY",
        status_reason=f"gold set has N={len(gold)} pairs (< {a.target_pairs}); gold labels come from the synthetic Phase 4 sample, "
                      "not from real data; ER is to be fixed and a 100k integrated run produced; no final conclusion is drawn.",
        inputs=dict(gold_dir=rel(a.gold_dir), gold_files=len(files), gold_pairs=len(gold), target_pairs=a.target_pairs,
                    target_met=len(gold) >= a.target_pairs, decisions=rel(a.decisions), strata=rel(a.strata), policy_file=rel(a.policy), recorded_eval=rel(a.recorded_eval),
                    decisions_sha256=sha256_file(Path(a.decisions)), decisions_rows=len(decisions),
                    gold_label_counts=dict(Counter(g["label"] for g in gold.values())),
                    gold_kind_counts=dict(Counter(g["entityKind"] for g in gold.values())),
                    policy=policy["policyVersion"], queue_run="run:v1:db65143f8458b47c375cb42448c8d656 (queue manifest)",
                    decisions_label="regenerated by experiment-engineer with ResolveCli er-policy-v2 on the committed phase4-sample, "
                                    "same arguments as docs/agent-runs/phase-05/gold-eval.md (133 decisions)"),
        decided_pairs_joined=len(rows), probe_pairs_not_decided=len(probes),
        probes=dict(total=len(probes), by_label=dict(Counter(p["gold"] for p in probes)),
                    by_origin=dict(Counter(p["origin"] for p in probes)),
                    blocking_misses=sum(1 for p in probes if p["gold"] == "MATCH"),
                    note="Probe pairs were never produced by blocking; a MATCH among them is a blocking miss, never a resolver TP or FN."),
    )
    res["overall_by_kind"] = {k: metrics_for([r for r in cand if r["kind"] == k]) for k in sorted({r["kind"] for r in cand})}
    res["overall_all_kinds"] = metrics_for(cand)
    res["by_partition"] = {p: {k: metrics_for([r for r in cand if r["partition"] == p and r["kind"] == k])
                               for k in sorted({r["kind"] for r in cand})} for p in sorted({r["partition"] for r in cand})}
    res["by_match_path"] = {k: {pth: metrics_for([r for r in cand if r["kind"] == k and r["path"] == pth])
                                for pth in sorted({r["path"] for r in cand if r["kind"] == k})}
                            for k in sorted({r["kind"] for r in cand})}
    res["confusion_matrix"] = {k: confusion([r for r in cand if r["kind"] == k]) for k in sorted({r["kind"] for r in cand})}
    res["confusion_matrix"]["ALL"] = confusion(cand)
    res["errors"] = error_lists(cand)
    res["threshold_sensitivity_researcher_probabilistic"] = {
        "reject_threshold": reject_t, "partition_all": sweep([r for r in cand if r["kind"] == "RESEARCHER"], reject_t),
        "partition_holdout": sweep([r for r in cand if r["kind"] == "RESEARCHER" and r["partition"] == "holdout"], reject_t),
        "partition_calibration": sweep([r for r in cand if r["kind"] == "RESEARCHER" and r["partition"] == "calibration"], reject_t),
        "note": "Decisions carry a score, so a sweep is possible. Applies to scored probabilistic pairs only. The calibration partition "
                "is the partition the policy owner could see when setting weights, so calibration numbers are in-sample."}
    xa = crosscheck_applicable(Path(a.recorded_eval), policy["policyVersion"])
    res["crosscheck_applicability"] = xa
    res["crosscheck_vs_recorded_phase5_holdout_report"] = crosscheck_phase5(rows, Path(a.recorded_eval), applicable=xa["applicable"])
    res["real_data_run"] = real_run(a.real_summary, a.real_probe, a.real_decisions, a.gold_dir)
    res["leakage_check"] = leakage_check(gold, Path(a.er_src), Path(a.policy))

    out = Path(a.out)
    write_json(out / "g1_er_results.json", res)

    md = ["# Group 1: entity resolution (PRELIMINARY)\n", f"Gold set N={len(gold)} (< {a.target_pairs}); labels are on the synthetic sample, not real data.\n"]
    hdr = ["slice", "labeled", "ambiguous", "TP", "FP", "TN", "FN", "unres. MATCH", "unres. NON_MATCH", "conflict", "precision", "recall", "F1", "coverage"]
    def row(name, m):
        return [name, m["labeled"], m["ambiguous"], m["tp"], m["fp"], m["tn"], m["fn"], m["unresolved_match"], m["unresolved_non_match"],
                m["conflict_match"] + m["conflict_non_match"], m["precision"], m["recall"], m["f1"], m["coverage"]]
    md.append("## Candidate pairs (decided by blocking+resolver), by partition and kind\n")
    r_ = []
    for p, kk in res["by_partition"].items():
        for k, m in kk.items():
            r_.append(row(f"{p}/{k}", m))
    for k, m in res["overall_by_kind"].items():
        r_.append(row(f"all partitions/{k}", m))
    md.append(md_table(hdr, r_))
    md.append("\n## By match path (all partitions)\n")
    r_ = [row(f"{k}/{pth}", m) for k, pp in res["by_match_path"].items() for pth, m in pp.items()]
    md.append(md_table(hdr, r_))
    md.append("\n## Confusion matrix (gold x outcome), RESEARCHER and WORK candidate pairs\n")
    for k, cm in res["confusion_matrix"].items():
        md.append(f"\n{k}\n\n" + md_table(["gold"] + OUTCOMES, [[g] + [cm[g][o] for o in OUTCOMES] for g in cm]))
    md.append("\n## Threshold sensitivity (RESEARCHER, scored probabilistic pairs; reject threshold %.2f)\n" % reject_t)
    for part in ("partition_holdout", "partition_calibration"):
        md.append(f"\n{part}\n\n" + md_table(["accept t", "pairs", "TP", "FP", "precision", "recall", "coverage"],
                                              [[s["accept_threshold"], s["pairs"], s["tp"], s["fp"], s["precision"], s["recall"], s["coverage"]]
                                               for s in res["threshold_sensitivity_researcher_probabilistic"][part]]))
    md.append("\n## Errors\n")
    e = res["errors"]
    md.append(f"False positives: {e['false_positives_total']}. False negatives (MATCH and REJECTED): {e['false_negatives_total']}. "
              f"Missed matches that were abstentions (UNRESOLVED or CONFLICT): {e['missed_matches_abstained_total']} (first 10 listed in the JSON).\n")
    rr = res["real_data_run"]
    md.append("\n## Real-data run (er-policy-v2, run:v1:03aa19cf03437758a0da587d01b59ee5)\n")
    md.append(f"Status: **{rr['status']}**. {rr['reason']}\n")
    lk = res["leakage_check"]
    md.append(f"\n## Leakage check\n\nFiles scanned: {lk['files_scanned']}; gold identifiers checked: {lk['gold_ids_checked']}; "
              f"gold-note name phrases checked: {lk['gold_note_name_phrases_checked']}; hits: {len(lk['hits'])}. Leakage found: **{lk['leakage_found']}**.\n")
    write_text(out / "g1_er_tables.md", "\n".join(md))
    print(f"g1: gold={len(gold)} decided_joined={len(rows)} probes={len(probes)} leakage_hits={len(lk['hits'])}")


if __name__ == "__main__":
    main()
