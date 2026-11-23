# Local REAL-DATA rehearsal (n10000), generated from scripts/pipeline-input-template.json at HEAD 0504839311ab77c0fd8d049edf1c93c20dd5eb6a

Local inputs: DBLP subset `C:/Users/konum/Documents/scholarchain/datasets/.work/subset/ds-db-net-core-2015-2023/n10000/dblp-subset.xml`, DTD `C:/Users/konum/Documents/scholarchain/datasets/.work/dblp/dblp.dtd`, enrichment `C:/Users/konum/Documents/scholarchain/datasets/.work/enrichment-sized/{openalex,crossref,orcid}/size=n10000/`. Outputs below `C:/Users/konum/Documents/scholarchain/.ops/rehearsal` (git-ignored). Run ID `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4`. No AWS.

## 1. Hadoop (cluster H step 1): `hadoop jar <jar> -D k=v ... stage1..stage6` (NO MainClass: the manifest has Main-Class)

Jar: `C:/Users/konum/Documents/scholarchain/modules/hadoop/target/scala-3.3.6/scholarchain-hadoop-0.1.0.jar`

Equivalent argv, exactly what EMR passes after the jar (the generic options come first, then the six stage names):

```
hadoop jar C:/Users/konum/Documents/scholarchain/modules/hadoop/target/scala-3.3.6/scholarchain-hadoop-0.1.0.jar \
  -D mapreduce.output.fileoutputformat.compress=false \
  -D scholarchain.hadoop.run-id=run:v1:8153fe37ecf99b60c14f1cc326ab1ab4 \
  -D scholarchain.hadoop.output-root=file:///C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/ \
  -D scholarchain.hadoop.snapshot.dblp=dblp-2026-11-01 \
  -D mapreduce.input.fileinputformat.split.maxsize=1048576 \
  -D scholarchain.hadoop.input.dblp-xml=file:///C:/Users/konum/Documents/scholarchain/datasets/.work/subset/ds-db-net-core-2015-2023/n10000/dblp-subset.xml \
  -D scholarchain.hadoop.dblp.dtd-path=file:///C:/Users/konum/Documents/scholarchain/datasets/.work/dblp/dblp.dtd \
  -D scholarchain.hadoop.snapshot.openalex=2026-11-16 \
  -D scholarchain.hadoop.snapshot.crossref=2026-11-16 \
  -D scholarchain.hadoop.snapshot.orcid=2026-11-16 \
  -D scholarchain.hadoop.input.openalex-works=file:///C:/Users/konum/Documents/scholarchain/datasets/.work/enrichment-sized/openalex/size=n10000/openalex-works.jsonl.gz \
  -D scholarchain.hadoop.input.openalex-authors=file:///C:/Users/konum/Documents/scholarchain/datasets/.work/enrichment-sized/openalex/size=n10000/openalex-authors.jsonl.gz \
  -D scholarchain.hadoop.input.crossref-works=file:///C:/Users/konum/Documents/scholarchain/datasets/.work/enrichment-sized/crossref/size=n10000/crossref-works.jsonl.gz \
  -D scholarchain.hadoop.input.orcid-records=file:///C:/Users/konum/Documents/scholarchain/datasets/.work/enrichment-sized/orcid/size=n10000/orcid-records.jsonl.gz \
  -D scholarchain.hadoop.intermediate-codec=org.apache.hadoop.io.compress.DefaultCodec \
  -D scholarchain.hadoop.reducers.dblp-extract=4 \
  -D scholarchain.hadoop.reducers.source-normalize=4 \
  -D scholarchain.hadoop.reducers.identifier-keys=4 \
  -D scholarchain.hadoop.reducers.blocking=4 \
  -D scholarchain.hadoop.reducers.match-candidates=4 \
  -D scholarchain.hadoop.reducers.team-pairs=4 \
  -D scholarchain.hadoop.dblp.record-elements=article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis,www,data \
  -D scholarchain.hadoop.dblp.selected-types=article,inproceedings \
  -D scholarchain.hadoop.dblp.max-record-bytes=1048576 \
  -D scholarchain.hadoop.dblp.max-prologue-bytes=65536 \
  -D scholarchain.hadoop.pairs.max-team-size=50 \
  -D scholarchain.hadoop.blocking.max-block-size=50 \
  -D scholarchain.hadoop.blocking.key-families=mention-normalized-name,work-doi \
  -D scholarchain.hadoop.identifiers.max-group-size=100 \
  dblp-extract source-normalize identifier-keys blocking match-candidates team-pairs
```

Without a Hadoop distribution use the same entry point (Provided Hadoop jars must be on the classpath, e.g. `sbt "hadoop/runMain scholarchain.hadoop.HadoopPipeline <the -D options and stages above>"`; the main class is `scholarchain.hadoop.HadoopPipeline`, which the jar manifest names). Output root: `file:///C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/` (`file:///C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/<stage>/...`).

Expected per-stage outputs under `.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/`: dblp-extract, source-normalize, identifier-keys, blocking, match-candidates, team-pairs.

Check: the first lines of the job log must NOT say "unknown stages"; counters per stage as in the hadoop module README.

## 2. ER (cluster H step 2): ResolveCli on the Hadoop outputs (what er-step.sh runs after copying S3 to local disk; the deterministic policy, no model)

The EMR step argv is `bash -c <fetch er-step.sh> _ <script> us-east-1 <run uri> <er jar> dblp-2026-11-01 0504839311ab77c0fd8d049edf1c93c20dd5eb6a 2026-11-18T00:00:00Z er-policy-v2 <out uri> 1 8g` (er-step.sh:103-105). Local equivalent, same main class and arguments:

```
mkdir -p C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/works C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/profiles C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/candidates C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-out
cp -r C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/dblp-extract/works C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/works/dblp-extract
cp -r C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/source-normalize/works C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/works/source-normalize
cp -r C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/source-normalize/profiles/. C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/profiles/ ; cp -r C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/match-candidates/match-candidates/. C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/candidates/
java -Xmx8g -cp C:/Users/konum/Documents/scholarchain/modules/entity-resolution/target/scala-3.3.6/scholarchain-entity-resolution-0.1.0.jar scholarchain.er.cli.ResolveCli \
  --works C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/works --profiles C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/profiles --candidates C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-in/candidates \
  --policy er-policy-v2 --snapshot dblp-2026-11-01 --code-version 0504839311ab77c0fd8d049edf1c93c20dd5eb6a \
  --decided-at 2026-11-18T00:00:00Z --attempt 1 --output C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-out
mkdir -p C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/entity-resolution && cp -r C:/Users/konum/Documents/scholarchain/.ops/rehearsal/er-out/. C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/entity-resolution/
```

(er-step.sh copies both works prefixes into ONE local dir with subdirs dblp-extract and source-normalize and passes --works once, er-step.sh:90-106; the block above does the same. Outputs: decisions.jsonl, errors.jsonl, summary.json; exit 3 = written with record errors, the step then fails.)

## 3. Spark (cluster S): SparkAnalytics, `spark-submit --deploy-mode cluster --class ... <jar> --settings <json>`

EMR argv after command-runner: `spark-submit --deploy-mode cluster --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_RUN_SCOPE=bounded --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_GRAPH_WINDOWS=2015-2018,2019-2023,2015-2023 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_GRAPH_POLICY_VERSION=graph-policy-v1 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_IDENTITY_POLICY_VERSION=identity-policy-v1 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_BRIDGE_ALGORITHM=participation-coefficient-v1 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE=256 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_BRIDGE_RANDOM_SEED=42 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT=100 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT=100 --conf spark.yarn.appMasterEnv.SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH=4 --class scholarchain.spark.SparkAnalytics C:/Users/konum/Documents/scholarchain/modules/spark/target/scala-3.3.6/scholarchain-spark-analytics-0.1.0.jar --settings file:///C:/Users/konum/Documents/scholarchain/.ops/rehearsal/code/settings/rehearsal-n10000/n10000.json`

Driver environment (the template sets these as spark.yarn.appMasterEnv; locally export them):
```
export SCHOLARCHAIN_RUN_SCOPE=bounded
export SCHOLARCHAIN_GRAPH_WINDOWS=2015-2018,2019-2023,2015-2023
export SCHOLARCHAIN_GRAPH_POLICY_VERSION=graph-policy-v1
export SCHOLARCHAIN_IDENTITY_POLICY_VERSION=identity-policy-v1
export SCHOLARCHAIN_BRIDGE_ALGORITHM=participation-coefficient-v1
export SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE=256
export SCHOLARCHAIN_BRIDGE_RANDOM_SEED=42
export SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT=100
export SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT=100
export SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH=4
```

Settings JSON (rendered from scripts/spark-settings-template.json, local paths): `C:/Users/konum/Documents/scholarchain/.ops/rehearsal/settings/n10000.json`. Inputs it reads: the Hadoop outputs `dblp-extract/works`, `source-normalize/works`, `team-pairs/{teams,pairs,oversize-teams}` and `entity-resolution/decisions.jsonl` under `C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/curated/env=dev/scope=bounded/run=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4/`. Output root: `file:///C:/Users/konum/Documents/scholarchain/.ops/rehearsal/curated/graph/env=dev/scope=bounded/size=n10000/` (run dir `run=<id>/`, the run pointer `_pointers/scope=bounded/snapshot=dblp-2026-11-01/attempt=1.json`, `run/run-stats.json`, `load-manifests/*`, exports).

```
java -cp <spark assembly + Spark runtime> scholarchain.spark.SparkAnalytics --settings C:/Users/konum/Documents/scholarchain/.ops/rehearsal/settings/n10000.json
# or: spark-submit --master local[4] --class scholarchain.spark.SparkAnalytics C:/Users/konum/Documents/scholarchain/modules/spark/target/scala-3.3.6/scholarchain-spark-analytics-0.1.0.jar --settings C:/Users/konum/Documents/scholarchain/.ops/rehearsal/settings/n10000.json
```

The Spark jar manifest also declares Main-Class `scholarchain.spark.SparkAnalytics`; `spark-submit --class X <jar> --settings ...` consumes `--class`, and the application argv is exactly `--settings <uri>` (SparkAnalytics.scala:52 reads it), so there is no argv[0] bug.

## 4. Checks after the chain
run pointer present and COMPLETE; `run/run-stats.json` edges per window (2015-2018, 2019-2023, 2015-2023); graph exports and summaries exist; counts per stage and wall time per step.
