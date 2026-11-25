# Phase 12: the 9e Bedrock spike runbook (for the human)

Assembled by the orchestrator, 2026-11-03 (D-01 item 2, D-02 items 8 and 9). It supersedes `phase-09/spike-runbook.md` for this run. Sources:
- `phase-09/spike-runbook.md`, `phase-09/agent-report-13-storage-9e-adapter.md`, `phase-09/test-report-03-t3.md`;
- the harness source, read-only: `tests/integration/scholarchain/tests/support/BedrockSpike.scala` and `tests/integration/scholarchain/tests/integration/BedrockSpikeLiveSpec.scala`. Neither file has changed since the Phase 9 commit (`cb1fdaa`; `git log` read-only, 2026-11-03), and the no-AWS `BedrockSpikeHarnessSpec` passed in the Phase 11 gate (`phase-11/decisions.md` D-10);
- `docs/integration-contract.md` (v2) sections 4.3 and 9.

No agent has made an AWS call. You run everything below, in the foreground, with your own profile. Prices, model IDs and Region routing are unverified until you check them in steps 1.3 and 1.5.

## D-03 amendment (2026-11-04)

- **Profile for Part A:** `AWS_PROFILE=scholarchain`, the human's SSO AdministratorAccess profile, run by the human in the foreground. This is a recorded deviation from the least-privilege profile in section 1 step 6 (D-03 item 1). Skip step 6 for Part A. Disclose it in `phase-12/human-gate.md`.
- **Part B** runs only once Claude Haiku access is approved. If access is still denied, the orchestrator prepares a Nova Lite variant of Part B (Converse; model ID, prices and prompt handling) as a separate addendum, and the human runs that instead. Do not run Part B as written against another model.
- Report the four Part A lines (`CALL ... EXIT`, `TITAN call ...`) and the Haiku access status to the orchestrator. sbt dispatches are held until then.

## 0. What it does

There are two parts. Both count against one USD 5 cap.

**Part A, Titan (new, D-02 item 8).** Two `InvokeModel` calls to `amazon.titan-embed-text-v2:0` with the AWS CLI, outside sbt. The Titan adapter is built later, in A5, so the spike does not go through repository code. Part A confirms:
- the model answers through `InvokeModel` in us-east-1 (contract 9: InvokeModel only, never Converse);
- `dimensions: 1024` gives a 1024-element `embedding` (contract 4.3, C-8);
- `normalize: true` gives a unit vector, which matters for the cosine indexes.

**Part B, Haiku (as in Phase 9).** The 15-question spike set (R01, B01, M01, D01, P01, P02, C01, CM01, T01, TF01, IF01, S01, A01, U01, I01) runs through the real rag pipeline over the in-memory test fixture. Only the LLM is real (Bedrock Converse through storage's `BedrockLlmPort`):
- the planner runs on all 15 questions;
- synthesis runs only on the questions that plan and reach evidence.

**Limits.**
- Part A: exactly 2 calls, each about 10 input tokens. At Titan v2 on-demand prices this is a tiny fraction of a cent. Reserve USD 0.01 of the cap for it.
- Part B: a hard counter of 30 calls, retries included. A cost cap is checked before each call: `worst = ceil(chars / 2) × input rate + maxOutputTokens × output rate`. The call is refused if spent + worst would exceed the cap. After each call the real cost from usage is added, or the worst case when usage is missing. **Set the Part B cap to USD 4.99** (`SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99`), so A + B stay within USD 5.

**When Part B does nothing.**
- It is cancelled (skipped, no client built) unless `SCHOLARCHAIN_BEDROCK_SPIKE=1` is set.
- It fails before any call if a price, the model ID or the Region is missing, or if a cap is above its maximum (5 USD, 30 calls).
- `sbt check` never runs it, because of the tag `scholarchain.RequiresAws`.

## 1. Console and account steps (before any call)

1. **Account and Region:** `us-east-1`, with the US geographic inference profile `us.anthropic.claude-haiku-5-5` for Haiku. Haiku 5.5 is not served In-Region in us-east-1, so the profile ID is required. The profile routes to us-east-1, us-east-2 and us-west-2. Titan v2 is called In-Region by its model ID.
   - Alternatives for Haiku: `global.anthropic.claude-haiku-5-5` (worldwide routing), or the fallback `us.anthropic.claude-sonnet-5-5` (higher cost).
2. **Model access** (Bedrock console, Model access; https://docs.aws.amazon.com/bedrock/latest/userguide/model-access.html):
   - Anthropic: submit the first-time-use (use-case) form once per account, and accept the AWS Marketplace agreement for Claude Haiku 5.5 (product ID `prod-6cyn7tgqazjhu`, from the model card).
   - Amazon: confirm that **Titan Text Embeddings V2** shows access granted.
3. **Check the inference profile** in us-east-1 and the Regions it routes to: the Bedrock console (Cross-region inference), or the read-only call `aws bedrock get-inference-profile --inference-profile-identifier us.anthropic.claude-haiku-5-5 --region us-east-1`.
4. **Quotas** (Service Quotas, Amazon Bedrock): on-demand tokens and requests per minute for Haiku 5.5 cross-Region inference, and requests per minute for Titan Text Embeddings V2 InvokeModel. The spike is sequential and small.
5. **Prices** from https://aws.amazon.com/bedrock/pricing/:
   - Haiku 5.5 on-demand input and output, USD per million tokens. They go into the two price variables in section 3. Part B worst case at the maximum: 405k input and 45k output tokens, so `USD = 0.405 × input rate + 0.045 × output rate`. It must be at most 4.99. The harness enforces the cap anyway.
   - Titan Text Embeddings V2 input price per million tokens. It is only used for your own check that Part A stays under USD 0.01. It will.
6. **Least-privilege profile.** You create it yourself, outside agent sessions (Phase 1 human decision 6). It needs exactly `bedrock:InvokeModel`. Replace `<ACCOUNT_ID>` and confirm the Regions from step 3. Policy sources: https://docs.aws.amazon.com/bedrock/latest/userguide/geographic-cross-region-inference.html and the Bedrock IAM resource-type page.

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
       },
       {
         "Sid": "TitanEmbedV2InRegion",
         "Effect": "Allow",
         "Action": "bedrock:InvokeModel",
         "Resource": "arn:aws:bedrock:us-east-1::foundation-model/amazon.titan-embed-text-v2:0"
       }
     ]
   }
   ```

   - Converse is authorized by `bedrock:InvokeModel`, so no separate action is needed.
   - Any SCP must allow the three Haiku Regions.
   - **Disclosure:** this is a manual IAM action outside Terraform (CLAUDE.md requires Terraform for infrastructure). Record it in `phase-12/human-gate.md` (escalation rule 8). The Terraform runtime roles (`infra/terraform/modules/iam`) are not applied, so they cannot be used for the spike.
7. **Optional second guard:** the project budget (USD 50) is not applied yet, so an account-level AWS Budgets alert at USD 5 is a reasonable extra.
8. **Sign in to the profile,** for example `aws sso login --profile <profile>`. Then `aws sts get-caller-identity --profile <profile>` should show the intended account.

## 2. Before the run (local)

- **Tell the orchestrator before you start.** Agents in the app track use sbt under the lock. The orchestrator holds new sbt dispatches until you report back.
- Make sure `C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock` does not exist (the command below takes it).
- If compilation fails with `Cannot resolve ... bedrockruntime`, run `sbt crossModuleTests/update` once.
- Work in a scratch directory outside the repository for Part A, for example `C:/Users/konum/AppData/Local/Temp/titan-spike`. Its output files hold no secret, but they do not belong in the repository.

## 3. The commands (Git Bash)

Fill in the angle brackets. Do not commit them anywhere. These are names only, with no secrets: the profile supplies the credentials.

### Part A: Titan, 2 calls

```bash
mkdir -p C:/Users/konum/AppData/Local/Temp/titan-spike && cd C:/Users/konum/AppData/Local/Temp/titan-spike
printf '%s' '{"inputText":"Coauthorship network of database researchers.","dimensions":1024,"normalize":true}' > req1.json
printf '%s' '{"inputText":"Graph-RAG over a temporal collaboration graph.","dimensions":1024,"normalize":true}' > req2.json
for i in 1 2; do
  AWS_PROFILE=<your least-privilege profile> aws bedrock-runtime invoke-model \
    --region us-east-1 \
    --model-id amazon.titan-embed-text-v2:0 \
    --content-type application/json --accept application/json \
    --body fileb://req$i.json out$i.json
  echo "CALL $i EXIT=$?"
done
python -c "import json,math
for i in (1,2):
    d=json.load(open(f'out{i}.json')); e=d['embedding']
    print(f'TITAN call {i}: dim={len(e)} norm={math.sqrt(sum(x*x for x in e)):.6f} inputTextTokenCount={d.get(\"inputTextTokenCount\")}')"
```

`fileb://` sends the body as raw bytes, so no `--cli-binary-format` option is needed.

### Part B: Haiku, at most 30 calls (repository root)

```bash
cd C:/Users/konum/Documents/scholarchain && mkdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock && { \
  AWS_PROFILE=<your least-privilege profile> \
  SCHOLARCHAIN_AWS_REGION=us-east-1 \
  SCHOLARCHAIN_SYNTHESIS_MODEL_ID=us.anthropic.claude-haiku-5-5 \
  SCHOLARCHAIN_SPIKE_INPUT_USD_PER_MTOK=<Haiku input price per 1M tokens> \
  SCHOLARCHAIN_SPIKE_OUTPUT_USD_PER_MTOK=<Haiku output price per 1M tokens> \
  SCHOLARCHAIN_SPIKE_MAX_COST_USD=4.99 \
  SCHOLARCHAIN_BEDROCK_SPIKE=1 \
  sbt "crossModuleTests/testOnly *BedrockSpikeLiveSpec -- -n scholarchain.RequiresAws"; \
  rc=$?; rmdir C:/Users/konum/AppData/Local/Temp/scholarchain-sbt.lock; echo EXIT=$rc; }
```

Optional variables, all capped by the harness:
- `SCHOLARCHAIN_SPIKE_MAX_CALLS`: default and maximum 30.
- `SCHOLARCHAIN_SPIKE_MODEL_VERSION`: a version token, default `spike-v1`. The model ID itself is not used as the version token.
- `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1`: only for one re-run, if the first run's calls fail with a ValidationException (see section 4).

## 4. Expected output

### Part A

```
CALL 1 EXIT=0
CALL 2 EXIT=0
TITAN call 1: dim=1024 norm=1.000000 inputTextTokenCount=<about 8-12>
TITAN call 2: dim=1024 norm=1.000000 inputTextTokenCount=<about 8-12>
```

The CLI also prints `{"contentType": "application/json"}` for each call. A norm within about 1e-5 of 1 is a pass.

| Output | Meaning |
|---|---|
| `dim=1024`, norm about 1 | C-8 confirmed: 1024 dimensions, normalized. |
| `dim` other than 1024 | The `dimensions` field was ignored or the model differs. Stop and report; contract 4.3 and the vector indexes depend on it. |
| `AccessDeniedException` | Check the `TitanEmbedV2InRegion` statement and Titan model access. |
| `ValidationException` | The body shape was rejected. Send the error text (it holds no secret). |
| `ResourceNotFoundException` or an unknown model | Titan v2 is not offered under that ID in us-east-1. Stop; this changes C-8. |

### Part B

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
- at most 30 calls, costUsd well under 4.99, and `stoppedBy=none`;
- R01 and B01 should abstain (`NO_EVIDENCE`, window 2020-2023 not served), and IF01 abstains as not supported (institution filter). So synthesis runs for fewer than 15 questions;
- the planner's schema-valid rate and the synthesis claim outcomes are what the spike measures. A rate lower than the scripted benchmark is a finding, not a failure.

**Failure modes:**

| Output | Meaning |
|---|---|
| "is not set: the Bedrock spike is skipped and makes no AWS call" (test canceled) | `SCHOLARCHAIN_BEDROCK_SPIKE=1` is missing. No call was made. |
| "the Bedrock spike refuses to start: ..." | A price is missing, or a cap is above its maximum. No call was made. |
| "the Bedrock spike could not be set up: ..." | A config key, the Region or the model ID is missing or invalid. No call was made. |
| Every call `Permanent` with AccessDenied in the report | Check the IAM policy, model access and the Marketplace agreement. |
| `validationException` true on the first calls | Possibly the disabled-thinking field. Re-run once with `SCHOLARCHAIN_SPIKE_THINKING_FALLBACK=1`, and set `SCHOLARCHAIN_SPIKE_MAX_COST_USD` and `SCHOLARCHAIN_SPIKE_MAX_CALLS` to what remains of the 4.99 and the 30 calls (each run has its own counters). |
| `stoppedBy=COST_CAP` or `MAX_CALLS` | The guard worked. The report shows where it stopped. |

## 5. After the run

- **Teardown:** nothing is created. No resource is left running. Remove the least-privilege profile or its access key when you are done, if it is not needed for the adapter live tests.
- **Send back to the orchestrator:**
  - Part A: the four printed lines (`CALL ... EXIT`, `TITAN call ...`);
  - Part B: the printed `SPIKE` lines and `EXIT`, and the report path (`tests/target/bedrock-spike/spike-<time>.json`), which stays local and uncommitted.
- **The orchestrator then:**
  - records the results in `phase-12/decisions.md`;
  - gives the Titan result to storage-engineer for the A5 Titan adapter (dimension, normalization, response field names);
  - has rag-engineer read the Part B report and propose prompt changes, and storage-engineer apply any Converse findings in A5.

**Part B report fields of interest (schema `bedrock-spike-report-v1`):**
- `totals.byStage.*.schemaValidRate`;
- `retries`;
- `tokenConversion.observedCharsPerToken`, against the assumed 4 (the basis of the 96,000-character synthesis budget, phase-09 D-03 Q-C1);
- `verification.claimsByStatus` and `claimsByCode`;
- `thinkingField.validationExceptions`.

The `answers[]` array holds model text. Share only what you choose.
