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
# Decision, in order:
#   1. No build.sbt, or the marker is newer than every *.scala / *.sbt /
#      project/** file: allow.
#   2. The stopping agent cannot change files (its .claude/agents/<name>.md
#      tools field has none of Write, Edit, MultiEdit, NotebookEdit, Bash):
#      allow. Example: code-reviewer on a fresh clone with no marker.
#   3. The run's own transcript (agent_transcript_path for SubagentStop,
#      transcript_path for Stop) shows no possible source change: no
#      Write/Edit/MultiEdit/NotebookEdit of a Scala/sbt/project file, no Bash
#      command outside a read-only allow-list, and (main session) no Agent/Task
#      delegation: allow. If the transcript is missing or unreadable, the run
#      is treated as having changed sources (fail closed).
#   4. The final report's STATUS field is BLOCKED-ON or FAILED: allow. That is
#      the honest exit for an agent that cannot make sbt check pass; such a
#      report is never COMPLETE. The final report is the final assistant
#      message (last_assistant_message, else the last SubagentHandback
#      message, else the last assistant text in the transcript). Only its
#      FIRST line that starts with STATUS followed by a colon counts (markdown
#      bold, heading, list, and table markers allowed; quoted > lines and code
#      fences ignored). "BLOCKED-ON OWNER: none" or a STATUS quoted in prose
#      never counts (NF8, NF10).
#   5. Otherwise refuse (exit 2). Refusals are counted per session and agent.
#      After 3 consecutive refusals while stop_hook_active is true, the stop
#      is released with a systemMessage warning to the human, so a broken
#      environment cannot loop forever. The orchestrator must still check the
#      marker itself before accepting any COMPLETE report (CLAUDE.md,
#      Definition of done).
#
# Exit 0: allowed to stop. Exit 2: stop refused; stderr tells the agent why.
# The settings.json wrapper turns any other exit (missing file, crash) into
# a refusal with its own bounded release (see docs/agents.md, human item 4).
#
# Check mode (for the orchestrator's marker backstop, CLAUDE.md):
#   bash .claude/hooks/verify-tests-ran.sh --check
# reads no stdin, prints the stale sources (same set as the hook), and exits
# 0 when the marker is fresh or there is no build, 1 when it is stale or
# missing while sources exist.

set -u
shopt -s extglob

CHECK_MODE=0
[ "${1:-}" = "--check" ] && CHECK_MODE=1
INPUT=""
[ "$CHECK_MODE" -eq 1 ] || INPUT=$(cat)

ROOT=${CLAUDE_PROJECT_DIR:-$(pwd)}
if ! cd "$ROOT" 2>/dev/null; then
  [ "$CHECK_MODE" -eq 1 ] && { echo "verify-tests-ran: cannot cd to $ROOT"; exit 1; }
  exit 0
fi

# No sbt build yet: nothing to verify.
if [ ! -f build.sbt ]; then
  [ "$CHECK_MODE" -eq 1 ] && echo "verify-tests-ran: no build.sbt; nothing to verify."
  exit 0
fi

MARKER=.claude/.last-test-run
MAX_REFUSALS=3

# Relevant sources: *.scala and *.sbt anywhere outside build output, plus
# everything under project/ except project/target and project/project.
list_sources() {
  find . \
    \( -name .git -o -name target -o -name .bsp -o -name .metals -o -name .bloop \
       -o -name .idea -o -name node_modules -o -path ./project/project \) -prune \
    -o -type f \( -name '*.scala' -o -name '*.sbt' -o -path './project/*' \) "$@" -print 2>/dev/null
}

STALE=""
if [ ! -f "$MARKER" ]; then
  first=$(list_sources | head -n 1)
  [ -n "$first" ] && STALE="Test marker $MARKER is missing but Scala/sbt sources exist (e.g. $first)."
else
  newer=$(list_sources -newer "$MARKER" | head -n 10)
  [ -n "$newer" ] && STALE="These sources changed after the last sbt check ($MARKER):
$(printf '%s\n' "$newer" | sed 's/^/    /')"
fi

if [ "$CHECK_MODE" -eq 1 ]; then
  if [ -n "$STALE" ]; then printf 'STALE: %s\n' "$STALE"; exit 1; fi
  printf 'FRESH: %s is newer than every *.scala, *.sbt, and project/** source.\n' "$MARKER"
  exit 0
fi

# ---------------------------------------------------------------- payload
EV="" ACTIVE="false" AGENT="" TOUCHED="unknown" STATUS="none" SID="" AID=""
PY=""
for c in python3 python; do
  if command -v "$c" >/dev/null 2>&1 && "$c" -c 'import json' >/dev/null 2>&1; then PY=$c; break; fi
done

PY_SCAN='
import json, os, re, sys
try:
    d = json.loads(sys.stdin.buffer.read().decode("utf-8", "replace"))
    if not isinstance(d, dict):
        d = {}
except Exception:
    d = {}
ev = d.get("hook_event_name") or ""
active = "true" if d.get("stop_hook_active") is True else "false"
agent = d.get("agent_type") or d.get("subagent_type") or ""
sid = str(d.get("session_id") or "")
aid = str(d.get("agent_id") or "")
if ev == "SubagentStop":
    tp = d.get("agent_transcript_path") or ""
else:
    tp = d.get("transcript_path") or ""
last = d.get("last_assistant_message") or ""
if not isinstance(last, str):
    last = json.dumps(last)
touched = "unknown"
handback_last = ""
text_last = ""
RO = re.compile(r"^\s*(git\s+(status|diff|log|show|rev-parse|ls-files|blame|branch\s+--show-current)\b|ls\b|cat\b|head\b|tail\b|grep\b|rg\b|wc\b|stat\b|test\b|\[\s|bash\s+-n\b|pwd\b|echo\b|printf\b|jq\b|python3?\s+-m\s+json\.tool\b|cd\b|which\b|type\b|diff\b|sha256sum\b|find\b(?!.*\s-(delete|exec|execdir|ok|okdir|fprint\w*|fls)\b))")
SUBST = re.compile(r"\$\(|`|<\(|>\(")
def seg_ro(p):
    # NF9: mirror the read-only limits of the guard.
    p = p.strip()
    if not p:
        return True
    if not RO.match(p):
        return False
    if re.match(r"git\b", p) and re.search(r"\s(--output|--outp|-o\b|--ext-diff|-O|--op)", p):
        return False
    if re.match(r"python", p):
        pos = [a for a in p.split()[3:] if not a.startswith("-")]
        if len(pos) > 1:
            return False
    if re.match(r"rg\b", p) and "--pre" in p:
        return False
    return True
def report_status(text):
    # NF8/NF10: the FIRST "STATUS:" line of the final report, outside quotes
    # and code fences.
    fence = False
    for line in (text or "").splitlines():
        t = line.strip()
        if t.startswith("```"):
            fence = not fence
            continue
        if fence or t.startswith(">"):
            continue
        t = re.sub(r"^[#*_|\s-]+", "", t)
        m = re.match(r"STATUS[*_]*\s*:\s*[*_`]*\s*([A-Z][A-Z-]*)", t)
        if m:
            return m.group(1)
    return "none"
SRC = re.compile(r"(\.scala|\.sbt)$|(^|/)project/")
# repair-05 N6: every output-capable redirect operator (>, >>, >|, &>, &>>,
# <>, N>, N>&file, >&file) counts as a possible write unless its target is
# /dev/null or it duplicates or closes a file descriptor (2>&1, >&2, >&-).
REDIR_OP = re.compile(r"(&>>?|[0-9]*<>|[0-9]*>>?&?\|?)\s*")
REDIR_TGT = re.compile(r"[^\s;&|()<>]*")
def redir_write(cmd):
    for m in REDIR_OP.finditer(cmd):
        op = m.group(1)
        tgt = REDIR_TGT.match(cmd, m.end()).group(0)
        if op.endswith("&") and not op.startswith("&"):
            if re.fullmatch(r"[0-9]+-?|-", tgt):
                continue
            return True
        if tgt == "/dev/null" and "<>" not in op:
            continue
        return True
    return False
if tp and os.path.isfile(tp):
    touched = "no"
    try:
        with open(tp, encoding="utf-8", errors="replace") as fh:
            for line in fh:
                try:
                    e = json.loads(line)
                except Exception:
                    continue
                if not isinstance(e, dict) or e.get("type") != "assistant":
                    continue
                msg = e.get("message") or {}
                content = msg.get("content") if isinstance(msg, dict) else None
                if isinstance(content, str):
                    content = [{"type": "text", "text": content}]
                texts = []
                for c in content or []:
                    if not isinstance(c, dict):
                        continue
                    if c.get("type") == "text":
                        texts.append(c.get("text") or "")
                    elif c.get("type") == "tool_use":
                        name = c.get("name") or ""
                        inp = c.get("input") or {}
                        if name in ("Write", "Edit", "MultiEdit", "NotebookEdit"):
                            fp = str(inp.get("file_path") or inp.get("notebook_path") or "").replace("\\", "/")
                            if SRC.search(fp):
                                touched = "yes"
                        elif name in ("Bash", "PowerShell"):
                            cmd = str(inp.get("command") or "")
                            # N6: a single & (background), groups and
                            # subshells also separate commands.
                            parts = re.split(r"&&|\|\||;|\||&|\n|[(){}]", re.sub(r"[<>]&|&>", "  ", cmd))
                            if redir_write(cmd) or SUBST.search(cmd) or any(not seg_ro(p) for p in parts):
                                touched = "yes"
                        elif name in ("Task", "Agent"):
                            touched = "yes"
                        elif name == "SubagentHandback":
                            hb = inp.get("message") if isinstance(inp, dict) else None
                            if isinstance(hb, str) and hb:
                                handback_last = hb
                if texts:
                    text_last = "\n".join(texts)
    except Exception:
        touched = "unknown"
if not last:
    last = handback_last or text_last
v = report_status(last)
status = v if v in ("BLOCKED-ON", "FAILED") else "none"
out = [ev, active, agent, touched, status, sid, aid]
w = sys.stdout.buffer
for v in out:
    w.write(v.replace("\0", "").encode("utf-8", "replace") + b"\0")
w.write(b"OK\0")
'

if [ -n "$PY" ]; then
  f=()
  while IFS= read -r -d '' x; do f+=("$x"); done < <(printf '%s' "$INPUT" | "$PY" -c "$PY_SCAN" 2>/dev/null | tr -d '\r')
  if [ "${#f[@]}" -eq 8 ] && [ "${f[7]}" = "OK" ]; then
    EV=${f[0]} ACTIVE=${f[1]} AGENT=${f[2]} TOUCHED=${f[3]} STATUS=${f[4]} SID=${f[5]} AID=${f[6]}
  fi
elif command -v jq >/dev/null 2>&1; then
  jf() { printf '%s' "$INPUT" | jq -j "($1) // \"\" | tostring" 2>/dev/null | tr -d '\r\000'; }
  EV=$(jf '.hook_event_name'); AGENT=$(jf '.agent_type // .subagent_type')
  SID=$(jf '.session_id'); AID=$(jf '.agent_id')
  [ "$(jf '.stop_hook_active')" = "true" ] && ACTIVE=true
  # NF8: same rule as the python path -- first STATUS: line only.
  fence=0
  while IFS= read -r line; do
    t=${line##+([[:space:]])}
    case "$t" in '```'*) fence=$((1-fence)); continue ;; '>'*) continue ;; esac
    [ "$fence" -eq 1 ] && continue
    t=${t##+([#*_|[:space:]-])}
    case "$t" in STATUS*) ;; *) continue ;; esac
    t=${t#STATUS}; t=${t##+([*_])}; t=${t##+([[:space:]])}
    case "$t" in :*) ;; *) continue ;; esac
    t=${t#:}; t=${t##+([[:space:]*_\`])}
    case "$t" in
      BLOCKED-ON|BLOCKED-ON[!A-Za-z0-9-]*) STATUS=BLOCKED-ON ;;
      FAILED|FAILED[!A-Za-z0-9-]*) STATUS=FAILED ;;
    esac
    break
  done <<< "$(jf '.last_assistant_message' | tr -d '\r')"
fi

key=$(printf '%s-%s' "$SID" "$AID" | tr -c 'A-Za-z0-9_-' '_' | cut -c1-120)
COUNTER="${TMPDIR:-/tmp}/scholarchain-stop-${key:-nosession}"

if [ -z "$STALE" ]; then
  rm -f "$COUNTER" 2>/dev/null
  exit 0
fi

# 2. Agents that cannot change files.
case "$AGENT" in
  *[!A-Za-z0-9_-]*|'') ;;
  *)
    af=".claude/agents/$AGENT.md"
    if [ -f "$af" ]; then
      tools=$(awk 'NR==1{next} /^---/{exit} /^tools:/{sub(/^tools:[[:space:]]*/,""); print; exit}' "$af" | tr -d '\r')
      case ", $tools," in
        *", Write,"*|*", Edit,"*|*", MultiEdit,"*|*", NotebookEdit,"*|*", Bash,"*|*", Bash("*) ;;
        *) exit 0 ;;
      esac
    fi ;;
esac

# 3. This run changed nothing that could affect sources.
[ "$TOUCHED" = "no" ] && exit 0

# 4. Honest non-COMPLETE report.
case "$STATUS" in BLOCKED-ON|FAILED) exit 0 ;; esac

# 5. Refuse, with a bounded retry count.
count=0
[ -f "$COUNTER" ] && count=$(tr -cd '0-9' < "$COUNTER" 2>/dev/null)
count=${count:-0}
if [ "$ACTIVE" = "true" ]; then count=$((count+1)); else count=1; fi
if [ "$ACTIVE" = "true" ] && [ "$count" -gt "$MAX_REFUSALS" ]; then
  rm -f "$COUNTER" 2>/dev/null
  msg="verify-tests-ran: stop released after $MAX_REFUSALS refusals although sources are newer than $MARKER (or it is missing). This run must NOT be accepted as COMPLETE; the orchestrator re-checks the marker and routes the work as BLOCKED-ON."
  printf '{"systemMessage": "%s"}\n' "$msg"
  printf '%s\n' "$msg" >&2
  exit 0
fi
printf '%s\n' "$count" > "$COUNTER" 2>/dev/null

{
  printf 'STOP REFUSED by .claude/hooks/verify-tests-ran.sh (refusal %s of %s)\n' "$count" "$MAX_REFUSALS"
  printf '  %s\n' "$STALE"
  printf '  Action: run sbt check, fix any failures, then finish. Report the exact pass/fail output.\n'
  printf '  If you cannot make it pass (missing task, failing test owned by another agent, environment problem), end with a report whose STATUS line is "STATUS: BLOCKED-ON" (naming the owner and evidence) or "STATUS: FAILED". Such a report may stop; it is never COMPLETE (spec lines 299, 304).\n'
} >&2
exit 2
