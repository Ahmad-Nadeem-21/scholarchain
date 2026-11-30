# Phase 16 DRAFT v1.1 — code-reviewer re-review P16-R2 (archived by the orchestrator)

**Verdict: APPROVE.** Findings: critical 0, major 0, minor 4, nit 7. This is the single re-review the human asked for (decision item 1). The remaining minors and nits are **not routed**. They wait on the human.

## Scope
- `experiments/eval/**`: the P16-X2 repairs, raw addenda and regenerated results
- `docs/evaluation.md`, `docs/limitations.md`, `docs/threat-model.md` (P16-C2)
- A-4 in `docs/agents.md` (P16-F1), checked against `docs/agent-runs/phase-15/decisions.md:653-730`
- `experiments/gold-set-v2/**` (P16-X3)

Checks performed:
- Group 6 parser: correct on both raw M2 cases. 14 review files were spot-checked against the per-phase counts.
- More than 60 doc numbers match `results/` or `m1-diagnosis.md`.
- Groups 1, 3 and 4 still contain no conclusions.

## Status of the P16-R1 findings
- **Closed:**
  - M2
  - m1, m2 (one residual, nit n-a), m3, m4, m5, m7, m8, m9
  - n1, n2, n3, n4
  - n5: closed by human decision 5; note at `threat-model.md:27`
  - n6: annotated; figure corrected in the gate draft (see n-f)
- **Partially open:** m6. Section 17 is fixed, but stale text remains at `limitations.md:116` (finding 2).
- **Deferred by human decision 2:** M1. `evaluation.md` §3.4 is now truthful, carries the label "diagnosed, NOT fixed", and states that its figures are not frozen in raw/.

## Findings (minor)
1. **`docs/evaluation.md:347`** says "no reviewer verdict section states a critical or security finding". This is false. Four verdict lines name security majors:
   - phase-11 `review-report-01-infra-12b.md:8` ("5 major (M1, M2 and M5 are security)")
   - phase-11 `-02:6` ("3 major (all security)")
   - phase-11 `-03:5`
   - phase-12 `review-report-02-infra-12c.md:5`

   The `security` column counts only standalone use as a severity. Owner: documentation-engineer (optionally experiment-engineer for a results-JSON note).
2. **`docs/limitations.md:116`** still says "The local n100000 run is prepared and not run". This contradicts §17 and `g5_perf_results.json`: Hadoop n100000 completed (1,777,025 ms), ER failed, Spark was skipped. Owner: documentation-engineer.
3. **`docs/limitations.md` §11 (`:148-156`)** is stale against decision 4. It does not mention gross ~28.2 from daily Cost Explorer or the pending A-4. Owner: documentation-engineer.
4. **The group 6 parser still withholds plainly stated tallies:**
   - `phase-13/review-report-04-rereview-i2-r2.md:5`: "review-3 majors" is read as major=3, which conflicts with the "0 major" on the same line. This fails closed, and no test covers the hyphen case.
   - `phase-05/review-report-03.md:13`: the conflict check withholds the counts.
   - `phase-04/review-report.md:7`: wrongly classified as multi-part.

   True totals are at least: REQUEST_CHANGES 25, major 47, minor 222, nit 180. The docs already disclose the totals as lower bounds (`evaluation.md:54`, `:392`). Proposed fix: `(?<![-\w])`, a test, an optional cited override table, then a rerun. Owners: experiment-engineer, then documentation-engineer.

## Nits
- **n-a.** `evaluation.md:30`, `:477`: by default group 1 compares the probe-recorded hash with POINTERS and does not re-read the file (`eval_g1_er.py:205-208`). State the mechanism. (documentation-engineer)
- **n-b.** `experiments/eval/manifest.yaml:46` still says "under separate diagnosis". (experiment-engineer)
- **n-c.** `threat-model.md:41` (T7) cites only A-3. Add "(A-4 pending)". (documentation-engineer)
- **n-d.** `evaluation.md:312` should also say that the stricter USD 2.00 session cap applies now (`agents.md:142`). (documentation-engineer)
- **n-e.** A-4 states nothing about the period after 2026-11-30. Suggest a sentence that any cost action after that date escalates. (factory-engineer, for the human at ratification)
- **n-f.** `human-gate-draft.md:36` says 27; it should be 28. The count of inaccurate claims omits the third n6 item. *(Orchestrator: corrected in the gate draft.)*
- **n-g.** `evaluation.md` §2.2 must note two things for V2 scoring: the frame excludes 7,855 big-block researcher pairs (`gold-set-v2/manifest.yaml:29`), and stratified sampling needs population weights. (documentation-engineer, when V2 is scored)

## Checked and correct
- **A-4.** Every citation is accurate: D-27 `:653-665` (quote `:656`, 2.50 at `:658`), D-28 `:671`, D-29 `:679`, D-30 item 1 `:686`, D-32 `:730`, `prompt.md:34`.
  - It is labelled pending in six places.
  - The stricter A-3 figures stay binding until restart (`:142`, `:383`).
  - The A-3 bullets are preserved verbatim.
  - There is no tool, ownership, hook or permission change, and CLAUDE.md restates no cost figure.
- **GOLD-SET-V2.**
  - The sheet is blind: 0 forbidden columns or tokens, enforced by `test_sampler.py:195-197`.
  - There are 31 strata. Allocations total R 160 / W 60. Populations sum to 405,844, which equals the eligible count, so every eligible pair is in exactly one stratum.
  - Sampling is deterministic, with the seed as specified.
  - The split (HOLDOUT 111 / CALIBRATION 109) was fixed before any labels.
  - No gold-label read: only the queue files are read.
  - The guide mapping is correct, and version-of→NON_MATCH matches `gold/queue/README.md:79-81`.
  - No secret-like content.
- **Ownership.** Every write was in its owner's paths, and `modules/**` is unchanged.

## Unverified questions
- **Q1.** Do `candidateIds[0]` for the ≥1000-key exclusion, the 100-pair diversity threshold, and the W-E-A-1/2 band edges match the full P16-E1 rules? *(Orchestrator: the rules were archived in `gold-v2-sampling-rules.md`. The work order to experiment-engineer reproduced them verbatim, including those three points. Confirmation by entity-resolution-engineer is not yet done.)*
- **Q2.** The bytes of `raw/SHA256SUMS` are confirmed only by the orchestrator's `sha256sum -c`.
