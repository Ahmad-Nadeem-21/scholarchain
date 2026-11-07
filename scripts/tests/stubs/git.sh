#!/usr/bin/env bash
# Stub git for scripts/tests/run-fixtures.sh. Answers only the read-only forms the scripts use.
printf 'git %s\n' "$*" >>"${STUB_LOG:?}"
args=("$@")
# Drop a leading -C <dir>.
if [ "${args[0]:-}" = "-C" ]; then
  args=("${args[@]:2}")
fi
case "${args[0]:-}" in
  rev-parse)
    printf '%s\n' "${STUB_GIT_SHA:-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa}"
    ;;
  status)
    # Test hook: STUB_GIT_HOOK names a script that runs at the first clean-tree check. The gated
    # scripts take their approval snapshot BEFORE that check, so the hook models a file being
    # swapped after the approval artifacts were copied (review 02, M2).
    if [ -n "${STUB_GIT_HOOK:-}" ] && [ -f "$STUB_GIT_HOOK" ]; then
      bash "$STUB_GIT_HOOK" >/dev/null 2>&1 || true
    fi
    if [ "${STUB_GIT_DIRTY:-0}" = 1 ]; then
      echo " M scripts/plan.sh"
    fi
    ;;
  ls-files)
    # run-experiment.sh: is the manifest tracked? (git ls-files --error-unmatch)
    # STUB_GIT_UNTRACKED_MATCH=<text> makes only the paths containing the text untracked.
    if [ "${STUB_GIT_UNTRACKED:-0}" = 1 ]; then exit 1; fi
    if [ -n "${STUB_GIT_UNTRACKED_MATCH:-}" ] && [[ "$*" == *"$STUB_GIT_UNTRACKED_MATCH"* ]]; then exit 1; fi
    ;;
  diff)
    # run-experiment.sh: does the manifest equal HEAD? (git diff --quiet HEAD -- path)
    # STUB_GIT_MODIFIED_MATCH=<text> makes only the paths containing the text modified.
    if [ "${STUB_GIT_MODIFIED:-0}" = 1 ]; then exit 1; fi
    if [ -n "${STUB_GIT_MODIFIED_MATCH:-}" ] && [[ "$*" == *"$STUB_GIT_MODIFIED_MATCH"* ]]; then exit 1; fi
    ;;
  check-ignore)
    if [ "${STUB_GIT_IGNORED:-1}" = 1 ]; then exit 0; else exit 1; fi
    ;;
esac
exit 0
