# Phase 17 review report (P17-RV1, code-reviewer, read-only)

Assembled by the orchestrator from the reviewer's report, 2026-11-29. The reviewer used Read, Grep and Glob on the working tree only. The GitHub MCP was not connected, and the reviewer cannot run git.

**Verdict: REQUEST_CHANGES.** Critical 0, major 2, minor 7, nit 5.

## Verified correct against raw evidence

| Item | Values | Source |
|---|---|---|
| G1 | P/R/F1 1.0000/0.5360/0.6979; unresolved 0.3743, conflict 0.0360; M1 duplicate-DOI clusters 5→2 | `g1_v2_tables.md` |
| G3 | recall@10 graph-only 0.9487; vector-only 0.4503 [0.4035, 0.4999]; rank-fusion 0.8532 [0.8238, 0.8810]; paired +0.4029 [0.3625, 0.4457] | `e_per_mode_type.csv`, `e_paired.csv` |
| G4 | 25 calls, USD 0.05834422 | |
| G5 | OOM at 8g after 426 s, at 12g after 744 s; 5,995,333 candidates | |
| G6 | 73/45/24/4/46 major/85 | |
| G7 | blocks sum to 5,904 tests and 377 suites; 1 canceled; 4073 s | |
| Hadoop on EMR | 928 s; 413,699 candidates; 262,699 pairs | |
| Cost | ledger 0.13159363158; timeline "gross ~28.2 (ceiling 30.06)" | |
| Marker | content matches demo-script R1 | |
| Phase 14 verify | FAIL recorded consistently across docs | |

- **Content required by the prompt:** present, including the verbatim `/clear` disclosure at `final-report.md:57`. Optional components that were not built are stated.
- **Ownership:** clean. Only documentation-engineer files, `reports/releases/` and `docs/agent-runs/phase-17/` changed. No code, test, script, Terraform or constitutional file changed.
- **Changed files:** contain no account ID or ARN.
- **IAM wildcards in Terraform:** standard forms (deny-insecure-transport, KMS root delegation, VPC endpoint scoped by `aws:PrincipalAccount`). Not over-permission.

## Findings

| # | Sev | Class | Owner | Finding |
|---|---|---|---|---|
| 1 | major | DOC | documentation-engineer | The account-ID list in `demo-script.md:12` is incomplete. Steps 5.1 (`:273`, `plan-manifest.env:5`), 5.3 (`:290`, `docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md:13`) and 5.2 (`:285`, exp-s2-scaling `results.md:12`) open files that contain the 12-digit account ID. The ID appears in about 112 tracked files. `limitations.md:104` ("in no other tracked file") is false. |
| 2 | major (latent) | CODE | service-engineer + build-engineer | The services runtime has no logback config. Verified: `build.sbt:288`, `Dockerfile:34`, no services `logback.xml`, and the ECS `awslogs` driver at `infra/terraform/modules/ecs/main.tf:173-178`. A DEBUG line was already seen on the services classpath (`review-report-16.md:16`). **Not CRITICAL now**, because nothing is deployed and any redeploy is human-gated. It is disclosed (`limitations.md` §25). |
| 3 | minor | DOC | documentation-engineer | `README.md:527`, `final-report.md:78` and `deliverables.md:10` claim that `docs/agents.md` still calls A-4 and A-5 "proposed". It does not. Only A-2 is still listed as proposed (`agents.md:162-164`). |
| 4 | minor | DOC | documentation-engineer | Text says the release manifest and agent-report are "pending" or "not yet present", but both exist: `final-report.md:202`, `deliverables.md:11,22,48`, `README.md:445,539,579`. |
| 5 | minor | DOC | documentation-engineer | The evidence-class legend at `demo-script.md:22-24` is stale. |
| 6 | minor | DOC | documentation-engineer | `demo-script.md:39,145` say "66 UNVERIFIED + 1 PENDING". The validator prints UNVERIFIED=65 PENDING=1. |
| 7 | minor | DOC | documentation-engineer | `README.md:229` says step 4 (`sbt check`) was replayed. `:155` and `:568` say it was not. |
| 8 | minor | DOC | documentation-engineer | `limitations.md:219` still lists E as NOT RUN. |
| 9 | minor | DOC | documentation-engineer | `demo-script.md:14,424` present live AWS steps 5.1 (`plan.sh`) and 5.5 (`cleanup.sh inventory`) as allowed up to 2026-11-30. A-4(c) covers only the D-27 final run and the laptop vector activity, so these may need instructor approval. |
| 10 | nit | DOC | documentation-engineer | `limitations.md:309-311` says "to be addressed in Phase 17". It should say disclosed, not fixed. |
| 11 | nit | DOC | documentation-engineer; deploy-engineer | DEBUG-to-CloudWatch is stated as fact at `limitations.md:313`, `demo-script.md:366` and `release-phase17-final.md:229`. Elsewhere it is marked unverified. It should read "would send, on deployment". |
| 12 | nit | DOC | documentation-engineer | `demo-script.md:261` attributes block 8 (868 tests) to rag. g7-v3 blocks carry no module name. |
| 13 | nit | DOC | documentation-engineer | `final-report.md:161` labels 15-INC-01 as AWS-FIXTURE. It is n/a (no data run). `demo-script.md:289` has the same problem. |
| 14 | nit | DOC | documentation-engineer | The smoke lists in `README.md:375` and `api-reference.md:237` omit `graph-node` and `graph-neighbors`. |

## Unverified (questions)

- Does AWS SDK v2 2.55.8 log the SigV4 canonical request (`X-Amz-Security-Token`) at DEBUG over SLF4J, with no bridge needed? If it does, finding 2 is critical on any redeploy. Answering this needs a local DEBUG run (service-engineer or test-engineer).
- Did the Phase 14 image already include logback-classic, and were its log groups destroyed at teardown? Owners: infra-engineer and the human.
- "All 75 commits authored by the human". The reviewer cannot run git.
- Whether g7-v3 covers HEAD. This rests on mtimes only.
- Credit coverage of the laptop activity, and the Bedrock quotas. Both are human statements.
- Whether A-2 is ratified: `docs/agents.md:162-164` lists it as proposed, while CLAUDE.md treats it as in force. Question for factory-engineer.
- The 704-link check. The reviewer sampled about 20 links, and all resolved.

---

# Re-review P17-RV2 (code-reviewer, read-only), 2026-11-29/30

**Verdict: APPROVE.** Critical 0, major 0, minor 3, nit 2.

The reviewer confirmed that all 13 DOC findings in scope (1 and 3 to 14) are FIXED at the cited lines. Finding 11 is fixed in the docs. The release-record line `reports/releases/release-phase17-final.md:229` is still open. That record is immutable, so the line stays as is and is disclosed.

**Finding 1, account-ID check.** No file that the demo script opens or links for display contains the ID. The filtered outputs for step 5.1 (`plan-manifest.env` lines 6 and 13; `apply.log:621`) do not contain it. Steps 5.2 and 5.3 mark the files that contain it as do-not-open. Step 5.5 shows counts only. Step 2.2 uses a filter, and the reviewer judged it safe from the code (`HadoopPipeline.scala:119-132`). The 112-file tally is correct.

**CauseChainSpec.** `CauseChainSpec.scala:17-18` holds the **real** account ID, not a synthetic value. It is used at lines 22, 26, 79 and 96.

| # | Sev | Class | Owner | Finding |
|---|---|---|---|---|
| M1 | minor | DOC | documentation-engineer | `demo-script.md:18,431`: the off-screen `grep -c` check on a `.gz` file returns 0 even when the ID is present. Check the decompressed content, and also check the output of filtered commands and live runs (4.3, 5.1, 5.5). |
| M2 | minor | DOC | documentation-engineer | The demo-script legend labels factory and process evidence FIXTURE (`:27,34,129,137,336-337`). `evidence-classes.md:19` and `evaluation.md:48` use PROCESS. There is also a misquote at `:34`. |
| M3 | minor | CODE | storage-engineer | `CauseChainSpec.scala:17-18` uses the real account ID as a "planted" test value. Fix: a synthetic value plus `sbt check`. |
| N1 | nit | DOC | documentation-engineer | `limitations.md:102,104` and `demo-script.md:14` say `exp-a-smoke.manifest` contains the ID. It does not (0 hits). |
| N2 | nit | DOC | documentation-engineer | `runbook.md:52` omits `SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS`, which the graph smoke checks need. |

Unverified:
- The terminal output of a live step 4.3 run. The bucket name probably embeds the ID, so the human does an off-screen dry run first.
- The contents of `syslog.gz`.
- The full link check. The reviewer sampled it and found no breaks.
- The A-2 "proposed" label (`docs/agents.md:162-164`). This is a question for factory-engineer.

Routing: M1, M2, N1 and N2 go to P17-D4. M3 is code, so under constraint 1 it is disclosed in `docs/limitations.md` and not fixed. Redaction of the 112 files, and of git history, is a human decision.

---

# P17-RV3 (code-reviewer, read-only): RefreshSpec test-only diff, 2026-11-30

**Verdict: APPROVE.** Critical 0, major 0, minor 1 (outside the diff), nit 0.

- **The new wait is a sufficient precondition.**
  - `graph.current()` (`QueryPipeline.scala:395`) runs before `planner.plan` (`:402`), and the only `llm.complete` call is at `QueryPlannerAgent.scala:233`.
  - The early-return and over-budget paths make no call, so the new assert fails clearly instead of passing on nothing.
  - Retries come after the pin. No other component calls `plannerLlm`.
  - Each test gets a new Rig, and `calls` starts at 0.
- **The invariant is tested more strictly than before.** The swap now always happens after the pin. Re-reading `graph.current()` would fail `:94` and `:96-98`, and so would swapping a session that is already held.
- **No visibility or flakiness problem found.**
  - The `AtomicInteger` read is volatile, and the call is counted after the pin in program order.
  - The wait uses `System.nanoTime`, not the ManualClock.
  - The async path has no request deadline.
  - The 10 s bound matches `awaitJob`.
- **Scope:** the change is test-only and touches only this file. The comment is accurate.

| # | Sev | Owner | Finding |
|---|---|---|---|
| 1 | minor | service-engineer | Related latent race in `ExplainSpec.scala:106` and `JobsSpec.scala:33-35`. RUNNING can be seen before `QuerySessions.begin` stores the session. `Jobs.view` then returns RUNNING with `queryId = null` (`Jobs.scala:204,235-237`), so `.json("queryId").str` or the assert would fail intermittently. Fix: wait for a non-null `queryId`, or for `plannerLlm.calls >= 1`. **Not changed**, per the human's instruction to list such tests and leave them alone. |

Unverified:
- (a) `RefreshSpec.scala:76-86` has no try/finally around `gate`. If an assert fails, the worker stays blocked. This only affects the failure path and predates the diff.
- (b) **scalafmt** might want the `while … do` and `Thread.sleep(10)` lines merged into one (the loop at `:131` is on one line), and line 73 is exactly at 100 columns. Only `sbt check` (scalafmtCheck) can confirm this. `testOnly` does not run the format check.
