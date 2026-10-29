# Phase 7 S3: test-engineer pin follow-up and rerun (D-30 item 3, D-31)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator. Under D-26 item 1 and D-29 item 1 the gate comes at the end of S3. No production defect was found.

## Orchestrator verification (2026-10-26)

- **Scope.** A `find` for files newer than `agent-report-12-storage-column-contract.md` lists exactly 2 files, both under `tests/**`. Their sha256 values match the agent's:
  - `tests/contracts/.../SparkStorageLoadContractSpec.scala`: `978a974b4a517e25…`
  - `tests/integration/.../support/SparkPipelineFixture.scala`: `185113670454ac64…`. It gained a defaulted `topicIds` parameter on `work(...)`.
- **JVMs.** `tasklist` shows no `java.exe`.

## Results

All runs used Temurin 17 with plain `sbt -batch`.

| Run | Result |
|---|---|
| `crossModuleTests/testOnly SparkStorageLoadContractSpec SparkPipelineAdversarialSpec` | EXIT=0. 64 succeeded, 0 failed, 0 canceled. |
| `crossModuleTests/Test/scalafmtCheck` | passed |

Per suite:
- `SparkStorageLoadContractSpec`: 30 of 30 passed. That is 27 earlier tests plus 3 new ones: the real schema, HAS_TOPIC, and the dropped window.
- `SparkPipelineAdversarialSpec`: 34 of 34 passed.

No column was dropped and no check was relaxed. These cross-checks all accepted real Spark output:
- C2, C4 (exact confidence) and C6;
- `oversizeWorkCount <= P`;
- `crossCommunityWeight <= W`;
- `sourceDatasets`.

## Coverage added

**Real schema.** For each of the 13 tables, the Spark DataFrame column set equals `GraphColumnContract.columns(table).toSet`. That is 128 columns in total.

**Multi-window run.** The run now has windows 2020-2021 and 2022-2023.
- New work T4 (2022) is by Mo and Pat.
- The run produces 20 nodes and 28 relationships:

| Type | Count |
|---|---|
| AUTHORED | 8 |
| RESOLVES_TO | 8 |
| PUBLISHED_IN | 4 |
| HAS_TOPIC | 3 |
| AFFILIATED_WITH | 1 |
| COAUTHORED_WITH | 4 (3 in W1, 1 in W2) |

- Read-back covers both windows.

**Dropped window.** Run A has windows W1 and W2. Run B uses the same inputs with W1 only. Loading A and then B gives:
- `propertyRemovals` for both affected Researchers, each with 21 `m_2022_2023_*` properties, including all 8 new metrics. The planned removals equal an oracle built from run A's real W2 rows, and each value hash matches the graph.
- One planned edge deletion: the Mo–Pat W2 COAUTHORED_WITH edge.
- Nothing removed directly. Before, afterLoad and the digests match the real inventories.

**HAS_TOPIC.** The manifest rowCount, the Spark rows and the loaded relationships all equal 3.

## Probes

Both probes mutated test code only. Each file was restored with Edit, and the sha256 after restore matched the baseline `978a974b…`.

| Probe | Mutation | Result |
|---|---|---|
| 1 | Dropped-window plan asserted empty | 1 FAILED |
| 2 | Topic removed from the fixture copy | 2 FAILED |

## Residual risks

- **Node width.** 21 properties per window was measured for 2 windows only. The 32-window width stays in the bounded-AWS backlog.
- **C6 coverage.** Real rows do not include every `identityStatus` value, so C6 is only partly exercised against real data.
- **Formatting gap.** `SparkPipelineFixture.scala` is not covered by `crossModuleTests/Test/scalafmtCheck`, which checks only 2 files. The foreground `sbt check` format step will show whether the edit is formatted.
