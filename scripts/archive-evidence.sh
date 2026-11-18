#!/usr/bin/env bash
# archive-evidence.sh -- gather the run evidence into one versioned, checksummed directory (Phase 13
# reproduction script).
# Owner: infra-engineer (scripts/**). Operator: NONE among the agents (docs/agents.md): only the human
# or the orchestrator runs it. By default it only COPIES local files; it makes no cloud call.
#
# USAGE
#   bash scripts/archive-evidence.sh [--env dev] [--test-reports DIR]... [--experiment-dir DIR]...
#        [--cloudwatch-queries FILE --cloudwatch-hours N]
#        [--upload-s3 s3://BUCKET/PREFIX/ --approval-ref REF]
#        [--write-marker] [--dry-run]
#   bash scripts/archive-evidence.sh --help
#
# WHAT IT GATHERS (from $SCHOLARCHAIN_OPS_DIR/<env>/ unless noted; whatever exists, nothing invented)
#   test-reports/    JUnit XML under */target/test-reports/ (modules, tests, root) and any --test-reports
#                    DIR; the marker .claude/.last-test-run
#   plan/            plan.sha256, plan-manifest.env, plan-summary.txt, plan-actions.tsv,
#                    apply-record.env, contract-outputs.json of every plan directory
#   outputs/         outputs.json (contract outputs; no secret values by design)
#   packages/        package-*/ manifests: image digests, jar checksums
#   pipeline/        pipeline-*/ approved-bundle.txt, pipeline-evidence.env, input.json
#   fixture-load/    fixture-load-*/ approved-bundle.txt, fixture-files.sha256, fixture-load-evidence.env
#   experiments/     experiments/*/ run records, manifest copies, step logs; plus any --experiment-dir
#   smoke/           smoke-*.txt
#   cleanup/         cleanup-*/ inventories and reports (not plan files)
#   releases/        reports/releases/**       (repository, release manifests)
#   deployments/     reports/deployments/**    (repository, deployment reports)
#   metrics/         optional read-only CloudWatch exports (below)
#   NEVER INCLUDED: terraform state (*.tfstate*), plan files (*.tfplan, plan.txt, plan.log), .env*,
#   *.tfvars, keys and certificates (*.pem, *.key, *.p12), files named credentials* or *secret*,
#   symbolic links, and Terraform operations logs (apply.log, *apply*.log, *destroy*.log, crash*.log,
#   terraform*.log: they print outputs and resource attributes that can be sensitive; the evidence of
#   an apply is apply-record.env and plan-summary.txt). Each candidate is copied once into a private
#   staging directory and the COPY is scanned for credential patterns (AKIA/ASIA key ids, private keys,
#   bearer tokens, <keyId>~<secret> tokens, aws_secret_access_key, and the AWS CLI / IAM Identity Center
#   token-cache fields accessToken, refreshToken, clientSecret, session and security tokens); a *.gz file
#   (the EMR step logs) is decompressed with gzip -dc and the plain text is scanned, and a .gz file that
#   cannot be decompressed counts as a hit (it cannot be scanned); ONE hit
#   refuses the whole run (exit 3) before anything is written, and the hit's path is printed (never its
#   content). The archive is copied from the scanned copies.
#   --test-reports DIR and --experiment-dir DIR are confined: a real directory (no link, no '..').
#   --test-reports: tests/** (not git-ignored), **/target/**/test-reports/**, or <ops>/<env>/test-reports/**.
#   --experiment-dir: experiments/** or <ops>/<env>/experiments/**. The .git and .claude trees, other
#   repository paths and the rest of the ops directory are refused (exit 3). GitHub tokens (ghp_, gho_,
#   ghs_, ghu_, ghr_, github_pat_) are credential patterns. The CloudWatch queries file and export are
#   scanned too (the export before it is copied into the archive).
#
# OUTPUT: $SCHOLARCHAIN_OPS_DIR/evidence/<sha12>-<UTC>/ (sha12 = first 12 characters of HEAD)
#   <kind>/...        the copied files, same relative names
#   ARCHIVE.env       commit, tree_dirty, environment, Region, UTC time, file and byte counts, per-kind
#                     counts, excluded files, options used
#   SHA256SUMS        sha256  path  for every file except itself (check: sha256sum -c SHA256SUMS)
#   The directory is created new; an existing one is refused (never merged). Size limit
#   $SCHOLARCHAIN_ARCHIVE_MAX_MB (default 200).
#
# OPTIONS
#   --cloudwatch-queries FILE   optional. A JSON file of CloudWatch metric-data-queries (the input of
#                               `aws cloudwatch get-metric-data --metric-data-queries file://FILE`),
#                               at most 100 KB, no credentials. Runs ONE read-only call with the
#                               human's identity; the result is stored as metrics/get-metric-data.json.
#   --cloudwatch-hours N        window in hours ending now (1 to 720; default 24). GNU date is needed.
#   --upload-s3 URI             optional, off unless given. Uploads the finished directory to
#                               URI<sha12>-<UTC>/ with s3api put-object --if-none-match '*' (an existing
#                               object is never overwritten). URI is an approved archive prefix OUTSIDE
#                               the environment's own buckets: a bucket named scholarchain-dev-* or
#                               scholarchain-staging-* is refused, because the full cleanup empties
#                               them. Needs --approval-ref (where the human approved the location).
#   --write-marker              optional, off unless given. Writes the marker
#                               $SCHOLARCHAIN_OPS_DIR/<env>/evidence-archived.env with archive_location=
#                               (the S3 URI when uploaded, else the local directory), archived_utc,
#                               commit and the sha256 of SHA256SUMS. scripts/cleanup.sh reads exactly
#                               this marker before it empties buckets. An earlier marker is kept as
#                               evidence-archived.env.prev-<UTC>. The human, not an agent, decides
#                               to write it: it says "the evidence is safe" (docs/agents.md, cleanup
#                               row: graded evidence stays until the instructor approves its location).
#   --dry-run                   list what would be gathered and the commands that would run; copy and
#                               write nothing; call nothing.
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       only for --cloudwatch-queries / --upload-s3: the human's own SSO
#                                     profile (cloudwatch:GetMetricData; s3:PutObject on the archive
#                                     prefix). Nothing else reads AWS.
#   SCHOLARCHAIN_OPS_DIR              default .ops.
#   SCHOLARCHAIN_ARCHIVE_MAX_MB       size limit (200).
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID, SCHOLARCHAIN_AWS_TIMEOUT_S
#
# ROLLBACK: nothing is deleted or overwritten. A bad archive is superseded by running the script
#   again (a new directory); removing a directory or an uploaded object is a human decision.
# EXIT CODES: 0 done | 2 usage error | 3 precondition refused (existing directory, secret pattern,
#   size limit, unsafe upload prefix, staging real run) | 5 the SHA256SUMS check failed | 6 a cloud call
#   timed out | 1 unexpected failure

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init archive-evidence.sh "${BASH_SOURCE[0]}"

SC_ENV="dev"
TEST_DIRS=()
EXP_DIRS=()
CW_FILE=""
CW_HOURS=24
UPLOAD_URI=""
APPROVAL_REF=""
WRITE_MARKER=0
MAX_MB="${SCHOLARCHAIN_ARCHIVE_MAX_MB:-200}"

while [ $# -gt 0 ]; do
  case "$1" in
    --help | -h)
      sc_help "$SC_SELF"
      trap - EXIT ERR
      exit 0
      ;;
    --dry-run)
      SC_DRY_RUN=1
      shift
      ;;
    --write-marker)
      WRITE_MARKER=1
      shift
      ;;
    --env | --test-reports | --experiment-dir | --cloudwatch-queries | --cloudwatch-hours | --upload-s3 | --approval-ref)
      [ $# -ge 2 ] || sc_usage_error "$1 needs a value"
      case "$1" in
        --env) SC_ENV="$2" ;;
        --test-reports) TEST_DIRS+=("$2") ;;
        --experiment-dir) EXP_DIRS+=("$2") ;;
        --cloudwatch-queries) CW_FILE="$2" ;;
        --cloudwatch-hours) CW_HOURS="$2" ;;
        --upload-s3) UPLOAD_URI="$2" ;;
        --approval-ref) APPROVAL_REF="$2" ;;
      esac
      shift 2
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
sc_refuse_staging "archive-evidence"
printf '%s' "$MAX_MB" | grep -Eq '^[1-9][0-9]{0,4}$' || sc_usage_error "SCHOLARCHAIN_ARCHIVE_MAX_MB must be a whole number"
printf '%s' "$CW_HOURS" | grep -Eq '^[1-9][0-9]{0,2}$' && [ "$CW_HOURS" -le 720 ] || sc_usage_error "--cloudwatch-hours must be 1 to 720"
if [ -n "$UPLOAD_URI" ]; then
  [[ "$UPLOAD_URI" =~ ^s3://([a-z0-9][a-z0-9.-]{2,62})/([A-Za-z0-9._=/-]+/)$ ]] || sc_usage_error "--upload-s3 must look like s3://bucket/prefix/ (with a prefix and a trailing slash)"
  UP_BUCKET="${BASH_REMATCH[1]}"
  UP_PREFIX="${BASH_REMATCH[2]}"
  case "$UP_BUCKET" in
    scholarchain-dev-* | scholarchain-staging-*) sc_die "$SC_E_REFUSED" "--upload-s3: bucket $UP_BUCKET belongs to an environment the full cleanup empties; use an archive bucket outside it" ;;
  esac
  [[ "$APPROVAL_REF" =~ ^[A-Za-z0-9._/#:-]{3,200}$ ]] || sc_usage_error "--upload-s3 needs --approval-ref (where the human approved the archive location)"
fi
if [ -n "$CW_FILE" ]; then
  CW_ABS="$(sc_abs_path "$CW_FILE")"
  [ -f "$CW_ABS" ] && [ ! -L "$CW_ABS" ] || sc_die "$SC_E_REFUSED" "--cloudwatch-queries is not a regular file: $CW_FILE"
  [ "$(wc -c <"$CW_ABS" | tr -d '[:space:]')" -le 102400 ] || sc_die "$SC_E_REFUSED" "--cloudwatch-queries is larger than 100 KB"
fi
OPS="$(sc_ops_dir)"
case "$OPS" in /* | [A-Za-z]:*) OPS_ABS="$OPS" ;; *) OPS_ABS="$SC_ROOT/$OPS" ;; esac
E="$OPS_ABS/$SC_ENV"
sc_info "environment=$SC_ENV dry_run=$SC_DRY_RUN ops=$OPS"

sc_step git
sc_require_tools git
COMMIT="$(sc_git_sha)"
SHA12="${COMMIT:0:12}"
TREE_DIRTY=false
if sc_tree_is_dirty; then
  TREE_DIRTY=true
  sc_warn "the working tree is dirty: the archive records tree_dirty=true"
fi
STAMP="$(sc_utc_stamp)"
ARCH="$OPS_ABS/evidence/${SHA12}-${STAMP}"

# ---- candidate files -----------------------------------------------------------------------------
sc_step collect
LIST="$(mktemp)"
sc_on_cleanup "rm -f '$LIST'"
EXCLUDED=0

# excluded_name <file name>: never copied.
excluded_name() {
  case "$1" in
    *.tfstate | *.tfstate.* | *.tfplan | plan.txt | plan.log | .env | .env.* | *.tfvars | *.tfvars.json | *.pem | *.key | *.p12 | *.pfx | credentials* | *[Ss]ecret* | *.jks) return 0 ;;
    # Operations logs of Terraform runs print outputs and resource attributes (apply.log can hold
    # values that are sensitive by their nature), so they are never evidence files; the pass/fail
    # evidence of an apply is apply-record.env and plan-summary.txt, which are gathered by name.
    apply.log | *apply*.log | destroy*.log | *destroy*.log | crash*.log | terraform*.log | *.tfplan.* | *.sso | sso-* | *.cache) return 0 ;;
  esac
  return 1
}

# confine_dir <flag> <dir> <kind>: sets CONFINED to the absolute directory and refuses unless it is a
# real directory (no link, no '..') of the right kind (13-I2-R1 m1, 13-I2-R2 m3):
#   kind=test-reports  a test-report tree: <repo>/tests/** (not git-ignored), <repo>/**/target/**/test-reports/**
#                      (build output, ignored by design), or <ops>/<env>/test-reports/**
#   kind=experiments   <repo>/experiments/** or <ops>/<env>/experiments/**
# Never accepted: the .git and .claude trees and the rest of the ops directory (terraform logs, plans).
CONFINED=""
confine_dir() {
  local flag="$1" d="$2" kind="$3" dd real root base rest rel ok=0
  dd="$(sc_abs_path "$d")"
  case "$dd" in *..*) sc_die "$SC_E_REFUSED" "$flag may not contain '..': $d" ;; esac
  [ -d "$dd" ] && [ ! -L "$dd" ] || sc_die "$SC_E_REFUSED" "$flag is not a directory: $d"
  real="$(sc_real_dir "$dd")" || sc_die "$SC_E_REFUSED" "$flag cannot be resolved: $d"
  root="$(sc_real_dir "$SC_ROOT")"
  for base in "$(sc_real_dir "$OPS_ABS" 2>/dev/null || true)" "$root/.ops"; do
    [ -n "$base" ] || continue
    case "$real" in
      "$base/"*)
        rest="${real#"$base"/}"
        [[ "$rest" =~ ^[A-Za-z0-9_-]+/${kind}(/.*)?$ ]] && ok=1
        [ "$ok" = 1 ] || sc_die "$SC_E_REFUSED" "$flag under the ops directory must be <env>/${kind}/... (the rest holds terraform logs and plans): $d"
        ;;
    esac
  done
  if [ "$ok" = 0 ]; then
    case "$real" in
      "$root"/*) rel="${real#"$root"/}" ;;
      *) sc_die "$SC_E_REFUSED" "$flag must be inside the repository or the ops directory: $d" ;;
    esac
    case "/$rel/" in
      */.git/* | */.claude/* | */.ops/*) sc_die "$SC_E_REFUSED" "$flag may not point into .git, .claude or the ops directory: $d" ;;
    esac
    if [ "$kind" = test-reports ]; then
      if [[ "$rel" =~ ^(.*/)?target/(.*/)?test-reports(/.*)?$ ]]; then
        ok=1
      elif [[ "$rel" =~ ^tests(/.*)?$ ]]; then
        if git -C "$SC_ROOT" check-ignore -q -- "$rel" 2>/dev/null; then
          sc_die "$SC_E_REFUSED" "$flag: $d is git-ignored (only build-output test-report trees may be ignored)"
        fi
        ok=1
      fi
      [ "$ok" = 1 ] || sc_die "$SC_E_REFUSED" "$flag must be a test-report tree (tests/**, **/target/**/test-reports/** or <ops>/<env>/test-reports/**): $d"
    else
      [[ "$rel" =~ ^experiments(/.*)?$ ]] && ok=1
      [ "$ok" = 1 ] || sc_die "$SC_E_REFUSED" "$flag must be inside the repository (below experiments/) or the ops directory: $d"
    fi
  fi
  CONFINED="$dd"
}

# add <kind> <base-dir> <file>: queue one regular file as <kind>/<path relative to base-dir>.
add() {
  local kind="$1" base="$2" f="$3" rel
  if [ -L "$f" ]; then
    sc_warn "skipping a symbolic link: $f"
    EXCLUDED=$((EXCLUDED + 1))
    return 0
  fi
  [ -f "$f" ] || return 0
  if excluded_name "${f##*/}"; then
    EXCLUDED=$((EXCLUDED + 1))
    printf '::info:: excluded by name: %s\n' "${f#"$base"/}"
    return 0
  fi
  rel="${f#"$base"/}"
  printf '%s\t%s\t%s\n' "$kind" "$f" "$kind/$rel" >>"$LIST"
}

# add_find <kind> <base-dir> <find args...>: queue every file the find expression matches.
add_find() {
  local kind="$1" base="$2" f
  shift 2
  [ -d "$base" ] || return 0
  while IFS= read -r f; do
    if [ -n "$f" ]; then add "$kind" "$base" "$f"; fi
  done < <(find "$base" "$@" 2>/dev/null | LC_ALL=C sort)
}

# plan directories hold other names too; pick by file name only.
add_find plan "$E" -mindepth 2 -maxdepth 2 -type f \( -name plan.sha256 -o -name plan-manifest.env -o -name plan-summary.txt -o -name plan-actions.tsv -o -name apply-record.env -o -name contract-outputs.json \)
add outputs "$E" "$E/outputs.json"
add_find packages "$E" -mindepth 2 -maxdepth 3 -type f -path '*/package-*/*' \( -name '*.env' -o -name '*.txt' -o -name '*.sha256' \)
add_find pipeline "$E" -mindepth 2 -maxdepth 2 -type f -path '*/pipeline-*/*' \( -name approved-bundle.txt -o -name pipeline-evidence.env -o -name input.json \)
# Phase 15: the per-size Spark settings that were uploaded, and the run statistics and known-neighbour
# lists collected by run-bounded-pipeline.sh start (run/run-stats.json, run/known-neighbours.json).
add_find pipeline "$E" -mindepth 3 -maxdepth 3 -type f -path '*/pipeline-*/spark-settings/*.json'
add_find pipeline "$E" -mindepth 4 -maxdepth 4 -type f -path '*/pipeline-*/run-files/run=*/*' \( -name run-stats.json -o -name known-neighbours.json \)
# Phase 15 D-03: the loaders-phase input and evidence, and the EMR step logs of cluster H and cluster S
# (<prepared dir>/emr-logs/<cluster id>/steps/<step id>/{stdout,stderr,syslog}.gz copied by `start`): the Hadoop
# pipeline report (counters) is only in these logs.
add_find pipeline "$E" -mindepth 2 -maxdepth 2 -type f -path '*/pipeline-*/*' \( -name 'loaders-input-*.json' -o -name 'loaders-evidence-*' \)
add_find pipeline "$E" -mindepth 5 -maxdepth 6 -type f -path '*/pipeline-*/emr-logs/*/steps/*'
add_find fixture-load "$E" -mindepth 2 -maxdepth 2 -type f -path '*/fixture-load-*/*' \( -name approved-bundle.txt -o -name fixture-files.sha256 -o -name fixture-load-evidence.env \)
add_find experiments "$E/experiments" -mindepth 2 -maxdepth 2 -type f \( -name run-record.env -o -name manifest-copy.manifest -o -name 'step-*.log' \)
add_find smoke "$E" -mindepth 1 -maxdepth 1 -type f -name 'smoke-*.txt'
add_find cleanup "$E" -mindepth 2 -maxdepth 2 -type f -path '*/cleanup-*/*' \( -name '*.tsv' -o -name 'cleanup-report.txt' -o -name 'plan-manifest.env' -o -name 'plan.sha256' -o -name '*-record.env' -o -name 'session.env' \)
add_find releases "$SC_ROOT/reports/releases" -type f
add_find deployments "$SC_ROOT/reports/deployments" -type f
add_find test-reports "$SC_ROOT" \( -name .git -o -name node_modules -o -name .terraform -o -name .ops \) -prune -o -type f -path '*/target/test-reports/*' -name '*.xml' -print
add test-reports "$SC_ROOT" "$SC_ROOT/.claude/.last-test-run"
for d in ${TEST_DIRS[@]+"${TEST_DIRS[@]}"}; do
  confine_dir --test-reports "$d" test-reports
  add_find test-reports "$CONFINED" \( -name .git -o -name .claude \) -prune -o -type f -print
done
for d in ${EXP_DIRS[@]+"${EXP_DIRS[@]}"}; do
  confine_dir --experiment-dir "$d" experiments
  add_find experiments "$CONFINED" \( -name .git -o -name .claude \) -prune -o -type f -print
done

# De-duplicate by destination (the same file reached twice).
LC_ALL=C sort -u -t "$(printf '\t')" -k3,3 "$LIST" -o "$LIST"
N_FILES="$(grep -c . "$LIST" || true)"
sc_info "candidate files: $N_FILES (excluded by name or link: $EXCLUDED)"
[ "$N_FILES" -gt 0 ] || sc_die "$SC_E_REFUSED" "nothing to archive: no evidence file was found under $E or reports/"

# ---- scan and size -----------------------------------------------------------------------------------
sc_step scan
# Each candidate is copied ONCE into a private staging directory; the scan, the size check and the
# archive all use the COPY, so what was scanned is what is archived (13-I2-R1 m1).
sc_private_dir
STAGE="$SC_PRIV/stage"
mkdir -p "$STAGE"
PRE_BYTES=0
while IFS=$'\t' read -r kind src dest; do
  PRE_BYTES=$((PRE_BYTES + $(wc -c <"$src" | tr -d '[:space:]')))
done <"$LIST"
[ "$PRE_BYTES" -le $((MAX_MB * 1024 * 1024)) ] || sc_die "$SC_E_REFUSED" "the evidence is $PRE_BYTES bytes, above the limit of ${MAX_MB} MB (SCHOLARCHAIN_ARCHIVE_MAX_MB)"
while IFS=$'\t' read -r kind src dest; do
  mkdir -p "$STAGE/$(dirname "$dest")"
  cp -- "$src" "$STAGE/$dest"
done <"$LIST"
# Key ids, private keys, bearer tokens, <keyId>~<secret> tokens, and the field names of the AWS CLI
# credential and IAM Identity Center (SSO) token caches (accessToken, refreshToken, clientSecret,
# session and security tokens).
SECRET_RE='AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|BEGIN ([A-Z]+ )?PRIVATE KEY|[Bb]earer [A-Za-z0-9._~+/-]{20,}|[A-Za-z0-9_-]{8,}~[A-Za-z0-9_-]{32,}|aws_secret_access_key|SecretAccessKey|gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}'
SECRET_RE_I='"?(access_?token|refresh_?token|client_?secret|session_?token|security_?token|aws_session_token)"?[[:space:]]*[:=]'
HITS=0
TOTAL_BYTES=0
# cred_hit <file>: succeeds when the file holds a credential pattern.
# A *.gz file (the EMR step logs) is decompressed first and the plain text is scanned; a .gz file that cannot be
# decompressed counts as a hit, so an unscannable file is refused rather than archived (review 04 finding 1).
cred_hit() {
  local f="$1" plain
  case "$f" in
    *.gz)
      plain="$(mktemp)"
      if ! gzip -dc "$f" >"$plain" 2>/dev/null; then
        rm -f "$plain"
        return 0
      fi
      if grep -Eq "$SECRET_RE" "$plain" 2>/dev/null || grep -Eiq "$SECRET_RE_I" "$plain" 2>/dev/null; then
        rm -f "$plain"
        return 0
      fi
      rm -f "$plain"
      return 1
      ;;
  esac
  grep -Eq "$SECRET_RE" "$f" 2>/dev/null || grep -Eiq "$SECRET_RE_I" "$f" 2>/dev/null
}
while IFS=$'\t' read -r kind src dest; do
  if cred_hit "$STAGE/$dest"; then
    printf '::fail:: credential pattern found in %s (content not shown)\n' "$dest" >&2
    HITS=$((HITS + 1))
  fi
  TOTAL_BYTES=$((TOTAL_BYTES + $(wc -c <"$STAGE/$dest" | tr -d '[:space:]')))
done <"$LIST"
# The CloudWatch queries file is archived too, so it is scanned like the other candidates (13-I2-R2 m4).
CW_STAGED=""
if [ -n "$CW_FILE" ]; then
  CW_STAGED="$SC_PRIV/queries.json"
  cp -- "$CW_ABS" "$CW_STAGED"
  if cred_hit "$CW_STAGED"; then
    printf '::fail:: credential pattern found in metrics/queries.json (content not shown)\n' >&2
    HITS=$((HITS + 1))
  fi
fi
[ "$HITS" -eq 0 ] || sc_die "$SC_E_REFUSED" "$HITS file(s) look like they hold a credential: nothing was archived. Remove or redact them at the source, then run again."
printf '::check:: no-credential-pattern-in-candidates PASS files=%s\n' "$N_FILES"
[ "$TOTAL_BYTES" -le $((MAX_MB * 1024 * 1024)) ] || sc_die "$SC_E_REFUSED" "the evidence is $TOTAL_BYTES bytes, above the limit of ${MAX_MB} MB (SCHOLARCHAIN_ARCHIVE_MAX_MB)"
printf '::check:: size-within-limit PASS bytes=%s limit_mb=%s\n' "$TOTAL_BYTES" "$MAX_MB"

if [ "$SC_DRY_RUN" = 1 ]; then
  sc_step plan
  while IFS=$'\t' read -r kind src dest; do printf '::dry-run:: copy %s -> %s/%s\n' "${src#"$SC_ROOT"/}" "${ARCH#"$SC_ROOT"/}" "$dest"; done <"$LIST"
  if [ -n "$CW_FILE" ]; then
    sc_dry_print aws cloudwatch get-metric-data --metric-data-queries "file://$CW_FILE" --start-time "<now - ${CW_HOURS}h>" --end-time "<now>" --output json
  fi
  if [ -n "$UPLOAD_URI" ]; then
    sc_dry_print aws s3api put-object --bucket "$UP_BUCKET" --key "<prefix>/${SHA12}-${STAMP}/<file>" --body "<file>" --metadata "sha256=<sha256>" --checksum-algorithm SHA256 --if-none-match '*'
  fi
  [ "$WRITE_MARKER" != 1 ] || sc_info "dry-run: would write $OPS/$SC_ENV/evidence-archived.env"
  sc_info "dry-run: would create ${ARCH#"$SC_ROOT"/} with $N_FILES file(s); nothing was written"
  exit 0
fi

# ---- copy ------------------------------------------------------------------------------------------
sc_step copy
[ ! -e "$ARCH" ] || sc_die "$SC_E_REFUSED" "$ARCH exists already: refusing to merge into an archive"
mkdir -p "$OPS_ABS/evidence"
mkdir "$ARCH"
declare -A KIND_COUNT=()
while IFS=$'\t' read -r kind src dest; do
  mkdir -p "$ARCH/$(dirname "$dest")"
  cp -- "$STAGE/$dest" "$ARCH/$dest"
  KIND_COUNT[$kind]=$((${KIND_COUNT[$kind]:-0} + 1))
done <"$LIST"
sc_info "copied $N_FILES file(s) to $ARCH"

# ---- optional CloudWatch export (read-only) -------------------------------------------------------
CW_DONE=false
if [ -n "$CW_FILE" ]; then
  sc_step cloudwatch
  sc_require_tools aws date
  sc_aws_identity
  mkdir -p "$ARCH/metrics"
  cw_start="$(date -u -d "${CW_HOURS} hours ago" +%Y-%m-%dT%H:%M:%SZ)" || sc_die "$SC_E_REFUSED" "GNU date (date -d) is required for --cloudwatch-hours"
  cw_end="$(sc_utc_iso)"
  # The export is written to the private directory, scanned, and only then copied into the archive;
  # the queries are the staged copy that was scanned. Both land before the checksums are computed.
  CW_OUT="$SC_PRIV/get-metric-data.json"
  sc_timeout "$SC_AWS_TIMEOUT_S" aws cloudwatch get-metric-data --metric-data-queries "file://$(sc_native_path "$CW_STAGED")" \
    --start-time "$cw_start" --end-time "$cw_end" --output json >"$CW_OUT" </dev/null ||
    sc_die "$SC_E_FAIL" "aws cloudwatch get-metric-data failed (read-only call)"
  if cred_hit "$CW_OUT"; then
    sc_die "$SC_E_REFUSED" "credential pattern found in the CloudWatch export metrics/get-metric-data.json (content not shown): it was not archived"
  fi
  printf '::check:: no-credential-pattern-in-cloudwatch-export PASS\n'
  cp -- "$CW_OUT" "$ARCH/metrics/get-metric-data.json"
  cp -- "$CW_STAGED" "$ARCH/metrics/queries.json"
  CW_DONE=true
  KIND_COUNT[metrics]=2
  sc_info "metric export window $cw_start .. $cw_end"
fi

# ---- manifest and checksums ----------------------------------------------------------------------
sc_step checksums
{
  printf 'schema=scholarchain-evidence-archive/v1\n'
  printf 'environment=%s\nregion=%s\ncommit=%s\ntree_dirty=%s\ncreated_utc=%s\n' "$SC_ENV" "$SC_REGION" "$COMMIT" "$TREE_DIRTY" "$(sc_utc_iso)"
  printf 'files_copied=%s\nbytes_copied=%s\nexcluded_by_name_or_link=%s\n' "$N_FILES" "$TOTAL_BYTES" "$EXCLUDED"
  printf 'cloudwatch_export=%s\ncloudwatch_hours=%s\n' "$CW_DONE" "$CW_HOURS"
  for k in $(printf '%s\n' "${!KIND_COUNT[@]}" | LC_ALL=C sort); do printf 'kind_%s=%s\n' "$k" "${KIND_COUNT[$k]}"; done
} >"$ARCH/ARCHIVE.env"
: >"$ARCH/SHA256SUMS"
while IFS= read -r f; do
  printf '%s  %s\n' "$(sc_sha256 "$ARCH/$f")" "$f" >>"$ARCH/SHA256SUMS"
done < <(cd "$ARCH" && find . -type f ! -name SHA256SUMS | sed -e 's|^\./||' | LC_ALL=C sort)
SUMS_SHA="$(sc_sha256 "$ARCH/SHA256SUMS")"
# Verify what was written.
while read -r h f; do
  [ "$(sc_sha256 "$ARCH/$f")" = "$h" ] || sc_die "$SC_E_VERIFY" "checksum mismatch after writing: $f"
done <"$ARCH/SHA256SUMS"
printf '::check:: archive-sha256sums-verified PASS files=%s sha256sums_sha256=%s\n' "$(grep -c . "$ARCH/SHA256SUMS")" "$SUMS_SHA"

# ---- optional upload ---------------------------------------------------------------------------------
LOCATION="${ARCH#"$SC_ROOT"/}"
case "$OPS" in /* | [A-Za-z]:*) LOCATION="$ARCH" ;; esac
if [ -n "$UPLOAD_URI" ]; then
  sc_step upload
  sc_require_tools aws
  [ "$CW_DONE" = true ] || sc_aws_identity
  prefix_key="${UP_PREFIX}${SHA12}-${STAMP}"
  up=0
  while IFS= read -r f; do
    sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api put-object --bucket "$UP_BUCKET" --key "$prefix_key/$f" \
      --body "$(sc_native_path "$ARCH/$f")" --metadata "sha256=$(sc_sha256 "$ARCH/$f")" --checksum-algorithm SHA256 --if-none-match '*' \
      --query ETag --output text >/dev/null </dev/null || sc_die "$SC_E_FAIL" "put-object failed for $f (an existing object is never overwritten)"
    up=$((up + 1))
  done < <(cd "$ARCH" && find . -type f | sed -e 's|^\./||' | LC_ALL=C sort)
  LOCATION="s3://$UP_BUCKET/$prefix_key/"
  printf 'upload_uri=%s\napproval_ref=%s\nuploaded_files=%s\nuploaded_utc=%s\n' "$LOCATION" "$APPROVAL_REF" "$up" "$(sc_utc_iso)" >"$OPS_ABS/evidence/${SHA12}-${STAMP}.upload.env"
  sc_info "uploaded $up file(s) to $LOCATION"
fi

# ---- optional marker ---------------------------------------------------------------------------------
if [ "$WRITE_MARKER" = 1 ]; then
  sc_step marker
  sc_safe_token "archive location" "$LOCATION"
  mkdir -p "$E"
  marker="$E/evidence-archived.env"
  if [ -f "$marker" ]; then
    mv -- "$marker" "$marker.prev-$STAMP"
    sc_info "kept the earlier marker as evidence-archived.env.prev-$STAMP"
  fi
  {
    printf 'archive_location=%s\narchived_utc=%s\ncommit=%s\nsha256sums_sha256=%s\n' "$LOCATION" "$(sc_utc_iso)" "$COMMIT" "$SUMS_SHA"
  } >"$marker"
  sc_info "wrote $marker (archive_location=$LOCATION)"
else
  sc_info "no marker written (add --write-marker once the human has checked the archive); cleanup.sh needs it before it empties buckets"
fi
sc_info "archive: $LOCATION"
