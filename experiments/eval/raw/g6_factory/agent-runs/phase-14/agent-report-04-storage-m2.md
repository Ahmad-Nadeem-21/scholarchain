# Agent report 04: storage-engineer, 14-M2 (forced-tool Converse; credential failures permanent)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE. The full `sbt check` was not run, per the phase rule.

## Changes (`modules/storage/.../modelcall/`)
- **`BedrockLlmPort.scala`, request side.** With `structuredOutput` set, the request gets one `ToolSpecification` (name, description, `ToolInputSchema.fromJson`) and `toolChoice = ToolChoice.fromTool(SpecificToolChoice(name))`. Without a spec the request is unchanged. The `thinking` field is still sent to Anthropic only.
- **`BedrockLlmPort.scala`, response side, with a spec:**
  - `tool_use`, `end_turn` and `stop_sequence` are normal finishes; `max_tokens` is truncated;
  - `text` is the compact JSON of the single toolUse block named `spec.toolName`;
  - `text` is empty when there are zero blocks, two blocks, a wrongly named block, or a number with no JSON form;
  - text blocks are ignored.
- **Without a spec:** a `tool_use` stop is still `Permanent`, and the text path is unchanged.
- **New `DocumentJson.scala`:** converts between JSON text and the SDK `Document`. Numbers keep their exact text as BigDecimal, key order is kept, and strings are escaped properly.
- **New `CredentialFailure.scala`:** an `SdkClientException` whose cause chain (up to 8 deep) shows a credential-resolution failure becomes `Permanent`, with the text "credentials could not be resolved (permanent, not retried); cause classes: A <- B".
  - The text holds simple class names only (ASCII, at most 200 characters) and never a message.
  - Detection is based on the message, because the SDK has no distinct exception class for this. A class under `software.amazon.awssdk.services.sso` also counts.
  - `TitanTextEmbedder` reuses `mapFailure`, so it is covered too.
  - Other `SdkClientException`s stay `Transient`.

## Tests
- New `BedrockStructuredOutputSpec.scala`, 11 tests:
  - the forced tool is present exactly when a spec is set;
  - no `thinking` field for Nova;
  - the stop reasons;
  - the empty-text cases;
  - text blocks ignored;
  - the no-spec path unchanged;
  - the Document round-trip (2^53+1, decimals, unicode, escapes, key order);
  - credential failures `Permanent` without any message text, including Titan;
  - other client faults stay `Transient`.
- `storage/test`: 1472 passed, 0 failed. Storage `scalafmtCheck` (main and test) passes.
- `rag`, `services` and `crossModuleTests` all pass `Test/compile`.
- `crossModuleTests/testOnly scholarchain.tests.contracts.*` (D-10): 226 passed, 0 failed. No test-engineer test pins the changed texts.

## Risks (from the agent)
- Credential detection depends on SDK message wording.
- The serializer relies on the SDK keeping wire order in Document maps.
- Nova toolUse responses have not been exercised live yet. Spike attempt 4 will exercise them.

**Orchestrator notes.**
- The report's "rag needs no change" is wrong. rag must set the spec on its requests, which is work order M3, now dispatched.
- `git status` under `modules/storage` shows exactly these four files, and the sbt lock was released.
