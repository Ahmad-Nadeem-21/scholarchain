# Phase 7 Step 1b: spark-engineer report (s3vectors manifest: runScope, snapshotId, overwritten metadata)

Assembled by the orchestrator from the subagent's final report (model output, not a human decision).

Orchestrator verification (2026-10-15): `verify-tests-ran.sh --check` reported FRESH (exit 0). `git status --short` shows changes only under `modules/core/**` (Step 1a) and `modules/spark/**`. The one new file is `modules/spark/src/test/scala/scholarchain/spark/RunScopeSpec.scala`.

## Report (verbatim in substance)

- STATUS: COMPLETE. OWNER: spark-engineer.
- **Config:** `EffectiveConfig.runScope` is read through `Settings.runScope`. A missing or invalid value makes `SparkAnalytics.configure` return Left; the job exits 2 and writes nothing.
- **s3vectors.json (`spark-load-manifest-v2`):** new top-level `runScope` and `snapshotId` (= `SparkJobSettings.snapshot`, the label in `provenance.snapshot`).
  - `overwrittenMetadataColumns` = [runId, snapshotId, sourceVersion, metricVersion, evidenceIds];
  - `keyBoundMetadataColumns` = [documentType, entityId, windowKey];
  - `metadataColumns` = key-bound ++ overwritten;
  - `metadataRule` states: always overwrite, never skip because the key exists, never recompute the key.
- **semantic/summaries (`spark-semantic-summary-v2`):** gains per-record `runId` and `snapshotId` columns. runScope is not a per-record column. `summaryFormatVersion` is unchanged (`spark-summary-format-v1`).
- **Run identity:** `core.run.scope` now enters `canonicalJson` and `configDigest`, and through them the run ID, output directory and checkpoint directory. Without this, a full run of the same inputs would have been reported ALREADY_COMPLETE under the bounded run's ID. The summary source version uses a new `summaryConfigDigest`, which excludes scope (D-02). Side effect: run IDs and config digests differ from Phase 6 builds for the same inputs.
- **Version bumps:** `spark-load-manifest-v1` → v2 (all four manifests), and `spark-semantic-summary-v1` → v2.
- **Tests:**
  - RunScopeSpec: 5 new tests.
  - SummaryKeySpec: 1 new test.
  - PipelineSpec: 2 new tests and extended assertions, including an end-to-end full-scope run showing a distinct runId and outputDir with identical summaryId, text and sourceVersion per document.
- **Commands:**
  - `sparkAnalytics/test`: 70/0 failed.
  - `sbt check` EXIT=0 in 864 s. Test blocks: 272/0, 145/0/1 canceled (pre-existing), 70/0, 135/0, 328/0.
  - Marker: FRESH.
- **Risks:**
  - The v2 bump covers the neptune, s3 and dynamodb manifests although their shapes are unchanged.
  - Pinned driver-safety files changed (RunReport.scala, SparkJobSettings.scala, Export.scala). Under D-03 item 2 / NIT-A, the reviewer must re-check the pins.
- **Suggested tests/** updates (none failing):**
  - `tests/integration/scholarchain/tests/integration/SparkPipelineAdversarialSpec.scala:955`: add "snapshotId" to the volatile set.
  - Same file `:1063-1066`: assert the new columns and manifest fields for run3.
  - `tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala:1018-1025`: NIT-A re-check of the `Vector(g, b, q).collect` pin and its comment.
- **Guard over-block:** a Bash heredoc containing the Scala text `w.key` was refused by `secret-read`. The Edit tool was used instead. Routed to factory-engineer.
- **Human decisions requested:**
  - confirm the manifest and summary schema v2 bumps;
  - confirm `snapshotId` = the job snapshot label.
