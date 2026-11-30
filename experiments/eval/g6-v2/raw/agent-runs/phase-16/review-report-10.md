# Phase 16 v2: code-reviewer pass on the repair of the failed `sbt check` (P16-V2-R4), assembled by the orchestrator

## Trigger

The human's `sbt check` failed in crossModuleTests. The log is `.ops/sbt-check-p16cs3.log`, lines 3319-3329 and 4054-4066.

- `Phase13LoaderPinsContractSpec` failed 3 tests:
  - the seven-mains pin;
  - `:147`, LocalVectorLoadMain writes to System.out or System.err, or exits, directly;
  - `:195`, a `vectorBucket` value is interpolated into log lines at `LocalVectorLoadMain.scala:576` and `:584`.
- `ServicesRouteBoundaryContractSpec` failed 3 tests:
  - `:368`, `OfflineRetrievalServiceMain` has no entry in the justified list;
  - `:390`, it imports `rag.offline` internals;
  - `:399`, it names the executor types.

Factory note recorded by the human: the change set had been approved after per-module tests only. crossModuleTests was not run before review, because the orchestrator's work orders asked for per-module gates only.

## Repairs

Each owner followed the human's decisions 1-6 and ran crossModuleTests before reporting.

| Work order | Owner | Repair |
|---|---|---|
| P16-V2-S4 | storage-engineer | LocalVectorLoadMain exits only through `LoaderOut.terminate`; the bucket is removed from its log lines. |
| P16-V2-R4 | rag-engineer | New public `scholarchain.rag.offline.api`. |
| P16-V2-SV3 | service-engineer | Services imports only the api package; the executors are named only in AwsWiring. |
| P16-V2-T1 | test-engineer | Pins updated with justifications; a planted control was added. |

Reported counts:

| Suite | Passed / run |
|---|---|
| crossModuleTests | 1960/1960 |
| services | 227 |
| storage | 1824 |
| rag | 868 |

## Verdict

**APPROVE** (critical 0, major 0, minor 5, nit 3). All six decisions are implemented as written. No contract rule was weakened beyond the named pins, and every pin change carries a justification. The offline order is unchanged: lock, then ledger, then clients, then a pinned run, with an admit before every wire call (retries included) and a record after it. The reviewer judged that `summary.json` keeping `vectorBucket` is acceptable under decision 3, because it is a provenance file, not a log line.

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor | service-engineer (+ test-engineer) | `OfflineRetrievalServiceMain.scala:550` still logs `vectorBucket=...`. This is the same value decision 3 removed from the loader. No services log-line contract exists. Human: does decision 3 extend to services? |
| 2 | minor | service-engineer | `OfflineRuntime.retry` (`:130`) is never read, and `:521` hardcodes `RetryPolicy.Default`. This is a dead seam for retry tests. |
| 3 | minor | test-engineer | The offline main is not under `readOnlyViolations` (spec `:629-636`), although it imports `storage.aws.VectorAdapters`. A future `writeSide` would pass every contract. |
| 4 | minor | service-engineer | The test titled "retries included" (`OfflineRetrievalServiceMainSpec.scala:525`) injects no retry. The refusal test asserts a tautological `calls()==0`. No test covers the `guard.failed()` path. |
| 5 | minor | rag-engineer (a), test-engineer (b) | (a) `PortsRequest.settings` and `OfflinePorts.fused` expose internal types through the public aliases, which contradicts the api doc. (b) The scan checks imports only, so a fully qualified `scholarchain.rag.offline.X` would pass. Neither is a live violation. |
| 6 | nit | service-engineer | A stale scaladoc reference to `ExecutorVectorQueryPort.open` at `:210`. |
| 7 | nit | rag-engineer | `OfflineRetrievalApiSpec.scala:34-37` checks that the accessors exist, not what they return. |
| 8 | nit | storage-engineer | Services imports `storage.cli` config types. This is allowed and justified, and is a long-term design point. |

Unverified: whether the retry seam predates this repair, and whether services stderr logs land in committed evidence.
