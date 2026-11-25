# Phase 7 repair round, step 2e: infra-engineer (cleanup inventory)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: `decisions.md` D-06 e.

## Status

- STATUS: COMPLETE. OWNER: infra-engineer.
- FILES CREATED: `scripts/cleanup-inventory.md` (document only). FILES MODIFIED: none.
- No AWS calls, no Terraform, no shell file, and nothing that deletes.
- The document states that no approved deletion path exists yet: `scripts/cleanup.sh` is deferred to Phase 12-13.

## Entry C-1: `<checkpointDir>/run=*`

- **How the path is formed.** `<checkpointDir>/run=run_v1_<digest>` (`SparkAnalytics.scala:122,164,173`).
- **Scope.** One directory per run ID, and therefore per run scope, because `run.scope` is part of the run identity. The scope does not appear in the directory name; read it from `run/run-metrics.json` `runScope`.
- **Identity.** `checkpointDir` is an operational setting, not part of the run identity. The authoritative link from a run to its checkpoint directory is `run-metrics.json` `checkpoint.dir` (`RunReport.scala:98-104`).
- **What the job deletes itself.** On COMPLETE, the job deletes its own run-scoped directory (`SparkAnalytics.scala:199,221-229`; tested at `PipelineSpec.scala:569-583`).
- **What the job keeps.** On invariant failures (exit 3) and on failure (exit 1), the directory is kept for inspection.
- **When no directory is created.** Exit 2, ALREADY_COMPLETE, and REFUSED_PARTIAL_OUTPUT create no checkpoint directory.
- **Cleanup candidates.**
  - Directories of invariant-failing runs.
  - Directories of failed or killed runs (a retry uses a new attempt, so a new run ID and a new directory).
  - A COMPLETE run where the job crashed after writing `_RUN_SUCCESS` (`:653`) but before deleting the checkpoint (`:199`).
- **Safe-to-delete conditions.** All four must hold:
  - (a) no Spark application is using the directory;
  - (b) `_RUN_SUCCESS` is present, or the run failed or was abandoned and the human has recorded that inspection is finished;
  - (c) the directory is matched to its run through `run-metrics.json` `checkpoint.dir` (or the job settings file);
  - (d) only the `run=<id>` child is deleted, never the root.
- **Approval.** A written human decision naming the exact paths and `<env>` (escalation rule 2). Execution only through the future `scripts/cleanup.sh`, run by deploy-engineer.
- **Inventory steps.** Read-only before and after inventory examples are given for HDFS, S3 and local paths.
- **To confirm.** Whether any environment will use a persistent (S3) checkpoint root. This is decided in Phase 12-13.

## Other entries

- **Procedure.** Five steps, following rule 2.
- **Keep list.**
- **C-2.** Incomplete Spark run output directories. Keep by default.
- **C-3.** Partial Hadoop job directories. Keep by default.
- **C-4.** Local `target/spark-test-runs/**`.
- **C-5.** `modules/spark/artifacts/`. Its producer is to be confirmed.
- **Not yet inventoried (Phase 12-13).** EMR logs, pipeline staging, a persistent checkpoint root.

## Validation

- Every claim cites a file and line, and each citation was checked by the agent.
- A scan for hardcoded values found none (`s3://`, `arn:`, account-ID patterns, Regions, tokens). Placeholders only.

## Risks and items to confirm

- **Orphan checkpoint for a COMPLETE run.** If the job crashes between writing `_RUN_SUCCESS` and deleting the checkpoint, the directory is left behind. To confirm with spark-engineer: the exit code when the checkpoint deletion throws.
- **Name-only matching can be wrong.** Because `checkpointDir` is not part of the run identity, a directory name alone does not identify its run.
- **Persistent checkpoint root is unguarded.** Nothing in the code prevents an S3 checkpoint root, whose leftovers would cost money.
- **Other open items.**
  - The producer of `modules/spark/artifacts/`.
  - Whether any phase evidence points into `target/spark-test-runs/`.

## Manual action

The human reviews and accepts `scripts/cleanup-inventory.md`. This file authorizes no cleanup.
