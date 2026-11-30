# Phase 17 agent reports (assembled by the orchestrator)

Phase 17 covers documentation and release artifacts only, with no production code changes (human constraint 1). Each work order below summarises the agent's structured final report. Nothing here is a human decision.

## P17-D1: documentation-engineer, `docs/demo-script.md`

- STATUS: COMPLETE. The 2026-11-20 skeleton was rewritten into a 426-line recording script in chapters 0 to 7. It ends with a cross-reference for the 22 spec items and a time budget of about 63 minutes (agent estimate).
- Files modified: `docs/demo-script.md` only.
- Replayed (2026-11-29, read-only):
  - `verify-tests-ran.sh --check`: exit 0, FRESH.
  - Hook probe `echo 'terraform destroy'`: BLOCKED (`Rule: terraform-apply-destroy`).
  - `verify-raw-evidence.sh --clone`: exit 0 (sums=44, OK=1210, FAILED=0, EXPECTED-MISSING=1).
  - `validate-datasets.sh`: exit 0.
  - `validate-agent-files.sh`: exit 0 with 4 warnings.
  - `terraform fmt -check` and `validate`: exit 0.
  - `datasets/samples` `sha256sum -c`: exit 0.
  - Hadoop EMR step log grep: 928 s, six jobs completed.
  - Link check: 86 links, 0 missing.
- Not replayed (the human runs these live): sbt runs (STALE→FRESH; `testOnly` for ExplainSpec, QueryPipelineSpec, ClaimVerifierSpec, LimitationBackingSpec and MetricGuardSpec), the laptop S3 Vectors query, `plan.sh`, `cleanup.sh inventory`, `check.sh`.
- Evidence stated as missing:
  - No item-level DynamoDB record.
  - No AWS answer with evidence IDs (Phase 14 query abstained), and `/v1/explain` was never called on AWS.
  - No rendered CloudWatch dashboard.
  - The verbatim command line of the live retrieval run.
  - No route from STALE back to FRESH without sbt.
  - No bounded AWS run from a clean checkout.
- Flags:
  - AWS steps must be recorded by 2026-11-30 (A-4).
  - The account ID appears in some archived logs and inventories (keep it off screen).
  - The repository records gross spend as USD 28.2 and the prompt says 28.3.
  - The `-z` testOnly filter is untested.

## P17-T1: test-engineer, confirmation of the frozen gate

See [test-report.md](test-report.md). STATUS: COMPLETE.
- g7-v3 is green: 5,904 run, 0 failed, 1 canceled, 377 suites, 0 aborted, 4073 s, on 2026-11-29.
- Checksums verify, and the marker is FRESH.
- g7-v3 records no commit SHA. Coverage of HEAD is inferred from mtimes.
- No sbt was run.

## P17-D2: documentation-engineer, the rest of the documentation set

- STATUS: COMPLETE (documentation only).
- Created: `reports/final-report.md` and `docs/deliverables.md`.
- Modified: `README.md`, `docs/architecture.md`, `docs/data-lineage.md`, `docs/threat-model.md`, `docs/service-limits.md`, `docs/runbook.md`, `docs/evaluation.md`, `docs/limitations.md` (sections 6, 17, 22, 23 and 25 corrected; new section 26 for deferred code findings, and section 27), `docs/evidence-classes.md` (AWS-FIXTURE and PROCESS added), `docs/api-reference.md` (11 routes verified, plus an AWS-exercised table).
- Doc items done from `deferred-to-phase-17.md`:
  - review-11 #2 and #3 (threat model).
  - U4 (`LoadSpend.loadKey` bucket in ledger lines).
  - review-09 #1 (stale line numbers).
  - Q2, C1, C2 and C3 recorded as cleanup gaps in the runbook.
- Replayed (2026-11-29):
  - `validate-agent-files.sh`: exit 0, 49 floor deny rules.
  - `verify-tests-ran.sh --check`: FRESH.
  - `validate-datasets.sh`: exit 0, UNVERIFIED=65 PENDING=1. `--strict` exits 1 with 66 markers.
  - `verify-raw-evidence.sh`: exit 0, OK=1211. With `--clone`: exit 0, OK=1210, EXPECTED-MISSING=1.
  - g7-v3 `sha256sum -c`: exit 0.
  - `terraform fmt -check` and `validate`: exit 0.
  - `bash -n scripts/*.sh`: exit 0.
  - `--help` for 12 scripts: exit 0.
  - Tool versions recorded.
  - Link check over 704 links: 0 broken.
- Logback finding (review-16 #3 / Q4), verified by reading:
  - `build.sbt:288` puts logback-classic 1.5.18 on the services Runtime classpath.
  - `docker/services/Dockerfile:34` passes no `-Dlogback.configurationFile`.
  - There is no services `logback.xml`.
  - No explicit commons-logging bridge is declared, but a transitive bridge was not ruled out (no dependency resolution was run).
  - Status: UNVERIFIED, POSSIBLE CRITICAL, must be fixed before any redeploy. No deployment is running. Disclosed in `limitations.md` section 25, threat-model T18, the runbook and the README.
- Cost: 28.2 (human Cost Explorer reading through 2026-11-23) + 0.13159363 (laptop spend ledger) = about 28.3. Cited in `final-report.md` section 8. Credit coverage of the laptop activity is the human's statement, not verified.
- Unverified statements carried as UNVERIFIED: AWS quotas, S3 Vectors limits, unit prices, some review-finding locations, older 2026-11-20 api-reference and threat-model line numbers, and Phase 14 deployment cost.
- Routed:
  - `demo-script.md:22-24` is now out of step with `evidence-classes.md` (AWS-FIXTURE is now defined, and the class names lost their parentheses). Goes to a demo-script repair pass.
  - factory-engineer: `docs/agents.md` still calls A-4 and A-5 "proposed" in places (also Phase 16 deviation 12). Not edited.
  - Guard over-blocks: prose containing protected file names in Bash and heredocs was refused. The work was redone with the Edit tool. No bypass was used.

## P17-R1: deploy-engineer, release manifest (record only)

- STATUS: COMPLETE. No deployment, no AWS, no terraform, no sbt, no docker, no git staging.
- Created: `reports/releases/release-phase17-final.md` and `reports/releases/release-phase17-final.json` (valid JSON, same content).
- Base commit `b4165c0` (main). The working tree holds uncommitted Phase 17 docs. The release commit SHA and tag are TODO(human).
- Last deployed image (Phase 14, AWS-FIXTURE): services `e33dcc9d7520…`, digest `sha256:40bb531f…39226`. Nothing was rebuilt in Phase 17.
- Phase 14 verify and smoke recorded as PARTIAL PASS: cloudwatch-alarms FAIL, plus 2 smoke checks FAIL. Not upgraded.
- Artifact hashes computed with `git ls-files | xargs sha256sum`. All 182 files have LF line endings and no modifications, so each hash equals its committed blob. The guard refused the `git show` loop form.
- Prompt hashes match `prompts/runtime/manifest.json` (planner v5, synthesis v6). The 4 Terraform lock files are identical and match the lock hash in the cleanup plan manifest.
- Test counts: FROZEN EVIDENCE from g7-v3. The human's `sbt clean check` is TODO(human).
- NOT RECORDED (20 fields, reasons in the record). Main ones:
  - release SHA and tag;
  - job jar hashes;
  - loader image digest;
  - full checksums for apply-5, the Phase 15 deploy plan and the 2026-11-19 cleanup plan (sources are truncated);
  - bootstrap IAM plan checksums (plan files not archived);
  - ER adjudication model ID;
  - Phase 14 prompt versions and Nova version token.
- No account IDs, ARNs or keys in either file (checked with grep).

## P17-D3: documentation-engineer, repairs for the final-review doc findings

- STATUS: COMPLETE.
- Modified: `docs/demo-script.md`, `docs/limitations.md`, `docs/deliverables.md`, `docs/runbook.md`, `docs/api-reference.md`, `README.md`, `reports/final-report.md`.
- Repaired findings: 1, 3, 4, 5, 6, 7, 8, 9, 10, 11 (docs part), 12, 13, 14.
  - #1: demo-script rule 2 now lists every displayed file that holds the account ID. Steps 5.1, 5.2 and 5.3 use filtered greps or are marked do-not-open. There is a new off-screen `grep -c` rule. `limitations.md` §8 records the measured extent (112 tracked files) and the check itself.
  - #9: live `plan.sh` (5.1) and `cleanup.sh inventory` (5.5) are marked "needs human/instructor decision under A-4(c); default = ARCHIVED path".
  - D14 stays PARTIAL: the release record exists but is record only.
- Checks:
  - Link check over the 7 touched files: 240 links, 0 broken (relative targets only).
  - Account ID in the 7 touched files: 0.
  - No sbt, AWS or Terraform was run.
- Open items:
  - Finding 11 wording at `reports/releases/release-phase17-final.md:229` (deploy-engineer; that record is immutable).
  - `modules/storage/.../CauseChainSpec.scala` contains the account ID (storage-engineer; deliberate or not is unverified).
  - Redaction across the 112 files is a human decision.
  - A-2 "proposed" label in `docs/agents.md:162-164` (factory-engineer question).

## P17-D4: documentation-engineer, repairs for the P17-RV2 findings

- STATUS: COMPLETE.
- Modified: `docs/demo-script.md`, `docs/limitations.md`, `docs/runbook.md`.
- Repairs:
  - **M1:** the off-screen account-ID check now covers decompressed `.gz` content (`gzip -dc <file> | grep -c -F -f <idfile>`). It also covers filtered output and every live run. Step 4.3 gets an off-screen dry run first.
  - **M2:** added a PROCESS row to the legend. Steps 1.4, 1.5 and G6 are relabelled PROCESS. G7 is "PROCESS (the tests that ran are FIXTURE)". The misquote is fixed.
  - **N1:** only `exp-a-emr.manifest` contains the ID. `exp-a-smoke` has 0 hits.
  - **N2:** the runbook names `SCHOLARCHAIN_SMOKE_NODE_ID`, `SCHOLARCHAIN_SMOKE_WINDOW` and `SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS` (`scripts/smoke-test.sh:194-220`).
  - **M3:** disclosed in `limitations.md` §26 (storage table). Not fixed, per constraint 1.
- Checks: links 146 checked, 0 broken. 0 account-ID occurrences in the touched files.
- Not re-reviewed by code-reviewer. The changes are small and confined to the P17-RV2 findings.

## P17-D5: documentation-engineer, the human's Phase 17 decisions (2026-11-30)

- STATUS: COMPLETE.
- Modified: `README.md`, `reports/final-report.md`, `docs/demo-script.md`, `docs/deliverables.md`, `docs/limitations.md`, `docs/runbook.md`, `docs/threat-model.md`, `docs/evaluation.md`.
- Changes:
  - Gross cost is now USD 28.99 through 2026-11-29 (0.64 + 0.64 + 27.71). Earlier 28.2 figures are labelled historical, and the 28.2/28.3 TODO is removed.
  - Demo: new step 4.3a, an off-screen dry run. Step 4.3 runs LIVE today. Steps 5.1 and 5.5 show archived evidence only.
  - The no-redaction decision is recorded in `limitations.md` §8, the demo-script rule, and threat-model line 27.
  - The logging gap is recorded as accepted by the human as a disclosed limitation, with no redeploy planned.
  - D19 is PENDING and D20 is PARTIAL. D20 has a new detail subsection in `docs/deliverables.md`.
- Checks: 602 links, 0 broken. 0 account-ID occurrences in the touched files. No cost TODO left. No sbt, no AWS.
- Open:
  - Only `cleanup-20261123T055909Z` has tracked before/after inventories. The orchestrator confirmed this on 2026-11-30 with `git ls-files`: 14 files, all under `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/`.
  - No tracked files exist for `cleanup-20261119T072331Z` and `cleanup-20261121T082146Z`. The plan for the first was human-local in `.ops/dev/`.
  - `docs/deliverables.md` says this plainly and cites `phase-15/decisions.md:527-532` and `:633`, plus the incident reports.
  - `docs/agents.md` still quotes "about 28.2", a dated quote (factory-engineer, not changed).

## P17-D6: documentation-engineer, clean-build heap finding (2026-11-30)

- STATUS: COMPLETE.
- Modified: `README.md` (lines 96-97, 138, 238), `docs/runbook.md` (78, 81), `docs/limitations.md` (new §28 at 403-421, plus a pointer at 407), `docs/demo-script.md` (116, 119, 325), `reports/final-report.md` (233), `docs/evaluation.md` (608).
- Every clean-build command is now `sbt -J-Xmx6g -J-Xss4m clean check`. Limitations §28 is class PROCESS, owner build-engineer, disclosed, not fixed. It says the g7-v3 gate was an incremental build, not a clean one.
- Attempt 2 is not claimed. It is a placeholder that points to the gate.
- The README's "6 GB of free memory" wording is the agent's own inference from `-Xmx6g`. It is not part of the human's finding.
- Checks: 0 account-ID matches. The guard blocked the Bash link-check loop (`unknown-cwd-target`), so new link targets were checked by hand: all exist.
- Left open: `docs/deliverables.md` lines 12, 66 and 72 still give `sbt clean check`. These go to the D20 work order.

## P17-X1: experiment-engineer, frozen older teardown evidence (2026-11-30)

- STATUS: COMPLETE.
- Created two directories under `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/`: `cleanup-20261119T072331Z/` and `cleanup-20261121T082146Z/`.
  - Each holds 14 text files, copied from `.ops/dev/<id>/`:
    - the before and after inventories and their sections;
    - the inventory meta file, `cleanup-report.txt` and the session file;
    - `plan-session/`: apply log and record, plan log, `plan.sha256`, `plan.txt`, `plan-actions.tsv`, plan manifest.
  - Each also has a `README.md` and its own `SHA256SUMS` (15 entries).
- Excluded: `plan-session/plan.tfplan` in both directories (binary zip). Because of that, `plan.sha256` cannot be checked against a frozen copy.
- Checks:
  - `cmp` source against copy: identical for all 14 files in both directories.
  - `sha256sum -c`: 15/15 OK in each directory.
  - `verify-raw-evidence.sh`: exit 0 (sums=44, OK=1211). The new SUMS files are not counted until they are committed, because the script discovers files via `git ls-files`.
  - The existing `raw/SHA256SUMS` and `cleanup-20261123T055909Z` are unchanged.
- Secrets check before copying: every key=value file was read in full, and all text files were grepped for credential patterns. No credentials were found. The files contain the account ID (not redacted, decision 3), an assumed-role ARN, hashes and timestamps.
- Format difference: the new SHA256SUMS use binary-mode format (`hash *path`), which `sha256sum -c` accepts. The existing run uses two-space format. A reformat attempt was blocked by the guard and not retried.
- The S1 and S2 labels come from the human. The files themselves record only dates.
- MANUAL: the human commits both directories, then re-runs `verify-raw-evidence.sh` (expected sums=46, not verified).

## P17-D7: documentation-engineer, D20 citations, the last command fixes, README wording (2026-11-30)

- STATUS: COMPLETE.
- Modified: `docs/deliverables.md` (D20 rows 28, 32, 36, 37, 42; lines 12, 66, 72) and `README.md:244`.
- D20 now cites all three frozen teardowns, using the cleanup-report summary counts. Status stays PARTIAL. The final full cleanup is set for 2026-12-15.
- `sbt -J-Xmx6g -J-Xss4m clean check` replaces the old command at deliverables lines 12, 66 and 72.
- README: the heap requirement is now labelled an inference from `-Xmx6g`, not a measurement.
- Checks: link check found 0 broken. 0 12-digit numbers in the touched files. The `sha256sum -c` result is cited from P17-X1 and was not replayed.

## P17-S1: service-engineer, read-only diagnosis of the RefreshSpec failure (2026-11-30)

- STATUS: COMPLETE. No file changed, no sbt run, no AWS call.
- ROOT CAUSE: a race in the test (`RefreshSpec.scala:63-100`).
  - Job phase RUNNING (`QueryService.scala:319-320`) is set before the pipeline pins its graph session (`QueryPipeline.scala:395`, after `QuerySessions.begin` at `:262-280`).
  - The test swaps the run and ticks right after RUNNING (`:72-77`), so the request pins the new run.
  - It is not clock-dependent or date-dependent: ManualClock uses a fixed epoch (`TestKit.scala:475`).
- CLASSIFICATION: test flaw. No production defect was found.
- CONFIDENCE: high that the test premise is wrong; medium-high that the race is the cause. The cold-JVM timing is inferred.
- FIX (not implemented; service-engineer, test-only): wait for `rig.plannerLlm.calls.get >= 1`, with a bound, before swapping.
- Other tests with the same pattern: `ExplainSpec.scala:106`; `JobsSpec.scala:30,92`. Timing-dependent tests: `RefreshSpec.scala:116-133`, `QuerySpec.scala:22`, `LifecycleSpec.scala:88,92`, `SpecSupport.scala:24`.
- NEXT GATE: the human decides whether to authorise the test-only repair. If authorised: service-engineer makes the change, then `sbt check` must go green, then code-reviewer.

## P17-D8: documentation-engineer, records the clean-checkout result and RefreshSpec finding (2026-11-30)

- STATUS: COMPLETE.
- Modified: `docs/limitations.md`, `reports/final-report.md`, `README.md`, `docs/evaluation.md`, `docs/deliverables.md`, `docs/demo-script.md`, `docs/runbook.md`.
- `docs/limitations.md`:
  - New §29: gate result, diagnosis, test-flaw classification and confidence, the fix (not implemented), and the tests that share the pattern. Class PROCESS (the tests are FIXTURE). Status: disclosed, not fixed.
  - §28: attempt 2 result filled in.
- `reports/final-report.md`: green claims now cover g7-v3 (incremental) only. Added a "RefreshSpec race" row to incidents and findings, and updated threats to validity.
- Cross-references added in README, evaluation, deliverables, demo script and runbook. The runbook gets a new failure row stating that a re-run is not a fix. The demo script says not to present the clean variant as green.
- g7-v3 figures are unchanged.
- Checks: 0 12-digit numbers. New links were hand-checked (all point to existing files). No sbt, AWS or code.
- Open for the human: `docs/deliverables.md` D04 still says DONE, with the caveat in its text. Whether to downgrade it is the human's call.

## P17-S2, P17-T2, P17-RV3, P17-D9: RefreshSpec test-only fix (human-authorised, 2026-11-30)

- **P17-S2 (service-engineer):** test-only fix in `RefreshSpec.scala`, 7 lines added and 1 replaced. After the RUNNING wait, the test now waits up to 10 s for `rig.plannerLlm.calls.get >= 1`. No sbt run. STATUS: BLOCKED-ON test-engineer.
- **P17-T2 (test-engineer):** RefreshSpec ran 6 times, all passing (6/6 each). `services/test` passed: 17 suites, 233 tests, 0 failed. Marker STALE. A new `java.exe` (PID 51112) appeared during the runs and was not identified. STATUS: BLOCKED-ON human. Full results in [test-report.md](test-report.md).
- **P17-RV3 (code-reviewer):** APPROVE, 1 minor outside the diff (the ExplainSpec and JobsSpec latent race, not changed). Details in [review-report.md](review-report.md).
- **P17-D9 (documentation-engineer):** status updated to "test fixed (test-only), pending clean-checkout re-run" in:
  - `docs/limitations.md` §28 and §29;
  - `reports/final-report.md` (it records this as the one code change in Phase 17, an exception to constraint 1 made by the human's decision);
  - README, evaluation, deliverables (D04 stays DONE, downgraded to PARTIAL if the re-run fails), demo script, runbook.

  g7-v3 figures are unchanged. Checks: no 12-digit numbers; new links checked by hand.

## P17-D10: documentation-engineer, final clean-checkout pass recorded (2026-11-30)

- STATUS: COMPLETE.
- Modified: `README.md`, `docs/limitations.md`, `docs/deliverables.md`, `docs/evaluation.md`, `docs/demo-script.md`, `docs/runbook.md`, `reports/final-report.md`.
- §28 adds the final clean-checkout pass of `7a3f2a4` (EXIT=0, every module 0 failed). Attempts 1 and 2 are kept as history. The heap flags are still required: documented, not fixed in the build.
- §29 is marked fixed and verified by that pass. The scalafmt point is resolved. The ExplainSpec/JobsSpec race is disclosed and not fixed. PID 51112 is still open (human).
- D04 is DONE, and every "re-run pending" wording is gone. Per-module counts are cited as being in the human-local log `C:/Users/konum/sc-clean2.log` only. The docs note that the clean run did not refresh this working copy's marker.
- Checks: 0 12-digit numbers; no new links; g7-v3 figures unchanged.

## P17-D11: documentation-engineer, filled in the human-supplied values (2026-11-30)

- STATUS: COMPLETE.
- Modified: `README.md`, `docs/deliverables.md`, `docs/tool-versions.md`, `reports/final-report.md`.
- Values filled in:
  - Email, course and repository URL (private).
  - Tag `v1.0-final`. No SHA appears in any file; the SHA is recorded in `docs/agent-runs/phase-17/commit.txt`.
  - Video: "PENDING — link added at submission".
  - Grader replay exercise: phase-03. The docs state it was not replayed.
  - Client version 2.1.285. Earlier versions and per-run model IDs were not recorded, and the docs say so.
- Model aliases were verified against the `model:` field of all 18 agent files. factory-engineer, code-reviewer and incident-responder use opus; the other 15 use sonnet. No discrepancy.
- The phase-03 report owners (dataset-engineer, domain-engineer) were verified.
- Checks: no 12-digit numbers; link check passed.
- Remaining `TODO(human)`, counted by the orchestrator with `grep -o`: 36 occurrences, all intentional.

  | File | Count | What they are |
  |---|---|---|
  | `docs/demo-script.md` | 15 | Narration (line 3 has two) |
  | `docs/agent-runs/phase-17/human-gate-draft.md` | 7 | The human writes `human-gate.md` |
  | `reports/releases/release-phase17-final.md` | 5 | Immutable release record |
  | `reports/releases/release-phase17-final.json` | 5 | Immutable release record |
  | `docs/agent-runs/phase-17/agent-report.md` | 2 | Evidence |
  | `docs/agent-runs/phase-13/repair-01-infra-i2-r1.md` | 1 | Historical evidence |

  README, deliverables, tool-versions, final-report and runbook have 0.
