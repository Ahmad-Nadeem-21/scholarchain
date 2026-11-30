# ScholarChain architecture

Author: documentation-engineer. Final version for Phase 17, 2026-11-29 (replaces the 2026-11-20 draft). Measured results are in [evaluation.md](evaluation.md) and are linked from section 7, not restated here. UNVERIFIED marks a statement the repository did not let the author confirm. Diagrams are Mermaid. Each box names a real module, script or Terraform resource that exists in the repository (checked by reading the sources cited in each section). Evidence labels (FIXTURE, AWS-FIXTURE, REAL-DATA LOCAL, REAL-DATA EMR) are defined in [evidence-classes.md](evidence-classes.md).

Related: [data lineage](data-lineage.md), [threat model](threat-model.md), [runbook](runbook.md), [API reference](api-reference.md), [integration contract](integration-contract.md) (the approved names, keys and IAM actions), [service limits](service-limits.md), [known limitations](limitations.md).

## 1. Principles that shape the design

These come from [CLAUDE.md](../CLAUDE.md) ("Architecture invariants") and are repeated here because the diagrams depend on them.

- Build time and run time are separate. Data moves one way: raw S3, Hadoop, curated S3, Spark, the stores (Neptune, DynamoDB, S3 Vectors, ordinary S3), the runtime workflow, the API.
- Stages exchange **data** through versioned S3 outputs that follow `core` contracts. They do not exchange code. `hadoop` and `sparkAnalytics` do not depend on each other, and neither is a dependency of anything.
- Each store has one narrow role. Neptune holds the coauthorship graph. DynamoDB holds run, audit, session and idempotency state. S3 Vectors is the durable semantic tier. Ordinary S3 holds source records and artifacts. OpenSearch is optional and is **not implemented** (experiment E in `experiments/E/manifest.yaml` states there is no fourth retrieval mode).
- The language model never computes or guesses a deterministic collaboration metric. Metrics (P, C, T, A, M, W, components, paths, communities, bridges, k-core) come from Spark output and the graph store and stay separate, never one score.
- Store clients live only in `storage`, behind ports. `rag` and `services` use ports only.

## 2. Module graph (sbt projects)

From `build.sbt` (lines 191-335) and [CLAUDE.md](../CLAUDE.md). An arrow means "may depend on".

```mermaid
flowchart LR
  core["core<br/>modules/core"]
  hadoop["hadoop<br/>modules/hadoop"] --> core
  er["entityResolution<br/>modules/entity-resolution"] --> core
  spark["sparkAnalytics<br/>modules/spark"] --> core
  storage["storage<br/>modules/storage"] --> core
  rag["rag<br/>modules/rag"] --> core
  rag --> storage
  services["services<br/>modules/services"] --> core
  services --> storage
  services --> rag
  tests["crossModuleTests<br/>tests/ (test scope only)"] -.-> core
  tests -.-> hadoop
  tests -.-> er
  tests -.-> spark
  tests -.-> storage
  tests -.-> rag
  tests -.-> services
```

The module edges were checked against `build.sbt:191-273` (code-reviewer verified them). The `crossModuleTests` edges (`build.sbt:326-335`) are `test->compile` on all seven modules. `sbt check` runs `verifyBuildPins` and `verifySourceCoverage` and the project graph is acyclic by sbt's own resolution.

## 3. Build-time flow

```mermaid
flowchart TD
  subgraph SRC["Sources (datasets/dataset-manifest.yaml)"]
    DBLP["DBLP XML"]
    OA["OpenAlex"]
    OR["ORCID"]
    CR["Crossref"]
  end
  SRC --> RAW[("Raw S3 bucket<br/>raw/&lt;dataset&gt;/snapshot_date=.../")]

  subgraph SFN["Step Functions state machine (infra/terraform/modules/pipeline), STANDARD"]
    direction TB
    CH["EMR cluster H (emr-7.x)<br/>Hadoop jobs: dblp-extract, source-normalize,<br/>identifier-keys, blocking, match-candidates, team-pairs<br/>then entity resolution"]
    CS["EMR cluster S (emr-spark-8.x, Spark 4)<br/>temporal weighted coauthorship graph, metrics,<br/>components, communities, bridges, k-core, paths,<br/>semantic summaries, load manifests"]
    LD["ECS one-off loader tasks<br/>(run, graph, vector)"]
    CH --> CS --> LD
  end

  RAW --> CH
  CH -->|"Hadoop + ER outputs as s3:// URIs"| CUR[("Curated S3 bucket<br/>curated/ and graph/ prefixes")]
  CUR --> CS
  CS -->|"parquet tables + load manifests + _RUN_SUCCESS"| CUR
  CUR --> LD
  LD --> NEP[("Neptune<br/>coauthorship graph")]
  LD --> DDB[("DynamoDB<br/>run ledger, ER link cache, artifact registry")]
  LD --> ART[("Artifact S3 bucket<br/>run manifests, load records")]
  LD --> VEC[("S3 Vectors<br/>5 indexes")]
  CUR -->|"summary texts, via the ECS one-off enqueue task<br/>(run-bounded-pipeline.sh enqueue)"| Q["SQS embedding queue (+ DLQ)"]
  Q --> EMB["ECS embedder service<br/>(Bedrock embedding model)"]
  EMB --> VEC
```

What each box is, with its source:

| Box | Real artifact | Source |
|---|---|---|
| Dataset manifest and bounded scripts | `datasets/dataset-manifest.yaml`, `datasets/scripts/*.sh` | `datasets/README.md` |
| Hadoop jobs | six MapReduce jobs of `scholarchain.hadoop.HadoopPipeline`: `dblp-extract`, `source-normalize`, `identifier-keys`, `blocking`, `match-candidates`, `team-pairs` | `modules/hadoop/README.md`, "Job graph" |
| Entity resolution | `modules/entity-resolution` (`er` packages: blocking, features, policy, adjudication, eval, queue); produces `decisions.jsonl` (`er-decision-v2`) that Spark reads as data | `modules/spark/README.md`, "Inputs"; run on cluster H per `infra/terraform/modules/pipeline/main.tf` header |
| Spark | `scholarchain.spark.SparkAnalytics` in sbt project `sparkAnalytics` | `modules/spark/README.md` |
| Pipeline | Step Functions state machine in `infra/terraform/modules/pipeline/main.tf`: `CreateClusterH`, `RunHadoopSizes`, `TerminateClusterH`, `CreateClusterS`, `RunSparkSizes`, `TerminateClusterS`, `ReadRunPointer`, `GraphLoad`, `RunLoad`, `VectorLoadChoice`, `VectorLoad` / `VectorLoadPriority`; `phase` in the input is `emr`, `loaders` or `all` | `infra/terraform/modules/pipeline/main.tf` header; start with `scripts/run-bounded-pipeline.sh` |
| Loaders | three ECS one-off task definitions from one image, entry points under `modules/storage` (see "Loader entry points" in `modules/storage/README.md`) | `infra/terraform/modules/ecs/main.tf` (`aws_ecs_task_definition.loader`) |
| Embedder | ECS service `embedder`, drains the SQS work queue, scales from 0 to `var.embedder_max_tasks` by step scaling on queue depth | `infra/terraform/modules/ecs/main.tf` comment block (lines 381-383) above `aws_ecs_task_definition.embedder` |

Orchestration and gates:

- The execution is started by `scripts/run-bounded-pipeline.sh` (`prepare`, then the human approves a bundle checksum, then `start`; `start-loaders` for the loaders-only phase). The state machine holds no secret and no job-specific value. A cost cap per run (USD 5) and an instance ceiling (5) are enforced by the script ([docs/agents.md](agents.md), escalation rule 6).
- Cluster H is terminated before Spark starts, so the two clusters never run together. A failure inside the size loops goes to a terminate state. The header of `infra/terraform/modules/pipeline/main.tf` states the two cases it does **not** cover (a `createCluster` failure with no cluster ID, and a terminate task that still fails after retries) and names the safety nets (idle-timeout auto-termination, and the cleanup running-work gate).
- The state machine has an execution-level `TimeoutSeconds` and a size guard (`CheckSizeCount`, `FailTooManySizes`, `FailBadSizes`, `FailBadPhase`) since commit `f6dae97` ([S1 incident](incidents/2026-11-18-s1-partial-stack-left-running.md)).
- Which stage ran where, as measured: Hadoop ran on real `n10000` both on a laptop (REAL-DATA LOCAL) and on EMR (REAL-DATA EMR, step `hadoop-n10000` COMPLETED in 928 s). Entity resolution and Spark ran only on the laptop (REAL-DATA LOCAL). On EMR the ER step failed (15-INC-03) and Spark, the loaders and the AWS query demo did not run ([evidence-classes.md](evidence-classes.md); [evaluation.md](evaluation.md) section 6). The state machine, loaders and API ran on AWS only with the committed synthetic fixture (AWS-FIXTURE, Phase 14).

## 4. Runtime flow

```mermaid
flowchart TD
  C["Client<br/>(SSM port forward in dev)"] --> ALB["Internal ALB<br/>forwards /v1/*, /healthz, /readyz only<br/>fixed 404 default; /metrics never routed"]
  ALB --> API["ECS Fargate service: api<br/>modules/services (one image)<br/>Routes + auth + idempotency + breakers"]

  subgraph RAGB["modules/rag (called in process)"]
    PL["query planner<br/>(typed plan, allowlisted operations)"]
    RS["researcher resolver"]
    RT["retrieval: graph + vector, fused"]
    EB["evidence bundle"]
    SY["synthesis (structured output)"]
    VF["claim verifier"]
    PL --> RS --> RT --> EB --> SY --> VF
  end

  API --> RAGB
  RAGB -->|"storage ports only"| PORTS["modules/storage ports"]
  PORTS --> NEP[("Neptune<br/>read-only reader role,<br/>parameterized openCypher")]
  PORTS --> DDB[("DynamoDB<br/>query-session, evidence-bundle,<br/>run-ledger, artifact-registry, entity-link-cache")]
  PORTS --> VEC[("S3 Vectors<br/>5 indexes")]
  PORTS --> S3[("Ordinary S3<br/>summary text, evidence bundles")]
  RAGB -->|"model calls"| BR["Amazon Bedrock<br/>planner + synthesis model,<br/>embedding model"]

  subgraph ASYNC["Other ECS services (same image)"]
    WK["embedding-worker<br/>(no entry point of its own;<br/>see contract 4.5.2)"]
    EM["embedder<br/>(the queue consumer)"]
  end
  SQ["SQS embedding queue + DLQ"] --> EM
  EM --> VEC
```

Facts behind the diagram:

- **Entry.** `modules/services/src/main/scala/scholarchain/services/Main.scala` and `ServiceComposition.scala` (routes registered at lines 296-310, `EvaluationRoute` at 310). The HTTP server is the JDK `HttpServer` with a bounded worker pool (`http/ApiServer.scala`, class comment). Routes and status codes: [API reference](api-reference.md).
- **Ingress.** The ALB is internal, in private application subnets; there is no internet gateway, NAT gateway, public subnet or public IP ([infra/terraform/README.md](../infra/terraform/README.md), "Access path"). `/metrics` is never routed; it is reachable only inside the VPC, directly on the task port, with its own bearer key.
- **Retrieval modes.** The runtime `fused` mode (graph plus vector, section 4 diagram) is NOT EVALUATED on real data. The evaluated comparison is the offline path of section 4a.
- **Planning and synthesis.** Prompts and output JSON schemas are versioned files under `prompts/runtime/` and `prompts/schemas/`. Every model output is validated against a JSON schema. The `rag` packages are `plan`, `resolve`, `retrieval`, `graph`, `semantic`, `evidence`, `answer`, `verify`, `templates`, `pipeline`, `runtime`, `evaluation` (directory listing of `modules/rag/src/main/scala/scholarchain/rag`).
- **Verification and abstention.** Claims carry evidence IDs; unsupported claims are rejected or labelled. When there is no evidence or a name is ambiguous the response is `200` with `status: ABSTAINED` and a reason code ([API reference](api-reference.md), `POST /v1/query`).
- **Services.** Terraform defines three ECS services from one image: `api`, `worker` (the embedding worker) and `embedder` (`infra/terraform/modules/ecs/main.tf`, resources `aws_ecs_service.api`, `.worker`, `.embedder`, each with an `aws_appautoscaling_target` and bounded `min_capacity` and `max_capacity` from variables). The Terraform comment calls the embedder "the third independently deployable runtime service". Per the [integration contract](integration-contract.md) (section 4.5.1 and 4.5.2), the `embedding-worker` task has no entry point of its own and the `embedder` is the service that consumes the embedding queue; only `api` serves the REST API. UNVERIFIED: whether the instructor accepts these three as the spec's "at least three independently deployable runtime services" (`docs/course-spec.md:2830`).
- **Resilience.** Per-downstream circuit breakers and bounded retries (`modules/services/.../resilience/`), 503 `OVERLOADED` when the pool and queue are full, and `Retry-After` on every 503 ([API reference](api-reference.md)).
- **Read-only graph access.** The runtime graph credential is a reader role holding only `neptune-db:ReadDataViaQuery` ([integration contract](integration-contract.md), section 4.2). The loaders use a separate writer role.
- **Scaling numbers.** EMR core-node scale-out was measured once (REAL-DATA EMR; scale-in was not measured). The ECS observation shows no scaling event, and no query load test was run ([evaluation.md](evaluation.md) section 6; [limitations.md](limitations.md) sections 15 and 16).

### 4a. Offline evaluation path (Phase 16 v2; REAL-DATA LOCAL, laptop, no ECS)

Experiment E did not use the deployed services. A human-run laptop JVM loaded and queried real-data vectors. The path below is not a deployed runtime.

```mermaid
flowchart LR
  SP["Local Spark v3 run (n10000)<br/>parquet tables, local only"] --> LV["LocalVectorLoadMain<br/>modules/storage (embeds with Titan, PutVectors)"]
  LV --> VEC[("S3 Vectors<br/>9,862 vectors, 4 non-empty indexes")]
  LV --> LED["spend ledger (local, .ops/)"]
  HX["experiments/E/tools/run_retrieval.py"] --> BR["offline_retriever_bridge.py<br/>modules/rag/tools"]
  BR --> OFF["OfflineRetrievalServiceMain<br/>modules/services/offline"]
  OFF --> VEC
  OFF --> GI["LocalGraphIndex<br/>modules/rag/offline (graph-only ceiling)"]
  HX --> RES["raw results + derived tables<br/>experiments/E/"]
```

Sources: [evaluation.md](evaluation.md) section 4.0, [limitations.md](limitations.md) sections 22 to 24. The `collaboration-path` index holds 0 vectors.

## 5. Storage roles

| Store | Role | What the code names | Source |
|---|---|---|---|
| Ordinary S3, three buckets | raw (source snapshots), curated (Hadoop, ER and Spark outputs, graph, semantic text), artifact (run manifests, load records, evidence bundles, reports, logs) | zones `raw`, `curated`, `graph`, `semantic-context`, `reports`, `logs`, `runs` | `modules/storage/.../s3/KeyLayout.scala`; [integration contract](integration-contract.md) section 3 |
| Neptune | the coauthorship graph, one cluster per (environment, scope), serverless, IAM database authentication | bulk load plan fixes format `opencypher`, mode `NEW`, parallelism `MEDIUM` | contract section 4.2 |
| DynamoDB | run ledger, entity-link cache, artifact registry, query session (TTL), evidence bundle; conditional writes | five tables named `<prefix>-<env>-<scope>-<logical>` | contract section 4.1 |
| S3 Vectors | the durable semantic tier; one vector bucket, five indexes per (environment, scope), created by Terraform only | `researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`, `collaboration-path-v1`, `topic-institution-summary-v1` (suffix `-<env>-<scope>`) | contract section 2.2; `modules/storage/README.md` |
| OpenSearch | optional, never durable | not implemented | `experiments/E/manifest.yaml` header |

Run scopes are `bounded` and `full`. A scope is recorded once on each load target and a loader refuses a mismatched target, so bounded and full runs never share a graph, tables, an index or an S3 load target ([modules/spark/README.md](../modules/spark/README.md), "Outputs"). Only `bounded` is provisioned in `dev`.

## 6. Terraform resource map

All AWS infrastructure is Terraform under `infra/terraform/` ([CLAUDE.md](../CLAUDE.md)). Roots: `bootstrap/` (identities, permissions boundary, state bucket and key, project budget; applied once per environment by the human), `environments/dev`, `environments/staging` (code only, never applied). The environment roots call `infra/terraform/modules/stack`, which composes:

| Module | Resources (from [infra/terraform/README.md](../infra/terraform/README.md), "Layout", and the module sources named) |
|---|---|
| `infra/terraform/modules/kms` | one customer-managed key per environment |
| `infra/terraform/modules/network` | VPC, two Availability Zones, private subnets only, endpoints with policies, security groups |
| `infra/terraform/modules/data_lake` | raw, curated and artifact buckets (contract C-1, option A) with access logging; `infra/terraform/modules/access_logs` holds the log bucket |
| `infra/terraform/modules/dynamodb` | five tables |
| `infra/terraform/modules/s3_vectors` | vector bucket and five indexes |
| `infra/terraform/modules/neptune` | Neptune Serverless cluster, subnet and parameter groups, bulk-load role |
| `infra/terraform/modules/messaging` | SQS work queue and dead-letter queue |
| `infra/terraform/modules/ecr` | services repository (immutable tags, scan on push) |
| `infra/terraform/modules/api_auth`, `infra/terraform/modules/smoke_token` | secret containers with no value; the human writes the value |
| `infra/terraform/modules/observability`, `infra/terraform/modules/monitoring` | log groups, alarm SNS topic, DLQ alarm; dashboard and alarms (API latency and errors, ECS, SQS, Neptune, DynamoDB, pipeline, Bedrock) |
| `infra/terraform/modules/iam` | task, loader and deployment roles (all with the permissions boundary) |
| `infra/terraform/modules/alb` | internal application load balancer, fixed-404 default, forwarded paths only |
| `infra/terraform/modules/ecs` | cluster; services `api`, `worker`, `embedder`; loader, `graph_count` and `enqueue` one-off task definitions; autoscaling targets |
| `infra/terraform/modules/emr` | EMR roles and security configurations, bootstrap and ER scripts (no always-on cluster) |
| `infra/terraform/modules/pipeline` | the Step Functions state machine of section 3 |
| `infra/terraform/modules/demo_access` | SSM port-forwarding host (dev only by default) |
| `infra/terraform/modules/foundation` | project AWS Budget, created only by the dev bootstrap root (limit and alert percentages are variables) |

Stateful resources exist in a protected and an unprotected variant chosen by `protect_stateful` (dev false, staging true) ([Terraform README](../infra/terraform/README.md), "Protected and unprotected variants"). The same image serves `api`, `worker`, `embedder` and the loaders; tags are immutable Git SHAs.

Provider version: `hashicorp/aws` `6.71.0`, Terraform `>= 1.10.0, < 2.0.0` (`infra/terraform/modules/pipeline/main.tf`, `required_providers`).

## 7. Where each requirement of the spec shows up

| Spec area | Where to look | Result evidence |
|---|---|---|
| Hadoop distributed processing | `modules/hadoop` | [evaluation.md](evaluation.md) section 6.1 (REAL-DATA EMR step `hadoop-n10000`), [evidence-classes.md](evidence-classes.md) |
| Spark graph analytics | `modules/spark` | [evaluation.md](evaluation.md) sections 3 and 6.2 (REAL-DATA LOCAL only; never ran on EMR) |
| Neptune, DynamoDB, S3 Vectors | `modules/storage` | Neptune and DynamoDB: AWS-FIXTURE only ([`reports/deployments/`](../reports/deployments/)). S3 Vectors: 9,862 real-data vectors, REAL-DATA LOCAL ([evaluation.md](evaluation.md) section 4.0) |
| Graph-RAG with evidence | `modules/rag`, `prompts/` | [evaluation.md](evaluation.md) sections 4 and 5 (retrieval REAL-DATA LOCAL; answer quality FIXTURE spike) |
| REST services | `modules/services` | [api-reference.md](api-reference.md); AWS-FIXTURE smoke in [`reports/deployments/`](../reports/deployments/) |
| Elasticity | `infra/terraform/modules/ecs` (autoscaling), `scripts/collect-scaling-evidence.sh` | [evaluation.md](evaluation.md) section 6 (EMR scale-out measured, scale-in not) |
| Terraform | `infra/terraform` | plan checksums of the Phase 14 applies: [evaluation.md](evaluation.md) section 8.1. Security scan archives: NOT MEASURED (no Checkov or tflint archive is in the repository) |
