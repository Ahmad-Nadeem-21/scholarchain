# ScholarChain known limitations and bounded capabilities

Author: documentation-engineer, from repository state read on 2026-11-12 (Phase 15 change set 2, work order docs-c2). No AWS call, no build and no test run was made for this file: every statement below comes from reading the cited source or decision text. The statements are not live-run results. Paths are relative to the repository root.

Update 2026-11-23 (Phase 15 close, work order D): sections 9 and 11 were updated and sections 14 to 20 were added from the Phase 15 results (`reports/phase-15-results.md`). The same no-AWS-call rule applies, and the result tables are linked to their raw files. Evidence classes for Phases 4, 6 and 8: `docs/evidence-classes.md`.

This file is new. `docs/integration-contract.md` is the approved infrastructure and configuration contract and has no query-contract section that fits a limitations list, so the limitations live here and the contract links to this file.

## 1. Mixed-researcher questions are refused (Phase 15 D-03 decision 4)

Status: accepted by the human as a known limitation, on the condition that the refusal is a typed abstention with a reason code (`docs/agent-runs/phase-15/decisions.md`, D-03 "DECISIONS ON THE CHANGE SET 1 REPORT", item 4). The benchmark questions must not depend on it (same item).

### What happens

A question that needs different researchers for different operations, for example "What is the largest team of Alice, and which component is Bob in?", is refused by the query planner. It ends as an abstention, not an answer, and no synthesis model call is made.

### The exact codes

- Internal rejection reason: `PLAN_INVALID` (`RejectionCode.PlanInvalid`, `modules/rag/src/main/scala/scholarchain/rag/plan/PlannerOutput.scala:29`). The rule fires in `PlannerOutput.deriveTargets` (`PlannerOutput.scala:132-153`; the condition is `nameOps.size >= 2 && names.size >= 2 && !nameOps.forall(WholeListOperations.contains)` at `:148-150`, with the message "researcherNames cannot serve ... (one name list for several operations)" at `:151-152`). `PLAN_INVALID` is a rejection inside the planner: the planner may retry with a notice up to the configured attempt limit (`QueryPlannerAgent.scala:185-197`).
- Abstention reason code the caller sees: `PLANNER_OUTPUT_REJECTED`. When every allowed attempt is refused, the planner returns `PlannerFailure.OutputRejected` whose `code` is `"PLANNER_OUTPUT_REJECTED"` (`modules/rag/src/main/scala/scholarchain/rag/plan/QueryPlannerAgent.scala:73-79`). `QueryPipeline.execute` turns a planner failure into an early abstention with `failure.code` as the reason code and the text "The question could not be turned into a supported plan." (`modules/rag/src/main/scala/scholarchain/rag/pipeline/QueryPipeline.scala:403-414`). The `PLAN_INVALID` detail is not the abstention reason code.
- Evidence that this is the observed behaviour at the pipeline level (a test, not a live run): `modules/rag/src/test/scala/scholarchain/rag/pipeline/QueryPipelineSpec.scala:311-327` asserts `reasonCode == "PLANNER_OUTPUT_REJECTED"` and `synthLlm.calls == 0` for a MAXIMUM_TEAM_SIZE plus COMPONENT_LOOKUP question over two different names. That test uses a scripted planner reply (FIXTURE). Whether a live model produces the same plan for a real question was not verified here.

### Why

The planner output schema `query-planner-output-v2` is flat, with one shared `researcherNames` list for the whole plan (`prompts/schemas/query-planner-output-v2.schema.json:9,33`; the schema description says every operation that takes names uses `researcherNames`). Flattening was the D-07 change for Amazon Nova, so that the model has no array of objects to emit (the schema description says so; decision D-07, `docs/agent-runs/phase-15/decisions.md:35`; proposal `docs/agent-runs/phase-14/proposal-01-flatten-llm-schemas.md`). With one list, the plan cannot say that operation X is about name A and operation Y about name B, so the code refuses instead of guessing (`PlannerOutput.scala:113-118`: "each a refusal and never a guess").

Name-taking operations are SHORTEST_PATH, COMMUNITY_COMPARISON, DIRECT_COAUTHORS, COMPONENT_LOOKUP, MAXIMUM_TEAM_SIZE and TEMPORAL_COMPARISON (`PlannerOutput.scala:84-91`). Two or more of them may share a list of two or more names only when all of them are about the list as a whole: SHORTEST_PATH and COMMUNITY_COMPARISON (`PlannerOutput.scala:96-97`).

### What to ask instead

- Ask one researcher or one group at a time. Several operations over a single name are accepted (the rule applies only when there are two or more names and two or more name-taking operations that are not whole-list operations).
- Put different researchers in separate questions, for example "What is the largest team of Alice between 2015 and 2019?" and then "Which component is Bob in between 2015 and 2019?".
- Pair and group questions (shortest path between A and B, community comparison of A and B) remain valid in one question.
- Ranking questions have no researcher names: for example the spec's representative query (top 10 by distinct coauthors in a topic since 2015, with team size and bridge metrics). Decision 4 assigns a test for this plan to test-engineer; whether that test exists was not checked by this file.

## 2. Temporal comparison claims cover BRIDGE and K_CORE

A temporal claim states the change of one stored per-window metric for one researcher between two windows. The synthesis output schema `answer-synthesis-output-v3` has a `temporalClaims` array (`prompts/schemas/answer-synthesis-output-v3.schema.json:466`) whose required fields are `evidenceIds`, `researcherId`, `metric`, `window`, `baseWindow` and `value` (`:472-479`). The `metric` enum is `PUBLICATION_COUNT`, `DISTINCT_COAUTHOR_COUNT`, `TOTAL_COAUTHOR_OCCURRENCES`, `AVERAGE_COAUTHORS_PER_PAPER`, `MAXIMUM_COAUTHORS_ON_ONE_PAPER`, `WEIGHTED_DEGREE`, `BRIDGE` and `K_CORE` (`:499-509`).

`ClaimVerifier.temporalCheck` (`modules/rag/src/main/scala/scholarchain/rag/verify/ClaimVerifier.scala:386-`) accepts the same eight metrics (`:394-404`; the BRIDGE and K_CORE entries carry the comment "stored per researcher and window in the Structure group (decision D-02)", `:401-403`). Rules it enforces, as read from the code:

- Exactly one researcher per claim; any other metric or more than one researcher is `DECLARATION_INCONSISTENT` (`:394-405`).
- The stored `GRAPH_METRIC` evidence must hold the metric for exactly two windows of that researcher, otherwise `TEMPORAL_NEEDS_TWO_WINDOWS` (`:410-411`).
- The declared `baseWindow` and `window` must equal the earlier and later stored windows, otherwise `WINDOW_MISMATCH` (`:416-424`).
- The difference is computed by code from the two stored values, and the declared `value` is compared at the fixed precision of the metric, otherwise `VALUE_MISMATCH` (`:426-434`). The model never supplies a metric value that code does not check.

Not verified here: that real-data runs produce two stored windows of BRIDGE or K_CORE for a researcher. This is a statement about what the schema and verifier accept, not a measured result (neither FIXTURE nor REAL-DATA evidence was read for it).

## 3. "Since Y" (open-start period) is resolved by code to a served window (Phase 15 change set 2)

Source: `docs/agent-runs/phase-15/agent-report-40-rag-r6.md` and the code cited. Results label (M5): FIXTURE. The behaviour is tested with scripted planner replies and fake graph ports (rag/test 781 of 781 in report 40), not on a live model or real data.

What happens: a question that gives a start year and no end ("since 2015", "from 2015", "2015 onwards") is planned by the model with the window `Y-9999`. The value 9999 is a marker and is never stored (`modules/rag/src/main/scala/scholarchain/rag/plan/PlannerOutput.scala:77-80`). Code replaces it with the largest end year among the served windows that end in or after Y (`PlannerOutput.scala:339`; `resolveOpen` at `:312-349`).

Rules, as read from the code:

- Strict grounding: the start year must be in the question and the question must hold an open-start cue with no end year (`PlannerOutput.scala:325-337`). Otherwise the plan is refused with `YEAR_NOT_IN_QUESTION`. A model-written end year such as "2015-2026" is still refused for a "since" question; only the code-resolved end is exempt (report 40).
- No served window ends in or after Y: the plan is refused with `PLAN_INVALID` (`PlannerOutput.scala:340-345`).
- The resolved window must itself be a served window. If the run serves only split windows (for example 2015-2019 and 2020-2026), the resolved window 2015-2026 is not served, and retrieval returns the typed `NotServed` abstention instead of an answer (`modules/rag/src/main/scala/scholarchain/rag/graph/CollaborationMetricsAgent.scala:74-75`; `DeterministicRetrieval.scala:85`). Mapping an open period onto several served windows is not built (report 40, Risks).
- The answer carries a system statement with code `OPEN_WINDOW_RESOLVED` (`modules/rag/src/main/scala/scholarchain/rag/answer/Abstentions.scala:248`, text built at `:262-275`). It says that the user gave a start year only, names the window that was used, and says its end year is the end of the latest served window and not a year the user gave. It cites graph evidence items of that window.
- A caller of `QueryPlannerAgent.plan` that does not pass the served windows refuses "since Y" with `PLAN_INVALID`; only `QueryPipeline` passes them (report 40).
- The small model must write `Y-9999`; otherwise the reply is refused and retried (report 40, Risks).

## 4. One result limit is shared by all ranking operations (Phase 15 change set 2)

Source: report 40 and `modules/rag/src/main/scala/scholarchain/rag/plan/PlannerOutput.scala:136-172`. Label: FIXTURE.

The plan has one `resultLimit`. It applies jointly to every ranking operation (`RESEARCHER_RANKING` and `BRIDGE_RANKING`): each ranking gets the same limit (`:138-142`). The plan is refused with `PLAN_INVALID` when a limit is given but no operation takes a limit (`:163-165`), and when the limit would have to serve `DIRECT_COAUTHORS` together with a ranking operation, because one number cannot count both kinds of rows (`:166-172`). The earlier "exactly one limit-taking operation" rule no longer applies (report 40, test replaced in `PlannerOutputDecodeSpec`). The mixed-researcher refusal of section 1 is unchanged.

Consequence for the spec's representative query (top 10 by distinct coauthors with team size and bridge metrics): report 40 records a fixture test in which both rankings get limit 10 and the answer has 7 verified claims. That is a scripted test, not a live run. Section 1 above says that whether a test for this plan exists was not checked when that section was written; report 40 names `RepresentativeQueryRagSpec` (17 tests) for it.

## 5. Bedrock (LLM) adjudication is off in entity resolution (Phase 15 D-01 decision 6)

Source: `modules/entity-resolution/README.md:8-14` and `docs/agent-runs/phase-15/agent-report-32-er-e1.md`.

In the bounded pipeline run, `ErCli.resolver` builds the adjudicator with no model client, adjudication disabled and a zero budget, so entity resolution makes no model call. Pairs whose score falls in the LLM band stay `unresolved` with reason code `llm-disabled` and are never guessed. Unresolved rates reported for that run are therefore an upper bound on what adjudication could resolve. The adjudication code, its strict accept/reject/abstain JSON schema and its cache exist and are unit-tested against a fake client only (README:12-14). The IAM grant for adjudication on EMR is also off by default (`docs/integration-contract.md` section 7.4).

## 6. Dataset manifest strict validation does not yet pass (Phase 15 D-15 decision 1)

Source: `docs/agent-runs/phase-15/decisions.md` (D-15, decision 1) and `docs/agent-runs/phase-15/agent-report-79-dataset-d7.md`. Results label (M5): REAL-DATA for the validator outcome as reported in report 79; this file did not rerun the validator.

What is known: `datasets/dataset-manifest.yaml` passes `validate-datasets.sh`, but `validate-datasets.sh --strict` fails on UNVERIFIED and PENDING markers. Report 79 recorded 70 markers (UNVERIFIED=65, PENDING=5). The 65 UNVERIFIED markers are primary-source facts that nobody has read yet: upstream schema versions, documentation URLs, ORCID attribution terms, dblp release cadence and incremental feed, and uncompressed sizes (plus the rest of the Semantic Scholar entry, per report 79). One PENDING marker is the journals/corr share in the full DBLP dump (`dblp.subset_rule.exclusions[1].evidence`), which needs a long CPU-heavy count over the dump. The other 4 PENDING markers sit under `semantic_scholar`, which D-15 decision 1 has dataset-engineer mark "not selected (D-01 decision 2)" as a text-only change. The final count after that change was not verified here.

Status: required Phase 17 task (dataset-engineer). Listed here until done.

Impact on Phase 15 results: none known. The pipeline reads only the uploaded, checksum-verified keys (decision D-15; not independently checked by this file).

## 7. ORCID request count is not broken down (Phase 15 D-15 decision 2)

Source: `docs/agent-runs/phase-15/decisions.md` (D-15, decision 2).

The ORCID enrichment made 79,707 requests for 20,000 iDs. The human decided to record that figure as is. The provenance does not split the requests by outcome (retries versus record sections), so the figure cannot be explained further from the provenance alone.

Status: Phase 17 backlog item: add a per-outcome request breakdown (retries versus sections) to the provenance.

## 8. AWS account ID appears in experiment manifests (Phase 15 D-18 decision 7)

Source: `docs/agent-runs/phase-15/decisions.md` (D-18, item 7), `experiments/exp-a-emr/exp-a-emr.manifest` and `experiments/exp-a-smoke/exp-a-smoke.manifest`.

The bucket names `scholarchain-dev-raw-<account>` and `scholarchain-dev-bounded-curated-<account>` carry the AWS account ID written in full in the two manifests above, and in no other tracked file by this decision. The human allowed this (D-18, item 7) for these reasons: the repository is private, the manifests are run evidence and must match the executed commands exactly, and an account ID is an identifier, not a credential. This file does not repeat the ID.

Status: required Phase 17 check that no other tracked source file hardcodes the account ID (owner documentation-engineer, with code-reviewer). Not yet performed.

Impact on Phase 15 results: none.

## 9. Integrated real-data run reduced to 10k works (Phase 15 D-22 decision 1)

Source: `docs/agent-runs/phase-15/decisions.md` (D-22, decision 1, and the orchestrator note under it), `docs/agent-runs/phase-15/agent-report-97-exp-x14.md`, and `docs/incidents/2026-11-18-s1-partial-stack-left-running.md`.

What is reduced: the Phase 15 integrated run (EMR Hadoop, entity resolution and Spark; Neptune load; priority vectors; smoke test; minimal elasticity and failure experiments) uses the `dblp-subset-v1` `n10000` subset, which has 10,000 works. The instructor-approved target was about 100,000 works.

Why: after incident 15-INC-01 the actual AWS cost left about USD 3.5 for one session. Option (b) (`n10000` plus `n100000` through EMR) was projected at USD 3.81 to USD 4.42 in agent-report-97, above the human's USD 3.20 threshold. The orchestrator note under D-22 records that decision 1 resolves to option (a), projected at USD 3.06 (corrected from USD 2.97, an arithmetic slip, in `docs/agent-runs/phase-15/agent-report-99-exp-x15.md`, "Cost" paragraph; still within the USD 3.20 threshold, D-22 unchanged). The human states that the instructor allowed further reductions on this basis (D-22, decision 1). This file cites that as the human's statement and has not verified it independently.

Impact:

- No run of 100,000 or more works goes through Hadoop or Spark. (Outcome, 2026-11-23: confirmed. The local n100000 run is prepared and not run, section 17.)
- There is no multi-size scaling comparison.
- Experiment B is not run.
- Experiments D and E are not run (current plan, D-27 to D-32).
- Experiments C and F were conditional on the USD 2.00 session cap (D-30). Outcome: NOT RUN (section 17).

Mitigations (as planned in D-22 and report 97; not measured results until the run reports exist):

- A real distributed EMR run with about 6 mappers (1 MiB split size, D-22 decision 2).
- Real data in Neptune and S3 Vectors.
- The D-22 plan for one scale-out and scale-in, and one failure and recovery, is superseded by the current plan above (D and E not run, C and F conditional).

Status: accepted limitation for Phase 15.

Outcome of the mitigations (2026-11-23, `reports/phase-15-results.md`): the EMR Hadoop step ran on real n10000 (REAL-DATA (EMR)); real data did **not** reach Neptune or S3 Vectors in the final run, because the pipeline stopped at the ER step (section 14). Scale and instructor basis: `reports/phase-15-results.md` section 2. The only instructor text in the repository for the 100k target is the reply at `docs/agent-runs/phase-15/decisions.md:15-22`, which accepts a 100k target and allows "further cuts only if justified by measured cost or execution constraints". The 10k reduction itself rests on the human's statement in D-22 decision 1.

Correction (D-26, 2026-11-21): the "USD 3.5 left" and the USD 3.06 to USD 4.42 projections above were in-session estimates made before billing had caught up. Cost Explorer later showed the project total above the USD 25 limit. See section 11. The history above is kept as written.

## 10. No least-privilege operator role for experiment execution (Phase 15 D-24)

Source: `docs/agent-runs/phase-15/decisions.md` (D-24, "Profile: CONFIRMED").

The experiment-execution steps that start Step Functions executions or write run under the human's admin SSO profile (`scholarchain`), as in Phase 14, because no dedicated application or operator role exists. The four least-privilege profiles are plan, apply, ops-read and cleanup. The steps are: `scripts/run-experiment.sh` for the EMR phase and the smoke run, the priority-list S3 reads and puts, `scripts/run-bounded-pipeline.sh` start-loaders, the C enqueue, the F poison message and ECS task stop, the D load, and stop-execution (D-24 names S6, S8, S9, S12, S13 and stop-execution).

Phase 16 v2 cross-reference (stated by the human, review-08 decision 4): the laptop vector load and retrieval also use the admin SSO profile `scholarchain`, which is not least-privilege. The human calls this an existing disclosed limitation, and it is the one recorded in this section.

Status: Phase 17 limitation. Owner for a future operator role: infra-engineer. A new role is a security change and needs human approval (escalation rule 3 in `docs/agents.md`).

Impact: no effect on results. A broader credential than necessary is used for those steps, by the human only. Agents make no AWS calls.

## 11. Project budget exceeded through billing lag (Phase 15 D-26)

Source: `docs/agent-runs/phase-15/decisions.md` (D-26, human message of 2026-11-21, quoted as the human's figures; this file did not query Cost Explorer) and the incident reports in `docs/incidents/` (15-INC-01: `docs/incidents/2026-11-18-s1-partial-stack-left-running.md`; 15-INC-02: `docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md`, whose Part B covers the budget overrun; Part B is OPEN per D-40 item 6, see Status below).

What the human reported from Cost Explorer for 1 to 21 November, by record type: Usage 25.4119 and Credit -25.4119. With 1.28 for September and October, gross project usage is about USD 26.7. That is above the USD 25 project limit (amendment A-3). Credits are about USD 26.7, so out-of-pocket cost is USD 0.

Why earlier figures were low: the in-session cost estimates (including the remaining-budget figures in section 9) were made while AWS billing lagged, so they understated actual usage.

Consequence at D-26: no further AWS sessions until the instructor replied. Agents make read-only calls only, and none at all for this documentation work.

Update: the instructor approved one final run on 2026-11-21 (D-27; `docs/agent-runs/phase-15/instructor-approval-2026-11-21.md`), up to USD 3 additional. Baseline gross usage is 27.06 at 2026-11-22 00:42 CST (D-29). The ceiling is 30.06 gross including idle cost through Nov 30 (D-32). The session cap is USD 2.00 (D-30).

Final run (2026-11-22/23), as recorded by the human: "Nov23 usage 1.0038 = credit; session ~1.00 (cap 2.00); gross ~28.2 (ceiling 30.06); out-of-pocket 0" (`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/timeline.txt` line 14, 2026-11-23T21:27:37Z). This is a human timeline note, **not a billing export**. Billing lags, so the figure may rise, and the idle cost to Nov 30 is an estimate. The exact final figure is UNKNOWN until the human reads Cost Explorer. Full table: `reports/phase-15-results.md` section 9.

Status: **15-INC-02 Part B is OPEN** (D-40 item 6: close only if the preventive control is in the repository with a test). The only named preventive control, P3 (pre-session billed-usage check with a lag allowance), exists only as a human procedure in `experiments/S1/run-sheet.md:110-113`, with no implementation and no test. Adjacent controls exist and are tested but are not the named control: the run cost guard (`scripts/run-bounded-pipeline.sh:105`, `:416`; tested at `scripts/tests/run-fixtures.sh:850-858`) and AWS Budgets (`infra/terraform/modules/foundation/main.tf:27-49`; `infra/terraform/modules/foundation/tests/budget.tftest.hcl`). Source: "Part B close check (D-40 item 6)" in `docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md`. What would close it: a mechanical pre-session budget gate plus a test (owner infra-engineer; design is a human decision).

## 12. Optional Spark inputs and empty path summaries (Phase 15 D-32 item 3)

Source: `docs/agent-runs/phase-15/decisions.md` (D-32, item 3).

Optional Spark inputs: only oversize-teams is treated as optional. If Hadoop source-normalize writes no `venues/`, `institutions/` or `topics/` directory (a size with no OpenAlex matches), the Spark run fails on the missing required input. `n10000` has all of them. Hardening is deferred and recorded as a known limitation (D-32).

Collaboration-path summaries are 0 because `pathQueries` is empty (D-32 item 3). Path evidence comes from the API's Neptune path query.

Status: known limitation, hardening out of scope.

## 13. Topic-restricted ranking is not supported (Phase 15 D-34 item 3)

Source: `docs/agent-runs/phase-15/decisions.md` (D-34, item 3); evidence `docs/agent-runs/phase-15/agent-report-109-spark-s7.md`.

The query planner's `TOPIC_FILTER` is semantic context only. It never changes a graph metric or a path (`modules/rag/src/main/scala/scholarchain/rag/plan/QueryPlannerAgent.scala:373`, where TopicFilter operations are separated out; the `PlannedQuery` doc at lines 36-38). A question such as "top researchers by distinct coauthors in a topic" therefore returns the global ranking for the window, with the topic used only as semantic context.

Status: known limitation, not planned.

## 14. The final EMR run stopped at the ER step (Phase 15 D-38, incident 15-INC-03)

Source: `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md` sections 3, 5 and 6; `docs/incidents/15-INC-03.md`.

- Hadoop step `hadoop-n10000`: COMPLETED on real n10000 (928 s, six jobs). REAL-DATA (EMR).
- ER step `er-n10000`: FAILED after 8.2 s with `UnsupportedClassVersionError` (class file 61 versus the PATH default `java`, Java 8 per the human's diagnosis).
- Spark, the Neptune, DynamoDB and S3 Vectors loaders, and the AWS query demo did **not run**. No ER output and no Spark output exists for that execution. There is no real-data AWS answer with evidence IDs.
- Teardown: 158 destroyed. The 168 `UNEXPECTED` lines in `cleanup-report.txt` are, per D-38, stale tagging-index entries; the human's direct-check outputs are not frozen with the evidence.
- The ER launcher fix (`infra/terraform/modules/emr/files/er-step.sh`) is **fixed, not re-validated on EMR**. No EMR re-check is approved (D-40 item 3); follow-up F5 (`variables.tf:74` description) is DONE in the working tree (`docs/incidents/15-INC-03.md`). Fixture evidence, as reported by the orchestrator and infra-engineer: the full `scripts/tests/run-fixtures.sh` suite has never completed end to end. The head gave 1401 PASS / 0 FAIL in two runs that stopped after `archive-upload-key-prefix` (line 2300; time limit and memory-pressure reaping; the next case was shown not to hang). A trimmed tail copy (lines 2301 to the end, including the whole er-step section after the n4 repair) gave `passed=431 failed=0`, exit 0, with 38 er-step cases. The diff of `run-fixtures.sh` is additions only, from line 2401. Coverage is partitioned, not one run. The full end-to-end run (F2) is OPEN.

Status: open limitation. Evidence classes for Phases 4, 6 and 8: `docs/evidence-classes.md` (Spark has no REAL-DATA (EMR) evidence; the loaders and vectors have none either).

## 15. Elasticity gate "one scale-out and one scale-in" is only partly met (Phase 15 D-38)

Source: `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md` sections 4 and 9; plot `capacity-over-time.png` in the same directory; `reports/phase-15-results.md` section 5.

- Scale-out MEASURED: `CoreNodesRunning` 2 to 3 at 23:40 and 4 at 23:41 (UTC-6), `CoreNodesRequested` 2 to 4 at 23:37, `ContainerPending` peak 208 at 23:36 (6 and 8 at 23:34 and 23:35 first).
- Scale-in NOT measured: `CoreNodesRunning` stayed 4 until termination. Only the requested count fell (23:50). Termination was initiated 23:52:56.570 and the cluster ended 23:55:13.924 (-06:00); the human's "23:53" is the minute of initiation.
- Execution duration, both values with definitions (D-40 item 2): 1661.6 s = Step Functions execution duration (startDate to stopDate, `pipeline-evidence.env`); 1679 s = run-experiment polling elapsed (human-stated definition, D-40 item 2; `timeline.txt`).
- The scale-out was driven by the Hadoop MapReduce step, not Spark, on a failed run. One run, n10000, no fixed-size comparison, so no speed-up claim.

Status: PARTIALLY MET. No further run is approved.

## 16. exp-s2-scaling shows no scaling event (Phase 15, 2026-11-21 session)

Source: `experiments/exp-s2-scaling/runs/exp-s2-scaling-ee492b089463-20261121T074204Z/results.md`.

Label: REAL-DATA (AWS dev, ECS observation; no EMR data), observation only. A flat, no-load observation: 72 of 467 designed samples captured; api 1/1, embedding-worker 0/0, embedder 0/0 in all 72. No load reached the embedder because the pipeline failed at Hadoop that day (15-INC-02). It supports no ECS elasticity claim. The reason the collector stopped at 72 samples is UNKNOWN in the raw files. The final run did not run the collector.

Status: observation only.

## 17. Experiments B to F not run; n100000 Hadoop run, ER failed; Experiment E harness only (Phase 15 D-27, D-30, D-38, D-39)

Source: `experiments/phase-15-results.md`; `experiments/A/local-n100000/run-commands.md` and `comparison.md`; `experiments/E/manifest.yaml` (`offline.blocked`).

- Experiments B, C, D, E and F: NOT RUN. Reason: the budget limit under the instructor exception (D-27, D-30), and 15-INC-03 stopped the pipeline before the loaders, so no loaded stack existed. Manifests are not results.
- n100000 local run (REAL-DATA (LOCAL), explicitly not cloud elasticity): **run** after the Phase 15 close (commit `0777760`). Hadoop completed (CLI elapsed 132,682 ms at n10000 vs 1,777,025 ms at n100000, ratio 13.39). Entity resolution **failed** at n100000 (SF-1: `java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823`). Spark was **skipped** because ER failed. No 100k ER or Spark result exists. See [`evaluation.md`](evaluation.md) section 6 (group 5) and `experiments/eval/results/g5_perf/g5_perf_results.json`; raw: `experiments/A/local-n100000/raw/` (pointers P024 to P027 in `experiments/eval/raw/POINTERS.tsv`).
- A 100k integrated run (ER and Spark) needs the ER fix first. The earlier statement in this section that n100000 was "prepared, not run" and that its column was PENDING was stale after commit `0777760` and is replaced above.
- Experiment E offline variant: harness (`experiments/E/tools/offline_e.py`) and manifest only. Deferred to Phase 16 (D-40 item 5): laptop vector load plus new versioned relevance labels; the offline retrieval entry point goes to rag-engineer then.

Status: open. Evidence class of every Phase 15 run: `docs/evidence-classes.md`.

## 18. Gold set is 168 pairs and the benchmark is 28 questions in part 1 (Phase 15 close)

Source: `modules/entity-resolution/gold/labels/` (17 files, 168 lines in total, counted for this file); `docs/agent-runs/phase-15/decisions.md:15-17` (instructor accepted 168 instead of 200, conditional on explaining selection and discussing reliability); `tests/resources/phase9/benchmark-part1.json` (28 entries under `questions`).

- Gold set: 168 pairs against a 200-pair target. The Phase 5 record has 88 pairs in the hold-out (`docs/agent-runs/phase-05/gold-eval-addendum.md:63`).
- The 168 gold pairs were drawn from the synthetic Phase 4 sample (queue manifest snapshot `synthetic-sample`). They overlap the real-data `n10000` ER run in 0 of 168 pair IDs (the v2 probe found mention IDs 0 of 31, work IDs 0 of 14 and pairs 0 of 168 as pair endpoints in the decisions; `experiments/eval/raw/g1_er/real-n10000/gold-overlap-probe-v2.json`), so the gold set cannot score real-data decisions (`experiments/eval/results/g1_er/g1_er_tables.md`, "Real-data run" section).
- Benchmark: part 1 has 28 questions against the spec's "at least 30" (`docs/course-spec.md:465`). Part 2 (`benchmark-part2.json`) has 48 entries, of which 20 are T2-only `E01` to `E20`, while the Phase 9 gate recorded 43 (`docs/agent-runs/phase-09/human-gate.md:58`); the difference is UNKNOWN. Whether the combined benchmark meets 30 is the human's decision. Both are FIXTURE.

Status: the 30-question benchmark target is NOT MET in Phase 15 and is deferred to Phase 16 (D-40 item 4).

Decision of 2026-11-29 (Phase 16 v2, G1; human order, recorded in `docs/agent-runs/phase-16/review-report-15.md` and `docs/evaluation.md` section 2): GOLD-SET-V2 (220 real-data pairs, `experiments/gold-set-v2/`) was **not labelled, for lack of time**. Consequences:

- **Real-data precision and recall of entity resolution are NOT MEASURED.** The 168-pair gold set above is synthetic and overlaps the real `n10000` run in 0 pairs, so it cannot score real-data decisions.
- The 168-pair metrics are reported only as a **synthetic policy-logic check** for `er-policy-v2`. `er-policy-v3` is not evaluated on any gold set.
- Real-data results are **label-free statistics** (outcome shares, unresolved and conflict rates, v2 to v3 differences, duplicate-DOI counts), which describe what the policy decided and not whether it was right (`experiments/eval/g1-v2/results/g1_v2_tables.md`).
- The blind sheet stays in the repository for future labelling. The labels are human-owned (amendment A-5) and no agent writes them.
- The 30-question benchmark target is still NOT MET: group 4 is finalized as-is on 28 of the 30 target questions, with a spike that ran 15 of them and no human ratings (`docs/evaluation.md` section 5).

## 19. Phase 15 gate deviations (D-36) and manual actions

Source: `docs/agent-runs/phase-15/human-gate.md` lines 14-15; `docs/agent-runs/phase-15/decisions.md` D-36 and D-37; `reports/phase-15-results.md` section 10.

- Commit `c88028a` was made on a targeted gate (`scalafmtCheckAll` plus `sparkAnalytics/test`), not a full `sbt check`. The full `sbt check` was rerun afterwards and **passed** at 20:44 local (CST) on 2026-11-23, 3279 tests with 0 failed per the human's record ([D-42](agent-runs/phase-15/decisions.md)). `bash .claude/hooks/verify-tests-ran.sh --check` returns `FRESH`, exit 0 (marker `completed-utc` 2026-11-24T02:44:05Z). The D-36 targeted-gate deviation is therefore closed.
- `scripts/package.sh` was run with `--skip-check-gate` (`scripts/package.sh` lines 22, 90-91, 117-126).
- Manual actions disclosed by the human: formatting of `Inputs.scala` and `InputDigests.scala`; renaming the rehearsal helper scripts to `*.scala.txt`; regenerating the Spark smoke fixture (only `smoke-fixture/` changed, D-37).

Status: closed for the D-36 gate deviation (full `sbt check` passed 2026-11-23, D-42). The `--skip-check-gate` use and the manual actions above remain disclosed history.

## 20. Phase 15 incidents

| ID | Status on 2026-11-23 (from the incident pointer files) |
|---|---|
| 15-INC-01 (`docs/incidents/15-INC-01.md`) | RESOLVED for running resources. Open: stale tagging-API listings (recurred), P2 live proof, A-3 follow-up |
| 15-INC-02 (`docs/incidents/15-INC-02.md`) | Part A resolved by evidence. Part B: OPEN (D-40 item 6; control P3 is a human procedure only, no implementation or test; section 11) |
| 15-INC-03 (`docs/incidents/15-INC-03.md`) | FIXED, NOT RE-VALIDATED ON EMR (no EMR re-check approved, D-40 item 3). F5 DONE; F2 (full fixture run) open |

## 21. 14 DBLP works with only a `doi.ieeecomputersociety.org` DOI link have a null `doi` (Phase 16, human decision: recorded, not fixed)

Source: `docs/agent-runs/phase-16/m1-diagnosis.md`, section "Discrepancies between the reports" (hadoop-engineer P16-H1). The same file names `run:v1:640666acad851b6bff49e24cb06fa7b7` (10,104 canonical works) in its "Frequency" section. The counts below are copied from that file, which does not state which input produced the 14, 34 and 351 counts, so no run is claimed for them here. Code read for this section: `modules/hadoop/src/main/scala/scholarchain/hadoop/dblp/DblpNormalizer.scala`.

- What happens: `DoiLink` (line 37) matches only `doi.org` and `dx.doi.org` links. 14 DBLP works whose only DOI link is on `doi.ieeecomputersociety.org` do not match, so their `doi` stays null. Without a `doi` they get no `work-doi` blocking candidate (`work-doi` is the only WORK blocking family, per the diagnosis file), so they cannot be linked to Crossref or OpenAlex copies by DOI.
- Decision: the human chose to record this and not fix it. A fix would change work IDs and blocking.
- Different from two other groups of DBLP works with a null `doi`, both in that file:
  - 34 works with a doi.org link have multiple distinct DOIs. They are left null by design under `IDENTIFIER_CONFLICT` (`DblpNormalizer.scala:140-143`; the file ties them to the 68-conflicts counter).
  - 351 works have no `doi` field and never get a WORK candidate. The file calls this a coverage observation.
- The file states the 14-work gap is separate from M1 (the same-DOI split).

Status: open limitation, no fix planned. Pointer: [`evaluation.md`](evaluation.md) section 10, row 28.

## 22. The Titan embedding client lives in `storage`, not `rag` (pre-existing; review-07 question; human decision: recorded, not moved)

Sources: `CLAUDE.md` boundary rule 5; `docs/agent-runs/phase-16/review-report-07.md` (it lists the placement as unverified and as predating that change); `git log` for `modules/storage/src/main/scala/scholarchain/storage/modelcall/TitanTextEmbedder.scala`.

- Rule: `CLAUDE.md` boundary rule 5 says "LLM and embedding model calls live in `rag`", with one exception, bounded LLM adjudication inside `entityResolution`.
- Placement: `TitanTextEmbedder` (the Bedrock Titan embedding client) is in `modules/storage/.../modelcall/`.
- It predates Phase 16 v2. `git log` on that file shows three commits, the oldest `4dc046f` (2026-11-05, "Phase 12: real AWS adapters and services Main"), then `354b22a` (2026-11-09) and `0d07616` (2026-11-17, Phase 15 change set 2).
- Callers found by search of `src/main` under `modules/`:
  - `storage`: `AwsLoaderAdapters.scala:101` builds it. `EmbedderMain`, `VectorLoaderMain` and `LocalVectorLoadMain` obtain their embedder through `AwsLoaderAdapters`.
  - `services`: `wiring/AwsWiring.scala:160`.
  - `services`: the new, not yet committed `offline/OfflineRetrievalServiceMain.scala:107` also calls `TitanTextEmbedder.fromConfig`. `rag` has no call to it (search of `modules/` for `TitanTextEmbedder.fromConfig` finds only the three `src/main` callers above, plus a mention in `modules/storage/README.md:519`).
- Decision: the human decided not to move it.
- Consequence: the embedding client, and the model calls it makes, sit in `storage`, not `rag`. Every caller that builds it is in `storage` or `services`; `rag` receives embeddings through the core `TextEmbedder` interface, which the callers pass in. No further impact is claimed here.

Status: open limitation, no fix planned. This section does not reconcile the rule with the placement.

## 23. rag's offline evaluation code uses storage's local Parquet readers, not ports only (Phase 16 v2; review-08 finding 5; human decision: accepted)

Sources: `docs/agent-runs/phase-16/review-report-08.md` (finding 5, line 25); `modules/rag/src/main/scala/scholarchain/rag/offline/LocalGraphIndex.scala`.

- Rule: The `CLAUDE.md` module table says `rag` may depend on `storage` (ports only), and boundary rule 4 says `rag` uses those ports and never raw store SDKs.
- What the code does: `LocalGraphIndex.scala` imports `ManifestTable` (line 9), `LocalDirObjectStore` (line 10) and `ParquetGraphRowSource` (line 11), and constructs the latter two itself (lines 154-155). These are storage's concrete local, non-AWS adapters, not ports.
- Review-08 finding 5 (minor) also notes that the name of the source-scan test claims "ports only" but the test does not forbid these classes.
- Decision: the human accepted this as an exception to "rag depends on storage ports only", for offline evaluation only.
- Consequence: no AWS client is reached by this path. The exception is limited to rag's offline evaluation code. No further impact is claimed here.

Status: open limitation, human-accepted exception, no fix planned.

## 24. The offline retrieval main is outside the services read-only contract (Phase 16 v2; review-10 finding 3; deferred to Phase 17)

Sources: `docs/agent-runs/phase-16/review-report-10.md` (finding 3); `tests/contracts/scholarchain/tests/contracts/ServicesRouteBoundaryContractSpec.scala` (`readOnlyViolations` defined at line 619, called at line 631 on `AwsWiringFile`, defined at line 42).

- What the code does: `modules/services/src/main/scala/scholarchain/services/offline/OfflineRetrievalServiceMain.scala` is not checked by `readOnlyViolations`. That check bans `NeptuneAdapters.loader`, a Writer, `writeSide` and an InMemory fake, and the spec applies it only to `wiring/AwsWiring.scala`.
- Consequence: a future switch from the S3 Vectors read side to the write side in the offline main would pass every contract test. No such switch exists. Review-10 notes that the file imports `storage.aws.VectorAdapters`.
- Decision: deferred to Phase 17.

Status: open limitation, to be addressed in Phase 17.

## 25. The services image sends DEBUG logs to CloudWatch without a logging config (Phase 16 v2; review-16 finding 3; review-17 finding 10, Q4; deferred to Phase 17)

Sources: `docs/agent-runs/phase-16/review-report-16.md` (finding 3, line 55; line 15); `docs/agent-runs/phase-16/review-report-17.md` (finding 10, line 40; Q4, line 57); `docs/agent-runs/phase-16/deferred-to-phase-17.md` (finding 3 and Q4, lines 67-68); `build.sbt` (line 288); `docker/services/Dockerfile` (line 34); `modules/rag/tools/logback-stderr.xml`.

- Measured (repository facts checked on 2026-11-29):
  - `build.sbt:288` adds `ch.qos.logback % logback-classic` to the services build in `Runtime` scope.
  - A search of `modules/**` finds no `logback*.xml` except `modules/rag/tools/logback-stderr.xml`. That file is used only by the offline retriever bridge, through `-Dlogback.configurationFile`. No services resource configures logback.
  - `docker/services/Dockerfile:34` starts the service with `java ... -jar /app/app.jar` and no `logback.configurationFile` property.
- Reported by review-16 (line 15) and the header comment of `logback-stderr.xml` (lines 3-4): with no configuration, logback-classic falls back to a DEBUG console appender on stdout.
- Consequence (review-16 finding 3): on ECS, stdout goes to CloudWatch through the log driver. The deployed REST service and the bare offline main therefore log DEBUG, with unbounded log volume and cost, and request metadata. This was not observed in a deployed run. It is a reading of the code and the reviews.
- Not verified: whether Apache HttpClient header DEBUG lines (`Authorization`, `X-Amz-Security-Token`) reach logback. That depends on a commons-logging to SLF4J bridge on the services Runtime classpath, which no review inspected (review-16 line 63; review-17 Q4). If such a bridge is present, the finding would be critical.
- Fix required before any redeploy (human instruction): a services `src/main/resources/logback.xml` at INFO or WARN, plus a jar assertion in `verifyServicesAssembly`. Owners: service-engineer and build-engineer. Tracked in `docs/agent-runs/phase-16/deferred-to-phase-17.md`. The fix is not made.

Status: open limitation, deferred to Phase 17. Fix before any redeploy of the services image.
