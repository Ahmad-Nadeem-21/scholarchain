#!/usr/bin/env bash
# collect-scaling-evidence.sh -- READ-ONLY sampler of the ECS scaling state, for experiments C and D
# (Phase 15 D-03 item 4, infra-b1 request). Owner: infra-engineer (scripts/**). Normally run as the step kind
# `scaling-evidence` of scripts/run-experiment.sh (operator: experiment-engineer), in its own manifest next to
# the load or backlog step, or by the human.
#
# WHAT IT DOES. At a fixed interval it saves, as RAW evidence, the full JSON answer of
#   aws ecs describe-services --cluster <cluster> --services <api> <worker> <embedder>
#   aws application-autoscaling describe-scaling-activities --service-namespace ecs --max-results 50
# (the ops-read role holds ecs:DescribeServices and application-autoscaling:DescribeScalingActivities). This is
# the Container Insights alternative of the D-03 dashboard item: desired and running task counts and the scaling
# activities (scale-out by alarm
#   scholarchain-<env>-<scope>-embedder-backlog-scale-out, scale-in by ...-embedder-idle-scale-in) with timestamps.
# It makes no write call of any kind, deletes nothing, never edits a saved sample, and never stops or starts
# anything. Its only writes are local files under $SCHOLARCHAIN_OPS_DIR/<env>/ (never committed).
#
# USAGE
#   bash scripts/collect-scaling-evidence.sh [--env dev] [--out-dir DIR] [--duration-s N] [--interval-s N]
#        [--outputs-file FILE] [--dry-run]
#   bash scripts/collect-scaling-evidence.sh --help
#
#   --out-dir DIR      default $SCHOLARCHAIN_OPS_DIR/<env>/scaling-evidence-<UTC>. Must lie under
#                      $SCHOLARCHAIN_OPS_DIR/<env>/ with no symbolic link on the path (exit 3 otherwise).
#   --duration-s N     15 to 14400 (default 900). The sampler runs for N seconds; the last sample is taken at the end.
#   --interval-s N     15 to 300 (default 60). At most 500 samples (exit 2 if duration / interval is larger).
#   --outputs-file F   default $SCHOLARCHAIN_OPS_DIR/<env>/outputs.json (keys ecs_cluster_name, api_service_name,
#                      worker_service_name, embedder_service_name; all required).
#
# EVIDENCE (in the output directory)
#   meta.env           environment, cluster, services, interval, duration, commit, caller, start and end UTC
#   index.tsv          sample number, UTC time, status (OK or FAILED), the two file names, and the first line
#                      of each failure's error message (empty when OK)
#   sample-<NNN>-ecs-describe-services.json and sample-<NNN>-scaling-activities.json   the raw answers
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       the read-only ops role (scholarchain-<env>-ops-read).
#   SCHOLARCHAIN_OPS_DIR              default .ops.
#   SCHOLARCHAIN_AWS_TIMEOUT_S        per cloud call (see lib/common.sh).
#   SCHOLARCHAIN_TEST_FAST_POLL=1     lifts the 15 second minimum interval; for the stubbed fixtures only.
#
# EXIT CODES
#   0 every sample was saved   2 usage error   3 precondition refused (outputs, directory, staging real run)
#   5 at least one sample failed (the index says which; the earlier samples are kept)   1 unexpected failure

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init collect-scaling-evidence.sh "${BASH_SOURCE[0]}"

SC_ENV="dev"
OUT_DIR_ARG=""
DURATION_S=900
INTERVAL_S=60
OUTPUTS_FILE_ARG=""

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
    --env | --out-dir | --duration-s | --interval-s | --outputs-file)
      [ $# -ge 2 ] || sc_usage_error "$1 needs a value"
      case "$1" in
        --env) SC_ENV="$2" ;;
        --out-dir) OUT_DIR_ARG="$2" ;;
        --duration-s) DURATION_S="$2" ;;
        --interval-s) INTERVAL_S="$2" ;;
        --outputs-file) OUTPUTS_FILE_ARG="$2" ;;
      esac
      shift 2
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
sc_refuse_staging collect-scaling-evidence
printf '%s' "$DURATION_S" | grep -Eq '^[1-9][0-9]{1,4}$' && [ "$DURATION_S" -ge 15 ] && [ "$DURATION_S" -le 14400 ] ||
  sc_usage_error "--duration-s must be a whole number from 15 to 14400"
printf '%s' "$INTERVAL_S" | grep -Eq '^[1-9][0-9]{0,3}$' && [ "$INTERVAL_S" -le 300 ] || sc_usage_error "--interval-s must be a whole number from 15 to 300"
if [ "$INTERVAL_S" -lt 15 ] && [ "${SCHOLARCHAIN_TEST_FAST_POLL:-}" != 1 ]; then
  sc_usage_error "--interval-s must be at least 15 seconds (a faster poll would hammer the API; SCHOLARCHAIN_TEST_FAST_POLL=1 is for the stubbed fixtures only)"
fi
SAMPLES=$((DURATION_S / INTERVAL_S + 1))
[ "$SAMPLES" -le 500 ] || sc_usage_error "duration / interval gives $SAMPLES samples; at most 500 (raise --interval-s or lower --duration-s)"
sc_info "environment=$SC_ENV dry_run=$SC_DRY_RUN duration_s=$DURATION_S interval_s=$INTERVAL_S samples=$SAMPLES"

sc_step preflight
sc_require_tools aws timeout
OPS="$(sc_ops_dir)"
OUTPUTS="${OUTPUTS_FILE_ARG:-$OPS/$SC_ENV/outputs.json}"
CLUSTER="<ecs-cluster>"
API_SVC="<api-service>"
WORKER_SVC="<worker-service>"
EMB_SVC="<embedder-service>"
if [ -f "$OUTPUTS" ]; then
  CLUSTER="$(sc_json_get "$OUTPUTS" ecs_cluster_name)"
  API_SVC="$(sc_json_get "$OUTPUTS" api_service_name)"
  WORKER_SVC="$(sc_json_get "$OUTPUTS" worker_service_name)"
  EMB_SVC="$(sc_json_get "$OUTPUTS" embedder_service_name)"
  [ -n "$CLUSTER" ] && [ -n "$API_SVC" ] && [ -n "$WORKER_SVC" ] && [ -n "$EMB_SVC" ] ||
    sc_die "$SC_E_REFUSED" "the outputs file $OUTPUTS lacks ecs_cluster_name, api_service_name, worker_service_name or embedder_service_name"
  sc_safe_token ecs_cluster_name "$CLUSTER"
  sc_safe_token api_service_name "$API_SVC"
  sc_safe_token worker_service_name "$WORKER_SVC"
  sc_safe_token embedder_service_name "$EMB_SVC"
elif [ "$SC_DRY_RUN" = 1 ]; then
  sc_warn "dry-run: outputs file $OUTPUTS not found; using placeholders"
else
  sc_die "$SC_E_REFUSED" "outputs file $OUTPUTS not found (written by deploy.sh apply; or pass --outputs-file)"
fi

OUT="${OUT_DIR_ARG:-$OPS/$SC_ENV/scaling-evidence-$(sc_utc_stamp)}"
OUT="${OUT%/}"
case "$OUT" in
  *..*) sc_die "$SC_E_REFUSED" "--out-dir may not contain '..'" ;;
  "$OPS/$SC_ENV/"*) ;;
  *) sc_die "$SC_E_REFUSED" "--out-dir must be a directory under $OPS/$SC_ENV/" ;;
esac

sc_step identity
sc_aws_identity

if [ "$SC_DRY_RUN" = 1 ]; then
  sc_dry_print aws ecs describe-services --cluster "$CLUSTER" --services "$API_SVC" "$WORKER_SVC" "$EMB_SVC" --output json
  sc_dry_print aws application-autoscaling describe-scaling-activities --service-namespace ecs --max-results 50 --output json
  sc_info "dry-run: would take $SAMPLES sample(s) every ${INTERVAL_S}s into $OUT (nothing was run and nothing was written)"
  exit 0
fi

mkdir -p "$OUT"
sc_require_plain_dir "$(sc_ops_base)" "$OUT" "evidence directory"
[ -z "$(ls -A "$OUT" 2>/dev/null)" ] || sc_die "$SC_E_REFUSED" "$OUT is not empty: a saved sample is never overwritten"
COMMIT="$(sc_git_sha)"
{
  printf 'schema=scholarchain-scaling-evidence/v1\n'
  printf 'environment=%s\ncluster=%s\nservices=%s %s %s\n' "$SC_ENV" "$CLUSTER" "$API_SVC" "$WORKER_SVC" "$EMB_SVC"
  printf 'interval_s=%s\nduration_s=%s\nsamples=%s\ncommit=%s\n' "$INTERVAL_S" "$DURATION_S" "$SAMPLES" "$COMMIT"
  printf 'caller_arn=%s\nstarted_utc=%s\n' "$SC_CALLER_ARN" "$(sc_utc_iso)"
} >"$OUT/meta.env"
printf 'sample\tutc\tstatus\tservices_file\tactivities_file\terror\n' >"$OUT/index.tsv"

# take_sample <n>: two read-only calls, each retried once (idempotent reads); a failed sample is recorded, not hidden.
take_sample() {
  local n sfile afile st="OK" rc errline=""
  n="$(printf '%03d' "$1")"
  sfile="sample-${n}-ecs-describe-services.json"
  afile="sample-${n}-scaling-activities.json"
  for _ in 1 2; do
    rc=0
    sc_timeout "$SC_AWS_TIMEOUT_S" aws ecs describe-services --cluster "$CLUSTER" --services "$API_SVC" "$WORKER_SVC" "$EMB_SVC" \
      --output json </dev/null >"$OUT/$sfile" 2>"$OUT/.err" || rc=$?
    [ "$rc" -ne 0 ] || break
  done
  if [ "$rc" -ne 0 ]; then
    st="FAILED"
    errline="services: $(head -n 1 "$OUT/.err" 2>/dev/null | tr -c '[:print:]' ' ' | cut -c1-200)"
  fi
  for _ in 1 2; do
    rc=0
    sc_timeout "$SC_AWS_TIMEOUT_S" aws application-autoscaling describe-scaling-activities --service-namespace ecs --max-results 50 \
      --output json </dev/null >"$OUT/$afile" 2>"$OUT/.err" || rc=$?
    [ "$rc" -ne 0 ] || break
  done
  if [ "$rc" -ne 0 ]; then
    st="FAILED"
    errline+="${errline:+ | }activities: $(head -n 1 "$OUT/.err" 2>/dev/null | tr -c '[:print:]' ' ' | cut -c1-200)"
  fi
  rm -f "$OUT/.err"
  printf '%s\t%s\t%s\t%s\t%s\t%s\n' "$n" "$(sc_utc_iso)" "$st" "$sfile" "$afile" "$errline" >>"$OUT/index.tsv"
  printf '::check:: scaling-sample-%s %s\n' "$n" "$st"
  [ "$st" = OK ]
}

sc_step sample
failed=0
i=1
while [ "$i" -le "$SAMPLES" ]; do
  take_sample "$i" || failed=$((failed + 1))
  [ "$i" -eq "$SAMPLES" ] || sleep "$INTERVAL_S"
  i=$((i + 1))
done
printf 'ended_utc=%s\nfailed_samples=%s\n' "$(sc_utc_iso)" "$failed" >>"$OUT/meta.env"
sc_info "wrote $OUT ($SAMPLES samples, $failed failed)"
[ "$failed" -eq 0 ] || sc_die "$SC_E_VERIFY" "$failed sample(s) failed (see $OUT/index.tsv); the earlier samples are kept"
sc_info "all samples saved"
