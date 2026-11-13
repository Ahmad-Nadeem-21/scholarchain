#!/usr/bin/env bash
# run-bounded-pipeline.sh -- start the Step Functions bounded pipeline (modules/pipeline: transient
# EMR Hadoop and Spark, then the three loaders) with an approved scale and cost, wait for it, and
# record evidence. Two steps, joined by an approval checksum (phase-12 D-02, same pattern as
# plan.sh and deploy.sh).
# Owner: infra-engineer (scripts/**). Operator: deploy-engineer (/run-pipeline), after the human
# approved scale and cost. Stage failures route to the stage owners.
#
# AWS WRITES. The pipeline subcommands (prepare, start) make two kinds of AWS write, both in `start`:
# conditional (If-None-Match) `s3:PutObject` of the per-size Spark settings that `prepare` rendered and
# hashed into the approved bundle (under <emr_code_prefix_uri>settings/<pipeline run id>/; an object
# already there with the same sha256 metadata, from an earlier `start` of the same directory, counts as
# uploaded, a different one is refused, nothing is overwritten), then ONE `states:StartExecution`.
# `prepare` also accepts --size LABEL=RUN_ID (1 to 5; the pipeline runs Hadoop -> ER -> Spark per size
# on one cluster) and --loader-size LABEL (default: the last). The fixture-load subcommands (load-fixture-prepare, load-fixture-start, below) make
# exactly two kinds of write: conditional `s3:PutObject` of the committed smoke fixture, and
# `ecs:RunTask` of the three loader one-off tasks. The script never stops an execution or a task,
# never deletes anything, never touches EMR or any other service. Everything else is read-only.
#
# USAGE
#   (the fixture-load subcommands are documented in their own section, FIXTURE LOAD, further down)
#   bash scripts/run-bounded-pipeline.sh prepare --env dev --snapshot ID --config-version V
#        --input-template FILE --approved-instances N --approved-cost-usd X --approval-ref REF
#        [--scope bounded] [--output-prefix S3URI]... [--param NAME=VALUE]...
#        [--outputs-file FILE] [--dry-run]
#   bash scripts/run-bounded-pipeline.sh start --env dev --prepared-dir DIR
#        --approved-bundle-sha256 SHA256 [--timeout-s N] [--dry-run]
#   bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir DIR
#        --approval-ref REF [--scope bounded] [--outputs-file FILE] [--loader-timeout-s N] [--dry-run]
#   bash scripts/run-bounded-pipeline.sh load-fixture-start --env dev --prepared-dir DIR
#        --approved-bundle-sha256 SHA256 [--outputs-file FILE] [--dry-run]
#   bash scripts/run-bounded-pipeline.sh --help
#
# prepare (local plus read-only AWS; starts nothing)
#   Builds the execution input from --input-template and the SHA-versioned job jars that
#   scripts/package.sh published for the CURRENT commit, and writes an approval bundle. The human
#   reads the printed input and bundle, then approves the printed bundle checksum.
#   --snapshot ID           dataset snapshot id (recorded; [A-Za-z0-9._-], at most 64 characters).
#   --config-version V      configuration version (same character set).
#   --scope bounded         the only scope provisioned in dev (contract C-2). Another value: exit 3.
#   --input-template FILE   JSON text of the execution input shape documented in
#                           infra/terraform/modules/pipeline/main.tf: runId, sizes[] (the lines between
#                           {{#SIZES}} and {{/SIZES}}, once per --size), graphRun, loaders.graph.environment
#                           (see scripts/pipeline-input-template.md). Placeholders replaced
#                           by this script: {{ENV}} {{COMMIT}} {{SNAPSHOT}} {{SCOPE}}
#                           {{CONFIG_VERSION}} {{PIPELINE_RUN_ID}} {{APPROVED_INSTANCES}}
#                           {{JAR_PREFIX}} {{HADOOP_JAR}} {{ENTITY_RESOLUTION_JAR}} {{SPARK_JAR}}
#                           and, from the deployed outputs file, {{RAW_BUCKET}} {{CURATED_BUCKET}}
#                           {{ARTIFACT_BUCKET}}. Values the stage owners or the human decide are
#                           given with --param. Any other {{...}} left over is refused. The
#                           committed template is scripts/pipeline-input-template.json; every
#                           argument in it, its source file and line, and every --param it needs
#                           are listed in scripts/pipeline-input-template.md. A template holding
#                           something that looks like a credential (AKIA/ASIA key id, private key,
#                           bearer token) is refused, and so is a --param value that looks like
#                           one. It is data: it is never executed. The job command lines belong to
#                           the stage owners; this script authors none.
#   --param NAME=VALUE      a value for {{NAME}} (repeatable). NAME: capital letters, digits and
#                           underscores, 3 to 41 characters, not a built-in placeholder. VALUE: up to
#                           200 characters from A-Z a-z 0-9 . _ : / = , + @ - ; a NAME ending in
#                           _JSON may instead be a JSON array of such strings (a command line
#                           for a loader). The substituted input is printed for review and covered
#                           by the approved checksum, and each --param is recorded in the bundle.
#   --approved-instances N  the approved EMR instance count, primary included: 1 to 5, and not above
#                           SCHOLARCHAIN_EMR_MAX_INSTANCES when that is set (the guard ceiling is 5).
#                           More than 5: exit 3, there is no override in this script. It must also
#                           EQUAL the deployed maximum (outputs key emr_max_total_instances, the
#                           Terraform emr_max_total_instances): the cluster scales up to that
#                           maximum whatever was approved, so a different number is refused (exit 3)
#                           in prepare and again in start, and an outputs file without the key is
#                           refused (re-apply). Change the Terraform value, or the approval.
#   --approved-cost-usd X   the approved cost of this run, at most 5.00 (Phase 15 D-01 run cost guard,
#                           check_limits below). Above it: exit 3, a threshold crossing needs a
#                           human decision and a different approved threshold, not a flag.
#   --approval-ref REF      where the human's written approval is recorded (a path or id).
#   --output-prefix URI     s3://bucket/prefix/ where the jobs write run=<id>/ directories (repeatable);
#                           listed read-only after success to record the run directories.
# start (the one AWS write)
#   Gates, each before any AWS write (exit 3 or 4): the prepared directory is under
#   $SCHOLARCHAIN_OPS_DIR/<env>/pipeline-* with no symbolic link on the path; the bundle and
#   input.json are copied ONCE into a private mktemp directory (mode 700) and the bundle copy is
#   hashed BEFORE any value is read from it; the bundle checksum equals --approved-bundle-sha256; the
#   input copy equals the checksum inside the bundle; the approved instances and cost are still
#   within the limits; the tree is clean and HEAD is the prepared commit; the caller's account is the
#   prepared account. Only the private copy of input.json is sent (file://). The bundle checksum is
#   a change-control gate, not proof of a human: whoever can run `prepare` and `start` can approve
#   their own bundle, so the work order must carry the human's approval of the printed checksum.
#   Then StartExecution (execution name = the prepared name, so a second start of
#   the same directory cannot create a second run: Step Functions returns the running one or
#   refuses ExecutionAlreadyExists), polling with describe-execution until a terminal state or the
#   timeout, then evidence.
#   --timeout-s N           polling limit (default $SCHOLARCHAIN_PIPELINE_TIMEOUT_S or 10800). On timeout
#                           exit 6; the execution is NOT stopped (the state machine and the EMR
#                           cluster have their own timeouts). Evidence says RUNNING.
#
# FIXTURE LOAD (loaders only; phase-13 D-02 item 7 scope (b)). No EMR, no Step Functions. HUMAN-RUN
#   (D-03 item 4: no agent has an AWS profile; the human's own SSO session, see AWS_PROFILE below).
#   It puts the committed smoke fixture (modules/spark/src/test/resources/smoke-fixture, synthetic
#   data) into the curated bucket at EXACTLY
#       s3://<curated bucket>/graph/env=dev/scope=bounded/run=run_v1_<hex>/
#   and runs the three loader ECS one-off tasks in the order run, graph, vector.
#   STEP 0 (human, before prepare): the committed manifests name a placeholder S3 root and the
#   loaders require outputRoot to equal the location they read, so make a RETARGETED copy (only text
#   files change, Parquet is copied unchanged):
#       SMOKE_FIXTURE_S3_ROOT=s3://<curated bucket>/graph/env=dev/scope=bounded \
#         SMOKE_FIXTURE_OUT_DIR=<new empty dir> \
#         sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
#   (the curated bucket name is the outputs key curated_bucket_name). This script does not run sbt.
#   load-fixture-prepare (local plus read-only sts; uploads and starts nothing)
#     --fixture-dir DIR     the retargeted copy, in the layout SmokeFixtureGenerator.retarget writes.
#                           Refused (exit 3) unless: it holds exactly README.md, SHA256SUMS and the
#                           one run=run_v1_<hex> directory and no link; its SHA256SUMS equals the
#                           committed one and its README.md equals the committed one once the target
#                           root is turned back (neither is uploaded); its run file set equals the
#                           committed SHA256SUMS; every Parquet file matches the committed SHA-256; every other
#                           file matches it once the target root is turned back into the placeholder
#                           (so only the root differs); every load manifest's outputRoot is exactly
#                           s3://<curated>/graph/env=dev/scope=bounded/run=<dir>; the placeholder
#                           root is gone.
#     --loader-timeout-s N  bounded wait per loader task, 1 to 7200 (default
#                           $SCHOLARCHAIN_LOADER_TIMEOUT_S or 1800). Environment dev and scope bounded
#                           only (else exit 3).
#     Writes fixture-files.sha256 and approved-bundle.txt (schema scholarchain-fixture-load-bundle/v1:
#     commit, account, target run location, cluster, subnets, task definitions, file-list checksum,
#     approval ref). The human approves the printed bundle checksum.
#   load-fixture-start (the AWS writes)
#     Gates before any write (exit 3 or 4): bundle checksum; file list unchanged; every fixture file
#     still has its approved SHA-256; clean tree and HEAD equal to the prepared commit; the caller's
#     account is the prepared account; S3 holds no object under the run location that is not a
#     fixture file and no fixture file with different content (the SHA-256 is stored as object
#     metadata; identical objects are skipped); no loader task (run, graph, vector) of this
#     environment is running. Then s3api put-object per missing file with --if-none-match '*' (never an
#     overwrite; AWS CLI v2.17 or newer), then the three loaders in order, one at a time, each
#     started with ecs run-task (command --output-root <run location>, plus --with-summary-texts for
#     the run loader only, recorded in the bundle as run_loader_flags; client token = the prepared
#     name + role, so a repeated start of the same directory cannot launch a second task), polled
#     with describe-tasks until STOPPED or the bound. On the bound: exit 6, the task is NOT stopped.
#     The first loader that does not exit 0 stops the sequence (exit 5); its exit code is printed with
#     its meaning from the storage README table (0 ok, 2 config, 3 usage, 4 adapters, 5 refused, 6
#     transient, 7 stale, 8 no Parquet reader, 9 unexpected, 10 ledger not written).
#     Evidence: fixture-load-evidence.env in the prepared directory (bundle, uploaded and skipped
#     counts, per loader: task ARN, start, stop, exit code, stopped reason). Never committed.
#     Rollback: nothing is deleted by this script. Loaders are rerun-safe (a repeat is an unchanged
#     rerun); removing the objects or the loaded data is a cleanup.sh matter (human, escalation rule 2).
#
# EVIDENCE (in the prepared directory, never committed)
#   input.json  approved-bundle.txt  pipeline-evidence.env
#   The approved bundle (v2) holds every provenance field, so they are covered by the approved
#   checksum: dataset snapshot, scope, config version, orchestration run id, commit, image tag,
#   approved instances and cost, approval ref, input and template checksums, jar URIs and sha256,
#   state machine ARN and output prefixes. The evidence file copies the bundle and adds the bundle
#   checksum, execution ARN, status, start and stop time, error and cause of a failure (truncated to
#   2000 characters) and the run= directories found under the prefixes. The
#   core run:v1:... ids are computed by the jobs; they appear as the run=<dir> names.
#   The ARNs hold the account id: keep the evidence out of source control.
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       the application deploy role (contract 7.5): prepare reads the jar
#                                     metadata (s3api head-object needs s3:GetObject on the artifact
#                                     bucket) and start needs states:StartExecution and
#                                     DescribeExecution on the pipeline. The read-only role
#                                     scholarchain-<env>-ops-read has no object read and no
#                                     StartExecution, so it cannot run either step; the tf-apply,
#                                     tf-plan and tf-cleanup roles never start a pipeline.
#                                     The fixture-load subcommands need s3:PutObject, GetObject and
#                                     ListBucket on the curated bucket, ecs:RunTask, ListTasks and
#                                     DescribeTasks, and iam:PassRole for the loader roles: the
#                                     human's OWN IAM Identity Center (SSO) administrator profile
#                                     (aws sso login --profile <profile> first). No agent has one.
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID   optional account guard.
#   SCHOLARCHAIN_LOADER_TIMEOUT_S     fixture load: wait per loader task (1800).
#   SCHOLARCHAIN_OPS_DIR              default .ops.
#   SCHOLARCHAIN_EMR_MAX_INSTANCES    optional lower ceiling (the human sets it when launching).
#   SCHOLARCHAIN_PIPELINE_TIMEOUT_S (10800), SCHOLARCHAIN_POLL_INTERVAL_S (30; at least 5),
#   SCHOLARCHAIN_AWS_TIMEOUT_S. SCHOLARCHAIN_TEST_FAST_POLL=1 lifts the 5 second minimum and is for the
#   stubbed fixtures (scripts/tests/run-fixtures.sh) only.
#
# EXIT CODES
#   0 execution SUCCEEDED (or prepare done)   2 usage error
#   3 precondition refused (staging, dirty tree, scale or cost above the limits, scope, missing
#     package or outputs, jar missing or different, template problem)
#   4 approval gate failed (bundle checksum, commit changed, account differs)
#   5 the execution ended FAILED, TIMED_OUT or ABORTED (error and cause printed)
#   6 timeout (polling limit, or a cloud call)   1 unexpected failure
#
# HUMAN APPROVAL POINTS
#   The human approves scale (instances) and cost, gives --approval-ref, and approves the bundle
#   checksum printed by `prepare`. Staging: only --dry-run (README residual R2).

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init run-bounded-pipeline.sh "${BASH_SOURCE[0]}"
# shellcheck source=lib/fixture-load-lib.sh
source "$SC_ROOT/scripts/lib/fixture-load-lib.sh"

SUBCOMMAND=""
FIXTURE_DIR_ARG=""
LOADER_TIMEOUT_S="${SCHOLARCHAIN_LOADER_TIMEOUT_S:-1800}"
SC_ENV="dev"
SCOPE="bounded"
SNAPSHOT=""
CONFIG_VERSION=""
TEMPLATE=""
INSTANCES=""
COST=""
APPROVAL_REF=""
OUTPUT_PREFIXES=()
OUTPUTS_FILE_ARG=""
PARAMS=()
SIZE_ARGS=()
LOADER_SIZE_ARG=""
PREPARED_ARG=""
APPROVED_BUNDLE=""
TIMEOUT_S="${SCHOLARCHAIN_PIPELINE_TIMEOUT_S:-10800}"
POLL_S="${SCHOLARCHAIN_POLL_INTERVAL_S:-30}"

[ $# -gt 0 ] || sc_usage_error "a subcommand is required: prepare, start, load-fixture-prepare or load-fixture-start"
case "$1" in
  --help | -h)
    sc_help "$SC_SELF"
    trap - EXIT ERR
    exit 0
    ;;
  prepare | start | load-fixture-prepare | load-fixture-start)
    SUBCOMMAND="$1"
    shift
    ;;
  *) sc_usage_error "unknown subcommand '$1' (prepare, start, load-fixture-prepare or load-fixture-start)" ;;
esac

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
    --env | --scope | --snapshot | --config-version | --input-template | --approved-instances | --approved-cost-usd | --approval-ref | --output-prefix | --param | --outputs-file | --prepared-dir | --approved-bundle-sha256 | --timeout-s | --fixture-dir | --loader-timeout-s | --size | --loader-size)
      [ $# -ge 2 ] || sc_usage_error "$1 needs a value"
      case "$1" in
        --size) SIZE_ARGS+=("$2") ;;
        --loader-size) LOADER_SIZE_ARG="$2" ;;
        --fixture-dir) FIXTURE_DIR_ARG="$2" ;;
        --loader-timeout-s) LOADER_TIMEOUT_S="$2" ;;
        --env) SC_ENV="$2" ;;
        --scope) SCOPE="$2" ;;
        --snapshot) SNAPSHOT="$2" ;;
        --config-version) CONFIG_VERSION="$2" ;;
        --input-template) TEMPLATE="$2" ;;
        --approved-instances) INSTANCES="$2" ;;
        --approved-cost-usd) COST="$2" ;;
        --approval-ref) APPROVAL_REF="$2" ;;
        --output-prefix) OUTPUT_PREFIXES+=("$2") ;;
        --param) PARAMS+=("$2") ;;
        --outputs-file) OUTPUTS_FILE_ARG="$2" ;;
        --prepared-dir) PREPARED_ARG="$2" ;;
        --approved-bundle-sha256) APPROVED_BUNDLE="$2" ;;
        --timeout-s) TIMEOUT_S="$2" ;;
      esac
      shift 2
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
sc_refuse_staging "run-bounded-pipeline $SUBCOMMAND"
printf '%s' "$TIMEOUT_S" | grep -Eq '^[0-9]{1,6}$' || sc_usage_error "--timeout-s must be a whole number of seconds"
printf '%s' "$POLL_S" | grep -Eq '^[0-9]{1,4}$' || sc_usage_error "SCHOLARCHAIN_POLL_INTERVAL_S must be a whole number"
if [ "$POLL_S" -lt 5 ] && [ "${SCHOLARCHAIN_TEST_FAST_POLL:-}" != 1 ]; then
  sc_usage_error "SCHOLARCHAIN_POLL_INTERVAL_S must be at least 5 seconds (a faster poll would hammer the API; SCHOLARCHAIN_TEST_FAST_POLL=1 is for the stubbed fixtures only)"
fi
printf '%s' "$LOADER_TIMEOUT_S" | grep -Eq '^[1-9][0-9]{0,3}$' && [ "$LOADER_TIMEOUT_S" -le 7200 ] ||
  sc_usage_error "--loader-timeout-s must be a whole number of seconds from 1 to 7200"
sc_info "subcommand=$SUBCOMMAND environment=$SC_ENV dry_run=$SC_DRY_RUN"
OPS="$(sc_ops_dir)"

# check_limits <instances> <cost>: the approved scale and cost, always re-checked.
check_limits() {
  local n="$1" c="$2" ceil=5
  printf '%s' "$n" | grep -Eq '^[1-9][0-9]*$' || sc_die "$SC_E_REFUSED" "approved instances must be a whole number from 1 to 5 (got '$n')"
  if [ -n "${SCHOLARCHAIN_EMR_MAX_INSTANCES:-}" ] && printf '%s' "$SCHOLARCHAIN_EMR_MAX_INSTANCES" | grep -Eq '^[1-9][0-9]*$' &&
    [ "$SCHOLARCHAIN_EMR_MAX_INSTANCES" -lt "$ceil" ]; then
    ceil="$SCHOLARCHAIN_EMR_MAX_INSTANCES"
  fi
  [ "$n" -le "$ceil" ] || sc_die "$SC_E_REFUSED" "$n EMR instances is above the ceiling of $ceil (escalation rule 6: a larger cluster needs a human decision; this script has no override)"
  printf '%s' "$c" | grep -Eq '^[0-9]{1,4}(\.[0-9]{1,2})?$' || sc_die "$SC_E_REFUSED" "approved cost must be a decimal amount in USD (got '$c')"
  awk -v c="$c" 'BEGIN { exit !(c > 0 && c <= 5.00) }' || sc_die "$SC_E_REFUSED" "approved cost USD $c is outside 0 to 5.00 (Phase 15 D-01 run cost guard: a higher cost needs a human decision, not a flag)"
}

# check_deployed_max <instances> <outputs-file>: the approved scale equals the deployed maximum
# (review 02 m3). The cluster is launched by the state machine with Terraform's numbers and scales up
# to emr_max_total_instances whatever was approved, so the approval must be of that maximum.
check_deployed_max() {
  local n="$1" file="$2" deployed=""
  [ ! -f "$file" ] || deployed="$(sc_json_get "$file" emr_max_total_instances)"
  if [ -z "$deployed" ]; then
    if [ "$SC_DRY_RUN" = 1 ]; then
      sc_warn "dry-run: no emr_max_total_instances in $file; the deployed maximum is not compared"
      return 0
    fi
    sc_die "$SC_E_REFUSED" "the outputs file $file has no emr_max_total_instances (apply a Terraform version that outputs it): the approved scale cannot be compared with the deployed maximum"
  fi
  printf '%s' "$deployed" | grep -Eq '^[1-9][0-9]*$' || sc_die "$SC_E_REFUSED" "emr_max_total_instances in $file is not a whole number ('$deployed')"
  [ "$n" = "$deployed" ] ||
    sc_die "$SC_E_REFUSED" "approved instances ($n) differ from the deployed maximum ($deployed, Terraform emr_max_total_instances): the cluster scales up to the deployed maximum whatever was approved. Approve $deployed, or change and re-apply the Terraform value (a human gate)"
  printf '::check:: approved-instances-equal-deployed-maximum PASS instances=%s\n' "$n"
}

# Placeholders this script fills itself; a --param may not shadow one.
BUILTIN_PLACEHOLDERS=" ENV COMMIT SNAPSHOT SCOPE CONFIG_VERSION PIPELINE_RUN_ID APPROVED_INSTANCES JAR_PREFIX HADOOP_JAR ENTITY_RESOLUTION_JAR SPARK_JAR RAW_BUCKET CURATED_BUCKET ARTIFACT_BUCKET GRAPH_ENV_JSON REGION EMR_CODE_PREFIX_URI LOADER_SIZE SIZE SIZE_RUN_ID SIZE_RUN_SEGMENT SIZE_COMMA "
SIZE_LABELS=()
SIZE_RUNIDS=()
SETTINGS_LABELS=()
SETTINGS_TEXTS=()
GRAPH_ENV_JSON=""

# param_value <NAME>: the value of --param NAME, or empty.
param_value() {
  local i
  for i in "${!PARAM_NAMES[@]}"; do
    [ "${PARAM_NAMES[$i]}" = "$1" ] && { printf '%s' "${PARAM_VALUES[$i]}"; return 0; }
  done
  return 0
}

# build_graph_env: the graph loader tuning, chosen after the canary without a code change. It travels
# as ECS container environment overrides (SCHOLARCHAIN_STORAGE_GRAPH_LOAD_*, the environment form of
# the loader flags: GraphLoadKeys.Flags / GraphLoadConfig.envOf), because the state machine builds the
# command (--output-root from the discovered run directory) and ASL cannot concatenate arrays.
# --param GRAPH_RECORDS_PER_JOB (default 100000), GRAPH_ROWS_PER_FILE (both 1000 to 1000000, the
# core IntBounds), GRAPH_LOADER_PARALLELISM (LOW|MEDIUM|HIGH), GRAPH_INVENTORY (auto|full|lazy),
# GRAPH_VERIFY_BATCHES (true|false, default true), GRAPH_LOAD_SCOPE (full|reduced, default full),
# GRAPH_REDUCED_WINDOW (YYYY-YYYY, years in order, needed with reduced and refused without it, as
# GraphLoadTuning.problems does; all bounds re-checked against GraphLoadTuning.scala). Parameters not given and
# without a default are left out (the loader's own default applies). Every value is validated here.
build_graph_env() {
  local v out="" n lo hi
  add_env() { out+="${out:+,}{\"Name\":\"SCHOLARCHAIN_STORAGE_GRAPH_LOAD_$1\",\"Value\":\"$2\"}"; }
  ranged() { # ranged <PARAM> <default or empty> <ENV SUFFIX>
    v="$(param_value "$1")"
    v="${v:-$2}"
    [ -n "$v" ] || return 0
    [[ "$v" =~ ^[1-9][0-9]{3,6}$ ]] && [ "$v" -ge 1000 ] && [ "$v" -le 1000000 ] ||
      sc_usage_error "$1 must be a whole number from 1000 to 1000000 (core GraphLoadContract.IntBounds)"
    add_env "$3" "$v"
  }
  ranged GRAPH_RECORDS_PER_JOB 100000 RECORDS_PER_JOB
  ranged GRAPH_ROWS_PER_FILE "" ROWS_PER_FILE
  v="$(param_value GRAPH_LOADER_PARALLELISM)"
  if [ -n "$v" ]; then
    [[ "$v" =~ ^(LOW|MEDIUM|HIGH)$ ]] || sc_usage_error "GRAPH_LOADER_PARALLELISM must be LOW, MEDIUM or HIGH"
    add_env PARALLELISM "$v"
  fi
  v="$(param_value GRAPH_INVENTORY)"
  if [ -n "$v" ]; then
    [[ "$v" =~ ^(auto|full|lazy)$ ]] || sc_usage_error "GRAPH_INVENTORY must be auto, full or lazy"
    add_env INVENTORY "$v"
  fi
  v="$(param_value GRAPH_VERIFY_BATCHES)"
  v="${v:-true}"
  [[ "$v" =~ ^(true|false)$ ]] || sc_usage_error "GRAPH_VERIFY_BATCHES must be true or false"
  add_env VERIFY_BATCHES "$v"
  v="$(param_value GRAPH_LOAD_SCOPE)"
  v="${v:-full}"
  [[ "$v" =~ ^(full|reduced)$ ]] || sc_usage_error "GRAPH_LOAD_SCOPE must be full or reduced"
  add_env SCOPE "$v"
  if [ "$v" = reduced ]; then
    v="$(param_value GRAPH_REDUCED_WINDOW)"
    [[ "$v" =~ ^([0-9]{4})-([0-9]{4})$ ]] || sc_usage_error "GRAPH_LOAD_SCOPE=reduced needs GRAPH_REDUCED_WINDOW=YYYY-YYYY"
    lo="${BASH_REMATCH[1]}"
    hi="${BASH_REMATCH[2]}"
    n=$((10#$lo <= 10#$hi))
    [ "$n" = 1 ] || sc_usage_error "GRAPH_REDUCED_WINDOW years must be in order (YYYY-YYYY with the first year not after the second)"
    add_env REDUCED_WINDOW "$v"
  else
    # GraphLoadTuning.problems: the reduced window is only valid with scope=reduced (the loader refuses it).
    [ -z "$(param_value GRAPH_REDUCED_WINDOW)" ] || sc_usage_error "GRAPH_REDUCED_WINDOW is only valid with GRAPH_LOAD_SCOPE=reduced"
  fi
  GRAPH_ENV_JSON="$out"
}

# parse_sizes: --size LABEL=RUN_ID (repeatable, 1 to 5, in the order they run). LABEL [a-z0-9]{1,12};
# RUN_ID a core run id (run:v1:<hex>), distinct per size. --loader-size picks the ONE size the loaders
# run for (default: the last, the largest) to bound cost.
parse_sizes() {
  local s label rid seen=" "
  [ "${#SIZE_ARGS[@]}" -ge 1 ] && [ "${#SIZE_ARGS[@]}" -le 5 ] || sc_usage_error "prepare needs 1 to 5 --size LABEL=RUN_ID"
  for s in "${SIZE_ARGS[@]}"; do
    [[ "$s" == *=* ]] || sc_usage_error "--size needs LABEL=RUN_ID"
    label="${s%%=*}"
    rid="${s#*=}"
    [[ "$label" =~ ^[a-z0-9]{1,12}$ ]] || sc_usage_error "--size label must match [a-z0-9]{1,12}"
    [[ "$rid" =~ ^run:v1:[0-9a-f]{8,64}$ ]] || sc_usage_error "--size run id must look like run:v1:<hex>"
    case "$seen" in *" $label "* | *" $rid "*) sc_usage_error "--size label and run id must be unique" ;; esac
    seen+="$label $rid "
    SIZE_LABELS+=("$label")
    SIZE_RUNIDS+=("$rid")
  done
  LOADER_SIZE="${LOADER_SIZE_ARG:-${SIZE_LABELS[$((${#SIZE_LABELS[@]} - 1))]}}"
  case " ${SIZE_LABELS[*]} " in *" $LOADER_SIZE "*) ;; *) sc_usage_error "--loader-size must be one of the --size labels" ;; esac
  sc_info "sizes=${SIZE_LABELS[*]} loader_size=$LOADER_SIZE (loaders run once, for that size only)"
}

# expand_sizes <template file>: repeats the lines between {{#SIZES}} and {{/SIZES}} once per size,
# substituting {{SIZE}}, {{SIZE_RUN_ID}}, {{SIZE_RUN_SEGMENT}} (run id with ':' turned into '_',
# prefixed run=, the Hadoop directory name) and {{SIZE_COMMA}} (a comma except after the last).
expand_sizes() {
  local tpl="$1" i n="${#SIZE_LABELS[@]}" comma block
  # A template without the markers (a test or hand-made template) is used as it is.
  if ! grep -q '{{#SIZES}}' "$tpl"; then
    cat "$tpl"
    return 0
  fi
  block="$(sed -n '/{{#SIZES}}/,/{{\/SIZES}}/p' "$tpl" | sed '1d;$d')"
  {
    sed -n '1,/{{#SIZES}}/p' "$tpl" | sed '$d'
    for i in "${!SIZE_LABELS[@]}"; do
      comma=","
      [ "$i" -lt $((n - 1)) ] || comma=""
      printf '%s\n' "$block" | sed -e "s|{{SIZE_COMMA}}|$comma|g" -e "s|{{SIZE_RUN_ID}}|${SIZE_RUNIDS[$i]}|g" \
        -e "s|{{SIZE_RUN_SEGMENT}}|run=${SIZE_RUNIDS[$i]//:/_}|g" -e "s|{{SIZE}}|${SIZE_LABELS[$i]}|g"
    done
    sed -n '/{{\/SIZES}}/,$p' "$tpl" | sed '1d'
  }
}
PARAM_NAMES=()
PARAM_VALUES=()

# validate_params: every --param is NAME=VALUE with a bounded name and a value from a narrow
# character set (no quote, brace, backslash, pipe, ampersand or space), so a value cannot change the
# structure of the JSON input or the sed substitution. A name ending in _JSON may be a JSON array of
# such strings. A value that looks like a credential is refused.
validate_params() {
  local p name value seen=" "
  local plain='^[A-Za-z0-9._:/=,+@-]{1,200}$'
  local jsonarr='^\["[A-Za-z0-9._:/=,+@-]{1,200}"(, ?"[A-Za-z0-9._:/=,+@-]{1,200}"){0,29}\]$'
  for p in ${PARAMS[@]+"${PARAMS[@]}"}; do
    [[ "$p" == *=* ]] || sc_usage_error "--param needs NAME=VALUE (got '${p:0:40}')"
    name="${p%%=*}"
    value="${p#*=}"
    [[ "$name" =~ ^[A-Z][A-Z0-9_]{2,40}$ ]] || sc_usage_error "--param name '${name:0:50}' must be 3 to 41 characters from A-Z 0-9 _, starting with a capital letter"
    case "$BUILTIN_PLACEHOLDERS" in *" $name "*) sc_usage_error "--param $name would shadow a placeholder this script fills itself" ;; esac
    case "$seen" in *" $name "*) sc_usage_error "--param $name is given twice" ;; esac
    seen+="$name "
    if [[ "$name" == *_JSON ]]; then
      [[ "$value" =~ $jsonarr ]] || sc_usage_error "--param $name must be a JSON array of strings from A-Z a-z 0-9 . _ : / = , + @ - (at most 30 entries of 200 characters)"
    else
      [[ "$value" =~ $plain ]] || sc_usage_error "--param $name: the value must be 1 to 200 characters from A-Z a-z 0-9 . _ : / = , + @ -"
    fi
    if printf '%s' "$value" | grep -Eq 'AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|BEGIN ([A-Z]+ )?PRIVATE KEY'; then
      sc_die "$SC_E_REFUSED" "--param $name looks like a credential: secrets are referenced by ARN, never passed here"
    fi
    PARAM_NAMES+=("$name")
    PARAM_VALUES+=("$value")
  done
}

# json_valid_or_die <text>: the substituted execution input must be one JSON document (Step
# Functions refuses anything else only AFTER the human approved it). Uses jq, python3, python or node
# when one is installed; otherwise warns (the check is skipped, not passed).
json_valid_or_die() {
  local text="$1" tool
  for tool in jq python3 python node; do
    command -v "$tool" >/dev/null 2>&1 || continue
    case "$tool" in
      jq) printf '%s' "$text" | jq -e . >/dev/null 2>&1 ;;
      python3 | python) printf '%s' "$text" | "$tool" -c 'import json,sys; json.load(sys.stdin)' >/dev/null 2>&1 ;;
      node) printf '%s' "$text" | node -e 'JSON.parse(require("fs").readFileSync(0,"utf8"))' >/dev/null 2>&1 ;;
    esac || sc_die "$SC_E_REFUSED" "the substituted execution input is not valid JSON ($tool): check the template and the --param values"
    printf '::check:: input-is-valid-json PASS (%s)\n' "$tool"
    return 0
  done
  sc_warn "no JSON parser (jq, python3, python, node) found: the execution input was not checked for JSON validity"
}

# input_file_uri <file>: the file:// URI the AWS CLI reads the execution input from. On Windows
# under MSYS or Git Bash the native aws.exe cannot open an MSYS path such as /tmp/x, so the path is
# converted with `cygpath -w` (phase-12 D-03 item 9). Fail safe: if the conversion is unavailable or
# does not give a drive-letter path, nothing is started.
input_file_uri() {
  local f="$1" kernel win
  kernel="$(uname -s 2>/dev/null || true)"
  case "$kernel" in
    MINGW* | MSYS*)
      command -v cygpath >/dev/null 2>&1 || sc_die "$SC_E_REFUSED" "running under $kernel but cygpath is not available: the input path cannot be converted for the native aws.exe (nothing was started)"
      win="$(cygpath -w "$f")" || sc_die "$SC_E_REFUSED" "cygpath -w failed for the input file (nothing was started)"
      [[ "$win" =~ ^[A-Za-z]:\\[^[:cntrl:]]+$ ]] || sc_die "$SC_E_REFUSED" "cygpath -w did not give a Windows drive path ('${win:0:60}'): nothing was started"
      printf 'file://%s' "$win"
      ;;
    *) printf 'file://%s' "$f" ;;
  esac
}

# ---------------------------------------------------------------------------------------------
do_prepare() {
  sc_step validate-approval
  [ -n "$SNAPSHOT" ] && [ -n "$CONFIG_VERSION" ] && [ -n "$TEMPLATE" ] && [ -n "$INSTANCES" ] && [ -n "$COST" ] && [ -n "$APPROVAL_REF" ] ||
    sc_usage_error "prepare needs --snapshot, --config-version, --input-template, --approved-instances, --approved-cost-usd and --approval-ref"
  printf '%s' "$SNAPSHOT" | grep -Eq '^[A-Za-z0-9._-]{1,64}$' || sc_usage_error "--snapshot: [A-Za-z0-9._-], at most 64 characters"
  printf '%s' "$CONFIG_VERSION" | grep -Eq '^[A-Za-z0-9._-]{1,64}$' || sc_usage_error "--config-version: [A-Za-z0-9._-], at most 64 characters"
  printf '%s' "$APPROVAL_REF" | grep -Eq '^[A-Za-z0-9._/#:-]{3,200}$' || sc_usage_error "--approval-ref: [A-Za-z0-9._/#:-], 3 to 200 characters"
  [ "$SCOPE" = bounded ] || sc_die "$SC_E_REFUSED" "scope '$SCOPE' is refused: only 'bounded' is provisioned in dev (contract C-2); 'full' needs a human cost approval first"
  check_limits "$INSTANCES" "$COST"
  validate_params
  parse_sizes
  # The Spark attempt number (spark-job-settings attempt, part of the run pointer path). A rerun with the
  # same snapshot and scope needs a new attempt so that both pointers survive. Default 1; recorded in the
  # bundle as a param.
  if [ -z "$(param_value SPARK_ATTEMPT)" ]; then
    PARAM_NAMES+=(SPARK_ATTEMPT)
    PARAM_VALUES+=(1)
  fi
  [[ "$(param_value SPARK_ATTEMPT)" =~ ^[1-9][0-9]{0,2}$ ]] || sc_usage_error "SPARK_ATTEMPT must be a whole number from 1 to 999"
  build_graph_env
  local prefix
  for prefix in ${OUTPUT_PREFIXES[@]+"${OUTPUT_PREFIXES[@]}"}; do
    printf '%s' "$prefix" | grep -Eq '^s3://[a-z0-9][a-z0-9.-]{2,62}/[A-Za-z0-9._=/-]*/$' || sc_usage_error "--output-prefix must look like s3://bucket/prefix/ (got '$prefix')"
  done
  printf '::check:: scale-and-cost-within-limits PASS instances=%s cost_usd=%s\n' "$INSTANCES" "$COST"

  sc_step git
  sc_require_tools git aws timeout
  sc_require_clean_tree
  local commit sha12
  commit="$(sc_git_sha)"
  sha12="${commit:0:12}"

  sc_step template
  local tpl tpl_src
  tpl_src="$(sc_abs_path "$TEMPLATE")"
  [ -f "$tpl_src" ] || sc_die "$SC_E_REFUSED" "input template not found: $TEMPLATE"
  # The template is copied ONCE into a private mode-700 directory. The credential scan, the
  # checksum and the substitution all read that copy, never the original again, so a concurrent
  # writer cannot show the checksum one file and the substitution another (13-I2-R2 M1).
  sc_private_dir
  tpl="$SC_PRIV/template.json"
  sc_snapshot_file "$tpl_src" "$tpl"
  [ "$(wc -c <"$tpl" | tr -d '[:space:]')" -le 200000 ] || sc_die "$SC_E_REFUSED" "input template is larger than 200000 bytes (the execution input limit is 262144)"
  if grep -Eq 'AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|BEGIN ([A-Z]+ )?PRIVATE KEY|[Bb]earer [A-Za-z0-9._~+/-]{20,}' "$tpl"; then
    sc_die "$SC_E_REFUSED" "the input template looks like it holds a credential: secrets are referenced by ARN, never written here"
  fi
  local k
  for k in runId sizes loaders; do
    grep -q "\"$k\"" "$tpl" || sc_die "$SC_E_REFUSED" "the input template lacks the key \"$k\" (shape: infra/terraform/modules/pipeline/main.tf)"
  done
  local template_sha
  template_sha="$(sc_sha256 "$tpl")"

  sc_step outputs
  local outputs="${OUTPUTS_FILE_ARG:-$OPS/$SC_ENV/outputs.json}"
  local sm_arn="arn:aws:states:${SC_REGION}:<account-id>:stateMachine:scholarchain-${SC_ENV}-bounded-pipeline"
  local raw_bucket="<raw-bucket>" curated_bucket="<curated-bucket>" artifact_bucket="<artifact-bucket>"
  local emr_code_prefix="s3://<artifact-bucket>/emr-code/env=${SC_ENV}/scope=${SCOPE}/"
  if [ -f "$outputs" ]; then
    emr_code_prefix="$(sc_json_get "$outputs" emr_code_prefix_uri)"
    case "$emr_code_prefix" in s3://*/) ;; *) sc_die "$SC_E_REFUSED" "the outputs file $outputs lacks a valid emr_code_prefix_uri" ;; esac
    sm_arn="$(sc_json_get "$outputs" pipeline_state_machine_arn)"
    raw_bucket="$(sc_json_get "$outputs" raw_bucket_name)"
    curated_bucket="$(sc_json_get "$outputs" curated_bucket_name)"
    artifact_bucket="$(sc_json_get "$outputs" artifact_bucket_name)"
    [ -n "$raw_bucket" ] && [ -n "$curated_bucket" ] && [ -n "$artifact_bucket" ] ||
      sc_die "$SC_E_REFUSED" "the outputs file $outputs lacks raw_bucket_name, curated_bucket_name or artifact_bucket_name"
    sc_safe_token "raw_bucket_name" "$raw_bucket"
    sc_safe_token "curated_bucket_name" "$curated_bucket"
    sc_safe_token "artifact_bucket_name" "$artifact_bucket"
  elif [ "$SC_DRY_RUN" = 1 ]; then
    sc_warn "dry-run: outputs file $outputs not found; using placeholders"
  else
    sc_die "$SC_E_REFUSED" "outputs file $outputs not found (written by deploy.sh apply)"
  fi
  printf '%s' "$sm_arn" | grep -Eq "^arn:aws:states:${SC_REGION}:([0-9]{12}|<account-id>):stateMachine:scholarchain-${SC_ENV}-[A-Za-z0-9_-]+$" ||
    sc_die "$SC_E_REFUSED" "pipeline_state_machine_arn is missing or is not a scholarchain-${SC_ENV} state machine in ${SC_REGION}"
  check_deployed_max "$INSTANCES" "$outputs"

  sc_step package
  local pkg="$OPS/$SC_ENV/package-$sha12/package-manifest.env"
  local jar_lines="" hadoop_jar="s3://<artifact-bucket>/emr-code/jars/${commit}/scholarchain-hadoop.jar"
  local er_jar="s3://<artifact-bucket>/emr-code/jars/${commit}/scholarchain-entity-resolution.jar"
  local spark_jar="s3://<artifact-bucket>/emr-code/jars/${commit}/scholarchain-spark.jar"
  if [ -f "$pkg" ]; then
    [ "$(sc_kv_get "$pkg" commit)" = "$commit" ] || sc_die "$SC_E_REFUSED" "$pkg is for another commit: run scripts/package.sh for HEAD"
    jar_lines="$(sed -n -E 's/^jar_[0-9]+=(.*)$/\1/p' "$pkg")"
    local sha uri
    while read -r sha uri; do
      [ -n "$uri" ] || continue
      case "$uri" in
        */scholarchain-hadoop-*) hadoop_jar="$uri" ;;
        */scholarchain-entity-resolution-*) er_jar="$uri" ;;
        */scholarchain-spark*) spark_jar="$uri" ;;
      esac
      printf '%s' "$uri" | grep -Eq "^s3://[a-z0-9.-]+/.+/jars/${commit}/[A-Za-z0-9._-]+\.jar$" || sc_die "$SC_E_REFUSED" "jar uri '$uri' is not a SHA-versioned jar location for $commit"
      if [ "$SC_DRY_RUN" = 1 ]; then
        sc_dry_print aws s3api head-object --bucket "${uri#s3://}" --query Metadata.sha256 --output text
        continue
      fi
      local bucket key remote
      bucket="${uri#s3://}"
      bucket="${bucket%%/*}"
      key="${uri#s3://"$bucket"/}"
      remote="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api head-object --bucket "$bucket" --key "$key" --query 'Metadata.sha256' --output text </dev/null 2>/dev/null)" ||
        sc_die "$SC_E_REFUSED" "jar $uri is not in S3: run scripts/package.sh"
      [ "$remote" = "$sha" ] || sc_die "$SC_E_REFUSED" "jar $uri has sha256 $remote, the package manifest says $sha"
    done <<<"$jar_lines"
    printf '::check:: jars-published-with-recorded-sha256 PASS\n'
  elif [ "$SC_DRY_RUN" = 1 ]; then
    sc_warn "dry-run: $pkg not found; using placeholder jar locations"
  else
    sc_die "$SC_E_REFUSED" "no package manifest for HEAD ($pkg): run scripts/package.sh first"
  fi
  local jar_prefix="${hadoop_jar%/*}/"

  sc_step identity
  sc_aws_identity

  sc_step build-input
  local stamp name run_id
  stamp="$(sc_utc_stamp)"
  name="${SC_ENV}-${sha12}-${stamp}"
  run_id="pipeline-${SC_ENV}-${SNAPSHOT}-${sha12}-${stamp}"
  local input_text
  input_text="$(expand_sizes "$tpl" | sed \
    -e "s|{{GRAPH_ENV_JSON}}|$GRAPH_ENV_JSON|g" -e "s|{{REGION}}|$SC_REGION|g" -e "s|{{EMR_CODE_PREFIX_URI}}|$emr_code_prefix|g" -e "s|{{LOADER_SIZE}}|$LOADER_SIZE|g" \
    -e "s|{{ENV}}|$SC_ENV|g" -e "s|{{COMMIT}}|$commit|g" -e "s|{{SNAPSHOT}}|$SNAPSHOT|g" \
    -e "s|{{SCOPE}}|$SCOPE|g" -e "s|{{CONFIG_VERSION}}|$CONFIG_VERSION|g" -e "s|{{PIPELINE_RUN_ID}}|$run_id|g" \
    -e "s|{{APPROVED_INSTANCES}}|$INSTANCES|g" -e "s|{{JAR_PREFIX}}|$jar_prefix|g" \
    -e "s|{{HADOOP_JAR}}|$hadoop_jar|g" -e "s|{{ENTITY_RESOLUTION_JAR}}|$er_jar|g" -e "s|{{SPARK_JAR}}|$spark_jar|g" \
    -e "s|{{RAW_BUCKET}}|$raw_bucket|g" -e "s|{{CURATED_BUCKET}}|$curated_bucket|g" -e "s|{{ARTIFACT_BUCKET}}|$artifact_bucket|g")"
  local pi
  for pi in "${!PARAM_NAMES[@]}"; do
    input_text="$(printf '%s\n' "$input_text" | sed -e "s|{{${PARAM_NAMES[$pi]}}}|${PARAM_VALUES[$pi]}|g")"
  done
  if printf '%s' "$input_text" | grep -q '{{'; then
    sc_die "$SC_E_REFUSED" "the input still holds an unknown placeholder, or one with no value, after substitution (give each one with --param NAME=VALUE; list: scripts/pipeline-input-template.md): $(printf '%s' "$input_text" | grep -o '{{[^}]*}}' | sort -u | tr '\n' ' ')"
  fi
  json_valid_or_die "$input_text"
  # Spark settings, one file per size, rendered from the committed template (Phase 15 infra-i2 item 2).
  # Rendered text is kept in memory here and written below; its sha256 goes into the approved bundle.
  local settings_tpl="$SC_ROOT/scripts/spark-settings-template.json" si settings_text
  [ -f "$settings_tpl" ] || sc_die "$SC_E_REFUSED" "missing $settings_tpl"
  SETTINGS_LABELS=()
  SETTINGS_TEXTS=()
  # Optional Spark settings (spark-engineer K1): --param overrides, narrow whole numbers, same values
  # for every size. SparkJobSettings has allowUnknownKeys(false): the jar must be rebuilt from the
  # same commit (package.sh) before these keys are used.
  local sp_name sp_def sp_val sp_sed=()
  for sp_def in SPARK_ATTEMPT=1 SPARK_CAP_PAPER=4000 SPARK_CAP_RESEARCHER_PROFILE=3500 SPARK_CAP_COMMUNITY=1500 SPARK_CAP_TOPIC=1000 \
    SPARK_CAP_COLLABORATION_PATH=1000 SPARK_KNOWN_NEIGHBOURS=10 SPARK_EXPORT_MAX_RECORDS=50000 \
    SPARK_PART_TARGET_BYTES=16777216 SPARK_PART_HARD_BYTES=67108864; do
    sp_name="${sp_def%%=*}"
    sp_val="$(param_value "$sp_name")"
    sp_val="${sp_val:-${sp_def#*=}}"
    [[ "$sp_val" =~ ^[0-9]{1,10}$ ]] || sc_usage_error "$sp_name must be a whole number"
    sp_sed+=(-e "s|{{$sp_name}}|$sp_val|g")
  done
  for si in "${!SIZE_LABELS[@]}"; do
    settings_text="$(sed "${sp_sed[@]}" \
      -e "s|{{COMMIT}}|$commit|g" -e "s|{{SNAPSHOT}}|$SNAPSHOT|g" -e "s|{{ENV}}|$SC_ENV|g" -e "s|{{SCOPE}}|$SCOPE|g" \
      -e "s|{{CURATED_BUCKET}}|$curated_bucket|g" -e "s|{{ARTIFACT_BUCKET}}|$artifact_bucket|g" \
      -e "s|{{SIZE_RUN_SEGMENT}}|run=${SIZE_RUNIDS[$si]//:/_}|g" -e "s|{{SIZE}}|${SIZE_LABELS[$si]}|g" "$settings_tpl")"
    if printf '%s' "$settings_text" | grep -q '{{'; then
      sc_die "$SC_E_REFUSED" "spark-settings-template.json holds an unknown placeholder: $(printf '%s' "$settings_text" | grep -o '{{[^}]*}}' | sort -u | tr '\n' ' ')"
    fi
    json_valid_or_die "$settings_text"
    SETTINGS_LABELS+=("${SIZE_LABELS[$si]}")
    SETTINGS_TEXTS+=("$settings_text")
  done
  local dir="$OPS/$SC_ENV/pipeline-$name"
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_info "dry-run: would write input.json and approved-bundle.txt under $dir"
    sc_info "dry-run: execution name would be $name, orchestration run id $run_id"
    return 0
  fi
  mkdir -p "$dir"
  sc_require_plain_dir "$(sc_ops_base)" "$dir" "prepared directory"
  printf '%s\n' "$input_text" >"$dir/input.json"
  local input_sha
  input_sha="$(sc_sha256 "$dir/input.json")"
  mkdir -p "$dir/spark-settings"
  for si in "${!SETTINGS_LABELS[@]}"; do
    printf '%s\n' "${SETTINGS_TEXTS[$si]}" >"$dir/spark-settings/${SETTINGS_LABELS[$si]}.json"
  done
  # Everything start decides on or records is INSIDE the approved bundle (review 02, m2): the
  # provenance fields (snapshot, scope, config version, approval reference, output prefixes) and the
  # jar locations with their sha256, not in a second unhashed file.
  {
    printf 'schema=scholarchain-pipeline-bundle/v2\n'
    printf 'environment=%s\ncommit=%s\nimage_tag=%s\nexecution_name=%s\npipeline_run_id=%s\n' "$SC_ENV" "$commit" "$commit" "$name" "$run_id"
    printf 'state_machine_arn=%s\naccount=%s\n' "$sm_arn" "$SC_ACCOUNT"
    printf 'dataset_snapshot=%s\nscope=%s\nconfig_version=%s\napproval_ref=%s\n' "$SNAPSHOT" "$SCOPE" "$CONFIG_VERSION" "$APPROVAL_REF"
    printf 'template_sha256=%s\ninput_sha256=%s\n' "$template_sha" "$input_sha"
    printf 'approved_instances=%s\napproved_cost_usd=%s\ncreated_utc=%s\n' "$INSTANCES" "$COST" "$(sc_utc_iso)"
    for pi in "${!SIZE_LABELS[@]}"; do printf 'size=%s %s\n' "${SIZE_LABELS[$pi]}" "${SIZE_RUNIDS[$pi]}"; done
    printf 'loader_size=%s\n' "$LOADER_SIZE"
    printf 'emr_code_prefix=%s\n' "$emr_code_prefix"
    for si in "${!SETTINGS_LABELS[@]}"; do
      printf 'spark_settings=%s %s\n' "${SETTINGS_LABELS[$si]}" "$(sc_sha256 "$dir/spark-settings/${SETTINGS_LABELS[$si]}.json")"
    done
    for prefix in ${OUTPUT_PREFIXES[@]+"${OUTPUT_PREFIXES[@]}"}; do printf 'output_prefix=%s\n' "$prefix"; done
    for pi in "${!PARAM_NAMES[@]}"; do printf 'param=%s=%s\n' "${PARAM_NAMES[$pi]}" "${PARAM_VALUES[$pi]}"; done
    while read -r sha uri; do [ -z "$uri" ] || printf 'jar=%s %s\n' "$sha" "$uri"; done <<<"$jar_lines"
  } >"$dir/approved-bundle.txt"
  local bundle_sha
  bundle_sha="$(sc_sha256 "$dir/approved-bundle.txt")"
  sc_step review
  sc_info "execution input follows (it holds no secret)"
  while IFS= read -r line; do printf '::input:: %s\n' "$line"; done <"$dir/input.json"
  sc_info "approved scale: $INSTANCES instances; approved cost: USD $COST; approval_ref=$APPROVAL_REF"
  sc_info "prepared_dir=$dir bundle_sha256=$bundle_sha"
  sc_info "after the human approves: bash scripts/run-bounded-pipeline.sh start --env $SC_ENV --prepared-dir $dir --approved-bundle-sha256 $bundle_sha"
}

# ---------------------------------------------------------------------------------------------
# One-line, bounded, printable text for evidence.
clean_text() { printf '%s' "$1" | tr '\r\n\t' '   ' | tr -cd '[:print:]' | cut -c1-2000; }

do_start() {
  sc_step prepared-dir
  [ -n "$PREPARED_ARG" ] && [ -n "$APPROVED_BUNDLE" ] || sc_usage_error "start needs --prepared-dir and --approved-bundle-sha256"
  sc_require_hex "$APPROVED_BUNDLE" "--approved-bundle-sha256" 64 64
  local dir="${PREPARED_ARG%/}"
  case "$dir" in
    *..*) sc_die "$SC_E_REFUSED" "--prepared-dir may not contain '..'" ;;
    "$OPS/$SC_ENV/pipeline-"*) ;;
    *) sc_die "$SC_E_REFUSED" "--prepared-dir must be a directory under $OPS/$SC_ENV/ made by 'prepare'" ;;
  esac
  sc_require_plain_dir "$(sc_ops_base)" "$dir" "prepared directory"
  [ -f "$dir/approved-bundle.txt" ] && [ -f "$dir/input.json" ] ||
    sc_die "$SC_E_REFUSED" "$dir is not a prepared directory"

  sc_step snapshot
  # One private copy of the two approval artifacts. The bundle is hashed BEFORE any value is read
  # from it; every later read and the Step Functions input come from the copy.
  sc_private_dir
  local snap="$SC_PRIV" b
  b="$snap/approved-bundle.txt"
  sc_snapshot_file "$dir/approved-bundle.txt" "$b"
  sc_snapshot_file "$dir/input.json" "$snap/input.json"

  sc_step gate-approval
  local bundle_now
  bundle_now="$(sc_sha256 "$b")"
  sc_info "bundle_sha256=$bundle_now approved=$APPROVED_BUNDLE"
  [ "$bundle_now" = "$APPROVED_BUNDLE" ] || sc_die "$SC_E_APPROVAL" "the bundle checksum is not the one the human approved"
  printf '::check:: bundle-checksum-approved PASS\n'
  [ "$(sc_kv_get "$b" schema)" = "scholarchain-pipeline-bundle/v2" ] || sc_die "$SC_E_REFUSED" "unsupported bundle schema"
  [ "$(sc_kv_get "$b" environment)" = "$SC_ENV" ] || sc_die "$SC_E_REFUSED" "the prepared directory is for another environment"
  local commit name sm_arn acct input_sha inst cost
  commit="$(sc_kv_get "$b" commit)"
  name="$(sc_kv_get "$b" execution_name)"
  sm_arn="$(sc_kv_get "$b" state_machine_arn)"
  acct="$(sc_kv_get "$b" account)"
  input_sha="$(sc_kv_get "$b" input_sha256)"
  inst="$(sc_kv_get "$b" approved_instances)"
  cost="$(sc_kv_get "$b" approved_cost_usd)"
  printf '%s' "$name" | grep -Eq '^[A-Za-z0-9_-]{1,80}$' || sc_die "$SC_E_REFUSED" "bad execution name in the bundle"
  [ "$(sc_sha256 "$snap/input.json")" = "$input_sha" ] || sc_die "$SC_E_APPROVAL" "input.json changed after prepare"
  printf '::check:: input-matches-bundle PASS\n'
  check_limits "$inst" "$cost"
  printf '::check:: scale-and-cost-within-limits PASS instances=%s cost_usd=%s\n' "$inst" "$cost"
  check_deployed_max "$inst" "${OUTPUTS_FILE_ARG:-$OPS/$SC_ENV/outputs.json}"

  sc_step gate-git
  sc_require_tools git aws timeout
  sc_require_clean_tree
  [ "$(sc_git_sha)" = "$commit" ] || sc_die "$SC_E_APPROVAL" "HEAD is not the commit the input was prepared for ($commit)"
  printf '::check:: head-equals-prepared-commit PASS\n'

  sc_step identity
  sc_aws_identity
  if [ "$SC_DRY_RUN" != 1 ]; then
    [ "$SC_ACCOUNT" = "$acct" ] || sc_die "$SC_E_APPROVAL" "the caller's account is not the prepared account"
  fi
  case "$SC_CALLER_ARN" in
    *"tf-apply/"* | *"tf-cleanup/"*) sc_warn "run the pipeline with the application deploy role, not an apply or cleanup role" ;;
  esac

  # Spark settings: the files hashed into the approved bundle are copied to the private directory,
  # re-hashed, and put under <emr_code_prefix>settings/<pipeline run id>/ (the one prefix the app
  # deploy role may write and the EMR instance role may read), never overwriting (If-None-Match).
  sc_step upload-spark-settings
  local pr_id ec_prefix sbucket skeybase sline slabel ssha sfile
  pr_id="$(sc_kv_get "$b" pipeline_run_id)"
  ec_prefix="$(sc_kv_get "$b" emr_code_prefix)"
  case "$ec_prefix" in s3://*/) ;; *) sc_die "$SC_E_REFUSED" "the bundle has no valid emr_code_prefix" ;; esac
  sbucket="${ec_prefix#s3://}"
  sbucket="${sbucket%%/*}"
  skeybase="${ec_prefix#s3://"$sbucket"/}settings/${pr_id}"
  mkdir -p "$snap/spark-settings"
  while read -r sline; do
    [ -n "$sline" ] || continue
    slabel="${sline%% *}"
    ssha="${sline#* }"
    [[ "$slabel" =~ ^[a-z0-9]{1,12}$ ]] || sc_die "$SC_E_REFUSED" "bad settings label in the bundle"
    sc_require_hex "$ssha" "spark_settings sha256" 64 64
    sfile="$snap/spark-settings/$slabel.json"
    sc_snapshot_file "$dir/spark-settings/$slabel.json" "$sfile"
    [ "$(sc_sha256 "$sfile")" = "$ssha" ] || sc_die "$SC_E_APPROVAL" "spark settings $slabel changed after prepare"
    if [ "$SC_DRY_RUN" = 1 ]; then
      sc_dry_print aws s3api put-object --bucket "$sbucket" --key "$skeybase/$slabel.json" --body "<$slabel.json>" --metadata "sha256=$ssha" --checksum-algorithm SHA256 --if-none-match '*'
    else
      # A retried start (after a transient StartExecution failure) finds its own settings already
      # there: an existing object whose sha256 metadata equals the bundle is "already uploaded"; any
      # other content is refused, never overwritten.
      local remote_sha=""
      remote_sha="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api head-object --bucket "$sbucket" --key "$skeybase/$slabel.json" \
        --query 'Metadata.sha256' --output text </dev/null 2>/dev/null)" || remote_sha=""
      if [ -n "$remote_sha" ] && [ "$remote_sha" != None ]; then
        [ "$remote_sha" = "$ssha" ] ||
          sc_die "$SC_E_REFUSED" "spark settings $skeybase/$slabel.json already exist with a different sha256: prepare a new run (nothing is overwritten)"
        printf '::check:: spark-settings-already-uploaded %s\n' "$slabel"
        continue
      fi
      sc_timeout "$SC_AWS_TIMEOUT_S" aws s3api put-object --bucket "$sbucket" --key "$skeybase/$slabel.json" \
        --body "$(sc_native_path "$sfile")" --metadata "sha256=$ssha" --checksum-algorithm SHA256 --if-none-match '*' \
        --query ETag --output text >/dev/null </dev/null ||
        sc_die "$SC_E_FAIL" "put-object failed for spark settings $slabel (If-None-Match refuses an object created meanwhile)"
    fi
    printf '::check:: spark-settings-uploaded %s\n' "$slabel"
  done < <(sed -n -E 's/^spark_settings=(.*)$/\1/p' "$b")

  sc_step start-execution
  local exec_arn="arn:aws:states:${SC_REGION}:<account-id>:execution:<state-machine>:${name}"
  local input_now
  input_now="$(sc_sha256 "$snap/input.json")"
  [ "$input_now" = "$input_sha" ] || sc_die "$SC_E_APPROVAL" "the private input copy changed before the start"
  sc_info "input_copy_sha256=$input_now"
  # Built apart from the command line: a failed conversion must stop here, not send an empty --input.
  local input_uri
  input_uri="$(input_file_uri "$snap/input.json")" || sc_die "$SC_E_REFUSED" "could not build the input file URI (nothing was started)"
  [ -n "$input_uri" ] || sc_die "$SC_E_REFUSED" "the input file URI is empty (nothing was started)"
  sc_capture exec_arn "$exec_arn" "$SC_AWS_TIMEOUT_S" aws stepfunctions start-execution \
    --state-machine-arn "$sm_arn" --name "$name" --input "$input_uri" --query executionArn --output text
  sc_info "execution_arn=$exec_arn"

  sc_step poll
  local status="RUNNING" started=$SECONDS
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print aws stepfunctions describe-execution --execution-arn "$exec_arn" --query status --output text
    sc_info "dry-run: would poll every ${POLL_S}s for at most ${TIMEOUT_S}s and write $dir/pipeline-evidence.env"
    return 0
  fi
  while :; do
    status="$(sc_retry_read_out aws stepfunctions describe-execution --execution-arn "$exec_arn" --query status --output text)"
    sc_info "status=$status elapsed=$((SECONDS - started))s"
    [ "$status" = "RUNNING" ] || break
    if [ $((SECONDS - started)) -ge "$TIMEOUT_S" ]; then
      status="RUNNING_AT_TIMEOUT"
      break
    fi
    sleep "$POLL_S"
  done

  local err="" cause="" t_start="" t_stop=""
  t_start="$(sc_retry_read_out aws stepfunctions describe-execution --execution-arn "$exec_arn" --query startDate --output text || true)"
  if [ "$status" != "RUNNING_AT_TIMEOUT" ]; then
    t_stop="$(sc_retry_read_out aws stepfunctions describe-execution --execution-arn "$exec_arn" --query stopDate --output text || true)"
  fi
  if [ "$status" != "SUCCEEDED" ] && [ "$status" != "RUNNING_AT_TIMEOUT" ]; then
    err="$(clean_text "$(sc_retry_read_out aws stepfunctions describe-execution --execution-arn "$exec_arn" --query error --output text || true)")"
    cause="$(clean_text "$(sc_retry_read_out aws stepfunctions describe-execution --execution-arn "$exec_arn" --query cause --output text || true)")"
  fi

  local run_dirs="" prefix listing
  if [ "$status" = "SUCCEEDED" ]; then
    sc_step outputs
    while read -r prefix; do
      [ -n "$prefix" ] || continue
      if listing="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws s3 ls "$prefix" 2>/dev/null)"; then
        run_dirs+="$(printf '%s\n' "$listing" | sed -n -E "s|^[[:space:]]*PRE (run=[^/]+)/.*$|run_dir=${prefix}\\1/|p")"$'\n'
      else
        sc_warn "could not list $prefix (read-only; the identity may lack s3:ListBucket)"
        run_dirs+="run_dir_unlisted=${prefix}"$'\n'
      fi
    done < <(sed -n -E 's/^output_prefix=(.*)$/\1/p' "$b")
    # Run collection (Phase 15 spark-engineer routing): the per-run statistics and the known-neighbour
    # list under <outputRoot>/run=<runId>/run/ are copied next to the evidence, so archive-evidence.sh
    # keeps them. Read-only S3 GETs; a file that is absent (the optional settings were off) or
    # unreadable is a warning, never a failure.
    local rd rname
    while read -r rd; do
      [ -n "$rd" ] || continue
      rname="${rd%/}"
      rname="${rname##*/}"
      [[ "$rname" =~ ^run=[A-Za-z0-9_]+$ ]] || continue
      mkdir -p "$dir/run-files/$rname"
      local rf
      for rf in run-stats.json known-neighbours.json; do
        sc_timeout "$SC_AWS_TIMEOUT_S" aws s3 cp --only-show-errors "${rd}run/$rf" "$dir/run-files/$rname/$rf" </dev/null >/dev/null 2>&1 ||
          sc_warn "could not copy ${rd}run/$rf (absent or unreadable)"
      done
    done < <(printf '%s' "$run_dirs" | sed -n -E 's/^run_dir=(.*)$/\1/p')
  fi

  sc_step evidence
  {
    printf 'schema=scholarchain-pipeline-evidence/v2\n'
    # The approved bundle (hash-bound) is the provenance record: snapshot, scope, config version,
    # approval reference, output prefixes, jars, state machine, approved scale and cost.
    sed -e '/^schema=/d' "$b"
    printf 'bundle_sha256=%s\nexecution_arn=%s\n' "$bundle_now" "$exec_arn"
    printf 'status=%s\nstarted=%s\nstopped=%s\n' "$status" "$t_start" "$t_stop"
    printf 'error=%s\ncause=%s\n' "$err" "$cause"
    printf 'caller_arn=%s\nrecorded_utc=%s\n' "$SC_CALLER_ARN" "$(sc_utc_iso)"
    printf '%s' "$run_dirs"
  } >"$dir/pipeline-evidence.env"
  sc_info "wrote $dir/pipeline-evidence.env"

  case "$status" in
    SUCCEEDED) sc_info "pipeline execution SUCCEEDED" ;;
    RUNNING_AT_TIMEOUT)
      sc_warn "the execution is STILL RUNNING and was NOT stopped: $exec_arn. The state machine and the EMR cluster have their own timeouts; a human decides whether to stop it."
      sc_die "$SC_E_TIMEOUT" "polling limit of ${TIMEOUT_S}s reached (evidence: $dir/pipeline-evidence.env)"
      ;;
    *)
      printf '::fail:: pipeline execution %s error=%s\n' "$status" "${err:-none}" >&2
      printf '::fail:: cause=%s\n' "${cause:-none}" >&2
      sc_die "$SC_E_VERIFY" "the execution ended in $status (evidence: $dir/pipeline-evidence.env; the execution history is in the Step Functions console)"
      ;;
  esac
}

# sc_retry_read_out <aws command...>: a read-only call with retries; prints stdout.
sc_retry_read_out() {
  local n=1 out rc
  while :; do
    rc=0
    out="$(sc_timeout "$SC_AWS_TIMEOUT_S" "$@")" || rc=$?
    if [ "$rc" -eq 0 ]; then
      printf '%s' "$out"
      return 0
    fi
    if [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then
      sc_die "$SC_E_TIMEOUT" "timed out: $(sc_quote "$@")"
    fi
    [ "$n" -lt 3 ] || return "$rc"
    sc_warn "read-only call failed (exit $rc), attempt $n of 3"
    n=$((n + 1))
    sleep 5
  done
}

case "$SUBCOMMAND" in
  prepare) do_prepare ;;
  start) do_start ;;
  load-fixture-prepare) fx_prepare ;;
  load-fixture-start) fx_start ;;
esac
