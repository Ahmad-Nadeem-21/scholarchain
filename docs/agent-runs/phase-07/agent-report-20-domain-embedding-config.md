# Phase 7 D-39 Q1: domain-engineer report, embedding-model config keys

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-28)

**Scope.** `find .` for files newer than `decisions.md`, with the usual paths pruned. It lists exactly the 5 files below, all under `modules/core/`.

**Checksums.** All 5 `sha256sum` values match the agent's final values:

| File | sha256 |
|---|---|
| `src/main/scala/scholarchain/core/config/Config.scala` | `31f313bc26296732f651dd2062f6ad6fb1625147c500aa3aee37038997349e28` |
| `src/main/scala/scholarchain/core/model/Enums.scala` | `f834ce5215abab448aeeba725ca9c832e1f3f97c2d6cd93044803a0c5d210c7d` |
| `src/main/resources/scholarchain/config/reference-v1.yaml` | `9703733209c6044288eb65f2e121af9fe5246638dba01ee5b1b1e5e5e0b351cf` |
| `src/test/scala/scholarchain/core/ConfigHygieneSpec.scala` | `7566f577f46560c23b47383c5a218ec6da5eecf16051f9c25c70617c54931cc6` |
| `src/test/scala/scholarchain/core/EmbeddingIdentitySpec.scala` (new) | `7180f4d8f9a8e8dcac58c61d02cab7a3f08f75a08f97b5d6ab4bade010540e3b` |

**Run identity.**
- Spark's `EffectiveConfig.canonicalJson` (`SparkJobSettings.scala:263`) does not include `models.*`.
- `RunScopeConfigContractSpec:230` asserts this.
- So the new keys change no run ID, `configDigest` or `summaryConfigDigest`.

**JVMs.** Only the two pre-existing `java.exe` processes are running.

## Results (summary)

**Keys.** All three are `required = true`, like `embedding_model_id`, and are `null` placeholders in `reference-v1.yaml`. `config_version` stays 1.

| Key | Env var | Value |
|---|---|---|
| `models.embedding_model_version` | `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION` | string |
| `models.embedding_dimension` | `SCHOLARCHAIN_EMBEDDING_DIMENSION` | ASCII integer in 1..4096 (`ConfigContract.MaxEmbeddingDimension`) |
| `models.embedding_distance_metric` | `SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC` | `cosine` or `euclidean`, case-sensitive |

**Types.**
- `scholarchain.core.model.EmbeddingDistanceMetric`, with cases `Cosine` and `Euclidean`.
- `scholarchain.core.config.EmbeddingModelSettings(modelId, modelVersion, dimension, distanceMetric)`.
- The reader `Settings.embedding(v)`.

**Compatibility.**
- `ModelSettings` and `Settings.models` are unchanged.
- Only callers of `Settings.embedding` need all four fields.

**Tests.**
- The final run was `core/scalafmtCheck core/Test/scalafmtCheck "core/testOnly scholarchain.core.*" Test/compile`. It exited 0 and was not piped.
- core has 345 tests, 0 failed. `EmbeddingIdentitySpec` adds 15.
- `Test/compile` succeeded across the build.
- An earlier run was piped through `tail`, so it has no exit code. It was superseded by the final run.

**Probes.** Each production file was mutated, the targeted tests failed, and the file was restored to an identical sha256. The two probes ran together: 3 failed, 21 passed.

| Probe | Mutation |
|---|---|
| 1 | The dimension bound relaxed |
| 2 | `Dot` added to the metric enum |

**Manual action for later phases.** Deployments that use S3 Vectors set the three env vars. infra-engineer and the documentation owners should add them to their environment templates.
