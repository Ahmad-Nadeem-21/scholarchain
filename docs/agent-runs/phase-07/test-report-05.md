# Phase 7 D-15 item 2: test-engineer fixes n4 and Q-d (test hygiene)

Assembled by the orchestrator from the subagent's final report (model output, not a human decision). The status is BLOCKED-ON orchestrator, by design.

**Scope:** only two files under `tests/**` were written. No production defect was found, and build-engineer has nothing to do.

## n4: `AwsSdkConfinementContractSpec.scala`

**Expected modules.** The list combines three sources, with `storage` excluded:
- every `project in file("modules/<m>")` declared in `build.sbt`;
- every directory directly under `modules/`;
- a floor of seven CLAUDE.md modules. A test checks that all seven are declared in `build.sbt`.

**How missing `src` is now handled.**
- `srcStatus` returns `None` when `src` is missing and `Some(n)` when it exists.
- The new test "every expected module has a src directory (missing fails; empty is reported)" fails on a missing `src`.
- Only `src` directories that exist are recorded as scanned. Recording missing ones was the n4 defect.

**New permanent detector test.** It builds a temporary tree with four cases: has-src, empty-src, no-src and absent.

**Fix to the agent's own test code.** The `target` exclusion is now measured from the scan root, not the repo root. The real scan still counts 188 files.

**Precondition, verified.** `modules/rag/src` and `modules/services/src` both exist and hold 0 sources, so they pass and are reported.

**Probe.**
- `"zz-probe-missing"` was appended to `ExpectedModules`. Result: EXIT=1, 3 succeeded and 2 failed.
- The two failures were "every expected module has a src directory" (`module source roots missing: modules/zz-probe-missing/src`, `:150`) and "the scan is not vacuous" (`:155`).
- After the revert, the file's sha256 equals its pre-probe value, `2d34f616…2a90`, and `grep zz-probe` returns 0.

## Q-d: `SparkStorageLoadContractSpec.scala`

- The spec now mixes in `BeforeAndAfterAll`.
- It takes a snapshot of the Hadoop configuration before and after `TestS3aLocalFs.install`.
- `restoreS3a()` sets each changed key back to its previous value, or unsets it if it had none. It runs both in a final test and in `afterAll`.
- Restored keys: `fs.s3a.impl`, `fs.s3a.impl.disable.cache`, `mapreduce.outputcommitter.factory.scheme.s3a`, `scholarchain.test.s3a.local-root`.
- No `s3a` entry is ever cached, because `disable.cache` is true. `FileSystem.closeAll` was deliberately not called, since it would close filesystems that other suites share.
- No other `tests/**` suite uses `s3a`.

## Commands

All runs used Temurin 17.0.20.1.

| Run | Result |
|---|---|
| gate1 | EXIT=1. 14 succeeded, 1 failed. The failure was a defect in the agent's own detector test, caused by the `target` exclusion; fixed. |
| gate2 | EXIT=1. Tests 15/0, but scalafmtCheck failed. |
| `scalafmtOnly` | Failed. Git Bash rewrote the path and nothing was formatted. |
| `crossModuleTests/Test/scalafmt` | Reformatted only the agent's file. |
| Final gate: `crossModuleTests/testOnly AwsSdkConfinementContractSpec SparkStorageLoadContractSpec TestRegistrationSpec` + `crossModuleTests/Test/scalafmtCheck` | **EXIT=0.** 15 succeeded, 0 failed: AwsSdkConfinement 5/5, SparkStorageLoad 8/8, TestRegistration 2/2. scalafmt `[success]`. |

A Bash heredoc that mentioned CLAUDE.md was refused by the guard (`constitutional-file-write`). This is a documented over-block. The agent used the Edit tool instead.

## Final sha256

- `AwsSdkConfinementContractSpec.scala`: `2d34f616823f1d78aa41d18da83c42df9f891b223c10b2769926cdaf83082a90`
- `SparkStorageLoadContractSpec.scala`: `d01602789dfbea905a8a64d6312d41f701553b5b15b1a93212fd69b0b6e9f12d`
