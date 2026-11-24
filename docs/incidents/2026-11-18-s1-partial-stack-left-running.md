# Incident 15-INC-01: S1 apply failed and the partial dev stack ran unattended for about 21 h

| Field | Value |
|---|---|
| Incident ID | 15-INC-01 (Phase 15, session S1; recorded by the human as D-20, `docs/agent-runs/phase-15/decisions.md`) |
| Environment | `dev` |
| Status | **RESOLVED for running resources** (teardown 2026-11-19). The proper fix is committed (`f6dae97`). Open items are listed below (updated 2026-11-23, see "Update 2026-11-23"). |
| Start time | 2026-11-18T09:51Z (03:51 CST), when `scripts/deploy.sh apply` started [D-20 item 1]. The human's session timeline gives 09:51:51Z ("T0 apply start", `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/S1/timeline.txt` line 1). |
| Failure time | about 2026-11-18T10:12Z (apply error) [D-20 item 1] |
| End time | about 2026-11-19T07:55Z (end of session cleanup) [D-20 item 1] |
| Detection source | Operator. The human saw the apply error, but the partial stack was not torn down until the next day [D-20 items 1, 3] |
| User-visible impact | No end users (dev). Cost of about USD 7.9, the S1 session lost, and cloud resources left running beyond the approved period. This report is the explanation for that. |
| Trace and run IDs | Deploy plan `.ops/dev/b79103c84ecf-20261118T081910Z`, plan_sha256 `10be36a5…`, manifest_sha256 `69cc5738…`, commit `b79103c` [D-19 continued]. Apply log `.ops/dev/b79103c84ecf-20261118T081910Z/apply.log` (human-local, not read by agents) [D-20 item 1]. Cleanup plan `.ops/dev/cleanup-20261119T072331Z`, plan_sha256 `318c5317…`, manifest_sha256 `d5d3ad69…` [D-20 item 3]. No pipeline run IDs: no execution started. |
| Diagnosed by | incident-responder, from the human's recorded facts and repository reads. No AWS calls were made. |

Sources: `docs/agent-runs/phase-15/decisions.md` (D-19, D-20, D-21); `docs/agent-runs/phase-15/agent-report-93-infra-a12.md` and `agent-report-96-infra-a12-fixes.md`; `docs/agent-runs/phase-15/review-report-08-state-machine.md` and `review-report-08-recheck.md`; `infra/terraform/modules/pipeline/main.tf`; `experiments/S1/run-sheet.md`; commits `b79103c`, `f75ac42`, and `f6dae97`. A number in brackets names its source. Short-name pointer: `docs/incidents/15-INC-01.md` points to this file, which is canonical. Related: 15-INC-02 (`docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md`), 15-INC-03 (`docs/incidents/15-INC-03.md`).

## Spec-format field index

| Spec field | Where in this report |
|---|---|
| Incident ID, start and end time, detection source, user-visible impact, trace and run IDs | Header table |
| Timeline | "Timeline (UTC)" |
| Root cause | "Root cause" and "Why controls did not catch it" |
| Recovery action | "Detection and response" (hotfix `f75ac42`, then teardown; no rollback) |
| Data-integrity assessment | "Impact", data-integrity bullet |
| Follow-up owner | "Corrective and preventive actions" (Owner column) and "Open items" |
| Preventive test or control | "Corrective and preventive actions" (P1 to P6) |

## Summary

The S1 `deploy.sh apply` started about 7 h before the agreed T0 of 11:00 CST [D-19, D-20 item 1]. It failed when it tried to create the Step Functions state machine, because the definition put `TimeoutSeconds` on two INLINE Map states, and ASL does not allow that.

Every other resource was created: Neptune, the VPC, about 14 interface endpoints, the ALB, the demo instance, and ECS services at 0 tasks. That partial stack ran unattended for about 21 h [D-20 item 1]. Teardown was blocked by the same invalid definition until the human hotfixed it in `f75ac42`. All running resources were removed on 2026-11-19 [D-20 item 3]. The data tier is retained by design.

## Timeline (UTC)

| Time | Event | Source |
|---|---|---|
| 2026-11-18 (agreed) | S1 moved to T0 = 11:00 CST (17:00Z), latest teardown start 17:00 CST, A12 cost-driven teardown start 16:37 CST. The run sheet states T0 as text (09:00 CST, `experiments/S1/run-sheet.md:11`). It was deliberately not edited, so that its approved hash stays valid. D-19 is the authority for T0. | D-19 and orchestrator note |
| 2026-11-18T08:19:10Z | Dev plan produced and later approved: 167 add, 5 change, 0 destroy, 0 replace. The human notes that "The state-machine definition is not visible in the plan text". The human writes "NOT applying now (overnight cost). The apply is the first S1 step at T0 11:00 CST". | D-19 continued |
| 2026-11-18T09:51Z | The human starts `scripts/deploy.sh apply` (plan `10be36a5…`, commit `b79103c`) at 03:51 CST, "NOT at the agreed T0 11:00 CST. My mistake." | D-20 item 1 |
| about 2026-11-18T09:53Z | Neptune cluster created. Manual snapshot `scholarchain-dev-bounded-graph-final-20261118095338`: "its timestamp is the cluster creation time" | D-20 item 3 |
| about 2026-11-18T10:12Z | Apply fails: `invalid Step Functions State Machine definition: SCHEMA_VALIDATION_FAILED: Field 'TimeoutSeconds' is not supported` (`module.stack.module.pipeline.aws_sfn_state_machine.this`, `modules/pipeline/main.tf:812`). Everything else exists. | D-20 item 1 |
| 2026-11-18T10:12Z to 2026-11-19T07:40Z | Partial stack runs unattended (about 21 h) | D-20 item 1 |
| 2026-11-19 (before 07:23Z) | The cleanup plan under `tf-plan` fails with AccessDenied on `states:ValidateStateMachineDefinition` ("the provider validates the definition even on plan -destroy"). The admin-profile plan fails on the same invalid definition. | D-20 item 3 |
| 2026-11-19T07:23:20Z | HUMAN HOTFIX (manual intervention), commit `f75ac42`, authored 01:23:20 -0600: removes the two `TimeoutSeconds = var.sizes_timeout_seconds` lines | `git show f75ac42` |
| 2026-11-19T07:23:31Z | Cleanup plan (admin, read-only): 0 add, 0 change, 153 destroy, no data-tier resource | D-20 item 3 |
| about 2026-11-19T07:40Z to 07:55Z | The human runs `scripts/cleanup.sh apply` (tf-cleanup role). It removes the VPC, the private zone, the Neptune instance, and service discovery; the data tier remains. The script exits 5 on 117 UNEXPECTED listings (stale tagging-API listings). Log groups are UNVERIFIED. | D-20 items 1, 3 |
| 2026-11-19, after teardown | Describe checks: no Neptune clusters, no VPCs (Project=scholarchain), no load balancers, no VPC endpoints, no EC2 instances | D-20 item 3 |
| 2026-11-19 | Cost Explorer evidence recorded; new operating rules (item 5) | D-20 continued |
| 2026-11-20 | Log groups checked directly by the human (admin profile): `/scholarchain/dev/bounded/api` 2,029,889 B, embedder 0 B, embedding-worker 0 B, loader 6,650,384 B, all with 30-day retention. RETAINED as evidence (negligible cost), expiring by retention. The log-group open item is CLOSED. | D-22 item 5 |
| 2026-11-21T04:29:43Z | Proper fix committed: `f6dae97` (Nov 20, 22:29:43 -0600; "review-08 APPROVE") | `git show f6dae97` |
| 2026-11-21 | Corrected cumulative cost (Cost Explorer Nov 1-21): gross about USD 26.7, above the USD 25 limit, fully credit-covered. See Impact and 15-INC-02. | D-26 |

## Impact

- **Cost, the human's figures of 2026-11-19** (Cost Explorer, usage only) [D-20 continued]: Nov 17 USD 0.12, Nov 18 USD 5.50, Nov 19 USD 2.39 (partial). **Incident cost: about USD 7.9 (the human's earlier estimate, kept as recorded).** Gross project usage was then estimated at about USD 19.8: Sep+Oct 1.28, Nov 1-11 10.04, Nov 12-16 about 0.5, Nov 17-19 about 8.0.
  - On that estimate, spend was above the A-3 pause point of USD 18 and below the A-3 hard stop of USD 22 (`docs/agents.md`, escalation rule 6).
  - It exceeds the S1 session cap of USD 5.50 for a session that produced no result.
  - For the next single session only, the human approved: hard stop USD 24.5 gross, pause point 23.5, session cap 3.50 [D-21 item 2].
- **Cost, corrected cumulative figures of 2026-11-21** [D-26]: Cost Explorer for Nov 1-21 by record type shows Usage 25.4119 and Credit -25.4119. With Sep+Oct 1.28, gross project usage is about USD 26.7, ABOVE the USD 25 project limit. Credits are about 26.7, so out-of-pocket cost is USD 0 (fully credit-covered). The human states the earlier estimates were low because billing lags.
  - The billing-lag correction applies to the **cumulative total**. The incident's own figure (about 7.9) has not been re-derived from the corrected data and stays the human's earlier estimate.
  - Exceeding the USD 25 limit is recorded as incident 15-INC-02 (`docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md`).
- **Time:** S1 produced no results, because no pipeline execution ran. The re-planned single session is Sat Nov 21 [D-21 item 7]. Phases 16 and 17 are compressed [D-21 item 8].
- **Rubric:** the course spec deducts for "cloud resources left running beyond the approved period without explanation" (quoted in work order incident-i1). Resources ran from 09:51Z Nov 18, before the approved window opened at 17:00Z, until about 07:55Z Nov 19, well past the latest teardown start of 17:00 CST (23:00Z) Nov 18 [D-19, D-20]. This report is the explanation. The human is also telling the instructor about the incident [D-20 continued].
- **Data integrity:** not affected, as far as the evidence shows.
  - The cleanup plan destroyed no data-tier resource [D-20 item 3].
  - No pipeline ran, because the state machine was never created, so nothing was loaded into the stores.
  - The only Neptune artifact left was a snapshot of the empty cluster [D-20 item 3]. The human deleted it ["D-21 item 1 and item 5 completed", 2026-11-20].
  - No destructive repair was done, and none is needed.

## Root cause

At `b79103c`, the INLINE Map states `size_map_hadoop` and `size_map_spark` carried `TimeoutSeconds = var.sizes_timeout_seconds` [D-20 item 2]. `git show f75ac42` removes exactly those two lines. ASL does not allow `TimeoutSeconds` on a Map state, so CreateStateMachine rejected the definition with SCHEMA_VALIDATION_FAILED [D-20 items 1, 2].

A second latent defect in the same states came to light in review-08: `ToleratedFailureCount = 0`, a DISTRIBUTED-mode-only field, on the INLINE Maps. It is at `b79103c:infra/terraform/modules/pipeline/main.tf:235` and `:295`, and was removed in `f6dae97` (`review-report-08-recheck.md`, item (e); current `main.tf:235`, `:295` keep only a comment).

## Why controls did not catch it

1. **The plan showed the definition as "(known after apply)"** [D-20 item 2]. The human noted before the apply that the definition was not visible in the plan text and asked for a post-apply check [D-19 continued]. No pre-apply check existed, so the plan checksum approval covered a definition nobody had seen.
2. **No test validated the rendered ASL.** `terraform validate` and tftest did not check the rendered definition against the Step Functions schema [D-20 item 2].
3. **No failed-apply teardown rule.** The S1 stop rules (A3 to A12, `experiments/S1/run-sheet.md:123-131`) depend on T0 offsets and spend. None of them covers an apply that fails, so the partial stack stayed up.
4. **The apply started outside T0.** Every stop rule and the latest teardown start count from T0 (`experiments/S1/run-sheet.md:11-15`). An apply at 03:51 CST [D-20 item 1], with no session in progress, left the stack unwatched, and none of the time-based or cost-based rules applied.
5. **Teardown depended on a valid definition.** The provider validates the definition even on `plan -destroy`, and `tf-plan` lacked `states:ValidateStateMachineDefinition` [D-20 item 3]. Recovery therefore needed a manual source edit.

## Detection and response

- **Detection:** the operator saw the apply error [D-20 item 1]. Nothing alerted on the running partial stack in the next 21 h. The evidence does not say whether the AWS Budgets alert (limit 23.7, alerts at 50/80/100 percent actual and 100 percent forecast, D-19 continued) fired.
- **Response:** the human did every step, and no agent ran any AWS, apply, or cleanup step [D-20 item 3]:
  1. The `tf-plan` cleanup plan failed.
  2. The admin plan failed.
  3. The human committed hotfix `f75ac42`, disclosed as a manual intervention.
  4. The admin read-only cleanup plan showed 153 destroys and no data tier.
  5. The human ran `cleanup.sh apply`.
  6. Describe checks.
- **Rollback:** not used. This was a failed first create with no prior known-good release in the session, and teardown was the correct recovery.

## Corrective and preventive actions

| # | Action | Owner | Status | Source |
|---|---|---|---|---|
| C1 | Remove the forbidden Map `TimeoutSeconds` lines (hotfix) | human | DONE, `f75ac42` | D-20 item 3 |
| C2 | Proper fix: top-level execution `TimeoutSeconds = min(worst case, session_wall_clock_seconds)`, 21600 s (6 h) with the defaults. Per-Task timeouts stay the primary bound. | infra-engineer | DONE, `f6dae97`; review-08 REQUEST_CHANGES, then re-check APPROVE | `main.tf:329-346`; `variables.tf:237-244`; `review-report-08-recheck.md` (e) |
| C3 | Size guard: `CheckSizeCount` / `FailTooManySizes` / `FailBadSizes` stop the execution before any cluster starts | infra-engineer | DONE, `f6dae97` | `main.tf:385-421`; `variables.tf:226-233` |
| C4 | Remove `ToleratedFailureCount` from the INLINE Maps | infra-engineer | DONE, `f6dae97` | `review-report-08-recheck.md` (e) |
| P1 | tftest walks every state (top level, Map, Parallel) against the ASL-allowed fields for each type. Proven to fail when `TimeoutSeconds` is re-added. | infra-engineer | DONE, `infra/terraform/environments/dev/tests/state_machine_schema.tftest.hcl` | `agent-report-93-infra-a12.md` |
| P2 | `scripts/plan.sh` validates the placeholder render (`pipeline_definition_render`) and every known definition with the read-only `validate-state-machine-definition`, and refuses an unknown definition without a validated render (exit 3) | infra-engineer | DONE, `f6dae97`. Not yet proven live: the first live plan must show `definition_check=PASS render_validated=1` | `scripts/plan.sh:368-465`; `review-report-08-recheck.md` (d), "Unverified" |
| P3 | `tf-plan` role gains `states:ValidateStateMachineDefinition`, so destroy plans and the pre-check work under the plan role (a security change, rule 3) | infra-engineer authors; the human applies | DONE. Bootstrap-dev-7 planned 0 add / 1 change / 0 destroy (plan-extra gains states:ValidateStateMachineDefinition on `*`, aws:RequestedRegion = us-east-1), then applied by the human (`infra/terraform/bootstrap/main.tf:620-630`) | "D-21 item 1 and item 5 completed" (2026-11-20); `agent-report-93-infra-a12.md` |
| P4 | Rules: apply only at the agreed T0, after the human confirms they will stay for the whole session; every failed apply is followed at once by session teardown; no AWS calls by agents | human | IN FORCE from 2026-11-19 | D-20 item 5 |
| P5 | Write the P4 rules and the confirmed T0 into the re-planned session run sheet as stop rules | experiment-engineer | DONE as text: `experiments/S1/run-sheet.md:73` ("Failed apply: immediate SESSION teardown (D-20 item 5) ... An apply starts only at T0 with the human present"). Compliance: in session 2 the apply was again early (15-INC-02). In the final run T0 moved past the sheet's 21:14 CST limit by the human's decision (D-37; 15-INC-03, discrepancy 3). | this report; run sheet |
| P6 | Runbook entry: a failed apply leaves a partial stack, and the teardown path when a definition is invalid | documentation-engineer | DONE: `docs/runbook.md:120` ("Procedure: a failed apply leaves a partial stack (incident-report item P6)") and `:117` | this report; `docs/runbook.md` |

## Open items

1. **117 stale tagging-API listings** made `cleanup.sh` exit 5. This is a Phase 14 backlog item [D-20 item 3]. Owner: infra-engineer.
2. **A-3 budget revision.** It is moved to Phase 17 [D-21 item 2]. Until then, `docs/agents.md` still states pause 18 / hard stop 22, and D-21 item 2 is the authority for one session only. Factory-engineer's earlier A-3 text (agent-report-95) is superseded [D-20 orchestrator note]. Owners: factory-engineer, then human ratification.
3. **P2 first live proof** is pending (see the table).
4. **Instructor headroom request** (up to about USD 27). The answer is pending, and the plan assumes no [D-20 continued].

## Update 2026-11-23 (Phase 15 close, D-38)

No new fact changes this incident's root cause, impact, or data-integrity assessment. Later records add:

- **Open item 1 (stale tagging-API listings): still OPEN, and it recurred.** The final run's cleanup report lists 168 UNEXPECTED lines (166 `tagged`, 2 `emrcluster`), which D-38 attributes to stale tagging-index entries (`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/cleanup-report.txt`; 15-INC-03, F7). Owner: infra-engineer.
- **Open item 2 (A-3 budget revision):** `docs/agents.md` now carries A-3 as ratified (pause 18, hard stop 22, project 25, D-01 and D-03). The overrun beyond 25 was handled by the instructor's one-time exception (D-27), not by an A-3 change. Whether the further Phase 17 revision named in D-21 item 2 is still planned is UNKNOWN from the records read. Owners: human, factory-engineer.
- **Open item 3 (P2 first live proof):** no record of a live `plan.sh` output with `definition_check=PASS render_validated=1` was found in the files read. Still OPEN, evidence UNKNOWN. The state machine was created without error in session 2 and in the final run (15-INC-02; 15-INC-03 evidence E3), which is consistent with P2 but is not the P2 output itself.
- **Open item 4 (instructor headroom):** answered. The instructor approved one final run with up to USD 3 additional usage as a one-time exception (D-27, `docs/agent-runs/phase-15/instructor-approval-2026-11-21.md`).
- **Cumulative cost:** gross 27.06 at the exception baseline (D-29). After the final run, the human's note reads "gross ~28.2" (final run `raw/S1/timeline.txt` line 14; a human note, not a billing export). This incident's own figure (about 7.9) is still the human's earlier estimate and has not been re-derived.
- **P5, P6:** done as text (see the table).

## Lessons

- A "(known after apply)" resource in an approved plan is unreviewed. Validate a render, or refuse the plan.
- Schema validity belongs to the service, not to HCL. Test rendered output with the service's own validator.
- A failed apply ends the session. Teardown is the default, and it must not depend on the defective resource being valid.
- Every time-based and cost-based stop rule assumes the apply starts at T0 with the human present. An apply outside T0 cancels all of them.
