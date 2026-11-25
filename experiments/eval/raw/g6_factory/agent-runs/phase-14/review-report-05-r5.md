# Review report 05: code-reviewer, 14-R5 (dashboard widget 7, Cloud Map failure_threshold, D-13)

The orchestrator archived this from the reviewer's final report on 2026-11-10. It is condensed. The orchestrator's diff check is added at the end.

**Verdict: APPROVE.** Critical 0, major 0, minor 1, nit 2.

## Focus answers
1. **Widget-7 rows are correct.**
   - `concat(list...)` joins the per-model three-row tuples one level only (`modules/monitoring/main.tf:356`).
   - Each model's first row repeats the full namespace, so the `.` shorthand never crosses models.
   - No other widget uses `flatten`. Widget 1's `"..."` rows are the documented "repeat everything" form.
2. **The test is a genuine regression test.** `jsondecode(dashboard_body)` must give every row as a list (`tftest:96`), and widget 7 is pinned to 6 rows of 4 (`:139-148`). The old `flatten` output would fail line 96 or error at line 106.
3. **Cloud Map:**
   - `failure_threshold = 1` matches the value Cloud Map returns (`modules/ecs/main.tf:87-89`).
   - A record, TTL 10 and MULTIVALUE are unchanged.
   - `service_registries { registry_arn }` is correct for A records with awsvpc.
4. **Scope:** no IAM, bootstrap or environment-root change.

## Findings (backlog, infra-engineer)
- **minor:** if both model IDs are empty, `concat()` gets zero arguments and fails the plan, and an empty `metrics` array would be rejected anyway. This cannot happen with the stack defaults. **Fix:** add a non-empty validation or a conditional widget, plus a test case.
- **nit:** the Cloud Map tftest runs against the mock provider, so it proves only the configuration. The real gate is the next `scripts/plan.sh`.
- **nit:** the Bedrock `ModelId` dimension for an inference-profile ID is still unverified (`monitoring/main.tf:249`). This is pre-existing.

## Open questions and the orchestrator's checks
- **(a)** The next `plan.sh` must show **no change** to `aws_service_discovery_service.api`. Never apply a replacement, because the delete fails with `ResourceInUse`. The fallback is `ignore_changes`, which needs a re-review.
- **(b) The orchestrator checked with `git diff`:**
  - `modules/ecs/main.tf` changes only `health_check_custom_config {}`, which becomes the `failure_threshold = 1` block with a comment;
  - `modules/monitoring/main.tf` changes only the widget-7 `metrics` line (`flatten` to `concat(...)`), plus `terraform fmt` re-alignment of the five neighbouring attributes and a comment.
  
  Nothing else changed. The tree contains only those two files, the new tftest and phase-14 evidence.
- **(c)** Test results: agent report 24 gives dev 70/0, staging 7/0, bootstrap 35/0.
