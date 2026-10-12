# Phase 5 review report 07: code-reviewer, gold-evaluation results review

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision.

---

## 1. Summary

Scope: review of the Phase 5 hold-out gold evaluation. Files read: `docs/agent-runs/phase-05/gold-eval.md` (whole); `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-report.json` (whole) and `eval-summary.txt` (whole); `docs/agent-runs/phase-05/review-report-06.md` and `human-gate.md`; `Evaluator.scala`, `GoldEvalCli.scala`, `ErCli.scala:1-100`, `ErIo.scala:60-95`; `gold/queue/README.md`, the v2 manifest, the v2 strata (partly in full, then grep counts), and the first lines of the v2 queue; label files 01, 15, 16, 17 in full plus greps across all 17 label files; `er-policy-v2.json` thresholds, `docs/course-spec.md:1200-1244`, `agent-report.md:70-104`, and grep hits in the repair records.

**Verdict: APPROVE.** Every number in the report traces to the evaluator output or to arithmetic on it. The evaluator handles these labels correctly. No leakage found. Remaining problems are framing and labelling gaps in the report, all minor or nit. **The results are fit for the human to use in accepting Phase 5**, provided the human accepts them as a test of policy logic on a synthetic, nearly all-positive hold-out with no rejects, not as evidence of accuracy (see Human decisions).

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash). Relied on the orchestrator's sha256 values and marker checks in `gold-eval.md:7-19`, the agent's pasted sbt header (`gold-eval.md:48`), and the agent's post-run checks (`gold-eval.md:50`). The label-set sha256 was not recomputed by the reviewer.

## 4. Gate status
**APPROVE**: critical 0, major 0, minor 4, nit 5.

## 5. BLOCKED-ON
none

## 6. Open issues

### Verification results (checks 1–7)

**Check 1. Numbers: all verified.**
- Headline metrics: P/R/F1/coverage overall and per path, confusion matrices, per-origin counts, end-to-end figures, `unobservedPairs`, falsePositives/falseNegatives/unresolvedMatches counts and the WORK block all match `eval-summary.txt:1-32` and `eval-report.json`.
- Accept sweep: every row in `gold-eval.md:150-162` matches `partitions[0].kinds[0].acceptSweep` (0.85 → R 0.1212; 0.8 → R 0.333, 11 accepted; 0.5 → R 0.848, coverage 0.800; 0.4 → R 0.909, coverage 0.857; 0.35 → P 0.9375; 0.3 → P 0.941, R 0.970; 0.25 → P 0.943, R 1.0, 36 accepted).
- Reject sweep: counts 0/1/7/23/32 match `rejectSweep`.
- Reliability bins match `calibration`; bins sum to 35 (AMBIGUOUS excluded).
- Reason codes: the 32 unresolved matches split 12 llm-disabled, 13 llm-ineligible, 5 unresolved-band, 2 ambiguous-linked-name. All 32 scores match the JSON to the precision shown.
- Agent's own division: unresolved rate 35/67 = 0.522 labelled as such (`:108`).
- Scratchpad figures: the two NON_MATCH scores are labelled (`:145`); the AMBIGUOUS score is not (m2).

**Check 2. Evaluator correctness on these labels: verified.**
- Hold-out partition: strata hold 88 hold-out items (researcher hadoop-candidate 67, researcher random probes 3, work candidates 8, work random probes 3, work name-affinity probes 7).
- Researcher cell counts: 8+10+10+5+3 PROBABILISTIC (36), 16+2 deterministic (18), 6+4+3 EXACT_ID (13); reproduce the per-path labeled counts.
- Strata outcomes match decisions: probabilistic ACCEPTED (3) = TP 3; deterministic UNRESOLVED (2) = unresolved-match 2; probabilistic UNRESOLVED (33) = 30 MATCH + 2 NON_MATCH (4241ccf7, 4d2a66db, hold-out, strata lines 69 and 77) + 1 AMBIGUOUS (071289c6, line 16).
- Unresolved matches are MATCH labels (spot checks d51e74b0, e31f0ec6, e81c200e, 18ca3d59, 1d69c61a, c13b1226).
- AMBIGUOUS exclusion: `Evaluator.scala:156-175` uses recall denominator = MATCH only, coverage denominator = non-ambiguous; calibration bins drop AMBIGUOUS at `:248`. So 32/66 = 0.485 and 3/35 = 0.086.
- Probes never decided (`Evaluator.scala:290-291`); no probe label is MATCH, so blocking misses are 0.
- IPW recomputed by hand: weights (available / hold-out labeled per cell) 17/8, 17/10, 17/10, 9/5, 4/3, 29/16, 4/2, 8/6, 9/4, 3/3, and 345/3 for random probes. Weighted TP = 4 + 29 + 8 + 9 + 3 = 53.0. Weighted unresolved matches = 4 + 17 + 15.3 + 17 + 5.4 = 58.7. Weighted matches = 111.7; 53.0 / 111.7 = 0.4745. Matches.
- unobservedPairs = 3: single-pair cells at strata lines 35, 68, 148, all in the calibration partition, as reported.

**Check 3. Hold-out discipline and leakage: verified.**
- `GoldEvalCli.scala:87-99` writes only hold-out files; no `eval-calibration-*` file exists (Glob).
- `eval-report.json` holds one partition, `holdout`. The `calibration` field at `partitions[0].kinds[*].calibration` is per-score reliability bins over hold-out PROBABILISTIC and LLM pairs (`Evaluator.scala:242-250`), not the calibration partition.
- Policy and queue hashes unchanged; marker FRESH after the run.
- v3 candidates framed as future work on new data only; no change to v2 proposed (`gold-eval.md:172`).
- Informational: `Evaluator.evaluate` computes calibration-partition metrics in memory on every run (`Evaluator.scala:344`) and discards them (`GoldEvalCli.scala:87-89`); never written or printed.

**Check 4. Label integrity: no sign of tampering or of policy-informed labels.**
- Queue is blind: no score, outcome, path or partition (queue line 1; README:19-20, 83-85). A9 neutral (README:69-72).
- Case-insensitive grep of all labels for score, outcome, threshold, partition, policy, LLM and path terms returned nothing.
- Notes reason from record contents and other queue items. See human decisions for dates and the missing pre-run hash.

**Check 5. Validity claims.** Present (`:175-178`, `:199-201`) but not prominent enough for one point (m1).

**Check 6. runId difference: explained; does not matter.**
- `ErIo.scala:86` derives `configDigest` from `upickle.write(policy)`, so any edit to v2's content changes the runId.
- `repair-04.md:133` already recorded that regenerating after the repair-04 v2 edit gives exactly `run:v1:e99cbd4f…`, the runId the eval-time ResolveCli produced.
- The match confirms that the evaluated policy is the final, pinned v2.
- Repairs 02–04 each recorded that no decision or stratum moved, so the strata used for IPW are still valid (n3).

**Check 7. Work-order coverage (`course-spec.md:1229-1237`).**
- Present: P/R/F1, confusion matrix and coverage per kind; metrics by path (LLM path n/a with reason); threshold sensitivity; policy, prompt and model versions; thresholds (match `er-policy-v2.json:6-8, 43-45`); unresolved rate; representative errors.
- Not available: FP and FN examples (0 exist; "when available" applies).
- Missing: feature definitions (m3); at least 200 reviewed pairs (168; human decision 4 already records this).

### Findings

**m1. Minor: the headline "no false negatives" is vacuous, because the hold-out contains no REJECTED decision for either kind.** `gold-eval.md:30, :63, :114-115`
- Evidence: every REJECTED column is 0 at `eval-report.json` `partitions[0].kinds[0|1].confusion.rows.*.REJECTED`; the only researcher REJECTED cells in the whole universe are strata lines 35 and 68, both in calibration; WORK candidates are all EXACT_ID/ACCEPTED (manifest `availableByCell`).
- Scenario: the human reads the bold "no false positives and no false negatives" (`:30`) and concludes the reject path was validated. In fact FN and TN are structurally 0; reject threshold and logic never exercised on the hold-out.
- Related wording: `:199` says "2 NON_MATCH … among decided pairs", but no NON_MATCH pair received an accept or reject decision in either kind (both researcher NON_MATCH pairs were UNRESOLVED). So precision is also never tested by a negative that received an accept or reject.
- Impact: overstates the evidence for phase acceptance; the numbers themselves are correct.
- Fix: addendum stating in the Summary that the hold-out has zero REJECTED outcomes (FN = TN = 0 carries no information), that no NON_MATCH pair was accepted or rejected in either kind, and the synthetic-data caveat.
- Owner: entity-resolution-engineer writes the addendum; orchestrator appends it to the human-owned record.

**m2. Minor: the "all figures from eval-report.json / eval-summary.txt" header is contradicted by unlabelled out-of-evaluator content.** `gold-eval.md:55` vs `:105`, `:111`, `:125-138`
- `:105` gives the AMBIGUOUS pair's score 0.6612 and reason codes from the scratchpad ResolveCli run; only `:38` says so, `:105` does not. `:111` is labelled as scratchpad. The "Why the policy did not accept" column (`:125-138`) is the agent's reading of the fixtures (e.g. "ORCID 001X stated on one side"), not evaluator output.
- Scenario: a reader cites 0.6612, or a causal explanation, as an evaluator result.
- Fix: mark `:105` "(scratchpad ResolveCli, not evaluator)"; label the column "agent interpretation of fixture records"; narrow the `:55` header.
- Owner: entity-resolution-engineer (addendum).

**m3. Minor: feature definitions are missing from the gold-evaluation report.** `gold-eval.md:58`
- The spec (`course-spec.md:1237`) requires them. The report gives only `er-features-v2`. The only written definitions (`agent-report.md:81-84`) describe the pre-repair features; repair-03 and repair-04 later changed affiliation handling (`human-gate.md:29-36`).
- Scenario: a grader or human cannot tell from the evaluation record which features produced these scores.
- Fix: the addendum lists the er-features-v2 definitions and weights, or cites exact source lines in `Features.scala` and `er-policy-v2.json`.
- Owner: entity-resolution-engineer.

**m4. Minor: the threshold-sensitivity "Accepted" column counts the AMBIGUOUS pair, but P/R exclude it, and the table has gaps.** `gold-eval.md:162` ("36") and `:154-161` ("—" cells)
- `Evaluator.scala:215` counts every scored pair including AMBIGUOUS. At 0.25 the 36 accepted pairs are 33 MATCH + 2 NON_MATCH + 1 AMBIGUOUS; precision 0.943 = 33/35.
- The JSON holds coverage and accepted counts for every row (e.g. 0.85: coverage 0.114, 4 accepted); the report shows "—" and drops the 0.45, 0.55, 0.65 and 0.75 rows.
- Fix: note that accepted counts include the AMBIGUOUS pair; fill the table from `acceptSweep`.
- Owner: entity-resolution-engineer.

**n1. Nit: the reliability bins' scope is not stated.** `gold-eval.md:170`. Bins cover only hold-out PROBABILISTIC and LLM pairs with AMBIGUOUS removed (35), per `Evaluator.scala:242-248`. State the scope. Owner: entity-resolution-engineer.

**n2. Nit: "Of 64 MATCH pairs the policy decided, 32 came out UNRESOLVED".** `gold-eval.md:31`. "Decided" here means "had a decision record", contradicted by UNRESOLVED. Use "Of 64 MATCH candidate pairs". Owner: entity-resolution-engineer.

**n3. Nit: the runId cause is reported as "not verified", although the evidence was on record.** `gold-eval.md:178`. `repair-04.md:133` records the same `e99cbd4f…`; `ErIo.scala:86` shows the derivation. Cite both; this turns the discrepancy into positive confirmation that the final v2 was evaluated. Owner: entity-resolution-engineer.

**n4. Nit: calibration-partition labels were looked up.** `gold-eval.md:106`. The agent knows calibration item 0b5081ff is AMBIGUOUS. The orchestrator's pre-flight totals (`:9`) let anyone derive the calibration label distribution by subtraction (about 53 MATCH, 23 NON_MATCH, 1 AMBIGUOUS). No metrics against the policy were computed, so harmless; calibration labels exist for tuning; hold-out result unaffected. No fix required; for the future, avoid partition-crossing lookups in evaluation reports. Owner: entity-resolution-engineer and orchestrator (practice note).

**n5. Nit: the `git status --porcelain` unchanged evidence (`gold-eval.md:14, :50`) cannot detect modifications inside the untracked `modules/entity-resolution/`.** The proof that no source changed rests on the FRESH marker (with its documented mtime limit) and the policy and queue hashes, adequate here. For later phases, the evaluation record should say which evidence actually supports this claim. Owner: orchestrator (evidence practice).

### Human decisions (not defects)
1. **Accept the evidence limits.** On the hold-out: precision rests on 32 accepts, all on MATCH pairs; no NON_MATCH pair was accepted or rejected; zero REJECTED outcomes; LLM path empty; works tested only through EXACT_ID (8 pairs); IPW recall (0.474) rests on 3 random draws per kind, with weights 115 (researcher) and 21 (work); all data synthetic. If accepted on that basis, record it in `human-gate.md`.
2. **168 versus 200 pairs** (`course-spec.md:1230`). Already recorded as decision 4. Confirm it still stands now that results exist.
3. **Label-set provenance.** Label files 02–17 carry `labeledAt: 2026-10-12`. File 01 carries 2026-10-06. That is one day after this session's date (2026-10-11). It may be a timezone or typing issue; please confirm. No label-set hash was recorded before the run (pre-flight recorded only counts, `gold-eval.md:9`); `d176da84…6dbc` was taken after the run. Confirm the edits to files 15–17 (mtimes 21:55–22:00) were yours and finished before dispatch. Record `d176da84…6dbc` in `human-gate.md` as the gold label set of record.
4. **Gold semantics.** Several notes justify MATCH through other items ("item 39 precedent", "items 143/151", "items 153/161"): cluster-level, transitive judgment, while the policy decides pair by pair from record evidence. Part of the measured recall gap reflects this (e.g. e81c200e, bd0cd751). Decide whether that is the intended gold definition.
5. **Optional addendum.** Decide whether m1–m4 must be fixed by an addendum before acceptance (recommended for m1) or can be logged as known risks, as with n1-r05 and n2-r05.

### Unverified questions
- Is the "Why the policy did not accept" narrative at `gold-eval.md:125-138` accurate against the fixtures? Only row 1 confirmed, from queue line 1, where the coauthors include "Bexley Tamarind".
- Carried: S2 "arXiv" venue reliability; DBLP bare-name variants; UMR and CNRS as generic tokens.

## 7. Handoff to orchestrator
- entity-resolution-engineer: one addendum to the gold-evaluation report covering m1 (most important: vacuous FN, no rejects, synthetic caveat in the Summary), m2, m3, m4, n1, n2 and n3. Report text only; no policy, source, queue or label change is needed, and none may be made to v2.
- orchestrator: append the addendum to `docs/agent-runs/phase-05/` (human-owned evidence). n4 and n5 are practice notes for later evaluation records.
- human: decisions 1–5 above. Record the label-set hash, confirm the label dates, and record acceptance of the evidence limits in `human-gate.md` before the verdict.
