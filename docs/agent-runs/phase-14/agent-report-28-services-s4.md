# Agent report 28: service-engineer, 14-S4 (log composition problems; model-version token, D-17)

The orchestrator archived this from the agent's final report on 2026-11-11. It is condensed.

**STATUS:** COMPLETE. The full `sbt check` was not run, so **the marker is stale** (three services files changed).

## Changes (`modules/services/**`)
- **`Main.scala`:** the ServiceComposition branch keeps the count line and exit 2, and now prints each problem through the new `Main.redacted(problem, configured)`.
  - It masks the configured curated bucket, the artifact bucket and the DynamoDB table prefix as `<configured>`.
  - It collapses CR, LF and tab, and caps the text at 300 characters.
  - The problem texts are fixed strings or names; no secrets.
- **`wiring/AwsWiring.scala`:** `AwsWiring.modelVersionToken(modelId)` replaces characters outside `[A-Za-z0-9._-]` with `-`. The result must pass `IdSyntax.isVersionToken`; otherwise the fixed problem text is "models.synthesis_model_id cannot be turned into a model version token".
  - `AwsAdapterFactories.llm` passes `modelVersion = Some(token)`. The ID sent to Bedrock is unchanged: `us.amazon.nova-2-lite-v1:0` gives the version `us.amazon.nova-2-lite-v1-0`.
- **Embedder audit: no change needed.** Its version comes from `embedding_model_version`, which is validated as a token, and only the planner and synthesis agents check the LLM version.

## Tests (`WiringSpec.scala`)
- **The existing composition-failure test** now also asserts that the problem text appears on stderr, and that `NeptuneHost` and `SecretArn` do not. It fails without the `Main` change.
- **New tests:**
  - `redacted`: masking, line collapse and the cap;
  - the token derivation, with a leading `:`, an empty ID and a 65-character ID all refused;
  - a production-factory port with the **real** Nova ID composes through `ServiceComposition.build`, while a port whose version is the raw ID reproduces the failure.
  
  The embedder side of that test uses the test double, not the real Titan ID.

## Results
- **Final runs:**
  - `services/test`: **186 passed, 0 failed**;
  - services `scalafmtCheck` (main and test): passes;
  - contracts, `ForcedToolPipelineSpec` and `BenchmarkPart2Spec`: **282 passed, 0 failed**.
- **Earlier runs:**
  - a first pass hit the known QuerySpec flake (183/1); QuerySpec alone then passed 14/14;
  - a draft broke two boundary contracts, an unlisted storage import and AWS SDK types in a test. Both were removed.

## Risks
- Earlier provenance that used the raw ID as the version would differ. None exists, because every earlier api run failed at composition.
- Two IDs that differ only in unsafe characters map to the same token. `modelId` is recorded separately.
