# Phase 7 S4a: test-engineer real-Spark S3 Vectors pin (D-38 item 2)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run. The pin found no storage or Spark defect.

## Orchestrator verification (2026-10-28)

- **Scope.** `find .` for files newer than `agent-report-18-storage-s4a.md`, with the usual paths pruned. It lists only `tests/contracts/.../SparkStorageLoadContractSpec.scala` and the orchestrator's own `decisions.md`.
- **Checksum.** `SparkStorageLoadContractSpec.scala` has sha256 `d0573bba2733c58dd907a2c56ac2ec8d37cfbe65ed59707f660d08909533372d`, which matches the agent's final value. It was `2ee3df31…` before.
- **JVMs.** `tasklist` shows no `java.exe`.

## Results (summary)

**Fixture output.** One real Spark run, bounded scope, two windows, 15 summary rows:

| Document type | Rows |
|---|---|
| researcher-profile | 7 |
| paper | 4 |
| community | 3 |
| topic | 1 |
| collaboration-path | 0 |

The fixture has no FOUND benchmark path, so it produces no collaboration-path row. The pin does not fake one.

The manifest `rowCount`, the Parquet count and the accepted count are all 15.

**7 new tests** ("S4a pin ..."):
1. The real `s3vectors.json` is accepted: v3, COMPLETE, `_RUN_SUCCESS`, scope matches the layout, and the constants equal Spark's.
2. Every real row decodes with 0 rejects.
3. `summaryId` is used verbatim, and the index type is correct per document type.
4. Parquet edge cases decode correctly:
   - `windowKey` is null for paper and topic, and set for profile and community;
   - `evidenceIds` is an array;
   - the provenance struct is intact;
   - runId and snapshotId equal the manifest's.
5. Metadata for every real row stays within the limits: at most 2 KB filterable, 40 KB total and 50 keys. It holds no text, and it round-trips.
6. D-05: a full-scope layout is refused with `ScopeMismatch` and reads zero rows. A run without `_RUN_SUCCESS` is refused (`NotLoadable`) and reads zero rows.
7. Negative controls on real rows: KeyMismatch, TextHashMismatch, IntegrityFailure (a dropped row), Invalid (a duplicate) and RunMismatch.

**Commands.** Temurin 17.0.20.1, plain `sbt -batch`.
- The final run was `crossModuleTests/Test/scalafmtCheck crossModuleTests/test`.
- It printed `Tests: succeeded 408, failed 0, canceled 0`, "All tests passed" and `[success] Total time: 1574 s`.
- **The process exit code was not captured.** A wrapper timeout killed the shell that would have echoed it, but sbt itself completed. The evidence is sbt's own `[success]` line. The human's foreground gate covers this.
- crossModuleTests now has 408 tests, up from 400. The agent can account for only 7 of the 8 new ones.

**Probes.** Only the test file was mutated, never production code. It was restored from a scratch copy and its sha256 is identical (`d0573bba…`).

| Probe | Mutation | Result |
|---|---|---|
| P1 | The decode test run with a full-scope layout | Failed with `ScopeMismatch` |
| P2 | The verbatim-ID set compared with one ID dropped | Failed |
| P3 | The filterable limit tightened to 100 bytes | Failed (362 > 100) |

## Gaps

- **collaboration-path has no real-Spark coverage.** It needs a fixture with a FOUND benchmark path. The orchestrator plans to fold that into the post-S4c test-engineer dispatch, through the fixture under `tests/integration/.../support/` (test-engineer's).
- **Runtime.** The spec now takes about 7 to 9 minutes on its own, and crossModuleTests about 26 minutes.
