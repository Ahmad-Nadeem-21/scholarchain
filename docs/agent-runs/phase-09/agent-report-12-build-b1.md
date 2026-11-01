# Agent report 12: build-engineer, step B-1 (test JVM heap cap, bedrockruntime dependency)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE. One optional item is BLOCKED-ON factory-engineer: capping the sbt JVM itself.

## Changes
- `build.sbt` sha256 f2c5fe0178281ede150298a64849c425aa6e8b7239bf4d9fdb2c9fa89bb8ce3d (LF, 0 CR). `project/Versions.scala` untouched.
- `lazy val testJvmMaxHeap = "-Xmx4g"` is the single value to change. `forkedTestSettings` now sets `Test / javaOptions ++= testJvmMaxHeap +: jvmModuleOpens`. Test forking is added to storage, rag and services.
- `lazy val awsBedrockRuntime = "software.amazon.awssdk" % "bedrockruntime" % Versions.awsSdk` is added to storage only, in compile scope like the other SDK modules. rag and services see it only transitively.

## Fork and javaOptions per project

| Project | Before | After |
|---|---|---|
| core | no fork | unchanged (runs in the sbt JVM) |
| entityResolution | no fork | unchanged |
| hadoop | fork | fork, `-Xmx4g` |
| sparkAnalytics | fork | fork, `-Xmx4g` |
| crossModuleTests | fork | fork, `-Xmx4g` |
| storage | no fork | fork, `-Xmx4g` |
| rag | no fork | fork, `-Xmx4g` |
| services | no fork | fork, `-Xmx4g` |

- **Working directory under forking:** a forked test runs from the project directory, not the repo root. Storage, core and entityResolution path tests already try both locations; rag and services use no relative paths.
- **Concurrency:** `concurrentRestrictions` already limits `forked-test-group` to 1, so at most one forked test JVM runs at a time. Tests also run sequentially inside the fork (`testForkedParallel` false). Unchanged.

## Commands (foreground, under the lock, each exit 0)

| Command | Result |
|---|---|
| `show` of the javaOptions, fork, `concurrentRestrictions` and parallel settings | as in the table above |
| `show storage/update`, `storage/update` | SDK 2.55.8 modules resolved |
| `crossModuleTests/testOnly *AwsSdkConfinementContractSpec*` | 5/5 pass |
| `rag/test`, run twice | 504/504 |
| `scalafmtSbtCheck` | success |

- Not run, per the work order: the full crossModuleTests and `sbt check`.
- Guard refusals: `opaque-redirect-target` and `unknown-cwd-target`, both on a sampler launched inside the sbt command. Not retried as variants; the sampler ran as a separate scratchpad script instead.

## Measured during rag/test (working set, 1 s samples)
- Forked test JVM: peak 373 MB, against the 4 GB cap.
- sbt JVM: peak 1043 MB.
- rag/test takes about 25 s, so this does not exercise crossModuleTests, the likely 7 GB offender (Spark and Hadoop in test scope).

## Risks
- 4 GB of heap may be too small for crossModuleTests. That would show up as an OutOfMemoryError, not a machine kill. Direct memory and metaspace are outside `-Xmx`.
- services tests are now forked but were not run.

## Optional item: BLOCKED-ON factory-engineer
Capping the sbt JVM itself needs a root `.jvmopts` (`-Xmx2g`) or `.sbtopts` (`-J-Xmx2g`). Neither path is in the ownership map, so neither file was created.
