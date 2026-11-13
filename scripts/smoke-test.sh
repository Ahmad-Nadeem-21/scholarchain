#!/usr/bin/env bash
# smoke-test.sh -- exercises the deployed API through the SSM port forward to the INTERNAL load
# balancer: health and readiness, one bounded researcher query, the evidence of a returned claim,
# an idempotent replay, and expected error paths.
# Owner: infra-engineer (scripts/**). Run by the HUMAN with the human's SSO profile (phase-13 D-02
# item 12 and D-03 item 4: no agent has an AWS profile), after `deploy.sh verify`. The evidence file
# it writes is then handed to deploy-engineer for the deployment report.
#
# USAGE
#   bash scripts/smoke-test.sh [--env dev|staging] [--outputs-file FILE] [--local-port N]
#                              [--base-url URL] [--poll-attempts N] [--dry-run]
#   bash scripts/smoke-test.sh --help
#
# OPTIONS
#   --env ENV          dev (default) or staging. Staging is code only (README residual R2): a real
#                      staging run is refused (exit 3); --dry-run prints the commands.
#   --outputs-file F   outputs written by `deploy.sh apply` (default
#                      $SCHOLARCHAIN_OPS_DIR/<env>/outputs.json): demo_access_instance_id,
#                      alb_dns_name, alb_listener_port.
#   --local-port N     local port of the SSM port forward (default 18080; refused when already in use).
#   --base-url URL     skip the tunnel and use this base URL (for example from a runner inside the
#                      VPC). Only http:// URLs without credentials are accepted.
#   --poll-attempts N  attempts (3 seconds apart) to wait for a job result when the query answers
#                      202 (default 20).
#   --dry-run          print every command that would run (the bearer key and the Idempotency-Key
#                      are shown as <redacted> and <idempotency-key>), run none, write nothing.
#
# CHECKS (each prints ::check:: NAME PASS|FAIL; any FAIL exits 5)
#   healthz            GET /healthz is 200
#   readyz             GET /readyz is 200 and reports ready
#   auth-required      POST /v1/query without a key is 401
#   metrics-not-routed GET /metrics through the load balancer is 404 (it is never routed)
#   query-answered     POST /v1/query (SCHOLARCHAIN_SMOKE_QUESTION) is ANSWERED (200, or 202 then the
#                      job result); an ABSTAINED reply fails: the smoke test needs a real answer
#   claim-evidence     GET /v1/evidence/{id} of the first evidence id of the first claim is 200
#   idempotent-replay  the same Idempotency-Key and body replays: 200 or 202, header
#                      Idempotent-Replay: true, same queryId
#   idempotency-conflict  the same key with a different body is 409
#   missing-idempotency-key  POST /v1/query with a key but no Idempotency-Key is 400
#
# OPTIONAL DETERMINISTIC GRAPH CHECKS (LLM-free; run only when SCHOLARCHAIN_SMOKE_NODE_ID is set;
# phase-14 D-07 and D-08 item 2: they verify the data path while the LLM path is a known issue)
#   graph-node         GET /v1/graph/nodes/{id} is 200 and the body's nodeId equals the requested id
#   graph-neighbors    GET /v1/graph/nodes/{id}/neighbors?window=W is 200 and the number of coauthors
#                      (over at most 5 cursor pages) equals SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS; the
#                      neighbor ids (never names) are recorded in the evidence file
#   They run after the query checks and never change them: query-answered still FAILS on an
#   abstention. A bad node id, window or expected count is refused (exit 3) before any call.
#
# THE BEARER KEY (never printed, logged, written to disk, or put in a process argument)
#   - It is read with `aws secretsmanager get-secret-value` into a shell variable (command
#     substitution). Only the secret ID is in that command's arguments, never the value.
#   - It reaches curl as a configuration file on STDIN (`curl --config -`), written by the bash
#     builtin printf: no environment variable, no file, and nothing in any argument list, so `ps`
#     shows no key. The Idempotency-Key travels the same way (it is the secret half of a session
#     identity).
#   - Shell tracing (set -x, bash -x, BASH_XTRACEFD) is refused at start. Response bodies go to a
#     private temporary directory that is removed at exit; the evidence file written at the end
#     holds status codes and query ids only.
#   - The key must be the full token <keyId>~<secret> of a key with the query and read
#     permissions. NOTE: the API auth secret (tf:api_auth_secret_arn) stores only the SHA-256 of
#     each key, so the plain token needs its own Secrets Manager secret, set by the human (see
#     SCHOLARCHAIN_SMOKE_KEY_SECRET_ID).
#
# ENVIRONMENT VARIABLES (names only)
#   SCHOLARCHAIN_SMOKE_KEY_SECRET_ID  ID or ARN of the secret holding the plain bearer token
#                                     <keyId>~<secret> as its SecretString. Optional when the
#                                     outputs file has smoke_token_secret_arn (the dev-only container
#                                     Terraform creates, phase-13 D-03 item 3; the human writes its
#                                     value): the variable wins, else that output is used. A real
#                                     run with neither is refused.
#   SCHOLARCHAIN_SMOKE_QUESTION       REQUIRED (real run): the bounded researcher question, 1 to
#                                     300 characters from [A-Za-z0-9 .,?:;'()_-], naming a
#                                     researcher that exists in the loaded bounded data.
#   SCHOLARCHAIN_SMOKE_NODE_ID        OPTIONAL: a stable researcher id (^scr:v2:[0-9a-f]{32}$) that
#                                     enables the graph-node and graph-neighbors checks. When set,
#                                     the next two are REQUIRED (real run).
#   SCHOLARCHAIN_SMOKE_WINDOW         the graph window, YYYY-YYYY (start year not after the end year)
#   SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS  the exact coauthor count expected in that window (positive
#                                     integer, at most 9999)
#   AWS_PROFILE                       the HUMAN'S OWN IAM Identity Center (SSO) profile (phase-13 D-02
#                                     item 12, D-03 item 4: the human runs the smoke test; no agent
#                                     holds an AWS profile and there is no smoke-test role). It must
#                                     be able to read that secret and start an SSM session on the
#                                     demo-access instance. NOT the ops-read role:
#                                     scholarchain-<env>-ops-read is describe/get/list only and holds
#                                     neither secretsmanager:GetSecretValue nor ssm:StartSession.
#                                     Start the session first: aws sso login --profile <profile>.
#   SCHOLARCHAIN_OPS_DIR, SCHOLARCHAIN_AWS_TIMEOUT_S, SCHOLARCHAIN_HTTP_TIMEOUT_S (default 30)
#
# OUTPUTS
#   $SCHOLARCHAIN_OPS_DIR/<env>/smoke-<sha12>-<UTC>.txt   (check results, status codes, query id)
#
# EXIT CODES
#   0 all checks passed            2 usage error
#   3 precondition refused (staging, tracing, missing variable or tool, bad key format)
#   5 a check failed               6 a command or the tunnel timed out
#   1 unexpected failure
#
# HUMAN APPROVAL POINT
#   None beyond the deployment approval. The query is one bounded, read-only collaboration question.

set -Eeuo pipefail
# shellcheck source=lib/common.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"
sc_init smoke-test.sh "${BASH_SOURCE[0]}"
sc_refuse_xtrace

SC_ENV="dev"
OUTPUTS_FILE_ARG=""
LOCAL_PORT="18080"
BASE_URL_ARG=""
POLL_ATTEMPTS=20

while [ $# -gt 0 ]; do
  case "$1" in
    --help | -h)
      sc_help "$SC_SELF"
      trap - EXIT ERR
      exit 0
      ;;
    --env)
      [ $# -ge 2 ] || sc_usage_error "--env needs a value"
      SC_ENV="$2"
      shift 2
      ;;
    --outputs-file)
      [ $# -ge 2 ] || sc_usage_error "--outputs-file needs a path"
      OUTPUTS_FILE_ARG="$2"
      shift 2
      ;;
    --local-port)
      [ $# -ge 2 ] || sc_usage_error "--local-port needs a number"
      LOCAL_PORT="$2"
      shift 2
      ;;
    --base-url)
      [ $# -ge 2 ] || sc_usage_error "--base-url needs a URL"
      BASE_URL_ARG="$2"
      shift 2
      ;;
    --poll-attempts)
      [ $# -ge 2 ] || sc_usage_error "--poll-attempts needs a number"
      POLL_ATTEMPTS="$2"
      shift 2
      ;;
    --dry-run)
      SC_DRY_RUN=1
      shift
      ;;
    *) sc_usage_error "unknown argument '$1'" ;;
  esac
done

sc_step args
sc_require_env "$SC_ENV"
sc_refuse_staging smoke-test
printf '%s' "$LOCAL_PORT" | grep -Eq '^[0-9]{2,5}$' || sc_usage_error "--local-port must be a port number"
printf '%s' "$POLL_ATTEMPTS" | grep -Eq '^[0-9]{1,3}$' || sc_usage_error "--poll-attempts must be a small number"
if [ -n "$BASE_URL_ARG" ]; then
  printf '%s' "$BASE_URL_ARG" | grep -Eq '^http://[A-Za-z0-9.-]+(:[0-9]{1,5})?$' ||
    sc_usage_error "--base-url must look like http://host[:port] (no path, no credentials)"
fi
sc_info "environment=$SC_ENV dry_run=$SC_DRY_RUN"

sc_step preflight
sc_require_tools curl aws timeout

QUESTION="${SCHOLARCHAIN_SMOKE_QUESTION:-}"
SECRET_ID="${SCHOLARCHAIN_SMOKE_KEY_SECRET_ID:-}"
OPS="$(sc_ops_dir)"
OUTPUTS="${OUTPUTS_FILE_ARG:-$OPS/$SC_ENV/outputs.json}"
# Default of the secret ID (phase-13 D-03 item 3): the Terraform output smoke_token_secret_arn (the
# dev-only container that holds the smoke token; the human writes its value). The environment
# variable always wins.
if [ -z "$SECRET_ID" ] && [ -f "$OUTPUTS" ]; then
  SECRET_ID="$(sc_json_get "$OUTPUTS" smoke_token_secret_arn)"
  if [ -n "$SECRET_ID" ]; then
    sc_info "smoke key secret: taken from the outputs key smoke_token_secret_arn (SCHOLARCHAIN_SMOKE_KEY_SECRET_ID is unset)"
  fi
fi
if [ "$SC_DRY_RUN" = 1 ]; then
  [ -n "$QUESTION" ] || QUESTION="<researcher question>"
  [ -n "$SECRET_ID" ] || SECRET_ID="<smoke-key-secret-id>"
else
  [ -n "$QUESTION" ] || sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_QUESTION is required"
  [ -n "$SECRET_ID" ] || sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_KEY_SECRET_ID is required, or an outputs file with smoke_token_secret_arn (dev only; $OUTPUTS)"
  printf '%s' "$QUESTION" | grep -Eq "^[A-Za-z0-9 .,?:;'()_-]{1,300}$" ||
    sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_QUESTION must be 1 to 300 characters from [A-Za-z0-9 .,?:;'()_-]"
fi
printf '%s' "$SECRET_ID" | grep -Eq '^[A-Za-z0-9/_+=.@:<>-]{1,2048}$' ||
  sc_die "$SC_E_REFUSED" "the smoke key secret ID has characters outside the allowed set"

# Optional graph checks (phase-14 D-08 item 2): enabled only by SCHOLARCHAIN_SMOKE_NODE_ID.
NODE_ID="${SCHOLARCHAIN_SMOKE_NODE_ID:-}"
NODE_WINDOW="${SCHOLARCHAIN_SMOKE_WINDOW:-}"
NODE_EXPECT="${SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS:-}"
GRAPH_MAX_PAGES=5
if [ -n "$NODE_ID" ]; then
  printf '%s' "$NODE_ID" | grep -Eq '^scr:v2:[0-9a-f]{32}$' ||
    sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_NODE_ID must match ^scr:v2:[0-9a-f]{32}\$"
  if [ "$SC_DRY_RUN" = 1 ]; then
    [ -n "$NODE_WINDOW" ] || NODE_WINDOW="<window>"
    [ -n "$NODE_EXPECT" ] || NODE_EXPECT="<count>"
  else
    [ -n "$NODE_WINDOW" ] || sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_WINDOW is required when SCHOLARCHAIN_SMOKE_NODE_ID is set"
    [ -n "$NODE_EXPECT" ] || sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS is required when SCHOLARCHAIN_SMOKE_NODE_ID is set"
  fi
  if [ "$NODE_WINDOW" != "<window>" ]; then
    printf '%s' "$NODE_WINDOW" | grep -Eq '^[0-9]{4}-[0-9]{4}$' ||
      sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_WINDOW must be YYYY-YYYY"
    [ "$((10#${NODE_WINDOW%-*}))" -le "$((10#${NODE_WINDOW#*-}))" ] ||
      sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_WINDOW must have the start year first"
  fi
  if [ "$NODE_EXPECT" != "<count>" ]; then
    printf '%s' "$NODE_EXPECT" | grep -Eq '^[1-9][0-9]{0,3}$' ||
      sc_die "$SC_E_REFUSED" "SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS must be a positive integer (at most 9999)"
  fi
elif [ -n "$NODE_WINDOW" ] || [ -n "$NODE_EXPECT" ]; then
  sc_warn "SCHOLARCHAIN_SMOKE_WINDOW / SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS are ignored: SCHOLARCHAIN_SMOKE_NODE_ID is unset (graph checks skipped)"
fi
# The id has only [a-z0-9:] characters; the colons are percent-encoded in the path.
NODE_PATH="/v1/graph/nodes/${NODE_ID//:/%3A}"

# urlenc <text>: percent-encodes everything outside the unreserved set (for an opaque cursor).
urlenc() {
  local s="$1" out="" c i
  local LC_ALL=C
  for ((i = 0; i < ${#s}; i++)); do
    c="${s:i:1}"
    case "$c" in
      [A-Za-z0-9._~-]) out+="$c" ;;
      *) out+="$(printf '%%%02X' "'$c")" ;;
    esac
  done
  printf '%s' "$out"
}

SSM_TARGET="<demo-access-instance-id>"
ALB_DNS="<alb-dns-name>"
ALB_PORT="80"
if [ -z "$BASE_URL_ARG" ]; then
  sc_step outputs
  if [ -f "$OUTPUTS" ]; then
    SSM_TARGET="$(sc_json_get "$OUTPUTS" demo_access_instance_id)"
    ALB_DNS="$(sc_json_get "$OUTPUTS" alb_dns_name)"
    ALB_PORT="$(sc_json_get "$OUTPUTS" alb_listener_port)"
    [ -n "$SSM_TARGET" ] && [ -n "$ALB_DNS" ] && [ -n "$ALB_PORT" ] ||
      sc_die "$SC_E_REFUSED" "$OUTPUTS lacks demo_access_instance_id, alb_dns_name or alb_listener_port (is demo access enabled?)"
  elif [ "$SC_DRY_RUN" = 1 ]; then
    sc_warn "dry-run: outputs file $OUTPUTS not found; using placeholders"
  else
    sc_die "$SC_E_REFUSED" "outputs file $OUTPUTS not found (written by deploy.sh apply; or pass --base-url)"
  fi
  sc_safe_token "demo_access_instance_id" "$SSM_TARGET"
  sc_safe_token "alb_dns_name" "$ALB_DNS"
  sc_safe_token "alb_listener_port" "$ALB_PORT"
  BASE_URL="http://127.0.0.1:${LOCAL_PORT}"
else
  BASE_URL="$BASE_URL_ARG"
fi
COMMIT="$(sc_git_sha)"
sc_info "base_url=$BASE_URL commit=$COMMIT"

# Private temporary directory for response bodies and headers (removed at exit).
TMP_DIR=""
if [ "$SC_DRY_RUN" != 1 ]; then
  TMP_DIR="$(mktemp -d)"
  chmod 700 "$TMP_DIR"
  sc_on_cleanup "rm -rf '$TMP_DIR'"
fi

# ---------------------------------------------------------------------------------------------
# Tunnel.
# ---------------------------------------------------------------------------------------------
SSM_PID=""
if [ -z "$BASE_URL_ARG" ]; then
  sc_step tunnel
  # Refuse when something already listens on the local port (a stale forward would answer the
  # readiness probe and the checks would hit the wrong target). Probe: connect succeeds = in use.
  # A listening port connects at once; a closed port on Windows can take about a minute to fail, so the
  # probe is capped at 2 seconds and only an immediate successful connect counts as "in use".
  if [ "$SC_DRY_RUN" != 1 ] && timeout 2 bash -c 'exec 3<>"/dev/tcp/127.0.0.1/$1"' _ "$LOCAL_PORT" 2>/dev/null; then
    sc_die "$SC_E_REFUSED" "local port ${LOCAL_PORT} is already in use: stop the other process or pass --local-port N"
  fi
  PARAMS="{\"host\":[\"${ALB_DNS}\"],\"portNumber\":[\"${ALB_PORT}\"],\"localPortNumber\":[\"${LOCAL_PORT}\"]}"
  if [ "$SC_DRY_RUN" = 1 ]; then
    sc_dry_print aws ssm start-session --target "$SSM_TARGET" --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters "$PARAMS"
  else
    sc_require_tools session-manager-plugin
    printf '::exec:: %s\n' "$(sc_quote aws ssm start-session --target "$SSM_TARGET" --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters "$PARAMS")"
    aws ssm start-session --target "$SSM_TARGET" --document-name AWS-StartPortForwardingSessionToRemoteHost \
      --parameters "$PARAMS" >"$TMP_DIR/ssm.log" 2>&1 &
    SSM_PID=$!
    sc_on_cleanup "kill $SSM_PID 2>/dev/null || true"
    up=0
    for _ in $(seq 1 30); do
      if ! kill -0 "$SSM_PID" 2>/dev/null; then
        sc_die "$SC_E_FAIL" "the SSM session ended early: check the identity's ssm:StartSession permission on the demo-access instance and the session-manager-plugin"
      fi
      if curl -fsS --connect-timeout 2 --max-time 4 -o /dev/null "${BASE_URL}/healthz" 2>/dev/null; then
        up=1
        break
      fi
      sleep 2
    done
    [ "$up" = 1 ] || sc_die "$SC_E_TIMEOUT" "the port forward did not come up within 60 seconds"
    sc_info "port forward is up on 127.0.0.1:${LOCAL_PORT}"
  fi
fi

# ---------------------------------------------------------------------------------------------
# HTTP helper: the key and the Idempotency-Key go to curl on stdin only.
# ---------------------------------------------------------------------------------------------
SMOKE_TOKEN=""
HTTP_CODE=""
BODY_FILE=""
HDR_FILE=""
FAILS=0
RESULT_LINES=""
CALL_N=0

pass() {
  printf '::check:: %s PASS %s\n' "$1" "${2:-}"
  RESULT_LINES+="$1 PASS ${2:-}"$'\n'
}
fail() {
  printf '::check:: %s FAIL %s\n' "$1" "${2:-}"
  RESULT_LINES+="$1 FAIL ${2:-}"$'\n'
  FAILS=$((FAILS + 1))
}

# http_call <METHOD> <path> <auth 0|1> <idempotency-key or ""> <body-file or "">
# Sets HTTP_CODE, BODY_FILE, HDR_FILE. Retries nothing (a POST is never retried).
http_call() {
  local method="$1" path="$2" auth="$3" idem="$4" data="$5"
  CALL_N=$((CALL_N + 1))
  BODY_FILE="$TMP_DIR/body.$CALL_N"
  HDR_FILE="$TMP_DIR/hdr.$CALL_N"
  local args=(curl -sS --connect-timeout 5 --max-time "$SC_HTTP_TIMEOUT_S" -X "$method"
    -o "$BODY_FILE" -D "$HDR_FILE" -w '%{http_code}' --config - --url "${BASE_URL}${path}")
  if [ -n "$data" ]; then
    args+=(-H 'Content-Type: application/json' --data-binary "@${data}")
  fi
  local cfg=""
  if [ "$auth" = 1 ]; then
    cfg+="header = \"Authorization: Bearer ${SMOKE_TOKEN}\""$'\n'
  fi
  if [ -n "$idem" ]; then
    cfg+="header = \"Idempotency-Key: ${idem}\""$'\n'
  fi
  local rc=0
  HTTP_CODE="$(printf '%s' "$cfg" | "${args[@]}")" || rc=$?
  cfg=""
  if [ "$rc" -eq 28 ]; then
    sc_die "$SC_E_TIMEOUT" "curl timed out: $method $path"
  elif [ "$rc" -ne 0 ]; then
    HTTP_CODE="000"
    sc_warn "curl failed (exit $rc): $method $path"
  fi
}

dry_http() {
  local name="$1" method="$2" path="$3" auth="$4" idem="$5" data="$6"
  local note="config on stdin:"
  [ "$auth" = 1 ] && note+=" header = \"Authorization: Bearer <redacted>\""
  [ -n "$idem" ] && note+=" header = \"Idempotency-Key: <idempotency-key>\""
  [ "$auth" != 1 ] && [ -z "$idem" ] && note+=" (empty)"
  local cmd=(curl -sS --connect-timeout 5 --max-time "$SC_HTTP_TIMEOUT_S" -X "$method" -o '<body>' -D '<headers>' -w '%{http_code}' --config - --url "${BASE_URL}${path}")
  [ -n "$data" ] && cmd+=(-H 'Content-Type: application/json' --data-binary "@<request-body>")
  printf '::dry-run:: [%s] %s   (%s)\n' "$name" "$(sc_quote "${cmd[@]}")" "$note"
}

# header_has <name-regex> <value-regex> <file>
header_has() {
  tr -d '\r' <"$3" | grep -Eiq "^$1:[[:space:]]*$2[[:space:]]*\$"
}

# json_string <field> <file>: first string value of a field in a compact JSON body.
json_string() {
  grep -oE "\"$1\"[[:space:]]*:[[:space:]]*\"[^\"]+\"" "$2" | head -n 1 | sed -E 's/^"[^"]+"[[:space:]]*:[[:space:]]*"//; s/"$//' || true
}

# ---------------------------------------------------------------------------------------------
# Checks.
# ---------------------------------------------------------------------------------------------
IDEM_KEY="smoke-${COMMIT:0:12}-$(date -u +%s)-${RANDOM}${RANDOM}"
QUERY_BODY=""
if [ "$SC_DRY_RUN" != 1 ]; then
  QUERY_BODY="$TMP_DIR/query.json"
  printf '{"question":"%s","mode":"sync"}' "$QUESTION" >"$QUERY_BODY"
  printf '{"question":"%s","mode":"async"}' "$QUESTION" >"$TMP_DIR/query-other.json"
fi

if [ "$SC_DRY_RUN" = 1 ]; then
  sc_step health
  dry_http healthz GET /healthz 0 "" ""
  dry_http readyz GET /readyz 0 "" ""
  sc_step errors-without-key
  dry_http auth-required POST /v1/query 0 "" "x"
  dry_http metrics-not-routed GET /metrics 0 "" ""
  sc_step fetch-key
  sc_dry_print aws secretsmanager get-secret-value --secret-id "$SECRET_ID" --query SecretString --output text
  sc_info "dry-run: the value would be held in a shell variable only, never printed or written"
  sc_step query
  dry_http query-answered POST /v1/query 1 "$IDEM_KEY" "x"
  dry_http claim-evidence GET "/v1/evidence/<first-evidence-id>" 1 "" ""
  sc_step idempotency
  dry_http idempotent-replay POST /v1/query 1 "$IDEM_KEY" "x"
  dry_http idempotency-conflict POST /v1/query 1 "$IDEM_KEY" "x"
  dry_http missing-idempotency-key POST /v1/query 1 "" "x"
  if [ -n "$NODE_ID" ]; then
    sc_step graph
    dry_http graph-node GET "$NODE_PATH" 1 "" ""
    dry_http graph-neighbors GET "${NODE_PATH}/neighbors?window=${NODE_WINDOW}" 1 "" ""
    sc_info "dry-run: graph-neighbors expects $NODE_EXPECT coauthors; follows at most $GRAPH_MAX_PAGES pages with &cursor=<next>"
  else
    sc_info "dry-run: graph checks skipped (SCHOLARCHAIN_SMOKE_NODE_ID is unset)"
  fi
  sc_info "dry-run: would write $OPS/$SC_ENV/smoke-${COMMIT:0:12}-<UTC>.txt"
  exit 0
fi

sc_step health
http_call GET /healthz 0 "" ""
if [ "$HTTP_CODE" = 200 ]; then pass healthz "status=200"; else fail healthz "status=$HTTP_CODE"; fi
http_call GET /readyz 0 "" ""
if [ "$HTTP_CODE" = 200 ] && grep -q 'ready' "$BODY_FILE"; then pass readyz "status=200"; else fail readyz "status=$HTTP_CODE"; fi

sc_step errors-without-key
http_call POST /v1/query 0 "" "$QUERY_BODY"
if [ "$HTTP_CODE" = 401 ]; then pass auth-required "status=401"; else fail auth-required "status=$HTTP_CODE (expected 401)"; fi
http_call GET /metrics 0 "" ""
if [ "$HTTP_CODE" = 404 ]; then pass metrics-not-routed "status=404"; else fail metrics-not-routed "status=$HTTP_CODE (expected 404)"; fi

sc_step fetch-key
# The value stays in this variable. Only the secret ID is an argument.
SMOKE_TOKEN="$(sc_timeout "$SC_AWS_TIMEOUT_S" aws secretsmanager get-secret-value --secret-id "$SECRET_ID" --query SecretString --output text)" ||
  sc_die "$SC_E_REFUSED" "could not read the smoke key secret (check SCHOLARCHAIN_SMOKE_KEY_SECRET_ID and the identity)"
sc_on_cleanup 'SMOKE_TOKEN=""'
if ! printf '%s' "$SMOKE_TOKEN" | grep -Eq '^[A-Za-z0-9][A-Za-z0-9._:@-]{0,63}~[A-Za-z0-9_-]{32,128}$'; then
  SMOKE_TOKEN=""
  sc_die "$SC_E_REFUSED" "the secret is not a bearer token of the form <keyId>~<secret> (the value is not shown)"
fi
sc_info "bearer key loaded into memory (value not shown)"

sc_step query
QUERY_ID=""
http_call POST /v1/query 1 "$IDEM_KEY" "$QUERY_BODY"
ANSWER_FILE="$BODY_FILE"
case "$HTTP_CODE" in
  200) ;;
  202)
    JOB_ID="$(json_string jobId "$BODY_FILE")"
    if ! printf '%s' "$JOB_ID" | grep -Eq '^[A-Za-z0-9:._~@-]{1,200}$'; then
      fail query-answered "202 without a usable jobId"
      JOB_ID=""
    fi
    attempt=0
    while [ -n "$JOB_ID" ] && [ "$attempt" -lt "$POLL_ATTEMPTS" ]; do
      attempt=$((attempt + 1))
      sleep 3
      http_call GET "/v1/jobs/${JOB_ID}/result" 1 "" ""
      [ "$HTTP_CODE" = 200 ] && break
      [ "$HTTP_CODE" = 202 ] || break
    done
    ANSWER_FILE="$BODY_FILE"
    ;;
esac
if [ "$HTTP_CODE" = 200 ] && grep -Eq '"status"[[:space:]]*:[[:space:]]*"ANSWERED"' "$ANSWER_FILE"; then
  QUERY_ID="$(json_string queryId "$ANSWER_FILE")"
  pass query-answered "status=200 queryId=${QUERY_ID:-unknown}"
elif [ "$HTTP_CODE" = 200 ] && grep -Eq '"status"[[:space:]]*:[[:space:]]*"ABSTAINED"' "$ANSWER_FILE"; then
  # abstention.reasonCode is a closed enum (upper-case words and underscores), safe to log; anything
  # else is not printed.
  ABSTAIN_CODE="$(grep -oE '"reasonCode"[[:space:]]*:[[:space:]]*"[A-Z][A-Z0-9_]{0,63}"' "$ANSWER_FILE" | head -n 1 | sed -E 's/.*:[[:space:]]*"//; s/"$//' || true)"
  fail query-answered "ABSTAINED reasonCode=${ABSTAIN_CODE:-unknown}: the question needs an answer backed by evidence (data not loaded, name not resolved, or a pipeline problem)"
else
  fail query-answered "status=$HTTP_CODE"
fi

sc_step claim-evidence
EVIDENCE_ID="$(grep -oE '"evidenceIds"[[:space:]]*:[[:space:]]*\[[[:space:]]*"[^"]+"' "$ANSWER_FILE" 2>/dev/null | head -n 1 | grep -oE '"[^"]+"$' | tr -d '"' || true)"
if printf '%s' "$EVIDENCE_ID" | grep -Eq '^[A-Za-z0-9:._~@-]{1,200}$'; then
  http_call GET "/v1/evidence/${EVIDENCE_ID}" 1 "" ""
  if [ "$HTTP_CODE" = 200 ]; then pass claim-evidence "status=200"; else fail claim-evidence "status=$HTTP_CODE"; fi
else
  fail claim-evidence "the answer has no usable evidence id on its claims"
fi

sc_step idempotency
http_call POST /v1/query 1 "$IDEM_KEY" "$QUERY_BODY"
REPLAY_ID="$(json_string queryId "$BODY_FILE")"
if { [ "$HTTP_CODE" = 200 ] || [ "$HTTP_CODE" = 202 ]; } && header_has 'idempotent-replay' 'true' "$HDR_FILE"; then
  if [ -n "$QUERY_ID" ] && [ -n "$REPLAY_ID" ] && [ "$QUERY_ID" != "$REPLAY_ID" ]; then
    fail idempotent-replay "replayed with a different queryId"
  else
    pass idempotent-replay "status=$HTTP_CODE Idempotent-Replay=true"
  fi
else
  fail idempotent-replay "status=$HTTP_CODE and no Idempotent-Replay: true header"
fi
http_call POST /v1/query 1 "$IDEM_KEY" "$TMP_DIR/query-other.json"
if [ "$HTTP_CODE" = 409 ]; then pass idempotency-conflict "status=409"; else fail idempotency-conflict "status=$HTTP_CODE (expected 409)"; fi
http_call POST /v1/query 1 "" "$QUERY_BODY"
if [ "$HTTP_CODE" = 400 ]; then pass missing-idempotency-key "status=400"; else fail missing-idempotency-key "status=$HTTP_CODE (expected 400)"; fi

if [ -n "$NODE_ID" ]; then
  sc_step graph
  http_call GET "$NODE_PATH" 1 "" ""
  if [ "$HTTP_CODE" != 200 ]; then
    fail graph-node "status=$HTTP_CODE (expected 200) nodeId=$NODE_ID"
  else
    GOT_ID="$(json_string nodeId "$BODY_FILE")"
    if [ "$GOT_ID" = "$NODE_ID" ]; then
      pass graph-node "status=200 nodeId=$GOT_ID"
    else
      fail graph-node "status=200 but the body's nodeId is not the requested id"
    fi
  fi

  NB_COUNT=0
  NB_IDS=""
  NB_PAGES=0
  NB_CURSOR=""
  NB_STATUS=200
  NB_MORE=0
  while :; do
    NB_PATH="${NODE_PATH}/neighbors?window=${NODE_WINDOW}"
    [ -z "$NB_CURSOR" ] || NB_PATH+="&cursor=$(urlenc "$NB_CURSOR")"
    http_call GET "$NB_PATH" 1 "" ""
    NB_PAGES=$((NB_PAGES + 1))
    if [ "$HTTP_CODE" != 200 ]; then
      NB_STATUS="$HTTP_CODE"
      break
    fi
    page_n="$(grep -oE '"edgeId"[[:space:]]*:' "$BODY_FILE" | wc -l | tr -d '[:space:]' || true)"
    NB_COUNT=$((NB_COUNT + page_n))
    # The first nodeId of the body is the requested node; the rest are coauthors (ids only).
    page_ids="$(grep -oE '"nodeId"[[:space:]]*:[[:space:]]*"[^"]+"' "$BODY_FILE" | tail -n +2 | sed -E 's/^"nodeId"[[:space:]]*:[[:space:]]*"//; s/"$//' | tr '\n' ',' || true)"
    NB_IDS+="$page_ids"
    NB_CURSOR="$(json_string next "$BODY_FILE")"
    [ -n "$NB_CURSOR" ] || break
    if [ "$NB_PAGES" -ge "$GRAPH_MAX_PAGES" ]; then
      NB_MORE=1
      break
    fi
  done
  NB_IDS="${NB_IDS%,}"
  if [ "$NB_STATUS" != 200 ]; then
    fail graph-neighbors "status=$NB_STATUS (expected 200) window=$NODE_WINDOW page=$NB_PAGES"
  elif [ "$NB_MORE" = 1 ]; then
    fail graph-neighbors "more than $GRAPH_MAX_PAGES pages for window=$NODE_WINDOW (count so far $NB_COUNT)"
  elif [ "$NB_COUNT" -eq "$NODE_EXPECT" ]; then
    pass graph-neighbors "status=200 window=$NODE_WINDOW count=$NB_COUNT pages=$NB_PAGES neighborIds=$NB_IDS"
  else
    fail graph-neighbors "status=200 window=$NODE_WINDOW count=$NB_COUNT expected=$NODE_EXPECT pages=$NB_PAGES neighborIds=$NB_IDS"
  fi
fi

SMOKE_TOKEN=""

sc_step evidence-file
mkdir -p "$OPS/$SC_ENV"
RESULT_FILE="$OPS/$SC_ENV/smoke-${COMMIT:0:12}-$(sc_utc_stamp).txt"
{
  printf 'environment=%s\ncommit=%s\nutc=%s\nbase_url=%s\nfailures=%s\n' "$SC_ENV" "$COMMIT" "$(sc_utc_iso)" "$BASE_URL" "$FAILS"
  printf '%s' "$RESULT_LINES"
} >"$RESULT_FILE"
sc_info "wrote $RESULT_FILE"

if [ "$FAILS" -gt 0 ]; then
  sc_die "$SC_E_VERIFY" "$FAILS smoke check(s) failed"
fi
sc_info "all smoke checks passed"
