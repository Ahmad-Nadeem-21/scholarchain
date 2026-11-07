# Agent report 05: spark-engineer, 13-F1 (smoke fixture)

Archived by the orchestrator from the agent's final report (2026-11-06). Condensed. Only `modules/spark/src/test/**` changed. No AWS call.

**STATUS:** COMPLETE (spark scope).

## Delivered
- A test-scope generator (`SmokeFixture.scala`, `SmokeFixtureGenerator.scala`) runs the real `SparkAnalytics.run` (identity through export, load manifests and `_RUN_SUCCESS`) on a tiny synthetic graph. The entity-resolution decisions are fixture input inside the test tree.
- `SmokeFixtureSpec`, 7 tests:
  - drift (logical for Parquet, which is not byte-stable; expression IDs masked in the plan files; `stageMetrics` ignored; byte-for-byte for everything else);
  - SHA256SUMS and README integrity;
  - size, scope and no machine paths;
  - known-graph metrics and paths;
  - summaries;
  - provenance on all 36 tables;
  - retarget.
- `modules/spark/src/test/resources/smoke-fixture/`: README.md, SHA256SUMS and `run=run_v1_cc61ff46fbb1725c1387a76863150b2d/` (100 files, 53 Parquet files in 36 tables, 462,702 bytes).
- Synthetic data only: "... Testfixture" names and "smoke" record IDs; no license applies; `datasets/samples` was not used.

## Values for the human (also in the fixture README)
| Item | Value |
|---|---|
| `snapshot_label` | `smoke-fixture-1` |
| Run ID | `run:v1:cc61ff46fbb1725c1387a76863150b2d` |
| Run scope | `bounded` |
| `SCHOLARCHAIN_GRAPH_WINDOWS` | `2020-2021,2022-2023` |
| `SCHOLARCHAIN_GRAPH_POLICY_VERSION` | `graph-policy-smoke-v1` |
| `SCHOLARCHAIN_IDENTITY_POLICY_VERSION` | `identity-policy-smoke-v1` |
| `SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH` | `3` |
| Metric version / load manifest version | `metrics-smoke-v1` / `spark-load-manifest-v3` |
| Smoke question | "Who are the coauthors of Alma Testfixture and which joint publications support that?" |

## Placeholder S3 root (important)
- The committed manifests name `s3://scholarchain-smoke-fixture/smoke/run=...`. The loaders require `outputRoot` to equal the read location, so a retargeted copy is needed before upload. Only the text files change:
  - `SMOKE_FIXTURE_S3_ROOT=s3://BUCKET/PREFIX SMOKE_FIXTURE_OUT_DIR=<new empty dir> sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"`
  - then upload that copy's `run=...` directory to `s3://BUCKET/PREFIX/`.
- The regeneration command is `SMOKE_FIXTURE_WRITE=1 sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"`.

## Results
- `sparkAnalytics/test`: 106 passed, 0 failed, including the 7 new tests.
- scalafmt passes for main and test.
- Full `sbt check` not run.

## Risks
- **Size:** 462,702 bytes, over the ~200 KB target, because each tiny Parquet file carries a schema footer. The test guard is 600 KB. Getting smaller needs a production export change (human).
- **Time:** the drift test adds about 2.5 minutes to `sbt check`.
- **Lock:** the sbt lock was held for hours by another agent's `sbt check`. Nothing was removed.
