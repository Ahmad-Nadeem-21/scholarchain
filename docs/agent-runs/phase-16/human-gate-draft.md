# Phase 16 human gate: DRAFT (prepared by the orchestrator; NOT a human decision)

This draft contains no ratification statement, no acceptance and no commit hash. The human writes those.

- Run status: **DRAFT v2 (finalization part 1)**, 2026-11-29.
- Deadline: Mon 2026-11-30 23:00 CST.
- The orchestrator has staged and committed nothing. Phase 16 v2 work was committed by the human in between, for example `0833beb` and `8c6e3aa`.
- No code review has been run on part 1. The human will request one pass after G3 is in.

## Human decisions recorded in Phase 16 v2 (verbatim, from the human's messages)

- **G1 / GOLD-SET-V2 (2026-11-29):**
  - Initial wording: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics as a policy-logic check and real-data label-free ER statistics; real-data precision/recall NOT MEASURED. The sheet remains in the repo for future labelling."
  - Finalization wording: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics (168 pairs) as a policy-logic check, plus label-free real-data ER statistics (outcome distribution, coverage, unresolved/conflict rates) for er-policy-v2 and v3 at n10000, and the v2→v3 M1 result (clusters 5→2, excess support 2,364→2,268; replay 18/12 confirmed by the full run). Real-data precision/recall NOT MEASURED; the blind sheet stays for future labelling."
- **G4:** "finalize as-is (spike-based, 28/30 questions, no human ratings), clearly labelled."
- **G2/G5/G6/G7:** "refresh with the v3 evidence and SF-1/SF-2/SF-3, the heap sensitivity runs, the QuerySpec fragility finding, the SSO-classpath incident, and the orphaned-JVM factory note."
- **G3:** "leave a placeholder section; it will be filled from the retrieval run tonight."
- **Runtime fused (review-08 decision 1):** "Experiment E records the runtime evidence-bundle fusion as NOT EVALUATED (reason: needs offline adapters for graph-read/resolver/text ports; out of time). Rank-fusion is the evaluated fused method."
- **SF-3 (heap runs):** "single-JVM ResolveCli needs more than 12 GB at n100000 (5,995,333 candidates); fix = distributed or partitioned ER, out of scope; integrated real-data run stays at n10000."
- **er-policy-v3 replay (change set 2, decision 2):** "Accept the 18 accepted / 12 conflict replay as er-policy-v3's result. No v4; do not tune thresholds on these groups."
- **AWS profile (review-08 decision 4):** "The AWS profile used will be "scholarchain" (no least-privilege profile exists; existing disclosed limitation)."
- Other review decisions are quoted in the review reports. The review-10 and review-13 decisions are quoted in `review-report-11.md` and in `deferred-to-phase-17.md`.

## Group status (v2, part 1)

| Group | Status | Evidence |
|---|---|---|
| 1 Entity resolution | **FINAL (reframed by human decision).** Block A: synthetic GOLD-SET-V1 (168 pairs, er-policy-v2) as a policy-logic check: P 1.0, R 0.536, F1 0.698. Block B: label-free real-data statistics at n10000 (413,699 candidates; unresolved 0.3743, conflict 0.0360 for both v2 and v3; 18 pairs changed). **Real-data precision/recall NOT MEASURED.** | `experiments/eval/g1-v2/results/` |
| 2 Graph correctness | **COMPLETE, v2 and v3.** On v3: 0 referential-integrity violations on 12 checks, 0 duplicates, 100% edge support, provenance audit 20/20. Duplicate-DOI clusters 5→2 and excess support 2,364→2,268. Known-graph tests are cited from the last recorded run (2026-11-22, 142 tests, 0 failed) and were not rerun. | `experiments/eval/g2-v3/results/` |
| 3 Retrieval | **PENDING.** Placeholder until the real-data vector load and the Experiment E retrieval run. Runtime fused is NOT EVALUATED; rank-fusion is the evaluated fused method. | `experiments/E/` |
| 4 Answer quality | **FINAL as-is.** Spike-based (spike-nova-v5-fix, fixture). Benchmark of 28 of the 30 target questions, of which the spike answered 15. Human ratings NOT PERFORMED. | `experiments/eval/g4-final/results/` |
| 5 Performance and elasticity | **COMPLETE.** v3 n10000: 711 s (ER 169 s, Spark 522 s). n100000 v3: 8g OOM at 426 s; 12g HEAP-SENSITIVITY OOM at 744 s; two 20g attempts stopped by the human (memory), so there is no 20g data. SF-1 is supported by inference, SF-2 is untested, SF-3 is confirmed beyond 12 GB. Scale-in is NOT MEASURED and query load is NOT EVALUATED. | `experiments/eval/g5-v3/results/` |
| 6 Agentic factory | **COMPLETE, lower bounds.** Phase 16 has 15 review files (10 APPROVE, 5 REQUEST_CHANGES; major 9, minor 51, nit 62), 8 completed v2 repair loops, 22 inaccurate claims caught, and 14 file-evidenced guard blocks. Factory notes N-a, N-b and N-c are below. | `experiments/eval/g6-v2/results/` |
| 7 Reproducibility | **COMPLETE, except the current full `sbt check`, which is PENDING** (running at the time of writing). Three failed `sbt check` runs were repaired: cs3 (contract pins) and cs4/cs4-r2 (QuerySpec 504, FRAGILE, test-only fix). The SSO-classpath incident was fixed. The raw-evidence byte-exactness fix is in. | `experiments/eval/g7-v2/results/` |

## Factory notes for this phase (orchestrator's own record)

- **N-a: crossModuleTests not run before review.** The human recorded that the change set was approved after per-module tests only. The cause was the orchestrator's work orders, which asked only for per-module gates. From P16-V2-S4 onward, every owner was required to run `crossModuleTests` before reporting.
- **N-b: orphaned JVMs.** Agents ran sbt as background commands with time limits. When a limit killed the shell, the sbt JVM survived and held the sbt boot lock, which blocked later agents. This happened three times. The human stopped the stale processes, PIDs 41680 and 9720, then 40236 and 36716; the orchestrator recorded these from `tasklist`. The human then ran the gates in the foreground.
- **N-c: git worktree refused for agents.** `git worktree add` to a scratch directory is refused by `guard-dangerous.sh` (`constitutional-file-write`). A run-bisect is therefore human-only.
- **Orchestrator relay error.** The orchestrator relayed documentation-engineer's false claim that the decision-5 threat-model note "had never been written". It was caught in review-11.

## Open items and decisions for the human

1. **G3:** after the retrieval run, route the freeze and the G3 write-up, then the single review pass the human asked for.
2. **G7:** freeze the result of the current full `sbt check` (`.ops/sbt-check-p16cs6.log` was still being written at freeze time) as a new versioned g7-v2 result.
3. **Review-15:** the re-review (RL8) is still open. Findings #5, #6 and #7, and nit 9, were fixed in X6. The doc findings are being fixed in D5.
4. **A-5** (`experiments/gold-set-v2/labels/**` human-owned) is still pending ratification. Ratifying it is optional while no labels exist.
5. **Deferred to Phase 17:** see `deferred-to-phase-17.md`.

## Human ratification

_(left blank for the human)_
