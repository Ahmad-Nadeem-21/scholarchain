"""Group 4: answer quality from the recorded Nova spike spike-nova-v5-fix (2026-11-18, FIXTURE). STATUS: PRELIMINARY.

Reports what the recorded spike file says, recomputed from its per-call and per-claim rows and cross-checked
against its own totals. It makes no model call and no AWS call. Human ratings are read from
experiments/eval/ratings/*.csv when such files exist (they do not yet; NOT PERFORMED).

  python experiments/eval/scripts/eval_g4_answers.py [--spike FILE] [--benchmark FILE] [--part2 FILE] [--ratings-dir DIR]
"""
from __future__ import annotations

import argparse
import csv
import json
import sys
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from evallib import EVAL_DIR, RAW, RESULTS, md_table, ratio, rel, write_json, write_text  # noqa: E402

CRITERIA = ["groundedness", "correctness", "completeness", "clarity", "abstention_appropriate"]


def aggregate_ratings(rows):
    """rows: dicts with question_id, rater and integer columns in CRITERIA (blank = not rated)."""
    out = {}
    for c in CRITERIA:
        vals = [int(r[c]) for r in rows if str(r.get(c, "")).strip() != ""]
        out[c] = dict(n=len(vals), mean=ratio(sum(vals), len(vals)))
    out["raters"] = sorted({r["rater"] for r in rows})
    out["questions_rated"] = len({r["question_id"] for r in rows})
    out["rows"] = len(rows)
    out["inter_rater_agreement"] = (kappa_by_criterion(rows) if len(out["raters"]) >= 2
                                    else "NOT COMPUTED: fewer than 2 raters (Cohen's kappa needs at least two)")
    return out


def load_ratings(rd: Path):
    """(rows, file names): one entry per CSV file, one row per rating. A file count is never a row count."""
    rows, files = [], []
    if rd.exists():
        for f in sorted(rd.glob("*.csv")):
            files.append(rel(f))
            with open(f, encoding="utf-8", newline="") as fh:
                rows.extend(csv.DictReader(fh))
    return rows, files


def cohens_kappa(pairs):
    """Cohen's kappa for two raters over the same items: (po - pe) / (1 - pe). `pairs` is a list of (rating_a, rating_b).
    Returns None when there are no items or when chance agreement is 1 (both raters constant and equal): undefined, never a fake 1."""
    n = len(pairs)
    if n == 0:
        return None
    po = sum(1 for a, b in pairs if a == b) / n
    ca, cb = Counter(a for a, _ in pairs), Counter(b for _, b in pairs)
    pe = sum((ca[c] / n) * (cb[c] / n) for c in set(ca) | set(cb))
    return None if pe == 1 else (po - pe) / (1 - pe)


def kappa_by_criterion(rows):
    """Pairwise Cohen's kappa for every rater pair and criterion, over the questions both raters rated on that criterion."""
    raters = sorted({r["rater"] for r in rows})
    out = {}
    for c in CRITERIA:
        by = {}
        for r in rows:
            if str(r.get(c, "")).strip() != "":
                by.setdefault(r["rater"], {}).setdefault(r["question_id"], int(r[c]))  # first rating per (rater, question)
        per = {}
        for i, a in enumerate(raters):
            for b in raters[i + 1:]:
                common = sorted(set(by.get(a, {})) & set(by.get(b, {})))
                per[f"{a}|{b}"] = dict(items=len(common), kappa=cohens_kappa([(by[a][q], by[b][q]) for q in common]))
        out[c] = per
    return out


def spike_tallies(s: dict, part2: dict):
    """Pure function over a parsed spike file (and the part 2 expectation map): schema validity per stage, claim
    support tallies, and abstention agreement. Recomputed from the per-call and per-claim rows and cross-checked
    against the file's own recorded totals."""
    calls = s["calls"]
    stage = {}
    for st in ("PLAN", "SYNTHESIZE"):
        cs = [c for c in calls if c["stage"] == st]
        valid = sum(1 for c in cs if c["schemaValid"])
        rec = s["totals"]["byStage"][st]
        stage[st] = dict(calls=len(cs), schema_valid=valid, rate=ratio(valid, len(cs)), retries=sum(1 for c in cs if c["attempt"] > 1),
                         recorded=dict(calls=rec["calls"], schemaValid=rec["schemaValid"], schemaValidRate=rec["schemaValidRate"]),
                         matches_recorded=(len(cs) == rec["calls"] and valid == rec["schemaValid"]))
    claims = [c for q in s["questions"] for c in q["claims"]]
    by_status = Counter(c["status"] for c in claims)
    by_code = Counter(code for c in claims for code in c["codes"])
    claim_block = dict(total=len(claims), by_status=dict(by_status), by_code=dict(by_code),
                       support_rate_verified_over_all=ratio(by_status.get("VERIFIED", 0), len(claims)),
                       recorded_by_status=s["verification"]["claimsByStatus"], recorded_by_code=s["verification"]["claimsByCode"],
                       matches_recorded=dict(by_status) == s["verification"]["claimsByStatus"] and dict(by_code) == s["verification"]["claimsByCode"],
                       by_claim_type=dict(Counter(c["claimType"] for c in claims)),
                       questions_with_claims=sum(1 for q in s["questions"] if q["claims"]),
                       unsupported_or_partial=[dict(question=q["id"], claimType=c["claimType"], status=c["status"], codes=c["codes"])
                                               for q in s["questions"] for c in q["claims"] if c["status"] != "VERIFIED"])
    # Abstention quality: compare outcome with the committed fixture expectation (part 2 'expect'); not a human rating.
    abst = []
    for q in s["questions"]:
        e = part2.get(q["id"])
        exp = None if e is None else e["expect"]
        abst.append(dict(id=q["id"], state=q["state"], reason=q["reasonCode"], expected_kind=None if exp is None else exp.get("kind"),
                         expected_reason=None if exp is None else exp.get("reason"),
                         agrees=None if exp is None else (q["state"] == exp.get("kind") and (q["reasonCode"] or None) == (exp.get("reason") or None))))
    n_abst = sum(1 for q in s["questions"] if q["state"] == "ABSTAINED")
    abst_block = dict(
        questions=len(s["questions"]), answered=sum(1 for q in s["questions"] if q["state"] == "ANSWERED"), abstained=n_abst,
        abstained_by_reason=dict(Counter(q["reasonCode"] for q in s["questions"] if q["state"] == "ABSTAINED")),
        per_question=abst, agreement_with_fixture_expectation=ratio(sum(1 for x in abst if x["agrees"]), sum(1 for x in abst if x["agrees"] is not None)),
        note="Expectations come from benchmark part 2 (a committed fixture oracle written by test-engineer), not from a human rating. "
             "The human note as recorded in docs/agent-runs/phase-15/decisions.md:429 (D-17, spike 7 PASS) calls R01/B01 NO_EVIDENCE a fixture limitation and A01/U01 CLARIFICATION_NEEDED correct behaviour; that is a recorded judgement, not an independent rating.")
    return dict(stage=stage, claims=claims, claim_block=claim_block, abst=abst, abst_block=abst_block)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--spike", default=str(RAW / "g4_answers/spike-nova-v5-fix.json"))
    ap.add_argument("--benchmark", default=str(RAW / "g4_answers/benchmark-part1.json"))
    ap.add_argument("--part2", default=str(RAW / "g3_retrieval/benchmark-part2.json"))
    ap.add_argument("--questions-d", default=str(RAW / "g4_answers/questions-d-v1.json"))
    ap.add_argument("--ratings-dir", default=str(EVAL_DIR / "ratings"))
    ap.add_argument("--out", default=str(RESULTS / "g4_answers"))
    a = ap.parse_args()

    s = json.load(open(a.spike, encoding="utf-8"))
    bench = json.load(open(a.benchmark, encoding="utf-8"))
    part2 = {e["id"]: e for e in json.load(open(a.part2, encoding="utf-8"))["entries"]}
    qd = json.load(open(a.questions_d, encoding="utf-8"))

    t = spike_tallies(s, part2)
    stage, claim_block, abst, abst_block = t["stage"], t["claim_block"], t["abst"], t["abst_block"]
    claims, by_status, by_code = t["claims"], Counter(claim_block["by_status"]), Counter(claim_block["by_code"])
    ratings, rating_files = load_ratings(Path(a.ratings_dir))
    res = dict(
        group=4, status="PRELIMINARY", status_reason="fixture-class spike on 15 of the 28 benchmark questions; benchmark will grow to 30; human ratings not performed; real-data answers not run",
        evidence_class="FIXTURE (Nova 2 Lite via Bedrock on the fixture graph, 2026-11-18; recorded, not re-run)",
        spike=dict(file="raw/g4_answers/spike-nova-v5-fix.json", schema=s["schema"], generatedAt=s["generatedAt"], model=s["model"], region=s["region"],
                   calls=s["totals"]["callsUsed"], cost_usd=s["totals"]["costUsd"], latency_ms=s["totals"]["latencyMs"], retries=s["totals"]["retries"],
                   input_tokens=s["totals"]["inputTokens"], output_tokens=s["totals"]["outputTokens"]),
        benchmark=dict(version=bench["benchmarkVersion"], questions=len(bench["questions"]), target=30, target_met=len(bench["questions"]) >= 30,
                       spike_questions=len(s["questions"]), spike_ids_in_benchmark=sorted(q["id"] for q in s["questions"] if q["id"] in {x["id"] for x in bench["questions"]}),
                       not_in_spike=len(bench["questions"]) - len(s["questions"]),
                       experiment_d_questions_d_v1=dict(count=len(qd), note="a different, PROPOSED (not approved) set of template questions for experiment D; not part of the 28")),
        plan_schema_validity=stage["PLAN"], synthesis_schema_validity=stage["SYNTHESIZE"],
        claim_support=claim_block, abstention=abst_block,
        identifier_accuracy="NOT EVALUATED as a separate rate: the spike file records claim-level verification status (slots evidenceIds, researcherIds, value) but no per-identifier comparison; the VERIFIED share is the only recorded proxy.",
        numeric_accuracy="NOT EVALUATED as a separate rate: same reason. UNSUPPORTED claims in the file carry codes SEMANTIC_ONLY_SUPPORT, CONTEXT_IS_DESCRIPTIVE; none carries a value-mismatch code.",
        human_ratings=("NOT PERFORMED: no file under experiments/eval/ratings/. Template: experiments/eval/rubric/human-rating-rubric.md" if not ratings
                       else dict(files=len(rating_files), file_names=rating_files, rows=len(ratings), aggregate=aggregate_ratings(ratings))))
    out = Path(a.out)
    write_json(out / "g4_answers_results.json", res)
    md = ["# Group 4: answer quality (PRELIMINARY, FIXTURE, recorded spike-nova-v5-fix)\n",
          md_table(["measure", "value"], [
              ["PLAN schema valid", f"{stage['PLAN']['schema_valid']}/{stage['PLAN']['calls']}"],
              ["SYNTHESIZE schema valid", f"{stage['SYNTHESIZE']['schema_valid']}/{stage['SYNTHESIZE']['calls']}"],
              ["claims VERIFIED / total", f"{by_status.get('VERIFIED', 0)}/{len(claims)} ({claim_block['support_rate_verified_over_all']:.4f})"],
              ["claims by status", dict(by_status)], ["claims by code", dict(by_code)],
              ["questions answered / abstained", f"{abst_block['answered']} / {abst_block['abstained']}"],
              ["abstentions by reason", abst_block["abstained_by_reason"]],
              ["agreement with fixture expectation", abst_block["agreement_with_fixture_expectation"]],
              ["cost USD, calls", f"{s['totals']['costUsd']}, {s['totals']['callsUsed']}"],
              ["latency p50 / p95 ms", f"{s['totals']['latencyMs']['p50']} / {s['totals']['latencyMs']['p95']}"],
              ["benchmark questions (target 30)", res["benchmark"]["questions"]],
              ["identifier / numeric accuracy", "NOT EVALUATED (not recorded as a separate metric)"],
              ["human ratings", "NOT PERFORMED" if not ratings else "see JSON"]]),
          "\n## Per-question state\n", md_table(["id", "state", "reason", "expected", "agrees"],
                                               [[x["id"], x["state"], x["reason"], f"{x['expected_kind']}/{x['expected_reason']}", x["agrees"]] for x in abst])]
    write_text(out / "g4_answers_tables.md", "\n".join(md))
    print("g4:", {k: stage[k]["matches_recorded"] for k in stage}, "claims match recorded:", claim_block["matches_recorded"])


if __name__ == "__main__":
    main()
