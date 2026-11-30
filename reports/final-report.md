# ScholarChain final report

Author: documentation-engineer, work order P17-D2, 2026-11-29. Student: Ahmad Nadeem. Phase deadline set by the human: Monday 2026-11-30 23:00 CST. This report invents no result. Every number is copied from a cited file, and a number without a source is marked NOT MEASURED or UNVERIFIED. Evidence labels: **FIXTURE**, **AWS-FIXTURE** (fixture data on real AWS), **REAL-DATA LOCAL** (real `n10000` data on the laptop, including laptop calls to AWS services), **REAL-DATA EMR** ([`docs/evidence-classes.md`](../docs/evidence-classes.md)). Agent and process records are classed PROCESS and sit outside the four data labels. The README is [`README.md`](../README.md), the evaluation is [`docs/evaluation.md`](../docs/evaluation.md), and the deliverable index is [`docs/deliverables.md`](../docs/deliverables.md).

## 0. Honest summary

ScholarChain is a Scala 3 system with Hadoop, entity resolution, Spark, storage adapters, a Graph-RAG runtime and REST services, built by a hub-and-spoke Claude Code agent system with one writing agent per artifact class. What was demonstrated, and with what evidence:

| Claim | Evidence class | What exists |
|---|---|---|
| Hadoop parses and normalizes real DBLP plus enrichment records | REAL-DATA LOCAL and REAL-DATA EMR | six jobs, 413,699 match candidates on `n10000`; EMR step `hadoop-n10000` COMPLETED in 928 s with the same counters |
| Entity resolution produces decisions | REAL-DATA LOCAL | `er-policy-v2` and `er-policy-v3` over 413,699 candidates, label-free statistics only. Real-data precision and recall are **NOT MEASURED** |
| Spark builds the temporal graph and metrics | REAL-DATA LOCAL | 39,655 researchers, 10,104 works (v2), 0 referential-integrity violations in the checks that matter. Spark never ran on EMR |
| Neptune, DynamoDB, ECS API on AWS | AWS-FIXTURE (Phase 14) | graph reads and idempotency checks passed on the synthetic fixture. The LLM query path returned ABSTAINED with no claim evidence IDs |
| S3 Vectors stores and retrieves real embeddings | REAL-DATA LOCAL (laptop JVM, real AWS calls) | 9,862 real-data vectors; 293-query retrieval comparison |
| A runtime query produces an answer with evidence IDs | FIXTURE only | no evidence-backed answer was returned on AWS or on real data on AWS |
| One elastic scale-out and one scale-in measured | REAL-DATA EMR | scale-out measured once, **scale-in not measured** |

The incremental `sbt check` is green at the frozen run g7-v3 (2026-11-29): 5,904 tests run, 0 failed, 1 canceled, 377 suites, 0 aborted. The human's clean-checkout run of 2026-11-30 (`sbt -J-Xmx6g -J-Xss4m clean check` of `b4165c0`) ran 5,904 tests with 1 canceled and 1 FAILED: a services `RefreshSpec` test race, diagnosed as a test flaw; test fixed (test-only, service-engineer, human-authorised 2026-11-30), then verified by a clean-checkout pass of `7a3f2a4` (human, `sbt -J-Xmx6g -J-Xss4m -batch clean check`: EXIT=0, every module 0 failed; log human-local; [`docs/limitations.md`](../docs/limitations.md) section 29). Frozen figures: ([`experiments/eval/g7-v3/results/g7_v3_tables.md`](../experiments/eval/g7-v3/results/g7_v3_tables.md)). The one possible critical finding is open and disclosed, and the human accepted it as a disclosed limitation on 2026-11-30 (no redeploy is planned; it must be fixed before any redeploy): the services image ships no logging configuration ([`docs/limitations.md`](../docs/limitations.md) section 25). No deployment is running.

## 1. Problem

Collaboration questions ("who are this researcher's coauthors, how large are their teams, which community and component are they in, how are two researchers connected") are usually answered by search over papers, not by measured collaboration structure with traceable evidence. Source: [`README.md`](../README.md), "Problem statement and overview".

## 2. Motivation

The course asks for a system that ingests the DBLP XML dump, links it to open enrichment datasets, computes collaboration metrics deterministically, and answers questions with an evidence chain, built and operated through an auditable agentic workflow ([`docs/course-spec.md`](../docs/course-spec.md)). Design choices follow from three rules in [`CLAUDE.md`](../CLAUDE.md): the language model never computes a deterministic metric, ambiguous identities are never silently merged, and every claim traces to evidence.

## 3. Architecture

Build-time flow: dataset manifest, raw S3, Hadoop MapReduce (six jobs), entity resolution, Spark on EMR, loaders into Neptune, DynamoDB, S3 Vectors and ordinary S3. Runtime flow: internal ALB, `api` service, `rag` (planner, resolver, retrieval, evidence bundle, synthesis, claim verifier), storage ports, stores, Bedrock. Module boundaries and store roles are in [`docs/architecture.md`](../docs/architecture.md) (diagrams, Terraform resource map), lineage in [`docs/data-lineage.md`](../docs/data-lineage.md), threats in [`docs/threat-model.md`](../docs/threat-model.md). The sbt modules are `core`, `hadoop`, `entityResolution`, `sparkAnalytics`, `storage`, `rag`, `services` plus the `crossModuleTests` aggregate. Store clients live only in `storage`.

## 4. Implementation

| Area | Where | What was measured |
|---|---|---|
| Datasets | `datasets/` | DBLP snapshot 2026-11-01 plus OpenAlex, ORCID and Crossref; Semantic Scholar is listed but not selected. The dataset validator passes, with 65 UNVERIFIED and 1 PENDING markers (66 in all) and `--strict` failing ([`docs/limitations.md`](../docs/limitations.md) section 6, replayed 2026-11-29) |
| Hadoop | `modules/hadoop/` | [`docs/evaluation.md`](../docs/evaluation.md) section 6.1 |
| Entity resolution | `modules/entity-resolution/` | `er-policy-v2`, `er-policy-v3`; LLM adjudication is off in the bounded run (reason code `llm-disabled`) |
| Spark | `modules/spark/` | [`docs/evaluation.md`](../docs/evaluation.md) section 3 |
| Storage | `modules/storage/` | loaders, ports, spend ledger, quota lock |
| RAG | `modules/rag/`, `prompts/` | planner, claim verifier, offline retrieval |
| Services | `modules/services/` | 11 routes ([`docs/api-reference.md`](../docs/api-reference.md)) |
| Terraform | `infra/terraform/` | `terraform fmt -check` and `validate` replayed 2026-11-29, exit 0 |
| Scripts | `scripts/` | check, package, plan, deploy, smoke-test, bounded pipeline, experiment, archive, cleanup, rollback, verify-raw-evidence |

Optional and unimplemented components are in section 10.

## 5. Agentic workflow

### 5.1 Structure

The main session is the orchestrator. It invokes one of 18 subagents at a time, and subagents never call each other ([`.claude/agents/`](../.claude/agents/), 18 files, counted 2026-11-29). Each artifact path has one writing agent ([`docs/agents.md`](../docs/agents.md)). A PreToolUse hook blocks destructive and human-only commands, a Stop hook refuses completion while tests are stale, and the human ratifies constitutional changes and personally runs `deploy.sh apply`, `cleanup.sh apply` and `cleanup.sh empty-buckets`. All 75 commits in the repository have the human as author (`git log --format=%an`, 2026-11-29): subagents never stage or commit, and the human commits each accepted phase. Phase evidence is under [`docs/agent-runs/`](../docs/agent-runs/README.md).

### 5.2 Disclosure (verbatim, required)

"/clear was sometimes used between phases instead of a full restart; ratified constitutional changes (A-4, A-5, agent files) may not have been reloaded until the full restart on 2026-11-29; those changes only tightened rules."

### 5.3 Agent-generated, repaired, manually edited, human-authored

The spec asks the report to distinguish four classes ([`docs/course-spec.md`](../docs/course-spec.md), "Agent-generated deliverable evidence"). **No per-artifact origin ledger exists, so counts of artifacts in each class are NOT RECORDED.** What the archived evidence does record:

| Class | What is recorded | Source |
|---|---|---|
| Agent-generated and accepted without change | Not countable per artifact. Reviewer verdicts for phases 1 to 15 (regex counts over report text): 73 review files, 45 APPROVE, 24 REQUEST_CHANGES, 4 unparsed. Phase 16 (hand-adjudicated): 15 review files, 10 APPROVE, 5 REQUEST_CHANGES. Combined 88 files, 55 APPROVE, 29 REQUEST_CHANGES (a lower bound) | [`docs/evaluation.md`](../docs/evaluation.md) sections 7.1 and 7.2 |
| Agent-generated and repaired by another agent | Phases 1 to 15: 85 repair files (a lower bound by file naming; phases 14 and 15 have none by that pattern although their reports show repairs). 142 report files with STATUS BLOCKED-ON, of which 11 name another agent (phases 4, 7 and 15). Phase 16: 8 completed v2 repair loops (the loops are recorded in review reports, not `repair-NN` files) | same; [`experiments/eval/g6-v2/results/g6_phase16_tables.md`](../experiments/eval/g6-v2/results/g6_phase16_tables.md) |
| Agent-generated and manually edited (human edits, disclosed) | Phase 1: two (the executable-bit fix, commit `e67dcb6`, and probe-5 test files that were removed and never committed). Phase 15: the hotfix `f75ac42` (removed `TimeoutSeconds` from two Map states so teardown could proceed), and three manual actions in the final run (formatting two files, renaming rehearsal helper scripts to `*.scala.txt`, regenerating the Spark smoke fixture). Phase 16: manual interventions M1 to M6 (the human killed four stale sbt JVMs, stopped two 20g memory runs, aborted one no-op run; a bisect by running was not possible for agents). "Manual changes" items in final human-gate files, an upper bound: 33. The gate files of phases 9 to 15 have no such heading, so their manual interventions are not countable by that method | [`docs/agent-runs/phase-01/human-gate.md`](../docs/agent-runs/phase-01/human-gate.md); [`docs/agent-runs/phase-15/human-gate.md`](../docs/agent-runs/phase-15/human-gate.md); [`docs/evaluation.md`](../docs/evaluation.md) sections 7.1 and 7.2 |
| Human-authored | Prompts (`docs/agent-runs/phase-NN/prompt.md`), decisions (for example Phase 15 `decisions.md`), the gold labels (human-owned: `modules/entity-resolution/gold/labels/` holds 168 pairs; GOLD-SET-V2 labels would also be human-owned, and none were written), human gates and ratifications, commit hashes, the instructor correspondence records | [`docs/agent-runs/`](../docs/agent-runs/README.md); [`docs/agents.md`](../docs/agents.md) |

Other process measures recorded for Phase 16: 22 inaccurate agent claims caught ("not exhaustive") and 14 file-evidenced guard blocks, with no block bypassed. For phases 1 to 15 the regex counts include 1 hook block pasted in a report, 18 manual-action-required entries and 59 candidate "claim caught" lines. These are candidate counts over text, not adjudicated defect rates ([`docs/evaluation.md`](../docs/evaluation.md) section 1.3 states the limits).

### 5.4 Factory notes and process deviations

- **N-a, `crossModuleTests` not run before review.** The Phase 16 v2 change set was approved after per-module tests only. The cause was the orchestrator's work orders, which asked for per-module gates. It then failed in the human's full `sbt check` (cs3: 6 failed tests in `Phase13LoaderPinsContractSpec` and `ServicesRouteBoundaryContractSpec`) and was repaired.
- **N-b, orphaned JVMs.** Agents ran sbt in the background under time limits. When a limit killed the shell, the sbt JVM survived and held the sbt boot lock, and later agents hung. It happened three times by the human's count. The human stopped the JVMs and ran the gates in the foreground. For this reason Phase 17 does not run sbt under an agent.
- **N-c.** `git worktree add` is refused for agents, so bisecting by running the build is human-only.
- **Orchestrator errors caught.** The orchestrator relayed a false claim that a threat-model note had never been written (review-11), guessed that a vector load wrote SDK DEBUG lines (review-16), recorded A-5 as pending after the human recorded it ratified, and omitted review-14 and review-16 findings from a deferral list (review-17 finding 1, corrected). Source: [`docs/agent-runs/phase-16/human-gate-draft.md`](../docs/agent-runs/phase-16/human-gate-draft.md).
- **Constitution text lag (open question for factory-engineer).** `docs/agents.md` records A-4 and A-5 as ratified (checked 2026-11-29; the earlier statement here that it called them "proposed" was wrong). Lines 162-164 of `docs/agents.md` still list A-2 (human-only operational steps) under "Proposed amendments", while `CLAUDE.md` treats those steps as in force.
- **Production code changed during the evaluation phase**, although the original Phase 16 prompt said no production code changes. Each change was human-ordered and reviewed (deviation 5 of the same file).

## 6. Experiments

Detail and tables: [`docs/evaluation.md`](../docs/evaluation.md). Raw results are immutable and checksummed (`bash scripts/verify-raw-evidence.sh`, replayed 2026-11-29: `RESULT PASS`, 44 SUMS files, 1,211 files OK, 0 failed; `--clone`: `RESULT PASS`, 1,210 OK, 1 EXPECTED-MISSING).

| Group | Topic | Class | Status |
|---|---|---|---|
| 1 | Entity resolution | FIXTURE (168 synthetic pairs) and REAL-DATA LOCAL (label-free) | FINAL (reframed). Real-data precision and recall NOT MEASURED |
| 2 | Graph correctness | REAL-DATA LOCAL | COMPLETE for v2 and v3 |
| 3 | Retrieval, Experiment E | REAL-DATA LOCAL | COMPLETE for graph-only (ceiling), vector-only and rank-fusion; runtime `fused` NOT EVALUATED |
| 4 | Answer quality | FIXTURE (a recorded Bedrock spike) | FINAL as-is; 15 of 28 questions run; no human ratings |
| 5 | Performance and elasticity | REAL-DATA EMR (Hadoop only) and REAL-DATA LOCAL | COMPLETE; scale-in and query load not measured |
| 6 | Agentic factory | PROCESS | COMPLETE; regex counts for phases 1 to 15, adjudicated for Phase 16 |
| 7 | Reproducibility | FIXTURE (tests need no AWS) and PROCESS | COMPLETE; g7-v3 frozen (incremental, green). Clean-checkout run 2026-11-30: 1 failed before the test-only fix (RefreshSpec race, limitations section 29); fixed; clean-checkout pass of `7a3f2a4` (human, EXIT=0, every module 0 failed) |

Experiments B, C, D and F were not run. Experiment A ran as the local rehearsal and the one final EMR run. Experiment E ran as described above.

## 7. Results (copied from the evaluation, each with its source)

All tables below are copies of tables in [`docs/evaluation.md`](../docs/evaluation.md), which names the raw or derived files for every figure.

### 7.1 Entity resolution, group 1

Block A (FIXTURE, synthetic, `er-policy-v2` only, a policy-logic check): precision 1.0000, recall 0.5360, F1 0.6979, coverage 0.5267, on the 131 labeled pairs of the 168-pair gold set (row "ALL kinds", [`docs/evaluation.md`](../docs/evaluation.md) section 2.1, source `g1_v2_tables.md`). FP is 0 and TN is 2 in RESEARCHER, so precision is untested on negatives. Gold set size 168 against a target of 200, one labeler, and none of its pairs appear in the real run.

Block B (REAL-DATA LOCAL, label-free): 413,699 decisions over the same candidates.

| Run | ACCEPTED | REJECTED | UNRESOLVED | CONFLICT | Unresolved rate | Conflict rate |
|---|---|---|---|---|---|---|
| v2 | 222,044 | 21,914 | 154,841 | 14,900 | 0.3743 | 0.0360 |
| v3 | 222,062 | 21,914 | 154,841 | 14,882 | 0.3743 | 0.0360 |

Source: [`g1_v2_tables.md`](../experiments/eval/g1-v2/results/g1_v2_tables.md). The probabilistic path leaves 154,756 of 160,928 pairs UNRESOLVED. These counts describe what the policy decided, not whether it was right.

### 7.2 Graph correctness, group 2 (REAL-DATA LOCAL)

v2 run `run:v1:640666acad851b6bff49e24cb06fa7b7`: 39,655 researchers, 10,104 works, 175,807 coauthor rows, 187,640 support rows, 0 violations in the referential-integrity checks that matter. Negative result kept: 5 clusters of works share a DOI and were not merged (15 excess works), found by a provenance audit (finding M1). v3 reduces the clusters from 5 to 2 and excess works from 15 to 6 ([`docs/evaluation.md`](../docs/evaluation.md) sections 3.4 and 3.5).

### 7.3 Retrieval, group 3 (REAL-DATA LOCAL, 293 structural queries, one run)

| Mode | recall@10 | nDCG@10 | MRR |
|---|---|---|---|
| graph-only (ceiling, oracle, not evidence) | 0.9487 | 1.0000 | 1.0000 |
| vector-only | 0.4503 | 0.4908 | 0.5559 |
| rank-fusion `rrf-v1` (exploratory) | 0.8532 | 0.8488 | 0.9199 |

Source: [`e_per_mode_type.csv`](../experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/e_per_mode_type.csv) (confidence intervals are in the evaluation). `rank-fusion` contains the oracle list, so its gain over `vector-only` is partly the oracle's. Every label is structural, with no human label. The `collaboration-path` index holds 0 vectors.

### 7.4 Answer quality, group 4 (FIXTURE spike)

26 of 29 claims VERIFIED, 2 UNSUPPORTED and 1 PARTIALLY_SUPPORTED (all three on question S01, kept as negative results); 11 answered and 4 abstained of the 15 questions the spike ran; 25 calls, USD 0.05834422 ([`g4_answers_final_label.md`](../experiments/eval/g4-final/results/g4_answers_final_label.md)). No human ratings.

### 7.5 Performance and elasticity, group 5

REAL-DATA EMR: Hadoop step 928.2 s COMPLETED; ER step FAILED after 8.2 s (15-INC-03); `CoreNodesRunning` 2 to 3 at 23:40 and 4 at 23:41, `ContainerPending` peak 208; scale-out MEASURED, **scale-in NOT MEASURED**. The EMR capacity plot is [`experiments/eval/results/plots/g5_emr_capacity.png`](../experiments/eval/results/plots/g5_emr_capacity.png). REAL-DATA LOCAL: Hadoop CLI elapsed 132,682 ms at n10000 against 1,777,025 ms at n100000 (ratio 13.39). ER at n100000 failed (v2: String-size error; v3: heap exhaustion at 8g and 12g). Source: [`docs/evaluation.md`](../docs/evaluation.md) section 6.

### 7.6 Reproducibility, group 7

g7-v3: 5,904 tests run, 5,904 succeeded, 0 failed, 1 canceled, 377 suites, 0 aborted; 4073 s, completed 2026-11-29 16:30:56 ([`g7_v3_tables.md`](../experiments/eval/g7-v3/results/g7_v3_tables.md); `sha256sum -c` verified OK on 2026-11-29). The canceled test is unexplained in the excerpt. An older figure of 3,279 tests (2026-11-23) is historical. Phase 14 applies 1 to 4 exited 1 (failed, kept) and the final deployment verify has status FAIL on one check (`cloudwatch-alarms`, accepted by the human for the smoke test).

## 8. Costs

All AWS cost figures are the human's, read from daily Cost Explorer or noted in decision and timeline files. **No billing export is available.**

| Item | USD | Source |
|---|---|---|
| **Gross through 2026-11-29**, Cost Explorer reading by the human (read 2026-11-30 00:34 CST) | **28.99** (Sep 0.64, Oct 0.64, Nov 27.71; 0.64 + 0.64 + 27.71 = 28.99) | Human decision, Phase 17 decisions, 2026-11-30. Not a billing export |
| Credit versus Usage | Credit equals Usage in every month | same |
| Out-of-pocket | **0** | same |
| Historical only: gross recorded through 2026-11-23 | about 28.2 (superseded by the 28.99 reading) | [`docs/agents.md`](../docs/agents.md), amendment A-4; [`docs/agent-runs/phase-16/prompt.md`](../docs/agent-runs/phase-16/prompt.md) item 4 |
| Laptop vector load (Phase 16 v2, ledger) | 0.12762739158 | [`spend-aggregate.json`](../experiments/E/derived/SPEND-v2/spend-aggregate.json) |
| Laptop retrieval, full run and pilot (ledger) | 0.00396624 | same |
| Laptop ledger total, against a cap of USD 0.50 | 0.13159363 (about 0.132), **already included in the 28.99 gross** (human statement) | same; [`docs/evaluation.md`](../docs/evaluation.md) section 4.0 |
| Instructor exception D-27 ceiling | 30.06 gross through 2026-11-30 | [`docs/agents.md`](../docs/agents.md), A-4 |

**Gross figure of USD 28.99.** The human read Cost Explorer on 2026-11-30 at 00:34 CST: gross through 2026-11-29 is USD 28.99 (September 0.64, October 0.64, November 27.71). Credit equals Usage in every month, so out-of-pocket is USD 0. The figure is within the instructor-exception ceiling of USD 30.06. November may adjust slightly as final charges post. The laptop activity (USD 0.132 of the 0.50 cap, from the project's own ledger) is already included in this gross, so it is not added again. Source: the human's Phase 17 decisions of 2026-11-30 (decision 1). It is a human reading, not a billing export; the ledger uses unverified list prices (`LoadPricing.RecordedUnverified.verifiedOn = None`); I did not verify the figure independently.

Cost by major experiment (the spec asks for it), from the files that record one:

| Experiment | USD | Class | Source |
|---|---|---|---|
| Final EMR run (Experiment A, session cap USD 2.00, approved bound USD 1.20) | about 1.00 (human note: "session ~1.00") | REAL-DATA EMR | [`reports/phase-15-results.md`](phase-15-results.md) section 9 |
| Incident 15-INC-01 (S1, partial stack unattended for about 21 h; no result) | about 7.9 (the human's estimate, kept as recorded) | n/a (no data run); session lost | [`docs/incidents/2026-11-18-s1-partial-stack-left-running.md`](../docs/incidents/2026-11-18-s1-partial-stack-left-running.md) |
| Group 4 Bedrock spike | 0.05834422 | FIXTURE | [`docs/evaluation.md`](../docs/evaluation.md) section 5.1 |
| Experiment E vector load and retrieval | 0.13159363 | REAL-DATA LOCAL | ledger above |
| Phase 14 deployment sessions | NOT RECORDED (only list-price estimates exist) | AWS-FIXTURE | [`reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md`](deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md) section 13 |

**Largest cost drivers, as the records show them:** the Phase 14 and Phase 15 stacks (Neptune Serverless, interface endpoints, load balancer) running by the hour, and the 21-hour unattended partial stack of 15-INC-01. The stack was about USD 0.5 to 0.6 per hour by the orchestrator's list-price estimate (Phase 14 D-17), which was not verified. A per-resource cost breakdown does not exist (NOT MEASURED).

**Budget history.** The A-3 limit of USD 25 was exceeded through billing lag (about USD 26.7 gross at 2026-11-21, 15-INC-02 Part B, which is still OPEN). The instructor then approved one final run with up to USD 3 additional (D-27). Amendment A-4 (ratified 2026-11-25) replaced the ceiling with USD 30.06 and the session cap with USD 2.00. After 2026-11-30 only idle storage of the retained data tier is allowed. The retained data tier includes the 9,862 vectors (idle cost about USD 0.003 per month by the ledger estimate).

## 9. Incidents and findings

| ID | What happened | Status | Evidence |
|---|---|---|---|
| 15-INC-01 | The first apply failed on a Step Functions definition (`TimeoutSeconds` on two INLINE Map states). The partial stack ran unattended for about 21 hours. A human hotfix `f75ac42` unblocked teardown. Lessons: validate rendered definitions; a failed apply ends the session | RESOLVED for running resources. Open: stale tagging-API listings, first live proof of the plan-time validation, A-3 follow-up | [`docs/incidents/15-INC-01.md`](../docs/incidents/15-INC-01.md) and the [full report](../docs/incidents/2026-11-18-s1-partial-stack-left-running.md) |
| 15-INC-02 | Session 2 EMR step failed on its argv (`MainClass` as `argv[0]`); the project budget limit was exceeded through billing lag | Part A resolved by evidence (the final run's `hadoop-n10000` COMPLETED). **Part B OPEN**: the named preventive control exists only as a human procedure | [`docs/incidents/15-INC-02.md`](../docs/incidents/15-INC-02.md); [full report](../docs/incidents/2026-11-21-session2-emr-step-argv-and-budget.md) |
| 15-INC-03 | The final-run ER step launched a Java 17 class with the Java 8 PATH default `java` and failed after 8.2 s; Spark, loaders and the AWS query demo never ran | FIXED, NOT RE-VALIDATED ON EMR (no EMR re-check approved) | [`docs/incidents/15-INC-03.md`](../docs/incidents/15-INC-03.md) |
| SF-1 | ER reads its whole input file into one String | Supported by inference only; v2 failure `UTF16 String size is 1294024187` at n100000 | [`docs/evaluation.md`](../docs/evaluation.md) section 6.2 |
| SF-2 | Streaming write of the ER output | Untested: the write path never ran | same |
| SF-3 | Single-JVM `ResolveCli` holds all candidates in memory | Confirmed beyond 12 GB (OOM at 8g and 12g; no 20g data point because two attempts were stopped by the human). Distributed ER is out of scope by human decision, so the integrated run stays at n10000 | same |
| M1 | One paper held as several canonical works (the Mont-Blanc prototype: DBLP, DOI and OpenAlex records), found by the provenance audit; root cause in the ER match policy (`OpenAlexWork` treated as authoritative), not Hadoop or Spark | Diagnosed; `er-policy-v3` reduced duplicate-DOI clusters 5 to 2, did not remove them. 14 DBLP works with only an IEEE Computer Society DOI link have a null `doi` (recorded, not fixed) | [`docs/agent-runs/phase-16/m1-diagnosis.md`](../docs/agent-runs/phase-16/m1-diagnosis.md); [`docs/limitations.md`](../docs/limitations.md) section 21 |
| QuerySpec fragility | The services `QuerySpec` 504 test failed in two full `sbt check` runs (2026-11-27 and 2026-11-28) | FRAGILE test, not a regression; test-only repair; the original failure was never reproduced, so the repair is verified as stable, not as a cure | [`docs/evaluation.md`](../docs/evaluation.md) section 8.2 (G7-2) |
| SSO classpath | The vector load exited 5 at the first `GetIndex` (client-side `SdkClientException`) because the AWS SDK `sso` and `ssooidc` jars were not on the runtime classpath. It happened before any AWS spend | Fixed by adding both at Runtime scope; no build test asserts them (deferred) | same (G7-3) |
| RefreshSpec race (clean-checkout gate) | The human's clean-checkout `sbt clean check` (2026-11-30, `b4165c0`, heap flags) ran 5,904 tests, 1 canceled, 1 failed before the test-only fix: services `RefreshSpec` "a tick that swaps the run while a request is in flight leaves that request on its own run" (line 88: got run `bbbb...`, expected `aaaa...`). Diagnosis (service-engineer, read-only): the test treats job phase RUNNING as "session already pinned", but RUNNING is set before the pipeline pins its graph session, so the test's tick can swap the port first. Test flaw, no production defect found; confidence high that the premise is wrong, medium-high that this is the observed cause; cold-JVM timing inferred. It passed in g7-v3 (117 ms, warm JVM) | FIXED (test-only, service-engineer, human-authorised 2026-11-30), verified by the clean-checkout pass of `7a3f2a4` (human, 2026-11-30, EXIT=0, every module 0 failed). The test now waits (bounded 10 s) for `rig.plannerLlm.calls.get >= 1` before swapping. P17-T2: `RefreshSpec` 6 runs all 6/6 passed; `services/test` 17 suites, 233 succeeded, 0 failed; P17-RV3: APPROVE ([test-report](../docs/agent-runs/phase-17/test-report.md), [review-report](../docs/agent-runs/phase-17/review-report.md)). This is the one code change in Phase 17, an exception to constraint 1 by the human's own decision; no production code changed. Related latent race, disclosed not fixed: `ExplainSpec.scala:106`, `JobsSpec.scala:33-35`. Open: scalafmt not yet checked by `sbt check`; unidentified java.exe PID 51112 for the human. Logs are human-local | [`docs/limitations.md`](../docs/limitations.md) section 29 |
| Orphaned JVMs | See section 5.4 (N-b) | Process finding | [`docs/evaluation.md`](../docs/evaluation.md) section 7.2 |
| Services logging gap | No services `logback.xml`; default DEBUG to stdout would reach CloudWatch on ECS | **UNVERIFIED, possible critical. Accepted by the human as a disclosed limitation (2026-11-30); no redeploy is planned; must be fixed before any redeploy. No deployment is running** | [`docs/limitations.md`](../docs/limitations.md) section 25 |

Deferred code findings of the Phase 16 v2 reviews are disclosed in [`docs/limitations.md`](../docs/limitations.md) section 26. Phase 17 changes no production code.

## 10. Optional or unfinished components (verified against the repository)

| Component | State | Evidence |
|---|---|---|
| OpenSearch | Not implemented; Experiment E has no fourth mode | [`docs/architecture.md`](../docs/architecture.md) section 5 |
| Staging environment | Code only; never applied | [`README.md`](../README.md) |
| Human ratings in group 4 | Not performed | [`docs/evaluation.md`](../docs/evaluation.md) section 5 |
| Real-data ER precision and recall | NOT MEASURED (GOLD-SET-V2 not labelled, human decision 2026-11-29) | [`docs/evaluation.md`](../docs/evaluation.md) section 2 |
| Runtime fused retrieval (`RetrievalMode.FUSED`) | NOT EVALUATED | [`docs/evaluation.md`](../docs/evaluation.md) section 4.0 |
| EMR scale-in | Not measured | [`docs/evaluation.md`](../docs/evaluation.md) section 6.1 |
| Query load test (Experiment D) and Experiments B, C, F | Not run | [`docs/limitations.md`](../docs/limitations.md) section 17 |
| ER and Spark on EMR | Never ran | [`docs/evidence-classes.md`](../docs/evidence-classes.md) |
| Neptune and DynamoDB with real data | Never loaded | same |
| Rollback | No real rollback ever performed | [`reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md`](deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md) |
| Release manifest | A record of repository state and archived evidence exists (no Phase 17 deployment; tag v1.0-final, created by the human at submission; the SHA it points to is recorded in docs/agent-runs/phase-17/commit.txt; the record keeps its own placeholders) | [`reports/releases/release-phase17-final.md`](releases/release-phase17-final.md), [`.json`](releases/release-phase17-final.json) |
| The 30-question benchmark | 28 questions in part 1; target not met | [`docs/limitations.md`](../docs/limitations.md) section 18 |

## 11. Lessons

These are interpretations of the records above, labelled as such.

- A rendered plan that contains "(known after apply)" is unreviewed content. Validate the rendered definition with the service's own validator before apply (15-INC-01).
- Billing lags. In-session estimates understated spend, and a pre-session billed-usage check with a lag allowance should be a tested control, not a human procedure (15-INC-02 Part B).
- Local rehearsal on real data before AWS spend found three defects that fixtures did not (checkpoint size-estimate overflow, a missing optional path, unwired inputs) ([`experiments/A/raw/LOCAL-REHEARSAL/README.md`](../experiments/A/raw/LOCAL-REHEARSAL/README.md)). The EMR argv defect was found only on AWS.
- Fixture success does not predict real-data behaviour: the LLM query path abstained on the fixture, and ER failed at ten times the input.
- A provenance audit of 20 edges found a real identity defect (M1) that ID-level integrity checks could not see.
- Agents running long builds under time limits orphan JVMs. A foreground gate run by the human is more reliable.
- Per-module tests are not a gate: the cross-module contract tests caught pins that per-module runs missed (G7-1).
- A lexical guard has residual bypass classes. The project lists them rather than hiding them ([`docs/agents.md`](../docs/agents.md), "Known limitations of the guard layer").

## 12. Limitations

The full list is [`docs/limitations.md`](../docs/limitations.md) (29 numbered sections) and [`docs/service-limits.md`](../docs/service-limits.md). Principal ones: no real-data answer with evidence IDs on AWS; real-data ER accuracy not measured; ER is single-JVM and fails at 100,000 works; scale-in not measured; mixed-researcher questions are refused; the AWS profile used for laptop work is not least-privilege; prices are unverified; the 9,862 vectors remain in S3 Vectors with no approved vectors-only deletion (C1, C2); the dataset manifest holds 66 unverified markers.

## 13. Threats to validity

- **Labels.** Retrieval relevance labels are structural, built from the same graph rules as the graph-only retriever, so graph-only is an oracle and the scores measure retrieval of structural facts from generated summaries, not semantic search over independent text. No human labels exist.
- **Synthetic gold.** The 168-pair ER gold set is synthetic and overlaps the real run in 0 pairs. Block A is a policy-logic check only.
- **Single runs.** Most results come from one run with no repeat. Confidence intervals in group 3 are bootstrap intervals over queries, not run-to-run variance.
- **Class mixing.** Local and EMR results are different classes and are not compared as equal. Fixture results do not carry to real data.
- **Local-only inputs.** The ER decisions files and Spark parquet trees are local and uncommitted; only their hashes and summaries are frozen, so those tables cannot be recomputed from the repository alone.
- **Code pinning.** The Experiment E run recorded commit `a4d8d71...` from a dirty tree, so that SHA does not pin the code that ran (post-run file hashes support but cannot prove identity).
- **Cost.** The gross figure is a human reading plus a ledger estimate at unverified prices. It is not a billing export.
- **Process counts.** Factory counts for phases 1 to 15 are regex candidates and lower bounds. No per-artifact origin ledger exists.
- **Test counts.** g7-v3 records no commit SHA. Coverage of HEAD is inferred from file times plus an empty `git diff HEAD` ([`docs/agent-runs/phase-17/test-report.md`](../docs/agent-runs/phase-17/test-report.md)). The human runs `sbt -J-Xmx6g -J-Xss4m clean check` from a clean checkout as the independent confirmation. Attempt 1 without the flags failed with `java.lang.OutOfMemoryError` on 2026-11-30; g7-v3 was an incremental `sbt check`, so it does not show clean-build reproducibility ([`docs/limitations.md`](../docs/limitations.md) section 28). Attempt 2 (with the flags) ran 5,904 tests, 1 canceled, 1 FAILED (services `RefreshSpec`, a test race; [section 29](../docs/limitations.md)). That test is fixed (test-only, service-engineer, human-authorised 2026-11-30), and then verified: `sbt -J-Xmx6g -J-Xss4m -batch clean check` on a fresh clone of `7a3f2a4` (human, 2026-11-30) exited 0 with every module 0 failed (per-module counts are in the human-local log `C:/Users/konum/sc-clean2.log`, not in the repository). Attempts 1 and 2 stay as history, and the heap flags are still required (section 28 of limitations, not fixed in the build). This was the one code change in Phase 17, an exception to constraint 1 by the human's own decision. The clean run was in a separate clone, so it did not refresh this repository's test marker. The clean-check logs are human-local.
- **Unverified service limits.** The Bedrock quotas are the human's statement and the raw output is not archived ([`docs/service-limits.md`](../docs/service-limits.md)).
