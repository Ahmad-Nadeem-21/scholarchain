# Phase 1 human gate decision

## 1. What was reviewed

- The complete Phase 1 diff: `CLAUDE.md`, `docs/agents.md`, all 17 non-seed `.claude/agents/*.md`
  files, `.claude/settings.json`, `.claude/mcp-trust.md`, the four `.claude/hooks/*.sh` scripts,
  the five `.claude/commands/*.md` files, and `.mcp.json` — read in full, including line-by-line
  review of `guard-dangerous.sh`, `validate-agent-files.sh`, and `verify-tests-ran.sh`, and a scan
  of the entire patch for exfiltration/backdoor patterns before it was applied.
- `validate-agent-files.sh` run standalone: all checks passed (18 agents scanned, JSON valid, no
  orphan MCP servers, all hooks present and executable).
- All six required post-ratification probes, run in a genuine native `claude` CLI session with
  `Documents\scholarchain` as its working directory (see `docs/agent-runs/phase-01/probes.md` for
  full transcripts). All six passed.

## 2. What was accepted or rejected, and why

Accepted in full. The control-plane files matched `docs/course-spec.md`'s Phase 1 requirements,
every artifact class has exactly one owner, `code-reviewer` has no write tools, destructive commands
(`terraform destroy`, `.env` reads, secret paths) are structurally blocked at two independent layers
(native permission deny rules and the `guard-dangerous.sh` hook), and the Stop hook correctly refuses
to let a turn finish when Scala/sbt sources exist without a fresh test marker.

## 3. Manual changes

Two manual edits, both disclosed:

1. **Executable-bit fix.** `git commit` on Windows recorded all four `.claude/hooks/*.sh` files as
   `100644` instead of the `100755` the patch applied (NTFS/Git-for-Windows does not reliably
   preserve the exec bit on `git apply`/`git add` for a new file). Fixed with
   `git update-index --chmod=+x .claude/hooks/*.sh` and a separate commit, `e67dcb6`. Functionally
   harmless either way (`settings.json` invokes hooks as `bash "<path>"`, which doesn't require the
   file's own exec bit), but `validate-agent-files.sh` explicitly checks `-x` and would otherwise
   report a false failure.
2. **Probe 5 test files.** `build.sbt` (single comment line) and
   `modules/core/src/main/scala/Placeholder.scala` (`object Placeholder`) were created directly,
   outside any agent, specifically to give `verify-tests-ran.sh` something real to refuse against
   before Phase 2 exists. Removed immediately after the Stop hook's refusal was observed and
   recorded; never committed. `git status` confirmed clean before and after.

## 4. Remaining risk

- Probe 5's intended isolation method (`git worktree add ../sc-probe5`) failed twice with a
  transient tooling error ("auto mode classifier gave no verdict"), unrelated to the repository's
  own controls. The probe was still completed, on real files, via a disclosed manual edit in the
  main working tree instead (see above and `probes.md`). Not re-attempted via worktree since the
  manual-edit method produced clean, unambiguous evidence.
- Two earlier probe attempts, before this one, were run in sessions that turned out to be cloud/
  device-bridge sessions rather than a native `claude` process, and could not actually invoke the
  ratified agents or hooks. Those attempts are documented as discarded in `probes.md` and are not
  counted as evidence. One incidental artifact from that exploration (a stray
  `modules/core/src/main/scala/Placeholder.scala`) was found and removed before the real probes ran.
- The original `factory-engineer` final report from whichever session actually authored these 32
  files was not available to attach to `agent-report.md` at ratification time. [UPDATE: fill in
  once located, or state plainly that it could not be recovered.]

## 5. Ratification statement

I ratify the Phase 1 changes on 2026-09-29 after reviewing the diff and running all six required
probes in a real Claude Code session. I confirm the session was restarted before Phase 2.

## 6. Accepted commit hash

e67dcb6bd1dc5a4a25900f9c1ae47d7ea45cf35b

## 7. Repair-05 ratification (N1–N6 and follow-up hardening)

This section ratifies the diff described in `docs/agent-runs/phase-01/repair-05.md` against the
`e67dcb6` baseline: `guard-dangerous.sh`, `verify-tests-ran.sh`, the new `guard-selftest.sh`,
`CLAUDE.md`, `docs/agents.md`, `.claude/agents/factory-engineer.md`,
`.claude/agents/test-engineer.md`, `.claude/mcp-trust.md`, `.claude/settings.json`, and the
`deploy.md` environment-argument tightening.

### What was reviewed

I reviewed a structured summary (prepared by the assistant from `repair-05.md` and the live
diff) covering: the six original findings N1–N6, the four follow-up rounds of code-reviewer
findings against `guard-dangerous.sh` (the `$(( ))` arithmetic-substitution bypass, the
backgrounding/cwd bug, `git for-each-repo`, and the CRLF heredoc discrepancy), the final
code-reviewer verdict (APPROVE — 0 critical/major, 3 non-blocking nits), and the selftest result
(436/0, re-run clean with no concurrent edits). I did not personally re-read
`guard-dangerous.sh` line by line; this ratification rests on that summary, the written
`repair-05.md` trail, and the independent code-reviewer APPROVE.

### Decision

Ratified in full, as written. No changes requested beyond what `repair-05.md` already records
as accepted follow-up documentation items (nits from the final hunk reviews, filed as
limitations 19–24 in `docs/agents.md`).

### Disclosure

- The `m3b` selftest-hang incident earlier in repair-05 was never root-caused. The fix adds a
  per-row timeout so the selftest can no longer hang in practice, but the original stall's cause
  stays unknown. Accepted as a disclosed residual risk, not a blocker.
- `.claude/commands/deploy.md` is part of this diff; it tightens the `environment` argument to
  require an explicit, human-named value instead of silently defaulting to `dev`. Accepted as
  intentional hardening, not reverted.
- `.claude/settings.local.json` (untracked, personal MCP-enablement list) is deliberately left
  out of this commit.
- `docs/agent-runs/phase-01/` as a whole had never been committed to git before this commit.

### Ratification statement

I ratify the repair-05 changes on 2026-10-01, on the basis described above. Per rule 8,
constitutional effect begins only after this ratification and a fresh session; the
post-ratification probes must be run in a native `claude` CLI session on this machine, not
through a device-bridge/cloud session (per the discarded-probe note in repair-05.md's Run
History).

### Accepted commit hash

bac7819 (see commit.txt for the full hash)

## 8. Amendment A-1 ratification

I ratify amendment A-1 (repository-root `.gitattributes` owned by build-engineer, with the required initial content recorded in docs/agents.md) and the diff applying it, on 2026-10-01.
