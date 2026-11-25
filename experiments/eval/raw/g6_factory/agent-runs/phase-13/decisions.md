# Phase 13 decisions log

Assembled by the orchestrator. Each entry quotes the human's own message in the Phase 13 orchestrator session or restates it closely. This file records decisions. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-11-05): operating rules carry over

**Context.** Phase 12 and constitutional amendment A-2 are committed and ratified (`f72ae0f` is the A-2 commit; the session was restarted). This is a fresh orchestrator session for Phase 13, which also prepares the Phase 14 smoke deploy.

**Decision (human, verbatim in substance):** the D-02 operating rules and the D-10 standing rule carry over.

- The Phase 8 D-02 operating rules, as restated in `phase-11/decisions.md` D-01 item 1 and `phase-12/decisions.md` D-01 item 1: one code-reviewer pass per phase step; only critical, major and security findings block; minors and nits go to the backlog; re-review only after a major fix; a focus list of 3 to 5 items per review work order; a targeted `testOnly` plus a probe after every dispatch, and one foreground `sbt -batch clean check` per phase; parallel tracks only for disjoint owners, with at most one sbt/JVM at a time; `docs/integration-contract.md` is the shared cross-track contract and changes need the human's approval; stop only for reserved decisions, usage limits (no auto-continue), or the gate.
- The Phase 11 D-10 standing rule: a repair that touches messages, routes or wire formats re-runs its contract suites (the affected module's `crossModuleTests` `contracts.*` suites, plus any suite that pins the changed text) before it reports.

## D-02 (2026-11-05): the pending Phase 12 items

**Decision (human, verbatim in substance):**

1. **Synthesis model:** `us.amazon.nova-2-lite-v1:0`. Dispatch the C-8 contract text. Haiku stays a config-only switch-back.
2. **Entity-resolution adjudication** also moves to Nova 2 Lite (config only).
3. **Cleanup role:** the same SSO-only trust as the other roles (no MFA condition).
4. **SSO trust pattern** tightened to the human's exact role: `AWSReservedSSO_AdministratorAccess_2bba6f730bc64584`.
5. **The IAM diff in `phase-12/agent-report-09-infra-12c-2b.md`:** approved (with item 4).
6. **A-2:** ratified and committed.
7. **Smoke-deploy scope:** (b), loader entry points plus a tiny fixture load.
8. **DLQ:** approve `stores.embedding_dlq_url` and read-only DLQ access for the worker role.
9. **API-key secret format** (contract section 8): approved.
10. **Manual budget:** (a), import it into the bootstrap state.
11. **Contract:** bump to `integration-contract-v3`.
12. **Smoke test:** the human runs it with the human's SSO profile; no new role.
13. **ops-read:** state reads limited to `terraform.tfstate` only.
14. **State-bucket KMS grants** for the tf roles and ops-read: written by infra-engineer into the bootstrap Terraform. The human applies them; no hand edits to key policies.
15. **EMR:** the 64-vCPU quota is approved (verified 64.0), so the bounded cluster may use up to 5 instances as designed. Keep the 16-vCPU fallback variable for safety.
16. **`snapshot_label`:** the human supplies it at each plan.

**Also requested:** save `prompt.md` (the course-spec Phase 13 work order, verbatim; done), then report (a) what Phase 13 requires that 12c already delivered and the gaps, (b) the split for the gaps plus the D-02 changes, (c) a step-by-step smoke-deploy runbook for the human, with expected cost per hour and the exact commands, and (d) the Nova 2 Lite Part B command with the prices to fill in. Then wait for the human's go.

**Orchestrator notes (not human decisions).**
- At session start the `aws-api`, `github` and `terraform` MCP servers failed to connect (timeout, connection closed).
- Read-only checks made for the report (2026-11-05):
  - `scripts/check.sh` runs only `sbt -batch check`; `scripts/run-experiment.sh` and `scripts/archive-evidence.sh` do not exist; `.github/workflows/check.yml` exists.
  - `infra/terraform/environments/dev/backend.tf` is still fully commented out (local state); the state bucket and its KMS key are not defined in any Terraform (`bootstrap/variables.tf:65` takes only `state_bucket_name`).
  - The synthesis IAM still grants the Haiku profile (`modules/iam/variables.tf:81-93`, `modules/stack/variables.tf:168`); the EMR adjudication defaults are Haiku (`modules/emr/variables.tf:118-127`).
  - `modules/storage/src/main` has no `def main` (no loader entry points).
  - No Haiku reference exists in any module's main sources, so items 1 and 2 are Terraform and contract changes only.
  - The API key secret format is documented at `modules/services/src/main/scala/scholarchain/services/auth/CachedApiKeyStore.scala:18-24`; the stored hash is the SHA-256 of the secret half of `<keyId>~<secret>` (`ApiKeyAuth.scala:91-99`).

## D-03 (2026-11-05): answers to the report questions; go

**Decision (human, verbatim in substance):**

1. **Fixture:** spark-engineer, `modules/spark/src/test/resources/smoke-fixture/`, generated by the real Spark export.
2. **DLQ access:** `sqs:GetQueueAttributes` only.
3. **Smoke-token secret container:** Terraform, dev only, no value.
4. **Identities:** the human runs every AWS command, including `package.sh`, `deploy.sh verify`, `cleanup.sh inventory` and `report`. No agent gets an AWS profile.
5. **Budget: D-02 item 10 is amended. No import.** Terraform creates its own `scholarchain-project-budget`; the manual console budget stays as an extra safety net (the first two budgets are free). No import block in 13-I1.
6. **Bootstrap state** migrates into the new state bucket after the first bootstrap apply; the runbook gets the migration step.
7. **Runbook:** every `scripts/*.sh` step runs in Git Bash, not PowerShell, marked clearly at the top. Add the session-manager-plugin install command for Windows.
8. **Go:** Wave 1, then Wave 2, the reviews, and a report to the human for the gate. Stop on usage limits.

**Orchestrator routing (not human decisions).**
- Wave 1, in parallel (disjoint owners; sbt serialized by the lock): 13-I1 (infra-engineer, Terraform), 13-D1 (domain-engineer, `stores.embedding_dlq_url`), 13-S1 (storage-engineer, loader entry points and the bulk-load role key), 13-F1 (spark-engineer, smoke fixture).
- The DLQ key adoption in storage waits for 13-D1 and goes into a follow-up.

## D-04 (2026-11-06): sbt gate green; check.sh gate attempt 01

**Evidence (human, foreground):**
- `sbt -batch clean check`: EXIT=0 at 6:11:59 PM on 2026-11-06. Per block: core 494, storage 1461, crossModuleTests 1637, rag 666, services 183, hadoop 154, spark 106. `verify-tests-ran.sh --check`: FRESH.
- **check.sh gate attempt 01:** `bash scripts/check.sh --skip-sbt` gave EXIT=5. Every gate passed except guard-selftest ("timed out after 600s").
- Standalone guard-selftest: 537 passed, 0 mismatched, real 15m55s (sys 8m31s). This is Windows Git Bash process-spawn speed, not a guard defect.

**Decision (human, verbatim in substance):**
1. infra-engineer makes the guard-selftest timeout in `check.sh` configurable, default 2400 s, with a fixture test (D-10: re-run the script fixtures).
2. No Scala or build change, so the sbt gate stays valid.
3. Then the human reruns `check.sh --skip-sbt` only.

## D-05 (2026-11-06): check.sh gate attempt 02 green; Phase 13 accepted

**Evidence (human, foreground):** `bash scripts/check.sh --skip-sbt` (attempt 02, after 13-I2-R3): every gate PASS (agent-files, guard-selftest, json, bash-syntax, shellcheck, dataset-syntax, dataset-shellcheck, datasets, terraform-fmt, terraform-validate); sbt SKIPPED; `::result:: PARTIAL code=7`; EXIT=7. The sbt gate (D-04, EXIT=0, marker FRESH) still stands; 13-I2-R3 changed no Scala, sbt or project file (orchestrator `verify-tests-ran.sh --check`: FRESH).

**Decision (human, verbatim in substance):** with the sbt gate and check.sh attempt 02 green, **Phase 13 is accepted**. Update `human-gate-draft.md` and `git-add-list.md`; the human commits.
