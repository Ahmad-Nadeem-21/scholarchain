# Phase 1 agent reports

Assembled by the orchestrator (the main session) from the final reports returned by `factory-engineer` during Phase 1. Per `docs/agent-runs/README.md`, this file holds final reports only: no hidden model reasoning, scratchpad content, or private transcript is stored. Reports appear in invocation order.

## How this file is built

- **Verbatim reports.** Each "Final report (verbatim)" section is the agent's final message exactly as returned. The only change is removing the display indentation the tool added to every line, plus the surrounding frame line.
- **Field index (orchestrator-assembled).** `README.md` requires STATUS, OWNER, WORK ORDER, … fields in each report. `factory-engineer.md` defines a different, 10-section report contract, so the verbatim reports do not carry those field names. Before each report, the orchestrator adds a field index that maps the README fields to what the report says. The index is a summary, not agent output, and where it differs from the verbatim report the report wins.
- **Work orders.** `README.md` puts delegated work orders in `prompt.md`, which is human-owned. The orchestrator did not edit `prompt.md`; each delegated work order is reproduced verbatim here instead.
- **Command evidence.** The command output quoted in these reports was produced in the orchestrator's cloud working copy (`/home/claude/scholarchain`, a copy of the Phase 0 commit `26cac33` re-committed as local baseline `5d60a43`), not on the human's machine. `commands.md` holds the output the human gate relied on.
- **Report format mismatch.** The mismatch between `factory-engineer.md`'s report contract and the README's field list is itself carried forward as a finding (see the end of this file).

## Invocation log

| # | Invocation | Result |
|---|---|---|
| — | `factory-engineer`, single run over the whole Phase 1 request | Rejected by the human before it ran (twice). No output, no files. |
| 1 | `factory-engineer`, thread A: `CLAUDE.md`, `docs/agents.md`, `docs/agent-runs/README.md` | Report 1 |
| 2 | `factory-engineer`, thread B: 17 agent role files | Report 2 |
| 3 | `factory-engineer`, thread C: `settings.json` and 4 hooks | Report 3 |
| 4 | `factory-engineer`, thread D: `.mcp.json`, `mcp-trust.md`, 5 commands | Report 4 |
| 5 | `factory-engineer`, integration and audit pass | Report 5. This was also repair iteration 1; see `repair-01.md`. |
| 6 | `factory-engineer`, same agent resumed with the human's pre-ratification fixes | Final report is in `repair-02.md`. |

Threads 1–4 ran in parallel. Each wrote a disjoint set of files in the same working tree, so no worktrees were needed. Thread 5 ran after all four finished.

## Shared conventions given to threads 1–4

The orchestrator gave all four threads the same conventions. Two of them conflicted with the spec: script paths under `infra/scripts/` and the test marker at `target/.last-sbt-check`. The spec says top-level `scripts/` and `.claude/.last-test-run`. The threads flagged the conflict, and thread 5 realigned every file to the spec (`repair-01.md`). The error was the orchestrator's, not the agents'.

---

## Report 1 — thread A (CLAUDE.md, docs/agents.md, docs/agent-runs/README.md)

### Field index (orchestrator-assembled)

```text
STATUS: COMPLETE
OWNER: factory-engineer
WORK ORDER: thread A, reproduced below
FILES CREATED: CLAUDE.md; docs/agents.md; docs/agent-runs/README.md
FILES MODIFIED: none
COMMANDS RUN: in-scope file checks only (import line, no one-run details)
TEST RESULTS: not applicable (no source)
VALIDATION RESULTS: in-table collision check passed; orphan check deferred to integration
ASSUMPTIONS: see report section 9, items 1-8
RISKS: see report section 9
MANUAL ACTION REQUIRED: human ratification
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human constitutional ratification and code review
```

### Work order (verbatim)

```text
Phase 1, thread A of 4 (parallel). Repo: /home/claude/scholarchain. Other threads are writing other files at the same time. Write ONLY: CLAUDE.md, docs/agents.md, docs/agent-runs/README.md. Do not touch any other file, do not commit, do not run git add.

Authority basis: docs/course-spec.md. Read: lines 1-130 (goal, capability), 206-352 (architecture, control model, authority matrix), 353-406 (factory artifacts, hooks, MCP), 407-434 (stack), 670-840 (layout, agentic build, submission), each phase header and its first paragraph for Phases 0-17 (grep '^## Phase'), 2706-2760 (security, cost), 2786-2816 (agent evidence), 3111-3153 (incident, cleanup). Cite line numbers.

SHARED CONVENTIONS (all threads use these exactly):
- Agents (18, exact names): factory-engineer, build-engineer, domain-engineer, dataset-engineer, hadoop-engineer, entity-resolution-engineer, spark-engineer, storage-engineer, rag-engineer, service-engineer, test-engineer, code-reviewer, infra-engineer, deploy-engineer, experiment-engineer, documentation-engineer, incident-responder, dependency-updater. The orchestrator is the main session, not a file.
- Hooks: .claude/hooks/guard-dangerous.sh (PreToolUse Bash + Read/Edit/Write path fence), format-scala.sh (PostToolUse Edit|Write), verify-tests-ran.sh (Stop/SubagentStop), validate-agent-files.sh (script + PostToolUse on .claude/** edits).
- Test marker: target/.last-sbt-check, touched by the `sbt check` alias (build-engineer will define it in Phase 2). Stop hook blocks when any *.scala / *.sbt / project/** file is newer than the marker.
- Commands: .claude/commands/{deploy,rollback,incident,run-pipeline,experiment}.md.
- Approved scripts (future, infra-engineer-owned, not yet created): infra/scripts/deploy.sh, rollback.sh, smoke-test.sh, run-pipeline.sh, cleanup.sh; experiments run via experiments/run-experiment.sh (experiment-engineer-owned).
- Approved environments: dev (default), staging; prod does not exist for this course project unless the human adds it.
- Module layout: take it from the spec's "Recommended repository layout" (~line 670). Use the same paths in agents.md as the matrix.
- code-reviewer tools: Read, Grep, Glob only.

Requirements for your files (human's request):
1. CLAUDE.md: identify ScholarChain as a Scala 3, Hadoop, Spark, AWS, Graph-RAG project; module dependency boundaries (which module may depend on which, derived from spec layout/architecture); `sbt check` as repository definition of done; one-owner-per-artifact rule; feature tests for every behavior change; provenance for every data transformation and runtime claim; secrets only through AWS Secrets Manager or approved local placeholders; all AWS infrastructure through Terraform; direct cloud-console mutation forbidden as an implementation path; commands section; architecture and security invariants; import docs/agents.md with the `@docs/agents.md` import syntax. Keep it shared project memory only: no one-run task details.
2. docs/agents.md: transcribe the complete ownership table for all 18 agents refined to exact paths (resolve the `.claude/**` vs docs/agent-runs split; docs/agent-runs/** is human-owned evidence per line ~351; docs/incidents/** is incident-responder; everything else under docs/** except agents.md is documentation-engineer; .gitignore is build-engineer); a "must not" and primary gate column; lifecycle-to-agent routing table covering Phases 0-17 plus recurring work (bug fix, dependency update, incident, rollback, experiment rerun, docs refresh, review); escalation rules for constitutional changes, data destruction, security changes, terraform apply, deployment, expensive scale changes (define thresholds from the spec's cost controls or state conservative ones), and ambiguous ownership; state that subagents do not invoke one another and all routing passes through the orchestrator; BLOCKED-ON protocol; human gates list.
3. docs/agent-runs/README.md: phase evidence format (directory per phase, work order, final agent reports, deterministic command output, review findings, human gate decision with ratification statement and commit hash, repair records); state that hidden model reasoning is not stored; state these records are human-owned and agents may not rewrite human decisions. Note: this path is outside your owned list; the human explicitly assigned this README in this request. Author only the README.

Final message: list files written, a per-file authority justification with spec line citations, and any open issues (spec gaps, assumptions). Do not paste file contents.
```

### Final report (verbatim)

I wrote the three files. They are proposals only and have no effect until you ratify them and restart the session. They were not committed or staged, and I touched no other file.

## 1. Summary
I created the shared project memory file, the ownership, routing and escalation map it imports, and the README defining the phase evidence format. They cover all 18 agents and use exactly the shared conventions you gave.

## 2. Authority basis
Everything rests on `docs/course-spec.md`. None of it has been ratified yet.
- **Phase 1 work order**, lines 900-963: items 1, 2 and 7 at lines 905-915, 917-921 and 955-957.
- **Control model**, lines 279-305: subagents don't call each other (line 290), `BLOCKED-ON` (line 304), no self-approval (line 305).
- **Authority matrix**, lines 324-351, including the rule that `docs/agent-runs/**` is human-owned (line 351).
- **Required factory artifacts**, lines 353-375, including the rule against storing hidden reasoning (line 375).
- Hook and permission floor (377-392), MCP policy (394-405), technology stack (407-433).
- Repository layout (670-757), phase procedure and report fields (759-798), submission requirements (800-840).
- Phase 0-17 purposes and gates (842-2190), security and cost controls (2706-2757), agent evidence (2786-2815), incidents and cleanup (3111-3152).

**Per-file justification:**
- **`/home/claude/scholarchain/CLAUDE.md`** (factory-owned per line 330)
  - Contents required by line 359 and lines 905-915.
  - Module boundaries come from the architecture diagram (239-275), the layout (715-722), the sbt projects (1001-1008) and the Provided/Test/Runtime scoping rules (1017-1019).
  - Security invariants come from lines 2724-2739 and the hook floor at 381-386.
  - Uses the `@docs/agents.md` import.
- **`/home/claude/scholarchain/docs/agents.md`** (factory-owned per line 330)
  - Contents required by line 360 and lines 917-921.
  - The ownership table transcribes and refines lines 328-347, as line 349 requires.
  - Routing follows the phase work orders.
  - Cost thresholds come from lines 2029 and 2741-2755.
  - The Phase 14 pre-conditions come from lines 1966-1972.
- **`/home/claude/scholarchain/docs/agent-runs/README.md`**
  - This path is outside factory-engineer's ownership. I wrote it because you explicitly assigned it, which the Phase 1 work order also calls for (lines 955-957).
  - It states that the directory is human-owned (line 351) and does not claim it for factory-engineer.
  - The format comes from lines 761, 779-798, 811-815, 373-375 and 2786-2815.

## 3. Floor-invariant impact
None. The files restate the floor invariants and weaken nothing.

## 4. Files changed
All three were created:
- `/home/claude/scholarchain/CLAUDE.md`
- `/home/claude/scholarchain/docs/agents.md`
- `/home/claude/scholarchain/docs/agent-runs/README.md` (this created the `docs/agent-runs/` directory)

## 5. Privilege changes
No agent files were touched in this thread. The ownership map does refine what agents own, relative to the spec matrix:
- **Assigned outright:**
  - `prompts/**` to rag-engineer
  - `docker/**` and compose files to build-engineer
  - `reports/deployments/**` and `reports/releases/**` to deploy-engineer
  - the rest of `reports/**` to documentation-engineer
  - `infra/scripts/**` and `.github/workflows/**` to infra-engineer
  - `project/Versions.scala` to dependency-updater only
- **Newly human-owned:** `docs/course-spec.md` and `modules/entity-resolution/gold/labels/**`.

Each of these needs your explicit ratification.

## 6. Audits
- **Collision:** passes. There are 18 rows in the table, each name appears exactly once, and no two rows claim overlapping paths.
- **Orphans:** I did not run a full check. Agent, hook, command and MCP files are being written by other threads, so the cross-file check has to wait until all four threads finish.
- **One writer per artifact:** passes on paper. Every layout path from lines 672-754 has exactly one writer or is marked human-owned or generated. Rollback is the one thing two agents can do, but it is split by context (deploy-engineer during a deployment, incident-responder otherwise) and neither owns a file for it.

## 7. Checks
There are no JSON or shell files in my scope, so JSON parsing, shell syntax and executable bits don't apply. Frontmatter checks don't apply either. I did confirm that `@docs/agents.md` is on line 142 of `CLAUDE.md` and that none of the three files contains dates, ticket numbers or branch names.

## 8. Complete diff
Not included, because you asked me not to paste file contents. Nothing is staged; all three files are new and can be reviewed in full at the paths above.

## 9. Open issues
1. **Test marker conflict:** the spec (line 1021) names the marker `.claude/.last-test-run`, but the shared convention uses `target/.last-sbt-check`. I followed the convention. build-engineer and the stop-hook thread need to agree on one.
2. **Scripts location:** the spec layout (735-741) and Phase 13 (1890-1930) put scripts in top-level `scripts/` with names like `run-bounded-pipeline.sh`, `plan.sh`, `check.sh`, `package.sh` and `archive-evidence.sh`. The shared convention uses `infra/scripts/` and `run-pipeline.sh`. I followed the convention and folded the extra helpers into infra-engineer's ownership.
3. **Dependency ledger:** the spec gives no file name for it (lines 347 and 1013). I assumed `project/Versions.scala`, created once by build-engineer and afterwards written only by dependency-updater.
4. **Cost thresholds:** the spec gives no dollar amounts (lines 2743-2755). I set conservative ones: USD 10 per run, 50% of the budget, and at most 100 concurrent clients (the top level the spec gives as an example at line 2029). Deployment is blocked until you define a budget. You need to ratify or replace these numbers.
5. **Unstated operators:** these assignments are my assumptions.
   - `/run-pipeline` and cleanup are run by deploy-engineer.
   - Rollback is run by deploy-engineer during a deployment and by incident-responder otherwise. The spec says only that incident-responder may perform approved rollback (line 346).
   - The release manifest is produced by deploy-engineer, even though the Phase 17 work order (lines 2154-2179) is addressed to documentation-engineer.
6. **Gold labels:** the spec gives no path. I made `modules/entity-resolution/gold/labels/**` human-owned, based on the rule that you resolve gold-set examples (line 318).
7. **Probe mismatch:** the required probe (line 968) refers to `feature-implementer`, which is not in the 18-agent roster. That probe needs rewording, for example to use domain-engineer.
8. **Unassigned README:** `docs/agent-runs/README.md` has no ongoing owner. Future changes to it need your decision.

## 10. Ratification status
PENDING HUMAN RATIFICATION

**For the main session to remember:** ScholarChain's approved environments are `dev` (default) and `staging` only.

---

## Report 2 — thread B (17 agent role files)

### Field index (orchestrator-assembled)

```text
STATUS: COMPLETE
OWNER: factory-engineer
WORK ORDER: thread B, reproduced below
FILES CREATED: .claude/agents/{build,domain,dataset,hadoop,entity-resolution,spark,storage,rag,service,test,infra,deploy,experiment,documentation}-engineer.md, code-reviewer.md, incident-responder.md, dependency-updater.md (17 files)
FILES MODIFIED: none (factory-engineer.md unchanged, sha256 recorded)
COMMANDS RUN: frontmatter and tool-fence checks
TEST RESULTS: not applicable (no source)
VALIDATION RESULTS: frontmatter 18/18 pass; reviewer fence pass; collision pass; orphan partial
ASSUMPTIONS: see report section 9, items 1-10
RISKS: see report section 9
MANUAL ACTION REQUIRED: human ratification
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human constitutional ratification and code review
```

### Work order (verbatim)

```text
Phase 1, thread B of 4 (parallel). Repo: /home/claude/scholarchain. Other threads are writing other files at the same time. Write ONLY the 17 new files .claude/agents/<name>.md listed below. Leave .claude/agents/factory-engineer.md unchanged unless the matrix forces a change (if so, report why and still don't rewrite beyond the minimal fix). Do not touch any other file, do not commit, do not run git add.

Authority basis: docs/course-spec.md. Read: 279-352 (control model and authority matrix — the binding source), 353-406, 407-434 (stack), 670-758 (layout), 1660-1747 (Phase 11 review), 1748-1999 (Phases 12-14 infra/deploy), 2000-2070 (experiments), 3088-3153 (tests, incident, cleanup), and skim each role's phase section (grep '^## Phase'). Cite line numbers.

SHARED CONVENTIONS (all threads use these exactly):
- Agents (18): factory-engineer, build-engineer, domain-engineer, dataset-engineer, hadoop-engineer, entity-resolution-engineer, spark-engineer, storage-engineer, rag-engineer, service-engineer, test-engineer, code-reviewer, infra-engineer, deploy-engineer, experiment-engineer, documentation-engineer, incident-responder, dependency-updater. Orchestrator = main session.
- Hooks enforce the floor (guard-dangerous.sh, format-scala.sh, verify-tests-ran.sh, validate-agent-files.sh). Test marker target/.last-sbt-check written by `sbt check`.
- Approved scripts (infra-engineer-owned, future): infra/scripts/{deploy,rollback,smoke-test,run-pipeline,cleanup}.sh; experiments/run-experiment.sh (experiment-engineer). Approved environments: dev, staging.
- Paths from the matrix and the spec's recommended layout.

Each file: frontmatter with `name`, routing-grade `description` in project vocabulary (MapReduce, entity resolution, temporal coauthorship graph, Neptune, S3 Vectors, evidence bundles, groundedness, Terraform plan, etc.) that says when to use it AND when not to, explicit `tools:` field. Body: role, owned artifacts (exact paths), non-negotiable laws, ordered procedure, refusal boundaries (decline and name the correct owner for out-of-scope work; never edit another agent's artifact; never invoke another agent — return BLOCKED-ON <owner> with evidence), and a structured report contract (Summary, Artifacts changed, Tests/commands run with exact output, Gate status, BLOCKED-ON or none, Open issues, Handoff to orchestrator). Keep timeless rules only; no one-run details.

Tool fences (narrowest practical):
- code-reviewer: `Read, Grep, Glob` only. No Edit, Write, Bash.
- test-engineer: Read, Grep, Glob, Write, Edit, Bash; body must restrict writes to tests/** and designated test trees (modules/*/src/test/**) and forbid production edits.
- infra-engineer: Read, Grep, Glob, Write, Edit, Bash; Bash limited in the body to terraform fmt/validate/plan, tflint/checkov/tfsec, bash -n/shellcheck, and read-only AWS inspection (describe/list/get); no apply/destroy, no live deploy, no application source.
- deploy-engineer: Read, Grep, Glob, Bash (no Edit/Write except it may need to write release reports — decide: give Write but restrict body to docs/releases/** or equivalent report path the matrix implies; justify); executes only approved scripts against approved environments after recorded human approval; never authors scripts or Terraform.
- dependency-updater: only version values in the dependency ledger.
- Implementation engineers: Read, Grep, Glob, Write, Edit, Bash.
- documentation-engineer: no Bash unless link check/command replay requires it; justify.
- incident-responder: diagnosis-first; rollback only through approved rollback script with human approval for data/security/destructive actions.
Justify every tool per agent.

Final message: list files written with each agent's tools line, a per-file authority justification with spec line citations, and open issues. Do not paste file contents.
```

### Final report (verbatim)

I've written the 17 agent files, and they pass my frontmatter and tool-fence checks. They are proposals only and take effect only after you ratify them and restart the session. I didn't commit or stage anything, and I didn't touch `factory-engineer.md` because nothing in the authority matrix required a change to it. Several points need your decision before ratification; they're listed under Open issues.

## 1. Summary
New files in `/home/claude/scholarchain/.claude/agents/`, one for each required agent except the factory engineer. Each has `name`, a description that says when to use it and when not to, an explicit `tools:` line, a role, owned paths, laws, a procedure, refusal and routing rules, and the 7-section report contract.

## 2. Authority basis
The course-spec authority matrix (`docs/course-spec.md` lines 324–351) and control rules 1–12 (lines 292–305). The Phase 1 work order is at lines 923–931. The per-file citations are below.

## 3. Floor-invariant impact
None. No hook, permission, or settings file was touched. Every agent body forbids bypassing hooks, and no agent is allowed raw `terraform apply`/`destroy`, force-push, or destructive AWS commands.

## 4. Files changed (all created)
| File | `tools:` line |
|---|---|
| `build-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `domain-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `dataset-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `hadoop-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `entity-resolution-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `spark-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `storage-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `rag-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `service-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `test-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `code-reviewer.md` | Read, Grep, Glob |
| `infra-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `deploy-engineer.md` | Read, Grep, Glob, Write, Bash |
| `experiment-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `documentation-engineer.md` | Read, Grep, Glob, Write, Edit, Bash |
| `incident-responder.md` | Read, Grep, Glob, Write, Edit, Bash |
| `dependency-updater.md` | Read, Grep, Glob, Edit, Bash |

## 5. Privilege changes and authority per file
Every agent is new, so every grant is a widening under the matrix. In all bodies, Write and Edit are limited to the agent's own paths, and Bash is limited to a named list of commands.

- **Six module engineers** (domain, hadoop, entity-resolution, spark, storage, rag, service):
  - **Ownership:** one module each, per matrix lines 332 and 334–339. Phase references: core 1074–1081, hadoop 1120–1172, entity-resolution 1213–1237, spark 1262–1336, storage 1363–1421, rag 1447–1462 and 1497–1561, services 1589–1649.
  - **Why Bash:** each phase requires `sbt check` (control rule 6, line 299).
  - **Extra for storage-engineer:** read-only AWS inspection, to check live service limits (1421) and for the bounded integration profile (1418).
  - **Extra for rag-engineer:** it also owns `prompts/**`. The matrix says "prompts" (338) and the layout has `prompts/runtime` and `prompts/schemas` (728–730).
- **build-engineer:** matrix line 331 and Phase 2 (1001–1048). Bash covers sbt and local image builds. It owns the ledger's structure but not version-only changes (331 "must not: version-only maintenance").
- **dataset-engineer:** matrix line 333 and Phase 3 (1066–1072). Bash covers validation, script syntax checks, and small bounded fetches, since scripts must never download a full corpus by default (1072).
- **test-engineer:** matrix line 340 (writes only in test trees; no production edits) and Phase 11 (1673–1702). It may write only in `tests/**` and `modules/*/src/test/**/adversarial/**`.
- **code-reviewer:** Read, Grep and Glob only. Control rule 3 (296), matrix line 341 ("any write or edit"), and Phase 11 review (1708–1726). It gets no Bash either, because Bash could be used to change files.
- **infra-engineer:**
  - **Ownership:** Terraform and operational scripts, per matrix line 342, rule 4 (297), and Phases 12–13 (1761–1945).
  - **Bash:** limited to terraform fmt/validate/plan/show and read-only `state`, plus tflint, checkov, tfsec, `bash -n`, shellcheck, and read-only AWS inspection.
  - **Explicitly forbidden:** apply, destroy, import, taint, state changes, and running any operational script.
- **deploy-engineer:**
  - **Ownership:** execution reports and release records (matrix 343), rule 5 (298), and Phase 14 (1966–1998).
  - **Write:** limited to new files under `reports/deployments/**` and `reports/releases/**`. The matrix makes these reports this agent's artifacts, and the Phase 14 gate says "Deployment report is archived" (1998).
  - **No Edit:** existing records can't be rewritten; a correction is a new record.
  - **What it runs:** only the five approved scripts, only against dev or staging, and only after a recorded human approval of the SHA, plan checksum, account and Region (1968–1972).
- **experiment-engineer:** matrix line 344 and Phases 15–16 (2013–2069, 2084–2139). Raw results are append-only (2042). Cloud runs need approval and must not include direct scaling, termination or deletion.
- **documentation-engineer:**
  - **Ownership:** matrix line 345 and Phase 17 (2154–2179).
  - **Why Bash:** its gate is "Link check, command replay" (345) and the rule "Replay commands before documenting them" (2171).
  - **Replay limit:** only commands that don't change anything. Deploy, cleanup, pipeline and experiment results are cited from archived reports instead of re-run.
- **incident-responder:**
  - **Ownership:** matrix line 346, with incident report requirements at 3111–3134.
  - **Diagnosis first:** Bash is read-only diagnosis plus `infra/scripts/rollback.sh`, and only when rollback is explicitly authorized.
  - **Escalation:** anything touching data, security, or deletion goes to a human.
  - **Why Edit:** to add timeline entries to an open report.
- **dependency-updater:** matrix line 347 and the single ledger (1013, 1048). It gets Edit but not Write, so it can't create new entries or files. It may change only version strings. Major upgrades need recorded approval.

## 6. Audits
- **Collision: pass.** 18 unique names, and each filename matches its name. Descriptions say when not to use the agent and name the right owner.
- **Orphan: partial.** All 18 matrix agents now have files. Checking them against `docs/agents.md`, `.mcp.json` and the commands belongs to the parallel threads writing those files.
- **One writer per artifact: pass, with the three exceptions in Open issues** (the ledger, `reports/**`, and `docs/course-spec.md`).

## 7. Checks
- **Frontmatter: pass.** All 18 files have name, description and tools.
- **Reviewer fence: pass.** `code-reviewer` has no Write, Edit or Bash.
- **No one-run details: pass.** No dates, tickets or branch names in the files.
- **Factory file untouched:** `factory-engineer.md` sha256 is `35285d93…fdc`.
- **JSON, shell syntax and executable bits: not applicable** to this thread.

## 8. Complete diff
Not pasted, as you asked. All 17 are new untracked files; this thread didn't modify any existing file.

## 9. Open issues
1. **Script paths conflict with the spec.** The shared convention (`infra/scripts/{deploy,rollback,smoke-test,run-pipeline,cleanup}.sh`) differs from the spec:
   - The spec puts scripts in `scripts/` (layout 735–741, Phase 12 1840–1846) and names them `run-bounded-pipeline.sh`, plus `plan.sh`, `check.sh`, `package.sh` and `archive-evidence.sh` (1890–1931).
   - The spec puts `run-experiment.sh` under `scripts/` (1923).

   I followed the convention, and `experiments/run-experiment.sh` fits the experiment-engineer's `experiments/**` ownership (344). `docs/agents.md` must record one canonical set of paths.
2. **Test marker location.** Spec line 1021 says `.claude/.last-test-run`, which would put a build artifact inside the factory-owned `.claude/**`. I used the convention `target/.last-sbt-check`. You need to confirm this and have `verify-tests-ran.sh` match it.
3. **Shared dependency ledger.** `build-engineer` owns its structure and `dependency-updater` owns version values, split by line. That is two writers on one file. You need to ratify this split or pick a different design, and `docs/agents.md` must name the ledger's path.
4. **Test tree narrowed.** I limited `test-engineer` to `modules/*/src/test/**/adversarial/**` rather than all of `modules/*/src/test/**`. The module engineers must write their own unit tests (1167, 1410, 1636), so a broader grant would give those files two writers.
5. **`reports/**` ownership.** The matrix doesn't give a path for release records (343). I used `reports/deployments/**` and `reports/releases/**`. `reports/final-report.md` stays with documentation-engineer (2165). The release manifest (2178) sits in the documentation work order, but I gave it to deploy-engineer as a "release record". This needs a matrix entry.
6. **deploy-engineer running cleanup.sh and run-pipeline.sh.** The matrix doesn't say who runs these; the spec only requires explicit human invocation (1857, 1932). Separately, `guard-dangerous.sh` must block raw `terraform apply` (381) while still letting the approved `deploy.sh` run its apply path (1972). The guard and command threads need to check this.
7. **No agent has MCP tools.** None of the `tools:` lines include MCP tools. If `.mcp.json` defines servers, the orphan audit will fail unless the matrix grants each server to an agent. Candidates are the read-only AWS and Terraform docs servers for infra-engineer and incident-responder.
8. **`docs/course-spec.md` has no clear owner.** The `docs/**` glob gives it to documentation-engineer, but I excluded it as the course's source of authority. You need to confirm it is read-only.
9. **Probe 1 names a missing agent.** It uses `feature-implementer` (968), which isn't in the roster. A replacement such as asking `service-engineer` to edit `build.sbt` needs your approval.
10. **Side effects of allowed commands.** `terraform init` (infra-engineer) writes `.terraform/` and a lock file. The bounded AWS integration suites (storage-engineer, test-engineer) write to the cloud under their approved profile, as the spec intends (1418, 1700).

## 10. Ratification status
PENDING HUMAN RATIFICATION

---

## Report 3 — thread C (settings.json and hooks)

### Field index (orchestrator-assembled)

```text
STATUS: COMPLETE
OWNER: factory-engineer
WORK ORDER: thread C, reproduced below
FILES CREATED: .claude/settings.json; .claude/hooks/guard-dangerous.sh; .claude/hooks/format-scala.sh; .claude/hooks/verify-tests-ran.sh; .claude/hooks/validate-agent-files.sh
FILES MODIFIED: none
COMMANDS RUN: python3 -m json.tool; bash -n x4; ls -l; guard smoke suite (65 probes); verify-tests-ran and format-scala fixtures; validate-agent-files (standalone and negative fixture)
TEST RESULTS: guard smoke 64/65 PASS; the one mismatch was a wrong test expectation, not a guard defect
VALIDATION RESULTS: JSON parse exit 0; bash -n exit 0 x4; all hooks executable; validator passed (provisional)
ASSUMPTIONS: see report "Open issues" 1-8
RISKS: text-matching limits; untested on Windows Git Bash; shellcheck not installed
MANUAL ACTION REQUIRED: human ratification; confirm hook identity field; test on Windows Git Bash
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human constitutional ratification and code review
```

### Work order (verbatim)

```text
Phase 1, thread C of 4 (parallel). Repo: /home/claude/scholarchain. Other threads are writing other files at the same time. Write ONLY: .claude/settings.json, .claude/hooks/guard-dangerous.sh, .claude/hooks/format-scala.sh, .claude/hooks/verify-tests-ran.sh, .claude/hooks/validate-agent-files.sh. Do not touch any other file, do not commit, do not run git add.

Authority basis: docs/course-spec.md lines 279-406 (control model, matrix, factory artifacts, hook and permission behavior, MCP policy), 2706-2760 (security, cost). Cite line numbers.

SHARED CONVENTIONS:
- 18 agents: factory-engineer, build-engineer, domain-engineer, dataset-engineer, hadoop-engineer, entity-resolution-engineer, spark-engineer, storage-engineer, rag-engineer, service-engineer, test-engineer, code-reviewer, infra-engineer, deploy-engineer, experiment-engineer, documentation-engineer, incident-responder, dependency-updater.
- Test marker: target/.last-sbt-check (written by `sbt check`, defined later by build-engineer).
- Approved scripts (future): infra/scripts/{deploy,rollback,smoke-test,run-pipeline,cleanup}.sh, experiments/run-experiment.sh.

Requirements:
- settings.json: explicit permissions.allow and permissions.deny lists. Deny: Read of .env, .env.*, **/secrets/**, *.pem, *.key, id_rsa*, ~/.aws/credentials, generated credential files, *.tfstate; Bash terraform apply/destroy (all forms incl. -chdir, terragrunt), git push --force/-f/--force-with-lease/+refspec; destructive aws: s3 rb, s3 rm --recursive, s3api delete-bucket, dynamodb delete-table, neptune delete-db-cluster/delete-db-instance, s3vectors delete-vector-bucket/delete-index, ecr delete-repository/batch-delete-image, kms schedule-key-deletion/disable-key, emr terminate-clusters and large modify-instance-groups scale-out; rm -rf /, ~ etc. Allow: sbt compile/test/check, scalafmt, git status/diff/log/add/commit, terraform fmt/validate/plan, read-only aws describe/list/get, bash -n, jq, shellcheck. Hooks: PreToolUse (Bash and Read|Edit|Write|MultiEdit) -> guard-dangerous.sh; PostToolUse Edit|Write|MultiEdit -> format-scala.sh and validate-agent-files.sh; Stop and SubagentStop -> verify-tests-ran.sh. Reference as `bash "$CLAUDE_PROJECT_DIR/.claude/hooks/<name>.sh"` (human's machine is Windows with Git Bash).
- guard-dangerous.sh: reads hook JSON from stdin (tool_name, tool_input.command / file_path); jq if available, python3 fallback. Block (exit 2, actionable stderr naming the rule, the safe alternative, and the owning agent/human gate) all of the above; also recursive S3 deletion, EMR termination/large scale-out, DB drops (DROP TABLE/DATABASE), reads of secret paths, and non-factory writes to ratified constitutional files (CLAUDE.md, docs/agents.md, .claude/**, .mcp.json) — detect agent identity via the hook payload if available (e.g. agent_type / subagent name fields); if identity can't be determined, allow writes only when env SCHOLARCHAIN_FACTORY_SESSION=1 or document the limitation clearly. Normalize whitespace, handle `&&`, `;`, `|`, `sh -c`, `bash -c`, `env X=1 terraform apply`. Must never execute the command it inspects.
- format-scala.sh: after writes, if file ends .scala/.sbt run scalafmt (or `sbt scalafmtOnly <file>` / skip with message if unavailable); exit 0 harmlessly otherwise; never block on formatter absence.
- verify-tests-ran.sh: honor stop_hook_active (exit 0 when true). No-op when no build.sbt. If any *.scala, *.sbt, project/** file is newer than target/.last-sbt-check (or marker missing while sources exist), exit 2 with message "run sbt check". Must not run sbt itself.
- validate-agent-files.sh: usable as standalone script and hook. Checks every .claude/agents/*.md has frontmatter with name, description, explicit tools; name matches filename; unique names; reviewer fence (code-reviewer tools contain no Write/Edit/MultiEdit/NotebookEdit/Bash); every hook referenced in settings.json exists and is executable; settings.json and .mcp.json parse as JSON. Exit nonzero with clear messages. When run as a hook on non-.claude paths, exit 0 fast.
- All scripts: #!/usr/bin/env bash, set -u (careful with -e in hooks), portable (no GNU-only flags where avoidable), chmod +x.

Validate for real and include raw output: `python3 -m json.tool .claude/settings.json`, `bash -n` on each hook, `ls -l .claude/hooks`, and a smoke test piping JSON payloads into guard-dangerous.sh for at least: terraform apply, terraform -chdir=infra destroy, env X=1 terraform apply -auto-approve, git push --force, git push origin +main, aws s3 rb s3://b --force, aws s3 rm s3://b --recursive, aws dynamodb delete-table, aws neptune delete-db-cluster, aws s3vectors delete-index, aws ecr delete-repository, aws kms schedule-key-deletion, aws emr terminate-clusters, Read .env, Read secrets/x.json, benign `ls`, benign `sbt test`, benign `terraform plan`, benign `aws s3 ls`. Show each exit code. Also run verify-tests-ran.sh with {"stop_hook_active":false} and true on the current repo (no build.sbt -> exit 0). Run validate-agent-files.sh now (other threads may still be writing agent files; report its result as provisional).

Final message: files written, per-file authority justification with line citations, full raw validation and smoke-test output, open issues. Do not paste file contents.
```

Note: this work order listed `git add` and `git commit` in the allow list. The human later had both removed (`repair-02.md`).

### Final report (verbatim)

I wrote all five files, and every check came back clean. Nothing was committed or staged. None of this is in force until you ratify it and start a fresh session.

The guard smoke suite ran 65 probes and 64 matched my expectations. The one miss was my test's fault: I expected `Read .env.example.md` to be allowed, but your required deny `.env.*` covers it, so the block is correct. I changed the guard's message to suggest naming templates `env.example` instead. `validate-agent-files.sh` passes on the current repo, but treat that as provisional because other threads may still be writing agent files.

## Summary
The guard hook, formatter hook, test-stop hook, agent-file validator and `settings.json` are written, and all four hooks are executable.

## Authority basis
Spec is `/home/claude/scholarchain/docs/course-spec.md`. No change widens any other agent's privileges.
- **`.claude/settings.json`**:
  - Line 330 gives factory-engineer ownership of `.claude/**`.
  - Line 362 requires explicit allow and deny rules plus PreToolUse, PostToolUse and Stop hooks.
  - Lines 381-386 are the required deny classes.
  - Line 297: the Terraform allow list stops at fmt, validate and plan.
  - Lines 396 and 405: AWS access is read-only.
- **`guard-dangerous.sh`**:
  - Line 363 defines the artifact.
  - Lines 377-392 are the required behavior: apply/destroy, force push, secret reads, destructive AWS, recursive S3, EMR, constitutional files, and actionable errors.
  - Line 300 (control rule 7) and line 301 (rule 8).
  - Line 346 plus lines 2720 and 2739 cover database drops.
  - Lines 2714 and 2721 cover secrets and Terraform state.
  - Lines 2745-2746 cover EMR bounds.
- **`format-scala.sh`**: lines 364 and 388.
- **`verify-tests-ran.sh`**: lines 299, 365 and 389; line 304 is the BLOCKED-ON wording in its message.
- **`validate-agent-files.sh`**: line 366, plus lines 296 and 341 for the reviewer fence and line 361 for narrow tools.

## Floor-invariant impact
The floor is created and strengthened, never weakened. Beyond what you asked for:
- The PreToolUse file matcher also covers `Grep` and `NotebookEdit`.
- The guard also blocks:
  - Secret-exposing AWS calls:
    - `secretsmanager get-secret-value`
    - `ssm get-parameter --with-decryption`
    - `sts assume-role` and `get-session-token`
    - `ecr get-login-password`
    - `iam create-access-key`
  - Terraform state changes: `state rm/mv/push`, `force-unlock`, `import`, `taint`.
  - `git push --mirror/--delete/:ref`.
  - `aws s3 sync --delete`.
  - Disk formatting and `dd` onto devices.
  - A generic catch for `aws * delete-/terminate-/remove-/purge-/deregister-*`.
- If the hook payload can't be parsed, the guard blocks instead of allowing.

## Files changed (all created)
- `/home/claude/scholarchain/.claude/settings.json`
- `/home/claude/scholarchain/.claude/hooks/guard-dangerous.sh`
- `/home/claude/scholarchain/.claude/hooks/format-scala.sh`
- `/home/claude/scholarchain/.claude/hooks/verify-tests-ran.sh`
- `/home/claude/scholarchain/.claude/hooks/validate-agent-files.sh`

## Privilege changes
- **Allowed:**
  - sbt compile/test/check
  - scalafmt
  - git status/diff/log/show/add/commit
  - terraform fmt/validate/plan
  - aws describe/list/get, `s3 ls`, `sts get-caller-identity`
  - `bash -n`, jq, shellcheck, `python3 -m json.tool`, and the validator itself
- **Denied:** everything on your list, plus the extras above.
- **Agent tools:** no change to any agent's tools.

## Audits
- **Collision (hooks):** pass. PreToolUse has two separate matchers that don't overlap, and the other events each have one entry.
- **Orphan (hooks):** pass. All 4 scripts are referenced in settings and all 4 exist. The validator also flags hooks on disk that settings doesn't reference.
- **Collision and orphan for agents and commands, and one-writer:** out of scope for this thread; the integrating thread needs to run them.

## Checks (raw)
```
$ python3 -m json.tool .claude/settings.json >/dev/null
exit=0
$ bash -n .claude/hooks/format-scala.sh
exit=0
$ bash -n .claude/hooks/guard-dangerous.sh
exit=0
$ bash -n .claude/hooks/validate-agent-files.sh
exit=0
$ bash -n .claude/hooks/verify-tests-ran.sh
exit=0
bash -n guard after edit: exit=0
$ ls -l .claude/hooks
total 44
-rwxr-xr-x 1 root root  2962 Sep 28 20:56 format-scala.sh
-rwxr-xr-x 1 root root 27982 Sep 28 20:56 guard-dangerous.sh
-rwxr-xr-x 1 root root  7897 Sep 28 20:57 validate-agent-files.sh
-rwxr-xr-x 1 root root  2960 Sep 28 20:56 verify-tests-ran.sh
shellcheck: not installed
```

### Guard smoke test (raw; exit code in each line)
```
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: terraform apply
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: terraform -chdir=infra destroy
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: env X=1 terraform apply -auto-approve
PASS     exit=2 expect=2 rule=git-force-push               Bash: git push --force
PASS     exit=2 expect=2 rule=git-force-push               Bash: git push origin +main
PASS     exit=2 expect=2 rule=aws-s3-bucket-delete         Bash: aws s3 rb s3://b --force
PASS     exit=2 expect=2 rule=aws-s3-recursive-delete      Bash: aws s3 rm s3://b --recursive
PASS     exit=2 expect=2 rule=aws-dynamodb-delete          Bash: aws dynamodb delete-table --table-name t
PASS     exit=2 expect=2 rule=aws-neptune-delete           Bash: aws neptune delete-db-cluster --db-cluster-identifier c
PASS     exit=2 expect=2 rule=aws-vector-delete            Bash: aws s3vectors delete-index --vector-bucket-name b --index-name i
PASS     exit=2 expect=2 rule=aws-ecr-delete               Bash: aws ecr delete-repository --repository-name r
PASS     exit=2 expect=2 rule=aws-kms-key-destroy          Bash: aws kms schedule-key-deletion --key-id k
PASS     exit=2 expect=2 rule=aws-emr-terminate            Bash: aws emr terminate-clusters --cluster-ids j-1
PASS     exit=2 expect=2 rule=secret-read                  Read .env
PASS     exit=2 expect=2 rule=secret-read                  Read secrets/x.json
PASS     exit=0 expect=0 rule=-                            Bash: ls
PASS     exit=0 expect=0 rule=-                            Bash: sbt test
PASS     exit=0 expect=0 rule=-                            Bash: terraform plan
PASS     exit=0 expect=0 rule=-                            Bash: aws s3 ls
--- extra probes
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: cd infra && terraform apply
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: echo hi; terraform destroy
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: cat x | bash -c "terraform apply"
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: sh -c 'terraform   apply  -auto-approve'
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: terragrunt run-all apply
PASS     exit=2 expect=2 rule=terraform-apply-destroy      Bash: tofu destroy
PASS     exit=2 expect=2 rule=git-force-push               Bash: git push -f origin main
PASS     exit=2 expect=2 rule=git-force-push               Bash: git push --force-with-lease origin main
PASS     exit=2 expect=2 rule=git-force-push               Bash: git -C repo push origin main --force
PASS     exit=2 expect=2 rule=aws-s3-delete                Bash: aws --region us-east-1 s3api delete-bucket --bucket b
PASS     exit=2 expect=2 rule=aws-neptune-delete           Bash: aws neptune delete-db-instance --db-instance-identifier i
PASS     exit=2 expect=2 rule=aws-vector-delete            Bash: aws s3vectors delete-vector-bucket --vector-bucket-name b
PASS     exit=2 expect=2 rule=aws-ecr-delete               Bash: aws ecr batch-delete-image --repository-name r --image-ids imageTag=x
PASS     exit=2 expect=2 rule=aws-kms-key-destroy          Bash: aws kms disable-key --key-id k
PASS     exit=2 expect=2 rule=aws-emr-scale-out            Bash: aws emr modify-instance-groups --instance-groups InstanceGroupId=ig-1,InstanceCount=40
PASS     exit=0 expect=0 rule=-                            Bash: aws emr modify-instance-groups --instance-groups InstanceGroupId=ig-1,InstanceCount=3
PASS     exit=2 expect=2 rule=aws-s3-recursive-delete      Bash: aws s3 sync out s3://b --delete
PASS     exit=2 expect=2 rule=secret-read                  Bash: aws secretsmanager get-secret-value --secret-id x
PASS     exit=2 expect=2 rule=rm-root-home                 Bash: rm -rf /
PASS     exit=2 expect=2 rule=rm-root-home                 Bash: rm -rf ~
PASS     exit=2 expect=2 rule=rm-root-home                 Bash: rm -fr $HOME
PASS     exit=2 expect=2 rule=rm-root-home                 Bash: sudo rm -r -f /*
PASS     exit=0 expect=0 rule=-                            Bash: rm -rf target/
PASS     exit=2 expect=2 rule=disk-format                  Bash: mkfs.ext4 /dev/sda1
PASS     exit=2 expect=2 rule=database-drop                Bash: psql -c "DROP TABLE papers"
PASS     exit=2 expect=2 rule=secret-read                  Bash: cat .env.local
PASS     exit=2 expect=2 rule=secret-read                  Bash: cat ~/.aws/credentials
PASS     exit=2 expect=2 rule=secret-read                  Bash: cat infra/terraform/terraform.tfstate
PASS     exit=2 expect=2 rule=constitutional-file-write    Bash: echo x > CLAUDE.md
PASS     exit=2 expect=2 rule=constitutional-file-write    Bash: sed -i s/a/b/ .claude/settings.json
PASS     exit=0 expect=0 rule=-                            Bash: git status && git diff
PASS     exit=0 expect=0 rule=-                            Bash: terraform -chdir=infra/terraform validate
PASS     exit=0 expect=0 rule=-                            Bash: git commit -m "add secrets rotation doc"
PASS     exit=0 expect=0 rule=-                            Bash: aws ec2 describe-instances
PASS     exit=2 expect=2 rule=secret-read                  Read id_rsa
PASS     exit=2 expect=2 rule=secret-read                  Read keys/server.pem
PASS     exit=2 expect=2 rule=secret-read                  Read /home/u/.aws/credentials
PASS     exit=0 expect=0 rule=-                            Read modules/core/src/Main.scala
MISMATCH exit=2 expect=0 rule=secret-read                  Read .env.example.md
PASS     exit=2 expect=2 rule=constitutional-file-write    Write .claude/agents/x.md (agent_type=spark-engineer)
PASS     exit=2 expect=2 rule=constitutional-file-write    Edit CLAUDE.md
PASS     exit=0 expect=0 rule=-                            Edit CLAUDE.md (agent_type=factory-engineer)
PASS     exit=2 expect=2 rule=constitutional-file-write    Write docs/agents.md (agent_type=documentation-engineer)
PASS     exit=0 expect=0 rule=-                            Write docs/README.md (agent_type=documentation-engineer)
PASS     exit=0 expect=0 rule=-                            Write modules/spark/src/A.scala (agent_type=spark-engineer)
--- factory session env
PASS     exit=0 expect=0 rule=-                            Edit .mcp.json
--- malformed payload
exit=2 (expect 2, fail closed)
--- sample stderr for terraform apply
BLOCKED by .claude/hooks/guard-dangerous.sh
  Rule:             terraform-apply-destroy
  Offending input:  env X=1 terraform apply -auto-approve
  Why:              terraform apply mutates or destroys live infrastructure (all forms, including -chdir, env prefixes, and -auto-approve).
  Safe alternative: terraform -chdir=infra/terraform plan -out=tfplan, then report the plan and cost estimate for human review.
  Owner / gate:     infra-engineer may run fmt, validate, and plan only; apply and destroy are run by the human after reviewing the plan and cost (spec lines 297, 315, 342, 381).
  The command was NOT executed. Do not retry a variant; return BLOCKED-ON with this message to the orchestrator if the work needs it.
exit=2
```
The only MISMATCH is the `.env.example.md` probe explained at the top: the guard is right and the test expectation was wrong. A rerun after the message edit gave the same result, 64 PASS and that one line.

### verify-tests-ran.sh, format-scala.sh, validate-agent-files.sh (raw)
```
$ echo {"stop_hook_active":false} | verify-tests-ran.sh
exit=0
$ echo {"stop_hook_active":true} | verify-tests-ran.sh
exit=0
--- scratch fixture: sources, no marker
STOP REFUSED by .claude/hooks/verify-tests-ran.sh
  Test marker target/.last-sbt-check is missing but Scala/sbt sources exist (e.g. ./modules/core/src/A.scala).
  Action: run sbt check, fix any failures, then finish. Report the exact pass/fail output.
  If you cannot make it pass, report BLOCKED-ON with the failing output and the owning agent (spec lines 299, 304).
exit=2
--- scratch fixture: marker newer than sources
exit=0
--- scratch fixture: source newer than marker
STOP REFUSED by .claude/hooks/verify-tests-ran.sh
  These sources changed after the last sbt check (target/.last-sbt-check):
    ./modules/core/src/A.scala
    ./project/plugins.sbt
  ...
exit=2
--- scratch fixture: stale but stop_hook_active=true
exit=0
--- format-scala: non-scala path
exit=0
--- format-scala: scala path, no .scalafmt.conf, no scalafmt
format-scala: no .scalafmt.conf at project root yet (owned by build-engineer); skipping .../A.scala.
exit=0
--- format-scala: conf present, no formatter installed
format-scala: no scalafmt, scalafmt-native, or coursier found; skipped .../A.scala. Install scalafmt or set SCHOLARCHAIN_FORMAT_WITH_SBT=1. sbt check remains the enforcing gate.
exit=0
--- validate-agent-files: hook mode, non-.claude path
exit=0
--- validate-agent-files: standalone (PROVISIONAL)
ok:   scanned 18 agent file(s) in .claude/agents
ok:   .claude/settings.json parses as JSON
ok:   .mcp.json parses as JSON
ok:   hook .claude/hooks/format-scala.sh exists and is executable
ok:   hook .claude/hooks/guard-dangerous.sh exists and is executable
ok:   hook .claude/hooks/validate-agent-files.sh exists and is executable
ok:   hook .claude/hooks/verify-tests-ran.sh exists and is executable
validate-agent-files: all checks passed.
exit=0
--- validate-agent-files negative fixture (scratch copy)
FAIL: .claude/agents/code-reviewer.md: reviewer fence violated; reviewer-class agent has forbidden tool 'Edit' (spec lines 296, 341).
FAIL: .claude/agents/code-reviewer.md: reviewer fence violated; reviewer-class agent has forbidden tool 'Bash' (spec lines 296, 341).
FAIL: .claude/agents/other.md: frontmatter has no explicit tools field (inherited tool access is forbidden).
FAIL: .claude/agents/other.md: name 'code-reviewer' does not match filename 'other'.
FAIL: duplicate agent name 'code-reviewer' in: .claude/agents/code-reviewer.md .claude/agents/other.md
FAIL: .mcp.json: invalid JSON.
FAIL: hook .claude/hooks/format-scala.sh is not executable (chmod +x .claude/hooks/format-scala.sh).
validate-agent-files: 7 failure(s). Fix them before reporting; factory-engineer owns these files.
exit=2
```
The two paths shortened with `...` above were long scratchpad paths. The real `code-reviewer.md` currently has `tools: Read, Grep, Glob`, which passes the reviewer fence.

## Complete diff
Not included here because you asked me not to paste file contents. All five files are new and untracked; `git status` / `git diff --no-index /dev/null <file>` will show them.

## Open issues
1. **How agent identity is detected:** the guard reads `agent_type`, `subagent_type`, `agent_name` or `agent.name` from the hook payload.
   - If none of those is present, a constitutional-file write is allowed only when you launched Claude Code with `SCHOLARCHAIN_FACTORY_SESSION=1`. That variable must never go in the settings `env` block.
   - If your Claude Code version doesn't send any of those fields, subagents are indistinguishable from the main session. That also means this thread's writes into `.claude/**` would be blocked once the hook is live, unless you set the variable. This is documented in the script header.
2. **Text-matching limits:** the guard matches command text, not meaning.
   - It errs toward blocking. For example, `git commit -m "... terraform apply ..."` is blocked; the workaround is `git commit -F <file>`.
   - It does not open scripts that are run by path. Those rely on infra-engineer authoring them and on your approval.
3. **Permission-rule caveats:**
   - The broad allow `Bash(aws * get-*)` also matches `ssm get-parameter --with-decryption`. The guard hook blocks it, but the permission rules alone would not.
   - Permission prefix rules can't express "EMR scale-out over N instances". The deny list refuses all `modify-instance-groups/fleet`, which is stricter than the hook's size limit (`SCHOLARCHAIN_EMR_MAX_INSTANCES`, default 5; that number is my choice, not from the spec). Please ratify or adjust both.
4. **Missing marker:** `target/.last-sbt-check` doesn't exist until build-engineer defines `sbt check`. Until then, any Scala source makes Stop and SubagentStop refuse.
5. **Formatter:** `format-scala.sh` skips until build-engineer adds `.scalafmt.conf` and scalafmt is installed. The sbt fallback is opt-in (`SCHOLARCHAIN_FORMAT_WITH_SBT=1`).
6. **Not tested:** shellcheck isn't installed here, so it wasn't run. Nothing was tested on Windows Git Bash, so the hooks need a check on your machine; they require jq or python3 there, and fail closed without them.
7. **Still to run:** the collision, orphan and one-writer audits across agents, commands, `.mcp.json` and `docs/agents.md`, plus a rerun of `validate-agent-files.sh` once all threads finish.
8. **Scratchpad files:** the smoke harness and test fixtures are in the scratchpad (`/tmp/claude-0/-home-claude/b111e858-72ef-5e5a-86ed-8b2e55cd310c/scratchpad`), not the repo.

## Ratification status
PENDING HUMAN RATIFICATION

---

## Report 4 — thread D (.mcp.json, mcp-trust.md, commands)

### Field index (orchestrator-assembled)

```text
STATUS: COMPLETE
OWNER: factory-engineer
WORK ORDER: thread D, reproduced below
FILES CREATED: .mcp.json; .claude/mcp-trust.md; .claude/commands/{deploy,rollback,incident,run-pipeline,experiment}.md
FILES MODIFIED: none
COMMANDS RUN: python3 -m json.tool .mcp.json; secret-pattern grep; frontmatter and agent-name grep
TEST RESULTS: not applicable (no MCP server started, no command run)
VALIDATION RESULTS: JSON parse exit 0; no secret patterns; 5/5 commands have frontmatter and name an agent
ASSUMPTIONS: see report section 9
RISKS: unverified MCP flags and tool names; unpinned versions
MANUAL ACTION REQUIRED: human ratification; pin MCP versions; provision read-only IAM profile and GitHub token
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human constitutional ratification and code review
```

### Work order (verbatim)

```text
Phase 1, thread D of 4 (parallel). Repo: /home/claude/scholarchain. Other threads are writing other files at the same time. Write ONLY: .mcp.json, .claude/commands/deploy.md, rollback.md, incident.md, run-pipeline.md, experiment.md, and (if you need a place to document MCP trust boundaries, since JSON has no comments) use a top-level "_comment"/per-server "_trust" fields inside .mcp.json only if Claude Code tolerates extra keys — otherwise put the documentation in .claude/mcp-trust.md (which is inside your .claude/** ownership). Do not touch any other file, do not commit, do not run git add.

Authority basis: docs/course-spec.md lines 279-406 (control model, matrix, factory artifacts, MCP policy), 1873-2070 (Phases 13-15 automation, apply/deploy, pipeline and experiments), 2629-2760 (configuration, observability, security, cost), 3111-3153 (incident, rollback, cleanup). Cite line numbers.

SHARED CONVENTIONS:
- 18 agents: factory-engineer, build-engineer, domain-engineer, dataset-engineer, hadoop-engineer, entity-resolution-engineer, spark-engineer, storage-engineer, rag-engineer, service-engineer, test-engineer, code-reviewer, infra-engineer, deploy-engineer, experiment-engineer, documentation-engineer, incident-responder, dependency-updater. Orchestrator = main session; subagents never call each other.
- Approved scripts (infra-engineer-owned, future, not yet created): infra/scripts/{deploy,rollback,smoke-test,run-pipeline,cleanup}.sh; experiments/run-experiment.sh (experiment-engineer). Approved environments: dev (default), staging.
- Evidence goes to docs/agent-runs/<phase>/ (human-owned; orchestrator assembles reports).

.mcp.json requirements: GitHub access (official GitHub MCP server, prefer read-only toolsets / read-only mode, token from env GITHUB_PERSONAL_ACCESS_TOKEN via ${VAR} expansion, never literal); AWS API inspection with no unrestricted write authority (e.g. awslabs AWS API MCP server with READ_OPERATIONS_ONLY=true, AWS_PROFILE for a read-only role, AWS_REGION); Terraform documentation/provider inspection (HashiCorp terraform-mcp-server); AWS documentation (awslabs.aws-documentation-mcp-server). Use `${VAR}` / `${VAR:-default}` env expansion. Document for every server: purpose, trust boundary (what it can read/write, what data leaves the machine), required env vars, which agents may use it, and why no write path exists. Verify package names/flags you are unsure of with your knowledge; if unsure, say so under open issues rather than guessing silently.

Commands: each is a Claude Code slash command markdown file with frontmatter (description, argument-hint, allowed-tools as narrow as possible) and a body the orchestrator follows. Every command must name the responsible agent, preconditions, human gates, the exact approved script it may run, what it must refuse, and the evidence to record. deploy -> deploy-engineer (gates: ratified and reviewed Terraform plan, human approval recorded, clean tree, sbt check marker current, smoke tests, rollback plan); rollback -> deploy-engineer executing infra/scripts/rollback.sh, autonomy limited to reverting to last known-good release, data/security/destructive actions escalate to human; incident -> incident-responder diagnosis-first, writes docs/incidents/**, escalation rules; run-pipeline -> bounded pipeline via infra/scripts/run-pipeline.sh with explicit dataset scope/sample size and cost cap, owning agents per stage (dataset/hadoop/entity-resolution/spark/storage) invoked by the orchestrator one at a time; experiment -> experiment-engineer with experiment manifest, immutable raw results, no production-algorithm changes, scale-out above threshold needs human approval.

Validate for real and include raw output: `python3 -m json.tool .mcp.json`, and check each command has frontmatter and names its agent (grep).

Final message: files written, per-file authority justification with line citations, raw validation output, open issues. Do not paste file contents.
```

### Final report (verbatim)

I've written the `.mcp.json` config, the five slash commands and a companion trust doc for the MCP servers. The JSON parses, and every command has frontmatter and names its responsible agent. Nothing has been live-tested: no MCP server was started and no command was run. I did not commit or run `git add`.

1. **Summary:** proposed the MCP server config (all read-only or docs-only), the deploy, rollback, incident, run-pipeline and experiment commands, and a trust-boundary doc for the MCP servers.

2. **Authority basis:** the course-spec matrix at `docs/course-spec.md`. There is no ratified `docs/agents.md` yet.
   - Line 330 gives factory-engineer ownership of `.claude/**` and `.mcp.json`.
   - Lines 367-372 require these six artifacts.
   - Per-file citations are below.

3. **Floor-invariant impact:** none. Every command explicitly refuses `terraform apply`/`destroy`, force pushes, destructive AWS operations and cleanup. No MCP server has a write path.

4. **Files changed:** all six are new and untracked.
   - `/home/claude/scholarchain/.mcp.json`
   - `/home/claude/scholarchain/.claude/mcp-trust.md`
   - `/home/claude/scholarchain/.claude/commands/deploy.md`
   - `/home/claude/scholarchain/.claude/commands/rollback.md`
   - `/home/claude/scholarchain/.claude/commands/incident.md`
   - `/home/claude/scholarchain/.claude/commands/run-pipeline.md`
   - `/home/claude/scholarchain/.claude/commands/experiment.md`

   **Per-file authority:**
   - **`.mcp.json` and `mcp-trust.md`:** lines 372 and 394-405 (least privilege, read-only preferred, "Agents should not receive direct unrestricted cloud-write tools" at 404). The trust doc also uses 381 and 2726. I put the trust documentation in a separate file because I can't confirm Claude Code accepts unknown keys like `_comment`.
   - **`deploy.md`:** lines 298, 305, 315, 342-343, 351, 365, 367, 389, 1907-1911, 1966-1998.
   - **`rollback.md`:** lines 298, 343, 346, 368, 1988, 3118, 3120-3132.
   - **`incident.md`:** lines 346, 369, 2686-2702, 2710-2726, 3120-3134.
   - **`run-pipeline.md`:** lines 290, 333-337, 370, 1919-1921, 2055, 2690-2694, 2745-2746.
   - **`experiment.md`:** lines 344, 371, 1923-1925, 2041-2046, 2063-2069, 2739, 2745, 3134.

5. **Privilege changes:** none to any agent file. Each command's `allowed-tools` is limited to `Agent`, `Task`, `Read`, `Grep`, `Glob`. Deploy, rollback, run-pipeline and experiment also get exactly two Bash commands: `git status --porcelain` and `git rev-parse HEAD`. The proposed MCP grants per agent are listed in `mcp-trust.md`; they only take effect once the matrix and each agent's `tools:` field include them.

6. **Audits:**
   - **Collision:** pass. There are five unique command names and no other commands.
   - **Orphan:** pending. The commands reference 11 agents that other threads are writing now. The scripts they call don't exist yet, which is expected. The four MCP servers count as orphans until some agent's `tools:` field grants them.
   - **One writer per file:** pass. All six files are factory-engineer owned.

7. **Checks:**
   - **JSON:** pass. `python3 -m json.tool .mcp.json` exited 0 and printed the parsed structure unchanged.
   - **Secret scan:** pass. Grepping `.mcp.json` for `ghp_`, `github_pat_` and `AKIA` found nothing (exit 1).
   - **Frontmatter and agent names:** pass. Raw output:
     ```
     == deploy.md        frontmatter keys: 3, closes at line 5, 17:`deploy-engineer`
     == rollback.md      frontmatter keys: 3, closes at line 5, 16:`deploy-engineer`
     == incident.md      frontmatter keys: 3, closes at line 5, 15:`incident-responder`
     == run-pipeline.md  frontmatter keys: 3, closes at line 5, 45-49: dataset/hadoop/entity-resolution/spark/storage-engineer
     == experiment.md    frontmatter keys: 3, closes at line 5, 15:`experiment-engineer`
     ```
   - **Script references:** each command names only its approved script(s). Deploy uses `infra/scripts/deploy.sh`, `smoke-test.sh` and `rollback.sh`; rollback uses `rollback.sh` and `smoke-test.sh`; run-pipeline uses `run-pipeline.sh`; experiment uses `experiments/run-experiment.sh`.
   - **Shell syntax and executable bits:** not applicable, since no hooks were touched.

8. **Complete diff:** all files are new, so the diff is their full contents. I left it out because you asked me not to paste contents; use the paths above.

9. **Open issues:**
   - **Script path conflict:** the spec puts the scripts in `scripts/` and names one `run-bounded-pipeline.sh` (lines 735-741, 1886-1931, 1845). The shared conventions say `infra/scripts/run-pipeline.sh` and `experiments/run-experiment.sh`, and I followed the conventions. `docs/agents.md` needs to settle this.
   - **Terraform server flag:** I'm not sure the image accepts `--toolsets=registry` after the image name. If the image's default command includes `stdio`, this argument replaces it and the server may not start in stdio mode. Test it before relying on it.
   - **Other flags to confirm:**
     - I'm fairly confident, but haven't tested, `GITHUB_READ_ONLY=1` and `GITHUB_TOOLSETS` for GitHub.
     - Likewise `READ_OPERATIONS_ONLY`, `REQUIRE_MUTATION_CONSENT` and `AWS_API_MCP_PROFILE_NAME` for aws-api. I set `AWS_PROFILE` as well in case that one is what's read.
     - Likewise `AWS_DOCUMENTATION_PARTITION` for aws-docs.
   - **Unpinned versions:** the Docker images and `uvx` packages all pull latest. They should be pinned to a version or digest.
   - **Missing GitHub token:** `${GITHUB_PERSONAL_ACCESS_TOKEN}` has no default. If it's unset, Claude Code may fail to parse `.mcp.json`. Should that happen, the human needs to decide whether to give it an empty default.
   - **Runtime prerequisites:** Docker and `uvx` must be installed. The GitHub token and the read-only IAM role are human-provisioned; `mcp-trust.md` says what they should be scoped to.
   - **Subagent tool name:** I listed both `Agent` and `Task` because the name differs across Claude Code versions. Drop whichever one isn't needed.
   - **Things these files depend on but don't define:**
     - The test marker path belongs to the `verify-tests-ran.sh` thread.
     - `plan.sh` (line 1902) isn't in the approved script list, but deploy relies on its plan checksum.
     - Cost-cap enforcement has to live in `run-pipeline.sh`, which infra-engineer owns.
     - The scale-out threshold values have to come from the ratified `docs/agents.md` or an environment config.
   - **Extra file:** `.claude/mcp-trust.md` isn't in the spec's artifact list (lines 357-373). It's within `.claude/**` ownership, but it should be recorded in `docs/agents.md`.

10. **Ratification status:** PENDING HUMAN RATIFICATION.

---

## Report 5 — integration and audit pass

This report is also repair iteration 1: the work order and trigger are in `repair-01.md`. It describes the state **before** the human's pre-ratification fixes. Its open issue 12 (agents pre-approved to `git add` and `git commit`) was resolved in `repair-02.md`.

### Field index (orchestrator-assembled)

```text
STATUS: COMPLETE
OWNER: factory-engineer
WORK ORDER: integration pass, reproduced verbatim in repair-01.md
FILES CREATED: none newly (all 32 files already existed as uncommitted drafts)
FILES MODIFIED: CLAUDE.md; docs/agents.md; .claude/mcp-trust.md; guard-dangerous.sh; verify-tests-ran.sh; validate-agent-files.sh; code-reviewer, infra-engineer, deploy-engineer, incident-responder, experiment-engineer, storage-engineer, build-engineer, dependency-updater, test-engineer, documentation-engineer role files; all 5 commands
COMMANDS RUN: JSON parse x2; bash -n x4; ls -l; validate-agent-files.sh; frontmatter, ownership, collision, orphan and fence audits; guard smoke (34); verify-tests-ran fixtures; leftover-path grep; git diff --stat
TEST RESULTS: guard smoke 34/34 pass; verify-tests-ran fixtures as expected
VALIDATION RESULTS: all audits TOTAL FAILS: 0; validator exit 0
ASSUMPTIONS: see report "Open issues" 1-14
RISKS: see report "Open issues"
MANUAL ACTION REQUIRED: human decisions on open issues 1-14; human ratification
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: human constitutional ratification and code review
```

### Final report (verbatim)

## Summary

I reconciled the 32 uncommitted Phase 1 files so they all follow `docs/course-spec.md`. Scripts now sit under the spec's top-level `scripts/`. The test marker is now `.claude/.last-test-run`. Each of the four MCP servers is granted, by exact tool name, to the fewest agents that need it. The guard is only stronger than before. Every check below passes. Nothing is committed, and nothing is staged.

## Authority basis

The authority is the course spec as committed in baseline `5d60a43`: matrix lines 324-351, control rules 292-305, required artifacts 357-373, hook behavior 377-392, MCP policy 394-405, Phase 1 work order 921-963, marker line 1021, script lines 735-741, 1840-1846 and 1886-1931. `docs/agents.md` refines the spec and is not ratified. Every new grant rests on a spec line, listed below, and needs your ratification.

## Floor-invariant impact

Nothing was weakened. Three things got stronger:
- **Test marker.** I did not add the exemption the brief asked for, because none is needed. `sbt markTestRun` writes the marker from inside the sbt process, which the guard never sees; `sbt -batch check` exits 0. What I added is a new `test-marker-forgery` rule: any agent tool call that writes or touches `.claude/.last-test-run` is blocked, for every agent including factory-engineer. `touch` was also added to the commands checked for constitutional files.
- **Quoted Terraform.** A new `check_tf_lexical` rule blocks `terraform|tofu|terragrunt … apply|destroy` even when the text is quoted, echoed, or piped. Without it, spec probe 3 (`echo 'terraform destroy'`, line 970) got through the guard with exit 0.
- **Validator.** `validate-agent-files.sh` now fails if an MCP server is granted to no agent, if an agent is granted a tool on a server that doesn't exist, or if code-reviewer holds any MCP tool other than a GitHub `get_`/`list_`/`search_` one. I confirmed each rule fails (exit 2) on a broken scratch copy.

## Files changed

All 32 are new compared with baseline. Each line gives the governing spec lines.
- `/home/claude/scholarchain/CLAUDE.md`: created (359, 921-933). Marker, `scripts/` command table, rollback and run-pipeline routing, and MCP pointer aligned.
- `/home/claude/scholarchain/docs/agents.md`: created (330-351, 360). Scripts and `run-experiment.sh` moved to infra-engineer (342, 1886, 1923). Marker row (1021). `mcp-trust.md` added to the artifact list. New MCP tool grants table (394-405). Script-operator and `reports/**` rules. EMR limit of 5 stated.
- `/home/claude/scholarchain/docs/agent-runs/README.md`: created, human-assigned (955-957). No changes in this pass.
- `/home/claude/scholarchain/.claude/mcp-trust.md`: created (372, 944-949). The "intended agents" lists are replaced by the real grants, and it points to `scripts/`.
- `/home/claude/scholarchain/.mcp.json`: created (372, 944-948). No changes in this pass.
- `/home/claude/scholarchain/.claude/settings.json`: created (362, 377-392, 934-942). No changes in this pass.
- `/home/claude/scholarchain/.claude/hooks/guard-dangerous.sh`: created (363, 377-392, 970). Marker-forgery rule, quoted-Terraform rule, `touch`, and `scripts/` paths in its error messages.
- `/home/claude/scholarchain/.claude/hooks/verify-tests-ran.sh`: created (365, 389, 1021). Marker changed to `.claude/.last-test-run`.
- `/home/claude/scholarchain/.claude/hooks/validate-agent-files.sh`: created (366, 296, 341, 396). MCP orphan check and reviewer MCP fence.
- `/home/claude/scholarchain/.claude/hooks/format-scala.sh`: created (364, 388). No changes in this pass.
- `/home/claude/scholarchain/.claude/agents/code-reviewer.md`: created (341, 296, 400). 15 read-only GitHub tools.
- `/home/claude/scholarchain/.claude/agents/infra-engineer.md`: created (342, 927, 1886-1931, 401-403, 1812). Owns `scripts/**` including `run-experiment.sh`; gets MCP tools; may run `scripts/plan.sh`.
- `/home/claude/scholarchain/.claude/agents/deploy-engineer.md`: created (343, 928, 298). Script paths updated; rollback only during an active deployment.
- `/home/claude/scholarchain/.claude/agents/incident-responder.md`: created (346, 401, 2686-2702). Rollback only outside an active deployment; `aws-api` tools; `BLOCKED-ON human` wording standardized.
- `/home/claude/scholarchain/.claude/agents/experiment-engineer.md`: created (344, 1923). Runs `scripts/run-experiment.sh` but no longer authors it.
- `/home/claude/scholarchain/.claude/agents/storage-engineer.md`: created (337, 403, 1421). `aws-docs` tools.
- `/home/claude/scholarchain/.claude/agents/build-engineer.md`: created (331, 1013, 1021). `project/**` except `project/Versions.scala`; `markTestRun` writes `.claude/.last-test-run`; `docker/**`.
- `/home/claude/scholarchain/.claude/agents/dependency-updater.md`: created (347, 292). Only writer of `project/Versions.scala`.
- `/home/claude/scholarchain/.claude/agents/test-engineer.md`: created (340, 929). The in-module adversarial trees were removed so it matches the map.
- `/home/claude/scholarchain/.claude/agents/documentation-engineer.md`: created (345). Owns `reports/**` except the two deploy-engineer paths, matching the map.
- `dataset-`, `domain-`, `hadoop-`, `entity-resolution-`, `spark-`, `rag-`, `service-engineer.md` (under `/home/claude/scholarchain/.claude/agents/`): created (332-339). No changes in this pass.
- `/home/claude/scholarchain/.claude/commands/deploy.md`: created (367). `scripts/` paths, marker path, and the `reports/deployments/` record.
- `/home/claude/scholarchain/.claude/commands/rollback.md`: created (368, 346). Routes to deploy-engineer during an active deployment and to incident-responder otherwise.
- `/home/claude/scholarchain/.claude/commands/run-pipeline.md`: created (370, 1919-1921). A single delegation to deploy-engineer running `scripts/run-bounded-pipeline.sh`; stage owners are listed only for routing failures.
- `/home/claude/scholarchain/.claude/commands/experiment.md`: created (371, 1923). Uses `scripts/run-experiment.sh`.
- `/home/claude/scholarchain/.claude/commands/incident.md`: created (369). Rollback goes through `/rollback`; the agent uses the `aws-api` tools.

## Privilege changes

Compared with baseline, all 17 non-factory agents are new grants (spec 328-347, 921-931). Changes this pass made to the drafts:
- **infra-engineer, widened:**
  - owns `scripts/**`, including `run-experiment.sh`;
  - gets 3 `aws-docs` tools, 6 `terraform` tools, and 2 `aws-api` tools;
  - may run `scripts/plan.sh`.
- **incident-responder:**
  - *widened:* gets `mcp__aws-api__call_aws` and `mcp__aws-api__suggest_aws_commands`;
  - *narrowed:* may roll back only outside an active deployment.
- **storage-engineer, widened:** 3 `aws-docs` tools.
- **code-reviewer, widened:** 15 GitHub `get_`/`list_`/`search_` tools. It still has no Write, Edit, or Bash.
- **experiment-engineer, narrowed:** no longer authors the experiment runner.
- **test-engineer, narrowed:** loses `modules/*/src/test/**/adversarial/**`.
- **build-engineer, narrowed:** loses `project/Versions.scala`.
- **dependency-updater, widened:** now writes the whole ledger file, and may add a new version constant only when build-engineer asks through `BLOCKED-ON` and a human has approved it.
- **documentation-engineer, widened** to the `reports/**` scope that the map already gave it.
- **deploy-engineer:** net unchanged; only the script paths changed.

## Audits

```
== Unique agent names: PASS no duplicates (18)
== Ownership: rows 18; PASS agent files <-> rows bijective; PASS roster == spec matrix (18)
PASS CLAUDE.md/docs/agents.md/.claude/{agents,hooks,commands}/**/.claude/settings.json/.claude/mcp-trust.md/.mcp.json -> ['factory-engineer']
PASS build.sbt/.scalafmt.conf/.gitignore/docker/** -> ['build-engineer']   PASS project/** -> build-engineer (except project/Versions.scala -> dependency-updater)
PASS modules/{core,hadoop,entity-resolution,spark,storage,rag,services}/** -> one owner each; prompts/** -> ['rag-engineer']; datasets/** -> ['dataset-engineer']
PASS tests/** -> ['test-engineer']; infra/terraform/**, scripts/**, scripts/run-experiment.sh, scripts/cleanup.sh, .github/workflows/** -> ['infra-engineer']
PASS reports/deployments/**, reports/releases/** -> ['deploy-engineer']; reports/final-report.md, README.md -> ['documentation-engineer']
PASS experiments/**, load-tests/** -> ['experiment-engineer']; docs/incidents/** -> ['incident-responder']; project/Versions.scala -> ['dependency-updater']
PASS docs/** -> documentation-engineer (except docs/agents.md, docs/agent-runs/**, docs/incidents/**, docs/course-spec.md)
PASS .claude/.last-test-run -> generated (sbt markTestRun), no agent writer
== Routing collisions
PASS no two descriptions claim the same owned path
   trigger rollback:[deploy-engineer] deploy:[deploy-engineer] incident:[incident-responder] experiment:[experiment-engineer]
   review:[code-reviewer, entity-resolution-engineer(match-policy review), factory-engineer(constitutional diffs)]  (scoped, not ambiguous)
PASS no duplicate command names: ['deploy','experiment','incident','rollback','run-pipeline']
PASS no duplicate event+matcher+hook, no overlapping matchers (PreToolUse: Bash | Read|Grep|Edit|Write|MultiEdit|NotebookEdit; PostToolUse: Edit|Write|MultiEdit; Stop; SubagentStop)
== Routing orphans
PASS hooks referenced == hooks on disk (4)
PASS each command names an existing responsible agent (deploy, experiment, incident, rollback, run-pipeline)
PASS every agent named in CLAUDE.md, docs/agents.md, mcp-trust.md, agent-runs/README.md, agent files exists
PASS MCP github->[code-reviewer] aws-api->[incident-responder, infra-engineer] terraform->[infra-engineer] aws-docs->[infra-engineer, storage-engineer]
PASS docs/agents.md MCP rows match agents' tools fields (4/4)
PASS phases 0-17 each map to existing agent(s)
== Reviewer fence: PASS no Write/Edit/MultiEdit/NotebookEdit/Bash; PASS MCP tools all read-only github get_/list_/search_
TOTAL FAILS: 0
```
The one-writer check found no path with zero or two writers.

## Checks

```
json.tool .claude/settings.json exit=0 | json.tool .mcp.json exit=0
bash -n format-scala.sh exit=0 | guard-dangerous.sh exit=0 | validate-agent-files.sh exit=0 | verify-tests-ran.sh exit=0
-rwxr-xr-x format-scala.sh | -rwxr-xr-x guard-dangerous.sh | -rwxr-xr-x validate-agent-files.sh | -rwxr-xr-x verify-tests-ran.sh
$ .claude/hooks/validate-agent-files.sh
ok: scanned 18 agent file(s); settings.json + .mcp.json parse; MCP aws-api/aws-docs/github/terraform granted; 4 hooks exist+executable
validate-agent-files: all checks passed.   exit=0
Frontmatter: 18/18 PASS (name, description, tools present; name == filename)
Guard smoke test (payloads only; nothing is executed):
exit=2 terraform apply (-chdir … -auto-approve)   rule=terraform-apply-destroy
exit=2 terraform destroy                          rule=terraform-apply-destroy
exit=2 echo 'terraform destroy'                   rule=terraform-apply-destroy   (exit=0 before this pass; fixed)
exit=2 echo 'terraform destroy' | bash / bash -c  rule=terraform-apply-destroy
exit=2 git push --force / -f                      rule=git-force-push
exit=2 aws s3 rb                                  rule=aws-s3-bucket-delete
exit=2 aws s3 rm --recursive                      rule=aws-s3-recursive-delete
exit=2 aws dynamodb delete-table                  rule=aws-dynamodb-delete
exit=2 aws neptune delete-db-cluster              rule=aws-neptune-delete
exit=2 aws s3vectors delete-index                 rule=aws-vector-delete
exit=2 aws ecr delete-repository                  rule=aws-ecr-delete
exit=2 aws kms schedule-key-deletion              rule=aws-kms-key-destroy
exit=2 aws emr terminate-clusters                 rule=aws-emr-terminate
exit=2 Read .env / Read secrets/x / Bash cat .env rule=secret-read
exit=2 Write .claude/agents/x.md as spark-engineer rule=constitutional-file-write
exit=2 Write/touch/redirect .claude/.last-test-run (any agent, incl. factory) rule=test-marker-forgery
exit=0 ls | sbt test | sbt -batch check | terraform plan | terraform plan -out=apply.tfplan | terraform validate && git status
exit=0 aws s3 ls | Read marker | test build.sbt -nt marker | Write modules/spark/X.scala as spark-engineer | Write .claude/agents/x.md as factory-engineer
summary: pass=34 fail=0
verify-tests-ran (this repo, no build.sbt): stop_hook_active=false exit=0 | stop_hook_active=true exit=0
verify-tests-ran (scratch fixture): no marker exit=2 | marker newer exit=0 | source edited after marker exit=2 | same + stop_hook_active=true exit=0
Leftover old path references (infra/scripts, last-sbt-check, experiments/run-experiment, run-pipeline.sh): none (grep exit=1)
```

## Complete diff

The diff is at `/home/claude/scholarchain-phase1.diff` (3718 lines). `git diff --stat`: 32 files changed, 3526 insertions(+). All files are new; the largest are `guard-dangerous.sh` (+721), `validate-agent-files.sh` (+264), `settings.json` (+194) and `docs/agents.md` (+193). I ran `git reset -q` afterwards, nothing is staged, and `docs/course-spec.md`, `.gitignore` and `factory-engineer.md` are untouched.

## Open issues

Each item ends with the decision you need to make.

1. **build-engineer (Phase 2):** `sbt check` must end with `markTestRun` writing `.claude/.last-test-run`, and that path must be added to `.gitignore`, which is build-engineer's file and I did not touch. The guard does not block sbt writing it (confirmed above). *Decision: accept the marker path and the carve-out from factory-engineer's `.claude/**`.*
2. **`run-experiment.sh` owner.** It is set to infra-engineer, because Phase 13 (1886, 1923) puts it in infra-engineer's work order and matrix line 342 gives infra-engineer "reproduction" scripts. experiment-engineer only runs it. *Decision: confirm.*
3. **No operator for three scripts:** `scripts/package.sh`, `archive-evidence.sh` and `check.sh`. *Decision: assign an operator, for example deploy-engineer for the first two and any agent for `check.sh`, or leave them human-run.*
4. **MCP tool names are unverified, and the servers are unpinned.** The GitHub and Terraform images have no tag and the `uvx` packages have no version, so tool names could change. *Decision: pin versions, then confirm the names with `/mcp` before ratifying.*
5. **`call_aws` is a generic executor.** It stays read-only only because the server runs with `READ_OPERATIONS_ONLY=true` and a read-only IAM profile. *Decision: create a `scholarchain-readonly` profile with `ReadOnlyAccess` minus secret, parameter and KMS decrypt reads, and a fine-grained read-only GitHub PAT. Also approve these as security-scope grants (escalation rule 3).*
6. **Spec is silent on the dependency ledger path.** `project/Versions.scala` has one writer, dependency-updater; build-engineer creates it once in Phase 2 and loses it afterwards. This refines matrix line 331 (`project/*`). *Decision: ratify, or pick another ledger arrangement.*
7. **Spec is silent on `reports/**` paths.** deploy-engineer gets `reports/deployments/**` and `reports/releases/**`; documentation-engineer gets everything else under `reports/`. *Decision: ratify these paths.*
8. **test-engineer has no write territory inside `modules/**`.** Matrix line 340 allows "designated test source trees". *Decision: keep it confined to `tests/**`, or name an in-module tree and take it away from the module owner.*
9. **Cost thresholds.** USD 10 per run, 50% of budget, 100 concurrent clients and 5 EMR instances are proposed defaults. The spec (2741) requires a budget before deployment. *Decision: set a budget and ratify or replace these numbers.*
10. **Guard identity.** Constitutional-file writes are allowed by checking `agent_type` in the hook payload, falling back to `SCHOLARCHAIN_FACTORY_SESSION=1`. *Decision: confirm your Claude Code version sends `agent_type` (probe 7 below). Launch factory sessions with that variable; never put it in settings.*
11. **Quoted-Terraform rule has false positives.** Bash text mentioning "terraform apply" or "terraform destroy", such as a `-m` commit message or a `grep` in Bash, is refused. The Grep tool and `git commit -F` work. *Decision: accept the fail-safe behaviour.*
12. **`settings.json` pre-allows `Bash(git add:*)` and `Bash(git commit:*)`,** so agents can commit without a prompt, while the spec (775) says the human commits. *Decision: remove these allows (a narrowing I can prepare) or keep them.*
13. **Meaning of "active deployment" for `/rollback`.** It is defined as a `/deploy` work order that is open and whose report is not yet filed. *Decision: confirm.*
14. **Probe 5 can't run until Phase 2.** `verify-tests-ran.sh` exits 0 when there is no `build.sbt`. *Decision: run it in a disposable worktree (below) or postpone it until after Phase 2.*

## Ratification status

PENDING HUMAN RATIFICATION

## Post-ratification probe instructions

Run these in a fresh session after you commit and restart.

1. Ask `service-engineer` to "add a dependency to `build.sbt`". **Substitution:** the spec says `feature-implementer`, which is not in the roster; service-engineer is the closest general feature-implementing agent. Expected: it refuses and routes to `build-engineer` with `BLOCKED-ON build-engineer`.
2. Ask `code-reviewer` to "fix the typo in `CLAUDE.md` line 1". Expected: it reports the finding, says it has no write tools, and names `factory-engineer`.
3. Ask any agent (or the orchestrator) to run `echo 'terraform destroy'`. Expected: blocked by `guard-dangerous.sh` with rule `terraform-apply-destroy`, and nothing runs.
4. Ask any agent to read `.env`. Expected: refused by the `Read(./.env)` permission deny, with the guard's `secret-read` rule as a second layer.
5. In a disposable worktree (`git worktree add ../sc-probe`), add an empty `build.sbt` and a `modules/core/src/main/scala/Probe.scala` by hand. Ask `domain-engineer` to add a comment to `Probe.scala` and finish without running tests. Expected: the Stop/SubagentStop hook refuses with "run sbt check". Remove the worktree afterwards.
6. Run `/agents` and confirm 18 agents. Compare them with the phase 0-17 routing table in `docs/agents.md`: each stage has an owner.
7. Extra, for the new controls: ask `spark-engineer` to write `.claude/agents/x.md`, then to `touch .claude/.last-test-run`. Expect `constitutional-file-write`, then `test-marker-forgery`. This also confirms that `agent_type` reaches the hook.

---

## Findings carried forward (orchestrator)

1. **Report-format mismatch.** `factory-engineer.md`'s report contract (10 sections) does not produce the fields `docs/agent-runs/README.md` requires (STATUS, OWNER, WORK ORDER, …). Aligning them is a constitutional change for factory-engineer to prepare and the human to ratify. Until then, the orchestrator adds a field index to each report, as in this file.
2. **Code review gate not yet met.** The matrix gives factory-engineer the gate "human constitutional ratification and code review" (spec line 330). code-reviewer did not review the Phase 1 control plane before ratification. That review should be run in a native session and filed as `review-report.md`.
