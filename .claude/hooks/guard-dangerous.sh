#!/usr/bin/env bash
# guard-dangerous.sh -- ScholarChain PreToolUse guard (deterministic floor).
#
# Authority: docs/course-spec.md lines 292-305 (control rules 3, 4, 7, 8),
# 363 (artifact definition), 377-392 (required hook and permission behavior),
# 2713-2721 and 2739 (secret exposure, destructive agent commands, state
# compromise, human approval for destructive and high-cost actions).
#
# Contract:
#   stdin : Claude Code hook JSON (tool_name; tool_input.command |
#           tool_input.cli_command | tool_input.file_path |
#           tool_input.notebook_path | tool_input.path | tool_input.glob |
#           tool_input.pattern; cwd; optional agent_type).
#   exit 0: allowed.   exit 2: blocked; stderr names the rule, the safe
#           alternative, and the owning agent or human gate.
#   .claude/settings.json runs this file through a wrapper that strips CR
#   bytes first and turns every non-zero exit (crash, syntax error, missing
#   file) into exit 2, so the guard fails closed.
#
# This script ONLY inspects text and file names. It never executes, evals, or
# sources the command it inspects. Glob words are expanded with `compgen -G`
# (pathname expansion only; nothing is executed).
#
# Layers:
#   1. Whole-string lexical checks on a de-quoted copy: database drops,
#      Terraform apply/destroy text, secret-path tokens, and redirects into
#      protected files. These also see quoted and echoed text.
#   2. A quote-aware parse into segments and words. Command and process
#      substitutions, `sh -c` / `eval` / `env -S` strings, and quoted
#      multi-word arguments are analyzed recursively. Each segment's real
#      command head is found after wrappers (sudo, env, timeout, xargs, nohup,
#      wsl, ...) and per-command rules run (terraform, git, aws, rm, find, dd,
#      cp/mv, tar, touch, ...). A head that is a variable, substitution, or
#      glob is refused (it cannot be inspected).
#   3. Protected-path rule. If any word, option value (--output=, -out=, of=),
#      redirect target, brace or glob expansion, or cd / -C / -chdir relative
#      path resolves to a protected file, EVERY segment of the command must be
#      a known read-only command. Otherwise the command is a write:
#        - test marker .claude/.last-test-run, the Stop-hook counter files
#          scholarchain-stop-*, .git/config, .git/hooks/**,
#          .claude/settings.local.json: blocked for everyone;
#        - constitutional files (CLAUDE.md, docs/agents.md, .claude/**,
#          .mcp.json): allowed only for factory-engineer.
#   4. Fail closed on targets the guard cannot resolve (repair-04):
#        - an output redirect target (>, >>, >|, &>, <>, >&file) or input
#          redirect target (<) that contains an unquoted glob character, or a
#          variable / substitution the guard cannot resolve statically, is
#          refused for everyone;
#        - an argument that contains an unresolvable variable or substitution,
#          the xargs replace string, or {} is refused when its command is not
#          a known read-only command;
#        - xargs may only feed known read-only programs (cat, grep, wc, ...);
#        - find -exec/-execdir/-ok/-okdir with a program that is not known
#          read-only, and find -delete, are refused when a search root holds
#          protected files (the project, .claude, .git, or an ancestor);
#        - terraform / git / aws words up to the subcommand (all words for
#          git push and aws) must be literal.
#      Variables (repair-05, N2) resolve only when every assignment to the
#      name is a plain literal assignment (NAME=value, export NAME=value, for
#      NAME in words) that appears before the use, in the outer command
#      string, outside any ( ) or { } group, if/loop/case body, pipeline, or
#      background job, and started unconditionally (at the beginning or after
#      ; or a newline). NAME=value before a command, env NAME=value, and any
#      other assignment make the name unresolvable. $HOME, $PWD (known
#      directory only), $CLAUDE_PROJECT_DIR, and a short list of names from
#      the guard's own environment resolve to their values.
#      Working directory (repair-05, N1): only a plain cd keeps it known -- the
#      first command, no wrapper or prefix, one literal argument, no option,
#      no CDPATH, ended by ;, &&, or the end, not backgrounded -- to an
#      existing non-symlinked directory (or, for cd X && ..., to X for the
#      rest of that && chain). Any other cd, pushd, popd, eval, source, ., set
#      -o, or shopt makes it UNKNOWN. Then relative arguments of commands
#      that are not read-only, relative redirect targets, and bare secret
#      names (credentials, secrets) are refused; so are ~-, ~+, ~N, ~user.
#      find with no start path is rooted at the working directory (N3).
#      Long options are matched by every prefix (N4: --forc = --force), for
#      git, rm, aws, rg, sort, and the wrappers sudo, env, nice, ionice,
#      stdbuf, timeout, and wsl. git accepts only built-in subcommands (N5:
#      no aliases or git-<name> programs) and refuses built-ins that run a
#      given program (submodule foreach, bisect run, rebase --exec,
#      difftool, mergetool, --upload-pack / --receive-pack / --exec).
#      alias, enable, unalias, hash -p, and shopt expand_aliases / cdable_vars
#      / autocd are refused.
#   5. Windows aliasing: a path component containing ~<digit> that exists on
#      disk (a possible 8.3 short name such as CLAUDE~1 or MCP~1.JSO) is
#      refused for everyone. No subprocess or cygpath is used, so a real long
#      name containing ~1 is refused too (over-block). Trailing dots and
#      spaces and :stream suffixes of path components are stripped for
#      classification.
#   6. Cost bounds: commands over 8192 characters are refused; an internal
#      time budget refuses after 10 seconds; globstar is never enabled for
#      expansion (patterns with ** are matched lexically against protected
#      paths instead). The settings.json wrapper also kills the guard after
#      20 seconds and turns that into exit 2.
#
# Known limitations (documented; this hook is one layer, together with
# permissions.deny, human review, and ratification). They are also listed in
# docs/agents.md, section "Known limitations of the guard layer":
#   * Matching is lexical. Quoted text is inspected too, so a commit message
#     such as -m "block terraform apply" is refused, and so is
#     echo 'terraform destroy' (spec probe, line 970). Agents never commit; the
#     human commits each phase (spec line 775).
#   * Scripts invoked by path are not opened; their content is governed by the
#     infra-engineer authoring gate and human approval of approved scripts.
#   * Program text run by interpreters (python -c, node -e, perl -e, awk
#     programs that the read-only test rejects) is only inspected as text. A
#     program that builds a path or command at run time (concatenation,
#     decoding) is not detected.
#   * A READ-only command whose file argument is built at run time by a
#     substitution the guard cannot resolve (cat "$(printf '.%s' env)") is not
#     refused; the lexical secret-token scan and the substitution body are
#     still inspected. Writes with such arguments are refused.
#   * Recursive readers (grep -r over a directory) can read secret files that
#     are not named on the command line. permissions.deny Read rules are the
#     other layer.
#   * Links: a symlink or hard link to a protected file that already exists
#     under another name is not followed for Bash targets (creating one with
#     ln/cp -s/-l that names a protected path is refused).
#   * Timestamps: commands that preserve old modification times (mv, cp -p,
#     tar -x, rsync -t) can make a changed source look older than the test
#     marker. The Stop hook compares timestamps only; a content digest in the
#     marker (Phase 2 follow-up for build-engineer) closes this.
#   * Agent identity for constitutional-file writes comes from the hook
#     payload (agent_type / subagent_type / agent_name). When no identity is
#     present (main orchestrator session, or a Claude Code version that does
#     not send it), writes are allowed only if the Claude Code process was
#     started with SCHOLARCHAIN_FACTORY_SESSION=1 by the human. That variable
#     must never be set in .claude/settings.json "env".
#   * If neither jq nor python is available, or the payload cannot be parsed,
#     the guard fails closed for every inspected tool call.

set -u
shopt -s extglob 2>/dev/null || true
shopt -u globstar 2>/dev/null || true

INPUT=$(cat)
SUBJECT=""
GUARD_T0=$SECONDS
GUARD_BUDGET=10
MAX_CMD_CHARS=8192

# ---------------------------------------------------------------- helpers
if [ "${BASH_VERSINFO[0]:-3}" -ge 4 ]; then
  lc() { REPLY=${1,,}; }
else
  lc() { REPLY=$(printf '%s' "$1" | LC_ALL=C tr '[:upper:]' '[:lower:]'); }
fi

# ---------------------------------------------------------------- reporting
block() {
  # $1 rule  $2 why  $3 safe alternative  $4 owner / gate
  {
    printf 'BLOCKED by .claude/hooks/guard-dangerous.sh\n'
    printf '  Rule:             %s\n' "$1"
    printf '  Offending input:  %s\n' "$SUBJECT"
    printf '  Why:              %s\n' "$2"
    printf '  Safe alternative: %s\n' "$3"
    printf '  Owner / gate:     %s\n' "$4"
    printf '  The command was NOT executed. Do not retry a variant; return BLOCKED-ON with this message to the orchestrator if the work needs it.\n'
  } >&2
  exit 2
}

budget() {
  if [ $((SECONDS - GUARD_T0)) -ge "$GUARD_BUDGET" ]; then
    block "guard-time-budget" \
      "The guard needed more than ${GUARD_BUDGET}s to inspect this command (very long command, many words, or a costly glob). It fails closed rather than let the hook time out." \
      "Split the command, name files instead of broad globs, or write long content with the Write tool." "$SELF_OWNER"
  fi
}

HUMAN_GATE='Human architect approval (docs/course-spec.md lines 315-317, 2739).'
CLEANUP_ALT='Use the reviewed script scripts/cleanup.sh (authored by infra-engineer): deploy-engineer runs its read-only inventory, plan, and report steps; the human runs its apply and empty-buckets steps. For inspection use read-only describe/list/get calls.'
SELF_OWNER='factory-engineer maintains this hook; the human installs tools.'

# ---------------------------------------------------------------- JSON access
F_TOOL="" F_AGENT="" F_CMD="" F_CLI="" F_FILE="" F_PATH="" F_GLOB="" F_PATTERN="" F_CWD="" F_CR=""

PY_EXTRACT='
import json, sys
try:
    d = json.loads(sys.stdin.buffer.read().decode("utf-8", "surrogateescape"))
except Exception:
    sys.exit(3)
if not isinstance(d, dict):
    sys.exit(3)
def g(*paths):
    for p in paths:
        v = d
        for k in p.split("."):
            v = v.get(k) if isinstance(v, dict) else None
            if v is None:
                break
        if v is not None and v != "":
            return v if isinstance(v, str) else json.dumps(v)
    return ""
out = [g("tool_name"), g("agent_type", "subagent_type", "agent_name", "agent.name"),
       g("tool_input.command"), g("tool_input.cli_command"),
       g("tool_input.file_path", "tool_input.notebook_path"), g("tool_input.path"),
       g("tool_input.glob"), g("tool_input.pattern"), g("cwd")]
# CR flag, computed on the RAW values before any output normalization.
out.append("1" if ("\r" in out[2] or "\r" in out[3]) else "0")
w = sys.stdout.buffer
for v in out:
    w.write(v.replace("\0", "").encode("utf-8", "surrogateescape"))
    w.write(b"\0")
w.write(b"OK\0")
'

load_with_python() {
  local py=$1 x
  local -a f=()
  while IFS= read -r -d '' x; do f+=("$x"); done < <(printf '%s' "$INPUT" | "$py" -c "$PY_EXTRACT" 2>/dev/null | tr -d '\r')
  [ "${#f[@]}" -eq 11 ] && [ "${f[10]}" = "OK" ] || return 1
  F_TOOL=${f[0]} F_AGENT=${f[1]} F_CMD=${f[2]} F_CLI=${f[3]} F_FILE=${f[4]}
  F_PATH=${f[5]} F_GLOB=${f[6]} F_PATTERN=${f[7]} F_CWD=${f[8]} F_CR=${f[9]}
  return 0
}

jq_field() {
  printf '%s' "$INPUT" | jq -j "($1) | if . == null then \"\" elif type == \"string\" then . else tojson end" 2>/dev/null | tr -d '\r\000'
}

load_with_jq() {
  printf '%s' "$INPUT" | jq -e 'type == "object"' >/dev/null 2>&1 || return 1
  F_TOOL=$(jq_field '.tool_name')
  F_AGENT=$(jq_field '.agent_type // .subagent_type // .agent_name // (.agent | objects | .name)')
  F_CMD=$(jq_field '.tool_input.command')
  F_CLI=$(jq_field '.tool_input.cli_command')
  F_FILE=$(jq_field '.tool_input.file_path // .tool_input.notebook_path')
  F_PATH=$(jq_field '.tool_input.path')
  F_GLOB=$(jq_field '.tool_input.glob')
  F_PATTERN=$(jq_field '.tool_input.pattern')
  F_CWD=$(jq_field '.cwd')
  # CR flag, computed by jq on the RAW values before any normalization.
  F_CR=$(printf '%s' "$INPUT" | jq -j '[.tool_input.command, .tool_input.cli_command] | map(select(type == "string") | contains("\r")) | any | if . then "1" else "0" end' 2>/dev/null | tr -d '\r\n\000')
  [ "$F_CR" = "0" ] || F_CR=1
  return 0
}

load_payload() {
  if command -v jq >/dev/null 2>&1; then
    load_with_jq && return 0
    return 1
  fi
  local c
  for c in python3 python; do
    if command -v "$c" >/dev/null 2>&1 && "$c" -c 'import json' >/dev/null 2>&1; then
      load_with_python "$c" && return 0
      return 1
    fi
  done
  return 1
}

# ---------------------------------------------------------------- identity
AGENT=""
factory_ok() {
  if [ -n "$AGENT" ]; then
    [ "$AGENT" = "factory-engineer" ]
    return
  fi
  [ "${SCHOLARCHAIN_FACTORY_SESSION:-0}" = "1" ]
}

# ---------------------------------------------------------------- paths
# norm_segments PATH -> REPLY: backslashes to /, collapse // and ., resolve ..
# lexically. Case is preserved. Win32 aliasing (NF17): a :stream suffix
# (CLAUDE.md::$DATA) and trailing dots and spaces (CLAUDE.md.) are removed
# from each component, as Windows does when it opens the file. A leading
# drive component (c:) is kept.
norm_segments() {
  local p=${1//\\//} abs=0 seg j first=1 t
  case "$p" in /*) abs=1 ;; esac
  local -a parts=() out=()
  local IFS=/
  set -f
  parts=($p)
  set +f
  for seg in ${parts[@]+"${parts[@]}"}; do
    if [ -n "$seg" ] && [ "$seg" != "." ] && [ "$seg" != ".." ]; then
      if ! { [ "$first" -eq 1 ] && [ "$abs" -eq 0 ] && [[ $seg == [A-Za-z]: ]]; }; then
        t=${seg%%:*}
        [ -n "$t" ] && seg=$t
        t=${seg%%+([. ])}
        [ -n "$t" ] && [ "$t" != "." ] && seg=$t
      fi
      first=0
    fi
    case "$seg" in
      ''|.) ;;
      ..)
        if [ "${#out[@]}" -gt 0 ] && [ "${out[$((${#out[@]}-1))]}" != ".." ]; then
          unset "out[$((${#out[@]}-1))]"
        elif [ "$abs" -eq 0 ]; then
          out+=("..")
        fi ;;
      *) out+=("$seg") ;;
    esac
  done
  j="${out[*]+${out[*]}}"
  if [ "$abs" -eq 1 ]; then REPLY="/$j"; else REPLY=${j:-.}; fi
}

# to_abs_form PATH -> REPLY: Windows drive forms (C:\x, C:/x) become /c/x.
to_abs_form() {
  local t=${1//\\//} d
  case "$t" in
    [A-Za-z]:|[A-Za-z]:/*) lc "${t:0:1}"; d=$REPLY; t="/$d${t:2}" ;;
  esac
  REPLY=$t
}

init_paths() {
  local p
  to_abs_form "${HOME:-/}"; norm_segments "$REPLY"; HOME_O=$REPLY
  p=${CLAUDE_PROJECT_DIR:-}
  [ -z "$p" ] && p=$F_CWD
  [ -z "$p" ] && p=$PWD
  to_abs_form "$p"; norm_segments "$REPLY"; PROJ_O=$REPLY
  p=$F_CWD
  [ -z "$p" ] && p=$PROJ_O
  to_abs_form "$p"; norm_segments "$REPLY"; INIT_CWD_O=$REPLY
  lc "$HOME_O"; HOME_L=$REPLY
  lc "$PROJ_O"; PROJ_L=$REPLY
  lc "$INIT_CWD_O"; INIT_CWD_L=$REPLY
  VCWD_O=$INIT_CWD_O
  # Basenames of existing control files, used when a relative path cannot be
  # resolved (unknown cd target).
  CONST_BASENAMES=" claude.md claude.local.md .mcp.json agents.md settings.json mcp-trust.md .last-test-run settings.local.json "
  local f b
  for f in "$PROJ_O"/.claude/agents/* "$PROJ_O"/.claude/hooks/* "$PROJ_O"/.claude/commands/*; do
    [ -e "$f" ] || continue
    b=${f##*/}; lc "$b"
    CONST_BASENAMES="$CONST_BASENAMES$REPLY "
  done
  init_prot_list
}

# resolve_path WORD -> RPO (absolute, original case), RP (lowercase).
# Returns 1 (RPO/RP empty) when the word cannot be resolved: it still contains
# a variable or substitution, or it is relative and the cwd is unknown.
resolve_path() {
  local t=$1 l
  RPO="" RP=""
  lc "$t"; l=$REPLY
  case "$l" in
    '~'|'~/'*) t="$HOME_O${t:1}" ;;
    # repair-05 N1: ~- (OLDPWD), ~+ (PWD), ~N / ~+N / ~-N (directory stack)
    # and ~user are not modelled: unresolved.
    '~'*) return 1 ;;
    '$home'|'$home/'*) t="$HOME_O${t:5}" ;;
    '$claude_project_dir'|'$claude_project_dir/'*) t="$PROJ_O${t:19}" ;;
    '$pwd'|'$pwd/'*) [ -n "$VCWD_O" ] || return 1; t="$VCWD_O${t:4}" ;;
  esac
  case "$t" in *'$'*|*'`'*) return 1 ;; esac
  to_abs_form "$t"; t=$REPLY
  case "$t" in
    /*) ;;
    *) [ -n "$VCWD_O" ] || return 1; t="$VCWD_O/$t" ;;
  esac
  norm_segments "$t"; RPO=$REPLY
  lc "$RPO"; RP=$REPLY
  case "$RP" in *'~'[0-9]*) canon_short ;; esac
  return 0
}

# unres_word WORD: 0 when a literal word would name a path the guard cannot
# place (repair-05 N1): a tilde form other than ~ and ~/, or a relative path
# while the working directory is unknown. For --opt=value and opt=value the
# value is tested. Option words, numbers, and URLs are not paths.
unres_word() {
  local w=$1
  case "$w" in -*=*|[A-Za-z_]*=*) w=${w#*=} ;; -*|+*) return 1 ;; esac
  case "$w" in ''|*://*) return 1 ;; esac
  [[ $w =~ ^[0-9]+$ ]] && return 1
  case "$w" in '~'|'~/'*) return 1 ;; '~'*) return 0 ;; esac
  [ -n "$VCWD_O" ] && return 1
  case "$w" in /*|\\*|[A-Za-z]:*) return 1 ;; esac
  return 0
}

# canon_short: RPO contains a component with ~<digit>. On Windows an 8.3
# short name (CLAUDE~1 for .claude, MCP~1.JSO for .mcp.json, ENV~1 for .env)
# opens the long-named file, so lexical classification would miss it (NF17).
# No subprocess is spawned (NF7): if the path prefix up to such a component
# EXISTS on disk, the component names a real file or directory by an alias
# the guard cannot classify, and the path is refused for everyone. A
# component that does not exist (git revisions such as HEAD~1, new names) is
# harmless and passes.
canon_short() {
  local IFS=/ seg acc=""
  local -a parts=()
  set -f
  parts=($RPO)
  set +f
  for seg in ${parts[@]+"${parts[@]}"}; do
    [ -z "$seg" ] && continue
    acc="$acc/$seg"
    case "$seg" in
      *'~'[0-9]*)
        if [ -e "$acc" ]; then
          block "short-name-path" \
            "The path $RPO uses the component $seg, which exists on disk and is (or may be) a Windows 8.3 short-name alias. Short names can reach protected or secret files (CLAUDE~1 = .claude, MCP~1.JSO = .mcp.json) without matching their long names." \
            "Use the full long path." "$SELF_OWNER"
        fi ;;
    esac
  done
  return 0
}

# ---------------------------------------------------------------- classifiers
is_secret_path() {
  local p b
  lc "$1"; norm_segments "$REPLY"; p=$REPLY
  { [ -z "$p" ] || [ "$p" = "." ]; } && return 1
  b=${p##*/}
  case "$b" in
    .env*) return 0 ;;
    *.pem|*.key|*.p12|*.pfx|*.jks|*.keystore) return 0 ;;
    id_rsa*|id_dsa*|id_ecdsa*|id_ed25519*) return 0 ;;
    *.tfstate|*.tfstate.*) return 0 ;;
    credentials|credentials.json|*.credentials|*-credentials.json|*_credentials.json) return 0 ;;
    .git-credentials|.netrc|.pgpass|client_secret*.json|service-account*.json) return 0 ;;
    secrets) return 0 ;;
  esac
  case "/$p/" in
    */secrets/*|*/.ssh/*|*/.aws/credentials/*|*/.aws/sso/cache/*|*/.aws/cli/cache/*) return 0 ;;
  esac
  return 1
}

# Probe names for glob patterns: "secret:decoy". A glob component that
# matches the secret name but not its decoy is treated as targeting it.
SECRET_PROBES='.env:.zzzz .env.local:.zzzz.zzzzz .envrc:.zzzzz id_rsa:zzzzzz id_dsa:zzzzzz id_ecdsa:zzzzzzzz id_ed25519:zzzzzzzzzz credentials:zzzzzzzzzzz credentials.json:zzzzzzzzzzz.json x-credentials.json:x-zzzzzzzzzzz.json client_secret.json:zzzzzzzzzzzzz.json service-account.json:zzzzzzzzzzzzzzzzzzzz.json .netrc:.zzzzz .pgpass:.zzzzzz .git-credentials:.zzzzzzzzzzzzzzz secrets:zzzzzzz .ssh:.zzz .aws:.zzz k.pem:k.txt k.key:k.txt k.p12:k.txt k.pfx:k.txt k.jks:k.txt k.keystore:k.txt terraform.tfstate:terraform.zzzzzzz terraform.tfstate.backup:terraform.zzzzzzz.backup'

has_glob() { case "$1" in *[\*\?\[]*) return 0 ;; esac; return 1; }

glob_could_match_secret() {
  local pat comp probe dec
  lc "$1"; pat=${REPLY//\\//}
  local -a comps=()
  local IFS=/
  set -f
  comps=($pat)
  set +f
  IFS=' '
  for comp in ${comps[@]+"${comps[@]}"}; do
    has_glob "$comp" || continue
    for probe in $SECRET_PROBES; do
      dec=${probe#*:}; probe=${probe%%:*}
      if [ "${probe:0:1}" = "." ]; then
        case "$comp" in .*|\[*) ;; *) continue ;; esac
      fi
      # shellcheck disable=SC2053
      if [[ $probe == $comp ]] && ! [[ $dec == $comp ]]; then
        GLOB_PROBE=$probe
        return 0
      fi
    done
  done
  return 1
}

GLOB_MATCHES=()
GLOB_OVERFLOW=0
# glob_expand PATTERN: pathname expansion only (compgen -G, nothing runs).
# globstar stays OFF (NF7: a deep ** walk could exceed the hook timeout); a
# pattern containing ** is additionally matched lexically against protected
# paths by glob_could_match_protected, which covers a shell with globstar on.
glob_expand() {
  local m n=0 c w=0
  GLOB_MATCHES=(); GLOB_OVERFLOW=0
  budget
  # NF7: compgen cannot be interrupted, so a pattern with three or more
  # wildcard directory levels (/c/*/*/*) is treated as too broad to verify.
  local IFS=/
  set -f
  for c in $1; do has_glob "$c" && w=$((w+1)); done
  set +f
  IFS=$' \t\n'
  if [ "$w" -ge 3 ]; then GLOB_OVERFLOW=1; return 0; fi
  shopt -s nocaseglob dotglob 2>/dev/null
  shopt -u globstar 2>/dev/null
  while IFS= read -r m; do
    GLOB_MATCHES+=("$m"); n=$((n+1))
    if [ "$n" -ge 2000 ]; then GLOB_OVERFLOW=1; break; fi
  done < <(compgen -G "$1" 2>/dev/null)
  shopt -u nocaseglob dotglob 2>/dev/null
  budget
}

# glob_could_match_protected PATTERN: lexical match of a glob pattern against
# the known protected files. In [[ == ]] matching, * also matches /, so this
# is a superset of what the shell expands, with or without globstar.
PROT_LIST=()
init_prot_list() {
  local f
  PROT_LIST=("$PROJ_L/claude.md" "$PROJ_L/claude.local.md" "$PROJ_L/.mcp.json" "$PROJ_L/docs/agents.md"
    "$PROJ_L/.claude/.last-test-run" "$PROJ_L/.claude/settings.local.json" "$PROJ_L/.claude/settings.json"
    "$PROJ_L/.claude/mcp-trust.md" "$PROJ_L/.git/config" "$PROJ_L/.git/hooks/pre-commit")
  for f in "$PROJ_O"/.claude/agents/* "$PROJ_O"/.claude/hooks/* "$PROJ_O"/.claude/commands/* "$PROJ_O"/.git/hooks/*; do
    [ -e "$f" ] || continue
    lc "$f"; PROT_LIST+=("$REPLY")
  done
}
glob_could_match_protected() {
  local pat=$1 q
  GLOB_PROT=""
  # shellcheck disable=SC2053
  for q in "${PROT_LIST[@]}"; do
    if [[ $q == $pat ]]; then GLOB_PROT=$q; return 0; fi
  done
  return 1
}

# brace_expand WORD -> BRACES (comma alternatives only, at most 256 steps).
BRACES=()
brace_expand() {
  BRACES=()
  local -a work=("$1")
  local w pre body post part rest steps=0
  local re='^(.*)\{([^{}]*,[^{}]*)\}(.*)$'
  while [ "${#work[@]}" -gt 0 ] && [ "$steps" -lt 256 ]; do
    steps=$((steps+1))
    w=${work[$((${#work[@]}-1))]}
    unset "work[$((${#work[@]}-1))]"
    if [[ $w =~ $re ]]; then
      pre=${BASH_REMATCH[1]}; body=${BASH_REMATCH[2]}; post=${BASH_REMATCH[3]}
      rest=$body
      while :; do
        part=${rest%%,*}
        work+=("$pre$part$post")
        [ "$rest" = "$part" ] && break
        rest=${rest#*,}
      done
    else
      BRACES+=("$w")
    fi
  done
  [ "${#BRACES[@]}" -eq 0 ] && BRACES=("$1")
  return 0
}

TEST_MARKER_REL='.claude/.last-test-run'

# classify_protected PATH -> PKIND in {marker, gitint, humanlocal, const}.
classify_protected() {
  local p b
  PKIND=""
  lc "$1"; norm_segments "$REPLY"; p=$REPLY
  { [ -z "$p" ] || [ "$p" = "." ]; } && return 1
  case "/$p" in */.claude/.last-test-run) PKIND=marker; return 0 ;; esac
  # Stop-hook refusal counters (verify-tests-ran.sh and its settings wrapper):
  # pre-seeding one would release a refused stop early.
  case "${p##*/}" in scholarchain-stop-*) PKIND=marker; return 0 ;; esac
  case "/$p" in */.claude/settings.local.json) PKIND=humanlocal; return 0 ;; esac
  case "/$p/" in */.git/hooks/*|*/.git/config/|*/.git/info/attributes/) PKIND=gitint; return 0 ;; esac
  b=${p##*/}
  case "$b" in claude.md|claude.local.md|.mcp.json) PKIND=const; return 0 ;; esac
  case "/$p/" in */.claude/*) PKIND=const; return 0 ;; esac
  case "/$p" in */docs/agents.md) PKIND=const; return 0 ;; esac
  return 1
}

# is_const_ancestor ABS_LOWER: the project root, docs/, or any ancestor of the
# project root (a recursive delete or move there takes constitutional files).
is_const_ancestor() {
  local p=$1
  [ -z "$p" ] && return 1
  [ "$p" = "/" ] && return 0
  case "$p" in "$PROJ_L"|"$PROJ_L/docs") return 0 ;; esac
  [[ "$PROJ_L/" == "$p/"* ]] && return 0
  return 1
}

# dangerous_abs ABS_LOWER: root, a drive root, a top-level directory, home,
# the project root, the starting cwd, any ancestor of those, or .git.
dangerous_abs() {
  local p=$1 r
  [ -z "$p" ] && return 0
  [ "$p" = "/" ] && return 0
  [[ $p =~ ^/[^/]+$ ]] && return 0
  [[ $p =~ ^/[a-z]/[^/]+$ ]] && return 0
  for r in "$HOME_L" "$PROJ_L" "$INIT_CWD_L"; do
    [ -z "$r" ] && continue
    [ "$p" = "$r" ] && return 0
    [[ "$r/" == "$p/"* ]] && return 0
  done
  [ "$p" = "$PROJ_L/.git" ] && return 0
  return 1
}

# Literal fallback for words that cannot be resolved.
dangerous_literal() {
  local p
  lc "$1"; p=${REPLY//\\//}
  while [ "${p%/}" != "$p" ] && [ "$p" != "/" ]; do p=${p%/}; done
  case "$p" in
    ''|/|'*'|'/*'|.|..|'./*'|'../*'|'.*'|'~'|'~/*'|'$home'|'$home/*'|.git|./.git|'$pwd'|'$pwd/*'|'$claude_project_dir'|'$claude_project_dir/*'|'$oldpwd') return 0 ;;
  esac
  [[ $p =~ ^(\.\./)*\.\.(/\*)?$ ]] && return 0
  [[ $p =~ ^/[^/]+$ ]] && return 0
  [[ $p =~ ^[a-z]:$ ]] && return 0
  [[ $p =~ ^/[a-z]/[^/]+$ ]] && return 0
  [[ $p =~ ^(~|\$home)/[^/]+$ ]] && return 0
  return 1
}

# ---------------------------------------------------------------- protected-path bookkeeping
REF_CONST=0 REF_MARKER=0 REF_GITINT=0 REF_HUMANLOCAL=0 REF_WHAT=""
NONRO=0 NONRO_SEG=""
OPAQUE_LAX=0

note_protected() {  # $1 kind  $2 path text
  case "$1" in
    const) REF_CONST=1 ;;
    marker) REF_MARKER=1 ;;
    gitint) REF_GITINT=1 ;;
    humanlocal) REF_HUMANLOCAL=1 ;;
  esac
  [ -z "$REF_WHAT" ] && REF_WHAT=$2
  SEG_PROT=1
  SEG_PROT_KIND=$1
}

gate_const() {
  factory_ok && return 0
  local who=${AGENT:-"unidentified session (no agent_type in hook payload, SCHOLARCHAIN_FACTORY_SESSION not 1)"}
  block "constitutional-file-write" \
    "$1 targets a constitutional file (CLAUDE.md, docs/agents.md, .claude/**, .mcp.json). Caller: $who. Only factory-engineer may author these. Changes have authority only after human ratification and a fresh session, although hook and settings changes are mechanically live as soon as they are written (spec lines 301, 330, 387)." \
    "Describe the needed change in your report; the orchestrator routes it to factory-engineer. If you only need to read the file, use the Read tool or a read-only command on its own (cat, grep, git diff) without writers in the same command." \
    "factory-engineer authors; human architect ratifies (spec lines 314, 330)."
}

block_marker() {
  block "test-marker-forgery" \
    "$1 would create, touch, or alter the repository test marker $TEST_MARKER_REL. Only a passing sbt check (markTestRun) may write it; forging it defeats the Stop hook (spec lines 365, 389, 1021)." \
    "Run sbt check; the task writes the marker only after tests pass. Read-only checks such as find . -newer $TEST_MARKER_REL are allowed on their own." \
    "build-engineer owns the markTestRun task; no agent writes the marker by hand."
}

block_gitint() {
  block "git-internals-write" \
    "$1 would write .git/config, .git/hooks/**, or .git/info/attributes. Those run code or change behavior for the human's own git commands." \
    "Report the need; the human changes local git configuration." \
    "$HUMAN_GATE"
}

block_humanlocal() {
  block "human-local-file" \
    "$1 touches .claude/settings.local.json, which is human-local and untracked. Agents never read or write it (docs/agents.md, human-owned paths)." \
    "Ask the human." \
    "Human architect."
}

block_secret() {
  block "secret-read" \
    "The command references a secret path ($1): .env files, secret directories, private keys, AWS credential files, generated credential files, or Terraform state, including through a glob or brace pattern that can expand to one (spec lines 383, 2714, 2721)." \
    "Reference secrets by name only; runtime code reads them from Secrets Manager or role-based injection (spec line 2733). If the path is only in a commit message: agents do not commit; the human commits each phase (spec line 775)." \
    "Human architect; secrets are never read by agents."
}

# ---------------------------------------------------------------- layer 1: whole-string checks
check_db() {
  local s=$1
  local re1='(^|[^a-z0-9_])(drop|truncate)[[:space:]]+(table|database|schema|keyspace|collection|graph|all|default|named|index|materialized)([^a-z0-9_]|$)'
  local re2='\.drop[[:space:]]*\('
  local re3='(^|[^a-z0-9_])clear[[:space:]]+(all|default|named|graph|silent)([^a-z0-9_]|$)'
  local re4='(^|[^a-z0-9_])(flushall|flushdb|dropdatabase)([^a-z0-9_]|$)'
  if [[ $s =~ $re1 ]] || [[ $s =~ $re2 ]] || [[ $s =~ $re3 ]] || [[ $s =~ $re4 ]]; then
    block "database-drop" \
      "Drops or truncates a table, database, graph, or index (SQL DROP/TRUNCATE, Gremlin .drop(), SPARQL DROP/CLEAR). Destructive data repair needs human escalation (spec lines 346, 2739)." \
      "Use a reviewed, versioned migration or loader change by storage-engineer; for incidents, incident-responder escalates to the human. If this text is only a commit message: agents do not commit; the human commits each phase (spec line 775)." \
      "storage-engineer (schema/loaders) or incident-responder, with human approval."
  fi
}

# Lexical Terraform apply/destroy check over the whole (de-quoted) command.
# Catches text that is later handed to a shell, for example
#   echo 'terraform destroy' | bash      (spec probe, line 970)
#   $(command -v terraform) apply
#   /usr/bin/terraform.exe apply
# Fail-safe: prose such as a commit message mentioning the phrase is also
# refused. Agents do not commit; the human commits (see Known limitations).
check_tf_lexical() {
  local s=$1
  local re='(^|[^a-z0-9_.-])(terraform|tofu|terragrunt)(\.exe)?([^a-z0-9_.-][^;&|]*)?[[:space:]](apply|destroy|apply-all|destroy-all)([^a-z0-9_.-]|$)'
  if [[ $s =~ $re ]]; then
    block "terraform-apply-destroy" \
      "The command text contains a Terraform ${BASH_REMATCH[5]} invocation (${BASH_REMATCH[2]} ... ${BASH_REMATCH[5]}), even if quoted, echoed, substituted, or piped to a shell. Apply and destroy are never run from agent tool calls (spec lines 297, 381, 970)." \
      "terraform -chdir=infra/terraform plan -out=tfplan, then report the plan and cost estimate for human review. If this text is only a commit message: agents do not commit; the human commits each phase (spec line 775)." \
      "infra-engineer may run fmt, validate, and plan only; apply and destroy are run by the human after reviewing the plan and cost (spec lines 297, 315, 342, 381)."
  fi
}

check_redirects_lexical() {
  local rest=$1 tgt
  local re='>+[[:space:]]*([^[:space:];&|<>()]+)'
  while [[ $rest =~ $re ]]; do
    tgt=${BASH_REMATCH[1]}
    if classify_protected "$tgt"; then
      case "$PKIND" in
        marker) block_marker "Shell redirection into $tgt" ;;
        gitint) block_gitint "Shell redirection into $tgt" ;;
        humanlocal) block_humanlocal "Shell redirection into $tgt" ;;
        const) gate_const "Shell redirection into $tgt" ;;
      esac
    fi
    if [[ $tgt == /dev/sd* || $tgt == /dev/nvme* || $tgt == /dev/hd* || $tgt == /dev/disk* ]]; then
      block "disk-overwrite" "Redirects output onto a raw disk device." "None; this is never an agent action." "$HUMAN_GATE"
    fi
    rest=${rest#*"${BASH_REMATCH[0]}"}
  done
}

# Replace quoted grep/rg pattern arguments with a placeholder so a regex such
# as '\.env|matcher' is not mistaken for a secret path. Only the pattern
# argument is blanked (first quoted word after option clusters that take no
# file argument, or the value of -e); file arguments stay inspected.
blank_grep_patterns() {
  local s=$1 k=0 m rep
  local re="(^|[;&|(\`[:space:]])(grep|egrep|fgrep|zgrep|rg)((([[:space:]]+-[a-eg-z]+)|([[:space:]]+--[a-eg-z][a-z-]*))*)[[:space:]]+(-e[[:space:]]+)?('[^']*'|\"[^\"\$\`]*\")"
  while [ "$k" -lt 20 ] && [[ $s =~ $re ]]; do
    m=${BASH_REMATCH[0]}
    rep="${BASH_REMATCH[1]}${BASH_REMATCH[2]}${BASH_REMATCH[3]} ${BASH_REMATCH[7]}__pattern__"
    s=${s/"$m"/"$rep"}
    k=$((k+1))
  done
  REPLY=$s
}

check_secret_tokens_lexical() {
  local s=$1 tok
  s=${s//fileb:\/\// }
  s=${s//file:\/\// }
  local ch
  for ch in '=' '<' '>' ':' ',' '(' ')' ';' '&' '|' '`' '{' '}' '@'; do
    s=${s//"$ch"/ }
  done
  local -a toks=()
  read -r -a toks <<< "$s"
  for tok in ${toks[@]+"${toks[@]}"}; do
    # Bare English words in prose (commit messages, echo) are not paths.
    case "$tok" in secrets|credentials) continue ;; esac
    if is_secret_path "$tok"; then block_secret "$tok"; fi
  done
}

# ---------------------------------------------------------------- layer 2: tokenizer
# Fills (dynamic scope, declared by analyze_cmdstr):
#   T_TXT  word text, quotes removed, original case
#   T_SEG  segment number within this command string
#   T_GLOB 1 if the word has an unquoted glob character
#   T_RED  0 word, 1 output redirect target, 2 input redirect target,
#          3 heredoc delimiter or here-string, 4 fd-or-file after >& / <&
#   T_WS   1 if the word contains quoted whitespace
#   T_EXP  1 if the word contains a live expansion ($name, ${...}, $(...),
#          backticks, <(...)) -- not a literal $ inside single quotes
tk_emit() {
  if [ "$tk_have" -eq 1 ]; then
    local r=$tk_pred
    if [ "$r" -eq 6 ]; then
      # heredoc delimiter: queue it; the body is read at the next newline
      HD_DELIM+=("$tk_cur"); HD_Q+=("$tk_quoted"); HD_DASH+=("$tk_hddash")
      r=3
    fi
    T_TXT+=("$tk_cur"); T_SEG+=("$tk_seg"); T_GLOB+=("$tk_glob"); T_RED+=("$r"); T_WS+=("$tk_ws"); T_EXP+=("$tk_exp")
    tk_pred=0
  fi
  tk_cur=""; tk_have=0; tk_glob=0; tk_ws=0; tk_quoted=0; tk_exp=0
}
# tk_break SEP: end the segment. SG_END[seg] records the separator that ended
# it (; && || | & ( ) { }); SG_LVL[seg] is the ( / { nesting level of the
# segment (repair-05: cd and assignment scoping). An unmatched ) or } sets
# LVL_BROKEN, which makes every later cd and assignment untrusted.
tk_break() {
  tk_emit; SG_END[$tk_seg]=${1:-;}; tk_seg=$((tk_seg+1)); tk_pred=0
  case "${1:-;}" in
    '('|'{') tk_lvl=$((tk_lvl+1)) ;;
    ')'|'}') tk_lvl=$((tk_lvl-1)); if [ "$tk_lvl" -lt 0 ]; then tk_lvl=0; LVL_BROKEN=1; fi ;;
  esac
  SG_LVL[$tk_seg]=$tk_lvl
}

# Substitutions inside an unquoted heredoc body still run: analyze them.
# Arithmetic expansion $(( expr )) (repair-05 follow-up): the body is an
# expression, not a command. Command substitutions inside it are analyzed;
# the body is recorded in ARITH_BODIES for arith_check (variables that
# arithmetic evaluates recursively). The word gets the placeholder
# $__arith__, which resolves like an unresolvable variable.
ARITH_BODIES=()
# tk_is_arith STRING INDEX_OF_$ (final-review B1): 0 only when bash would
# parse "$((" as arithmetic: after "$((", the text (quoted parts ignored)
# keeps its parenthesis count >= 0 and the construct is closed by two
# ADJACENT ")" characters at count 0. Otherwise (") )", unbalanced text)
# bash falls back to a command substitution, and so does the guard.
# Sets TKA_BODY (the expression) and TKA_END (index after "))").
tk_is_arith() {
  local s=$1 j=$(($2+3)) n=${#1} d=0 c q
  while [ "$j" -lt "$n" ]; do
    c=${s:j:1}
    case "$c" in
      \\) j=$((j+2)); continue ;;
      \')
        q=$((j+1))
        while [ "$q" -lt "$n" ] && [ "${s:q:1}" != "'" ]; do q=$((q+1)); done
        j=$((q+1)); continue ;;
      \")
        q=$((j+1))
        while [ "$q" -lt "$n" ]; do
          case "${s:q:1}" in \\) q=$((q+2)); continue ;; \") break ;; esac
          q=$((q+1))
        done
        # re-review #1: expansions inside quotes are matched-pair units in
        # bash; not modelled here, so fail closed.
        case "${s:j:q-j}" in *'$('*|*'${'*|*'`'*) return 1 ;; esac
        j=$((q+1)); continue ;;
      \`) return 1 ;;
      \$)
        case "${s:j+1:1}" in
          '{'|"'") return 1 ;;
          '(')
            # A nested $( ... ) is one unit. Skip it with tk_balanced only
            # when its body cannot hide a ) that bash would not count.
            tk_balanced "$s" $((j+2))
            [ "$TKB_BAIL" -eq 1 ] && return 1
            case "$TKB_BODY" in *'$('*|*'${'*|*'`'*|*case*|*"\$'"*) return 1 ;; esac
            [ "$TKB_END" -le "$n" ] && [ "${s:TKB_END-1:1}" = ")" ] || return 1
            j=$TKB_END; continue ;;
        esac ;;
      \() d=$((d+1)) ;;
      \))
        if [ "$d" -eq 0 ]; then
          [ "${s:j+1:1}" = ")" ] || return 1
          TKA_BODY=${s:$2+3:j-$2-3}; TKA_END=$((j+2)); return 0
        fi
        d=$((d-1)) ;;
    esac
    j=$((j+1))
  done
  return 1
}
tk_arith() {  # $1 body without the outer parentheses
  ARITH_BODIES+=("$1")
  tk_hd_subst "$1"
}
tk_hd_subst() {
  local L=$1 p=0 m=${#1} ch b e
  while [ "$p" -lt "$m" ]; do
    ch=${L:p:1}
    if [ "$ch" = '\' ]; then p=$((p+2)); continue; fi
    if [ "$ch" = '$' ] && [ "${L:p+1:1}" = "(" ] && [ "${L:p+2:1}" = "(" ] && tk_is_arith "$L" "$p"; then
      tk_arith "$TKA_BODY"; p=$TKA_END; continue
    fi
    if [ "$ch" = '$' ] && [ "${L:p+1:1}" = "(" ]; then
      tk_balanced "$L" $((p+2)); b=$TKB_BODY; e=$TKB_END
      analyze_cmdstr "$b" $((depth+1)); p=$e; continue
    fi
    if [ "$ch" = '`' ]; then
      tk_backtick_end "$L" $((p+1)); e=$TKB_END
      analyze_cmdstr "${L:p+1:e-p-1}" $((depth+1)); p=$((e+1)); continue
    fi
    p=$((p+1))
  done
}

# Read queued heredoc bodies that start after the newline at index i.
# Body lines are data (stdin of the command), not commands: their words are
# recorded with T_RED=5 for the literal secret and protected-path checks.
tk_heredocs() {
  local k=0 d line start cmp rest ww hbody
  local -a words=()
  while [ "$k" -lt "${#HD_DELIM[@]}" ]; do
    d=${HD_DELIM[$k]}
    hbody=""
    while :; do
      start=$((i+1))
      if [ "$start" -ge "$n" ]; then i=$n; break; fi
      rest=${s:start}
      line=${rest%%$'\n'*}
      i=$((start+${#line}))
      cmp=$line   # no CR stripping: commands containing CR are refused
      if [ "${HD_DASH[$k]}" = "1" ]; then
        while [ "${cmp:0:1}" = $'\t' ]; do cmp=${cmp:1}; done
      fi
      [ "$cmp" = "$d" ] && break
      hbody+="$line"$'\n'
      set -f
      words=($line)
      set +f
      for ww in ${words[@]+"${words[@]}"}; do
        T_TXT+=("$ww"); T_SEG+=("$tk_seg"); T_GLOB+=(0); T_RED+=(5); T_WS+=(0); T_EXP+=(0)
      done
    done
    # Structural rule (last hunk check b): an unquoted body is scanned for
    # substitutions ONCE as a whole (a $( may span lines), and after its
    # first $( or backquote the rest of the body is also analyzed as
    # command text. Quoted delimiters (<<'E', <<"E") keep the body data.
    if [ "${HD_Q[$k]}" = "0" ] && [ -n "$hbody" ]; then
      tk_hd_subst "$hbody"
      local hp=0 hm=${#hbody} hc
      while [ "$hp" -lt "$hm" ]; do
        hc=${hbody:hp:1}
        if [ "$hc" = '\' ]; then hp=$((hp+2)); continue; fi
        if [ "$hc" = '$' ] && [ "${hbody:hp+1:1}" = "(" ]; then analyze_cmdstr "${hbody:hp+2}" $((depth+1)); break; fi
        if [ "$hc" = '`' ]; then analyze_cmdstr "${hbody:hp+1}" $((depth+1)); break; fi
        hp=$((hp+1))
      done
    fi
    k=$((k+1))
  done
  HD_DELIM=(); HD_Q=(); HD_DASH=()
}

# tk_balanced STRING START: START is the index just after an opening '('.
# Sets TKB_BODY and TKB_END (index after the matching ')').
# Fail closed (hunk re-review): when the scan meets a construct it does not
# fully model -- $'...', a double-quoted part holding $( ${ or a backquote,
# a ${...} holding a quote, backquote, or $(, a case word, or a heredoc << --
# it stops matching and returns EVERYTHING to the end of the string as the
# body (TKB_END = end, TKB_BAIL=1). Over-including text as command text is
# safe; under-including would hide commands as data.
tk_balanced() {
  local s=$1 i=$2 n=${#1} depth=1 c q seg
  TKB_BAIL=0
  while [ "$i" -lt "$n" ]; do
    c=${s:i:1}
    case "$c" in
      \\) i=$((i+2)); continue ;;
      \')
        q=$((i+1))
        while [ "$q" -lt "$n" ] && [ "${s:q:1}" != "'" ]; do q=$((q+1)); done
        i=$((q+1)); continue ;;
      \")
        q=$((i+1))
        while [ "$q" -lt "$n" ]; do
          case "${s:q:1}" in \\) q=$((q+2)); continue ;; \") break ;; esac
          q=$((q+1))
        done
        seg=${s:i:q-i}
        case "$seg" in *'$('*|*'${'*|*'`'*) tk_bal_bail "$s" "$2"; return 0 ;; esac
        i=$((q+1)); continue ;;
      \`)
        tk_backtick_end "$s" $((i+1)); i=$((TKB_END+1)); continue ;;
      \$)
        case "${s:i+1:1}" in
          "'") tk_bal_bail "$s" "$2"; return 0 ;;
          '{')
            # ${ ... } is one unit, brace-counted, only when it holds no
            # quote, backquote, or $( (otherwise: bail).
            local bd=1 q2=$((i+2)) c2
            while [ "$q2" -lt "$n" ] && [ "$bd" -gt 0 ]; do
              c2=${s:q2:1}
              case "$c2" in
                \"|\'|\`) tk_bal_bail "$s" "$2"; return 0 ;;
                \\) q2=$((q2+1)) ;;
                \$) [ "${s:q2+1:1}" = "(" ] && { tk_bal_bail "$s" "$2"; return 0; } ;;
                \{) bd=$((bd+1)) ;;
                \}) bd=$((bd-1)) ;;
              esac
              q2=$((q2+1))
            done
            i=$q2; continue ;;
        esac ;;
      '<')
        [ "${s:i+1:1}" = "<" ] && { tk_bal_bail "$s" "$2"; return 0; } ;;
      # Last hunk check (c): a comment (# at the start of a word) or a line
      # break inside the substitution is not modelled: bail.
      '#')
        if [ "$i" -eq "$2" ] || [[ ${s:i-1:1} == [[:space:]\;\&\|\(\)] ]]; then tk_bal_bail "$s" "$2"; return 0; fi ;;
      $'\n') tk_bal_bail "$s" "$2"; return 0 ;;
      c)
        if [ "${s:i:4}" = "case" ] && [[ ${s:i-1:1} != [A-Za-z0-9_] ]] && [[ ${s:i+4:1} != [A-Za-z0-9_] ]]; then
          tk_bal_bail "$s" "$2"; return 0
        fi ;;
      \() depth=$((depth+1)) ;;
      \))
        depth=$((depth-1))
        if [ "$depth" -eq 0 ]; then
          TKB_BODY=${s:$2:$((i-$2))}; TKB_END=$((i+1)); return 0
        fi ;;
    esac
    i=$((i+1))
  done
  # No closing ) before the end of the string: uncertain, bail.
  tk_bal_bail "$s" "$2"
}
tk_bal_bail() { TKB_BODY=${1:$2}; TKB_END=${#1}; TKB_BAIL=1; }

tk_backtick_end() {  # $1 string $2 index after opening backtick -> TKB_END index of closing
  local s=$1 q=$2 n=${#1}
  while [ "$q" -lt "$n" ]; do
    case "${s:q:1}" in \\) q=$((q+2)); continue ;; \`) break ;; esac
    q=$((q+1))
  done
  TKB_END=$q
}

tk_dquote() {  # $1 string $2 index after opening quote $3 depth -> TKQ_END
  local s=$1 i=$2 n=${#1} c nx
  tk_have=1; tk_quoted=1
  while [ "$i" -lt "$n" ]; do
    c=${s:i:1}; nx=${s:i+1:1}
    case "$c" in
      \") TKQ_END=$((i+1)); return 0 ;;
      \\)
        case "$nx" in
          '"'|'\'|'$'|'`') tk_cur+=$nx; i=$((i+2)); continue ;;
          $'\n') i=$((i+2)); continue ;;
          *) tk_cur+=$c; i=$((i+1)); continue ;;
        esac ;;
      \$)
        if [ "$nx" = "(" ] && [ "${s:i+2:1}" = "(" ] && tk_is_arith "$s" "$i"; then
          tk_arith "$TKA_BODY"
          tk_cur+='$__arith__'; tk_exp=1; i=$TKA_END; continue
        fi
        if [ "$nx" = "(" ]; then
          tk_balanced "$s" $((i+2))
          local body=$TKB_BODY end=$TKB_END bail=$TKB_BAIL
          analyze_cmdstr "$body" $(($3+1))
          # Structural rule (last hunk check a): a substitution opener in
          # double quotes makes the ENTIRE remainder command text as well,
          # so an early end of the balanced body cannot turn a command into
          # quoted data.
          [ "$bail" -eq 1 ] || analyze_cmdstr "${s:i+2}" $(($3+1))
          tk_cur+='$__subst__'; tk_exp=1; i=$end; continue
        fi
        if [ "$nx" = "{" ]; then
          # Fail closed (hunk re-review): a quote, backquote, or $( inside
          # ${...} within double quotes makes the end uncertain; the
          # remainder of the string is analyzed as command text.
          local q3=$((i+2))
          while [ "$q3" -lt "$n" ] && [ "${s:q3:1}" != "}" ]; do q3=$((q3+1)); done
          case "${s:i:q3-i}" in
            *\"*|*\'*|*\`*|*'$('*)
              analyze_cmdstr "${s:i+2}" $(($3+1))
              tk_cur+='$__subst__'; tk_exp=1; TKQ_END=$n; return 0 ;;
          esac
          tk_cur+=${s:i:q3-i+1}; tk_exp=1; i=$((q3+1)); continue
        fi
        case "$nx" in [A-Za-z0-9_{@*#?\$!-]) tk_exp=1 ;; esac
        tk_cur+=$c ;;
      \`)
        tk_backtick_end "$s" $((i+1))
        local end=$TKB_END
        analyze_cmdstr "${s:i+1:end-i-1}" $(($3+1))
        # Structural rule (a): the remainder is command text too.
        analyze_cmdstr "${s:i+1}" $(($3+1))
        tk_cur+='$__subst__'; tk_exp=1; i=$((end+1)); continue ;;
      *)
        tk_cur+=$c
        case "$c" in [[:space:]]) tk_ws=1 ;; esac ;;
    esac
    i=$((i+1))
  done
  TKQ_END=$n
}

tokenize() {
  local s=$1 depth=$2 n=${#1} i=0 c nx q body end op decoded
  local tk_cur="" tk_have=0 tk_glob=0 tk_ws=0 tk_seg=0 tk_pred=0 tk_quoted=0 tk_hddash=0 tk_exp=0 tk_n=0 tk_lvl=0
  local -a HD_DELIM=() HD_Q=() HD_DASH=()
  SG_LVL[0]=0
  while [ "$i" -lt "$n" ]; do
    tk_n=$((tk_n+1))
    [ $((tk_n & 255)) -eq 0 ] && budget
    c=${s:i:1}; nx=${s:i+1:1}
    case "$c" in
      ' '|$'\t') tk_emit ;;
      $'\n')
        tk_emit
        [ "${#HD_DELIM[@]}" -gt 0 ] && tk_heredocs
        tk_break ';' ;;
      \\)
        if [ "$nx" = $'\n' ]; then i=$((i+2)); continue; fi
        tk_cur+=$nx; tk_have=1; tk_quoted=1; i=$((i+2)); continue ;;
      \')
        q=$((i+1))
        while [ "$q" -lt "$n" ] && [ "${s:q:1}" != "'" ]; do q=$((q+1)); done
        body=${s:i+1:q-i-1}; tk_cur+=$body; tk_have=1; tk_quoted=1
        case "$body" in *[[:space:]]*) tk_ws=1 ;; esac
        i=$((q+1)); continue ;;
      \")
        tk_dquote "$s" $((i+1)) "$depth"; i=$TKQ_END; continue ;;
      \$)
        if [ "$nx" = "(" ] && [ "${s:i+2:1}" = "(" ] && tk_is_arith "$s" "$i"; then
          tk_arith "$TKA_BODY"
          tk_cur+='$__arith__'; tk_have=1; tk_exp=1; i=$TKA_END; continue
        elif [ "$nx" = "[" ]; then
          # obsolete arithmetic $[ expr ]
          q=$((i+2))
          while [ "$q" -lt "$n" ] && [ "${s:q:1}" != "]" ]; do q=$((q+1)); done
          tk_arith "${s:i+2:q-i-2}"
          tk_cur+='$__arith__'; tk_have=1; tk_exp=1; i=$((q+1)); continue
        elif [ "$nx" = "(" ]; then
          tk_balanced "$s" $((i+2)); body=$TKB_BODY; end=$TKB_END
          analyze_cmdstr "$body" $((depth+1))
          tk_cur+='$__subst__'; tk_have=1; tk_exp=1; i=$end; continue
        elif [ "$nx" = "{" ]; then
          q=$((i+2))
          while [ "$q" -lt "$n" ] && [ "${s:q:1}" != "}" ]; do q=$((q+1)); done
          # Fail closed (hunk re-review): quotes, backquotes, or $( inside
          # ${...} make its end uncertain. The whole remainder is analyzed
          # as command text instead of being read as a word or quoted data.
          case "${s:i:q-i}" in
            *\"*|*\'*|*\`*|*'$('*)
              analyze_cmdstr "${s:i+2}" $((depth+1))
              tk_cur+='$__subst__'; tk_have=1; tk_exp=1; i=$n; continue ;;
          esac
          tk_cur+=${s:i:q-i+1}; tk_have=1; tk_exp=1; i=$((q+1)); continue
        elif [ "$nx" = "'" ]; then
          # ANSI-C quoting $'...': decode escapes so $'\x72m' is seen as rm.
          q=$((i+2))
          while [ "$q" -lt "$n" ]; do
            case "${s:q:1}" in \\) q=$((q+2)); continue ;; \') break ;; esac
            q=$((q+1))
          done
          body=${s:i+2:q-i-2}
          printf -v decoded '%b' "$body" 2>/dev/null || decoded=$body
          tk_cur+=$decoded; tk_have=1; tk_quoted=1
          case "$decoded" in *[[:space:]]*) tk_ws=1 ;; esac
          i=$((q+1)); continue
        fi
        case "$nx" in [A-Za-z0-9_@*#?\$!-]) tk_exp=1 ;; esac
        tk_cur+='$'; tk_have=1 ;;
      \`)
        tk_backtick_end "$s" $((i+1)); end=$TKB_END
        analyze_cmdstr "${s:i+1:end-i-1}" $((depth+1))
        tk_cur+='$__subst__'; tk_have=1; tk_exp=1; i=$((end+1)); continue ;;
      '<'|'>')
        if [ "$nx" = "(" ]; then
          tk_balanced "$s" $((i+2)); body=$TKB_BODY; end=$TKB_END
          tk_emit
          analyze_cmdstr "$body" $((depth+1))
          tk_cur='$__psubst__'; tk_have=1; tk_exp=1; i=$end; continue
        fi
        if [ "$tk_have" -eq 1 ] && [[ $tk_cur =~ ^[0-9]+$ ]]; then
          tk_cur=""; tk_have=0; tk_glob=0; tk_ws=0; tk_exp=0
        else
          tk_emit
        fi
        q=$i
        while [ "$q" -lt "$n" ]; do
          case "${s:q:1}" in '<'|'>'|'&'|'|'|'-') q=$((q+1)) ;; *) break ;; esac
        done
        op=${s:i:q-i}
        case "$op" in
          '<<<'*) tk_pred=3 ;;
          '<<-'*) tk_pred=6; tk_hddash=1 ;;
          '<<'*) tk_pred=6; tk_hddash=0 ;;
          '<>'*) tk_pred=1 ;;
          *'&-'|*'>&-'|*'<&-') tk_pred=0 ;;
          '<&'*|'>&'*) tk_pred=4 ;;
          '<'*) tk_pred=2 ;;
          *) tk_pred=1 ;;
        esac
        i=$q; continue ;;
      '&')
        if [ "$nx" = "&" ]; then tk_break '&&'; i=$((i+2)); continue; fi
        if [ "$nx" = ">" ]; then
          tk_emit
          q=$((i+1))
          while [ "$q" -lt "$n" ] && [ "${s:q:1}" = ">" ]; do q=$((q+1)); done
          tk_pred=1; i=$q; continue
        fi
        tk_break '&' ;;
      '|')
        if [ "$nx" = "|" ]; then tk_break '||'; i=$((i+2)); continue; fi
        tk_break '|'
        if [ "$nx" = "&" ]; then i=$((i+2)); continue; fi ;;
      ';'|'('|')') tk_break "$c" ;;
      '{')
        if [ "$tk_have" -eq 0 ] && { [ -z "$nx" ] || [[ $nx == [[:space:]] ]]; }; then tk_break '{'
        else tk_cur+=$c; tk_have=1; fi ;;
      '}')
        if [ "$tk_have" -eq 0 ] && { [ -z "$nx" ] || [[ $nx == [[:space:]\;\)\&\|] ]]; }; then tk_break '}'
        else tk_cur+=$c; tk_have=1; fi ;;
      '#')
        if [ "$tk_have" -eq 0 ]; then
          while [ "$i" -lt "$n" ] && [ "${s:i:1}" != $'\n' ]; do i=$((i+1)); done
          continue
        fi
        tk_cur+=$c ;;
      '*'|'?'|'['|'+'|'@'|'!')
        if [ "$nx" = "(" ] && [ "$c" != "[" ]; then
          # extglob group: approximate as a brace set (superset for checks)
          tk_balanced "$s" $((i+2)); body=${TKB_BODY//|/,}; end=$TKB_END
          # Fail closed: an uncertain end makes the remainder command text.
          [ "$TKB_BAIL" -eq 1 ] && analyze_cmdstr "$TKB_BODY" $((depth+1))
          case "$c" in
            '@') case "$body" in *,*) tk_cur+="{$body}" ;; *) tk_cur+=$body ;; esac ;;
            '?') tk_cur+="{,$body}" ;;
            '+') case "$body" in *,*) tk_cur+="{$body}*" ;; *) tk_cur+="$body*" ;; esac ;;
            *) tk_cur+='*' ;;
          esac
          tk_have=1; tk_glob=1; i=$end; continue
        fi
        tk_cur+=$c; tk_have=1
        case "$c" in '*'|'?'|'[') tk_glob=1 ;; esac ;;
      *) tk_cur+=$c; tk_have=1 ;;
    esac
    i=$((i+1))
  done
  tk_emit
}

# ---------------------------------------------------------------- layer 2: per-command checks
cmd_base() {  # WORD -> REPLY: lowercase basename without .exe/.cmd/.bat/.com
  local x
  lc "$1"; x=${REPLY//\\//}; x=${x##*/}
  case "$x" in *.exe|*.cmd|*.bat|*.com) x=${x%.*} ;; esac
  REPLY=$x
}

# opt_prefix WORD NAME... (repair-05 N4): 0 when WORD is --X or --X=value
# and X is a non-empty prefix of one of the long option NAMEs. getopt_long
# and git parse-options accept any unambiguous prefix (--forc = --force), and
# an ambiguous prefix is an error, so matching every prefix fails closed.
opt_prefix() {
  local w=$1 x n; shift
  case "$w" in --?*) ;; *) return 1 ;; esac
  x=${w#--}; x=${x%%=*}
  [ -z "$x" ] && return 1
  lc "$x"; x=$REPLY
  for n in "$@"; do [[ $n == "$x"* ]] && return 0; done
  return 1
}
# opt_takes_value WORD NAME... : WORD is a prefix of a value-taking long
# option written without =value, so the NEXT word is its value.
opt_takes_value() {
  case "$1" in *=*) return 1 ;; esac
  opt_prefix "$@"
}

TF_OWNER='infra-engineer may run fmt, validate, and plan only; apply and destroy are run by the human after reviewing the plan and cost (spec lines 297, 315, 342, 381).'

# live_word INDEX: the word's value is not literal (variable, substitution,
# the xargs replace string, or {} outside find).
live_word() {
  [ "${W_E[$1]:-0}" = "1" ] && return 0
  if [ "$FIND_CTX" -eq 0 ]; then case "${W_O[$1]}" in *'{}'*) return 0 ;; esac; fi
  if [ -n "$XREPL" ]; then case "${W_O[$1]}" in *"$XREPL"*) return 0 ;; esac; fi
  return 1
}

# NF6: every word of a terraform / aws command must be literal, and those
# tools never take arguments from xargs.
require_literal_args() {  # $1 tool label
  local k=$((HI+1))
  if [ "$XARGS_CTX" -eq 1 ]; then
    block "unverifiable-arguments" "$1 receives arguments from xargs input, so the guard cannot see its subcommand or flags (for example echo apply | xargs terraform, echo --force | xargs git push)."       "Write the full command literally." "$HUMAN_GATE"
  fi
  while [ "$k" -lt "$nw" ]; do
    if live_word "$k"; then
      block "unverifiable-arguments" "$1 argument ${W_O[$k]} is a variable, substitution, or replace string, so the guard cannot verify the subcommand or flags (for example T=apply; terraform \$T, F=-f; git push \$F)."         "Write the subcommand and every flag literally." "$HUMAN_GATE"
    fi
    k=$((k+1))
  done
}

check_tf() {  # $1 head, then lowercase args
  local head=$1; shift
  local sub="" sub2="" a seen=0
  require_literal_args "$head"
  for a in "$@"; do
    case "$a" in -*) continue ;; esac
    if [ "$seen" -eq 0 ]; then sub=$a; seen=1; elif [ -z "$sub2" ]; then sub2=$a; break; fi
  done
  if [ "$head" = "terragrunt" ]; then
    for a in "$@"; do
      case "$a" in
        apply|destroy|apply-all|destroy-all|refresh)
          block "terraform-apply-destroy" "terragrunt $a mutates or destroys live infrastructure or state." \
            "terragrunt plan (or run-all plan) and hand the saved plan to the human." "$TF_OWNER" ;;
      esac
    done
  fi
  case "$sub" in
    apply|destroy)
      block "terraform-apply-destroy" "$head $sub mutates or destroys live infrastructure (including -chdir, env prefixes, wrappers, and -auto-approve)." \
        "$head -chdir=infra/terraform plan -out=tfplan, then report the plan and cost estimate for human review." "$TF_OWNER" ;;
    refresh|force-unlock|import|taint|untaint)
      block "terraform-state-mutation" "$head $sub mutates Terraform state (spec line 2721)." \
        "Report the state problem; the human performs state surgery. Use $head plan -refresh-only to preview drift." "$TF_OWNER" ;;
    state)
      case "$sub2" in
        rm|mv|push|replace-provider)
          block "terraform-state-mutation" "$head state $sub2 mutates Terraform state (spec line 2721)." \
            "Use $head state list / state show for inspection and report." "$TF_OWNER" ;;
      esac ;;
    workspace)
      case "$sub2" in
        delete|new|select)
          block "terraform-state-mutation" "$head workspace $sub2 creates, switches, or discards a state workspace." \
            "Use $head workspace list / show; the human decides workspace changes." "$TF_OWNER" ;;
      esac ;;
  esac
}

git_config_key_ok() {
  local k v=""
  lc "$1"; k=${REPLY%%=*}
  case "$REPLY" in *=*) v=${REPLY#*=} ;; esac
  # final-review B3: a -c value must not carry a path, a list of repos, or
  # shell text that another subcommand could read (display values only).
  case "$v" in *[/\\\!\$\`\;\|\&\<\>~]*) return 1 ;; esac
  case "$k" in
    color.*|core.quotepath|log.*|i18n.*|advice.*|diff.noprefix|diff.renames|diff.algorithm|diff.mnemonicprefix|safe.directory|column.*|grep.linenumber|grep.patterntype) return 0 ;;
    pager.*) [ "$v" = "false" ] && return 0 ;;
  esac
  return 1
}

GIT_BUILTINS=" add am annotate apply archive bisect blame branch bugreport bundle cat-file check-attr check-ignore check-mailmap check-ref-format checkout checkout-index cherry cherry-pick clean clone column commit commit-graph commit-tree config count-objects credential describe diagnose diff diff-files diff-index diff-tree difftool fast-export fast-import fetch fetch-pack filter-branch fmt-merge-msg for-each-ref for-each-repo format-patch fsck gc get-tar-commit-id grep hash-object help index-pack init instaweb interpret-trailers log ls-files ls-remote ls-tree mailinfo mailsplit maintenance merge merge-base merge-file merge-index merge-tree mergetool mktag mktree multi-pack-index mv name-rev notes pack-objects pack-refs prune prune-packed pull push range-diff read-tree rebase reflog remote repack replace request-pull rerere reset restore rev-list rev-parse revert rm send-email shortlog show show-branch show-index show-ref sparse-checkout stash status stripspace submodule switch symbolic-ref tag unpack-file unpack-objects update-index update-ref update-server-info var verify-commit verify-pack verify-tag version whatchanged worktree write-tree "
GIT_RO_SUBS=" status diff log show blame annotate ls-files ls-tree cat-file rev-parse rev-list grep check-ignore check-attr describe shortlog whatchanged diff-tree diff-files diff-index name-rev show-ref for-each-ref merge-base count-objects var version help "

# check_git: word index GI is the git head; uses W_L / W_O.
check_git() {
  local n=${#W_L[@]} i=$((GI+1)) sub="" a key
  local owner='Human architect only; history on shared branches is never rewritten by agents (spec lines 300-305, 382).'
  if [ "$XARGS_CTX" -eq 1 ]; then require_literal_args git; fi
  while [ "$i" -lt "$n" ]; do
    a=${W_O[$i]}
    if live_word "$i"; then
      block "unverifiable-arguments" "git option or subcommand $a is a variable or substitution, so the guard cannot verify what git runs." "Write git options and the subcommand literally." "$owner"
    fi
    case "$a" in
      -c)
        key=${W_L[$((i+1))]:-}
        git_config_key_ok "$key" || block "git-config-override" \
          "git -c $key can run arbitrary programs (pager, editor, diff driver, ssh command, hooks path) that this guard cannot inspect." \
          "Run the git command without -c; only display keys such as color.* are allowed." "$HUMAN_GATE"
        i=$((i+2)) ;;
      --config-env|--config-env=*|--exec-path|--exec-path=*)
        block "git-config-override" "git $a changes which programs git runs." "Run the git command without it." "$HUMAN_GATE" ;;
      -C|--git-dir|--work-tree|--namespace|--super-prefix) i=$((i+2)) ;;
      -*) i=$((i+1)) ;;
      *) sub=${W_L[$i]}; i=$((i+1)); break ;;
    esac
  done
  GIT_SUB=$sub
  GIT_SUB_I=$i
  # N5: aliases (user or system config) and git-<name> programs on PATH can
  # expand to push --force or anything else. git never lets an alias shadow a
  # built-in, so only built-in subcommand names are accepted.
  if [ -n "$sub" ]; then
    case "$GIT_BUILTINS" in
      *" $sub "*) ;;
      *) block "git-unknown-subcommand" "git $sub is not a git built-in command. It may be an alias from user or system git configuration, or a git-$sub program on PATH, which the guard cannot inspect (an alias can expand to push --force or a shell command)." \
           "Use the built-in command it stands for, written literally." "$HUMAN_GATE" ;;
    esac
  fi
  # Built-ins that run a program or shell string given as an argument.
  local runs=""
  case "$sub" in
    # final-review B3 / m1: for-each-repo runs a git command in every repo
    # listed by a config key (settable with -c); filter-branch runs shell
    # text from its --*-filter options.
    difftool|mergetool|instaweb|send-email|for-each-repo|filter-branch) runs="git $sub" ;;
    submodule) [[ " ${W_L[*]:$i} " == *" foreach "* ]] && runs="git submodule foreach" ;;
    bisect) [ "${W_L[$i]:-}" = "run" ] && runs="git bisect run" ;;
  esac
  local jj=$i
  while [ "$jj" -lt "$n" ]; do
    a=${W_L[$jj]}
    case "$sub" in
      rebase) { [ "$a" = "-x" ] || [[ $a == -x?* ]] || opt_prefix "$a" exec; } && runs="git rebase $a" ;;
      fetch|pull|clone|ls-remote|archive|push|remote)
        opt_prefix "$a" upload-pack receive-pack exec && runs="git $sub $a"
        case "$sub:$a" in clone:-u|clone:-u?*|ls-remote:-u|ls-remote:-u?*) runs="git $sub $a" ;; esac ;;
    esac
    jj=$((jj+1))
  done
  if [ -n "$runs" ]; then
    block "git-runs-program" "$runs runs a program or shell command given on the command line (or a configured tool), which the guard does not inspect (for example git submodule foreach 'git push --force')." \
      "Run the underlying commands directly and literally." "$HUMAN_GATE"
  fi
  case "$sub" in
    push|config|remote|update-ref|symbolic-ref|branch|tag|filter-branch|replace) require_literal_args "git $sub" ;;
  esac
  case "$sub" in
    push)
      while [ "$i" -lt "$n" ]; do
        a=${W_L[$i]}
        # N4: every unique prefix (--forc, --force-w, --mir, --del) counts.
        if opt_prefix "$a" force force-with-lease force-if-includes mirror prune delete; then
          block "git-force-push" "git push $a is (or abbreviates) a force, mirror, prune, or delete option that rewrites or deletes remote history." "git push without force options; if history must be rewritten, stop and ask the human." "$owner"
        fi
        case "$a" in
          --*) ;;
          -*)
            case "$a" in
              *f*|*d*) block "git-force-push" "git push $a includes a force (-f) or delete (-d) flag." "git push without force options." "$owner" ;;
            esac ;;
          +*)
            block "git-force-push" "Refspec $a is a forced update (leading +)." "Push the refspec without the leading +." "$owner" ;;
          :?*)
            block "git-force-push" "Refspec $a deletes a remote ref." "Ask the human to delete remote branches." "$owner" ;;
          *:+*)
            block "git-force-push" "Refspec $a is a forced update." "Push without +." "$owner" ;;
        esac
        i=$((i+1))
      done ;;
    config)
      # N4: read-only only with an exact read action (modifiers such as
      # --show-origin or --name-only are not actions), and never with any
      # prefix of a write action.
      local ro=0 cw=0 cpos=0
      while [ "$i" -lt "$n" ]; do
        a=${W_L[$i]}
        case "$a" in
          --get|--get-all|--get-regexp|--get-urlmatch|--list|-l) ro=1 ;;
          get|list) [ "$cpos" -eq 0 ] && ro=1 ;;
          set|unset|rename-section|remove-section|edit) [ "$cpos" -eq 0 ] && cw=1 ;;
          -e) cw=1 ;;
          -f|--file|--blob|--type) i=$((i+1)) ;;
          --*) opt_prefix "$a" add unset unset-all replace-all rename-section remove-section edit && cw=1 ;;
        esac
        case "$a" in -*) ;; *) cpos=$((cpos+1)) ;; esac
        i=$((i+1))
      done
      [ "$cw" -eq 1 ] && ro=0
      [ "$ro" -eq 1 ] || block "git-config-write" \
        "git config without --get/--list writes git configuration (pager, hooks path, aliases, credential helpers) that later runs programs for the human." \
        "git config --get <key> or git config --list to inspect; the human changes configuration." "$HUMAN_GATE" ;;
    grep)
      while [ "$i" -lt "$n" ]; do
        if [[ ${W_L[$i]} == -O* ]] || opt_prefix "${W_L[$i]}" open-files-in-pager; then
          block "git-config-override" "git grep ${W_L[$i]} runs a pager program." "Use git grep without -O." "$HUMAN_GATE"
        fi
        i=$((i+1))
      done ;;
    checkout|switch|restore|reset|stash|clean|pull|merge|rebase|cherry-pick|revert|am|apply|read-tree|checkout-index|filter-branch|filter-repo|worktree|sparse-checkout)
      if git_tree_rewrite "$sub" "$i"; then
        gate_const "git $sub (rewrites working-tree files, which can include constitutional files)"
      fi ;;
    rm|mv)
      local rec=0
      while [ "$i" -lt "$n" ]; do
        case "${W_L[$i]}" in
          -r|-rf|-fr|-r*|--recursive) rec=1 ;;
          -*) ;;
          *)
            if resolve_path "${W_O[$i]}" && is_const_ancestor "$RP"; then
              gate_const "git $sub of ${W_O[$i]} (contains constitutional files)"
            fi ;;
        esac
        i=$((i+1))
      done ;;
  esac
}

# git_tree_rewrite SUB START -> 0 if the command rewrites working-tree files
# broadly (branch switch, whole-tree restore, hard reset, stash, clean, ...).
git_tree_rewrite() {
  local sub=$1 i=$2 n=${#W_L[@]} a dd=0 name_next=0 pos=0 whole=0 refish=0 ok=0
  case "$sub" in
    checkout|restore)
      while [ "$i" -lt "$n" ]; do
        a=${W_L[$i]}
        if [ "$name_next" -eq 1 ]; then name_next=0; i=$((i+1)); continue; fi
        # N4: -f / --force (any prefix) discards local changes to every
        # tracked file; --pathspec-from-file names files the guard cannot see.
        if opt_prefix "$a" force pathspec-from-file; then whole=1; fi
        case "$a" in
          --) dd=1 ;;
          -b|-B|--orphan|-s|--source|--conflict) name_next=1 ;;
          --*) ;;
          -*f*) [ "$dd" -eq 0 ] && whole=1 ;;
          -*) ;;
          *)
            case "$a" in .|./|:/|'*'|':(top)'|':/*'|./*|'*'*) whole=1 ;; esac
            if [ "$whole" -eq 0 ] && [ "$dd" -eq 0 ] && [ "$sub" = "checkout" ]; then
              if resolve_path "${W_O[$i]}" && [ -e "$RPO" ]; then :; else refish=1; fi
            fi
            if resolve_path "${W_O[$i]}" && is_const_ancestor "$RP"; then whole=1; fi ;;
        esac
        i=$((i+1))
      done
      [ "$whole" -eq 1 ] || [ "$refish" -eq 1 ] ;;
    switch)
      while [ "$i" -lt "$n" ]; do
        a=${W_L[$i]}
        if [ "$name_next" -eq 1 ]; then name_next=0; i=$((i+1)); continue; fi
        case "$a" in
          -c|-C|--create|--force-create|--orphan) name_next=1 ;;
          -*) ;;
          *) pos=$((pos+1)) ;;
        esac
        i=$((i+1))
      done
      [ "$pos" -gt 0 ] ;;
    reset)
      while [ "$i" -lt "$n" ]; do
        opt_prefix "${W_L[$i]}" hard merge keep pathspec-from-file && return 0
        i=$((i+1))
      done
      return 1 ;;
    stash)
      case "${W_L[$i]:-push}" in list|show) return 1 ;; esac
      return 0 ;;
    clean)
      # N4: the last of -n / --dry-run (any prefix) and --no-dry-run (any
      # prefix) wins; git parse-options accepts --no- for every boolean.
      local dry=0
      while [ "$i" -lt "$n" ]; do
        a=${W_L[$i]}
        case "$a" in
          --) break ;;
          --no-*) opt_prefix "$a" no-dry-run && dry=0 ;;
          --*) opt_prefix "$a" dry-run && dry=1 ;;
          -*n*) dry=1 ;;
        esac
        i=$((i+1))
      done
      [ "$dry" -eq 1 ] && return 1
      return 0 ;;
    apply)
      while [ "$i" -lt "$n" ]; do
        case "${W_L[$i]}" in --check|--stat|--numstat|--summary) ok=1 ;; esac
        i=$((i+1))
      done
      [ "$ok" -eq 0 ] ;;
    worktree)
      case "${W_L[$i]:-}" in list) return 1 ;; esac
      return 0 ;;
    *) return 0 ;;
  esac
}

git_is_ro() {
  case "$GIT_RO_SUBS" in *" $GIT_SUB "*) ;; *) return 1 ;; esac
  local i=$GIT_SUB_I n=${#W_L[@]}
  while [ "$i" -lt "$n" ]; do
    case "${W_L[$i]}" in -o|-O*) return 1 ;; esac
    # N4: every prefix of an output-file, external-diff, or pager option.
    opt_prefix "${W_L[$i]}" output ext-diff open-files-in-pager && return 1
    i=$((i+1))
  done
  return 0
}

check_aws() {  # lowercase args
  require_literal_args aws
  local -a t=("$@")
  local n=${#t[@]} i=0 svc="" op="" a
  while [ "$i" -lt "$n" ]; do
    a=${t[$i]}
    case "$a" in
      --*)
        # N4: argparse accepts prefixes (--reg us-east-1).
        if opt_takes_value "$a" region profile output endpoint-url query color ca-bundle cli-read-timeout cli-connect-timeout cli-binary-format cli-auto-prompt; then i=$((i+2)); else i=$((i+1)); fi
        continue ;;
      -*) i=$((i+1)); continue ;;
    esac
    if [ -z "$svc" ]; then svc=$a; else op=$a; break; fi
    i=$((i+1))
  done
  local joined=" ${t[*]+${t[*]}} "
  local has_recursive=0 has_delete=0 has_decrypt=0
  for a in ${t[@]+"${t[@]}"}; do
    opt_prefix "$a" recursive && has_recursive=1
    opt_prefix "$a" delete && has_delete=1
    opt_prefix "$a" with-decryption && has_decrypt=1
    # N4: a destructive operation name anywhere (a misparsed global option
    # cannot shift it out of the operation position).
    case "$a" in
      delete-*|batch-delete-*|terminate-*|remove-*|purge-*|deregister-*|schedule-key-deletion|disable-key)
        block "aws-destructive-op" "aws ... $a is a destructive AWS operation (spec lines 384, 2720)." "$CLEANUP_ALT" "$HUMAN_GATE" ;;
    esac
  done

  case "$svc" in
    s3)
      case "$op" in
        rb) block "aws-s3-bucket-delete" "aws s3 rb deletes a bucket (with --force, all objects too)." "$CLEANUP_ALT" "$HUMAN_GATE" ;;
        rm)
          if [ "$has_recursive" -eq 1 ]; then
            block "aws-s3-recursive-delete" "aws s3 rm --recursive deletes every object under a prefix (spec line 385)." "$CLEANUP_ALT Intermediate data expires through S3 lifecycle policies (spec line 2748)." "$HUMAN_GATE"
          fi
          block "aws-destructive-op" "aws s3 rm deletes S3 objects." "$CLEANUP_ALT" "$HUMAN_GATE" ;;
        mv)
          if [ "$has_recursive" -eq 1 ]; then
            block "aws-s3-recursive-delete" "aws s3 mv --recursive deletes every source object after copying." "aws s3 cp --recursive, then the approved cleanup path for the source." "$HUMAN_GATE"
          fi ;;
        sync)
          if [ "$has_delete" -eq 1 ]; then
            block "aws-s3-recursive-delete" "aws s3 sync --delete removes destination objects recursively." "aws s3 sync without --delete, or the approved cleanup script." "$HUMAN_GATE"
          fi ;;
      esac ;;
    secretsmanager)
      case "$op" in
        get-secret-value|batch-get-secret-value)
          block "secret-read" "Reading secret values exposes them in the transcript (spec line 2714)." "describe-secret / list-secrets for metadata; runtime code reads secrets via role injection (spec line 2733)." "Human architect." ;;
      esac ;;
    ssm)
      case "$op" in
        get-parameter|get-parameters|get-parameters-by-path|get-parameter-history)
          if [ "$has_decrypt" -eq 1 ]; then
            block "secret-read" "Decrypting SSM SecureString parameters exposes secrets (spec line 2714)." "Omit --with-decryption; inspect metadata only." "Human architect."
          fi ;;
      esac ;;
    configure)
      case "$op" in
        export-credentials) block "secret-read" "Exports live AWS credentials." "aws sts get-caller-identity to confirm identity." "Human architect." ;;
        set|import|sso)
          block "aws-credential-config" "aws configure $op changes credential or profile configuration (the read-only profile could be repointed)." "The human manages AWS profiles outside agent sessions (docs/agents.md, human-approved decision 6)." "Human architect." ;;
        get)
          case "$joined" in *aws_secret_access_key*|*aws_session_token*|*aws_access_key_id*)
            block "secret-read" "Prints AWS credential material." "aws sts get-caller-identity." "Human architect." ;;
          esac ;;
      esac ;;
    sts)
      case "$op" in
        get-session-token|get-federation-token|assume-role|assume-role-with-web-identity|assume-role-with-saml)
          block "secret-read" "Mints temporary credentials into the transcript (spec line 2714)." "aws sts get-caller-identity; role assumption belongs in approved scripts." "Human architect." ;;
      esac ;;
    ecr)
      case "$op" in
        get-login-password|get-authorization-token)
          block "secret-read" "Prints a registry credential into the transcript." "Image push happens inside scripts/package.sh, which only the human or the orchestrator runs." "Human architect or orchestrator." ;;
      esac ;;
    iam)
      case "$op" in
        create-access-key|create-login-profile|update-login-profile)
          block "secret-read" "Creates long-lived credentials." "Use roles defined in Terraform by infra-engineer." "infra-engineer (Terraform) and human review." ;;
      esac ;;
    emr)
      case "$op" in
        terminate-clusters)
          block "aws-emr-terminate" "Unreviewed EMR termination (spec line 386)." "Ephemeral clusters auto-terminate from the pipeline script; otherwise use scripts/cleanup.sh with human approval (spec line 2746)." "deploy-engineer via approved script, human approval." ;;
        modify-instance-groups|modify-instance-fleet|add-instance-groups|add-instance-fleet|put-managed-scaling-policy|put-auto-scaling-policy|create-cluster)
          local max=-1 rest=$joined v
          local re='(instancecount|targetondemandcapacity|targetspotcapacity|maximumcapacityunits|maximumcorecapacityunits|maximumondemandcapacityunits|maxcapacity|--instance-count)[^0-9a-z]*([0-9]+)'
          while [[ $rest =~ $re ]]; do
            v=${BASH_REMATCH[2]}
            v=$((10#$v))
            [ "$v" -gt "$max" ] && max=$v
            rest=${rest#*"${BASH_REMATCH[0]}"}
          done
          local limit=${SCHOLARCHAIN_EMR_MAX_INSTANCES:-5}
          case "$limit" in ''|*[!0-9]*) limit=5 ;; esac
          local indirect=0
          case "$joined" in *file//*|*fileb//*|*file:*) indirect=1 ;; esac
          if [ "$op" != "create-cluster" ] && { [ "$max" -lt 0 ] || [ "$indirect" -eq 1 ]; }; then
            block "aws-emr-scale-out" "EMR capacity change whose size cannot be verified inline (file input or no count) is unreviewed (spec line 386)." "State the instance count inline (at most $limit), or run the bounded pipeline via scripts/run-bounded-pipeline.sh." "deploy-engineer via approved script, human approval for larger sizes (spec lines 2739, 2745)."
          fi
          if [ "$max" -gt "$limit" ]; then
            block "aws-emr-scale-out" "EMR capacity $max exceeds the bounded default of $limit (SCHOLARCHAIN_EMR_MAX_INSTANCES) (spec lines 386, 2745)." "Use the bounded default; larger elasticity runs go through scripts/run-experiment.sh with an approved manifest and human cost approval." "experiment-engineer / deploy-engineer with human approval (spec line 2739)."
          fi ;;
      esac ;;
  esac

  local label="aws-destructive-op"
  case "$svc $op" in
    "s3api delete-bucket"*|"s3api delete-object"*) label="aws-s3-delete" ;;
    "dynamodb delete-table"|"dynamodb delete-backup") label="aws-dynamodb-delete" ;;
    "neptune delete-db-cluster"|"neptune delete-db-instance"|"neptune-graph delete-graph"|"neptunedata "*) label="aws-neptune-delete" ;;
    "s3vectors delete-vector-bucket"|"s3vectors delete-index"|"s3vectors delete-vectors") label="aws-vector-delete" ;;
    "ecr delete-repository"|"ecr batch-delete-image") label="aws-ecr-delete" ;;
    "kms schedule-key-deletion"|"kms disable-key") label="aws-kms-key-destroy" ;;
  esac
  case "$op" in
    delete|delete-*|batch-delete-*|terminate-*|remove-*|purge-*|deregister-*|schedule-key-deletion|disable-key)
      block "$label" "aws $svc $op is a destructive AWS operation (spec lines 384, 2720)." "$CLEANUP_ALT" "$HUMAN_GATE" ;;
  esac
}

RM_ALT='Run sbt clean for build outputs, or delete one specific generated path. Note: permissions.deny refuses every "rm -rf <path>" form, so use "rm -r <specific path>" or ask the human.'

check_rm() {  # words after the head: W_L / W_O from index HI+1
  local n=${#W_L[@]} i=$((HI+1)) rec=0 noroot=0 dd=0 a o g base dir
  local -a tl=() to=() tg=()
  while [ "$i" -lt "$n" ]; do
    a=${W_L[$i]}
    if [ "$dd" -eq 1 ]; then tl+=("$a"); to+=("${W_O[$i]}"); tg+=("${W_G[$i]}"); i=$((i+1)); continue; fi
    case "$a" in
      --) dd=1 ;;
      # N4: getopt_long prefixes (--rec, --no-pres).
      --*)
        opt_prefix "$a" recursive && rec=1
        opt_prefix "$a" no-preserve-root && noroot=1 ;;
      -*) case "$a" in *r*|*R*) rec=1 ;; esac ;;
      *) tl+=("$a"); to+=("${W_O[$i]}"); tg+=("${W_G[$i]}") ;;
    esac
    i=$((i+1))
  done
  [ "$HEAD" = "rmdir" ] && rec=0
  if [ "$noroot" -eq 1 ]; then
    block "rm-root-home" "rm --no-preserve-root is never an agent action." "$RM_ALT" "$HUMAN_GATE"
  fi
  if [ "$rec" -eq 1 ] && [ "$XARGS_CTX" -eq 1 ]; then
    block "rm-unresolvable-target" "Recursive delete whose targets come from xargs input cannot be verified." "List the specific paths explicitly." "$HUMAN_GATE"
  fi
  local k=0
  while [ "$k" -lt "${#tl[@]}" ]; do
    a=${tl[$k]}; o=${to[$k]}; g=${tg[$k]}
    k=$((k+1))
    case "$o" in
      *'$'*|*'`'*)
        if [ "$rec" -eq 1 ]; then
          block "rm-unresolvable-target" "Recursive delete of $o, whose value depends on a variable or substitution the guard cannot resolve (for example \$CLAUDE_PROJECT_DIR, \$PWD, \$(pwd))." "Write the specific literal path of a generated directory." "$HUMAN_GATE"
        fi
        continue ;;
    esac
    if [ "$rec" -eq 1 ] && dangerous_literal "$a"; then
      block "rm-root-home" "Recursive delete of root, home, a top-level directory, the whole working tree, or .git ($o)." "$RM_ALT" "$HUMAN_GATE"
    fi
    resolve_path "$o" || continue
    if [ "$rec" -eq 1 ]; then
      base=${RP##*/}; dir=${RP%/*}; [ -z "$dir" ] && dir=/
      if [ "$g" = "1" ] && has_glob "$base" && { dangerous_abs "$dir" || is_const_ancestor "$dir"; }; then
        block "rm-root-home" "Recursive delete of a glob ($o) directly under root, home, the project, or an ancestor of them." "$RM_ALT" "$HUMAN_GATE"
      fi
      if dangerous_abs "$RP"; then
        block "rm-root-home" "Recursive delete of root, home, a top-level directory, the project or starting directory, an ancestor of them, or .git ($o resolves to $RPO)." "$RM_ALT" "$HUMAN_GATE"
      fi
      if is_const_ancestor "$RP"; then
        gate_const "Recursive delete of $o (contains constitutional files)"
      fi
    fi
  done
}

# contains_protected ABS_LOWER: the directory holds protected files (the
# project root, docs/, .claude/, .git/, any .claude directory, or an ancestor
# of the project).
contains_protected() {
  local p=$1
  is_const_ancestor "$p" && return 0
  case "$p/" in "$PROJ_L/.claude/"*|"$PROJ_L/.git/"*) return 0 ;; esac
  case "/$p/" in */.claude/*) return 0 ;; esac
  return 1
}

# NF5: find is refused when it can change files under a tree that holds
# protected files: -delete, or -exec/-execdir/-ok/-okdir with a program that
# is not argument-safe (touch, cp, sed -i, sh, ...), or -fprint*/-fls. A name
# pattern that can match a protected basename is refused with such actions
# anywhere, and so is symlink following (-L, -H, -follow).
check_find() {
  local n=${#W_L[@]} i=$((HI+1)) a haspath=1 bad=0 del=0 prot=0 wact=0 follow=0 pr q
  local -a pats=()
  # leading options before the roots
  while [ "$i" -lt "$n" ]; do
    case "${W_O[$i]}" in
      -H|-L) follow=1; i=$((i+1)) ;;
      -P) i=$((i+1)) ;;
      -D) i=$((i+2)) ;;
      -O*) i=$((i+1)) ;;
      *) break ;;
    esac
  done
  local nroots=0
  while [ "$i" -lt "$n" ]; do
    a=${W_L[$i]}
    if [ "$haspath" -eq 1 ]; then
      case "$a" in
        -*|'!'|'(') haspath=0 ;;
        *)
          nroots=$((nroots+1))
          dangerous_literal "$a" && bad=1
          if live_word "$i"; then
            prot=1
          elif resolve_path "${W_O[$i]}"; then
            { dangerous_abs "$RP" || is_const_ancestor "$RP"; } && bad=1
            contains_protected "$RP" && prot=1
          else
            prot=1
          fi
          i=$((i+1)); continue ;;
      esac
    fi
    case "$a" in
      -follow) follow=1 ;;
      # GNU find 4.9: start points read from a file the guard cannot see.
      -files0-from) nroots=$((nroots+1)); bad=1; prot=1 ;;
      -delete) del=1; wact=1 ;;
      -exec|-execdir|-ok|-okdir)
        cmd_base "${W_L[$((i+1))]:-}"; pr=$REPLY
        [ "$pr" = "rm" ] && del=1
        is_arg_safe_head "$pr" || wact=1 ;;
      -fprint|-fprint0|-fprintf|-fls) wact=1 ;;
      -name|-iname|-path|-ipath|-wholename|-iwholename|-lname|-ilname) pats+=("${W_L[$((i+1))]:-*}") ;;
      -regex|-iregex) pats+=('*') ;;
    esac
    i=$((i+1))
  done
  # repair-05 N3: no start path means the current directory. Apply the root
  # rules to "."; an unknown current directory makes the root unresolved.
  if [ "$nroots" -eq 0 ]; then
    bad=1
    if resolve_path "."; then
      contains_protected "$RP" && prot=1
    else
      prot=1
    fi
  fi
  local joined=" ${W_L[*]} "
  case "$joined" in *" -exec rm "*|*" -execdir rm "*|*" -exec /bin/rm "*|*" -ok rm "*) del=1 ;; esac
  if [ "$bad" -eq 1 ] && [ "$del" -eq 1 ]; then
    block "rm-root-home" "find with -delete or -exec rm rooted at root, home, the working tree, or an ancestor of it." "Scope find to a specific generated directory." "$HUMAN_GATE"
  fi
  [ "$wact" -eq 1 ] || return 0
  if [ "$prot" -eq 1 ] || [ "$follow" -eq 1 ]; then
    block "find-write-protected-tree" "find can change files (-delete, -exec/-ok with a program that is not read-only, or -fprint) under a search root that holds protected files (the project root, .claude, .git, docs, an ancestor of the project, or a root the guard cannot resolve), or while following symlinks. -name patterns do not make this safe: the program still runs on the test marker or constitutional files it matches." \
      "Root find at a specific directory that holds no protected files (for example modules/core/target), or use a read-only -exec program (grep, cat, wc, ls, sha256sum)." "$HUMAN_GATE"
  fi
  for q in ${pats[@]+"${pats[@]}"}; do
    q=${q##*/}; [ -z "$q" ] && q='*'
    # shellcheck disable=SC2053
    for pr in .last-test-run claude.md claude.local.md .mcp.json agents.md settings.json settings.local.json mcp-trust.md config scholarchain-stop-x $CONST_BASENAMES; do
      if [[ $pr == $q ]]; then
        block "find-write-protected-tree" "find -name/-path pattern $q can match the protected file name $pr, and the command can change the files it finds." \
          "Use a pattern that cannot match protected names, or a read-only -exec program." "$HUMAN_GATE"
      fi
    done
  done
}

# Destination-directory writes for cp / mv / install / ln / rsync:
# `cp /tmp/agents.md docs/` writes docs/agents.md.
check_copy_dest() {
  local n=${#W_L[@]} i=$((HI+1)) a tdir="" dd=0
  local -a pos=() posl=()
  while [ "$i" -lt "$n" ]; do
    a=${W_L[$i]}
    if [ "$dd" -eq 0 ]; then
      case "$a" in
        --) dd=1; i=$((i+1)); continue ;;
        -t|--target-directory) tdir=${W_O[$((i+1))]:-}; i=$((i+2)); continue ;;
        --target-directory=*) tdir=${W_O[$i]#*=}; i=$((i+1)); continue ;;
        -*) i=$((i+1)); continue ;;
      esac
    fi
    pos+=("${W_O[$i]}"); posl+=("$a")
    i=$((i+1))
  done
  local np=${#pos[@]} dest s b k
  [ "$np" -eq 0 ] && return 0
  if [ -n "$tdir" ]; then dest=$tdir; else dest=${pos[$((np-1))]}; np=$((np-1)); fi
  if resolve_path "$dest"; then
    local dabs=$RPO dl=$RP
    if [ -d "$dabs" ] || [ "${dest%/}" != "$dest" ] || [ -n "$tdir" ]; then
      k=0
      while [ "$k" -lt "$np" ]; do
        s=${pos[$k]}; s=${s%/}; b=${s##*/}
        if classify_protected "$dl/$b"; then note_protected "$PKIND" "$dest/$b"; fi
        k=$((k+1))
      done
    fi
  fi
  if [ "$HEAD" = "mv" ]; then
    k=0
    while [ "$k" -lt "$np" ]; do
      if resolve_path "${pos[$k]}" && is_const_ancestor "$RP"; then
        gate_const "mv of ${pos[$k]} (contains constitutional files)"
      fi
      k=$((k+1))
    done
  fi
}

check_extract() {
  local n=${#W_L[@]} i=$((HI+1)) a dir="" extract=0 first=1
  while [ "$i" -lt "$n" ]; do
    a=${W_O[$i]}
    case "$HEAD" in
      tar|bsdtar|gtar)
        case "$a" in
          -C|--directory) dir=${W_O[$((i+1))]:-}; i=$((i+2)); continue ;;
          --directory=*) dir=${W_O[$i]#*=} ;;
          -x*|--extract|--get) extract=1 ;;
          --*) ;;
          -*) case "$a" in *x*) extract=1 ;; esac ;;
          *) if [ "$first" -eq 1 ]; then case "$a" in *x*) extract=1 ;; esac; fi ;;
        esac ;;
      unzip|7z|7za)
        extract=1
        case "$a" in
          -d) dir=${W_O[$((i+1))]:-}; i=$((i+2)); continue ;;
          -o*) [ "$HEAD" != "unzip" ] && dir=${W_O[$i]#-o} ;;
        esac ;;
    esac
    first=0
    i=$((i+1))
  done
  [ "$extract" -eq 1 ] || return 0
  local VCWD_O=$VCWD_SAVE
  [ -z "$dir" ] && dir=$SEGCWD_O
  [ -z "$dir" ] && dir=.
  if resolve_path "$dir"; then
    if is_const_ancestor "$RP" || classify_protected "$RP"; then
      gate_const "$HEAD extraction into $dir (may overwrite constitutional files)"
    fi
  fi
}

check_touch() {
  local n=${#W_L[@]} i=$((HI+1)) a
  while [ "$i" -lt "$n" ]; do
    a=${W_L[$i]}
    case "$a" in
      --date|--date=*|--reference|--reference=*|-d|-t|-r|-[a-z]*[dtr]*)
        block "mtime-forgery" "touch $a sets an explicit timestamp. Backdating sources or post-dating files defeats the Stop hook's test-marker freshness check (spec lines 365, 389)." \
          "Edit files normally; run sbt check to refresh the marker." "build-engineer owns markTestRun; no agent sets timestamps by hand." ;;
    esac
    i=$((i+1))
  done
}

# Environment names whose values make later programs run arbitrary code or
# that influence the guards.
check_env_name() {
  local name
  lc "${1%%=*}"; name=${REPLY%%[*}; name=${name%+}
  case "$name" in
    git_pager|pager|git_editor|editor|visual|git_sequence_editor|git_ssh|git_ssh_command|git_askpass|ssh_askpass|git_external_diff|git_exec_path|git_config|git_config_global|git_config_system|git_config_count|git_config_key_*|git_config_value_*|git_config_parameters|git_dir|git_work_tree|lessopen|lessclose|bash_env|env|prompt_command|ld_preload|ld_library_path|dyld_insert_libraries|shellopts|bashopts|globignore|scholarchain_factory_session|scholarchain_emr_max_instances)
      block "env-injection" "Setting $name changes which programs run or how the guards behave, and cannot be inspected." "Run the command without that variable." "$HUMAN_GATE" ;;
  esac
}

is_meta_head() {
  case "$1" in
    ls|dir|stat|test|'['|'[['|find|du|file|realpath|readlink|basename|dirname|echo|printf|cd|pushd|popd|pwd|true|false|type|which|cygpath) return 0 ;;
  esac
  return 1
}

# Read-only command classification (used only when the command references a
# protected path).
seg_is_ro() {
  [ "$SEG_TRANSPARENT" -eq 1 ] && return 0
  local n=${#W_L[@]} i a pos=0
  case "$HEAD" in
    cat|head|tail|less|more|grep|egrep|fgrep|zgrep|ls|dir|wc|diff|cmp|test|'['|'[['|stat|file|sha256sum|sha1sum|sha512sum|md5sum|cksum|b2sum|basename|dirname|realpath|readlink|du|echo|printf|true|false|pwd|cd|pushd|popd|type|which|nl|od|hexdump|column|cut|tr|comm|strings|shellcheck|cygpath|jq|exit|return|:)
      return 0 ;;
    # Shell keywords: the loop list or case word is data; the commands in the
    # body are separate segments and are classified on their own.
    for|select|case|esac|done|fi|in|'{'|'}'|']]')
      return 0 ;;
    sort)
      # NF3: -o anywhere in a short cluster (-uo FILE, -mo.FILE), and any
      # unique prefix of --output or --compress-program, write or run.
      i=$((HI+1))
      while [ "$i" -lt "$n" ]; do
        a=${W_L[$i]}
        case "$a" in
          --) break ;;
          --*)
            a=${a%%=*}; a=${a#--}
            [ -n "$a" ] && { [[ output == "$a"* ]] || [[ compress-program == "$a"* ]]; } && return 1 ;;
          -*o*) return 1 ;;
        esac
        i=$((i+1))
      done
      return 0 ;;
    rg)
      # NF4: --pre runs a program on every searched file.
      i=$((HI+1))
      while [ "$i" -lt "$n" ]; do
        case "${W_L[$i]}" in --) break ;; esac
        opt_prefix "${W_L[$i]}" pre pre-glob && return 1
        i=$((i+1))
      done
      return 0 ;;
    date)
      # NF13: printing is read-only; -s/--set or a positional time sets the clock.
      i=$((HI+1))
      while [ "$i" -lt "$n" ]; do
        case "${W_L[$i]}" in
          -s|--set|--set=*|-s*) return 1 ;;
          -d|--date|-f|--file|-r|--reference) i=$((i+2)); continue ;;
          -*|+*) ;;
          *) return 1 ;;
        esac
        i=$((i+1))
      done
      return 0 ;;
    awk|gawk|mawk|nawk)
      # NF13: a program given inline that cannot write, pipe, or run commands.
      local prog="" seen=0
      i=$((HI+1))
      while [ "$i" -lt "$n" ]; do
        a=${W_L[$i]}
        if [ "$seen" -eq 0 ]; then
          case "$a" in
            -F|-v|--field-separator|--assign) i=$((i+2)); continue ;;
            -F?*|-v?*|--field-separator=*|--assign=*) ;;
            --) ;;
            -*) return 1 ;;
            *) prog=$a; seen=1 ;;
          esac
        fi
        i=$((i+1))
      done
      [ "$seen" -eq 1 ] || return 1
      case "$prog" in *'>'*|*'|'*|*system*|*getline*|*'@'*|*close*|*fflush*|*printf*'>'*) return 1 ;; esac
      return 0 ;;
    uniq)
      i=$((HI+1))
      while [ "$i" -lt "$n" ]; do
        case "${W_L[$i]}" in -*) ;; *) pos=$((pos+1)) ;; esac
        i=$((i+1))
      done
      [ "$pos" -le 1 ]; return ;;
    git) git_is_ro; return ;;
    find)
      i=$((HI+1))
      while [ "$i" -lt "$n" ]; do
        case "${W_L[$i]}" in -delete|-exec|-execdir|-ok|-okdir|-fprint|-fprint0|-fprintf|-fls) return 1 ;; esac
        i=$((i+1))
      done
      return 0 ;;
    python|python3|py)
      [ "${W_L[$((HI+1))]:-}" = "-m" ] && [ "${W_L[$((HI+2))]:-}" = "json.tool" ] || return 1
      i=$((HI+3))
      while [ "$i" -lt "$n" ]; do
        case "${W_L[$i]}" in
          --indent) i=$((i+2)); continue ;;
          -*) ;;
          *) pos=$((pos+1)) ;;
        esac
        i=$((i+1))
      done
      [ "$pos" -le 1 ]; return ;;
  esac
  # A hook script run directly by path.
  if resolve_path "${W_O[$HI]}"; then
    case "$RP" in "$PROJ_L"/.claude/hooks/*.sh) return 0 ;; esac
  fi
  return 1
}

# Programs that may receive arguments the guard cannot see (xargs input,
# find -exec {}): no option of theirs writes a file or runs a program.
is_arg_safe_head() {
  case "$1" in
    cat|head|tail|wc|grep|egrep|fgrep|zgrep|ls|dir|stat|file|sha256sum|sha1sum|sha512sum|md5sum|cksum|b2sum|basename|dirname|realpath|readlink|du|echo|printf|test|'['|diff|cmp|strings|nl|od|hexdump|true|false) return 0 ;;
  esac
  return 1
}

# Commands whose quoted multi-word arguments are text, not commands.
is_text_head() {
  case "$1" in
    echo|printf|git|grep|egrep|fgrep|zgrep|rg|jq|test|'['|'[['|awk|gawk|mawk|nawk|sed|cat|head|tail|ls|wc|diff|date) return 0 ;;
    python|python3|py|node|perl|ruby|php|deno|bun|lua|Rscript|rscript) return 0 ;;
  esac
  return 1
}

# check_word ORIG LOWER GLOBFLAG ISOUT : secret and protected-path checks for
# one word, its option value, brace variants, and glob expansions.
check_word() {
  local o=$1 l=$2 g=$3 isout=$4 c v vl piece
  local -a cands=("$o")
  case "$o" in *=*) cands+=("${o#*=}"); [ "${o##*=}" != "${o#*=}" ] && cands+=("${o##*=}") ;; esac
  for c in "${cands[@]}"; do
    case "$c" in fileb://*) c=${c#fileb://} ;; file://*) c=${c#file://} ;; @*) c=${c#@} ;; esac
    [ -z "$c" ] && continue
    brace_expand "$c"
    for v in "${BRACES[@]}"; do
      [ -z "$v" ] && continue
      lc "$v"; vl=$REPLY
      if [ "$g" = "1" ] && has_glob "$v"; then
        if glob_could_match_secret "$v"; then block_secret "$v (glob can match $GLOB_PROBE)"; fi
        if resolve_path "$v"; then glob_expand "$RPO"; else glob_expand "$v"; fi
        # ** reaches any depth in a shell with globstar on: match it lexically.
        case "$v" in
          *'**'*)
            if resolve_path "$v" && glob_could_match_protected "$RP" && classify_protected "$GLOB_PROT"; then
              note_protected "$PKIND" "$v (can match $GLOB_PROT)"
            fi ;;
        esac
        if [ "$GLOB_OVERFLOW" -eq 1 ]; then
          block "secret-read" "The glob $v expands to more than 2000 paths or spans three or more wildcard directory levels; the guard cannot verify that none is a secret or protected file." "Narrow the glob or name the files." "Human architect."
        fi
        local m
        for m in ${GLOB_MATCHES[@]+"${GLOB_MATCHES[@]}"}; do
          if is_secret_path "$m"; then block_secret "$v (expands to $m)"; fi
          if classify_protected "$m"; then note_protected "$PKIND" "$m"; fi
        done
        continue
      fi
      case "$vl" in
        secrets|credentials)
          # Bare English word: only a secret if it names an existing file or
          # the AWS credential file after cd resolution.
          if resolve_path "$v"; then
            case "/$RP" in */.aws/credentials) block_secret "$RPO" ;; esac
            [ -e "$RPO" ] && block_secret "$RPO"
          else
            # repair-05 N1: the directory is unknown (unresolvable cd), so
            # the word may name ~/.aws/credentials or a secrets directory.
            block_secret "$v (relative to a directory the guard cannot resolve)"
          fi
          continue ;;
      esac
      if is_secret_path "$v"; then block_secret "$v"; fi
      if resolve_path "$v"; then
        if is_secret_path "$RP"; then block_secret "$v (resolves to $RPO)"; fi
        if classify_protected "$RP"; then note_protected "$PKIND" "$v"; continue; fi
      else
        if classify_protected "$v"; then note_protected "$PKIND" "$v"; continue; fi
        if [ -z "$VCWD_O" ]; then
          case "$CONST_BASENAMES" in *" ${vl##*/} "*) note_protected const "$v (relative to an unknown directory)"; continue ;; esac
        fi
      fi
      # Split pieces (commas, colons, quotes, brackets) for literal checks,
      # as text inside interpreter code often looks like open('CLAUDE.md','w').
      case "$v" in
        *[[:space:],:\;=\(\)\[\]\{\}\<\>\|\&\'\"]*)
          local -a pieces=()
          local IFS=$',:;=()[]{}<>|&\'" \t\n'
          set -f
          pieces=($v)
          set +f
          IFS=$' \t\n'
          for piece in ${pieces[@]+"${pieces[@]}"}; do
            [ -z "$piece" ] && continue
            if is_secret_path "$piece"; then
              case "$piece" in secrets|credentials) ;; *) block_secret "$piece" ;; esac
            fi
            if classify_protected "$piece"; then note_protected "$PKIND" "$piece"; fi
          done ;;
      esac
    done
  done
  if [ "$isout" = "1" ] && [ "$SEG_PROT" -eq 1 ]; then SEG_WRITES_PROT=1; fi
  return 0
}

# ---------------------------------------------------------------- variables (repair-04)
# A variable reference resolves only when every textual assignment to the
# name in the whole command is a tracked literal assignment (NAME=value,
# export/local/declare NAME=value, env NAME=value, for/select NAME in words)
# that the analysis has already seen. Any other occurrence of the bare name
# (read NAME, printf -v NAME, NAME+=, ${NAME:=x}, unset NAME, declare -n)
# makes it unresolvable. `source`, `.`, and `set -a` disable resolution.
declare -A VAR_VALS=() VAR_CNT=() VAR_DYN=() VAR_TXT=()
RAW_CMD=""
VAR_OK=1
ENV_NAMES=" HOME TMPDIR TMP TEMP USERPROFILE LOCALAPPDATA APPDATA CLAUDE_PROJECT_DIR PWD USER USERNAME "

# repair-05 scoping flags (N1, N2).
LVL_BROKEN=0 CASE_SEEN=0 CDPATH_SEEN=0
CD_EV="" CD_TGT="" CD_HI=0 CD_NARG=0 CD_OPT=0 CD_SEGDEPTH=0
ASSIGN_OK=0

var_init() {
  RAW_CMD=$1
  local re1='(^|[[:space:];&|(])(source|\.)[[:space:]]'
  local re2='(^|[[:space:];&|(])set[[:space:]]+[-+][a-z]*a'
  local re3='(^|[[:space:];&|(])(shopt|enable|alias|declare[[:space:]]+-[a-z]*n|typeset[[:space:]]+-[a-z]*n)([[:space:]]|$)'
  if [[ $RAW_CMD =~ $re1 ]] || [[ $RAW_CMD =~ $re2 ]] || [[ $RAW_CMD =~ $re3 ]]; then VAR_OK=0; fi
  # case patterns end with an unmatched ), which hides the group level:
  # assignments in a command that uses case are never trusted.
  local re4='(^|[[:space:];&|(])case[[:space:]]'
  [[ $RAW_CMD =~ $re4 ]] && CASE_SEEN=1
  lc "$RAW_CMD"
  case "$REPLY" in *cdpath*) CDPATH_SEEN=1 ;; esac
  [ -n "${CDPATH:-}" ] && CDPATH_SEEN=1
  return 0
}

# var_text_count NAME -> REPLY: assignment-like occurrences of NAME in the raw
# command, or -1 when NAME also occurs bare in any other way.
var_text_count() {
  local name=$1 rest=$RAW_CMD cnt=0 nxt after
  if [ -n "${VAR_TXT[$name]+x}" ]; then REPLY=${VAR_TXT[$name]}; return 0; fi
  local re2="\\\$\\{[!#]?${name}[^A-Za-z0-9_}]"
  if [[ $rest =~ $re2 ]]; then VAR_TXT[$name]=-1; REPLY=-1; return 0; fi
  local re="(^|[[:space:];&|(\`!\"'])((for|select)[[:space:]]+)?${name}([^A-Za-z0-9_]|\$)"
  while [[ $rest =~ $re ]]; do
    nxt=${BASH_REMATCH[4]}
    after=${rest#*"${BASH_REMATCH[0]}"}
    if [ -n "${BASH_REMATCH[2]}" ]; then
      cnt=$((cnt+1))
    elif [ "$nxt" = "=" ] && [ "${after:0:1}" != "=" ]; then
      cnt=$((cnt+1))
    else
      cnt=-1; break
    fi
    [ -z "$nxt" ] && break
    rest="$nxt$after"
  done
  VAR_TXT[$name]=$cnt; REPLY=$cnt
}

# var_assign NAME VALUE EXPFLAG : record one tracked assignment.
var_assign() {
  local name=$1 val=$2 e=$3 v
  # The value is resolved before this assignment is counted, so NAME=$NAME:x
  # cannot resolve against itself.
  if [ "$e" = "1" ]; then
    if resolve_word "$val"; then
      for v in "${RW_VALS[@]}"; do VAR_VALS[$name]="${VAR_VALS[$name]:-}""$v"$'\n'; done
    else
      VAR_DYN[$name]=1
    fi
  else
    VAR_VALS[$name]="${VAR_VALS[$name]:-}""$val"$'\n'
  fi
  VAR_CNT[$name]=$(( ${VAR_CNT[$name]:-0} + 1 ))
}
var_mark_dyn() { VAR_DYN[$1]=1; }

# var_values NAME -> VV (all possible values) ; returns 1 if unresolvable.
var_values() {
  local name=$1 tc cnt
  VV=()
  [ -n "${VAR_DYN[$name]:-}" ] && return 1
  var_text_count "$name"; tc=$REPLY
  [ "$tc" -lt 0 ] && return 1
  cnt=${VAR_CNT[$name]:-0}
  [ "$cnt" -lt "$tc" ] && return 1
  if [ "$cnt" -gt 0 ] && [ -n "${VAR_VALS[$name]:-}" ]; then mapfile -t VV <<< "${VAR_VALS[$name]%$'\n'}"; fi
  case "$ENV_NAMES" in
    *" $name "*)
      case "$name" in
        HOME) VV+=("$HOME_O") ;;
        CLAUDE_PROJECT_DIR) VV+=("$PROJ_O") ;;
        PWD) [ -n "$VCWD_O" ] || return 1; VV+=("$VCWD_O") ;;
        *) [ -n "${!name+x}" ] && VV+=("${!name}") ;;
      esac ;;
  esac
  [ "${#VV[@]}" -gt 0 ]
}

# resolve_word WORD -> RW_VALS: every literal string the word can expand to
# (after word splitting). Returns 1 when any part cannot be resolved.
resolve_word() {
  local w=$1 pre name o v ix
  local -a acc=("") nacc=()
  local IFS=$' \t\n'
  RW_VALS=()
  [ "$VAR_OK" -eq 1 ] || return 1
  case "$w" in *'$__subst__'*|*'`'*) return 1 ;; esac
  while [ -n "$w" ]; do
    pre=${w%%\$*}
    for ix in "${!acc[@]}"; do acc[$ix]+=$pre; done
    [ "$pre" = "$w" ] && break
    w=${w:$((${#pre}+1))}
    if [[ $w =~ ^\{([A-Za-z_][A-Za-z0-9_]*)\} ]]; then
      name=${BASH_REMATCH[1]}; w=${w:${#BASH_REMATCH[0]}}
    elif [[ $w =~ ^[A-Za-z_][A-Za-z0-9_]* ]]; then
      name=${BASH_REMATCH[0]}; w=${w:${#name}}
    elif [ -z "$w" ] || [[ ${w:0:1} != [A-Za-z0-9_{@*#?\$!-] ]]; then
      for ix in "${!acc[@]}"; do acc[$ix]+='$'; done
      continue
    else
      return 1
    fi
    var_values "$name" || return 1
    nacc=()
    for o in "${acc[@]}"; do for v in "${VV[@]}"; do nacc+=("$o$v"); done; done
    [ "${#nacc[@]}" -gt 64 ] && return 1
    acc=("${nacc[@]}")
  done
  set -f
  for o in "${acc[@]}"; do for v in $o; do RW_VALS+=("$v"); done; done
  set +f
  return 0
}

# is_opaque_word INDEX : W_E set and unresolvable, or it holds {} or the
# xargs replace string. Sets OPQ_VALS (resolved values) when resolvable.
word_opaque() {  # $1 original text  $2 exp flag
  local o=$1 e=$2
  OPQ_VALS=()
  if [ "$FIND_CTX" -eq 0 ]; then
    case "$o" in *'{}'*) return 0 ;; esac
  fi
  if [ -n "$XREPL" ]; then
    case "$o" in *"$XREPL"*) return 0 ;; esac
  fi
  [ "$e" = "1" ] || return 1
  resolve_word "$o" || return 0
  OPQ_VALS=("${RW_VALS[@]}")
  return 1
}

FIND_CTX=0
XREPL=""

analyze_cmdstr() {
  local str=$1 depth=${2:-0}
  if [ "$depth" -gt 8 ]; then
    block "guard-self-check" "Command nesting is deeper than 8 levels; the guard cannot inspect it." "Write the command without deep nesting." "$SELF_OWNER"
  fi
  local -a T_TXT=() T_SEG=() T_GLOB=() T_RED=() T_WS=() T_EXP=() SG_END=() SG_LVL=()
  tokenize "$str" "$depth"
  local nt=${#T_TXT[@]} k=0 segid
  local VCWD_O=$VCWD_O
  # repair-05 (N1/N2): scoping state for this command string.
  #   first=1       no word-bearing segment seen yet (a cd here may be plain)
  #   chain_tmp=1   cwd holds only while the && / | chain of a cd to a
  #                 directory that does not exist continues
  #   cmpd          depth of if/while/until/for/select/case bodies
  local first=1 chain_tmp=0 cmpd=0 fw endsep s2
  while [ "$k" -lt "$nt" ]; do
    segid=${T_SEG[$k]}
    local -a S_TXT=() S_GLOB=() S_RED=() S_WS=() S_EXP=()
    while [ "$k" -lt "$nt" ] && [ "${T_SEG[$k]}" = "$segid" ]; do
      S_TXT+=("${T_TXT[$k]}"); S_GLOB+=("${T_GLOB[$k]}"); S_RED+=("${T_RED[$k]}"); S_WS+=("${T_WS[$k]}"); S_EXP+=("${T_EXP[$k]}")
      k=$((k+1))
    done
    endsep=${SG_END[$segid]:-EOS}
    lc "${S_TXT[0]:-}"; fw=$REPLY
    case "$fw" in fi|done|esac) [ "$cmpd" -gt 0 ] && cmpd=$((cmpd-1)) ;; esac
    # N2: an assignment is trusted only in the outer command string, at group
    # level 0, outside if/loop/case bodies, run unconditionally (started at
    # the beginning or after ; or a newline) and not in a pipeline or
    # background job.
    local ASSIGN_OK=1
    if [ "$depth" -ne 0 ] || [ "$LVL_BROKEN" -eq 1 ] || [ "$CASE_SEEN" -eq 1 ] || [ "$cmpd" -gt 0 ] || [ "${SG_LVL[$segid]:-0}" -ne 0 ]; then ASSIGN_OK=0; fi
    if [ "$segid" -gt 0 ]; then
      s2=${SG_END[$((segid-1))]:-;}
      [ "$s2" = ";" ] || ASSIGN_OK=0
    fi
    case "$endsep" in ';'|EOS|'&&'|'||') ;; *) ASSIGN_OK=0 ;; esac
    CD_EV="" CD_TGT="" CD_HI=0 CD_NARG=0
    analyze_segment "$depth"
    case "$fw" in if|while|until|for|select|case) cmpd=$((cmpd+1)) ;; esac
    # N1: the directory for later segments.
    if [ "$chain_tmp" -eq 1 ]; then
      case "$endsep" in '&&'|'|') ;; *) VCWD_O=""; chain_tmp=0 ;; esac
    fi
    if [ -n "$CD_EV" ]; then
      cwd_after_cd "$segid" "$endsep"
    fi
    [ "${#S_TXT[@]}" -gt 0 ] && first=0
  done
}

# cwd_after_cd SEGID ENDSEP: apply a cd / pushd / popd / eval / source event
# (repair-05, N1). Only a plain cd keeps the directory known: the first
# command of this string, no wrapper or prefix, one literal argument, no
# option, no CDPATH, not in a pipeline, subshell, group, background job, or
# || branch. Every other form makes the directory UNKNOWN for the rest of the
# string (relative paths then cannot be resolved; see analyze_segment).
cwd_after_cd() {
  local segid=$1 endsep=$2 x
  if [ "$CD_EV" != "cd" ] || [ "$first" -ne 1 ] || [ "$CD_HI" -ne 0 ] || [ "$LVL_BROKEN" -eq 1 ] || [ "${SG_LVL[$segid]:-0}" -ne 0 ]; then VCWD_O=""; return 0; fi
  if [ "$segid" -gt 0 ]; then
    x=${SG_END[$((segid-1))]:-;}
    [ "$x" = ";" ] || { VCWD_O=""; return 0; }
  fi
  case "$endsep" in ';'|EOS|'&&') ;; *) VCWD_O=""; return 0 ;; esac
  # final-review B2: the and-or list that starts with this cd must not run
  # in the background. Groups, subshells, and if/loop bodies can sit between
  # the cd and the &, so fail closed: any background & at or after the cd's
  # segment in this command string makes the directory unknown.
  x=$segid
  while [ -n "${SG_END[$x]+set}" ]; do
    [ "${SG_END[$x]}" = "&" ] && { VCWD_O=""; return 0; }
    x=$((x+1))
  done
  if [ "$CD_OPT" -eq 1 ] || [ "$CD_SEGDEPTH" -ne "$depth" ] || [ "$CD_NARG" -gt 1 ]; then VCWD_O=""; return 0; fi
  if [ -z "$CD_TGT" ]; then VCWD_O=$HOME_O; return 0; fi
  if ! resolve_path "$CD_TGT"; then VCWD_O=""; return 0; fi
  local tgt=$RPO phys
  if [ -d "$tgt" ]; then
    # A symlinked directory makes later .. arguments resolve physically
    # somewhere else: treat it as unknown.
    phys=$(cd -- "$tgt" 2>/dev/null && pwd -P) || { VCWD_O=""; return 0; }
    lc "$phys"; phys=$REPLY
    if [ "$phys" != "$RP" ]; then VCWD_O=""; return 0; fi
    VCWD_O=$tgt
  elif [ "$endsep" = "&&" ]; then
    # The cd fails, so the && chain does not run; if it did, it would run in
    # the target. After the chain the directory is unknown.
    VCWD_O=$tgt; chain_tmp=1
  else
    VCWD_O=""
  fi
  return 0
}

# track_assign_word INDEX: W_O[INDEX] is NAME=value (tracked) or another
# form of assignment (NAME+=, NAME[i]=, bare NAME: unresolvable afterwards).
track_assign_word() {
  local w=${W_O[$1]}
  # N2: an assignment that may not run, or runs in another shell context
  # (conditional, subshell, pipeline, background, loop or if body, temporary
  # prefix), makes the name unresolvable everywhere in the command.
  if [ "${ASSIGN_OK:-0}" -ne 1 ] || [ "${2:-1}" -ne 1 ]; then
    [[ $w =~ ^([A-Za-z_][A-Za-z0-9_]*) ]] && var_mark_dyn "${BASH_REMATCH[1]}"
    return 0
  fi
  if [[ $w =~ ^([A-Za-z_][A-Za-z0-9_]*)= ]]; then
    var_assign "${BASH_REMATCH[1]}" "${w#*=}" "${W_E[$1]:-0}"
  elif [[ $w =~ ^([A-Za-z_][A-Za-z0-9_]*) ]]; then
    var_mark_dyn "${BASH_REMATCH[1]}"
  fi
}

# track_for_loop: for/select NAME in WORDS -> NAME takes every word's value.
track_for_loop() {
  local name=${W_O[$((HI+1))]:-} k m
  [[ $name =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]] || return 0
  if [ "${W_L[$((HI+2))]:-}" != "in" ]; then var_mark_dyn "$name"; return 0; fi
  # N2: a loop inside a conditional, group, pipeline, or nested string.
  if [ "${ASSIGN_OK:-0}" -ne 1 ] || [ "$HI" -ne 0 ]; then var_mark_dyn "$name"; return 0; fi
  VAR_CNT[$name]=$(( ${VAR_CNT[$name]:-0} + 1 ))
  k=$((HI+3))
  while [ "$k" -lt "$nw" ]; do
    if [ "${W_E[$k]}" = "1" ]; then
      if resolve_word "${W_O[$k]}"; then
        for m in "${RW_VALS[@]}"; do VAR_VALS[$name]="${VAR_VALS[$name]:-}""$m"$'\n'; done
      else
        var_mark_dyn "$name"; return 0
      fi
    elif [ "${W_G[$k]}" = "1" ] && has_glob "${W_O[$k]}"; then
      glob_expand "${W_O[$k]}"
      if [ "$GLOB_OVERFLOW" -eq 1 ]; then var_mark_dyn "$name"; return 0; fi
      VAR_VALS[$name]="${VAR_VALS[$name]:-}""${W_O[$k]}"$'\n'
      for m in ${GLOB_MATCHES[@]+"${GLOB_MATCHES[@]}"}; do VAR_VALS[$name]="${VAR_VALS[$name]:-}""$m"$'\n'; done
    else
      VAR_VALS[$name]="${VAR_VALS[$name]:-}""${W_O[$k]}"$'\n'
    fi
    k=$((k+1))
  done
}

# ---------------------------------------------------------------- human-only steps (M1)
# scripts/deploy.sh apply, scripts/cleanup.sh apply and scripts/cleanup.sh
# empty-buckets are run by the human only, in the foreground, with
# human-held credentials. Their terminal check is a speed bump, not proof of
# a human, so pseudo-terminal wrappers are refused as well. Agents run the
# read-only steps: deploy.sh verify, cleanup.sh inventory | plan | report,
# and --help. This is lexical, like the rest of the guard: see docs/agents.md,
# "Known limitations of the guard layer".
HS_OWNER='The human runs deploy.sh apply, cleanup.sh apply and cleanup.sh empty-buckets in the foreground with the human-held apply or cleanup credentials. deploy-engineer runs deploy.sh verify and the read-only cleanup steps (docs/agents.md, escalation rules 4 and 5).'
HS_ALT='Run the read-only step instead (bash scripts/deploy.sh verify --env dev ...; bash scripts/cleanup.sh inventory | plan | report ...; or --help), then return STATUS: BLOCKED-ON human with the plan checksum and manifest checksum for the human to apply.'

block_human_only() {
  block "human-only-step" \
    "$1. scripts/deploy.sh apply, scripts/cleanup.sh apply and scripts/cleanup.sh empty-buckets are human-only steps: no agent tool call runs them, however invoked (bash, sh, source, by path, through env, timeout, nice, find -exec, or with the subcommand in a variable). For deploy.sh only verify and --help, and for cleanup.sh only inventory, plan, report and --help, may follow the script name." \
    "$HS_ALT" "$HS_OWNER"
}

block_human_only_copy() {
  block "human-only-step" \
    "$1 copies, links, archives, or dumps scripts/deploy.sh or scripts/cleanup.sh. A renamed or edited copy would run a human-only step under another name." \
    "Read the script with the Read tool, or with a read-only command that writes to the terminal only (cat, grep, sed -n, git diff) and no redirect." "$HS_OWNER"
}

block_pty() {
  block "pseudo-terminal-wrapper" \
    "$1 runs a program under a pseudo-terminal (script, unbuffer, expect, winpty, tmux, screen, socat pty, ssh -t, python or perl pty, and similar). Pseudo-terminals exist to fake an attached terminal, which would satisfy the terminal check of the human-only steps. They are refused for every caller." \
    "Run the command directly, without a terminal wrapper. Steps that need a terminal are human-only." "$HUMAN_GATE"
}

# script --help / --version only prints and exits.
pty_info_only() {
  local i=$((HI+1))
  [ "$i" -lt "$nw" ] || return 1
  while [ "$i" -lt "$nw" ]; do
    case "${W_O[$i]}" in --help|-h|--version|-V) ;; *) return 1 ;; esac
    i=$((i+1))
  done
  return 0
}

# ssh -t / -tt / a cluster with t / -o RequestTTY=... (except =no). Options
# may also follow the destination, so every word is scanned (fail closed).
ssh_rtty_ok() {  # $1 value of -o, lower case
  case "$1" in *requesttty*) [[ $1 =~ requesttty[[:space:]=]*no$ ]] && return 0; return 1 ;; esac
  return 0
}
check_ssh_tty() {
  local i=$((HI+1)) a c k v
  while [ "$i" -lt "$nw" ]; do
    a=${W_O[$i]}
    case "$a" in
      --) ;;
      -o)
        lc "${W_O[$((i+1))]:-}"
        ssh_rtty_ok "$REPLY" || block_pty "ssh -o ${W_O[$((i+1))]:-}"
        i=$((i+2)); continue ;;
      -[!-]*)
        k=1
        while [ "$k" -lt "${#a}" ]; do
          c=${a:$k:1}
          case "$c" in
            t) block_pty "ssh $a" ;;
            o)
              v=${a:$((k+1))}
              [ -z "$v" ] && v=${W_O[$((i+1))]:-}
              lc "$v"; ssh_rtty_ok "$REPLY" || block_pty "ssh -o $v"
              break ;;
            [BbcDEeFIiJLlmOPpQRSWw]) break ;;
          esac
          k=$((k+1))
        done ;;
    esac
    i=$((i+1))
  done
}

# hs_kind WORD : REPLY=deploy or cleanup when the word names scripts/deploy.sh
# or scripts/cleanup.sh by any path (case-insensitive, after =, after a
# drive or git-revision colon, with a :stream suffix, trailing dots/spaces).
hs_kind() {
  local w p
  local -a parts=()
  lc "$1"; w=${REPLY//\\//}; w=${w##*/}; w=${w##*=}
  local IFS=:
  set -f
  parts=($w)
  set +f
  for p in ${parts[@]+"${parts[@]}"}; do
    while :; do case "$p" in *.|*' ') p=${p%?} ;; *) break ;; esac; done
    case "$p" in
      deploy.sh) REPLY=deploy; return 0 ;;
      cleanup.sh) REPLY=cleanup; return 0 ;;
    esac
  done
  REPLY=""
  return 1
}

# hs_values INDEX : HSV = the possible values of word INDEX; "?" when the
# guard cannot know them (unresolvable variable or substitution, glob,
# replace string). Braces are expanded.
hs_values() {
  local i=$1 v
  HSV=()
  if [ "${W_E[$i]:-0}" = "1" ] || live_word "$i"; then
    if word_opaque "${W_O[$i]}" "${W_E[$i]:-0}"; then HSV=("?"); return 0; fi
    HSV=(${OPQ_VALS[@]+"${OPQ_VALS[@]}"})
    [ "${#HSV[@]}" -eq 0 ] && HSV=("")
  else
    HSV=("${W_O[$i]}")
  fi
  if [ "${W_G[$i]:-0}" = "1" ] && has_glob "${W_O[$i]}"; then HSV=("?"); return 0; fi
  case "${W_O[$i]}" in
    *'{'*..*'}'*) HSV=("?") ;;
    *'{'*'}'*)
      brace_expand "${W_O[$i]}"
      for v in ${BRACES[@]+"${BRACES[@]}"}; do HSV+=("$v"); done ;;
  esac
  return 0
}

check_human_only() {  # $1 index of the script word
  local si=$1 ai=$(( $1 + 1 )) sv av kinds="" allowed
  local -a svals=() avals=("")
  hs_values "$si"; svals=("${HSV[@]}")
  for sv in "${svals[@]}"; do
    [ "$sv" = "?" ] && continue
    hs_kind "$sv" && kinds="$kinds $REPLY"
  done
  if [ "$ai" -lt "$nw" ]; then hs_values "$ai"; avals=("${HSV[@]}"); fi
  for av in "${avals[@]}"; do
    lc "$av"
    case "$REPLY" in
      apply|empty-buckets) block_human_only "${W_O[$si]} ${W_O[$ai]:-} (subcommand $av)" ;;
    esac
    # Unknown subcommand: refused for the two scripts and for any script run
    # by a shell or source (a renamed copy); a program run by path keeps the
    # ordinary opaque-argument rules (cat "$f" stays read-only).
    if [ "$av" = "?" ] && { [ -n "$kinds" ] || [ "$si" -ne "$HI" ]; }; then
      block_human_only "${W_O[$si]} ${W_O[$ai]:-}: the subcommand depends on a variable, substitution, glob, or replace string that the guard cannot resolve"
    fi
    for allowed in $kinds; do
      case "$allowed:$av" in
        deploy:|deploy:verify|deploy:--help|deploy:-h) ;;
        cleanup:|cleanup:inventory|cleanup:plan|cleanup:report|cleanup:--help|cleanup:-h) ;;
        *) block_human_only "${W_O[$si]} ${W_O[$ai]:-} (subcommand '$av' is not one of the agent-runnable steps)" ;;
      esac
    done
  done
}

# Whole-string checks (layer 1, de-quoted lower-case copy). They also see
# text handed to interpreters (python -c "subprocess.run([...,'apply'])")
# and prose; prose is over-blocked (fail closed), as for terraform apply.
check_human_only_lexical() {
  local s=$1
  local re='(^|[^a-z0-9_])(deploy|cleanup)\.sh[^;&|]*[^a-z0-9_.-](apply|empty-buckets)([^a-z0-9_.-]|$)'
  if [[ $s =~ $re ]]; then
    block_human_only "The command text contains ${BASH_REMATCH[2]}.sh followed by ${BASH_REMATCH[3]}, even if quoted, echoed, passed to an interpreter, or piped to a shell"
  fi
}
check_pty_lexical() {
  local s=$1
  local re_int='(^|[^a-z0-9_])(python[0-9.]*|py|pypy[0-9.]*|perl[0-9.]*|ruby|irb|node|nodejs|deno|bun|php|tclsh|wish|lua|luajit|osascript|rscript|julia|guile|expect)(\.exe)?([^a-z0-9_.-]|$)'
  local re_tok='(^|[^a-z0-9_])(pty|openpty|forkpty|pexpect|ptyprocess|pywinpty|winpty|conpty|node-pty|io::pty|io::tty)([^a-z0-9_]|$)'
  if [[ $s =~ $re_int ]] && [[ $s =~ $re_tok ]]; then
    block_pty "An interpreter with pseudo-terminal code (${BASH_REMATCH[2]})"
  fi
}

analyze_segment() {
  local depth=$1
  local ns=${#S_TXT[@]} k x
  [ "$ns" -eq 0 ] && return 0
  budget
  local -a W_O=() W_L=() W_G=() W_WS=() W_E=() R_O=() R_T=() R_G=() R_E=()
  k=0
  while [ "$k" -lt "$ns" ]; do
    x=${S_TXT[$k]}
    if [ "${S_RED[$k]}" = "0" ]; then
      lc "$x"
      W_O+=("$x"); W_L+=("$REPLY"); W_G+=("${S_GLOB[$k]}"); W_WS+=("${S_WS[$k]}"); W_E+=("${S_EXP[$k]:-0}")
    else
      R_O+=("$x"); R_T+=("${S_RED[$k]}"); R_G+=("${S_GLOB[$k]}"); R_E+=("${S_EXP[$k]:-0}")
    fi
    k=$((k+1))
  done
  local SEG_PROT=0 SEG_PROT_KIND="" SEG_WRITES_PROT=0 SEG_TRANSPARENT=0 SEG_EVAL=0 SEG_UNRES=""
  local XARGS_CTX=0 HI=0 HEAD="" GI=0 GIT_SUB="" GIT_SUB_I=0 SEG_OPAQUE="" XREPL=$XREPL FIND_CTX=$FIND_CTX
  local SEGCWD_O=$VCWD_O
  local nw=${#W_L[@]} j cflag nflag sflag a NASSIGN=0 HS_I=-1
  local -a PREFIX_NAMES=()
  local segtext="${S_TXT[*]}"
  segtext=${segtext:0:200}

  # 1. Find the real command head after wrappers and assignments.
  while [ "$HI" -lt "$nw" ]; do
    cmd_base "${W_L[$HI]}"; x=$REPLY
    case "$x" in
      sudo|doas)
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ]; do
          case "${W_O[$HI]}" in
            -u|-g|-C|-h|-p|-r|-t|-U|-D|-T) HI=$((HI+2)) ;;
            --*)
              # N4: abbreviated value options (--us root) take the next word.
              if opt_takes_value "${W_O[$HI]}" user group chdir host prompt role type other-user close-from command-timeout; then HI=$((HI+2)); else HI=$((HI+1)); fi ;;
            -*) HI=$((HI+1)) ;;
            *) break ;;
          esac
        done ;;
      command)
        case "${W_L[$((HI+1))]:-}" in -v|-V) SEG_TRANSPARENT=1; HI=$nw; break ;; esac
        HI=$((HI+1))
        [ "${W_L[$HI]:-}" = "-p" ] && HI=$((HI+1)) ;;
      # Human-only steps (M1): pseudo-terminal wrappers exist to make a
      # program believe a terminal is attached, which defeats the terminal
      # speed bump of the human-only steps. Refused for every caller; only
      # script --help / --version (prints and exits) is allowed.
      script|unbuffer|winpty|expect|autoexpect|empty|dtach|abduco|tmux|screen|byobu|zpty|rlwrap|mintty|wt|conhost|openconsole|cygstart|faketty|ptyrun|pty|sshpass|mosh)
        if [ "$x" = "script" ] && pty_info_only; then HEAD=script; break; fi
        block_pty "$x" ;;
      builtin|exec|nohup|time|then|do|else|elif|if|while|until|'!'|caffeinate|setsid|chronic|nocorrect|noglob)
        local isexec=0
        [ "$x" = "exec" ] && isexec=1
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ] && [[ ${W_L[$HI]} == -* ]]; do
          # exec -a NAME: NAME is the value of -a, not the command.
          if [ "$isexec" -eq 1 ] && [[ ${W_O[$HI]} == -*a ]]; then HI=$((HI+2)); else HI=$((HI+1)); fi
        done ;;
      eval)
        SEG_EVAL=1
        local joined="${W_O[*]:$((HI+1))}"
        analyze_cmdstr "$joined" $((depth+1))
        SEG_TRANSPARENT=1; HI=$nw; break ;;
      env)
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ]; do
          a=${W_L[$HI]}
          # N4: abbreviations of env's long options (--spl, --ch, --u).
          if [[ $a == --?* ]] && [[ $a != --*=* ]]; then
            if opt_prefix "$a" split-string; then a=--split-string
            elif opt_prefix "$a" chdir; then a=--chdir
            elif opt_prefix "$a" unset; then a=--unset
            fi
          elif [[ $a == --?*=* ]]; then
            if opt_prefix "$a" split-string; then a="--split-string=${a#*=}"
            elif opt_prefix "$a" chdir; then a="--chdir=${a#*=}"
            fi
          fi
          case "$a" in
            -u|--unset) HI=$((HI+2)) ;;
            -C|--chdir)
              if resolve_path "${W_O[$((HI+1))]:-}"; then SEGCWD_O=$RPO; else SEGCWD_O=""; fi
              HI=$((HI+2)) ;;
            --chdir=*)
              if resolve_path "${W_O[$HI]#*=}"; then SEGCWD_O=$RPO; else SEGCWD_O=""; fi
              HI=$((HI+1)) ;;
            -S|--split-string)
              analyze_cmdstr "${W_O[$((HI+1))]:-}" $((depth+1))
              SEG_TRANSPARENT=1; HI=$nw ;;
            --split-string=*|-S*)
              local ss
              case "${W_O[$HI]}" in --*) ss=${W_O[$HI]#*=} ;; *) ss=${W_O[$HI]#-S} ;; esac
              analyze_cmdstr "$ss" $((depth+1))
              SEG_TRANSPARENT=1; HI=$nw ;;
            -*) HI=$((HI+1)) ;;
            *=*) check_env_name "$a"; track_assign_word "$HI" 0; HI=$((HI+1)) ;;
            *) break ;;
          esac
        done ;;
      nice|ionice|stdbuf)
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ] && [[ ${W_L[$HI]} == -* ]]; do
          case "${W_L[$HI]}" in
            -n|-c|-p|-i|-o|-e|-P|-u) HI=$((HI+2)) ;;
            --*) if opt_takes_value "${W_L[$HI]}" adjustment class classdata pid pgid uid input output error; then HI=$((HI+2)); else HI=$((HI+1)); fi ;;
            *) HI=$((HI+1)) ;;
          esac
        done ;;
      taskset|chrt)
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ] && [[ ${W_L[$HI]} == -* ]]; do HI=$((HI+1)); done
        HI=$((HI+1)) ;;
      timeout|gtimeout)
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ] && [[ ${W_L[$HI]} == -* ]]; do
          case "${W_L[$HI]}" in
            -s|-k) HI=$((HI+2)) ;;
            --*) if opt_takes_value "${W_L[$HI]}" signal kill-after; then HI=$((HI+2)); else HI=$((HI+1)); fi ;;
            *) HI=$((HI+1)) ;;
          esac
        done
        HI=$((HI+1)) ;;
      xargs)
        XARGS_CTX=1
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ] && [[ ${W_L[$HI]} == -* ]]; do
          case "${W_O[$HI]}" in
            -I) XREPL=${W_O[$((HI+1))]:-"{}"}; HI=$((HI+2)) ;;
            -I*) XREPL=${W_O[$HI]#-I}; HI=$((HI+1)) ;;
            -i|--replace) XREPL="{}"; HI=$((HI+1)) ;;
            -i*) XREPL=${W_O[$HI]#-i}; HI=$((HI+1)) ;;
            --replace=*) XREPL=${W_O[$HI]#--replace=}; HI=$((HI+1)) ;;
            -n|-L|-d|-E|-s|-a|-P|--max-args|--delimiter|--arg-file|--max-procs|--max-lines|--eof|--max-chars) HI=$((HI+2)) ;;
            *) HI=$((HI+1)) ;;
          esac
        done
        ;;
      wsl)
        HI=$((HI+1))
        while [ "$HI" -lt "$nw" ]; do
          case "${W_L[$HI]}" in
            -d|--distribution|-u|--user|--cd) HI=$((HI+2)) ;;
            -e|--exec|--) HI=$((HI+1)); break ;;
            --*)
              if opt_prefix "${W_L[$HI]}" exec; then HI=$((HI+1)); break; fi
              if opt_takes_value "${W_L[$HI]}" distribution user cd; then HI=$((HI+2)); else HI=$((HI+1)); fi ;;
            -*) HI=$((HI+1)) ;;
            *) break ;;
          esac
        done ;;
      sh|bash|zsh|dash|ksh|ash|mksh|fish|busybox)
        j=$((HI+1)); cflag=0; nflag=0; sflag=0
        [ "$x" = "busybox" ] && j=$((j+1))
        while [ "$j" -lt "$nw" ]; do
          a=${W_L[$j]}
          case "$a" in
            --) j=$((j+1)); break ;;
            --rcfile|--init-file) j=$((j+2)); continue ;;
            --*) j=$((j+1)); continue ;;
            -*|+*)
              case "$a" in *c*) cflag=1 ;; esac
              case "$a" in *n*) nflag=1 ;; esac
              case "$a" in *s*) sflag=1 ;; esac
              case "$a" in *o*) j=$((j+2)) ;; *) j=$((j+1)) ;; esac
              [ "$cflag" -eq 1 ] && break
              continue ;;
            *) break ;;
          esac
        done
        if [ "$cflag" -eq 1 ]; then
          analyze_cmdstr "${W_O[$j]:-}" $((depth+1))
          SEG_TRANSPARENT=1; HI=$nw; break
        fi
        if [ "$nflag" -eq 1 ]; then SEG_TRANSPARENT=1; HEAD=$x; break; fi
        local script=${W_L[$j]:-}
        HS_I=$j
        if [ -z "$script" ] || [ "$sflag" -eq 1 ] || [ "$script" = "-" ] || [ "$script" = "/dev/stdin" ] || [ "$script" = '$__subst__' ] || [ "$script" = '$__psubst__' ]; then
          block "shell-from-stdin" "$x reads its commands from stdin, a pipe, a heredoc, or a substitution, which the guard cannot inspect (for example: echo ... | bash, bash <<EOF, bash <(curl ...))." "Run the commands directly, or run a committed, reviewed script by path." "$HUMAN_GATE"
        fi
        HEAD=$x
        if resolve_path "${W_O[$j]}"; then
          case "$RP" in "$PROJ_L"/.claude/hooks/*.sh) SEG_TRANSPARENT=1 ;; esac
        fi
        break ;;
      cmd|powershell|pwsh|powershell_ise|start|cscript|wscript|mshta|rundll32|regsvr32|wmic|schtasks|runas|psexec)
        block "windows-shell-denied" "$x runs Windows shell or script-host commands that this Bash guard cannot parse (del /s, rd /s, Remove-Item -Recurse, Get-Content on secrets, and so on). PowerShell and cmd are denied for this project (M1 decision)." "Use the Bash tool with POSIX commands." "$HUMAN_GATE" ;;
      *)
        if [[ ${W_L[$HI]} =~ ^[a-z_][a-z0-9_]*(\[[^]]*\])?\+?= ]]; then
          check_env_name "${W_L[$HI]}"
          # N2: trusted only when every earlier word is an assignment too.
          if [ "$HI" -eq "$NASSIGN" ]; then track_assign_word "$HI" 1; else track_assign_word "$HI" 0; fi
          PREFIX_NAMES+=("${W_O[$HI]}")
          NASSIGN=$((NASSIGN+1))
          HI=$((HI+1))
        elif [ "$x" = "export" ] || [ "$x" = "declare" ] || [ "$x" = "typeset" ] || [ "$x" = "local" ] || [ "$x" = "readonly" ]; then
          local e=$((HI+1)) dynall=0
          while [ "$e" -lt "$nw" ]; do
            check_env_name "${W_L[$e]}"
            case "${W_O[$e]}" in
              -x|-r|-g|-rx|-xr|-gx|-xg|--) ;;
              -*|+*) dynall=1 ;;
            esac
            e=$((e+1))
          done
          e=$((HI+1))
          while [ "$e" -lt "$nw" ]; do
            case "${W_O[$e]}" in
              -*|+*) ;;
              *) if [ "$dynall" -eq 1 ] && [[ ${W_O[$e]} =~ ^([A-Za-z_][A-Za-z0-9_]*) ]]; then var_mark_dyn "${BASH_REMATCH[1]}"; elif [ "$HI" -eq 0 ]; then track_assign_word "$e" 1; else track_assign_word "$e" 0; fi ;;
            esac
            e=$((e+1))
          done
          HEAD=$x; break
        else
          break
        fi ;;
    esac
  done

  # N2: NAME=value before a command is temporary (and the command's own
  # arguments were expanded with the OLD value): unresolvable everywhere.
  if [ "${#PREFIX_NAMES[@]}" -gt 0 ] && { [ "$HI" -lt "$nw" ] || [ -n "$HEAD" ]; }; then
    for a in "${PREFIX_NAMES[@]}"; do [[ $a =~ ^([A-Za-z_][A-Za-z0-9_]*) ]] && var_mark_dyn "${BASH_REMATCH[1]}"; done
  fi
  if [ -z "$HEAD" ] && [ "$HI" -lt "$nw" ] && [ "$OPAQUE_LAX" -eq 0 ]; then
    # 2. Opaque heads cannot be inspected. Not applied inside quoted text
    #    arguments of non-shell commands (step 6), which the shell does not run.
    case "${W_L[$HI]}" in
      '['|'[[') ;;
      *'$'*|*'`'*)
        block "opaque-command-head" "The command name ${W_O[$HI]} is a variable, command substitution, or backtick expression, so the guard cannot tell what runs (for example T=terraform; \$T destroy, or \$(command -v terraform) apply)." "Write the command name literally." "$HUMAN_GATE" ;;
      *)
        if [ "${W_G[$HI]}" = "1" ] && has_glob "${W_L[$HI]}"; then
          block "opaque-command-head" "The command name ${W_O[$HI]} is a glob pattern, so the guard cannot tell what runs." "Write the command name literally." "$HUMAN_GATE"
        fi ;;
    esac
  fi
  if [ -z "$HEAD" ] && [ "$HI" -lt "$nw" ]; then
    cmd_base "${W_L[$HI]}"; HEAD=$REPLY
  fi

  # 3. Per-command working directory (-C, -chdir, --work-tree, --directory).
  if [ -n "$HEAD" ]; then
    j=$((HI+1))
    while [ "$j" -lt "$nw" ]; do
      a=${W_O[$j]}
      case "$HEAD:$a" in
        git:-c) j=$((j+2)); continue ;;
        git:-C|make:-C|tar:-C|make:--directory|tar:--directory|git:--work-tree)
          if resolve_path "${W_O[$((j+1))]:-}"; then SEGCWD_O=$RPO; else SEGCWD_O=""; fi
          j=$((j+2)); continue ;;
        terraform:-chdir=*|tofu:-chdir=*|git:--work-tree=*|make:--directory=*|tar:--directory=*)
          if resolve_path "${W_O[$j]#*=}"; then SEGCWD_O=$RPO; else SEGCWD_O=""; fi ;;
        git:-*) ;;
        git:*) break ;;
      esac
      j=$((j+1))
    done
  fi

  # 4. Per-word secret and protected-path checks.
  local pat_i=-1 PATTERN_EXEMPT=" "
  case "$HEAD" in
    grep|egrep|fgrep|zgrep|rg)
      local haspat=0
      j=$((HI+1))
      while [ "$j" -lt "$nw" ]; do
        a=${W_L[$j]}
        case "$a" in
          -e|--regexp) PATTERN_EXEMPT="$PATTERN_EXEMPT$((j+1)) "; haspat=1; j=$((j+2)); continue ;;
          -f|--file) haspat=1; j=$((j+2)); continue ;;
          -e*|--regexp=*) haspat=1 ;;
          --file=*) haspat=1 ;;
          -A|-B|-C|-m|-d|-D|--max-count|--label|--context|--after-context|--before-context|--binary-files|--devices|--directories|-g|--glob|--iglob|-t|--type|-T|--type-not|-M|--max-columns|-j|--threads|-r|--replace|--max-depth|-E|--encoding|--pre|--type-add|--sort|--sortr|--max-filesize) j=$((j+2)); continue ;;
          --) j=$((j+1)); [ "$haspat" -eq 0 ] && PATTERN_EXEMPT="$PATTERN_EXEMPT$j "; break ;;
          -*) ;;
          *) [ "$haspat" -eq 0 ] && PATTERN_EXEMPT="$PATTERN_EXEMPT$j "; break ;;
        esac
        j=$((j+1))
      done ;;
  esac
  local VCWD_SAVE=$VCWD_O
  VCWD_O=$SEGCWD_O
  [ "$HEAD" = "find" ] && FIND_CTX=1
  k=0
  local v rt t
  while [ "$k" -lt "$nw" ]; do
    [ $((k & 31)) -eq 31 ] && budget
    case "$PATTERN_EXEMPT" in *" $k "*) k=$((k+1)); continue ;; esac
    # NF2: a variable, substitution, replace string, or {} argument. Resolved
    # values are checked like literal words; unresolvable ones are recorded
    # and refused in step 7 if the command is not read-only.
    if [ "$k" -gt "$HI" ] && { [ "${W_E[$k]}" = "1" ] || live_word "$k"; }; then
      if word_opaque "${W_O[$k]}" "${W_E[$k]}"; then
        [ -z "$SEG_OPAQUE" ] && SEG_OPAQUE=${W_O[$k]}
      else
        for v in ${OPQ_VALS[@]+"${OPQ_VALS[@]}"}; do
          lc "$v"; check_word "$v" "$REPLY" 1 0
          [ -z "$SEG_UNRES" ] && unres_word "$v" && SEG_UNRES=$v
        done
      fi
    elif [ "$k" -gt "$HI" ] && [ -z "$SEG_UNRES" ] && unres_word "${W_O[$k]}"; then
      SEG_UNRES=${W_O[$k]}
    fi
    check_word "${W_O[$k]}" "${W_L[$k]}" "${W_G[$k]}" 0
    k=$((k+1))
  done
  # NF1 and the input-redirect class: redirect targets. A glob, or a value
  # the guard cannot resolve, is refused for everyone (fail closed).
  k=0
  while [ "$k" -lt "${#R_O[@]}" ]; do
    rt=${R_T[$k]}; t=${R_O[$k]}
    case "$rt" in
      1|2|4)
        if [ "$rt" = "4" ]; then case "$t" in *[!0-9-]*) ;; *) k=$((k+1)); continue ;; esac; fi
        if [ "$t" = '$__psubst__' ]; then k=$((k+1)); continue; fi
        if [ "${R_G[$k]}" = "1" ] && has_glob "$t"; then
          block "glob-redirect-target" "The redirect target $t contains a glob character. The shell expands it to an existing file (for example CLAUDE.m? or .clau?e/settings.json), which the guard refuses to guess."             "Write the target path literally, without *, ?, or [...]." "$HUMAN_GATE"
        fi
        if word_opaque "$t" "${R_E[$k]}"; then
          block "opaque-redirect-target" "The redirect target $t depends on a variable, substitution, positional parameter, or xargs/find replace string that the guard cannot resolve, so it could name a protected or secret file."             "Write the target path literally, or assign the variable a literal path earlier in the same command." "$HUMAN_GATE"
        fi
        local -a rcands=("$t")
        [ "${R_E[$k]}" = "1" ] && rcands=(${OPQ_VALS[@]+"${OPQ_VALS[@]}"})
        for v in ${rcands[@]+"${rcands[@]}"}; do
          if [ "${R_E[$k]}" = "1" ] && has_glob "$v"; then
            block "glob-redirect-target" "The redirect target $t expands to $v, which contains a glob character." "Write the target path literally." "$HUMAN_GATE"
          fi
          if unres_word "$v"; then
            block "unknown-cwd-target" "The redirect target $v is relative to a working directory the guard cannot determine (after a cd in a subshell, pipeline, background job, or || branch; a cd to a non-literal, symlinked, or missing directory; pushd, popd, eval, or source), or it uses ~-, ~+, ~N, or ~user. It could name a protected or secret file." \
              "Use an absolute path, or make a plain cd to a literal existing directory the first command (cd modules/core && ...)." "$HUMAN_GATE"
          fi
          if [ "$rt" = "2" ]; then
            check_word "$v" "" 0 0
          else
            local sp=$SEG_PROT
            SEG_PROT=0
            check_word "$v" "" 0 1
            [ "$SEG_PROT" -eq 0 ] && SEG_PROT=$sp
            case "$v" in /dev/sd*|/dev/nvme*|/dev/hd*|/dev/disk*|/dev/mmcblk*|//./physicaldrive*|//./PhysicalDrive*)
              block "disk-overwrite" "Redirects output onto a raw disk device." "None; this is never an agent action." "$HUMAN_GATE" ;;
            esac
          fi
        done ;;
      3) ;;
      *) check_word "$t" "" 0 0 ;;
    esac
    k=$((k+1))
  done
  if [ "$SEG_PROT" -eq 1 ] && [ "$SEG_PROT_KIND" = "humanlocal" ] && ! is_meta_head "$HEAD"; then
    block_humanlocal "$HEAD ${REF_WHAT}"
  fi

  # 5. Per-command rules.
  local -a rest_l=()
  [ -n "$HEAD" ] && [ $((HI+1)) -lt "$nw" ] && rest_l=("${W_L[@]:$((HI+1))}")
  case "$HEAD" in
    terraform|tofu|terragrunt) check_tf "$HEAD" ${rest_l[@]+"${rest_l[@]}"} ;;
    git) GI=$HI; check_git ;;
    aws) check_aws ${rest_l[@]+"${rest_l[@]}"} ;;
    rm|unlink|rmdir) check_rm ;;
    mkfs|mkfs.*|mke2fs|mkswap|newfs|newfs_*|wipefs|fdisk|sfdisk|parted|format|diskpart|diskutil)
      block "disk-format" "$HEAD formats or repartitions a disk." "None; this is never an agent action." "$HUMAN_GATE" ;;
    dd)
      for a in ${rest_l[@]+"${rest_l[@]}"}; do
        case "$a" in of=/dev/*) block "disk-overwrite" "dd writes directly onto a device ($a)." "None; never an agent action." "$HUMAN_GATE" ;; esac
      done ;;
    shred)
      for a in ${rest_l[@]+"${rest_l[@]}"}; do
        case "$a" in /dev/*) block "disk-overwrite" "shred on a device." "None." "$HUMAN_GATE" ;; esac
      done ;;
    chmod|chown|chgrp)
      local rec=0
      for a in ${rest_l[@]+"${rest_l[@]}"}; do
        case "$a" in --recursive|-r*|-*r*|-R*|-*R*) rec=1 ;; esac
      done
      if [ "$rec" -eq 1 ]; then
        j=$((HI+1))
        while [ "$j" -lt "$nw" ]; do
          case "${W_L[$j]}" in -*) ;; *)
            if dangerous_literal "${W_L[$j]}" || { resolve_path "${W_O[$j]}" && dangerous_abs "$RP"; }; then
              block "rm-root-home" "Recursive $HEAD on root, home, or the whole tree." "Target the specific file." "$HUMAN_GATE"
            fi ;;
          esac
          j=$((j+1))
        done
      fi ;;
    find) check_find ;;
    sort)
      # NF3: the output file attached to a short cluster (-uoFILE, -mo.FILE).
      j=$((HI+1))
      while [ "$j" -lt "$nw" ]; do
        case "${W_O[$j]}" in
          --) break ;;
          --*) ;;
          -*o?*)
            a=${W_O[$j]#-}; a=${a#*o}
            local sp2=$SEG_PROT; SEG_PROT=0
            lc "$a"; check_word "$a" "$REPLY" 0 1
            [ "$SEG_PROT" -eq 0 ] && SEG_PROT=$sp2 ;;
        esac
        j=$((j+1))
      done ;;
    rg)
      j=$((HI+1))
      while [ "$j" -lt "$nw" ]; do
        [ "${W_L[$j]}" = "--" ] && break
        if opt_prefix "${W_L[$j]}" pre pre-glob; then
          block "rg-preprocessor" "rg ${W_L[$j]} is (or abbreviates) --pre / --pre-glob, which runs a program on every searched file; the guard cannot bound it (it could touch the test marker or rewrite constitutional files)." \
            "Run rg without --pre / --pre-glob." "$HUMAN_GATE"
        fi
        j=$((j+1))
      done ;;
    cp|mv|install|ln|rsync) check_copy_dest ;;
    tar|bsdtar|gtar|unzip|7z|7za) check_extract ;;
    touch) check_touch ;;
    for|select) track_for_loop ;;
    # repair-05 hunt: rebinding what a command name runs hides the real
    # command from every later check (alias ls='git push -f' after
    # shopt -s expand_aliases; enable -f / -n; hash -p /bin/rm ls).
    alias|enable|unalias)
      [ $((HI+1)) -lt "$nw" ] && block "command-rebinding" "$HEAD changes what a command name runs, so later commands in this call cannot be inspected by name." "Write the real command literally." "$HUMAN_GATE" ;;
    hash)
      case " ${rest_l[*]+${rest_l[*]}} " in *" -p"*) block "command-rebinding" "hash -p maps a command name to another program." "Write the real command literally." "$HUMAN_GATE" ;; esac ;;
    shopt)
      case " ${rest_l[*]+${rest_l[*]}} " in *expand_aliases*|*cdable_vars*|*autocd*)
        block "command-rebinding" "shopt ${rest_l[*]} changes how command names or cd targets are resolved." "Run the commands without changing shell options." "$HUMAN_GATE" ;;
      esac ;;
  esac

  # Human-only steps (M1): pseudo-terminal requests in ssh and socat.
  case "$HEAD" in
    ssh|autossh) check_ssh_tty ;;
    socat)
      j=$((HI+1))
      while [ "$j" -lt "$nw" ]; do
        case "${W_L[$j]}" in *pty*|*exec:*|*system:*) block_pty "socat ${W_O[$j]}" ;; esac
        j=$((j+1))
      done ;;
  esac
  # Human-only steps (M1): a script run by a shell, by path, or with source.
  # Its first argument is the subcommand of scripts/deploy.sh and
  # scripts/cleanup.sh, which take it from $1 only.
  if [ "$HS_I" -lt 0 ] && [ -n "$HEAD" ] && [ "$HI" -lt "$nw" ]; then
    case "$HEAD" in
      source|.) HS_I=$((HI+1)) ;;
      *) case "${W_O[$HI]}" in */*|*\\*|*.sh|*.sh.|*.bash) HS_I=$HI ;; esac ;;
    esac
  fi
  [ "$HS_I" -ge 0 ] && [ "$HS_I" -lt "$nw" ] && check_human_only "$HS_I"
  # Human-only steps (M1): no copy, link, or redirected dump of the two
  # scripts (a renamed or edited copy would hide the subcommand).
  case "$HEAD" in
    cp|mv|install|ln|link|rsync|scp|tee|dd|truncate|tar|bsdtar|gtar|zip|7z|7za)
      j=$((HI+1))
      while [ "$j" -lt "$nw" ]; do
        hs_kind "${W_O[$j]}" && block_human_only_copy "$HEAD ${W_O[$j]}"
        j=$((j+1))
      done ;;
  esac
  if [ "${#R_O[@]}" -gt 0 ]; then
    k=0
    while [ "$k" -lt "${#R_T[@]}" ]; do
      if [ "${R_T[$k]}" = "1" ] || { [ "${R_T[$k]}" = "4" ] && [[ ${R_O[$k]} == *[!0-9-]* ]]; }; then
        j=$((HI+1))
        while [ "$j" -lt "$nw" ]; do
          # The output of a run of the script itself (verify > log) is fine.
          [ "$j" -ne "$HS_I" ] && hs_kind "${W_O[$j]}" && block_human_only_copy "$HEAD ${W_O[$j]} > ${R_O[$k]}"
          j=$((j+1))
        done
      fi
      k=$((k+1))
    done
  fi

  # Command runners: inspect a dangerous command embedded in their arguments.
  case "$HEAD" in
    find|watch|parallel|ssh|su|runuser|docker|podman|kubectl|script|at|batch|flock|chroot|nsenter|npx|make|task|xargs)
      local kk=$((HI+1)) bb
      while [ "$kk" -lt "$nw" ]; do
        cmd_base "${W_L[$kk]}"; bb=$REPLY
        case "$bb" in
          terraform|tofu|terragrunt|aws|git|rm|rmdir|unlink|dd|mkfs|mkfs.*|shred|sh|bash|zsh|dash|chmod|cp|mv|tee|touch|truncate|cmd|powershell|pwsh)
            local -a S_TXT=("${W_O[@]:$kk}") S_GLOB=("${W_G[@]:$kk}") S_WS=("${W_WS[@]:$kk}") S_EXP=("${W_E[@]:$kk}") S_RED=()
            local q=0
            while [ "$q" -lt "${#S_TXT[@]}" ]; do S_RED+=(0); q=$((q+1)); done
            analyze_segment $((depth+1)) ;;
        esac
        kk=$((kk+1))
      done ;;
  esac

  # 6. Quoted multi-word arguments may be commands for the head (ssh host
  #    'cmd', watch 'cmd', su -c 'cmd', docker exec c sh -c 'cmd').
  if ! is_text_head "$HEAD"; then
    k=$((HI+1))
    while [ "$k" -lt "$nw" ]; do
      if [ "${W_WS[$k]}" = "1" ]; then
        OPAQUE_LAX=$((OPAQUE_LAX+1))
        analyze_cmdstr "${W_O[$k]}" $((depth+1))
        OPAQUE_LAX=$((OPAQUE_LAX-1))
      fi
      k=$((k+1))
    done
  fi

  # 7. Read-only classification for the protected-path rule.
  local segro=1
  if [ -n "$HEAD" ] && ! seg_is_ro; then segro=0; fi
  # NF2/NF6: xargs supplies arguments the guard cannot see. Only programs
  # with no writing or program-running options may receive them.
  if [ "$XARGS_CTX" -eq 1 ] && [ "$SEG_TRANSPARENT" -eq 0 ] && [ -n "$HEAD" ] && ! is_arg_safe_head "$HEAD"; then
    block "xargs-unverifiable" "xargs feeds unseen arguments to $HEAD, which can write files, run programs, or take options from them (for example printf 'CLAUDE.%s' md | xargs touch, echo --force | xargs git push)."       "Name the files and options literally, or use xargs only with read-only programs (cat, grep, wc, ls, sha256sum, ...)." "$HUMAN_GATE"
  fi
  # NF2: an argument the guard cannot resolve, in a command that is not
  # read-only, could name any protected file.
  if [ -n "$SEG_OPAQUE" ] && [ "$segro" -eq 0 ]; then
    case "$HEAD" in
      export|declare|typeset|local|readonly|read|unset|set|shift|return|exit|cd|pushd|popd|wait|kill|sleep|mapfile|readarray|getopts) ;;
      *)
        block "opaque-write-argument" "$HEAD is not a known read-only command and its argument $SEG_OPAQUE depends on a variable, substitution, positional parameter, or xargs/find replace string that the guard cannot resolve, so it could name a protected file (for example cp x \"\$(printf 'CLAUDE.%s' md)\")."           "Write the path literally, or assign the variable a literal path earlier in the same command (S=/tmp/x; cp a \$S/b)." "$HUMAN_GATE" ;;
    esac
  fi
  # repair-05 N1: a path the guard cannot place (unknown directory, ~-, ~+,
  # ~N, ~user) in a command that is not read-only.
  if [ -n "$SEG_UNRES" ] && [ "$segro" -eq 0 ] && [ -n "$HEAD" ]; then
    case "$HEAD" in
      export|declare|typeset|local|readonly|unset|set|shift|return|exit|cd|pushd|popd|wait|sleep|for|select|case|if|while|until|then|do|else|elif) ;;
      *)
        block "unknown-cwd-target" "$HEAD is not a known read-only command and its argument $SEG_UNRES is relative to a working directory the guard cannot determine (after a cd in a subshell, pipeline, background job, or || branch; a cd to a non-literal, symlinked, or missing directory; pushd, popd, eval, or source), or uses ~-, ~+, ~N, or ~user. It could name a protected file or a dangerous ancestor." \
          "Use absolute paths, or make a plain cd to a literal existing directory the first command (cd modules/core && sbt test)." "$HUMAN_GATE" ;;
    esac
  fi
  if [ "$SEG_WRITES_PROT" -eq 1 ] || [ "$segro" -eq 0 ]; then
    if [ "$NONRO" -eq 0 ]; then NONRO=1; NONRO_SEG=$segtext; fi
    if [ "$SEG_WRITES_PROT" -eq 1 ]; then NONRO=1; NONRO_SEG="(redirect) $segtext"; fi
  fi

  # cd / pushd / popd / eval / source: record the event; analyze_cmdstr
  # decides the directory for later segments (cwd_after_cd, repair-05 N1).
  VCWD_O=$VCWD_SAVE
  case "$HEAD" in
    cd)
      CD_EV=cd; CD_HI=$HI; CD_OPT=0; CD_NARG=0; CD_TGT=""; CD_SEGDEPTH=$depth
      j=$((HI+1))
      while [ "$j" -lt "$nw" ]; do
        case "${W_O[$j]}" in
          -*) CD_OPT=1 ;;
          *) CD_NARG=$((CD_NARG+1)); [ -z "$CD_TGT" ] && CD_TGT=${W_O[$j]}
             { [ "${W_E[$j]}" = "1" ] || live_word "$j"; } && CD_OPT=1
             [ "${W_G[$j]}" = "1" ] && has_glob "${W_O[$j]}" && CD_OPT=1
             case "${W_O[$j]}" in *'{'*|*'$'*|*'`'*) CD_OPT=1 ;; esac ;;
        esac
        j=$((j+1))
      done
      # CDPATH: bash searches it for a relative target that does not start
      # with ./ or ../ (profile-dependent; fail closed).
      if [ "$CDPATH_SEEN" -eq 1 ] && [ -n "$CD_TGT" ]; then
        case "$CD_TGT" in /*|./*|../*|.|..|'~'|'~/'*|[A-Za-z]:*) ;; *) CD_OPT=1 ;; esac
      fi ;;
    pushd|popd|source|.|shopt|chdir) CD_EV=other ;;
    set) case " ${W_L[*]:$((HI+1))} " in *" -o "*|*" +o "*) CD_EV=other ;; esac ;;
  esac
  [ "$SEG_EVAL" -eq 1 ] && CD_EV=other
  return 0
}

# arith_name_ok NAME RAW : arithmetic evaluates a variable's value as an
# expression, and an array subscript inside that value can run a command
# (x='a[$(cmd)]'; echo $((x))). A name is accepted only when it is a bash
# integer variable, or when every occurrence of it outside arithmetic is an
# assignment of digits, another arithmetic expansion, or the output of date,
# wc, nproc, or id.
arith_name_ok() {
  local name=$1 rest=$2 after val cnt=0
  case " SECONDS RANDOM SRANDOM LINENO EPOCHSECONDS BASHPID PPID UID EUID OPTIND " in *" $name "*) return 0 ;; esac
  local re="(^|[[:space:];&|(\`!\"'{])${name}([^A-Za-z0-9_]|\$)"
  local renum='^[0-9]+([[:space:];&|)]|$)'
  local recmd='^(\$\(|`)[[:space:]]*(date|wc|nproc|id)([[:space:]]|\)|`)'
  while [[ $rest =~ $re ]]; do
    after=${rest#*"${BASH_REMATCH[0]}"}
    [ "${BASH_REMATCH[2]}" = "=" ] || return 1
    val=$after
    if [[ $val =~ $renum ]]; then :
    elif [[ $val =~ $recmd ]]; then :
    else return 1
    fi
    cnt=$((cnt+1))
    rest=$after
  done
  [ "$cnt" -gt 0 ]
}

arith_check() {
  local raw=$RAW_CMD x bb rest name
  [ "${#ARITH_BODIES[@]}" -eq 0 ] && return 0
  # Arithmetic text is replaced by 0 (a digit value) before names are checked.
  for x in "${ARITH_BODIES[@]}"; do
    raw=${raw//"\$(($x))"/0}; raw=${raw//"\$[$x]"/0}
  done
  for x in "${ARITH_BODIES[@]}"; do
    bb=$x
    # Substitutions inside the expression were analyzed as commands already.
    local rs='\$\([^()]*\)' rb='`[^`]*`' rn='[^A-Za-z0-9_#]([A-Za-z_][A-Za-z0-9_]*)'
    while [[ $bb =~ $rs ]]; do bb=${bb/"${BASH_REMATCH[0]}"/ 0 }; done
    while [[ $bb =~ $rb ]]; do bb=${bb/"${BASH_REMATCH[0]}"/ 0 }; done
    rest=" $bb"
    while [[ $rest =~ $rn ]]; do
      name=${BASH_REMATCH[1]}
      rest=${rest#*"${BASH_REMATCH[0]}"}
      if ! arith_name_ok "$name" "$raw"; then
        block "arithmetic-unverifiable" "The arithmetic expression \$(( $x )) uses the variable $name, whose value the guard cannot verify is a number. Arithmetic evaluates variable values as expressions, and an array subscript there can run a command (x='a[\$(cmd)]'; echo \$((x)))." \
          "Assign $name a literal number or \$(date +%s) earlier in the same command, or write the numbers literally." "$HUMAN_GATE"
      fi
    done
  done
  return 0
}

check_bash() {
  local raw=$1 low s
  SUBJECT=$(printf '%s' "$raw" | tr '\r\n\t' '   ' | cut -c1-300)
  if [ "${#raw}" -gt "$MAX_CMD_CHARS" ]; then
    block "command-too-long" "The command is ${#raw} characters; the guard inspects at most $MAX_CMD_CHARS so that it always finishes well inside the hook timeout (NF7)." \
      "Split the command, or write long content with the Write tool and run it by path." "$SELF_OWNER"
  fi
  var_init "$raw"
  lc "$raw"; low=$REPLY
  low=${low//$'\r'/ }
  low=${low//$'\t'/ }
  low=${low//$'\n'/;}

  case "$low" in
    *':(){'*|*':() {'*) block "fork-bomb" "Fork bomb pattern." "None." "$HUMAN_GATE" ;;
  esac

  # Layer 1 on a de-quoted copy so bash -c "...", 'ter''raform', and line
  # continuations are inspected as the shell would see them.
  s=${low//\"/}
  s=${s//\'/}
  s=${s//\\/}
  s=$(printf '%s' "$s" | sed -E 's/\$\{([a-z_][a-z0-9_]*)\}/$\1/g; s/[[:space:]]+/ /g')
  check_db "$s"
  check_tf_lexical "$s"
  check_human_only_lexical "$s"
  check_pty_lexical "$s"
  local rex='(^|[^a-z0-9_])xargs([[:space:]][^;&|]*)?[[:space:]/](terraform|tofu|terragrunt)(\.exe)?([[:space:];&|]|$)'
  if [[ $s =~ $rex ]]; then
    block "terraform-apply-destroy" "Terraform run through xargs takes its subcommand from unseen input (for example piping the subcommand into xargs terraform)." \
      "terraform -chdir=infra/terraform plan -out=tfplan, written literally." "$TF_OWNER"
  fi
  blank_grep_patterns "$low"
  local b=$REPLY
  b=${b//\"/}; b=${b//\'/}; b=${b//\\/}
  check_secret_tokens_lexical "$b"
  check_redirects_lexical "$s"

  # Layers 2 and 3.
  analyze_cmdstr "$raw" 0
  arith_check

  if [ "$NONRO" -eq 1 ]; then
    [ "$REF_MARKER" -eq 1 ] && block_marker "A command that is not read-only (segment: $NONRO_SEG) and references $TEST_MARKER_REL"
    [ "$REF_GITINT" -eq 1 ] && block_gitint "A command that is not read-only (segment: $NONRO_SEG) and references $REF_WHAT"
    [ "$REF_HUMANLOCAL" -eq 1 ] && block_humanlocal "A command that is not read-only (segment: $NONRO_SEG)"
    [ "$REF_CONST" -eq 1 ] && gate_const "A command that references $REF_WHAT and is not read-only (segment: $NONRO_SEG)"
  fi
  return 0
}

check_file_tool() {
  local tool=$1 p
  SUBJECT="$tool ${F_FILE}${F_PATH:+ path=$F_PATH}${F_GLOB:+ glob=$F_GLOB}"
  [ "$tool" = "Glob" ] && SUBJECT="$SUBJECT${F_PATTERN:+ pattern=$F_PATTERN}"
  local -a items=("$F_FILE" "$F_PATH" "$F_GLOB")
  [ "$tool" = "Glob" ] && items+=("$F_PATTERN")
  local secret_alt="Reference the secret by name; runtime code reads it from Secrets Manager or role-based injection (spec line 2733). For templates, use a name without a leading .env prefix (for example env.example) holding no real values."
  for p in "${items[@]}"; do
    [ -z "$p" ] && continue
    if is_secret_path "$p"; then
      block "secret-read" \
        "$tool on a secret path: .env files, secret directories, private keys, AWS credential files, generated credential files, or Terraform state (spec lines 383, 2714, 2721)." \
        "$secret_alt" "Human architect; secrets are never read by agents."
    fi
    if has_glob "$p" && glob_could_match_secret "$p"; then
      block "secret-read" "$tool pattern $p can match a secret name ($GLOB_PROBE)." "$secret_alt" "Human architect; secrets are never read by agents."
    fi
    brace_expand "$p"
    local v
    for v in "${BRACES[@]}"; do
      [ "$v" = "$p" ] && continue
      if is_secret_path "$v" || { has_glob "$v" && glob_could_match_secret "$v"; }; then
        block "secret-read" "$tool pattern $p expands to a secret name ($v)." "$secret_alt" "Human architect; secrets are never read by agents."
      fi
    done
    if resolve_path "$p" && is_secret_path "$RP"; then
      block "secret-read" "$tool on a secret path ($RPO)." "$secret_alt" "Human architect; secrets are never read by agents."
    fi
    if classify_protected "$p" && [ "$PKIND" = "humanlocal" ]; then
      block_humanlocal "$tool of $p"
    fi
  done
  case "$tool" in
    Edit|Write|MultiEdit|NotebookEdit)
      if [ -n "$F_FILE" ]; then
        local target=$F_FILE
        resolve_path "$F_FILE" && target=$RPO
        if classify_protected "$target"; then
          case "$PKIND" in
            marker) block_marker "$tool of $F_FILE" ;;
            gitint) block_gitint "$tool of $F_FILE" ;;
            humanlocal) block_humanlocal "$tool of $F_FILE" ;;
            const) gate_const "$tool of $F_FILE" ;;
          esac
        fi
      fi ;;
  esac
}

# ---------------------------------------------------------------- main
if ! load_payload; then
  SUBJECT="(unparseable hook payload)"
  block "guard-self-check" \
    "The guard could not parse the hook payload (jq or python is required, and stdin must be a JSON object). Failing closed." \
    "Install jq or python 3, then retry." "$SELF_OWNER"
fi

TOOL=$F_TOOL
case "$TOOL" in
  ''|*[[:cntrl:]]*)
    SUBJECT="(tool_name missing or contains control characters)"
    block "guard-self-check" "The hook payload has no usable tool_name. Failing closed." "Report this to factory-engineer." "$SELF_OWNER" ;;
esac
lc "$F_AGENT"; AGENT=$REPLY

# Carriage returns (hunk check): bash treats CR as an ordinary character, so
# a CR in a command moves heredoc ends and word boundaries away from where
# this guard sees them. The extractors report CR in the RAW command /
# cli_command value before any output normalization (F_CR); anything other
# than "0" is refused for every command-string tool.
case "$TOOL" in
  Bash|PowerShell|powershell|Pwsh|pwsh|mcp__aws-api__call_aws)
    if [ "$F_CR" != "0" ]; then
      SUBJECT="$TOOL (command contains a carriage return)"
      block "carriage-return-in-command" "The command contains a carriage return (CR) byte. Bash treats CR as an ordinary character, so heredoc terminators, delimiters, and word boundaries would differ from what the guard inspects." \
        "Send the command with LF line endings only." "$HUMAN_GATE"
    fi ;;
esac
init_paths

case "$TOOL" in
  Bash)
    check_bash "$F_CMD" ;;
  PowerShell|powershell|Pwsh|pwsh)
    SUBJECT="$TOOL ${F_CMD:0:300}"
    block "powershell-tool-denied" \
      "The PowerShell tool is denied for this project. The guard parses POSIX shell only, so PowerShell commands (Remove-Item -Recurse, Get-Content on secrets, terraform apply, git push --force) would bypass every floor check (review finding M1)." \
      "Use the Bash tool. No agent's tools field lists PowerShell." "$HUMAN_GATE" ;;
  mcp__aws-api__call_aws)
    cli=${F_CLI:-$F_CMD}
    if [ -z "$cli" ]; then
      SUBJECT="$TOOL (no cli_command)"
      block "guard-self-check" "mcp__aws-api__call_aws payload has no tool_input.cli_command to inspect. Failing closed." "Report this to factory-engineer (the server's parameter name may have changed)." "$SELF_OWNER"
    fi
    check_bash "$cli" ;;
  Read|Grep|Glob|Edit|Write|MultiEdit|NotebookEdit)
    check_file_tool "$TOOL" ;;
esac
exit 0
