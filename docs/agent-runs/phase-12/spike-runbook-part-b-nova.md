# Spike Part B, Nova Lite variant (for the human)

Assembled by the orchestrator, 2026-11-04 (D-04). This replaces Part B of `spike-runbook.md` while Claude Haiku access is denied. Everything else in that runbook still applies: the cap logic, the expected output, the failure table and what to send back. No agent has made an AWS call.

## Why no code change is needed
- The harness takes the model ID from `SCHOLARCHAIN_SYNTHESIS_MODEL_ID` and the prices from environment variables.
- `BedrockLlmPort` sends Anthropic's `thinking` field only when `disableThinking` is true (`modules/storage/src/main/scala/scholarchain/storage/modelcall/BedrockLlmPort.scala:163-167`).
- The harness sets `disableThinking = false` when `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1` (`tests/integration/scholarchain/tests/support/BedrockSpike.scala:117`). So Nova receives a plain Converse request: system block, one user message, `maxTokens` and temperature.
- The prompts are unchanged. Prompt adjustments, if any, come from the results.

## 1. Pick the model ID (check which one the playground used)

Source: the Bedrock model cards, read 2026-11-04.

| Option | Model ID to set | In-Region in us-east-1 | Lifecycle | Notes |
|---|---|---|---|---|
| **Nova 2 Lite (recommended)** | `us.amazon.nova-2-lite-v1:0` (US geo profile; routes to us-east-1, us-east-2, us-west-2) | no, profile required | Active, EOL N/A | reasoning is off by default; 1M context, 64K output |
| Nova Lite (v1) | `amazon.nova-lite-v1:0` | yes | Active, "EOL no sooner than Dec 05, 2025" (already past) | 300K context, 10K output |

URLs:
- https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-amazon-nova-2-lite.html
- https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-amazon-nova-lite.html

Your `scholarchain` admin profile covers the profile and the foundation-model ARNs, so the step 6 least-privilege policy does not apply here (D-03 item 1 deviation).

## 2. Prices

Read the on-demand input and output prices (USD per million tokens) for the model you picked from https://aws.amazon.com/bedrock/pricing/. They are not verified here. Nova Lite prices are a small fraction of Haiku's, so the 4.99 cap will not be close. The harness still enforces it.

## 3. The command (Git Bash, repository root)

**Before you start:** tell the orchestrator. It keeps the sbt lock free (A5 is running and uses sbt). The command below takes the lock itself; if `mkdir` fails, an agent holds it, so wait and tell the orchestrator.

```bash
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  AWS_PROFILE=scholarchain \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=<model ID from section 1> \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=<input price per 1M tokens> \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=<output price per 1M tokens> \
  SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99 \
  SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1 \
  SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v1 \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt "crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws"; \
  rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

`SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1` is required here. It is the switch that keeps the Anthropic-only field out of the request. It is not a retry.

## 4. Expected output and what it means for Nova

The printed lines are the same as in `spike-runbook.md` section 4. Specific to Nova:
- **`validationException` on every call:** the request shape was rejected (for example, a temperature or `maxTokens` above the model's limit). Send the `SPIKE` lines. The report holds the error codes and no prompt text.
- **`AccessDeniedException`:** model access for the chosen Nova model is not enabled on the account, or the profile ID is wrong for the Region.
- **A low `schemaValid` rate** is a finding about the prompts and the model, not a failure. rag-engineer reads the report and proposes prompt changes.
- `tokenConversion.observedCharsPerToken` will differ from Haiku's, so the 96,000-character synthesis budget is re-checked against it.

## 5. Send back

- The printed `SPIKE` lines and `EXIT`.
- The model ID you used.
- The local report path (`tests/target/bedrock-spike/spike-<time>.json`, uncommitted).
