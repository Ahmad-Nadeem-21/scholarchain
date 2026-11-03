# Repair 06: domain-engineer, R-D2 (D-C4, config errors never echo values)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE for the scoped gates. `sbt check` was not run.
- **Rule:** no core `ConfigError` message echoes a rejected value for any key, numeric keys included. A digits-only secret would leak the same way.
  - `ConfigError.key` holds the key.
  - `message` holds the reason, with the environment variable where that was already the practice.
  - Kept: relation errors such as `N exceeds M` on numbers already validated, file-origin labels, and unknown or duplicate key names.

## Files

- **Main code, in `modules/core/src/main/scala/scholarchain/core/config/`:**
  - `Config.scala`: shape, version, numeric, range, environment, scope, window, host and metric errors carry no value. `cannotRead` no longer echoes the path or the exception text, only its class.
  - `ConfigText.scala`: the hygiene error drops "value (escaped)".
  - `YamlSubset.scala`: no line echo and no escape-character echo.
  - `ServicesConfig.scala`: the auth-mode error carries no value.
- **New test:** `ConfigNoEchoSpec.scala`, 5 tests using a sentinel secret. It covers:
  - every contract key through the environment (more than 30 keys);
  - every contract key through a YAML layer;
  - the six D-C4 keys;
  - the YAML and loader error paths;
  - `cannotRead`.
- **Updated tests that had pinned echoes,** with the key and reason assertions kept:
  - ConfigSpec, EmbeddingIdentitySpec and ConfigNumericSpec: 1 test each;
  - ConfigHygieneSpec: 1 test;
  - ConfigEscapeSpec: 5 tests.
- **`tests/**`:** no test there pinned an echo, so nothing was routed.

## Results

| Run | Result |
|---|---|
| core/test with scalafmt | 478 passed, 0 failed, 24 suites |
| crossModuleTests: ServicesConfigOmissionSpec and RunScopeConfigContractSpec | 18 passed, 0 failed. The D-C4 test 21 is green. |
| services/test | 147 of 148 on the first run. The QuerySpec "504 TIMEOUT" timing test failed under parallel sbt load, the known flake. Alone it passed 148 of 148. |

- The 10 touched core files have 0 CR bytes.
- The new tests were not run against the old code. The agent argues from the old `got ${escape(v)}` formatting that they would fail there.

## Notes

- **Message contract:** this is not a schema or wire change, so no version bump.
- **QuerySpec 504 flake:** seen again, under load. It is in the backlog.
