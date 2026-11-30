# Service limits

Author: documentation-engineer. Final version for Phase 17, 2026-11-29 (work order P17-D2). It replaces the earlier draft that held one section.

**How to read this file.** It records the limits and the Region facts that the implementation depends on, with where each came from and whether it was verified. No AWS call was made for this update, so nothing here was re-verified against a live account or the AWS documentation in Phase 17. Each row carries a status:

- **RECORDED (human)**: a limit the human stated or read from a live account in a decision file. The raw output is not archived in the repository.
- **RECORDED (code or README)**: a limit written in the repository source or a module README, which cites the AWS documentation. It was not re-read against the documentation in Phase 17.
- **MEASURED**: seen in an archived run.
- **UNVERIFIED**: no record exists, or the figure is recalled and unchecked.

Evidence labels: FIXTURE, AWS-FIXTURE, REAL-DATA LOCAL, REAL-DATA EMR ([evidence-classes.md](evidence-classes.md)).

## 1. Region and availability used

| Fact | Value | Status and source |
|---|---|---|
| Region of every AWS resource and every price in the code | `us-east-1` | RECORDED (code): `LoadPricing.RecordedUnverified.region` and `pricesRegion` in [`summary.json`](../experiments/E/raw/VECTOR-LOAD-v2/summary.json) (`us-east-1`). The Terraform provider is `hashicorp/aws` `6.71.0` ([architecture.md](architecture.md) section 6) |
| S3 Vectors available in `us-east-1` | yes, used | MEASURED (REAL-DATA LOCAL): the laptop load put 9,862 vectors into S3 Vectors indexes and the retrieval run queried them ([evaluation.md](evaluation.md) section 4.0). Availability in any other Region: UNVERIFIED, not needed |
| Titan Text Embeddings V2 (`amazon.titan-embed-text-v2:0`), on-demand, `us-east-1` | available, used, dimension 1024 | MEASURED: `embedCalls` 9,862 in `summary.json`; model and dimension in `e_notes.json` |
| Amazon Nova 2 Lite (`us.amazon.nova-2-lite-v1:0`) for planning and synthesis | cross-region inference profile, used in Phase 14 | RECORDED (deployment report): [`phase-14-smoke-deploy-dev-e33dcc9d7520.md`](../reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md). The profile may route requests to other Regions; which Regions is UNVERIFIED here |
| Neptune engine | pinned `1.4.8.1` (family `neptune1.4`); the `us-east-1` default was `1.4.8.0` | RECORDED (human): human read-only check recorded as D-10 in [`docs/agent-runs/phase-14/decisions.md`](agent-runs/phase-14/decisions.md); also in the deployment report. Serverless range 1 to 4 NCU |
| EMR releases | `emr-7.x` for Hadoop cluster H and `emr-spark-8.x` (Spark 4) for cluster S, per the pipeline module | RECORDED (code): [architecture.md](architecture.md) section 3. Region availability of those releases: UNVERIFIED here. Only the Hadoop step ran on EMR |
| Staging environment | not applied in any Region | code only |

## 2. Bedrock request quotas (fixed)

Source: the human's `aws service-quotas list-service-quotas` output of 2026-11-13/14, recorded in decision D-06 in [docs/agent-runs/phase-15/decisions.md](agent-runs/phase-15/decisions.md). The RPM values are the human's statement. The raw command output is not archived in the repository, and this file does not replay it. Status: **RECORDED (human)**.

| Model | Quota | Quota code | Value | Adjustable |
|---|---|---|---|---|
| Nova 2 Lite (cross-region inference) | Model inference requests per minute | L-F06F1187 | 20 RPM | False |
| Titan Text Embeddings V2 (on-demand) | Requests per minute | L-26C560CE | 60 RPM | False |

D-06 directs that both are treated as fixed limits for the project.

### Observed throttling

- Spike 7 (D-05 in the decisions file): Bedrock throttled at about 1 request per second, with several 429 responses on U01 and I01. I01 ended as PLANNER_MODEL_FAILED after ThrottlingException 429s. The raw spike report named in D-05 (`tests/target/bedrock-spike/spike-2026-11-13T212306620674600Z.json`) is a gitignored build output and was not read for this file. FIXTURE class (a spike over fixtures).
- Titan during the vector load (REAL-DATA LOCAL): the loader runs at a fixed 55 requests per minute (1..55 allowed, under the 60 RPM quota; [`modules/storage/README.md`](../modules/storage/README.md), "Rate: 55 requests per minute fixed"), and the load of 9,862 embeddings took about 3 hours by that README's own description. `retries` 0 and `rejected` 0 in `summary.json`. This is a measured absence of throttling at 55 RPM, not a measurement of the quota itself.

### Consequences (derived, not measured)

- Query throughput: at about 3 LLM calls per query (planner plus synthesis path), 20 RPM allows at most about 6-7 queries per minute.
- Load generation: D-06's orchestrator note derives an Experiment D in-flight cap of 1 at 20 RPM. Experiment D was not run.
- Embedding: Titan V2 embeds one text per call, so about 11,000 vectors need at least about 3 hours at 60 RPM. The measured load used 55 RPM.
- Failure surface: throttles that outlast the backoff surface as PLANNER_MODEL_FAILED (planner ends `PlannerFailure.ModelFailed`).

### Client backoff schedule

From the storage report [agent-report-55-storage-s5.md](agent-runs/phase-15/agent-report-55-storage-s5.md), labelled FIXTURE there (tests were pending when it was written, so this is the implemented design, not a measured result).

- After a throttle (ThrottlingException or HTTP 429) the next call waits before its single wire call. The wait is `exp = min(8 s, 1 s * 2^(n-1))` with equal jitter in [exp/2, exp]. The throttled call itself returns a transient error immediately.
- Effective schedule: throttle 1 waits 0.5-1 s; 2 waits 1-2 s; 3 waits 2-4 s; 4 waits 4-8 s; 5 and later wait 4-8 s. A success resets the count.
- A call is refused with NoBudget (no wire call made) when the wait exceeds the 10 s per-call cap or the remaining 30 s deadline.
- The SDK's own retries are disabled, so retries do not double up. The planner loop and the embedder service retry above the port and stack with these waits.
- ServiceQuotaExceededException is treated as transient but triggers no backoff.
- A throttle counter (`ThrottleStats`) records throttles, backoff waits, waited time and refusals.

## 3. S3 Vectors limits the code depends on

Status: **RECORDED (code or README)**. They are stated in [`modules/storage/README.md`](../modules/storage/README.md), which cites the AWS documentation, and were not re-read against it in Phase 17. `LoadCost.scala` says the AWS pages "state limits but NO prices".

| Limit | Value | Where it appears |
|---|---|---|
| QueryVectors `topK` per request | at most 10,000 (the configured `query.max_vector_limit` can never exceed it) | storage README, "Bounds" (lines 286-287) |
| QueryVectors page size | at most 100 results per page from the service; the real adapter pages | same |
| PutVectors batch | the loader loses at most the embeddings of the put batch in flight, at most 500 vectors | storage README line 608 |
| Indexes per (environment, scope) | five, created by Terraform only | [architecture.md](architecture.md) section 5 |

## 4. Prices: UNVERIFIED

`LoadPricing.RecordedUnverified` ([`LoadCost.scala`](../modules/storage/src/main/scala/scholarchain/storage/vectors/LoadCost.scala)) holds list prices for `us-east-1`. **`verifiedOn = None`: nobody has verified any figure.** The file's own honesty note says the S3 Vectors PUT price per logical GB, the per-TB query data charge and the minimum billable bytes per PUT (131,072) were "recalled from the public pricing pages and not re-read". `summary.json` has `pricesVerifiedOn` null, and every banner says "prices UNVERIFIED". Also UNVERIFIED: whether `GetIndex` calls are billed.

| Figure in the code | Value (USD) | Status |
|---|---|---|
| Titan, per 1,000 input tokens | 0.00002 | UNVERIFIED |
| S3 Vectors PUT per logical GB | 0.20 | UNVERIFIED |
| S3 Vectors PUT per 1,000 vectors (bound) | 0.005 | UNVERIFIED |
| S3 Vectors storage per GB-month | 0.06 | UNVERIFIED |
| QueryVectors per million calls | 2.50 | UNVERIFIED |
| Query data charge per TB processed | 0.004 | UNVERIFIED |

Consequence: the laptop spend-ledger total of USD 0.13159363 (cap USD 0.50) is computed from unverified list prices. No Cost Explorer reading exists for it ([evaluation.md](evaluation.md) section 4.0, "Cost"; [limitations.md](limitations.md) section 27). The retrieval ledger charge assumes 1 GB processed per QueryVectors call, a deliberate upper bound.

## 5. Project limits (budget and capacity), for completeness

These are policy limits, not AWS service limits. Source: [docs/agents.md](agents.md) (amendment A-4, escalation rule 6) and `guard-dangerous.sh`.

| Limit | Value |
|---|---|
| Cumulative gross spend ceiling and hard limit | USD 30.06 through 2026-11-30 (instructor exception D-27) |
| Pause point | USD 18 gross |
| Per AWS session cap | USD 2.00 |
| Run cost guard | USD 5 (`scripts/run-bounded-pipeline.sh`) |
| EMR instances | at most 5 (`SCHOLARCHAIN_EMR_MAX_INSTANCES`) |
| Concurrent load clients | at most 100 |

## 6. Not documented here

Limits of Neptune Serverless, DynamoDB, SQS, ECS Fargate, ALB and Step Functions that the Terraform relies on are not recorded in this file, and no verification date exists for them in the repository. They are UNVERIFIED as service limits. The Terraform values are the declared maxima ([architecture.md](architecture.md) section 6). Two SQS facts appear in the storage README (line 152: about 120,000 in flight; redrive `maxReceiveCount` 1 to 1,000) and are RECORDED (code or README), not re-read.
