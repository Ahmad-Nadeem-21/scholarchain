# Phase 9 step 9e: Bedrock spike runbook (for the human)

Assembled by the orchestrator, 2026-10-31 (D-04). Sources:
- `agent-report-13-storage-9e-adapter.md` (the adapter and the AWS call plan);
- `test-report-03-t3.md` (the harness);
- the harness source, `tests/integration/scholarchain/tests/support/BedrockSpike.scala` and `tests/integration/scholarchain/tests/integration/BedrockSpikeLiveSpec.scala`.

No agent has made an AWS call. The human runs everything below, in the foreground, with the human's own profile. Prices and the model choice are unverified until the human checks them.

## 0. What it does

**Inputs.** It runs the 15-question spike set (R01, B01, M01, D01, P01, P02, C01, CM01, T01, TF01, IF01, S01, A01, U01, I01) through the real rag pipeline over the in-memory test fixture. Only the LLM is real (Bedrock Converse, via storage's `BedrockLlmPort`):
- the planner runs on all 15 questions;
- synthesis runs only on the questions that plan and reach evidence.

**Limits.** There is a hard counter of 30 calls, retries included. A USD 5 cost cap is checked before each call:

```
worst = ceil(chars / 2) × input rate + maxOutputTokens × output rate
```

The call is refused if spent + worst would exceed the cap. After each call the real cost from usage is added, or the worst case when usage is missing.

**When it does nothing.**
- It is cancelled (skipped, no client built) unless `SCHOLARCHAIN_BEDROCK_SPIKE=1` is set.
- It fails before any call if a price, the model ID or the Region is missing, or if a cap is above its maximum.
- `sbt check` never runs it, because of the tag `scholarchain.RequiresAws`.

## 1. Console and account steps (before any call)

1. **Pick the account and Region.** The proposal is `us-east-1`, with the US geographic inference profile `us.anthropic.claude-haiku-5-5`. Haiku 5.5 is not served In-Region in us-east-1, so the profile ID is required. The profile routes to us-east-1, us-east-2 and us-west-2.
   - Alternatives: `global.anthropic.claude-haiku-5-5` (worldwide routing), or the fallback `us.anthropic.claude-sonnet-5-5` (higher cost).
2. **Model access** (Bedrock console, Model access), per https://docs.aws.amazon.com/bedrock/latest/userguide/model-access.html:
   - submit the Anthropic first-time-use (use-case) form once per account;
   - accept the AWS Marketplace agreement for Claude Haiku 5.5 (product ID `prod-6cyn7tgqazjhu`, from the model card). Charges appear under the model provider in Cost Explorer.
3. **Check that the inference profile exists** in us-east-1 and which Regions it routes to. In the Bedrock console, see Cross-region inference, or `aws bedrock get-inference-profile --inference-profile-identifier us.anthropic.claude-haiku-5-5 --region us-east-1` (a read-only call that you run yourself).
4. **Quotas** (Service Quotas console, Amazon Bedrock): check the on-demand tokens per minute and requests per minute for Haiku 5.5 cross-Region inference. The spike makes at most 30 calls, sequentially.
5. **Prices.** Read the Haiku 5.5 on-demand input and output prices (USD per million tokens) from https://aws.amazon.com/bedrock/pricing/. They go into the two price variables below. The spike budget at the maximum is 405k input and 45k output tokens:

   ```
   worst-case USD = 0.405 × input rate + 0.045 × output rate
   ```

   It must be at most 5. The harness enforces the cap anyway.
6. **Least-privilege profile.** You create it yourself, outside agent sessions (Phase 1 human decision 6). It needs exactly `bedrock:InvokeModel`. Replace `<ACCOUNT_ID>`, and confirm the Regions from step 3. Policy source: https://docs.aws.amazon.com/bedrock/latest/userguide/geographic-cross-region-inference.html.

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Sid": "InvokeViaUsProfile",
         "Effect": "Allow",
         "Action": "bedrock:InvokeModel",
         "Resource": "arn:aws:bedrock:us-east-1:<ACCOUNT_ID>:inference-profile/us.anthropic.claude-haiku-5-5"
       },
       {
         "Sid": "FoundationModelThroughProfileOnly",
         "Effect": "Allow",
         "Action": "bedrock:InvokeModel",
         "Resource": [
           "arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-haiku-5-5",
           "arn:aws:bedrock:us-east-2::foundation-model/anthropic.claude-haiku-5-5",
           "arn:aws:bedrock:us-west-2::foundation-model/anthropic.claude-haiku-5-5"
         ],
         "Condition": {
           "StringEquals": {
             "bedrock:InferenceProfileArn": "arn:aws:bedrock:us-east-1:<ACCOUNT_ID>:inference-profile/us.anthropic.claude-haiku-5-5"
           }
         }
       }
     ]
   }
   ```

   - Any SCP must allow those three Regions.
   - **Disclosure:** this is a manual IAM action outside Terraform (CLAUDE.md requires Terraform for infrastructure). Record it in `human-gate.md` (escalation rule 8). The Terraform-managed invoke role is a backlog item for infra-engineer.
7. **Optional: a budget alarm.** Set an AWS Budgets alert, for example USD 5, on the account as a second guard.
8. **Sign in to the profile,** for example `aws sso login --profile <profile>` if it is an SSO profile. Then `aws sts get-caller-identity --profile <profile>` should show the intended account.

## 2. Before the run (local)

- Make sure no agent is running sbt, and that `C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock` does not exist.
- The crossModuleTests dependency cache once missed `bedrockruntime`. If compilation fails with `Cannot resolve ... bedrockruntime`, run `sbt crossModuleTests/update` once.

## 3. The command (Git Bash, repository root)

Fill in the angle brackets. Do not commit them anywhere. These are names only, no secrets: the profile supplies the credentials.

```bash
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  AWS_PROFILE=<your least-privilege profile> \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=us.anthropic.claude-haiku-5-5 \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=<input price per 1M tokens> \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=<output price per 1M tokens> \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt "crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws"; \
  rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

Optional variables, all capped by the harness:
- `SCHOLARCHAIN_SPIKE_MAX_COST_USD`: default and maximum 5.
- `SCHOLARCHAIN_SPIKE_MAX_CALLS`: default and maximum 30.
- `SCHOLARCHAIN_SPIKE_MODEL_VERSION`: a version token, default `spike-v1`. The model ID itself is not used as the version token.
- `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1`: only for one re-run, if the first run's calls fail with a ValidationException. See section 5.

## 4. Expected output

The harness prints only counts and IDs, never prompt or answer text:

```
SPIKE question R01: calls so far <n>, spent USD <x.xxxx>
... one line per question (15) ...
SPIKE totals: calls=<n> refused=<n> retries=<n> inputTokens=<n> outputTokens=<n> costUsd=<x.xxxx> p50ms=<n> p95ms=<n> stoppedBy=<none|MAX_CALLS|COST_CAP>
SPIKE PLAN: calls=<n> schemaValid=<v>/<judged> retries=<n>
SPIKE SYNTHESIZE: calls=<n> schemaValid=<v>/<judged> retries=<n>
SPIKE questions: R01=<STATE> B01=<STATE> ...
SPIKE report written to tests/target/bedrock-spike/spike-<time>.json (gitignored; it holds answer text)
```

sbt then reports 1 test succeeded, and the command prints `EXIT=0`.

**Reasonable expectations:**
- calls at most 30;
- costUsd well under 5;
- `stoppedBy=none`.
- R01 and B01 should abstain (`NO_EVIDENCE`, window 2020-2023 not served), and IF01 abstains as not supported (institution filter). So synthesis runs for fewer than 15 questions.
- The planner's schema-valid rate and the synthesis claim outcomes are what the spike measures. Lower than the scripted benchmark is a finding, not a failure.

**Failure modes and their meaning:**

| Output | Meaning |
|---|---|
| "is not set: the Bedrock spike is skipped and makes no AWS call" (test canceled) | `SCHOLARCHAIN_BEDROCK_SPIKE=1` is missing. No call was made. |
| "the Bedrock spike refuses to start: ..." | A price is missing, or a cap is above its maximum. No call was made. |
| "the Bedrock spike could not be set up: ..." | A config key, the Region or the model ID is missing or invalid. No call was made. |
| Every call with error `Permanent` and AccessDenied in the report | Check the IAM policy, the model access and the Marketplace agreement. |
| `validationException` true on the first calls | Possibly the disabled-thinking field. Re-run once with `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1`. Each run has its own counters, so set `SCHOLARCHAIN_SPIKE_MAX_COST_USD` and `SCHOLARCHAIN_SPIKE_MAX_CALLS` to what remains of the USD 5 and 30 calls (the D-02 cap is for the whole spike). |
| `stoppedBy=COST_CAP` or `MAX_CALLS` | The guard worked. The report shows where it stopped. |

## 5. What to send back to the orchestrator

- The printed `SPIKE` lines and `EXIT`.
- The report file path (`tests/target/bedrock-spike/spike-<time>.json`), which stays local and uncommitted.

The orchestrator then has rag-engineer read the report and propose prompt changes. Those are recorded in phase evidence.

**Report fields of interest (schema `bedrock-spike-report-v1`):**
- `totals.byStage.*.schemaValidRate`;
- `retries`;
- `tokenConversion.observedCharsPerToken`, against the assumed 4 (the basis of the 96,000-character synthesis budget, D-03 Q-C1);
- `verification.claimsByStatus` and `claimsByCode`;
- `thinkingField.validationExceptions`.

The `answers[]` array holds model text. Share only what you choose.
