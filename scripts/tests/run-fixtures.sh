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
# changed inventory, no terminal, no archived evidence, scale above 5 instances, cost above USD 10);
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
for s in plan.sh deploy.sh package.sh smoke-test.sh rollback.sh run-bounded-pipeline.sh cleanup.sh; do
  cp "$SCRIPTS/$s" "$R/scripts/$s"
done
cp "$SCRIPTS/pipeline-input-template.json" "$R/scripts/pipeline-input-template.json"
cp "$SCRIPTS/lib/common.sh" "$R/scripts/lib/common.sh"
cp "$SCRIPTS/lib/cleanup-lib.sh" "$R/scripts/lib/cleanup-lib.sh"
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
  unset STUB_GIT_DIRTY STUB_PLAN_VARIANT STUB_IAM_MISSING STUB_ALARMS STUB_DESIRED STUB_TD_WRONG_IMAGE \
    STUB_ECR_EXISTS STUB_S3_EXISTS_SHA STUB_CHECK_RC STUB_ABSTAIN STUB_APPLY_FAIL STUB_GIT_SHA_OVERRIDE \
    STUB_FAIL STUB_PKG_MANIFEST STUB_STATE_SESSION_AFTER STUB_STATE_EMPTY STUB_DESTROY_VARIANT STUB_ZONES STUB_VPCS_NONE \
    STUB_KMS_STATE STUB_KMS_DELETION STUB_LOGGROUPS STUB_NEPTUNE STUB_SNAPSHOTS STUB_EMR STUB_SECRETS STUB_BUCKETS_EMPTY \
    STUB_DELETE_ERRORS STUB_SFN_STATUS STUB_START_FAIL STUB_ECR_REPO STUB_GIT_HOOK || true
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
for s in plan deploy package smoke-test rollback run-bounded-pipeline cleanup; do
  if bash -n "$SCRIPTS/$s.sh"; then ok "bash -n $s.sh"; else bad "bash -n $s.sh"; fi
  reset_state
  run "help-$s" 0 bash "scripts/$s.sh" --help
  has "help-$s-usage" '^USAGE$'
  no_tool_calls "help-$s-no-calls"
done
if bash -n "$SCRIPTS/lib/common.sh" && bash -n "$SCRIPTS/lib/cleanup-lib.sh" && bash -n "$HERE/run-fixtures.sh"; then ok "bash -n lib and fixture"; else bad "bash -n lib and fixture"; fi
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
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|iam get-policy|ecr describe-images)'; then
  bad "rollback-only-read-only-aws-calls" "$(grep -E '^aws ' "$STUB_LOG" | grep -Ev '^aws (sts|iam get-policy|ecr describe-images)' | head -n 3)"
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
{"runId":"{{PIPELINE_RUN_ID}}","hadoop":{"args":["hadoop-jar","{{HADOOP_JAR}}","--snapshot","{{SNAPSHOT}}"]},
 "spark":{"args":["spark-submit","{{SPARK_JAR}}","--scope","{{SCOPE}}","--config","{{CONFIG_VERSION}}"]},
 "loaders":{"graph":{"command":["load","--instances","{{APPROVED_INSTANCES}}"]},"run":{"command":["r"]},"vector":{"command":["v"]}}}
EOF
sed 's/"r"/"AKIAIOSFODNN7EXAMPLE"/' "$R/tpl.json" >"$R/tpl-secret.json"
sed 's/{{SCOPE}}/{{NOT_A_PLACEHOLDER}}/' "$R/tpl.json" >"$R/tpl-unknown.json"
sed 's/"spark"/"sparkx"/' "$R/tpl.json" >"$R/tpl-nospark.json"
P_COMMON=(--env dev --snapshot dblp-2026-10 --config-version cfg-v1 --input-template tpl.json --approved-instances 3
  --approved-cost-usd 4.50 --approval-ref phase-12/human-gate.md#pipeline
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
has "pipeline-prepare-refuses-cost-message" 'outside 0 to 10.00' "$OUT/pipeline-prepare-refuses-COST11.log"
has "pipeline-prepare-refuses-unknown-placeholder-message" 'unknown placeholder' "$OUT/pipeline-prepare-refuses-UNKNOWN.log"
has "pipeline-prepare-refuses-secret-message" 'credential' "$OUT/pipeline-prepare-refuses-SECRET.log"
reset_state
SCHOLARCHAIN_EMR_MAX_INSTANCES=2 run pipeline-prepare-lower-guard-ceiling 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}"
reset_state
mapfile -t A_FULL < <(pipeline_args --env dev)
run pipeline-prepare-scope-full 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]}" --scope full
run pipeline-prepare-missing-approval-ref 2 bash scripts/run-bounded-pipeline.sh prepare --env dev --snapshot s --config-version c --input-template tpl.json --approved-instances 3 --approved-cost-usd 1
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
has "pipeline-input-instances" '"--instances","3"' "$PP_DIR/input.json"
hasnt "pipeline-input-no-placeholder-left" '\{\{' "$PP_DIR/input.json"
has "pipeline-bundle-approved-values" '^approved_instances=3$' "$PP_DIR/approved-bundle.txt"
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
sed -i 's/^approved_instances=3$/approved_instances=9/' "$PP_DIR/approved-bundle.txt"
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
has "pipeline-evidence-approved-scale" '^approved_instances=3$' "$EV"
has "pipeline-evidence-approval-ref" '^approval_ref=phase-12/human-gate\.md#pipeline$' "$EV"
has "pipeline-evidence-jar-recorded" '^jar=[0-9a-f]{64} s3://' "$EV"
has "pipeline-evidence-run-dir" '^run_dir=s3://scholarchain-dev-bounded-curated-111122223333/graph/run=run_v1_abc/$' "$EV"
[ "$(grep -c '^aws stepfunctions start-execution' "$STUB_LOG")" -eq 1 ] && ok "pipeline-start-one-start-call" || bad "pipeline-start-one-start-call"
if grep -E '^aws ' "$STUB_LOG" | grep -Evq '^aws (sts get-caller-identity|stepfunctions (start-execution|describe-execution)|s3 ls)'; then
  bad "pipeline-start-no-other-aws-call" "$(grep -E '^aws ' "$STUB_LOG" | grep -Ev '^aws (sts|stepfunctions|s3 ls)' | head -n 3)"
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
{"runId":"{{PIPELINE_RUN_ID}}","hadoop":{"args":["x","{{HADOOP_REDUCERS}}","s3://{{CURATED_BUCKET}}/{{RAW_BUCKET}}/{{ARTIFACT_BUCKET}}"]},
 "spark":{"args":["{{SPARK_SETTINGS_URI}}"]},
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
sed -i 's/"emr_max_total_instances": 3,/"emr_max_total_instances": 4,/' "$R/.ops/dev/outputs.json"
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
sed -i 's/"emr_max_total_instances": 3,/"emr_max_total_instances": 4,/' "$R/.ops/dev/outputs.json"
reset_state
run pipeline-start-deployed-max-changed-refused 3 bash scripts/run-bounded-pipeline.sh start --prepared-dir "$PP_REL" --approved-bundle-sha256 "$PP_BUNDLE"
has "pipeline-start-deployed-max-changed-message" 'differ from the deployed maximum \(4'
if grep -Eq 'start-execution' "$STUB_LOG"; then bad "pipeline-start-deployed-max-changed-starts-nothing"; else ok "pipeline-start-deployed-max-changed-starts-nothing"; fi
cp "$T/outputs.bak" "$R/.ops/dev/outputs.json"

# The committed template: refused while parameters are open, valid JSON when all are given.
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-committed-template-needs-params 3 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}"
has "pipeline-committed-template-names-hadoop-run-id" 'HADOOP_RUN_ID'
has "pipeline-committed-template-names-loader-commands" 'LOADER_VECTOR_COMMAND_JSON'
TPL_PARAMS=()
for kv in HADOOP_RUN_ID=run:v1:abc123 HADOOP_DBLP_INPUT_URI=s3://scholarchain-dev-raw-111122223333/raw/dblp/dblp.xml HADOOP_INTERMEDIATE_CODEC=org.apache.hadoop.io.compress.DefaultCodec \
  HADOOP_REDUCERS=2 HADOOP_DBLP_RECORD_ELEMENTS=article,inproceedings HADOOP_DBLP_SELECTED_TYPES=article,inproceedings HADOOP_DBLP_MAX_RECORD_BYTES=65536 \
  HADOOP_DBLP_MAX_PROLOGUE_BYTES=65536 HADOOP_MAX_TEAM_SIZE=50 HADOOP_MAX_BLOCK_SIZE=50 HADOOP_MAX_IDENTIFIER_GROUP_SIZE=50 \
  HADOOP_BLOCKING_KEY_FAMILIES=mention-normalized-name,work-doi SPARK_SETTINGS_URI=s3://scholarchain-dev-bounded-artifact-111122223333/runs/env=dev/scope=bounded/settings/s.json \
  'LOADER_GRAPH_COMMAND_JSON=["g"]' 'LOADER_RUN_COMMAND_JSON=["r"]' 'LOADER_VECTOR_COMMAND_JSON=["v"]'; do TPL_PARAMS+=(--param "$kv"); done
reset_state
STUB_PKG_MANIFEST="$PKG_MANIFEST" run pipeline-committed-template-prepare-real 0 bash scripts/run-bounded-pipeline.sh prepare "${P_COMMON[@]/tpl.json/scripts/pipeline-input-template.json}" "${TPL_PARAMS[@]}"
CT_DIR="$(ls -d "$R"/.ops/dev/pipeline-dev-* | tail -n 1)"
has "pipeline-committed-template-hadoop-class" '"scholarchain\.hadoop\.HadoopPipeline"' "$CT_DIR/input.json"
has "pipeline-committed-template-output-root" 'scholarchain\.hadoop\.output-root=s3://scholarchain-dev-bounded-curated-111122223333/curated/env=dev/scope=bounded/' "$CT_DIR/input.json"
has "pipeline-committed-template-snapshot" 'scholarchain\.hadoop\.snapshot\.dblp=dblp-2026-10' "$CT_DIR/input.json"
has "pipeline-committed-template-spark-class" '"scholarchain\.spark\.SparkAnalytics"' "$CT_DIR/input.json"
has "pipeline-committed-template-spark-scope-env" 'appMasterEnv\.SCHOLARCHAIN_RUN_SCOPE=bounded' "$CT_DIR/input.json"
tr -d '[:space:]' <"$CT_DIR/input.json" >"$T/ct-flat.json"
has "pipeline-committed-template-stages" '"dblp-extract","identifier-keys","blocking","match-candidates","team-pairs"\]' "$T/ct-flat.json"
has "pipeline-committed-template-hadoop-jar-step" '"hadoop-jar","s3://[^"]*/scholarchain-hadoop-[^"]*\.jar","scholarchain\.hadoop\.HadoopPipeline","-D"' "$T/ct-flat.json"
hasnt "pipeline-committed-template-no-placeholder-left" '\{\{' "$CT_DIR/input.json"
rm -rf "$CT_DIR"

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
CL_AWS_READ='^aws (sts get-caller-identity|resourcegroupstaggingapi get-resources|s3 ls|kms describe-key|ec2 describe-vpcs|route53 (list-hosted-zones|get-hosted-zone)|logs describe-log-groups|ecr (describe-repositories|list-images)|rds describe-db-cluster|emr list-clusters|secretsmanager list-secrets)'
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
run cleanup-plan-session-real 0 bash scripts/cleanup.sh plan --mode session --session-dir "$SESS"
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

echo "== H. shellcheck"
SC_BIN="${SHELLCHECK_BIN:-shellcheck}"
if command -v "$SC_BIN" >/dev/null 2>&1; then
  # Warnings and errors fail the suite. The info and style classes (SC2015 for the idiomatic
  # `[ test ] && ok || bad`, SC2012 for ls on known names, SC2016) are reported by
  # a manual run with -S style, and are not enforced here.
  if "$SC_BIN" -x -S warning -P "$SCRIPTS" "$SCRIPTS/lib/common.sh" "$SCRIPTS/lib/cleanup-lib.sh" "$SCRIPTS/plan.sh" "$SCRIPTS/deploy.sh" "$SCRIPTS/package.sh" "$SCRIPTS/smoke-test.sh" "$SCRIPTS/rollback.sh" "$SCRIPTS/run-bounded-pipeline.sh" "$SCRIPTS/cleanup.sh" "$HERE/run-fixtures.sh" "$HERE"/stubs/*; then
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
