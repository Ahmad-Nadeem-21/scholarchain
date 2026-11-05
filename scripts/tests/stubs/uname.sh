#!/usr/bin/env bash
# Stub uname for scripts/tests/run-fixtures.sh. STUB_UNAME (when set) is printed for `uname -s`;
# any other call, or no STUB_UNAME, is answered by the real uname.
if [ -n "${STUB_UNAME:-}" ] && [ "${1:-}" = "-s" ]; then
  printf '%s\n' "$STUB_UNAME"
  exit 0
fi
exec "$(PATH="${STUB_REAL_PATH:-/usr/bin:/bin}" command -v uname)" "$@"
