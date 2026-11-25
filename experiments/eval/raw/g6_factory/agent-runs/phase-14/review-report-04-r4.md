# Review report 04: code-reviewer, 14-R4 (SFN read set and cleanup log delivery, D-12)

The orchestrator archived this from the reviewer's final report on 2026-11-10. It is condensed.

**Verdict: APPROVE.** Critical 0, major 0, minor 1, nit 1.

## Focus answers
1. **The new statement covers the denied call.**
   - `local.arn_sm` (`bootstrap/main.tf:110`, prefix at `:86`) matches `stateMachine:scholarchain-dev-bounded-pipeline`.
   - `ReadStateMachineVersionsOfThisEnvironment` (`:493-498`) holds only the two List actions.
   - **The attachment to all three roles is confirmed:**
     - plan: `plan_policies.refresh-read` (`:733`, for_each at `:1866`);
     - apply: `apply_policies.refresh-read = refresh_read_with_state` (`:1789`, `:1817`);
     - cleanup: `cleanup_policies.refresh-read` (`:1795`, `:1839`);
     - the merge happens through `source_policy_documents` (`:543-548`).
2. **Least privilege holds.**
   - The cleanup log-delivery statement (`:1548-1554`) has only Delete, Get and List, on `*` with the Region bound. That matches the boundary's existing `NoResourceLevelSupport` (`:340-350`).
   - The apply role gains no delete.
   - ops-read (`:738-741`) and the boundary (`:340-388`) are unchanged.
   - `publish` is not set in `modules/pipeline`, so no versions exist.
3. **Remaining reads:**
   - `states:Describe*` and `ListTagsForResource` are in `DescribeInfrastructure` (`:408-409`), which all three roles have.
   - Apply has `logs:GetLogDelivery` and `ListLogDeliveries` (`:1061`, `:1067`); **plan does not**.
   - That only matters if the provider's state-machine refresh calls the CloudWatch Logs delivery API (open question 1).
4. **The pins constrain the additions** by exact set equality (`tftest:666-674`, `:707-717`). The allowlists changed only by the new Sid (`:223`, `:236`).

## Findings (backlog, infra-engineer)
- **minor:** `tftest:719-723` (and `:697-699`) are vacuous for the `aws_iam_policy.apply[...]` and `plan[...]` halves. The mock `aws_iam_policy_document` replaces every `.json` with a fixed document. The fix is statement-level checks that `logs:DeleteLogDelivery` is absent from `apply_network_compute`, `apply_data` and `refresh_read` statements. There is no defect today: a grep finds `DeleteLogDelivery` only at `:1551` and in the boundary wildcard `:350`.
- **nit:** `tftest:722-723`. The boundary check passes even though the boundary allows `logs:*LogDelivery`, which is intended as a ceiling for stack roles. Reword the message.

## Open question
- Does provider 6.x's `aws_sfn_state_machine` read call CloudWatch Logs during refresh? The reviewer's understanding is that `loggingConfiguration` comes from `DescribeStateMachine`. **If a plan-role refresh is ever denied on `logs:*LogDelivery`,** add the read-only actions to `plan-extra`.
