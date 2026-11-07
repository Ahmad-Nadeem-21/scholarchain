#!/usr/bin/env bash
# check.sh -- the full non-cloud gate of the repository (Phase 13 reproduction script).
# Owner: infra-engineer (scripts/**). Operator: NONE among the agents (docs/agents.md): only the
# human or the orchestrator runs it. Called by CI (.github/workflows/check.yml). It needs no AWS
# account and no AWS credentials, and it changes no cloud resource.
#
# USAGE
#   bash scripts/check.sh [--skip-sbt] [--with-terraform-test] [--with-fixtures] [--help]
#
# GATES (every gate runs, in this order, even after a failure; the output of each is shown in full)
#   agent-files        .claude/hooks/validate-agent-files.sh      (read-only; factory-owned)
#   guard-selftest     .claude/hooks/guard-selftest.sh            (replays the guard table; runs nothing)
#   json               .claude/settings.json and .mcp.json parse as JSON
#   bash-syntax        bash -n on .claude/hooks/*.sh and scripts/**/*.sh
#   lint (gate name "shellcheck"): shellcheck -x -S warning -P scripts on scripts/**/*.sh
#   dataset-syntax     bash -n on datasets/scripts/**/*.sh                  (dataset-engineer's files)
#   dataset-shellcheck shellcheck -x -S warning on datasets/scripts/**/*.sh, with -e SC2034 applied
#                      only to the sourced library datasets/scripts/common.sh (a second invocation)
#   datasets           datasets/scripts/validate-datasets.sh, NON-strict (offline; validates
#                      datasets/dataset-manifest.yaml and datasets/samples/; read-only). The strict mode
#                      (fails while an UNVERIFIED: or PENDING: placeholder remains) is the integrated
#                      run gate and is not run here. Needs Python 3.8+ with PyYAML.
#   fixtures           scripts/tests/run-fixtures.sh against stub tools            (--with-fixtures)
#   terraform-fmt      terraform fmt -check -recursive infra/terraform
#   terraform-validate terraform init -backend=false (lock file read-only) and validate for
#                      infra/terraform/bootstrap, environments/dev and environments/staging
#   terraform-test     terraform test (mock providers; no credentials) for the same roots
#                                                                           (--with-terraform-test)
#   sbt                sbt -batch check: scalafmt check, Test/compile, tests, contract tests that need
#                      no AWS, then markTestRun (writes .claude/.last-test-run)        (skip: --skip-sbt)
#
# OPTIONS
#   --skip-sbt             do not run the sbt gate (for example while another sbt holds the build
#                          lock). The summary says SKIPPED; the Definition of Done still needs it.
#   --with-terraform-test  also run `terraform test` in the three roots (slow: minutes).
#   --with-fixtures        also run scripts/tests/run-fixtures.sh (slow: many minutes).
#
# PREREQUISITES (a missing one makes its gate FAIL; nothing is skipped silently)
#   bash 4.4 or newer; coreutils (timeout, sha256sum); git; one of jq, python3, python or node
#   (JSON parse); Python 3.8+ with PyYAML (the datasets gate: pip install pyyaml); shellcheck 0.9 or newer; terraform 1.10 or newer (infra/terraform
#   required_version) with network access to the provider registry on the first init; sbt and
#   JDK 17 for the sbt gate. The sbt gate needs the shared build lock when other agents work in the
#   repository: take it before running this script (see the orchestrator's work order).
#
# ENVIRONMENT VARIABLES (names only; none holds a secret)
#   SCHOLARCHAIN_TF_TIMEOUT_S (1800), SCHOLARCHAIN_SBT_TIMEOUT_S (3600), SCHOLARCHAIN_GATE_TIMEOUT_S
#   (600; every gate EXCEPT guard-selftest), SCHOLARCHAIN_SELFTEST_TIMEOUT_S (2400; the guard-selftest
#   gate ONLY; the replay takes about 16 minutes on Windows Git Bash). Precedence: the selftest gate
#   reads only SCHOLARCHAIN_SELFTEST_TIMEOUT_S and ignores SCHOLARCHAIN_GATE_TIMEOUT_S; no other gate
#   reads the selftest variable. It must be a positive integer of at most 14400 (4 hours); a
#   non-numeric, zero, negative or larger value is refused with exit 2. A selftest that exceeds it
#   fails the gate ("timed out after Ns"; exit 5 overall). No AWS variable is read.
#
# OUTPUT: ::step:: gate <name> before each gate, ::check:: <name> PASS|FAIL|SKIPPED after it, and a
# final summary block. The last line is ::result:: OK|FAIL.
# EXIT CODES: 0 every gate passed, sbt included | 2 usage error | 5 at least one gate failed |
# 7 every selected gate passed but --skip-sbt skipped the sbt gate (last line ::result:: PARTIAL;
# not the definition of done, and never reported as OK).

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init check.sh "${BASH_SOURCE[0]}"

SKIP_SBT=0
WITH_TF_TEST=0
WITH_FIXTURES=0
while [ $# -gt 0 ]; do
  case "$1" in
    --help | -h)
      sc_help "$SC_SELF"
      trap - EXIT ERR
      exit 0
      ;;
    --skip-sbt) SKIP_SBT=1 ;;
    --with-terraform-test) WITH_TF_TEST=1 ;;
    --with-fixtures) WITH_FIXTURES=1 ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
  shift
done

SC_E_PARTIAL=7 # every selected gate passed, but --skip-sbt left the definition of done unproven
GATE_TIMEOUT_S="${SCHOLARCHAIN_GATE_TIMEOUT_S:-600}"
SELFTEST_TIMEOUT_S="${SCHOLARCHAIN_SELFTEST_TIMEOUT_S:-2400}"
SELFTEST_TIMEOUT_MAX_S=14400
# The selftest timeout is its own variable (13-I2-R3, decisions D-04): a positive decimal integer of
# at most SELFTEST_TIMEOUT_MAX_S seconds. Anything else is a usage error (exit 2), never a fallback.
if ! [[ "$SELFTEST_TIMEOUT_S" =~ ^[1-9][0-9]{0,4}$ ]] || [ "$SELFTEST_TIMEOUT_S" -gt "$SELFTEST_TIMEOUT_MAX_S" ]; then
  sc_usage_error "SCHOLARCHAIN_SELFTEST_TIMEOUT_S must be a positive integer of at most ${SELFTEST_TIMEOUT_MAX_S} seconds (got '${SELFTEST_TIMEOUT_S}')"
fi
RESULTS=()
FAILED=0

# gate_result <name> <PASS|FAIL|SKIPPED> [detail]
gate_result() {
  RESULTS+=("$1 $2${3:+ ($3)}")
  printf '::check:: %s %s%s\n' "$1" "$2" "${3:+ ($3)}"
  [ "$2" != FAIL ] || FAILED=$((FAILED + 1))
}

# run_gate <name> <timeout-seconds> <command...>: runs the command; its output is never hidden.
run_gate() {
  local name="$1" secs="$2" rc=0
  shift 2
  sc_step "gate $name"
  printf '::exec:: %s\n' "$(sc_quote "$@")"
  if declare -F "$1" >/dev/null; then
    # A shell function of this script (it makes its own bounded tool calls).
    "$@" || rc=$?
  else
    sc_timeout "$secs" "$@" || rc=$?
  fi
  if [ "$rc" -eq 0 ]; then
    gate_result "$name" PASS
  elif [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then
    gate_result "$name" FAIL "timed out after ${secs}s"
  else
    gate_result "$name" FAIL "exit $rc"
  fi
}

need_tool() { # need_tool <gate> <tool...>: records a FAIL and returns 1 when a tool is missing
  local gate="$1" t
  shift
  for t in "$@"; do
    if ! command -v "$t" >/dev/null 2>&1; then
      sc_step "gate $gate"
      printf '::fail:: required tool not found on PATH: %s\n' "$t" >&2
      gate_result "$gate" FAIL "missing tool $t"
      return 1
    fi
  done
}

# json_parses <file>: with the first available parser.
json_parses() {
  local f="$1"
  if command -v jq >/dev/null 2>&1; then
    jq -e . "$f" >/dev/null
  elif command -v python3 >/dev/null 2>&1; then
    python3 -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$f"
  elif command -v python >/dev/null 2>&1; then
    python -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$f"
  elif command -v node >/dev/null 2>&1; then
    node -e 'JSON.parse(require("fs").readFileSync(process.argv[1],"utf8"))' "$f"
  else
    printf '::fail:: no JSON parser (jq, python3, python, node) found\n' >&2
    return 1
  fi
}

gate_json() {
  local f bad=0
  for f in .claude/settings.json .mcp.json; do
    if [ ! -f "$f" ]; then
      printf '::fail:: missing %s\n' "$f" >&2
      bad=1
    elif json_parses "$f"; then
      printf '::info:: %s parses as JSON\n' "$f"
    else
      printf '::fail:: %s is not valid JSON\n' "$f" >&2
      bad=1
    fi
  done
  return "$bad"
}

gate_bash_syntax() {
  local f n=0 bad=0
  while IFS= read -r f; do
    n=$((n + 1))
    if ! bash -n "$f"; then
      printf '::fail:: bash -n failed: %s\n' "$f" >&2
      bad=1
    fi
  done < <(find .claude/hooks scripts -type f -name '*.sh' | LC_ALL=C sort)
  printf '::info:: bash -n checked %s file(s)\n' "$n"
  [ "$n" -gt 0 ] || return 1
  return "$bad"
}

gate_shellcheck() {
  local -a files=()
  mapfile -t files < <(find scripts -type f -name '*.sh' | LC_ALL=C sort)
  [ "${#files[@]}" -gt 0 ] || return 1
  printf '::info:: shellcheck on %s file(s)\n' "${#files[@]}"
  sc_timeout "$GATE_TIMEOUT_S" shellcheck -x -S warning -P scripts "${files[@]}"
}

# The dataset scripts belong to dataset-engineer; they are only read and checked here (13-I2-R1 M5).
gate_dataset_syntax() {
  local f n=0 bad=0
  while IFS= read -r f; do
    n=$((n + 1))
    if ! bash -n "$f"; then
      printf '::fail:: bash -n failed: %s\n' "$f" >&2
      bad=1
    fi
  done < <(find datasets/scripts -type f -name '*.sh' | LC_ALL=C sort)
  printf '::info:: bash -n checked %s dataset script(s)\n' "$n"
  [ "$n" -gt 0 ] || return 1
  return "$bad"
}

gate_dataset_shellcheck() {
  local -a files=()
  local rc=0
  mapfile -t files < <(find datasets/scripts -type f -name '*.sh' ! -path datasets/scripts/common.sh | LC_ALL=C sort)
  [ "${#files[@]}" -gt 0 ] || return 1
  printf '::info:: shellcheck on %s dataset script(s) (every warning enforced) plus common.sh\n' "${#files[@]}"
  sc_timeout "$GATE_TIMEOUT_S" shellcheck -x -S warning -P datasets/scripts -P . "${files[@]}" || rc=1
  # SC2034 is excluded for datasets/scripts/common.sh ONLY: it is a sourced library whose variables
  # are used by the scripts that source it (two such warnings exist today). Every other warning in
  # common.sh is enforced (13-I2-R2 item 5).
  [ -f datasets/scripts/common.sh ] || return 1
  sc_timeout "$GATE_TIMEOUT_S" shellcheck -x -S warning -e SC2034 -P datasets/scripts -P . datasets/scripts/common.sh || rc=1
  return "$rc"
}

# Non-strict: the manifest and samples must validate offline; the strict mode (no UNVERIFIED or
# PENDING placeholder left) is the integrated-run gate and is not part of this script.
gate_datasets() {
  [ -f datasets/scripts/validate-datasets.sh ] || {
    printf '::fail:: datasets/scripts/validate-datasets.sh not found\n' >&2
    return 1
  }
  sc_timeout "$GATE_TIMEOUT_S" bash datasets/scripts/validate-datasets.sh
}

TF_ROOTS=(infra/terraform/bootstrap infra/terraform/environments/dev infra/terraform/environments/staging)

gate_tf_validate() {
  local d bad=0
  for d in "${TF_ROOTS[@]}"; do
    printf '::exec:: terraform -chdir=%s init -backend=false\n' "$d"
    if ! sc_timeout "$SC_TF_TIMEOUT_S" terraform -chdir="$d" init -backend=false -input=false -no-color -lockfile=readonly; then
      printf '::fail:: terraform init -backend=false failed in %s\n' "$d" >&2
      bad=1
      continue
    fi
    printf '::exec:: terraform -chdir=%s validate\n' "$d"
    if ! sc_timeout "$SC_TF_TIMEOUT_S" terraform -chdir="$d" validate -no-color; then
      printf '::fail:: terraform validate failed in %s\n' "$d" >&2
      bad=1
    fi
  done
  return "$bad"
}

gate_tf_test() {
  local d bad=0
  for d in "${TF_ROOTS[@]}"; do
    printf '::exec:: terraform -chdir=%s test\n' "$d"
    if ! sc_timeout "$SC_TF_TIMEOUT_S" terraform -chdir="$d" test -no-color; then
      printf '::fail:: terraform test failed in %s\n' "$d" >&2
      bad=1
    fi
  done
  return "$bad"
}

# --- run the gates ------------------------------------------------------------------------------
sc_step preflight
sc_info "timeouts: guard-selftest=${SELFTEST_TIMEOUT_S}s other-gates=${GATE_TIMEOUT_S}s"
sc_info "repository root: $SC_ROOT ; sbt=$([ "$SKIP_SBT" = 1 ] && echo skipped || echo run) terraform-test=$WITH_TF_TEST fixtures=$WITH_FIXTURES"

if need_tool agent-files bash; then
  run_gate agent-files "$GATE_TIMEOUT_S" bash .claude/hooks/validate-agent-files.sh
fi
if need_tool guard-selftest bash; then
  run_gate guard-selftest "$SELFTEST_TIMEOUT_S" bash .claude/hooks/guard-selftest.sh
fi
run_gate json "$GATE_TIMEOUT_S" gate_json
run_gate bash-syntax "$GATE_TIMEOUT_S" gate_bash_syntax
if need_tool shellcheck shellcheck; then
  run_gate shellcheck "$GATE_TIMEOUT_S" gate_shellcheck
fi
run_gate dataset-syntax "$GATE_TIMEOUT_S" gate_dataset_syntax
if need_tool dataset-shellcheck shellcheck; then
  run_gate dataset-shellcheck "$GATE_TIMEOUT_S" gate_dataset_shellcheck
fi
run_gate datasets "$GATE_TIMEOUT_S" gate_datasets
if [ "$WITH_FIXTURES" = 1 ]; then
  run_gate fixtures "$SC_TF_TIMEOUT_S" bash scripts/tests/run-fixtures.sh
fi
if need_tool terraform-fmt terraform; then
  run_gate terraform-fmt "$GATE_TIMEOUT_S" terraform -chdir=infra/terraform fmt -check -recursive -no-color
  run_gate terraform-validate "$SC_TF_TIMEOUT_S" gate_tf_validate
  if [ "$WITH_TF_TEST" = 1 ]; then
    run_gate terraform-test "$SC_TF_TIMEOUT_S" gate_tf_test
  fi
fi
if [ "$SKIP_SBT" = 1 ]; then
  sc_step "gate sbt"
  gate_result sbt SKIPPED "--skip-sbt"
elif need_tool sbt sbt; then
  run_gate sbt "$SC_SBT_TIMEOUT_S" sbt -batch check
fi

# --- summary ------------------------------------------------------------------------------------
sc_step summary
for r in "${RESULTS[@]}"; do
  printf '::summary:: %s\n' "$r"
done
if [ "$FAILED" -gt 0 ]; then
  sc_die "$SC_E_VERIFY" "$FAILED gate(s) failed (see the ::check:: lines above)"
fi
if [ "$SKIP_SBT" = 1 ]; then
  # Not the definition of done: the sbt gate did not run, so this is neither OK nor a failure.
  sc_warn "every selected gate passed, but the sbt gate was SKIPPED: this is NOT the definition of done (sbt check)"
  trap - EXIT ERR
  printf '::result:: PARTIAL script=%s code=%s sbt=SKIPPED dry_run=%s\n' "$SC_SCRIPT" "$SC_E_PARTIAL" "$SC_DRY_RUN"
  exit "$SC_E_PARTIAL"
fi
sc_info "all selected gates passed"
