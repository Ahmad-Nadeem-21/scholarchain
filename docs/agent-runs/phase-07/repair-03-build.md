# Phase 7 repair round, step 2c: build-engineer

Assembled by the orchestrator from the subagent's final report (model output, not a human decision). Authority: `decisions.md` D-06 c, D-08.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: test-engineer (expected: `crossModuleTests` compile errors from the step 2b settings change).

## Changes

### `.gitignore`

- Added `modules/spark/artifacts/` under the comment "# Generated Spark job artifacts (D-06 c)".
- Added `project/project/metals.sbt`.
- Already ignored before this step: `project/metals.sbt`, `project/project/`, `.metals/`, `.bloop/`.

### `project/BuildPolicy.scala`

The exemption is the exact-path set `metalsGeneratedFiles = Set("./project/metals.sbt", "./project/project/metals.sbt")`, filtered out of `buildDefinitionFiles`.

- No other pin check was relaxed. `build.sbt` is unchanged.
- `verifySourceCoverage` did not need an exemption.
- `markerSources` (the marker digest) still includes the Metals files. That is deliberate: when Metals regenerates them, the marker goes stale, which is the safe direction.

### `modules/spark/modules/`

- `find -type f` showed it held no files, only nested empty directories.
- Removed with `rm -d`, which removes empty directories only.

## Commands

| Command | Exit | Output |
|---|---|---|
| `sbt -batch scalafmtSbtCheck verifyBuildPins verifySourceCoverage` | 0 | `verifyBuildPins: 11 dependencies pinned from the ledger`; `verifySourceCoverage: all 172 Scala/Java sources are checked` |
| Narrowness probe: `project/zz-probe.sbt` containing `val probe = "9.9.9"`, then `sbt verifyBuildPins` | 1 | `./project/zz-probe.sbt:1: version-shaped literal '9.9.9'` (only problem reported) |
| `sbt -batch check` | 1 | See below |

- The probe file was removed afterwards.
- `sbt check`: the scalafmt, `verifyBuildPins` and `verifySourceCoverage` stages passed. It then stopped at `crossModuleTests / Test / compileIncremental` with "three errors found". The marker was not written.

## Notes

- No project-level unit test was added for `BuildPolicy`, because `project/` has no test source set. The live probe serves as the negative test.
