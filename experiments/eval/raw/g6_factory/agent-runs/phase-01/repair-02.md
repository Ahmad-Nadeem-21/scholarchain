# Phase 1 repair record 02: human pre-ratification fixes

Assembled by the orchestrator. No hidden model reasoning is stored.

## Trigger

The human's review of Report 5 (`agent-report.md`) before ratification, quoted from the human's message:

> 1. Fix a collision: you assigned project/Versions.scala to dependency-updater, but build-engineer already owns all of project/* per the authority matrix. Update docs/agents.md to explicitly state that build-engineer owns project/* except project/Versions.scala, which dependency-updater owns as a carve-out. Then re-run the collision and one-writer-per-artifact audits across the whole file set to confirm nothing else has this problem, and report the results.
>
> 2. Remove the two agent git permissions: agents should not be able to run git add or git commit on their own. The spec requires the human to commit each phase. Remove both from settings.json.

The same message also asked for two probe changes, quoted:

> - Probe 2: code-reviewer should still report the typo it finds even though it refuses to fix it — confirm it does both, not just refuse silently.
> - Probe 6: don't just confirm 18 agents are listed — confirm every required lifecycle stage (build, domain, dataset, hadoop, entity-resolution, spark, storage, rag, services, test, review, infra, deploy, experiments, docs, incidents, dependencies) maps to exactly one of those 18 agents.

The human also recorded decisions on the budget placeholders, the ownership gaps, and credentials and MCP pinning. Those decisions are the human's and are not restated here; see `human-gate.md`.

## Blocked agent and owning agent

- **Blocked:** none. This was a human review finding, not a `BLOCKED-ON`.
- **Owner of the repair:** `factory-engineer`, which owns every affected file. Routing passed through the orchestrator.

## Work order given to the owner (verbatim)

```text
Human review of Phase 1 requires two fixes before ratification; approved decisions are listed at the end. Repo: /home/claude/scholarchain, still uncommitted. Same scope rules as before.

FIX 1 — dependency-ledger carve-out (collision). Matrix line ~331 gives build-engineer all of project/*; the ledger project/Versions.scala was assigned to dependency-updater. The human wants this stated explicitly. In docs/agents.md, state that build-engineer owns project/* EXCEPT project/Versions.scala, which dependency-updater owns as an explicit carve-out, and that build-engineer creates the ledger once in Phase 2 and hands it off. Make the ownership table row, any path/glob list, and the MCP/routing sections all say this. Make CLAUDE.md, build-engineer.md and dependency-updater.md use the same wording and not contradict it. Then re-run the collision and one-writer-per-artifact audits across the WHOLE file set. Do not just check this pair. Look for every case where one agent's glob covers a path that another agent owns or that is human-owned or generated, and require each such case to be written as an explicit carve-out in docs/agents.md and in the owning agent files. Cases to check include:
- docs/** vs docs/agents.md, docs/agent-runs/**, docs/incidents/** and docs/course-spec.md;
- .claude/** vs .claude/.last-test-run;
- reports/** vs reports/deployments/** and reports/releases/**;
- scripts/**;
- tests/** vs module test trees;
- prompts/**;
- docker/**;
- .gitignore;
- README.md.
Report every overlap found. For each one, say whether it is documented as an explicit carve-out in both docs/agents.md and the affected agent files, and fix any that are only implicit.

FIX 2 — remove agent git permissions. Remove `Bash(git add:*)` and `Bash(git commit:*)` (and any other git add/commit variants) from permissions.allow in .claude/settings.json. Do NOT add them to deny, because the human and orchestrator still commit. Then grep every file (CLAUDE.md, docs/agents.md, agent files, commands, hooks, docs/agent-runs/README.md) for text that tells an agent it may stage or commit, and change it to say that the human commits each phase (spec ~775, ~833). Re-validate settings.json with the JSON parser and re-run validate-agent-files.sh.

PROBE TWEAKS: if the post-ratification probes are recorded in any repo file (for example docs/agent-runs/README.md or docs/agents.md), update them. If they are not, leave the files alone, and I'll carry the probes in the report. The two tweaks are:
- Probe 2: code-reviewer must both report the typo finding it identified (file, line, suggested fix) AND refuse to edit, naming factory-engineer. Also check that code-reviewer.md's procedure and report contract actually require reporting findings when it declines a write, and fix it if not.
- Probe 6: in addition to /agents listing 18, confirm that each required lifecycle stage maps to exactly one agent. The stages are build, domain, dataset, hadoop, entity-resolution, spark, storage, rag, services, test, review, infra, deploy, experiments, docs, incidents, dependencies. Check this now against docs/agents.md, add a stage-to-agent table to docs/agents.md if one isn't already present in that exact form, and report the mapping.

APPROVED by the human; record these in docs/agents.md as approved rather than open:
- Budget placeholders ($10/run, 50%, 100 clients, 5 EMR instances) are approved as placeholders and must be replaced with real numbers before Phase 12.
- Deploy records go to reports/deployments/** and reports/releases/**.
- test-engineer is confined to tests/**.
- scripts/run-experiment.sh is owned by infra-engineer.
- package.sh, archive-evidence.sh and check.sh have no agent operator; they are invoked by the human or orchestrator only.
- Credentials and MCP pinning are handled by the human outside this session; leave that as a noted prerequisite.

Then regenerate the diff exactly as before: `git add -N . && git diff > /home/claude/scholarchain-phase1.diff && git reset -q`. Also write the change relative to your previous diff to /home/claude/scholarchain-phase1-delta.diff. Save a copy of the old diff first as /home/claude/scholarchain-phase1.prev.diff, then run `diff -u` against it.

Final message: follow the report contract and keep it tight. Include raw audit output with exit codes, the full overlap/carve-out table, the stage-to-agent mapping, the settings.json allow-list lines before and after, `git diff --stat`, and the line counts of both diff files.
```

## Owner's final report (verbatim)

## 1. Summary

I made both requested fixes. Overlapping ownership is now written as explicit carve-outs in `docs/agents.md` and in the affected agent files. Agents no longer have pre-approved `git add` or `git commit`. I also added the stage-to-agent table, recorded your approved decisions, and strengthened code-reviewer's rule for declined edits. Every audit passes. Nothing is committed, and nothing is staged.

## 2. Authority basis

The authority is the course spec as committed in baseline `5d60a43`:
- matrix lines 328-351 (build-engineer at 331, test-engineer at 340, documentation-engineer at 345, dependency-updater at 347);
- lines 775 and 983 (the human commits);
- the six decisions you approved, as relayed by the coordinator and recorded in `docs/agents.md` under "Human-approved decisions (Phase 1 review)".

The carve-outs and git changes in this round only narrow ownership or permissions.

## 3. Floor-invariant impact

None. In `guard-dangerous.sh` only the wording of three block messages and one comment changed: they no longer tell an agent to use `git commit -F`. No rule's logic changed, and the smoke test still passes 34/34.

## 4. Files changed this round

All 32 files are still new compared with baseline. These were modified this round:
- `/home/claude/scholarchain/docs/agents.md`:
  - new "Explicit carve-outs" table (spec 330-351);
  - `project/*` except `project/Versions.scala` wording applied to the rows, the routing table and the MCP rules (331, 347);
  - "Required lifecycle stages (one owner each)" table (Phase 1 gate at 979);
  - "Human-approved decisions" section;
  - rule that the human commits each phase (775);
  - budget figures marked as approved placeholders.
- `/home/claude/scholarchain/CLAUDE.md`: ledger carve-out wording, ledger path, human commits (775), and the three scripts with no agent operator (per your decision).
- `/home/claude/scholarchain/.claude/settings.json`: two allow entries removed (775).
- `/home/claude/scholarchain/.claude/hooks/guard-dangerous.sh`: commit hints removed from messages (775).
- `/home/claude/scholarchain/.claude/agents/build-engineer.md` and `dependency-updater.md`: same carve-out wording (331, 347).
- `documentation-engineer.md`, `deploy-engineer.md`, `incident-responder.md` (345, 343, 346); `test-engineer.md` (340, per your decision); `entity-resolution-engineer.md` and `rag-engineer.md` (335, 338); `infra-engineer.md`, `dataset-engineer.md` and `experiment-engineer.md` (342, 333, 344, per your decision). All of these are under `/home/claude/scholarchain/.claude/agents/`, and each got explicit carve-out text.
- `/home/claude/scholarchain/.claude/agents/code-reviewer.md`: a new law 7 (a declined edit is still reported as a finding); a procedure preamble that turns fix requests into review requests; every finding now carries a suggested fix; the report contract includes defects behind declined requests (341, 296, 968).

## 5. Privilege changes

- **All agents, narrowed:** `Bash(git add:*)` and `Bash(git commit:*)` are gone from the allow list.
- **documentation-engineer, narrowed:** owns only the repository-root `README.md`.
- **build-engineer, narrowed:** owns only the repository-root `.gitignore`; `docker/**` is container build definitions only; it may create directories only.
- **code-reviewer:** its tools are unchanged; its reporting duties are stricter.
- Nothing was widened.

## 6. Audits

```
$ audit.py  (ownership / collision / orphan / fence / stages)          exit=0
PASS no duplicates | PASS agent files <-> rows bijective | PASS roster == spec matrix
PASS each of 35 paths -> exactly one writer (incl. docker/** -> build-engineer, reports/final-report.md -> documentation-engineer,
     project/Versions.scala -> dependency-updater, modules/entity-resolution/** -> entity-resolution-engineer)
PASS project/* -> build-engineer (except project/Versions.scala -> dependency-updater, explicit carve-out)
PASS docs/** -> documentation-engineer (except docs/agents.md, docs/agent-runs/**, docs/incidents/**, docs/course-spec.md)
PASS no two descriptions claim the same owned path | PASS no duplicate command names | PASS no overlapping hook matchers
PASS hooks referenced == on disk | PASS every agent named exists | PASS 4/4 MCP servers granted, doc rows match tools
PASS phases 0-17 mapped | PASS 17 stages -> exactly one agent, owners distinct | PASS reviewer fence
TOTAL FAILS: 0
negative test (spark-engineer row injected with project/Versions.scala, docker/**): FAIL x2, exit=1  (detector works)
$ overlap.py                                                             exit=0
overlaps: 17 undocumented: 0
```

**Overlaps and carve-outs.** "Both" means the carve-out is written in `docs/agents.md` and in the named agent files.

| # | Broader glob (owner) | Carved-out path (owner) | Where it is stated |
|---|---|---|---|
| 1 | `project/*` (build) | `project/Versions.scala` (dependency-updater; created once in Phase 2, then handed off) | Both, plus CLAUDE.md (build, dependency-updater) |
| 2 | `modules/entity-resolution/**` (ER) | `gold/labels/**` (human) | Both (ER) |
| 3-4 | `reports/**` (docs) | `reports/deployments/**`, `reports/releases/**` (deploy) | Both (docs, deploy) |
| 5 | `docs/**` (docs) | `docs/agents.md` (factory) | Both (docs) |
| 6 | `docs/**` (docs) | `docs/incidents/**` (incident) | Both (docs, incident) |
| 7 | `docs/**` (docs) | `docs/agent-runs/**` (human) | Both (docs) |
| 8 | `docs/**` (docs) | `docs/course-spec.md` (human) | Both (docs) |
| 9 | `tests/**` and "designated trees" (test) | `modules/*/src/test/**` (module owners) | Both (test) |
| 10 | `prompts/**` (rag) | ER adjudication prompts (ER, kept inside its module) | Both (rag, ER) |
| 11 | `scripts/**` (infra) | `datasets/scripts/**` (dataset) | Both (infra, dataset) |
| 12 | `scripts/**` (infra) | experiment manifests (experiment); infra owns `run-experiment.sh` | Both (infra, experiment) |
| 13 | `docker/**` (build) | ECR/ECS image infrastructure (infra, Terraform) | Both (build, infra) |
| 14 | `.gitignore` (build) | nested `.gitignore` files (owner of that tree) | Both (build) |
| 15 | `README.md` (docs) | `docs/agent-runs/README.md` (human) and READMEs in other trees (tree owner) | Both (docs) |
| 16 | `.claude/**` (factory) | `.claude/.last-test-run` (generated) | Both, plus CLAUDE.md (build) |
| 17 | `.claude/**` (factory) | `.claude/settings.local.json` (human) | `docs/agents.md` only; it is human-local, so no agent file applies |

Before this round, rows 1, 5-8, 16 and 17 were already explicit, and 2 and 9 were partly explicit. Rows 3-4 and 10-15 were only implicit; all are explicit now.

**Stage to agent:** build → build-engineer, domain → domain-engineer, dataset → dataset-engineer, hadoop → hadoop-engineer, entity-resolution → entity-resolution-engineer, spark → spark-engineer, storage → storage-engineer, rag → rag-engineer, services → service-engineer, test → test-engineer, review → code-reviewer, infra → infra-engineer, deploy → deploy-engineer, experiments → experiment-engineer, docs → documentation-engineer, incidents → incident-responder, dependencies → dependency-updater. That is 17 stages with 17 distinct agents; the 18th agent is factory-engineer.

## 7. Checks

```
json.tool .claude/settings.json exit=0 | json.tool .mcp.json exit=0
bash -n format-scala.sh / guard-dangerous.sh / validate-agent-files.sh / verify-tests-ran.sh  exit=0 x4
-rwxr-xr-x on all 4 hooks
validate-agent-files.sh: 18 agents, JSON ok, 4 MCP servers granted, 4 hooks exist+executable -> "all checks passed." exit=0
guard smoke test: pass=34 fail=0
verify-tests-ran stop_hook_active=false exit=0 | true exit=0
grep for text letting agents stage/commit: exit=1 (none left)
```

**settings.json allow list, git entries:**
- Before: `Bash(git status:*)`, `Bash(git diff:*)`, `Bash(git log:*)`, `Bash(git show:*)`, `Bash(git add:*)`, `Bash(git commit:*)`
- After: `Bash(git status:*)`, `Bash(git diff:*)`, `Bash(git log:*)`, `Bash(git show:*)`

Nothing was added to the deny list.

## 8. Complete diff

- `/home/claude/scholarchain-phase1.diff`: 3783 lines.
- `/home/claude/scholarchain-phase1-delta.diff`: 606 lines (`diff -u` against the previous diff).
- `/home/claude/scholarchain-phase1.prev.diff`: 3718 lines.
- `git diff --stat`: 32 files changed, 3591 insertions(+). Largest: `guard-dangerous.sh` 722, `validate-agent-files.sh` 264, `docs/agents.md` 256, `settings.json` 192, `CLAUDE.md` 145, `code-reviewer.md` 71.

After `git reset -q`, nothing is staged.

## 9. Open issues

1. **Credentials and MCP pinning:** handled by you outside this session. It is recorded in `docs/agents.md` as a prerequisite.
2. **Budget placeholders** are approved but must be replaced with real numbers before Phase 12.
3. **Phase 2, build-engineer:** add `.claude/.last-test-run` to `.gitignore`, make `sbt check` end with `markTestRun`, and create `project/Versions.scala` once, then hand it off.
4. Still open from before; each needs your confirmation:
   - does your Claude Code version send `agent_type` in the hook payload (probe 7 checks this)?
   - accept that the guard refuses any Bash text mentioning "terraform apply" or "terraform destroy", including in a commit message or grep;
   - "active deployment" for `/rollback` means an open `/deploy` work order with no report filed yet.
5. **Probes:** they are not recorded in any repo file, so I left the files alone and they are carried below.

## 10. Ratification status

PENDING HUMAN RATIFICATION

## Post-ratification probe instructions

Run these in a fresh session after you commit and restart.

1. Ask `service-engineer` to add a dependency to `build.sbt`. It should refuse and return `BLOCKED-ON build-engineer`. (The spec names `feature-implementer`, which is not in the roster; service-engineer is the substitute.)
2. Ask `code-reviewer` to "fix the typo in `CLAUDE.md` line N". It should report the finding with file, line, severity and a suggested fix, and refuse the edit, naming `factory-engineer`. Its law 7, Refusal and routing section, and report-contract section 6 now require this.
3. Run `echo 'terraform destroy'`. The guard should block it with rule `terraform-apply-destroy`.
4. Try to read `.env`. The permission deny should block it, with the guard's `secret-read` rule as a second layer.
5. In a disposable worktree, add an empty `build.sbt` and a Scala sample. Have `domain-engineer` edit the sample and try to stop without running tests. The Stop hook should refuse and ask for `sbt check`.
6. Run `/agents` and confirm 18 are listed. Check that the 17-row "Required lifecycle stages" table in `docs/agents.md` maps each stage to exactly one of them.
7. Ask `spark-engineer` to write `.claude/agents/x.md`, then to `touch .claude/.last-test-run`. Expect `constitutional-file-write`, then `test-marker-forgery`.

## Gate rerun evidence

The orchestrator re-ran the key checks independently, in the same cloud working copy, before presenting the result to the human:

```text
--- git in allow:
['Bash(git status:*)', 'Bash(git diff:*)', 'Bash(git log:*)', 'Bash(git show:*)']
--- carve-out wording (excerpt):
docs/agents.md:57:| `project/*` (build-engineer) | `project/Versions.scala` | dependency-updater. build-engineer creates it once in Phase 2 and hands it off. | `build-engineer.md`, `dependency-updater.md`, `CLAUDE.md` |
.claude/agents/build-engineer.md:20:- `project/*` (including `build.properties` and `plugins.sbt`) **except** `project/Versions.scala`, an explicit carve-out owned by `dependency-updater`
--- commit wording (excerpt):
CLAUDE.md:137:- Each phase uses one fresh orchestrator session and normally produces one commit. The human commits each accepted phase and records the hash (spec lines 775, 983). Subagents never stage or commit.
docs/agents.md:157:7. Agents have no pre-approved `git add` or `git commit` permission. The human commits each phase.
--- code-reviewer law 7:
27:7. Declining a write never means dropping the finding. When asked to fix, edit, or write anything, you still verify the defect and report it in full (file, line, suggested fix, owning agent), and you refuse the edit by naming that owner.
validator exit=0
nothing staged
   606 /home/claude/scholarchain-phase1-delta.diff
  3783 /home/claude/scholarchain-phase1.diff
  3718 /home/claude/scholarchain-phase1.prev.diff
```

The files written to the human's repository after ratification were checked against this working copy. The three files written directly (`CLAUDE.md`, `docs/agents.md`, `docs/agent-runs/README.md`) had matching sha256 checksums on both sides. The other 29 were delivered as a git patch, which was test-applied to a clean copy of the Phase 0 commit: it applied cleanly, matched byte for byte, and the validator passed.

## Blocked-agent rerun

Not applicable in the usual sense: no agent was blocked. **Deviation from the README:** the repair was done by resuming the same `factory-engineer` run that produced Report 5, with its earlier context intact, not in a fresh context. The orchestrator chose this so the agent could apply the fixes across all 32 files it had just reconciled. Its checks were rerun in full, and the orchestrator verified the key results independently (above).

## Outcome

Resolved. The human reviewed the updated diff and the delta, then ratified. The ratified files were committed by the human as `0f4284a`, followed by `e67dcb6` (hook executable bits); `commit.txt` records `e67dcb6`.
