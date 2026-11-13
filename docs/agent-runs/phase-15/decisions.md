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
