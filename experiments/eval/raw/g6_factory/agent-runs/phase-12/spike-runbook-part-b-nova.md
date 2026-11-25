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

**Before you start:** tell the orchestrator so it keeps the sbt lock free. The command takes the lock itself. If `mkdir` fails, an agent holds the lock: wait, and tell the orchestrator.

**Revision 2026-11-06 (Phase 14). The first command ran 0 tests.** It printed "No tests were executed", gave EXIT=0, and made no AWS call.
- **Cause:** `build.sbt:71` adds `Tests.Argument(ScalaTest, "-l", "scholarchain.RequiresAws", "-oD")` to every project's `Test / testOptions`. ScalaTest runs a test only if it is included by `-n` and **not** excluded by `-l`, so the exclusion always wins. A `-n` after `--` cannot undo it.
- **Fix:** a session-only `set` (no file changes) replaces `crossModuleTests / Test / testOptions` with `-oD` alone. Line 71 is the only `testOptions` setting in `build.sbt` (checked), so nothing else is lost. The `-n` include and the spec's own `SCHOLARCHAIN_BEDROCK_SPIKE=1` gate (`BedrockSpikeLiveSpec.scala:57-58`) stay in place. sbt forks the test JVM, and the forked JVM inherits the environment variables below.
- The same mistake is in `spike-runbook.md:137` and in the scaladoc example at `BedrockSpikeLiveSpec.scala:34`. Both are left as recorded. This file is the corrected command.

**Model and prices (human, 2026-11-06):**
- model: `us.amazon.nova-2-lite-v1:0`;
- price: USD 0.33 input and USD 2.75 output per 1M tokens;
- cap: USD 4.99.

```bash
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  AWS_PROFILE=scholarchain \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=us.amazon.nova-2-lite-v1:0 \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=0.33 \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=2.75 \
  SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99 \
  SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1 \
  SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v1 \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt 'set crossModuleTests / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-oD"))' \
      'crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws'; \
  rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

Check the output before trusting EXIT:
- **Good:** the summary line says `Tests: succeeded N` with N ≥ 1, and `SPIKE` lines are printed.
- **"No tests were executed" again:** the `set` did not apply. Look for a `[info] Defining crossModuleTests / Test / testOptions` line near the top.
- **Tests "canceled":** `SCHOLARCHAIN_BEDROCK_SPIKE` was not exactly `1` in that shell.

`SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1` is required here. It is the switch that keeps the Anthropic-only field out of the request. It is not a retry.

## 3b. Attempt 2 failed before reaching Bedrock: credentials (revision 2026-11-06, Phase 14)

**What attempt 2 showed** (report `tests/target/bedrock-spike/spike-2026-11-07T043108097859300Z.json`):
- All 30 calls, all at stage PLAN, have `"error": "TRANSIENT: SdkClientException: client or network fault"`, with `validationException: false` and no tokens.
- The adapter records only the exception class, never its message (`BedrockLlmPort.scala:254`). So the exact SDK text is not in the report.

**Diagnosis: the SDK could not load credentials from the SSO profile.** The request shape, the model ID, IAM and the Region are all ruled out:
- **Ruled out by the exception type.** A request Bedrock received but rejected arrives as an `AwsServiceException` subclass:
  - request shape (inferenceConfig, additional fields, system format) → `ValidationException`;
  - a wrong model or profile ID → `ValidationException` or `ResourceNotFoundException`;
  - IAM, or model access not enabled → `AccessDeniedException`.
  `SdkClientException` is raised inside the client, so no request reached Bedrock.
- **The latencies point to credentials.** The first call took 473 ms (the provider chain probing) and later calls took 7-19 ms. A real network call to Bedrock cannot finish in 7 ms.
- **The classpath is missing two modules.** `SdkConverseClient` uses the SDK's default provider chain (`SdkConverseClient.scala:45-49`, no explicit provider). Your `scholarchain` profile is an SSO profile with an `sso-session` block. The SDK for Java v2 can resolve such a profile only when the `software.amazon.awssdk:sso` and `ssooidc` modules are on the classpath. Neither is in `build.sbt`, and neither has ever been resolved into the local coursier cache. Without them, the profile provider fails and the chain throws `SdkClientException`.
- **Why Part A worked:** it used the AWS CLI, which handles SSO itself. No repository code has ever authenticated through SSO.
- **Not affected:** the deployed code on ECS uses the task-role container credentials, which come before the profile in the chain.

**Minimal fix for the spike: no code change and no new dependency.** For this one run, hand the SDK the CLI's temporary SSO credentials through the environment provider, which is first in the chain. They are never printed or written to a file, and they are unset afterwards. The cost settings are the same as in section 3. Each run has its own call counter.

```bash
aws sso login --profile scholarchain
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=us.amazon.nova-2-lite-v1:0 \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=0.33 \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=2.75 \
  SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99 \
  SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1 \
  SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v1 \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt 'set crossModuleTests / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-oD"))' \
      'crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws'; \
  rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; \
  rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

- `aws configure export-credentials` needs AWS CLI v2.9 or later. The braces run in your current shell, so `AWS_PROFILE` stays unset afterwards. Run `export AWS_PROFILE=scholarchain` again if you need it.
- The report's `credentialSource` will now read `default provider chain`. That is expected.
- **If attempt 3 fails again with `SdkClientException`:** the cause is network or proxy, not credentials. Check `aws bedrock-runtime converse` in the same shell, outside sbt.
- **Any other live spec run on your laptop** (the storage `SCHOLARCHAIN_LIVE_*` specs) needs the same credential export.

**Optional follow-ups (backlog; not needed for the spike):**
- **storage-engineer, `BedrockLlmPort.scala:254`.** Classify a credential-loading `SdkClientException` as `Permanent`, so it is not retried (20 of the 30 calls here were retries), and record its cause class chain (never the message). The next failure would then name its own cause.
- **build-engineer plus dependency-updater (new dependency, needs approval).** `sso` and `ssooidc` in Test scope only, if you want laptop live specs to read SSO profiles directly.

## 3c. Attempt 4: forced-tool structured output (revision 2026-11-07, Phase 14 D-03)

**What changed since attempt 3:** attempt 3 failed with every planner reply rejected as `NOT_JSON`. Three changes followed:
- `BedrockLlmPort` now sends one forced tool per stage (14-M1 and 14-M2);
- the prompts are now `query-planner-v2` and `answer-synthesis-v4`, using tools `submit_query_plan` and `submit_answer_synthesis` (14-M3);
- the strict parser is unchanged.

The spike runs the real rag pipeline, so it uses the forced tools without any new variable. The command is §3b's, with one change: `SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v2`, so the report is labelled distinctly.

```bash
aws sso login --profile scholarchain
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=us.amazon.nova-2-lite-v1:0 \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=0.33 \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=2.75 \
  SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99 \
  SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1 \
  SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v2 \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt 'set crossModuleTests / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-oD"))' \
      'crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws'; \
  rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; \
  rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

What to look for:
- **Success:** PLAN `schemaValid` is well above 0, the SYNTHESIZE stage is reached, and the questions are answered or abstain with a real reason (not `PLANNER_OUTPUT_REJECTED`).
- **The first call of each stage may be slower.** Bedrock may compile the tool grammar on first use, so allow up to about 90 s. If those calls time out (`TRANSIENT: the call timed out`), report it. The stage timeout comes from `runtime.stage_timeout_ms`.
- **`validationException` true, or a `Permanent` "ValidationException":** if it names `minimum` or `maxLength`, the pre-approved fix applies (D-03 item 1). rag changes only `StructuredOutputs.apiSchemaText`. Send the `SPIKE` lines.
- **`NOT_JSON` on most calls again:** the model ignored the forced tool (empty text). Send the report path.
- **Other rejection codes** (`SCHEMA_VIOLATION`, `OPERATION_NOT_ALLOWED`, ...) mean the JSON arrived and its content failed validation. That is a prompt or model finding for rag-engineer.

## 3d. Attempt 5: diagnostics and 60 calls (revision 2026-11-07, Phase 14 D-05)

**What attempt 4 showed:** PLAN `schemaValid` was 12/30. All 18 invalid replies were `SCHEMA_VIOLATION`, and the field could not be named. The run stopped at 30 calls after 12 of 15 questions.

**What changed (14-H1, harness only):**
- the report is now `bedrock-spike-report-v2`;
- each call records `violations` (schema path and rule) and `plannerCodes` (the planner's fixed rejection codes);
- each question records `diagnostics` (counts by `path:keyword` and by code);
- `HardMaxCalls` is 60 (D-05 item 2), and the USD 4.99 cap still applies.

The prompts and the adapter are unchanged since attempt 4. The command is §3c's, with `SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v3` and `SCHOLARCHAIN_SPIKE_MAX_CALLS=60`. The 60 is the default, and setting it makes the intent explicit.

```bash
aws sso login --profile scholarchain
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=us.amazon.nova-2-lite-v1:0 \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=0.33 \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=2.75 \
  SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99 \
  SCHOLARCHAIN_SPIKE_MAX_CALLS=60 \
  SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1 \
  SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v3 \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt 'set crossModuleTests / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-oD"))' \
      'crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws'; \
  rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; \
  rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

- **Expected cost:** about USD 0.05 to 0.15. Attempt 4 cost USD 0.043 for 30 calls, and synthesis calls are larger.
- **Send back:** the `SPIKE` lines, `EXIT` and the report path. The orchestrator reads `diagnostics` and `violations` from the report.

## 3e. Attempt 6: schema copy, query-planner-v3, backoff (revision 2026-11-09, Phase 14 D-06)

**What changed since attempt 5:**
- **14-F1:** the API schema copy drops the limit keywords and types the null enums, and the prompt is now `query-planner-v3`.
- **14-H2:** report `bedrock-spike-report-v3`, which adds `planErrors` (validator path and code), `typesReturned`, and per-question `planInvalidByPathCode` and `typeReturnedByPath`.
- **14-B1:** after a 429 the next call waits 0.5 to 8 s, at most 10 s per call. This adds wall-clock time only.

The command is §3d's with one change: `SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v4`.

```bash
aws sso login --profile scholarchain
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=us.amazon.nova-2-lite-v1:0 \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=0.33 \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=2.75 \
  SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99 \
  SCHOLARCHAIN_SPIKE_MAX_CALLS=60 \
  SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1 \
  SCHOLARCHAIN_SPIKE_MODEL_VERSION=spike-nova-v4 \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt 'set crossModuleTests / Test / testOptions := Seq(Tests.Argument(TestFrameworks.ScalaTest, "-oD"))' \
      'crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws'; \
  rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; \
  rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

- **Expected cost:** about USD 0.05 to 0.20. Synthesis calls are larger, and this is the first time they may run.
- **What to look for:** D01 and TF01 (the S10 question shape) reaching SYNTHESIZE.
- **The D-06 contingency applies otherwise:** proceed to review, gate and deploy. S10 then verifies the deterministic path.
- **Send back:** the `SPIKE` lines, `EXIT` and the report path.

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
