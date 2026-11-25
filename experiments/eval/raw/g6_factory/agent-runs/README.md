# Agent run evidence

This directory holds the phase-by-phase evidence showing that ScholarChain was built through the repository-defined agentic workflow. It is deliverable D03.

## Ownership

- These records are **human-owned evidence**, not agent-authored implementation artifacts.
- The orchestrator may assemble agent final reports, reviewer and test reports, and deterministic command output here, copied verbatim.
- No agent may write, rewrite, soften, or delete a human decision. That covers `human-gate.md`, `commit.txt`, ratification statements, and any human-authored note.
- A correction to a past record goes in as a new, dated addendum file. The original is never edited.
- factory-engineer authored this README once, by explicit human assignment in Phase 1. It does not own the directory.

## What is never stored

- **No hidden model reasoning.** Records hold work orders, final reports, deterministic command output, review findings, and human decisions. They hold no chain-of-thought, scratchpad content, or transcript of private model reasoning. A final report's stated ASSUMPTIONS and RISKS are part of the report and are kept.
- **No secrets.** No credentials, tokens, secret values, or `.env` contents appear here. Before archiving, command output is redacted: secret values are replaced with `<REDACTED:NAME>`, and the variable name is kept.

## Layout

There is one directory per phase, and `NN` is the two-digit phase number:

```text
docs/agent-runs/
  README.md
  phase-00/
  phase-01/
  ...
  phase-17/
  maintenance-<short-slug>/   recurring work outside a numbered phase
                              (bug fix, dependency update, incident follow-up,
                              rollback, experiment rerun, docs refresh)
```

Each phase directory contains:

| File | Required | Author | Content |
|---|---|---|---|
| `prompt.md` | Always | Human | The exact phase work order given to the orchestrator, verbatim. Separate delegated work orders go in as sections, in invocation order. |
| `agent-report.md` | Always | Owning agent's final report, archived by the orchestrator | Final report of each owning agent, verbatim, in invocation order. Each report has every field listed below. |
| `commands.md` | Always | Orchestrator, pasted verbatim | Deterministic command output the gate relies on: `sbt check`, validators, `bash -n`, JSON parse, `terraform fmt`/`validate`/`plan` summaries and checksums, smoke tests, run IDs. Each entry gives the exact command, working directory, exit code, and output (redacted as above). |
| `review-report.md` | When review was required | code-reviewer final report | APPROVE or REQUEST_CHANGES, plus each finding with severity, file and line, failure input, impact, and owning agent. |
| `test-report.md` | When test-engineer ran | test-engineer final report | Exact counts, failures, requirement coverage, and residual risks. |
| `repair-01.md`, `repair-02.md`, ... | When any finding or BLOCKED-ON occurred | Orchestrator | One file per repair iteration (see below). |
| `human-gate.md` | Always | Human only | The human gate decision (see below). |
| `commit.txt` | Always | Human only | The accepted commit hash, and nothing else on the first line. |

`maintenance-*` directories use the same files.

### Required fields in `agent-report.md`

```text
STATUS: COMPLETE | BLOCKED-ON | FAILED
OWNER:
WORK ORDER:
FILES CREATED:
FILES MODIFIED:
COMMANDS RUN:
TEST RESULTS:
VALIDATION RESULTS:
ASSUMPTIONS:
RISKS:
MANUAL ACTION REQUIRED:
BLOCKED-ON OWNER:
BLOCKED-ON EVIDENCE:
NEXT GATE:
```

A command reported as successful must have its observed output in `commands.md`.

### Repair records (`repair-NN.md`)

Each repair record contains:

- **Trigger:** the reviewer finding, failing test, or `BLOCKED-ON` event, quoted, with the source report named.
- **Blocked agent and owning agent:** routing always passes through the orchestrator. Subagents do not invoke one another.
- **Work order given to the owner:** verbatim.
- **Owner's final report:** verbatim.
- **Gate rerun evidence:** the commands and their output.
- **Blocked-agent rerun:** confirmation that it ran in a fresh context, with its final report or a pointer to it.
- **Outcome:** resolved, or escalated to the human.

### Human gate decision (`human-gate.md`)

The human writes this file. It must state:

1. **What was reviewed:** the files, diffs, reports, plans, and probe results.
2. **What was accepted or rejected,** and why.
3. **Manual changes:** every manual edit, with the file and a reason, or "none".
4. **Remaining risk:** known issues carried forward.
5. **Ratification statement:** an explicit sentence in the human's own words, for example: "I, <name>, ratify the Phase NN changes listed above on <date>." Constitutional phases must also confirm that the session was restarted before the next phase.
6. **Accepted commit hash:** the same value as in `commit.txt`.

A phase counts as accepted only when a human-authored `human-gate.md` contains a ratification statement and a commit hash. An agent report that says "approved" is not ratification.

## Classification for the final report

The final report must distinguish four kinds of work, and these records support that. Tag each accepted artifact in `human-gate.md` as one of:

- agent-generated and accepted without change
- agent-generated and repaired by another agent (link the repair record)
- agent-generated and manually edited (disclose it)
- human-authored (prompts, labels, decisions, explanations)
