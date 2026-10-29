# Phase 7 D-14 item 2: spark-engineer, digest documentation corrected (doc-only)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design (D-12 item 1).

## What changed

Only comments and README text changed. No code, test, constant, digest input or golden value was touched.

| File | Location | Correction |
|---|---|---|
| `modules/spark/src/main/scala/scholarchain/spark/pipeline/InputDigests.scala` | `summarySourceVersion` scaladoc (~166-176) | Removes the claim that the value does not change with input locations. It now states that it changes when the configured input paths (`job.inputs`, inside `summaryConfigDigest`) change, that `summaryId` is unaffected (D-02), and points to D-14 item 2. |
| `modules/spark/src/main/scala/scholarchain/spark/config/SparkJobSettings.scala` | `canonicalJson`, `summaryConfigJson` and `logicalObj` docs | State that `job.inputs` and `job.snapshot` are included. |
| `modules/spark/README.md` | New paragraph after "Config digest and run ID" | "Input paths ARE part of run identity…", followed by an include/exclude table. |
| `modules/spark/README.md` | "Run scope" paragraph | Now reads "…of the same inputs at the same configured paths". |

## Include/exclude table (from the code)

| Identity | Includes | Excludes |
|---|---|---|
| `configDigest` | All job settings except the operational and manifest keys (`settingsVersion`, `snapshot`, **`inputs`**, `metricVersion`, iteration caps, `representativeWorkLimit`, `pathQueries`, `pathSample*`, `summaryTopK`); core `graph.windows`, `graph.policy_version`, `identity.policy_version`, `bridge.algorithm`, `query.max_path_depth`; `core.run.scope` | `outputRoot`, `checkpointDir`, `shufflePartitions`, `checkpointInterval`, `maxPathQueries`, `maxInputFiles`, `graph.max_windows`, `codeVersion`, `attempt`, unused bridge sampling, input content digests |
| `summaryConfigDigest` | Same as `configDigest` | Same as `configDigest`, plus `run.scope` |
| `summarySourceVersion` | `summaryConfigDigest`, plus each RunInput's `<snapshot>#<kind>` and content digest (relative names and file hashes) | `codeVersion`, `attempt`, `run.scope`, operational keys. The URI is not hashed directly, but the paths are already inside `summaryConfigDigest`. |
| Run ID (`RunId.of`, `StableIds.scala:945`) | `manifestVersion`, `stage`, `codeVersion`, `configDigest`, `policyVersion`, `attempt`, and per input: source dataset, snapshot, **URI**, content digest | Operational keys |

`summaryId` includes none of these, so D-02 holds.

## Commands

All commands ran with Temurin 17.0.20.1, `JAVA_HOME` set literally.

1. First `sparkAnalytics/compile sparkAnalytics/scalafmtCheck`: compile OK, but scalafmtCheck reported 2 files needing formatting (the new doc lines).
2. `scalafmtOnly` with repo-relative paths failed, because paths resolve under the module directory. Nothing changed.
3. `scalafmtOnly` with module-relative paths: "Reformatted 2 Scala sources".
4. Final `sparkAnalytics/compile sparkAnalytics/scalafmtCheck`: EXIT=0.
5. No tests were run, because nothing that tests exercise changed.

## Risk

`git diff` against HEAD cannot separate these doc hunks from the earlier uncommitted Phase 7 changes in the same files. The reviewer should compare against the `repair-14` state.
