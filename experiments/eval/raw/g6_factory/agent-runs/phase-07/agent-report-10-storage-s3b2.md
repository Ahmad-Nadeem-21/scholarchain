# Phase 7 S3b-2 (Neptune read side): storage-engineer report

Assembled by the orchestrator from the subagent's final report (D-27 item 3, D-28 item 5). This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design (D-26 item 1: the gate comes at the end of S3).

## Orchestrator verification (2026-10-26)

**Scope.** I ran `find` newer than `decisions.md` (edited just before dispatch), with `target` and `artifacts` pruned. It lists exactly the 9 new files the agent reported, all under `modules/storage/src/`. No existing file changed.
- Main:
  - `neptune/GraphCredentials.scala`
  - `neptune/read/{GraphQuery, GraphReadPort, InMemoryGraphQueryExecutor}.scala`
- Test:
  - `neptune/GraphCredentialsSpec.scala`
  - `neptune/read/{GraphQuerySpec, GraphReadPortSpec, ReadFixtures}.scala`
  - `consumer/ReadOnlySeparationSpec.scala`

**Checksums.** The sha256 prefixes of all 9 files match the agent's final values.

| File | sha256 |
|---|---|
| `GraphCredentials.scala` | `567209c856bcbef6…` |
| `GraphQuery.scala` | `855acbce83d181da…` |
| `GraphReadPort.scala` | `70dc6038536b1b88…` |
| `InMemoryGraphQueryExecutor.scala` | `1dfab515123b0535…` |

**Interpolation scan.** In `GraphQuery.scala`, every `s"…"` string is an error message or `toString`. None is query text.

**Processes.** `tasklist` shows no `java.exe` running.

## Design

**Read port.** `GraphReadPort` is separate from `GraphTarget`. Its methods are `researcher`, `coauthors`, `coauthorEdge` and `neighbourhood`.
- `ExecutorGraphReadPort` validates and binds each request, then decodes the result strictly. It retries Transient errors only.
- `GraphQueryExecutor` is the adapter port.
- `InMemoryGraphQueryExecutor` is the fake. It answers from the template and parameters and never parses query text.

**Templates.** Each template's text is a `final val` constant, and all values travel as `$` parameters.

| Template | Parameters |
|---|---|
| `researcher-by-id-v1` | `researcherId` |
| `coauthors-in-window-v1` | `researcherId`, `window`, `limit` |
| `coauthor-edge-between-v1` | canonical pair, `window` |
| `coauthor-neighbourhood-v1` | `researcherId`, `window`, `maxDepth`, `limit` |

In the neighbourhood template the path bound `*1..2` is a literal, because openCypher cannot take it as a parameter. A test ties it to `MaxDepth`.

**Limits.** These are code constants. A request over a limit is refused, never clamped.

| Limit | Value |
|---|---|
| `MaxResults` | 100 (default 25) |
| `MaxDepth` | 2 |
| `MaxParameters` | 8 |
| `MaxParameterChars` | 256 |
| Timeout | 100 ms to 30000 ms (default 5000 ms) |

- IDs must be `scr:v2`, and windows are checked.
- Control characters are refused.
- A request with any problem is refused with zero executor calls.

**Credentials.**
- `CredentialRef` holds an ARN only. It is redacted in output, and a refusal never echoes the input.
- `ReaderCredential` is public. `WriterCredential` is `private[storage]`.
- `ReadOnlyGraphConnection` takes only a reader credential.
- `WriterGraphConnection` and `CredentialedGraphTarget` are for the future loader adapter.
- Compile-fail tests in `scholarchain.consumer` check, from outside the package, that the read and write types cannot be mixed, each with a positive control.

## Gates

All runs used Temurin 17.0.20.1, with plain `sbt -batch` and one JVM at a time.

**Final run.** `storage/testOnly scholarchain.storage.* scholarchain.consumer.*`, plus scalafmtCheck (main and test) and `crossModuleTests/Test/compile`:
- EXIT=0.
- 511 succeeded, 0 failed (51 of them new).

**Probes.** Each probe was restored with Edit, and the sha256 was identical afterwards. The classifier denied none.

| # | Mutation | Result |
|---|---|---|
| a | Values interpolated into the query text | 3 failed |
| b | ID validator disabled | 3 failed |
| c | Read-only connection widened to accept a writer credential | 3 failed, after the agent added a real-code test so that incremental compilation recompiles the compile-fail spec |

## Caveats raised

- **Compile-fail snippets and incremental builds.** `typeCheckErrors` snippets that guard `private[storage]` access are not tracked by incremental compilation. A clean build re-runs them. The foreground gate should start from a clean storage build.
- **Test filter.** `testOnly scholarchain.storage.*` does not include `scholarchain.consumer.ReadOnlySeparationSpec`. `storage/test` and `sbt check` do include it.
- **Unverified Cypher.** The query forms (`id(n) = $p`, `LIMIT $limit`, `all(...)`, `min(length(p))`) are not verified on real Neptune, and the fake is not a Cypher engine. The bounded AWS profile must cover them.
- **Neighbourhood cost.** The neighbourhood query can be costly on hub researchers, because LIMIT applies after the traversal. Measure it before services use it.
- **Scope is not checked on reads.** The read port does not check the graph's recorded scope (D-05), so isolation depends on the endpoint configuration per (environment, scope).
- **The "loader is the only writer" guarantee is structural.** A future `GraphTarget` adapter could still be written to take a reader credential. The real adapter must implement `CredentialedGraphTarget`.
- **Adapter duties.** The adapter must send the text and `parametersJson` verbatim, enforce `timeoutMillis` and `maxRows` on the client side (the API has no per-request timeout field), and map 5xx, throttling and timeouts to Transient.

## AWS docs cited (read 2026-10-26)

- `opencypher-parameterized-queries.html`
- `API_ExecuteOpenCypherQuery.html`: IAM actions `ReadDataViaQuery`, `WriteDataViaQuery` and `DeleteDataViaQuery`.
- `access-graph-opencypher-queries.html`

No numeric limits on parameters are documented. The limits above are ScholarChain's own.
