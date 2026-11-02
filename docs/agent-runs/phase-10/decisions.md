# Phase 10 decisions log

Assembled by the orchestrator. Each entry quotes the human's own message in the Phase 10 orchestrator session or restates it closely. This file records decisions. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-11-01): operating rules carry over; Phase 9 committed; two parallel tracks

**Decision (human, verbatim in substance):**

1. The Phase 8 D-02 operating rules carry over unchanged.
2. **Commit:** Phase 9 is committed as `f0b43d5` ("Phase 9: record commit hash"; the content commit is `cb1fdaa`). The working tree was clean at session start.
3. **Two parallel tracks start now**, ahead of the Nov 4 plan:
   - the app track: Phase 10;
   - the infra track: the integration contract (`docs/integration-contract.md`), then Phase 12 Terraform.
4. Owners are disjoint across the tracks. At most one sbt/JVM at a time.
5. Terraform: `terraform fmt` and `terraform validate` only. No plan, and nothing that changes a real account, until the human approves.
6. Targets: contract approved by Nov 3; Phase 10 gate by Nov 6.

**D-01 progress.**
- `prompt.md` written (spec verbatim plus the human's constraints).
- Infra step 1: documentation-engineer dispatched to draft `docs/integration-contract.md` as a proposal.
- Infra step 1: done (`agent-report-01-docs-contract.md`). The status is PROPOSED, not approved, and open questions C-1 to C-12 go to the human.
- Read-only services inventory (orchestrator, through an Explore agent), reported in-session with the proposed Phase 10 split. Nothing is dispatched until the human says go.

## D-02 (2026-11-01): integration contract approved; Phase 10 design P-1 to P-8; go

**Context.** `docs/integration-contract.md` (PROPOSED, `agent-report-01-docs-contract.md`) with open questions C-1 to C-12, and the orchestrator's read-only services inventory, design questions P-1 to P-8 and proposed split, reported in-session on 2026-11-01.

**Decision (human, verbatim in substance):** with the changes below, the contract becomes APPROVED.

1. **C-1 to C-7, C-10 and C-12: approved as drafted.** For C-4, the contract documents why the APIs are merged into one `api` service.
2. **C-8: the embedding model.**
   - Embeddings use `amazon.titan-embed-text-v2:0`, dimension 1024, cosine.
   - Entity-resolution adjudication uses the same Haiku inference profile as synthesis (`us.anthropic.claude-haiku-5-5`).
   - infra-engineer verifies, from current documentation, that both are available in us-east-1.
3. **C-9: config.**
   - Add the five keys.
   - Each runtime gets a narrower config view: services validate only their own sections and need no Spark or entity-resolution keys to boot.
   - Owner: domain-engineer, in 10-0d.
4. **C-11: budget.**
   - An AWS Budget of USD 50 for the project, with alerts at USD 15, 30 and 45.
   - Teardown after every AWS session is mandatory, because of Neptune's cost.
5. **Phase 10 design: P-1 to P-8 are approved as proposed.**
   - P-1: the JDK `com.sun.net.httpserver` with a bounded pool and uPickle. No new dependency.
   - P-2: job ID = session ID; the session status is the job state; a bounded in-process async executor that rejects when full.
   - P-3: query ID = session ID, derived from (principal, Idempotency-Key). **This narrows Phase 9 D-02 Q7 for the API: API callers no longer supply the query ID.**
   - P-4: a write-once index from evidence ID to bundle (storage).
   - P-5: a keyset cursor template for neighbours (storage).
   - P-6: graph and vector ports refresh on an interval and on a stale-run signal, swapped atomically.
   - P-7: `EmbeddingModelMismatch` stays typed through rag, appears as an explicit limitation, and makes readiness report not-ready.
   - P-8: services main code builds everything from ports, with no fakes. A `Main` wired to real adapters comes in the adapter step.
6. **Go with the split as proposed:** 10-0d, 10-0s and 10-0b in parallel, then 10-0r, 10a, then 10b and T1, then one review, then the gate.
7. **Infra track:**
   - infra-engineer starts Phase 12 now against the approved contract: the availability check first, then `terraform fmt` and `validate` only.
   - No plan, and nothing that touches a real account, until the human approves.
   - The human will reconnect the terraform MCP server.
8. Stop on usage limits.

**Orchestrator routing notes (not human decisions).**
- The contract's status line and the D-02 changes are documentation-engineer's edit (`docs/**`). It runs in parallel with infra-engineer, and infra-engineer's work order carries the D-02 values directly.
- **C-11 and escalation rule 6.** The budget is now defined (USD 50). The per-run (USD 10) and 50%-of-budget thresholds in `docs/agents.md` stay as the approved placeholders. Restating them against the USD 50 budget is a constitutional text change (factory-engineer), and is in the backlog unless the human orders it.

**D-02 progress.**
- Dispatched in parallel on 2026-11-01. The owners are disjoint, and the three sbt users share the lock:
  - documentation-engineer: the contract status and the D-02 changes;
  - infra-engineer: 12a, the availability check, then Terraform with `fmt` and `validate` only;
  - domain-engineer: 10-0d;
  - storage-engineer: 10-0s;
  - build-engineer: 10-0b.
- All five returned. Their reports are `agent-report-02` to `-06`:
  - contract APPROVED;
  - 10-0d: core 463/0;
  - 10-0b: assembly rules, prompts packaged as resources;
  - 12a: fmt and validate pass, with 7 departures and a blocked secrets module, all for the human;
  - 10-0s: storage 1113/0.
- **Orchestrator probe (4:46 PM, live tree):**
  - `Test/compile services/verifyServicesAssembly`: EXIT=0;
  - `packageJobs core/test`: EXIT=0, 463/0.
- **10-0r (rag-engineer):** dispatched. It covers:
  - P-7;
  - P-6 refresh for graph and vector ports;
  - the PromptLibrary classpath loader;
  - Phase 8 m1, `HashingTextEmbedder` out of rag main;
  - the query ID = session ID check.
- **10-0r:** done (`agent-report-07-rag-10-0r.md`).
  - rag: 593 passed, 0 failed.
  - `crossModuleTests/Test/compile` breaks on 3 call sites in `tests/**` (public type changes).
- **Orchestrator routing (not human decisions):**
  - **T0 (test-engineer).** The mechanical `tests/**` repair, plus fake-detector coverage of every in-memory or deterministic fake (Phase 10 constraint). Dispatched in parallel with 10a (disjoint owners, sbt lock).
  - **10a (service-engineer).** Dispatched.
  - **`minStaleGapMs`.** For now services pass `services.port_refresh_interval_ms`. A dedicated key goes to the backlog (domain-engineer).
  - **StageAudit code.** The `abstentionReason` carrier is accepted for Phase 10. A first-class field goes to the backlog.
- **T0:** done (`test-report-01-t0.md`). crossModuleTests: 996 passed, 0 failed.
- **10a:** done (`agent-report-08-services-10a.md`). services: 53 passed, 0 failed.
- **Probe after 10a:** EXIT=0. services 53/0, and the fake, package and SDK boundary specs 23/0.
- **Orchestrator routing after 10a (not human decisions):**
  - 10b (service-engineer) is dispatched.
  - In parallel, two small dispatches remove the 10a interim seams:
    - 10-1d (domain-engineer): `services.max_request_body_bytes`, `max_question_chars`, `session_retention_seconds` and `stale_refresh_min_gap_ms`;
    - 10-1s (storage-engineer): a runtime `KeyLayout` built from `DataPlaneSettings`.
  - 10b adopts them only if they land before it finishes. Otherwise a short services follow-up adopts them.
  - T1 (test-engineer) runs after 10b, so that it attacks the full route set.
- **10-1d, 10-1s, 10-1r:** done (`agent-report-09`, `-10`, `-11`).
  - core: 466 passed, 0 failed;
  - storage: 1119 passed, 0 failed;
  - rag: 595 passed, 0 failed.
- **10b:** done (`agent-report-12-services-10b.md`).
  - services: 130 passed, 0 failed;
  - the contract specs: 23 passed, 0 failed.
- **Probe after 10b:** `Test/compile services/test` exited 0, with services at 130 passed, 0 failed.
- **Orchestrator routing after 10b (not human decisions):**
  - **10-2r (rag-engineer):** `QueryPipeline` calls `QuerySessions.recordStage`. The course spec requires the Jobs API to report the stage, and 10b reports it as null. It runs in parallel with T1, because the owners are disjoint.
  - **T1 (test-engineer):**
    - API contract and adversarial tests over the full route set, under `tests/**`;
    - the end-to-end lifecycle through the HTTP layer.
- **10-2r and 10c:** done (`agent-report-13`, `-14`). Stages are recorded, the example fixtures updated, and stage-write failures logged and counted. rag 603/0, services 131/0.
- **T1:** done (`test-report-02-t1.md`). 120 tests: 116 passed, 4 KNOWN DEFECT tests failed (D-1 to D-4).
- **Repairs:**
  - S-1 for D-3 and D-4 (`repair-01-services-s1.md`);
  - R-1 for D-1 and D-2 (`repair-02-rag-r1.md`). rag 632/0.
- **Probe after the repairs:** EXIT 0. services 133/0; Services adversarial and contract specs 120/0.
  - One unconfirmed flake: services `ResilienceSpec:59` (1999 against 2000 ms), seen once under contention.
- **Review R (code-reviewer, one pass):** dispatched with the 5-item focus list.
- **Review R:** REQUEST_CHANGES (`review-report-01.md`). 2 majors (F1, F2) share one root cause: a failed or unacknowledged session write leaves the session non-terminal, and the key is poisoned for the retention window.
- **Orchestrator routing (not human decisions), under Phase 8 D-02 item 1:**
  - The majors are repaired.
  - Minors and nits go to the backlog.
  - Exception: F3, the missing write-fault test. It goes in with the repair, because a test that misses the fault is how F1 and F2 escaped.
  - The steps:
    - R-2 (rag-engineer): fix F1.
    - S-2 (service-engineer): fix F2. It runs in parallel with R-2.
    - T2 (test-engineer): F3 regression tests for F1 and F2 under `tests/**`.
    - Then one re-review of the repair diff.
  - F4 (a flaky test) is a minor, but service-engineer is touching the same file, so S-2 may fix it in the same dispatch if it is trivial.
- **Repairs done:**
  - R-2 (`repair-03-rag-r2.md`): rag 644/0.
  - S-2 (`repair-04-services-s2.md`): services 144/0, F4 fixed.
  - T2 (`test-report-03-t2.md`): Services specs 140/0. Full `crossModuleTests/test` 1128/0 across 65 suites (23 min 17 s).
- **Re-review: APPROVE** (`review-report-02-rereview.md`). F1 and F2 are closed, with 0 critical and 0 major. m1 to m3, n1, n2 and Q1 go to the backlog.
- **The app track is ready for the human's foreground gate** (`sbt -batch clean check`).
- **Open human items (not gate blockers):**
  - the auth design and `/metrics` exposure (escalation rule 3);
  - the question-length default of 4000;
  - the 12a infra decisions (`agent-report-05-infra-12a.md`).

## D-03 (2026-11-02): the gate passed; Phase 10 accepted

**Decision (human, verbatim in substance):**
- The human ran the foreground gate, `sbt -batch clean check`, logged at `tests/artifacts/check-gate.log`. It finished with EXIT=0 at 2:11:22 AM on Nov 2.
- If it is green, Phase 10 is accepted. The orchestrator prepares `human-gate-draft.md` and the git add list, and the human commits.

**Orchestrator verification (`gate-final.md`):**
- EXIT=0, a final `[success]` and 0 `[error]` lines.
- 3891 passed, 0 failed, exactly 1 canceled (A7).
- Block counts: core 466, storage 1119, rag 644, services 144, crossModuleTests 1128; entity resolution 153, hadoop 149 and spark 88 are unchanged.
- The marker is FRESH, and its timestamp matches this run.

**Phase 10 is accepted.**

**Not recorded, so not decided:** the human asked the orchestrator to confirm that the 12a infra decisions were recorded as D-03. No 12a decisions were received in this session. The open 12a items are listed under D-02 progress and in `agent-report-05-infra-12a.md`. They become a new entry when the human gives them. The infra track stays paused, because `infra/terraform/**` has had no code review and no human decision.
- Guard over-block (orchestrator, for factory-engineer's backlog): a heredoc writing `prompt.md` was refused as `terraform-apply-destroy` because the prose named the Terraform apply step (residual risk 10). The orchestrator used the Edit and Write tools and did not retry a Bash variant.
