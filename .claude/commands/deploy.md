---
description: Route a gated ScholarChain deployment of an approved commit and Terraform plan to deploy-engineer.
argument-hint: <environment dev|staging> <approved-plan-sha256> <approval-record-path>
allowed-tools: Agent, Task, Read, Grep, Glob, Bash(git status --porcelain), Bash(git rev-parse HEAD)
---

# /deploy

Arguments: `$ARGUMENTS`

You are the orchestrator. Do not deploy anything yourself. Check the
preconditions, then delegate to the responsible agent with a single work
order.

## Responsible agent

`deploy-engineer`. It runs approved scripts and reports what happened. It
does not write Terraform, scripts, or application source (spec lines 298,
343, 1983). `infra-engineer` owns the scripts and the Terraform (spec line
342).

## Arguments

1. `environment`: must be `dev` or `staging`, named explicitly by the human.
   Refuse any other value. If it is missing, stop and ask the human. A
   deployment has no default environment (escalation rule 5 in
   `docs/agents.md` requires a human approval that names it).
2. `approved-plan-sha256`: the Terraform plan checksum the human approved.
3. `approval-record-path`: the human-written approval record under
   `docs/agent-runs/<phase>/`.

If argument 2 or 3 is missing, stop and ask the human. Do not guess.

## Preconditions (orchestrator checks before delegating)

Stop with `BLOCKED-ON` naming the owner if any check fails.

1. Clean tree: `git status --porcelain` prints nothing (spec lines 1908,
   1980). Owner: human.
2. Commit recorded: `git rev-parse HEAD` is the commit named in the approval
   record.
3. Reviewed plan: the approval record names this plan checksum and
   environment, and it links a `code-reviewer` verdict on the plan (spec lines
   315, 1968).
4. Human approval: the approval record states the target AWS account, the
   Region, the cost bound, that there is no unexplained destroy or
   replacement, and that the deployment command is approved (spec lines
   1968-1972). The human writes this record. You and the agents never create
   or edit it (spec line 351).
5. Tests current: the repository test marker `.claude/.last-test-run` checked by
   `.claude/hooks/verify-tests-ran.sh` is newer than every source change, so
   `sbt check` is current for HEAD (spec lines 365, 389). Owner:
   the source owner (re-run `sbt check`); `build-engineer` if the task is missing.
6. Scripts exist: `scripts/deploy.sh`, `scripts/smoke-test.sh`,
   and `scripts/rollback.sh` exist and are committed. Owner:
   `infra-engineer`.
7. Rollback plan: the approval record names the last known-good release that
   `rollback.sh` would restore.

## Work order for deploy-engineer

Delegate with this content. Put the actual values in; include no other task
details.

- Target: environment, commit SHA, plan checksum, and approval record path.
- The apply step, `scripts/deploy.sh apply`, is human-only. The human runs it
  in the foreground with the human-held apply credentials before this work
  order is sent, and the work order records that it was run and its plan
  directory. If it has not been run, do not delegate: stop with
  `BLOCKED-ON human`.
- Only these commands are allowed:
  - `scripts/deploy.sh verify` for the environment and plan directory, in
    the way that script documents.
  - `scripts/smoke-test.sh <environment>`
  - `scripts/rollback.sh list` and `scripts/rollback.sh plan`, only if smoke
    tests or stabilization fail, and only to the last known-good release.
    This is the active-deployment case of `/rollback`. The agent then
    returns `BLOCKED-ON human` with the rollback plan checksum and manifest
    checksum; the human applies it.
- Before running the verify step, confirm again that the tree is clean.
- Wait for stabilization with a bounded timeout. Check that deployed image
  digests and task revisions match the commit (spec lines 1984-1985).
- If anything fails: collect the evidence, apply the rollback policy, and do
  not repair data (spec lines 1987-1988).

## Must refuse

- Running `terraform apply` or `destroy` directly, `scripts/deploy.sh apply`
  in any form (by path, through a shell or wrapper, or under a
  pseudo-terminal), or any command outside the approved steps above. The
  apply is run only by the human, through `scripts/deploy.sh apply`.
- Editing Terraform, scripts, application source, or the approval record.
- Deploying to production or to any environment other than `dev` or
  `staging`.
- Deploying with a dirty tree, a plan checksum that does not match, a stale
  test marker, or no human approval.
- Force pushes, destructive AWS operations, and cleanup. Cleanup is a
  separate operation that requires explicit human invocation (spec line
  1857); its destructive steps (`scripts/cleanup.sh apply` and
  `empty-buckets`) are human-only.

## Evidence to record

`deploy-engineer` writes the deployment execution record under
`reports/deployments/` (and a release record under `reports/releases/` when
requested), which it owns. Its final report is filed by the orchestrator
under `docs/agent-runs/<phase>/`. The report includes: commit SHA, plan
checksum, account, Region, environment, the exact script command lines and
exit codes, stack outputs, health status, image digests, task revisions, smoke
test results, active alarms, and any rollback action (spec lines 1981, 1989,
1994-1998).

No agent approves its own deployment (spec line 305). The human reviews the
report.
