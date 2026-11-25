# Phase 7 S3, D-35: storage-engineer report

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. The gate is deferred (D-26 item 1, D-29 item 1).

## Orchestrator verification (2026-10-27)

**Scope.** A `find` for files newer than `decisions.md` (D-35, edited just before dispatch) lists exactly the agent's 10 files, all under `modules/storage/`:
- `README.md` (new)
- main:
  - `PointerBounds.scala` (new)
  - `neptune/GraphModel.scala`
  - `neptune/NeptuneRunLoader.scala`
  - `neptune/read/GraphQuery.scala`
  - `neptune/read/GraphReadPort.scala`
  - `dynamodb/GraphLastAttempt.scala`
- test: `NeptuneRunPointerLoadSpec`, `NeptuneLoadLedgerSpec`, `read/GraphQuerySpec`

**Checksums.** The sha256 prefixes of `README.md` and the 6 main files match the agent's final values:

| File | sha256 prefix |
|---|---|
| `README.md` | `89e178977e4d` |
| `PointerBounds.scala` | `099d9259f93c` |
| `GraphModel.scala` | `1107b9d28665` |
| `NeptuneRunLoader.scala` | `1d48fe86b0a3` |
| `GraphQuery.scala` | `75a3554b9f44` |
| `GraphReadPort.scala` | `0b8e51c68892` |
| `GraphLastAttempt.scala` | `5d65d3b125f9` |

**Processes.** No `java.exe` is running.

## Gate (targeted)

The final run was `storage/clean storage/test storage/scalafmtCheck storage/Test/scalafmtCheck crossModuleTests/Test/compile`.
- EXIT=0. 688 succeeded, 0 failed, 35 suites.
- No warnings.

**Probes.** Both were made in `NeptuneRunLoader.scala` and restored with Edit. The sha256 was identical before and after each restore. The classifier denied neither.

| Probe | Mutation | Result |
|---|---|---|
| M1 | inventory read before pointer | 3 failed |
| m1 | re-assert instead of bump | 2 failed |

The probe hash was taken before scalafmt reformatted the file. The final hash above is after formatting.

## Changes

**M1: new read order.** The loader now reads `recordedScope`, then `currentPointer`, then `inventory`. Tests use a Spy hook named `afterPointerRead`:
- "a load reads the pointer before the inventory" checks the read order.
- "another load of the run completes between the two reads" expects StaleState, no upserts, the pointer staying on the other load's value, and its data still served.
- "a load of another run completes between the two reads: the rerun cannot re-point" is the review-report-11 scenario. Under the old order this test got `AlreadyCurrent`.

**m1.** `nextPointer(previous, runId, windows, wrote)` behaves as follows:
- Any load that writes stores generation + 1 and a fresh token.
- An unchanged rerun keeps the zero-call path.

Tests:
- "m1: a rerun that has to write stores a new generation and a fresh token"
- "m1: a slower load of an older pointer cannot advance over a rerun that rewrote records"

**n1.** Docs for `ResearcherLookup` and `ResearcherView`:
- with window = None, the lookup returns the windows the current run wrote for that researcher;
- empty `metrics` for a served window means P = 0.

**n2.** `current-run-v2`, with the test "n2: the run read is current-run-v2 (four fields), the old v1 id is gone".

**n3.**
- `PointerSnapshot.read` now uses the shared `PointerBounds` (generation bound; window keys valid, sorted, unique, at most 32). `RunPointer.problems` uses the same helper. Test: "n3: a pointer snapshot is read strictly...".
- `clock()` is now called inside `safely`. Test: "n3: a throwing clock is a ledger fault and never replaces the load result".

**Doc rule (D-35 item 2).** "ONE LOAD PER (environment, runScope) AT A TIME ... overlapping loads are out of scope until the Phase 12 per-scope load lease." It appears in the `NeptuneRunLoader` scaladoc and in the new `modules/storage/README.md`.

**Q-b (D-35 item 3).** One sentence in the loader scaladoc, the `GraphLastAttempt` doc and the README: under concurrent loads, order by `at`.

## Backlog note (D-35 item 4, not a finding)

In the review-report-11 scenario, a rerun of A loses with StaleState while B completes. Before losing, it has already re-stamped A's records over B's, so B's data stays hidden until B is loaded again. This is the multi-loader class. It is covered by the operating rule and by the Phase 12 lease.

## For the pin (test-engineer)

- **The rename.** There is no literal `current-run-v1` in `tests/**`.
- **m1 behaviour change.** A rerun that writes now returns `Advanced` with generation + 1 and a new token. It used to return `AlreadyCurrent`. An unchanged rerun is unchanged.
- **Read order.** It is now pointer, then inventory. The total number of reads is the same.
- **Still to do.** m2 (the `NoLedgerForTests` fence) and n4 (a fixture-based F1 probe).
