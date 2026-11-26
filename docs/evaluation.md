# ScholarChain evaluation (Phase 16)

> **DRAFT v1.1 (2026-11-25), not final. Groups 1, 3 and 4 are PRELIMINARY and carry no conclusions. The final version follows after real-data gold labels exist (GOLD-SET-V2, labels not yet performed), real-data vectors are loaded, the benchmark reaches 30 questions, and the fixed ER produces a 100k integrated run. v1.1 repairs the findings of review P16-R1 ([`review-report.md`](agent-runs/phase-16/review-report.md)); group 2 now records a measured negative result (section 3.4) that is diagnosed and not fixed.**

Author: documentation-engineer. Computation: experiment-engineer (`experiments/eval/`). Full verified report of the computing agent: [`agent-runs/phase-16/agent-report.md`](agent-runs/phase-16/agent-report.md). Human instructions: [`agent-runs/phase-16/prompt.md`](agent-runs/phase-16/prompt.md).

Path convention: "G" files below are under `experiments/eval/results/`. Every number in this document is copied from a result table or JSON named next to it, or from a raw file named in [`POINTERS.tsv`](../experiments/eval/raw/POINTERS.tsv). No number was computed by hand in this document.

Status by group:

| Group | Topic | Status |
|---|---|---|
| 1 | Entity resolution | PRELIMINARY |
| 2 | Graph correctness | COMPLETE |
| 3 | Retrieval | PRELIMINARY |
| 4 | Answer quality | PRELIMINARY |
| 5 | Performance and elasticity | COMPLETE (scale-in not measured, query load not evaluated) |
| 6 | Agentic factory | COMPLETE (regex counts) |
| 7 | Reproducibility | COMPLETE |

Source of the status: [`manifest.yaml`](../experiments/eval/manifest.yaml).

## 1. Methods

### 1.1 Freeze, then compute

1. `experiments/eval/scripts/freeze.py` copied every input into `experiments/eval/raw/` once (590 files, listed with SHA256 in [`raw/SHA256SUMS`](../experiments/eval/raw/SHA256SUMS)). Raw files are not modified afterwards; a correction is a new file. v1.1 added only append-only files: [`raw/SHA256SUMS-ADDENDUM-v1.1`](../experiments/eval/raw/SHA256SUMS-ADDENDUM-v1.1) (hashes of the new raw files) and [`raw/POINTERS-ADDENDUM-v1.1.tsv`](../experiments/eval/raw/POINTERS-ADDENDUM-v1.1.tsv) (which pointers the scripts used, and which are unused and kept for provenance: P003, P028, P041).
2. Large or non-repository inputs (an 861,557,580-byte ER decisions file, a 190 MB Spark parquet tree, committed experiment records) are not copied. They are referenced by path, byte count and SHA256 in [`raw/POINTERS.tsv`](../experiments/eval/raw/POINTERS.tsv). What is verified, and against what:
   - The Spark parquet tree (group 2) is verified file by file (389 of 389) against [`raw/g2_graph/spark-v2-run-file-index.tsv`](../experiments/eval/raw/g2_graph/spark-v2-run-file-index.tsv), not against `POINTERS.tsv`.
   - Group 1 verifies the ER decisions file (P001) against the SHA256 in `POINTERS.tsv`.
   - Group 3 reads the frozen copy of the Phase 15 prompt under `raw/g6_factory/agent-runs/phase-15/`, not the live docs file.
   - The addendum lists the pointers that were used and those that were not (see above).
3. One script per group computes the tables. Scripts use the Python standard library, plus pyarrow and pandas in group 2 and matplotlib for plots ([`manifest.yaml`](../experiments/eval/manifest.yaml), `tooling`).
4. Derived outputs are hashed in [`results/SHA256SUMS`](../experiments/eval/results/SHA256SUMS). `hash_results.py --check` reports whether a rerun reproduces them byte for byte.
5. The metric functions have a self-test of 52 tests (`experiments/eval/tests/test_eval.py` and `test_eval_groups.py`). The first file covers ER precision, recall, F1 and coverage on a hand-computed fixture, the confusion matrix, threshold sweep, undefined rates returning none instead of 0, retrieval recall, precision and MRR, reviewer verdict parsing, and the ratings aggregate. The second covers groups 1, 2, 4, 5, 6 and 7, the gold-overlap probe and the hasher (agent report, Report 8; `manifest.yaml`, `self_test`). The count was confirmed by running `python -m unittest discover -s experiments/eval/tests` for this document: "Ran 52 tests ... OK".
6. No AWS call, no model call and no sbt test run was made for this evaluation. One `ResolveCli` run on the committed `phase4-sample` fixture was made to regenerate the Phase 5 evaluation input (no model, no AWS). The only sbt command was that run ([`manifest.yaml`](../experiments/eval/manifest.yaml), `approval`; agent report, COMMANDS RUN).

### 1.2 Evidence classes

Classes are defined in [`evidence-classes.md`](evidence-classes.md) and are not summed or compared as equal.

| Class | Used in this evaluation for |
|---|---|
| FIXTURE | Group 1 (synthetic sample), group 3 (recorded Phase 9 scores), group 4 (recorded Bedrock spike on fixtures), the unit-test counts in group 2 |
| REAL-DATA (LOCAL) | Group 2 (Spark v2 run on the real `n10000` subset), group 5 local 10k vs 100k scaling, the real-data ER aggregates in group 1 |
| REAL-DATA (EMR) | Group 5 EMR scale-out (Hadoop step only) |
| Process evidence | Groups 6 and 7 (repository records, not data runs) |

### 1.3 Limits of the group 6 regex counts

Group 6 counts come from regular expressions over archived agent reports; the patterns are written into [`g6_factory_results.json`](../experiments/eval/results/g6_factory/g6_factory_results.json) (`patterns`, `limitations`). The recorded limits are:

- Severity counts are the reviewers' own stated counts in the verdict section (first verdict line to the next heading). Finding bodies were not re-counted. Only count-shaped contexts count ("N minors", "minors: N", spelled-out numbers one to twenty, or a tally of two or more "label N" pairs on one line); a lone "nit 14" is a finding ID and is ignored.
- **The parser is conservative: it withholds counts rather than guessing when they are ambiguous.** A section with two distinct verdict tokens, or with conflicting counts, is marked ambiguous and excluded from the totals. The totals are therefore lower bounds for the files the parser could not read, and 4 review-verdict items and 9 review-severity items are listed as ambiguous (28 ambiguous items in all, with 15 "manual changes" items; [`g6_factory_results.json`](../experiments/eval/results/g6_factory/g6_factory_results.json), `ambiguous`).
- Phases 14 and 15 have no `repair-NN` files by the naming pattern, although agent reports show repairs. Repair counts are a lower bound by file naming.
- BLOCKED-ON counts are files whose STATUS line is BLOCKED-ON. A repair file can still quote an earlier agent status.
- Hook blocks are counted only by the exact guard message. Hook activity not pasted into a report is invisible.
- Ownership violations, manual interventions, human-rewritten artifacts and inaccurate claims are matching-line counts (candidates). They overlap and include prose that mentions the concept without an incident.
- "Manual changes" items are an upper bound on disclosed interventions. The gate files of phases 9 to 15 have no such heading, so their manual interventions are not countable by this method.
- Phase 1 to 6 reports use older formats, so a zero there can be a format gap and not an absence.

## 2. Group 1: Entity resolution (PRELIMINARY)

Source: [`g1_er_tables.md`](../experiments/eval/results/g1_er/g1_er_tables.md), [`g1_er_results.json`](../experiments/eval/results/g1_er/g1_er_results.json). Policy: `er-policy-v2`.

> **Scope warning.** The 168 gold pairs were drawn from the synthetic Phase 4 sample (queue manifest snapshot `synthetic-sample`). They overlap the real-data run in 0 of 168 pairs. The v2 probe scanned the 413,699 decision rows for every gold identifier as a pair endpoint and found mention IDs 0 of 31, work IDs 0 of 14 and pairs 0 of 168 ([`gold-overlap-probe-v2.json`](../experiments/eval/raw/g1_er/real-n10000/gold-overlap-probe-v2.json); the v1 probe matched only the `mnt:v1:` shape, so its "0 of 45" is not used). **The figures below are a policy-logic check on synthetic fixtures, not real-data accuracy.** FP = 0 and TN is 2 (RESEARCHER, all partitions), so precision is untested on negatives. The hold-out has zero REJECTED outcomes, so FN = TN = 0 there is structural (agent report, RISKS). The gold set has 168 pairs against a target of 200, and the benchmark has 28 questions against a target of 30, of which the Bedrock spike used 15.

### 2.1 Measured

Gold set v1: 168 pairs (MATCH 125, NON_MATCH 41, AMBIGUOUS 2; RESEARCHER 130, WORK 38; one labeler) ([`GOLD-SET-V1.json`](../experiments/eval/raw/g1_er/GOLD-SET-V1.json), agent report (a)). 133 candidate pairs were decided and 35 probe pairs were not decided; all 35 are NON_MATCH, so blocking misses are 0 (agent report (a)). Probe pairs are excluded from P/R/F1.

Candidate pairs by partition and kind (source: `g1_er_tables.md`, "Candidate pairs"). The calibration partition is in-sample.

| Slice | Labeled | Ambiguous | TP | FP | TN | FN | Unres. MATCH | Unres. NON_MATCH | Precision | Recall | F1 | Coverage |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| calibration / RESEARCHER | 52 | 1 | 22 | 0 | 2 | 0 | 26 | 2 | 1.0000 | 0.4583 | 0.6286 | 0.4615 |
| calibration / WORK | 5 | 0 | 5 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| hold-out / RESEARCHER | 66 | 1 | 32 | 0 | 0 | 0 | 32 | 2 | 1.0000 | 0.5000 | 0.6667 | 0.4848 |
| hold-out / WORK | 8 | 0 | 8 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| all / RESEARCHER | 118 | 2 | 54 | 0 | 2 | 0 | 58 | 4 | 1.0000 | 0.4821 | 0.6506 | 0.4746 |
| all / WORK | 13 | 0 | 13 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |

By match path, RESEARCHER, all partitions (source: `g1_er_tables.md`, "By match path"):

| Path | Labeled | TP | FP | TN | Unres. MATCH | Recall |
|---|---|---|---|---|---|---|
| EXACT_ID | 22 | 21 | 0 | 1 | 0 | 1.0000 |
| DETERMINISTIC_BIBLIOGRAPHIC | 33 | 29 | 0 | 0 | 4 | 0.8788 |
| PROBABILISTIC | 63 | 4 | 0 | 1 | 54 | 0.0690 |

Precision is 1.0000 on every path, with FP = 0 throughout.

Confusion matrix, RESEARCHER (source: `g1_er_tables.md`, "Confusion matrix"):

| Gold | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|
| MATCH | 54 | 0 | 58 | 0 |
| NON_MATCH | 0 | 2 | 4 | 0 |
| AMBIGUOUS | 0 | 0 | 2 | 0 |

False positives: 0. False negatives (MATCH and REJECTED): 0. Matches that were abstentions (UNRESOLVED or CONFLICT): 58 (first 10 listed in the JSON). The Phase 5 hold-out figures (RESEARCHER TP 32, FP 0, TN 0, FN 0, WORK TP 8) are reproduced exactly by this harness (JSON key `crosscheck_vs_recorded_phase5_holdout_report`, match true for both kinds).

Threshold sensitivity, RESEARCHER probabilistic pairs, hold-out partition, reject threshold 0.20 (source: `g1_er_tables.md`, "Threshold sensitivity"; excerpt, full table of 15 thresholds there):

| Accept threshold | Pairs | TP | FP | Precision | Recall |
|---|---|---|---|---|---|
| 0.2500 | 35 | 33 | 2 | 0.9429 | 1.0000 |
| 0.4000 | 35 | 30 | 0 | 1.0000 | 0.9091 |
| 0.5000 | 35 | 28 | 0 | 1.0000 | 0.8485 |
| 0.9000 | 35 | 3 | 0 | 1.0000 | 0.0909 |
| 0.9500 | 35 | 0 | 0 | n/a | 0.0000 |

Plot: [`g1_threshold_sensitivity_PRELIMINARY.png`](../experiments/eval/results/plots/g1_threshold_sensitivity_PRELIMINARY.png) ([SVG](../experiments/eval/results/plots/g1_threshold_sensitivity_PRELIMINARY.svg)).

![G1 threshold sensitivity, PRELIMINARY](../experiments/eval/results/plots/g1_threshold_sensitivity_PRELIMINARY.png)

Real-data run `run:v1:03aa19cf03437758a0da587d01b59ee5` ([`raw/g1_er/real-n10000/summary.json`](../experiments/eval/raw/g1_er/real-n10000/summary.json), [`gold-overlap-probe.json`](../experiments/eval/raw/g1_er/real-n10000/gold-overlap-probe.json)): gold-based P/R/F1 are NOT EVALUATED (0 of 168 pairs decided in the run). Unlabelled aggregates from the run summary: unresolved rate 0.4023 (RESEARCHER) and 0.3743 (ALL), conflict rate 0.0386 (RESEARCHER), 413,699 decisions, `componentViolations` 5,394 (agent report (a); `g1_er_results.json`). These aggregates have no gold behind them.

Leakage check: a read-only text scan of 23 files under `modules/entity-resolution/src/main` for 213 gold identifiers and 6 note-name phrases found 0 hits (`g1_er_tables.md`, "Leakage check"). A text scan cannot show that weights were not tuned by eye (agent report (c) item 4).

Negative results: the ER step failed on EMR (15-INC-03, see group 5), and ER failed at n100000 locally (SF-1, see group 5). No 100k integrated ER run exists.

### 2.2 Interpretation

None for this draft beyond the scope limits above. The final version is due after real-data gold labels exist and the fixed ER produces a 100k integrated run.

**GOLD-SET-V2 (real data), labels NOT YET PERFORMED.** A 220-pair labeling sheet drawn from the real `n10000` ER decisions (run `run:v1:03aa19cf03437758a0da587d01b59ee5`, `er-policy-v2`) now exists at [`experiments/gold-set-v2/`](../experiments/gold-set-v2/): 160 RESEARCHER and 60 WORK pairs over 31 strata, split HOLDOUT 111 and CALIBRATION 109, with a blind sheet (the key is kept apart) and a [labeling guide](../experiments/gold-set-v2/LABELING-GUIDE.md) (agent report, Report 7; [`manifest.yaml`](../experiments/gold-set-v2/manifest.yaml)). The labels are the human's. No V2 label exists, so no V2 score is reported. GOLD-SET-V1 (168 synthetic pairs, above) remains the policy-logic check.

## 3. Group 2: Graph correctness (COMPLETE)

Source: [`g2_graph_tables.md`](../experiments/eval/results/g2_graph/g2_graph_tables.md), [`g2_graph_results.json`](../experiments/eval/results/g2_graph/g2_graph_results.json). Run `run:v1:640666acad851b6bff49e24cb06fa7b7`, REAL-DATA (LOCAL), `n10000`. The 190 MB parquet tree is not in the repository; 389 of 389 files were verified against [`spark-v2-run-file-index.tsv`](../experiments/eval/raw/g2_graph/spark-v2-run-file-index.tsv) before use (agent report, VALIDATION RESULTS).

### 3.1 Definitional points

- `authorship_records.workId` holds **source** work IDs, not canonical work IDs. Of 123,316 authorship rows, 80,670 (0.6542) are not canonical IDs. This is expected, so the integrity check against canonical works is marked INFORMATIONAL. The check that matters is `workId -> source_works.workId`, with 0 violations (`g2_graph_tables.md`, "Referential integrity").
- The demo path (Foster to Morozov to Ghadar) is not a stored path record. The Spark v2 run had `pathQueries` empty (`[]`), so `paths/results` has 0 rows. The path is derived by breadth-first search over the stored coauthor edges. It exists only in window 2015-2023, because the two hops sit in different windows ([`g2_graph_results.json`](../experiments/eval/results/g2_graph/g2_graph_results.json), `demo_path`).

### 3.2 Measured

Row counts: researchers 39,655; works 10,104; coauthor edge rows 175,807; support rows 187,640; authorship 123,316; AUTHORED 50,815 (agent report (a); `g2_graph_results.json`, `table_row_counts`).

Referential integrity, violations out of rows (source: `g2_graph_tables.md`):

| Check | Rows | Violations |
|---|---|---|
| coauthor.researcherA, researcherB -> researchers | 175,807 each | 0 |
| authorship_records.researcherId -> researchers | 123,316 | 0 |
| authorship_records.workId -> source_works.workId | 123,316 | 0 |
| authorship_records.mentionId -> author_mentions | 123,316 | 0 |
| authored.fromId -> researchers; toId -> works | 50,815 | 0 |
| resolves_to -> author_mentions, researchers | 123,316 | 0 |
| coauthor_support.edgeId -> coauthor; workId -> works | 187,640 | 0 |
| source_works.canonicalWorkId -> works | 29,354 | 0 |
| authorship_records.workId -> works.canonicalWorkId (INFORMATIONAL) | 123,316 | 80,670 |

ID-level duplicates and ordering (all 0): coauthor rows violating canonical order, duplicate edge IDs, duplicate (A, B, window) rows, self-loops, duplicate support rows, duplicate AUTHORED rows. Edge duplicate rate 0.0000 (ID-level). These checks compare identifiers only. They cannot see one paper held as several canonical works; see section 3.4 for the measured negative result.

Orphans: researchers without authorship 0; works without AUTHORED 0; mentions without RESOLVES_TO 0; edge rows without support 0. 7,999 researchers (rate 0.2017) are in no coauthor edge; this is descriptive and not counted as a defect.

Edge support: 175,807 of 175,807 edge rows have at least one verified support work (both endpoints authored it and the work year is inside the window). 187,640 of 187,640 support rows are verified. `jointPublicationCount` equals the support-row count on 175,807 of 175,807 rows.

Provenance audit (seed 16, 20 edges sampled over all coauthor edge rows): 20 of 20 traced to source works, mentions and the run ID; 19 of 20 carry a DBLP key. The exception is `cae:v1:72fcd577333a70c7d9e549735d40fcaa` (Daniel Ruiz / Dirk Brommel), with `jointPublicationCount` 3. Its three supporting works are three separate canonical works for one paper, "The Mont-Blanc prototype: an alternative approach for HPC systems" (2016): `dblp:conf/sc/RajovicRMRVGBNS16`, `doi:10.1109/sc.2016.37` and `openalex:W2516529309` (`g2_graph_results.json`, provenance audit; table in `g2_graph_tables.md`, "Provenance audit"). The edge weight is therefore 3 where it should be 1. An earlier draft described this as a work with "only crossref and openalex records"; that description was wrong (review P16-R1, M1). It is analysed in section 3.4.

Identity cases (`g2_graph_results.json`, `identity_cases`): Song Guo (`scr:v2:94ec2f8e...`, anchor `dblp-person:Song Guo 0001`) is `LINKED_WITH_INTERNAL_DISAGREEMENT` with 45 mentions and 499 UNRESOLVED PROBABILISTIC disagreement rows. Yonghui Li has the same status with 42 mentions. The run holds 4,931 researchers with this status and 103,423 disagreement rows in total (agent report (a)).

Demo path (`g2_graph_results.json`, `demo_path`):

| Hop | Window | Supporting work |
|---|---|---|
| Foster - Morozov | 2015-2018 and 2015-2023 | `dblp:conf/icpp/BalaprakashMKKF16` (2016) |
| Morozov - Ghadar | 2015-2023 and 2019-2023 | `dblp:conf/ipps/BertoniKAGHKVZM20` (2020) |
| Foster - Ghadar | none | no direct edge |

Breadth-first search on the stored edges: length 2 in 2015-2023 (Ian T. Foster, Vitali A. Morozov, Yasaman Ghadar); no path in 2015-2018 or 2019-2023.

Known small-graph tests, from the recorded sbt log ([`gate-spark.log`](../experiments/eval/raw/g2_graph/gate-spark.log), 2026-11-22, not re-run): `sparkAnalytics/test` 142 tests in 19 suites, 0 failed. By category: components 2, community (label propagation) 3, bridge / participation 2, k-core 4, paths 3 (`g2_graph_tables.md`). `KnownGraphSpec` has 14 tests. No test is named purely "degree"; weighted degree appears in `KnownGraphSpec` and `SemanticCapSpec`, and the P, C, T, A, M, W researcher metrics are in `PipelineSpec` (agent report, TEST RESULTS).

### 3.3 Interpretation

On this run, the ID-level structural invariants checked above hold with zero violations, and every sampled edge traces to source works. These checks test internal consistency of the curated output. They do not test that the underlying entity resolution is correct (see group 1 scope), and they do not detect cross-source work duplicates: in this run 5 DOI clusters of works are not merged, and 1,182 of 175,807 edge rows carry a weight inflated by 2 (section 3.4). Group 2 therefore does not show that edge weights are correct. The 499 unresolved internal-disagreement rows for Song Guo show that merged identities can hide unresolved pairs; the output records this as a status and does not hide it.

### 3.4 Cross-source work duplicates (measured negative result; diagnosed, NOT fixed)

Source: [`agent-runs/phase-16/m1-diagnosis.md`](agent-runs/phase-16/m1-diagnosis.md). **Provenance of these figures:** they come from read-only diagnosis scripts run in the session scratchpad (spark-engineer `c.py` and the entity-resolution and Hadoop reads). They are **not yet frozen in `experiments/eval/raw/`, and the group 2 harness does not yet compute them**. They are reported here as the diagnosis recorded them and are not reproducible with `run_all.sh`.

- **Finding.** On run `run:v1:640666acad851b6bff49e24cb06fa7b7` (10,104 canonical works), 5 clusters of works share a DOI and are not merged: 20 works in total, 15 excess, each cluster of size 4 (crossref, DBLP and two OpenAlex records). The DOIs include `10.1109/sc.2016.37` (the Mont-Blanc paper, 2016).
- **Edge-weight inflation on COAUTHORED_WITH.** 1,182 of 175,807 edge rows (0.672%) are inflated, each from weight 1 to 3 (+2). There are 2,364 excess support rows of 187,640 (1.260%). No edge would vanish if the duplicates were collapsed.

| Window | Inflated edge rows | Excess support rows | Share of joint total | Max inflation |
|---|---|---|---|---|
| 2015-2018 | 561 (1.909%) | 1,122 | 3.430% of 32,710 | +2 |
| 2015-2023 | 591 (0.676%) | 1,182 | 1.260% of 93,820 | +2 |
| 2019-2023 | 30 (0.051%) | 60 | 0.098% of 61,110 | +2 |
| All rows | 1,182 of 175,807 (0.672%) | 2,364 of 187,640 (1.260%) | | +2 |

- **Heuristic count, unreviewed.** A normalized title plus year heuristic finds 43 clusters and 136 works (1,988 inflated rows, 4,364 excess support rows, maximum +9 on the ALL rows). It may include generic-title false positives and is not evidence of identity.
- **Root cause, as diagnosed.** The fault is in the entity-resolution match policy `er-policy-v2`, not in Hadoop or Spark. `ExactIdentifiers.scala:24` treats the OpenAlex work key as an authoritative identifier. OpenAlex holds two records for the paper, so that pair is a native CONFLICT, and the component-consistency post-pass (`Resolver.scala:777-838`) downgrades the other DOI-agreeing exact-ID accepts in the group to CONFLICT. Spark merges works only on ACCEPTED work links (`Identity.scala:251-275`), so the works stay separate, which follows the rule that conflicts are not silently merged. Hadoop emitted all candidate pairs (0 pairs lacking a candidate run-wide), and Spark found no ACCEPTED pair across canonical works.
- **Fix exists in code, not yet applied to real data (PRELIMINARY).** `er-policy-v3` now exists in `modules/entity-resolution`: policy resource `src/main/resources/scholarchain/entity-resolution/policy/er-policy-v3.json`, rule switch `rules.duplicateSourceRecord` (`MatchPolicy.scala:111`), reason `duplicate-source-record`, selector `--policy er-policy-v3`. `er-policy-v2` is unchanged and still selectable (`PolicyV3Spec` test "v3 differs from v2 only in policyVersion and the duplicateSourceRecord switch"). Record keys (DBLP key, OpenAlex work, S2 paper) of two source records do not conflict when the DOI agrees (an arXiv-only agreement never qualifies) and title, year and authors corroborate (`Resolver.scala:340-352`). The component-consistency pass applies the same exemption only when the members share a DOI and are connected by decided `duplicate-source-record` ACCEPTED pairs or a shared record key (`Resolver.scala:776-814`; `modules/entity-resolution/README.md`, "Policy notes").
- **Not run on real data.** No v3 ER run and no v3 graph exist. The n10000 and n100000 v3 runs are prepared in `experiments/A/local-v3/run-er-v3-spark.sh` and have not been run. The edge-weight inflation figures above are v2 results and have not been re-measured under v3.
- **Replay of the 5 real M1 DOI groups under v3 (unit test, not a pipeline run).** `PolicyV3Spec` test 4 over the fixture `modules/entity-resolution/src/test/resources/m1-dup-source/works.jsonl` (20 works, 30 pairs) gives v2: 30 CONFLICT; v3: **18 ACCEPTED / 12 CONFLICT**, not the 30/0 the diagnosis expected. Three of the 5 groups merge (6 pairs each). The other two stay CONFLICT: the Mont-Blanc group `10.1109/sc.2016.37` and `10.1145/3436487`. Per the test comment, in one the OpenAlex repository copy fails author overlap (0.943 < `workAuthorsOverlapMin` 1.0), and in the other the years differ by 1.
- **Human decision (Phase 16 change set 2, decision 2).** The 18/12 result is accepted as er-policy-v3's result. There is no v4, and thresholds are not tuned on these groups, because post-hoc tuning on evaluation cases is leakage (`PolicyV3Spec.scala:154-162`; README "Policy notes"). Expectation, not a measurement: under v3, excess support on the M1 groups should fall but not reach 0, because 2 of the 5 groups remain unmerged.
- **Not diagnosed.** The fourth work in the Mont-Blanc cluster supports a different set of 561 edge rows per window on different researcher IDs. The likely cause (author mentions resolved to separate researchers) has not been checked.

Interpretation: group 2's ID-level checks remain valid, but they do not cover this defect. The edge weights in this run are inflated for the rows above.

## 4. Group 3: Retrieval (PRELIMINARY)

Source: [`g3_retrieval_tables.md`](../experiments/eval/results/g3_retrieval/g3_retrieval_tables.md), [`g3_retrieval_results.json`](../experiments/eval/results/g3_retrieval/g3_retrieval_results.json).

### 4.1 Measured

Real-data graph-only, vector-only and fused retrieval: **NOT EVALUATED**. Only 19 fixture vectors exist, and the 10,000-vector target is not met (agent report (a); `g3_retrieval_tables.md`). The evaluation harness exists and awaits a frozen run with independently reviewed relevance labels.

Existing FIXTURE evidence, as recorded (Phase 9 T2, 2026-10-31, against the 40-question benchmark of that time). These scores were **not re-run** and predate the current benchmark size:

| Item | Recorded value |
|---|---|
| Planning | 40/40 |
| Resolution (3 refused plans excluded) | 37/37 |
| Deterministic graph retrieval | 40/40 |
| Semantic retrieval (scored separately) | 40/40 |
| Verification (21 questions with scripted claims) | 21/21 |
| Abstention / answer kind | 40/40 |
| Audit read back | 40/40 |

Benchmark size now: part 1 has 28 questions; part 2 has 48 entries (33 with graph descriptors, 9 with semantic descriptors). The recorded Phase 9 gate figure of 43 differs from the 48 entries, and the reason is UNKNOWN ([`limitations.md`](limitations.md) section 18).

### 4.2 Interpretation

None for this draft beyond the scope limits: fixture scores only, not re-run, no real-data retrieval.

## 5. Group 4: Answer quality (PRELIMINARY)

Source: [`g4_answers_tables.md`](../experiments/eval/results/g4_answers/g4_answers_tables.md), [`g4_answers_results.json`](../experiments/eval/results/g4_answers/g4_answers_results.json). Raw: [`spike-nova-v5-fix.json`](../experiments/eval/raw/g4_answers/spike-nova-v5-fix.json) (Nova 2 Lite, FIXTURE, 2026-11-18). Totals recomputed from per-call and per-claim rows equal the file's own totals (agent report, VALIDATION RESULTS).

### 5.1 Measured

| Measure | Value |
|---|---|
| PLAN schema valid | 15/15 |
| SYNTHESIZE schema valid | 10/10 |
| Calls / retries | 25 / 0 |
| Cost (USD) | 0.05834422 |
| Latency p50 / p95 (ms) | 1047 / 3012 |
| Claims VERIFIED / total | 26/29 (0.8966) |
| Claims UNSUPPORTED | 2 (code SEMANTIC_ONLY_SUPPORT, question S01) |
| Claims PARTIALLY_SUPPORTED | 1 (code CONTEXT_IS_DESCRIPTIVE, question S01) |
| Questions answered / abstained | 11 / 4 |
| Abstentions by reason | NO_EVIDENCE 2 (R01, B01); CLARIFICATION_NEEDED 2 (A01, U01) |
| Agreement with committed fixture expectation | 14/15 (0.9333) |
| Benchmark questions | 28 (target 30 not met); the spike used 15 |
| Identifier accuracy, numeric accuracy | NOT EVALUATED (not recorded as separate rates) |
| Human ratings | NOT PERFORMED |

The one disagreement is **IF01**: the spike ANSWERED it, while the committed fixture expectation (benchmark part 2 v2) is ABSTAINED / OPERATION_NOT_SUPPORTED (`g4_answers_tables.md`, "Per-question state"). It is recorded here as a measured disagreement and is not interpreted.

The 2 UNSUPPORTED claims and 1 PARTIALLY_SUPPORTED claim are kept as negative results. All three are on question S01.

The human rating rubric is a template only: [`human-rating-rubric.md`](../experiments/eval/rubric/human-rating-rubric.md). No `ratings/` directory exists.

### 5.2 Interpretation

None for this draft beyond the scope limits: a fixture-class spike on 15 of 28 questions, no human ratings, no real-data answers. The 13 benchmark questions outside the spike were not run.

## 6. Group 5: Performance and elasticity (COMPLETE)

Source: [`g5_perf_tables.md`](../experiments/eval/results/g5_perf/g5_perf_tables.md), [`g5_perf_results.json`](../experiments/eval/results/g5_perf/g5_perf_results.json). Input files and hashes: `POINTERS.tsv`, group g5 rows P005 to P031.

### 6.1 Measured

**EMR (REAL-DATA (EMR), cluster H, Hadoop step only).**

| Measure | Value |
|---|---|
| ContainerPending first above 0 / peak | 23:34 (6.0) / 208.0 at 23:36 |
| CoreNodesRequested 4 at | 23:37 |
| CoreNodesRunning 3 at / 4 at | 23:40 / 23:41 |
| Request-to-running lag | 240 s |
| Scale-out | MEASURED (running 2 -> 3 -> 4; requested 2 -> 4 -> 2, labelled "Requested 2 -> 4 -> 2" in the table). Driver attribution to ContainerPending is an interpretation. |
| Scale-in | **NOT MEASURED**: CoreNodesRunning never decreased in the exported window; only Requested fell, at 23:50 |
| Hadoop step | 928.2 s, COMPLETED |
| ER step | FAILED after 8.2 s (15-INC-03) |
| Execution seconds (stamps) / polling | 1,661.581 / 1,679 (the 1,679 is parsed from `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/timeline.txt:10`) |
| Cluster provisioning; NormalizedInstanceHours | 259.2 s; 40 (agent report (a)) |
| Elasticity gate | **PARTIALLY MET**: one scale-out measured, no scale-in of running nodes |

ER, Spark and the loaders never ran on EMR. The ER launcher fix is recorded as fixed but not re-validated on EMR ([`limitations.md`](limitations.md) section 14; incident [`15-INC-03`](incidents/15-INC-03.md)).

Plot: ![EMR capacity](../experiments/eval/results/plots/g5_emr_capacity.png) ([SVG](../experiments/eval/results/plots/g5_emr_capacity.svg)).

**Local Hadoop, 10k vs 100k (REAL-DATA (LOCAL)).** Hadoop CLI elapsed 132,682 ms vs 1,777,025 ms (ratio 13.39 for 10 times the input). Excerpt of counters (source: `g5_perf_tables.md`, "Local 10k vs 100k"):

| Stage | Counter | n10000 | n100000 | Ratio |
|---|---|---|---|---|
| dblp-extract | INPUT_RECORDS | 10,000 | 100,000 | 10.00 |
| blocking | OVERSIZE_BLOCKS | 30 | 3,279 | 109.30 |
| match-candidates | MATCH_CANDIDATES_WRITTEN | 413,699 | 5,995,333 | 14.49 |
| team-pairs | PAIRS_WRITTEN | 262,699 | 2,574,388 | 9.80 |
| team-pairs | OVERSIZE_AUTHOR_TEAMS | 0 | 13 | n/a |

ER at n100000 **FAILED** in 50 s: `java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823` (SF-1; [`er-run.log` pointer P027](../experiments/eval/raw/POINTERS.tsv)). Spark at n100000 was SKIPPED because ER failed. The n10000 per-stage Hadoop times are not recorded in committed evidence.

Plot: ![Local scaling ratio](../experiments/eval/results/plots/g5_local_scaling_ratio.png) ([SVG](../experiments/eval/results/plots/g5_local_scaling_ratio.svg)).

Rehearsal Spark wall times, local: v1 479 s, template re-run 380 s, v2 527 s. ER wall time is not recorded.

**Query load: NOT EVALUATED.** No load test was run. No concurrent-client latency, throughput or API scaling numbers exist. `exp-s2-scaling` is a flat no-load observation (api 1/1, embedding-worker 0/0, embedder 0/0 desired/running; 467 designed samples, 72 captured; parsed from `experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md:13-14` and `:26-28`) and is not an elasticity result.

**Cost, as recorded.** The raw session timeline holds this human note, quoted verbatim (`g5_perf_tables.md`, "Cost (as recorded)"; raw pointer P011):

> 2026-11-23T21:27:37Z cost check: Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0

The session cap 2.00 is parsed from `timeline.txt:14` ("(cap ...)"), and the gross 28.2 and ceiling 30.06 from the same note (`g5_perf_results.json`, `cost`). The approved bound for the final run was USD 1.20 (agent report (a)). The recorded gross of about 28.2 comes from daily Cost Explorer (Usage equals Credit daily through 2026-11-23). No billing export is available, so the figures are a human note and a Cost Explorer reading, not a billing export (human decision 4, [`prompt.md`](agent-runs/phase-16/prompt.md)).

**A-3 versus the recorded figures (addressed by a human decision, not yet in force).** [`docs/agents.md`](agents.md) amendment A-3 gives a project total of USD 25 and a hard stop of USD 22 gross. The recorded gross of about 28.2 is above both. The human decided (human decision 4) that the A-3 ceiling and session cap are superseded by D-27, the instructor exception: ceiling USD 30.06 (baseline 27.06 plus USD 3, `docs/agent-runs/phase-15/decisions.md:679`) and session cap USD 2.00. This is written as proposed amendment A-4 in `docs/agents.md`, which is **pending human ratification and a session restart. A-4 is not ratified**, and until it is, A-3 stays the authority in that file. See also [`limitations.md`](limitations.md) section 11.

### 6.2 Interpretation

The measured facts show that, on EMR, scale-out was observed once and scale-in was not. Local Hadoop work grew by 13.39 times for a 10 times larger input, and some counters grew faster than the input (oversize blocks 109.30, match candidates 14.49). These are observations of two runs, not a fitted scaling law. The failure at n100000 is in ER, not in Hadoop.

## 7. Group 6: Agentic factory (COMPLETE, regex)

Source: [`g6_factory_tables.md`](../experiments/eval/results/g6_factory/g6_factory_tables.md), [`g6_factory_results.json`](../experiments/eval/results/g6_factory/g6_factory_results.json). Input: [`raw/g6_factory/agent-runs/`](../experiments/eval/raw/g6_factory/agent-runs/). The limits in section 1.3 apply to every number here.

### 7.1 Measured

Totals over phases 1 to 15 (`g6_factory_tables.md`, TOTAL row):

| Measure | Value |
|---|---|
| Reviewer report files | 73 |
| APPROVE / REQUEST_CHANGES / unparsed | 45 / 24 / 4 |
| Findings stated in verdict sections: critical / major / security | 0 / 46 / 0 |
| Findings stated in verdict sections: minor / nit | 211 / 168 |
| Repair files | 85 |
| Files with STATUS BLOCKED-ON | 142 (150 lines) |
| BLOCKED-ON naming another agent (cross-owner) | 11 (phases 4, 7 and 15). This counts a BLOCKED-ON that names a different agent. It is not a count of ownership violations caught. |
| Hook blocks pasted in a report | 1 (phase-01, rule `terraform-apply-destroy`) |
| Manual-action-required entries | 18 |
| "Manual changes" items in final human-gate files | 33 (upper bound) |

Candidate line counts (not adjudicated): ownership-violation wording 9; manual-intervention wording 106; human-rewrote wording 0; claim-caught wording 59. The explicit seed for an inaccurate agent claim is D-42 (`docs/agent-runs/phase-15/decisions.md:797` and `:799`): the D-41 agent's BLOCKED-ON evidence about the test marker was false as of 2026-11-24.

The table lists 28 ambiguous items ("Ambiguous items: 28 (listed in JSON)"): 4 review-verdict items, 9 review-severity items and 15 "manual changes" items. Their counts are withheld, not guessed (section 1.3). Changes from the v1 draft after the parser repair (agent report, Report 8): REQUEST_CHANGES 25 to 24, unparsed 3 to 4, major 49 to 46, minor 207 to 211, nit 186 to 168, ambiguous 27 to 28. The v1 figures were affected by finding IDs read as counts (review P16-R1, M2). The Report 1 text figure of "15 ambiguous" was inaccurate: 15 is only the manual-changes subtotal (section 11).

Plot: ![Reviewer verdicts by phase](../experiments/eval/results/plots/g6_reviewer_verdicts.png) ([SVG](../experiments/eval/results/plots/g6_reviewer_verdicts.svg)).

### 7.2 Interpretation

Reviewers requested changes on 24 of the 73 report files (4 more are unparsed), and no reviewer verdict section states a critical or security finding. Because every count is a regex candidate over report text, these numbers describe the archived reports and are not a defect rate for the code.

## 8. Group 7: Reproducibility (COMPLETE)

Source: [`g7_repro_tables.md`](../experiments/eval/results/g7_repro/g7_repro_tables.md), [`g7_repro_results.json`](../experiments/eval/results/g7_repro/g7_repro_results.json).

### 8.1 Measured

- Full `sbt check`, 2026-11-23 20:44 CST: 3279 tests, 0 failed. This is the human's record (found in `docs/agent-runs/phase-15/decisions.md:799` and `human-gate-close-draft.md:33`) and was not re-run for this evaluation. The marker records time and digest, not counts (completed-utc 2026-11-24T02:44:05Z, 692 source files).
- Phase 14 deployment: 10 plan-checksum rows in [`phase-14-smoke-deploy-dev-e33dcc9d7520.md`](../reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md) (9 full 64-hex values, 1 truncated in the source report). **Applies 1 to 4 exited 1** (failed, kept). Later applies exited 0.
- **The final verify record has status FAIL**: `cloudwatch-alarms: neptune-capacity ALARM` ([`dev-e33dcc9d7520-20261111T232957Z.md`](../reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md)). It is kept as recorded.
- Final run: the manifest SHA256 equals the approved SHA256; the teardown plan SHA256 equals the apply record (destroy 158, terraform exit 0); the pipeline template SHA256 equals the run record (`g7_repro_tables.md`).
- Bounded-pipeline replay (REAL-DATA (LOCAL) rehearsal, no AWS): 6 stages parsed, 3 defects found before AWS spend. The EMR run reproduced the same Hadoop counters as the local run; this is an observation, not an independent check. ER, Spark and loaders did not run on EMR (15-INC-03).

Phase 14 apply plan checksums (source: `g7_repro_tables.md`; add/change/destroy/replace as printed):

| Plan dir | Add/change/destroy/replace | Apply exit |
|---|---|---|
| 62f354700591-20261109T232719Z (apply 1) | 226/0/0/0 | 1 |
| 419c05d9b119-20261110T005451Z (apply 2) | 32/1/3/3 | 1 |
| d803e879ef10-20261110T030526Z (apply 3) | 15/1/7/6 | 1 |
| 8107c7dffe49-20261110T054242Z (apply 4) | 10/3/7/6 | 1 |
| 4985a1feb89d-20261110T064621Z (gate failed) | 7/3/7/6 | not applied |
| 62623449db02-20261110T073114Z (apply 5) | 6/3/6/5 | 0 |
| 5e7f433d5682-20261111T041301Z | 5/3/5/5 | 0 |
| 5e7f433d5682-20261111T043302Z (S7) | 0/1/0/0 | 0 |
| e33dcc9d7520-20261111T220835Z (full redeploy) | 136/0/5/5, 10 IAM | 0 |
| e33dcc9d7520-20261111T230438Z (S7, final) | 0/1/0/0 | 0 |

The full SHA256 values are in `g7_repro_tables.md`; the apply 5 value is only partly reproduced there because it was mangled by redaction when read.

### 8.2 Interpretation

The recorded deployment history shows that the first four applies failed and the final verify did not pass. A reader reproducing the system should expect to repeat the deploy and verify steps and should not assume a green final verify.

## 9. Uncertainty and threats to validity

- **Group 1 population mismatch.** The gold set was drawn from the synthetic Phase 4 sample, and none of its pairs appear in the real-data run. No real-data ER accuracy was measured.
- **Group 1 negatives.** FP = 0 everywhere and TN is 2 in RESEARCHER (all partitions), so precision is untested on negatives. Negatives are scarce in the gold set (41 NON_MATCH of 168).
- **Group 1 gold set size and labeler.** 168 pairs against a former target of 200, one labeler (agent report (a)), so no inter-rater agreement can be computed. The plan to grow the gold set to 200 is superseded by GOLD-SET-V2 (220 real-data pairs, labels not yet performed, section 2.2).
- **Group 1 in-sample partition.** Calibration partition numbers are in-sample and are labelled so.
- **Group 1 leakage.** The scan is textual. It cannot exclude tuning by eye.
- **Group 2 scope.** Checks are ID-level internal consistency of the output of one run on `n10000`. They do not prove ER correctness and do not detect cross-source work duplicates, which exist in this run (section 3.4; the figures there are from diagnosis scripts not yet frozen in the harness). The audit sample is 20 edges (seed 16), and 1 of the 20 (5%) has an inflated weight. The parquet tree is local only (hash-verified, not in the repository).
- **Group 3 and 4 scale.** Fixture evidence, a spike on 15 of 28 questions, one model, one run, no human rating.
- **Group 5 comparability.** Local and EMR results are different evidence classes and are not compared. The EMR run covers the Hadoop step only. Cost is a human note and a daily Cost Explorer reading, not a billing export.
- **Group 6 method.** Regex candidates, not adjudicated incidents. The parser withholds ambiguous counts, so totals are lower bounds for those files (section 1.3).
- **Group 7 method.** Test counts for the full `sbt check` are the human's record, not re-run.
- **Single-run evidence.** Most results come from one run each; no variance is available.

## 10. Missing data / NOT EVALUATED

Each item is from the agent report (c), with its reason.

| # | Item | Reason |
|---|---|---|
| 1 | G1: P/R/F1, confusion and coverage of gold against the real `n10000` ER run | 0 of 168 gold pairs are in that run (gold was drawn from the synthetic sample) |
| 2 | G1: any gold-based score for a 100k integrated run | ER failed at n100000 (SF-1) |
| 3 | G1: threshold sensitivity table on real-data decisions | No gold overlap |
| 4 | G1: proof that weights were not tuned on the labels | Text scan only |
| 5 | G3: graph-only, vector-only and fused retrieval on real data | No real-data vectors; no relevance labels; Experiment E deferred (D-40) |
| 6 | G3: re-run of benchmark part 2 retrieval scores | Only the recorded Phase 9 figures exist |
| 7 | G4: identifier accuracy and numeric accuracy as separate rates | Not recorded in the spike |
| 8 | G4: human ratings | NOT PERFORMED |
| 9 | G4: real-data answers, and the 13 benchmark questions outside the spike | The spike is a fixture covering 15 questions |
| 10 | G5: scale-in | Not measured; running nodes never decreased in the exported window |
| 11 | G5: query-load numbers | No load test was run |
| 12 | G5: ER, Spark and loaders on EMR | Never ran (15-INC-03) |
| 13 | G5: Spark and ER at n100000 | ER failed, Spark skipped |
| 14 | G5: n10000 per-stage Hadoop and ER wall times | Not recorded |
| 15 | G5: billing-export cost | Only a human note exists |
| 16 | G6: manual interventions for phases 9 to 15 | Gate files have no "Manual changes" heading |
| 17 | G6: severity counts for reviews that do not state them | Listed in the JSON (phases 5 and 6 among them) |
| 18 | G7: Terraform apply plan checksum of the final-run stack, and the Phase 14 apply records themselves | The `.ops` archive was not re-read |
| 19 | G7: per-suite counts of the full `sbt check`; any re-run of sbt | Not recorded in the marker; not re-run |
| 20 | G6: adjudicated counts | Candidates are regex matches only. "Human-rewrote 0" sits beside the two disclosed Phase 1 manual edits, so zero is a count of wording, not of events |
| 21 | G6: repair iterations for phases 14 and 15 | None found under the `repair-NN` naming, although agent reports show repairs |
| 22 | G6: hook blocks never pasted into reports | Invisible to the exact-message count |
| 23 | G6: phase 1 reviewer verdicts | 0 review files under the naming convention |
| 24 | G1: inter-rater agreement | One labeler |
| 25 | G2: cross-source work duplicates in the frozen harness | The figures in section 3.4 come from diagnosis scripts outside `experiments/eval/raw`; the group 2 harness does not compute them |
| 26 | G2: a stored demo-path record | `pathQueries` was `[]`, so `paths/results` has 0 rows |
| 27 | G1: any score against GOLD-SET-V2 | Labels not yet performed (human) |
| 28 | G2: coverage of DBLP works by DOI blocking | 14 DBLP works with only a `doi.ieeecomputersociety.org` link have no `doi` and no WORK candidate; recorded, not fixed ([`limitations.md`](limitations.md) section 21) |

## 11. Discrepancies noted

1. The Phase 16 prompt assumed ER is scored against gold on the real-data run. The gold queue manifest says snapshot `synthetic-sample`, and overlap is 0. This is now stated in [`limitations.md`](limitations.md) section 18.
2. The gold directory has 17 files (16 x 10 + 8 = 168 lines), not 5 as the work order named. The 168 count is correct.
3. The benchmark of 28 questions is `tests/resources/phase9/benchmark-part1.json`. `experiments/D/questions-d-v1.json` holds 20 proposed, unapproved Experiment D questions and is not the benchmark.
4. The Phase 5 "labeled" count includes AMBIGUOUS pairs (67 for the researcher hold-out), whereas this evaluation reports labeled as MATCH + NON_MATCH (66) with ambiguous shown separately. This is a definitional difference.
5. Cost note versus amendment A-3 (section 6.1). Addressed by human decision 4 as proposed amendment A-4, which is pending ratification and a session restart.
6. Ambiguous items in group 6: the v1 draft cited 27 in the tables and 15 in the agent report text. After the parser repair the tables and the result JSON give 28 (4 verdict, 9 severity, 15 manual-changes). The Report 1 text figure "15" was inaccurate, as it was only the manual-changes subtotal. The result file is cited.
7. Group 2 audit exception: the v1 text described the supporting work of `cae:v1:72fcd577...` as having only crossref and openalex records. That was wrong. It is three canonical works for one paper (section 3.4).
8. The v1 probe "0 of 45 gold mention IDs" matched only the `mnt:v1:` shape; the v2 probe gives mention IDs 0 of 31, work IDs 0 of 14 and pairs 0 of 168 (section 2).

## 12. Reproduce

All commands run from the repository root. The regeneration commands read frozen inputs and write only under `experiments/eval/results/`; the rerun commands for the PRELIMINARY groups write under `experiments/eval/reruns/<name>/`. They make no AWS or model call.

Verify the frozen raw inputs, including the v1.1 addendum:

```
cd experiments/eval/raw && sha256sum -c SHA256SUMS && sha256sum -c SHA256SUMS-ADDENDUM-v1.1
```

Self-test of the metric functions:

```
python -m unittest discover -s experiments/eval/tests -v
```

Regenerate every table and plot (all groups, not the freeze step), then check the outputs against the recorded hashes:

```
bash experiments/eval/scripts/run_all.sh
python experiments/eval/scripts/hash_results.py --check
```

Per group:

```
python experiments/eval/scripts/eval_g1_er.py
python experiments/eval/scripts/eval_g2_graph.py
python experiments/eval/scripts/eval_g3_retrieval.py
python experiments/eval/scripts/eval_g4_answers.py
python experiments/eval/scripts/eval_g5_perf.py
python experiments/eval/scripts/eval_g6_factory.py
python experiments/eval/scripts/eval_g7_repro.py
python experiments/eval/scripts/eval_plots.py
```

Group 2 reads the local-only Spark run directory and verifies it against `raw/g2_graph/spark-v2-run-file-index.tsv`. Group 1 verifies the local-only 861 MB ER decisions file against the SHA256 in `POINTERS.tsv` (P001). Group 3 reads the frozen Phase 15 prompt copy. The addendum lists which pointers were used (section 1.1).

### Rerun commands for the PRELIMINARY groups

Each needs inputs that do not exist yet. New inputs must be frozen into `raw/` first. Rerun output goes to `experiments/eval/reruns/<name>/`, outside `results/`, so it never changes `results/SHA256SUMS`. The commands below are copied from [`manifest.yaml`](../experiments/eval/manifest.yaml) (`rerun` fields); they were not executed, because their inputs do not exist.

- **Group 1** (after real-data gold labels exist, for example GOLD-SET-V2, and the fixed ER produces a 100k integrated run):
  ```
  python experiments/eval/scripts/eval_g1_er.py --gold-dir <200-pair gold dir> --decisions <decisions.jsonl of the run the gold set was drawn from> --strata <strata.jsonl> --policy <er-policy json the decisions were made with> --recorded-eval <Phase 5 eval-report.json for that policy> --real-decisions <100k integrated decisions.jsonl> --real-summary <summary.json> --out experiments/eval/reruns/g1_er
  ```
  The gold dir, decisions file and strata file default to the frozen v1 copies. `--policy` and `--recorded-eval` default to `er-policy-v2` and its frozen hold-out report; with a different policy version the cross-check is reported NOT APPLICABLE, not as a failure. Gold labels are human-owned.
- **Group 3** (after real-data vectors are loaded and relevance labels are independently reviewed; the input format is in the script docstring):
  ```
  python experiments/eval/scripts/eval_g3_retrieval.py --run <frozen retrieval run .json> --out experiments/eval/reruns/g3_retrieval
  ```
- **Group 4** (after a new spike on the 30-question benchmark; human ratings go in `ratings/*.csv` using the rubric):
  ```
  python experiments/eval/scripts/eval_g4_answers.py --spike <new spike json> --benchmark <30-question benchmark json> --part2 <benchmark part 2 json, the fixture oracle for the abstention agreement> --ratings-dir experiments/eval/ratings --out experiments/eval/reruns/g4_answers
  ```

Source: agent report (b); [`manifest.yaml`](../experiments/eval/manifest.yaml), `rerun` fields.
