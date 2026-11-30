# Phase 16 human gate:

This draft contains no ratification statement, no acceptance and no commit hash. The human writes those.

- Run status: **DRAFT v3.1 (finalization part 2, after the final review)**, 2026-11-30.
- Deadline: Mon 2026-11-30 23:00 CST.
- The orchestrator has staged and committed nothing. The human committed the Phase 16 v2 work as it went: `0833beb`, `56e0bc2`, `8c6e3aa`, `ff35791` and `a4d8d71`.
- Reviews of Phase 16 v2:
  - The part-1 evaluation was reviewed in review-15 (P16-V2-R9: REQUEST_CHANGES, 1 major). Its doc findings were fixed in D5 and X6.
  - The single final pass over the full Phase 16 v2 diff is review-17 (P16-V2-R11): **REQUEST_CHANGES, 1 major (evidence assembly), 9 minor, 8 nit**.
  - Per the human's rule, the DOCS/EVAL findings from review-17 have been routed for repair, and the CODE findings are in `deferred-to-phase-17.md`.

## Human decisions recorded in Phase 16 v2 

- **A-4:** "Phase 16 change set 2 (A-4 now ratified by the human; restart done)." This is the opening of the human's change-set-2 message.
- **A-5 / labels ownership (review-08 decision 4 stage):** "factory-engineer: propose an ownership row making experiments/gold-set-v2/labels/** human-owned; I will ratify." The human's commit message for `0833beb` reads "A-5 labels human-owned (ratified)".
- **G1 / GOLD-SET-V2 (2026-11-29):**
  - Initial wording: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics as a policy-logic check and real-data label-free ER statistics; real-data precision/recall NOT MEASURED. The sheet remains in the repo for future labelling."
  - Finalization wording: "GOLD-SET-V2 not labelled (time). G1 reports synthetic-gold metrics (168 pairs) as a policy-logic check, plus label-free real-data ER statistics (outcome distribution, coverage, unresolved/conflict rates) for er-policy-v2 and v3 at n10000, and the v2→v3 M1 result (clusters 5→2, excess support 2,364→2,268; replay 18/12 confirmed by the full run). Real-data precision/recall NOT MEASURED; the blind sheet stays for future labelling."
- **G4:** "finalize as-is (spike-based, 28/30 questions, no human ratings), clearly labelled."
- **G2/G5/G6/G7:** "refresh with the v3 evidence and SF-1/SF-2/SF-3, the heap sensitivity runs, the QuerySpec fragility finding, the SSO-classpath incident, and the orphaned-JVM factory note."
- **G3:** "graph-only stated as a ceiling; runtime fused NOT EVALUATED; rank-fusion = rrf-v1 as the fused method; vector-only vs rank-fusion is the meaningful comparison."
- **Runtime fused (review-08 decision 1):** "Experiment E records the runtime evidence-bundle fusion as NOT EVALUATED (reason: needs offline adapters for graph-read/resolver/text ports; out of time). Rank-fusion is the evaluated fused method."
- **SF-3 (heap runs):** "single-JVM ResolveCli needs more than 12 GB at n100000 (5,995,333 candidates); fix = distributed or partitioned ER, out of scope; integrated real-data run stays at n10000."
- **er-policy-v3 replay (change set 2, decision 2):** "Accept the 18 accepted / 12 conflict replay as er-policy-v3's result. No v4; do not tune thresholds on these groups."
- **AWS profile (review-08 decision 4):** "The AWS profile used will be "scholarchain" (no least-privilege profile exists; existing disclosed limitation)."
- **Final review routing:** "findings on docs/eval only get routed; code findings go to deferred-to-phase-17.md."
- Other review decisions are quoted in the review reports. The review-10 and review-13 decisions are in `review-report-11.md` and `deferred-to-phase-17.md`.

## Group status (final, v3.1)

| Group | Status | Evidence |
|---|---|---|
| 1 Entity resolution | **FINAL (reframed by human decision).** Block A: synthetic GOLD-SET-V1 (168 pairs, er-policy-v2), a policy-logic check: P 1.0, R 0.536, F1 0.698. Block B: label-free real-data statistics at n10000 (413,699 candidates; unresolved 0.3743 and conflict 0.0360 for both v2 and v3; 18 pairs changed). **Real-data precision/recall NOT MEASURED.** | `experiments/eval/g1-v2/results/` |
| 2 Graph correctness | **COMPLETE, v2 and v3.** v3: 0 referential-integrity violations across 12 checks, 0 duplicates, 100% edge support, provenance audit 20/20. Duplicate-DOI clusters 5→2; excess support 2,364→2,268. Known-graph tests are cited from the last recorded run (2026-11-22: 142 tests, 0 failed), not rerun. | `experiments/eval/g2-v3/results/` |
| 3 Retrieval | **COMPLETE (Experiment E, real-data vectors).** See below. | `experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/`, `experiments/E/raw/` |
| 4 Answer quality | **FINAL as-is.** Spike-based (spike-nova-v5-fix, fixture). The benchmark has 28 of the 30 target questions, and the spike **ran** 15 of the 28 (11 answered, 4 abstained). Human ratings NOT PERFORMED. | `experiments/eval/g4-final/results/` |
| 5 Performance and elasticity | **COMPLETE.** See below. | `experiments/eval/g5-v3/results/` |
| 6 Agentic factory | **COMPLETE, lower bounds as of the g6-v2 freeze (2026-11-29).** At freeze: 15 Phase 16 review files (10 APPROVE, 5 REQUEST_CHANGES; major 9, minor 51, nit 62), 8 completed v2 repair loops, 22 inaccurate claims caught, 14 file-evidenced guard blocks. Not in that freeze: review-16 (APPROVE) and review-17 (REQUEST_CHANGES, 1 major). The live count is 17 review files. Factory notes N-a, N-b and N-c are below. | `experiments/eval/g6-v2/results/` |
| 7 Reproducibility | **COMPLETE, except that the current full `sbt check` is not frozen.** See below. | `experiments/eval/g7-v2/results/` |

**Group 3 detail:**
- Setup: 9,862 vectors, 0 rejected; 293 structural queries; k=10.
- **Measured comparison** (ALL, recall@10 / nDCG@10 / MRR):

  | Mode | recall@10 | nDCG@10 | MRR |
  |---|---|---|---|
  | vector-only | 0.450 | 0.491 | 0.556 |
  | rank-fusion (rrf-v1, exploratory) | 0.853 | 0.849 | 0.920 |

- Paired difference, rank-fusion − vector-only: recall@10 +0.403 [0.363, 0.446].
- **The oracle's share of that gain:** rank-fusion fuses the graph-only (oracle) list with the vector list. Measured: rank-fusion never beats graph-only on any type or metric (graph-only − rank-fusion ≥ 0 everywhere, `e_paired.csv`). On `community_of_researcher` it equals the oracle (recall@10 1.000 vs vector-only 0.075). This design cannot isolate any gain that comes from fusion itself.
- **Latency is not like-for-like.** rank-fusion takes ≈123 ms against vector-only's ≈1,090 ms because it reuses the cached query embedding; it also serves 50 hits against vector-only's 10.
- **Ceiling, not evidence:** graph-only scores 0.949 / 1.000 / 1.000, because the labels and the retriever share rules.
- **NOT EVALUATED:** runtime fused, human labels, and the collaboration-path index (0 vectors).
- **Cost (spend ledger):** retrieval USD 0.00396624, of which the pilot is 0.00006602 and the full run 0.00390022. Ledger total USD 0.13159363 of the USD 0.50 cap. The QueryVectors charge is a deliberate upper bound.

**Group 5 detail:**
- v3 n10000: 711 s in total (ER 169 s, Spark 522 s).
- n100000 v3: 8g OOM at 426 s; 12g HEAP-SENSITIVITY run OOM at 744 s; two 20g attempts stopped by the human for host memory, so there is no 20g data.
- SF-1 is supported by inference; SF-2 is untested; SF-3 is confirmed beyond 12 GB.
- Scale-in is NOT MEASURED and query load is NOT EVALUATED.

**Group 7 detail:**
- Three failed `sbt check` runs, all repaired: cs3 (contract pins), and cs4 and cs4-r2 (QuerySpec 504, FRAGILE, test-only fix).
- The SSO-classpath incident is fixed, and raw evidence is now byte-exact.
- The human's commit message for `a4d8d71` records "sbt check green 2026-11-29". That is the human's record and is not frozen. Whether `.ops/sbt-check-p16cs6.log` is that run or a later one is not established. Freezing it is open item 2.

## Factory notes for this phase (orchestrator's own record)

- **N-a: crossModuleTests not run before review.** The human recorded that the change set was approved after per-module tests only. The cause was the orchestrator's work orders, which asked for per-module gates only. From P16-V2-S4 onward, every owner ran `crossModuleTests` before reporting.
- **N-b: orphaned JVMs.** Agents ran sbt as background commands with time limits. When a limit killed the shell, the sbt JVM survived and held the sbt boot lock, which blocked later agents. This happened three times. The human stopped the stale processes (PIDs 41680 and 9720, then 40236 and 36716; the orchestrator recorded these from `tasklist`), then ran the gates in the foreground.
- **N-c: git worktree refused for agents.** `git worktree add` to a scratch directory is refused by `guard-dangerous.sh` (`constitutional-file-write`). Bisecting by running the build is therefore human-only.
- **Orchestrator errors caught:**
  - The orchestrator relayed a false documentation-engineer claim that the decision-5 note "had never been written" (caught in review-11).
  - It guessed that the running vector load wrote AWS SDK DEBUG lines; it had not (caught in review-16).
  - It recorded A-5 as pending after the human's commit recorded it ratified.
  - It left the review-14 and review-16 findings out of the deferral list and claimed in review-15 that review-14 was included (review-17 finding 1, now corrected).

## Deviations from the original Phase 16 plan and the constitution (disclosed)

1. **The 200-pair gold set target was not met.** GOLD-SET-V2 (220 real pairs) was not labelled, by human decision. Real-data precision/recall is NOT MEASURED. GOLD-SET-V1 has 168 synthetic pairs.
2. **The benchmark is 28 of the 30 target questions.** The G4 spike ran 15 of those 28, and no human ratings were collected (G4 FINAL as-is).
3. **Runtime fused retrieval was NOT EVALUATED.** rank-fusion (rrf-v1) is the evaluated fused method and is exploratory.
4. **There is no integrated real-data run at n100000.** ER v3 ran out of memory at 8g and at 12g (HEAP-SENSITIVITY). Distributed ER is out of scope by human decision.
5. **Production code changed during the evaluation phase.** The original Phase 16 prompt said "NO production code changes". Each change was human-ordered and reviewed:
   - entity resolution: er-policy-v3 and streaming ErIo;
   - storage: spend ledger, quota lock, laptop vector loader, cause-chain redaction;
   - rag: offline retriever ports and API;
   - services: offline entry point;
   - build: AWS SDK sso/ssooidc Runtime dependencies.
6. **Tests were not run before review.** crossModuleTests was not run before one change set was approved (N-a). The human's `sbt check` failed three times (cs3, cs4, cs4-r2), and all three were repaired.
7. **The G3 run recorded a commit that did not contain all of its code.** The run's `run-meta` records commit `a4d8d7177e47d49d75851a0a2dfaf011d97b935f`. At that moment the harness changes (`experiments/E/tools/run_retrieval.py`, `retrieval_contract.py`), the bridge changes (`modules/rag/tools/offline_retriever_bridge.py`) and the new `modules/rag/tools/logback-stderr.xml` were **uncommitted**.
   - The Scala sources the retriever used are unchanged since `a4d8d71`.
   - The uncommitted files are pinned in two ways:
     - their sha256 values and mtimes, frozen in `experiments/E/raw/CODE-HASHES-POST-RUN-20261130/`. Every file's mtime is before the run start: the latest is 01:15:04Z, against a run start of 01:52:31Z.
     - the human's commit that follows this draft.
   - The hashes were taken after the run, so they support but cannot prove that these files are identical to the code that ran.
   - The runner records only HEAD, with no dirty flag. That code change is deferred (review-17 finding 9).
8. **The AWS profile is not least-privilege.** The laptop load and retrieval used the admin SSO profile `scholarchain` (human decision; `docs/limitations.md` §10).
9. **Spend uses unverified list prices** (`LoadPricing.RecordedUnverified`). No Cost Explorer reading was taken for the laptop run. The human's reported figures differ from the ledger by about USD 0.000001 (rounding).
10. **Original evidence is kept locally only.** The un-redacted spend ledger, the loader ledger and the driver outputs exist only in `.ops/`, which is not committed. The committed copies are redacted and covered by SHA256SUMS. The profile name `scholarchain` (an identifier, not a secret) remains in the Experiment E `run-meta.json` files, in `VECTOR-LOAD-v2/summary.json`, and in both vector-load driver outputs.
11. **Agents rewrote over-blocked commands into permitted forms; no guard was bypassed.** Over-blocks were reported. Examples: `git worktree add`, `unzip -l`, and `$(cat …)` substitution were refused.
12. **The A-4 and A-5 status text is out of date.** The human ratified A-4 (quoted above) and recorded A-5 as ratified in `0833beb`. `docs/agents.md` still calls both "proposed". Updating that text is factory-engineer work, done only on the human's instruction (a constitutional file).
13. **Idle cloud resources remain, by human decision.** The human's words: "S3 Vectors: keep the 9,862 vectors until grading; add them to the post-grading cleanup list." The vectors accrue about USD 0.003 per month by the ledger estimate. infra-engineer is adding them to `scripts/cleanup-inventory.md` (P16-V2-I2).

## Open items and decisions for the human

1. **Review-17 repairs (DOCS/EVAL): done. There was no re-review; the human's rule asked for one pass.**
   - **documentation-engineer (P16-V2-D7):** fixed findings 2, 3 (evaluation part), 4, 5, 6, 7, 11, 12, 13, 16 and 17 in `docs/evaluation.md`. The link check found 0 broken links.
   - **experiment-engineer (P16-V2-X9):** froze post-run code hashes and mtimes in `experiments/E/raw/CODE-HASHES-POST-RUN-20261130/` (SHA256SUMS 8/8).
     - Q1 answer: none of the six G3 code files has an mtime after the run start. The latest is 01:15:04Z, against a run start of 01:52:31Z. That is necessary but not sufficient to show they are unchanged.
     - The Scala sources are unchanged since `a4d8d71`.
     - The Python harness and bridge files and `logback-stderr.xml` are pinned by no commit until the human commits them.
2. **G7: done (P16-V2-X10).** The human states: ".ops/sbt-check-p16cs6.log IS the green 2026-11-29 run (completed 16:30:56 local, marker FRESH)".
   - The run is frozen as `experiments/eval/g7-v3/`, with **GREEN: 5,904 tests, 0 failed, 0 aborted suites, 1 canceled**. The log's final line reads "completed Nov 29, 2026, 4:30:56 PM", and `markTestRun` wrote the marker.
   - The full log is pinned by sha256 `d8140ced…`.
   - `verify-tests-ran.sh --check` reported FRESH at freeze time.
   - g7-v2 is unchanged. Its PENDING field is superseded.
   - `docs/evaluation.md` §8.2 still says the run is "not frozen". That text was not updated, because no doc edit was requested for this item.
3. **`docs/agents.md` A-4/A-5 status text.** The human instructed: "record A-4 and A-5 as RATIFIED (A-4 ratified 2026-11-25 with the restart that followed; A-5 ratified in commit 0833beb on 2026-11-25)". **Done (P16-V2-F2).** factory-engineer updated `docs/agents.md`, `.claude/agents/experiment-engineer.md` and `.claude/agents/entity-resolution-engineer.md`: status wording only, 3 files, +17 −15.
   - No figure, owner, tool, hook, setting or permission changed. A-2 stays "proposed".
   - Checks: `validate-agent-files.sh` passes (4 existing MCP-pinning warnings), `guard-selftest.sh` 537/0, JSON parses, `bash -n` passes.
   - This is a constitutional text change. Under escalation rule 1 it takes authority after the human ratifies it and the session restarts.
   - **A-4's open questions were resolved by the human (2026-11-29), verbatim:** "A-4 open questions resolved: hard ceiling USD 30.06 gross with no separate lower stop; no new AWS spend after 2026-11-30 except idle storage of the retained data tier until full cleanup; any AWS session other than the final run (and the laptop vector activity capped at USD 0.50) requires fresh instructor approval."
   - **Recorded in `docs/agents.md` (P16-V2-F3).** The decision is quoted verbatim in the A-4 section and in escalation rule 6. It is also added to the approval list:
     - any AWS cost after 2026-11-30 other than idle storage of the retained data tier;
     - any AWS session other than the final run and the USD 0.50 laptop vector activity.
   - These changes only tighten the rules. The USD 18 pause point and the other gates are unchanged.
   - Checks: the validator passes (4 existing MCP-pinning warnings), and guard-selftest gives 537/0.
   - Rule (b) has no mechanical enforcement: no hook checks the date.
   - The text takes authority after ratification and a session restart.
4. **Commit the working tree** (deviation 7).
5. **S3 Vectors:** keep them until grading, then clean up (deviation 13; human decision).
5a. **Services logging.** The services image has no logging configuration, so it sends DEBUG logs to stdout and on to CloudWatch. Fix it before any redeploy. The human ordered a limitations entry for it (P16-V2-D8), and it is tracked in `deferred-to-phase-17.md`. It is recorded here as an open item, not as a 14th deviation, because the ratification statement covers 13 deviations.
6. **Deferred to Phase 17:** see `deferred-to-phase-17.md`. It now includes the review-14, review-16 and review-17 CODE findings. Note review-16 #3: services logs DEBUG to stdout/CloudWatch, with a possible critical (Q4). Fix it before any redeploy.

## Human ratification

Ratified by Ahmad Nadeem on 2026-11-29. Reviewed: G1–G7 results, the 13 disclosed deviations, review-17 and its repairs (not re-reviewed; acceptable because they are documentation-only). Accepted with these limitations: real-data ER precision/recall not measured (GOLD-SET-V2 unlabelled); runtime fused retrieval not evaluated; graph-only scores are a ceiling; G4 answer quality from the fixture spike only; scale-in not measured; integrated real-data run at n10000 (SF-3). Code findings deferred to Phase 17 per deferred-to-phase-17.md.
