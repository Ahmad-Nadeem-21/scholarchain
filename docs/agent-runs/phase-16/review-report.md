# Phase 16 DRAFT v1: code-reviewer report P16-R1 (archived by the orchestrator)

**Verdict: REQUEST_CHANGES (blocker 0, major 2, minor 9, nit 6).** This was a single pass, as the human prompt asked. No repair loop was started, and repairs are held for the human's decision.

Orchestrator verification of the majors (read-only, 2026-11-25):
- M1 is confirmed. In `experiments/eval/results/g2_graph/g2_graph_results.json`, lines 993-1025, the three supporting works of edge `cae:v1:72fcd577333a70c7d9e549735d40fcaa` are `dblp:conf/sc/RajovicRMRVGBNS16`, `doi:10.1109/sc.2016.37` and `openalex:W2516529309`. All three carry the title "The Mont-Blanc prototype: an alternative approach for HPC systems".
- M2 is confirmed. `raw/g6_factory/agent-runs/phase-05/review-report-02.md:14` reads "Findings 1-8, 11, 12, 13 and nit 14 are closed". `raw/g6_factory/agent-runs/phase-02/review-report.md:10` reads "Four minor findings and four nits".

---

## Summary
Scope:
- `experiments/eval/**`: scripts, manifest, rubric, tests, raw/, POINTERS.tsv, SHA256SUMS, results/
- `docs/evaluation.md`
- the section 18 bullet in `docs/limitations.md`
- `docs/agent-runs/phase-16/{prompt.md, agent-report.md}` (context)

Two verified defects affect groups that the human required to be COMPLETE:
- the group 2 provenance audit found a duplicated work that inflates an edge weight, and the report misdescribes it and leaves it out;
- the group 6 severity parser counts finding IDs as counts.

Apart from those, the review found:
- more than 35 numbers in `docs/evaluation.md` match results/raw, except where the defects are reported;
- groups 1, 3 and 4 contain no conclusions;
- the group 1 scope warning (`docs/evaluation.md:61`) is prominent and correct;
- writes are confined to the owned paths.

Commands run: none (read-only). SHA256SUMS was checked for internal consistency only.

## Major
**M1. Group 2: a duplicated work found by the audit is misdescribed and not reported as a negative result.**
- Locations: `docs/evaluation.md:155`, `:149`, `:173`; `eval_g2_graph.py:76-93`; `g2_graph_results.json:983-1042`; `g2_graph_tables.md:92`.
- Edge `cae:v1:72fcd577333a70c7d9e549735d40fcaa` (Daniel Ruiz / Dirk Brommel) has jointPublicationCount 3. Its three supporting works are one paper, "The Mont-Blanc prototype…", 2016, held as three canonical works that were never merged. The edge weight is therefore inflated threefold.
- The doc says "only crossref and openalex source records besides the DBLP-prefixed id", and it reports "Duplicates … all 0".
- `duplicates()` is ID-level only.
- Impact: 1 of 20 audited edges (5%) has an inflated weight, and a negative result is hidden in a group that is meant to be COMPLETE.
- Fix:
  - experiment-engineer adds a cross-source work-duplicate check (normalized title plus year over nodes/works) and labels the existing checks "ID-level";
  - documentation-engineer corrects lines 155, 149 and 173 and section 10.
- Root cause: unverified (Q1).

**M2. Group 6: the severity parser counts finding IDs as counts and misses multi-part verdicts.**
- Locations: `eval_g6_factory.py:26-27`, `:54-66`.
- Examples:
  - `phase-05/review-report-02.md:14` "…and nit 14 are closed" is parsed as nit 14.
  - In the same file, Part A reads REQUEST_CHANGES (:13) and Part B reads APPROVE (:17). Part B falls outside the 4-line window, so the file is classed as a plain REQUEST_CHANGES.
  - `phase-02/review-report.md:10-11` "Four minor findings and four nits … (and nit 8)" is parsed as nit 8, minor 0. The correct counts are minor 4, nit 4.
- Impact:
  - the nit total of 186 (`docs/evaluation.md:303`) is inflated by at least 18;
  - the minor total of 207 is understated;
  - REQUEST_CHANGES 25 and unparsed 3 are each off by at least 1.
- Fix: count-shaped regex contexts, handling of spelled-out numbers, a scan of the whole verdict section, the two raw cases added as unit tests, a rerun, and a doc update.

## Minor
- **m1.** Self-tests do not cover groups 2, 4 (spike tallies), 5 and 7 or `crosscheck_phase5`. The group 6 fixtures are clean lines only, so they would pass with M2 present. The group 1 fixture has no CONFLICT and no WORK case. (experiment-engineer)
- **m2.** The doc overstates input SHA256 verification (`docs/evaluation.md:28`, `:439`):
  - the parquet tree is listed only in `spark-v2-run-file-index.tsv`;
  - `eval_g1_er.py` never verifies POINTERS (P001 included);
  - `eval_g3_retrieval.py:73` reads the live `docs/agent-runs/phase-15/prompt.md`;
  - P002-P004 are unused.
  (experiment-engineer, documentation-engineer)
- **m3.** Results embed absolute machine paths (`g1_er_results.json:465,469`, `g2_graph_results.json:327`). Byte-identical reruns therefore break on any other checkout, and the paths leak a local username. (experiment-engineer)
- **m4.** "0 of 45 gold mention IDs" is partly true by construction: the probe regex (`freeze.py:114`) matches only `mnt:v1:`, while the 45 include work IDs. The pairId result of 0 of 168 still holds. Fix `docs/evaluation.md:61` and `docs/limitations.md:225`. (experiment-engineer, documentation-engineer)
- **m5.** The rerun commands are incomplete:
  - group 1 defaults `--policy` to er-policy-v2 and `--recorded-eval` to Phase 5 (`eval_g1_er.py:208-209`);
  - `freeze.py:128` hardcodes `decisions_file`;
  - the group 4 rerun omits `--part2`;
  - `*_rerun` dirs under results/ make `hash_results --check` report DIFFERENT.
  (experiment-engineer, documentation-engineer)
- **m6.** `docs/limitations.md:214` (section 17) is stale. It says n100000 "prepared, not run", which contradicts `docs/evaluation.md:260-270` and commit 0777760. (documentation-engineer)
- **m7.** The NOT EVALUATED list is incomplete. It omits:
  - adjudicated group 6 counts ("human-rewrote 0" sits beside the two disclosed Phase 1 manual edits);
  - repair iterations for phases 14 and 15;
  - hook blocks that were not pasted into reports;
  - phase 1 reviewer verdicts;
  - group 1 inter-rater agreement (one labeler);
  - group 2 cross-source duplicates;
  - a stored demo-path record.
  (documentation-engineer)
- **m8.** The "ownership refusals" label overclaims (`docs/evaluation.md:306`, `eval_g6_factory.py:128`). It is really "BLOCKED-ON naming another agent". (documentation-engineer, experiment-engineer)
- **m9.** Some group 5 and group 7 figures are hardcoded but presented as measured: `eval_g5_perf.py:106` (1679 s), `:205` (467/72), `:191` (cap 2.00), `:97`; `eval_g7_repro.py:109` (3 defects). P030 is frozen but never parsed. (experiment-engineer)

## Nit
- **n1.** The leakage-scan scope text (`eval_g1_er.py:167`) does not match the filter at `:153`, which also covers .conf and .md.
- **n2.** `docs/evaluation.md:345` drops ", 10 IAM" (`g7_repro_tables.md:18`).
- **n3.** `duplicate_rate_edge_rows` (`eval_g2_graph.py:92`) can double-count.
- **n4.** `eval_g4_answers.py:106` counts rows as files, and no Cohen's kappa is computed although the rubric calls for it.
- **n5.** raw/ duplicates the AWS account ID and an SSO role ARN that names a person (`raw/g6_factory/agent-runs/phase-15/decisions.md:310`). These copies come from already-committed evidence. No credentials or keys were found, and no file is oversized (the largest is about 115 KB). The human decides whether to commit a second copy.
- **n6.** The archived experiment-engineer report contains inaccurate statements:
  - `agent-report.md:135` gives 15 ambiguous items; 27 is correct;
  - `:90` says "Precision is never below 1.0", but `g1_er_tables.md:64-66` shows 0.9429, 0.9412 and 0.9375 at thresholds 0.25-0.35;
  - `:101` misdescribes the audit exception (M1).
  The orchestrator annotates these in the gate draft and does not rewrite the archived report.

## Work-order item 8
27 is correct (3 review-verdict items + 9 review-severity items + 15 manual-changes items). The report's "15" is the manual-changes subtotal.

## Checked and correct
- Group 1 definitions:
  - recall uses all gold MATCH pairs as the denominator;
  - coverage and unresolved rate use MATCH+NON_MATCH;
  - AMBIGUOUS pairs are excluded and counted;
  - the 35 probe pairs are excluded;
  - the sweep pool is 63;
  - the real-run aggregates recompute: 154,841/384,883 = 0.4023, and 14,870/384,883 = 0.0386.
- Group 2 audit sampling is deterministic (seed 16 over sorted IDs).
- P001 carries a hash, and POINTERS entries carry bytes and SHA256.
- Writes are confined to the owned paths, and the gold labels are untouched (concatenated hash d176da84… equals the Phase 5 record).

## Unverified questions
- **Q1.** The root cause and frequency of the three-way Mont-Blanc work split across the 10,104 works are unknown: a missing DOI on the DBLP record, the WORK EXACT_ID policy, or the Hadoop identifier keys. Diagnosis belongs to entity-resolution-engineer and hadoop-engineer.
- **Q2.** `manual_action_required` counts 18 by regex and about 17 by line grep, and the regex misses "### MANUAL ACTION REQUIRED" headings. The figure is a candidate count.

## Reviewer handoff
- experiment-engineer: M1, M2, m1, m2, m3, m4, m5, m9, n1, n3, n4; then rerun and rehash, keeping raw/ immutable.
- documentation-engineer: M1/M2 doc text, m2, m4, m5, m6, m7, m8, n2.
- entity-resolution-engineer and hadoop-engineer: Q1, only if the human wants it.
- human: n5 and n6.
- After the repairs, a single re-review covering the whole repaired diff.
