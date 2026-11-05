# Agent report 08: factory-engineer, F-12-1 (review 2 M1, permission side; D-03 item 2)

Archived by the orchestrator from the agent's final report (2026-11-04). Condensed. The harness flagged the report as matching settings and permission patterns, which is expected for a factory report about `permissions.deny`; it is recorded here as data.

**STATUS:** COMPLETE. **Every change is PENDING HUMAN RATIFICATION.** The hook and `settings.json` changes are already live (escalation rule 1). The agent files, commands, `CLAUDE.md` and `docs/agents.md` take effect at the next session or subagent start. The change is recorded as proposed amendment A-2 in `docs/agents.md`.

## Privilege changes (narrowing only; no `tools:` change)
- **deploy-engineer:**
  - `deploy.sh`: only `verify` and `--help`;
  - `rollback.sh`: only `list` and `plan`;
  - `cleanup.sh`: only `inventory`, `plan` and `report`.
- **incident-responder:** `rollback.sh` only `list` and `plan`. After the human applies a rollback outside an active deployment, the follow-up verification is a deploy-engineer work order, because verify writes deploy-engineer's `reports/**` records.
- **Every caller** (all agents, the orchestrator, infra-engineer): `deploy.sh apply`, `cleanup.sh apply`, `cleanup.sh empty-buckets` and pseudo-terminal wrappers are refused.

## Files (12 files, +464/-67)
- **Agent files:**
  - `.claude/agents/deploy-engineer.md`: description, surface, laws 3, 5 and 6, the tool-use line, steps 4 and 8.
  - `.claude/agents/incident-responder.md`.
- **Commands:** `.claude/commands/deploy.md`, `rollback.md`, `incident.md` and `run-pipeline.md` (one consistency bullet in `run-pipeline.md`).
- **Constitution:**
  - `docs/agents.md`: ownership and "Must not" rows, script operators, the Phase 14, Rollback and Cleanup rows, A-2, known limitations ("Also closed (A-2)", residuals 25 to 28), escalation rule 4, human gates.
  - `CLAUDE.md`: the Commands table, the Terraform security invariant, two Shells bullets.
- **Hooks:**
  - `.claude/hooks/guard-dangerous.sh`, +240/-5:
    - `check_human_only` resolves the first argument of any script that a shell, a path or `source` runs, and refuses `apply`, `empty-buckets`, an unresolvable argument, and any `deploy.sh` or `cleanup.sh` subcommand outside the allowed sets;
    - pseudo-terminal wrappers are refused: `script` except `--help`/`--version`, `unbuffer`, `winpty`, `expect`, `ssh -t`/`RequestTTY`, `socat` with pty/exec/system, and interpreter `pty`;
    - copy, link, archive and redirect-dump rules cover the two scripts;
    - `exec -a NAME` now skips NAME (closes a head-hiding gap);
    - a whole-string regex.
  - `guard-selftest.sh`: +105 rows (HO1-42, PT1-28 must-block; HA1-31 must-allow).
  - `validate-agent-files.sh`: 7 new floor deny rules (42 to 49).
- **Settings:** `.claude/settings.json`, `permissions.deny` only. 12 new entries: `Bash(*deploy.sh apply*)`, `Bash(*cleanup.sh apply*)`, `Bash(*cleanup.sh empty-buckets*)`, `Bash(script *)`, `Bash(unbuffer *)`, `Bash(expect *)`, `Bash(winpty *)`, `Bash(socat *pty*)`, `Bash(ssh -t*)`, `Bash(ssh * -t*)`, `Bash(tmux *)`, `Bash(screen *)`. There is no allow or hook-command change.
- **Complete patch:** scratchpad `F-12-1-complete.patch` (877 lines, sha256 `45402d17ff87ab0ab1e06be4b137ed6c355225739bd9709920a10fb045e00b0d`).

## Checks (agent-run)
- **Selftest:** 436 rows passed before. 537 passed and 0 mismatched in a scratch copy, then 537 and 0 installed.
- **Structural layer alone:** with both whole-string checks disabled, everything blocks except the interpreter-code rows (residuals 26 and 27).
- **Validator:** "all checks passed (4 warning(s))", with 49 floor deny rules kept. The 4 warnings are the existing unpinned MCP images.
- **Static checks:** JSON parse passes; `bash -n` passes on all 7 hooks; executable bits set; no CR bytes.

## Deliberate over-blocks (docs/agents.md item 28)
- **Prose that mentions the human-only steps inside a Bash command** (heredocs, echo, grep). Use the Grep or Write tool instead. Orchestrator archiving by heredoc is affected.
- **`deploy.sh apply --dry-run` and `--help`.** The fixture runner exercises these, and running it is allowed (HA20).
- **`cp`, `mv`, `ln` or `tar` on either script.**
- **Interpreter code containing `pty`.**
- **`ssh` with `t` in a short-option cluster.**

## Residuals (lexical guard)
- A renamed copy written with the Write tool, or a copy built by a pipeline.
- A subcommand built inside interpreter code.
- A pty opened by a script file, a program, or `docker run -t`.
- The real control remains the human-held apply and MFA-cleanup credentials.
- The leading-wildcard deny patterns depend on Claude Code's wildcard support. They have not been verified live.

## For others
- **infra-engineer (low):** the `rollback.sh` and `cleanup.sh` headers still name incident-responder as a `deploy.sh verify` operator, and call the cleanup steps "deploy-engineer or human".
- **Backlog m5 is unchanged:** `cleanup.sh report` still accepts `--accept-remaining` and remains agent-runnable.
