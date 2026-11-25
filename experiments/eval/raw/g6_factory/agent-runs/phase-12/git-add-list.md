# Phase 12 git add list (for the human; the human commits)

Prepared by the orchestrator from `git status --porcelain -uall` on 2026-11-05: 185 paths, 71 modified and 40 new top-level entries. Nothing has been staged. The suggestion is three commits, following the Phase 11 precedent of committing infra separately and keeping constitutional changes apart.

## Commit 1: app track and evidence

`Phase 12: real AWS adapters and services Main (local scope)`

```bash
git add build.sbt .gitignore .gitattributes \
  modules/core modules/storage modules/services \
  tests/contracts tests/adversarial tests/integration \
  docs/integration-contract.md \
  docs/agent-runs/phase-12
```

- `docs/agent-runs/phase-12` covers every report, `decisions.md`, both spike runbooks, `gate-final.md`, this list, and the draft. Rename the draft to `human-gate.md` (with your edits) and add `commit.txt` first, if you include them in this commit.
- `.gitignore` adds `/.ops/`. `.gitattributes` adds `*.hcl text eol=lf`.
- Do not add `tests/artifacts/` (it is git-ignored and holds the UTF-16 gate log).

## Commit 2: infra and operational scripts

`Phase 12c: operational scripts and Terraform identities (never planned or applied)`

```bash
git add infra/terraform scripts
```

- This covers the bootstrap identities, the budget move, the IAM changes listed in `agent-report-09`, EMR capacity, `snapshot_label`, all `scripts/**` including `scripts/tests` and `scripts/lib`, and the pipeline template.
- Check first that no `.terraform/` directory, `*.tfstate*`, `*.tfplan` or `.ops/` file is staged (they are all git-ignored).

## Commit 3: constitutional amendment A-2 (only if you ratify it)

`Factory: amendment A-2 (deploy-engineer narrowed; human-only steps and pty wrappers denied)`

```bash
git add CLAUDE.md docs/agents.md .claude/agents .claude/commands .claude/hooks .claude/settings.json
```

- Those paths hold `.claude/agents/{deploy-engineer,incident-responder}.md`, `.claude/commands/{deploy,incident,rollback,run-pipeline}.md`, `.claude/hooks/{guard-dangerous,guard-selftest,validate-agent-files}.sh`, and `.claude/settings.json` (`permissions.deny` only).
- **If you reject A-2,** restore those files instead: `git checkout b2c5714 -- CLAUDE.md docs/agents.md .claude/agents .claude/commands .claude/hooks .claude/settings.json`. Do this before commit 1 if you want the phase evidence to reflect that. Note that the gate ran with A-2 live.
- Restart the session after committing a ratified constitutional change.

## Afterwards
- Check `git status` (expect only ignored files) and record the hashes in `docs/agent-runs/phase-12/commit.txt`.
