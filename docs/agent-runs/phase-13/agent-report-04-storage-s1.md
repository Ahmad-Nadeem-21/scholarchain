# Agent report 04: storage-engineer, 13-S1 (loader entry points)

Archived by the orchestrator from the agent's final report (2026-11-06). Condensed. No AWS call.

**STATUS:** BLOCKED-ON. The entry points and the bulk-load wiring are done; a live load of graph and vector is blocked.

## Delivered (modules/storage/** only)
- Package `scholarchain.storage.cli`: `GraphLoaderMain`, `RunLoaderMain`, `VectorLoaderMain`, `LoaderCommon`, `AwsLoaderAdapters`, plus the README section "Loader entry points".
- The graph loader passes `stores.neptune_bulk_load_role_arn` to `NeptuneAdapters.loader`.
- **Exit codes:** 0 ok or unchanged rerun; 2 config (keys only); 3 usage; 4 adapters; 5 refused; 6 transient outlasted the bound; 7 stale pointer; 8 no Parquet reader; 9 unexpected; 10 loaded but RunLedger not written.
- **Tests:** 47 new, fake-backed, including `SmokeFixtureLoadSpec`. The four real fixture manifests parse, and `RunLoaderMain` loads the run record and reruns with 0 writes.

## Results
- storage 1459 passed, 0 failed (1461 inside `sbt check`). scalafmt passes for main and test. `services/Compile/compile` succeeds; the fat jar was not built.
- `crossModuleTests/testOnly scholarchain.tests.contracts.*`: 214 passed, 0 failed.
- **`sbt -batch check` (run by the agent): FAILED** in `hadoop / Test / test`, `DblpEntitiesLexerSpec`, with `IOException: The ownership on the staging directory file:/tmp/hadoop/mapred/staging/konum.../.staging is not as expected. It is owned by local.` This is a local-job-runner `/tmp/hadoop` collision. It is not a storage defect, and the marker was not refreshed.

## Blockers
1. **No Parquet reader** (human decision; new dependency).
   - Spark writes only Parquet (`LoadManifest.scala:344`).
   - `graph`, `vector` and `run --with-summary-texts` exit 8.
   - Option (a): a Parquet dependency (`parquet-hadoop` with `LocalInputFile`, and `hadoop-client` moved from Provided to Compile for the services jar). The reader must re-add the `windowKey=` partition column and read every part file.
   - Option (b): spark-engineer also exports JSON-lines copies, and storage accepts `format: "json"` (a Spark export contract change).
2. **The ECS task definition cannot select the class.**
   - The image has `ENTRYPOINT ... -jar /app/app.jar` (`docker/services/Dockerfile:26`), and Terraform sets only `command` (`modules/ecs/main.tf:373`).
   - The loader task definitions need an `entryPoint` override: `["java", <JVM flags>, "-cp", "/app/app.jar", "<class>"]`, with the command `["--output-root", "s3://<curated>/graph/env=dev/scope=bounded/run=run_v1_<hex>"]`.
3. **IAM read gap** (escalation rule 3).
   - `run_loader` and `vector_loader` cannot read `load-manifests/*`, `run/*`, `_RUN_SUCCESS` or the tables under the Spark output root `graph/env=<env>/scope=<scope>/*` (`modules/iam/main.tf:363`, `:422-451`, `:505-510`).
   - Proposed: `s3:GetObject` and `s3:ListBucket` on that prefix for both roles.

## Notes
- **Load order:** `run --with-summary-texts`, then `graph`, then `vector`, one at a time per (env, scope). The script should refuse to start a loader while another is running.
- **Fixture:** `modules/spark/src/test/resources/smoke-fixture/run=run_v1_cc61ff46fbb1725c1387a76863150b2d/`. It must be uploaded so that the output root is exactly `s3://<curated>/graph/env=dev/scope=bounded/run=...`.
- **Open:**
  - core has no `RuntimeProfile.Loader`;
  - the per-call timeout comes from `runtime.stage_timeout_ms`;
  - the vector loader role reference is derived, as a record only (a core key is optional);
  - SQS and DLQ adoption is the follow-up;
  - there is no per-scope lease (C-12 rule, exit 7).
