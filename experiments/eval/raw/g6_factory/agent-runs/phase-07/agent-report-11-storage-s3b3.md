# Phase 7 S3b-3 (read-side scope check): storage-engineer report

Assembled by the orchestrator from the subagent's final report (D-29 item 2). This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. Under D-26 item 1 and D-29 item 1, the gate comes at the end of S3.

## Orchestrator verification (2026-10-26)

**Scope.** `find` over files newer than `decisions.md` (edited just before dispatch), with `target` and `artifacts` pruned, lists exactly the 8 files the agent reported. All of them are under `modules/storage/src/`:
- Main: `neptune/read/{GraphQuery, GraphReadPort, InMemoryGraphQueryExecutor}.scala`
- Test:
  - `consumer/ReadOnlySeparationSpec.scala`
  - `neptune/read/{GraphQuerySpec, GraphReadPortSpec, ReadFixtures}.scala`
  - `neptune/read/ReadScopeCheckSpec.scala` (new)

**Checksums.** The sha256 prefixes of all 8 files match the agent's final values:

| File | sha256 prefix |
|---|---|
| `GraphQuery.scala` | `7fc7452ac7caabbf` |
| `GraphReadPort.scala` | `4b1e5c31bc567767` |
| `InMemoryGraphQueryExecutor.scala` | `ddbd9f5deb11d21d` |
| `ReadOnlySeparationSpec.scala` | `d6fc57001ff42eb8` |
| `GraphQuerySpec.scala` | `a9112dfae7d3392e` |
| `GraphReadPortSpec.scala` | `90d10968ef5b9716` |
| `ReadFixtures.scala` | `89eb5df41a1b959f` |
| `ReadScopeCheckSpec.scala` | `c44e9b5dd33d6bd2` |

**Processes.** `tasklist` shows no `java.exe`.

## Change

**Construction.** `ExecutorGraphReadPort.open(executor, expected: GraphScope, policy): Either[StorageError, ExecutorGraphReadPort]` is the only constructor. The class constructor is private, and a compile-fail test shows that `new` does not compile.

**Scope type.** The expected scope is a `GraphScope(environment, runScope)`, the same type the loader's `claimScope` records.

**Claim read.** It uses a new constant template, `recorded-scope-v1`:

```
MATCH (s:ScopeClaim) RETURN s.environment AS environment, s.runScope AS runScope LIMIT 2
```

- It takes no parameters, and `maxRows` is 2.
- Decoding is strict, with exact wire values.
- The claim is read once per open. A test runs 80 queries and finds a single scope call.

**Refusals.** No port is returned in any of these cases.

| Case | Error | Executor calls |
|---|---|---|
| Environment or runScope mismatch | `ScopeMismatch` | 1 (the scope read) |
| Missing claim | `TargetNotClaimed` | 1 (the scope read) |
| Malformed claim, or 2 or more rows | `Invalid` | 1 (the scope read) |
| Null or invalid input | `InvalidArgument` | 0 |

**Retry.** A Transient error on the claim read is retried under the same bounded `RetryPolicy`, because the read is idempotent. When the retries run out, the open is refused. A failed read never counts as a match.

## Gates

All runs used Temurin 17.0.20.1 and plain `sbt -batch`.

- **Final run.** `storage/clean storage/test storage/scalafmtCheck storage/Test/scalafmtCheck crossModuleTests/Test/compile`: EXIT=0, 528 succeeded, 0 failed, no warnings. The compile-fail spec ran after the clean.
- **Probes.** The agent used the Edit tool on `GraphReadPort.scala` `verifyScope`. The sha256 was `4b1e5c31…75c3` before and after each probe. The classifier denied neither.

| Probe | Mutation | Result |
|---|---|---|
| A | Any recorded claim treated as a match | 3 failed |
| B | Missing claim treated as a match | 2 failed |

- **Not probed.** The malformed-claim decoder. Its tests require `Invalid` for every one of 14 shapes.

## For the pin

1. Load through the real `NeptuneRunLoader` into an `InMemoryGraphTarget`, using a `KeyLayout` with the expected environment and scope.
2. Build an `InMemoryGraphQueryExecutor` over a `ReadOnlyGraphConnection`.
3. Open the port with `ExecutorGraphReadPort.open(exec, GraphScope(env, scope), RetryPolicy.NoWait)`.
4. The call count includes the single scope read.
5. Assert the scope both ways:
   - the same scope opens;
   - the other scope or environment is refused with `ScopeMismatch` and `callCount == 1`.

## Risks raised

- **Assumed claim shape.** The real Neptune loader is assumed to record the claim as a single `ScopeClaim` node with string properties `environment` and `runScope`. This is a Phase 12 adapter convention, alongside D-29 item 3. The claim-read Cypher is not verified on real Neptune, which falls under D-29 item 4.
- **Trusted executor.** A custom `GraphQueryExecutor` is trusted adapter code. A hostile executor could forge the claim.
