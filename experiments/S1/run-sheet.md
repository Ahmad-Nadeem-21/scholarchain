# S1 run sheet: the single combined session, Saturday 2026-11-21 (option (a), n10000 only)

Owner: experiment-engineer (text only; the experiment engineer runs none of these cloud steps). Rewritten 2026-11-20 (exp-x15) from D-20, D-21, D-22, the S1 incident record and reports 62, 64, 66, 74, 84, 86, 93, 94, 96, 97, 98. STATUS: DRAFT, NOT APPROVED, NOT RUN. Every duration and cost is COMPUTED or ESTIMATED (baseline USD 0.36/h and all prices UNVERIFIED), never measured. This sheet replaces the earlier S1 sheet, the S2 session file (retired) and `experiments/A/commands-s1.txt` (historical).

Option (a) applies (D-22 item 1): option (b) (n10000 plus n100000 through EMR) projects at least USD 3.81, above the USD 3.20 threshold. Under (a) the integrated run is 10k works, reduced from the instructor-approved ~100k target, justified by the actual AWS cost after incident 15-INC-01; the human records it in docs/limitations.md.

Operators: **H** = the human: EVERY step that makes an AWS call is H, including `run-experiment.sh`, `deploy.sh verify`, `smoke-test.sh`, the read-only `cleanup.sh` steps, every describe, list, get and export, because no agent makes an AWS call (D-01, D-20 item 5, incident P4). **L** = the laptop (the human's machine). **E** = experiment-engineer and **D** = deploy-engineer: agents that only read LOCAL files after the fact (evidence copies, hashes, derived tables, the deployment report); neither runs a command against AWS. Nothing in this sheet is run by an agent against the cloud. `deploy.sh apply`, `cleanup.sh apply`, `start-loaders`, `aws ecs stop-task`, `aws sqs send-message` and `aws stepfunctions stop-execution` are human-only.

## 0. Frame

| Item | Value |
|---|---|
| T0 | Sat 2026-11-21 12:00 CST = 18:00 UTC (D-23 item 5; P1-P3 start at 11:00 CST = 17:00 UTC; T0 = the moment the human starts `deploy.sh apply`). The human confirms in writing, before T0, that the human stays through the whole session including teardown (D-20 item 5, D-22 item 3). The human writes the UTC equivalent into timeline.txt; this sheet does not convert it |
| Wall clock | hard limit 4.5 h: the session must be over by T0 + 4:30 = 16:30 CST = 22:30 UTC. Planned end T0 + 4:01 = 16:01 CST |
| Teardown start | latest T0 + 3:50 = 15:50 CST = 21:50 UTC; planned T0 + 3:31 = 15:31 CST = 21:31 UTC |
| Session cap | USD 3.50 (D-20, D-21). Planned total USD 3.06 (section 2). D-22 item 1 threshold USD 3.20 for choosing (b): not met by (b), met by (a) |
| Gross | about 19.8 used + about 0.9 idle through Nov 30 + session 3.06 + laptop Titan about 0.12 = about 23.9. Pause 23.5 and hard stop 24.5 apply to THIS one session (D-21 item 2; docs/agents.md still states 18 and 22 until Phase 17). The pause 23.5 is crossed when the session has spent about USD 2.68 (gross counted with the laptop Titan 0.12), at about CP5 (T0+3:21), the end of D. Encoded: the human gives an explicit go to pass 23.5 in P3, and writes a `continue` in timeline.txt at the crossing, before S14; the teardown is NEVER paused |
| Neptune snapshot | none. `keep_final_snapshot` is OMITTED from every plan of this session (section 4, P2) |
| Environment | dev, us-east-1, scope bounded; data tier (S3, DynamoDB, S3 Vectors, ECR, KMS) already exists and survives the SESSION teardown |
| Sizes | n10000 only (the canary and the loader size), split size 1 MiB (6 mappers computed) |

## 1. What changed against the earlier plan (so nothing is read from the old text)

- n30000 and n100000 are dropped. Hadoop and Spark process the 10k-works subset on EMR. The old n100000 load, the USD 3.00 EMR-figure rule, the Neptune snapshot and restore, the S2 session, the count gate and the fallback reload are gone.
- Everything runs in ONE session: apply, EMR, Neptune load, about 100 priority vectors, real-data smoke, C (300 held-out chunks), F (poison message then one task stop), D (levels 1 and 5, 10 requests each), CloudWatch exports, teardown. E is not run. The laptop vector load follows after teardown.
- API on from the first apply (decision below). The earlier second plan and apply (step 4.8b of the old sheet, `--var-file .ops/dev-tasks.tfvars` alone) no longer exists.

Decision, API on from the first apply: the first plan includes both var files, `--var-file .ops/dev.tfvars --var-file .ops/dev-tasks.tfvars` (the second file holds `api_min_tasks = 1` only; the code comment at infra/terraform/environments/dev/terraform.tfvars:40 says the minimums stay 0 only until the first image is pushed, and package.sh pushes it before the plan). Cost difference, computed with the exp-x12/x13 model: the separate API-on plan, apply, verify and wait take about 20 minutes = 0.33 h x 0.36 = 0.12 USD, against about 0.03 USD of extra Fargate for one api task running during the 1.6 h before the graph exists (0.02 USD/h, UNVERIFIED), so one apply is about 0.09 USD cheaper and 20 minutes shorter, and it removes a second plan that would have to carry exactly the same flags. It is consistent with D-20 and D-21 (no snapshot, one session). Risk, UNVERIFIED: an api task that starts before any run pointer or graph exists may not become ready until the loaders finish; step S2 therefore tolerates an api-only readiness failure before the loaders and re-checks after them (S10). If it turns out the api must not start before data exists, the fallback is the old second plan (a second plan with BOTH var files, `--var-file .ops/dev.tfvars --var-file .ops/dev-tasks.tfvars`, and no `--set-var` at all, in particular no `keep_final_snapshot`; it costs the 0.09 and 20 minutes back).

## 2. Computed timeline and cumulative projected cost

Cost model (exp-x12/x13/x14): baseline 0.36 USD/h for the stack; Route 53 zone 0.50 counted at T0 (it may not be billed if the zone lives under 12 hours: UNVERIFIED, would lower every figure by 0.50); EMR clusters 0.92 h x 0.72 = 0.66; other 0.10 (Neptune uplift, loader tasks); api Fargate 0.07; embedder Fargate 0.10; logs 0.05; Titan 0.01; LLM at USD 0.00179 per call (smoke 0.01, D 0.11). CORRECTION: the exp-x13/x14 tables gave 2.97 for option (a); the sum of their own components was 3.07 (arithmetic slip; the cumulative step list under-counted the priority-step baseline). The option decision does not change (both are at or below 3.20, and 3.06 below is the figure for this exact plan).

| Step | T0+ | Duration | Cum. projected USD |
|---|---|---|---|
| S0 apply (zone 0.50 + 0.5 h x 0.36) | 0:00-0:30 | 30 min | 0.68 |
| S1-S5 outputs, verify, state-machine check, metadata, polling | 0:30-0:40 | 10 min | 0.74 |
| S6 EMR phase n10000 (0.92 h: 0.33 baseline + 0.66 clusters) | 0:40-1:35 | 55 min | 1.73 (CP1) |
| S7-S8 cost figure, totalAfterCap, priority list and short file | 1:35-1:52 | 17 min | 1.83 |
| S9 start-loaders (graph n10000, run, about 100 vectors) | 1:52-2:10 | 18 min | 2.01 (CP2) |
| S10 verify after the loaders | 2:10-2:15 | 5 min | 2.04 |
| S11 real-data smoke, tunnel (S11a) and neighbour probe (S11b) | 2:15-2:30 | 15 min | 2.14 (CP3) |
| S12 C + F merged | 2:30-3:06 | 36 min | 2.50 (CP4) |
| S13 D levels 1 and 5 | 3:06-3:21 | 15 min | 2.70 (CP5) |
| S13b F3 replay (optional) | 3:21-3:24 | 3 min | +0.03 |
| S14 CloudWatch exports | 3:21-3:31 | 10 min | 2.76 |
| S15-S16 teardown (inventory, plan, apply, after, report) | 3:31-4:01 | 30 min | 3.06 |

Clock times (T0 = 12:00 CST = 18:00 UTC, CST = UTC-6): S0 12:00-12:30; CP1 T0+1:35 = 13:35 CST (19:35 UTC); CP2 T0+2:10 = 14:10 (20:10); CP3 T0+2:30 = 14:30 (20:30); CP4 T0+3:06 = 15:06 (21:06); CP5 T0+3:21 = 15:21 (21:21); planned teardown start T0+3:31 = 15:31 (21:31); EMR checks T0+1:35 = 13:35 and stop at T0+1:55 = 13:55 CST (19:55 UTC); latest teardown start T0+3:50 = 15:50 CST (21:50 UTC); planned end 16:01 CST (22:01 UTC); 4.5 h end 16:30 CST (22:30 UTC).

Total 3.06 USD, stack time 4.02 h, 29 minutes of margin to 4.5 h and 19 minutes before the latest teardown start. Cap margin 0.44. Sensitivity (UNVERIFIED): if the hourly baseline is 0.30 as Nov 19's partial day suggests, every figure drops by 0.06 per stack hour (about 0.24); if the Route 53 zone is not billed, by 0.50.

## 3. Stop rule

- Projected spend `P = spent so far + remaining planned steps (teardown excluded) + 0.30 reserve for teardown`. Planned P is 3.06 at every checkpoint: CP1 (T0+1:35, spent 1.73), CP2 (T0+2:10, 2.01), CP3 (T0+2:30, 2.14), CP4 (T0+3:06, 2.50), CP5 (T0+3:21, 2.70). The human reads the elapsed hours and the AWS console (Cost Explorer lags a day) and writes P into timeline.txt at each checkpoint.
- ONE DROP ORDER (the only list; cited by S11b, S12, S13, experiments/F/manifest.yaml and experiments/D/manifest.yaml): (1) F3 replay (S13b), (2) the neighbour probe (S11b), (3) D level 5, (4) the rest of D (level 1), (5) the F task stop (S12 step 12d), (6) the F poison message (12b), (7) C (12c). Teardown is never cut. E is not in the plan. Non-overlapping savings, each after the previous cuts: F3 0.03; probe 0.03; D level 5 0.07; rest of D 0.13; F task stop 0.03; F poison 0.05; C 0.25; all together 0.59.
- If P is above 3.30, cut the NEXT item of the drop order and recompute. If P is above 3.50 even after every cut: start the teardown now (S15).
- Wall clock: the teardown starts no later than T0 + 3:50. If any step overruns so that D would end after T0 + 3:31, cut D before it starts.
- EMR phase and the canary (m10): at T0 + 1:35 (expected end) the human checks the execution; if it is still RUNNING, writes P (each extra minute adds about 0.018 USD) and continues only if P stays at or below 3.30. At T0 + 1:55 a RUNNING execution is stopped by the human with `stop-execution`; a FAILED execution has already ended and cannot be stopped, so only the cluster check and `terminate-clusters` below apply to it; the teardown follows at once in both cases (a retry of about USD 1.0 does not fit; the old 1.84 h rule is unaffordable):
    export AWS_PROFILE=scholarchain
    aws stepfunctions stop-execution --execution-arn <execution ARN from pipeline-evidence.env in the prepared dir or the run record> --cause "S1 canary over its cost bound"
    aws emr list-clusters --active --query "Clusters[].Id"
    aws emr terminate-clusters --cluster-ids <each active cluster id>
`stop-execution` and `terminate-clusters` are H ONLY (a stopped execution does not terminate its clusters; cleanup.sh apply refuses with an active EMR cluster).
- Failed apply: immediate SESSION teardown (D-20 item 5), never leave a partial stack up. An apply starts only at T0 with the human present.
- Gross: pause 23.5, hard stop 24.5 (D-21 item 2, this one session; docs/agents.md still reads 18 and 22). The human gives an explicit written go beyond 23.5 in P3 and a written `continue` at the crossing (about CP5, before S14); the hard stop 24.5 is never exceeded; the teardown is never paused by either.
- No production code, configuration, prompt or threshold change during the run; a change means a new run and a new manifest.

## 4. Pre-T0 steps (no stack cost; nothing is applied)

P0. Records committed and the tree clean.
    git status --short
    git rev-parse HEAD
Expected: `git status --short` prints nothing (package.sh and plan.sh refuse a dirty tree; run-experiment.sh needs the manifests tracked and equal to HEAD). The commit holds the filled manifests (their hashes in the approval table of the exp-x15 report), the plan file load-tests/plans/D-plan.json and `experiments/D/questions-d-v1.json` (a PROPOSED version exists, independently reviewed APPROVE in review-09; the human commits it, see section 8). No commit between package.sh and the plan. Stop: a dirty tree.

P1. package.sh (heavy; run alone; Docker Desktop up).
    docker info
    bash .claude/hooks/verify-tests-ran.sh --check
    aws sso login --profile scholarchain
    export DOCKER_CONFIG=$HOME/.docker-ecr
    export AWS_PROFILE=scholarchain
    git status --short
    git rev-parse HEAD
    bash scripts/package.sh --env dev
Expected (report 84 item 4): `docker info` answers; verify-tests-ran exits 0; package.sh prints `::info:: commit=<40 hex> image_tag=<40 hex>`, uploads the jars under `emr-code/env=dev/scope=bounded/jars/<sha>/`, pushes the image `<repo>:<full HEAD sha>` with its digest, and writes `.ops/dev/package-<sha12>/package-manifest.env` and SHA256SUMS. Stop: exit 3 (dirty tree, stale marker, a jar key exists with a different sha256), exit 6, exit 1. Do not commit afterwards.

P2. The plan (one plan for the whole session; NO `keep_final_snapshot`).
    export AWS_PROFILE=scholarchain-dev-tf-plan
    export TF_CLI_ARGS_init="-backend-config=$HOME/scholarchain/dev.s3.tfbackend"
    bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars --var-file .ops/dev-tasks.tfvars
Flags: no `--set-var` at all. In particular `keep_final_snapshot` is omitted here and in every later plan (there is no later plan): it defaults to false, so the cluster is created with `skip_final_snapshot = true`, and teardown makes no snapshot (D-21 item 7). Why consistent: the flag is read from state when the cluster is destroyed (README "Neptune between sessions"), so the plan that creates the cluster must already be right, and a stray `true` would add about 6 minutes, a billed snapshot and the A9 failure risk. `services_evaluation_enabled` is omitted (E is not run) and `container_insights` is omitted (it costs; the describe-services polling is the task-count evidence). `.ops/dev-tasks.tfvars` must hold `api_min_tasks = 1` only (`cat` it; confirmed in D-19).
Required lines (stop if any is missing):
    ::check:: state-machine-definition-valid PASS pipeline_definition_render
    definition_check=PASS render_validated=1
The first is printed by plan.sh (scripts/plan.sh:383) and the second is in `plan-summary.txt` and the manifest (lines 41, 373-440); `definition_check=SKIPPED` or `not-run` is a stop. The tf-plan role has `states:ValidateStateMachineDefinition` since bootstrap-dev-7 (D-21 item 1). Paste-back checks on the plan directory the script prints (`D=.ops/dev/$(cat .ops/dev/LATEST)`: plan.sh writes the directory NAME into LATEST, scripts/plan.sh:600):
    grep -nE '^Plan:|will be destroyed|must be replaced|forces replacement' "$D/plan.txt"
    grep -nE 'skip_final_snapshot|final_snapshot_identifier|snapshot_identifier' "$D/plan.txt"
    grep -nE 'max-requests-per-minute|max-receive-count|holdout-modulus' "$D/plan.txt"
    grep -nE 'definition_check|render_validated' "$D/plan-summary.txt"
Expected: destroy 0; nothing replaced from the stateful list (S3, DynamoDB, S3 Vectors, KMS, ECR, secrets, SQS queues); `aws_neptune_cluster.this` "will be created" with `skip_final_snapshot = true` and no `snapshot_identifier`; the api service min capacity 1; embedder arguments `--max-requests-per-minute 13` and `--max-receive-count 5`; the state machine with `'--max-requests-per-minute', '55', '--holdout-modulus', '11'`; the add/change counts are UNVERIFIED (the earlier plan had 167 add / 5 change; the human pastes the real Plan line). Stop: any destroy, a replace, `skip_final_snapshot = false`, a Neptune in-place update, or a missing required line.

P3. Approvals and confirmations before T0 (H): the plan sha256 and manifest sha256 recorded; the exp-a-emr and exp-a-smoke manifest hashes from the dry-run recorded; AWS Budgets alerts active; the human confirms the whole-session presence (D-20 item 5); the F stop-task action approved by name; the written go to pass the gross pause 23.5 (D-21 item 2) is RECORDED: the human gave it in D-23 item 7, for this session only, up to the 24.5 hard stop; T0 is 12:00 CST (D-23 item 5). Cost so far: 0.00.

## 5. The session

S0. Apply (T0; H only; foreground).
    export AWS_PROFILE=scholarchain-dev-tf-apply
    bash scripts/deploy.sh apply --env dev --plan-dir <plan dir from P2> --approved-checksum <plan sha256> --approved-manifest-sha256 <plan-manifest sha256>
Expected: gates pass, about 20-30 minutes, `Apply complete! Resources: <N> added, <M> changed, 0 destroyed.` and the outputs file written. Cum 0.68 at T0+0:30. Stop: ANY failure of the apply, including `Field 'TimeoutSeconds' is not supported` or any state-machine error: go straight to S16 (SESSION teardown) and report; do not retry in place (D-20 item 5).

S1. Evidence directory (H). The outputs file needs NO re-indent: deploy.sh writes `contract-outputs.json` pretty-printed and copies it to `.ops/dev/outputs.json` (scripts/deploy.sh:398-400; a Python text-mode rewrite would add carriage returns that `sc_json_get` does not expect, so none is done).
    mkdir -p .ops/S1/raw/A/cost .ops/S1/raw/A/emr .ops/S1/raw/A/loaders .ops/S1/raw/A/smoke .ops/S1/raw/A/retrieval .ops/S1/raw/A/sizes/n10000 .ops/S1/raw/C .ops/S1/raw/D .ops/S1/raw/F/f1 .ops/S1/raw/F/f2 .ops/S1/raw/F/replay .ops/S1/raw/scaling .ops/S1/raw/cloudwatch
Expected: no output. `.ops/` is ignored by git, so the tree stays clean.

S2. Verify (H; ops-read).
    export AWS_PROFILE=scholarchain-dev-ops-read
    bash scripts/deploy.sh verify --env dev
Expected: every `::check:: NAME PASS`, exit 0; the embedder and worker are at 0 and stable (deploy.sh:431) and the api runs one task. If ONLY the api checks fail (readiness before any data: UNVERIFIED), wait 3 minutes, re-run once, record the result and continue; the api is verified again in S10 after the loaders. Any other FAIL (exit 5): stop and tear down. Cum 0.74 at 0:40 (S1-S5 together).

S3. State-machine description check (H; ops-read, or `scholarchain` if ops-read lacks `states:DescribeStateMachine`).
    export AWS_PROFILE=scholarchain-dev-ops-read
    aws stepfunctions describe-state-machine --state-machine-arn <pipeline state machine ARN from .ops/dev/outputs.json> --query definition --output text > .ops/S1/raw/state-machine-definition.json
    grep -cE "max-requests-per-minute.*55" .ops/S1/raw/state-machine-definition.json
    grep -cE "holdout-modulus.*11" .ops/S1/raw/state-machine-definition.json
    grep -c "VectorLoadChoice" .ops/S1/raw/state-machine-definition.json
    grep -c "VectorLoadPriority" .ops/S1/raw/state-machine-definition.json
Expected: each count at least 1. Stop: any 0 (the pipeline would embed the wrong set); tear down.

S4. METADATA and timeline (H; under .ops/S1/raw, NOT in experiments/ until after teardown, so the git tree stays clean).
    date -u +%Y-%m-%dT%H:%M:%SZ
Write `.ops/S1/raw/METADATA.json` from `experiments/common/metadata.template.json` (commit SHA, dataset snapshot dblp-2026-11-01, config version cfg-v1, limits, Region, run IDs, T0 UTC, `clock_offset_s` against an NTP source) and append to `.ops/S1/raw/timeline.txt` one UTC line per event, including P at every checkpoint. Expected 5 minutes.

S5. Tree clean, polling and scaling evidence (H).
    git status --short
Expected: nothing printed (.ops is ignored). Start the polling of `experiments/common/cw_export_commands.txt` section 1 in its own terminal. Start the scaling evidence in another terminal at about T0 + 0:35 (read-only; the step duration 14000 s is deliberately below the run-experiment.sh step timeout of 14400 s, scripts/run-experiment.sh:129, so the step ends by itself at about T0 + 4:28 and is not killed by the timeout; it covers C, F and D):
    export AWS_PROFILE=scholarchain-dev-ops-read
    bash scripts/run-experiment.sh --manifest experiments/exp-s2-scaling/exp-s2-scaling.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-s2-scaling/exp-s2-scaling.manifest --approved-manifest-sha256 <sha256 from the dry-run>
Expected: 467 samples at 30 s; the approval anchor `human-gate.md#s1-exp-s2-scaling` must exist (section 8). After teardown the later calls fail: that is noise.

S6. EMR phase, n10000 (H; manifest exp-a-emr).
    export AWS_PROFILE=scholarchain
    bash scripts/run-experiment.sh --manifest experiments/exp-a-emr/exp-a-emr.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-a-emr/exp-a-emr.manifest --approved-manifest-sha256 <sha256 from the dry-run>
Expected: the dry-run prints `::check:: manifest-committed-and-unmodified PASS commit=<sha>` and `manifest_sha256=<sha>` (equal to the approved hash) and the pipeline-template check with template_sha256 76e96bd58fa6bc41de14953fc7bfed76c85eee36984042af72583ed38648f9ca; the run shows `::check:: spark-core-config-params PASS`; about 55 minutes: H create 0.2 + work about 0.17 + terminate 0.05, S create 0.2 + work about 0.25 + terminate 0.05 (infra-a1 split, UNVERIFIED); the execution ends at EmrPhaseDone with both clusters terminated; `run-record.env` under `$SCHOLARCHAIN_OPS_DIR/dev/experiments/exp-a-emr-<sha12>-<UTC>/` holds `step_1_pipeline_prepared_dir` (DIR) and `step_1_pipeline_bundle_sha256_derived` (BUNDLE_SHA). Mappers: record the Hadoop launched-maps counter of the dblp-extract step and the split size in the job configuration (row in experiments/A/manifest.yaml exp_x15_single_session.mapper_record: computed 6 by the rule and by plain ceil at 1 MiB). Cum 1.73 at T0+1:35 (CP1). Check at T0+1:35 (still RUNNING?) and the stop-execution line at T0+1:55: section 3. Stop: any failure; see section 3 (EMR phase and the canary).

S7. EMR cost figure and CP1 (H).
    export AWS_PROFILE=scholarchain-dev-ops-read
    export RAW=.ops/S1/raw/A
    aws emr describe-cluster --cluster-id <j-ID of H> --output json > $RAW/emr/describe-cluster-H.json
    aws emr describe-cluster --cluster-id <j-ID of S> --output json > $RAW/emr/describe-cluster-S.json
    aws emr list-steps --cluster-id <j-ID of H> --output json > $RAW/emr/list-steps-H.json
    aws emr list-steps --cluster-id <j-ID of S> --output json > $RAW/emr/list-steps-S.json
    python experiments/A/tools/emr_phase_cost.py --cluster H=$RAW/emr/describe-cluster-H.json --cluster S=$RAW/emr/describe-cluster-S.json --hours-since-deploy <hours since apply> --out $RAW/cost/emr-phase-cost.json --label REAL-DATA
    grep -o '"totalAfterCap"[^,}]*' <run-stats.json of the n10000 run in $DIR/run-files/run=<id>/>
    cp -n $DIR/run-files/run=<id>/known-neighbours.json .ops/S1/raw/A/sizes/n10000/
    cp -n $DIR/run-files/run=<id>/run-stats.json .ops/S1/raw/A/sizes/n10000/
The local copies of `known-neighbours.json` (the input of the probe in S11b) and `run-stats.json` come from the prepared directory's `run-files/` (the run record names it), not from AWS; `run-files/` holds only those two files (scripts/run-bounded-pipeline.sh:1163), so there is no local `run-metrics.json`: if it is wanted as evidence its source is the Spark run output on S3, one more read by the human (path UNVERIFIED, from the A manifest's `run/run-metrics.json`): `aws s3 cp s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR>/run/run-metrics.json .ops/S1/raw/A/sizes/n10000/run-metrics.json`. Expected: the EMR figure is far below USD 3.00 (about 1.0); the scope is always full (the USD 3.00 rule is superseded). Read `totalAfterCap` (T) now: it fixes the laptop vector load size (section 6) and checks that at least 3,300 summaries exist so that 300 are held out (T/11 >= 300); if T/11 < 300, C enqueues fewer and the sheet records it. Compute P and write it to timeline.txt (CP1). Cum 1.73. Stop: P above 3.30 (cut per section 3).

S8. Priority list and the short file (L and H; about 17 minutes together with S7).
    RUN_ID='<the Spark run id of the n10000 run>'
    RUN_KEY=$(printf '%s' "$RUN_ID" | tr ':' '_')
    echo "$RUN_KEY"
`RUN_KEY` is the run ID with every `:` replaced by `_`; `start-loaders --vector-only-keys-uri` refuses a colon, and PriorityKeysMain's `--output` MUST use RUN_KEY. Then (report 74; do not run anything else against Titan):
    aws sso login --profile scholarchain
    cd C:/Users/konum/Documents/scholarchain && { \
      eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
      SCHOLARCHAIN_ENV=dev SCHOLARCHAIN_RUN_SCOPE=bounded SCHOLARCHAIN_AWS_REGION=us-east-1 \
      SCHOLARCHAIN_AWS_ACCOUNT_ID=<12-digit account> \
      sbt -batch "storage/runMain scholarchain.storage.cli.PriorityKeysMain --output-root s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR> --output s3://<curated bucket>/graph/env=dev/scope=bounded/priority/$RUN_KEY.txt --holdout-modulus 11"; \
      rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; echo EXIT=$rc; }
Expected: `EXIT=0`, 1-3 minutes including the sbt start; `selected=` near 950 (the quotas sum to 950; with an n10000 table it may be lower: report it), every theme match above 0 (a thin theme is reported, not padded), `decodeRejects=0`, header `#` lines, a `.sha256` sidecar; exit codes 0 done, 2 config, 3 arguments or run dir, 4 client not built, 5 refused, 6 transient or the 10-minute budget, 9 unexpected. Then the short file (about 100 keys, the highest scored; the header text still describes the full file and is not edited):
    set -o noclobber
    export AWS_PROFILE=scholarchain
    aws s3 cp s3://<curated bucket>/graph/env=dev/scope=bounded/priority/$RUN_KEY.txt .ops/S1/raw/A/loaders/priority-full.txt
    grep -c '^#' .ops/S1/raw/A/loaders/priority-full.txt
    head -n <N> .ops/S1/raw/A/loaders/priority-full.txt | grep -vc '^#'
    head -n <N + 100> .ops/S1/raw/A/loaders/priority-full.txt > .ops/S1/raw/A/loaders/priority-short.txt
    grep -c '^#' .ops/S1/raw/A/loaders/priority-short.txt
    grep -vc '^#' .ops/S1/raw/A/loaders/priority-short.txt
    sha256sum .ops/S1/raw/A/loaders/priority-short.txt > .ops/S1/raw/A/loaders/priority-short.txt.sha256
    aws s3 ls s3://<curated bucket>/graph/env=dev/scope=bounded/priority/$RUN_KEY-short.txt
    aws s3 cp .ops/S1/raw/A/loaders/priority-short.txt s3://<curated bucket>/graph/env=dev/scope=bounded/priority/$RUN_KEY-short.txt
    set +o noclobber
    export KEYS_URI=s3://<curated bucket>/graph/env=dev/scope=bounded/priority/$RUN_KEY-short.txt
    printf '%s' "$KEYS_URI" | grep -Eq '^s3://[^:]*$' && echo KEYS_URI_OK || echo KEYS_URI_HAS_COLON
Expected: `<N>` is the printed header line count (the first `grep -c`); `head ... | grep -vc '^#'` prints 0; the short file's `grep -c '^#'` prints N and `grep -vc '^#'` prints 100 (the first 100 key lines; if fewer exist the short file is the whole file: record it); the `aws s3 ls` prints NOTHING (`aws s3 cp` overwrites, so this check comes first); `KEYS_URI_OK`. All three local files live under `.ops/S1/raw/A/loaders/` (ignored by git): files in the repository root would make the tree dirty, and `start-loaders`, `run-experiment.sh` (smoke) and `cleanup.sh apply` all refuse a dirty tree (exit 3). `set -o noclobber` is switched off again after the upload. The short file is used in S9 (about 100 vectors, 1.8 minutes of Titan, not 18) because the session cannot afford 1,000. Cum 1.83 at T0+1:52. Stop: a check prints a different number, `KEYS_URI_HAS_COLON`, an object listed by `ls`, or `EXIT` not 0 (then S9 would have no valid key file: do NOT start without `--vector-only-keys-uri`, it would try about 10,000 embeds; cut S9's vectors by the human's choice, nothing is invented).

S9. Loaders (H only, human-only step; one StartExecution). First `git status --short` must print nothing (a dirty tree is refused):
    git status --short
    export AWS_PROFILE=scholarchain
    bash scripts/run-bounded-pipeline.sh start-loaders --env dev --prepared-dir "$DIR" --approved-bundle-sha256 "$BUNDLE_SHA" --emr-phase-cost-usd <the S7 EMR figure> --emr-cost-definition emr_clusters_only --load-scope full --vector-only-keys-uri "$KEYS_URI" --dry-run
    bash scripts/run-bounded-pipeline.sh start-loaders --env dev --prepared-dir "$DIR" --approved-bundle-sha256 "$BUNDLE_SHA" --emr-phase-cost-usd <the S7 EMR figure> --emr-cost-definition emr_clusters_only --load-scope full --vector-only-keys-uri "$KEYS_URI"
Expected: the dry-run prints the key; the vector loader runs `--max-requests-per-minute 55 --holdout-modulus 11 --only-keys-file $KEYS_URI`; about 18 minutes in all (graph n10000 about 6-10 minutes, run, about 100 embeds at 55/min = 1.8 minutes; UNVERIFIED); evidence `loaders-input-<N>.json`, `loaders-evidence-<N>` in the prepared directory; the loader output shows `allowlistUnmatched=0`. Record (raw): the load duration, the load report `s3://<curated>/graph/env=dev/scope=bounded/staging/load-reports/<run id>/<UTC time>.json` (its exact key in `.ops/S1/raw/A/loaders/load-report-key.txt`), Neptune `VolumeBytesUsed` and I/O for the window, `deselected=N`. Cum 2.01 at T0+2:10 (CP2). Stop: the execution fails (keep the evidence; no rerun fits: tear down) or `allowlistUnmatched` is not 0 (the key file is for another run).

S10. Verify after the loaders (H; ops-read). The separate fixtures smoke is dropped: S11 is the real smoke, and smoke-test.sh has no fixture question (it needs SCHOLARCHAIN_SMOKE_QUESTION, smoke-test.sh:186).
    export AWS_PROFILE=scholarchain-dev-ops-read
    bash scripts/deploy.sh verify --env dev
Expected: every check PASS now (the api has data). Cum 2.04. Stop: a FAIL of the api after the data exists: record it; continue to S11 only if the api answers, else tear down.

S11. Real-data smoke (H, with the human's SSO profile: ops-read lacks `secretsmanager:GetSecretValue` and `ssm:StartSession`, smoke-test.sh:81-87; the smoke opens its own SSM port forward on `--local-port 18080` and closes it).
    git status --short
    aws sso login --profile scholarchain
    export AWS_PROFILE=scholarchain
    export SCHOLARCHAIN_SMOKE_QUESTION="<question naming a researcher that exists in the loaded n10000 data; 1-300 characters from A-Za-z0-9 .,?:;'()_- >"
    bash scripts/run-experiment.sh --manifest experiments/exp-a-smoke/exp-a-smoke.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-a-smoke/exp-a-smoke.manifest --approved-manifest-sha256 <sha256 from the dry-run>
`SCHOLARCHAIN_SMOKE_KEY_SECRET_ID` is optional: the outputs file's `smoke_token_secret_arn` is used when it is unset (smoke-test.sh:173-187); the secret must hold the plain token `<keyId>~<secret>`, which the human has already written. `git status --short` must print nothing before the run (a dirty tree is refused, exit 3). The optional graph checks (`SCHOLARCHAIN_SMOKE_NODE_ID` with the window and expected neighbour count) are not used. Expected: the `::check::` lines PASS; `query-answered` FAILS on an ABSTAINED reply (the smoke needs a real answer): then record the abstention reason code, which is a finding about the data or the planner, not an infrastructure failure, and continue; save the output as `.ops/S1/raw/A/smoke/smoke-output.txt`. About 7 minutes. Cum about 2.10.

S11a. Tunnel for D, F3 and the probe (H; the load balancer is INTERNAL, infra/terraform/modules/alb/main.tf:44, so there is no URL from the laptop without a port forward). Open it in its own terminal AFTER S11 finished (smoke-test.sh has closed its own forward on 18080) and close it in S14a, before S16; it uses local port 18081, not 18080. The values come from `.ops/dev/outputs.json` (the keys smoke-test.sh:245-247 reads: `demo_access_instance_id`, `alb_dns_name`, `alb_listener_port`):
    export AWS_PROFILE=scholarchain
    aws ssm start-session --target <demo_access_instance_id> --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters '{"host":["<alb_dns_name>"],"portNumber":["<alb_listener_port>"],"localPortNumber":["18081"]}'
Expected: `Waiting for connections...`; needs the session-manager-plugin; check from another terminal `curl -fsS http://127.0.0.1:18081/healthz` returns 200. Stop: the session ends early (a missing ssm:StartSession permission or plugin): D, F3 and the probe cannot run: cut them (drop order items 1-4) and go on. In the terminal that runs the probe, D and the replay export the URL and the token WITHOUT writing the token to any file (command substitution into the variable; do not echo it, no `set -x`):
    export AWS_PROFILE=scholarchain
    export SCHOLARCHAIN_API_URL=http://127.0.0.1:18081
    export SCHOLARCHAIN_API_TOKEN="$(aws secretsmanager get-secret-value --secret-id <smoke_token_secret_arn from the outputs, or $SCHOLARCHAIN_SMOKE_KEY_SECRET_ID> --query SecretString --output text)"
    [ -n "$SCHOLARCHAIN_API_TOKEN" ] && echo TOKEN_SET || echo TOKEN_MISSING
Expected `TOKEN_SET` (nothing of the token is printed); stop on `TOKEN_MISSING` and cut D, F3 and the probe (drop order items 1-4). The bearer token is the same full token `<keyId>~<secret>` that the smoke uses; the load tool refuses to write any line that contains it.

S11b. Neighbour probe (H; drop-order item 2).
    python experiments/A/tools/neighbour_probe.py --known .ops/S1/raw/A/sizes/n10000/known-neighbours.json --out .ops/S1/raw/A/retrieval --label REAL-DATA
Expected: neighbour and semantic-probe files written under `.ops/S1/raw/A/retrieval/`; `known-neighbours.json` was copied from the prepared directory in S7 (no AWS call); the URL and token come from S11a. About 5 minutes. Cum 2.14 at T0+2:30 (CP3). Stop: P above 3.30 cuts the probe after F3 (section 3).

S12. C and F merged (H; one embedder run; the embedder starts at 0 tasks; D-23 item 3: the poison message is sent AFTER the enqueue so that C scales 0 -> 2 -> 4 cleanly).
    export AWS_PROFILE=scholarchain
12a. Before: record queue state (the embedder must be at 0 tasks and the DLQ empty).
    aws sqs get-queue-attributes --queue-url <embedding_queue_url from the outputs> --attribute-names All > .ops/S1/raw/C/queue-before.json
    aws sqs get-queue-attributes --queue-url <embedding_dlq_url from the outputs> --attribute-names All > .ops/S1/raw/F/f1/dlq-before.json
12b. C backlog FIRST (dry-run first; the exact command prints):
    bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR of the n10000 run> --max-items 300 --holdout-modulus 11 --only-holdout --dry-run
    bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR of the n10000 run> --max-items 300 --holdout-modulus 11 --only-holdout --execute
How the cap applies: `--max-items 300` goes to EnqueueMain, which FIRST keeps only the held-out records (EmbeddingEnqueuer.scala:129-131) and THEN takes at most 300 of them in summaryId order (select, lines 153-166), skipping records already stored; so the 300 are held-out keys, none the S9 vectors. Expected output: `enqueued=300` (fewer if fewer exist; stop if 0 or if the count is far below N/11); the one-off task exits 0 (exit 5 on a non-zero task exit). Save as `.ops/S1/raw/C/enqueue-output.txt`. Expected scaling (computed, from 0 tasks): visible about 300 (at least 100) steps the embedder 0 to 2 to 4 tasks (+2 per period, 90 s cooldown), first task receiving at about 2-2.5 minutes, 13 embeds/min per task, about 65 embedded by 5 minutes, then 4 tasks at 52/min, drained at about 9.5-10 minutes after the enqueue.
12c. F1 poison, right after the enqueue output appears (one message only; the human sends it; the DLQ is empty; record SentTime and MessageId):
    aws sqs send-message --queue-url <embedding_queue_url> --message-body '{"experiment":"F","note":"deliberately invalid test message"}' > .ops/S1/raw/F/f1/send-message-output.json
Expected: visible becomes about 301; the malformed body is received, cannot be decoded, is never deleted and is given a short backoff, so it is received again and again while the 300 chunks drain; SQS moves it to the DLQ after 5 receives (maxReceiveCount 5), about 3-6 minutes after it was sent, inside the drain; the DLQ alarm fires; the other 300 messages are not blocked. Poll queue and DLQ every 30 s (cw_export_commands.txt 1b). Then read the DLQ message without deleting it:
    aws sqs receive-message --queue-url <embedding_dlq_url> --visibility-timeout 0 --max-number-of-messages 1 --attribute-names All > .ops/S1/raw/F/f1/dlq-message.json
12d. F2 stop (H only; approved by name before T0; ONE task only): about 2 minutes into the drain (about 2 minutes after the enqueue, when at least 2 embedder tasks run and the visible count falls):
    aws ecs list-tasks --cluster <cluster from the outputs> --service-name <embedder service from the outputs> --desired-status RUNNING
    aws ecs stop-task --cluster <cluster> --task <ONE task ARN from the list> --reason 'experiment F2' > .ops/S1/raw/F/f2/stop-task-output.json
Expected: ECS sends SIGTERM, the embedder shuts down gracefully, the scheduler starts a replacement (RUNNING within 1-3 minutes), the queue still drains to 0, the vector count equals the 300 distinct keys. Never use update-service, set-desired-count or any scale, terminate or delete command. Stop: more than one task stopped, no replacement within 10 minutes (record, no remedy), or a second DLQ message.
12e. Observe the drain; the scale-in (about 5-10 minutes after the queue is empty) overlaps D (S13) and is confirmed by the polling and the describe-services samples before S15 (it must show desired 0 before the teardown, otherwise note it); save the queue and DLQ attributes after (`.ops/S1/raw/C/queue-after.json`, `.ops/S1/raw/F/f1/dlq-after.json`); the embedder's own log lines (`metrics received= embedded= ...`) are exported in S14. Cum 2.50 at T0+3:06 (CP4); the C+F work itself is over by about T0+2:50, so the 36-minute box keeps about 15 minutes of slack. Stop: P above 3.30 cuts the next item of the ONE drop order of section 3 (F task stop 12d, then poison 12c, then C 12b, after F3, the probe and D have been cut); exactly ONE DLQ message (the poison) is expected: a second one is a finding, stop and report.

S13. D, levels 1 and 5 (H; the existing generator only; tunnel up and URL/token exported as in S11a; never written to a file).
    python load-tests/query_load.py run --plan load-tests/plans/D-plan.json --out .ops/S1/raw/D/load --label REAL-DATA
Expected: exit 0, 20 requests (2 levels x 10) paced at 5 queries per minute (one start every 12 s), about 4.5 minutes plus a 5-minute polling tail; `run-meta.json` records `llm_limits` (cap 1, 5 starts per minute) and per-level stats; exit 4 means a stop condition fired (output kept either way). Question selection (recorded rule): the generator takes the questions in FILE ORDER with one counter shared across the levels (`questions[qi % len]` in load-tests/query_load.py run_levels), no random choice: level 1 sends d01-d10 in order and level 5 sends d11-d20 (in the order the five workers claim them), so the 20 requests use each of the 20 questions exactly once, no repeat. Needs `experiments/D/questions-d-v1.json` (section 8). Cum 2.70 at T0+3:21 (CP5). THE PAUSE: gross 23.5 is crossed at about this point: write `continue` with the UTC time in timeline.txt before S14 (section 3). Stop: P above 3.30 cuts items of the ONE drop order of section 3 (D level 5, then the rest of D, after F3 and the probe).
S13b. F3 idempotency replay (H; optional; only if P is at most 3.20; about 3 minutes, 0.03 USD; first item of the drop order; tunnel and exports as in S11a):
    python load-tests/query_load.py replay --plan load-tests/plans/D-plan.json --out .ops/S1/raw/F/replay --label REAL-DATA --count 2
Expected: each question is sent twice with the same key; the second reply carries `Idempotent-Replay: true`.

S14. CloudWatch exports (H with ops-read; before teardown; about 10 minutes, can overlap the cleanup inventory).
Run `export AWS_PROFILE=scholarchain-dev-ops-read` (or `scholarchain` for Cost Explorer or a read ops-read lacks), then `experiments/common/cw_export_commands.txt` sections 2, 3 and 4 with `RAW=.ops/S1/raw`: the LIST step, `names.json` (including the Nova 2 Lite and Titan model IDs for the bedrock group), the EXPORT of the groups, the scaling activities, the alarm history of the embedder, DLQ and api latency alarms, `describe-services` final, and the embedder log lines (`aws logs filter-log-events` on /scholarchain/dev/bounded/embedder; permission UNVERIFIED, otherwise a console export). Then stop the polling after S16. Cum 2.76 at T0+3:31. Stop: a metric group that is not listed in the LIST step is skipped and noted, never invented.
S14a. Close the tunnel (H): stop the `aws ssm start-session` terminal (Ctrl-C), check that `http://127.0.0.1:18081/healthz` no longer answers, and `unset SCHOLARCHAIN_API_TOKEN SCHOLARCHAIN_API_URL` in the shell that held them. Before S16.

S15. Teardown decision (H). Compute P once more and write it with the UTC time; confirm no embedder task is running that still matters and no EMR cluster is active (A3: any cluster active at T0 + 3:30 is terminated through the approved path, section 3, and reported); `git status --short` must print nothing. Teardown starts now: planned T0 + 3:31, never later than T0 + 3:50. The pause is never a reason to delay it.

S16. Cleanup, SESSION mode, no snapshot (ALL steps H; cleanup.sh `apply` is human-only).
    git status --short
    export AWS_PROFILE=scholarchain-dev-tf-cleanup
    bash scripts/cleanup.sh inventory --env dev --label before
    bash scripts/cleanup.sh plan --env dev --mode session --session-dir <dir printed by inventory>
    bash scripts/cleanup.sh apply --env dev --mode session --session-dir <dir> --approved-checksum <plan sha256> --approved-manifest-sha256 <manifest sha256> --confirm DESTROY-SESSION-dev-<account id>      # H ONLY
    bash scripts/cleanup.sh inventory --env dev --label after --session-dir <dir>
    bash scripts/cleanup.sh report --env dev --mode session --session-dir <dir>
Expected: `git status --short` prints nothing (cleanup.sh apply refuses a dirty tree); the plan destroys only the session stack (no data-tier resource) and creates NO snapshot; about 20 minutes plus about 10 minutes of gates; the after-report lists as REMAINING by design: the data tier (three S3 buckets, DynamoDB tables, S3 Vectors bucket and indexes, ECR, KMS key), the four CloudWatch log groups /scholarchain/dev/bounded/api, embedder, embedding-worker, loader (retained as evidence with 30-day expiry by retention, D-22 item 5), the 40-byte object `.../scope=bounded/staging/sso-check.txt`, the priority files `.../priority/<RUN KEY>.txt`, its `.sha256` and `<RUN KEY>-short.txt`, the S1 load report and run outputs, and the bootstrap tier. The D-20 teardown exited 5 on 117 stale tagging-API listings: the same exit is possible (UNVERIFIED if fixed); the direct checks decide (MSYS_NO_PATHCONV=1, `export AWS_PROFILE=scholarchain`, read-only, all H):
    export AWS_PROFILE=scholarchain
    aws neptune describe-db-clusters --query "DBClusters[].DBClusterIdentifier"
    aws ec2 describe-vpcs --filters Name=tag:Project,Values=scholarchain --query "Vpcs[].VpcId"
    aws elbv2 describe-load-balancers --query "LoadBalancers[].LoadBalancerName"
    aws ec2 describe-vpc-endpoints --query "VpcEndpoints[].VpcEndpointId"
    aws ec2 describe-instances --filters Name=instance-state-name,Values=running --query "Reservations[].Instances[].InstanceId"
    aws rds describe-db-cluster-snapshots --query "DBClusterSnapshots[].DBClusterSnapshotIdentifier"
    aws emr list-clusters --active --query "Clusters[].Id"
Expected: all empty. Cum 3.06 at about T0+4:01. Stop: a final-snapshot create or a data-tier destroy in the plan; any resource left running (report and tear it down the same hour: nothing is left up overnight).

S17. Raw evidence into the repository and checksums (H copies; E hashes and derives from the LOCAL files; after teardown; raw files are never edited afterwards).
    mkdir -p experiments/A/raw/S1 experiments/C/raw/S1 experiments/D/raw/S1 experiments/F/raw/S1
    cp -rn .ops/S1/raw/A/. experiments/A/raw/S1/
    cp -rn .ops/S1/raw/C/. experiments/C/raw/S1/
    cp -rn .ops/S1/raw/D/. experiments/D/raw/S1/
    cp -rn .ops/S1/raw/F/. experiments/F/raw/S1/
    cp -rn .ops/S1/raw/scaling/. experiments/A/raw/S1/scaling/
    cp -rn .ops/S1/raw/cloudwatch/. experiments/A/raw/S1/cloudwatch/
    cp -n .ops/S1/raw/METADATA.json .ops/S1/raw/timeline.txt .ops/S1/raw/state-machine-definition.json experiments/A/raw/S1/
    mkdir -p experiments/A/raw/S1/scaling/runner
    cp -rn "${SCHOLARCHAIN_OPS_DIR:-.ops}/dev/experiments/<exp-s2-scaling-sha12-UTC>/." experiments/A/raw/S1/scaling/runner/
`<exp-s2-scaling-sha12-UTC>` is the ONE evidence directory that the real (not the dry-run) scaling-evidence run of S5 printed under `${SCHOLARCHAIN_OPS_DIR:-.ops}/dev/experiments/`; name that single directory, not a glob. Then copy, with `cp -n`, the run records (`run-record.env`, `manifest-copy.manifest`, `step-*.log` of exp-a-emr and exp-a-smoke into `runner/`; the ER `summary.json` and the Hadoop counters under `sizes/n10000/`; `loaders-input-<N>.json` and `loaders-evidence-<N>` under `loaders/`). Checksum immediately: in each raw directory `sha256sum` every file into `SHA256SUMS` (for A: `cd experiments/A/raw/S1 && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS`, and the same in C, D and F). Derived tables only through the committed scripts: `python experiments/A/tools/collect_a.py --raw experiments/A/raw/S1 --out experiments/A/derived/S1` and `python experiments/D/tools/analyze_d.py --raw experiments/D/raw/S1 --out experiments/D/derived/S1 --bedrock-json experiments/A/raw/S1/cloudwatch/bedrock.json` (analyze_d reads `<raw>/load/requests.jsonl` and `run-meta.json`). Disclose the manual interventions in human-gate.md.

## 6. Laptop vector load (after teardown; no stack cost; the human)

Run it only after S16 finished, with NO other Titan caller (spike, Phase 9 live spec, a manual query, a second loader process): 55 of the 60 requests per minute are used. It embeds every n10000 summary that is not stored and not held out: about T - T/11 - 100 - (the 300 embedded by C are held out, so they are not touched). Time = embeds / 55 per minute: for example T = 6,000 gives 5,355 embeds and 97 minutes; T = 10,000 gives 8,990 and 163 minutes. T is `totalAfterCap` read in S7 (UNVERIFIED until then). Titan cost about USD 0.04-0.20 (counted in the gross above as 0.12). Command (report 66; the run directory is the n10000 run, the same `<RUN DIR>` as in S8):
    aws sso login --profile scholarchain
    cd C:/Users/konum/Documents/scholarchain && { \
      eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
      sbt -batch "storage/runMain scholarchain.storage.cli.VectorLoaderMain --output-root s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR> --max-requests-per-minute 55 --holdout-modulus 11"; \
      rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; echo EXIT=$rc; }
(the environment variables of report 66 are exported first: SCHOLARCHAIN_ENV, SCHOLARCHAIN_RUN_SCOPE, SCHOLARCHAIN_AWS_REGION, SCHOLARCHAIN_AWS_ACCOUNT_ID, the bucket names and SCHOLARCHAIN_EMBEDDING_MODEL_ID / _MODEL_VERSION / _DIMENSION / _DISTANCE_METRIC equal to the session's values, or the loader re-embeds.) Expected: exit 0, `deselected=N` equal to the session's value; exit 6 means a transient fault outlasted its retries (rerun is safe, at most one 500-vector batch is redone); exit 5 is a refusal (read it, do not retry blindly). Credentials may expire inside a long run: `aws sso login` and rerun. The index afterwards holds about 100 + 300 + T - T/11 - 100 vectors; the 10,000 target is reachable only if T is large enough (UNVERIFIED).

## 7. Cleanup and raw-evidence expectations in one line each

- Expected remaining objects (not UNEXPECTED): see S16.
- Nothing from `.ops/` is committed; the raw copies in `experiments/*/raw/S1/` are the evidence.

## 8. Placeholders, open items and what is not verified

ONE placeholder table (every `<...>` in this sheet; the human fills each on the day or before; none is guessed here):

| Placeholder | Where it comes from |
|---|---|
| T0 (filled, D-23 item 5) | Sat 2026-11-21 12:00 CST = 18:00 UTC; P1-P3 from 11:00 CST (17:00 UTC); the UTC lines of timeline.txt use these values |
| `<12-digit account>`, `<account id>` | the human (the account of the dev stack; part of the cleanup confirmation token `DESTROY-SESSION-dev-<account id>`) |
| `<curated bucket>` | the curated bucket name (the human; it contains the account id) |
| `<plan dir>`, `<plan sha256>`, `<plan-manifest sha256>` | printed by plan.sh (P2), `D=.ops/dev/$(cat .ops/dev/LATEST)` |
| `<sha256 from the dry-run>` | printed by `run-experiment.sh --dry-run` of each manifest |
| AWS profiles (D-23 item 4, filled) | plan (P2): `scholarchain-dev-tf-plan`; apply (S0): `scholarchain-dev-tf-apply`; read, verify, describe, CloudWatch exports and the scaling evidence (S2, S3, S5, S7, S10, S14): `scholarchain-dev-ops-read`; cleanup (S16): `scholarchain-dev-tf-cleanup`; admin, only where ops-read lacks a read or a write and for Cost Explorer: `scholarchain` (package.sh P1, the EMR run-experiment step S6 and start-loaders S9, S8 reads and puts, S11 smoke, S11a port forward and token, S12 SQS/ECS/enqueue, S13, stop-execution, the direct checks of S16) |
| `<pipeline state machine ARN>`, `<demo_access_instance_id>`, `<alb_dns_name>`, `<alb_listener_port>`, `<smoke_token_secret_arn>`, `<embedding_queue_url>`, `<embedding_dlq_url>`, `<cluster>`, `<embedder service>` | `.ops/dev/outputs.json` (the key names smoke-test.sh:245-247 reads; the others as printed by deploy.sh verify) |
| `$DIR`, `$BUNDLE_SHA` | `run-record.env` of the exp-a-emr run: `step_1_pipeline_prepared_dir`, `step_1_pipeline_bundle_sha256_derived` |
| `<execution ARN>` | `pipeline-evidence.env` of the prepared directory or the run record |
| `<j-ID of H>`, `<j-ID of S>` | `aws emr list-clusters` (H) or the EMR step output |
| `<hours since apply>` | computed from timeline.txt (apply finished to the EMR phase end) |
| `<run-stats.json path>`, `<id>` in `run=<id>` | the prepared directory's `run-files/run=<id>/` |
| `RUN_ID`, `RUN_KEY`, `<RUN DIR>` | the Spark run id of the n10000 run; RUN_KEY is RUN_ID with `:` as `_`; RUN DIR is the directory name under `graph/env=dev/scope=bounded/` (its character set is UNVERIFIED: `run=<hash>` is expected) |
| `<N>` | the header line count printed by `grep -c '^#'` in S8 |
| `<question ...>` / `SCHOLARCHAIN_SMOKE_QUESTION` | the human (names an existing researcher; 1-300 characters from `A-Za-z0-9 .,?:;'()_-`) |
| `SCHOLARCHAIN_API_URL`, `SCHOLARCHAIN_API_TOKEN` | S11a: `http://127.0.0.1:18081` and the secret value, never written to a file |
| `SCHOLARCHAIN_SMOKE_KEY_SECRET_ID` | optional: the outputs key `smoke_token_secret_arn` is used when it is unset |
| `<session-dir>` | printed by `cleanup.sh inventory` |
| `<task ARN>` | `aws ecs list-tasks` in S12d (one task only) |

Open before approval:
- `experiments/D/questions-d-v1.json` is PROPOSED (20 deterministic template questions, no researcher names, status text left in each entry); the review-09 re-check approved it, and the human commits it before package.sh (D cannot run without it).
- The human-gate anchor `#s1-exp-s2-scaling` (new, in exp-s2-scaling.manifest) must be added to docs/agent-runs/phase-15/human-gate.md before the manifest is committed; `#s1-exp-a-emr` and `#s1-exp-a-smoke` exist (D-18).
- docs/limitations.md:110 already states the plan figure 3.06 (checked by the reviewer); nothing to change.

Not verified: API on from the first apply (readiness before data exists); the n10000 graph load time (6-10 minutes), the EMR time (0.92 h) and `totalAfterCap` for n10000 are computed or predicted, not measured; whether the deployed `emr_max_total_instances` is 5 (the manifest asks for at most 5, approved instances 5); the EMRFS split behaviour (6 mappers at 1 MiB); the character set of `<RUN DIR>`; whether a dedicated application deploy profile exists (the pipeline and run-experiment steps run with `scholarchain` because no read-only role may start an execution); baseline 0.36/h, EMR 0.72/h, the Route 53 charge and every price (Cost Explorer lags a day, so the live check is the console and the clock); whether cleanup.sh still exits 5 on the stale tagging listings; the state-machine fix, the pre-check lines and bootstrap-dev-7 per D-21 and agent-reports 93 and 96 (this sheet does not re-verify them).
