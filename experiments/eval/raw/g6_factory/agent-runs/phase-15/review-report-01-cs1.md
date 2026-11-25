# Review report 01: code-reviewer, Phase 15 change set 1 (one pass, read-only)

The orchestrator archived this review from the subagent hand-back (lightly condensed; every finding, severity, location, owner and answer is kept).

Verdict: **REQUEST_CHANGES**. Critical 0, major 2, minor 14, nit 6. Reviewer ran no commands (no Bash); it read working-tree files against D-01 and the agent reports.

## Blocking findings

**M1 (major), owner infra-engineer** (any IAM option needs human security approval, escalation rule 3). `scripts/cleanup.sh:423-445` (`gate_no_running_work`, called from `do_plan` at :481); `infra/terraform/bootstrap/main.tf:802-806` (plan policies), :400-454 (refresh_read). The gate calls `stepfunctions list-executions`; `cleanup.sh plan` runs as tf-plan (`cleanup.sh:100`, :119), which has `states:Describe*` but no `states:ListExecutions` (D-01 item 12 added it only to tf-cleanup and ops-read). On failure the script calls `describe-state-machine`, which succeeds while the stack exists, so the plan dies with "could not list the pipeline executions". Scenario: same-day session teardown under tf-plan is refused every time while the stack is up; the stack idles at ~USD 0.36/h against the never-overnight rule. Fixtures stub the AWS CLI and cannot see this. Fix: (a) run the gate in `apply` (tf-cleanup has ListExecutions) and `inventory` (ops-read has it) only, or (b) human-approved name-scoped `states:ListExecutions` for tf-plan; add a fixture modelling tf-plan AccessDenied on list-executions.

**M2 (major), owner rag-engineer.** `prompts/runtime/answer-synthesis-v5.system.md:24` (and :23); `prompts/schemas/answer-synthesis-output-v3.schema.json:278-283`; `modules/rag/src/main/scala/scholarchain/rag/verify/ClaimVerifier.scala:693`. The v5 prompt says temporalClaims "metricVersion is optional" and the v3 schema allows it, but `ClaimVerifier.SlotsOf(Temporal)` = {metric, value, window, baseWindow, researcherIds} has no metricVersion, so `slotChecks` (:586-588) marks every such claim DECLARATION_INCONSISTENT -> Unsupported (`VerificationRules.scala:66-70`). D-07 regression (v4 prompt did not mention it); untested (fixtures `SynthesisOutputDecodeSpec.scala:29`, `AnswerFx.scala:257` omit it). Scenario: a "since 2015" / temporal-comparison question; greedy Nova copies metricVersion; a correct claim is marked Unsupported; the answer degrades or abstains for a whole question class on real data. Fix: make the three artifacts agree (remove metricVersion from temporalClaims in schema and prompt, or add it to SlotsOf(Temporal) and verify against both cited METRIC items); regression spec (rag) plus a cross-module case (test-engineer).

## Non-blocking (minor)
1. `scripts/cleanup.sh:436-445` (infra): gate can fail open: if both list-executions and describe-state-machine fail for any reason, the second failure is read as "already destroyed". Distinguish StateMachineDoesNotExist; refuse on other errors.
2. CRLF in 13 tests/** Scala files (e.g. PromptInjectionPlannerSpec.scala 1067 lines, Phase9Benchmark.scala 1409, SynthesisReplyAdversarialSpec.scala 934; Phase9Support.scala mixed, 84 CRLF lines) (test-engineer). `sbt check` runs scalafmtCheckAll (`build.sbt:412,425`); `.scalafmt.conf` sets no lineEndings; scalafmt 3.x likely defaults to unix (not verified), so gate 1 would likely fail. `.gitattributes` only normalizes commits. Rewrite as LF before gate 1.
3. `scripts/run-bounded-pipeline.sh:345` (infra): GRAPH_ROWS_PER_FILE accepts any 1-9 digit integer; loader requires [1000, 1000000] (`GraphLoadTuning.scala:113-114,140`; `GraphLoadConfig.scala:29`); fails only after EMR has been paid for. Validate in prepare.
4. `scripts/run-bounded-pipeline.sh:773-791`, :85-87 (infra): settings put with `--if-none-match '*'` before StartExecution; a transient StartExecution failure makes a second `start` refuse at the put, so the documented re-start path is unreachable. Treat an existing object with matching sha256 metadata as uploaded; update the header.
5. Doc drift (infra): `run-bounded-pipeline.sh:69-71` says "at most 10.00" (code enforces 5.00 at :291); `scripts/pipeline-input-template.md` :94 (source-normalize), :109-126 (settings location, ER not a step), :128-138 (no loader entry point) contradict the new template.
6. `infra/terraform/modules/network/main.tf:752-761` (infra): 443 ingress to the EMR service SG from the whole VPC CIDR; least privilege = master and core SGs only (matching egress :763-775).
7. `infra/terraform/bootstrap/main.tf:719-727` (infra; decision human): ReadEmrLogs covers all of `<bucket>/logs/env=dev/*`, including Spark checkpoints (`spark-settings-template.json:20`), wider than D-01 item 12's step logs; without kms:Decrypt it cannot read SSE-KMS objects. Narrow to step-log prefixes or human decides Decrypt.
8. `infra/terraform/bootstrap/main.tf:1532-1537`, :1525-1530 (infra): tf-apply application-autoscaling Deregister/DeleteScalingPolicy and DeleteSecurityConfiguration on `*` Region-bounded (approved D-01 item 12); role description at :1986 still says "no deletes"; consider ARN/tag scoping.
9. `prompts/runtime/answer-synthesis-v5.system.md:30` (rag): "evidenceIds and window are optional" for every limitation code, but the verifier refuses a window except on WINDOW_COVERAGE (`ClaimVerifier.scala:627-628`) and requires it there (:622). test-t1 risk 3 (MISSING_DECLARATION / DECLARATION_INCONSISTENT unreachable from replies) is inaccurate: limitation windows, COAUTHOR with < 2 researcherIds (no minItems; `ClaimVerifier.scala:512`), and TEMPORAL with metricVersion (M2) still reach them.
10. v3 `identityClaims` maxItems 4 (schema :18) vs planner `researcherNames` 16 (planner schema :35) (rag): 5+ named researchers with one identity claim each fails the whole reply.
11. `modules/storage/.../StreamingGraphRun.scala:685-689` vs :348-370 (storage): doc says a changed row count is refused, but pass 2 (`record = false`) never compares counts with the manifest or pass 1. Compare or fix the doc.
12. SparkDriverSafetySpec pins (test-t3) with `KnownNeighbours.scala:53-56,98,115` (spark / test): bound n (<= 200) x windows (<= 1024) x k (<= 100) is ~20.5M driver rows per collect at the ceilings, not driver-safe. Add a validation ceiling on the product (e.g. n x windows x k <= 100k) and cite it in the pin.
13. Root `.gitignore` (build-engineer) does not ignore `*.auto.tfvars`; `bootstrap/variables.tf:79` tells the human to put the budget email in `bootstrap/local.auto.tfvars`: risk of committing personal data and of a dirty tree.
14. `infra/terraform/modules/emr/files/er-step.sh:66` (infra): OUT_URI not checked for `//` (RUN_URI is at :65); fixed staging path `/tmp/er-step.sh`; `mktemp` cleaner.

## Nits
- `GraphLoadTuning.scala:215-218` stale "NOT in the core configuration contract yet" (storage).
- `SparkJobSettings.scala:69` "Every field is required; nothing is defaulted" now stale (spark).
- `SemanticCap.scala:121` `round(sum(double))`: partition-dependent float order can flip ranks only at a .5 boundary (spark).
- `docs/agents.md:361` (A-3): the retained 50% gate (USD 12.50 gross, USD 11.32 already spent) means nearly every Phase 15 AWS action needs explicit approval (informational).
- `docs/agents.md` escalation rule 6 and decision 1 rewritten in place while A-3 says pending; last ratified text only at HEAD (informational).
- `datasets/dataset-manifest.yaml:22` vs :33 wording (dataset).

## Answers
- `infra/terraform/modules/foundation/.terraform.lock.hcl`: commit it (other roots commit lock files; `terraform test` there is a gate). Human stages it.
- CRLF and scalafmt: yes, it can fail gate 1 (minor 2).

## Unverified questions (not findings)
- GRAPH_OUTPUT_ROOT is a pre-run `--param`, but the Spark run ID comes from `RunId.of(manifest)` (`SparkAnalytics.scala:164`): can the human know the loader-size run directory at `prepare` time? Nothing ties GRAPH_OUTPUT_ROOT to LOADER_SIZE (spark, infra, storage).
- aws and java on the emr-spark-8 primary; custom-JAR Hadoop step with Applications=[Spark] (UNVERIFIED).
- Does ResolveCli ignore `_SUCCESS` and other non-data files in recursively copied directories?
- Does the shared interface_endpoint policy permit the EMR cell endpoint's callers?
- extract_sample.py refactor parity with Phase 4 not independently verified.

## Verified as correct
er-step.sh argument handling (no interpolation, 9 args validated and quoted, positional `bash -c`, exit codes propagate, outputs copied back on exit 3); state machine failure routing to TerminateClusterAfterFailure, loaders once; prepare cost guard 5.00 in prepare and start, instance ceiling 5, size/run-id validation, `--param` charset; start settings sha256 bound and re-hashed, uploads never overwrite; no script runs a human-only step; boundary EmrLaunch merge request-tag + Region scoped, DenyStateBucket widening harmless, size asserts in boundary.tftest.hcl:44,1059,1243; ops-read observe EMR tag-scoped, Step Functions name-scoped; no committed email, budget in bootstrap; EMR 8.x security config change; planner v2 closed, flat, strict, grounding unchanged, strict integers; synthesis v3 closed per-kind arrays, >= 1 claim; Nova topK only for Nova (`BedrockLlmPort.scala:198-247`); streamed loader writes nothing before pass 1, pointer compare-and-set, verifyBatches default true, reads filter on prov_runId (`GraphQuery.scala:96-192`); Spark cap order total and deterministic, counts reported, summaryTopK ceiling validated and clamped, maxSummariesPerType in the digest, unknown keys refused; datasets secrets only from env, query strings stripped, hygiene selftest, deterministic nested selection, licences cited with sources; A-3 weakens no floor invariant.
