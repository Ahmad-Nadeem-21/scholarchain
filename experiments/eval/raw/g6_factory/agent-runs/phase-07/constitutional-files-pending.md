# Phase 7: constitutional and control files changed but not named in D-07

The orchestrator assembled this list on 2026-10-19 at the human's request (D-09 item 12). It is a read-only inventory. No file was changed.

## How the list was made

- **Method:** `git status --short`, `git diff --cached --stat` and `git diff --cached` over `.claude`, `.github`, `.mcp.json` and `docs/agents.md`.
- **Index state:** every change below is **staged**. There are no unstaged changes in these paths.
- **Who staged them:** no agent in this session staged or wrote these files. Subagents never stage. The orchestrator did not either.

## What D-07 already covers

D-07 names these changes (the metals and context7 MCP grants):

- `docs/agents.md` (MCP grants table, now listing six servers)
- `.mcp.json`
- `.claude/mcp-trust.md`
- the `tools:` lines of 10 agent files: build-engineer, dependency-updater, domain-engineer, entity-resolution-engineer, hadoop-engineer, rag-engineer, service-engineer, spark-engineer, storage-engineer and test-engineer
- the `.claude/hooks/validate-agent-files.sh` regex
- `.claude/skills/ratify-phase/` and `.claude/skills/repair-loop/`

## Not named in D-07: confirm or revert each

| # | File | Index status | Change (staged) | Notes |
|---|---|---|---|---|
| 1 | `.claude/agents/code-reviewer.md` | M | adds the frontmatter line `model: opus` | Not in D-07. |
| 2 | `.claude/agents/dataset-engineer.md` | M | adds `model: opus` | Not in D-07. |
| 3 | `.claude/agents/deploy-engineer.md` | M | adds `model: opus` | Not in D-07. |
| 4 | `.claude/agents/documentation-engineer.md` | M | adds `model: opus` | Not in D-07. |
| 5 | `.claude/agents/experiment-engineer.md` | M | adds `model: opus` | Not in D-07. |
| 6 | `.claude/agents/factory-engineer.md` | M | adds `model: opus` | Not in D-07. |
| 7 | `.claude/agents/incident-responder.md` | M | adds `model: opus` | Not in D-07. |
| 8 | `.claude/agents/infra-engineer.md` | M | adds `model: opus` | Not in D-07. |
| 9 | The 10 agent files listed under D-07 | M | **also** add `model: opus` (each shows 2 insertions and 1 deletion: the D-07 `tools:` line plus `model: opus`) | The `model:` line is not in D-07. The `tools:` line is. |
| 10 | `.claude/hooks/notify.sh` | A (new) | 41 lines | New Notification hook. Mechanically live once `settings.json` routes it. |
| 11 | `.claude/hooks/session-start.sh` | A (new) | 50 lines | New SessionStart hook. Mechanically live. |
| 12 | `.claude/settings.json` | M | +36/−1. Adds `permissions.allow` entries: `Bash(sbt --client compile\|test\|check\|Test/compile\|scalafmtCheckAll\|shutdown)`, `bash -n` and `shellcheck` on both new hooks, `Bash(bash .claude/hooks/verify-tests-ran.sh --check)`. Adds `SessionStart` (matcher `startup\|resume\|clear\|compact`) and `Notification` hook routes, each wrapped in `bash -c` with CR-stripping, `timeout -k 2 25` and `exit 0`. | A security-relevant permission and hook change (escalation rule 3). Hook routing is mechanically live. |
| 13 | `.claude/skills/ratify-phase/preflight.sh` | A (new) | 56 lines | A script inside a skill directory. D-07 named the directory, but this is an executable script. Confirm it explicitly. |
| 14 | `.github/workflows/check.yml` | A (new) | 32 lines | Not a constitutional file. Under `docs/agents.md`, `.github/workflows/**` belongs to **infra-engineer**, and each workflow may call only `scripts/**`. |

## Resolution of the `model:` rows (items 1-9), 2026-10-24

- **Decision.** Human decision D-26 item 0: implementing agents on Sonnet, code-reviewer on Opus.
- **Index at the start of the resume session.** 10 agents were staged as `sonnet` and 8 as `opus`, not "all opus" as the table above says.
- **Change.** factory-engineer changed the working tree. It edited only line 5 (`model: opus` to `model: sonnet`) in domain-engineer, entity-resolution-engineer, factory-engineer, incident-responder, infra-engineer, spark-engineer and test-engineer.
- **Verification.** `validate-agent-files.sh` exited 0, with 4 pre-existing MCP pinning warnings. The orchestrator verified the result: only `code-reviewer.md` holds `model: opus`, and `git diff --stat .claude/agents` shows these 7 files with 1 line changed each.
- **Pending.** Human confirmation, and re-staging of the 7 files.
- **Update (D-27 item 1, 2026-10-24).** factory-engineer reverted `factory-engineer.md` and `incident-responder.md` to `model: opus`, which now matches the index again. The orchestrator verified the result:
  - **Final inventory.** `opus`: code-reviewer, factory-engineer, incident-responder. `sonnet`: the other 15.
  - **Unstaged diff.** Exactly 5 files differ from the index, 1 line each: domain-engineer, entity-resolution-engineer, infra-engineer, spark-engineer, test-engineer.
  - **Validator.** `validate-agent-files.sh` exited 0, with the same 4 MCP pinning warnings.
  - **Remaining.** The human re-stages `.claude/agents/`.

## Related, outside the requested paths (for completeness)

- `scripts/check.sh` is staged as A (new). It belongs to infra-engineer (`scripts/**`), and under human-approved decision 5 it has no agent operator. It existed on disk before this session's agents ran, and no agent here wrote it.

## Possible conflicts with the floor or ownership

- **Items 10 to 12** are permission and hook changes. Under escalation rule 1, they needed factory-engineer authorship, a scratch test against `guard-selftest.sh` before being written, and human ratification. Items 10 and 11 always exit 0, so they cannot block anything. The orchestrator has not relied on them to grant anything.
- **Item 14 and `scripts/check.sh`** fall in infra-engineer's territory, not factory-engineer's.
- **Item 12, `Bash(sbt --client check)`.** `sbt --client` runs against a long-lived sbt server. That does not conflict with the one-JVM rule, but it can leave a server JVM running between agents.
