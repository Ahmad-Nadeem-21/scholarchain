---
description: Route a bounded ScholarChain data pipeline run to deploy-engineer through the approved scripts/run-bounded-pipeline.sh.
argument-hint: <environment dev|staging> <dataset-manifest-or-snapshot> <sample-size> <cost-cap-usd>
allowed-tools: Agent, Task, Read, Grep, Glob, Bash(git status --porcelain), Bash(git rev-parse HEAD)
---

# /run-pipeline

Arguments: `$ARGUMENTS`

You are the orchestrator. Do not run the pipeline yourself. Delegate to the
responsible agent with a single work order. Subagents never call each other
(spec line 290).

## Responsible agent

`deploy-engineer`. It executes the approved script and reports; it does not
author it. `scripts/run-bounded-pipeline.sh` belongs to `infra-engineer`
(spec lines 298, 342, 1919-1921). A pipeline run that is part of an
experiment goes through `/experiment` instead.

## Required bounds

All four are required. If any is missing, stop and ask.

- `environment`: `dev` or `staging`. Nothing else.
- `dataset scope`: a committed dataset manifest or snapshot ID under
  `datasets/`.
- `sample size`: an explicit record limit.
- `cost cap`: a USD ceiling. If the estimated cost is above it, stop before
  submitting.

## Preconditions

1. Clean tree, and HEAD recorded.
2. The test marker is current for HEAD (`sbt check` passed).
3. `scripts/run-bounded-pipeline.sh` exists and is committed. If not, stop with
   `BLOCKED-ON infra-engineer`.
4. Infrastructure for the environment was deployed through `/deploy`.
5. The run stays within approved EMR minimum and maximum capacity (spec lines
   2745-2746, 2055). Anything larger needs a recorded human approval first.

## Work order for deploy-engineer

- The only allowed command is `scripts/run-bounded-pipeline.sh` with the
  environment and the bounds above, in the way that script documents. No
  agent submits EMR steps, Spark jobs, or loads by any other means.
- Stop at the first failed stage. Do not skip ahead, and never let a later
  stage repair an earlier stage's output.

## Stage owners (for routing failures, not for execution)

| Order | Stage | Owner of the code or data | Checks recorded in the report |
|---|---|---|---|
| 1 | Dataset snapshot and sampling | `dataset-engineer` | Manifest, license, and sample count match the requested scope |
| 2 | Hadoop ingest and normalization | `hadoop-engineer` | Records in and out, rejects, and conflicts recorded; output is deterministic |
| 3 | Entity resolution | `entity-resolution-engineer` | Policy version and thresholds recorded; match decisions counted |
| 4 | Spark graph build and analytics | `spark-engineer` | Stage durations, failures, shuffle, and output invariants |
| 5 | Load into storage | `storage-engineer` | Load counts for S3, Neptune, DynamoDB, and S3 Vectors; bounded load |
| - | Script defects | `infra-engineer` | Exact failing step marker and exit code |

When a stage fails, `deploy-engineer` returns `BLOCKED-ON <stage owner>`
with evidence. The orchestrator routes the fix to that owner, and a fresh run
starts afterward.

## Must refuse

- Running without all four bounds, or above the cost cap.
- Scale-out beyond approved limits, EMR termination outside the script's
  documented ephemeral lifecycle, or cleanup. `scripts/deploy.sh apply`,
  `scripts/cleanup.sh apply`, and `scripts/cleanup.sh empty-buckets` are
  human-only in every form, and pseudo-terminal wrappers are refused.
- Recursive S3 deletes, table or index deletion, destructive data repair,
  `terraform apply`/`destroy`, and force pushes.
- Editing code or scripts during a run. Fixes go to the owner and start a new
  run.

## Evidence to record

`deploy-engineer`'s run report goes in `docs/agent-runs/<phase>/`, filed by
the orchestrator. Reports include: commit SHA, dataset snapshot, sample size, cost
cap and estimated cost, configuration, run IDs, output locations, script
command lines and exit codes, and the counters and metrics listed above (spec
lines 1921, 2690-2694). Failed runs are recorded, not discarded.
