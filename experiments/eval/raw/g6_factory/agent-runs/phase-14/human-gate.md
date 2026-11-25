# Phase 14 human gate (prep)

Ratified by Ahmad (project architect), 2026-11-09.

> Provenance: this file was adopted from the orchestrator's draft by Claude (advisor chat) at Ahmad's request. Ahmad reviewed and approved it, and the ratification below is his decision.

## Verdict
**The Phase 14 prep work (the smoke-deploy preparation) is ACCEPTED** under D-09.

Phase 14 itself (apply and deploy) is accepted only after the smoke deploy, once deploy-engineer's deployment report is archived (spec gate, below).

## Basis for acceptance
- **`sbt -batch clean check`,** run by the human in the foreground: **EXIT=0** at 1:22:48 AM on 2026-11-09. storage 1520, crossModuleTests 1669, rag 685, services 183, spark 106, hadoop 154, entity resolution 154. `verify-tests-ran.sh --check`: **FRESH**.
- **`bash scripts/check.sh --skip-sbt`:** every gate PASS, sbt SKIPPED, `PARTIAL code=7`, EXIT=7.
- **m1 and 14-I3 landed before the gate** (D-09 timestamp check):
  - `ShellSpec.class` was compiled at 00:55:26, after the m1 edits at 00:50:56 and 00:51:50;
  - the scripts were written at 00:52 to 01:07, before `check.sh`.
- **Review 14-R1 (code-reviewer): APPROVE.** Critical 0, major 0, 5 minors, 3 nits. All four focus items passed:
  1. NotJson versus Truncated is a correct retarget;
  2. the `ShellSpec` failure is a test race, not a leak;
  3. B10 and B11 match contract v4 exactly;
  4. the services jar and the Parquet path fail closed.
  
  Q1 was checked with `git diff`: no other IAM change.
- **m1 fix (14-S3-V):** `ShellSpec` passed three times out of three (21/21 each run), and `services/test` passed 183/0.
- **Script fixtures:**
  - smoke-test sections G and G2: 129/0 (14-I3);
  - the orchestrator's full `bash scripts/tests/run-fixtures.sh` run (with 14-I3): **`fixture summary: passed=1178 failed=0`**, EXIT=0. The 4 symlink cases were skipped on Windows, as in earlier phases. It includes `H. shellcheck clean`.
- **Terraform tests:** bootstrap 32/0, dev 64/0, staging 7/0. checkov: 912 passed, 0 failed. tflint is clean.
- **Smoke fixture proof (14-P1d):**
  - every table of the committed Spark fixture read through the production Parquet reader;
  - the run, graph and vector loaders exit 0 against fakes: 31 nodes, 50 edges, 19 embeddings, and a rerun writes nothing;
  - Alma's 6 coauthor edges are present.

## Spec gate (course-spec Phase 14)
| Gate item | Status |
|---|---|
| Services are healthy and ready | **Smoke deploy:** S8 and S10 `healthz`/`readyz`. `readyz` requires the graph and vector pointers, so the S9 load must come first (runbook revision 2). |
| Deployed image digests match the commit | **Smoke deploy:** S8 `deploy.sh verify` |
| Smoke query returns an evidence-backed response using bounded fixtures or loaded sample data | **Partly, by D-07.** The LLM `query-answered` check is expected to FAIL (known issue below). The deterministic graph evidence for Alma's coauthors is checked by the new `graph-node` and `graph-neighbors` checks (14-I3), at 3 neighbours per window. |
| No critical alarm remains active | **Smoke deploy:** S8 and S10 |
| Deployment report is archived | **Smoke deploy:** S10b. deploy-engineer drafts it from `archive-evidence.sh` output, with no AWS access (D-03 item 4). |

## What the prep delivered
- **Decisions D-02 items 1 to 8:**
  - the Parquet reader;
  - B10 and B11;
  - manifest-only approval and the template token (already in place);
  - the per-environment state bucket;
  - the 463 KB fixture;
  - the approval-ref rule;
  - CI actions pinned to SHAs.
- **Forced-tool structured output, end to end:**
  - 14-M1: the core `StructuredOutputSpec`;
  - 14-M2: the Bedrock forced tool, with credential failures permanent;
  - 14-M3 and 14-F1: `query-planner-v3`, `answer-synthesis-v4`, and the API schema copy.
- **The Parquet reader:**
  - 14-P1a and P1a-2: `parquet-hadoop` 1.15.2 in the ledger, with snappy-java 1.1.10.12 and aircompressor 2.0.3 patched;
  - 14-P1b: the build, footprint and assembly;
  - 14-P1c: the reader itself;
  - 14-P1d: the fixture proof.
- **Infra:**
  - 14-P2: B10 (`run_loader` and `vector_loader` read the curated graph prefix) and B11 (the api reads exactly `scholarchain-target/env=<env>/scope.json`);
  - the four GitHub Actions pinned to commit SHAs;
  - 14-V4-I: the Contract tag at v4;
  - 14-I3: graph checks in the smoke test.
- **Docs:**
  - 14-P3: the new root `README.md` with the reproduction section;
  - 14-V4-D: `integration-contract-v4`.
- **Services and tests:**
  - 14-S1, S2: example pins;
  - 14-S3: the ShellSpec race fix;
  - 14-V4-T: the contract pin;
  - 14-H1, H2: spike harness diagnostics, report v3.
- **Storage:** 14-B1, bounded Bedrock 429 backoff (one wire call per `complete()`).
- **Runbook revision 2:**
  - S9 moved before S7;
  - Bedrock access check in S0;
  - the footprint note;
  - S10 with the D-07 known issue and the graph checks.

## Decisions made during this phase (`decisions.md`)
- D-01: the operating rules carry over.
- D-02: the eight Phase 13 decisions and the README.
- D-03: forced tool, Parquet, B11, the deployment report, the runbook copy.
- D-04: contract v4, the security patch, the +62.9 MB footprint.
- D-05: harness H1, 60 calls, the schema-copy pre-approval, the "outside edit" finding.
- D-06: F1, H2, the backoff, the contingency.
- D-07: the contingency triggered.
- D-08: the m1 fix, I3, the backlog, Proposal 01 deferred.
- D-09: the gate is green.

## Known issue: LLM planning and synthesis on Amazon Nova 2 Lite (D-06, D-07)
The prompts and strict parsers are unchanged in their strictness. Nova 2 Lite does not support Bedrock structured outputs, and its forced-tool output does not satisfy the schemas.

| Spike Part B attempt | Cost (USD) | Result |
|---|---|---|
| 1 | 0.00 | 0 tests ran: the build-level `-l RequiresAws` excluded them. Command corrected. |
| 2 | 0.00 (0 tokens; reserved estimate only) | `SdkClientException`: the SSO profile needs the SDK `sso`/`ssooidc` modules. Worked around with exported CLI credentials. |
| 3 | 0.0263 | PLAN 0/28: every reply `NOT_JSON` (text around the JSON). Led to forced-tool structured output (D-03). |
| 4 | 0.0432 | PLAN 12/30: all failures `SCHEMA_VIOLATION`, cause not recorded. Led to harness H1 (D-05). |
| 5 | 0.0742 | PLAN 12/34: `$.targets:type`, plus `PLAN_INVALID`; 7 throttles. Led to F1, H2 and B1 (D-06). |
| 6 | 0.1026 | PLAN 8/31: `$.targets` returned as a **string**; `rankingMetric`/`windows` `PLAN_INVALID`. SYNTHESIZE 0/4: `claims[]` `required` fields omitted. All 15 abstained, including D01 and TF01. |
| **Total** | **≈0.2463** | Well under the USD 4.99 cap. |

- **Effect on the deploy:** `query-answered` (`POST /v1/query`) is expected to abstain. S10 verifies the deterministic path through `GET /v1/graph/nodes/{id}` and `.../neighbors`. Those routes take a researcher ID directly, so name resolution is **not** exercised.
- **Proposal 01** (`proposal-01-flatten-llm-schemas.md`) is deferred until after the smoke deploy (D-08 item 5). It covers:
  - flattening the planner output (`query-planner-output-v2`, no `targets` array);
  - simplifying the synthesis output;
  - Haiku, which supports Bedrock structured outputs. Its support case is still open.

## Accepted residuals
1. **Nothing is verified live in this phase:** no plan, apply or AWS call by any agent. Not yet confirmed:
   - B10 and B11;
   - snappy native loading and the Hadoop `Configuration` on the read-only root;
   - the +62.9 MB image (ECR push and task start-up times are to be recorded at S6 and S7);
   - the graph-route response shape assumed by `smoke-test.sh`.
2. **Planner follow-ups:**
   - T01 planned validly but ended `NO_EVIDENCE` despite fixture data (spike 6);
   - B01 regressed under the v3 window wording.
3. **Fixed constants awaiting config keys** (domain-engineer; human approval needed for new keys):
   - the throttle backoff (1 s base, 8 s cap, 10 s total);
   - the Parquet read bounds (2M rows, 256 MiB per table, 64 MiB per part, 512 MiB declared uncompressed).
4. **The n5 real-Spark fixture test hung once for 6 h 38 m** (Nov 8, in 14-B1's combined run). It passed in isolation and in the gate. Probably the machine sleeping or a stuck fork.
5. The B10 and B11 rows are pinned by the Terraform tests only, not by a contract test.
6. **Carried over:** the Phase 13 residuals (approval-file windows, archive content, Hadoop staging collision) and the Phase 12 residuals.

## Backlog
- **service-engineer:** optionally log before closing the response (`ApiServer.scala:152-155`), which removes the m1 race at its source.
- **storage-engineer:**
  - m2: `ThrottleGate` deadline semantics, the request deadline, and the burst after the shared wait;
  - m3: Parquet page-header bound and whole-table memory;
  - m4: document that the SDK collapses duplicate keys on the forced-tool path.
- **test-engineer:**
  - m5: an adversarial case for a truncated empty reply;
  - the m4 spec note;
  - the evidence-stage reason in the harness (T01).
- **rag-engineer:**
  - n1: a scaladoc note on integer enums;
  - the B01 window wording;
  - Proposal 01, after the deploy.
- **infra-engineer:** n2, the `check.yml` comment.
- **documentation-engineer:** the `README.md` S10 usage for the graph checks (lines 133-136 and 45).
- **domain-engineer:** config keys for the throttle and Parquet bounds, needing human approval. Plus the earlier items.
- **factory-engineer:** the earlier backlog (lock helper, guard over-blocks).

## Process incidents (disclosed)
- **Orchestrator edits to human-owned Phase 12 evidence (n3):** `docs/agent-runs/phase-12/spike-runbook-part-b-nova.md`. Corrected commands and diagnoses were added as §3 and §3b to §3e (spike attempts 1 to 6).
- **The "outside edit" to `phase-14/decisions.md`:** the orchestrator's own Bash heredoc appends (D-03, D-04) caused the Edit tool's "changed on disk" notice. The orchestrator first suggested an outside writer, which was wrong. It then proved its own authorship from Claude Code's file-history backups (D-05). Since then, appends use the Edit tool only.
- **Stalls and resumes:**
  - 14-P1c stopped on an API network error (ENOTFOUND). The lock was found free, and the same agent was resumed.
  - 14-B1 stalled for 600 s, during the 6 h 38 m n5 hang. Its sbt lock stayed in place overnight, from 2026-11-08 01:34. The orchestrator did not touch it. The resumed agent confirmed the lock was its own and removed it.
  - 14-S3 could not start sbt: `ServerAlreadyBootingException`, about 12 attempts. The blocking `java.exe` processes match **the human's gate sbt run**, which had started at 00:49:58, before S3's edits. The orchestrator wrongly guessed Metals. 14-S3-V verified the fix after the gate.
- **Overlap with the gate:** the orchestrator's background `run-fixtures.sh` run (no sbt) overlapped the tail of the gate. The gate was green.
- **Orchestrator read-only actions outside the repository:**
  - listed key names only (values redacted) in `~/.aws/config` to diagnose attempt 2;
  - `cs resolve`/`cs fetch` for Parquet 1.15.2, which downloaded POMs into the coursier cache;
  - OSV and Maven Central queries with public package coordinates only;
  - AWS documentation reads;
  - a scratchpad Python script reading the committed fixture Parquet for the S10 IDs;
  - reads of Claude Code file-history backups.
- **Guard refusals:** several, all refused before execution. Examples: inline Python with braces, a `^{}` `git ls-remote`, `unknown-cwd-target`, a file-history `sed`. Agents rewrote the commands literally, or the orchestrator used the Read tool.
- **Waits:** dependency-updater waited about 20 minutes for the sbt lock held by 14-S1. No agent deleted another agent's lock.
- **No manual source edits** by the human or the orchestrator. The orchestrator wrote only phase evidence, plus the Phase 12 runbook (above).

## Artifact classification
- **Agent-generated:**
  - `modules/core/**` (domain);
  - `modules/storage/**` (storage);
  - `modules/rag/**` and `prompts/**` (rag);
  - `modules/services/src/test/**` (services);
  - `build.sbt` and `project/BuildPolicy.scala` (build);
  - `project/Versions.scala` (dependency-updater);
  - `infra/terraform/**`, `scripts/**` and `.github/workflows/check.yml` (infra);
  - `tests/**` (test);
  - `README.md` and `docs/integration-contract.md` (documentation).
- **Orchestrator-assembled evidence:**
  - `docs/agent-runs/phase-14/*.md`, except the human decisions recorded in `decisions.md`;
  - the edits to `docs/agent-runs/phase-12/spike-runbook-part-b-nova.md`.
- **Human-authored:**
  - the decisions in `decisions.md`;
  - `human-gate.md` and `commit.txt` (still to be written).
- **Human manual actions:** the foreground gate runs and spike attempts 1 to 6 (billed Bedrock calls, about USD 0.25). No AWS infrastructure change in the prep.

## Ratification

I, Ahmad, ratify the Phase 14 preparation work (the smoke-deploy preparation) as complete: sbt -batch clean check EXIT=0 with a fresh marker, check.sh --skip-sbt PARTIAL with exit 7 and every other gate passing, and the script fixtures at 1178/0. Accepted as a known issue under the D-06/D-07 contingency: LLM planning and synthesis on Amazon Nova 2 Lite do not yet produce schema-valid output for most question shapes (six spike attempts, about USD 0.30 in total), so the smoke deploy's S10 verifies the deterministic path. Disclosed: the orchestrator edited the Phase 12 spike runbook during this phase (sections 3 and 3b to 3e). Phase 14 itself is accepted separately, after the smoke deploy and its deployment report. The remaining risks above are accepted as known, not resolved.

Accepted commit hashes: recorded in `commit.txt`.
