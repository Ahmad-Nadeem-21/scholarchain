# Test report 04: test-engineer, T-D5 (D-C5 residual, the failing write identified)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** COMPLETE (diagnostic only). The D-C5 KNOWN DEFECT test is still red and untouched.
- **Files:**
  - **Created:** `tests/adversarial/.../ServicesRetentionDiagnosticSpec.scala`, with the test "D-C5 residual: the failing write is identified".
  - **Modified, additive only:** `tests/integration/.../support/ServicesRig.scala`. The rig's fault stores now record refused writes, with the attempted and the existing contents.
- **Results:**
  - `crossModuleTests/testOnly ...ServicesRetentionDiagnosticSpec`: 1 passed, 0 failed.
  - scalafmtCheck: success. 0 CR bytes.
- **Guard refusal (not retried):** a python heredoc edit was refused as `secret-read`, because its text contained "b.key". The agent used the Edit tool instead.

## Findings (pinned by the diagnostic test)

The second incarnation (the variant body after expiry) has exactly two refused writes:

1. **The DynamoDB session create** meets the expired item. This is benign: the item is reclaimed as designed.
2. **The S3 evidence-bundle object** `reports/env=dev/evidence-bundles/evb_v1_<hash>.json`, written with put-if-absent, fails with `ConflictingContent`. **This is the cause.** Services maps it to 409 IDEMPOTENCY_CONFLICT (`QueryService.fromStorage:188`).

The evidence-bundle table item is never reached, because the S3 object is written first.

Comparing the bundles of the two incarnations:
- **They differ in exactly one field:** `/semanticContext[0]/score`, 1.0068784093879461 against 0.75772995801961. The variant question embeds differently.
- **Everything else is identical:** the bundleId, the queryId (the session ID), the graph evidence texts, the evidence IDs and their hashes.
- **The evidence IDs** are the same for both bodies, `["ev:v1:e4dd5747…", "ev:v1:7589bfc2…"]`.

**Mechanism.** `BundleId.of(queryId = session ID, evidence IDs)` carries no incarnation or generation, so two incarnations with the same evidence but different scores collide. This matches the `EvidenceBundle.scala:265-285` doc.

## Note

The diagnostic test asserts the current defective behaviour. Once D-C5 is fixed it goes red, and test-engineer must delete or invert it. That is not a regression.
