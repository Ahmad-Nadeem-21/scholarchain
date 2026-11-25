# Phase 13 git add list (for the human; agents never stage or commit)

Checked by the orchestrator on 2026-11-06 against `git status --short`: 66 entries, all inside the owners' trees listed below. No `*.tfstate*`, `.terraform/`, `.ops/` or plan file appears; they are git-ignored. Run every command from the repository root in Git Bash.

## Commit 1: app track
```
git add modules/core/src/main/resources/scholarchain/config/reference-v1.yaml \
  modules/core/src/main/scala/scholarchain/core/config/Config.scala \
  modules/core/src/main/scala/scholarchain/core/config/ServicesConfig.scala \
  modules/core/src/test/scala/scholarchain/core/ConfigHygieneSpec.scala \
  modules/core/src/test/scala/scholarchain/core/ServicesConfigSpec.scala \
  modules/core/src/test/scala/scholarchain/core/config/ConfigNoEchoSpec.scala \
  modules/storage/README.md \
  modules/storage/src/main/scala/scholarchain/storage/cli \
  modules/storage/src/test/scala/scholarchain/storage/cli \
  modules/spark/src/test/scala/scholarchain/spark/smoke \
  modules/spark/src/test/resources/smoke-fixture \
  tests/adversarial/scholarchain/tests/adversarial/LoaderMainsAdversarialSpec.scala \
  tests/contracts/scholarchain/tests/contracts/Phase13LoaderPinsContractSpec.scala
git commit -m "Phase 13: DLQ key, loader entry points, real-Spark smoke fixture, loader tests"
```
The smoke fixture holds 53 Parquet files. `.gitattributes` marks `*.parquet` binary, so the fixture's SHA256SUMS stay valid on checkout. Check them with `git diff --cached --stat -- modules/spark/src/test/resources/smoke-fixture | tail -1`.

## Commit 2: infra and scripts
```
git add infra/terraform scripts .github/workflows/check.yml
git status --short --ignored infra/terraform | grep -E 'tfstate|\.terraform/|tfplan' ; echo "(must print nothing staged)"
git commit -m "Phase 13: Nova 2 Lite IAM, SSO exact-role trust, state backend, loader entryPoints, check/run-experiment/archive-evidence/fixture-load scripts (never planned or applied)"
```
- `infra/terraform/bootstrap/backend.tf.after-first-apply` is the inert template. `bootstrap/backend.tf` itself is created only in runbook step S1b and committed then.
- `scripts/archive-evidence.sh`, `scripts/run-experiment.sh`, `scripts/lib/fixture-load-lib.sh`, `infra/terraform/modules/smoke_token/`, `bootstrap/state_backend.tf` and the three new `.tftest.hcl` files are new (untracked) and are covered by the directory paths above.

## Commit 3: contract and evidence
```
git add docs/integration-contract.md docs/agent-runs/phase-13
git commit -m "Phase 13: integration-contract-v3 and phase evidence"
```
Add `docs/agent-runs/phase-13/human-gate.md` (adopted from `human-gate-draft.md`) and, after you commit, `commit.txt` with the three hashes.

## After committing
- `git status --short` should be empty.
- The marker `.claude/.last-test-run` is not tracked. Committing does not change file modification times, so it stays FRESH.
