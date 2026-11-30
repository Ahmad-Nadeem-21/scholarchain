# Phase 16 — evaluation: human prompt (archived verbatim by the orchestrator)

Session date: 2026-11-25. Status of this run: **DRAFT v1** (human update below). Do not commit.

## Original prompt

PHASE 16 — evaluation (fresh orchestrator session). Deadline today 23:00 CST; scope to what existing evidence supports. NO AWS calls, NO new model calls, NO production code changes. Freeze raw inputs before writing conclusions. Every number cites a raw file. Negative results stay. Separate measured facts from interpretation.

Use the experiment-engineer agent to run the evaluation and documentation-engineer to write it up after raw outputs are frozen. One code-reviewer pass at the end. Stop for human ratification.

Groups (spec Phase 16):
1. Entity resolution: precision, recall, F1, confusion matrix, coverage, unresolved rate, metrics by match path, on the existing human-reviewed gold set (168 pairs; target 200 not met — state it). Use the local real-data ER run (er-policy-v2, run:v1:03aa19cf03437758a0da587d01b59ee5). Up to 10 false positives and 10 false negatives with source IDs, and a threshold sensitivity table if the decisions carry scores. Verify no gold-label leakage into the policy.
2. Graph correctness: referential integrity, duplicate rate, orphan rate, coauthor-edge support rate, and the known small-graph tests (degree, components, paths, community, bridge, k-core) from the existing test suites with exact counts; a sampled provenance audit (e.g. 20 edges traced to source works) on Spark run run:v1:640666acad851b6bff49e24cb06fa7b7. Include identity cases: Song Guo / Yonghui Li LINKED_WITH_INTERNAL_DISAGREEMENT; demo path Ian T. Foster to Yasaman Ghadar via Vitali A. Morozov.
3. Retrieval: no vectors were loaded on real data (only 19 fixture vectors in Phase 14), so S3-Vectors-only and fused retrieval on real data are NOT EVALUATED — state it. Report whatever graph-only retrieval or fixture retrieval evidence already exists, labelled by evidence class.
4. Answer quality: from the existing Nova spike (spike-nova-v5-fix, Nov 18; fixture): plan schema validity, claim support rate, abstention quality, identifier and numeric accuracy as recorded. Benchmark: 28 questions (target 30 not met — state it). Add a short human-rating rubric template; mark ratings as not performed if none exist.
5. Performance and elasticity: EMR scale-out (Phase 15 results), the Hadoop 10k vs 100k local scaling, rehearsal stage times, final-run cost. No query-load numbers exist — state it.
6. Agentic factory: from docs/agent-runs/** count per phase: reviewer verdicts and finding counts by severity, repair iterations, BLOCKED-ON events, ownership refusals or violations caught, hook blocks, manual interventions, human-rewritten artifacts, and inaccurate agent claims caught (include D-42). Cite files.
7. Reproducibility: full sbt check 2026-11-23 (3279 tests, 0 failed, human record), deployment from approved plan (checksums), bounded pipeline replay (rehearsal), and the scripts that regenerate tables and plots.

Outputs: experiments/eval/raw/ (frozen inputs with SHA256SUMS), reproducible scripts that compute every table, docs/evaluation.md (methods, raw-result pointers, tables, plots, uncertainty, threats to validity, missing data), and docs/agent-runs/phase-16/{prompt.md, agent-report.md, review-report.md, human-gate-draft.md}. Version the benchmark questions and gold labels if not already versioned.

Report: files, tests run with exact counts, reviewer verdict, and the list of everything NOT evaluated and why. Then stop.

## Human update (same session, mid-turn)

Update from the human: the deadline is extended to Mon 2026-11-30 23:00 CST. Treat this Phase 16 run as DRAFT v1 and do not finalize. Complete fully the groups that later work will not change: 2 (graph correctness: tests, integrity, provenance audit), 5 (performance and elasticity), 6 (agentic factory metrics, including D-42), 7 (reproducibility). For groups 1 (ER), 3 (retrieval) and 4 (answers), build the reproducible scripts and harness and run them on what exists now, but label the results PRELIMINARY: the gold set will grow to 200 pairs, real-data vectors will be loaded, the benchmark will grow to 30 questions, and a fixed ER will produce a 100k integrated run. Write no final conclusions for 1, 3 and 4. Do not commit. Report what's done, what's PRELIMINARY, and the exact rerun command for each preliminary group. Then stop.

## Human decisions on DRAFT v1 (same session, after review P16-R1), verbatim

Human decisions (Phase 16 v1; deadline now Mon 2026-11-30 23:00 CST):
1. Route M2 and all minors/nits that do not depend on M1 to their owners now; one code-reviewer pass on that repair diff. Also remove machine-absolute paths from result files (reproducibility).
2. M1: route a READ-ONLY root-cause diagnosis to the spark-engineer and entity-resolution-engineer (and hadoop-engineer if the split originates there): why "The Mont-Blanc prototype" (2016) exists as three Work nodes (DBLP, DOI, OpenAlex IDs) and how often this happens across the 10,104 works of run:v1:640666acad851b6bff49e24cb06fa7b7 (count clusters of works sharing a DOI or an accepted work-link; report the edge-weight inflation on COAUTHORED_WITH). Report the root cause, frequency, the owning artifact, and a proposed fix with a test. Do NOT fix yet.
3. Real-data gold set: have experiment-engineer (with entity-resolution-engineer's sampling rules) produce a stratified sample of 220 candidate pairs from the n10000 real ER decisions (run:v1:03aa19cf03437758a0da587d01b59ee5), stratified by match path and score band, with source records shown side by side, in a labeling sheet I can fill in (CSV or JSON plus a short labeling guide; outcomes SAME / DIFFERENT / UNSURE). The labels are mine. Version it as GOLD-SET-V2 (real-data); keep GOLD-SET-V1 (synthetic) as the policy-logic check.
4. Mark A-3 superseded by D-27 (instructor exception: ceiling 30.06, session cap 2.00); recorded gross ~28.2 from daily Cost Explorer (Usage = Credit daily through 2026-11-23); billing export not available.
5. Commit raw/ as is (private repo); add a threat-model note that account ID and role ARN are identifiers, not secrets.
Do not commit. Report the M1 diagnosis, the repair verdict, the gold-sheet path, and stop.
