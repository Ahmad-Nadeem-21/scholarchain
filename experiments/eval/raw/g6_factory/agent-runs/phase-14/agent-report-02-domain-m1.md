# Agent report 02: domain-engineer, 14-M1 (structured-output field on `LlmRequest`)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed.

**STATUS:** COMPLETE on the core gate. The full `sbt check` was not run, per the phase rule.

## Change (`modules/core/.../modelcall/ModelCall.scala`, `ModelCallFakes.scala`)
- New `StructuredOutputSpec private (toolName, description, schemaJson)`, built with `StructuredOutputSpec.of(toolName, description, schemaJson, limits)`.
- It checks:
  - the tool name matches `^[A-Za-z][A-Za-z0-9_-]{0,63}$`;
  - the description is non-blank and at most 1000 characters (`MaxDescriptionChars`);
  - the schema is non-empty, at most `limits.maxPromptChars` long, and parses as a JSON **object** (ujson).
- Its error texts are fixed and never echo the schema or the name.
- `LlmRequest` gets a fifth field, `structuredOutput: Option[StructuredOutputSpec] = None`.
  - The 5-argument `LlmRequest.of` is unchanged and means "no structured output".
  - A new 6-argument overload takes the spec, re-checks it against the limits, and rejects `null`.
- Scaladoc for `LlmResponse` and `LlmPort`:
  - with a spec, `text` is the tool input as JSON text, and it is empty when there is no matching tool call;
  - the caller parses strictly;
  - an adapter that cannot force the tool returns `Permanent`.
- The fake `DeterministicLlm.structuredOutputs` records the spec of each request.
- No config key, environment variable, schema version or wire format changed.

## Tests
- `core/test`: 502 passed, 0 failed, including 8 new tests in `StructuredOutputSpec.scala`.
- `crossModuleTests/testOnly scholarchain.tests.contracts.*` (D-10): 226 passed, 0 failed, in about 15 minutes.
- Core `scalafmtCheck` (main and test) passes.
- `rag`, `services`, `storage` and `crossModuleTests` all pass `Test/compile` with no change to those modules.

## Notes
- The schema size bound reuses `maxPromptChars`. The two schemas are 4,080 bytes (planner) and 6,225 bytes (synthesis), checked by the orchestrator. M3 confirms they fit the deployed limit.
- An agent ran `core/scalafmtAll`, and the PostToolUse hook also formats files.

**Orchestrator check:** `git status` under `modules/` shows only these three core files. The sbt lock was released.
