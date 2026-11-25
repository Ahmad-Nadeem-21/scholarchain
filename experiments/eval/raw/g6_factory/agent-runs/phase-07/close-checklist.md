# Phase 7 close checklist

The orchestrator prepared this on 2026-10-29 under D-41 item 4. It is read-only preparation: no file was staged, committed or reverted. The human commits.

## 1. Constitutional and control files: confirm or revert each row

**Source.** `git status --short`, `git diff --stat` and `git diff --cached --stat` over `.claude`, `.github`, `.mcp.json`, `docs/agents.md`, `CLAUDE.md` and `scripts`, run on 2026-10-29. `CLAUDE.md` has no change.

| # | File | Index | Working tree vs. index | Covered by | Proposed action |
|---|---|---|---|---|---|
| 1 | `docs/agents.md` | M (+2 grant rows; "four" becomes "six" servers) | same | D-07 (ratified) | Confirm |
| 2 | `.mcp.json` | M (+22) | same | D-07 | Confirm |
| 3 | `.claude/mcp-trust.md` | M (+44) | same | D-07 | Confirm |
| 4 | `.claude/hooks/validate-agent-files.sh` | M (the tool-name regex accepts `-`) | same | D-07 | Confirm |
| 5 | `.claude/skills/ratify-phase/SKILL.md`, `.claude/skills/repair-loop/SKILL.md` | A | same | D-07 (named the directory) | Confirm |
| 6 | `.claude/skills/ratify-phase/preflight.sh` | A (56 lines, executable) | same | Not named explicitly. D-07 named only the directory. | **Human: confirm or revert** |
| 7 | `tools:` lines of 10 agents (build, dependency-updater, domain, entity-resolution, hadoop, rag, service, spark, storage, test) | M | same | D-07 | Confirm |
| 8 | `model:` lines of all 18 agents | M (as staged: 10 sonnet, 8 opus) | **5 files differ**: domain, entity-resolution, infra, spark and test go from `opus` to `sonnet` | D-26 item 0, D-27 item 1 | **Human: re-stage these 5 files.** Final inventory: opus for code-reviewer, factory-engineer and incident-responder; sonnet for the other 15. |
| 9 | `.claude/hooks/notify.sh` | A (41 lines; always exits 0) | same | Not in D-07 | **Human: confirm or revert** (rule 3, hook change) |
| 10 | `.claude/hooks/session-start.sh` | A (50 lines; always exits 0) | same | Not in D-07 | **Human: confirm or revert** (rule 3) |
| 11 | `.claude/settings.json` | M (+36/−1: allow entries, including six `sbt --client` entries, `bash -n` and `shellcheck` on the new hooks, `verify-tests-ran.sh --check`; SessionStart and Notification hook routes) | **Working tree removes the six `sbt --client` entries** (6 deletions) | D-10 item 0 (revert the `sbt --client` entries). The rest is not in D-07. | **Human: re-stage the working-tree version, then confirm or revert the remaining hook routes and allow entries** (rule 3) |
| 12 | `.github/workflows/check.yml` | A (32 lines: `actions/checkout@v4`, `setup-java@v4` Temurin 17, `sbt/setup-sbt@v1`, `bash scripts/check.sh`; `contents: read`; no secrets) | same | Not constitutional. infra-engineer territory, and no agent wrote it. | **Human: confirm or revert.** If kept, the actions use floating major tags (`@v4`, `@v1`); pinning them to commit SHAs would match the determinism rule (infra-engineer, later). |
| 13 | `scripts/check.sh` | A (9 lines, `exec sbt -batch check`) | same | infra-engineer territory, no agent operator (decision 5); no agent wrote it | **Human: confirm or revert** |
| 14 | `scripts/cleanup-inventory.md` | untracked | n/a | D-06 item e (infra-engineer output) | **Human: stage it with the phase** |

## 2. Re-staging list (the human runs these; agents never stage)

**Constitutional, where the working tree differs from the index:**
- `.claude/agents/domain-engineer.md`
- `.claude/agents/entity-resolution-engineer.md`
- `.claude/agents/infra-engineer.md`
- `.claude/agents/spark-engineer.md`
- `.claude/agents/test-engineer.md`
- `.claude/settings.json` (the D-10 removal of the `sbt --client` entries)

**Phase 7 work: unstaged modifications and untracked files to include in the phase commit.** Check with `git status`. This list is from 2026-10-29, before the hadoop-engineer `String.trim` dispatch.
- **Build:**
  - `build.sbt`, `project/BuildPolicy.scala`, `.gitignore` (build-engineer);
  - `project/Versions.scala` (dependency-updater; AWS SDK 2.55.8).
- **Code:**
  - `modules/core/**` (modified and new files);
  - `modules/entity-resolution/**`;
  - `modules/hadoop/**`;
  - `modules/spark/**`;
  - `modules/storage/**` (untracked, the whole module).
- **Tests:** `tests/**` (modified and new specs, including `SparkVectorLoadQueryContractSpec.scala`).
- **Evidence:** `docs/agent-runs/phase-07/**` (untracked).
- **Exclude:** `tests/artifacts/check-gate.log`. It is gitignored (D-09 item 7). Confirm that it does not show as untracked.

## 3. D-07 disclosure (manual intervention, escalation rule 8)

Draft text for `human-gate.md` is in `human-gate-draft.md`, "Manual changes". In summary:
- the metals and context7 MCP grants were made outside agent sessions;
- they were found uncommitted after a restart;
- they were ratified by the human in-session ("Yes, ratified; proceed.");
- they cover `docs/agents.md`, `.mcp.json`, `.claude/mcp-trust.md`, 10 agent `tools:` lines, `validate-agent-files.sh` and `.claude/skills/`.

## 4. Other close items

| Item | Status |
|---|---|
| S4 gate | Green (`gate-s4.md`); S4 accepted (D-41) |
| S5 | Folded into S4 (D-41 item 2); a scope deviation in `human-gate.md` |
| Hadoop `String.trim` hygiene (D-13 item 4) | **Done for `Settings.scala`** (`agent-report-25-hadoop-trim.md`). hadoop has 149 tests (was 139), with targeted exit 0 and a probe. **Human: follow-up or backlog** for the remaining `.trim` reads in `RunInputs`, `SourceNormalizeJob`, `DblpExtractJob` and `HadoopPipeline`. The marker is stale, so **a final `sbt -batch clean check` is needed before the commit.** Expected blocks: core 353, storage 906, entity resolution 153 + A7, crossModuleTests 419, spark 88, **hadoop 149**, for a total of 2068 passed and 1 canceled. |
| entity-resolution Q-c (D-11 item 4) | Done in the D-13 round (`repair-16-er.md`); covered by the S1 to S4 gates |
| Final full gate for the phase commit | **Human:** `sbt -batch clean check` after the Hadoop change; the orchestrator verifies it |
| `human-gate.md` and `commit.txt` | Human-written; the draft is in `human-gate-draft.md` |
