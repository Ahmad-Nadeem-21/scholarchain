#!/usr/bin/env bash
# common.sh -- shared helpers for the ScholarChain operational scripts (sourced, never run).
# Owner: infra-engineer (scripts/**). Used by plan.sh, deploy.sh, package.sh, smoke-test.sh and,
# in 12c-2, rollback.sh, run-bounded-pipeline.sh and cleanup.sh.
#
# Contract of this library (every script that sources it inherits these rules):
#   - bash strict mode (errexit, nounset, pipefail, errtrace) and bash >= 4.4.
#   - no interactive prompt, ever. Approval is a command-line value (an approved plan checksum),
#     never an answer typed at a prompt.
#   - greppable step markers, one per line, on stdout:
#       ::step:: <name>                 a step starts
#       ::info:: <text>                 a fact
#       ::warn:: <text>                 a warning (stderr)
#       ::exec:: <command>              a tool command is about to run (non-dry-run)
#       ::dry-run:: <command>           the command that WOULD run (dry-run, nothing is run)
#       ::check:: <name> PASS|FAIL      one verification result
#       ::fail:: <text>                 a fatal refusal or error (stderr)
#       ::result:: OK|FAIL ...          the last line of every run, with the exit code on FAIL
#   - explicit exit codes (SC_E_*, documented in each script header):
#       0 success | 1 unexpected failure | 2 usage error | 3 precondition refused
#       4 approval gate failed | 5 verification failed | 6 cloud call timed out
#   - --dry-run (SC_DRY_RUN=1) prints every tool command (terraform, aws, docker, sbt, curl, ...)
#     with secrets replaced by placeholders and runs none of them. Local read-only git calls are
#     the only commands that still run, because the clean-tree and commit checks need them.
#   - every cloud or tool command goes through sc_run / sc_capture with a timeout (coreutils
#     timeout). Retries exist only for read-only commands (sc_retry_read).
#   - only the approved environments dev and staging are accepted (sc_require_env).
#   - no secret value is ever printed, logged, written to a file or put in an argument.

# shellcheck shell=bash
# shellcheck disable=SC2034
# (the SC_* variables are read by the scripts that source this library)

if [ -n "${SC_COMMON_LOADED:-}" ]; then
  return 0
fi
SC_COMMON_LOADED=1

set -Eeuo pipefail

if ((BASH_VERSINFO[0] < 4 || (BASH_VERSINFO[0] == 4 && BASH_VERSINFO[1] < 4))); then
  printf '::fail:: bash 4.4 or newer is required (found %s)\n' "${BASH_VERSION}" >&2
  exit 3
fi

# Exit codes.
readonly SC_E_OK=0
readonly SC_E_FAIL=1
readonly SC_E_USAGE=2
readonly SC_E_REFUSED=3
readonly SC_E_APPROVAL=4
readonly SC_E_VERIFY=5
readonly SC_E_TIMEOUT=6

# The only approved Region (integration contract section 9). A different Region is a contract
# change, not a flag.
readonly SC_REGION="us-east-1"

SC_DRY_RUN=0
SC_SCRIPT="${SC_SCRIPT:-unknown}"
SC_SELF=""
SC_ROOT=""
SC_CALLER_PWD=""
SC_CLEANUPS=()

# Tool behaviour that must not depend on the operator's shell profile.
export AWS_PAGER=""
export AWS_CLI_AUTO_PROMPT="off"
export AWS_DEFAULT_REGION="${SC_REGION}"
export AWS_REGION="${SC_REGION}"
export TF_IN_AUTOMATION=1
export TF_INPUT=0
export CHECKPOINT_DISABLE=1
export LC_ALL=C

# Default timeouts in seconds, overridable by environment variable (names documented in scripts).
SC_TF_TIMEOUT_S="${SCHOLARCHAIN_TF_TIMEOUT_S:-1800}"
SC_AWS_TIMEOUT_S="${SCHOLARCHAIN_AWS_TIMEOUT_S:-120}"
SC_DOCKER_TIMEOUT_S="${SCHOLARCHAIN_DOCKER_TIMEOUT_S:-1800}"
SC_SBT_TIMEOUT_S="${SCHOLARCHAIN_SBT_TIMEOUT_S:-3600}"
SC_WAIT_TIMEOUT_S="${SCHOLARCHAIN_WAIT_TIMEOUT_S:-900}"
SC_HTTP_TIMEOUT_S="${SCHOLARCHAIN_HTTP_TIMEOUT_S:-30}"

# ---------------------------------------------------------------------------------------------
# Initialisation, logging, exit handling.
# ---------------------------------------------------------------------------------------------

# sc_init <script-name> <path-of-the-script>
# Sets SC_SCRIPT and SC_ROOT (the repository root), and installs the ERR and EXIT traps.
sc_init() {
  SC_SCRIPT="$1"
  local self="$2"
  local here
  SC_CALLER_PWD="$PWD"
  here="$(cd "$(dirname "$self")" && pwd)"
  SC_SELF="$here/$(basename "$self")"
  SC_ROOT="$(cd "$here/.." && pwd)"
  export SC_ROOT
  trap 'sc_on_err "$?" "${LINENO}" "${BASH_COMMAND}"' ERR
  trap 'sc_on_exit' EXIT
  cd "$SC_ROOT"
}

sc_on_err() {
  # Only records where an unexpected failure happened. The exit trap prints the result line.
  printf '::fail:: unexpected failure (exit %s) at line %s: %s\n' "$1" "$2" "$3" >&2
}

sc_on_exit() {
  local rc=$?
  trap - EXIT ERR
  local i
  # Cleanups run in reverse order of registration.
  for ((i = ${#SC_CLEANUPS[@]} - 1; i >= 0; i--)); do
    eval "${SC_CLEANUPS[$i]}" || true
  done
  if [ "$rc" -eq 0 ]; then
    printf '::result:: OK script=%s dry_run=%s\n' "$SC_SCRIPT" "$SC_DRY_RUN"
  else
    printf '::result:: FAIL script=%s code=%s dry_run=%s\n' "$SC_SCRIPT" "$rc" "$SC_DRY_RUN"
  fi
  exit "$rc"
}

# sc_on_cleanup <command-string>: run at exit (temp directories, background tunnels).
sc_on_cleanup() {
  SC_CLEANUPS+=("$1")
}

# sc_abs_path <path>: a path given on the command line is relative to where the operator ran the
# script, not to the repository root (the scripts change directory to the root).
sc_abs_path() {
  case "$1" in
    /* | [A-Za-z]:*) printf '%s' "$1" ;;
    *) printf '%s/%s' "$SC_CALLER_PWD" "$1" ;;
  esac
}

sc_step() { printf '::step:: %s\n' "$*"; }
sc_info() { printf '::info:: %s\n' "$*"; }
sc_warn() { printf '::warn:: %s\n' "$*" >&2; }

# sc_die <exit-code> <message...>
sc_die() {
  local code="$1"
  shift
  printf '::fail:: %s\n' "$*" >&2
  exit "$code"
}

sc_usage_error() {
  printf '::fail:: usage: %s\n' "$*" >&2
  printf 'Run with --help for the full usage.\n' >&2
  exit "$SC_E_USAGE"
}

# sc_help <script-path>: print the leading comment block of the script (its documentation).
sc_help() {
  awk 'NR == 1 && /^#!/ { next } /^#/ { sub(/^# ?/, ""); print; next } { exit }' "$1"
}

# ---------------------------------------------------------------------------------------------
# Command execution: dry-run plumbing, timeouts, read-only retries.
# ---------------------------------------------------------------------------------------------

sc_quote() {
  local out="" a
  for a in "$@"; do
    out+="$(printf '%q' "$a") "
  done
  printf '%s' "${out% }"
}

sc_dry_print() {
  printf '::dry-run:: %s\n' "$(sc_quote "$@")"
}

# sc_timeout <seconds> <command...>: run with a hard timeout. Maps a timeout to exit 124 for the
# caller to translate.
sc_timeout() {
  local secs="$1"
  shift
  if command -v timeout >/dev/null 2>&1; then
    timeout -k 10 "$secs" "$@"
  elif command -v gtimeout >/dev/null 2>&1; then
    gtimeout -k 10 "$secs" "$@"
  else
    sc_die "$SC_E_REFUSED" "the coreutils 'timeout' command is required (cloud calls must have a timeout)"
  fi
}

# sc_rc_die <rc> <what>: translate a command failure into the documented exit codes.
sc_rc_die() {
  local rc="$1" what="$2"
  if [ "$rc" -eq 124 ] || [ "$rc" -eq 137 ]; then
    sc_die "$SC_E_TIMEOUT" "timed out: $what"
  fi
  sc_die "$SC_E_FAIL" "failed (exit $rc): $what"
}

# sc_run <timeout-seconds> <command...>
# Runs a tool command with a timeout, or prints it in dry-run. Output streams to the terminal.
sc_run() {
  local secs="$1"
  shift
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print "$@"
    return 0
  fi
  printf '::exec:: %s\n' "$(sc_quote "$@")"
  local rc=0
  sc_timeout "$secs" "$@" || rc=$?
  if [ "$rc" -ne 0 ]; then
    sc_rc_die "$rc" "$(sc_quote "$@")"
  fi
}

# sc_run_logged <timeout-seconds> <logfile> <command...>
# Like sc_run, and also tees stdout and stderr into a file (never hides the output).
sc_run_logged() {
  local secs="$1" log="$2"
  shift 2
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print "$@"
    return 0
  fi
  printf '::exec:: %s\n' "$(sc_quote "$@")"
  local rc=0
  # PIPESTATUS[0] is the exit code of the command, not of tee. A failure is returned to the
  # caller (not fatal here) so that the caller can print evidence and choose the exit code.
  if ! sc_timeout "$secs" "$@" 2>&1 | tee "$log"; then
    rc=${PIPESTATUS[0]}
  fi
  return "$rc"
}

# sc_capture <var> <dry-run-placeholder> <timeout-seconds> <command...>
# Captures stdout of a command into a variable. In dry-run the command is printed, not run, and
# the variable receives the placeholder.
sc_capture() {
  local __var="$1" __ph="$2" __secs="$3"
  shift 3
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print "$@"
    printf -v "$__var" '%s' "$__ph"
    return 0
  fi
  local __out="" __rc=0
  __out="$(sc_timeout "$__secs" "$@")" || __rc=$?
  if [ "$__rc" -ne 0 ]; then
    sc_rc_die "$__rc" "$(sc_quote "$@")"
  fi
  printf -v "$__var" '%s' "$__out"
}

# sc_retry_read <attempts> <delay-seconds> <timeout-seconds> <command...>
# Retries a READ-ONLY command only. Never use it for a command that creates, changes or deletes.
sc_retry_read() {
  local attempts="$1" delay="$2" secs="$3"
  shift 3
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print "$@"
    return 0
  fi
  local n=1 rc=0
  while :; do
    rc=0
    sc_timeout "$secs" "$@" || rc=$?
    if [ "$rc" -eq 0 ]; then
      return 0
    fi
    if [ "$n" -ge "$attempts" ]; then
      return "$rc"
    fi
    sc_warn "read-only command failed (exit $rc), attempt $n of $attempts: $(sc_quote "$@")"
    n=$((n + 1))
    sleep "$delay"
  done
}

# ---------------------------------------------------------------------------------------------
# Environment, tools, git.
# ---------------------------------------------------------------------------------------------

# sc_require_env <name>: only dev and staging exist (CLAUDE.md "Approved environments").
sc_require_env() {
  case "${1:-}" in
    dev | staging) ;;
    *) sc_usage_error "--env must be dev or staging (got '${1:-}')" ;;
  esac
}

# sc_refuse_staging <what>: README residual R2. Staging is code only and is never applied,
# packaged or smoke-tested in this account.
sc_refuse_staging() {
  if [ "${SC_ENV:-}" = "staging" ]; then
    if [ "$SC_DRY_RUN" = 1 ]; then
      sc_warn "staging: only --dry-run is allowed; a real run of '$1' would be refused (README residual R2)"
      return 0
    fi
    sc_die "$SC_E_REFUSED" "$1 is refused for staging: staging is never applied in this account (infra/terraform/README.md residual R2). Only --dry-run is allowed."
  fi
}

# sc_require_tools <tool...>: in a real run a missing tool is a refusal; in dry-run a warning.
sc_require_tools() {
  local t
  for t in "$@"; do
    if ! command -v "$t" >/dev/null 2>&1; then
      if [ "$SC_DRY_RUN" = 1 ]; then
        sc_warn "tool '$t' not found on PATH (needed for a real run)"
      else
        sc_die "$SC_E_REFUSED" "required tool '$t' is not on PATH"
      fi
    fi
  done
}

# sc_refuse_xtrace: scripts that handle a bearer key must never run with command tracing.
sc_refuse_xtrace() {
  case "$-" in
    *x*) sc_die "$SC_E_REFUSED" "shell tracing (set -x / bash -x) is refused: it would print secrets" ;;
  esac
  if [ -n "${BASH_XTRACEFD:-}" ]; then
    sc_die "$SC_E_REFUSED" "BASH_XTRACEFD is set: refused (it would trace secrets)"
  fi
}

sc_utc_stamp() { date -u +%Y%m%dT%H%M%SZ; }
sc_utc_iso() { date -u +%Y-%m-%dT%H:%M:%SZ; }

# sc_sha256 <file>: prints the lowercase hex digest.
sc_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    sc_die "$SC_E_REFUSED" "sha256sum or shasum is required"
  fi
}

# ---------------------------------------------------------------------------------------------
# Approval artifacts: one private snapshot, no symbolic links (review 02, M2).
#
# A gated step (apply, empty-buckets, start) must not hash a file at one moment and use it at
# another. It copies every approval artifact ONCE into a private mktemp directory (mode 700),
# hashes the COPY, reads every gate value from the copy and hands only the copy to terraform or
# Step Functions. Symbolic links are refused anywhere on the artifact paths. Limit: a process
# running as the same user can still write into the private directory; the window is only the
# time between the copy and the use, and every consumer re-hashes the copy right before it.
# ---------------------------------------------------------------------------------------------

SC_PRIV=""

# sc_private_dir: creates the private directory once (sets SC_PRIV). Call it in the current shell,
# never inside $( ).
sc_private_dir() {
  [ -z "$SC_PRIV" ] || return 0
  SC_PRIV="$(mktemp -d)" || sc_die "$SC_E_FAIL" "mktemp -d failed"
  chmod 700 "$SC_PRIV" || sc_die "$SC_E_FAIL" "chmod 700 failed on the private directory"
  if [ ! -d "$SC_PRIV" ] || [ -L "$SC_PRIV" ]; then
    sc_die "$SC_E_FAIL" "the private directory is not a plain directory"
  fi
  sc_on_cleanup "rm -rf '$SC_PRIV'"
}

# sc_real_dir <dir>: the physical path (symbolic links resolved).
sc_real_dir() { (cd "$1" 2>/dev/null && pwd -P); }

# sc_ops_base: the directory the artifact paths are checked from. A relative ops directory is
# checked from the repository root (every component, including the .ops directory); an
# absolute one is checked from itself downward.
sc_ops_base() {
  case "$(sc_ops_dir)" in
    /* | [A-Za-z]:*) sc_ops_dir ;;
    *) printf '.' ;;
  esac
}

# sc_require_plain_dir <base> <dir> <what>: <dir> exists, lies below <base> (or <base> is "."),
# no component from <base> down is a symbolic link, and its physical path equals the physical
# path of <base> plus the same components (real paths are compared, not string prefixes).
sc_require_plain_dir() {
  local base="$1" dir="$2" what="$3" rel cur part expect="" real_base real_dir
  local -a parts=()
  if [ "$base" = "." ]; then
    rel="$dir"
  else
    case "$dir" in
      "$base"/*) rel="${dir#"$base"/}" ;;
      *) sc_die "$SC_E_REFUSED" "$what must be below $base" ;;
    esac
    [ ! -L "$base" ] || sc_die "$SC_E_REFUSED" "$what: '$base' is a symbolic link (refused)"
  fi
  cur="$base"
  IFS=/ read -r -a parts <<<"$rel"
  for part in "${parts[@]}"; do
    [ -n "$part" ] || continue
    cur="$cur/$part"
    [ ! -L "$cur" ] || sc_die "$SC_E_REFUSED" "$what: '$cur' is a symbolic link (refused)"
    expect+="/$part"
  done
  [ -d "$dir" ] || sc_die "$SC_E_REFUSED" "$what not found: $dir"
  real_base="$(sc_real_dir "$base")"
  real_dir="$(sc_real_dir "$dir")"
  if [ -z "$real_base" ] || [ -z "$real_dir" ] || [ "$real_dir" != "$real_base$expect" ]; then
    sc_die "$SC_E_REFUSED" "$what resolves outside its expected location (real path '$real_dir'): refused"
  fi
}

# sc_snapshot_file <src> <dst> [optional]: copy one approval artifact into the private directory.
# A symbolic link or a non-file is refused. A missing file is refused unless "optional" is given
# (then the return status is 1 and nothing is copied).
sc_snapshot_file() {
  local src="$1" dst="$2" opt="${3:-}"
  if [ -L "$src" ]; then
    sc_die "$SC_E_REFUSED" "$src is a symbolic link (refused)"
  fi
  if [ ! -f "$src" ]; then
    [ "$opt" = optional ] && return 1
    sc_die "$SC_E_REFUSED" "missing $src"
  fi
  cp -- "$src" "$dst" || sc_die "$SC_E_FAIL" "could not copy $src"
  chmod 600 "$dst" || sc_die "$SC_E_FAIL" "chmod failed on $dst"
}

# Git helpers. These are local, read-only and run even in dry-run.
sc_git_sha() {
  local sha
  sha="$(git -C "$SC_ROOT" rev-parse HEAD)"
  case "$sha" in
    *[!0-9a-f]* | "") sc_die "$SC_E_FAIL" "unexpected git commit id '$sha'" ;;
  esac
  printf '%s' "$sha"
}

# sc_tree_is_dirty: 0 when there is any tracked change or untracked (non-ignored) file.
sc_tree_is_dirty() {
  local status
  status="$(git -C "$SC_ROOT" status --porcelain --untracked-files=normal)"
  [ -n "$status" ]
}

# sc_require_clean_tree: refuse a dirty source tree (spec Phase 12 script requirements).
sc_require_clean_tree() {
  if sc_tree_is_dirty; then
    printf '::fail:: the working tree is dirty; commit or stash first. Changed paths:\n' >&2
    git -C "$SC_ROOT" status --porcelain --untracked-files=normal >&2 || true
    exit "$SC_E_REFUSED"
  fi
  sc_info "working tree is clean"
}

# ---------------------------------------------------------------------------------------------
# AWS identity (read-only).
# ---------------------------------------------------------------------------------------------

SC_ACCOUNT=""
SC_CALLER_ARN=""

# sc_aws_identity: sets SC_ACCOUNT and SC_CALLER_ARN from sts get-caller-identity (a read), checks
# the optional SCHOLARCHAIN_ALLOWED_ACCOUNT_ID, and prints the target account and Region.
sc_aws_identity() {
  local out=""
  sc_capture out "<account-id> <caller-arn>" "$SC_AWS_TIMEOUT_S" \
    aws sts get-caller-identity --query '[Account,Arn]' --output text
  SC_ACCOUNT="${out%%[[:space:]]*}"
  SC_CALLER_ARN="${out#*[[:space:]]}"
  if [ "$SC_DRY_RUN" != 1 ]; then
    case "$SC_ACCOUNT" in
      [0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]) ;;
      *) sc_die "$SC_E_FAIL" "sts returned an unexpected account id" ;;
    esac
    if [ -n "${SCHOLARCHAIN_ALLOWED_ACCOUNT_ID:-}" ] && [ "$SC_ACCOUNT" != "$SCHOLARCHAIN_ALLOWED_ACCOUNT_ID" ]; then
      sc_die "$SC_E_REFUSED" "the caller's account does not match SCHOLARCHAIN_ALLOWED_ACCOUNT_ID"
    fi
  fi
  sc_info "target account=$SC_ACCOUNT region=$SC_REGION caller=$SC_CALLER_ARN"
}

# ---------------------------------------------------------------------------------------------
# Operations directory, manifests, outputs files.
# ---------------------------------------------------------------------------------------------

# SCHOLARCHAIN_OPS_DIR holds plans, checksums, manifests and outputs. The default is .ops/ at the
# repository root (phase-12 D-03 item 8): git-ignored, so it never makes the tree dirty, and not
# under target/, so `sbt clean` does not remove a pending plan.
sc_ops_dir() {
  printf '%s' "${SCHOLARCHAIN_OPS_DIR:-.ops}"
}

# sc_kv_get <file> <key>: value of KEY=value in a manifest file (first match).
sc_kv_get() {
  local file="$1" key="$2"
  sed -n -E "s/^${key}=(.*)$/\\1/p" "$file" | head -n 1
}

# sc_json_get <file> <key>: a top-level scalar of a `terraform output -json` object. Prints nothing
# when absent or null. No jq is needed. Tolerant of both layouts (Phase 15 backlog 8a): the
# pretty-printed object (two-space indent, one key per line) and a compact single-line object
# (the keys of contract_outputs are unique and flat, so the first match is the top-level one).
sc_json_get() {
  local file="$1" key="$2"
  case "$key" in
    *[!a-z0-9_]* | "") sc_die "$SC_E_FAIL" "bad outputs key '$key'" ;;
  esac
  local line
  line="$(grep -E "^  \"${key}\":" "$file" | head -n 1 || true)"
  if [ -n "$line" ]; then
    printf '%s\n' "$line" | sed -E 's/^  "[a-z0-9_]+":[[:space:]]*//; s/,[[:space:]]*$//; s/^"//; s/"$//; s/^null$//'
    return 0
  fi
  # Compact or differently indented JSON: take the first "key": scalar anywhere in the file.
  line="$(grep -oE "\"${key}\"[[:space:]]*:[[:space:]]*(\"[^\"]*\"|[^,}[:space:]]+)" "$file" | head -n 1 || true)"
  [ -n "$line" ] || return 0
  printf '%s\n' "$line" | sed -E 's/^"[a-z0-9_]+"[[:space:]]*:[[:space:]]*//; s/^"//; s/"$//; s/^null$//'
}

# sc_json_pretty: stdin to stdout as two-space-indented JSON with jq, python3, python or node; when
# none is installed the input is copied unchanged (sc_json_get reads compact JSON too).
sc_json_pretty() {
  local text tool
  text="$(cat)"
  for tool in jq python3 python node; do
    command -v "$tool" >/dev/null 2>&1 || continue
    case "$tool" in
      jq) printf '%s' "$text" | jq --indent 2 . 2>/dev/null && return 0 ;;
      python3 | python) printf '%s' "$text" | "$tool" -c 'import json,sys; print(json.dumps(json.load(sys.stdin), indent=2))' 2>/dev/null && return 0 ;;
      node) printf '%s' "$text" | node -e 'process.stdout.write(JSON.stringify(JSON.parse(require("fs").readFileSync(0,"utf8")),null,2)+"\n")' 2>/dev/null && return 0 ;;
    esac
  done
  printf '%s\n' "$text"
}

# sc_backend_args: sets the array SC_BACKEND_ARGS for `terraform init`. Empty by default (then the
# operator's TF_CLI_ARGS_init, if any, supplies the partial backend settings). When the optional
# SCHOLARCHAIN_BACKEND_CONFIG names an untracked backend config file (bucket and kms_key_id of the
# state backend, infra/terraform/README.md "State backend"), the array holds one -backend-config
# argument for it. The file must be a regular file, not a link, and may not hold credential keys.
SC_BACKEND_ARGS=()
sc_backend_args() {
  SC_BACKEND_ARGS=()
  local f="${SCHOLARCHAIN_BACKEND_CONFIG:-}"
  [ -n "$f" ] || return 0
  f="$(sc_abs_path "$f")"
  if [ -L "$f" ] || [ ! -f "$f" ]; then
    sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_BACKEND_CONFIG is not a regular file: $f"
  fi
  if grep -Eqi '^[[:space:]]*(access_key|secret_key|token|session_token|profile|assume_role)' "$f"; then
    sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_BACKEND_CONFIG holds a credential or identity key (only bucket and kms_key_id belong there)"
  fi
  SC_BACKEND_ARGS=("-backend-config=$(sc_native_path "$f")")
  sc_info "terraform init uses the backend config file named by SCHOLARCHAIN_BACKEND_CONFIG"
}

# sc_json_nested_get <file> <outer-key> <inner-key>: a string member of a top-level object of a
# pretty-printed `terraform output -json` document (outer key at two spaces, inner key at four).
# Prints nothing when absent or null.
sc_json_nested_get() {
  local file="$1" outer="$2" inner="$3"
  case "$outer$inner" in
    *[!A-Za-z0-9_-]* | "") sc_die "$SC_E_FAIL" "bad outputs key '$outer' / '$inner'" ;;
  esac
  awk -v outer="$outer" -v inner="$inner" '
    $0 ~ "^  \"" outer "\": \\{" { inside = 1; next }
    inside && /^  \}/ { exit }
    inside && $0 ~ "^    \"" inner "\":" {
      sub(/^    "[^"]+":[ \t]*/, ""); sub(/,[ \t]*$/, ""); gsub(/^"|"$/, ""); if ($0 != "null") print; exit
    }' "$file"
}

# sc_json_list_get <file> <key>: the string items of a top-level array (items at four spaces),
# one per line. Prints nothing when absent or null.
sc_json_list_get() {
  local file="$1" key="$2"
  case "$key" in
    *[!a-z0-9_]* | "") sc_die "$SC_E_FAIL" "bad outputs key '$key'" ;;
  esac
  awk -v key="$key" '
    $0 ~ "^  \"" key "\": \\[" { inside = 1; next }
    inside && /^  \]/ { exit }
    inside { sub(/^[ \t]*"/, ""); sub(/",?[ \t]*$/, ""); if ($0 != "") print }' "$file"
}

# sc_native_path <path>: under MSYS or Git Bash a native Windows program (aws.exe) cannot open an
# MSYS path such as /tmp/x, so the path is converted with `cygpath -w`; elsewhere it is unchanged.
# Fail safe: a failed conversion is a refusal, never an empty path.
sc_native_path() {
  local f="$1" kernel win
  kernel="$(uname -s 2>/dev/null || true)"
  case "$kernel" in
    MINGW* | MSYS*)
      command -v cygpath >/dev/null 2>&1 || sc_die "$SC_E_REFUSED" "running under $kernel but cygpath is not available: the path cannot be converted for the native aws.exe"
      win="$(cygpath -w "$f")" || sc_die "$SC_E_REFUSED" "cygpath -w failed for $f"
      [[ "$win" =~ ^[A-Za-z]:\\[^[:cntrl:]]+$ ]] || sc_die "$SC_E_REFUSED" "cygpath -w did not give a Windows drive path ('${win:0:60}')"
      printf '%s' "$win"
      ;;
    *) printf '%s' "$f" ;;
  esac
}

# sc_require_hex <value> <name> <min> <max>
sc_require_hex() {
  local v="$1" name="$2" min="$3" max="$4"
  if ! printf '%s' "$v" | grep -Eq "^[0-9a-f]{${min},${max}}$"; then
    sc_usage_error "$name must be lowercase hexadecimal of length ${min} to ${max}"
  fi
}

# sc_safe_token <name> <value>: a conservative character set for values that go into file names,
# paths and JSON without escaping.
sc_safe_token() {
  if ! printf '%s' "$2" | grep -Eq '^[A-Za-z0-9._/:@=+-]+$'; then
    sc_die "$SC_E_FAIL" "$1 contains characters outside the safe set"
  fi
}
