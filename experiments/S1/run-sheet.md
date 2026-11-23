# S1 run sheet, plan B: the single re-cut session, T0 = the human-confirmed apply time (target about 20:00 CST on Sun 2026-11-22, D-36), n10000 only

Owner: experiment-engineer (text only; the experiment engineer runs none of these cloud steps). Re-cut 2026-11-22 (exp-x18) from D-27, D-29, D-30, D-31, D-32, the instructor approval `docs/agent-runs/phase-15/instructor-approval-2026-11-21.md` (not edited) and reports 101 to 107. STATUS: DRAFT, NOT APPROVED, NOT RUN. Every duration and cost is COMPUTED or ESTIMATED from the report-101 model (baseline 0.36 USD per stack hour, EMR clusters 0.72 USD per hour; all prices UNVERIFIED), never measured. This sheet replaces the Saturday 2026-11-21 plan (cap 3.50, T0 T0+2:00); `experiments/A/commands-s1.txt` stays historical.

Plan B in one sentence (D-27 item 2, D-30 item 1): EMR Hadoop, ER and Spark on n10000 real data, Neptune load, about 100 priority vectors, then ONE real-data API query with evidence IDs and claim verification (the end-to-end demonstration, recorded for the video), then immediate teardown; C (scale-out and scale-in) and then F (poison message, task stop) only after the demonstration and only while the projection stays within the cap (D-32 item 2). D, E, the neighbour probe and F3 are NOT RUN. pathQueries are OUT (D-32 item 3): path evidence comes from the API's own Neptune path query. Hardening is OUT and recorded as a known limitation.

Local validation first (D-27 item 3, instructor condition): the local real-data rehearsal PASSED and is committed as evidence in `experiments/A/raw/LOCAL-REHEARSAL/` (label LOCAL REAL-DATA; it is never mixed with REAL-DATA EMR). It found three defects before any AWS spend (checkpoint size-estimate overflow, optional oversize-teams input missing, venue, topic and institution inputs not wired) and proved the Hadoop MainClass fix with the exact EMR argv. What it did not cover: EMR itself, Neptune, S3 Vectors, Bedrock and the API on AWS; the loader readers ran over in-memory fakes on the v1 run only, not on the v2 run.

Operators: **H** = the human: EVERY step that makes an AWS call is H, including `run-experiment.sh`, `deploy.sh verify`, `smoke-test.sh`, the read-only `cleanup.sh` steps, every describe, list, get and export (D-01, D-20 item 5, incident P4). **L** = the laptop. **E** = experiment-engineer and **D** = deploy-engineer: agents that only read LOCAL files after the fact (evidence copies, hashes, derived tables, the deployment report); neither runs a command against AWS. `deploy.sh apply`, `cleanup.sh apply`, `start-loaders`, `aws ecs stop-task`, `aws sqs send-message` and `aws stepfunctions stop-execution` are human-only.

## 0. Frame

All times CST (UTC-6) with the UTC equivalent after the slash. T0 is the moment the human starts `deploy.sh apply`.

| Item | Value |
|---|---|
| T0 | The moment the human starts the apply, confirmed by the human (D-36: target about 20:00 CST = 02:00Z Mon 2026-11-23). Every clock time in this sheet is T0 plus an offset; ONE worked example for T0 = 20:00 CST is in section 2. The human confirms T0 and stays through teardown. The fixed times 17:45, 18:00 and 18:30 of the earlier draft are superseded by D-36 |
| Latest T0 | Teardown must happen the same day (A-3, escalation rule 6): with the wall clock at T0+2:46, T0 must be no later than 21:14 CST (03:14Z), so that the wall-clock limit ends before midnight CST. If the apply cannot start by 21:14 CST, do not start; the human sets a new T0 (a later date is not pre-decided here). Preparation P0-P3 must be complete before the apply |
| Session cap | USD 2.00 additional gross (D-30 item 1, session cap B). Baseline: Cost Explorer gross 27.06 at 2026-11-22 00:42 CST (D-29). Instructor ceiling 30.06 = 27.06 + 3.00 through Nov 30 including idle (about 1.05 for Nov 22-30, D-30) and billing lag |
| Planned total | 1.84 (section 2); reserve 0.16 |
| Wall-clock limit | T0 + 2:46 = T0+2:46: the teardown must be finished by then. Planned end T0 + 2:36 = T0+2:36 |
| Latest teardown start | T0 + 2:13 = T0+2:13 (D-32 item 3, the safer offset). Planned teardown start T0 + 2:11 = T0+2:11: ONLY 2 minutes of slack, so any overrun cuts the unfinished item and starts the teardown |
| Neptune snapshot | none; `keep_final_snapshot` is OMITTED from the plan (D-21 item 7) |
| Route 53 | the 0.50 hosted-zone line is REMOVED (D-32 item 2): Route 53 does not charge a zone deleted within 12 hours (observed: session 1's zone alive about 21 h was charged 0.50 on Nov 19, session 2's zone alive about 1.5 h was not). PRE-APPLY NOTE: this holds only if the zone is deleted within 12 h of creation; the teardown must therefore start well within 12 h of T0 (planned 2:11, latest 2:13 after T0). If the teardown cannot start within 12 h, stop and report: a zone left up past 12 h is charged |
| Environment | dev, us-east-1, scope bounded; the data tier (S3, DynamoDB, S3 Vectors, ECR, KMS) already exists and survives the SESSION teardown |
| Size | n10000 only (the canary and the loader size), split size 1 MiB (6 mappers computed) |
| Not run | D (query load), E (retrieval modes), the neighbour probe, F3 (idempotency replay) |

## 1. What changed against the Saturday plan

- Cap 3.50 becomes 2.00; T0 12:00 CST Sat becomes the human-confirmed T0 (example 20:00 CST); latest teardown start T0+3:50 becomes T0+2:13; wall clock 4.5 h becomes T0+2:46.
- The Route 53 line (0.50) is removed from every figure.
- D, E, the probe and F3 are dropped (D-30 item 1). C and then F become conditional extras after the demonstration.
- The demonstration is now explicit: one recorded real-data query through the API with a path between two named researchers (section 5, S11a).
- Summaries are 9,862 (local v2 run, D-32), so the modulus-11 hold-out is about 896 (T/11; the local v1 run measured 826 of 9,000 against T/11 = 818, so approximate) and C's 300 hold-out chunks fit. The local priority-key file belongs to the local v1 run ID and is NOT used; the keys are rebuilt in-session from the EMR run (S7-S8).
- Template: `scripts/pipeline-input-template.json` has no `mainClass` (new sha256 in section 7); `scripts/spark-settings-template.json` wires the venue, topic and institution inputs and the optional oversize-teams input. The API is on from the first apply (the second plan of the older sheet does not exist).

## 2. Computed timeline and cumulative projected cost (plan B)

Cost model (reports 101, 105; UNVERIFIED): baseline 0.36 USD/h; EMR clusters 0.66 for 0.92 h; other 0.10 (Neptune uplift, loader tasks); extras 0.24 (api and embedder Fargate, logs, Titan and model calls). No Route 53 line. Teardown is inside S14-S16.

| Step | T0+ | Minutes | Example CST for T0 = 20:00 (start-end) | Example Z (end) | Step USD | Cum. USD |
|---|---|---|---|---|---|---|
| S0 apply | 0:00-0:30 | 30 | 20:00-20:30 | 02:30Z | 0.22 | 0.22 |
| S1-S5 evidence dir, verify, state-machine check, metadata | 0:30-0:38 | 8 | 20:30-20:38 | 02:38Z | 0.07 | 0.29 |
| S6 EMR Hadoop, ER, Spark (CP1 at the end) | 0:38-1:33 | 55 | 20:38-21:33 | 03:33Z | 1.04 | 1.33 |
| S7-S8 EMR cost figure, totalAfterCap, priority keys, short file | 1:33-1:38 | 5 | 21:33-21:38 | 03:38Z | 0.04 | 1.37 |
| S9 loaders (Neptune, run record, about 100 priority vectors) (CP2 at the end) | 1:38-1:56 | 18 | 21:38-21:56 | 03:56Z | 0.16 | 1.53 |
| S10-S11 verify, smoke, the recorded demonstration query (CP3 at the end) | 1:56-2:11 | 15 | 21:56-22:11 | 04:11Z | 0.13 | 1.66 |
| S14-S16 exports (overlapped), inventory, teardown | 2:11-2:36 | 25 | 22:11-22:36 | 04:36Z | 0.18 | 1.84 |

Check of the arithmetic: 0.22 + 0.07 + 1.04 + 0.04 + 0.16 + 0.13 + 0.18 = 1.84. Reserve to the cap 2.00 is 0.16 (about 27 stack minutes at 0.006 USD/min, or about 9 minutes of EMR overrun at 0.018 USD/min). C (about 0.19) and F (about 0.06) are NOT in the 1.84.

Clock times (offsets from T0; worked example for T0 = 20:00 CST = 02:00Z: CP1 21:33, stop-execution 21:48, CP2 21:56, CP3 22:11, latest teardown start 22:13, planned end 22:36, wall clock 22:46 CST, i.e. 03:33Z, 03:48Z, 03:56Z, 04:11Z, 04:13Z, 04:36Z, 04:46Z; the human writes both CST and Z in timeline.txt): CP0 right before T0; CP1 T0+1:33, spent 1.33; CP2 T0+1:56, spent 1.53; CP3 T0+2:11, spent 1.66 (the C and F gate); EMR canary check T0+1:33; stop-execution at T0+1:48; latest teardown start T0+2:13; planned end T0+2:36; wall-clock limit T0+2:46.

## 3. Stop rules

- Projected spend `P = spent so far + remaining planned steps INCLUDING the teardown (S14-S16, 0.18)`. Planned P is 1.84 at every checkpoint. The human reads the elapsed hours and the AWS console (Cost Explorer lags a day) and writes P with the CST and UTC time into timeline.txt at each checkpoint.
- C and F gates (written exactly, evaluated at CP3 after the demonstration is recorded; D-32 item 2). Reserve 0.10.
  - **C gate:** run C only if `P_with_C <= 2.00 - 0.10 = 1.90`, where `P_with_C = spent at CP3 + 0.19 (C) + 0.18 (exports and teardown)`, AND the C window (enqueue to the scale-in observed, about 20 minutes) ends before T0+2:13. At plan (spent 1.66) `P_with_C = 2.03`, so C is admitted only if the session is at least 0.13 USD (about 22 minutes) ahead of plan, that is spent at CP3 <= 1.53 and CP3 reached by about T0+1:49. The expected outcome at plan is that C is NOT admitted.
  - **F gate (only after C):** run F only if `P_with_C_and_F <= 2.00 - 0.10 = 1.90`, where `P_with_C_and_F = spent at CP3 + 0.19 + 0.06 (F) + 0.18` and the F window ends before T0+2:13. At plan this is 2.09, so F needs spent at CP3 <= 1.47. No C, no F.
  - If the P3 allowance (below) is smaller than 2.00, use the allowance in place of 2.00 in both gates.
- ONE DROP ORDER (the only list; cited by experiments/C, F manifests): (1) the F task stop (S12 step 12d), (2) the F poison message (12c), (3) C (12b). Everything else is not in the plan. The demonstration (S10-S11) is priority (iii) and is never cut before C and F. Teardown is never cut and never paused.
- If P is above 1.90 at any checkpoint: cut the next item of the drop order (and C or F are not started). If P is above 2.00 after every cut, or spent is at or above 1.82: start the teardown at once.
- Ceiling check (D-29, D-30): `27.06 + spent + remaining planned + idle remaining to Nov 30 (about 1.05)` must stay at or below 30.06, which means session P at or below 1.95. The cap 2.00 is the gate the human approved; the 1.95 figure and the safer T0+2:13 teardown start are why the latest teardown start is T0+2:13, not later.
- Wall clock: the teardown starts no later than T0+2:13 and must be finished by T0+2:46. If S10-S11 are not finished at T0+2:11, cut what is unfinished and start the teardown.
- EMR phase and the canary: the EMR cluster must show the Hadoop step RUNNING within 5 minutes after the cluster is ready; stop at the first FAILED step. At T0+1:33 the human checks the execution; if it is still RUNNING, writes P (each extra EMR minute adds about 0.018 USD) and continues only if P stays at or below 1.90. At T0+1:48 a RUNNING execution is stopped by the human with `stop-execution`; a FAILED execution has already ended and cannot be stopped, so only the cluster check and `terminate-clusters` below apply to it; threshold: `stop-execution` at the EARLIER of T0+1:48 or P above 2.00 (D-30 accepts 2.00), then teardown at once; during the EMR phase P above 1.90 only cuts C and F (they are not started), it does not stop the EMR phase; the teardown follows at once in both cases (a retry does not fit; the earlier incident showed a failed EMR step argv, 15-INC-02):
    export AWS_PROFILE=scholarchain
    aws stepfunctions stop-execution --execution-arn <execution ARN from pipeline-evidence.env in the prepared dir or the run record> --cause "plan B canary over its cost bound"
    aws emr list-clusters --active --query "Clusters[].Id"
    aws emr terminate-clusters --cluster-ids <each active cluster id>
`stop-execution` and `terminate-clusters` are H ONLY (a stopped execution does not terminate its clusters; cleanup.sh apply refuses with an active EMR cluster).
- Failed apply: immediate SESSION teardown (D-20 item 5), never leave a partial stack up. An apply starts only at T0 with the human present, and never later than 21:14 CST (the latest T0 for a same-day teardown).
- No production code, configuration, prompt or threshold change during the run; a change means a new run and a new manifest.

## 4. Pre-T0 steps (no stack cost; nothing is applied)

P0. Records committed and the tree clean.
    git status --short
    git rev-parse HEAD
Expected: `git status --short` prints nothing (package.sh and plan.sh refuse a dirty tree; run-experiment.sh needs the manifests tracked and equal to HEAD). The commit holds the changed manifests (hash table, section 7), this sheet, the templates and `experiments/A/raw/LOCAL-REHEARSAL/`. No commit between package.sh and the plan. Stop: a dirty tree.

P1. package.sh (heavy; run alone; Docker Desktop up).
    docker info
    bash .claude/hooks/verify-tests-ran.sh --check
    aws sso login --profile scholarchain
    export DOCKER_CONFIG=$HOME/.docker-ecr
    export AWS_PROFILE=scholarchain
    git status --short
    git rev-parse HEAD
    bash scripts/package.sh --env dev
Expected: `docker info` answers; verify-tests-ran exits 0; package.sh prints `::info:: commit=<40 hex> image_tag=<40 hex>`, uploads the jars under `emr-code/env=dev/scope=bounded/jars/<sha>/`, pushes the image `<repo>:<full HEAD sha>` with its digest, and writes `.ops/dev/package-<sha12>/package-manifest.env` and SHA256SUMS. Stop: exit 3 (dirty tree, stale marker, a jar key exists with a different sha256), exit 6, exit 1. Do not commit afterwards.

P2. The plan (one plan for the whole session; NO `keep_final_snapshot`).
    export AWS_PROFILE=scholarchain-dev-tf-plan
    export TF_CLI_ARGS_init="-backend-config=$HOME/scholarchain/dev.s3.tfbackend"
    bash scripts/plan.sh --env dev --var-file .ops/dev.tfvars --var-file .ops/dev-tasks.tfvars
Flags: no `--set-var` at all (`keep_final_snapshot` defaults to false: `skip_final_snapshot = true`, no snapshot at teardown). `services_evaluation_enabled` is omitted (E is not run) and `container_insights` is omitted. `.ops/dev-tasks.tfvars` must hold `api_min_tasks = 1` only (`cat` it).
Required lines (stop if any is missing):
    ::check:: state-machine-definition-valid PASS pipeline_definition_render
    definition_check=PASS render_validated=1
Paste-back checks on the plan directory (`D=.ops/dev/$(cat .ops/dev/LATEST)`):
    grep -nE '^Plan:|will be destroyed|must be replaced|forces replacement' "$D/plan.txt"
    grep -nE 'skip_final_snapshot|final_snapshot_identifier|snapshot_identifier' "$D/plan.txt"
    grep -nE 'max-requests-per-minute|max-receive-count|holdout-modulus' "$D/plan.txt"
    grep -nE 'definition_check|render_validated' "$D/plan-summary.txt"
    grep -nE 'MainClass|mainClass' "$D/plan.txt"
Expected: destroy 0; nothing replaced from the stateful list; `aws_neptune_cluster.this` "will be created" with `skip_final_snapshot = true` and no `snapshot_identifier`; api min capacity 1; embedder arguments `--max-requests-per-minute 13` and `--max-receive-count 5`; the state machine with `'--max-requests-per-minute', '55', '--holdout-modulus', '11'`; the HadoopJarStep holds only `Jar` and `Args` (no MainClass: the last grep prints nothing in the Hadoop step). The add and change counts are UNVERIFIED; the human pastes the real Plan line. Stop: any destroy, a replace, `skip_final_snapshot = false`, a Neptune in-place update, a missing required line, or a MainClass in the Hadoop step.

P3. Approvals and the cost rule (H), CP0, right before T0 (Cost Explorer read, D-36; at the latest T0-0:30): the plan sha256 and manifest sha256 recorded; the exp-a-emr and exp-a-smoke manifest hashes from the dry-run recorded and equal to section 7 (the template hash in the dry-run output must be `9dfd1d42c011f5e4954fc076dc289c0c5dc90e7937f1d167cf25d8ec80b8f07b`); AWS Budgets alerts active; the human confirms presence through teardown; the F stop-task action approved by name (needed only if F is admitted); the instructor approval recorded verbatim in the final report.
Cost Explorer rule (D-29): read the gross Usage total (Nov 1 to date, plus Sep and Oct 1.28; the baseline 27.06 is Nov 1-21 25.7803 + 1.28). With the idle accrual of about 0.12 USD per day since 2026-11-22 00:42 CST:
    allowance = 2.00 - max(0, (reading - 27.06) - 0.12 x days since 00:42 CST)
Worked example for T0 = 20:00 CST on Sun 2026-11-22: 19.3 h since 00:42 CST = 0.80 days, accrual about 0.10 (0.12 x 0.80 = 0.096), so a reading up to about 27.16 leaves the allowance at 2.00; the accrual grows by 0.005 per hour of delay. Go only if allowance >= 1.84 (the planned total); if it is between 1.84 and 2.00, use it in place of 2.00 in every gate of section 3; below 1.84 it is a no-go (do not start; the human sets a new T0). The pre-T0 reading is a FLOOR (billing lags by about a day), so a low reading is not proof of headroom: the cap and the stop rules still bind. Cost so far at P3: 0.00.

## 5. The session

S0. Apply (T0 = the human-confirmed time, example 20:00 CST = 02:00Z; H only; foreground; never later than 21:14 CST).
    export AWS_PROFILE=scholarchain-dev-tf-apply
    bash scripts/deploy.sh apply --env dev --plan-dir <plan dir from P2> --approved-checksum <plan sha256> --approved-manifest-sha256 <plan-manifest sha256>
Expected: gates pass, about 20-30 minutes, `Apply complete! Resources: <N> added, <M> changed, 0 destroyed.` Cum 0.22 at T0+0:30. Stop: ANY failure of the apply, including a state-machine error: go straight to S16 (SESSION teardown) and report; do not retry in place.

S1. Evidence directory (H).
    mkdir -p .ops/S1/raw/A/cost .ops/S1/raw/A/emr .ops/S1/raw/A/loaders .ops/S1/raw/A/smoke .ops/S1/raw/A/demo .ops/S1/raw/A/sizes/n10000 .ops/S1/raw/C .ops/S1/raw/F/f1 .ops/S1/raw/F/f2 .ops/S1/raw/scaling .ops/S1/raw/cloudwatch
Expected: no output. `.ops/` is ignored by git.

S2. Verify (H; ops-read).
    export AWS_PROFILE=scholarchain-dev-ops-read
    bash scripts/deploy.sh verify --env dev
Expected: every `::check::` PASS, exit 0; the embedder and worker at 0 and stable, the api one task. If ONLY the api checks fail (readiness before any data: UNVERIFIED), wait 3 minutes, re-run once, record and continue; the api is verified again in S10. Any other FAIL (exit 5): stop and tear down.

S3. State-machine description check (H; ops-read, or `scholarchain`).
    export AWS_PROFILE=scholarchain-dev-ops-read
    aws stepfunctions describe-state-machine --state-machine-arn <pipeline state machine ARN from .ops/dev/outputs.json> --query definition --output text > .ops/S1/raw/state-machine-definition.json
    grep -cE "max-requests-per-minute.*55" .ops/S1/raw/state-machine-definition.json
    grep -cE "holdout-modulus.*11" .ops/S1/raw/state-machine-definition.json
    grep -c "VectorLoadChoice" .ops/S1/raw/state-machine-definition.json
    grep -c "VectorLoadPriority" .ops/S1/raw/state-machine-definition.json
Expected: each count at least 1. Stop: any 0; tear down.

S4. METADATA and timeline (H; under `.ops/S1/raw`, NOT in experiments/ until after teardown).
    date -u +%Y-%m-%dT%H:%M:%SZ
Write `.ops/S1/raw/METADATA.json` from `experiments/common/metadata.template.json` (commit SHA, dataset snapshot dblp-2026-11-01, config version cfg-v1, limits, Region, run IDs, T0 UTC, `clock_offset_s` against an NTP source) and append to `.ops/S1/raw/timeline.txt` one UTC line per event, including P at every checkpoint, each with the CST time.

S5. Tree clean (H).
    git status --short
Expected: nothing printed. No continuous polling and no scaling-evidence step run in plan B unless C is admitted (S12).

S6. EMR phase, n10000 (H; manifest exp-a-emr).
    export AWS_PROFILE=scholarchain
    bash scripts/run-experiment.sh --manifest experiments/exp-a-emr/exp-a-emr.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-a-emr/exp-a-emr.manifest --approved-manifest-sha256 <sha256 from the dry-run>
Expected: the dry-run prints `::check:: manifest-committed-and-unmodified PASS commit=<sha>`, `manifest_sha256=<sha>` (equal to section 7) and the pipeline-template check with template_sha256 9dfd1d42c011f5e4954fc076dc289c0c5dc90e7937f1d167cf25d8ec80b8f07b; the run shows `::check:: spark-core-config-params PASS`; about 55 minutes: H create 0.2 + work about 0.17 + terminate 0.05, S create 0.2 + work about 0.25 + terminate 0.05 (UNVERIFIED); the execution ends at EmrPhaseDone with both clusters terminated; `run-record.env` holds `step_1_pipeline_prepared_dir` (DIR) and `step_1_pipeline_bundle_sha256_derived` (BUNDLE_SHA). The Hadoop step takes no MainClass argument. Record the Hadoop launched-maps counter of dblp-extract and the split size (row `exp_x15_single_session.mapper_record` in experiments/A/manifest.yaml). The settings sha256 `scripts/spark-settings-template.json` d0974c9658e731e63d9fc82dee7e1c1ff21aa8433591be70f23fe49a73da17f6 is not in the manifest: the rendered settings are hashed into the bundle at prepare. Cum 1.33 at T0+1:33 (CP1). Canary: Hadoop step RUNNING within 5 minutes after the cluster is ready; stop at the first FAILED; check at T0+1:33; stop-execution at T0+1:48 (section 3).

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
Expected: the EMR figure is about 1.0; read `totalAfterCap` (T): the local v2 rehearsal gave 9,862 (so the hold-out is about T/11 = 896 and at least 300 are held out; if T/11 < 300, C would enqueue fewer). Also expect the run-stats nodeCounts Venue, Topic, Institution above 0 and `input.oversize-teams.paths_missing` 1 or 0 (compare with experiments/A/raw/LOCAL-REHEARSAL/spark-v2/run/run-stats.json; REAL-DATA and LOCAL REAL-DATA are not mixed in any table). Compute P, write it to timeline.txt (CP1). Cum 1.37 at T0+1:38. Stop: P above 1.90 (cut per section 3).

S8. Priority list and the short file (L and H; about 5 minutes together with S7). The local priority file (run `run:v1:702e6ef6...`) is NOT used; the keys are rebuilt from the EMR run.
    RUN_ID='<the Spark run id of the n10000 run>'
    RUN_KEY=$(printf '%s' "$RUN_ID" | tr ':' '_')
    echo "$RUN_KEY"
`RUN_KEY` is the run ID with every `:` replaced by `_` (`start-loaders --vector-only-keys-uri` refuses a colon). Then:
    aws sso login --profile scholarchain
    cd C:/Users/konum/Documents/scholarchain && { \
      eval "$(aws configure export-credentials --profile scholarchain --format env)" && unset AWS_PROFILE && \
      SCHOLARCHAIN_ENV=dev SCHOLARCHAIN_RUN_SCOPE=bounded SCHOLARCHAIN_AWS_REGION=us-east-1 \
      SCHOLARCHAIN_AWS_ACCOUNT_ID=<12-digit account> \
      sbt -batch "storage/runMain scholarchain.storage.cli.PriorityKeysMain --output-root s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR> --output s3://<curated bucket>/graph/env=dev/scope=bounded/priority/$RUN_KEY.txt --holdout-modulus 11"; \
      rc=$?; unset AWS_ACCESS_KEY_ID AWS_SECRET_ACCESS_KEY AWS_SESSION_TOKEN AWS_CREDENTIAL_EXPIRATION; echo EXIT=$rc; }
Expected: `EXIT=0`, 1-3 minutes including the sbt start; `selected=` about 900 to 950 (the local v1 table gave 900 of 9,000 records; the v2 table adds 862 topic summaries, so the topic bucket is not empty: report the number); `decodeRejects=0`, a `.sha256` sidecar. Then the short file (about 100 keys):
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
Expected: `<N>` is the header line count (the first `grep -c`); the `head ... | grep -vc '^#'` prints 0; the short file prints N and 100; the `aws s3 ls` prints NOTHING (it comes before the `cp`); `KEYS_URI_OK`. The three local files stay under `.ops/` (a dirty tree is refused later). Cum 1.37 at T0+1:38. Stop: a check prints a different number, `KEYS_URI_HAS_COLON`, an object listed by `ls`, or `EXIT` not 0 (then do NOT start S9 without `--vector-only-keys-uri`: it would try about 10,000 embeds).

S9. Loaders (H only, human-only step; one StartExecution). First `git status --short` must print nothing:
    git status --short
    export AWS_PROFILE=scholarchain
    bash scripts/run-bounded-pipeline.sh start-loaders --env dev --prepared-dir "$DIR" --approved-bundle-sha256 "$BUNDLE_SHA" --emr-phase-cost-usd <the S7 EMR figure> --emr-cost-definition emr_clusters_only --load-scope full --vector-only-keys-uri "$KEYS_URI" --dry-run
    bash scripts/run-bounded-pipeline.sh start-loaders --env dev --prepared-dir "$DIR" --approved-bundle-sha256 "$BUNDLE_SHA" --emr-phase-cost-usd <the S7 EMR figure> --emr-cost-definition emr_clusters_only --load-scope full --vector-only-keys-uri "$KEYS_URI"
Expected: the vector loader runs `--max-requests-per-minute 55 --holdout-modulus 11 --only-keys-file $KEYS_URI`; about 18 minutes (graph n10000 about 6-10 minutes, run record, about 100 embeds at 55/min = 1.8 minutes; UNVERIFIED; the local Neptune-reader rehearsal over fakes took 83 s for the v1 run and is NOT a prediction for Neptune); `allowlistUnmatched=0`; evidence `loaders-input-<N>.json`, `loaders-evidence-<N>` in the prepared directory. Record: the load duration, the load report key, Neptune counts, `deselected=N`. Cum 1.53 at T0+1:56 (CP2). Stop: the execution fails (keep the evidence; no rerun fits: tear down) or `allowlistUnmatched` is not 0.

S10. Verify after the loaders (H; ops-read), at most 3 minutes.
    export AWS_PROFILE=scholarchain-dev-ops-read
    bash scripts/deploy.sh verify --env dev
Expected: every check PASS now (the api has data). Stop: a FAIL of the api after the data exists: record it; continue to S11 only if the api answers, else tear down. Behind schedule: cut S10 (S11 also checks healthz and readyz).

S11. Real-data smoke (H, with the human's SSO profile: ops-read lacks `secretsmanager:GetSecretValue` and `ssm:StartSession`; the smoke opens and closes its own SSM port forward on local 18080), about 6 minutes.
    git status --short
    aws sso login --profile scholarchain
    export AWS_PROFILE=scholarchain
    export SCHOLARCHAIN_SMOKE_QUESTION="How are Ian T. Foster and Yasaman Ghadar connected through coauthorship?"
    bash scripts/run-experiment.sh --manifest experiments/exp-a-smoke/exp-a-smoke.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-a-smoke/exp-a-smoke.manifest --approved-manifest-sha256 <sha256 from the dry-run>
`smoke-test.sh` runs the query-answered and claim-evidence checks and records status codes and query IDs only (no answer body). The question text uses only `A-Za-z0-9 .,?:;'()_-` (1-300 characters). Expected: the `::check::` lines PASS; `query-answered` FAILS on an ABSTAINED reply: record the abstention reason code (a finding about the data or the planner, not infrastructure) and continue. Save the output as `.ops/S1/raw/A/smoke/smoke-output.txt`.

S11a. The recorded demonstration query (H; THE end-to-end demonstration, priority iii; about 6 minutes; the video capture). The load balancer is INTERNAL, so one port forward on local 18081 is opened AFTER S11 finished (the smoke closed its own forward on 18080) and closed in S14a:
    export AWS_PROFILE=scholarchain
    aws ssm start-session --target <demo_access_instance_id> --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters '{"host":["<alb_dns_name>"],"portNumber":["<alb_listener_port>"],"localPortNumber":["18081"]}'
Expected `Waiting for connections...`; check `curl -fsS http://127.0.0.1:18081/healthz` returns 200. In another terminal export the URL and the token WITHOUT writing the token to any file (command substitution, no echo, no `set -x`):
    export SCHOLARCHAIN_API_URL=http://127.0.0.1:18081
    export SCHOLARCHAIN_API_TOKEN="$(aws secretsmanager get-secret-value --secret-id <smoke_token_secret_arn from the outputs> --query SecretString --output text)"
    [ -n "$SCHOLARCHAIN_API_TOKEN" ] && echo TOKEN_SET || echo TOKEN_MISSING
Never use `curl -v`, `--trace`, `--trace-ascii` or `-i` with the Authorization header echoed, so the bearer token cannot appear in the recording. Then ONE curl POST of the question to `/v1/query` (header `Authorization: Bearer` with the token variable, an `Idempotency-Key`, JSON body with the question; if the reply is 202 poll `/v1/jobs/<jobId>` then `/v1/jobs/<jobId>/result`), then ONE evidence GET `/v1/evidence/<evidenceId>` for an evidence ID in the answer, and optionally `/v1/explain/<queryId>`. Capture the screen for the video; save status codes, query ID and evidence IDs to `.ops/S1/raw/A/demo/` (never the token).

The demonstration question (D-32): it must ask how two NAMED n10000 researchers in the SAME component are connected, so that the planner can choose ShortestPath and the answer carries GraphPath evidence from the API's Neptune path query (pathQueries are OUT; services expose only `/v1/query`, `/v1/graph/nodes/{id}`, `/neighbors`, `/v1/evidence/{id}`, `/v1/explain/{id}`). Candidates, read only from the LOCAL v2 run (`.ops/rehearsal/curated/graph-v2/.../components/members` window 2015-2023, `nodes/researchers`, `edges/coauthor`); both are in the largest 2015-2023 component (16,293 researchers), both display names are unique among the 39,655 researchers, and the shortest path over the 2015-2023 coauthor edges has 3 hops (the path depth bound `QUERY_MAX_PATH_DEPTH` is 4):
PRIMARY pair (D-34 item 1, approved): **Ian T. Foster** (local `scr:v2:0a7bc91c9c0ad09d3a08721ad8fff756`) and **Yasaman Ghadar** (local `scr:v2:7226393cffe631d7e719f77b55d29d80`), 2 hops via Vitali A. Morozov, all three LINKED in the local v2 run (evidence: report 109). Question: "How are Ian T. Foster and Yasaman Ghadar connected through coauthorship?" (the same text as SCHOLARCHAIN_SMOKE_QUESTION in S11). BACKUP: **Divy Agrawal** and **Shishir Prasad**, 2 hops via Jeffrey F. Naughton (use only if the primary pair abstains; same wording with these names). The IDs are from the LOCAL run: if the EMR run's IDs differ, the researcher resolver decides, and a clean abstention is recorded as a result, not a failure. The earlier candidates (Robert Schober and Gerhard P. Fettweis; Song Guo and Yonghui Li as a path demo) are superseded. Caveats (UNVERIFIED): the planner may not choose ShortestPath from this wording and the Neptune path query may return a different path of the same length; the answer is reported as it comes, and if no GraphPath evidence appears that is recorded honestly. Do not search for more pairs in the session.
Optional extra demos, ONLY after the primary pair is recorded, ONLY if P allows (each about 0.01 USD and 2-3 minutes; evaluated with the CP3 gate before C and within the 2.00 cap: spent + 0.01 + remaining planned must stay at or below 1.90 and the extra must end before T0+2:13), in this order, each one POST to `/v1/query` plus one evidence GET on the same demo forward, same token rules (no `curl -v`, no `--trace`):
- (2) the deliberate ambiguity demo, labelled in the evidence "ambiguous identities are not silently resolved (expected IdentityUncertain for LINKED_WITH_INTERNAL_DISAGREEMENT, ResearcherResolver.scala:295)": "How are Song Guo and Yonghui Li connected through coauthorship?" (both researchers carry LINKED_WITH_INTERNAL_DISAGREEMENT locally; the expected result is an uncertainty caveat or IdentityUncertain, which is the desired behaviour).
- (3) the ranking question, WITHOUT a topic: "Who are the top researchers by distinct coauthors since 2015, with team size and bridge metrics?" Topic-restricted ranking is not supported (topic is semantic context only, QueryPlannerAgent.scala:373): a known limitation for docs/limitations.md, not for this sheet.
Cum 1.66 at T0+2:11 (CP3). At CP3: write P; evaluate the C gate (section 3). If C is not admitted, go to S14.

S12. C and then F (CONDITIONAL; only if the section 3 gates admit them; H; one embedder run; the embedder starts at 0 tasks; the poison message is sent AFTER the enqueue so that C scales 0 -> 2 -> 4 cleanly). If admitted, start the read-only scaling evidence first (own terminal) and the manifest hash of `experiments/exp-s2-scaling/exp-s2-scaling.manifest` must be approved beforehand (it has 1800 s at 30 s = 61 samples, conditional):
    export AWS_PROFILE=scholarchain-dev-ops-read
    bash scripts/run-experiment.sh --manifest experiments/exp-s2-scaling/exp-s2-scaling.manifest --dry-run
    bash scripts/run-experiment.sh --manifest experiments/exp-s2-scaling/exp-s2-scaling.manifest --approved-manifest-sha256 <sha256 from the dry-run>
    export AWS_PROFILE=scholarchain
12a. Before: record queue state (the embedder must be at 0 tasks and the DLQ empty).
    aws sqs get-queue-attributes --queue-url <embedding_queue_url from the outputs> --attribute-names All > .ops/S1/raw/C/queue-before.json
    aws sqs get-queue-attributes --queue-url <embedding_dlq_url from the outputs> --attribute-names All > .ops/S1/raw/F/f1/dlq-before.json
12b. C backlog (dry-run first; the exact command prints):
    bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR of the n10000 run> --max-items 300 --holdout-modulus 11 --only-holdout --dry-run
    bash scripts/run-bounded-pipeline.sh enqueue --env dev --run-dir s3://<curated bucket>/graph/env=dev/scope=bounded/run=<RUN DIR of the n10000 run> --max-items 300 --holdout-modulus 11 --only-holdout --execute
`--max-items 300` keeps only the held-out records (about 896 of 9,862) and takes at most 300 in summaryId order, skipping stored ones, so none of them is among the S9 vectors. Expected `enqueued=300`; save as `.ops/S1/raw/C/enqueue-output.txt`. Expected scaling (computed): the embedder 0 to 2 to 4 tasks (+2 per period, 90 s cooldown), first task receiving at about 2-2.5 minutes, 13 embeds/min per task, drained at about 9.5-10 minutes after the enqueue; scale-in about 5 minutes after the queue is empty.
12c. F1 poison, right after the enqueue output appears (F only; one message; the DLQ is empty; record SentTime and MessageId; cut second in the drop order):
    aws sqs send-message --queue-url <embedding_queue_url> --message-body '{"experiment":"F","note":"deliberately invalid test message"}' > .ops/S1/raw/F/f1/send-message-output.json
Then read the DLQ message without deleting it:
    aws sqs receive-message --queue-url <embedding_dlq_url> --visibility-timeout 0 --max-number-of-messages 1 --attribute-names All > .ops/S1/raw/F/f1/dlq-message.json
12d. F2 stop (H only; approved by name before T0; ONE task only; cut first in the drop order): about 2 minutes into the drain, when at least 2 embedder tasks run:
    aws ecs list-tasks --cluster <cluster from the outputs> --service-name <embedder service from the outputs> --desired-status RUNNING
    aws ecs stop-task --cluster <cluster> --task <ONE task ARN from the list> --reason 'experiment F2' > .ops/S1/raw/F/f2/stop-task-output.json
Never use update-service, set-desired-count or any scale, terminate or delete command. Stop: more than one task stopped, no replacement within 10 minutes (record, no remedy), or a second DLQ message.
12e. Observe the drain and the scale-in to desired 0 only while the window ends before T0+2:13; save `.ops/S1/raw/C/queue-after.json` and `.ops/S1/raw/F/f1/dlq-after.json`. If the scale-in is not observed before T0+2:13 the teardown starts anyway and the missing scale-in is reported as NOT observed.

S13, S13b. D and F3: NOT RUN in plan B (kept out of the sheet on purpose).

S14. CloudWatch exports (H with ops-read; before teardown; overlapped with the cleanup inventory; about 10 minutes of the 25).
Run `export AWS_PROFILE=scholarchain-dev-ops-read`, then `experiments/common/cw_export_commands.txt` sections 2, 3 and 4 with `RAW=.ops/S1/raw`: the LIST step, `names.json`, the EXPORT of the groups that exist, the scaling activities (if C ran), alarm history, `describe-services` final, and the embedder log lines if C ran. A metric group that is not listed is skipped and noted, never invented.
S14a. Close the tunnel (H): stop the `aws ssm start-session` terminal (Ctrl-C), check that `http://127.0.0.1:18081/healthz` no longer answers, and `unset SCHOLARCHAIN_API_TOKEN SCHOLARCHAIN_API_URL`. Before S16.

S15. Teardown decision (H), planned T0+2:11, never later than T0+2:13. Compute P once more and write it with the UTC time; confirm no EMR cluster is active (any cluster active at T0+2:13 is terminated through the approved path, section 3, and reported); `git status --short` must print nothing. Teardown is never paused.

S16. Cleanup, SESSION mode, no snapshot (ALL steps H; `cleanup.sh apply` is human-only).
    git status --short
    export AWS_PROFILE=scholarchain-dev-tf-cleanup
    bash scripts/cleanup.sh inventory --env dev --label before
    bash scripts/cleanup.sh plan --env dev --mode session --session-dir <dir printed by inventory>
    bash scripts/cleanup.sh apply --env dev --mode session --session-dir <dir> --approved-checksum <plan sha256> --approved-manifest-sha256 <manifest sha256> --confirm DESTROY-SESSION-dev-<account id>      # H ONLY
    bash scripts/cleanup.sh inventory --env dev --label after --session-dir <dir>
    bash scripts/cleanup.sh report --env dev --mode session --session-dir <dir>
Expected: the plan destroys only the session stack (no data-tier resource) and creates NO snapshot; about 20 minutes plus gates; REMAINING by design: the data tier, the four CloudWatch log groups (30-day retention), `.../staging/sso-check.txt`, the priority files, the load report and run outputs, and the bootstrap tier. `cleanup.sh` may exit 5 on stale tagging-API listings (UNVERIFIED if fixed); the direct checks decide (`MSYS_NO_PATHCONV=1`, `export AWS_PROFILE=scholarchain`, read-only, all H):
    export AWS_PROFILE=scholarchain
    aws neptune describe-db-clusters --query "DBClusters[].DBClusterIdentifier"
    aws ec2 describe-vpcs --filters Name=tag:Project,Values=scholarchain --query "Vpcs[].VpcId"
    aws elbv2 describe-load-balancers --query "LoadBalancers[].LoadBalancerName"
    aws ec2 describe-vpc-endpoints --query "VpcEndpoints[].VpcEndpointId"
    aws ec2 describe-instances --filters Name=instance-state-name,Values=running --query "Reservations[].Instances[].InstanceId"
    aws rds describe-db-cluster-snapshots --query "DBClusterSnapshots[].DBClusterSnapshotIdentifier"
    aws emr list-clusters --active --query "Clusters[].Id"
    aws route53 list-hosted-zones --query "HostedZones[].Name"
Expected: all empty (the Route 53 check confirms the session zone is gone: a zone deleted within 12 h of creation is not charged, D-32 item 2). Planned end T0+2:36, wall-clock limit T0+2:46. Stop: a final-snapshot create or a data-tier destroy in the plan; any resource left running (report and tear it down the same hour: nothing is left up overnight).

S17. Raw evidence into the repository and checksums (H copies; E hashes and derives from the LOCAL files; after teardown; raw files are never edited afterwards).
    mkdir -p experiments/A/raw/S1 experiments/C/raw/S1 experiments/F/raw/S1
    cp -rn .ops/S1/raw/A/. experiments/A/raw/S1/
    cp -rn .ops/S1/raw/C/. experiments/C/raw/S1/
    cp -rn .ops/S1/raw/F/. experiments/F/raw/S1/
    cp -rn .ops/S1/raw/scaling/. experiments/A/raw/S1/scaling/
    cp -rn .ops/S1/raw/cloudwatch/. experiments/A/raw/S1/cloudwatch/
    cp -n .ops/S1/raw/METADATA.json .ops/S1/raw/timeline.txt .ops/S1/raw/state-machine-definition.json experiments/A/raw/S1/
Add the run records (`run-record.env`, `manifest-copy.manifest`, `step-*.log` of exp-a-emr and exp-a-smoke into `runner/`; the ER `summary.json` and the Hadoop counters under `sizes/n10000/`; `loaders-input-<N>.json` and `loaders-evidence-<N>` under `loaders/`). If C was not run the C and F raw directories hold only what exists; they are reported NOT RUN, never filled. Checksum immediately: in each raw directory `sha256sum` every file into `SHA256SUMS`. Derived tables only through the committed scripts (`python experiments/A/tools/collect_a.py --raw experiments/A/raw/S1 --out experiments/A/derived/S1`). Disclose manual interventions in human-gate.md. After teardown the human reads Cost Explorer (the final report needs the before, after and session figures) and writes the "AWS budget and overrun" section (D-27 item 6).

## 6. After the session

- The laptop vector load of the remaining summaries is NOT part of plan B. If wanted it costs Titan about 0.04-0.20 USD (UNVERIFIED) against the instructor's ceiling and needs the human's separate approval; it must not run in parallel with any other Titan caller (55 of 60 requests per minute).
- The idle cost of the kept data tier to Nov 30 (about 1.05 USD) is outside the 2.00 cap and inside the 30.06 ceiling.

## 7. Hash table (ONE table; sha256 of the committed files, computed 2026-11-22 by experiment-engineer at exp-x18)

| File | sha256 |
|---|---|
| experiments/exp-a-emr/exp-a-emr.manifest | 284c0ad7d189a19cee2ae7dd410dd345fa3cde8424c2b243a266429850b52ea2 |
| experiments/exp-a-smoke/exp-a-smoke.manifest | 7dfa0d45b03dcb61ccc73318d58c38dc1e2eb2389641d8d1c5b33541c2384e5f |
| experiments/exp-s2-scaling/exp-s2-scaling.manifest | 107d45c157033ae94b861c5dede1d5f5bf46b251a3b738a09507cc4c22e00579 |
| experiments/A/manifest.yaml | 55359bd59ae427082634940f2f453592cc02cbdf5000cfd0e907d63e3af38f31 |
| experiments/C/manifest.yaml | 1243a6d840bf54702b86cc5b28d38fdc21b66bc2cde0854e61a7ca5238e812e1 |
| experiments/D/manifest.yaml | 8560c4f02a5848b89df487e626c3ce5ecf1b7401df62adcc9de4b09e9c5d18e0 |
| experiments/E/manifest.yaml | 25b76e30b2fd4972b867cc06afe9e7358523ebfe9c6cf93e432e9932c69d31fa |
| experiments/F/manifest.yaml | 33065fce036ad6d0205aa4b114bbf492758408de4adb981dd35df731bdd0e6d3 |
| experiments/S2/session.yaml | d36f8793a9916511a06c555f066d46e60e36342b6ab33519c70ff1d3b09683d6 |
| scripts/pipeline-input-template.json | 9dfd1d42c011f5e4954fc076dc289c0c5dc90e7937f1d167cf25d8ec80b8f07b |
| scripts/spark-settings-template.json | d0974c9658e731e63d9fc82dee7e1c1ff21aa8433591be70f23fe49a73da17f6 |
| scripts/pipeline-input-template.md | 6df04536c9e4031ed6f5928e3eb6a13725c53afcd20b9587bffdb6e7d3e89259 |
| experiments/S1/run-sheet.md (this file) | not stated inside the file (a file cannot hold its own hash): `sha256sum experiments/S1/run-sheet.md` is printed in the exp-x18 report and recomputed by the human at P0 |

The exp-a-emr and exp-a-smoke hashes are the ones `run-experiment.sh --dry-run` prints as `manifest_sha256` once the files are committed unmodified. The templates are not manifest fields except `pipeline-input-template.json` (inside exp-a-emr as `template_sha256`); the spark-settings-template hash is not recorded in any manifest (the rendered settings are hashed into the bundle at prepare). `experiments/D/manifest.yaml`, `experiments/E/manifest.yaml` and `experiments/S2/session.yaml` changed only by a NOT RUN or retired banner. Any later edit to a file in this table changes its hash and requires a new approval.

## 8. Placeholders, open items and what is not verified

ONE placeholder table (every `<...>` in this sheet; the human fills each on the day or before; none is guessed here):

| Placeholder | Where it comes from |
|---|---|
| T0 | the human-confirmed apply time (D-36: target about 20:00 CST = 02:00Z Mon 2026-11-23; latest 21:14 CST) |
| `<12-digit account>`, `<account id>` | the human |
| `<curated bucket>` | the curated bucket name (the human; it contains the account id) |
| `<plan dir>`, `<plan sha256>`, `<plan-manifest sha256>` | printed by plan.sh (P2) |
| `<sha256 from the dry-run>` | printed by `run-experiment.sh --dry-run` of each manifest; must equal section 7 |
| AWS profiles (D-23 item 4) | plan `scholarchain-dev-tf-plan`; apply `scholarchain-dev-tf-apply`; reads and exports `scholarchain-dev-ops-read`; cleanup `scholarchain-dev-tf-cleanup`; `scholarchain` for package.sh, the EMR run-experiment step, start-loaders, the S8 reads and puts, the smoke, the port forward and token, SQS/ECS/enqueue and stop-execution |
| `<pipeline state machine ARN>`, `<demo_access_instance_id>`, `<alb_dns_name>`, `<alb_listener_port>`, `<smoke_token_secret_arn>`, `<embedding_queue_url>`, `<embedding_dlq_url>`, `<cluster>`, `<embedder service>` | `.ops/dev/outputs.json` |
| `$DIR`, `$BUNDLE_SHA` | `run-record.env` of the exp-a-emr run: `step_1_pipeline_prepared_dir`, `step_1_pipeline_bundle_sha256_derived` |
| `<execution ARN>` | `pipeline-evidence.env` of the prepared directory or the run record |
| `<j-ID of H>`, `<j-ID of S>` | `aws emr list-clusters` or the EMR step output |
| `<hours since apply>` | computed from timeline.txt |
| `RUN_ID`, `RUN_KEY`, `<RUN DIR>` | the Spark run id of the n10000 run; RUN_KEY is RUN_ID with `:` as `_`; RUN DIR is the directory name under `graph/env=dev/scope=bounded/` |
| `<N>` | the header line count printed by `grep -c '^#'` in S8 |
| `<session-dir>`, `<task ARN>` | printed by `cleanup.sh inventory`; `aws ecs list-tasks` in S12d |

Open before approval:
- The human-gate anchors `#s1-exp-a-emr`, `#s1-exp-a-smoke` and (only if C is admitted) `#s1-exp-s2-scaling` must exist in docs/agent-runs/phase-15/human-gate.md before the manifests are committed; `human-gate.md` is human-owned.
- `experiments/D/questions-d-v1.json` and `load-tests/plans/D-plan.json` are no longer needed for the session (D is not run).

Not verified: API on from the first apply (readiness before data exists); the n10000 graph load time, the EMR time (0.92 h) and `totalAfterCap` on EMR (the local v2 value 9,862 is a prediction for the EMR run, not a measurement of it); the Neptune load of the v2 node and edge types (Venue, Topic, Institution, PUBLISHED_IN, HAS_TOPIC, AFFILIATED_WITH): the loader readers were rehearsed locally on the v1 run only; whether the planner chooses ShortestPath for the demonstration wording and whether GraphPath evidence appears; whether `emr_max_total_instances` is 5; the EMRFS split behaviour (6 mappers at 1 MiB); the character set of `<RUN DIR>`; baseline 0.36/h, EMR 0.72/h, the C and F figures 0.19 and 0.06, the 0.12/day idle accrual and every price (Cost Explorer lags a day, so the live check is the console and the clock); that Route 53 does not charge a zone deleted within 12 hours (observed on Nov 17-22, D-32 item 2, not documented by AWS in this sheet); whether cleanup.sh still exits 5 on the stale tagging listings.
