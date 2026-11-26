#!/usr/bin/env bash
# verify-raw-evidence.sh -- verify that committed raw evidence is byte-exact (SHA-256).
# Owner: infra-engineer (scripts/**). Read-only: writes nothing in the repository, makes no AWS call
# and no Terraform call. The only thing it creates is one mktemp directory (with --clone), which it
# removes at exit.
#
# PURPOSE
#   Every tracked SHA256SUMS and SHA256SUMS-* file (discovered with git ls-files, not hardcoded) is
#   checked with `sha256sum -c`, run in that file's own directory (its paths are relative to it).
#   With --clone the committed HEAD is cloned fresh, which proves the evidence is byte-exact on a
#   clean checkout (line-ending normalization of a committed blob shows up as FAILED).
#
# USAGE
#   bash scripts/verify-raw-evidence.sh [--repo <path>] [--clone] [--autocrlf-true] [--help]
#
# ARGUMENTS
#   --repo <path>     Repository to verify (default: the repository root of this script).
#   --clone           Verify a fresh `git clone -q -c core.autocrlf=false <repo> <tmpdir>` of the
#                     committed HEAD instead of the working tree. Uncommitted changes are not seen.
#   --autocrlf-true   With --clone: clone with core.autocrlf=true (emulates the Windows default).
#   --help, -h        Print this text.
#
# EXPECTED-UNVERIFIABLE
#   A file named EXPECTED-UNVERIFIABLE next to a SHA256SUMS* file lists, one per line, paths exactly
#   as written in that SHA256SUMS file ('#' starts a comment line; blank lines ignored; UTF-8, LF).
#   Such an entry that is ABSENT is reported EXPECTED-MISSING and does not fail the run. If it is
#   present it must verify like any other entry.
#
# OUTPUT
#   One block per SUMS file: "SUMS <path> OK=n FAILED=n EXPECTED-MISSING=n", then each non-OK line.
#   Final line: "TOTAL sums=n OK=n FAILED=n EXPECTED-MISSING=n" and "RESULT PASS|FAIL".
#   Step markers: "STEP verify-raw-evidence <name>".
#
# EXIT CODES
#   0  no FAILED entry          1  at least one FAILED entry (or an unreadable/malformed SUMS file)
#   2  usage or environment error (bad argument, not a git repository, no sha256sum, clone failed,
#      no SUMS file found)
#
# EXAMPLES
#   bash scripts/verify-raw-evidence.sh
#   bash scripts/verify-raw-evidence.sh --clone
#   bash scripts/verify-raw-evidence.sh --clone --autocrlf-true
#   bash scripts/verify-raw-evidence.sh --repo /path/to/checkout

set -Eeuo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/.." && pwd)"
CLONE=0
CRLF=0
TMP=""

usage() { sed -n '2,/^set -E/p' "${BASH_SOURCE[0]}" | sed '$d' | sed 's/^# \{0,1\}//'; }
die2() { echo "ERROR: $*" >&2; exit 2; }

cleanup() {
  if [ -n "$TMP" ] && [ -d "$TMP" ]; then rm -rf "$TMP"; fi
}
trap cleanup EXIT

while [ $# -gt 0 ]; do
  case "$1" in
    --repo)
      [ $# -ge 2 ] || die2 "--repo needs a path"
      [ -d "$2" ] || die2 "--repo path is not a directory: $2"
      REPO="$(cd "$2" && pwd)"; shift 2 ;;
    --clone) CLONE=1; shift ;;
    --autocrlf-true) CRLF=1; shift ;;
    --help|-h) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

[ "$CRLF" -eq 0 ] || [ "$CLONE" -eq 1 ] || die2 "--autocrlf-true needs --clone"
command -v sha256sum >/dev/null 2>&1 || die2 "sha256sum not found"
command -v git >/dev/null 2>&1 || die2 "git not found"
git -C "$REPO" rev-parse --git-dir >/dev/null 2>&1 || die2 "not a git repository: $REPO"

# Discover the SUMS files from the tracked file list of the repository being verified.
echo "STEP verify-raw-evidence discover repo=$REPO clone=$CLONE autocrlf-true=$CRLF"
SUMS_LIST=()
while IFS= read -r -d '' f; do
  case "${f##*/}" in
    SHA256SUMS|SHA256SUMS-*) SUMS_LIST+=("$f") ;;
  esac
done < <(git -C "$REPO" ls-files -z)
[ "${#SUMS_LIST[@]}" -gt 0 ] || die2 "no tracked SHA256SUMS* file found in $REPO"

ROOT="$REPO"
if [ "$CLONE" -eq 1 ]; then
  TMP="$(mktemp -d)" || die2 "mktemp failed"
  echo "STEP verify-raw-evidence clone"
  AC="false"; [ "$CRLF" -eq 1 ] && AC="true"
  git clone -q -c "core.autocrlf=$AC" "$REPO" "$TMP/clone" || die2 "git clone failed"
  ROOT="$TMP/clone"
fi

T_SUMS=0; T_OK=0; T_FAIL=0; T_EXP=0

for rel in "${SUMS_LIST[@]}"; do
  dir="$ROOT/$(dirname "$rel")"
  base="$(basename "$rel")"
  T_SUMS=$((T_SUMS + 1))
  ok=0; failed=0; expmiss=0
  lines=()

  declare -A EXPECT=()
  if [ -f "$dir/EXPECTED-UNVERIFIABLE" ]; then
    while IFS= read -r l || [ -n "$l" ]; do
      l="${l%$'\r'}"
      case "$l" in ''|'#'*) continue ;; esac
      EXPECT["$l"]=1
    done < "$dir/EXPECTED-UNVERIFIABLE"
  fi

  if [ ! -f "$dir/$base" ]; then
    failed=$((failed + 1)); lines+=("  FAILED $rel: SUMS file missing")
  else
    rc=0
    out="$(cd "$dir" && sha256sum -c -- "$base" 2>&1)" || rc=$?
    seen_problem=0
    while IFS= read -r line; do
      case "$line" in
        *': OK') ok=$((ok + 1)) ;;
        *': FAILED open or read')
          name="${line%: FAILED open or read}"
          if [ -n "${EXPECT[$name]+x}" ]; then
            expmiss=$((expmiss + 1)); lines+=("  EXPECTED-MISSING $name")
          else
            failed=$((failed + 1)); seen_problem=1; lines+=("  $line")
          fi ;;
        *': FAILED')
          failed=$((failed + 1)); seen_problem=1; lines+=("  $line") ;;
        *'improperly formatted'*|*'no properly formatted'*)
          failed=$((failed + 1)); seen_problem=1; lines+=("  $line") ;;
        *'No such file or directory'*|*'WARNING:'*|'') ;;
        *) lines+=("  note: $line") ;;
      esac
    done <<< "$out"
    # A non-zero exit that no per-file line explains (and is not only expected-missing) is a failure.
    if [ "$rc" -ne 0 ] && [ "$seen_problem" -eq 0 ] && [ "$expmiss" -eq 0 ]; then
      failed=$((failed + 1)); lines+=("  FAILED $rel: sha256sum exit $rc without a per-file result")
    fi
  fi
  unset EXPECT

  echo "SUMS $rel OK=$ok FAILED=$failed EXPECTED-MISSING=$expmiss"
  for l in "${lines[@]+"${lines[@]}"}"; do echo "$l"; done
  T_OK=$((T_OK + ok)); T_FAIL=$((T_FAIL + failed)); T_EXP=$((T_EXP + expmiss))
done

echo "TOTAL sums=$T_SUMS OK=$T_OK FAILED=$T_FAIL EXPECTED-MISSING=$T_EXP"
if [ "$T_FAIL" -gt 0 ]; then echo "RESULT FAIL"; exit 1; fi
echo "RESULT PASS"
exit 0
