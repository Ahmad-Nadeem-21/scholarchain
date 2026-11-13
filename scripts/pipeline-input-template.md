# Pipeline input template (`scripts/pipeline-input-template.json`)

Owner: infra-engineer. Read by `scripts/run-bounded-pipeline.sh prepare --input-template
scripts/pipeline-input-template.json`. The template only ASSEMBLES arguments that the stage owners' code
defines; every decided value is a `--param` (shown in the printed input and covered by the approved
bundle checksum). FIXTURE: nothing here has run on AWS.

`prepare` refuses to build the input while any `{{NAME}}` has no value, so the template is runnable only
with the parameters below.

## Execution input shape (Step Functions, `modules/pipeline`)

```
{ "runId", "loaderSize",
  "sizes": [ { "label", "hadoop": {jar, mainClass, args}, "er": {args}, "spark": {args} }, ... ],
  "graphRun": { "bucket", "pointerKey" },
  "loaders": { "graph": { "environment": [ {Name, Value}, ... ] } } }
```

- `sizes[]` is built by `prepare` from the lines between `{{#SIZES}}` and `{{/SIZES}}`, once per
  `--size LABEL=RUN_ID` (1 to 5, run in the given order). The state machine runs them in a Map state
  (`RunSizes`, MaxConcurrency 1): Hadoop, then entity resolution, then Spark, for each size, all on ONE
  cluster. Any failure terminates the cluster.
- The loaders run ONCE, for `--loader-size LABEL` (default: the last, the largest). They have no command in
  the input: after the cluster is terminated the state machine reads the Spark RUN POINTER of that size
  (`graphRun.pointerKey` = `graph/env=<env>/scope=<scope>/size=<loader size>/_pointers/scope=<scope>/
  snapshot=<snapshot>/attempt=<n>.json` in the curated bucket; S3 GetObject through the Step Functions SDK
  integration, then `States.StringToJson`), requires `pointerVersion` `spark-run-pointer-v1` and `status`
  COMPLETE or ALREADY_COMPLETE (missing pointer: `NoRunPointer`; anything else: `RunNotComplete`; nothing is
  loaded), and passes the pointer's `outputDir` as `--output-root` (the run loader adds `--with-summary-texts`).
  The Spark run id hashes the input contents, so it cannot be known at `prepare`; the pointer path is fixed by the
  settings rendered here (`writeRunPointer` true, a per-size `outputRoot`, the snapshot and `SPARK_ATTEMPT`).
  A rerun with the same snapshot and scope needs a new attempt (`--param SPARK_ATTEMPT=2`) so that both
  pointers survive. UNVERIFIED: that the loaders accept `outputDir` without a trailing slash.
- Graph loader tuning travels as container environment (`SCHOLARCHAIN_STORAGE_GRAPH_LOAD_*`, read by the
  loader's `ConfigLoader`): `GRAPH_RECORDS_PER_JOB` (1000 to 1000000, default 100000), `GRAPH_ROWS_PER_FILE`
  (1000 to 1000000), `GRAPH_LOADER_PARALLELISM` (LOW|MEDIUM|HIGH), `GRAPH_INVENTORY` (auto|full|lazy),
  `GRAPH_VERIFY_BATCHES` (default true), `GRAPH_LOAD_SCOPE` (default full; `reduced` needs
  `GRAPH_REDUCED_WINDOW=YYYY-YYYY`, first year not after the second). Bounds and words are those of
  `GraphLoadContract` in core; a parameter without a default is left out and the loader's own default applies.
- Cost guard: `--approved-cost-usd` at most 5.00; `--approved-instances` 1 to 5 and equal to the deployed maximum.

## Hadoop (`sizes[].hadoop`) - owner: hadoop-engineer

A custom-JAR step: `Jar` = the SHA-versioned `scholarchain-hadoop-*.jar`, `MainClass`
`scholarchain.hadoop.HadoopPipeline`, `Args` = `-D key=value ...` then the stage names
`dblp-extract source-normalize identifier-keys blocking match-candidates team-pairs`
(`HadoopPipeline.scala`: `Stages`, `ToolRunner`). The `-D` keys are `Settings.scala` / `modules/hadoop/README.md`:
`run-id` (= the size's run id), `output-root` (`s3://<curated>/curated/env=<env>/scope=<scope>/`), `snapshot.<ds>`,
`input.dblp-xml`, `dblp.dtd-path`, `input.openalex-works`, `input.openalex-authors`, `input.crossref-works`,
`input.orcid-records`, `intermediate-codec`, `reducers.<job>`, `dblp.*`, `pairs.max-team-size`,
`blocking.*`, `identifiers.max-group-size`. The `HADOOP_*` values are hadoop-engineer / human decisions
(the test values in `PipelineFixture.scala` are not recommendations).

## Entity resolution (`sizes[].er`)

A `command-runner.jar` step: `bash -c 'd=$(mktemp -d) && aws s3 cp "$1" "$d/er-step.sh" && exec bash
"$d/er-step.sh" "${@:2}"' _ <script uri> <9 arguments>`. The script (`modules/emr/files/er-step.sh`,
uploaded by Terraform to `<emr_code_prefix_uri>step/er-step.sh`) validates its nine arguments, copies the Hadoop
outputs of the run (`dblp-extract/works`, `source-normalize/works`, `source-normalize/profiles`,
`match-candidates/match-candidates`), runs `scholarchain.er.cli.ResolveCli` (deterministic policy `ER_POLICY`,
no model client) and writes `entity-resolution/{decisions,errors}.jsonl` and `summary.json` beside them.
Parameters: `ER_DECIDED_AT` (`2026-11-14T00:00:00Z`), `ER_POLICY` (`er-policy-v2`).

## Spark (`sizes[].spark`) - owner: spark-engineer

`spark-submit --deploy-mode cluster --class scholarchain.spark.SparkAnalytics <jar> --settings
<emr_code_prefix_uri>settings/<pipeline run id>/<label>.json`, with `SCHOLARCHAIN_RUN_SCOPE` in the
application master environment.

The settings files are RENDERED by `prepare` from the committed `scripts/spark-settings-template.json`, one per
size, into `<prepared dir>/spark-settings/<label>.json`, and bound into the approved bundle
(`spark_settings=<label> <sha256>`). `start` copies them privately, re-hashes them against the bundle and
uploads them with `s3api put-object --if-none-match '*'` to the URI above BEFORE `StartExecution`; an object
that is already there with the same sha256 (a retried `start`) is accepted as uploaded, a different one is
refused, nothing is overwritten. `erDecisions` = the size's `entity-resolution/decisions.jsonl`;
`outputRoot` = `s3://<curated>/graph/env=<env>/scope=<scope>/size=<label>/`; `checkpointDir` under
`logs/env=<env>/scope=<scope>/emr/checkpoints/<label>/` (the only deletable, writable log prefix).
PROPOSED template literals for spark-engineer / the human to review: `shufflePartitions` 24, `metricVersion`
metrics-v1, iteration limits, sampling, `pathQueries` empty, `venues`/`institutions`/`topics` empty (edit the
committed file to include them). Optional fields are `--param`s with these defaults, the same for every size:
`SPARK_CAP_PAPER` 4000, `SPARK_CAP_RESEARCHER_PROFILE` 3500, `SPARK_CAP_COMMUNITY` 1500, `SPARK_CAP_TOPIC` 1000,
`SPARK_CAP_COLLABORATION_PATH` 1000, `SPARK_KNOWN_NEIGHBOURS` 10, `SPARK_EXPORT_MAX_RECORDS` 50000,
`SPARK_PART_TARGET_BYTES` 16777216, `SPARK_PART_HARD_BYTES` 67108864; `emitRunStats` is true.
`SparkJobSettings` has `allowUnknownKeys(false)`: build the jar (package.sh, same commit) from sources that know
these keys before the files are used.
After a successful run `start` copies `run/run-stats.json` and `run/known-neighbours.json` of each run
directory found under the `--output-prefix` listing (give one prefix per size,
`s3://<curated>/graph/env=<env>/scope=<scope>/size=<label>/`) to `<prepared dir>/run-files/run=<id>/`;
`archive-evidence.sh` keeps them.

## Raw layout (`datasets/RUNBOOK-phase15.md` section 6; read here, not defined)

The labels are the dataset size directories `n10000`, `n30000`, `n100000` (or `full`).
- `RAW_SUBSET_PREFIX` = `s3://<raw>/subset/dblp/snapshot_date=<D>/subset_rule=dblp-subset-v1/`. The Hadoop input
  is the single file `<RAW_SUBSET_PREFIX>size=<label>/dblp-subset.xml.gz`, not the `size=` prefix, which also holds
  keys.txt, dois.txt, orcids.txt and counts.json (to be confirmed by dataset-engineer / hadoop-engineer).
- `RAW_DBLP_PREFIX` = `s3://<raw>/raw/dblp/snapshot_date=<D>/` (holds `dblp.dtd`).
- `ENRICH_OPENALEX_PREFIX`, `ENRICH_CROSSREF_PREFIX`, `ENRICH_ORCID_PREFIX` =
  `s3://<raw>/subset/<ds>/snapshot_date=<E>/subset_rule=<ds>-subset-v1/` with `openalex-works.jsonl.gz`,
  `openalex-authors.jsonl.gz`, `crossref-works.jsonl.gz`, `orcid-records.jsonl.gz`. Semantic Scholar is dropped.
- `SNAPSHOT_OPENALEX`, `SNAPSHOT_CROSSREF`, `SNAPSHOT_ORCID` (the fetch dates).

## Parameters (`--param NAME=VALUE`)

A value uses only `A-Z a-z 0-9 . _ : / = , + @ -`. The built-in placeholders (filled by the script) are
`ENV COMMIT SNAPSHOT SCOPE CONFIG_VERSION PIPELINE_RUN_ID APPROVED_INSTANCES JAR_PREFIX HADOOP_JAR
ENTITY_RESOLUTION_JAR SPARK_JAR REGION EMR_CODE_PREFIX_URI LOADER_SIZE SIZE SIZE_RUN_ID SIZE_RUN_SEGMENT SIZE_COMMA
GRAPH_ENV_JSON` and, from the deployed outputs file, `RAW_BUCKET CURATED_BUCKET ARTIFACT_BUCKET`.

| Name | Meaning | Decided by |
|---|---|---|
| `RAW_SUBSET_PREFIX`, `RAW_DBLP_PREFIX`, `ENRICH_*_PREFIX`, `SNAPSHOT_OPENALEX/CROSSREF/ORCID` | raw layout above | dataset-engineer / human |
| `HADOOP_INTERMEDIATE_CODEC`, `HADOOP_REDUCERS`, `HADOOP_DBLP_RECORD_ELEMENTS`, `HADOOP_DBLP_SELECTED_TYPES`, `HADOOP_DBLP_MAX_RECORD_BYTES`, `HADOOP_DBLP_MAX_PROLOGUE_BYTES`, `HADOOP_MAX_TEAM_SIZE`, `HADOOP_MAX_BLOCK_SIZE`, `HADOOP_MAX_IDENTIFIER_GROUP_SIZE`, `HADOOP_BLOCKING_KEY_FAMILIES` | Hadoop job settings | hadoop-engineer |
| `ER_DECIDED_AT`, `ER_POLICY` | entity-resolution run stamp and policy | entity-resolution-engineer / human |
| `SPARK_*` (above, incl. `SPARK_ATTEMPT`, default 1), `GRAPH_*` (above) | optional Spark fields, Spark attempt, graph loader tuning | spark-engineer, storage-engineer / human |
| `--size LABEL=RUN_ID`, `--loader-size LABEL` | datasets to run, the one to load | human |

The cluster size is not a parameter: it comes from Terraform (`emr_max_total_instances`, default 5 with
`emr_max_vcpus` 20), and `prepare` and `start` require `--approved-instances` to equal the deployed value.
