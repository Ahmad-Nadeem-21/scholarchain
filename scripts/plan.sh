#!/usr/bin/env bash
# plan.sh -- non-destructive Terraform plan for one environment, with an approval checksum.
# Owner: infra-engineer (scripts/**). Runs `terraform plan` ONLY. It never applies, never
# destroys, and never hides the plan output (the full plan is printed live and saved).
#
# USAGE
#   bash scripts/plan.sh [--env dev|staging] [--dry-run] [--var-file FILE]... [--set-var NAME=VALUE]...
#                        [--allow-dirty]
#   bash scripts/plan.sh --help
#
# OPTIONS
#   --env ENV        dev (default) or staging.
#                    staging: ONLY with --dry-run. A real staging plan is refused (exit 3):
#                    README residual R2 says staging is code only and is never applied in this
#                    account, its bootstrap identities and boundary do not exist here, and a
#                    plan against them would be meaningless. --dry-run prints the commands.
#   --dry-run        print every command that would run (terraform, aws), run none of them and
#                    write no file. Local read-only git checks still run.
#   --var-file FILE  extra Terraform variable file (untracked values such as alarm_emails and
#                    deploy_trusted_principal_arns). Repeatable. A file inside the repository
#                    must be git-ignored. It is never printed; its sha256 is recorded.
#   --set-var NAME=VALUE
#                    repeatable. Passes -var NAME=VALUE to terraform plan for ONE allowlisted variable:
#                    container_insights=true|false (Phase 15 D-03: the S2 session plan turns ECS Container
#                    Insights on; the default stays false) and services_evaluation_enabled=true|false (the
#                    api retrieval-evaluation route, true only for the S2 experiment-E plan; the default
#                    stays false), keep_final_snapshot=true|false (Phase 15 D-08 item 1: the S1 session plan sets
#                    true so that its SESSION teardown keeps a final Neptune snapshot; the provider reads it from
#                    state at destroy time, so it must be set in the plan that CREATES the cluster) and
#                    neptune_snapshot_identifier=<snapshot name> (the S2 session plan restores the graph from the
#                    snapshot S1 kept: a scholarchain-<env>- name, never an ARN).
#                    Any other name or value is refused (exit 2).
#                    The value is recorded in plan-manifest.env as tfvar_<name>=<value>, so the plan the
#                    human approves shows it. Applying and destroying flags are never accepted here.
#   --skip-definition-check
#                    do not validate the state machine definitions of the plan with the service (infra-a12). Default:
#                    every aws_sfn_state_machine definition in the plan is sent to
#                    `aws stepfunctions validate-state-machine-definition --type STANDARD` (read-only; needs
#                    states:ValidateStateMachineDefinition, bootstrap plan-extra part) and the plan is REFUSED (exit 3)
#                    on any diagnostic. Needs python3, python or jq to read the definitions from `terraform show -json`.
#                    The manifest records definitions_validated=N, or definition_check=skipped.
#   --allow-dirty    plan from a dirty tree (authoring only). The manifest records dirty=true
#                    and scripts/deploy.sh apply refuses such a plan.
#   --image-tag TAG  plan with this image tag (40 lowercase hex, a Git SHA) instead of HEAD. Used by
#                    scripts/rollback.sh to re-plan with the last known-good image. The plan is
#                    still made from the HEAD commit of a CLEAN tree and records BOTH (commit=HEAD,
#                    image_tag=TAG). In a real run the image must exist in ECR (read-only check,
#                    exit 3 otherwise).
#   --manifest-note KEY=VALUE
#                    repeatable. Records an extra line in plan-manifest.env. Only these keys are
#                    accepted: purpose, rollback_source, rollback_from_tag, rollback_expected_digest.
#                    The value is limited to [A-Za-z0-9._:@+-]. Nothing else reaches the manifest.
#   --help           print this text.
#
# WHAT IT DOES (step markers, in order)
#   args, preflight, git, identity, boundary, init, validate, plan, show, checksum, summary
#   - identity: sts get-caller-identity (read-only). Prints the target account and Region.
#   - boundary: the stack permissions boundary ARN is
#       arn:aws:iam::<account>:policy/scholarchain-<env>-stack-boundary
#     (the bootstrap output permissions_boundary_arn), checked with iam get-policy (read-only)
#     and passed as -var permissions_boundary_arn=... The image tag is the full Git SHA of HEAD
#     (-var image_tag=...). With SCHOLARCHAIN_ALLOWED_ACCOUNT_ID set it is also passed as
#     -var allowed_account_id=... so that the provider refuses another account.
#   - plan: terraform plan -detailed-exitcode -out=<plan file>, printed live.
#   - summary: add, change, destroy counts; IAM changes; stateful-resource actions; other
#     security-sensitive changes (escalation rule 3); high-cost resources; the approval command.
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       credentials for the plan: the PLANNING role
#                                     scholarchain-<env>-tf-plan (infra/terraform/bootstrap; phase-12
#                                     D-03 item 5), separate from the apply identity. The human
#                                     configures the profile (role_arn = the bootstrap output
#                                     plan_role_arn, source_profile = the Identity Center profile).
#                                     The role holds the refresh read, a read of this environment's
#                                     state, put/delete of the state lock object only, and nothing
#                                     that creates, changes or deletes a resource. A plan made with
#                                     the apply or cleanup role is warned about.
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID   optional 12-digit account guard (checked and passed to Terraform).
#   SCHOLARCHAIN_BACKEND_CONFIG       optional path of the untracked backend config file (bucket,
#                                     kms_key_id) given to terraform init as -backend-config; the
#                                     alternative is TF_CLI_ARGS_init (infra/terraform/README.md).
#   SCHOLARCHAIN_BOUNDARY_ARN         optional override of the derived boundary ARN.
#   SCHOLARCHAIN_OPS_DIR              plans and manifests (default .ops, git-ignored).
#   SCHOLARCHAIN_TF_TIMEOUT_S         terraform timeout, default 1800.
#   SCHOLARCHAIN_AWS_TIMEOUT_S        aws CLI timeout, default 120.
#
# OUTPUTS (under $SCHOLARCHAIN_OPS_DIR/<env>/<sha12>-<UTC>/)
#   plan.tfplan  plan.sha256  plan.log  plan.txt  plan-actions.tsv  plan-summary.txt
#   plan-manifest.env            and the pointer file $SCHOLARCHAIN_OPS_DIR/<env>/LATEST.
#   The plan file can embed sensitive values: it is git-ignored and is never committed.
#
# EXIT CODES
#   0 plan produced (with or without changes)   2 usage error
#   3 precondition refused (staging, tool, identity, boundary missing)
#   1 unexpected failure or terraform error      6 a cloud call timed out
#
# HUMAN APPROVAL POINT
#   The human reads plan.txt and plan-summary.txt and records the plan sha256 as the approved
#   checksum, and the sha256 of plan-manifest.env as the approved manifest checksum (both are
#   printed at the end). Only then does the human run `scripts/deploy.sh apply` (see its header).
#   The manifest is approved by hash because it decides the dirty-tree, stateful-action and commit
#   gates of the apply.

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init plan.sh "${BASH_SOURCE[0]}"

SC_ENV="dev"
ALLOW_DIRTY=0
SKIP_DEFINITION_CHECK=0
VAR_FILES=()
EXPLICIT_TAG=""
NOTES=()
SET_VARS=()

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
    --dry-run)
      SC_DRY_RUN=1
      shift
      ;;
    --var-file)
      [ $# -ge 2 ] || sc_usage_error "--var-file needs a path"
      VAR_FILES+=("$2")
      shift 2
      ;;
    --allow-dirty)
      ALLOW_DIRTY=1
      shift
      ;;
    --skip-definition-check)
      SKIP_DEFINITION_CHECK=1
      shift
      ;;
    --image-tag)
      [ $# -ge 2 ] || sc_usage_error "--image-tag needs a value"
      EXPLICIT_TAG="$2"
      shift 2
      ;;
    --set-var)
      [ $# -ge 2 ] || sc_usage_error "--set-var needs NAME=VALUE"
      SET_VARS+=("$2")
      shift 2
      ;;
    --manifest-note)
      [ $# -ge 2 ] || sc_usage_error "--manifest-note needs KEY=VALUE"
      NOTES+=("$2")
      shift 2
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
if [ -n "$EXPLICIT_TAG" ]; then
  sc_require_hex "$EXPLICIT_TAG" "--image-tag" 40 40
fi
NOTE_LINES=""
if [ ${#NOTES[@]} -gt 0 ]; then
  for note in "${NOTES[@]}"; do
    nkey="${note%%=*}"
    nval="${note#*=}"
    case "$nkey" in
      purpose | rollback_source | rollback_from_tag | rollback_expected_digest) ;;
      *) sc_usage_error "--manifest-note key '$nkey' is not allowed" ;;
    esac
    if [ "$nval" = "$note" ] || ! printf '%s' "$nval" | grep -Eq '^[A-Za-z0-9._:@+-]+$'; then
      sc_usage_error "--manifest-note $nkey needs a value of [A-Za-z0-9._:@+-]"
    fi
    NOTE_LINES+="${nkey}=${nval}"$'\n'
  done
fi
TF_SET_VARS=()
if [ ${#SET_VARS[@]} -gt 0 ]; then
  for sv in "${SET_VARS[@]}"; do
    case "$sv" in
      container_insights=true | container_insights=false | services_evaluation_enabled=true | services_evaluation_enabled=false | keep_final_snapshot=true | keep_final_snapshot=false)
        TF_SET_VARS+=(-var "$sv")
        NOTE_LINES+="tfvar_${sv}"$'\n'
        ;;
      neptune_snapshot_identifier=*)
        # Phase 15 D-08 item 1: the S2 session restores the graph from S1's final snapshot. A NAME, never an ARN, so the
        # value stays inside the environment's own prefix (the bootstrap apply role is scoped to the same prefix).
        printf '%s' "${sv#neptune_snapshot_identifier=}" | grep -Eq "^scholarchain-${SC_ENV}-[a-z0-9-]{1,200}$" ||
          sc_usage_error "--set-var neptune_snapshot_identifier needs the NAME of a scholarchain-${SC_ENV}- Neptune cluster snapshot (lower case letters, digits and hyphens)"
        TF_SET_VARS+=(-var "$sv")
        NOTE_LINES+="tfvar_${sv}"$'\n'
        ;;
      *) sc_usage_error "--set-var '${sv:0:60}' is not allowed (only container_insights, services_evaluation_enabled or keep_final_snapshot, each true or false, and neptune_snapshot_identifier=<snapshot name>)" ;;
    esac
  done
fi
if [ "$SC_ENV" = "staging" ] && [ "$SC_DRY_RUN" != 1 ]; then
  sc_die "$SC_E_REFUSED" "a real staging plan is refused (infra/terraform/README.md residual R2: staging is code only in this account). Use --dry-run."
fi
sc_info "environment=$SC_ENV dry_run=$SC_DRY_RUN allow_dirty=$ALLOW_DIRTY"

sc_step preflight
sc_require_tools git terraform aws timeout
ENV_DIR="infra/terraform/environments/$SC_ENV"
[ -d "$ENV_DIR" ] || sc_die "$SC_E_REFUSED" "missing $ENV_DIR (run from a complete checkout)"

sc_step git
COMMIT="$(sc_git_sha)"
DIRTY=false
if sc_tree_is_dirty; then
  DIRTY=true
  if [ "$ALLOW_DIRTY" = 1 ]; then
    sc_warn "the working tree is dirty; this plan cannot be applied (deploy.sh refuses dirty plans)"
  else
    sc_die "$SC_E_REFUSED" "the working tree is dirty. Commit first, or pass --allow-dirty for an authoring-only plan."
  fi
fi
# Package/plan coupling (Phase 15 backlog 8b): package.sh records the commit it packaged; a plan
# made from a different HEAD would pair the stack with jars and an image of another commit.
PKG_MANIFEST="$(sc_ops_dir)/$SC_ENV/package-${COMMIT:0:12}/package-manifest.env"
if [ ! -f "$PKG_MANIFEST" ] && ls "$(sc_ops_dir)/$SC_ENV"/package-*/package-manifest.env >/dev/null 2>&1; then
  sc_die "$SC_E_REFUSED" "HEAD ($COMMIT) is not the commit that scripts/package.sh packaged (no $PKG_MANIFEST). Run package.sh for HEAD, or check out the packaged commit. Never commit between package.sh and plan.sh."
fi
IMAGE_TAG="${EXPLICIT_TAG:-$COMMIT}"
sc_info "commit=$COMMIT image_tag=$IMAGE_TAG dirty=$DIRTY explicit_image_tag=$([ -n "$EXPLICIT_TAG" ] && echo true || echo false)"

# Variable files: never printed, hashed. A file inside the repository must be git-ignored.
VAR_FILE_ARGS=()
VAR_FILE_RECORD=""
if [ ${#VAR_FILES[@]} -gt 0 ]; then
  for vf in "${VAR_FILES[@]}"; do
    vfp="$(sc_abs_path "$vf")"
    [ "$SC_DRY_RUN" = 1 ] || [ -f "$vfp" ] || sc_die "$SC_E_REFUSED" "var file not found: $vf"
    case "$vfp" in
      "$SC_ROOT"/*)
        if ! git -C "$SC_ROOT" check-ignore -q "$vfp"; then
          sc_die "$SC_E_REFUSED" "var file $vf is inside the repository and not git-ignored (values must stay out of source control)"
        fi
        ;;
    esac
    VAR_FILE_ARGS+=("-var-file=$vfp")
    if [ -f "$vfp" ]; then
      VAR_FILE_RECORD+="$(basename "$vfp"):$(sc_sha256 "$vfp"),"
    else
      VAR_FILE_RECORD+="$(basename "$vfp"):<sha256>,"
    fi
  done
fi

sc_step identity
sc_aws_identity
case "$SC_CALLER_ARN" in
  *"-tf-apply/"* | *"-tf-cleanup/"*) sc_warn "the caller looks like a privileged apply or cleanup role: planning should use a separate planning identity (read plus plan permissions only)" ;;
esac

sc_step boundary
BOUNDARY_ARN="${SCHOLARCHAIN_BOUNDARY_ARN:-arn:aws:iam::${SC_ACCOUNT}:policy/scholarchain-${SC_ENV}-stack-boundary}"
if ! printf '%s' "$BOUNDARY_ARN" | grep -Eq "^arn:aws[a-z-]*:iam::([0-9]{12}|<account-id>):policy/scholarchain-${SC_ENV}-stack-boundary$"; then
  sc_die "$SC_E_REFUSED" "the boundary ARN must be the policy scholarchain-${SC_ENV}-stack-boundary"
fi
sc_info "permissions_boundary_arn=$BOUNDARY_ARN"
BOUNDARY_NAME=""
if [ "$SC_DRY_RUN" != 1 ]; then
  if ! sc_retry_read 3 5 "$SC_AWS_TIMEOUT_S" aws iam get-policy --policy-arn "$BOUNDARY_ARN" --query Policy.PolicyName --output text >/dev/null; then
    sc_die "$SC_E_REFUSED" "the boundary policy does not exist or is not readable: apply bootstrap/ first (README apply order)"
  fi
  BOUNDARY_NAME="scholarchain-${SC_ENV}-stack-boundary"
  sc_info "boundary policy found: $BOUNDARY_NAME"
else
  sc_dry_print aws iam get-policy --policy-arn "$BOUNDARY_ARN" --query Policy.PolicyName --output text
fi

if [ -n "$EXPLICIT_TAG" ]; then
  sc_step image-exists
  EXPLICIT_DIGEST=""
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print aws ecr describe-images --repository-name "scholarchain-${SC_ENV}-services" \
      --image-ids "imageTag=${EXPLICIT_TAG}" --query 'imageDetails[0].imageDigest' --output text
  else
    ecr_rc=0
    EXPLICIT_DIGEST="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws ecr describe-images --repository-name "scholarchain-${SC_ENV}-services" \
      --image-ids "imageTag=${EXPLICIT_TAG}" --query 'imageDetails[0].imageDigest' --output text)" || ecr_rc=$?
    if [ "$ecr_rc" -eq 124 ] || [ "$ecr_rc" -eq 137 ]; then
      sc_die "$SC_E_TIMEOUT" "ecr describe-images timed out"
    fi
    [ "$ecr_rc" -eq 0 ] || sc_die "$SC_E_REFUSED" "no image tagged ${EXPLICIT_TAG} in scholarchain-${SC_ENV}-services: the explicit --image-tag must exist in ECR"
    sc_info "image scholarchain-${SC_ENV}-services:${EXPLICIT_TAG} digest=$EXPLICIT_DIGEST"
  fi
fi

# Output location.
OPS="$(sc_ops_dir)"
STAMP="$(sc_utc_stamp)"
PLAN_NAME="${COMMIT:0:12}-$STAMP"
n=1
while [ -e "$OPS/$SC_ENV/$PLAN_NAME" ]; do
  n=$((n + 1))
  PLAN_NAME="${COMMIT:0:12}-$STAMP-$n"
done
PLAN_DIR="$OPS/$SC_ENV/$PLAN_NAME"
case "$OPS" in
  /* | [A-Za-z]:*) OPS_FROM_ENV_DIR="$OPS" ;;
  *) OPS_FROM_ENV_DIR="../../../../$OPS" ;;
esac
PLAN_FILE_FROM_ENV_DIR="$OPS_FROM_ENV_DIR/$SC_ENV/$PLAN_NAME/plan.tfplan"
sc_info "plan_dir=$PLAN_DIR"
if [ "$SC_DRY_RUN" != 1 ]; then
  mkdir -p "$PLAN_DIR"
fi

TF_VERSION=""
sc_capture TF_VERSION "Terraform v<version>" "$SC_AWS_TIMEOUT_S" terraform version
TF_VERSION="$(printf '%s\n' "$TF_VERSION" | head -n 1)"

sc_step init
sc_backend_args
sc_run "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" init -input=false -no-color -lockfile=readonly "${SC_BACKEND_ARGS[@]}"

sc_step validate
sc_run "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" validate -no-color

sc_step plan
TF_VARS=(-var "permissions_boundary_arn=$BOUNDARY_ARN" -var "image_tag=$IMAGE_TAG")
if [ -n "${SCHOLARCHAIN_ALLOWED_ACCOUNT_ID:-}" ]; then
  TF_VARS+=(-var "allowed_account_id=$SCHOLARCHAIN_ALLOWED_ACCOUNT_ID")
fi
TF_VARS+=(${TF_SET_VARS[@]+"${TF_SET_VARS[@]}"})
PLAN_RC=0
if [ "$SC_DRY_RUN" = 1 ]; then
  sc_dry_print terraform -chdir="$ENV_DIR" plan -input=false -no-color -lock-timeout=60s -detailed-exitcode \
    "-out=$PLAN_FILE_FROM_ENV_DIR" "${TF_VARS[@]}" ${VAR_FILE_ARGS[@]+"${VAR_FILE_ARGS[@]}"}
else
  sc_run_logged "$SC_TF_TIMEOUT_S" "$PLAN_DIR/plan.log" \
    terraform -chdir="$ENV_DIR" plan -input=false -no-color -lock-timeout=60s -detailed-exitcode \
    "-out=$PLAN_FILE_FROM_ENV_DIR" "${TF_VARS[@]}" ${VAR_FILE_ARGS[@]+"${VAR_FILE_ARGS[@]}"} || PLAN_RC=$?
  # -detailed-exitcode: 0 no changes, 2 changes present, 1 error.
  case "$PLAN_RC" in
    0) sc_info "plan exit 0: no changes" ;;
    2) sc_info "plan exit 2: changes present" ;;
    124 | 137) sc_die "$SC_E_TIMEOUT" "terraform plan timed out (evidence: $PLAN_DIR/plan.log)" ;;
    *) sc_die "$SC_E_FAIL" "terraform plan failed with exit $PLAN_RC (evidence: $PLAN_DIR/plan.log)" ;;
  esac
  [ -f "$PLAN_DIR/plan.tfplan" ] || sc_die "$SC_E_FAIL" "terraform did not write the plan file $PLAN_DIR/plan.tfplan"
fi

sc_step show
PLAN_TEXT=""
sc_capture PLAN_TEXT "<plan text>" "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" show -no-color "$PLAN_FILE_FROM_ENV_DIR"
if [ "$SC_DRY_RUN" != 1 ]; then
  printf '%s\n' "$PLAN_TEXT" >"$PLAN_DIR/plan.txt"
  sc_info "saved the rendered plan to $PLAN_DIR/plan.txt"
fi

# infra-a12 (S1 incident, 2026-11-18; review 08): `terraform validate` and the mock-provider tests cannot know the Amazon
# States Language, so a state machine definition with a field ASL does not allow (TimeoutSeconds on a Map) passed every
# check and failed only at the apply (CreateStateMachine: SCHEMA_VALIDATION_FAILED). The service itself therefore validates
# the definitions of the plan before the plan can be approved, read-only (no state machine is created):
#   - every aws_sfn_state_machine definition that is KNOWN at plan time is validated;
#   - on a session create plan the real definition is NEVER known (it embeds ARNs and IDs created in the same apply), so
#     the stack also exposes the output pipeline_definition_render: the same module code with well-formed placeholder
#     inputs, known at plan time. That render is validated every time (when the plan has the output);
#   - a real definition that is unknown AND no validated render = REFUSED (exit 3), unless --skip-definition-check.
# The result is in plan-summary.txt (definition_check=...) and the manifest. The planning role needs
# states:ValidateStateMachineDefinition (bootstrap plan-extra part).
DEF_CHECK_LINE="definition_check=not-run"
validate_definition_file() { # validate_definition_file <file> <label>: exit 3 on a diagnostic, 6 on a timeout, 1 when the call fails
  local f="$1" label="$2" out rc=0
  out="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws stepfunctions validate-state-machine-definition --definition "file://$(sc_native_path "$f")" \
    --type STANDARD --region "$SC_REGION" --query '[result,length(diagnostics)]' --output text </dev/null)" || rc=$?
  if [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then
    sc_die "$SC_E_TIMEOUT" "validate-state-machine-definition timed out ($label)"
  fi
  [ "$rc" -eq 0 ] || sc_die "$SC_E_FAIL" "validate-state-machine-definition failed to run for $label (the plan role needs states:ValidateStateMachineDefinition)"
  if [ "${out%%[[:space:]]*}" = OK ] && [ "${out##*[[:space:]]}" = 0 ]; then
    printf '::check:: state-machine-definition-valid PASS %s\n' "$label"
    return 0
  fi
  printf '::fail:: state machine definition (%s): result=%s diagnostics=%s\n' "$label" "${out%%[[:space:]]*}" "${out##*[[:space:]]}" >&2
  sc_timeout "$SC_AWS_TIMEOUT_S" aws stepfunctions validate-state-machine-definition --definition "file://$(sc_native_path "$f")" \
    --type STANDARD --region "$SC_REGION" --query 'diagnostics[].[severity,code,message,location]' --output text </dev/null >&2 || true
  sc_die "$SC_E_REFUSED" "the service refuses the state machine definition ($label; diagnostics above): do not approve or apply this plan"
}
sc_step validate-definition
DEFINITIONS_VALIDATED=0
if [ "$SKIP_DEFINITION_CHECK" = 1 ]; then
  sc_warn "--skip-definition-check: the state machine definitions of this plan were NOT validated by the service"
  NOTE_LINES+="definition_check=skipped"$'\n'
  DEF_CHECK_LINE="definition_check=SKIPPED (--skip-definition-check): the definitions were NOT validated by the service"
elif [ "$SC_DRY_RUN" = 1 ]; then
  sc_dry_print terraform -chdir="$ENV_DIR" show -json "$PLAN_FILE_FROM_ENV_DIR"
  sc_dry_print aws stepfunctions validate-state-machine-definition --definition file://\<the pipeline_definition_render output and each known aws_sfn_state_machine definition of the plan\> --type STANDARD --region "$SC_REGION" --query '[result,length(diagnostics)]' --output text
else
  sc_private_dir
  DEF_TOOL=""
  for t in python3 python jq; do
    command -v "$t" >/dev/null 2>&1 && { DEF_TOOL="$t"; break; }
  done
  [ -n "$DEF_TOOL" ] || sc_die "$SC_E_REFUSED" "python3, python or jq is needed to read the state machine definitions from the plan: install one, or pass --skip-definition-check and validate by hand (infra/terraform/README.md, state machine definition check)"
  sc_timeout "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" show -json "$PLAN_FILE_FROM_ENV_DIR" >"$SC_PRIV/plan.json" </dev/null ||
    sc_die "$SC_E_FAIL" "terraform show -json failed"
  # defs.txt: one line per aws_sfn_state_machine that is not deleted: the definition, or UNKNOWN. render.txt: the
  # pipeline_definition_render output, or NONE.
  case "$DEF_TOOL" in
    jq)
      jq -r '.resource_changes[]? | select(.type == "aws_sfn_state_machine") | select((.change.actions // []) != ["delete"]) | (.change.after.definition // "UNKNOWN")' "$SC_PRIV/plan.json" >"$SC_PRIV/defs.txt"
      jq -r '(.output_changes.pipeline_definition_render.after // "NONE")' "$SC_PRIV/plan.json" >"$SC_PRIV/render.txt"
      ;;
    *)
      "$DEF_TOOL" -c 'import json,sys
d=json.load(open(sys.argv[1]))
defs=[]
for r in d.get("resource_changes") or []:
    if r.get("type") != "aws_sfn_state_machine":
        continue
    c = r.get("change") or {}
    if (c.get("actions") or []) == ["delete"]:
        continue
    a = c.get("after") or {}
    defs.append(a.get("definition") or "UNKNOWN")
open(sys.argv[2], "w").write("".join(x + "\n" for x in defs))
oc = (d.get("output_changes") or {}).get("pipeline_definition_render") or {}
v = oc.get("after")
open(sys.argv[3], "w").write((v if isinstance(v, str) and v else "NONE") + "\n")' "$SC_PRIV/plan.json" "$SC_PRIV/defs.txt" "$SC_PRIV/render.txt"
      ;;
  esac
  RENDER_OK=0
  RENDER_TEXT="$(head -n 1 "$SC_PRIV/render.txt")"
  RENDER_TEXT="${RENDER_TEXT%$'\r'}"
  if [ -n "$RENDER_TEXT" ] && [ "$RENDER_TEXT" != NONE ]; then
    printf '%s' "$RENDER_TEXT" >"$SC_PRIV/render.json"
    validate_definition_file "$SC_PRIV/render.json" "pipeline_definition_render (placeholder inputs)"
    RENDER_OK=1
    NOTE_LINES+="definition_render_validated=true"$'\n'
  fi
  DEF_N=0
  DEF_UNKNOWN=0
  while IFS= read -r defline; do
    defline="${defline%$'\r'}" # python on Windows writes CRLF
    [ -n "$defline" ] || continue
    DEF_N=$((DEF_N + 1))
    if [ "$defline" = UNKNOWN ]; then
      DEF_UNKNOWN=$((DEF_UNKNOWN + 1))
      NOTE_LINES+="definition_check_unknown_$DEF_N=true"$'\n'
      if [ "$RENDER_OK" = 1 ]; then
        sc_warn "state machine definition #$DEF_N is not known until apply: covered by the validated placeholder render (same module code)"
      else
        sc_die "$SC_E_REFUSED" "state machine definition #$DEF_N is not known until apply and the plan has no validated pipeline_definition_render output: it cannot be validated, so this plan is refused (pass --skip-definition-check only after validating by hand)"
      fi
      continue
    fi
    printf '%s' "$defline" >"$SC_PRIV/sm-$DEF_N.json"
    validate_definition_file "$SC_PRIV/sm-$DEF_N.json" "definition=$DEF_N"
    DEFINITIONS_VALIDATED=$((DEFINITIONS_VALIDATED + 1))
  done <"$SC_PRIV/defs.txt"
  NOTE_LINES+="definitions_validated=$DEFINITIONS_VALIDATED"$'\n'
  DEF_CHECK_LINE="definition_check=PASS render_validated=$RENDER_OK real_definitions=$DEF_N real_validated=$DEFINITIONS_VALIDATED real_unknown_until_apply=$DEF_UNKNOWN"
  sc_info "state machine definitions in the plan: $DEF_N, validated by the service: $DEFINITIONS_VALIDATED, unknown until apply: $DEF_UNKNOWN, placeholder render validated: $RENDER_OK"
fi

sc_step checksum
PLAN_SHA="<plan-sha256>"
LOCK_SHA="<lock-sha256>"
MANIFEST_SHA="<manifest-sha256>"
if [ "$SC_DRY_RUN" != 1 ]; then
  PLAN_SHA="$(sc_sha256 "$PLAN_DIR/plan.tfplan")"
  printf '%s  plan.tfplan\n' "$PLAN_SHA" >"$PLAN_DIR/plan.sha256"
  if [ -f "$ENV_DIR/.terraform.lock.hcl" ]; then
    LOCK_SHA="$(sc_sha256 "$ENV_DIR/.terraform.lock.hcl")"
  else
    LOCK_SHA="absent"
  fi
fi
sc_info "plan_sha256=$PLAN_SHA"

sc_step summary
# Counts and actions come from the rendered plan.
ADD=0 CHANGE=0 DESTROY=0
if [ "$SC_DRY_RUN" != 1 ]; then
  counts="$(printf '%s\n' "$PLAN_TEXT" | sed -n -E 's/^Plan: ([0-9]+) to add, ([0-9]+) to change, ([0-9]+) to destroy.*$/\1 \2 \3/p' | head -n 1)"
  if [ -n "$counts" ]; then
    read -r ADD CHANGE DESTROY <<<"$counts"
  elif printf '%s\n' "$PLAN_TEXT" | grep -Eq '^(No changes\.|Your infrastructure matches the configuration)'; then
    ADD=0 CHANGE=0 DESTROY=0
  elif [ "$PLAN_RC" -eq 0 ]; then
    ADD=0 CHANGE=0 DESTROY=0
  else
    sc_die "$SC_E_FAIL" "cannot read the add, change and destroy counts from $PLAN_DIR/plan.txt"
  fi

  printf '%s\n' "$PLAN_TEXT" | awk '
    /^  # / {
      line = $0
      sub(/^  # /, "", line)
      action = ""
      if (match(line, / will be created$/)) { action = "create" }
      else if (match(line, / will be updated in-place$/)) { action = "update" }
      else if (match(line, / will be destroyed$/)) { action = "destroy" }
      else if (match(line, / must be replaced$/)) { action = "replace" }
      else if (match(line, / will be replaced, as requested$/)) { action = "replace" }
      if (action != "") { addr = substr(line, 1, RSTART - 1); print action "\t" addr }
    }' >"$PLAN_DIR/plan-actions.tsv"
fi

# classify_type <address>: the resource type of the last resource in the address.
classify_type() {
  printf '%s\n' "$1" | sed -E 's/\[[^]]*\]//g' | sed -E -n 's/.*(^|\.)(aws_[a-z0-9_]+)\.[A-Za-z0-9_-]+( \(deposed object .*\))?$/\2/p'
}

IAM_LINES="" STATEFUL_LINES="" SENSITIVE_LINES="" COST_LINES=""
IAM_N=0 STATEFUL_N=0 STATEFUL_BAD=0 REPLACE_N=0 SENSITIVE_N=0 COST_N=0
if [ "$SC_DRY_RUN" != 1 ]; then
  while IFS=$'\t' read -r action addr; do
    [ -n "$action" ] || continue
    type="$(classify_type "$addr")"
    [ "$action" = "replace" ] && REPLACE_N=$((REPLACE_N + 1))
    case "$type" in
      aws_iam_*)
        IAM_N=$((IAM_N + 1))
        IAM_LINES+="  $action $addr"$'\n'
        ;;
    esac
    case "$type" in
      aws_s3_bucket | aws_dynamodb_table | aws_s3vectors_vector_bucket | aws_s3vectors_index | aws_neptune_cluster | aws_neptune_cluster_instance | aws_kms_key | aws_ecr_repository | aws_secretsmanager_secret | aws_sqs_queue | aws_cloudwatch_log_group)
        STATEFUL_N=$((STATEFUL_N + 1))
        STATEFUL_LINES+="  $action $addr"$'\n'
        case "$action" in destroy | replace) STATEFUL_BAD=$((STATEFUL_BAD + 1)) ;; esac
        ;;
    esac
    case "$type" in
      aws_s3_bucket_policy | aws_sqs_queue_policy | aws_sqs_queue_redrive_allow_policy | aws_kms_key | aws_kms_alias | aws_secretsmanager_secret | aws_security_group | aws_vpc_security_group_ingress_rule | aws_vpc_security_group_egress_rule | aws_lb_listener | aws_lb_listener_rule | aws_vpc_endpoint)
        SENSITIVE_N=$((SENSITIVE_N + 1))
        SENSITIVE_LINES+="  $action $addr"$'\n'
        ;;
    esac
    case "$type" in
      aws_neptune_cluster | aws_neptune_cluster_instance | aws_vpc_endpoint | aws_lb | aws_instance | aws_ecs_service | aws_sfn_state_machine | aws_flow_log)
        COST_N=$((COST_N + 1))
        COST_LINES+="  $action $addr"$'\n'
        ;;
    esac
  done <"$PLAN_DIR/plan-actions.tsv"
fi

emit_summary() {
  printf 'environment=%s commit=%s dirty=%s\n' "$SC_ENV" "$COMMIT" "$DIRTY"
  printf 'account=%s region=%s\n' "$SC_ACCOUNT" "$SC_REGION"
  printf 'terraform=%s\n' "$TF_VERSION"
  printf 'counts add=%s change=%s destroy=%s replace=%s\n' "$ADD" "$CHANGE" "$DESTROY" "$REPLACE_N"
  printf 'iam_changes=%s\n%s' "$IAM_N" "$IAM_LINES"
  printf 'stateful_actions=%s stateful_destroy_or_replace=%s\n%s' "$STATEFUL_N" "$STATEFUL_BAD" "$STATEFUL_LINES"
  printf 'security_sensitive_changes=%s (escalation rule 3: security groups, load balancer listeners, endpoints, resource policies, KMS, secrets)\n%s' "$SENSITIVE_N" "$SENSITIVE_LINES"
  printf 'high_cost_resources_in_plan=%s (Neptune, interface endpoints, load balancer, instance, ECS services; see infra/terraform/README.md "Safeguards, cost and teardown")\n%s' "$COST_N" "$COST_LINES"
  printf '%s\n' "$DEF_CHECK_LINE"
  printf 'plan_sha256=%s\n' "$PLAN_SHA"
}

if [ "$SC_DRY_RUN" = 1 ]; then
  sc_info "dry-run: the summary below is produced by a real run from the rendered plan"
  sc_info "dry-run: would write plan.tfplan plan.sha256 plan.log plan.txt plan-actions.tsv plan-summary.txt plan-manifest.env under $PLAN_DIR"
else
  emit_summary >"$PLAN_DIR/plan-summary.txt"
  while IFS= read -r line; do
    printf '::summary:: %s\n' "$line"
  done <"$PLAN_DIR/plan-summary.txt"
  if [ "$STATEFUL_BAD" -gt 0 ]; then
    sc_warn "the plan destroys or replaces $STATEFUL_BAD stateful resource(s): the human must explain each before approving"
  fi
  if [ "$DESTROY" -gt 0 ]; then
    sc_warn "the plan destroys $DESTROY resource(s): review plan.txt line by line"
  fi
  {
    printf 'schema=scholarchain-plan/v1\n'
    printf 'environment=%s\n' "$SC_ENV"
    printf 'commit=%s\n' "$COMMIT"
    printf 'image_tag=%s\n' "$IMAGE_TAG"
    printf 'dirty=%s\n' "$DIRTY"
    printf 'created_utc=%s\n' "$(sc_utc_iso)"
    printf 'account=%s\n' "$SC_ACCOUNT"
    printf 'region=%s\n' "$SC_REGION"
    printf 'caller_arn=%s\n' "$SC_CALLER_ARN"
    printf 'boundary_arn=%s\n' "$BOUNDARY_ARN"
    printf 'terraform_version=%s\n' "$TF_VERSION"
    printf 'plan_file=plan.tfplan\n'
    printf 'plan_sha256=%s\n' "$PLAN_SHA"
    printf 'lock_sha256=%s\n' "$LOCK_SHA"
    printf 'var_files=%s\n' "${VAR_FILE_RECORD%,}"
    printf 'add=%s\nchange=%s\ndestroy=%s\nreplace=%s\n' "$ADD" "$CHANGE" "$DESTROY" "$REPLACE_N"
    printf 'iam_changes=%s\n' "$IAM_N"
    printf 'stateful_destroy_or_replace=%s\n' "$STATEFUL_BAD"
    printf '%s' "$NOTE_LINES"
  } >"$PLAN_DIR/plan-manifest.env"
  printf '%s\n' "$(basename "$PLAN_DIR")" >"$OPS/$SC_ENV/LATEST"
  sc_info "wrote $PLAN_DIR/plan-manifest.env"
  MANIFEST_SHA="$(sc_sha256 "$PLAN_DIR/plan-manifest.env")"
fi
sc_info "manifest_sha256=$MANIFEST_SHA"

sc_step approval-hint
sc_info "This script never applies. After reviewing plan.txt and plan-summary.txt, the human (holding the apply-role credentials) runs:"
sc_info "  bash scripts/deploy.sh apply --env $SC_ENV --plan-dir $PLAN_DIR --approved-checksum $PLAN_SHA --approved-manifest-sha256 $MANIFEST_SHA"
