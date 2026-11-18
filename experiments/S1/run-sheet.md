# S1 run sheet (experiment A, session S1), Wednesday 2026-11-18 (D-13; was Tue Nov 17)

Owner: experiment-engineer (text only; the experiment engineer runs none of these cloud steps). Authored 2026-11-16 (exp-x7) from D-07, D-08, D-09 and agent reports 62, 64, 66, 67, 70, 71, 72. Status: DRAFT, NOT APPROVED, NOT RUN. Label: every number below is COMPUTED or ESTIMATED (UNVERIFIED prices), none is measured. Design record: `experiments/A/manifest.yaml`. Older command text: `experiments/A/commands-s1.txt` (still valid for steps 1 to 5 there; this sheet adds D-07 and D-08 changes and puts everything in order).

SCOPE FREEZE (D-09): nothing here asks for a new feature. The only open `PLACEHOLDER` values are T0 and the angle-bracket values the human fills on the day; the priority-list command (step 4.7) is filled in from report 74 (storage-s9).

## 0. Session frame

| Item | Value |
|---|---|
| T0 | 09:00 CST on Wed 2026-11-18 (D-13, the human's figure; the time when the human starts `deploy.sh apply`; every offset below is T0 + h:mm). The human writes the UTC equivalent into `timeline.txt` (all raw timestamps are UTC): this sheet does not convert it, because the zone behind "CST" is not stated here |
| Environment, Region | dev, us-east-1 |
| Session cost cap | USD 5.50 (D-03 item 9, S1) |
| Wall-clock limit | the human's latest teardown start 15:00 CST (T0 + 6:00) plus the teardown tail: the session ends about 15:36 CST (T0 + 6:36). The A manifest's 6 h limit applies to the teardown START (met at 15:00); the computed END is 36 min later. The earlier infra-a1 figure T0 + 5:50 is superseded by D-13 |
| Latest teardown start | 15:00 CST (T0 + 6:00), D-13, the human's figure (was T0 + 5:10 in the A manifest). The computed timeline below starts teardown at T0 + 5:20 = 14:20 CST. COST BINDS EARLIER: stop rule A12, teardown start no later than T0 + 5:37 = 14:37 CST (section 2) |
| EMR stop rule | the USD 3.00 figure measures EMR cluster spend only (D-07 item 2, definition b, `--emr-cost-definition emr_clusters_only`). Over 3.00: `--load-scope reduced` |
| Cumulative gross | 11.32 spent before S1; pause at USD 18 (D-03; D-07 item 3 asks 19, pending ratification), hard stop 22 |
| Abort lines | see section 3 |
| Approvals to hold before T0 | manifest sha256 of `exp-a-emr` and `exp-a-smoke` (printed by their dry-run), D plan hash is not needed for S1, the `plan.sh` checksum and manifest checksum, the human-gate line for the USD 3.00 definition |

## 1. Prerequisites (all must be true before T0; the human checks each and writes the time)

1. Gate 2 green (the human), the whole fold-in committed, the working tree clean, HEAD equals the commit the plan records.
2. Spike 7 rerun passed (D01 and TF01 reach SYNTHESIZE, D-05).
3. Bootstrap planned and applied by the human (includes the `neptune-restore` policy part and the count role statement, both approved in D-09). No bootstrap change is needed for the graph-count role (infra-a7).
4. AWS Budgets alerts confirmed ACTIVE (escalation rule 6).
5. Uploads done by the human per `datasets/RUNBOOK-phase15.md` section 8.3, one `aws s3 cp` per file, no recursive delete. Verify each with `aws s3 ls` (size) and the `.sha256` sidecars; record the results in `experiments/A/raw/S1/uploads.txt` (append, UTC):
   - `subset/dblp/snapshot_date=<D>/subset_rule=dblp-subset-v1/size=<S>/dblp-subset.xml` for n10000, n30000, n100000. Expected local sha256 (dataset-d5, report 64):
     - n10000 5,859,408 bytes cf9f44e7200731945269767685f260b312eef61d42efab25f21fef37869bff6c
     - n30000 17,573,844 bytes 377922f6cacbd1f14818ae02f3519cb5dceac6ff03df2fbaa642dd73d1dffa25
     - n100000 58,554,170 bytes fe9f970e4194232a83f23a86252118f56536050d0ca3f8530f4b7633c0956875
   - `raw/dblp/snapshot_date=<D>/dblp.dtd` (13,134 bytes, sha256 2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6; `prepare` refuses a size without an s3 .dtd dtd-path), the gz originals, `build-manifest.json` (sha256 99ee6d1786ad7ac942c466a7ce3749ddce13f6cae28486db1ea2e4db0c02b438), per-size enrichment files.
   - Expected output: all sizes listed, byte counts equal. Stop if any differs: do not start.
6. The gold, benchmark and smoke question are ready: `SCHOLARCHAIN_SMOKE_QUESTION` text from the human (1 to 300 chars).
7. `SCHOLARCHAIN_OPS_DIR` set (the evidence directory); `experiments/A/raw/S1` does not exist yet (raw files are never overwritten).
8. The values of `exp-a-emr.manifest` and `exp-a-smoke.manifest` are DECIDED and filled (D-18, exp-x11): dataset_snapshot dblp-2026-11-01, config_version cfg-v1, approval_ref `docs/agent-runs/phase-15/human-gate.md#s1-exp-a-emr` (smoke: `#s1-exp-a-smoke`), the three run IDs (section 1a), the curated bucket in the output prefixes, the RAW/ENRICH prefixes, SNAPSHOT_* 2026-11-16, ER_DECIDED_AT 2026-11-18T00:00:00Z, GRAPH_WINDOWS 2015-2018,2019-2023,2015-2023, template_sha256 76e96bd58fa6bc41de14953fc7bfed76c85eee36984042af72583ed38648f9ca (exp-x10), and the Spark core-config params of section 1b. No `TBD-human` is left in either manifest (BRIDGE_SAMPLE_SIZE = 256 and BRIDGE_RANDOM_SEED = 42). The human only checks that `scripts/pipeline-input-template.json` still hashes to the template_sha256 and that the working tree is clean.
9. SSO access check (done by the human on 2026-11-16, D-10): the human's SSO role (AWSReservedSSO_AdministratorAccess) passed `s3 ls` on the curated bucket graph prefix, a PutObject to `.../scope=bounded/staging/sso-check.txt` and a GetObject back, so curated read/write and the KMS encrypt/decrypt work. No policy change was needed. The 40-byte object `s3://<curated bucket>/graph/env=dev/scope=bounded/staging/sso-check.txt` is a KNOWN RETAINED object (see 4.11).
10. A laptop with the `scholarchain` SSO profile and `sbt` is ready for sections 4.9 and 6; no Titan caller (spike, Phase 9 live spec, manual query) is scheduled for the vector load window (section 6).

## 1a. Pipeline input parameters and the keys they produce (checked 2026-11-17 against `scripts/pipeline-input-template.json`, exp-x8)

The human reports all uploads done (REAL-DATA). `<raw bucket>` stands for `scholarchain-dev-raw-<12-digit account>` (the sheet does not print the account id). D = 2026-11-01 (DBLP snapshot date), E = 2026-11-16 (enrichment fetch date). Every prefix value ends with `/` because the template concatenates `size=` directly after it (`scripts/pipeline-input-template.md` lines 137-154). Parameter values may use only `A-Z a-z 0-9 . _ : / = , + @ -` (the template .md "Parameters" section), which these satisfy.

| `--param` | Value |
|---|---|
| RAW_SUBSET_PREFIX | `s3://<raw bucket>/subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/` |
| RAW_DBLP_PREFIX | `s3://<raw bucket>/raw/dblp/snapshot_date=2026-11-01/` |
| ENRICH_OPENALEX_PREFIX | `s3://<raw bucket>/subset/openalex/snapshot_date=2026-11-16/subset_rule=openalex-subset-v1/` |
| ENRICH_CROSSREF_PREFIX | `s3://<raw bucket>/subset/crossref/snapshot_date=2026-11-16/subset_rule=crossref-subset-v1/` |
| ENRICH_ORCID_PREFIX | `s3://<raw bucket>/subset/orcid/snapshot_date=2026-11-16/subset_rule=orcid-subset-v1/` |
| SNAPSHOT_OPENALEX, SNAPSHOT_CROSSREF, SNAPSHOT_ORCID | `2026-11-16` each (D-18 item 11; ORCID's completion date 2026-11-17 stays in the dataset provenance only) |
| `--size` labels and run IDs (D-18 items 4-6: `run:v1:` plus the first 32 hex of sha256 of the exact UTF-8 string `scholarchain-s1|dblp-2026-11-01|<size>|attempt1`; a retry increments `attemptN`) | `n10000=run:v1:8153fe37ecf99b60c14f1cc326ab1ab4`, `n30000=run:v1:43e64f88020ce7564c20d914ecfc6eea`, `n100000=run:v1:25d3d85f7f59781881e1fcd9d4478353`; `--loader-size n100000` (the label `full` was uploaded for enrichment but is not run). The run dir names are these ids with `:` as `_` |

Keys read per size label S (from the template, `scripts/pipeline-input-template.json` lines 18-26), all under `<raw bucket>`:

| Template line | Key |
|---|---|
| 18 DBLP input | `subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/size=S/dblp-subset.xml` (5,859,408 / 17,573,844 / 58,554,170 bytes for n10000 / n30000 / n100000) |
| 19 DTD | `raw/dblp/snapshot_date=2026-11-01/dblp.dtd` |
| 23 openalex-works | `subset/openalex/snapshot_date=2026-11-16/subset_rule=openalex-subset-v1/size=S/openalex-works.jsonl.gz` |
| 24 openalex-authors | `subset/openalex/snapshot_date=2026-11-16/subset_rule=openalex-subset-v1/size=S/openalex-authors.jsonl.gz` |
| 25 crossref-works | `subset/crossref/snapshot_date=2026-11-16/subset_rule=crossref-subset-v1/size=S/crossref-works.jsonl.gz` |
| 26 orcid-records | `subset/orcid/snapshot_date=2026-11-16/subset_rule=orcid-subset-v1/size=S/orcid-records.jsonl.gz` |

Result: the parameters produce exactly the uploaded keys; no mismatch with the template. The object counts the human gave fit 4 size folders (n10000, n30000, n100000 and full) x (data file + `.sha256` + `.provenance.json`): openalex 4 x 2 x 3 = 24, crossref 4 x 1 x 3 = 12, orcid 4 x 1 x 3 = 12. Two points to confirm, neither a mismatch: (a) the `filter-manifest.json` that `datasets/RUNBOOK-phase15.md` lines 89 and 200 upload next to the openalex files is not in the 24, so it was not uploaded or was counted elsewhere; the template does not read it, so nothing depends on it, but the provenance of the match rates would be missing from the raw bucket; (b) the `full` enrichment folders are uploaded but unused in A. Before T0 the human runs the verification listing: `aws s3 ls s3://<raw bucket>/subset/dblp/snapshot_date=2026-11-01/subset_rule=dblp-subset-v1/ --recursive | grep 'dblp-subset.xml$'` (three lines with the byte counts above), the same `ls` for `raw/dblp/snapshot_date=2026-11-01/dblp.dtd` (13,134 bytes) and for each `size=S/<file>.jsonl.gz` of the four enrichment keys per size (12 objects for the three run sizes), and saves the output in `experiments/A/raw/S1/uploads.txt`.

## 1b. Spark core-config params (infra-a11, report 86; exp-x10)

The audit (report 86) found that only the Spark step loads core config, and the pipeline template had no values for eight keys, so the Spark step would have failed. The template (`scripts/pipeline-input-template.json`, sha256 76e96bd58fa6bc41de14953fc7bfed76c85eee36984042af72583ed38648f9ca) now passes them as `--conf spark.yarn.appMasterEnv.SCHOLARCHAIN_<KEY>={{PARAM}}`. These eight `--param` values have no defaults; `prepare` refuses without them. They are already written into the `step=pipeline` line of `experiments/exp-a-emr/exp-a-emr.manifest`:

| `--param` | Value | Source |
|---|---|---|
| GRAPH_POLICY_VERSION | `graph-policy-v1` (filled, D-18 item 14) | human decision |
| IDENTITY_POLICY_VERSION | `identity-policy-v1` (filled, D-18 item 15). It feeds ResearcherId: pick once. The api's untracked `.ops/dev.tfvars` `extra_environment` MUST carry the same two values (graph-policy-v1 and identity-policy-v1; it currently holds the Phase 14 smoke values, which must not be carried into the run); nothing compares them | human decision |
| BRIDGE_ALGORITHM | `participation-coefficient-v1` | the only supported algorithm (SparkJobSettings.scala:417-418) |
| BRIDGE_SAMPLE_SIZE | `256` (filled; D-18 item 16: no Spark default exists, reference-v1.yaml:76 null, Config.scala:259-260 required). Unused by the exact algorithm (SparkJobSettings.scala:425) and not part of the run ID or config digest; recorded only in the run metrics (agent-report-90) | human decision |
| BRIDGE_RANDOM_SEED | `42` (filled, D-18 item 17); unused by the exact algorithm | human decision |
| QUERY_MAX_GRAPH_LIMIT | `100` | api default, stack variables.tf:243-258 |
| QUERY_MAX_VECTOR_LIMIT | `100` | same |
| QUERY_MAX_PATH_DEPTH | `4` (part of the run ID) | same |

Format rules enforced by `prepare`: versions match `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`; limits and the sample size are positive integers; the seed is a signed integer of at most 18 digits.

Bridge stage runtime at n100000 (COMPUTED, UNVERIFIED, agent-report-90): the exact participation-coefficient bridge stage is O(E) per window with no iteration, about tens of seconds to 2-3 minutes on cluster S (m5.xlarge, 1 primary + 2 core), negligible next to the EMR window. The iterative stages (connected components, community detection, k-core) dominate, roughly 10-50x the bridge stage; check `run-stats.json` `stageDurations` per size to see which stage dominates, and record it with the other per-stage times.

Expected output in the EMR-phase step log (`runner/step-1-pipeline.log` of the run-experiment evidence): `::check:: spark-core-config-params PASS`, and the eight values recorded as `param=` lines in the approved bundle.
Stop: a missing parameter or an empty value (exit 3, the open-placeholder refusal) or a malformed value (exit 2, naming the parameter): nothing is started; the human fixes the manifest, commits it and re-approves its new sha256. `prepare` must also print no such refusal for any `TBD-human` left in the manifest. The template must be committed and equal to HEAD (run-experiment.sh refuses otherwise) and its sha256 must equal the `template_sha256` in the manifest (now 76e96bd58fa6bc41de14953fc7bfed76c85eee36984042af72583ed38648f9ca); if infra changes the template again, both change.

## 2. Computed timeline (T0 relative; computed from infra-a1 and exp-x6, not measured)

| Offset | Step | Expected duration | Who |
|---|---|---|---|
| (before T0) | plan, approvals | outside the stack, no cost | human, infra-engineer authored |
| 0:00-0:30 | apply, verify, smoke fixtures | 30 min | human apply; deploy-engineer verify |
| 0:30-3:30 | EMR phase H then S (`exp-a-emr`) | 3 h (H 1.25 h, S 1.75 h incl. create and terminate, infra-a1, UNVERIFIED split) | human |
| 3:30-3:45 | EMR cost figure, stop rule, priority list (laptop), upload keys, loaders dry-run | 15 min (10-min program bound plus upload and checks; overlaps the cost step) | human, laptop |
| 3:45-5:05 | loaders: graph and run 62 min, then vectors 18.2 min at 55/min | 80 min | state machine |
| 5:05-5:20 | smoke with the real-data question (run-experiment.sh), neighbour probe | 15 min | human, or experiment-engineer on the human's explicit go (smoke); human (probe) |
| 5:20-5:56 | cleanup inventory/plan/apply SESSION with the Neptune final snapshot | about 36 min: about 10 min inventory, plan and gates, 20 min destroy, about 6 min snapshot | human apply |

Clock times at T0 = 09:00 CST (computed; the offsets above plus 9:00): apply done 09:30; EMR phase done 12:30; priority list and keys upload 12:45; loaders done 14:05; smoke done 14:20 = planned teardown start; planned teardown done 14:56; the human's latest teardown start 15:00; end at that start about 15:36 (D-13: teardown plus snapshot about 36 min).

Plain statement on time (D-13): the planned timeline starts teardown at T0 + 5:20 (14:20 CST), 40 min before the human's latest teardown start (15:00), and ends at T0 + 5:56 (14:56). The old problem, 10 min over the former T0 + 5:10 latest start, no longer exists; the slack is 40 min before the 15:00 limit. If teardown starts at the 15:00 limit, the session ends about 15:36 (T0 + 6:36).

Cost (recomputed at D-13; baseline USD 0.36 per hour, all prices UNVERIFIED): infra-a1 gives 5.24 at an end of T0 + 5:30 and 5.36 at T0 + 5:50, which is a straight line of 0.36 per hour: total(end) = 5.24 + 0.36 x (end - 5.5 h). The priority-step and snapshot minutes are inside the end time, so they are NOT added again. CORRECTION: exp-x7 added 0.04 and 0.09 on top of the range and so over-stated by those amounts; the corrected figures are below.

| Case | Teardown start | End | Projected total (USD) | Versus cap 5.50 | Versus A5 5.20 |
|---|---|---|---|---|---|
| planned timeline | T0 + 5:20 (14:20) | T0 + 5:56 (14:56) | 5.24 + 0.36 x 0.433 = 5.40 | margin 0.10 | projected total above 5.20 |
| COST-BINDING latest start | T0 + 5:37 (14:37) | T0 + 6:13 (15:13) | 5.24 + 0.36 x 0.717 = 5.50 | zero margin | above |
| the human's latest start | T0 + 6:00 (15:00) | T0 + 6:36 (15:36) | 5.24 + 0.36 x 1.1 = 5.64 | OVER the cap by 0.14 | above |

PLAINLY: at the human's latest teardown start of 15:00 CST the projected session cost, 5.64, EXCEEDS the USD 5.50 cap by about 0.14 (0.08 if the teardown tail were 26 min instead of 36). No cap is changed here. The 15:00 limit stays as written, and the binding rule is the cost-driven stop A12 below: teardown starts no later than 14:37 CST (T0 + 5:37), or earlier if A4, A5 or A11 fire. Accrued spend (the cost before the teardown tail) reaches USD 5.20 (A5) at T0 + 5:23 (14:23 CST) on the same line: A5 therefore fires about 3 min after the planned teardown start, so in practice the planned timeline is the cost-feasible one and any overrun of the smoke or probe past about 14:23 breaches A5. The linear model is crude (the non-baseline costs are spent earlier), so the human compares it with the console spend at T0 + 4:30, T0 + 5:00 and at the teardown start. EMR figure 3.60 (D-18, two clusters; exp-x11 check): the 5.40 above assumes the EMR phase costs about 3.30 (infra-a1: EMR clusters about 2.16 plus about 1.1 of baseline during the 3 h). The total moves one-for-one with the real EMR-phase figure X: total at the planned end = 5.40 + (X - 3.30). So it stays at or below 5.50 only if X <= 3.40; with X = 3.60 (the manifest cap) the projection is 5.70, over the cap by 0.20, and A12's teardown-start line moves earlier by 0.30 / 0.36 = 0.83 h (to about T0 + 4:47). If the human wants a guarantee that S1 cannot exceed 5.50 even when the EMR phase reaches 3.60, drop n30000 FIRST: it is the cheapest cut (about 0.65 USD, infra-a1) that keeps both ends of the scaling comparison (n10000 and n100000), loses no loaded size (the loaders run n100000 only), and leaves the canary in place; dropping it gives 5.05 at X = 3.60. That is a manifest change before approval (remove its `--size` and `--output-prefix`), not a change during the run. The next cut would be the reduced graph scope (0.25-0.30). If the n10000 canary runs over twice its estimate, drop n30000 anyway (infra-a1).

Cumulative gross: 11.32 + 5.40 = 16.72 planned (16.96 at the 15:00 start), below the 18 pause point.

## 3. Stop and abort lines (each is a human decision; no agent scales or deletes anything)

| Id | Line | Action |
|---|---|---|
| A1 | canary: n10000 on H or S fails or runs over 2x its estimate | stop, report FAILED, no further sizes |
| A2 | EMR cluster spend figure above USD 3.00 (definition b) | `--load-scope reduced` (the script refuses full above 3.00) |
| A3 | any EMR cluster active at T0 + 3:30 | human terminates through the approved path, reported |
| A4 | estimated session spend would exceed USD 5.50 | stop new work, go to cleanup (section 4.11), escalate (rule 6) |
| A5 | PROPOSED early warning: actual accrued spend reaches USD 5.20 (on the linear estimate, T0 + 5:23 = 14:23 CST) | stop optional steps (neighbour probe, extra exports), go to cleanup |
| A6 | wall clock: teardown not started by the human's latest start T0 + 6:00 (15:00 CST; the planned start is T0 + 5:20) | start the SESSION cleanup at once. Superseded as the binding rule by A12 |
| A12 | COST-DRIVEN, binding (D-13). Projected total at teardown start T0 + 5:37 (14:37 CST) is 5.50 with a 36-min teardown; the human's 15:00 start would project 5.64, over the cap | start the SESSION cleanup no later than 14:37 CST, or at once when A4, A5 or A11 fires. No cap is changed. The 15:00 limit stays written as the human's figure |
| A7 | cumulative gross 18 (19 if ratified): pause and report; 22: hard stop | rule 6 |
| A8 | the loaders execution fails | keep evidence; rerun only with `--loaders-attempt 2` if time and cost allow, otherwise cleanup |
| A9 | the final snapshot fails at teardown (UNVERIFIED: cleanup role with the KMS key) | stop and report: Neptune keeps billing, do not retry blindly (infra-engineer, then a human decision); S2 falls back to reload |
| A11 | D-10 (approved, text only). If Spark COMPLETE comes later than T0 + 3:40, or spend reaches USD 5.20 (A5): KEEP step 4.7 (the priority file is still built, 1-3 min), then run step 4.7b: truncate the priority file to its header plus the first 100 keys, upload it as `.../priority/<RUN KEY>-short.txt` (one `aws s3 cp`, the full file is not overwritten), and pass the short key as `--vector-only-keys-uri` in 4.8. The in-session vector load then embeds about 100 vectors (1.8 min at 55/min instead of 18.2 min) and the overnight laptop load (4.12) embeds the rest, about T minus T/11 minus 100 = about 9,900 (180 min = 3.0 h at 55/min, instead of 2.73 h). `start-loaders` without `--vector-only-keys-uri` is still NOT allowed (the vector loader would try about 10,000 embeds, about 3 h, over its 1 h task timeout). Checked 2026-11-16 in `scripts/run-bounded-pipeline.sh` and `infra/terraform/modules/pipeline/main.tf`: there is no flag, argument or state that skips the vector loader, so the short key file is the only mechanism used; nothing is invented |
| A10 | no production code, config, prompt or threshold change during the run | a change means a new run and a new manifest |

## 4. Commands in order

Run from Git Bash at the repository root. `<ANGLE>` values are filled in on the day. Every step lists its expected duration, expected output and stop condition. Operators: **H** = the human, **D** = deploy-engineer (agent, only the agent-runnable steps), **L** = the laptop (the human's machine), **E** = experiment-engineer (collection after the fact, and `scripts/run-experiment.sh` only on the human's explicit go with the approved manifest; deploy-engineer does not run it).

### 4.1 Plan (H, before T0, no stack cost)

    bash scripts/plan.sh --env dev --set-var keep_final_snapshot=true [--set-var container_insights=true] [--var-file <untracked tfvars>]

keep_final_snapshot must be in the plan that CREATES the cluster. Expected: dev plan with the cluster created with `skip_final_snapshot = false`; the plan prints the plan directory, plan sha256 and manifest sha256; per infra-a6 no data-tier resource is destroyed or replaced. Stop if the plan destroys or replaces anything stateful, or if keep_final_snapshot does not appear in the manifest as `tfvar_keep_final_snapshot=true`.

### 4.2 Apply (H only, human-only step, T0 starts here)

    bash scripts/deploy.sh apply --env dev --plan-dir <plan dir> --approved-checksum <plan sha256> --approved-manifest-sha256 <manifest sha256> [--accept-stateful-actions only if the plan says so and the human agrees]

Expected: about 20-30 min; the outputs file is written; exit 0. Stop: any gate refuses, or apply fails (keep the output, go to cleanup).

### 4.3 Verify and fixtures smoke (D)

    bash scripts/deploy.sh verify --env dev
    bash scripts/smoke-test.sh --env dev

Expected: every `::check:: NAME PASS`, exit 0, about 5 min. Stop: any FAIL (exit 5): do not start the EMR phase; report to the human.

### 4.4 Metadata and clock (H, with E collecting the text)

Start polling (`experiments/common/cw_export_commands.txt` section 1) and write `experiments/A/raw/S1/METADATA.json` from `experiments/common/metadata.template.json` (commit SHA, dataset snapshot, config version, limits, Region, run IDs, T0 UTC, `clock_offset_s` against an NTP source). Append each event to `experiments/A/raw/S1/timeline.txt` (UTC, append-only). Expected 5 min, inside 0:00-0:30.

### 4.5 EMR phase (H; manifest exp-a-emr)

    bash scripts/run-experiment.sh --manifest experiments/exp-a-emr/exp-a-emr.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-a-emr/exp-a-emr.manifest --approved-manifest-sha256 <sha256 from the dry-run>

Expected: the step log shows `::check:: spark-core-config-params PASS` (section 1b; stop if it is missing or the step refuses with exit 2 or 3). Then about 3 h; ends at EmrPhaseDone, both clusters terminated, run record `$SCHOLARCHAIN_OPS_DIR/dev/experiments/exp-a-emr-<sha12>-<UTC>/run-record.env` holds `step_1_pipeline_prepared_dir` (use as DIR) and `step_1_pipeline_bundle_sha256_derived` (BUNDLE_SHA). Stop: A1, A3. The dtd-path and the split size 8 MiB (HADOOP_SPLIT_MAX_SIZE default 8388608) are inside the approved bundle.

**Measurement for experiment A (computed vs measured mapper counts).** After each size's dblp-extract step, record the Hadoop job counter for launched map tasks (`TOTAL_LAUNCHED_MAPS`, or the job's number of splits) from the step output or the job history into `experiments/A/raw/S1/sizes/<label>/hadoop-counters/dblp-extract.txt`. Computed expectation at `split.maxsize` 8 MiB on the UNCOMPRESSED subset (FileInputFormat rule with the 1.1 slop; COMPUTED, NOT MEASURED, EMRFS split rule UNVERIFIED):

Split size is 8,388,608 bytes (8 MiB, HADOOP_SPLIT_MAX_SIZE default in the approved bundle). Two readings of the expected count are recorded and NEITHER is chosen; the observed counter decides (exp-x8). (R) = expected by Hadoop FileInputFormat rule (cut while remaining/split > 1.1); (C) = plain ceil(size / split).

| size | uncompressed bytes | size / 8 MiB | (R) FileInputFormat rule | (C) plain ceil | OBSERVED launched maps (fill in S1) |
|---|---|---|---|---|---|
| n10000 | 5,859,408 | 0.698 | 1 | 1 | ____ |
| n30000 | 17,573,844 | 2.095 | 2 | 3 | ____ |
| n100000 | 58,554,170 | 6.98 | 7 | 7 | ____ |
| full (not run in A) | 75,416,343 | 8.99 | 9 | 9 | not run |

Note on the human's 1/3/8: plain ceil at 8 MiB gives 7 for n100000 (6.98), not 8. The counts 1/3/8 come out of a split size of 8,000,000 bytes (8 MB decimal; ratio 7.32), where the rule also gives 1/3/8. The configured value is 8,388,608, so the two readings differ only for n30000 (2 versus 3). Also record the split size that the job configuration really used.

The A report states computed versus measured for each size; a difference is kept and reported, not corrected.

### 4.6 EMR cost figure and stop rule (H; D may prepare the read-only exports)

    export RAW=experiments/A/raw/S1
    mkdir -p $RAW/emr $RAW/cost
    aws emr describe-cluster --cluster-id <j-ID of H> --output json > $RAW/emr/describe-cluster-H.json
    aws emr describe-cluster --cluster-id <j-ID of S> --output json > $RAW/emr/describe-cluster-S.json
    aws emr list-steps --cluster-id <j-ID of H> --output json > $RAW/emr/list-steps-H.json
    aws emr list-steps --cluster-id <j-ID of S> --output json > $RAW/emr/list-steps-S.json
    python experiments/A/tools/emr_phase_cost.py --cluster H=$RAW/emr/describe-cluster-H.json --cluster S=$RAW/emr/describe-cluster-S.json --hours-since-deploy <hours> --out $RAW/cost/emr-phase-cost.json --label REAL-DATA

Expected: the file lists both definitions; the human uses the EMR-clusters-only figure (D-07 item 2), expected about 2.2, so FULL scope. About 5 min; a raw file is never overwritten (`set -o noclobber`). Stop: A2.

### 4.7 Priority list (L, between Spark COMPLETE and start-loaders; expected 1-3 min including the sbt start)

The keys file is built from the run's own `semantic/summaries` table (rag-r9: summary IDs depend on the produced text, so this cannot be done earlier) by `PriorityKeysMain` (storage-s9, report 74; D-09 placement a). It removes the held-out keys (`--holdout-modulus 11`) BEFORE its quotas and cap, and it is deterministic and text-only (no model call, no Titan call: read-only S3 GETs plus one put). Credentials need S3 read on the run prefix and put on `.../priority/*`. The program reads only the four `SCHOLARCHAIN_*` variables below. Fill `<RUN DIR>` (the Spark run directory under `graph/env=dev/scope=bounded/run=`) and the run ID from the n100000 run pointer in `run-record.env` / `pipeline-evidence.env`. RUN IDs look like `run:v1:<hex>` and `start-loaders --vector-only-keys-uri` refuses a colon (the script allows only `[A-Za-z0-9_=./-]` in the key), so the keys objects are named with a colon-free RUN KEY: the run ID with every `:` replaced by `_` (for example `run_v1_<hex>`). Derive it once, in the shell that runs 4.7, 4.7b and 4.8: `RUN_ID='<the run ID>'` then `RUN_KEY=$(printf '%s' "$RUN_ID" | tr ':' '_')` and `echo "$RUN_KEY"` (must print a value with no colon). PriorityKeysMain's `--output` MUST use RUN_KEY, not the run ID (below: `.../priority/<RUN KEY>.txt`); `<RUN KEY>` in every command of 4.7, 4.7b and 4.8 is that value. The sheet is not run without the S1 stop rule A11 below being read first.

    aws sso login --profile scholarchain
    cd C:/Users/konum/Documents/scholarchain && { \
      eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
      SCHOLARCHAIN_ENV=dev SCHOLARCHAIN_RUN_SCOPE=bounded SCHOLARCHAIN_AWS_REGION=us-east-1 \
      SCHOLARCHAIN_AWS_ACCOUNT_ID=<12-digit account> \
      sbt -batch "storage/runMain scholarchain.storage.cli.PriorityKeysMain --output-root s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR> --output s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>.txt --holdout-modulus 11"; \
      rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; echo EXIT=$rc; }
    export KEYS_URI=s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>.txt
    printf '%s' "$KEYS_URI" | grep -Eq '^s3://[^:]*$' && echo KEYS_URI_OK || echo KEYS_URI_HAS_COLON     # must print KEYS_URI_OK before 4.8

The output key is exactly `s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>.txt` (a `.txt` under the curated graph prefix, which is what start-loaders validates). A `<RUN KEY>.txt.sha256` sidecar is written next to it; both are written once (an identical rerun is a no-op, different content exits 5). Exit codes: 0 done; 2 config; 3 arguments or an unusable run directory; 4 client not built; 5 refused (different object exists, wrong run scope, load gate not met); 6 transient fault or the 10-minute budget used up; 9 unexpected.

Expected output and checks (all must hold, otherwise stop and read the message):
- exit 0 (`EXIT=0`), seconds to a couple of minutes plus about 1 min of sbt start: 1-3 min in all.
- `selected=` near 950 (the quotas sum to 950; the cap of 1,000 is not binding).
- every theme (distributed-parallel, data-management, wireless-iot) shows a match count above 0. A thin theme shows as a low count and is reported, not padded.
- `decodeRejects=0`.
- the file has `#` header lines (policy version and digest, run ID, snapshot ID, table path and digest, modulus 11, counts per type, held-out drops, decode rejects, unparsed profiles) and no timestamp; save its sha256 from the sidecar as raw.
- later, in step 4.8's loader output, `allowlistUnmatched=0` (the keys file must match this run's table).
Stop: a non-zero exit, no key selected (nothing is written), `decodeRejects` above 0, or a theme with zero matches that the human does not accept. A failure here does NOT block the S1 loaders by itself, but start-loaders without `--vector-only-keys-uri` is NOT allowed (stop rule A11).

### 4.7b Short priority file (L and H; ONLY under stop rule A11; about 2 min, no AWS write except one upload)

The full priority file is still built by 4.7 and stays untouched. The short file keeps the header and the first 100 keys: the keys are ordered score descending, key ascending, so these are the highest-scored keys, and the held-out keys are already excluded. The header text still describes the FULL file; do not edit it (the short file's own sha256 is the record). Run in a local work directory on the laptop (untracked; replace `<RUN KEY>` and `<curated bucket>`; no secret appears below). Default no-overwrite: `set -o noclobber`.

    set -o noclobber
    aws s3 cp s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>.txt priority-full.txt
    grep -c '^#' priority-full.txt                       # prints N, the number of header lines
    head -n <N> priority-full.txt | grep -vc '^#'        # must print 0: the header is exactly the first N lines
    head -n <N + 100> priority-full.txt > priority-short.txt      # write the number, for example N = 14 gives head -n 114
    grep -c '^#' priority-short.txt                      # must print N
    grep -vc '^#' priority-short.txt                     # must print 100 (the key lines)
    sha256sum priority-short.txt > priority-short.txt.sha256       # keep as raw evidence
    aws s3 ls s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>-short.txt     # must print NOTHING (the key does not exist yet)
    aws s3 cp priority-short.txt s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>-short.txt
    export KEYS_URI=s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>-short.txt
    printf '%s' "$KEYS_URI" | grep -Eq '^s3://[^:]*$' && echo KEYS_URI_OK || echo KEYS_URI_HAS_COLON     # must print KEYS_URI_OK before 4.8

`aws s3 cp` overwrites, which is why the `ls` check comes first; the full file `<RUN KEY>.txt` and its sidecar are not named by any write command here. Stop: a check prints a different number (a blank line or a header in the middle of the file), the `ls` prints an object, or KEYS_URI_HAS_COLON is printed. Then 4.8 runs with this `$KEYS_URI`; the vector loader output must still show `allowlistUnmatched=0` and about 100 embedded. Disclose in the A report that the S1 smoke ran on the 100 top-scored priority vectors and the rest were loaded overnight.

### 4.8 Loaders (H only, human-only step; one StartExecution)

Before the dry-run: `$KEYS_URI` is the 4.7 key (or the 4.7b `-short` key under A11), built from RUN_KEY, and its check printed `KEYS_URI_OK` (no colon after the scheme: the script accepts only `[A-Za-z0-9_=./-]`).

    bash scripts/run-bounded-pipeline.sh start-loaders --env dev --prepared-dir "$DIR" --approved-bundle-sha256 "$BUNDLE_SHA" --emr-phase-cost-usd <EMR figure> --emr-cost-definition emr_clusters_only --load-scope full --vector-only-keys-uri "$KEYS_URI" --dry-run
    bash scripts/run-bounded-pipeline.sh start-loaders --env dev --prepared-dir "$DIR" --approved-bundle-sha256 "$BUNDLE_SHA" --emr-phase-cost-usd <EMR figure> --emr-cost-definition emr_clusters_only --load-scope full --vector-only-keys-uri "$KEYS_URI"

(`--load-scope reduced --reduced-window <YYYY-YYYY>` only under A2.) The vector loader always runs with `--max-requests-per-minute 55 --holdout-modulus 11` (pipeline Terraform variables), plus `--only-keys-file $KEYS_URI`, where `$KEYS_URI` is the 4.7 output key `s3://<curated bucket>/graph/env=dev/scope=bounded/priority/<RUN KEY>.txt` (the script checks: same curated bucket, graph prefix, `.txt`, no `..`; the dry-run must print it). The vector loader prints `allowlistUnmatched`, which must be 0. Expected about 80 min: graph and run loaders 62 min (UNVERIFIED), vectors about 1,000 embeds at 55/min = 18.2 min; evidence `loaders-input-<N>.json`, `loaders-evidence-<N>` in the prepared directory. Stop: A8. Rerun only with `--loaders-attempt 2`. No other Titan caller during this step (55 of the 60 requests/min).

**M-items to record (E collects; the human saves, raw, immutable):**

- Graph load duration and the load report: `s3://<curated>/graph/env=dev/scope=bounded/staging/load-reports/<run id>/<UTC time>.json` (graph-load-report-v1; `metrics.labels[]` kind, label, inRun, sent, skippedByScope). This object is the authoritative reference for S2's count gate: copy it and note its exact key in `$RAW/loaders/load-report-key.txt`. The S2 comparison value is inRun minus skippedByScope per label.
- Neptune `VolumeBytesUsed` and I/O requests (CloudWatch AWS/Neptune, 60 s) for the load window, NCU series, load errors.
- Vector loader output: `deselected=N` (the held-out count, about T/11), `unmatched` (must be 0), the count embedded, the resulting index count.
- Per-stage times, counts and the mapper counters of 4.5.

### 4.9 Smoke with the real-data question and the probe (H, or E on the human's explicit go, runs scripts/run-experiment.sh; H the probe)

    export SCHOLARCHAIN_SMOKE_QUESTION="<question>"
    bash scripts/run-experiment.sh --manifest experiments/exp-a-smoke/exp-a-smoke.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-a-smoke/exp-a-smoke.manifest --approved-manifest-sha256 <sha256 from the dry-run>
    python experiments/A/tools/neighbour_probe.py --known $RAW/sizes/n100000/known-neighbours.json --out $RAW/retrieval --label REAL-DATA

Expected: about 15 min; smoke exit 0 with the abstention.reasonCode printed (the smoke answer needs the prioritised vectors); probe files written. Stop: A5 or A6 skips the probe.

### 4.10 Collect and checksum (E and H, can continue after cleanup start)

Copy raw files into `experiments/A/raw/S1/` (never overwrite, `cp -n`), run `sha256sum` into `SHA256SUMS` immediately, then `python experiments/A/tools/collect_a.py --raw experiments/A/raw/S1 --out experiments/A/derived/S1`. CloudWatch export: `experiments/common/cw_export_commands.txt` sections 2 to 4, BEFORE teardown, same day. Expected 20 min, partly after the stack is gone.

### 4.11 Cleanup SESSION mode with the Neptune snapshot retained (D for read-only steps, H for apply)

    bash scripts/cleanup.sh inventory --env dev --label before                  # D
    bash scripts/cleanup.sh plan --env dev --mode session --session-dir <printed by inventory>      # D
    bash scripts/cleanup.sh apply --env dev --mode session --session-dir <dir> --approved-checksum <plan sha256> --approved-manifest-sha256 <manifest sha256> --confirm DESTROY-SESSION-dev-<account id>      # H ONLY
    bash scripts/cleanup.sh inventory --env dev --label after --session-dir <dir>   # D
    bash scripts/cleanup.sh report --env dev --mode session --session-dir <dir>      # D

Expected: the plan prints `::retained::` for `scholarchain-dev-<scope>-graph-final-<UTC time>` and destroys no data-tier resource; apply takes about 20 min plus about 6 min for the final snapshot; the report shows the snapshot as REMAINS (retained by design), no UNEXPECTED, exit 0. EXPECTED REMAINING objects to list in the cleanup report as retained, not UNEXPECTED: the Neptune final snapshot; the 40-byte test object `s3://<curated bucket>/graph/env=dev/scope=bounded/staging/sso-check.txt` (from the 2026-11-16 SSO check, D-10); the priority files `.../priority/<RUN KEY>.txt`, its `.sha256` and, if A11 ran, `<RUN KEY>-short.txt`; the S1 load report and run outputs (the data tier survives SESSION mode by design). SESSION mode, never FULL: a full cleanup puts the KMS key in a 30-day deletion window and deletes the data S2 needs. Stop: A9. Record the exact snapshot identifier (read-only `aws rds describe-db-cluster-snapshots`) in `$RAW/cleanup/final-snapshot.txt`; S2 passes it to plan.sh.

### 4.12 Laptop vector load (L, after the teardown; overnight; no stack cost)

Starts after 4.11 finished and the snapshot exists. About 9,000 embeds (T minus T/11 minus the 1,000 from S1, T about 11,000): 163.6 min = 2.73 h at 55/min (upper bound 10,000 embeds = 181.8 min = 3.03 h, report 66). Titan cost about USD 0.04-0.20 (UNVERIFIED), no Fargate or Neptune cost. Command from storage-s7 (agent-report-66); fill the angle values from the S1 evidence (curated bucket, the run directory of the n100000 Spark pointer, model values equal to S1's or the loader re-embeds); the full environment list is in report 66:

    aws sso login --profile scholarchain
    cd C:/Users/konum/Documents/scholarchain && { \
      eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
      sbt -batch "storage/runMain scholarchain.storage.cli.VectorLoaderMain --output-root s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR> --max-requests-per-minute 55 --holdout-modulus 11"; \
      rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; echo EXIT=$rc; }

(no `--only-keys-file`: the prioritised keys are already stored and the loader skips stored keys by content hash.) Expected: exit 0, about 2.7-3.0 h, the printed `deselected=N` equals the S1 value, no rejects. Exit 6 (a transient fault outlasted its retries): rerun the same command, it resumes (at most one put batch of 500 vectors, about 9 min, is redone). Exit 5: refused, read the message, do not retry blindly. Credentials from the export-credentials wrapper may expire inside 3 h: rerun after `aws sso login`.

**NO-PARALLEL-TITAN RULE.** While this load runs there must be NO other Titan caller: 55 of the 60 requests/min are used. That means no S1 smoke or probe, no spike 7 rerun, no Phase 9 live spec, no manual API query with vector retrieval, no second laptop run, and the S2 stack (C embedder at 52/min, E) must not exist yet. The load must be finished and its exit code 0 recorded before S2 starts. One loader process only (the request budget is per process).

After the load: record the index counts (S3 Vectors list per index, read-only, or the loader's own output) in `experiments/A/raw/S1/vectors/index-count-after-laptop.json`: expected about T minus T/11 (about 10,000, borderline at T = 11,000) before C and T after C.

## 5. What this run sheet does not decide (human)

- T0 and the day's wall-clock plan; the 10-min latest-teardown-start overrun (section 2).
- Whether to approve the proposed A5 line (USD 5.20 early warning).
- Rule A11 is decided (D-10): short priority file, step 4.7b. Report 74 (storage-s9) is uncompiled and untested until storage and the review pass: recheck the 4.7 command after that.
- Ratification of the D-07 item 3 figures (pause 19, Phase 15 cap 10): until ratified, the plan keeps 18 and 9.
