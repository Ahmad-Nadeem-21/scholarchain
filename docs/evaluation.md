# ScholarChain evaluation (Phase 16)

> **v2 part 2 (2026-11-29/30): Group 3 (retrieval) is COMPLETE for Experiment E (section 4); the current full `sbt check` in group 7 is FROZEN as g7-v3 (5,904 tests run, 0 failed, 1 canceled, 377 suites, 0 aborted, `sbt check` completed 2026-11-29 16:30:56 local, 4073 s; [`g7_v3_tables.md`](../experiments/eval/g7-v3/results/g7_v3_tables.md)).** Group 3 reports `graph-only` only as a ceiling, `rank-fusion` (`rrf-v1`) as the exploratory fused method and `vector-only` against `rank-fusion` as the meaningful comparison. The runtime `fused` mode is NOT EVALUATED. Group 1 is reframed by the human decision of 2026-11-29 (GOLD-SET-V2 was not labelled for lack of time): a synthetic-gold policy-logic check plus real-data label-free statistics, and real-data precision/recall are NOT MEASURED (section 2). Group 2 now holds the v2 and the v3 run (section 3). Group 4 is FINAL as-is and spike-based, with no human ratings (section 5). Groups 5, 6 and 7 are refreshed with the v3 evidence and the Phase 16 v2 records (sections 6 to 8). Earlier versions: v1.1 repaired review P16-R1 ([`review-report.md`](agent-runs/phase-16/review-report.md)); group 2 records a measured negative result (section 3.4) that was diagnosed, and a v3 policy now exists whose effect is measured (sections 2.2 and 3.5).

Author: documentation-engineer. Computation: experiment-engineer (`experiments/eval/`). Full verified report of the computing agent: [`agent-runs/phase-16/agent-report.md`](agent-runs/phase-16/agent-report.md). Human instructions: [`agent-runs/phase-16/prompt.md`](agent-runs/phase-16/prompt.md).

Path convention: unqualified result files (for example `g2_graph_tables.md`, `g3_retrieval_tables.md`) are under `experiments/eval/results/<group>/`. Phase 16 v2 files are named with their full path, and live under `experiments/eval/g1-v2/`, `g2-v3/`, `g4-final/`, `g5-v3/`, `g6-v2/` and `g7-v2/` (each with its own `SHA256SUMS`). Every number in this document is copied from a result table or JSON named next to it, or from a raw file named in [`POINTERS.tsv`](../experiments/eval/raw/POINTERS.tsv). No number was computed by hand in this document.

Status by group:

| Group | Topic | Status |
|---|---|---|
| 1 | Entity resolution | FINAL (reframed). Block A synthetic-gold policy-logic check (`er-policy-v2` only); Block B real-data label-free statistics (v2 and v3, `n10000`); real-data precision/recall NOT MEASURED |
| 2 | Graph correctness | COMPLETE (v2 run and v3 run) |
| 3 | Retrieval | COMPLETE (Experiment E, 293 structural queries, real-data vectors: graph-only ceiling, vector-only, rank-fusion `rrf-v1` exploratory; runtime `fused` NOT EVALUATED; no human labels) |
| 4 | Answer quality | FINAL as-is: spike-based, 28 of 30 target questions, no human ratings |
| 5 | Performance and elasticity | COMPLETE (scale-in not measured, query load not evaluated; n100000 ER fails) |
| 6 | Agentic factory | COMPLETE (regex counts for phases 1 to 15; hand-adjudicated counts for Phase 16) |
| 7 | Reproducibility | COMPLETE; the current full `sbt check` is frozen as g7-v3 (5,904 tests run, 0 failed, 1 canceled, 377 suites, 0 aborted). The human's clean-checkout run of 2026-11-30 had 1 failed test before the test-only fix, a test race (fixed; a fresh clone of `7a3f2a4` then passed `sbt -J-Xmx6g -J-Xss4m -batch clean check`, human, EXIT=0, every module 0 failed, log human-local; [limitations](limitations.md) section 29) |

Source of the status: [`manifest.yaml`](../experiments/eval/manifest.yaml) (`draft-v1.2`, amended 2026-11-29) and the human decisions of 2026-11-29. The manifest's group 1 status now reads "FINAL (reframed, human decision 2026-11-29)" (`manifest.yaml:32-33`). Group 1 follows the human decision and the files under [`experiments/eval/g1-v2/`](../experiments/eval/g1-v2/results/g1_v2_tables.md).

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
5. The metric functions have a self-test of 90 tests (`experiments/eval/tests/`: `test_eval.py`, `test_eval_groups.py`, `test_g1_v2.py`, `test_p16v2_final.py`). `test_eval.py` covers ER precision, recall, F1 and coverage on a hand-computed fixture, the confusion matrix, threshold sweep, undefined rates returning none instead of 0, retrieval recall, precision and MRR, reviewer verdict parsing, and the ratings aggregate. `test_eval_groups.py` covers groups 1, 2, 4, 5, 6 and 7, the gold-overlap probe and the hasher (agent report, Report 8; `manifest.yaml`, `self_test`). `test_g1_v2.py` covers the group 1 v2 script and `test_p16v2_final.py` the group 2 to 7 v2 script. The count was confirmed by running `python -m unittest discover -s experiments/eval/tests` for this document (2026-11-29): "Ran 90 tests ... OK".
6. Scope: this applies to the replays and computations made for this document, not to Experiment E (section 4.0), whose human-run JVM retriever and loader did call AWS (Titan embeddings, S3 Vectors; see section 1.2). For this document: no AWS call, no model call and no sbt test run was made. One `ResolveCli` run on the committed `phase4-sample` fixture was made to regenerate the Phase 5 evaluation input (no model, no AWS). The only sbt command was that run ([`manifest.yaml`](../experiments/eval/manifest.yaml), `approval`; agent report, COMMANDS RUN). The Phase 16 v2 additions (sections 2 to 8) ran Python and `sha256sum` only, and no sbt, java or other JVM command.

### 1.2 Evidence classes

Classes are defined in [`evidence-classes.md`](evidence-classes.md) and are not summed or compared as equal.

| Class | Used in this evaluation for |
|---|---|
| FIXTURE | Group 1 (synthetic sample), group 3 (recorded Phase 9 scores), group 4 (recorded Bedrock spike on fixtures), the unit-test counts in group 2 |
| REAL-DATA LOCAL | Group 2 (Spark v2 run on the real `n10000` subset), group 5 local 10k vs 100k scaling, the real-data ER aggregates in group 1, and Experiment E (group 3 real-data retrieval): a human-run JVM vector loader and retriever that **called AWS** (293 Titan calls in the retrieval run, 586 QueryVectors; loader 9,862 Titan embedding events and 494 PutVectors calls). Sources: [`e_call_counts.json`](../experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/e_call_counts.json), [`ledger-digest.json`](../experiments/E/raw/VECTOR-LOAD-v2/ledger-digest.json) (`per_index` embedded events), [`summary.json`](../experiments/E/raw/VECTOR-LOAD-v2/summary.json) (`putCalls`) |
| REAL-DATA EMR | Group 5 EMR scale-out (Hadoop step only) |
| AWS-FIXTURE | Not used for a result in this evaluation. Phase 14 fixture-on-AWS evidence is in [`evidence-classes.md`](evidence-classes.md) and the runbook |
| PROCESS (outside the four data labels) | Groups 6 and 7 (repository records, not data runs) |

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

## 2. Group 1: Entity resolution (two blocks: synthetic-gold policy check and real-data label-free statistics)

Sources: [`g1_v2_tables.md`](../experiments/eval/g1-v2/results/g1_v2_tables.md), [`g1_v2_results.json`](../experiments/eval/g1-v2/results/g1_v2_results.json) (experiment-engineer, P16-V2-X5). Frozen inputs: [`experiments/eval/g1-v2/raw/`](../experiments/eval/g1-v2/raw/) ([`SHA256SUMS`](../experiments/eval/g1-v2/raw/SHA256SUMS), [`input-pointers.tsv`](../experiments/eval/g1-v2/raw/input-pointers.tsv)); result hashes in [`results/SHA256SUMS`](../experiments/eval/g1-v2/results/SHA256SUMS). `sha256sum -c` over both files reported OK for all five files when this section was written. These files supersede the PRELIMINARY framing of [`g1_er_tables.md`](../experiments/eval/results/g1_er/g1_er_tables.md). The earlier `results/g1_er/*` files stay frozen and unchanged, and the Block A numbers are identical to them (`g1_v2_tables.md`, "Agrees with prior frozen" line: True).

> **Real-data precision/recall: NOT MEASURED — GOLD-SET-V2 (220 real pairs, [`experiments/gold-set-v2/`](../experiments/gold-set-v2/)) was not labelled (human decision, 2026-11-29, time). The sheet remains for future labelling.**
>
> Human decision, verbatim, as archived in `g1_v2_tables.md`: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics as a policy-logic check and real-data label-free ER statistics; real-data precision/recall NOT MEASURED. The sheet remains in the repo for future labelling."
>
> Human order for this finalization (work order P16-V2-D5, 2026-11-29), verbatim: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics (168 pairs) as a policy-logic check, plus label-free real-data ER statistics (outcome distribution, coverage, unresolved/conflict rates) for er-policy-v2 and v3 at n10000, and the v2→v3 M1 result (clusters 5→2, excess support 2,364→2,268; replay 18/12 confirmed by the full run). Real-data precision/recall NOT MEASURED; the blind sheet stays for future labelling."

Block A and Block B answer different questions and must not be combined. Block A has labels but is synthetic. Block B is real data but has no labels.

### 2.1 Block A: SYNTHETIC GOLD (GOLD-SET-V1), a policy-logic check on synthetic data, not real-data accuracy

Policy: `er-policy-v2` only. **`er-policy-v3` is NOT EVALUATED on the synthetic set**: no v3 decisions exist for the GOLD-SET-V1 sample, and no ER run was allowed for this work. v3 is covered on real data only by the label-free Block B (and by the pinned `PolicyV3Spec` replay, 18 accepted / 12 conflict, cited in `g1_v2_tables.md`).

Gold set v1: 168 constructed pairs (MATCH 125, NON_MATCH 41, AMBIGUOUS 2; RESEARCHER 130, WORK 38; one labeler) drawn from the synthetic Phase 4 sample ([`GOLD-SET-V1.json`](../experiments/eval/raw/g1_er/GOLD-SET-V1.json); [`limitations.md`](limitations.md) section 18). 133 candidate pairs were decided and 35 probe pairs were not decided (all NON_MATCH, so blocking misses are 0). Probe pairs are excluded from P/R/F1. Decisions: `experiments/eval/raw/g1_er/synthetic-sample-resolve-v2/decisions.jsonl` (133 rows, `er-policy-v2`), as listed in `g1_v2_tables.md`, "Block A".

Source: `g1_v2_tables.md`, Block A.

| Slice | Labeled | Ambiguous | TP | FP | TN | FN | Unres. MATCH | Unres. NON_MATCH | Conflict | Precision | Recall | F1 | Coverage |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| RESEARCHER | 118 | 2 | 54 | 0 | 2 | 0 | 58 | 4 | 0 | 1.0000 | 0.4821 | 0.6506 | 0.4746 |
| WORK | 13 | 0 | 13 | 0 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| ALL kinds | 131 | 2 | 67 | 0 | 2 | 0 | 58 | 4 | 0 | 1.0000 | 0.5360 | 0.6979 | 0.5267 |

By kind and match path:

| Slice | Labeled | Ambiguous | TP | FP | TN | FN | Unres. MATCH | Unres. NON_MATCH | Precision | Recall | F1 | Coverage |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | 33 | 0 | 29 | 0 | 0 | 0 | 4 | 0 | 1.0000 | 0.8788 | 0.9355 | 0.8788 |
| RESEARCHER/EXACT_ID | 22 | 0 | 21 | 0 | 1 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |
| RESEARCHER/PROBABILISTIC | 63 | 2 | 4 | 0 | 1 | 0 | 54 | 4 | 1.0000 | 0.0690 | 0.1290 | 0.0794 |
| WORK/EXACT_ID | 13 | 0 | 13 | 0 | 0 | 0 | 0 | 0 | 1.0000 | 1.0000 | 1.0000 | 1.0000 |

Confusion matrix, ALL kinds (the RESEARCHER and WORK matrices are in `g1_v2_tables.md`):

| Gold | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT |
|---|---|---|---|---|
| MATCH | 67 | 0 | 58 | 0 |
| NON_MATCH | 0 | 2 | 4 | 0 |
| AMBIGUOUS | 0 | 0 | 2 | 0 |

Measured facts: FP = 0 and FN = 0. 58 gold MATCH pairs and 4 gold NON_MATCH pairs stayed UNRESOLVED (abstentions, not errors). Recall on the PROBABILISTIC path is 0.0690 (4 of 58 MATCH pairs accepted).

Caveats, from `g1_v2_tables.md`: the 168 pairs are a constructed mixture, so these numbers check that the policy logic behaves as designed on constructed cases. They say nothing about accuracy on real DBLP, OpenAlex or Crossref data. TN is 2 (RESEARCHER), so precision is untested on negatives. The calibration versus hold-out split, the 15-threshold sensitivity table (hold-out, RESEARCHER probabilistic pairs) and the leakage check (text scan of 23 files, 0 hits for 213 gold identifiers and 6 phrases; a text scan cannot show that weights were not tuned by eye) remain in the frozen [`g1_er_tables.md`](../experiments/eval/results/g1_er/g1_er_tables.md) and are not repeated here. The plot [`g1_threshold_sensitivity_PRELIMINARY.png`](../experiments/eval/results/plots/g1_threshold_sensitivity_PRELIMINARY.png) is synthetic-data only, and its file name predates the human decision.

### 2.2 Block B: REAL-DATA LABEL-FREE ER statistics (`n10000`, 413,699 candidate pairs, no labels)

**No accuracy claim of any kind is made in this block.** Outcome shares, score bands and reason codes describe what the policy decided. They say nothing about whether the decisions are correct (`g1_v2_tables.md`, last line). Real-data precision/recall: NOT MEASURED (see the note at the top of section 2).

Runs (`g1_v2_tables.md`, Block B; both have 413,699 decision records over the same candidate pairs):

- v2: `er-policy-v2`, `run:v1:03aa19cf03437758a0da587d01b59ee5`.
- v3: `er-policy-v3`, `run:v1:6041600639e130dbc343bbbc9ff1cfba`.
- The decisions files live under `.ops/` and are not committed. Only their sha256 values and summaries are frozen: [`er-summary-v2.json`](../experiments/eval/g1-v2/raw/er-summary-v2.json), [`er-summary-v3.json`](../experiments/eval/g1-v2/raw/er-summary-v3.json), and the sha256 values in `g1_v2_tables.md`.

Outcomes overall and by kind (source: `g1_v2_tables.md`, "Outcomes overall and by kind"):

| Run | Kind | Decisions | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT | Unresolved rate | Conflict rate |
|---|---|---|---|---|---|---|---|---|
| v2 | ALL | 413,699 | 222,044 | 21,914 | 154,841 | 14,900 | 0.3743 | 0.0360 |
| v2 | RESEARCHER | 384,883 | 193,258 | 21,914 | 154,841 | 14,870 | 0.4023 | 0.0386 |
| v2 | WORK | 28,816 | 28,786 | 0 | 0 | 30 | 0.0000 | 0.0010 |
| v3 | ALL | 413,699 | 222,062 | 21,914 | 154,841 | 14,882 | 0.3743 | 0.0360 |
| v3 | RESEARCHER | 384,883 | 193,258 | 21,914 | 154,841 | 14,870 | 0.4023 | 0.0386 |
| v3 | WORK | 28,816 | 28,804 | 0 | 0 | 12 | 0.0000 | 0.0004 |

By kind and match path (same source, "Outcomes by kind and match path"). v2 and v3 are identical for every RESEARCHER path and differ only in WORK/EXACT_ID:

| Run | Kind/path | Decisions | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT | Unresolved rate | Conflict rate |
|---|---|---|---|---|---|---|---|---|
| v2, v3 | RESEARCHER/DETERMINISTIC_BIBLIOGRAPHIC | 86,764 | 81,476 | 3 | 85 | 5,200 | 0.0010 | 0.0599 |
| v2, v3 | RESEARCHER/EXACT_ID | 137,191 | 106,059 | 21,898 | 0 | 9,234 | 0.0000 | 0.0673 |
| v2, v3 | RESEARCHER/PROBABILISTIC | 160,928 | 5,723 | 13 | 154,756 | 436 | 0.9616 | 0.0027 |
| v2 | WORK/EXACT_ID | 28,816 | 28,786 | 0 | 0 | 30 | 0.0000 | 0.0010 |
| v3 | WORK/EXACT_ID | 28,816 | 28,804 | 0 | 0 | 12 | 0.0000 | 0.0004 |

The PROBABILISTIC path leaves 154,756 of 160,928 pairs UNRESOLVED (unresolved rate 0.9616 in the table above). This is a measured property of the policy's abstentions on this run, not a statement about correctness.

Score bands: decisions per score band and kind/path, with the outcome split, are in `g1_v2_tables.md` ("Score bands by kind/path") and in the JSON, and are not repeated here. Reason-code frequencies (top 25 per run) are in the same file.

Component-consistency downgrades (source: "Component-consistency downgrades"):

| Run | Decisions with reason `component-conflict` | Summary `componentViolations` | Summary `componentDowngradedEdges` |
|---|---|---|---|
| v2 | 13,596 | 5,394 | 13,596 |
| v3 | 13,581 | 5,388 | 13,581 |

v2 to v3 on the same 413,699 candidates (source: "v2 to v3"): 18 pairs changed outcome, all WORK/EXACT_ID, CONFLICT to ACCEPTED (ACCEPTED +18, CONFLICT -18, REJECTED and UNRESOLVED unchanged). The other 12 WORK/EXACT_ID conflicts stay CONFLICT in v3 (WORK conflicts 30 in v2, 12 in v3, table above). No pair changed kind/path or score, and no pair is in only one run. v3 also carries the reason code `duplicate-source-record` on 3 decisions (v2: 0).

**Replay 18/12 confirmed by the full run.** The pinned unit-test replay of the five real M1 DOI groups gives 18 ACCEPTED / 12 CONFLICT under v3 (`PolicyV3Spec` test 4, [`PolicyV3Spec.scala:154-194`](../modules/entity-resolution/src/test/scala/scholarchain/er/PolicyV3Spec.scala); [`modules/entity-resolution/README.md`](../modules/entity-resolution/README.md), lines 13-14, "Pinned replay result, no v4"). The full `n10000` v3 run shows the same figures: 18 pairs CONFLICT to ACCEPTED, and 12 WORK/EXACT_ID conflicts remain (`g1_v2_tables.md`, "v2 to v3" and "Outcomes overall and by kind"). This confirms that the full run reproduces the replay's counts. It is not an accuracy result, because no pair has a label. There is no v4, and thresholds were not tuned on these groups (human decision, Phase 16 change set 2, decision 2).

Canonical entities from the Spark outputs, and the M1 duplicate-DOI check (source: "Canonical entities (Spark outputs) and M1 duplicate-DOI"; per-run source paths are in that file):

| Run | Researcher | Work | AuthorMention | Duplicate-DOI clusters | Excess works | Excess support rows, ALL | Excess support rows, 2015-2023 |
|---|---|---|---|---|---|---|---|
| v2 | 39,655 | 10,104 | 123,316 | 5 | 15 | 2,364 | 1,182 |
| v3 | 39,655 | 10,095 | 123,316 | 2 | 6 | 2,268 | 1,134 |

"ALL" sums three overlapping windows and equals 2 x the 2015-2023 count, so ALL double-counts. The 2015-2023 figure is the one without double counting (`g1_v2_tables.md`, citing `experiments/A/local-v3-n10000/results.md`). **The M1 result, v2 to v3:** duplicate-DOI clusters 5 to 2, excess works 15 to 6, excess support rows 2,364 to 2,268 (ALL) and 1,182 to 1,134 (2015-2023). The v3 policy reduced the duplicate-DOI clusters but did not remove them.

Regeneration: `python experiments/eval/scripts/eval_g1_v2.py freeze`, then `python experiments/eval/scripts/eval_g1_v2.py analyze`. These read the uncommitted `.ops/` decisions files and write under `experiments/eval/g1-v2/`, so they were not replayed for this document. Only `python experiments/eval/scripts/eval_g1_v2.py --help` was run (exit 0). The hash check above is the replayed part.

### 2.3 What the evidence does not show

- It does not show real-data precision or recall. GOLD-SET-V2 (220 real-data pairs: 160 RESEARCHER and 60 WORK over 31 strata, [`manifest.yaml`](../experiments/gold-set-v2/manifest.yaml) and [labeling guide](../experiments/gold-set-v2/LABELING-GUIDE.md); the labeling guide says not to open `manifest.yaml` or the key before labelling is finished, `LABELING-GUIDE.md:5`) was not labelled. The labels would be the human's. No V2 label exists, and no V2 score is reported. The sheet remains in the repository for future labelling.
- It does not show that `er-policy-v3` is more accurate than v2. Block B shows only that the two policies differ on 18 WORK pairs (and in the duplicate-DOI counts above), and those pairs have no labels.
- It does not evaluate `er-policy-v3` on any gold set.

## 3. Group 2: Graph correctness (COMPLETE: v2 run and v3 run)

Sections 3.1 to 3.4 describe the v2 run (`er-policy-v2`). Section 3.5 adds the v3 run (`er-policy-v3`) beside it. Source for v2: [`g2_graph_tables.md`](../experiments/eval/results/g2_graph/g2_graph_tables.md), [`g2_graph_results.json`](../experiments/eval/results/g2_graph/g2_graph_results.json). Run `run:v1:640666acad851b6bff49e24cb06fa7b7`, REAL-DATA LOCAL, `n10000`. The 190 MB parquet tree is not in the repository; 389 of 389 files were verified against [`spark-v2-run-file-index.tsv`](../experiments/eval/raw/g2_graph/spark-v2-run-file-index.tsv) before use (agent report, VALIDATION RESULTS).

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

Known small-graph tests, **from the last recorded run (2026-11-22), not rerun** ([`gate-spark.log`](../experiments/eval/raw/g2_graph/gate-spark.log)): `sparkAnalytics/test` 142 tests in 19 suites, 0 failed. By category: components 2, community (label propagation) 3, bridge / participation 2, k-core 4, paths 3 (`g2_graph_tables.md`). `KnownGraphSpec` has 14 tests. No test is named purely "degree"; weighted degree appears in `KnownGraphSpec` and `SemanticCapSpec`, and the P, C, T, A, M, W researcher metrics are in `PipelineSpec` (agent report, TEST RESULTS).

### 3.3 Interpretation

On this run, the ID-level structural invariants checked above hold with zero violations, and every sampled edge traces to source works. These checks test internal consistency of the curated output. They do not test that the underlying entity resolution is correct (see group 1 scope), and they do not detect cross-source work duplicates: in the v2 run 5 DOI clusters of works are not merged, and 1,182 of 175,807 edge rows carry a weight inflated by 2 (section 3.4). The v3 run reduces but does not remove this (section 3.5). Group 2 therefore does not show that edge weights are correct. The 499 unresolved internal-disagreement rows for Song Guo show that merged identities can hide unresolved pairs; the output records this as a status and does not hide it.

### 3.4 Cross-source work duplicates (measured negative result; diagnosed, NOT fixed)

Source: [`agent-runs/phase-16/m1-diagnosis.md`](agent-runs/phase-16/m1-diagnosis.md). **Provenance of these figures:** they come from read-only diagnosis scripts run in the session scratchpad (spark-engineer `c.py` and the entity-resolution and Hadoop reads). They are not in `experiments/eval/raw/`, and the v1.1 group 2 harness does not compute them, so they are not reproducible with `run_all.sh`. The v2 M1 figures are frozen separately under [`experiments/eval/m1/v2-frozen/raw/`](../experiments/eval/m1/v2-frozen/raw/SHA256SUMS) (`g2_m1_results.json`, `g2_m1_tables.md`; see section 10 item 25). The diagnosis text is reported here as recorded.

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
- **Fix exists in code; the figures in sections 3.1 to 3.4 are for the v2 run.** An `er-policy-v3` run on the same `n10000` candidates now exists; its label-free statistics and duplicate-DOI counts (5 clusters to 2) are in section 2.2 ([`g1_v2_tables.md`](../experiments/eval/g1-v2/results/g1_v2_tables.md)), and the group 2 checks were rerun on the v3 graph (section 3.5). `er-policy-v3` exists in `modules/entity-resolution`: policy resource `src/main/resources/scholarchain/entity-resolution/policy/er-policy-v3.json`, rule switch `rules.duplicateSourceRecord` (`MatchPolicy.scala:111`), reason `duplicate-source-record`, selector `--policy er-policy-v3`. `er-policy-v2` is unchanged and still selectable (`PolicyV3Spec` test "v3 differs from v2 only in policyVersion and the duplicateSourceRecord switch"). Record keys (DBLP key, OpenAlex work, S2 paper) of two source records do not conflict when the DOI agrees (an arXiv-only agreement never qualifies) and title, year and authors corroborate (`Resolver.scala:340-352`). The component-consistency pass applies the same exemption only when the members share a DOI and are connected by decided `duplicate-source-record` ACCEPTED pairs or a shared record key (`Resolver.scala:776-814`; `modules/entity-resolution/README.md`, "Policy notes").
- **Run on real data (corrected, review-15 finding 1).** A v3 ER run and a v3 Spark graph exist for `n10000`: ER run `run:v1:6041600639e130dbc343bbbc9ff1cfba`, Spark run `run:v1:e4dbc0e76bf8faffed2a4588476375e5`, all four stages exit 0, `invariantFailures` 0 ([`experiments/A/local-v3-n10000/results.md`](../experiments/A/local-v3-n10000/results.md), "Status (measured)"). The edge-weight inflation figures in this subsection are v2 results; the v3 re-measurement is in section 3.5. A v3 run at `n100000` was attempted and ER failed with `OutOfMemoryError` (section 6.2), so no v3 graph exists at that scale.
- **Replay of the 5 real M1 DOI groups under v3 (unit test, not a pipeline run).** `PolicyV3Spec` test 4 over the fixture `modules/entity-resolution/src/test/resources/m1-dup-source/works.jsonl` (20 works, 30 pairs) gives v2: 30 CONFLICT; v3: **18 ACCEPTED / 12 CONFLICT**, not the 30/0 the diagnosis expected. Three of the 5 groups merge (6 pairs each). The other two stay CONFLICT: the Mont-Blanc group `10.1109/sc.2016.37` and `10.1145/3436487`. Per the test comment, in one the OpenAlex repository copy fails author overlap (0.943 < `workAuthorsOverlapMin` 1.0), and in the other the years differ by 1.
- **Human decision (Phase 16 change set 2, decision 2).** The 18/12 result is accepted as er-policy-v3's result. There is no v4, and thresholds are not tuned on these groups, because post-hoc tuning on evaluation cases is leakage (`PolicyV3Spec.scala:154-162`; README "Policy notes"). Measured on the v3 graph (section 3.5): excess support rows fell from 2,364 to 2,268 (ALL) and from 1,182 to 1,134 (2015-2023), and did not reach 0 (`g2_v2_vs_v3.md`, "M1 ALL" and "M1 2015-2023" rows).
- **Not diagnosed.** The fourth work in the Mont-Blanc cluster supports a different set of 561 edge rows per window on different researcher IDs. The likely cause (author mentions resolved to separate researchers) has not been checked.

Interpretation: group 2's ID-level checks remain valid, but they do not cover this defect. The edge weights in the v2 run are inflated for the rows above.

### 3.5 v3 run beside v2 (REAL-DATA LOCAL, `n10000`)

Source: [`g2_v2_vs_v3.md`](../experiments/eval/g2-v3/results/g2_v2_vs_v3.md) ([`g2_v2_vs_v3.json`](../experiments/eval/g2-v3/results/g2_v2_vs_v3.json)) and [`g2_graph_v3_tables.md`](../experiments/eval/g2-v3/results/g2_graph_v3_tables.md) ([`g2_graph_v3_results.json`](../experiments/eval/g2-v3/results/g2_graph_v3_results.json)); written by experiment-engineer (`eval_p16v2_final.py g2`). The v2 run is `run:v1:640666acad851b6bff49e24cb06fa7b7` (frozen, unchanged). The v3 run is `run:v1:e4dbc0e76bf8faffed2a4588476375e5`. The v3 Parquet tree (778 files) is hash-indexed in `experiments/eval/g2-v3/raw/v3-run-file-index.tsv`. The Parquet tree itself was read from the run directory and is not described as committed in the sources. The result `SHA256SUMS` files under `g2-v3/` verified OK when this section was written.

| Check | v2 | v3 | v3 - v2 |
|---|---|---|---|
| Canonical works | 10,104 | 10,095 | -9 |
| Coauthor edge rows | 175,807 | 175,705 | -102 |
| Support rows | 187,640 | 187,442 | -198 |
| AUTHORED rows | 50,815 | 50,789 | -26 |
| Researchers, authorship, mentions, source works | 39,655; 123,316; 123,316; 29,354 | same | 0 |
| Referential-integrity violations (all checks except the INFORMATIONAL one) | 0 | 0 | 0 |
| INFORMATIONAL `authorship_records.workId -> works.canonicalWorkId` | 80,670 | 80,715 | +45 |
| ID-level duplicates, self-loops, order violations | 0 | 0 | 0 |
| Orphans except researchers in no coauthor edge | 0 | 0 | 0 |
| Researchers in no coauthor edge | 7,999 | 8,018 | +19 |
| Edge support (rows with at least one verified support work) | 175,807 of 175,807 | 175,705 of 175,705 | |
| Provenance audit (seed 16, 20 edges): traced; carry a DBLP key | 20; 19 | 20; 20 | |
| M1 duplicate-DOI clusters; works in clusters; excess works | 5; 20; 15 | 2; 8; 6 | -3; -12; -9 |
| M1 inflated edge rows, ALL; excess support rows, ALL | 1,182; 2,364 | 1,134; 2,268 | -48; -96 |
| M1 inflated edge rows, 2015-2018 | 561 | 561 | 0 |
| M1 inflated edge rows, 2015-2023; excess support rows | 591; 1,182 | 567; 1,134 | -24; -48 |
| M1 inflated edge rows, 2019-2023; excess support rows | 30; 60 | 6; 12 | -24; -48 |
| Identity status counts (six statuses) | LINKED 23,226; LINKED_WITH_INTERNAL_DISAGREEMENT 4,931; CONFLICT_CANDIDATE 6,737; NO_CANDIDATE 4,666; UNRESOLVED_CANDIDATE 93; REJECTED_ONLY 2 | same | 0 |

Demo path Foster to Morozov to Ghadar: length 2 in 2015-2023 in both runs, same path, same in all windows (`g2_v2_vs_v3.md`, last paragraphs).

Measured facts and limits:

- The v3 graph passes every structural check the v2 graph passes. The checks are ID-level and say nothing about ER correctness, as in section 3.3.
- v3 removed 9 canonical works and 102 coauthor edge rows. The v3 M1 check still finds 2 duplicate-DOI clusters (6 excess works), and 1,134 inflated edge rows remain. The 2015-2018 window is unchanged (561 inflated rows). So v3 reduces the cross-source duplicate defect and does not remove it. This matches the replay of 18 ACCEPTED / 12 CONFLICT (section 2.2).
- The 20-edge provenance sample in v3 is a new edge-ID set from the same seeded procedure, and it shares 2 edges with the v2 sample (`g2_v2_vs_v3.md`). The change from 19 to 20 DBLP-keyed edges is a different sample, not evidence that the Mont-Blanc inflation was fixed.
- Known small-graph tests: from the last recorded run (2026-11-22), not rerun: 142 tests, 0 failed, 14 in `KnownGraphSpec`. The v3 run changed no Spark code (`g2_v2_vs_v3.md`, last line).
- Whether v3 edge weights are correct is not shown, since no real-data labels exist (section 2.3).

## 4. Group 3: Retrieval (COMPLETE for Experiment E: graph-only ceiling, vector-only, rank-fusion; runtime `fused` NOT EVALUATED)

### 4.0 Real-data retrieval run (Experiment E, `E-RETRIEVAL-full-20261130T015222Z`)

Evidence class: REAL-DATA LOCAL harness against real-data vectors in S3 Vectors. Derived tables (copied below, never recomputed here): [`experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/`](../experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/) (`e_per_mode_type.csv`, `e_paired.csv`, `e_latency.csv`, `e_notes.json`, `e_call_counts.json`, `e_per_query.csv`, `SHA256SUMS`). Raw run: [`experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/`](../experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/) (`run-meta.json`, `run-end.json` with `exit_code` 0, one `results-<mode>.jsonl` per mode). Harness description: [`experiments/E/HARNESS-E-RETRIEVAL-v1.md`](../experiments/E/HARNESS-E-RETRIEVAL-v1.md).

#### Setup

- **Vectors.** Real-data vector load for graph run `run:v1:e4dbc0e76bf8faffed2a4588476375e5`: 9,862 vectors embedded and put, 0 rejected, 0 retries, stop `completed` ([`VECTOR-LOAD-v2/summary.json`](../experiments/E/raw/VECTOR-LOAD-v2/summary.json)). Per index: `researcher-profile` 3,500, `collaboration-community` 1,500, `paper-abstract` 4,000, `topic-institution-summary` 862, `collaboration-path` **0** (no path summaries exist, so no path index content). Embedding model `amazon.titan-embed-text-v2:0` (version `v2`, dimension 1024) (`e_notes.json`).
- **Queries and labels.** 293 queries of 7 types from `E-RELEVANCE-v1` ([`experiments/E/labels/E-RELEVANCE-v1/`](../experiments/E/labels/E-RELEVANCE-v1/)): `community_of_researcher` 40, `path_endpoints` 30, `researcher_coauthors` 60, `researcher_name` 60, `topic_lookup` 30, `topic_researchers` 40, `venue_researchers` 33. Every label is `structural` (mechanically derived from the graph tables). **There are no human labels** (`human-labels.jsonl` empty, `reviewed_by` null). k=10. Bootstrap 95% confidence intervals (B=1000, seed 20261126; `e_notes.json`).
- **Modes.** `graph-only` (local retrieval over the label-rule graph tables), `vector-only` (query embedding, then QueryVectors on the query's target index), `rank-fusion` (reciprocal rank fusion `rrf-v1`, k=60, listDepth 50, over the graph-only and vector-only lists; evaluation-only and **exploratory**). Definitions: `e_notes.json`, `mode_definitions`.
- **Runtime `fused` mode: NOT EVALUATED.** Human decision: it needs offline adapters for the graph-read, resolver and text ports, and there was no time (`e_notes.json`, `modes_not_evaluated`). `rank-fusion` (`rrf-v1`) is the fused method that was evaluated, and it is not `RetrievalMode.FUSED`.
- **Human order for reading the table.** `graph-only` is stated as a ceiling. The runtime `fused` mode is not evaluated. `rank-fusion` (`rrf-v1`) is the fused method. The meaningful comparison is `vector-only` against `rank-fusion`.

#### Results: all 293 queries (`e_per_mode_type.csv`, type `ALL`)

0 errors, 0 missing and 0 abstained in every mode; `queries_scored` 293 (`e_per_mode_type.csv`, `e_notes.json`). Values are the point estimate with the 95% bootstrap CI in brackets.

| Mode | recall@10 | nDCG@10 | MRR |
|---|---|---|---|
| graph-only (CEILING / ORACLE, not evidence) | 0.9487 [0.9328, 0.9650] | 1.0000 [1.0000, 1.0000] | 1.0000 [1.0000, 1.0000] |
| vector-only | 0.4503 [0.4035, 0.4999] | 0.4908 [0.4351, 0.5450] | 0.5559 [0.5065, 0.6128] |
| rank-fusion `rrf-v1` (exploratory) | 0.8532 [0.8238, 0.8810] | 0.8488 [0.8256, 0.8718] | 0.9199 [0.8963, 0.9431] |

**`graph-only` is a ceiling, not evidence.** The relevance labels (`build_relevance_labels.py`) and the graph-only retriever share the same rules, so its scores are tautological. Its nDCG@10 and MRR of 1.0 show that the retriever reproduces the label rules. They say nothing about retrieval quality (`e_notes.json`, `caveat` (1)). Recall@k is capped below 1 when a query has more than k relevant items (`score_retrieval.py --help`), which is why the ceiling's recall@10 is 0.9487 while its nDCG@10 is 1.0.

**The meaningful comparison: `rank-fusion` minus `vector-only`, paired over the same 293 queries** (`e_paired.csv`, `mean_diff_a_minus_b`, a = rank-fusion, b = vector-only):

| Metric | Difference [95% CI] |
|---|---|
| recall@10 | +0.4029 [0.3625, 0.4457] |
| nDCG@10 | +0.3580 [0.3187, 0.3972] |
| MRR | +0.3640 [0.3170, 0.4120] |

For scale, the paired gap of the ceiling over `rank-fusion` is recall@10 +0.0956 [0.0765, 0.1162], nDCG@10 +0.1512 [0.1277, 0.1758], MRR +0.0801 [0.0590, 0.1035] (`e_paired.csv`, `graph-only` vs `rank-fusion`, `ALL`).

Cut-off recall at 1, 3 and 5 (`e_per_mode_type.csv`, `ALL`):

| Mode | recall@1 | recall@3 | recall@5 |
|---|---|---|---|
| graph-only (ceiling) | 0.4296 [0.3935, 0.4701] | 0.7563 [0.7200, 0.7939] | 0.8589 [0.8304, 0.8877] |
| vector-only | 0.2385 [0.2037, 0.2768] | 0.4129 [0.3622, 0.4606] | 0.4275 [0.3795, 0.4829] |
| rank-fusion `rrf-v1` (exploratory) | 0.3673 [0.3293, 0.4025] | 0.6594 [0.6178, 0.7031] | 0.7460 [0.7085, 0.7833] |

Per query type, recall@10 with 95% CI (`e_per_mode_type.csv`; per-type nDCG@1/3/5/10 and MRR are in the same file and are not repeated here):

| Query type (n) | graph-only (ceiling) | vector-only | rank-fusion `rrf-v1` | rank-fusion minus vector-only (`e_paired.csv`) |
|---|---|---|---|---|
| community_of_researcher (40) | 1.000 [1.000, 1.000] | 0.075 [0.000, 0.175] | 1.000 [1.000, 1.000] | +0.925 [0.825, 1.000] |
| path_endpoints (30) | 1.000 [1.000, 1.000] | 0.597 [0.541, 0.651] | 1.000 [1.000, 1.000] | +0.403 [0.347, 0.459] |
| researcher_coauthors (60) | 0.862 [0.810, 0.913] | 0.046 [0.023, 0.071] | 0.700 [0.623, 0.772] | +0.653 [0.584, 0.724] |
| researcher_name (60) | 1.000 [1.000, 1.000] | 1.000 [1.000, 1.000] | 1.000 [1.000, 1.000] | 0.000 |
| topic_lookup (30) | 1.000 [1.000, 1.000] | 1.000 [1.000, 1.000] | 1.000 [1.000, 1.000] | 0.000 |
| topic_researchers (40) | 0.875 [0.814, 0.932] | 0.357 [0.282, 0.430] | 0.694 [0.621, 0.765] | +0.338 [0.271, 0.405] |
| venue_researchers (33) | 0.947 [0.908, 0.983] | 0.120 [0.069, 0.174] | 0.612 [0.509, 0.711] | +0.492 [0.396, 0.593] |

Lexical overlap, from the labels manifest (`labels/E-RELEVANCE-v1/manifest.json`, `leakage.probe_per_type`: queries where an anchor string occurs in a relevant item's text): `researcher_name` 60 of 60, `topic_lookup` 30 of 30, `topic_researchers` 40 of 40, `path_endpoints` 30 of 30, `researcher_coauthors` 26 of 60, `venue_researchers` 21 of 33, `community_of_researcher` 0 of 40. The manifest calls the full-overlap types ceiling or sanity checks.

Interpretation (not a measured fact, kept separate). (a) `vector-only` scores 1.000 on the two types whose lexical overlap is full and whose scored metrics are 1.000 (`researcher_name`, `topic_lookup`). Only `topic_lookup` is single-target (30 relevant items for 30 queries); `researcher_name` is not (150 relevant items for 60 queries, `labels/E-RELEVANCE-v1/manifest.json`; recall@1 is 0.4167 in `e_per_mode_type.csv`). `vector-only` is low on `community_of_researcher` (0 of 40 overlap), `researcher_coauthors` and `venue_researchers`. (b) `rank-fusion` includes the `graph-only` list, which is the oracle, so its gain over `vector-only` is partly the oracle's contribution and cannot be read as a gain from fusing two independent retrievers. The size of the gain is largest where the vector list is weak. Measured fact ([`e_paired.csv`](../experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/e_paired.csv), `graph-only` minus `rank-fusion`): the mean difference is at or above 0 for every type and every metric (recall@10, ndcg@10, mrr), so `rank-fusion` never beats the oracle. On `community_of_researcher` it equals the oracle on recall@10 (difference 0.000; `vector-only` is 0.925 below the oracle, i.e. 0.075 against 1.000). This design therefore cannot isolate any gain from fusion itself. The meaningful comparison is `vector-only` against `rank-fusion`, not either against the oracle. (c) With structural labels over graph-generated summaries, none of this shows semantic search quality on independent text.

#### Calls (`e_call_counts.json`)

Total 293 embedding calls and 586 QueryVectors calls. `graph-only`: 0 and 0. `vector-only`: 293 embeddings and 293 QueryVectors. `rank-fusion`: 0 embeddings and 293 QueryVectors. All 293 lines of each mode have status `ok`. The 293 embeddings are shared because the three modes ran in one retriever process (`HARNESS-E-RETRIEVAL-v1.md`, call counts).

#### Latency: NOT a like-for-like comparison

Reported per mode from `e_latency.csv` (milliseconds, 293 `ok` queries each):

| Mode | median | p95 |
|---|---|---|
| graph-only | 0.613 | 2.696 |
| vector-only | 1090.149 | 1151.012 |
| rank-fusion | 122.797 | 134.093 |

What each number measures. The runner takes `time.perf_counter()` before and after one `retrieve(query, mode, k)` call into the retriever child process, so each value is the wall time of that call including the bridge round trip ([`run_retrieval.py`](../experiments/E/tools/run_retrieval.py), lines 189-202). The modes ran in the order `graph-only`, `vector-only`, `rank-fusion` (`run-meta.json`, `modes`), in one process. The raw lines show the following:

- `vector-only`: every one of the 293 lines has `embeddingCache` = `miss`, and one embedding call, so its latency **includes the Titan query embedding** plus one QueryVectors call.
- `rank-fusion`: every one of the 293 lines has `embeddingCache` = `hit`, reports embedding latency 0 and 0 embedding calls, so its latency **excludes the embedding** (it reuses the one computed in the `vector-only` pass). It includes one QueryVectors call, the graph-only retrieval and the fusion.
- `graph-only`: local table lookup, no cloud call.
- Hits served: in `results-rank-fusion.jsonl` every one of the 293 lines has `hitsServed` 50 (listDepth 50, `run-meta.json`), against 10 for every line of `results-vector-only.jsonl`. The `rank-fusion` QueryVectors call therefore serves 50 hits and the `vector-only` call 10, which is a further reason the latencies are not like-for-like.

Therefore `rank-fusion` is **not** faster than `vector-only`. The ≈123 ms against ≈1090 ms gap reflects the embedding cache hit, not the fusion method. Run on its own, `rank-fusion` would pay the embedding latency too. The numbers also come from one laptop run with no repeat (single run), and are not a service-latency figure. (Sources: `run_retrieval.py` timing lines; `results-vector-only.jsonl` and `results-rank-fusion.jsonl`, `notes.vector.embeddingCache` and `aws_calls`; `e_call_counts.json`.)

#### Cost (spend ledger is the source)

From [`experiments/E/derived/SPEND-v2/spend-aggregate.json`](../experiments/E/derived/SPEND-v2/spend-aggregate.json) (aggregate of the redacted ledger [`raw/SPEND-LEDGER-v2/phase16-v2-spend.redacted.jsonl`](../experiments/E/raw/SPEND-LEDGER-v2/phase16-v2-spend.redacted.jsonl)); the vector-load summary and ledger digest are in `raw/VECTOR-LOAD-v2/`.

| Item | USD |
|---|---|
| Retrieval, all (full run plus 5-query pilot) | 0.00396624 |
| of which 5-query pilot (`E-RETRIEVAL-pilot-20261130T015034Z`) | 0.00006602 |
| of which full run (QueryVectors 0.0038090 + Titan 0.00009122) | 0.00390022 |
| Vector load | 0.12762739158 |
| Ledger total | 0.13159363158 of the USD 0.50 cap |

The retrieval rows come from `retrieval_by_run_dir_and_kind` in `spend-aggregate.json` (full run: `s3vectors-query` 586 calls USD 0.0038090, `titan-billed` 293 calls USD 0.00009122; pilot: 0.0000650 + 0.00000102 = 0.00006602). The QueryVectors ledger charge is a deliberate upper bound: the service assumes 1 GB processed per call (`QueryProcessedBytesBound`, [`OfflineRetrievalServiceMain.scala`](../modules/services/src/main/scala/scholarchain/services/offline/OfflineRetrievalServiceMain.scala), lines 221-226 and 325-327), while the five indexes are far smaller (the code comment gives about 41 MB for 10,000 vectors). For comparison, the loader's preflight estimate for 586 queries was USD 0.002332 ([`driver-attempt2-completed.out`](../experiments/E/raw/VECTOR-LOAD-v2/driver-attempt2-completed.out), line 16) against USD 0.0038090 in the ledger.

The prices are unverified list prices (`LoadPricing.RecordedUnverified`; `summary.json` has `pricesVerifiedOn` null). No Cost Explorer reading exists for this run. The human reported 0.003967 and 0.127628; these differ from the ledger by about 1e-6 (rounding), and the ledger is the source. The pilot is not a result and is not scored.

#### Threats specific to this run

See section 9 (Group 3 entries).

#### Reproduce the scoring

Section 12 gives the score command. It does not need AWS. The live run itself is human-run AWS and was not replayed.

### 4.1 FIXTURE evidence (not real data): recorded Phase 9 scores

**Everything in this subsection is fixture evidence and is not a real-data result.** The earlier frozen group 3 result counts only 19 fixture vectors, and the 10,000-vector target was not met there (agent report (a); `g3_retrieval_tables.md`). Source: [`g3_retrieval_tables.md`](../experiments/eval/results/g3_retrieval/g3_retrieval_tables.md), [`g3_retrieval_results.json`](../experiments/eval/results/g3_retrieval/g3_retrieval_results.json).

Recorded FIXTURE scores (Phase 9 T2, 2026-10-31, against the 40-question benchmark of that time). These were **not re-run** and predate the current benchmark size:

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

### 4.2 Interpretation of the fixture scores

None beyond the scope limits: fixture scores only, not re-run. The real-data interpretation is in section 4.0.

## 5. Group 4: Answer quality (FINAL as-is, spike-based)

**Label (human decision, "finalize as-is"):** this group is **spike-based**: one recorded Bedrock spike (`spike-nova-v5-fix`, 2026-11-18, evidence class FIXTURE). The benchmark has **28 of the 30 target questions** (target not met). **The spike ran 15 of those 28 questions (11 answered, 4 abstained).** These are different numbers: 28 is the size of the benchmark, 15 is how many of its questions the spike ran. The other 13 benchmark questions were not run. **Human ratings: NOT PERFORMED** (rubric template only). Identifier and numeric accuracy: NOT EVALUATED. The final label is in [`g4_answers_final_label.md`](../experiments/eval/g4-final/results/g4_answers_final_label.md) ([`.json`](../experiments/eval/g4-final/results/g4_answers_final_label.json)); it supersedes only the status word PRELIMINARY of the frozen group 4 result, whose numbers are unchanged and are repeated below.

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
| Questions answered / abstained (of the 15 the spike ran) | 11 / 4 |
| Abstentions by reason | NO_EVIDENCE 2 (R01, B01); CLARIFICATION_NEEDED 2 (A01, U01) |
| Agreement with committed fixture expectation | 14/15 (0.9333) |
| Benchmark questions | 28 (target 30 not met). The spike ran 15 of the 28 (11 answered, 4 abstained; the 13 others were not run) |
| Identifier accuracy, numeric accuracy | NOT EVALUATED (not recorded as separate rates) |
| Human ratings | NOT PERFORMED |

The one disagreement is **IF01**: the spike ANSWERED it, while the committed fixture expectation (benchmark part 2 v2) is ABSTAINED / OPERATION_NOT_SUPPORTED (`g4_answers_tables.md`, "Per-question state"). It is recorded here as a measured disagreement and is not interpreted.

The 2 UNSUPPORTED claims and 1 PARTIALLY_SUPPORTED claim are kept as negative results. All three are on question S01.

The human rating rubric is a template only: [`human-rating-rubric.md`](../experiments/eval/rubric/human-rating-rubric.md). No `ratings/` directory exists.

### 5.2 Interpretation

None beyond the scope limits: a fixture-class spike that ran 15 of the 28 benchmark questions, no human ratings, no real-data answers. The 13 benchmark questions outside the spike were not run. The numbers above equal those in `g4_answers_final_label.md` (plan schema 15 of 15, synthesis 10 of 10, claims 26 VERIFIED / 2 UNSUPPORTED / 1 PARTIALLY_SUPPORTED of 29, 11 answered and 4 abstained, agreement 0.9333, 25 calls, USD 0.05834422, latency p50 1047 ms and p95 3012 ms).

## 6. Group 5: Performance and elasticity (COMPLETE)

Sections 6.1 and 6.3 are from the v1.1 results. Section 6.2 adds the `er-policy-v3` local runs. Source for 6.1: [`g5_perf_tables.md`](../experiments/eval/results/g5_perf/g5_perf_tables.md), [`g5_perf_results.json`](../experiments/eval/results/g5_perf/g5_perf_results.json). Input files and hashes: `POINTERS.tsv`, group g5 rows P005 to P031.

### 6.1 Measured

**EMR (REAL-DATA EMR, cluster H, Hadoop step only).**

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

**Local Hadoop, 10k vs 100k (REAL-DATA LOCAL).** Hadoop CLI elapsed 132,682 ms vs 1,777,025 ms (ratio 13.39 for 10 times the input). Excerpt of counters (source: `g5_perf_tables.md`, "Local 10k vs 100k"):

| Stage | Counter | n10000 | n100000 | Ratio |
|---|---|---|---|---|
| dblp-extract | INPUT_RECORDS | 10,000 | 100,000 | 10.00 |
| blocking | OVERSIZE_BLOCKS | 30 | 3,279 | 109.30 |
| match-candidates | MATCH_CANDIDATES_WRITTEN | 413,699 | 5,995,333 | 14.49 |
| team-pairs | PAIRS_WRITTEN | 262,699 | 2,574,388 | 9.80 |
| team-pairs | OVERSIZE_AUTHOR_TEAMS | 0 | 13 | n/a |

ER at n100000 **FAILED** in 50 s: `java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823` (SF-1; [`er-run.log` pointer P027](../experiments/eval/raw/POINTERS.tsv)). Spark at n100000 was SKIPPED because ER failed. The n10000 per-stage Hadoop times are not recorded in committed evidence.

Plot: ![Local scaling ratio](../experiments/eval/results/plots/g5_local_scaling_ratio.png) ([SVG](../experiments/eval/results/plots/g5_local_scaling_ratio.svg)).

Rehearsal Spark wall times, local: v1 479 s, template re-run 380 s, v2 527 s. The v2 ER wall time is not recorded (the v3 ER time is in section 6.2).

**Query load: NOT EVALUATED.** No load test was run. No concurrent-client latency, throughput or API scaling numbers exist. `exp-s2-scaling` is a flat no-load observation (api 1/1, embedding-worker 0/0, embedder 0/0 desired/running; 467 designed samples, 72 captured; parsed from `experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md:13-14` and `:26-28`) and is not an elasticity result.

**Cost, as recorded.** The raw session timeline holds this human note, quoted verbatim (`g5_perf_tables.md`, "Cost (as recorded)"; raw pointer P011):

> 2026-11-23T21:27:37Z cost check: Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0

The session cap 2.00 is parsed from `timeline.txt:14` ("(cap ...)"), and the gross 28.2 and ceiling 30.06 from the same note (`g5_perf_results.json`, `cost`). The approved bound for the final run was USD 1.20 (agent report (a)). The recorded gross of about 28.2 comes from daily Cost Explorer (Usage equals Credit daily through 2026-11-23). No billing export is available, so the figures are a human note and a Cost Explorer reading, not a billing export (human decision 4, [`prompt.md`](agent-runs/phase-16/prompt.md)).

**Current figure (supersedes the 2026-11-23 reading above).** The human's Cost Explorer reading of 2026-11-30 00:34 CST gives gross USD 28.99 through 2026-11-29 (Sep 0.64, Oct 0.64, Nov 27.71), Credit equal to Usage every month, out-of-pocket USD 0, ceiling USD 30.06; November may adjust slightly as final charges post; the laptop activity (USD 0.132 of the 0.50 cap) is already included (Phase 17 decisions, decision 1; not a billing export). The "about 28.2" figures in this section are the historical 2026-11-23 reading.

**A-3 versus the recorded figures (superseded by A-4, ratified).** Amendment A-3 gave a project total of USD 25 and a hard stop of USD 22 gross. The recorded gross of about 28.2 is above both. The human decided (human decision 4, Phase 16) that the A-3 ceiling and session cap are superseded by D-27, the instructor exception: ceiling USD 30.06 (baseline 27.06 plus USD 3, `docs/agent-runs/phase-15/decisions.md:679`) and session cap USD 2.00. Amendment A-4 is ratified (the human's record: "Phase 16 change set 2 (A-4 now ratified by the human; restart done).", [`human-gate-draft.md`](agent-runs/phase-16/human-gate-draft.md), line 15), and the constitution as loaded on 2026-11-29 lists it as RATIFIED. This document did not read the constitutional file's text for any claim beyond that. See also [`limitations.md`](limitations.md) section 11 and the cost section of [`reports/final-report.md`](../reports/final-report.md).

### 6.2 `er-policy-v3` local runs (REAL-DATA LOCAL, laptop, single runs, no AWS)

Source: [`g5_perf_v3_tables.md`](../experiments/eval/g5-v3/results/g5_perf_v3_tables.md) ([`g5_perf_v3_results.json`](../experiments/eval/g5-v3/results/g5_perf_v3_results.json)), over the evidence listed in `experiments/eval/g5-v3/raw/source-index.tsv`; underlying records [`experiments/A/local-v3-n10000/results.md`](../experiments/A/local-v3-n10000/results.md), [`experiments/A/local-v3-n100000/results.md`](../experiments/A/local-v3-n100000/results.md), [`experiments/A/local-v3-n100000/scalability-finding-SF-3.md`](../experiments/A/local-v3-n100000/scalability-finding-SF-3.md) and [`experiments/A/local-v3-n100000-heap/results.md`](../experiments/A/local-v3-n100000-heap/results.md). These are laptop runs (14 logical CPUs, MemTotal 32,976,056 kB, local Spark `local[4]`), not EMR and not cloud elasticity. Each is a single run with no repeat.

**n10000, v3: COMPLETE, all stage exits 0** (`g5_perf_v3_tables.md`):

| Stage | Seconds |
|---|---|
| Whole run | 711 |
| er-inputs | 5 |
| ER | 169 |
| Spark (v3) | 522 |
| M1 check | 14 |

ER decided 413,699 of 413,699 candidates with 0 errors. Spark took 522 s against 527 s for the frozen v2 rehearsal. The n10000 Spark times varied from 380 to 527 s over earlier runs, so the two are not different (`g5_perf_v3_tables.md`). The v2 ER time was not recorded, so no v2-to-v3 ER time comparison exists.

**n100000, v3: ER fails; Spark and the M1 check were SKIPPED.** The input is 5,995,333 match candidates against 413,699 at n10000 (14.49 times).

| Run | ER heap | ER seconds | Outcome |
|---|---|---|---|
| Baseline | 8g (default) | 426 | FAILED: `OutOfMemoryError: Java heap space`, exit 1 (no stack trace in the log) |
| HEAP-SENSITIVITY | 12g | 744 | FAILED: `OutOfMemoryError: Java heap space`, exit 1 (stack trace in `Resolver.consolidate`) |
| HEAP-SENSITIVITY 20g, attempts 1 and 2 | 20g | no end event | STOPPED BY THE HUMAN for host memory (MemFree about 10 GB). No ER result |

- The 8g row is the baseline result. **The 12g and 20g rows are HEAP-SENSITIVITY runs and are never reported as the 8g result.**
- **There is no 20g data point.** The two 20g attempts were stopped by the human for host memory. They are not failures of the code and say nothing about whether 20g would suffice.
- The 12g stack trace places the heap exhaustion in `HashMap.growTable` called from `groupBy` in `Resolver$.consolidate(Resolver.scala:908)`. The 8g log has no stack trace, so its phase is unknown (`g5_perf_v3_tables.md`, "Notes").
- No GC log, heap dump, CPU or I/O measurement exists. Nothing here supports calling the stage memory-bound as opposed to CPU- or I/O-bound.

Scalability findings (`g5_perf_v3_tables.md`, "Scalability findings"):

| Id | What | Status |
|---|---|---|
| SF-1 | Whole-file String read of the ER input | SUPPORTED BY INFERENCE: the v2 failure was a String-size error after 50 s, and the v3 failure is heap exhaustion with the 12g trace past the load. Not directly shown. |
| SF-2 | Streaming write of the ER output | UNTESTED: `er-out` is empty in every n100000 v3 run, so the write path never ran |
| SF-3 | Single-JVM `ResolveCli` holds all candidates in memory | CONFIRMED BEYOND 12 GB (OOM measured at 8g and 12g; the heap that would suffice is unknown) |

**Human decision (a scope decision, not a measurement):** distributed or partitioned ER is OUT OF SCOPE for this project, and the integrated real-data run stays at n10000 (`scalability-finding-SF-3.md`, "Human decision"). Consequently no integrated real-data result exists at n100000, and the v2 and v3 comparisons in sections 2 and 3 are at n10000 only.

### 6.3 Interpretation

The measured facts show that, on EMR, scale-out was observed once and scale-in was not. Local Hadoop work grew by 13.39 times for a 10 times larger input, and some counters grew faster than the input (oversize blocks 109.30, match candidates 14.49). These are observations of two runs, not a fitted scaling law. The failure at n100000 is in ER, not in Hadoop. The v3 runs show that the ER failure at n100000 is not removed by raising the heap from 8g to 12g (a larger heap delayed the failure, 426 s to 744 s, and the heap that would suffice is unknown).

## 7. Group 6: Agentic factory (COMPLETE: regex counts for phases 1 to 15, hand-adjudicated counts for Phase 16)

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

### 7.2 Phase 16 additions (hand-adjudicated, v1 draft and v2)

Source: [`g6_phase16_tables.md`](../experiments/eval/g6-v2/results/g6_phase16_tables.md) ([`g6_phase16_results.json`](../experiments/eval/g6-v2/results/g6_phase16_results.json)), from the snapshot `experiments/eval/g6-v2/raw/agent-runs/phase-16` (21 files, `raw/SHA256SUMS`) and the hand adjudication with verified citations [`adjudication-v2.json`](../experiments/eval/g6-v2/adjudication/adjudication-v2.json). The phase 1 to 15 results in section 7.1 are unchanged. The result and adjudication `SHA256SUMS` files verified OK when this section was written. Unlike section 7.1, the Phase 16 counts are read by hand from the stated verdict lines; the tables mark the reports where the regex disagreed with the hand reading (review-report.md, review-report-12.md, review-report-15.md).

| Set | Review files | APPROVE | REQUEST_CHANGES | Critical | Major | Minor | Nit |
|---|---|---|---|---|---|---|---|
| v1 draft (R1, R2) | 2 | 1 | 1 | 0 | 2 | 13 | 13 |
| v2 (reviews 03 to 15) | 13 | 9 | 4 | 0 | 7 | 38 | 49 |
| Phase 16, all | 15 | 10 | 5 | 0 | 9 | 51 | 62 |
| Phases 1 to 16 combined | 88 | 55 | 29 | 0 | 55 | 262 | 230 |

The combined row adds the frozen phases 1 to 15 regex totals to the Phase 16 counts, so it is a **lower bound** (the table states that 4 phase 1 to 15 review files are unparsed and quotes "R2 finding 4: true totals at least 25/47/222/180" for the phase 1 to 15 part, without naming the columns). The Phase 16 part is exact to the stated verdict lines.

Repair iterations, as the table states them: "v2 completed: 8 (open: RL8); v1 completed: 1". RL8 was not yet re-reviewed at the freeze. There are 0 `repair-NN` files in Phase 16 (the loops are recorded in review reports). The BLOCKED-ON count is 0 in the archived Phase 16 files and is a lower bound, because the change-set agent reports are not archived there.

**Inaccurate agent claims caught: 22 (5 in the v1 draft, 17 in v2), "not exhaustive"** (`g6_phase16_tables.md`, "Inaccurate agent claims caught", items C1 to C22, each with a citation). Examples, each with its cited location in the table: C11 (review-07 M2: the offline "fused" mode was reciprocal rank fusion but was labelled as the runtime FUSED bundle), C12 (graph-only retrieval replays the label rules, so the claims were tautological), C14 (the default mode would have scored 0 for all 293 queries under a wrong label), C16 (a report said a threat-model note had never been written; it existed), C20 (the `docs/evaluation.md` contradiction that this document corrects, review-15 finding 1). These are candidates counted from reviewer reports, not a defect rate.

**Guard blocks.** File-evidenced, deduplicated: 14 (v1 gate list 9, X1 in the agent report 4, v2 1; `g6_phase16_tables.md`, "Guard hook blocks reported", H1 to H9). Hook activity that was not pasted into a report is invisible to this count. The table also lists, separately and not added to the 14, three guard blocks and one permission denial reported by experiment-engineer in work order P16-V2-X6 (`unknown-cwd-target` twice, `opaque-write-argument` once, and one permission denial), none bypassed. No file in `docs/agent-runs/phase-16` records the `unzip` and `wmic` blocks that a work order mentions, so they are not counted.

**Manual interventions (M1 to M6, `g6_phase16_tables.md`).** Among them: the human killed four stale sbt JVMs that held the sbt boot lock (M1); the human stopped two 20g HEAP-SENSITIVITY attempts for host memory (M2); the human aborted the n100000 8g run after ER had already exited, a no-op abort (M3); and a bisect by running could not be done by an agent (M6).

**Factory notes** (`g6_phase16_tables.md`, "Factory notes"):

- **N-a.** The change set was approved after per-module tests only. `crossModuleTests` was not run before review, because the orchestrator's work orders asked for per-module gates only. It then failed in the human's full `sbt check` (6 failed tests in 2 suites, section 8.2, G7-1). Every owner now runs `crossModuleTests` before reporting (P16-V2-S4).
- **N-b.** Orphaned sbt JVMs. Agents ran sbt in the background with time limits, and killed shells left sbt JVMs holding the boot lock, which blocked later agents. The human reports three occurrences, and one is recorded in an archived file (review-14, where the T3 changes were never compiled or run). The human stopped the JVMs (M1).
- **N-c.** `git worktree add` to a scratch directory is refused for agents (guard rule `constitutional-file-write`), so a bisect by running can only be done by the human (review-12).

### 7.3 Interpretation

For phases 1 to 15, reviewers requested changes on 24 of the 73 report files (4 more are unparsed), and no reviewer verdict section states a critical or security finding. Because every count is a regex candidate over report text, these numbers describe the archived reports and are not a defect rate for the code.

## 8. Group 7: Reproducibility (COMPLETE; the current full `sbt check` is frozen as g7-v3)

Source: [`g7_repro_tables.md`](../experiments/eval/results/g7_repro/g7_repro_tables.md), [`g7_repro_results.json`](../experiments/eval/results/g7_repro/g7_repro_results.json).

### 8.1 Measured

- **Clean-build note (no recorded result changed):** g7-v3 and the earlier runs below are incremental `sbt check` runs, not clean builds. The command for a clean build is `sbt -J-Xmx6g -J-Xss4m clean check`; a cold `sbt -batch clean check` without the flags failed with an out-of-memory error on 2026-11-30 (human, attempt 1). See [limitations](limitations.md) section 28.
- **Clean-checkout result (human, 2026-11-30, `b4165c0`, `sbt -J-Xmx6g -J-Xss4m clean check`):** 5,904 tests run (matching g7-v3), 1 canceled, 1 failed before the test-only fix: services `RefreshSpec` "a tick that swaps the run while a request is in flight leaves that request on its own run". Diagnosed (read-only) as a race in the test, not a production defect; test fixed (test-only, service-engineer, human-authorised 2026-11-30), verified by the clean-checkout pass of `7a3f2a4` (human, 2026-11-30: EXIT=0, every module 0 failed; counts in the human-local log `C:/Users/konum/sc-clean2.log`, not in the repository). The g7-v3 figures below are unchanged. The log is human-local and was not read here. See [limitations](limitations.md) section 29.

- **HISTORICAL (superseded by g7-v3 below):** full `sbt check`, 2026-11-23 20:44 CST: 3279 tests, 0 failed. This is the human's record (found in `docs/agent-runs/phase-15/decisions.md:799` and `human-gate-close-draft.md:33`) and was not re-run for this evaluation. The marker records time and digest, not counts (completed-utc 2026-11-24T02:44:05Z, 692 source files).
- Phase 14 deployment: 10 plan-checksum rows in [`phase-14-smoke-deploy-dev-e33dcc9d7520.md`](../reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md) (9 full 64-hex values, 1 truncated in the source report). **Applies 1 to 4 exited 1** (failed, kept). Later applies exited 0.
- **The final verify record has status FAIL**: `cloudwatch-alarms: neptune-capacity ALARM` ([`dev-e33dcc9d7520-20261111T232957Z.md`](../reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md)). It is kept as recorded.
- Final run: the manifest SHA256 equals the approved SHA256; the teardown plan SHA256 equals the apply record (destroy 158, terraform exit 0); the pipeline template SHA256 equals the run record (`g7_repro_tables.md`).
- Bounded-pipeline replay (REAL-DATA LOCAL rehearsal, no AWS): 6 stages parsed, 3 defects found before AWS spend. The EMR run reproduced the same Hadoop counters as the local run; this is an observation, not an independent check. ER, Spark and loaders did not run on EMR (15-INC-03).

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

### 8.2 Phase 16 v2 additions (failed checks, incidents and repairs)

Source: [`g7_v2_tables.md`](../experiments/eval/g7-v2/results/g7_v2_tables.md) ([`g7_v2_results.json`](../experiments/eval/g7-v2/results/g7_v2_results.json)), over the frozen excerpts in `experiments/eval/g7-v2/raw` (`SHA256SUMS`; the result `SHA256SUMS` verified OK when this section was written). The full logs are in `.ops/` and are not committed. This document did not run sbt. Counts below are as the frozen excerpts record them.

**Three full `sbt check` runs failed.** Each block is one "Total number of tests run" summary. Blocks carry no module name in the log, so the module is attributed from the failing suite names and the review reports (`g7_v2_tables.md`, "Full sbt check runs with failures").

| Log | Failed (sum) | Failed suites | sbt error line |
|---|---|---|---|
| `sbt-check-p16cs3.log` (completed 2026-11-27 02:20:40) | 6 | `Phase13LoaderPinsContractSpec`, `ServicesRouteBoundaryContractSpec` | `(crossModuleTests / Test / test)` tests unsuccessful |
| `sbt-check-p16cs4.log` (completed 2026-11-27 21:49:07) | 1 | `scholarchain.services.QuerySpec` | `(services / Test / test)` tests unsuccessful |
| `sbt-check-p16cs4-r2.log` (completed 2026-11-28 04:34:22) | 1 | `scholarchain.services.QuerySpec` | `(services / Test / test)` tests unsuccessful |

- **G7-1, contract pins (cs3).** `Phase13LoaderPinsContractSpec` 3 failed tests and `ServicesRouteBoundaryContractSpec` 3 failed tests. Cause: the change set was approved after per-module tests only, and `crossModuleTests` was not in the work orders (factory note N-a, section 7.2). Repair (P16-V2-S4, R4, SV3, T1): exits routed through `LoaderOut.terminate` and the bucket removed from log lines; a public `rag.offline.api` package added; services import only that; the pins updated with justifications and a planted control added. Reported counts after the repair: `crossModuleTests` 1960/1960, services 227, storage 1824, rag 868. Review-10 APPROVE. The repair counts are the owners' reports, as recorded in `review-report-10.md`.
- **G7-2, `QuerySpec` 504 (cs4 and cs4-r2): FRAGILE, not a regression.** In both logs services ran 229 tests with 228 succeeded and 1 failed, with the line "taken.await(10s) was false the server never took a deadline". The test took 10 s (the await guard). In the r2 log every other module passed. Diagnosis (service-engineer): the test is fragile, because the JDK `HttpClient` can hold back request headers until the first body chunk and the test's body stream blocked on a latch the server releases after parsing headers (the mechanism is not confirmed in the JDK source). `git log` over `modules/services` since commit `0833beb` shows only additive changes, and no bisect by running was possible (N-c). **Test-only repair (P16-V2-SV5):** `QuerySpec.scala` now posts through a raw socket (headers, await the deadline, advance the clock 400 ms, then the body) and adds a counter-test "no 504 when the request deadline is not used up". No production code changed and the assertions are unchanged. Verification as reported: `QuerySpec` 5 x 15/15 (service-engineer) and 10 x 15/15 (test-engineer), `services/test` 3 x 230/230 each, `crossModuleTests` 1960/1960. **Neither agent reproduced the original failure**, so the repair is verified as stable, not as the cure of a reproduced fault. Review-12 APPROVE.
- **G7-3, SSO-classpath incident: vector load attempt 1 exit 5 at the first `GetIndex`.** The failure was an `SdkClientException`, code "client-side", at the first S3 Vectors `GetIndex` on the first index. The exit code 5 is recorded in review-13 and the work order, not in the driver file. It came before any AWS spend (the ledger line shows recordedUsd=0.000000). Cause: the exported storage runtime classpath had no `sso` or `ssooidc` AWS SDK jars, so the SDK could not resolve the SSO profile. Repair: P16-V2-B3 added `awsSso` and `awsSsoOidc` at the pinned AWS SDK version, `Runtime` scope, in storage and services (`raw/build-sbt-sso-lines.txt`); P16-V2-S5 added an OS-level region lock to `QuotaLock` so a stale `titan-quota.lock` cannot block the next run, and prints the client-side cause chain with redaction. Gates reported after the repair: storage 1831/0, services 230/0 (one async 503 timing flake on the first run, 230/230 on the rerun), `crossModuleTests` 1960/0, `verifyServicesAssembly` OK. Review-13 APPROVE and review-14 APPROVE conditional on gates. **Attempt 2 was a live run in progress and is not frozen.**
- **G7-4, raw-evidence byte-exactness.** Committed raw evidence could be checked out with different bytes under `core.autocrlf`. Repair in commit `0833beb`: `.gitattributes` marks `**/raw/**` as `-text -eol`, the files were renormalized, and `scripts/verify-raw-evidence.sh` runs `sha256sum -c` on every tracked `SHA256SUMS*` file (optionally on a fresh clone). The new Phase 16 v2 raw directories fall under the same rule. Review-04 APPROVE.

**Current full `sbt check`: FROZEN as g7-v3 (FIXTURE class: the build's tests need no AWS; run by the human, log named `p16cs6`; the completion time is the human's statement and matches the log's own last line).** Source: [`g7_v3_tables.md`](../experiments/eval/g7-v3/results/g7_v3_tables.md), [`g7_v3_results.json`](../experiments/eval/g7-v3/results/g7_v3_results.json); frozen excerpt [`sbt-check-p16cs6.log.excerpt.txt`](../experiments/eval/g7-v3/raw/sbt-check-p16cs6.log.excerpt.txt) (the full log `.ops/sbt-check-p16cs6.log`, 955749 bytes, is local and git-ignored; its sha256 is in the tables file). Both `SHA256SUMS` files verified OK when this section was updated (2026-11-29, `sha256sum -c`, exit 0).

| block (log order) | tests run | succeeded | failed | canceled | suites completed | suites aborted |
|---|---|---|---|---|---|---|
| 1 | 517 | 517 | 0 | 0 | 28 | 0 |
| 2 | 172 | 172 | 0 | 1 | 16 | 0 |
| 3 | 172 | 172 | 0 | 0 | 24 | 0 |
| 4 | 233 | 233 | 0 | 0 | 17 | 0 |
| 5 | 144 | 144 | 0 | 0 | 20 | 0 |
| 6 | 1963 | 1963 | 0 | 0 | 92 | 0 |
| 7 | 1835 | 1835 | 0 | 0 | 118 | 0 |
| 8 | 868 | 868 | 0 | 0 | 62 | 0 |
| **total** | **5904** | **5904** | **0** | **1** | **377** | **0** |

Final line of the excerpt: `[success] Total time: 4073 s (01:07:53.0), completed Nov 29, 2026, 4:30:56 PM`; marker `markTestRun: all checks passed`; marker status at freeze FRESH. Block 2 has 1 canceled test, which is reported separately from failures (it is not a pass). Blocks carry no module name in the log. Per-module counts are therefore not given. This is a count of tests run by the build, not a coverage measure. The 3,279 figure above is an older run and is kept as history only.

### 8.3 Interpretation

The recorded deployment history shows that the first four applies failed and the final verify did not pass. A reader reproducing the system should expect to repeat the deploy and verify steps and should not assume a green final verify. The Phase 16 v2 records add that a full `sbt check` failed three times in 2026-11-27 and 2026-11-28 and was repaired each time, and that one repair (the `QuerySpec` timing test) was not confirmed against a reproduced failure.

## 9. Uncertainty and threats to validity

- **Group 1 Block A is synthetic only.** The gold set was drawn from the synthetic Phase 4 sample, and none of its pairs appear in the real-data run. Block A is a policy-logic check on constructed cases, for `er-policy-v2` only. `er-policy-v3` was not evaluated on it.
- **Group 1 Block B describes the system's behaviour, not its correctness.** Outcome rates, score bands, reason codes, v2 to v3 deltas and duplicate-DOI counts carry no labels. Real-data precision/recall is NOT MEASURED because GOLD-SET-V2 was not labelled (human decision, 2026-11-29).
- **Group 1 `.ops/` inputs.** The Block B decisions files live in `.ops/` and are not committed. Only their sha256 values and run summaries are frozen under `experiments/eval/g1-v2/raw/`, so Block B cannot be recomputed from the repository alone.
- **Group 1 negatives.** In Block A (synthetic), FP = 0, and TN is 2 in RESEARCHER (all partitions), so precision is untested on negatives. This is a statement about the 168 constructed pairs only. Block B has no labels and no FP count. Negatives are scarce in the gold set (41 NON_MATCH of 168).
- **Group 1 gold set size and labeler.** 168 pairs against a former target of 200, one labeler (agent report (a)), so no inter-rater agreement can be computed. The gold set is not being grown. The 220-pair GOLD-SET-V2 sheet was not labelled and remains in the repository for future labelling (section 2.3).
- **Group 1 in-sample partition.** Calibration partition numbers are in-sample and are labelled so.
- **Group 1 leakage.** The scan is textual. It cannot exclude tuning by eye.
- **Group 2 scope.** Checks are ID-level internal consistency of the output of one run on `n10000`. They do not prove ER correctness and do not detect cross-source work duplicates, which exist in this run (section 3.4; the v2 M1 figures are frozen under `experiments/eval/m1/v2-frozen/raw/`, see section 10 item 25). The audit sample is 20 edges (seed 16), and 1 of the 20 (5%) has an inflated weight. The parquet tree is local only (hash-verified, not in the repository).
- **Group 3 `graph-only` is an oracle.** Labels and the graph-only retriever share the same rules, so its scores are a ceiling and not evidence (`e_notes.json`, caveat 1).
- **Group 3 labels.** All 293 are structural, with no human label and no independent review. They are built over graph-generated summaries, and the lexical-overlap probe finds an anchor string in a relevant item's text for 60 of 60 `researcher_name`, 30 of 30 `topic_lookup`, 40 of 40 `topic_researchers`, 30 of 30 `path_endpoints`, 26 of 60 `researcher_coauthors`, 21 of 33 `venue_researchers` and 0 of 40 `community_of_researcher` queries (labels manifest, `leakage.probe_per_type`). The scores measure retrieval of structural facts from generated summaries, not semantic search over independent text.
- **Group 3 runtime `fused` is NOT EVALUATED** (human decision: offline adapters for the graph-read, resolver and text ports were not built; out of time). `rank-fusion` `rrf-v1` is evaluation-only and exploratory, and it contains the oracle list, so its gain over `vector-only` is partly the oracle's contribution. Measured: `graph-only` minus `rank-fusion` is at or above 0 for every type and metric (`e_paired.csv`), so `rank-fusion` never beats the oracle and this design cannot isolate a gain from fusion itself.
- **Group 3 `collaboration-path` index is empty.** No path summaries exist (0 vectors), so path retrieval through that index was not exercised.
- **Group 3 latency is not comparable across modes.** `rank-fusion` reuses the embedding cached by the `vector-only` pass (section 4.0), so it is not shown to be faster than `vector-only`. One run, no repeat.
- **Group 3 credentials.** The run used the human's admin SSO profile `scholarchain`, which is not least-privilege (`run-meta.json`, `least_privilege` false; [`limitations.md`](limitations.md) section 10).
- **Group 3 code pinning.** `run-meta.json` records `repo_commit` `a4d8d7177e47d49d75851a0a2dfaf011d97b935f`, taken from a dirty working tree: the Experiment E and offline-retriever bridge files were uncommitted at run time (git status at the start of this work order shows them modified or untracked). That SHA therefore does not pin the code that ran.
- **Group 3 local-only originals.** The original vector-load ledger and spend ledger are kept local under `.ops/` (git-ignored; they contain the bucket name). Committed copies are redacted under the rules in [`VECTOR-LOAD-v2/redaction-report.json`](../experiments/E/raw/VECTOR-LOAD-v2/redaction-report.json) and `spend-aggregate.json` (`redaction_rules`: vector bucket, ARN, account ID, home path, AWS profile, AWS host, access key). `ledger-digest.json` and `copy_sha256` in the aggregate identify the copies.
- **Group 3 pilot.** The 5-query pilot (`E-RETRIEVAL-pilot-20261130T015034Z`) is not a result and is not scored.
- **Group 3 single run.** One run, no repeat; the CIs are bootstrap intervals over queries (B=1000), not run-to-run variance. Prices are unverified list prices and no Cost Explorer reading exists for the run.
- **Group 4 scale.** Fixture evidence, a spike that ran 15 of the 28 benchmark questions (target 30 not met), one model, one run, no human rating.
- **Group 5 v3 runs.** Single laptop runs with no repeat. The n100000 ER failures are measured at 8g and 12g only; there is no 20g data point, and the heap that would suffice is unknown. HEAP-SENSITIVITY runs are not the baseline. SF-1 is supported by inference only and SF-2 is untested (section 6.2).
- **Group 5 comparability.** Local and EMR results are different evidence classes and are not compared. The EMR run covers the Hadoop step only. Cost is a human note and a daily Cost Explorer reading, not a billing export.
- **Group 6 method.** Regex candidates, not adjudicated incidents. The parser withholds ambiguous counts, so totals are lower bounds for those files (section 1.3).
- **Group 7 method.** Test counts for the full `sbt check` runs are the human's records and the owners' reports, not re-run by this document. The `QuerySpec` repair was verified by repeated passes, and the original failure was never reproduced (section 8.2). The current full `sbt check` is frozen as g7-v3 from a log excerpt (the full log is local); the freeze records counts but not per-module attribution.
- **Single-run evidence.** Most results come from one run each; no variance is available.

## 10. Missing data / NOT EVALUATED

Each item is from the agent report (c), with its reason.

| # | Item | Reason |
|---|---|---|
| 1 | G1: real-data precision, recall, F1 and confusion (NOT MEASURED) | 0 of 168 gold pairs are in the real `n10000` run (gold was synthetic), and GOLD-SET-V2 (220 real pairs) was not labelled (human decision, 2026-11-29, time) |
| 2 | G1: any gold-based score for a 100k integrated run | ER failed at n100000 (v2: String-size error; v3: heap exhaustion at 8g and 12g, SF-3). Distributed ER is out of scope by human decision, and the integrated run stays at n10000 |
| 3 | G1: threshold sensitivity table on real-data decisions | No real-data labels |
| 4 | G1: proof that weights were not tuned on the labels | Text scan only |
| 5 | G3: runtime `fused` mode (`RetrievalMode.FUSED`) on real data | NOT EVALUATED by human decision: needs offline adapters for the graph-read, resolver and text ports; out of time. `rank-fusion` `rrf-v1` (exploratory) is the fused method that was evaluated (section 4.0) |
| 6 | G3: re-run of benchmark part 2 retrieval scores | Only the recorded Phase 9 figures exist |
| 7 | G4: identifier accuracy and numeric accuracy as separate rates | Not recorded in the spike |
| 8 | G4: human ratings | NOT PERFORMED |
| 9 | G4: real-data answers, and the 13 benchmark questions outside the spike | The spike is a fixture that ran 15 of the 28 benchmark questions |
| 10 | G5: scale-in | Not measured; running nodes never decreased in the exported window |
| 11 | G5: query-load numbers | No load test was run |
| 12 | G5: ER, Spark and loaders on EMR | Never ran (15-INC-03) |
| 13 | G5: Spark and ER at n100000 | ER failed (v2 and v3), Spark skipped. No 20g heap data point (two attempts stopped by the human) |
| 14 | G5: n10000 per-stage Hadoop wall times, and the v2 ER wall time | Not recorded. The v3 n10000 ER and Spark times are recorded (section 6.2) |
| 15 | G5: billing-export cost | Only a human note exists |
| 16 | G6: manual interventions for phases 9 to 15 | Gate files have no "Manual changes" heading |
| 17 | G6: severity counts for reviews that do not state them | Listed in the JSON (phases 5 and 6 among them) |
| 18 | G7: Terraform apply plan checksum of the final-run stack, and the Phase 14 apply records themselves | The `.ops` archive was not re-read |
| 19 | G7: per-suite counts of the full `sbt check` | Not recorded in the marker. The totals of the current run are frozen in g7-v3 (section 8.2); the earlier 3,279 run is historical and was not re-run |
| 20 | G6: adjudicated counts | Candidates are regex matches only. "Human-rewrote 0" sits beside the two disclosed Phase 1 manual edits, so zero is a count of wording, not of events |
| 21 | G6: repair iterations for phases 14 and 15 | None found under the `repair-NN` naming, although agent reports show repairs |
| 22 | G6: hook blocks never pasted into reports | Invisible to the exact-message count |
| 23 | G6: phase 1 reviewer verdicts | 0 review files under the naming convention |
| 24 | G1: inter-rater agreement | One labeler |
| 25 | G2: cross-source work duplicates in the v1.1 group 2 harness | The figures in section 3.4 come from diagnosis scripts outside `experiments/eval/raw`; the v1.1 group 2 harness does not compute them. The v2 and v3 M1 figures compared in section 3.5 are read from the frozen M1 files under `experiments/eval/m1/` |
| 26 | G2: a stored demo-path record | `pathQueries` was `[]`, so `paths/results` has 0 rows |
| 27 | G1: any score against GOLD-SET-V2 | Not labelled (human decision, 2026-11-29, time); the sheet remains for future labelling |
| 28 | G2: coverage of DBLP works by DOI blocking | 14 DBLP works with only a `doi.ieeecomputersociety.org` link have no `doi` and no WORK candidate; recorded, not fixed ([`limitations.md`](limitations.md) section 21) |
| 29 | G1: `er-policy-v3` on the synthetic gold set | No v3 decisions exist for the GOLD-SET-V1 sample; no ER run was made |
| 30 | G7: per-module attribution of the g7-v3 test counts | Resolved for the total: frozen as g7-v3 (5,904 run, 0 failed, 1 canceled). Not available: the log summary lines carry no project names, so blocks are numbered in log order |
| 31 | G1: real-data accuracy of `er-policy-v3` against `er-policy-v2` | No labels; Block B counts differences only (18 WORK pairs) |
| 32 | G7: reproduction of the original `QuerySpec` 504 failure | Neither the service-engineer nor the test-engineer reproduced it; the repair is test-only and verified by repeated passes |
| 33 | G3: human relevance labels | NOT PERFORMED: all 293 `E-RELEVANCE-v1` labels are structural, `human-labels.jsonl` is empty and `reviewed_by` is null |
| 34 | G3: collaboration-path retrieval | The `collaboration-path` index holds 0 vectors (no path summaries exist) |
| 35 | G3: a like-for-like latency comparison across modes | Not comparable: `rank-fusion` reused the cached query embedding (section 4.0) |
| 36 | G3: retrieval cost at verified prices, and a Cost Explorer reading for the run | Prices are unverified list prices; no Cost Explorer reading exists for the run |

## 11. Discrepancies noted

1. The Phase 16 prompt assumed ER is scored against gold on the real-data run. The gold queue manifest says snapshot `synthetic-sample`, and overlap is 0. This is now stated in [`limitations.md`](limitations.md) section 18.
2. The gold directory has 17 files (16 x 10 + 8 = 168 lines), not 5 as the work order named. The 168 count is correct.
3. The benchmark of 28 questions is `tests/resources/phase9/benchmark-part1.json`. `experiments/D/questions-d-v1.json` holds 20 proposed, unapproved Experiment D questions and is not the benchmark.
4. The Phase 5 "labeled" count includes AMBIGUOUS pairs (67 for the researcher hold-out), whereas this evaluation reports labeled as MATCH + NON_MATCH (66) with ambiguous shown separately. This is a definitional difference.
5. Cost note versus amendment A-3 (section 6.1). Resolved: A-4 is ratified and supersedes the A-3 ceiling and session cap. An earlier draft of this document said the constitution still called A-4 "proposed"; that is no longer the case. The human's commit `0833beb` message likewise says "A-5 labels human-owned (ratified)".
6. Ambiguous items in group 6: the v1 draft cited 27 in the tables and 15 in the agent report text. After the parser repair the tables and the result JSON give 28 (4 verdict, 9 severity, 15 manual-changes). The Report 1 text figure "15" was inaccurate, as it was only the manual-changes subtotal. The result file is cited.
7. Group 2 audit exception: the v1 text described the supporting work of `cae:v1:72fcd577...` as having only crossref and openalex records. That was wrong. It is three canonical works for one paper (section 3.4).
8. The v1 probe "0 of 45 gold mention IDs" matched only the `mnt:v1:` shape; the v2 probe gives mention IDs 0 of 31, work IDs 0 of 14 and pairs 0 of 168 (section 2).

## 12. Reproduce

All commands run from the repository root. The v1.1 regeneration commands read frozen inputs and write only under `experiments/eval/results/`; the rerun commands for groups 3 and 4 (and group 1 if labels are ever added) write under `experiments/eval/reruns/<name>/`. The Phase 16 v2 commands write into their own `experiments/eval/g*-v*/` directories. They make no AWS or model call. This document ran no sbt, java or other JVM command.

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

Phase 16 v2 commands (`eval_g1_v2.py` and `eval_p16v2_final.py`, experiment-engineer). Replayed for this document (2026-11-29): `python experiments/eval/scripts/eval_g1_v2.py --help` (exit 0); `python experiments/eval/scripts/eval_p16v2_final.py --help` (prints its usage and exits 1); `sha256sum -c SHA256SUMS` in `g1-v2/raw`, `g1-v2/results`, `g2-v3/results`, `g4-final/results`, `g5-v3/results`, `g6-v2/results`, `g7-v2/results` and `g6-v2/adjudication` (no failures); `python experiments/eval/scripts/hash_results.py --check` (IDENTICAL); and `python -m unittest discover -s experiments/eval/tests` (Ran 90 tests, OK). The commands below were not replayed, because their targets already exist (freeze commands refuse to overwrite, by design) or their inputs are local-only:

```
python experiments/eval/scripts/eval_g1_v2.py freeze
python experiments/eval/scripts/eval_g1_v2.py analyze
python experiments/eval/scripts/eval_p16v2_final.py g2
python experiments/eval/scripts/eval_p16v2_final.py g4
python experiments/eval/scripts/eval_p16v2_final.py g5-freeze
python experiments/eval/scripts/eval_p16v2_final.py g5
python experiments/eval/scripts/eval_p16v2_final.py g6
python experiments/eval/scripts/eval_p16v2_final.py g7-freeze
python experiments/eval/scripts/eval_p16v2_final.py g7
```

`eval_g1_v2.py freeze` and `analyze` read the uncommitted decisions files under `.ops/` (section 2.2), so group 1 Block B cannot be recomputed from the repository alone. The `g5-freeze` and `g7-freeze` steps refuse to run when their target exists, and `--help` describes the derived steps (`g2`, `g4`, `g5`, `g6`, `g7`) as deterministic and simply regenerated. Whether each derived step needs `.ops/` was not checked.

Group 2 reads the local-only Spark run directory and verifies it against `raw/g2_graph/spark-v2-run-file-index.tsv`. Group 1 verifies the local-only 861 MB ER decisions file against the SHA256 in `POINTERS.tsv` (P001). Group 3 reads the frozen Phase 15 prompt copy. The addendum lists which pointers were used (section 1.1).

### Group 3 (Experiment E) scoring

The live run (`experiments/E/tools/run_retrieval.py` against AWS) is human-run AWS and was not replayed for this document. Scoring reads only the frozen raw run and local labels, makes no AWS call, and writes into a new directory. Replayed for this document (2026-11-30): the command below, with `--out` set to a new scratch directory outside the repository, exited 0, and its `e_latency.csv`, `e_notes.json`, `e_paired.csv`, `e_per_mode_type.csv` and `e_per_query.csv` have the same sha256 values as the frozen `derived/E-RETRIEVAL-full-20261130T015222Z/SHA256SUMS` (`e_call_counts.json` is not written by the scorer and was not regenerated):

```
python experiments/E/tools/score_retrieval.py --labels-dir experiments/E/labels/E-RELEVANCE-v1 --results-dir experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z --out <new dir>
```

`<new dir>` must not already hold files (the scorer refuses to overwrite). The Experiment E test suite was also replayed: `python -m unittest discover -s experiments/E/tests` printed `Ran 69 tests` and `OK`.

### Rerun commands for groups 1, 3 (eval-harness fixture path) and 4 (inputs not yet available)

Each needs inputs that do not exist yet (the group 3 command here is the older eval-harness path, not Experiment E). New inputs must be frozen into `raw/` first. Rerun output goes to `experiments/eval/reruns/<name>/`, outside `results/`, so it never changes `results/SHA256SUMS`. The commands below are copied from [`manifest.yaml`](../experiments/eval/manifest.yaml) (`rerun` fields); they were not executed, because their inputs do not exist.

- **Group 1** (only if real-data gold labels are produced in future, for example by labelling GOLD-SET-V2, and an integrated ER run with decisions exists; the labels do not exist now, and the current group 1 results come from `eval_g1_v2.py`, section 2.2):
  ```
  python experiments/eval/scripts/eval_g1_er.py --gold-dir <gold dir> --decisions <decisions.jsonl of the run the gold set was drawn from> --strata <strata.jsonl> --policy <er-policy json the decisions were made with> --recorded-eval <Phase 5 eval-report.json for that policy> --real-decisions <100k integrated decisions.jsonl> --real-summary <summary.json> --out experiments/eval/reruns/g1_er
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
