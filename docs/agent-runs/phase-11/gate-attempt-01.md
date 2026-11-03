# Phase 11 gate attempt 01 (does not count)

Run by the human in the foreground: `sbt -batch clean check`. The log is `tests/artifacts/check-gate.log` (UTF-16). The orchestrator converted it to UTF-8 for reading. The analysis here was read-only.

- **Result:** EXIT=1, with 2 failures, both in crossModuleTests. Every other block is green:

  | Block | Passed |
  |---|---|
  | core | 487 |
  | storage | 1143 |
  | rag | 666 |
  | services | 154 |
  | spark | 96 |
  | entity resolution | 154 |
  | hadoop | 154 |

- **Human decision:** the attempt does not count.

## Failures, causes and owners

| # | Suite and test | Message (from the log) | Cause | Owner and fix |
|---|---|---|---|---|
| 1 | `scholarchain.tests.contracts.SparkUpstreamWireContractSpec` "job settings v2: either limit missing, or a v1 settingsVersion, is refused" (`SparkUpstreamWireContractSpec.scala:177`) | ``got.left.toOption.get.exists(_.contains(k)) was false (maxPathQueries, Left(Vector(settings: not a valid settings document (AbortException))))`` | **R-S2 (spark).** `SparkJobSettings.parse` now replaces the raw upickle message with a generic text, so a **missing required key is no longer named**. D-C4 requires a message to name the key and the reason without the value, so the test's expectation is the decided behaviour. R-S2 ran only `sparkAnalytics/test`, not this cross-module contract. | **spark-engineer: fix the code.** A decode failure from a missing or invalid field names the field path, never a value. |
| 2 | `scholarchain.tests.contracts.ServicesRouteBoundaryContractSpec` "every rag and storage import of services main is on the justified list, and every listed import is still there" (`ServicesRouteBoundaryContractSpec.scala:294`) | `ServiceComposition.scala: import not allowed: scholarchain.rag.pipeline.QueryRefWarning` | **S-9s (services)** added the import to wire the human-decided P2-M1 visibility hook (R-R4 type). The contract's justified-import allowlist was not updated. S-9s ran only `Services*` adversarial suites, not `contracts.*`. | **test-engineer: update the pinned allowlist.** The import is the decided behaviour, because it is the public rag pipeline API used for the P2-M1 metric and log. |

## Lesson for later work orders

A repair's targeted gate must include every `tests/contracts.*` suite that pins its module's public surface.
