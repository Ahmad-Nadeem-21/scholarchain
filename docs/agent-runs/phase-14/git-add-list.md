# Phase 14 git add list (for the human; agents never stage or commit)

The orchestrator checked this on 2026-11-09 against `git status --short`: 87 entries, all inside the owners' trees listed below.
- No `*.tfstate*`, `.terraform/`, `.ops/`, plan file or `tests/target/**` spike report appears; they are git-ignored.
- `bootstrap/backend.tf` does not exist yet. It is created in runbook step S1b and committed then.

Run every command from the repository root in Git Bash.

## Commit 1: app track (core, storage, rag, prompts, services tests, build, tests)
```
git add modules/core modules/storage modules/rag modules/services prompts \
  build.sbt project/BuildPolicy.scala project/Versions.scala tests
git status --short | grep -E '^(A|M|D|R)' | wc -l ; echo "(staged count)"
git commit -m "Phase 14: forced-tool structured output (core/storage/rag), query-planner-v3 and answer-synthesis-v4, Parquet reader for the loaders (parquet-hadoop 1.15.2; snappy-java and aircompressor patched), Bedrock throttle backoff, credential failures permanent, ShellSpec race fix, spike harness v3, smoke-fixture Parquet proof"
```
- **What the paths cover:**
  - the deletion of `modules/rag/src/test/resources/scholarchain/rag/planner/query-planner-v1.fixtures.json` (`git add <dir>` stages removals);
  - the new `query-planner-v2.*` prompt files, which are kept as history;
  - every new file under `modules/storage/src/main/scala/scholarchain/storage/tables/` and `modelcall/`;
  - `tests/integration/.../ForcedToolPipelineSpec.scala` and `SmokeFixtureParquetLoadSpec.scala`.
- **Check:** `git diff --cached --stat -- project/Versions.scala` should show only the three new ledger entries (`parquet`, `snappyJava`, `aircompressor`).

## Commit 2: infra and scripts
```
git add infra/terraform scripts .github/workflows/check.yml
git status --short --ignored infra/terraform | grep -E 'tfstate|\.terraform/|tfplan' ; echo "(must print nothing staged)"
git commit -m "Phase 14: B10 loader graph read, B11 api scope-marker read (exact key), Contract tag v4, CI actions pinned to SHAs, smoke-test graph checks (never planned or applied)"
```
- This adds the two new `environments/{dev,staging}/tests/iam_s3_grants.tftest.hcl` files.

## Commit 3: README, contract and evidence
```
git add README.md docs/integration-contract.md docs/agent-runs/phase-14 \
  docs/agent-runs/phase-12/spike-runbook-part-b-nova.md
git commit -m "Phase 14: README reproduction section, integration-contract-v4, Phase 14 prep evidence, Phase 12 spike runbook corrections"
```
- `docs/agent-runs/phase-12/spike-runbook-part-b-nova.md` holds the orchestrator's edits from this phase (§3 and §3b to §3e). Disclose them in `human-gate.md` (review n3, D-08 item 3).
- Add `docs/agent-runs/phase-14/human-gate.md`, adopted from `human-gate-draft.md`, before this commit.
- After committing, add `commit.txt` with the three hashes.

## After committing
1. `git status --short` must be empty. The S9 step and every `scripts/*.sh` step refuse a dirty tree.
2. Then run the smoke deploy from `docs/agent-runs/phase-14/smoke-deploy-runbook.md` (revision 2): S0, S1, S1b (commit `bootstrap/backend.tf`), S2, S3, S4, S5, S6, **S9**, S7, S8, S10 (two runs), S10b, S11.
