# Pipeline input template (`scripts/pipeline-input-template.json`)

Owner: infra-engineer (phase-12 D-03 item 6). Read by `scripts/run-bounded-pipeline.sh prepare
--input-template scripts/pipeline-input-template.json`. The template only ASSEMBLES arguments that
the stage owners' code defines. Each argument below names the file and line it was derived from, so
each stage owner can check its part. Nothing here is a tuning decision: every decided value is a
`--param`, supplied by the stage owner or the human, shown in the printed input and covered by the
approved bundle checksum.

`prepare` refuses to build the input while any `{{NAME}}` has no value. As committed, the template is
therefore not runnable: the `--param` values (section "Parameters") and the loader commands (section
"Loaders: BLOCKED-ON storage-engineer") are still open.

Built-in placeholders (filled by the script): `ENV COMMIT SNAPSHOT SCOPE CONFIG_VERSION
PIPELINE_RUN_ID APPROVED_INSTANCES JAR_PREFIX HADOOP_JAR ENTITY_RESOLUTION_JAR SPARK_JAR`, and from the
deployed outputs file `RAW_BUCKET CURATED_BUCKET ARTIFACT_BUCKET`.

## Execution input shape (Step Functions)

| Key | Used by | Source |
|---|---|---|
| `runId` | recorded only (the orchestration id, not the core run ID) | `infra/terraform/modules/pipeline/main.tf:13-18` |
| `hadoop.args` | EMR step `HadoopStep`, Jar `command-runner.jar`, `Args.$ = $.hadoop.args` | `modules/pipeline/main.tf:160-162` |
| `spark.args` | EMR step `SparkStep`, same form | `modules/pipeline/main.tf:180-182` |
| `loaders.{graph,run,vector}.command` | ECS `runTask.sync` container override `Command.$ = $.loaders.<n>.command` | `modules/pipeline/main.tf:71-75` |

## Hadoop (`hadoop.args`) - owner: hadoop-engineer

Form: `command-runner.jar hadoop-jar <jar> <main class> -D key=value ... [stage ...]`.

| Argument | Derived from |
|---|---|
| `hadoop-jar`, `{{HADOOP_JAR}}`, `scholarchain.hadoop.HadoopPipeline` | `modules/hadoop/src/main/scala/scholarchain/hadoop/HadoopPipeline.scala:137` (`hadoop jar scholarchain-hadoop.jar scholarchain.hadoop.HadoopPipeline -D key=value ... [stage ...]`); the jar is the SHA-versioned `scholarchain-hadoop-*.jar` of `scripts/package.sh` (`package.sh:168-180`) |
| `-D key=value` (generic options before the stage names) | `HadoopPipeline.scala:137-143` (`ToolRunner.run`, `HadoopPipelineTool`); `modules/hadoop/README.md:138` ("Settings", `-D`) |
| `scholarchain.hadoop.run-id` = `{{HADOOP_RUN_ID}}` | `Settings.scala:17`, required by `CommonSettings.read` (`Settings.scala:117-122`), a core run ID (`SettingsReader.runId`, `Settings.scala:90-93`) |
| `scholarchain.hadoop.output-root` = `s3://{{CURATED_BUCKET}}/curated/env={{ENV}}/scope={{SCOPE}}/` | `Settings.scala:18`; layout `<output-root>/run=<id>/<job>` (`common/JobSupport.scala:69,79`); the prefix is the one the EMR instance role may write and delete: `infra/terraform/modules/emr/main.tf:216-246`; contract 3.3 (`docs/integration-contract.md:100`) |
| `scholarchain.hadoop.snapshot.dblp` = `{{SNAPSHOT}}` | `Settings.scala:19` (`snapshot(ds)` with `SourceType.wire`, `core/model/Enums.scala:34` = `dblp`); only the datasets with an input need one (`README.md:142`) |
| `scholarchain.hadoop.input.dblp-xml` = `{{HADOOP_DBLP_INPUT_URI}}` | `Settings.scala:21` (`input(kind)`), kinds in `README.md:145`. Only DBLP is wired (the bounded sample); the other source kinds are optional |
| `scholarchain.hadoop.intermediate-codec` | `Settings.scala:22`, required (`Settings.scala:121`) |
| `scholarchain.hadoop.reducers.<job>` for the six jobs | `Settings.scala:20`; job names `common/EntityReducer.scala:287-292`; `README.md:143` ("six jobs") |
| `scholarchain.hadoop.dblp.record-elements`, `.selected-types`, `.max-record-bytes`, `.max-prologue-bytes` | `Settings.scala:23-26`; `README.md:148-151` |
| `scholarchain.hadoop.pairs.max-team-size`, `blocking.max-block-size`, `blocking.key-families`, `identifiers.max-group-size` | `Settings.scala:28-31`; `README.md:153-156` |
| stages `dblp-extract identifier-keys blocking match-candidates team-pairs` | `HadoopPipeline.scala:32-39` (stage names), `:137-138` (with no stage names all six run). `source-normalize` is left out: it needs at least one source input other than DBLP (`README.md:145`) |

Open (hadoop-engineer or the human): no value is defaulted in code (`Settings.scala:9-13`), so all of
the `HADOOP_*` parameters below are decisions. The test values in
`modules/hadoop/src/test/scala/scholarchain/hadoop/testkit/PipelineFixture.scala:45-76` are fixtures
for the synthetic sample, not recommendations for a bounded AWS run.

## Spark (`spark.args`) - owner: spark-engineer

| Argument | Derived from |
|---|---|
| `spark-submit --class scholarchain.spark.SparkAnalytics <jar> --settings <uri>` | `modules/spark/src/main/scala/scholarchain/spark/SparkAnalytics.scala:35-36`; `modules/spark/README.md:10-11`; the `--settings` pair is parsed at `SparkAnalytics.scala:53` |
| `{{SPARK_JAR}}` | the SHA-versioned `scholarchain-spark*.jar` of `scripts/package.sh` |
| `--deploy-mode cluster` | `modules/pipeline/main.tf:13-18` (input shape example: `"spark-submit", "--deploy-mode", "cluster", ...`) |
| `--conf spark.yarn.appMasterEnv.SCHOLARCHAIN_RUN_SCOPE={{SCOPE}}` | core configuration comes from the driver's environment (`SparkAnalytics.scala:38-40`, `ConfigLoader.loadFromSystem()` at `:59`); `run.scope` is a core key (`README.md:20-25`); the environment name is `SCHOLARCHAIN_RUN_SCOPE` (`infra/terraform/modules/stack/main.tf:35`); in cluster mode the driver is the application master. The scope is also fixed to `bounded` by `prepare` |
| `{{SPARK_SETTINGS_URI}}` | a `spark-job-settings-v2` JSON file (`config/SparkJobSettings.scala:111-134`, `Version` at `:137`); readable by the EMR role under `runs/env=<env>/scope=<scope>/` (`modules/emr/main.tf:223-231`) |

Open (spark-engineer, then the human):
1. The settings FILE must exist in S3 before `start`. No script publishes it (`prepare` and `start`
   make no S3 write by design). Its inputs, `outputRoot`, `checkpointDir` and every limit are
   spark-engineer and human decisions. Constraints from the infrastructure, for the owner:
   the EMR role may write `curated/env=<env>/*` and `graph/env=<env>/scope=<scope>/*`, may write
   `runs/env=<env>/scope=<scope>/*` and `logs/env=<env>/scope=<scope>/emr/*`, and may delete only under
   `curated/env=<env>/*`, `graph/env=<env>/scope=<scope>/*` and `logs/env=<env>/scope=<scope>/*`
   (`modules/emr/main.tf:216-246`; the boundary matches, `bootstrap/main.tf` `S3DelOut`). The checkpoint
   directory is deleted after a COMPLETE run (`SparkAnalytics.scala:199`), so a writable AND deletable
   location is `s3://<artifact bucket>/logs/env=<env>/scope=<scope>/emr/checkpoints/`.
2. `erDecisions` must be non-empty (`SparkJobSettings.scala:29-30`), and the entity-resolution
   `decisions.jsonl` is produced by the ER command-line tools (`modules/entity-resolution/.../cli/ErCli.scala:25-31`,
   local `java.nio.file` paths), which are NOT a step of the state machine. The bounded pipeline
   therefore cannot run Spark end to end until someone supplies the ER output at an S3 path named in
   the settings file. Decision needed: entity-resolution-engineer and the human.
3. `ENTITY_RESOLUTION_JAR` is a built-in placeholder but no step uses it.

## Loaders: BLOCKED-ON storage-engineer

| Argument | Derived from |
|---|---|
| `loaders.graph/run/vector.command` = `{{LOADER_*_COMMAND_JSON}}` | The task definitions take the container `command` from the execution input (`infra/terraform/modules/ecs/main.tf:323-326,373`). The image entrypoint is `java ... -jar /app/app.jar` (`docker/services/Dockerfile:26`), so the command is the arguments of the services jar. The only `main` in the services jar is the REST service (`modules/services/src/main/scala/scholarchain/services/Main.scala:17`), and `modules/storage/**` has no `def main` and no loader entry point. |

No loader command line exists in the repository, so none can be derived. The three
`LOADER_*_COMMAND_JSON` parameters are JSON arrays of strings (`--param
'LOADER_GRAPH_COMMAND_JSON=["a","b"]'`) to be defined by storage-engineer once the loader entry
points exist. The loader task also receives `SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN`
(`infra/terraform/modules/stack/main.tf`, loader environment).

## Parameters (`--param NAME=VALUE`)

| Name | Meaning | Decided by |
|---|---|---|
| `HADOOP_RUN_ID` | core run ID of the Hadoop run (`run:v1:...`) | dataset-engineer / human (run manifest of the inputs) |
| `HADOOP_DBLP_INPUT_URI` | S3 URI of the DBLP XML input (raw bucket) | dataset-engineer / human |
| `HADOOP_INTERMEDIATE_CODEC` | map-output compression codec class | hadoop-engineer |
| `HADOOP_REDUCERS` | reducer count for all six jobs | hadoop-engineer (bounded by the approved cluster) |
| `HADOOP_DBLP_RECORD_ELEMENTS` | comma list of record element names | hadoop-engineer |
| `HADOOP_DBLP_SELECTED_TYPES` | comma list of record types | hadoop-engineer |
| `HADOOP_DBLP_MAX_RECORD_BYTES`, `HADOOP_DBLP_MAX_PROLOGUE_BYTES` | reader bounds | hadoop-engineer |
| `HADOOP_MAX_TEAM_SIZE`, `HADOOP_MAX_BLOCK_SIZE`, `HADOOP_MAX_IDENTIFIER_GROUP_SIZE` | oversize bounds | hadoop-engineer |
| `HADOOP_BLOCKING_KEY_FAMILIES` | comma list of blocking families | hadoop-engineer |
| `SPARK_SETTINGS_URI` | S3 URI of the `spark-job-settings-v2` file | spark-engineer / human |
| `LOADER_GRAPH_COMMAND_JSON`, `LOADER_RUN_COMMAND_JSON`, `LOADER_VECTOR_COMMAND_JSON` | loader container commands | storage-engineer |

A value uses only `A-Z a-z 0-9 . _ : / = , + @ -` (no quote, brace, space, backslash). The cluster
size is not a parameter: it comes from Terraform (`emr_max_total_instances`, default 5 with
`emr_max_vcpus` 20, under the approved 64 vCPU quota; the fallback for a 16 vCPU quota is 4 instances
and 16 vCPUs, by variables only), and `prepare` and `start` require `--approved-instances` to equal the
deployed value.
