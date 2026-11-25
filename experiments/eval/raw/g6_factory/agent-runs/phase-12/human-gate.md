# Phase 12 human gate

Ratified by Ahmad (project architect), 2026-11-05.

> Provenance: this file was adopted from the orchestrator's draft by Claude (advisor chat) at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict

**Phase 12 (the 12c operational scripts, plus the real AWS adapters pulled forward from Nov 12-14) is ACCEPTED** under D-06. The gate was green on the first attempt.

## Basis for acceptance

- **Gate (`gate-final.md`):**
  - `sbt -batch clean check`, run by the human in the foreground, gave EXIT=0 at 3:29:18 AM on 2026-11-05.
  - 4658 tests succeeded, 0 failed, exactly 1 canceled (A7).
  - Per block: core 491, entity resolution 154 (1 canceled), spark 99, hadoop 154, services 183, storage 1414, crossModuleTests 1497, rag 666.
  - The marker is FRESH (03:29:17) and was written by this run. No `RequiresAws` test ran.
- **Infra checks** (12c-3, rerun by the orchestrator on 2026-11-05):
  - checkov: 892 passed, 0 failed, 116 skipped.
  - Script fixtures: 664 passed, 0 failed, with shellcheck clean at warning level.
  - `terraform test`: bootstrap 17/0 (12c-2b), dev 46/0, staging 5/0. tflint clean.
- **Reviews:**
  - App track: review 1 (A0-A3) APPROVE; review 5 (A4-A7, A6, D-K) REQUEST_CHANGES (M1); review 6 (focused re-review of M1 and m1) **APPROVE**.
  - Infra track: review 2 (12c) REQUEST_CHANGES (M1-M3); review 3 (re-review of 12c-R1) **APPROVE**; review 4 (12c-2b) **APPROVE**.
  - Constitutional: F-12-1 (amendment A-2). The orchestrator replayed the checks: selftest 537/0, the validator passes, and the patch sha256 matches. **A-2 needs separate ratification (below).**

## What Phase 12 delivered

- **Infra track 12c** (infra-engineer): `scripts/plan.sh`, `deploy.sh` (human-only `apply`, and a read-only `verify`), `package.sh`, `smoke-test.sh`, `rollback.sh`, `run-bounded-pipeline.sh` (`prepare` then `start`) and `cleanup.sh` (`inventory`, `plan`, human-only `empty-buckets` and `apply`, and `report`), plus `scripts/lib/**`, the stub fixture suite and `scripts/pipeline-input-template.{json,md}`. Terraform:
  - the budget moved to `bootstrap/` (D-02 item 4);
  - SSO-only trust on tf-apply;
  - the new `tf-plan` and `ops-read` roles;
  - `s3vectors:ListTagsForResource` for the vector reader and loader;
  - the bulk-load role ARN set on the loader task;
  - `snapshot_label` set on the api task;
  - EMR capped by vCPUs.
- **App track** (storage-engineer, service-engineer, domain-engineer, test-engineer):
  - reusable contract suites (A1);
  - real adapters for DynamoDB (A2), S3 and S3 Vectors (A3), Neptune through `neptunedata` with SigV4 (A4), and SQS, Titan InvokeModel and Secrets Manager (A5);
  - a model-aware Anthropic `thinking` field;
  - a runnable services `Main` over the real ports, with one retry layer per port (A6);
  - the core keys `stores.neptune_bulk_load_role_arn` (D-K) and `services.snapshot_label` (D-S);
  - cross-module guard pins (A7, A7b, A7c, T-S).
- **Every live spec is written and not run** (`RequiresAws`, opt-in variables). No agent made an AWS call.

## Decisions made during this phase (`decisions.md`)

- **D-01:** the operating rules carry over, and work runs on two tracks.
- **D-02:** the deploy split, the rollback rule, `package.sh`, the budget move, the new dependencies.
- **D-03:** the spike plan, M1 permissions, the SSO trust, the identities, Windows `cygpath`, the EC2 quota.
- **D-04:** the Titan result, and the change from Haiku to Nova Lite.
- **D-05:** the M1 snapshot label, and the m1 bulk-load fix.
- **D-06:** gate green, phase accepted.

## Items the human asked to record

1. **The C-8 amendment, from Haiku to Nova Lite (D-04 items 2 to 4).**
   - Claude Haiku 5.5 is still denied on the new account; the use-case form has been submitted.
   - Synthesis moves to Amazon Nova Lite. This is configuration only (`models.synthesis_model_id`), with Haiku kept as a config-only switch-back.
   - `BedrockLlmPort` now sends Anthropic's `thinking` field only to Anthropic model IDs (A5).
   - **Still open:** the exact model ID. The orchestrator recommends `us.amazon.nova-2-lite-v1:0`, because the card for Nova Lite v1, `amazon.nova-lite-v1:0`, says "EOL no sooner than Dec 05, 2025", a date already past. The contract C-8 text waits for that ID, and Part B has not been run.
2. **Spike Part A results** (D-04; the human ran it in the foreground with profile `scholarchain`):

   ```
   CALL 1 EXIT=0, CALL 2 EXIT=0
   TITAN call 1: dim=1024 norm=1.000000 inputTextTokenCount=9
   TITAN call 2: dim=1024 norm=1.000000 inputTextTokenCount=10
   ```

   C-8 is confirmed for Titan: `amazon.titan-embed-text-v2:0` through InvokeModel, 1024 dimensions, normalized. **Disclosure (escalation rule 8):** Part A used the human's SSO AdministratorAccess profile, not the least-privilege spike profile (a D-03 item 1 deviation).
3. **The 16-vCPU quota and its fallback (D-03 item 10).**
   - The On-Demand Standard vCPU quota is 16 in us-east-1; 64 has been requested and is pending.
   - EMR now defaults to 4 instances and at most 16 vCPUs (`emr_max_vcpus`, 4-64, validated by a vCPU table).
   - The demo host (t3.nano, 2 vCPUs) shares the quota, so 16 + 2 is over the limit. Mitigation: stop the host during pipeline runs, or set `emr_max_total_instances = 3`.
   - The pipeline's `--approved-instances` must equal the deployed maximum.
4. **SSO trust policy (D-03 item 3).**
   - There is no MFA condition on tf-apply, because Identity Center sessions may lack `aws:MultiFactorAuthPresent`.
   - tf-apply, tf-plan and ops-read trust only the human's Identity Center role: Principal = the account root, with `ArnLike aws:PrincipalArn` = `arn:aws:iam::<account>:role/aws-reserved/sso.amazonaws.com/AWSReservedSSO_<permission set>_*`.
   - tf-cleanup keeps its MFA trust. **Its lock-out risk is still open (pending item 3).**
   - Review 4 m2: the trailing `*` also matches a `<permission set>_Something` set. Tighten it before the first bootstrap apply.

## Accepted residuals and exceptions

1. **Live behaviour is unverified everywhere.** Each adapter has a live-check list in its agent report (06, 10, 11, and reports 04 and 05 for A2 and A3), including:
   - real DynamoDB condition, `ALL_OLD` and transaction codes;
   - S3 checksums and 409 behaviour;
   - S3 Vectors filter, paging and order;
   - Neptune `MERGE` with a parameter `~id`, compare-and-set under contention, the bulk loader's empty-cell (Q1) and Double (Q2) handling, and a concurrent `StartLoaderJob` with `queueRequest = false`;
   - SQS codes and approximate counts;
   - Secrets Manager.
2. **The human-only gate is lexical** (A-2 residuals 25-28). A renamed script copy, a run-time subcommand, or a pty from a program can bypass the guard. The real control is the human-held apply and cleanup credentials.
3. **Approval-file TOCTOU (12c-R1).** A process running as the same user can still write into the private copy between the copy and its use. The window is narrowed by the final re-hash.
4. **ops-read may read the Terraform state** (pending item 13). The stack holds no secret values (review 4).
5. **Standard SQS is not the fake queue.** It cannot recognise a duplicate across calls, cannot tell a spent receipt from a live one, and gives approximate counts. The worker must not be wired to SQS until review 5 m3 is closed.
6. **`/readyz` stays green while the API key secret is unreadable.** Authenticated routes then fail closed with 503 (review 5 m5 judged this acceptable).
7. **The bounded pipeline cannot run end to end** (report 09). There are no loader entry points, no published Spark settings file, no entity-resolution step, and no Hadoop parameter defaults. This is pending the smoke-deploy scope (item 7).
8. **Four symlink-refusal fixtures are skipped on Windows** (D-03 item 9: backlog, to run on Linux).
9. **Plaintext and IAM residuals R1-R9 and the staging-never-applied rule** carry over from Phase 11, unchanged.

## Scope deviations

- **The real adapters were pulled forward** from Nov 12-14 into Phase 12 (D-01).
- **Synthesis model:** Haiku is replaced by Nova Lite (D-04). Part B is not yet run.
- **package.sh** was pulled into 12c (D-02 item 3).
- **Constitutional change A-2** (F-12-1) was made during the phase. It is live and **pending ratification**.

## Process incidents

- **Two agents stalled** (stream watchdog; 12c-2 and A3). Both were resumed with their context, and nothing was lost.
- **Lock removal:** one agent (domain-engineer, D-K) ran `rmdir` on the sbt lock after its own `mkdir` failed, removing a lock another session held. A concurrent sbt then hit a pipe-lock error. Work orders now use `mkdir L && { ...; rmdir L; }`.
- **Guard over-blocks**, logged in `decisions.md`: prose in heredocs, `Secrets*` globs, `each.key`, variable paths, and a double `cd`. Agents used the Write and Edit tools instead. No refused command was retried as a variant.
- **QuerySpec timing flake:** once in S-A's targeted run; not in the gate.
- **No manual source edits** by the human or the orchestrator.

## Backlog

- **storage-engineer:**
  - review 1 m1 (per-call transaction token), m2 (prefer the S3 checksum over metadata), m3 (an `SdkDynamoStore` contract over a model wire), n5 (oversize size);
  - review 5 m2 (graph per-attempt timeout), m3 (worker guards before SQS: ordered dead letters, exact depth), m4 (partial batch classification), n1 (Anthropic application-profile ARNs), n2 (Titan bound after buffering);
  - review 6 m1 (keep the status-read cause);
  - wire `NeptuneAdapters.loader` to `stores.neptune_bulk_load_role_arn`, and add **loader entry points** (if smoke-deploy scope (b) is chosen);
  - the A4 Q1 empty-string rule (if live Q1 confirms it);
  - streaming inventory;
  - 3 older files with CR bytes.
- **service-engineer:** review 5 m5 (key-store refresh off the request path, plus a metric), review 6 n3 (the env-read guard must not pass vacuously).
- **infra-engineer:**
  - review 2 m3-m8 and n1-n3;
  - review 4 m1 (bind the outputs into the pipeline bundle), m2 (exact SSO suffix, **before the bootstrap apply**), m3 (state read only on `terraform.tfstate`), n1 and n2;
  - review 6 n2 (sorted and distinct `snapshot_label` check);
  - scratch test resources for the live specs;
  - the `rollback.sh` and `cleanup.sh` header wording.
- **domain-engineer:** review 5 n3 (vector reader key), a planner model key, a DynamoDB call-timeout key, a DLQ URL key (if approved), API-key cache keys.
- **documentation-engineer:** C-8 Nova (after the ID); the API-key secret format in contract section 8 (if approved); the stale text in 3.3 and 4.1; the v3 label (if approved).
- **test-engineer:** the 4 symlink fixtures on Linux; the Phase 11 backlog.
- **factory-engineer:** ratification or rework of A-2; a lock helper; the over-blocks above; the D-10 rule written into the agent files; the escalation rule-6 thresholds restated against USD 50.
- **build-engineer:** a live-test sbt profile; a LF rule for `.gitattributes` and `.gitignore` themselves.

## Evidence reviewed

- `decisions.md` D-01 to D-06; `spike-runbook.md` and `spike-runbook-part-b-nova.md`.
- Agent reports 01-11; test reports 01-02; repair 01; review reports 01-06; `gate-final.md`.

## Artifact classification

- **Agent-generated:**
  - `modules/core/**` (domain), `modules/storage/**` (storage), `modules/services/**` (services), `tests/**` (test);
  - `build.sbt`, `.gitignore`, `.gitattributes` (build);
  - `docs/integration-contract.md` (documentation);
  - `infra/terraform/**` and `scripts/**` (infra);
  - `CLAUDE.md`, `docs/agents.md`, `.claude/**` (factory; A-2, pending ratification).
- **Orchestrator-assembled evidence:** `docs/agent-runs/phase-12/*.md`, except the human decisions recorded in `decisions.md`.
- **Human-authored:** the decisions in `decisions.md`; `human-gate.md` and `commit.txt` (still to be written).
- **Human manual actions outside agents (disclosed):**
  - the AWS SSO profile;
  - the manual USD 50 budget (a console change outside Terraform; see pending item 10);
  - the Bedrock use-case form;
  - the EC2 quota request;
  - installing shellcheck, checkov, tflint and Docker;
  - spike Part A with the admin profile.

## Ratification

I, Ahmad, ratify Phase 12 of ScholarChain (Terraform infrastructure, the 12c scripts, and the real AWS adapters, all validated locally; nothing planned or applied) as complete, together with constitutional amendment A-2 (deploy-engineer narrowed to verify; human-only apply and cleanup steps and pty wrappers denied). Ratified with it: the C-8 amendment from Claude Haiku to Amazon Nova 2 Lite (Haiku access denied on the new account; Haiku remains a config-only switch-back), spike Part A on Titan V2 run with my SSO admin profile, the SSO-only trust on the human-operated roles, and the 3-instance EMR size until the 64-vCPU quota is approved. The remaining risks above are accepted as known, not resolved.

Accepted commit hashes: recorded in `commit.txt`.
