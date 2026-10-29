# Phase 7 S3 review repairs: storage-engineer, M1 and minors m1 to m5 (D-32)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status.** BLOCKED-ON orchestrator. The gate is deferred (D-26 item 1, D-29 item 1). Three design points need the human (see the end of this report).

## Orchestrator verification (2026-10-26)

**Scope.** A `find` for files newer than `decisions.md` (D-32, edited just before dispatch), with `target` and `artifacts` pruned, lists exactly the agent's 25 files. All are under `modules/storage/src/`:
- 9 main files, under `neptune/`: `GraphColumnContract`, `GraphDeletionPlan`, `GraphModel`, `GraphRunDecoder`, `GraphTarget`, `NeptuneRunLoader`, `read/GraphQuery`, `read/GraphReadPort`, `read/InMemoryGraphQueryExecutor`.
- 11 modified test files.
- 5 new test files: `RunPointerSpec`, `NeptuneRunPointerLoadSpec`, `read/RunPointerReadSpec`, `StoragePackageControlSpec`, `SourceCodePointGuardSpec`.

**Checksums.** sha256 prefixes match the agent's final values for the 9 main files and 3 key test files:

| File | sha256 prefix |
|---|---|
| `GraphColumnContract` | `bf220dfe6a01` |
| `GraphDeletionPlan` | `4a1faad19a88` |
| `GraphModel` | `1fab75521a04` |
| `GraphRunDecoder` | `84d7a0c6c5e2` |
| `GraphTarget` | `9f0a9ac96ccb` |
| `NeptuneRunLoader` | `c8bdd256305f` |
| `GraphQuery` | `1e41df3e7c2e` |
| `GraphReadPort` | `b851f5d81c92` |
| `InMemoryGraphQueryExecutor` | `a2d80d2dc143` |
| `NeptuneRunPointerLoadSpec` | `2071f689ea29` |
| `SourceCodePointGuardSpec` | `9f059ae38d4a` |
| `ReadOnlySeparationSpec` | `2b0b44a8cd43` |

**JVMs.** No `java.exe` is running.

## Gate (targeted)

**Command.** `storage/clean storage/test storage/scalafmtCheck storage/Test/scalafmtCheck crossModuleTests/Test/compile`, with Temurin 17.

**Result.** EXIT=0. 637 succeeded, 0 failed, 33 suites. The pin suites were not run; only their compile was checked.

**Probes.** Each probe was restored by sha256, and the classifier denied none.

| # | Mutation | File | Result |
|---|---|---|---|
| 1 | Pointer advanced before the batches | `NeptuneRunLoader` | 5 failed |
| 2 | `prov_runId` filter disabled | `InMemoryGraphQueryExecutor` | 3 failed |
| 3 | Present list ignored | `GraphReadPort` | 6 failed |

## M1 design as built

**Pointer.**
- `RunPointer(runId, windows)` is validated, holds at most 32 sorted windows, and is stored in its own `RunPointer` node. The scope claim is unchanged.
- The window set is the union of the metrics windows and the coauthor-edge windows.

**Compare-and-set.** `GraphTarget.advancePointer(scope, expected, next)` behaves as follows:

| Stored pointer | Result |
|---|---|
| equals `next` | `AlreadyCurrent`, no change |
| equals `expected` | `Advanced` |
| anything else | `StaleState` conflict, no change, never retried |

No delete or reset method was added.

**Loader.**
- `expected` is the pointer read with the inventory at the start of the load.
- The advance is the very last step, after every batch.
- Within each kind, the records a reader serves (Researcher nodes, COAUTHORED_WITH edges) are written last.
- An unchanged rerun makes no write and no pointer call.

**Read port.**
- On open it reads the scope, then the pointer through the constant template `current-run-v1`. A missing or malformed pointer refuses the open with zero data queries.
- The port is pinned to that pointer.
- A window outside the pointer's set is refused with `InvalidArgument`, before any query.
- The four data templates (now `-v2`) filter `prov_runId = $runId` on Researcher nodes and COAUTHORED_WITH edges, including every node and edge in neighbourhood paths.
- `MaxMetricWindows` applies to the pointer's set only.

**Derived vs pass-through records.**
- Derived (carry this run's `prov_runId`): Researcher, Work, and all relationship types.
- Pass-through (upstream provenance): AuthorMention, Venue, Institution, Topic.
- The filter applies only to Researcher and COAUTHORED_WITH.
- B-produced items that are otherwise unchanged are rewritten with B's `prov_runId`. The tests prove this.

**Present list.**
- Each window stores `m_<w>_presentOptionalJson`, a sorted JSON array drawn from bridgeMethod, bridgeScore, communityId, communitySize and coreness.
- An unlisted optional key is ignored. A listed but missing key, or a malformed list, is refused.

## Minors (D-31 item 3a)

- **m1.** `mentionIds` is now read strictly: distinct, valid IDs, the count equals `mentionCount`, and the set equals the mentions that resolve to the researcher.
- **m2.** The fake and `afterLoad` merge relationship properties. `EdgeHash` was added, so an unchanged edge is no longer rewritten. Stale edge properties stay in the D-28 item 4 backlog.
- **m3.** All requested confinement cases now have tests, plus percent-encoded variants, Unicode dot and slash look-alikes, control characters and padded paths, with message assertions.
- **m4.** Compile-fail tests now assert the error kind (access or type), use correct arities, and have in-package positive controls (`StoragePackageControlSpec`).
- **m5.** The U+202E literals are replaced by escapes. A new `SourceCodePointGuardSpec` scans all storage sources.
- **Deviation 6.** `MaxSourceDatasets = SourceType.values.length`, which is 6 in the current tree, for Researchers and Works.

## For the pin (test-engineer)

1. **Scope tests.** A successful open now makes 2 calls (scope, then pointer). Refusals still make 1.
2. **Windows outside the set.** The 1990-1991 lookups at ~1423, ~1462 and similar now return `InvalidArgument` ("not served") instead of empty results.
3. **Dropped-window test.** The expected removals per researcher gain `m_2022_2023_presentOptionalJson`.
4. **n1 read-back after B.** Expect pointer = (B, [W1]), W2 refused, and the A-only edge not served.
5. **Real-Spark check.** This is the first real-Spark run of the strict `mentionIds` check.

## Raised for the human

- **(a) Edge content-hash derivation.** It now comes from per-property hashes (`EdgeHash`), but the plan version string is still `neptune-deletion-plan-v2`. Confirm, or bump to v3.
- **(b) No snapshot isolation.** Writes merge in place, so during or after a failed load, the nodes B has already rewritten are hidden from readers of A. Readers see A or nothing, never a mix. A failure before the Researcher batches leaves A fully served. A stronger guarantee needs versioned nodes. D-32 item 1 says "readers keep serving that run". This meets it only partially.
- **(c) Refusal instead of empty.** A window outside the pointer's set is refused, not answered with an empty result. Confirm this.

## Other risks

- **Pinned ports.** A port is pinned to the run it opened on, so services need a reopen policy after a load (service-engineer or rag-engineer).
- **Template IDs.** The template IDs were bumped to `-v2`.
- **Real adapter (Phase 12).** It needs an atomic conditional write on the `RunPointer` node, and must report relationship property hashes.
