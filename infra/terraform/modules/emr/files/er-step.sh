#!/usr/bin/env bash
# er-step.sh -- entity-resolution wrapper step for the bounded pipeline (Phase 15 D-01 item 6).
#
# Runs on the EMR PRIMARY node as a command-runner.jar step, between the Hadoop jobs and Spark:
#   1. copies this run's match inputs from S3 to local disk (the ER CLI reads local java.nio paths),
#   2. runs scholarchain.er.cli.ResolveCli from the packaged entity-resolution assembly jar with the
#      deterministic policy and NO model client (ErCli.resolver builds the adjudicator with no client:
#      Bedrock adjudication is off by construction, and the EMR role holds no Bedrock grant unless
#      allow_adjudication_bedrock is set),
#   3. copies decisions.jsonl, errors.jsonl and summary.json to the curated run prefix.
#
# FIXED CODE. Nothing from the execution input is interpolated into shell text: every variable part is
# a positional argument ($1..$10), validated below against a narrow pattern and always quoted. The
# script is uploaded by Terraform (modules/emr) and run by the step as:
#   bash -c 'd=$(mktemp -d) && aws s3 cp "$1" "$d/er-step.sh" && exec bash "$d/er-step.sh" "${@:2}"' _ <script-uri> <args...>
#
# Positional arguments:
#   $1 REGION        AWS Region, for example us-east-1
#   $2 RUN_URI       s3://<curated bucket>/curated/env=<env>/scope=<scope>/run=<run segment>/  (the Hadoop run dir)
#   $3 ER_JAR_URI    s3:// URI of scholarchain-entity-resolution-<sha>.jar (SHA-versioned, package.sh)
#   $4 SNAPSHOT      dataset snapshot label (core SnapshotLabel rule)
#   $5 CODE_VERSION  Git SHA of the packaged commit
#   $6 DECIDED_AT    ISO-8601 instant the decisions are stamped with (a human-chosen constant, for determinism)
#   $7 POLICY        policy version resource name, for example er-policy-v2
#   $8 OUT_URI       s3:// prefix for the ER outputs, for example <RUN_URI>entity-resolution/
#   $9 ATTEMPT       positive integer (a deliberate rerun of identical inputs increments it)
#   $10 ER_HEAP      OPTIONAL JVM heap of ResolveCli, 4g to 10g (default 8g). ResolveCli is in-memory (about 4-5 GB
#                    typical at the 100k size, more on a clustered subset). The primary node (m5.xlarge) has 16 GiB;
#                    the YARN and HDFS daemons of cluster H stay up next to the step, so 10g is the ceiling.
#
# Hadoop layout read (modules/hadoop README "Outputs", HadoopPipeline.scala):
#   works      <RUN_URI>dblp-extract/works/  and  <RUN_URI>source-normalize/works/
#   profiles   <RUN_URI>source-normalize/profiles/   (absent when no enrichment input: empty dir)
#   candidates <RUN_URI>match-candidates/match-candidates/   (absent when blocking found no block: empty dir)
#
# Exit codes: 0 ok; 2 usage or validation; the ResolveCli exit code otherwise (1 usage/input,
# 3 written with record errors). Outputs are copied back even when the CLI exits 3, so the errors
# can be inspected; the step then still fails.

set -Eeuo pipefail

die() {
  printf 'ER-STEP FAIL: %s\n' "$1" >&2
  exit "${2:-2}"
}

[ "$#" -eq 9 ] || [ "$#" -eq 10 ] || die "expected 9 or 10 arguments, got $#"

REGION="$1"
RUN_URI="$2"
ER_JAR_URI="$3"
SNAPSHOT="$4"
CODE_VERSION="$5"
DECIDED_AT="$6"
POLICY="$7"
OUT_URI="$8"
ATTEMPT="$9"
ER_HEAP="${10:-8g}"

[[ "$REGION" =~ ^[a-z]{2}-[a-z]+-[0-9]$ ]] || die "bad region"
[[ "$RUN_URI" =~ ^s3://[a-z0-9][a-z0-9.-]{2,62}/[A-Za-z0-9._=/-]+/$ ]] || die "bad run uri"
[[ "$ER_JAR_URI" =~ ^s3://[a-z0-9][a-z0-9.-]{2,62}/[A-Za-z0-9._=/-]+\.jar$ ]] || die "bad jar uri"
[[ "$SNAPSHOT" =~ ^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$ ]] || die "bad snapshot label"
[[ "$CODE_VERSION" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || die "bad code version"
[[ "$DECIDED_AT" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$ ]] || die "bad decided-at (want 2026-11-14T00:00:00Z)"
[[ "$POLICY" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || die "bad policy version"
[[ "$OUT_URI" =~ ^s3://[a-z0-9][a-z0-9.-]{2,62}/[A-Za-z0-9._=/-]+/$ ]] || die "bad output uri"
[[ "$ATTEMPT" =~ ^[1-9][0-9]{0,2}$ ]] || die "bad attempt"
[[ "$ER_HEAP" =~ ^([4-9]|10)g$ ]] || die "bad ER heap (want 4g to 10g)"
# The checks run on the part after the s3:// scheme (the scheme itself holds a //). Before this
# change the RUN_URI check matched the scheme and refused every valid URI.
case "${RUN_URI#s3://}" in */../* | *//*) die "run uri may not contain .. or //" ;; esac
case "${OUT_URI#s3://}" in */../* | *//*) die "output uri may not contain .. or //" ;; esac

# Java gate (Phase 15 incident 15-INC-03, D-38). The ER assembly is compiled for Java 17 (class file
# 61). The primary node's PATH default `java` was Java 8 in the final run, so a bare `java` failed with
# UnsupportedClassVersionError. This step therefore NEVER runs a bare `java`: it resolves one explicit
# binary of major version 17 or newer, fails fast (exit 2) when there is none, and launches only that.
#   1. "$JAVA_HOME/bin/java" when JAVA_HOME is set and reports major >= 17;
#   2. else the first of the fallback homes below that reports major >= 17. The list is
#      ER_JAVA_FALLBACK_HOMES (space separated; a test hook, empty = no fallback), default:
#        /usr/lib/jvm/jre-17   (AWS EMR Release Guide, "Override the JVM", hadoop-env example, EMR on EC2)
#        /usr/lib/jvm/java-17-amazon-corretto.x86_64 and .aarch64  (AWS EMR Serverless guide, "Using Java 17";
#                              NOT confirmed in EMR on EC2 documentation, so only tried, never assumed)
#        /usr/lib/jvm/java-17-amazon-corretto  (unverified generic Corretto 17 link, only tried)
#   Every candidate is accepted only after `java -version` reports 17 or newer, so a wrong path is skipped.

# java_major <java binary>: prints the major version (1.8.0_392 -> 8, 17.0.9 -> 17, 17 -> 17, 21-ea -> 21).
java_major() {
  local out v
  out="$("$1" -version 2>&1 </dev/null)" || return 1
  v="$(printf '%s\n' "$out" | sed -n 's/.*version "\([^"]*\)".*/\1/p' | head -n 1)"
  [ -n "$v" ] || return 1
  case "$v" in 1.*) v="${v#1.}" ;; esac
  v="${v%%[!0-9]*}"
  [[ "$v" =~ ^[0-9]+$ ]] || return 1
  printf '%s' "$v"
}

resolve_java() {
  local -a homes=()
  local -a fallbacks=()
  local h major
  JAVA_BIN=""
  JAVA_FOUND=""
  [ -z "${JAVA_HOME:-}" ] || homes+=("$JAVA_HOME")
  read -r -a fallbacks <<<"${ER_JAVA_FALLBACK_HOMES-/usr/lib/jvm/jre-17 /usr/lib/jvm/java-17-amazon-corretto.x86_64 /usr/lib/jvm/java-17-amazon-corretto.aarch64 /usr/lib/jvm/java-17-amazon-corretto}"
  homes+=(${fallbacks[@]+"${fallbacks[@]}"})
  for h in "${homes[@]}"; do
    if [ ! -x "$h/bin/java" ]; then
      JAVA_FOUND+=" $h/bin/java=absent"
      continue
    fi
    if major="$(java_major "$h/bin/java")"; then
      JAVA_FOUND+=" $h/bin/java=major-$major"
      if [ "$major" -ge 17 ]; then
        JAVA_BIN="$h/bin/java"
        return 0
      fi
    else
      JAVA_FOUND+=" $h/bin/java=version-unreadable"
    fi
  done
  return 1
}

if ! resolve_java; then
  path_java="$(command -v java 2>/dev/null || true)"
  path_ver="none"
  if [ -n "$path_java" ]; then path_ver="major-$(java_major "$path_java" || printf 'unreadable')"; fi
  die "no Java 17 or newer found (ResolveCli is class file 61); tried:${JAVA_FOUND:- nothing}; PATH default ${path_java:-none} is $path_ver"
fi
printf 'ER-STEP: java=%s\n' "$JAVA_BIN"

export AWS_DEFAULT_REGION="$REGION"
export AWS_PAGER=""

if [ -d /mnt ] && [ -w /mnt ]; then BASE=/mnt; else BASE=/tmp; fi
W="$(mktemp -d "$BASE/er-step.XXXXXX")"
trap 'rm -rf "$W"' EXIT

mkdir -p "$W/works/dblp-extract" "$W/works/source-normalize" "$W/profiles" "$W/candidates" "$W/out"

printf 'ER-STEP: start run=%s policy=%s\n' "$RUN_URI" "$POLICY"

# copy_in <source prefix> <local dir>: recursive copy; a missing prefix leaves the directory empty.
copy_in() {
  aws s3 cp --only-show-errors --recursive "$1" "$2" || die "copy of $1 failed" 4
}

copy_in "${RUN_URI}dblp-extract/works/" "$W/works/dblp-extract"
copy_in "${RUN_URI}source-normalize/works/" "$W/works/source-normalize"
copy_in "${RUN_URI}source-normalize/profiles/" "$W/profiles"
copy_in "${RUN_URI}match-candidates/match-candidates/" "$W/candidates"
aws s3 cp --only-show-errors "$ER_JAR_URI" "$W/er.jar" || die "copy of the ER jar failed" 4

n_works="$(find "$W/works" -type f | wc -l | tr -d '[:space:]')"
n_cands="$(find "$W/candidates" -type f | wc -l | tr -d '[:space:]')"
printf 'ER-STEP: input files works=%s candidates=%s\n' "$n_works" "$n_cands"
[ "$n_works" -gt 0 ] || die "no works files under ${RUN_URI}: the Hadoop stages did not write works" 4

rc=0
"$JAVA_BIN" "-Xmx${ER_HEAP}" -cp "$W/er.jar" scholarchain.er.cli.ResolveCli \
  --works "$W/works" --profiles "$W/profiles" --candidates "$W/candidates" \
  --policy "$POLICY" --snapshot "$SNAPSHOT" --code-version "$CODE_VERSION" \
  --decided-at "$DECIDED_AT" --attempt "$ATTEMPT" --output "$W/out" || rc=$?
printf 'ER-STEP: ResolveCli exit=%s\n' "$rc"

if [ -f "$W/out/decisions.jsonl" ]; then
  aws s3 cp --only-show-errors --recursive "$W/out" "$OUT_URI" || die "copy of the ER outputs to $OUT_URI failed" 4
  printf 'ER-STEP: wrote %s\n' "$OUT_URI"
fi
[ "$rc" -eq 0 ] || die "ResolveCli exited $rc (1 usage or input error, 3 written with record errors)" "$rc"
printf 'ER-STEP: done\n'
