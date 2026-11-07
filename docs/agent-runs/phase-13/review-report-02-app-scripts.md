# Review report 02: code-reviewer, 13-D1, 13-S1, 13-F1, 13-I2

Archived by the orchestrator from the reviewer's report (2026-11-06). Condensed. Read-only, with no diff tool.

**Verdict: REQUEST_CHANGES.** 0 critical, 5 major, 6 minor, 2 nit. The loader mains (13-S1), the 13-D1 key and the B7 entryPoint wiring are sound.

## Major (infra-engineer)
- **M1 (security): manifest-approved pipeline steps can run unapproved content.**
  - `run-experiment.sh:259-294,377-389` approves the derived bundle itself.
  - `--input-template` may be any path, including git-ignored or absolute ones (`run-bounded-pipeline.sh:390-402`; `common.sh:441` ignores ignored files).
  - The template feeds the EMR `Args` (`modules/pipeline/main.tf:161-162,181-182`), so editing it after approval runs arbitrary EMR commands.
  - Fix: the template must be repository-relative, tracked and equal to HEAD (optionally pinned by `template_sha256=`). Refuse `--outputs-file` and `--timeout-s` in step arguments.
- **M2 (security): step arguments can redirect credentials or the environment.**
  - Only a denylist exists (`run-experiment.sh:271-275`).
  - `step=smoke --base-url http://<any host>` sends the smoke bearer token there over plaintext.
  - `--outputs-file` can target another environment.
  - Verify's `--allow-*` and `--skip-*` flags can be passed.
  - Fix: a positive allowlist per step kind (smoke: `--poll-attempts` only; verify: none or a fixed safe set; pipeline: the prepare flags without `--outputs-file`).
- **M3 (correctness): `load-fixture-prepare` always refuses the documented retargeted copy.**
  - The generator copies README.md and SHA256SUMS to the top of OUT_DIR (`SmokeFixtureGenerator.scala:105-118`), but prepare requires exactly `run=...` at the top (`fixture-load-lib.sh:131-132`).
  - The fixture suite missed it because it uses `cp -r` (`run-fixtures.sh:1308-1313`).
  - Fix (option A, preferred, infra-engineer): accept or verify the top-level README.md and SHA256SUMS. The test must use the real generator layout.
- **M4 (correctness): the run loader is started without `--with-summary-texts`** (`fixture-load-lib.sh:443`), so the vector loader always refuses with exit 5. Fix: add the flag to the run override, record it in the bundle, and add a fixture assertion.
- **M5 (spec): `check.sh` skips the dataset gate.** There is no `datasets/scripts/validate-datasets.sh`, and no `bash -n` or shellcheck on `datasets/scripts/**` (`check.sh:147-167,205-231`). Fix: add both and document PyYAML.

## Minor
- **m1 (infra, security):** `archive-evidence.sh` does not confine `--test-reports`; misses the AWS SSO cache token patterns (`accessToken`, `refreshToken`, `clientSecret`); scans the sources rather than the copies; and `--experiment-dir .ops/dev` pulls in `apply.log`.
- **m2 (infra):** the manifest's `dataset_snapshot` and `config_version` are not compared with the pipeline step's values.
- **m3 (infra):** a fixture-load poll interval of 0 is accepted, and the loader timeout may be up to 999999 s.
- **m4 (infra):** the CI actions are not pinned to SHAs; apt tools are unversioned.
- **m5 (storage):** `SmokeFixtureLoadSpec.scala:31-36` uses `assume`, so a missing fixture skips the test instead of failing it.
- **m6 (storage, domain):** the vector loader's recorded role name is rebuilt from a naming convention (`VectorLoaderMain.scala:49-56`). A core key is needed.
- **n1:** the upload uses the original path after re-hashing.
- **n2:** `check.sh --skip-sbt` reports `OK`.

## Verified as holding
- The 13-S1 exit table, key-only refusals, no environment reads, exit 8 before any client is built, the bulk-load wiring, and rerun idempotency.
- The fixture integrity gates and the bundle TOCTOU handling (12c-R1 standard).
- One loader at a time, bounded waits, identifier-only output.
- The run-experiment manifest gates and bounds; human-only steps are unreachable.
- The archive name exclusions and upload refusals.
- Every `check.sh` gate runs, and a failure exits 5.
- The B7 JVM flags match the Dockerfile.
- The 13-D1 reader.
- The 13-F1 drift rules.

## Open questions
- **Q1:** whether 13-I2 changed IAM cannot be separated from 13-I1 without a diff. Orchestrator note: `modules/iam/**` is not in 13-I2's changed-file list; its bootstrap edits are a validation and a postcondition.
- **Q2:** B10 is open, so the run loader would fail with AccessDenied.
