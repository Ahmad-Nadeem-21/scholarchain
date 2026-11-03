# Phase 11 decisions log

Assembled by the orchestrator. Each entry quotes the human's own message in the Phase 11 orchestrator session or restates it closely. This file records decisions. It is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-11-02): operating rules carry over; Phase 10 committed; Phase 10 approvals

**Decision (human, verbatim in substance):**

1. The Phase 8 D-02 operating rules carry over unchanged:
   - one code-reviewer pass per phase step; only critical, major and security findings block; minors and nits go to the backlog; re-review only after a major fix;
   - a focus list of 3 to 5 items in each review work order;
   - a targeted `testOnly` plus a probe after every dispatch, and one foreground `sbt -batch clean check` per phase;
   - parallel tracks only for disjoint owners, with at most one sbt/JVM at a time;
   - `docs/integration-contract.md` is the shared cross-track contract, and changes need the human's approval;
   - stop only for reserved decisions, usage limits (no auto-continue), or the gate.
2. **Commit:** Phase 10 is committed as `c404110` ("Phase 10: RESTful microservices (local scope)"), with the hash record `f10064f` ("Phase 10: record commit hash"). At session start, the only untracked path was `infra/`.
3. **Phase 10 approvals** (recorded in `phase-10/human-gate.md`, Ratification):
   - the authentication design is approved, with `/metrics` reachable only inside the VPC and never routed by the load balancer;
   - the question limit is 4000 characters.

## D-02 (2026-11-02): Phase 12a decisions; 12b scope (infra track)

**Context.** `phase-10/agent-report-05-infra-12a.md`: 13 modules, `fmt` and `validate` pass in dev and staging, seven departures from the contract, a blocked secrets module, and no scanner run. `phase-10/decisions.md` D-03 noted that no 12a decision had been received.

**Decision (human, verbatim in substance):**

1. **Cost.**
   - In dev, the interface endpoints go in ONE Availability Zone. Staging may keep two.
   - The endpoints, Neptune and ECS are torn down after every AWS session.
   - infra-engineer reports the estimated hourly cost of a session stack.
2. **Secrets module:** `modules/api_auth`.
3. **Departures 1, 2, 3, 4, 6 and 7 are approved** (`agent-report-05-infra-12a.md`, "Departures from the contract").
4. **Departure 5 is changed.**
   - Dev has NO `prevent_destroy`. The cleanup script destroys everything, with an explicit confirmation.
   - Staging keeps `prevent_destroy`.
5. **Contract amendment** (documentation-engineer, `docs/integration-contract.md`):
   - the vector loader gets `s3:GetObject` on curated objects;
   - Titan is InvokeModel only.
6. **12b scope:**
   - enforce that `/metrics` is never routed by the load balancer;
   - install and run tflint and checkov, and fix or justify each finding;
   - then one code-reviewer pass on `infra/terraform` before it is committed (`infra/` is uncommitted today).
7. **Human actions (outside agent sessions):**
   - confirm that S3 Vectors is available in us-east-1;
   - request Bedrock model access;
   - activate the cost-allocation tags;
   - reconnect the terraform MCP server.

**Orchestrator notes (not human decisions).**
- **Item 4 and Terraform.** A `lifecycle { prevent_destroy }` value must be a literal; it cannot come from a variable. The shared modules are used by both environments, so "dev none, staging kept" needs a structural choice (for example separate protected and unprotected resource blocks selected by `count`, with `moved` blocks, or protection moved out of the shared modules). infra-engineer proposes the mechanism in 12b; it is not decided here.
- **Item 2 and departure 1.** Departure 1 (the secret ARN is a required input) is approved. Item 2 names the path for the module that was blocked in 12a. The orchestrator reads this as: `modules/api_auth` creates the secret container (no value) and outputs its ARN, and departure 1 covers the interim. The path does not match the `Read(**/secrets/**)` deny rule in `.claude/settings.json` (checked read-only). To be confirmed by the human with the 12b plan.
- **Item 7, terraform MCP.** At the start of this session the `terraform` and `aws-api` MCP servers failed to connect (connection closed, timeout).

## D-03 (2026-11-02): answers to the plan questions; go

**Context.** The orchestrator's proposed Phase 11 split and 12b plan, with three questions, reported in-session on 2026-11-02.

**Decision (human, verbatim in substance):**

1. **Load balancer: internal ALB only, no public ingress.**
   - Demo access is through SSM port forwarding.
   - The Phase 15 load generators run as ECS tasks inside the VPC.
   - The access path is documented in the contract.
2. **`api_auth`:** Terraform creates the secret container with no value, and the human sets the value manually. Once it lands, the required-ARN workaround (departure 1) is removed.
3. **Scripts go in 12c,** immediately after the 12b review, with a target of Nov 8. deploy, smoke-test and cleanup are needed for the Nov 14 smoke deploy.
4. **`prevent_destroy` per environment:** infra-engineer proposes the split. An acceptable fallback is none anywhere, with staging protected by `deletion_protection` and bucket policies.
5. **Go.**
   - Phase 11 runs as proposed: 11-0 in parallel with T-A, then T-B, T-C, the repairs, the three-way review, and the loop.
   - The 12b plan runs in parallel.
   - Stop on usage limits.

**Orchestrator routing.** Dispatched in parallel on 2026-11-02 (disjoint owners; only rag-engineer and test-engineer use sbt, under the lock):
- 11-0: rag-engineer;
- T-A: test-engineer;
- 12b-doc: documentation-engineer;
- 12b: infra-engineer.

**D-03 progress.**
- **12b-doc (documentation-engineer):** done (`agent-report-01-docs-12b.md`). Contract amended. Open for the human: whether to bump the version to v2. The changelog's "by the human's order" wording is the orchestrator's work order, not a human decision. Stale text remains in 3.3 and 4.1 (backlog).
- **11-0 (rag-engineer):** done (`agent-report-02-rag-11-0.md`). rag/test 649 passed, 0 failed; scalafmt and LF verified; lock released (orchestrator checked). Agent choice for the human: symbols, `…` and typographic dashes in CONTEXT quotes now become a space (readability only). The independent oracle 1b goes into T-B.
- **T-A (test-engineer):** done (`test-report-01-t-a.md`). 4 new suites, 57 tests: 50 passed, 7 KNOWN DEFECT tests failed. The 11 existing matrix suites: 127 passed, 0 failed.
- **Orchestrator routing after T-A (not human decisions):**
  - **R-D1 (domain-engineer): D-A1 and D-A2.** Same function, same owner. ASCII-only lower-casing, and Unicode whitespace trimmed from the ends. D-A2 was the agent's judgment call; the orchestrator routes it because leading or trailing padding is never meaningful in a DOI. The human may overrule.
  - **R-S1 (spark-engineer): D-A3.** Deduplicate adjacency and drop self-loops in KCore, as its doc comment states. The Bridges community-less edge observation is added to the same dispatch for a look; a fix is made only if it is a precondition gap.
  - **T-B (test-engineer):** dispatched in parallel. Owners are disjoint, and all three share the sbt lock.
  - **O-A1** (spelling-only DOI variants with identical metadata are rejected as a conflict, not merged) is a design question for the human. Nothing is dispatched; the test accepts either outcome.
  - The post-11-0 orchestrator probe is folded into the post-repair probe.
- **R-S1 (spark-engineer):** done for the code (`repair-01-spark-r-s1.md`). sparkAnalytics/test 91 passed, 0 failed. Bridges k is made consistent. The cross-module confirmation was refused by the guard (`unknown-cwd-target`: `cd` was not the first command) and is moved to the orchestrator's probe. Question for the human: a metric version bump (pipeline output is unchanged).
- **R-D1 (domain-engineer):** done (`repair-02-domain-r-d1.md`). core 472/0, entity resolution 153/0 (1 canceled, A7), hadoop 149/0, DOI cross-module suites 22/0. ASCII-only work IDs are unchanged. Question for the human: an ID policy version bump (the agent advises none). The formatter `\u` rewrite recurred (factory backlog).
- **Orchestrator probe after 11-0, R-S1 and R-D1** (2026-11-02, 2:51-2:55 PM, under the lock, released): `sbt -batch "crossModuleTests/testOnly SparkDegenerateGraphSpec SparkKnownGraphAdversarialSpec DoiDuplicateAdversarialSpec DblpTruncationSpec AuthorOrderInvarianceSpec" rag/test` gave EXIT=0.
  - The five T-A and spark suites: 70 passed, 0 failed. All 7 T-A KNOWN DEFECT tests now pass, including the spark cross-module confirmation that the guard had refused in R-S1.
  - rag: 649 passed, 0 failed.
- **12b (infra-engineer):** done except tflint (`agent-report-03-infra-12b.md`).
  - fmt, validate and `terraform test` (22 runs) pass. checkov: 0 failed, 116 skipped with reasons.
  - tflint's install was refused by the guard (`unknown-cwd-target`), so tflint is BLOCKED-ON the human.
  - New departures 8 to 19 go to the human.
  - Side effect for the human: the checkov `pip --user` install downgraded three packages in the Anaconda user site.
- **Orchestrator routing (not a human decision):** the 12b code-reviewer pass is dispatched now, before tflint. Reason: tflint findings are lint-level and would be repaired within the D-02 rules, while the IAM and ingress review is on the Nov 6 critical path. If tflint later produces a change beyond lint, it gets a focused re-review. The human may hold this instead.
- **12b review (`review-report-01-infra-12b.md`):** REQUEST_CHANGES, with 0 critical, 5 major and 10 minor.
  - M1 (apply role escalation), M2 (cleanup role not environment-scoped), M3 (cleanup cannot finish dev teardown), M4 (EMR has no DeleteObject for output commits), M5 (plain HTTP, departure 9).
  - M1, M2 and M4 change IAM. M5 needs a human exception or TLS. All are escalation rule 3, so they go to the human before any repair is dispatched.
  - `.gitignore` already covers `.terraform/`.
- **T-B (test-engineer):** done (`test-report-02-t-b.md`). 4 new suites, 213 tests: 211 passed, 2 KNOWN DEFECT (D-B1). The matrix suites pass, 3 existing fixtures or oracles were updated for the 11-0 contract, and the format check passes.
  - The 11-0 allow-list had broken 10 existing cross-module tests that pinned the old output. The orchestrator's post-repair probe did not run them. Lesson: a probe after a rag display change must include the Phase 9 cross-module suites.
- **Orchestrator routing (not human decisions):**
  - **R-R1 (rag-engineer): D-B1.** U+0903, U+0A83 and U+A4FD survive the allow-list. The fix excludes Indic visarga-type Mc signs and the Lisu tone and punctuation letters, and runs the T-B oracle suite.
  - **T-C (test-engineer)** is dispatched in parallel. The owners are disjoint, and both share the sbt lock.
- **R-R1 (rag-engineer):** done (`repair-03-rag-r-r1.md`).
  - rag: 652 passed, 0 failed.
  - Oracle, DisplayPrecision, EndToEnd, Groundedness and BenchmarkPart2: 382 passed, 0 failed. The D-B1 tests are green.
  - Visarga signs and the Lisu tone letters are excluded, partly through a set derived from the JDK's character names. Its cost and determinism go on the review focus list.
- **T-C (test-engineer):** done (`test-report-03-t-c.md`). 6 new suites, 3 of them RequiresAws and not run. Targeted run: 67 tests, 62 passed, 5 KNOWN DEFECT failed (D-C1, D-C2, D-C4, D-C5).
- **Orchestrator routing after T-C (not human decisions):**
  - **R-R2 (rag-engineer): D-C1.** A semantic outage (exhausted retries, throttling) becomes a typed limitation in the bundle and a "Limitation:" line, like `EMBEDDING_MODEL_MISMATCH`. Basis: CLAUDE.md "Uncertainty stays visible".
  - **S-3 (service-engineer): D-C2.** Retries and per-call timeouts are capped by the remaining request deadline.
  - **R-D2 (domain-engineer): D-C4.** ConfigError messages never echo the value of these keys. The rule may cover every value, with the key name and the reason only.
  - These three are dispatched in parallel. The owners are disjoint, and they share the sbt lock.
  - **D-C5: diagnosis first.** storage-engineer runs a read-only root-cause analysis and returns fix options, with no edits. The likely fixes either change Phase 10 P-3 (session ID = f(principal, key)) or change the documented contract, so the design choice goes to the human.
  - **For the human:** the 3 × 4 = 12 retry product (Phase 10 open item).
- **D-C5 diagnosis (storage-engineer, read-only):** done (`agent-report-04-storage-d-c5-diag.md`).
  - Cause: the session's audit item `(sessionId, "audit#v1")` is put-if-absent and carries the old `expiresAt`. It outlives the replaced session, so the next incarnation's audit write gives ConflictingContent, which is mapped to 409. The answer and bundle are already stored.
  - Recommended option (d): a generation-scoped audit sort key. Storage only. P-3 and D-21 M1 are unchanged, and nothing is overwritten.
- **Orchestrator routing (not a human decision):** **S-4 (storage-engineer): option (d)**, dispatched. It needs no human decision: no approved decision changes and no artifact is overwritten. Option (b) would have needed the human's acceptance of overwrites, so it is not chosen.
  - The audit-step ConflictingContent → 409 mapping goes to the three-way review's focus list (rag and services).
- **R-R2 (rag-engineer):** done (`repair-04-rag-r-r2.md`).
  - rag: 658 passed, 0 failed.
  - Five cross-module suites: 266 passed, 0 failed. The D-C1 test is green.
  - SEMANTIC_CONTEXT_UNAVAILABLE limitation.
  - Open: readiness does not react to a persistent vector outage.
- **S-3 (service-engineer):** done (`repair-05-services-s3.md`).
  - services: 148 passed, 0 failed. The D-C2 test passes (652 ms against the 800 ms deadline).
  - The confirm run has 36 of 37 passing; the remaining failure is the expected D-C5 test.
  - The deadline is a ThreadLocal; the review checks that it propagates to pool threads.
  - Open: async job runs carry no request deadline.
- **S-4 (storage-engineer), first pass:** option (d) is implemented: the audit sort key is `audit#v1#<createdAt>`, and `getAudit` reads the live session first. The caller signatures are unchanged.
  - storage: 1125 of 1126 passed. The 1 failure is the agent's own wrong test.
  - Its fix was refused by the guard (`unknown-cwd-target`: a `cd` after another command, plus a python heredoc). The edit was not applied.
  - **Orchestrator:** this was a command-form refusal, not a permission denial, so the agent was resumed to finish with the Edit tool and plain-`cd`-first commands. The orchestrator does not do the edit itself.
- **R-D2 (domain-engineer):** done (`repair-06-domain-r-d2.md`).
  - core: 478 passed, 0 failed.
  - The config omission and scope contract suites: 18 passed, 0 failed. The D-C4 test is green.
  - services: 148 passed, 0 failed on a rerun. The first run hit the QuerySpec 504 flake under parallel load.
  - No ConfigError echoes any value.
- **S-4 (storage-engineer):** storage done (`repair-07-storage-s4.md`).
  - storage: 1126 passed, 0 failed.
  - D-C5 at `:397` (same body) passes.
  - D-C5 at `:374` (different body after expiry) still gives 409, before synthesis. The suspected cause is the evidence bundle ID: `BundleId.of(queryId, evidenceIds)`, with the query ID unchanged across incarnations. Not confirmed.
  - The fix options touch the core wire contract or P-3, or narrow the contract, so they go to the human after the failing stage is confirmed.
- **Orchestrator combined probe:** started at the end of S-4, under the lock, in the background with a 90-minute timeout. It covers all 7 modules plus the whole crossModuleTests. Expected failure: `ServicesFaultPathsSpec:374` only.
- **Combined probe killed** by Claude Code for low system memory, during `sparkAnalytics/test`. Completed before the kill, all green:
  - core: 478 passed, 0 failed
  - storage: 1126 passed, 0 failed
  - rag: 658 passed, 0 failed
  - services: 148 passed, 0 failed
  - Not reached: spark, entity resolution, hadoop, crossModuleTests.
  - JVMs 50592 (about 1.4 GB) and 52464 (about 3.0 GB) are probably the probe's orphaned sbt and test JVMs. 18648 and 51308 are the known Metals/Bloop JVMs.
  - The orchestrator still holds the lock. Per the D-03 item 1 precedent, the human is asked to stop the orphans; the probe is not restarted unasked.

## D-04 (2026-11-02): probe rerun; D-C5 direction; 12b repair scope; M5 exception

**Decision (human, verbatim in substance):**

1. **JVMs.** The human stopped JVMs 50592 and 52464. The unreached modules (spark, entity resolution, hadoop, crossModuleTests) are rerun in two smaller pieces. The failing stage at `ServicesFaultPathsSpec:374` is to be confirmed.
2. **D-C5 residual.** After the stage is confirmed, the orchestrator brings options. The expected direction is an incarnation-scoped query ID (session ID plus generation), consistent with D-21 ("after retention the key is free") and the S-4 audit-key fix.
3. **12b review repairs (infra-engineer):**
   - **M1:** a permissions boundary required on CreateRole, UpdateAssumeRolePolicy and PutRolePolicy; boundary changes denied; the boundary set on every stack role.
   - **M2:** cleanup and apply deletes scoped by tag or by name.
   - **M3:** the cleanup role can complete the dev teardown.
   - **M4:** DeleteObject on job output prefixes only. documentation-engineer amends contract section 7.4.
4. **M5: a human-ratified exception.**
   - The ALB is internal only (D-03). Access is through SSM port forwarding, which is an encrypted tunnel. The only plaintext hop is inside the VPC.
   - There is no end-to-end TLS.
   - The exception is documented in the contract and the README, and recorded for `human-gate.md`.
5. **Minors.** Fix m1, m2, m3 and m5 (dev skips the final Neptune snapshot). The rest go to the backlog.
6. **Then** one re-review of the 12b repair. Stop on usage limits.

**Orchestrator routing.**
- 12b-R1 (infra-engineer: M1 to M4, m1, m2, m3, m5, plus the README text for M5) and 12b-doc2 (documentation-engineer: contract 7.4 and the M5 exception) are dispatched in parallel. Neither uses sbt.
- The probe rerun is run by the orchestrator in the foreground, one module at a time.

**D-04 progress.**
- **12b-doc2 (documentation-engineer):** done (`agent-report-05-docs-12b-doc2.md`). Contract 7.4 has DeleteObject on the output prefixes only. New section 6.2 holds the M5 exception. Sections 3.3 and 4.1 are aligned.
- **Probe piece 1 (orchestrator, foreground, under the lock):** `sbt -batch sparkAnalytics/test entityResolution/test hadoop/test` gave EXIT=1.
  - spark: 91 passed, 0 failed.
  - entity resolution: 153 passed, 0 failed, 1 canceled (A7).
  - **hadoop: 148 passed, 1 failed.** The failure is `SettingsHygieneSpec:117` "error messages show the value escaped". It pins the old core echo that R-D2 removed, and R-D2 did not run `hadoop/test`. This is a test-contract update, not a hadoop production defect.
  - **R-H1 (hadoop-engineer)** is dispatched to move the test to the no-echo contract and check hadoop for other echoes.
- **Probe piece 2a:** `crossModuleTests/testOnly scholarchain.tests.adversarial.*` is running in the background under the lock (60-minute timeout). Piece 2b (contracts and integration) follows.
- **Probe piece 2a:** done at 5:12 PM in 427 s.
  - 981 run in 48 suites: 980 passed, 1 failed.
  - The only failure is the expected D-C5 residual, `ServicesFaultPathsSpec` test 18 "any body".
  - Every other T-A, T-B and T-C suite and every Phase 9 and Services adversarial suite passes, including the D-C1, D-C2, D-C4 and D-B1 tests.
  - The log names no failing stage.
- **T-D5 (test-engineer):** a diagnostic test that identifies the conflicting write for the D-C5 residual. Dispatched.
- **Probe piece 2b** (contracts and integration) is running in the background under the lock.
- **Probe piece 2b:** done. 482 run in 31 suites: 482 passed, 0 failed. The lock was released.
- **Combined probe result (live tree, 2026-11-02 afternoon):**

  | Block | Passed | Failed | Note |
  |---|---|---|---|
  | core | 478 | 0 | |
  | storage | 1126 | 0 | |
  | rag | 658 | 0 | |
  | services | 148 | 0 | |
  | spark | 91 | 0 | |
  | entity resolution | 153 | 0 | 1 canceled (A7) |
  | hadoop | 148 | 1 | SettingsHygieneSpec:117; R-H1 in progress |
  | crossModuleTests | 1462 of 1463 | 1 | 1463 run (Phase 10: 1128). The failure is the D-C5 residual. |
- **12b-R1 (infra-engineer):** done (`repair-08-infra-12b-r1.md`).
  - M1 to M5, m1, m2, m3 and m5 are fixed. Q1 and Q2 were real apply failures and are fixed too.
  - `terraform test`: bootstrap 5, dev 34, staging 5, all passing. checkov: 0 failed, no new skips.
  - For the human under rule 3: the IAM diff and two EC2 actions scoped by Region only.
  - **12b re-review** (code-reviewer) dispatched, per D-04 item 6.
- **T-D5 (test-engineer):** done (`test-report-04-t-d5.md`). Confirmed:
  - The 409 comes from the evidence-bundle S3 object put-if-absent.
  - `BundleId.of(session ID, evidence IDs)` is the same across incarnations.
  - The two bundles differ only in `semanticContext[0].score`, and the evidence IDs are identical.
  - Per D-04 item 2, the options go to the human.
- **R-H1 (hadoop-engineer):** done (`repair-09-hadoop-r-h1.md`). hadoop: 150 passed, 0 failed. Hadoop's own `posInt`, `posLong` and `runId` echoes were removed too. Open: core `SnapshotLabel.parse` was not checked for an echo.
- **D-C5 options (A: a query ID scoped to the generation, B: a bundle ID scoped to the generation, C: narrow the contract)** went to the human. The orchestrator recommends A. Waiting on the human.
- **12b re-review (`review-report-02-infra-12b-rereview.md`):** REQUEST_CHANGES. 3 major, all security:
  - B1: a tag change defeats the cleanup's tag scoping, including KMS key deletion.
  - B2: the boundary is too broad, so a minted role can terminate EC2 in every Region, read the secret value and launch fleets.
  - B3: EMR in-transit encryption is off, outside the D-04 exception.
- M4 is closed. M1 to M3 are partially closed.
- **Orchestrator:** D-04 ordered exactly one re-review, and this is the second infra round with open majors, so it is escalated to the human (Phase 11 rule "human escalation if the loop does not converge"). Nothing is dispatched.

## D-05 (2026-11-02): D-C5 option A; 12b-R2 scope and accepted residuals; scanners

**Decision (human, verbatim in substance):**

1. **D-C5: option A**, a query ID scoped to the session generation. This is consistent with D-21 and with the S-4 audit-key fix.
2. **Q-f.** There is one account. Staging is code only and is never applied in this account. This is recorded as an operating rule in the README, the contract and `human-gate.md`.
3. **B1.**
   - Condition `kms:UpdateAlias`.
   - Scope `ec2:CreateTags`, `kms:TagResource` and servicediscovery TagResource by Region and by name.
   - The remaining tag-mutation residual is accepted under "staging is never applied".
4. **B2.**
   - Region conditions on the boundary's EC2 actions.
   - GetSecretValue narrowed to the api_auth secret only.
   - The remaining residual is accepted: the apply role is operated only by the human, in the foreground.
5. **B3.** The D-04 plaintext exception is extended to EMR intra-cluster traffic: private subnets, short-lived, single-tenant, bounded. It is documented.
6. **Trust-policy residual.** Accept and document it, unless it reaches resources outside `scholarchain-dev-*`. If it does, report it.
7. **No third full infra re-review.** After the fixes, one scoped check that the B1 and B2 items changed and nothing regressed. All accepted residuals go into the README security section.
8. **Scanners.** checkov through `python -m checkov.main` (3.4.3), and tflint 0.65.0 on PATH. Run both with fmt and validate, then fix or justify the findings.
9. **Then** the Phase 11 three-way review and the loop, then report to the human for the gate. Stop on usage limits.

**Orchestrator routing.**
- **D-C5 option A,** in order:
  1. RD-3 (domain-engineer): a core query-ID function for each generation.
  2. Storage and rag in parallel.
  3. services.
  4. test-engineer inverts the T-D5 diagnostic and confirms the D-C5 tests.
- **12b-R2 (infra-engineer):** B1, B2 and the B3 README text; the residuals and the staging-never-applied rule in the README security section; tflint and checkov. Q-b (Route 53 for Cloud Map) is checked and fixed only if it blocks apply, as was done for Q1 and Q2.
- **12b-doc3 (documentation-engineer):** contract 6.2 scope (B3), and the Q-f operating rule.
- RD-3, 12b-R2 and 12b-doc3 are dispatched in parallel. Only RD-3 uses sbt.

**D-05 progress.**
- **12b-doc3 (documentation-engineer):** done. The orchestrator summarizes it here, with no separate report file.
  - Contract 6.2 now covers the API path and EMR intra-cluster traffic, with conditions, residual risk and scope rows (D-05 item 5).
  - Section 10 has a new row, "Operating rule: one account, staging never applied", citing D-05 items 2 to 4.
  - Changelog entry added. The status stays APPROVED and the version v1; this is the third IAM or security amendment on v1, so the v2 question stays with the human.
  - Link check: PASS.
  - Open, for the human:
    - the changelog row order is not chronological;
    - the line-3 status header does not yet cite D-05;
    - the operating rule for the README is carried by infra-engineer's 12b-R2 (`infra/terraform/README.md`), and `human-gate.md` is the human's.
- **RD-3 (domain-engineer):** done (`agent-report-06-domain-rd-3.md`).
  - core: 484 passed, 0 failed.
  - New core function `QueryId.forIncarnation(sessionId, createdAt)`, giving `qi:v1:<32 hex>`.
- **Orchestrator routing (not human decisions):**
  - **Legacy `qs:` query IDs on `/v1/explain`: refused**, as 404 NOT_FOUND with the same body as an unknown ID. Reason: nothing has been deployed, so no stored record uses a legacy query ID, and accepting two forms would widen the route. The human may overrule.
  - **Core `Validation` tightening** (queryId `nonBlank` → `QueryId.isValid`): backlog. It changes wire acceptance and needs schema and example bumps.
  - **Step 2: S-5 (storage-engineer)** is dispatched first, because it creates the session record and the bundle key. Then rag and services follow in parallel, then test-engineer.
- **12b-R2 (infra-engineer):** done (`repair-10-infra-12b-r2.md`).
  - B1 and B2 are implemented as decided, and the B3 text is updated.
  - Q-b was a real apply blocker and is fixed: Cloud Map needs Route 53 actions.
  - tflint: 44 findings fixed, 0 left. checkov: 0 failed. `terraform test`: bootstrap 7, dev 34, staging 5.
  - The boundary has 60 characters of margin left in the staging worst case.
  - Reported to the human under D-05 item 6: the R6 trust-policy reach goes beyond `scholarchain-dev-*`. A minted role reaches all EC2 in us-east-1, all Neptune clusters, Bedrock and others.
  - New residual R9 for the human: `route53:DeleteHostedZone` reaches every hosted zone in the account.
- **12b scoped check (code-reviewer):** dispatched (D-05 item 7).
- **S-5 (storage-engineer):** done (`repair-11-storage-s5.md`).
  - storage: 1132 passed, 0 failed.
  - The query ID is derived per incarnation, not stored. Bundles, the index and the audit refuse non-`qi:` IDs.
- **Orchestrator routing (not human decisions):**
  - **The explain lookup.** The `qi:` ID is one-way, and `GET /v1/explain/{queryId}` is a course-spec route (spec line 2532), so the route stays keyed by query ID. **S-6 (storage-engineer)** adds a write-once lookup item from query ID to session ID, written at begin, with the session's TTL, plus a `QuerySessions` lookup by query ID. Keying explain by job ID instead would change the spec's route, so it is not chosen. The human may overrule.
  - **R-R3 (rag-engineer)** adopts `Begun.queryId` in the pipeline. It runs in parallel with S-6.
  - **S-7 (service-engineer)** follows both. **T-E (test-engineer)** follows S-7.
- **12b scoped check (`review-report-03-infra-12b-scoped.md`):** REQUEST_CHANGES on F1 only, which is text. B1, B2 and B3 are as decided, with no regressions.
  - F1 (major, text): README R3 gives the state-key mitigation backwards.
  - F2 and F3 (minor): README R6 and R9 accuracy.
  - F4 (minor): test strength, to the backlog.
- **Orchestrator routing:**
  - **12b-R3 (infra-engineer)** fixes F1, F2 and F3 in the README only. F2 and F3 are in the same file, text only, and cheap. The orchestrator then verifies by reading R3, R6 and R9, as the reviewer stated was enough.
  - Open for the human: whether the account is dedicated to ScholarChain (this sets R6 at moderate or major); R9 (the reviewer suggests accepting it); the optional state-key cleanup Deny (an IAM change).
- **12b-R3 (infra-engineer):** done. README text only: R3, R6 and R9 are corrected, and `fmt -check` exits 0.
  - **Orchestrator verification (read-only):** `bootstrap/main.tf:1371-1377` (`ScheduleDeletionOfTaggedKeys`, ScheduleKeyDeletion with `local.cond_tag`) matches the corrected README R3 at line 140: a key must carry a non-environment tag such as `Environment=shared`.
  - F1 is closed. F2 and F3 are corrected in the text. F4 goes to the backlog.
- **S-6 (storage-engineer):** done (`repair-12-storage-s6.md`).
  - storage: 1140 passed, 0 failed.
  - Write-once `query-ref#v1` item, plus `QuerySessions.lookupByQueryId`.
  - S-7 (services) waits for R-R3.
- **R-R3 (rag-engineer):** done (`repair-13-rag-r-r3.md`). rag: 660 passed, 0 failed. The pipeline takes `rec.queryId`. This is an API break for services: `QueryRequest.sessionId` and the new `Replayed` and `StoreFailed` shapes.
- **S-7 (service-engineer):** dispatched. It covers the API responses, ExplainRoute through `lookupByQueryId`, the examples, and the services tests.
- **S-7:** done (`repair-14-services-s7.md`).
  - services: 152 passed, 0 failed.
  - `crossModuleTests` compiles. ServicesFaultPathsSpec: 16 passed, 0 failed. **Both D-C5 tests pass.**
  - Behaviour choices for the human:
    1. `queryId` is null in a 202 before the session begins;
    2. explain of an expired incarnation is 404, not 410, which changes the Phase 10 status mapping for explain;
    3. a sync 409 omits `queryId`.
  - **T-E (test-engineer):** dispatched. It adopts the split in `tests/**`, inverts the T-D5 diagnostic, adds a cross-module test for two incarnations, and runs the whole crossModuleTests in two pieces.
- **T-E interrupted** by an API network error (ENOTFOUND) after its piece 1. Its interim result: "Adversarial: 983 passed, 0 failed".
  - It left the sbt lock held. Only the Metals JVMs (18648, 51308) were alive, so the orchestrator removed the stale lock.
  - The human wrote "continue". T-E was resumed to run piece 2 and send its final report.
- **T-E:** done (`test-report-05-t-e.md`). **crossModuleTests: 983 + 482 = 1465 passed, 0 failed.** No known defect.
  - The T-D5 diagnostic is retired, and the D-C5 regression lives in ServicesIncarnationSpec.
  - The expired-explain expectation (404) is pending the human's decision.
  - **D-C5 is closed.**
- **The Phase 11 test and repair cycle is complete.** All T-A, T-B, T-C and T-D5 defects are repaired:
  - D-A1 to D-A3 and D-B1;
  - D-C1, D-C2, D-C4 and D-C5;
  - the R-H1 follow-up.
- **Next, orchestrator routing:** the three-way review (code-reviewer × 3, read-only, in parallel) per D-03. In parallel, a module probe (core, storage, rag, services, spark, ER, hadoop) under the lock.
- **Module probe after T-E (orchestrator, under the lock, released):** all green.

  | Module | Passed | Failed |
  |---|---|---|
  | core | 484 | 0 |
  | storage | 1140 | 0 |
  | rag | 660 | 0 |
  | services | 152 | 0 |
  | spark | 91 | 0 |
  | entity resolution | 153 | 0 (1 canceled, A7) |
  | hadoop | 150 | 0 |

  Together with T-E's crossModuleTests (1465 passed, 0 failed), **the whole live tree is green.**
- **Three-way review (`review-report-04-phase11-three-way.md`):**
  - Part 1, batch: APPROVE (0 major).
  - Part 2, runtime: REQUEST_CHANGES (1 major).
  - Part 3, cross-cutting: APPROVE, provided the human decides H1 to H3.
- **Orchestrator routing (repair loop, not human decisions):**
  - **Blocking: S-8 (storage-engineer): P2-M1.** The swallowed query-reference write must be repaired at points production actually reaches, and made visible.
  - **Security-class findings routed now** (Phase 8 D-02: security findings block). These are the config echoes D-C4 and R-H1 missed. The human may reclassify them as backlog.
    - RD-4 (domain-engineer): `SnapshotLabel`.
    - R-S2 (spark-engineer): `SparkJobSettings`.
    - R-H2 (hadoop-engineer): `DblpXmlInputFormat`, `BlockingJob`, and the snapshot no-echo test, after RD-4.
  - S-8, RD-4 and R-S2 run in parallel; R-H2 follows RD-4.
  - Then a focused re-review of these repairs, as the Phase 11 loop requires.
  - **Everything else goes to the backlog**, by owner, as listed in the review report.
- **S-8 (storage-engineer):** done (`repair-15-storage-s8.md`).
  - The reference is re-ensured on Replay with any request ID and on the terminal writes. The outcome is returned as `QueryRefStatus`.
  - storage: 1142 of 1143. The 1 failure (`DynamoRunLoaderSpec:381`) pins the old SnapshotLabel message that RD-4 removes.
  - Services adversarial suites: 171 passed, 0 failed.
- **Orchestrator routing:**
  - **R-R4 (rag-engineer):** log and count `queryRef.warning` after begin and after the terminal writes, so P2-M1 is visible in operations. It is dispatched now.
  - **S-9 (storage-engineer):** `DynamoRunLoaderSpec:381` moves to the no-echo contract after RD-4.
  - The agent's choice (flag rather than Left on Replay and terminal paths) is accepted by the orchestrator, because the session change is already committed. It goes on the re-review focus list.
- **R-S2 (spark-engineer):** done. The orchestrator summarizes it here, with no separate report file.
  - **Spark:** 96 passed, 0 failed. scalafmt passes.
  - **Messages that no longer echo values:**
    - `SparkJobSettings`: lines :165, :205, :208, :383, plus :152, a raw upickle exception message the review had missed;
    - `InputDigests`: the configured input paths.
  - **New test:** `SettingsValueHygieneSpec` (5 tests), using a sentinel with a line feed.
  - **Updated test:** `SnapshotLabelSettingsSpec` now expects RD-4's no-echo core message. It is stricter: no value for any label.
  - **Open, for the human:** the `Decoders.scala` reject messages echo input-record fields (data records, not settings). Should D-C4 cover them? Backlog unless the human decides.
  - **Not run:** the new spec was not run against the old code.
- **R-R4 (rag-engineer):** done. The orchestrator summarizes it here, with no separate report file.
  - rag: 666 passed, 0 failed. scalafmt passes.
  - New `QueryRefWarning(sessionId, phase, warning)` and a `QueryPipeline` parameter `onQueryRefWarning`, a no-op by default.
  - The warning is reported at `begin` (Started and Replay), at `recordAnswer` and at `recordFailure`.
  - The answer, status codes and audit are unchanged; tests verify this.
  - New `QueryRefWarningSpec`: 6 tests, using a fault-injecting store.
- **S-9s (service-engineer):** dispatched. It wires `onQueryRefWarning` to a metric and a log line in `ServiceComposition`.
- **RD-4 (domain-engineer):** done. The orchestrator summarizes it here, with no separate report file.
  - core: 487 passed, 0 failed. scalafmt passes. hadoop: 150 passed, 0 failed.
  - **Messages made value-free:**
    - SnapshotLabel (`parse`, `parseSet`, `combine`);
    - InputKind and InputSnapshot;
    - `QueryId.parse` and `forIncarnation`;
    - `normalizeDoi` and the `WorkId.normalize` refusals;
    - six numeric relation messages, exposed by the new digits-only sentinel.
  - The ConfigNoEchoSpec file-layer test now counts its rejections (P1-M7).
  - **Downstream tests that pinned the old text:**
    - entity resolution: `SnapshotLabelCliSpec:95` fails, and `:100` probably does too. ER is now 152 of 153.
    - spark: `SnapshotLabelSettingsSpec` was already updated in R-S2.
    - storage: `DynamoRunLoaderSpec:375-381`, `DynamoManifestSpec:183`, `RunLedgerSpec:128`.
  - **Backlog:** the remaining echoes in core ID refusals (ORCID, OpenAlex, DBLP, person keys, S2). These are data-record identifiers, not configuration, the same class as Spark's `Decoders`. Hadoop's `DblpParseSpec` pins the ORCID text.
- **Orchestrator routing:**
  - **R-E1 (entity-resolution-engineer):** update `SnapshotLabelCliSpec` to the no-echo contract.
  - **S-9 (storage-engineer):** the three storage specs.
  - **R-H2 (hadoop-engineer):** the hadoop echoes plus a snapshot no-echo test.
  - All three are dispatched in parallel, sharing the lock.
- **S-9s (service-engineer):** done. The orchestrator summarizes it here, with no separate report file.
  - services: 154 passed, 0 failed. Services adversarial suites: 171 passed, 0 failed.
  - The hook feeds the metric `scholarchain_query_ref_missing_total{kind}` and a closed log event `query-ref-missing`, with fields `sessionId`, `phase` and `kind` only. The warning text is dropped.
  - P2-m2 is fixed (the comment) and so is P2-n2 (the 400 text is now "not a job ID").
  - The full-rig test depends on the order of the DynamoDB puts.
- **T-F (test-engineer):** dispatched. It covers:
  - the `query-ref-missing` event in the `ServicesFaultLogSpec` closed map;
  - **P3-m1**: tighten the `Phase9Benchmark` audit oracle to the session's incarnation ID. It is a weakened oracle, and it is cheap to fix.
  - a cross-module test of the P2-M1 scenario with a new request ID.
- **S-9 (storage-engineer):** done. storage: 1143 passed, 0 failed. Only the `DynamoRunLoaderSpec` test changed: it is now a no-echo assertion, and printable ASCII is kept. `DynamoManifestSpec` and `RunLedgerSpec` needed no change. No storage main-code echo was found.
- **R-H2 (hadoop-engineer):** done. hadoop: 153 passed, 0 failed. scalafmt passes.
  - These errors no longer include the value:
    - `dblp.record-elements` (it gives the position);
    - `blocking.key-families` (position, plus the list of implemented families);
    - `blocking.max-block-size`;
    - `TeamPairJob max-team-size`.
  - Three new sentinel no-echo tests, including `SettingsReader.snapshot`.
  - The audit of the rest of hadoop found only internal constants and file paths, which are out of scope.
- **R-E1 (entity-resolution-engineer):** done. entity resolution: 154 passed, 0 failed, 1 canceled (A7). scalafmt passes.
  - `SnapshotLabelCliSpec` now asserts no echo. The masked assertion at `:100` is replaced.
  - **The repair went beyond the work order:** 8 more ER CLI and policy messages no longer echo values (`ErCli`, `GoldEvalCli`, `LabelPathGuard`, `MatchPolicy`, including the upickle message). A new feature test covers them.
  - The policy version is unchanged (`er-policy-v2`), since only message text changed.
  - **Backlog:** the record-level diagnostics in `ErIo`, `ErContext` and `Adjudication` are data, not configuration. They fall under the same open question for the human as Spark's `Decoders` and the core ID refusals.
- **T-F (test-engineer):** done.
  - The closed log-event map now includes `query-ref-missing`, with a new test 20.
  - P3-m1: the `Phase9Benchmark` audit oracle now requires the session's own incarnation ID.
  - `ServicesRig` can fail only the reference put.
  - New `ServicesQueryRefSpec` (3 tests): a transient failure is repaired by the terminal write; a persistent failure is repaired by a replay with a new request ID; repeated failures are counted, and `/metrics` still serves.
  - Results:
    - 12 of 12 passed, from the targeted run;
    - `Services*` + BenchmarkPart2: 229 of 229 passed;
    - scalafmtCheck passes;
    - no known defect.
- **The repair loop's code repairs are complete:**
  - S-8, R-R4, S-9s (P2-M1);
  - RD-4, R-S2, R-H2, R-E1, S-9 (config echo);
  - T-F (tests).
- **Next:**
  - a focused re-review of the repair diff (code-reviewer);
  - in parallel, the orchestrator's full probe in pieces under the lock.
- **Full probe, piece 1 (all 7 modules):** EXIT=0.

  | Module | Passed | Failed |
  |---|---|---|
  | core | 487 | 0 |
  | storage | 1143 | 0 |
  | rag | 666 | 0 |
  | services | 154 | 0 |
  | spark | 96 | 0 |
  | entity resolution | 154 | 0 (1 canceled, A7) |
  | hadoop | 153 | 0 |

  Piece 2 (cross-module adversarial) is running.
- **Re-review (`review-report-05-phase11-rereview.md`):** REQUEST_CHANGES, with 0 critical, 0 major and 6 minor.
  - **P2-M1 is closed**, and there are no regressions.
  - Three more config echoes were found:
    - B1: the core `ServicesConfig` relation message;
    - B2: the spark numeric `got $v`;
    - B3: the raw hadoop CLI stage names.
  - B1 to B3 block only because the orchestrator classified config echoes as security-class. Each echo round has found further instances, so the classification goes back to the human (review-report-04 decision 7). Nothing is dispatched.
- **Full probe, piece 2 killed** by Claude Code for low system memory. No suite result was reached. It is not restarted unasked.
  - JVMs 49756 (about 1.3 GB) and 29668 (about 1.3 GB) are probably this probe's orphaned sbt and test JVMs. 18648 and 51308 are Metals/Bloop.
  - The orchestrator still holds the lock. The human is asked to stop the orphans (D-04 precedent).
  - The last complete crossModuleTests results are T-E's 1465 passed, 0 failed, and T-F's targeted 229 passed, 0 failed.
  - **The 12b infra review loop is done**, with no open blocking finding. infra/ awaits the human's decisions (account dedication, R6, R9, the state-key Deny) and commit. Human action: tag the state-bucket key `Environment=shared` if it is customer-managed.

## D-06 (2026-11-02): config echoes B1 and B2 to the backlog; B3 fixed; expired explain 404; contract v2

**Decision (human, verbatim in substance):**

1. **JVMs.** The human stopped JVMs 49756 and 29668. The orchestrator releases the lock.
2. **B1 and B2** are reclassified as backlog. They are numeric values from the operator's own config: not secret and not attacker-controlled.
3. **B3 is fixed now** (hadoop-engineer): escape the CLI stage arguments in the unknown-stages message, with a test that uses a line-feed argument. Targeted test only, no re-review.
4. **Explain of an expired incarnation returns 404:** approved. This changes the Phase 10 mapping ("410 EXPIRED; owner only") for explain. The jobs and evidence routes keep 410 for the owner.
5. **Contract:**
   - bump to `integration-contract-v2`;
   - fix the changelog wording (the version decision came from the orchestrator's work order, not the human);
   - the stale text in 3.3 and 4.1 goes to the backlog.
6. **Then** report to the human for the Phase 11 gate. Stop on usage limits.

**Orchestrator routing.** In parallel:
- R-H3 (hadoop-engineer): B3.
- doc4 (documentation-engineer): contract v2 and the changelog wording.

**D-06 progress.**
- **doc4 (documentation-engineer):** done. The contract is now `integration-contract-v2`.
  - The status line cites phase-11 D-02 to D-06.
  - A new section 6 row, "Identifier semantics": jobId = the session ID; queryId = `qi:v1:`; explain goes through `query-ref#v1`; a legacy `qs:` ID gives 404 (an orchestrator routing decision, labelled as one); an expired explain gives 404 (D-06 item 4); jobs and evidence keep 410.
  - The changelog no longer says "by the human's order".
  - Section 10 no longer claims a human-gate record.
  - Sections 3.3 and 4.1 are untouched (backlog).
  - Link check: PASS.
- **R-H3 (hadoop-engineer):** done.
  - `HadoopPipeline` now escapes the unknown stage arguments with `ConfigText.escape` and lists the valid stages.
  - New `UnknownStageMessageSpec`, whose argument contains LF, CR, NUL and é: the message is printable ASCII and contains the escaped form.
  - hadoop: 154 passed, 0 failed. scalafmt passes. The orchestrator checked that both files have 0 CR bytes, and the lock is free.
  - No re-review (D-06 item 3).
- **Phase 11 is ready for the human's foreground gate.**

## D-07 (2026-11-03): gate attempt 01 does not count; fix and rerun

**Decision (human, verbatim in substance):**
- The gate attempt failed, so it does not count.
- Result: EXIT=1, with 2 failures in crossModuleTests (`SparkUpstreamWireContractSpec`, `ServicesRouteBoundaryContractSpec`). All other blocks are green.
- Find the causes read-only and name the owners. A pinned expectation is updated only if the new behaviour is the decided one; otherwise the code is fixed.
- Dispatch the fixes, then run only the affected suites with testOnly.
- Report to the human for the gate rerun, and record the failed attempt. Stop on usage limits.

**Orchestrator analysis (`gate-attempt-01.md`):**
1. **SparkUpstreamWireContractSpec:177.** R-S2's generic decode message no longer names a missing required key. D-C4 requires the key to be named, so the code is fixed: **R-S3 (spark-engineer)**.
2. **ServicesRouteBoundaryContractSpec:294.** S-9s's `QueryRefWarning` import is not on the justified list. The import is decided behaviour (P2-M1), so the pin is updated: **T-G (test-engineer)**.

Both are dispatched in parallel, with targeted testOnly runs.

**D-07 progress.**
- **R-S3 (spark-engineer):** the code edit is done but not compiled or tested yet. The sbt lock was held, by T-G since 01:00:05, with JVM 11024 running.
  - `SparkJobSettings.parse` names a missing field. The names come from upickle's fixed-format "missing keys" message, filtered to a `KnownKeys` set. A wrong-typed field is named through its trace `jsonPath`, when every segment is a known key.
  - 3 new tests.
  - The agent left a background mkdir waiter. When the lock frees it will resume and run its targeted gate.
  - Risk: it was not confirmed that `TraceException.jsonPath` exists in upickle 4.1.0; if not, it fails to compile. The orchestrator watches for a stale lock if the waiter acquires it without running.
- **T-G (test-engineer):** done. `QueryRefWarning` was added to the `ServiceComposition` justified-import list, with its justification. Nothing else changed.
  - Targeted run of 4 contract suites: 32 passed, 0 failed, including the earlier failure. scalafmt passes, and the orchestrator checked that the file has 0 CR bytes.
  - **Gate failure 2 is fixed.**
- **Lock:** re-taken at 01:02:00, with JVM 43708 active. This is presumably R-S3's waiter followed by its sbt run.
- **R-S3 (spark-engineer):** done. **Gate failure 1 is fixed.**
  - spark: 99 passed, 0 failed. scalafmt main and test pass.
  - `SparkUpstreamWireContractSpec`: 12 passed, 0 failed, including the earlier failure.
  - The four Spark contract specs together: 77 passed, 0 failed.
  - The `TraceException.jsonPath` branch compiles; it was confirmed against the upickle 4.1.0 source.
  - 0 CR bytes, and the lock was released.
- **Both gate-attempt-01 failures are repaired.** The human reruns the foreground gate.

## D-08 (2026-11-03): gate attempt 02 does not count; QuerySpec flake

**Decision (human, verbatim in substance):**

- **The gate attempt failed** (EXIT=1, services QuerySpec 153 of 154), so it does not count. Everything else is green: crossModuleTests 1469/0, spark 99, storage 1143, rag 666, hadoop 154, ER 154.
- **Check read-only:**
  - the failing test and its message;
  - whether any services file or dependency changed since QuerySpec last passed.
- **Run `services/testOnly scholarchain.services.QuerySpec` 3 times.**
  - If it fails intermittently, it is flaky. The owner removes the timing dependence: no wall-clock sleeps or races; deterministic clocks and latches.
  - It is never retried to green, and the assertion is never loosened.
  - If it fails every time, it is a regression, and the code is fixed.
- **Then** report the cause and the fix, and the human reruns the gate. Record attempt 02. Stop on usage limits.

**Orchestrator findings (`gate-attempt-02.md`):**
- The failing test is "504 TIMEOUT only when the request deadline is used up before the run is accepted" (`QuerySpec.scala:212`): it got 200 ANSWERED instead of 504.
- No services file or dependency changed since its last pass, which was S-9s at 21:57.
- Isolated runs: 3 of 3 green (14/14 each).
- **Classified as flaky.** The test uses a wall-clock `Thread.sleep(400)` against a real-time 100 ms deadline.
- **S-10 (service-engineer)** is dispatched.

**D-08 progress.**
- **S-10 (service-engineer):** done. **Test only; no production bug.**
  - Diagnosis:
    - `ApiServer.serve` takes `t0` first, so the deadline covers the body read (`ApiServer.scala:122-138`).
    - The flake had two causes. The test used real time. And the JDK HttpClient can read and sleep on the body stream before the server takes `t0`, so the 400 ms stall happened before the deadline existed, and the request got 200.
  - Fix:
    - A `ServiceClock` wrapper over `PureClock` releases a latch on the server's first `nanoTime()`.
    - The body stream waits on the latch (a 10 s fail-safe, asserted), advances the clock 400 ms, then releases the bytes.
    - All assertions are kept: 504 TIMEOUT, no queryId, planner calls 0.
  - Results: services 154 passed, 0 failed; scalafmt passes; QuerySpec ×3 is 14/14 each time. 0 CR bytes.
  - **Same race class, not fixed:** `ShellSpec.scala:340` uses `Thread.sleep(300)` to occupy the queue slot. A fix needs a server-side hook, so it is reported for the human. `RefreshSpec:125,130` is a timing-sensitive refresh test. The rest are bounded polls.

## D-09 (2026-11-03): fix ShellSpec:340 before the gate rerun

**Decision (human, verbatim in substance):**

- **ShellSpec:340, option (b): fix it first.** The rule is the same as for S-10: remove the timing dependence (a deterministic clock or a latch, no wall-clock sleeps), and never loosen the assertion.
- **Run** `services/testOnly ShellSpec` 3 times, all green.
- **Read-only sweep:** list any other services or rag tests that wait on wall-clock time or sleep. Report them, and fix only if trivial.
- **Then** report to the human for the gate rerun. Stop on usage limits.

**Orchestrator routing:** S-11 (service-engineer) takes ShellSpec and the services part of the sweep. A read-only Explore sweep covers the rag tests in parallel.

**D-09 progress.**
- **rag sweep (read-only):** **no race-prone (A) items** in `modules/rag/src/test/scala`.
  - There is no `Thread.sleep`, no `currentTimeMillis` or `Instant.now`, no latches or awaits, and no polling. Every `RetryPolicy` is `NoWait`.
  - The tests that are about timeouts use injected fake clocks: PathFinderAgentSpec, SemanticContextAgentSpec, the planner `stepClock`, DeterministicRetrievalSpec and PipelineRig.
  - Real-clock defaults (`SemanticContextAgentSpec:34`, `EvidenceFx:160`) sit behind the default 30 s stage budget, and `QueryPipelineSpec:168` always holds by construction. These are benign.
  - Raised for services: the default `SpecSupport.scala:56` rig sets the real stage timeout to 300 ms. This was forwarded to S-11's sweep.
- **S-11 (service-engineer):** done.
  - `ShellSpec` no longer sleeps for 300 ms. The test waits on a latch that is counted down by a queue-depth probe. The probe is a new trailing `ApiServer` parameter, `queueProbe: Int => Unit = _ => ()`: a no-op in production and documented as test-only.
  - The assertion is kept (503 OVERLOADED with its IDs), and a new check confirms nothing extra started (`started == 1`).
  - Results:
    - services: 154 passed, 0 failed; scalafmt passes;
    - ShellSpec ×3: 21 of 21 each time;
    - `crossModuleTests` Services* adversarial and contracts suites: 188 passed, 0 failed.
  - The orchestrator checked that both files have 0 CR bytes.
  - **Services sweep:**
    - The 300 ms stage timeout is only in `ShortTimeouts`, used by 4 specs whose subject is the timeout. The default rig uses the config defaults.
    - The other waits are bounded completion polls or deterministic latches.
    - `RefreshSpec:130` is a negative wait. It cannot fail spuriously and is left in place.
  - **Orchestrator read of `ResilienceSpec:187-192, 294-298`:**
    - Upper bounds of 3000 ms against a 150 ms timeout, and 5000 ms against an 80 ms deadline.
    - A lower bound of at least 100 ms against the 150 ms timeout; load can only lengthen the time.
    - Neither can flake from load. No race-prone items remain.
- **Ready for the gate rerun** (attempt 03).

## D-10 (2026-11-03): gate green; Phase 11 accepted; a standing rule

**Gate attempt 03** (human, foreground; verified by the orchestrator in `gate-final.md`):
- `sbt -batch clean check` gave EXIT=0, with a final `[success]` at 3:31:05 AM and 0 `[error]` lines.
- 4326 succeeded, 0 failed, exactly 1 canceled (A7).
- The marker is FRESH (03:31:04), from this run.

**Decision (human, verbatim in substance):**
1. If green, Phase 11 is accepted. **It is green, so Phase 11 is accepted.**
2. Prepare `human-gate-draft.md` and the git add list, with `infra/terraform` as a separate commit if its scoped check passed. The human commits. The draft covers:
   - the accepted residuals;
   - the M5 and B3 plaintext exceptions;
   - the staging-never-applied rule;
   - gate attempts 01 and 02 and their causes;
   - the backlog.
3. **A standing rule:** a repair that touches messages, routes or wire formats re-runs its contract suites (`crossModuleTests/testOnly scholarchain.tests.contracts.*` for the affected module, plus any suite that pins the changed text) before it reports.

**Orchestrator notes.**
- The rule goes into every work order from now on. Making it part of the agent files is a constitutional change (factory-engineer, then ratification), so it goes on the factory backlog.
- **infra/terraform scoped check:** F1 was fixed by 12b-R3, and the orchestrator verified the README R3, R6 and R9 text against the code. The reviewer stated that this re-read was enough. **So it counts as passed, and infra is a separate commit.** The human's R6, R9 and state-key decisions are still open.

## Session log (orchestrator, not human decisions)

- **Guard refusal, logged and not retried:** a read-only `for` loop of `grep` counts was refused as `opaque-command-head`. The orchestrator used single commands instead.
- **Scanners:** `tflint`, `checkov` and `tfsec` are not on PATH (read-only `which`, 2026-11-02). terraform is at `C:/Terraform`. pip (anaconda) and chocolatey are present.
