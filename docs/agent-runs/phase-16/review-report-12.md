# Phase 16 v2: QuerySpec 504 failure. Diagnosis, fix, verification and review (P16-V2-SV5 / T2 / R6), assembled by the orchestrator

## Trigger

The services test QuerySpec "504 TIMEOUT only when the request deadline is used up before the run is accepted" failed two ways:

- in isolation (`sbt services/testOnly`, 2026-11-28 03:12);
- in the full `sbt check` (`.ops/sbt-check-p16cs4.log`, `-r2.log` ~line 8252: `taken.await(10s) was false: the server never took a deadline`).

The human ordered: bisect against `0833beb`/`8c6e3aa`; fix the code if it is a regression; make the test deterministic if it is fragile; never weaken the assertion.

## Diagnosis (service-engineer, P16-V2-SV5)

**Verdict: FRAGILE, not a regression.**

- `git log 0833beb^..HEAD -- modules/services` shows only `ff35791` (change set 3), which is additive only.
- `ApiServer`, `RequestDeadline`, the query route and `TestKit` are untouched since `0833beb`.
- Likely mechanism: the JDK HttpClient can hold back the request headers until the first body chunk is readable. The test's body stream blocks on a latch that the server releases only after it parses the headers, so the two deadlock.
- The JDK-internals explanation was not confirmed in the JDK source.
- No run-bisect was done, because the diff shows no change to the code path.

## Fix

Test-only, in `modules/services/src/test/scala/scholarchain/services/QuerySpec.scala`:

- A private `rawPost` sends the request over a raw socket in this order: headers, then await `taken`, then `pure.advance(400)`, then the body.
- New counter-test: "no 504 when the request deadline is not used up".
- No production code changed.

The orchestrator ran `git diff HEAD` on the file. Only the transport changed. These assertions remain unchanged context:

- `assertTypedError(r, 504, "TIMEOUT")`
- no `queryId`
- `plannerLlm.calls == 0`

## Verification

| Run | Result |
|---|---|
| service-engineer: QuerySpec | 5 × 15/15 |
| service-engineer: `services/test` | 3 × 230/230 |
| service-engineer: `crossModuleTests` | 1960/1960 |
| test-engineer (P16-V2-T2, independent): QuerySpec | 10 × 15/15 |
| test-engineer: `services/test` | 3 × 230/230 |
| test-engineer: `crossModuleTests` | 1960/1960 |

Neither agent reproduced the original failure.

- Before the fix, 2 isolated runs passed.
- test-engineer's reproduction attempt against HEAD in a scratch worktree was refused by `guard-dangerous.sh`, rule `constitutional-file-write`: "git worktree … rewrites working-tree files, which can include constitutional files". It was not retried.

So the FRAGILE verdict rests on reading the code. The fix removes the ordering dependence by construction.

## Review (code-reviewer, P16-V2-R6)

**Verdict: APPROVE** (critical 0, major 0, minor 0, nit 3).

- The server takes the deadline at `ApiServer.scala:128`, after the headers are parsed and before the body is read.
- The 504 decision at `QueryService.scala:264-265` comes after the body is read and before any run is accepted.
- The advance therefore always precedes the decision.
- A broken deadline makes the test fail: either the 10 s guard fires, or the status is 200/202.
- The counter-test fails on an unconditional 504.

Nits, owned by service-engineer, optional:

1. A reply with no header separator throws `StringIndexOutOfBounds` instead of failing with a clear message (`QuerySpec.scala:270-277`).
2. A repeated response header keeps only the last value (`:273-276`).
3. A very unlikely real-time scheduling case could fail the counter-test, but never pass it falsely (`:280-300`).

Unverified:

- The JDK header-withholding mechanism.
- Whether the `sun.net.httpserver.maxReqTime` 1 s timer (`ApiServer.scala:86-89`) could close the connection during a pause longer than 1 s between the headers and the body. The previous test had the same exposure.

## Factory note

A guard over-block for this phase's metrics: `git worktree add` to a scratch directory is refused for agents, because it writes working-tree files, so a bisect by running can only be done by the human.
