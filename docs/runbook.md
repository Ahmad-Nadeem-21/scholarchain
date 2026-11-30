# ScholarChain runbook

Author: documentation-engineer. Final version for Phase 17, updated 2026-11-29 (sections 1, 4, 7 and 9 changed; the rest is the 2026-11-20 text). Evidence labels: FIXTURE, AWS-FIXTURE, REAL-DATA LOCAL, REAL-DATA EMR ([`evidence-classes.md`](evidence-classes.md)). No deployment is running as of this update, and the services image must not be redeployed until the logging gap in [limitations](limitations.md) section 25 is fixed. The runbook covers deployment, smoke tests, common failures, rollback, incident escalation and cleanup (`docs/course-spec.md:2163`), and the lessons of the Phase 15 session S1 incident. Every command is copied from a script's own `--help` text or source, or from an archived runbook, and none of the AWS-touching commands was replayed for this draft. Steps marked **HUMAN-ONLY** are run only by a person, in the foreground, with human-held credentials. No agent runs them in any form ([docs/agents.md](agents.md), escalation rules 4 and 5; [CLAUDE.md](../CLAUDE.md)). No live observation, duration or cost is claimed here beyond what the cited deployment reports record (NOT MEASURED otherwise).

The step-by-step first deployment, with concrete values and expected output, is the human's [Phase 14 smoke-deploy runbook](agent-runs/phase-14/smoke-deploy-runbook.md) (revision 2). This file does not replace it. It adds the failure, rollback, escalation and S1-lessons material around it.

## 1. Roles and gates

| Who | May do | Source |
|---|---|---|
| Human | approves plan and manifest checksums, account, Region and cost; runs `deploy.sh apply`, `cleanup.sh apply`, `cleanup.sh empty-buckets`. D-20 item 5: applies only at the agreed T0 and stays present through teardown; any failed apply is followed by immediate SESSION teardown; no AWS calls by agents ([decisions.md](agent-runs/phase-15/decisions.md), D-20 item 5) | [docs/agents.md](agents.md), "Human gates" |
| deploy-engineer | `deploy.sh verify`, `smoke-test.sh`, `rollback.sh list` and `plan`, `run-bounded-pipeline.sh`, `cleanup.sh inventory`, `plan`, `report`, in `dev` or `staging`, from a clean tree, with an approved plan checksum (constitutional role; while D-20 item 5 is in force the human runs the AWS-calling ones. D-20 item 5: apply only at the agreed T0 with the human present through teardown; any failed apply is followed by immediate SESSION teardown; no AWS calls by agents) | [docs/agents.md](agents.md), ownership map |
| incident-responder | diagnosis and a report under `docs/incidents/`; `rollback.sh list` and `plan` outside a deployment | same |
| infra-engineer | authors Terraform and scripts; runs only `scripts/plan.sh` and syntax checks | same |
| experiment-engineer | `scripts/run-experiment.sh` from an approved manifest | same |

**While D-20 item 5 is in force ("No AWS calls by agents", [decisions.md](agent-runs/phase-15/decisions.md), see section 6), the human runs every command in this runbook that calls AWS**, including the deploy-engineer and incident-responder steps below that touch the cloud. The agent roles in this table and in the step tables apply only once the human lifts that rule. `incident-responder` never runs any `scripts/deploy.sh` step, including `verify`.

Environments: `dev` (default) and `staging`; staging is code only and is never applied (the scripts accept it with `--dry-run` only).

**Cost gates (amendment A-4 over A-3, [docs/agents.md](agents.md), escalation rule 6).** Ceiling and hard limit USD 30.06 gross through 2026-11-30 (instructor exception D-27), pause at USD 18 gross (recorded gross is above it, so every cost-incurring action waits for the human's own message), per-session cap USD 2.00, run cost guard USD 5, EMR ceiling 5 instances, load ceiling 100 clients. After 2026-11-30 no new AWS spend is permitted except idle storage of the retained data tier until full cleanup. Any other AWS session needs fresh instructor approval. Teardown happens the same day and the stack is never left up overnight. The A-3 figures of USD 25 total and USD 22 hard stop were superseded by A-4. Recorded spend and its derivation are in [`reports/final-report.md`](../reports/final-report.md).

**Session plan.** Every AWS session plan states the start time (T0), the latest teardown start time, the wall-clock limit, and the estimated cost at that limit. The human confirms they will stay through the whole session before an apply starts.

## 2. Deployment

Detailed with values: [Phase 14 runbook](agent-runs/phase-14/smoke-deploy-runbook.md). Command forms below come from the scripts' help text (see also the [README](../README.md#reproduce)).

| Step | Command | Operator | Notes |
|---|---|---|---|
| 1 | `bash scripts/check.sh` | human or orchestrator | non-cloud gate; no agent operator |
| 2 | `AWS_PROFILE=<plan profile> bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars` | infra-engineer or human (while D-20 item 5 is in force, the human runs it) | writes the plan, `plan.sha256` and `plan-manifest.env` under `$SCHOLARCHAIN_OPS_DIR/dev/<sha12>-<UTC>/` |
| 3 | The human reads `plan.txt` and `plan-summary.txt` and records two checksums: the plan's and the manifest's | human | **A resource shown as "(known after apply)" is unreviewed content. Do not approve it.** See section 6. |
| 4 | `bash scripts/deploy.sh apply --env dev --plan-dir DIR --approved-checksum SHA256 --approved-manifest-sha256 SHA256 ...` | **HUMAN-ONLY** | the script refuses a dirty tree, changed commit, changed lock file or checksum mismatch; exit 4 is an approval-gate failure |
| 5 | `bash scripts/package.sh --env dev` | human or orchestrator (no agent operator; while D-20 item 5 is in force, the human runs it) | builds jars and image, tags the image with the full Git SHA, pushes, publishes jars under a SHA-versioned key |
| 6 | `bash scripts/run-bounded-pipeline.sh prepare ...` then `start ...` (and `start-loaders ...` for the loaders-only phase) | deploy-engineer after the human approves the bundle checksum (constitutional role; while D-20 item 5 is in force, the human runs it) | see `bash scripts/run-bounded-pipeline.sh --help`. Cost guard USD 5. |
| 7 | `bash scripts/deploy.sh verify --env dev [--allow-zero-tasks]` | deploy-engineer (while D-20 item 5 is in force, the human runs it) | read-only; each check prints `::check:: NAME PASS|FAIL`; any FAIL exits 5; writes a release record and a deployment report under `reports/` |
| 8 | `bash scripts/smoke-test.sh --env dev` | the human with the human's profile (deploy-engineer only once D-20 item 5 is lifted) | see section 3 |
| 9 | `bash scripts/archive-evidence.sh --env dev` | human or orchestrator | copies local files only by default; refuses a file that matches a credential pattern |
| 10 | Session cleanup (section 7) | human (deploy-engineer's read-only steps only once D-20 item 5 is lifted) | same day |

Order matters in one place: load the fixture or run the pipeline loaders **before** raising the `api` task count, because `/readyz` answers 503 until the graph and vector run pointers are open and the service has a rollback circuit breaker.

Durations and observed costs of each step in a real deployment are NOT MEASURED here. The archived Phase 14 deployment reports are under [reports/deployments/](../reports/deployments/) (written by deploy-engineer); this runbook does not restate their figures.

## 3. Smoke tests

Command (from `scripts/smoke-test.sh`): `bash scripts/smoke-test.sh [--env dev|staging] [--outputs-file FILE] [--local-port N] [--base-url URL] [--poll-attempts N] [--dry-run]`.

- It reaches the internal load balancer through an SSM port forward (needs the Session Manager plugin). `--base-url` accepts only `http://host[:port]` with no path or credentials. `--dry-run` prints every command and uses no AWS or network.
- Required for a real run: `SCHOLARCHAIN_SMOKE_QUESTION` (1 to 300 characters of `[A-Za-z0-9 .,?:;'()_-]`, naming a researcher in the loaded data). Optional: `SCHOLARCHAIN_SMOKE_KEY_SECRET_ID` (or an outputs file with `smoke_token_secret_arn`, dev only) and `SCHOLARCHAIN_SMOKE_NODE_ID`. The graph checks run only when `SCHOLARCHAIN_SMOKE_NODE_ID` is set, and then `SCHOLARCHAIN_SMOKE_WINDOW` (`YYYY-YYYY`) and `SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS` (a positive integer) are also required (`scripts/smoke-test.sh:194-220`). The bearer token is never printed or written to disk.
- Checks: `healthz`, `readyz`, `auth-required`, `metrics-not-routed`, `query-answered`, `claim-evidence`, `idempotent-replay`, `idempotency-conflict`, `missing-idempotency-key`, and, when `SCHOLARCHAIN_SMOKE_NODE_ID`, the window and the expected neighbor count are all set, `graph-node` and `graph-neighbors` (named in the Phase 14 runbook, S10).
- Exit codes: 0 all passed; 2 usage; 3 precondition refused; 5 a check failed; 6 timeout; 1 unexpected.

Known state recorded in the Phase 14 runbook (S10): at that time the LLM planning and synthesis on the chosen model could not answer the smoke question, so `query-answered` was expected to FAIL with ABSTAINED and the graph checks were the deterministic path. Whether this still holds after the Phase 15 changes: UNVERIFIED (no deployment has been smoke-tested since Phase 14, and `/v1/explain` was never exercised on AWS).

## 4. Common failures

Exit codes are the scripts' own; "Where to look" points to the file that defines the behaviour.

| Symptom | Likely cause | Action | Where to look |
|---|---|---|---|
| Any script exits 3 | precondition refused: dirty tree, staging without `--dry-run`, wrong identity, missing tool | read the printed reason; fix the cause, never bypass | script `--help` "EXIT CODES" |
| `deploy.sh apply` exits 4 | approval gate failed (checksum mismatch, changed commit or lock file) | re-plan; do not edit the plan | `scripts/deploy.sh` |
| Any script exits 6 | a cloud call timed out | retry once; check network and credentials; raise `SCHOLARCHAIN_AWS_TIMEOUT_S` or `SCHOLARCHAIN_TF_TIMEOUT_S` only with reason | scripts' env var list |
| `/readyz` 503 with `GRAPH_PORT_NOT_OPEN` or `VECTOR_PORT_NOT_OPEN` | the loaders did not complete, so no run pointer is open | complete the loaders (fixture load or pipeline loaders) before raising the api task count | Phase 14 runbook S8 |
| `deploy.sh verify` exits 5 | at least one check FAILed | read the `::check::` lines; ECS rollout state, task image digest, alarms (`--allow-alarms` accepts alarms in ALARM; `--allow-zero-tasks` accepts a service at 0) | `scripts/deploy.sh --help` |
| `run-bounded-pipeline.sh` exits 5 | a loader or the execution failed; the script prints the loader exit code and meaning | route to the stage owner (hadoop, entity-resolution, spark or storage engineer) | `modules/storage/README.md` exit-code table (0 ok, 2 config, 3 usage, 4 adapters, 5 refused, 6 transient, 7 stale, 8 no Parquet reader, 9 unexpected, 10 ledger not written) |
| A Step Functions execution fails early with a size or phase error | the execution input has too many sizes or a bad `phase` | fix the input; nothing started. States `FailTooManySizes`, `FailBadSizes`, `FailBadPhase` exist for this | `infra/terraform/modules/pipeline/main.tf` |
| A cluster may still run after a failed execution | a `createCluster` failure leaves no cluster ID, or a terminate task failed after its retries | check for `scholarchain-<env>-*` EMR clusters (the `cleanup.sh` running-work gate lists them) and ask the human to terminate; idle-timeout auto-termination is the safety net | pipeline `main.tf` header |
| Queries abstain or fail after throttling | Bedrock quotas are fixed at 20 requests per minute (planner and synthesis) and 60 per minute (embeddings) | reduce concurrency; a throttle that outlasts backoff surfaces as `PLANNER_MODEL_FAILED` | [service limits](service-limits.md) |
| Question refused with `PLANNER_OUTPUT_REJECTED` | the question mixes different researchers across operations | ask about one researcher or group per question | [limitations](limitations.md) |
| API 401 / 403 | missing or wrong key, or the key lacks the route's permission | check the key's permissions in the secret (hashes only) | [API reference](api-reference.md) |
| API 503 `OVERLOADED` or `DOWNSTREAM_UNAVAILABLE` | pool full, or a breaker is open | honour `Retry-After`; check the dependency | [API reference](api-reference.md) |
| `sbt check` cannot start because another sbt holds the build lock | a second sbt is running | wait for it, or run `bash scripts/check.sh --skip-sbt` (exit 7 = PARTIAL, not done) | `scripts/check.sh --help` |
| A tool call is blocked by `guard-dangerous.sh` | the command matches a floor rule (for example prose that mentions a human-only step in a Bash command) | do not retry a variant. Use the Read, Grep or Write tool, or return `BLOCKED-ON` with the message | [docs/agents.md](agents.md) |
| Vector load or retrieval from the laptop exits 5 at the first `GetIndex` with an `SdkClientException`, code "client-side" (SSO classpath) | The runtime classpath had no `sso` and `ssooidc` AWS SDK jars, so the SDK could not resolve an SSO profile. Seen in Phase 16 v2 before any AWS spend (ledger `recordedUsd=0.000000`) | Confirm `awsSso` and `awsSsoOidc` are in the `Runtime` scope of `storage` and `services` (`build.sbt`, SSO lines near `:285-287`), then rerun. A stale `titan-quota.lock` no longer blocks the next run (OS-level region lock, P16-V2-S5). Not covered by a build test (limitations section 26.4, review-13 #4) | [evaluation](evaluation.md) section 8.2, G7-3 |
| An agent-launched `sbt` leaves a JVM running after its shell was killed; later sbt runs hang on the boot lock (orphaned JVMs) | Agents ran sbt as background commands with time limits. When the limit killed the shell, the sbt JVM survived and held the sbt boot lock. It happened three times in Phase 16 (the human reports four stale JVMs stopped in M1) | The human stops the stale JVMs (check `tasklist`) and runs the gate in the foreground. Agents must not run a full `sbt check` under a timeout. In Phase 17 the human runs `sbt -J-Xmx6g -J-Xss4m clean check` from a clean checkout himself (heap flags: [limitations](limitations.md) section 28) | [evaluation](evaluation.md) section 7.2 (N-b, M1) |
| `QuerySpec` fails once with `504 TIMEOUT ... deadline` / "taken.await(10s) was false the server never took a deadline" in a full `sbt check` | The test was fragile (JDK `HttpClient` can hold back request headers until the first body chunk). It failed in two full runs (2026-11-27, 2026-11-28) and was never reproduced by the owners | Rerun. The test-only repair (P16-V2-SV5) posts through a raw socket, with a counter-test. The fault was not reproduced, so the repair is verified as stable, not as a cure. g7-v3 is green | [evaluation](evaluation.md) section 8.2, G7-2 |
| Services container or offline main writes very verbose logs | The services image ships no `logback.xml`. Logback's default is DEBUG to stdout, which ECS sends to CloudWatch. Not observed in a deployment | **Do not redeploy the services image until fixed.** Accepted by the human as a disclosed limitation (2026-11-30); no redeploy is planned. No deployment is running now | [limitations](limitations.md) section 25 (possible critical) |
| `java.lang.OutOfMemoryError: Java heap space` in sbt while compiling the test sources of `tests/` and `modules/storage` on a clean (cold) build; no test runs | The repository sets no sbt heap: no `.jvmopts`, no `.sbtopts`, `SBT_OPTS` empty. Found by the human on 2026-11-30 (attempt 1, `sbt -batch clean check`, clean clone of `b4165c0`). Incremental `sbt check` has not hit it | Run `sbt -J-Xmx6g -J-Xss4m clean check`. Attempt 2 with these flags ran 5,904 tests, 1 canceled, 1 failed before the test-only fix (see the next row). Long-term: a tracked `.jvmopts` (build-engineer; out of scope in Phase 17) | [limitations](limitations.md) section 28 |
| Services `RefreshSpec` "a tick that swaps the run while a request is in flight leaves that request on its own run" fails at `RefreshSpec.scala:88` (request got run `bbbb...`, expected `aaaa...`); fails 3 of 3 in a cold or isolated JVM, passed in the warm g7-v3 run | A race in the test, not a production defect (service-engineer diagnosis, read-only; confidence high that the test premise is wrong, medium-high that this is the observed cause). The test treats job phase RUNNING as "session pinned", but RUNNING is set before the pipeline takes its graph session, so the test's tick can swap the port first | Re-running was not a fix: it failed again in a cold JVM. Fixed test-only (P17-S2, service-engineer, human-authorised 2026-11-30): the test waits (bounded 10 s) for `rig.plannerLlm.calls.get >= 1` before swapping the run. Evidence: P17-T2 `RefreshSpec` 6 runs 6/6 passed, `services/test` 233 succeeded 0 failed; P17-RV3 APPROVE ([test-report](agent-runs/phase-17/test-report.md), [review-report](agent-runs/phase-17/review-report.md)). Clean-checkout gate passed on a fresh clone of `7a3f2a4` (human, 2026-11-30, `sbt -J-Xmx6g -J-Xss4m -batch clean check`: EXIT=0, every module 0 failed; log human-local). `ExplainSpec.scala:106` and `JobsSpec.scala:33-35` have a related latent race, disclosed not fixed | [limitations](limitations.md) section 29 |
| `sbt check` is red or the Stop hook refuses | sources newer than `.claude/.last-test-run`, or a test fails | fix the cause, rerun `sbt check`; never touch the marker by hand | [CLAUDE.md](../CLAUDE.md), "Definition of done" |

## 5. Rollback

Rollback is a **re-plan with the last known-good image tag**, through the same checksum gate as a deploy. `scripts/rollback.sh` never runs `ecs update-service` or `terraform apply` and makes no ad hoc AWS write. Steps (from `bash scripts/rollback.sh --help`, replayed 2026-11-20, exit 0):

1. `bash scripts/rollback.sh list --env dev [--reports-dir DIR] [--to-release FILE] [--from-tag TAG]`: read-only and local. Shows the release records and the rollback target. Operator: deploy-engineer during an active deployment, incident-responder otherwise (local and read-only, so not affected by D-20 item 5).
2. `bash scripts/rollback.sh plan --env dev ...`: reads the newest successful release records under `reports/releases/` (written by `deploy.sh verify`), picks the target, checks that the target image still exists in ECR with the **same digest**, then runs `scripts/plan.sh` with that image tag. Needs a clean tree. Nothing is applied. Note: HEAD is not checked out at the target release, so Terraform changes between the target commit and HEAD would be applied too; the script prints how many files differ and the human must read them in `plan.txt`.
3. The human reads `plan.txt` and `plan-summary.txt` and records the plan and manifest checksums. Approval is needed each time. There is no standing rollback approval.
4. The human applies the plan with `deploy.sh apply` (**HUMAN-ONLY**).
5. `bash scripts/deploy.sh verify --env dev --plan-dir <rollback plan dir>`, then `bash scripts/smoke-test.sh`. The verify checks the task definition image tag, the running digest and `rollback-digest-matches`. Operator: always a deploy-engineer work order, never incident-responder, including after an incident rollback ([docs/agents.md](agents.md): incident-responder "Must not" row, amendment A-2, and the Rollback routing row). While D-20 item 5 is in force the human runs it. Note: the header of `scripts/rollback.sh` (lines 34-35) says incident-responder may run this verify. That text disagrees with `docs/agents.md`; the fix is pending infra-engineer (not edited here).

Limits: it needs at least one earlier valid release record (`scholarchain-release/v1`) with a different image tag. A failed **first** create has no known-good release, and teardown is the correct recovery (the S1 case, section 6). No real rollback was ever performed, so there is no rollback evidence. `reports/releases/` holds only the record-only Phase 17 manifest ([release-phase17-final.md](../reports/releases/release-phase17-final.md)); it is not a `scholarchain-release/v1` record of a deployment, so there is still no earlier valid release record to roll back to.

## 6. Lessons from the S1 incident (Phase 15, 2026-11-18)

Full report (owned by incident-responder): [docs/incidents/2026-11-18-s1-partial-stack-left-running.md](incidents/2026-11-18-s1-partial-stack-left-running.md). This section summarizes it and links the evidence. It adds no new fact.

### What happened

The human started `deploy.sh apply` at 2026-11-18T09:51Z (03:51 CST), about 7 hours before the agreed T0 of 11:00 CST. The apply failed at about 10:12Z when Step Functions rejected the state-machine definition (`SCHEMA_VALIDATION_FAILED: Field 'TimeoutSeconds' is not supported`): `TimeoutSeconds` had been set on two INLINE Map states, and the Amazon States Language does not allow that. Every other resource had already been created (Neptune, the VPC and about 14 interface endpoints, the load balancer, the demo instance, ECS services at 0 tasks). The partial stack ran unattended for about 21 hours. Teardown was blocked by the same invalid definition, because the Terraform provider validates it even on `plan -destroy`, and the plan role lacked `states:ValidateStateMachineDefinition`. The human hotfixed the two lines in commit `f75ac42` (a disclosed manual intervention), ran the cleanup, and verified by describe calls that no Neptune cluster, VPC, load balancer, VPC endpoint or EC2 instance remained. The data tier remained by design. S1 produced no result because no pipeline execution started.

Cost: this runbook does not quote cost figures. Costs live in the cost section of [`reports/final-report.md`](../reports/final-report.md) and in [`evaluation.md`](evaluation.md) section 6.1, with the Cost Explorer evidence they cite.

### The proper fix (commit `f6dae97`, review-08)

| Change | Where |
|---|---|
| Execution-level `TimeoutSeconds` = min(worst case, session wall-clock) as the supported whole-run bound (6 h with the defaults); per-Task timeouts stay the primary bound | `infra/terraform/modules/pipeline/main.tf:329-346`; `variables.tf:237-244` |
| Size guard: `CheckSizeCount`, `FailTooManySizes`, `FailBadSizes` stop the execution before any cluster starts | `main.tf:385-421` |
| `ToleratedFailureCount` (a DISTRIBUTED-mode field) removed from the INLINE Maps | review-08 recheck, item (e) |
| `terraform test` walks every state against the ASL-allowed fields for its type; shown to fail when `TimeoutSeconds` is re-added | `infra/terraform/environments/dev/tests/state_machine_schema.tftest.hcl` |
| `scripts/plan.sh` validates a placeholder render of the definition (and every known definition) with the read-only `validate-state-machine-definition`, and refuses an unknown definition without a validated render (exit 3) | `scripts/plan.sh:368-465` |
| `tf-plan` role gains `states:ValidateStateMachineDefinition` (a security change, reviewed and applied by the human as bootstrap-dev-7) | `infra/terraform/bootstrap/main.tf:620-630` |

Review path: [review-report-08-state-machine.md](agent-runs/phase-15/review-report-08-state-machine.md) (REQUEST_CHANGES: the original check would not have run on a real session plan, because the definition is "(known after apply)") then [review-report-08-recheck.md](agent-runs/phase-15/review-report-08-recheck.md) (APPROVE). Infra reports: [agent-report-93](agent-runs/phase-15/agent-report-93-infra-a12.md) and [agent-report-96](agent-runs/phase-15/agent-report-96-infra-a12-fixes.md). Not yet proven live: the first live plan must show `definition_check=PASS render_validated=1` (incident report, P2).

### Operating rules in force since 2026-11-19 (D-20 item 5)

1. **An apply starts only at the agreed T0**, after the human confirms they will stay through the whole session.
2. **Every failed apply is followed at once by session teardown.** A failed apply ends the session; the partial stack is never left up.
3. **No AWS calls by agents.**

### Procedure: a failed apply leaves a partial stack (incident-report item P6)

1. Stop. Do not retry the apply. Record the time, the error text and the plan directory (human-local `.ops/dev/<plan dir>/apply.log`).
2. Tell the orchestrator (`/incident <symptom> dev`) so incident-responder can diagnose from the recorded facts and repository reads. Agents make no AWS calls for this.
3. Inventory what exists: `bash scripts/cleanup.sh inventory --env dev --label before` (read-only; use the `ops-read` profile).
4. Plan the session teardown: `bash scripts/cleanup.sh plan --env dev --mode session --session-dir DIR` (use the plan profile). Session mode destroys only the hourly modules and refuses a plan that would destroy a data-tier resource. Read the plan.
5. If the plan itself fails, read the error before changing anything. **If the cause is an invalid resource definition (as in S1), the provider validates it even for a destroy plan.** The fix is a source change by the owner of that resource (infra-engineer), or, as in S1, a disclosed human hotfix of the offending lines. Never mutate the console or run ad hoc CLI deletes.
6. **HUMAN-ONLY:** `cleanup.sh apply` with the cleanup role, the approved plan and manifest checksums and the typed confirmation. Then `bash scripts/cleanup.sh report --env dev --mode session --session-dir DIR` and `inventory --label after`.
7. Verify with read-only describe calls that nothing billable remains (Neptune clusters, VPCs tagged `Project=scholarchain`, load balancers, VPC endpoints, EC2 instances; the S1 record lists no EMR check, so adding an EMR cluster check is a recommended addition, not part of the S1 record). Check the log groups, which `ops-read` could not read in S1.
8. Delete any manual snapshot taken of an empty or partial cluster before the next session, so a restore lookup cannot pick it up. The human does this (the S1 snapshot was deleted by the human on 2026-11-20).

### Lessons (from the incident report)

- A "(known after apply)" resource in an approved plan is unreviewed. Validate a rendered copy, or refuse the plan.
- Schema validity belongs to the service, not to HCL. Test rendered output with the service's own validator.
- A failed apply ends the session. Teardown is the default, and it must not depend on the defective resource being valid.
- Every time-based and cost-based stop rule assumes the apply starts at T0 with the human present. An apply outside T0 cancels all of them.

### Open items from the incident report (not closed by this runbook)

| Item | Owner |
|---|---|
| Log groups possibly remaining (storage cost), `ops-read` read grant | infra-engineer, human |
| 117 stale tagging-API listings made `cleanup.sh` exit 5 (Phase 14 backlog) | infra-engineer |
| A-3 budget text revision and ratification (moved to Phase 17) | factory-engineer, then human |
| First live proof of the `plan.sh` render validation | human (infra-engineer authors), per D-20 item 5: no AWS calls by agents, the human runs every AWS step |
| Write the operating rules above into the next session's run sheet as stop rules | experiment-engineer |
| Instructor headroom request (approved 2026-11-21, D-27; see `docs/agent-runs/phase-15/instructor-approval-2026-11-21.md`) | human |

## 7. Cleanup

Rule: **same-day teardown** (A-3). Commands (from `scripts/cleanup.sh` usage; not replayed because they call AWS):

```
bash scripts/cleanup.sh inventory --env dev [--session-dir DIR] [--label before|after]
bash scripts/cleanup.sh plan      --env dev --mode session|full --session-dir DIR [--var-file FILE]... [--acknowledge-zone ID]...
bash scripts/cleanup.sh report    --env dev --mode session|full --session-dir DIR [--acknowledge-zone ID]... [--accept-remaining ID]...
```

`inventory` and `report` are read-only (`ops-read` profile). `plan` saves a destroy plan and changes nothing (plan profile). **HUMAN-ONLY:** `cleanup.sh apply` (applies the saved destroy plan) and `cleanup.sh empty-buckets` (full mode only, after evidence is archived). Their exact arguments are in `bash scripts/cleanup.sh --help`.

After a session cleanup the S3 buckets, DynamoDB tables, vectors, ECR, KMS, secrets and queues remain, and Neptune is destroyed with no snapshot, so each new session reloads the graph (Phase 14 runbook S11). A cleanup that reports unexpected leftovers exits 5. Keep graded evidence until the instructor approves its archive location.

### Documented cleanup gaps (Phase 16 v2, from [deferred-to-phase-17.md](agent-runs/phase-16/deferred-to-phase-17.md); none is fixed in Phase 17)

- **Q2: 9,862 vectors remain in S3 Vectors.** The laptop vector load (REAL-DATA LOCAL) put 9,862 vectors into the real-data indexes ([`summary.json`](../experiments/E/raw/VECTOR-LOAD-v2/summary.json)). The human decided to keep them until grading and to clean them up afterwards. Idle storage cost is about USD 0.003 per month by the ledger estimate, which uses unverified list prices. A-4 allows idle storage of the retained data tier until full cleanup and no other new AWS spend after 2026-11-30.
- **C1: `cleanup.sh inventory` and `report` have no S3 Vectors section.** They do not list indexes and do not count vectors, so a report cannot show that the 9,862 vectors were removed. The read policy already allows `s3vectors:ListIndexes` and `s3vectors:ListVectors` (`infra/terraform/bootstrap/main.tf:446-451`). Owner: infra-engineer. The orchestrator's note says infra-engineer added the vectors to `scripts/cleanup-inventory.md` as entry P-1 (P16-V2-I2). I did not read that file for this section.
- **C2: there is no approved way to delete only the vectors and keep the indexes.** The only route is the full destroy: `cleanup.sh plan --mode full`, then `cleanup.sh apply` (**HUMAN-ONLY**). `empty-buckets` covers data-lake S3 buckets only (`scripts/cleanup.sh:19,363-380,655`). Not confirmed: whether the pinned provider (6.71.0) deletes a non-empty index on destroy.
- **C3: the date of the keep-until-grading decision** is 2026-11-29 (the human's local date), not 2026-11-30, which is the UTC date the orchestrator passed into entry P-1.
- Incident-related teardown facts and the Phase 15 inventories are in the [incident reports](incidents/). Deliverable D20 is PARTIAL (human decision, 2026-11-30): the three session-teardown cleanups are cited in [deliverables.md](deliverables.md), "D20 detail". A final-cleanup inventory before and after does not exist yet. The final full cleanup (including the 9,862 S3 Vectors and the data tier) is planned for 2026-12-15, after grading and the instructor's archival approval.

## 8. Incident escalation

1. Anyone who sees a failure that is not covered by the table in section 4 starts an incident: `/incident <symptom or alert summary> [dev|staging] [trace-or-run-id]`. The orchestrator routes it to incident-responder, which diagnoses first and writes a report under `docs/incidents/` ([.claude/commands/incident.md](../.claude/commands/incident.md)).
2. Fixes go to the owner of the defective artifact through the orchestrator. incident-responder does not repair data destructively, change schemas, or author infrastructure or scripts.
3. **Human escalation is required** for any data destruction, security change (IAM, network exposure, KMS, secrets, authentication, hooks, MCP scopes), destructive action, cost threshold crossing, or manual intervention ([docs/agents.md](agents.md), escalation rules 2, 3 and 6). Any manual edit is disclosed in the phase's `human-gate.md`.
4. A secret shown or committed is an immediate incident: stop, report, remediate (the spec deducts for it, `docs/course-spec.md:3074`).
5. Rollback: section 5. `/rollback <env> <reason>` goes to deploy-engineer during an active deployment and to incident-responder otherwise.

Incident reports so far: [15-INC-01, S1 partial stack](incidents/2026-11-18-s1-partial-stack-left-running.md) (pointer [15-INC-01](incidents/15-INC-01.md)); [15-INC-02, EMR step argv and budget](incidents/2026-11-21-session2-emr-step-argv-and-budget.md) (pointer [15-INC-02](incidents/15-INC-02.md)); [15-INC-03, ER step class-file version](incidents/15-INC-03.md); [snappy native library, session 9](incidents/2026-11-10-s9-snappy-native-lib.md).

## 9. Evidence checks that need no cloud account

| Check | Command | Replayed 2026-11-29 |
|---|---|---|
| Frozen evidence checksums, in place | `bash scripts/verify-raw-evidence.sh` | see the replay record in the [README](../README.md#replay-record-for-this-readme) |
| Frozen evidence checksums, on a fresh clone | `bash scripts/verify-raw-evidence.sh --clone` | NOT REPLAYED BY AGENT (needs a committed state; the human runs it in the demo) |
| Agent system validation | `bash .claude/hooks/validate-agent-files.sh` | exit 0, 4 warnings |
| Test marker freshness | `bash .claude/hooks/verify-tests-ran.sh --check` | see the README replay record |
