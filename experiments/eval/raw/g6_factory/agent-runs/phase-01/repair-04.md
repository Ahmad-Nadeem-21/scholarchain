# Phase 1 repair record 04: re-review findings NF1–NF17 (final repair round)

Assembled by the orchestrator. No hidden model reasoning is stored.

## Trigger

code-reviewer's re-review of the repair-03 state returned **REQUEST_CHANGES** (see `repair-03.md`, "Re-review by code-reviewer"). The human ordered this round in their own message, quoted in full:

> Use the factory-engineer agent for repair-04, the last Phase 1 repair round before
> ratification. Scope: the 4 new criticals, 3 new majors, and bundle the 7 minors/3
> nits from code-reviewer's latest review (full text below/attached).
>
> Do not patch only the exact strings the reviewer used as examples. For each
> finding, fix the underlying class:
>
> 1. Output-target checks (new finding 1, and the redirect/flag logic generally):
>    any check whose job is "does this command's target resolve to a protected or
>    secret path" must not rely on literal string matching of the raw token. At
>    minimum: treat any output-target argument containing *, ?, [, or a $VARIABLE
>    reference as itself grounds for the strictest applicable block (fail closed
>    on ambiguity), rather than only matching fixed literal paths. State plainly
>    in your report which specific bypass forms this does NOT close (there will
>    be some — a regex guard can't be complete), so they can be documented as
>    known residual risk instead of silently missed.
> 2. Secret-read checks (new finding 2): same class-level fix, applied to input
>    redirects and glob-bearing read arguments, not just bare command words.
> 3. Hidden command names in arguments via variables (new finding 4): same
>    principle — flag variable-borne command/argument content you cannot
>    statically resolve, rather than only matching literal command names.
> 4. Stop-hook wrapper exit-code passthrough (new finding 8): a missing or
>    crashing test-stop hook must fail closed (block the stop), matching the
>    existing fail-closed pattern for missing jq/python3, not pass its exit
>    code straight through.
> 5. Abusable STATUS: BLOCKED-ON/FAILED check (new finding 6): verify the status
>    line is read from the actual final agent report in its expected position,
>    not matched anywhere in the transcript.
> 6. M5 hidden command names in arguments, M2/A-1 line-ending wrapper — confirm
>    fully closed per the prior report; A-1 itself stays pending human
>    ratification, don't self-ratify it.
>
> Required in your report:
> - For every finding: what class of bypass it closes, and what it explicitly
>   does not close (state "none known" only if you tried to break it yourself).
> - The full before/after regression table: all prior bypass inputs (K1-3,
>   C1a-e, C2a-d) plus this round's new-finding examples plus ordinary allowed
>   commands, all re-run against the repaired guard.
> - Full audit set (collision/orphan/one-writer, JSON, bash -n, validate-agent-files.sh,
>   reviewer fence, guard-selftest.sh) re-run.
> - Complete diff and delta against e67dcb6.
>
> This is intended to be the last repair round for Phase 1. Any bypass you
> cannot close within this scope must be written into CLAUDE.md/docs/agents.md
> as an explicit documented limitation, not left silent.

## Reconciliation of the review deliveries

The human's numbering ("new finding 1, 2, 4, 6, 8"; counts 4/3/7/3) comes from code-reviewer's truncated first delivery. The complete re-issue renumbered the findings NF1–NF17 (counts 5 critical, 3 major, 7 minor, 1 nit, 1 open question). The orchestrator mapped them in the work order:

| Human item | Mapped to |
|---|---|
| 1. Output targets | NF1, NF2, NF3, NF5, NF4 |
| 2. Secret reads via input redirects | No matching item in the re-issue. Carried as an open discrepancy for the owner to verify and fix by class. |
| 3. Variable-borne commands and arguments | NF6, M5 |
| 4. Stop-wrapper exit-code passthrough | NF14, fail-closed with a bounded release |
| 5. STATUS parse | NF8, NF10 |
| 6. M5, M2, A-1 | Confirm; A-1 stays pending |
| Remaining | NF7, NF9, NF11, NF12, NF13, NF15, NF17. NF16 was already resolved by orchestrator evidence (`repair-03.md`). |

## Blocked agent and owning agent

- **Blocked:** none.
- **Owner of the repair:** `factory-engineer`.

## Work orders (summary)

The initial work order contained, verbatim:
- the human's instructions above;
- the reconciliation table;
- the complete NF1–NF17 re-review text;
- the same constraints as repair-03 (owned files only; no `.gitattributes`, `docs/agent-runs/**`, marker, `settings.local.json` or secrets; no staging or committing; no self-ratification; floor strengthened only; the deny list stays a superset of `e67dcb6`);
- a warning that edits are live the moment they are written;
- report items (a)–(e), matching the human's requirements.

The full text is in the session transcript.

**Stalls and resumes.** The same `factory-engineer` run was resumed twice with its context intact. Both stops were watchdog stalls ("no progress for 600s"):
1. The first stall came during NF17 path normalization. By then +76 lines had landed and every hook passed `bash -n`. The resume told the owner to re-read the files, run long jobs in the background, and keep NF17 cheap.
2. The second stall came during tokenizer planning, with nothing new on disk. The orchestrator identified its own earlier instruction ("write a complete new version of a hook in one Write") as the likely cause and withdrew it. The resume set small, syntactically valid Edits with `bash -n` after each; one finding at a time in priority order; per-finding selftest rows; and the full table only at the end.

After each stall the orchestrator confirmed that every live hook still parsed.

## Owner's final report (verbatim)

The harness flagged the report as containing instruction-shaped text (`settings-json`). It is recorded here as data.

````text
## Phase 1 repair-04 report (factory-engineer)

**STATUS:** COMPLETE. All 5 critical items (NF1, NF2, NF3, NF5, NF6), all 3 majors (NF4, NF7, NF8), the minors and the nit are closed in code, and the input-redirect discrepancy is fixed. The whole change is live and PENDING HUMAN RATIFICATION. A-1 stays pending; I did not self-ratify it.
**OWNER:** factory-engineer
**WORK ORDER:** Phase 1 repair-04 (the human's items 1–6, NF1–NF17, the input-redirect discrepancy).
**BLOCKED-ON OWNER:** none. **BLOCKED-ON EVIDENCE:** none.
**NEXT GATE:** code-reviewer re-review, then human constitutional ratification plus a session restart.

### 1. Summary
- The guard now blocks the new bypass classes (NF1–NF7, the input-redirect class, NF13, NF15, NF17). It does this by refusing targets and arguments it cannot resolve, rather than matching more literal strings.
- The Stop hook reads only the first STATUS line of the final report (NF8, NF10), mirrors the guard's read-only limits (NF9), and gains a `--check` mode (NF11).
- Every floor-hook wrapper now fails in a declared direction (NF14, human item 4), and the guard wrapper kills the guard after 20 s (NF7).
- The validator enforces those wrapper forms. The docs separate authority from mechanical effect (NF12) and list the residual risks.

### 2. Authority basis
- Hardening only: floor strengthening plus bug fixes under the ratified e67dcb6 matrix.
- No agent's tools, ownership or autonomy was widened.
- I briefly added the allow rule `Bash(bash .claude/hooks/verify-tests-ran.sh --check)`. That is an autonomy widening with no matrix entry, so I removed it. The allow list is now identical to repair-03. It is proposed below.

### 3. Floor-invariant impact
Strengthened only; nothing was weakened.
- **Deny list:** old 91 → new 139. None removed, 48 added versus e67dcb6. The 10 new this round are `xargs terraform|tofu|terragrunt`, `xargs * terraform`, `xargs git push`, `xargs * git push`, `xargs aws`, `xargs * aws`, `rg --pre`, `rg * --pre`.
- **Test-stop:** a missing or crashing hook now blocks the stop instead of allowing it.
- **Formatter:** behaviour is unchanged when it runs. If it cannot run, the wrapper reports that to the agent with exit 2 instead of exit 1.
- **Stop-hook counters:** the guard now protects the Stop-hook counter files `scholarchain-stop-*`. Pre-seeding one would have released a refused stop early; this was a pre-existing gap.

### 4. Files changed (all live)
- **Modified:**
  - `.claude/hooks/guard-dangerous.sh`
  - `.claude/hooks/verify-tests-ran.sh`
  - `.claude/hooks/validate-agent-files.sh`
  - `.claude/hooks/guard-selftest.sh` (untracked since repair-03)
  - `.claude/settings.json`
  - `.claude/agents/factory-engineer.md` (only the line 101 wording)
  - `CLAUDE.md`
  - `docs/agents.md`
  - `.claude/mcp-trust.md` (one word)
- **Created or deleted:** none in the repository.
- **Not touched:** `.gitattributes`, `docs/agent-runs/**`, the marker, `settings.local.json`, all secrets.
- Nothing was staged or committed.

### 5. Privilege changes
None. The ownership-map section is byte-identical to repair-03, and no agent `tools:` field changed.

### (a) Per finding

| Item | Class closed | Not closed (tried to break it myself) | Where |
|---|---|---|---|
| Human 1 / NF1 | A redirect target (`>`, `>>`, `>\|`, `&>`, `<>`, `>&file`) with an unquoted `*`, `?` or `[` is refused for everyone. A variable in the target is resolved only when the same command assigns it literally first; otherwise it is refused. | Links that already exist (residual 5). Quoted glob characters are literal names, which is correct. | guard 2236–2270 |
| NF2 | Writes whose target comes from a variable, substitution, `{}` or the xargs replace string, including inside `sh -c` bodies and xargs `-I`. Arguments the guard cannot resolve are refused in commands that are not known read-only (2386–2395). xargs may only feed argument-safe readers (2382, `is_arg_safe_head` 1694). Variable tracking: 1799–1920, 1948–1980. | Program text inside interpreters (residual 1). | as listed |
| NF3 | Any sort short cluster containing `o`, the attached value `-mo.FILE` checked as an output target, and every prefix of `--output` / `--compress-program`. | none known | 1600, 2315 |
| NF4 | `rg --pre`, `--pre=`, `--pre-glob` are refused outright, and rg left the unconditional read-only list. | none known | 1616, 2330 |
| NF5 | find with `-delete`, `-fprint*`, or `-exec/-execdir/-ok/-okdir` running a program that is not argument-safe is refused when a root holds protected files (project, `.claude`, `.git`, `docs`, ancestors), when a root cannot be resolved, or when `-L/-H/-follow` is used. Also refused when a `-name/-path` pattern can match a protected basename. Leading `-H/-L` are now parsed. | none known | 1400–1480 |
| Human 3 / NF6 / M5 | Every terraform/aws word must be literal, and so must git options, the subcommand, and every word after push, config, remote, branch, tag and similar. These tools never run under xargs (structural and lexical rules). M5 is now closed for argument positions too; M5 heads were already closed. | none known | 994–1030, git 1070–1100, lexical 2442 |
| Human 2 / input redirects (discrepancy) | Verified still open in repair-03: IRa, IRb, IRg, IRh, IRi, IRk and IRl were allowed. Glob or unresolvable `<` targets are now refused, and resolved variable values are secret-checked. | Reads through a substitution the guard cannot resolve (`cat "$(printf ...)"`, residual 2). | 2236–2270 |
| Human 4 / NF14 | The Stop/SubagentStop wrapper passes only exits 0 and 2 through. Anything else (missing file, mktemp/tr failure, crash) refuses the stop. After 3 consecutive wrapper failures it releases the stop with a systemMessage; the counter is guard-protected. The formatter wrapper reports failure with exit 2. The validator enforces all of this. | none known | settings.json; validator 482–510 |
| Human 5 / NF8 / NF10 | Only the first `STATUS:` line of the final report counts. Markdown decoration is allowed; `>` quotes and code fences are ignored. The final report comes from last_assistant_message, else the last SubagentHandback message, else the last assistant text. The same parser runs in the python path and the jq path. | none known | verify 131–165, 200, 230 |
| NF9 | The transcript read-only test mirrors the guard. It excludes git `--output/--outp/-o/--ext-diff/-O/--op`, json.tool with two positional arguments, and `rg --pre`. Any substitution counts as a change. | none known | verify 131 |
| NF7 | Commands over 8192 characters are refused. A 10 s internal budget (tokenizer, words, globs) exits 2. globstar is off; `**` is matched lexically against protected paths. Globs with three or more wildcard levels are refused. The wrapper runs `timeout -k 2 20`, and the hook timeout is now 60 s. | A single ≤2-level glob over a huge directory cannot be interrupted inside the guard; the wrapper kill covers it (residual 9). | 141, 425–470, 2421 |
| NF11 | CLAUDE.md now gives `bash .claude/hooks/verify-tests-ran.sh --check` (exit 0 fresh, 1 stale) and the equivalent full `find` (`*.sbt`, `project/**`, prunes). | none known | CLAUDE.md DoD |
| NF12 | Authority (ratification plus restart) is separated from mechanical effect in factory-engineer.md 101, docs/agents.md escalation rule 1 and Human gates, the "gain authority" wording, and mcp-trust.md. | none known | as listed |
| NF13 | `date` (no `-s`, no positional argument) and inline awk (no `>`, `\|`, system, getline, `@`, close, fflush, option files) count as read-only. The quoted date format is no longer parsed as a command. The reviewer's exact command is now allowed. | none known | 1624, 1637 |
| NF15 | `pager.*` is allowed only when the value is `=false`. `git grep --open` abbreviations are blocked. | none known | 1055 |
| NF17 | 8.3 names exist here (`.claude` = `CLAUDE~1`, `.mcp.json` = `MCP~1.JSO`). No subprocess is spawned: a `~<digit>` component that exists on disk is refused for everyone. Trailing dots/spaces and `:stream` suffixes are stripped before classification. | No canonicalization, so a real long name containing `~1` is refused (residual 8). | 244, 345 |
| Human 6 | M5 is closed in argument positions (NF6). The M2 wrapper covers all hooks and is enforced by the validator. A-1 is still pending ratification. | — | — |

### (b) Before/after regression table
- 104 rows, run against e67dcb6 (extracted with `git show`) and against the live repaired guard.
- File: `C:\Users\konum\AppData\Local\Temp\claude\C--Users-konum-Documents-scholarchain\4c326df3-0e14-49df-9e90-f76774c1b53f\scratchpad\table-before-after.md`

| Rows | e67dcb6 | repaired |
|---|---|---|
| K1–K3 | BLOCK 2 | BLOCK 2 |
| C1a–e, C2a–d | ALLOW 0 | BLOCK 2 |
| NF1–NF6, IR, NF5e/f, NF7b/c, NF15b/c, NF17 | almost all ALLOW 0 | BLOCK 2 |
| NF13; L1 git status, L2 git diff HEAD, L3 git log --oneline -5, L4 sbt check, L5 terraform plan -out=tfplan, L6 jq ., L7 grep -rn; L8–L19; A12–A15 | ALLOW 0 | ALLOW 0 |

- The e67dcb6 guard already blocked NF1d, NF1g and IRc. NF17f became a plain CLAUDE.md path because the trailing space was lost in my case file.
- NF7a (8193 characters, refused as command-too-long) is covered by the selftest and a separate timing run, not by this table.

### (c) Audits and checks (raw results)
- **guard-selftest.sh (live):** 237 passed, 0 mismatched, exit 0. This includes W1–W5, plus W6 (Stop and SubagentStop wrappers exit 2 with the hook missing) and W7 (formatter wrapper exit 2).
- **validate-agent-files.sh:** "all checks passed (6 warning(s))", exit 0. The warnings are unpinned MCP images/packages (a human prerequisite), guard-selftest.sh not yet in the git index, and `.gitattributes` missing (A-1).
- **Validator negative tests:** 18 of 18 caught, each exit 2. N1–N18 cover:
  - wrapper forms: Stop `exit "$rc"`, guard without the kill, guard timeout under 30, formatter passthrough, validator passthrough, Stop release bound;
  - routing and permissions: SubagentStop removed, floor deny removed, xargs deny removed, wildcard allow, `env` setting SCHOLARCHAIN_FACTORY_SESSION, Read unrouted;
  - agent files: reviewer given Write, `tools:` missing, name mismatch;
  - hook and config files: CR in a hook, orphan hook, invalid `.mcp.json`.
- **Syntax, encoding, JSON:** `bash -n` exit 0 on all 5 hooks. All hooks are executable. No owned control file contains CR bytes. JSON parses for settings.json and .mcp.json (exit 0).
- **Reviewer fence:** code-reviewer has only Read, Grep, Glob and GitHub get_/list_/search_ tools.
- **Collision, orphan, one-writer:** 18 agents with no duplicate names, 5 commands, no orphan hooks or MCP servers. The ownership map is unchanged from repair-03.
- **Stop-hook tests:**
  - NF8/NF10: the new hook passes V1–V5 on both the python path and the jq path. Repair-03 fails V1 on the jq path (a COMPLETE report exempted) and V4/V5 on both paths.
  - NF9: repair-03 scored `git diff --output=`, json.tool with an output file, and `echo $(touch)` as "no change"; the new hook scores all three as changed.

### (d) Diffs
Paths are relative to the scratchpad directory above.
- Complete diff against e67dcb6: `diff-vs-e67dcb6.patch`, 4770 lines.
- Delta against the repair-03 snapshot: `delta-vs-repair03.patch`, 1725 lines, 9 files.
- `git diff --stat`: 11 files changed, 3077 insertions(+), 520 deletions(-). guard-selftest.sh is untracked.

### (e) Residual risks
All are documented in `docs/agents.md` → "Known limitations of the guard layer" (items 1–11). CLAUDE.md points to that section from the Shells bullet and the Definition of done, and the guard header repeats them.
1. Program text inside interpreters is inspected only as text.
2. Reads through a substitution the guard cannot resolve are allowed.
3. Recursive readers can reach secrets not named on the command line.
4. Scripts run by path are not opened.
5. Links that already exist to protected files are not followed.
6. mtime-preserving moves (`mv`, `cp -p`, `tar -x`, `rsync -t`) can make changed sources look older than the marker. The planned fix is a marker content digest (Phase 2, build-engineer); the Stop hook is unchanged for it.
7. Variables are resolved from a short environment-name list, which assumes the Bash profile matches the hook's environment.
8. `~1` names that really exist are refused (over-block).
9. One uninterruptible glob relies on the wrapper kill.
10. Known over-blocks (below).
11. CRLF risk until A-1 is ratified.

### ASSUMPTIONS (all chosen fail-closed)
- A glob or variable the guard cannot resolve in any redirect target is refused for everyone, including factory-engineer.
- NF17 uses an existence test with no cygpath, as the coordinator directed.
- NF4: `rg --pre` is refused outright.

### RISKS and over-blocks
- A variable reused by two loops in the same command cannot be resolved.
- Variables fed by `read` are refused in writing commands.
- `xargs` into writers is refused.
- `git show REV:CLAUDE.md` in the same command as a writer is refused.
- Commands between 8192 characters and about 4000 words are refused by the budget.
- All hook and settings changes are mechanically live now.

### MANUAL ACTION REQUIRED (human)
1. Ratify repair-04 and A-1, or reject it and restore with `git checkout e67dcb6 -- .claude/hooks .claude/settings.json`.
2. Stage `guard-selftest.sh` with mode 100755.
3. Pin the MCP server versions.
4. If you want it, ratify a matrix entry for the proposed allow rule `Bash(bash .claude/hooks/verify-tests-ran.sh --check)`.

### Open issues
- Phase 2 follow-up for build-engineer: the marker content digest.
- `.gitattributes` A-1 is still pending.

**Ratification status: PENDING HUMAN RATIFICATION**

Note: the aws-api MCP server has a deprecation notice. Its maintainers recommend migrating to the AWS MCP Server (https://github.com/awslabs/mcp/blob/main/src/aws-api-mcp-server/MIGRATION.md). Any change would be a constitutional and security change for a later work order.
````

## Gate rerun evidence

After the report arrived, the orchestrator re-ran these checks itself from the main session, through the live hooks:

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
 11 files changed, 3077 insertions(+), 520 deletions(-)

$ bash .claude/hooks/validate-agent-files.sh </dev/null
validator exit=0
WARN: .gitattributes is missing; with core.autocrlf=true, hooks may be checked out with CRLF (owner: build-engineer after matrix amendment; review finding M2).
validate-agent-files: all checks passed (6 warning(s)).

$ bash .claude/hooks/guard-selftest.sh      (run in the background)
selftest exit=0
ok       W7   formatter wrapper reports a missing formatter hook (exit 2)
guard-selftest: 237 passed, 0 mismatched

$ deny/allow set comparison (scratch copies of e67dcb6, repair-03 and repair-04 settings.json)
deny: e67dcb6=91 repair03=129 repair04=139
removed vs e67dcb6: none
removed vs repair03: none
added vs repair03: ['Bash(xargs terraform:*)', 'Bash(xargs tofu:*)', 'Bash(xargs terragrunt:*)', 'Bash(xargs * terraform:*)', 'Bash(xargs git push:*)', 'Bash(xargs * git push:*)', 'Bash(xargs aws:*)', 'Bash(xargs * aws:*)', 'Bash(rg --pre:*)', 'Bash(rg * --pre:*)']
allow identical to repair03: True 36

$ NF13 replay (the command blocked in repair-03 incident 3), main session
date '+now %H:%M:%S' && ls -l --time-style=+%H:%M:%S CLAUDE.md docs/agents.md .mcp.json .claude/settings.json .claude/hooks/*.sh | awk '{print $6, $7}' | sort
-> ran (exit 0), printed the timestamps
```

**Over-block observed during the rerun.** This was the disclosed trade-off, not a new finding. A one-line command that ran `cat .claude/settings.json > <scratch>` and then a python comparison was blocked as `constitutional-file-write`, because it named a protected file alongside a non-read-only segment. The guard's stated safe alternative was followed: the read-only copy and the comparison were run as two separate commands.

Not re-run by the orchestrator: `bash -n` (this was run after each stall, and all hooks passed), the CR byte check, the 18 validator negative tests, and the 104-row before/after table. The table is in the scratch file named in the report, outside the repository.

## Orchestrator observations for the reviewer and the human

1. **The restore instruction in the owner's report is incomplete.** It reads `git checkout e67dcb6 -- .claude/hooks .claude/settings.json`. That would leave the modified `CLAUDE.md`, `docs/agents.md`, `.claude/agents/*`, `.claude/commands/deploy.md` and `.claude/mcp-trust.md` in place. A full rejection is `git checkout e67dcb6 -- .claude CLAUDE.md docs/agents.md` plus deleting `.claude/hooks/guard-selftest.sh`. That checkout covers all of `.claude/`, but not the untracked selftest file or the human-local `settings.local.json`.
2. **NF12 is not complete in the guard's block messages.** The `constitutional-file-write` block message the orchestrator hit during the rerun still says "changes take effect only after human ratification and a fresh session". That contradicts the corrected rule that hook and settings edits take effect immediately. Owner: factory-engineer. Wording only.
3. **Proposed allow rule** `Bash(bash .claude/hooks/verify-tests-ran.sh --check)`. The owner correctly withdrew it pending a matrix entry. Adding it is a human decision.

## Follow-up: NF12 block-message wording (observation 2)

The human's request, quoted from their own message:

> One-line fix before final review: in .claude/hooks/guard-dangerous.sh's
> constitutional-file-write block message (~line 585), replace "and changes
> take effect only after human ratification and a fresh session" with wording
> consistent with NF12's fix elsewhere — e.g. "changes take effect on disk
> immediately; only ratification and a fresh session make them official policy
> for the human record" (or whatever phrasing NF12 already used in the other
> messages you corrected). Don't touch anything else.

The orchestrator routed it to factory-engineer by resuming the same run. The owner's report, in substance:
- **Line 585, before:** `... Only factory-engineer may author these, and changes take effect only after human ratification and a fresh session (spec lines 301, 330, 387)."`
- **Line 585, after:** `... Only factory-engineer may author these. Changes have authority only after human ratification and a fresh session, although hook and settings changes are mechanically live as soon as they are written (spec lines 301, 330, 387)."`
- **Other occurrences:** none stale. `CLAUDE.md:5` and `docs/agents.md:254` use "take(s) effect" correctly, for mechanical effect, and were left unchanged.
- **Checks:** `bash -n` exit 0; validator exit 0 with 6 warnings (unchanged); guard-selftest exit 0, 237 passed, 0 mismatched.

The orchestrator verified this:
- `git diff --stat` totals are unchanged at 11 files, 3077 insertions and 520 deletions, consistent with replacing one line in a file that was already modified.
- `git status` shows no other file changed.
- A grep of `guard-dangerous.sh` finds "take effect only after" nowhere, and the new wording once, at line 585.

## Final review by code-reviewer

Requested by the human ("One-line fix before final review..."). code-reviewer read the complete working tree against `e67dcb6` and traced guard verdicts by hand, without executing anything. It did not open the owner's scratch patches.

**Verdict: REQUEST_CHANGES.** 4 critical, 2 major, 5 minor, 3 nit.

**Delivery incidents:**
1. The handback was truncated in the middle of finding N1.
2. The orchestrator asked for the remainder in short parts. That resumed run ended with a platform error: "Opus 5.5's safeguards flagged this message", request `req_011CfZ3LJ99PU1yQmTZ3KDkA`, message `msg_011CfZ3LJm6g5WTS31NjaYri`. This was a content-filter refusal of the request, not a review verdict. The orchestrator did not retry.

Never received: the rest of N1, the full text of N2–N6, N7–N14, the reviewer's assessment of limitations 1–11, and its probe list.

**Received, in substance:**
- **Closed:** NF3, NF4, NF7 (no fail-open path found), NF8/NF10, NF11, NF12 (all wording consistent, including `guard-dangerous.sh:585`), NF13, NF14, NF15, NF16. NF17 is closed in code, but the guard header text is stale.
- **No regression** in C1–n3.
- **Open:**
  - N1 (critical): the current-directory model is optimistic. `resolve_path` expands only `~` and `~/` (`:315-324`). Every `cd` or `pushd` is trusted without an existence check (`:2400-2413`). A `cd` inside a subshell, pipeline or background job carries over to the rest of the command (`:936-948`). `~-` and `~+` are taken literally. This also reopens the input-redirect secret fix (`:1743-1751`, `:2259-2260`).
  - N2 (critical): the variable model ignores bash scoping (`:1794-1921`, `:2383-2394`).
  - N3 (critical): `find` with no start path is not checked, which reopens NF5 (`:1413-1477`).
  - N4 (critical): abbreviated `git push` long options get around the force-push floor.
  - N5 and N6 (presumed major):
    - git aliases from user-level config;
    - the NF9 transcript test misses `&`, `&>` and `>&file` (`verify-tests-ran.sh:164`, `:195`).
  - Nits: the jq path has no transcript fallback (fails closed); there is a minor NF7-related residual on the Stop side, whose details were lost.

**Human decision** (their own message: "Option 1"): start repair-05 from the findings received. factory-engineer fixes N1–N6 by class, fail-closed, and hunts for similar gaps in the same classes. The final review after repair-05 is expected to surface any minors or nits that were never received. The human rejected two alternatives: a fresh reviewer run to re-issue the missing findings, and documenting N1–N6 as limitations and ratifying.

**Launch incident:** the orchestrator's first two attempts to launch repair-05 were refused before starting, because the auto-mode safety classifier returned no verdict (a transient error, not a judgment). The orchestrator paused rather than retry repeatedly. See `repair-05.md` once assembled.

## Blocked-agent rerun

Not applicable. No agent was blocked.

## Outcome

**Open.** Pending:
1. code-reviewer's final read of the complete diff, including observation 2 and the documented limitations 1–11.
2. Human ratification or rejection of the full diff (repair-03 plus repair-04) and of amendment A-1, then a session restart.
3. The post-ratification probes in a fresh session (see `repair-02.md`, probes 1–7).
