# Agent report 06: service-engineer, 14-S1 (API example pins after M3)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE. The full `sbt check` was not run, per the phase rule.

## Changes (`modules/services/src/test/resources/examples/`; no production code)
- `explain-completed.json`:
  - prompt versions at lines 78 (planner v2) and 100 and 116 (synthesis v4);
  - planHash (line 42) is now `sha256:c20b591326c1abf421430f7243b9f80eff070d5e64345fbe31450286de582ffb`;
  - answerHash (line 199) is now `sha256:1e1c8ea1485205c58c960ede80da874be7660768bf91bbe804367358e91a67a4`.
  - The two hashes were copied from the failing `ExamplesSpec` diff, not computed by hand.
- `job-result-completed.json:67` and `query-answered.json:51`: synthesis v4. These two files carry no answerHash.

## Results
- `services/test`: 183 passed, 0 failed (before the change: 180 passed, 3 failed). Services `scalafmtCheck` (main and test) passes.
- `crossModuleTests/testOnly scholarchain.tests.contracts.*` (D-10): 226 passed, 0 failed.
- No other file under `modules/services` names the old versions.

**Orchestrator check:**
- `git status` under `modules/services` shows only these three files.
- A grep of `docs/` and `README.md` finds the old versions only in historical phase evidence (`docs/agent-runs/phase-09/**`), which stays as it is. No live document needs an update.
