#!/usr/bin/env bash
# run-fixtures.sh -- fixture test of the operational scripts against STUB executables.
# Owner: infra-engineer (scripts/**). Needs no AWS account, no credentials, no network and no
# real terraform, aws, docker, sbt or git: stubs placed first on PATH answer every call and log
# it. The scripts run from a throw-away copy of themselves (a temporary "repository"), so the
# real checkout is never touched.
#
# USAGE
#   bash scripts/tests/run-fixtures.sh [--keep]
#
# 12c-2 sections I (rollback.sh), J (run-bounded-pipeline.sh) and K (cleanup.sh and its library)
# prove: every dry-run makes zero cloud calls; every gate refuses before any mutating call (wrong
# checksum, wrong or missing typed token, staging, dirty tree, changed commit, changed lock file,
# changed inventory, no terminal, no archived evidence, scale above 5 instances, cost above USD 5);
# the only AWS write of the pipeline is one start-execution; a session destroy plan that reaches the
# data tier is refused; the diff flags an unexpected leftover (exit 5) and explains each remaining
# item. The real apply and the bucket-emptying CLI step need a terminal and are NOT run here; the
# emptying function itself is exercised directly against the stub.
#
# WHAT IT PROVES
#   - every script has --help and passes bash -n;
#   - every --dry-run run makes NO call to terraform, aws, docker, sbt or curl (the stub log is
#     empty of them), prints the commands it would run and writes no file;
#   - plan.sh: refuses staging (real), refuses a dirty tree, never calls apply, passes the boundary
#     ARN and the Git SHA, writes the checksum, counts and the stateful and IAM summaries;
#   - deploy.sh apply: every gate (checksum, commit, dirty tree, lock file, stateful action, plan
#     directory, terminal) refuses before terraform runs, and a real apply without a terminal is
#     refused;
#   - deploy.sh verify: makes only read-only AWS calls, no terraform call, writes the release
#     record and deployment report without the account id, fails on bad image, alarms, no tasks;
#   - package.sh: tags the image by Git SHA, passes the ECR password on stdin only, never
#     overwrites an existing tag, records checksums;
#   - smoke-test.sh: the bearer key appears nowhere (output, stub argument log, files).
#
# 12c-R1 (review 02) sections D2, K2 and K3 prove: an approval artifact swapped after the private
# copy is not consumed; an edited manifest (stateful count, dirty flag, inventory time) is refused by
# its approved checksum; symbolic links on the artifact paths are refused (these cases are reported
# as SKIPPED on a platform that cannot create symbolic links); empty-buckets checks the inventory
# hash and age, the plan's bucket list and the account; an unreadable after-section gives
# UNVERIFIED lines and exit 5.
#
# 12c-2b (phase-12 D-03) section J2 proves: --param validation and substitution (narrow character
# set, no shadowing of a built-in, no duplicate, no credential), the approved scale must equal the
# deployed maximum in prepare and in start, the committed pipeline input template builds valid JSON
# once its parameters are given, and under MSYS the input path is converted with cygpath -w and any
# failure stops before start-execution (stub uname and cygpath; the suite answers uname -s as Linux
# on every host). K2 also covers a trailing outputs section that must not be read as a destroyed bucket.
#
# ENVIRONMENT VARIABLES: none required. SHELLCHECK_BIN overrides the shellcheck command.
# SHELLCHECK_OPTIONAL=1 lets the suite skip the shellcheck case; without it a missing shellcheck FAILS.
# EXIT CODES: 0 all cases passed, 1 at least one case failed.

# shellcheck disable=SC2034
# (the A_* argument arrays are read through a nameref)
set -Eeuo pipefail

KEEP=0
[ "${1:-}" = "--keep" ] && KEEP=1

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPTS="$(cd "$HERE/.." && pwd)"
T="$(mktemp -d)"
if [ "$KEEP" = 0 ]; then
  trap 'rm -rf "$T"' EXIT
else
  echo "keeping $T"
fi

PASS=0
FAIL=0
FAILED_NAMES=""

ok() {
  PASS=$((PASS + 1))
  printf 'PASS %s\n' "$1"
}
bad() {
  FAIL=$((FAIL + 1))
  FAILED_NAMES+="$1"$'\n'
  printf 'FAIL %s :: %s\n' "$1" "${2:-}"
}

# ---------------------------------------------------------------------------------------------
# Stub directory and a temporary repository.
# ---------------------------------------------------------------------------------------------
STUBS="$T/stubs"
mkdir -p "$STUBS"
# The stub files carry a .sh suffix in the repository (so .gitattributes keeps them LF); the
# copies on PATH are named after the tool they replace.
for f in "$HERE"/stubs/*.sh; do
  name="$(basename "$f" .sh)"
  cp "$f" "$STUBS/$name"
  chmod +x "$STUBS/$name"
done

R="$T/repo"
mkdir -p "$R/scripts/lib" "$R/infra/terraform/environments/dev" "$R/infra/terraform/environments/staging" "$R/.claude/hooks"
for s in plan.sh deploy.sh package.sh smoke-test.sh rollback.sh run-bounded-pipeline.sh cleanup.sh run-experiment.sh archive-evidence.sh check.sh collect-scaling-evidence.sh; do
  cp "$SCRIPTS/$s" "$R/scripts/$s"
done
cp "$SCRIPTS/pipeline-input-template.json" "$R/scripts/pipeline-input-template.json"
cp "$SCRIPTS/spark-settings-template.json" "$R/scripts/spark-settings-template.json"
cp "$SCRIPTS/../infra/terraform/modules/emr/files/er-step.sh" "$R/er-step.sh"
cp "$SCRIPTS/lib/common.sh" "$R/scripts/lib/common.sh"
cp "$SCRIPTS/lib/cleanup-lib.sh" "$R/scripts/lib/cleanup-lib.sh"
cp "$SCRIPTS/lib/fixture-load-lib.sh" "$R/scripts/lib/fixture-load-lib.sh"
printf 'provider lock\n' >"$R/infra/terraform/environments/dev/.terraform.lock.hcl"
printf 'provider lock\n' >"$R/infra/terraform/environments/staging/.terraform.lock.hcl"
cat >"$R/.claude/hooks/verify-tests-ran.sh" <<'EOF'
#!/usr/bin/env bash
exit "${STUB_CHECK_RC:-0}"
EOF

export STUB_LOG="$T/stub.log"
export STUB_STATE_DIR="$T/state"
mkdir -p "$STUB_STATE_DIR"
export STUB_TOKEN="smokekey01~Ab3dEfGh1jKlMnOpQrStUvWxYz0123456789_-QQ"
export STUB_GIT_SHA="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
export STUB_IMAGE_TAG="$STUB_GIT_SHA"
export PATH="$STUBS:$PATH"
# The input path of the pipeline start depends on the kernel name (MSYS gets cygpath -w): the suite
# answers "Linux" on every host, and the Windows cases below set STUB_UNAME themselves.
export STUB_UNAME=Linux
# The stubbed suite polls at once; the scripts refuse an interval under 5 seconds without this.
export SCHOLARCHAIN_TEST_FAST_POLL=1
unset AWS_PROFILE SCHOLARCHAIN_OPS_DIR SCHOLARCHAIN_ALLOWED_ACCOUNT_ID SCHOLARCHAIN_BOUNDARY_ARN || true

OUT="$T/out"
mkdir -p "$OUT"

reset_verify() {
  reset_state
  export STUB_ECR_EXISTS=1
}

reset_state() {
  : >"$STUB_LOG"
  rm -rf "${STUB_STATE_DIR:?}"
  mkdir -p "$STUB_STATE_DIR"
  unset STUB_GIT_DIRTY STUB_PLAN_VARIANT STUB_IAM_MISSING STUB_ALARMS STUB_DESIRED STUB_EMBEDDER_DESIRED STUB_EMBEDDER_RUNNING STUB_TD_WRONG_IMAGE \
    STUB_ECR_EXISTS STUB_S3_EXISTS_SHA STUB_CHECK_RC STUB_ABSTAIN STUB_APPLY_FAIL STUB_GIT_SHA_OVERRIDE \
    STUB_FAIL STUB_PKG_MANIFEST STUB_STATE_SESSION_AFTER STUB_STATE_EMPTY STUB_DESTROY_VARIANT STUB_ZONES STUB_VPCS_NONE \
    STUB_KMS_STATE STUB_KMS_DELETION STUB_LOGGROUPS STUB_NEPTUNE STUB_SNAPSHOTS STUB_EMR STUB_SECRETS STUB_BUCKETS_EMPTY STUB_EMR_STATE STUB_EMR_GATE STUB_SFN_RUNNING STUB_SFN_LIST_FAIL STUB_SFN_GONE \
    STUB_DELETE_ERRORS STUB_SFN_STATUS STUB_START_FAIL STUB_ECR_REPO STUB_GIT_HOOK STUB_LOADER_RUNNING STUB_RUNTASK_FAIL STUB_LOADER_STATUS STUB_EXIT_RUN STUB_EXIT_GRAPH STUB_EXIT_VECTOR STUB_EXIT_ENQUEUE STUB_EXIT_COUNT STUB_LISTED_KEYS STUB_S3_CP_FILE STUB_SM_NONE STUB_SM_UNKNOWN STUB_SM_TWO STUB_SM_KNOWN STUB_SM_NORENDER STUB_VALIDATE_FAIL STUB_VALIDATE_RC STUB_GIT_UNTRACKED STUB_GIT_MODIFIED STUB_GIT_UNTRACKED_MATCH STUB_GIT_MODIFIED_MATCH STUB_AWS_HOOK STUB_GIT_IGNORED STUB_GRAPH_NODE STUB_GRAPH_NEIGHBORS STUB_GRAPH_NEIGHBORS_STATUS STUB_GRAPH_PAGED STUB_GRAPH_ENDLESS SCHOLARCHAIN_SMOKE_NODE_ID SCHOLARCHAIN_SMOKE_WINDOW SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS || true
  export STUB_GIT_SHA="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
}

# run <name> <expected-rc> <command...>: runs inside the temporary repository.
LAST_OUT=""
run() {
  local name="$1" want="$2"
  shift 2
  LAST_OUT="$OUT/$name.log"
  local rc=0
  (cd "$R" && "$@") >"$LAST_OUT" 2>&1 || rc=$?
  if [ "$rc" -eq "$want" ]; then
    ok "$name (exit $rc)"
  else
    bad "$name" "expected exit $want, got $rc; see $LAST_OUT"
    sed 's/^/    | /' "$LAST_OUT" | tail -n 15
  fi
}

has() { # has <name> <regex> [file]
  local f="${3:-$LAST_OUT}"
  if grep -Eq -- "$2" "$f"; then ok "$1"; else bad "$1" "pattern '$2' not found in $f"; fi
}
hasnt() { # hasnt <name> <regex> [file]
  local f="${3:-$LAST_OUT}"
  if grep -Eq -- "$2" "$f"; then bad "$1" "pattern '$2' unexpectedly found in $f"; else ok "$1"; fi
}
no_tool_calls() { # no_tool_calls <name>
  if grep -Eq '^(terraform|aws|docker|sbt|curl) ' "$STUB_LOG"; then
    bad "$1" "a tool was called: $(grep -E '^(terraform|aws|docker|sbt|curl) ' "$STUB_LOG" | head -n 3 | tr '\n' ';')"
  else
    ok "$1"
  fi
}
no_terraform_apply() { # no_terraform_apply <name>
  if grep -Eq '^terraform .*(^| )(apply|destroy|import|taint|state)( |$)' "$STUB_LOG"; then
    bad "$1" "terraform apply or another mutating subcommand was called"
  else
    ok "$1"
  fi
}

SHA="$STUB_GIT_SHA"
PLAN_OPS="$R/.ops/dev"

ms() { # ms <dir relative to the repository>: sha256 of its plan-manifest.env (the approved manifest checksum)
  sha256sum "$R/$1/plan-manifest.env" | awk '{print $1}'
}
mk_symlink() { # mk_symlink <target> <link>: 0 only when a real symbolic link was made (else the case is skipped)
  rm -rf "$2"
  MSYS=winsymlinks:nativestrict ln -s "$1" "$2" 2>/dev/null || return 1
  [ -L "$2" ] || {
    rm -rf "$2"
    return 1
  }
}
skip_ok() { ok "$1 (SKIPPED: this platform cannot create symbolic links)"; }

echo "== A. syntax, help, line endings"
for s in plan deploy package smoke-test rollback run-bounded-pipeline cleanup run-experiment archive-evidence check collect-scaling-evidence; do
  if bash -n "$SCRIPTS/$s.sh"; then ok "bash -n $s.sh"; else bad "bash -n $s.sh"; fi
  reset_state
  run "help-$s" 0 bash "scripts/$s.sh" --help
  has "help-$s-usage" '^USAGE$'
  no_tool_calls "help-$s-no-calls"
done
if bash -n "$SCRIPTS/lib/common.sh" && bash -n "$SCRIPTS/lib/cleanup-lib.sh" && bash -n "$SCRIPTS/lib/fixture-load-lib.sh" && bash -n "$HERE/run-fixtures.sh"; then ok "bash -n lib and fixture"; else bad "bash -n lib and fixture"; fi
if grep -q $'\r' "$SCRIPTS"/*.sh "$SCRIPTS"/lib/*.sh "$HERE"/run-fixtures.sh "$HERE"/stubs/* 2>/dev/null; then bad "LF line endings" "a CR byte was found"; else ok "LF line endings (no CR in scripts, lib, tests, stubs)"; fi

echo "== B. plan.sh dry-run"
reset_state
run plan-dry-dev 0 bash scripts/plan.sh --dry-run
has "plan-dry-dev-markers" '::step:: plan'
has "plan-dry-dev-boundary-var" 'permissions_boundary_arn=arn:aws:iam::.*account-id.*:policy/scholarchain-dev-stack-boundary'
has "plan-dry-dev-image-tag-var" "image_tag=$SHA"
has "plan-dry-dev-detailed-exitcode" '::dry-run:: terraform .*plan .*-detailed-exitcode'
hasnt "plan-dry-dev-no-apply-command" '::dry-run:: .*(apply|destroy)'
has "plan-dry-dev-result" '::result:: OK script=plan.sh dry_run=1'
no_tool_calls "plan-dry-dev-no-calls"
[ ! -e "$R/.ops" ] && ok "plan-dry-dev-writes-nothing" || bad "plan-dry-dev-writes-nothing" ".ops exists"
reset_state
run plan-dry-staging 0 bash scripts/plan.sh --dry-run --env staging
no_tool_calls "plan-dry-staging-no-calls"
reset_state
run plan-real-staging-refused 3 bash scripts/plan.sh --env staging
no_tool_calls "plan-real-staging-no-calls"
reset_state
run plan-bad-env 2 bash scripts/plan.sh --env prod
run plan-bad-arg 2 bash scripts/plan.sh --apply
# Phase 15 D-03: one allowlisted variable may be set on the command line (the S2 plan turns Container Insights on).
reset_state
run plan-set-var-container-insights-dry-run 0 bash scripts/plan.sh --dry-run --set-var container_insights=true
has "plan-set-var-passes-the-variable" '::dry-run:: terraform .*plan .*-var container_insights=true'
hasnt "plan-set-var-no-apply-command" '::dry-run:: .*(apply|destroy)'
no_tool_calls "plan-set-var-dry-run-no-calls"
run plan-set-var-services-evaluation-dry-run 0 bash scripts/plan.sh --dry-run --set-var services_evaluation_enabled=true
has "plan-set-var-services-evaluation-passed" '::dry-run:: terraform .*plan .*-var services_evaluation_enabled=true'
run plan-set-var-services-evaluation-bad-value-refused 2 bash scripts/plan.sh --dry-run --set-var services_evaluation_enabled=yes
run plan-set-var-other-name-refused 2 bash scripts/plan.sh --dry-run --set-var neptune_max_ncu=16
run plan-set-var-bad-value-refused 2 bash scripts/plan.sh --dry-run --set-var container_insights=maybe
run plan-set-var-destroy-flag-refused 2 bash scripts/plan.sh --dry-run --set-var -destroy
run plan-set-var-needs-a-value 2 bash scripts/plan.sh --dry-run --set-var

echo "== C. plan.sh real run against stubs"
reset_state
STUB_GIT_DIRTY=1 run plan-dirty-refused 3 bash scripts/plan.sh
no_tool_calls "plan-dirty-refused-no-terraform" || true
reset_state
STUB_IAM_MISSING=1 run plan-boundary-missing 3 bash scripts/plan.sh
has "plan-boundary-missing-hint" 'apply bootstrap/ first'
reset_state
run plan-real 0 bash scripts/plan.sh
PLAN_DIR="$(cd "$R" && echo ".ops/dev/$(cat .ops/dev/LATEST)")"
for f in plan.tfplan plan.sha256 plan.log plan.txt plan-actions.tsv plan-summary.txt plan-manifest.env; do
  [ -s "$R/$PLAN_DIR/$f" ] && ok "plan-file-$f" || bad "plan-file-$f" "missing or empty"
done
want_sha="$(sha256sum "$R/$PLAN_DIR/plan.tfplan" | awk '{print $1}')"
[ "$(awk '{print $1}' "$R/$PLAN_DIR/plan.sha256")" = "$want_sha" ] && ok "plan-checksum-matches" || bad "plan-checksum-matches"
has "plan-summary-counts" 'add=3 change=1 destroy=0' "$R/$PLAN_DIR/plan-summary.txt"
has "plan-summary-iam" 'iam_changes=1' "$R/$PLAN_DIR/plan-summary.txt"
has "plan-summary-iam-line" 'create module.stack.module.iam.aws_iam_role.api' "$R/$PLAN_DIR/plan-summary.txt"
has "plan-summary-stateful" 'stateful_actions=2 stateful_destroy_or_replace=0' "$R/$PLAN_DIR/plan-summary.txt"
has "plan-summary-cost" 'high_cost_resources_in_plan=1' "$R/$PLAN_DIR/plan-summary.txt"
has "plan-summary-sensitive" 'security_sensitive_changes=1' "$R/$PLAN_DIR/plan-summary.txt"
has "plan-manifest-commit" "^commit=$SHA\$" "$R/$PLAN_DIR/plan-manifest.env"
has "plan-manifest-dirty-false" '^dirty=false$' "$R/$PLAN_DIR/plan-manifest.env"
has "plan-manifest-account" '^account=111122223333$' "$R/$PLAN_DIR/plan-manifest.env"
has "plan-prints-account-region" 'target account=111122223333 region=us-east-1'
has "plan-prints-plan-output-live" 'Plan: 3 to add, 1 to change, 0 to destroy\.'
has "plan-stub-plan-flags" 'plan -input=false -no-color -lock-timeout=60s -detailed-exitcode -out=\.\./\.\./\.\./\.\./.ops/dev/' "$STUB_LOG"
has "plan-stub-boundary-var" 'permissions_boundary_arn=arn:aws:iam::111122223333:policy/scholarchain-dev-stack-boundary' "$STUB_LOG"
has "plan-stub-init-lockfile-readonly" 'init -input=false -no-color -lockfile=readonly' "$STUB_LOG"
no_terraform_apply "plan-real-never-applies"
# infra-a12: the state machine definitions of the plan are validated by the service (read-only) before the plan can be approved.
# infra-a12 (review 08): the DEFAULT stub plan is a session create plan: the real definition is unknown until apply, and the
# stack output pipeline_definition_render (placeholder inputs, same module code) is what the service validates.
has "plan-definition-render-valid" '::check:: state-machine-definition-valid PASS pipeline_definition_render \(placeholder inputs\)'
has "plan-definition-render-covers-the-unknown-real-one" 'definition #1 is not known until apply: covered by the validated placeholder render'
has "plan-definition-manifest-render" '^definition_render_validated=true$' "$R/$PLAN_DIR/plan-manifest.env"
has "plan-definition-manifest-unknown" '^definition_check_unknown_1=true$' "$R/$PLAN_DIR/plan-manifest.env"
has "plan-definition-summary-line" '^definition_check=PASS render_validated=1 real_definitions=1 real_validated=0 real_unknown_until_apply=1$' "$R/$PLAN_DIR/plan-summary.txt"
has "plan-definition-call-is-the-read-only-validate" '^aws stepfunctions validate-state-machine-definition --definition file://.* --type STANDARD --region us-east-1' "$STUB_LOG"
if grep -Eq 'create-state-machine|update-state-machine' "$STUB_LOG"; then bad "plan-definition-no-state-machine-write"; else ok "plan-definition-no-state-machine-write"; fi
reset_state
STUB_SM_KNOWN=1 run plan-definition-known-and-render 0 bash scripts/plan.sh
has "plan-definition-known-valid" '::check:: state-machine-definition-valid PASS definition=1'
has "plan-definition-known-manifest" '^definitions_validated=1$' "$R/.ops/dev/$(cat "$R/.ops/dev/LATEST")/plan-manifest.env"
has "plan-definition-known-summary" '^definition_check=PASS render_validated=1 real_definitions=1 real_validated=1 real_unknown_until_apply=0$' "$R/.ops/dev/$(cat "$R/.ops/dev/LATEST")/plan-summary.txt"
[ "$(grep -c '^aws stepfunctions validate' "$STUB_LOG")" = 2 ] && ok "plan-definition-known-two-calls" || bad "plan-definition-known-two-calls"
reset_state
STUB_VALIDATE_FAIL=1 run plan-definition-refused-by-the-service 3 bash scripts/plan.sh
has "plan-definition-refused-message" 'the service refuses the state machine definition \(pipeline_definition_render'
has "plan-definition-refused-diagnostic" "Field 'TimeoutSeconds' is not supported"
hasnt "plan-definition-refused-prints-no-approval-hint" '::step:: approval-hint'
reset_state
STUB_FAIL=stepfunctions run plan-definition-validate-call-denied 1 bash scripts/plan.sh
has "plan-definition-denied-names-the-permission" 'states:ValidateStateMachineDefinition'
reset_state
STUB_VALIDATE_RC=124 run plan-definition-validate-timeout-is-exit-6 6 bash scripts/plan.sh
has "plan-definition-validate-timeout-message" 'validate-state-machine-definition timed out'
reset_state
STUB_SM_NORENDER=1 run plan-definition-unknown-and-no-render-refused 3 bash scripts/plan.sh
has "plan-definition-no-render-message" 'has no validated pipeline_definition_render output: it cannot be validated, so this plan is refused'
hasnt "plan-definition-no-render-no-approval-hint" '::step:: approval-hint'
reset_state
STUB_SM_NORENDER=1 run plan-definition-unknown-no-render-skip-accepted 0 bash scripts/plan.sh --skip-definition-check
has "plan-definition-skip-summary-line" '^definition_check=SKIPPED' "$R/.ops/dev/$(cat "$R/.ops/dev/LATEST")/plan-summary.txt"
reset_state
STUB_SM_NONE=1 STUB_SM_NORENDER=1 run plan-definition-none-in-plan 0 bash scripts/plan.sh
has "plan-definition-none-counted" 'state machine definitions in the plan: 0, validated by the service: 0, unknown until apply: 0, placeholder render validated: 0'
hasnt "plan-definition-none-no-validate-call" '^aws stepfunctions validate' "$STUB_LOG"
reset_state
STUB_SM_TWO=1 run plan-definition-two-and-a-deleted-one 0 bash scripts/plan.sh
has "plan-definition-two-validated" 'state machine definitions in the plan: 2, validated by the service: 2, unknown until apply: 0, placeholder render validated: 1'
[ "$(grep -c '^aws stepfunctions validate' "$STUB_LOG")" = 3 ] && ok "plan-definition-two-calls-plus-render" || bad "plan-definition-two-calls-plus-render"
reset_state
run plan-definition-check-skipped 0 bash scripts/plan.sh --skip-definition-check
has "plan-definition-skip-warning" 'NOT validated by the service'
hasnt "plan-definition-skip-no-validate-call" '^aws stepfunctions validate' "$STUB_LOG"
SK_DIR=".ops/dev/$(cat "$R/.ops/dev/LATEST")"
has "plan-definition-skip-in-manifest" '^definition_check=skipped$' "$R/$SK_DIR/plan-manifest.env"
reset_state
run plan-definition-dry-run 0 bash scripts/plan.sh --dry-run
has "plan-definition-dry-run-prints-the-call" '::dry-run:: aws stepfunctions validate-state-machine-definition'
no_tool_calls "plan-definition-dry-run-no-calls"
reset_state
STUB_GIT_DIRTY=1 run plan-allow-dirty 0 bash scripts/plan.sh --allow-dirty
DIRTY_DIR=".ops/dev/$(cat "$R/.ops/dev/LATEST")"
has "plan-allow-dirty-manifest" '^dirty=true$' "$R/$DIRTY_DIR/plan-manifest.env"
reset_state
STUB_PLAN_VARIANT=stateful-destroy run plan-stateful-destroy 0 bash scripts/plan.sh
SD_DIR=".ops/dev/$(cat "$R/.ops/dev/LATEST")"
has "plan-stateful-flagged" 'stateful_destroy_or_replace=1' "$R/$SD_DIR/plan-manifest.env"
has "plan-stateful-warning" 'destroys or replaces 1 stateful resource'
has "plan-stateful-summary-line" 'replace module.stack.module.dynamodb.aws_dynamodb_table.durable_unprotected' "$R/$SD_DIR/plan-summary.txt"
reset_state
STUB_PLAN_VARIANT=none run plan-no-changes 0 bash scripts/plan.sh
NC_DIR=".ops/dev/$(cat "$R/.ops/dev/LATEST")"
has "plan-no-changes-counts" 'add=0 change=0 destroy=0' "$R/$NC_DIR/plan-summary.txt"
printf 'alarm_emails = ["x@example.invalid"]\n' >"$R/vars.tfvars"
reset_state
STUB_GIT_IGNORED=0 run plan-var-file-not-ignored 3 bash scripts/plan.sh --var-file "$R/vars.tfvars"
has "plan-var-file-not-ignored-message" 'not git-ignored'
reset_state
STUB_GIT_IGNORED=1 run plan-var-file-ignored 0 bash scripts/plan.sh --var-file "$R/vars.tfvars"
has "plan-var-file-passed" 'plan .*-var-file=.*vars\.tfvars' "$STUB_LOG"
hasnt "plan-var-file-content-never-printed" 'x@example\.invalid'

echo "== D. deploy.sh apply gates"
# Make a clean, approvable plan again (the latest pointer may point at a variant).
reset_state
run plan-for-apply 0 bash scripts/plan.sh
GOOD_DIR=".ops/dev/$(cat "$R/.ops/dev/LATEST")"
GOOD_SHA="$(sha256sum "$R/$GOOD_DIR/plan.tfplan" | awk '{print $1}')"
GOOD_MS="$(ms "$GOOD_DIR")"
reset_state
run apply-missing-checksum 2 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR"
run apply-bad-checksum-format 2 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum abc
run apply-missing-manifest-checksum 2 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA"
has "apply-missing-manifest-checksum-message" 'approved-manifest-sha256'
run apply-bad-manifest-checksum-format 2 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 abc
run apply-no-subcommand 2 bash scripts/deploy.sh
run apply-unknown-subcommand 2 bash scripts/deploy.sh destroy
reset_state
run apply-dry-run-ok 0 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
has "apply-dry-run-prints-saved-plan-apply" '::dry-run:: terraform -chdir=infra/terraform/environments/dev apply -input=false -no-color -lock-timeout=300s /.*/plan\.tfplan'
hasnt "apply-dry-run-applies-the-private-copy-not-the-original" '::dry-run:: terraform .*apply .*.ops'
hasnt "apply-dry-run-no-auto-approve" 'auto-approve'
has "apply-dry-run-gates" '::check:: plan-checksum-approved PASS'
has "apply-dry-run-manifest-gate" '::check:: plan-manifest-approved PASS'
has "apply-dry-run-last-hash-of-the-copy" "::check:: apply-input-is-approved-copy PASS plan_sha256=$GOOD_SHA"
no_tool_calls "apply-dry-run-no-calls"
reset_state
run apply-wrong-checksum 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$(printf '0%.0s' $(seq 1 64))" --approved-manifest-sha256 "$GOOD_MS"
has "apply-wrong-checksum-message" 'not the one the human approved'
no_tool_calls "apply-wrong-checksum-no-calls"
reset_state
STUB_GIT_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" run apply-commit-changed 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
reset_state
STUB_GIT_DIRTY=1 run apply-dirty-tree 3 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
reset_state
run apply-dirty-plan 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$DIRTY_DIR" --approved-checksum "$(sha256sum "$R/$DIRTY_DIR/plan.tfplan" | awk '{print $1}')" --approved-manifest-sha256 "$(ms "$DIRTY_DIR")"
reset_state
SD_SHA="$(sha256sum "$R/$SD_DIR/plan.tfplan" | awk '{print $1}')"
SD_MS="$(ms "$SD_DIR")"
run apply-stateful-needs-flag 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$SD_DIR" --approved-checksum "$SD_SHA" --approved-manifest-sha256 "$SD_MS"
run apply-stateful-with-flag 0 bash scripts/deploy.sh apply --dry-run --accept-stateful-actions --plan-dir "$SD_DIR" --approved-checksum "$SD_SHA" --approved-manifest-sha256 "$SD_MS"
has "apply-stateful-accepted-warning" 'stateful destroy or replace ACCEPTED'
reset_state
run apply-plan-dir-outside-ops 3 bash scripts/deploy.sh apply --dry-run --plan-dir /tmp/elsewhere --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
run apply-plan-dir-dotdot 3 bash scripts/deploy.sh apply --dry-run --plan-dir ".ops/dev/../dev/x" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
reset_state
# Tamper with the plan file: the recorded checksum no longer matches.
cp "$R/$GOOD_DIR/plan.tfplan" "$T/plan.bak"
printf 'tampered\n' >>"$R/$GOOD_DIR/plan.tfplan"
run apply-tampered-plan 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
cp "$T/plan.bak" "$R/$GOOD_DIR/plan.tfplan"
# Lock file changed after the plan.
printf 'changed\n' >>"$R/infra/terraform/environments/dev/.terraform.lock.hcl"
run apply-lock-changed 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
printf 'provider lock\n' >"$R/infra/terraform/environments/dev/.terraform.lock.hcl"
reset_state
run apply-staging-dry-run-no-plan 3 bash scripts/deploy.sh apply --dry-run --env staging --plan-dir .ops/staging/x --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
reset_state
run apply-real-no-terminal 3 bash scripts/deploy.sh apply --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
has "apply-real-no-terminal-message" 'foreground terminal'
has "apply-real-no-terminal-says-speed-bump" 'NOT proof of a human'
no_tool_calls "apply-real-no-terminal-no-calls"
run apply-real-staging-refused 3 bash scripts/deploy.sh apply --env staging --plan-dir .ops/staging/x --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"

echo "== D2. deploy.sh apply: one private snapshot, approved manifest, no symbolic links (review 02, M2)"
# (1) The manifest drives the dirty, stateful and commit gates, so it is approved by hash. Editing
#     stateful_destroy_or_replace (or dirty) after the human approved cannot skip the gate.
cp "$R/$SD_DIR/plan-manifest.env" "$T/sd-manifest.bak"
sed -i 's/^stateful_destroy_or_replace=.*/stateful_destroy_or_replace=0/' "$R/$SD_DIR/plan-manifest.env"
reset_state
run apply-edited-stateful-count-refused 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$SD_DIR" --approved-checksum "$SD_SHA" --approved-manifest-sha256 "$SD_MS"
has "apply-edited-stateful-count-message" 'manifest is not the one the human approved'
hasnt "apply-edited-stateful-count-did-not-reach-the-stateful-gate" 'stateful-actions-accepted PASS'
no_tool_calls "apply-edited-stateful-count-no-calls"
cp "$T/sd-manifest.bak" "$R/$SD_DIR/plan-manifest.env"
cp "$R/$DIRTY_DIR/plan-manifest.env" "$T/dirty-manifest.bak"
sed -i 's/^dirty=true$/dirty=false/' "$R/$DIRTY_DIR/plan-manifest.env"
reset_state
run apply-edited-dirty-flag-refused 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$DIRTY_DIR" --approved-checksum "$(sha256sum "$R/$DIRTY_DIR/plan.tfplan" | awk '{print $1}')" --approved-manifest-sha256 "$(sha256sum "$T/dirty-manifest.bak" | awk '{print $1}')"
has "apply-edited-dirty-flag-message" 'manifest is not the one the human approved'
cp "$T/dirty-manifest.bak" "$R/$DIRTY_DIR/plan-manifest.env"
# (2) A plan file or manifest swapped AFTER the snapshot is not consumed: the git stub runs a hook
#     at the clean-tree check, which comes after the copy.
cp "$R/$GOOD_DIR/plan.tfplan" "$T/good-plan.bak"
cp "$R/$GOOD_DIR/plan-manifest.env" "$T/good-manifest.bak"
cat >"$T/hook-swap.sh" <<EOF
printf 'swapped\n' >"$R/$GOOD_DIR/plan.tfplan"
printf 'stateful_destroy_or_replace=9\n' >>"$R/$GOOD_DIR/plan-manifest.env"
EOF
reset_state
STUB_GIT_HOOK="$T/hook-swap.sh" run apply-swapped-after-snapshot-not-consumed 0 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
has "apply-swapped-after-snapshot-applies-the-approved-bytes" "::check:: apply-input-is-approved-copy PASS plan_sha256=$GOOD_SHA"
[ "$(sha256sum "$R/$GOOD_DIR/plan.tfplan" | awk '{print $1}')" != "$GOOD_SHA" ] && ok "apply-swap-really-happened-on-disk" || bad "apply-swap-really-happened-on-disk" "the hook did not change the original"
# The swapped original is refused by the NEXT run (checksum and manifest no longer match).
reset_state
run apply-swapped-original-refused-next-run 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
cp "$T/good-plan.bak" "$R/$GOOD_DIR/plan.tfplan"
cp "$T/good-manifest.bak" "$R/$GOOD_DIR/plan-manifest.env"
# (3) Symbolic links on the plan path are refused.
if mk_symlink "$(basename "$GOOD_DIR")" "$R/.ops/dev/linkplan"; then
  reset_state
  run apply-symlinked-plan-dir-refused 3 bash scripts/deploy.sh apply --dry-run --plan-dir .ops/dev/linkplan --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
  has "apply-symlinked-plan-dir-message" 'symbolic link'
  rm -rf "$R/.ops/dev/linkplan"
else
  skip_ok "apply-symlinked-plan-dir-refused"
fi
if mk_symlink "$T/plan.bak" "$R/$GOOD_DIR/plan.tfplan.link" && mv "$R/$GOOD_DIR/plan.tfplan" "$T/plan.moved" && mv "$R/$GOOD_DIR/plan.tfplan.link" "$R/$GOOD_DIR/plan.tfplan"; then
  reset_state
  run apply-symlinked-plan-file-refused 3 bash scripts/deploy.sh apply --dry-run --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA" --approved-manifest-sha256 "$GOOD_MS"
  has "apply-symlinked-plan-file-message" 'symbolic link'
  rm -f "$R/$GOOD_DIR/plan.tfplan"
  mv "$T/plan.moved" "$R/$GOOD_DIR/plan.tfplan"
else
  skip_ok "apply-symlinked-plan-file-refused"
fi
[ "$(sha256sum "$R/$GOOD_DIR/plan.tfplan" | awk '{print $1}')" = "$GOOD_SHA" ] && ok "apply-fixture-plan-restored" || bad "apply-fixture-plan-restored"

echo "== E. deploy.sh verify"
mkdir -p "$PLAN_OPS"
(cd "$R" && terraform output -json contract_outputs >"$PLAN_OPS/outputs.json")
reset_verify
run verify-dry-run 0 bash scripts/deploy.sh verify --dry-run --plan-dir "$GOOD_DIR"
has "verify-dry-run-would-write" 'would write reports/releases/dev-aaaaaaaaaaaa'
no_tool_calls "verify-dry-run-no-calls"
[ ! -e "$R/reports" ] && ok "verify-dry-run-writes-nothing" || bad "verify-dry-run-writes-nothing"
reset_verify
run verify-ok 0 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR"
has "verify-ok-checks" '::check:: ecr-image-digest PASS'
has "verify-ok-taskdef-image" '::check:: api-taskdef-image PASS'
has "verify-ok-digest" '::check:: worker-running-task-digest PASS'
REL="$(ls "$R"/reports/releases/dev-aaaaaaaaaaaa-*.json 2>/dev/null || echo /nonexistent)"
REP="$(ls "$R"/reports/deployments/dev-aaaaaaaaaaaa-*.md 2>/dev/null || echo /nonexistent)"
has "verify-release-record-digest" '"image_digest": "sha256:0123456789abcdef' "$REL"
has "verify-release-record-commit" "\"commit\": \"$SHA\"" "$REL"
has "verify-release-record-taskdef" '"api": "scholarchain-dev-bounded-api:7"' "$REL"
# Phase 15 D-03 (infra-b1 request): the embedder (min 0, scales from zero) is verified; desired 0 and running 0 is stable.
has "verify-ok-embedder-zero-is-stable" '::check:: embedder-ecs-desired-running PASS'
has "verify-ok-embedder-taskdef-image" '::check:: embedder-taskdef-image PASS'
has "verify-release-record-embedder-taskdef" '"embedder": "scholarchain-dev-bounded-embedder:7"' "$REL"
rm -rf "$R/reports"
reset_verify
STUB_EMBEDDER_DESIRED=1 run verify-embedder-scaled-out-passes 0 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR"
has "verify-embedder-scaled-out-checks-digest" '::check:: embedder-running-task-digest PASS'
rm -rf "$R/reports"
reset_verify
STUB_EMBEDDER_DESIRED=0 STUB_EMBEDDER_RUNNING=1 run verify-embedder-running-at-desired-zero-fails 5 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR"
has "verify-embedder-running-at-desired-zero-check" '::check:: embedder-ecs-desired-running FAIL'
rm -rf "$R/reports"
reset_verify
cp "$PLAN_OPS/outputs.json" "$T/outputs-with-embedder.bak"
sed -i '/"embedder_service_name"/d' "$PLAN_OPS/outputs.json"
run verify-outputs-without-embedder-refused 3 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR"
has "verify-outputs-without-embedder-message" 'lacks .*embedder_service_name'
cp "$T/outputs-with-embedder.bak" "$PLAN_OPS/outputs.json"
rm -rf "$R/reports"
reset_verify
hasnt "verify-release-no-account-id" '111122223333' "$REL"
hasnt "verify-report-no-account-id" '111122223333' "$REP"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|ecr describe-images|ecs wait services-stable|ecs describe-services|ecs describe-task-definition|ecs list-tasks|ecs describe-tasks|cloudwatch describe-alarms)'; then
  bad "verify-only-read-only-aws-calls" "$(grep -E '^aws ' "$STUB_LOG" | grep -Ev '^aws (sts|ecr describe|ecs (wait|describe|list)|cloudwatch describe)' | head -n 3)"
else
  ok "verify-only-read-only-aws-calls"
fi
if grep -Eq '^(terraform|docker|sbt|curl) ' "$STUB_LOG"; then bad "verify-no-terraform-or-other-tools"; else ok "verify-no-terraform-or-other-tools"; fi
rm -rf "$R/reports"
reset_verify
STUB_ALARMS="scholarchain-dev-bounded-api-5xx" run verify-alarm 5 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR"
has "verify-alarm-check" '::check:: cloudwatch-alarms FAIL'
[ -z "$(ls "$R"/reports/releases 2>/dev/null)" ] && ok "verify-alarm-no-release-record" || bad "verify-alarm-no-release-record"
[ -n "$(ls "$R"/reports/deployments/*.md 2>/dev/null)" ] && ok "verify-alarm-report-written" || bad "verify-alarm-report-written"
has "verify-alarm-report-says-fail" '^- status: FAIL' "$(ls "$R"/reports/deployments/*.md 2>/dev/null | head -n 1 || echo /nonexistent)"
rm -rf "$R/reports"
reset_verify
STUB_ALARMS="scholarchain-dev-bounded-api-5xx" run verify-alarm-allowed 0 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR" --allow-alarms
rm -rf "$R/reports"
reset_verify
STUB_TD_WRONG_IMAGE=1 run verify-wrong-image 5 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR"
has "verify-wrong-image-check" '::check:: api-taskdef-image FAIL'
rm -rf "$R/reports"
reset_verify
STUB_DESIRED=0 run verify-zero-tasks 5 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR"
rm -rf "$R/reports"
reset_verify
STUB_DESIRED=0 run verify-zero-tasks-allowed 0 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR" --allow-zero-tasks
rm -rf "$R/reports"
reset_verify
run verify-missing-outputs 3 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR" --outputs-file .ops/dev/none.json
run verify-with-checksum-arg 2 bash scripts/deploy.sh verify --plan-dir "$GOOD_DIR" --approved-checksum "$GOOD_SHA"

echo "== F. package.sh"
reset_state
run package-dry-run 0 bash scripts/package.sh --dry-run
has "package-dry-run-sbt" '::dry-run:: sbt -batch packageJobs'
has "package-dry-run-image-tag" "::dry-run:: docker push .*:$SHA"
has "package-dry-run-login-stdin" '--password-stdin'
no_tool_calls "package-dry-run-no-calls"
reset_state
STUB_GIT_DIRTY=1 run package-dirty-refused 3 bash scripts/package.sh --dry-run
reset_state
run package-staging-refused 3 bash scripts/package.sh --env staging
reset_state
STUB_CHECK_RC=1 run package-check-gate-refused 3 bash scripts/package.sh
reset_state
run package-missing-outputs 3 bash scripts/package.sh --outputs-file .ops/dev/none.json
reset_state
run package-real 0 bash scripts/package.sh
has "package-real-docker-push-sha" "^docker push 111122223333\.dkr\.ecr\.us-east-1\.amazonaws\.com/scholarchain-dev-services:$SHA\$" "$STUB_LOG"
has "package-real-docker-tag" "^docker tag scholarchain-services:local .*:$SHA\$" "$STUB_LOG"
has "package-real-login-password-on-stdin" '^docker login stdin-bytes=[1-9]' "$STUB_LOG"
hasnt "package-real-password-not-in-arguments" 'STUB-ECR-PASSWORD' "$STUB_LOG"
hasnt "package-real-password-not-in-output" 'STUB-ECR-PASSWORD'
has "package-real-jar-upload" "^aws s3 cp .*jars/$SHA/scholarchain-hadoop-0\.1\.0\.jar" "$STUB_LOG"
PK="$R/.ops/dev/package-aaaaaaaaaaaa"
has "package-manifest-digest" '^image_digest=sha256:0123' "$PK/package-manifest.env"
[ "$(wc -l <"$PK/SHA256SUMS")" -eq 3 ] && ok "package-sha256sums-three-jars" || bad "package-sha256sums-three-jars"
reset_state
STUB_ECR_EXISTS=1 run package-existing-tag-not-pushed 0 bash scripts/package.sh --only image
if grep -Eq '^docker (push|tag) ' "$STUB_LOG"; then bad "package-existing-tag-not-pushed-calls" "pushed over an existing immutable tag"; else ok "package-existing-tag-not-pushed-calls"; fi
reset_state
STUB_S3_EXISTS_SHA="0000" run package-jar-key-immutable 3 bash scripts/package.sh --only jars
has "package-jar-key-immutable-message" 'different sha256'
reset_state
STUB_CHECK_RC=1 run package-skip-check-gate 0 bash scripts/package.sh --only jars --skip-check-gate

echo "== G. smoke-test.sh"
reset_state
run smoke-dry-run 0 bash scripts/smoke-test.sh --dry-run
has "smoke-dry-run-redacted" 'Bearer <redacted>'
has "smoke-dry-run-secret-id-only" 'secretsmanager get-secret-value --secret-id'
hasnt "smoke-dry-run-no-token" "$STUB_TOKEN"
has "smoke-dry-run-tunnel" 'ssm start-session'
no_tool_calls "smoke-dry-run-no-calls"
reset_state
run smoke-staging-refused 3 bash scripts/smoke-test.sh --env staging
reset_state
run smoke-missing-question 3 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID=scholarchain/dev/smoke-key bash scripts/smoke-test.sh
reset_state
run smoke-xtrace-refused 3 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID=x SCHOLARCHAIN_SMOKE_QUESTION=q bash -x scripts/smoke-test.sh
reset_state
run smoke-bad-question 3 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID=scholarchain/dev/smoke-key 'SCHOLARCHAIN_SMOKE_QUESTION=say "hi"' bash scripts/smoke-test.sh
reset_state
run smoke-real 0 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID=scholarchain/dev/smoke-key 'SCHOLARCHAIN_SMOKE_QUESTION=Who are the frequent coauthors of Ada Example?' bash scripts/smoke-test.sh
for c in healthz readyz auth-required metrics-not-routed query-answered claim-evidence idempotent-replay idempotency-conflict missing-idempotency-key; do
  has "smoke-check-$c" "::check:: $c PASS"
done
hasnt "smoke-token-not-in-output" "$STUB_TOKEN"
hasnt "smoke-token-not-in-stub-argument-log" "$STUB_TOKEN" "$STUB_LOG"
hasnt "smoke-key-id-not-in-stub-argument-log" 'smokekey01' "$STUB_LOG"
has "smoke-curl-got-key-on-stdin" 'curl-config auth=1 idempotency_key_present=1' "$STUB_LOG"
hasnt "smoke-no-bearer-in-curl-arguments" '^curl .*(Bearer|Authorization|Idempotency-Key)' "$STUB_LOG"
has "smoke-curl-uses-config-stdin" '^curl .*--config - ' "$STUB_LOG"
if grep -rIlF "smokekey01" "$T" >/dev/null 2>&1; then
  bad "smoke-token-not-on-disk" "found in: $(grep -rIlF smokekey01 "$T" | head -n 3 | tr '\n' ' ')"
else
  ok "smoke-token-not-on-disk (no file under the temporary repository holds the key)"
fi
SM="$(ls "$R"/.ops/dev/smoke-aaaaaaaaaaaa-*.txt 2>/dev/null || echo /nonexistent)"
has "smoke-evidence-file-failures-zero" '^failures=0$' "$SM"
reset_state
run smoke-abstained 5 env STUB_ABSTAIN=1 SCHOLARCHAIN_SMOKE_KEY_SECRET_ID=scholarchain/dev/smoke-key 'SCHOLARCHAIN_SMOKE_QUESTION=Who is X?' bash scripts/smoke-test.sh
has "smoke-abstained-check" '::check:: query-answered FAIL'

echo "== G2. smoke-test.sh optional graph checks (phase-14 D-08 item 2)"
GNODE="scr:v2:b6536582f8c652cbe9010d0c377fbdc6"
GKEY="scholarchain/dev/smoke-key"
GQ="SCHOLARCHAIN_SMOKE_QUESTION=Who are the frequent coauthors of Ada Example?"
reset_state
run smoke-graph-skipped-when-unset 0 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" bash scripts/smoke-test.sh
hasnt "smoke-graph-skipped-no-node-check" '::check:: graph-'
hasnt "smoke-graph-skipped-no-graph-call" '/v1/graph/' "$STUB_LOG"
reset_state
run smoke-graph-pass-2020-2021 0 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-node-pass" '::check:: graph-node PASS'
has "smoke-graph-neighbors-pass" '::check:: graph-neighbors PASS status=200 window=2020-2021 count=3'
has "smoke-graph-neighbor-ids-recorded" 'neighborIds=scr:v2:0{31}1,scr:v2:0{31}2,scr:v2:0{31}3$'
hasnt "smoke-graph-neighbor-names-not-printed" 'Name [0-9]|Alma'
has "smoke-graph-path-encoded" 'curl .*--url http://127.0.0.1:18080/v1/graph/nodes/scr%3Av2%3Ab6536582f8c652cbe9010d0c377fbdc6$' "$STUB_LOG"
has "smoke-graph-neighbors-window-in-url" 'neighbors\?window=2020-2021' "$STUB_LOG"
hasnt "smoke-graph-token-not-in-output" "$STUB_TOKEN"
hasnt "smoke-graph-token-not-in-argv" "$STUB_TOKEN|smokekey01|Bearer" "$STUB_LOG"
SMG="$(ls "$R"/.ops/dev/smoke-aaaaaaaaaaaa-*.txt 2>/dev/null | tail -n 1 || echo /nonexistent)"
has "smoke-graph-evidence-has-checks" 'graph-neighbors PASS .*count=3' "$SMG"
has "smoke-graph-evidence-failures-zero" '^failures=0$' "$SMG"
hasnt "smoke-graph-evidence-no-key" "$STUB_TOKEN|Name [0-9]|Alma" "$SMG"
reset_state
run smoke-graph-pass-2022-2023 0 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2022-2023 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-neighbors-pass-2022" '::check:: graph-neighbors PASS status=200 window=2022-2023 count=3'
reset_state
STUB_GRAPH_PAGED=1 run smoke-graph-paged-pass 0 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-paged-two-pages" '::check:: graph-neighbors PASS .*count=3 pages=2'
has "smoke-graph-cursor-encoded" 'cursor=c%2Fnext%3D' "$STUB_LOG"
reset_state
STUB_GRAPH_ENDLESS=1 run smoke-graph-endless-pages-fail 5 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-endless-bounded" '::check:: graph-neighbors FAIL more than 5 pages'
if [ "$(grep -c 'neighbors?window' "$STUB_LOG")" -eq 5 ]; then ok "smoke-graph-endless-stops-at-five-calls"; else bad "smoke-graph-endless-stops-at-five-calls" "calls: $(grep -c 'neighbors?window' "$STUB_LOG")"; fi
reset_state
run smoke-graph-count-mismatch 5 env STUB_GRAPH_NEIGHBORS=2 SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-count-mismatch-fail" '::check:: graph-neighbors FAIL .*count=2 expected=3'
has "smoke-graph-count-mismatch-node-still-pass" '::check:: graph-node PASS'
has "smoke-graph-mismatch-query-unaffected" '::check:: query-answered PASS'
reset_state
run smoke-graph-node-404 5 env STUB_GRAPH_NODE=404 SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-node-404-fail" '::check:: graph-node FAIL status=404'
reset_state
run smoke-graph-node-422 5 env STUB_GRAPH_NODE=422 SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-node-422-fail" '::check:: graph-node FAIL status=422'
reset_state
run smoke-graph-node-wrong-id 5 env STUB_GRAPH_NODE=wrong SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-node-wrong-id-fail" '::check:: graph-node FAIL .*not the requested id'
reset_state
run smoke-graph-neighbors-404 5 env STUB_GRAPH_NEIGHBORS_STATUS=404 SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-neighbors-404-fail" '::check:: graph-neighbors FAIL status=404'
reset_state
run smoke-graph-neighbors-422 5 env STUB_GRAPH_NEIGHBORS_STATUS=422 SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-neighbors-422-fail" '::check:: graph-neighbors FAIL status=422'
reset_state
run smoke-graph-abstained-still-fails 5 env STUB_ABSTAIN=1 SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-abstained-query-fail" '::check:: query-answered FAIL'
has "smoke-graph-abstained-graph-pass" '::check:: graph-neighbors PASS'
for badnode in "scr:v2:B6536582F8C652CBE9010D0C377FBDC6" "scr:v2:b6536582" "scr:v1:b6536582f8c652cbe9010d0c377fbdc6" 'scr:v2:b6536582f8c652cbe9010d0c377fbdc6/../x' 'scr:v2:b6536582f8c652cbe9010d0c377fbdc6?x=1'; do
  reset_state
  run "smoke-graph-bad-node-refused-${#badnode}-$RANDOM" 3 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" "SCHOLARCHAIN_SMOKE_NODE_ID=$badnode" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
  has "smoke-graph-bad-node-message-${#badnode}" 'SCHOLARCHAIN_SMOKE_NODE_ID must match'
  no_tool_calls "smoke-graph-bad-node-no-calls-${#badnode}"
done
for badwin in 2020 20-21 2021-2020 "2020-2021;x" 2020_2021; do
  reset_state
  run "smoke-graph-bad-window-refused-${#badwin}-$RANDOM" 3 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" "SCHOLARCHAIN_SMOKE_WINDOW=$badwin" SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
  has "smoke-graph-bad-window-message-${#badwin}" 'SCHOLARCHAIN_SMOKE_WINDOW must'
  no_tool_calls "smoke-graph-bad-window-no-calls-${#badwin}"
done
for badcount in 0 -1 abc 3.5 "" 10000; do
  reset_state
  run "smoke-graph-bad-count-refused-${badcount:-empty}" 3 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 "SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=$badcount" bash scripts/smoke-test.sh
  has "smoke-graph-bad-count-message-${badcount:-empty}" 'SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS must|SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS is required'
  no_tool_calls "smoke-graph-bad-count-no-calls-${badcount:-empty}"
done
reset_state
run smoke-graph-missing-window-refused 3 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID="$GKEY" "$GQ" SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh
has "smoke-graph-missing-window-message" 'SCHOLARCHAIN_SMOKE_WINDOW is required'
reset_state
run smoke-graph-dry-run 0 env SCHOLARCHAIN_SMOKE_NODE_ID="$GNODE" SCHOLARCHAIN_SMOKE_WINDOW=2020-2021 SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS=3 bash scripts/smoke-test.sh --dry-run
has "smoke-graph-dry-run-node-call" '\[graph-node\] curl .*--url http://127.0.0.1:18080/v1/graph/nodes/scr%3Av2%3Ab6536582f8c652cbe9010d0c377fbdc6 '
has "smoke-graph-dry-run-neighbors-call" '\[graph-neighbors\] curl .*neighbors\\?[?]window=2020-2021'
has "smoke-graph-dry-run-redacted" 'graph-node.*Bearer <redacted>'
no_tool_calls "smoke-graph-dry-run-no-calls"
reset_state
run smoke-graph-dry-run-unset 0 bash scripts/smoke-test.sh --dry-run
hasnt "smoke-graph-dry-run-unset-no-graph-calls" '\[graph-'
has "smoke-graph-dry-run-unset-says-skipped" 'graph checks skipped'
reset_state
run smoke-graph-dry-run-bad-node 3 env SCHOLARCHAIN_SMOKE_NODE_ID=nonsense bash scripts/smoke-test.sh --dry-run

echo "== I. rollback.sh"
TAG_OLD="cccccccccccccccccccccccccccccccccccccccc"
ECR_DIGEST="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
mkrel() { # mkrel <reports-dir> <stamp> <tag> <digest-hex> [rolled-back-from-tag]
  mkdir -p "$R/$1/releases"
  {
    printf '{\n  "schema": "scholarchain-release/v1",\n  "environment": "dev",\n  "region": "us-east-1",\n'
    printf '  "commit": "%s",\n  "image_tag": "%s",\n  "image_repository": "scholarchain-dev-services",\n' "$3" "$3"
    printf '  "image_digest": "sha256:%s",\n' "$4"
    printf '  "task_definitions": { "api": "a:1", "worker": "w:1" },\n'
    if [ -n "${5:-}" ]; then printf '  "rolled_back_from_tag": "%s",\n' "$5"; fi
    printf '  "plan_sha256": "x",\n  "verified_utc": "2026-11-01T10:00:00Z"\n}\n'
  } >"$R/$1/releases/dev-${3:0:12}-$2.json"
}
OTHER_DIGEST="$(printf 'f%.0s' $(seq 1 64))"
rm -rf "$R/rb-good" "$R/rb-bad" "$R/rb-one" "$R/rb-loop" "$R/rb-empty"
mkrel rb-good 20261101T100000Z "$TAG_OLD" "$ECR_DIGEST"
mkrel rb-good 20261102T100000Z "$SHA" "$OTHER_DIGEST"
mkrel rb-bad 20261101T100000Z "$TAG_OLD" "$OTHER_DIGEST"
mkrel rb-bad 20261102T100000Z "$SHA" "$OTHER_DIGEST"
mkrel rb-one 20261102T100000Z "$SHA" "$OTHER_DIGEST"
mkrel rb-loop 20261101T100000Z "$TAG_OLD" "$ECR_DIGEST"
mkrel rb-loop 20261102T100000Z "$SHA" "$OTHER_DIGEST"
mkrel rb-loop 20261103T100000Z "$TAG_OLD" "$ECR_DIGEST" "$SHA"
mkdir -p "$R/rb-empty"
reset_state
run rollback-list 0 bash scripts/rollback.sh list --reports-dir rb-good
has "rollback-list-target" "rolling back TO   image_tag=$TAG_OLD"
has "rollback-list-from" "rolling back FROM image_tag=$SHA"
no_tool_calls "rollback-list-no-cloud-calls"
reset_state
run rollback-no-subcommand 2 bash scripts/rollback.sh
run rollback-no-apply-here 2 bash scripts/rollback.sh apply
reset_state
run rollback-no-records 3 bash scripts/rollback.sh list --reports-dir rb-empty
has "rollback-no-records-message" 'no known-good revision'
run rollback-only-one-tag 3 bash scripts/rollback.sh list --reports-dir rb-one
has "rollback-only-one-tag-message" 'no earlier known-good release'
run rollback-skips-tag-already-rolled-back-from 3 bash scripts/rollback.sh list --reports-dir rb-loop
reset_state
run rollback-staging-real-refused 3 bash scripts/rollback.sh plan --env staging --reports-dir rb-good
no_tool_calls "rollback-staging-real-no-calls"
reset_state
run rollback-dry-run 0 bash scripts/rollback.sh plan --reports-dir rb-good --dry-run
has "rollback-dry-run-explicit-tag" "image_tag=$TAG_OLD"
has "rollback-dry-run-ecr-check" '::dry-run:: aws ecr describe-images .*imageTag='"$TAG_OLD"
hasnt "rollback-dry-run-no-update-service" 'update-service'
no_tool_calls "rollback-dry-run-no-calls"
[ ! -e "$R/.ops/dev/LATEST.rollback" ] && ok "rollback-dry-run-writes-nothing" || bad "rollback-dry-run-writes-nothing"
reset_state
STUB_GIT_DIRTY=1 run rollback-dirty-refused 3 bash scripts/rollback.sh plan --reports-dir rb-good --dry-run
no_tool_calls "rollback-dirty-no-calls"
reset_state
STUB_ECR_EXISTS=1 run rollback-digest-changed 3 bash scripts/rollback.sh plan --reports-dir rb-bad
has "rollback-digest-changed-message" 'differs from the recorded known-good digest'
if grep -Eq '^terraform .* plan ' "$STUB_LOG"; then bad "rollback-digest-changed-no-plan" "terraform plan ran"; else ok "rollback-digest-changed-no-plan"; fi
reset_state
run rollback-image-gone 3 bash scripts/rollback.sh plan --reports-dir rb-good
has "rollback-image-gone-message" 'no longer exists'
reset_state
STUB_ECR_EXISTS=1 run rollback-plan-real 0 bash scripts/rollback.sh plan --reports-dir rb-good
RB_DIR=".ops/dev/$(cat "$R/.ops/dev/LATEST")"
has "rollback-manifest-purpose" '^purpose=rollback$' "$R/$RB_DIR/plan-manifest.env"
has "rollback-manifest-image-tag" "^image_tag=$TAG_OLD\$" "$R/$RB_DIR/plan-manifest.env"
has "rollback-manifest-commit-is-head" "^commit=$SHA\$" "$R/$RB_DIR/plan-manifest.env"
has "rollback-manifest-from-tag" "^rollback_from_tag=$SHA\$" "$R/$RB_DIR/plan-manifest.env"
has "rollback-manifest-expected-digest" "^rollback_expected_digest=sha256:$ECR_DIGEST\$" "$R/$RB_DIR/plan-manifest.env"
has "rollback-plan-var-image-tag" "plan .*image_tag=$TAG_OLD" "$STUB_LOG"
has "rollback-prints-apply-command" 'deploy\.sh apply --env dev --plan-dir '
has "rollback-prints-both-approval-checksums" 'approved-checksum [0-9a-f]{64} --approved-manifest-sha256 [0-9a-f]{64}'
has "rollback-plan-dir-comes-from-plan-sh-output" "rollback plan directory: $RB_DIR "
no_terraform_apply "rollback-never-applies"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|iam get-policy|ecr describe-images|stepfunctions validate-state-machine-definition)'; then
  bad "rollback-only-read-only-aws-calls" "$(grep -E '^aws ' "$STUB_LOG" | grep -Ev '^aws (sts|iam get-policy|ecr describe-images|stepfunctions validate-state-machine-definition)' | head -n 3)"
else
  ok "rollback-only-read-only-aws-calls"
fi
RB_SHA="$(sha256sum "$R/$RB_DIR/plan.tfplan" | awk '{print $1}')"
reset_state
run rollback-plan-passes-deploy-gates 0 bash scripts/deploy.sh apply --dry-run --plan-dir "$RB_DIR" --approved-checksum "$RB_SHA" --approved-manifest-sha256 "$(ms "$RB_DIR")"
has "rollback-apply-uses-same-checksum-gate" '::check:: plan-checksum-approved PASS'
reset_state
run rollback-apply-wrong-checksum 4 bash scripts/deploy.sh apply --dry-run --plan-dir "$RB_DIR" --approved-checksum "$(printf '0%.0s' $(seq 1 64))" --approved-manifest-sha256 "$(ms "$RB_DIR")"
reset_verify
STUB_IMAGE_TAG="$TAG_OLD" run rollback-verify-ok 0 bash scripts/deploy.sh verify --plan-dir "$RB_DIR"
has "rollback-verify-digest-check" '::check:: rollback-digest-matches PASS'
RB_REL="$(ls "$R"/reports/releases/dev-aaaaaaaaaaaa-*.json 2>/dev/null | head -n 1 || echo /nonexistent)"
has "rollback-release-record-image" "\"image_tag\": \"$TAG_OLD\"" "$RB_REL"
has "rollback-release-record-from" "\"rolled_back_from_tag\": \"$SHA\"" "$RB_REL"
rm -rf "$R/reports"
cp "$R/$RB_DIR/plan-manifest.env" "$T/rb-manifest.bak"
sed -i "s/^rollback_expected_digest=.*/rollback_expected_digest=sha256:$OTHER_DIGEST/" "$R/$RB_DIR/plan-manifest.env"
reset_verify
STUB_IMAGE_TAG="$TAG_OLD" run rollback-verify-digest-mismatch 5 bash scripts/deploy.sh verify --plan-dir "$RB_DIR"
has "rollback-verify-digest-mismatch-check" '::check:: rollback-digest-matches FAIL'
cp "$T/rb-manifest.bak" "$R/$RB_DIR/plan-manifest.env"
rm -rf "$R/reports"
reset_state
run plan-note-key-not-allowed 2 bash scripts/plan.sh --dry-run --manifest-note "evil=1"
run plan-note-value-not-safe 2 bash scripts/plan.sh --dry-run --manifest-note 'purpose=a b'
run plan-image-tag-not-hex 2 bash scripts/plan.sh --dry-run --image-tag latest

echo "== J. run-bounded-pipeline.sh"
reset_state
run pipeline-package-setup 0 bash scripts/package.sh
PKG_MANIFEST="$R/.ops/dev/package-aaaaaaaaaaaa/package-manifest.env"
cat >"$R/tpl.json" <<'EOF'
{"runId":"{{PIPELINE_RUN_ID}}","phase":"{{PHASE}}","sizes":[{"hadoop":{"args":["hadoop-jar","{{HADOOP_JAR}}","--snapshot","{{SNAPSHOT}}"]},
 "spark":{"args":["spark-submit","{{SPARK_JAR}}","--scope","{{SCOPE}}","--config","{{CONFIG_VERSION}}"]}}],
 "loaders":{"graph":{"command":["load","--instances","{{APPROVED_INSTANCES}}"]},"run":{"command":["r"]},"vector":{"command":["v"]}}}
EOF
sed 's/"r"/"AKIAIOSFODNN7EXAMPLE"/' "$R/tpl.json" >"$R/tpl-secret.json"
sed 's/{{SCOPE}}/{{NOT_A_PLACEHOLDER}}/' "$R/tpl.json" >"$R/tpl-unknown.json"
sed 's/"sizes"/"sizesx"/' "$R/tpl.json" >"$R/tpl-nospark.json"
P_COMMON=(--env dev --snapshot dblp-2026-10 --config-version cfg-v1 --input-template tpl.json --approved-instances 5
  --approved-cost-usd 4.50 --approval-ref phase-12/human-gate.md#pipeline
  --size 10k=run:v1:aaaaaaaa --size 30k=run:v1:bbbbbbbb
  --output-prefix s3://scholarchain-dev-bounded-curated-111122223333/graph/)
pipeline_args() { # pipeline_args <replace-flag> <new-value>: P_COMMON with one value replaced
  local out=() i=0
  while [ $i -lt ${#P_COMMON[@]} ]; do
    if [ "${P_COMMON[$i]}" = "$1" ]; then
      out+=("$1" "$2")
      i=$((i + 2))
    else
      out+=("${P_COMMON[$i]}")
      i=$((i + 1))
    fi
  done
  printf '%s\n' "${out[@]}"
}
mapfile -t A_INST6 < <(pipeline_args --approved-instances 6)
mapfile -t A_INST0 < <(pipeline_args --approved-instances 0)
mapfile -t A_COST11 < <(pipeline_args --approved-cost-usd 10.01)
mapfile -t A_COST0 < <(pipeline_args --approved-cost-usd 0)
mapfile -t A_SECRET < <(pipeline_args --input-template tpl-secret.json)
mapfile -t A_UNKNOWN < <(pipeline_args --input-template tpl-unknown.json)
mapfile -t A_NOSPARK < <(pipeline_args --input-template tpl-nospark.json)
reset_state
run pipeline-no-subcommand 2 bash scripts/run-bounded-pipeline.sh
reset_state
run pipeline-prepare-dry-run 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}" --dry-run
has "pipeline-prepare-dry-run-head-object" '::dry-run:: aws s3api head-object'
no_tool_calls "pipeline-prepare-dry-run-no-calls"
[ -z "$(ls -d "$R"/.ops/dev/pipeline-* 2>/dev/null)" ] && ok "pipeline-prepare-dry-run-writes-nothing" || bad "pipeline-prepare-dry-run-writes-nothing"
for case_name in INST6 INST0 COST11 COST0 SECRET UNKNOWN NOSPARK; do
  reset_state
  declare -n arr="A_$case_name"
  STUB_PKG_MANIFEST="$PKG_MANIFEST" run "pipeline-prepare-refuses-$case_name" 3 bash scripts/run-bounded-pipeline.sh prepare "${arr[@]}"
  if grep -Eq '^aws (stepfunctions|s3 cp)' "$STUB_LOG"; then bad "pipeline-prepare-refuses-$case_name-no-write"; else ok "pipeline-prepare-refuses-$case_name-no-write"; fi
  unset -n arr
done
has "pipeline-prepare-refuses-instances-message" 'ceiling' "$OUT/pipeline-prepare-refuses-INST6.log"
has "pipeline-prepare-refuses-cost-message" 'outside 0 to 5.00' "$OUT/pipeline-prepare-refuses-COST11.log"
has "pipeline-prepare-refuses-unknown-placeholder-message" 'unknown placeholder' "$OUT/pipeline-prepare-refuses-UNKNOWN.log"
has "pipeline-prepare-refuses-secret-message" 'credential' "$OUT/pipeline-prepare-refuses-SECRET.log"
reset_state
SCHOLARCHAIN_EMR_MAX_INSTANCES=2 run pipeline-prepare-lower-guard-ceiling 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}"
reset_state
mapfile -t A_FULL < <(pipeline_args --env dev)
run pipeline-prepare-scope-full 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}" --scope full
run pipeline-prepare-missing-approval-ref 2 bash scripts/run-bounded-pipeline.sh prepare --env dev --snapshot s --config-version c --input-template tpl.json --approved-instances 5 --approved-cost-usd 1
run pipeline-prepare-staging-real-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/dev/staging}"
STUB_GIT_DIRTY=1 run pipeline-prepare-dirty-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}"
run pipeline-prepare-no-package-manifest 3 env SCHOLARCHAIN_OPS_DIR=.ops-none bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}"
reset_state
STUB_S3_EXISTS_SHA="0000" STUB_PKG_MANIFEST="" run pipeline-prepare-jar-sha-differs 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}"
has "pipeline-prepare-jar-sha-differs-message" 'package manifest says'
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-prepare-real 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}"
PP_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | head -n 1)"
PP_REL="${PP_DIR#"$R"/}"
PP_BUNDLE="$(awk 'NR == 1 { print $1 }' <(sha256sum "$PP_DIR/approved-bundle.txt"))"
has "pipeline-prepare-bundle-checksum-printed" "bundle_sha256=$PP_BUNDLE"
has "pipeline-input-hadoop-jar-sha-versioned" "hadoop-jar\",\"s3://scholarchain-dev-bounded-artifact-111122223333/emr-code/env=dev/scope=bounded/jars/$SHA/scholarchain-hadoop-0\.1\.0\.jar" "$PP_DIR/input.json"
has "pipeline-input-instances" '"--instances","5"' "$PP_DIR/input.json"
hasnt "pipeline-input-no-placeholder-left" '\{\{' "$PP_DIR/input.json"
has "pipeline-bundle-approved-values" '^approved_instances=5$' "$PP_DIR/approved-bundle.txt"
# The provenance fields are INSIDE the approved bundle (review 02, m2), not in a second file.
has "pipeline-bundle-snapshot" '^dataset_snapshot=dblp-2026-10$' "$PP_DIR/approved-bundle.txt"
has "pipeline-bundle-scope" '^scope=bounded$' "$PP_DIR/approved-bundle.txt"
has "pipeline-bundle-config-version" '^config_version=cfg-v1$' "$PP_DIR/approved-bundle.txt"
has "pipeline-bundle-approval-ref" '^approval_ref=phase-12/human-gate\.md#pipeline$' "$PP_DIR/approved-bundle.txt"
has "pipeline-bundle-output-prefix" '^output_prefix=s3://scholarchain-dev-bounded-curated-111122223333/graph/$' "$PP_DIR/approved-bundle.txt"
has "pipeline-bundle-jar-with-sha256" '^jar=[0-9a-f]{64} s3://' "$PP_DIR/approved-bundle.txt"
[ ! -e "$PP_DIR/pipeline-manifest.env" ] && ok "pipeline-no-second-unhashed-manifest" || bad "pipeline-no-second-unhashed-manifest"
has "pipeline-prepare-prints-input" '::input:: '
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|s3api head-object)'; then bad "pipeline-prepare-only-read-only-aws-calls"; else ok "pipeline-prepare-only-read-only-aws-calls"; fi
if grep -Eq 'start-execution' "$STUB_LOG"; then bad "pipeline-prepare-starts-nothing"; else ok "pipeline-prepare-starts-nothing"; fi
# 13-I2-R2 M1: the template is copied once into a private directory. A writer that swaps the template
# between the checksum and the substitution (the jar check sits between them) never reaches input.json.
cp "$R/tpl.json" "$T/tpl.orig.json"
TPL_ORIG_SHA="$(sha256sum "$T/tpl.orig.json" | awk '{print $1}')"
sed 's/"r"/"SWAPPED-AFTER-HASH"/' "$R/tpl.json" >"$T/tpl.swapped.json"
cat >"$T/swap-tpl-aws-hook.sh" <<EOF
cp "$T/tpl.swapped.json" "$R/tpl.json"
EOF
sleep 1
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" STUB_AWS_HOOK="$T/swap-tpl-aws-hook.sh" run pipeline-prepare-template-swapped-mid-prepare 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}"
SW_DIR="$(ls -dt "$R"/.ops/dev/pipeline-dev-*/ | head -n 1)"
has "pipeline-prepare-swap-hook-really-swapped-the-template" 'SWAPPED-AFTER-HASH' "$R/tpl.json"
hasnt "pipeline-prepare-swapped-content-never-reaches-input" 'SWAPPED-AFTER-HASH' "$SW_DIR/input.json"
has "pipeline-prepare-swap-bundle-binds-the-original-template" "^template_sha256=$TPL_ORIG_SHA\$" "$SW_DIR/approved-bundle.txt"
cp "$T/tpl.orig.json" "$R/tpl.json"
rm -rf "$SW_DIR"
export SCHOLARCHAIN_POLL_INTERVAL_S=0
reset_state
run pipeline-start-no-checksum 2 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL"
run pipeline-start-checksum-bad-format 2 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 abc
run pipeline-start-wrong-checksum 4 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$(printf '0%.0s' $(seq 1 64))"
no_tool_calls "pipeline-start-wrong-checksum-no-calls"
run pipeline-start-dir-outside-ops 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir /tmp/x --approved-bundle-sha256 "$PP_BUNDLE"
run pipeline-start-dir-dotdot 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir ".ops/dev/pipeline-dev-x/../y" --approved-bundle-sha256 "$PP_BUNDLE"
STUB_GIT_DIRTY=1 run pipeline-start-dirty-refused 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
no_tool_calls "pipeline-start-dirty-no-calls"
STUB_GIT_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" run pipeline-start-commit-changed 4 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
run pipeline-start-staging-real-refused 3 bash scripts/run-bounded-pipeline.sh start --env staging --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
cp "$PP_DIR/input.json" "$T/input.bak"
printf ' ' >>"$PP_DIR/input.json"
run pipeline-start-input-tampered 4 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
cp "$T/input.bak" "$PP_DIR/input.json"
cp "$PP_DIR/approved-bundle.txt" "$T/bundle.bak"
sed -i 's/^approved_instances=5$/approved_instances=9/' "$PP_DIR/approved-bundle.txt"
run pipeline-start-bundle-edited-scale 4 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
cp "$T/bundle.bak" "$PP_DIR/approved-bundle.txt"
sed -i 's/^dataset_snapshot=.*/dataset_snapshot=other-snapshot/' "$PP_DIR/approved-bundle.txt"
run pipeline-start-bundle-edited-provenance 4 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
no_tool_calls "pipeline-start-bundle-edited-provenance-no-calls"
cp "$T/bundle.bak" "$PP_DIR/approved-bundle.txt"
# A bundle or input swapped AFTER the private copy is not consumed (the git stub hook runs at the
# clean-tree check, which comes after the copy and the hash).
cp "$PP_DIR/input.json" "$T/input.bak2"
PP_INPUT_SHA="$(sha256sum "$PP_DIR/input.json" | awk '{print $1}')"
cat >"$T/hook-swap-pipeline.sh" <<EOF
printf '{"runId":"swapped"}\n' >"$PP_DIR/input.json"
printf 'approved_instances=5\n' >>"$PP_DIR/approved-bundle.txt"
EOF
reset_state
STUB_GIT_HOOK="$T/hook-swap-pipeline.sh" run pipeline-start-swapped-after-copy-not-consumed 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE" --dry-run
has "pipeline-start-swapped-sends-the-approved-input-bytes" "input_copy_sha256=$PP_INPUT_SHA"
has "pipeline-start-swapped-dry-run-sends-a-private-copy" '::dry-run:: aws stepfunctions start-execution .*--input file:///.*/input\.json'
hasnt "pipeline-start-swapped-never-sends-the-original" '--input file://.*.ops'
[ "$(sha256sum "$PP_DIR/input.json" | awk '{print $1}')" != "$PP_INPUT_SHA" ] && ok "pipeline-swap-really-happened-on-disk" || bad "pipeline-swap-really-happened-on-disk"
cp "$T/input.bak2" "$PP_DIR/input.json"
cp "$T/bundle.bak" "$PP_DIR/approved-bundle.txt"
if mk_symlink "$(basename "$PP_DIR")" "$R/.ops/dev/pipeline-dev-link"; then
  reset_state
  run pipeline-start-symlinked-dir-refused 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir ".ops/dev/pipeline-dev-link" --approved-bundle-sha256 "$PP_BUNDLE"
  has "pipeline-start-symlinked-dir-message" 'symbolic link'
  rm -rf "$R/.ops/dev/pipeline-dev-link"
else
  skip_ok "pipeline-start-symlinked-dir-refused"
fi
reset_state
run pipeline-start-dry-run 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE" --dry-run
has "pipeline-start-dry-run-command" '::dry-run:: aws stepfunctions start-execution .*--name dev-aaaaaaaaaaaa-'
no_tool_calls "pipeline-start-dry-run-no-calls"
reset_state
run pipeline-start-real 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
EV="$PP_DIR/pipeline-evidence.env"
has "pipeline-evidence-status" '^status=SUCCEEDED$' "$EV"
has "pipeline-evidence-snapshot" '^dataset_snapshot=dblp-2026-10$' "$EV"
has "pipeline-evidence-config-version" '^config_version=cfg-v1$' "$EV"
has "pipeline-evidence-execution-arn" '^execution_arn=arn:aws:states:us-east-1:111122223333:execution:' "$EV"
has "pipeline-evidence-approved-scale" '^approved_instances=5$' "$EV"
has "pipeline-evidence-approval-ref" '^approval_ref=phase-12/human-gate\.md#pipeline$' "$EV"
has "pipeline-evidence-jar-recorded" '^jar=[0-9a-f]{64} s3://' "$EV"
# hadoop-engineer h2: the step logs (the Hadoop counters) of cluster H and cluster S are copied next to the evidence.
has "pipeline-emr-logs-copied-h" '^aws s3 cp --recursive --only-show-errors s3://scholarchain-dev-bounded-artifact-111122223333/logs/env=dev/scope=bounded/emr/j-HHHH1111AAAA/steps/' "$STUB_LOG"
has "pipeline-emr-logs-copied-s" '^aws s3 cp --recursive --only-show-errors .*/j-SSSS2222BBBB/steps/' "$STUB_LOG"
has "pipeline-evidence-emr-log-clusters" '^emr_step_logs_copied_clusters=j-HHHH1111AAAA j-SSSS2222BBBB$' "$EV"
has "pipeline-evidence-run-dir" '^run_dir=s3://scholarchain-dev-bounded-curated-111122223333/graph/run=run_v1_abc/$' "$EV"
[ "$(grep -c '^aws stepfunctions start-execution' "$STUB_LOG")" -eq 1 ] && ok "pipeline-start-one-start-call" || bad "pipeline-start-one-start-call"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|stepfunctions (start-execution|describe-execution)|s3 ls|s3 cp|s3api put-object|s3api head-object)'; then
  bad "pipeline-start-no-other-aws-call" "$(grep -E '^aws ' "$STUB_LOG" | grep -Ev '^aws (sts|stepfunctions|s3 ls|s3 cp|s3api put-object|s3api head-object)' | head -n 3)"
else
  ok "pipeline-start-no-other-aws-call"
fi
if grep -Eq 'stop-execution|ecs |emr ' "$STUB_LOG"; then bad "pipeline-start-never-stops-or-touches-services"; else ok "pipeline-start-never-stops-or-touches-services"; fi
reset_state
STUB_SFN_STATUS=FAILED run pipeline-start-failed 5 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
has "pipeline-failed-prints-error" 'error=ScholarChainPipelineFailed'
has "pipeline-failed-prints-cause" 'cause=A pipeline stage failed'
has "pipeline-failed-evidence-status" '^status=FAILED$' "$EV"
has "pipeline-failed-evidence-error" '^error=ScholarChainPipelineFailed$' "$EV"
reset_state
STUB_SFN_STATUS=RUNNING run pipeline-start-timeout 6 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE" --timeout-s 1
has "pipeline-timeout-not-stopped-warning" 'NOT stopped'
has "pipeline-timeout-evidence" '^status=RUNNING_AT_TIMEOUT$' "$EV"
if grep -q 'stop-execution' "$STUB_LOG"; then bad "pipeline-timeout-does-not-stop"; else ok "pipeline-timeout-does-not-stop"; fi
reset_state
STUB_START_FAIL=1 run pipeline-start-api-failure 1 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
unset SCHOLARCHAIN_POLL_INTERVAL_S

echo "== J2. run-bounded-pipeline.sh: --param, deployed maximum, committed template, Windows input path (phase-12 D-03)"
sleep 1
cat >"$R/tpl-param.json" <<'EOF'
{"runId":"{{PIPELINE_RUN_ID}}","phase":"{{PHASE}}","sizes":[{"hadoop":{"args":["x","{{HADOOP_REDUCERS}}","s3://{{CURATED_BUCKET}}/{{RAW_BUCKET}}/{{ARTIFACT_BUCKET}}"]},
 "spark":{"args":["{{SPARK_SETTINGS_URI}}"]}}],
 "loaders":{"graph":{"command":{{LOADER_GRAPH_COMMAND_JSON}}},"run":{"command":["r"]},"vector":{"command":["v"]}}}
EOF
mapfile -t A_PARAMTPL < <(pipeline_args --input-template tpl-param.json)
GOOD_PARAMS=(--param HADOOP_REDUCERS=2 --param SPARK_SETTINGS_URI=s3://b/runs/settings.json --param 'LOADER_GRAPH_COMMAND_JSON=["load","--scope","bounded"]')
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-param-missing-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" --param HADOOP_REDUCERS=2
has "pipeline-param-missing-names-the-placeholders" 'SPARK_SETTINGS_URI'
has "pipeline-param-missing-points-to-the-list" 'pipeline-input-template\.md'
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-param-prepare-real 0 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}"
PA_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
has "pipeline-param-input-has-the-values" '"hadoop":\{"args":\["x","2","s3://scholarchain-dev-bounded-curated-111122223333/scholarchain-dev-raw-111122223333/scholarchain-dev-bounded-artifact-111122223333"\]' "$PA_DIR/input.json"
has "pipeline-param-input-json-array-unquoted" '"graph":\{"command":\["load","--scope","bounded"\]\}' "$PA_DIR/input.json"
has "pipeline-param-recorded-in-the-bundle" '^param=HADOOP_REDUCERS=2$' "$PA_DIR/approved-bundle.txt"
has "pipeline-param-json-recorded-in-the-bundle" '^param=LOADER_GRAPH_COMMAND_JSON=\["load","--scope","bounded"\]$' "$PA_DIR/approved-bundle.txt"
has "pipeline-param-input-checked-as-json" '::check:: input-is-valid-json PASS|no JSON parser' "$OUT/pipeline-param-prepare-real.log"
rm -rf "$PA_DIR"
reset_state
for badp in 'lower=1' 'HADOOP_REDUCERS' 'HADOOP_REDUCERS=' 'HADOOP_REDUCERS=a b' 'HADOOP_REDUCERS="x"' 'HADOOP_REDUCERS={{ENV}}' 'HADOOP_REDUCERS=a|b' 'HADOOP_REDUCERS=a&b' 'HADOOP_REDUCERS=a\b' 'AB=1' 'ENV=prod' 'SPARK_JAR=s3://x/y.jar' 'RAW_BUCKET=other' 'LOADER_GRAPH_COMMAND_JSON=load' 'LOADER_GRAPH_COMMAND_JSON=["a",5]' 'LOADER_GRAPH_COMMAND_JSON=["a b"]' 'LOADER_GRAPH_COMMAND_JSON=["a"],["b"]'; do
  tag="$(printf '%s' "$badp" | tr -c 'A-Za-z0-9' '_' | cut -c1-40)"
  run "pipeline-param-bad-$tag" 2 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}" --param "$badp" --dry-run
done
run pipeline-param-duplicate-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}" --param HADOOP_REDUCERS=3 --dry-run
has "pipeline-param-duplicate-message" 'given twice'
run pipeline-param-credential-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}" --param X_KEY_ID=AKIAIOSFODNN7EXAMPLE --dry-run
has "pipeline-param-credential-message" 'looks like a credential'
reset_state
run pipeline-param-dry-run 0 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}" --dry-run
no_tool_calls "pipeline-param-dry-run-no-calls"
EXTRA_DIRS=0
for d in "$R"/.ops/dev/pipeline-*; do
  if [ -e "$d" ] && [ "$d" != "$PP_DIR" ]; then EXTRA_DIRS=$((EXTRA_DIRS + 1)); fi
done
[ "$EXTRA_DIRS" -eq 0 ] && ok "pipeline-param-dry-run-writes-nothing" || bad "pipeline-param-dry-run-writes-nothing"

# review 02 m3: the approved scale must equal the deployed maximum (outputs key emr_max_total_instances).
cp "$R/.ops/dev/outputs.json" "$T/outputs.bak"
sed -i 's/"emr_max_total_instances": 5,/"emr_max_total_instances": 4,/' "$R/.ops/dev/outputs.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-prepare-approved-below-deployed-max-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}"
has "pipeline-prepare-approved-below-deployed-max-message" 'differ from the deployed maximum \(4'
sed -i 's/"emr_max_total_instances": 4,/"emr_max_total_instances": 2,/' "$R/.ops/dev/outputs.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-prepare-approved-above-deployed-max-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}"
has "pipeline-prepare-approved-above-deployed-max-message" 'differ from the deployed maximum \(2'
sed -i '/"emr_max_total_instances"/d' "$R/.ops/dev/outputs.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-prepare-outputs-without-the-maximum-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}"
has "pipeline-prepare-outputs-without-the-maximum-message" 'has no emr_max_total_instances'
reset_state
run pipeline-prepare-outputs-without-the-maximum-dry-run-warns 0 bash scripts/run-bounded-pipeline.sh prepare "${A_PARAMTPL[@]}" "${GOOD_PARAMS[@]}" --dry-run
has "pipeline-prepare-outputs-without-the-maximum-dry-run-warning" 'deployed maximum is not compared'
cp "$T/outputs.bak" "$R/.ops/dev/outputs.json"
# start compares again (the deployed maximum may change between prepare and start).
sed -i 's/"emr_max_total_instances": 5,/"emr_max_total_instances": 4,/' "$R/.ops/dev/outputs.json"
reset_state
run pipeline-start-deployed-max-changed-refused 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
has "pipeline-start-deployed-max-changed-message" 'differ from the deployed maximum \(4'
if grep -Eq 'start-execution' "$STUB_LOG"; then bad "pipeline-start-deployed-max-changed-starts-nothing"; else ok "pipeline-start-deployed-max-changed-starts-nothing"; fi
cp "$T/outputs.bak" "$R/.ops/dev/outputs.json"

# The committed template: refused while parameters are open, valid JSON when all are given.
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-committed-template-needs-params 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}"
has "pipeline-committed-template-names-raw-subset-prefix" 'RAW_SUBSET_PREFIX'
hasnt "pipeline-committed-template-needs-no-loader-commands" 'LOADER_(GRAPH|RUN|VECTOR)_COMMAND_JSON|GRAPH_OUTPUT_ROOT'
RAWB=s3://scholarchain-dev-raw-111122223333
TPL_PARAMS=()
for kv in "RAW_SUBSET_PREFIX=$RAWB/subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/" "RAW_DBLP_PREFIX=$RAWB/raw/dblp/snapshot_date=2026-11-01/" \
  SNAPSHOT_OPENALEX=2026-11-12 SNAPSHOT_CROSSREF=2026-11-12 SNAPSHOT_ORCID=2026-11-12 \
  "ENRICH_OPENALEX_PREFIX=$RAWB/subset/openalex/snapshot_date=2026-11-12/subset_rule=openalex-subset-v1/" \
  "ENRICH_CROSSREF_PREFIX=$RAWB/subset/crossref/snapshot_date=2026-11-12/subset_rule=crossref-subset-v1/" \
  "ENRICH_ORCID_PREFIX=$RAWB/subset/orcid/snapshot_date=2026-11-12/subset_rule=orcid-subset-v1/" \
  HADOOP_INTERMEDIATE_CODEC=org.apache.hadoop.io.compress.DefaultCodec \
  HADOOP_REDUCERS=2 HADOOP_DBLP_RECORD_ELEMENTS=article,inproceedings HADOOP_DBLP_SELECTED_TYPES=article,inproceedings HADOOP_DBLP_MAX_RECORD_BYTES=65536 \
  HADOOP_DBLP_MAX_PROLOGUE_BYTES=65536 HADOOP_MAX_TEAM_SIZE=50 HADOOP_MAX_BLOCK_SIZE=50 HADOOP_MAX_IDENTIFIER_GROUP_SIZE=50 \
  HADOOP_BLOCKING_KEY_FAMILIES=mention-normalized-name,work-doi ER_DECIDED_AT=2026-11-14T00:00:00Z ER_POLICY=er-policy-v2 \
  GRAPH_WINDOWS=2015-2018,2019-2023,2015-2023 GRAPH_POLICY_VERSION=graph-policy-v1 IDENTITY_POLICY_VERSION=identity-policy-v1 \
  BRIDGE_ALGORITHM=participation-coefficient-v1 BRIDGE_SAMPLE_SIZE=1000 BRIDGE_RANDOM_SEED=-42 \
  QUERY_MAX_GRAPH_LIMIT=100 QUERY_MAX_VECTOR_LIMIT=100 QUERY_MAX_PATH_DEPTH=4; do TPL_PARAMS+=(--param "$kv"); done
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-committed-template-prepare-real 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}"
CT_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
tr -d '[:space:]' <"$CT_DIR/input.json" >"$T/ct-flat.json"
hasnt "pipeline-committed-template-hadoop-has-no-mainclass" 'mainClass|MainClass' "$T/ct-flat.json"
sed 's|"jar": "{{HADOOP_JAR}}",|"jar": "{{HADOOP_JAR}}", "mainClass": "scholarchain.hadoop.HadoopPipeline",|' "$R/scripts/pipeline-input-template.json" >"$R/scripts/tpl-mainclass.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run a13-template-with-mainclass-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/tpl-mainclass.json}" "${TPL_PARAMS[@]}"
has "a13-mainclass-refusal-message" 'Hadoop jar manifest already declares Main-Class'
rm -f "$R/scripts/tpl-mainclass.json"
has "pipeline-committed-template-hadoop-custom-jar" '"jar":"s3://[^"]*/scholarchain-hadoop-[^"]*\.jar"' "$T/ct-flat.json"
has "pipeline-sizes-expanded-two-entries" '"label":"10k".*"label":"30k"' "$T/ct-flat.json"
[ "$(grep -o '"label"' "$T/ct-flat.json" | wc -l | tr -d '[:space:]')" = 2 ] && ok "pipeline-sizes-exactly-two-entries" || bad "pipeline-sizes-exactly-two-entries"
has "pipeline-sizes-comma-between-entries-only" '\}\},\{"label":"30k".*\}\}\],"graphRun"' "$T/ct-flat.json"
has "pipeline-size-run-ids-distinct" 'run-id=run:v1:aaaaaaaa.*run-id=run:v1:bbbbbbbb' "$T/ct-flat.json"
has "pipeline-size-input-layout-size-prefix" 'input\.dblp-xml=s3://scholarchain-dev-raw-111122223333/subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/size=10k/dblp-subset\.xml",' "$T/ct-flat.json"
has "pipeline-size-dtd-path-raw-dblp" 'dblp\.dtd-path=s3://scholarchain-dev-raw-111122223333/raw/dblp/snapshot_date=2026-11-01/dblp\.dtd' "$T/ct-flat.json"
has "pipeline-enrichment-file-names" 'openalex-works=[^"]*openalex-works\.jsonl\.gz.*orcid-records=[^"]*orcid-records\.jsonl\.gz' "$T/ct-flat.json"
has "pipeline-stage-list-has-source-normalize" '"dblp-extract","source-normalize","identifier-keys","blocking","match-candidates","team-pairs"\]' "$T/ct-flat.json"
has "pipeline-er-step-uses-mktemp" 'd=\$\(mktemp-d\)&&awss3cp' "$T/ct-flat.json"
hasnt "pipeline-er-step-no-fixed-tmp-path" '/tmp/er-step\.sh' "$T/ct-flat.json"
has "pipeline-er-step-script-uri" 'emr-code/env=dev/scope=bounded/step/er-step\.sh' "$T/ct-flat.json"
has "pipeline-er-step-output-run-segment" 'curated/env=dev/scope=bounded/run=run_v1_aaaaaaaa/entity-resolution/' "$T/ct-flat.json"
has "pipeline-spark-settings-uri-per-size" 'settings/pipeline-dev-[^/]*/10k\.json' "$T/ct-flat.json"
has "pipeline-loader-size-default-is-last" '"loaderSize":"30k"' "$T/ct-flat.json"
has "pipeline-graph-env-defaults" '"graph":\{"environment":\[\{"Name":"SCHOLARCHAIN_STORAGE_GRAPH_LOAD_RECORDS_PER_JOB","Value":"100000"\},\{"Name":"SCHOLARCHAIN_STORAGE_GRAPH_LOAD_VERIFY_BATCHES","Value":"true"\},\{"Name":"SCHOLARCHAIN_STORAGE_GRAPH_LOAD_SCOPE","Value":"full"\}\]\}' "$T/ct-flat.json"
has "pipeline-graph-run-pointer-input" '"graphRun":\{"bucket":"scholarchain-dev-bounded-curated-111122223333","pointerKey":"graph/env=dev/scope=bounded/size=30k/_pointers/scope=bounded/snapshot=dblp-2026-10/attempt=1\.json"\}' "$T/ct-flat.json"
hasnt "pipeline-no-graph-output-root-in-input" '"--output-root"' "$T/ct-flat.json"
hasnt "pipeline-no-loader-command-in-input" '"command"' "$T/ct-flat.json"
has "pipeline-spark-class" '"scholarchain\.spark\.SparkAnalytics"' "$T/ct-flat.json"
# Phase 15 D-03: per-size enrichment inputs (dataset-engineer d2), uncompressed Hadoop output (ER reads text),
# the ER heap argument, and every Hadoop/ER path is an s3:// URI (cluster H is gone before Spark: no HDFS).
has "pipeline-enrichment-per-size-openalex-works" 'input\.openalex-works=[^"]*/size=10k/openalex-works\.jsonl\.gz' "$T/ct-flat.json"
has "pipeline-enrichment-per-size-orcid-second-size" 'input\.orcid-records=[^"]*/size=30k/orcid-records\.jsonl\.gz' "$T/ct-flat.json"
has "pipeline-hadoop-output-compression-off" '"-D","mapreduce\.output\.fileoutputformat\.compress=false"' "$T/ct-flat.json"
has "pipeline-er-heap-argument-last" '"1","8g"\]' "$T/ct-flat.json"
hasnt "pipeline-no-hdfs-uri-in-input" 'hdfs:' "$T/ct-flat.json"
hasnt "pipeline-no-schemeless-hadoop-path" 'output-root=[^s"]' "$T/ct-flat.json"
# Validated defaults when the three Hadoop blocking parameters are not given.
TPL_NODEF=()
for kv in "${TPL_PARAMS[@]}"; do
  case "$kv" in
    --param) continue ;;
    HADOOP_MAX_TEAM_SIZE=* | HADOOP_MAX_BLOCK_SIZE=* | HADOOP_BLOCKING_KEY_FAMILIES=*) continue ;;
    HADOOP_INTERMEDIATE_CODEC=* | HADOOP_REDUCERS=* | HADOOP_DBLP_RECORD_ELEMENTS=* | HADOOP_DBLP_SELECTED_TYPES=*) continue ;;
    HADOOP_DBLP_MAX_RECORD_BYTES=* | HADOOP_DBLP_MAX_PROLOGUE_BYTES=* | HADOOP_MAX_IDENTIFIER_GROUP_SIZE=*) continue ;;
  esac
  TPL_NODEF+=(--param "$kv")
done
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-hadoop-er-defaults-prepare 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NODEF[@]}"
DEF_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
has "pipeline-default-block-size-in-bundle" '^param=HADOOP_MAX_BLOCK_SIZE=50$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-key-families-in-bundle" '^param=HADOOP_BLOCKING_KEY_FAMILIES=mention-normalized-name,work-doi$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-er-heap-in-bundle" '^param=ER_HEAP=8g$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-codec-in-bundle" '^param=HADOOP_INTERMEDIATE_CODEC=org.apache.hadoop.io.compress.DefaultCodec$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-reducers-in-bundle" '^param=HADOOP_REDUCERS=4$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-record-elements-in-bundle" '^param=HADOOP_DBLP_RECORD_ELEMENTS=article,inproceedings,proceedings,book,incollection,phdthesis,mastersthesis,www,data$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-selected-types-in-bundle" '^param=HADOOP_DBLP_SELECTED_TYPES=article,inproceedings$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-max-record-bytes-in-bundle" '^param=HADOOP_DBLP_MAX_RECORD_BYTES=1048576$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-prologue-in-bundle" '^param=HADOOP_DBLP_MAX_PROLOGUE_BYTES=65536$' "$DEF_DIR/approved-bundle.txt"
has "pipeline-default-identifier-group-in-bundle" '^param=HADOOP_MAX_IDENTIFIER_GROUP_SIZE=100$' "$DEF_DIR/approved-bundle.txt"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-selected-type-not-in-record-elements-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NODEF[@]}" --param HADOOP_DBLP_SELECTED_TYPES=article,thesis
has "pipeline-selected-type-message" "'thesis' is not in HADOOP_DBLP_RECORD_ELEMENTS"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-prologue-below-dtd-size-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NODEF[@]}" --param HADOOP_DBLP_MAX_PROLOGUE_BYTES=13133
has "pipeline-prologue-message" 'from 13134'
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-reducers-zero-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NODEF[@]}" --param HADOOP_REDUCERS=0
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-duplicate-element-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NODEF[@]}" --param HADOOP_DBLP_RECORD_ELEMENTS=article,article,inproceedings
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-er-heap-above-ceiling-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param ER_HEAP=12g
has "pipeline-er-heap-refusal-message" 'ER_HEAP must be 4g to 10g'
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-unknown-key-family-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NODEF[@]}" --param HADOOP_BLOCKING_KEY_FAMILIES=mention-normalized-name,nope
has "pipeline-unknown-key-family-message" "unknown family 'nope'"
# Review 03 m1: a template without the phase key is refused before anything is approved.
sed 's/"phase":"{{PHASE}}",//' "$R/tpl.json" >"$R/tpl-nophase.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-template-without-phase-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/tpl-nophase.json}"
has "pipeline-template-without-phase-message" 'does not carry'
# Phase 15 D-03 (rag-engineer report 40): the served graph windows are a required, validated Spark parameter and
# must equal the windows the api serves (outputs graph_windows). Overlapping windows are accepted.
has "pipeline-spark-graph-windows-env" 'spark\.yarn\.appMasterEnv\.SCHOLARCHAIN_GRAPH_WINDOWS=2015-2018,2019-2023,2015-2023' "$T/ct-flat.json"
TPL_NOGW=()
for kv in "${TPL_PARAMS[@]}"; do
  case "$kv" in --param | GRAPH_WINDOWS=*) continue ;; esac
  TPL_NOGW+=(--param "$kv")
done
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-graph-windows-required 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NOGW[@]}"
has "pipeline-graph-windows-required-message" 'unknown placeholder.*GRAPH_WINDOWS'
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-graph-windows-reversed-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NOGW[@]}" --param GRAPH_WINDOWS=2019-2015
has "pipeline-graph-windows-reversed-message" 'start year after its end year'
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-graph-windows-duplicate-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NOGW[@]}" --param GRAPH_WINDOWS=2015-2018,2015-2018
has "pipeline-graph-windows-duplicate-message" 'is given twice'
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-graph-windows-malformed-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NOGW[@]}" --param GRAPH_WINDOWS=2015
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-graph-windows-differ-from-served-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_NOGW[@]}" --param GRAPH_WINDOWS=2015-2023
has "pipeline-graph-windows-differ-message" 'differs from the windows the api serves'
# Phase 15 D-03: the phases, the stop rule and start-loaders. The committed-template directory ($CT_DIR) is a
# phase emr bundle (the default) with a graphRun pointer.
CT_REL="${CT_DIR#"$R"/}"
CT_BUNDLE="$(awk 'NR == 1 { print $1 }' <(sha256sum "$CT_DIR/approved-bundle.txt"))"
has "pipeline-bundle-phase-emr-by-default" '^phase=emr$' "$CT_DIR/approved-bundle.txt"
has "pipeline-input-carries-the-phase" '"phase": "emr"' "$CT_DIR/input.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-prepare-bad-phase-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --phase loaders
has "pipeline-prepare-bad-phase-message" '--phase must be emr'
LA=(start-loaders --prepared-dir "$CT_REL" --approved-bundle-sha256 "$CT_BUNDLE")
# Before any EMR phase: no evidence file in the directory.
reset_state
run pipeline-loaders-without-emr-evidence-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full
has "pipeline-loaders-without-emr-evidence-message" "run 'start' first"
no_tool_calls "pipeline-loaders-without-emr-evidence-no-calls"
# The EMR phase: clusters H and S, then it ends (the stub reports SUCCEEDED).
reset_state
run pipeline-emr-phase-start-real 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$CT_REL" --approved-bundle-sha256 "$CT_BUNDLE"
has "pipeline-emr-phase-evidence-status" '^status=SUCCEEDED$' "$CT_DIR/pipeline-evidence.env"
has "pipeline-emr-phase-evidence-phase" '^phase=emr$' "$CT_DIR/pipeline-evidence.env"
# Stop rule: full above USD 3.00 is refused before any call; a missing cost is a usage error.
reset_state
run pipeline-loaders-no-cost-usage-error 2 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --load-scope full
reset_state
run pipeline-loaders-full-above-stop-rule-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 3.01 --load-scope full
has "pipeline-loaders-stop-rule-message" 'above the USD 3.00 stop rule'
no_tool_calls "pipeline-loaders-stop-rule-no-calls"
reset_state
run pipeline-loaders-reduced-needs-window 2 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 3.01 --load-scope reduced
reset_state
run pipeline-loaders-bad-cost-definition 2 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --emr-cost-definition guess
reset_state
run pipeline-loaders-window-without-reduced 2 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --reduced-window 2015-2020
reset_state
run pipeline-loaders-wrong-checksum 4 bash scripts/run-bounded-pipeline.sh start-loaders --prepared-dir "$CT_REL" --approved-bundle-sha256 "$(printf '0%.0s' $(seq 1 64))" --emr-phase-cost-usd 2.00 --load-scope full
reset_state
STUB_GIT_DIRTY=1 run pipeline-loaders-dirty-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full
run pipeline-loaders-staging-real-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --env staging --emr-phase-cost-usd 2.00 --load-scope full
reset_state
run pipeline-loaders-dry-run 0 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --dry-run
has "pipeline-loaders-dry-run-command" '::dry-run:: aws stepfunctions start-execution .*--name dev-aaaaaaaaaaaa-.*-loaders-1'
# Full at the rule (USD 3.00) is allowed; the real start sends ONE loaders-only input.
reset_state
run pipeline-loaders-full-at-stop-rule-real 0 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 3.00 --load-scope full
LE="$CT_DIR/loaders-evidence-1.env"
has "pipeline-loaders-evidence-status" '^status=SUCCEEDED$' "$LE"
has "pipeline-loaders-evidence-scope" '^load_scope=full$' "$LE"
has "pipeline-loaders-evidence-cost-definition-default" '^emr_cost_definition=unspecified$' "$LE"
has "pipeline-loaders-evidence-cost" '^emr_phase_cost_usd=3.00$' "$LE"
has "pipeline-loaders-evidence-bundle" "^bundle_sha256=$CT_BUNDLE\$" "$LE"
has "pipeline-loaders-input-phase" '"phase": "loaders"' "$CT_DIR/loaders-input-1.json"
has "pipeline-loaders-input-pointer" '"pointerKey": "graph/env=dev/scope=bounded/size=30k/_pointers/' "$CT_DIR/loaders-input-1.json"
hasnt "pipeline-loaders-input-has-no-sizes" '"sizes"' "$CT_DIR/loaders-input-1.json"
[ "$(grep -c '^aws stepfunctions start-execution' "$STUB_LOG")" -eq 1 ] && ok "pipeline-loaders-one-start-call" || bad "pipeline-loaders-one-start-call"
if grep -Eq 'stop-execution|ecs |emr ' "$STUB_LOG"; then bad "pipeline-loaders-never-stops-or-touches-services"; else ok "pipeline-loaders-never-stops-or-touches-services"; fi
# Review 03 m2: the same attempt is never reused, so its input and evidence are never overwritten.
reset_state
run pipeline-loaders-attempt-reuse-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full
has "pipeline-loaders-attempt-reuse-message" 'already has an input or evidence file'
no_tool_calls "pipeline-loaders-attempt-reuse-no-calls"
# Reduced scope after an expensive EMR phase, second attempt.
reset_state
run pipeline-loaders-reduced-real 0 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 4.20 --load-scope reduced --reduced-window 2015-2020 --loaders-attempt 2 --emr-cost-definition session_cumulative
has "pipeline-loaders-reduced-input-scope" 'LOAD_SCOPE", *"Value": *"reduced"' "$CT_DIR/loaders-input-2.json"
has "pipeline-loaders-reduced-input-window" 'REDUCED_WINDOW", *"Value": *"2015-2020"' "$CT_DIR/loaders-input-2.json"
has "pipeline-loaders-reduced-evidence-cost-definition" '^emr_cost_definition=session_cumulative$' "$CT_DIR/loaders-evidence-2.env"
has "pipeline-loaders-reduced-evidence-window" '^reduced_window=2015-2020$' "$CT_DIR/loaders-evidence-2.env"
# infra-a6 (Phase 15 D-07 items 4 and 15): the S1 priority list reaches the vector loader as loaders.vector.onlyKeysUri.
# Without the flag the input has no vector block and the run warns what the loader will do; the stub accepts one start.
has "pipeline-loaders-without-allowlist-has-no-vector-block" '"loaders": \{ "graph": \{ "environment": \[[^]]*\] \} \}' "$CT_DIR/loaders-input-2.json"
VKEYS="s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/priority/s1-keys.txt"
reset_state
run pipeline-loaders-vector-allowlist-other-bucket-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --loaders-attempt 4 --vector-only-keys-uri "s3://other-bucket/graph/env=dev/scope=bounded/staging/priority/s1-keys.txt"
has "pipeline-loaders-vector-allowlist-other-bucket-message" '--vector-only-keys-uri must be s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/'
if grep -Eq 'start-execution' "$STUB_LOG"; then bad "pipeline-loaders-vector-allowlist-refusal-starts-nothing"; else ok "pipeline-loaders-vector-allowlist-refusal-starts-nothing"; fi
reset_state
run pipeline-loaders-vector-allowlist-outside-graph-prefix-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --loaders-attempt 4 --vector-only-keys-uri "s3://scholarchain-dev-bounded-curated-111122223333/semantic-context/env=dev/summaries/keys.txt"
reset_state
run pipeline-loaders-vector-allowlist-dotdot-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --loaders-attempt 4 --vector-only-keys-uri "s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/../x/keys.txt"
reset_state
run pipeline-loaders-vector-allowlist-not-txt-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --loaders-attempt 4 --vector-only-keys-uri "s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/priority/s1-keys.json"
reset_state
run pipeline-loaders-vector-allowlist-real 0 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --loaders-attempt 4 --vector-only-keys-uri "$VKEYS"
has "pipeline-loaders-vector-allowlist-check" '::check:: vector-allowlist-uri-in-graph-prefix PASS'
has "pipeline-loaders-vector-allowlist-in-input" "\"vector\": \\{ \"onlyKeysUri\": \"$VKEYS\" \\}" "$CT_DIR/loaders-input-4.json"
tr -d '[:space:]' <"$CT_DIR/loaders-input-4.json" >"$T/li4-flat.json"
has "pipeline-loaders-vector-allowlist-input-shape" '"loaders":\{"graph":\{"environment":\[[^]]*\]\},"vector":\{"onlyKeysUri":"s3://[^"]*\.txt"\}\}\}$' "$T/li4-flat.json"
[ "$(grep -c '^aws stepfunctions start-execution' "$STUB_LOG")" -eq 1 ] && ok "pipeline-loaders-vector-allowlist-one-start-call" || bad "pipeline-loaders-vector-allowlist-one-start-call"
reset_state
run pipeline-loaders-vector-no-allowlist-warns 0 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --loaders-attempt 5
has "pipeline-loaders-vector-no-allowlist-warning" 'no --vector-only-keys-uri: the in-pipeline vector loader will try to embed every summary outside the hold-out'
# A failed EMR phase blocks the loaders: the evidence status is read from the directory, not from the operator.
reset_state
STUB_SFN_STATUS=FAILED run pipeline-emr-phase-failed 5 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$CT_REL" --approved-bundle-sha256 "$CT_BUNDLE"
reset_state
run pipeline-loaders-after-failed-emr-phase-refused 3 bash scripts/run-bounded-pipeline.sh "${LA[@]}" --emr-phase-cost-usd 2.00 --load-scope full --loaders-attempt 3
has "pipeline-loaders-after-failed-emr-phase-message" 'EMR phase did not complete'
no_tool_calls "pipeline-loaders-after-failed-emr-phase-no-calls"
# Phase 15 D-03 (storage-engineer report 37): the experiment C enqueue task. Print mode makes no AWS call; --execute is the human's step.
ENQ_RUN="s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/run=run_v1_abc123"
reset_state
run enqueue-needs-run-dir-and-max-items 2 bash scripts/run-bounded-pipeline.sh enqueue --env dev
run enqueue-max-items-zero-refused 2 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 0 --holdout-modulus 11
run enqueue-max-items-above-cap-refused 2 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 20001 --holdout-modulus 11
run enqueue-max-items-not-a-number-refused 2 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5k --holdout-modulus 11
run enqueue-run-dir-of-another-bucket-refused 3 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir s3://other-bucket/graph/env=dev/scope=bounded/run=r1 --max-items 5000 --holdout-modulus 11
run enqueue-run-dir-with-dotdot-refused 3 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/run=../x" --max-items 5000 --holdout-modulus 11
reset_state
run enqueue-print-mode 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN/" --max-items 5000 --holdout-modulus 11
has "enqueue-print-mode-command" '::command:: aws ecs run-task --cluster scholarchain-dev-bounded --task-definition scholarchain-dev-bounded-enqueue .*"--output-root","s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/run=run_v1_abc123","--max-items","5000","--holdout-modulus","11"'
has "enqueue-print-mode-says-nothing-ran" 'nothing was run'
no_tool_calls "enqueue-print-mode-no-aws-call"
reset_state
run enqueue-ignore-stored-flag 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 20000 --holdout-modulus 11 --ignore-stored
has "enqueue-ignore-stored-in-command" '"--max-items","20000","--holdout-modulus","11","--ignore-stored"'
reset_state
run enqueue-execute-dry-run-runs-nothing 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11 --execute --dry-run
no_tool_calls "enqueue-execute-dry-run-no-aws-call"
reset_state
run enqueue-execute-real 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11 --execute
has "enqueue-execute-real-pass" '::check:: enqueue-task PASS exit=0'
[ "$(grep -c '^aws ecs run-task' "$STUB_LOG")" -eq 1 ] && ok "enqueue-execute-one-run-task" || bad "enqueue-execute-one-run-task"
if grep -Eq 'stop-task|stop-execution|delete|terminate|put-object|send-message' "$STUB_LOG"; then bad "enqueue-execute-no-other-write"; else ok "enqueue-execute-no-other-write"; fi
reset_state
STUB_EXIT_ENQUEUE=1 run enqueue-execute-task-fails 5 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11 --execute
run enqueue-staging-real-refused 3 bash scripts/run-bounded-pipeline.sh enqueue --env staging --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11 --execute
# Phase 15 D-03 (infra-b1 request): the read-only scaling-evidence sampler.
reset_state
run scaling-evidence-dry-run 0 bash scripts/collect-scaling-evidence.sh --env dev --dry-run
has "scaling-evidence-dry-run-services" '::dry-run:: aws ecs describe-services --cluster scholarchain-dev-bounded --services scholarchain-dev-bounded-api scholarchain-dev-bounded-embedding-worker scholarchain-dev-bounded-embedder'
has "scaling-evidence-dry-run-activities" '::dry-run:: aws application-autoscaling describe-scaling-activities --service-namespace ecs'
no_tool_calls "scaling-evidence-dry-run-no-calls"
run scaling-evidence-duration-too-short 2 bash scripts/collect-scaling-evidence.sh --env dev --dry-run --duration-s 5
SCHOLARCHAIN_TEST_FAST_POLL=0 run scaling-evidence-interval-too-short 2 bash scripts/collect-scaling-evidence.sh --env dev --dry-run --duration-s 60 --interval-s 5
run scaling-evidence-too-many-samples 2 bash scripts/collect-scaling-evidence.sh --env dev --dry-run --duration-s 14400 --interval-s 15
run scaling-evidence-out-dir-outside-ops 3 bash scripts/collect-scaling-evidence.sh --env dev --out-dir /tmp/x
run scaling-evidence-out-dir-dotdot 3 bash scripts/collect-scaling-evidence.sh --env dev --out-dir .ops/dev/../x
run scaling-evidence-staging-real-refused 3 bash scripts/collect-scaling-evidence.sh --env staging
reset_state
run scaling-evidence-real 0 bash scripts/collect-scaling-evidence.sh --env dev --out-dir .ops/dev/scaling-evidence-test --duration-s 15 --interval-s 15
SE="$R/.ops/dev/scaling-evidence-test"
[ "$(grep -c $'\tOK\t' "$SE/index.tsv")" -eq 2 ] && ok "scaling-evidence-two-samples-ok" || bad "scaling-evidence-two-samples-ok"
[ -f "$SE/sample-001-ecs-describe-services.json" ] && [ -f "$SE/sample-002-scaling-activities.json" ] && ok "scaling-evidence-raw-files-saved" || bad "scaling-evidence-raw-files-saved"
has "scaling-evidence-meta-no-failures" '^failed_samples=0$' "$SE/meta.env"
has "scaling-evidence-stub-calls-the-three-services" '^aws ecs describe-services --cluster scholarchain-dev-bounded --services scholarchain-dev-bounded-api scholarchain-dev-bounded-embedding-worker scholarchain-dev-bounded-embedder' "$STUB_LOG"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|ecs describe-services|application-autoscaling describe-scaling-activities)'; then bad "scaling-evidence-read-only-calls"; else ok "scaling-evidence-read-only-calls"; fi
# Review 03 m8: the first line of a failure is kept in index.tsv.
reset_state
STUB_FAIL=application-autoscaling run scaling-evidence-failure-recorded 5 bash scripts/collect-scaling-evidence.sh --env dev --out-dir .ops/dev/scaling-evidence-fail --duration-s 15 --interval-s 15
has "scaling-evidence-failure-keeps-the-error-line" 'FAILED.*activities: An error occurred \(AccessDenied\)' "$R/.ops/dev/scaling-evidence-fail/index.tsv"
reset_state
run scaling-evidence-existing-out-dir-not-overwritten 3 bash scripts/collect-scaling-evidence.sh --env dev --out-dir .ops/dev/scaling-evidence-test --duration-s 15 --interval-s 15
hasnt "pipeline-committed-template-no-placeholder-left" '\{\{' "$CT_DIR/input.json"
has "pipeline-bundle-records-sizes" '^size=10k run:v1:aaaaaaaa$' "$CT_DIR/approved-bundle.txt"
has "pipeline-bundle-records-loader-size" '^loader_size=30k$' "$CT_DIR/approved-bundle.txt"
has "pipeline-bundle-binds-spark-settings" '^spark_settings=30k [0-9a-f]{64}$' "$CT_DIR/approved-bundle.txt"
SS="$CT_DIR/spark-settings/10k.json"
tr -d '[:space:]' <"$SS" >"$T/ss-flat.json"
has "spark-settings-rendered-per-size" '"settingsVersion":"spark-job-settings-v2"' "$T/ss-flat.json"
has "spark-settings-er-decisions-point-at-er-output" '"erDecisions":\["s3://scholarchain-dev-bounded-curated-111122223333/curated/env=dev/scope=bounded/run=run_v1_aaaaaaaa/entity-resolution/decisions\.jsonl"\]' "$T/ss-flat.json"
has "spark-settings-checkpoint-per-size" 'checkpoints/10k/' "$T/ss-flat.json"
has "spark-settings-output-root-per-size" '"outputRoot":"s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/size=10k/"' "$T/ss-flat.json"
has "spark-settings-write-run-pointer" '"writeRunPointer":true' "$T/ss-flat.json"
has "spark-settings-attempt-default-1" '"attempt":1,' "$T/ss-flat.json"
has "pipeline-bundle-records-spark-attempt" '^param=SPARK_ATTEMPT=1$' "$CT_DIR/approved-bundle.txt"
has "spark-settings-optional-fields-defaults" '"maxSummariesPerType":\{"paper":4000,"researcher-profile":3500,"community":1500,"topic":1000,"collaboration-path":1000\},"knownNeighbourCount":10,"emitRunStats":true,"exportMaxRecordsPerFile":50000,"exportPartTargetBytes":16777216,"exportPartHardBytes":67108864' "$T/ss-flat.json"
hasnt "spark-settings-no-placeholder-left" '\{\{' "$SS"
rm -rf "$CT_DIR"
# Graph loader flags are validated against GraphLoadTuning (flag names, enums, bounds).
for badg in GRAPH_ROWS_PER_FILE=999 GRAPH_ROWS_PER_FILE=1000001 GRAPH_ROWS_PER_FILE=abc GRAPH_RECORDS_PER_JOB=999 GRAPH_RECORDS_PER_JOB=1000001 GRAPH_LOADER_PARALLELISM=EXTREME GRAPH_INVENTORY=sometimes GRAPH_VERIFY_BATCHES=yes GRAPH_LOAD_SCOPE=partial GRAPH_LOAD_SCOPE=reduced; do
  reset_state
  run "pipeline-graph-flag-bad-${badg//[^A-Za-z0-9]/_}" 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param "$badg" --dry-run
done
reset_state
run pipeline-graph-flags-reduced-ok 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param GRAPH_LOAD_SCOPE=reduced --param GRAPH_REDUCED_WINDOW=2020-2023 --param GRAPH_LOADER_PARALLELISM=LOW --dry-run
# A new Spark attempt moves the pointer and the settings together; a bad attempt is refused.
reset_state
run pipeline-spark-attempt-bad 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param SPARK_ATTEMPT=0 --dry-run
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-spark-attempt-2-prepare 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param SPARK_ATTEMPT=2
A2_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
tr -d '[:space:]' <"$A2_DIR/input.json" >"$T/a2-flat.json"
has "pipeline-attempt-2-pointer-key" 'snapshot=dblp-2026-10/attempt=2\.json' "$T/a2-flat.json"
has "pipeline-attempt-2-settings" '"attempt":2,' <(tr -d '[:space:]' <"$A2_DIR/spark-settings/10k.json")
rm -rf "$A2_DIR"
# Size handling: bad label, bad run id, duplicate label, unknown loader size.
reset_state
run pipeline-size-bad-label 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --size BAD=run:v1:cccccccc --dry-run
run pipeline-size-bad-run-id 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --size n1=notarunid --dry-run
run pipeline-size-duplicate-label 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --size 10k=run:v1:dddddddd --dry-run
run pipeline-loader-size-unknown 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --loader-size 999k --dry-run

# Windows (MSYS / Git Bash): the native aws.exe cannot open /tmp/..., so the input path is converted
# with cygpath -w; any problem stops before start-execution (phase-12 D-03 item 9).
reset_state
STUB_UNAME=MINGW64_NT-10.0-26200 run pipeline-start-msys-dry-run 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE" --dry-run
has "pipeline-start-msys-converts-with-cygpath" '^cygpath -w ' "$STUB_LOG"
has "pipeline-start-msys-input-is-a-drive-path" '::dry-run:: aws stepfunctions start-execution .*--input file://C:'
reset_state
STUB_UNAME=Linux run pipeline-start-linux-dry-run 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE" --dry-run
hasnt "pipeline-start-linux-never-calls-cygpath" '^cygpath ' "$STUB_LOG"
has "pipeline-start-linux-input-is-a-posix-path" '::dry-run:: aws stepfunctions start-execution .*--input file:///'
reset_state
STUB_UNAME=MSYS_NT-10.0 STUB_CYGPATH_FAIL=1 run pipeline-start-msys-cygpath-fails-starts-nothing 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
if grep -Eq 'start-execution' "$STUB_LOG"; then bad "pipeline-start-msys-cygpath-fails-no-start-execution"; else ok "pipeline-start-msys-cygpath-fails-no-start-execution"; fi
reset_state
STUB_UNAME=MINGW64_NT-10.0 STUB_CYGPATH_OUT=/tmp/not-a-drive-path run pipeline-start-msys-unexpected-conversion-starts-nothing 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
has "pipeline-start-msys-unexpected-conversion-message" 'did not give a Windows drive path'
if grep -Eq 'start-execution' "$STUB_LOG"; then bad "pipeline-start-msys-unexpected-conversion-no-start-execution"; else ok "pipeline-start-msys-unexpected-conversion-no-start-execution"; fi

echo "== K. cleanup.sh: inventory and plan"
no_terraform_mutation() { # no_terraform_mutation <name>: plan -destroy is allowed, apply and state writes are not
  if grep -Eq '^terraform .*(^| )(apply|destroy|import|taint|untaint|force-unlock)( |$)|^terraform .*state (rm|mv|push|replace-provider)' "$STUB_LOG"; then
    bad "$1" "a mutating terraform command was called"
  else
    ok "$1"
  fi
}
no_destroy_plan() { # no_destroy_plan <name>
  if grep -Eq '^terraform .* plan .*-destroy' "$STUB_LOG"; then bad "$1" "a destroy plan was made"; else ok "$1"; fi
}
SESS=""
cl_new_session() { # cl_new_session <test-name>: a fresh session from a real inventory against the stubs
  rm -rf "$R"/.ops/dev/cleanup-*
  run "$1" 0 bash scripts/cleanup.sh inventory
  SESS="$(cd "$R" && ls -d .ops/dev/cleanup-* | head -n 1)"
}
CL_AWS_READ='^aws (sts get-caller-identity|resourcegroupstaggingapi get-resources|s3 ls|kms describe-key|ec2 describe-vpcs|route53 (list-hosted-zones|get-hosted-zone)|logs describe-log-groups|ecr (describe-repositories|list-images)|rds describe-db-cluster|emr list-clusters|stepfunctions list-executions|secretsmanager list-secrets)'
reset_state
run cleanup-no-subcommand 2 bash scripts/cleanup.sh
run cleanup-unknown-subcommand 2 bash scripts/cleanup.sh destroy
run cleanup-bad-env 2 bash scripts/cleanup.sh inventory --env prod
run cleanup-plan-without-mode 2 bash scripts/cleanup.sh plan --session-dir .ops/dev/cleanup-x
run cleanup-bad-zone-id 2 bash scripts/cleanup.sh report --mode full --session-dir .ops/dev/cleanup-x --acknowledge-zone 'bad id'
reset_state
run cleanup-inventory-dry-run 0 bash scripts/cleanup.sh inventory --dry-run
has "cleanup-inventory-dry-run-tagging" '::dry-run:: aws resourcegroupstaggingapi get-resources'
has "cleanup-inventory-dry-run-hosted-zones" '::dry-run:: aws route53 list-hosted-zones'
no_tool_calls "cleanup-inventory-dry-run-no-calls"
[ -z "$(ls -d "$R"/.ops/dev/cleanup-* 2>/dev/null)" ] && ok "cleanup-inventory-dry-run-writes-nothing" || bad "cleanup-inventory-dry-run-writes-nothing"
reset_state
run cleanup-inventory-staging-real-refused 3 bash scripts/cleanup.sh inventory --env staging
no_tool_calls "cleanup-inventory-staging-real-no-calls"
run cleanup-inventory-staging-dry-run 0 bash scripts/cleanup.sh inventory --env staging --dry-run
reset_state
cl_new_session cleanup-inventory-real
INV="$R/$SESS/before-inventory.tsv"
has "cleanup-inventory-bucket-sizes" $'^bucket\tscholarchain-dev-raw-111122223333\tobjects=4 bytes=2048$' "$INV"
has "cleanup-inventory-kms-state" $'^kms\tkey-1111\tstate=Enabled deletion=None$' "$INV"
has "cleanup-inventory-state-listed" $'^state\tmodule\\.stack\\.module\\.ecs\\.aws_ecs_cluster\\.this' "$INV"
hasnt "cleanup-inventory-skips-data-sources" 'aws_caller_identity' "$INV"
has "cleanup-inventory-tagged-listed" $'^tagged\tarn:aws:budgets::' "$INV"
hasnt "cleanup-inventory-no-unknown-section" 'UNKNOWN' "$R/$SESS/before-sections.tsv"
has "cleanup-session-record" '^account=111122223333$' "$R/$SESS/session.env"
has "cleanup-inventory-meta" '^inventory_sha256=[0-9a-f]{64}$' "$R/$SESS/before-inventory-meta.env"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq "$CL_AWS_READ"; then bad "cleanup-inventory-only-read-only-aws-calls" "$(grep -E '^aws ' "$STUB_LOG" | grep -Ev "$CL_AWS_READ" | head -n 3)"; else ok "cleanup-inventory-only-read-only-aws-calls"; fi
if grep -E '^terraform ' "$STUB_LOG" | grep -Evq 'terraform -chdir=infra/terraform/environments/dev (init|state list)'; then bad "cleanup-inventory-terraform-init-and-state-list-only"; else ok "cleanup-inventory-terraform-init-and-state-list-only"; fi
reset_state
run cleanup-inventory-twice-same-session-refused 3 bash scripts/cleanup.sh inventory --session-dir "$SESS"
has "cleanup-inventory-before-is-evidence" 'already has a before inventory'

reset_state
STUB_FAIL=route53 cl_new_session cleanup-inventory-unknown-section
has "cleanup-inventory-unknown-recorded" $'^hosted-zones\tUNKNOWN\t' "$R/$SESS/before-sections.tsv"
has "cleanup-inventory-unknown-warned" 'UNKNOWN sections'
reset_state
run cleanup-plan-unknown-mandatory-refused 3 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
has "cleanup-plan-unknown-mandatory-message" 'mandatory inventory section'
no_destroy_plan "cleanup-plan-unknown-mandatory-no-plan"

reset_state
STUB_ZONES='/hostedzone/Z999FOREIGN\tother.example.\tFalse' cl_new_session cleanup-inventory-foreign-zone
has "cleanup-inventory-foreign-zone-flagged" 'assoc=foreign' "$R/$SESS/before-inventory.tsv"
has "cleanup-inventory-foreign-zone-warning" 'not associated with the environment VPC'
reset_state
run cleanup-plan-foreign-zone-refused 3 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
has "cleanup-plan-foreign-zone-names-the-zone" 'Z999FOREIGN'
no_destroy_plan "cleanup-plan-foreign-zone-no-plan"
reset_state
run cleanup-plan-foreign-zone-acknowledged 0 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS" --acknowledge-zone Z999FOREIGN
reset_state
STUB_ZONES='/hostedzone/Z111AAAAA\tscholarchain.local.\tTrue' cl_new_session cleanup-inventory-env-zone
has "cleanup-inventory-env-zone-associated" 'assoc=env-vpc' "$R/$SESS/before-inventory.tsv"
reset_state
run cleanup-plan-env-zone-needs-no-ack 0 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"

reset_state
cl_new_session cleanup-session-base
reset_state
run cleanup-plan-no-session 3 bash scripts/cleanup.sh plan --mode session --session-dir .ops/dev/cleanup-nope
STUB_GIT_DIRTY=1 run cleanup-plan-dirty-refused 3 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
no_destroy_plan "cleanup-plan-dirty-no-plan"
reset_state
run cleanup-plan-dry-run 0 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS" --dry-run
has "cleanup-plan-dry-run-targets" '::dry-run:: terraform .* plan -destroy .*-target=module\.stack\.module\.network'
no_tool_calls "cleanup-plan-dry-run-no-calls"
[ ! -d "$R/$SESS/plan-session" ] && ok "cleanup-plan-dry-run-writes-nothing" || bad "cleanup-plan-dry-run-writes-nothing"
cp "$R/$SESS/before-inventory-meta.env" "$T/meta.bak"
sed -i 's/^inventory_epoch=.*/inventory_epoch=1/' "$R/$SESS/before-inventory-meta.env"
reset_state
run cleanup-plan-stale-inventory-refused 3 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
has "cleanup-plan-stale-inventory-message" 'older than'
cp "$T/meta.bak" "$R/$SESS/before-inventory-meta.env"
reset_state
STUB_DESTROY_VARIANT=session-with-data run cleanup-plan-session-data-tier-refused 3 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
has "cleanup-plan-session-data-tier-message" 'data-tier'
has "cleanup-plan-session-data-tier-names-table" 'aws_dynamodb_table'
[ ! -f "$R/$SESS/plan-session/plan-manifest.env" ] && ok "cleanup-plan-session-data-tier-no-manifest" || bad "cleanup-plan-session-data-tier-no-manifest"
reset_state
STUB_DESTROY_VARIANT=create run cleanup-plan-must-only-destroy 3 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
reset_state
STUB_DESTROY_VARIANT=outside run cleanup-plan-outside-stack-refused 3 bash scripts/cleanup.sh plan --mode full --session-dir "$SESS"
has "cleanup-plan-outside-stack-message" 'outside module\.stack'
reset_state
# review 01 M1: tf-plan holds no states:ListExecutions. The plan must not need it (stepfunctions answers AccessDenied here).
STUB_FAIL=stepfunctions run cleanup-plan-session-real 0 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
hasnt "cleanup-plan-makes-no-stepfunctions-call" '^aws stepfunctions' "$STUB_LOG"
has "cleanup-plan-prints-running-work-reminder" 'reminder: a session teardown needs no EMR cluster'
PS="$R/$SESS/plan-session"
has "cleanup-plan-session-manifest-mode" '^mode=session$' "$PS/plan-manifest.env"
has "cleanup-plan-session-manifest-destroy" '^destroy=4$' "$PS/plan-manifest.env"
has "cleanup-plan-session-manifest-inventory-sha" '^before_inventory_sha256=[0-9a-f]{64}$' "$PS/plan-manifest.env"
[ "$(awk '{print $1}' "$PS/plan.sha256")" = "$(sha256sum "$PS/plan.tfplan" | awk '{print $1}')" ] && ok "cleanup-plan-session-checksum" || bad "cleanup-plan-session-checksum"
[ "$(grep -E '^terraform .* plan ' "$STUB_LOG" | grep -o -- '-target=' | wc -l | tr -d '[:space:]')" -eq 7 ] && ok "cleanup-plan-session-seven-targets" || bad "cleanup-plan-session-seven-targets"
has "cleanup-plan-lists-resources" '::destroy:: destroy module\.stack\.module\.ecs\.aws_ecs_service\.api'
has "cleanup-plan-prints-token-command" 'DESTROY-SESSION-dev-111122223333'
no_terraform_mutation "cleanup-plan-session-no-mutation"
hasnt "cleanup-never-touches-bootstrap" 'bootstrap' "$STUB_LOG"
reset_state
run cleanup-plan-full-real 0 bash scripts/cleanup.sh plan --mode full --session-dir "$SESS"
PF="$R/$SESS/plan-full"
has "cleanup-plan-full-manifest-destroy" '^destroy=8$' "$PF/plan-manifest.env"
if grep -E '^terraform .* plan ' "$STUB_LOG" | grep -q -- '-target='; then bad "cleanup-plan-full-has-no-targets"; else ok "cleanup-plan-full-has-no-targets"; fi
has "cleanup-plan-full-prints-empty-buckets-command" 'EMPTY-BUCKETS-dev-111122223333'
no_terraform_mutation "cleanup-plan-full-no-mutation"
FULL_SHA="$(sha256sum "$PF/plan.tfplan" | awk '{print $1}')"
SESSION_SHA="$(sha256sum "$PS/plan.tfplan" | awk '{print $1}')"
FULL_MS="$(sha256sum "$PF/plan-manifest.env" | awk '{print $1}')"
SESSION_MS="$(sha256sum "$PS/plan-manifest.env" | awk '{print $1}')"

echo "== K. cleanup.sh: apply, empty-buckets, report"
TOK="DESTROY-FULL-dev-111122223333"
reset_state
run cleanup-apply-dry-run 0 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
has "cleanup-apply-dry-run-saved-plan" '::dry-run:: terraform -chdir=infra/terraform/environments/dev apply -input=false -no-color -lock-timeout=300s /.*/plan\.tfplan'
hasnt "cleanup-apply-dry-run-applies-the-private-copy-not-the-original" '::dry-run:: terraform .*apply .*.ops'
has "cleanup-apply-dry-run-manifest-gate" '::check:: plan-manifest-approved PASS'
has "cleanup-apply-dry-run-last-hash-of-the-copy" "::check:: apply-input-is-approved-copy PASS plan_sha256=$FULL_SHA"
hasnt "cleanup-apply-dry-run-no-auto-approve" 'auto-approve'
has "cleanup-apply-dry-run-token-gate" '::check:: confirmation-token PASS'
has "cleanup-apply-dry-run-bucket-gate" '::dry-run:: aws s3api list-object-versions --bucket scholarchain-dev-raw-111122223333'
has "cleanup-apply-dry-run-after-inventory" '::dry-run:: aws resourcegroupstaggingapi get-resources'
no_tool_calls "cleanup-apply-dry-run-no-calls"
# Review 01 M1: the running-work gate belongs to apply (the cleanup role holds states:ListExecutions) in session mode.
reset_state
run cleanup-apply-session-dry-run 0 bash scripts/cleanup.sh apply --mode session --session-dir "$SESS" --approved-checksum "$SESSION_SHA" --approved-manifest-sha256 "$SESSION_MS" --confirm "DESTROY-SESSION-dev-111122223333" --dry-run
has "cleanup-apply-session-dry-run-gate-lists-executions" '::dry-run:: aws stepfunctions list-executions'
has "cleanup-apply-session-dry-run-gate-lists-clusters" '::dry-run:: aws emr list-clusters --active'
no_tool_calls "cleanup-apply-session-dry-run-no-calls"
reset_state
run cleanup-apply-token-wrong-account 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm DESTROY-FULL-dev-999999999999 --dry-run
has "cleanup-apply-token-wrong-message" 'confirmation token'
no_tool_calls "cleanup-apply-token-wrong-no-calls"
run cleanup-apply-token-of-other-mode 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm DESTROY-SESSION-dev-111122223333 --dry-run
run cleanup-apply-token-of-other-env 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm DESTROY-FULL-staging-111122223333 --dry-run
run cleanup-apply-token-missing 2 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --dry-run
run cleanup-apply-checksum-missing 2 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --confirm "$TOK" --dry-run
run cleanup-apply-checksum-wrong 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$(printf '0%.0s' $(seq 1 64))" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
no_tool_calls "cleanup-apply-checksum-wrong-no-calls"
run cleanup-apply-checksum-of-other-plan 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$SESSION_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
STUB_GIT_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" run cleanup-apply-commit-changed 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
STUB_GIT_DIRTY=1 run cleanup-apply-dirty-tree 3 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
cp "$PF/plan.tfplan" "$T/cplan.bak"
printf 'tampered\n' >>"$PF/plan.tfplan"
run cleanup-apply-tampered-plan 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
cp "$T/cplan.bak" "$PF/plan.tfplan"
printf 'changed\n' >>"$R/infra/terraform/environments/dev/.terraform.lock.hcl"
run cleanup-apply-lock-changed 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
printf 'provider lock\n' >"$R/infra/terraform/environments/dev/.terraform.lock.hcl"
cp "$R/$SESS/before-inventory.tsv" "$T/inv.bak"
printf 'tagged\tarn:aws:sqs:us-east-1:111122223333:extra\t\n' >>"$R/$SESS/before-inventory.tsv"
run cleanup-apply-inventory-changed 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
cp "$T/inv.bak" "$R/$SESS/before-inventory.tsv"
reset_state
run cleanup-apply-real-no-terminal 3 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK"
has "cleanup-apply-real-no-terminal-message" 'human step'
no_tool_calls "cleanup-apply-real-no-terminal-no-calls"
run cleanup-apply-staging-real-refused 3 bash scripts/cleanup.sh apply --env staging --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK"
run cleanup-apply-session-dir-outside-ops 3 bash scripts/cleanup.sh apply --mode full --session-dir /tmp/x --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
EB_FLAGS=(--mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm EMPTY-BUCKETS-dev-111122223333 --dry-run)
rm -f "$R/.ops/dev/evidence-archived.env"
reset_state
run cleanup-empty-no-evidence-refused 3 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}"
has "cleanup-empty-no-evidence-message" 'not recorded as archived'
no_tool_calls "cleanup-empty-no-evidence-no-calls"
run cleanup-empty-with-evidence-flag 0 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}" --evidence-archived s3://archive-bucket/phase12/
[ "$(grep -c 'emptying bucket' "$LAST_OUT")" -eq 3 ] && ok "cleanup-empty-three-data-lake-buckets" || bad "cleanup-empty-three-data-lake-buckets"
hasnt "cleanup-empty-not-the-access-log-bucket" 'emptying bucket .*access'
no_tool_calls "cleanup-empty-dry-run-no-calls"
printf 'archive_location=s3://archive-bucket/phase12/\n' >"$R/.ops/dev/evidence-archived.env"
run cleanup-empty-with-evidence-marker 0 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}"
has "cleanup-empty-marker-location-printed" 'acknowledged: s3://archive-bucket/phase12/'
rm -f "$R/.ops/dev/evidence-archived.env"
run cleanup-empty-token-wrong 4 bash scripts/cleanup.sh empty-buckets --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm DESTROY-FULL-dev-111122223333 --evidence-archived s3://a/b/ --dry-run
run cleanup-empty-checksum-wrong 4 bash scripts/cleanup.sh empty-buckets --mode full --session-dir "$SESS" --approved-checksum "$SESSION_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm EMPTY-BUCKETS-dev-111122223333 --evidence-archived s3://a/b/ --dry-run
run cleanup-empty-session-mode-is-usage-error 2 bash scripts/cleanup.sh empty-buckets --mode session --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm x --dry-run
reset_state
run cleanup-empty-real-no-terminal 3 bash scripts/cleanup.sh empty-buckets --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm EMPTY-BUCKETS-dev-111122223333 --evidence-archived s3://a/b/
no_tool_calls "cleanup-empty-real-no-terminal-no-calls"
reset_state
run cleanup-lib-empty-bucket 0 bash -c 'source scripts/lib/common.sh; source scripts/lib/cleanup-lib.sh; cl_empty_bucket scholarchain-dev-raw-111122223333'
has "cleanup-lib-empty-bucket-verified" '::check:: bucket-empty scholarchain-dev-raw-111122223333 PASS'
has "cleanup-lib-empty-bucket-deleted-versions" '^aws s3api delete-objects --bucket scholarchain-dev-raw-111122223333' "$STUB_LOG"
reset_state
STUB_DELETE_ERRORS=1 run cleanup-lib-empty-bucket-delete-errors 1 bash -c 'source scripts/lib/common.sh; source scripts/lib/cleanup-lib.sh; cl_empty_bucket scholarchain-dev-raw-111122223333'
has "cleanup-lib-empty-bucket-error-reported" 'delete-objects reported errors'

echo "== K2. cleanup.sh: private snapshot, approved manifest, empty-buckets bindings (review 02: M2, m1, m2)"
reset_state
run cleanup-apply-missing-manifest-checksum 2 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --confirm "$TOK" --dry-run
has "cleanup-apply-missing-manifest-checksum-message" 'approved-manifest-sha256'
run cleanup-empty-missing-manifest-checksum 2 bash scripts/cleanup.sh empty-buckets --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --confirm EMPTY-BUCKETS-dev-111122223333 --evidence-archived s3://a/b/ --dry-run
# The manifest is approved by hash: an edit (here: a forever-fresh inventory time) is refused.
cp "$PF/plan-manifest.env" "$T/pf-manifest.bak"
sed -i 's/^before_inventory_epoch=.*/before_inventory_epoch=9999999999/' "$PF/plan-manifest.env"
reset_state
run cleanup-apply-edited-manifest-refused 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
has "cleanup-apply-edited-manifest-message" 'manifest is not the one the human approved'
no_tool_calls "cleanup-apply-edited-manifest-no-calls"
run cleanup-empty-edited-manifest-refused 4 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}" --evidence-archived s3://a/b/
has "cleanup-empty-edited-manifest-message" 'manifest is not the one the human approved'
cp "$T/pf-manifest.bak" "$PF/plan-manifest.env"
# Artifacts the manifest records by hash: plan.txt, plan-actions.tsv, before-sections.tsv.
cp "$PF/plan.txt" "$T/pf-plan-txt.bak"
printf 'extra line\n' >>"$PF/plan.txt"
run cleanup-empty-edited-plan-text-refused 4 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}" --evidence-archived s3://a/b/
has "cleanup-empty-edited-plan-text-message" 'plan\.txt changed'
cp "$T/pf-plan-txt.bak" "$PF/plan.txt"
cp "$PF/plan-actions.tsv" "$T/pf-actions.bak"
printf 'destroy\tmodule.stack.module.x.aws_s3_bucket.y\n' >>"$PF/plan-actions.tsv"
run cleanup-apply-edited-plan-actions-refused 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
has "cleanup-apply-edited-plan-actions-message" 'plan-actions\.tsv changed'
cp "$T/pf-actions.bak" "$PF/plan-actions.tsv"
cp "$R/$SESS/before-sections.tsv" "$T/sections.bak"
printf 'extra\tOK\t\n' >>"$R/$SESS/before-sections.tsv"
run cleanup-apply-edited-before-sections-refused 4 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
has "cleanup-apply-edited-before-sections-message" 'before sections changed'
cp "$T/sections.bak" "$R/$SESS/before-sections.tsv"
# Swapped AFTER the private copy: the git stub hook runs at the clean-tree check, after the copy.
cp "$PF/plan.tfplan" "$T/pf-plan.bak"
cp "$R/$SESS/before-inventory.tsv" "$T/inv.bak2"
cat >"$T/hook-swap-cleanup.sh" <<EOF
printf 'swapped\n' >"$PF/plan.tfplan"
printf 'x=1\n' >>"$PF/plan-manifest.env"
printf 'tagged\tarn:aws:sqs:us-east-1:111122223333:swapped\t\n' >>"$R/$SESS/before-inventory.tsv"
EOF
reset_state
STUB_GIT_HOOK="$T/hook-swap-cleanup.sh" run cleanup-apply-swapped-after-snapshot-not-consumed 0 bash scripts/cleanup.sh apply --mode full --session-dir "$SESS" --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
has "cleanup-apply-swapped-applies-the-approved-bytes" "::check:: apply-input-is-approved-copy PASS plan_sha256=$FULL_SHA"
[ "$(sha256sum "$PF/plan.tfplan" | awk '{print $1}')" != "$FULL_SHA" ] && ok "cleanup-apply-swap-really-happened-on-disk" || bad "cleanup-apply-swap-really-happened-on-disk" "the hook did not change the original"
cp "$T/pf-plan.bak" "$PF/plan.tfplan"
cp "$T/pf-manifest.bak" "$PF/plan-manifest.env"
cp "$T/inv.bak2" "$R/$SESS/before-inventory.tsv"
reset_state
STUB_GIT_HOOK="$T/hook-swap-cleanup.sh" run cleanup-empty-swapped-after-snapshot-not-consumed 0 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}" --evidence-archived s3://a/b/
[ "$(grep -c 'emptying bucket' "$LAST_OUT")" -eq 3 ] && ok "cleanup-empty-swapped-still-empties-only-the-approved-three" || bad "cleanup-empty-swapped-still-empties-only-the-approved-three"
cp "$T/pf-plan.bak" "$PF/plan.tfplan"
cp "$T/pf-manifest.bak" "$PF/plan-manifest.env"
cp "$T/inv.bak2" "$R/$SESS/before-inventory.tsv"
# Symbolic links on the session path are refused.
if mk_symlink "$(basename "$SESS")" "$R/.ops/dev/cleanup-link"; then
  reset_state
  run cleanup-apply-symlinked-session-refused 3 bash scripts/cleanup.sh apply --mode full --session-dir .ops/dev/cleanup-link --approved-checksum "$FULL_SHA" --approved-manifest-sha256 "$FULL_MS" --confirm "$TOK" --dry-run
  has "cleanup-apply-symlinked-session-message" 'symbolic link'
  rm -rf "$R/.ops/dev/cleanup-link"
else
  skip_ok "cleanup-apply-symlinked-session-refused"
fi
# empty-buckets: the before inventory must equal the sha256 recorded in the plan, and be fresh.
printf 'tagged\tarn:aws:sqs:us-east-1:111122223333:extra\t\n' >>"$R/$SESS/before-inventory.tsv"
reset_state
run cleanup-empty-inventory-changed-refused 4 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}" --evidence-archived s3://a/b/
has "cleanup-empty-inventory-changed-message" 'before inventory changed'
no_tool_calls "cleanup-empty-inventory-changed-no-calls"
cp "$T/inv.bak2" "$R/$SESS/before-inventory.tsv"
sleep 1
reset_state
SCHOLARCHAIN_INVENTORY_MAX_AGE_S=0 run cleanup-empty-stale-inventory-refused 3 bash scripts/cleanup.sh empty-buckets "${EB_FLAGS[@]}" --evidence-archived s3://a/b/
has "cleanup-empty-stale-inventory-message" 'older than 0s'
# empty-buckets: a bucket the approved full plan does not destroy is refused before any delete.
reset_state
cl_new_session cleanup-empty-nobucket-base
reset_state
STUB_DESTROY_VARIANT=full-missing-bucket run cleanup-empty-nobucket-plan 0 bash scripts/cleanup.sh plan --mode full --session-dir "$SESS"
NB="$R/$SESS/plan-full"
reset_state
run cleanup-empty-bucket-not-in-plan-refused 3 bash scripts/cleanup.sh empty-buckets --mode full --session-dir "$SESS" --approved-checksum "$(sha256sum "$NB/plan.tfplan" | awk '{print $1}')" --approved-manifest-sha256 "$(sha256sum "$NB/plan-manifest.env" | awk '{print $1}')" --confirm EMPTY-BUCKETS-dev-111122223333 --evidence-archived s3://a/b/ --dry-run
has "cleanup-empty-bucket-not-in-plan-message" 'not destroyed by the approved full plan'
has "cleanup-empty-bucket-not-in-plan-names-it" 'scholarchain-dev-bounded-curated-111122223333'
hasnt "cleanup-empty-bucket-not-in-plan-emptied-nothing" 'emptying bucket'
# empty-buckets: a trailing outputs section with a key named bucket is not read as a destroyed bucket
# (review 03 nit): the plan ends with a destroyed bucket, then "Changes to Outputs" names the curated
# bucket, which the plan does NOT destroy.
reset_state
cl_new_session cleanup-empty-trailing-base
reset_state
STUB_DESTROY_VARIANT=full-trailing-outputs run cleanup-empty-trailing-plan 0 bash scripts/cleanup.sh plan --mode full --session-dir "$SESS"
TO="$R/$SESS/plan-full"
has "cleanup-empty-trailing-plan-has-the-outputs-section" '^Changes to Outputs:' "$TO/plan.txt"
reset_state
run cleanup-empty-trailing-outputs-refused 3 bash scripts/cleanup.sh empty-buckets --mode full --session-dir "$SESS" --approved-checksum "$(sha256sum "$TO/plan.tfplan" | awk '{print $1}')" --approved-manifest-sha256 "$(sha256sum "$TO/plan-manifest.env" | awk '{print $1}')" --confirm EMPTY-BUCKETS-dev-111122223333 --evidence-archived s3://a/b/ --dry-run
has "cleanup-empty-trailing-outputs-message" 'not destroyed by the approved full plan'
has "cleanup-empty-trailing-outputs-names-the-bucket" 'scholarchain-dev-bounded-curated-111122223333'
# empty-buckets: a data-lake bucket of another account is refused.
reset_state
printf '%s\t' arn:aws:s3:::scholarchain-dev-raw-999999999999 >"$STUB_STATE_DIR/tagged.txt"
printf '\n' >>"$STUB_STATE_DIR/tagged.txt"
cl_new_session cleanup-empty-foreign-account-base
reset_state
run cleanup-empty-foreign-account-plan 0 bash scripts/cleanup.sh plan --mode full --session-dir "$SESS"
FB="$R/$SESS/plan-full"
reset_state
run cleanup-empty-foreign-account-refused 3 bash scripts/cleanup.sh empty-buckets --mode full --session-dir "$SESS" --approved-checksum "$(sha256sum "$FB/plan.tfplan" | awk '{print $1}')" --approved-manifest-sha256 "$(sha256sum "$FB/plan-manifest.env" | awk '{print $1}')" --confirm EMPTY-BUCKETS-dev-111122223333 --evidence-archived s3://a/b/ --dry-run
has "cleanup-empty-foreign-account-message" 'outside the session account'

echo "== K3. cleanup report: UNVERIFIED instead of REMOVED when an after-section failed (review 02, M3)"
reset_state
STUB_NEPTUNE='scholarchain-dev-graph\tavailable' STUB_SNAPSHOTS='scholarchain-dev-snap\tmanual\tavailable' STUB_EMR='j-ABC\tscholarchain-dev-run\tRUNNING' \
  STUB_SECRETS='scholarchain/dev/api-keys\tNone' STUB_LOGGROUPS='/scholarchain/dev/api' cl_new_session cleanup-report-unverified-base
printf '%s\t' arn:aws:iam::111122223333:role/scholarchain-dev-tf-apply arn:aws:iam::111122223333:role/scholarchain-dev-tf-cleanup \
  arn:aws:iam::111122223333:policy/scholarchain-dev-stack-boundary arn:aws:budgets::111122223333:budget/scholarchain-project-budget \
  arn:aws:kms:us-east-1:111122223333:key/key-1111 >"$STUB_STATE_DIR/tagged.txt"
printf '\n' >>"$STUB_STATE_DIR/tagged.txt"
has "cleanup-report-unverified-base-has-all-kinds" $'^neptune\tscholarchain-dev-graph\t' "$R/$SESS/before-inventory.tsv"
for spec in "rds|neptune|scholarchain-dev-graph" "rds|snapshot|scholarchain-dev-snap" "emr|emr|j-ABC" \
  "secretsmanager|secret|scholarchain/dev/api-keys" "ecr|ecr|scholarchain-dev-services" "logs|loggroup|/scholarchain/dev/api"; do
  IFS='|' read -r svc kind id <<<"$spec"
  run "cleanup-report-unverified-$kind" 5 env "STUB_FAIL=$svc" STUB_STATE_EMPTY=1 STUB_VPCS_NONE=1 STUB_ECR_REPO=0 STUB_KMS_STATE=PendingDeletion \
    STUB_KMS_DELETION=2026-12-03T00:00:00+00:00 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
  has "cleanup-report-unverified-$kind-line" "::diff:: UNVERIFIED +$kind $id \\|"
  hasnt "cleanup-report-unverified-$kind-is-not-reported-removed" "REMOVED +$kind "
  has "cleanup-report-unverified-$kind-fails-loudly" 'removal is unproven'
  has "cleanup-report-unverified-$kind-in-the-report-file" "^UNVERIFIED +$kind $id " "$R/$SESS/cleanup-report.txt"
done
run cleanup-report-unverified-control-all-sections-read 0 env STUB_STATE_EMPTY=1 STUB_VPCS_NONE=1 STUB_ECR_REPO=0 STUB_KMS_STATE=PendingDeletion \
  STUB_KMS_DELETION=2026-12-03T00:00:00+00:00 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
has "cleanup-report-control-neptune-removed" 'REMOVED +neptune scholarchain-dev-graph'
has "cleanup-report-control-snapshot-removed" 'REMOVED +snapshot scholarchain-dev-snap'
has "cleanup-report-control-emr-removed" 'REMOVED +emr j-ABC'
has "cleanup-report-control-secret-removed" 'REMOVED +secret scholarchain/dev/api-keys'
has "cleanup-report-control-ecr-removed" 'REMOVED +ecr scholarchain-dev-services'
has "cleanup-report-control-loggroup-removed" 'REMOVED +loggroup /scholarchain/dev/api'
hasnt "cleanup-report-control-nothing-unverified" '::diff:: UNVERIFIED'
has "cleanup-report-control-unverified-count-zero" 'UNVERIFIED=0'
# Any UNKNOWN section fails the report, even when no inventoried item depends on it.
reset_state
cl_new_session cleanup-report-unknown-without-items-base
printf '%s\t' arn:aws:kms:us-east-1:111122223333:key/key-1111 >"$STUB_STATE_DIR/tagged.txt"
printf '\n' >>"$STUB_STATE_DIR/tagged.txt"
run cleanup-report-unknown-nonmandatory-section-fails 5 env STUB_FAIL=emr STUB_STATE_EMPTY=1 STUB_VPCS_NONE=1 STUB_ECR_REPO=0 STUB_KMS_STATE=PendingDeletion \
  STUB_KMS_DELETION=2026-12-03T00:00:00+00:00 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
has "cleanup-report-unknown-nonmandatory-section-message" 'removal is unproven.*emr-clusters'
hasnt "cleanup-report-unknown-without-items-nothing-unverified" '::diff:: UNVERIFIED'

reset_state
cl_new_session cleanup-report-full-base
printf '%s\t' arn:aws:iam::111122223333:role/scholarchain-dev-tf-apply arn:aws:iam::111122223333:role/scholarchain-dev-tf-cleanup \
  arn:aws:iam::111122223333:policy/scholarchain-dev-stack-boundary arn:aws:budgets::111122223333:budget/scholarchain-project-budget \
  arn:aws:kms:us-east-1:111122223333:key/key-1111 >"$STUB_STATE_DIR/tagged.txt"
printf '\n' >>"$STUB_STATE_DIR/tagged.txt"
STUB_STATE_EMPTY=1 STUB_VPCS_NONE=1 STUB_ECR_REPO=0 STUB_KMS_STATE=PendingDeletion STUB_KMS_DELETION=2026-12-03T00:00:00+00:00 \
  run cleanup-report-full-ok 0 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
has "cleanup-report-removed-bucket" 'REMOVED +bucket scholarchain-dev-raw-111122223333'
has "cleanup-report-removed-state" 'REMOVED +state module\.stack\.module\.ecs'
has "cleanup-report-remains-kms-pending" 'REMAINS +kms key-1111 \| KMS key pending deletion \(2026-12-03'
has "cleanup-report-remains-bootstrap-role" 'REMAINS +tagged arn:aws:iam::111122223333:role/scholarchain-dev-tf-apply \| bootstrap-owned identity'
has "cleanup-report-remains-budget" 'REMAINS +tagged arn:aws:budgets::.* \| bootstrap-owned project budget'
hasnt "cleanup-report-full-ok-nothing-unexpected" '::diff:: UNEXPECTED'
has "cleanup-report-file-written" '^counts removed=[0-9]+ remains=[0-9]+ unexpected=0 unverified=0$' "$R/$SESS/cleanup-report.txt"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq "$CL_AWS_READ"; then bad "cleanup-report-only-read-only-aws-calls"; else ok "cleanup-report-only-read-only-aws-calls"; fi
reset_state
STUB_NEPTUNE='scholarchain-dev-graph\tavailable' run cleanup-report-full-leftover-flagged 5 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
has "cleanup-report-leftover-neptune" 'UNEXPECTED +neptune scholarchain-dev-graph'
has "cleanup-report-leftover-state" 'UNEXPECTED +state '
has "cleanup-report-leftover-fails-loudly" '::fail:: [0-9]+ UNEXPECTED leftover'
reset_state
STUB_FAIL=route53 run cleanup-report-unknown-section-after 5 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
has "cleanup-report-unknown-section-message" 'removal is unproven'
reset_state
run cleanup-report-dry-run 0 bash scripts/cleanup.sh report --mode full --session-dir "$SESS" --dry-run
no_tool_calls "cleanup-report-dry-run-no-calls"

reset_state
cl_new_session cleanup-report-session-base
STUB_STATE_SESSION_AFTER=1 STUB_VPCS_NONE=1 run cleanup-report-session-ok 0 bash scripts/cleanup.sh report --mode session --session-dir "$SESS"
has "cleanup-report-session-removed-endpoint-module" 'REMOVED +state module\.stack\.module\.network'
has "cleanup-report-session-retains-data-tier" 'REMAINS +bucket scholarchain-dev-raw-111122223333 \| retained by design'
hasnt "cleanup-report-session-nothing-unexpected" '::diff:: UNEXPECTED'
STUB_STATE_SESSION_AFTER=1 STUB_VPCS_NONE=1 STUB_LOGGROUPS='/aws/neptune/scholarchain-dev-graph/audit' run cleanup-report-new-leftover 5 bash scripts/cleanup.sh report --mode session --session-dir "$SESS"
has "cleanup-report-new-leftover-flagged" 'UNEXPECTED +loggroup /aws/neptune/scholarchain-dev-graph/audit \| appeared after'
STUB_STATE_SESSION_AFTER=1 STUB_VPCS_NONE=1 STUB_LOGGROUPS='/aws/neptune/scholarchain-dev-graph/audit' run cleanup-report-leftover-accepted 0 bash scripts/cleanup.sh report --mode session --session-dir "$SESS" --accept-remaining /aws/neptune/scholarchain-dev-graph/audit
has "cleanup-report-leftover-accepted-line" 'REMAINS +loggroup /aws/neptune/scholarchain-dev-graph/audit \| new since'
run cleanup-report-session-network-still-there 5 bash scripts/cleanup.sh report --mode session --session-dir "$SESS"
has "cleanup-report-session-flags-undestroyed-module" 'UNEXPECTED +state module\.stack\.module\.network'
has "cleanup-report-session-flags-vpc" 'UNEXPECTED +vpc vpc-0abc'

echo "== L. run-bounded-pipeline.sh load-fixture-prepare / load-fixture-start (13-I2 item 5)"
export SCHOLARCHAIN_POLL_INTERVAL_S=0
FXC="$R/modules/spark/src/test/resources/smoke-fixture"
FXRUN="run=run_v1_0123456789abcdef0123456789abcdef"
FXPH="s3://scholarchain-smoke-fixture/smoke"
FXTARGET="s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded"
mkdir -p "$FXC/$FXRUN/load-manifests" "$FXC/$FXRUN/nodes" "$FXC/$FXRUN/run"
printf 'ok\n' >"$FXC/$FXRUN/_RUN_SUCCESS"
for m in neptune s3 s3vectors dynamodb; do
  printf '{\n  "target": "%s",\n  "outputRoot": "%s/%s",\n  "tables": []\n}\n' "$m" "$FXPH" "$FXRUN" >"$FXC/$FXRUN/load-manifests/$m.json"
done
printf 'PAR1-synthetic-parquet-bytes-PAR1\n' >"$FXC/$FXRUN/nodes/part-00000.snappy.parquet"
printf '{"root": "%s/%s", "stageMetrics": []}\n' "$FXPH" "$FXRUN" >"$FXC/$FXRUN/run/run-metrics.json"
(cd "$FXC" && find "$FXRUN" -type f | LC_ALL=C sort | while read -r f; do printf '%s  %s\n' "$(sha256sum "$f" | awk '{print $1}')" "$f"; done >SHA256SUMS)
FXN="$(grep -c . "$FXC/SHA256SUMS")"
printf '# Smoke fixture\nS3 root: %s\n' "$FXPH" >"$FXC/README.md"
fx_rewrite_text() { # fx_rewrite_text <dir> <from> <to>: rewrite what SmokeFixtureGenerator.isText rewrites, and nothing else
  find "$1" -type f \( -name '*.json' -o -name '*.txt' -o -name '_RUN_SUCCESS' \) -exec sed -i "s|$2|$3|g" {} +
}
mk_retarget() { # mk_retarget <dir>: a fresh copy in the layout SmokeFixtureGenerator.retarget writes (README.md and SHA256SUMS byte-identical)
  rm -rf "$1"
  mkdir -p "$1"
  cp -r "$FXC/$FXRUN" "$1/"
  cp "$FXC/README.md" "$FXC/SHA256SUMS" "$1/"
  fx_rewrite_text "$1" "$FXPH" "$FXTARGET"
}
FXR="$T/fx-retarget"
mk_retarget "$FXR"
FX_ARGS=(--env dev --fixture-dir "$FXR" --approval-ref phase-13/human-gate.md#fixture)

reset_state
run fixture-prepare-dry-run 0 bash scripts/run-bounded-pipeline.sh load-fixture-prepare "${FX_ARGS[@]}" --dry-run
has "fixture-prepare-readme-keeps-the-placeholder-regression" "scholarchain-smoke-fixture" "$FXR/README.md"
has "fixture-prepare-dry-run-readme-placeholder-passes" '::check:: placeholder-root-absent PASS'
has "fixture-prepare-dry-run-file-set" '::check:: fixture-file-set-equals-committed PASS'
has "fixture-prepare-dry-run-parquet" '::check:: fixture-parquet-equals-committed PASS'
has "fixture-prepare-dry-run-text-only-root" '::check:: fixture-text-differs-only-by-the-s3-root PASS retargeted_files=5'
has "fixture-prepare-dry-run-manifests-root" "::check:: manifests-outputRoot-equals-target PASS root=$FXTARGET/$FXRUN"
no_tool_calls "fixture-prepare-dry-run-no-calls"
[ -z "$(ls -d "$R"/.ops/dev/fixture-load-* 2>/dev/null)" ] && ok "fixture-prepare-dry-run-writes-nothing" || bad "fixture-prepare-dry-run-writes-nothing"
reset_state
run fixture-prepare-no-fixture-dir 2 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --approval-ref phase-13/x
run fixture-prepare-no-approval-ref 2 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXR"
run fixture-prepare-staging-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env staging --fixture-dir "$FXR" --approval-ref phase-13/x
run fixture-prepare-scope-full-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare "${FX_ARGS[@]}" --scope full
STUB_GIT_DIRTY=1 run fixture-prepare-dirty-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare "${FX_ARGS[@]}"
run fixture-prepare-committed-copy-keeps-the-placeholder-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXC" --approval-ref phase-13/x
FXBAD="$T/fx-bad"
mk_retarget "$FXBAD"
printf 'tampered\n' >>"$FXBAD/$FXRUN/nodes/part-00000.snappy.parquet"
run fixture-prepare-tampered-parquet-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
has "fixture-prepare-tampered-parquet-message" 'Parquet file differs from the committed fixture'
mk_retarget "$FXBAD"
printf 'extra\n' >"$FXBAD/$FXRUN/extra.txt"
run fixture-prepare-extra-file-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
has "fixture-prepare-extra-file-message" 'file set'
mk_retarget "$FXBAD"
rm -f "$FXBAD/$FXRUN/_RUN_SUCCESS"
run fixture-prepare-missing-file-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
mk_retarget "$FXBAD"
printf ' ' >>"$FXBAD/$FXRUN/load-manifests/s3.json"
run fixture-prepare-more-than-the-root-changed-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
has "fixture-prepare-more-than-the-root-message" 'by more than the S3 root'
mk_retarget "$FXBAD"
fx_rewrite_text "$FXBAD" "$FXTARGET" "s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=other"
run fixture-prepare-wrong-target-root-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
mk_retarget "$FXBAD"
mkdir -p "$FXBAD/other"
run fixture-prepare-extra-top-level-entry-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
# 13-I2-R1 M3: the top-level documents of the generator layout are verified, and the run-only layout is refused.
mk_retarget "$FXBAD"
rm -f "$FXBAD/README.md"
run fixture-prepare-missing-readme-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
mk_retarget "$FXBAD"
printf 'tampered\n' >>"$FXBAD/README.md"
run fixture-prepare-tampered-readme-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
has "fixture-prepare-tampered-readme-message" 'README.md of the fixture directory differs'
mk_retarget "$FXBAD"
printf '%s  %s\n' "$(printf '2%.0s' $(seq 1 64))" "$FXRUN/x" >>"$FXBAD/SHA256SUMS"
run fixture-prepare-tampered-sums-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir "$FXBAD" --approval-ref phase-13/x
has "fixture-prepare-tampered-sums-message" 'SHA256SUMS of the fixture directory differs'
run fixture-prepare-poll-under-5s-refused 2 env SCHOLARCHAIN_TEST_FAST_POLL=0 SCHOLARCHAIN_POLL_INTERVAL_S=0 bash scripts/run-bounded-pipeline.sh load-fixture-prepare "${FX_ARGS[@]}" --dry-run
has "fixture-prepare-poll-message" 'at least 5 seconds'
run fixture-prepare-loader-timeout-ceiling 2 bash scripts/run-bounded-pipeline.sh load-fixture-prepare "${FX_ARGS[@]}" --loader-timeout-s 7201 --dry-run
reset_state
run fixture-prepare-real 0 bash scripts/run-bounded-pipeline.sh load-fixture-prepare "${FX_ARGS[@]}"
FL_DIR="$(ls -d "$R"/.ops/dev/fixture-load-dev-* | head -n 1)"
FL_REL="${FL_DIR#"$R"/}"
FL_BUNDLE="$(sha256sum "$FL_DIR/approved-bundle.txt" | awk '{print $1}')"
has "fixture-prepare-prints-bundle-checksum" "bundle_sha256=$FL_BUNDLE"
has "fixture-bundle-schema" '^schema=scholarchain-fixture-load-bundle/v1$' "$FL_DIR/approved-bundle.txt"
has "fixture-bundle-target-run-uri" "^target_run_uri=$FXTARGET/$FXRUN\$" "$FL_DIR/approved-bundle.txt"
has "fixture-bundle-three-task-definitions" '^task_definition_vector=arn:aws:ecs:us-east-1:111122223333:task-definition/scholarchain-dev-bounded-vector-loader:3$' "$FL_DIR/approved-bundle.txt"
has "fixture-bundle-loader-order" '^loader_order=run,graph,vector$' "$FL_DIR/approved-bundle.txt"
has "fixture-bundle-subnets" '^subnets=subnet-0aaa1111\+subnet-0bbb2222$' "$FL_DIR/approved-bundle.txt"
has "fixture-bundle-file-count" "^fixture_file_count=$FXN\$" "$FL_DIR/approved-bundle.txt"
has "fixture-bundle-records-run-loader-flag" '^run_loader_flags=--with-summary-texts$' "$FL_DIR/approved-bundle.txt"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws sts get-caller-identity'; then bad "fixture-prepare-only-sts"; else ok "fixture-prepare-only-sts"; fi

reset_state
run fixture-start-no-checksum 2 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL"
reset_state
run fixture-start-wrong-checksum 4 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$(printf '0%.0s' $(seq 1 64))"
no_tool_calls "fixture-start-wrong-checksum-no-calls"
run fixture-start-dir-outside-ops 3 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir /tmp/x --approved-bundle-sha256 "$FL_BUNDLE"
STUB_GIT_DIRTY=1 run fixture-start-dirty-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
STUB_GIT_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" run fixture-start-commit-changed 4 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
run fixture-start-staging-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-start --env staging --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
cp "$FL_DIR/approved-bundle.txt" "$T/fl-bundle.bak"
sed -i 's/^account=.*/account=999999999999/' "$FL_DIR/approved-bundle.txt"
run fixture-start-edited-bundle-refused 4 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
cp "$T/fl-bundle.bak" "$FL_DIR/approved-bundle.txt"
cp "$FL_DIR/fixture-files.sha256" "$T/fl-list.bak"
printf '%s  %s\n' "$(printf '1%.0s' $(seq 1 64))" "$FXRUN/x" >>"$FL_DIR/fixture-files.sha256"
run fixture-start-edited-file-list-refused 4 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
cp "$T/fl-list.bak" "$FL_DIR/fixture-files.sha256"
printf 'changed after prepare\n' >>"$FXR/$FXRUN/_RUN_SUCCESS"
reset_state
run fixture-start-fixture-file-changed-since-prepare 4 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
has "fixture-start-changed-file-message" 'changed since prepare'
if grep -Eq 'put-object|run-task' "$STUB_LOG"; then bad "fixture-start-changed-file-writes-nothing"; else ok "fixture-start-changed-file-writes-nothing"; fi
mk_retarget "$FXR"

reset_state
STUB_S3_EXISTS_SHA="0000000000000000000000000000000000000000000000000000000000000000" run fixture-start-different-content-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
has "fixture-start-different-content-message" 'refusing to overwrite'
if grep -Eq 'put-object|run-task' "$STUB_LOG"; then bad "fixture-start-different-content-writes-nothing"; else ok "fixture-start-different-content-writes-nothing"; fi
reset_state
STUB_LISTED_KEYS="graph/env=dev/scope=bounded/$FXRUN/not-a-fixture-file.parquet" run fixture-start-foreign-object-under-the-run-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
has "fixture-start-foreign-object-message" 'not files of this fixture'
reset_state
STUB_LOADER_RUNNING=1 run fixture-start-loader-already-running-refused 3 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
has "fixture-start-loader-running-message" 'already running'
if grep -Eq 'put-object|run-task' "$STUB_LOG"; then bad "fixture-start-loader-running-writes-nothing"; else ok "fixture-start-loader-running-writes-nothing"; fi
reset_state
run fixture-start-dry-run 0 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE" --dry-run
has "fixture-start-dry-run-put-object" '::dry-run:: aws s3api put-object .*--if-none-match \\\*'
has "fixture-start-dry-run-run-task" '::dry-run:: aws ecs run-task --cluster scholarchain-dev-bounded --task-definition arn:aws:ecs:us-east-1:111122223333:task-definition/scholarchain-dev-bounded-run-loader:3'
no_tool_calls "fixture-start-dry-run-no-calls"

reset_state
run fixture-start-real 0 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
[ "$(wc -l <"$STUB_STATE_DIR/puts.txt" | tr -d '[:space:]')" -eq "$FXN" ] && ok "fixture-start-uploads-every-file-once" || bad "fixture-start-uploads-every-file-once"
if grep -Ev "^graph/env=dev/scope=bounded/$FXRUN/" "$STUB_STATE_DIR/puts.txt" | grep -q .; then bad "fixture-start-uploads-only-below-the-exact-run-prefix"; else ok "fixture-start-uploads-only-below-the-exact-run-prefix"; fi
has "fixture-start-puts-conditional" 's3api put-object --bucket scholarchain-dev-bounded-curated-111122223333 .*--if-none-match' "$STUB_LOG"
[ "$(grep -c '^aws ecs run-task' "$STUB_LOG")" -eq 3 ] && ok "fixture-start-three-loader-tasks" || bad "fixture-start-three-loader-tasks"
ORDER="$(grep -o '"name":"[a-z]*-loader"' "$STUB_STATE_DIR/runtask-overrides.txt" | sed -e 's/"name":"//; s/-loader"//' | tr '\n' ' ')"
[ "$ORDER" = "run graph vector " ] && ok "fixture-start-loader-order-run-graph-vector" || bad "fixture-start-loader-order-run-graph-vector" "got '$ORDER'"
has "fixture-start-loader-command" "\"command\":\\[\"--output-root\",\"$FXTARGET/$FXRUN\"\\]" "$STUB_STATE_DIR/runtask-overrides.txt"
has "fixture-start-run-loader-has-summary-texts-flag" "\"name\":\"run-loader\",\"command\":\\[\"--output-root\",\"$FXTARGET/$FXRUN\",\"--with-summary-texts\"\\]" "$STUB_STATE_DIR/runtask-overrides.txt"
if grep -E '"name":"(graph|vector)-loader"' "$STUB_STATE_DIR/runtask-overrides.txt" | grep -q 'with-summary-texts'; then bad "fixture-start-graph-and-vector-have-no-summary-flag"; else ok "fixture-start-graph-and-vector-have-no-summary-flag"; fi
has "fixture-start-uploads-from-the-private-copy" 'put-object .*--body [^ ]*files/run=' "$STUB_LOG"
if grep -E 'put-object' "$STUB_LOG" | grep -q 'README.md\|SHA256SUMS'; then bad "fixture-start-never-uploads-the-top-level-documents"; else ok "fixture-start-never-uploads-the-top-level-documents"; fi
has "fixture-start-run-task-client-token" '--client-token dev-aaaaaaaaaaaa-.*-run' "$STUB_LOG"
has "fixture-start-loader-checks" '::check:: loader-vector PASS exit=0'
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|s3api (list-objects-v2|head-object|put-object)|ecs (list-tasks|run-task|describe-tasks))'; then bad "fixture-start-no-other-aws-call" "$(grep -E '^aws ' "$STUB_LOG" | grep -Ev '^aws (sts|s3api|ecs)' | head -n 3)"; else ok "fixture-start-no-other-aws-call"; fi
if grep -Eq 'delete|stop-task|terminate|update-' "$STUB_LOG"; then bad "fixture-start-never-deletes-or-stops"; else ok "fixture-start-never-deletes-or-stops"; fi
FLEV="$FL_DIR/fixture-load-evidence.env"
has "fixture-evidence-uploaded-count" "^uploaded_files=$FXN\$" "$FLEV"
has "fixture-evidence-graph-exit" '^graph_exit_code=0$' "$FLEV"
has "fixture-evidence-bundle-sha" "^bundle_sha256=$FL_BUNDLE\$" "$FLEV"
reset_state
STUB_EXIT_GRAPH=8 run fixture-start-graph-exit-8 5 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
has "fixture-start-exit-8-meaning" 'loader-graph FAIL exit=8 \(no Parquet table reader'
[ "$(grep -c '^aws ecs run-task' "$STUB_LOG")" -eq 2 ] && ok "fixture-start-stops-after-the-first-failing-loader" || bad "fixture-start-stops-after-the-first-failing-loader"
has "fixture-evidence-records-the-failure" '^graph_exit_code=8$' "$FLEV"
reset_state
STUB_RUNTASK_FAIL=1 run fixture-start-run-task-failure 5 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "$FL_REL" --approved-bundle-sha256 "$FL_BUNDLE"
has "fixture-start-run-task-failure-message" 'did not start'
sleep 1
reset_state
run fixture-prepare-short-timeout 0 bash scripts/run-bounded-pipeline.sh load-fixture-prepare "${FX_ARGS[@]}" --loader-timeout-s 1
FL_DIR2="$(ls -dt "$R"/.ops/dev/fixture-load-dev-* | head -n 1)"
FL_BUNDLE2="$(sha256sum "$FL_DIR2/approved-bundle.txt" | awk '{print $1}')"
reset_state
STUB_LOADER_STATUS=RUNNING run fixture-start-loader-timeout 6 bash scripts/run-bounded-pipeline.sh load-fixture-start --prepared-dir "${FL_DIR2#"$R"/}" --approved-bundle-sha256 "$FL_BUNDLE2"
has "fixture-start-timeout-not-stopped" 'NOT stopped'
has "fixture-start-timeout-evidence" '^run_status=RUNNING_AT_TIMEOUT$' "$FL_DIR2/fixture-load-evidence.env"
if grep -Eq 'stop-task' "$STUB_LOG"; then bad "fixture-start-timeout-does-not-stop"; else ok "fixture-start-timeout-does-not-stop"; fi
unset SCHOLARCHAIN_POLL_INTERVAL_S

echo "== M. run-experiment.sh (13-I2 item 2)"
mkdir -p "$R/experiments/exp-one"
write_manifest() { # write_manifest <file> [sed expression]: the valid base manifest, optionally edited
  cat >"$1" <<'EOF'
# fixture manifest
schema=scholarchain-experiment-manifest/v1
experiment_id=exp-one
description=Smoke check at the approved scale
environment=dev
region=us-east-1
scope=bounded
dataset_snapshot=dblp-2026-10
config_version=cfg-v1
approval_ref=docs/agent-runs/phase-15/human-gate.md#exp-one
estimated_cost_usd=5.00
max_emr_instances=5
max_concurrent_clients=10
metric_location=s3://scholarchain-dev-bounded-artifact-111122223333/experiments/exp-one/
metric_location=experiments/exp-one/results/
step=smoke --poll-attempts 5
EOF
  if [ -n "${2:-}" ]; then sed -i "$2" "$1"; fi
}
EXPM="experiments/exp-one/experiment.manifest"
write_manifest "$R/$EXPM"
EXP_SHA="$(sha256sum "$R/$EXPM" | awk '{print $1}')"
EXP_Q="Who are the frequent coauthors of Ada Example?"
reset_state
SCHOLARCHAIN_SMOKE_QUESTION="$EXP_Q" run experiment-dry-run-prints-checksum 0 bash scripts/run-experiment.sh --manifest "$EXPM" --dry-run
has "experiment-dry-run-checksum" "manifest_sha256=$EXP_SHA"
has "experiment-dry-run-bounds" '::check:: bounds-within-escalation-rule-6 PASS cost_usd=5.00 emr_instances=5 clients=10 steps=1'
has "experiment-dry-run-step-gets-dry-run" '::dry-run:: aws secretsmanager get-secret-value|::exec:: bash scripts/smoke-test.sh --env dev --poll-attempts 5 --dry-run'
no_tool_calls "experiment-dry-run-no-calls"
[ ! -e "$R/.ops/dev/experiments" ] && ok "experiment-dry-run-writes-nothing" || bad "experiment-dry-run-writes-nothing"
reset_state
run experiment-real-needs-checksum 2 bash scripts/run-experiment.sh --manifest "$EXPM"
run experiment-wrong-checksum 4 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$(printf '0%.0s' $(seq 1 64))"
STUB_GIT_DIRTY=1 run experiment-dirty-tree-refused 3 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA"
STUB_GIT_UNTRACKED=1 run experiment-untracked-manifest-refused 3 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA"
has "experiment-untracked-message" 'not tracked by Git'
STUB_GIT_MODIFIED=1 run experiment-modified-manifest-refused 3 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA"
has "experiment-modified-message" 'differs from HEAD'
run experiment-staging-real-refused 3 bash scripts/run-experiment.sh --manifest "$EXPM" --env staging --approved-manifest-sha256 "$EXP_SHA"
run experiment-path-outside-experiments 3 bash scripts/run-experiment.sh --manifest scripts/check.sh --approved-manifest-sha256 "$EXP_SHA"
run experiment-path-dotdot 3 bash scripts/run-experiment.sh --manifest "experiments/exp-one/../exp-one/experiment.manifest" --approved-manifest-sha256 "$EXP_SHA"
run experiment-absolute-path 3 bash scripts/run-experiment.sh --manifest "$R/$EXPM" --approved-manifest-sha256 "$EXP_SHA"
mk_variant() { # mk_variant <name> <sed expression> <message regex>: a bad manifest must be refused with exit 3
  write_manifest "$R/$EXPM" "$2"
  local sha
  sha="$(sha256sum "$R/$EXPM" | awk '{print $1}')"
  reset_state
  run "experiment-bad-$1" 3 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$sha"
  has "experiment-bad-$1-message" "$3"
  if grep -Eq '^(aws (stepfunctions|s3api|ecs|secretsmanager)|terraform)' "$STUB_LOG"; then bad "experiment-bad-$1-runs-nothing"; else ok "experiment-bad-$1-runs-nothing"; fi
}
mk_variant cost-above-5 's/^estimated_cost_usd=.*/estimated_cost_usd=5.01/' 'outside 0 to 5.00'
mk_variant cost-old-ceiling-10 's/^estimated_cost_usd=.*/estimated_cost_usd=10.00/' 'outside 0 to 5.00'
mk_variant emr-above-5 's/^max_emr_instances=.*/max_emr_instances=6/' 'above the ceiling of 5'
mk_variant clients-above-100 's/^max_concurrent_clients=.*/max_concurrent_clients=101/' 'above 100'
mk_variant unknown-step-kind 's/^step=smoke.*/step=terraform apply/' 'unknown step kind'
mk_variant step-token-injection 's/^step=smoke.*/step=smoke --poll-attempts 5;rm/' 'outside the allowed set'
mk_variant step-apply-token 's/^step=smoke.*/step=verify apply/' 'is not allowed'
# Phase 15 D-03: the read-only scaling-evidence step kind (a positive allowlist of two bounded numbers).
mk_variant scaling-evidence-out-dir-token 's/^step=smoke.*/step=scaling-evidence --out-dir other/' 'is not allowed'
mk_variant scaling-evidence-not-a-number 's/^step=smoke.*/step=scaling-evidence --duration-s abc/' 'whole number'
mk_variant scaling-evidence-given-twice 's/^step=smoke.*/step=scaling-evidence --interval-s 30 --interval-s 60/' 'given twice'
write_manifest "$R/$EXPM" 's/^step=smoke.*/step=scaling-evidence --duration-s 60 --interval-s 15/'
reset_state
run experiment-scaling-evidence-dry-run 0 bash scripts/run-experiment.sh --manifest "$EXPM" --dry-run
has "experiment-scaling-evidence-dry-run-command" '::exec:: bash scripts/collect-scaling-evidence.sh --env dev .*--duration-s 60 --interval-s 15 --dry-run'
no_tool_calls "experiment-scaling-evidence-dry-run-no-calls"
write_manifest "$R/$EXPM"
TPLSHA="$(sha256sum "$R/tpl.json" | awk '{print $1}')"
P_BASE="--snapshot dblp-2026-10 --config-version cfg-v1 --input-template tpl.json --approved-instances 5 --approved-cost-usd 4.50 --size n1=run:v1:aaaaaaaa --approval-ref docs/agent-runs/phase-15/human-gate.md#exp-one --phase all"
P_STEP="step=pipeline template_sha256=$TPLSHA $P_BASE"
mk_variant pipeline-phase-bad-value "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/--phase all/--phase loaders}|" 'must be emr or all'
# Review 03 M1: --phase is required on every pipeline step, and a smoke step may not follow a --phase emr step.
mk_variant pipeline-phase-required "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/ --phase all/}|" 'needs --phase'
mk_variant pipeline-phase-emr-then-smoke "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/--phase all/--phase emr}\nstep=smoke|" 'follows a pipeline step with --phase emr'
mk_variant step-dry-run-token 's/^step=smoke.*/step=smoke --dry-run/' 'the only argument allowed'
mk_variant step-env-override 's/^step=smoke.*/step=smoke --env staging/' 'the only argument allowed'
# 13-I2-R1 M2: positive allowlists; nothing outside them reaches a script.
mk_variant smoke-base-url "s|^step=smoke.*|step=smoke --poll-attempts 5 --base-url http://203.0.113.9:8080|" 'the only argument allowed'
mk_variant smoke-base-url-alone "s|^step=smoke.*|step=smoke --base-url http://203.0.113.9:8080|" 'the only argument allowed'
mk_variant smoke-outputs-file "s|^step=smoke.*|step=smoke --outputs-file other/outputs.json|" 'the only argument allowed'
mk_variant verify-allow-zero-tasks 's/^step=smoke.*/step=verify --allow-zero-tasks/' 'takes no arguments'
mk_variant verify-skip-image-check 's/^step=smoke.*/step=verify --skip-image-check/' 'takes no arguments'
mk_variant verify-reports-dir 's|^step=smoke.*|step=verify --reports-dir other/reports|' 'takes no arguments'
mk_variant verify-outputs-file 's|^step=smoke.*|step=verify --outputs-file other/outputs.json|' 'takes no arguments'
mk_variant pipeline-outputs-file "s|^step=smoke.*|$P_STEP --outputs-file other/outputs.json|" 'is not allowed'
mk_variant pipeline-timeout-s "s|^step=smoke.*|$P_STEP --timeout-s 99999|" 'is not allowed'
mk_variant pipeline-scope "s|^step=smoke.*|$P_STEP --scope full|" 'is not allowed'
mk_variant pipeline-fixture-dir "s|^step=smoke.*|$P_STEP --fixture-dir x|" 'is not allowed'
mk_variant pipeline-template-absolute "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/tpl.json//etc/hosts}|" 'repository-relative'
DOTX='../x.json'
mk_variant pipeline-template-dotdot "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/tpl.json/$DOTX}|" 'repository-relative'
mk_variant pipeline-no-template-sha "s|^step=smoke.*|step=pipeline $P_BASE|" 'needs template_sha256='
mk_variant pipeline-template-sha-not-hex "s|^step=smoke.*|step=pipeline template_sha256=zz $P_BASE|" 'must be 64 lowercase hex'
mk_variant pipeline-approval-ref-differs "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/human-gate.md#exp-one/other-gate.md#y}|" 'is not the manifest approval_ref'
mk_variant pipeline-snapshot-differs "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/--snapshot dblp-2026-10/--snapshot other-snap}|" 'is not the manifest dataset_snapshot'
mk_variant pipeline-config-version-differs "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/--config-version cfg-v1/--config-version cfg-v2}|" 'is not the manifest config_version'
mk_variant pipeline-instances-above-manifest "s|^step=smoke.*|$P_STEP|;s/^max_emr_instances=.*/max_emr_instances=3/" 'exceeds max_emr_instances'
mk_variant pipeline-cost-above-estimate "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/4.50/5.01}|" 'above estimated_cost_usd'
mk_variant pipeline-missing-cost "s|^step=smoke.*|step=pipeline template_sha256=$TPLSHA ${P_BASE/--approved-cost-usd 4.50/}|" 'needs --approved-cost-usd'
# The template is approved content: ignored or untracked, modified, or a different checksum is refused.
write_manifest "$R/$EXPM" "s|^step=smoke.*|$P_STEP|"
EXP_SHAT="$(sha256sum "$R/$EXPM" | awk '{print $1}')"
reset_state
STUB_GIT_UNTRACKED_MATCH=tpl.json run experiment-pipeline-template-untracked-refused 3 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHAT"
has "experiment-pipeline-template-untracked-message" 'template tpl.json is not tracked by Git'
STUB_GIT_MODIFIED_MATCH=tpl.json run experiment-pipeline-template-modified-refused 3 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHAT"
has "experiment-pipeline-template-modified-message" 'template tpl.json differs from HEAD'
cp "$R/tpl.json" "$T/tpl.json.bak"
printf ' ' >>"$R/tpl.json"
run experiment-pipeline-template-edited-after-approval-refused 4 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHAT"
has "experiment-pipeline-template-checksum-message" 'is not the template_sha256 written in the manifest'
cp "$T/tpl.json.bak" "$R/tpl.json"
if grep -Eq '^(aws (stepfunctions|s3api|ecs|secretsmanager)|terraform)' "$STUB_LOG"; then bad "experiment-pipeline-template-refusals-run-nothing"; else ok "experiment-pipeline-template-refusals-run-nothing"; fi
mk_variant unknown-key 's/^scope=bounded/scope=bounded\nextra=1/' "unknown key 'extra'"
mk_variant duplicate-key 's/^scope=bounded/scope=bounded\nscope=bounded/' "duplicate key 'scope'"
mk_variant id-differs-from-dir 's/^experiment_id=.*/experiment_id=exp-two/' 'is not the directory name'
mk_variant region 's/^region=.*/region=eu-west-1/' 'region must be'
mk_variant scope-full 's/^scope=.*/scope=full/' 'scope must be bounded'
mk_variant no-step 's/^step=smoke.*//' 'at least one step'
mk_variant no-metric-location 's/^metric_location=.*//' 'at least one metric_location'
mk_variant metric-location-dotdot 's|^metric_location=experiments/exp-one/results/|metric_location=experiments/../x|' 'may not contain'
mk_variant schema 's/^schema=.*/schema=other/' 'unsupported schema'

write_manifest "$R/$EXPM"
reset_state
SCHOLARCHAIN_SMOKE_QUESTION="$EXP_Q" run experiment-real-smoke 0 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA"
EXPREC="$(ls -d "$R"/.ops/dev/experiments/exp-one-aaaaaaaaaaaa-* | head -n 1)"
has "experiment-record-status" '^status=SUCCEEDED$' "$EXPREC/run-record.env"
has "experiment-record-commit" "^commit=$SHA\$" "$EXPREC/run-record.env"
has "experiment-record-region" '^region=us-east-1$' "$EXPREC/run-record.env"
has "experiment-record-limits" '^limit_estimated_cost_usd=5.00$' "$EXPREC/run-record.env"
has "experiment-record-emr-limit" '^limit_emr_instances=5$' "$EXPREC/run-record.env"
has "experiment-record-clients-limit" '^limit_concurrent_clients=10$' "$EXPREC/run-record.env"
has "experiment-record-start-utc" '^start_utc=20[0-9]{2}-[0-9]{2}-[0-9]{2}T' "$EXPREC/run-record.env"
has "experiment-record-end-utc" '^end_utc=20[0-9]{2}-[0-9]{2}-[0-9]{2}T' "$EXPREC/run-record.env"
has "experiment-record-metric-location" '^metric_location=s3://scholarchain-dev-bounded-artifact-111122223333/experiments/exp-one/$' "$EXPREC/run-record.env"
has "experiment-record-approved-sha" "^approved_manifest_sha256=$EXP_SHA\$" "$EXPREC/run-record.env"
has "experiment-record-step-exit" '^step_1_main_exit=0$' "$EXPREC/run-record.env"
[ "$(sha256sum "$EXPREC/manifest-copy.manifest" | awk '{print $1}')" = "$EXP_SHA" ] && ok "experiment-record-manifest-copy-is-the-approved-one" || bad "experiment-record-manifest-copy-is-the-approved-one"
has "experiment-smoke-took-the-secret-from-the-outputs" 'secretsmanager get-secret-value --secret-id arn:aws:secretsmanager:us-east-1:111122223333:secret:scholarchain/dev/smoke-token-AbCdEf' "$STUB_LOG"
no_terraform_apply "experiment-never-applies"
if grep -Rq "$STUB_TOKEN" "$EXPREC" 2>/dev/null; then bad "experiment-evidence-has-no-bearer-key"; else ok "experiment-evidence-has-no-bearer-key"; fi
write_manifest "$R/$EXPM" 's/^step=smoke.*/step=smoke --poll-attempts 5\nstep=verify/'
EXP_SHA2="$(sha256sum "$R/$EXPM" | awk '{print $1}')"
reset_state
STUB_ABSTAIN=1 SCHOLARCHAIN_SMOKE_QUESTION="$EXP_Q" run experiment-failed-step 5 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA2"
EXPREC2="$(ls -dt "$R"/.ops/dev/experiments/exp-one-aaaaaaaaaaaa-* | head -n 1)"
has "experiment-failed-record-status" '^status=FAILED$' "$EXPREC2/run-record.env"
has "experiment-failed-record-step" '^failed_step=1:smoke$' "$EXPREC2/run-record.env"
hasnt "experiment-failed-later-step-not-run" 'step_2_' "$EXPREC2/run-record.env"
write_manifest "$R/$EXPM" "s|^step=smoke.*|$P_STEP|"
EXP_SHA3="$(sha256sum "$R/$EXPM" | awk '{print $1}')"
reset_state
run experiment-pipeline-step-dry-run 0 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA3" --dry-run
has "experiment-pipeline-dry-run-prepare" '::exec:: bash scripts/run-bounded-pipeline.sh prepare --env dev --snapshot dblp-2026-10'
has "experiment-pipeline-dry-run-flag" 'approval-ref docs/agent-runs/phase-15/human-gate.md#exp-one --phase all --dry-run'
hasnt "experiment-pipeline-template-token-not-passed-on" '::exec:: .*template_sha256'
has "experiment-pipeline-template-check" "::check:: pipeline-template-tracked-unmodified-and-approved PASS template=tpl.json sha256=$TPLSHA"
no_tool_calls "experiment-pipeline-dry-run-no-calls"
# A real pipeline step: prepare, the runner's comparison of the bundle with the manifest, then start.
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run experiment-pipeline-real 0 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA3"
has "experiment-pipeline-bundle-equals-manifest" '::check:: bundle-template-and-provenance-equal-manifest PASS'
EXPREC3="$(ls -dt "$R"/.ops/dev/experiments/exp-one-aaaaaaaaaaaa-* | head -n 1)"
has "experiment-pipeline-record-template-sha" "^step_1_pipeline_template_sha256=$TPLSHA\$" "$EXPREC3/run-record.env"
has "experiment-pipeline-record-status" '^status=SUCCEEDED$' "$EXPREC3/run-record.env"
# The template edited between the runner's check and prepare is caught by the bundle comparison.
cat >"$T/swap-template-hook.sh" <<EOF
n=\$(cat "$T/swap.n" 2>/dev/null || echo 0)
n=\$((n + 1))
echo "\$n" >"$T/swap.n"
if [ "\$n" -eq 2 ]; then printf ' ' >>"$R/tpl.json"; fi
EOF
rm -f "$T/swap.n"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" STUB_GIT_HOOK="$T/swap-template-hook.sh" run experiment-pipeline-template-swapped-before-prepare 4 bash scripts/run-experiment.sh --manifest "$EXPM" --approved-manifest-sha256 "$EXP_SHA3"
has "experiment-pipeline-template-swapped-message" 'bundle template_sha256 is not the template_sha256 approved in the manifest'
if grep -Eq 'start-execution' "$STUB_LOG"; then bad "experiment-pipeline-template-swapped-starts-nothing"; else ok "experiment-pipeline-template-swapped-starts-nothing"; fi
cp "$T/tpl.json.bak" "$R/tpl.json"
write_manifest "$R/$EXPM"

echo "== N. archive-evidence.sh (13-I2 item 3)"
reset_state
run archive-dry-run 0 bash scripts/archive-evidence.sh --dry-run
has "archive-dry-run-lists-plan-checksum" '::dry-run:: copy .*plan\.sha256'
hasnt "archive-dry-run-never-lists-plan-files" 'plan\.tfplan|plan\.txt|plan\.log|tfstate'
no_tool_calls "archive-dry-run-no-calls"
[ ! -e "$R/.ops/evidence" ] && ok "archive-dry-run-writes-nothing" || bad "archive-dry-run-writes-nothing"
# Phase 15 D-03: the EMR step logs of both clusters and the loaders evidence are archived with the pipeline evidence.
mkdir -p "$CT_DIR/emr-logs/j-HHHH1111AAAA/steps/s-AAAA1111"
printf "x
" >"$CT_DIR/loaders-evidence-1.env"
printf 'report
' | gzip >"$CT_DIR/emr-logs/j-HHHH1111AAAA/steps/s-AAAA1111/stdout.gz"
reset_state
run archive-dry-run-with-emr-logs 0 bash scripts/archive-evidence.sh --dry-run
has "archive-dry-run-lists-emr-step-logs" '::dry-run:: copy .*emr-logs/j-HHHH1111AAAA/steps/s-AAAA1111/stdout\.gz'
has "archive-dry-run-lists-loaders-evidence" '::dry-run:: copy .*loaders-evidence-1'
# Review 04 finding 1: a gzipped step log is decompressed before the credential scan; an undecompressable .gz is refused.
mkdir -p "$CT_DIR/emr-logs/j-HHHH1111AAAA/steps/s-BBBB2222"
printf 'key AKIAIOSFODNN7EXAMPLE leaked
' | gzip >"$CT_DIR/emr-logs/j-HHHH1111AAAA/steps/s-BBBB2222/stderr.gz"
reset_state
run archive-gzipped-credential-refused 3 bash scripts/archive-evidence.sh
has "archive-gzipped-credential-names-the-file" 'credential pattern found in .*s-BBBB2222/stderr\.gz'
hasnt "archive-gzipped-credential-never-prints-the-key" 'AKIAIOSFODNN7EXAMPLE'
printf 'not gzip data
' >"$CT_DIR/emr-logs/j-HHHH1111AAAA/steps/s-BBBB2222/stderr.gz"
reset_state
run archive-undecompressable-gz-refused 3 bash scripts/archive-evidence.sh
has "archive-undecompressable-gz-names-the-file" 'credential pattern found in .*s-BBBB2222/stderr\.gz'
rm -rf "$CT_DIR/emr-logs/j-HHHH1111AAAA/steps/s-BBBB2222"
run archive-staging-real-refused 3 bash scripts/archive-evidence.sh --env staging
printf 'key AKIAIOSFODNN7EXAMPLE leaked\n' >"$R/.ops/dev/smoke-leaky.txt"
reset_state
run archive-credential-pattern-refused 3 bash scripts/archive-evidence.sh
has "archive-credential-pattern-names-the-file" 'credential pattern found in smoke/smoke-leaky\.txt'
hasnt "archive-credential-pattern-never-prints-the-key" 'AKIAIOSFODNN7EXAMPLE'
[ ! -e "$R/.ops/evidence" ] && ok "archive-credential-pattern-writes-nothing" || bad "archive-credential-pattern-writes-nothing"
rm -f "$R/.ops/dev/smoke-leaky.txt"
# 13-I2-R1 m1: the AWS SSO token cache fields are credential patterns too.
printf '{"startUrl": "https://x.awsapps.com/start", "accessToken": "abc"}\n' >"$R/.ops/dev/smoke-sso-cache.txt"
reset_state
run archive-sso-token-cache-refused 3 bash scripts/archive-evidence.sh
has "archive-sso-token-names-the-file" 'credential pattern found in smoke/smoke-sso-cache\.txt'
hasnt "archive-sso-token-never-prints-the-value" '"accessToken"'
rm -f "$R/.ops/dev/smoke-sso-cache.txt"
printf '{"refreshToken": "abc"}\n' >"$R/.ops/dev/smoke-sso-refresh.txt"
run archive-sso-refresh-token-refused 3 bash scripts/archive-evidence.sh
rm -f "$R/.ops/dev/smoke-sso-refresh.txt"
# --test-reports and --experiment-dir are confined.
mkdir -p "$T/outside-reports" "$R/.ops/dev/experiments/exp-keep"
printf 'ok\n' >"$T/outside-reports/r.xml"
run archive-test-reports-outside-refused 3 bash scripts/archive-evidence.sh --test-reports "$T/outside-reports" --dry-run
has "archive-test-reports-outside-message" 'must be inside the repository or the ops directory'
run archive-test-reports-dotdot-refused 3 bash scripts/archive-evidence.sh --test-reports "$R/scripts/../.ops/dev/experiments" --dry-run
run archive-experiment-dir-whole-ops-env-refused 3 bash scripts/archive-evidence.sh --experiment-dir .ops/dev --dry-run
has "archive-experiment-dir-ops-env-message" 'must be <env>/experiments/'
printf 'plan output with outputs\n' >"$R/.ops/dev/apply.log"
printf 'step ok\n' >"$R/.ops/dev/experiments/exp-keep/step-1-smoke.log"
printf 'terraform said things\n' >"$R/.ops/dev/experiments/exp-keep/apply.log"
printf 'terraform said things\n' >"$R/.ops/dev/experiments/exp-keep/terraform-crash.log"
run archive-experiment-dir-ok 0 bash scripts/archive-evidence.sh --experiment-dir .ops/dev/experiments/exp-keep --dry-run
has "archive-experiment-dir-keeps-step-log" 'copy .*step-1-smoke\.log'
hasnt "archive-experiment-dir-excludes-apply-log" 'copy .*apply\.log'
hasnt "archive-experiment-dir-excludes-crash-log" 'copy .*crash\.log'
has "archive-apply-log-excluded-by-name" 'excluded by name: .*apply\.log'
rm -f "$R/.ops/dev/apply.log"
rm -rf "$R/.ops/dev/experiments/exp-keep"
# 13-I2-R2 m3: --test-reports is confined to test-report trees; .git, .claude and other paths are refused.
mkdir -p "$R/.claude/reports" "$R/.git/reports" "$R/modules/core/target/test-reports" "$R/tests/tr" "$R/.ops/dev/test-reports"
printf '<testsuite/>\n' >"$R/modules/core/target/test-reports/TEST-a.xml"
printf '<testsuite/>\n' >"$R/tests/tr/TEST-b.xml"
printf '<testsuite/>\n' >"$R/.ops/dev/test-reports/TEST-c.xml"
run archive-test-reports-claude-refused 3 bash scripts/archive-evidence.sh --test-reports .claude/reports --dry-run
has "archive-test-reports-claude-message" 'may not point into \.git, \.claude'
run archive-test-reports-git-refused 3 bash scripts/archive-evidence.sh --test-reports .git/reports --dry-run
run archive-test-reports-other-repo-path-refused 3 bash scripts/archive-evidence.sh --test-reports scripts --dry-run
has "archive-test-reports-other-repo-path-message" 'must be a test-report tree'
run archive-test-reports-ops-env-refused 3 bash scripts/archive-evidence.sh --test-reports .ops/dev --dry-run
has "archive-test-reports-ops-env-message" '<env>/test-reports/'
run archive-test-reports-target-tree-ok 0 bash scripts/archive-evidence.sh --test-reports modules/core/target/test-reports --dry-run
has "archive-test-reports-target-tree-lists-xml" 'copy .*TEST-a\.xml'
STUB_GIT_IGNORED=1 run archive-test-reports-ignored-tests-dir-refused 3 bash scripts/archive-evidence.sh --test-reports tests/tr --dry-run
has "archive-test-reports-ignored-message" 'is git-ignored'
STUB_GIT_IGNORED=0 run archive-test-reports-tests-dir-ok 0 bash scripts/archive-evidence.sh --test-reports tests/tr --dry-run
has "archive-test-reports-tests-dir-lists-xml" 'copy .*TEST-b\.xml'
run archive-test-reports-ops-dir-ok 0 bash scripts/archive-evidence.sh --test-reports .ops/dev/test-reports --dry-run
has "archive-test-reports-ops-dir-lists-xml" 'copy .*TEST-c\.xml'
rm -rf "$R/.claude/reports" "$R/.git/reports" "$R/modules/core/target" "$R/tests/tr" "$R/.ops/dev/test-reports"
rmdir "$R/.git" "$R/.claude" 2>/dev/null || true
# GitHub tokens are credential patterns.
GHTOK="ghp_$(printf 'a%.0s' $(seq 1 36))"
printf 'token %s\n' "$GHTOK" >"$R/.ops/dev/smoke-gh.txt"
run archive-github-token-refused 3 bash scripts/archive-evidence.sh --dry-run
has "archive-github-token-names-the-file" 'credential pattern found in smoke/smoke-gh\.txt'
hasnt "archive-github-token-never-printed" "$GHTOK"
rm -f "$R/.ops/dev/smoke-gh.txt"
printf 'github_pat_%s\n' "$(printf 'b%.0s' $(seq 1 30))" >"$R/.ops/dev/smoke-gh2.txt"
run archive-github-pat-refused 3 bash scripts/archive-evidence.sh --dry-run
rm -f "$R/.ops/dev/smoke-gh2.txt"
# 13-I2-R2 m4: the CloudWatch queries file is scanned.
printf '[{"Id":"m1","Label":"AKIAIOSFODNN7EXAMPLE"}]\n' >"$T/queries-leaky.json"
reset_state
run archive-cloudwatch-queries-credential-refused 3 bash scripts/archive-evidence.sh --cloudwatch-queries "$T/queries-leaky.json" --dry-run
has "archive-cloudwatch-queries-credential-names-the-file" 'credential pattern found in metrics/queries\.json'
if grep -Eq '^aws cloudwatch' "$STUB_LOG"; then bad "archive-cloudwatch-queries-credential-no-call"; else ok "archive-cloudwatch-queries-credential-no-call"; fi
reset_state
run archive-real 0 bash scripts/archive-evidence.sh
AR="$(ls -d "$R"/.ops/evidence/aaaaaaaaaaaa-* | head -n 1)"
(cd "$AR" && sha256sum -c SHA256SUMS >/dev/null 2>&1) && ok "archive-sha256sums-verify" || bad "archive-sha256sums-verify"
has "archive-manifest-commit" "^commit=$SHA\$" "$AR/ARCHIVE.env"
has "archive-manifest-schema" '^schema=scholarchain-evidence-archive/v1$' "$AR/ARCHIVE.env"
has "archive-holds-plan-checksum" 'plan/' "$AR/SHA256SUMS"
has "archive-holds-package-manifest" 'packages/' "$AR/SHA256SUMS"
has "archive-holds-pipeline-bundle" 'pipeline/' "$AR/SHA256SUMS"
has "archive-holds-fixture-load-evidence" 'fixture-load/' "$AR/SHA256SUMS"
has "archive-holds-experiment-record" 'experiments/' "$AR/SHA256SUMS"
has "archive-holds-smoke-evidence" 'smoke/' "$AR/SHA256SUMS"
hasnt "archive-never-holds-plan-files-or-state" '\.tfplan|plan\.txt|plan\.log|\.tfstate|\.env\.|/\.env' "$AR/SHA256SUMS"
[ ! -e "$R/.ops/dev/evidence-archived.env" ] && ok "archive-writes-no-marker-unless-asked" || bad "archive-writes-no-marker-unless-asked"
no_terraform_apply "archive-never-applies"
if grep -E '^aws ' "$STUB_LOG" | grep -q .; then bad "archive-default-makes-no-aws-call"; else ok "archive-default-makes-no-aws-call"; fi
sleep 1
reset_state
run archive-with-marker 0 bash scripts/archive-evidence.sh --write-marker
has "archive-marker-location" '^archive_location=\.ops/evidence/aaaaaaaaaaaa-' "$R/.ops/dev/evidence-archived.env"
has "archive-marker-sums-checksum" '^sha256sums_sha256=[0-9a-f]{64}$' "$R/.ops/dev/evidence-archived.env"
sleep 1
reset_state
run archive-upload-into-the-env-bucket-refused 3 bash scripts/archive-evidence.sh --upload-s3 s3://scholarchain-dev-bounded-artifact-111122223333/evidence/ --approval-ref phase-13/x
run archive-upload-needs-approval-ref 2 bash scripts/archive-evidence.sh --upload-s3 s3://scholarchain-archive-test/evidence/
run archive-upload-needs-a-prefix 2 bash scripts/archive-evidence.sh --upload-s3 s3://scholarchain-archive-test/ --approval-ref phase-13/x
run archive-upload 0 bash scripts/archive-evidence.sh --upload-s3 s3://scholarchain-archive-test/evidence/ --approval-ref phase-13/human-gate.md#archive
AR2="$(ls -dt "$R"/.ops/evidence/aaaaaaaaaaaa-*/ | head -n 1)"
UPN="$(grep -c '^aws s3api put-object' "$STUB_LOG")"
[ "$UPN" -eq "$(( $(grep -c . "$AR2/SHA256SUMS") + 1 ))" ] && ok "archive-upload-every-file-once" || bad "archive-upload-every-file-once" "put-objects=$UPN"
has "archive-upload-never-overwrites" '--if-none-match' "$STUB_LOG"
has "archive-upload-key-prefix" '--bucket scholarchain-archive-test --key evidence/aaaaaaaaaaaa-' "$STUB_LOG"
sleep 1
printf '[{"Id":"m1","MetricStat":{"Metric":{"Namespace":"AWS/ECS","MetricName":"CPUUtilization"},"Period":300,"Stat":"Average"}}]\n' >"$T/queries.json"
reset_state
run archive-cloudwatch 0 bash scripts/archive-evidence.sh --cloudwatch-queries "$T/queries.json" --cloudwatch-hours 6
AR3="$(ls -dt "$R"/.ops/evidence/aaaaaaaaaaaa-*/ | head -n 1)"
[ -s "$AR3/metrics/get-metric-data.json" ] && ok "archive-cloudwatch-export-written" || bad "archive-cloudwatch-export-written"
has "archive-cloudwatch-one-read-call" '^aws cloudwatch get-metric-data --metric-data-queries file://' "$STUB_LOG"
run archive-cloudwatch-bad-hours 2 bash scripts/archive-evidence.sh --cloudwatch-queries "$T/queries.json" --cloudwatch-hours 0

echo "== O. smoke secret default, backend config, check.sh (13-I2 items 1, 4, 6)"
reset_state
SCHOLARCHAIN_SMOKE_QUESTION="$EXP_Q" run smoke-secret-from-the-outputs 0 bash scripts/smoke-test.sh
has "smoke-secret-default-message" 'taken from the outputs key smoke_token_secret_arn'
has "smoke-secret-default-used" 'secretsmanager get-secret-value --secret-id arn:aws:secretsmanager:us-east-1:111122223333:secret:scholarchain/dev/smoke-token-AbCdEf' "$STUB_LOG"
reset_state
SCHOLARCHAIN_SMOKE_QUESTION="$EXP_Q" run smoke-secret-env-wins 0 env SCHOLARCHAIN_SMOKE_KEY_SECRET_ID=scholarchain/dev/other-key bash scripts/smoke-test.sh
has "smoke-secret-env-used" 'secretsmanager get-secret-value --secret-id scholarchain/dev/other-key' "$STUB_LOG"
reset_state
SCHOLARCHAIN_SMOKE_QUESTION="$EXP_Q" run smoke-no-secret-anywhere-refused 3 bash scripts/smoke-test.sh --outputs-file "$T/no-such-outputs.json" --base-url http://127.0.0.1:1
has "smoke-no-secret-message" 'SCHOLARCHAIN_SMOKE_KEY_SECRET_ID is required'
printf 'bucket     = "scholarchain-tfstate-dev-111122223333"\nkey        = "bootstrap/dev/terraform.tfstate"\nkms_key_id = "arn:aws:kms:us-east-1:111122223333:key/abcd"\n' >"$T/dev.s3.tfbackend"
reset_state
run plan-backend-config 0 env "SCHOLARCHAIN_BACKEND_CONFIG=$T/dev.s3.tfbackend" bash scripts/plan.sh
has "plan-backend-config-passed" 'init -input=false -no-color -lockfile=readonly -backend-config=' "$STUB_LOG"
has "plan-backend-config-init-string-kept" 'init -input=false -no-color -lockfile=readonly' "$STUB_LOG"
reset_state
run plan-without-backend-config-unchanged 0 bash scripts/plan.sh
hasnt "plan-no-backend-config-argument" 'backend-config' "$STUB_LOG"
printf 'bucket = "x"\naccess_key = "AKIA"\n' >"$T/bad.s3.tfbackend"
reset_state
run plan-backend-config-with-credentials-refused 3 env "SCHOLARCHAIN_BACKEND_CONFIG=$T/bad.s3.tfbackend" bash scripts/plan.sh
run plan-backend-config-missing-refused 3 env "SCHOLARCHAIN_BACKEND_CONFIG=$T/nope.s3.tfbackend" bash scripts/plan.sh
reset_state
run check-unknown-argument 2 bash scripts/check.sh --nope
reset_state
run check-gates-fail-without-the-repository-files 5 bash scripts/check.sh --skip-sbt
has "check-agent-files-gate-fails" '::check:: agent-files FAIL'
has "check-json-gate-fails" '::check:: json FAIL'
has "check-bash-syntax-gate-passes" '::check:: bash-syntax PASS'
has "check-sbt-skipped" '::check:: sbt SKIPPED'
has "check-summary" '::summary:: agent-files FAIL'
has "check-final-result" '::result:: FAIL script=check.sh code=5'
if grep -Eq '^sbt ' "$STUB_LOG"; then bad "check-skip-sbt-runs-no-sbt"; else ok "check-skip-sbt-runs-no-sbt"; fi

# 13-I2-R3 (D-04): the guard-selftest gate has its own timeout variable. A stub selftest stands in for
# the real one (which takes about 16 minutes); the real selftest is never run here.
printf '#!/usr/bin/env bash\nexit 0\n' >"$R/.claude/hooks/guard-selftest.sh"
reset_state
run check-selftest-default-timeout 5 bash scripts/check.sh --skip-sbt
has "check-selftest-default-2400" 'timeouts: guard-selftest=2400s other-gates=600s'
has "check-selftest-stub-passes" '::check:: guard-selftest PASS'
reset_state
run check-selftest-override-timeout 5 env SCHOLARCHAIN_SELFTEST_TIMEOUT_S=1234 SCHOLARCHAIN_GATE_TIMEOUT_S=77 bash scripts/check.sh --skip-sbt
has "check-selftest-override-honoured" 'timeouts: guard-selftest=1234s other-gates=77s'
reset_state
run check-gate-timeout-does-not-affect-selftest 5 env SCHOLARCHAIN_GATE_TIMEOUT_S=7 bash scripts/check.sh --skip-sbt
has "check-selftest-ignores-gate-variable" 'timeouts: guard-selftest=2400s other-gates=7s'
for v in abc 0 -5 007 1.5 14401 99999 123456; do
  reset_state
  run "check-selftest-invalid-timeout-[$v]" 2 env "SCHOLARCHAIN_SELFTEST_TIMEOUT_S=$v" bash scripts/check.sh --skip-sbt
  has "check-selftest-invalid-message-[$v]" 'SCHOLARCHAIN_SELFTEST_TIMEOUT_S must be a positive integer'
  hasnt "check-selftest-invalid-runs-no-gate-[$v]" '::step:: gate'
done
reset_state
run check-selftest-at-ceiling-accepted 5 env SCHOLARCHAIN_SELFTEST_TIMEOUT_S=14400 bash scripts/check.sh --skip-sbt
has "check-selftest-ceiling-14400" 'timeouts: guard-selftest=14400s'
printf '#!/usr/bin/env bash\nexec sleep 30\n' >"$R/.claude/hooks/guard-selftest.sh"
reset_state
run check-selftest-exceeding-timeout-fails-gate 5 env SCHOLARCHAIN_SELFTEST_TIMEOUT_S=1 bash scripts/check.sh --skip-sbt
has "check-selftest-timeout-reported" '::check:: guard-selftest FAIL \(timed out after 1s\)'
has "check-selftest-timeout-final-result" '::result:: FAIL script=check.sh code=5'
rm -f "$R/.claude/hooks/guard-selftest.sh"

# infra-i3: settings retry (review 01 minor 4), ER step with valid arguments and a double slash in the
# output URI (minor 14), reduced-window order (minor 3).
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-one-size-prepare-for-retry 0 bash scripts/run-bounded-pipeline.sh prepare --env dev --snapshot dblp-2026-10 --config-version cfg-v1 --input-template scripts/pipeline-input-template.json --approved-instances 5 --approved-cost-usd 4.50 --approval-ref phase-12/human-gate.md#pipeline --size n1=run:v1:eeeeeeee "${TPL_PARAMS[@]}"
RT_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
RT_REL="${RT_DIR#"$R"/}"
RT_BUNDLE="$(sha256sum "$RT_DIR/approved-bundle.txt" | awk '{print $1}')"
RT_SHA="$(sha256sum "$RT_DIR/spark-settings/n1.json" | awk '{print $1}')"
reset_state
STUB_S3_EXISTS_SHA="$RT_SHA" run pipeline-start-retry-with-identical-settings-already-there 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$RT_REL" --approved-bundle-sha256 "$RT_BUNDLE"
has "pipeline-start-retry-says-already-uploaded" '::check:: spark-settings-already-uploaded n1'
hasnt "pipeline-start-retry-does-not-put-again" '^aws s3api put-object' "$STUB_LOG"
has "pipeline-start-retry-still-starts-the-execution" '^aws stepfunctions start-execution' "$STUB_LOG"
reset_state
STUB_S3_EXISTS_SHA="$(printf '0%.0s' $(seq 1 64))" run pipeline-start-existing-different-settings-refused 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$RT_REL" --approved-bundle-sha256 "$RT_BUNDLE"
has "pipeline-start-different-settings-message" 'already exist with a different sha256'
hasnt "pipeline-start-different-settings-no-put" '^aws s3api put-object' "$STUB_LOG"
hasnt "pipeline-start-different-settings-no-execution" 'start-execution' "$STUB_LOG"
reset_state
run pipeline-start-fresh-settings-are-put-once 0 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$RT_REL" --approved-bundle-sha256 "$RT_BUNDLE"
[ "$(grep -c '^aws s3api put-object' "$STUB_LOG")" = 1 ] && ok "pipeline-start-fresh-one-put-per-size" || bad "pipeline-start-fresh-one-put-per-size"
has "pipeline-start-put-is-conditional" 'put-object .*--if-none-match' "$STUB_LOG"
rm -rf "$RT_DIR"
reset_state
run pipeline-graph-reduced-window-out-of-order-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param GRAPH_LOAD_SCOPE=reduced --param GRAPH_REDUCED_WINDOW=2023-2020 --dry-run
reset_state
ER_OK=(us-east-1 s3://bkt/curated/env=dev/scope=bounded/run=run_v1_a/ s3://bkt/emr-code/jars/sha/scholarchain-entity-resolution-0.1.0.jar snap sha 2026-11-14T00:00:00Z er-policy-v2)
# mk_stub_java <dir> <version line>: a stub java that prints the line on stderr, as `java -version` does.
mk_stub_java() {
  mkdir -p "$1/bin"
  {
    echo '#!/usr/bin/env bash'
    echo "cat >&2 <<'JV'"
    echo "$2"
    echo 'JV'
  } >"$1/bin/java"
  chmod +x "$1/bin/java"
}
ER_JAVA17="$T/java17"
mk_stub_java "$ER_JAVA17" 'openjdk version "17.0.9" 2023-10-17 LTS'
# n4 (D-38): the two variables are scoped to this block and restored after it (see the end of the block).
ER_SAVED_FALLBACK="${ER_JAVA_FALLBACK_HOMES-__unset__}"
ER_SAVED_JAVA_HOME="${JAVA_HOME-__unset__}"
export ER_JAVA_FALLBACK_HOMES=""
export JAVA_HOME="$ER_JAVA17"
run er-step-valid-arguments-pass-validation-then-stop-at-missing-works 4 bash er-step.sh "${ER_OK[@]}" s3://bkt/curated/env=dev/scope=bounded/run=run_v1_a/entity-resolution/ 1
has "er-step-valid-arguments-reach-the-copy" 'ER-STEP: start'
has "er-step-stops-with-a-clear-message" 'no works files'
run er-step-output-uri-double-slash 2 bash er-step.sh "${ER_OK[@]}" 's3://bkt/o//x/' 1
has "er-step-double-slash-message" 'output uri may not contain'
run er-step-output-uri-dotdot 2 bash er-step.sh "${ER_OK[@]}" 's3://bkt/o/../x/' 1
# Phase 15 D-03: the optional 10th argument is the ER heap, 4g to 10g (default 8g).
run er-step-heap-valid-reaches-the-copy 4 bash er-step.sh "${ER_OK[@]}" s3://bkt/curated/env=dev/scope=bounded/run=run_v1_a/entity-resolution/ 1 8g
run er-step-heap-above-ceiling-refused 2 bash er-step.sh "${ER_OK[@]}" s3://bkt/curated/env=dev/scope=bounded/run=run_v1_a/entity-resolution/ 1 12g
has "er-step-heap-refusal-message" 'bad ER heap'
run er-step-heap-not-a-size-refused 2 bash er-step.sh "${ER_OK[@]}" s3://bkt/curated/env=dev/scope=bounded/run=run_v1_a/entity-resolution/ 1 '8g;id'
run er-step-eleven-arguments-refused 2 bash er-step.sh "${ER_OK[@]}" s3://bkt/curated/env=dev/scope=bounded/run=run_v1_a/entity-resolution/ 1 8g extra
# 15-INC-03 (D-38): ResolveCli is class file 61 and must never be launched by a bare `java` (EMR primary PATH default was Java 8).
ER_SH="$SCRIPTS/../infra/terraform/modules/emr/files/er-step.sh"
if grep -v '^[[:space:]]*#' "$ER_SH" | grep -Eq '(^|[;&|(`]|[[:space:]])java[[:space:]]+["-]'; then bad "er-step-static-no-bare-java" "a bare java invocation remains"; else ok "er-step-static-no-bare-java"; fi
if grep -v '^[[:space:]]*#' "$ER_SH" | grep -E -- ' -cp ' | grep -vq "^\"\$JAVA_BIN\" "; then bad "er-step-static-cp-line-uses-resolved-java" "a -cp launch is not through \$JAVA_BIN"; else ok "er-step-static-cp-line-uses-resolved-java"; fi
ER_ARGS=("${ER_OK[@]}" s3://bkt/curated/env=dev/scope=bounded/run=run_v1_a/entity-resolution/ 1)
mk_stub_java "$T/java8" 'openjdk version "1.8.0_392"'
# Host independence: the refusal message also probes the PATH default `java`, so the refusal cases put a
# stub Java 8 first on PATH (the host's real java, if any, is never run).
ER_PATH_JAVA8="$T/path-java8/bin:$PATH"
mk_stub_java "$T/path-java8" 'openjdk version "1.8.0_001"'
reset_state
PATH="$ER_PATH_JAVA8" JAVA_HOME="$T/java8" run er-step-java8-refused 2 bash er-step.sh "${ER_ARGS[@]}"
has "er-step-java8-message" 'ER-STEP FAIL: no Java 17 or newer found'
has "er-step-java8-reports-found-version" 'major-8'
has "er-step-java8-reports-path-default" "PATH default $T/path-java8/bin/java is major-8"
hasnt "er-step-java8-fails-before-any-copy" 'ER-STEP: start'
no_tool_calls "er-step-java8-makes-no-aws-call"
mk_stub_java "$T/java21" 'openjdk version "21.0.2" 2024-01-16 LTS'
JAVA_HOME="$T/java21" run er-step-java21-proceeds 4 bash er-step.sh "${ER_ARGS[@]}"
has "er-step-java21-resolved-printed" "ER-STEP: java=$T/java21/bin/java"
mk_stub_java "$T/java17b" 'openjdk version "17" 2021-09-14'
JAVA_HOME="$T/java17b" run er-step-java17-bare-version-proceeds 4 bash er-step.sh "${ER_ARGS[@]}"
has "er-step-java17-proceeds-to-copy" 'ER-STEP: start'
JAVA_HOME="$T/java8" ER_JAVA_FALLBACK_HOMES="$T/java17b" run er-step-java8-home-falls-back-to-17 4 bash er-step.sh "${ER_ARGS[@]}"
has "er-step-fallback-resolved" "ER-STEP: java=$T/java17b/bin/java"
PATH="$ER_PATH_JAVA8" JAVA_HOME="" run er-step-no-java-at-all-refused 2 bash er-step.sh "${ER_ARGS[@]}"
has "er-step-no-java-message" 'ER-STEP FAIL: no Java 17 or newer found'
has "er-step-no-java-tried-nothing" 'tried: nothing'
if [ "$ER_SAVED_FALLBACK" = "__unset__" ]; then unset ER_JAVA_FALLBACK_HOMES; else export ER_JAVA_FALLBACK_HOMES="$ER_SAVED_FALLBACK"; fi
if [ "$ER_SAVED_JAVA_HOME" = "__unset__" ]; then unset JAVA_HOME; else export JAVA_HOME="$ER_SAVED_JAVA_HOME"; fi
reset_state
echo "== M. Phase 15 change set 1 / infra-i2 (FIXTURE: stubs only): json readers, ER step arguments, cleanup EMR checks and gate"
reset_state
# 8a: sc_json_get reads pretty-printed and compact outputs; sc_json_pretty makes two-space JSON.
printf '{"emr_max_total_instances":5,"ecs_cluster_name":"c1","emr_code_prefix_uri":"s3://b/emr-code/env=dev/scope=bounded/","nothing":null}\n' >"$R/compact.json"
JG_SRC='source scripts/lib/common.sh; f=compact.json;'
run json-get-compact-number 0 bash -c "$JG_SRC [ \"\$(sc_json_get \$f emr_max_total_instances)\" = 5 ]"
run json-get-compact-string 0 bash -c "$JG_SRC [ \"\$(sc_json_get \$f ecs_cluster_name)\" = c1 ]"
run json-get-compact-s3-uri 0 bash -c "$JG_SRC [ \"\$(sc_json_get \$f emr_code_prefix_uri)\" = 's3://b/emr-code/env=dev/scope=bounded/' ]"
run json-get-compact-null-is-empty 0 bash -c "$JG_SRC [ -z \"\$(sc_json_get \$f nothing)\" ]"
run json-get-pretty-output-still-works 0 bash -c "$JG_SRC sc_json_pretty <\$f >pretty.json; sc_json_get pretty.json ecs_cluster_name | grep -qx c1"
run json-pretty-two-space-indent 0 bash -c "$JG_SRC sc_json_pretty <\$f | grep -Eq '^  \"ecs_cluster_name\":' || ! command -v python3 >/dev/null"
# ER wrapper step: arguments are validated before any AWS call.
reset_state
run er-step-wrong-argument-count 2 bash er-step.sh a b
run er-step-bad-region 2 bash er-step.sh 'us east' s3://b/k/ s3://b/k.jar snap sha 2026-11-14T00:00:00Z er-policy-v2 s3://b/o/ 1
run er-step-run-uri-shell-metachar 2 bash er-step.sh us-east-1 's3://b/k;rm -rf x/' s3://b/k.jar snap sha 2026-11-14T00:00:00Z er-policy-v2 s3://b/o/ 1
run er-step-run-uri-dotdot 2 bash er-step.sh us-east-1 's3://b/k/../x/' s3://b/k.jar snap sha 2026-11-14T00:00:00Z er-policy-v2 s3://b/o/ 1
run er-step-jar-not-a-jar 2 bash er-step.sh us-east-1 s3://b/k/ s3://b/k.txt snap sha 2026-11-14T00:00:00Z er-policy-v2 s3://b/o/ 1
run er-step-bad-decided-at 2 bash er-step.sh us-east-1 s3://b/k/ s3://b/k.jar snap sha 'yesterday' er-policy-v2 s3://b/o/ 1
run er-step-bad-policy 2 bash er-step.sh us-east-1 s3://b/k/ s3://b/k.jar snap sha 2026-11-14T00:00:00Z 'p;x' s3://b/o/ 1
run er-step-bad-attempt 2 bash er-step.sh us-east-1 s3://b/k/ s3://b/k.jar snap sha 2026-11-14T00:00:00Z er-policy-v2 s3://b/o/ 0
run er-step-bad-snapshot 2 bash er-step.sh us-east-1 s3://b/k/ s3://b/k.jar '$(id)' sha 2026-11-14T00:00:00Z er-policy-v2 s3://b/o/ 1
no_tool_calls "er-step-validation-makes-no-aws-call"
# 8d: a terminated EMR cluster is confirmed by describe-cluster; a running one is UNEXPECTED.
CL_PRE='SC_ENV=dev; source scripts/lib/common.sh; source scripts/lib/cleanup-lib.sh; ARN=arn:aws:elasticmapreduce:us-east-1:111122223333:cluster/j-ABC;'
run cleanup-emr-terminated-is-expected 0 bash -c "$CL_PRE CL_AFTER[\"emrcluster|j-ABC\"]=state=TERMINATED; cl_classify session tagged \$ARN ''; [ \"\$CL_CLASS\" = EXPECTED ]"
run cleanup-emr-terminated-with-errors-is-expected 0 bash -c "$CL_PRE CL_AFTER[\"emrcluster|j-ABC\"]=state=TERMINATED_WITH_ERRORS; cl_classify session tagged \$ARN ''; [ \"\$CL_CLASS\" = EXPECTED ]"
run cleanup-emr-running-is-unexpected 0 bash -c "$CL_PRE CL_AFTER[\"emrcluster|j-ABC\"]=state=RUNNING; cl_classify session tagged \$ARN ''; [ \"\$CL_CLASS\" = UNEXPECTED ]"
run cleanup-emr-unread-state-is-unexpected 0 bash -c "$CL_PRE cl_classify session tagged \$ARN ''; [ \"\$CL_CLASS\" = UNEXPECTED ]"
run cleanup-emr-kind-waiting-is-unexpected 0 bash -c "$CL_PRE cl_classify session emrcluster j-ABC state=WAITING; [ \"\$CL_CLASS\" = UNEXPECTED ]"
run cleanup-emr-kind-terminated-is-expected 0 bash -c "$CL_PRE cl_classify session emrcluster j-ABC state=TERMINATED; [ \"\$CL_CLASS\" = EXPECTED ]"
# 8e: the running-work gate (the function is taken from cleanup.sh and run against the stub).
sed -n '/^gate_no_running_work() {/,/^}/p' "$R/scripts/cleanup.sh" >"$R/gate-fn.sh"
GATE_PRE='sc_step() { :; }; sc_warn() { echo "WARN $*" >&2; }; sc_info() { echo "$*"; }; sc_die() { echo "DIE $2" >&2; exit "$1"; }; sc_dry_print() { echo "DRY $*"; }; sc_timeout() { shift; "$@"; }; SC_E_REFUSED=3; SC_AWS_TIMEOUT_S=5; SC_DRY_RUN=0; MODE=session; SC_ENV=dev; SC_REGION=us-east-1; SC_ACCOUNT=111122223333; source gate-fn.sh;'
reset_state
run cleanup-gate-clean-passes 0 bash -c "$GATE_PRE gate_no_running_work"
has "cleanup-gate-clean-says-pass" 'no-running-emr-cluster-or-pipeline-execution PASS'
reset_state
STUB_EMR_GATE=$'j-RUN1	RUNNING' run cleanup-gate-running-cluster-refused 3 bash -c "$GATE_PRE gate_no_running_work"
has "cleanup-gate-names-the-cluster" 'j-RUN1'
has "cleanup-gate-says-what-to-stop" 'terminate-clusters'
reset_state
STUB_SFN_RUNNING='dev-aaaa-20261114' run cleanup-gate-running-execution-refused 3 bash -c "$GATE_PRE gate_no_running_work"
has "cleanup-gate-names-the-execution" 'dev-aaaa-20261114'
# Fail closed (review 01 minor 1): only an explicit StateMachineDoesNotExist counts as destroyed.
reset_state
STUB_SFN_LIST_FAIL=1 run cleanup-gate-listing-access-denied-refused 3 bash -c "$GATE_PRE gate_no_running_work"
has "cleanup-gate-access-denied-message" 'could not list the pipeline executions'
reset_state
STUB_SFN_GONE=1 run cleanup-gate-explicit-state-machine-gone-passes 0 bash -c "$GATE_PRE gate_no_running_work"
has "cleanup-gate-explicit-not-found-says-so" 'does not exist: no pipeline execution can be running'
reset_state
STUB_FAIL=emr run cleanup-gate-emr-listing-denied-refused 3 bash -c "$GATE_PRE gate_no_running_work"
has "cleanup-gate-emr-denied-message" 'could not list the EMR clusters'
reset_state
run cleanup-gate-full-mode-clean-passes 0 bash -c "$GATE_PRE MODE=full; gate_no_running_work"
has "cleanup-gate-full-mode-runs-the-check" 'no-running-emr-cluster-or-pipeline-execution PASS'
# Review 02 minor 2: the gate is NOT skipped in full mode any more.
reset_state
STUB_EMR_GATE=$'j-RUN1	RUNNING	scholarchain-dev-bounded-pipeline-h' run cleanup-gate-full-mode-refuses-a-running-cluster 3 bash -c "$GATE_PRE MODE=full; gate_no_running_work"
has "cleanup-gate-full-mode-names-the-cluster" 'j-RUN1'
reset_state
STUB_SFN_RUNNING='dev-cccc-1' run cleanup-gate-full-mode-refuses-a-running-execution 3 bash -c "$GATE_PRE MODE=full; gate_no_running_work"
# Two clusters (Phase 15 D-03 item 11): H (-pipeline-h) and S (-pipeline-s) are both found, by name.
reset_state
STUB_EMR_GATE=$'j-HHH1	RUNNING	scholarchain-dev-bounded-pipeline-h
j-SSS1	STARTING	scholarchain-dev-bounded-pipeline-s' run cleanup-gate-two-clusters-refused 3 bash -c "$GATE_PRE gate_no_running_work"
has "cleanup-gate-names-cluster-h" 'scholarchain-dev-bounded-pipeline-h'
has "cleanup-gate-names-cluster-s" 'scholarchain-dev-bounded-pipeline-s'
# The gate runs where the caller can read it: inventory (ops-read) and apply (tf-cleanup), not plan.
reset_state
STUB_EMR_GATE=$'j-RUN1	RUNNING' run cleanup-inventory-before-refused-while-a-cluster-runs 3 bash scripts/cleanup.sh inventory
has "cleanup-inventory-refusal-names-the-cluster" 'j-RUN1'
reset_state
STUB_SFN_RUNNING='dev-bbbb-1' run cleanup-inventory-before-refused-while-an-execution-runs 3 bash scripts/cleanup.sh inventory
reset_state
STUB_EMR_GATE=$'j-RUN1	RUNNING' run cleanup-inventory-after-label-not-gated 0 bash scripts/cleanup.sh inventory --label after
has "cleanup-apply-calls-the-gate" 'gate_no_running_work$' "$R/scripts/cleanup.sh"
# Apply-time refusal (review 01 M1): in do_apply the gate runs after the cleanup-role check (the
# identity that holds states:ListExecutions) and before terraform init; do_plan never calls it.
APPLY_ORDER="$(sed -n '/^do_apply() {/,/^}/p' "$R/scripts/cleanup.sh" | grep -n -E 'require_cleanup_role$|gate_no_running_work$|terraform -chdir="\$ENV_DIR" init' | cut -d: -f1 | tr '\n' ' ')"
sed -n '/^do_apply() {/,/^}/p' "$R/scripts/cleanup.sh" | grep -Eq 'require_cleanup_role$' && [ "$(printf '%s' "$APPLY_ORDER" | wc -w | tr -d '[:space:]')" = 3 ] &&
  [ "$(printf '%s' "$APPLY_ORDER" | awk '{ print ($1 < $2 && $2 < $3) ? "ordered" : "wrong" }')" = ordered ] && ok "cleanup-apply-gate-after-role-check-before-init" || bad "cleanup-apply-gate-after-role-check-before-init" "order: $APPLY_ORDER"
hasnt "cleanup-plan-never-calls-the-gate" 'gate_no_running_work' <(sed -n '/^do_plan() {/,/^}/p' "$R/scripts/cleanup.sh")
hasnt "cleanup-gate-never-applies" '^terraform .*(apply|destroy|import|taint)( |$)' "$STUB_LOG"
# 8c: smoke-test.sh defaults to port 18080 and prints the closed-enum abstention reason code.
has "smoke-default-local-port-18080" '^LOCAL_PORT="18080"' "$R/scripts/smoke-test.sh"
has "smoke-prints-abstention-reason-code" 'ABSTAINED reasonCode=' "$R/scripts/smoke-test.sh"
has "smoke-readiness-loop-uses-curl-f" 'curl -fsS --connect-timeout 2' "$R/scripts/smoke-test.sh"
# 8b: plan.sh refuses a HEAD that is not the packaged commit.
has "plan-checks-the-packaged-commit" 'is not the commit that scripts/package.sh packaged' "$R/scripts/plan.sh"

echo "== P. Phase 15 infra-a6 (FIXTURE: stubs only): split size and DTD, Neptune snapshot, restored-graph verify, enqueue hold-out, plan.sh variables"
# --- the dblp-extract step: uncompressed input, split.maxsize (default 8 MiB), dtd-path (derived from the raw prefix).
has "a6-template-input-is-uncompressed" 'input\.dblp-xml=s3://scholarchain-dev-raw-111122223333/subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/size=30k/dblp-subset\.xml",' "$T/ct-flat.json"
hasnt "a6-template-no-gz-dblp-input" 'dblp-subset\.xml\.gz' "$T/ct-flat.json"
has "a6-template-split-maxsize-default" '"-D","mapreduce\.input\.fileinputformat\.split\.maxsize=8388608","-D","scholarchain\.hadoop\.input\.dblp-xml=' "$T/ct-flat.json"
[ "$(grep -o 'fileinputformat\.split\.maxsize=8388608' "$T/ct-flat.json" | wc -l | tr -d '[:space:]')" = 2 ] && ok "a6-template-split-maxsize-once-per-size" || bad "a6-template-split-maxsize-once-per-size"
has "a6-template-dtd-path-once-per-size" 'dblp\.dtd-path=s3://scholarchain-dev-raw-111122223333/raw/dblp/snapshot_date=2026-11-01/dblp\.dtd".*dblp\.dtd-path=s3://scholarchain-dev-raw-111122223333/raw/dblp/snapshot_date=2026-11-01/dblp\.dtd"' "$T/ct-flat.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run a6-prepare-split-size-override 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param HADOOP_SPLIT_MAX_SIZE=4194304
A6_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
tr -d '[:space:]' <"$A6_DIR/input.json" >"$T/a6-flat.json"
has "a6-split-size-override-in-input" 'split\.maxsize=4194304' "$T/a6-flat.json"
has "a6-split-size-override-in-bundle" '^param=HADOOP_SPLIT_MAX_SIZE=4194304$' "$A6_DIR/approved-bundle.txt"
for v in 1000 1048575 134217729 8MiB 0 -1; do
  reset_state
  STUB_PKG_MANIFEST="$PKG_MANIFEST" run "a6-split-size-$v-refused" 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}" --param "HADOOP_SPLIT_MAX_SIZE=$v"
done
has "a6-split-size-refusal-message" 'HADOOP_SPLIT_MAX_SIZE must be a whole number of bytes from 1048576'
# Fail fast: a template whose dblp-extract arguments carry no dtd-path is refused before the bundle exists.
sed '/dblp\.dtd-path=/d' "$R/scripts/pipeline-input-template.json" >"$R/scripts/tpl-nodtd.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run a6-prepare-without-dtd-path-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/tpl-nodtd.json}" "${TPL_PARAMS[@]}"
has "a6-prepare-without-dtd-path-message" 'every size that reads a DBLP file needs -D scholarchain\.hadoop\.dblp\.dtd-path=<s3 URI of dblp\.dtd> \(2 DBLP inputs, 0 dtd-path arguments\)'
sed 's|dblp\.dtd-path={{RAW_DBLP_PREFIX}}dblp\.dtd|dblp.dtd-path={{RAW_DBLP_PREFIX}}dblp.txt|' "$R/scripts/pipeline-input-template.json" >"$R/scripts/tpl-baddtd.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run a6-prepare-dtd-path-not-a-dtd-file-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/tpl-baddtd.json}" "${TPL_PARAMS[@]}"
sed 's|dblp\.dtd-path={{RAW_DBLP_PREFIX}}dblp\.dtd|dblp.dtd-path=file:///tmp/dblp.dtd|' "$R/scripts/pipeline-input-template.json" >"$R/scripts/tpl-localdtd.json"
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run a6-prepare-dtd-path-not-s3-refused 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/tpl-localdtd.json}" "${TPL_PARAMS[@]}"
rm -f "$R/scripts/tpl-nodtd.json" "$R/scripts/tpl-baddtd.json" "$R/scripts/tpl-localdtd.json"

# --- infra-a11 (spark-q1, agent report 85): the Spark step sets every core config key that has no reference value.
for kv in GRAPH_POLICY_VERSION=graph-policy-v1 IDENTITY_POLICY_VERSION=identity-policy-v1 BRIDGE_ALGORITHM=participation-coefficient-v1 \
  BRIDGE_SAMPLE_SIZE=1000 BRIDGE_RANDOM_SEED=-42 QUERY_MAX_GRAPH_LIMIT=100 QUERY_MAX_VECTOR_LIMIT=100 QUERY_MAX_PATH_DEPTH=4; do
  has "a11-spark-env-${kv%%=*}" "\"--conf\",\"spark\\.yarn\\.appMasterEnv\\.SCHOLARCHAIN_${kv%%=*}=${kv#*=}\"" "$T/ct-flat.json"
done
[ "$(grep -o 'appMasterEnv\.SCHOLARCHAIN_GRAPH_POLICY_VERSION=graph-policy-v1' "$T/ct-flat.json" | wc -l | tr -d '[:space:]')" = 2 ] && ok "a11-spark-env-once-per-size" || bad "a11-spark-env-once-per-size"
for name in GRAPH_POLICY_VERSION IDENTITY_POLICY_VERSION BRIDGE_ALGORITHM BRIDGE_SAMPLE_SIZE BRIDGE_RANDOM_SEED QUERY_MAX_GRAPH_LIMIT QUERY_MAX_VECTOR_LIMIT QUERY_MAX_PATH_DEPTH; do
  TPL_WITHOUT=()
  for kv in "${TPL_PARAMS[@]}"; do
    case "$kv" in --param | "$name"=*) continue ;; esac
    TPL_WITHOUT+=(--param "$kv")
  done
  reset_state
  STUB_PKG_MANIFEST="$PKG_MANIFEST" run "a11-missing-$name-refused" 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_WITHOUT[@]}"
  has "a11-missing-$name-names-it" "$name"
done
tpl_override() { # tpl_override NAME=VALUE...: TPL_OV = TPL_PARAMS with those names replaced
  local o n kv
  TPL_OV=()
  for kv in "${TPL_PARAMS[@]}"; do
    [ "$kv" != --param ] || continue
    n="${kv%%=*}"
    for o in "$@"; do [ "${o%%=*}" != "$n" ] || continue 2; done
    TPL_OV+=(--param "$kv")
  done
  for o in "$@"; do TPL_OV+=(--param "$o"); done
}
for bad in GRAPH_POLICY_VERSION=-v1 GRAPH_POLICY_VERSION=a:b GRAPH_POLICY_VERSION=a/b IDENTITY_POLICY_VERSION=0123456789012345678901234567890123456789012345678901234567890123x \
  BRIDGE_ALGORITHM=participation-coefficient-v2 BRIDGE_ALGORITHM=.x BRIDGE_SAMPLE_SIZE=0 BRIDGE_SAMPLE_SIZE=1.5 BRIDGE_SAMPLE_SIZE=-3 BRIDGE_RANDOM_SEED=1.5 BRIDGE_RANDOM_SEED=abc BRIDGE_RANDOM_SEED=--1 \
  QUERY_MAX_GRAPH_LIMIT=0 QUERY_MAX_VECTOR_LIMIT=1e3 QUERY_MAX_PATH_DEPTH=-4; do
  reset_state
  tpl_override "$bad"
  STUB_PKG_MANIFEST="$PKG_MANIFEST" run "a11-bad-$(printf '%s' "$bad" | cksum | cut -d' ' -f1)-refused" 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_OV[@]}"
  has "a11-bad-$(printf '%s' "$bad" | cksum | cut -d' ' -f1)-names-the-param" "${bad%%=*} must be"
done
reset_state
tpl_override "GRAPH_POLICY_VERSION="
STUB_PKG_MANIFEST="$PKG_MANIFEST" run a11-empty-param-value-refused 2 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_OV[@]}"
reset_state
tpl_override QUERY_MAX_PATH_DEPTH=6 BRIDGE_RANDOM_SEED=7
STUB_PKG_MANIFEST="$PKG_MANIFEST" run a11-prepare-with-other-values 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_OV[@]}"
A11_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
has "a11-bundle-records-the-policy-param" '^param=GRAPH_POLICY_VERSION=graph-policy-v1$' "$A11_DIR/approved-bundle.txt"
has "a11-bundle-records-the-bridge-seed" '^param=BRIDGE_RANDOM_SEED=' "$A11_DIR/approved-bundle.txt"
has "a11-check-printed" '::check:: spark-core-config-params PASS'

# --- enqueue: the hold-out modulus is required; --only-holdout is experiment C.
reset_state
run a6-enqueue-without-modulus-refused 2 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000
has "a6-enqueue-without-modulus-message" 'enqueue needs --holdout-modulus N'
run a6-enqueue-only-holdout-without-modulus-refused 2 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --only-holdout
for v in 1 0 1001 x11 11.5; do
  run "a6-enqueue-modulus-$v-refused" 2 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus "$v"
done
reset_state
run a6-enqueue-s1-excludes-holdout 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11
has "a6-enqueue-s1-command-modulus-only" '"--max-items","5000","--holdout-modulus","11"\]'
hasnt "a6-enqueue-s1-command-has-no-only-holdout" 'only-holdout"'
no_tool_calls "a6-enqueue-s1-print-mode-no-calls"
run a6-enqueue-experiment-c-only-holdout 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11 --only-holdout
has "a6-enqueue-c-command" '"--max-items","5000","--holdout-modulus","11","--only-holdout"\]'
has "a6-enqueue-c-rerun-hint-keeps-the-flags" '--holdout-modulus 11 --only-holdout --execute'
run a6-enqueue-c-with-ignore-stored 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11 --only-holdout --ignore-stored
has "a6-enqueue-c-ignore-stored-order" '"--holdout-modulus","11","--only-holdout","--ignore-stored"\]'
reset_state
run a6-enqueue-c-execute 0 bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir "$ENQ_RUN" --max-items 5000 --holdout-modulus 11 --only-holdout --execute
has "a6-enqueue-c-execute-overrides-recorded" '"--holdout-modulus","11","--only-holdout"' "$STUB_STATE_DIR/runtask-overrides.txt"

# --- plan.sh: the two Neptune variables are allowlisted, nothing else is.
reset_state
run a6-plan-set-var-keep-final-snapshot 0 bash scripts/plan.sh --dry-run --set-var keep_final_snapshot=true
has "a6-plan-keep-final-snapshot-passed" '::dry-run:: terraform .*plan .*-var keep_final_snapshot=true'
no_tool_calls "a6-plan-keep-final-snapshot-dry-run-no-calls"
run a6-plan-set-var-keep-final-snapshot-bad-value 2 bash scripts/plan.sh --dry-run --set-var keep_final_snapshot=yes
run a6-plan-set-var-snapshot-identifier 0 bash scripts/plan.sh --dry-run --set-var neptune_snapshot_identifier=scholarchain-dev-bounded-graph-final-20261115093000
has "a6-plan-snapshot-identifier-passed" '::dry-run:: terraform .*plan .*-var neptune_snapshot_identifier=scholarchain-dev-bounded-graph-final-20261115093000'
hasnt "a6-plan-snapshot-identifier-no-apply" '::dry-run:: .*(apply|destroy)'
run a6-plan-both-neptune-variables 0 bash scripts/plan.sh --dry-run --set-var keep_final_snapshot=false --set-var neptune_snapshot_identifier=scholarchain-dev-bounded-graph-final-20261115093000
for v in "neptune_snapshot_identifier=arn:aws:rds:us-east-1:111122223333:cluster-snapshot:scholarchain-dev-x" "neptune_snapshot_identifier=scholarchain-staging-bounded-graph-final-1" \
  "neptune_snapshot_identifier=other-snapshot" "neptune_snapshot_identifier=scholarchain-dev-Upper" "neptune_snapshot_identifier=" "neptune_snapshot_identifier=scholarchain-dev-x;rm" \
  "skip_final_snapshot=true" "protect_stateful=true"; do
  run "a6-plan-set-var-refused-${v%%=*}-$(printf '%s' "${v#*=}" | cksum | cut -d' ' -f1)" 2 bash scripts/plan.sh --dry-run --set-var "$v"
done

# --- verify-restored-graph: the S1 load report against the restored counts (read only).
mk_report() { # mk_report <file> <layout pretty|compact> <env> [node-researcher] [edge-coauthor]
  local f="$1" layout="$2" envn="$3" nr="${4:-1200}" ec="${5:-3400}"
  if [ "$layout" = pretty ]; then
    cat >"$f" <<EOF
{
  "report": "graph-load-report-v1",
  "environment": "$envn",
  "runScope": "bounded",
  "windows": [
    "2015-2018",
    "2015-2023"
  ],
  "pointerGeneration": 1,
  "metrics": {
    "event": "graph-load-metrics",
    "runId": "run:v1:aaaaaaaa",
    "mode": "bulk",
    "loadScope": "full",
    "scopeReduced": false,
    "recordsPerJob": 100000,
    "tableRows": {
      "nodes/researchers": $nr,
      "edges/coauthor": $ec
    },
    "labels": [
      {
        "kind": "node",
        "label": "Researcher",
        "inRun": $nr,
        "sent": $nr,
        "skippedByScope": 0
      },
      {
        "kind": "node",
        "label": "Work",
        "inRun": 5000,
        "sent": 5000,
        "skippedByScope": 0
      },
      {
        "kind": "edge",
        "label": "COAUTHORED_WITH",
        "inRun": $ec,
        "sent": $ec,
        "skippedByScope": 0
      },
      {
        "kind": "edge",
        "label": "AUTHORED",
        "inRun": 9000,
        "sent": 8000,
        "skippedByScope": 1000
      }
    ],
    "bulkLoadJobs": {
      "count": 2,
      "failed": 0,
      "perJob": [
        {
          "batchId": "b1",
          "records": 100000,
          "durationMillis": 1.0E7,
          "polls": 3,
          "outcome": "LOAD_COMPLETED"
        }
      ]
    }
  }
}
EOF
  else
    printf '{"report":"graph-load-report-v1","environment":"%s","runScope":"bounded","metrics":{"labels":[{"kind":"node","label":"Researcher","inRun":%s,"sent":%s,"skippedByScope":0},{"kind":"node","label":"Work","inRun":5000,"sent":5000.0,"skippedByScope":0},{"kind":"edge","label":"COAUTHORED_WITH","inRun":%s,"sent":%s,"skippedByScope":0},{"kind":"edge","label":"AUTHORED","inRun":9000,"sent":8.0E3,"skippedByScope":1000}],"bulkLoadJobs":{"count":1,"perJob":[{"batchId":"b1","records":1}]}}}\n' "$envn" "$nr" "$nr" "$ec" "$ec" >"$f"
  fi
}
mk_counts() { # mk_counts <file> [researcher] [work] [coauthor] [authored]
  printf '# restored counts\nnode\tResearcher\t%s\nnode\tWork\t%s\nedge\tCOAUTHORED_WITH\t%s\nedge\tAUTHORED\t%s\n' "${2:-1200}" "${3:-5000}" "${4:-3400}" "${5:-8000}" >"$1"
}
mk_report "$T/rep-pretty.json" pretty dev
mk_report "$T/rep-compact.json" compact dev
mk_report "$T/rep-staging.json" pretty staging
mk_counts "$T/counts-ok.tsv"
VR=(bash scripts/run-bounded-pipeline.sh verify-restored-graph --env dev)
reset_state
run a6-verify-match-pretty 0 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-ok.tsv"
has "a6-verify-match-label-pass" '::check:: restored-graph-count node Researcher PASS expected=1200 restored=1200'
has "a6-verify-match-skipped-by-scope-is-not-expected" '::check:: restored-graph-count edge AUTHORED PASS expected=8000 restored=8000'
has "a6-verify-match-total-nodes" '::check:: restored-graph-total node PASS expected=6200 restored=6200'
has "a6-verify-match-total-edges" '::check:: restored-graph-total edge PASS expected=11400 restored=11400'
has "a6-verify-match-final-check" '::check:: restored-graph-matches-s1-load-metrics PASS'
no_tool_calls "a6-verify-local-report-makes-no-cloud-call"
reset_state
run a6-verify-match-compact-layout-and-float-numbers 0 "${VR[@]}" --load-report "$T/rep-compact.json" --restored-counts "$T/counts-ok.tsv"
has "a6-verify-compact-float-sent-read" '::check:: restored-graph-count edge AUTHORED PASS expected=8000 restored=8000'
has "a6-verify-compact-float-whole-read" '::check:: restored-graph-count node Work PASS expected=5000 restored=5000'
# infra-a7 (storage report 71): the expected count is inRun - skippedByScope, never `sent`; the report writes kind `relationship`.
printf '{"report":"graph-load-report-v1","environment":"dev","runScope":"bounded","metrics":{"labels":[{"kind":"node","label":"Researcher","inRun":1200,"sent":0,"skippedByScope":0},{"kind":"node","label":"Work","inRun":5000,"sent":300,"skippedByScope":0},{"kind":"relationship","label":"COAUTHORED_WITH","inRun":3400,"sent":0,"skippedByScope":0},{"kind":"relationship","label":"AUTHORED","inRun":9000,"sent":10,"skippedByScope":1000}]}}
' >"$T/rep-rerun.json"
reset_state
run a7-verify-rerun-sent-below-inrun-uses-inrun 0 "${VR[@]}" --load-report "$T/rep-rerun.json" --restored-counts "$T/counts-ok.tsv"
has "a7-verify-rerun-node-from-inrun" '::check:: restored-graph-count node Researcher PASS expected=1200 restored=1200'
has "a7-verify-relationship-is-edge" '::check:: restored-graph-count edge COAUTHORED_WITH PASS expected=3400 restored=3400'
has "a7-verify-skipped-by-scope-subtracted" '::check:: restored-graph-count edge AUTHORED PASS expected=8000 restored=8000'
has "a7-verify-total-edges-from-inrun" '::check:: restored-graph-total edge PASS expected=11400 restored=11400'
mk_counts "$T/counts-zero.tsv" 0 0 0 0
run a7-verify-sent-value-is-not-the-expectation 5 "${VR[@]}" --load-report "$T/rep-rerun.json" --restored-counts "$T/counts-zero.tsv"
sed 's/"kind": "edge"/"kind": "relationship"/' "$T/rep-pretty.json" >"$T/rep-pretty-rel.json"
run a7-verify-pretty-relationship-layout 0 "${VR[@]}" --load-report "$T/rep-pretty-rel.json" --restored-counts "$T/counts-ok.tsv"
# A difference in one label, a missing label, an extra label, and an empty graph are each refused with exit 5.
mk_counts "$T/counts-less.tsv" 1199
run a6-verify-one-label-differs 5 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-less.tsv"
has "a6-verify-differs-names-the-label" '::check:: restored-graph-count node Researcher FAIL expected=1200 restored=1199'
has "a6-verify-differs-total-fails" '::check:: restored-graph-total node FAIL expected=6200 restored=6199'
has "a6-verify-differs-falls-back-to-reload" 'Fall back to \(a\): bash scripts/run-bounded-pipeline.sh start-loaders --loaders-attempt 2'
hasnt "a6-verify-differs-no-final-pass" 'restored-graph-matches-s1-load-metrics PASS'
printf 'node\tResearcher\t1200\nnode\tWork\t5000\nedge\tCOAUTHORED_WITH\t3400\n' >"$T/counts-missing.tsv"
run a6-verify-label-missing 5 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-missing.tsv"
has "a6-verify-missing-label-line" '::check:: restored-graph-count edge AUTHORED FAIL expected=8000 restored=missing'
mk_counts "$T/counts-extra.tsv"
printf 'node\tVenue\t12\n' >>"$T/counts-extra.tsv"
run a6-verify-extra-label 5 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-extra.tsv"
has "a6-verify-extra-label-line" '::check:: restored-graph-count node Venue FAIL expected=none restored=12'
mk_counts "$T/counts-empty-graph.tsv" 0 0 0 0
run a6-verify-empty-restored-graph 5 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-empty-graph.tsv"
# Inputs that cannot be trusted are refused (exit 3 or 2) and nothing is compared.
: >"$T/counts-blank.tsv"
printf '# only a comment\n' >"$T/counts-comment.tsv"
run a6-verify-empty-counts-file-refused 3 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-blank.tsv"
run a6-verify-comment-only-counts-refused 3 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-comment.tsv"
printf 'node\tResearcher\tmany\n' >"$T/counts-bad-number.tsv"
run a6-verify-non-numeric-count-refused 3 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-bad-number.tsv"
printf 'vertex\tResearcher\t1\n' >"$T/counts-bad-kind.tsv"
run a6-verify-unknown-kind-refused 3 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-bad-kind.tsv"
printf 'node\tResearcher\t1\nnode\tResearcher\t2\n' >"$T/counts-dup.tsv"
run a6-verify-duplicate-label-refused 3 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-dup.tsv"
run a6-verify-report-of-another-environment-refused 3 "${VR[@]}" --load-report "$T/rep-staging.json" --restored-counts "$T/counts-ok.tsv"
printf '{"report":"something-else","environment":"dev","runScope":"bounded"}\n' >"$T/rep-wrong.json"
run a6-verify-not-a-load-report-refused 3 "${VR[@]}" --load-report "$T/rep-wrong.json" --restored-counts "$T/counts-ok.tsv"
printf '{"report":"graph-load-report-v1","environment":"dev","runScope":"bounded","metrics":{"labels":[]}}\n' >"$T/rep-nolabels.json"
run a6-verify-report-without-labels-refused 3 "${VR[@]}" --load-report "$T/rep-nolabels.json" --restored-counts "$T/counts-ok.tsv"
run a6-verify-missing-report-file-refused 3 "${VR[@]}" --load-report "$T/nope.json" --restored-counts "$T/counts-ok.tsv"
run a6-verify-missing-counts-file-refused 3 "${VR[@]}" --load-report "$T/rep-pretty.json" --restored-counts "$T/nope.tsv"
run a6-verify-needs-both-arguments 2 "${VR[@]}" --load-report "$T/rep-pretty.json"
run a6-verify-staging-real-refused 3 bash scripts/run-bounded-pipeline.sh verify-restored-graph --env staging --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-ok.tsv"
# The S3 forms: the newest object of the load-reports prefix (read only: list, then one copy to stdout).
REPPFX="s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/load-reports/run:v1:aaaaaaaa/"
reset_state
STUB_LISTED_KEYS="graph/env=dev/scope=bounded/staging/load-reports/run:v1:aaaaaaaa/20261115T093000Z.json" STUB_S3_CP_FILE="$T/rep-pretty.json" \
  run a6-verify-s3-prefix-match 0 "${VR[@]}" --load-report "$REPPFX" --restored-counts "$T/counts-ok.tsv"
has "a6-verify-s3-prefix-newest-object" 'newest load report: s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/load-reports/run:v1:aaaaaaaa/20261115T093000Z\.json'
has "a6-verify-s3-prefix-lists" '^aws s3api list-objects-v2 --bucket scholarchain-dev-bounded-curated-111122223333 --prefix graph/env=dev/scope=bounded/staging/load-reports/run:v1:aaaaaaaa/ ' "$STUB_LOG"
has "a6-verify-s3-copies-to-stdout" '^aws s3 cp s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/load-reports/run:v1:aaaaaaaa/20261115T093000Z\.json -$' "$STUB_LOG"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|s3api list-objects-v2|s3 cp [^ ]+ -$)'; then bad "a6-verify-s3-only-read-calls" "$(grep -E '^aws ' "$STUB_LOG" | head -n 5 | tr '\n' ';')"; else ok "a6-verify-s3-only-read-calls"; fi
if grep -Eq 'put-object|delete|terminate|start-execution|run-task|restore|create-db' "$STUB_LOG"; then bad "a6-verify-s3-no-write-call"; else ok "a6-verify-s3-no-write-call"; fi
reset_state
STUB_LISTED_KEYS="graph/env=dev/scope=bounded/staging/load-reports/run:v1:aaaaaaaa/20261115T093000Z.json" STUB_S3_CP_FILE="$T/rep-pretty.json" \
  run a6-verify-s3-exact-object-match 0 "${VR[@]}" --load-report "${REPPFX}20261115T093000Z.json" --restored-counts "$T/counts-ok.tsv"
hasnt "a6-verify-s3-exact-object-does-not-list" '^aws s3api list-objects-v2' "$STUB_LOG"
reset_state
STUB_LISTED_KEYS="None" STUB_S3_CP_FILE="$T/rep-pretty.json" run a6-verify-s3-no-report-object-refused 3 "${VR[@]}" --load-report "$REPPFX" --restored-counts "$T/counts-ok.tsv"
has "a6-verify-s3-no-report-message" 'the restore is NOT verified'
reset_state
STUB_LISTED_KEYS="graph/env=dev/scope=bounded/staging/load-reports/run:v1:aaaaaaaa/20261115T093000Z.json" STUB_S3_CP_FILE="$T/rep-pretty.json" \
  run a6-verify-s3-mismatch 5 "${VR[@]}" --load-report "$REPPFX" --restored-counts "$T/counts-less.tsv"
for u in "s3://other/graph/env=dev/scope=bounded/staging/load-reports/r/" "s3://scholarchain-dev-bounded-curated-111122223333/graph/env=staging/scope=bounded/staging/load-reports/r/" \
  "s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/load-reports/../x/" "s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/run=r/load-manifests/neptune.json"; do
  reset_state
  run "a6-verify-s3-uri-refused-$(printf '%s' "$u" | cksum | cut -d' ' -f1)" 3 "${VR[@]}" --load-report "$u" --restored-counts "$T/counts-ok.tsv"
done
reset_state
run a6-verify-s3-dry-run 0 "${VR[@]}" --load-report "$REPPFX" --restored-counts "$T/counts-ok.tsv" --dry-run
has "a6-verify-s3-dry-run-prints-the-read" '::dry-run:: aws s3 cp s3://scholarchain-dev-bounded-curated-111122223333/.*/load-reports/run:v1:aaaaaaaa/ -'
no_tool_calls "a6-verify-s3-dry-run-no-calls"

# --- count-restored-graph (infra-a7): the one-off read-only GraphCountMain task, then the counts download.
CNT_RUN="run:v1:aaaaaaaa"
CNT_URI="s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/restored-counts/run:v1:aaaaaaaa.tsv"
mk_counts "$T/counts-dl.tsv"
printf 'node\tResearcher\t1200\nnode\tWork\t5000\nedge\tCOAUTHORED_WITH\t3400\nedge\tAUTHORED\t8000\n' >"$T/counts-dl.tsv"
reset_state
run a7-count-needs-run-id 2 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev
run a7-count-bad-run-id-refused 2 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id 'a/b'
run a7-count-dotdot-run-id-refused 2 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id 'a..b'
run a7-count-staging-real-refused 3 bash scripts/run-bounded-pipeline.sh count-restored-graph --env staging --run-id "$CNT_RUN"
run a7-count-dry-run 0 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "$CNT_RUN" --dry-run
has "a7-count-dry-run-command" '::command:: aws ecs run-task --cluster scholarchain-dev-bounded --task-definition scholarchain-dev-bounded-graph-count .*"name":"graph-count","command":\["--output","s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/restored-counts/run:v1:aaaaaaaa-[0-9]{8}T[0-9]{6}Z\.tsv"\]'
has "a7-count-dry-run-uses-the-loader-security-group" '"securityGroups":\["sg-'
hasnt "a7-count-never-passes-a-writer-or-bulk-role" 'WRITER_ROLE|BULK_LOAD'
no_tool_calls "a7-count-dry-run-no-calls"
rm -f "$R"/.ops/dev/restored-counts-run_v1_aaaaaaaa-*.tsv
reset_state
STUB_S3_CP_FILE="$T/counts-dl.tsv" run a7-count-real 0 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "$CNT_RUN"
has "a7-count-real-task-passed" '::check:: graph-count-task PASS exit=0'
has "a7-count-real-downloaded" '::check:: restored-counts-downloaded PASS lines=4 file=.ops/dev/restored-counts-run_v1_aaaaaaaa-[0-9]{8}T[0-9]{6}Z\.tsv'
CNT_DL="$(ls "$R"/.ops/dev/restored-counts-run_v1_aaaaaaaa-*.tsv | head -n 1)"
[ -s "$CNT_DL" ] && ok "a7-count-real-file-written" || bad "a7-count-real-file-written"
[ "$(grep -c '^aws ecs run-task' "$STUB_LOG")" -eq 1 ] && ok "a7-count-one-run-task" || bad "a7-count-one-run-task"
has "a7-count-downloads-the-counts-object" "^aws s3 cp ${CNT_URI%.tsv}-[0-9]{8}T[0-9]{6}Z\.tsv " "$STUB_LOG"
if grep -Eq 'stop-task|stop-execution|delete|terminate|put-object|send-message|start-execution' "$STUB_LOG"; then bad "a7-count-no-other-write"; else ok "a7-count-no-other-write"; fi
has "a7-count-overrides-recorded" '"command":\["--output","s3://' "$STUB_STATE_DIR/runtask-overrides.txt"
reset_state
STUB_S3_CP_FILE="$T/counts-dl.tsv" run a7-count-never-overwrites-the-download 3 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "$CNT_RUN" --counts-out "$CNT_DL"
has "a7-count-overwrite-message" 'nothing is overwritten'
hasnt "a7-count-existing-destination-starts-no-task" '^aws ecs run-task' "$STUB_LOG"
if mk_symlink "$T/nowhere-at-all" "$R/.ops/dev/dangling.tsv"; then
  reset_state
  STUB_S3_CP_FILE="$T/counts-dl.tsv" run a7-count-dangling-symlink-destination-refused 3 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "$CNT_RUN" --counts-out .ops/dev/dangling.tsv
  has "a7-count-dangling-symlink-message" 'symbolic link'
  hasnt "a7-count-dangling-symlink-starts-no-task" '^aws ecs run-task' "$STUB_LOG"
  rm -f "$R/.ops/dev/dangling.tsv"
else
  skip_ok "a7-count-dangling-symlink-destination-refused"
fi
# review-06 minor 1: the scope reaches an S3 URI and a JSON document, so only 'bounded' is accepted (exit 3, before anything is built).
for sc in 'full' 'bounded/x/..' 'bounded","--max-total-seconds","3600' 'Bounded' ''; do
  reset_state
  run "a7-count-scope-refused-$(printf '%s' "$sc" | cksum | cut -d' ' -f1)" 3 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "$CNT_RUN" --scope "$sc" --dry-run
  has "a7-count-scope-refusal-message-$(printf '%s' "$sc" | cksum | cut -d' ' -f1)" "only 'bounded' is provisioned"
  hasnt "a7-count-scope-refused-builds-no-command-$(printf '%s' "$sc" | cksum | cut -d' ' -f1)" '::command::'
  no_tool_calls "a7-count-scope-refused-no-calls-$(printf '%s' "$sc" | cksum | cut -d' ' -f1)"
  reset_state
  run "a7-verify-scope-refused-$(printf '%s' "$sc" | cksum | cut -d' ' -f1)" 3 "${VR[@]}" --scope "$sc" --load-report "$T/rep-pretty.json" --restored-counts "$T/counts-ok.tsv"
  has "a7-verify-scope-refusal-message-$(printf '%s' "$sc" | cksum | cut -d' ' -f1)" "only 'bounded' is provisioned"
  no_tool_calls "a7-verify-scope-refused-no-calls-$(printf '%s' "$sc" | cksum | cut -d' ' -f1)"
done
# review m1: a rerun for the SAME run ID writes a NEW key (the role cannot settle a 412 without s3:GetObject).
sleep 1
reset_state
STUB_S3_CP_FILE="$T/counts-dl.tsv" run a7-count-rerun-same-run-id-uses-a-new-key 0 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "$CNT_RUN"
KEY2="$(grep -o 'restored-counts/run:v1:aaaaaaaa-[0-9TZ]*\.tsv' "$STUB_STATE_DIR/runtask-overrides.txt" | head -n 1)"
[ -n "$KEY2" ] && [ "$(ls "$R"/.ops/dev/restored-counts-run_v1_aaaaaaaa-*.tsv | wc -l | tr -d '[:space:]')" = 2 ] && ok "a7-count-rerun-second-file-and-key" || bad "a7-count-rerun-second-file-and-key" "key=$KEY2"
has "a7-count-rerun-downloads-exactly-that-key" "^aws s3 cp s3://scholarchain-dev-bounded-curated-111122223333/graph/env=dev/scope=bounded/staging/$KEY2 " "$STUB_LOG"
reset_state
STUB_EXIT_COUNT=5 STUB_S3_CP_FILE="$T/counts-dl.tsv" run a7-count-task-refused-exit-5 5 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "${CNT_RUN}x" --counts-out .ops/dev/c2.tsv
has "a7-count-task-failure-says-not-verified" 'the restore is NOT verified'
[ ! -e "$R/.ops/dev/c2.tsv" ] && ok "a7-count-failed-task-downloads-nothing" || bad "a7-count-failed-task-downloads-nothing"
reset_state
STUB_RUNTASK_FAIL=1 run a7-count-task-does-not-start 5 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "${CNT_RUN}y" --counts-out .ops/dev/c3.tsv
printf 'node\tResearcher\tmany\n' >"$T/counts-dl-bad.tsv"
reset_state
STUB_S3_CP_FILE="$T/counts-dl-bad.tsv" run a7-count-malformed-download-refused 5 bash scripts/run-bounded-pipeline.sh count-restored-graph --env dev --run-id "${CNT_RUN}z" --counts-out .ops/dev/c4.tsv
# the downloaded file feeds verify-restored-graph directly.
reset_state
run a7-count-output-feeds-verify 0 "${VR[@]}" --load-report "$T/rep-rerun.json" --restored-counts "$CNT_DL"

# --- cleanup.sh: the final Neptune snapshot is retained by a session teardown and listed for deletion by a full cleanup.
SNAPID="scholarchain-dev-bounded-graph-final-20261115093000"
SNAPARN="arn:aws:rds:us-east-1:111122223333:cluster-snapshot:$SNAPID"
mk_tagged() { # mk_tagged [extra ARN...]: the stub's default tagged resources plus the arguments
  printf '%s\t' arn:aws:s3:::scholarchain-dev-raw-111122223333 arn:aws:s3:::scholarchain-dev-bounded-curated-111122223333 \
    arn:aws:s3:::scholarchain-dev-bounded-artifact-111122223333 arn:aws:kms:us-east-1:111122223333:key/key-1111 \
    arn:aws:dynamodb:us-east-1:111122223333:table/scholarchain-dev-run-ledger \
    arn:aws:iam::111122223333:role/scholarchain-dev-tf-apply arn:aws:iam::111122223333:role/scholarchain-dev-tf-cleanup \
    arn:aws:iam::111122223333:policy/scholarchain-dev-stack-boundary arn:aws:budgets::111122223333:budget/scholarchain-project-budget "$@" >"$STUB_STATE_DIR/tagged.txt"
  printf '\n' >>"$STUB_STATE_DIR/tagged.txt"
}
mk_tagged_min() { # mk_tagged_min [extra ARN...]: the after-state of a full cleanup (bootstrap identities, a pending-deletion key) plus the arguments
  printf '%s\t' arn:aws:iam::111122223333:role/scholarchain-dev-tf-apply arn:aws:iam::111122223333:role/scholarchain-dev-tf-cleanup \
    arn:aws:iam::111122223333:policy/scholarchain-dev-stack-boundary arn:aws:budgets::111122223333:budget/scholarchain-project-budget \
    arn:aws:kms:us-east-1:111122223333:key/key-1111 "$@" >"$STUB_STATE_DIR/tagged.txt"
  printf '\n' >>"$STUB_STATE_DIR/tagged.txt"
}
reset_state
mk_tagged "$SNAPARN"
STUB_SNAPSHOTS="$SNAPID\tmanual\tavailable" cl_new_session a6-cleanup-inventory-with-final-snapshot
has "a6-cleanup-inventory-lists-the-snapshot" "^snapshot"$'\t'"$SNAPID"$'\t'"type=manual status=available\$" "$R/$SESS/before-inventory.tsv"
has "a6-cleanup-inventory-tags-list-the-snapshot-arn" "^tagged"$'\t'"$SNAPARN	?$" "$R/$SESS/before-inventory.tsv"
reset_state
run a6-cleanup-plan-session-retains-the-snapshot 0 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
has "a6-cleanup-plan-session-retained-line" "::retained:: snapshot $SNAPID \\| kept by a session teardown, never deleted by it"
hasnt "a6-cleanup-plan-session-lists-no-deletion" '::delete-listed::'
has "a6-cleanup-plan-session-manifest-records-it" "^neptune_final_snapshots=$SNAPID\$" "$R/$SESS/plan-session/plan-manifest.env"
hasnt "a6-cleanup-plan-session-never-deletes-a-snapshot" 'delete-db-cluster-snapshot' "$STUB_LOG"
reset_state
run a6-cleanup-plan-full-lists-the-snapshot-for-deletion 0 bash scripts/cleanup.sh plan --mode full --session-dir "$SESS"
has "a6-cleanup-plan-full-delete-listed-line" "::delete-listed:: snapshot $SNAPID \\| NOT removed by this plan"
hasnt "a6-cleanup-plan-full-retained-line-absent" '::retained::'
has "a6-cleanup-plan-full-manifest-records-it" "^neptune_final_snapshots=$SNAPID\$" "$R/$SESS/plan-full/plan-manifest.env"
hasnt "a6-cleanup-plan-full-never-deletes-a-snapshot" 'delete-db-cluster-snapshot' "$STUB_LOG"
# After a session teardown the snapshot remains: REMAINS with a reason, no UNEXPECTED, exit 0 (not 5).
reset_state
mk_tagged "$SNAPARN"
STUB_SNAPSHOTS="$SNAPID\tmanual\tavailable" STUB_STATE_SESSION_AFTER=1 STUB_VPCS_NONE=1 run a6-cleanup-report-session-keeps-the-snapshot 0 bash scripts/cleanup.sh report --mode session --session-dir "$SESS"
has "a6-cleanup-report-session-remains-snapshot" "REMAINS +snapshot $SNAPID \\| retained by design: the final Neptune snapshot of a session teardown, kept for the next session to restore"
has "a6-cleanup-report-session-remains-snapshot-arn" "REMAINS +tagged $SNAPARN \\| retained by design: the final Neptune snapshot"
hasnt "a6-cleanup-report-session-snapshot-not-unexpected" 'UNEXPECTED +(snapshot|tagged arn:aws:rds)'
has "a6-cleanup-report-session-no-unexpected-count" 'UNEXPECTED=0'
if grep -E '^aws ' "$STUB_LOG" | grep -Evq "$CL_AWS_READ"; then bad "a6-cleanup-report-session-only-read-calls"; else ok "a6-cleanup-report-session-only-read-calls"; fi
# After a FULL cleanup it is still there (the destroy cannot delete it): UNEXPECTED, exit 5, with the human step named.
reset_state
mk_tagged_min "$SNAPARN"
STUB_SNAPSHOTS="$SNAPID\tmanual\tavailable" STUB_STATE_EMPTY=1 STUB_VPCS_NONE=1 STUB_ECR_REPO=0 STUB_KMS_STATE=PendingDeletion STUB_KMS_DELETION=2026-12-03T00:00:00+00:00 \
  run a6-cleanup-report-full-flags-the-snapshot 5 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
has "a6-cleanup-report-full-snapshot-unexpected" "UNEXPECTED +snapshot $SNAPID \\| the final Neptune snapshot is not in the Terraform state, so the full teardown does not delete it"
# ... unless the human deleted it (then it is REMOVED) or named it.
reset_state
mk_tagged_min
STUB_STATE_EMPTY=1 STUB_VPCS_NONE=1 STUB_ECR_REPO=0 STUB_KMS_STATE=PendingDeletion STUB_KMS_DELETION=2026-12-03T00:00:00+00:00 \
  run a6-cleanup-report-full-snapshot-deleted-by-the-human 0 bash scripts/cleanup.sh report --mode full --session-dir "$SESS"
has "a6-cleanup-report-full-snapshot-removed" "REMOVED +snapshot $SNAPID"
reset_state
mk_tagged_min "$SNAPARN"
STUB_SNAPSHOTS="$SNAPID\tmanual\tavailable" STUB_STATE_EMPTY=1 STUB_VPCS_NONE=1 STUB_ECR_REPO=0 STUB_KMS_STATE=PendingDeletion STUB_KMS_DELETION=2026-12-03T00:00:00+00:00 \
  run a6-cleanup-report-full-snapshot-accepted 0 bash scripts/cleanup.sh report --mode full --session-dir "$SESS" --accept-remaining "$SNAPID" --accept-remaining "$SNAPARN"
has "a6-cleanup-report-full-snapshot-accepted-line" "REMAINS +snapshot $SNAPID \\| accepted by the operator"
# Only a MANUAL snapshot with the final-snapshot name is expected; anything else is still a leftover.
reset_state
mk_tagged
STUB_SNAPSHOTS="rds:scholarchain-dev-bounded-graph-2026-11-15-09-30\tautomated\tavailable\nscholarchain-dev-other\tmanual\tavailable" cl_new_session a6-cleanup-inventory-other-snapshots
reset_state
STUB_SNAPSHOTS="rds:scholarchain-dev-bounded-graph-2026-11-15-09-30\tautomated\tavailable\nscholarchain-dev-other\tmanual\tavailable" STUB_STATE_SESSION_AFTER=1 STUB_VPCS_NONE=1 \
  run a6-cleanup-report-session-other-snapshots-unexpected 5 bash scripts/cleanup.sh report --mode session --session-dir "$SESS"
has "a6-cleanup-report-session-automated-snapshot-unexpected" 'UNEXPECTED +snapshot rds:scholarchain-dev-bounded-graph-2026-11-15-09-30 \| a Neptune snapshot that is not a manual final snapshot'
has "a6-cleanup-report-session-other-manual-snapshot-unexpected" 'UNEXPECTED +snapshot scholarchain-dev-other \| a Neptune snapshot that is not a manual final snapshot'
reset_state
run a6-cleanup-plan-other-snapshots 0 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
hasnt "a6-cleanup-plan-other-snapshots-not-listed-as-retained" '::retained::'
has "a6-cleanup-plan-other-snapshots-manifest-none" '^neptune_final_snapshots=none$' "$R/$SESS/plan-session/plan-manifest.env"

echo "== H. shellcheck"
SC_BIN="${SHELLCHECK_BIN:-shellcheck}"
if command -v "$SC_BIN" >/dev/null 2>&1; then
  # Warnings and errors fail the suite. The info and style classes (SC2015 for the idiomatic
  # `[ test ] && ok || bad`, SC2012 for ls on known names, SC2016) are reported by
  # a manual run with -S style, and are not enforced here.
  if "$SC_BIN" -x -S warning -P "$SCRIPTS" "$SCRIPTS/lib/common.sh" "$SCRIPTS/lib/cleanup-lib.sh" "$SCRIPTS/lib/fixture-load-lib.sh" "$SCRIPTS/run-experiment.sh" "$SCRIPTS/collect-scaling-evidence.sh" "$SCRIPTS/archive-evidence.sh" "$SCRIPTS/check.sh" "$SCRIPTS/plan.sh" "$SCRIPTS/deploy.sh" "$SCRIPTS/package.sh" "$SCRIPTS/smoke-test.sh" "$SCRIPTS/rollback.sh" "$SCRIPTS/run-bounded-pipeline.sh" "$SCRIPTS/cleanup.sh" "$SCRIPTS/../infra/terraform/modules/emr/files/er-step.sh" "$HERE/run-fixtures.sh" "$HERE"/stubs/*; then
    ok "shellcheck clean"
  else
    bad "shellcheck" "findings above"
  fi
else
  if [ "${SHELLCHECK_OPTIONAL:-0}" = 1 ]; then
    echo "SKIP shellcheck: '$SC_BIN' is not on PATH (SHELLCHECK_OPTIONAL=1)"
  else
    bad "shellcheck" "'$SC_BIN' is not on PATH: a missing shellcheck is a failure (set SHELLCHECK_OPTIONAL=1 to skip)"
  fi
fi

echo
echo "fixture summary: passed=$PASS failed=$FAIL"
if [ "$FAIL" -gt 0 ]; then
  printf 'failed cases:\n%s' "$FAILED_NAMES"
  exit 1
fi

