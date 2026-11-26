#!/bin/bash
# Experiment A/B REAL-DATA LOCAL: ER er-policy-v3 + Spark on the SAME Hadoop outputs as an earlier local run (NO AWS, NO model call).
# Authored by experiment-engineer (P16-CS2-X1). Run by the HUMAN, in Git Bash, on an otherwise idle machine. NOT run by its author.
#
#   cd /c/Users/konum/Documents/scholarchain
#   bash experiments/A/local-v3/run-er-v3-spark.sh n10000  --dry-run      # preflight + plan only, starts nothing, writes nothing
#   nohup bash experiments/A/local-v3/run-er-v3-spark.sh n10000  > .ops/er-v3-n10000-driver.out  2>&1 &
#   nohup bash experiments/A/local-v3/run-er-v3-spark.sh n100000 > .ops/er-v3-n100000-driver.out 2>&1 &
#
# What it does (SIZE is n10000 or n100000):
#   1. preflight (refuses, writing nothing, if anything is missing or too small);
#   2. copies the ER inputs of the earlier run (Hadoop outputs, read-only, never modified) into a NEW run directory and checks them
#      byte-for-byte against the earlier run's own ER input copy (and, for n100000, against its frozen outputs.sha256);
#   3. ER:   scholarchain.er.cli.ResolveCli --policy er-policy-v3 (all other arguments identical to the v2 runs);
#   4. Spark v2 template settings on those SAME Hadoop outputs plus the NEW ER decisions (settings identical to the earlier run
#      except paths and code version);
#   5. the G2 M1 check (eval_g2_graph.py --m1-only) on the new Spark run;
#   6. evidence: environment, jar and input digests, timings, exit codes, logs, summaries, SHA256SUMS.
# Hadoop is NOT re-run: its outputs do not depend on the ER policy, and reusing the verified files keeps the input identical.
# Never overwrites: the run directory is new and timestamped; the script refuses if it exists. A failed or killed stage is a
# result: keep the directory, never re-run over it. Nothing under the source run directory is written.
# Flags: --dry-run (preflight and plan only)  --require-clean (refuse when git status is not clean)  --help
#        --er-heap SIZE  --spark-heap SIZE   JVM -Xmx for the ER and Spark stages (SIZE like 8g, 20g, 6144m; default 8g each =
#        the original baseline configuration). A non-default heap is a HEAP-SENSITIVITY run, never the 8g result: it is recorded in
#        evidence/environment.txt (both heaps and a 'configuration:' line), appears in the run directory name (-heap20g, or
#        -er20g-spark8g when they differ) and in the M1 label, and is stated in every summary line. Exit 2 for a malformed SIZE.
#        A heap above (physical RAM - 6 GiB) is refused; the 24 GiB physical-memory floor is unchanged. Minimum 1g (1024m).

set -u
export MSYS_NO_PATHCONV=1

SIZE="${1:-}"
DRY=0
REQUIRE_CLEAN=0
if [ "$SIZE" = "--help" ] || [ "$SIZE" = "-h" ]; then sed -n '2,28p' "$0"; exit 0; fi
shift || true
ER_HEAP=8g
SPARK_HEAP=8g
HEAP_RE='^[0-9]+[gGmM]$'
need_heap_value() {  # need_heap_value FLAG VALUE : exit 2 unless VALUE looks like 20g or 6144m and is not zero
  if ! [[ "$2" =~ $HEAP_RE ]] || [ "${#2}" -gt 7 ] || [ "$(( 10#${2%[gGmM]} ))" -eq 0 ]; then
    echo "$1 needs a size like 8g or 6144m (digits, then g or m, not zero), got: '$2'"; exit 2
  fi
  local mib; case "${2: -1}" in g|G) mib=$(( 10#${2%[gGmM]} * 1024 )) ;; *) mib=$(( 10#${2%[gGmM]} )) ;; esac
  if [ "$mib" -lt 1024 ]; then echo "$1 must be at least 1g (1024m), got: '$2'"; exit 2; fi
}
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dry-run) DRY=1 ;;
    --require-clean) REQUIRE_CLEAN=1 ;;
    --help|-h) sed -n '2,28p' "$0"; exit 0 ;;
    --er-heap|--spark-heap)
      if [ "$#" -lt 2 ]; then echo "$1 needs a value"; exit 2; fi
      need_heap_value "$1" "$2"
      if [ "$1" = "--er-heap" ]; then ER_HEAP="$2"; else SPARK_HEAP="$2"; fi
      shift ;;
    --er-heap=*|--spark-heap=*)
      need_heap_value "${1%%=*}" "${1#*=}"
      if [ "${1%%=*}" = "--er-heap" ]; then ER_HEAP="${1#*=}"; else SPARK_HEAP="${1#*=}"; fi ;;
    *) echo "unknown argument: $1"; exit 2 ;;
  esac
  shift
done
# Heap sizes in MiB (a plain bash integer; the value passed the format check above).
heap_mib() { local v="${1%[gGmM]}" u="${1: -1}"; case "$u" in g|G) echo $(( 10#$v * 1024 )) ;; *) echo $(( 10#$v )) ;; esac; }
ER_HEAP_MIB="$(heap_mib "$ER_HEAP")"
SPARK_HEAP_MIB="$(heap_mib "$SPARK_HEAP")"
ER_HEAP="$(printf '%s' "$ER_HEAP" | tr 'GM' 'gm')"
SPARK_HEAP="$(printf '%s' "$SPARK_HEAP" | tr 'GM' 'gm')"
if [ "$ER_HEAP_MIB" -eq 8192 ] && [ "$SPARK_HEAP_MIB" -eq 8192 ]; then
  CONFIG=baseline-8g
  HEAP_TAG=""
  HEAP_NOTE="configuration baseline-8g (ER -Xmx8g, Spark -Xmx8g)"
else
  CONFIG=HEAP-SENSITIVITY
  if [ "$ER_HEAP" = "$SPARK_HEAP" ]; then HEAP_TAG="-heap$ER_HEAP"; else HEAP_TAG="-er$ER_HEAP-spark$SPARK_HEAP"; fi
  HEAP_NOTE="configuration HEAP-SENSITIVITY (ER -Xmx$ER_HEAP, Spark -Xmx$SPARK_HEAP); NOT the 8g baseline, never report it as the 8g result"
fi

REPO="$(cd "$(dirname "$0")/../../.." && { pwd -W 2>/dev/null || pwd; })"
cd "$REPO" || { echo "cannot cd to $REPO"; exit 1; }

# ---------------------------------------------------------------- per-size configuration (literal, single source of truth)
case "$SIZE" in
  n10000)
    SRC_ROOT=$REPO/.ops/rehearsal
    SRC_SEG=run_v1_8153fe37ecf99b60c14f1cc326ab1ab4
    FROZEN_LIST=""
    MIN_FREE_GB=20
    ER_TIMEOUT_S=2400        # 40 min  (ER at n10000 took about 3 min, inferred from file times; v2 time was not recorded)
    SPARK_TIMEOUT_S=3600     # 60 min  (v2 Spark at n10000: 527 s)
    M1_TIMEOUT_S=900
    ;;
  n100000)
    SRC_ROOT=$REPO/.ops/rehearsal-n100000
    SRC_SEG=run_v1_4aa8f6e3e320cc57f0fe0df0f6db8d4a
    FROZEN_LIST=$REPO/experiments/A/local-n100000/raw/outputs.sha256
    MIN_FREE_GB=100
    ER_TIMEOUT_S=14400       # 4 h
    SPARK_TIMEOUT_S=28800    # 8 h
    M1_TIMEOUT_S=3600
    ;;
  *) echo "usage: $0 n10000|n100000 [--dry-run] [--require-clean] [--er-heap SIZE] [--spark-heap SIZE]  (SIZE like 8g or 6144m, minimum 1g, default 8g; --help for details)"; exit 2 ;;
esac
SRC_CUR=$SRC_ROOT/curated/curated/env=dev/scope=bounded/run=$SRC_SEG
PRIOR_ERIN=$SRC_ROOT/er-in
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
RUNROOT=$REPO/.ops/er-v3-$SIZE-$STAMP$HEAP_TAG
EV=$RUNROOT/evidence
LOGS=$RUNROOT/logs
G=$RUNROOT/graph/env=dev/scope=bounded/size=$SIZE
if [ "$CONFIG" = HEAP-SENSITIVITY ]; then M1_LABEL=v3-$SIZE-$STAMP-HEAP-SENSITIVITY$HEAP_TAG; else M1_LABEL=v3-$SIZE-$STAMP; fi
EJAR=$REPO/modules/entity-resolution/target/scala-3.3.6/scholarchain-entity-resolution-0.1.0.jar
SJAR=$REPO/modules/spark/target/scala-3.3.6/scholarchain-spark-analytics-0.1.0.jar
SPARKCP=$REPO/.ops/rehearsal/spark-cp.txt
LAUNCHER=$REPO/.ops/rehearsal/Launcher.java
POLICY_RES=scholarchain/entity-resolution/policy/er-policy-v3.json
SNAPSHOT=dblp-2026-11-01
DECIDED_AT=2026-11-18T00:00:00Z

# ---------------------------------------------------------------- preflight (reads only; nothing is written before it passes)
fail=0
say_fail() { echo "REFUSE: $*"; fail=1; }
[ ! -e "$RUNROOT" ] || say_fail "$RUNROOT already exists (never overwrite)"
[ -d "$SRC_CUR" ] || say_fail "source Hadoop output directory missing: $SRC_CUR"
for d in dblp-extract/works dblp-extract/venues source-normalize/works source-normalize/profiles source-normalize/venues \
  source-normalize/institutions source-normalize/topics match-candidates/match-candidates team-pairs/teams team-pairs/pairs; do
  [ -d "$SRC_CUR/$d" ] || say_fail "missing Hadoop output: $SRC_CUR/$d"
done
[ -d "$PRIOR_ERIN" ] || echo "NOTE: $PRIOR_ERIN not present; the byte-for-byte comparison with the earlier ER input copy will be skipped"
[ -z "$FROZEN_LIST" ] || [ -f "$FROZEN_LIST" ] || say_fail "frozen output list missing: $FROZEN_LIST"
for f in "$EJAR" "$SJAR" "$SPARKCP" "$LAUNCHER" "$REPO/experiments/eval/scripts/eval_g2_graph.py"; do
  [ -f "$f" ] || say_fail "missing file: $f"
done
# The ER jar must be a build that contains the v3 policy resource (rebuild with: sbt entityResolution/assembly).
if [ -f "$EJAR" ]; then
  unzip -l "$EJAR" 2>/dev/null | grep -q "$POLICY_RES" || say_fail "ER jar does not contain $POLICY_RES (stale build; run: sbt entityResolution/assembly)"
  # Currency proof (a): the policy resource inside the jar must be byte-identical to the repo file.
  REPO_POLICY=$REPO/modules/entity-resolution/src/main/resources/$POLICY_RES
  if [ -f "$REPO_POLICY" ]; then
    JAR_POLICY_SHA="$(unzip -p "$EJAR" "$POLICY_RES" 2>/dev/null | sha256sum | cut -d' ' -f1)"
    REPO_POLICY_SHA="$(sha256sum "$REPO_POLICY" | cut -d' ' -f1)"
    if [ "$JAR_POLICY_SHA" = "$REPO_POLICY_SHA" ]; then
      echo "CHECK (a) policy resource sha256 jar == repo: $JAR_POLICY_SHA"
    else
      say_fail "ER jar policy resource sha256 $JAR_POLICY_SHA differs from repo file $REPO_POLICY_SHA (stale build; run: sbt entityResolution/assembly)"
    fi
  else
    say_fail "repo policy file missing: $REPO_POLICY"
  fi
  # Currency proof (b): no main source or resource of entity-resolution or core may be newer than the jar.
  NEWER="$(find "$REPO/modules/entity-resolution/src/main" "$REPO/modules/core/src/main" -type f -newer "$EJAR" 2>/dev/null | head -n 5)"
  if [ -n "$NEWER" ]; then
    say_fail "ER jar is older than main sources (stale build; run: sbt entityResolution/assembly); newer files (first 5): $(printf '%s' "$NEWER" | tr '\n' ' ')"
  else
    echo "CHECK (b) no file under modules/entity-resolution/src/main or modules/core/src/main is newer than the ER jar"
  fi
fi
# Spark runs from the compiled classes named in spark-cp.txt, not from the jar: they must exist.
if [ -f "$SPARKCP" ]; then
  first_cp="$(tr ';' '\n' < "$SPARKCP" | head -n 2 | tail -n 1)"
  [ -d "$first_cp" ] || [ -d "$(printf '%s' "$first_cp" | sed 's#\\#/#g')" ] || say_fail "Spark classes directory from spark-cp.txt not found: $first_cp"
fi
# Java major parsed as in infra/terraform/modules/emr/files/er-step.sh java_major (1.8.0_x -> 8, "17" -> 17, 17.0.x -> 17).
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
  [ "$JMAJ" -ge 17 ] || say_fail "Java 17 or newer required on PATH, found major version $JMAJ"
else
  say_fail "could not read a Java version from 'java -version'"
fi
command -v python >/dev/null 2>&1 || say_fail "python not on PATH (needed for the M1 check)"
command -v timeout >/dev/null 2>&1 || say_fail "timeout not on PATH"
free_gb() { df -Pk "$REPO" 2>/dev/null | awk 'END{ if ($4 ~ /^[0-9]+$/) printf "%d", $4/1048576 }'; }
FREE_GB="$(free_gb)"
case "$FREE_GB" in
  ''|*[!0-9]*) say_fail "could not parse free space from 'df -Pk $REPO'"; FREE_GB=unknown ;;
  *) [ "$FREE_GB" -ge "$MIN_FREE_GB" ] || say_fail "need >= $MIN_FREE_GB GB free, have $FREE_GB GB" ;;
esac
MEM_TOTAL_KB="$(awk '/^MemTotal:/{print $2}' /proc/meminfo 2>/dev/null)"
MEM_FREE_KB="$(awk '/^MemFree:/{print $2}' /proc/meminfo 2>/dev/null)"
case "$MEM_TOTAL_KB" in
  ''|*[!0-9]*) say_fail "could not read MemTotal from /proc/meminfo" ;;
  *)
    [ "$MEM_TOTAL_KB" -ge 25165824 ] || say_fail "need >= 24 GiB physical memory (a heap plus overhead, stages run one after the other), MemTotal is $MEM_TOTAL_KB kB"
    # The stages run sequentially, so the largest heap counts. Keep 6 GiB for Windows, the file cache and JVM non-heap memory.
    MAX_HEAP_MIB=$ER_HEAP_MIB; [ "$SPARK_HEAP_MIB" -le "$MAX_HEAP_MIB" ] || MAX_HEAP_MIB=$SPARK_HEAP_MIB
    [ $(( MAX_HEAP_MIB * 1024 + 6291456 )) -le "$MEM_TOTAL_KB" ] || say_fail "heap too large: largest requested heap ${MAX_HEAP_MIB} MiB + 6 GiB safety margin exceeds physical memory (MemTotal $MEM_TOTAL_KB kB); maximum allowed heap here is $(( MEM_TOTAL_KB / 1024 - 6144 )) MiB" ;;
esac
case "$MEM_FREE_KB" in ''|*[!0-9]*) ;; *) [ "$MEM_FREE_KB" -ge 10485760 ] || echo "WARNING: MemFree is only $MEM_FREE_KB kB (< 10 GiB); close other programs (file cache may inflate this on Windows)" ;; esac
case "$MEM_FREE_KB" in ''|*[!0-9]*) ;; *) [ "$MEM_FREE_KB" -ge $(( ER_HEAP_MIB > SPARK_HEAP_MIB ? ER_HEAP_MIB * 1024 : SPARK_HEAP_MIB * 1024 )) ] || echo "WARNING: MemFree ($MEM_FREE_KB kB) is below the largest heap ($ER_HEAP/$SPARK_HEAP); the JVM may page or the OS may evict file cache; close other programs" ;; esac
if [ "$REQUIRE_CLEAN" -eq 1 ]; then
  [ -z "$(git status --short)" ] || say_fail "--require-clean given and git status is not clean"
fi
CODEVER="$(git rev-parse HEAD 2>/dev/null)" || say_fail "git rev-parse HEAD failed"
DIRTY="$(git status --short | wc -l)"

echo "== plan: ER er-policy-v3 + Spark + M1 check, size $SIZE"
echo "   configuration   ${HEAP_NOTE#configuration }"
echo "   repo            $REPO"
echo "   git HEAD        $CODEVER  (uncommitted paths: $DIRTY; recorded in evidence/environment.txt)"
echo "   source run      $SRC_CUR  (read-only)"
echo "   new run dir     $RUNROOT  (new, never overwritten)"
echo "   ER jar          $EJAR"
echo "   ER command      java -Xmx$ER_HEAP -cp <ER jar> scholarchain.er.cli.ResolveCli --works .../er-in/works --profiles .../er-in/profiles --candidates .../er-in/candidates --policy er-policy-v3 --snapshot $SNAPSHOT --code-version $CODEVER --decided-at $DECIDED_AT --attempt 1 --output $RUNROOT/er-out"
echo "   Spark           java -Xmx$SPARK_HEAP -Dspark.master=local[4] ... Launcher.java --settings $RUNROOT/$SIZE.v3.json   (same settings as the earlier $SIZE v2 run; erDecisions -> new ER output)"
echo "   M1 check        python experiments/eval/scripts/eval_g2_graph.py --m1-only --no-frozen-check --label $M1_LABEL --run-dir <new Spark run dir>   (-> experiments/eval/m1/$M1_LABEL/raw)"
echo "   time bounds     ER $ER_TIMEOUT_S s, Spark $SPARK_TIMEOUT_S s, M1 $M1_TIMEOUT_S s (a stage that hits its bound is recorded as exit 124 and kept)"
echo "   disk            free ${FREE_GB} GB, need >= $MIN_FREE_GB GB at start and at each stage start; memory total ${MEM_TOTAL_KB} kB, free ${MEM_FREE_KB} kB; Java major ${JMAJ:-unknown}"
if [ "$fail" -ne 0 ]; then echo "preflight FAILED, nothing written"; exit 1; fi
if [ "$DRY" -eq 1 ]; then echo "dry run: preflight passed; no run directory created, no job started"; exit 0; fi

# ---------------------------------------------------------------- run directory and helpers
mkdir "$RUNROOT" || { echo "cannot create $RUNROOT"; exit 1; }   # plain mkdir: fails if it exists
mkdir -p "$LOGS" "$EV" || exit 1
TIMINGS=$RUNROOT/timings.tsv
EXITS=$RUNROOT/exit-codes.tsv
printf 'name\tevent\tepoch_s\tutc\n' > "$TIMINGS"
printf 'name\texit\n' > "$EXITS"
stamp() { printf '%s\t%s\t%s\t%s\n' "$1" "$2" "$(date +%s)" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" >> "$TIMINGS"; }
ABORT=0
# run_stage NAME LOGFILE COMMAND...   stdout and stderr go to LOGFILE; the exit code is recorded; a failure stops later stages.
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
need_free() {  # need_free GB : fail the stage when the drive has less than GB free
  local f; f="$(free_gb)"
  case "$f" in ''|*[!0-9]*) echo "cannot read free space"; return 1 ;; esac
  [ "$f" -ge "$1" ] || { echo "free space $f GB < $1 GB: stopping"; return 1; }
  echo "free space $f GB (>= $1 GB)"
}

stamp whole-run start
{
  echo "git HEAD: $CODEVER"
  echo "git status --short:"; git status --short
  echo "git diff HEAD --stat:"; git diff HEAD --stat
  java -version 2>&1
  echo "free GB on repo drive: $FREE_GB"
  grep -E 'MemTotal|MemFree' /proc/meminfo
  echo "nproc: $(nproc)"
  echo "size: $SIZE"
  echo "run directory: $RUNROOT"
  echo "source Hadoop run (read-only): $SRC_CUR"
  echo "policy: er-policy-v3 (ER jar resource $POLICY_RES)"
  echo "decided-at: $DECIDED_AT  snapshot: $SNAPSHOT  attempt: 1"
  echo "Region: none (local run, no AWS)"
  echo "dataset snapshot: dblp-2026-11-01 + enrichment 2026-11-16 (as the source run)"
  echo "ER heap: $ER_HEAP"
  echo "Spark heap: $SPARK_HEAP"
  echo "configuration: $CONFIG"
  [ "$CONFIG" = baseline-8g ] || echo "NOTE: HEAP-SENSITIVITY run. Not the 8g baseline; report it only as a heap-sensitivity result."
  echo "resource limits: ER -Xmx$ER_HEAP, Spark -Xmx$SPARK_HEAP local[4], time bounds ER ${ER_TIMEOUT_S}s Spark ${SPARK_TIMEOUT_S}s"
} > "$EV/environment.txt" 2>&1
sha256sum "$EJAR" "$SJAR" > "$EV/jar-sha256.txt"
unzip -p "$EJAR" "$POLICY_RES" 2>/dev/null | sha256sum | sed "s#-#jar:$POLICY_RES#" >> "$EV/jar-sha256.txt"
{ echo "jar-currency check (a) policy resource sha256 jar=$JAR_POLICY_SHA repo=$REPO_POLICY_SHA : equal"
  echo "jar-currency check (b) no file under modules/entity-resolution/src/main or modules/core/src/main newer than the ER jar: passed"; } > "$EV/jar-currency.txt"
# Digest of the compiled classes Spark actually runs from (spark-cp.txt names classes directories, not the jar).
for d in modules/spark/target/scala-3.3.6/classes modules/core/target/scala-3.3.6/classes; do
  printf '%s  %s\n' "$(cd "$REPO/$d" 2>/dev/null && find . -type f | sort | xargs sha256sum 2>/dev/null | sha256sum | cut -d' ' -f1)" "classes-digest:$d" >> "$EV/jar-sha256.txt"
done
cp -p "$SPARKCP" "$EV/spark-cp.txt"

# ---------------------------------------------------------------- stage 1: ER inputs (copy + verification)
er_inputs() {
  need_free "$MIN_FREE_GB" || return 1
  if [ -n "$FROZEN_LIST" ]; then
    echo "verifying the source Hadoop outputs against the frozen list $FROZEN_LIST"
    ( cd "$SRC_ROOT/curated" && sha256sum -c --quiet "$FROZEN_LIST" ) || { echo "SOURCE OUTPUTS DIFFER FROM THE FROZEN LIST"; return 1; }
    echo "frozen list verified"
  fi
  mkdir -p "$RUNROOT/er-in/works" "$RUNROOT/er-in/profiles" "$RUNROOT/er-in/candidates" || return 1
  cp -r "$SRC_CUR/dblp-extract/works" "$RUNROOT/er-in/works/dblp-extract" || return 1
  cp -r "$SRC_CUR/source-normalize/works" "$RUNROOT/er-in/works/source-normalize" || return 1
  cp -r "$SRC_CUR/source-normalize/profiles/." "$RUNROOT/er-in/profiles/" || return 1
  cp -r "$SRC_CUR/match-candidates/match-candidates/." "$RUNROOT/er-in/candidates/" || return 1
  ( cd "$RUNROOT/er-in" && find . -type f ! -name '*.crc' | sort | xargs sha256sum ) > "$EV/er-input.sha256" || return 1
  echo "er-input digests: $(wc -l < "$EV/er-input.sha256") files"
  if [ -d "$PRIOR_ERIN" ]; then
    if diff -rq "$PRIOR_ERIN" "$RUNROOT/er-in"; then
      echo "er-in is byte-identical to the earlier run's er-in ($PRIOR_ERIN)"
    else
      echo "ER INPUTS DIFFER FROM THE EARLIER RUN'S er-in"; return 1
    fi
  fi
}
run_stage er-inputs "$LOGS/er-inputs.log" er_inputs

# ---------------------------------------------------------------- stage 2: ER with er-policy-v3 (deterministic, NO LLM, -Xmx$ER_HEAP; 8g = baseline)
er_stage() {
  need_free "$MIN_FREE_GB" || return 1
  mkdir -p "$RUNROOT/er-out" || return 1
  timeout -k 60 "$ER_TIMEOUT_S" java -Xmx"$ER_HEAP" -cp "$EJAR" scholarchain.er.cli.ResolveCli \
    --works "$RUNROOT/er-in/works" --profiles "$RUNROOT/er-in/profiles" --candidates "$RUNROOT/er-in/candidates" \
    --policy er-policy-v3 --snapshot "$SNAPSHOT" --code-version "$CODEVER" \
    --decided-at "$DECIDED_AT" --attempt 1 --output "$RUNROOT/er-out" || return $?
  # The output must say it was produced by er-policy-v3, otherwise the run is not what was asked for.
  grep -q '"policyVersion": *"er-policy-v3"' "$RUNROOT/er-out/summary.json" || { echo "summary.json does not say er-policy-v3"; return 1; }
}
run_stage er "$LOGS/er-run.log" er_stage

# ---------------------------------------------------------------- stage 3: Spark v2 template settings (as the earlier run, new ER decisions)
cat > "$RUNROOT/$SIZE.v3.json" <<EOF
{
  "settingsVersion": "spark-job-settings-v2",
  "codeVersion": "$CODEVER",
  "attempt": 1,
  "writeRunPointer": true,
  "snapshot": "$SNAPSHOT",
  "inputs": {
    "works": [
      "file:///$SRC_CUR/dblp-extract/works/",
      "file:///$SRC_CUR/source-normalize/works/"
    ],
    "teams": ["file:///$SRC_CUR/team-pairs/teams/"],
    "pairs": ["file:///$SRC_CUR/team-pairs/pairs/"],
    "oversizeTeams": ["file:///$SRC_CUR/team-pairs/oversize-teams/"],
    "venues": [
      "file:///$SRC_CUR/dblp-extract/venues/",
      "file:///$SRC_CUR/source-normalize/venues/"
    ],
    "institutions": ["file:///$SRC_CUR/source-normalize/institutions/"],
    "topics": ["file:///$SRC_CUR/source-normalize/topics/"],
    "erDecisions": ["file:///$RUNROOT/er-out/decisions.jsonl"]
  },
  "outputRoot": "file:///$G/",
  "checkpointDir": "file:///$RUNROOT/artifact/checkpoints/$SIZE/",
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
  need_free "$MIN_FREE_GB" || return 1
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
  CP="$(cat "$SPARKCP")"
  timeout -k 60 "$SPARK_TIMEOUT_S" java -Xmx"$SPARK_HEAP" -Dspark.master='local[4]' -Dspark.driver.host=localhost -Dspark.ui.enabled=false \
    --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED \
    --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED \
    --add-opens=java.base/java.net=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
    --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED \
    --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
    --add-opens=java.base/sun.nio.cs=ALL-UNNAMED --add-opens=java.base/sun.security.action=ALL-UNNAMED \
    --add-opens=java.base/sun.util.calendar=ALL-UNNAMED -Djdk.reflect.useDirectMethodHandle=false \
    -Dio.netty.tryReflectionSetAccessible=true \
    -cp "$CP" "$LAUNCHER" --settings "$RUNROOT/$SIZE.v3.json"
}
run_stage spark-v3 "$LOGS/spark-run-v3.log" spark_stage

# ---------------------------------------------------------------- stage 4: G2 M1 check on the new Spark run (reads only; new files)
m1_stage() {
  local RD
  RD="$(ls -d "$G"/run=run_v1_* 2>/dev/null | head -n 1)"
  [ -n "$RD" ] && [ -d "$RD" ] || { echo "no Spark run directory under $G"; return 1; }
  timeout -k 60 "$M1_TIMEOUT_S" python "$REPO/experiments/eval/scripts/eval_g2_graph.py" --m1-only --no-frozen-check --label "$M1_LABEL" --run-dir "$RD"
}
run_stage m1-check "$LOGS/m1-check.log" m1_stage

stamp whole-run end

# ---------------------------------------------------------------- final step: evidence (runs even after a failure)
cp -p "$RUNROOT/$SIZE.v3.json" "$TIMINGS" "$EXITS" "$EV/" 2>/dev/null
cp -p "$LOGS"/* "$EV/" 2>/dev/null
cp -p "$RUNROOT/er-out/summary.json" "$EV/er-summary.json" 2>/dev/null
for f in run-stats run-metrics run-manifest; do
  cp -p "$G"/run=*/run/$f.json "$EV/spark-$f.json" 2>/dev/null
done
cp -p "$G"/_pointers/scope=bounded/snapshot="$SNAPSHOT"/attempt=1.json "$EV/spark-pointer-attempt1.json" 2>/dev/null
{ echo "ER runId:"; sed -n 's/.*"runId": *"\([^"]*\)".*/\1/p' "$RUNROOT/er-out/summary.json" 2>/dev/null | head -n 1
  echo "Spark run directory:"; ls -d "$G"/run=run_v1_* 2>/dev/null
  echo "M1 output: experiments/eval/m1/$M1_LABEL/raw"
  echo "configuration: $CONFIG (ER heap $ER_HEAP, Spark heap $SPARK_HEAP)"; } > "$EV/run-ids.txt"
du -sk "$RUNROOT/er-in" "$RUNROOT/er-out" "$G" > "$EV/disk-usage-kib.txt" 2>&1
df -k "$REPO" >> "$EV/disk-usage-kib.txt" 2>&1
( cd "$RUNROOT" && find er-out graph -type f ! -name '*.crc' 2>/dev/null | sort | xargs sha256sum ) > "$EV/outputs.sha256" 2>&1
( cd "$EV" && find . -type f ! -name SHA256SUMS | sort | xargs sha256sum > SHA256SUMS )
echo "DONE ($HEAP_NOTE). exit codes:"; cat "$EXITS"
echo "Evidence directory to hand back: $EV"
echo "M1 check output (if it ran): experiments/eval/m1/$M1_LABEL/raw   [$CONFIG]"
