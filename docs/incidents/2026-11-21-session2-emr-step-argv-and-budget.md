# Incident 15-INC-02: session 2 EMR step failed on its argv, and the project budget limit was exceeded

| Field | Value |
|---|---|
| Incident ID | 15-INC-02 (Phase 15, session 2; recorded by the human as D-25 and D-26, `docs/agent-runs/phase-15/decisions.md`) |
| Environment | `dev` |
| Status | **Part A (EMR step argv): MITIGATED.** The stack is torn down. C1, C2, P1, and P2 are done in the working tree (see the action table). The local real-data rehearsal passed [D-31, D-32]. Part A closes after the final run's EMR step succeeds. **Part B (budget): OPEN.** The instructor approved one final run with up to USD 3 additional usage as a one-time exception [D-27]. Baseline 27.06 gross [D-29], ceiling 30.06 including idle to Nov 30, session cap 2.00 [D-30, D-32]. Part B stays open until the final run's cost is recorded after teardown. |
| Start time | 2026-11-21T07:14:13Z (01:14 CST), when `scripts/deploy.sh apply` started [D-24] |
| Failure time | Part A: EMR execution `dev-ee492b089463-20261121T074337Z` FAILED after 479 s [D-25 item 1]. The execution name carries 07:43:37Z, so the failure was about 07:51:36Z (computed, not recorded). Part B: found on 2026-11-21 after the session [D-26]. |
| End time | Part A: teardown with cleanup plan `cleanup-20261121T082146Z` (the directory name carries 08:21:46Z). The exact end of the teardown is not recorded. Direct checks on the morning of 2026-11-21 were clean [D-25 item 3]. Part B: not ended. |
| Detection source | Part A: the operator saw the execution status FAILED, and the step stderr gave the cause [D-25 items 1, 2]. Part B: Cost Explorer, read by the human after the session [D-26]. |
| User-visible impact | No end users (dev). Session 2 produced no EMR result. Gross project usage of about USD 26.7 is above the USD 25 limit, and out-of-pocket cost is USD 0 because credits cover it [D-26]. No further AWS sessions until the instructor replies. |
| Trace and run IDs | Session commit `ee492b0` [D-24]. Execution `dev-ee492b089463-20261121T074337Z`. EMR cluster H `j-02513402H4V0FTJO20OC`. Step `hadoop-n10000`, `s-04129601KRVQXA9X8SA6` [D-25 items 1, 2]. Step log `s3://scholarchain-dev-bounded-artifact-529607358843/logs/env=dev/scope=bounded/emr/j-02513402H4V0FTJO20OC/steps/s-04129601KRVQXA9X8SA6/stderr.gz` [D-25 item 2]. Raw notes `.ops/S1/raw/` (human-local, not read by agents) [D-25 item 2]. Cleanup `cleanup-20261121T082146Z` [D-25 item 3]. |
| Diagnosed by | incident-responder, from the human's recorded facts and repository reads. No AWS calls were made, and the step log was not read by agents. |

Sources: `docs/agent-runs/phase-15/decisions.md` (D-20 item 5, D-21 item 2, D-23, D-24, D-25, D-26); `experiments/S1/run-sheet.md` (the session's run sheet); `infra/terraform/modules/pipeline/main.tf`. A number in brackets names its source. Related incident: 15-INC-01 (`docs/incidents/2026-11-18-s1-partial-stack-left-running.md`).

## Summary

**Part A.** The session-2 apply succeeded (158 added) and the state machine was created and checked. It started at 07:14:13Z, about 10 h 46 min before the agreed T0 of 12:00 CST (18:00Z) [D-23 item 5, D-24]. That breaks the D-20 item 5 rule "An apply is started only at the agreed T0", although the human stayed through teardown [D-24].

The EMR cluster started fine, but the first Hadoop step failed in under 8 minutes. The custom-JAR step passed `MainClass` while the jar manifest already declares `Main-Class`, so the class name arrived as argv[0], the `-D` options were not parsed, and every argument was read as a stage name [D-25 item 2]. The stack was torn down the same morning, and session cost was about USD 1 (the human's estimate) [D-25 item 3].

**Part B.** Cost Explorer shows gross project usage of about USD 26.7. That is above the USD 25 absolute project limit and the one-session hard stop of USD 24.5 [D-21 item 2, D-26]. It went unnoticed during the session because billing lags. Credits cover all of it, so out-of-pocket cost is USD 0 [D-26].

## Timeline (UTC)

| Time | Event | Source |
|---|---|---|
| 2026-11-21 (agreed) | T0 = Sat Nov 21 12:00 CST (18:00Z), and the human stays through teardown. The human gives a written go past USD 23.5 gross for this session only, up to the 24.5 hard stop. | D-23 items 5, 7 |
| 2026-11-21, before the apply | Session commit `ee492b0` (21 files), all 8 hashes verified, tree clean | D-24 |
| 2026-11-21T07:14:13Z | The human starts `deploy.sh apply` at 01:14 CST, not at 12:00. The human then re-bases every run-sheet time to T0 = 07:14Z (latest teardown start 11:04Z, 4.5 h end 05:44 CST). | D-24; orchestrator note |
| after 07:14:13Z | Apply complete: 158 added, 0 changed, 0 destroyed. State machine created and checked: '55', holdout '11', VectorLoadChoice, VectorLoadPriority. | D-24, D-25 item 1 |
| after the apply | Verify: api not ready (no graph yet, tolerated per S2), worker desired 0 (by design), embedder idle-scale-in alarm (expected). The scaling-evidence step is started, then stopped by the human. | D-25 item 1 |
| 07:43:37Z (from the execution name) | S6 EMR execution `dev-ee492b089463-20261121T074337Z` starts. Cluster H `j-02513402H4V0FTJO20OC` starts fine (EMR network, IAM, release label OK). | D-25 items 1, 2 |
| about 07:51:36Z (computed: start + 479 s) | Step `hadoop-n10000` (`s-04129601KRVQXA9X8SA6`) FAILED: `IllegalArgumentException "requirement failed: unknown stages: \"scholarchain.hadoop.HadoopPipeline\", \"-D\", …"`. The execution FAILED after 479 s. | D-25 items 1, 2 |
| 08:21:46Z (from the directory name) | Teardown with cleanup plan `cleanup-20261121T082146Z`: 158 destroyed, no data-tier destroy | D-25 item 3 |
| 2026-11-21 morning | Direct checks: no Neptune, VPC, ALB, endpoints, instances, or active EMR clusters. Tree clean. Session cost about USD 1 (to be confirmed in Cost Explorer). | D-25 item 3 |
| 2026-11-21 17:15Z (11:15 CST) | Status recorded as D-25. The work order is: the MainClass fix, then the local real-data rehearsal, then the next session plan. | D-25 |
| 2026-11-21, later | Cost Explorer Nov 1-21 by record type: Usage 25.4119, Credit -25.4119. With Sep+Oct 1.28, gross is about USD 26.7, above the USD 25 limit, and out-of-pocket is USD 0. "NO MORE AWS SESSIONS until the instructor replies (emailed today)." | D-26 |

## Impact

- **Cost.**
  - Session 2 cost about USD 1. This is the human's estimate, still to be confirmed in Cost Explorer [D-25 item 3].
  - Cumulative gross project usage is about USD 26.7: Cost Explorer Nov 1-21 Usage 25.4119, plus Sep+Oct 1.28 [D-26].
  - Credits are about 26.7, so out-of-pocket cost is USD 0 [D-26].
  - That gross figure is above the USD 25 absolute project limit (A-3, `docs/agents.md`, escalation rule 6), the D-21 one-session hard stop of USD 24.5, and the D-21 pause point of 23.5 [D-21 item 2, D-26 orchestrator note].
  - The total includes the 15-INC-01 overrun, and the earlier estimates were low because billing lags [D-26].
- **Time and results.** Session 2 produced no EMR output and no load, smoke, or elasticity evidence [D-25 item 1].
  - The planned Sunday session can run only if the instructor approves a credit-covered run, at a USD 3 cap [D-26 path 1].
  - Otherwise Phase 15 closes on local rehearsal results and the existing AWS evidence, with the EMR-on-real-data and elasticity gaps stated as limitations [D-26 path 2].
- **Rubric.** Two things are rubric-relevant:
  - The project budget limit was exceeded, although credits cover it.
  - The real-data EMR and elasticity evidence is missing.

  No cloud resource was left running beyond the session [D-25 item 3].
- **Data integrity.** Not affected, as far as the evidence shows.
  - The teardown destroyed no data-tier resource [D-25 item 3].
  - The failed step stopped before producing output, and no loader ran [D-25 items 1, 2].
  - No destructive repair was done, and none is needed.

## Root cause

**Part A (EMR step argv).** The custom-JAR step's `HadoopJarStep` passed `MainClass`, and the Hadoop job jar's manifest already declares `Main-Class`. `hadoop jar` runs the manifest class and passes every remaining argument to it, so `HadoopPipeline` received `scholarchain.hadoop.HadoopPipeline` as argv[0]. Because of that, the `-D` generic options were not parsed and every argument was read as a stage name [D-25 item 2]. The in-progress fix records the same mechanism at `infra/terraform/modules/pipeline/main.tf:257-260` (working tree, uncommitted).

The infrastructure was not at fault: the cluster started fine, so EMR networking, IAM, and the release label were correct [D-25 item 2].

**Part B (budget).** Cumulative gross usage passed USD 25. The real overrun was larger than the hand-kept estimates showed, because billing lags and the estimates were low [D-26]. The 15-INC-01 overrun, about USD 7.9 by the human's earlier estimate, used most of the headroom.

## Why controls did not catch it

Part A:

1. **No test exercised the exact EMR argv.** Tests checked the state-machine schema (15-INC-01, P1) and the Hadoop CLI separately. Nothing checked how `hadoop jar <jar> [MainClass] -D k=v … stages` reaches `HadoopPipeline` when the manifest also declares `Main-Class` [D-25 item 4a].
2. **No local real-data rehearsal ran the same arguments before spend.** D-25 item 4b makes one mandatory before any further AWS spend.
3. **The apply started before the agreed T0 again** [D-24 orchestrator note, D-20 item 5]. The human was present through teardown, so this did not add idle cost. It did, however, break a rule written in direct response to 15-INC-01.

Part B:

4. **The stop rules used projected session spend and a hand-kept cumulative total, not billed usage.** The run sheet's projected spend is `P = spent so far + remaining planned steps + 0.30 reserve`, read from elapsed hours and the console, with "Cost Explorer lags a day" (the session-2 run sheet; the stop-rule text now lives in `experiments/S1/run-sheet.md`, section "3. Stop rules").
5. **Billing data lags** [D-26]. No pre-session check reconciled the hand-kept total against billed usage with a lag allowance. The headroom used for D-21 item 2 and D-23 item 7 was therefore smaller than believed.

## Detection and response

- **Part A.** The human saw the execution FAILED and read the step stderr. The human ran the teardown at once (cleanup plan 158 destroyed, no data-tier destroy) and ran the direct checks [D-25 items 1-3]. No agent ran any AWS, apply, or cleanup step. The failed-apply teardown rule (D-20 item 5) did not apply, because the apply succeeded. Teardown after the failed execution was the human's choice and the correct recovery.
- **Part B.** Detected after the session through Cost Explorer. Response: no more AWS sessions until the instructor replies, and read-only commands only [D-26]. Under escalation rule 6, no action that incurs cost runs [D-26 orchestrator note].
- **Rollback:** not used. There was no prior known-good release in the session, and teardown was the recovery.

## Corrective and preventive actions

| # | Action | Owner | Status | Source |
|---|---|---|---|---|
| C1 | Hadoop step fix: drop `MainClass` from the Hadoop step (state machine and input template) and rely on the jar manifest, or the reverse, with a justification | infra-engineer | DONE in the working tree (infra-a13, `docs/agent-runs/phase-15/agent-report-102-infra-a13.md`): `MainClass` dropped from the Hadoop step in `infra/terraform/modules/pipeline/main.tf`, `scripts/pipeline-input-template.json`, and `scripts/run-bounded-pipeline.sh`. Reviewed in review-11. Pending the human's gate and commit. | D-25 item 4a; report 102; review-11 |
| C2 | Argv proof tests: a local test that the exact EMR argv reaches `HadoopPipeline` with the `-D` options parsed as generic options and the stages read correctly. Check the ER step argv (command-runner and `er-step.sh`) and the Spark argv (`spark-submit`) the same way. | hadoop-engineer (module tests). Fixtures and tftest are infra-engineer's. | DONE in the working tree: argv proof tests in `modules/hadoop/src/test/scala/scholarchain/hadoop/PipelineCliSpec.scala` (untracked); `HadoopPipeline.scala` modified. The `testOnly` run and the `sbt check` gate are pending. | D-25 item 4a; review-11 |
| P1 | A fixture or tftest that fails if both `MainClass` and a manifest `Main-Class` are used | infra-engineer | DONE in the working tree: the dev tftest (`emr8_pipeline.tftest.hcl`) asserts that the `HadoopJarStep` keys are exactly `Jar.$` and `Args.$`; fixture suite (`scripts/tests/run-fixtures.sh`) 1812 passed, 0 failed. Pending the human's gate and commit. | D-25 item 4a; report 102 |
| P2 | Local real-data rehearsal on n10000: Hadoop (local mode, same arguments, 1 MiB split), the ER CLI, and SparkAnalytics, with counts per stage. It must PASS before any further AWS spend. | the human runs it, with routing by the orchestrator to the stage owners | DONE, PASS: Hadoop with the exact EMR argv through `HadoopPipeline.runCli`, ER, Spark v1, the template-settings re-run, and v2. Evidence in `experiments/A/raw/LOCAL-REHEARSAL/`. Before any further AWS spend it found two Spark defects and a template wiring gap (checkpoint size-estimate overflow, oversize-teams missing path, venue/topic/institution wiring), all fixed. | D-25 item 4b; D-27 item 3; D-31; D-32 item 1; reports 104, 107 |
| P3 | Pre-session Cost Explorer check with a lag allowance: before any session, the human reconciles billed gross usage against the hand-kept total and adds an allowance for unbilled recent days. A session runs only if billed usage plus the allowance plus the session cap stays within the hard stop. | experiment-engineer (run-sheet rule). The human runs the check (Cost Explorer needs the admin profile, D-23 item 4). | DONE as a rule: the "Cost Explorer rule (D-29)" in `experiments/S1/run-sheet.md`, section "4. Pre-T0 steps". The human runs it before T0 and after teardown [D-29]. | this report; D-26; D-29; D-32 continued |
| P4 | Limitation entry: the budget limit was exceeded (gross about 26.7, net 0), plus the EMR-on-real-data and elasticity gaps | documentation-engineer (`docs/limitations.md`) | OPEN; D-26 asks for it | D-26 |
| P5 | Apply only at the agreed T0 (D-20 item 5): restate it in the next run sheet as a hard pre-apply check. The human confirms the clock time against T0 before running the apply. | experiment-engineer (run sheet); human | OPEN; the rule exists but was broken in session 2 | D-20 item 5; D-24 orchestrator note |
| P6 | Least-privilege operator role for experiment execution (the session ran with the admin profile `scholarchain`) | infra-engineer; human approval (security change, rule 3) | OPEN; recorded as a Phase 17 limitation | D-24 |

## Open items

1. **Instructor reply.** Received: the instructor approved one final AWS run with up to USD 3 additional usage as a one-time exception to the USD 25 limit, on condition of local validation first (path 1) [D-27; `docs/agent-runs/phase-15/instructor-approval-2026-11-21.md`]. Baseline 27.06 gross [D-29]; ceiling 30.06 including idle to Nov 30; session cap 2.00 [D-30, D-32]. Remaining: record the final run's cost after teardown, which closes Part B. Owner: human.
2. **Budget above the limit.** Gross is about 26.7, against a 25 limit. No action that incurs cost runs without the human's own message, after the instructor replies [D-26; escalation rule 6]. The A-3 revision moves to Phase 17 [D-21 item 2]. Owners: human, then factory-engineer.
3. **Session-2 cost of about USD 1** is still to be confirmed in Cost Explorer [D-25 item 3]. Owner: human.
4. **C1, C2, and P1** are uncommitted. They need review, `sbt check` for the Scala changes, and a human commit [D-25 item 4c].
5. **ER and Spark argv** were exercised end to end in the local real-data rehearsal (ER, Spark v1, the template-settings re-run, and v2 all PASS) [D-31, D-32 item 1]. The final check is the final run's EMR steps, which also closes Part A.
6. **The stale tagging listings** from 15-INC-01 still apply to cleanup. Whether cleanup exit 5 recurred in session 2 is not recorded.

## Lessons

- Pin the exact production argv in a local test. "Compiles and passes unit tests" did not cover how `hadoop jar` composes `MainClass` with a manifest `Main-Class`.
- Run the full chain locally on the real input with the deployed arguments before paying for a cluster.
- Billed usage lags. A cumulative budget gate must use billed usage plus an allowance for unbilled days, not a hand-kept running total.
- A rule written after an incident (apply only at T0) also needs a mechanical check in the run sheet. Without one it was broken again three days later.
