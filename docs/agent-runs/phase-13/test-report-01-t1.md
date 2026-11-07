# Test report 01: test-engineer, 13-T1

Archived by the orchestrator from the agent's final report (2026-11-06). Condensed. Only `tests/**` changed (2 new files). No AWS call; the full `sbt check` was not run.

**STATUS:** COMPLETE. No production defect was found.

## New suites
- `tests/adversarial/.../LoaderMainsAdversarialSpec.scala`: 128 tests over fakes. They cover:
  - 21 hostile `--output-root` forms per loader, each giving exit 3 with no echo and no adapter built;
  - config refusals naming keys only;
  - manifest refusals (outputRoot mismatch, scope mismatch, missing marker, FAILED status, truncated JSON, the 4 MiB cap), all exit 5 with no writes;
  - forged-line injection;
  - exits 4, 6, 8 and 9;
  - the run, graph, vector chain over the smoke fixture (run reruns with 0 writes; graph and vector exit 8).
- `tests/contracts/.../Phase13LoaderPinsContractSpec.scala`: 14 tests. They pin:
  - the DLQ key;
  - the label `integration-contract-v3` and the Nova 2 Lite IDs;
  - no Haiku default in `src/main`;
  - the exit table;
  - exactly three storage mains, all in `cli`;
  - no environment reads or cross-module imports in `cli`;
  - no ARN, endpoint or bucket value in log lines.

## Results
- `crossModuleTests/testOnly scholarchain.tests.contracts.*` before the additions: 214/0. After: **226 passed, 0 failed**.
- `LoaderMainsAdversarialSpec`: **128 passed, 0 failed**.
- `TestRegistrationSpec` passes; scalafmt passes for main and test.
- The first two runs failed on the agent's own test defects: CRLF, write counts, the s3a alias, over-strict assertions. They were fixed in the tests only and explained in the report.
- No existing pin tripped, so none was updated (D-10).

## Observations
- A NotFound refusal echoes the S3 location, ASCII-escaped and capped at 400 characters.
- Parquet-backed graph and vector reruns cannot be tested until a reader exists.
- A stray idle Python process was left in the background; it touches no files.
