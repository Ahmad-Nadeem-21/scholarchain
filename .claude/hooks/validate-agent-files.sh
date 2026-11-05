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
# Checks (FAIL blocks; WARN is reported only):
#   1. Agent files: frontmatter, name = filename, description, explicit
#      non-wildcard tools, unique names, no Agent/Task/PowerShell tools,
#      reviewer fence (no write tools; GitHub MCP get_/list_/search_ only).
#   2. Roster: every agent file has a row in the docs/agents.md ownership map
#      and every ownership-map agent has a file.
#   3. Commands: frontmatter description and allowed-tools, no write tools or
#      unrestricted Bash, and every agent named in the body exists.
#   4. JSON syntax of .claude/settings.json and .mcp.json.
#   5. MCP: no orphan server; every agent grant names a configured server;
#      agent tools fields match the docs/agents.md "MCP tool grants" table
#      exactly; unpinned server images or packages are WARN.
#   6. Floor: permissions.deny keeps the floor rules; allow rules are exact
#      (no wildcards) and grant no write tools; hook matchers still route
#      Bash, PowerShell, the file tools, and mcp__aws-api__call_aws to the
#      guard, Edit|Write|MultiEdit to the formatter and this validator, and
#      Stop / SubagentStop to verify-tests-ran; every floor hook runs through
#      the CR-stripping wrapper with its required fail direction: guard and
#      validator block on any non-zero exit (the guard is also killed after
#      20 s, hook timeout >= 30 s); the formatter wrapper reports a formatter
#      that cannot run with exit 2; the Stop wrappers pass only 0 and 2 and
#      refuse otherwise, releasing after 3 consecutive wrapper failures; no
#      floor wrapper passes exit "$rc" through; env does not set
#      SCHOLARCHAIN_FACTORY_SESSION.
#   7. Hooks: referenced scripts exist and are executable, no orphan scripts
#      (tool scripts listed in TOOL_SCRIPTS are exempt), no CR bytes, bash -n
#      passes; git index mode 100755 and a .gitattributes eol=lf rule are WARN.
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

# Tool scripts that live in .claude/hooks/ but are not hooks.
TOOL_SCRIPTS=".claude/hooks/guard-selftest.sh"

# ---------------------------------------------------------------- hook mode
if [ ! -t 0 ]; then
  INPUT=$(cat)
  if [ -n "$INPUT" ]; then
    FILE=""
    if [ -n "$PY" ]; then
      FILE=$(printf '%s' "$INPUT" | "$PY" -c '
import json, sys
try:
    d = json.loads(sys.stdin.buffer.read().decode("utf-8", "replace"))
except Exception:
    sys.exit(0)
ti = d.get("tool_input") or {} if isinstance(d, dict) else {}
sys.stdout.buffer.write((ti.get("file_path") or ti.get("notebook_path") or "").encode("utf-8", "replace"))
' 2>/dev/null | tr -d '\r') || FILE=""
    elif [ "$HAVE_JQ" -eq 1 ]; then
      FILE=$(printf '%s' "$INPUT" | jq -j '.tool_input.file_path // .tool_input.notebook_path // empty' 2>/dev/null | tr -d '\r') || FILE=""
    fi
    f=$(printf '%s' "$FILE" | tr '\\' '/' | tr '[:upper:]' '[:lower:]')
    case "$f" in
      */.claude/*|.claude/*|*/.mcp.json|.mcp.json|*/claude.md|claude.md|*/docs/agents.md|docs/agents.md) ;;
      *) exit 0 ;;
    esac
  fi
fi

# ---------------------------------------------------------------- checks
FAILS=0
WARNS=0
fail() { FAILS=$((FAILS+1)); printf 'FAIL: %s\n' "$*" >&2; }
warn() { WARNS=$((WARNS+1)); printf 'WARN: %s\n' "$*" >&2; }
ok()   { printf 'ok:   %s\n' "$*"; }

REVIEWERS=" code-reviewer "
FORBIDDEN_FOR_REVIEWERS="Write Edit MultiEdit NotebookEdit Bash PowerShell"
FORBIDDEN_FOR_ALL="Agent Task PowerShell"

json_ok() {
  if [ -n "$PY" ]; then
    "$PY" -c 'import json,sys; json.load(open(sys.argv[1], encoding="utf-8"))' "$1" >/dev/null 2>&1
  elif [ "$HAVE_JQ" -eq 1 ]; then
    jq empty "$1" >/dev/null 2>&1
  else
    return 2
  fi
}

# Extract a scalar frontmatter field (first match) from $1.
fm_field() {
  awk -v key="$2" '
    NR == 1 { if ($0 !~ /^---[[:space:]]*\r?$/) exit; next }
    /^---[[:space:]]*\r?$/ { exit }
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

# Extract a comma or YAML-list field as one item per line.
fm_list() {
  awk -v key="$2" '
    NR == 1 { if ($0 !~ /^---[[:space:]]*\r?$/) exit; next }
    /^---[[:space:]]*\r?$/ { exit }
    {
      line = $0; sub(/\r$/, "", line)
      if (inlist) {
        if (line ~ /^[[:space:]]*-[[:space:]]*/) {
          sub(/^[[:space:]]*-[[:space:]]*/, "", line); gsub(/["\047]/, "", line)
          print line; next
        } else { inlist = 0 }
      }
      if (index(line, key ":") == 1) {
        v = substr(line, length(key) + 2); sub(/^[[:space:]]+/, "", v); sub(/[[:space:]]+$/, "", v)
        if (v == "") { inlist = 1; next }
        gsub(/^\[|\]$/, "", v); gsub(/["\047]/, "", v)
        # split on commas that are not inside parentheses
        depth = 0; cur = ""
        for (i = 1; i <= length(v); i++) {
          ch = substr(v, i, 1)
          if (ch == "(") depth++
          if (ch == ")") depth--
          if (ch == "," && depth == 0) { gsub(/^[[:space:]]+|[[:space:]]+$/, "", cur); if (cur != "") print cur; cur = ""; continue }
          cur = cur ch
        }
        gsub(/^[[:space:]]+|[[:space:]]+$/, "", cur); if (cur != "") print cur
      }
    }' "$1"
}
fm_tools() { fm_list "$1" tools; }

# has_cr FILE: true if FILE contains a CR byte. (Git for Windows grep strips
# CR in text mode, so grep cannot be used for this.)
has_cr() { [ -n "$(tr -cd '\r' < "$1" 2>/dev/null | head -c 1)" ]; }

has_key() { awk -v key="$2" 'NR==1{if($0!~/^---/)exit;next} /^---/{exit} index($0,key":")==1{f=1} END{exit !f}' "$1"; }

frontmatter_closed() {
  local first
  first=$(head -n 1 "$1" | tr -d '\r')
  [ "$first" = "---" ] || return 1
  [ -n "$(awk 'NR>1 && /^---[[:space:]]*\r?$/ {print NR; exit}' "$1")" ]
}

TMPD=$(mktemp -d "${TMPDIR:-/tmp}/vaf.XXXXXX") || { printf 'validate-agent-files: mktemp failed\n' >&2; exit 2; }
trap 'rm -f "$TMPD"/* 2>/dev/null; rmdir "$TMPD" 2>/dev/null' EXIT
NAMES_FILE=$TMPD/names
GRANTS_FILE=$TMPD/grants   # agent<TAB>mcp tool
: > "$NAMES_FILE"; : > "$GRANTS_FILE"

# 1. Agent files
count=0
AGENT_NAMES=" "
if [ -d .claude/agents ]; then
  for f in .claude/agents/*.md; do
    [ -e "$f" ] || continue
    count=$((count+1))
    base=$(basename "$f" .md)
    if ! frontmatter_closed "$f"; then
      fail "$f: missing or unclosed YAML frontmatter (first line must be ---, closed by ---)."
      continue
    fi
    name=$(fm_field "$f" name)
    desc=$(fm_field "$f" description)
    [ -z "$name" ] && fail "$f: frontmatter has no name."
    [ -z "$desc" ] && fail "$f: frontmatter has no description."
    tools=""
    if ! has_key "$f" tools; then
      fail "$f: frontmatter has no explicit tools field (inherited tool access is forbidden)."
    else
      tools=$(fm_tools "$f")
      [ -z "$tools" ] && fail "$f: tools field is empty."
      case "$tools" in *'*'*) fail "$f: wildcard tool grant is forbidden." ;; esac
    fi
    if [ -n "$name" ] && [ "$name" != "$base" ]; then
      fail "$f: name '$name' does not match filename '$base'."
    fi
    [ -n "$name" ] && printf '%s\t%s\n' "$name" "$f" >> "$NAMES_FILE"
    AGENT_NAMES="$AGENT_NAMES${name:-$base} "
    while IFS= read -r tool; do
      [ -z "$tool" ] && continue
      tb=${tool%%(*}
      for bad in $FORBIDDEN_FOR_ALL; do
        if [ "$tb" = "$bad" ]; then
          fail "$f: tool '$tool' is forbidden for every subagent (subagents never invoke other agents; PowerShell is denied for this project)."
        fi
      done
      case "$tool" in mcp__*) printf '%s\t%s\n' "${name:-$base}" "$tool" >> "$GRANTS_FILE" ;; esac
    done <<EOF
$tools
EOF
    case "$REVIEWERS" in
      *" ${name:-$base} "*)
        while IFS= read -r tool; do
          [ -z "$tool" ] && continue
          tb=${tool%%(*}
          for bad in $FORBIDDEN_FOR_REVIEWERS; do
            [ "$tb" = "$bad" ] && fail "$f: reviewer fence violated; reviewer-class agent has forbidden tool '$tool' (spec lines 296, 341)."
          done
          case "$tool" in
            mcp__github__get_*|mcp__github__list_*|mcp__github__search_*) ;;
            mcp__*) fail "$f: reviewer fence violated; MCP tool '$tool' is not a read-only GitHub tool (spec lines 296, 341, 396)." ;;
          esac
        done <<EOF
$tools
EOF
        ;;
    esac
  done
  dups=$(cut -f1 "$NAMES_FILE" | sort | uniq -d)
  for d in $dups; do
    fail "duplicate agent name '$d' in: $(awk -F'\t' -v n="$d" '$1==n{printf "%s ", $2}' "$NAMES_FILE")"
  done
  ok "scanned $count agent file(s) in .claude/agents"
else
  fail ".claude/agents directory is missing."
fi

# 2. Roster: ownership map in docs/agents.md
if [ -f docs/agents.md ]; then
  MAP_AGENTS=$(awk '
    /^## Ownership map/ { inmap = 1; next }
    inmap && /^### / { exit }
    inmap && /^\| `[a-z0-9-]+` \|/ { s = $0; sub(/^\| `/, "", s); sub(/`.*/, "", s); print s }' docs/agents.md | tr -d '\r' | sort -u)
  if [ -z "$MAP_AGENTS" ]; then
    fail "docs/agents.md: no agent rows found under '## Ownership map'."
  fi
  for a in $MAP_AGENTS; do
    [ -f ".claude/agents/$a.md" ] || fail "docs/agents.md ownership map lists '$a' but .claude/agents/$a.md does not exist."
  done
  for a in $AGENT_NAMES; do
    printf '%s\n' "$MAP_AGENTS" | grep -qx -- "$a" || fail "agent '$a' has no row in the docs/agents.md ownership map (orphan agent)."
  done
  [ -n "$MAP_AGENTS" ] && ok "ownership map and .claude/agents agree ($(printf '%s\n' "$MAP_AGENTS" | wc -l | tr -d ' ') agents)"
else
  fail "docs/agents.md is missing."
fi

# 3. Commands
if [ -d .claude/commands ]; then
  ccount=0
  CMD_NAMES=""
  for f in .claude/commands/*.md; do
    [ -e "$f" ] || continue
    ccount=$((ccount+1))
    CMD_NAMES="$CMD_NAMES$(basename "$f" .md | tr '[:upper:]' '[:lower:]')
"
    if ! frontmatter_closed "$f"; then fail "$f: missing or unclosed YAML frontmatter."; continue; fi
    [ -z "$(fm_field "$f" description)" ] && fail "$f: command frontmatter has no description."
    if ! has_key "$f" allowed-tools; then
      fail "$f: command has no explicit allowed-tools field."
    else
      while IFS= read -r tool; do
        [ -z "$tool" ] && continue
        case "$tool" in
          Write|Edit|MultiEdit|NotebookEdit|PowerShell|Write\(*|Edit\(*) fail "$f: command allowed-tools grants write tool '$tool'." ;;
          Bash) fail "$f: command allowed-tools grants unrestricted Bash; use exact Bash(...) entries." ;;
          Bash\(*\**) fail "$f: command allowed-tools entry '$tool' uses a wildcard; use exact commands." ;;
        esac
      done <<EOF
$(fm_list "$f" allowed-tools)
EOF
    fi
    body_agents=$(awk 'NR==1{next} /^---/{b=1; next} b' "$f" | grep -oE '`[a-z]+(-[a-z]+)*-(engineer|responder|reviewer|updater)`' | tr -d '`' | sort -u)
    if [ -z "$body_agents" ]; then
      fail "$f: command body names no responsible agent."
    fi
    for a in $body_agents; do
      [ -f ".claude/agents/$a.md" ] || fail "$f: names agent '$a' that does not exist in .claude/agents."
    done
  done
  cdups=$(printf '%s' "$CMD_NAMES" | sort | uniq -d)
  [ -n "$cdups" ] && fail "duplicate command names (case-insensitive): $cdups"
  ok "scanned $ccount command file(s) in .claude/commands"
fi

# 4. JSON syntax
JSON_OK=" "
for j in .claude/settings.json .mcp.json; do
  if [ ! -f "$j" ]; then fail "$j is missing."; continue; fi
  json_ok "$j"
  rc=$?
  if [ "$rc" -eq 0 ]; then ok "$j parses as JSON"; JSON_OK="$JSON_OK$j "
  elif [ "$rc" -eq 2 ]; then fail "$j: cannot validate JSON (install python 3 or jq)."
  else fail "$j: invalid JSON."; fi
done

# 5 and 6 need python for structured checks.
if [ -z "$PY" ]; then
  fail "python 3 is required for the MCP-grant, floor, and hook-matcher checks (fail closed)."
else
  case "$JSON_OK" in *" .mcp.json "*|*" .claude/settings.json "*)
  "$PY" - "$GRANTS_FILE" <<'PYEOF' 2>&1 | tr -d '\r' > "$TMPD/py.out"
import json, os, re, sys
grants_file = sys.argv[1]
out = []
def fail(m): out.append("FAIL\t" + m)
def warn(m): out.append("WARN\t" + m)
def ok(m): out.append("OK\t" + m)

# agent -> set(mcp tools)
agent_tools = {}
for line in open(grants_file, encoding="utf-8"):
    line = line.rstrip("\n")
    if "\t" in line:
        a, t = line.split("\t", 1)
        agent_tools.setdefault(a, set()).add(t)

# ---- 5. MCP
try:
    mcp = json.load(open(".mcp.json", encoding="utf-8"))
    servers = (mcp.get("mcpServers") or {})
except Exception:
    servers = None
if servers is not None:
    granted_servers = {t.split("__")[1] for ts in agent_tools.values() for t in ts if t.count("__") >= 2}
    for s in servers:
        if s in granted_servers:
            ok("MCP server %s is granted to at least one agent" % s)
        else:
            fail("orphan MCP server '%s' in .mcp.json is granted to no agent." % s)
    for a, ts in sorted(agent_tools.items()):
        for t in sorted(ts):
            sv = t.split("__")[1] if t.count("__") >= 2 else ""
            if sv not in servers:
                fail("agent %s tool '%s' names MCP server '%s' that is not in .mcp.json." % (a, t, sv))
    # pins (WARN): docker images need :tag or @sha256:, uvx packages need ==version or @version
    for s, cfg in servers.items():
        cmd = cfg.get("command", "")
        args = [str(x) for x in cfg.get("args", [])]
        if cmd == "docker":
            imgs = [x for x in args if "/" in x and not x.startswith("-") and not x.startswith("--")]
            for img in imgs:
                last = img.rsplit("/", 1)[-1]
                if "@sha256:" not in img and ":" not in last:
                    warn("MCP server '%s' image '%s' is unpinned (no tag or digest). Human action: pin a digest (docs/agents.md decision 6, .claude/mcp-trust.md)." % (s, img))
                elif "@sha256:" not in img:
                    warn("MCP server '%s' image '%s' is pinned by tag only; a digest is preferred." % (s, img))
        elif cmd in ("uvx", "npx", "pipx"):
            pk = [x for x in args if not x.startswith("-")]
            if pk and not re.search(r"(==|@)[0-9]", pk[0]):
                warn("MCP server '%s' package '%s' is unpinned (no ==version). Human action: pin it (docs/agents.md decision 6, .claude/mcp-trust.md)." % (s, pk[0]))

# docs/agents.md MCP grant table cross-check
try:
    doc = open("docs/agents.md", encoding="utf-8").read().replace("\r", "")
except Exception:
    doc = ""
sec = doc.split("## MCP tool grants", 1)
table = {}
if len(sec) == 2:
    body = sec[1].split("\n## ", 1)[0]
    for line in body.split("\n"):
        m = re.match(r"^\|\s*`([A-Za-z0-9_-]+)`\s*\|([^|]*)\|([^|]*)\|", line)
        if not m:
            continue
        server, agents_col, tools_col = m.group(1), m.group(2), m.group(3)
        agents = set(re.findall(r"[a-z]+(?:-[a-z]+)*-(?:engineer|responder|reviewer|updater)", agents_col))
        tools = set(re.findall(r"mcp__[A-Za-z0-9_-]+__[A-Za-z0-9_-]+", tools_col))
        table[server] = (agents, tools)
if not table:
    fail("docs/agents.md: 'MCP tool grants' table not found or empty.")
else:
    expected = {}
    for server, (agents, tools) in table.items():
        for a in agents:
            expected.setdefault(a, set()).update(tools)
    for a in sorted(set(expected) | set(agent_tools)):
        e = expected.get(a, set()); g = agent_tools.get(a, set())
        for t in sorted(g - e):
            fail("agent %s has MCP tool %s that the docs/agents.md MCP grant table does not grant." % (a, t))
        for t in sorted(e - g):
            fail("docs/agents.md grants %s to %s but the agent's tools field lacks it." % (t, a))
    if servers is not None:
        for s in servers:
            if s not in table:
                fail("MCP server '%s' has no row in the docs/agents.md MCP grant table." % s)
    ok("MCP grants match docs/agents.md for %d agent(s)" % len(set(expected) | set(agent_tools)))

# ---- 6. settings.json floor
try:
    st = json.load(open(".claude/settings.json", encoding="utf-8"))
except Exception:
    st = None
if st is not None:
    perms = st.get("permissions") or {}
    deny = set(perms.get("deny") or [])
    allow = perms.get("allow") or []
    required_deny = [
        "PowerShell",
        "Read(./.env)", "Read(./.env.*)", "Read(**/.env)", "Read(**/.env.*)", "Read(**/secrets/**)",
        "Read(**/*.pem)", "Read(**/*.key)", "Read(~/.ssh/**)", "Read(~/.aws/credentials)",
        "Read(**/*.tfstate)", "Read(**/*.tfstate.*)", "Read(**/id_rsa*)", "Read(**/id_ed25519*)",
        "Bash(terraform apply:*)", "Bash(terraform destroy:*)", "Bash(terraform * apply:*)", "Bash(terraform * destroy:*)",
        "Bash(tofu apply:*)", "Bash(tofu destroy:*)", "Bash(terragrunt apply:*)", "Bash(terragrunt destroy:*)",
        "Bash(git push --force:*)", "Bash(git push -f:*)", "Bash(git push --force-with-lease:*)",
        "Bash(git push * --force:*)", "Bash(git push * -f:*)", "Bash(git push * --force-with-lease:*)",
        "Bash(aws s3 rm:*)", "Bash(aws s3 rb:*)", "Bash(aws * delete-*)", "Bash(aws * terminate-*)",
        "Bash(aws * remove-*)", "Bash(aws * purge-*)", "Bash(aws secretsmanager get-secret-value:*)",
        "Bash(rm -rf /)", "Bash(rm -rf ~)", "Bash(rm --no-preserve-root:*)", "Bash(mkfs:*)",
        "Bash(xargs terraform:*)", "Bash(xargs git push:*)", "Bash(xargs aws:*)",
        # Human-only steps and pseudo-terminal wrappers (amendment A-2).
        "Bash(*deploy.sh apply*)", "Bash(*cleanup.sh apply*)", "Bash(*cleanup.sh empty-buckets*)",
        "Bash(script *)", "Bash(unbuffer *)", "Bash(expect *)", "Bash(winpty *)",
    ]
    missing = [r for r in required_deny if r not in deny]
    if missing:
        for r in missing:
            fail("settings.json permissions.deny is missing floor rule %s." % r)
    else:
        ok("settings.json keeps all %d floor deny rules" % len(required_deny))
    for r in allow:
        if "*" in r:
            fail("settings.json allow rule %s uses a wildcard; allow rules must be exact commands (review findings C1, C2, M6)." % r)
        tool = r.split("(", 1)[0]
        if tool in ("Write", "Edit", "MultiEdit", "NotebookEdit", "PowerShell") or r == "Bash":
            fail("settings.json allow rule %s pre-approves a write-capable tool." % r)
        if re.search(r"(git (add|commit|push|checkout|reset|stash|clean))|(terraform (apply|destroy))", r):
            fail("settings.json allow rule %s pre-approves a mutating command." % r)
    env = st.get("env") or {}
    if "SCHOLARCHAIN_FACTORY_SESSION" in env:
        fail("settings.json env sets SCHOLARCHAIN_FACTORY_SESSION; only the human may set it when launching a session.")
    hooks = st.get("hooks") or {}
    def cmds_for(event, tool=None):
        res = []
        for g in hooks.get(event) or []:
            m = g.get("matcher", "")
            if tool is not None:
                try:
                    hit = (m in ("", "*")) or re.fullmatch(m, tool) is not None
                except re.error:
                    hit = False
                if not hit:
                    continue
            for h in g.get("hooks") or []:
                res.append(h.get("command", ""))
        return res
    def hooks_for(event, tool=None):
        res = []
        for g in hooks.get(event) or []:
            m = g.get("matcher", "")
            if tool is not None:
                try:
                    hit = (m in ("", "*")) or re.fullmatch(m, tool) is not None
                except re.error:
                    hit = False
                if not hit:
                    continue
            res.extend(g.get("hooks") or [])
        return res
    # Wrapper forms (repair-04, NF7 and NF14). Every floor hook runs through
    # the CR-stripping wrapper; the tail decides the fail direction.
    TAIL_BLOCK = '[ "$rc" -eq 0 ] || exit 2' + "'"
    TAIL_FMT = 'exit 2' + "'"
    STOP_PASS = 'if [ "$rc" -eq 0 ] || [ "$rc" -eq 2 ]; then'
    def need(event, tool, script, kind):
        hs = [h for h in hooks_for(event, tool) if script in h.get("command", "")]
        label = "%s %s" % (event, tool or "(all)")
        if not hs:
            fail("settings.json: %s is not routed to %s (floor hook missing)." % (label, script))
            return
        for h in hs:
            c = h.get("command", "")
            if 'tr -d "\\r"' not in c or '[ -s "$t" ]' not in c:
                fail("settings.json: %s runs %s without the CR-stripping wrapper (tr -d \"\\r\" ... [ -s \"$t\" ])." % (label, script))
            if 'exit "$rc"' in c and kind != "stop":
                fail("settings.json: %s passes the exit code of %s through (exit \"$rc\"); a missing or crashing hook would not fail closed (NF14)." % (label, script))
            if kind == "guard":
                if not c.endswith(TAIL_BLOCK) or "timeout -k 2 20 bash" not in c:
                    fail("settings.json: %s must run %s as: ... timeout -k 2 20 bash \"$t\"; ... [ \"$rc\" -eq 0 ] || exit 2 (fail closed, killed before the hook timeout; NF7)." % (label, script))
                if int(h.get("timeout") or 0) < 30:
                    fail("settings.json: %s hook timeout must be at least 30 s so the 20 s wrapper kill fires first (NF7)." % label)
            elif kind == "block":
                if not c.endswith(TAIL_BLOCK):
                    fail("settings.json: %s must end with [ \"$rc\" -eq 0 ] || exit 2 (fail closed)." % label)
            elif kind == "fmt":
                if not c.endswith(TAIL_FMT) or '[ "$rc" -eq 0 ] && exit 0;' not in c:
                    fail("settings.json: %s must report a formatter that cannot run with exit 2 (NF14)." % label)
            elif kind == "stop":
                if STOP_PASS not in c or not c.endswith(TAIL_FMT) or "scholarchain-stop-wrapper-failures" not in c or '[ "$n" -gt 3 ]; then' not in c:
                    fail("settings.json: %s must refuse the stop when verify-tests-ran.sh cannot run (exit 2), pass only exit 0 and 2 through, and release after 3 wrapper failures (human item 4, NF14)." % label)
    for t in ("Bash", "PowerShell", "Read", "Grep", "Glob", "Edit", "Write", "MultiEdit", "NotebookEdit", "mcp__aws-api__call_aws"):
        need("PreToolUse", t, "guard-dangerous.sh", "guard")
    for t in ("Edit", "Write", "MultiEdit"):
        need("PostToolUse", t, "format-scala.sh", "fmt")
        need("PostToolUse", t, "validate-agent-files.sh", "block")
    need("Stop", None, "verify-tests-ran.sh", "stop")
    need("SubagentStop", None, "verify-tests-ran.sh", "stop")
    ok("settings.json hook routing checked")
print("\n".join(out))
PYEOF
  while IFS=$'\t' read -r kind msg; do
    case "$kind" in
      FAIL) fail "$msg" ;;
      WARN) warn "$msg" ;;
      OK) ok "$msg" ;;
      '') ;;
      *) fail "structured check output: $kind $msg" ;;
    esac
  done < "$TMPD/py.out"
  ;;
  esac
fi

# 7. Hooks referenced from settings.json exist, are executable, and are clean
# Only hook commands count as references (allow rules that name a script,
# such as bash -n on it, do not make it a hook).
hook_cmds=""
if [ -n "$PY" ]; then
  hook_cmds=$("$PY" -c '
import json
d = json.load(open(".claude/settings.json", encoding="utf-8"))
for groups in (d.get("hooks") or {}).values():
    for g in groups:
        for h in g.get("hooks", []):
            if h.get("command"):
                print(h["command"])
' 2>/dev/null | tr -d '\r')
elif [ "$HAVE_JQ" -eq 1 ]; then
  hook_cmds=$(jq -r '.hooks // {} | .[] | .[] | .hooks[]? | .command // empty' .claude/settings.json 2>/dev/null | tr -d '\r')
fi
refs=$(printf '%s\n' "$hook_cmds" | grep -o '\.claude/hooks/[A-Za-z0-9._-]*' | sort -u)
[ -z "$refs" ] && fail ".claude/settings.json references no hook scripts."
for r in $refs; do
  if [ ! -f "$r" ]; then fail "hook $r is referenced in settings.json but does not exist."
  elif [ ! -x "$r" ]; then fail "hook $r is not executable (chmod +x $r)."
  else ok "hook $r exists and is executable"; fi
done
for h in .claude/hooks/*; do
  [ -f "$h" ] || continue
  case " $TOOL_SCRIPTS " in
    *" $h "*) [ -x "$h" ] || fail "tool script $h is not executable." ;;
    *) printf '%s\n' "$refs" | grep -qx "$h" || fail "orphan hook $h exists but is not referenced in settings.json." ;;
  esac
  if has_cr "$h"; then
    fail "$h contains CR (\\r) bytes; hooks must use LF line endings (review finding M2)."
  fi
  case "$h" in
    *.sh) bash -n "$h" 2>"$TMPD/bashn" || fail "$h: bash -n failed: $(head -n 3 "$TMPD/bashn" | tr '\n' ' ')" ;;
  esac
  if command -v git >/dev/null 2>&1 && git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
    mode=$(git ls-files -s -- "$h" 2>/dev/null | awk '{print $1}')
    if [ -z "$mode" ]; then warn "$h is not in the git index yet; stage it with mode 100755 (git add --chmod=+x) when the human commits."
    elif [ "$mode" != "100755" ]; then warn "$h has git index mode $mode; expected 100755 (git update-index --chmod=+x $h)."; fi
  fi
done
for f in CLAUDE.md docs/agents.md .claude/settings.json .mcp.json .claude/mcp-trust.md .claude/agents/*.md .claude/commands/*.md; do
  [ -f "$f" ] || continue
  has_cr "$f" && warn "$f contains CR (\\r) bytes; LF is expected."
done
if [ -f .gitattributes ]; then
  grep -Eq '^\*\.sh[[:space:]].*eol=lf' .gitattributes || warn ".gitattributes has no '*.sh text eol=lf' rule; CRLF checkouts can break hooks (build-engineer owns .gitattributes)."
else
  warn ".gitattributes is missing; with core.autocrlf=true, hooks may be checked out with CRLF (owner: build-engineer, amendment A-1 ratified; review finding M2)."
fi

if [ "$FAILS" -gt 0 ]; then
  printf 'validate-agent-files: %d failure(s), %d warning(s). Fix the failures before reporting; factory-engineer owns these files.\n' "$FAILS" "$WARNS" >&2
  exit 2
fi
printf 'validate-agent-files: all checks passed (%d warning(s)).\n' "$WARNS"
exit 0
