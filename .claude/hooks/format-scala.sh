#!/usr/bin/env bash
# format-scala.sh -- ScholarChain PostToolUse formatter.
#
# Authority: docs/course-spec.md line 364 (runs formatting after Scala writes
# and exits harmlessly when no Scala file changed) and line 388 (format Scala
# after edits).
#
# Behavior:
#   * Reads hook JSON on stdin; takes tool_input.file_path (or notebook_path).
#   * Only *.scala and *.sbt files are formatted; everything else exits 0.
#   * Prefers a scalafmt binary (scalafmt, then scalafmt-native, then
#     coursier launch). Falls back to `sbt scalafmtOnly <file>` only when
#     SCHOLARCHAIN_FORMAT_WITH_SBT=1, because a cold sbt start is slow.
#   * Never blocks: formatter absence or failure is reported on stderr and the
#     hook exits 0. `sbt check` (build-engineer) is the enforcing format gate.

set -u

INPUT=$(cat)

# CR bytes are stripped from the extracted path: jq.exe and Windows python
# write CRLF in text mode, and a trailing \r would make *.scala never match
# (review finding M3), silently skipping the formatter.
FILE=""
if command -v jq >/dev/null 2>&1; then
  FILE=$(printf '%s' "$INPUT" | jq -j '.tool_input.file_path // .tool_input.notebook_path // empty' 2>/dev/null | tr -d '\r') || FILE=""
else
  for c in python3 python; do
    if command -v "$c" >/dev/null 2>&1; then
      FILE=$(printf '%s' "$INPUT" | "$c" -c '
import json, sys
try:
    d = json.loads(sys.stdin.buffer.read().decode("utf-8", "replace"))
except Exception:
    sys.exit(0)
ti = (d.get("tool_input") or {}) if isinstance(d, dict) else {}
sys.stdout.buffer.write((ti.get("file_path") or ti.get("notebook_path") or "").encode("utf-8", "replace"))
' 2>/dev/null | tr -d '\r') || FILE=""
      break
    fi
  done
fi

[ -z "$FILE" ] && exit 0
case "$FILE" in
  *.scala|*.sbt) ;;
  *) exit 0 ;;
esac
[ -f "$FILE" ] || exit 0

ROOT=${CLAUDE_PROJECT_DIR:-$(pwd)}
CONF_ARGS=()
[ -f "$ROOT/.scalafmt.conf" ] && CONF_ARGS=(--config "$ROOT/.scalafmt.conf")

note() { printf 'format-scala: %s\n' "$*" >&2; }

run_fmt() {
  if command -v scalafmt >/dev/null 2>&1; then
    scalafmt --quiet ${CONF_ARGS[@]+"${CONF_ARGS[@]}"} "$FILE"
    return $?
  fi
  if command -v scalafmt-native >/dev/null 2>&1; then
    scalafmt-native --quiet ${CONF_ARGS[@]+"${CONF_ARGS[@]}"} "$FILE"
    return $?
  fi
  if command -v cs >/dev/null 2>&1 && [ -f "$ROOT/.scalafmt.conf" ]; then
    cs launch scalafmt -- --quiet ${CONF_ARGS[@]+"${CONF_ARGS[@]}"} "$FILE"
    return $?
  fi
  if [ "${SCHOLARCHAIN_FORMAT_WITH_SBT:-0}" = "1" ] && command -v sbt >/dev/null 2>&1 && [ -f "$ROOT/build.sbt" ]; then
    (cd "$ROOT" && sbt -batch -no-colors "scalafmtOnly $FILE")
    return $?
  fi
  return 127
}

if [ ! -f "$ROOT/.scalafmt.conf" ]; then
  note "no .scalafmt.conf at project root yet (owned by build-engineer); skipping $FILE."
  exit 0
fi

run_fmt >/dev/null 2>"${TMPDIR:-/tmp}/format-scala.$$.err"
rc=$?
if [ "$rc" -eq 127 ]; then
  note "no scalafmt, scalafmt-native, or coursier found; skipped $FILE. Install scalafmt or set SCHOLARCHAIN_FORMAT_WITH_SBT=1. sbt check remains the enforcing gate."
elif [ "$rc" -ne 0 ]; then
  note "formatter returned $rc for $FILE (often a syntax error); not blocking. Details:"
  head -n 20 "${TMPDIR:-/tmp}/format-scala.$$.err" >&2 2>/dev/null
fi
rm -f "${TMPDIR:-/tmp}/format-scala.$$.err" 2>/dev/null
exit 0
