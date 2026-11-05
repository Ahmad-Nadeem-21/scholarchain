#!/usr/bin/env bash
# Stub cygpath for scripts/tests/run-fixtures.sh. `cygpath -w PATH` prints a Windows-style path
# (STUB_CYGPATH_OUT overrides the whole answer, STUB_CYGPATH_FAIL=1 makes it fail) and logs it.
printf 'cygpath %s\n' "$*" >>"${STUB_LOG:?}"
[ "${STUB_CYGPATH_FAIL:-0}" = 1 ] && exit 1
if [ "${1:-}" = "-w" ] && [ $# -eq 2 ]; then
  if [ -n "${STUB_CYGPATH_OUT:-}" ]; then
    printf '%s\n' "$STUB_CYGPATH_OUT"
  else
    printf 'C:\stub%s\n' "$(printf '%s' "$2" | sed 's|/|\|g')"
  fi
  exit 0
fi
exit 2
