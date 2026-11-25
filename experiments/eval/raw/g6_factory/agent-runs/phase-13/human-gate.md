# Phase 13 human gate

Ratified by Ahmad (project architect), 2026-11-06.

> Provenance: this file was adopted from the orchestrator's draft by Claude (advisor chat) at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict
**Phase 13 (reproducible build, deployment and experiment automation, plus the Phase 14 smoke-deploy preparation) is ACCEPTED** under D-05.

## Basis for acceptance (`gate-final.md`)
- `sbt -batch clean check`, run by the human in the foreground: EXIT=0 at 6:11:59 PM on 2026-11-06. core 494, storage 1461, crossModuleTests 1637, rag 666, services 183, hadoop 154, spark 106. The marker is FRESH.
- `bash scripts/check.sh --skip-sbt`:
  - Attempt 01: EXIT=5, a guard-selftest timeout only.
  - Repair 13-I2-R3 then added a selftest timeout of 2400 s.
  - **Attempt 02: every gate PASS, sbt SKIPPED, `PARTIAL`, EXIT=7.**
- **Reviews:**
  - Review 1 (13-I1 Terraform and IAM): APPROVE.
  - Review 2 (D1, S1, F1, I2): REQUEST_CHANGES (5 majors).
  - Review 3 (re-review of R1): REQUEST_CHANGES (2 majors).
  - **Review 4 (re-review of R2): APPROVE.**
- **Script fixtures:** 1079 passed, 0 failed (after R3). **Terraform:** bootstrap 32/0, dev 62/0, staging 5/0; checkov 912 passed, 0 failed (13-I2).
- **Tests:** contracts 226/0, loader adversarial 128/0 (13-T1).

## Spec gate (course-spec Phase 13)
| Gate item | Status |
|---|---|
| A clean checkout can run all non-cloud validation through the documented script | Met: `scripts/check.sh` (sbt gate plus attempt 02). |
| Terraform planning is reproducible and the plan checksum is archived | Script ready (`plan.sh`); the first real plan and its checksum come in the Phase 14 session. |
| Deployment cannot proceed without the documented human approval | Met: the checksum and manifest gates, the human-held credentials, and A-2. |
| Smoke tests exercise a real bounded collaboration query | Script ready; a live run is Phase 14 and needs decisions 1 and 2 below. |
| The same scripts are used in the README reproduction instructions and the final demonstration | The README reproduction section is still to do (documentation-engineer, before Phase 17). |

## What Phase 13 delivered
- **13-D1 (domain):** the core key `stores.embedding_dlq_url` (`SCHOLARCHAIN_EMBEDDING_DLQ_URL`).
- **13-I1 (infra, Terraform):**
  - Nova 2 Lite (`us.amazon.nova-2-lite-v1:0`) for synthesis and entity-resolution adjudication, with Haiku as a config-only switch-back;
  - exact-role SSO trust on tf-apply, tf-plan, ops-read and tf-cleanup (no MFA);
  - worker `sqs:GetQueueAttributes` on the DLQ only;
  - exact-key state grants;
  - the per-environment state bucket and KMS key in the bootstrap (`Environment=shared`, `prevent_destroy`, cleanup Denies), and live partial backends;
  - EMR at 5 instances and 20 vCPUs (fallback 4 and 16);
  - the dev-only smoke-token secret container with no value;
  - no budget import (D-03 item 5).
- **13-W1 (docs):** `integration-contract-v3`.
- **13-S1 (storage):** the loader mains `RunLoaderMain`, `GraphLoaderMain` and `VectorLoaderMain`, the bulk-load role wiring, and the exit-code table.
- **13-F1 (spark):** a real-Spark smoke fixture (synthetic "Testfixture" data) with a drift test.
- **13-I2 plus R1 to R3 (infra, scripts):**
  - the full `check.sh` (with the dataset gates, `PARTIAL` exit 7 and the selftest timeout);
  - `run-experiment.sh` (an exact per-step allowlist, the template bound to HEAD and its checksum, the `input_sha256` binding, USD 10, 5 instances and 100 clients);
  - `archive-evidence.sh` (confined sources, credential scan of the staged copies);
  - `load-fixture-prepare` and `load-fixture-start`;
  - the smoke test on the SSO profile;
  - loader entryPoints;
  - the EMR adjudication variables exposed;
  - state bucket name and `sso_account_id` checks;
  - the `Contract` tag at v3.
- **13-T1 (test):** Phase 13 contract pins and loader adversarial tests.
- **Runbook:** `smoke-deploy-runbook.md` (Git Bash only; the Session Manager plugin; the bootstrap state migration S1b; cost estimates).

## Decisions made during this phase (`decisions.md`)
- D-01: the operating rules carry over.
- D-02: the 16 pending Phase 12 items.
- D-03: answers and go (with the D-02 item 10 amendment).
- D-04: the sbt gate green; check.sh attempt 01 and the timeout fix.
- D-05: check.sh attempt 02 green; Phase 13 accepted.

## Open human decisions (carried to Phase 14; items 1 and 2 block a complete fixture load)
1. **Parquet reader route:** (a) a dependency (recommended) or (b) a JSON-lines export.
2. **B10 IAM read:** `s3:GetObject` and `s3:ListBucket` on `graph/env=<env>/scope=<scope>/*` for `run_loader` and `vector_loader` (escalation rule 3).
3. Manifest-only approval of pipeline steps.
4. The `template_sha256=` token form.
5. The per-environment state bucket and key (a 13-I1 deviation).
6. The fixture size, 463 KB against the ~200 KB target.
7. The `--approval-ref` equality rule.
8. Pin the CI action SHAs (a TODO in `.github/workflows/check.yml`).

## Accepted residuals and exceptions
1. **Nothing is verified live:** no plan, apply or AWS call in this phase. The bootstrap counts (about 43 adds) are counted from the code. Unverified: the `env:/*` list permission, the SSO role path, and KMS propagation at the first apply.
2. **The graph and vector loaders exit 8** until a Parquet reader exists.
3. **Approval-file windows:** review 4 m1 (microsecond write-then-hash windows in prepare; the runner compares only part of the bundle, with start's hard limits as the bound).
4. **Archive content:** review 4 m2 (ignored content below `tests/` can enter an archive; it is still credential-scanned).
5. **Hadoop `DblpEntitiesLexerSpec`:** failed once in an agent's `sbt check` on a `/tmp/hadoop` staging-ownership collision; green in the human's gate.
6. **Carried over:** the Phase 12 residuals (live adapter behaviour, the lexical human-only guard, standard SQS semantics, R1-R9, staging never applied).

## Backlog
- **storage-engineer:** review 2 m5 (`assume` in `SmokeFixtureLoadSpec`); m6 (the vector role reference); SQS and DLQ adoption; the Parquet reader after decision 1.
- **domain-engineer:** a vector-loader role key (m6); optionally `RuntimeProfile.Loader`; the earlier keys (DynamoDB call timeout, planner model, API-key cache).
- **infra-engineer:** review 4 m1, m2, n4, n5; B10 after decision 2; the CI action SHAs.
- **documentation-engineer:** the README reproduction section.
- **factory-engineer:** the earlier backlog (lock helper, guard over-blocks, the rule-6 thresholds against USD 50).
- **test-engineer:** the 4 symlink fixtures on Linux.

## Process incidents (disclosed)
- **13-I2 used python and `sed -i`, and R1 used one `sed -i`, for edits instead of Edit** (owned `scripts/**` and `infra/terraform/**` files only).
- **13-S1 ran a full `sbt check` itself** (it failed in hadoop, and the marker was not refreshed).
- **The sbt lock was held for hours** by one agent's `sbt check`; other agents waited and removed no lock.
- **Stray idle Python processes** were left by 13-T1 and an earlier agent; they touch no files.
- **The harness flagged review 3** for instruction-shaped text (a `settings.local.json` mention); it was a finding, not acted on as an instruction.
- **No manual source edits** by the human or the orchestrator.

## Artifact classification
- **Agent-generated:**
  - `modules/core/**` (domain);
  - `modules/storage/**` (storage);
  - `modules/spark/src/test/**` (spark);
  - `tests/**` (test);
  - `infra/terraform/**`, `scripts/**` and `.github/workflows/check.yml` (infra);
  - `docs/integration-contract.md` (documentation).
- **Orchestrator-assembled evidence:** `docs/agent-runs/phase-13/*.md`, except the human decisions recorded in `decisions.md`.
- **Human-authored:** the decisions in `decisions.md`; `human-gate.md` and `commit.txt` (still to be written).
- **Human manual actions:** the foreground gate runs only. There is no AWS change in this phase.

## Ratification

I, Ahmad, ratify Phase 13 of ScholarChain (reproducible build, deployment and experiment automation, plus the Phase 14 smoke-deploy preparation) as complete: the sbt gate passed (EXIT=0, marker fresh) and check.sh attempt 02 passed every gate with sbt skipped (PARTIAL, EXIT=7). The README reproduction section and the eight open decisions carry into Phase 14. The remaining risks above are accepted as known, not resolved.

Accepted commit hashes: recorded in `commit.txt`.
