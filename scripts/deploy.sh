#!/usr/bin/env bash
# deploy.sh -- two separate steps (phase-12 decision D-02 item 1).
# Owner: infra-engineer (scripts/**).
#
#   apply   intended for the human only, with the apply-role profile. Applies exactly the saved
#           plan whose checksum the human approved. Nothing else.
#   verify  run by deploy-engineer. Read-only: no terraform, no write call to AWS, no apply
#           permission needed. Checks the deployed revision and writes the release record and the
#           deployment report.
#
# WHAT PROTECTS APPLY (read this before relying on it)
#   The terminal check below is a SPEED BUMP against an accidental pipe or an unattended run. It
#   does NOT prove that a human is present: a pseudo-terminal wrapper satisfies it. The real
#   controls are (1) the apply-role credentials, which only the human holds (a planning identity
#   with read plus plan permissions is separate and cannot apply, see plan.sh), and (2) the agent
#   permission rules that deny running this subcommand (pending factory-engineer and the human).
#   The checksum and manifest gates stop a stale or edited plan; they do not authenticate a person.
#
# USAGE
#   bash scripts/deploy.sh apply  --env dev --plan-dir DIR --approved-checksum SHA256
#                                 --approved-manifest-sha256 SHA256
#                                 [--accept-stateful-actions] [--skip-image-check] [--dry-run]
#   bash scripts/deploy.sh verify --env dev [--plan-dir DIR] [--outputs-file FILE]
#                                 [--allow-zero-tasks] [--allow-alarms] [--reports-dir DIR] [--dry-run]
#   bash scripts/deploy.sh --help
#
# COMMON OPTIONS
#   --env ENV          dev (default) or staging. Staging is code only (README residual R2): both
#                      steps accept it only with --dry-run and refuse a real run (exit 3).
#   --plan-dir DIR     a plan directory exactly as printed by scripts/plan.sh (relative to the
#                      repository root). Default: the one named by $SCHOLARCHAIN_OPS_DIR/<env>/LATEST.
#   --dry-run          print every command that would run, run none, write nothing. The local gates
#                      (manifest, clean tree, commit, checksum, lock file) still run when a plan
#                      directory exists, so a dry run shows which gate would refuse.
#
# APPLY GATES (all must hold; the first failure stops the script before terraform runs)
#   0. one private snapshot: plan.tfplan, plan.sha256, plan-manifest.env and the lock file are
#      copied ONCE into a private mktemp directory (mode 700). Every value below is hashed and read
#      from that copy, and only that copy is given to terraform. A symbolic link anywhere on the
#      plan path is refused (real paths are compared). Swapping a file after the copy changes nothing.
#   1. a foreground terminal: stdin and stdout must be terminals (a speed bump, not proof of a human).
#   2. the sha256 of plan-manifest.env equals --approved-manifest-sha256 (the manifest decides the
#      dirty, stateful and commit gates, so it is approved by hash, as plan.sh prints it).
#   3. the working tree is clean and HEAD equals the commit recorded in the plan manifest, and the
#      plan was not made from a dirty tree.
#   4. the sha256 of plan.tfplan equals the checksum recorded by plan.sh AND the value the human
#      passes in --approved-checksum.
#   5. .terraform.lock.hcl is unchanged since the plan.
#   6. a plan that destroys or replaces a stateful resource needs --accept-stateful-actions.
#   7. the caller is the scholarchain-<env>-tf-apply role in the account recorded in the manifest.
#   8. the image for the plan's commit exists in ECR (skip with --skip-image-check ONLY on the first
#      apply, when the repository does not exist yet).
#   Then: terraform init (lock file read-only), a last hash of the private plan copy, terraform
#   apply of that copy (no -auto-approve exists anywhere), terraform output saved as the outputs file.
#
# VERIFY CHECKS (each prints ::check:: NAME PASS|FAIL; any FAIL exits 5)
#   ecr-image-digest, per service: ecs-stable, ecs-desired-running, taskdef-image (the task
#   definition image equals <repository>:<Git SHA>), running-task-digest (running containers
#   run the ECR digest of that tag), then cloudwatch-alarms (no alarm of the environment in ALARM).
#   Read-only AWS calls used: sts get-caller-identity, ecr describe-images, ecs wait
#   services-stable, ecs describe-services, ecs describe-task-definition, ecs list-tasks,
#   ecs describe-tasks, cloudwatch describe-alarms. Run it with the read-only role
#   scholarchain-<env>-ops-read (infra/terraform/bootstrap, policy part "verify"; phase-12 D-03
#   item 5): the human configures the profile from the bootstrap output ops_read_role_arn.
#   For a plan made by scripts/rollback.sh (manifest purpose=rollback) verify adds
#   rollback-digest-matches: the ECR digest of the plan's image tag equals the digest the
#   last known-good release record had, and the new release record carries rolled_back_from_tag.
#   --allow-zero-tasks accepts a service scaled to 0 (an infrastructure-only apply).
#   --allow-alarms accepts alarms in ALARM (recorded in the report).
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       the apply step: the scholarchain-<env>-tf-apply role profile
#                                     (human-held; it trusts only the human's Identity Center role).
#                                     verify: the scholarchain-<env>-ops-read role profile.
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID   optional account guard.
#   SCHOLARCHAIN_BACKEND_CONFIG       optional path of the untracked backend config file (bucket,
#                                     kms_key_id) given to terraform init as -backend-config; the
#                                     alternative is TF_CLI_ARGS_init (infra/terraform/README.md).
#   SCHOLARCHAIN_OPS_DIR              plans, manifests, outputs (default .ops).
#   SCHOLARCHAIN_TF_TIMEOUT_S, SCHOLARCHAIN_AWS_TIMEOUT_S, SCHOLARCHAIN_WAIT_TIMEOUT_S
#
# OUTPUTS
#   apply : <plan-dir>/apply.log  <plan-dir>/apply-record.env  <plan-dir>/contract-outputs.json
#           $SCHOLARCHAIN_OPS_DIR/<env>/outputs.json (read by package.sh, smoke-test.sh, verify)
#   verify: reports/releases/<env>-<sha12>-<UTC>.json   (only when every check passes)
#           reports/deployments/<env>-<sha12>-<UTC>.md  (always, with the failures if any)
#           Neither file contains an account id.
#
# EXIT CODES
#   0 success                         2 usage error
#   3 precondition refused (staging, dirty tree, no terminal, missing plan, wrong identity, tool)
#   4 approval gate failed (checksum or manifest mismatch, commit changed, lock file changed,
#     stateful action not accepted)
#   5 verification failed (verify)    6 a cloud call timed out
#   1 unexpected failure (apply: terraform failed; re-plan, never retry the same plan blindly)
#
# HUMAN APPROVAL POINTS
#   apply: the human passes the approved plan checksum and manifest checksum (both printed by
#   plan.sh) and answers for any stateful action.
#   verify: none (read-only); a failed verify is reported, never auto-repaired.

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init deploy.sh "${BASH_SOURCE[0]}"

SUBCOMMAND=""
SC_ENV="dev"
PLAN_DIR_ARG=""
APPROVED=""
APPROVED_MANIFEST=""
ACCEPT_STATEFUL=0
SKIP_IMAGE_CHECK=0
OUTPUTS_FILE_ARG=""
ALLOW_ZERO=0
ALLOW_ALARMS=0
REPORTS_DIR="reports"

if [ $# -eq 0 ]; then
  sc_usage_error "a subcommand is required: apply or verify"
fi
case "$1" in
  --help | -h)
    sc_help "$SC_SELF"
    trap - EXIT ERR
    exit 0
    ;;
  apply | verify)
    SUBCOMMAND="$1"
    shift
    ;;
  *) sc_usage_error "unknown subcommand '$1' (apply or verify)" ;;
esac

while [ $# -gt 0 ]; do
  case "$1" in
    --help | -h)
      sc_help "$SC_SELF"
      trap - EXIT ERR
      exit 0
      ;;
    --env)
      [ $# -ge 2 ] || sc_usage_error "--env needs a value"
      SC_ENV="$2"
      shift 2
      ;;
    --plan-dir)
      [ $# -ge 2 ] || sc_usage_error "--plan-dir needs a path"
      PLAN_DIR_ARG="$2"
      shift 2
      ;;
    --approved-checksum)
      [ $# -ge 2 ] || sc_usage_error "--approved-checksum needs a value"
      APPROVED="$2"
      shift 2
      ;;
    --approved-manifest-sha256)
      [ $# -ge 2 ] || sc_usage_error "--approved-manifest-sha256 needs a value"
      APPROVED_MANIFEST="$2"
      shift 2
      ;;
    --accept-stateful-actions)
      ACCEPT_STATEFUL=1
      shift
      ;;
    --skip-image-check)
      SKIP_IMAGE_CHECK=1
      shift
      ;;
    --outputs-file)
      [ $# -ge 2 ] || sc_usage_error "--outputs-file needs a path"
      OUTPUTS_FILE_ARG="$2"
      shift 2
      ;;
    --allow-zero-tasks)
      ALLOW_ZERO=1
      shift
      ;;
    --allow-alarms)
      ALLOW_ALARMS=1
      shift
      ;;
    --reports-dir)
      [ $# -ge 2 ] || sc_usage_error "--reports-dir needs a path"
      REPORTS_DIR="$2"
      shift 2
      ;;
    --dry-run)
      SC_DRY_RUN=1
      shift
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
if [ "$SUBCOMMAND" = verify ]; then
  [ -z "$APPROVED" ] || sc_usage_error "--approved-checksum belongs to apply"
  [ -z "$APPROVED_MANIFEST" ] || sc_usage_error "--approved-manifest-sha256 belongs to apply"
else
  [ -n "$APPROVED" ] || sc_usage_error "apply needs --approved-checksum <sha256 of the plan the human approved>"
  sc_require_hex "$APPROVED" "--approved-checksum" 64 64
  [ -n "$APPROVED_MANIFEST" ] || sc_usage_error "apply needs --approved-manifest-sha256 <sha256 of plan-manifest.env, printed by plan.sh>"
  sc_require_hex "$APPROVED_MANIFEST" "--approved-manifest-sha256" 64 64
fi
sc_refuse_staging "$SUBCOMMAND"
sc_info "subcommand=$SUBCOMMAND environment=$SC_ENV dry_run=$SC_DRY_RUN"

OPS="$(sc_ops_dir)"
ENV_DIR="infra/terraform/environments/$SC_ENV"

# ---------------------------------------------------------------------------------------------
# Plan directory and manifest (shared by both steps).
# ---------------------------------------------------------------------------------------------
resolve_plan_dir() {
  local d="$PLAN_DIR_ARG" latest
  if [ -z "$d" ]; then
    [ -f "$OPS/$SC_ENV/LATEST" ] && [ ! -L "$OPS/$SC_ENV/LATEST" ] || sc_die "$SC_E_REFUSED" "no --plan-dir given and no plain $OPS/$SC_ENV/LATEST (run scripts/plan.sh first)"
    latest="$(cat "$OPS/$SC_ENV/LATEST")"
    printf '%s' "$latest" | grep -Eq '^[A-Za-z0-9._-]+$' || sc_die "$SC_E_REFUSED" "$OPS/$SC_ENV/LATEST does not hold a plain plan directory name"
    d="$OPS/$SC_ENV/$latest"
  fi
  d="${d%/}"
  case "$d" in
    *..*) sc_die "$SC_E_REFUSED" "--plan-dir may not contain '..'" ;;
    "$OPS/$SC_ENV/"*) ;;
    *) sc_die "$SC_E_REFUSED" "--plan-dir must be a plan directory under $OPS/$SC_ENV/ as printed by plan.sh" ;;
  esac
  sc_require_plain_dir "$(sc_ops_base)" "$d" "plan directory"
  [ -f "$d/plan-manifest.env" ] || sc_die "$SC_E_REFUSED" "missing $d/plan-manifest.env"
  PLAN_DIR="$d"
  sc_info "plan_dir=$PLAN_DIR"
}

# load_manifest <file>: parse a plan manifest into the M_* variables. apply passes its PRIVATE COPY
# (already matched to the approved manifest checksum); verify, which gates nothing, passes the
# original.
load_manifest() {
  MANIFEST="$1"
  M_SCHEMA="$(sc_kv_get "$MANIFEST" schema)"
  M_ENV="$(sc_kv_get "$MANIFEST" environment)"
  M_COMMIT="$(sc_kv_get "$MANIFEST" commit)"
  M_IMAGE_TAG="$(sc_kv_get "$MANIFEST" image_tag)"
  M_DIRTY="$(sc_kv_get "$MANIFEST" dirty)"
  M_ACCOUNT="$(sc_kv_get "$MANIFEST" account)"
  M_PLAN_SHA="$(sc_kv_get "$MANIFEST" plan_sha256)"
  M_LOCK_SHA="$(sc_kv_get "$MANIFEST" lock_sha256)"
  M_STATEFUL_BAD="$(sc_kv_get "$MANIFEST" stateful_destroy_or_replace)"
  M_DESTROY="$(sc_kv_get "$MANIFEST" destroy)"
  M_PURPOSE="$(sc_kv_get "$MANIFEST" purpose)"
  M_RB_FROM="$(sc_kv_get "$MANIFEST" rollback_from_tag)"
  M_RB_DIGEST="$(sc_kv_get "$MANIFEST" rollback_expected_digest)"
  [ "$M_SCHEMA" = "scholarchain-plan/v1" ] || sc_die "$SC_E_REFUSED" "unsupported plan manifest schema '$M_SCHEMA'"
  [ "$M_ENV" = "$SC_ENV" ] || sc_die "$SC_E_REFUSED" "the plan is for environment '$M_ENV', not '$SC_ENV'"
  sc_require_hex "$M_COMMIT" "manifest commit" 40 40
  sc_require_hex "$M_IMAGE_TAG" "manifest image_tag" 7 40
  sc_info "plan_commit=$M_COMMIT"
}

# snapshot_plan: copy the approval artifacts once into the private directory and bind the manifest
# to the approved manifest checksum before any value is read from it.
SNAP=""
snapshot_plan() {
  sc_private_dir
  SNAP="$SC_PRIV"
  sc_snapshot_file "$PLAN_DIR/plan-manifest.env" "$SNAP/plan-manifest.env"
  sc_snapshot_file "$PLAN_DIR/plan.tfplan" "$SNAP/plan.tfplan"
  sc_snapshot_file "$PLAN_DIR/plan.sha256" "$SNAP/plan.sha256"
  if [ -e "$ENV_DIR/.terraform.lock.hcl" ] || [ -L "$ENV_DIR/.terraform.lock.hcl" ]; then
    sc_snapshot_file "$ENV_DIR/.terraform.lock.hcl" "$SNAP/lock.hcl"
  fi
  local msha
  msha="$(sc_sha256 "$SNAP/plan-manifest.env")"
  sc_info "manifest_sha256=$msha approved=$APPROVED_MANIFEST"
  [ "$msha" = "$APPROVED_MANIFEST" ] || sc_die "$SC_E_APPROVAL" "the plan manifest is not the one the human approved (it was edited, or the approved manifest checksum is wrong)"
  printf '::check:: plan-manifest-approved PASS\n'
  load_manifest "$SNAP/plan-manifest.env"
}

# ---------------------------------------------------------------------------------------------
# apply
# ---------------------------------------------------------------------------------------------
do_apply() {
  sc_step preflight
  sc_require_tools git terraform aws timeout
  if [ "$SC_DRY_RUN" != 1 ]; then
    if [ ! -t 0 ] || [ ! -t 1 ]; then
      sc_die "$SC_E_REFUSED" "apply must run in a foreground terminal (stdin and stdout must be terminals). This is a speed bump against a pipe or an unattended run, NOT proof of a human: the real controls are the human-held apply credentials and the agent permission rules."
    fi
  else
    sc_info "dry-run: a real apply additionally requires stdin and stdout to be terminals (a speed bump, not proof of a human)"
  fi

  sc_step gate-plan
  resolve_plan_dir
  snapshot_plan
  [ "$M_DIRTY" = "false" ] || sc_die "$SC_E_APPROVAL" "the plan was made from a dirty tree (dirty=$M_DIRTY); make a clean plan"
  printf '::check:: plan-from-clean-tree PASS\n'

  sc_step gate-git
  sc_require_clean_tree
  local head
  head="$(sc_git_sha)"
  [ "$head" = "$M_COMMIT" ] || sc_die "$SC_E_APPROVAL" "HEAD ($head) is not the commit the plan was made from ($M_COMMIT); re-run scripts/plan.sh"
  printf '::check:: head-equals-plan-commit PASS\n'

  sc_step gate-checksum
  local actual recorded
  actual="$(sc_sha256 "$SNAP/plan.tfplan")"
  recorded="$(awk 'NR == 1 { print $1 }' "$SNAP/plan.sha256" 2>/dev/null || true)"
  sc_info "plan_sha256=$actual approved=$APPROVED recorded=$recorded"
  [ "$actual" = "$recorded" ] || sc_die "$SC_E_APPROVAL" "the plan file no longer matches the checksum recorded by plan.sh (the file changed)"
  [ "$actual" = "$M_PLAN_SHA" ] || sc_die "$SC_E_APPROVAL" "the plan file does not match plan_sha256 in the manifest"
  [ "$actual" = "$APPROVED" ] || sc_die "$SC_E_APPROVAL" "the plan checksum is not the one the human approved"
  printf '::check:: plan-checksum-approved PASS\n'

  sc_step gate-lockfile
  local lock_now="absent"
  if [ -f "$SNAP/lock.hcl" ]; then
    lock_now="$(sc_sha256 "$SNAP/lock.hcl")"
  fi
  [ "$lock_now" = "$M_LOCK_SHA" ] || sc_die "$SC_E_APPROVAL" "$ENV_DIR/.terraform.lock.hcl changed since the plan"
  printf '::check:: lock-file-unchanged PASS\n'

  sc_step gate-stateful
  if [ "${M_STATEFUL_BAD:-0}" -gt 0 ]; then
    if [ "$ACCEPT_STATEFUL" != 1 ]; then
      sc_die "$SC_E_APPROVAL" "the plan destroys or replaces $M_STATEFUL_BAD stateful resource(s); pass --accept-stateful-actions only after the human explained each one (plan-summary.txt)"
    fi
    sc_warn "stateful destroy or replace ACCEPTED explicitly ($M_STATEFUL_BAD)"
  fi
  if [ "${M_DESTROY:-0}" -gt 0 ]; then
    sc_warn "the approved plan destroys $M_DESTROY resource(s)"
  fi
  printf '::check:: stateful-actions-accepted PASS\n'

  sc_step identity
  sc_aws_identity
  if [ "$SC_DRY_RUN" != 1 ]; then
    [ "$SC_ACCOUNT" = "$M_ACCOUNT" ] || sc_die "$SC_E_REFUSED" "the caller's account is not the account the plan was made for"
    case "$SC_CALLER_ARN" in
      *"assumed-role/scholarchain-${SC_ENV}-tf-apply/"*) ;;
      *) sc_die "$SC_E_REFUSED" "apply must run as the scholarchain-${SC_ENV}-tf-apply role (set AWS_PROFILE to the apply-role profile)" ;;
    esac
    printf '::check:: caller-is-apply-role PASS\n'
  fi

  sc_step image-check
  if [ "$SKIP_IMAGE_CHECK" = 1 ]; then
    sc_warn "image check skipped (--skip-image-check): only valid for the first apply, before the repository exists"
  else
    local digest=""
    sc_capture digest "sha256:<digest>" "$SC_AWS_TIMEOUT_S" \
      aws ecr describe-images --repository-name "scholarchain-${SC_ENV}-services" \
      --image-ids "imageTag=${M_IMAGE_TAG}" --query 'imageDetails[0].imageDigest' --output text
    sc_info "image scholarchain-${SC_ENV}-services:${M_IMAGE_TAG} digest=$digest"
  fi

  sc_step init
  # init reads the live lock file: it must still be the snapshot that was hashed above.
  if [ -f "$SNAP/lock.hcl" ]; then
    cmp -s "$SNAP/lock.hcl" "$ENV_DIR/.terraform.lock.hcl" || sc_die "$SC_E_APPROVAL" "$ENV_DIR/.terraform.lock.hcl changed after the snapshot"
  elif [ -e "$ENV_DIR/.terraform.lock.hcl" ]; then
    sc_die "$SC_E_APPROVAL" "$ENV_DIR/.terraform.lock.hcl appeared after the snapshot"
  fi
  sc_backend_args
  sc_run "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" init -input=false -no-color -lockfile=readonly "${SC_BACKEND_ARGS[@]}"

  sc_step apply
  local rc=0 last
  last="$(sc_sha256 "$SNAP/plan.tfplan")"
  [ "$last" = "$APPROVED" ] || sc_die "$SC_E_APPROVAL" "the private plan copy changed before the apply"
  printf '::check:: apply-input-is-approved-copy PASS plan_sha256=%s\n' "$last"
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print terraform -chdir="$ENV_DIR" apply -input=false -no-color -lock-timeout=300s "$SNAP/plan.tfplan"
  else
    sc_run_logged "$SC_TF_TIMEOUT_S" "$PLAN_DIR/apply.log" \
      terraform -chdir="$ENV_DIR" apply -input=false -no-color -lock-timeout=300s "$SNAP/plan.tfplan" || rc=$?
    {
      printf 'environment=%s\ncommit=%s\nplan_sha256=%s\napproved_checksum=%s\n' "$SC_ENV" "$M_COMMIT" "$actual" "$APPROVED"
      printf 'applied_utc=%s\ncaller_arn=%s\nterraform_exit=%s\nstateful_accepted=%s\n' "$(sc_utc_iso)" "$SC_CALLER_ARN" "$rc" "$ACCEPT_STATEFUL"
    } >"$PLAN_DIR/apply-record.env"
    if [ "$rc" -ne 0 ]; then
      case "$rc" in
        124 | 137) sc_die "$SC_E_TIMEOUT" "terraform apply timed out (evidence: $PLAN_DIR/apply.log). The state may be partly applied: re-plan before anything else." ;;
        *) sc_die "$SC_E_FAIL" "terraform apply failed with exit $rc (evidence: $PLAN_DIR/apply.log). The state may be partly applied: re-plan; never re-run this plan." ;;
      esac
    fi
  fi

  sc_step outputs
  local out_json=""
  sc_capture out_json "{}" "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" output -json contract_outputs
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_info "dry-run: would write $PLAN_DIR/contract-outputs.json and $OPS/$SC_ENV/outputs.json"
  else
    # Pretty-printed (two-space indent) so that every reader works; sc_json_get also accepts compact JSON.
    printf '%s\n' "$out_json" | sc_json_pretty >"$PLAN_DIR/contract-outputs.json"
    cp "$PLAN_DIR/contract-outputs.json" "$OPS/$SC_ENV/outputs.json"
    sc_info "wrote $PLAN_DIR/contract-outputs.json and $OPS/$SC_ENV/outputs.json"
  fi
  sc_info "next: package the image if needed (scripts/package.sh), then scripts/deploy.sh verify --env $SC_ENV"
}

# ---------------------------------------------------------------------------------------------
# verify (read-only)
# ---------------------------------------------------------------------------------------------
FAILS=0
CHECK_LINES=""

check_pass() {
  printf '::check:: %s PASS\n' "$1"
  CHECK_LINES+="| $1 | PASS | ${2:-} |"$'\n'
}
check_fail() {
  printf '::check:: %s FAIL %s\n' "$1" "${2:-}"
  CHECK_LINES+="| $1 | FAIL | ${2:-} |"$'\n'
  FAILS=$((FAILS + 1))
}

# aws_text <var> <placeholder> <aws args...>: one read-only aws call, text output.
aws_text() {
  local var="$1" ph="$2"
  shift 2
  sc_capture "$var" "$ph" "$SC_AWS_TIMEOUT_S" aws "$@"
}

verify_service() {
  # verify_service <label> <service> [zero_ok]: zero_ok=1 for a service that scales from zero by design
  # (the embedder, min 0): desired 0 with running 0 is stable and passes without --allow-zero-tasks, and
  # the task definition image is still checked; a nonzero running count at desired 0 fails.
  local label="$1" service="$2" zero_ok="${3:-0}"
  local line td desired running rollout
  aws_text line "arn:aws:ecs:${SC_REGION}:<account-id>:task-definition/dry-run-family:1 1 1 COMPLETED" \
    ecs describe-services --cluster "$CLUSTER" --services "$service" \
    --query 'services[0].[taskDefinition,desiredCount,runningCount,deployments[?status==`PRIMARY`]|[0].rolloutState]' --output text
  read -r td desired running rollout <<<"$line"
  local family_rev="${td##*/}"
  if ! printf '%s' "$family_rev" | grep -Eq '^[A-Za-z0-9_-]+:[0-9]+$'; then
    check_fail "$label-taskdef-revision" "unexpected task definition '$family_rev'"
    return 0
  fi
  sc_info "$label service=$service taskdef=$family_rev desired=$desired running=$running rollout=$rollout"
  TASKDEFS+="$label=$family_rev "

  # The waiter polls describe-services (read-only). A service scaled to zero is stable at once.
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print aws ecs wait services-stable --cluster "$CLUSTER" --services "$service"
    check_pass "$label-ecs-stable" "dry-run"
  else
    local rc=0
    sc_timeout "$SC_WAIT_TIMEOUT_S" aws ecs wait services-stable --cluster "$CLUSTER" --services "$service" || rc=$?
    if [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then
      sc_die "$SC_E_TIMEOUT" "ecs wait services-stable timed out for $service"
    elif [ "$rc" -ne 0 ]; then
      check_fail "$label-ecs-stable" "waiter exit $rc"
    else
      check_pass "$label-ecs-stable"
    fi
  fi

  if [ "${desired:-0}" = "0" ] && [ "$zero_ok" = 1 ]; then
    if [ "${running:-0}" = "0" ]; then
      check_pass "$label-ecs-desired-running" "desired=0 running=0 (scales from zero by design)"
    else
      check_fail "$label-ecs-desired-running" "desired=0 but running=$running"
    fi
    local zimages
    aws_text zimages "${REPO_URL}:${M_IMAGE_TAG}" ecs describe-task-definition --task-definition "$td"       --query 'taskDefinition.containerDefinitions[].image' --output text
    if [ "$zimages" = "${REPO_URL}:${M_IMAGE_TAG}" ]; then
      check_pass "$label-taskdef-image" "image tag is the plan commit"
    else
      check_fail "$label-taskdef-image" "a container image is not ${REPO_NAME}:${M_IMAGE_TAG}"
    fi
    return 0
  fi
  if [ "${desired:-0}" = "0" ]; then
    if [ "$ALLOW_ZERO" = 1 ]; then
      check_pass "$label-ecs-desired-running" "scaled to zero (allowed)"
      return 0
    fi
    check_fail "$label-ecs-desired-running" "desiredCount is 0: nothing is deployed (use --allow-zero-tasks for an infrastructure-only apply)"
    return 0
  fi
  if [ "${running:-0}" = "$desired" ] && { [ "${rollout:-}" = "COMPLETED" ] || [ "${rollout:-}" = "None" ]; }; then
    check_pass "$label-ecs-desired-running" "desired=$desired running=$running rollout=$rollout"
  else
    check_fail "$label-ecs-desired-running" "desired=$desired running=$running rollout=$rollout"
  fi

  # Task definition image == repository:Git SHA.
  local images
  aws_text images "${REPO_URL}:${M_IMAGE_TAG}" ecs describe-task-definition --task-definition "$td" \
    --query 'taskDefinition.containerDefinitions[].image' --output text
  local img bad=0 img_list=()
  read -r -a img_list <<<"$images"
  [ ${#img_list[@]} -gt 0 ] || bad=1
  for img in ${img_list[@]+"${img_list[@]}"}; do
    [ "$img" = "${REPO_URL}:${M_IMAGE_TAG}" ] || bad=1
  done
  if [ "$bad" = 0 ]; then
    check_pass "$label-taskdef-image" "image tag is the plan commit"
  else
    check_fail "$label-taskdef-image" "a container image is not ${REPO_NAME}:${M_IMAGE_TAG}"
  fi

  # Running containers run the ECR digest of that tag.
  local arns
  aws_text arns "arn:aws:ecs:${SC_REGION}:<account-id>:task/${CLUSTER}/<task-id>" ecs list-tasks --cluster "$CLUSTER" \
    --service-name "$service" --desired-status RUNNING --query 'taskArns' --output text
  if [ -z "$arns" ] || [ "$arns" = "None" ]; then
    check_fail "$label-running-task-digest" "no RUNNING task"
    return 0
  fi
  local arn_list=()
  read -r -a arn_list <<<"$arns"
  local digests
  aws_text digests "$IMAGE_DIGEST" ecs describe-tasks --cluster "$CLUSTER" --tasks "${arn_list[@]}" \
    --query 'tasks[].containers[].imageDigest' --output text
  local d dbad=0 digest_list=()
  read -r -a digest_list <<<"$digests"
  [ ${#digest_list[@]} -gt 0 ] || dbad=1
  for d in ${digest_list[@]+"${digest_list[@]}"}; do
    [ "$d" = "$IMAGE_DIGEST" ] || dbad=1
  done
  if [ "$dbad" = 0 ]; then
    check_pass "$label-running-task-digest" "${#arn_list[@]} task(s) run $IMAGE_DIGEST"
  else
    check_fail "$label-running-task-digest" "a running container does not run the ECR digest of the tag"
  fi
}

do_verify() {
  sc_step preflight
  sc_require_tools aws timeout
  sc_require_tools git

  sc_step inputs
  resolve_plan_dir
  load_manifest "$PLAN_DIR/plan-manifest.env"
  local outputs="$OUTPUTS_FILE_ARG"
  [ -n "$outputs" ] || outputs="$OPS/$SC_ENV/outputs.json"
  CLUSTER="<ecs-cluster>" API_SVC="<api-service>" WORKER_SVC="<worker-service>" EMB_SVC="<embedder-service>" REPO_URL="<account-id>.dkr.ecr.${SC_REGION}.amazonaws.com/scholarchain-${SC_ENV}-services"
  if [ -f "$outputs" ]; then
    CLUSTER="$(sc_json_get "$outputs" ecs_cluster_name)"
    API_SVC="$(sc_json_get "$outputs" api_service_name)"
    WORKER_SVC="$(sc_json_get "$outputs" worker_service_name)"
    EMB_SVC="$(sc_json_get "$outputs" embedder_service_name)"
    REPO_URL="$(sc_json_get "$outputs" ecr_repository_url)"
    [ -n "$CLUSTER" ] && [ -n "$API_SVC" ] && [ -n "$WORKER_SVC" ] && [ -n "$EMB_SVC" ] && [ -n "$REPO_URL" ] ||
      sc_die "$SC_E_REFUSED" "the outputs file $outputs lacks ecs_cluster_name, api_service_name, worker_service_name, embedder_service_name or ecr_repository_url (apply the Terraform version that outputs them)"
    sc_safe_token "ecs_cluster_name" "$CLUSTER"
    sc_safe_token "api_service_name" "$API_SVC"
    sc_safe_token "worker_service_name" "$WORKER_SVC"
    sc_safe_token "embedder_service_name" "$EMB_SVC"
    sc_safe_token "ecr_repository_url" "$REPO_URL"
  elif [ "$SC_DRY_RUN" = 1 ]; then
    sc_warn "dry-run: outputs file $outputs not found; using placeholders"
  else
    sc_die "$SC_E_REFUSED" "outputs file $outputs not found (written by deploy.sh apply; or pass --outputs-file)"
  fi
  REPO_NAME="${REPO_URL#*/}"
  sc_info "cluster=$CLUSTER api=$API_SVC worker=$WORKER_SVC embedder=$EMB_SVC repository=$REPO_NAME image_tag=$M_IMAGE_TAG"

  sc_step identity
  sc_aws_identity
  case "$SC_CALLER_ARN" in
    *"tf-apply/"* | *"tf-cleanup/"*) sc_warn "verify should run with a read-only identity, not an apply or cleanup role" ;;
  esac

  TASKDEFS=""
  sc_step ecr-image
  if [ "$SC_DRY_RUN" = 1 ]; then
    aws_text IMAGE_DIGEST "sha256:<digest>" ecr describe-images --repository-name "$REPO_NAME" \
      --image-ids "imageTag=${M_IMAGE_TAG}" --query 'imageDetails[0].imageDigest' --output text
  else
    local ecr_rc=0
    IMAGE_DIGEST="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws ecr describe-images --repository-name "$REPO_NAME" \
      --image-ids "imageTag=${M_IMAGE_TAG}" --query 'imageDetails[0].imageDigest' --output text)" || ecr_rc=$?
    if [ "$ecr_rc" -eq 124 ] || [ "$ecr_rc" -eq 137 ]; then
      sc_die "$SC_E_TIMEOUT" "ecr describe-images timed out"
    fi
    [ "$ecr_rc" -eq 0 ] || IMAGE_DIGEST="none"
  fi
  if printf '%s' "$IMAGE_DIGEST" | grep -Eq '^sha256:([0-9a-f]{64}|<digest>)$'; then
    check_pass "ecr-image-digest" "$IMAGE_DIGEST"
  else
    check_fail "ecr-image-digest" "no image tagged ${M_IMAGE_TAG} in ${REPO_NAME}"
    IMAGE_DIGEST="sha256:none"
  fi
  # A rollback plan (scripts/rollback.sh) records the digest the last known-good release had.
  # Image tags are immutable, so the digest must be the same one.
  if [ "$M_PURPOSE" = "rollback" ]; then
    if [ "$SC_DRY_RUN" = 1 ] || [ "$IMAGE_DIGEST" = "$M_RB_DIGEST" ]; then
      check_pass "rollback-digest-matches" "${M_RB_DIGEST:-<digest>}"
    else
      check_fail "rollback-digest-matches" "ECR digest $IMAGE_DIGEST is not the recorded known-good digest ${M_RB_DIGEST:-none}"
    fi
  fi

  sc_step ecs-api
  verify_service api "$API_SVC"
  sc_step ecs-worker
  verify_service worker "$WORKER_SVC"
  sc_step ecs-embedder
  verify_service embedder "$EMB_SVC" 1

  sc_step alarms
  local alarms=""
  aws_text alarms "" cloudwatch describe-alarms --alarm-name-prefix "scholarchain-${SC_ENV}-" \
    --state-value ALARM --query 'MetricAlarms[].AlarmName' --output text
  if [ -z "$alarms" ] || [ "$alarms" = "None" ]; then
    check_pass "cloudwatch-alarms" "none in ALARM"
    ALARM_NAMES=""
  else
    ALARM_NAMES="$alarms"
    if [ "$ALLOW_ALARMS" = 1 ]; then
      check_pass "cloudwatch-alarms" "in ALARM (allowed): $alarms"
    else
      check_fail "cloudwatch-alarms" "in ALARM: $alarms"
    fi
  fi

  sc_step records
  local stamp sha12 release_file report_file status
  stamp="$(sc_utc_stamp)"
  sha12="${M_COMMIT:0:12}"
  release_file="$REPORTS_DIR/releases/${SC_ENV}-${sha12}-${stamp}.json"
  report_file="$REPORTS_DIR/deployments/${SC_ENV}-${sha12}-${stamp}.md"
  status="PASS"
  [ "$FAILS" -eq 0 ] || status="FAIL"
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_info "dry-run: would write $release_file (only when every check passes) and $report_file"
  else
    mkdir -p "$REPORTS_DIR/releases" "$REPORTS_DIR/deployments"
    local api_td worker_td emb_td
    api_td="$(printf '%s\n' "$TASKDEFS" | tr ' ' '\n' | sed -n 's/^api=//p')"
    worker_td="$(printf '%s\n' "$TASKDEFS" | tr ' ' '\n' | sed -n 's/^worker=//p')"
    emb_td="$(printf '%s\n' "$TASKDEFS" | tr ' ' '\n' | sed -n 's/^embedder=//p')"
    {
      printf '# Deployment report: %s %s\n\n' "$SC_ENV" "$sha12"
      printf -- '- status: %s\n- verified_utc: %s\n- environment: %s\n- region: %s\n' "$status" "$(sc_utc_iso)" "$SC_ENV" "$SC_REGION"
      printf -- '- commit: %s\n- image: %s:%s\n- image_digest: %s\n' "$M_COMMIT" "$REPO_NAME" "$M_IMAGE_TAG" "$IMAGE_DIGEST"
      printf -- '- task_definitions: api=%s worker=%s embedder=%s\n' "${api_td:-none}" "${worker_td:-none}" "${emb_td:-none}"
      printf -- '- plan_sha256: %s\n- plan_dir: %s\n' "$M_PLAN_SHA" "$PLAN_DIR"
      printf -- '- purpose: %s\n' "${M_PURPOSE:-deploy}"
      if [ "$M_PURPOSE" = "rollback" ]; then printf -- '- rolled_back_from_tag: %s\n' "$M_RB_FROM"; fi
      printf -- '- alarms_in_alarm: %s\n\n' "${ALARM_NAMES:-none}"
      printf '| check | result | detail |\n|---|---|---|\n%s' "$CHECK_LINES"
    } >"$report_file"
    sc_info "wrote $report_file"
    if [ "$FAILS" -eq 0 ]; then
      {
        printf '{\n'
        printf '  "schema": "scholarchain-release/v1",\n'
        printf '  "environment": "%s",\n' "$SC_ENV"
        printf '  "region": "%s",\n' "$SC_REGION"
        printf '  "commit": "%s",\n' "$M_COMMIT"
        printf '  "image_tag": "%s",\n' "$M_IMAGE_TAG"
        printf '  "image_repository": "%s",\n' "$REPO_NAME"
        printf '  "image_digest": "%s",\n' "$IMAGE_DIGEST"
        printf '  "task_definitions": { "api": "%s", "worker": "%s", "embedder": "%s" },\n' "${api_td:-}" "${worker_td:-}" "${emb_td:-}"
        if [ "$M_PURPOSE" = "rollback" ]; then
          printf '  "rolled_back_from_tag": "%s",\n' "$M_RB_FROM"
        fi
        printf '  "plan_sha256": "%s",\n' "$M_PLAN_SHA"
        printf '  "verified_utc": "%s"\n' "$(sc_utc_iso)"
        printf '}\n'
      } >"$release_file"
      sc_info "wrote $release_file"
    fi
  fi

  if [ "$FAILS" -gt 0 ]; then
    sc_die "$SC_E_VERIFY" "$FAILS verification check(s) failed (see the ::check:: lines and the deployment report)"
  fi
  sc_info "all verification checks passed"
}

case "$SUBCOMMAND" in
  apply) do_apply ;;
  verify) do_verify ;;
esac
