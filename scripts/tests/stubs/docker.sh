#!/usr/bin/env bash
# Stub docker for scripts/tests/run-fixtures.sh. Makes no call to anything.
printf 'docker %s\n' "$*" >>"${STUB_LOG:?}"
case "${1:-}" in
  login)
    # The password must arrive on stdin. Record only its length, never the content.
    n="$(wc -c)"
    printf 'docker login stdin-bytes=%s\n' "$((n + 0))" >>"$STUB_LOG"
    echo "Login Succeeded"
    ;;
  tag) ;;
  push)
    touch "${STUB_STATE_DIR:?}/pushed"
    echo "pushed"
    ;;
esac
