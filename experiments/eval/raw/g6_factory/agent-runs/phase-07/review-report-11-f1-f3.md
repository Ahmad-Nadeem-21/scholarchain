# Phase 7 S3: code-reviewer scoped re-review of F1 and F3 (D-34)

Assembled by the orchestrator from the subagent's final report. This is model output (Opus, read-only), not a human decision.

**Verdict: REQUEST_CHANGES.** Critical 0, major 1, minor 2, nit 4.

## Confirmed

### F1: per-window run ID

- **Written on every load.** Every window a run produces gets `m_<w>_runId` (`GraphRunDecoder.scala:851-853`). It is a loader property (`GraphColumnContract.scala:156-162, 456`).
- **Served only when it matches.** A window is served only if it is in the pointer's set (`GraphReadPort.scala:445-448`; otherwise `WindowNotServed`, `GraphQuery.scala:271-276`) AND its run ID matches (`GraphReadPort.scala:458-493`).
  - Absent, or another run's ID: the window counts as not present, and its keys are never read.
  - Malformed: `Invalid`.
- **The `prov_runId` filter remains** in the query, the decoder and the fake.
- **Covered cases:**
  - lost window (`NeptuneRunPointerLoadSpec:617-645`);
  - coauthor-only window (`:647-667`);
  - older-run reload (`:669-693`);
  - re-stamping on every load (`:695-713`);
  - absent, other-run and malformed IDs (`:736-765`);
  - real Spark (`SparkStorageLoadContractSpec:1958-2160`).
- **No other read path can serve a stale window.** `coauthors`, `coauthorEdge` and `neighbourhood` read no node `m_*` properties, and every edge on the path is filtered by its own `prov_runId`.
- **`Some(view)` with empty metrics for a lost window is correct.** Spark's per-window vertex set is the researchers with P > 0 (`Analytics.scala:27`). Distinguishing "lost" from "never had" would expose the previous run's state, which would break "never a mix". Only the documentation is missing (n1).

### F3: generation-based compare-and-set

- **The compare-and-set compares generations** (`GraphTarget.scala:273`), and `next = expected + 1` is enforced (`:263-269`).
- **Lost-ack recognition uses `stored == next`,** which includes the generation and token, never the runId (`:272`).
- **ABA fails** at unit level (`RunPointerSpec:168-192`) and at loader level (`NeptuneRunPointerLoadSpec:769-797`).
- **A same-run load with another token is not mistaken for this one** (`:799-815`).
- **Shape, query and decoder agree.** The stored shape, the constant `current-run-v1` and the strict 4-key decoder are consistent.
- **Bounds hold.** `MaxGeneration` is below 2^53 and below the `nonNegativeLong` cut. Token validation is sound.

### Q2, F2 and the probes

- **Q2:** additive, keyed per target, conditional and idempotent, read strictly. It never masks the load result, and it records Unknown rather than guessing.
- **F2:** the ledger is required, has a compile-time test, and its outcome is surfaced.
- **Probes:** probes 1 to 3 in agent-report-15 are meaningful. None of them can detect M1.

## Findings

### M1 (major; a human decision under D-31 item 3a; mechanical fix, no contract change): the CAS's expected pointer is read after the inventory

**Where.** `NeptuneRunLoader.scala:274-275`. The loader reads `before <- guarded.inventory` first and `previous <- guarded.currentPointer` second. The delta is computed from `before`, but the CAS protects only `previous`.

**Scenario** (two loads, no ABA involved):
1. The pointer is (A, g1).
2. X, a rerun of A, reads the inventory. Every record in it is A's and already covered.
3. Y loads B completely and advances the pointer to (B, g2).
4. X reads the pointer as (B, g2). Its delta is empty. Its CAS moves the pointer from (B, g2) to (A, g3) and returns `Advanced`.

**Impact.**
- The pointer names A while every served record carries B, so every read returns nothing.
- Both ledger entries say LOADED, which breaks D-33's condition.
- A racing load moves the pointer, which contradicts D-32.
- An older-run reload does the same thing. With the real adapter, the race window is the whole paginated inventory scan.

**Fix.**
- Read `currentPointer` before `inventory`.
- Add a loader-level test with a Spy hook between the two reads. It must show `StaleState`, the pointer staying at (B, g2), and B still served.
- Add a probe that restores the old order.

**Owner.** storage-engineer. The reviewer missed this ordering in review-report-10 (old `:241`).

### Minors and nits (auto-fixable under D-31 item 3a)

| # | Finding | Where | Owner |
|---|---|---|---|
| m1 | Re-asserting the same pointer after writes does not bump the generation. Scenario: Y (B) reads (A, g1) and writes partially. X, a rerun of A, writes A records back and re-asserts (A, g1) as `AlreadyCurrent`. Y then advances to g2, so the records X rewrote are hidden, and no ledger entry records it. Fix: when the delta is non-empty, always store a new generation with a fresh token. Keep the zero-call path for an unchanged rerun. Update the test and the doc. | `NeptuneRunLoader.scala:308-315` (doc `:114, 303-306`); `GraphTarget.scala:261-262`; test `NeptuneRunPointerLoadSpec:575-591` | storage-engineer |
| m2 | `NoLedgerForTests` lives in main and has no architecture fence. Fix: add it to the forbidden names, widen the scan to every `modules/*/src/main/**` outside storage, and add a planted-reference probe. | `GraphLoadLedger.scala:65-67`; `StoragePackageBoundaryContractSpec.scala:19-20, 38-40, 252-256` | test-engineer |
| n1 | Stale doc: `ResearcherLookup` with window = None "returns every window the node holds". Also document that empty `metrics` for a served window means P = 0 in the current run. | `GraphQuery.scala:191` | storage-engineer |
| n2 | `current-run-v1` changed from 2 fields to 4 but kept its ID. Bump it to `current-run-v2`. | `GraphQuery.scala:80-82, 136` | storage-engineer |
| n3 | `PointerSnapshot.read` accepts any generation >= 1 and any window strings. Reuse the `RunPointer` bounds and window-key check without importing graph types. Also, `clock()` is called outside `safely`, so a throwing clock would replace the load result. | `GraphLastAttempt.scala:80-85`; `NeptuneRunLoader.scala:204, 223` | storage-engineer |
| n4 | The pin probe is tautological: it inverts an assertion. Optionally, probe through the fixture instead, so that Mo keeps the window. Acceptable as is, because storage probe 1 covers production. | `SparkStorageLoadContractSpec:2135` | test-engineer |

## Questions for the human

- **Q-a.** There is no per-scope load lease. Even after M1 and m1, the losing load's writes can hide records of the winning load. The loser's StaleState is recorded, with `pointerAfter` set to the winner's pointer, so this falls under D-33's accepted "previous run or nothing". Should a per-scope load lease go into the Phase 12 backlog?
- **Q-b.** The last-attempt item records the last ledger writer, not the latest attempt by time. Under concurrent loads the order can be inverted, and `at` reveals it. Document this, or accept it?
