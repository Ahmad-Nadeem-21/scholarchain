# Phase 14 smoke deploy report: dev, commit e33dcc9d7520

- author: deploy-engineer (work order 14-S10b, decisions D-03 item 4)
- basis: human-collected evidence only. No AWS call and no script run by this agent. All figures are read from local files or from `docs/agent-runs/phase-14/decisions.md` (cited as D-nn).
- environment: dev
- region: us-east-1
- account: <acct> (redacted)
- final commit: e33dcc9d7520a8779685c62ecd9dfe2fa096912c
- evidence archive: `.ops/evidence/e33dcc9d7520-20261111T235150Z/` (ARCHIVE.env: 401 files, 3,990,823 bytes, `tree_dirty=true` at archive time, `cloudwatch_export=false`)
- overall result: **PARTIAL PASS (smoke deploy complete, known issue open)**
  - infrastructure, image, ECS, readiness and the deterministic graph path PASS
  - the verify run is FAIL on one check (`cloudwatch-alarms`), accepted by the human for the smoke test
  - the LLM query path (`query-answered`, `claim-evidence`) FAILS and is a known issue (D-07)
  - stack torn down (session cleanup) with the data tier retained by design

## 1. Commits and the fix-forward chain

Plan and apply commits seen in the archive (`plan/*/plan-manifest.env`, `apply-record.env`):

| Step | Commit | Purpose / cause (decisions) |
|---|---|---|
| Apply 1 | 62f354700591 | First full create (226 adds, 31 IAM changes). Failed (terraform_exit=1): ELBv2 needed `ec2:GetSecurityGroupsForVpc`; Neptune parameter group was family neptune1.3 (D-10) |
| Apply 2 | 419c05d9b119 | Neptune 1.4.8.1 plus IAM additions. Failed (exit 1): `servicediscovery:DeleteService`, `states:ValidateStateMachineDefinition` denied (D-11) |
| Apply 3 | d803e879ef10 | Failed (exit 1): `states:ListStateMachineVersions` read denied after SFN create (D-12) |
| Apply 4 | 8107c7dffe49 | Failed (exit 1): dashboard widget 7 metrics emitted as objects (recursive `flatten`), 48 errors (D-13) |
| Plan only | 4985a1feb89d | Gate failed: Cloud Map service replace on every plan; no apply record. Fixed with `ignore_changes` (D-14) |
| Apply 5 | 62623449db02 | Succeeded (exit 0). S4 complete (D-14) |
| Image/loader fix | 5744d3b16d18, then 5e7f433d5682 | `/tmp` ownership fix (D-15, D-16) |
| Re-plan/apply | 5e7f433d5682 | T041301Z apply exit 0, T043302Z apply exit 0 (S7, api scaled up) |
| Final | e33dcc9d7520 | api composition fix (D-17: log composition problems, model version token), gate green, committed as e33dcc9 |

IAM bootstrap changes along the way (D-10 to D-12, D-18) were human-run bootstrap applies under escalation rule 3; their plan files are not in this archive (not verified here).

## 2. Plan checksums (plan_sha256, from `plan-manifest.env`)

| Plan dir | add/change/destroy/replace | plan_sha256 | apply exit |
|---|---|---|---|
| 62f354700591-20261109T232719Z (apply 1) | 226/0/0/0 | 74fd134b1b00770179b2e2d38585bc96370d032116777e93e666e953fb993e51 | 1 |
| 419c05d9b119-20261110T005451Z (apply 2) | 32/1/3/3 | d1facb3a850b723a2265bf8f8073dde11757e8c532d2da72537b499f0620adbf | 1 |
| d803e879ef10-20261110T030526Z (apply 3) | 15/1/7/6 | 8f8d71b88a1cee7d8283679b718e6f51c5b580aaed956dc6a5b8089f14e16e50 | 1 |
| 8107c7dffe49-20261110T054242Z (apply 4) | 10/3/7/6 | f2a6b5273dc5996358118dbcbc42a14b1f321fbc510f014bd4decb1adcab0132 | 1 |
| 4985a1feb89d-20261110T064621Z (gate failed) | 7/3/7/6 | d1a9cd1552664ffabbf673a6b68a665dc5eb0d47e7edfb8d73dbe42d79a9a226 | not applied |
| 62623449db02-20261110T073114Z (apply 5) | 6/3/6/5 | 4e5eef78c7c1fe53e22337e85fa430f7e...46cf26cb321c3e4a7a0 (prefix and suffix only; D-14 gives 4e5eef78...c3e4a7a0. The middle was mangled by redaction while reading, so not reproduced here; the full value is in the archive) | 0 |
| 5e7f433d5682-20261111T041301Z | 5/3/5/5 | ac32c45f1124d7d2f6251dfb2a0baa4ca2cc097571f5fed4945873c67c65c185 | 0 |
| 5e7f433d5682-20261111T043302Z (S7) | 0/1/0/0 | 0290041dbf864e7b8efefcf36e90a5fa38d9c020789fc36fa91c32258d1947f8 | 0 |
| e33dcc9d7520-20261111T220835Z (full redeploy) | 136/0/5/5, 10 IAM | 7c8462ac38a421ac4f1f1c70286056c35ab6e431b3d2d10ee24c2ca41b8bd8a7 | 0 |
| e33dcc9d7520-20261111T230438Z (S7, final) | 0/1/0/0 | c0e0fb007e868596b79216f952226edc9d912bca5030e9230d2b3bee0d6de97d | 0 |

Every apply record shows `approved_checksum` equal to `plan_sha256` and `stateful_accepted=0`. Every plan manifest shows `dirty=false`, Terraform v1.15.8, `stateful_destroy_or_replace=0`, var-file `dev.tfvars` (S7 plans add `dev-tasks.tfvars`). Applies ran as the `scholarchain-dev-tf-apply` role; plans as `scholarchain-dev-tf-plan`.

## 3. Images, digests and task definitions

| Commit tag | Digest | Role |
|---|---|---|
| 5744d3b16d18 | sha256:4fd37d3951db65bd946b9defa025cda9898585535ceded0670dfd8791720b769 (package manifest, 2026-11-10T07:55:41Z) | First S9 attempts; run loader exit 1 (snappy, D-15) |
| 62623449 (retag) | digest began `f399...` (D-15; rest not recorded) | Manual ECR retag of the 5744d3b image so the task definitions' tag resolved (see section 11) |
| 5e7f433d5682 | sha256:ba811864736c4b1846c9b6bf3568622519db56db13f06e3e2fe8597c71522dc1 (package manifest 2026-11-11T04:12:57Z) | S9 pass; api failed to compose (D-17) |
| **e33dcc9d7520** | **sha256:40bb531fd4f41142236425672e27efdaae8ddcf54a063f40cf51340f3dc39226** (package manifest 2026-11-11T22:08:26Z) | Final; verify and smoke target |

Task-definition revisions:

| Time | api | worker (embedding) | loaders (run/graph/vector) |
|---|---|---|---|
| First S9 (5744d3b) | not recorded | not recorded | run loader :4 (fixture evidence) |
| 5e7f433 | :5 (verify records) | :6 | :5 |
| e33dcc9 final | **:6** (verify record) | **:7** | **:6** (fixture evidence) |

The services fat jar grew by about 62.9 MB with the Parquet reader (accepted, D-04 item 3). Jars (hadoop, entity-resolution, spark-analytics) were pushed to the artifact bucket per package manifest; the hadoop and entity-resolution jar SHA-256 values were identical between 5744d3b and 5e7f433.

## 4. Neptune engine

Pinned `engine_version = "1.4.8.1"` (family derived: neptune1.4). The us-east-1 Region default is 1.4.8.0; 1.4.8.1 is available and is the newest 1.4.x (D-10 step 0, human read-only check). Serverless range min 1, max 4 NCU (D-16 note).

## 5. Health and readiness (S8 verify, 2026-11-11T23:29:57Z)

`reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md`, plan_dir `.ops/dev/e33dcc9d7520-20261111T230438Z`, status FAIL:

| check | result | detail |
|---|---|---|
| ecr-image-digest | PASS | sha256:40bb531f...39226 |
| api-ecs-stable | PASS | |
| api-ecs-desired-running | PASS | desired=1 running=1 rollout=COMPLETED |
| api-taskdef-image | PASS | image tag is the plan commit |
| api-running-task-digest | PASS | 1 task runs sha256:40bb531f...39226 |
| worker-ecs-stable | PASS | |
| worker-ecs-desired-running | PASS | scaled to zero (allowed) |
| cloudwatch-alarms | FAIL | in ALARM: scholarchain-dev-bounded-neptune-capacity |

Smoke `healthz` 200 and `readyz` 200 in both windows (section 6). Earlier verify records (history):

| Record | Result |
|---|---|
| `dev-5e7f433d5682-20261111T043533Z.md` (api:5, worker:6, api scaled to zero) | FAIL: only `cloudwatch-alarms` (neptune-capacity in ALARM); all else PASS |
| `dev-5e7f433d5682-20261111T044816Z.md` (D-17 failure) | FAIL: `api-ecs-stable` waiter exit 255, `api-ecs-desired-running` desired=1 running=0, `worker-ecs-desired-running` desiredCount 0 without `--allow-zero-tasks`; image digest, task-definition image tag and alarms PASS (alarms: none) |

## 6. Smoke results (`scripts/smoke-test.sh`, tunnel on local port 18080, commit e33dcc9)

VALID evidence:
- `.ops/dev/smoke-e33dcc9d7520-20261111T234703Z.txt` (window 2020-2021, 2026-11-11T23:47:04Z, failures=2)
- `.ops/dev/smoke-e33dcc9d7520-20261111T235001Z.txt` (window 2022-2023, 2026-11-11T23:50:01Z, failures=2)

INVALID evidence (local Apache server owned port 8080; every response was a 404; not used): `.ops/dev/smoke-e33dcc9d7520-20261111T233539Z.txt`, `.ops/dev/smoke-e33dcc9d7520-20261111T234246Z.txt`. (That these two were 404s is from D-19; not re-checked by this agent.)

| Check | 2020-2021 | 2022-2023 |
|---|---|---|
| healthz | PASS 200 | PASS 200 |
| readyz | PASS 200 | PASS 200 |
| auth-required | PASS 401 | PASS 401 |
| metrics-not-routed | PASS 404 | PASS 404 |
| query-answered | **FAIL** ABSTAINED | **FAIL** ABSTAINED |
| claim-evidence | **FAIL** no usable evidence id on claims | **FAIL** no usable evidence id on claims |
| idempotent-replay | PASS 200, `Idempotent-Replay=true` | PASS 200, `Idempotent-Replay=true` |
| idempotency-conflict | PASS 409 | PASS 409 |
| missing-idempotency-key | PASS 400 | PASS 400 |
| graph-node | PASS 200, nodeId scr:v2:b6536582f8c652cbe9010d0c377fbdc6 | PASS 200, same nodeId |
| graph-neighbors | PASS 200, count=3, pages=1: scr:v2:1be54885e6008e1dc1a4cde5083e3dda, scr:v2:7aed47d2985999b60d1eaab69f03929b, scr:v2:93b499e283f6214df09c137581d72e87 | PASS 200, count=3, pages=1: scr:v2:5c2725f2f4c4733ed48a3ef3727e8c28, scr:v2:64cb3a4fe433e17e52d95262235d3973, scr:v2:ce5a343886854e234a110e2fbf815873 |

The neighbor counts match the fixture expectation recorded in D-07 (Alma Testfixture: Boris, Cleo, Dario in 2020-2021; D. Testfixture, Elin, Farid in 2022-2023; IDs match by prefix). 9 of 11 checks PASS in each window.

### Known issue (D-07)
LLM planning and synthesis on Amazon Nova 2 Lite (`us.amazon.nova-2-lite-v1:0`) does not yield a usable answer: `POST /v1/query` returns ABSTAINED and the answer carries no claim evidence IDs. Spike attempt 6: PLAN `schemaValid` 8/31, SYNTHESIZE 0/4, all 15 questions abstained (D-07). The smoke gate was passed on the deterministic path (resolver and graph routes) by human decision; the two FAILs are honest and expected. This is not a regression of the deploy. The retained smoke script output still reports `failures=2`.

## 7. Alarms

`scholarchain-dev-bounded-neptune-capacity` was in ALARM at the S8 verify (and at the first 5e7f433 verify). D-19: Neptune Serverless reaches the 4 NCU maximum after the instance starts and the loaders run; a prior day's hourly average was about 1.6. It is a cost/capacity alarm, not a critical service alarm, and the human accepted it for the smoke test. No other alarm was in ALARM at the e33dcc9 verify. The cause is not diagnosed (backlog).

## 8. Fixture load (S9, `fixture-load/*/fixture-load-evidence.env`)

100 fixture files, `fixture_files_sha256` 3ce593d742888e6709256f9518f68102c9f27963e0b60950aaf6b3512832aa88 (final run); upload skipped (100 identical objects) in every run. approval_ref `phase-14-smoke`, scope `bounded`, loader order run, graph, vector, `--with-summary-texts` on the run loader, timeout 1800 s.

| Run | Task defs | Run loader | Graph loader | Vector loader |
|---|---|---|---|---|
| 5744d3b ...T080015Z | run :4 | no exit code recorded (run_started None) | not run | not run |
| 5744d3b ...T083401Z | run :4 | exit 1 (about 36 s): snappy native library not writable (D-15) | not run | not run |
| 5e7f433 ...T042308Z (bundle b6917da3...) | :5 | exit 0 (about 46 s) | exit 0 (about 98 s) | exit 0 (about 46 s) |
| e33dcc9 ...T223110Z (bundle 7eeb37bf...) | :6 | exit 0 (about 45 s) | exit 0 (about 53 s) | exit 0 (about 44 s) |

Durations are computed from ECS started/stopped timestamps in the evidence files. D-16 reports different task-level figures for the 5e7f433 run (64 s, 125 s, 64 s; 7 m 06 s total), likely including task provisioning; the discrepancy is not resolved. D-19: in the final redeploy all three loaders exit 0, the graph is 31 nodes and 50 edges, pointer `AlreadyCurrent` (Neptune cluster storage survived the first session cleanup).

## 9. Incident

14-INC-01 (`docs/incidents/2026-11-10-s9-snappy-native-lib.md`): run loader exit 1 with `UnsatisfiedLinkError` for snappyjava, because the task `/tmp` volume was root-owned under `readonlyRootFilesystem` while the container runs as uid 10001. Fix: `/tmp` owned by 10001:10001, mode 0700, declared `VOLUME` in `docker/services/Dockerfile`, plus mapping `LinkageError` to exit 9. Resolved by the S9 rerun on 5e7f433 (D-16). Follow-ups F3 to F9 remain open.

Second defect found at S8 (D-17): api exit code 2 (`ExitConfig`) loop. Root cause: `AwsWiring.llm` left the model version defaulting to the model ID, which contains `:` and is rejected by `IdSyntax.isVersionToken`. Fixed in e33dcc9 (`modelVersionToken`; composition problems now logged, redacted). Verified by the S8 result above.

## 10. Rollback actions

None. No `rollback.sh` step was run. Failures were fixed forward under human decisions. Nothing was rolled back or restored from a prior release.

## 11. Manual actions disclosed by the human

- **ECR `put-image` retag (D-15):** the human added tag 62623449 to the 5744d3b image outside the scripts because `package.sh` pushed HEAD's tag while the task definitions used the plan's commit. The manifest digest changed (`f399...`) through whitespace; layers are the same. Must be disclosed in `human-gate.md`.
- **`outputs.json` re-indent (D-19 backlog):** `deploy.sh` writes it minified but `sc_json_get` expects indentation; the human re-indented it by hand after each apply.
- **Stash usage (D-17):** the human stashed uncommitted changes as `stash@{0}` during S11 because `cleanup.sh` refuses a dirty tree, then popped it and committed as e33dcc9 (D-19: "The stashes are popped").
- **Docker on Windows workaround (D-15):** `DOCKER_CONFIG=~/.docker-ecr` with a placeholder auth entry, because the wincred helper failed.
- **Bootstrap IAM applies:** run by the human with the SSO profile (D-10, D-11, D-12, D-18); the plan files are not in this archive.
- **Smoke ports:** `--local-port 18080` used because a local Apache server owns 8080.
- Not in evidence: whether the human made any other manual changes (not verified).

## 12. Cleanup (S11)

Earlier partial session cleanup `.ops/dev/cleanup-20261111T061320Z` (copy in the archive, D-18): PARTIAL. 131 resources removed (endpoints, ALB, ECS services, Neptune instance); Terraform failed because tf-cleanup lacked `ecs:DeregisterTaskDefinition` (the action has no resource type), leaving the Neptune cluster, its parameter and subnet groups, the Neptune security group, data subnets and VPC; sections hosted-zones, log-groups and tagged-resources were UNKNOWN (266 UNVERIFIED). Fixed by 14-I9 in the bootstrap.

Final session cleanup `.ops/dev/cleanup-20261111T235909Z` (D-19; report read directly, 440 lines):
- cleanup apply OK, 144 resources destroyed (Neptune cluster and instance, parameter and subnet groups, VPC, Cloud Map namespace, private DNS zone, state machine, endpoints, ALB, ECS); task definitions were deregistered, so the 14-I9 fix worked.
- Report totals: REMOVED 204, REMAINS 135, UNEXPECTED 101 (204 + 135 + 101 = 440, matching the file).
- REMAINS (data tier, by design): buckets (access-logs, artifact, curated, raw), ECR repository (4 images), KMS key, two Secrets Manager secrets, DynamoDB tables, IAM and EMR support resources in state.
- The report shows `neptune scholarchain-dev-bounded-graph` as REMOVED.
- All 101 UNEXPECTED are stale Resource Groups Tagging API listings (for example an EC2 demo instance and security-group rules). The human verified directly: the demo instance is gone, the sample security-group rule is NotFound, and there are 0 VPCs, 0 endpoints and 0 ALBs (D-19; not independently verified by this agent).
- The Neptune audit log group may need `--accept-remaining` or human deletion (R9 watch item, D-18); its final state is not recorded in the evidence read.

## 13. Costs

Not recorded in the evidence. Only estimates exist, none verified: D-16 note, list-price estimate of about USD 0.16 per hour at 1 NCU and 0.64 per hour at 4 NCU, with the stack at about USD 0.5-0.6 per hour (D-17); the orchestrator's rough estimate of USD 15-21 for Neptune alone over the first roughly 33 hours exceeds the USD 10 placeholder threshold (escalation rule 6) and should be recorded by the human in `human-gate.md`. Cost Explorer figures were being checked by the human and are not in the files read. No cost was estimated for the second session (22:08 to 23:59 UTC, 2026-11-11).

## 14. Backlog (D-19, plus items noted in the evidence)

1. `smoke-test.sh`: check that the local port is free before opening the tunnel (it reported "port forward is up" while Apache owned 8080).
2. `neptune-capacity` alarm: threshold or evaluation window; consider a dev maximum of 2 NCU; diagnose why an idle 31-node graph sits at maximum.
3. `deploy.sh` writes `outputs.json` minified while `sc_json_get` expects indented JSON.
4. `package.sh` tags the image with HEAD while task definitions use the plan commit; check tag equals the applied plan's commit.
5. Windows: ECR login fails with the wincred helper (workaround above).
6. Cleanup report should confirm "tagged" leftovers with the service API, or retry after a delay, before calling them UNEXPECTED.
7. ops-read lacks `logs:DescribeLogGroups` (log-groups UNKNOWN); 14-I9 says source already holds it, so live IAM may differ from source: check with a bootstrap plan for drift and route to infra-engineer.
8. Also open from earlier decisions: QuerySpec 504 flake (D-16), 14-INC-01 follow-ups F3 to F9, `-XX:ErrorFile=/tmp/...` option (D-15), nesting-flattening proposal for planner schema (D-07), review backlog items (R1 to R9 minors and nits).

## 15. Release record

No release record was written under `reports/releases/`. This work order requested only the deployment report, no role template was found that requires a release manifest for a smoke deploy, and the stack was torn down at S11 so no revision remains deployed. The release manifest belongs to Phase 17 (release), per the lifecycle routing in `docs/agents.md`.

## 16. Limitations of this report

- Written from human-collected files; no live verification. All outcomes are as recorded by the human's runs.
- Not verified: the full middle of the apply-5 plan checksum (see section 2), the image digest of the retagged `62623449` image, per-service task-definition revisions before 5e7f433, any cost figures, the content of the invalid smoke files, the bootstrap plans.
- Account ID, bucket names, ARNs and the bearer token are intentionally omitted.
