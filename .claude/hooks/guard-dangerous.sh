#!/usr/bin/env bash
# guard-dangerous.sh -- ScholarChain PreToolUse guard (deterministic floor).
#
# Authority: docs/course-spec.md lines 292-305 (control rules 3, 4, 7, 8),
# 363 (artifact definition), 377-392 (required hook and permission behavior),
# 2713-2721 and 2739 (secret exposure, destructive agent commands, state
# compromise, human approval for destructive and high-cost actions).
#
# Contract:
#   stdin : Claude Code hook JSON (tool_name, tool_input.command |
#           tool_input.file_path | tool_input.path, optional agent_type).
#   exit 0: allowed.   exit 2: blocked; stderr names the rule, the safe
#           alternative, and the owning agent or human gate.
#
# This script ONLY inspects text. It never executes, evals, or sources the
# command it inspects.
#
# Known limitations (documented, fail-safe direction):
#   * Matching is lexical. Quoted text is inspected too, so a commit message
#     such as -m "block terraform apply" is refused, and so is
#     echo 'terraform destroy' (spec probe, line 970). Agents never commit; the
#     human commits each phase (spec line 775) and can use `git commit -F <file>`.
#   * Scripts invoked by path are not opened; their content is governed by the
#     infra-engineer authoring gate and human approval of approved scripts.
#   * Agent identity for constitutional-file writes comes from the hook
#     payload (agent_type / subagent_type / agent_name). When no identity is
#     present (main orchestrator session, or a Claude Code version that does
#     not send it), writes are allowed only if the Claude Code process was
#     started with SCHOLARCHAIN_FACTORY_SESSION=1 by the human. That variable
#     must never be set in .claude/settings.json "env".
#   * If neither jq nor python is available the guard fails closed for every
#     inspected tool call.

set -u

INPUT=$(cat)
SUBJECT=""

# ---------------------------------------------------------------- JSON access
HAVE_JQ=0
command -v jq >/dev/null 2>&1 && HAVE_JQ=1
PY=""
if [ "$HAVE_JQ" -eq 0 ]; then
  for c in python3 python; do
    if command -v "$c" >/dev/null 2>&1 && "$c" -c 'import json' >/dev/null 2>&1; then
      PY=$c
      break
    fi
  done
fi

# jget path [path...] : print the first non-empty value among dotted paths.
jget() {
  if [ "$HAVE_JQ" -eq 1 ]; then
    local p v
    for p in "$@"; do
      v=$(printf '%s' "$INPUT" | jq -r ".$p // empty | if type == \"string\" then . else tojson end" 2>/dev/null) || v=""
      if [ -n "$v" ]; then
        printf '%s' "$v"
        return 0
      fi
    done
  elif [ -n "$PY" ]; then
    printf '%s' "$INPUT" | "$PY" -c '
import json, sys
try:
    d = json.load(sys.stdin)
except Exception:
    sys.exit(0)
for p in sys.argv[1:]:
    v = d
    for k in p.split("."):
        v = v.get(k) if isinstance(v, dict) else None
        if v is None:
            break
    if v is not None and v != "":
        sys.stdout.write(v if isinstance(v, str) else json.dumps(v))
        break
' "$@"
  fi
}

json_valid() {
  if [ "$HAVE_JQ" -eq 1 ]; then
    printf '%s' "$INPUT" | jq -e 'type == "object"' >/dev/null 2>&1
  elif [ -n "$PY" ]; then
    printf '%s' "$INPUT" | "$PY" -c 'import json,sys; sys.exit(0 if isinstance(json.load(sys.stdin), dict) else 1)' >/dev/null 2>&1
  else
    return 1
  fi
}

lower() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }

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

HUMAN_GATE='Human architect approval (docs/course-spec.md lines 315-317, 2739).'
CLEANUP_ALT='Use the reviewed script scripts/cleanup.sh (authored by infra-engineer, executed by deploy-engineer) after explicit human approval; for inspection use read-only describe/list/get calls.'

# ---------------------------------------------------------------- identity
AGENT=""
factory_ok() {
  if [ -n "$AGENT" ]; then
    [ "$AGENT" = "factory-engineer" ]
    return
  fi
  [ "${SCHOLARCHAIN_FACTORY_SESSION:-0}" = "1" ]
}

# ---------------------------------------------------------------- classifiers
norm_path() {
  local p
  p=$(lower "$1")
  p=${p//\\//}
  while [ "${p%/}" != "$p" ] && [ "$p" != "/" ]; do p=${p%/}; done
  printf '%s' "$p"
}

is_secret_path() {
  local p b
  p=$(norm_path "$1")
  [ -z "$p" ] && return 1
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

# The repository test marker (docs/course-spec.md line 1021) is written ONLY
# by build-engineer's sbt markTestRun task, after tests pass. That write
# happens inside the sbt JVM, not through a Claude tool call, so this guard
# never sees or blocks it. What the guard does block is any agent tool call
# (Write/Edit, touch, redirect, cp, tee, ...) that would forge or tamper with
# the marker, because that would defeat the Stop hook (spec lines 365, 389).
TEST_MARKER_REL='.claude/.last-test-run'
MARKER_HIT=0

is_test_marker() {
  local p root
  p=$(norm_path "$1")
  case "$p" in
    "$TEST_MARKER_REL"|"./$TEST_MARKER_REL"|*/"$TEST_MARKER_REL") return 0 ;;
  esac
  return 1
}

is_const() {
  local p b
  MARKER_HIT=0
  p=$(norm_path "$1")
  [ -z "$p" ] && return 1
  if is_test_marker "$p"; then MARKER_HIT=1; return 0; fi
  b=${p##*/}
  case "$b" in
    claude.md|claude.local.md|.mcp.json) return 0 ;;
  esac
  case "/$p/" in
    */.claude/*) return 0 ;;
  esac
  case "/$p" in
    */docs/agents.md) return 0 ;;
  esac
  return 1
}

gate_const() {
  if [ "$MARKER_HIT" -eq 1 ]; then
    block "test-marker-forgery" \
      "$1 would create, touch, or alter the repository test marker $TEST_MARKER_REL. Only a passing sbt check (markTestRun) may write it; forging it defeats the Stop hook (spec lines 365, 389, 1021)." \
      "Run sbt check; the task writes the marker only after tests pass." \
      "build-engineer owns the markTestRun task; no agent writes the marker by hand."
  fi
  factory_ok && return 0
  local who=${AGENT:-"unidentified session (no agent_type in hook payload, SCHOLARCHAIN_FACTORY_SESSION not 1)"}
  block "constitutional-file-write" \
    "$1 targets a constitutional file (CLAUDE.md, docs/agents.md, .claude/**, .mcp.json). Caller: $who. Only factory-engineer may author these, and changes take effect only after human ratification and a fresh session (spec lines 301, 330, 387)." \
    "Describe the needed change in your report; the orchestrator routes it to factory-engineer." \
    "factory-engineer authors; human architect ratifies (spec lines 314, 330)."
}

dangerous_target() {
  local p
  p=$(norm_path "$1")
  case "$p" in
    ''|/|'*'|'/*'|.|..|'./*'|'../*'|'.*'|'~'|'~/*'|'$home'|'$home/*'|.git|./.git) return 0 ;;
  esac
  [[ $p =~ ^/[^/]+$ ]] && return 0
  [[ $p =~ ^[a-z]:$ ]] && return 0
  [[ $p =~ ^/[a-z]/[^/]+$ ]] && return 0
  [[ $p =~ ^(~|\$home)/[^/]+$ ]] && return 0
  return 1
}

# ---------------------------------------------------------------- whole-string checks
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
#   printf 'terraform apply' > x.sh; sh x.sh
# where the command head is echo/printf and per-command parsing would miss it.
# Fail-safe: prose such as a commit message mentioning the phrase is also
# refused. Agents do not commit; the human commits (see Known limitations).
check_tf_lexical() {
  local s=$1
  local re='(^|[^a-z0-9_./-])(terraform|tofu|terragrunt)([[:space:]]+[^;&|]*)?[[:space:]](apply|destroy|apply-all|destroy-all)([^a-z0-9_.-]|$)'
  if [[ $s =~ $re ]]; then
    block "terraform-apply-destroy" \
      "The command text contains a Terraform ${BASH_REMATCH[4]} invocation (${BASH_REMATCH[2]} ... ${BASH_REMATCH[4]}), even if quoted, echoed, or piped to a shell. Apply and destroy are never run from agent tool calls (spec lines 297, 381, 970)." \
      "terraform -chdir=infra/terraform plan -out=tfplan, then report the plan and cost estimate for human review. If this text is only a commit message: agents do not commit; the human commits each phase (spec line 775)." \
      "infra-engineer may run fmt, validate, and plan only; apply and destroy are run by the human after reviewing the plan and cost (spec lines 297, 315, 342, 381)."
  fi
}

check_redirects() {
  local rest=$1 tgt
  local re='>+[[:space:]]*([^[:space:];&|<>()]+)'
  while [[ $rest =~ $re ]]; do
    tgt=${BASH_REMATCH[1]}
    if is_const "$tgt"; then gate_const "Shell redirection into $tgt"; fi
    if [[ $tgt == /dev/sd* || $tgt == /dev/nvme* || $tgt == /dev/hd* || $tgt == /dev/disk* ]]; then
      block "disk-overwrite" "Redirects output onto a raw disk device." "None; this is never an agent action." "$HUMAN_GATE"
    fi
    rest=${rest#*"${BASH_REMATCH[0]}"}
  done
}

check_secret_tokens() {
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
    if is_secret_path "$tok"; then
      block "secret-read" \
        "The command references a secret path ($tok): .env files, secret directories, private keys, AWS credential files, generated credential files, or Terraform state (spec lines 383, 2714, 2721)." \
        "Reference secrets by name only; runtime code reads them from Secrets Manager or role-based injection (spec line 2733). If the path is only in a commit message: agents do not commit; the human commits each phase (spec line 775)." \
        "Human architect; secrets are never read by agents."
    fi
  done
}

# ---------------------------------------------------------------- per-command checks
check_tf() {
  local head=$1; shift
  local sub="" sub2="" a seen=0
  for a in "$@"; do
    case "$a" in -*) continue ;; esac
    if [ "$seen" -eq 0 ]; then sub=$a; seen=1; elif [ -z "$sub2" ]; then sub2=$a; break; fi
  done
  local owner='infra-engineer may run fmt, validate, and plan only; apply and destroy are run by the human after reviewing the plan and cost (spec lines 297, 315, 342, 381).'
  if [ "$head" = "terragrunt" ]; then
    for a in "$@"; do
      case "$a" in
        apply|destroy|apply-all|destroy-all)
          block "terraform-apply-destroy" "terragrunt $a mutates or destroys live infrastructure." \
            "terragrunt plan (or run-all plan) and hand the saved plan to the human." "$owner" ;;
      esac
    done
  fi
  case "$sub" in
    apply|destroy)
      block "terraform-apply-destroy" "$head $sub mutates or destroys live infrastructure (all forms, including -chdir, env prefixes, and -auto-approve)." \
        "$head -chdir=infra/terraform plan -out=tfplan, then report the plan and cost estimate for human review." "$owner" ;;
    force-unlock|import|taint|untaint)
      block "terraform-state-mutation" "$head $sub mutates Terraform state (spec line 2721)." \
        "Report the state problem; the human performs state surgery." "$owner" ;;
    state)
      case "$sub2" in
        rm|mv|push|replace-provider)
          block "terraform-state-mutation" "$head state $sub2 mutates Terraform state (spec line 2721)." \
            "Use $head state list / state show for inspection and report." "$owner" ;;
      esac ;;
    workspace)
      if [ "$sub2" = "delete" ]; then
        block "terraform-state-mutation" "$head workspace delete discards a state workspace." "Report; the human decides." "$owner"
      fi ;;
  esac
}

check_git() {
  local -a t=("$@")
  local n=${#t[@]} i=0 sub="" a
  while [ $i -lt $n ]; do
    case "${t[$i]}" in
      -c|-C|--git-dir|--work-tree|--namespace) i=$((i+2)) ;;
      -*) i=$((i+1)) ;;
      *) sub=${t[$i]}; i=$((i+1)); break ;;
    esac
  done
  local owner='Human architect only; history on shared branches is never rewritten by agents (spec lines 300-305, 382).'
  case "$sub" in
    push)
      while [ $i -lt $n ]; do
        a=${t[$i]}
        case "$a" in
          --force|--force-with-lease|--force-with-lease=*|--force-if-includes|--mirror|--prune|--delete)
            block "git-force-push" "git push $a rewrites or deletes remote history." "git push without force options; if history must be rewritten, stop and ask the human." "$owner" ;;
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
    checkout|restore|rm|mv)
      while [ $i -lt $n ]; do
        if is_const "${t[$i]}"; then gate_const "git $sub on ${t[$i]}"; fi
        i=$((i+1))
      done ;;
  esac
}

check_aws() {
  local -a t=("$@")
  local n=${#t[@]} i=0 svc="" op="" a
  while [ $i -lt $n ]; do
    a=${t[$i]}
    case "$a" in
      --region|--profile|--output|--endpoint-url|--query|--color|--ca-bundle|--cli-read-timeout|--cli-connect-timeout|--cli-binary-format)
        i=$((i+2)); continue ;;
      -*) i=$((i+1)); continue ;;
    esac
    if [ -z "$svc" ]; then svc=$a; else op=$a; break; fi
    i=$((i+1))
  done
  local joined=" ${t[*]} "
  local has_recursive=0 has_delete=0
  case "$joined" in *" --recursive "*) has_recursive=1 ;; esac
  case "$joined" in *" --delete "*) has_delete=1 ;; esac

  case "$svc" in
    s3)
      case "$op" in
        rb) block "aws-s3-bucket-delete" "aws s3 rb deletes a bucket (with --force, all objects too)." "$CLEANUP_ALT" "$HUMAN_GATE" ;;
        rm)
          if [ "$has_recursive" -eq 1 ]; then
            block "aws-s3-recursive-delete" "aws s3 rm --recursive deletes every object under a prefix (spec line 385)." "$CLEANUP_ALT Intermediate data expires through S3 lifecycle policies (spec line 2748)." "$HUMAN_GATE"
          fi
          block "aws-destructive-op" "aws s3 rm deletes S3 objects." "$CLEANUP_ALT" "$HUMAN_GATE" ;;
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
          case "$joined" in *" --with-decryption "*)
            block "secret-read" "Decrypting SSM SecureString parameters exposes secrets (spec line 2714)." "Omit --with-decryption; inspect metadata only." "Human architect." ;;
          esac ;;
      esac ;;
    configure)
      case "$op" in
        export-credentials) block "secret-read" "Exports live AWS credentials." "aws sts get-caller-identity to confirm identity." "Human architect." ;;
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
          block "secret-read" "Prints a registry credential into the transcript." "Image push happens inside scripts/deploy.sh executed by deploy-engineer." "deploy-engineer with human approval." ;;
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

check_rm() {
  local rec=0 noroot=0 a
  local -a targets=()
  for a in "$@"; do
    case "$a" in
      --recursive) rec=1 ;;
      --no-preserve-root) noroot=1 ;;
      --*) ;;
      -*) case "$a" in *r*) rec=1 ;; esac ;;
      *) targets+=("$a") ;;
    esac
  done
  if [ "$noroot" -eq 1 ]; then
    block "rm-root-home" "rm --no-preserve-root is never an agent action." "Delete specific build outputs such as target/ instead." "$HUMAN_GATE"
  fi
  for a in ${targets[@]+"${targets[@]}"}; do
    if is_const "$a"; then gate_const "rm of $a"; fi
    if [ "$rec" -eq 1 ] && dangerous_target "$a"; then
      block "rm-root-home" "Recursive delete of root, home, a top-level directory, the whole working tree, or .git ($a)." "Delete a specific generated path, for example rm -rf target/ or sbt clean." "$HUMAN_GATE"
    fi
  done
}

check_find() {
  local a haspath=1 bad=0 del=0
  for a in "$@"; do
    if [ "$haspath" -eq 1 ]; then
      case "$a" in -*|'!') haspath=0 ;; *) dangerous_target "$a" && bad=1 ;; esac
    fi
    case "$a" in -delete) del=1 ;; esac
  done
  local joined=" $* "
  case "$joined" in *" -exec rm "*|*" -execdir rm "*) del=1 ;; esac
  if [ "$bad" -eq 1 ] && [ "$del" -eq 1 ]; then
    block "rm-root-home" "find with -delete or -exec rm rooted at root, home, or the working tree." "Scope find to a specific generated directory." "$HUMAN_GATE"
  fi
}

# analyze tokens: strip wrappers, find the real command head, dispatch.
analyze() {
  local -a t=("$@")
  local n=${#t[@]} i=0 b j found
  while [ $i -lt $n ]; do
    b=${t[$i]##*/}
    case "$b" in
      sudo|doas|command|builtin|exec|nohup|time|then|do|else|elif|if|while|until|'!'|eval|winpty|caffeinate|unbuffer)
        i=$((i+1)) ;;
      env)
        i=$((i+1))
        while [ $i -lt $n ]; do
          case "${t[$i]}" in
            -u|--unset|-c|--chdir|-s|-S) i=$((i+2)) ;;
            -*|*=*) i=$((i+1)) ;;
            *) break ;;
          esac
        done ;;
      nice|ionice|stdbuf)
        i=$((i+1))
        while [ $i -lt $n ] && [[ ${t[$i]} == -* ]]; do
          case "${t[$i]}" in -n|-c) i=$((i+2)) ;; *) i=$((i+1)) ;; esac
        done ;;
      timeout)
        i=$((i+1))
        while [ $i -lt $n ] && [[ ${t[$i]} == -* ]]; do
          case "${t[$i]}" in -s|-k|--signal|--kill-after) i=$((i+2)) ;; *) i=$((i+1)) ;; esac
        done
        i=$((i+1)) ;;
      xargs)
        i=$((i+1))
        while [ $i -lt $n ] && [[ ${t[$i]} == -* ]]; do
          case "${t[$i]}" in -n|-i|-p|-l|-d|-e|-s|-a|-p*) i=$((i+2)) ;; *) i=$((i+1)) ;; esac
        done ;;
      sh|bash|zsh|dash|ksh|ash|sh.exe|bash.exe)
        j=$((i+1)); found=0
        while [ $j -lt $n ] && [[ ${t[$j]} == -* ]]; do
          case "${t[$j]}" in --*) ;; *c*) found=1 ;; esac
          j=$((j+1))
          [ "$found" -eq 1 ] && break
        done
        if [ "$found" -eq 1 ]; then i=$j; else break; fi ;;
      cmd|cmd.exe)
        if [ $((i+1)) -lt $n ]; then
          case "${t[$((i+1))]}" in /c|//c|/k|//k) i=$((i+2)); continue ;; esac
        fi
        break ;;
      powershell|pwsh|powershell.exe|pwsh.exe)
        j=$((i+1)); found=0
        while [ $j -lt $n ] && [[ ${t[$j]} == -* ]]; do
          case "${t[$j]}" in -c|-command|-commandwithargs) found=1 ;; esac
          j=$((j+1))
          [ "$found" -eq 1 ] && break
        done
        if [ "$found" -eq 1 ]; then i=$j; else break; fi ;;
      *)
        if [[ ${t[$i]} =~ ^[a-z_][a-z0-9_]*= ]]; then i=$((i+1)); else break; fi ;;
    esac
  done
  [ $i -ge $n ] && return 0

  local head=${t[$i]##*/}
  head=${head%.exe}
  local -a rest=()
  [ $((i+1)) -lt $n ] && rest=("${t[@]:$((i+1))}")

  case "$head" in
    terraform|tofu|terragrunt) check_tf "$head" ${rest[@]+"${rest[@]}"} ;;
    git) check_git ${rest[@]+"${rest[@]}"} ;;
    aws) check_aws ${rest[@]+"${rest[@]}"} ;;
    rm|unlink|rmdir) check_rm ${rest[@]+"${rest[@]}"} ;;
    mkfs|mkfs.*|mke2fs|mkswap|newfs|newfs_*|wipefs|fdisk|sfdisk|parted|format|diskpart)
      block "disk-format" "$head formats or repartitions a disk." "None; this is never an agent action." "$HUMAN_GATE" ;;
    dd)
      local a
      for a in ${rest[@]+"${rest[@]}"}; do
        case "$a" in of=/dev/*) block "disk-overwrite" "dd writes directly onto a device ($a)." "None; never an agent action." "$HUMAN_GATE" ;; esac
        case "$a" in of=*) is_const "${a#of=}" && gate_const "dd into ${a#of=}" ;; esac
      done ;;
    shred)
      local a
      for a in ${rest[@]+"${rest[@]}"}; do
        case "$a" in /dev/*) block "disk-overwrite" "shred on a device." "None." "$HUMAN_GATE" ;; esac
        is_const "$a" && gate_const "shred of $a"
      done ;;
    chmod|chown|chgrp)
      local a rec=0
      for a in ${rest[@]+"${rest[@]}"}; do
        case "$a" in --recursive|-r*|-*r*) rec=1 ;; esac
      done
      for a in ${rest[@]+"${rest[@]}"}; do
        case "$a" in -*) continue ;; esac
        if [ "$rec" -eq 1 ] && dangerous_target "$a"; then
          block "rm-root-home" "Recursive $head on root, home, or the whole tree." "Target the specific file." "$HUMAN_GATE"
        fi
        is_const "$a" && gate_const "$head of $a"
      done ;;
    find) check_find ${rest[@]+"${rest[@]}"} ;;
    mv|truncate|tee|touch)
      local a
      for a in ${rest[@]+"${rest[@]}"}; do
        case "$a" in -*) continue ;; esac
        is_const "$a" && gate_const "$head on $a"
      done ;;
    cp|install|ln|rsync)
      local a last=""
      for a in ${rest[@]+"${rest[@]}"}; do
        case "$a" in -*) ;; *) last=$a ;; esac
      done
      [ -n "$last" ] && is_const "$last" && gate_const "$head into $last" ;;
    sed|perl|ruby)
      local a inplace=0
      for a in ${rest[@]+"${rest[@]}"}; do
        case "$a" in -i*|--in-place*|-*i*) inplace=1 ;; esac
      done
      if [ "$inplace" -eq 1 ]; then
        for a in ${rest[@]+"${rest[@]}"}; do
          is_const "$a" && gate_const "$head in-place edit of $a"
        done
      fi ;;
  esac

  # Command runners: inspect any dangerous command embedded in their arguments.
  case "$head" in
    find|watch|parallel|ssh|su|runuser|docker|podman|kubectl|script|at|batch|flock|chroot|nsenter|gtimeout|npx|make|task)
      local k=0 m=${#rest[@]} bb
      while [ $k -lt $m ]; do
        bb=${rest[$k]##*/}
        case "${bb%.exe}" in
          terraform|tofu|terragrunt|aws|git|rm|dd|mkfs|mkfs.*|shred|sh|bash|zsh)
            analyze "${rest[@]:$k}" ;;
        esac
        k=$((k+1))
      done ;;
  esac
  return 0
}

check_bash() {
  local raw=$1 low s segstr seg
  SUBJECT=$(printf '%s' "$raw" | tr '\r\n\t' '   ' | cut -c1-300)
  low=$(lower "$raw" | tr '\r\n\t' '   ')

  case "$low" in
    *':(){'*|*':() {'*) block "fork-bomb" "Fork bomb pattern." "None." "$HUMAN_GATE" ;;
  esac

  # Remove quoting and escapes so that bash -c "...", 'ter''raform', and
  # line continuations are inspected as the shell would see them.
  s=${low//\"/}
  s=${s//\'/}
  s=${s//\\/}
  s=$(printf '%s' "$s" | sed -E 's/\$\{([a-z_][a-z0-9_]*)\}/$\1/g; s/[[:space:]]+/ /g')

  check_db "$s"
  check_tf_lexical "$s"
  check_secret_tokens "$s"
  check_redirects "$s"

  segstr=${s//\$(/;}
  local ch
  for ch in '&&' '||' '|' '&' '`' '(' ')' '{' '}'; do
    segstr=${segstr//"$ch"/;}
  done
  local -a segs=()
  IFS=';' read -r -a segs <<< "$segstr"
  for seg in ${segs[@]+"${segs[@]}"}; do
    local -a toks=()
    read -r -a toks <<< "$seg"
    [ ${#toks[@]} -eq 0 ] && continue
    analyze "${toks[@]}"
  done
}

check_file_tool() {
  local tool=$1 fp glob
  fp=$(jget tool_input.file_path tool_input.notebook_path tool_input.path)
  glob=$(jget tool_input.glob)
  SUBJECT="$tool ${fp}${glob:+ glob=$glob}"
  local p
  for p in "$fp" "$glob"; do
    [ -z "$p" ] && continue
    if is_secret_path "$p"; then
      block "secret-read" \
        "$tool on a secret path: .env files, secret directories, private keys, AWS credential files, generated credential files, or Terraform state (spec lines 383, 2714, 2721)." \
        "Reference the secret by name; runtime code reads it from Secrets Manager or role-based injection (spec line 2733). For templates, use a name without a leading .env prefix (for example env.example) holding no real values." \
        "Human architect; secrets are never read by agents."
    fi
  done
  case "$tool" in
    Edit|Write|MultiEdit|NotebookEdit)
      if [ -n "$fp" ] && is_const "$fp"; then gate_const "$tool of $fp"; fi ;;
  esac
}

# ---------------------------------------------------------------- main
if ! json_valid; then
  SUBJECT="(unparseable hook payload)"
  block "guard-self-check" \
    "The guard could not parse the hook payload (jq or python3 is required, and stdin must be a JSON object). Failing closed." \
    "Install jq (Git Bash: winget install jqlang.jq) or python3, then retry." \
    "factory-engineer maintains this hook; the human installs tools."
fi

TOOL=$(jget tool_name)
AGENT=$(lower "$(jget agent_type subagent_type agent_name agent.name)")

case "$TOOL" in
  Bash)
    check_bash "$(jget tool_input.command)" ;;
  Read|Grep|Edit|Write|MultiEdit|NotebookEdit)
    check_file_tool "$TOOL" ;;
esac
exit 0
