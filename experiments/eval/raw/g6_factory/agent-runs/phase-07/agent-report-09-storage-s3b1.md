# Phase 7 S3b-1 (Neptune loader side): storage-engineer report

Assembled by the orchestrator from the subagent's final report (D-27 item 3). This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design (D-26 item 1: the gate comes at the end of S3). S3b-2 has not started.

## Orchestrator verification (2026-10-24)

- **Scope.** I ran `find` over `modules/*/src`, `modules/spark`, `tests`, `build.sbt` and `project`, newer than `constitutional-files-pending.md` (last edited just before dispatch), pruning `target` and `artifacts`. It lists exactly the 16 files the agent reported, all under `modules/storage/src/`:
  - main: `manifest/LoadManifest.scala`, `neptune/{NeptuneManifest, NeptuneRunLoader, GraphRunDecoder, GraphModel, GraphTarget, GraphDeletionPlan}.scala`, `s3/S3RunLoader.scala` (doc only), `dynamodb/DynamoRunLoader.scala` (doc only)
  - test: `Fixtures`, `LoadManifestSpec`, `DynamoManifestSpec`, `neptune/{NeptuneFixtures, NeptuneManifestSpec, NeptuneRunLoaderSpec, GraphRunDecoderSpec}`
- **Checksums.** The sha256 prefixes of all 16 files match the agent's final values. Main files:

| File | sha256 |
|---|---|
| `GraphModel.scala` | `616f330358d9e6b7…` |
| `GraphTarget.scala` | `61f8960f3fd4c222…` |
| `GraphDeletionPlan.scala` | `02b311b0f7eb52d1…` |
| `NeptuneManifest.scala` | `d08da634477e82a0…` |
| `NeptuneRunLoader.scala` | `02f72ffd619983d0…` |
| `GraphRunDecoder.scala` | `dbbf3b7e86749534…` |
| `LoadManifest.scala` | `558a4b949f6745bc…` |
| `S3RunLoader.scala` | `392c518b8b2d1116…` |
| `DynamoRunLoader.scala` | `b4f2ba7dce91e259…` |

- **JVMs.** `tasklist` shows no `java.exe`.

## Changes

1. **v3 manifests.** All three readers (S3, DynamoDB, Neptune) accept only the literal `spark-load-manifest-v3`. Any other version is refused with an ASCII-escaped message.
2. **`neptune.json` paths.**
   - **Run files.** `runFiles.{runManifest, runMetrics}` is required, with no other key allowed. Each path is checked:
     - a safe relative path, the same check as `s3.json`;
     - the two paths name distinct files;
     - neither is `_RUN_SUCCESS`, under `load-manifests/`, or a table path.
   - **Run-file locations.** Both files are read from the manifest paths, with no fallback to fixed paths. The paths are not pinned to Spark's current names. Their content is authenticated by the derived run ID, scope, status and snapshot checks.
   - **Evidence table.** `edges/coauthor_support` must be listed exactly once, with:
     - role `evidence` and `idColumn` `edgeId`;
     - null label, from and to columns;
     - path equal to its name.
   - **Evidence pointer.** The COAUTHORED_WITH pointer is taken from that manifest entry, and the fixed constant is gone.
   - **When refusals happen.** All of these are refused at parse time. Nothing reads a run file or table, and nothing calls the target.
3. **Property removals in the deletion plan.**
   - The plan is now `neptune-deletion-plan-v2` (bumped from v1). It gains `propertyRemovals` entries with these fields:
     - `kind=node-properties`, `label`, `id`;
     - `properties[{name, valueHash}]`, holding names and hashes only;
     - `beforeContentHash` and `afterContentHash`.
   - The inventories and digests cover property hashes. The node hash is now per-property (`NodeHash`).
   - The write port still has no removal method. `upsert` merges and never removes properties, which matches Neptune's bulk-load behaviour.
   - **Idempotency.** A node that already covers every property of the run counts as unchanged, even if it also holds stale properties. A rerun after a drop writes nothing, but the removals stay listed. An unchanged rerun produces an empty plan.
   - **Fail closed.** If the target does not report property hashes for a node that differs, the load is refused (IntegrityFailure, zero writes).
   - **Scope widened by the agent.** Removals apply to all node labels, not only Researcher. Limiting them to Researcher would make an unreported Work property rewrite the node on every load. A test covers a dropped Work `recordType`.

## Gates

All runs used Temurin 17.0.20.1, with plain `sbt -batch`, one JVM at a time.
- **Final run:** `storage/testOnly scholarchain.storage.*`, `storage/scalafmtCheck`, `storage/Test/scalafmtCheck` and `crossModuleTests/Test/compile`. EXIT=0, 460 succeeded, 0 failed.
- **Probes.** Each was restored with the Edit tool, with sha256 identical before and after. The classifier denied none.

| # | Mutation | Result |
|---|---|---|
| a | runFiles and coauthor_support refusals skipped | EXIT=1, 6 FAILED |
| b | property removals forced empty | EXIT=1, 3 FAILED |
| c | run manifest read from the fixed path | EXIT=1, 1 FAILED |

## For test-engineer (pin)

- `SparkPipelineAdversarialSpec.scala`: lines 1119, 1241 and 1258 assert v2 against real Spark output and will fail at runtime. The comment at line 337 is stale.
- `SparkStorageLoadContractSpec`: should pass again now that storage reads v3. It still needs the re-pin and the real-Spark Neptune load.

## Risks raised

- **The real adapter must report `propertyHashes` for every node.** Otherwise the loader refuses to change nodes (fail closed).
- **The `NodeHash` definition changed.** No pinned values existed.
- **Property value hashes in the plan.** For low-entropy values, a hash can be reversed by guessing.
- **Memory.** A hash per property increases inventory memory. This adds to the Phase 12 whole-run decode backlog item.
- **Edge property removals are out of scope.** Relationship property sets are fixed per type.
