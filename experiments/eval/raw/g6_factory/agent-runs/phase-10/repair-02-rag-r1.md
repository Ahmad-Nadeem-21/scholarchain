# Repair 02: rag-engineer, R-1 (D-1 and D-2: an outage is a failure, not an abstention; no raw error text)

The orchestrator archived this from the agent's final report on 2026-11-01. It is a summary, not a verbatim copy. The defects come from `test-report-02-t1.md`.

- **STATUS:** complete within rag's scope. `prompts/**` was not changed.
- **Files modified:**
  - `ResearcherResolver.scala`: `ResolverError.code` and `.infrastructure`, a new `Absent` case, `CoauthorContext.Unavailable` with a closed code;
  - `Abstentions.scala`: "could not be looked up [CODE]";
  - `RetrievalSupport.scala`, `DeterministicRetrieval.scala`: `infrastructureFailure`;
  - `PathFinderAgent.scala`: a store failure during hop verification is now `PathOutcome.Failed` (previously `HopNotVerified`), with no store text;
  - `QueryPipeline.scala`: a `graphDown` ending returns `GRAPH_UNAVAILABLE` and marks the session FAILED with fixed text; the gates run after resolution and after retrieval; fixed texts for BuildFailed and synthesis;
  - tests: `PipelineRig.scala`, and `PathFinderAgentSpec.scala` updated for the intended behaviour change;
  - created: `OutageIsFailureSpec.scala`, 29 tests.
- **Classification of StorageError results:**
  - NotFound and WindowNotServed are data answers, so the pipeline abstains as before.
  - Every other StorageError, and any exception a port throws, is a failure that returns `GRAPH_UNAVAILABLE`.
  - In retrieval, only WindowNotServed is a data answer.
- **Results:**
  - `rag/test`: 632 passed, 0 failed. `rag/scalafmtCheck` and `rag/Test/scalafmtCheck` pass.
  - Mutation check: with the fix disabled, 23 of the 29 new tests fail. The 6 that still pass are the data-answer and control tests.
  - `ServicesResilienceSpec`: 12 passed, 0 failed, including both rag KNOWN DEFECT tests.
  - Adversarial plus Benchmark suites: 35 suites, 719 passed, 0 failed. Benchmark abstention behaviour is unchanged.
  - Line endings are LF.
- **Replay (D-2):** a replay after recovery still returns FAILED with `GRAPH_UNAVAILABLE`, as the design intends ("use a new Idempotency-Key"). The T1 assertion (not 200 ABSTAINED) holds.
- **Raw error text:** a distinctive marker planted in every read kind and in model errors never appears in user text. A source scan forbids `.message` and `getMessage` in the four user-text files.
- **Seen during the run:** `services/test` failed once, 132/1, in the services `ResilienceSpec.scala:59` breaker timing assertion (`Left(1999)` instead of `Left(2000)`) under contention. It is not rag's code.
- **Limits:**
  - A semantic-only outage still degrades the answer to graph-only.
  - A failed read in one window fails the whole multi-window run, by design.

## Orchestrator probe after R-1 and S-1 (2026-11-01, live tree, under the lock, no agent running)

`sbt -batch services/test "crossModuleTests/testOnly scholarchain.tests.adversarial.Services* scholarchain.tests.contracts.Services*"` returned EXIT 0.
- services: 133 passed, 0 failed.
- Services adversarial and contract specs: **120 passed, 0 failed**. All four KNOWN DEFECT tests pass.
- The `ResilienceSpec` timing failure (1999 against 2000 ms) did not reproduce. It is recorded as a possibly flaky test for the review and for service-engineer.
