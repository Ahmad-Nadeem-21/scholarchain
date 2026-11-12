# Phase 14 human gate: close (DRAFT, prepared by the orchestrator; the human adopts or edits it)

This supplements the ratified prep gate (`human-gate.md`, 2026-11-09). It covers the smoke deploy (runbook revision 2, S0 to S11, 2026-11-09 to 2026-11-11) and the Phase 14 acceptance.

## Verdict (proposed)
**Phase 14 (apply and deploy through human approval) is ACCEPTED** for the dev environment, at the bounded scope agreed in phase-13 D-02 item 7 (scope (b): loader entry points plus a small fixture load). The basis is below, with the known issues and accepted residuals listed.

## Spec gate (course-spec Phase 14)
| Gate item | Status | Evidence |
|---|---|---|
| Services are healthy and ready | **Met** | S8 `deploy.sh verify`: api `:6` desired=1 running=1, rollout COMPLETED. S10 `healthz` 200, `readyz` 200 (this needs the graph and vector pointers to be open) |
| Deployed image digests match the commit | **Met** | S8: `ecr-image-digest` and `api-taskdef-image` PASS. Image `sha256:40bb531f…` for commit `e33dcc9` (deployment report §3) |
| Smoke query returns an evidence-backed response using bounded fixtures or loaded sample data | **Met on the deterministic path; partly met overall** (D-06 contingency, D-07) | `graph-node` 200 and `graph-neighbors` 3 in each window, matching the fixture's coauthors of Alma Testfixture (D-19). **The LLM path is a known issue:** `query-answered` ABSTAINED and `claim-evidence` FAIL |
| No critical alarm remains active | **Met, by classification** | The only alarm in ALARM at S8 was `scholarchain-dev-bounded-neptune-capacity`, a **cost and capacity alarm, not a critical one**: Serverless NCU spiked to the 4-NCU maximum after the instance start and the loader run, with an hourly average of about 1.6. The human accepted it for the smoke test (D-19). _(Human: confirm this classification.)_ |
| Deployment report is archived | **Met** | `reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md` (deploy-engineer, drafted from the evidence archive `.ops/evidence/e33dcc9d7520-20261111T235150Z`, with no AWS access). Plus the verify records `reports/deployments/dev-*.md` |

## What the smoke deploy did (decisions D-10 to D-19)
- **S1 to S1b:** the bootstrap applied, and its state migrated to the S3 backend (`62f3547`, a human action).
- **S4 needed five applies, each fixed forward with a fix, a review and a human apply:**

  | Apply | What blocked it | Fix (decision) |
  |---|---|---|
  | 1 | `ec2:GetSecurityGroupsForVpc` was missing; the Neptune family was `neptune1.3` | Added the action; Neptune pinned to 1.4.8.1 with the family derived from the version (D-10) |
  | 2 | `servicediscovery:DeleteService`, `states:ValidateStateMachineDefinition` | Both added (D-11) |
  | 3 | SFN reads after the create: `ListStateMachineVersions`, plus aliases | Added, plus an untaint (D-12) |
  | 4 | Dashboard widget 7 (recursive `flatten`) | Fixed (D-13) |
  | 5 | Cloud Map perpetual replace | `ignore_changes` (D-14) |

- **S9 failed once** on the snappy native library: `/tmp` was not writable for uid 10001 on the read-only root. This was **incident 14-INC-01**, fixed with an app-owned `/tmp` `VOLUME` (D-15) and a gate re-run (D-16). It then passed twice, and the second time the graph was unchanged at 31 nodes and 50 edges.
- **S7 failed composition:** the model ID `us.amazon.nova-2-lite-v1:0` was used as a provenance version token. It was fixed by deriving the token, and the composition problems are now logged (D-17).
- **S11 ran twice:**
  - the first run was partial (`ecs:DeregisterTaskDefinition` has no resource-level support), fixed in D-18;
  - the second run completed: 144 destroyed; REMOVED 204, REMAINS 135 (the data tier, by design), UNEXPECTED 101 (stale tagging listings, verified gone by the human).

## Known issues (accepted)
1. **LLM planning and synthesis on Amazon Nova 2 Lite** fail the strict schemas.
   - Spike attempts 1 to 6 cost about USD 0.25 in total.
   - The planner returns `targets` as a string, and synthesis omits required fields.
   - **Proposal 01** (`proposal-01-flatten-llm-schemas.md`: flattening, or Haiku with Bedrock structured outputs) is deferred until after the deploy (D-08). The Haiku support case is open.
2. The deterministic smoke checks take a researcher ID directly, so **name resolution (the resolver) was not exercised live.**

## Accepted residuals
- **Cost.**
  - Neptune Serverless sat at the 4-NCU maximum for long periods: the alarm was in ALARM before any load. Proposal: a dev maximum of 2 NCU and a longer alarm window.
  - The orchestrator's estimate of the Neptune exposure is roughly USD 15-21. The realised figure (below) came in lower, at the threshold (escalation rule 6).
  - **Realised cost (Cost Explorer):** USD 10.04 gross usage, fully offset by AWS credits; see the Cost section below. The budget thresholds are still placeholders and must be replaced with real numbers (agents.md, human-approved decision 1).
- The Neptune audit log group `/aws/neptune/…` is outside the cleanup role's scope. Its final state is not recorded.
- **Gaps recorded in the deployment report:**
  - the full apply-5 checksum appears only in the archive;
  - the `f399…` digest of the retagged image is known only by its prefix;
  - task-definition revisions before `5e7f433` are not recorded;
  - S9 durations differ by source: 64, 125 and 64 s as reported against about 46, 98 and 46 s from the ECS timestamps. The reported figures probably include provisioning.
- **Fixed constants still awaiting config keys:** the throttle backoff and the Parquet bounds. Plus the backlog from earlier reviews.
- **Carried over:** the prep residuals (`human-gate.md`) and the Phase 12 and 13 residuals.

## Backlog (by owner)
- **infra-engineer:**
  - `smoke-test.sh`: check the local port is free (D-19);
  - `deploy.sh`: write `outputs.json` indented, or make `sc_json_get` tolerate minified JSON;
  - `package.sh` and `plan.sh`: use the same commit;
  - `-XX:ErrorFile=/tmp/hs_err_%p.log`;
  - the `neptune-capacity` alarm window and threshold, and a dev maximum of 2 NCU;
  - the cleanup report should confirm tagged leftovers through the service APIs;
  - ops-read `logs:DescribeLogGroups` drift: the source has it, so check live IAM;
  - test pins m2 (R2), m2/n1/n2 (R4, R9) and the comment nits;
  - `logs:DeleteLogDelivery` on refresh paths if needed.
- **storage-engineer:**
  - `ThrottleGate` deadline and burst (m2);
  - Parquet page-header and memory bounds (m3);
  - document duplicate-key collapse on the forced-tool path (m4);
  - optionally, a pure-Java Snappy codec (F6).
- **service-engineer:**
  - the QuerySpec 504 timing flake (D-16);
  - the R8 minor and nits: the masking path test, control characters, the scaladoc, the resource close, and the 64-character token cap.
- **test-engineer:**
  - m5 (a truncated empty reply);
  - F4 and F5: a smoke probe, and an image SNAPPY decode test with `--read-only --user 10001`;
  - the T01 evidence-stage reason in the spike harness.
- **build-engineer:** the Dockerfile comment and `--rm` nits (R7); F5, if test-engineer does not take it.
- **rag-engineer:** Proposal 01 after the deploy, and the B01 window wording.
- **domain-engineer:** config keys for the throttle and Parquet bounds, and optionally `models.synthesis_model_version`. Each needs human approval.
- **documentation-engineer:**
  - the README S10 graph-check usage;
  - an incident runbook entry (F7);
  - the Windows ECR wincred workaround.
- **factory-engineer:** the guard over-block on `unzip -l` (F8), plus the earlier backlog.

## Disclosures (manual actions and process)
- **Human manual actions:**
  - every AWS command: bootstrap plans and applies, `deploy.sh apply` ×7, the secrets, `package.sh`, the S9 loads, `smoke-test.sh`, `cleanup.sh` ×2;
  - one `terraform untaint` of the state machine (D-12);
  - **one ECR `put-image` retag** of tag `62623449…` onto the pushed image, which gave digest `f399…` (D-15). This was outside the scripts;
  - **re-indenting `.ops/dev/outputs.json` by hand** after each apply;
  - **`git stash` during both S11 runs**, so that `cleanup.sh` could run on a clean tree;
  - the Docker config workaround (`DOCKER_CONFIG=~/.docker-ecr`);
  - `--local-port 18080` for the smoke runs. The two port-8080 runs are INVALID evidence.
- **Orchestrator edits to human-owned Phase 12 evidence:** the spike runbook §3 to §3e (already disclosed in the prep gate).
- **Process:**
  - several agent stalls and resumes: P1c (a network error), B1 (the 6.6 h n5 hang), S3 (an sbt boot-lock collision with the human's gate);
  - one wrong orchestrator claim of an "outside edit" (D-05);
  - guard refusals that never executed.
  
  No agent made an AWS call. No agent read `.env*`, credentials, or the apply logs.

## Ratification (for the human to write)
_(I, Ahmad, ratify Phase 14 of ScholarChain (apply and deploy through human approval) as complete for dev at scope (b)…)_

Accepted commit hashes: recorded in `commit.txt`.

## Additional disclosures (human)
- **Manual Terraform state change:** after apply 3, I ran
  `terraform untaint module.stack.module.pipeline.aws_sfn_state_machine.this`
  as the tf-apply role. The state machine had been created; only the
  provider's post-create read was denied (fixed under D-12). This was done
  outside the source-controlled scripts.
- **Missing evidence:** `docs/agent-runs/phase-12/prompt.md` was never
  saved; the Phase 12 work order is not in the repository. Known gap.
- The ECR retag (`put-image`), outputs.json re-indents, stashes, the Docker
  credential workaround and the invalid port-8080 smoke runs are recorded
  above.

## Cost
Realised AWS usage, 2026-11-01 to 2026-11-11 (Cost Explorer, unblended,
RECORD_TYPE=Usage): **USD 10.04**, fully offset by AWS credits
(Credit -10.04; net ~ USD 0). Today's session may still be posting
(Cost Explorer lags up to 24 h). At the USD 10 per-run placeholder
threshold (escalation rule 6), driven mostly by Neptune Serverless during
the IAM fix-forward cycle. Accepted. From Phase 15 on, the stack does not
idle overnight.

## Alarm decision
`scholarchain-dev-bounded-neptune-capacity` is a **cost/capacity alarm,
not a critical alarm**. It fires on short Serverless NCU spikes to the
4-NCU maximum after instance start and loader runs; the hourly average was
about 1.6 NCU, and it cleared on its own. Health, readiness and smoke
checks were unaffected. The "no critical alarm" gate item is met.
Backlog: tune the threshold or evaluation window.

## Ratification
I, Ahmad Nadeem (project architect), reviewed the deployment report
`reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md`, the
evidence archives, decisions D-01 to D-19 and this close file.

**Phase 14 (apply and deploy) is ACCEPTED for dev, scope (b)**, with these
known limitations:
1. The smoke response is evidence-backed on the deterministic graph path
   only (graph-node and graph-neighbors, 3 neighbours per window). The LLM
   planning/synthesis path abstains (D-07); the fix is Proposal 01, first
   in Phase 15.
2. The researcher resolver was not exercised live.
3. Only fixture data was loaded. No real dataset has been retrieved, and
   Hadoop and Spark have not yet run on EMR. Carried into Phase 15 as the
   first priority.

Accepted commit: see commit.txt.
