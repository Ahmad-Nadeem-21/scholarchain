# Agent report 16: service-engineer, 14-S2 (API example pins after query-planner-v3)

The orchestrator archived this from the agent's final report on 2026-11-08. It is condensed.

**STATUS:** COMPLETE. No production code changed.

- `examples/explain-completed.json`:
  - line 42 planHash is now `sha256:427afba7c1875202a6dbbdeb84e2699c58043540ae86fe4fa8f3ec6beb1f5c32`;
  - line 78 promptVersion is now `query-planner-v3`.
  
  Both values were copied from the live `ExamplesSpec` diff. No other `query-planner-v2` reference exists in `modules/services`.
- First combined run: `services/test` had 181 passed and 2 failed, in tests unrelated to the example:
  - `QuerySpec` "504 TIMEOUT only when the request deadline is used up before the run is accepted" (10 s);
  - `ShellSpec` "logs hold IDs and numbers, and no secret, header, question or key". **Its cause was not captured.**
  
  The agent says the run overlapped other JVM activity.
- An unchanged rerun of `services/test` gave 183 passed, 0 failed. Services `Test/scalafmtCheck` passes. Contracts (D-10): 226 passed, 0 failed.

**Orchestrator notes.**
- The `QuerySpec` 504 timing flake is known (phase-11 S-10).
- The `ShellSpec` failure is new. It goes to code review and the gate as a **watch item**: a log-hygiene test that fails intermittently must not be dismissed as a flake without its cause.
- The parallel 14-H2 shared the machine, and its sbt runs were serialized by the lock. The overlap may have been CPU load from that order or from Metals.
