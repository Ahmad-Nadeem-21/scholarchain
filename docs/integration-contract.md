# ScholarChain integration contract (`integration-contract-v4`)

**Status: APPROVED (Phase 10 D-02, 2026-11-01; amended 2026-11-02 by Phase 11 D-02, D-03, D-04, D-05 and D-06; bumped to `integration-contract-v2` by Phase 11 D-06 item 5, to `integration-contract-v3` by Phase 13 D-02 item 11 and to `integration-contract-v4` by Phase 14 D-04 item 1, see the Changelog).** Changes need the human's approval (Phase 8 D-02 item 5).

Author: documentation-engineer, from repository state read on 2026-11-01. No AWS or network call was made. The human approved the draft with changes in Phase 10 D-02 (`docs/agent-runs/phase-10/decisions.md`); every value marked `PROPOSED` below was approved by D-02 (see section 11), except where an item says "to be verified by infra-engineer", which stays unverified. Values taken from the repository carry a `file:line` citation. Paths are relative to the repository root.

Placeholders: `<ACCOUNT_ID>`, `<REGION>`, `<env>`, `<scope>`, and Terraform output names written as `tf:<output_name>`. No ARN, account ID, or secret value appears here.

## 1. Scope, approval, versioning

| Item | Statement |
|---|---|
| Purpose | Shared contract between the app track (Phase 10 services; Nov 12-14 real adapters) and the infra track (Phase 12 Terraform). Source: `docs/agent-runs/phase-08/decisions.md:21` (D-02 item 5). |
| Approval | Only the human approves this document and every later change to it (same line). The status line above reads APPROVED (Phase 10 D-02). Values labelled `PROPOSED` in the sections below are approved by D-02 (section 11); labels are kept only as a record of which values the repository did not already fix. AWS facts labelled "to be verified by infra-engineer" remain unverified. |
| Authoring | documentation-engineer writes this file (`docs/**`). It changes no implementation. A value that the app track must change in code is routed to that module's owner, and a Terraform value is routed to infra-engineer. |
| Versioning | Contract version `integration-contract-v4` (bumped from `-v3` by phase-14 D-04 item 1; `-v3` came from `-v2` by phase-13 D-02 item 11; `-v2` came from `-v1` by phase-11 D-06 item 5; see the Changelog). A change to a name, key, port, environment variable, or IAM action after approval bumps the version (`-v5` next) and is listed in a changelog at the end of this file. Wording-only edits do not bump it. |
| Environments | `dev` (default) and `staging` only. `modules/core/src/main/scala/scholarchain/core/config/Config.scala:493-495` (`DeploymentEnvironment`), validated at `Config.scala:751-760`; `CLAUDE.md` "Approved environments". |
| Run scopes | `bounded` and `full` only. `modules/core/src/main/scala/scholarchain/core/model/Enums.scala:197-199`; validated at `Config.scala:772-782`; reference default `bounded` at `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml:19-20`. |

## 2. Naming scheme

Single pattern, approved (D-02; originally `PROPOSED`, reason: the storage code already composes DynamoDB names as `<prefix>-<env>-<scope>-<logical>`, `modules/storage/src/main/scala/scholarchain/storage/dynamodb/DynamoModel.scala:605,622`, so one pattern for all resources keeps names greppable):

```
scholarchain-<env>-<scope>-<resource>        (scope-bound resources)
scholarchain-<env>-<resource>                (env-bound resources, shared by scopes)
```

`SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX` is therefore `scholarchain` (PROPOSED). Globally unique names (S3 buckets) append `-<ACCOUNT_ID>` (PROPOSED, reason: S3 bucket names are global; the account ID is a placeholder here and a Terraform variable there, never hardcoded).

### 2.1 Length and character limits

| Resource | Limit | Source |
|---|---|---|
| DynamoDB table | 3 to 255 chars of `[a-zA-Z0-9_.-]` | `DynamoModel.scala:312-327` |
| DynamoDB prefix (`stores.dynamodb_table_prefix`) | 1 to 64 chars of `[A-Za-z0-9_.-]` | `Config.scala:811` |
| S3 bucket (`storage.*_bucket`, `stores.vector_bucket`) as accepted by core | `^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$`, so 3 to 63 chars | `Config.scala:747` |
| S3 Vectors bucket | 3 to 63 chars, lowercase letters, digits, hyphens | `modules/storage/src/main/scala/scholarchain/storage/vectors/VectorLayout.scala:195` |
| S3 Vectors index | 3 to 63 chars of `a-z0-9-.` | `VectorLayout.scala:197,202`; `modules/storage/README.md:224` |
| Neptune endpoint | host `[A-Za-z0-9.-]+` with optional `:port` | `Config.scala:748,809` |
| SQS queue name, Neptune cluster identifier, IAM role name, ECR repository, ECS cluster/service, CloudWatch log group, Step Functions state machine, KMS alias | limit to be verified by infra-engineer | not stated in the repository |

Worst-case lengths for the `PROPOSED` pattern (env `staging`, scope `bounded`, 12-digit account): `scholarchain-staging-bounded-curated-<12 digits>` is 48 chars, inside 63. Longest vector index `topic-institution-summary-v1-staging-bounded` is 44 chars, inside 63.

### 2.2 Instantiation for env `dev`

The run scopes the repository uses are `bounded` and `full` (section 1). `bounded` is the only scope the schedule covers (smoke deploy Nov 14, bounded session Nov 17-19, `phase-08/decisions.md:22-23`). `full` rows show the name only. Whether `full` is created at all is decided by C-2 (section 11): `full` is named but not created until a human approves its cost.

| Resource | Name for `dev`, `bounded` | `dev`, `full` | Basis |
|---|---|---|---|
| DynamoDB `run-ledger` | `scholarchain-dev-bounded-run-ledger` | `scholarchain-dev-full-run-ledger` | logical name `RunLedger.scala:91` |
| DynamoDB `entity-link-cache` | `scholarchain-dev-bounded-entity-link-cache` | same pattern | `EntityLinkCache.scala:89` |
| DynamoDB `artifact-registry` | `scholarchain-dev-bounded-artifact-registry` | same pattern | `ArtifactRegistry.scala:43` |
| DynamoDB `query-session` | `scholarchain-dev-bounded-query-session` | same pattern | `QuerySession.scala:490` |
| DynamoDB `evidence-bundle` | `scholarchain-dev-bounded-evidence-bundle` | same pattern | `EvidenceBundle.scala:281` |
| S3 vector bucket | `scholarchain-dev-vectors-<ACCOUNT_ID>` | same bucket | one vector bucket, scopes kept apart by index name and claim: `modules/storage/README.md:217-220` |
| S3 vector indexes | `researcher-profile-v1-dev-bounded`, `collaboration-community-v1-dev-bounded`, `paper-abstract-v1-dev-bounded`, `collaboration-path-v1-dev-bounded`, `topic-institution-summary-v1-dev-bounded` | `...-dev-full` | `modules/storage/README.md:224` |
| S3 buckets | see section 3 | see section 3 | PROPOSED |
| Neptune cluster | `scholarchain-dev-bounded-graph` | `scholarchain-dev-full-graph` | PROPOSED (reason: one cluster per scope keeps the graph, the `RunPointer` and the scope claim of a scope apart; see C-5) |
| SQS embedding queue / DLQ | `scholarchain-dev-bounded-embedding-work` / `scholarchain-dev-bounded-embedding-work-dlq` | same pattern | PROPOSED; the DLQ name is `<queue name>-dlq` in `infra/terraform/modules/messaging/main.tf:22` |
| ECR repository | `scholarchain-dev-services` | shared | PROPOSED (one image, `docker/services/Dockerfile`; tags are immutable Git SHAs, `CLAUDE.md`) |
| ECS cluster | `scholarchain-dev-bounded` | `scholarchain-dev-full` | PROPOSED |
| ECS services | `scholarchain-dev-bounded-api`, `scholarchain-dev-bounded-embedding-worker`, `scholarchain-dev-bounded-embedder` (Phase 15 change set 2; name in `docs/agent-runs/phase-15/agent-report-36-infra-b1.md`, "Embedder service") | same pattern | PROPOSED, see C-4 and 4.5.2 |
| ECS one-off task definition (enqueue) | `scholarchain-dev-bounded-enqueue` (no service; `infra/terraform/modules/ecs/main.tf:662`) | same pattern | Phase 15 change set 2, `agent-report-38-infra-b2.md` item 4 |
| KMS key alias | `alias/scholarchain-dev` | shared | PROPOSED (one key per environment) |
| CloudWatch log groups | `/scholarchain/dev/bounded/<service>` | same pattern | PROPOSED |
| Secrets Manager | `scholarchain/dev/api-auth` | shared | PROPOSED, see section 8 |
| Secrets Manager (dev only) | `scholarchain/dev/smoke-token` (`infra/terraform/modules/smoke_token/main.tf:31` builds `<project>/<environment>/smoke-token`; the dev test pins the name, `environments/dev/tests/models_dlq_smoke.tftest.hcl:341`) | not created | see section 8 |

## 3. S3 layout and the Phase 7 Q3 decision

### 3.1 What the code already fixes

| Fact | Source |
|---|---|
| Config has three ordinary buckets: `raw`, `curated`, `artifact` | `reference-v1.yaml:26-29`; `Config.scala:498` |
| Zone to bucket: `raw` -> raw; `curated`, `graph`, `semantic-context` -> curated; `reports`, `logs`, `runs` -> artifact | `modules/storage/src/main/scala/scholarchain/storage/s3/KeyLayout.scala:76-83,119-123` |
| Raw key: `raw/<datasetId>/snapshot_date=<YYYY-MM-DD>/<relative>`; it has no scope and no env | `KeyLayout.scala:100-101,146` |
| Run-scoped key: `<zone>/env=<env>/scope=<scope>/run=<runDir>/<relative>` | `KeyLayout.scala:102-103,157` |
| Stable key (semantic summary text, evidence bundles): `<zone>/env=<env>/<kind>/<name>`; no scope | `KeyLayout.scala:104-107,195,207-211` |
| Scope marker `scholarchain-target/env=<env>/scope.json`, written once by conditional put. "A load target is one bucket in one environment. It records its run scope in one marker object ... a bounded run and a full run can never share an S3 load target. To run both scopes in one environment, a deployment configures different buckets for them." | `modules/storage/src/main/scala/scholarchain/storage/s3/TargetScope.scala:12-21`; marker claimed for the `runs` zone and the `semantic-context` zone, `S3RunLoader.scala:161-165` |
| Dataset manifest raw prefix `s3://${SCHOLARCHAIN_RAW_BUCKET}/raw/<dataset_id>/snapshot_date=${SNAPSHOT_DATE}/` | `datasets/dataset-manifest.yaml:41` |

Consequence (verified from the text above): the artifact bucket (zone `runs`) and the curated bucket (zone `semantic-context`) can serve only one run scope per environment as the code stands. The raw bucket carries no marker and no scope in its keys.

### 3.2 The two options (Phase 7 Q3, deferred to Phase 12: `phase-07/decisions.md:169`)

| Concern | Option A: bucket per (env, scope) for curated and artifact | Option B: one bucket per env, prefix per scope |
|---|---|---|
| Fit with current code | Matches it. `TargetScope` already refuses a second scope in one bucket. | Needs a storage change: the marker and `KeyLayout.scopeMarker` would have to become scope-aware (`storage-engineer`, plus tests). Config would also need the same bucket twice or a scope-prefixed key base. |
| IAM scoping | Resource policy by bucket ARN. A bounded-scope role cannot name a `full` bucket at all. | Resource policy by prefix (`.../env=dev/scope=bounded/*`). One wrong wildcard widens it to other scopes. Stable keys (`semantic-context/env=<env>/summaries/`, `reports/env=<env>/evidence-bundles/`) have no scope segment, so they cannot be scoped by prefix at all. |
| Lifecycle and deletion safeguards | Per-bucket versioning, lifecycle, and `prevent_destroy` per scope. Bounded buckets can be marked ephemeral and `full` persistent. | One lifecycle configuration with prefix filters. Versioning and deletion protection are all-or-nothing for the bucket. |
| Bucket-count quota | 2 buckets per (env, scope) plus raw: `dev` and `staging` with both scopes is up to 9 ordinary buckets. S3 general-purpose bucket quota per account: limit to be verified by infra-engineer (not stated in the repository). | 3 buckets per env: 6 for two environments. |
| Cleanup blast radius | Cleanup of a scope removes whole buckets of that scope only; `scripts/cleanup.sh` lists them first (`docs/course-spec.md:1857`). Graded `full` evidence is not in the same bucket as a throwaway `bounded` run. | Cleanup of a scope is a prefix deletion inside a shared bucket: closer to the "recursive S3 delete" that `CLAUDE.md` blocks for agents, and a prefix typo can reach another scope. |
| Raw data | Not duplicated if one raw bucket per environment is shared (raw is scope-free). | Same. |

Decided: **Option A**, approved as C-1 (D-02; originally `PROPOSED`, reason: it is the only option that works with the code as merged and gives bucket-level IAM and deletion safeguards; Option B costs a storage change and weakens both). Raw bucket: one per environment, shared by scopes, `PROPOSED` (reason: raw keys carry no scope, `KeyLayout.scala:100-101`).

### 3.3 Area map (Option A, env `dev`, scope `bounded`)

| Area (spec Phase 12, `course-spec.md:1785`) | Bucket (`PROPOSED` name) | Config variable | Key prefix as coded |
|---|---|---|---|
| raw | `scholarchain-dev-raw-<ACCOUNT_ID>` | `SCHOLARCHAIN_RAW_BUCKET` | `raw/` (`KeyLayout.scala:146`); `subset/` per `dataset-manifest.yaml:42` |
| curated | `scholarchain-dev-bounded-curated-<ACCOUNT_ID>` | `SCHOLARCHAIN_CURATED_BUCKET` | `curated/env=dev/scope=bounded/run=<runDir>/` |
| graph (Spark output; Neptune bulk-load source) | same curated bucket | same | `graph/env=dev/scope=bounded/run=<runDir>/` |
| rag (semantic-context summary text) | same curated bucket | same | `semantic-context/env=dev/summaries/<summaryId>.txt` (`KeyLayout.scala:195`) |
| artifact (run manifests, load records) | `scholarchain-dev-bounded-artifact-<ACCOUNT_ID>` | `SCHOLARCHAIN_ARTIFACT_BUCKET` | `runs/env=dev/scope=bounded/run=<runDir>/` |
| report (evidence bundles, reports) | same artifact bucket | same | `reports/env=dev/evidence-bundles/<bundleId>.json` (`KeyLayout.scala:207-211`); `reports/env=dev/scope=bounded/run=<runDir>/` |
| log | same artifact bucket | same | `logs/env=dev/scope=bounded/run=<runDir>/` |
| Neptune bulk-load staging | same curated bucket | same | prefix not fixed in the repository (`BulkLoadPlan.stagingPrefix` is an input, `BulkLoadPlan.scala:46-49`). PROPOSED: `graph/env=<env>/scope=<scope>/staging/` (reason: stays inside the loader's `graph` zone). |

Stable-key note: because summary text and evidence bundles have no scope segment (`KeyLayout.scala:104-107`), they are shared by every run in one bucket; Option A keeps that sharing inside one scope.

Bucket properties (versioning, encryption, public-access block, lifecycle, deletion safeguards) are infra-engineer's to define per `course-spec.md:1786-1787`. Proposed minimum, `PROPOSED`: SSE-KMS with the environment key, public access blocked, versioning on for curated and artifact. Deletion safeguards follow section 10 (superseding the earlier "`prevent_destroy` outside cleanup mode" proposal): `dev` has none; `staging` is protected through the `protect_stateful` protected variants, which carry `prevent_destroy` (`infra/terraform/README.md`, "Protected and unprotected variants"; the README text was read, the Terraform source and a plan were not checked by this document).

## 4. Data stores, queue, registry, compute

### 4.1 DynamoDB (billing mode and PITR are infra-engineer's call, `course-spec.md:1799-1800`)

Table name `<prefix>-<env>-<scope>-<logical>`. All keys are strings. A scope item in each table records its own environment and scope (`RunLedger.scala:84`; `DynamoModel.scala:603-606`).

| Logical name | Partition key | Sort key | TTL attribute | Runtime access | Source |
|---|---|---|---|---|---|
| `run-ledger` | `runId` | `sk` | none (audit, `RunLedger.scala:87`) | read (shared vector pointer: `runId = "scholarchain-target"`, `sk = "vector-pointer#current-run"`, `modules/storage/README.md:109-110`) | `RunLedger.scala:91-98` |
| `entity-link-cache` | `entityId` | `sk` | none (`EntityLinkCache.scala:74`) | read | `EntityLinkCache.scala:89-91` |
| `artifact-registry` | `runId` | `sk` | none (`ArtifactRegistry.scala:25`) | read | `ArtifactRegistry.scala:43-45` |
| `query-session` | `sessionId` | `sk` | `expiresAt`, epoch seconds (`QuerySession.scala:163,457-459`) | read and conditional write | `QuerySession.scala:490-492` |
| `evidence-bundle` | `bundleId` | `sk` | none (`EvidenceBundle.scala:256`) | conditional write (put-if-absent) and read | `EvidenceBundle.scala:281-283` |

No global or local secondary index is coded (`RunLedger.scala:87`, `ArtifactRegistry.scala:22`). Only the `query-session` table needs TTL enabled on `expiresAt`; the others must have none.

Proposals, each `PROPOSED`: billing mode on-demand (reason: bounded, bursty load with no capacity history); point-in-time recovery on for `run-ledger`, `artifact-registry`, `evidence-bundle`, `entity-link-cache` (reason: they are audit or the only runtime source) and off for `query-session` (reason: disposable working state, `QuerySession.scala:457-459`); deletion protection per section 10 (superseding the earlier "non-ephemeral environments" proposal, `course-spec.md:1837`): off in `dev`, on in `staging` through the service `deletion_protection` setting plus the `prevent_destroy` protected table variants (`infra/terraform/README.md`; README text read, Terraform not checked here); SSE with the environment KMS key.

### 4.2 Neptune

| Item | Value | Source |
|---|---|---|
| Cluster name | `scholarchain-<env>-<scope>-graph` | PROPOSED |
| Port | 8182 (default of `GraphEndpoint`) | `modules/storage/src/main/scala/scholarchain/storage/neptune/GraphCredentials.scala:68` |
| Endpoint variable | `SCHOLARCHAIN_NEPTUNE_ENDPOINT`, `host` or `host:port` | `Config.scala:151,748`; `GraphCredentials.scala:71` |
| Authentication | IAM database authentication on. Runtime credential is a reader IAM role holding only `neptune-db:ReadDataViaQuery`; the loader credential is a separate writer role. Credentials are references (IAM role ARN or Secrets Manager secret ARN), never key material. | `GraphCredentials.scala:6-55`; `phase-07/decisions.md:991` |
| Scope claim | single `ScopeClaim` node with string properties `environment` and `runScope` | `phase-07/decisions.md:993` |
| Capacity mode | serverless with a low bounded maximum capacity for `bounded`, one cluster per (env, scope): approved as C-5 (D-02). Cost impact stays a human gate. | `course-spec.md:1803` |
| Encryption, backups, deletion protection (non-ephemeral), subnet and parameter groups | required by spec; values for infra-engineer | `course-spec.md:1805` |
| Bulk loader | the Neptune `/loader` request uses a cluster-associated IAM role that reads the staging prefix. Its ARN is supplied to the loader task as `stores.neptune_bulk_load_role_arn` (`SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN`, section 5; phase-12 D-03 item 4, now in core: `modules/core/src/main/scala/scholarchain/core/config/Config.scala:551-556`, loader-only reader `ProfileSettings.neptuneBulkLoadRoleArn` at `ServicesConfig.scala:332-338`); this is distinct from `stores.neptune_writer_role_arn`, the loader process role. The plan fixes `format = opencypher`, `mode = NEW`, `parallelism = MEDIUM` | `BulkLoadPlan.scala:21-34` |

### 4.3 S3 Vectors

One vector bucket (`stores.vector_bucket`, `SCHOLARCHAIN_VECTOR_BUCKET`), name `PROPOSED` in section 2.2. Five indexes per (env, scope), created by Terraform only. The loader and the reader only verify them (`modules/storage/README.md:213-220`).

| Index name pattern | `<index type>-<env>-<scope>` | Source |
|---|---|---|
| Index types | `researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`, `collaboration-path-v1`, `topic-institution-summary-v1` | README:224 |
| Data type | `float32` | README:225 |
| Embedding model | `amazon.titan-embed-text-v2:0` (approved, C-8, D-02). Availability in us-east-1 to be verified by infra-engineer. | `phase-10/decisions.md` D-02 item 2 |
| Dimension | `1024` (approved, C-8), set through `models.embedding_dimension` (allowed range 1 to 4096; the repository fixes no value, so 1024 is within range and conflicts with nothing in the code) | README:226; `reference-v1.yaml:62`; `VectorLayout.scala:85` |
| Distance metric | `cosine` (approved, C-8), set through `models.embedding_distance_metric` (`cosine` or `euclidean`) | README:227; `reference-v1.yaml:63` |
| Non-filterable metadata keys | exactly `evidenceIds`, `textHash` | README:228 |
| Tags (the claim) | `scholarchain:claim-version = s3v-index-scope-v1`; `scholarchain:environment`; `scholarchain:run-scope`; `scholarchain:index-type` | README:229 |
| Index mode | ENHANCED recommended in the Phase 7 record but "open question"; depends on the bucket creation date | README:230; `phase-07/decisions.md:802` |
| Encryption | open for infra-engineer (SSE-S3 or KMS). `PROPOSED`: KMS with the environment key (reason: one key policy for all stores). | README:231 |

Dimension, metric and non-filterable keys are immutable once an index exists (README:233).

### 4.4 SQS embedding work queue and dead-letter queue

The SQS adapter is built in the Nov 12-14 step (README:133). Semantics the queue must match (README:136-152):

| Item | Value | Source |
|---|---|---|
| Message | `embedding-work-item-v1` JSON, never the text, at most 8 KiB | README:136-139 |
| Message, Phase 15 change set 2 | `embedding-work-item-v2`, defined as `EmbeddingWorkItem.VersionWithMetadata` in `modules/storage/src/main/scala/scholarchain/storage/vectors/EmbeddingWorkQueue.scala:187`. It carries the vector metadata inline next to the `textRef`; the text is still never in the message. Fields, size limits and cross-checks: `docs/agent-runs/phase-15/agent-report-37-storage-s3.md`, section "Message schema" (not copied here). v1 stays in use by the in-process loader queue; the embedder poisons a v1 message. | `EmbeddingWorkQueue.scala:187`; report 37 |
| Batch | 1 to 10 for send and receive | README:144 |
| Delivery | at-least-once, visibility lease, DLQ after `maxReceiveCount` receives | README:145-148 |
| Standard or FIFO | Standard. `PROPOSED` (reason: the work key already makes duplicates idempotent, README:140-143, so FIFO ordering is not needed). | |
| Visibility timeout / `maxReceiveCount` | 300 s / 3. `PROPOSED` (reason: the in-load defaults are a 5-minute lease and 3 receives, README:157-158). | |
| DLQ | `<queue>-dlq`; readable, never purged by an agent (README:148-149). Retention: the Terraform variable `dlq_retention_seconds` (`infra/terraform/modules/messaging/main.tf:23`). | |
| DLQ URL for the worker (phase-13 D-02 item 8) | Optional core key `stores.embedding_dlq_url`, variable `SCHOLARCHAIN_EMBEDDING_DLQ_URL`, reference default null (`modules/core/src/main/resources/scholarchain/config/reference-v1.yaml:45`; `modules/core/src/main/scala/scholarchain/core/config/Config.scala:180,568-573`), checked as an SQS queue URL when set (`ServicesConfig.scala:347-353,355-371`). Only the embedding worker task receives it: `worker_environment` at `infra/terraform/modules/stack/main.tf:67-75`, value `tf:embedding_dlq_url` (`modules/stack/outputs.tf:84-86`). The worker role may read the DLQ attributes only (section 7.2). The services profile neither reads nor refuses the key (report `docs/agent-runs/phase-13/agent-report-01-domain-d1.md`). The storage adoption of `ProfileSettings.embeddingDlqUrl` for the depth check is a follow-up listed in that report and is not verified here. | `ServicesConfig.scala` as cited |
| Encryption | SSE with the environment KMS key. `PROPOSED`. | |

### 4.5 ECR and ECS

| Item | Value | Source |
|---|---|---|
| Image | one services image from `docker/services/Dockerfile`; fat jar `app.jar`; non-root UID/GID 10001; the Dockerfile declares no `EXPOSE` and no listen port | `docker/services/Dockerfile:14-26` |
| Local tag | `scholarchain-services:local` | `build.sbt:232` |
| ECR repository | `scholarchain-<env>-services`, immutable tags, scan on push | name PROPOSED; immutability and scan from `course-spec.md:1819` and `CLAUDE.md` |
| Image tag | Git SHA | `CLAUDE.md` security invariants |
| Heap | JVM sets heap to 50% initial and 75% max of the container memory limit; the task size in Terraform decides it | `Dockerfile:24-26` |
| Services | `modules/services/` has no main sources yet (the Phase 10 deliverable). The spec requires Query, Jobs, Evidence, Graph exploration, Explain/audit APIs and operations endpoints (`course-spec.md:1591-1622`) and allows "a justified consolidation that preserves independent scaling" (`course-spec.md:1821`). `PROPOSED`: one `api` ECS service (all routes) plus one `embedding-worker` service. Approved as C-4 (D-02); justification in 4.5.1. Phase 15 change set 2 adds a third ECS service, the `embedder` (4.5.2). The "no main sources yet" statement is history from Phase 10; `modules/services/` now has sources. | |
| Task size, desired count, autoscaling maximum | bounded values from infra-engineer; any raise of a declared maximum is a human gate (`docs/agents.md` escalation rule 6) | |

#### 4.5.1 Why one `api` service plus `embedding-worker` (C-4, D-02; a third service, `embedder`, was added in Phase 15 change set 2, see 4.5.2)

The course spec's Phase 12 wording allows "services for query, graph retrieval, vector retrieval, ranking, answer synthesis, verification, and workers, or a justified consolidation that preserves independent scaling where needed" (`docs/course-spec.md:1821`). The consolidation into one `api` service is justified by these facts:

- The API routes share one process and one set of read ports (graph, vector, DynamoDB, S3), so separate services would duplicate the same connections and configuration.
- The slow path (query execution) is isolated inside the process by the bounded in-process async executor that rejects when full (Phase 10 D-02 P-2) and by per-route timeouts, so a slow query cannot starve the cheap routes without hitting an explicit bound.
- The work that needs independent scaling, embedding, runs outside the `api` service and scales on queue depth. As approved in D-02 that was the `embedding-worker` service. Since Phase 15 change set 2 the queue consumer is the separate `embedder` service (4.5.2); in dev the `embedding-worker` backlog scaling is switched off (`infra/terraform/environments/dev/terraform.tfvars:36`). The `api` consolidation itself is unchanged.
- Splitting the `api` service later needs no contract change beyond names (service names, log groups, target groups), because the routes, ports, environment variables and IAM actions of section 7.1 are already the same for each part.

#### 4.5.2 The `embedder` service and the enqueue one-off task (Phase 15 change set 2)

Source: `docs/agent-runs/phase-15/agent-report-36-infra-b1.md`, `-37-storage-s3.md`, `-38-infra-b2.md`. Results label (M5): FIXTURE (Terraform tests with mock providers, sbt tests). Nothing here was planned, applied or run on AWS; add/change/destroy counts were NOT RUN (report 38).

| Item | Statement |
|---|---|
| Purpose | A third runtime ECS service that consumes the embedding work queue (4.4) and writes the same vectors, keys and metadata as the batch vector loader (report 37). The `embedding-worker` task has no entry point of its own (report 36, "Worker hazard"). |
| Entry point | `scholarchain.storage.cli.EmbedderMain` (`modules/storage/src/main/scala/scholarchain/storage/cli/EmbedderMain.scala`), same services image, exec-form `java ... -cp /app/app.jar` (`infra/terraform/modules/ecs/main.tf:50`; class default `infra/terraform/modules/ecs/variables.tf:197-200`). |
| Service | `scholarchain-dev-bounded-embedder`, desired count 0 at rest, private subnets, no public IP, no ingress. Task size 256 CPU / 1024 MiB is an assumption (report 36, "Embedder service"). |
| Scaling | Minimum 0 (`embedder_min_tasks`, 0 or 1, `variables.tf:291-298`), maximum 4 (`embedder_max_tasks`, validated 1 to 4, `variables.tf:302-311`; raising it is a human gate). Step scaling on queue backlog: policy `...-embedder-scale-out` (`main.tf:482-483`) from alarm `...-embedder-backlog-scale-out` (`:516`); scale-in to 0 by policy `...-embedder-scale-in` (`:531-532`) from alarm `...-embedder-idle-scale-in` (`:555`). Step sizes and cooldowns: report 36, "Step scaling". |
| Queue flags fed from Terraform | The container command passes the queue's visibility timeout and `maxReceiveCount` from the messaging module outputs, and the process refuses to start if the queue differs (reports 37, 38 item 1). `embedding_max_receive_count` (default 3, validated 1 to 10) feeds both (report 38 item 5). |
| Enqueue task | Not a service. One-off task definition `scholarchain-dev-bounded-enqueue` (`main.tf:662`, container `enqueue` at `:684`), entry point `scholarchain.storage.cli.EnqueueMain` (`:689`), task role = the existing vector loader role (no IAM change). Started with a run-task override `--output-root s3://<curated bucket>/graph/env=<env>/scope=<scope>/run=<run dir> --max-items <1..20000> [--ignore-stored]` (reports 37, 38). The embedder does not advance the run pointer; the vector loader is run afterwards to publish it (report 37, Risks 3). |
| IAM | Section 7.2a. |
| Not verified | Whether `deploy.sh verify`, `run-bounded-pipeline.sh` and the fixtures handle the embedder and the enqueue task is script work requested of infra-engineer in report 36 and was not checked here. |

## 5. Environment variables

All services load configuration with the core loader. Precedence, lowest to highest: `reference-v1.yaml`, the file named by `SCHOLARCHAIN_CONFIG_FILE`, environment variables (`reference-v1.yaml:10-12`; `Config.scala:363,404`). No key holds a secret (`reference-v1.yaml:12`). Terraform supplies values as ECS task-definition environment entries from the stated output; nothing is baked into the image.

Service columns: **API** = the `api` service(s), **WRK** = `embedding-worker`. The `embedder` service (4.5.2) receives the worker environment map (report 36) and sets `SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS` (report 38 item 2); read WRK as WRK/embedder. "Req" means the loader errors when the value is missing after merging (`ConfigContract.keys` required flag, `Config.scala:127-202`). Which service reads which key is not coded yet (no service sources), so the service columns are `PROPOSED` (reason: derived from what each service must do).

| Variable | API | WRK | Req | Supplied by |
|---|---|---|---|---|
| `SCHOLARCHAIN_CONFIG_FILE` | opt | opt | no | not used on ECS; `PROPOSED` unset (all values come from task-definition environment) |
| `SCHOLARCHAIN_ENV` | yes | yes | yes (reference default `dev`) | Terraform variable `environment` |
| `SCHOLARCHAIN_RUN_SCOPE` | yes | yes | yes (reference default `bounded`) | Terraform variable `run_scope` |
| `SCHOLARCHAIN_AWS_REGION` | yes | yes | yes | Terraform variable `region` (section 9) |
| `SCHOLARCHAIN_AWS_ACCOUNT_ID` | yes | yes | yes | Terraform data source (caller identity), not a literal |
| `SCHOLARCHAIN_RAW_BUCKET` | no | no | yes (core requires it for any process using `StorageSettings`) | `tf:raw_bucket_name` |
| `SCHOLARCHAIN_CURATED_BUCKET` | yes | yes | yes | `tf:curated_bucket_name` |
| `SCHOLARCHAIN_ARTIFACT_BUCKET` | yes | yes | yes | `tf:artifact_bucket_name` |
| `SCHOLARCHAIN_VECTOR_BUCKET` | yes | yes | yes | `tf:vector_bucket_name` |
| `SCHOLARCHAIN_NEPTUNE_ENDPOINT` | yes | no | yes | `tf:neptune_reader_endpoint` (reader endpoint for API) |
| `SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX` | yes | yes | yes | Terraform local `scholarchain` |
| `SCHOLARCHAIN_OPENSEARCH_ENDPOINT` | no | no | no | unset (optional tier, not planned) |
| `SCHOLARCHAIN_VECTOR_MAX_REJECTS` | no | no | default 0 | loader only; human decision in Phase 14 (`reference-v1.yaml:30-33`) |
| `SCHOLARCHAIN_GRAPH_WINDOWS`, `SCHOLARCHAIN_GRAPH_POLICY_VERSION`, `SCHOLARCHAIN_IDENTITY_POLICY_VERSION` | yes | no | yes | Terraform variables from the approved run's config (human-approved values) |
| `SCHOLARCHAIN_GRAPH_MAX_WINDOWS` | yes | no | default 64 | default |
| `SCHOLARCHAIN_MATCH_POLICY_VERSION`, `SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD`, `SCHOLARCHAIN_MATCH_REJECT_THRESHOLD`, `SCHOLARCHAIN_BRIDGE_ALGORITHM`, `SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE`, `SCHOLARCHAIN_BRIDGE_RANDOM_SEED` | no | no | not needed by services after C-9 (narrower view, below); still required by the full core loader used by batch jobs | batch jobs only; Terraform variables from the approved run's config |
| `SCHOLARCHAIN_EMBEDDING_MODEL_ID` | yes | yes | yes | Terraform variable; value `amazon.titan-embed-text-v2:0` (C-8, D-02). Availability in us-east-1 to be verified by infra-engineer. |
| `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION` | yes | yes | yes | Terraform variable; value not fixed by D-02 (to be set with the model verification by infra-engineer) |
| `SCHOLARCHAIN_EMBEDDING_DIMENSION` | yes | yes | yes | Terraform variable; value `1024` (C-8, D-02); the same value creates the vector indexes (section 4.3) |
| `SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC` | yes | yes | yes | Terraform variable; value `cosine` (C-8, D-02); the same value creates the vector indexes (section 4.3) |
| `SCHOLARCHAIN_SYNTHESIS_MODEL_ID` | yes | no | yes | Terraform variable `synthesis_model_id`; default `us.amazon.nova-2-lite-v1:0`, the Amazon Nova 2 Lite US geo inference profile (C-8 amended by phase-13 D-02 item 1; `infra/terraform/modules/stack/variables.tf:202-205`, foundation model `amazon.nova-2-lite-v1:0` at `:208-211`). The same variable feeds the task environment (`modules/stack/main.tf:56`) and the IAM grant of section 7.1 (report `agent-report-02-infra-i1.md`). Haiku `us.anthropic.claude-haiku-5-5` is a config-only switch-back by variables (access to it was denied on the account when last recorded, `docs/agent-runs/phase-12/human-gate.md:58`; current status not re-verified; the switch-back profile ID appears in `docs/agent-runs/phase-09/spike-runbook.md:31,94`). The `thinking` request field is sent only to Anthropic model IDs, never to Nova: `toConverse` adds `thinking.type = disabled` only when `disableThinking && isAnthropic(modelId)` (`modules/storage/src/main/scala/scholarchain/storage/modelcall/BedrockLlmPort.scala:239-246`; `isAnthropic` at `:178-183`; header comment `:56-62`; phase-12 A5). A Nova model instead receives `additionalModelRequestFields.inferenceConfig.topK = 1` (greedy decoding; `isNova` at `:191-196`, `novaGreedy` at `:203-210`, applied at `:247`). Structured output (phase-14 D-03 item 1): the planner and synthesis stages call Converse with a `toolConfig` of exactly one tool and a forced `toolChoice`, namely `submit_query_plan` (prompt `query-planner-v5` since Phase 15 change set 2, output schema `query-planner-output-v2`: flat, every field at the top level, arrays of plain strings only, no `targets`) and `submit_answer_synthesis` (prompt `answer-synthesis-v6` since Phase 15 change set 2, output schema `answer-synthesis-output-v3`: 16 claim arrays, one per claim type, windows as plain strings; versions and hashes: `prompts/runtime/manifest.json:5-22` (planner) and `:23-40` (synthesis), `docs/agent-runs/phase-15/agent-report-40-rag-r6.md`); `tool_use` is a normal stop reason and the tool input becomes the response text (`modules/storage/src/main/scala/scholarchain/storage/modelcall/BedrockLlmPort.scala:70-74,249-266,283`; tool names at `modules/rag/src/main/scala/scholarchain/rag/prompt/StructuredOutputs.scala:13,17`; prompt files `prompts/runtime/query-planner-v5.*.md`, `prompts/runtime/answer-synthesis-v6.*.md`; the v4 and v5 files stay on disk as history and are not loaded, `manifest.json:3`). This order changes no IAM row of section 7 (the IAM statements are unchanged; whether they suffice for forced tool use is not verified live). Live access to the Nova profile is unverified (no AWS call by this document). |
| Entity-resolution adjudication model (key name fixed by domain-engineer's 10-0d report, or by the existing core key if one exists) | no | no | batch only | the same Nova 2 Lite profile as synthesis, `us.amazon.nova-2-lite-v1:0` (C-8 amended, phase-13 D-02 item 2: config only; EMR default in `infra/terraform/modules/emr/variables.tf:121`, foundation model `:127`) |
| `SCHOLARCHAIN_EMBEDDING_DLQ_URL` (core key `stores.embedding_dlq_url`) | no | yes | no (optional; reference default null, `reference-v1.yaml:45`) | `tf:embedding_dlq_url`; worker task environment only (`infra/terraform/modules/stack/main.tf:67-75`). Detail in 4.4. |
| `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED` (core key `services.evaluation_enabled`, Phase 15 change set 2) | yes (services profile only) | no | no (optional; reference default `false`, `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml:164-165`) | Key name `modules/core/src/main/scala/scholarchain/core/config/Config.scala:192`; parsed at `ServicesConfig.scala:409`. Exactly lowercase `true` or `false`; anything else is a ConfigError naming the key and variable without echoing the value (report 41). It registers `POST /v1/evaluation/retrieval` (6.3). Set it to `true` only in experiment sessions (reports 39, 42). Config version stays 1. Whether Terraform supplies it is not verified here (no match in the dev tfvars). |
| `SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT`, `SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT`, `SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH` | yes | no | yes | Terraform variables (bounded values) |
| `SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL` (core key `services.snapshot_label`; now in core, phase-12 D-05: reference default `null` at `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml:124`, Key entry at `modules/core/src/main/scala/scholarchain/core/config/Config.scala:558-563` (name constant `Config.scala:160`)) | yes (api ECS task only) | no | yes (required by the services profile) | Terraform variable with no default; the value is supplied by the human per deployment. The served snapshot label set of the api service, parsed with core `SnapshotLabel.parseSet` (`modules/core/src/main/scala/scholarchain/core/ids/SnapshotLabel.scala:77`). Never a secret. Not set on the embedding-worker or loader tasks. The services code reads it through `ServicesConfig` only (`phase-12/decisions.md` D-05 item 1). Reader: `ServicesSettings.snapshotLabel` (field `ServicesConfig.scala:96`, populated at `:433`), read and validated in `ProfileSettings.services` at `ServicesConfig.scala:365-376`; it is required because `Config.scala:850-854` fails on an unset value, and the loader and worker profiles do not read it. Terraform wiring: api task environment `infra/terraform/modules/stack/main.tf:62-63` from `var.snapshot_label` (`infra/terraform/modules/stack/variables.tf:52`, no default); not in the worker or loader environments. |
| `SCHOLARCHAIN_RUNTIME_*` (14 keys, `reference-v1.yaml:74-95`) and `SCHOLARCHAIN_RAG_*` (8 keys, `reference-v1.yaml:99-107`) | yes | no | have safe defaults | defaults; override by Terraform variable only with a reason |

#### 5.1 Neptune graph-load tuning keys (Phase 15 change set 1)

Eleven optional core keys under `storage.graph_load_*`, all read by the graph loader only (the `api` and `embedding-worker` services do not need them). Names, variables and bounds are declared in `modules/core/src/main/scala/scholarchain/core/config/GraphLoadConfig.scala` (`GraphLoadContract`: key names `:13-24`, integer bounds `:27-34`, word sets `:37-40`, window pattern `:44`, variable rule `envOf` `:46`, specs `:52-100`; cross-key rules in `GraphLoadConfig.read` `:132-187`). Defaults are in `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml` lines 37-47. Config version stays 1: the keys are additive and optional. A rejected value is an error that names the key and variable and never echoes the value. Storage re-validates the same bounds and a command-line flag wins over the variable, which wins over the reference default (`docs/agent-runs/phase-15/agent-report-09-domain-c1.md:27,39`). Not run against AWS; nothing here is a load result.

| Config key | Variable | Allowed values | Default | Bounds | yaml line |
|---|---|---|---|---|---|
| `storage.graph_load_records_per_job` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_RECORDS_PER_JOB` | integer | 100000 | [1000, 1000000] | 37 |
| `storage.graph_load_rows_per_file` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_ROWS_PER_FILE` | integer | 100000 | [1000, 1000000] | 38 |
| `storage.graph_load_parallelism` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_PARALLELISM` | `LOW`, `MEDIUM`, `HIGH` | `MEDIUM` | closed word set | 39 |
| `storage.graph_load_job_timeout_base_seconds` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_JOB_TIMEOUT_BASE_SECONDS` | integer | 600 | [60, 7200] | 40 |
| `storage.graph_load_job_timeout_seconds_per_thousand_records` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_JOB_TIMEOUT_SECONDS_PER_THOUSAND_RECORDS` | integer | 6 | [0, 600] | 41 |
| `storage.graph_load_poll_interval_millis` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_POLL_INTERVAL_MILLIS` | integer | 5000 | [1000, 60000] | 42 |
| `storage.graph_load_inventory` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_INVENTORY` | `auto`, `full`, `lazy` | `auto` | closed word set | 43 |
| `storage.graph_load_verify_batches` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_VERIFY_BATCHES` | `true`, `false` | `true` | closed word set | 44 |
| `storage.graph_load_scope` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_SCOPE` | `full`, `reduced` | `full` | closed word set | 45 |
| `storage.graph_load_reduced_window` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_REDUCED_WINDOW` | `YYYY-YYYY`, start year not after end year, only with scope `reduced` | unset (null; a reduced load reads it as the latest window) | pattern `^([0-9]{4})-([0-9]{4})$` | 46 |
| `storage.graph_load_inmemory_row_limit` | `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_INMEMORY_ROW_LIMIT` | integer | 200000 | [0, 100000000] | 47 |

Cross-key rule: `reduced_window` is accepted only when `scope` is `reduced` (`GraphLoadConfig.scala:166-170`).

Known limitations of the query planner and the bounded temporal capability are in `docs/limitations.md` (wording-only pointer; no contract change).

Gaps: the current core configuration has **no key** for (a) the reader and writer Neptune credential references (`GraphCredentials.scala:6-55` takes an ARN reference), (b) the SQS queue URL or DLQ URL, (c) the HTTP listen port, (d) the API authentication secret reference, (e) the Bedrock Runtime endpoint. The five keys below are approved (C-9, D-02). They are now in core: the variable names below match `ConfigContract` in `modules/core/src/main/scala/scholarchain/core/config/Config.scala:406-437` (config keys `stores.neptune_reader_role_arn`, `stores.neptune_writer_role_arn`, `stores.embedding_queue_url`, `services.http_port`, `services.api_auth_secret_arn`; checked 2026-11-02 by grep of that file):

| Proposed variable | Service | Supplied by |
|---|---|---|
| `SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN` | API | `tf:neptune_reader_role_arn` |
| `SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN` | loader only | `tf:neptune_loader_role_arn` |
| `SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN` (core key `stores.neptune_bulk_load_role_arn`; now in core, phase-12 D-03 item 4: reference default `null` at `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml:43`, Key entry at `modules/core/src/main/scala/scholarchain/core/config/Config.scala:551-556`, loader-only reader `ProfileSettings.neptuneBulkLoadRoleArn` at `modules/core/src/main/scala/scholarchain/core/config/ServicesConfig.scala:332-338`, refused by the services profile at `ServicesConfig.scala:383-388`) | graph loader task only | `tf:bulk_load_role_arn` (Terraform `modules/neptune` output, `infra/terraform/modules/neptune/outputs.tf:31`; role defined at `main.tf:101`). Wired into the loader task environment only: `infra/terraform/modules/stack/main.tf:77-79` (`loader_environment`), not the api or worker environments. The ARN of the cluster-associated bulk-load role passed in the `/loader` request (4.2). It is not the loader process role: that is `stores.neptune_writer_role_arn` / `SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN` above. |
| `SCHOLARCHAIN_EMBEDDING_QUEUE_URL` | loader, WRK | `tf:embedding_queue_url` |
| `SCHOLARCHAIN_EMBEDDING_DLQ_URL` (added by phase-13 D-02 item 8; optional) | WRK only | `tf:embedding_dlq_url` (see 4.4) |
| `SCHOLARCHAIN_HTTP_PORT` | API | Terraform local (`PROPOSED` 8080) |
| `SCHOLARCHAIN_API_AUTH_SECRET_ARN` | API | `tf:api_auth_secret_arn` |

**Narrower config view (C-9, D-02).** Each runtime gets its own configuration view. A service validates only its own sections and needs no Spark or entity-resolution keys to boot; the "no" entries in the API and WRK columns above for those keys reflect that. The section names of each view are fixed by domain-engineer's 10-0d report; this contract does not name them. The earlier rule that the loader requires every key after merge applies to batch processes that use the full view.

Standard AWS SDK variables are not ScholarChain variables: credentials come from the ECS task role through the default provider chain, with no key in the environment (`modules/storage/src/main/scala/scholarchain/storage/modelcall/SdkConverseClient.scala:14-15`). The Bedrock spike variables (`SCHOLARCHAIN_BEDROCK_SPIKE`, `SCHOLARCHAIN_SPIKE_*`) are human-run test inputs and are not deployed (`phase-09/spike-runbook.md:25-27,102-106`).

## 6. Ports and endpoints

| Item | Value | Status |
|---|---|---|
| Service HTTP listen port | 8080 | `PROPOSED` (reason: not coded; `docker/services/Dockerfile` has no `EXPOSE`; 8080 is the usual non-privileged port for a non-root user, UID 10001, `Dockerfile:14-22`) |
| Liveness | `GET /healthz` | `course-spec.md:1620` |
| Readiness | `GET /readyz` (must differ from liveness: "Health and readiness distinction", `course-spec.md:1645`) | `course-spec.md:1621` |
| Metrics | `GET /metrics` "when the deployment model permits it" | `course-spec.md:1622`. Reachable only inside the VPC and never routed by the load balancer (section 6.1; phase-10 ratification, phase-11 D-03 item 1). |
| ALB/target-group health check | `/readyz` for traffic; container health check `/healthz` | `PROPOSED` |
| Neptune | 8182, inside private data subnets; security group allows only the API and loader task security groups | port: `GraphCredentials.scala:68`; SG rule `PROPOSED` per `course-spec.md:1776` |
| API routes | `/v1/query`, `/v1/jobs/{jobId}`, `/v1/jobs/{jobId}/result`, `/v1/evidence/{evidenceId}`, `/v1/graph/nodes/{nodeId}`, `/v1/graph/nodes/{nodeId}/neighbors`, `/v1/explain/{queryId}`; and only when `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED=true`, `POST /v1/evaluation/retrieval` (6.3) | `course-spec.md:1593-1616`; the evaluation route is not in the spec list (`EvaluationRoute.scala:204`) |
| Identifier semantics (phase-11 D-05 item 1, D-06 item 4) | `jobId` is the session ID (the `query-session` partition key, section 4.1). `queryId` identifies one incarnation of that session and has the form `qi:v1:<32 hex>`, derived by `QueryId.forIncarnation(sessionId, createdAt)` (`phase-11/agent-report-06-domain-rd-3.md`). `/v1/explain/{queryId}` resolves the query ID to its session through a write-once `query-ref#v1` item (`phase-11/repair-12-storage-s6.md`). Legacy `qs:` query IDs are refused on explain as 404 NOT_FOUND (orchestrator routing in D-05, not a human decision; the human may overrule). Explain of an expired incarnation returns 404 (approved, D-06 item 4; this replaces the Phase 10 mapping "410 EXPIRED; owner only" for explain). `/v1/jobs/{jobId}`, `/v1/jobs/{jobId}/result` and `/v1/evidence/{evidenceId}` keep 410 for the owner. |
| Ingress | internal ALB only, no public ingress (section 6.1). Authentication: C-6 (section 11). Any security group or auth logic change is a human gate (`docs/agents.md` escalation rule 3). | phase-11 D-03 item 1 |

### 6.1 Ingress and access path (phase-11 D-03 item 1)

| Item | Statement |
|---|---|
| Load balancer | An INTERNAL Application Load Balancer only. No public ingress, and no internet-gateway route for the API. |
| Listener rules | Forward only the API routes and the health paths. Every other path, including `/metrics`, gets a fixed 404 response. |
| `/metrics` | Reachable only inside the VPC (directly on the task) and never routed by the ALB. |
| Demo access | SSM port forwarding (Session Manager) into the VPC. |
| Phase 15 load generation | Load generators run as ECS tasks inside the VPC. |

Whether Terraform in `infra/terraform/` implements these rules is infra-engineer's 12b work and is not verified by this document.

VPC endpoints for private subnets with controlled egress. All `PROPOSED` (reason: `course-spec.md:1775` says "where justified"; each service below is called by runtime code or the loader):

| Endpoint | Type | Used by |
|---|---|---|
| S3 | gateway | all tasks, EMR |
| DynamoDB | gateway | API, loaders |
| S3 Vectors | interface (existence of an interface endpoint to be confirmed by infra-engineer) | API, vector loader |
| Bedrock Runtime | interface | API, WRK |
| Secrets Manager | interface | API (auth secret) |
| ECR API and ECR DKR | interface | Fargate image pull |
| CloudWatch Logs | interface | all tasks |
| SQS | interface | WRK, loader |
| KMS | interface | all tasks using the environment key |
| STS | interface | tasks assuming roles |

Neptune is reached in-VPC and needs no endpoint.

### 6.3 Retrieval evaluation route (Phase 15 change set 2)

Source: `docs/agent-runs/phase-15/agent-report-39-services-v3.md`, `-41-domain-c2.md`, `-42-services-v4.md`, and the code cited. Results label (M5): FIXTURE. The route was exercised by service tests with fakes (services/test 203 of 203 in report 42), never on AWS.

| Item | Statement |
|---|---|
| Route | `POST /v1/evaluation/retrieval` (`modules/services/src/main/scala/scholarchain/services/evaluation/EvaluationRoute.scala:204`). It runs the `rag` retrieval evaluator (planner, graph and vector retrieval, evidence building) and makes no synthesis call. Read-only. |
| Enabled by | Core key `services.evaluation_enabled` / `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED`, default `false`. The route is registered only when the flag is true (`modules/services/src/main/scala/scholarchain/services/ServiceComposition.scala:307`). When off, the path is the ordinary 404 NOT_FOUND and no 403 reveals the route (report 39; test "the route follows the configuration flag, and only the flag", report 42). Enable only in experiment sessions. |
| Authentication | Bearer API key as for `POST /v1/query`, permission `query` (`EvaluationRoute.scala:205`). 401 and 403 as on the other routes. |
| Side effects | None: no idempotency key, no DynamoDB put or update, no object put, zero synthesis calls; tests assert this (report 39). No IAM change; the api task role already holds what it needs (report 39, "Dependencies"; not verified live). |
| Request | Strict UTF-8 JSON object with fields `question`, `modes`, `k`, `plan` (`EvaluationRoute.scala:30`, parsing `:52-61`). `question`: the `/v1/query` rules and bound. `modes`: non-empty, no repeats, from `GRAPH_ONLY`, `VECTOR_ONLY`, `FUSED`. `k`: required whole number, at most `query.max_graph_limit`. `plan`: optional planner-output-v2 object. 413 and 415 come from the HTTP shell. |
| Response 200 | `schemaVersion` = `retrieval-evaluation-response-v1` (`EvaluationRoute.scala:86`) and `results`, one entry per requested mode in request order. The per-entry fields are listed in report 39, "Wire additions", and not copied here. The question text is never echoed. |
| Deadline | `min(runtime.stage_timeout_ms * 4 * 3, services.request_timeout_ms)` (report 39; the request-timeout bound is at `ServiceComposition.scala:214-216`). |

| Failure | Status | Code |
|---|---|---|
| Invalid request, rejected plan, JSON parse or validation error | 400 | `VALIDATION_FAILED` or `INVALID_JSON` |
| Planner failure (`PLANNER_*`) | 502 | `UPSTREAM_FAILED` |
| Evidence build failed | 502 | `UPSTREAM_FAILED` (fixed message) |
| Graph unavailable | 503 | `DOWNSTREAM_UNAVAILABLE`, with `Retry-After` |
| Evaluation timed out | 504 | `TIMEOUT` |

`UPSTREAM_FAILED` (HTTP 502) is new to the error model: `modules/services/src/main/scala/scholarchain/services/http/ApiError.scala:66-67`, mapped at `EvaluationRoute.scala:174-175`. Only this route returns it (report 39).

### 6.2 Encryption-in-transit exception for the API path and EMR intra-cluster traffic (phase-11 D-04 item 4, M5; D-05 item 5)

The invariant "data is encrypted in transit" (`CLAUDE.md`, security invariants) has human-ratified exceptions for two scopes: the API path (decision: `docs/agent-runs/phase-11/decisions.md` D-04 item 4; finding: `review-report-01-infra-12b.md` M5) and EMR intra-cluster traffic (D-05 item 5, which extends D-04 item 4).

| Item | Statement |
|---|---|
| Basis | The ALB is internal only (section 6.1, D-03). Human and demo access is through SSM port forwarding, which is an encrypted tunnel. Load generators run inside the VPC. |
| Plaintext hops | Client inside the VPC to the ALB, ALB to the `api` task over HTTP, and the `/metrics` scrape. All three are inside the VPC. |
| Not provided | No end-to-end TLS. |
| EMR intra-cluster traffic (D-05 item 5) | EMR in-transit encryption is off. Hadoop and Spark shuffle and HDFS traffic between cluster nodes is plaintext. The human ratified this on these conditions: clusters sit in private subnets, are short-lived, are single-tenant, and have bounded capacity. |
| Residual risk (accepted, not resolved) | VPC traffic mirroring, or a compromised component inside the VPC, can read the bearer API key and request/response bodies on the API hops, and the intra-cluster data on EMR hops. The human accepted this risk; it is not mitigated by this contract. |
| Scope | Applies to the API path and to EMR intra-cluster traffic only. Traffic to AWS services keeps its TLS endpoints. That last statement is not verified by this document. |

## 7. IAM actions per role

Separation rule (`course-spec.md:1780`; `CLAUDE.md` least privilege): runtime and deployment permissions are separate roles. Runtime graph access is read-only. The runtime reader roles hold no write, create, or delete action on any store (`modules/storage/README.md:237`). Resource scopes use Terraform outputs. Action names for services other than S3 Vectors, Neptune, and Bedrock come from the storage ports and general AWS naming, and every action list must be re-verified by infra-engineer against current AWS documentation before the policy is written.

### 7.1 Runtime query role (ECS task role of the `api` service)

| Action | Resource scope | Basis |
|---|---|---|
| `s3vectors:GetIndex`, `s3vectors:QueryVectors`, `s3vectors:GetVectors`, `s3vectors:ListTagsForResource` (added by phase-12 D-03 item 4: the adapter reads the index scope claim from tags, `docs/agent-runs/phase-12/agent-report-05-storage-a3.md`; [viewing vector index tags](https://docs.aws.amazon.com/AmazonS3/latest/userguide/viewing-vector-index-tags.html) as cited there; not verified against a live account) | the five indexes of this (env, scope): index ARNs from `tf:vector_index_arns` | README:234-246. `GetVectors` is required because queries always carry a metadata filter and `returnMetadata`; per the QueryVectors API page "you must have both `s3vectors:QueryVectors` and `s3vectors:GetVectors`" (README:241-246; not verified against a live account) |
| `neptune-db:ReadDataViaQuery` only | the cluster of this scope: `arn:aws:neptune-db:<REGION>:<ACCOUNT_ID>:<tf:neptune_cluster_resource_id>/*` | `GraphCredentials.scala:36-40`; `phase-07/decisions.md:991` |
| `dynamodb:GetItem`, `dynamodb:Query` | `run-ledger`, `entity-link-cache`, `artifact-registry` of this scope | read ports; README:236 (pointer read) |
| `dynamodb:GetItem`, `dynamodb:Query`, `dynamodb:PutItem`, `dynamodb:UpdateItem` | `query-session`, `evidence-bundle` of this scope. Writes are conditional (put-if-absent, replace under condition); the store port has no delete, scan, or batch method (`DynamoModel.scala:251-283`). | `QuerySession.scala:457-468`; `EvidenceBundle.scala:256` |
| `s3:GetObject` | curated bucket, prefix `semantic-context/env=<env>/summaries/*` (served `textRef`) | README:83-89 |
| `s3:GetObject`, `s3:PutObject` | artifact bucket, prefix `reports/env=<env>/evidence-bundles/*` (conditional put, write-once) | `KeyLayout.scala:207-211` |
| `s3:GetObject` (B11, approved by phase-14 D-03 item 3; implementation: phase-14 P2, not stated here as applied or verified live) | artifact bucket, EXACTLY the object `scholarchain-target/env=<env>/scope.json` (the scope marker of section 3.1). No wildcard, no `s3:ListBucket`, no `s3:PutObject` on it. | Reason: `EvidenceBundle.record` calls `TargetScope.verifyOrClaim` first (`modules/storage/src/main/scala/scholarchain/storage/dynamodb/EvidenceBundle.scala:461`), which reads this marker; the key comes from `KeyLayout.scala:123,215`. Without the grant, a query that carries evidence fails as store-unavailable (`docs/agent-runs/phase-14/smoke-deploy-runbook.md`, "Without B11"). Lines 461, 123 and 215 were read on 2026-11-06 and match these descriptions (the Reports zone maps to the artifact bucket; the marker key is built at `KeyLayout.scala:215`). |
| `bedrock:InvokeModel` (Converse) | statement 1 (sid `InvokeSynthesisProfile`): inference profile `arn:aws:bedrock:<REGION>:<ACCOUNT_ID>:inference-profile/us.amazon.nova-2-lite-v1:0`, action `bedrock:InvokeModel`. Statement 2: the foundation-model ARNs `arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-2-lite-v1:0`, same for `us-east-2` and `us-west-2`, with `Condition: bedrock:InferenceProfileArn = <the profile ARN>` | Nova 2 Lite (C-8 amended, phase-13 D-02 item 1). Pinned by the dev mock-provider test `infra/terraform/environments/dev/tests/models_dlq_smoke.tftest.hcl:99,109-113`; variables `infra/terraform/modules/iam/variables.tf:84-94` (Regions per the model card [model-card-amazon-nova-2-lite](https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-amazon-nova-2-lite.html), cited at `iam/variables.tf:94`; report 02 says the card was checked on 2026-11-05, which this document did not repeat). Not verified against a live account. Haiku statements (shape of `phase-09/spike-runbook.md:45-77`) apply only if the human switches the variables back. Embedding model statement for `amazon.titan-embed-text-v2:0` (C-8, D-02): `bedrock:InvokeModel` only, not Converse (phase-11 D-02 item 5); ARN form to be verified by infra-engineer. |
| `kms:Decrypt`, `kms:GenerateDataKey`, `kms:DescribeKey` | the environment key `tf:kms_key_arn` | `PROPOSED` (needed for SSE-KMS buckets, tables, queue, secret) |
| `secretsmanager:GetSecretValue` | `tf:api_auth_secret_arn` only (the container created by `modules/api_auth`, section 8) | C-6 (bearer API key); phase-11 D-02 item 2 |
| `logs:CreateLogStream`, `logs:PutLogEvents` | the service log group | `PROPOSED` (usually via the task execution role) |

### 7.2 Embedding worker role (ECS task role of `embedding-worker`)

| Action | Resource scope | Basis |
|---|---|---|
| `sqs:ReceiveMessage`, `sqs:DeleteMessage`, `sqs:ChangeMessageVisibility`, `sqs:GetQueueAttributes` | `tf:embedding_queue_arn` | port: receive, ack, release, depth (README:144-150). `PROPOSED` mapping. |
| `s3:GetObject` | curated bucket, `semantic-context/env=<env>/summaries/*` | `ObjectStoreEmbeddingTextSource` reads `textRef` (README:166-167) |
| `bedrock:InvokeModel` (InvokeModel only; no Converse) | `amazon.titan-embed-text-v2:0` (C-8); statement shape (foundation-model ARN, no inference profile assumed) to be verified by infra-engineer | phase-11 D-02 item 5 |
| `sqs:GetQueueAttributes` | the DLQ ARN only (wired from the messaging module output into the iam module at `infra/terraform/modules/stack/main.tf:231`); no receive, send or delete on it | phase-13 D-02 item 8, D-03 item 2. Statement `ReadDeadLetterQueueAttributes`, `infra/terraform/modules/iam/main.tf:300-306`; variable `iam/variables.tf:99-100`. |
| `kms:Decrypt` | environment key | `PROPOSED` |

The worker returns embeddings to the loader as per the load design; whether it writes vectors itself is not coded (README:159-167 has the loader hold the embedding and put). `PROPOSED`: the worker has no S3 Vectors write action.

### 7.2a Embedder role (ECS task role of `embedder`, Phase 15 change set 2; for human approval)

Role `scholarchain-dev-bounded-embedder-task` with the stack permissions boundary. Exactly five statements, asserted by Terraform tests (report 38 item 3; FIXTURE; this supersedes the longer list in report 36). Statement ids in `infra/terraform/modules/iam/main.tf`: `ConsumeEmbeddingQueue` (`:352`), `VectorsPutAndRead` (`:366`), `ReadSummaryTexts` (`:380`), `InvokeEmbeddingModel` (`:388`), `EnvironmentKeyUse` (`:395`). It is a security change awaiting human approval; not planned or applied; counts NOT RUN.

| Action | Resource scope |
|---|---|
| `sqs:ReceiveMessage`, `sqs:DeleteMessage`, `sqs:ChangeMessageVisibility`, `sqs:GetQueueAttributes` | the embedding work queue only (no `SendMessage`, no DLQ access) |
| `s3vectors:GetIndex`, `s3vectors:PutVectors`, `s3vectors:GetVectors`, `s3vectors:ListTagsForResource` | the five index ARNs |
| `s3:GetObject` | curated bucket, `semantic-context/env=<env>/summaries/*` |
| `bedrock:InvokeModel` (no Converse) | the configured Titan embedding model only |
| `kms:Decrypt`, `kms:GenerateDataKey` | the environment key. Whether `GenerateDataKey` is needed for `PutVectors` is UNVERIFIED (report 38; removable in one line). |

No DynamoDB, no S3 write, no other `Delete*`. The enqueue one-off task uses the vector loader role of 7.3 unchanged.

### 7.3 Loader roles

The graph loader and the vector loader are separate, run by an approved script or task only. Role names and run mechanism are open (C-7). `PROPOSED`: three roles.

| Role | Action | Resource scope | Basis |
|---|---|---|---|
| Graph loader | `neptune-db:ReadDataViaQuery`, `neptune-db:WriteDataViaQuery`, `neptune-db:StartLoaderJob`, `neptune-db:GetLoaderJobStatus`, `neptune-db:ListLoaderJobs` (and `neptune-db:CancelLoaderJob` if the adapter cancels) | the cluster of this scope | loader credential is separate from the reader (`GraphCredentials.scala:47-55`); the exact action list is to be verified by infra-engineer. No `DeleteDataViaQuery`: the port has no delete and deletion is data only (`GraphDeletionPlan.scala:62,87`). |
| Neptune bulk-load role (associated with the cluster) | `s3:GetObject`, `s3:ListBucket` | curated bucket, the staging prefix | `BulkLoadPlan.scala:21-22`; staging prefix PROPOSED in 3.3 |
| Graph loader | `s3:GetObject`, `s3:PutObject` | curated bucket `graph/...` (read Spark output; stage bulk files); artifact bucket `runs/...` (run record, scope marker) | `S3RunLoader.scala:161-165`; README:93-105 |
| Run/S3 loader | `s3:GetObject`, `s3:PutObject` | curated bucket `semantic-context/...`; artifact bucket `runs/...`. Puts are conditional; never `s3:DeleteObject`. | README:93-105 |
| Run loader and vector loader (B10, approved by phase-14 D-02 item 2; implementation: phase-14 P2, not stated here as applied or verified live) | `s3:GetObject`; and `s3:ListBucket` limited to the same prefix | curated bucket, prefix `graph/env=<env>/scope=<scope>/*` (read-only: no `PutObject`, no `DeleteObject`) | Reason: both loaders read the Spark Parquet tables of the run location; without the grant they fail with AccessDenied (loader exit 5, `docs/agent-runs/phase-14/smoke-deploy-runbook.md`, "Without B10"). The graph loader already has this prefix (row "Graph loader" above). |
| DynamoDB writer (loaders) | `dynamodb:GetItem`, `dynamodb:Query`, `dynamodb:PutItem`, `dynamodb:UpdateItem`, and `dynamodb:TransactWriteItems` only if the adapter adopts it (`phase-07/decisions.md:970`) | `run-ledger`, `entity-link-cache`, `artifact-registry` of this scope | `RunLedger.scala:71-90`; conditional writes `DynamoModel.scala:251-253` |
| Vector loader | `s3vectors:GetIndex`, `s3vectors:PutVectors`, `s3vectors:GetVectors`, `s3vectors:ListVectors`, `s3vectors:QueryVectors`, `s3vectors:ListTagsForResource` (added by phase-12 D-03 item 4; same reason as 7.1: the index scope claim is read from tags) | the five indexes of this scope | README:234-237. `QueryVectors` because the loader's inventory may query; the README lists Put/Get/List as additional to the reader's set. No `DeleteVectors`, no `CreateIndex`, no `DeleteIndex`: the port has no delete and indexes are Terraform's (README:64-66,215-216). |
| Vector loader | `sqs:SendMessage`, `sqs:GetQueueAttributes` | `tf:embedding_queue_arn` | `PROPOSED` |
| Vector loader | `s3:GetObject` (not `PutObject`, not `Delete`) | curated bucket, prefix `semantic-context/env=<env>/summaries/*` | hash checks of the `textRef` objects; phase-11 D-02 item 5 |
| Vector loader | `bedrock:InvokeModel` (InvokeModel only; no Converse) | `amazon.titan-embed-text-v2:0` | only if embeddings are made inside the loader (README:155-167: they are); phase-11 D-02 item 5 |
| Loaders | `kms:Decrypt`, `kms:GenerateDataKey` | environment key | `PROPOSED` |

### 7.4 EMR job roles

| Role | Action | Resource scope | Status |
|---|---|---|---|
| EMR service role | EMR-managed policy for cluster management | account/Region | to be defined by infra-engineer |
| EMR EC2 instance profile (Hadoop and Spark jobs) | `s3:GetObject`, `s3:ListBucket` on the raw bucket; `s3:GetObject`, `s3:PutObject`, `s3:ListBucket` on curated bucket (`curated/`, `graph/`) and artifact bucket (`runs/`, `logs/`); `kms:Decrypt`, `kms:GenerateDataKey` | prefixes as in 3.3 | `PROPOSED` (reason: batch stages exchange data only through S3, `CLAUDE.md` boundary rule 2). No Neptune, DynamoDB, vector, or Bedrock action. |
| EMR EC2 instance profile (Hadoop and Spark jobs) | `s3:DeleteObject` ONLY on the job output prefixes: curated bucket `curated/env=<env>/*` and `graph/env=<env>/scope=<scope>/*`; artifact bucket `logs/env=<env>/scope=<scope>/*` | Approved (phase-11 D-04 item 3, M4). Reason: Hadoop and Spark output commit on S3 does copy-then-delete and removes `_temporary/` markers, and no custom committer is configured in `modules/**` (the absence of a committer was stated in the work order, not re-verified by this document). No delete on the raw bucket, on `runs/`, on summaries (`semantic-context/`), on `reports/`, or on any other prefix. |
| Spark/Hadoop writes of DynamoDB run records | not done by the jobs; the loaders write them | | `RunLedger.scala:71-82` |
| Entity-resolution LLM adjudication | `bedrock:InvokeModel` for the adjudication model, only if it runs on EMR; the model is the same Nova 2 Lite profile as synthesis, `us.amazon.nova-2-lite-v1:0` (C-8 amended, phase-13 D-02 item 2) | | The grant is off by default (`allow_adjudication_bedrock`, `infra/terraform/modules/emr/variables.tf:113-115`); defaults profile `:121`, foundation model `:127`, Regions us-east-1, us-east-2, us-west-2 `:133`; sid `InvokeAdjudicationProfile` pinned by `environments/dev/tests/models_dlq_smoke.tftest.hcl:224-235`. Not verified against a live account. |

### 7.5 Deployment role

| Item | Statement |
|---|---|
| Separation | Distinct from every runtime role in 7.1 to 7.4. It is assumed only by the approved scripts, in `dev` or `staging`, with an approved plan checksum (`CLAUDE.md` security invariants). |
| Scope | Terraform state and resource management, ECR push, ECS service update, EMR cluster launch within the bounded default, Step Functions start. The action list is infra-engineer's and needs code review and human approval (`docs/agents.md` escalation rules 3 and 4). Not listed here, `PROPOSED`: no action list in this contract, to avoid a second source of truth. |
| Forbidden | No `DeleteBucket`, no table, Neptune cluster, vector bucket/index, ECR repository, or KMS key deletion outside the approved cleanup path with human confirmation (`CLAUDE.md`). |
| Trust (phase-13 D-02 items 3 and 4) | The four deployment identities `scholarchain-<env>-tf-apply`, `-tf-plan`, `-ops-read` and `-tf-cleanup` trust the account root with `Condition: ArnEquals aws:PrincipalArn` equal to the full ARN of the human's IAM Identity Center role `role/aws-reserved/sso.amazonaws.com/<sso_role_name>` (`infra/terraform/bootstrap/main.tf:692-707`). The role name is the required variable `sso_role_name`, no default, supplied by the human in an untracked tfvars file; a wildcard is refused (`bootstrap/variables.tf:44-50`). There is no MFA condition, and the cleanup role has the same trust (`bootstrap/main.tf:24-37`; the earlier listed-principals and permission-set variables were removed, report `agent-report-02-infra-i1.md`). The role name value is not recorded here. Not applied or planned: no AWS call was made. |
| Terraform state backend (phase-13 D-02 items 13 and 14) | The bootstrap now creates the state backend per environment: an S3 bucket plus its own customer-managed KMS key, both tagged `Environment=shared` and with `prevent_destroy` (`infra/terraform/bootstrap/state_backend.tf:5-25,118-132,149-160`). The stack state key is `<env>/terraform.tfstate` (lock `<key>.tflock`); the bootstrap's own state key after migration is `bootstrap/<env>/terraform.tfstate` (`state_backend.tf:11-12`). The apply and cleanup roles get exact-key read and write on that object and its lock (`bootstrap/main.tf:485-499`). Per report 02 (not re-read line by line here): ops-read gets Get on the state object only, and the KMS grants to the roles are written into the key policy by this bootstrap. The `dev` and `staging` backends are partial `backend "s3" {}` blocks filled at init. Report 02 records one state backend per environment as a deviation from one shared bucket and key pair, with its reason; the human has not yet reviewed that deviation in the records read for this order. |
| Bedrock invoke role | `phase-09/human-gate.md` backlog item: a Terraform-managed Bedrock invoke role replaces the manually created spike profile (`phase-09/spike-runbook.md:77`). In this contract it is the runtime role statements in 7.1 and 7.2. |

## 8. Secrets

Neptune uses IAM authentication, and the AWS SDK clients (S3, DynamoDB, S3 Vectors, SQS, Bedrock) use task-role credentials. None of these needs a stored secret. The credential type stores only an ARN reference (`GraphCredentials.scala:6-34`).

| Secret | Needed? | Referenced by | Notes |
|---|---|---|---|
| API authentication secret | Yes (C-6: bearer API key) | `tf:api_auth_secret_arn` as `SCHOLARCHAIN_API_AUTH_SECRET_ARN` (section 5) | The Terraform module `modules/api_auth` creates the secret container with NO value. The human sets the value manually, outside Terraform source and plans (`course-spec.md:1782`). The api role gets `secretsmanager:GetSecretValue` on that ARN only. The earlier required-ARN-input workaround is removed once the module lands (12b). The value never appears in an environment variable, log, or response. (phase-11 D-02 item 2, D-03 item 2) Value format: see "API-key secret format" below. |
| Smoke-test token secret (dev only; phase-13 D-03 item 3) | Dev smoke test only | `tf:smoke_token_secret_arn` (and `tf:smoke_token_secret_name`), `infra/terraform/modules/stack/outputs.tf:99-106`; `dev` sets `enable_smoke_token_secret = true` (`environments/dev/main.tf:42`) | Container created by `infra/terraform/modules/smoke_token`, no secret version and no value in Terraform (`smoke_token/main.tf:3-10`). The human writes the bearer token `<keyId>~<secret>` (the `~` form below) with the SSO profile, and reads it the same way (D-02 item 12). No role of the stack or bootstrap reads it (`smoke_token/main.tf:8-10`; the mock test `no_stack_role_can_read_the_smoke_token`, `models_dlq_smoke.tftest.hcl:386`). Session teardown keeps it; a full cleanup deletes it (report 02). |

### API-key secret format (phase-13 D-02 item 9, approved)

The value the human puts in the `api-auth` secret is JSON. It holds hashes, never the secret half of a key (`modules/services/src/main/scala/scholarchain/services/auth/CachedApiKeyStore.scala:18-22`):

```
{"keys":[{"keyId":"alice","sha256":"<64 lowercase hex>","permissions":["query","read"]}]}
```

| Rule | Statement | Source |
|---|---|---|
| Key count | 1 to `MaxKeys` keys; `MaxKeys` is 64 | `CachedApiKeyStore.scala:23,92,113` |
| Key IDs | distinct | `CachedApiKeyStore.scala:23,114` |
| Permissions | each one of `query`, `read`, `audit`, `metrics`; a key needs at least one | `ApiKeyAuth.scala:14-18`; `CachedApiKeyStore.scala:104-105` |
| Mismatch | the whole secret is refused (no partial key set); errors are fixed texts | `CachedApiKeyStore.scala:24-25,35-36,95,113` |
| `sha256` | 64 lowercase hex characters | `ApiKeyAuth.scala:79` |
| Key ID and secret shape | key ID `^[A-Za-z0-9][A-Za-z0-9._:@-]{0,63}$`; secret `^[A-Za-z0-9_-]{32,128}$`; token at most 256 chars | `ApiKeyAuth.scala:92-94` |
| Bearer token | `<keyId>~<secret>`; `~` cannot appear in a key ID | `ApiKeyAuth.scala:91` |
| Stored hash | SHA-256 over the UTF-8 bytes of the secret half only (not the key ID, not the whole token), hex-encoded | `ApiKeyAuth.scala:96-99`, `:139` (the presented secret is hashed) |
| Neptune, S3, DynamoDB, S3 Vectors, SQS, Bedrock credentials | No | | IAM roles |
| OpenSearch | No | | tier not planned |
| LLM provider API key | No | | Bedrock is used through IAM |

## 9. Region and service availability

| Item | Value | Source |
|---|---|---|
| Region | `us-east-1` | `PROPOSED`; proposal in `phase-09/spike-runbook.md:31`. Config key `aws.region` has no default (`reference-v1.yaml:23`). |
| Inference profile (synthesis and entity-resolution adjudication) | `us.amazon.nova-2-lite-v1:0`, foundation model `amazon.nova-2-lite-v1:0`, routing to us-east-1, us-east-2, us-west-2 | phase-13 D-02 items 1 and 2; `infra/terraform/modules/iam/variables.tf:84-94`; model card https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-amazon-nova-2-lite.html (checked by infra-engineer on 2026-11-05 per report 02; not re-checked here) |
| Switch-back profile (config only) | `us.anthropic.claude-haiku-5-5`, routing to us-east-1, us-east-2, us-west-2; "Haiku 5.5 is not served In-Region in us-east-1". Access to it is denied on the account (orchestrator statement in the work order; not verified here). | `phase-09/spike-runbook.md:31` (unverified by any agent) |
| Other fallback profiles from the spike | `global.anthropic.claude-haiku-5-5`; `us.anthropic.claude-sonnet-5-5` | same line; not used |

Checklist for infra-engineer, to be confirmed from current AWS documentation before Phase 12 modules are written. Nothing below is verified by this document.

- [ ] S3 Vectors is offered in the chosen Region, with the Terraform resources (`vector bucket`, `index`) in the pinned AWS provider version, and whether an interface VPC endpoint exists.
- [ ] S3 Vectors index mode (ENHANCED vs default) and its dependency on bucket creation date (README:230).
- [ ] S3 Vectors IAM: `GetVectors` is needed for filtered or metadata-returning `QueryVectors` (README:241-246), and index/bucket ARN formats.
- [ ] Neptune: availability in the Region, engine version with openCypher bulk load and IAM data-access actions in section 7.3, serverless vs provisioned (C-5), the `neptune-db` ARN format.
- [ ] Bedrock, Nova 2 Lite: the Regions and the model card were checked by infra-engineer on 2026-11-05 (report 02; the Regions are in `iam/variables.tf:94`), but the Terraform grants are not applied or tested against a live account. Still open: the `bedrock:InferenceProfileArn` condition works as written, and model access for the account is accounted for. (The earlier Haiku item is obsolete as a requirement: Haiku is a switch-back only and access to it is denied.)
- [ ] Service Control Policies allow every routed Region (`spike-runbook.md:76`).
- [ ] Bedrock quotas for tokens per minute and requests per minute for the chosen profile (`spike-runbook.md:37`).
- [ ] The embedding model `amazon.titan-embed-text-v2:0` (C-8) is available via `InvokeModel` only (not Converse; phase-11 D-02 item 5) in us-east-1 and supports output dimension 1024 and cosine use, matching `SCHOLARCHAIN_EMBEDDING_DIMENSION`.
- [ ] The Nova 2 Lite profile `us.amazon.nova-2-lite-v1:0` serves both synthesis and entity-resolution adjudication in us-east-1 (C-8 amended). Not verified against a live account.
- [ ] Length limits left open in section 2.1.

## 10. Cost and teardown (C-11, D-02)

| Item | Decision |
|---|---|
| Project budget | An AWS Budget of USD 50 for the project, with alerts at USD 15, USD 30 and USD 45 (`phase-10/decisions.md` D-02 item 4). The Budget resource itself is infra-engineer's Terraform work and is not yet verified or created. |
| Teardown | Teardown after every AWS session is mandatory, because of Neptune's cost. It runs through the approved cleanup path with human confirmation (`docs/agents.md`, Cleanup row), after resource inventories. Evidence needed for grading is kept until the instructor approves its archive location. |
| Per-run and per-scale thresholds | The USD 10 per run, 50% of budget, 100 concurrent clients and 5 EMR instances placeholders in `docs/agents.md` are unchanged by D-02. Restating them against the USD 50 budget is a constitutional text change (factory-engineer) and is in the backlog unless the human orders it (`phase-10/decisions.md`, D-02 routing notes). |
| Interface endpoints | In `dev`, interface VPC endpoints go in ONE Availability Zone. `staging` may keep two. (phase-11 D-02 item 1) |
| Session teardown | Interface endpoints, Neptune and ECS are torn down after every AWS session. infra-engineer reports the estimated hourly cost of a session stack. (phase-11 D-02 item 1) |
| Deletion protection | `dev` has no `prevent_destroy`; the cleanup script destroys everything after an explicit confirmation. `staging` keeps protection; the mechanism is per infra-engineer's 12b proposal, with the fallback of `deletion_protection` plus bucket policies (phase-11 D-02 item 4, D-03 item 4). This replaces the "`prevent_destroy` outside cleanup mode" proposal in section 3.3 and the non-ephemeral deletion-protection proposal in 4.1 for `dev`. |
| Task counts and capacity maxima | Terraform maxima derive from these numbers; any raise of a declared maximum stays a human gate (`docs/agents.md` escalation rule 6). |
| EMR vCPU quota and bounded cluster (phase-13 D-02 item 15) | The human approved use of the 64-vCPU On-Demand Standard quota (the work order and decisions record it as verified 64.0; not re-verified here). The bounded EMR cluster defaults to `max_total_instances = 5` and `max_vcpus = 20` (5 x 4-vCPU `m5.xlarge`); the ceiling of 5 instances is unchanged (`infra/terraform/modules/emr/variables.tf:62-65,79-98`). The 16-vCPU fallback (`max_total_instances = 4`, `max_vcpus = 16`) remains selectable by variable (`emr/variables.tf:80,91`). Raising a declared maximum stays a human gate. |
| Budget resource (phase-13 D-03 item 5) | Per the decisions log and report 02, Terraform's bootstrap creates its own `scholarchain-project-budget` (no import of the manual console budget, which stays as an extra safety net). Not applied; the amounts are those above and were not re-read from the Terraform source for this order. |
| Operating rule: one account, staging never applied (phase-11 D-05 item 2) | There is one AWS account. `staging` is code only and is never applied in this account. The cross-environment IAM residuals (tag mutation, and the breadth of the permissions boundary) are accepted under this rule (D-05 items 3 and 4). The rule is recorded in `infra/terraform/README.md` (R2) and in this contract. The human's `human-gate.md` entry for it is pending with the human; no `docs/agent-runs/phase-11/human-gate.md` exists yet. |

## 11. Resolved questions

All rows were decided by the human in Phase 10 D-02 (`docs/agent-runs/phase-10/decisions.md`, entry D-02, 2026-11-01).

| ID | Question | Decision (D-02) |
|---|---|---|
| C-1 | Q3: bucket per (env, scope) or one bucket per env with a prefix per scope? (`phase-07/decisions.md:169`) | Approved as drafted: Option A (section 3.2), bucket per (env, scope) for curated and artifact, one raw bucket per environment. D-02 item 1. |
| C-2 | Which run scopes are provisioned in `dev` and `staging`? | Approved as drafted: `dev`: `bounded` only. `full` is named but not created until a human approves its cost. `staging`: decided by the human. D-02 item 1. |
| C-3 | Service HTTP listen port. | Approved as drafted: 8080. D-02 item 1. |
| C-4 | One consolidated `api` ECS service, or separate services? | Approved as drafted: one `api` service plus `embedding-worker`, with the justification in 4.5.1. D-02 item 1. |
| C-5 | Neptune serverless or provisioned; one cluster per scope or per environment? | Approved as drafted: serverless with a low bounded maximum capacity for `bounded`; one cluster per (env, scope). Cost impact stays a human gate. D-02 item 1. |
| C-6 | Authentication method for the course deployment (`course-spec.md:1632`). | Approved as drafted: bearer API key checked against a Secrets Manager secret, plus network restriction. Any auth logic change is still a security change needing human approval. D-02 item 1. |
| C-7 | How loaders run in AWS and which role each uses. | Approved as drafted: ECS one-off tasks started by `scripts/run-bounded-pipeline.sh`, three roles as in 7.3. D-02 item 1. |
| C-8 | Embedding model, dimension, metric, and the adjudication model. | Embedding: `amazon.titan-embed-text-v2:0`, dimension 1024, cosine (Phase 10 D-02 item 2). **Amended by Phase 13 D-02 items 1 and 2:** synthesis and entity-resolution adjudication use the Amazon Nova 2 Lite US geo inference profile `us.amazon.nova-2-lite-v1:0` (foundation model `amazon.nova-2-lite-v1:0`, routed Regions us-east-1, us-east-2, us-west-2). Haiku `us.anthropic.claude-haiku-5-5` stays a config-only switch-back (access denied on the account). Embedding availability in us-east-1 and live Nova access are not verified. See sections 4.3, 5, 7.1, 7.2, 7.4, 9. |
| C-9 | Add the config keys listed as gaps in section 5; narrower runtime config view. | The five keys are approved (domain-engineer, step 10-0d). Each runtime gets a narrower config view: services validate only their own sections and need no Spark or entity-resolution keys to boot. Exact key and section names are fixed by domain-engineer's 10-0d report. D-02 item 3. |
| C-10 | How runtime prompts and JSON schemas reach the image. | Approved as drafted: package them as classpath resources in the services jar; no S3 fetch at runtime. D-02 item 1. |
| C-11 | Real cost numbers. | AWS Budget of USD 50 with alerts at USD 15, 30 and 45; teardown after every AWS session is mandatory. D-02 item 4. See section 10. |
| C-12 | Per-scope Neptune load lease location. | Approved as drafted: decide with storage-engineer when the real adapter is built; until then "one load per (env, scope) at a time" is the operating rule. D-02 item 1. |

## Changelog

| Version | Date | Change |
|---|---|---|
| `integration-contract-v4` (label NOT bumped; Phase 15 change set 2 additions pending the human's decision) | 2026-11-13 | Work order docs-c3. Added from the Phase 15 change set 2 reports: the `embedder` ECS service, the enqueue one-off task and message `embedding-work-item-v2` (2.2, 4.4, 4.5, 4.5.1, 4.5.2); the embedder role (7.2a, a new IAM role, security change awaiting human approval); the optional variable `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED` and the route `POST /v1/evaluation/retrieval` with the new `UPSTREAM_FAILED` 502 code (section 5, 6, 6.3); prompt versions `query-planner-v5` and `answer-synthesis-v6` (section 5). Section 1 says a new variable or IAM action bumps the version (`-v5` next); the label stays `-v4` because the bump is the human's decision and tests pin line 1 of this file. Nothing here is a live result. |
| `integration-contract-v4` (APPROVED) | 2026-11-07 | Version bump from `-v3` by `docs/agent-runs/phase-14/decisions.md` D-04 item 1 (work order 14-V4-D). Why: section 1 says a new IAM action bumps the version, and the amendments listed in the `-v3` row dated 2026-11-06 added two: B10 (D-02 item 2: run loader and vector loader `s3:GetObject` and `s3:ListBucket` on curated `graph/env=<env>/scope=<scope>/*`, section 7.3) and B11 (D-03 item 3: runtime query role `s3:GetObject` on exactly `scholarchain-target/env=<env>/scope.json`, section 7.1). No other name, key, port, variable or IAM action changed in this order. Also recorded (facts already in the repo, no contract change): the synthesis and planner stages use Converse tool use with one forced tool each (section 5, row `SCHOLARCHAIN_SYNTHESIS_MODEL_ID`; D-03 item 1). Follow-ups for the label: the Terraform `Contract` tags and `infra/terraform/README.md:3` (infra-engineer) and the test `Phase13LoaderPinsContractSpec.scala:48` (test-engineer) are separate orders; until they land, those still say `-v3`. The Terraform implementation of B10 and B11 is not claimed as applied or verified live. |
| `integration-contract-v3` (APPROVED, amended; label NOT bumped, see note) | 2026-11-06 | Per `docs/agent-runs/phase-14/decisions.md` D-02 item 2 (B10) and D-03 item 3 (B11) (work order 14-P3). (1) 7.3: run loader and vector loader gain `s3:GetObject` and `s3:ListBucket` on curated `graph/env=<env>/scope=<scope>/*`. (2) 7.1: the runtime query role gains `s3:GetObject` on exactly the artifact-bucket object `scholarchain-target/env=<env>/scope.json`. Both rows are approved; the Terraform implementation is phase-14 P2 (infra-engineer) and is not claimed as applied or verified live. Note: section 1 says a new IAM action bumps the version (`-v4` next). The label stays `-v3` because the order did not state a bump and the test `tests/contracts/.../Phase13LoaderPinsContractSpec.scala:48` pins line 1 of this file to `-v3`; the Terraform `Contract` tag also carries `-v3`. The `-v4` decision stays with the human, as for the earlier `-v2` amendments. If the human orders the bump, the follow-ups are: line 1 and the Versioning row here (documentation-engineer), the `Contract` tag at `infra/terraform/bootstrap/main.tf:56`, `environments/dev/main.tf:1,12`, `environments/staging/main.tf:1,13` and `infra/terraform/README.md:3` (infra-engineer), and the test at `Phase13LoaderPinsContractSpec.scala:48` (test-engineer). |
| `integration-contract-v3` (APPROVED) | 2026-11-05 | Phase 13 D-02 item 11 (bump) with D-02 items 1, 2, 3, 4, 8, 9, 15 and D-03 items 2, 3, 5 (work order 13-W1). Counts toward the bump, from the v2 label: DOC-12-1 (`s3vectors:ListTagsForResource` in 7.1 and 7.3; `SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN`), DOC-12-2 (`SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL`), and DOC-12-3 (citations only). This order: (1) C-8 amended: Nova 2 Lite `us.amazon.nova-2-lite-v1:0` for synthesis and adjudication, Haiku config-only switch-back (sections 5, 7.1, 7.4, 9, 11). (2) New optional `stores.embedding_dlq_url` / `SCHOLARCHAIN_EMBEDDING_DLQ_URL` for the worker (4.4, 5) and `sqs:GetQueueAttributes` on the DLQ for the worker role (7.2). (3) API-key secret format (section 8). (4) Dev-only smoke-token secret container `tf:smoke_token_secret_arn` (sections 2.2, 8). (5) Deployment trust by the human's exact SSO role and the per-environment state backend (7.5). (6) EMR 64-vCPU quota approved; bounded defaults 5 instances / 20 vCPUs; 16-vCPU fallback by variable (section 10). Sections 3.3 and 4.1 were re-read: no text contradicting section 10 remains. The Terraform tag `Contract = integration-contract-v1` is still in `infra/terraform` (report 02), not changed here. |
| `integration-contract-v2` (APPROVED, citations only; label not bumped) | 2026-11-05 | Work order DOC-12-3. Wording-only: the "being added by domain-engineer" markers for `stores.neptune_bulk_load_role_arn` and `services.snapshot_label` (section 4.2 row "Bulk loader", section 5) are replaced with file:line citations to the now-existing core keys (reference default, Key entry, reader) and to the Terraform wiring (`modules/stack/main.tf` `loader_environment` and `api_environment`). No name, key, port, variable or IAM action changed. The two rows below keep their original wording, including "still being added", as history. The v2/v3 label decision stays with the human. |
| `integration-contract-v2` (APPROVED, amended again; label not bumped, see note) | 2026-11-05 | Per `docs/agent-runs/phase-12/decisions.md` D-05 item 1 (work order DOC-12-2). Section 5: new core key `services.snapshot_label` / `SCHOLARCHAIN_SERVICES_SNAPSHOT_LABEL` for the api task only, required by the services profile, Terraform variable with no default, supplied by the human per deployment, never a secret. The core key is still being added by domain-engineer. Section 1 says a new variable bumps the version; the label stays `-v2` pending the human's v2/v3 decision, and this change counts toward it together with the DOC-12-1 amendment below. |
| `integration-contract-v2` (APPROVED, amended; label not bumped, see note) | 2026-11-04 | Per `docs/agent-runs/phase-12/decisions.md` D-03 item 4 (work order DOC-12-1). (1) 7.1 and 7.3: `s3vectors:ListTagsForResource` on the five vector index ARNs for the runtime query role and the vector loader. (2) Sections 5 and 4.2: new core key `stores.neptune_bulk_load_role_arn` / `SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN` for the loader task only, value `tf:bulk_load_role_arn`; the core key is still being added by domain-engineer. Note: section 1 says a new IAM action or variable bumps the version; the work order said not to bump unless the file's rules require it, and a bump needs a human decision (cf. D-06 item 5), so the label stays `-v2` pending that decision. |
| `integration-contract-v2` (APPROVED) | 2026-11-02 | Phase-11 D-06 item 5. Version bump from `-v1`. Why: Phase 11 made IAM-action and security-scope amendments, listed in the three `-v1` amended rows below (D-02 to D-05): vector loader `s3:GetObject` on curated summaries (7.3); Titan `InvokeModel` only; internal ALB and SSM port-forward access (6.1); the `api_auth` secret container with no value (section 8); EMR job role `s3:DeleteObject` on the output prefixes only (7.4); the encryption-in-transit exception for the API path and for EMR intra-cluster traffic (6.2); and the operating rule of one account with `staging` never applied (section 10). Also an API change approved in D-06 item 4: explain of an expired query incarnation returns 404; the job and evidence routes keep 410 for the owner. The query and job ID semantics from D-05 item 1 (`jobId` = session ID; `queryId` = incarnation ID `qi:v1:...`) are now stated in section 6 (row "Identifier semantics"). Sections 3.3 and 4.1 still hold some stale text; fixing it is backlog (D-06 item 5). Changelog rows below are not in chronological order. |
| `integration-contract-v1` (PROPOSED) | 2026-11-01 | First draft. Not approved. |
| `integration-contract-v1` (APPROVED, amended a third time) | 2026-11-02 | Per `docs/agent-runs/phase-11/decisions.md` D-05 items 2, 3, 4 and 5. (1) 6.2: the encryption-in-transit exception now also covers EMR intra-cluster traffic (EMR in-transit encryption off; private subnets, short-lived, single-tenant, bounded capacity); residual risk stated as accepted, not resolved. (2) Section 10: new operating rule that there is one account and `staging` is code only, never applied here; cross-environment IAM residuals accepted under it. The version stayed `v1` at this point because the orchestrator's work order said so, not because of a human decision; the bump to `-v2` was approved later (D-06 item 5). |
| `integration-contract-v1` (APPROVED, amended again) | 2026-11-02 | Per `docs/agent-runs/phase-11/decisions.md` D-04 items 3 and 4 (review M4, M5). (1) 7.4: EMR job role gets `s3:DeleteObject` only on `curated/env=<env>/*`, `graph/env=<env>/scope=<scope>/*` and `logs/env=<env>/scope=<scope>/*`, with the output-commit reason. (2) New 6.2: human-ratified exception to encryption in transit on the API path, residual risk accepted. (3) 3.3 and 4.1: stale `prevent_destroy` proposals aligned with section 10. The version stayed `v1` at this point because the orchestrator's work order said so, not because of a human decision; the bump to `-v2` was approved later (D-06 item 5). |
| `integration-contract-v1` (APPROVED, amended) | 2026-11-02 | Amendments approved by the human in `docs/agent-runs/phase-11/decisions.md` D-02 items 1, 4, 5 and D-03 items 1, 2, 4. (1) 7.3: vector loader gets `s3:GetObject` on curated `semantic-context/env=<env>/summaries/*`. (2) Titan is InvokeModel only, stated in 7.1, 7.2, 7.3, and section 9. (3) New 6.1: internal ALB only, no public ingress, `/metrics` never routed (fixed 404), SSM port forwarding for demo access, Phase 15 load generators inside the VPC. (4) Section 8: `modules/api_auth` creates the secret container with no value, the human sets it, the api role reads that ARN only. (5) Section 10: dev interface endpoints in one AZ, session teardown of endpoints/Neptune/ECS, no `prevent_destroy` in dev, staging protected. Section 5: the five working variable names confirmed against core; no name changed. The version stayed `v1` at this point because the orchestrator's work order said so, not because of a human decision; the bump to `-v2` was approved later (D-06 item 5). |
| `integration-contract-v1` (APPROVED) | 2026-11-01 | Approved with changes in Phase 10 D-02. Status line changed to APPROVED. C-1 to C-7, C-10, C-12 approved as drafted. C-4 justification added (4.5.1). C-8 values added (embedding model, dimension 1024, cosine; adjudication model) in 4.3, 5, 7.2, 7.4, 9. C-9 five keys approved and narrower config view recorded (section 5). C-11 budget and mandatory teardown added (new section 10). Open questions replaced by "Resolved questions" (section 11). Wording and decision edits only; no name, key, port, variable or IAM action of the draft was changed, so the version stays `v1`. |
