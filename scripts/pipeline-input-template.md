# Pipeline input template (`scripts/pipeline-input-template.json`)

Owner: infra-engineer. Read by `scripts/run-bounded-pipeline.sh prepare --input-template
scripts/pipeline-input-template.json`. The template only ASSEMBLES arguments that the stage owners' code
defines; every decided value is a `--param` (shown in the printed input and covered by the approved
bundle checksum). FIXTURE: nothing here has run on AWS.

`prepare` refuses to build the input while any `{{NAME}}` has no value, so the template is runnable only
with the parameters below.

## Execution input shape (Step Functions, `modules/pipeline`)

```
{ "runId", "phase" ("emr" | "all"), "loaderSize",
  "sizes": [ { "label", "hadoop": {jar, args}, "er": {args}, "spark": {args} }, ... ],
  "graphRun": { "bucket", "pointerKey" },
  "loaders": { "graph": { "environment": [ {Name, Value}, ... ] } } }
```

The loaders input of `start-loaders` may add `"vector": { "onlyKeysUri": "s3://<curated>/graph/env=<env>/scope=<scope>/<path>.txt" }`
(`--vector-only-keys-uri`, the S1 priority list); the state machine then runs the vector loader with `--only-keys-file`.
The vector loader always gets `--max-requests-per-minute 55` and `--holdout-modulus 11` (Terraform variables of
`modules/pipeline`, Phase 15 D-07 item 4).

- `sizes[]` is built by `prepare` from the lines between `{{#SIZES}}` and `{{/SIZES}}`, once per
  `--size LABEL=RUN_ID` (1 to 5, run in the given order). The state machine runs TWO clusters one after the
  other in the same execution (Phase 15 D-03 item 11):
  1. cluster H (`emr-7.x`, Hadoop): `RunHadoopSizes`, a Map state (MaxConcurrency 1) that runs, for each size,
     the `hadoop` step then the `er` step; then `TerminateClusterH`;
  2. cluster S (`emr-spark-8.x`, Spark 4): `RunSparkSizes`, a Map state that runs the `spark` step for each
     size; then `TerminateClusterS`.
  Every size goes through cluster H first, then every size through cluster S, so each cluster starts once. A
  failure in either Map terminates that cluster and fails the execution; the other cluster is already gone (H)
  or not yet created (S). Each item carries all three step blocks; H reads `hadoop` and `er`, S reads `spark`.
  Cluster H is gone before Spark starts, so EVERY Hadoop and ER path in the input is an `s3://` URI
  (`output-root`, the inputs, the ER run and output URIs, the Spark `inputs` and `erDecisions`): nothing may use
  HDFS or a scheme-less path (the fixtures assert that no `hdfs:` and no scheme-less `output-root` appears).
  The jars: `{{HADOOP_JAR}}` and `{{ENTITY_RESOLUTION_JAR}}` are used on cluster H, `{{SPARK_JAR}}` on cluster S,
  all three under `<emr_code_prefix_uri>jars/<commit sha>/` (published by `package.sh`).
- The loaders run ONCE, for `--loader-size LABEL` (default: the last, the largest). They have no command in
  the input: after both clusters are terminated the state machine reads the Spark RUN POINTER of that size
  (`graphRun.pointerKey` = `graph/env=<env>/scope=<scope>/size=<loader size>/_pointers/scope=<scope>/
  snapshot=<snapshot>/attempt=<n>.json` in the curated bucket; S3 GetObject through the Step Functions SDK
  integration, then `States.StringToJson` in a one-branch Parallel state that has a Catch), requires
  `pointerVersion` `spark-run-pointer-v1`, `status` COMPLETE or ALREADY_COMPLETE and a string `outputDir`, and
  passes the pointer's `outputDir` as `--output-root` (the run loader adds `--with-summary-texts`). Failure causes
  (review 02 minor 1): an object that cannot be read gives `NoRunPointer`; a response without a string Body, a body
  that is not JSON, or a document without those fields, with other values, or with a non-string `outputDir` gives
  `RunNotComplete` (IsPresent / IsString guards in the Choice states). UNVERIFIED: that Step Functions reports a
  `States.StringToJson` failure inside the Parallel branch as a catchable error (States.IntrinsicFailure) and not as
  the uncatchable States.Runtime; if not, the execution fails with that runtime error instead (diagnostics only:
  both clusters are already terminated and no loader has started). Nothing is loaded in any of these cases.
  The Spark run id hashes the input contents, so it cannot be known at `prepare`; the pointer path is fixed by the
  settings rendered here (`writeRunPointer` true, a per-size `outputRoot`, the snapshot and `SPARK_ATTEMPT`).
  A rerun with the same snapshot and scope needs a new attempt (`--param SPARK_ATTEMPT=2`) so that both
  pointers survive. UNVERIFIED: that the loaders accept `outputDir` without a trailing slash.
- **Phases and the stop rule (D-03 item 9).** `prepare --phase emr` (the default) makes the input carry
  `"phase":"emr"`: `start` runs clusters H and S and ENDS at `EmrPhaseDone`, with no loaders. The human reads the
  EMR-phase cost and starts the loaders with `start-loaders --prepared-dir DIR --approved-bundle-sha256 SHA
  --emr-phase-cost-usd X --load-scope full|reduced [--reduced-window YYYY-YYYY]`, which sends a second input
  `{"runId","phase":"loaders","graphRun","loaders"}` (saved as `loaders-input-<N>.json`) to the same state machine; the
  execution then begins at `ReadRunPointer`. `--load-scope full` is refused when `X` is above USD 3.00 (the approved
  stop rule), and `start-loaders` is refused unless the prepared directory's own evidence shows the EMR phase of the same
  bundle SUCCEEDED; the state machine also refuses without a COMPLETE run pointer. `--phase all` keeps the single
  execution (EMR phase then loaders, scope fixed at prepare).
- **Canary.** The 10k size is the first item of both Map states. If it fails on cluster H (any Hadoop or ER step),
  the Map fails at once (`ToleratedFailureCount` 0), no later size is started, `TerminateClusterHAfterFailure` ends
  cluster H, and the execution fails; cluster S is never created.
- Graph loader tuning travels as container environment (`SCHOLARCHAIN_STORAGE_GRAPH_LOAD_*`, read by the
  loader's `ConfigLoader`): `GRAPH_RECORDS_PER_JOB` (1000 to 1000000, default 100000), `GRAPH_ROWS_PER_FILE`
  (1000 to 1000000), `GRAPH_LOADER_PARALLELISM` (LOW|MEDIUM|HIGH), `GRAPH_INVENTORY` (auto|full|lazy),
  `GRAPH_VERIFY_BATCHES` (default true), `GRAPH_LOAD_SCOPE` (default full; `reduced` needs
  `GRAPH_REDUCED_WINDOW=YYYY-YYYY`, first year not after the second). Bounds and words are those of
  `GraphLoadContract` in core; a parameter without a default is left out and the loader's own default applies.
- Cost guard: `--approved-cost-usd` at most 5.00; `--approved-instances` 1 to 5 and equal to the deployed maximum.

## Hadoop (`sizes[].hadoop`) - owner: hadoop-engineer

A custom-JAR step: `Jar` = the SHA-versioned `scholarchain-hadoop-*.jar`, NO `MainClass` (S2 incident
2026-11-21: the jar manifest declares `Main-Class: scholarchain.hadoop.HadoopPipeline`, so `hadoop jar` runs it and would
hand a MainClass to it as argv[0], where the `-D` options are then not parsed and everything reads as stage names;
`prepare` refuses a template that has a `mainClass`), `Args` = `-D key=value ...` then the stage names
`dblp-extract source-normalize identifier-keys blocking match-candidates team-pairs`
(`HadoopPipeline.scala`: `Stages`, `ToolRunner`). The template also passes
`-D mapreduce.output.fileoutputformat.compress=false`: the ER step reads the Hadoop job output as text, and a `.snappy`
or `.gz` part would be read as bad lines (the intermediate map-output compression of `JobSupport` is separate and
stays on). `mapreduce.fileoutputcommitter.algorithm.version` stays at the EMR default (hadoop-engineer). The `-D` keys are `Settings.scala` / `modules/hadoop/README.md`:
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
Parameters: `ER_DECIDED_AT` (`2026-11-14T00:00:00Z`), `ER_POLICY` (`er-policy-v2`), `ER_HEAP` (the optional tenth
argument, the `-Xmx` of `ResolveCli`: default `8g`, validated 4g to 10g; ResolveCli is in-memory, about 4-5 GB typical
at the 100k size; the m5.xlarge primary has 16 GiB and the YARN and HDFS daemons of cluster H stay up next to the
step, so 8g leaves about 8 GiB and 10g is the ceiling). The main class is `scholarchain.er.cli.ResolveCli` (a
top-level object with `main` in `ErCli.scala`; the jar has no manifest Main-Class, so the class is named on the
`java -cp` line).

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
metrics-v1, iteration limits, sampling, `pathQueries` empty (path queries need a separate human decision). `venues` (dblp-extract/venues and
source-normalize/venues), `institutions` (source-normalize/institutions) and `topics` (source-normalize/topics) are the Hadoop
outputs of the run, read recursively; they were `[]` until the S3 rehearsal (spark-s4: 0 Venue, Topic and Institution nodes,
0 PUBLISHED_IN, HAS_TOPIC and AFFILIATED_WITH edges and 75,688 export rejects). Optional fields are `--param`s with these defaults, the same for every size:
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
  is the single UNCOMPRESSED file `<RAW_SUBSET_PREFIX>size=<label>/dblp-subset.xml` (Phase 15 D-07 item 7: an
  uncompressed file is splittable, so experiment A shows several mappers; it was `dblp-subset.xml.gz`, one mapper), not
  the `size=` prefix, which also holds keys.txt, dois.txt, orcids.txt and counts.json. The gzip originals stay under
  `raw/dblp/snapshot_date=<D>/subset_rule=dblp-subset-v1/size=<label>/` for provenance and are never read
  (`datasets/RUNBOOK-phase15.md` section 8.3).
- `RAW_DBLP_PREFIX` = `s3://<raw>/raw/dblp/snapshot_date=<D>/` (holds `dblp.dtd`). The DBLP file names its entities
  (`&uuml;` and the rest) in that DTD with a SYSTEM reference and no internal subset, so the dblp-extract step gets
  `-D scholarchain.hadoop.dblp.dtd-path=<RAW_DBLP_PREFIX>dblp.dtd` (derived from the prefix, no bucket name in the
  template); without it the job still succeeds and rejects about 10.5% of the records as MALFORMED_SYNTAX (hadoop
  report 65), so `prepare` refuses a size whose arguments carry no dtd-path (D-08 item 5). The cluster H instance role
  reads any object of the raw bucket (`ReadRaw`, read only), so the DTD key and the subset key need no new grant.
- `ENRICH_OPENALEX_PREFIX`, `ENRICH_CROSSREF_PREFIX`, `ENRICH_ORCID_PREFIX` =
  `s3://<raw>/subset/<ds>/snapshot_date=<E>/subset_rule=<ds>-subset-v1/`. The enrichment files are filtered per
  nested size (dataset-engineer d2), so each Hadoop input is `<prefix>size=<label>/<file>` with `openalex-works.jsonl.gz`,
  `openalex-authors.jsonl.gz`, `crossref-works.jsonl.gz`, `orcid-records.jsonl.gz`, where `<label>` is the size label of
  the `--size` argument (n10000, n30000, n100000, full) in the cluster H loop; no new parameter. Semantic Scholar is dropped.
- `SNAPSHOT_OPENALEX`, `SNAPSHOT_CROSSREF`, `SNAPSHOT_ORCID` (the fetch dates).

## Parameters (`--param NAME=VALUE`)

A value uses only `A-Z a-z 0-9 . _ : / = , + @ -`. The built-in placeholders (filled by the script) are
`PHASE (from --phase) ENV COMMIT SNAPSHOT SCOPE CONFIG_VERSION PIPELINE_RUN_ID APPROVED_INSTANCES JAR_PREFIX HADOOP_JAR
ENTITY_RESOLUTION_JAR SPARK_JAR REGION EMR_CODE_PREFIX_URI LOADER_SIZE SIZE SIZE_RUN_ID SIZE_RUN_SEGMENT SIZE_COMMA
GRAPH_ENV_JSON` and, from the deployed outputs file, `RAW_BUCKET CURATED_BUCKET ARTIFACT_BUCKET`.

| Name | Meaning | Decided by |
|---|---|---|
| `RAW_SUBSET_PREFIX`, `RAW_DBLP_PREFIX`, `ENRICH_*_PREFIX`, `SNAPSHOT_OPENALEX/CROSSREF/ORCID` | raw layout above | dataset-engineer / human |
| `HADOOP_INTERMEDIATE_CODEC` (default `org.apache.hadoop.io.compress.DefaultCodec`), `HADOOP_REDUCERS` (4, all six jobs; 1 to 16), `HADOOP_DBLP_RECORD_ELEMENTS` (`article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis,www,data`; 1 to 20 distinct names), `HADOOP_DBLP_SELECTED_TYPES` (`article,inproceedings`; every one must be in the record elements, else `prepare` refuses, because the module does not cross-check), `HADOOP_DBLP_MAX_RECORD_BYTES` (1048576; 1024 to 67108864), `HADOOP_DBLP_MAX_PROLOGUE_BYTES` (65536; at least 13134, the DTD size), `HADOOP_MAX_IDENTIFIER_GROUP_SIZE` (100; 2 to 10000), `HADOOP_SPLIT_MAX_SIZE` (8388608 = 8 MiB; 1048576 to 134217728; passed as `-D mapreduce.input.fileinputformat.split.maxsize`) | Hadoop job settings. PROPOSED defaults (hadoop-engineer h2), human to CONFIRM; recorded in the bundle as `param=` lines. The record elements, selected types, record bytes, prologue bytes and group size are digested into `_RUN_INPUTS.json`: changing one for an existing run ID makes the Hadoop pipeline refuse (use a new run ID). The subset input is an uncompressed file, split by `HADOOP_SPLIT_MAX_SIZE`: at 8 MiB the FileInputFormat rule (a chunk is cut while remaining / split size > 1.1) gives 1, 2 and 7 dblp-extract mappers for n10000 (5,859,408 bytes), n30000 (17,573,844) and n100000 (58,554,170) (RUNBOOK 8.3; at the 128 MiB EMRFS block size, UNVERIFIED, every size would be one mapper). Each split re-lexes from byte 0, so the bytes read grow with the square of the split count. The record elements, selected types, record bytes and prologue bytes are in `_RUN_INPUTS.json`; the split size is an execution parameter and is not (hadoop report 63: same logical output at every split size) | hadoop-engineer |
| `HADOOP_MAX_BLOCK_SIZE` (default 50, 10 to 200), `HADOOP_MAX_TEAM_SIZE` (default 50, 2 to 200), `HADOOP_BLOCKING_KEY_FAMILIES` (default `mention-normalized-name,work-doi`; any of the six BlockingFamily wire names) | blocking bounds. PROPOSED validated defaults for the human to CONFIRM (entity-resolution-engineer's estimate assumes exactly these; 50 to 100 is the recommended block size, ResolveCli has no global candidate cap); recorded in the bundle as `param=` lines | hadoop-engineer / entity-resolution-engineer / human |
| `ER_DECIDED_AT`, `ER_POLICY` | entity-resolution run stamp and policy | entity-resolution-engineer / human |
| `ER_HEAP` | `-Xmx` of the ER step, default `8g`, 4g to 10g | entity-resolution-engineer / human |
| `GRAPH_WINDOWS` (REQUIRED) | the served graph windows, `YYYY-YYYY[,YYYY-YYYY]...`: at most 64, distinct, start year not after the end year, overlap allowed (core `graph.windows` only rejects duplicates; Spark computes one result set per window). Passed to the Spark job as `spark.yarn.appMasterEnv.SCHOLARCHAIN_GRAPH_WINDOWS` (the reference value is null, so a run without it fails). It must EQUAL the output `graph_windows` (the Terraform variable `graph_windows`, which sets `SCHOLARCHAIN_GRAPH_WINDOWS` for the api, worker, embedder and loaders: the api learns its served windows from that environment variable, not from the run pointer); `prepare` refuses a difference (exit 3). PROPOSED for the 2015-2023 slice, for the human to CONFIRM: `2015-2018,2019-2023,2015-2023` (two consecutive windows for temporal comparison plus the full span; "since 2015" resolves to a served window). | rag-engineer / spark-engineer / human |
| `GRAPH_POLICY_VERSION`, `IDENTITY_POLICY_VERSION`, `BRIDGE_ALGORITHM`, `BRIDGE_SAMPLE_SIZE`, `BRIDGE_RANDOM_SEED`, `QUERY_MAX_GRAPH_LIMIT`, `QUERY_MAX_VECTOR_LIMIT`, `QUERY_MAX_PATH_DEPTH` (ALL REQUIRED, no default; infra-a11, spark-q1 agent report 85) | the core configuration keys of the Spark step that have no value in `reference-v1.yaml`. `SparkAnalytics` loads the core config from the DRIVER environment (`ConfigLoader.loadFromSystem`, SparkAnalytics.scala:59) and reads the graph, bridge, query-bounds and run-scope sections (`EffectiveConfig.of`, SparkJobSettings.scala:575-582); without them it exits 2 after both clusters ran. Each goes to the application master (the driver in `--deploy-mode cluster`) as `spark.yarn.appMasterEnv.SCHOLARCHAIN_<KEY>` (`SCHOLARCHAIN_GRAPH_POLICY_VERSION`, `..._IDENTITY_POLICY_VERSION`, `..._BRIDGE_ALGORITHM`, `..._BRIDGE_SAMPLE_SIZE`, `..._BRIDGE_RANDOM_SEED`, `..._QUERY_MAX_GRAPH_LIMIT`, `..._QUERY_MAX_VECTOR_LIMIT`, `..._QUERY_MAX_PATH_DEPTH`). Executors never load the config (only `main` does). Syntax (core `IdSyntax` and `SectionReader`): `GRAPH_POLICY_VERSION` and `IDENTITY_POLICY_VERSION` are version tokens `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; `BRIDGE_ALGORITHM` must be exactly `participation-coefficient-v1` (the only implemented one, SparkJobSettings.scala:418-419); `BRIDGE_SAMPLE_SIZE` and the three `QUERY_MAX_*` are positive whole numbers 1 to 999999999 without leading zeros; `BRIDGE_RANDOM_SEED` is 1 to 18 ASCII digits with an optional leading `-` (leading zeros allowed). `prepare` refuses a malformed value (an empty `--param NAME=` is refused by the parameter parser, exit 2) and records each as `param=` in the approved bundle. Values are human decisions: the policy versions are stamped into the run manifest, identity rows and every stable ID derived from the identity policy, so pick them once. The supported bridge algorithm is `participation-coefficient-v1` (`BridgeAlgorithms.Supported`, SparkJobSettings.scala:418); it is exact, so the sample size and seed are required by the loader but unused (`UsesSampling` is empty). `QUERY_MAX_*` match the api defaults of the stack variables `query_max_graph_limit` 100, `query_max_vector_limit` 100, `query_max_path_depth` 4 (`QUERY_MAX_PATH_DEPTH` also bounds the Spark path stage and is part of the run ID). The api reads the SAME policy versions from the Terraform `extra_environment` (`SCHOLARCHAIN_GRAPH_POLICY_VERSION`, `SCHOLARCHAIN_IDENTITY_POLICY_VERSION`); the two must agree, nothing compares them. The Hadoop jobs, the ER step and the loaders need none of these (Hadoop reads `-D scholarchain.hadoop.*`, ER its arguments, the loaders the stack environment). The `MATCH_*` keys are read by no step | spark-engineer / human |
| `SPARK_*` (above, incl. `SPARK_ATTEMPT`, default 1), `GRAPH_*` (above) | optional Spark fields, Spark attempt, graph loader tuning | spark-engineer, storage-engineer / human |
| `--size LABEL=RUN_ID`, `--loader-size LABEL` | datasets to run, the one to load | human |

The cluster size is not a parameter: it comes from Terraform (`emr_max_total_instances`, default 5 with
`emr_max_vcpus` 20; the ceiling applies to EACH cluster, and H and S never run together), and `prepare` and `start`
require `--approved-instances` to equal the deployed value.

## Plan-review notes (Phase 15 D-03; for the human reading the stack plan)

- **Two clusters, one state machine.** `aws_sfn_state_machine.this` is UPDATED IN PLACE (definition only). The EMR module
  adds a second instance profile and role (`<prefix>-emr-ec2-spark`, with the multipart grants of cluster S only; the
  cluster H role has none) and a second security configuration (`<prefix>-emr-security-s`, no EMRFS block; the first
  keeps the EMRFS SSE-KMS block and its name). Expect: security configuration +1, role +1, role policy +1, instance
  profile +1; the EMR service role inline policy `pass-instance-profile-role` and the pipeline role policy are updated in
  place (they name both instance roles). Cluster names are `<prefix>-pipeline-h` and `<prefix>-pipeline-s`;
  `cleanup.sh` matches both.
- **EMR service endpoint, 443 rules and S3 gateway entries are VPC-level.** They serve cluster S, but cluster H runs in
  the same security groups and never uses them. Per-cluster security groups were not created (they would double the
  group and rule set, and the clusters never run together). Flagged as a deviation from "8.x pieces on S only".
- **Expected security-group-rule destroy and create (review 02 minor 6).** The 443 rules between the EMR node security
  groups and the EMR service security group changed address (one CIDR rule became a `for_each` over master and core).
  If the previous change set was already applied, the plan shows destroy plus create of those rules: expected, not
  drift. UNVERIFIED until the S1 canary: that sources by security group (not the VPC CIDR) are enough for the 443 path;
  the documented fallback is the VPC CIDR as source, used only if the canary fails on 443 (a human decision).
- **Application Auto Scaling scoping fallback (review 02 minor 4; deviation per D-03 item 1b).** The bootstrap apply role
  scopes `DeleteScalingPolicy` and `DeregisterScalableTarget` to `scalable-target/*` of this account and Region.
  UNVERIFIED that these actions are authorised against that resource type. If an apply returns AccessDenied on a scaling
  target or policy replacement, the fallback is the Region-limited `*` resource (the form the cleanup role already holds),
  recorded as a deviation in the phase evidence, and the apply is retried.
- **KMS encryption-context condition on the pointer decrypt (not added).** `DecryptSparkRunPointers` keeps its
  `kms:ViaService = s3` condition only. A `kms:EncryptionContext:aws:s3:arn` condition would differ with and without S3
  bucket keys (bucket ARN versus object ARN); a wrong guess would fail `ReadRunPointer` after both clusters ran, which costs
  a whole run. The S3 action is already prefix-scoped to the pointers.
- **Jar locations.** Cluster H steps use the Hadoop and entity-resolution jars, cluster S the Spark jar, all under
  `emr-code/env=<env>/scope=<scope>/jars/<sha>/`; `prepare` already requires all three published for HEAD.

## Review 03 and h2 additions (infra-a2)

- **Phase is explicit.** `run-experiment.sh` requires `--phase emr|all` on every `pipeline` step (no default), and refuses a manifest in which a `--phase emr` pipeline step is followed by a `smoke` step (the loaders have not run: the human runs `start-loaders` first, then a second manifest holds the smoke step). `prepare` refuses a template that does not carry `"phase": "{{PHASE}}"`. The state machine sends any phase other than `emr`, `loaders` or `all`, or none, to `FailBadPhase`.
- **Loaders attempts are used once.** `start-loaders` refuses an attempt whose `loaders-input-N.json` or `loaders-evidence-N.env` already exists; use the next `--loaders-attempt`.
- **What the state machine guarantees on failure.** A failure inside a size loop terminates that cluster (terminate tasks retry twice). A `createCluster.sync` timeout or failure gives no ClusterId, so nothing is terminated from the state machine; a terminate that still fails after its retries leaves the cluster to the idle-timeout auto-termination and to the `cleanup.sh` running-work gate.
- **EMR step logs and Hadoop counters.** The Hadoop counters exist only in the EMR step logs: the pipeline report JSON on stdout, and the framework counters in stderr and syslog, under `<LogUri><cluster id>/steps/<step id>/`. After a SUCCEEDED execution `start` copies the `steps/` tree of cluster H and cluster S (ids taken from the execution output) to `<prepared dir>/emr-logs/<cluster id>/steps/`, and `archive-evidence.sh` keeps them. EMR pushes the logs to S3 while the cluster runs and at termination, so they exist after the teardown. After a failed execution the ids are not in the output: copy them by hand from the execution history before the logs expire.
- **Multipart listing.** `s3:ListBucketMultipartUploads` on cluster S's role has no `s3:prefix` condition: support for that key on the action could not be confirmed from the Service Authorization Reference, and an unsupported condition would fail the Spark write mid-run.
