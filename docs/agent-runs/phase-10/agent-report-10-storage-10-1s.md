# Agent report 10: storage-engineer, 10-1s (a runtime key layout with no raw bucket)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE. The full `sbt check` is the human's gate.
- **Approach, option (a):** a separate runtime type.
  - `enum RuntimeZone { SemanticContext, Reports, Runs }` and `sealed trait RuntimeKeys`, built with `RuntimeKeys.from(DataPlaneSettings, environment, runScope)`.
  - Raw, curated, graph and log zone keys are refused at compile time. A test pins this with `assertDoesNotCompile`.
  - `KeyLayout extends RuntimeKeys`, so existing callers stay source-compatible. The private `RuntimeKeyLayout` wraps a `KeyLayout` with a placeholder raw bucket that no `RuntimeZone` reaches.
- **FILES MODIFIED:** `KeyLayout.scala`, `TargetScope.scala`, `EvidenceBundle.scala`, `EvidenceIndex.scala`, `VectorQueryPort.scala` and `README.md`.
- **FILES CREATED:** `RuntimeKeysSpec.scala`, with 6 tests. It checks that runtime keys are byte-identical to the batch keys for every zone, both environments and both scopes, and that no raw bucket appears.
- **Results:** `sbt -batch storage/test storage/scalafmtCheck storage/Test/scalafmtCheck rag/Test/compile services/Test/compile` returned rc=0. storage has **1119 tests, 0 failed**.
- **Rag changes needed** (rag-engineer):
  - `PipelineStores.keys` changes from `KeyLayout` to `RuntimeKeys` (`QueryPipeline.scala:54`);
  - `ObjectStoreAnswerArchive(objects, keys: RuntimeKeys)` (`:74`) uses `keys.answer(name)` (`:79`), which produces the identical key.
  - Services then build `RuntimeKeys.from(config.dataPlane, config.environment, config.runScope)`.
- **Observed:** two unused-import warnings in service-engineer's in-progress `resilience/GuardedPorts.scala:11-12`.
- **Guard:** an `unknown-cwd-target` refusal (a lock `mkdir` without a leading `cd`). It was not retried in that form.
