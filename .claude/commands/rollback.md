---
description: Route a bounded rollback to the last known-good ScholarChain release via the approved rollback script - deploy-engineer during an active deployment, incident-responder otherwise.
argument-hint: <environment dev|staging> <reason or incident-id>
allowed-tools: Agent, Task, Read, Grep, Glob, Bash(git status --porcelain), Bash(git rev-parse HEAD)
---

# /rollback

Arguments: `$ARGUMENTS`

You are the orchestrator. Do not roll back anything yourself. Delegate to the
responsible agent.

## Responsible agent

Chosen by the rule in `docs/agents.md` (Rollback row):

- During an active deployment (a `/deploy` work order is open and its report
  is not yet filed): `deploy-engineer`.
- Otherwise: `incident-responder`, which also records or links the incident
  under `docs/incidents/` (spec line 346).

Both only run the read-only steps `scripts/rollback.sh list` and
`scripts/rollback.sh plan`. Neither writes that script; it belongs to
`infra-engineer` (spec lines 298, 342, 343). A rollback is a re-plan with
the last known-good image tag. The human approves each rollback plan and
applies it with `scripts/deploy.sh apply`, which is human-only. After the
apply, a separate `deploy-engineer` work order runs `scripts/deploy.sh
verify` and `scripts/smoke-test.sh` against the rolled-back revision
(deploy-engineer owns the release and deployment records that verify
writes).

## Autonomy limit

Without further human approval, the agent may only plan a revert of
application services in `dev` or `staging` to the last known-good release.
That release must already be recorded in an earlier deployment report or
release record. Applying the plan is always the human's step. Every other
action escalates to the human.

## Preconditions

1. Environment is `dev` or `staging`. Otherwise refuse.
2. There is a recorded last known-good release (commit SHA and image
   digests), and a deployment report under `reports/deployments/**` or
   `docs/agent-runs/**` shows it passed smoke tests. If none exists, stop with `BLOCKED-ON human`.
3. `scripts/rollback.sh` and `scripts/smoke-test.sh` exist and
   are committed. If not, stop with `BLOCKED-ON infra-engineer`.
4. A reason or incident ID is given.

## Work order for the responsible agent

- Only these commands are allowed:
  - `scripts/rollback.sh list` and `scripts/rollback.sh plan` for the
    environment, targeting the recorded last known-good release.
- Return `BLOCKED-ON human` with the rollback plan checksum and manifest
  checksum. The human applies the plan.
- Verification after the human's apply is a separate work order for
  `deploy-engineer`: `scripts/deploy.sh verify` for the rollback plan
  directory, then `scripts/smoke-test.sh <environment>`. It checks that the
  restored image digests and task revisions match the known-good record.
- If the rollback plan, the verification, or its smoke test fails, stop. Do
  not retry with different targets, and escalate.

## Escalate to the human (do not act)

- Anything that touches data: schema reversal, restoring from backups,
  re-running loads, or deleting or rewriting records in S3, DynamoDB,
  Neptune, or S3 Vectors (spec lines 346, 1988).
- Anything security-related: suspected credential exposure, IAM changes, key
  rotation.
- Anything destructive or state-changing: applying the rollback plan
  (`scripts/deploy.sh apply`, human-only), `terraform apply` or `destroy`,
  deleting resources, EMR termination, scale changes, cleanup.
- Rolling back to anything other than the recorded last known-good release.

## Must refuse

Editing scripts, Terraform, or source. Running commands other than the ones
listed, including `scripts/deploy.sh apply` in any form or a pseudo-terminal
wrapper. Force pushes or history rewrites. Declaring the incident closed.

## Evidence to record

If `deploy-engineer` ran the rollback, it records it under
`reports/deployments/`. If `incident-responder` ran it, the record goes in
the incident report under `docs/incidents/`. Either way, the orchestrator
files the agent's final report under `docs/agent-runs/<phase>/`. The report includes: reason or incident ID,
the from and to commit SHAs and image digests, the exact command lines and
exit codes, start and end times, smoke test results, active alarms, and any
items escalated (spec lines 3118, 3120-3132).
