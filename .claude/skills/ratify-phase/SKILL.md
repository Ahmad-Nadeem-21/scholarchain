---
name: ratify-phase
description: Close out a ScholarChain phase - verify the evidence folder and test marker, then prepare and (on the human's go-ahead) make the "Phase N - ratify" and "Record Phase N ratified commit hash" commits.
argument-hint: <phase-number> "<one-line phase summary>"
disable-model-invocation: true
allowed-tools: Read, Grep, Glob, Bash(git status --porcelain), Bash(git diff --stat), Bash(git log --oneline -10), Bash(git rev-parse HEAD)
---

# /ratify-phase

Arguments: `$ARGUMENTS` (phase number, then a one-line summary in quotes).

You are the orchestrator. Only the human runs this skill. It never runs on
model initiative.

## Hard rules (docs/agent-runs/README.md)

- `human-gate.md` and `commit.txt` are **human-only**. Never draft, write,
  soften, or edit a ratification statement, verdict, or decision. If
  `human-gate.md` is missing or has no ratification statement, stop and tell
  the human what the README requires (sections 1-6). Do not write it for them.
- The only text you may put in `commit.txt` is the hash, and only after the
  human says, in this run, to record it. That is a transcription of the
  human's decision, not authorship.
- Every commit needs the human's explicit approval in this run. Agents have no
  pre-approved `git add` or `git commit` (docs/agents.md decision 7).
- Never stage unrelated work. Stage only paths the human confirms.

## Steps

1. **Preflight.** Run `bash .claude/skills/ratify-phase/preflight.sh <N>`.
   It checks, without changing anything:
   - `docs/agent-runs/phase-NN/` exists with `prompt.md`, an agent report
     (`agent-report.md` or `agent-report-*.md`), `commands.md`, and a review
     report;
   - every `repair-*.md` has an `## Outcome` section;
   - the latest review report's verdict is APPROVE;
   - the test marker is fresh (`verify-tests-ran.sh --check`);
   - `validate-agent-files.sh` passes when constitutional files changed.
   Report each FAIL to the human and stop. WARNs are listed and do not stop.
2. **Human gate.** Read `human-gate.md`. Confirm it has a verdict and a
   ratification statement in the human's words. If not, stop (see hard rules).
3. **Show the change set.** Run `git status --porcelain` and `git diff --stat`.
   Group the paths by owner from the docs/agents.md ownership map and show the
   group list to the human. Ask which paths go in the phase commit.
4. **Ratify commit (on approval).** Message format, matching earlier phases:

   ```
   Phase N: ratify <summary> (repairs <first>-<last>; reviews 1-<k>; decisions <ids>; known risks in human-gate.md)
   ```

   Fill the counts from the evidence folder. Leave out any clause that has no
   items. Show the message and wait for "commit".
5. **Record the hash (on approval).** Show `git rev-parse HEAD`. Ask the human
   whether to write it to `docs/agent-runs/phase-NN/commit.txt` and to the
   accepted-hash line of `human-gate.md`. If they say yes, write the hash only,
   then commit with message `Record Phase N ratified commit hash`.
6. **Constitutional phases.** If `.claude/**`, `.mcp.json`, `CLAUDE.md`, or
   `docs/agents.md` changed, remind the human to restart the session before the
   next phase.

End with the two commit hashes, or `STATUS: BLOCKED-ON human` naming the
missing item.
