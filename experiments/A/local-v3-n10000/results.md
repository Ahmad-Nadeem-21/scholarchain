# Experiment A/B REAL-DATA LOCAL n10000, er-policy-v3: ER + Spark + M1 check, COMPLETE

Label: **REAL-DATA (LOCAL)**, Windows host, local runners (ER java CLI, Spark local[4]), no AWS, no model call. **This is NOT cloud elasticity and NOT EMR evidence.** Single run, no repeat. Run by the human with `experiments/A/local-v3/run-er-v3-spark.sh n10000` (P16-CS2-X1); evidence frozen by experiment-engineer (P16-CS3-X1) by `cp -p` from `.ops/er-v3-n10000-20261126T043241Z/evidence/` into `raw/` (21 files + `driver.out`, copied from `.ops/er-v3-n10000-driver.out`). `raw/SHA256SUMS` covers every file; `raw/SHA256SUMS-from-run` is the run's own sums file, content unchanged (same SHA-256 as when first frozen; renamed in P16-CS4-X1 from `SHA256SUMS.from-run` so that `scripts/verify-raw-evidence.sh` discovers it, and the one matching line in `raw/SHA256SUMS` changed only in its file name, not its hash); both verify with `sha256sum -c`. A scan of the evidence for credential patterns found only the substring "token" inside jar names in `raw/spark-cp.txt` (`jsonwebtoken/jjwt-*`); nothing else. The logs hold only local paths. The large run outputs (`er-in`, `er-out`, `graph`) are not copied; their digests are in `raw/outputs.sha256` and `raw/er-input.sha256`.

M1 output (already under `experiments/**`, not duplicated): `experiments/eval/m1/v3-n10000-20261126T043241Z/raw/` (`g2_m1_results.json`, `g2_m1_tables.md`, `run-file-index.tsv`); a `SHA256SUMS` was added there by this work order.

## Status (measured)
| Stage | Exit | Source |
|---|---|---|
| er-inputs | 0 | `raw/exit-codes.tsv:2` |
| er | 0 | `raw/exit-codes.tsv:3` |
| spark-v3 | 0 | `raw/exit-codes.tsv:4` |
| m1-check | 0 | `raw/exit-codes.tsv:5` |

Spark pointer `status: COMPLETE` (`raw/spark-pointer-attempt1.json`); `invariantFailures: 0` (`raw/spark-run-metrics.json:211`, `raw/spark-run-v3.log:52`; all 30 invariant counters are 0, `raw/spark-run-metrics.json:180-209`). ER `errors: 0`, `inputErrors: 0` (`raw/er-summary.json`). Human-stated facts (all four exits 0, invariantFailures 0, COMPLETE, M1 2 clusters, excess support 2,268 vs 2,364) were verified against the files: **no discrepancy**.

Run identity: git HEAD `0833bebe593a2695303abc71f66e0717db7da71f`, `git status --short` empty (`raw/environment.txt:1-2`); policy er-policy-v3; ER runId `run:v1:6041600639e130dbc343bbbc9ff1cfba`; Spark runId `run:v1:e4dbc0e76bf8faffed2a4588476375e5` (`raw/run-ids.txt`); snapshot dblp-2026-11-01 + enrichment 2026-11-16; Temurin 17.0.20.1; 14 logical CPUs; MemTotal 32,976,056 kB; limits ER -Xmx8g, Spark -Xmx8g local[4] (`raw/environment.txt`). Jar currency checks (a) and (b) passed (`raw/jar-currency.txt`). `er-in` was byte-identical to the earlier v2 run's `er-in` (`raw/er-inputs.log:3`). Region: none (local).

## Timings (`raw/timings.tsv`, UTC, 2026-11-26)
| Step | Start | End | Duration |
|---|---|---|---|
| whole run | 04:32:42Z | 04:44:33Z | 711 s |
| er-inputs | 04:32:43Z | 04:32:48Z | 5 s |
| er | 04:32:48Z | 04:35:37Z | 169 s |
| spark-v3 | 04:35:37Z | 04:44:19Z | 522 s |
| m1-check | 04:44:19Z | 04:44:33Z | 14 s |

For reference the earlier v2 Spark run at n10000 took 527 s (comment in `experiments/A/local-v3/run-er-v3-spark.sh`, from `experiments/A/raw/LOCAL-REHEARSAL/README.md`); v2 ER time was not recorded. The n10000 Spark wall times varied 380-527 s across three earlier runs, so 522 s versus 527 s is not a difference.

## ER decisions, v3 vs v2 (same 413,699 candidates)
v3: `raw/er-summary.json`. v2: `experiments/A/raw/LOCAL-REHEARSAL/er/summary.json`. Totals summed from the `counts` rows by experiment-engineer.

| Quantity | v2 | v3 | v3 - v2 |
|---|---|---|---|
| candidates = distinctPairs = decisions | 413,699 | 413,699 | 0 |
| ACCEPTED | 222,044 | 222,062 | **+18** |
| CONFLICT | 14,900 | 14,882 | **-18** |
| REJECTED | 21,914 | 21,914 | 0 |
| UNRESOLVED | 154,841 | 154,841 | 0 |
| of which WORK / EXACT_ID ACCEPTED | 28,786 | 28,804 | **+18** |
| of which WORK / EXACT_ID CONFLICT | 30 | 12 | **-18** |
| componentViolations | 5,394 | 5,388 | -6 |
| componentDowngradedEdges | 13,596 | 13,581 | -15 |
| errors / inputErrors | 0 / 0 | 0 / 0 | 0 |

All of the ACCEPTED/CONFLICT movement is in the WORK / EXACT_ID rows (`raw/er-summary.json` and `experiments/A/raw/LOCAL-REHEARSAL/er/summary.json`, the `WORK` rows of `counts`): v2's 30 WORK EXACT_ID CONFLICT decisions became, net, +18 ACCEPTED and 12 still CONFLICT. This is the "18 accepted / 12 conflict" result of the pinned replay (`modules/entity-resolution/README.md:13-14`, `PolicyV3Spec` test 4), so the n10000 run reproduces the replay and there is **no discrepancy**. (An earlier version of this file wrongly read the brief's "12" as a claimed fall of 12 in total CONFLICT; the total CONFLICT fall is 18 because the 12 are the remaining WORK EXACT_ID conflicts, not the change.) The RESEARCHER rows are identical in v2 and v3 (ACCEPTED 193,258; REJECTED 21,914; CONFLICT 14,870; UNRESOLVED 154,841, summed by experiment-engineer).

## M1 (cross-source duplicate works by DOI, COAUTHORED_WITH inflation), v3 vs v2
v3: `experiments/eval/m1/v3-n10000-20261126T043241Z/raw/g2_m1_results.json`. v2: `experiments/eval/m1/v2-frozen/raw/g2_m1_results.json` (run `run:v1:640666acad851b6bff49e24cb06fa7b7`, the n10000 v2 Spark run; its file index was verified, 389 files, no mismatches). The v3 run has no frozen index to verify against (`run_verification`: files_indexed 778, `verified_against: NONE`); per-file hashes are in `run-file-index.tsv`.

| Quantity | v2 | v3 |
|---|---|---|
| canonical_works | 10,104 | 10,095 |
| duplicate_doi_clusters | 5 | **2** |
| works_in_clusters / excess_works | 20 / 15 | 8 / 6 |
| COAUTHORED_WITH edge_rows (ALL) | 175,807 | 175,705 |
| support_rows (ALL) | 187,640 | 187,442 |
| inflated_rows (ALL; sums overlapping windows, see note below the window table) | 1,182 | 1,134 |
| **excess_support_rows (ALL)** | **2,364** | **2,268** |
| excess_support_share (ALL) | 0.012599 | 0.012100 |
| max_inflation | 2 | 2 |

Per window (`coauthored_with_inflation`):
| Window | v2 inflated / excess rows | v3 inflated / excess rows |
|---|---|---|
| 2015-2018 | 561 / 1,122 | 561 / 1,122 (unchanged) |
| 2015-2023 | 591 / 1,182 | 567 / 1,134 |
| 2019-2023 | 30 / 60 | 6 / 12 |
| ALL | 1,182 / 2,364 | 1,134 / 2,268 |

Note on the ALL row (measured, arithmetic on the rows above): ALL double-counts. The window 2015-2023 contains the other two, and the two sub-windows split it exactly in the support, inflated and excess counts (v2: support 32,710 + 61,110 = 93,820; inflated 561 + 30 = 591; excess 1,122 + 60 = 1,182; v3: 561 + 6 = 567 inflated, 1,122 + 12 = 1,134 excess). ALL is the sum of all three rows, so every ALL count in those three columns is exactly 2 x the 2015-2023 count (v2 excess 2,364 = 2 x 1,182; v3 2,268 = 2 x 1,134), which is why the ALL and 2015-2023 shares are identical (0.012599 / 0.012100). So the ALL fall of 96 excess-support rows is 2 x 48: the **widest window (2015-2023) fell by 48 excess-support rows (1,182 to 1,134, 4.1%) and 24 inflated rows (591 to 567)**. Use the 2015-2023 row for a count without double-counting. (`edge_rows` do not split exactly because an edge can span windows.) The ALL figures below are the file's own values, reported as found.

Verified human figures: 2 clusters, ALL excess support 2,268 (v2: 2,364), also in `raw/m1-check.log`. These are the file's own ALL values, with the double-counting caveat above.

The two remaining v3 clusters are `doi:10.1109/sc.2016.37` and `doi:10.1145/3436487`, each a 4-member canonical work set (one DBLP, one DOI, two OpenAlex IDs). The three clusters that v3 no longer shows were `10.1007/978-3-030-85665-6_10`, `10.1109/bigdata47090.2019.9005668`, `10.1145/3459637.3482352`.

Canonical work count (measured): 10,104 (v2) vs 10,095 (v3), 9 fewer; `excess_works` 15 vs 6 (a fall of 9). **Inference**, not measured: the 9 fewer canonical works are the works merged inside the three resolved clusters, since 15 - 6 = 9 matches the fall; the files do not list which works were merged, so this is arithmetic agreement, not a traced fact.

## Interpretation (not measured)
- The v3 policy change reduced but did not remove the OpenAlex same-source duplicate-DOI inflation at n10000: excess support in the widest window (2015-2023) fell 48 rows (4.1%; ALL, which sums overlapping windows, fell 96) and duplicate-DOI clusters fell from 5 to 2. The residual 2 clusters still carry 4 canonical IDs per DOI, so the M1 defect is not fully closed by v3 on this input; why those two remain is not diagnosed here (needs the v3 decisions for those works' pairs; `decisions.jsonl` is not frozen, only its digest).
- The window pattern (2015-2018 unchanged; 2019-2023 almost cleared) shows which clusters v3 resolved but does not explain the mechanism.
- The ER decision change is small (net +18 ACCEPTED and -18 CONFLICT, all WORK EXACT_ID; the pairs are not individually listed in the frozen files), yet three DOI clusters changed; the link between the two is not shown by these files.

## Threats to validity and limitations
- One run per policy; laptop with other software possibly running (MemFree 10.7 GB at start, `raw/environment.txt`).
- v2 and v3 Spark runs used different code versions (the v2 run is from the rehearsal); differences in M1 may mix policy and code changes. The ER candidate counts are identical, which supports an identical ER input.
- The v3 M1 file index has no independent frozen reference.
- This run says nothing about scale (see `../local-v3-n100000/results.md`) and nothing about EMR.
