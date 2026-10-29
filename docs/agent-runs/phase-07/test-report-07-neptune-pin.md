# Phase 7 S3: test-engineer real-Spark Neptune pin

Assembled by the orchestrator from the subagent's final report (D-27 item 3, D-28, D-29). This is model output, not a human decision.

**Status:** BLOCKED-ON storage-engineer. The pin found a cross-module production defect, and the side that fixes it needs a human decision.

## Orchestrator verification (2026-10-26)

**Scope.** `find` over files newer than `agent-report-11-storage-s3b3.md` lists exactly two files, both under `tests/**`:
- `tests/contracts/.../SparkStorageLoadContractSpec.scala`, sha256 `95b2e6c478f257d4…`
- `tests/integration/.../SparkPipelineAdversarialSpec.scala`, sha256 `c4d02bfc1d2cbad1…`

Both hashes match the agent's report.

**Production code.** None changed.

**JVMs.** No `java.exe` is running.

## Final run

Command: `crossModuleTests/testOnly SparkStorageLoadContractSpec SparkPipelineAdversarialSpec`, using Temurin 17.

**Result:** EXIT=1. 61 run, 53 passed, 8 failed, 0 canceled. The run took 8 min 6 s.

| Suite | Run | Passed | Failed | Notes |
|---|---|---|---|---|
| SparkPipelineAdversarialSpec | 34 | 34 | 0 | Its v3 literals were updated at lines 1119, 1241 and 1258, and the comment at line 337. |
| SparkStorageLoadContractSpec | 27 | 19 | 8 | Details below. |

**Passing in SparkStorageLoadContractSpec:**
- the existing S3, DynamoDB and s3a restore tests;
- the v3 pin across all four manifests;
- the real `neptune.json` reader, including `runFiles` and the coauthor_support `evidence` entry;
- reader strictness;
- the Parquet read-back, checked for column completeness and row counts;
- the `_RUN_SUCCESS` gate.

**Failing: 8 tests,** covering the Neptune load, counts, edges, rerun idempotency, scope refusal, read-port scope and read-back. All 8 fail with the same refusal:

```
storage refused Spark's real run (neptune): Invalid(load-manifests/neptune.json tables, Vector(nodes/researchers[0]: DecodeError: Unknown Key: mentionIds, ..., nodes/author_mentions[0]."clusterSize": unknown field, ..., metrics/researcher[0]: DecodeError: Unknown Key: ...))
```

**Fixture change.** Mo Moss's T1 mention now cites `openalex:I7`, so the run has one AFFILIATED_WITH relationship.

## Production defect: a contract gap between Spark and storage

Storage's `GraphRunDecoder` decodes strictly. It rejects these columns that Spark's real Parquet tables carry:

| Table | Extra columns |
|---|---|
| `nodes/researchers` | anchorKey, anchorKind, identityStatus, mentionCount, mentionIds, sourceDatasets |
| `nodes/author_mentions` | clusterSize, confidence, matchOutcome, mentionSource, researcherId, resolutionStatus, workSource |
| `metrics/researcher` | communitySize, componentSize, crossCommunityDegree, crossCommunityWeight, inLargestComponent, maximumTeamWorkCount, otherCommunitiesConnected, oversizeWorkCount |

These tables carry no extra columns: venues, institutions, topics, works, coauthor, authored, resolves_to, published_in and affiliated_with.

**Why the module tests missed it.** Both modules are green on their own hand-built fixtures.

**Diagnostic run.** The agent temporarily dropped the 21 extra columns, test-side only, and then reverted that change. In that run 26 of 27 tests passed. The one failure was the column-completeness test, which is expected to fail when columns are dropped. So the rest of the pin is correct, and the defect is confined to these columns.

**What the diagnostic run showed:**
- **Counts.** 17 nodes: Researcher 5, Work 3, AuthorMention 6, Venue 1, Institution 1, Topic 1. 19 relationships: AUTHORED 6, RESOLVES_TO 6, PUBLISHED_IN 3, HAS_TOPIC 0, AFFILIATED_WITH 1, COAUTHORED_WITH 3. Each count equals the sum of the manifest's `rowCount` values.
- **Rerun.** Nothing was written, and the deletion plan was empty.
- **Scope refusals.** Every mismatch was refused with 0 writes: a full-scope loader, a staging loader, and a graph pre-claimed as dev/full.
- **Read port.** It opened after 1 call. A scope mismatch was refused after 1 call, and so was an unclaimed graph.
- **Read-back.** Researcher metrics, coauthors, coauthor edges and the neighbourhood all match the Spark rows.

## How Parquet rows were adapted

1. Spark reads each of the 13 loaded tables from the real run directory.
2. Each Row is converted to JSON by its schema, with values passed through unchanged.
3. The rows are fed to `InMemoryGraphRowSource` with no filtering, renaming, defaults or fabrication.

Tests assert three things:
- each table's row count equals the manifest `rowCount` and `df.count()`;
- each table's key set equals its DataFrame columns;
- `windowKey` is restored from the partition directory.

## Probes

The probes ran on the temporary diagnostic variant, because the strict pin is red. The strict file's sha256 was `97c17f9f…` before and after.

| Probe | Mutation | Result |
|---|---|---|
| A | Expect dev/full to open | the scope test FAILED |
| B | Drop one `nodes/works` row | 8 load tests FAILED |

## Coverage gaps the agent reported

- **HAS_TOPIC** is empty in the fixture, so it is untested against real output.
- **One window only.** That leaves multi-window read-back and property removals for dropped windows untested.
- **Unseen columns.** Any Spark-only column this run did not exercise would fail later.
