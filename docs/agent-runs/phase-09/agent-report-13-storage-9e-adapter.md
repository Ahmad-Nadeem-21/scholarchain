# Agent report 13: storage-engineer, step 9e part 1 (Bedrock adapter, AWS call plan)

Archived by the orchestrator from the agent's final report (2026-10-31). Condensed; the AWS call plan is kept in full substance. No AWS call, credential read or network was used.

**STATUS:** COMPLETE for the adapter. The `AwsSdkConfinementContractSpec` re-run could not complete because rag did not compile at that moment: `ResearcherResolver.scala:514`, "value ++ is not a member of ujson.Obj", an in-flight R-B edit by the parallel rag-engineer. It is to be re-run.

## Files (sha256, LF, 0 CR)
- `modules/storage/src/main/scala/scholarchain/storage/modelcall/BedrockLlmPort.scala` 4a2f2c2659bfcc699c8dbd46fa4e17f817f5a1f2ce6d90728d6cef1db18881be
- `modules/storage/src/main/scala/scholarchain/storage/modelcall/SdkConverseClient.scala` e1de24595c4adcb6eb8f6760ca4f1855e712fd755290ef78ea804ac72682fd1b
- `modules/storage/src/test/scala/scholarchain/storage/modelcall/BedrockLlmPortSpec.scala` ee44909a9e08311f56192b9273afdd2d0b157bbb0eba9b220c74061e415044ee

## API
- `ConverseClient` is a trait with one method, `converse`. It is the stub seam.
- `SdkConverseClient.fromConfig(aws: AwsSettings, bounds: RuntimeBounds)`:
  - Region from `aws.region`, timeout from `runtime.stage_timeout_ms`;
  - default credential provider chain, resolved lazily;
  - one SDK attempt per call (`doNotRetry`), so a harness call counter sees every wire call;
  - has `close()`.
- `BedrockLlmPort.fromConfig(settings: ModelSettings, client, limits, modelVersion = None, disableThinking = true)` implements `LlmPort`. The model ID comes from `models.synthesis_model_id`.
- Request: system block, one user message, explicit `maxTokens` and temperature. By default it sends `{"thinking":{"type":"disabled"}}`, so billed thinking tokens cannot truncate the JSON output.
- Response:
  - text blocks are joined; reasoning blocks are never read;
  - `max_tokens` sets `truncated`;
  - any other unknown stop reason is `Permanent`;
  - usage maps to `TokenUsage`, or `None` when absent.
- Errors are returned as values:
  - Transient: throttling, 5xx, timeouts, network, `ServiceQuotaExceeded`;
  - Permanent: validation, access denied, not found, other 4xx;
  - InvalidInput: a request over the limits, with no call made.
- Messages carry only the class name, status and error code. They contain no SDK message, prompt or answer text, and nothing is logged; a source scan enforces both.

## Results
- `storage/test`: 1066 passed, 0 failed (1046 plus 20 new). `storage/scalafmtCheck` and `storage/Test/scalafmtCheck` pass.
- Confinement spec: not run (the rag compile error above). Substitute check: a grep for `software.amazon.awssdk` finds it only in storage's own files.
- One guard refusal (`opaque-command-head` on a `$(...)` inside a loop). Not retried as a variant.

## AWS call plan (for the human's approval)
1. **Model.**
   - Proposed: Claude Haiku 5.5 through the US geographic inference profile `us.anthropic.claude-haiku-5-5`, called from `us-east-1`. It is set in `models.synthesis_model_id` (`SCHOLARCHAIN_SYNTHESIS_MODEL_ID`).
   - In `us-east-1` the model is supported for geo and global routing, not In-Region, so a profile ID is required.
   - The US profile routes to us-east-1, us-east-2 and us-west-2.
   - Alternatives: `global.anthropic.claude-haiku-5-5`, which can route worldwide; or a fallback to `us.anthropic.claude-sonnet-5-5`, which costs more.
   - Cited sources: docs.aws.amazon.com/bedrock/latest/userguide/ pages `model-card-anthropic-claude-haiku-5-5.html`, `model-card-anthropic-claude-sonnet-5-5.html`, `conversation-inference.html` and `claude-messages-adaptive-thinking.html`.
2. **IAM.**
   - Only `bedrock:InvokeModel`, on two resources:
     - the profile ARN `arn:aws:bedrock:us-east-1:<ACCOUNT_ID>:inference-profile/us.anthropic.claude-haiku-5-5`;
     - the foundation-model ARNs in us-east-1, us-east-2 and us-west-2, with the condition `bedrock:InferenceProfileArn` equal to the profile ARN.
   - Verify the destination Regions with `GetInferenceProfile` first (`geographic-cross-region-inference.html`).
   - SCPs must allow the three Regions.
   - This is a security change (escalation rule 3).
3. **Maximum calls: 30**, enforced as a hard counter in the harness. That is about 15 planner calls plus about 15 synthesis calls, and it includes every retry.
4. **Cost.**
   - The agent could not retrieve prices; the rates are to come from https://aws.amazon.com/bedrock/pricing/.
   - Budget at the maximum: 405k input and 45k output tokens.
   - Formula: USD = 0.405 × (input rate per 1M) + 0.045 × (output rate per 1M). At an illustrative USD 5 / USD 25 per 1M this is USD 3.15. These are not verified prices.
   - Harness stop rule, applied before each call:
     - worst case = ceil(chars / 2) × input rate + maxOutputTokens × output rate;
     - refuse the call if spent + worst would exceed USD 5;
     - after the call, add the real cost from usage, or the worst case when usage is absent.
5. **Credentials** (the human supplies them).
   - A least-privilege profile or role with only the IAM above.
   - Environment variable names only: `AWS_PROFILE` or the role chain, `SCHOLARCHAIN_AWS_REGION`, `SCHOLARCHAIN_SYNTHESIS_MODEL_ID`, optionally `SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS`, plus other required core config, plus an opt-in flag for the harness.
6. **Console steps before any call** (human).
   - Submit the Anthropic first-time-use form (`model-access.html`).
   - Accept the Marketplace agreement for Claude Haiku 5.5 (product ID `prod-6cyn7tgqazjhu`).
   - Confirm the Region and profile are enabled, and check the on-demand token and request quotas.

## Risks
- Whether Converse on Haiku 5.5 accepts the disabled-thinking field is not proven. If the first call returns `ValidationException`, re-run once with `disableThinking = false`.
- No price is verified.

## Backlog
- An optional cost-accumulator helper in storage.
- An optional `synthesis_model_version` key (domain-engineer).
- The invoke role in Terraform (infra-engineer, with human approval).
