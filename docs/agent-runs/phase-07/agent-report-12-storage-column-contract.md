# Phase 7 S3: storage-engineer column contract implementation (D-31)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator.
- The full gate is deferred (D-26 item 1, D-29 item 1).
- `crossModuleTests/Test/compile` fails in `tests/**`, which is owned by test-engineer. The failure is expected: the read-view constructors gained fields.

## Orchestrator verification (2026-10-26)

**Scope.** I ran `find` for files newer than `decisions.md` (D-31, edited just before dispatch), pruning `target` and `artifacts`. It lists exactly the 9 files the agent reported, all under `modules/storage/src/`:
- main: `neptune/GraphColumnContract.scala` (new), `neptune/GraphRunDecoder.scala`, `neptune/read/GraphReadPort.scala`, `manifest/LoadManifest.scala`
- test: `neptune/GraphColumnContractSpec.scala` (new), `neptune/GraphColumnDecodeSpec.scala` (new), `neptune/NeptuneFixtures.scala`, `neptune/NeptuneRunLoaderSpec.scala`, `neptune/read/GraphReadPortSpec.scala`

**Checksums.** The sha256 prefixes of all 9 files match the agent's final values:

| File | sha256 prefix |
|---|---|
| `GraphColumnContract.scala` | `885f0cc3…` |
| `GraphRunDecoder.scala` | `3a8b8754…` |
| `GraphReadPort.scala` | `4ee743c5…` |
| `LoadManifest.scala` | `5fd2ca32…` |
| `GraphColumnContractSpec.scala` | `010521fd…` |
| `GraphColumnDecodeSpec.scala` | `9ff4dba3…` |
| `NeptuneFixtures.scala` | `1417dac1…` |
| `NeptuneRunLoaderSpec.scala` | `294bc993…` |
| `GraphReadPortSpec.scala` | `04f3b6c0…` |

**JVMs.** No `java.exe` is running.

## Results

The final run was `storage/clean storage/test storage/scalafmtCheck storage/Test/scalafmtCheck crossModuleTests/Test/compile`. It exited 1, and only the cross-module compile step failed.

- **storage/test:** 569 run, 569 passed, 0 failed. The neptune package now has 208 tests, 41 of them new.
- **scalafmt checks:** both passed.
- **`crossModuleTests/Test/compile`:** 3 errors, all in `SparkStorageLoadContractSpec.scala`. The `WindowMetricsView(` call at line 520 is missing its new fields, and so are the `ResearcherView(...)` calls at lines 1267 and 1281.

**Probes.** Each probe was restored with Edit and its sha256 verified. The classifier denied none.

| Probe | Mutation | Result |
|---|---|---|
| a (D-30) | The gate accepts unlisted columns | 5 failed |
| b | C4 disabled | 1 failed |
| c | `oversizeWorkCount <= P` disabled | 1 failed |

**One guard block.** A compound command whose head was a variable (`opaque-command-head`) was blocked. The agent did not retry it and split it into separate commands instead.

## Contract API

**Lookup.**
- `GraphColumnContract.columns(table): Vector[String]` returns the columns in Spark write order, and throws for an unknown table.
- `All` lists the 13 tables in manifest order.
- `get(name)` and `of(spec)` also look up a table.

**Rules.** `TableColumns.rules` holds `ColumnRule(column, disposition, nullable, inCoreRecord)`. Each disposition is one of `Id`, `Endpoint`, `Store(property, kind, also)`, `Validated(reason)` or `Ignore(reason)`.

**Other entry points.**
- `gate(table, row, path)` and `coreRow(table, row)`.
- Closed sets: `IdentityStatuses` (6) and `ResolutionStatuses` (5).

**Column counts.** 128 columns across the 13 tables:

| Table | Columns |
|---|---|
| researchers | 12 |
| works | 17 |
| author_mentions | 16 |
| venues | 4 |
| institutions | 5 |
| topics | 3 |
| authored | 8 |
| resolves_to | 9 |
| published_in | 6 |
| has_topic | 6 |
| affiliated_with | 6 |
| coauthor | 11 |
| metrics/researcher | 25 |

**Read views.**
- `ResearcherView` is now `(researcherId, displayName, identityPolicyVersion, identityStatus, mentionCount, sourceDatasets, metrics)`.
- `WindowMetricsView` gains 9 fields after `coreness`: the 8 new metrics plus `maximumTeamWorkIds`.

## Deviations from proposal-01 (stricter, not weaker; for audit at the gate)

1. The gate refuses a missing column even when the column is nullable. Nullability governs only JSON null, which keeps the existing strictness for missing keys.
2. The RESOLVES_TO `resolutionStatus` is now validated against the closed set of 5 values.
3. C1 also refuses a mention with zero or two RESOLVES_TO edges.
4. C6 follows Spark's `Identity.scala`:
   - a mention's `clusterSize > 1` exactly when it is LINKED;
   - a researcher with more than one mention is LINKED or LINKED_WITH_INTERNAL_DISAGREEMENT;
   - a researcher with a single mention has that mention's status.
5. The read-side range checks mirror the write side.
6. `sourceDatasets` is capped at 4 entries.
7. `mentionIds` is not read. The count check C2 covers it.
8. Columns that were already ignored keep their earlier structural reads.

## For the pin (test-engineer)

1. **Compile fixes.**
   - `metricsOf` must pass all 22 `WindowMetricsView` arguments, taken from the Spark row.
   - Both `ResearcherView` calls must pass `identityStatus`, `mentionCount` and `sourceDatasets` (sorted wire strings) before `metrics`.
2. **Real-schema equality.** For each of the 13 tables, the DataFrame's column set must equal `GraphColumnContract.columns(table).toSet`. Compare as sets, because `windowKey` comes last in a partitioned read.
3. **D-30 fixture items.** Add a run with more than one window, and at least one HAS_TOPIC edge.
4. **First real check of the new cross-checks.** This is the first time the following meet real Spark rows:
   - C6 and C2;
   - exact C4 equality on `confidence`;
   - `oversizeWorkCount <= P`;
   - `crossCommunityWeight <= W` (a Double compared with a long);
   - `sourceDatasets` sorted, with at most 4 entries.

   If any of these fails, it needs a decision. Do not relax it silently.

## Risks

- **Node width.** A Researcher node can reach about 670 properties (21 per window across 32 windows). This is unmeasured and is already in the bounded-AWS backlog.
- **Hash changes.** The Researcher, AuthorMention and Work hashes change. No live graph exists, so nothing needs migrating.
