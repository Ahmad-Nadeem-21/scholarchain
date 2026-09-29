#!/usr/bin/env bash
# verify-tests-ran.sh -- ScholarChain Stop / SubagentStop gate.
#
# Authority: docs/course-spec.md line 299 (tests must run before implementation
# work is reported complete), line 365 (prevent a source-changing agent from
# stopping until the test marker is newer than relevant source changes), and
# line 389 (refuse completion after source changes when the marker is stale).
#
# Marker: .claude/.last-test-run (spec line 1021), written only by the sbt
# markTestRun task that `sbt check` runs after all tests pass (defined by
# build-engineer). This hook never runs sbt itself and never writes the marker.
#
# Exit 0: allowed to stop. Exit 2: stop refused; stderr tells the agent why.

set -u

INPUT=$(cat)

active=""
if command -v jq >/dev/null 2>&1; then
  active=$(printf '%s' "$INPUT" | jq -r '.stop_hook_active // false' 2>/dev/null) || active=""
else
  for c in python3 python; do
    if command -v "$c" >/dev/null 2>&1; then
      active=$(printf '%s' "$INPUT" | "$c" -c '
import json, sys
try:
    d = json.load(sys.stdin)
except Exception:
    d = {}
sys.stdout.write("true" if d.get("stop_hook_active") is True else "false")
' 2>/dev/null) || active=""
      break
    fi
  done
fi
# Prevent an infinite stop loop: when Claude Code is already continuing
# because of this hook, let it stop.
[ "$active" = "true" ] && exit 0

ROOT=${CLAUDE_PROJECT_DIR:-$(pwd)}
cd "$ROOT" 2>/dev/null || exit 0

# No sbt build yet: nothing to verify.
[ -f build.sbt ] || exit 0

MARKER=.claude/.last-test-run

# Relevant sources: *.scala and *.sbt anywhere outside build output, plus
# everything under project/ except project/target and project/project.
list_sources() {
  find . \
    \( -name .git -o -name target -o -name .bsp -o -name .metals -o -name .bloop \
       -o -name .idea -o -name node_modules -o -path ./project/project \) -prune \
    -o -type f \( -name '*.scala' -o -name '*.sbt' -o -path './project/*' \) "$@" -print 2>/dev/null
}

if [ ! -f "$MARKER" ]; then
  first=$(list_sources | head -n 1)
  if [ -n "$first" ]; then
    {
      printf 'STOP REFUSED by .claude/hooks/verify-tests-ran.sh\n'
      printf '  Test marker %s is missing but Scala/sbt sources exist (e.g. %s).\n' "$MARKER" "$first"
      printf '  Action: run sbt check, fix any failures, then finish. Report the exact pass/fail output.\n'
      printf '  If you cannot make it pass, report BLOCKED-ON with the failing output and the owning agent (spec lines 299, 304).\n'
    } >&2
    exit 2
  fi
  exit 0
fi

newer=$(list_sources -newer "$MARKER" | head -n 10)
if [ -n "$newer" ]; then
  {
    printf 'STOP REFUSED by .claude/hooks/verify-tests-ran.sh\n'
    printf '  These sources changed after the last sbt check (%s):\n' "$MARKER"
    printf '%s\n' "$newer" | sed 's/^/    /'
    printf '  Action: run sbt check, fix any failures, then finish. Report the exact pass/fail output.\n'
    printf '  If you cannot make it pass, report BLOCKED-ON with the failing output and the owning agent (spec lines 299, 304).\n'
  } >&2
  exit 2
fi
exit 0
