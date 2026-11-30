# Phase 16 v2: code-reviewer pass on the G1 reframing (P16-V2-R9), assembled by the orchestrator

## Scope

The human's decision on G1, verbatim: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics as a policy-logic check and real-data label-free ER statistics; real-data precision/recall NOT MEASURED. The sheet remains in the repo for future labelling."

Work reviewed:

| Work order | Owner | Changes |
|---|---|---|
| P16-V2-X5 | experiment-engineer | New `eval_g1_v2.py` and `test_g1_v2.py`; frozen `experiments/eval/g1-v2/{raw,results}`; `gold-set-v2` manifest, guide and `SHA256SUMS` amended |
| P16-V2-D4 | documentation-engineer | `docs/evaluation.md` banner, §2 rewritten, threats, §10, §12, and the §3.4 bullet |

Reported test results: eval tests 72 OK, gold-set-v2 tests 36 OK. All SUMS files verify, and `hash_results.py --check` reports IDENTICAL.

## Verdict

**REQUEST_CHANGES** (critical 0, major 1, minor 6, nit 7).

What holds:

- Block A is labelled a synthetic policy-logic check everywhere it appears.
- Block B uses no match or miss wording.
- Every §2 number matches the frozen tables and JSON.
- The statistics logic is correct: half-open bands, per-kind denominators, `pairId`-keyed transitions (413,699 distinct pair IDs in both runs), and component downgrades equal to the summary.
- 18 pairs changed and 12 conflicts remain, consistent with `PolicyV3Spec.scala:184,194`.
- Freeze verifies against independent expected hashes, and analyze refuses on a hash or byte mismatch with the pointer.
- The hand amendments to the generated GOLD-SET-V2 sheet are within experiment-engineer's ownership, and the old hashes are recorded.

## Findings

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | **major** | documentation-engineer | `docs/evaluation.md:238` says "No v3 ER run and no v3 graph exist", which contradicts the amended `:237` and §2.2 (v3 run `run:v1:60416006…`, `experiments/A/local-v3-n10000/raw/spark-run-stats.json`). |
| 2 | minor | documentation-engineer | `:240` still gives the v3 excess-support figure as an "expectation". It was measured: 2,364 → 2,268 (ALL), 1,182 → 1,134 (2015-2023). |
| 3 | minor | documentation-engineer | `:429` "FP = 0 everywhere" does not name Block A, so it can be read as a real-data claim. |
| 4 | minor | documentation-engineer | Stale methods and reproduce text: `:35` (52 tests; now 72), `:7` (results path convention), §12 `:489,512-523` (no `eval_g1_v2.py` or g1-v2 checks, and no note that they need `.ops/`). |
| 5 | minor | experiment-engineer | `gold-set-v2/manifest.yaml:5` wrongly says a rerun of `build_sheet.py` would leave the sums unchanged. `build_sheet.py:552,555-565` rewrites the manifest and its `SHA256SUMS` line. |
| 6 | minor | experiment-engineer | `eval_g1_v2.py:336,364-365`: analyze does not verify `raw/SHA256SUMS` or re-check `expected_sha256`. `:370-376` records summary/recount disagreement but does not stop the run. |
| 7 | minor | experiment-engineer | `test_g1_v2.py` has no tests for the refusal paths: the analyze "EVIDENCE CHANGED" refusal, the freeze "EVIDENCE MISMATCH" refusal, analyze refusing an existing `--out`, and `read_expected_sha`. |
| 8 | nit | experiment-engineer | The `component-conflict` definition (`eval_g1_v2.py:166-167`) omits the `conflict-pair`, `same-work-slots` and `version-of` causes (`Resolver.scala:732-752`). |
| 9 | nit | experiment-engineer | `FORBIDDEN_KEYS` matches exact key names only. Freeze leaves a partial `raw/` directory after a mismatch. |
| 10 | nit | experiment-engineer | `gold-set-v2/manifest.yaml:623` (generated) names other label locations than `labels/`, which is the A-5 path. |
| 11 | nit | documentation-engineer | `:164` links the manifest without "do not open before labelling". |
| 12 | nit | documentation-engineer | The §10 rows are out of order. "96.2%" is a rounded derivation. The 18/12 figure should also cite `PolicyV3Spec.scala:154-194`. |
| 13 | nit | documentation-engineer | `:531` still has "<200-pair gold dir>". |

## Stale G1 wording elsewhere (outside this scope)

- `experiments/eval/manifest.yaml:31-37` still marks G1 PRELIMINARY and says "<200". Owner: experiment-engineer.
- `README.md:524` has D07 as "gold set and evaluation results `TODO(results)`". Owner: documentation-engineer.
- `docs/limitations.md` §18 does not record the 2026-11-29 decision. Owner: documentation-engineer.
- `docs/evaluation.md:237` labels group 2 "(PRELIMINARY)". Owner: documentation-engineer.
- `reports/final-report.md` does not exist. `demo-script.md` and the rubric have no occurrences.

## Reviewer question answered by the orchestrator

`docs/agent-runs/phase-16/deferred-to-phase-17.md` was modified by the orchestrator in this session. It appended the review-11, review-13 and review-14 deferrals and corrected item 5, as phase evidence assembly allows.

> **Correction (orchestrator, 2026-11-30, after review-17 finding 1):** the sentence above is wrong about review-14. The review-14 deferrals were not appended at that time; only the review-11 and review-13 sections and the item-5 correction had been made. The review-14 and review-16 sections were added on 2026-11-30.
