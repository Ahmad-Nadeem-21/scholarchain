# Agent report 18: storage-engineer, 14-B1 (Bedrock throttling backoff)

The orchestrator archived this from the agent's final report on 2026-11-09. It is condensed. The first run stalled: the watchdog saw no progress for 600 s. The orchestrator found the sbt lock (created 2026-11-08 01:34) still present and resumed the same agent.

**STATUS:** COMPLETE. The full `sbt check` and the live spike were not run.

## Lock and process findings
- The lock was the agent's own, and its sbt run had ended. The agent removed it, then took and released it around each later run. It is now released (the orchestrator checked).
- Two `java.exe` processes (PIDs 51308 and 18648) were started on Oct 29, before these runs. They are not the agent's, and were left untouched. They are probably a Metals or sbt server.
- **Cause of the stall:** the combined command's contracts run hit the n5 real-Spark fixture test, which ran for **6 h 38 m** before the forked JVM was killed. This was an environment hang, possibly a sleeping machine or a stuck fork. Run on its own, the contract suite passed 226/226.

## Changes
- **New `modelcall/ThrottleGate.scala`** (`ThrottlePolicy`, `ThrottleGate`):
  - `complete()` still makes exactly one wire call;
  - a throttle is a `ThrottlingException` or HTTP 429. It still returns `Transient` with the same text as before, and sets `notBefore = max(notBefore, now + delay)`. The delay uses equal jitter in [exp/2, exp], where `exp = min(cap, base·2^(n-1))` and n saturates at 62;
  - the next call waits until `notBefore` before its single wire call;
  - a success resets the state. A 503 or a `Permanent` failure leaves it unchanged;
  - if the wait would exceed `min(totalCap, deadline − elapsed)`, the call returns `Transient("throttle backoff does not fit the call deadline; no call was made")` with no wire call;
  - an interrupted wait gives a fixed `Transient` and restores the interrupt flag;
  - the clock, sleeper and jitter are injected, and the state is lock-guarded.
- `BedrockLlmPort` and `TitanTextEmbedder` both use the gate, through trailing parameters with defaults, so existing callers compile unchanged. A null gate is refused.
- **Values** (`ThrottlePolicy.Default`, structural constants): base 1,000 ms, per-wait cap 8,000 ms, per-call total wait cap 10,000 ms, deadline 30,000 ms (equal to `runtime.stage_timeout_ms`). The existing `services.retry_backoff_*` keys belong to services and are too small for an account-level 429. **Backlog:** a dedicated config key (domain-engineer; needs human approval).

## Tests
- New `ThrottleBackoffSpec` (15 tests; 14 fail without the change) and `FakeThrottleClock`. Coverage:
  - the delay range;
  - growth to the cap (1000, 2000, 4000, 8000, 8000);
  - reset after a success;
  - no backoff on a 503 or `Permanent`;
  - the deadline and total caps;
  - one wire call per `complete()`;
  - no sleep on the no-throttle path;
  - an interrupted wait;
  - 8 threads × 200 concurrent calls;
  - policy validation;
  - Titan.
  
  No test calls `Thread.sleep`.
- `storage/test`: 1520 passed, 0 failed. Storage `scalafmtCheck` (main and test) passes. `services` and `crossModuleTests` pass `Test/compile`.
- `BedrockSpikeHarnessSpec`: 65 passed. Contracts (D-10): 226 passed, 0 failed (414 s).

## Risks
- The backoff state is per port instance.
- The live spike now really waits after a 429, up to 10 s per call. Those waits count toward wall-clock time, not toward calls or cost.
- The deadline is measured from the start of `complete()`, not from the caller's stage start.
