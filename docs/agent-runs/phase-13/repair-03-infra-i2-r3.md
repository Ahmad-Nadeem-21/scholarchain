# Repair 03: infra-engineer, 13-I2-R3 (guard-selftest timeout; D-04)

Archived by the orchestrator from the agent's final report (2026-11-06). Condensed. The agent edited only `scripts/check.sh` and `scripts/tests/run-fixtures.sh` (with Edit), and no `*.scala`, `*.sbt` or `project/**` file.

**STATUS:** COMPLETE.

## Change
- New `SCHOLARCHAIN_SELFTEST_TIMEOUT_S`:
  - default 2400 s, ceiling 14400 s, matching `^[1-9][0-9]{0,4}$`;
  - an invalid value exits 2 before any gate runs; an empty value means the default;
  - the selftest reads only this variable, and every other gate keeps `SCHOLARCHAIN_GATE_TIMEOUT_S` (600);
  - the preflight prints both timeouts;
  - a selftest timeout still fails the gate with exit 5.
- Review-4 n3: the header comment is fixed (`-e SC2034` applies to `datasets/scripts/common.sh` only).
- New fixture cases use a stub selftest: the default, an override, independence from the gate timeout, seven invalid values, the ceiling, and a timeout that gives FAIL with exit 5.

## Results
- `bash -n` ok; `shellcheck -x -S warning -P scripts`: exit 0.
- `bash scripts/tests/run-fixtures.sh` (alone, 3600 s limit): **passed=1079 failed=0**.
- `check.sh` was not run (the human reruns it).

## Orchestrator check (2026-11-06)
`bash .claude/hooks/verify-tests-ran.sh --check`: FRESH (rc 0), so the sbt gate from D-04 stays valid. `check.sh:85-90` holds the new variable and its validation.
