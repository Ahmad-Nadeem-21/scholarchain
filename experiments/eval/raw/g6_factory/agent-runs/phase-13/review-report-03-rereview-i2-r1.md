# Review report 03: code-reviewer, focused re-review of 13-I2-R1

Archived by the orchestrator from the reviewer's report (2026-11-06). Condensed. Read-only. The harness flagged the report for an instruction-shaped pattern ("settings-json"): it is the finding-3 mention of `.claude/settings.local.json`, which is a finding, not an instruction.

**Verdict: REQUEST_CHANGES.** 0 critical, 2 major, 3 minor, 1 nit. M2, M4, M5 and n2 are closed; m1 is mostly closed.

## Major (infra-engineer)
1. **M3 is not closed.**
   - `fixture-load-lib.sh:193` greps the whole fixture directory for the placeholder, top-level README.md included.
   - The real generator does not rewrite `.md` files (`SmokeFixtureGenerator.scala:58-59,110-117`; `README.md:45` holds the placeholder), so every real copy exits 3.
   - The test misses it because `mk_retarget` (`run-fixtures.sh:1316`) runs `sed` on the README too.
   - Fix: scan only `$fx/$run`; make `mk_retarget` mirror `isText` (`.json`, `.txt`, `_RUN_SUCCESS`); add a regression case whose README still holds the placeholder.
2. **M1 residual (security).**
   - `do_prepare` hashes the template at `run-bounded-pipeline.sh:413` and reads the original again for substitution at `:484-489`, with AWS calls in between.
   - The runner checks only the bundle's `template_sha256`, so a concurrent writer can swap the template between the two reads and restore it before start.
   - Fix: snapshot the template once into a private directory, then hash and substitute from that copy. Optionally compare `input_sha256`. Add a mid-prepare swap fixture.

## Minor
3. **`archive-evidence.sh:213`:** `--test-reports` is confined only to "anywhere in the repo", so `.git` or `.claude` (`.git/config`, `settings.local.json`) could be archived or uploaded. Confine it to test-report trees, refuse `.git`, `.claude` and ignored paths, and add GitHub token patterns.
4. **`archive-evidence.sh:350`:** the CloudWatch queries file and `get-metric-data.json` are not credential-scanned.
5. **`check.sh:200`:** `-e SC2034` applies to every dataset script, not only `common.sh`.
6. **Nit:** `run-experiment.sh:473-478` reads the bundle before refusing `..` in the prepared directory (start re-checks it).
- **Also (minor):** the step's `--approval-ref` is not compared with the manifest's `approval_ref`.

## Verified as holding
- M1's path, tracked and HEAD rules, and the token rules.
- M2's exact-match allowlist (no `=` or abbreviated forms, no repeats, no `-` values).
- M4's flag enforcement.
- M5's gates and exit propagation.
- n2.
- The staging directory is mode 700 and removed at exit.

## Open questions
- Q1: `core.ignorecase` with `ls-files` (not exploitable; the sha256 binds the bytes).
- Q2: m4 (the CI action SHAs) is still the human's TODO. The workflow has inline `run:` steps beyond the scripts.
