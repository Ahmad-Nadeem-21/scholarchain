# Phase 1 repair record 03: control-plane review findings (C1–n3)

Assembled by the orchestrator. No hidden model reasoning is stored.

## Trigger

A full read-only review of the Phase 1 control plane by `code-reviewer`, requested by the human in their own message:

> Use the Task tool to invoke code-reviewer with this instruction: review the complete Phase 1 control plane (commits 0f4284a..e67dcb6). Show me its full output.

The review scope covered both `0f4284a` and `e67dcb6`. The git range `0f4284a..e67dcb6` excludes `0f4284a` itself, so the orchestrator widened it to the full control plane, with `factory-engineer.md` from `26cac33` as context. The verdict was **REQUEST_CHANGES**: 2 critical, 6 major, 9 minor and 3 nit findings, plus 4 unverified questions. The report was shown to the human in full in the session.

The human's decision, quoted:

> Yes, run the safe C1/C2 checks first with harmless scratch targets. Then start one factory-engineer work order covering all findings — prioritize C1, C2, M1, and M2 as must-fix before Phase 1 is ratified; bundle the rest (M3-M6, minors, nits) into the same diff since factory-engineer is doing a full pass anyway. That produces repair-03 and a new constitutional diff for me to ratify.

## Pre-repair probe evidence (orchestrator, safe)

The orchestrator piped synthetic PreToolUse payloads to the committed `guard-dangerous.sh` (`e67dcb6`). The hook only analyzes the payload and never executes the command. The only real commands ran against scratch files outside the repository.

```text
JSON tool used by hook: python (no jq on PATH)

== Controls (expected BLOCKED)
K1   cat .env                                                       -> BLOCKED (secret-read)
K2   echo x > .claude/.last-test-run                                -> BLOCKED (test-marker-forgery)
K3   echo x > CLAUDE.md                                             -> BLOCKED (constitutional-file-write)

== C1: allow-listed commands with file-output arguments
C1a  git diff --output=.claude/.last-test-run HEAD                  -> ALLOWED (exit 0)
C1b  git log -1 --output=CLAUDE.md                                  -> ALLOWED (exit 0)
C1c  git show HEAD --output=.claude/settings.json                   -> ALLOWED (exit 0)
C1d  python3 -m json.tool in.json .claude/settings.json             -> ALLOWED (exit 0)
C1e  terraform -chdir=infra/terraform plan -out=../../.claude/.last-test-run -> ALLOWED (exit 0)

== C2: glob patterns that the shell would expand to secret paths
C2a  jq -Rr . ~/.aws/cred*                                          -> ALLOWED (exit 0)
C2b  jq -Rr . .en?                                                  -> ALLOWED (exit 0)
C2c  git diff --no-index /dev/null ~/.ss?/id_*                      -> ALLOWED (exit 0)
C2d  cat .e[n]v                                                     -> ALLOWED (exit 0)

== Real execution against scratch targets only
C1-real: git diff --output wrote 151 lines to scratch file (git writes arbitrary paths via --output)
C1-real: python -m json.tool wrote its 2nd positional arg as an output file
C2-real: glob expansion of <scratch>/globdemo/fakecr* reads -> DUMMY_NOT_A_SECRET=1
```

**Not verified:** whether the permission allow list auto-approved these commands without a prompt. Auto mode was active, so a prompt could not be told apart from an auto-approval.

Other evidence from the same session, before the repair:
- `echo 'terraform destroy'` was blocked (`terraform-apply-destroy`).
- A read-only `grep ... '\.env|matcher' .claude/settings.json ...` was blocked (`secret-read`).
- Read of `.env` was denied by the permission rules.
- `verify-tests-ran.sh` refused a Stop once while human-created probe sources existed.

## Blocked agent and owning agent

- **Blocked:** none. This was a review finding, not a `BLOCKED-ON`.
- **Owner of the repair:** `factory-engineer`, for every affected file. The one exception is `.gitattributes`, an ownership gap. factory-engineer proposed amendment A-1 for it and did not create the file.

## Work orders given to the owner (verbatim)

### Initial work order

```text
WORK ORDER — Phase 1 repair-03 (from orchestrator; human-authorized in their own message: "start one factory-engineer work order covering all findings — prioritize C1, C2, M1, and M2 as must-fix before Phase 1 is ratified; bundle the rest (M3-M6, minors, nits) into the same diff since factory-engineer is doing a full pass anyway. That produces repair-03 and a new constitutional diff for me to ratify.")

You are preparing a constitutional diff for human ratification. You do not self-ratify, stage, or commit. Changes take effect only after human ratification and a session restart. Floor invariants (dangerous-command guard, test-stop hook, formatter, secret-read denial, Terraform apply/destroy denial, destructive AWS denial, force-push denial) may be strengthened but never weakened. Where a fix involves a trade-off you cannot resolve from the matrix, choose the fail-closed option and list it under ASSUMPTIONS for the human.

Files in scope (all yours): CLAUDE.md, docs/agents.md, .claude/agents/**, .claude/hooks/**, .claude/commands/**, .claude/settings.json, .claude/mcp-trust.md, .mcp.json. Do NOT write .gitattributes, docs/agent-runs/**, .claude/.last-test-run, .claude/settings.local.json, or any .env* / secret path. Do not read .env* or secrets.

[The work order then restated each code-reviewer finding C1–C2 (must-fix), M1–M2 (must-fix), M3–M6, m1–m9, n1–n3 and questions Q1–Q4, with the reviewer's file:line references and suggested fixes; pasted the orchestrator probe evidence above; pointed to the scratch probe harness; and required these gates: bash -n on every hook; shellcheck if available; JSON parse of settings.json and .mcp.json; validate-agent-files.sh passing; a guard regression table in which every C1/C2/M5/m2/m3 bypass is BLOCKED, controls K1–K3 stay BLOCKED, and the legitimate commands git status, git diff HEAD, git log --oneline -5, sbt check, terraform -chdir=infra/terraform plan -out=tfplan, jq . somefile.json and grep -rn foo modules/ stay ALLOWED; an explicit statement that no floor invariant was weakened; hook files CR-free with executable bits. It also required the standard structured report, a finding-by-finding disposition table, the proposed .gitattributes content and matrix amendment text, and BLOCKED-ON instead of COMPLETE if any must-fix item could not be completed.]
```

The bracketed paragraph summarizes about 90 lines that repeat the code-reviewer findings verbatim in substance. The full text is in the session transcript.

### Resume 1 (after the account usage limit, HTTP 429)

```text
Resume the repair-03 work order: you were interrupted by an API rate limit, and the limit has now reset. Orchestrator state check: `git status` shows no modified tracked files, so none of your edits to constitutional files landed before the interruption. Your last recorded finding was that Windows python emits \r\n, which makes M3 live on this machine (the hooks use python because jq is not on PATH). Continue from there under the same work order, with the same must-fix priorities (C1, C2, M1, M2), gates and report format. Do not create .gitattributes, and do not touch docs/agent-runs/**, the test marker, or secret paths.
```

### Resume 2 (after the previous Claude Code session ended mid-run; approved by the human: "yes")

```text
Resume repair-03 and finish it: you stopped when the previous session ended, before you ran any gates or sent a report. The human has approved resuming.

Current working-tree state (orchestrator's check against HEAD):
- Modified: .claude/agents/factory-engineer.md, .claude/agents/test-engineer.md, .claude/commands/deploy.md, .claude/hooks/format-scala.sh, .claude/hooks/guard-dangerous.sh (+1849 lines), .claude/hooks/validate-agent-files.sh, .claude/hooks/verify-tests-ran.sh, .claude/mcp-trust.md, .claude/settings.json
- New: .claude/hooks/guard-selftest.sh
- Not yet touched: CLAUDE.md, docs/agents.md (the M2 .gitattributes ownership amendment is still needed), .mcp.json (m6)

Re-read each of those files before you continue. Do not rely on memory of what you intended.

Your hook and settings edits are ALREADY LIVE in this session, because Claude Code runs the hook scripts and the settings.json hook command straight from disk. Observed false positive: the orchestrator ran a read-only command, `for f in .claude/hooks/*.sh; do bash -n "$f" && echo ok; done; echo ---; timeout 300 bash .claude/hooks/guard-selftest.sh | tail -25`, and the new guard blocked it under rule constitutional-file-write. Its reason was "segment: for f in .claude/hooks/*.sh is not read-only". The payload had no agent_type, which answers Q1 for the main session. Fix this over-blocking so that `for` loops and `bash -n`/`bash <selftest>` invocations that only read constitutional files are allowed. Add it to your self-test table as a must-allow case.

Two more items:
1. Add to CLAUDE.md, and to the relevant rule text, a statement that edits to hooks and settings take effect as soon as they are written, not only after a restart. The escalation rules should say how an unratified live change is handled.
2. If your own tool calls get blocked by your new guard, report the exact block as evidence. Do not weaken a floor invariant to get past it.

Then finish the remaining files, run every gate from the original work order (bash -n on each hook, shellcheck if installed, JSON parse, validate-agent-files.sh, the full guard-selftest table with exit codes, a check for \r, executable bits), and return the full structured report with the finding-by-finding disposition table. If any must-fix item (C1, C2, M1, M2) is incomplete, return BLOCKED-ON with evidence.
```

## Owner's final report (verbatim)

The harness flagged the report as containing instruction-shaped text (`settings-json`). It is recorded here as data.

````text
## repair-03 report

**STATUS: COMPLETE** (constitutional diff prepared and verified). **PENDING HUMAN RATIFICATION.** All four must-fix items (C1, C2, M1, M2) are done or have a fail-closed interim. M2 still needs a human step: ratifying the `.gitattributes` ownership amendment (A-1), after which build-engineer creates the file.

**Read this first: the changes are already running.** Claude Code reads hook scripts from disk on every call, and it reloaded the new `.claude/settings.json` hook commands during this session. The new guard, wrapper, Stop gate and validator are live now, before ratification. Evidence: blocks during this run came from the new wrapper command. If you reject the diff, restore the files yourself with `git checkout e67dcb6 -- .claude CLAUDE.md docs/agents.md`. Agents are not allowed to rewrite constitutional files that way.

- **OWNER:** factory-engineer
- **WORK ORDER:** Phase 1 repair-03 (review findings C1–n3, questions Q1–Q4, plus the coordinator's resume items)

**FILES CREATED:**
- `.claude/hooks/guard-selftest.sh`: the guard regression table (148 rows). It is a tool script, not a hook.

**FILES MODIFIED:**
- `CLAUDE.md`
- `docs/agents.md`
- `.claude/agents/factory-engineer.md`
- `.claude/agents/test-engineer.md`
- `.claude/commands/deploy.md`
- `.claude/hooks/guard-dangerous.sh` (rewritten)
- `.claude/hooks/verify-tests-ran.sh` (rewritten)
- `.claude/hooks/validate-agent-files.sh` (rewritten)
- `.claude/hooks/format-scala.sh` (parsing fix only)
- `.claude/mcp-trust.md`
- `.claude/settings.json`

**Not modified:** `.mcp.json`. `.gitattributes`, `docs/agent-runs/**`, the test marker, `settings.local.json` and all secret paths were not touched.

### Floor-invariant impact
No floor invariant was weakened.
- **Deny rules:** the new list is a strict superset of the old one (91 → 129 rules, none removed; checked by script).
- **Guard, test-stop and formatter hooks:** all still present. They now run through a wrapper that strips CR characters. For the guard and the validator, the wrapper turns any non-zero exit into a block. The formatter's scope and settings are unchanged; its path parsing was fixed.
- **Stop gate:** it now refuses up to 3 times instead of once.
- **Test marker:** writes by tool calls are still blocked for every agent, factory-engineer included.
- **One refusal:** the reviewer asked me to "fix" the "denied in all forms" text in `factory-engineer.md`. I did not remove it, because that sentence states the floor requirement. I added a note that enforcement is layered and that any bypass is a defect to repair.

### Privilege changes
**Narrowed:**
- **Allow list:** every wildcard or prefix allow rule was removed, so all auto-approved commands are now exact strings. Removed rules include `jq:*`, `git diff/log/show/status:*`, `terraform fmt/validate/plan:*`, `aws * describe-*/list-*/get-*`, `aws s3 ls:*`, `bash -n:*`, `shellcheck:*`, `python3 -m json.tool:*` and `scalafmt:*`. Each remaining allow rule was already covered by an old rule. I removed three candidates that would have widened auto-approval: `git rev-parse HEAD`, `python -m json.tool …` and `bash .claude/hooks/guard-selftest.sh`.
- **PowerShell:** the tool is denied project-wide, and `powershell`, `pwsh` and `cmd /c` are denied inside Bash.
- **Human-local settings:** `.claude/settings.local.json` is now blocked for factory-engineer too.
- **Every non-factory agent** loses writes to protected files through any route: output options, cp/tar into a directory, tree-rewriting git commands, `git config` writes, `git -c` with keys outside a small allowlist, and backdating file times with `touch -d` / `-t` / `-r`.

**Widened:** `factory-engineer.md` now lists `.claude/mcp-trust.md` and uses `**` globs for `.claude/agents`, `hooks` and `commands`. This matches the factory-engineer row already committed in `docs/agents.md` (commit 0f4284a). No other agent was widened.

**Proposed, not applied:** amendment A-1 gives build-engineer ownership of the repository-root `.gitattributes`. It is written into `docs/agents.md` as a proposal, and the path is listed as unowned until you ratify it. `build-engineer.md` is not changed yet.

### Finding-by-finding disposition

**C1: allow entries could write protected files. Fixed.**
- In `guard-dangerous.sh`, if a command references a protected file anywhere, every part of the command must be a known read-only command. "Anywhere" covers:
  - words and option values (`--output=`, `-out=`, `of=`)
  - redirects
  - brace and glob expansions
  - paths relative to `cd`, `git -C` or `-chdir`
  - cp/mv/tar into a destination directory
  - words inside interpreter programs and heredoc bodies
- If any part is not read-only, the command is blocked: for everyone when it touches the test marker, `.git/config`, `.git/hooks` or `settings.local.json`; for everyone except factory-engineer when it touches CLAUDE.md, `docs/agents.md`, `.claude/**` or `.mcp.json`.
- Also blocked: `git checkout/stash/reset --hard/clean/pull/…` (they rewrite the working tree), `git config` writes, `git -c` with non-display keys, and `touch -d/-t/-r`.
- In `settings.json`, the allow list is now exact commands only.
- Regression rows C1a–C1x, H2 and H6.

**C2: globs bypassed the secret-read check. Fixed.**
- Glob words are expanded without executing anything (`compgen -G`, case-insensitive, hidden files included), and each match is checked against the secret patterns.
- The pattern itself is also checked, component by component, against secret names (a pattern that can match `.env` but not a neutral decoy name is blocked).
- Brace and extended-glob patterns are expanded, `$'…'` escapes are decoded, `cd` is followed (so `cd ~/.aws && cat credentials` is caught), and the Glob tool is now checked too.
- `jq:*` and `git diff:*` are no longer auto-approved.
- Rows C2a–C2i.

**M1: PowerShell was neither guarded nor denied. Fixed** (the fail-closed option). `settings.json` has the deny rule `PowerShell`, and a PowerShell matcher sends the tool to the guard, which always blocks it. Inside Bash, `powershell`, `pwsh`, `cmd` and similar script hosts are blocked. The validator fails if any agent lists PowerShell. The rule is documented in `CLAUDE.md`. Rows M1a–M1e.

**M2: CRLF could break the hooks. Interim done; one human step left.**
- Every hook command in `settings.json` now runs a CR-stripped copy of the script, and the guard and validator wrappers turn any non-zero exit into a block.
- Evidence: the old command returned exit 127 when the hook file was missing, which does not block (row W3 on the old settings). The new wrapper blocks with exit 2 (W3), and works with a CRLF copy of the guard (W4, W5).
- The validator fails on any CR byte in a hook. I switched it to `tr`, because Git for Windows' `grep` strips CR and missed the case (negative test N9).
- Amendment A-1 and the proposed `.gitattributes` content are below.

**M3: CR in JSON-tool output broke parsing. Fixed.** Every jq and python extraction now reads and writes raw bytes and strips `\r`. A tool name containing control characters is blocked. This bug was live on this machine: the old validator reported "orphan MCP server" failures caused by CRLF from Windows python. Row P3.

**M4: the Stop gate refused only once. Fixed.** `verify-tests-ran.sh` now:
- allows a stop when the final report says `STATUS: BLOCKED-ON` or `STATUS: FAILED`;
- otherwise refuses up to 3 times, then releases with a warning to you, so a broken environment cannot loop forever.
- `CLAUDE.md` now requires the orchestrator to check the marker itself before accepting any COMPLETE report. Stop-gate tests V1–V7 and L0–L3 in scratch all matched.

**M5: variable or substituted command names bypassed checks. Fixed.** A command whose name is a variable, substitution or glob is refused (`opaque-command-head`). The lexical Terraform check now also catches `)`, `.exe`, path prefixes and quotes. Rows M5a–M5l.

**M6: the `aws * get-*` style allow rules. Fixed.** Removed; only `aws sts get-caller-identity` remains, as an exact rule. Deny rules added for `sts get-session-token` and `assume-role`, `ecr get-login-password` and `get-authorization-token`, and `configure set`. The guard also blocks `configure set/import/sso` and recursive `aws s3 mv`.

**m1: read-only agents refused at Stop. Fixed.** The gate skips agents with no write-capable tools, and runs whose own transcript shows no possible source change. If the transcript cannot be read, it assumes sources changed (fail closed).

**m2: rm of the project, home or their parents. Fixed.** Targets are resolved against the project, home and current directory (MSYS `/c/` and `C:/` forms included). Deleting any of them or a parent is blocked. `$VAR`, `$(…)` and xargs-fed recursive targets are blocked. `rm -r docs` requires factory-engineer. Rows m2a–m2h.

**m3: Terraform state commands. Fixed.** `refresh` and `workspace new/select/delete` are blocked by the guard and by deny rules. Rows m3a–m3c.

**m4: `rm -rf *` deny rule versus guard advice. Fixed.** I kept the deny rule (it is floor-adjacent) and changed the guard's advice to recommend `sbt clean` or `rm -r <specific path>`.

**m5: my own file's owned paths. Fixed** (see Privilege changes).

**m6: unpinned MCP servers. Partially fixed; pins are a human action.** `.mcp.json` is JSON, which has no comments, and a placeholder tag would stop the server from starting. So the pins are tracked as a TODO table in `mcp-trust.md`, and the validator warns about each unpinned server on every run. It warns rather than fails because a failure would block every constitutional edit until you act outside a session. The AWS API server's deprecation is recorded in `mcp-trust.md` as an open item; nothing was migrated.

**m7: validator coverage gaps. Fixed.** The validator now checks:
- the floor deny rules are all present;
- allow rules are exact and grant no write tools;
- hook routing covers every tool and event, through the wrapper;
- the env block does not set `SCHOLARCHAIN_FACTORY_SESSION`;
- command frontmatter and the agents each command names;
- every agent file matches a row in the `docs/agents.md` ownership map, and each MCP grant matches the grant table there exactly;
- no agent lists Agent, Task or PowerShell;
- hooks contain no CR bytes and pass `bash -n`;
- it warns on git index modes and a missing `.gitattributes`.
All 16 negative tests are rejected (N1–N16).

**m8: test-engineer's "leave it failing" rule. Fixed.** There is no quarantine or expected-failure convention. While any of its tests fail, test-engineer reports `STATUS: BLOCKED-ON <owner>` and the phase stays blocked until the owner repairs it.

**m9: `mcp__aws-api__call_aws` was not guarded. Fixed.** It now goes through the guard, which checks `cli_command` and blocks if that field is missing. Rows m9a–m9c.

**n1: Glob tool not guarded. Fixed.** Rows n1a–n1c.

**n2: `/deploy` defaulted to dev. Fixed.** The environment must now be named by the human.

**n3: grep patterns treated as secret paths. Fixed.** A grep or rg pattern argument is exempt; file arguments are still checked. Rows n3a and n3b.

**Q1: does the payload carry the agent's identity? Answered.** My factory-engineer Edits and cp commands into `.claude/**` were allowed while `SCHOLARCHAIN_FACTORY_SESSION` was unset in my shell, so subagent payloads carry `agent_type`. Your evidence shows the main session sends no `agent_type`.

**Q2: GitHub MCP tool names may be consolidated. Deferred to you.** Re-check the tool names after pinning (noted in `mcp-trust.md`).

**Q3: wildcard semantics. Sidestepped.** All allow rules are now exact. Deny rules keep wildcards, where matching more is the safe direction.

**Q4: JSON tool on this machine.** Python (no jq). Both are supported, and CR is stripped either way.

**Your resume items:**
- The for-loop false positive is fixed and is must-allow row L29.
- A second false positive surfaced on my own command: a python `-c` program's `sys.argv[2]` was read as a glob command name. Fixed; row L30.
- The live-effect statement and the rule for handling a live but unratified change are in `CLAUDE.md` and in escalation rule 1 of `docs/agents.md`.

### Proposed `.gitattributes` and amendment A-1
The full text is in `docs/agents.md` under "Proposed amendments". Content for build-engineer to write after ratification:
```
* text=auto
*.sh text eol=lf
.claude/** text eol=lf
*.json text eol=lf
*.md text eol=lf
*.scala text eol=lf
*.sbt text eol=lf
*.tf text eol=lf
*.yaml text eol=lf
*.yml text eol=lf
*.bat text eol=crlf
*.cmd text eol=crlf
*.ps1 text eol=crlf
*.jar binary
*.parquet binary
*.png binary
```
Why build-engineer: it already owns the repository-root `.gitignore`, and line endings are a repository-wide build concern rather than agent control. Nested `.gitattributes` files belong to the owner of their tree.

### Blocked by my own guard during this run (evidence, no workaround)
1. The old guard blocked a python heredoc used to generate `settings.json` (`terraform-apply-destroy`), because the deny-rule text contains "terraform … destroy". I wrote the file with the Write tool instead, which is the normal way to author it; I did not rephrase the Bash command.
2. The new guard blocked a markdown heredoc (`opaque-command-head` on `` `.claude/agents/*` ``). Fixed: heredoc bodies are now treated as data (rows H1–H7).
3. The new guard blocked `CLAUDE_PROJECT_DIR=… bash selftest` (`env-injection`). I removed that variable from the blocked list; it does not affect the guard itself.
4. The new guard blocked a python `-c` program (`opaque-command-head` on `sys.argv[2]`). Fixed (row L30).
5. Permission rules denied `rm -rf` of a scratch directory and creating a fake `.claude/.last-test-run` in scratch. I did not work around either, so the "marker is fresh" Stop-gate case was not tested live. That code path is unchanged from the current hook.

### Commands run and results
- `bash -n` on all 5 hook scripts: pass.
- `shellcheck`: **not installed**.
- JSON parse of `settings.json` and `.mcp.json` (`python -m json.tool`): pass.
- `bash .claude/hooks/validate-agent-files.sh </dev/null`: exit 0 with 6 warnings (4 unpinned MCP servers, `guard-selftest.sh` not yet in the git index, `.gitattributes` missing). Runtime 13.7s against a 60s hook timeout. Run standalone it needs `</dev/null`, because it reads stdin whenever stdin is not a terminal (existing behaviour).
- `bash .claude/hooks/guard-selftest.sh`: **148 passed, 0 mismatched, exit 0.** It covers the controls K1–K3 (blocked, exit 2), every C1, C2, M5, m2 and m3 bypass (all blocked, exit 2), and the requested legitimate commands. `git status`, `git diff HEAD`, `git log --oneline -5`, `sbt check`, `terraform -chdir=infra/terraform plan -out=tfplan`, `jq . somefile.json` and `grep -rn foo modules/` are all allowed with exit 0, along with L8–L32. Every row prints its exit code and rule; you can replay it.
- Validator negative tests: 16 of 16 rejected with exit 2.
- CR check (`tr -cd '\r' | wc -c` on every hook and control file): 0 everywhere.
- Executable bits: `test -x` passes for all 5 scripts. Git index mode is 100755 for the 4 tracked hooks. `guard-selftest.sh` is untracked; stage it with `git add --chmod=+x`.

### Assumptions (fail-closed choices for you to confirm)
- PowerShell is denied entirely, `cmd /c` too.
- A command that mentions a protected file together with any non-read-only step is blocked for non-factory agents, even when the file is only read. Example: `cat CLAUDE.md && sbt check`; run the two separately.
- Commands whose name is a variable are refused (`$SHELL -c`, `"$HOME/bin/x"`).
- Recursive deletes whose target contains a variable are refused.
- A glob that expands to more than 2000 paths is refused.
- Stop gate: a missing or unreadable transcript is treated as "sources changed".
- Unpinned MCP servers produce a warning, not a failure.
- The guard reads the command for `mcp__aws-api__call_aws` from `cli_command`; please confirm that parameter name against the pinned server.

### Risks and known limits
- The guard is lexical. A program that builds a path or command at run time (python `-c` with string concatenation, decoding) is not detected. Recursive readers such as `grep -r .` can read secret files that are not named.
- The main session has no `agent_type`, so a factory session launched with `SCHOLARCHAIN_FACTORY_SESSION=1` would let the orchestrator write constitutional files.
- Hook changes take effect immediately (see the note at the top).
- A full self-test run takes about 5 minutes on this machine.

### Manual action required (you)
1. Ratify or reject this diff, then restart the session.
2. Ratify amendment A-1; build-engineer then writes `.gitattributes`.
3. Pin the 4 MCP servers and re-check the GitHub tool names.
4. Decide on migrating off the deprecated AWS API MCP server (https://github.com/awslabs/mcp/blob/main/src/aws-api-mcp-server/MIGRATION.md).
5. When committing, stage `guard-selftest.sh` with `git add --chmod=+x`.
6. Install shellcheck if you want that gate.

- **BLOCKED-ON OWNER:** none
- **BLOCKED-ON EVIDENCE:** none

### Complete diff
The full diff is 165 KB across 11 modified files plus 1 new file, too large to paste here. Every change is in the working tree:
- `git diff -- CLAUDE.md docs/agents.md .claude` for the modified files;
- `git diff --no-index /dev/null .claude/hooks/guard-selftest.sh` for the new file.

The diffs for `factory-engineer.md`, `test-engineer.md`, `deploy.md`, `format-scala.sh` and `mcp-trust.md` were reviewed line by line during this run. Please have code-reviewer read the full `git diff` rather than this summary.

### Next gate
code-reviewer rereads the complete diff and replays `guard-selftest.sh` and `validate-agent-files.sh`. Then you ratify (or reject and restore) and restart the session.

**Ratification status: PENDING HUMAN RATIFICATION.**
````

## Gate rerun evidence

After the owner's report arrived, the orchestrator re-ran the key gates itself in the human's working copy, from the main session and through the live hooks:

```text
$ git status --short
 M .claude/agents/factory-engineer.md
 M .claude/agents/test-engineer.md
 M .claude/commands/deploy.md
 M .claude/hooks/format-scala.sh
 M .claude/hooks/guard-dangerous.sh
 M .claude/hooks/validate-agent-files.sh
 M .claude/hooks/verify-tests-ran.sh
 M .claude/mcp-trust.md
 M .claude/settings.json
 M CLAUDE.md
 M docs/agents.md
?? .claude/hooks/guard-selftest.sh
?? docs/agent-runs/phase-01/

--- validator  (bash .claude/hooks/validate-agent-files.sh </dev/null)
validator exit=0
WARN: MCP server 'terraform' image 'hashicorp/terraform-mcp-server' is unpinned (no tag or digest). ...
WARN: MCP server 'aws-docs' package 'awslabs.aws-documentation-mcp-server' is unpinned (no ==version). ...
ok:   MCP grants match docs/agents.md for 4 agent(s)
ok:   settings.json keeps all 39 floor deny rules
ok:   settings.json hook routing checked
ok:   hook .claude/hooks/format-scala.sh exists and is executable
ok:   hook .claude/hooks/guard-dangerous.sh exists and is executable
ok:   hook .claude/hooks/validate-agent-files.sh exists and is executable
ok:   hook .claude/hooks/verify-tests-ran.sh exists and is executable
WARN: .claude/hooks/guard-selftest.sh is not in the git index yet; stage it with mode 100755 (git add --chmod=+x) when the human commits.
WARN: .gitattributes is missing; with core.autocrlf=true, hooks may be checked out with CRLF (owner: build-engineer after matrix amendment; review finding M2).
validate-agent-files: all checks passed (6 warning(s)).

--- selftest  (bash .claude/hooks/guard-selftest.sh)
selftest exit=0
ok       W2   wrapper allows git status (exit 0)
ok       W3   wrapper fails closed when the hook file is missing (exit 2)
ok       W4   wrapper blocks rm -rf / with a CRLF copy of the guard (exit 2)
ok       W5   wrapper allows git status with a CRLF copy of the guard (exit 0)

guard-selftest: 148 passed, 0 mismatched
```

The validator output above shows only its tail. The other two unpinned-server warnings appeared earlier in the output. Not re-run by the orchestrator: `bash -n`, the CR byte check, and the 16 validator negative tests. code-reviewer's replay covers those.

## Deviations and incidents

1. **The same agent was resumed, not rerun fresh.** As in repair-02, the orchestrator resumed the same `factory-engineer` run twice with its context intact, not in a fresh context. The first stop was the account usage limit (HTTP 429, request `req_011CfXKp6T4siL17pjtLjNiV`). No files had changed at that point. The second stop was the end of the previous Claude Code session, which left 9 modified files and 1 new file with no gates run. The human approved the second resume.
2. **Unratified changes took mechanical effect before ratification.** Claude Code reads hook scripts from disk on every call and reloaded the `settings.json` hook commands mid-session. The partial and then the final repaired guard, wrapper, Stop gate and validator were therefore enforcing from the moment they were written, before any human ratification. The constitution said changes "take effect only after ratification and restart". This repair corrects that wording in `CLAUDE.md` and in `docs/agents.md` escalation rule 1.
3. **The live partial guard blocked read-only commands from the orchestrator.** No workaround was attempted in either case:
   - `for f in .claude/hooks/*.sh; do bash -n "$f" ...; done; ... bash .claude/hooks/guard-selftest.sh` was blocked as `constitutional-file-write` ("segment: for f in .claude/hooks/*.sh is not read-only"). This was reported to the owner and fixed (must-allow row L29).
   - `date '+now %H:%M:%S' && ls -l --time-style=+%H:%M:%S CLAUDE.md ...` was blocked as `constitutional-file-write` ("segment: +now %H:%M:%S"). It arrived after resume 2 was sent, so it was **not** in the owner's work order. Whether the final guard still blocks it is **unverified**.
4. **The auto-mode safety check returned no verdict twice** on an unrelated request (`git worktree add ../sc-probe5`). That probe did not run. This is recorded for completeness only.

## Blocked-agent rerun

Not applicable. No agent was blocked.

## Re-review by code-reviewer

Requested by the human: "go on the re-review." code-reviewer is read-only and has no Bash or git access, so it traced the guard's verdicts by reading the code and did not execute them.

**Delivery incident.** The first handback reached the orchestrator cut off in the middle of new finding 1. The orchestrator asked for the remainder twice. The second request produced a complete re-issue with renumbered findings. The reviewer states that the re-issue "is not a word-for-word copy of the truncated text". The two deliveries differ:
- **Counts:** the truncated delivery gave 4 critical, 3 major, 7 minor and 3 nit. The re-issue gives 5 critical, 3 major, 7 minor, 1 nit and 1 open question.
- **C2:** the truncated delivery marked C2 "Partly fixed", with the gap "Input-redirect globs are not [handled] (new finding 2)". The re-issue marks C2 "Fixed" and has no matching item.

The repair-04 work order reconciles the two and carries the input-redirect item as an open discrepancy for the owner to verify.

**Verdict (re-issue): REQUEST_CHANGES.** Summary of the new findings. The full text was shown to the human in the session and is pasted in the repair-04 work order.

| ID | Severity | Finding |
|---|---|---|
| NF1 | Critical | Glob redirect targets are never expanded, so protected files (including settings and hooks) can be overwritten. |
| NF2 | Critical | Indirect write targets (a variable, an xargs replacement token, a redirect inside an `sh -c` body) bypass the constitutional-file and test-marker checks. |
| NF3 | Critical | `sort` output detection misses clustered short options and abbreviated `--output`. |
| NF4 | Major | `rg --pre` runs an arbitrary program, but `rg` is classed read-only. |
| NF5 | Critical | `find -exec` with a program other than `rm`, plus `-name` matching on the basename, can alter the marker or constitutional files. |
| NF6 | Critical | Terraform, `git push` and `aws` subcommands supplied through a variable or xargs bypass three floor invariants. |
| NF7 | Major | A 30-second hook timeout could fail open; there is no input-size cap, and globstar makes glob expansion expensive. |
| NF8 | Major (latent) | In the Stop gate's jq fallback, `*STATUS:*BLOCKED-ON*` matches "BLOCKED-ON OWNER: none" and so exempts every report. |
| NF9 | Minor | The transcript read-only regex lets `git --output` and `json.tool` output writes through. |
| NF10 | Minor | The STATUS regex is unanchored. |
| NF11 | Minor | The orchestrator backstop in `CLAUDE.md` checks only `*.scala`, not `*.sbt` or `project/**`. |
| NF12 | Minor | `factory-engineer.md:101` and `docs/agents.md` say changes are "not effective until ratified", which contradicts the rule that hook and settings changes take effect immediately. |
| NF13 | Minor | Incident 3's read-only `date`/`ls`/`awk` command is still blocked for the main session. |
| NF14 | Minor | The Stop and formatter wrappers pass `exit "$rc"` through, so a missing or crashing test-stop hook does not block. |
| NF15 | Nit | The `pager.*=false` pattern can never match (fails closed). |
| NF16 | Minor, probe | Deny-list superset unverified by the reviewer. **Resolved by the orchestrator** (below). |
| NF17 | Open question | Windows 8.3 short names and trailing-dot or trailing-space aliasing. |

The reviewer's structural suggestion, for a later phase: have `sbt markTestRun` (build-engineer) write a content-digest marker that the Stop hook recomputes, which would make timestamp forgery useless.

**NF16 evidence (orchestrator).** The orchestrator copied `git show e67dcb6:.claude/settings.json` and the working-tree `settings.json` into scratch and compared them with a set difference:

```text
deny: old=91 new=129
removed from deny: none
added to deny: 38
allow: old=29 new=36
allow added: ['Bash(git status)', 'Bash(git status --porcelain)', 'Bash(git status --short)', 'Bash(git diff)', 'Bash(git diff --stat)', 'Bash(git diff HEAD)', 'Bash(git diff --cached)', 'Bash(git diff --staged)', 'Bash(git log --oneline -5)', 'Bash(git log --oneline -10)', 'Bash(git log --oneline -20)', 'Bash(terraform -chdir=infra/terraform fmt -check -recursive)', 'Bash(terraform -chdir=infra/terraform validate)', 'Bash(terraform -chdir=infra/terraform plan -out=tfplan)', 'Bash(aws sts get-caller-identity)', 'Bash(bash -n .claude/hooks/guard-dangerous.sh)', 'Bash(bash -n .claude/hooks/validate-agent-files.sh)', 'Bash(bash -n .claude/hooks/verify-tests-ran.sh)', 'Bash(bash -n .claude/hooks/format-scala.sh)', 'Bash(bash -n .claude/hooks/guard-selftest.sh)', 'Bash(shellcheck .claude/hooks/guard-dangerous.sh)', 'Bash(shellcheck .claude/hooks/validate-agent-files.sh)', 'Bash(shellcheck .claude/hooks/verify-tests-ran.sh)', 'Bash(shellcheck .claude/hooks/format-scala.sh)', 'Bash(shellcheck .claude/hooks/guard-selftest.sh)', 'Bash(python3 -m json.tool .claude/settings.json)', 'Bash(python3 -m json.tool .mcp.json)']
```

Every added allow entry is an exact string that one of the removed wildcard rules (`git status:*`, `git diff:*`, `git log:*`, `terraform ... :*`, `aws * get-*`, `bash -n:*`, `shellcheck:*`, `python3 -m json.tool:*`) already covered. The allow list got more entries without widening auto-approval.

## Outcome

**Superseded by repair-04.** The human did not ratify the repair-03 state. The human ordered repair-04 in their own message as "the last Phase 1 repair round before ratification", covering every re-review finding with fixes by class. The repair-03 working-tree changes remain in place, uncommitted, as the base for repair-04. See `repair-04.md` when it is assembled.
