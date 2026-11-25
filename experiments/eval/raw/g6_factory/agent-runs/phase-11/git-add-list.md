# Phase 11 git add list (for the human; the orchestrator does not stage or commit)

Checked read-only on 2026-11-03 with `git status --porcelain=v1 -uall`:
- Every modified or untracked path is under `modules/`, `tests/`, `docs/` or `infra/`. There are no deletions of tracked files.
- `tests/artifacts/` (including `check-gate.log`), `target/`, `.terraform/` and state files are gitignored and do not appear.

## Commit 1: Phase 11 (app track, evidence, contract)

```bash
git add modules/core modules/hadoop modules/entity-resolution modules/spark \
        modules/storage modules/rag modules/services \
        tests/adversarial tests/contracts tests/integration \
        docs/integration-contract.md \
        docs/agent-runs/phase-11
```

**Contents:**
- 93 modified and 7 new files in `modules/**`. The new files include `modules/storage/.../QueryRef.scala`.
- 29 changed files under `tests/**`: 12 modified and 17 new.
- `docs/integration-contract.md`, now v2.
- 38 orchestrator-assembled evidence files in `docs/agent-runs/phase-11/`, including this list, plus the two you write: `human-gate.md` and `commit.txt`.

The counts come from `git status --porcelain=v1 -uall` (modules plus tests: 105 modified, 24 new) and `ls`.

Before committing:
1. Write `docs/agent-runs/phase-11/human-gate.md` from `human-gate-draft.md`.
2. Decide whether to keep or remove the draft.

After committing, record the hash in `commit.txt`, as in earlier phases.

Suggested message: `Phase 11: adversarial testing and full review (local scope)`

## Commit 2: Phase 12b infrastructure (separate)

```bash
git add infra/terraform
```

**Contents:**
- 88 paths: the 20 modules, the `bootstrap/` root, both environment roots, the `.tftest.hcl` tests, `.tflint.hcl`, and the README with its security residuals R1 to R9;
- the three `.terraform.lock.hcl` files (`bootstrap/`, `environments/dev/`, `environments/staging/`), which should be committed;
- the `.terraform/` provider directories, which are gitignored and not included.

**Basis for committing it separately:**
- Gates: fmt, validate and `terraform test` pass (bootstrap 7, dev 34, staging 5); tflint 0.65.0 is clean; checkov 3.4.3 shows 0 failed.
- Review loop: review-report-01, then 02, then the scoped check 03. F1 was fixed by 12b-R3 and verified by the orchestrator.
- **Not planned or applied.**
- Open human items: R6 (whether the account is dedicated), R9, the optional state-key Deny, and tagging the state key.

Suggested message: `Phase 12b: Terraform infrastructure (reviewed; not planned or applied)`
