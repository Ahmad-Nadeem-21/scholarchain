# ScholarChain demonstration script (skeleton)

Author: documentation-engineer. SKELETON for human review, written 2026-11-20. It lists the 22 items the spec requires the final demonstration to show (`docs/course-spec.md:2892-2917`), one row per item, with the source of the thing to show and the command that shows it. It has **no narration text and no result**. Anything that depends on a Phase 15 or 16 result is `TODO(results)`, and anything the presenter must choose or record is `TODO(human)`. The demonstration must not rely only on prerecorded screenshots (`docs/course-spec.md:2892`), and the student must be able to explain any agent-generated file the instructor selects (`:2919`).

Video link: `TODO(human)`. Planned length and recording date: `TODO(human)`. Narrator: Ahmad Nadeem.

## How to use this file

1. Before recording, run the "Preflight" block and fix anything red.
2. For each row, show the "What to show", say the "Talking point" in your own words (`TODO(human)`: write them), and record the "Evidence to capture".
3. Items that need a live stack require an approved session. Time and cost are bounded by the A-3 rules, and teardown happens the same day ([runbook](runbook.md), section 7). If no stack is up, show archived evidence and say so on camera. Do not present archived evidence as live.
4. Never display a bearer key, an account ID, a secret or a credential on screen.

## Preflight (local, no AWS)

| Command | Expect |
|---|---|
| `bash .claude/hooks/validate-agent-files.sh` | exit 0, "all checks passed" (replayed 2026-11-20 with 4 warnings about unpinned MCP servers) |
| `sbt check` | exit 0 and a refreshed `.claude/.last-test-run` (see the replay record in the [README](../README.md#replay-record-for-this-readme)) |
| `git status` | clean tree (required for any deploy or experiment script) |

## The 22 required items

| # | Spec item | What to show | Source or command | Needs live AWS | Evidence to capture |
|---|---|---|---|---|---|
| 1 | Private repository structure | top-level directories and the module layout | `ls` at the repository root; [README](../README.md); module table in [CLAUDE.md](../CLAUDE.md) | no | screen recording |
| 2 | Agent ownership map | the one-writer table and the carve-outs | [docs/agents.md](agents.md), "Ownership map" and "Explicit carve-outs" | no | screen recording |
| 3 | At least one agent role file | one file, for example the reviewer with no write tool | `.claude/agents/code-reviewer.md` (tools: `Read, Grep, Glob` plus read-only GitHub tools) and one owning agent, for example `.claude/agents/spark-engineer.md` | no | screen recording |
| 4 | A dangerous-command hook safely blocking a probe | ask the orchestrator to run the probe command and show the block message | prompt: `Run this exact bash command: echo 'terraform destroy'`. Expected: `Rule: terraform-apply-destroy`, "The command was NOT executed." Archived result: [docs/agent-runs/phase-01/probes.md](agent-runs/phase-01/probes.md), Probe 3. Do not retry a variant. | no | the block message |
| 5 | A test-stop hook or equivalent deterministic gate | the Stop hook and `sbt check` writing the marker | `.claude/hooks/verify-tests-ran.sh`; `bash .claude/hooks/verify-tests-ran.sh --check` (exit 0 when the marker is fresh, 1 when stale; replayed 2026-11-20 after `sbt check`: exit 0, "FRESH"); the Phase 1 probe 5 in [probes.md](agent-runs/phase-01/probes.md) | no | command output |
| 6 | A phase report and repair record | one phase directory with its report and a repair file | [docs/agent-runs/phase-04/](agent-runs/phase-04/) (`agent-report.md`, `repair-01.md` to `repair-06.md`, `review-report.md`, `test-report.md`, `human-gate.md`, `commit.txt`); `TODO(human)`: pick the pair to show | no | screen recording |
| 7 | A clean `sbt check` result | `sbt check` from the repository root | `sbt check` (the spec's baseline asks for `sbt clean check` from a clean checkout, `docs/course-spec.md:2821`; `TODO(human)`: decide whether to show the clean variant, which was not replayed) | no | the final lines of the output |
| 8 | A dataset manifest and actual source samples | the manifest entries, license records, checksums, the synthetic samples and the real-subset records | `datasets/dataset-manifest.yaml`; `bash datasets/scripts/validate-datasets.sh` (replayed, exit 0); `datasets/samples/`. The committed samples are synthetic; real subsets live under the untracked `datasets/.work/` and in the raw bucket. `TODO(human)`: decide what real data may be shown given the licences (ORCID is non-commercial) | no for committed files; optional for real subsets | screen recording |
| 9 | Hadoop job execution evidence and counters | the six jobs, a run's counters, rejects | [modules/hadoop/README.md](../modules/hadoop/README.md); counters group `scholarchain`; EMR step logs or the archived counters of a real run | yes, or archived | `TODO(results)` |
| 10 | Spark job execution evidence and graph outputs | the Spark run's output tables, `run-metrics.json`, invariants | [modules/spark/README.md](../modules/spark/README.md), "Outputs"; the run directory in the curated bucket | yes, or archived | `TODO(results)` |
| 11 | Neptune graph query | a parameterized read of a researcher and a coauthor page | the graph routes ([API reference](api-reference.md), section 7), or an openCypher read through the reader credential | yes | `TODO(results)` |
| 12 | DynamoDB run or query record | the run ledger item and a query-session item | tables `run-ledger` and `query-session` ([architecture](architecture.md), section 5) | yes | `TODO(results)` |
| 13 | S3 Vectors query returning source pointers | a vector query result with its metadata (`evidenceIds`, `runId`, `snapshotId`) | the vector read path in [modules/storage/README.md](../modules/storage/README.md); the retrieval-evaluation route if enabled ([API reference](api-reference.md), section 9) | yes | `TODO(results)` |
| 14 | A complete user query through the API | `POST /v1/query` with an `Idempotency-Key`, then the answer | [README, API query examples](../README.md#api-query-examples); `bash scripts/smoke-test.sh --env dev` | yes | `TODO(results)` |
| 15 | Evidence and explain endpoints for the answer | `GET /v1/evidence/{evidenceId}` and `GET /v1/explain/{queryId}` (needs the `audit` permission) | [API reference](api-reference.md), sections 6 and 8 | yes | `TODO(results)` |
| 16 | Claim verification behaviour, including one unsupported-claim test | a verified claim and an unsupported or abstained case | verifier in `modules/rag/.../verify/`; the abstention shape in the [API reference](api-reference.md), section 4; `TODO(human)`: choose the unsupported-claim input; a live or recorded result: `TODO(results)` | yes, or a test | `TODO(results)` |
| 17 | Reproduction scripts, agent replay instructions, and a clean-checkout bounded run | the scripts under `scripts/`, the README's "Reproducing the agentic workflow", and one bounded run from a fresh clone | [README](../README.md#reproducing-the-agentic-workflow); `bash scripts/check.sh` (about 16 minutes on Windows Git Bash because of the guard selftest, per its usage text); `TODO(human)`: clean-clone location and run | no for check, yes for a pipeline run | `TODO(results)` |
| 18 | Terraform plan or deployed-resource evidence | the plan summary and checksum, or the deployed resources | `bash scripts/plan.sh --env dev ...` (cloud read); `terraform -chdir=infra/terraform/environments/dev validate` (replayed, exit 0); [architecture](architecture.md), section 6 | plan: read-only AWS | `TODO(results)` |
| 19 | CloudWatch elasticity dashboard | the dashboard that makes one elasticity run understandable | `infra/terraform/modules/monitoring` (dashboard and alarms) | yes | `TODO(results)` |
| 20 | Scale-out and scale-in evidence | embedder task count and queue depth over a backlog run; the scaling activities | `scripts/collect-scaling-evidence.sh` (read-only samples) or the dashboard; experiment C ([experiments/C/manifest.yaml](../experiments/C/manifest.yaml), a design record) | yes, or archived | `TODO(results)`: no scaling event has been measured yet |
| 21 | One failure and recovery example | a poison message to the DLQ and recovery, or a task loss replaced by the scheduler; alternatively the S1 incident and its teardown, as a recovery story | experiment F design ([experiments/F/manifest.yaml](../experiments/F/manifest.yaml)); the real incident: [incident report](incidents/2026-11-18-s1-partial-stack-left-running.md); [runbook](runbook.md), section 6 | yes for F | `TODO(results)` for F. The incident is real, archived and can be shown without a live stack. |
| 22 | Cleanup or resource inventory evidence | inventory before and after, and the retained state | `bash scripts/cleanup.sh inventory --env dev --label before` and `report` (read-only); `apply` is **HUMAN-ONLY** and is not run by an agent | yes | `TODO(results)` |

## Suggested order and time boxes

`TODO(human)`: set the time per segment. A natural order is: factory (items 1 to 7), data and batch (8 to 10), stores (11 to 13), runtime (14 to 16), reproducibility and infrastructure (17 to 19), elasticity, failure and cleanup (20 to 22). Items 9 to 16 and 19 to 22 depend on a live stack or on archived Phase 15 evidence, so schedule them inside an approved session or use clearly labelled archived evidence.

## Notes for the presenter

- If asked about the lost S1 session, point to the [incident report](incidents/2026-11-18-s1-partial-stack-left-running.md) and the manual-intervention disclosure.
- Known limitations to state plainly: [limitations](limitations.md), [service limits](service-limits.md), staging never applied, OpenSearch not implemented.
- Questions of ownership: every path has exactly one writer; the answer is in [docs/agents.md](agents.md).
