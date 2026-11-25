# Agent report 15: rag-engineer, repair R-C (D1, D2)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed.

**STATUS:** BLOCKED-ON test-engineer. D1 and D2 are fixed; one test-side expectation is believed to be wrong and was not edited.

## Files (sha256, LF)
- modified `modules/rag/src/main/scala/scholarchain/rag/resolve/ResearcherResolver.scala` 2bab4156949e55f56dd8c66c58cc5923e61d7dae383d6f0855419061c185f983
- modified `modules/rag/src/main/scala/scholarchain/rag/evidence/EvidenceBuilderAgent.scala` 00e0ad56e372b00599a6fb62b7d59c763d0f781172b6aba73776c4d13447aa5d
- modified `modules/rag/src/main/scala/scholarchain/rag/verify/MetricGuard.scala` 56e05aab02940d62ae2c01a31b26ac09029b2e248860d51a22100284879995d9
- modified test `modules/rag/src/test/scala/scholarchain/rag/DecidedRulesSpec.scala` 3d713244864facf4bd0ddbedd020b867743936429cc3e783577c633c5907f118

## Changes
**D1.**
- There is now one predicate, `isLowConfidenceSingleMention(identityStatus, mentionCount, Option[ResolutionSummary])`. It is true only when all of these hold:
  - the identity status is NO_CANDIDATE or REJECTED_ONLY;
  - the mention count is exactly 1;
  - every mention status equals the identity status;
  - every outcome is UNRESOLVED (`SparkUnlinkedOutcome`).
- The exact-ID path (`byId`) uses the same predicate. Its `ResearcherView` carries no mention facts, so it checks the identity status and mentionCount == 1 only.

**D2.** `EvidenceChecks.isZeroPublicationsItem` is now the single check. It requires:
- a graphRunId equal to the provenance run;
- a `\d{1,4}-\d{1,4}` window;
- P = 0.

`MetricGuard.isZeroPublications` delegates to it.

## Spark contract cited (modules/spark/src/main/scala/scholarchain/spark/pipeline/Identity.scala)
- **Mention `resolutionStatus` (lines 168-175):**
  - LINKED if the cluster size is above 1;
  - otherwise CONFLICT_CANDIDATE, UNRESOLVED_CANDIDATE, REJECTED_ONLY or NO_CANDIDATE, from the decisions.
- **`matchOutcome` (line 176):** ACCEPTED if the cluster size is above 1, otherwise UNRESOLVED. REJECTED is never written.
- **Researcher `identityStatus` (lines 412-414):**
  - LINKED_WITH_INTERNAL_DISAGREEMENT, or LINKED, for clusters;
  - for a singleton, its own mention status.
- **Accepted tuples:**
  - (NO_CANDIDATE, NO_CANDIDATE, UNRESOLVED, 1);
  - (REJECTED_ONLY, REJECTED_ONLY, UNRESOLVED, 1).

## Results
- `rag/test`: 535 passed, 0 failed. The sbt exit code was not captured (the output was piped to tail); the output shows `[success]`.
- `rag/scalafmtCheck` and `rag/Test/scalafmtCheck` both report `[success]`.
- Five cross-module suites: 241 run, 240 passed, 1 failed. All 11 D1 failures and the D2 failure now pass.
- Remaining failure: ExecutorBackedResolverSpec, "over every name in the graph, Resolved happens only for one LINKED or one single-mention researcher". The message is `Rex Rooke: resolved=true` (line 290).
- **Agent's claim:** `expectedResolved` (lines 264-272) omits Rex Rooke, who per `Phase9Graph.scala` line 69 and line 104 is also a lone REJECTED_ONLY single-mention researcher. Under D-03 item 3 that identity resolves Low.

## Risk
A NO_CANDIDATE or REJECTED_ONLY row with a mention count other than 1 is now IdentityUncertain. Spark does not produce such rows.
