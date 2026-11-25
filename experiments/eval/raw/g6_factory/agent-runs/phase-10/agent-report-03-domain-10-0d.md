# Agent report 03: domain-engineer, 10-0d services config and runtime views

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON human. The full `sbt check` is the human's gate. Core is green.
- **FILES CREATED:**
  - `modules/core/src/main/scala/scholarchain/core/config/ServicesConfig.scala` (sha256 `dfc1d648…`)
  - `modules/core/src/test/scala/scholarchain/core/ServicesConfigSpec.scala` (sha256 `d55ffba6…`)
- **FILES MODIFIED:**
  - `Config.scala` (`1df111db…`): additive keys, `rangedInt`, and the `private[config]` visibility tightening.
  - `reference-v1.yaml` (`afb6a93a…`): a `services:` section and three null `stores:` keys.
  - `ConfigHygieneSpec.scala` (`dc859a8c…`).
- **TEST RESULTS:** `sbt -batch core/test core/scalafmtCheck core/Test/scalafmtCheck` gave 463 succeeded, 0 failed (18 of them are the new `ServicesConfigSpec`), and three `[success]` lines. All files have 0 CR bytes and LF endings.
- **Compile across the build (Metals):**
  - spark, hadoop and ER test compiles pass.
  - storage fails on storage-engineer's in-progress edits (`QuerySession.scala` L253) and on "Not found: software" in `BedrockLlmPort.scala` and `SdkConverseClient.scala`.
  - rag and services fail only because storage does.
  - The sbt `Test/compile` across the build did not run, because the lock was held by others.
- **Invariants:**
  - The legacy 53-key table is pinned by sha256 `af024236…`.
  - The batch typed settings and their digest are identical with and without every new env var.
  - `config_version` stays 1.
  - No public type changed; there are additions only.
- **New entry points:**
  - `ServicesConfig.fromSystem()`, `load(...)` and `from(values)`;
  - `RuntimeProfile` (Services, SparkJob, Hadoop, EntityResolution, EmbeddingWorker), with `validate(profile, values)` and `validateFromSystem`;
  - `ProfileSettings`.
- **Keys:**
  - The C-9 keys:
    - `stores.neptune_reader_role_arn`
    - `stores.neptune_writer_role_arn` (refused in the Services view)
    - `stores.embedding_queue_url`
    - `services.api_auth_secret_arn`
    - `services.http_port` (8080)
  - `services.auth_mode` is a closed enum with the single value `bearer_api_key`.
  - Fourteen ranged integer keys (timeouts, concurrency 64, async 4 workers and a queue of 32, sync wait 5000 ms, graph page 25 and 100, refresh 60 s, retries 3 at 200-2000 ms, breaker 5 and 30 s). Their defaults are proposals for the human.
- **Open items:**
  - `MaxGraphPage = 100` mirrors storage `MaxResults`, and a test under `tests/**` should pin that equality (test-engineer).
  - The contract's "Req" column should say "required per profile".
  - No module adopts `RuntimeProfile` yet.
