# Review report 06: code-reviewer, focused re-review of review-5 M1 and m1 (read-only)

Archived by the orchestrator from the reviewer's final report (2026-11-05). Condensed.

**Verdict: APPROVE.** 0 critical, 0 major, 1 minor, 2 nit. Under D-01 the minor and the nits go to the backlog.

## Verified: M1 end to end
- **Core:**
  - `Config.scala:160, 177, 557-563`; `reference-v1.yaml:124`.
  - Read only through `ProfileSettings.services` (`ServicesConfig.scala:162, 365-376`), and required, because `SectionReader.str` fails when the key is unset (`Config.scala:850-854`).
  - `parseSet` validation. The messages carry the rule and the env var, never the value (`SnapshotLabel.scala:77-90`).
  - Other profiles do not read it (`ServicesConfigSpec.scala:509-564`).
- **Services:**
  - `Main.scala:48-50` takes the label only from `cfg.services.snapshotLabel`, and exits 2 on an error (:66-74).
  - No `sys.env` or `System.getenv` remains in services main. The only hit is the guard test (`WiringSpec.scala:483`). Exit 2 and no-echo are tested (:453-470).
- **Terraform:**
  - Set on the api task only (`modules/stack/main.tf:62-63`), merged last, so it cannot be overridden.
  - The variable has no default, and the validation is compatible with `parseSet`.
  - The old name appears only in the negative assertion (`dev/tests/permissions_boundary.tftest.hcl:183-188`) and the README. The tests are at :170-209.
- **Contract:** the row at `integration-contract.md:229` matches the code. Every citation was checked.
- **Fixtures:** `ServicesRig.scala:569, 607`; `TestKit.scala:53, 109`. The omission test (`ServicesConfigOmissionSpec.scala:56, 89-114`) and the malformed-label test (:116-134) have teeth.

## Verified: m1
- **Failure handling:** once a loadId exists, any status-read failure that ends polling is an `IntegrityFailure` (`SdkGraphTarget.scala:505-548`, :509-520). The message carries only the sanitised loadId and the read count. The tolerance is two failures.
- **Retries:** only `Transient` errors are retried (`StorageError.scala:22, 141`; `GraphTarget.scala:129`), so no path leads to a second `StartLoaderJob`.
- **Tests:** they wrap the target in `retrying` with 4 attempts, and assert `loaderStarts.size == 1` and `retries == 0` (`SdkNeptuneSpec.scala:624-642`).
- **Behaviour change:** a permanent status-read error now returns IntegrityFailure instead of InvalidArgument. The reviewer judges this acceptable and safer: both are non-transient, and no loader path branches on the difference.

## Findings (backlog)
1. **minor (storage-engineer):** `SdkGraphTarget.scala:509-520` drops the cause. A 403 on the first status read reads like "could not be read after 1 status reads". Fix: append the sanitised cause and whether it was transient. Add a 403 test.
2. **nit (infra-engineer):** the Terraform validation accepts unsorted or duplicate sets (`"snap-b+snap-a"`, `"a+a"`), which `parseSet` rejects, so the api task would restart in a loop. Fix: add a check that the value equals its own sorted, deduplicated form, plus a test (`modules/stack/variables.tf:57`, and dev/staging `variables.tf:50`).
3. **nit (service-engineer):** the no-environment-read guard (`WiringSpec.scala:472-488`) could pass vacuously from another base directory. Fix: assert that the scanned set is non-empty and contains `Main.scala`.

## Not verifiable
- The before/after diff (no git tool available).
- The test counts. The reviewer relied on the agents' reports.
- **The full contracts, adversarial and integration rerun after S-A** (685 tests) has not been seen, nor the status of `TestRegistrationSpec` and `QuerySpec`. The orchestrator gets this from the gate.
- **Pre-existing open question, outside m1:** a transient `StartLoaderJob` failure after Neptune has already accepted the job, with a lost response, could still start a second job. Only the unverified `queueRequest = false` prevents it.
