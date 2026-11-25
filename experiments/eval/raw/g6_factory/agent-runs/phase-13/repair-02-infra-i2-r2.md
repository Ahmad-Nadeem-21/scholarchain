# Repair 02: infra-engineer, 13-I2-R2 (review 3 findings)

Archived by the orchestrator from the agent's final report (2026-11-06). Condensed. Only `scripts/**` changed, and only with Edit/Write. No AWS call, no sbt, no Terraform change.

**STATUS:** COMPLETE on its own gates. A focused re-review is pending.

## Fixes
1. **M3 residual:**
   - The placeholder scan covers only `$fx/$run`; the README equality check is kept.
   - `mk_retarget` uses `fx_rewrite_text`, which rewrites only `*.json`, `*.txt` and `_RUN_SUCCESS`, mirroring `isText`.
   - Regression: a retargeted README that still holds the placeholder passes prepare.
2. **M1 residual:**
   - `do_prepare` copies the template once into a mode-700 private directory; the size check, scan, key check, sha256 and substitution all read that copy.
   - A new `STUB_AWS_HOOK` on head-object drives the fixture `pipeline-prepare-template-swapped-mid-prepare`: the swap happens, the swapped content never reaches `input.json`, and the bundle keeps the original `template_sha256`.
   - `run-experiment.sh` re-snapshots `input.json` and requires its sha256 to equal the bundle's `input_sha256` (exit 4).
3. **`archive-evidence.sh`:**
   - Confinement by kind: `--test-reports` accepts only `tests/**` (not ignored), `**/target/**/test-reports/**` or `<ops>/<env>/test-reports/**`; `--experiment-dir` accepts `experiments/**` or `<ops>/<env>/experiments/**`.
   - `.git`, `.claude` and `.ops` components are refused.
   - GitHub token patterns added (`gh[pousr]_`, `github_pat_`).
4. **CloudWatch:** the queries file and the metric output are staged and credential-scanned before any write; a fixture refuses an AKIA key.
5. **Shellcheck:** the SC2034 exclusion applies to `datasets/scripts/common.sh` only.
6. **Nit, plus tightening:**
   - `..` and non-plain prepared directories are refused before the bundle is read.
   - The step's `--approval-ref` must equal the manifest's `approval_ref` (new; the human may confirm).

## Results
- `bash -n`: ok. `shellcheck -x -S warning -P scripts`: exit 0. Dataset shellcheck (split): both exit 0.
- `bash scripts/tests/run-fixtures.sh` (alone): **passed=1043 failed=0**. Earlier runs stopped on two typos in the agent's new test lines; both were fixed.
- `SCHOLARCHAIN_GATE_TIMEOUT_S=3000 bash scripts/check.sh --skip-sbt`: every gate PASS, sbt SKIPPED, `::result:: PARTIAL`, exit 7.

## Notes
- **Not covered by a fixture:** tampering with `input.json` between prepare and the runner's check (no hook point).
- **m4** (CI action SHAs) is still the human's TODO.
