# Phase 7 D-10 item 0: factory-engineer (revert the `sbt --client` allow entries)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. Authority: `decisions.md` D-10 item 0.

## Status

- STATUS: COMPLETE. OWNER: factory-engineer.
- Ratification: **PENDING HUMAN RATIFICATION** (live change, escalation rule 1).
- The harness flagged the report as instruction-shaped because it discusses settings and permissions, which was the subject of this work order. The report contained no directives to the orchestrator.

## Change

`.claude/settings.json`, working tree only: the six `permissions.allow` entries `Bash(sbt --client compile|test|check|Test/compile|scalafmtCheckAll|shutdown)` were removed. Diff: 1 file, 6 deletions. Nothing else changed.

- This narrows permissions.
- All 42 floor deny rules are still present.
- The hook routes, including SessionStart and Notification, are unchanged.
- No other constitutional file was touched.

## Checks

- **JSON parse.** `python -m json.tool` and `py -3 -m json.tool` both exit 0.
  - `python3` and `jq` are not installed on this machine (exit 127).
  - As a result, the existing allow entry `Bash(python3 -m json.tool ...)` cannot run here.
- **`validate-agent-files.sh`.** Exit 0: "all checks passed (4 warning(s))". The 4 warnings existed before: the MCP servers github, aws-api, terraform and aws-docs are unpinned (decision 6, human).
- **`guard-selftest.sh`.** Exit 0: "436 passed, 0 mismatched".

## Orchestrator verification (2026-10-20)

- `git diff --stat -- .claude/settings.json` shows 6 deletions.
- The working tree now contains 0 `sbt --client` entries. The index (`git show :.claude/settings.json`) still contains 6.

## Manual action (human)

- Re-stage `.claude/settings.json`. Its status is `MM`, and the index still holds the six entries.
- Ratify the change at the phase-close review (`constitutional-files-pending.md` row 12).
- Optional: install `python3` or `jq`, or ratify a `python -m json.tool` allow entry.
