# Phase 9 decisions log

Assembled by the orchestrator. Each entry quotes the human's own message in the Phase 9 orchestrator session or restates it closely. This file records decisions. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-10-31): operating rules carry over; Phase 8 committed

**Decision (human, verbatim in substance):** the Phase 8 D-02 operating rules and the Phase 7 D-31 standing policies carry over unchanged:
- one review pass; only critical, major and security findings block;
- one foreground gate;
- parallel dispatches only for disjoint owners;
- stop on usage limits, no auto-continue.

**Commit:** Phase 8 is committed as `750aed1` ("Phase 8: record commit hash"; the Phase 8 content commit is `1292c22`, recorded in `phase-08/commit.txt`). The working tree was clean at session start.

## D-02 (2026-10-31): design questions Q1 to Q7; step 9e; go

**Context.** The orchestrator's read-only inventory and proposed split, reported in-session on 2026-10-31 (gaps: no name-to-researcher read template, normalization only in hadoop `TextNorm`, no ranking template, neighbourhood depth at most 2 without hops, a single-window `QueryPlan`, no audit fields for tokens, latency or verification).

**Decision (human, verbatim in substance):**

1. **Q1, approved.** storage adds `mentions-by-normalized-name-v1`. domain moves name normalization into core, with a contract test pinning it equal to hadoop's `TextNorm`. No vector-based identity.
2. **Q2, approved.** A bounded two-ended search in rag over `coauthors` and `coauthorEdge`, capped by depth, per-hop results and a call budget. The answer says "no path within these bounds", with the bounds recorded as evidence. Backlog: a dedicated storage path template if Phase 15 latency requires it.
3. **Q3, approved.** `rank-by-metric-v1` as one fixed template per metric enum value, never built from text. Per-researcher community data is enough for Phase 9.
4. **Q4, approved.** A core `QueryAudit` record (tokens, latency, verification status, prompt, schema and model versions, metric versions), stored by storage beside the session.
5. **Q5, approved.** `TOPIC_FILTER` through `topicIds`, as context only. `INSTITUTION_FILTER` returns an explicit not-supported abstention.
6. **Q6.** The new runtime bounds go into core config, in the 9-0 domain step.
7. **Q7, approved as proposed.** The caller supplies the query ID, checked unique at session begin. Scores stay in the bundle content; the bundle ID excludes them.
8. **Step 9e, after 9d and before review: a Bedrock reality spike.**
   - storage-engineer builds the minimal real model-call adapter (pulled forward from the Nov 12-14 adapter step), behind the `RequiresAws` tag, never run by `sbt check`.
   - Before any AWS call, report for the human's approval: model ID, Region, IAM needed, maximum calls (about 15), and a cost cap of USD 5.
   - Run the planner and synthesis prompts on 10-15 benchmark questions. Report the schema-valid rate, retries, token counts, latency, and any prompt changes it suggests.
9. **Go.** 9-0 (domain and storage in parallel, one sbt at a time), then 9a to 9d, T1 and T2, then 9e, then one code-reviewer pass, then report to the human for the gate. Target Nov 8. Stop on usage limits.

**Orchestrator routing notes (not human decisions).**
- **9-0 storage is split in two.** 9-0s1 (the two read templates) runs in parallel with 9-0 domain. 9-0s2 (persisting `QueryAudit` beside the session) depends on the core record, so it runs after 9-0 domain returns.
- **9e needs a new dependency** (a Bedrock runtime SDK artifact). Under the routing table, a new dependency needs human approval before the work starts, and it is build-engineer (`build.sbt`) and dependency-updater (`project/Versions.scala`) work in separate work orders. The orchestrator will name the exact artifact and version and ask before 9e starts.
- **Every work order** carries the Phase 8 backlog check: the touched modules' `scalafmtCheck` and `Test/scalafmtCheck`, and LF endings verified with `git ls-files --eol`. The sbt lock is the atomic directory `C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock`.

**D-02 progress.**
- **9-0s1 (storage):** done (`agent-report-02-storage-9-0s1.md`). storage/test 1014 passed, 0 failed. It also adapted its own test fixture `EvidenceFixtures.scala` to the parallel core `QueryPlan` v2 shape.
- **Lock incident (disclosed by storage-engineer).** A polling command ran `rmdir` after a failed `mkdir`, briefly removing the sbt lock while domain-engineer held it; the agent recreated it within seconds. Effect: two sbt JVMs may have overlapped for a moment (D-02 item 4 of Phase 8). Orchestrator action: domain-engineer's final sbt results are accepted only from a run that started after this incident; future work orders forbid any `rmdir` of the lock except right after the agent's own successful `mkdir`. Backlog for factory-engineer: a lock helper script instead of hand-written `mkdir`/`rmdir`.
- **9-0 (domain):** running.
- **9-0 (domain):** done (`agent-report-01-domain-9-0.md`). core/test 443 passed, 0 failed; format checks pass.
- **Orchestrator probe after 9-0 (2026-10-31 11:59, after both agents had stopped, so after the lock incident):** `sbt -batch "core/test" "storage/test"` under the lock: EXIT=0; core 443 succeeded, 0 failed; storage 1014 succeeded, 0 failed. This confirms storage passes against the final core (QueryPlan v2), and satisfies the lock-incident re-run condition for domain.
- **9-0s2 (storage, QueryAudit persistence):** dispatched.
- **9a (rag, planner and resolver):** dispatched in parallel with 9-0s2 (disjoint owners rag and storage; 9a needs only the 9-0s1 templates and the core types, not the audit path). Both under the sbt lock.
- **9-0s2 (storage):** done (`agent-report-03-storage-9-0s2.md`). storage/test 1046 passed, 0 failed. Open for the human at the gate (not blocking under D-31a, no accepted decision changed): the audit item expires with its session (TTL coupling), so the durable audit tier is the evidence bundle plus the S3 answer object. The orchestrator carries it to the gate report.
- **9a (rag):** done (`agent-report-04-rag-9a.md`). rag/test 207 passed, 0 failed.
- **Open question Q-R1 for the human (identity policy, asked in-session 2026-10-31):** under 9a's rule a sole candidate is Resolved only when identity status and every resolution status are LINKED and every outcome ACCEPTED. Single-mention researchers never get LINKED (storage `MultiMentionStatuses`), so a sole NO_CANDIDATE or REJECTED_ONLY candidate is IdentityUncertain. Work continues meanwhile; T1 writes those cases as named "pending decision" tests.
- **9b (rag) and T1 (test-engineer):** dispatched in parallel (disjoint owners, sbt lock).
- **9b (rag):** done after re-dispatch (`agent-report-05-rag-9b.md`). rag/test 302 passed, 0 failed. T1 still running. **9c (rag)** dispatched (`work-order-9c.md`).
- **9c (rag):** done (`agent-report-06-rag-9c.md`). rag/test 383 passed, 0 failed (sbt, 13:38). The final format re-check was blocked by a stale lock (`repair-02`) and is the first step of 9d.
- **Open question Q-R2 for the human (asked in-session 2026-10-31):** the 9b "no publications in window" METRIC item has no `metricVersion` (no stored row), so the evidence builder refuses it under the D-05 item 4 rule and the operation abstains. Recommended: an explicit exemption for that one evidence kind (graph run ID and the run's window set in place of the metric version, supporting only "no publications in window W"). Strict meanwhile; isolated in one place with a named test.
- **Stale lock twice (`repair-02`):** cleared by the orchestrator at 14:18 and 14:49. Rule from now on: sbt in the foreground only. T1 was told by message; 9d's work order has it.
- **9d (rag):** dispatched (`work-order-9d.md`). T1 still running.
- **T1 (test-engineer):** done (`test-report-01-t1.md`). One production defect (planner does not ground topics, venues, institutions in the question), routed to rag-engineer inside the running 9d dispatch by message (same owner). Benchmark part 1: planning 28/28, resolution 28/28.
- **9d (rag):** done (agent-report-07-rag-9d.md), including the T1 grounding defect. rag/test 485 passed, 0 failed; PromptInjectionPlannerSpec 30/30; three other crossModule suites 84/84.
- **Orchestrator routing after 9d (not human decisions):**
  - **9d-cfg (domain-engineer), parallel with T2:** add runtime.synthesis_prompt_budget_chars (the shared 12000 default makes synthesis refuse typical bundles) and runtime.semantic_max_calls (9c borrows max_semantic_evidence_items). Additive keys under D-02 Q6; defaults are proposals for the human. Then a small rag adoption step.
  - **Backlog, not Phase 9:** a per-query total token cap key (per-stage caps exist); the vector run ID in QueryAudit (a schema change, to ask the human); coauthor display names in COAUTHOR_EDGE evidence; the prompt directory path and answer archive (service-engineer, Phase 10).
  - **T2 (test-engineer):** dispatched (work-order-t2.md).
- **9d-cfg (domain):** done (agent-report-08-domain-9d-cfg.md). core/test 444 passed, 0 failed. New keys runtime.synthesis_prompt_budget_chars (48000, ceiling 400000) and runtime.semantic_max_calls (8, ceiling 32): defaults are proposals for the human. **9d-adopt (rag)** dispatched in parallel with T2.
- **9d-adopt (rag):** done (agent-report-09-rag-9d-adopt.md). rag/test 490 tests, rc=0. Measured: a 50-item ranking bundle at default config renders to about 68000 characters, over the 48000 default; synthesis then refuses with no model call. T2 told by message.
- **Open question Q-C1 for the human (asked in-session 2026-10-31):** the synthesis budget default (48000) versus the measured worst case (about 68200). Options: raise the default to about 72000 (about 18k input tokens per synthesis call at worst), lower runtime.max_graph_evidence_items (about 35 fits 48000), or keep 48000 and accept the refusal for large bundles. 9e will measure real token counts.
- **T2 (test-engineer):** done (test-report-02-t2.md). crossModuleTests 694 run, 692 passed, 2 failed (defect A1/A2: model-written free text in IDENTITY and LIMITATION claims reaches the summary as VERIFIED or unlabelled). Benchmark: 40 questions, every category 100%, with graph retrieval (40/40) and semantic retrieval (40/40) scored separately. Repair R-A dispatched to rag-engineer (blocking under D-01: a security-class finding).
- **Observation for the human (Q-W1, asked in-session):** 8 of 28 part-1 questions abstain with NO_EVIDENCE because they give no window (6) or a window the run does not serve (2). There is no default window by design.
- **R-A (rag):** done (agent-report-10-rag-repair-ra.md). rag/test 504/504; EndToEndAdversarialSpec 40/40; BenchmarkPart2Spec + GroundednessSpec 82/82. Known limits recorded (lexical residual check, CONTEXT wording shown labelled). Orchestrator probe: full crossModuleTests under the lock.
- **Orchestrator probe after R-A (killed, 2026-10-31):** Claude Code stopped the background shell for low system memory. Completed before the kill: core 444/0, storage 1046/0, rag 504/0. crossModuleTests did not finish. The orchestrator's lock (16:54) is still held and JVMs 35428 and 21656 (about 6.7 GB) are probably still running; the human was asked to end them or let them finish. Not restarted.

## D-03 (2026-10-31): 9e dependency; Q-R1, Q-R2, Q-C1, Q-W1; defaults; order; test JVM heap

**Decision (human, verbatim in substance):**

1. **The human stopped JVMs 21656 and 35428** (the killed probe). The orchestrator removes its lock.
2. **9e dependency approved:** `software.amazon.awssdk:bedrockruntime` 2.55.8, storage only. Before any AWS call, still report model ID, Region, IAM, maximum calls and the USD 5 cap.
3. **Q-R1:** a lone single-mention candidate resolves, flagged low-confidence; the answer must state the identity confidence.
4. **Q-R2:** "no publications in window" is exempt from the metric-version rule, but carries the run ID and the window as evidence.
5. **Q-C1:** synthesis prompt budget default 24,000 tokens; revisit only if 9e shows truncation.
6. **Q-W1:** no window means all served windows, capped; the answer states which windows.
7. **Other config defaults:** accepted as proposed (agent-report-01 runtime and rag tables; semantic calls 8, ceiling 32; synthesis ceiling 400,000).
8. **Order:** 9e first, then the code-reviewer pass.
9. **Now:** build-engineer caps the forked test JVM heap (`Test / javaOptions`, about `-Xmx4g`) with a targeted check. Second memory kill from a test JVM of about 7 GB.
10. Stop on usage limits.

**Orchestrator action.** After the human's message, `tasklist` showed only 18648 and 51308; the orchestrator removed its own lock.

**Orchestrator routing notes (not human decisions).**
- **Q-C1 units.** The config key `runtime.synthesis_prompt_budget_chars` counts characters and rag has no tokenizer. The orchestrator implements 24,000 tokens as 96,000 characters (4 characters per token, a documented conversion), keeping the ceiling 400,000. 9e reports real token counts against it, so the conversion can be corrected then. Flagged to the human.
- **Q-W1 cap.** A new key `runtime.no_window_max_windows` (domain-engineer), default 8 (= `QueryPlanContract.MaxWindows`); windows beyond the cap are listed as not covered, never silently dropped.
- **Sequence.** Now, in parallel (disjoint owners): build-engineer (test heap cap, plus the approved `bedrockruntime` dependency in `build.sbt`; no `Versions.scala` change, the SDK version is already pinned) and domain-engineer (the 96,000 default and the window-cap key). Then rag-engineer (Q-R1, Q-R2, Q-W1 behaviour). Then test-engineer (flip the PENDING-DECISION tests, relax groundedness rule 4 for composed IDENTITY and LIMITATION, update the windowless benchmark questions). Then 9e: storage-engineer builds the adapter and reports the AWS plan for approval, with no AWS call.

**D-03 progress.**
- **D-2 (domain):** done (agent-report-11-domain-d2.md). core/test 445 passed, 0 failed. Synthesis default 96000 characters; new `runtime.no_window_max_windows` (8).
- **R-B (rag: Q-R1, Q-R2, Q-W1):** dispatched.
- **B-1 (build):** done (agent-report-12-build-b1.md). `-Xmx4g` on all forked test JVMs (`testJvmMaxHeap`), with test forking added to storage, rag and services. At most one forked test JVM at a time (existing restriction). `bedrockruntime` added to storage only. AwsSdkConfinementContractSpec 5/5; rag/test 504/504; forked JVM peak 373 MB during rag/test. Optional, for the human: an sbt JVM cap would need a root `.jvmopts` or `.sbtopts`, an ownership gap (factory-engineer).
- **9e step 1 (storage):** the Bedrock adapter and the AWS call plan, with no AWS call, dispatched in parallel with R-B (disjoint owners).
- **9e step 1 result:** done (agent-report-13-storage-9e-adapter.md). storage/test 1066 passed, 0 failed. AWS call plan: Haiku 5.5 through `us.anthropic.claude-haiku-5-5` from us-east-1; `bedrock:InvokeModel` only; at most 30 calls; cost formula and a per-call worst-case stop rule; prices not verified (the human supplies the rates). The confinement spec is to be re-run once rag compiles. Plan to the human for approval.
- **Orchestrator note on IAM.** CLAUDE.md requires all AWS infrastructure in Terraform, and Phase 1 human decision 6 keeps credentials with the human. For the spike, the invoke permission is either a human-supplied least-privilege profile (the human's own credential handling) or an infra-engineer Terraform role. Asked of the human.
- **R-B (rag):** done (agent-report-14-rag-rb.md). rag/test 531/531. Agent choices flagged to the human: an exact-ID lookup follows the Q-R1 rule; under the evidence bound, a windowless query covers fewer windows and says so (it does not abstain). Prompt unchanged; a v2 line on LOW identities is optional.
- **T3 (test-engineer):** update the tests/** expectations for D-03, relax groundedness rule 4 for composed IDENTITY and LIMITATION, re-run the confinement spec, and write the RequiresAws spike harness with no AWS call. Dispatched (work-order-t3.md).
- **T3 (test-engineer):** done (test-report-03-t3.md). Whole crossModuleTests, run twice under the 4 GB cap: 791 run, 779 passed, 12 failed (defects D1 and D2). Spike harness written; no AWS call. Confinement spec 5/5. Forked JVM peak working set 4737 MB.
- **Orchestrator routing (not a human decision):**
  - **D1:** the Spark contract writes outcome UNRESOLVED for REJECTED_ONLY mentions. Fixed in rag to match the real contract, not by changing Spark, which keeps D-03 item 3 as the human worded it.
  - **D2:** fixed in rag.
  - Both are in repair R-C (rag), dispatched.
  - **Backlog for build-engineer:** crossModuleTests' cached `update` missed `bedrockruntime` until a manual `crossModuleTests/update`; the human's gate may need it once.
- **R-C (rag):** done (agent-report-15-rag-rc.md). rag/test 535/535. Five cross-module suites: 240 of 241 passed. The one remaining failure is claimed to be a wrong test expectation (Rex Rooke missing from `expectedResolved`). T3b (test-engineer) dispatched to verify the stored facts first, not to assume.
- **T3b (test-engineer):** done (test-report-04-t3b.md). Rex Rooke's stored facts were verified on the real fixture (REJECTED_ONLY, 1 mention, UNRESOLVED), so the test expectation was the error. Whole crossModuleTests: 793 run, 793 passed, 0 failed; scalafmtCheck passes. Benchmark part 2 is complete in every category. Waiting on the human for the 9e spike approvals, or for permission to run the review first.
- **Guard refusal (orchestrator, logged):** a `cat > ... <<'EOF'` archive command was refused as `secret-read` (key-like text in the report body). Not retried as a variant; the Write tool was used instead.

## D-04 (2026-10-31): review before the spike; the human runs the spike

**Decision (human, verbatim in substance):**
1. Run the code-reviewer pass now, one pass. Focus: user text never becomes query code; ambiguity never silently resolves; every numeric and path claim has evidence IDs; injection tests are non-vacuous; deterministic and semantic evidence stay separate.
2. 9e waits for the human's approval.
3. The human runs the spike personally, in the foreground, with the human's own AWS profile. The orchestrator prepares the exact command, the console steps and the expected output.
4. Stop on usage limits.

**Orchestrator action.** code-reviewer dispatched. Spike runbook assembled as `spike-runbook.md` from agent-report-13 and test-report-03 and the harness source (read-only).

**D-04 progress.**
- **Review (review-report-01):** REQUEST_CHANGES with 0 critical, 2 major (M1: text numbers accepted against cardinalities or optional values; M2, security: semantic text licensing quoted and capitalized runs in non-CONTEXT claims), 4 minor and 3 nit. Focus items 1, 2 and 5 verified; 3 not verified; 4 partly verified.
- **Routing under D-01 and D-02 item 1:** M1 and M2 block. **R-D (rag-engineer)** dispatched. Then T4 (test-engineer) adds m2 and m3, which pin M1 and M2 in tests/**. Then a re-review limited to the M1 and M2 fixes (D-02 item 1: re-review after a major fix).
- **To the backlog:** m1, m4, n2 (rag-engineer); n1 (test-engineer); n3 (storage-engineer).
- **Reviewer's open question 1:** spike-runbook.md was written while the review was running; it exists now.
- **R-D (rag):** done (agent-report-16-rag-rd.md). rag/test 551 passed, 0 failed; four cross-module suites 215 passed, 0 failed. Numbers are bound to their measure, and semantic text no longer licenses names or quotes in non-CONTEXT claims. **T4** dispatched.
- **Reviewer's open question 2:** carried to T4.
- **T4 (test-engineer):** done (test-report-05-t4.md). Whole crossModuleTests 807 passed, 0 failed; scalafmtCheck passes. m2, m3 and n1 are done. Open question 2: the earlier narrowing removed real false positives but was too loose, and it is now tightened. **Focused re-review** of M1 and M2 dispatched.
- **Re-review (review-report-02-rereview.md):** REQUEST_CHANGES. M2 is closed in the code. M1 is NOT closed: four new lexical paths (M1-a to M1-d) still let a wrong number in the model's own wording reach the summary as VERIFIED.
- **Orchestrator escalation (routing table, Phase 11 rule "human escalation if the loop does not converge"):** this is the second round on M1, and each lexical patch has opened new paths. The orchestrator stopped the loop and asked the human to choose between a structural fix and a third lexical round (Q-V1, asked in-session 2026-10-31). Nothing was dispatched. test-engineer confirms that the ModelCallAndRendererBoundaryContractSpec detector narrowing removed a false positive and did not weaken the check.

## D-05 (2026-11-01): Q-V1, structural claim display; stop lexical patching

**Decision (human, verbatim in substance):** Q-V1 option (A), structural. Stop lexical patching.
1. The model outputs typed AnswerClaim records only; ClaimVerification runs on them; the displayed answer is composed by code from verified claims (VERIFIED as stated; PARTIALLY_SUPPORTED, UNSUPPORTED and CONFLICTING weakened or labelled per spec).
2. Any model-written free text carries no numbers, IDs, names or metric terms by construction (slot-based), or is labelled unverified narrative. No scanning-based guards as the primary control.
3. Uncertainty, missing evidence, and the breadth/intensity/team-size/bridge distinctions are rendered by templates over the claims.
4. Probes: a scripted model output that sneaks a number or ID into prose must not reach the displayed answer.
5. Then one re-review focused on M1-a to M1-d under the new design, then report to the human for the gate. Stop on usage limits.

**Orchestrator routing.**
- **R-E (rag-engineer):** the structural change, including the synthesis prompt and schema bump to v2.
- **T5 (test-engineer):** fixtures, rule 4, probes, plus the review minors m-1 and m-3 where they still apply.
- **Re-review (code-reviewer).**
- The lexical checks may stay as defence in depth. They are no longer the primary control.

**D-05 progress.**
- **R-E (rag):** done (agent-report-17-rag-re.md). rag/test 533 passed, 0 failed. Synthesis v2: typed slots only, no free text, code-composed display, withheld lines for UNSUPPORTED and CONFLICTING. The lexical text checks are removed from the claim path.
- **T5 (test-engineer):** dispatched to adopt v2 in tests/** and add the end-to-end probes for M1-a to M1-d.
- **T5 (test-engineer):** done (test-report-06-t5.md). crossModuleTests 843 run, 841 passed, 2 failed. The 2 failures are one defect: the display shows the model's numeral spelling ("02", "1.50"). Benchmark part 2 complete in every category (43 questions). M1-a to M1-d probes pass through the real pipeline.
- **Stale lock (third time, repair-02 pattern):** T5's backgrounded wrapper was killed at the 10-minute limit before `rmdir`. The orchestrator removed the lock (01:17:56) after checking only JVMs 18648 and 51308 were running.
- **R-F (rag):** the stored numeral is displayed instead of the model's spelling. Dispatched. Then the focused re-review.
- **R-F (rag):** done (agent-report-18-rag-rf.md). Canonical-numeral rule in `ValueCompare`. rag/test 538 passed, 0 failed; three cross-module suites 223 passed, 0 failed. Rounding to fewer places is kept; the reviewer is asked to judge it against D-05 item 3.
- **D-05 re-review** dispatched (code-reviewer, read-only). In parallel, the orchestrator runs a probe of all module tests plus the whole crossModuleTests, under the lock, as one background chain with a 60-minute timeout.
- **D-05 re-review (review-report-03-d05.md):** REQUEST_CHANGES. M1-a to M1-d are closed and D-05 items 1 to 6 are met. One major, F1: the displayed decimal is the model's rounding, which can collapse a nonzero value to 0.0, and honest copies of long stored doubles are refused. Minors m1 to m6 and nit n1. Per D-05 item 5, reported to the human. Nothing dispatched.

## D-06 (2026-11-01): Q-F1, display the stored value; one more round

**Decision (human, verbatim in substance):**
1. **Q-F1.**
   - The display shows the stored evidence value, formatted by code at a fixed per-metric precision (documented).
   - The model's declared number is used only for verification: it must equal the stored value at that precision, else VALUE_MISMATCH.
   - The model's spelling of a number never reaches the display.
   - This applies to A, W, bridge, TEMPORAL differences and every decimal metric.
2. **Same rag-engineer round:**
   - m1: template by matched key;
   - m2: sanitize CONTEXT quotes (strip bidi and zero-width characters, normalize typographic quotes, neutralize "[evidence:" and delimiter text) and probe it;
   - m4: limitation codes verified against the bundle, not automatically.
3. **test-engineer:**
   - decimal fixtures for F1 (0.04 vs "0.0", 0.96 vs "1.0", temporal differences);
   - expectations derived from stored values, not a reimplementation of ClaimDisplay (the m6 part F1 needs).
4. **Backlog:** m3, m5, n1, the rest of m6, and the unverified rankingCheck ties question.
5. **Then** one re-review scoped to F1, m2 and m4, then report to the human for the gate.
6. **Let the current probe finish first.** Stop on usage limits.

**D-06 progress.**
- **Orchestrator probe after R-F** (2026-11-01, 01:53 to 02:16, under the lock, released): `sbt -batch core/test storage/test rag/test crossModuleTests/test` gave EXIT=0. core 445 passed, 0 failed; storage 1066 passed, 0 failed; rag 538 passed, 0 failed; crossModuleTests 843 passed, 0 failed.
- **rag test count 551 to 538:** reconciled in rag-test-count-reconciliation.md at the human's request. Three suites (40 tests) were deleted with the removed text-scanning code. m4 is a real regression of the old A2 check and is in this round.
- **R-G (rag: F1, m1, m2, m4):** dispatched (work-order-rg.md).
- **R-G (rag):** done (agent-report-19-rag-rg.md). rag/test 571 passed, 0 failed. Synthesis prompt bumped to v3 (schema stays v2). Precision table chosen by the agent, for the human to confirm: A 2 places, W 3, bridge 4, counts whole; nonzero values never display as zero (3 significant digits). m1, m2 and m4 implemented.
- **T6 (test-engineer):** dispatched.
- **T6 (test-engineer):** done (test-report-07-t6.md). Whole crossModuleTests: 976 passed, 0 failed; scalafmtCheck passes. Benchmark part 2 complete in every category. No production defect. Open for the human:
  - the precision places;
  - an exact copy of a long stored double gives VALUE_MISMATCH;
  - no TEMPORAL difference on BRIDGE.
- **D-06 scoped re-review** (F1, m2, m4, plus the test-count mapping): dispatched.
- **D-06 re-review (review-report-04-d06.md): APPROVE.** Critical 0, major 0, minor 4, nit 3. F1, m2 and m4 are closed, and the test-count mapping holds with no gap. Per D-06 item 5, the orchestrator reports to the human for the gate.
- **Open for the human at the gate:**
  - the precision table;
  - Q1, the severity of an honest exact copy;
  - Q4, TEMPORAL on bridge;
  - the classification of finding 1 (look-alike characters in CONTEXT quotes) as non-blocking;
  - the audit TTL coupling (9-0s2);
  - the R-B agent choices.
- **Backlog after the review:**
  - rag-engineer: findings 1, 2, 3, 4, 6, 7, plus m3, m5, n1 and Q3;
  - test-engineer: 1b, 5, and the rest of m6.

## D-07 (2026-11-01): gate confirmations; Q1 fix; spike deferred

**Decision (human, verbatim in substance):**
1. **Precision table confirmed:** A 2 places, W 3, bridge 4, counts whole; a nonzero value never displays as zero.
2. **Q1.**
   - A declared value matches if it equals the stored value at the documented precision OR equals the exact stored value.
   - The display stays code-formatted.
   - rag-engineer implements it, with a test and a probe; targeted tests only.
3. **Q4.** TEMPORAL on bridge is not covered; emit an explicit limitation line. Backlog.
4. **Finding 1** is non-blocking; fix it in Phase 11 with an allow-list. Findings 1b, 2, 3, 4, 5, 6 and 7, and Q2 and Q3: backlog.
5. **Carried-over choices confirmed:**
   - the audit TTL coupling;
   - an exact-ID lookup follows Q-R1;
   - a windowless query covers fewer windows under the evidence bound and says so.
6. **The 9e Bedrock spike is deferred** to the first item of the Nov 12-14 adapter step. Record it as a scope deviation for human-gate.md.
7. **After the Q1 fix,** report to the human for the gate. No re-review is needed (no major). Stop on usage limits.

**Orchestrator routing:** R-H (rag-engineer, the Q1 exact-copy acceptance) dispatched.

**D-07 progress.**
- **R-H (rag):** done (agent-report-20-rag-rh.md). rag/test 575 passed, 0 failed. The exact stored copy is accepted and the display stays code-formatted. Agent choice flagged to the human: numerically identical padding beyond the stored places (e.g. "2.33333333333333350") is rejected. The targeted cross-module run shows 14 expected failures, all tests that pinned the old rule.
- **T7 (test-engineer):** dispatched to adopt the D-07 rule in tests/**.
- **T7 (test-engineer):** done (test-report-08-t7.md). Whole crossModuleTests: 986 passed, 0 failed; scalafmtCheck passes. Eight fixtures were changed per D-07 item 2, and the stay-mismatch cases were kept. Per D-07 item 7 (no re-review), the orchestrator reports to the human for the gate.
- **D-07 addendum (human, 2026-11-01): padding not accepted for now.** A numerically identical copy padded beyond the stored places stays VALUE_MISMATCH. Backlog it with the 9e spike: enable it if the real model pads. The human is running the gate.

## D-08 (2026-11-01): gate green; Phase 9 accepted

**Gate (human, foreground):** `sbt -batch clean check`, verified by the orchestrator in `gate-final.md`.
- EXIT=0, final `[success]` at 3:11:05 PM, 0 `[error]` lines.
- 3462 succeeded, 0 failed, exactly 1 canceled (A7).
- Blocks:
  - core 445; storage 1066; rag 575; crossModuleTests 986;
  - hadoop 149, spark 88 and entity resolution 153: unchanged.
- The marker is FRESH, from this run.

**Decision (human, verbatim in substance):** "If green: Phase 9 accepted. Prepare human-gate-draft.md (include the 9e spike deferral to the Nov 12-14 adapter step, the Q-V1 lexical-to-structural redesign, the review rounds, and the backlog) and the git add list. I commit."

The gate was green, so **Phase 9 is accepted.** The orchestrator prepares `human-gate-draft.md` and the add list. The human writes `human-gate.md` and commits.
