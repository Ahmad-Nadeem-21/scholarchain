---
name: repair-loop
description: Turn a ScholarChain REQUEST_CHANGES review into repair work orders, route each to its owning agent, rerun the gates, and send the result back to code-reviewer - one repair-NN record per iteration.
argument-hint: <phase-number> <review-report-path>
disable-model-invocation: true
allowed-tools: Agent, Task, Read, Grep, Glob, Bash(git status --porcelain), Bash(git diff --stat), Bash(bash .claude/hooks/verify-tests-ran.sh --check)
---

# /repair-loop

Arguments: `$ARGUMENTS` (phase number, then the review report to act on,
for example `docs/agent-runs/phase-07/review-report-01.md`).

You are the orchestrator. You route; you do not fix. Subagents never call
each other (spec line 290): every hand-off passes through you.

## Steps

1. **Read the review.** Parse each finding: ID, severity, file and line,
   failure input, impact, and owning agent. If the verdict is APPROVE, say so
   and stop.
2. **Group by owner.** One work order per owning agent, using the
   docs/agents.md ownership map and its carve-outs (more specific path wins).
   A finding whose file has no clear owner, or that would cross ownership, is
   escalated to the human, not guessed.
3. **Ask the human first** when a finding needs a decision (a contract, schema,
   threshold, or "accept as known risk"). List those findings with the options
   and wait. Record the human's answer as a binding constraint in the work
   order, in their words. Never decide it yourself.
4. **Number the iteration.** Use the next free number in
   `docs/agent-runs/phase-NN/`. Earlier phases use `repair-NN.md`; Phase 7 uses
   `repair-NN-<owner>.md`. Follow whatever the phase folder already uses.
5. **Dispatch.** For each owner, invoke the agent with one work order:
   - Trigger (quoted findings, report named)
   - Human constraints (binding), if any
   - Files in scope (owner's paths only)
   - Gate: isolated test runs first, then the owner's gate. For Scala work,
     use the Metals MCP `compile-module` / `test` tools for the inner loop and
     one full `sbt check` at the end.
   - Required final report fields (docs/agent-runs/README.md)
   Independent owners may run in parallel; owners that touch shared contracts
   run in sequence.
6. **Record.** Write `repair-NN*.md` with the README's required sections:
   Trigger, Blocked and owning agent, Work order (verbatim), Owner's final
   report (verbatim, or labeled as a summary), Gate rerun evidence, Blocked-agent
   rerun, Outcome. Paste command output into `commands.md` verbatim, redacted.
7. **Check the marker.** Run `bash .claude/hooks/verify-tests-ran.sh --check`.
   A stale marker means the repair is not complete: report BLOCKED-ON
   build-engineer or the owner, do not proceed.
8. **Re-review.** Invoke code-reviewer in a fresh context on the repair diff,
   and save its verdict as the next `review-report-NN.md`.
9. **Loop or stop.** If REQUEST_CHANGES, go back to step 1 with the new report.
   Stop after 3 iterations without convergence on the same finding and
   escalate to the human with the finding history.

End with the final verdict, the repair files written, and the next gate
(`/ratify-phase N` when the review is APPROVE and the marker is fresh).
