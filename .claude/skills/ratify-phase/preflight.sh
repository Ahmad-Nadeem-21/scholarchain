#!/usr/bin/env bash
# preflight.sh -- read-only checks before a phase is ratified (ratify-phase skill).
# Usage: bash .claude/skills/ratify-phase/preflight.sh <phase-number>
# Exit 0: no FAIL. Exit 1: at least one FAIL. Never writes any file.
set -u
n=${1:-}
case "$n" in ''|*[!0-9]*) echo "usage: preflight.sh <phase-number>" >&2; exit 2 ;; esac
nn=$(printf '%02d' "$((10#$n))")
root=${CLAUDE_PROJECT_DIR:-$(git rev-parse --show-toplevel 2>/dev/null || pwd)}
cd "$root" || exit 2
dir="docs/agent-runs/phase-$nn"
fails=0
fail() { fails=$((fails+1)); echo "FAIL: $*"; }
warn() { echo "WARN: $*"; }
ok()   { echo "ok:   $*"; }

[ -d "$dir" ] || { fail "$dir does not exist"; exit 1; }
[ -f "$dir/prompt.md" ] && ok "prompt.md" || fail "$dir/prompt.md missing"
ls "$dir"/agent-report*.md >/dev/null 2>&1 && ok "agent report(s)" || fail "no agent-report*.md"
[ -f "$dir/commands.md" ] && ok "commands.md" || warn "commands.md missing (README: required)"
reviews=$(ls "$dir"/review-report*.md 2>/dev/null | sort -V)
if [ -z "$reviews" ]; then
  fail "no review-report*.md"
else
  latest=$(printf '%s\n' "$reviews" | tail -n 1)
  if grep -qiE 'REQUEST_CHANGES' "$latest" && ! grep -qiE '\bAPPROVE\b' "$latest"; then
    fail "latest review $(basename "$latest") is REQUEST_CHANGES"
  elif grep -qiE '\bAPPROVE\b' "$latest"; then
    ok "latest review $(basename "$latest") contains APPROVE"
  else
    warn "latest review $(basename "$latest"): no verdict word found"
  fi
fi
for r in "$dir"/repair-*.md; do
  [ -e "$r" ] || continue
  case "$(basename "$r")" in repair-report*) continue ;; esac
  grep -q '^## Outcome' "$r" && ok "$(basename "$r") has Outcome" || fail "$(basename "$r") has no '## Outcome' section"
done
if [ -f "$dir/human-gate.md" ]; then
  grep -qiE 'ratif' "$dir/human-gate.md" && ok "human-gate.md mentions ratification" || fail "human-gate.md has no ratification statement (human-only)"
else
  fail "human-gate.md missing (human-only file)"
fi
[ -s "$dir/commit.txt" ] && warn "commit.txt already has content: $(head -n 1 "$dir/commit.txt")"

if bash .claude/hooks/verify-tests-ran.sh --check >/dev/null 2>&1; then
  ok "test marker fresh"
else
  fail "test marker stale or missing; run sbt check (see verify-tests-ran.sh --check)"
fi
if git status --porcelain | grep -qE ' (\.claude/|\.mcp\.json|CLAUDE\.md|docs/agents\.md)'; then
  if bash .claude/hooks/validate-agent-files.sh >/dev/null 2>&1; then ok "constitution validator passes"; else fail "validate-agent-files.sh fails"; fi
  warn "constitutional files changed: restart the session after ratifying"
fi
echo "preflight: $fails FAIL(s)"
[ "$fails" -eq 0 ]
