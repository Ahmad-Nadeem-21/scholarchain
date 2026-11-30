# Phase 16 human gate: DRAFT (prepared by the orchestrator; NOT a human decision)

This is a draft. It contains no ratification statement, acceptance, or commit hash; the human writes those. Session date: 2026-11-25. Run status: **DRAFT v1.1**, after the human's decisions on v1 (see `prompt.md`, "Human decisions" 1-5). Deadline: Mon 2026-11-30 23:00 CST. Nothing is staged or committed.

## Evidence
- `prompt.md`: the human prompt, the update, and the human's decisions 1-5, verbatim.
- `agent-report.md`: Reports 1-2 (v1); Round 2 Reports 3-8.
- `review-report.md`: P16-R1 on v1. REQUEST_CHANGES (2 major, 9 minor, 6 nit).
- `review-report-02.md`: P16-R2, the single re-review of the repair diff. **APPROVE** (0 major, 4 minor, 7 nit; these are not routed).
- `m1-diagnosis.md`: the M1 root cause, read-only, **not fixed**.
- `gold-v2-sampling-rules.md`: the entity-resolution-engineer's sampling rules for GOLD-SET-V2.
- Changed or new files outside `docs/agent-runs/`:
  - `docs/evaluation.md` (new)
  - `docs/limitations.md` (modified)
  - `docs/threat-model.md` (modified)
  - `docs/agents.md` (A-4, **constitutional, pending ratification and restart**)
  - `experiments/eval/**` (new)
  - `experiments/gold-set-v2/**` (new)

## Checks the orchestrator ran (observed output)
| Check | Result |
|---|---|
| `python -m unittest discover -s experiments/eval/tests` | OK (52 tests, per the agent and documentation-engineer reruns; the orchestrator's run printed OK) |
| `python experiments/eval/scripts/hash_results.py --check` | IDENTICAL |
| `sha256sum -c raw/SHA256SUMS` and `raw/SHA256SUMS-ADDENDUM-v1.1` | RAW_OK |
| grep for "konum" in `experiments/eval/results` | 0 files |
| `experiments/gold-set-v2`: `sha256sum -c SHA256SUMS` | OK; 220 rows and 220 distinct pairIds; kinds RESEARCHER and WORK; 0 hidden-key columns; 0 outcome or partition tokens |
| `bash .claude/hooks/verify-tests-ran.sh --check` (v1) | FRESH. No Scala, sbt, or project file changed in this phase |
| `git diff --stat` after A-4 | `docs/agents.md` and `docs/limitations.md` only (before the C2 doc edits) |

There were no AWS calls, no model calls, and no production-code changes. The full `sbt check` was not rerun. The 3279/0 figure (2026-11-23) is the human's record.

## Group status (v1.1)
| Group | Status |
|---|---|
| 2 Graph correctness | Complete. ID-level checks are clean. **Cross-source work duplicates are measured and diagnosed but NOT fixed:** 5 DOI clusters, 1,182 of 175,807 edge rows inflated by +2 (§3.4). These figures come from scratchpad diagnosis scripts and are not yet frozen in raw/. |
| 5 Performance and elasticity | Complete. Scale-in is NOT MEASURED; query load is NOT EVALUATED. |
| 6 Agentic factory | Complete, with lower-bound counts: REQUEST_CHANGES 24, major 46, minor 211, nit 168, ambiguous 28. R2 finding 4 says the true totals are at least 25/47/222/180, and the "security" column understates the reviews (R2 finding 1). |
| 7 Reproducibility | Complete. Results contain no absolute paths; reruns are byte-identical. |
| 1 Entity resolution | PRELIMINARY. GOLD-SET-V1 is synthetic (0 of 168 pairs overlap the real run). The GOLD-SET-V2 labeling sheet is ready, and labels are not yet performed. |
| 3 Retrieval | PRELIMINARY. No real-data vectors exist. |
| 4 Answer quality | PRELIMINARY. The spike covers 15 of 28 questions on fixtures. No human ratings yet. |

## Annotations to the archived agent reports (not rewritten)
**Inaccurate agent claims caught in this phase: 5.**
- Report 1 says "15 ambiguous items". The figure was 27 in v1 and is **28** in v1.1 (`results/g6_factory/g6_factory_tables.md`).
- Report 1 says "Precision is never below 1.0" for the sweep. It is wrong: the sweep shows 0.9429, 0.9412, and 0.9375 at thresholds 0.25-0.35.
- Report 1 misdescribes the audit exception as "only crossref/openalex records". It is three canonical works for one paper (M1).
- Report 5 (ER) says Spark shows "three nodes". Spark measured 4.
- Report 5 (ER) calls "34 DBLP works an extraction gap". They are IDENTIFIER_CONFLICT by design; the real gap is 14 works (hadoop-engineer).

## Guard blocks in this phase
All of these were over-blocks of read-only commands, analysis commands, or prose. None executed and none were bypassed.
- orchestrator: 3 (`unknown-cwd-target`, `constitutional-file-write`, `secret-read` on the prose "secrets.")
- experiment-engineer: 4 in X1, at least 1 in X3 (`opaque-write-argument`)
- documentation-engineer: 2
- entity-resolution-engineer: 1
- hadoop-engineer: 2

## Decisions for the human
1. **Ratify or reject A-4** (`docs/agents.md`), then restart the session. Open points:
   - Is there a separate hard stop below 30.06?
   - What limit applies after 2026-11-30? (R2 nit n-e suggests that every cost action escalates.)
   - What cap applies to any session other than the final run?
2. **The M1 fix.** Should entity-resolution-engineer implement er-policy-v3 so that same-DOI duplicate OpenAlex records are treated as non-authoritative with corroboration, with tests? spark-engineer would then rerun and verify. This changes run IDs, edge weights, and group 2.
3. **The 14-record `doi.ieeecomputersociety.org` DOI gap** (hadoop). Fix it or record it. Fixing it changes work IDs and blocking.
4. **Label GOLD-SET-V2.** Label a *copy* of `experiments/gold-set-v2/GOLD-SET-V2-sheet.csv` following `LABELING-GUIDE.md`, and do not open the key or the manifest. Decide where the completed labels go (suggested: `modules/entity-resolution/gold/labels/`, which is human-owned).
5. **The P16-R2 minors and nits** (doc fixes 1-3, parser finding 4, n-a through n-g). Route them now or fold them into the v2 run.
6. **Freeze the M1 figures** into `experiments/eval/raw` and add the cross-source check to the group 2 harness. This should follow, or happen together with, decision 2.

## Rerun commands for the PRELIMINARY groups (from `experiments/eval/manifest.yaml`)
Exact strings are in `docs/evaluation.md` §12. Reruns write to `experiments/eval/reruns/<name>/`.
- G1: `eval_g1_er.py --gold-dir … --decisions … --strata … --policy … --recorded-eval … --real-decisions … --real-summary … --out experiments/eval/reruns/g1_er`
- G3: `eval_g3_retrieval.py --run <frozen retrieval-run.json> --out experiments/eval/reruns/g3_retrieval`
- G4: `eval_g4_answers.py --spike … --benchmark … --part2 … --ratings-dir experiments/eval/ratings --out experiments/eval/reruns/g4_answers`
- All groups: `bash experiments/eval/scripts/run_all.sh`, then `python experiments/eval/scripts/hash_results.py --check`

## Human ratification
_(left blank for the human)_
