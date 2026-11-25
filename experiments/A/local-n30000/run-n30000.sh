#!/bin/bash
# STATUS: PREPARED, NOT RUN (D-43 item 2): SF-2 predicts the ER decisions write exceeds the JVM String limit at n30000 (ESTIMATE 2.4-2.9x); retained for reproducibility after the SF-1/SF-2 fix.
# Experiment A/B REAL-DATA LOCAL scaling-with-load run, nested subset n30000 (NOT cloud elasticity, NO AWS).
# Authored by experiment-engineer (D-41). Run by the HUMAN, in Git Bash, on an otherwise idle machine:
#
#   cd /c/Users/konum/Documents/scholarchain
#   nohup bash experiments/A/local-n30000/run-n30000.sh > .ops/n30000-driver.out 2>&1 &
#
# Same settings as the n10000 rehearsal (experiments/A/raw/LOCAL-REHEARSAL/commands/commands.md and
# commands/run-spark-v2.sh) except the size, the run ID, the output root and the checkpoint directory.
# Nothing under .ops/rehearsal/ is touched. The script refuses to start if its run directory exists.
# It makes no AWS call and no model call. It stops at the first failed stage (later stages are recorded SKIPPED);
# a failed or killed stage is a result and must be kept, never re-run over the same directory.

set -u
export MSYS_NO_PATHCONV=1

REPO=C:/Users/konum/Documents/scholarchain
RUNROOT=$REPO/.ops/rehearsal-n30000
RUNID='run:v1:c45fcd36ffcc9c23ce2602adfd5ad552'
RUNSEG=run_v1_c45fcd36ffcc9c23ce2602adfd5ad552
CUR=$RUNROOT/curated/curated/env=dev/scope=bounded/run=$RUNSEG
EV=$RUNROOT/evidence
LOGS=$RUNROOT/logs
SUBSET=$REPO/datasets/.work/subset/ds-db-net-core-2015-2023/n30000
ENR=$REPO/datasets/.work/enrichment-sized
DTD=$REPO/datasets/.work/dblp/dblp.dtd
HJAR=$REPO/modules/hadoop/target/scala-3.3.6/scholarchain-hadoop-0.1.0.jar
EJAR=$REPO/modules/entity-resolution/target/scala-3.3.6/scholarchain-entity-resolution-0.1.0.jar
SJAR=$REPO/modules/spark/target/scala-3.3.6/scholarchain-spark-analytics-0.1.0.jar

cd "$REPO" || { echo "cannot cd to $REPO"; exit 1; }

# ---------------------------------------------------------------- preflight (no output is written before it passes)
fail=0
[ ! -e "$RUNROOT" ] || { echo "REFUSE: $RUNROOT already exists (never overwrite; pick a new RUNID/RUNSEG/RUNROOT)"; exit 1; }
for f in "$SUBSET/dblp-subset.xml" "$DTD" "$ENR/openalex/size=n30000/openalex-works.jsonl.gz" \
  "$ENR/openalex/size=n30000/openalex-authors.jsonl.gz" "$ENR/crossref/size=n30000/crossref-works.jsonl.gz" \
  "$ENR/orcid/size=n30000/orcid-records.jsonl.gz" "$HJAR" "$EJAR" "$SJAR" \
  "$REPO/.ops/rehearsal/Launcher.java" "$REPO/.ops/rehearsal/spark-cp.txt"; do
  [ -f "$f" ] || { echo "MISSING input: $f"; fail=1; }
done
# Java major parsed as in infra/terraform/modules/emr/files/er-step.sh java_major (1.8.0_x -> 8, "17" -> 17, 17.0.x -> 17, 21-ea -> 21).
java_major() {
  local out v
  out="$(java -version 2>&1 </dev/null)" || return 1
  v="$(printf '%s\n' "$out" | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -n 1)"
  [ -n "$v" ] || return 1
  case "$v" in 1.*) v="${v#1.}" ;; esac
  v="${v%%[!0-9]*}"
  [[ "$v" =~ ^[0-9]+$ ]] || return 1
  printf '%s' "$v"
}
if JMAJ="$(java_major)"; then
  [ "$JMAJ" -ge 17 ] || { echo "REFUSE: Java 17 or newer required on PATH, found major version $JMAJ"; fail=1; }
else
  echo "REFUSE: could not read a Java version from 'java -version' (Java 17 or newer required on PATH)"; fail=1
fi
# Free space: df on the repo path (Git Bash accepts C:/... ; checked on this machine). The Available column is the
# 4th field of the last line (a long device name can wrap onto two lines, so NR==2 is not used). If the value is
# not an integer the run is REFUSED with an explicit message (fail-safe: never a silent abort, never a silent pass).
FREE_GB=$(df -Pk "$REPO" 2>/dev/null | awk 'END{ if ($4 ~ /^[0-9]+$/) printf "%d", $4/1048576 }')
case "$FREE_GB" in
  ''|*[!0-9]*) echo "REFUSE: could not parse free space from 'df -Pk $REPO' (last line: $(df -Pk "$REPO" 2>&1 | tail -1)); check that >= 100 GB is free by hand and fix this check; nothing written"; fail=1; FREE_GB=unknown ;;
  *) [ "$FREE_GB" -ge 100 ] || { echo "need >= 100 GB free, have $FREE_GB GB"; fail=1; } ;;
esac
[ "$fail" -eq 0 ] || { echo "preflight FAILED, nothing written"; exit 1; }

mkdir -p "$LOGS" "$EV" || exit 1

# ---------------------------------------------------------------- helpers
TIMINGS=$RUNROOT/timings.tsv     # name <TAB> event <TAB> epoch_s <TAB> utc
EXITS=$RUNROOT/exit-codes.tsv    # name <TAB> exit code (or SKIPPED)
printf 'name\tevent\tepoch_s\tutc\n' > "$TIMINGS"
printf 'name\texit\n' > "$EXITS"
stamp() { printf '%s\t%s\t%s\t%s\n' "$1" "$2" "$(date +%s)" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >> "$TIMINGS"; }
ABORT=0
# run_stage NAME LOGFILE COMMAND...  (stdout and stderr to LOGFILE; exit code recorded)
run_stage() {
  local name="$1" log="$2"; shift 2
  if [ "$ABORT" -ne 0 ]; then printf '%s\tSKIPPED\n' "$name" >> "$EXITS"; return 0; fi
  stamp "$name" start
  "$@" > "$log" 2>&1
  local rc=$?
  stamp "$name" end
  printf '%s\t%s\n' "$name" "$rc" >> "$EXITS"
  [ "$rc" -eq 0 ] || ABORT=1
  return 0
}

stamp whole-run start
{
  echo "git HEAD: $(git rev-parse HEAD)"
  echo "git status --short:"; git status --short
  java -version 2>&1
  echo "free GB on repo drive: $FREE_GB"
  grep -E 'MemTotal|MemFree' /proc/meminfo
  echo "nproc: $(nproc)"
  echo "RUNID: $RUNID"
} > "$EV/environment.txt" 2>&1
sha256sum "$HJAR" "$EJAR" "$SJAR" > "$EV/jar-sha256.txt"
(cd "$SUBSET" && sha256sum -c dblp-subset.xml.sha256) > "$EV/input-verify.txt" 2>&1
for d in openalex/size=n30000/openalex-works openalex/size=n30000/openalex-authors \
  crossref/size=n30000/crossref-works orcid/size=n30000/orcid-records; do
  (cd "$ENR/$(dirname "$d")" && sha256sum -c "$(basename "$d").jsonl.gz.sha256") >> "$EV/input-verify.txt" 2>&1
done
CODEVER=$(git rev-parse HEAD)

# ---------------------------------------------------------------- stage 1: Hadoop, six stages, one invocation (as n10000)
# Argv: one token per line, exactly the n10000 argv (experiments/A/raw/LOCAL-REHEARSAL/hadoop/hadoop-argv.txt) with the
# n30000 inputs, run ID and output root. Run through the real HadoopPipeline.runCli (LocalJobRunner), as in the rehearsal.
ARGV=$RUNROOT/hadoop-argv.txt
cat > "$ARGV" <<EOF
-D
mapreduce.output.fileoutputformat.compress=false
-D
scholarchain.hadoop.run-id=$RUNID
-D
scholarchain.hadoop.output-root=file:///$RUNROOT/curated/curated/env=dev/scope=bounded/
-D
scholarchain.hadoop.snapshot.dblp=dblp-2026-11-01
-D
mapreduce.input.fileinputformat.split.maxsize=1048576
-D
scholarchain.hadoop.input.dblp-xml=file:///$SUBSET/dblp-subset.xml
-D
scholarchain.hadoop.dblp.dtd-path=file:///$DTD
-D
scholarchain.hadoop.snapshot.openalex=2026-11-16
-D
scholarchain.hadoop.snapshot.crossref=2026-11-16
-D
scholarchain.hadoop.snapshot.orcid=2026-11-16
-D
scholarchain.hadoop.input.openalex-works=file:///$ENR/openalex/size=n30000/openalex-works.jsonl.gz
-D
scholarchain.hadoop.input.openalex-authors=file:///$ENR/openalex/size=n30000/openalex-authors.jsonl.gz
-D
scholarchain.hadoop.input.crossref-works=file:///$ENR/crossref/size=n30000/crossref-works.jsonl.gz
-D
scholarchain.hadoop.input.orcid-records=file:///$ENR/orcid/size=n30000/orcid-records.jsonl.gz
-D
scholarchain.hadoop.intermediate-codec=org.apache.hadoop.io.compress.DefaultCodec
-D
scholarchain.hadoop.reducers.dblp-extract=4
-D
scholarchain.hadoop.reducers.source-normalize=4
-D
scholarchain.hadoop.reducers.identifier-keys=4
-D
scholarchain.hadoop.reducers.blocking=4
-D
scholarchain.hadoop.reducers.match-candidates=4
-D
scholarchain.hadoop.reducers.team-pairs=4
-D
scholarchain.hadoop.dblp.record-elements=article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis,www,data
-D
scholarchain.hadoop.dblp.selected-types=article,inproceedings
-D
scholarchain.hadoop.dblp.max-record-bytes=1048576
-D
scholarchain.hadoop.dblp.max-prologue-bytes=65536
-D
scholarchain.hadoop.pairs.max-team-size=50
-D
scholarchain.hadoop.blocking.max-block-size=50
-D
scholarchain.hadoop.blocking.key-families=mention-normalized-name,work-doi
-D
scholarchain.hadoop.identifiers.max-group-size=100
dblp-extract
source-normalize
identifier-keys
blocking
match-candidates
team-pairs
EOF
run_stage hadoop "$LOGS/hadoop-run.log" \
  sbt -Dsbt.color=false "hadoop/Test/runMain scholarchain.hadoop.PipelineCliRun $ARGV"

# Post-Hadoop layout check: every directory ER and Spark read must exist under $CUR (= <output-root>/run=<RUNSEG>).
# (team-pairs/oversize-teams is optional: absent in the n10000 layout, so not required.)
# Otherwise record a failed stage with a clear message (and skip ER/Spark) instead of failing later at the first cp.
layout_check() {
  local miss=0 d
  for d in dblp-extract/works dblp-extract/venues source-normalize/works source-normalize/profiles \
    source-normalize/venues source-normalize/institutions source-normalize/topics \
    match-candidates/match-candidates team-pairs/teams team-pairs/pairs; do
    [ -d "$CUR/$d" ] || { echo "LAYOUT MISSING: $CUR/$d"; miss=1; }
  done
  if [ "$miss" -ne 0 ]; then
    echo "Hadoop output not where expected (CUR=$CUR). Run directories actually present:"
    ls -d "$RUNROOT"/curated/curated/env=dev/scope=bounded/*/ 2>&1
  fi
  return "$miss"
}
run_stage hadoop-layout-check "$LOGS/hadoop-layout-check.log" layout_check

# ---------------------------------------------------------------- stage 2: ER (ResolveCli, er-policy-v2, deterministic, NO LLM, -Xmx8g)
er_stage() {
  mkdir -p "$RUNROOT/er-in/works" "$RUNROOT/er-in/profiles" "$RUNROOT/er-in/candidates" "$RUNROOT/er-out" || return 1
  cp -r "$CUR/dblp-extract/works" "$RUNROOT/er-in/works/dblp-extract" || return 1
  cp -r "$CUR/source-normalize/works" "$RUNROOT/er-in/works/source-normalize" || return 1
  cp -r "$CUR/source-normalize/profiles/." "$RUNROOT/er-in/profiles/" || return 1
  cp -r "$CUR/match-candidates/match-candidates/." "$RUNROOT/er-in/candidates/" || return 1
  java -Xmx8g -cp "$EJAR" scholarchain.er.cli.ResolveCli \
    --works "$RUNROOT/er-in/works" --profiles "$RUNROOT/er-in/profiles" --candidates "$RUNROOT/er-in/candidates" \
    --policy er-policy-v2 --snapshot dblp-2026-11-01 --code-version "$CODEVER" \
    --decided-at 2026-11-18T00:00:00Z --attempt 1 --output "$RUNROOT/er-out" || return $?
  mkdir -p "$CUR/entity-resolution" && cp -r "$RUNROOT/er-out/." "$CUR/entity-resolution/"
}
run_stage er "$LOGS/er-run.log" er_stage

# ---------------------------------------------------------------- stage 3: Spark v2 template settings (venues, institutions, topics wired)
cat > "$RUNROOT/n30000.v2.json" <<EOF
{
  "settingsVersion": "spark-job-settings-v2",
  "codeVersion": "$CODEVER",
  "attempt": 1,
  "writeRunPointer": true,
  "snapshot": "dblp-2026-11-01",
  "inputs": {
    "works": [
      "file:///$CUR/dblp-extract/works/",
      "file:///$CUR/source-normalize/works/"
    ],
    "teams": ["file:///$CUR/team-pairs/teams/"],
    "pairs": ["file:///$CUR/team-pairs/pairs/"],
    "oversizeTeams": ["file:///$CUR/team-pairs/oversize-teams/"],
    "venues": [
      "file:///$CUR/dblp-extract/venues/",
      "file:///$CUR/source-normalize/venues/"
    ],
    "institutions": ["file:///$CUR/source-normalize/institutions/"],
    "topics": ["file:///$CUR/source-normalize/topics/"],
    "erDecisions": ["file:///$CUR/entity-resolution/decisions.jsonl"]
  },
  "outputRoot": "file:///$RUNROOT/curated/graph-v2/env=dev/scope=bounded/size=n30000/",
  "checkpointDir": "file:///$RUNROOT/artifact/logs/env=dev/scope=bounded/emr/checkpoints/n30000/",
  "shufflePartitions": 24,
  "metricVersion": "metrics-v1",
  "checkpointInterval": 5,
  "maxIdentityIterations": 50,
  "maxComponentIterations": 50,
  "maxCommunityIterations": 20,
  "maxCoreIterations": 50,
  "representativeWorkLimit": 5,
  "pathQueries": [],
  "pathSampleSources": 64,
  "pathSampleSeed": 7,
  "pathSampleMaxDepth": 6,
  "summaryTopK": 5,
  "maxPathQueries": 100,
  "maxInputFiles": 10000,
  "maxSummariesPerType": {
    "paper": 4000,
    "researcher-profile": 3500,
    "community": 1500,
    "topic": 1000,
    "collaboration-path": 1000
  },
  "knownNeighbourCount": 10,
  "emitRunStats": true,
  "exportMaxRecordsPerFile": 50000,
  "exportPartTargetBytes": 16777216,
  "exportPartHardBytes": 67108864
}
EOF
spark_stage() {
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
  local CP
  CP="$(cat "$REPO/.ops/rehearsal/spark-cp.txt")"
  java -Xmx8g -Dspark.master='local[4]' -Dspark.driver.host=localhost -Dspark.ui.enabled=false \
    --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED \
    --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED \
    --add-opens=java.base/java.net=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
    --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED \
    --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
    --add-opens=java.base/sun.nio.cs=ALL-UNNAMED --add-opens=java.base/sun.security.action=ALL-UNNAMED \
    --add-opens=java.base/sun.util.calendar=ALL-UNNAMED -Djdk.reflect.useDirectMethodHandle=false \
    -Dio.netty.tryReflectionSetAccessible=true \
    -cp "$CP" "$REPO/.ops/rehearsal/Launcher.java" --settings "$RUNROOT/n30000.v2.json"
}
run_stage spark-v2 "$LOGS/spark-run-v2.log" spark_stage

stamp whole-run end

# ---------------------------------------------------------------- final step: evidence copy + SHA256SUMS (runs even after a failure)
cp -p "$ARGV" "$RUNROOT/n30000.v2.json" "$TIMINGS" "$EXITS" "$EV/" 2>/dev/null
cp -p "$LOGS"/* "$EV/" 2>/dev/null
cp -p "$RUNROOT/er-out/summary.json" "$EV/er-summary.json" 2>/dev/null
G=$RUNROOT/curated/graph-v2/env=dev/scope=bounded/size=n30000
for f in run-stats run-metrics run-manifest; do
  cp -p "$G"/run=*/run/$f.json "$EV/spark-$f.json" 2>/dev/null
done
cp -p "$G"/_pointers/scope=bounded/snapshot=dblp-2026-11-01/attempt=1.json "$EV/spark-pointer-attempt1.json" 2>/dev/null
# _SUCCESS mtimes = Hadoop stage end times (per-stage durations are differences of consecutive ends)
( cd "$CUR" 2>/dev/null && for s in dblp-extract source-normalize identifier-keys blocking match-candidates team-pairs; do
    find "$s" -name _SUCCESS -printf '%p\t%T@\t%TY-%Tm-%TdT%TH:%TM:%TS\n'
  done ) > "$EV/hadoop-stage-success-mtimes.tsv" 2>&1
du -sk "$CUR"/* "$RUNROOT/er-in" "$RUNROOT/er-out" "$G" > "$EV/disk-usage-kib.txt" 2>&1
df -k "$REPO" >> "$EV/disk-usage-kib.txt" 2>&1
# key large outputs (hash of every file under the Hadoop, ER and Spark output trees, sorted by path)
( cd "$RUNROOT/curated" && find . -type f ! -name '*.crc' | sort | xargs sha256sum ) > "$EV/outputs.sha256" 2>&1
# SHA256SUMS of the evidence files (written last; excludes itself)
( cd "$EV" && find . -type f ! -name SHA256SUMS | sort | xargs sha256sum > SHA256SUMS )
echo "DONE. exit codes:"; cat "$EXITS"
echo "Evidence directory to hand back: $EV"
