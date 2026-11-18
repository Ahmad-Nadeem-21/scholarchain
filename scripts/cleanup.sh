#!/usr/bin/env bash
# cleanup.sh -- tear down the dev environment: list first, confirm, destroy, then print what was
# REMOVED and what REMAINS (phase-12 D-01, D-02; README "Session teardown" and "Dev full cleanup").
# Owner: infra-engineer (scripts/**). It works only on environments/dev. It NEVER touches
# bootstrap/ (budget, apply and cleanup roles, boundary, state bucket): no command here names it.
# Staging is always refused (README residual R2); --dry-run is the only staging mode.
#
# STEPS AND OPERATORS
#   inventory        read-only. deploy-engineer or human. Creates a session directory and the BEFORE
#                    inventory (state, tagged resources, hosted zones, KMS keys, log groups, ECR images,
#                    bucket object counts and sizes, Neptune clusters and snapshots, running EMR
#                    clusters, secrets). Needs a read-only identity (see ENVIRONMENT).
#   plan             deploy-engineer or human. A DESTROY PLAN (`terraform plan -destroy`, saved), its
#                    sha256, and the full list of resources it would destroy. Changes nothing.
#                    --mode session  only the hourly modules (-target=): demo_access, ecs, alb,
#                                    pipeline, monitoring, neptune, network (plus what depends on them).
#                                    Refused if that plan would destroy any data-tier resource.
#                    --mode full     everything in the dev stack state.
#   empty-buckets    INTENDED FOR THE HUMAN ONLY (full mode). Empties the raw, curated and artifact
#                    buckets (versioned: every version and delete marker) after the evidence is
#                    archived. Only buckets that the approved full plan destroys, in the session account.
#   apply            INTENDED FOR THE HUMAN ONLY. Applies the saved destroy plan. Then an AFTER
#                    inventory and the diff.
#   report           read-only. deploy-engineer or human. AFTER inventory and the diff, any time later
#                    (also to re-check once the eventually consistent tag index has caught up).
#   The destructive steps need a terminal (stdin and stdout), the cleanup role
#   (scholarchain-dev-tf-cleanup, reached through the human's IAM Identity Center session: the same
#   SSO-only trust as the other roles, NO MFA condition, phase-13 D-02 item 3), the approved plan
#   checksum, the approved manifest checksum and a typed confirmation TOKEN passed as an argument.
#   There is no prompt. THE TERMINAL CHECK IS A SPEED BUMP, NOT PROOF OF A HUMAN: a pseudo-terminal
#   wrapper satisfies it, and the token is derivable. The real controls are the human-held SSO
#   session that can assume the cleanup role (the script checks that the caller IS that role, in
#   require_cleanup_role) and the agent permission rules and guard rule that deny these
#   subcommands (amendment A-2, ratified).
#
# SNAPSHOT (apply and empty-buckets). The first thing both do after the terminal check is copy the
#   approval artifacts ONCE into a private mktemp directory (mode 700): the destroy plan, plan.sha256,
#   the plan manifest, plan.txt, plan-actions.tsv, the lock file, the before inventory and its
#   sections. Every hash and every gate value is taken from the copy, and only the copy is given to
#   terraform. A symbolic link anywhere on the session path is refused (real paths are compared).
#   The plan manifest is approved by hash (--approved-manifest-sha256) and itself records the hashes
#   of the other artifacts.
#
# USAGE
#   bash scripts/cleanup.sh inventory     --env dev [--session-dir DIR] [--label before|after]
#   bash scripts/cleanup.sh plan          --env dev --mode session|full --session-dir DIR
#                                         [--var-file FILE]... [--acknowledge-zone ID]...
#   bash scripts/cleanup.sh empty-buckets --env dev --mode full --session-dir DIR
#                                         --approved-checksum SHA256 --approved-manifest-sha256 SHA256
#                                         --confirm TOKEN [--evidence-archived LOCATION]
#   bash scripts/cleanup.sh apply         --env dev --mode session|full --session-dir DIR
#                                         --approved-checksum SHA256 --approved-manifest-sha256 SHA256
#                                         --confirm TOKEN
#                                         [--acknowledge-zone ID]... [--accept-remaining ID]...
#   bash scripts/cleanup.sh report        --env dev --mode session|full --session-dir DIR
#                                         [--acknowledge-zone ID]... [--accept-remaining ID]...
#   Every subcommand accepts --dry-run: commands are printed, none runs, nothing is written; the
#   local gates still run when the session directory exists.
#
# CONFIRMATION TOKENS (typed by the human; the account id is the one in the session record)
#   apply          DESTROY-<MODE>-<env>-<account id>        e.g. DESTROY-FULL-dev-123456789012
#   empty-buckets  EMPTY-BUCKETS-<env>-<account id>
#
# GATES (the first failure stops before any mutating call)
#   plan:  before inventory present and not older than $SCHOLARCHAIN_INVENTORY_MAX_AGE_S (86400); no
#          mandatory section (state, tagged-resources, hosted-zones) UNKNOWN; no hosted zone that is
#          not associated with the environment's VPC unless named with --acknowledge-zone (README
#          R9); clean tree; session mode destroys no data-tier resource; the plan destroys only.
#   empty-buckets: terminal; snapshot; manifest equals the approved manifest checksum; plan-full
#          checksum is the approved one; HEAD is the plan commit and the tree is clean; the before
#          inventory equals the sha256 recorded in the plan and is not older than the maximum age;
#          evidence archived (marker file $SCHOLARCHAIN_OPS_DIR/<env>/evidence-archived.env with
#          archive_location=..., or --evidence-archived LOCATION naming where it is); token; caller is
#          the cleanup role in the plan's account; every bucket to empty is named in the plan's
#          destroy list (an aws_s3_bucket the approved full plan destroys) and ends in that account.
#   apply: terminal; snapshot; manifest approved; plan checksum equals the recorded and the approved
#          one; clean tree and HEAD is the plan commit; lock file unchanged; before inventory
#          unchanged since the plan; no foreign hosted zone; token; caller is the cleanup role in the
#          plan's account; in SESSION mode no active EMR cluster and no RUNNING pipeline execution
#          (gate_no_running_work, run as the cleanup role, which holds states:ListExecutions; the
#          same gate runs in `inventory` before the before-listing; NOT in `plan`, whose tf-plan role
#          cannot list executions, so plan only prints a reminder); in full mode the three
#          data-lake buckets are empty (else: run empty-buckets); a last hash of the private plan copy.
#
# THE FINAL NEPTUNE SNAPSHOT (Phase 15 D-08 item 1). An S1 session deployed with keep_final_snapshot = true leaves
#   scholarchain-<env>-<scope>-graph-final-<UTC time> (a manual snapshot, not in the Terraform state) when its SESSION
#   teardown destroys the cluster; the next session restores it. `inventory` lists it with the snapshots, `plan` prints
#   it as `::retained::` (session mode: never deleted, no UNEXPECTED leftover, no exit 5) or `::delete-listed::`
#   (full mode: the plan does NOT remove it; a human deletes it afterwards with the cleanup role) and records it in the
#   manifest (neptune_final_snapshots=). The after report shows it as REMAINS (session) or, in full mode, as an
#   UNEXPECTED leftover until it is deleted or named with --accept-remaining. This script never deletes a snapshot.
#
# AFTER EITHER MODE: the diff. Lines `::diff:: REMOVED kind id`, `REMAINS kind id | reason`,
#   `UNEXPECTED kind id | reason` and `UNVERIFIED kind id | reason`, also saved in cleanup-report.txt.
#   UNVERIFIED replaces REMOVED when an after-section that feeds that kind could not be read (a denied
#   or failed call): the item is missing from the after listing but its absence is NOT proven. Any
#   UNKNOWN after-section (not only the three mandatory ones) fails the report with exit 5.
#   Anything not on the allowlist
#   (bootstrap-owned roles, boundary and budget; KMS keys pending deletion with their date; secrets
#   scheduled for deletion; hosted zones named with --acknowledge-zone; in session mode the data
#   tier by design) is UNEXPECTED and exits 5. --accept-remaining ID turns a named, reviewed leftover
#   into an accepted one and records that. Always remaining and not inventoried: the bootstrap state
#   bucket with the <env>/ state objects, and everything under reports/, docs/ and .ops/.
#
# EVIDENCE IS PRESERVED: this script never deletes anything outside the cloud environment, never
#   touches reports/, docs/ or .ops/, and full mode refuses to empty buckets before the
#   archive acknowledgement. Needed grading evidence stays until the instructor approves an archive
#   location (docs/agents.md, lifecycle row "Cleanup").
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   AWS_PROFILE                       inventory/report: scholarchain-<env>-ops-read; plan: the tf-plan role;
#                                     empty-buckets/apply: the human's profile that assumes
#                                     the cleanup role with the Identity Center role as its source
#                                     (no MFA condition).
#   SCHOLARCHAIN_ALLOWED_ACCOUNT_ID   optional account guard.
#   SCHOLARCHAIN_BACKEND_CONFIG       optional path of the untracked backend config file (bucket,
#                                     kms_key_id) given to terraform init as -backend-config.
#   SCHOLARCHAIN_OPS_DIR              default .ops/ at the repository root (git-ignored; sbt clean does not touch it).
#   SCHOLARCHAIN_INVENTORY_MAX_AGE_S  default 86400.
#   SCHOLARCHAIN_TF_TIMEOUT_S (1800), SCHOLARCHAIN_AWS_TIMEOUT_S (120)
#
# THE INVENTORY IDENTITY: scholarchain-<env>-ops-read (infra/terraform/bootstrap, policy part
#   "inventory"; phase-12 D-03 item 5), for `inventory` and `report`. It holds exactly:
#   tag:GetResources, route53:ListHostedZones and GetHostedZone, ec2:DescribeVpcs,
#   s3:ListBucket on the environment buckets, kms:DescribeKey on keys tagged for the environment,
#   logs:DescribeLogGroups, ecr:DescribeRepositories, DescribeImages and ListImages,
#   rds:DescribeDBClusters and DescribeDBClusterSnapshots, elasticmapreduce:ListClusters,
#   states:ListExecutions on the pipeline state machine (the running-work gate),
#   secretsmanager:ListSecrets, and a read of this environment's state object (terraform init and
#   state list). A denied section is recorded UNKNOWN, never empty. The teardown `plan` step runs
#   terraform plan: it uses the tf-plan role (read plus plan), not ops-read.
#
# EXIT CODES
#   0 success                      2 usage error
#   3 precondition refused (staging, tree, stale or UNKNOWN inventory, foreign hosted zone, session
#     plan reaching the data tier, no terminal, wrong identity, buckets not empty, evidence not archived)
#   4 approval gate failed (checksum, manifest, token, commit, lock file, inventory changed)
#   5 the diff found an UNEXPECTED leftover, or any after-section was UNKNOWN (UNVERIFIED items)
#   6 a cloud call timed out       1 unexpected failure (terraform failed: re-plan, never retry the plan)

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
# shellcheck source=lib/cleanup-lib.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/cleanup-lib.sh"
sc_init cleanup.sh "${BASH_SOURCE[0]}"

SUBCOMMAND=""
SC_ENV="dev"
MODE=""
SESSION_ARG=""
LABEL=""
APPROVED=""
APPROVED_MANIFEST=""
SNAP=""
CONFIRM=""
EVIDENCE_LOC=""
VAR_FILES=()
MAX_AGE_S="${SCHOLARCHAIN_INVENTORY_MAX_AGE_S:-86400}"

[ $# -gt 0 ] || sc_usage_error "a subcommand is required: inventory, plan, empty-buckets, apply or report"
case "$1" in
  --help | -h)
    sc_help "$SC_SELF"
    trap - EXIT ERR
    exit 0
    ;;
  inventory | plan | empty-buckets | apply | report)
    SUBCOMMAND="$1"
    shift
    ;;
  *) sc_usage_error "unknown subcommand '$1'" ;;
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
    --env | --mode | --session-dir | --label | --approved-checksum | --approved-manifest-sha256 | --confirm | --evidence-archived | --var-file | --acknowledge-zone | --accept-remaining)
      [ $# -ge 2 ] || sc_usage_error "$1 needs a value"
      case "$1" in
        --env) SC_ENV="$2" ;;
        --mode) MODE="$2" ;;
        --session-dir) SESSION_ARG="$2" ;;
        --label) LABEL="$2" ;;
        --approved-checksum) APPROVED="$2" ;;
        --approved-manifest-sha256) APPROVED_MANIFEST="$2" ;;
        --confirm) CONFIRM="$2" ;;
        --evidence-archived) EVIDENCE_LOC="$2" ;;
        --var-file) VAR_FILES+=("$2") ;;
        --acknowledge-zone) CL_ZONE_ACK+=("$2") ;;
        --accept-remaining) CL_ACCEPT+=("$2") ;;
      esac
      shift 2
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
sc_refuse_staging "cleanup $SUBCOMMAND"
[ "$SC_ENV" = dev ] || [ "$SC_DRY_RUN" = 1 ] || sc_die "$SC_E_REFUSED" "cleanup works on dev only"
case "$SUBCOMMAND" in
  plan | apply | report | empty-buckets)
    case "$MODE" in
      session | full) ;;
      *) sc_usage_error "$SUBCOMMAND needs --mode session|full" ;;
    esac
    ;;
esac
[ "$SUBCOMMAND" != empty-buckets ] || [ "$MODE" = full ] || sc_usage_error "empty-buckets belongs to --mode full"
printf '%s' "$MAX_AGE_S" | grep -Eq '^[0-9]{1,8}$' || sc_usage_error "SCHOLARCHAIN_INVENTORY_MAX_AGE_S must be a whole number"
for z in ${CL_ZONE_ACK[@]+"${CL_ZONE_ACK[@]}"}; do
  printf '%s' "$z" | grep -Eq '^[A-Z0-9]{5,40}$' || sc_usage_error "--acknowledge-zone takes a hosted zone id (for example Z0123456789ABC)"
done
for z in ${CL_ACCEPT[@]+"${CL_ACCEPT[@]}"}; do
  printf '%s' "$z" | grep -Eq '^[]A-Za-z0-9._:/@=+*["-]{3,300}$' || sc_usage_error "--accept-remaining takes one exact inventory id"
done
sc_info "subcommand=$SUBCOMMAND environment=$SC_ENV mode=${MODE:-none} dry_run=$SC_DRY_RUN"

OPS="$(sc_ops_dir)"
ENV_DIR="infra/terraform/environments/$SC_ENV"
SESSION=""
S_ACCOUNT=""
S_COMMIT=""
cl_init

resolve_session() { # requires an existing session directory
  [ -n "$SESSION_ARG" ] || sc_usage_error "$SUBCOMMAND needs --session-dir (printed by 'inventory')"
  SESSION="${SESSION_ARG%/}"
  case "$SESSION" in
    *..*) sc_die "$SC_E_REFUSED" "--session-dir may not contain '..'" ;;
    "$OPS/$SC_ENV/cleanup-"*) ;;
    *) sc_die "$SC_E_REFUSED" "--session-dir must be a directory under $OPS/$SC_ENV/ made by 'inventory'" ;;
  esac
  sc_require_plain_dir "$(sc_ops_base)" "$SESSION" "session directory"
  [ -f "$SESSION/session.env" ] || sc_die "$SC_E_REFUSED" "$SESSION is not a cleanup session directory (no session.env)"
  [ "$(sc_kv_get "$SESSION/session.env" environment)" = "$SC_ENV" ] || sc_die "$SC_E_REFUSED" "the session is for another environment"
  S_ACCOUNT="$(sc_kv_get "$SESSION/session.env" account)"
  S_COMMIT="$(sc_kv_get "$SESSION/session.env" commit)"
  sc_info "session=$SESSION session_commit=$S_COMMIT"
}

require_terminal() {
  if [ "$SC_DRY_RUN" != 1 ]; then
    if [ ! -t 0 ] || [ ! -t 1 ]; then
      sc_die "$SC_E_REFUSED" "$SUBCOMMAND is an intended human step: stdin and stdout must be terminals. This is a speed bump against a pipe or an unattended run, NOT proof of a human: the real controls are the human-held SSO session that can assume the cleanup role and the agent permission rules."
    fi
  else
    sc_info "dry-run: a real $SUBCOMMAND additionally requires stdin and stdout to be terminals (a speed bump, not proof of a human)"
  fi
}

require_cleanup_role() {
  sc_aws_identity
  if [ "$SC_DRY_RUN" != 1 ]; then
    [ "$SC_ACCOUNT" = "$S_ACCOUNT" ] || sc_die "$SC_E_REFUSED" "the caller's account is not the account of the cleanup session"
    case "$SC_CALLER_ARN" in
      *"assumed-role/scholarchain-${SC_ENV}-tf-cleanup/"*) printf '::check:: caller-is-cleanup-role PASS\n' ;;
      *) sc_die "$SC_E_REFUSED" "$SUBCOMMAND must run as the scholarchain-${SC_ENV}-tf-cleanup role (a profile that assumes it from the human's SSO session; set AWS_PROFILE)" ;;
    esac
  fi
}

check_token() { # check_token <expected>
  [ -n "$CONFIRM" ] || sc_usage_error "$SUBCOMMAND needs --confirm <token> (see --help)"
  [ "$CONFIRM" = "$1" ] || sc_die "$SC_E_APPROVAL" "the confirmation token is not the expected one for this step, environment and account"
  printf '::check:: confirmation-token PASS\n'
}

# snapshot_session: the gated steps' first action (apply, empty-buckets). Copies every approval
# artifact ONCE into the private directory (SNAP), binds the manifest to the approved manifest
# checksum, then binds every other artifact to the hashes the manifest records. From here on, every
# gate value is read from SNAP; the originals under $SESSION are never read again for a decision.
snapshot_session() {
  PLAN_DIR="$SESSION/plan-$MODE"
  [ -f "$PLAN_DIR/plan-manifest.env" ] || sc_die "$SC_E_REFUSED" "no destroy plan for mode $MODE in $SESSION (run 'plan' first)"
  sc_require_plain_dir "$(sc_ops_base)" "$PLAN_DIR" "destroy plan directory"
  sc_step snapshot
  sc_require_hex "$APPROVED" "--approved-checksum" 64 64
  [ -n "$APPROVED_MANIFEST" ] || sc_usage_error "$SUBCOMMAND needs --approved-manifest-sha256 <sha256 of plan-manifest.env, printed by 'plan'>"
  sc_require_hex "$APPROVED_MANIFEST" "--approved-manifest-sha256" 64 64
  sc_private_dir
  SNAP="$SC_PRIV"
  local f
  for f in plan-manifest.env plan.tfplan plan.sha256 plan.txt plan-actions.tsv; do
    sc_snapshot_file "$PLAN_DIR/$f" "$SNAP/$f"
  done
  for f in before-inventory.tsv before-sections.tsv; do
    sc_snapshot_file "$SESSION/$f" "$SNAP/$f"
  done
  sc_snapshot_file "$ENV_DIR/.terraform.lock.hcl" "$SNAP/lock.hcl" optional || true
  sc_snapshot_file "$OPS/$SC_ENV/evidence-archived.env" "$SNAP/evidence-archived.env" optional || true

  local m="$SNAP/plan-manifest.env" msha
  msha="$(sc_sha256 "$m")"
  sc_info "manifest_sha256=$msha approved=$APPROVED_MANIFEST"
  [ "$msha" = "$APPROVED_MANIFEST" ] || sc_die "$SC_E_APPROVAL" "the plan manifest is not the one the human approved (it was edited, or the approved manifest checksum is wrong)"
  printf '::check:: plan-manifest-approved PASS\n'
  [ "$(sc_kv_get "$m" schema)" = "scholarchain-cleanup-plan/v1" ] || sc_die "$SC_E_REFUSED" "unsupported cleanup plan manifest"
  [ "$(sc_kv_get "$m" environment)" = "$SC_ENV" ] && [ "$(sc_kv_get "$m" mode)" = "$MODE" ] || sc_die "$SC_E_REFUSED" "the plan is for another environment or mode"
  P_COMMIT="$(sc_kv_get "$m" commit)"
  P_ACCOUNT="$(sc_kv_get "$m" account)"
  P_SHA="$(sc_kv_get "$m" plan_sha256)"
  P_LOCK="$(sc_kv_get "$m" lock_sha256)"
  P_INV="$(sc_kv_get "$m" before_inventory_sha256)"
  P_INV_EPOCH="$(sc_kv_get "$m" before_inventory_epoch)"
  [ "$(sc_sha256 "$SNAP/before-inventory.tsv")" = "$P_INV" ] || sc_die "$SC_E_APPROVAL" "the before inventory changed after the plan was made"
  [ "$(sc_sha256 "$SNAP/before-sections.tsv")" = "$(sc_kv_get "$m" before_sections_sha256)" ] || sc_die "$SC_E_APPROVAL" "the before sections changed after the plan was made"
  [ "$(sc_sha256 "$SNAP/plan.txt")" = "$(sc_kv_get "$m" plan_txt_sha256)" ] || sc_die "$SC_E_APPROVAL" "plan.txt changed after the plan was made"
  [ "$(sc_sha256 "$SNAP/plan-actions.tsv")" = "$(sc_kv_get "$m" plan_actions_sha256)" ] || sc_die "$SC_E_APPROVAL" "plan-actions.tsv changed after the plan was made"
  printf '::check:: plan-artifacts-match-manifest PASS\n'
  printf '%s' "$P_ACCOUNT" | grep -Eq '^[0-9]{12}$' || sc_die "$SC_E_REFUSED" "the plan manifest holds no account id"
  [ "$P_ACCOUNT" = "$S_ACCOUNT" ] || sc_die "$SC_E_REFUSED" "the session record names another account than the approved plan"
  S_ACCOUNT="$P_ACCOUNT"
}

gate_plan_file() { # checksum, git (all values from the private snapshot)
  sc_step gate-git
  sc_require_clean_tree
  [ "$(sc_git_sha)" = "$P_COMMIT" ] || sc_die "$SC_E_APPROVAL" "HEAD is not the commit the destroy plan was made from ($P_COMMIT); re-plan"
  printf '::check:: head-equals-plan-commit PASS\n'
  sc_step gate-checksum
  local actual recorded
  actual="$(sc_sha256 "$SNAP/plan.tfplan")"
  recorded="$(awk 'NR == 1 { print $1 }' "$SNAP/plan.sha256" 2>/dev/null || true)"
  sc_info "plan_sha256=$actual approved=$APPROVED"
  [ "$actual" = "$recorded" ] && [ "$actual" = "$P_SHA" ] || sc_die "$SC_E_APPROVAL" "the plan file no longer matches the recorded checksum"
  [ "$actual" = "$APPROVED" ] || sc_die "$SC_E_APPROVAL" "the plan checksum is not the one the human approved"
  printf '::check:: plan-checksum-approved PASS\n'
}

gate_zones() { # gate_zones <inventory file> <sections file>
  local unknown zones
  unknown="$(cl_unknown_sections "$2" mandatory | tr '\n' ' ')"
  [ -z "$unknown" ] || sc_die "$SC_E_REFUSED" "mandatory inventory section(s) UNKNOWN: $unknown(the inventory identity lacks read access; nothing may be deleted on an unknown state)"
  zones="$(cl_foreign_zones "$1")"
  if [ -n "$zones" ]; then
    printf '::fail:: hosted zone(s) not associated with the %s VPC (README R9):\n%s\n' "$SC_ENV" "$zones" >&2
    sc_die "$SC_E_REFUSED" "refusing: name each reviewed zone with --acknowledge-zone <id> to proceed"
  fi
  printf '::check:: hosted-zones-belong-to-environment PASS\n'
}

data_lake_buckets() { # names of the raw, curated and artifact buckets in the SNAPSHOT of the before inventory
  local kind id _d
  while IFS=$'\t' read -r kind id _d; do
    [ "$kind" = bucket ] || continue
    if printf '%s' "$id" | grep -Eq "^scholarchain-${SC_ENV}-(raw|[a-z0-9]+-curated|[a-z0-9]+-artifact)-[0-9]{12}$"; then
      printf '%s\n' "$id"
    fi
  done <"$SNAP/before-inventory.tsv"
}

# plan_destroyed_buckets: bucket names that the SNAPSHOT of the approved plan destroys, read from
# the rendered plan (an aws_s3_bucket resource "will be destroyed" and its `- bucket = "name"` line).
plan_destroyed_buckets() {
  # A line in column 0 ("Plan: ...", "Changes to Outputs:", a blank-free summary) ends the resource
  # blocks: a trailing outputs section with a key named bucket is never read as a bucket (review 03
  # nit).
  awk '
    /^[^[:space:]]/ { cur = 0; next }
    /^  # / {
      cur = 0
      l = $0
      sub(/^  # /, "", l)
      if (match(l, / will be destroyed$/)) {
        a = substr(l, 1, RSTART - 1)
        gsub(/\[[^]]*\]/, "", a)
        if (a ~ /(^|\.)aws_s3_bucket\.[A-Za-z0-9_-]+$/) cur = 1
      }
      next
    }
    cur && /^[[:space:]]+- bucket[[:space:]]*=[[:space:]]*"/ {
      v = $0
      sub(/^[^"]*"/, "", v)
      sub(/".*$/, "", v)
      print v
    }' "$SNAP/plan.txt"
}

# ---------------------------------------------------------------------------------------------
do_inventory() {
  sc_require_tools aws terraform timeout git
  sc_step identity
  sc_aws_identity
  local label="${LABEL:-before}"
  case "$label" in before | after) ;; *) sc_usage_error "--label is before or after" ;; esac
  if [ "$label" = before ]; then gate_no_running_work; fi
  if [ -z "$SESSION_ARG" ]; then
    SESSION="$OPS/$SC_ENV/cleanup-$(sc_utc_stamp)"
  else
    resolve_session
  fi
  if [ "$SC_DRY_RUN" = 1 ]; then
    cl_inventory "$SESSION" "$label" "$ENV_DIR"
    return 0
  fi
  if [ ! -f "$SESSION/session.env" ]; then
    mkdir -p "$SESSION"
    {
      printf 'schema=scholarchain-cleanup-session/v1\nenvironment=%s\naccount=%s\nregion=%s\n' "$SC_ENV" "$SC_ACCOUNT" "$SC_REGION"
      printf 'commit=%s\ncreated_utc=%s\ncreated_epoch=%s\n' "$(sc_git_sha)" "$(sc_utc_iso)" "$(date -u +%s)"
    } >"$SESSION/session.env"
  fi
  [ "$(sc_kv_get "$SESSION/session.env" account)" = "$SC_ACCOUNT" ] || sc_die "$SC_E_REFUSED" "the caller's account is not the session account"
  [ "$label" = after ] || [ ! -f "$SESSION/before-inventory.tsv" ] || sc_die "$SC_E_REFUSED" "$SESSION already has a before inventory: start a new session (the before listing is evidence)"
  cl_inventory "$SESSION" "$label" "$ENV_DIR"
  if [ "$label" = before ]; then
    printf 'inventory_sha256=%s\ninventory_epoch=%s\n' "$(sc_sha256 "$SESSION/before-inventory.tsv")" "$(date -u +%s)" >"$SESSION/before-inventory-meta.env"
  fi
  sc_step summary
  cut -f1 "$SESSION/$label-inventory.tsv" | sort | uniq -c | while read -r n k; do printf '::inventory:: %s %s\n' "$k" "$n"; done
  grep -E "^(bucket|zone|kms|neptune|snapshot|emr|ecr|secret)"$'\t' "$SESSION/$label-inventory.tsv" | while IFS=$'\t' read -r k i d; do printf '::inventory:: %s %s %s\n' "$k" "$i" "$d"; done
  local unknown
  unknown="$(cl_unknown_sections "$SESSION/$label-sections.tsv" | tr '\n' ' ')"
  [ -z "$unknown" ] || sc_warn "UNKNOWN sections (no read access, NOT empty): $unknown"
  local zones
  zones="$(cl_foreign_zones "$SESSION/$label-inventory.tsv")"
  [ -z "$zones" ] || sc_warn "hosted zone(s) not associated with the environment VPC (R9) - plan will refuse unless acknowledged:"$'\n'"$zones"
  sc_info "session_dir=$SESSION"
  sc_info "next: bash scripts/cleanup.sh plan --env $SC_ENV --mode session|full --session-dir $SESSION"
}

# gate_no_running_work (Phase 15 backlog 8e, review 01 M1 and minor 1): a session teardown while an
# EMR cluster is not terminated, or a pipeline execution is RUNNING, would destroy the network and
# roles under it and leave a billed cluster behind. Refuses (exit 3) and prints what the human must
# stop. It runs in BOTH modes, session and full (review 02 minor 2: a full teardown with a running
# cluster is the same hazard; ops-read and tf-cleanup hold the list actions in both). The pipeline
# runs TWO clusters one after the other (Phase 15 D-03 item 11): H (name <prefix>-pipeline-h, emr-7.x)
# and S (name <prefix>-pipeline-s, emr-spark-8.x); the prefix filter below matches both and the
# output names the one still up. It runs in `inventory` (ops-read: elasticmapreduce:ListClusters, states:ListExecutions) and in
# `apply` (tf-cleanup: both), NEVER in `plan`: tf-plan holds no states:ListExecutions, and a plan that
# failed on it would block every same-day teardown. FAIL CLOSED: a listing that cannot be read refuses;
# the only accepted error is an explicit StateMachineDoesNotExist from describe-state-machine (the
# stack is already destroyed). Read-only AWS calls.
gate_no_running_work() {
  sc_step gate-running-work
  local sm_arn="arn:aws:states:${SC_REGION}:${SC_ACCOUNT:-<account-id>}:stateMachine:scholarchain-${SC_ENV}-bounded-pipeline"
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print aws emr list-clusters --active --query "Clusters[?starts_with(Name,'scholarchain-${SC_ENV}-')].[Id,Status.State,Name]" --output text
    sc_dry_print aws stepfunctions list-executions --state-machine-arn "$sm_arn" --status-filter RUNNING --query 'executions[].name' --output text
    return 0
  fi
  local clusters executions problems="" err
  err="$(mktemp)"
  clusters="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws emr list-clusters --active \
    --query "Clusters[?starts_with(Name,'scholarchain-${SC_ENV}-')].[Id,Status.State,Name]" --output text </dev/null 2>"$err")" || {
    sc_warn "emr list-clusters: $(head -n 1 "$err" | cut -c1-160)"
    rm -f "$err"
    sc_die "$SC_E_REFUSED" "could not list the EMR clusters: no proof that none is running, so no session teardown"
  }
  if ! executions="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws stepfunctions list-executions --state-machine-arn "$sm_arn" \
    --status-filter RUNNING --query 'executions[].name' --output text </dev/null 2>"$err")"; then
    if grep -Eq 'StateMachineDoesNotExist|State Machine Does Not Exist' "$err"; then
      executions=""
      sc_info "the state machine $sm_arn does not exist: no pipeline execution can be running"
    else
      sc_warn "stepfunctions list-executions: $(head -n 1 "$err" | cut -c1-160)"
      rm -f "$err"
      sc_die "$SC_E_REFUSED" "could not list the pipeline executions of $sm_arn: no proof that none is RUNNING, so no session teardown"
    fi
  fi
  rm -f "$err"
  if [ -n "$(printf '%s' "$clusters" | tr -d '[:space:]')" ]; then
    problems+=$'\n'"  EMR clusters not terminated (id, state, name; -pipeline-h = Hadoop cluster, -pipeline-s = Spark cluster):"$'\n'"$(printf '%s\n' "$clusters" | sed 's/^/    /')"
    problems+=$'\n'"  stop with: aws emr terminate-clusters --cluster-ids <id>   (after SetTerminationProtection false if protected; the human does this)"
  fi
  if [ -n "$(printf '%s' "$executions" | tr -d '[:space:]')" ]; then
    problems+=$'\n'"  pipeline executions RUNNING (name):"$'\n'"$(printf '%s\n' "$executions" | tr '\t' '\n' | sed 's/^/    /')"
    problems+=$'\n'"  stop with: aws stepfunctions stop-execution --execution-arn <arn>   (the human decides; stopping leaves a cluster to terminate)"
  fi
  if [ -n "$problems" ]; then
    printf '::fail:: running work blocks a session teardown:%s\n' "$problems" >&2
    sc_die "$SC_E_REFUSED" "stop the running work above, wait until the clusters are TERMINATED, then take a new inventory"
  fi
  printf '::check:: no-running-emr-cluster-or-pipeline-execution PASS\n'
}

do_plan() {
  sc_require_tools aws terraform timeout git
  resolve_session
  sc_step gate-inventory
  [ -f "$SESSION/before-inventory.tsv" ] && [ -f "$SESSION/before-inventory-meta.env" ] || sc_die "$SC_E_REFUSED" "no before inventory in $SESSION: run 'inventory' first (the listing before deletion is required)"
  local epoch now
  epoch="$(sc_kv_get "$SESSION/before-inventory-meta.env" inventory_epoch)"
  now="$(date -u +%s)"
  [ $((now - epoch)) -le "$MAX_AGE_S" ] || sc_die "$SC_E_REFUSED" "the before inventory is older than ${MAX_AGE_S}s: take a new one"
  gate_zones "$SESSION/before-inventory.tsv" "$SESSION/before-sections.tsv"
  sc_step gate-git
  sc_require_clean_tree
  local commit
  commit="$(sc_git_sha)"
  sc_step identity
  sc_aws_identity
  if [ "$SC_DRY_RUN" != 1 ]; then
    [ "$SC_ACCOUNT" = "$S_ACCOUNT" ] || sc_die "$SC_E_REFUSED" "the caller's account is not the session account"
  fi
  sc_warn "reminder: a session teardown needs no EMR cluster and no RUNNING pipeline execution; 'inventory' and 'apply' check this (tf-plan cannot list executions) and refuse otherwise"
  local acct="$SC_ACCOUNT" boundary
  boundary="arn:aws:iam::${acct}:policy/scholarchain-${SC_ENV}-stack-boundary"
  local vfa=() vf vfp
  if [ ${#VAR_FILES[@]} -gt 0 ]; then
    for vf in "${VAR_FILES[@]}"; do
      vfp="$(sc_abs_path "$vf")"
      [ "$SC_DRY_RUN" = 1 ] || [ -f "$vfp" ] || sc_die "$SC_E_REFUSED" "var file not found: $vf"
      case "$vfp" in
        "$SC_ROOT"/*) git -C "$SC_ROOT" check-ignore -q "$vfp" || sc_die "$SC_E_REFUSED" "var file $vf is inside the repository and not git-ignored" ;;
      esac
      vfa+=("-var-file=$vfp")
    done
  fi
  PLAN_DIR="$SESSION/plan-$MODE"
  local plan_rel
  case "$OPS" in
    /* | [A-Za-z]:*) plan_rel="$PLAN_DIR/plan.tfplan" ;;
    *) plan_rel="../../../../$PLAN_DIR/plan.tfplan" ;;
  esac
  local targets=() m
  if [ "$MODE" = session ]; then
    for m in "${CL_SESSION_MODULES[@]}"; do targets+=("-target=$m"); done
  fi
  if [ "$SC_DRY_RUN" != 1 ]; then
    mkdir -p "$PLAN_DIR"
    sc_require_plain_dir "$(sc_ops_base)" "$PLAN_DIR" "destroy plan directory"
  fi

  sc_step init
  sc_backend_args
  sc_run "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" init -input=false -no-color -lockfile=readonly "${SC_BACKEND_ARGS[@]}"
  sc_step plan-destroy
  local vars=(-var "permissions_boundary_arn=$boundary" -var "image_tag=$commit")
  [ -z "${SCHOLARCHAIN_ALLOWED_ACCOUNT_ID:-}" ] || vars+=(-var "allowed_account_id=$SCHOLARCHAIN_ALLOWED_ACCOUNT_ID")
  local rc=0
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print terraform -chdir="$ENV_DIR" plan -destroy -input=false -no-color -lock-timeout=60s -detailed-exitcode \
      "-out=$plan_rel" ${targets[@]+"${targets[@]}"} "${vars[@]}" ${vfa[@]+"${vfa[@]}"}
    sc_info "dry-run: nothing is planned or written"
    return 0
  fi
  sc_run_logged "$SC_TF_TIMEOUT_S" "$PLAN_DIR/plan.log" \
    terraform -chdir="$ENV_DIR" plan -destroy -input=false -no-color -lock-timeout=60s -detailed-exitcode \
    "-out=$plan_rel" ${targets[@]+"${targets[@]}"} "${vars[@]}" ${vfa[@]+"${vfa[@]}"} || rc=$?
  case "$rc" in
    0 | 2) ;;
    124 | 137) sc_die "$SC_E_TIMEOUT" "terraform plan timed out (evidence: $PLAN_DIR/plan.log)" ;;
    *) sc_die "$SC_E_FAIL" "terraform plan -destroy failed with exit $rc (evidence: $PLAN_DIR/plan.log)" ;;
  esac
  [ -f "$PLAN_DIR/plan.tfplan" ] || sc_die "$SC_E_FAIL" "terraform did not write the plan file"
  sc_step show
  local text
  sc_capture text "" "$SC_TF_TIMEOUT_S" terraform -chdir="$ENV_DIR" show -no-color "$plan_rel"
  printf '%s\n' "$text" >"$PLAN_DIR/plan.txt"
  printf '%s\n' "$text" | awk '
    /^  # / { l = $0; sub(/^  # /, "", l)
      if (match(l, / will be destroyed$/)) { print "destroy\t" substr(l, 1, RSTART - 1) }
      else if (match(l, / will be created$/)) { print "create\t" substr(l, 1, RSTART - 1) }
      else if (match(l, / must be replaced$/)) { print "replace\t" substr(l, 1, RSTART - 1) }
      else if (match(l, / will be updated in-place$/)) { print "update\t" substr(l, 1, RSTART - 1) } }' >"$PLAN_DIR/plan-actions.tsv"
  sc_step gate-plan-content
  local act addr n_destroy=0 n_other=0 bad_data="" bad_scope=""
  while IFS=$'\t' read -r act addr; do
    [ -n "$act" ] || continue
    if [ "$act" = destroy ]; then n_destroy=$((n_destroy + 1)); else n_other=$((n_other + 1)); fi
    printf '::destroy:: %s %s\n' "$act" "$addr"
    local type
    type="$(printf '%s\n' "$addr" | sed -E 's/\[[^]]*\]//g' | sed -E -n 's/.*(^|\.)(aws_[a-z0-9_]+)\.[A-Za-z0-9_-]+( \(deposed object .*\))?$/\2/p')"
    if [ "$MODE" = session ] && printf '%s' "$type" | grep -Eq "^(${CL_DATA_TYPES})$"; then bad_data+="  $act $addr"$'\n'; fi
    case "$addr" in module.stack.*) ;; *) bad_scope+="  $act $addr"$'\n' ;; esac
  done <"$PLAN_DIR/plan-actions.tsv"
  sc_info "destroy plan: $n_destroy resource(s) to destroy, $n_other other action(s)"
  [ "$n_other" -eq 0 ] || sc_die "$SC_E_REFUSED" "a destroy plan must only destroy; see $PLAN_DIR/plan.txt"
  [ -z "$bad_data" ] || sc_die "$SC_E_REFUSED" "the session plan would destroy data-tier resources (they must stay; a full cleanup is a different mode):"$'\n'"$bad_data"
  [ -z "$bad_scope" ] || sc_die "$SC_E_REFUSED" "the plan reaches outside module.stack (never expected):"$'\n'"$bad_scope"
  local in_state
  in_state="$(grep -c "^state"$'\t' "$SESSION/before-inventory.tsv" || true)"
  [ "$MODE" != full ] || [ "$n_destroy" -ge "${in_state:-0}" ] || sc_warn "the full plan destroys $n_destroy of $in_state resources in state: read plan.txt for what stays"
  [ "$n_destroy" -gt 0 ] || sc_warn "nothing to destroy"
  # Phase 15 D-08 item 1: the final Neptune snapshot of a session teardown is not in the Terraform state, so no plan
  # of either mode destroys it. A SESSION teardown keeps it on purpose (the next session restores it); a FULL cleanup
  # lists it for deletion, and the human deletes it (the cleanup role holds rds:DeleteDBClusterSnapshot on
  # scholarchain-<env>- snapshots) once the instructor-approved evidence no longer needs the graph. Nothing here deletes it.
  sc_step snapshots
  local snaps snap_ids="" sid sdetail
  snaps="$(cl_final_snapshots "$SESSION/before-inventory.tsv")"
  while IFS=$'\t' read -r sid sdetail; do
    [ -n "$sid" ] || continue
    snap_ids+="${snap_ids:+,}$sid"
    if [ "$MODE" = session ]; then
      printf '::retained:: snapshot %s | kept by a session teardown, never deleted by it (%s); the next session restores it (Phase 15 D-08 item 1)\n' "$sid" "$sdetail"
    else
      printf '::delete-listed:: snapshot %s | NOT removed by this plan (it is not in the Terraform state); a human deletes it after the full cleanup with the cleanup role: aws rds delete-db-cluster-snapshot --db-cluster-snapshot-identifier %s\n' "$sid" "$sid"
    fi
  done <<<"$snaps"
  [ -n "$snap_ids" ] || sc_info "no final Neptune snapshot in the before inventory"
  sc_step manifest
  local lock_sha=absent plan_sha
  [ ! -f "$ENV_DIR/.terraform.lock.hcl" ] || lock_sha="$(sc_sha256 "$ENV_DIR/.terraform.lock.hcl")"
  plan_sha="$(sc_sha256 "$PLAN_DIR/plan.tfplan")"
  printf '%s  plan.tfplan\n' "$plan_sha" >"$PLAN_DIR/plan.sha256"
  {
    printf 'schema=scholarchain-cleanup-plan/v1\nenvironment=%s\nmode=%s\ncommit=%s\naccount=%s\n' "$SC_ENV" "$MODE" "$commit" "$acct"
    printf 'plan_sha256=%s\nlock_sha256=%s\nbefore_inventory_sha256=%s\n' "$plan_sha" "$lock_sha" "$(sc_sha256 "$SESSION/before-inventory.tsv")"
    printf 'before_inventory_epoch=%s\nbefore_sections_sha256=%s\n' "$epoch" "$(sc_sha256 "$SESSION/before-sections.tsv")"
    printf 'plan_txt_sha256=%s\nplan_actions_sha256=%s\n' "$(sc_sha256 "$PLAN_DIR/plan.txt")" "$(sc_sha256 "$PLAN_DIR/plan-actions.tsv")"
    printf 'destroy=%s\ntargets=%s\ncreated_utc=%s\n' "$n_destroy" "${targets[*]:-none}" "$(sc_utc_iso)"
    printf 'neptune_final_snapshots=%s\n' "${snap_ids:-none}"
  } >"$PLAN_DIR/plan-manifest.env"
  local msha
  msha="$(sc_sha256 "$PLAN_DIR/plan-manifest.env")"
  sc_info "plan_sha256=$plan_sha manifest_sha256=$msha"
  sc_info "READ $PLAN_DIR/plan.txt, then (the human, in an SSO session that assumes the cleanup role):"
  [ "$MODE" != full ] || sc_info "  bash scripts/cleanup.sh empty-buckets --env $SC_ENV --mode full --session-dir $SESSION --approved-checksum $plan_sha --approved-manifest-sha256 $msha --confirm EMPTY-BUCKETS-$SC_ENV-$acct"
  sc_info "  bash scripts/cleanup.sh apply --env $SC_ENV --mode $MODE --session-dir $SESSION --approved-checksum $plan_sha --approved-manifest-sha256 $msha --confirm DESTROY-${MODE^^}-$SC_ENV-$acct"
}

do_empty_buckets() {
  sc_require_tools aws timeout git
  require_terminal
  resolve_session
  snapshot_session
  gate_plan_file
  sc_step gate-inventory
  local now
  now="$(date -u +%s)"
  printf '%s' "$P_INV_EPOCH" | grep -Eq '^[0-9]{1,12}$' || sc_die "$SC_E_REFUSED" "the plan manifest records no before-inventory time"
  [ $((now - P_INV_EPOCH)) -le "$MAX_AGE_S" ] || sc_die "$SC_E_REFUSED" "the before inventory is older than ${MAX_AGE_S}s: take a new inventory and a new plan"
  printf '::check:: before-inventory-hash-and-age PASS\n'
  sc_step gate-evidence
  local marker="$OPS/$SC_ENV/evidence-archived.env" loc=""
  if [ -f "$SNAP/evidence-archived.env" ]; then loc="$(sc_kv_get "$SNAP/evidence-archived.env" archive_location)"; fi
  [ -n "$loc" ] || loc="$EVIDENCE_LOC"
  [ -n "$loc" ] || sc_die "$SC_E_REFUSED" "evidence is not recorded as archived: there is no $marker and no --evidence-archived LOCATION. Needed grading evidence is kept until the instructor approves its archive location."
  sc_safe_token "archive location" "$loc"
  sc_info "evidence archive location acknowledged: $loc"
  sc_step gate-token
  check_token "EMPTY-BUCKETS-${SC_ENV}-${S_ACCOUNT}"
  sc_step identity
  require_cleanup_role
  sc_step gate-buckets-in-plan
  # Every bucket to empty must be one the approved full plan destroys, and must belong to the
  # account of the plan. Anything else is refused before the first delete.
  local b found=0 in_plan
  in_plan="$(plan_destroyed_buckets)"
  while IFS= read -r b; do
    [ -n "$b" ] || continue
    [ "${b: -12}" = "$S_ACCOUNT" ] || sc_die "$SC_E_REFUSED" "bucket $b is outside the session account: refusing to empty anything"
    printf '%s\n' "$in_plan" | grep -Fxq -- "$b" || sc_die "$SC_E_REFUSED" "bucket $b is not destroyed by the approved full plan (no aws_s3_bucket destroy names it): refusing to empty anything"
  done < <(data_lake_buckets)
  printf '::check:: buckets-are-destroyed-by-the-approved-plan PASS\n'
  sc_step empty
  while IFS= read -r b; do
    [ -n "$b" ] || continue
    found=1
    sc_info "emptying bucket $b"
    if [ "$SC_DRY_RUN" = 1 ]; then
      sc_dry_print aws s3api list-object-versions --bucket "$b" --max-items 1000 --query '{Objects: Versions[].{Key: Key, VersionId: VersionId}, Quiet: `true`}' --output json
      sc_dry_print aws s3api delete-objects --bucket "$b" --delete '<batch of up to 1000 versions>'
      sc_dry_print aws s3api delete-objects --bucket "$b" --delete '<batch of up to 1000 delete markers>'
    else
      cl_empty_bucket "$b"
    fi
  done < <(data_lake_buckets)
  [ "$found" = 1 ] || sc_info "no data-lake bucket in the before inventory: nothing to empty"
  if [ "$SC_DRY_RUN" != 1 ]; then
    printf 'emptied_utc=%s\narchive_location=%s\nplan_sha256=%s\nmanifest_sha256=%s\n' "$(sc_utc_iso)" "$loc" "$P_SHA" "$APPROVED_MANIFEST" >"$SESSION/empty-buckets-record.env"
  fi
}

do_report_core() { # shared by apply and report
  sc_step after-inventory
  local rc=0 before="${BEFORE_FILE:-$SESSION/before-inventory.tsv}"
  cl_inventory "$SESSION" after "$ENV_DIR"
  if [ "$SC_DRY_RUN" = 1 ]; then return 0; fi
  sc_step diff
  cl_diff "$MODE" "$before" "$SESSION/after-inventory.tsv" "$SESSION/cleanup-report.txt" "$SESSION/after-sections.tsv"
  sc_info "REMOVED=$CL_N_REMOVED REMAINS=$CL_N_REMAINS UNEXPECTED=$CL_N_UNEXPECTED UNVERIFIED=$CL_N_UNVERIFIED (report: $SESSION/cleanup-report.txt)"
  sc_info "always remaining, not inventoried: the bootstrap state bucket and its $SC_ENV/ state objects; reports/, docs/ and .ops/"
  local unknown
  unknown="$(cl_unknown_sections "$SESSION/after-sections.tsv" | tr '\n' ' ')"
  if [ -n "$unknown" ]; then
    sc_warn "section(s) UNKNOWN after cleanup, so removal is unproven (UNVERIFIED, not REMOVED): $unknown"
    rc=1
  fi
  if [ "$CL_N_UNEXPECTED" -gt 0 ]; then
    printf '::fail:: %s UNEXPECTED leftover(s): see the ::diff:: UNEXPECTED lines\n' "$CL_N_UNEXPECTED" >&2
    rc=1
  fi
  if [ "$rc" -ne 0 ]; then exit "$SC_E_VERIFY"; fi
  sc_info "every remaining item is expected"
}

do_apply() {
  sc_require_tools aws terraform timeout git
  require_terminal
  resolve_session
  snapshot_session
  gate_plan_file
  sc_step gate-lockfile
  local lock_now=absent
  [ ! -f "$SNAP/lock.hcl" ] || lock_now="$(sc_sha256 "$SNAP/lock.hcl")"
  [ "$lock_now" = "$P_LOCK" ] || sc_die "$SC_E_APPROVAL" "$ENV_DIR/.terraform.lock.hcl changed since the plan"
  printf '::check:: lock-file-unchanged PASS\n'
  sc_step gate-inventory
  # The inventory hash was matched to the manifest in the snapshot; the zones are judged on the copy.
  printf '::check:: before-inventory-unchanged PASS\n'
  gate_zones "$SNAP/before-inventory.tsv" "$SNAP/before-sections.tsv"
  sc_step gate-token
  check_token "DESTROY-${MODE^^}-${SC_ENV}-${S_ACCOUNT}"
  sc_step identity
  require_cleanup_role
  gate_no_running_work
  if [ "$MODE" = full ]; then
    sc_step gate-buckets-empty
    local b
    while IFS= read -r b; do
      [ -n "$b" ] || continue
      if [ "$SC_DRY_RUN" = 1 ]; then
        sc_dry_print aws s3api list-object-versions --bucket "$b" --max-items 1 --query '[Versions[0].Key, DeleteMarkers[0].Key]' --output text
      elif cl_bucket_is_empty "$b"; then
        printf '::check:: bucket-empty %s PASS\n' "$b"
      else
        sc_die "$SC_E_REFUSED" "bucket $b is not empty (or unreadable): run 'empty-buckets' first (the buckets are force_destroy=false)"
      fi
    done < <(data_lake_buckets)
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
  sc_step apply-destroy-plan
  local rc=0 last
  last="$(sc_sha256 "$SNAP/plan.tfplan")"
  [ "$last" = "$APPROVED" ] || sc_die "$SC_E_APPROVAL" "the private plan copy changed before the apply"
  printf '::check:: apply-input-is-approved-copy PASS plan_sha256=%s\n' "$last"
  BEFORE_FILE="$SNAP/before-inventory.tsv"
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print terraform -chdir="$ENV_DIR" apply -input=false -no-color -lock-timeout=300s "$SNAP/plan.tfplan"
  else
    sc_run_logged "$SC_TF_TIMEOUT_S" "$PLAN_DIR/apply.log" terraform -chdir="$ENV_DIR" apply -input=false -no-color -lock-timeout=300s "$SNAP/plan.tfplan" || rc=$?
    {
      printf 'environment=%s\nmode=%s\ncommit=%s\nplan_sha256=%s\napplied_utc=%s\n' "$SC_ENV" "$MODE" "$P_COMMIT" "$P_SHA" "$(sc_utc_iso)"
      printf 'caller_arn=%s\nterraform_exit=%s\nmanifest_sha256=%s\n' "$SC_CALLER_ARN" "$rc" "$APPROVED_MANIFEST"
    } >"$PLAN_DIR/apply-record.env"
    if [ "$rc" -ne 0 ]; then
      sc_warn "terraform failed (exit $rc, evidence $PLAN_DIR/apply.log); the state may be partly destroyed. Taking the after inventory for the record."
      (do_report_core) || true
      case "$rc" in
        124 | 137) sc_die "$SC_E_TIMEOUT" "terraform apply timed out" ;;
        *) sc_die "$SC_E_FAIL" "terraform apply failed with exit $rc: re-plan, never re-run this plan" ;;
      esac
    fi
  fi
  do_report_core
}

do_report() {
  sc_require_tools aws terraform timeout git
  resolve_session
  [ -f "$SESSION/before-inventory.tsv" ] || [ "$SC_DRY_RUN" = 1 ] || sc_die "$SC_E_REFUSED" "no before inventory in $SESSION"
  sc_step identity
  sc_aws_identity
  do_report_core
}

case "$SUBCOMMAND" in
  inventory) do_inventory ;;
  plan) do_plan ;;
  empty-buckets) do_empty_buckets ;;
  apply) do_apply ;;
  report) do_report ;;
esac
