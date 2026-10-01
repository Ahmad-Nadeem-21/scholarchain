# Phase 1 repair record 05: final-review findings N1–N6 and the self-test hang

Assembled by the orchestrator. No hidden model reasoning is stored.

## Trigger

code-reviewer's final review of the repair-04 state returned **REQUEST_CHANGES** (4 critical, 2 major, 5 minor, 3 nit). The report arrived truncated, and the request for the rest ended on a platform content-filter error. See `repair-04.md`, "Final review by code-reviewer".

The human's decision, from their own message: "Option 1". The orchestrator had worded Option 1 as:

> Start repair-05 now from what we have. N1–N4 are described well enough to fix by class: treat any `cd`, `~-`/`~+`, subshell, pipe or conditional assignment as unresolved, reject `find` with no start folder, and reject shortened `git push` long options. N5 and N6 are clear enough too. factory-engineer would also look for anything similar in the same classes. The final review after repair-05 would then catch any minors and nits we never saw.

The human's standing class-level rules from repair-04 (quoted in `repair-04.md`) still apply.

## Blocked agent and owning agent

- **Blocked:** none.
- **Owner of the repair:** `factory-engineer`. This was a fresh run, not a resumed one.

## Run history

1. **Launch:** refused twice. The auto-mode classifier returned no verdict, which is transient and not a judgment. The work order went through on the third attempt, after the human said "go on".
2. **First interruption:** account usage limit (HTTP 429, `req_011CfZDSTKd9fFWNC5vPbi8k`) before any edit landed. Resumed after the reset.
3. **Second interruption:** a 600s watchdog stall while the owner waited on the full self-test. The edits were on disk by then (+419 lines, all hooks passing `bash -n`). The orchestrator took over the full self-test and resumed the owner with instructions not to wait on it.
4. **About 12 hours with no progress.** The owner had written "All edits are complete" and then waited on a self-test batch that never returned. The orchestrator's own background self-test had also hung. It passed 70 rows through `m3a`, then hung indefinitely on row `m3b` (`terraform workspace new scratch`, `guard-selftest.sh:146`). The human reported "its been running for 12 hours". The orchestrator stopped both tasks, with no processes left running.
5. **Diagnosis blocked by the live guard.** The orchestrator tried to time the guard on `m3b` directly. That was refused as `opaque-command-head` (`$__subst__-s`), because the new guard treated `$(( ))` arithmetic as a hidden command name. This was a new over-block. The orchestrator did not work around it, for example by using a script file.
6. **Follow-up.** The human said: "yes please get it done this run. It is imperative that we are able to proceed to phase 2 asap". The orchestrator resumed the owner with four tasks: per-row self-test timeouts plus subset controls, find and fix the `m3b` loop, fix the arithmetic over-block, and run the full self-test in time-limited batches. A monitor watched hook and diff changes every minute and would have raised a stall warning after 15 minutes. It recorded steady changes at 15:24, 15:30, 15:31 and 15:36. The owner reported about 15 minutes after the resume.

## Owner's final report (verbatim)

The harness flagged the report as containing instruction-shaped text (`settings-json`). It is recorded here as data.

````text
## Phase 1 repair-05 report (factory-engineer)

Repair-05 is finished in this run. N1–N6, the lost minor classes, the hanging selftest and the arithmetic over-block are all fixed. The full selftest passes: **376 passed, 0 mismatched**. One open item: I could not reproduce the m3b hang, so I have no root cause for it, but the selftest can no longer hang.

**STATUS:** COMPLETE. Everything is live and PENDING HUMAN RATIFICATION. A-1 is not self-ratified.
**OWNER:** factory-engineer
**WORK ORDER:** Phase 1 repair-05 (N1–N6, the minors, the hunt), plus the follow-up (selftest hang, m3b, arithmetic over-block).
**BLOCKED-ON OWNER / EVIDENCE:** none / none.
**NEXT GATE:** code-reviewer final review, then human ratification and a session restart.

### Follow-up work order
**1. Selftest harness** (`.claude/hooks/guard-selftest.sh:65-80`):
- Every guard run is wrapped in `timeout -k 2 ${SELFTEST_ROW_TIMEOUT:-30}`. A timeout shows as a `got=TIMEOUT` MISMATCH, never a hang.
- New subset controls:
  - `SELFTEST_START` / `SELFTEST_END`: row positions, inclusive.
  - `SELFTEST_ROWS_ONLY=1`: skips the payload, wrapper and transcript sections.
  - The existing `SELFTEST_ONLY` id regex still works.

**2. m3b hang: not reproducible here, so no root cause.**
- `terraform workspace new scratch` finished with exit 2 in all 20 direct runs, about 0.5 s each.
- It also passed through the harness alone, and in a batch of rows 1–80 (80/80, 58 s).
- A traced run shows it finishing normally in `check_tf` ("workspace new" → `block terraform-state-mutation`).
- I checked every loop in the new code (var_text_count, cwd_after_cd, the arithmetic loops, opt_prefix): each one shrinks its input or moves an index forward.
- My own earlier background full run also completed rather than hung: 359 passed, 1 mismatched. The mismatch was A7 `ls -la | sort -k5 -n`, refused by `guard-time-budget`, most likely from load while two full runs overlapped. It passed in the batched run.
- Likely cause: something specific to your environment. Candidates are a different `python3` on your PATH (the Windows Store stub, for example), or the overlapping runs.
- The harness timeout closes the symptom: in live use the settings wrapper already kills the guard at 20 s and blocks.
- Other shapes that could reach the same code were tested and all terminate, with no loops found: `workspace select`, `-chdir=… workspace delete`, `tofu workspace new` (rows 5M3c–e).

**3. Arithmetic over-block (fixed).**
- **Cause:** `$((…))` was tokenized as a command substitution, so its body `( $(date +%s) - s )` was analysed as a command. That produced the head `$__subst__-s`.
- **Fix:** the tokenizer, the double-quote scanner and the heredoc scanner now treat `$(( ))` and `$[ ]` as arithmetic (`tk_arith`, guard:788).
  - Command substitutions inside the expression are still inspected.
  - The value becomes `$__arith__`, which counts as an unresolvable value, so it can never be a command name or a write target.
- **Related class closed:** arithmetic evaluates variable values recursively, so `x='a[$(cmd)]'; echo $((x))` would run `cmd`.
  - `arith_check` / `arith_name_ok` (guard:2797, 2817) accept a name only if it is a bash integer variable, or is assigned only digits or `$(date|wc|nproc|id …)` in the same command.
  - Before this fix, `read x; echo $((x+1))` and `echo $((HOME))` were allowed.
- Your example is allowed as row 5AR1. `$T destroy` and `$(command -v terraform) apply` stay refused.

### (a) Per item
| Item | Class closed | NOT closed | Where (guard unless noted) |
|---|---|---|---|
| N1 cwd | Tokenizer records each separator and group level (`tk_break` 772). Only a plain first `cd` keeps the directory known: one literal arg, no option, wrapper, prefix or CDPATH, ended by `;`, `&&` or the end, not backgrounded, to an existing non-symlink directory (or X for the rest of an `&&` chain). Everything else, including pushd, popd, eval, source, `.`, `set -o` and shopt, makes it UNKNOWN (`cwd_after_cd` 2196). With UNKNOWN: relative args of non-read-only commands, relative redirect targets, and bare `credentials`/`secrets` are refused (`unres_word` 367). `~-`, `~+`, `~N` and `~user` never resolve. **Decision on bare secret names: refused when the directory is unknown.** | Generic-name reads such as `cat config` inside an unknown `~/.ssh` (limitation 12); a race after the existence check (15) | 367, 772, 2196, redirect and step-7 blocks |
| N2 vars | Assignments are trusted only at depth 0 and group level 0, outside if/loop/case bodies, started unconditionally, ended by `;`, `&&`, `\|\|` or the end, and made of assignments only. `NAME=v cmd` and `env NAME=v` are temporary, so the name becomes unresolvable. `case` or broken parentheses disable trust for the whole command. | Arithmetic contexts other than `$(( ))` (18) | analyze_cmdstr 2140, track_assign_word |
| N3 find | No start path means root `.`. `-files0-from` counts as an unresolvable root. | none known | 1642 |
| N4 prefixes | `opt_prefix` / `opt_takes_value` (1078), applied to git push/reset/clean (including `--no-dry-run`)/checkout/restore/config/is_ro/grep, rm, aws (value options plus a destructive-op-anywhere scan), rg, ssm. **Same class found in the wrappers:** sudo, env (`--spl`), nice, ionice, stdbuf, timeout (`--sig`), and wsl each mis-picked the command head, so `timeout --sig KILL 5 rm -rf /` was allowed. | Programs not modelled (14) | 1078 and the call sites |
| N5 aliases | Only git built-ins are accepted (`GIT_BUILTINS` 1170, 1199). `-c alias.*` is refused by the `-c` allowlist. **Same class:** git built-ins that run a given program are refused: submodule foreach, bisect run, rebase `-x`/`--exec`, difftool, mergetool, `--upload-pack`/`--receive-pack`/`--exec`, `clone -u`. | Human-set git config such as `remote.*.push=+…` or `mirror` (13) | 1199–1230 |
| N6 transcript | `redir_write` covers `&>`, `&>>`, `>&file`, `N>&file`, `>\|` and `<>`. Single `&`, groups and subshells now split segments. | The jq path does not scan transcripts; it fails closed (16) | verify-tests-ran.sh:169, 214 |
| Hunt | `alias`, `unalias`, `enable`, `hash -p`, and `shopt expand_aliases`/`cdable_vars`/`autocd` are refused (2690). popd, CDPATH, `set -o`, eval, source and `.` are all under N1. | PATH redirection (14) | 2690 |
| Header | The stale NF17/cygpath text and the layer-4 text were rewritten. | — | guard header, lines 58–95 |
| Lost minors | NF7-related Stop-side minor: never received, so not identified (17). | unknown | docs |

### (b) Selftest
- **New rows:** 126 guard rows plus 13 transcript rows.
  - 5N1a–y (25), 5N2a–o (15), 5N3a–g (7), 5N4a–C (29), 5N5a–j (10), 5H1–4.
  - 5A1–20 must-allow, including `cd modules/core && sbt test`, `git push origin main`, `git status`, `sbt check`, `terraform -chdir=infra/terraform plan -out=tfplan`, `find modules -name '*.scala'`, and the NF13 date/ls/awk command.
  - 5AR1–13 and 5M3c–e (arithmetic and workspace shapes).
  - 5N6a–m (transcript scan).
- **Verdicts:** every must-block row exits 2, every must-allow row exits 0, and every transcript row returns its expected yes/no.
- **Blocked before this repair:** N1 17 of 25; N2 15/15 (cp form); N3 5/7; N4 26/29; N5 7/10; hunt 7/11; N6 4/13; arithmetic AR1, AR3, AR4 wrongly blocked and AR8, AR9 wrongly allowed.
- **Full selftest, live, batched 50 rows per call:**

| Batch | Result |
|---|---|
| rows 1–50 | 50/0 |
| rows 51–100 | 50/0 |
| rows 101–150 | 50/0 |
| rows 151–200 | 50/0 |
| rows 201–250 | 50/0 |
| rows 251–300 | 50/0 |
| rows 301–352 | 52/0 |
| non-row sections (P1–3, W1–7, 5N6) | 24/0 |
| **Total** | **376 passed, 0 mismatched** |

### (c) Checks
- **Validator:** exit 0, same 6 warnings as before (4 unpinned MCP servers, selftest not in the git index, `.gitattributes` missing).
- **`bash -n`:** passes on all 5 hooks, and all 5 are executable.
- **CR bytes:** none in any owned control file.
- **JSON:** `.claude/settings.json` and `.mcp.json` both parse.
- **Deny list:** 139 rules, identical to before this repair (0 removed, 0 added). `settings.json` is byte-identical to its pre-repair-05 state.
- **Audits:** collision, orphan and one-writer are unchanged and pass: 18 agents, 5 commands, ownership map untouched.

### (d) Diff
- `git diff --stat`: 11 files changed, 3581 insertions(+), 550 deletions(-). `guard-selftest.sh` is untracked, 592 lines.
- Delta against the pre-repair-05 snapshot: `…\scratchpad\delta-vs-pre05.patch`, 1284 lines.
- Files modified in this repair: `guard-dangerous.sh`, `verify-tests-ran.sh`, `guard-selftest.sh`, `CLAUDE.md` (line 106), `docs/agents.md`. Nothing else was touched.

### (e) Limitations added (docs/agents.md)
- "Also closed by class (repair-05)": line 215.
- New residual items 12–18: lines 238–245.
- New over-block list: line 247.
- The CLAUDE.md:106 pointer is updated.

### (f) New over-blocks
All are listed at docs/agents.md:247.
- **`cd`:** a non-plain `cd` makes later relative writes refuse. That includes `cd a && cd b`, `cd -P`, `cd x || exit`, pushd, and interpreter program text after a second `cd`.
- **Bare secret names:** `credentials` and `secrets` are refused when the directory is unknown.
- **Variables:** a variable does not resolve if it was assigned in `sh -c`, `eval`, `$()`, an if or loop body, after `&&`, in a pipeline, or in a command that uses `case`.
- **find:** `find -delete` with no start path is refused.
- **git:**
  - commands that are not built-ins are refused: `git lfs`, `git flow`;
  - built-ins that run programs are refused: difftool, mergetool, submodule foreach, bisect run, rebase `-x`;
  - `git config --show-origin KEY` now needs an explicit `--get`.
- **aws:** any word starting `delete-` and similar is refused, even as a parameter value.
- **Arithmetic:** `$(( ))` over loop or environment variables is refused.
- **Stop hook:** `->`, `=>` and parentheses in a command count as possible source changes.

### (g) Restore (full rejection)
Run `git checkout e67dcb6 -- .claude CLAUDE.md docs/agents.md`, then delete `.claude/hooks/guard-selftest.sh`.

### ASSUMPTIONS / RISKS
- Every ambiguous case was decided fail-closed.
- The m3b hang has no confirmed root cause (see follow-up item 2).
- All hook changes were live as soon as they were written.

### MANUAL ACTION REQUIRED (human)
- Ratify or reject this repair, and separately A-1.
- Stage `guard-selftest.sh` with mode 100755.
- Pin the MCP server versions.

**Ratification status: PENDING HUMAN RATIFICATION**

Note: the aws-api MCP server has a deprecation notice. Its maintainers recommend migrating to the AWS MCP Server (https://github.com/awslabs/mcp/blob/main/src/aws-api-mcp-server/MIGRATION.md). Any migration would be a separate constitutional and security change.
````

## Gate rerun evidence

The orchestrator re-ran these itself from the main session, through the live hooks:

```text
$ git status --short | wc -l ; git diff --stat | tail -1
13
 11 files changed, 3581 insertions(+), 550 deletions(-)

$ bash .claude/hooks/validate-agent-files.sh </dev/null
validator exit=0
validate-agent-files: all checks passed (6 warning(s)).

$ cmp .claude/settings.json <scratch>/settings-new04.json   (repair-04 snapshot)
settings.json identical to repair-04 snapshot
   -> deny 139 / allow 36 unchanged; still a superset of e67dcb6 (91)

$ s=$(date +%s); echo "arith probe ok, elapsed=$(( $(date +%s) - s ))s"
arith probe ok, elapsed=0s          (previously blocked as opaque-command-head)

$ guard-selftest.sh, batched (SELFTEST_START/END, ROWS_ONLY) and then full, each under timeout
rows 1-120 exit=0      guard-selftest: 120 passed, 0 mismatched
rows 121-240 exit=0    guard-selftest: 120 passed, 0 mismatched
rows 241-352 exit=0    guard-selftest: 112 passed, 0 mismatched
full exit=0            guard-selftest: 376 passed, 0 mismatched
```

No hang occurred, including at `m3b`. The three row batches ran against the repair-05 state. The full run started before, and overlapped with, the B1–B3 follow-up edits (see "Final review" below), so it is not clean evidence for either state. The orchestrator re-runs the self-test after the follow-up.

**Over-block observed during the rerun, working as designed.** A batching loop whose redirect target was built from a loop variable (`> "$TEMP/st05-$1.out"`) was refused as `opaque-redirect-target`. This is the NF1/NF2 fail-closed rule. The orchestrator rewrote the command with literal output paths.

## Final review by code-reviewer (after repair-05)

The review was compact and delivered intact. **Verdict: REQUEST_CHANGES.** 1 critical, 2 major, 2 minor, 1 nit.

**Closed:**
- N2, N3, N4, N6: closed.
- Self-test per-row timeout: closed and sound.
- No regression in C1–n3 or NF3–NF17. Floor invariants intact apart from B1–B3.
- No over-block would stall Phase 2.
- Limitations 1–18: "accurate and acceptable to ratify as written".
- `m3b`: the reviewer found no path that could loop without terminating (`check_tf` uses only bounded loops, and every new loop makes progress). The owner's environmental explanation is plausible but unconfirmed.

**Partial:** N1 (see B2) and N5 (see B3).

**Findings:**
- **B1 (critical, regression):** `guard-dangerous.sh:954-957, 899-903, 797-799`. Every `$((` is treated as arithmetic and its body is never analyzed. Bash, however, runs it as a command substitution when the closing is `) )` or when the inner parentheses do not balance. As a result, a recursive delete of home or the project, a force-push, and cp/mv into constitutional files all pass. The fix is to recognize arithmetic only as bash does and send everything else to command-substitution analysis.
- **B2 (major):** `:2205-2212`. When a `cd X && <group or compound> ... &` is backgrounded, the tracked cwd stays X, so a relative recursive delete of the project passes. The fix is to treat any background `&` after the cd as making the cwd unknown.
- **B3 (major):** `:1170, 1211-1215, 1234`. `git for-each-repo` runs a git command taken from a config key that the `-c` allowlist can set, so a force-push passes. The fix is to refuse it.
- **m1:** `git filter-branch` runs shell text. It should be refused.
- **m2** (`unres_word` NAME= stripping, reads only) and **n1** (`$[` ends at the first `]`, fails closed): acceptable to document.

**Human authority for the follow-up:** "yes please get it done this run. It is imperative that we are able to proceed to phase 2 asap". The orchestrator resumed the same `factory-engineer` run with B1, B2, B3 and m1 as fixes and m2 and n1 as documentation. The work order required must-block rows for each item, batched and time-limited self-tests, and a compact report. A monitor watches for stalls. The reviewer stated that a focused re-review of only these hunks is enough afterwards.

## Follow-up fix report: B1–B3 and m1 (owner, in substance)

**STATUS: COMPLETE.** PENDING HUMAN RATIFICATION. The owner reported 396 passed, 0 mismatched on the full selftest.

- **B1:** new `tk_is_arith` (guard:794). `$((` counts as arithmetic only if the parentheses balance (quoted text ignored) and it closes with an adjacent `))`. Otherwise it is routed to analyze_cmdstr. This applies in `tk_hd_subst`, `tk_dquote` and the main tokenizer. The digit-assignment bypass is now refused by the real command rule (`rm-root-home`, `git-force-push`).
- **B2:** `cwd_after_cd` (guard:2241). A background `&` on any segment at or after the cd makes the cwd UNKNOWN. This covers subshells, brace groups and `if` bodies.
- **B3:** `for-each-repo` is on the program-running refusal list (guard:1246). The `-c` allowlist rejects values containing `/ \ ~ ! $` backtick `; | & < >` (guard:1194).
- **m1:** `filter-branch` is refused (guard:1246).
- **m2 and n1:** documented as limitations 19 and 20 (docs/agents.md:247-248), with a closed-classes line at :250.
- **New rows:**
  - 5FB1a–i, 5FB2a–c, 5FB3a–c and 5FM1a–b are must-block, and all exit 2. Before the fix, 5FB2a–c and 5FB3a–c were allowed.
  - 5FA1–3 are must-allow, and all exit 0: the elapsed-time arithmetic, `git -c color.ui=always log -1`, and `echo $(( (1 + 2) * 3 ))`.
  - Targeted run: 53 passed, 0 mismatched.
- **Batched full selftest:** rows 1–120: 120/0; 121–240: 120/0; 241–372: 132/0; P/W/5N6: 24/0. Total **396/0**.
- **Other checks:** validator exit 0 with 6 warnings; `bash -n` passes on all 5 hooks; no CR bytes; settings.json byte-identical with deny 139.
- **Diff:** 11 files changed, 3617 insertions(+), 544 deletions(-).
- **Restore:** `git checkout e67dcb6 -- .claude CLAUDE.md docs/agents.md`, then delete `.claude/hooks/guard-selftest.sh`.

The monitor recorded changes at 15:48 and 15:49. There were no stalls.

**Orchestrator rerun after the follow-up:**

```text
$ git diff --stat | tail -1
 11 files changed, 3617 insertions(+), 544 deletions(-)
$ bash .claude/hooks/validate-agent-files.sh </dev/null
validator exit=0
validate-agent-files: all checks passed (6 warning(s)).
$ cmp .claude/settings.json <scratch>/settings-new04.json
settings.json unchanged
$ guard-selftest.sh (batched and full, time-limited)
rows 1-130 130/0; rows 131-260 130/0; rows 261-400 112/0; full 404 passed, 0 mismatched
```

This run overlapped with the nested-construct fix below, so new rows were added while it ran. Not clean evidence; see the final run.

## Focused re-review of B1–B3 and m1 (code-reviewer)

**Verdict: REQUEST_CHANGES.** 0 critical, 1 major, 2 minor, 1 nit.
- **Closed:** B2 (guard:2245-2249), B3 (guard:1196, 1249), m1 (guard:1249).
- **Partial:** B1.
- **#1 (major, blocking):** `tk_is_arith` (guard:794-822) did not skip a nested `${…}`, backquote or `$(…)`. A `)` inside one of them closed the arithmetic early, while bash fell back to a command substitution. In the main tokenizer this failed closed. In `tk_dquote` (:933) and `tk_hd_subst` (:832) the real body was never analyzed.
- **#2 (minor):** `-c safe.directory` now accepts only non-path values. Document it.
- **#3 (minor):** `user.name` and `user.email` are not on the `-c` allowlist. They are not needed (subagents never commit). Document it.
- **#4 (nit):** any later `&` counts as backgrounding. This is an over-block. Document it.
- **Also confirmed:**
  - `|&` is a pipe, not background.
  - `coproc` runs in a subshell, so it cannot change the parent directory.
  - git subcommands must match exactly, with no abbreviation.
  - `color.ui=always` and `core.quotepath=false` still pass.
  - No regression found.

## Fix for re-review #1 (owner, in substance)

**STATUS: COMPLETE.**
- **`tk_is_arith` (guard:794, :810):** anything containing `${`, a backquote, or a double-quoted part containing `$(`, `${` or a backquote goes to the command-substitution path. Nested `$( … )` is skipped as one unit with `tk_balanced`, but only if its body has no `$(`, `${`, backquote or `case`. Otherwise the whole construct goes to command substitution. 5AR1 and 5FA1 stay allowed.
- **Second defect found and fixed, `tk_balanced` (guard:896, :914, :918):** a `)` inside `${x:-))}` cut command-substitution bodies short in double quotes and heredocs. The first version of the fix still allowed RR2 and RR3 because of this. `tk_balanced` now skips `${…}` and backquotes as units.
- **Docs:** limitations 21–23 at docs/agents.md:249-251.
- **New rows:** must-block rows 5RR1–5RR8 cover the main, double-quote and heredoc contexts × `${`, backquote and nested `$(`. Each exits 2 under the real rule for its hidden action. The allow row `echo $(( (1 + 2) * 3 ))` exits 0.
- **Selftest:** targeted run 61/0. Full, batched: 130/0, 130/0, 120/0, plus 24/0 for the non-row sections; **404/0** total.
- **Other checks:** validator exit 0 with 6 warnings; `bash -n` and CR checks pass; settings.json byte-identical with deny 139.
- **Diff:** 11 files changed, 3653 insertions(+), 543 deletions(-).

**Orchestrator rerun:**

```text
$ git status --short | wc -l ; git diff --stat | tail -1
13
 11 files changed, 3653 insertions(+), 543 deletions(-)
validator exit=0 / validate-agent-files: all checks passed (6 warning(s)).
settings.json unchanged
arith probe ok elapsed=0
$ guard-selftest.sh (batched and full)
rows 1-130 130/0; rows 131-260 130/0; rows 261-400 120/0; full 418 passed, 0 mismatched
```

This run also overlapped with the next fix below, so it is not clean evidence.

## Hunk re-review of `tk_is_arith` and `tk_balanced` (code-reviewer)

**Verdict: REQUEST_CHANGES.** 2 major, 2 nit.
1. **MAJOR, a regression from the previous fix.** guard:919-929. The new `${…}` skip counted braces without skipping double-quoted text. A quoted `}` closed the brace early, and a later `)` ended the substitution early. The remainder was then read as quoted data, so a force push after it was never analysed.
2. **MAJOR, pre-existing.** guard:902-905, :924, :800-803. `$'…'` was treated as a plain single quote, ignoring `\'`. It closed early, a `)` inside ended the substitution, and the rest was read as a literal. This affected ordinary `$(…)` in all three contexts.
3. **Nits:** the rows lacked these classes, and the "B1 closed" wording at docs/agents.md:253 was premature.

**Orchestrator decision.** This was the third consecutive precise fix to reveal a new boundary edge case. The orchestrator directed a **fail-closed design** instead of more precise modelling: when the substitution scanner meets any construct it does not fully model, the entire rest of the string is treated as command text. The reviewer had confirmed that over-including text is safe. Required must-allow rows: `$(date +%s)`, `$(git rev-parse HEAD)`, `"$(pwd)"`, and the elapsed-time arithmetic.

## Fail-closed boundary fix (owner, in substance)

**STATUS: COMPLETE.**
- **`tk_balanced` (guard:897-962):** `tk_bal_bail` returns the whole rest of the string as the body (`TKB_END` = end of string, `TKB_BAIL=1`) on any of these:
  - `$'`;
  - a double-quoted part holding `$(`, `${` or a backquote;
  - a `${…}` holding `"`, `'`, a backquote or `$(`;
  - `case`;
  - a heredoc `<<`.
- **Callers:** the main, `tk_dquote` and `tk_hd_subst` `$(` paths, and the extglob branch (guard:1155), analyse that remainder as command text.
- **`${` handlers** (guard:1069 main, :998 `tk_dquote`): a quote, backquote or `$(` before the first `}` makes the rest of the string command text. Row Q10 was the same class in the tokenizer's own `${` scan and was previously allowed.
- **`tk_is_arith` (guard:794):** also returns 1 on `$'`, or when the nested scan bailed.
- **Rows:**
  - 5Q1–5Q10 are must-block, covering the main, double-quote and heredoc contexts. Q1, Q3, Q4, Q5, Q6 and Q10 were allowed before the fix.
  - 5QA1–4 are must-allow: `$(date +%s)`, `$(git rev-parse HEAD)`, `"$(pwd)"`, `"${HOME}/x"`.
  - No existing must-allow row changed.
- **New documented over-block:** text like `echo "${x:-"a"}"` may be refused.
- **Docs:** limitation 23 is the fail-closed boundary scan (docs/agents.md:251). The backgrounding item is renumbered to 24. The closed line now reads "B1 is closed by fail-closed boundary handling".
- **Owner's live over-block observation:** a `cd … && bash .claude/hooks/…` second segment was blocked under the documented cd over-block. The owner split it into separate calls.
- **Selftest:** targeted 75/0. Full, batched: 130/0, 130/0, 134/0, plus 24/0 for the non-row sections, **418/0** in total.
- **Other checks:** the validator exits 0 with 6 warnings. `bash -n` and the CR check pass. settings.json is unchanged, with 139 deny rules.
- **Diff:** 11 files changed, 3695 insertions(+), 541 deletions(-).

**Orchestrator rerun:**

```text
$ git diff --stat | tail -1
 11 files changed, 3695 insertions(+), 541 deletions(-)
validator exit=0 / validate-agent-files: all checks passed (6 warning(s)).
settings.json unchanged
$ guard-selftest.sh (batched and full)
rows 1-140 140/0; rows 141-280 140/0; rows 281-420 126/0; full 430 passed, 0 mismatched
```

This run overlapped with the structural fix below, so it is not clean evidence.

## Hunk check of the fail-closed boundary code (code-reviewer)

**Verdict: REQUEST_CHANGES.** 2 major, 1 minor, 1 nit.

The bail list works for the constructs it names. Checked and clean: `\)`, `$"…"`, `<(`/`>(`, `$[`, every caller of `TKB_BAIL`, and `tk_is_arith`.

1. **MAJOR.** guard:903-958. `tk_balanced` had no `#`-comment state, so a `)` inside a comment ended the substitution early. `tk_dquote` (:992-995) then treated the following real command as quoted data.
2. **MAJOR.** guard:882, 886-887. Unquoted heredoc bodies were substitution-scanned per line. A multi-line `$(` left the later lines as data words.
3. **Minor.** Limitation 23 and the closed line overstated the result.
4. **Nit.** The process-substitution path ignores `TKB_BAIL`. This is harmless.

**Orchestrator decision.** Adding bail triggers one at a time repeats the whack-a-mole. The orchestrator directed a **structural rule** instead: in double quotes and unquoted heredocs, once any substitution opener appears, the entire remainder is always analysed as command text, whatever the boundary scanner returns. Early termination can then no longer hide anything.

## Structural substitution rule (owner, in substance)

**STATUS: COMPLETE.**
- **(a) `tk_dquote`** (guard:1017, 1043): after any `$(` or backquote, the whole remainder from the opener is also analysed as command text.
- **(b) Heredocs** (guard:891): unquoted bodies are joined and scanned once. After the first `$(` or backquote, the rest of the body is command text. Quoted delimiters stay data.
- **(c) `tk_balanced`** bails on a word-initial `#`, on a newline (guard:963), and at end of string without `)` (guard:981).
- **(d)** The main tokenizer is unchanged.
- **Rows:** 5C1–5C6 are must-block. 5C2–5C6 were allowed before the fix. 5CA1–6 are must-allow: `echo "$(pwd)/x"`, a quoted heredoc containing a literal `$(rm -rf ~)`, `cat <<EOF` with `$(date)`, `"$(date +%s)"`, `"$(git rev-parse HEAD)"`, and `cat <<"E"` with backquotes. No named must-allow row changed.
- **New documented over-blocks** (limitation 23):
  - a second substitution in the same quoted string, for example `echo "HEAD=$(git rev-parse HEAD) at $(date)"`;
  - a protected name after a substitution, for example `cat "$(pwd)/CLAUDE.md"`;
  - dangerous-looking literal text after a substitution.
- **Selftest:** targeted 87/0. Full, batched: 135/0, 135/0, 136/0, plus 24/0 for the non-row sections, **430/0** in total.
- **Other checks:** the validator exits 0 with 6 warnings. `bash -n` and the CR check pass. settings.json is unchanged, with 139 deny rules.
- **Diff:** 11 files changed, 3722 insertions(+), 539 deletions(-).

**Orchestrator rerun:**

```text
 11 files changed, 3722 insertions(+), 539 deletions(-)
validator exit=0 / validate-agent-files: all checks passed (6 warning(s)).
settings.json unchanged
```

**Documented over-block observed live.** An orchestrator check command containing `echo "dir=$(pwd)/x head=$(git rev-parse --short HEAD)"`, with two substitutions in one quoted string, was refused as `opaque-write-argument`. The orchestrator re-ran the check without that line.

```text
$ guard-selftest.sh (batched and full)
rows 1-140 140/0; rows 141-280 140/0; rows 281-420 132/0; full 436 passed, 0 mismatched
```

This run overlapped with the CR fix below, so it is not clean evidence.

## Hunk check of the structural rule (code-reviewer)

**Verdict: REQUEST_CHANGES.** 1 major, 2 nits.

**Rules (a)–(d) confirmed correct:**
- The remainder is the rest of the whole command, not just the rest of the quoted string (`${s:i+2}` at :1021, `${s:i+1}` at :1044).
- `$"…"` is handled at :1121.
- Nested quotes inside `$(` inside double quotes bail at :937.
- Backquotes in heredocs are handled at :902.
- Multiple heredocs are covered by the per-delimiter loop at :869.
- `<<-` matches bash's behaviour.

**MAJOR.** guard:878 stripped a trailing `\r` before comparing a heredoc line with the terminator, and :1065 treated `\r` as a word separator. For bash, CR is an ordinary character. So a body line `EOF\r` did not end the heredoc for bash, and `<<EOF\r` kept the CR in the delimiter. The guard and bash disagreed on where the heredoc ended, and the guard read the text that followed as a single-quoted word while bash executed it. A force push passed. The finding is unverified by execution and assumes Git Bash has `igncr` off, which is the default.

## CR refusal (owner, in substance)

**STATUS: COMPLETE.**
- **New rule `carriage-return-in-command`** (guard:3114). It refuses any Bash, PowerShell or aws-api `call_aws` payload whose raw `command` or `cli_command` contains a CR.
- **How CR is detected.** The flag is computed on the raw JSON values, before normalization:
  - Python path (guard:202): field 10, `F_CR`.
  - jq path (guard:236): `map(contains("\r")) | any`.
  - A missing flag also refuses.
  - M3's strip remains for the extracted fields.
- **Removed:** the terminator `%$'\r'` strip (guard:883) and CR as a word separator (guard:1070).
- **Docs:** added a closed-classes line: "Commands containing a carriage return are refused".
- **Rows:** 5CR1–5CR5 are must-block and 5CR6 is must-allow. The `\r` in the payload was confirmed with `od`. Rows 5CR3–5CR5 were allowed before the fix.
- **Selftest:** 140/0, 140/0, and 156/0 for the final batch including P/W, for a total of **436/0**. W4 and W5 still pass.
- **Other checks:** validator exits 0 with 6 warnings. `bash -n` passes. No CR bytes in owned files. settings.json is unchanged, with 139 deny rules.
- **Diff:** 11 files changed, 3741 insertions(+), 539 deletions(-).

**Orchestrator rerun:**

```text
13
 11 files changed, 3741 insertions(+), 539 deletions(-)
validator exit=0 / validate-agent-files: all checks passed (6 warning(s)).
settings.json unchanged
$ guard-selftest.sh final clean run (batched and full, no concurrent edits)
rows 1-140 exit=0      guard-selftest: 140 passed, 0 mismatched
rows 141-280 exit=0    guard-selftest: 140 passed, 0 mismatched
rows 281-420 exit=0    guard-selftest: 132 passed, 0 mismatched
full exit=0            guard-selftest: 436 passed, 0 mismatched
```

This is the clean evidence for the final state. No edits happened during the run, and the result matches the owner's 436/0.

## Final hunk check of CR refusal (code-reviewer)

**Verdict: APPROVE.** 0 critical, 0 major, 0 minor, 3 nit. This was a read-only review; the reviewer did not re-run the selftest.

1. **The flag is computed before any CR can be dropped.**
   - `INPUT=$(cat)` (136) strips only trailing newlines.
   - In the python path, the `tr -d '\r'` (213) runs after the flag is computed (202).
   - JSON `\r` escapes decode to a CR in both python and jq.
   - A raw CR byte inside a JSON string fails python's strict parse, so the guard exits 3 and blocks. jq's `contains` would still see the CR.
   - The jq flag (236) is computed separately on `INPUT`, and any value other than 0 is forced to 1 (237).
2. **`F_CR` is read correctly.** Fields are NUL-split with NULs removed from values (205). The parser requires exactly 11 fields with `f[10]=OK` (214). jq computes `F_CR` in its own call.
3. **The refusal runs before any `exit 0`.** The only `exit 0` is at 3138. The CR check (3110-3117) comes before `init_paths` and `check_bash`. It covers Bash, every PowerShell spelling and `call_aws`, on both `command` and `cli_command`.
4. **No other command-string path skips it.** `check_bash` is called only at 3122 and 3134. File tools get path checks only. The removed CR handling is gone.

**Nits, not blocking:**
- A non-string `command` reaches analysis as JSON text. This is harmless.
- Tool names are matched exactly, so `bash` and `BASH` spellings are unanalysed. This predates repair-05.
- There is no selftest row that forces the python path, or that feeds a raw CR byte rather than a JSON escape.

These are recorded for a later factory-engineer pass. They do not block ratification.

## Blocked-agent rerun

Not applicable. No agent was blocked.

## Outcome

**Review gate passed: code-reviewer APPROVE** on the final hunk. The orchestrator's clean selftest is 436/0. Validator exit 0 (6 warnings). settings.json unchanged (deny 139, a superset of `e67dcb6`'s 91). Diff: 11 files changed, 3741 insertions(+), 539 deletions(-), plus the untracked `.claude/hooks/guard-selftest.sh`.

Pending (human):
1. Ratify or reject the full diff against `e67dcb6` (repair-03 through repair-05), and separately amendment A-1. Record the decision in `human-gate.md`, including disclosure of the human's manual probe edits in this session (the probe `build.sbt` and `Placeholder.scala`, created and removed).
2. Commit. Stage `guard-selftest.sh` with `git add --chmod=+x`. Update `commit.txt`, then restart the session.
3. Run the post-ratification probes (`repair-02.md`, probes 1–7) in a fresh session. The additional probes listed in the repair-05 reviews are optional.
4. Phase 2: build-engineer, including `.gitattributes` under A-1 once it is ratified.

To reject: `git checkout e67dcb6 -- .claude CLAUDE.md docs/agents.md`, then delete `.claude/hooks/guard-selftest.sh`.
