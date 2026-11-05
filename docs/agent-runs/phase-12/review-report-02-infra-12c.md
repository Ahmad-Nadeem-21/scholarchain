# Review report 02: code-reviewer, infra 12c (scripts and budget move; read-only)

Archived by the orchestrator from the reviewer's final report (2026-11-04). Condensed.

**Verdict: REQUEST_CHANGES.** 0 critical, 3 major (M1 and M2 are security), 8 minor, 3 nit.

## Found sound
- `terraform apply` gets a saved plan only. There is no `-auto-approve` and no apply-time `-target`.
- `..` is refused, a wrong environment is refused, a changed lock file is refused, and the approved checksum must equal both the recorded and the manifest values.
- **Secrets:**
  - the smoke key is held in memory and reaches curl through `--config -` on stdin;
  - tracing is refused;
  - the ERR trap prints the unexpanded command;
  - the ECR password goes only through `--password-stdin`;
  - response bodies stay in a mode-700 directory that is removed at exit.
- **AWS writes:** the only ones are package.sh (`s3 cp`, docker push), `cl_empty_bucket` (`delete-objects`) and `start-execution`. Rollback and verify are read-only, and there is no `ecs update-service`.
- **Cleanup scope:** session mode refuses the data tier, staging is refused, and an R9 foreign or unknown hosted zone blocks the plan.
- **Budget:** `foundation` is called only from bootstrap, no `budgets:` action remains in any role, and the tests pin the budget.
- **Q2 (orchestrator, read-only, 2026-11-04):** `git diff b2c5714 -- infra/terraform/bootstrap/main.tf` (20 insertions, 29 deletions) removes only the `budgets:` statements. No trust-policy, boundary or other Allow line was added.

## Major (blocking)
- **M1 (security): the human-only gates rest only on a TTY test that an agent can fake.**
  - **Where:** `deploy.sh:235-238`; `cleanup.sh:202-210`, used by `empty-buckets` (:432) and `apply` (:492).
  - **Why the other gates don't hold:** the checksum and the typed token are printed by agent-runnable steps (`plan.sh:426`, `cleanup.sh:426-427`), and the token can be derived. The apply role's trust policy has no MFA condition (`bootstrap/main.tf:168-178`), unlike the cleanup role (:180-195). And `plan.sh:48-49` names the tf-apply profile as the planning identity.
  - **Scenario:** an agent runs `deploy.sh apply` under a pseudo-terminal wrapper (`script -qec`, python `pty.spawn`) with the checksum it just printed.
  - **Guard:** `guard-dangerous.sh:2849-2858` only re-inspects the command embedded in `script`. Whether a wrapper passes is unverified (Q1).
  - **Agent file:** `.claude/agents/deploy-engineer.md:3` and its step 4 (:58) contradict D-02 item 1.
  - **Fix:**
    - factory-engineer: narrow deploy-engineer to `verify` and the read-only cleanup steps; deny `deploy.sh apply`, `cleanup.sh apply`, `cleanup.sh empty-buckets` and pseudo-terminal wrappers; add selftest rows.
    - infra-engineer: stop treating the TTY as proof of a human, and separate the planning identity from the apply identity.
    - human: optionally add MFA to the apply role's trust policy (escalation rule 3).
- **M2 (security): TOCTOU on approval artifacts.**
  - **Where:**
    - `deploy.sh` hashes the plan at :259 and applies it at :318, after the identity check, the ECR call and init;
    - `cleanup.sh` hashes at :250 and applies at :533;
    - `run-bounded-pipeline.sh` reads the bundle values (:339-345) before hashing the bundle (:350), and hashes `input.json` (:353) but sends it later as `file://` (:376).
  - The plan directory check is a string prefix only (`deploy.sh:192-196`), so symlinks are accepted.
  - **Fix:** copy every approval artifact once into a private `mktemp -d` (mode 700). Hash the copy, read every gate value from it, and pass only the copy to terraform and Step Functions. Refuse symlinks.
- **M3: the cleanup report claims REMOVED when an after-section failed.**
  - **Where:** `cl_try` returns empty output on failure (`cleanup-lib.sh:67-72`), so `cl_diff` counts every before-item of that kind as REMOVED (:355-357). The report fails only on three mandatory sections (`cleanup.sh:477-486`).
  - **Scenario:** a missing `rds:DescribeDBClusters` or `elasticmapreduce:ListClusters` permission prints `REMOVED neptune ...` and exits 0. The same holds for neptune-snapshots, secrets, ecr-repository, log-groups and env-vpcs.
  - **Fix:** print `UNVERIFIED` when the after-section is UNKNOWN, exit 5 on any UNKNOWN feeding section, and add fixtures for rds, emr and secretsmanager failures.

## Minor
- **m1:** `empty-buckets` (`cleanup.sh:430-465`) never checks the before-inventory hash or its age. The bucket list is not bound to the account or to the buckets in the full plan.
- **m2:** unhashed manifests drive gates. Editing `stateful_destroy_or_replace` or `dirty` in `plan-manifest.env` (`deploy.sh:209,246,276`) skips `--accept-stateful-actions`. The pipeline provenance fields (`run-bounded-pipeline.sh:301-310`) are outside the bundle.
- **m3:** `--approved-instances` is not enforced. The cluster size comes from Terraform `var.emr` (`modules/pipeline/main.tf:122-140`), so an approval of 2 can still run at up to 5.
- **m4:** placeholder jar URIs can reach a real start (`run-bounded-pipeline.sh:234-264`). package.sh `--only image` truncates the manifest, and start never re-checks the jar hashes.
- **m5:** `--accept-remaining` works in the agent-runnable `report` (`cleanup-lib.sh:216-219,377-379`), and `report` overwrites the human apply's after-inventory and report files (`cleanup.sh:467-473`).
- **m6:** shellcheck was lowered to `-S warning`, which drops SC2086 and the other info checks, and the runner passes when shellcheck is absent (`run-fixtures.sh:903-910`). The reviewer accepts `-S info` with an explicit exclude list, and only if a missing shellcheck counts as a failure.
- **m7:** `rollback.sh:316` reads `LATEST` after `plan.sh`, so a concurrent plan can swap it.
- **m8:** `smoke-test.sh:204-207` kills only the `aws` PID, so a `session-manager-plugin` child may survive (live check).

## Nit
- **n1:** `environments/dev/terraform.tfvars:3` still lists `budget_alert_emails`.
- **n2:** the dry-run `--bucket` line has no `--key` (`run-bounded-pipeline.sh:247`).
- **n3:** `package.sh:168` picks a jar with `ls -t`.

## Questions
- **Q1 (factory-engineer):** does the guard allow `script -qec`, python `pty` or `unbuffer` wrapped around `bash scripts/deploy.sh apply` and `bash scripts/cleanup.sh apply`? A selftest row would settle it.
- **Q3:** live `terraform output -json` parsing, and the CLI JMESPath and `--max-items` behaviour, were not tested.
- **Q4:** the pipeline bundle checksum is not proof of a human. An agent can run `prepare` and then `start`. That is acceptable only if the work order carries the human's approval of that checksum. The human should confirm the design.
