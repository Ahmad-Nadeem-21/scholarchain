---
description: Route a controlled, manifest-driven ScholarChain experiment to experiment-engineer.
argument-hint: <experiment-manifest-path> <environment dev|staging>
allowed-tools: Agent, Task, Read, Grep, Glob, Bash(git status --porcelain), Bash(git rev-parse HEAD)
---

# /experiment

Arguments: `$ARGUMENTS`

You are the orchestrator. Delegate to the responsible agent.

## Responsible agent

`experiment-engineer`. It owns `experiments/**`, `load-tests/**`, experiment
manifests, and raw result collectors. It must not change production
algorithms to improve reported results (spec line 344).

## Preconditions

1. The manifest is committed as YAML or JSON under `experiments/`. It
   records the hypothesis, dataset snapshot, configuration, resource limits
   (minimum and maximum capacity, concurrency), cost estimate, Region, and
   metrics to collect (spec lines 2041, 2044).
2. Clean tree, and HEAD recorded.
3. `scripts/run-experiment.sh` (authored by `infra-engineer`) exists and is committed. Infrastructure
   and bounded data are in place from `/deploy` and `/run-pipeline`.
4. Scale-out threshold: if the manifest's maximum capacity or concurrency is
   above the approved bounded defaults for this environment, or its cost
   estimate is above the phase budget, there must be a recorded human approval
   in `docs/agent-runs/<phase>/` first. Otherwise stop with
   `BLOCKED-ON human` (spec lines 2739, 2745).

## Work order for experiment-engineer

- The only allowed command is `scripts/run-experiment.sh
  <manifest-path>`. It runs approved manifests only (spec line 1924).
- Record commit SHA, dataset snapshot, configuration, resource limits, start
  and end time, Region, and run IDs (spec line 2044).
- Raw metrics are immutable once collected. Write them to a new run
  directory and never overwrite or edit them. Derived plots and tables must
  be reproducible from scripts (spec lines 2042-2043).

## Must refuse

- Editing anything under `modules/**` or other production code, or tuning the
  implementation during a run and reporting it as one experiment (spec line
  2046). Improvements go to the owning agent, followed by a new manifest and a
  new run.
- Discarding or hiding failed runs (spec lines 2045, 2069).
- Running a manifest that is not committed, running above the threshold
  without human approval, destructive failure injection in a shared live
  account (spec line 3134), cleanup, `terraform apply`/`destroy`, and force
  pushes.

## Evidence to record

Raw results under the run directory in `experiments/`. The agent's report is
filed under `docs/agent-runs/<phase>/` by the orchestrator. It includes: the
manifest path and hash, commit SHA, command line and exit code, start and end
time, raw data locations, scale-out and scale-in observations, cost, failures,
and limitations (spec lines 2063-2069).
