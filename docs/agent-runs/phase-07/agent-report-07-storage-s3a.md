# Phase 7 S3a (Neptune): storage-engineer report

Assembled by the orchestrator from the subagent's final report (D-25). This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-24)

**Scope.** `find` over `modules/*/src`, `tests`, `build.sbt` and `project`, newer than `decisions.md` (edited just before dispatch), with `target` and `artifacts` pruned. It lists exactly the agent's 14 files and nothing else:
- main, `modules/storage/src/main/scala/scholarchain/storage/`:
  - `neptune/{BulkLoadPlan, GraphDeletionPlan, GraphModel, GraphRowSource, GraphRunDecoder, GraphTarget, NeptuneManifest, NeptuneRunLoader}.scala` (new)
  - `manifest/LoadManifest.scala` (additive)
- test, `modules/storage/src/test/scala/scholarchain/storage/neptune/`: `{BulkLoadPlanSpec, GraphRunDecoderSpec, NeptuneFixtures, NeptuneManifestSpec, NeptuneRunLoaderSpec}.scala`

**Checksums.** All 14 `sha256sum` values match the agent's final values. Main files:

| File | sha256 |
|---|---|
| `neptune/BulkLoadPlan.scala` | `1aa8abddad7ed432e25ddc9295068eda64b6fdfebdc0c6db3174c624bc9af27d` |
| `neptune/GraphDeletionPlan.scala` | `c4426b9cc5f07b2cae80a29c2b9f2d475c732da0fed7fd89b5cf86fa01f1f9c0` |
| `neptune/GraphModel.scala` | `2ccd1916ee0c8c10dee9b747c4a5fb4da9bc7958b1fb81811f86afdcdf4ca04b` |
| `neptune/GraphRowSource.scala` | `fcbe644fef8aeca3354fc8534bcb4d00335ee34855b18316bb7852f9d4032cce` |
| `neptune/GraphRunDecoder.scala` | `0ae0f13c472aaa5728bf832b0a892d69c60ff272df1bd1c65300108bd086ee5d` |
| `neptune/GraphTarget.scala` | `b9a5f49437655c70fd170d73c2ba7268ff4e52c764ff3d60c4b9dd1bfc56f349` |
| `neptune/NeptuneManifest.scala` | `7c7833a035dcb1d89f09c26b52a2df25a46d4bc66411cd85cd02acc3edb105a6` |
| `neptune/NeptuneRunLoader.scala` | `455dd9136db069dd62867ee346e0c551cf7a9fd91e659ddbb015c4d4f7392aca` |
| `manifest/LoadManifest.scala` | `9ced3aa2649625a21599631f2135eed3fa7198d70eac4682c39814c200395f76` |

**Other checks.**
- `grep` finds no `def delete|remove|truncate|clear|drop` in `neptune/`.
- `grep` finds no AWS SDK import in `neptune/`.

## Agent's results (summary)

**Tests.** All runs used Temurin 17.0.20.1 and plain `sbt -batch`.
- `storage/testOnly scholarchain.storage.*` plus `storage/scalafmtCheck storage/Test/scalafmtCheck`: EXIT=0, 436 succeeded, 0 failed. The Neptune suites account for 87 of them.
- Earlier failing runs were the agent's own code, fixed before the final run.

**Manifest gate.**
- The manifest keys and the 15 Neptune tables are pinned. Unknown keys are refused.
- `completionMarker` must be `_RUN_SUCCESS`, and the marker is looked up by that fixed name.
- `LoadGate.admit` checks status, then scope, then marker.
- The run files (`run/run-manifest.json`, `run/run-metrics.json`) are read at their fixed Spark paths. They are checked for the run ID, `InputSnapshot.parse`, and input labels equal to the metrics snapshot.

**Model.**
- Nodes: Researcher, Work, AuthorMention, Venue, Institution, Topic.
- Relationships: AUTHORED, RESOLVES_TO, PUBLISHED_IN, HAS_TOPIC, AFFILIATED_WITH, COAUTHORED_WITH.
- COAUTHORED_WITH carries jointPublicationCount, first and last year, window, `policyVersion`, representative work IDs, an evidence pointer (`edges/coauthor_support` plus `edgeId`) and provenance. It is validated by the core `CoauthorEdge` rules, plus checks that both endpoints and the representative works are loaded nodes and that provenance belongs to this run.
- Per-window Researcher metric properties `m_<start>_<end>_<metric>` (P, C, T, A, M, W, componentId, communityId, bridge, coreness, metricVersion), at most 32 windows.

**Write port (`GraphTarget`).**
- It has no delete. A reflection test asserts this.
- The scope is claimed conditionally and never replaced. A mismatch is refused before any write, and the fake also refuses wrong-scope upserts.
- Batches hold at most 5000 records. Only Transient errors are retried, up to 4 attempts.
- An unchanged rerun makes zero claims and zero upserts, with empty plans.

**Plans (data only).**
- `neptune-deletion-plan-v1`: requiresHumanApproval, with before, afterLoad and expectedAfter inventories and their digests.
- `neptune-bulk-load-plan-v1`: openCypher CSV holding the delta only. `userProvidedEdgeIds=true`, `updateSingleCardinalityProperties=true`, `parallelism=MEDIUM`. Nothing is staged or sent.

**Probes.** Each was restored by sha256, and the classifier denied none.

| # | Mutation | Result |
|---|---|---|
| a | Scope mismatch ignored | 4 failed |
| b | Coauthor endpoint check skipped | 2 failed |
| c | Unchanged record treated as changed | 3 failed |
| d | No relationship deletions planned | 3 failed |

**AWS docs cited (read 2026-10-24):** `load-api-reference-load.html`, `bulk-load-tutorial-format-opencypher.html`, `limits.html` (Neptune user guide).

## Not exported by Spark (not invented)

- DERIVED_FROM and SUPPORTED_BY.
- Component, Community and Path nodes. `cmp:` and `cmty:` appear only as Researcher properties, and `pth:` only in S3.
- `neptune.json` lists neither `edges/coauthor_support` (s3 target only) nor the run files.

## Risks and follow-ups raised

- **No Parquet reader for `GraphRowSource`.** A production adapter needs a new dependency, which is BLOCKED-ON human.
- **The decoder holds the whole run in memory.** That is fine for bounded runs, but a full run needs streaming.
- **Properties are never removed.** A property that drops out of a later run, such as a vanished metrics window, stays in place. The deletion plan covers only nodes and relationships.
- **The real bulk loader is non-ACID.** Recovery is by delta rerun, which is untested against real Neptune.
- **Real-Spark compatibility is unproven** until the test-engineer pin.
- **Shared `checkLocation`:** the copy in `LoadGate` adds to the S2a gap-2 cleanup.
- **Possible spark-engineer follow-up:** list the run files and `coauthor_support` in `neptune.json`.
