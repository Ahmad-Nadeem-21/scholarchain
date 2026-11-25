# Agent report 06: storage-engineer, A4 (Neptune adapters)

Archived by the orchestrator from the agent's final report (2026-11-04). Condensed. No AWS call, credential read or network was used. The live specs were not run.

**STATUS:** BLOCKED-ON, for marker freshness only (the phase-end gate).

## Files (`modules/storage/`)
- **New main code** in `aws/`:
  - `NeptuneWire.scala`. The reader wire has one method, `executeOpenCypher`. The loader wire adds `startLoaderJob` and `getLoaderJobStatus` and nothing else.
  - `NeptuneTranslation.scala`: the closed `NeptuneStatements` (7 constants), the request builders, the Document converters, the loader-status classification and the error mapping.
  - `SdkGraphQueryExecutor.scala`: refuses any text that is not `MATCH` or that contains a write clause before sending.
  - `SdkGraphTarget.scala`: `CredentialedGraphTarget`.
  - `NeptuneAdapters.scala`: `reader`, `openReadPort`, `loader` and `retrying`.
- **Tests:**
  - `NeptuneModelWire`;
  - `SdkNeptuneContractSpecs`: the A1 read and write contracts over the real adapter code;
  - `SdkNeptuneSpec` (28 tests);
  - `NeptuneLiveSpec` and `NeptuneReadLiveSpec` (`RequiresAws`).
- **Additive edits to earlier files:**
  - `contract/GraphReadPortContract.scala` (A1): three cases added for `candidatesByNormalizedName`, `rankByMetric` and `coauthorsPage`.
  - `aws/LiveAwsConfig.scala` and its spec (A3).
  - `README.md`.
  - No A1-A3 production file was edited.

## Results
- `sbt -batch ... storage/test storage/scalafmtCheck storage/Test/scalafmtCheck`: 1343 succeeded, 0 failed (baseline 1279, +64). 79 suites. scalafmt `[success]`.
- Earlier runs had failures, all in the agent's own test expectations; all were fixed.
- The confinement spec passed 5 of 5.
- No CR bytes in new or edited files. Three untouched older files already contain CR: `VectorReadOnlySeparationSpec`, `ReadOnlySeparationSpec` and `StoragePackageControlSpec` (backlog).
- D-10: no template, message or wire text changed.

## Design
- **Read side:** the constant template text plus a parameters JSON. One wire attempt per call, with `apiCallTimeout` per request. The existing `ExecutorGraphReadPort` retry and strict decoding are unchanged.
- **Read-only runtime:**
  - the reader wire has one method;
  - a writer connection does not type-check as a reader (a compile-fail test);
  - the executor refuses write text;
  - the loader wire has no cancel, list, delete or reset call (a reflection test).
- **Scope claim:** `MERGE (s:ScopeClaim {~id: $claimId}) ON CREATE SET environment, runScope`. An existing claim is never overwritten. It is a fixed control-node ID.
- **RunPointer:**
  - The first pointer is created with `MERGE` on a fixed `~id`.
  - Each later advance is one statement: `MATCH (p:RunPointer) WHERE id(p) = $pointerId AND p.generation = $expectedGeneration SET ...`.
  - The outcomes are `AlreadyCurrent`, `StaleState` on a generation mismatch, and a re-read and classify when no row comes back.
  - Atomicity rests on Neptune's documented behaviour: a mutation is one transaction under READ COMMITTED with range locks on what it reads, and a writer that loses the race gets `ConcurrentModificationException` (transient). It is not verified live.
- **Data loads:**
  - Data never goes through openCypher.
  - `upsert` guards the scope and the batch, looks records up in chunks of 100, and drops records the graph already has. An unchanged batch therefore writes nothing.
  - The changed records are staged as `BulkLoadPlan` CSV under a hash-named prefix, loaded with `StartLoaderJob` (opencypher, `NEW`, `MEDIUM`, `userProvidedEdgeIds`, `updateSingleCardinalityProperties`, `failOnError`) and awaited with `GetLoaderJobStatus`.
  - The poll bound is 120 reads 5 seconds apart. A job still running at the bound is `IntegrityFailure`, not Transient, so no second job is started on the same files.
- **Inventory:** per-property value hashes (D-28 item 4), bounded at 200000 rows.
- **B-3:** the unreachable re-assert branch is kept. It is documented in the trait, a read-only check here, and pinned by a test.
- **D-02 item 7:** no lease. The rule stays "one load per scope at a time".
- **Errors:**
  - Transient: concurrent modification, throttling, time limits, server shutdown, internal failure, memory and query limits, client timeout, 5xx and 429, I/O. Loader `LOAD_DATA_DEADLOCK`, `LOAD_COMMITTED_W_WRITE_CONFLICTS` and `LOAD_S3_READ_ERROR` are transient too.
  - Permanent: malformed query, parsing, constraint violation, read-only violation, bad request.
  - Denied: `InvalidArgument "(access denied; permanent)"`.
  - Nothing is echoed (tested with a marker string).
- **Sources cited:**
  - https://docs.aws.amazon.com/neptune/latest/userguide/transactions-neptune.html
  - https://docs.aws.amazon.com/neptune/latest/userguide/bulk-load-tutorial-format-opencypher.html
  - https://docs.aws.amazon.com/neptune/latest/userguide/load-api-reference-status-response.html

## Live-check list
1. `MERGE (n:Label {~id: $param}) ON CREATE SET ...` with a parameter `~id`.
2. Atomic compare-and-set under 4 concurrent writers (live test 04).
3. The wire code strings.
4. **Q1:** an empty CSV cell is treated as absent (live test 05). If so, a `Text("")` property is never read back, so every rerun reloads it and the pointer generation grows. That would need an empty-string rule in `BulkLoadPlan` and `GraphRunDecoder` (storage).
5. **Q2:** `Double.toString` scientific notation round trip (live test 06).
6. The D-29 item 4 openCypher forms; neighbourhood cost on a high-degree graph.
7. `labels()`, `properties()`, `type()`, `id(x) > $after` paging and string order.
8. Integer versus fractional number text in results (the inventory hash depends on `2` versus `2.0`).
9. The loader payload and status shape.
10. `NEW` mode reload behaviour with `updateSingleCardinalityProperties`.

## Items for others
- **infra-engineer:**
  - an empty scratch cluster with "test" in its host;
  - a staging prefix in a "test" bucket;
  - the bulk-load role reads the staging prefix and has `kms:Decrypt`;
  - the loader role's Neptune actions per contract 7.3 (already listed);
  - a Neptune-to-S3 route.
- **domain-engineer:** core has no key for the cluster-associated bulk-load role ARN; `stores.neptune_writer_role_arn` is the process role. Terraform creates a separate role, which the orchestrator checked: `infra/terraform/modules/neptune/main.tf:101`, output `bulk_load_role_arn`. So a key is needed.
- **documentation-engineer (contract 4.2, 7.3; needs the human's approval):** the two fixed control-node IDs `scholarchain:scope-claim` and `scholarchain:run-pointer`, and the hash-named staging prefix.
- **A6:** `NeptuneAdapters.reader`, then `openReadPort`; reopen the port after each completed load; wrap the loader once with `retrying`.
- **Later (storage):** streaming inventory and decode.
- **Suggested review focus:**
  - statement closure;
  - the compare-and-set;
  - the read-only guard;
  - the poll and failure semantics;
  - no-echo.
