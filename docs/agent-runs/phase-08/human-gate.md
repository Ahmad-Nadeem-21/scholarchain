# Phase 8 human gate

Ratified by Ahmad (project architect), 2026-10-31.

> Provenance: this file was adopted from the orchestrator's draft by Claude (advisor chat) at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict

**ACCEPTED.** Phase 8 is ratified as complete for the local scope, with the scope deviations, decisions, remaining risks and carried-forward items below recorded explicitly. Phase 8 is embeddings and the S3 Vectors ingestion path: the core model-call port, the storage embedding queue and vector path, and the rag templates, semantic context and metric guard, all against in-process fakes.

## Basis for acceptance

- **Foreground gate** (`gate-final.md`): `sbt -batch clean check`, run by the human and verified by the orchestrator.
  - EXIT=0, a final `[success]` after 2198 s (Oct 31, 10:50:56 AM), and 0 `[error]` lines.
  - 2302 tests passed, 0 failed, exactly 1 canceled (A7).
  - core 380, storage 967, rag 97 (new), crossModuleTests 468. Entity resolution 153, hadoop 149 and spark 88 are unchanged.
  - The marker is FRESH and comes from this run.
- **First gate attempt, not counted** (`gate-attempt-01-fmt.md`, D-06).
  - It failed at storage `scalafmtCheck` before any test ran.
  - Cause: CRLF line endings in the working tree for 16 storage files, and one real formatting difference in `S3VectorsRunLoader.scala`. No agent had run storage's scalafmtCheck.
  - Repaired by formatting only (`agent-report-08`), verified as whitespace and layout only.
- **Code review:** `review-report-01.md` gave APPROVE, with 0 critical, major or security findings. The two minors and two nits went to the backlog (D-02 item 1). All five focus items were verified in the code: one renderer, metrics never from similarity, port boundaries, `textRef` resolution, and smoke-test non-vacuity.
- **Phase 8 gate checks**, all local, against fakes:

| Gate check | Evidence |
|---|---|
| The same vector key cannot silently refer to different text | Run side: a decode reject (`TextHashMismatch` or `KeyMismatch`), zero writes, pointer unchanged. Index side: `IntegrityFailure`. Text objects are write-once (`ConflictingContent`). All checked on real Spark rows (`test-report-02`). |
| The embedding model version is stored | Stored in every vector's metadata and in the shared pointer, and pinned per run. A query with another model is refused (`test-report-01`). |
| Text can be fetched through the ordinary S3 pointer | `textRef` resolves for 18 real Spark items across all 5 document types, and the hash is checked twice (storage, then rag). |
| Retrieval smoke tests pass | The known-neighbour orders and negative controls hold, also through the storage loader and query port. With a non-semantic embedder they fail (a probe). |
| Exact metrics come from graph or metric stores, not vector similarity | MetricGuard rejects a metric claim backed only by a vector hit, even when the text holds the same number, and accepts it with Spark metric evidence (`test-report-01`). |
| Cost and object counts are reported | **Deferred** (see the scope deviations). |

- **One renderer:** all 24 rag goldens equal real Spark `Summaries.run` output byte for byte (text, `textHash`, `summaryId`), with no extra rows.
- **AWS:** no AWS resource was created and no AWS or model call was made. All behaviour is tested against in-process fakes.

## Scope deviations

1. **Bounded AWS ingestion deferred to the Nov 17-19 session** (prompt constraint 1, D-02 item 7). The course spec asks for at least 10,000 vectors, or an instructor-approved smaller corpus. The AWS-dependent report items are deferred with it:
   - throughput;
   - query latency samples;
   - index counts on AWS;
   - **cost and object counts** (a gate item).
2. **No `sourceDataset` metadata key** (D-04 Q3). Spark's provenance is always `scholarchain`, and a constant carries no information.
3. **No institution IDs** (D-04 Q3). Spark writes no institution summaries, so `topic-institution-summary-v1` holds topic documents only.
4. **The golden-byte probe was not run** (`test-report-01`). test-engineer may not edit rag's production resources, where the goldens live. rag's own probe 3 (`agent-report-03`) showed that one changed golden byte fails the rag-side checks, and the Spark comparison itself checks every byte.
5. **No abstracts.** `paper-abstract-v1` holds paper summaries. The chunking policy is defined and unit-tested but not used.
6. **SQS and Bedrock adapters** come in the Nov 12-14 adapter step (D-02 item 6, D-03). Phase 8 has the queue port and the model-call port, with in-process fakes.

## Decisions made during this phase

D-01 to D-06 in `decisions.md`:
- **D-01:** the factory-engineer pass ratified (`36485a6`).
- **D-02:** the schedule reset for Phases 8-17.
- **D-03:** model calls go through a core model-call port, and `AwsSdkConfinementContractSpec` stays as it is.
- **D-04:**
  - rag owns the template spec and goldens, and Spark stays the only renderer;
  - vector text is context only, and metric claims need graph or metric evidence;
  - `topicIds` are derived from `evidenceIds`;
  - the core port covers embedding and LLM calls;
  - retry counts go into the RunLedger.
- **D-05:**
  - only `openalex:T<digits>` topic IDs, and other formats are counted and flagged;
  - truncation at 16 topics, flagged;
  - the rag bounds are code constants;
  - `metricVersion` is set by the Phase 9 evidence builder.
- **D-06:** gate attempt 01 does not count, and Phase 8 is accepted.

Orchestrator routing notes, not human decisions: step 3b (the VectorHit adapter); the D-05 dispatches; defect A (distance-noise normalization, storage); defect B (the work order's expected error corrected to match the accepted design).

## Manual changes (disclosed, escalation rule 8)

- **No manual source edits by the human or the orchestrator.**
- **The orchestrator removed two stale sbt lock directories** after usage-limit interruptions (`repair-01` under D-05, and `repair-02` after the human's "continue"). These were in the temp directory, outside the repository.
- **Interrupted runs:** test-engineer step 4 was interrupted twice (session limit, then the weekly limit) and re-dispatched fresh each time on the human's go.
- **Guard refusals, logged, with no workaround of a floor rule:** orchestrator commands were refused as `constitutional-file-write`, `opaque-redirect-target` and `unknown-cwd-target` (the documented over-blocks). Agents split or rewrote them.

## Remaining risks (carried forward, not resolved)

- **No real adapters.** Bedrock, SQS and real S3 Vectors are not built or verified. That covers filter semantics, distance ranges, array `$eq` matching and IAM. The port normalizes float noise in distances.
- **MetricGuard checks that evidence exists, not values.** A claim with a wrong number and valid evidence is accepted. The Phase 9 claim verifier compares values (backlog).
- **The metric detector has phrasing gaps** (m2). It is not exploitable in Phase 8.
- **A test-only `HashingTextEmbedder` is in rag main** (m1). Fence or move it before Phase 10.
- **The CRLF source is not established.** The guard against a repeat is that agents run scalafmtCheck and check line endings (backlog, factory-engineer).
- **The queue acks a message before the vector is put.** That is safe for the per-load queue. The SQS adapter must account for it, and for the abort-path receive cost.
- **Synthetic data only.** On the fixture, the D-05 flags and the reject count are 0.

## Carried-forward items

See `decisions.md` "Backlog (Phase 8)". Main owners:
- **rag-engineer (Phase 9):**
  - value comparison in the claim verifier;
  - m2 phrasings and mandatory metric declaration;
  - n1, a strict `fromJson`;
  - n2, the evidence-type fit;
  - U+2028 and U+2029 escaping;
  - `metricVersion` on METRIC evidence;
  - m1 before Phase 10.
- **domain-engineer, then rag-engineer:** promote the rag constants to core config.
- **storage-engineer (Nov 12-14 adapter step):**
  - the SQS adapter (ack timing, abort-path release);
  - the Bedrock adapter on the core port;
  - optionally, a get-only object read port.
- **build-engineer (optional):** a rag-to-storage `test->test` edge.
- **factory-engineer:** agents' final checks run the same scalafmtCheck tasks as `sbt check` and verify LF line endings; plus the guard over-block list.
- **Human:**
  - the Nov 17-19 bounded AWS ingestion (≥10,000 vectors or an approved smaller corpus);
  - the real `storage.vector_max_rejects` (Phase 14);
  - whether the D-05 flags should also go into the RunLedger (currently report only).

## Evidence reviewed

- `prompt.md`; `decisions.md` (D-01 to D-06, the routing notes, the backlog);
- `agent-report-01` to `-08`; `test-report-01`, `-02`; `review-report-01`;
- `repair-01`, `-02`; `gate-attempt-01-fmt.md`; `gate-final.md`.

## Artifact classification (Phase 8 deliverables)

- **Agent-generated:**
  - `modules/core/**` changes (domain-engineer: `modelcall`);
  - `modules/storage/**` (storage-engineer);
  - `modules/rag/**` and `prompts/**` (rag-engineer);
  - `tests/**` (test-engineer).
- **Orchestrator-assembled evidence:** `docs/agent-runs/phase-08/*.md` other than `prompt.md`, the decisions recorded in `decisions.md`, and `human-gate.md`.
- **Human-authored:** `prompt.md` (the Phase 8 constraints), `human-gate.md`, `commit.txt`, and the decisions recorded in `decisions.md`.

## Ratification

I, Ahmad, ratify Phase 8 of ScholarChain as complete for the local scope. The scope deviations are deliberate decisions made to meet the Nov 25 deadline, and the remaining risks above are accepted as known, not resolved.

Accepted commit hash: recorded in `commit.txt`.
