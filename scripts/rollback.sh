#!/usr/bin/env bash
# rollback.sh -- roll back by RE-PLANNING with the last known-good image tag, through the SAME
# checksum gate as a deploy (phase-12 decision D-02 item 2).
# Owner: infra-engineer (scripts/**).
#
# WHAT THIS SCRIPT NEVER DOES
#   It never runs `ecs update-service`, `terraform apply` or any other write. It makes no ad hoc
#   AWS write of any kind. Its only effects are (1) the read-only checks below and (2) one run of
#   scripts/plan.sh, which writes a plan directory under $SCHOLARCHAIN_OPS_DIR and takes the
#   Terraform state lock for the duration of the plan.
#
# THE ROLLBACK, STEP BY STEP (who runs each step)
#   1. rollback.sh list    read-only, local only (no AWS call): shows the release records and the
#                          rollback target.        Operator: deploy-engineer during an active
#                          deployment, incident-responder otherwise.
#   2. rollback.sh plan    reads the newest successful release records under reports/releases/
#                          (written by `deploy.sh verify`), picks the target, checks that the
#                          target image still exists in ECR with the SAME digest, then runs
#                          scripts/plan.sh with --image-tag <target tag> and records purpose=rollback
#                          in the plan manifest. Operator: as step 1 (needs the planning identity of
#                          plan.sh: read plus plan permissions, separate from the apply identity).
#                          Nothing is applied.
#   3. The human reads plan.txt and plan-summary.txt, and records the plan checksum and the manifest
#      checksum. Approval is needed EACH time: there is no standing rollback approval.
#   4. deploy.sh apply     the plan is applied by `scripts/deploy.sh apply` exactly as for a deploy:
#                          intended for the human only, with the human-held apply credentials, with
#                          --approved-checksum and --approved-manifest-sha256. (This script has no
#                          apply step. The terminal check in deploy.sh is a speed bump, not proof
#                          of a human; see its header.)
#   5. deploy.sh verify    `bash scripts/deploy.sh verify --env dev --plan-dir <rollback plan dir>`
#                          checks the rolled-back revision: ECS stable, the task definition image is
#                          the target tag, running tasks run the target digest, and
#                          rollback-digest-matches (the digest equals the known-good record).
#                          Operator: deploy-engineer (during an active deployment) or
#                          incident-responder (otherwise). Then scripts/smoke-test.sh.
#
# USAGE
#   bash scripts/rollback.sh list --env dev [--reports-dir DIR] [--to-release FILE] [--from-tag TAG]
#   bash scripts/rollback.sh plan --env dev [--reports-dir DIR] [--to-release FILE] [--from-tag TAG]
#                                 [--var-file FILE]... [--dry-run]
#   bash scripts/rollback.sh --help
#
# OPTIONS
#   --env ENV          dev (default) or staging. Staging is code only (README residual R2): a real
#                      staging run is refused (exit 3); --dry-run prints the commands.
#   --reports-dir DIR  where reports/releases/ lives (default: reports).
#   --from-tag TAG     the image tag being rolled back FROM (40 hex). Default: the image tag of the
#                      newest valid release record.
#   --to-release FILE  roll back to this release record (must be under <reports-dir>/releases/).
#                      Default: the newest record whose image tag differs from the from-tag and was
#                      not itself rolled back from by a later rollback (rolled_back_from_tag).
#   --var-file FILE    passed to plan.sh (untracked values; must be git-ignored). Repeatable.
#   --dry-run          print every command that would run, run none, write nothing. The release
#                      records are still read and the clean-tree check still runs.
#
# WHAT `plan` CHECKS (each failure exits 3, before plan.sh runs)
#   - the working tree is clean (the plan records commit=HEAD; HEAD is NOT checked out at the
#     target release: the rollback re-plans the CURRENT Terraform code with the old IMAGE. The
#     number of infra/terraform files that differ between the target commit and HEAD is printed:
#     those changes would be applied too, and the human must read them in plan.txt.)
#   - a valid release record exists (schema scholarchain-release/v1, environment, 40-hex commit and
#     image tag, sha256 digest) and a target different from the from-tag exists.
#   - the target image exists in ECR and its digest equals the recorded digest (tags are immutable;
#     a different digest means the record or the image is not what was verified).
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       list: scholarchain-<env>-ops-read (the ECR read is in its verify
#                                     part); plan: the scholarchain-<env>-tf-plan role (see plan.sh)
#                                     that can also read ECR.
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID   optional account guard (checked by plan.sh).
#   SCHOLARCHAIN_OPS_DIR              plans and manifests (default .ops).
#   SCHOLARCHAIN_AWS_TIMEOUT_S, SCHOLARCHAIN_TF_TIMEOUT_S
#
# EXIT CODES
#   0 success                          2 usage error
#   3 precondition refused (staging, dirty tree, no release record, no target, image missing or
#     digest changed, tool missing)
#   6 a cloud call timed out           1 unexpected failure (plan.sh failed: its exit code is shown)
#   The plan step prints plan.sh's own markers and its own `::result::` line before this one.
#
# HUMAN APPROVAL POINTS
#   The plan checksum and manifest checksum, read from plan.txt and plan-summary.txt, approved each
#   time, then the human's `deploy.sh apply`. This script does not decide that a rollback is needed:
#   incident-responder / deploy-engineer do, and the human approves.

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init rollback.sh "${BASH_SOURCE[0]}"

SUBCOMMAND=""
SC_ENV="dev"
REPORTS_DIR="reports"
TO_RELEASE=""
FROM_TAG=""
VAR_FILES=()

if [ $# -eq 0 ]; then
  sc_usage_error "a subcommand is required: list or plan"
fi
case "$1" in
  --help | -h)
    sc_help "$SC_SELF"
    trap - EXIT ERR
    exit 0
    ;;
  list | plan)
    SUBCOMMAND="$1"
    shift
    ;;
  *) sc_usage_error "unknown subcommand '$1' (list or plan; there is no apply here: use scripts/deploy.sh apply)" ;;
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
    --reports-dir)
      [ $# -ge 2 ] || sc_usage_error "--reports-dir needs a path"
      REPORTS_DIR="$2"
      shift 2
      ;;
    --to-release)
      [ $# -ge 2 ] || sc_usage_error "--to-release needs a file"
      TO_RELEASE="$2"
      shift 2
      ;;
    --from-tag)
      [ $# -ge 2 ] || sc_usage_error "--from-tag needs a value"
      FROM_TAG="$2"
      shift 2
      ;;
    --var-file)
      [ $# -ge 2 ] || sc_usage_error "--var-file needs a path"
      VAR_FILES+=("$2")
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
sc_refuse_staging "rollback $SUBCOMMAND"
[ -z "$FROM_TAG" ] || sc_require_hex "$FROM_TAG" "--from-tag" 40 40
case "$REPORTS_DIR" in *..*) sc_die "$SC_E_REFUSED" "--reports-dir may not contain '..'" ;; esac
sc_info "subcommand=$SUBCOMMAND environment=$SC_ENV dry_run=$SC_DRY_RUN reports_dir=$REPORTS_DIR"

# ---------------------------------------------------------------------------------------------
# Release records (newest first).
# ---------------------------------------------------------------------------------------------
REL_STAMPS=()
REL_FILES=()
REL_COMMITS=()
REL_TAGS=()
REL_DIGESTS=()
BAD_TAGS=" "

load_releases() {
  sc_step release-records
  local lines stamp f schema renv commit tag digest from
  lines="$(
    for f in "$REPORTS_DIR/releases/${SC_ENV}-"*.json; do
      [ -f "$f" ] || continue
      base="$(basename "$f" .json)"
      printf '%s %s\n' "${base##*-}" "$f"
    done | sort -r
  )"
  if [ -n "$lines" ]; then
    while read -r stamp f; do
      schema="$(sc_json_get "$f" schema)"
      renv="$(sc_json_get "$f" environment)"
      commit="$(sc_json_get "$f" commit)"
      tag="$(sc_json_get "$f" image_tag)"
      digest="$(sc_json_get "$f" image_digest)"
      from="$(sc_json_get "$f" rolled_back_from_tag)"
      if [ "$schema" != "scholarchain-release/v1" ] || [ "$renv" != "$SC_ENV" ] ||
        ! printf '%s' "$commit" | grep -Eq '^[0-9a-f]{40}$' ||
        ! printf '%s' "$tag" | grep -Eq '^[0-9a-f]{40}$' ||
        ! printf '%s' "$digest" | grep -Eq '^sha256:[0-9a-f]{64}$'; then
        sc_warn "skipping a malformed or foreign release record: $f"
        continue
      fi
      REL_STAMPS+=("$stamp")
      REL_FILES+=("$f")
      REL_COMMITS+=("$commit")
      REL_TAGS+=("$tag")
      REL_DIGESTS+=("$digest")
      if [ -n "$from" ]; then
        BAD_TAGS+="$from "
      fi
    done <<<"$lines"
  fi
  sc_info "valid release records for $SC_ENV: ${#REL_FILES[@]}"
}

CURRENT_TAG=""
TARGET_IDX=""

select_target() {
  sc_step select-target
  if [ ${#REL_FILES[@]} -eq 0 ]; then
    sc_die "$SC_E_REFUSED" "no successful release record for $SC_ENV under $REPORTS_DIR/releases/ (deploy.sh verify writes one only when every check passes): no known-good revision to roll back to"
  fi
  CURRENT_TAG="${FROM_TAG:-${REL_TAGS[0]}}"
  local i
  for i in "${!REL_FILES[@]}"; do
    sc_info "record ${REL_STAMPS[$i]} image_tag=${REL_TAGS[$i]:0:12} digest=${REL_DIGESTS[$i]:0:19}... file=${REL_FILES[$i]}"
  done
  if [ -n "$TO_RELEASE" ]; then
    case "$TO_RELEASE" in
      "$REPORTS_DIR/releases/"*.json) ;;
      *) sc_die "$SC_E_REFUSED" "--to-release must be a record under $REPORTS_DIR/releases/" ;;
    esac
    for i in "${!REL_FILES[@]}"; do
      if [ "${REL_FILES[$i]}" = "$TO_RELEASE" ]; then
        TARGET_IDX="$i"
      fi
    done
    [ -n "$TARGET_IDX" ] || sc_die "$SC_E_REFUSED" "--to-release $TO_RELEASE is not a valid release record of $SC_ENV"
    case "$BAD_TAGS" in
      *" ${REL_TAGS[$TARGET_IDX]} "*) sc_warn "the chosen target was itself rolled back from earlier: make sure that is intended" ;;
    esac
  else
    local t
    for i in "${!REL_FILES[@]}"; do
      t="${REL_TAGS[$i]}"
      [ "$t" != "$CURRENT_TAG" ] || continue
      case "$BAD_TAGS" in *" $t "*) continue ;; esac
      TARGET_IDX="$i"
      break
    done
  fi
  [ -n "$TARGET_IDX" ] || sc_die "$SC_E_REFUSED" "no earlier known-good release with an image tag other than ${CURRENT_TAG:0:12} (and not already rolled back from)"
  [ "${REL_TAGS[$TARGET_IDX]}" != "$CURRENT_TAG" ] || sc_die "$SC_E_REFUSED" "the target image tag equals the tag being rolled back from"
  T_FILE="${REL_FILES[$TARGET_IDX]}"
  T_COMMIT="${REL_COMMITS[$TARGET_IDX]}"
  T_TAG="${REL_TAGS[$TARGET_IDX]}"
  T_DIGEST="${REL_DIGESTS[$TARGET_IDX]}"
  sc_info "rolling back FROM image_tag=$CURRENT_TAG"
  sc_info "rolling back TO   image_tag=$T_TAG digest=$T_DIGEST (release commit $T_COMMIT, record $T_FILE)"
}

load_releases
select_target

if [ "$SUBCOMMAND" = list ]; then
  sc_info "list is read-only and local: nothing was planned. Run 'plan' to create the rollback plan."
  exit 0
fi

# ---------------------------------------------------------------------------------------------
# plan
# ---------------------------------------------------------------------------------------------
sc_step preflight
sc_require_tools git terraform aws timeout
sc_require_clean_tree
HEAD_SHA="$(sc_git_sha)"
sc_info "HEAD=$HEAD_SHA (the plan is made from the current Terraform code with the old image)"
if ! git -C "$SC_ROOT" cat-file -e "${T_COMMIT}^{commit}" 2>/dev/null; then
  sc_warn "the target release commit $T_COMMIT is not in this clone; the Terraform difference cannot be shown"
else
  INFRA_DIFF="$(git -C "$SC_ROOT" diff --name-only "$T_COMMIT" HEAD -- infra/terraform | wc -l | tr -d '[:space:]')"
  sc_info "infra/terraform files that differ between the target release commit and HEAD: $INFRA_DIFF"
  if [ "${INFRA_DIFF:-0}" -gt 0 ]; then
    sc_warn "the rollback plan will also apply those Terraform changes: read plan.txt before approving"
  fi
fi

sc_step image-check
if [ "$SC_DRY_RUN" = 1 ]; then
  sc_dry_print aws ecr describe-images --repository-name "scholarchain-${SC_ENV}-services" \
    --image-ids "imageTag=${T_TAG}" --query 'imageDetails[0].imageDigest' --output text
else
  ecr_digest=""
  ecr_rc=0
  ecr_digest="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws ecr describe-images --repository-name "scholarchain-${SC_ENV}-services" \
    --image-ids "imageTag=${T_TAG}" --query 'imageDetails[0].imageDigest' --output text)" || ecr_rc=$?
  if [ "$ecr_rc" -eq 124 ] || [ "$ecr_rc" -eq 137 ]; then
    sc_die "$SC_E_TIMEOUT" "ecr describe-images timed out"
  fi
  [ "$ecr_rc" -eq 0 ] || sc_die "$SC_E_REFUSED" "the target image ${T_TAG} no longer exists in scholarchain-${SC_ENV}-services"
  [ "$ecr_digest" = "$T_DIGEST" ] || sc_die "$SC_E_REFUSED" "ECR digest $ecr_digest differs from the recorded known-good digest $T_DIGEST: refusing"
  printf '::check:: target-image-digest-matches-record PASS\n'
fi

sc_step plan
PLAN_ARGS=(--env "$SC_ENV" --image-tag "$T_TAG"
  --manifest-note "purpose=rollback"
  --manifest-note "rollback_source=$(basename "$T_FILE")"
  --manifest-note "rollback_from_tag=$CURRENT_TAG"
  --manifest-note "rollback_expected_digest=$T_DIGEST")
if [ "$SC_DRY_RUN" = 1 ]; then
  PLAN_ARGS+=(--dry-run)
fi
if [ ${#VAR_FILES[@]} -gt 0 ]; then
  for vf in "${VAR_FILES[@]}"; do
    PLAN_ARGS+=(--var-file "$(sc_abs_path "$vf")")
  done
fi
printf '::exec:: bash scripts/plan.sh %s\n' "$(sc_quote "${PLAN_ARGS[@]}")"
# The plan directory is taken from plan.sh's own output, not from the LATEST pointer, which a
# concurrent plan could swap between the two reads (review 02, m7).
PLAN_OUT="$(mktemp)"
sc_on_cleanup "rm -f '$PLAN_OUT'"
bash "$SC_ROOT/scripts/plan.sh" "${PLAN_ARGS[@]}" | tee "$PLAN_OUT"

sc_step next-steps
if [ "$SC_DRY_RUN" = 1 ]; then
  sc_info "dry-run: no plan was made"
else
  OPS="$(sc_ops_dir)"
  RB_DIR="$(sed -n 's/^::info:: plan_dir=//p' "$PLAN_OUT" | tail -n 1)"
  case "$RB_DIR" in
    "$OPS/$SC_ENV/"*) ;;
    *) sc_die "$SC_E_FAIL" "plan.sh did not report a plan directory under $OPS/$SC_ENV/" ;;
  esac
  printf '%s' "${RB_DIR#"$OPS/$SC_ENV/"}" | grep -Eq '^[A-Za-z0-9._-]+$' || sc_die "$SC_E_FAIL" "plan.sh reported an unexpected plan directory name"
  sc_require_plain_dir "$(sc_ops_base)" "$RB_DIR" "rollback plan directory"
  RB_SHA="$(sc_sha256 "$RB_DIR/plan.tfplan")"
  RB_MSHA="$(sc_sha256 "$RB_DIR/plan-manifest.env")"
  sc_info "rollback plan directory: $RB_DIR (plan_sha256=$RB_SHA manifest_sha256=$RB_MSHA)"
  sc_info "human, holding the apply-role credentials, after reading $RB_DIR/plan.txt:"
  sc_info "  bash scripts/deploy.sh apply --env $SC_ENV --plan-dir $RB_DIR --approved-checksum $RB_SHA --approved-manifest-sha256 $RB_MSHA"
  sc_info "then deploy-engineer or incident-responder: bash scripts/deploy.sh verify --env $SC_ENV --plan-dir $RB_DIR"
fi
