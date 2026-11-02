# Test report 01: test-engineer, T0 (tests repair, fake detector, page cap pin)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON human (only the full `sbt check`). No production code or module test was changed.
- **FILES CREATED:**
  - `tests/contracts/.../ServicesFakeReferenceContractSpec.scala` (`329684fb…`)
  - `tests/contracts/.../GraphPageCapPinContractSpec.scala` (`474ad80d…`)
  - `tests/integration/.../support/AlwaysSameGraphPortProvider.scala` (`40f71e41…`)
- **FILES MODIFIED** (assertions unchanged):
  - `Phase9Pipeline.scala:434` now uses `AlwaysSameGraphPortProvider`;
  - `SparkVectorLoadQueryContractSpec.scala:~877` now uses `fail(m.message)`;
  - `Phase9Vectors.scala:~196` now uses `m.message`.
  - BedrockSpike needed no edit.
- **Fake detector** (a new spec; the existing `StoragePackageBoundaryContractSpec` is unchanged):
  - It flags 15 explicit names.
  - It also derives every declared `InMemory|Fake|Stub|Scripted|Deterministic` + uppercase name from all other trees (20 found).
  - It applies a prefix rule to services main.
  - The allowlist has two production entries, `DeterministicRetrieval` and `DeterministicPolicy`, each with a reason and a stale-entry check.
  - Planted-text and near-miss controls behave correctly, and the 7 real services main files scanned have 0 violations.
- **Pin:** `ConfigContract.MaxGraphPage == GraphQueryLimits.MaxResults == 100`.
- **Results:**
  - `crossModuleTests/Test/compile`: rc=0.
  - `crossModuleTests/test`: rc=0, 990 s; 54 suites, **996 succeeded, 0 failed**.
  - `crossModuleTests/scalafmtCheck` and `Test/scalafmtCheck`: rc=0.
  - New files have 0 CR bytes.
- **Follow-up:** rerun `ServicesFakeReferenceContractSpec` after 10a lands, because services main was growing during the run.
