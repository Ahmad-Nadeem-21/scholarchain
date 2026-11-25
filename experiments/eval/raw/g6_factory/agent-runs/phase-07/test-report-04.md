# Phase 7 m3 cross-module contract test and SDK-confinement scan: test-engineer (fresh run)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is deferred (D-12 item 1). No production defect was found.

## Files

All three files are untracked, under `tests/**`. They were created by the interrupted run and finished in this one.

| File | State found | Action |
|---|---|---|
| `tests/contracts/.../SparkStorageLoadContractSpec.scala` (377 lines) | Mostly correct, one test bug | Fixed the bug: the "removed field" case was removing `loadRule` from a copy, so the field was never removed. |
| `tests/contracts/.../AwsSdkConfinementContractSpec.scala` (114 lines) | Did not compile | Fixed the unclosed-comment error caused by `/**` in prose. Widened the scan to every directory under `tests/` except `target`. Added a check that the scan covers this spec file itself. |
| `tests/integration/.../support/TestS3aLocalFs.scala` (132 lines) | Complete and needed | Kept as is. |

**Why `TestS3aLocalFs` is needed.** `hadoop-aws` is not on the classpath. Storage's `S3Location.parse` (`KeyLayout.scala:21`) accepts only `s3`, `s3a` and `s3n`. A local output root would therefore force hand-edited manifest JSON, which D-13 forbids. The test filesystem maps `s3a://bucket/key` to a local directory, with no network and no SDK client.

**Production code untouched.** The sha256 of `git diff -- modules` was `fd1e56ac…f6ac` both before and after the run, and the diffstat is byte-identical.

## Final targeted run

All sbt runs used Temurin 17.0.20.1, `JAVA_HOME` set literally.

Commands: `crossModuleTests/Test/compile`, then `testOnly SparkStorageLoadContractSpec AwsSdkConfinementContractSpec TestRegistrationSpec`, then `crossModuleTests/Test/scalafmtCheck`. Exit code 0.

Totals: `Total number of tests run: 12 / Suites: completed 3, aborted 0 / Tests: succeeded 12, failed 0, canceled 0, ignored 0, pending 0`.

**Earlier failures, all fixed in `tests/**`:**
- a compile error (the unclosed comment);
- 11 passed / 1 failed, the copy-removal bug, at `:279`;
- a scalafmt check failure.

## What the specs assert

**`SparkStorageLoadContractSpec` (7 tests).**
- One real Spark run writes to `s3a://sc-m3-spark-out/spark/out` and completes. The fixture is extended with one institution and one topic so that all 8 kinds are present.
- The output has all 4 files.
- There are 8 `<label>#<kind>` inputs, none of them containing `+`.
- The reader accepts the real `s3.json`, and refuses it when a field is added or removed.
- Storage's constants match Spark's: version, marker, `Complete`, and `RunScopeSentence` (which must be a substring of `RunScopeRule`).
- The load creates 3 objects with 4 writes.
- The load record carries:
  - `inputSnapshots` equal to the manifest's inputs verbatim (8 strings), each passing `InputSnapshot.parse`;
  - `runId` equal to Spark's;
  - `loadManifestHash` equal to the sha256 of the real `s3.json`;
  - artifact hashes and sizes matching the source files.
- A reload writes 0 objects.
- A full-scope loader gets `ScopeMismatch` with `writeCount == 0`.

**`AwsSdkConfinementContractSpec` (3 tests).**
- 188 sources scanned. Counts per root: core 27, entity-resolution 34, hadoop 50, rag 0, services 0, spark 32, tests/adversarial 21, tests/contracts 9, tests/integration 15.
- **0 SDK references outside `modules/storage`.**
- A deliberately planted import is detected. The search string is built at run time, so the spec does not flag itself.

**`TestRegistrationSpec`.** 7/7 and 3/3 registered. Tree total: 362 declared, 364 registered.

## Probe (test-local only)

- **Mutation.** Line 209 changed one input of the real `run-manifest.json` from `<snap>#works` to `<snap>+probe#works`.
- **Result.** Exit 1, 5 passed, 2 failed. The failures were "S3RunLoader loads the real run…" and "a second load … idempotent". Both reported `IntegrityFailure(… derives run ID run:v1:f07f7a10…, not run:v1:3c2ab1c2…)` at `:299` and `:346`.
- **Revert.** sha256 values before and after are equal for all three files, and the `git diff -- modules` hash is unchanged.
- **Orchestrator note.** The probe proves the m3 test fails on a tampered manifest. Storage's run-ID derivation check fires before `InputSnapshot.parse` is reached, so this probe does not isolate the `#kind` check itself. That check was isolated by storage's own probe (`repair-15-storage.md`).

## Risks

- `modules/rag/src` and `modules/services/src` hold no sources yet, so the confinement scan has nothing to check there today.
- Real S3A and EMR committer behaviour is not exercised by `TestS3aLocalFs`.
- The netty duplication was not triggered, because no SDK client is created.
