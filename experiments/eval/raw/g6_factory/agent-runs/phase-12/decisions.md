# Phase 12 decisions log

Assembled by the orchestrator. Each entry quotes the human's own message in the Phase 12 orchestrator session or restates it closely. This file records decisions. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-11-03): operating rules carry over; two tracks pulled forward; the 9e spike

**Context.** Phase 11 is committed as `c7aff45` (hash record `e4b80eb`). The Phase 12b Terraform is committed separately as `b2c5714` (reviewed; never planned or applied). The project is ahead of schedule.

**Decision (human, verbatim in substance):**

1. **Operating rules carry over unchanged:**
   - the Phase 8 D-02 operating rules (as restated in `phase-11/decisions.md` D-01 item 1): one code-reviewer pass per phase step; only critical, major and security findings block; minors and nits go to the backlog; re-review only after a major fix; a focus list of 3 to 5 items per review work order; a targeted `testOnly` plus a probe after every dispatch, and one foreground `sbt -batch clean check` per phase; parallel tracks only for disjoint owners, with at most one sbt/JVM at a time; `docs/integration-contract.md` is the shared cross-track contract and changes need the human's approval; stop only for reserved decisions, usage limits (no auto-continue), or the gate;
   - the Phase 11 D-10 standing rule: a repair that touches messages, routes or wire formats re-runs its contract suites (the affected module's `crossModuleTests` `contracts.*` suites, plus any suite that pins the changed text) before it reports.
2. **Two tracks, pulled forward because the project is ahead of schedule.**
   - **Infra track, 12c.** The six scripts `plan`, `deploy`, `rollback`, `smoke-test`, `run-bounded-pipeline` and `cleanup`, per course-spec Phase 12 and 13, against the reviewed Terraform.
     - Cleanup must fully tear down dev, with an explicit confirmation, and print what it removed and what remains.
     - No AWS calls and no plans. The scripts are validated with shellcheck and dry-run modes only.
   - **App track: the real AWS adapters** (gap 3, pulled forward from Nov 12-14):
     - S3;
     - DynamoDB, including `ReturnValuesOnConditionCheckFailure=ALL_OLD`, `AttributeAtMost` as `#a <= :v`, TransactWrite for the EntityLinkCache mirror pairs, and the RunPointer atomic conditional write;
     - Neptune: openCypher over HTTPS with SigV4; `CredentialedGraphTarget`; the `ScopeClaim` and `RunPointer` nodes;
     - S3 Vectors;
     - SQS;
     - Bedrock: Titan through InvokeModel and Haiku through Converse.
     - Each adapter passes the existing fake contract traits. Live tests sit behind `RequiresAws` and are never run by `sbt check`.
     - Plus the runnable services `Main`, wired to the real adapters.
   - **The 9e Bedrock spike.** The orchestrator prepares the exact command, the console steps, the expected output and a USD 5 cap. The human runs it in the foreground.
3. **Next step:** the orchestrator proposes the split for both tracks and any open questions, then waits for the human's go.
4. **Targets:** 12c by Nov 7; adapters by Nov 10; smoke deploy Nov 12-14.

**Orchestrator notes (not human decisions).**
- At session start the `aws-api`, `github` and `terraform` MCP servers failed to connect (timeout, connection closed).
- `shellcheck` and `bats` are not on PATH (read-only `which`, 2026-11-03). terraform is at `C:/Terraform`.
- The Phase 9 runbook `phase-09/spike-runbook.md` and the harness (`tests/integration/.../BedrockSpikeLiveSpec.scala`, `BedrockSpike.scala`) already exist; the no-AWS `BedrockSpikeHarnessSpec` ran green in the Phase 11 gate (D-10).
- Existing pinned SDK artifacts (`build.sbt:124-130`, `Versions.awsSdk = 2.55.8`): `s3`, `dynamodb`, `s3vectors`, `neptunedata`, `bedrockruntime`, `apache-client`. SQS and Secrets Manager artifacts are not yet dependencies.

## D-02 (2026-11-03): answers to the plan questions; go

**Context.** The orchestrator's proposed split for both tracks and eight open questions, reported in-session on 2026-11-03.

**Decision (human, verbatim in substance):**

1. **`deploy.sh` is split.** The apply step is run by the human in the foreground. The verify step is run by deploy-engineer.
2. **Rollback** re-plans with the last good image tag through the same checksum gate, and is approved each time. No direct `ecs update-service`.
3. **`package.sh` is pulled into 12c** (build, image push to ECR, job jars to S3), separate from deploy.
4. **The budget moves to `bootstrap/`,** so a full cleanup never removes it.
5. **The human installs shellcheck** (choco).
6. **Approved:** `software.amazon.awssdk:sqs` and `software.amazon.awssdk:secretsmanager` at 2.55.8. The Secrets Manager adapter lives in storage.
7. **Keep the "one load per scope at a time" rule.** The Neptune load lease stays in the backlog.
8. **Yes:** add 1-2 Titan InvokeModel calls to the spike, within the USD 5 cap, and confirm 1024-dimension output.
9. **Go** with both tracks as proposed. The orchestrator prepares `phase-12/spike-runbook.md` and tells the human when it is ready; the human runs it before A5. Stop on usage limits.

**Orchestrator routing (not human decisions).**
- Dispatched in parallel (disjoint owners; only build-engineer uses sbt, under the lock): 12c-1 (infra-engineer; with item 4, the budget move, as a Terraform change in the same track) and A0 (build-engineer). A1 (storage-engineer) follows A0.
- **Item 8, mechanism.** The Titan adapter is built in A5, after the spike. So the Titan calls in the spike are made by the human with the AWS CLI (`aws bedrock-runtime invoke-model`), outside the sbt harness, and counted against the same USD 5 cap. No harness change is needed.

**D-02 progress.**
- **Spike runbook:** `phase-12/spike-runbook.md` is ready (2026-11-03). Part A: 2 Titan InvokeModel calls with the AWS CLI, with a USD 0.01 reserve. Part B: the unchanged Phase 9 harness with `SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99`, so A + B stay within USD 5. The IAM policy adds one In-Region statement for `amazon.titan-embed-text-v2:0`. The orchestrator checked read-only that the harness parses a decimal cap (`BedrockSpike.scala:85-100`, `BigDecimal`, at most 5).
- **12c-1 (infra-engineer) and A0 (build-engineer):** dispatched in parallel.
- **A0 (build-engineer):** done (`agent-report-01-build-a0.md`). `sqs` and `secretsmanager` added to storage at 2.55.8; storage compile, services assembly and the confinement spec (5/0) pass. Diff verified by the orchestrator (5 lines). **A1 (storage-engineer)** dispatched.
- **Backlog (build-engineer), seen by the orchestrator:** git warns that the `*.tftest.hcl` files will get CRLF on checkout. `.gitattributes` has `*.tf text eol=lf` but no `*.hcl` rule (and none for `.tflint.hcl`).
- **A1 (storage-engineer):** done (`agent-report-02-storage-a1.md`). storage 1158 passed, 0 failed (+15, additive); scalafmt passes; test sources only (orchestrator-verified). **A2 (storage-engineer)** dispatched.
- **12c-1 (infra-engineer):** done (`agent-report-03-infra-12c-1.md`).
  - Four scripts plus shared helpers. Fixtures 182 passed, 0 failed.
  - terraform fmt, validate and test pass (bootstrap 9, dev 34, staging 5).
  - The budget moved to the dev bootstrap, with IAM removals only.
  - shellcheck is BLOCKED-ON the human.
  - The orchestrator verified that only `infra/terraform/**` and `scripts/**` changed.
  - Items for the human: the identity for verify and smoke-test, the smoke token secret, the ops directory, the deploy-engineer grant, and the IAM removals.
- **12c-2 (infra-engineer)** dispatched: rollback, run-bounded-pipeline and cleanup.
  - **Orchestrator design choice for cleanup (to be confirmed by the human):** cleanup splits the same way deploy does (D-02 item 1). A read-only `inventory` step may be run by an agent. The destructive step is terminal-gated, human-only, confirmed by a typed token, and runs under the MFA cleanup role.
- **A2 (storage-engineer):** done (`agent-report-04-storage-a2.md`). storage 1198 passed, 0 failed (+40); confinement 5/0. The live spec is written and not run; it needs two scratch test tables (infra) and a human-approved run. The RunPointer CAS moves to A4 (Neptune). Open: an `AccessDenied` StorageError case (orchestrator: leave as `InvalidArgument` for now, backlog; it would touch exhaustive matches in rag and services). **A3 (storage-engineer)** dispatched: S3 and S3 Vectors.
- **Process incident (2026-11-04):** 12c-2 and A3 both stalled ("no progress for 600s", stream watchdog). A2's stall notice came after its final report had already arrived, so A2 is unaffected. State checked read-only: 12c-2 had written only `scripts/rollback.sh`; A3 had written nothing; the sbt lock was free; only the Metals JVMs were running. Both agents were resumed with their context, not restarted.
- **A3 (storage-engineer):** done after one resume (`agent-report-05-storage-a3.md`). storage 1279 passed, 0 failed (+81); confinement 5/0; the A1 contract suites pass unchanged over the real adapters on wire models. **Found an IAM gap:** the reader and loader roles need `s3vectors:ListTagsForResource` on the index ARNs (the scope claim lives in tags). This is a contract change (human approval) and an IAM change (escalation rule 3), so it goes to the human before any routing.
- **Orchestrator routing:** code-reviewer pass 1 over A0-A3 and **A4 (storage-engineer, Neptune)** dispatched in parallel. The reviewer is read-only and uses no sbt; the review scope is the A1-A3 files, which A4 does not edit.
- **Review 1 (A0-A3):** **APPROVE** (`review-report-01-app-a0-a3.md`), with 0 critical, 0 major, 4 minor and 1 nit. These go to the storage-engineer backlog under D-01. For Q1, the orchestrator checked read-only that all 236 test names in the changed specs at `b2c5714` still exist; the one exception is a reported rename. Q6 (retry layering) goes on the A6 review focus list.
- **A4 (storage-engineer):** done (`agent-report-06-storage-a4.md`).
  - storage 1343 passed, 0 failed (+64). Confinement 5/0.
  - The A1 read and write contracts pass over the real adapter code.
  - RunPointer compare-and-set is one statement, atomic under Neptune's documented transaction model (not verified live).
  - The `ScopeClaim` node is written with MERGE ON CREATE.
  - Bulk load through `StartLoaderJob`, with bounded polling.
  - Q1 (an empty CSV cell treated as absent) could make every rerun reload the data. It is a live check.
- **Config gap (orchestrator check):** Terraform has a separate cluster-associated bulk-load role (`modules/neptune/main.tf:101`). A core key is needed for it, with an ECS environment variable and a contract section 5 entry, which needs the human's approval. Asked of the human together with the A3 `ListTagsForResource` item.
- **A5 waits for the human's spike (D-02 item 9).** **A7 (test-engineer)** dispatched now (disjoint owner, under the sbt lock).
- **12c-2 (infra-engineer):** done after one resume (`agent-report-07-infra-12c-2.md`). Fixtures 471 passed, 0 failed; shellcheck at warning level is clean (the human installed it). The agent lowered the runner's shellcheck level from style to warning, and fixed a 12c-1 CR check that never ran. Open items: the pipeline input template has no owner; a read-only identity for inventory, verify and smoke-test (IAM, escalation rule 3); the agent's own design additions (`prepare`/`start` approval bundle, `--accept-remaining`) need the human's confirmation.
- **Orchestrator routing:** code-reviewer pass on 12c (12c-1 and 12c-2 together, `scripts/**` and the budget-move Terraform) dispatched. It runs in parallel with A7, because the reviewer is read-only and uses no sbt.
- **A7 (test-engineer):** done (`test-report-01-a7.md`). The contracts package passes 207 of 207, including the new guard suites. No production defect was found. The pins are tight on purpose: A5 must add its new wire methods and SQS/Secrets Manager builders to the pinned lists, inside `tests/**` (a test-engineer follow-up after A5).
- **Review 2 (12c):** **REQUEST_CHANGES** (`review-report-02-infra-12c.md`): 3 major (M1 and M2 security), 8 minor, 3 nit.
  - M1: the human-only gates rest on a TTY test that an agent can fake.
  - M2: approval artifacts are open to TOCTOU.
  - M3: the cleanup report says REMOVED when an inventory section failed.
  - Q2 was confirmed by the orchestrator: the bootstrap diff is removals only.
- **Orchestrator routing (not human decisions):**
  - **12c-R1 (infra-engineer)** is dispatched for M2 and M3, plus the script side of M1 (no TTY-as-human claims; separate the plan and apply identities).
  - m1 and m2 are folded in. They are the same integrity class as M2: the stateful-actions gate can be skipped by editing an unhashed manifest, and the empty-buckets inventory is unbound. The reviewer's M2 fix ("read every gate value from the private copy") covers them.
  - m3 to m8 and n1 to n3 go to the backlog. The human may overrule the folding of m1 and m2.
  - **M1, constitutional and permission side (factory-engineer):** narrowing deploy-engineer to `verify`, and deny or guard rules for `deploy.sh apply`, `cleanup.sh apply/empty-buckets` and pseudo-terminal wrappers, plus selftest rows (Q1). This is a constitutional change and a permission/hook rule change (escalation rules 1 and 3), so it goes to the human first. Not dispatched.
  - **M1 IAM option:** MFA on the apply role's trust policy (escalation rule 3). Goes to the human.
- **12c-R1 (infra-engineer):** done (`repair-01-infra-12c-r1.md`). Fixtures 591 passed, 0 failed; shellcheck at warning level is clean. M2, M3, m1, m2, the script side of M1, m7 and part of m6 are closed. The 4 symlink cases were SKIPPED on Windows (the host cannot create symlinks) and must run on Linux or macOS. New approval input: `--approved-manifest-sha256`.
- **Orchestrator correction (review 2 M1):** the earlier entries above, and archived reports 03 and 07, describe the terminal check as the human channel. That is wrong. The terminal check is a speed bump only. The controls are the human-held apply and MFA-cleanup credentials and the agent permission rules (M1, pending the human). The D-02 decision text itself is unchanged.
- **Focused re-review of review-2 M1 (script side), M2, M3, m1 and m2** dispatched (code-reviewer).
- **Re-review (review 3):** **APPROVE** for the 12c script side (`review-report-03-infra-12c-rereview.md`): 0 critical, 0 major, 0 minor, 1 nit (backlog).
  - Open evidence items: Q-a, the 4 symlink fixtures on Linux or macOS; Q-b, `file://` under MSYS for a native `aws.exe`; Q-c, the real plan rendering.
  - 12c is done on the script side. The permission half of M1 waits on the human.
- **Guard over-block (orchestrator, for factory-engineer):** a heredoc that archived this report was refused as `terraform-apply-destroy` because the prose mentions the word (residual 10). The file was written with the Write tool instead.

## D-03 (2026-11-04): spike plan; M1; identities; contract additions; Windows; EC2 quota

**Context.** The orchestrator's consolidated list of open decisions after review 3, reported in-session on 2026-11-04.

**Decision (human, verbatim in substance):**

1. **Spike.**
   - The human runs Part A (Titan, 2 calls) with `AWS_PROFILE=scholarchain`, the human's SSO admin profile, in the foreground. This is recorded as a deviation from the least-privilege profile in the runbook.
   - Part B runs only if Claude Haiku is approved. The Anthropic use-case form is submitted, and access is currently denied on the new account.
   - If access is still denied, adapt Part B for Amazon Nova Lite (Converse; model ID, prices and prompts), and the human runs that instead.
   - **Hold sbt dispatches until the human reports the TITAN and SPIKE lines.**
2. **The M1 permission side is approved** (factory-engineer, constitutional): deploy-engineer narrowed to `verify`; deny or guard rules for `deploy.sh apply`, `cleanup.sh apply`, `cleanup.sh empty-buckets` and pseudo-terminal wrappers.
3. **No MFA condition on the tf-apply trust policy.** Identity Center sessions may lack `aws:MultiFactorAuthPresent` and would lock the human out. Instead, the role trusts only the human's Identity Center role, `arn:aws:iam::<account>:role/aws-reserved/sso.amazonaws.com/AWSReservedSSO_AdministratorAccess_*`.
4. **Approved:** `s3vectors:ListTagsForResource` for the vector reader and loader roles, and a core key for the Neptune bulk-load role ARN.
5. **infra-engineer adds `scholarchain-dev-tf-plan` and a read-only verify/inventory role to Terraform,** each trusted only by the human's SSO role.
6. **infra-engineer owns the pipeline input template.**
7. **Confirmed:**
   - the pipeline `prepare`-then-`start` bundle, where approval means the human's approval of the exact checksum in the work order;
   - `cleanup --accept-remaining`.
8. **The smoke-test token:** the human sets its value manually. **The ops directory moves to `.ops/`** (git-ignored).
9. **Windows:** infra-engineer converts the pipeline input path with `cygpath -w` under MSYS (the fail-safe stays). The symlink fixtures go to the backlog and run on Linux later.
10. **EC2 quota.** The On-Demand Standard vCPU quota is 16 in us-east-1; the human has requested 64 (pending). The EMR cluster must also run within 16 vCPUs as a fallback (for example 1 primary plus 3 core instances of 4 vCPUs each), configurable by variable (infra-engineer).

**AWS setup status (human, recorded):**
- SSO profile `scholarchain`: AdministratorAccess, us-east-1, `sts` OK.
- S3 Vectors confirmed in us-east-1. No buckets created.
- Titan V2 is auto-enabled on first use.
- A manual USD 50 budget is set.
- Docker, checkov, tflint and shellcheck are installed.
- Agents never use this profile. The human runs every AWS command.
- Stop on usage limits.

**Orchestrator notes (not human decisions).**
- **Manual budget versus D-02 item 4.**
  - The bootstrap creates `scholarchain-project-budget`, named `${var.project}-project-budget` (`modules/foundation/main.tf:26`).
  - If the manual budget has the same name, the bootstrap apply fails on the name. If it has another name, the account ends up with two budgets.
  - The manual budget is also a console change outside Terraform (escalation rule 8: disclose it in `human-gate.md`).
  - Options for the human: import it into the bootstrap state, delete it before the bootstrap apply, or set `create_budget = false` and keep it manual. Asked; nothing is routed.
- **Item 3, mechanism.** IAM does not allow a wildcard in a trust Principal. infra-engineer is to implement it as the account principal plus an `ArnLike` condition on `aws:PrincipalArn`.
- **Item 4, key name.** The orchestrator fixes the name so infra and domain can work in parallel: `stores.neptune_bulk_load_role_arn` with the environment variable `SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN`. domain-engineer implements the key once sbt is free.
- **Item 1.** Adapting Part B for Nova Lite needs a code change. `BedrockLlmPort` sends Anthropic's `thinking` field by default, and the harness and prices are Haiku-specific. It also needs sbt, so it waits for the human's Part A report and Haiku status.
- **Dispatched now, all without sbt (disjoint owners):**
  - factory-engineer: M1 (item 2);
  - infra-engineer 12c-2b: items 3, 4 (IAM), 5, 6, 8 (script default), 9 and 10, plus the ECS environment variable for the bulk-load key;
  - documentation-engineer: contract amendments for item 4;
  - build-engineer: `.ops/` in `.gitignore`, and the `*.hcl` LF rule in `.gitattributes` (backlog). File edits only, no sbt.

**D-03 progress.**
- **B-12-1 (build-engineer):** done. `/.ops/` added to `.gitignore` (line 43; `git check-ignore -v .ops/x` matches). `*.hcl text eol=lf` added to `.gitattributes`, and the A-1 lines are unchanged. All 11 tracked `.hcl` files are LF in the index and the working tree. No sbt was run, and nothing was renormalized. Diff verified by the orchestrator.
- **DOC-12-1 (documentation-engineer):** done. Contract 7.1 and 7.3 gain `s3vectors:ListTagsForResource`; sections 5 and 4.2 gain `SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN` / `stores.neptune_bulk_load_role_arn`, marked "being added by domain-engineer"; a Changelog row was added. The version label stays `-v2`. The contract's section 1 rule suggests a bump to `-v3` for a changed IAM action or variable, so that is asked of the human. The three unapproved items were not added.
- **F-12-1 (factory-engineer):** done (`agent-report-08-factory-f-12-1.md`). **Pending human ratification; the hooks and `permissions.deny` entries are live now.**
  - deploy-engineer is narrowed to verify and the read-only cleanup and rollback steps; incident-responder to rollback list and plan.
  - A guard rule and 12 deny entries refuse the human-only steps and pseudo-terminal wrappers for every caller.
  - Selftest 436 → 537 passed, 0 mismatched; the validator passes with 49 floor rules.
  - Proposed amendment A-2. A new over-block: prose naming the human-only steps inside Bash commands, so archiving uses the Write and Edit tools.
  - **Orchestrator replay (read-only, 2026-11-04):** `guard-selftest: 537 passed, 0 mismatched`; `validate-agent-files: all checks passed (4 warning(s))`; `git diff --stat` shows 12 files changed, 464 insertions(+), 67 deletions(-); the patch sha256 matches the report (`45402d17…0b0d`). All three agree with the agent's report.
- **12c-2b (infra-engineer):** done (`agent-report-09-infra-12c-2b.md`).
  - **Checks:** terraform tests (bootstrap 17, dev 43, staging 5) pass; tflint is clean; checkov has 0 failed; fixtures 664 passed, 0 failed.
  - **IAM diff for the human:**
    - the SSO-only trust on tf-apply, tf-plan and ops-read;
    - the new tf-plan and ops-read roles;
    - `ListTagsForResource` on the boundary, the api role and the vector loader;
    - stricter identity-protection Denies.
  - **Three findings change the Nov 12-14 plan:**
    1. **The bounded pipeline cannot run end to end yet.** There are no loader entry points (storage), no published Spark settings file, entity resolution is not a pipeline step, and the Hadoop parameters have no defaults.
    2. **The MFA-required cleanup role may be unassumable from SSO sessions,** which would lock out the first cleanup.
    3. **The demo host plus EMR at 16 vCPUs exceeds the 16-vCPU quota.**
  - All three go to the human.
- **Orchestrator routing:** code-reviewer on the 12c-2b IAM and Terraform diff (bootstrap, `modules/iam`, `modules/emr`, the pipeline script) dispatched. It is read-only and uses no sbt.
- **Review 4 (12c-2b):** **APPROVE** (`review-report-04-infra-12c-2b.md`), with 0 critical, 0 major, 3 minor and 2 nit. These go to the infra-engineer backlog.
  - **Orchestrator note:** m2 (the SSO pattern's trailing `*` also matches a `<name>_Something` permission set, which could escalate to tf-apply) should be fixed before the first bootstrap apply, even though it is minor. Recommended to the human.
  - The Q3 path check (`sts get-caller-identity`) is for the human.

## D-04 (2026-11-04): spike Part A result; synthesis model changes to Nova Lite; the sbt hold is lifted

**Evidence (human, foreground, profile `scholarchain`):**

```
CALL 1 EXIT=0, CALL 2 EXIT=0
TITAN call 1: dim=1024 norm=1.000000 inputTextTokenCount=9
TITAN call 2: dim=1024 norm=1.000000 inputTextTokenCount=10
```

**Decision (human, verbatim in substance):**
1. **C-8 is confirmed for Titan:** `amazon.titan-embed-text-v2:0` through InvokeModel, 1024 dimensions, normalized.
2. **Claude Haiku 5.5 is still denied** on the new account (the use-case form is submitted). Amazon Nova Lite is confirmed working in the us-east-1 playground.
3. **Per D-03 item 1, Part B is adapted for Nova Lite** (Converse; model ID or inference profile, current prices, prompt adjustments if needed). The orchestrator gives the command.
4. **The synthesis-model change from Haiku to Nova Lite is recorded as a C-8 amendment.** Haiku stays a config-only switch-back if access is granted later.
5. **The sbt hold is lifted for A5 now.** The lock is kept free when the human says Part B is starting.

**Orchestrator notes (not human decisions).**
- **No code change is needed for Part B.** `BedrockLlmPort` sends Anthropic's `thinking` field only when `disableThinking` is true (`BedrockLlmPort.scala:163-167`). The harness sets `disableThinking = false` with `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1` (`BedrockSpike.scala:117`). The model ID comes from `SCHOLARCHAIN_SYNTHESIS_MODEL_ID`, and the prices from environment variables.
- **Model choice, from AWS documentation read 2026-11-04 by the orchestrator:**
  - `model-card-amazon-nova-lite.html`: `amazon.nova-lite-v1:0`, In-Region in us-east-1, geo profile `us.amazon.nova-lite-v1:0`, "EOL no sooner than Dec 05, 2025" (already past), 300K context, 10K output.
  - `model-card-amazon-nova-2-lite.html`: `amazon.nova-2-lite-v1:0`, not In-Region in us-east-1, geo profile `us.amazon.nova-2-lite-v1:0` (us-east-1, us-east-2, us-west-2), EOL N/A, reasoning off by default, 1M context, 64K output.
  - The orchestrator recommends Nova 2 Lite for its lifecycle. The human confirms which model the playground used.
- **Runtime (A5):** the default `disableThinking = true` would send the Anthropic field to Nova. A5 makes the field model-aware: sent only for Anthropic model IDs.
- **C-8 amendment** goes to documentation-engineer once the human names the exact model ID.
- **Open for the human:** does entity-resolution adjudication (also Haiku under C-8) switch to Nova Lite too?
- **Dispatched:** A5 (storage-engineer), now that sbt is allowed.

**D-04 progress.**
- **Spike Part B (Nova)** runbook: `spike-runbook-part-b-nova.md`.
- **A5 (storage-engineer):** done (`agent-report-10-storage-a5.md`).
  - storage 1412 passed, 0 failed (+69). The D-10 suites pass 52 of 52.
  - The A7 pins fail 4 of 25, as expected; the hand-off goes to test-engineer.
  - **Contract change inside storage tests:** two new capabilities (`PendingDedupe`, `StrictReceipts`) gate queue assertions that standard SQS cannot honour. The fake still runs them all. This is on the review focus list.
  - New items for the human: a DLQ URL config key (contract change), and DLQ read permission for the worker role (IAM).
- **Dispatched in parallel** (disjoint owners; sbt runs serialized by the lock, which is left free between runs for the human's Part B):
  - A7b (test-engineer): the pin updates;
  - D-K (domain-engineer): `stores.neptune_bulk_load_role_arn`;
  - A6 (service-engineer): `Main` wired to the real adapters.
- **A7b (test-engineer):** done (`test-report-02-a7b.md`). The pins pass (guard suites 12/12, 7/7, 8/8). The contracts package is at 209 run, 206 passed and 3 failed. The 3 failures are `ServicesRouteBoundaryContractSpec` pins tripped by A6's in-progress `wiring/AwsWiring.scala`.
- **Orchestrator routing:** A6 is still running and its work order already requires the contracts re-run. So the boundary question goes to A6's report rather than interrupting it. The orchestrator then decides between a justified composition-root entry (test-engineer adds it) and a ports-only rework (service-engineer), with code-reviewer judging it in review 2.
- **A6 (service-engineer):** done (`agent-report-11-services-a6.md`).
  - services 182 passed, 0 failed (+28). The assembly builds.
  - Contracts plus Services adversarial: 381 of 384 pass. The 3 failures are the boundary pins.
  - One retry layer per port is pinned (worst case 3 wire attempts; 9 when stacked).
  - **An interim environment variable outside the contract:** `SCHOLARCHAIN_SNAPSHOT_LABEL`.
- **Orchestrator decision (routing, not a human decision):** `wiring/AwsWiring.scala` is the one legitimate composition root. It builds the concrete ports, and nothing else can.
  - **A7c (test-engineer):** an exact justified entry for that one file, listing its imports by name. The identifier and `VectorSession` exemptions apply to that file only. The rules stay unchanged for every other services file. Fix the stale `FaultInjectionLiveSpec` text.
  - **Review 2 (code-reviewer)** of A4-A7 and A6, run in parallel (read-only), judges both the composition root and the exemption.
- **D-K (domain-engineer):** done.
  - The new optional key `stores.neptune_bulk_load_role_arn` (`SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN`, reference null) uses the same IAM role ARN check as the writer and reader keys. It is read by the loader-only `ProfileSettings.neptuneBulkLoadRoleArn`. The services profile refuses it (the runtime is read-only). No-echo is tested. `config_version` stays 1.
  - core 489 passed, 0 failed (+2); scalafmt passes. Contracts: 206 of 209, with the same 3 `AwsWiring` boundary failures.
  - Follow-up for storage-engineer: wire `NeptuneAdapters.loader` to the key, together with the loader entry points.
  - **Process incident (disclosed by the agent):** a command ran `rmdir` on the sbt lock after its own `mkdir` had failed, which removed a lock another session held. About a minute later a concurrent sbt hit `Could not create lock for \\.\pipe\sbt-load-..._lock`. The agent then switched to exit-guarded `&&` patterns. Orchestrator check (2026-11-05): the lock is free now, and only the Metals JVMs (18648, 51308) are running. **The human should say whether a Part B spike run was affected.** For factory-engineer: a lock helper (already in the backlog).
- **Review 5 (app track A4-A7, A6, D-K):** **REQUEST_CHANGES** (`review-report-05-app-a4-a7.md`), with 1 major, 5 minor and 3 nit.
  - **M1:** `Main` reads `SCHOLARCHAIN_SNAPSHOT_LABEL` outside the config contract. The Terraform-defined task would exit with code 2.
  - The fix is a contract change: a core key, the contract section 5 entry, the ECS environment, then the services read. **Asked of the human.**
  - **Orchestrator note:** minor m1, where a failed status read after `StartLoaderJob` can start a second bulk-load job, is recommended for fixing before any live load. It goes to the human with the M1 question.
- **A7c (test-engineer):** COMPLETE.
  - `ServicesRouteBoundaryContractSpec` has an exact entry for `wiring/AwsWiring.scala` with 32 imports, each with a reason.
  - It exempts only five executor identifiers and `VectorSession`, in that exact file. The rest of the forbidden list and the Cypher rule still apply to it.
  - Planted cases cover other `wiring/` files, unlisted or stale imports, and a read-only pin (no loader, Writer, write side or InMemory).
  - The `FaultInjectionLiveSpec` text was corrected; its assertions are unchanged.
  - `crossModuleTests/testOnly contracts.* adversarial.Services*`: 389 of 389 passed. The lock was taken and released safely.

## D-05 (2026-11-05): M1 approved; m1 bulk-load fix; then re-review and the gate

**Decision (human, verbatim in substance):**
1. **M1 is approved.**
   - domain-engineer adds `services.snapshot_label` to core.
   - documentation-engineer adds it to contract section 5.
   - infra-engineer sets it on the services task in Terraform.
   - service-engineer reads it through `ServicesConfig` only, with no direct environment reads.
   - Run the affected contract suites (the D-10 standing rule).
2. **The m1 bulk-load fix:** fold it into this round if it is a correctness or security fix. Otherwise put it in the backlog and say which.
3. **Then** the focused re-review, and a report to the human for the gate.
4. **Also requested:** a short restatement of the other pending items with recommendations, and the status of the Nova Part B spike command and the C-8 amendment.
5. Stop on usage limits.

**Orchestrator notes (not human decisions).**
- **Name.** It follows the services-key convention in `reference-v1.yaml:122-129`: `services.snapshot_label`, with the environment variable `SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL`. The interim `SCHOLARCHAIN_SNAPSHOT_LABEL` read is removed.
- **m1 classification: a correctness fix, so it is folded in.**
  - After a successful `StartLoaderJob`, a transient status-read failure is reported as Transient. The retry layer then starts a second load job on the same staged files.
  - That breaks the documented invariant at `SdkGraphTarget.scala:68-70` ("no second job on the same files").
  - The only thing preventing it is the unverified `queueRequest = false` refusal on Neptune's side.
- **Dispatch:**
  - Now, in parallel: domain-engineer (the key), documentation-engineer (contract section 5), infra-engineer (the ECS environment, Terraform only) and storage-engineer (m1). Their owners are disjoint, and the sbt runs are serialized by the lock.
  - After domain returns: service-engineer.
  - Then the focused re-review (review 5 M1 and m1).

**D-05 progress.**
- **DOC-12-2 (documentation-engineer):** done.
  - Contract section 5 has a row for `SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL` (`services.snapshot_label`): api task only, required by the services profile, no Terraform default, not a secret, parsed with `SnapshotLabel.parseSet` (`SnapshotLabel.scala:77`), and marked "being added by domain-engineer".
  - A Changelog row was added. The label stays `-v2`; this change counts toward the human's v2/v3 decision.
  - Follow-up: replace the "being added" markers (for both keys) with `Config.scala` citations once the keys exist.
- **12c-3 (infra-engineer):** done.
  - A required `snapshot_label` variable (no default) in dev and staging, passed through `modules/stack` to the api task only as `SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL`.
  - Its validation regex accepts a plain label, or a `+` set of 1 to 8 labels, matching `SnapshotLabel.parseSet`.
  - New dev test runs: the api task only, the old name nowhere, malformed and empty values refused.
  - Checks: fmt and validate pass; `terraform test` passes in dev (46/0) and staging (5/0); tflint is clean.
  - The agent ran neither checkov nor the fixtures. It used `python -m checkov`, which fails; the working form is `python -m checkov.main`. The fixture run hit its 600 s tool limit. No script or fixture changed.
  - **The orchestrator is re-running both, read-only, in the background.**
  - **Orchestrator checkov (2026-11-05):** `python -m checkov.main -d infra/terraform --framework terraform --skip-path .terraform --compact --quiet` gave Passed 892, **Failed 0**, Skipped 116, exit 0. These are the same counts as after 12c-2b.
  - **Orchestrator fixtures (2026-11-05):** `bash scripts/tests/run-fixtures.sh` gave `PASS shellcheck clean` and `fixture summary: passed=664 failed=0`, exit 0. This is unchanged from 12c-2b.
- **D-S (domain-engineer):** done for core.
  - `services.snapshot_label` / `SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL`, reference null. A typed field `ServicesSettings.snapshotLabel`, validated with `SnapshotLabel.parseSet`.
  - Required by the services profile only. Errors name the key and env var only.
  - core 491 passed, 0 failed (+2).
  - Contracts 213 of 214: **`TestRegistrationSpec` failed** ("every suite under tests/** registers every test its source declares"). The message was not captured because the lock was contended.
  - Adopters: service-engineer (`Main`, `TestKit`); test-engineer (the `ServicesConfigOmissionSpec` and `ServicesRig` fixtures).
- **Orchestrator routing:** dispatched in parallel, disjoint owners under the lock:
  - **S-A (service-engineer):** adopt the field and remove the environment read.
  - **T-S (test-engineer):** the services fixtures, plus a diagnosis of `TestRegistrationSpec`. A7c had it green at 389/389 before D-S, so this is either a new unregistered test or a run-overlap effect.
- **S-m1 (storage-engineer):** done.
  - Once a loadId exists, a status-read failure that ends polling is now `IntegrityFailure` naming the loadId and the number of reads. The two-failure tolerance inside the loop is unchanged.
  - Tests: through `NeptuneAdapters.retrying`, exactly 1 `StartLoaderJob` and 0 retries; and the `maxPolls` case. The tolerance test now expects `IntegrityFailure`.
  - storage 1414 passed, 0 failed (+2); scalafmt passes. No other suite pins the old message.
  - **Behaviour note:** a non-transient status-read error (for example access denied) is now also reported as `IntegrityFailure` with the loadId.
  - Contracts 213 of 214: `TestRegistrationSpec`, stack trace at `tests.adversarial.ServicesAuthSpec.<init>(ServicesAuthSpec.scala:17)`. Most likely a services config fixture without the now-required `snapshot_label`. Passed to T-S.
- **T-S (test-engineer):** COMPLETE.
  - **Cause confirmed, not a flake.** `ServicesRig.config` lacked the required key, so it called `sys.error`. `ServicesAuthSpec`'s constructor therefore threw, and `TestRegistrationSpec` failed. The check is unchanged.
  - `ServicesRig` has `snapshot_label = "snap-a+snap-b"`.
  - The `ServicesConfigOmissionSpec` `Deploy` table has a new row, and a new malformed-label test checks that values are refused, the key is named, and nothing is echoed.
  - Full run (contracts, adversarial Services*, integration): 684 of 685 passed. The 1 failure was the agent's own test input, which was legal per `SnapshotLabel.Pattern`. It was fixed, and a rerun of the two affected specs passed 13 of 13.
  - A full 685 rerun is due after S-A lands.
- **S-A (service-engineer):** COMPLETE.
  - `Main` takes the snapshot from `ServicesConfig.services.snapshotLabel`. The environment read and the `SnapshotVariable` constant are deleted. A malformed or missing label exits 2 and names the key only.
  - A new test checks that no services main file contains `sys.env` or `System.getenv`. The m2 comment in `AwsWiring` is corrected.
  - services 183 passed, 0 failed; assembly OK. Contracts plus adversarial Services* 390 of 390.
  - **The first full run had 1 failure, `QuerySpec`.** It then passed alone (14/14) and in the second full run. This matches the known Phase 11 QuerySpec timing flake (phase-11 D-08, S-10), and the cause is not diagnosed. It is watched for the gate.
- **Orchestrator routing:** the focused re-review of review-5 M1 and m1 (code-reviewer), and DOC-12-3 (documentation-engineer: replace the "being added" markers for both keys with core citations), dispatched in parallel. Both are read-only or docs-only, with no sbt.
- **Review 6 (focused re-review of review-5 M1 and m1):** **APPROVE** (`review-report-06-rereview-m1-m1.md`). 0 critical, 0 major, 1 minor, 2 nit, all to the backlog. The app track and the 12c scripts are now both approved for the gate. The phase-end gate (D-01: one foreground `sbt -batch clean check`, run by the human) also supplies the full-suite evidence the reviewer asked for.
- **DOC-12-3 (documentation-engineer):** done.
  - Both "being added" markers in the contract are replaced with file:line citations: `reference-v1.yaml:43` and `:124`; `Config.scala:551-556`, `:558-563`, `:160` and `:850-854`; `ServicesConfig.scala:96`, `:332-338`, `:365-376`, `:383-388` and `:433`; `modules/stack/main.tf:62-63` and `:77-79`; `variables.tf:52`.
  - One Changelog row was added. The label stays v2.
  - The agent left a stray, idle `python -` process in the background; it touches no files.
- **Pre-gate state (orchestrator, 2026-11-05):** the sbt lock is free; only the Metals JVMs (18648, 51308) are running; three `python.exe` processes are present, including the idle one above. Every Phase 12 work item is done and reviewed. **The gate goes to the human.**

## D-06 (2026-11-05): gate green; Phase 12 accepted

**Gate attempt 01** (human, foreground; verified by the orchestrator in `gate-final.md`):
- `sbt -batch clean check` gave EXIT=0, with a final `[success]` at 3:29:18 AM and 0 `[error]` lines.
- 4658 succeeded, 0 failed, exactly 1 canceled (A7).
- The marker is FRESH (03:29:17), from this run. No RequiresAws test ran.

**Decision (human, verbatim in substance):**
1. If green, Phase 12 is accepted. **It is green, so Phase 12 is accepted.**
2. Prepare `human-gate-draft.md` and the git add list. The human commits. The draft covers:
   - the Haiku-to-Nova-Lite C-8 amendment;
   - the spike Part A results;
   - the 16-vCPU quota and its fallback;
   - the SSO trust-policy decision;
   - the accepted residuals;
   - the backlog.
3. Give the human the Nova Lite Part B spike command, and the still-pending decisions in one short list.
