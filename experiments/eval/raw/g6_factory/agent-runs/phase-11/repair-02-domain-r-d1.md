# Repair 02: domain-engineer, R-D1 (D-A1 and D-A2, DOI normalization)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for the dispatch gate. `sbt check` was not run.
- **Files changed:**
  - `modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala`: modified. Only `WorkId.normalizeDoi` changed, plus two private helpers.
  - `modules/core/src/test/scala/scholarchain/core/DoiNormalizationSpec.scala`: new, with 6 tests.

## The fix

- **D-A1:** `asciiLower` lower-cases only A-Z, replacing `toLowerCase(Locale.ROOT)`. U+212A, U+0130 and U+0131 are kept as they are.
- **D-A2:** `stripEdgeSpace` removes leading and trailing characters that are `<= U+0020`, `Character.isWhitespace` or `Character.isSpaceChar`. Interior characters are kept.
- **Order:** strip the edges, drop the resolver or `doi:` prefix, lower-case ASCII, then match `DoiPattern`.

## Results

Gate command: `sbt -batch core/test core/scalafmtCheck core/Test/scalafmtCheck entityResolution/test hadoop/test "crossModuleTests/testOnly ...DoiDuplicateAdversarialSpec ...DuplicateIdSpec"`, EXIT 0.

| Module or suites | Run | Passed | Failed | Notes |
|---|---|---|---|---|
| core | 472 | 472 | 0 | 23 suites |
| entityResolution | 153 | 153 | 0 | 1 canceled, the long-standing A7 |
| hadoop | 149 | 149 | 0 | |
| crossModuleTests: DoiDuplicateAdversarialSpec and DuplicateIdSpec | 22 | 22 | 0 | The T-A KNOWN DEFECT tests for D-A1 and D-A2 now pass. |

Format checks pass, and the files use LF line endings.

## Process notes

- **First gate run:** 1 failure, in CodePointGuardSpec. The post-write formatter hook had turned the `\u` escapes in the new test into literal invisible characters. The agent rebuilt the test with `Character.toChars`, and the file now has no non-ASCII characters. This repeats the Phase 9 factory backlog item about the formatter rewriting `\u` escapes.
- **Old code:** the new tests were not run against it. The agent argues they would fail there by construction.

## Stable-ID impact

- No ID changes for an ASCII-only DOI: ASCII-only lower-casing and the edge strip give the same results as before on ASCII input. A frozen known-answer vector was added, and the StableIdsSpec vectors still pass.
- An ID can change only for DOIs with U+212A or U+0130, or with Unicode-space padding at either end.
- **Question for the human:** should a work-ID policy or schema version bump? The agent judges it unnecessary and bumped nothing.
