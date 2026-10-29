#!/usr/bin/env bash
# session-start.sh -- ScholarChain SessionStart context hook.
#
# Prints a short status block that Claude Code adds to the session context:
# current phase folder, last ratified phase commit, and test-marker freshness.
# Read-only: it never writes repository files and never touches the marker.
#
# Never blocks: always exits 0.

set -u
cat >/dev/null 2>&1 || true   # drain hook JSON on stdin
ROOT=${CLAUDE_PROJECT_DIR:-$(pwd)}
cd "$ROOT" 2>/dev/null || exit 0

phase=$(ls -d docs/agent-runs/phase-[0-9][0-9] 2>/dev/null | sort | tail -n 1)
last=$(git log --oneline -200 2>/dev/null | grep -m 1 -E '^[0-9a-f]+ Phase [0-9]+: ratify' || true)

stale=""
marker="unknown"
if [ -f .claude/hooks/verify-tests-ran.sh ]; then
  out=$(timeout 20 bash .claude/hooks/verify-tests-ran.sh --check 2>&1); rc=$?
  if [ "$rc" -eq 0 ]; then marker="fresh"
  elif [ "$rc" -eq 1 ]; then
    n=$(printf '%s\n' "$out" | grep -cE '\.(scala|sbt)$|^\./project/' || true)
    marker="STALE (${n} source file(s) newer than .claude/.last-test-run)"
  fi
fi

echo "ScholarChain session status:"
echo "- Latest phase evidence folder: ${phase:-none}"
echo "- Last ratified phase commit: ${last:-none found}"
echo "- Test marker: ${marker}. Run sbt check before reporting COMPLETE."
echo "- Inner loop: prefer the Metals MCP tools (compile-module, test) over cold sbt runs; sbt check is still the definition of done."
exit 0
