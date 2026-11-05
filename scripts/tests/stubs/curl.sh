#!/usr/bin/env bash
# Stub curl for scripts/tests/run-fixtures.sh. Serves canned API responses. It logs its argument
# list and whether the configuration read from stdin carried an Authorization and an
# Idempotency-Key header, and NEVER logs the stdin content.
printf 'curl %s\n' "$*" >>"${STUB_LOG:?}"

out="" hdr="" url="" method="GET" data="" cfg=0
args=("$@")
i=0
while [ $i -lt ${#args[@]} ]; do
  a="${args[$i]}"
  case "$a" in
    -o) out="${args[$((i + 1))]}"; i=$((i + 1)) ;;
    -D) hdr="${args[$((i + 1))]}"; i=$((i + 1)) ;;
    --url) url="${args[$((i + 1))]}"; i=$((i + 1)) ;;
    -X) method="${args[$((i + 1))]}"; i=$((i + 1)) ;;
    --data-binary) data="${args[$((i + 1))]#@}"; i=$((i + 1)) ;;
    --config | -K) cfg=1; i=$((i + 1)) ;;
  esac
  i=$((i + 1))
done

auth=0 idem=""
if [ "$cfg" = 1 ]; then
  conf="$(cat)"
  if printf '%s' "$conf" | grep -Fq "Authorization: Bearer ${STUB_TOKEN:?}"; then auth=1; fi
  idem="$(printf '%s\n' "$conf" | sed -n 's/^header = "Idempotency-Key: \(.*\)"$/\1/p' | head -n 1)"
  conf=""
fi
printf 'curl-config auth=%s idempotency_key_present=%s\n' "$auth" "$([ -n "$idem" ] && echo 1 || echo 0)" >>"$STUB_LOG"

path="${url#http://127.0.0.1:*}"
path="/${path#*/}"
code=404
body='{"error":"NOT_FOUND"}'
extra=""

case "$method $path" in
  "GET /healthz") code=200 body='{"status":"ok"}' ;;
  "GET /readyz") code=200 body='{"status":"ready"}' ;;
  "GET /metrics") code=404 ;;
  "POST /v1/query")
    if [ "$auth" != 1 ]; then
      code=401 body='{"error":"UNAUTHORIZED"}'
    elif [ -z "$idem" ]; then
      code=400 body='{"error":"VALIDATION_FAILED"}'
    else
      state="${STUB_STATE_DIR:?}/idem.$(printf '%s' "$idem" | tr -c 'A-Za-z0-9' '_')"
      digest="$(cksum <"$data" | cut -d' ' -f1)"
      if [ ! -f "$state" ]; then
        printf '%s' "$digest" >"$state"
        code=200
        if [ "${STUB_ABSTAIN:-0}" = 1 ]; then
          body='{"queryId":"qi:v1:00000000000000000000000000000001","status":"ABSTAINED","abstention":{"reasonCode":"NO_EVIDENCE"}}'
        else
          body='{"queryId":"qi:v1:00000000000000000000000000000001","status":"ANSWERED","claims":[{"claimId":"c1","text":"t","evidenceIds":["ev:v1:abc123"]}],"evidenceIds":["ev:v1:abc123"]}'
        fi
      elif [ "$(cat "$state")" = "$digest" ]; then
        code=200
        extra="Idempotent-Replay: true"
        body='{"queryId":"qi:v1:00000000000000000000000000000001","status":"ANSWERED"}'
      else
        code=409 body='{"error":"IDEMPOTENCY_CONFLICT"}'
      fi
    fi
    ;;
  "GET /v1/evidence/"*)
    if [ "$auth" = 1 ]; then code=200 body='{"evidenceId":"ev:v1:abc123"}'; else code=401; fi
    ;;
esac

if [ -n "$hdr" ]; then
  {
    printf 'HTTP/1.1 %s X\r\n' "$code"
    printf 'Content-Type: application/json\r\n'
    [ -z "$extra" ] || printf '%s\r\n' "$extra"
    printf '\r\n'
  } >"$hdr"
fi
if [ -n "$out" ]; then
  printf '%s' "$body" >"$out"
fi
printf '%s' "$code"
