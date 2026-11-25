# Phase 7 fix round, step 3 (D-09 item 6): test-engineer, pinned rule text

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision.

- **STATUS:** BLOCKED-ON
- **BLOCKED-ON OWNER:** orchestrator. This is by design: the full `sbt check` is deferred to the orchestrator per D-10 item 3.

## What changed

All changes are in `tests/integration/.../SparkPipelineAdversarialSpec.scala`. No production file was touched.

- **The rule literal.** The `ScopeRule` literal (around lines 340-345) is now the new `RunScopeRule` text, matching byte for byte. It is written out independently in the test, not read from production code.
- **The retired phrase.**
  - A new constant, `RetiredScopePhrase = "never part of any key or ID"`.
  - The run3 manifest loop now asserts that this phrase is absent from all four manifests.
  - The D-05 test now asserts the same for all four manifests in both the run1 (bounded) and runFull (full) runs.
- **Other copies.** A search of `tests/**` for the old phrase found the `ScopeRule` literal in this file only.
- **Characters.** No new non-ASCII characters and no `\u` escapes were added. The existing NFC, NFD and Cyrillic fixture characters were left untouched.

## Commands

1. **Check for stray JVMs.** `tasklist` showed two idle `java.exe` processes, of 22 MB and 47 MB. There was no `project/target/active.json`, so no sbt server was active. `wmic` was refused by the guard and not retried.
2. **Targeted spec.** `sbt "crossModuleTests/testOnly scholarchain.tests.integration.SparkPipelineAdversarialSpec"` exited 0: 34 passed, 0 failed, in 237 s. The failures at :1120 and :1254 now pass.

## Open

The marker stays stale until the orchestrator's full `sbt check` passes.
