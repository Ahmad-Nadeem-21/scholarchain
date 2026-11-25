# Phase 15 decisions log

The orchestrator assembled this file. Each entry quotes the human's own message in the Phase 15 orchestrator session verbatim. The file records decisions only. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes. This file was created for D-01 (it did not exist before); every later entry is appended with the Edit tool.

## D-01 (2026-11-11): Step 0 approved with amendments (verbatim)

PHASE 15 — STEP 0 APPROVED WITH AMENDMENTS

Record this entire message verbatim in docs/agent-runs/phase-15/decisions.md (append with the Edit tool) before starting work.

== HUMAN CHECKS (read-only, run by me) ==
- EMR release label: [emr-spark-8.0.0 exists; Hadoop <ver>, Spark <ver>  |  NOT YET CHECKED: infra-engineer keeps the release label a single validated variable and flags every 8.x-specific change so it can be reverted if the label check fails]
- EMR cleanup service-linked role: [exists  |  created by me  |  not yet checked]

== INSTRUCTOR RESPONSE (2026-11-11) ==
Reductions conditionally approved:
1. Gold set: 168 pairs accepted instead of 200. The report must explain how pairs were selected, show meaningful positive and negative matches, and discuss how the smaller sample affects reliability.
2. S3 Vectors: up to 10,000 vectors accepted, or fewer if the real subset produces fewer meaningful units. Report the actual count, how vectors were generated, and demonstrate that ingestion and retrieval work correctly.
3. Integrated run: a bounded DBLP subset targeting 100k works is accepted; further cuts only if justified by measured cost or execution constraints. The pipeline must run on real data.
The final report must state original requirements, actual sizes, reasons for reductions, AWS costs, execution times and evaluation limitations, and must distinguish fixture-validated from real-data-validated functionality. Include measurements at multiple dataset sizes where possible.
HARD AWS LIMIT: USD 25 total. AWS Budgets alerts are required.

== BUDGET (replaces all earlier 8/20/50 figures) ==
- Project total USD 25, counted on GROSS usage (before credits).
- Spent so far: USD 11.32 gross (Sep 0.64, Oct 0.64, Nov 1-11 10.04), fully offset by credits so far; out-of-pocket ~0. Remaining ~USD 13.70.
- Idle data tier: ~USD 0.08/day, about USD 1.50 through Nov 30.
- Phase 15 cap USD 9. Per-session cap USD 5. Run cost guard (run-bounded-pipeline.sh) USD 5.
- Cost evidence from Phase 14 (Cost Explorer, Nov 10): a deployed session costs ~USD 0.36/h (Neptune ~0.19 at ~1.2 NCU avg, interface endpoints ~0.135 for ~13.5 endpoint-AZs, ALB 0.0225, t3.nano 0.005) plus USD 0.50 per Route 53 hosted zone created. Phase 14's USD 8.85 day came from the stack staying up ~28 h, not from the hourly rate.
- Session rules: every session plan states start time, latest teardown start time, wall-clock limit (S1 <= 6 h, S2 <= 5 h) and the cost at the limit. Teardown the same day. Never leave the stack up overnight.

== DECISIONS ON THE STEP 0 REPORT ==
1. Neptune dev max 2.5 NCU, min 1.
2. Enrichment: OpenAlex + Crossref + ORCID via public APIs. Record the switch from snapshots to APIs as a terms decision in the manifest. Semantic Scholar dropped.
3. AMENDED. Exclude journals/corr. The subset must span multiple years so temporal windows and the "since 2015" query are meaningful. dataset-engineer builds the subset tool with a configurable rule and, after my local DBLP download, reports work counts for 2-3 candidate venue slices (distributed systems / databases / networking, 2015-2023, target 110-130k works) plus the 2022-2023 all-venue fallback. I choose the slice before dblp-subset-v1 is frozen. The tool also emits deterministic NESTED subsets at ~10k, ~30k and ~100k works for the multiple-size measurements (item M1).
4. D-07 approved: query-planner-output-v2 (flat, depth <= 2), answer-synthesis-output-v3 with one claim array per claim type, greedy decoding (topK 1) for Nova, fallback order Nova Pro -> Llama/Mistral -> deterministic synthesis as a labelled degraded mode that does NOT satisfy criterion 9. Prepare a Nova Pro spike config alongside spike 7 so both run in one sitting. smoke-test.sh prints abstention.reasonCode.
5. Approved: single emr-spark-8.0.0 cluster after a canary; two-cluster fallback (7.10 Hadoop + spark-8 Spark). Conditional on the release-label check above.
6. Approved: ER as a command-runner wrapper step on EMR, deterministic policy, Bedrock adjudication off; record that as a limitation. entity-resolution-engineer reports the expected candidate count and primary-node memory/time for the real subset before S1.
7. AMENDED: semantic cap ~10-12k vectors total (still >= 10k). Deterministic cap per document type.
8. Approved: reduced Neptune graph (one window, no non-DBLP author-mention nodes) as a recorded limitation, only if the S1 canary measurement shows the full load exceeds time or budget.
9. Approved: new `embedder` ECS service reading SQS. This is the third independently deployable runtime service. Not a worker mode.
10. Approved: embedder max 4 with step scaling on backlog (scale from 0); api max 4 plus a p95 latency alarm.
11. AMENDED: experiment D at 1/5/10/25 concurrency, 50 requests per level.
12. Approved: all ops-read additions including s3:GetObject on EMR step logs; tf-apply, tf-cleanup and boundary additions as listed. Watch the 6,144-char policy limit.
13. I create the EMR cleanup service-linked role via CLI if missing (see checks above). Keep it out of the stack.
14. Approved: two sbt gates in Phase 15, one per change set.
15. AMENDED: run cost guard to USD 5. factory-engineer prepares the agents.md budget diff (25 total / 9 Phase 15 / 5 per session) for my ratification; not effective until I ratify and restart.
16. REVISED Phase 14 corrections (I apply them after the invoice):
    - human-gate-close.md:44: Neptune averaged ~1.6 NCU with short spikes to the 4-NCU maximum; not held at maximum; dev max now 2.5 with an Average-based alarm window.
    - Lines 46 and 124: keep "offset by credits", add "USD 10.04 gross usage; credits applied; final at invoice".
17. Instructor email already sent and answered (see above). Still target >= 10k vectors and ~100k works. Any follow-up on the 1M-edge scale target goes out after S1, only if measured edge counts require it.
18. Rejected: no Spark 4.0.0 -> 4.0.2 bump (Provided scope; EMR's runtime wins).

== ADDITIONAL REQUIREMENTS ==
M1. Multiple dataset sizes: experiment B is DROPPED. In S1, on the same EMR cluster before termination, run the pipeline on the ~10k, ~30k and ~100k nested subsets. experiment-engineer's experiment A manifest covers all three sizes and records, per size: records in/out/rejected per stage, duration per stage, shuffle, task counts, COAUTHORED_WITH edges (total and per window), vectors, and estimated cost.
M2. Session merge: S2 and S3 become ONE session running C, F, D, E in that order.
M3. Retrieval correctness: rag-engineer/storage-engineer add a real-data retrieval-correctness check (known-neighbour queries with expected researcher/topic/community hits) to the experiment A evidence, not just ingestion counts. Report the actual vector count per index and how each document type was generated.
M4. Gold set: NO new labels. The Phase 16 evaluation must cover the selection procedure, class balance (MATCH 125 / NON_MATCH 41 / AMBIGUOUS 2), Wilson confidence intervals for precision and recall, the TN=0 limitation among decided researcher pairs, and the fact that the labels come from sample data, not the real subset.
M5. FIXTURE vs REAL-DATA: every experiment, gate and agent report from now on labels each result FIXTURE or REAL-DATA. Phase 4/6/8 gate addenda state which criteria are now validated on real data.
M6. Budgets: infra-engineer confirms where aws_budgets_budget "project" (scholarchain-project-budget) lives. It must be persistent (bootstrap tier), not the session stack. Set limit_amount 23.70 USD, MONTHLY, cost_types include_credit = false, notifications at 50/80/100% ACTUAL and 100% FORECASTED to my email. Include it in the change set 1 bootstrap plan. The console-created "My Monthly Cost Budget" is mine to handle; keep it out of Terraform.
M7. Demo capture: experiment-engineer adds a demo-capture checklist to the merged C/F/D/E session so the live demo segments are recorded then: full API query, explain and evidence endpoints, one unsupported-claim test, a Neptune query, a DynamoDB run/query record, an S3 Vectors query returning source pointers, the CloudWatch dashboard, scale-out and scale-in, and the DLQ recovery.
M8. Prices: before S1, one table of every unit price used in the estimates, each with its source and marked VERIFIED or UNVERIFIED; I confirm the unverified ones. Re-estimate S1 and the merged session against the USD 5 per-session cap using the measured USD 0.36/h session baseline.
M9. spark-engineer: experiment A run reports include total and per-window COAUTHORED_WITH edge counts (for the 1M-edge question).
M10. Optional, infra-engineer: evaluate placing dev interface endpoints in a single AZ (VPC stays 2-AZ) and report savings vs. risk. Do not change it without my approval.

== REVISED SCHEDULE ==
- Nov 12: change set 1, local only, in parallel: D-07 (rag-engineer, then test-engineer re-pin); subset tool + nested sizes + fetchers + manifest (dataset-engineer); semantic cap (spark-engineer); Neptune batching + streaming decode (storage-engineer); EMR 8.x, network, IAM, ER wrapper step, Neptune 2.5, capacity alarm, budget, cost guard and the touched backlog items (infra-engineer). One code-reviewer pass in the evening. Me: DBLP download, API fetches, S3 uploads, service-linked role, quota check.
- Nov 13: gate 1 (sbt -batch check), spike 7 + Nova Pro spike, bootstrap plan/apply. Change set 2 in parallel: embedder service, step scaling, dashboard widgets, experiment manifests (A with 3 sizes; C, F, D, E), load generator, demo-capture checklist.
- Nov 14: S1 = experiment A (canary, then 10k/30k/100k), loaders, smoke with a real-data question. Phase 4/6/8 gate addenda. Gate 2 for change set 2.
- Nov 15: merged session S2 = C + F + D + E with demo capture. Incident report (F).
- Nov 16: buffer / rerun if needed. Nov 17: Phase 15 freeze and close; Phase 16 starts.
- If usage limits hit during change set 1, the critical path is infra (EMR/IAM/ER step), then dataset, then D-07. Neptune batching and the semantic cap may slip to the morning of Nov 13.

== PHASE 17 BACKLOG (record only, do not act now) ==
Missing for submission: docs/architecture.md, data-lineage.md, threat-model.md, service-limits.md, runbook.md, evaluation.md, demo-script.md, reports/final-report.md, an API reference; README sections (student identity, agent catalog, "Reproducing the agentic workflow", bounded reproduction exercise, API examples, experiment commands, report/video links, known limitations, deliverable index); docs/agent-runs/phase-00/ evidence; phase-12/prompt.md; tool-version record; tests/end-to-end/ fixture location; final release tag.

== STANDING RULES (unchanged) ==
No AWS calls by agents; I run every AWS command in Git Bash. One code-reviewer pass per change set; only critical/major/security findings block. D-10 contract rerun for the schema changes. One foreground `sbt -batch check 2>&1 | tee .ops/gate.log` per gate on an idle machine. Stop on usage limits. Append to decisions.md only with the Edit tool. Never commit between package.sh and plan.sh.

Proceed with change set 1. Report when it is ready for review, with the files changed per owner and the exact commands I must run.

## D-02 (2026-11-12): two questions before gate 1 (verbatim), and the orchestrator's code findings

Human message (verbatim):

Two questions to resolve before gate 1 (answer from the code; no new work unless the answer is "no"):
1. Temporal BRIDGE: does the Spark temporal output (Temporal.scala / metrics tables) store a bridge measure per window? If yes, temporal claims must accept it, since the spec requires showing which researchers became bridges over time; route the fix to rag-engineer and the test to test-engineer. If no, record it as a Spark-side limitation in decisions.md and in the Phase 6 addendum.
2. The two wrong-array cases dropped from the schema suite: name the verifier-level tests that still cover them (file:line). If none exist, test-engineer adds them before gate 1.

Orchestrator findings (from the code, read-only):
1. YES. Spark stores a bridge measure per window: the metrics table carries `bridgeScore` (and `otherCommunitiesConnected`, `coreness`) per researcher and window, and the temporal change table carries `fromBridgeScore`, `toBridgeScore` and `deltaBridgeScore` (modules/spark/src/main/scala/scholarchain/spark/pipeline/Temporal.scala:87, :140-142). The runtime reads the Structure group per window for TEMPORAL_COMPARISON (modules/rag/src/main/scala/scholarchain/rag/graph/CollaborationMetricsAgent.scala:124-129), but differences only the six collaboration measures (`Differenced`, :131-138), and the verifier has refused TEMPORAL with any other metric since Phase 9 (modules/rag/src/main/scala/scholarchain/rag/verify/ClaimVerifier.scala:393-402, DECLARATION_INCONSISTENT); rag-r2 aligned the v3 schema with that existing rule. Per this decision the fix is routed to rag-engineer (temporal BRIDGE accepted end to end) and the test to test-engineer. No Spark-side limitation is recorded.
2. Dropped pair "no-path-exists into no-path-within-bounds": still covered at verifier level by modules/rag/src/test/scala/scholarchain/rag/verify/ClaimVerifierSpec.scala:279-293 (test "a search that only ran within bounds supports 'no path within bounds', never 'no path exists'": a NO_PATH_EXISTS claim citing a bounds-only search returns exactly NO_PATH_NOT_PROVEN; verifier rule at ClaimVerifier.scala:501-504). Dropped pair "component into community": no verifier-level test found (ClaimVerifierSpec.scala:146 covers bridge vs community evidence and :163 covers a community claim on community evidence; the DisplayPrecision m1 wrong cases are wrong sizes/IDs, not swapped types). Routed to test-engineer before gate 1.

## D-03 (2026-11-12): change set 1 accepted, go for change set 2 (verbatim)

CHANGE SET 1 ACCEPTED — GO FOR CHANGE SET 2

Record this entire message verbatim in docs/agent-runs/phase-15/decisions.md (append with the Edit tool) as D-03 before dispatching any work.

== HUMAN RESULTS ==
- Gate 1: first run 1887/1888 (ServicesLogRedactionSpec failed under the full suite; isolated rerun 4/4 passed, .ops/redaction-rerun.log). Gate rerun PASS 1888/1888 plus all module suites green; markTestRun wrote the marker; verify-tests-ran: FRESH. Logs: .ops/gate.log, .ops/gate-rerun.log.
- Commit: 6035903 (phase-15 change set 1). Checked: no secrets, tfvars change is the tracked dev file only (Neptune 2.5, EMR label, core count).
- Spike 7 (Nova 2 Lite, spike-nova-v4): [PASS: D01 and TF01 reached SYNTHESIZE with schema-valid output | FAIL: <reason codes>]. Log: .ops/spike7.log.
- Nova Pro spike: [PASS | FAIL: <reason codes> | not run: <reason>]. Log: .ops/spike-novapro.log.
- EMR cleanup service-linked role: [created by me via CLI | already existed].
- EMR release labels (read-only checks, 2026-11-12):
  - emr-spark-8.0.0 ships Spark 4.0.2, Livy 0.8.0, JupyterEnterpriseGateway 2.6.0, AmazonCloudWatchAgent. NO Hadoop application.
  - No general emr-8.x release exists: the list ends at emr-7.14.0, and emr-8.0.0 is rejected as invalid.
  - emr-7.10.0 ships Hadoop 3.4.1 + Spark 3.5.5. emr-7.14.0 ships Hadoop 3.4.2 + Spark 3.5.8.

== DECISIONS ON THE CHANGE SET 1 REPORT ==
1a APPROVED: Step Functions role s3:GetObject on graph/env=dev/*/_pointers/* plus kms:Decrypt on the environment key with kms:ViaService = s3.
1b APPROVED scoped to scalable-target/*. Fallback to Region-limited * only if apply returns AccessDenied, recorded as a deviation.
1c APPROVED: EMR service SG 443 from master/core SGs only. Fallback to the VPC CIDR only if the S1 canary fails on 443.
1d APPROVED: ops-read kms:Decrypt on the environment key with kms:ViaService = s3.us-east-1.amazonaws.com only.
2 A-3 RATIFIED (effective after restart). Replace the inherited 50% gate: pause and report to me at USD 18 gross; hard stop at USD 22 gross. factory-engineer updates the A-3 text accordingly.
3 Synthesis depth accepted provisionally. If claims carry evidenceIds[] (array of strings at depth 3), say so. Spike 7 is the arbiter; if it fails on depth or size, the next step is the Nova Pro fallback, not another schema rewrite.
4 Mixed-researcher refusal ACCEPTED if it is a typed abstention with a reason code and is documented as a limitation. test-engineer adds a test proving the spec's representative query (top 10 by distinct coauthors in a topic since 2015, with team size and bridge metrics) plans successfully. The benchmark questions must not depend on mixed-researcher questions.
5 REPLACED by item 11 (two-cluster EMR path).
6 Spark settings: optional fields on v2 APPROVED.
7 ORCID non-commercial licence ACCEPTED for this course project. Record it in the manifest; no ORCID records committed beyond the existing tiny samples; attribute ORCID in the report.
8 Nested-subset enrichment filter: YES, change set 2, dataset-engineer.
9 S1: the 10k run doubles as the canary (APPROVED). Stop rule (over USD 3.0 at end of the EMR phase -> reduced graph scope): APPROVED. S1 cap raised to USD 5.50; Phase 15 cap stays USD 9. Report the status of M10 (single-AZ endpoints) with a savings estimate.
Six review minors: fold into change set 2.

== 10. REDACTION TEST FLAKE ==
test-engineer (change set 2): make ServicesLogRedactionSpec deterministic under parallel execution. Isolate its log capture per test (a unique logger/appender, or filtering by a per-test trace ID) so other suites' lines cannot enter it, and add a regression test proving foreign log lines are excluded. No production code changes. Identify from .ops/gate.log which test case failed and record it.

== 11. EMR PATH CHANGE: TWO CLUSTERS (replaces decision 5) ==
- Cluster H on emr-7.14.0 (Hadoop 3.4.2): Hadoop MapReduce stages, then the ER wrapper step, then terminate.
- Cluster S on emr-spark-8.0.0 (Spark 4.0.2): SparkAnalytics, then terminate.
- Both run sequentially in the same state-machine execution and share the run ID.
Required in change set 2 (infra-engineer unless noted):
a. State machine: two createCluster.sync / steps / terminateCluster.sync blocks, with the release label and node counts set per cluster. Both clusters get idle auto-termination. The settings that differ between 7.x and 8.x (security configuration, emr-service-cell01 endpoint, SG 443 rules, S3 gateway policy entries) apply only where each release needs them. Keep both labels as validated variables.
b. All Hadoop and ER outputs go to S3, never HDFS, because cluster H is gone before Spark starts. hadoop-engineer and entity-resolution-engineer confirm the output roots with file:line.
c. build-engineer: confirm that the bytecode target and Scala runtime of the Hadoop and ER jars run on EMR 7.14's default Java (17 unless configured otherwise). If the jars target a newer JVM, either configure EMR 7.14 to use that Java or retarget the jars. Report which, with evidence.
d. Nested sizes: run 10k, 30k and 100k through cluster H, then all three through cluster S, so each cluster starts once.
e. Re-estimate S1 with two cluster starts (expect about +USD 0.50-0.75 and +10-15 min) against the USD 5.50 cap. State which cut comes first if it does not fit (drop the 30k size, or the reduced graph scope).
f. cleanup.sh and the running-work check cover both clusters.
g. Update the tftest and fixture tests for two clusters; the 8.x-only pieces apply only to cluster S.
h. Update package.sh and the run pointer/template so each cluster's steps reference the right jars under emr-code/.../jars/<sha>/.

== CHANGE SET 2 SCOPE (GO NOW) ==
1. Two-cluster EMR path (item 11).
2. embedder ECS service reading SQS (third runtime service): storage-engineer entry point, build-engineer image, infra-engineer service. Step scaling on backlog from 0, max 4; scale in after 5 min with visible and in-flight both at 0, cooldown 300 s.
3. api max 4 plus a p95 latency alarm.
4. Dashboard widgets: EMR (units requested and running, containers pending, for both clusters), SQS (sent, deleted, in-flight, DLQ), ECS desired/running tasks per service. Container Insights on during experiments, or describe-services polling saved as raw evidence.
5. Experiment manifests and tooling (experiment-engineer): A at 10k/30k/100k (M1, M3, M9 metrics); C, F, D, E for the single merged session S2; the load generator for D (1/5/10/25 concurrency, 50 requests per level); the demo-capture checklist (M7). Every result is labelled FIXTURE or REAL-DATA (M5).
6. Nested-subset enrichment filter (dataset-engineer, decision 8).
7. Redaction test flake fix (item 10), plus the decision 4 representative-query test.
8. The six review minors, including the cleanup.sh --mode full running-work check and the error message for a malformed run pointer.
9. Price table (M8): every unit price used, with its source, marked VERIFIED or UNVERIFIED, plus the S1 and S2 re-estimates using the measured USD 0.36/h session baseline and two cluster starts.

One code-reviewer pass for change set 2. Gate 2 (sbt -batch check, foreground, idle machine) on Nov 13, run by me.

== SCHEDULE ==
- Nov 13: change set 2 build and review; gate 2; bootstrap plan, my review, then apply (budget, IAM incl. 1a-1d). Me: DBLP download, subset counts (send me the slice table), slice choice, API fetches, S3 uploads.
- Nov 14: S1 = experiment A (10k canary, 30k, 100k on cluster H then cluster S), loaders, smoke with a real-data question. Phase 4/6/8 gate addenda (FIXTURE vs REAL-DATA).
- Nov 15: merged session S2 = C, F, D, E with demo capture. Incident report (F).
- Nov 16: buffer. Nov 17: Phase 15 freeze and close.
- If usage limits hit: the critical path is the two-cluster EMR path, then the embedder, then experiment manifests. The dashboard and minors may slip to the morning of Nov 14 before S1.

== STANDING RULES (unchanged) ==
No AWS calls by agents; I run every AWS command in Git Bash. One code-reviewer pass per change set; only critical/major/security findings block. D-10 contract rerun if any wire format changes. One foreground gate per change set on an idle machine. Stop on usage limits. Append to decisions.md only with the Edit tool. Never commit between package.sh and plan.sh. Budget: USD 25 gross total, Phase 15 USD 9, S1 USD 5.50, S2 USD 5; never leave the stack up overnight.

Report when change set 2 is ready for review, with the files changed per owner, the gate 2 command, and the exact AWS commands I must run (bootstrap plan first).

Orchestrator note (not part of the verbatim message, D-03): the three bracketed HUMAN RESULTS items (spike 7, Nova Pro spike, EMR cleanup service-linked role) arrived with both alternatives still in the template; their actual outcomes are not recorded yet.

## D-04 (2026-11-13): interim update — slice chosen, spike note (verbatim)

INTERIM UPDATE (decisions on the change set 2 report are coming separately; I need you to re-post them first, see item 3).

1. SLICE CHOSEN — dataset-engineer may start now (local Python only, no sbt).
REAL-DATA count (datasets/.work/subset/slice-counts.json): ds-db-net-core-2015-2023, 128,344 works, DOI 96.9%, ORCID 68.2%, 2015-2023 (11,802 -> 17,348 per year).
- Replace the dead prefix conf/disc with conf/wdag (DBLP's key prefix for DISC), recount that slice only, and freeze it as dblp-subset-v1 if it stays within 110-130k.
- Then build the nested ~10k/~30k/~100k subsets from it, plus the nested-subset enrichment filter if it is ready.
- Manifest: snapshot dblp-2026-11-01, sha256 0376ad019b216553faff0a14e1757b2d4c7a3b84c1beacf0511ef83695211b18, md5 18ad5db59592406ec74289975c4b44cb (matches the published value), DTD sha256 2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6.
- Record that the slice is networking-dominated (top venues ICC, GLOBECOM, IoT-J, TWC). This goes in the limitations and must shape the benchmark question topics.
- Report the exact commands I run next (build, API fetches, S3 uploads) with target paths.

2. SPIKE NOTE. The first spike-7 run failed before reaching Bedrock: all 15 questions PLANNER_MODEL_FAILED, "credentials could not be resolved" (SdkClientException), 0 tokens. This is the known Phase 12 SSO issue. I am rerunning now with the runbook's export-credentials wrapper and will report the result. Do NOT run sbt for the next ~15 minutes.
Backlog: either add software.amazon.awssdk:sso and ssooidc to the build (build-engineer, dependency-ledger change) or document the export-credentials wrapper in the README and runbook for every laptop-run live spec. I lean toward documenting the wrapper (no new dependency) unless adding the modules is trivial; tell me which you recommend.

3. RE-POST the change set 2 decisions I still owe you: a compact numbered list, each with the options and your recommendation, plus a one-paragraph summary of change set 2 status (owners done, review verdict, gate 2 readiness). I lost the earlier report on my side.

## D-05 (2026-11-13): spike 7 result, fold-in before gate 2 (verbatim)

SPIKE 7 RESULT (rerun with export-credentials; .ops/spike7.log; tests/target/bedrock-spike/spike-2026-11-13T212306620674600Z.json):
- calls=39, inputTokens=115876, outputTokens=5706, cost USD 0.0697, p50 1075 ms, p95 2900 ms, retries=22.
- PLAN schemaValid 33/33 (the D-07 shape problem is fixed). SYNTHESIZE schemaValid 2/2; C01 and IF01 ANSWERED.
- 10/15 ABSTAINED with PLANNER_OUTPUT_REJECTED: M01, D01, P01, P02, CM01, T01, TF01, S01, A01, U01 (I01 too, after throttling). Every attempt is plannerCodes=[PLAN_INVALID] with schemaValid=true, but planErrors=[] and planInvalidByPathCode={}, so the rejection rule is not recorded. R01/B01 = NO_EVIDENCE (fixture). I01 = PLANNER_MODEL_FAILED after ThrottlingException 429s.
- Bedrock throttled at ~1 req/s (several 429s on U01 and I01).

Interpretation: schema-valid v2 planner output is rejected deterministically by post-schema plan validation. That is a mismatch between query-planner-v4/output-v2 and PlannerOutput.decode or plan validation, not a Nova problem.

FOLD INTO CHANGE SET 2 BEFORE GATE 2 (do not run sbt until I confirm my machine is idle; one gate covers both):
1. rag-engineer: find which validation rule produces PLAN_INVALID for valid v2 replies. Make every PLAN_INVALID carry a specific code and JSON path (no free text from the model), and make the spike harness record them in planErrors and planInvalidByPathCode. If the spike report does not hold the raw planner replies, add opt-in capture of raw planner JSON to the gitignored spike report.
2. rag-engineer + test-engineer: reproduce offline. Build v2 replies matching the prompt's own examples for D01, TF01, M01, P01, T01 and the spec's representative query, and make them plan successfully unless the question is a deliberate refusal (decision 4: mixed researchers). Fix whichever side is wrong: the prompt if it asks for something the validator forbids, the validator if it rejects what the prompt asks for. Regression tests pin both directions.
3. After the fix, I rerun spike 7 (~USD 0.07). Pass: D01 and TF01 reach SYNTHESIZE.
4. Throttling: the harness and the runtime treat 429 as retryable with backoff and jitter (verify; it may already). experiment-engineer: experiment D's concurrency levels must respect the Bedrock request quota I report from Service Quotas. Cap LLM concurrency in the load generator, and record throttles as a measured result rather than a failure.
5. Backlog (from the first spike): either add software.amazon.awssdk:sso and ssooidc to the build, or document the export-credentials wrapper in the README and runbook for every laptop-run live spec. I lean toward documenting it; tell me your recommendation.

SCHEDULE SHIFT: gate 2 runs after this fix (target Nov 14 morning). S1 moves to Nov 15, merged session S2 to Nov 16, Nov 17 buffer and Phase 15 close.

Also re-post here, in one block: the change set 2 decisions 1-13 and the ORCID cap options A/B/C, each with your recommendation, so I can forward them for review.

## D-06 (2026-11-14): Bedrock quotas fixed (verbatim)

Both quotas are NOT adjustable via Service Quotas (Titan V2 L-26C560CE, Nova 2 Lite cross-region L-F06F1187, Adjustable=False). Treat 20 RPM (Nova 2 Lite) and 60 RPM (Titan V2) as fixed limits for the project and record them in docs/service-limits.md material for Phase 17.

Orchestrator note (not part of the verbatim message): the human also gave the machine-idle GO for the fold-in test runs and set SCHOLARCHAIN_SPIKE_MAX_COST_USD=1.00 for the diagnostic spike (2026-11-14 message). Consequences recorded for the next decisions: at 20 RPM the experiment D in-flight cap is 1 (quota-bound regime at every level); at 60 RPM Titan v2 (one text per InvokeModel) about 11,000 vectors take about 3 h of embedding, which does not fit the S1 timeline as estimated (vectors 0.3 h).

## D-07 (2026-11-14): decisions on change set 2 and the fold-in (verbatim)

DECISIONS ON CHANGE SET 2 + FOLD-IN. Record verbatim in decisions.md (Edit tool, append) as D-07.

1 Security: APPROVE items 1-7. Item 8 (S-cluster ListBucketMultipartUploads without a prefix condition): ACCEPT as is; record it as a known broad grant to revisit in Phase 17.
2 Stop rule: (b) the USD 3.00 figure measures EMR cluster spend only. Record it in human-gate.md.
3 Budget: (b) Phase 15 cap USD 10, pause point USD 19, hard stop stays USD 22 gross. D cut to 1/5/10 clients.
4 + 15 AMENDED (vectors): the 60 RPM quota only rules out embedding at scale INSIDE a paid session. The vector loader needs only Bedrock, S3 Vectors and DynamoDB (public endpoints), so it runs from my laptop with the export-credentials wrapper at no stack cost.
   - S1: option (a), ~1,000 prioritised vectors (benchmark and representative-query works), enough for the real-data smoke.
   - After S1 teardown: I run the vector loader from my laptop, rate-limited to <=55 RPM, to embed the remaining capped summaries (~10k, ~3 h, ~USD 0.30). storage-engineer confirms it runs outside ECS/VPC from the run pointer, is resumable (skips by content hash) and gives me the exact command. It must reserve ~1,000 summaries (a deterministic hold-out, e.g. by key hash) that it does NOT embed.
   - S2, experiment C: embeds the reserved ~1,000 live through the embedder (scale-out shown; report states throughput is quota-bound at ~52 RPM).
   - Target: >=10k vectors total, meeting the original requirement. Do not record ">=10k unreachable" unless the laptop run actually fails.
5 graph_windows = 2015-2018, 2019-2023, 2015-2023. APPROVED.
6 Hadoop and ER defaults: APPROVED as proposed.
7 AMENDED: (b) upload the DBLP subsets UNCOMPRESSED so experiment A shows multiple mappers and exercises split-boundary handling. First confirm, with file:line, that DblpXmlInputFormat's split-boundary tests cover uncompressed splits of the real record shape (entity declarations, multiline titles, records spanning the split point). If any gap exists, hadoop-engineer and test-engineer close it before gate 2. Keep the gz original in raw/ for provenance; the uncompressed subset goes under subset/. Report the uncompressed sizes and the expected mapper count per size.
8 maxReceiveCount = 5, with the rate limit from 14.
10 YES, add start-loaders to the human-only steps (ratified together with 13, after gate 2).
11 Contract -v5 bump at Phase 15 close: APPROVED.
12 Team-size "window not served" wording: defer to Phase 17. APPROVED.
13 A-3 text: ratify after gate 2, together with 10.
14 YES: storage-s7 token bucket (default off), 13/min per task, 4 tasks max. The ECS task-argument plan comes to me for review.
16 C stop rule, F2 ack-only, E not overlapping C/F2: APPROVED. Recompute the D plan hash after 3 (1/5/10) and 4/15, then show it to me again.
ORCID: C (all 11,354 iDs from the 10k subset, then fill to 20,000 in fixed hash order).

OPEN QUESTION (answer before gate 2): session cleanup destroys Neptune. How does S2 get the graph: (a) reload from S1's load manifests (time, NCU and I/O cost, added to the S2 estimate), or (b) a Neptune snapshot at S1 teardown and restore in S2 (snapshot cost, restore time, IAM, untested risk)? Recommend one and include it in the re-estimated S2 cost.

Guard over-block on ~/.claude/projects: route to factory-engineer as a backlog item (already on the backlog from earlier phases; needs ratification).

Order after this: I run the diagnostic spike in the morning -> targeted planner fix -> code-reviewer re-check of the fold-in -> gate 2 (me) -> spike 7 rerun -> bootstrap plan/apply -> data build, fetches and uploads -> S1.

Orchestrator notes (not part of the verbatim message):
- Item 2: `human-gate.md` is a human decision record that no agent writes (docs/agents.md, human-owned paths). The orchestrator handed the human a line to paste.
- Item 3 changes the A-3 figures recorded in docs/agents.md (Phase 15 cap USD 9 -> 10, pause point USD 18 -> 19). That is a constitutional text change for factory-engineer, bundled with items 10 and 13 for ratification after gate 2. Until then, agents keep to the figures already in docs/agents.md.
- Backlog (factory-engineer): `guard-dangerous.sh` rule constitutional-file-write blocked the read-only `sed -n 2484p <session transcript under ~/.claude/projects/...jsonl> | grep -o ... | head -c 12000` (2026-11-14). The path is the user-level Claude directory, not the repository's `.claude/`. Not worked around; the Read tool was used instead.

## D-08 (2026-11-14): decisions on reports 62-66 (verbatim)

DECISIONS ON REPORTS 62-66. Record in decisions.md (Edit tool, append) as D-08.

1 Neptune between sessions: (b) snapshot at S1 teardown, restore in S2; (a) reload from S1's load manifests as the fallback. tf-apply IAM addition APPROVED, scoped to snapshots and clusters with the scholarchain-dev prefix. Requirements:
   - cleanup.sh SESSION mode must NOT delete the S1 snapshot. It appears in the cleanup inventory as a retained resource with a reason, and FULL cleanup lists it for deletion.
   - The S2 plan includes the restore time and a check that the restored graph's node and edge counts match S1's load metrics before any experiment starts. On mismatch or restore failure, use fallback (a).
   - Add snapshot storage to the cost table.
2 Nova Pro: drop it from the S2 experiments. Keep it ONLY as the D-07 fallback, decided after the diagnostic spike: if Nova 2 Lite still cannot plan after the targeted fix, Nova Pro gets one spike (~USD 0.10) before S1, not during S2.
3 Experiment A split size: 8 MiB. APPROVED. Report the expected mapper count per size (10k/30k/100k) in the S1 plan.
4 raw/: keep both the full dump and the subset .gz files, for provenance. APPROVED.
5 Fail fast on a missing dtd-path: YES.
6 S1 hold-out: --holdout-modulus 11 in S1 as well. APPROVED.
Priority list: rag-engineer runs the read-only check now. If summary IDs can be computed offline from work keys, build the list before S1, choosing real researchers in the slice who appear in the benchmark and representative-query topics. Otherwise make it a scripted S1 step between the Spark output and the vector load. Either way the list must exclude held-out keys.

GO: the combined infra work order (embedder flags 13/min and maxReceiveCount 5; dtd-path and split.maxsize; template .xml.gz -> .xml; Neptune snapshot/restore; then a plan for me to review), rag-engineer's read-only check, and the experiment-engineer updates (D at 1/5/10 with its new hash, C hold-out at 52/min, the S1/S2 plans with the laptop step and the snapshot, the S2 cost table fix).
Hold the code-reviewer re-check and gate 2 until the diagnostic spike's targeted planner fix is in, so one review and one gate cover everything.

I am running the diagnostic spike now (machine idle). Do NOT run sbt until I report back, about 10 minutes.

## D-09 (2026-11-16): decisions on reports 67-72 and schedule reset (verbatim)

DECISIONS ON REPORTS 67-72 (record as D-09) + SCHEDULE RESET.

Approvals:
- Count role s3:PutObject on .../staging/restored-counts/* : APPROVED (security rule 3). Bootstrap neptune-restore IAM addition: APPROVED.
- Priority-list placement: (a) storage, with the selection policy as proposed. Must exclude held-out keys. APPROVED.
- S2 abort line USD 4.50: APPROVED.
- Failed restore: CHANGED. There is no spare day. If the restore fails or the counts mismatch, reload from S1's load manifests in the same session (fallback a), provided projected S2 spend stays under USD 4.50; otherwise stop, clean up and report.
- Phase 15 accounting: as recommended.
- Manifests and plan hash: show them to me once with the final changes; I approve them before S1.

SCOPE FREEZE (effective now): no new features, subcommands, roles or tooling beyond what is already written. From here on only (1) the targeted planner fix from the diagnostic spike, (2) fixes for failing tests or review findings, and (3) the run-day procedures. Anything else goes to the Phase 17 backlog.

SCHEDULE (deadline Nov 25, 11 PM; two days lost):
- Mon Nov 16: diagnostic spike (me) -> targeted planner fix -> tests (storage-s8, hadoop-h7, rag fix, full cross-module) -> ONE code-reviewer pass over the whole fold-in -> gate 2 (me) -> commit -> spike 7 rerun -> bootstrap plan/apply (me). In parallel (me): subset build uncompressed, API fetches, S3 uploads.
- Tue Nov 17: S1. Overnight: laptop vector load.
- Wed Nov 18: S2.
- Thu Nov 19: Phase 15 close; Phase 16.
- Nov 20-23: Phase 17. Nov 24-25: buffer.
Prepare the S1 run sheet (start time, wall-clock limit, every command in order, stop rules, teardown) so it is ready the moment gate 2 passes.

I am running the diagnostic spike now; do not run sbt until I report back.

Orchestrator note (not part of the verbatim message): the priority-list program (storage, placement a) was approved in this same decision, so it is inside the scope freeze. Phase 15 accounting "as recommended" = Phase 15 spend counts S1, the laptop vector load and S2 (the USD 11.32 spent before S1 is outside the Phase 15 cap), per agent-report-69.

## D-10 (2026-11-16): diagnostic spike result, targeted planner fix, A11, SSO check, data status (verbatim)

DIAGNOSTIC SPIKE RESULT (spike-nova-v5-diag, EXIT=0; tests/target/bedrock-spike/spike-2026-11-16T063109177357500Z.json; raw replies in raw-2026-11-16T062557819281400Z/, local only):
- calls=36, cost USD 0.057, PLAN schemaValid 33/33, SYNTHESIZE 3/3 schema-valid.
- ANSWERED: D01, C01, IF01. U01 = CLARIFICATION_NEEDED. R01, B01 = NO_EVIDENCE (fixture).
- ALL remaining rejections have ONE cause: planInvalidByPathCode = {"$.rankingMetric / RANKING_METRIC_NOT_FOR_OPERATIONS": 3} for M01, P01, P02, CM01, T01, TF01, S01, A01, I01 (every attempt).

TARGETED FIX (rag-engineer; scope freeze applies, this fix only):
- Confirm from the raw replies and the schema: rankingMetric is required and non-nullable in query-planner-output-v2, so Nova must fill it, and plan validation then rejects any value for a non-ranking operation.
- Fix: for non-ranking operations, plan validation IGNORES rankingMetric (drop it from the QueryPlan) and records a normalization code in the plan audit, rather than rejecting. Ranking operations keep strict validation (a missing or invalid metric is still rejected). Optionally also add an explicit "NONE" enum value and a prompt instruction to use it for non-ranking operations; the decoder accepts NONE and treats any value as ignorable for non-ranking operations either way.
- Apply the same check to resultLimit and any other operation-scoped field that is required in the schema but forbidden for some operations; list them with file:line.
- Tests (test-engineer): replay the captured raw replies offline for the 9 rejected questions, which must all plan successfully; ranking operations with a missing or invalid metric are still rejected; the representative-query test still passes. v5 is uncommitted, so edit in place.
Then: tests for storage-s8, hadoop-h7 and this fix -> the full cross-module suite -> ONE code-reviewer pass over the whole fold-in -> I run gate 2. sbt may run now; I am doing data fetches (no sbt) in parallel.

A11 ACTION: APPROVED as proposed (text only, exp-x7): keep step 4.7, truncate the priority file to the first ~100 keys with its header, upload it as .../priority/<RUN ID>-short.txt, and pass that key to start-loaders; the overnight laptop load embeds the rest. Record it in the run sheet and recompute its hash.

SSO ACCESS CHECK (human): caller ARN arn:aws:sts::529607358843:assumed-role/AWSReservedSSO_AdministratorAccess_2bba6f730bc64584/AhmadScholarChain (AdministratorAccess); s3 ls on s3://scholarchain-dev-bounded-curated-529607358843/graph/env=dev/ OK; PutObject to .../scope=bounded/staging/sso-check.txt OK; GetObject back OK (KMS encrypt/decrypt fine). No policy change needed. The 40-byte test object stays; list it as retained in the cleanup inventory.

DATA STATUS: OpenAlex works complete (97,085 records, 96,902 found, 321 not found). OpenAlex authors stopped at the 150k max-records cap (531/1433 units); I am rerunning --stage authors with --max-records 300000. Crossref and ORCID are in progress. dataset-engineer: after the fetches, record the actual counts and found rates in the manifest; I will paste the final provenance lines.

## D-11 (2026-11-17): update and decisions (verbatim; the human labelled this message "D-10", which was already used, so it is recorded as D-11)

UPDATE + DECISIONS (record as D-10 in decisions.md, Edit tool, append)

== DECISIONS ==
1. Snapshot tag permission: (a) APPROVED (security approval, rule 3). Add rds:AddTagsToResource on cluster-snapshot:scholarchain-dev-* to the neptune-restore policy and include it in today's bootstrap apply.
2. Backlog: m2, m4, n2, n3 -> Phase 17. CONFIRMED.

== ORCID FETCH BLOCKER (dataset-engineer, Python only; scope-freeze exception: run-blocking fix) ==
The fetch stops on the first deprecated record: https://pub.orcid.org/v3.0/0000-0001-5151-6929/record -> HTTP 301 "This account is deprecated. Please refer to account: https://orcid.org/0000-0002-5851-4261". Rerunning hits the same iD, so it cannot resume past it.
Fix the ORCID path in fetch_enrichment:
- Treat these as per-iD outcomes, not fatal errors:
  - 301 (deprecated/merged): record the redirect target iD as metadata, but do NOT follow it or add it to the selection;
  - 404 (not found);
  - 409 (locked/deactivated).
  Count them as found=false with an outcome code (DEPRECATED / NOT_FOUND / LOCKED) in the unit output and provenance, the same way not_found works for OpenAlex and Crossref.
- Keep 429 and 5xx retryable with backoff; any other 4xx stays fatal.
- Finished units stay resumable. No change to the selection (selected_ids_sha256 a7aafd895ccb84a880a940ab802fadb08b413695826abae27ca08059201a1296).
- Self-tests for 301/404/409/429; run the dataset selftest suite.
- Manifest: record that deprecated/merged iDs are excluded, not followed.
This may run DURING gate 2 (Python only, no sbt, nothing CPU-heavy). Tell me when it is done; I rerun the same command.

== DATA STATUS (REAL-DATA) ==
- DBLP: snapshot dblp-2026-11-01 (md5 matches the published value; sha256 0376ad019b216553faff0a14e1757b2d4c7a3b84c1beacf0511ef83695211b18). Subset dblp-subset-v1 = ds-db-net-core-2015-2023 with conf/wdag, 128,800 works; nested n10000/n30000/n100000 built; uncompressed materialize running now.
- OpenAlex works complete: 96,902 of 97,223 DOIs found (321 not found), units 974/974, sha256 fc2aad9787fd81d981fb54725e6a42da5474429284d5aa1d2721c4e09a31ff15.
- OpenAlex authors complete: 143,202 records, units 1433/1433 (first run stopped at the 150k max-records cap; resumed with --stage authors --max-records 300000), sha256 665814e635c36ff075f65b4c12510e33053defb36b018b8bbbf5429bde52860b.
- Crossref complete: 96,152 of 97,223 found (1,071 not found), units 1945/1945, sha256 fe692ea0092327557497d2f2d782f9950d0cb5e1aee38a41211e3449e025da40.
- ORCID: selection 20,000 iDs (11,354 priority from n10000 + 8,646 hash fill, 59,159 available). Blocked on the fix above.
- Pending after ORCID: filter-enrichment for the 3 sizes, then the S3 uploads. The DBLP uploads go after gate 2.

== ORDER TODAY ==
1. Me: gate 2 now (sbt -batch check, foreground, idle machine), then verify-tests-ran --check.
2. Me: commit change set 2; then I confirm the hash table (run sheet aff9438f…, S2 e90d37c8…, A f7d2cf58…) against the commit SHA.
3. Me: spike 7 rerun with spike-nova-v5-fix (USD 1.00 cap, 3500 ms pacing). Pass: D01 and TF01 ANSWERED, no PLANNER_OUTPUT_REJECTED.
4. Me: bootstrap plan -> I paste the summary for review -> apply. Then the dev plan with --set-var keep_final_snapshot=true. Give me the exact commands for both, in run-sheet form, now.
5. Me: ORCID rerun after your fix -> filter-enrichment -> the S3 uploads (DBLP + enrichment). Confirm the exact upload targets match what the S1 run sheet's pipeline template reads.
6. S1 starts TODAY if the bootstrap apply is done by ~1 PM CST; otherwise S1 moves to Wed Nov 18 and S2 to Thu Nov 19. Once I confirm, fill in a concrete start time and latest-teardown time in the run sheet.

Scope freeze stays in effect. Do not run sbt while my gate 2 is running.

## D-12 (2026-11-17): gate 2 run 1, rerun, S1 date (verbatim)

Gate 2 run 1: 1 failure, services.QuerySpec "504 TIMEOUT only when the request deadline is used up before the run is accepted" (QuerySpec.scala:256): taken.await(10s) false, "the server never took a deadline". This is the known load flake; the run took 65 min vs the usual ~23 because the machine was busy. Every other suite is green (crossModuleTests 1959/1959, storage 1730, rag 803, etc.). Isolated rerun: PASS (.ops/queryspec-rerun.log).
I am rerunning gate 2 NOW on an idle machine. Do NOT run anything (no sbt, no fixture suite, no dataset work) until I report back.
After it passes: full fixture suite (~40 min) -> I commit -> spike 7 rerun -> bootstrap plan/apply.
Backlog (Phase 17, test-engineer): make this QuerySpec case deterministic, so its latch does not depend on machine load (it has failed a gate twice).
Report the ORCID fix status.
S1 moves to Wed Nov 18 ~9 AM; update the run sheet's start and latest-teardown times.

Orchestrator note (not part of the verbatim message): QuerySpec is modules/services/src/test (service-engineer's test tree, docs/agents.md carve-out), so the Phase 17 backlog item is routed to service-engineer, not test-engineer. The run-sheet time update is held until the human reports that gate 2 finished, per "Do NOT run anything".

## D-13 (2026-11-17): gate 2 passed, go for fixtures, S1 times (verbatim)

Gate 2: PASS on rerun (idle machine, 36 min). services 203/203 (QuerySpec green), crossModuleTests 1959/1959, storage 1730/1730, rag 803/803, plus 168, 135 and the rest; markTestRun wrote the marker; verify-tests-ran: FRESH. Logs: .ops/gate2.log (run 1, QuerySpec load flake), .ops/queryspec-rerun.log (isolated 14/14), .ops/gate2-rerun.log (PASS).
GO: run the full fixture suite now (~40 min). I will commit change set 2 only after it passes; give me the expected commit file list summary when it finishes.
While it runs I do network-only work: the ORCID rerun if dataset-engineer's fix is done (tell me now, with the exact command if it changed), then filter-enrichment and the S3 uploads.
Then, in run-sheet form: the spike 7 rerun command (spike-nova-v5-fix), the bootstrap plan command, and the dev plan command with --set-var keep_final_snapshot=true.
S1: Wed Nov 18, start 09:00 CST, latest teardown start 15:00 CST. Update the run sheet.

Orchestrator check (not part of the verbatim message, D-13): `bash .claude/hooks/verify-tests-ran.sh --check` printed "FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source." rc=0 (2026-11-17).

## D-14 (2026-11-17): data complete (verbatim)

DATA COMPLETE (REAL-DATA) — all uploads done and verified.
- ORCID complete: 19,911 of 20,000 found (89 not found: DEPRECATED 45, LOCKED 15, NO_PUBLIC_NAME 29), units 800/800, sha256 9bf97f49d632ad462217e2bfa6f15302fadf525eeb288ae20c51f9179cea4869. Retrieved 2026-11-16T07:27Z to 2026-11-17T23:03Z.
- Enrichment snapshot_date E=2026-11-16 for all three sources (OpenAlex and Crossref fetched 2026-11-16 UTC; ORCID started then). Record ORCID's actual completion date in the manifest.
- filter-enrichment run; all uploads done to s3://scholarchain-dev-raw-529607358843.
- Verify:
  subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/size=n10000/dblp-subset.xml   5,859,408 bytes
  .../size=n30000/dblp-subset.xml   17,573,844 bytes
  .../size=n100000/dblp-subset.xml  58,554,170 bytes
  subset/openalex/snapshot_date=2026-11-16/ size= objects: 24; crossref: 12; orcid: 12.
  Raw: raw/dblp/snapshot_date=2026-11-01/ (dump, DTD, sidecars) and raw/.../subset_rule=dblp-subset-v1/size=*/dblp-subset.xml.gz.
- At split.maxsize 8 MiB, expect 1 / 3 / 8 mappers for n10000 / n30000 / n100000. experiment-engineer: record the expected vs observed mapper count per size in experiment A.
- dataset-engineer: update the manifest with all counts, found rates, sha256s, retrieval dates and the ORCID outcome codes; validate-datasets.sh --strict must pass; include it in the change set 2 commit.
- Confirm the S1 run sheet's pipeline-input parameters (DBLP input path, DTD path, ENRICH_*_PREFIX, SIZE) match these exact prefixes.

STATUS REQUEST: has the full fixture suite passed? If yes, give me the commit check list and I commit change set 2 now; then the spike 7 rerun and the bootstrap plan commands in run-sheet form. S1 is Wed Nov 18, 09:00 CST.

Orchestrator note (not part of the verbatim message): the Hadoop FileInputFormat rule (cut while remaining/split > 1.1; agent-reports 63 and 64) gives 1 / 2 / 7 mappers at 8 MiB for these sizes (n30000: 17,573,844 / 8,388,608 = 2.09 -> one cut, remainder ratio 1.09 <= 1.1 -> 2; n100000: 6 cuts, remainder 8,222,522 bytes ratio 0.98 -> 7); 1 / 3 / 8 is plain ceil. Both are recorded as expectations; the S1 launched-maps counter decides. Correction (agent-report-73 follow-up 4, exp-x8): plain ceil at 8 MiB is 1 / 3 / 7 (ratios 0.698, 2.095, 6.98); 1 / 3 / 8 results from a split of 8,000,000 bytes (decimal MB), under both the ceil and the 1.1 rule. The configured split is 8,388,608.

## D-15 (2026-11-17): strict validation, ORCID requests, A12 (verbatim; the human labelled this message "D-11", which was already used, so it is recorded as D-15)

DECISIONS (record as D-11):
1. --strict: commit change set 2 with the non-strict PASS. dataset-engineer marks Semantic Scholar "not selected (D-01 decision 2)" now (text only). The remaining strict cleanup (65 UNVERIFIED primary-source reads + the journals/corr share in the full dump) moves to Phase 17 as a required task, and is listed in docs/limitations.md until done. Post the final manifest hash.
2. ORCID 79,707 requests for 20,000 iDs: recorded as is. Phase 17 backlog: break down requests per outcome in the provenance (retries vs sections).
3. A12: restate it in one line with your recommendation; I do not have it on my side.

STATUS REQUEST before I commit: did the full fixture suite (all ~40 min) pass after the review-06 script fixes? Give me the result line. If it passed, post the final commit checklist (expected file groups, the three __pycache__ files excluded) and I commit immediately. Then I run spike 7 (v5-fix) and the bootstrap plan.

## D-16 (2026-11-17): change set 2 committed, line-ending fix, A12 accepted (verbatim)

Committed change set 2: 0d07616. The disk hashes match the approved table, but the HEAD blobs differ for four files because of line endings (CRLF on disk, LF in git):
  experiments/S1/run-sheet.md   disk 9018fe9e  HEAD 1a220bdb
  experiments/A/manifest.yaml   disk f9aef2fd  HEAD f6f7328b
  experiments/S2/session.yaml   disk e6af0388  HEAD 73ca7c8f
  load-tests/plans/D-plan.json  disk dea69c95  HEAD bc740252
  (datasets/dataset-manifest.yaml matches: 05565c36)
FIX TONIGHT, before S1 (infra-engineer + experiment-engineer, small):
1. Report exactly how run-experiment.sh and the run-sheet hash checks compute hashes (working copy, HEAD blob, or both) with file:line.
2. Add .gitattributes with "* text=auto eol=lf" plus explicit eol=lf for *.yaml *.yml *.json *.md *.manifest *.py *.sh *.txt *.tf *.tfvars *.hcl *.scala *.sbt, then git add --renormalize for the affected paths so the working copy and HEAD are byte-identical (LF).
3. Recompute the hash table from the committed blobs and give it to me, with the git commands for one follow-up commit. I commit it and approve the new table.
4. Confirm the scripts and Python tools still run with LF endings under Git Bash (they should).
Also: add __pycache__/ to .gitignore in the same commit.
A12 ACCEPTED: S1 teardown starts no later than 14:37 CST (20:37 UTC), or immediately if A4/A5/A11 fires; S1 cap stays USD 5.50.
I am running spike 7 (v5-fix) now in parallel (sbt, a single test); do not run sbt until I report back.

Orchestrator notes (not part of the verbatim message): (1) the repository-root .gitattributes and .gitignore are build-engineer's (docs/agents.md ownership map, amendment A-1), so item 2's file edits and the .gitignore line route to build-engineer, not infra; .gitattributes already exists with the A-1 content (it already sets eol=lf for *.md, *.yaml, *.yml, *.json, *.sh, *.scala, *.sbt, *.tf, *.hcl) and core.autocrlf=true. (2) Subagents never stage or commit, so `git add --renormalize` and the commit are the human's commands. (3) Orchestrator check: experiments/S1/run-sheet.md on disk is "ASCII text ... with CRLF line terminators" (file(1)), disk sha256 9018fe9e..., HEAD blob 1a220bdb...; the eol attributes act on checkout, so files rewritten by tools after checkout keep CRLF on disk until converted.

## D-17 (2026-11-17): follow-up commit, hash table approved, spike 7 pass (verbatim)

Follow-up commit dcfc740: .gitattributes (eol=lf), .gitignore (__pycache__), decisions.md D-15/D-16, reports 81-83. LF conversion done (rm + git checkout for the files with CR under experiments/ and load-tests/). Verified from a Linux view of the same folder: 0 files with CR; Git Bash grep reported a spurious count. Spot checks match HEAD: run-sheet 1a220bdb, D-plan bc740252, A f6f7328b, S2 73ca7c8f; git status clean.

HASH TABLE APPROVED as posted (HEAD blobs at 0d07616, unchanged by dcfc740), including D plan bc740252 replacing dea69c95. If writing the approved values into approved_manifest_sha256 / approved_plan_sha256 needs me, give me the exact commands.

Spike 7 (spike-nova-v5-fix): PASS. EXIT=0; .ops/spike7-fix.log; tests/target/bedrock-spike/spike-2026-11-18T032904812249900Z.json. PLAN 15/15 schema-valid, SYNTHESIZE 10/10, retries 0, cost USD 0.058, p50 1047 ms, p95 3012 ms. ANSWERED 11/15 incl. D01 and TF01; R01/B01 NO_EVIDENCE (fixture); A01/U01 CLARIFICATION_NEEDED (ambiguous names, correct behaviour). No PLANNER_OUTPUT_REJECTED. D-07 CLOSED on FIXTURE; REAL-DATA confirmation is the S1 smoke.

A12 ACCEPTED: S1 teardown starts no later than 14:37 CST (20:37 UTC), or immediately if A4/A5/A11 fires; S1 cap stays USD 5.50.

NEXT: give me, in run-sheet form, the exact commands for:
(1) the bootstrap plan, with the -out plan file and which tfvars file holds budget_alert_emails (it must be git-ignored);
(2) the bootstrap apply of that saved plan;
(3) the snapshot_label fix in .ops/dev.tfvars;
(4) package.sh (Docker Desktop running, DOCKER_CONFIG workaround, ECR login);
(5) the dev plan with --set-var keep_final_snapshot=true, and what the summary must show (adds/changes/destroys, no stateful destroy).
I run them tonight and paste each plan summary for review before applying. S1 starts Wed Nov 18 09:00 CST.

## D-18 (2026-11-18): S1 manifest values (verbatim; the human labelled this message "D-17", which was already used, so it is recorded as D-18)

DECISIONS FOR exp-x11 (record as D-17; answers to agent-report-88's list):
1. dataset_snapshot: dblp-2026-11-01. CONFIRMED.
2. config_version: cfg-v1.
3. approval_ref: emr manifest -> docs/agent-runs/phase-15/human-gate.md#s1-exp-a-emr ; smoke manifest -> docs/agent-runs/phase-15/human-gate.md#s1-exp-a-smoke. I created that file (human-owned); include it in the combined commit unchanged.
4-6. Run-ID recipe APPROVED: run:v1:<first 32 hex of sha256('scholarchain-s1|dblp-2026-11-01|<size>|attempt1')> for n10000, n30000, n100000; a retry increments attemptN.
7. Account ID in bucket names: ALLOWED in the experiment manifests only (private repo; the manifests are run evidence and must match the commands exactly). Record the rationale in docs/limitations.md; Phase 17 checks that no other source file hardcodes it.
8-10. RAW_SUBSET_PREFIX / RAW_DBLP_PREFIX / ENRICH_*_PREFIX: the exact uploaded prefixes in s3://scholarchain-dev-raw-529607358843/ per D-14 and my upload verification (dblp snapshot_date=2026-11-01, subset_rule=dblp-subset-v1; enrichment snapshot_date=2026-11-16, subset_rule=<ds>-subset-v1).
11. SNAPSHOT_OPENALEX / CROSSREF / ORCID: 2026-11-16 for all three (D-14). ORCID's completion date 2026-11-17 stays in the manifest provenance only.
12. ER_DECIDED_AT: 2026-11-18T00:00:00Z.
13. GRAPH_WINDOWS: 2015-2018,2019-2023,2015-2023. CONFIRMED.
14-15. GRAPH_POLICY_VERSION / IDENTITY_POLICY_VERSION: use exactly the values already in the api's extra_environment (cite file:line) so they match. If none are set there, use graph-policy-v1 and identity-policy-v1 and set the api to the same values in this commit.
16. BRIDGE_SAMPLE_SIZE: the Spark module's default (cite file:line); if there is none, 256. Report the expected bridge-stage runtime at 100k against the session limit.
17. BRIDGE_RANDOM_SEED: 42.
EMR-phase stop figure: 3.60 stays (two clusters), provided S1's total projected spend stays <= USD 5.50; otherwise tell me which size to drop first.

GO: exp-x11 fills both manifests and reports their sha256 values. Then give me ONE combined commit command list (scripts/template/fixtures from review-07 + filled manifests + human-gate.md + reports 84-88), and right after it the bootstrap plan/apply, snapshot_label fix, package.sh and dev plan commands in run-sheet form, with the expected plan summaries. Never commit between package.sh and the dev plan.
S1 start: 09:00 CST if all prep is done by ~02:30; otherwise I move S1 to 11:00 CST, latest teardown start 17:00 CST, and you update the run sheet.

Orchestrator notes (not part of the verbatim message): items 14-15 — the api's extra_environment lives only in the human's untracked .ops/dev.tfvars (human-local; agents do not read it), and per agent-report-84 item 3 it currently holds the Phase 14 smoke values graph-policy-smoke-v1 / identity-policy-smoke-v1, which must not be carried into a real run; so the "none set" branch applies: graph-policy-v1 and identity-policy-v1, and the human sets the same two values in .ops/dev.tfvars (untracked, so not part of the commit). Item 16 — reference-v1.yaml has no bridge default (null, agent-report-86); a Spark-module default is being checked read-only.

## D-19 (2026-11-18): cost option, hash table, S1 time (verbatim; recorded 2026-11-20 after the human's write go, D-21 item 6)

D-19: (b) APPROVED: keep n10000/n30000/n100000; the stop rules hold the USD 5.50 cap (n30000 dropped mid-run if the n10000 canary exceeds 2x its estimate; A12 teardown start moves earlier if the EMR phase reaches 3.60).
HASH TABLE APPROVED: exp-a-emr.manifest 8df1b313…, exp-a-smoke.manifest a35f70b1…, A/manifest.yaml bb943295…, S1/run-sheet.md aaa204eb…, pipeline-input-template.json 76e96bd5… (rest of the exp-x9 table unchanged).
S1 MOVED: T0 = 11:00 CST Wed Nov 18; latest teardown start 17:00 CST (A12 cost-driven: 16:37, or 15:47 if the EMR phase reaches 3.60). Update the run sheet text if it states T0, without changing the approved hash if T0 is only a parameter; otherwise give me the new hash.
Committing now, then bootstrap, .ops/dev.tfvars, package.sh, dev plan. I will paste the plan outputs.

Orchestrator note (not part of the verbatim message): the run sheet states T0 as text, so it was NOT edited (its hash stays approved; no script hashes it, agent-report-81); D-19 is the authority for the new T0 and every step is read T0-relative (T0 = 11:00 CST = 17:00 UTC).

### D-19 continued (2026-11-18, human messages the human asked to record with D-19; verbatim)

Bootstrap applied (plan .ops/bootstrap-dev-6.tfplan): Apply complete! Resources: 6 added, 5 changed, 0 destroyed. Created: apply-neptune-restore, apply-lifecycle, ops-read-observe (+ attachments). Updated in place: cleanup delete-service/delete-network, stack boundary (5,971 chars), tf-apply role, scholarchain-project-budget (limit 23.7, alerts 50/80/100 actual + 100 forecast). Outputs recorded in .ops/bootstrap-dev-6.plan.txt and the terminal.
Commit b79103c (S1 manifests filled; hashes 8df1b313 / a35f70b1 / 76e96bd5 verified). decisions.md D-19 is uncommitted; I stash it before package.sh.
Resuming at 09:30 CST: .ops/dev.tfvars edit -> stash -> package.sh -> dev plan (I paste the greps). S1 T0 11:00 CST.

Budget 23.7 is DELIBERATE (amendment M6): USD 25 gross project total minus USD 1.28 of Sep-Oct usage = 23.70 for the November monthly budget, include_credit=false. A-3's 25 total / 22 hard stop are unchanged. The extra 6 add / 5 change were the unapplied change set 1 bootstrap items, approved in D-03 (1a-1d), D-07 (items 1-8) and M6; do the read-only reconciliation after the dev plan as you proposed.
.ops/dev.tfvars edited (snapshot_label dblp-2026-11-01, graph-policy-v1, identity-policy-v1, GRAPH_WINDOWS removed; check grep clean). decisions.md stashed. package.sh running.

package.sh OK: image scholarchain-dev-services:b79103c84ecfa205e8605070e1fcda8eec77c71c digest sha256:a877143d4f1b73e85af6ccd9a380a6573b1e65cd7a383b7c52a26ae752113a9c; jars under emr-code/env=dev/scope=bounded/jars/b79103c8…/; manifest .ops/dev/package-b79103c84ecf/package-manifest.env.
Dev plan reviewed and APPROVED: .ops/dev/b79103c84ecf-20261118T081910Z, plan_sha256 10be36a57e6658dba1db4a7fb91c567c53cf3c7db86b06c4bf0d8677a0800125, manifest_sha256 69cc57388dcec53e55403d02a338df86107c14c63180c635fbef8e24bb3adb16. 167 add / 5 change / 0 destroy / 0 replace; Neptune created with skip_final_snapshot=false and no snapshot_identifier; SQS maxReceiveCount 3->5; graph_count role, policy and task definition created; embedder args present. The state-machine definition is not visible in the plan text (holdout-modulus not greppable): add a post-apply check to the run sheet (describe-state-machine | grep 55 and holdout-modulus 11) before the pipeline start.
NOT applying now (overnight cost). The apply is the first S1 step at T0 11:00 CST, using the deploy.sh command from plan.sh. decisions.md stays stashed until after the apply. Record D-19, the bootstrap mapping and this review after the apply.
Give me the S1 run sheet's first 30 minutes as an exact command list (apply foreground -> outputs re-indent -> verify -> state-machine check -> smoke), with the expected output for each.

Corrections to the S1 first-30-minutes list before T0 (from the proven Phase 14 procedure in the handoff):
1. Profiles: the apply runs with AWS_PROFILE=scholarchain-dev-tf-apply; verify with AWS_PROFILE=scholarchain-dev-ops-read; the state-machine describe with ops-read (or scholarchain if ops-read lacks states:DescribeStateMachine; say which). Write the exact export lines into each step.
2. API tasks: terraform.tfvars has api_min_tasks = 0, so after the first apply there are no API tasks. Phase 14 needed a SECOND plan/apply with --var-file .ops/dev-tasks.tfvars (api_min_tasks = 1 only), a 3-minute wait, then `deploy.sh verify --env dev --allow-zero-tasks` before the smoke. Check the S1 run sheet against this: is the API-on step there, and in what order relative to the EMR phase and the loaders? If the fixtures smoke at step 3 needs the API, insert the API-on plan/apply before it, with its own expected plan (only min_capacity 0->1; no other change), and update the time budget. If the API should stay at 0 until after the loaders to save cost, move the fixtures smoke to after API-on and say so.
3. smoke-test.sh must run with --local-port 18080 (local Apache owns 8080). Fix it in every smoke command (4.3 and 4.9).
4. Confirm that the embedder and worker start at 0 tasks and only scale in S2, and that nothing in S1 needs them.
Post the corrected first-30-minutes list (and any later step these changes touch), with expected output and stop conditions. I run it at 10:50; T0 stays 11:00 CST.

Corrected list APPROVED with one fix in 4.8b: the API-on plan must carry the same --set-var keep_final_snapshot=true as the base plan, otherwise Terraform reverts the Neptune final-snapshot setting (a Neptune diff, which trips your own stop rule, or loses the S1 snapshot if applied). Corrected command:
  bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars --var-file .ops/dev-tasks.tfvars --set-var keep_final_snapshot=true
Expected plan: exactly 1 in-place change (API min_capacity 0->1), 0 add, 0 destroy, no Neptune/SQS/IAM diff. Also confirm .ops/dev-tasks.tfvars holds only api_min_tasks = 1 (I will cat it at 10:50).
Check every other plan in S1 and S2 for the same omission (S2 restore apply, any later API-off plan, teardown) and list the exact commands with the set-var.
Fold 4.8b/4.8c into the run sheet after the session as planned. T0 stays 11:00 CST.

APPROVED (record with D-19 after the session):
- The plan table as written, incl. both set-vars on every S2 plan.
- S2 recommendation 1: API on in the S2 base plan (.ops/dev-tasks.tfvars included).
- S2 recommendation 2: keep_final_snapshot=true in S2 too; both snapshots are deleted in the final FULL cleanup after grading evidence is archived.
- S1 teardown stop rule: if the destroy plan for aws_neptune_cluster.this does not show skip_final_snapshot = false, stop.
dev-tasks.tfvars confirmed: api_min_tasks = 1 only.
Fold 4.8b/4.8c, the plan table and the snapshot-name lookup into the run sheet and S2 session file after S1; I approve the new hashes before S2.
T0 11:00 CST.

Orchestrator note (not part of the verbatim messages): the bootstrap-dev-6 apply (6 add / 5 change) maps to change set 1 approvals D-03 1a-1d, D-07 items 1-8 and M6 per the human; the read-only reconciliation by infra-engineer is still owed. The S1 plan of D-19 was superseded by the incident (D-20) and the re-plan (D-21); the S2 snapshot plan rows are void under D-21 item 7 (one session, no snapshot).

## D-20 (2026-11-19): S1 incident and teardown, cost evidence (verbatim)

S1 INCIDENT + TEARDOWN REPORT (record as D-20; nothing written to the repo by agents until I say so).

1. WHAT HAPPENED
- deploy.sh apply (plan 10be36a5…, commit b79103c) was started at 2026-11-18T09:51Z (03:51 CST), NOT at the agreed T0 11:00 CST. My mistake.
- It failed at ~10:12Z: "invalid Step Functions State Machine definition: SCHEMA_VALIDATION_FAILED: Field 'TimeoutSeconds' is not supported" (module.stack.module.pipeline.aws_sfn_state_machine.this, modules/pipeline/main.tf:812). Evidence: .ops/dev/b79103c84ecf-20261118T081910Z/apply.log.
- Everything else was created (Neptune, VPC, ~14 interface endpoints, ALB, demo instance, ECS services at 0 tasks). The partial stack then ran unattended for ~21 h until teardown on 2026-11-19 ~07:40-07:55Z. Expected extra cost ~USD 8 (Cost Explorer confirmation coming in the morning).

2. ROOT CAUSE (confirmed in the file)
- TimeoutSeconds was set on the two Map states size_map_hadoop and size_map_spark (var.sizes_timeout_seconds, ~main.tf:237 and ~:297). The Amazon States Language does not allow TimeoutSeconds on Map states.
- Not caught earlier because terraform validate and tftest do not validate the rendered ASL, and the plan showed the definition as "(known after apply)".

3. TEARDOWN — what I did
- The first cleanup plan (tf-plan role) failed: AccessDenied on states:ValidateStateMachineDefinition (the provider validates the definition even on plan -destroy).
- A plan with my admin profile then failed on the same invalid definition.
- HUMAN HOTFIX (manual intervention, disclose in human-gate.md and the final report): I deleted the two "TimeoutSeconds = var.sizes_timeout_seconds" lines from the Map states and committed f75ac42 "HOTFIX (human, manual intervention): remove TimeoutSeconds from Map states size_map_hadoop/size_map_spark (unsupported by ASL); unblocks session teardown; proper fix pending infra-engineer". Inner Task states keep step_timeout_seconds.
- Cleanup plan (admin profile, read-only) in .ops/dev/cleanup-20261119T072331Z: 0 add, 0 change, 153 destroy; no data-tier resource in the destroy list. plan_sha256 318c5317…, manifest_sha256 d5d3ad69….
- cleanup.sh apply (tf-cleanup role, unpiped): VPC, private zone Z08221921A8UT5Z9HSTUA, Neptune instance, service discovery REMOVED; data tier REMAINS by design. The script exited 5 on 117 UNEXPECTED: the known stale tagging-API listings (Phase 14 backlog). log-groups UNVERIFIED (ops-read lacks read access).
- Direct describe checks after teardown: Neptune clusters none; VPCs (tag Project=scholarchain) none; load balancers none; VPC endpoints none; EC2 instances none.
- Snapshots: only scholarchain-dev-bounded-graph-final-20261118095338 (manual, available), a snapshot of the EMPTY cluster (its timestamp is the cluster creation time, not the teardown). The automated rds: snapshot is already gone. It must be deleted before S2 so the restore lookup cannot pick it up: give me the exact delete command.

4. WORK FOR TODAY (Thu Nov 19), in order. Scope freeze still applies; these are run-blocking fixes.
a. infra-engineer — proper state-machine fix:
   - a supported whole-size time bound (e.g. TimeoutSeconds on the outer createCluster/addStep Task states, or an execution-level bound), never silently dropping the limit;
   - terraform fmt;
   - a tftest that fails if TimeoutSeconds (or any field the state type does not allow) appears on Map/Parallel/Choice/Pass/Wait/Succeed/Fail states;
   - a pre-apply check I run: render the definition and call `aws stepfunctions validate-state-machine-definition` (read-only), with the exact command added to the run sheet before every apply;
   - bootstrap: add states:ValidateStateMachineDefinition (read-only) to the tf-plan role, so plan -destroy and the pre-check work under tf-plan. Small bootstrap plan for me to review.
   - code-reviewer pass; then I run the affected test suites (or gate, if Scala changed) and commit.
b. Budget re-plan (experiment-engineer + infra-engineer): I paste Cost Explorer for Nov 17-19 in the morning. Assume ~USD 20 gross already used of the USD 25 limit (hard stop 22) until the numbers say otherwise. Give me 2-3 options for what still fits, each with cost, time and what is lost from the rubric, e.g.:
   - ONE combined session: apply -> EMR n10000 + n100000 (drop n30000) -> Neptune load -> ~100 priority vectors -> real-data smoke -> a reduced C/F/D/E (D at 1/5 only) -> teardown, no snapshot needed if C/F/D/E run in the same session;
   - EMR + load + smoke only (A), with C/F/D/E reduced to the minimum the spec requires (one scale-out and one scale-in event, one failure/recovery).
   Include the laptop vector load (no stack cost) and say which option you recommend.
c. New schedule to the deadline (Nov 25, 11 PM CST) with Phase 16 and 17 compressed, and the Phase 17 documents that do not depend on results started as early as possible.

5. RULES FROM NOW ON
- An apply is started only at the agreed T0, after I confirm I will stay through the whole session.
- Every failed apply is followed by an immediate session teardown, never left up.
- No AWS calls by agents. Do not run sbt until I say the machine is free. Write nothing to the repo except the fixes in 4a until I approve.

### D-20 continued (2026-11-19, verbatim)

COST EVIDENCE (Cost Explorer, Usage only): Nov 17 0.12, Nov 18 5.50, Nov 19 2.39 (partial). Gross project usage ≈ USD 19.8 (Sep+Oct 1.28, Nov 1-11 10.04, Nov 12-16 ~0.5, Nov 17-19 ~8.0). The incident cost ≈ 7.9.
Remaining under USD 25: ~4.3 after ~0.9 of idle through Nov 30. Raise the A-3 hard stop from 22 to 24 (pause point 23); factory-engineer prepares the text for my ratification.
I am emailing the instructor about the incident and asking for headroom (up to ~27); plan as if the answer is no.
Re-plan for ONE combined session, hard cap USD 3.50, max 4.5 h wall clock:
- apply (after the proper state-machine fix + validate-state-machine-definition pre-check), EMR n10000 (canary) + n100000 (drop n30000), Neptune load, ~100 priority vectors, real-data smoke;
- a minimal elasticity/failure set in the same session: one embedder scale-out and scale-in (C with ~300 hold-out chunks), F (one poison message to the DLQ + one task stop), D at concurrency 1/5 on deterministic endpoints plus 1 LLM level, E only if time remains;
- no Neptune snapshot (single session), teardown immediately after;
- the laptop vector load (~10k) runs after teardown (no stack cost).
Give me the run sheet for that session with cost at each step, the stop rule at USD 3.50, and what is lost from the rubric versus the full plan. Also give me the delete command for snapshot scholarchain-dev-bounded-graph-final-20261118095338 (empty cluster). And the proper state-machine fix status (item 4a of D-20).

Orchestrator notes (not part of the verbatim messages): the state-machine fix (item 4a) is agent-reports 93 and 96 with review-report-08 (REQUEST_CHANGES) and review-report-08-recheck (APPROVE); the budget options are agent-reports 92 (exp-x12) and 94 (exp-x13); the A-3 text prepared by factory-engineer (agent-report-95) is superseded by D-21 item 2 (A-3 edit and ratification moved to Phase 17). The incident report is docs/incidents/ (incident-responder).

## D-21 (2026-11-20): decisions (verbatim)

D-21 DECISIONS:
1. Fix committed: [SHA]. Bootstrap-dev-7: [plan line]; applying after review.
2. Budget: I explicitly approve going past the A-3 USD 22 hard stop for this ONE session: new hard stop USD 24.5 gross, pause point 23.5, session cap USD 3.50. Record it now; the A-3 text edit and ratification move to Phase 17 (no restart needed today).
3. Size plan: I do not approve n10000-only yet. Give me, in one table, the cost and time of:
   (a) n10000 only;
   (b) EMR at n10000 (canary) + n100000 on the same two clusters, but the Neptune load + smoke from the n10000 run only (reduced graph scope), so Hadoop/Spark still process ~100k real works and show 1 -> ~7 mappers;
   (c) n10000 + n100000 with the full 100k Neptune load.
   I lean towards (b): it keeps the core ">=100k real DBLP works through Hadoop/Spark" criterion and the multi-size measurement at almost no extra cluster cost, and cuts the expensive part (the 100k load). Recommend one with numbers.
4. D waiver: DECLINED as you recommend; keep D minimal (deterministic endpoints at 1/5 + one LLM level).
5. Snapshot scholarchain-dev-bounded-graph-final-20261118095338 (empty cluster): I delete it myself tonight.
6. WRITE GO: record D-19, D-20, D-21, the S1 incident report under docs/incidents/ (it is a real incident: unattended partial stack, root cause, hotfix, cost), and archive reports 92-96 incl. reviews 08 and 08-recheck. Give me one commit command list.
7. SESSION DATE: Sat Nov 21, T0 [time I confirm]. Hard wall clock 4.5 h. Teardown immediately after; no snapshot.
8. SCHEDULE TO DEADLINE: Sun Nov 22 Phase 15 close + Phase 16 (offline, from session data); Mon Nov 23 Phase 17 docs + final report; Tue Nov 24 video, release manifest, final review, tag; Wed Nov 25 buffer and submit.

Orchestrator notes (not part of the verbatim message): item 1 placeholders ([SHA], [plan line]) are as written by the human; at 2026-11-20 HEAD was f75ac42 and the state-machine fix was still uncommitted in the working tree. Item 4: the existing load generator only issues POST /v1/query (agent-report-94), so "deterministic endpoints" is not available without the declined waiver; D runs at levels 1 and 5 with the existing generator. Item 2 is a one-session human approval; until the A-3 text is revised and ratified, docs/agents.md still states pause 18 / hard stop 22, and this D-21 item 2 is the authority for crossing them in this one session only. The human's stash stash@{0} holds an earlier uncommitted copy of D-19 only; this entry supersedes it, so the stash is to be dropped, not popped.

### D-21 item 1 and item 5 completed (2026-11-20, the human's message, verbatim)

1. Fix committed: f6dae97. Bootstrap-dev-7: Plan 0 add / 1 change / 0 destroy (plan-extra gains states:ValidateStateMachineDefinition on *, aws:RequestedRegion = us-east-1); applied. Empty snapshot scholarchain-dev-bounded-graph-final-20261118095338 deleted.

## D-22 (2026-11-20): Saturday session decisions (verbatim)

SATURDAY DECISIONS:
1. Size plan: choose (b) [n10000 canary + n100000 through EMR, Neptune load and smoke from n10000 only] IF its projected session total stays <= USD 3.20 (a 0.30 margin under the 3.50 cap) with the measured 0.36/h baseline; otherwise (a) n10000 only. Post the two totals side by side and say which applies. Under (a), record in docs/limitations.md that the integrated run is 10k works, reduced from the instructor-approved ~100k target, justified by actual AWS cost after incident 15-INC-01 (the instructor allowed further reductions on that basis).
2. Split size: 1 MiB for n10000 (~6 mappers). Under (b), 8 MiB for n100000 (~7 mappers).
3. T0: Sat Nov 21 [TIME] CST. I confirm I stay through the whole session, including teardown.
4. Records committed: 302d803. Docs drafts: committed after the repair re-check, before package.sh.
5. Log groups (direct check, admin profile, MSYS_NO_PATHCONV=1): /scholarchain/dev/bounded/api 2,029,889 B; embedder 0 B; embedding-worker 0 B; loader 6,650,384 B; all with 30-day retention. RETAINED (evidence, negligible cost); list them in the inventory as retained with expiry by retention. The incident's log-group open item is CLOSED.
Give me the complete Saturday run sheet as ONE ordered command list (docs commit -> package.sh -> plan.sh with the definition_check -> apply -> ... -> teardown -> laptop vector load), with expected output, cost at each step and the stop rules.

Orchestrator note (not part of the verbatim message): item 1 resolves to (a). The cheapest (b) variant in agent-report-97 is 3.81 (b-lean', no C/F/D) and the full (b) is 4.42, both above the USD 3.20 threshold at 0.36/h; (a) is 2.97. T0 time is still [TIME] as written.

## D-23 (2026-11-21): session go decisions (verbatim)

D-23 DECISIONS:
1. questions-d-v1.json: APPROVED as proposed (8cf99b71…), so D stays in.
2. human-gate.md: anchor #s1-exp-s2-scaling added by me (uncommitted; include it in the commit).
3. Poison order: YES, the clean 0 -> 2 -> 4. experiment-engineer moves the poison after the enqueue; post the new run-sheet and F manifest hashes, and the full final hash table once more.
4. Profiles for run-sheet section 8: plan = scholarchain-dev-tf-plan; apply = scholarchain-dev-tf-apply; read/verify = scholarchain-dev-ops-read; cleanup = scholarchain-dev-tf-cleanup; admin (only where ops-read lacks a read, and for Cost Explorer) = scholarchain. Exports go in each step.
5. T0: Sat Nov 21 12:00 CST (18:00 UTC). I stay through teardown. P1-P3 start at 11:00.
6. Docs drafts (README.md + 7 new docs/*.md): is the documentation-engineer repair + re-check done? If yes, include them in the same commit. If not, give me the exact `git stash push -u` command for those files so the tree is clean for package.sh, and they get committed after the session.
7. P3: I give my written go past USD 23.5 gross for this session only, up to the 24.5 hard stop.
Then give me ONE final commit command list covering everything (experiments, load-tests, limitations, incidents, human-gate, decisions, reports, and docs if ready).

Orchestrator note (not part of the verbatim message): item 6 — the README.md and the seven docs drafts (api-reference, architecture, data-lineage, demo-script, runbook, threat-model, tool-versions) were not produced or reviewed in this orchestrator session, so no repair or re-check of them is evidenced here; they are stashed for the session and committed after it, once reviewed.

## D-24 (2026-11-21): profiles confirmed, session commit (verbatim; recorded after the session, when writes were allowed again)

Profile: CONFIRMED, scholarchain for S6/S8/S9/S12/S13 and stop-execution, as in Phase 14 (no dedicated application profile exists). Record it as a Phase 17 limitation: no least-privilege operator role for experiment execution.
Committed: [SHA]; hashes verified against the final table; docs drafts stashed ("phase-17 docs drafts…"), restored after the session.
P1 starts 11:00 CST, T0 12:00 CST. Post nothing that changes files before then.

Committed: ee492b0 (21 files); all 8 hashes verified against the final table (8acf0c8f, ddbed55a, b441d67a, 23a90fbb, ff2db713, 8c8a8f11, 8cf99b71, ec665eb3); tree clean; docs drafts stashed. P1 at 11:00 CST, T0 12:00 CST.

SESSION LIVE: deploy.sh apply ran at T0 = 2026-11-21T07:14:13Z (01:14 CST), not 12:00. Apply complete: 158 added, 0 changed, 0 destroyed; state machine created; outputs written. I am continuing the session now and stay through teardown.
All run-sheet times are now relative to T0 = 07:14Z: CP1 T0+1:35 = 02:49 CST; latest teardown start T0+3:50 = 05:04 CST (11:04Z); 4.5 h end 05:44 CST.
Give me S2 onward as exact commands, one step at a time, starting now.

Orchestrator note (not part of the verbatim messages): the apply was again started before the agreed T0 (12:00 CST, D-23 item 5), contrary to D-20 item 5 ("An apply is started only at the agreed T0"); the human stayed through teardown.

## D-25 (2026-11-21): session 2 result and work for today (verbatim)

STATUS (Sat Nov 21, 11:15 CST). Record as D-25 when writes are allowed (they are allowed now; no session is running).

1. SESSION 2 RESULT: apply at 07:14Z (01:14 CST) succeeded (158 added; state machine created and checked: '55', holdout '11', VectorLoadChoice, VectorLoadPriority). Verify: api not ready (no graph yet, tolerated per S2), worker desired 0 (by design), embedder idle-scale-in alarm (expected). Scaling-evidence step started, then stopped by me. S6 EMR execution dev-ee492b089463-20261121T074337Z FAILED after 479 s.
2. ROOT CAUSE: cluster H j-02513402H4V0FTJO20OC started fine (EMR network, IAM, release label OK). Step hadoop-n10000 (s-04129601KRVQXA9X8SA6) FAILED: IllegalArgumentException "requirement failed: unknown stages: \"scholarchain.hadoop.HadoopPipeline\", \"-D\", …". The custom-JAR step passes MainClass while the Hadoop jar manifest already declares Main-Class, so `hadoop jar` runs the manifest class with the class name as argv[0]; the -D generic options are then not parsed and everything is read as stage names. Log: s3://scholarchain-dev-bounded-artifact-529607358843/logs/env=dev/scope=bounded/emr/j-02513402H4V0FTJO20OC/steps/s-04129601KRVQXA9X8SA6/stderr.gz. Raw notes in .ops/S1/raw/.
3. TEARDOWN: cleanup-20261121T082146Z, 158 destroyed, no data-tier destroy. Direct checks this morning: no Neptune, VPC, ALB, endpoints, instances or active EMR clusters. Tree clean. Session 2 cost ≈ USD 1 (to be confirmed in Cost Explorer).

4. WORK TODAY, in order:
a. FIX (infra-engineer / build-engineer / test-engineer): choose (a) drop MainClass from the Hadoop step (state machine + input template) and rely on the manifest, or (b) remove Main-Class from the Hadoop jar manifest and keep MainClass; justify. Prove with a local test that the EXACT EMR argv (`hadoop jar <jar> [MainClass] -D k=v … stage1 … stage6`) reaches HadoopPipeline with the -D options parsed as generic options and the stages read correctly. Add a fixture/tftest that fails if both MainClass and a manifest Main-Class are used. Check the ER step and the Spark step argv the same way (ER: command-runner + er-step.sh args; Spark: spark-submit args), because the same class of bug could be waiting there.
b. LOCAL REAL-DATA REHEARSAL (new, mandatory before any more AWS spend): run the full chain locally on the real n10000 data already in datasets/.work: Hadoop stages (local mode, the same args and split size 1 MiB) -> the ER step's CLI with the deterministic policy -> SparkAnalytics with the same settings JSON -> check the run pointer, graph exports, run-stats (edges per window) and summaries. Report counts per stage, any failures, and wall time. No AWS calls (local files only). This must PASS before the next session.
c. Re-gate as needed (sbt check if Scala/sbt changed), one review, commit, then the next session plan.
5. BUDGET: I will paste Cost Explorer. Plan the next session as ONE more attempt at option (a) n10000 with the same cap (USD 3.50), on Sun Nov 22, T0 to be set with me; the apply only at T0, never earlier.
6. SCHEDULE: Sat fix + local rehearsal + commit; Sun session; Mon Phase 15 close + Phase 16; Tue Phase 17 (report, README, video); Wed final review, tag, submit by 11 PM CST.

## D-26 (2026-11-21): budget update, no more AWS sessions (verbatim)

BUDGET UPDATE (Cost Explorer, Nov 1-21, by record type): Usage 25.4119, Credit -25.4119. With Sep+Oct 1.28, gross project usage ≈ USD 26.7, ABOVE the USD 25 limit; out-of-pocket USD 0 (fully credit-covered). My earlier estimates were low because billing lags.
NO MORE AWS SESSIONS until the instructor replies (emailed today). Read-only commands only.
Proceed today with: the MainClass fix + the local real-data rehearsal (no AWS) + commits. Prepare BOTH paths:
(1) instructor approves a credit-covered final run -> a Sunday session at USD 3 cap;
(2) not approved -> Phase 15 closes on: local real-data rehearsal results (Hadoop/ER/Spark on n10000), the AWS deployment evidence (applies, state-machine validation, EMR cluster start), Phase 14's deployed smoke, and the two incident reports, with the EMR-on-real-data and elasticity gaps stated as limitations.
Update docs/limitations.md and the incident reports with the corrected cost figures (gross ≈ 26.7, credits ≈ 26.7, net 0).

Orchestrator note (not part of the verbatim message): cumulative gross usage (~USD 26.7) is above the A-3 absolute project total of USD 25 and the D-21 one-session hard stop of USD 24.5. Under escalation rule 6 no action that incurs cost runs; agents make no AWS calls in any case. The "two incident reports" are 15-INC-01 (S1 partial stack) and a new 15-INC-02 (session 2: EMR step argv failure, and the budget limit exceeded through billing lag), to be written by incident-responder.

## D-27 (2026-11-21): instructor decision and its consequences (verbatim; the human labelled this "D-26", which was already used, so it is recorded as D-27)

INSTRUCTOR DECISION (2026-11-21 ~13:00 CST), saved verbatim (human-owned) at docs/agent-runs/phase-15/instructor-approval-2026-11-21.md; include it in the next commit unchanged. Record as D-26:
"I approve one final AWS run, with up to $3 in additional usage, as a one-time exception to the $25 limit. Please validate the pipeline locally first, prioritize the end-to-end real-data demonstration, monitor costs, and terminate resources immediately afterward. Document the overrun and results in your final report."
Consequences:
1. HARD CAP: USD 3.00 additional gross usage from the approval, INCLUDING idle storage to Nov 30 and billing lag. Session cap USD 2.50; stop rules and the latest teardown time recomputed for 2.50. Baseline = Cost Explorer gross at the approval (I will record it tomorrow before T0).
2. ORDER INSIDE THE SESSION, by priority: (i) EMR Hadoop -> ER -> Spark on n10000 real data; (ii) Neptune load + the priority vectors (~100); (iii) a real-data query through the API with evidence IDs and claim verification (the end-to-end demonstration, recorded for the video); (iv) ONLY IF the projected total stays <= 2.50: the minimal elasticity set (C scale-out/in on ~300 hold-out chunks, F poison + task stop). Drop D and E unless they fit trivially. Then immediate teardown.
3. LOCAL VALIDATION FIRST is now an instructor condition: the local real-data rehearsal (Hadoop -> ER -> Spark on n10000, the exact EMR argv) must PASS and be committed as evidence before any apply. Also rehearse locally anything else that can be (loader readers on the local Spark output, the priority-key build).
4. Re-cut the run sheet for these priorities (no new features), with a cost line per step, recompute hashes, one review, one commit.
5. Session target: Sun Nov 22, T0 to be agreed; the apply only at T0.
6. Final report: an "AWS budget and overrun" section with the exact figures (gross ≈ 26.7 before this run, credits, net 0), the instructor's approvals verbatim, both incidents, and the final run's cost.

Orchestrator note (not part of the verbatim message): item 1 combines a USD 3.00 cap that INCLUDES idle storage to Nov 30 with a USD 2.50 session cap; the earlier human estimate of idle cost through Nov 30 was ~USD 0.9 (D-20 continued), which with 2.50 would exceed 3.00. The idle figure to Nov 30 needs a fresh estimate (data tier only: S3, DynamoDB, S3 Vectors, KMS, ECR, Secrets Manager, log groups, Route 53 if any persistent zone) before the session cap is fixed.

## D-28 (2026-11-22 00:35 CST): status check, session cap, tonight's order, T0 (verbatim)

STATUS CHECK (Sun Nov 22, 00:35 CST). I am at the keyboard now.
1. Local real-data rehearsal: has it run? Give me its result (counts per stage, wall time, PASS/FAIL), or the exact commands for ME to run it now (no AWS). The uncommitted Spark changes (Algorithms.scala, RunContext.scala, CheckpointStatsSpec.scala): what are they, and did the rehearsal find them?
2. Session cap: 2.40 (D-27 + infra-a14 idle estimate ~0.9 to Nov 30). Re-cut path 1 (2.70) to fit 2.40: keep EMR n10000 -> Neptune load -> ~100 priority vectors -> real-data smoke (the end-to-end demonstration, priority 1), then C (scale-out/in) if P stays <= 2.30; F only if it fits; drop D/E/probe. Give the new cost lines and stop rules.
3. Then ONE ordered list for tonight: (a) rehearsal (if not done), (b) gate (sbt -batch check, because Scala changed), (c) experiment-engineer updates of the manifests (template hash 9dfd1d42…) + run sheet, (d) one code-reviewer pass over everything uncommitted, (e) one commit incl. instructor-approval-2026-11-21.md and the new incident report, (f) package.sh + plan.sh (P1/P2).
4. T0 proposal: Sun Nov 22, 14:00 CST. I confirm the apply ONLY at T0, never earlier, and I stay through teardown.

Orchestrator note (not part of the verbatim message): item 2's 2.40 plus the ~0.9 idle estimate to Nov 30 (infra-a14 itemised table, report 103) is ~3.30, above the instructor's USD 3.00 (D-27 item 1, which includes idle storage to Nov 30 and billing lag); 2.40 fits only if idle is ~0.55 (infra-a14's unsupported headline). The cap is raised with the human before the run sheet is fixed. T0 14:00 CST = 20:00Z.

## D-29 (2026-11-22 00:42 CST): baseline for the instructor's USD 3 exception (verbatim)

BASELINE for the instructor's USD 3 exception (Cost Explorer, 2026-11-22 00:42 CST): Nov 1-21 Usage 25.7803 / Credit -25.7803; with Sep+Oct 1.28 -> gross 27.06, net 0. Ceiling = 30.06 gross through Nov 30, including idle (~0.9). Session cap 2.40 stands. I re-check Cost Explorer right before T0 and after teardown; the final report uses these figures.

Orchestrator note (not part of the verbatim message): 27.06 + 2.40 + ~0.9 idle = ~30.36, above the stated 30.06 ceiling. The run sheet therefore carries both limits and stops at whichever binds first: the session cap 2.40, and the ceiling check (baseline 27.06 + session spend + idle remaining to Nov 30 <= 30.06, i.e. session spend <= ~2.10 at ~0.9 idle). The Nov 1-21 usage rose 0.37 (25.4119 -> 25.7803) between the D-26 and D-29 readings, which includes session-2 billing lag; the idle rate is therefore not yet measured.

## D-30 (2026-11-22 00:45 CST): session cap B, tonight's order (verbatim; the human labelled this "D-29 DECISIONS", recorded as D-30)

D-29 DECISIONS (Sun Nov 22, 00:45 CST):
1. SESSION CAP: B, USD 2.00. Evidence: Cost Explorer Nov 20 (a full stack-free day) = USD 0.117 -> idle Nov 22-30 ≈ 1.05; baseline 27.06 gross + 1.05 idle + 2.00 session ≈ 30.1 ≈ the instructor's ceiling (27.06 + 3.00). Priority inside 2.00: EMR n10000 -> Neptune load -> ~100 priority vectors -> the API real-data query with evidence IDs + claim verification (the end-to-end demonstration, item iii). C only if P <= 1.85 at the checkpoint after the smoke; F only if still <= 1.90; D/E/probe dropped. Teardown immediately after. Give the cost lines and stop rules for 2.00.
2. STUCK SBT: killed by me (all java.exe after closing VS Code; jps confirms none left).
3. DOCS: the drafts are ALREADY committed (0504839); the review-10 repairs are in the working tree, so include them in tonight's single commit.
4. Order tonight as you listed: finish the oversize-teams fix + the template-settings Spark re-run (must match the first run's counts) + loader readers + priority keys -> rehearsal evidence into experiments/A/raw/LOCAL-REHEARSAL/ -> manifests/run sheet (template 9dfd1d42…) -> ONE review -> I run the gate (idle machine) -> ONE commit -> then I sleep. P1/P2 (package.sh, plan.sh) at 13:00 CST; T0 14:00 CST.
5. Record the rehearsal results (both defects found locally, before any AWS spend) prominently. They are the instructor's "validate locally first" evidence.

Orchestrator note (not part of the verbatim message): 27.06 + 1.05 + 2.00 = 30.11, which is 0.05 above 27.06 + 3.00 = 30.06; the human treats this as at the ceiling. Killing all java.exe also stopped the Metals server and any agent JVM running at that moment; affected agents restart their runs.

## D-31 (2026-11-22, ~01:30 CST): template-settings Spark re-run PASS; venue/topic/institution gap (verbatim)

TEMPLATE-SETTINGS SPARK RE-RUN: PASS. run:v1:e2596396cb38a2bd7e1aab68d8982abf, status COMPLETE, invariantFailures 0, exit 0. run-stats match the first run: Researcher 39,655; COAUTHORED_WITH distinct pairs 87,373 (edge rows 175,807); summaries 9,000 after cap (researcher-profile 3,500, community 1,500, paper 4,000). The oversize fix is proven on real data.

GAP TO EXPLAIN BEFORE THE SESSION (read-only analysis first, spark-engineer + dataset-engineer): run-stats edgeCounts PUBLISHED_IN = 0, HAS_TOPIC = 0, AFFILIATED_WITH = 0; summaries topic = 0 and collaboration-path = 0. Every DBLP work has a venue, so PUBLISHED_IN = 0 looks like a defect or missing wiring (Spark inputs or settings for venues/topics/institutions not passed, or the OpenAlex topics/institutions not normalized by Hadoop source-normalize). With file:line evidence, answer: (1) is each of the three by design or a defect? (2) if a defect, the smallest fix, its owner, and whether it changes Scala (re-gate) or only settings/template; (3) the time to fix + re-rehearse. Decision rule: if the fix is settings/template-only or a small Scala change that re-rehearses in < 1 h, do it tonight before the gate; otherwise record it as a known limitation and proceed (the session's end-to-end demo then uses coauthorship metrics, paths and paper summaries, without the topic filter).
Also: fix the OptionalOversizeInputSpec test (compare excluding run-scoped provenance) as already sent.

Orchestrator note (not part of the verbatim message): the human's testOnly run (.ops/rehearsal/sbt-s3-test.log) gave 6 passed, 1 failed ("missing oversize path gives the same outputs as an empty oversize input"); the compared rows differ only in the provenance run ID, which differs by design between the two test runs.

## D-32 (2026-11-22 15:35 CST): v2 rehearsal PASS, Route 53, decisions, T0 (verbatim; the human labelled this "D-30", recorded as D-32)

UPDATE (Sun Nov 22, 15:35 CST). Record as D-30.

1. v2 REHEARSAL PASS (run:v1:640666acad851b6bff49e24cb06fa7b7, COMPLETE, invariantFailures 0, exit 0). testOnly 7/7 (.ops/rehearsal/sbt-s3-test2.log; OptionalOversizeInputSpec + CheckpointStatsSpec).
   run-stats (read by me): nodes Researcher 39,655 (unchanged), Work 10,104, Venue 254, Topic 862, Institution 7,112, AuthorMention 123,316; edges COAUTHORED_WITH 175,807 rows / 87,373 distinct pairs (unchanged), AUTHORED 50,815, RESOLVES_TO 123,316, PUBLISHED_IN 10,010, HAS_TOPIC 29,070, AFFILIATED_WITH 36,608; summaries 9,862 after cap (topic 862, researcher-profile 3,500, community 1,500, paper 4,000, collaboration-path 0).
   The venue/topic/institution gap is FIXED and verified on real data.
   spark-engineer (read-only): confirm components/communities/k-core are unchanged vs the first run and rejects are within expectation; put the evidence from all rehearsal runs (Hadoop, ER, Spark v1, template re-run, v2) into experiments/A/raw/LOCAL-REHEARSAL/ with a short README: what ran, counts per stage, wall times, the defects found locally before any AWS spend (checkpoint size-estimate overflow, oversize-teams missing path, venue/topic/institution wiring).

2. ROUTE 53 (Cost Explorer, Usage, daily): Nov 17 0, Nov 18 0, Nov 19 0.50, Nov 20 0, Nov 21 0, Nov 22 0. Only session 1's zone (alive ~21 h) was charged; session 2's zone (deleted within ~1.5 h) was not, consistent with Route 53 not charging zones deleted within 12 hours. Remove the USD 0.50 hosted-zone line from the session plan (today's session ends well inside 12 h). Use the freed headroom only after the end-to-end demo: C first, then F, as long as the projection stays within the 2.00 cap.

3. DECISIONS:
   - pathQueries: OUT (the API's own Neptune path query provides path evidence). Hardening: OUT, recorded as a known limitation.
   - Latest teardown start: use the safer 16:13-equivalent offset, recomputed for the new T0.
   - T0: 18:00 CST today, if ALL prep is done by 17:45. Hard cut-off: if not ready by 18:30, T0 becomes Mon Nov 23 10:00 CST. The apply never starts after 18:30.

4. NOW, in this order, fast:
   a. experiment-engineer: run sheet + manifests (summaries 9,862, so the C hold-out ≈ 896; settings/template hashes; cost lines without the 0.50; checkpoints and stop rules for the 2.00 cap; clock times for T0 18:00).
   b. ONE code-reviewer pass over everything uncommitted (Hadoop MainClass fix, both Spark fixes, the venue/topic/institution wiring, the oversize test fix, infra changes, manifests, run sheet, rehearsal evidence, incident reports, docs repairs).
   c. Give me the gate command (I run it on an idle machine).
   d. Give me ONE commit command list, including docs/agent-runs/phase-15/instructor-approval-2026-11-21.md unchanged and the new incident report.
   e. Then the P1 (package.sh) and P2 (plan.sh) commands, with what the plan must show.

Orchestrator notes (not part of the verbatim message): experiments/** is experiment-engineer's territory, so experiment-engineer writes experiments/A/raw/LOCAL-REHEARSAL/ and spark-engineer verifies read-only. The 16:13-equivalent offset is T0+2:13, i.e. 20:13 CST (02:13Z Nov 23) for T0 18:00 CST (00:00Z Nov 23).

### D-32 continued (2026-11-22 ~15:45 CST): instructor-limit interpretation (verbatim; the human asked to record it "in D-30", i.e. this decision)

INSTRUCTOR-LIMIT INTERPRETATION (record in D-30): baseline = gross usage at the approval (27.06, Cost Explorer reading 2026-11-22 00:42); ceiling = 30.06 including idle through Nov 30. A strict "25 + 3 = 28 total" reading is impossible (usage was ≈ 26.7 when he approved, and idle alone reaches ≈ 28.1 with no session), so it cannot be what was approved. I emailed him a one-line confirmation of this reading at 15:40 CST; we proceed unless he objects. Current gross 27.15 (Sep 0.64, Oct 0.64, Nov 25.87). Session cap 2.00 unchanged.

Orchestrator note (not part of the verbatim message): P3 check at this reading: 27.15 - 27.06 = 0.09 against an expected idle accrual of ~0.075 (0.12/day x ~15 h since 00:42), excess ~0.015, allowance ~1.985 for the 2.00 cap. If the instructor objects before T0, the session does not start.

## D-33 (2026-11-22, ~17:00 CST): demo question, wall clock, anchors, gate (verbatim)

1. Demo question APPROVED: "How are Song Guo and Yonghui Li connected through coauthorship?" Also run the representative ranking question once if the cost allows (top researchers by distinct coauthors in a topic since 2015, with team size and bridge metrics). Confirm both names resolve to single canonical researchers in the n10000 rehearsal output (read-only), or propose a better-connected pair from it.
2. Wall-clock limit 20:46 CST CONFIRMED; latest teardown start 20:13.
3. Anchors: #s1-exp-a-emr and #s1-exp-a-smoke ALREADY EXIST in human-gate.md (lines 3 and 6). I am appending a dated 2026-11-22 approval note instead; include it in the commit.
4. Gate running now (.ops/gate-final.log). Do not run sbt until I report. Then commit, P1, P2, P3.

## D-34 (2026-11-22, ~17:15 CST): demo pair, deliberate ambiguity demo, ranking question (verbatim; the human labelled this "D-31", recorded as D-34)

DECISIONS (D-31):
1. Demo pair: APPROVED Ian T. Foster + Yasaman Ghadar. Question: "How are Ian T. Foster and Yasaman Ghadar connected through coauthorship?" Backup: Divy Agrawal + Shishir Prasad (2 hops via Jeffrey F. Naughton). If the EMR run's IDs differ from the local run, the resolver decides; a clean abstention is still recorded as a result.
2. Second, deliberate demo (if cost allows, ~1 cent): "How are Song Guo and Yonghui Li connected through coauthorship?", expected to show IdentityUncertain / a caveat for LINKED_WITH_INTERNAL_DISAGREEMENT. This is the spec's "ambiguous identities are not silently resolved" behaviour; label it that way in the evidence.
3. Ranking question: WITHOUT the topic: "Who are the top researchers by distinct coauthors since 2015, with team size and bridge metrics?" Record "topic-restricted ranking is not supported; topic is semantic context only (QueryPlannerAgent.scala:373)" as a known limitation in docs/limitations.md. Run it only if P allows after the demo pair.
4. experiment-engineer: update run-sheet.md:212 and :227-229 now (LF only), recompute the run-sheet hash, and confirm no manifest records it. Do not touch Scala; my gate is running.

## D-35 (2026-11-22, ~18:10 CST): gate run 3 failed, T0 moves to Monday (verbatim)

GATE run 3 FAILED at 18:07 (.ops/gate-final.log, 57 min): sparkAnalytics/Test/test failed (other suites green: 803/803, 172/172). Failing spec: [I am extracting it now]. Per D-30 the cut-off has passed: NO APPLY TONIGHT. T0 moves to Mon Nov 23 10:00 CST (latest teardown start and wall clock recomputed: +2:13 / +2:46 -> 12:13 / 12:46).
Tonight: identify the failing Spark test (code or test defect, file:line), the owner fixes it, then the targeted testOnly, then ONE more full gate on an idle machine, the commit (incl. the human-gate note for 2026-11-22/23), P1 and P2 tonight (no cost). Monday 09:30: Cost Explorer check (P3), 10:00 apply.
Also: is anything in the uncommitted tree untested by the passing suites? Do not run sbt while I extract the failure.

Orchestrator note (not part of the verbatim message): the cut-off rule is D-32 item 3 (the human cited "D-30"). The failing spec in the log is scholarchain.spark.smoke.SmokeFixtureSpec, "regenerating the fixture reproduces the committed files (bytes; run metrics as JSON)" (.ops/gate-final.log:6025, :8225); Spark suites 141 passed, 1 failed. Monday clock: T0 10:00 CST = 16:00Z; latest teardown start 12:13 CST (18:13Z); wall clock 12:46 CST (18:46Z); the run sheet's clock times must be re-cut for Monday (experiment-engineer) and its hash re-reported.

## D-36 (2026-11-22, ~18:30 CST): fixture regeneration, targeted Spark gate deviation, apply tonight (verbatim)

GATE run 3: one failure only: SmokeFixtureSpec "regenerating the fixture reproduces the committed files (bytes; run metrics as JSON)" (SmokeFixtureSpec.scala:209). run/run-metrics.json differs only by the new counter "input.oversize-teams.paths_missing":0 from tonight's oversize fix (plus counter ordering); all data identical. Everything else green (rag 803/803, 172/172, others).
1. spark-engineer: regenerate the committed smoke fixture with the documented regeneration command (update SHA256SUMS and README lines as the spec requires), no other change; LF only. Give me the exact command if I must run it.
2. Then I run ONLY: sbt -batch "sparkAnalytics/test" (all other suites passed in run 3). Plus scalafmtCheckAll.
3. DEVIATION (record it): commit on the targeted Spark pass; the full `sbt check` reruns after the session/overnight, and the marker is refreshed then. Confirm whether package.sh, plan.sh, deploy.sh or run-experiment.sh require a FRESH .last-test-run marker; if any does, tell me now, and I run the full gate instead.
4. Then the commit block (it was not run; HEAD is still 0504839), P1, P2, P3. Target apply ~20:00 CST; wall clock and teardown times relative to the actual T0.

Orchestrator notes (not part of the verbatim message): (a) this supersedes D-35's "NO APPLY TONIGHT / T0 Mon 10:00" and D-32 item 3's "the apply never starts after 18:30" — the human's later decision governs. (b) Item 3 answer: scripts/package.sh:117-126 (step check-gate) refuses with exit 3 when `bash .claude/hooks/verify-tests-ran.sh --check` fails, unless `--skip-check-gate` is passed (package.sh:22, :90-91, warns at :119); plan.sh, deploy.sh and run-experiment.sh do not read the marker (grep of scripts/). (c) Teardown must happen the same day (A-3, escalation rule 6): with the wall clock at T0+2:46, the latest T0 that ends before midnight is 21:14 CST.

## D-37 (2026-11-22, 21:20 CST): fixture regenerated, T0 ≈ 22:30 CST (verbatim)

Step 1 fixture regen: [success]. Step 2: only smoke-fixture/ changed: README.md, SHA256SUMS, run/run-metrics.json, Parquet part files (±0-20 bytes, not byte-stable) and run/plans/*.txt (diagnostic plan text); nothing outside smoke-fixture/, no run-manifest/load-manifest change. Step 3 (scalafmtCheckAll + sparkAnalytics/test) running now.
TIME: the 21:14 T0 limit has passed (it is 21:20). I am proceeding tonight: new T0 ≈ 22:30 CST if steps 3-6 pass. Recompute CP1/stop-execution/CP2/CP3/latest teardown start/wall clock from T0 = 22:30 and the P3 allowance table for that T0. If you see a hard reason not to start after 21:14 (other than my earlier preference), state it now with the evidence.

Orchestrator note (not part of the verbatim message): a session from T0 22:30 CST ends after midnight (wall clock 01:16 CST Mon). docs/agents.md amendment A-3 (ratified) says "Teardown happens the same day. The stack is never left up overnight", and escalation rule 6 lists "any session plan that ... plans teardown after the same day or leaves the stack up overnight" among the items that need human approval before execution. This is therefore not an absolute prohibition but needs the human's explicit approval, recorded before T0.

## D-38 (2026-11-23): Phase 15 close work order (recorded from the human's message; key facts verbatim)

Final approved AWS run (instructor exception, D-27) 2026-11-22/23 on commit c88028a22be459522235406e45b1e470d54d7190, us-east-1. Execution dev-c88028a22be4-20261123T052749Z FAILED after 1679 s. Cluster H j-07803871UKTSN4Y3H192 (emr-7.14.0, managed scaling min 2 / max 4 core). Step hadoop-n10000 (s-060880614X7XDU3WO4O4) COMPLETED on real data. Step er-n10000 (s-02166851CDLPU0FPKIRP) FAILED with java.lang.UnsupportedClassVersionError: ResolveCli is class file 61 (Java 17), launched by the default java on PATH, Java 8 (class file 52). Spark, the loaders and the AWS query demo did not run.
Teardown: 158 destroyed; direct checks clean (no Neptune, VPC, endpoints, ALB, instances, volumes or ENIs; EMR clusters j-07803871UKTSN4Y3H192 and j-02513402H4V0FTJO20OC TERMINATED; ECS cluster INACTIVE). The 168 UNEXPECTED items in cleanup-report.txt are stale tagging-index entries for already-deleted resources; cite the direct checks.
Elasticity (cw-emr-H-*.json, 60 s, UTC-6): ContainerPending 0 to 208 at 23:36; CoreNodesRunning 2 to 3 at 23:40, 4 at 23:41; pending 0 from 23:50; nodes stayed at 4 until termination at 23:53. Scale-out MEASURED; scale-in NOT measured (termination fell inside the scale-in delay). Elasticity gate "one scale-out and one scale-in": PARTIALLY MET.
Work items: A owner of the ER step launcher fixes 15-INC-03 (Java 17 explicitly, fail fast below 17, test that no bare `java` is invoked, no ER logic change, "fixed, not re-validated on EMR"); B experiment-engineer freezes raw evidence (copy, never modify, SHA256SUMS), results.md, capacity plot script + rendered plot, exp-s2-scaling as a flat no-load observation (467 designed, 72 captured; api 1/1, worker 0/0, embedder 0/0), the Nov 21 exp-a-emr failed attempt, B-F not run, local rehearsal labelled REAL-DATA LOCAL; C incident-responder writes 15-INC-01/02/03 in spec format, UNKNOWN where a fact is missing; D documentation-engineer adds FIXTURE / REAL-DATA (LOCAL) / REAL-DATA (EMR) labels to the Phase 4, 6, 8 addenda and writes the Phase 15 results summary and limitations; E test-engineer runs the item-A tests; F code-reviewer one read-only pass. Standing rules: agents make no AWS calls; one review pass per change set; sbt gate in the foreground on an idle machine; never fabricate; every number cites a raw file; no production-algorithm change. Agents may read the named `.ops/` raw evidence for this work order. Stop for human ratification; the human commits.

## D-39 (2026-11-23): additions B2 and B3 to the Phase 15 close work order (verbatim)

B2. experiment-engineer + hadoop/ER/spark owners as needed (no algorithm changes): prepare a LOCAL real-data scaling run at the nested subset n100000 (dblp-subset-v1, same enrichment snapshot E=2026-11-16, same settings as the n10000 rehearsal). Deliver an exact, copy-paste command sequence for the human to run unattended (Hadoop 6 stages -> ER ResolveCli er-policy-v2 -> Spark v2 template settings), with output under a new run directory, logs captured to files, and expected disk and memory needs. Do not run it inside this session. After the human pastes the results, record a 10k vs 100k comparison (input records, output records, pairs, edges, duration per stage, partitions, shuffle) as Experiment A/B REAL-DATA LOCAL scaling-with-load evidence, explicitly not cloud elasticity.

B3. experiment-engineer: write the manifest and harness for Experiment E (graph-only vs vector-only vs fused retrieval) to run offline in Phase 16 against the local graph and laptop-loaded vectors. Manifest and harness only in this phase; no run.

Orchestrator note (not part of the verbatim message): the B2 comparison is recorded only after the human pastes the run output; no result is written before then. For B3, any embedding step that would call a cloud model (Bedrock) is an AWS call and is out of scope; the harness must name its local vector source or report BLOCKED-ON.

## D-40 (2026-11-23): ratification decisions on the Phase 15 close (verbatim)

Ratification decisions: (1) Repair the 4 remaining minor/nit findings now via their owners, including updating the incident report and results summary to the current variables.tf status and test counts. (2) Report execution duration as both values with definitions: 1661.6 s Step Functions execution duration (pipeline-evidence.env) and 1679 s run-experiment polling elapsed. (3) No EMR re-check; keep "fixed, not re-validated on EMR". (4) Benchmark 30-question target: not met in Phase 15; deferred to Phase 16. (5) Experiment E: deferred to Phase 16 (laptop vector load + new versioned relevance labels; offline retrieval entry point to rag-engineer then). (6) 15-INC-02 Part B: close only if the preventive control is present in the repo with a test; otherwise keep open and list it. (7) B2 results will be committed as a labelled follow-up commit. One code-reviewer pass on the repair diff only. Update human-gate-close-draft.md accordingly. Then stop.

## D-41 (2026-11-23): B2 n100000 result and n30000 preparation (verbatim)

Experiment-engineer only (no production code changes). B2 n100000 result: hadoop exit 0 (1777025 ms CLI elapsed, 04:09:52Z-04:39:46Z), hadoop-layout-check 0, er exit 1 after 50 s with java.lang.OutOfMemoryError: UTF16 String size is 1294024187, should be less than 1073741823 at scholarchain.er.io.ErIo$.lines(ErIo.scala:44) (whole-file read into one String; JVM max String length, not heap), spark-v2 SKIPPED. Evidence: .ops/rehearsal-n100000/evidence/. Do: (1) freeze that evidence into experiments/A/local-n100000/raw/ with SHA256SUMS and record it as a FAILED run and a scalability finding (route the defect description to entity-resolution-engineer as a Phase 16/17 follow-up; do not fix now). (2) Create experiments/A/local-n30000/run-n30000.sh as a copy of run-n100000.sh changing only size n30000, a new RUNID/RUNSEG/RUNROOT (.ops/rehearsal-n30000) and checkpoint dir; same settings otherwise; keep every guard. Report the largest ER input file size at n10000 and estimate n30000 against the 1,073,741,823-char limit. bash -n and shellcheck the script. Then stop; I run it.

## D-42 (2026-11-24): correction of the test-marker status (verbatim)

Correction: the BLOCKED-ON evidence in the D-41 report ("last-test-run older than 9 hadoop/spark files") is false as of 2026-11-24 00:20 local; verify-tests-ran.sh --check returned FRESH, exit 0, after the full sbt check at 20:44 on 2026-11-23 (3279 tests, 0 failed). Record this correction in decisions.md and in the B2 results.

Orchestrator note (not part of the verbatim message): re-checked 2026-11-24. `bash .claude/hooks/verify-tests-ran.sh --check` printed "FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source." and exited 0. The marker reads `completed-utc: 2026-11-24T02:44:05Z` (20:44:05 CST on 2026-11-23), `source-files: 692`, `source-digest-sha256: 8b2164b1…cc3b1`. The test count 3279 / 0 failed is the human's figure; the marker does not record counts. This also supersedes the D-36 "full sbt check rerun not recorded" status. Stale statements remain in reports/phase-15-results.md:138 and :155 and docs/limitations.md:233 and :237 (documentation-engineer) and in human-gate-close-draft.md (orchestrator).

## D-43 (2026-11-24): D-42 documentation routing, n30000 not run, review (verbatim)

(1) Yes: route the D-42 correction to documentation-engineer for reports/phase-15-results.md:138,155 and docs/limitations.md:233,237 (state the full sbt check PASSED 2026-11-23 20:44 local, 3279 tests / 0 failed per human record, marker FRESH; D-36 closed). Change nothing else in those files.
(2) n30000: NOT run. Record the decision in decisions.md: SF-2 predicts the ER decisions write exceeds the JVM String limit at n30000 (estimated 2.4–2.9x), so the run would add only Hadoop data already covered by 10k vs 100k. Mark experiments/A/local-n30000/ as prepared, not run, with that reason.
(3) Then one code-reviewer pass over the whole uncommitted change set (D-41, D-42 and these edits). Report the verdict and the file list, and stop. I will commit it as the labelled B2 follow-up.
