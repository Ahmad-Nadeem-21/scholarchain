# Service limits

> DRAFT. Phase 17 material. This file currently holds one section; the other service limits are not yet documented here.

## Bedrock request quotas (fixed)

Source: the human's `aws service-quotas list-service-quotas` output of 2026-11-13/14, as recorded in decision D-06 in [docs/agent-runs/phase-15/decisions.md](agent-runs/phase-15/decisions.md). The RPM values are the human's statement. The raw command output is not archived in the repository, and this file does not replay it.

| Model | Quota | Quota code | Value | Adjustable |
|---|---|---|---|---|
| Nova 2 Lite (cross-region inference) | Model inference requests per minute | L-F06F1187 | 20 RPM | False |
| Titan Text Embeddings V2 (on-demand) | Requests per minute | L-26C560CE | 60 RPM | False |

D-06 directs that both are treated as fixed limits for the project.

### Observed throttling (measured)

Spike 7 (D-05 in the same decisions file): Bedrock throttled at about 1 request per second, with several 429 responses on U01 and I01. I01 ended as PLANNER_MODEL_FAILED after ThrottlingException 429s. The raw spike report named in D-05 (`tests/target/bedrock-spike/spike-2026-11-13T212306620674600Z.json`) is a gitignored build output and was not read for this file.

### Consequences (derived, not measured)

These are arithmetic from the quotas above, not measured results.

- Query throughput: at about 3 LLM calls per query (planner plus synthesis path), 20 RPM allows at most about 6-7 queries per minute.
- Load generation: D-06's orchestrator note derives an experiment D in-flight cap of 1 at 20 RPM (quota-bound at every level).
- Embedding: Titan V2 embeds one text per call, so about 11,000 vectors need at least about 3 hours at 60 RPM. D-06's orchestrator note states this does not fit the S1 timeline as estimated (0.3 h for vectors).
- Failure surface: throttles that outlast the backoff surface as PLANNER_MODEL_FAILED (planner ends `PlannerFailure.ModelFailed`).

### Client backoff schedule

From the storage report [agent-report-55-storage-s5.md](agent-runs/phase-15/agent-report-55-storage-s5.md), which is labelled FIXTURE there: tests were pending and sbt was not run when it was written, so this is the implemented design, not a measured result.

- After a throttle (ThrottlingException or HTTP 429) the next call waits before its single wire call. The wait is `exp = min(8 s, 1 s * 2^(n-1))` with equal jitter in [exp/2, exp]. The throttled call itself returns a transient error immediately.
- Effective schedule: throttle 1 waits 0.5-1 s; 2 waits 1-2 s; 3 waits 2-4 s; 4 waits 4-8 s; 5 and later wait 4-8 s. A success resets the count.
- A call is refused with NoBudget (no wire call made) when the wait exceeds the 10 s per-call cap or the remaining 30 s deadline.
- The SDK's own retries are disabled, so retries do not double up. The planner loop and the embedder service retry above the port and stack with these waits (the report notes a planner loop of N attempts can wait up to N x 10 s).
- ServiceQuotaExceededException is treated as transient but triggers no backoff.
- The report adds a throttle counter (`ThrottleStats`) for observing throttles, backoff waits, waited time, and refusals.
