# Phase 14 decisions log

The orchestrator assembled this file. Each entry quotes, or closely restates, the human's own message in the Phase 14 orchestrator session. The file records decisions only. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-11-06): operating rules carry over

**Context.** Phase 13 is committed and pushed. The hashes are in `phase-13/commit.txt`: `2143613`, `96df8c8` and `0765b87`, plus the hash record `153b4b9`. This is a fresh orchestrator session for Phase 14 (deploy).

**Decision (human, verbatim in substance):** the D-02 operating rules and the D-10 standing rule carry over.

- **The Phase 8 D-02 operating rules.** These are restated in `phase-13/decisions.md` D-01:
  - one code-reviewer pass per phase step;
  - only critical, major and security findings block. Minors and nits go to the backlog;
  - re-review only after a major fix;
  - a focus list of 3 to 5 items in each review work order;
  - a targeted `testOnly` plus a probe after every dispatch, and one foreground `sbt -batch clean check` per phase;
  - parallel tracks only for disjoint owners, with at most one sbt/JVM at a time;
  - `docs/integration-contract.md` is the shared cross-track contract, and changing it needs the human's approval;
  - stop only for reserved decisions, usage limits (no auto-continue), or the gate.
- **The Phase 11 D-10 standing rule.** A repair that touches messages, routes or wire formats re-runs its contract suites before it reports.

## D-02 (2026-11-06): the eight Phase 13 open decisions, plus the README

**Decision (human, verbatim in substance):**

1. **Parquet reader: option (a).** Add a Parquet dependency for the storage loaders.
   - First propose the exact library, version and transitive footprint, because a new dependency needs approval. Prefer the smallest library that reads Spark's snappy Parquet.
   - Then storage-engineer implements the reader, so the graph and vector loaders no longer exit 8 on the smoke fixture.
2. **B10: approved.** `run_loader` and `vector_loader` get `s3:GetObject` and `s3:ListBucket` on `graph/env=<env>/scope=<scope>/*`.
3. **Manifest-only approval:** approved. A manifest checksum may approve a pipeline step, bound to the template checksum and `input_sha256`.
4. **`template_sha256=` token:** keep it on the `step=pipeline` line.
5. **Per-environment state bucket and KMS key:** approved.
6. **The 463 KB fixture:** accepted.
7. **`--approval-ref`:** approved. It must equal the manifest's `approval_ref`.
8. **CI actions:** pin the GitHub Actions to commit SHAs now (infra-engineer).

**Also this phase:** documentation-engineer writes the README reproduction section using the same scripts. This item carries over from Phase 13.

**Also requested:**
- save `prompt.md` (the course-spec Phase 14 work order, verbatim; done and checked identical with `diff`);
- propose the split for the prep work (items 1, 2 and 8, and the README), the reviews and the gate;
- update `smoke-deploy-runbook.md` for anything these decisions change;
- confirm that the fixture load (S9) will work end to end after item 1;
- then wait for the human's go.

**Targets:** the prep work and the gate by Nov 8. The human's smoke deploy is on Nov 9-10.

**Orchestrator notes (not human decisions).**
- At session start the `aws-api`, `github` and `terraform` MCP servers failed to connect (timeout and connection closed).
- Read-only checks made for the proposal (2026-11-06):
  - All three loaders call `tableReader()`: `GraphLoaderMain.scala:98`, `VectorLoaderMain.scala:108`, and `RunLoaderMain.scala:73` (only with `--with-summary-texts`, which S9 uses). The production adapter returns `Left` at `AwsLoaderAdapters.scala:75-79`. So today all three S9 loaders exit 8, not only graph and vector.
  - The loaders run from the services fat jar (`infra/terraform/modules/ecs/main.tf:35-41,385`). A storage dependency therefore ships in the services image.
  - Spark 4.0.0 (`project/Versions.scala`) resolves Parquet 1.15.2. That version is already in the local coursier cache.
  - `GraphColumnContract.scala:405,445` expects `windowKey` restored from the partition directory. Spark schemas use structs, arrays and string-to-string maps, and contain no timestamp or decimal types (`modules/spark/src/main/scala/scholarchain/spark/io/Schemas.scala`).
  - B10 is unchanged: the `run_loader` policy (`infra/terraform/modules/iam/main.tf:420-456`) has no `graph/env=` grant. The `graph_loader` policy already has one (`:363-390`).
  - `.github/workflows/check.yml:32-39` uses four actions by tag (`checkout@v4`, `setup-java@v4`, `setup-sbt@v1`, `setup-terraform@v3`), with the TODO at `:26`.
  - There is no root `README.md` yet. documentation-engineer creates it.
- **Human instruction (2026-11-06):** the human is running spike Part B (Nova 2 Lite) in the foreground. Keep the sbt lock free, and dispatch nothing that runs sbt until the human reports back.
- **Spike Part B, attempt 1 (human, 2026-11-06):** 0 tests ran ("No tests were executed", EXIT=0, no AWS call). The cause is the build-level `-l scholarchain.RequiresAws` (`build.sbt:71`), which overrides `-n`. The orchestrator corrected the command in `phase-12/spike-runbook-part-b-nova.md` §3 with a session-only `set` of `crossModuleTests / Test / testOptions`. Model and prices (human): `us.amazon.nova-2-lite-v1:0`, USD 0.33 in and 2.75 out per 1M tokens, cap USD 4.99.
- **Spike Part B, attempt 2 (human, 2026-11-06):** 1 test ran, EXIT=0, but all 30 calls failed with `TRANSIENT: SdkClientException: client or network fault`: 0 tokens, `stoppedBy=MAX_CALLS`, every question abstained (report `tests/target/bedrock-spike/spike-2026-11-07T043108097859300Z.json`).
  - **Orchestrator diagnosis (read-only):** the SDK could not load credentials. The SSO `sso-session` profile needs the SDK `sso` and `ssooidc` modules, which are not on the classpath, and `SdkConverseClient` uses the default chain. It is not the request shape, the model ID, IAM or the Region: none of those raises `SdkClientException`.
  - **Workaround:** the CLI-exported environment credentials (`phase-12/spike-runbook-part-b-nova.md` §3b). No code change is needed. An optional storage backlog item covers retry classification.
  - **Disclosure:** to confirm the profile type, the orchestrator listed only the key names in `~/.aws/config`, with every value redacted. It did not read the credentials file or the SSO cache.
- **Spike Part B, attempt 3 (human, 2026-11-06):** the calls reached Bedrock.
  - **Result:** 30 calls, 20 of them retries; 32,031 tokens in and 3,056 out; USD 0.0263; p50 869 ms. PLAN `schemaValid` was 0/28, every question abstained, SYNTHESIZE was never reached, and the run stopped at `MAX_CALLS` after 11 of 15 questions. Report: `tests/target/bedrock-spike/spike-2026-11-07T051243188941200Z.json`.
  - **Orchestrator classification (read-only):**
    - all 28 judged replies are `NOT_JSON`, meaning `StrictJson.parse` of the trimmed reply failed (`QueryPlannerAgent.scala:278-283`, `StrictJson.scala:26-36`);
    - every one has stop `end_turn`, `truncated` false, and 70-158 output tokens;
    - no field, enum or schema code was reached;
    - the report stores no reply text and no parse offset, so fences cannot be told apart from prose.
  - **Docs (read 2026-11-06):**
    - the Nova 2 Lite model card lists **Structured outputs as not supported** and client-side tool calling as supported;
    - the Nova 2 user guide (`nova2-userguide/using-tools.html`) says `toolChoice: {tool: {name}}` uses constrained decoding and is "ideal for structured output use cases".
  - `BedrockLlmPort.scala:200-208` today refuses any stop reason other than `end_turn`, `stop_sequence` or `max_tokens`, so a `tool_use` reply would become `Permanent`.
  - `LlmRequest`, `LlmResponse` and `LlmPort` live in core (`ModelCall.scala:197-258`).
  - **Backlog approved by the human:** storage-engineer treats credential failures as permanent (no retry) and records the cause class.
- **Read-only S9 trace (Explore agent; the orchestrator re-checked both blockers against source):**
  - **B11 (new blocker, escalation rule 3).** The api role cannot read the artifact-bucket scope marker that `EvidenceBundle.record` checks first:
    - the check is at `EvidenceBundle.scala:461`, and the marker is `scholarchain-target/env=<env>/scope.json` (`KeyLayout.scala:123,215`);
    - the api policy covers only `reports/env=<env>/evidence-bundles/*` (`iam/main.tf:181-198`);
    - contract §7.1 (`integration-contract.md:320`) lists only the same prefix.
  - **Ordering.** `/readyz` is 503 until the graph and vector pointers are open (`OpsRoutes.scala:19-52`). That is the ALB health check, and the api service has a rollback circuit breaker (`ecs/main.tf:157-160`). The runbook therefore moves S9 before S7 (`phase-14/smoke-deploy-runbook.md`, revision 2).

## D-03 (2026-11-06): approvals and go

**Decision (human, verbatim in substance):**

1. **M1 to M3 approved: forced-tool structured output.** Each stage sends one forced tool. The strict parser is unchanged. D-10 applies.
   - **M1, domain-engineer:** an optional, bounded structured-output field on `LlmRequest`. The contract change is approved.
   - **M2, storage-engineer:** the forced tool in `BedrockLlmPort`; `tool_use` treated as a normal finish; plus the approved credential-failure item.
   - **M3, rag-engineer:** `query-planner-v2`, `answer-synthesis-v4`, and the manifest.
   - **Schema risk, pre-approved:** if attempt 4 returns `ValidationException` on `minimum` or `maxLength`, rag sends the API a copy of the schema without those keywords. The full schema still validates locally.
2. **Parquet approved:** Parquet 1.15.2 (`parquet-hadoop`), aligned with Spark 4.0.0's resolution. Before merging, report the transitive footprint added to the services fat jar and run the assembly check.
3. **B11 approved narrowly.** The api role gets `s3:GetObject` on exactly `scholarchain-target/env=<env>/scope.json`, with no broader prefix. Contract §7.1 is updated to match.
4. **Deployment report:** deploy-engineer drafts it from the evidence `archive-evidence.sh` collects. No agent gets AWS access.
5. **Runbook revision 2** is kept as a separate Phase 14 copy: approved.

**Order:**
1. M1, M2, M3 and the Parquet chain, one sbt at a time.
2. Then the human runs spike attempt 4.
3. Then one code-reviewer pass over M1 to M3 and the Parquet chain.
4. Then the Phase 14 prep gate.

**Go.** Stop on usage limits.

**Orchestrator routing (not human decisions).**
- **The sbt chain, serialized:** M1 (domain), then M2 (storage), then M3 (rag), then P1a (dependency-updater, `Versions.scala`), then P1b (build-engineer, `build.sbt`, footprint and assembly check), then P1c (storage, the Parquet reader), then P1d (test, the cross-module fixture read).
- **In parallel, with no sbt:**
  - P2 (infra-engineer): B10, B11 (exact key) and the CI action SHAs;
  - P3 (documentation-engineer): the root README reproduction section and contract §7.1 (B11).

## Note (2026-11-07): spike Part B attempt 4, read-only diagnosis by the orchestrator

**Human-reported result.** PLAN `schemaValid` 12/30 (attempt 3: 0/28); 18 retries; 30 calls; 88,225 tokens in and 5,122 out; USD 0.0432; p50 1,617 ms; stopped at `MAX_CALLS` after 12 of 15 questions; SYNTHESIZE 0 calls. Report: `tests/target/bedrock-spike/spike-2026-11-07T183951455101900Z.json`.

**What the report shows:**
- **All 18 invalid replies are `SCHEMA_VIOLATION`.** There is no `NOT_JSON`, no `UNKNOWN_PROPERTY` and no `ValidationException`, and every stop is `end_turn`.
  - Per question: M01 3/3, P01 3/3, P02 3/3, C01 3/3, CM01 3/3, D01 1/3 (attempt 2), IF01 1/3 (attempt 1), S01 1 (then `MAX_CALLS`).
  - The harness (`BedrockSpike.scala:194-219`) records only the code, not the failing schema path or keyword. So the field cannot be named from this report.
- **The retries returned the same reply.** At temperature 0 (`QueryPlannerAgent.Temperature`), each retry of M01, P01, P02, C01 and CM01 returned exactly the same output token count (145, 153, 153, 147, 155). The retry notice did not change the reply.
- **Some replies passed the harness's schema check but were still rejected by the planner.** These are T01 (3/3), TF01 (3/3), and attempts 1 and 3 of D01.
  - Those questions still ended `PLANNER_OUTPUT_REJECTED`, so the planner's semantic checks rejected them (the name, year or target checks after the schema).
  - The harness judges the schema only, so those codes are not in the report.
- **R01 and B01 ended `NO_EVIDENCE` after a valid plan.** This is expected. The Phase 9 benchmark fixture gives both an empty graph, with expectation `ABSTAINED` / `NO_EVIDENCE` (`tests/resources/phase9/benchmark-part2.json`, entries R01 and B01).
  - The other questions in the spike set do have fixture graph data (for example M01, D01, P01, T01 and TF01), so they can reach SYNTHESIZE once their plans pass.
- **The call bound is fixed in code:** `BedrockSpike.HardMaxCalls = 30` (`BedrockSpike.scala:55`), and `SCHOLARCHAIN_SPIKE_MAX_CALLS` can only lower it.

## D-04 (2026-11-07): contract v4, security patch, footprint

**Decision (human, verbatim in substance):**
1. **Contract label bumped to `-v4`.** The edits go into one small follow-up (infra-engineer, documentation-engineer, test-engineer), with the D-10 contract-suite reruns, before the code review.
2. **The snappy-java 1.1.10.12 and aircompressor 2.0.3 security patch is accepted** (14-P1a-2, wired in 14-P1b).
3. **The +62.9 MB services jar footprint is accepted.** Record it in the deployment notes, and watch the ECR push and the task startup time.
4. **The `NotJson` versus `Truncated` expectation change** (`PromptInjectionPlannerSpec.scala:545-546`, 14-P1d) goes to the code reviewer as a named focus item.
5. The human is running spike attempt 4 now. Keep the sbt lock free.

**Orchestrator routing (not human decisions).**
- The v4 follow-up runs in two parts:
  - **now, with no sbt:** infra-engineer (Terraform `Contract` tags and `infra/terraform/README.md:3`) and documentation-engineer (contract line 1, the Versioning row and the changelog);
  - **after the spike:** test-engineer (`Phase13LoaderPinsContractSpec.scala:48` and any other pin), with the D-10 contract-suite rerun. It uses sbt.
- The footprint note is added to runbook revision 2, S6.

## D-05 (2026-11-07): spike harness, call bound, schema copy, order

**Decision (human, verbatim in substance):**
1. **14-H1 approved:** the spike harness records the schema path and rule for each violation, plus the planner's rejection codes. It records no model values.
2. **`HardMaxCalls` raised from 30 to 60** for the spike. This amends the Phase 9 decision. The cap stays at USD 4.99.
3. **14-V4-T approved:** the v4 test pin, with the D-10 rerun.
4. **Order:**
   1. V4-T, then H1 (serialized on sbt);
   2. the human's spike attempt 5;
   3. the targeted rag fix;
   4. one code-reviewer pass;
   5. the human's gate.
5. **Pre-approved, for the API-sent schema copy only** (`StructuredOutputs.apiSchemaText`): adding `"type": ["string","null"]` to the null enum, in addition to removing `minimum` and `maxLength`. The full schema still validates locally.
   - Retry-only sampling is **not approved**. Ask again only if attempt 5 shows that retries never help.
6. **The outside edit to `phase-14/decisions.md`** was not made by the human or the human's advisor. The orchestrator is to investigate read-only and record the finding (below).

**Go.** Stop on usage limits.

**Finding on item 6 (orchestrator, read-only, 2026-11-07).** **No outside process wrote the file. The orchestrator itself caused the "modified since last read" notice, and the orchestrator was wrong to suggest an outside edit.**
- `docs/agent-runs/phase-14/` is untracked (`git ls-files` returns 0 entries), so there is no committed version to diff against.
- Claude Code's per-session file backups for this session (`~/.claude/file-history/e62b1101-92ff-47d6-990c-aa43235a7cd5/e7be08682d0c833d@v2`...`@v9`, read with Read and `git diff --no-index` only) show the following:
  - the current file is identical to `@v9` (`git diff --no-index --stat` prints nothing);
  - `@v8` to `@v9` adds exactly the orchestrator's Edit (the attempt-4 note, 16 lines);
  - `@v7` to `@v8` adds exactly the D-04 block. **The orchestrator appended that block with a Bash heredoc (`cat >> ... <<'EOF'`)**, not with the Edit tool. The Edit tool's file-state tracking does not see Bash writes, so the next Edit reported the file as changed on disk. The same mechanism produced the earlier notice after the D-03 heredoc append.
  - Every version, from `@v2` (the first Write) onwards, contains only text the orchestrator wrote in this session.
- No hook rewrites Markdown:
  - `.claude/settings.json` PostToolUse runs only `format-scala.sh`, which acts on `*.scala` and `*.sbt` and exits 0 for anything else (`format-scala.sh:10,46`), and `validate-agent-files.sh`;
  - `~/.claude/settings.json` has no hooks.
- **Also corrected:** during the check, the orchestrator briefly believed that other `phase-14` files had been reworded. That was its own misreading of what it had written. The current files match its Write calls.
- **Process fix:** from now on, the orchestrator appends to this file only with the Edit tool.

## Note (2026-11-08): spike Part B attempt 5, read-only classification by the orchestrator

**Human-reported result.** All 15 questions ran. 41 calls, 26 of them retries; 99,981 tokens in and 5,690 out; USD 0.0742; p50 1,077 ms, p95 1,518 ms; `stoppedBy` none. PLAN `schemaValid` 12/34, SYNTHESIZE 0 calls, all 15 abstained. Report: `tests/target/bedrock-spike/spike-2026-11-08T054931766323100Z.json` (`bedrock-spike-report-v2`).

**Per-question diagnostics** (PLAN `violationsByPathKeyword` and `plannerCodes`):

| Question | Plan calls | Schema violations | Planner codes | Outcome |
|---|---|---|---|---|
| R01, B01 | 1 each | none | none | `NO_EVIDENCE` (the fixture graph is empty by design) |
| M01, P01, P02, C01, CM01, S01 | 3 each | `$.targets:type` ×3 | `SCHEMA_VIOLATION` ×3 | `PLANNER_OUTPUT_REJECTED` |
| D01 | 3 | `$.targets:type` ×2 | `SCHEMA_VIOLATION` ×2, `PLAN_INVALID` ×1 | `PLANNER_OUTPUT_REJECTED` |
| T01, TF01 | 3 each | none | `PLAN_INVALID` ×3 | `PLANNER_OUTPUT_REJECTED` |
| IF01 | 3 | `$.targets:type` ×1 | `PLAN_INVALID` ×2, `SCHEMA_VIOLATION` ×1 | `PLANNER_OUTPUT_REJECTED` |
| A01 | 3 | `$.targets:type` ×1 | `SCHEMA_VIOLATION` ×1 | `PLANNER_MODEL_FAILED` |
| U01, I01 | 3 each | none | I01: `PLAN_INVALID` ×1 | `PLANNER_MODEL_FAILED` |

**Notes:**
- `PLANNER_MODEL_FAILED` (A01, U01, I01) comes from 7 `ThrottlingException` (429) errors at the end of the run.
- **Every schema violation is the same:** `$.targets` is not an array. Only the `targets` subtree carries the schema keywords Bedrock's structured-output documentation lists as unsupported or limited: an enum containing `null` with no `type` (`rankingMetric`), a nullable integer with `minimum` and `maximum` (`resultLimit`), and `uniqueItems`, `maxItems`, `minLength` and `maxLength` (`researcherNames`). The Nova 2 guide also advises at most two levels of nesting, and `targets[].researcherNames[]` is three. The value type Nova returned is not recorded (by design).
- `PLAN_INVALID` comes from the core `QueryPlan` validators (`Validation.scala:866-980`, through `PlannerOutput.scala:206-221`). The likely causes are:
  - a `rankingMetric` or `resultLimit` on an operation that takes none;
  - a target name missing from the top-level `researcherNames`;
  - a name count outside the operation's range;
  - a window rule.

  The harness records codes only, not the validator paths, so the cause is not identified.

## D-06 (2026-11-08): planner fix F1, harness H2, throttling backoff, contingency

**Decision (human, verbatim in substance):**
1. **14-F1 approved.** It includes removing `maximum`, `minLength`, `maxItems` and `uniqueItems` from the API schema copy (`StructuredOutputs.apiSchemaText` only), on top of the D-05 changes. The full schema still validates locally. It also includes `query-planner-v3` with the explicit `PLAN_INVALID` rules.
2. **14-H2 approved:** the harness records the core validator's error path and code for `PLAN_INVALID`, and the JSON type returned for wrong-type fields. It records no model values.
3. **Throttling:** storage-engineer adds bounded exponential backoff with jitter on Bedrock `ThrottlingException` (429) in `BedrockLlmPort`. There is a cap on the total wait, and the calls still count toward the spike's call and cost caps.
4. **Order:** F1, then H2, then the backoff (serialized on sbt, with D-10 reruns), then the human's spike attempt 6.
5. **Contingency, decided now:** if attempt 6 does not get D01 and TF01 to SYNTHESIZE, the following go ahead anyway: the code review, the human's prep gate and the smoke deploy.
   - S10 then verifies the deterministic path: the resolver plus graph evidence for Alma's coauthors.
   - LLM planning on Nova is recorded as a known issue.
   - In parallel, the orchestrator proposes flattening `targets` to at most two nesting levels. That is a schema change and needs the human's approval.
6. **D-05 item 6 is resolved.** The "outside edit" was the orchestrator's own Bash heredoc. Noted.

**Go.** Stop on usage limits.

**Orchestrator routing (not human decisions).**
- **Backoff design (D-06 routing):** the port keeps a per-instance throttle state. After a 429 it still returns `Transient` (one wire call for each `complete()`), and the **next** `complete()` waits a capped, jittered exponential delay before its single wire call. The caller's bounded retry therefore stays visible to the harness's call counter and cost ledger (`SdkConverseClient.scala:13-21`: one SDK attempt per call).

## D-07 (2026-11-09): the D-06 contingency is triggered

**Human-reported result, spike attempt 6.** 45 calls, 28 of them retries; 112,995 tokens in and 6,648 out; USD 0.1026; p50 955 ms, p95 2,096 ms. PLAN `schemaValid` 8/31. SYNTHESIZE ran 6 calls with `schemaValid` 0/4. All 15 questions abstained, including D01 and TF01. Report: `tests/target/bedrock-spike/spike-2026-11-09T063537589787400Z.json` (`bedrock-spike-report-v3`).

**Decision (human, verbatim in substance):**
1. **Proceed now:** one code-reviewer pass (the four focus items), then the human's prep gate, then the smoke deploy.
   - S10 verifies the deterministic path: the resolver plus graph evidence for Alma's coauthors.
   - LLM planning and synthesis on Nova are recorded as a **known issue** in the deployment report and in `human-gate.md`.
   - The runbook's S10 is updated accordingly.
2. **In parallel, read-only, with no sbt while the review and gate run:** from the v3 diagnostics, report:
   - (a) the remaining PLAN violations and `PLAN_INVALID` rules;
   - (b) the 4 synthesis schema failures (path and rule);
   - (c) a concrete proposal to flatten `targets`, and the synthesis output schema if needed, to at most two nesting levels, as a schema change for the human's approval;
   - whether keeping Haiku as an option is still worth pursuing (the support case is still open).

**Go.** Stop on usage limits.

**Orchestrator routing (not human decisions).**
- 14-R1 (code-reviewer) has been dispatched with the four focus items:
  1. `NotJson` versus `Truncated`;
  2. the `ShellSpec` log-hygiene failure;
  3. B10 and B11 against contract v4;
  4. the services-jar policy and the Parquet path being fail-closed.
- **Finding for S10:** `scripts/smoke-test.sh` has only one data check, `query-answered`, through `POST /v1/query` (`smoke-test.sh:28-40`). That check runs the LLM planner, so it is expected to **fail** under the known issue. The deterministic graph routes `GET /v1/graph/nodes/{nodeId}` and `GET /v1/graph/nodes/{nodeId}/neighbors?window=` (`GraphRoutes.scala:190,229`; Read permission) bypass the LLM, but no script calls them.
  - The orchestrator proposes **14-I3** (infra-engineer, script only; needs the human's approval): optional `graph-node` and `graph-neighbors` checks in `smoke-test.sh`, driven by `SCHOLARCHAIN_SMOKE_NODE_ID`, `SCHOLARCHAIN_SMOKE_WINDOW` and an expected neighbour count. It uses the same tunnel and bearer-key handling. `query-answered` stays an honest FAIL, recorded as the known issue.
- **Fixture IDs** (read from `nodes/researchers` and `edges/coauthor`; synthetic data):
  - Alma Testfixture is `scr:v2:b6536582f8c652cbe9010d0c377fbdc6`.
  - Her coauthors in 2020-2021: Boris (`scr:v2:1be54885…`, 2 joint), Cleo (`scr:v2:93b499e2…`, 1), Dario (`scr:v2:7aed47d2…`, 1).
  - Her coauthors in 2022-2023: D. Testfixture (`scr:v2:64cb3a4f…`, 1), Elin (`scr:v2:ce5a3438…`, 2), Farid (`scr:v2:5c2725f2…`, 1).

## D-08 (2026-11-09): after review 14-R1 (APPROVE)

**Decision (human, verbatim in substance):**
1. **Before the human's gate,** service-engineer fixes m1, the `ShellSpec` log-hygiene race: the assertions wait with a timeout and read a locked copy. `ShellSpec` is then run 3 times, all green. This is a test flake that could fail the full gate.
2. **14-I3 approved:** graph checks in `smoke-test.sh` for S10, per D-07. Scripts only, with script fixtures and shellcheck. It may run alongside m1, because it does not use sbt.
3. **n3:** the human discloses the Phase 12 runbook edits in `human-gate.md`.
4. **m2 to m5, n1 and n2:** backlog.
5. **Proposal 01:** deferred until after the smoke deploy.

The orchestrator reports when m1 and I3 are done. The human then runs the gate (sbt, then `check.sh --skip-sbt`). Stop on usage limits.

## D-09 (2026-11-09): the prep gate is green

**Evidence (human, foreground):**
- `sbt -batch clean check`: **EXIT=0** at 1:22:48 AM on 2026-11-09. Per block: storage 1520, crossModuleTests 1669, rag 685, services 183, spark 106, hadoop 154, entity resolution 154.
- `verify-tests-ran.sh --check`: **FRESH**.
- `bash scripts/check.sh --skip-sbt`: every gate PASS, sbt SKIPPED, `PARTIAL code=7`, EXIT=7.

**The human asked:** confirm that m1 and 14-I3 had both landed before the gate started, then prepare `human-gate-draft.md` and `git-add-list.md`. The human commits, then runs the smoke deploy (runbook revision 2).

**Orchestrator check (read-only, file timestamps):**
- **m1 is included.** `ShellSpec.scala` was last written at 00:51:50 and `TestKit.scala` at 00:50:56. The compiled `ShellSpec.class` dates from **00:55:26**, which is after both edits and inside the gate's run.
  - 14-S3 never ran sbt successfully, and 14-S3-V ran after 01:37 and changed no file, so the 00:55:26 compile is the gate's.
  - The marker (01:22:47) is newer than every source.
- **14-I3 is included in `check.sh`.** `scripts/smoke-test.sh` was written at 00:52:28, `scripts/tests/stubs/curl.sh` at 00:53:10 and `scripts/tests/run-fixtures.sh` at 01:07:44. All three are before `check.sh --skip-sbt`, which ran after the sbt gate ended at 01:22:48. Its `bash-syntax` and `shellcheck` gates covered them. `check.sh` does not run the script fixtures; see the note below.
- **Overlap, disclosed.** The two `java.exe` processes that blocked 14-S3's sbt with `ServerAlreadyBootingException` (PID 29968 from 00:49:58, PID 31724 from 00:57:15) match the gate's own sbt run, which started before 14-S3's edits and ended at 01:22:48. The orchestrator wrongly guessed Metals at the time. Also, the orchestrator's background `run-fixtures.sh` run (no sbt) overlapped the tail of the gate. The gate was green regardless.
- **Script fixtures:** the orchestrator's full `bash scripts/tests/run-fixtures.sh` run finished with `fixture summary: passed=1178 failed=0`, EXIT=0. The 4 symlink cases were skipped on Windows.

## D-10 (2026-11-09): smoke deploy S4 failed partway; fix forward

**Evidence (human):** apply 1 failed partway (evidence `.ops/dev/62f354700591-20261109T232719Z/apply.log`, human-local, not read by agents). Most resources were created; the ALB and the Neptune cluster were not. Two errors:
1. `CreateLoadBalancer` returned 403: the tf-apply role is not authorized to perform `ec2:GetSecurityGroupsForVpc`, which ELBv2 `CreateLoadBalancer` needs.
2. Neptune `CreateDBCluster` returned 400 `InvalidParameterCombination`: the parameter group `scholarchain-dev-bounded-graph-params` is family `neptune1.3`, but the engine default is now 1.4 and needs a `neptune1.4` family group.

The stack is partly up, at about USD 0.15-0.20 per hour, with Neptune and the ALB absent. **The human is fixing forward, not cleaning up.**

**Decision (human, verbatim in substance):** a minimal fix now, with Terraform tests and checkov.
- **infra-engineer, IAM:**
  - add `ec2:GetSecurityGroupsForVpc` to the tf-apply policy, the permissions boundary, and the cleanup or refresh-read policy if needed. This is a bootstrap change, and the human re-applies the bootstrap with the SSO profile. Escalation rule 3 is approved by this message;
  - check for any other ELBv2 or Neptune prerequisite actions the create path needs, so a third permission does not go missing.
- **infra-engineer, Neptune:** either pin `engine_version` to the latest 1.3.x, or move the parameter group to family `neptune1.4` with an explicit `engine_version`. Recommend one, and say whether any parameter differs in 1.4.
- **Then:** the exact commands for the bootstrap plan and apply, the commit, the dev re-plan and apply 1.
- **No AWS calls by agents.** Stop on usage limits.

**Orchestrator notes (not human decisions).**
- 14-I4 (infra-engineer) is complete. See `agent-report-21-infra-i4.md`: Neptune 1.4.8.1 with the family derived from the version, plus four tf-apply additions.
- 14-R2 (code-reviewer) returned **APPROVE** (`review-report-02-r2.md`). It is conditional on the human's two plan deltas. Finding m1 asks the human to confirm `rds:DeleteDBClusterParameterGroup`.
- R2's Q1 is resolved from the Neptune IAM docs: `CreateDBInstance` needs `db`, `pg` and `subgrp`, and no option group.

**Decision (human, 2026-11-09, verbatim in substance): R2 finding m1 is accepted.** `rds:DeleteDBClusterParameterGroup` stays on the tf-apply role. It is scoped to `cluster-pg:scholarchain-<env>-*`, cannot delete a group that is in use, and is part of the normal replace lifecycle. The human is running step 0 (the read-only engine-version check).

**Step 0 result (human, 2026-11-09):**
- The us-east-1 **default** Neptune engine is **1.4.8.0** (family `neptune1.4`).
- **1.4.8.1 is available** in us-east-1 and is the newest 1.4.x, so the pinned `engine_version = "1.4.8.1"` stands.
- **For the deployment report:** record the default engine (1.4.8.0) next to the pinned 1.4.8.1.

The human is running the bootstrap plan next.

## D-11 (2026-11-10): apply 2 failed partway; second fix-forward

**Evidence (human):** apply 2 (plan `419c05d…T005451Z`) failed partway.
- **Created in apply 2:** the Neptune cluster and writer (16 min), the new `neptune1.4` parameter group, the ALB with its listener and 4 rules, all task definitions, the worker service, the alarms and the IAM role policies.
- **Two IAM denials** on `scholarchain-dev-tf-apply`:
  1. `servicediscovery:DeleteService` on `service/srv-5jrna4sfkcmsb6ni`, during the replacement of `module.stack.module.ecs.aws_service_discovery_service.api`;
  2. `states:ValidateStateMachineDefinition` on `stateMachine:*`, during the provider's pre-create validation of `module.stack.module.pipeline.aws_sfn_state_machine.this`.
- **Remaining for apply 3:**
  - the service-discovery `api` service (replace);
  - the ECS `api` service (create, including the service-discovery registration and the ALB target group attachment);
  - the SFN state machine (create);
  - the old `neptune1.3` cluster parameter group (delete).

**Decision (human, verbatim in substance):** Neptune is billing, so fix fast.
- Add both actions to the bootstrap apply policies, scoped like their siblings: servicediscovery to this environment's namespace and services, states to this account and Region. Check against the 6,144-character limit.
- Audit **only the remaining resources** against the apply policies for the current provider version, including pre-create validate, describe and tag calls. Report each as resource, required actions, and covered Y/N.
- Update the boundary tftest. One review pass. Touch nothing else.
- The human runs the bootstrap plan and apply, then re-plans dev.

**Orchestrator notes (not human decisions).**
- 14-I5 (infra-engineer) is complete. See `agent-report-22-infra-i5.md`:
  - `servicediscovery:DeleteService`, scoped to this environment by tag;
  - `states:ValidateStateMachineDefinition`, a service-level action with resource `*`;
  - `logs:ListLogDeliveries`, found by the audit;
  - bootstrap tests 34/0;
  - expected bootstrap delta: 1 in-place change.
- 14-R3 (code-reviewer) returned **APPROVE** with 1 nit (`review-report-03-r3.md`).
- **Checks for the human before apply 3:**
  - Q1, optional: the old Cloud Map service is tagged `Environment=dev`;
  - Q2, required: the dev plan shows no replacement of `aws_service_discovery_private_dns_namespace.this`.

## D-12 (2026-11-10): apply 3 nearly complete; SFN read denied

**Evidence (human):** apply 3 (plan `d803e87…T030526Z`) succeeded except for Step Functions.
- The state machine `scholarchain-dev-bounded-pipeline` was **created**.
- The provider's read after the create was then denied: `states:ListStateMachineVersions` on `stateMachine:scholarchain-dev-bounded-pipeline` (tf-apply role).
- The resource is probably tainted in state now.

**Decision (human, verbatim in substance):** a follow-up to D-11, under the same rule of one review pass.
- **The SFN read set:** add the full read set the current provider uses on create **and** refresh, verified against the provider source for `aws_sfn_state_machine` read: `states:DescribeStateMachine`, `ListStateMachineVersions`, `ListStateMachineAliases`, `ListTagsForResource`. Scope them to `stateMachine:scholarchain-<env>-*`.
- **Where:** in the apply policy, **and** in the refresh-read policies used by tf-plan and tf-cleanup, because every plan and destroy refreshes this resource.
- **The other resources created in apply 3:** `aws_ecs_service`, the service-discovery service, the appautoscaling target and policy, and the dashboard. Confirm that the plan and cleanup refresh-read covers their read calls. Table: resource, read actions, then whether apply, plan and cleanup are each covered (Y/N).
- **Cleanup:** does the SFN delete need `states:DeleteStateMachine`, plus versions and aliases? Confirm this for S11.
- Check the character limit, update the tftest, run one review. Report the files and the table.

**Orchestrator notes (not human decisions).**
- 14-I6 (infra-engineer) is complete (`agent-report-23-infra-i6.md`):
  - SFN `ListStateMachineVersions` and `ListStateMachineAliases` in the shared refresh-read;
  - cleanup log-delivery actions;
  - bootstrap tests 35/0;
  - checkov 912/0, run by the orchestrator;
  - expected bootstrap delta: 4 in-place changes.
- **Recommendation:** the human runs `terraform untaint` on the state machine.
- 14-R4 (code-reviewer) returned **APPROVE**: 1 minor and 1 nit to the backlog (`review-report-04-r4.md`). Watch item: a plan-role refresh denied on `logs:*LogDelivery` would mean adding those reads to `plan-extra`.

## D-13 (2026-11-10): apply 4; the dashboard body bug and the Cloud Map perpetual diff

**Evidence (human):** apply 4 (plan `8107c7d…T054242Z`) succeeded, except for `module.stack.module.monitoring.aws_cloudwatch_dashboard.this`.
- **Succeeded:** the SFN update, the ECS services, the Cloud Map replace and the pipeline alarms.
- **The dashboard failed:** `PutDashboard` returned `InvalidParameterInput` with 48 errors, all at `/widgets/7/properties/metrics/0..23`: "Should be array... array of array of strings, optional metricRenderer object as last element". Widget 7's metrics are emitted as objects, not arrays. This is a code bug in `modules/monitoring/main.tf`, around line 360 and in the widget-7 builder.
- **The deposed `neptune1.3` parameter group is still pending deletion,** because apply 4 stopped first.

**Decision (human, verbatim in substance):**
- **Dashboard:** emit each metric row as `["Namespace","Metric",dim...,{opts}]`, or use expression rows correctly. Add a tftest or validation that every widget's metrics entry is a list, and ideally run the body through the CloudWatch dashboard schema rules.
- **Same change: the Cloud Map perpetual-diff fix** from the human's backlog note. `health_check_custom_config {}` forces a replacement on every plan.
- Minimal change, one review.

**Orchestrator notes (not human decisions).**
- 14-I7 (infra-engineer) is complete (`agent-report-24-infra-i7.md`):
  - root cause: the recursive `flatten`, fixed with `concat(...)`;
  - Cloud Map `failure_threshold = 1`;
  - new tftest;
  - dev 70/0, checkov 912/0.
- 14-R5 (code-reviewer) returned **APPROVE**: 1 minor and 2 nits to the backlog (`review-report-05-r5.md`).
- The orchestrator's `git diff` confirms that only the two intended edits changed.
- **Gate for apply 5:** the dev plan shows no change to `aws_service_discovery_service.api`.

## D-14 (2026-11-10): the apply-5 gate failed; the Cloud Map fallback

**Evidence (human):**
- Plan `4985a1f…T064621Z` still shows `module.stack.module.ecs.aws_service_discovery_service.api` "must be replaced", triggered by `+ health_check_custom_config { + failure_threshold = 1 } # forces replacement`.
- **State holds no block, and the configuration adds one.** The provider warns that `failure_threshold` is deprecated (`ecs/main.tf:88`).
- Cloud Map instances right now: 0 (api desired=0).

**Decision (human, verbatim in substance):**
- Use the fallback: `lifecycle { ignore_changes = [health_check_custom_config] }` on `aws_service_discovery_service.api`. Drop the deprecated `failure_threshold`, so the warning goes away.
- Re-review, then the human re-plans. **Gate: 0 lines for `aws_service_discovery_service.api`.**
- The human offered an alternative: waive the gate for this one apply (with 0 instances the delete succeeds, as it did in applies 3 and 4), with the `ignore_changes` fix still needed before api tasks run. The human left the choice to the orchestrator.

**Orchestrator choice:** apply the `ignore_changes` fix now, and **do not waive the gate.**
- It is a one-line change and stops the replacement now.
- With the fix in place, the service is not deleted and re-created, so the registration that S7's api task will use stays stable.
- A waived apply would replace the service once more for nothing.

**Orchestrator notes (not human decisions).**
- 14-I8 (infra-engineer) is complete (`agent-report-25-infra-i8.md`): `health_check_custom_config {}` plus `ignore_changes`. The deprecation warning is gone, and dev 70/0, checkov 912/0.
- 14-R6 (code-reviewer) returned **APPROVE** with 2 nits to the backlog (`review-report-06-r6.md`).
- **Gate:** the human's re-plan shows no change for `aws_service_discovery_service.api`.

**Result (human, 2026-11-10): apply 5 succeeded.**
- Plan `62623449db02…T073114Z`, `plan_sha256 4e5eef78…c3e4a7a0`. **This is the D-14 evidence.**
- The Cloud Map gate held: 0 lines for `aws_service_discovery_service.api`.
- **S4 is complete.** Outputs are at `.ops/dev/62623449db02-20261110T073114Z/contract-outputs.json` and `.ops/dev/outputs.json` (human-local, not read by agents).
- The human resumes at S5.
- **The S4 history: five applies.**
  - Apply 1: `ec2:GetSecurityGroupsForVpc` and the Neptune family (D-10).
  - Apply 2: `servicediscovery:DeleteService` and `states:ValidateStateMachineDefinition` (D-11).
  - Apply 3: the SFN read `ListStateMachineVersions` (D-12).
  - Apply 4: the dashboard body (D-13).
  - Apply 5: the Cloud Map perpetual replace, gate held (D-14).

## D-15 (2026-11-10): S9 fixture load failed at the run loader (snappy native library)

**Evidence (human):** the run loader failed: task `4ca659df…`, **exit 1**. The runbook's case for this was exit 9. The image pull was OK after the retag below. CloudWatch `/scholarchain/dev/bounded/loader`, stream prefix `run-loader`:
- `java.io.FileNotFoundException: /tmp/snappy-1.1.10-…-libsnappyjava.so (Permission denied)`;
- `UnsatisfiedLinkError: no snappyjava in java.library.path: /usr/java/packages/lib:/usr/lib64:/lib64:/lib:/usr/lib`.

- **Call path:** `RunLoaderMain` → `S3RunLoader.planTexts` → `S3VectorsSummaryTexts.read` → `ParquetGraphRowSource` → `ParquetRowDecoder` → the Parquet record reader, at the first snappy page.
- **Likely cause (human):** `readonlyRootFilesystem`, with `/tmp` as a Fargate bind volume owned by root. The container runs as uid 10001, so it cannot write `/tmp`, and snappy-java cannot extract its native library.
- **Second issue:** the loader exits 1, not 9. That is an exit-code mapping gap.

**Decision (human, verbatim in substance):** route to incident-responder. Candidate fixes; pick one, minimal, and compatible with the read-only root:
- **(a)** a writable directory the app user owns (for example a directory in the image owned by 10001 and mounted as a volume, or an ECS volume plus an entrypoint `mkdir`), with `-Dorg.xerial.snappy.tempdir=<that dir>` and `-Djava.io.tmpdir` set through `JAVA_TOOL_OPTIONS`;
- **(b)** check whether `/tmp` is actually mounted at all in the loader task definitions;
- **(c)** a pure-Java Snappy path, if the dependency supports one.

The fix must cover the run, graph and vector loaders **and** the api, which may read Parquet too. Contract and infra tests, plus one review.

**Side notes for the deployment report (human):**
- **Image tag:** the task definitions from apply 5 point at tag `62623449…` (the plan's commit), but `package.sh` pushed `5744d3b…` (HEAD, after a docs-only commit).
  - **The human added tag `62623449…` to the same image** with an ECR `put-image`. The digest became `f399…` because of manifest whitespace; the layers are the same.
  - **This is a manual ECR action outside the scripts.** It must be disclosed in `human-gate.md`.
  - **Backlog:** package before planning, or check that the image tag equals the applied plan's commit.
- **The fixture** was already uploaded to the curated bucket (100 files). Re-runs skip it.
- **Docker on Windows:** the ECR login fails with wincred ("stub received bad data"). The workaround is `DOCKER_CONFIG=~/.docker-ecr` with a dummy auth entry.

**Orchestrator notes (not human decisions).**
- incident-responder (14-INC-01) wrote `docs/incidents/2026-11-10-s9-snappy-native-lib.md`.
  - **Root cause:** every task definition mounts a plain task volume at `/tmp` with `readonlyRootFilesystem`. The Dockerfile declares no `VOLUME`, so Fargate creates the volume root-owned with mode 0755, and uid 10001 cannot write it.
  - **Exit code:** 1 rather than 9, because `UnsatisfiedLinkError` is a `LinkageError` and `NonFatal` treats it as fatal (`LoaderCommon.scala:298`, `ParquetRowDecoder.scala:92`).
  - **Scope:** the api and the worker read no Parquet, but have the same latent `/tmp` issue.
- **The orchestrator verified the Fargate behaviour** in the AWS ECS docs ("Considerations when using bind mounts", https://docs.aws.amazon.com/AmazonECS/latest/developerguide/bind-mounts.html):
  - a `VOLUME` path equal to the `containerPath` has its contents copied into the volume;
  - by default the volume is mode 0755 and owned by root;
  - the permissions can be customised in the Dockerfile (the docs' `chown node` example).
- **The orchestrator chose the fix** (the human delegated the choice in D-15): **`/tmp` owned by `10001:10001` with mode 0700, declared as `VOLUME ["/tmp"]`, in `docker/services/Dockerfile`.**
  - It is tighter than the report's 1777, with no world-writable directory.
  - It needs no Terraform change, covers all four task definitions, and snappy-java and `java.io.tmpdir` already default to `/tmp`.
- **The work orders:**
  - **build-engineer:** the Dockerfile change;
  - **storage-engineer:** map `LinkageError` on the guarded path to exit 9 (class name only).
- **Backlog:** infra-engineer's `-XX:ErrorFile=/tmp/hs_err_%p.log` and the package-then-plan commit check.
- **14-F1 (build-engineer)** is done (`agent-report-26-build-f1.md`): `sbt dockerLocal` EXIT 0, and the local read-only uid-10001 check on a fresh volume passed (owner 10001, mode 0700, write OK).
- **14-F2 (storage-engineer)** is done (`agent-report-27-storage-f2.md`): storage 1523/0, adversarial 128/0, contracts 226/0. **The marker is stale since F2,** so `sbt check` is owed.
- **14-R7 (code-reviewer)** returned **APPROVE** with 2 nits (`review-report-07-r7.md`). All five task definitions mount `tmp` at `/tmp`. **The real proof is the S9 rerun.**

## D-16 (2026-11-10): the post-F2 gate failed on one QuerySpec test

**Evidence (human):**
- `sbt -batch clean check`: **EXIT=1** after 43 minutes. The only failure was `services` `QuerySpec`, 1 of 183; the full-run output was not captured.
- Everything else passed: storage 1523/0, crossModuleTests 1669/0, rag 685/0, spark 106/0, hadoop 154/0, entity resolution 154/0.
- The marker is STALE (`LoaderCommon.scala`, `GraphLoaderMainSpec.scala`).
- A targeted rerun, `services/testOnly scholarchain.services.QuerySpec`, passed 14/14.

**The human's options:**
- (a) rerun the full gate, with output tee'd to `.ops/gate.log`, and accept it if green;
- (b) identify and fix the flaky QuerySpec test first.

The human recommended (a), because S9 is blocked and the stack is billing.

**Orchestrator choice (the human asked for a decision): (a).**
- This is the known QuerySpec 504-timeout timing flake: phase-11 S-10, and seen again in 14-S2's first run. D-15 did not touch `modules/services`.
- To save time, run `sbt -batch check` without `clean`. A clean build is not part of the definition of done, and the tests dominate the run time anyway.
- Keep the machine idle while it runs (no agents, no VS Code, no Metals).
- **Backlog, service-engineer:** make the QuerySpec "504 TIMEOUT only when the request deadline is used up before the run is accepted" test robust to load, the same way m1 fixed `ShellSpec`, and capture its failure message in the next gate log.

**Result (2026-11-11):**
- **The gate rerun was green.** The human's commit `5e7f433` records "D-16 gate green". The orchestrator's `verify-tests-ran.sh --check` gives **FRESH** (marker 2026-11-10 16:04:07), and the tree is clean.
- **S9 PASS (human).**
  - Prepared directory: `fixture-load-dev-5e7f433d5682-20261111T042308Z`; bundle `b6917da3…`.
  - Run loader exit 0 (64 s), graph loader exit 0 (125 s), vector loader exit 0 (64 s); 7 m 06 s in total.
  - The upload was skipped (100 identical objects).
  - Image `5e7f433…`, digest `ba811864…`; task definitions at revision `:5`.
  - **14-INC-01 is resolved:** the app-owned `/tmp` `VOLUME` works on Fargate, as documented.
- The human proceeds to S7.
- **14-INC-01 incident report:** marked RESOLVED by incident-responder (`docs/incidents/2026-11-10-s9-snappy-native-lib.md`). Follow-ups F3 to F9 stay open.

## Note (2026-11-11): cost flag, Neptune Serverless pinned at its maximum

**Evidence (human):**
- Neptune Serverless (min 1, max 4 NCU) has been at **4.0 NCU**. Alarm `scholarchain-dev-bounded-neptune-capacity` is in ALARM, with datapoints at 4.0 from 03:52 to 04:02 UTC, **before the loaders ran**.
- The stack has been up since about Nov 9 19:00 CST. The human is checking Cost Explorer.
- **The human's plan:** finish S8 and S10 quickly, then S11 session cleanup tonight. No idle overnight.

**Orchestrator notes (not human decisions):**
- **Exposure estimate** (list prices from the runbook, not verified): about USD 0.16 per hour at 1 NCU and about USD 0.64 per hour at 4 NCU. If the cluster sat near 4 NCU for most of the roughly 33 hours since apply 2 created it, **Neptune alone is roughly USD 15-21**, plus the rest of the stack at about USD 0.2 per hour.
  - That likely **exceeds the USD 10 per-run placeholder threshold of escalation rule 6**. The human should record it in `human-gate.md` against the budget.
- **Backlog item** (infra-engineer, with incident-responder for the read-only metrics), for the next session:
  - Why does an idle 31-node graph sit at the maximum NCU? Check `ServerlessDatabaseCapacity`, `CPUUtilization`, `BufferCacheHitRatio`, `MainRequestQueuePendingRequests`, `NumOpenCypherRequestsPerSec` and `GremlinRequestsPerSec`, together with the audit log.
  - **Candidates:**
    - readiness or health probes: the api's `/readyz` graph check and the ALB health checks, although the api was at 0 tasks before S7;
    - the alarm or dashboard (these do not query Neptune);
    - Neptune's own warm-up or maintenance on a new cluster;
    - audit-log export.
  - **Whether dev's `max` should drop to 2 NCU.** Lowering a maximum is not a rule-6 increase. It is a Terraform variable change with an in-place `ModifyDBCluster`, applied by the human.
- **Not changed now,** because session cleanup (S11) destroys the Neptune cluster tonight anyway.

## D-17 (2026-11-11): S7/S8 blocked; the api fails to compose

**Evidence (human):**
- The api task exits with code 2 (`ExitConfig`) in a loop: desired=1, running=0.
- The log says only "scholarchain-services: the service could not be composed (1 problem(s))". `Main.scala:99` discards the problem list: the `AwsWiring` branch above it does `problems.foreach(err)`, the `ServiceComposition` branch does not.
- The loaders compose fine with the same image, `5e7f433`.

**Requested:**
1. **Fix:** log each composition problem, redacted with no secret values, in that branch. The `WiringSpec:505` test also asserts the problem text.
2. **Diagnose:** which `ServiceComposition.build` check can fail with the dev environment? The human is comparing its checks with the environment names in api task definition `:5`.

Cost: the stack is at about USD 0.5-0.6 per hour. **Decision needed:** fix tonight, or run S11 cleanup now and redeploy tomorrow.

**Orchestrator routing (not human decisions):**
- **(2) runs first:** a fast read-only diagnosis by an Explore agent. It compares the `ServiceComposition.build` checks with the api environment produced by `infra/terraform/modules/{ecs,stack}` and `environments/dev`.
- **(1) runs in parallel:** service-engineer, 14-S4.
- **Recommendation on timing:** decide after the diagnosis, which takes about 15 minutes.
  - **If the cause is environment or configuration only** (a missing or misnamed variable, fixable in Terraform or tfvars without a new image): fix tonight with plan and apply, then S7.
  - **If it needs an image rebuild** (a code fix): the cycle is gate, commit, package, plan and apply, about 1.5-2 hours. **Run S11 now** and redeploy tomorrow; S9 must then be re-run.

**Diagnosis (Explore agent; the orchestrator verified the source):**
- **Root cause, a code bug:**
  - `AwsWiring.llm` calls `BedrockLlmPort.fromConfig(settings, client, limits)` without `modelVersion` (`AwsWiring.scala:139`);
  - so the port's model version **defaults to the model ID** (`BedrockLlmPort.scala:147,157`), which is `us.amazon.nova-2-lite-v1:0` (`stack/variables.tf:200`);
  - `QueryPlannerAgent.create` (`:363`) and `AnswerSynthesisAgent.create` (`:300`) require `IdSyntax.isVersionToken`, `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$` (`StableIds.scala:92,102`), and **`:` is not allowed**;
  - `ServiceComposition.build` stops at the first `Left`, which explains exactly 1 problem.
- **Why the checks missed it:**
  - the loaders compose no planner or synthesis agent;
  - the spike harness sets its own model version;
  - the unit tests use fake identities.
- **Fix: code in services.** In `AwsWiring`, pass a model version derived from the ID: characters outside `[A-Za-z0-9._-]` become `-`, giving `us.amazon.nova-2-lite-v1-0`. The Bedrock model ID itself is unchanged. The same audit covers the embedding identity `amazon.titan-embed-text-v2:0`.
  - Added to 14-S4 (service-engineer), together with the logging fix.
  - It needs an image rebuild, so **the orchestrator recommends running S11 now** and redeploying tomorrow.
- **14-S4 (service-engineer)** is done (`agent-report-28-services-s4.md`):
  - each composition problem is logged, redacted;
  - `AwsWiring.modelVersionToken` turns `us.amazon.nova-2-lite-v1:0` into `us.amazon.nova-2-lite-v1-0`;
  - a real-ID composition test;
  - services 186/0; contracts plus pipeline and benchmark 282/0.
- **14-R8 (code-reviewer)** returned **APPROVE**: 1 minor and 4 nits to the backlog (`review-report-08-r8.md`).
- **The marker is stale** for the three services files. The human's `sbt check` is owed before the commit.
- **New untracked `reports/`** (seen by the orchestrator in `git status`, 2026-11-11).
  - `reports/deployments/dev-5e7f433d5682-20261111T043533Z.md` and `…T044816Z.md` are the output of the human's S8 `deploy.sh verify` runs.
  - Both are **FAIL**: `api-ecs-stable` waiter exit 255, `api-ecs-desired-running` desired=1 running=0, and the worker at 0 without `--allow-zero-tasks`.
  - The rest PASS: the image digest `ba811864…`, the task-definition image tag equal to the plan commit, and no alarm in ALARM.
  - **These are the D-17 failure evidence.** They belong in the next commit; `reports/deployments/**` is deploy-engineer's tree, written by the script.

**Decision (human, 2026-11-11, verbatim in substance): a plan change for cost.**
- **Tonight:** run the S11 session cleanup, then the D-17 gate unattended overnight (`tee .ops/gate.log`).
- **Tomorrow:**
  1. check the gate;
  2. commit, including `reports/`;
  3. package;
  4. plan and apply the full stack;
  5. reload with S9 (Neptune has no snapshot);
  6. S7, S8, S10 twice, then S11.
- During S11 the human stashed every uncommitted change as `stash@{0}` ("14-S4 + docs during S11"), because `cleanup.sh` refuses a dirty tree. The orchestrator held this entry until the pop.

**Gate result (human, 2026-11-11):**
- `sbt -batch check` **EXIT=0** in 21 m 33 s.
- **Counts, 0 failed in each:** storage 1523; hadoop 154 (or entity resolution); rag 685; spark 106; crossModuleTests 1669; services 186 (including 14-S4).
- **The orchestrator's `verify-tests-ran.sh --check`: FRESH.**
- The stash was popped and committed as **`e33dcc9`**, which holds:
  - 14-S4;
  - 14-I9's bootstrap files;
  - the reports 28, 29, R8 and R9;
  - the incident close-out;
  - `reports/deployments/`.
  
  The tree is clean.
- **14-S4 is accepted** as COMPLETE.

## D-18 (2026-11-11): S11 session cleanup PARTIAL; the cleanup-role fix

**Evidence (human):** S11 session cleanup was **PARTIAL** (report `.ops/dev/cleanup-20261111T061320Z`, human-local).
- **REMOVED: 131 resources.** The interface endpoints, the ALB, the ECS services and the Neptune instance are gone, so there is no more NCU or endpoint billing.
- **Terraform failed:** tf-cleanup was denied `ecs:DeregisterTaskDefinition` on 5 task definitions, so their dependents were skipped. **These remain in state:**
  - the Neptune cluster (available, no instance);
  - its cluster parameter group and subnet group;
  - the Neptune security group;
  - the data subnets;
  - the VPC.
- **The report sections hosted-zones, log-groups and tagged-resources were UNKNOWN,** giving 266 UNVERIFIED. The data tier is kept on purpose.

**Decision (human, verbatim in substance):** the bootstrap IAM fix for the cleanup role (`ecs:DeregisterTaskDefinition`, plus `DeleteTaskDefinitions` if the provider uses it, scoped to `scholarchain-<env>-*`) and the inventory reads. **Tomorrow:** apply the bootstrap, then either re-run the session cleanup or plan and apply the full stack, keeping the cluster.

**Orchestrator notes (not human decisions):**
- **14-I9 (infra-engineer)** is complete (`agent-report-29-infra-i9.md`):
  - **root cause:** `ecs:DeregisterTaskDefinition` has **no resource type**, so the ARN-scoped grant never matched. It moves to its own statement, resource `*` with the Region bound;
  - **the UNKNOWN sections:** `cleanup.sh apply` runs its report as **tf-cleanup**, so a new read-only cleanup `inventory` policy carries the ops-read inventory reads plus ECR describe and list. ops-read is unchanged;
  - **destroy-path audit:** nothing else is missing;
  - bootstrap tests 36/0, dev 70/0, checkov 912/0;
  - **expected bootstrap delta:** 2 add, 1 change, 0 destroy.
- **14-R9 (code-reviewer)** returned **APPROVE** with 2 minors and 2 nits to the backlog (`review-report-09-r9.md`). It confirmed the identity (`cleanup.sh:254,631,671,678`) and that the remaining state is covered.
  - **Watch item:** the Neptune audit log group `/aws/neptune/…` shows as UNEXPECTED, because no cleanup Allow covers it. It needs `--accept-remaining` or a human deletion.
- **The 14-I9 files are committed in `e33dcc9`.** Tomorrow's first step is the bootstrap plan and apply.

## D-19 (2026-11-11): smoke deploy completed (S7 to S11)

**Evidence (human), all from commit `e33dcc9`:**
- **S7 PASS:** plan `e33dcc9…T230438Z`, with `min_capacity` going from 0 to 1.
- **S8 `deploy.sh verify`:** api task definition `:6`, desired=1 running=1, rollout COMPLETED. Every ECS and image check PASS; image `sha256:40bb531f…`.
  - **Only FAIL: `cloudwatch-alarms`,** because `scholarchain-dev-bounded-neptune-capacity` is in ALARM. Serverless NCU spikes to the maximum of 4 after the instance starts and the loaders run; yesterday's hourly average was about 1.6.
  - **Accepted by the human for the smoke test** as a cost and capacity alarm. It is on the backlog.
  - Record: `reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md`.
- **S9 (redeploy):** all three loaders exit 0. The graph is still 31 nodes and 50 edges, pointer `AlreadyCurrent`: the Neptune cluster storage survived the first session cleanup.
- **S10 PASS on the deterministic path** (the D-07 contingency).
  - The runs used `--local-port 18080`, because a local Apache server owns port 8080.
  - **INVALID evidence** (every response was a 404 from the local Apache server): `.ops/dev/smoke-e33dcc9d7520-20261111T233539Z.txt` and `…T234246Z.txt`.
  - **VALID evidence:** `.ops/dev/smoke-e33dcc9d7520-20261111T234703Z.txt` (window 2020-2021) and `…T235001Z.txt` (window 2022-2023).
  - **PASS in both windows:**
    - `healthz` 200, `readyz` 200, `auth-required` 401, `metrics-not-routed` 404;
    - `idempotent-replay` 200 (`Idempotent-Replay: true`), better than the runbook expected;
    - `idempotency-conflict` 409, `missing-idempotency-key` 400;
    - `graph-node` 200;
    - **`graph-neighbors`, count 3 in each window, matching the fixture:** 2020-2021 has Boris `1be54885`, Dario `7aed47d2` and Cleo `93b499e2`; 2022-2023 has Farid `5c2725f2`, D. Testfixture `64cb3a4f` and Elin `ce5a3438`.
  - **FAIL, known D-07 and expected:** `query-answered` ABSTAINED, and `claim-evidence` (no usable evidence ID).
- **S11 COMPLETE** (session directory `.ops/dev/cleanup-20261111T235909Z`).
  - **Cleanup apply OK, 144 destroyed:** the Neptune cluster and instance, the parameter and subnet groups, the VPC, the Cloud Map namespace, the private DNS zone, the state machine, the endpoints, the ALB and ECS.
  - **The 14-I9 fix worked:** the task definitions were deregistered.
  - **Report:** REMOVED=204, REMAINS=135 (the data tier, by design), UNEXPECTED=101.
    - All 101 are stale Resource Groups Tagging API listings. The human verified them directly: demo instance `i-0087d43ef7ba50b94` is gone, `sgr-007f04013622686a1` is NotFound, and there are 0 VPCs, 0 endpoints and 0 ALBs.
- **Evidence archive:** `.ops/evidence/e33dcc9d7520-20261111T235150Z`.
- **The stashes are popped.**

**Backlog (human):**
- **`smoke-test.sh`** should check that the local port is free before opening the tunnel. It reported "port forward is up" while Apache owned 8080.
- **The `neptune-capacity` alarm:** its threshold or evaluation window. Consider a dev maximum of 2 NCU (see the 2026-11-11 cost note).
- **`deploy.sh` writes `outputs.json` minified,** but `sc_json_get` expects it indented. The human re-indented it by hand after each apply.
- **`package.sh` tags the image with HEAD,** while the task definitions use the plan's commit, so any commit in between breaks the pull.
- **Windows:** the ECR login fails with the wincred helper. The workaround is `DOCKER_CONFIG=~/.docker-ecr` with a placeholder auth entry.
- **The cleanup report** should confirm "tagged" leftovers with the service API, or retry after a delay, before calling them UNEXPECTED.
- **ops-read** still lacks `logs:DescribeLogGroups`: log-groups was UNKNOWN in the inventory.
  - **Orchestrator note:** 14-I9 reported that ops-read already holds this action in source (`bootstrap/main.tf`, `ops_inventory_statements`). If the human's inventory ran as ops-read, **live IAM may differ from the source**. Check with a bootstrap plan, which would show drift, then route to infra-engineer.

**Orchestrator routing:**
- **S10b:** deploy-engineer drafts the Phase 14 deployment report from the evidence archive and the two valid smoke files, with no AWS access (D-03 item 4).
- Then the orchestrator prepares `human-gate-draft.md` and `git-add-list.md` for the Phase 14 close.
