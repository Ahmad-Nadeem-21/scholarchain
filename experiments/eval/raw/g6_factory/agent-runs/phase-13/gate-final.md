# Phase 13 gate (final)

Assembled by the orchestrator from the human's foreground results (2026-11-06).

| Gate | Attempt | Result |
|---|---|---|
| `sbt -batch clean check` | 01 | **EXIT=0** at 6:11:59 PM on 2026-11-06. core 494, storage 1461, crossModuleTests 1637, rag 666, services 183, hadoop 154, spark 106. `verify-tests-ran.sh --check`: FRESH. |
| `bash scripts/check.sh --skip-sbt` | 01 | EXIT=5. Every gate PASS except guard-selftest, which hit its 600 s timeout. The standalone selftest passed 537/0 in 15m55s (Windows Git Bash process-spawn speed, not a defect). Does not count. |
| (repair) | 13-I2-R3 | `SCHOLARCHAIN_SELFTEST_TIMEOUT_S` added, default 2400 s. Fixtures 1079/0. No Scala, sbt or project change; the marker is still FRESH (orchestrator check). |
| `bash scripts/check.sh --skip-sbt` | 02 | **Every gate PASS** (agent-files, guard-selftest, json, bash-syntax, shellcheck, dataset-syntax, dataset-shellcheck, datasets, terraform-fmt, terraform-validate); sbt SKIPPED; `::result:: PARTIAL code=7`; EXIT=7 (expected). |

**Phase 13 is accepted (D-05).**
