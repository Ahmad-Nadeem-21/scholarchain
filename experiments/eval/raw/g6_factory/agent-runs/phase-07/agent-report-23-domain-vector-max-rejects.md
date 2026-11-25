# Phase 7 D-40 item 1: domain-engineer report, the vector max-reject config key

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-28)

**Scope.** `find .` for files newer than `decisions.md` (D-40), with the usual paths pruned. It lists exactly the 4 files below, all under `modules/core/`.

**Checksums.** All 4 match:

| File | sha256 |
|---|---|
| `src/main/scala/scholarchain/core/config/Config.scala` | `7e1fb1694108ca049ffad567a5386a474037e40c210293291c91a23340028e92` |
| `src/main/resources/scholarchain/config/reference-v1.yaml` | `92238ac75cd60f5fee95ec8301712c7366b4209fdeaebaa7dcf1a67010bb2233` |
| `src/test/scala/scholarchain/core/ConfigHygieneSpec.scala` | `e766ca1941a3ca47ebf698b52faf9105562f7245b661c0159ca80faab4ae8cd5` |
| `src/test/scala/scholarchain/core/VectorMaxRejectsSpec.scala` (new, 8 tests) | `2ff31f2d34c1b411227a4f7eb32df61b8f58f13afd905260b7230e5aa3213749` |

**JVMs.** Only the two pre-existing `java.exe` processes are running.

## Results (summary)

**The key.**
- `storage.vector_max_rejects`, env `SCHOLARCHAIN_VECTOR_MAX_REJECTS`.
- Reference default 0, which fails closed.
- Accepts [0, 100] as ASCII digits only. The cap is `ConfigContract.MaxVectorRejectsCeiling = 100`, which mirrors storage's `MaxDecodeRejects` by value.
- A comment says the real threshold is the human's Phase 14 decision.

**Type and reader.** `VectorLoadSettings(maxRejects: Int)` and `Settings.vectorLoad(v)`. `Settings.storage` is unchanged.

**Version.** `config_version` stays 1.

**Run identity.**
- Read-only check of `SparkJobSettings.scala`: `EffectiveConfig.canonicalJson` builds `core` from an explicit list of keys plus `run.scope`. It contains no `storage.*` key.
- So run IDs are unchanged.

**Tests.**
- The final run was `core/testOnly scholarchain.core.*`, both scalafmt checks and `Test/compile` across the build. It exited 0 with 353 passed and 0 failed.
- The first run failed in `ConfigHygieneSpec` until the new reader was added to its section list, the same convention used when the embedding keys were added.

**Probe.** The bound in `nonNegInt` was relaxed to `max + 1`. The test then accepted 101 and failed. After restore, `Config.scala`'s sha256 is identical.

**Risk.** The cap of 100 and storage's `MaxDecodeRejects` must change together, because core cannot depend on storage.
