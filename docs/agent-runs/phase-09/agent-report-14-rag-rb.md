# Agent report 14: rag-engineer, step R-B (D-03: Q-R1, Q-R2, Q-W1)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** COMPLETE. rag/test 531/531; rag/scalafmtCheck and rag/Test/scalafmtCheck pass; `crossModuleTests/Test/compile` succeeds (the suites compile but were not run). Prompts are unchanged (`answer-synthesis-v1`), so the T2 hash fixtures are unaffected.

## Rules

**Q-R1** (`ResearcherResolverAgent.confidenceOf`)
- A sole, uncut candidate whose identity is accepted-linked resolves with **High** confidence.
- A sole, uncut candidate resolves with **Low** confidence when all three hold:
  - the identity status is NO_CANDIDATE or REJECTED_ONLY;
  - every mention status equals that identity status;
  - every outcome is the implied one.
- Unchanged, still IdentityUncertain: CONFLICT_CANDIDATE, UNRESOLVED_CANDIDATE, LINKED_WITH_INTERNAL_DISAGREEMENT, and mixed statuses.
- Unchanged: more than one candidate, or a cut list, is still Ambiguous.
- **The agent's own choice:** an exact researcher-ID lookup follows the same rule.
- New type `IdentityConfidence` (High, or Low(status)). It is recorded in the IDENTITY_MATCH evidence, which changes the evidence IDs of resolved identity items.
- Every answer that uses a Low identity states it in a sentence composed by code (not the model), cites the identity item, and is emitted only for operations the answer states.
- Two new verifier rules:
  - `IDENTITY_CERTAINTY_OVERCLAIM` (Unsupported): certainty wording about a Low identity. Lexical word list; hedges are not flagged.
  - `IDENTITY_LOW_CONFIDENCE` (Partial): an IDENTITY claim about a Low identity.

**Q-R2** (`EvidenceChecks.metricVersionRule`)
- A ZERO_PUBLICATIONS METRIC item is exempt from `metricVersion` only when all three hold:
  - `graphRunId` equals its provenance run;
  - `window` is a window key;
  - `publicationCount` is "0".
- The exemption is keyed on the evidence kind only. If any of the three attributes is missing, the operation is refused.
- The verifier lets the item support only P = 0, in its own window, with its run:
  - a different value: VALUE_MISMATCH;
  - a different window: WINDOW_MISMATCH;
  - any other metric: NO_FITTING_EVIDENCE.
- `MetricGuard` refuses a forged item.

**Q-W1** (`DeterministicRetrieval` and the new `WindowExpansion` / `PerWindowResult`; core and the plan contract are unchanged)
- The plan stays windowless.
- TEMPORAL_COMPARISON runs with the used windows. Other window-needing operations run once per window, side by side.
- Windows used: the served windows, sorted, up to `runtime.no_window_max_windows`. The rest are listed as not covered.
- **The agent's own choice:** under the evidence bound, it covers fewer windows and says so, instead of abstaining the whole operation. A plan with a named window keeps the whole-operation rule.
- A sentence composed by code states which windows were used, which were limited by the bound, and which were not covered.
- A named but unserved window is still NotServed.
- The no-path statement covers every window.

## Files (sha256, LF)
- Created: `modules/rag/src/test/scala/scholarchain/rag/DecidedRulesSpec.scala` add32ce76690bd9525e3a3a869a62dc5eae3731301f59e129fd9655d1ea37707 (32 tests).
- Modified, main `modules/rag/src/main/scala/scholarchain/rag/`:
  - `resolve/ResearcherResolver.scala` 23cb9d10…
  - `evidence/EvidenceBuilderAgent.scala` 6ac58b9e…
  - `graph/Results.scala` fe3239ba…
  - `graph/DeterministicRetrieval.scala` c51f2fe6…
  - `answer/Abstentions.scala` eff1d188…
  - `verify/ClaimVerifier.scala` a9b336cf…
  - `verify/ClaimText.scala` d7f399ec…
  - `verify/VerificationRules.scala` f7aec3d2…
  - `verify/MetricGuard.scala` 0174a60e…
- Modified, tests: `EvidenceBuilderAgentSpec` 7b1f5338…, `ResearcherResolverSpec` 6e7b4535….
- Deleted: `PendingDecisionsSpec.scala`. Its 5 tests are replaced by "decided" tests, and each change is listed in the agent's report.

## tests/** expectations to update (for test-engineer)
1. **`ExecutorBackedResolverSpec`:**
   - lines 201-215: the PENDING-DECISION tests now expect Resolved, Low;
   - lines 119-123: use a CONFLICT or UNRESOLVED researcher for the uncertain-ID case;
   - lines 235-258: add Rex Rook and Solo Sable to `expectedResolved`;
   - the header comment.
2. **`BenchmarkPart1Spec`:** lines 340-350 (X03, X04), and possibly 99-109.
3. **`benchmark-part1.json`:** X03 and X04 (lines 228-229, 237-238) now expect RESOLVED (Low) and READY.
4. **`benchmark-part2.json`:**
   - X03 (line 763) and X04 (line 778) are now answered;
   - the windowless questions M01, M02, P01, P02, C01 and CM01 are now answered over the served windows, with the window sentence;
   - R01 and B01 stay NO_EVIDENCE.
5. **`EndToEndAdversarialSpec`:**
   - lines 899-919: the Q-R1 test now expects Answered, with the low-confidence sentence;
   - line 775: drop X03 and X04 from `unresolved`.
6. **`BenchmarkPart2Spec`:** lines 274-330 (Q-R2) now expect the P = 0 item to be cited and the claim VERIFIED.
7. **Fixture effects:** the evidence IDs of resolved identity items changed, so any golden that pins them fails. Windowless queries also add evidence and a WINDOWS_FROM_SERVED system claim.

## Questions for the human (from the agent)
- Confirm that an exact-ID lookup follows the Q-R1 rule.
- Decide whether to bump the synthesis prompt to `answer-synthesis-v2`, with one line saying not to claim certainty for LOW identities. The verifier enforces the rule already.

## Notes
- Metals does not yet know the bedrockruntime dependency, so its compile reports storage errors; it needs an `import-build`. sbt compiles fine.
- Guard refusals: command-too-long, a secret-read false positive, opaque-command-head. The Edit and Write tools were used instead, with no retried variants.
