# Repair 01: infra-engineer, 13-I2-R1 (review 2 majors and minors)

Archived by the orchestrator from the agent's final report (2026-11-06). Condensed. No AWS call, no sbt, and **no Terraform file changed**.

**STATUS:** COMPLETE on its own gates. A focused re-review is pending.

## Fixes
- **M1:**
  - A pipeline `--input-template` must be repository-relative, a regular file with no link, tracked and equal to HEAD.
  - A required token `template_sha256=<hex>` sits on the `step=pipeline` line and is checked against a private copy of the template.
  - After prepare, the bundle hash plus its `template_sha256`, snapshot and config version are re-checked against the manifest.
  - `--outputs-file` and `--timeout-s` are refused in step arguments.
- **M2:** a positive allowlist per step kind:
  - smoke: `--poll-attempts` only;
  - verify: no arguments;
  - pipeline: a fixed set of prepare flags.
  
  Everything else is refused, including `--base-url`, `--allow-*`, `--skip-*`, `--reports-dir`, `--plan-dir` and `--outputs-file`.
- **M3:**
  - `load-fixture-prepare` requires exactly `README.md`, `SHA256SUMS` and `run=...` (the generator's layout).
  - `SHA256SUMS` must be byte-equal to the committed file, and README must match after reverse substitution. Neither file is uploaded.
  - The fixture test now mirrors the generator, with new tamper cases.
- **M4:** the run loader's command carries `--with-summary-texts`; the bundle records `run_loader_flags`, start refuses a bundle without it, and assertions cover this.
- **M5:** `check.sh` gains `dataset-syntax`, `dataset-shellcheck` (with `-e SC2034` for two warnings in dataset-engineer's `common.sh`) and `datasets` (`validate-datasets.sh`, non-strict). PyYAML is documented and installed in CI.
- **m1:**
  - `confine_dir` restricts `--test-reports` and `--experiment-dir`.
  - Files are copied once into staging, and the scan and copy work from the staged copies.
  - New SSO, session-token and `clientSecret` patterns.
  - Terraform apply, destroy and crash logs are excluded.
- **m2:** the snapshot and config version must equal the pipeline step's values.
- **m3:** poll interval at least 5 s (a fixture-only override, `SCHOLARCHAIN_TEST_FAST_POLL=1`); loader timeout 1 to 7200 s.
- **m4:** partly done. Tool versions are recorded and PyYAML is added. **The action SHAs are not pinned** (no trusted way to resolve them); a `TODO(human)` comment gives the `git ls-remote` method.
- **n1:** files are uploaded from the private copy. **n2:** `--skip-sbt` ends `::result:: PARTIAL`, exit 7.

## Results
- `bash -n`: clean. `shellcheck -x -S warning -P scripts`: exit 0.
- `bash scripts/tests/run-fixtures.sh`: **passed=1012 failed=0** (the first run hit its own 25-minute limit at 960/0 and was rerun).
- `bash scripts/check.sh --skip-sbt`: every gate PASS, sbt SKIPPED, `::result:: PARTIAL`, exit 7. A first run timed out in guard-selftest under CPU contention; it was rerun alone with `SCHOLARCHAIN_GATE_TIMEOUT_S=3000`.

## Q1 (review 2): IAM
- This repair touched no `.tf` file.
- The IAM documents that differ from HEAD are listed by the agent: the worker DLQ statement, the SSO trust replacing `cleanup_assume`, the state grants, and the cleanup state-protect statements. The `apply_data` hunks are comment fixes (13-I2 n1 and n2).
- **Orchestrator check:** every IAM change listed is a 13-I1 item in `agent-report-02-infra-i1.md`, which review 1 approved. None is new in 13-I2.

## Disclosures
- One `sed -i` on a comment line in `scripts/check.sh`, against the work order.
- A scratch file was written through a heredoc (not an owned artifact).

## Decisions for the human
- The `template_sha256=` token form.
- Manifest-only approval of pipeline steps, which now includes the template checksum.
