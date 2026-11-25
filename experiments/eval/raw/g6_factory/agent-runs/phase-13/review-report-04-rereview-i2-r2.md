# Review report 04: code-reviewer, focused re-review of 13-I2-R2

Archived by the orchestrator from the reviewer's report (2026-11-06). Condensed. Read-only.

**Verdict: APPROVE.** 0 critical, 0 major, 2 minor, 3 nit. Both review-3 majors are closed, and there are no regressions in M2, M4, M5 or n2.

## Closed
- **M3:**
  - `isText` and `retarget` rewrite only `.json`, `.txt` and `_RUN_SUCCESS`.
  - prepare compares SHA256SUMS exactly and the README by reverse substitution, and scans only `$fx/$run` (`fixture-load-lib.sh:138-141,195`).
  - `fx_rewrite_text` mirrors `isText`. A real copy passes, and the committed copy is still refused.
- **M1:**
  - The template is copied once into a mode-700 directory, and every read uses that copy (`run-bounded-pipeline.sh:407-419,495`).
  - The swap fixture would fail on the old code.
  - Chain of trust: manifest `template_sha256`, then the runner's copy, then the bundle, then `input_sha256`, then the start check.
- **Findings 3-5 and the nit:**
  - Confinement uses physical paths and refuses links, `..`, `.git`, `.claude` and `.ops`.
  - The GitHub token patterns are correct.
  - The CloudWatch scans run before any write.
  - SC2034 is excluded only for `common.sh`.
  - The prepared-directory check comes before the bundle read, and `--approval-ref` must equal the manifest's.

## Backlog (infra-engineer)
- **m1:** prepare writes `input.json` and the bundle into the shared directory and then hashes them (microsecond write-then-hash windows). The runner compares only part of the bundle (not the instances, cost, params or output prefix). Start's hard limits still cap instances and cost.
- **m2:** `--test-reports tests` also gathers git-ignored content below `tests/` (for example `tests/artifacts/**`). Missing fixtures: an ignored subdirectory, and a symlinked middle component into `.claude`.
- **n3:** the `check.sh:17` header comment is stale.
- **n4:** a failed CloudWatch export leaves a partial archive directory.
- **n5:** the ops confinement accepts any `<ops>/<name>/<kind>` rather than `$SC_ENV`.

## Open
- Q1: whether `pwd -P` normalises case under MSYS (if not, it fails closed).
- Q2: m4 (the CI action SHAs) is the human's TODO.
