#!/usr/bin/env bash
# validate-agent-files.sh -- ScholarChain agent-constitution validator.
#
# Authority: docs/course-spec.md line 366 (validates frontmatter, required
# tool fences, unique names, executable hooks, and JSON syntax), line 296
# (reviewer-class agents have no write tools), line 341 (code-reviewer: any
# write or edit is forbidden), and line 361 (narrow tools per agent).
#
# Usage:
#   Standalone: bash .claude/hooks/validate-agent-files.sh
#   Hook:       PostToolUse Edit|Write|MultiEdit, JSON payload on stdin.
#               Edits outside the constitutional surface (.claude/**,
#               .mcp.json, CLAUDE.md, docs/agents.md) exit 0 immediately.
#
# Exit 0: all checks pass. Exit 2: at least one failure (listed on stderr).
# Exit 2 from a PostToolUse hook does not undo the write; it feeds the
# failure list back to the agent so it repairs the file.

set -u

ROOT=${CLAUDE_PROJECT_DIR:-}
if [ -z "$ROOT" ]; then
  here=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
  ROOT=$(cd "$here/../.." 2>/dev/null && pwd)
fi
cd "$ROOT" || { printf 'validate-agent-files: cannot cd to %s\n' "$ROOT" >&2; exit 2; }

HAVE_JQ=0
command -v jq >/dev/null 2>&1 && HAVE_JQ=1
PY=""
for c in python3 python; do
  if command -v "$c" >/dev/null 2>&1 && "$c" -c 'import json' >/dev/null 2>&1; then PY=$c; break; fi
done

# ---------------------------------------------------------------- hook mode
if [ ! -t 0 ]; then
  INPUT=$(cat)
  if [ -n "$INPUT" ]; then
    FILE=""
    if [ "$HAVE_JQ" -eq 1 ]; then
      FILE=$(printf '%s' "$INPUT" | jq -r '.tool_input.file_path // .tool_input.notebook_path // empty' 2>/dev/null) || FILE=""
    elif [ -n "$PY" ]; then
      FILE=$(printf '%s' "$INPUT" | "$PY" -c '
import json, sys
try:
    d = json.load(sys.stdin)
except Exception:
    sys.exit(0)
ti = d.get("tool_input") or {}
sys.stdout.write(ti.get("file_path") or ti.get("notebook_path") or "")
' 2>/dev/null) || FILE=""
    fi
    f=$(printf '%s' "$FILE" | tr '\\' '/')
    case "$f" in
      */.claude/*|.claude/*|*/.mcp.json|.mcp.json|*/CLAUDE.md|CLAUDE.md|*/docs/agents.md|docs/agents.md) ;;
      *) exit 0 ;;
    esac
  fi
fi

# ---------------------------------------------------------------- checks
FAILS=0
fail() { FAILS=$((FAILS+1)); printf 'FAIL: %s\n' "$*" >&2; }
ok()   { printf 'ok:   %s\n' "$*"; }

REVIEWERS=" code-reviewer "
FORBIDDEN_FOR_REVIEWERS="Write Edit MultiEdit NotebookEdit Bash"

json_ok() {
  if [ "$HAVE_JQ" -eq 1 ]; then
    jq empty "$1" >/dev/null 2>&1
  elif [ -n "$PY" ]; then
    "$PY" -m json.tool "$1" >/dev/null 2>&1
  else
    return 2
  fi
}

# Extract a scalar frontmatter field (first match) from $1.
fm_field() {
  awk -v key="$2" '
    NR == 1 { if ($0 !~ /^---[[:space:]]*$/) exit; next }
    /^---[[:space:]]*$/ { exit }
    {
      line = $0; sub(/\r$/, "", line)
      if (index(line, key ":") == 1) {
        v = substr(line, length(key) + 2)
        sub(/^[[:space:]]+/, "", v); sub(/[[:space:]]+$/, "", v)
        gsub(/^["\047]|["\047]$/, "", v)
        print v; exit
      }
    }' "$1"
}

# Extract tools as one-per-line (supports "tools: A, B" and YAML list form).
fm_tools() {
  awk '
    NR == 1 { if ($0 !~ /^---[[:space:]]*$/) exit; next }
    /^---[[:space:]]*$/ { exit }
    {
      line = $0; sub(/\r$/, "", line)
      if (inlist) {
        if (line ~ /^[[:space:]]*-[[:space:]]*/) {
          sub(/^[[:space:]]*-[[:space:]]*/, "", line); gsub(/["\047]/, "", line)
          print line; next
        } else { inlist = 0 }
      }
      if (line ~ /^tools:/) {
        v = substr(line, 7); sub(/^[[:space:]]+/, "", v); sub(/[[:space:]]+$/, "", v)
        if (v == "") { inlist = 1; next }
        gsub(/^\[|\]$/, "", v); gsub(/["\047]/, "", v)
        n = split(v, parts, /,[[:space:]]*/)
        for (i = 1; i <= n; i++) { p = parts[i]; sub(/^[[:space:]]+/, "", p); sub(/[[:space:]]+$/, "", p); if (p != "") print p }
      }
    }' "$1"
}

has_key() { awk -v key="$2" 'NR==1{if($0!~/^---/)exit;next} /^---/{exit} index($0,key":")==1{f=1} END{exit !f}' "$1"; }

# 1. Agent files
NAMES_FILE=$(mktemp "${TMPDIR:-/tmp}/vaf.XXXXXX")
MCP_GRANTS_FILE=$(mktemp "${TMPDIR:-/tmp}/vaf.XXXXXX")
trap 'rm -f "$NAMES_FILE" "$MCP_GRANTS_FILE"' EXIT
count=0
if [ -d .claude/agents ]; then
  for f in .claude/agents/*.md; do
    [ -e "$f" ] || continue
    count=$((count+1))
    base=$(basename "$f" .md)
    first=$(head -n 1 "$f" | tr -d '\r')
    if [ "$first" != "---" ]; then
      fail "$f: missing YAML frontmatter (first line must be ---)."
      continue
    fi
    closing=$(awk 'NR>1 && /^---[[:space:]]*\r?$/ {print NR; exit}' "$f")
    if [ -z "$closing" ]; then
      fail "$f: frontmatter is not closed with ---."
      continue
    fi
    name=$(fm_field "$f" name)
    desc=$(fm_field "$f" description)
    if [ -z "$name" ]; then fail "$f: frontmatter has no name."; fi
    if [ -z "$desc" ]; then fail "$f: frontmatter has no description."; fi
    if ! has_key "$f" tools; then
      fail "$f: frontmatter has no explicit tools field (inherited tool access is forbidden)."
    else
      tools=$(fm_tools "$f")
      if [ -z "$tools" ]; then fail "$f: tools field is empty."; fi
      case "$tools" in *'*'*) fail "$f: wildcard tool grant is forbidden." ;; esac
    fi
    if [ -n "$name" ] && [ "$name" != "$base" ]; then
      fail "$f: name '$name' does not match filename '$base'."
    fi
    [ -n "$name" ] && printf '%s\t%s\n' "$name" "$f" >> "$NAMES_FILE"
    case "$REVIEWERS" in
      *" ${name:-$base} "*)
        t=$(fm_tools "$f")
        while IFS= read -r tool; do
          [ -z "$tool" ] && continue
          tb=${tool%%(*}
          for bad in $FORBIDDEN_FOR_REVIEWERS; do
            if [ "$tb" = "$bad" ]; then
              fail "$f: reviewer fence violated; reviewer-class agent has forbidden tool '$tool' (spec lines 296, 341)."
            fi
          done
        done <<EOF
$t
EOF
        # Reviewer MCP fence: only read-only GitHub tools (get_/list_/search_).
        while IFS= read -r tool; do
          case "$tool" in
            mcp__*)
              case "$tool" in
                mcp__github__get_*|mcp__github__list_*|mcp__github__search_*) ;;
                *) fail "$f: reviewer fence violated; MCP tool '$tool' is not a read-only GitHub tool (spec lines 296, 341, 396)." ;;
              esac ;;
          esac
        done <<EOF
$t
EOF
        ;;
    esac
    fm_tools "$f" | grep '^mcp__' >> "$MCP_GRANTS_FILE"
  done
  dups=$(cut -f1 "$NAMES_FILE" | sort | uniq -d)
  if [ -n "$dups" ]; then
    for d in $dups; do
      fail "duplicate agent name '$d' in: $(awk -F'\t' -v n="$d" '$1==n{printf "%s ", $2}' "$NAMES_FILE")"
    done
  fi
  ok "scanned $count agent file(s) in .claude/agents"
else
  fail ".claude/agents directory is missing."
fi

# 2. JSON syntax
for j in .claude/settings.json .mcp.json; do
  if [ ! -f "$j" ]; then
    fail "$j is missing."
    continue
  fi
  json_ok "$j"
  rc=$?
  if [ "$rc" -eq 0 ]; then ok "$j parses as JSON"
  elif [ "$rc" -eq 2 ]; then fail "$j: cannot validate JSON (install jq or python3)."
  else fail "$j: invalid JSON."; fi
done

# 2b. Every MCP server in .mcp.json is granted to at least one agent, and
#     every agent MCP grant names a configured server (orphan audit).
if [ -f .mcp.json ] && json_ok .mcp.json; then
  if [ "$HAVE_JQ" -eq 1 ]; then
    servers=$(jq -r '.mcpServers // {} | keys[]' .mcp.json 2>/dev/null)
  elif [ -n "$PY" ]; then
    servers=$("$PY" -c 'import json; print("\n".join(json.load(open(".mcp.json")).get("mcpServers", {}).keys()))')
  else
    servers=""
  fi
  for sv in $servers; do
    if grep -q "^mcp__${sv}__" "$MCP_GRANTS_FILE"; then ok "MCP server $sv is granted to at least one agent"
    else fail "orphan MCP server '$sv' in .mcp.json is granted to no agent."; fi
  done
  while IFS= read -r g; do
    [ -z "$g" ] && continue
    sv=${g#mcp__}; sv=${sv%%__*}
    printf '%s\n' "$servers" | grep -qx -- "$sv" || fail "agent tool '$g' names MCP server '$sv' that is not in .mcp.json."
  done < "$MCP_GRANTS_FILE"
fi

# 3. Hooks referenced from settings.json exist and are executable
if [ -f .claude/settings.json ] && json_ok .claude/settings.json; then
  if [ "$HAVE_JQ" -eq 1 ]; then
    cmds=$(jq -r '.hooks // {} | .[] | .[] | .hooks[]? | .command // empty' .claude/settings.json 2>/dev/null)
  elif [ -n "$PY" ]; then
    cmds=$("$PY" -c '
import json
d = json.load(open(".claude/settings.json"))
for groups in (d.get("hooks") or {}).values():
    for g in groups:
        for h in g.get("hooks", []):
            if h.get("command"): print(h["command"])
')
  else
    cmds=""
  fi
  refs=$(printf '%s\n' "$cmds" | grep -o '\.claude/hooks/[A-Za-z0-9._-]*' | sort -u)
  if [ -z "$refs" ]; then fail ".claude/settings.json references no hook scripts."; fi
  for r in $refs; do
    if [ ! -f "$r" ]; then fail "hook $r is referenced in settings.json but does not exist."
    elif [ ! -x "$r" ]; then fail "hook $r is not executable (chmod +x $r)."
    else ok "hook $r exists and is executable"; fi
  done
  for h in .claude/hooks/*.sh; do
    [ -e "$h" ] || continue
    printf '%s\n' "$refs" | grep -qx "$h" || fail "orphan hook $h exists but is not referenced in settings.json."
  done
fi

if [ "$FAILS" -gt 0 ]; then
  printf 'validate-agent-files: %d failure(s). Fix them before reporting; factory-engineer owns these files.\n' "$FAILS" >&2
  exit 2
fi
printf 'validate-agent-files: all checks passed.\n'
exit 0
