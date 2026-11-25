# Phase 7 D-13 item 1, step 3: storage-engineer, `S3RunLoader` uses `InputSnapshot.parse`

Assembled by the orchestrator from the subagent's final report (model output, not a human decision).

**Status:** BLOCKED-ON orchestrator by design. The full `sbt check` is deferred to the human's foreground gate (D-12 item 1). S2 not started.

## Orchestrator verification (2026-10-20)

- `sha256sum` of `S3RunLoader.scala` is `4f512dfead2a83669381db23837056d0a36a8e34f363d3b3520105bf52add862`. This equals the agent's before and after values, so the probe was reverted.
- `checkInputSnapshots` now calls `InputSnapshot.parse` (`:249`). `parseSet` is no longer used.

## Changes

Files changed: `S3RunLoader.scala`, `Fixtures.scala`, `S3RunLoaderSpec.scala`.

1. **Input snapshot validation.** Each distinct manifest input snapshot goes through `InputSnapshot.parse`.
   - A failure is `Invalid` with the prefix "inputs: " and escaped, printable-ASCII text.
   - The check runs before `verifyOrClaim`, so a refused run writes nothing (marker included).
2. **`inputSnapshots` record field.** It holds the manifest strings verbatim, distinct and sorted (e.g. `2024-06-01#works`). The shape is unchanged, so the record stays `s3-run-record-v2` (unreleased).
3. **New consistency check.** Every input label must equal the run-metrics snapshot label. The Spark contract it relies on:
   - `SparkAnalytics.scala:151` passes `job.snapshot` to `InputDigests.compute`;
   - `InputDigests.scala:163` renders it with `render(snapshot, kind)`;
   - `RunContext.scala:26` sets `snapshot = cfg.job.snapshot`;
   - `RunReport.scala:87` writes `"snapshot" -> ctx.snapshot` into the metrics.

   **Risk:** this is stricter than the core types require. The agent offers to drop it if the human prefers.
4. **Tests.**
   - `Fixtures.RealInputSnapshots` (all 8 kinds) is now the default.
   - **Two defective tests replaced:**
     - "D-12 Q2: input snapshots may be set labels…" became "D-13: a real-shape manifest (all 8 <label>#<kind> inputs) loads; strings kept verbatim".
     - "D-12 Q2: an invalid input snapshot label is refused…" became "D-13: input snapshots that are not Spark's <label>#<kind> are refused with zero writes". It covers 16 bad strings, including set-label, missing `#`, empty, unknown, wrong-case, double `#`, non-ASCII, control, RLO, NUL and emoji cases built from code points.
   - **Two tests added:**
     - "one bad input among valid ones refuses the whole run"
     - "input labels must equal the metrics snapshot label"
   - **One assertion updated:** the record test now expects the 8 rendered strings.

## Commands

All runs used Temurin 17.0.20.1 via `JAVA_HOME`.

- `storage/testOnly scholarchain.storage.*`: 109 passed, 0 failed.
- `storage/scalafmtCheck`: first run failed on `S3RunLoader.scala`. After `storage/scalafmt storage/Test/scalafmt`, the final run of `testOnly scholarchain.storage.*` plus both scalafmtCheck tasks gave 109 passed and `[success]`.

## Probe (D-12 item 2)

- **Mutation:** in `checkInputSnapshots`, `InputSnapshot.parse` was put back to `SnapshotLabel.parseSet`. The classifier did not deny it.
- **Run:** `storage/testOnly scholarchain.storage.S3RunLoaderSpec` FAILED. Every real-shape test failed with `snapshot-set member must match … got "2024-06-01#works"`. At least 13 tests failed, for example:
  - complete bounded run
  - byte-identical files
  - record hashes
  - idempotent reload
  - other-scope target
  - D-05 key audit
  - separate targets
  - transient fault
- **Caveat:** the output was piped through `head -20`, so the totals line and the full list of failing tests were not captured.
- **Restore:** the file was reverted. Its checksum is identical to the pre-probe value (orchestrator re-verified).
