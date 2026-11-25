# Phase 8 step 4 follow-up: test-engineer report, defect B and reruns

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. No production defect is open.

## Orchestrator verification (2026-10-31)

- `SparkVectorLoadQueryContractSpec.scala` sha256 `d6e72cf73642…` matches the report. It was `3413c383606b` before.
- The sbt lock directory is absent. Only the two pre-existing `java.exe` processes are running, so no leftover sbt.

## Results

The test "p8 rag pin: one vector key never refers to different text (real Spark rows, both stores)" now has these parts:
- **Parts 1 and 2 (unchanged):** the text object is write-once (`ConflictingContent`), and the text-object `IntegrityFailure` arises at `check-summary-text`.
- **Part 3 (run side, both variants):**
  - The load gives `Left(TooLarge)`, with actual 1 and limit 0.
  - There is exactly one rejection: stage Decode, key = the victim `summaryId`.
  - "Text only" gives `TextHashMismatch`. "Text and textHash" gives `KeyMismatch`.
  - The pointer is unchanged, nothing is put, and the original Spark text is still served.
- **Part 4 (index side, new):** a stored vector under a real Spark key carries another `textHash`. The load gives `IntegrityFailure` with "textHash" in the message, with zero puts and the pointer still empty.

## Tests and probe

- `crossModuleTests/testOnly SparkVectorLoadQueryContractSpec`: exit 0, 23 of 23 passed. This includes the 3 defect-A rag-pin tests, the D-05 test and the corrected defect-B test.
- **Probe P1:** the stored vector was seeded with the **same** `textHash`. The test failed (the load succeeded). The file was restored, and the sha256 matches.
- **Full `crossModuleTests/test`:**
  - Result: 468 passed, 0 failed, 42 suites, `[success] Total time: 862 s`.
  - The process wrapper hit its time limit, but the sbt JVM finished. The exit code was not captured directly; the `[success]` line stands in for it.
  - A second launch failed at once (`ServerAlreadyBootingException`), ran no tests, and is not a result.
