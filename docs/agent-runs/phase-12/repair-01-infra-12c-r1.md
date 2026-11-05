# Repair 01: infra-engineer, 12c-R1 (review 2: M2, M3, m1, m2, script side of M1)

Archived by the orchestrator from the agent's final report (2026-11-04). Condensed. No AWS, no terraform plan/apply/destroy, no sbt, no `.tf` change.

**STATUS:** COMPLETE for the scripts. BLOCKED-ON factory-engineer, after the human decides, for the permission side of M1.

## Files (modified only)
- **Scripts:** `scripts/lib/common.sh`, `deploy.sh`, `plan.sh`, `rollback.sh`, `cleanup.sh`, `lib/cleanup-lib.sh`, `run-bounded-pipeline.sh`.
- **Tests:** `tests/run-fixtures.sh`; the `git` stub (`STUB_GIT_HOOK`, which models a swap after the snapshot); the `terraform` stub (named buckets in the destroy plan, and a missing-bucket variant).
- **Docs:** `scripts/cleanup-inventory.md`, and the "Operational scripts" section of `infra/terraform/README.md`.
- New helpers in `common.sh`: `sc_private_dir`, `sc_real_dir`, `sc_ops_base`, `sc_require_plain_dir` and `sc_snapshot_file`.
- **Interface change:** `deploy.sh apply`, `cleanup.sh apply` and `cleanup.sh empty-buckets` now also need `--approved-manifest-sha256`. `plan.sh`, `cleanup.sh plan` and `rollback.sh` print it.

## Results
- `bash -n`: clean. `shellcheck -x -S warning -P scripts`: exit 0, no findings. A manual `-S info` pass shows only pre-existing SC2015, SC2016 and SC2020.
- `bash scripts/tests/run-fixtures.sh`:
  - first run: 589 passed, 1 failed. The failure was the agent's own assertion (`UNVERIFIED=0` is legitimate) and was fixed;
  - final run: **591 passed, 0 failed**, against a baseline of 471.
- **4 symlink cases were SKIPPED** because this Windows host cannot create symlinks: `apply-symlinked-plan-dir-refused`, `apply-symlinked-plan-file-refused`, `pipeline-start-symlinked-dir-refused` and `cleanup-apply-symlinked-session-refused`. They must be rerun on Linux or macOS before the symlink claim is accepted.

## Closed findings
- **M2:**
  - Every approval artifact is copied once into a private `mktemp -d` (mode 700): the plan, its checksum, the manifest and the lock file; in cleanup also `plan.txt`, the action table, the before-inventory and its sections, and the evidence marker; in the pipeline, the bundle and `input.json`. The copy is hashed, every gate value is read from it, and only the copy is passed on.
  - The copy is hashed again right before `terraform apply` and `start-execution`. The live lock file is compared with the snapshot before init.
  - Symlinks are refused at every path component, and real paths are compared. `LATEST` must be a plain name.
  - The pipeline bundle is hashed before any value is read from it.
- **m2:** the manifest is bound into the approval (`--approved-manifest-sha256`). Editing `stateful_destroy_or_replace`, `dirty` or the commit gives exit 4. Recomputing from `terraform show -json` was not chosen, because `dirty` cannot be recomputed from a plan.
- **m1:**
  - `empty-buckets` checks the before-inventory sha256 and age recorded in the plan;
  - every bucket must end in the plan's account and appear as an `aws_s3_bucket` teardown in the approved plan text;
  - the cleanup manifest records `before_inventory_epoch` and the hashes of the sections, the plan text and the action table.
- **m2 (pipeline):** the bundle is v2 and carries the snapshot, scope, config version, approval ref, output prefixes, template sha, run id and jars. `pipeline-manifest.env` is removed, and the evidence file is built from the hashed bundle.
- **M3:**
  - each kind is mapped to its sections;
  - a missing item whose feeding section is UNKNOWN is printed as `UNVERIFIED <kind> <id>`;
  - `report` and `apply` exit 5 on any UNKNOWN after-section;
  - the count line shows `unverified=N`;
  - fixtures cover failing rds (cluster and snapshot), emr, secretsmanager, ecr and logs calls, plus controls.
- **M1, script side:**
  - The headers, messages, README and inventory document now say that the terminal check is a speed bump, not proof of a human. The real controls are the human-held apply and MFA-cleanup credentials and the agent permission rules, which are pending.
  - `plan.sh` no longer names or requires the apply profile. It documents a planning identity (proposed `scholarchain-<env>-tf-plan`; not in Terraform, so no IAM change) and warns if the caller looks like an apply or cleanup role. The warning's pattern contains the literal `-tf-apply/`.
- **Incidentally closed:**
  - m7: rollback takes the plan directory from `plan.sh`'s output;
  - part of m6: a missing shellcheck now fails the suite unless `SHELLCHECK_OPTIONAL=1`. The level stays `-S warning`.

## Still open
- **Backlog:** m3, m4, m5, m8 and n1 to n3. Q3 and Q4 are unchanged; the Q4 caveat is now written in the pipeline script header and the README.
- **Residual of M2:** a process running as the same user can still write into the private directory. The window is reduced to copy-to-use, and narrowed by the final re-hash. Documented in `common.sh`.
- The agent notes that the earlier archived reports (03 and 07) still describe the terminal gate as the human channel. See the orchestrator correction in `decisions.md`.
