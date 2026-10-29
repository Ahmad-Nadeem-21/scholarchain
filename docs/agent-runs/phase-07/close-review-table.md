# Phase 7 close: review table of control files (D-42 item 3)

Prepared by the orchestrator on 2026-10-29. Each recommendation is the orchestrator's; every decision is the human's.

**Basis.**
- I read the staged content of every file I did not already know, with `git show :<path>` and `git diff --cached`.
- No file was changed, staged or reverted.
- The rows cover all of `close-checklist.md` section 1 and `constitutional-files-pending.md` items 1 to 14 plus its "Related" row. Rows that cover the same file are merged.

| # | File / change (pending rows) | Recommend | Reason |
|---|---|---|---|
| 1 | `docs/agents.md`: MCP grants table, four to six servers, +metals, +context7 (D-07) | **Confirm** | Ratified in-session (D-07). The grants are read-only and documentation-only. The metals scalafix and format tools, which rewrite source, are explicitly not granted. |
| 2 | `.mcp.json` (+22 lines, D-07) | **Confirm** | Ratified (D-07). The validator still gives 4 MCP pinning warnings. Version pinning is the human's prerequisite (decision 6). |
| 3 | `.claude/mcp-trust.md` (+44 lines, D-07) | **Confirm** | Ratified (D-07). It is the trust-boundary record that goes with `.mcp.json`. |
| 4 | `.claude/hooks/validate-agent-files.sh`: the tool-name regex accepts `-` (D-07) | **Confirm** | Ratified (D-07). It is needed for the metals tool names (`compile-file` and others). It narrows nothing else. |
| 5 | `tools:` lines of 10 agents (D-07) | **Confirm** | Ratified (D-07). They match the `docs/agents.md` grant table exactly (the validator checks this). |
| 6 | `model:` lines of 18 agents (pending items 1-9; D-26, D-27) | **Confirm the working tree, and re-stage 5 files** (domain, entity-resolution, infra, spark, test) | This is your own decision: opus for code-reviewer, factory-engineer and incident-responder; sonnet for the other 15. The index still holds `opus` for those 5. The working tree matches D-27. |
| 7 | `.claude/skills/ratify-phase/SKILL.md`, `.claude/skills/repair-loop/SKILL.md` (D-07) | **Confirm, and give the path an owner** | Ratified by name in D-07. But **`.claude/skills/**` is not in the ownership map**: factory-engineer's row lists agents, hooks, commands, settings, mcp-trust and `.mcp.json`. That is an ownership gap (escalation rule 7). factory-engineer should propose adding `.claude/skills/**` to its row, for your ratification. |
| 8 | `.claude/skills/ratify-phase/preflight.sh` (pending item 13, not named in D-07) | **Confirm, with a note** | Read in full. It is read-only, as it says ("Never writes any file"). It runs `verify-tests-ran.sh --check` and `validate-agent-files.sh` and checks the evidence folder. **Note:** run on Phase 7 it would report about 29 FAILs, because none of the `repair-*.md` files has a `## Outcome` heading. It would also warn that `commands.md` is missing. Those are conventions it expects but the record never adopted. Treat its output as advisory, or have factory-engineer align it later. Covered by the same ownership gap as row 7. |
| 9 | `.claude/hooks/session-start.sh` (pending item 11) | **Confirm only without the warm-sbt block. Until factory-engineer edits it, confirm as is, because the block is opt-in and off by default.** | Read in full. It is read-only and always exits 0, and it prints the status block you see each session. **But** its optional `SCHOLARCHAIN_WARM_SBT=1` branch starts a background `sbt --client` server. That contradicts D-10 (plain sbt, one JVM). Its "prefer the Metals MCP tools" line is guidance only. Route removal of the warm-sbt branch to factory-engineer, tested against `guard-selftest.sh` (escalation rule 1). |
| 10 | `.claude/hooks/notify.sh` (pending item 10) | **Your preference: confirm if you want Windows tray notifications, otherwise revert** | Read in full. It always exits 0, can be turned off with `SCHOLARCHAIN_NO_NOTIFY=1`, and limits the message to `[A-Za-z0-9 .,:;()_/-]` with a 200-character cap before passing it into a single-quoted PowerShell literal. I see no injection path. It does launch `powershell.exe`. The project denies PowerShell to **agent tool calls**, and a harness hook is not one, but it is still a PowerShell path under `.claude/hooks/`. It adds nothing to safety. |
| 11 | `.claude/settings.json`: 6 `Bash(sbt --client …)` allow entries (staged) | **Revert. The working tree already does this: re-stage it.** | D-10 item 0 is your decision (one-JVM rule). |
| 12 | `.claude/settings.json`: allow `bash -n` and `shellcheck` on the 2 new hooks, and `bash .claude/hooks/verify-tests-ran.sh --check` | **Confirm** | Read-only checks. They pre-approve no write. The `--check` entry is the command CLAUDE.md requires the orchestrator to run. |
| 13 | `.claude/settings.json`: SessionStart and Notification hook routes | **Follow rows 9 and 10.** Keep a route only if you keep its hook. | Both wrappers strip CR, use `timeout -k 2 25`, and `exit 0`, so they cannot block or loosen a floor check. They were never tested against `guard-selftest.sh` before being written (`constitutional-files-pending.md`, possible conflicts). They are not floor changes. |
| 14 | `.github/workflows/check.yml` (pending item 14) | **Confirm, with an infra-engineer follow-up to pin the actions to commit SHAs** | Read in full. `contents: read`, no secrets, no cloud credentials. It calls only `scripts/check.sh`, as `docs/agents.md` requires. It uses floating major tags (`actions/checkout@v4`, `actions/setup-java@v4`, `sbt/setup-sbt@v1`), which goes against the "every version pinned" rule. It is in infra-engineer's territory, and no agent wrote it. **Note:** the local `sbt check` takes about 30 minutes, and the job's `timeout-minutes` is 60. |
| 15 | `scripts/check.sh` (pending "Related" row) | **Confirm** | Read in full: `set -euo pipefail` and `exec sbt -batch check`. It matches the spec name, needs no AWS, and has no agent operator (decision 5). It is in infra-engineer's territory, and no agent wrote it. |
| 16 | `scripts/cleanup-inventory.md` (untracked; D-06 item e) | **Confirm and stage with the phase** | infra-engineer output for D-06 item e (the `<checkpointDir>/run=*` cleanup inventory). It is documentation only, with no AWS calls. |

## Follow-ups these recommendations imply (none started)

- **factory-engineer:**
  - an ownership amendment for `.claude/skills/**` (rows 7 and 8);
  - remove the warm-sbt branch from `session-start.sh` (row 9);
  - optionally align `preflight.sh` with this repository's evidence conventions (row 8);
  - the guard false-block list from the backlog, including the 2026-10-29 `iconv` plus marker-path over-block.

  Each is a constitutional change, and needs your ratification and a restart.
- **infra-engineer:** pin the GitHub Actions to SHAs (row 14). Phase 12, or earlier if you keep the workflow.
