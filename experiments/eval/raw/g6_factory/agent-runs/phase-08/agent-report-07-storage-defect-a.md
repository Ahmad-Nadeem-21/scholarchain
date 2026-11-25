# Phase 8 defect A: storage-engineer report, distance float noise

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design.

## Orchestrator verification (2026-10-31)

All 3 files match the reported sha256 values, and the sbt lock directory is absent.

| File | sha256 (prefix) |
|---|---|
| `modules/storage/src/main/scala/scholarchain/storage/vectors/VectorQueryPort.scala` | `72ce0c96c950` |
| `modules/storage/src/test/scala/scholarchain/storage/vectors/VectorQuerySpec.scala` | `4fbb08b93dc8` |
| `modules/storage/README.md` | `33ff0bd3ef0e` |

## Results

- **`VectorDistance`** has `NoiseTolerance = 1e-9` and `normalize`. The port applies it to the distance from **any** executor:
  - a finite distance in (-1e-9, 0) becomes 0.0;
  - NaN, infinity, or a value at or below -1e-9 is a malformed hit (dropped and counted, as before).

  The contract (finite, >= 0) is stated in the scaladoc and in the README.
- **The fake.** Cosine distance is clamped to [0, 2], and values below the tolerance snap to 0.0.
  - **Deviation:** the snap also covers positive noise (1.11e-16 on an exact match). It applies to the fake only, and the README states only the clamp.
- **The agent did not read `decisions.md`.** It took the defect from the work order, and its grep for "defect A" in `test-report-01` matched nothing. The fix matches the orchestrator routing anyway.

## Tests and probe

- `storage/testOnly VectorQuerySpec`: 31 passed.
- `storage/test`: 967 passed, 0 failed, 49 suites.
- **Probe:** with the normalization removed, the "float noise becomes 0.0" test fails. The file was restored and the sha256 matches.
- A first probe attempt with `cp $F` was refused by the guard (`opaque-write-argument`) before it ran.
