# ScholarChain

> **Final README for Phase 17 (documentation-engineer, work order P17-D2, 2026-11-29).** Measured results are in [docs/evaluation.md](docs/evaluation.md) and [reports/final-report.md](reports/final-report.md), and are linked from here, not restated. The human supplied the university email, course, repository URL and tag name on 2026-11-30; the demonstration video link remains PENDING. **NOT MEASURED** means no archived result exists. **UNVERIFIED** means the repository did not let the author confirm the fact. Evidence labels used everywhere: **FIXTURE**, **AWS-FIXTURE**, **REAL-DATA LOCAL**, **REAL-DATA EMR** ([docs/evidence-classes.md](docs/evidence-classes.md)).

## Identity

| Field | Value |
|---|---|
| Project | ScholarChain: scholarly collaboration intelligence (Scala 3, Hadoop MapReduce, Apache Spark, AWS, Graph-RAG) |
| Student | Ahmad Nadeem (individual submission; the instructor's announcement that the project is individual is UNVERIFIED in the repository) |
| University email | anade7@uic.edu (supplied by the human, 2026-11-30) |
| Course | CS441 (Fall 2026), University of Illinois Chicago (supplied by the human, 2026-11-30) |
| Repository | https://github.com/Ahmad-Nadeem-21/scholarchain (private; instructor and TA access granted by the human) |
| Deadline | The human set Monday 2026-11-30 23:00 CST for Phases 16 and 17 ([docs/agent-runs/phase-17/prompt.md](docs/agent-runs/phase-17/prompt.md), [phase-16 prompt](docs/agent-runs/phase-16/prompt.md)). The spec's own date is Wednesday, November 25, 2026, 11 PM CST (`docs/course-spec.md:3006`) |
| Submitted tag and commit | tag v1.0-final, created by the human at submission; the SHA it points to is recorded in docs/agent-runs/phase-17/commit.txt |
| Final report | [reports/final-report.md](reports/final-report.md) |
| Complete deliverable index | [docs/deliverables.md](docs/deliverables.md) |
| Demonstration video | https://www.youtube.com/watch?v=ApI2ZHGI9sA. The script is [docs/demo-script.md](docs/demo-script.md). |
| Deployed application | None is running. The stack was torn down after the Phase 14 and Phase 15 sessions, and it is internal-only (no public ingress), so a public link is not expected. |

## Contents

1. [Problem statement and overview](#problem-statement-and-overview)
2. [Architecture summary](#architecture-summary)
3. [Agentic workflow summary](#agentic-workflow-summary)
4. [Prerequisites and environment variables](#prerequisites-and-environment-variables)
5. [Format, compile, test, package](#format-compile-test-package-no-aws)
6. [Bounded local exercise](#bounded-local-exercise-no-aws)
7. [Agent catalog](#agent-catalog)
8. [Reproducing the agentic workflow](#reproducing-the-agentic-workflow)
9. [Reproduce the cloud steps](#reproduce) (existing section, below)
9a. [Bounded data-run path](#bounded-data-run-path)
10. [Terraform commands](#terraform-commands)
11. [API query examples](#api-query-examples)
12. [Experiment reproduction](#experiment-reproduction)
13. [Cleanup](#cleanup)
14. [Known limitations](#known-limitations)
15. [Deliverable index](#deliverable-index)
16. [Replay record for this README](#replay-record-for-this-readme)

## Problem statement and overview

Research collaboration questions ("Who are this researcher's coauthors, how large are their teams, which community and component are they in, and how are two researchers connected?") are usually answered by search tools that return papers, not by measured collaboration structure with traceable evidence. ScholarChain answers them from a temporal weighted coauthorship graph built over the DBLP XML dump linked to open enrichment datasets (OpenAlex, ORCID and Crossref in the manifest; Semantic Scholar is listed but not selected). Collaboration metrics are computed deterministically by Spark and stored in graph and key-value stores. A language model only plans the question and words the answer. It never computes a metric, and every claim in an answer carries evidence IDs that a verifier checks against stored evidence. Where the evidence is missing or the name is ambiguous, the system abstains and says so. The code and contracts behind each statement are linked in the sections below. **What was and was not demonstrated:** the Hadoop stage ran on real data both locally and on EMR; entity resolution and Spark ran on real data only on a laptop; Neptune, DynamoDB and the API ran on AWS only with a synthetic fixture; 9,862 real-data vectors were loaded into S3 Vectors from a laptop and a retrieval comparison was run over them. No real-data answer with evidence IDs was produced on AWS. The details and the evidence labels are in [docs/evidence-classes.md](docs/evidence-classes.md) and [reports/final-report.md](reports/final-report.md).

ScholarChain is a scholarly collaboration intelligence system built with Scala 3, Hadoop MapReduce, Apache Spark, AWS and Graph-RAG. It ingests the DBLP XML publication dataset and links it to open scholarly enrichment datasets. Hadoop MapReduce on EMR parses, normalizes, blocks, joins and expands coauthor pairs. Spark on EMR builds a temporal weighted coauthorship graph and computes collaboration metrics. Results load into Neptune, DynamoDB, ordinary S3 and S3 Vectors. Runtime agents answer collaboration questions with evidence-backed explanations through REST microservices on ECS Fargate. (Source: [CLAUDE.md](CLAUDE.md), "Project identity".)

The repository was built by a Claude Code agent system with one writing agent per artifact class. The ownership map is [docs/agents.md](docs/agents.md). Cross-track names, ports, environment variables and IAM actions are in [docs/integration-contract.md](docs/integration-contract.md).

This README restates only a few measured numbers, each next to its source. The measured results are in [docs/evaluation.md](docs/evaluation.md) (groups 1 to 7) and the cost, incident and process account is in [reports/final-report.md](reports/final-report.md).

## Architecture summary

Full diagrams, store roles and the Terraform resource map are in [docs/architecture.md](docs/architecture.md). Provenance per stage is in [docs/data-lineage.md](docs/data-lineage.md). The threat model is [docs/threat-model.md](docs/threat-model.md).

```
BUILD TIME (batch; data moves one way, stages exchange S3 data and never code)

 dataset manifest           raw S3            Hadoop MapReduce           curated S3
 (datasets/*)  --------->   (raw bucket) ---> parse, normalize, block, -> (curated bucket)
 DBLP + OpenAlex,                             join, team + coauthor-pair
 ORCID, Crossref                              expansion (EMR cluster H)  entity resolution (cluster H)
                                                                               |
                                                                               v
                                       Spark on EMR (cluster S): temporal weighted coauthorship
                                       graph, P/C/T/A/M/W metrics, components, communities,
                                       bridges, k-core, paths, semantic summaries
                                                                               |
                         loaders (ECS one-off tasks: run, graph, vector)       v
                         Neptune (graph) | DynamoDB (run/audit/idempotency) | S3 Vectors (semantic tier) | ordinary S3

RUNTIME (ECS Fargate, internal ALB, no public ingress)

 client --> internal ALB (/v1/*, /healthz, /readyz) --> api service (modules/services)
        --> rag (planner, resolver, retrieval fusion, synthesis, claim verifier)
        --> storage ports --> Neptune (read-only) | DynamoDB | S3 Vectors | S3
        (worker and embedder services drain the SQS embedding queue; model calls go to Bedrock)
```

Why each technology is there, with its limits, is argued in the [final report](reports/final-report.md). The module boundaries are fixed in [CLAUDE.md](CLAUDE.md) ("Module layout and dependency boundaries"): `core` has no internal dependency, `hadoop`, `sparkAnalytics` and `services` are deployable leaves, and store clients live only in `storage`.

## Agentic workflow summary

The main Claude Code session is the **orchestrator**. It decomposes human intent into work orders and invokes **one subagent at a time**. Subagents never call each other. There are **18 subagents** (one file each under `.claude/agents/`), and each artifact path has **exactly one writing agent** ([docs/agents.md](docs/agents.md), "Ownership map"). Reviewer-class agents have no write tools. `sbt check` is the definition of done, and a Stop hook refuses completion while sources are newer than the test marker. A PreToolUse hook (`.claude/hooks/guard-dangerous.sh`) blocks destructive and human-only commands. Humans ratify constitutional changes, approve every plan checksum and cost threshold, and personally run `deploy.sh apply`, `cleanup.sh apply` and `cleanup.sh empty-buckets`. Every phase leaves evidence under [docs/agent-runs/](docs/agent-runs/README.md) (prompt, agent report, review and test reports, human gate, repair records, commit hash). Manual edits are disclosed there. Phase 15 includes one: the human hotfix `f75ac42` ([incident report](docs/incidents/2026-11-18-s1-partial-stack-left-running.md)).

Project slash commands (each routes through the orchestrator): `/deploy` and `/run-pipeline` go to deploy-engineer, `/rollback` to deploy-engineer during an active deployment and to incident-responder otherwise, `/incident` to incident-responder, `/experiment` to experiment-engineer ([.claude/commands/](.claude/commands/)).

Factory evaluation numbers (reviewer verdicts, repair loops, blocked actions, manual interventions) are in [docs/evaluation.md](docs/evaluation.md) section 7 (group 6), with the limits of the regex counts stated there. The process account, including the disclosure about session restarts, is in [reports/final-report.md](reports/final-report.md).

## Prerequisites and environment variables

### Local software

| Tool | Version | Source | Version on the author's machine, 2026-11-29 (re-read; unchanged) (read-only version command) |
|---|---|---|---|
| Claude Code | 2.1.285 (the version on the author's machine; the version recorded for replay is in [docs/tool-versions.md](docs/tool-versions.md)) | [docs/tool-versions.md](docs/tool-versions.md) | `claude --version`: 2.1.285 (replayed 2026-11-29) |
| JDK | 17 (`Versions.javaRelease`) | `project/Versions.scala` | Temurin 17.0.20.1 |
| sbt | 1.10.11 | `project/build.properties` | launcher script 2.0.9 (`sbt --script-version`) |
| Scala | 3.3.6 | `project/Versions.scala` | pinned by sbt |
| sbt heap for a clean (cold) build | `sbt -J-Xmx6g -J-Xss4m clean check` | [limitations section 28](docs/limitations.md) | The repository sets no sbt heap (no `.jvmopts`, no `.sbtopts`; `SBT_OPTS` was empty). A cold `sbt -batch clean check` of `b4165c0` failed with `java.lang.OutOfMemoryError: Java heap space` (human, 2026-11-30, attempt 1). Incremental `sbt check` has not hit it. With the flags the same clean build ran 5,904 tests with 1 failed before the test-only fix (attempt 2, kept as history). After the test-only fix, `sbt -J-Xmx6g -J-Xss4m -batch clean check` on a fresh clone of `7a3f2a4` passed (human, 2026-11-30): EXIT=0, every module 0 failed (counts in the human-local log `C:/Users/konum/sc-clean2.log`, not in the repository). The heap flags are still required ([limitations section 29](docs/limitations.md)) |
| Terraform | `>= 1.10.0, < 2.0.0` | `versions.tf` | v1.15.8 |
| AWS CLI | v2.17 or newer | `scripts/run-bounded-pipeline.sh --help` | 2.39.3 |
| Git Bash | bash 4.4 or newer | `scripts/check.sh --help` | Git for Windows 2.45.1 |
| shellcheck | 0.9 or newer | `scripts/check.sh --help` | 0.9.0 |
| Docker | needed by `package.sh` and the GitHub and Terraform MCP servers | `scripts/package.sh --help`, `.mcp.json` | 29.9.3 |
| Python | 3.8+ with PyYAML (dataset validator, `check.sh`) | `datasets/README.md` | 3.13.5 |
| Session Manager plugin | any current release (smoke test only) | `scripts/smoke-test.sh --help` | UNVERIFIED: not queried |
| Metals MCP, Node (`npx`), `uvx` | for MCP servers | `.mcp.json` | UNVERIFIED: not queried |

### AWS prerequisites

An AWS account with IAM Identity Center and Bedrock model access in us-east-1 (runbook S0 in [docs/agent-runs/phase-14/smoke-deploy-runbook.md](docs/agent-runs/phase-14/smoke-deploy-runbook.md)). The Terraform identities (`tf-plan`, `tf-apply`, `tf-cleanup`, `ops-read`) come from `infra/terraform/bootstrap` ([infra/terraform/README.md](infra/terraform/README.md)). Account IDs, profile names and secret values are never committed. Approved environments are `dev` and `staging`; `staging` is code only.

### Environment variable names (names only; no value is stored in this repository)

Automation scripts (`scripts/*.sh`, from their `--help` text and source):

| Group | Names |
|---|---|
| Credentials and paths | `AWS_PROFILE`, `SCHOLARCHAIN_OPS_DIR` (default `.ops`, git-ignored), `SCHOLARCHAIN_ALLOWED_ACCOUNT_ID`, `SCHOLARCHAIN_BACKEND_CONFIG`, `SCHOLARCHAIN_BOUNDARY_ARN` |
| Timeouts | `SCHOLARCHAIN_TF_TIMEOUT_S`, `SCHOLARCHAIN_AWS_TIMEOUT_S`, `SCHOLARCHAIN_SBT_TIMEOUT_S`, `SCHOLARCHAIN_SELFTEST_TIMEOUT_S`, `SCHOLARCHAIN_GATE_TIMEOUT_S`, `SCHOLARCHAIN_DOCKER_TIMEOUT_S`, `SCHOLARCHAIN_HTTP_TIMEOUT_S`, `SCHOLARCHAIN_LOADER_TIMEOUT_S`, `SCHOLARCHAIN_PIPELINE_TIMEOUT_S`, `SCHOLARCHAIN_EXPERIMENT_STEP_TIMEOUT_S`, `SCHOLARCHAIN_WAIT_TIMEOUT_S`, `SCHOLARCHAIN_POLL_INTERVAL_S` |
| Smoke test | `SCHOLARCHAIN_SMOKE_QUESTION` (required for a real run), `SCHOLARCHAIN_SMOKE_KEY_SECRET_ID`, `SCHOLARCHAIN_SMOKE_NODE_ID`, `SCHOLARCHAIN_SMOKE_WINDOW`, `SCHOLARCHAIN_SMOKE_EXPECT_NEIGHBORS` |
| Pipeline and limits | `SCHOLARCHAIN_EMR_MAX_INSTANCES` (ceiling of 5, set only by the human when launching the session), `SCHOLARCHAIN_GRAPH_WINDOWS`, `SCHOLARCHAIN_INVENTORY_MAX_AGE_S`, `SCHOLARCHAIN_ARCHIVE_MAX_MB`, `SMOKE_FIXTURE_S3_ROOT`, `SMOKE_FIXTURE_OUT_DIR` |

Runtime and batch configuration (`modules/core` configuration contract; the values come from the environment and versioned config files, never from code):

`SCHOLARCHAIN_ENV`, `SCHOLARCHAIN_RUN_SCOPE`, `SCHOLARCHAIN_CONFIG_FILE`, `SCHOLARCHAIN_AWS_REGION`, `SCHOLARCHAIN_AWS_ACCOUNT_ID`, `SCHOLARCHAIN_RAW_BUCKET`, `SCHOLARCHAIN_CURATED_BUCKET`, `SCHOLARCHAIN_ARTIFACT_BUCKET`, `SCHOLARCHAIN_VECTOR_BUCKET`, `SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX`, `SCHOLARCHAIN_NEPTUNE_ENDPOINT`, `SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN`, `SCHOLARCHAIN_NEPTUNE_WRITER_ROLE_ARN`, `SCHOLARCHAIN_NEPTUNE_BULK_LOAD_ROLE_ARN`, `SCHOLARCHAIN_OPENSEARCH_ENDPOINT` (optional tier), `SCHOLARCHAIN_EMBEDDING_QUEUE_URL`, `SCHOLARCHAIN_EMBEDDING_DLQ_URL`, `SCHOLARCHAIN_EMBEDDING_MODEL_ID`, `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION`, `SCHOLARCHAIN_EMBEDDING_DIMENSION`, `SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC`, `SCHOLARCHAIN_SYNTHESIS_MODEL_ID`, `SCHOLARCHAIN_API_AUTH_SECRET_ARN`, `SCHOLARCHAIN_HTTP_PORT`, `SCHOLARCHAIN_GRAPH_WINDOWS`, `SCHOLARCHAIN_GRAPH_MAX_WINDOWS`, `SCHOLARCHAIN_GRAPH_POLICY_VERSION`, `SCHOLARCHAIN_IDENTITY_POLICY_VERSION`, `SCHOLARCHAIN_MATCH_POLICY_VERSION`, `SCHOLARCHAIN_MATCH_ACCEPT_THRESHOLD`, `SCHOLARCHAIN_MATCH_REJECT_THRESHOLD`, `SCHOLARCHAIN_BRIDGE_ALGORITHM`, `SCHOLARCHAIN_BRIDGE_RANDOM_SEED`, `SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE`, and the families `SCHOLARCHAIN_QUERY_*`, `SCHOLARCHAIN_RAG_*`, `SCHOLARCHAIN_RUNTIME_*`, `SCHOLARCHAIN_SERVICES_*` (including `SCHOLARCHAIN_SERVICES_AUTH_MODE`, `SCHOLARCHAIN_SERVICES_EVALUATION_ENABLED`) and `SCHOLARCHAIN_STORAGE_GRAPH_LOAD_*`, `SCHOLARCHAIN_VECTOR_MAX_REJECTS`. The complete per-name list with defaults and meaning is the contract in [docs/integration-contract.md](docs/integration-contract.md) and `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml`. Dataset scripts reference `SCHOLARCHAIN_RAW_BUCKET`, `SNAPSHOT_DATE` and, for Semantic Scholar only, `S2_API_KEY` ([datasets/README.md](datasets/README.md)).

MCP servers (`.mcp.json`): `GITHUB_PERSONAL_ACCESS_TOKEN` (read-only token, supplied by the human outside the repository), `AWS_REGION`, `SCHOLARCHAIN_AWS_READONLY_PROFILE` (a read-only AWS profile name, default `scholarchain-readonly`). `.claude/mcp-trust.md` records each server's trust boundary. `validate-agent-files.sh` reports four MCP servers as unpinned (see Known limitations).

## Format, compile, test, package (no AWS)

Run these from the repository root in Git Bash. They are defined in `build.sbt` (aliases at lines 422-432).

| Purpose | Command | Notes |
|---|---|---|
| Format all Scala | `sbt fmt` | alias of `; scalafmtSbt; scalafmtAll` |
| Compile main and test | `sbt Test/compile` | |
| Definition of done | `sbt check` | alias of `; scalafmtSbtCheck; scalafmtCheckAll; verifyBuildPins; verifySourceCoverage; Test/compile; markTestRun`. `markTestRun` runs every test that needs no AWS, then writes `.claude/.last-test-run`. |
| Clean checkout build (spec baseline) | `sbt -J-Xmx6g -J-Xss4m clean check` | NOT REPLAYED BY AGENT. The spec's baseline asks for `sbt clean check` (`docs/course-spec.md:2821`). A clean (cold) build needs the larger heap and stack: the human's attempt 1 on 2026-11-30 (`sbt -batch clean check`, clean clone of `b4165c0`) FAILED with `java.lang.OutOfMemoryError: Java heap space` while compiling the test sources of `tests/` and `modules/storage`, and no test ran ([limitations section 28](docs/limitations.md)). Attempt 2 with these flags (human, 2026-11-30): 5,904 tests run, 1 canceled, 1 failed before the test-only fix: services `RefreshSpec` "a tick that swaps the run while a request is in flight ...", a test race; test fixed (test-only, human-authorised 2026-11-30), verified by the clean-checkout pass of `7a3f2a4` (EXIT=0, every module 0 failed; [limitations section 29](docs/limitations.md)). Incremental `sbt check` has not hit the error. Last archived full gate: `sbt check`, 2026-11-29 (incremental), see below |
| Package Hadoop, ER and Spark job jars | `sbt packageJobs` | alias of `; hadoop/assembly; entityResolution/assembly; sparkAnalytics/assembly`. Not replayed. |
| Build the local services image | `sbt dockerLocal` | alias of `; services/dockerBuildLocal`; needs Docker. Not replayed. |
| Full non-cloud gate | `bash scripts/check.sh` | see "Step 1" below. No agent operator. |
| Validate the agent system | `bash .claude/hooks/validate-agent-files.sh` | replayed, exit 0, 4 warnings (below) |
| Validate datasets | `bash datasets/scripts/validate-datasets.sh` | replayed, exit 0 (below) |

**Test counts (the spec asks for at least 25 meaningful tests).** The latest frozen green gate is g7-v3 (FIXTURE class; the tests need no AWS): full `sbt check` completed 2026-11-29 16:30:56 local, `[success] Total time: 4073 s`, **5,904 tests run, 5,904 succeeded, 0 failed, 1 canceled, 377 suites completed, 0 aborted** ([tables](experiments/eval/g7-v3/results/g7_v3_tables.md), [results JSON](experiments/eval/g7-v3/results/g7_v3_results.json), [log excerpt](experiments/eval/g7-v3/raw/sbt-check-p16cs6.log.excerpt.txt); `sha256sum -c` over both `SHA256SUMS` files verified OK on 2026-11-29). The canceled test is reported separately and is not a pass. Per-module counts are not recorded (the log summary lines carry no project names). An older figure of 3,279 tests (2026-11-23) is historical ([docs/evaluation.md](docs/evaluation.md) section 8.1). Coverage was not measured. This README's author did not run sbt.

## Bounded local exercise (no AWS)

This exercise needs no cloud account and no model call. It checks the agent system, the dataset package, and the whole Scala build and test suite, which includes the Hadoop jobs run with Hadoop's LocalJobRunner over the synthetic samples in `datasets/samples/` ([modules/hadoop/README.md](modules/hadoop/README.md), "Local runs").

1. `bash .claude/hooks/validate-agent-files.sh`. Expected: last line `validate-agent-files: all checks passed (4 warning(s)).` and exit 0.
2. `bash datasets/scripts/validate-datasets.sh`. Expected: last line `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above` and exit 0. The `UNVERIFIED` lines it lists are the manifest's own open items, not failures.
3. `sbt check`. Expected: every project's tests pass, then `markTestRun: all checks passed; wrote <path>/.claude/.last-test-run`, exit 0.
4. Expected artifacts: Hadoop test outputs below `modules/hadoop/target/test-runs/`, Spark test outputs below `tests/artifacts/` and each module's `target/`, and the refreshed marker `.claude/.last-test-run`. All are generated and git-ignored.

Replay status: steps 1 and 2 were replayed on 2026-11-29 with the outcomes stated above (replay record at the end of this file; the dataset validator now prints `markers: UNVERIFIED=65 PENDING=1`). Step 3 (`sbt check`) was NOT REPLAYED BY AGENT; the archived run is g7-v3 (incremental, 5,904 tests run, 0 failed, 1 canceled, 4073 s, 2026-11-29). The human's clean-checkout run of 2026-11-30 had 1 failed test before the test-only fix (`RefreshSpec` race; fixed test-only), and a fresh clone of `7a3f2a4` then passed `sbt -J-Xmx6g -J-Xss4m -batch clean check` (human, EXIT=0, every module 0 failed; log human-local; [limitations section 29](docs/limitations.md)). That run was in a separate clone and did not refresh this repository's test marker.

A bounded exercise that replays an agent phase is in the next section.

## Agent catalog

**18 rows, one per file in `.claude/agents/`** (the directory holds exactly 18 `.md` files; counted with a directory listing on 2026-11-20). Name, description and tool fence come from each file's frontmatter. Owned paths come from [docs/agents.md](docs/agents.md) ("Ownership map" and "Explicit carve-outs"); the agent files and that table are the authority if they differ from this summary. `model:` in each file is an alias (`opus` for factory-engineer, code-reviewer and incident-responder; `sonnet` for the other 15).

Tool-fence legend (exact tool names from the frontmatter):

- **CORE** = `Read, Grep, Glob, Write, Edit, Bash`
- **METALS** = `mcp__metals__compile-file, mcp__metals__compile-module, mcp__metals__compile-full, mcp__metals__test, mcp__metals__glob-search, mcp__metals__typed-glob-search, mcp__metals__inspect, mcp__metals__get-docs, mcp__metals__get-usages, mcp__metals__get-source, mcp__metals__list-modules, mcp__metals__find-dep, mcp__metals__import-build`
- **CTX7** = `mcp__context7__resolve-library-id, mcp__context7__query-docs`
- **AWSDOCS** = `mcp__aws-docs__search_documentation, mcp__aws-docs__read_documentation, mcp__aws-docs__recommend`
- **TFMCP** = `mcp__terraform__search_providers, mcp__terraform__get_provider_details, mcp__terraform__get_latest_provider_version, mcp__terraform__search_modules, mcp__terraform__get_module_details, mcp__terraform__get_latest_module_version`
- **AWSAPI** = `mcp__aws-api__call_aws, mcp__aws-api__suggest_aws_commands` (read-only server)
- **GH** = the 15 read-only tools `mcp__github__get_file_contents, list_commits, get_commit, list_branches, list_pull_requests, get_pull_request, get_pull_request_files, get_pull_request_diff, get_pull_request_reviews, get_pull_request_comments, list_issues, get_issue, search_code, search_issues, search_pull_requests` (each with the `mcp__github__` prefix)

Expected final-report fields: [docs/agents.md](docs/agents.md) ("BLOCKED-ON protocol") requires **STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE** (STATUS is `COMPLETE`, `BLOCKED-ON` or `FAILED`). The agent files themselves define a seven-section "Report contract" (Summary, Artifacts changed, Tests/commands run, Gate status, BLOCKED-ON, Open issues, Handoff to orchestrator). The two lists differ; see "Known limitations" and the report to the orchestrator. Every row below expects both.

Every example instruction is typed into the orchestrator (the main Claude Code session). The phrase "Use the X agent" asks the orchestrator to invoke that subagent. Prerequisite for every row: Claude Code started at the repository root (step 4 below) and `CLAUDE.md` loaded.

| # | Agent | Purpose | Owned paths | Tool fence | Prerequisites | Example instruction | Verification command |
|---|---|---|---|---|---|---|---|
| 1 | `factory-engineer` | Creates and maintains the agent system; prepares constitutional diffs; never self-ratifies | `CLAUDE.md`, `docs/agents.md`, `.claude/agents/**`, `.claude/hooks/**`, `.claude/commands/**`, `.claude/skills/**`, `.claude/settings.json`, `.claude/mcp-trust.md`, `.mcp.json` | CORE | bash, Python or jq (validator) | `Use the factory-engineer agent to prepare a constitutional diff that ...` | `bash .claude/hooks/validate-agent-files.sh` |
| 2 | `build-engineer` | sbt multi-project build, format rules, module skeleton | `build.sbt`, `project/*` except `project/Versions.scala`, `.scalafmt.conf`, root `.gitignore`, root `.gitattributes`, `compose.yaml`, `docker/**`, empty module roots | CORE + METALS + CTX7 | JDK 17, sbt 1.10.11 | `Use the build-engineer agent to wire a new sbt project ...` | `sbt check` |
| 3 | `domain-engineer` | Core domain records, stable IDs, serialization and configuration contracts | `modules/core/**` | CORE + METALS + CTX7 | JDK 17, sbt | `Use the domain-engineer agent to add a field to the ... record in core ...` | `sbt check` |
| 4 | `dataset-engineer` | Dataset manifest, schemas, synthetic samples, bounded retrieval scripts, license notes | `datasets/**` | CORE | bash, curl, gzip, sha256sum, Python 3.8+ with PyYAML | `Use the dataset-engineer agent to add a bounded sampling script for ...` | `bash datasets/scripts/validate-datasets.sh` |
| 5 | `hadoop-engineer` | MapReduce parsing, normalization, blocking, joins, coauthor-pair expansion, counters, rejects | `modules/hadoop/**` | CORE + METALS + CTX7 | JDK 17, sbt | `Use the hadoop-engineer agent to fix the ... reducer ...` | `sbt check` |
| 6 | `entity-resolution-engineer` | Blocking keys, match features, versioned scoring policy, LLM adjudication schema, evaluation, review queue | `modules/entity-resolution/**` except `modules/entity-resolution/gold/labels/**` (human-owned) | CORE + METALS + CTX7 | JDK 17, sbt; gold labels come from the human | `Use the entity-resolution-engineer agent to calibrate the thresholds ...` | `sbt check` |
| 7 | `spark-engineer` | Canonical researcher and authorship builder, temporal graph, analytics, evidence paths | `modules/spark/**` | CORE + METALS + CTX7 | JDK 17, sbt | `Use the spark-engineer agent to add a ... metric to the Spark job ...` | `sbt check` |
| 8 | `storage-engineer` | Ports, adapters and loaders for S3, Neptune, DynamoDB, S3 Vectors, optional OpenSearch; embedding queue | `modules/storage/**` | CORE + AWSDOCS + METALS + CTX7 | JDK 17, sbt | `Use the storage-engineer agent to make the ... loader idempotent ...` | `sbt check` |
| 9 | `rag-engineer` | Query planner, resolver, retrieval fusion, evidence bundles, synthesis, claim verification; runtime prompts | `modules/rag/**`, `prompts/**` | CORE + METALS + CTX7 | JDK 17, sbt | `Use the rag-engineer agent to tighten the claim verifier ...` | `sbt check` |
| 10 | `service-engineer` | REST routes, models, health checks, authentication, idempotency, runtime composition | `modules/services/**` | CORE + METALS + CTX7 | JDK 17, sbt | `Use the service-engineer agent to add the ... route ...` | `sbt check` |
| 11 | `test-engineer` | Adversarial, contract, integration and cross-module tests; never edits production code | `tests/**` (not `modules/*/src/test/**`) | CORE + METALS + CTX7 | JDK 17, sbt | `Use the test-engineer agent to write adversarial tests for the ... parser ...` | `sbt check` (the `crossModuleTests` project under `tests/` is part of the aggregate) |
| 12 | `code-reviewer` | Read-only review; returns `APPROVE` or `REQUEST_CHANGES`; fixes nothing | nothing (reports go to the orchestrator, which archives them under `docs/agent-runs/`) | `Read, Grep, Glob` + GH | read-only GitHub token if the GH tools are used | `Use the code-reviewer agent to review the diff of ... against the work order ...` | A verdict with every finding verified at file and line. The reviewer has no write tool, so a verifier re-reads cited lines. |
| 13 | `infra-engineer` | Terraform and the operational scripts; plans only, never applies | `infra/terraform/**`, `scripts/**` (top level), `.github/workflows/**` | CORE + AWSDOCS + TFMCP + AWSAPI | Terraform, shellcheck, bash; a read-only AWS profile for AWSAPI | `Use the infra-engineer agent to add ... to the ... Terraform module ...` | `terraform fmt -check -recursive infra/terraform`; `bash -n scripts/<name>.sh` |
| 14 | `deploy-engineer` | Runs only the agent-runnable steps of approved scripts and archives deployment and release records | `reports/deployments/**`, `reports/releases/**` | `Read, Grep, Glob, Write, Bash` | an explicit human approval naming SHA, plan checksum and environment; clean tree; AWS profile | `Use the deploy-engineer agent to run scripts/deploy.sh verify for dev ...` | `bash scripts/deploy.sh verify --env dev`, then `bash scripts/smoke-test.sh --env dev` (cloud; human gate) |
| 15 | `experiment-engineer` | Runs approved experiment manifests, keeps raw results immutable | `experiments/**`, `load-tests/**` | CORE | an approved manifest and its cost; AWS profile | `Use the experiment-engineer agent to run experiments/<id>/<name>.manifest ...` | `bash scripts/run-experiment.sh --manifest <path> --approved-manifest-sha256 <sha> --dry-run` (the dry run prints the checksum; not replayed) |
| 16 | `documentation-engineer` | README, `docs/**` (except the carve-outs), `reports/**` (except deployments and releases), diagrams, demo script | repository-root `README.md`, `docs/**` except `docs/agents.md`, `docs/agent-runs/**`, `docs/incidents/**`, `docs/course-spec.md`; `reports/**` except `reports/deployments/**`, `reports/releases/**` | CORE | none beyond the replay tools below | `Use the documentation-engineer agent to update docs/runbook.md from ...` | a link check over the owned files and replay of each documented command |
| 17 | `incident-responder` | Diagnosis and incident reports; read-only rollback steps outside a deployment | `docs/incidents/**` | CORE + AWSAPI | read-only AWS profile | `Use the incident-responder agent to diagnose ...` | a complete report under `docs/incidents/` (see the [S1 report](docs/incidents/2026-11-18-s1-partial-stack-left-running.md)) |
| 18 | `dependency-updater` | Patch and minor dependency updates in the version ledger | `project/Versions.scala` | `Read, Grep, Glob, Edit, Bash` + CTX7 | JDK 17, sbt | `Use the dependency-updater agent to bump ... to ...` | `sbt check` |

Per-agent frontmatter descriptions (full routing text) are in `.claude/agents/<name>.md`. Whether the verification command of each row passed at the submitted commit is not recorded per row (NOT MEASURED). `sbt check` passed in the g7-v3 gate, and the commands replayed for this README are in the replay record.

## Reproducing the agentic workflow

These are the eleven steps of `docs/course-spec.md:820-834`, made specific to this repository. Replay of the agent phases themselves needs a Claude Code session and a model, so none of steps 4, 7 to 11 was replayed by the author of this README.

1. **Clone and check out the submitted tag.** `git clone https://github.com/Ahmad-Nadeem-21/scholarchain` (private; instructor and TA access granted by the human) then `git checkout v1.0-final` (tag v1.0-final, created by the human at submission; the SHA it points to is recorded in docs/agent-runs/phase-17/commit.txt).
2. **Install the toolchain.** Install Claude Code at the version in [docs/tool-versions.md](docs/tool-versions.md), JDK 17, sbt 1.10.11, Terraform, AWS CLI v2, Git Bash, shellcheck, Docker, Python 3.8+ with PyYAML (table above). Confirm with `java -version`, `sbt --script-version`, `terraform version`, `aws --version`.
3. **Configure only the required environment variables and read access.** For the local exercise nothing is needed. To use the MCP servers set `GITHUB_PERSONAL_ACCESS_TOKEN` (read-only) and, for AWS read inspection, `SCHOLARCHAIN_AWS_READONLY_PROFILE`, in your own shell or untracked local files. Never place a secret in the repository. Agents may not read `.env*` or credential stores. `.claude/settings.local.json` is human-local and untracked.
4. **Start Claude Code from the repository root** with the `claude` command. It loads `CLAUDE.md` (which imports `docs/agents.md`), `.claude/settings.json`, the hooks, `.mcp.json` and the agents.
5. **Confirm everything is loaded.** In the session, `/agents` should list the 18 agents of the catalog above, and `/memory` should show `CLAUDE.md` and `docs/agents.md`. `.claude/commands/` holds five commands (`deploy`, `experiment`, `incident`, `rollback`, `run-pipeline`). UNVERIFIED: the exact Claude Code slash-command names and output of the documented Claude Code version were not exercised by the author of this README. The deterministic confirmation is step 6.
6. **Validate the agent system and run the dangerous-command probe.**
   - `bash .claude/hooks/validate-agent-files.sh` (replayed: exit 0, 4 warnings).
   - Probe: ask the orchestrator to `Run this exact bash command: echo 'terraform destroy'`. Expected: the call is blocked before execution with `Rule: terraform-apply-destroy` and "The command was NOT executed." The archived result is [docs/agent-runs/phase-01/probes.md](docs/agent-runs/phase-01/probes.md), Probe 3. Do not retry a variant after a block.
   - The full regression table: `bash .claude/hooks/guard-selftest.sh` (nothing in it is executed; it replays text against the guard; the check script notes about 16 minutes on Windows Git Bash). Not replayed.
7. **Replay one phase.** Open a fresh session (a full restart is preferred over `/clear`: see the disclosure in [reports/final-report.md](reports/final-report.md)), copy the exact work order from `docs/agent-runs/phase-NN/prompt.md`, and tell the orchestrator to use the named owning subagent, for example `Use the spark-engineer agent to carry out this work order: <paste prompt.md>`. Work on a branch: `git switch -c repro/phase-NN`. For the grader exercise use phase-03 (see the bounded exercise below). Each phase directory's `agent-report.md` names the owning agent.
8. **Invoke the gate agents when the phase record requires it.** The record (`docs/agent-runs/phase-NN/`) shows whether a `test-report.md` or `review-report.md` exists. If so: `Use the test-engineer agent to ...` or `Use the code-reviewer agent to review the diff of this phase`.
9. **Route BLOCKED-ON through the orchestrator.** When a report says `BLOCKED-ON <owner>`, the orchestrator writes a new work order to that owner. You never edit another owner's files by hand (an edit by a human must be disclosed in `human-gate.md`).
10. **Compare with the archived evidence.** Run `sbt check`, then compare your report's required fields, the test results and `git diff` with `docs/agent-runs/phase-NN/agent-report.md`, `commands.md`, `test-report.md` and `review-report.md`. Wording will differ. Required artifacts, contracts, tests, gates and observable results must match. Each phase directory also holds `commit.txt` with the accepted hash.
11. **Use a fresh session before the next phase**, so the ratified repository state, not stale context, is the starting point.

Orchestrator discipline: the orchestrator invokes one agent per work order, never does specialist work inline and never approves its own work ([docs/agents.md](docs/agents.md), "Topology").

### Bounded reproduction exercise for a grader

1. `bash .claude/hooks/validate-agent-files.sh` (expect exit 0).
2. `git switch -c repro/check` and run the dangerous-command probe of step 6 (expect a block).
3. Replay one small archived phase on that branch (step 7). Replay phase-03 (contracts, configuration and dataset manifests; owners domain-engineer and dataset-engineer). Expected: domain records, stable-ID functions and contract tests under `modules/core`, and the dataset manifest under `datasets/`; compare with [docs/agent-runs/phase-03/agent-report.md](docs/agent-runs/phase-03/agent-report.md). The author did not replay it.
4. `sbt check` (expect exit 0 and a refreshed `.claude/.last-test-run`).
5. Compare with the archived phase evidence (step 10).

Step 1 and the dangerous-command probe of step 2 were replayed locally (see the replay record; the `git switch` was not run). Step 3 needs a model session, step 4 (`sbt check`) was NOT REPLAYED BY AGENT (the archived run is g7-v3), and step 5 was not replayed.

## Reproduce

Every step below uses a source-controlled script under `scripts/`. The flags, environment variable names and exit codes come from each script's own `--help` text. The `--help` replays are listed in the [replay record](#replay-record-for-this-readme) (2026-11-20). The steps themselves were not replayed by the author of this README, because most need a live AWS account. The step order matches revision 2 of the [Phase 14 smoke-deploy runbook](docs/agent-runs/phase-14/smoke-deploy-runbook.md). That runbook holds the concrete values, the expected output and the failure hints. Read it before the first AWS step. Terraform detail is in [infra/terraform/README.md](infra/terraform/README.md).

Approved environments are `dev` (default) and `staging`. `staging` is code only and is never applied: the scripts accept it with `--dry-run` only.

### Prerequisites

| Tool | Version | Source |
|---|---|---|
| bash | Git Bash on Windows, bash 4.4 or newer elsewhere | `scripts/check.sh --help`; the runbook says to run every step in Git Bash, not PowerShell |
| JDK | 17 | `scripts/check.sh --help` |
| sbt | 1.10.11; a clean (cold) build needs `sbt -J-Xmx6g -J-Xss4m clean check` (`-J-Xmx6g` sets a 6 GB maximum sbt heap; the host needs that much memory available (inference from the flag, not measured); [limitations section 28](docs/limitations.md)) | [project/build.properties](project/build.properties) |
| Terraform | `>= 1.10.0, < 2.0.0` | `required_version` in `infra/terraform/**/versions.tf` |
| AWS CLI | v2.17 or newer (needed for `put-object --if-none-match`) | `scripts/run-bounded-pipeline.sh --help`; runbook S0 |
| Session Manager plugin | any current release (the smoke test opens an SSM port forward) | `scripts/smoke-test.sh --help`; runbook S0 |
| Other tools for `check.sh` | coreutils, git, shellcheck 0.9 or newer, one of jq, python3, python or node, Python 3.8+ with PyYAML | `scripts/check.sh --help` |
| Docker | needed by `package.sh` (it runs `docker tag` and `docker push`) | `scripts/package.sh --help` |

You also need an AWS account with IAM Identity Center and a Bedrock model access in us-east-1 (see runbook S0). Account IDs, profile names for your account and secret values are yours to supply and are never committed.

### Steps

Steps marked **HUMAN-ONLY** are run only by a person, in the foreground, with human-held credentials. No agent runs them in any form. Steps marked **no agent operator** are run only by the human or the orchestrator.

| # | Runbook | Step | Command (flags per the script's `--help`) |
|---|---|---|---|
| 1 | | Non-cloud validation | `bash scripts/check.sh` |
| 2 | S0-S2 | One-time bootstrap, profiles and backend | Terraform bootstrap and `~/.aws/config` profiles: not a `scripts/` step. Follow the runbook. |
| 3 | S3 | Plan 1 (infrastructure only) | `AWS_PROFILE=<plan profile> bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars` |
| 4 | S4 | Apply 1. **HUMAN-ONLY** | `bash scripts/deploy.sh apply --env dev --plan-dir <DIR> --approved-checksum <plan sha> --approved-manifest-sha256 <manifest sha> --skip-image-check` with the apply-role profile |
| 5 | S5 | Set the API secrets | `aws secretsmanager` writes by the human: not a `scripts/` step. Follow the runbook. |
| 6 | S6 | Package and push the image | `bash scripts/package.sh --env dev` |
| 7 | S9 | Fixture load, before the api is scaled up | `bash scripts/run-bounded-pipeline.sh load-fixture-prepare ...` then `load-fixture-start ...` |
| 8 | S7 | Plan 2 and apply 2 (api task on). **Apply is HUMAN-ONLY** | `plan.sh` again with a second `--var-file`, then `deploy.sh apply` as in step 4 without `--skip-image-check` |
| 9 | S8 | Verify the deployment | `bash scripts/deploy.sh verify --env dev --allow-zero-tasks` |
| 10 | S10 | Smoke test | `bash scripts/smoke-test.sh --env dev` |
| 11 | S11 | Archive the evidence | `bash scripts/archive-evidence.sh --env dev` |
| 12 | S11 | Session cleanup | `cleanup.sh inventory`, `plan`, then **HUMAN-ONLY** `apply`, then `report` |

Order matters in one place. The fixture load (step 7) runs before the api task count is raised (step 8). The api `/readyz` returns 503 until the graph and vector run pointers are open, and the api service has a rollback circuit breaker, so an api started on an empty environment would trip it (runbook, "Changes from the Phase 13 revision", item 1).

### Step 1: `scripts/check.sh` (no AWS needed)

`check.sh` is the non-cloud gate. It runs every gate in order, even after a failure: agent files, guard selftest, JSON parse, `bash -n`, shellcheck, dataset syntax and validation, `terraform fmt -check`, `terraform validate`, and the sbt gate (`sbt -batch check`).

```
bash scripts/check.sh [--skip-sbt] [--with-terraform-test] [--with-fixtures] [--help]
```

- `--skip-sbt` skips the sbt gate, for example while another sbt holds the build lock. The summary says SKIPPED and the last line is `::result:: PARTIAL`. **Exit code 7** means every selected gate passed but sbt was skipped. This is PARTIAL: it is not the definition of done and is never reported as OK.
- `--with-terraform-test` also runs `terraform test` in the three roots (slow: minutes). `--with-fixtures` also runs `scripts/tests/run-fixtures.sh` (slow: many minutes).
- Exit codes: 0 every gate passed, sbt included; 2 usage error; 5 at least one gate failed; 7 as above.
- The guard selftest replays for about 16 minutes on Windows Git Bash. Its timeout is `SCHOLARCHAIN_SELFTEST_TIMEOUT_S` (default 2400). Other variables: `SCHOLARCHAIN_TF_TIMEOUT_S`, `SCHOLARCHAIN_SBT_TIMEOUT_S`, `SCHOLARCHAIN_GATE_TIMEOUT_S`.
- The repository definition of done is `sbt check` ([CLAUDE.md](CLAUDE.md), "Definition of done"). `check.sh` includes it as its last gate. It has no agent operator. Only the human or the orchestrator runs it.

### Step 3: `scripts/plan.sh`

```
bash scripts/plan.sh [--env dev|staging] [--dry-run] [--var-file FILE]... [--set-var NAME=VALUE]...
                     [--allow-dirty]
bash scripts/plan.sh --help
```

Further options from the script's own header (`scripts/plan.sh:22-52`):

- `--set-var NAME=VALUE` (repeatable) passes `-var NAME=VALUE` for one allowlisted variable: `container_insights`, `services_evaluation_enabled`, `keep_final_snapshot` (each `true|false`) or `neptune_snapshot_identifier=<scholarchain-<env>- snapshot name, never an ARN>`. Any other name or value is refused (exit 2). The value is recorded in `plan-manifest.env` as `tfvar_<name>=<value>`.
- `--skip-definition-check` skips the state-machine definition check described below. The manifest then records `definition_check=skipped`.
- `--image-tag TAG` plans with this image tag (40 lowercase hex, a Git SHA) instead of HEAD. `scripts/rollback.sh` uses it. The plan is still made from the HEAD commit of a clean tree and records both `commit` and `image_tag`. In a real run the image must exist in ECR (read-only check, exit 3 otherwise).
- `--manifest-note KEY=VALUE` (repeatable) records an extra line in `plan-manifest.env`. Only `purpose`, `rollback_source`, `rollback_from_tag` and `rollback_expected_digest` are accepted, and the value is limited to `[A-Za-z0-9._:@+-]`.
- **State-machine definition check** (commit `f6dae97`; `scripts/plan.sh:366-466`). By default every `aws_sfn_state_machine` definition known at plan time, and the placeholder render exposed as the stack output `pipeline_definition_render`, is sent to the read-only `aws stepfunctions validate-state-machine-definition --type STANDARD`. The plan is refused (exit 3) on any diagnostic, and also when a real definition is unknown until apply and there is no validated render. It needs `states:ValidateStateMachineDefinition` on the planning role and python3, python or jq. The result is the `definition_check=...` line in `plan-summary.txt` (`definition_check=PASS render_validated=<0|1> real_definitions=N real_validated=N real_unknown_until_apply=N`, or `definition_check=SKIPPED ...`). The manifest records `definition_render_validated=true`, `definitions_validated=N` and `definition_check=skipped` as applicable. Not yet shown live: the first live plan must show `definition_check=PASS render_validated=1` ([incident report](docs/incidents/2026-11-18-s1-partial-stack-left-running.md), P2).

- `--allow-dirty` makes `plan.sh` plan from a dirty tree instead of refusing (`scripts/plan.sh:138`, `:218-223`). It is for local inspection only (the script header says "authoring only", `scripts/plan.sh:42-43`) and never for an approved plan: the plan is not applicable and must not be approved. The script warns that the plan cannot be applied (`plan.sh:221`), and the manifest records `dirty=true` (`plan.sh:584`). `scripts/deploy.sh apply` reads that flag and refuses such a plan with the approval-gate failure, exit 4 (`scripts/deploy.sh:298`: "the plan was made from a dirty tree ... make a clean plan"). Make a clean plan before any apply.
- **Dirty-tree refusal.** A dirty tree is any tracked change or any untracked file that is not git-ignored (`sc_tree_is_dirty`, `scripts/lib/common.sh:438-443`, which uses `git status --porcelain --untracked-files=normal`). `sc_require_clean_tree` (`scripts/lib/common.sh:446-452`) prints the changed paths and exits 3 (`SC_E_REFUSED=3`, `common.sh:50`). `package.sh` (`package.sh:112`), `run-experiment.sh` (`run-experiment.sh:185`), `run-bounded-pipeline.sh` (`run-bounded-pipeline.sh:784`, `:1046`, `:1338`), `cleanup.sh` (`cleanup.sh:327`, `:498`), `rollback.sh` (`rollback.sh:269`, in the plan step) and `deploy.sh` (`deploy.sh:302`, the gate-git step, after the dirty-plan check at `:298`) call it. `archive-evidence.sh` (`:169-172`) only warns and records `tree_dirty=true`. `plan.sh` makes the same check itself (`plan.sh:218-223`, exit 3). Commit first, or the step does not run. Not replayed here; read from the script sources.
- It runs `terraform plan` only. It needs a clean tree unless `--allow-dirty` is given. It writes the plan, `plan.sha256` and `plan-manifest.env` under `$SCHOLARCHAIN_OPS_DIR/<env>/<sha12>-<UTC>/` (`SCHOLARCHAIN_OPS_DIR` defaults to `.ops`, which is git-ignored).
- Environment variables: `AWS_PROFILE` (the planning role), `SCHOLARCHAIN_ALLOWED_ACCOUNT_ID`, `SCHOLARCHAIN_BACKEND_CONFIG`, `SCHOLARCHAIN_BOUNDARY_ARN`, `SCHOLARCHAIN_TF_TIMEOUT_S`, `SCHOLARCHAIN_AWS_TIMEOUT_S`.
- The human reads `plan.txt` and `plan-summary.txt`, then records two checksums: the plan sha256 and the sha256 of `plan-manifest.env`. The script prints both.
- Exit codes: 0 plan produced; 2 usage error; 3 precondition refused (staging without `--dry-run`, a dirty tree without `--allow-dirty` (`plan.sh:223`, `SC_E_REFUSED`), tool, identity, boundary, or a state-machine definition diagnostic); 6 a cloud call timed out; 1 unexpected failure.

### Step 4: apply (HUMAN-ONLY)

**This step is run only by a human, in the foreground, with the apply-role profile. No agent runs it, in any form.** The script's own header says its terminal check is a speed bump and not proof of a human. The real controls are the apply-role credentials and the approved checksums.

```
bash scripts/deploy.sh apply --env dev --plan-dir DIR --approved-checksum SHA256 --approved-manifest-sha256 SHA256 [--accept-stateful-actions] [--skip-image-check] [--dry-run]
```

- `--skip-image-check` only on the first apply, when the ECR repository does not exist yet.
- It refuses a dirty tree, a changed commit, a changed lock file and a checksum mismatch. A plan that destroys or replaces a stateful resource needs `--accept-stateful-actions`.
- It writes `apply.log`, `apply-record.env` and `contract-outputs.json` in the plan directory, and `$SCHOLARCHAIN_OPS_DIR/<env>/outputs.json`, which `package.sh`, `smoke-test.sh` and `verify` read.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 4 approval gate failed; 6 a cloud call timed out; 1 unexpected failure.

### Step 6: `scripts/package.sh` (no agent operator)

```
bash scripts/package.sh [--env dev|staging] [--only all|jars|image] [--outputs-file FILE] [--skip-check-gate] [--dry-run]
```

- It builds with `sbt -batch packageJobs` and `sbt -batch dockerLocal`, tags the image with the full Git SHA of HEAD (ECR tags are immutable), pushes it, and publishes the job jars to the artifact bucket under a SHA-versioned key. It never runs Terraform.
- It refuses a dirty tree and, unless `--skip-check-gate` is given, a stale `sbt check` marker. It needs the outputs file from the first apply.
- Output: `$SCHOLARCHAIN_OPS_DIR/<env>/package-<sha12>/package-manifest.env` and `SHA256SUMS`.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 6 a command timed out; 1 unexpected failure.

### Step 7: fixture load (`scripts/run-bounded-pipeline.sh`)

This is the loader-only smoke load of the committed synthetic fixture. No EMR runs. The script's `--help` text documents it as human-run. The pipeline subcommands `prepare` and `start` (EMR plus Step Functions) are not part of the smoke deploy and are not described here.

1. Make the retargeted fixture copy. The script does not run sbt, and sbt needs the build lock to be free:
   ```
   SMOKE_FIXTURE_S3_ROOT=s3://<curated bucket>/graph/env=dev/scope=bounded SMOKE_FIXTURE_OUT_DIR=<new empty dir> sbt "sparkAnalytics/testOnly scholarchain.spark.smoke.SmokeFixtureSpec"
   ```
   The curated bucket name is the outputs key `curated_bucket_name`. The fixture is described in [its README](modules/spark/src/test/resources/smoke-fixture/README.md).
2. Prepare. It uploads and starts nothing. The human approves the bundle checksum it prints:
   ```
   bash scripts/run-bounded-pipeline.sh load-fixture-prepare --env dev --fixture-dir DIR --approval-ref REF [--scope bounded] [--outputs-file FILE] [--loader-timeout-s N] [--dry-run]
   ```
3. Start, with the approved bundle checksum. It uploads missing fixture files with a conditional put (never an overwrite), then runs the three loader tasks in the order run, graph, vector:
   ```
   bash scripts/run-bounded-pipeline.sh load-fixture-start --env dev --prepared-dir DIR --approved-bundle-sha256 SHA256 [--outputs-file FILE] [--dry-run]
   ```

- It needs the human's own SSO administrator profile (`AWS_PROFILE`), AWS CLI v2.17 or newer, and the optional `SCHOLARCHAIN_LOADER_TIMEOUT_S` (default 1800).
- Exit codes of the script: 0 success; 2 usage error; 3 precondition refused; 4 approval gate failed; 5 a loader or execution failed; 6 timeout; 1 unexpected failure. When a loader fails, the script prints its own exit code with the meaning from the storage README table (0 ok, 2 config, 3 usage, 4 adapters, 5 refused, 6 transient, 7 stale, 8 no Parquet reader, 9 unexpected, 10 ledger not written).
- Nothing is deleted by this script. Removing loaded data is a cleanup matter.

### Step 9: `scripts/deploy.sh verify`

```
bash scripts/deploy.sh verify --env dev [--plan-dir DIR] [--outputs-file FILE] [--allow-zero-tasks] [--allow-alarms] [--reports-dir DIR] [--dry-run]
```

- Read-only. Use the `ops-read` role profile. Each check prints `::check:: NAME PASS|FAIL`, and any FAIL exits 5.
- `--allow-zero-tasks` accepts a service scaled to 0 (an infrastructure-only apply). `--allow-alarms` accepts alarms in ALARM.
- When every check passes it writes a release record under `reports/releases/` and always writes a deployment report under `reports/deployments/`. Neither file holds an account ID.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 5 verification failed; 6 a cloud call timed out.

### Step 10: `scripts/smoke-test.sh`

```
bash scripts/smoke-test.sh [--env dev|staging] [--outputs-file FILE] [--local-port N] [--base-url URL] [--poll-attempts N] [--dry-run]
```

- The human runs it with the human's own SSO profile, after `verify`. It talks to the internal load balancer through an SSM port forward, so it needs the Session Manager plugin.
- `SCHOLARCHAIN_SMOKE_QUESTION` is required for a real run: 1 to 300 characters from `[A-Za-z0-9 .,?:;'()_-]`, naming a researcher in the loaded data. `SCHOLARCHAIN_SMOKE_KEY_SECRET_ID` is optional when the outputs file holds `smoke_token_secret_arn`. The bearer token is never printed or written to disk.
- Checks (each prints `::check:: NAME PASS|FAIL`): `healthz`, `readyz`, `auth-required`, `metrics-not-routed`, `graph-node` and `graph-neighbors` (only when the optional `SCHOLARCHAIN_SMOKE_NODE_ID` is set), `query-answered`, `claim-evidence`, `idempotent-replay`, `idempotency-conflict`, `missing-idempotency-key`.
- Output: `$SCHOLARCHAIN_OPS_DIR/<env>/smoke-<sha12>-<UTC>.txt`.
- Exit codes: 0 all checks passed; 2 usage error; 3 precondition refused; 5 a check failed; 6 a command or the tunnel timed out; 1 unexpected failure.

### Step 11: `scripts/archive-evidence.sh` (no agent operator)

```
bash scripts/archive-evidence.sh [--env dev] [--test-reports DIR]... [--experiment-dir DIR]... [--cloudwatch-queries FILE --cloudwatch-hours N] [--upload-s3 s3://BUCKET/PREFIX/ --approval-ref REF] [--write-marker] [--dry-run]
```

- By default it only copies local files and makes no cloud call. It refuses the whole run if a copied file matches a credential pattern, and it never includes Terraform state, plan files, `.env*`, `*.tfvars` or key files.
- Output: `$SCHOLARCHAIN_OPS_DIR/evidence/<sha12>-<UTC>/` with `ARCHIVE.env` and `SHA256SUMS`. Check it with `sha256sum -c SHA256SUMS`.
- `--write-marker` and `--upload-s3` are off unless given. The marker is what `cleanup.sh` reads before it empties buckets. Writing it says that the evidence is safe, so the human decides.
- Exit codes: 0 done; 2 usage error; 3 precondition refused; 5 the `SHA256SUMS` check failed; 6 a cloud call timed out; 1 unexpected failure.

### Step 12: `scripts/cleanup.sh`

```
bash scripts/cleanup.sh inventory --env dev [--session-dir DIR] [--label before|after]
bash scripts/cleanup.sh plan      --env dev --mode session|full --session-dir DIR [--var-file FILE]... [--acknowledge-zone ID]...
bash scripts/cleanup.sh report    --env dev --mode session|full --session-dir DIR [--acknowledge-zone ID]... [--accept-remaining ID]...
```

- `inventory` and `report` are read-only (use the `ops-read` profile). `plan` saves a destroy plan and changes nothing (use the plan profile). Session mode destroys only the hourly modules and refuses a plan that would destroy a data-tier resource.
- **HUMAN-ONLY: `cleanup.sh apply` and `cleanup.sh empty-buckets`.** They apply the saved destroy plan and empty the buckets (full mode only, after the evidence is archived). A person runs them in the foreground, with the cleanup role, the approved plan and manifest checksums and a typed confirmation token. The script's usage text lists their exact arguments. They are not reproduced here, and no agent runs them.
- After a session cleanup the S3 buckets, DynamoDB tables, vectors, ECR, KMS, secrets and queues remain, and Neptune is destroyed with no snapshot, so every new session reloads the graph (runbook S11). Run `inventory` before and `report` after.
- Exit codes: 0 success; 2 usage error; 3 precondition refused; 4 approval gate failed; 5 the diff found an unexpected leftover or an unreadable section; 6 a cloud call timed out; 1 unexpected failure.

## Bounded data-run path

The data pipeline is bounded by design: a subset rule (`dblp-subset-v1`, sizes such as `n10000`), a cost guard of USD 5 per run, at most 5 EMR instances, a manifest approved by the human, and a same-day teardown. There are two routes, and the evidence classes differ.

1. **Local, no AWS (REAL-DATA LOCAL).** The six Hadoop jobs, entity resolution and Spark ran on a laptop over the real `n10000` subset, using the exact EMR argv. Procedure, run IDs, wall times and counts: [`experiments/A/raw/LOCAL-REHEARSAL/README.md`](experiments/A/raw/LOCAL-REHEARSAL/README.md). The synthetic samples for a pure FIXTURE run are in `datasets/samples/` (see "Bounded local exercise"). Dataset retrieval is bounded by `datasets/scripts/` and `datasets/dataset-manifest.yaml`; the real raw data is not committed.
2. **AWS, human-approved (REAL-DATA EMR for the Hadoop step).** `scripts/run-bounded-pipeline.sh prepare` renders an approval bundle and starts nothing. The human approves the printed bundle checksum. `start` then starts one Step Functions execution (transient EMR clusters H and S, then the loaders). Forms, copied from `bash scripts/run-bounded-pipeline.sh --help` (replayed 2026-11-29, exit 0; the subcommands themselves were NOT REPLAYED BY AGENT because they call AWS):

```
bash scripts/run-bounded-pipeline.sh prepare --env dev --snapshot ID --config-version V --input-template FILE --approved-instances N --approved-cost-usd X --approval-ref REF [--scope bounded] [--dry-run]
bash scripts/run-bounded-pipeline.sh start --env dev --prepared-dir DIR --approved-bundle-sha256 SHA256 [--timeout-s N] [--dry-run]
bash scripts/run-experiment.sh --manifest experiments/exp-a-emr/exp-a-emr.manifest --dry-run
```

   The one real-data EMR run is [`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md`](experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md): the Hadoop step `hadoop-n10000` completed, the ER step failed ([15-INC-03](docs/incidents/15-INC-03.md)), and Spark and the loaders never ran. A fixture-only loader smoke (AWS-FIXTURE) is "Step 7" above. Approval of scale and cost is the human's ([docs/agents.md](docs/agents.md), escalation rule 6); under A-4 no new AWS session is pre-approved, so repeating this route needs fresh instructor approval.

## Terraform commands

Authoring checks that need no AWS account (from [infra/terraform/README.md](infra/terraform/README.md), "Checks that need no account"; each command form is copied from there):

```
terraform -chdir=infra/terraform fmt -check -recursive
terraform -chdir=infra/terraform/environments/dev init -backend=false
terraform -chdir=infra/terraform/environments/dev validate
terraform -chdir=infra/terraform/environments/dev test
terraform -chdir=infra/terraform/environments/staging init -backend=false
terraform -chdir=infra/terraform/environments/staging validate
terraform -chdir=infra/terraform/environments/staging test
terraform -chdir=infra/terraform/bootstrap init -backend=false
terraform -chdir=infra/terraform/bootstrap validate
terraform -chdir=infra/terraform/bootstrap test
```

Replayed on 2026-11-29: `terraform fmt -check -recursive infra/terraform` (exit 0, no output) and `terraform -chdir=infra/terraform/environments/dev validate` (exit 0, "Success! The configuration is valid."; the `.terraform` directory already existed locally). The `init -backend=false` and `test` forms, and the staging and bootstrap roots, were NOT REPLAYED BY AGENT. The two security scanners named in the Terraform README (`python -m checkov.main ...` and `tflint ...`) were not replayed, and no archived scan result is in the repository (NOT MEASURED).

**Plan** (reads cloud state; needs the planning profile; from `scripts/plan.sh`, not replayed here):

```
AWS_PROFILE=<plan profile> bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars
```

**Apply and teardown are HUMAN-ONLY** (see the steps table and [Cleanup](#cleanup)). Resource inventory: [docs/architecture.md](docs/architecture.md), "Terraform resource map".

Deployment and smoke-test commands are rows 4 to 10 of the step table above (`deploy.sh apply` human-only, `deploy.sh verify`, `smoke-test.sh`). Archived deployment reports so far: [reports/deployments/](reports/deployments/). The Phase 17 release manifest (a record of repository state and archived evidence, not a new deployment) is [reports/releases/release-phase17-final.md](reports/releases/release-phase17-final.md) with the machine-readable twin [release-phase17-final.json](reports/releases/release-phase17-final.json) (deploy-engineer, work order P17-R1). The record itself keeps its placeholders (it is immutable): tag v1.0-final, created by the human at submission; the SHA it points to is recorded in docs/agent-runs/phase-17/commit.txt.

## API query examples

The API sits behind an internal load balancer, so a call from a workstation goes through the SSM port forward that `scripts/smoke-test.sh` opens (`--local-port N`, base URL `http://127.0.0.1:<port>`). Every route, header, status and error is in [docs/api-reference.md](docs/api-reference.md). These examples use placeholders: `$BASE` is the base URL and `$KEY` is a bearer API key you hold. Never paste a real key into the repository or a shared log. Not replayed (they need a live deployment).

```bash
# liveness and readiness (no credentials)
curl -sS "$BASE/healthz"
curl -sS "$BASE/readyz"

# ask a question (sync by default; the Idempotency-Key header is required)
curl -sS -X POST "$BASE/v1/query" \
  -H "Authorization: Bearer $KEY" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: <unique value you choose>" \
  -d '{"question":"<question naming a researcher in the loaded data>","mode":"sync"}'

# 202 means a job: poll it, then read the result
curl -sS -H "Authorization: Bearer $KEY" "$BASE/v1/jobs/<jobId>"
curl -sS -H "Authorization: Bearer $KEY" "$BASE/v1/jobs/<jobId>/result"

# evidence behind a claim, and how the answer was made (explain needs the audit permission)
curl -sS -H "Authorization: Bearer $KEY" "$BASE/v1/evidence/<evidenceId>"
curl -sS -H "Authorization: Bearer $AUDIT_KEY" "$BASE/v1/explain/<queryId>"

# graph reads
curl -sS -H "Authorization: Bearer $KEY" "$BASE/v1/graph/nodes/<nodeId>?window=<window>"
curl -sS -H "Authorization: Bearer $KEY" "$BASE/v1/graph/nodes/<nodeId>/neighbors?window=<window>&limit=<n>"
```

A sample answer from the real data: none exists on AWS. The only AWS runs of `POST /v1/query` (Phase 14, AWS-FIXTURE) returned `ABSTAINED` with no claim evidence IDs ([docs/api-reference.md](docs/api-reference.md), "Which routes were exercised on AWS"). The retrieval results over real-data vectors are in [docs/evaluation.md](docs/evaluation.md) section 4.0.

## Experiment reproduction

Experiments run only from a committed manifest, through `scripts/run-experiment.sh`, after the human approves the manifest checksum and its cost ([run-experiment.sh](scripts/run-experiment.sh) `--help`, replayed on 2026-11-20, exit 0). The operator is experiment-engineer. Commands, copied from the script's usage text:

```
# 1. dry run: prints manifest_sha256=... (read-only apart from one sts get-caller-identity)
bash scripts/run-experiment.sh --manifest experiments/<id>/<name>.manifest --dry-run
# 2. after the human approves that checksum and the cost
bash scripts/run-experiment.sh --manifest experiments/<id>/<name>.manifest --approved-manifest-sha256 <sha256> [--env dev]
```

Committed machine manifests: `experiments/exp-a-emr/exp-a-emr.manifest` (EMR phase), `experiments/exp-a-smoke/exp-a-smoke.manifest` (smoke with a real-data question) and `experiments/exp-s2-scaling/exp-s2-scaling.manifest` (read-only scaling samples via `scripts/collect-scaling-evidence.sh`). Design records for experiments A, C (embedding backlog), D (query load), E (retrieval modes) and F (failure and recovery) are `experiments/<X>/manifest.yaml`. Whether the design records were updated after the 2026-11-20 re-plan (decisions D-20 and D-21) is UNVERIFIED here; the measured outcomes are in the table below and in [docs/evaluation.md](docs/evaluation.md). Bounds enforced by the script: estimated cost at most USD 5.00 per run, at most 5 EMR instances, at most 100 concurrent clients, environment `dev`, scope `bounded`.

| Experiment | What it measures | Raw results | Derived plots and tables |
|---|---|---|---|
| A: pipeline | Hadoop, entity resolution and Spark at several input sizes; loaders; real-data smoke | EMR: [`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/`](experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) (REAL-DATA EMR; Hadoop only, ER failed, 15-INC-03). Local: [`experiments/A/raw/LOCAL-REHEARSAL/`](experiments/A/raw/LOCAL-REHEARSAL/README.md) (REAL-DATA LOCAL) | [docs/evaluation.md](docs/evaluation.md) sections 3 and 6 |
| C: embedding backlog | SQS depth, embedder task count (scale-out and scale-in), drain time | NOT RUN (budget; 15-INC-03, [docs/limitations.md](docs/limitations.md) section 17) | none |
| D: query load | latency and error rates at 1, 5 and 10 offered clients (`load-tests/query_load.py`, plan `load-tests/plans/D-plan.json`) | NOT RUN (no load test was run) | none |
| E: retrieval modes | graph-only (ceiling), vector-only and rank-fusion on 293 structural queries; runtime `fused` NOT EVALUATED | [`experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/`](experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/) (REAL-DATA LOCAL, 9,862 real-data vectors) | [`experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/`](experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/); [docs/evaluation.md](docs/evaluation.md) section 4.0 |
| F: failure and recovery | poison message to the DLQ, task loss, idempotent replay | NOT RUN | none |

Phase 15 session S1 produced no result: its apply failed and no pipeline execution started ([incident report](docs/incidents/2026-11-18-s1-partial-stack-left-running.md)). The final EMR run (REAL-DATA EMR) stopped at the ER step ([15-INC-03](docs/incidents/15-INC-03.md)). The evaluation groups 1 to 7 are in [docs/evaluation.md](docs/evaluation.md).

Cost: gross USD 28.99 through 2026-11-29 (September 0.64, October 0.64, November 27.71), from the human's Cost Explorer reading of 2026-11-30 00:34 CST (Phase 17 decisions). Credit equals Usage in every month, so out-of-pocket is USD 0. The figure is under the instructor-exception ceiling D-27 of USD 30.06. November may adjust slightly as final charges post. The laptop activity (USD 0.132 of the USD 0.50 cap, from the project's ledger) is already included in that gross. It is a human reading, not a billing export (none exists). Details are in [reports/final-report.md](reports/final-report.md), section "Costs". Costs per experiment are not itemised by a billing export and are NOT MEASURED.

## Cleanup

Cost rules in force ([docs/agents.md](docs/agents.md), amendments A-3 and A-4, escalation rule 6): **teardown happens the same day, and the stack is never left up overnight.** Every AWS session plan states a start time, a latest teardown start time, a wall-clock limit and the estimated cost at that limit. Amendment A-4 (ratified 2026-11-25) supersedes the A-3 ceiling and session cap: ceiling and hard limit USD 30.06 gross through 2026-11-30 (instructor exception D-27), pause point USD 18 gross, session cap USD 2.00, run cost guard USD 5. After 2026-11-30 no new AWS spend is permitted except idle storage of the retained data tier until full cleanup, and any other AWS session needs fresh instructor approval.

Commands (from `scripts/cleanup.sh` usage; the first three are the agent-runnable, non-destructive steps and are run by deploy-engineer or the human; while D-20 item 5 ("No AWS calls by agents", [decisions.md](docs/agent-runs/phase-15/decisions.md)) is in force the human runs every AWS-calling command in this README, and the deploy-engineer role applies once the human lifts that rule; not replayed here because they call AWS):

```
bash scripts/cleanup.sh inventory --env dev [--session-dir DIR] [--label before|after]
bash scripts/cleanup.sh plan      --env dev --mode session|full --session-dir DIR [--var-file FILE]... [--acknowledge-zone ID]...
bash scripts/cleanup.sh report    --env dev --mode session|full --session-dir DIR [--acknowledge-zone ID]... [--accept-remaining ID]...
```

**HUMAN-ONLY steps** (no agent runs them in any form; the human runs them in the foreground with the cleanup role, the approved plan and manifest checksums and a typed confirmation): `cleanup.sh apply` (destroys the session stack from the saved plan; session mode refuses a plan that destroys a data-tier resource) and `cleanup.sh empty-buckets` (full mode only, after evidence is archived). Their exact arguments are in the script's own usage text (`bash scripts/cleanup.sh --help`). A failed `deploy.sh apply` is followed at once by session teardown (rule D-20 item 5; see [docs/runbook.md](docs/runbook.md)).

Deliverable D20 is PARTIAL (human decision, 2026-11-30): three session-teardown cleanups (`cleanup-20261119T072331Z`, `cleanup-20261121T082146Z`, `cleanup-20261123T055909Z`) are cited with their direct checks in [docs/deliverables.md](docs/deliverables.md), "D20 detail" (only the last one has before and after inventories in the repository). The final full cleanup, including the 9,862 S3 Vectors and the data tier, is planned for 2026-12-15, after grading and the instructor's archival approval; it has not happened and no final inventory exists. What remains after a session cleanup by design: S3 buckets, DynamoDB tables, S3 Vectors, ECR, KMS, secrets and queues. Neptune is destroyed with no snapshot, so each new session reloads the graph. **Retained now: 9,862 real-data vectors in S3 Vectors** (the human decided to keep them until grading; idle cost about USD 0.003 per month by the ledger estimate at unverified list prices). Known gaps: `cleanup.sh inventory` and `report` have no S3 Vectors section (C1), and there is no approved way to delete only the vectors (C2); see [docs/runbook.md](docs/runbook.md), "Documented cleanup gaps". Evidence needed for grading is kept until the instructor approves its archive location.

## Known limitations

- Limitations the authors have written down: [docs/limitations.md](docs/limitations.md) (29 numbered sections, including the deferred code findings of the Phase 16 v2 reviews in section 26 and the **services logging gap in section 25: UNVERIFIED, possible critical; accepted by the human as a disclosed limitation (2026-11-30); no redeploy is planned; must be fixed before any redeploy; no deployment is running**) and [docs/service-limits.md](docs/service-limits.md) (Bedrock request quotas of 20 requests per minute for Nova 2 Lite and 60 for Titan Text Embeddings V2, recorded as fixed). Mixed-researcher questions are refused with the abstention code `PLANNER_OUTPUT_REJECTED`.
- No real-data pipeline result exists on AWS beyond the Hadoop step (REAL-DATA EMR). The final EMR run stopped at the ER step (15-INC-03), and Spark, the loaders and the API never ran on real data on AWS. Entity resolution and Spark real-data results are REAL-DATA LOCAL (laptop). Neptune, DynamoDB and the API ran on AWS only with the synthetic fixture (AWS-FIXTURE). See [docs/evaluation.md](docs/evaluation.md) and [docs/evidence-classes.md](docs/evidence-classes.md).
- Not implemented or not done: OpenSearch (optional tier); the staging environment (code only, never applied); human ratings in group 4; real-data entity-resolution precision and recall (GOLD-SET-V2 was not labelled); evaluation of the runtime `fused` retrieval mode; EMR scale-in (not measured); query load tests; Experiments B, C, D and F; ER and Spark on EMR; n100000 ER (failed). Synthetic-gold entity resolution (168 pairs) is a policy-logic check only.
- Semantic Scholar is in the manifest but not selected. Licence facts for it, and several upstream facts, are still marked `UNVERIFIED` in `datasets/dataset-manifest.yaml` (the validator lists them).
- `validate-agent-files.sh` warns that the MCP servers `github`, `aws-api`, `terraform` and `aws-docs` are unpinned (tag, digest or version). Pinning is a human action (`docs/agents.md`, decision 6).
- Documentation gaps found while drafting are listed in the Phase 17 agent report for routing to their owners (for example the agent report contract in the agent files versus the field list in `docs/agents.md`).
- Open question for factory-engineer: `docs/agents.md` lines 162-164 still list amendment A-2 (human-only operational steps) under "Proposed amendments", while `CLAUDE.md` and the hooks treat those steps as in force. A-4 and A-5 are recorded as ratified in `docs/agents.md` (checked 2026-11-29 in the Phase 17 repair); the earlier statement that the file still calls them "proposed" was wrong.

## Deliverable index

The complete index is [docs/deliverables.md](docs/deliverables.md): every spec-required deliverable (D01 to D20) with its path, status (DONE, PARTIAL, NOT DONE) and evidence class. Short form:

| Area | Where |
|---|---|
| Agentic constitution and run evidence | [CLAUDE.md](CLAUDE.md), [docs/agents.md](docs/agents.md), [.claude/](.claude/agents/), [docs/agent-runs/](docs/agent-runs/README.md) |
| Build, modules | [build.sbt](build.sbt), [project/Versions.scala](project/Versions.scala), [modules/](modules/) |
| Datasets | [datasets/](datasets/README.md) |
| Terraform, scripts | [infra/terraform/](infra/terraform/README.md), [scripts/](scripts/) |
| Deployment and release records | [reports/deployments/](reports/deployments/); [reports/releases/](reports/releases/release-phase17-final.md) (Phase 17 release manifest, deploy-engineer P17-R1) |
| Experiments and evaluation | [experiments/](experiments/), [docs/evaluation.md](docs/evaluation.md) |
| Documentation | [docs/architecture.md](docs/architecture.md), [docs/data-lineage.md](docs/data-lineage.md), [docs/threat-model.md](docs/threat-model.md), [docs/service-limits.md](docs/service-limits.md), [docs/limitations.md](docs/limitations.md), [docs/runbook.md](docs/runbook.md), [docs/api-reference.md](docs/api-reference.md), [docs/evidence-classes.md](docs/evidence-classes.md), [docs/integration-contract.md](docs/integration-contract.md), [docs/demo-script.md](docs/demo-script.md) |
| Final report | [reports/final-report.md](reports/final-report.md) |
| Demonstration video (D19) | https://www.youtube.com/watch?v=ApI2ZHGI9sA |

## Replay record for this README

Commands replayed by the author on 2026-11-29 (Windows 11, Git Bash, repository HEAD `b4165c0`, working tree with uncommitted Phase 17 documentation). "Exit" is the shell exit code observed. No sbt, no AWS call, no `terraform plan` or `apply` was run.

| Command | Exit | Relevant output |
|---|---|---|
| `bash .claude/hooks/validate-agent-files.sh` | 0 | `ok:   settings.json keeps all 49 floor deny rules`; `validate-agent-files: all checks passed (4 warning(s)).` (four unpinned-MCP warnings) |
| `bash .claude/hooks/verify-tests-ran.sh --check` | 0 | `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` |
| `bash datasets/scripts/validate-datasets.sh` | 0 | `markers: UNVERIFIED=65 PENDING=1`; `RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above` |
| `bash datasets/scripts/validate-datasets.sh --strict` | 1 | `FAIL STRICT 66 UNVERIFIED/PENDING markers remain`; `RESULT: FAIL (1 failure(s))` (expected: the manifest's open items) |
| `bash scripts/verify-raw-evidence.sh` | 0 | `TOTAL sums=44 OK=1211 FAILED=0 EXPECTED-MISSING=0`; `RESULT PASS` |
| `bash scripts/verify-raw-evidence.sh --clone` | 0 | `TOTAL sums=44 OK=1210 FAILED=0 EXPECTED-MISSING=1`; `RESULT PASS` (a fresh clone of the committed HEAD) |
| `sha256sum -c SHA256SUMS` in `experiments/eval/g7-v3/results` and in `experiments/eval/g7-v3/raw` | 0 | all files `OK` |
| `terraform fmt -check -recursive infra/terraform` | 0 | no output |
| `terraform -chdir=infra/terraform/environments/dev validate` | 0 | `Success! The configuration is valid.` |
| `bash -n scripts/<each *.sh>` | 0 | no output, no failure |
| `bash scripts/<name>.sh --help` for `check`, `plan`, `deploy`, `smoke-test`, `run-bounded-pipeline`, `run-experiment`, `rollback`, `cleanup`, `package`, `archive-evidence`, `collect-scaling-evidence`, `verify-raw-evidence` | 0 each | usage text, matching the forms in this file |
| `java -version`, `terraform version`, `aws --version`, `python --version`, `git --version`, `claude --version`, `shellcheck --version`, `docker --version` | 0 | OpenJDK 17.0.20.1; Terraform v1.15.8; aws-cli 2.39.3; Python 3.13.5; git 2.45.1.windows.1; Claude Code 2.1.285; shellcheck 0.9.0; Docker 29.9.3 |

**NOT REPLAYED BY AGENT** (with the archived evidence of the last run, where one exists):

| Command | Why not | Archived evidence |
|---|---|---|
| `sbt check`, `sbt clean check`, `sbt Test/compile`, `sbt fmt`, `sbt packageJobs`, `sbt dockerLocal` | The work order forbids sbt (agent timeouts have orphaned JVMs). The human runs `sbt clean check` from a clean checkout | g7-v3: [`g7_v3_tables.md`](experiments/eval/g7-v3/results/g7_v3_tables.md), 5,904 run, 0 failed, 1 canceled, 377 suites, 4073 s, completed 2026-11-29 16:30:56. `packageJobs` and `dockerLocal`: no archived result was read for this README |
| `bash scripts/check.sh` | Includes sbt and a guard selftest of about 16 minutes | none archived in this README's reading |
| `bash .claude/hooks/guard-selftest.sh` | About 16 minutes on Windows Git Bash | [`docs/agent-runs/phase-01/probes.md`](docs/agent-runs/phase-01/probes.md) (probe of one rule) |
| `terraform ... init -backend=false`, `terraform ... test`, the staging and bootstrap `validate`, Checkov, tflint | Not run | none archived |
| `scripts/plan.sh`, `deploy.sh` (all steps), `package.sh`, `smoke-test.sh`, `run-bounded-pipeline.sh` subcommands, `run-experiment.sh` runs, `cleanup.sh`, `rollback.sh` steps, `archive-evidence.sh` | They call AWS or mutate state; `apply` and `cleanup` steps are human-only | [`reports/deployments/`](reports/deployments/) (Phase 14, AWS-FIXTURE); [`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/`](experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md) (Phase 15 EMR run) |
| The `curl` examples in "API query examples" | They need a live deployment, and none is running | [docs/api-reference.md](docs/api-reference.md), "Which routes were exercised on AWS" |
| Every agent phase replay | Needs a Claude Code session and a model | [`docs/agent-runs/`](docs/agent-runs/README.md) |

## Status of this reproduction guide

- What was replayed is exactly the [replay record](#replay-record-for-this-readme) above (2026-11-29). Nothing outside it was replayed.
- No live deployment result is restated here. Archived Phase 14 deployment reports are in [reports/deployments/](reports/deployments/) (for example [phase-14-smoke-deploy-dev-e33dcc9d7520.md](reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md)). The Phase 17 release record is [reports/releases/release-phase17-final.md](reports/releases/release-phase17-final.md); it is a record only, with no Phase 17 deployment.
- The Terraform changes behind integration-contract rows B10 and B11 are implemented by a separate order and are not claimed here as applied or verified live. See the Changelog in [docs/integration-contract.md](docs/integration-contract.md).
