# Review report 03: code-reviewer, focused re-review of 12c-R1 (read-only)

Archived by the orchestrator from the reviewer's final report (2026-11-04). Condensed.

**Verdict: APPROVE (12c script side).** 0 critical, 0 major, 0 minor, 1 nit. The permission-rule half of M1 is pending the human and is out of scope.

## Verified
- **M2: private copies of every approval file.**
  - Helpers in `common.sh`:
    - `sc_private_dir` (:358-366): `mktemp -d`, mode 700, refuses a symlink, removed at exit.
    - `sc_snapshot_file` (:415-426): refuses a symlink or a non-file, copies at mode 600.
    - `sc_require_plain_dir` (:384-410): `-L` on every component, plus a real-path comparison. Fails closed on `..`, `.` or an absolute path.
  - `deploy.sh`:
    - `snapshot_plan` (:258-273).
    - The manifest is bound by its hash before it is read.
    - Every gate reads the copy (:304-318).
    - The lock file is compared with `cmp` before init (:356-360).
    - The plan is re-hashed before apply (:365-367), and only the copy is applied (:369, :372).
  - `cleanup.sh`:
    - `snapshot_session` (:259-300) binds the manifest first, then the inventory, sections, plan text and action table to hashes recorded in it. The manifest account must equal the session account.
    - Re-hashed at :640-642. Only the copy is applied (:645, :647).
  - `run-bounded-pipeline.sh`:
    - The bundle is hashed before any read (:345-355).
    - The input is re-hashed (:391-392). Only the copy is sent (:395), and the evidence comes from the copy.
  - The swap-after-snapshot fixtures D2, K2 and K3 prove that the approved bytes are the ones used.
- **m2: bound manifest and bundle.**
  - Editing a gate value changes the hash, and the step exits 4 (`deploy.sh:270`, `cleanup.sh:282`).
  - Gate keys precede `--manifest-note` lines, and the reader takes the first match.
  - Pipeline bundle v2 (:304-313) carries every provenance field.
- **m1: empty-buckets.**
  - The inventory hash is checked (:292) and its age (:530-532).
  - Each bucket must end in the plan account and match a line of the destroyed-bucket list exactly (:549-553).
  - The parser (:341-360) counts only `aws_s3_bucket.<name>` blocks marked "will be destroyed". It excludes versioning, policy, deposed objects, quoted tag keys and replication ARNs.
- **M3: UNVERIFIED, not REMOVED.**
  - `cl_kind_sections` (`cleanup-lib.sh:190-206`) maps all 12 kinds.
  - `cl_diff` (:392-400) prints UNVERIFIED.
  - `do_report_core` (`cleanup.sh:583-593`) exits 5 on any UNKNOWN after-section.
- **M1, script side.**
  - No text claims the terminal check proves a human (`deploy.sh` 11-17, 41, 283; `cleanup.sh` 26-31, 231; README 133; `cleanup-inventory.md` 22-23; `rollback.sh` 28).
  - `plan.sh` (48-55, 198-200) documents a separate planning identity and only warns on the apply or cleanup roles.
  - m7 is closed (`rollback.sh:313-332`).

## Nit (backlog, infra-engineer)
- `cleanup.sh:341-360`: the parser state is reset only at the next resource header. If the plan's last block is a destroyed bucket, trailing output lines with a key named exactly `bucket` would be parsed into the list. No such output exists today (`environments/dev/outputs.tf`; no `bucket =` key in any module outputs). Fix: reset at column-0 lines or at the block close, and add a fixture.

## Not verifiable
- **Q-a:** the 4 symlink fixtures must run on Linux or macOS. The reviewer judged those paths correct by reading.
- **Q-b:** `--input "file://$snap/input.json"` under MSYS is a `/tmp/...` path that native Windows `aws.exe` may not open. It would fail closed, but the human's pipeline start could break on this host.
- **Q-c:** the real `terraform show` rendering of a destroyed `aws_s3_bucket` (`- bucket = "..." -> null`) has been checked only against the stub (provider 6.71.0). Joins Q3.
- **Q-d (observation):** output files written into the plan directory (`apply.log`, `apply-record.env`, `contract-outputs.json`) are not checked for symlinks. This predates the repair.
