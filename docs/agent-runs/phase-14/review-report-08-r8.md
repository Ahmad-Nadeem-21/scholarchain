# Review report 08: code-reviewer, 14-R8 (14-S4: composition-problem logging; model-version token, D-17)

The orchestrator archived this from the reviewer's final report on 2026-11-11. It is condensed.

**Verdict: APPROVE.** Critical 0, major 0, minor 1, nit 4.

## Focus answers
1. **Log safety.**
   - The composition problems come from:
     - `LedgerLayout` and `RuntimeKeys` (names);
     - the limits (numbers and keys);
     - `EmbeddingModelIdentity.fromSettings`, which echoes at most 40 characters, with control characters shown as `?` (`ModelCall.scala:86-94`);
     - `PromptLibrary` (file names, IDs, hashes);
     - the fixed texts from the planner and synthesis `create`;
     - `PinnedQueryEmbedder` and `PortRefresher`.
   - **None of them takes the auth secret, an API key, a header, the question text, the Neptune endpoint or a role ARN.**
   - Masking is defence in depth: `AwsWiring.assemble` already checks the ledger and the buckets first (`:282-289`).
2. **The version token is deterministic** and used once, for the shared planner and synthesis port (`AwsWiring.scala:142-145`, `:362-363`).
   - So the plan, the answer, the stage audits and the explain route all carry the same token.
   - `StageAudit.modelId` keeps the raw ID (`RetryPolicy.scala:197`), and Bedrock still receives the unchanged ID (`BedrockLlmPort.scala:161`).
   - The example JSONs pin `"v1"` from the test fakes, so they don't change.
   - Nothing in rag, storage or `tests/**` expects modelVersion to equal modelId in production.
3. **The embedder claim is verified:**
   - `models.embedding_model_version` is required (`Config.scala:1138`) and validated (`ModelCall.scala:141-143`);
   - the deployed value is `"v2"` (`stack/variables.tf:182`).
4. **The tests have teeth.**
   - The real-ID test (`WiringSpec.scala:528-560`) would fail without the fix.
   - The stderr assertion (`:513`) would fail without the `Main` change.
   - The only new main import is core's `IdSyntax`.

## Findings (backlog, service-engineer)
- **minor:** masking is tested only by calling `Main.redacted` directly (`WiringSpec.scala:562-566`). Add a `launch` test whose problem carries a configured name, and assert that `<configured>` appears.
- **nits:**
  - only CR, LF and tab are collapsed (`Main.scala:146`). Strip `\p{Cntrl}` and the Unicode separators, and cut at a code-point boundary;
  - the `Main` scaladoc's "never a value" is too strong (`:20-21`);
  - close `composed.resilience` in the new test (`:540-545`);
  - the 64-character token cap rejects inference-profile ARNs (`AwsWiring.scala:220-223`). This fails closed. Document it, or add a `models.synthesis_model_version` key (domain-engineer).
- **Unverified:** that the real-ID test makes no network or credential call in CI. The SDK resolves credentials lazily. The human's `sbt check` confirms it.
