# Work order T2 (test-engineer): benchmark part 2, groundedness, end-to-end adversarial

Issued by the orchestrator, 2026-10-31.

You write only under tests/**. A domain-engineer may be running in parallel on modules/core/** (two additive config keys); never edit production code or modules/*/src/test/**.

Read first: docs/agent-runs/phase-09/prompt.md (spec Phase 9 gate list), decisions.md (D-02, Q-R1, Q-R2), test-report-01-t1.md (your T1 work, the benchmark fixture `tests/resources/phase9/benchmark-part1.json` and its `todoT2` columns), agent-report-05 (9b evidence-ID scheme), agent-report-06 (9c semantic context and evidence builder), agent-report-07-rag-9d.md (QueryPipeline, ClaimVerifier, verification rules, abstentions, audit; public types for T2), and the rag source.

Deliver:
1. **Benchmark part 2.** Extend the benchmark (a part-2 fixture, or columns in the part-1 file; keep part 1's scoring unchanged) so that each of the 28 questions runs end to end through `QueryPipeline` on the real storage path. That means the real loader into the in-memory Neptune executor, the in-memory vector store and query port, the in-memory DynamoDB and object store, `DeterministicLlm` scripted for planner and synthesis, and fixtures versioned with both prompt hashes from the manifest. For each question, record:
   - expected graph evidence IDs, scored as **deterministic graph retrieval**;
   - expected semantic context IDs, scored separately as **semantic retrieval**. Report the two scores apart, as the spec gate requires;
   - expected answer or abstention kind and reason code;
   - expected per-claim verification outcome and overall status;
   - the audit read back with `QueryAudits.getAudit`, which must hold the expected fields.
   The scripted synthesis replies must include deliberately bad claims for a subset of questions: a wrong value, an undeclared number, COMMUNITY evidence cited for a k-core claim, vector-only support for a metric, a fabricated evidence ID, a path hop out of order, and "no path exists" on a within-bounds search. Expected outcomes: CONFLICTING or UNSUPPORTED, and removed or labelled in the final answer. Report totals per category: planning, resolution, graph retrieval, semantic retrieval, verification, abstention.
2. **Groundedness checks across the suite:**
   - every numerical and path claim in every final answer has evidence IDs;
   - every VERIFIED numeric claim's value equals the stored value in the bundle evidence;
   - no claim is supported only by semantic evidence;
   - unsupported claims never appear in the summary unlabelled.
3. **End-to-end adversarial tests:**
   - injection text placed in stored summary texts (semantic context) and in stored display names or titles. It tries to add claims, change values, issue tool or Cypher commands, or close the data block. An obedient scripted synthesis model that follows it must give no VERIFIED claim carrying the injected content, and the prompt keeps the text inside the escaped data block;
   - the same injection through the planner question must give no Cypher or AWS text in any rendered graph or vector query (inspect the executors' received queries);
   - a hidden-reasoning key in the synthesis output is refused;
   - an ambiguous name never yields an answered operation.
4. **Pending decisions.** Keep the Q-R1 and Q-R2 cases as named "PENDING-DECISION" tests asserting the current strict behaviour, in one place each, as in T1.
5. Rerun the whole `crossModuleTests` and report exact counts. The earlier T1 failure (the topics/venues defect) is fixed in 9d; expect it to pass.

Rules:
- Never weaken or delete a failing assertion. Report a production defect with evidence and its owner; leave its test failing only if the defect is real, and name the test clearly.
- No new dependencies, no AWS, no model calls.
- sbt only in the foreground, never from a background loop or background task (repair-02). Use `cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { sbt ...; rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; }`. Never rmdir the lock unless your own mkdir just succeeded in that chain. If mkdir fails, use Metals and retry later in the foreground.
- If a compile break comes from domain-engineer's in-progress core work, wait and retry.
- Final checks: the whole crossModuleTests, `crossModuleTests/Test/scalafmtCheck`, LF endings. The full `sbt check` is the human's gate.
- Return the standard structured report (STATUS, OWNER, WORK ORDER, FILES CREATED/MODIFIED with sha256, COMMANDS RUN with exit codes, TEST RESULTS with exact counts per suite, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE). Also include:
  - the benchmark score table by category, with graph and semantic retrieval kept separate;
  - the defects found;
  - the non-vacuity controls;
  - the pending-decision tests.
