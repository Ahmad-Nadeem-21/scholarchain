# Phase 7 D-15 item 2: spark-engineer fixes m-1, n1, n3, n5 (docs, messages, test hygiene)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is still deferred.

**Scope:** within D-15. Only docs, comments, an error message (plus the import it needs) and test hygiene changed. No digest input, run ID derivation, constant or golden value changed. The recorded-literal run-ID and ssv tests passed unchanged.

## Changes

### m-1: identity table in `modules/spark/README.md` (lines 69-72)

Every cell was re-checked against the code: `logicalObj`, `OperationalJobKeys`, `ManifestJobKeys`, `operationalJson`, `SparkAnalytics:151-181`, `RunId.of` (`StableIds.scala:945-965`) and `summarySourceVersion`.

| Row | Cell | Correction |
|---|---|---|
| Run ID | Includes | Now lists the input count and each input's source dataset, rendered `<snapshot>#<kind>`, URI and content digest (`sha256`). It states explicitly: "the run ID DOES include input content digests and URIs". |
| Run ID | Excludes | Exclusions are now listed explicitly: the operational keys, plus the bridge sample size and seed for an exact measure. |
| summary source version | Excludes | Had the same defect as m-1 (it inherited the exclusion of content digests). The exclusions are now listed explicitly. |
| summary source version | Includes | Now names the value "rendered input snapshot" instead of "snapshot label". |
| configDigest | Excludes | Adds the unused bridge sample size and seed. |

### n1: unmapped-kind error message (`InputDigests.inputKind`)

- The message now shows `ConfigText.escape(kind)` (new import from core; the module graph is unchanged).
- `InputSnapshotRenderSpec:59` now expects `inputs: unmapped input kind "Works": `.

### n3: `summarySourceVersion` scaladoc

- It now says "rendered input snapshot `<label>#<kind>`, content digest" and gives the line format `<RunInput.snapshot>\t<RunInput.sha256>`.
- A search found no other instance of the old wording.

### n5: legacy check in `InputSnapshotRenderSpec`

- `legacy` is now built from the configured kind strings (`c.job.inputs.all`), not from `InputKind`.
- New asserts pin the pairing: size, and `configured.map(_._2) == inputs.map(_.uri)`.
- The recorded literals are unchanged.

## Commands

All commands ran on Temurin 17.0.20.1.

1. `sparkAnalytics/testOnly InputSnapshotRenderSpec` with both scalafmtCheck tasks: the tests passed, but scalafmtCheck failed on 1 file (InputDigests).
2. `scalafmtOnly` on that file: reformatted.
3. Rerun of step 1: EXIT=0. 4 run, 4 succeeded, 0 failed. Both scalafmtCheck tasks: `[success]`.

## Risk

The unmapped-kind message text changed (single quotes became escaped double quotes). No consumer of it exists in the repository.
