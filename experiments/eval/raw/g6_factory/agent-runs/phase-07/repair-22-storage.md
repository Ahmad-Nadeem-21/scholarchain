# Phase 7 D-15 item 2: storage-engineer fixes m-2 and n2

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

**Status:** BLOCKED-ON orchestrator, by design. The work stayed inside D-15 scope: docs, one message string, and one test. S2 was not started.

## Changes

- **m-2, `LoadManifest.scala` scaladoc.**
  - The doc now names `SparkStorageLoadContractSpec` (`tests/contracts/scholarchain/tests/contracts/`) as the cross-module pin. That spec feeds Spark's real `s3.json` and run files into the reader and `S3RunLoader`.
  - It also says the unit tests use the hand-written `Fixtures.s3ManifestJson`.
  - A grep found no other stale claim.
- **n2, `S3RunLoader.scala`.**
  - `s"inputs: ${ObjectStoreRules.show(p)}"` is now `s"inputs: $p"`. Core has already escaped `p`, and the `StorageError.ascii` backstop still applies.
  - The existing assertions (`S3RunLoaderSpec:528`, prefix and printable ASCII) needed no change.
- **New test, "D-15 n2: an escaped input-snapshot message is appended once, not escaped again".**
  - Input: `é#works`.
  - It asserts the message is printable ASCII, contains no double backslash, and contains the escaped é at most once.
  - **Not checked:** the agent did not confirm that this test fails against the old double-escaping code.

## Correction (human decision, 2026-10-21)

The human's foreground gate (`gate-s1-repair.md`) covers the exit code that was not captured. It does **not** cover the missing non-vacuity probe for the new n2 test: nothing shows that the test fails against the old double-escaping code. The human accepted the n2 test without a probe, because the change only affects a message.

## Command

Run with Temurin 17.0.20.1:

```
storage/testOnly scholarchain.storage.* storage/scalafmtCheck storage/Test/scalafmtCheck
```

- Results: 110 run, 110 succeeded, 0 failed. 6 suites completed. Both scalafmtCheck tasks reported `[success]`.
- The output was piped through `tail -40`, so the exit code was not captured. All three tasks printed `[success]`.
