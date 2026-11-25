# Agent report 01: domain-engineer, 13-D1 (`stores.embedding_dlq_url`)

Archived by the orchestrator from the agent's final report (2026-11-05). Condensed.

**STATUS:** COMPLETE. Code review pending.

## Change
- New optional key `stores.embedding_dlq_url`, environment variable `SCHOLARCHAIN_EMBEDDING_DLQ_URL`, reference default null, `required=false`. It uses the same SQS URL check as `stores.embedding_queue_url`.
- `reference-v1.yaml:45`; `Config.scala:180` (`ConfigContract.Phase13Keys`) and `:568-573` (Key entry, last in `keys`).
- `ServicesConfig.scala:347-353` strict reader `ProfileSettings.embeddingDlqUrl`; `:355-371` `optionalEmbeddingDlqUrl` (unset gives None; a set value must pass the check; no echo); `:285` the embedding-worker profile validates it when set.
- The services profile neither reads nor refuses it (a queue URL carries no credential, unlike the Neptune writer and bulk-load ARNs).
- `config_version` stays 1 (additive).

## Tests
- Tests: 3 new in `ServicesConfigSpec`, 2 pins updated there, and the readers added to the section lists in `ConfigHygieneSpec` and `ConfigNoEchoSpec`.
- `core/test`: 494 passed, 0 failed. `core/scalafmtCheck` and `core/Test/scalafmtCheck` pass.
- `crossModuleTests/testOnly scholarchain.tests.contracts.*`: 214 passed, 0 failed. The first filter, `contracts.*`, matched nothing, because the package is `scholarchain.tests.contracts`.
- Full `sbt check` not run (phase rule).

## Follow-ups
- storage-engineer: adopt `ProfileSettings.embeddingDlqUrl` for the depth check.
- infra-engineer: the worker env var (in 13-I1).
- documentation-engineer: contract v3 text.

**Orchestrator check:** `git status` shows only `modules/core/**` files for this order.
