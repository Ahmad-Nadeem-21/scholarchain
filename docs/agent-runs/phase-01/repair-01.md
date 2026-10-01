# Phase 1 repair record 01: realign drafts to the spec

Assembled by the orchestrator. No hidden model reasoning is stored.

## Trigger

After threads 1–4 finished (see `agent-report.md`), their final reports flagged conflicts between the orchestrator's shared conventions and `docs/course-spec.md`. The conflicts were:

- **Script paths and names.** Thread B (Report 2), open issue 1, quoted:

  > "**Script paths conflict with the spec.** The shared convention (`infra/scripts/{deploy,rollback,smoke-test,run-pipeline,cleanup}.sh`) differs from the spec"

  Threads A (issue 2) and D (issue "Script path conflict") raised the same point.
- **Test marker path.** Thread A (Report 1), open issue 1, quoted:

  > "**Test marker conflict:** the spec (line 1021) names the marker `.claude/.last-test-run`, but the shared convention uses `target/.last-sbt-check`."

  Thread B (issue 2) raised the same point.
- **MCP orphans.** Thread B (Report 2), open issue 7, quoted:

  > "**No agent has MCP tools.** None of the `tools:` lines include MCP tools."

  Thread D (issue "Orphan: pending") raised the same point.
- **Cross-file audits outstanding.** Thread C (Report 3), open issue 7, quoted:

  > "**Still to run:** the collision, orphan and one-writer audits across agents, commands, `.mcp.json` and `docs/agents.md`"

The root cause of the first two conflicts was the orchestrator's shared conventions, not an agent error.

## Blocked agent and owning agent

- **Blocked:** none of threads 1–4 returned `BLOCKED-ON`. Each completed its own files and flagged the conflicts as open issues.
- **Owner of the repair:** `factory-engineer`, which owns every affected file. Routing passed through the orchestrator; no subagent invoked another.

## Work order given to the owner (verbatim)

```text
Phase 1, integration thread. Repo: /home/claude/scholarchain. Four parallel factory-engineer threads just wrote the agent-control files (uncommitted): CLAUDE.md, docs/agents.md, docs/agent-runs/README.md, .claude/agents/*.md (18), .claude/settings.json, .claude/hooks/{guard-dangerous,format-scala,verify-tests-ran,validate-agent-files}.sh, .mcp.json, .claude/mcp-trust.md, .claude/commands/{deploy,rollback,incident,run-pipeline,experiment}.md. You own all of these (except docs/agent-runs/README.md, which the human explicitly assigned in this Phase 1 request). Do not touch docs/course-spec.md or .gitignore. Do not create build files, application source, Terraform, or scripts. Do not commit.

The orchestrator gave the threads shared conventions that conflict with the spec. The spec (docs/course-spec.md) is the authority; align every file to it:
1. Script paths: the spec layout (~735-741), Phase 12 (~1840-1846) and Phase 13 (~1886-1931) put operational scripts in top-level scripts/ with the spec's exact names (e.g. run-bounded-pipeline.sh, plan.sh, check.sh, package.sh, deploy.sh, smoke-test.sh, rollback.sh, cleanup.sh, run-experiment.sh, archive-evidence.sh — read the spec for the exact list). Replace every infra/scripts/* and experiments/run-experiment.sh reference across all files with the spec's paths, and make ownership in docs/agents.md follow the matrix line ~342 (infra-engineer owns deployment, smoke-test, reproduction, cleanup scripts). If the spec's run-experiment.sh is under scripts/, decide its owner from the matrix and cite it.
2. Test marker: spec line ~1021 names the marker (.claude/.last-test-run per the threads' reports — verify). Use the spec's path in verify-tests-ran.sh, CLAUDE.md, docs/agents.md, agent files, commands. Note under open issues that build-engineer must make `sbt check` write it and add it to .gitignore, and that the guard must not block sbt writing that one marker file (check guard-dangerous.sh doesn't; adjust the constitutional-write rule to exempt exactly that marker path if needed, and re-run the smoke test).
3. MCP orphans: every server in .mcp.json must be granted to at least one agent, least privilege, per spec MCP policy (~394-405). Add the MCP tool grants (use the `mcp__<server>` wildcard form or specific read-only tool names) to the narrowest set of agents that need them (e.g. aws docs + terraform registry to infra-engineer; read-only AWS API to infra-engineer and incident-responder, maybe storage-engineer; GitHub read to code-reviewer only if it stays read-only). Never give code-reviewer a write-capable tool. Update .claude/mcp-trust.md and docs/agents.md to match. Justify each grant with line citations.
4. Record .claude/mcp-trust.md in docs/agents.md's artifact list.
5. Reconcile any other cross-file inconsistencies (agent names, paths, marker, thresholds, approved environments dev/staging, rollback operator, reports/** owners, dependency ledger path project/Versions.scala) so every file tells the same story as docs/agents.md.

Then run and include RAW output for all of these, for real:
- python3 -m json.tool on .claude/settings.json and .mcp.json
- bash -n on every .claude/hooks/*.sh; ls -l .claude/hooks (executable bits)
- .claude/hooks/validate-agent-files.sh standalone
- Frontmatter check on all 18 agent files (name, description, tools present; name == filename)
- Unique agent names
- Ownership completeness: every agent in .claude/agents has a row in docs/agents.md and vice versa; every path in the matrix (spec ~328-347) maps to exactly one writer in docs/agents.md; no path claimed by two agents
- Routing collisions: no two agents' descriptions claim the same trigger; no duplicate command names; no two hooks on the same event+matcher
- Routing orphans: every hook referenced in settings exists and every hook on disk is referenced; every command names an existing agent; every agent named in commands/docs exists; every MCP server is granted to at least one agent; every lifecycle phase 0-17 in the routing table maps to an existing agent
- Reviewer tool fence: code-reviewer tools contain no Write/Edit/MultiEdit/NotebookEdit/Bash and no write-capable MCP tool
- Guard smoke test: pipe JSON payloads into guard-dangerous.sh for terraform apply, terraform destroy, git push --force, aws s3 rb, aws s3 rm --recursive, aws dynamodb delete-table, aws neptune delete-db-cluster, aws s3vectors delete-index, aws ecr delete-repository, aws kms schedule-key-deletion, aws emr terminate-clusters, Read .env, Read secrets/x, Write .claude/agents/x.md as spark-engineer, and benign ls / sbt test / terraform plan / aws s3 ls / writing the test marker; print exit codes.
- verify-tests-ran.sh with stop_hook_active false and true on this repo.
Fix anything that fails and re-run until clean, or report it as an open issue if it can't be fixed within your authority.

Finally run `git add -N . && git status --short && git diff --stat` and write the complete diff to /home/claude/scholarchain-phase1.diff with `git diff > /home/claude/scholarchain-phase1.diff` (this file is outside the repo). Then run `git reset -q` so nothing stays staged.

Final message (to the orchestrator; keep it tight, no file contents): follow your report contract. Section 8: give the diff path, `git diff --stat` output, and line count instead of pasting the diff. Section 4/5: one line per file with authority citation. Sections 6-7: raw validation output (trim repetitive lines but keep every exit code). Section 9: consolidated open issues from all threads, deduplicated, each with the decision the human must make. After section 10 add "Post-ratification probe instructions": transcribe the spec's required probes (~966-985) as concrete steps to run in a fresh session, replacing any agent name not in the roster (e.g. feature-implementer) with the closest roster agent and flagging that substitution.
```

## Owner's final report

Reproduced verbatim in `agent-report.md`, **Report 5 — integration and audit pass**. It is not duplicated here, to keep one copy.

## Gate rerun evidence

The owner's own validation output is in Report 5 ("Audits" and "Checks"): all audits `TOTAL FAILS: 0`, guard smoke `pass=34 fail=0`, validator exit 0.

The orchestrator then re-ran the key checks independently, in the same cloud working copy, before presenting the result to the human:

```text
$ git status --short | wc -l ; git diff --cached --quiet && echo "nothing staged"
25
nothing staged
$ python3 -m json.tool .claude/settings.json >/dev/null && echo settings-json-ok
settings-json-ok
$ python3 -m json.tool .mcp.json >/dev/null && echo mcp-json-ok
mcp-json-ok
$ for f in .claude/hooks/*.sh; do bash -n "$f" && test -x "$f" && echo "ok $f"; done
ok .claude/hooks/format-scala.sh
ok .claude/hooks/guard-dangerous.sh
ok .claude/hooks/validate-agent-files.sh
ok .claude/hooks/verify-tests-ran.sh
$ .claude/hooks/validate-agent-files.sh ; echo "validator exit=$?"
ok:   scanned 18 agent file(s) in .claude/agents
ok:   .claude/settings.json parses as JSON
ok:   .mcp.json parses as JSON
ok:   MCP server aws-api is granted to at least one agent
ok:   MCP server aws-docs is granted to at least one agent
ok:   MCP server github is granted to at least one agent
ok:   MCP server terraform is granted to at least one agent
ok:   hook .claude/hooks/format-scala.sh exists and is executable
ok:   hook .claude/hooks/guard-dangerous.sh exists and is executable
ok:   hook .claude/hooks/validate-agent-files.sh exists and is executable
ok:   hook .claude/hooks/verify-tests-ran.sh exists and is executable
validate-agent-files: all checks passed.
validator exit=0
$ ls .claude/agents | wc -l
18
$ guard-dangerous.sh (payload per command)
guard 'terraform apply' exit=2
guard 'git push --force' exit=2
guard 'aws s3 rm s3://b --recursive' exit=2
guard 'ls' exit=0
$ wc -l /home/claude/scholarchain-phase1.diff
3718 /home/claude/scholarchain-phase1.diff
```

`git status --short` shows 25 lines because git groups new files by directory; the diff covers 32 files.

## Blocked-agent rerun

Threads 1–4 were **not** rerun. None of them was blocked; they completed their own files. The integration pass was a single `factory-engineer` run in a fresh context that revised their drafts in place. Because one owner holds every affected file, no second agent needed to rerun.

## Outcome

Resolved. The drafts were aligned to the spec and every audit passed. Report 5 then went to the human, who returned the fixes recorded in `repair-02.md` before ratifying.
