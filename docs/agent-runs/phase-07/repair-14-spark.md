# Phase 7 D-13 item 1, step 2: spark-engineer, `InputDigests` uses `InputSnapshot.render`

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

- **First attempt:** stalled with no output ("no progress for 600s"). The orchestrator verified that it left no edits.
- **This report:** comes from the single retry.
- **Status:** BLOCKED-ON orchestrator, by design. The full gate is deferred (D-12 item 1).

## Change

All edits are in `modules/spark/src/main/scala/scholarchain/spark/pipeline/InputDigests.scala`:
- `Listed` is now `(InputKind, String, Vector[String])`.
- New `inputKind(kind)`. It uses `InputKind.parse`, so an unmapped kind is rejected exactly.
- `list` rejects unmapped kinds before listing any file. The result is a Left, which becomes exit 2.
- `compute` builds `RunInput(SourceType.Scholarchain, InputSnapshot.render(snapshot, kind), root, digest)` (now line 163).

Test files:
- New: `modules/spark/src/test/scala/scholarchain/spark/pipeline/InputSnapshotRenderSpec.scala`, with 4 tests.
- The temporary probe `TmpSnapshotProbeSpec.scala` was deleted. The orchestrator confirmed it is absent.

## Evidence

The "before" values were captured by a temporary probe running on the code before the change.

| Value | Before | After | Equal |
|---|---|---|---|
| The 8 `RunInput.snapshot` strings | `fixture-snap#works`, `…#teams`, `…#pairs`, `…#oversize-teams`, `…#venues`, `…#institutions`, `…#topics`, `…#er-decisions` | identical | yes |
| The 8 input digests | f2262ccc…, 637490d6…, 049da830…, d3377283…, e33feef0…, 914e8abb…, 80e0f2f0…, cb53dd0a… | identical | yes |
| Run ID, bounded (fixed URIs, config digest `sha256:6d95c2ec…`) | `run:v1:716110a9e23fe39962dbf7703bb1ea45` | identical, asserted in the spec | yes |
| Run ID, full (config digest `sha256:d0b4a414…`) | `run:v1:a3f02007ad1154cbcaa6b1323f2c424a` | identical, asserted | yes |
| `summarySourceVersion` (summary config digest `sha256:8b5f19b2…`) | `ssv:v1:5ac7c90079d7ce7e6f153fecc7bb6886` | identical, asserted, both scopes | yes |
| Same-JVM real manifest: new `inputs` vs old interpolation | — | `legacy == inputs`; RunId and ssv equal | yes |

Other checks:
- **tests/\*\* golden values.** `SummaryConfigGoldenContractSpec` is built from config only. No Spark run-ID or `ssv:` literals exist in `tests/**`.
- **Driver safety.** The `InputDigests` pin chain in `SparkDriverSafetySpec:818-822` is unchanged.

## Commands

All commands ran on Temurin 17.0.20.1.

- **Probe before the change:** 1/1 passed, and it printed the "before" values.
- **After the change:** 4 passed, 1 failed. The failure was in the agent's first draft of the run-ID literal test. That draft used the full config digest, which changes with the temp directory. The test was fixed.
- **Final run:** `sparkAnalytics/scalafmtCheck`, `Test/scalafmtCheck` and `testOnly` over PipelineSpec, ContractSpec, InputSnapshotRenderSpec, LimitsSpec, RunScopeSpec, SnapshotLabelSettingsSpec and SummaryKeySpec. Exit 0, 65/65 passed, 306 s.

## Finding raised by the agent (predates this order; not changed)

**What happens.** `EffectiveConfig.canonicalJson` includes `job.inputs`, the configured input paths. So the following all change when the input location changes:
- `configDigest`
- `summaryConfigDigest`, and with it `summarySourceVersion`
- the real run ID

**Evidence.** Two probes on unchanged code, run in different temp directories, gave summaryConfigDigest `8b5f19b2…` and `7406f959…`.

**The contradiction.** The scaladoc at `InputDigests.scala:169` says `summarySourceVersion` does not change with "input locations".

**Impact (orchestrator note):**
- Under D-02, `sourceVersion` is metadata, not part of `summaryId`. Vector keys are therefore unaffected.
- Moving inputs to a new location gives a new run ID and new `sourceVersion` metadata. Under D-01/D-02 that metadata is always overwritten.
- The doc claim is wrong. Whether run identity should include input location is a design question for the human.
