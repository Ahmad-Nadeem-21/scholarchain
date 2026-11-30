# ScholarChain cleanup inventory

Owner: infra-engineer (`scripts/**`). Created in Phase 7, repair step 2e, under
`docs/agent-runs/phase-07/decisions.md` D-06 e ("Add `<checkpointDir>/run=*` to the cleanup
inventory"). The item was carried forward from `docs/agent-runs/phase-06/human-gate.md:55`.
Updated in Phase 12, 12c-2 (`docs/agent-runs/phase-12/decisions.md` D-01, D-02).

This file lists generated artifacts that are **cleanup candidates**. Being listed here does not
mean anything may be deleted. `scripts/cleanup.sh` and `scripts/run-bounded-pipeline.sh` now exist
(12c-2). `cleanup.sh` handles the **Terraform-managed** environment resources (see the section
"What `scripts/cleanup.sh` does" below). It does NOT delete anything listed under C-1 to C-5:
those are job outputs and local files, and no approved deletion path exists for them today (the
script's bucket-emptying step is for the three data-lake buckets of a full dev cleanup only, behind
its own gates). Any deletion of a C-entry stays a written human decision under escalation rule 2.

## What `scripts/cleanup.sh` does (12c-2)

| Step | Operator | Effect |
|---|---|---|
| `inventory` | agent-runnable (read-only) | BEFORE listing in `.ops/dev/cleanup-<UTC>/before-inventory.tsv`: Terraform state, resources tagged `Project=scholarchain` and `Environment=dev`, Route 53 hosted zones with their VPC association (R9), KMS keys with state and deletion date, CloudWatch log groups, ECR images, per-bucket object counts and bytes, Neptune clusters and cluster snapshots, active EMR clusters, Secrets Manager secrets (including those pending deletion). A section the identity cannot read is recorded UNKNOWN, never empty. Identity: the read-only role `scholarchain-dev-ops-read` (bootstrap policy part `inventory`; it also reads the state object for `terraform state list`). |
| `plan --mode session\|full` | agent-runnable | Saved `terraform plan -destroy` (session: `-target=` the seven hourly modules), its sha256 and the full list of resources it would destroy. Refuses: stale or UNKNOWN inventory, an unacknowledged hosted zone outside the environment VPC, a session plan that reaches a data-tier resource, any create or replace. |
| `empty-buckets` (full) | intended for the human only (the terminal check is a speed bump, not proof of a human; the real controls are the human-held SSO session that can assume the cleanup role, which has the same SSO-only trust as the other roles and no MFA condition, and the agent permission rules) | Empties the raw, curated and artifact buckets (all versions and delete markers) after the evidence-archive acknowledgement, the approved plan and manifest checksums and the typed token. Each bucket must be named by an `aws_s3_bucket` the approved full plan destroys and belong to the plan's account; the before inventory must match the hash in the plan and be fresh. |
| `apply` | intended for the human only (same note) | Applies a private copy of the saved destroy plan (terminal speed bump, the cleanup role assumed from the human's SSO session, plan and manifest checksums, token). Then the AFTER inventory and the diff. |
| `report` | agent-runnable (read-only) | AFTER inventory and the diff, REMOVED / REMAINS (with a reason) / UNEXPECTED / UNVERIFIED (exit 5), in `cleanup-report.txt`. An item whose after-section could not be read is UNVERIFIED, never REMOVED, and any unreadable after-section fails the report. |

Keep list for `cleanup.sh`: everything in `bootstrap/` (budget, apply and cleanup roles, boundary,
state bucket), `docs/agent-runs/**`, `reports/**`, `.ops/**`, Terraform state objects, and
all of the "Keep list" below. A KMS key goes into its 30-day deletion window and is reported as
REMAINS with its date. Hosted zones outside the environment VPC block the plan until a human names
them.

Placeholders are used throughout and are never filled in this file: `<env>` (`dev` or `staging`),
`<checkpointDir>` and `<outputRoot>` (Spark job settings), `<output-root>` (Hadoop settings),
`<runId>` and `<runDirId>`. No bucket name, account ID, Region, endpoint, or secret belongs here.
Concrete values are named only in the written human decision for one cleanup.

## Procedure for every entry (escalation rule 2, `docs/agents.md`)

1. **Before inventory (read-only).** List the exact candidate paths, with sizes and modification
   times, and the evidence for each one's safe-to-delete condition (marker presence or absence,
   the `run/run-metrics.json` excerpt, run status, run scope). Archive the listing.
2. **Written human decision.** It names every exact path (no globs) and the environment, and
   confirms that none of them is on the keep list below. Without it, nothing is deleted.
3. **Execution.** Only through the approved, human-gated `scripts/cleanup.sh` run by
   deploy-engineer (`docs/agents.md`, lifecycle row "Cleanup"), once that script exists and has been
   approved. No agent deletes ad hoc, and recursive S3 deletes are blocked by the guard.
4. **After inventory (read-only).** List again. Confirm that exactly the approved paths are gone
   and every keep-list item is untouched. Archive it next to the before listing.
5. Evidence needed for grading is kept until the instructor approves its archive location
   (`docs/agents.md`, lifecycle row "Cleanup").

Every command shown in this file is **READ-ONLY** (listing or existence tests). Agents have not
run any of them, and none is run in this phase. An operator runs them only in step 1 or 4.

## Keep list (never cleanup candidates under this inventory)

| Artifact | Why it is kept | Source |
|---|---|---|
| The configured checkpoint root `<checkpointDir>` itself | Only the run-scoped child is ever removed, never the configured root | `modules/spark/src/main/scala/scholarchain/spark/SparkAnalytics.scala:221-227`; `modules/spark/src/test/scala/scholarchain/spark/PipelineSpec.scala:580-582` |
| A completed Spark run directory `<outputRoot>/run=<runDirId>/` containing `_RUN_SUCCESS`, with every table, `run/run-manifest.json`, `run/run-metrics.json`, `run/plans/*.txt`, and `load-manifests/{neptune,dynamodb,s3vectors,s3}.json` | This is run output and evidence, not a checkpoint. Loaders read it (load only when `runStatus` is COMPLETE and the marker exists) | `modules/spark/README.md:207-222`; `SparkAnalytics.scala:48`, `:651-653` |
| A completed Hadoop job directory `<output-root>/run=<runDirId>/<job>/...` with `_SUCCESS`, and `run=<runDirId>/_RUN_INPUTS.json` | Run output and input record. Reruns skip it | `modules/hadoop/README.md:77-95` |
| `modules/entity-resolution/eval-results/**`, `modules/entity-resolution/gold/**` | Gold-set evaluation evidence and human-owned labels | `docs/agents.md` (ownership map, human-owned paths) |
| `docs/agent-runs/**`, raw experiment results under `experiments/**` | Human-owned evidence; raw results are immutable | `docs/agents.md` (human-owned paths; experiment-engineer row) |
| Neptune, DynamoDB, S3 Vectors, and other store data | Out of scope here. Any deletion is data destruction under escalation rule 2 on its own written decision | `CLAUDE.md` (architecture invariants); `docs/agents.md` escalation rule 2 |

## Entries

### C-1. Spark run-scoped checkpoint directories `<checkpointDir>/run=*`

- **Pattern:** `<checkpointDir>/run=<runDirId>`, where `<runDirId>` is the core run ID
  (`run:v1:<digest>`) with every `:` replaced by `_`. The directory name is therefore
  `run=run_v1_<digest>`.
  - Path formation: `SparkAnalytics.scala:173`,
    `checkpointRoot = s"${job.checkpointDir.stripSuffix("/")}/${runDirName(runId)}"`.
  - `runDirName` is `"run=" + runId.replace(':', '_')` (`SparkAnalytics.scala:122`).
  - The run ID is core `RunId.of(manifest)` (`SparkAnalytics.scala:164`), formatted `run:v1:...`
    (`modules/core/src/main/scala/scholarchain/core/ids/StableIds.scala:942`, `:965`).
  - The output directory uses the same name under `<outputRoot>` (`SparkAnalytics.scala:165`), so a
    checkpoint directory and its run's output directory share the `run=<runDirId>` segment.
- **Per run ID, and therefore per run scope.** `run.scope` (`bounded` or `full`) is part of
  `configDigest` and so of the run ID. A bounded run and a full run of the same inputs get
  different run IDs and different checkpoint directories (`modules/spark/README.md:60-62`;
  `docs/agent-runs/phase-07/agent-report-02-spark.md:17`). The scope is **not** visible in the
  directory name. Read it from `run/run-metrics.json` `runScope` (`modules/spark/src/main/scala/scholarchain/spark/pipeline/RunReport.scala:93`).
  A new `attempt` or `codeVersion` also gives a new run ID, and with it a new directory
  (`modules/spark/README.md:56-58`).
- **`checkpointDir` is operational, not identity.** It is excluded from the config digest and the
  run ID (`modules/spark/src/main/scala/scholarchain/spark/config/SparkJobSettings.scala:313-327`;
  `modules/spark/README.md:51-57`). The same run ID can therefore appear under more than one
  checkpoint root if it was run with different job settings. The authoritative link from a run to
  its checkpoint directory is `run/run-metrics.json` `checkpoint.dir`, which records the full
  checkpoint path and `deletedWhen` (`RunReport.scala:98-104`; `modules/spark/README.md:168-169`).
  The value comes from the settings key `checkpointDir` (`SparkJobSettings.scala:84-85`, `:116`,
  `:161`; it must not be blank).
- **Producer:** `sparkAnalytics` (`modules/spark/**`, spark-engineer), the Spark job
  `scholarchain.spark.SparkAnalytics`.
- **Contents:** reliable checkpoints at every stage boundary (`RunContext.cut`) and, for iterative
  algorithms, every `checkpointInterval` iterations. Local checkpoints live on executors and never
  appear here (`modules/spark/README.md:166-179`;
  `modules/spark/src/main/scala/scholarchain/spark/pipeline/RunContext.scala:39-52`). These are
  intermediate state with no provenance value of their own once the run has finished.
- **Where it lives:**
  - Local development and tests: a local filesystem path. Tests use
    `target/spark-test-runs/<prefix>*/.../checkpoints` (`modules/spark/src/test/scala/scholarchain/spark/testkit/Fixture.scala:412`; see C-4).
  - EMR (`<env>` = `dev` or `staging`): the module recommends HDFS, which is cluster-local, for
    `checkpointDir` (`modules/spark/README.md:170`; `RunContext.scala:50`). HDFS checkpoint
    directories disappear with the cluster, so leftovers matter only while a cluster runs.
  - **To confirm (Phase 12-13):** whether any environment will set `checkpointDir` to an S3 or
    other persistent URI. Nothing in the code prevents that, and such leftovers would persist and
    cost money. The settings file for each environment, and `scripts/run-bounded-pipeline.sh`, will
    decide this. Neither exists yet.
- **What the job already does (no operator action):**
  - On run status `COMPLETE`, the job deletes its own run-scoped directory. It refuses to delete
    anything whose name is not `run=<runDirId>` of this run (`SparkAnalytics.scala:199`,
    `:221-229`). This is tested in `PipelineSpec.scala:569-583`.
  - On `COMPLETED_WITH_INVARIANT_FAILURES` (exit 3, no `_RUN_SUCCESS`), or on a failure or
    exception (exit 1), the directory is **kept for inspection** (`SparkAnalytics.scala:194-200`,
    `:221-223`, `:652-658`; `modules/spark/README.md:169`).
  - No checkpoint directory is created for: a configuration error or an exceeded limit (exit 2)
    (`SparkAnalytics.scala:124-133`; `modules/spark/README.md:34-36`); `ALREADY_COMPLETE` or
    `REFUSED_PARTIAL_OUTPUT` (`SparkAnalytics.scala:167-173`, which return before line 173).
- **Cleanup candidates (what can be left behind):**
  1. Runs that ended `COMPLETED_WITH_INVARIANT_FAILURES`: kept on purpose.
  2. Runs that failed or were killed (exception, lost executor, step cancelled, driver killed).
     A failed run is rerun with the next `attempt` (`modules/spark/README.md:177-179`), which gives
     a new run ID and a new checkpoint directory. The old directory is never reused, and nothing
     cleans it up.
  3. A COMPLETE run whose own deletion did not happen. `_RUN_SUCCESS` is written inside the stages
     (`SparkAnalytics.scala:653`) **before** the deletion at `:199`, so a crash or kill between the
     two leaves a checkpoint directory for a run that has its marker. **To confirm** with
     spark-engineer: the exit code of a run whose checkpoint deletion throws after the marker was
     written.
- **Safe-to-delete condition (all must hold, per exact directory):**
  - (a) No Spark application is using it. The run's job has ended (EMR step terminal, or no
    driver running), and no other run has the same run ID (same inputs, config, scope, attempt,
    and code version) in progress.
  - (b) Either the matching output directory `<outputRoot>/run=<runDirId>/` contains
    `_RUN_SUCCESS` (case 3 above), **or** the run is failed or abandoned (cases 1 and 2) **and**
    the human has recorded that inspection is finished. That covers any incident report under
    `docs/incidents/**`, and the next attempt being complete or the run being abandoned.
  - (c) `<checkpointDir>` was matched to its run through that run's `run/run-metrics.json`
    `checkpoint.dir`, or, for a run that died before `run/run-metrics.json` was written, through
    the job settings file used for the run. The run-dir name alone is not enough, because
    `checkpointDir` is not part of identity (see above).
  - (d) The candidate is the child `run=<runDirId>`, never the root `<checkpointDir>`.
- **Retention and keep rule:** keep every directory of an invariant-failing or failed run until (b)
  holds. On EMR with HDFS, retention is also bounded by cluster lifetime, and clusters must not
  be left running after their job (`docs/agents.md` escalation rule 6). Deleting a checkpoint
  directory never touches the run's output directory (keep list).
- **Environments:** local (developer machine, tests), `dev`, `staging`.
- **Required approval:** a written human decision naming the exact `<checkpointDir>/run=<runDirId>`
  paths and `<env>` (escalation rule 2). Execution only through the approved `scripts/cleanup.sh`
  run by deploy-engineer, once it exists (deferred to Phase 12-13). Local developer directories:
  the human. Under `target/**` this is C-4.
- **Before and after inventory (READ-ONLY commands, examples with placeholders):**
  - HDFS on the EMR primary node: `hdfs dfs -ls <checkpointDir>` and
    `hdfs dfs -du -s -h <checkpointDir>/run=<runDirId>`
  - S3 (only if an environment ever uses an S3 checkpoint root): `aws s3 ls <checkpointDir>/` and
    `aws s3 ls --recursive --summarize <checkpointDir>/run=<runDirId>/`
  - Local: `ls -ld <checkpointDir>/run=*`
  - Marker check for (b): `hdfs dfs -test -e <outputRoot>/run=<runDirId>/_RUN_SUCCESS` (exit 0
    means present), or `aws s3 ls <outputRoot>/run=<runDirId>/_RUN_SUCCESS`
  - Link check for (c): `hdfs dfs -cat <outputRoot>/run=<runDirId>/run/run-metrics.json`, or
    `aws s3 cp <outputRoot>/run=<runDirId>/run/run-metrics.json -` (both read-only; read
    `checkpoint.dir`, `runStatus`, `runScope`)

### C-2. Incomplete Spark run output directories (no `_RUN_SUCCESS`). Default: KEEP

- **Pattern:** `<outputRoot>/run=<runDirId>/` without `_RUN_SUCCESS`.
- **Producer:** `sparkAnalytics` (spark-engineer).
- **How it arises:** an invariant-failing run (`COMPLETED_WITH_INVARIANT_FAILURES`, exit 3,
  `SparkAnalytics.scala:652-658`) or a failed run. A rerun into it is refused with
  `REFUSED_PARTIAL_OUTPUT` "for a human to inspect"; the job never deletes or overwrites it
  (`SparkAnalytics.scala:135-137`, `:167-171`; `modules/spark/README.md:221-222`).
- **Environments:** local, `dev`, `staging`.
- **Retention and keep rule:** this is evidence of a failed run, including `run/run-metrics.json`
  with its invariants, and it is **kept by default**. It is listed only so that it is inventoried.
  Its load manifests are not loadable (`modules/spark/README.md:219-221`).
- **Safe-to-delete condition:** only on a written human decision after inspection, naming the exact
  directory. Prefer archiving over deletion while grading evidence may need it.
- **Required approval and inventory:** as in the procedure. READ-ONLY listing:
  `hdfs dfs -ls <outputRoot>` or `aws s3 ls <outputRoot>/`, plus the marker check from C-1.

### C-3. Partial Hadoop job output directories (no `_SUCCESS`). Default: KEEP

- **Pattern:** `<output-root>/run=<runDirId>/<job>/...` where the job directory has no `_SUCCESS`.
- **Producer:** `hadoop` (hadoop-engineer).
- **How it arises:** a job that did not finish. A rerun "fail[s] without touching it (partial
  output: a human decides)" (`modules/hadoop/README.md:81-82`). A run directory holding job output
  but no `_RUN_INPUTS.json` is refused too (`modules/hadoop/README.md:94-95`).
- **Environments:** local, `dev`, `staging`.
- **Retention and keep rule:** keep until a human decides. Never touch sibling job directories that
  have `_SUCCESS`, or `_RUN_INPUTS.json` (keep list).
- **Safe-to-delete condition:** a written human decision naming the exact job directory, after
  confirming no job of that run is running.
- **To confirm (Phase 12-13):** whether a Hadoop run on EMR also leaves temporary job or staging
  directories outside `<output-root>` (for example the output committer's temporary directory or
  EMR staging). None is documented in this repository yet, so none is listed.
- **READ-ONLY listing:** `hdfs dfs -ls -R <output-root>/run=<runDirId>` or
  `aws s3 ls --recursive <output-root>/run=<runDirId>/`.

### C-4. Local Spark test run directories `target/spark-test-runs/**` (local only)

- **Pattern:** `<module dir>/target/spark-test-runs/<prefix><random>/`, created by
  `LocalSpark.tempDir` (`modules/spark/src/test/scala/scholarchain/spark/testkit/LocalSpark.scala:61-65`),
  including test checkpoint roots (`Fixture.scala:412`; `PipelineSpec.scala:626`).
- **Producer:** the `sparkAnalytics` test suite (spark-engineer), run by `sbt check` or `sbt test`.
- **Environment:** developer machines and CI only. No cloud resource.
- **Retention and keep rule:** generated build output. `target/**` is written only by tools and is
  never hand-edited by agents (`docs/agents.md`, human-owned and unowned paths). Phase evidence is
  kept as logs under `docs/agent-runs/**`, not as these directories. **To confirm:** that no phase
  evidence file points to a path under `target/spark-test-runs/`.
- **Safe-to-delete condition:** no test JVM is running. Removal is done by the human or by the
  build tool's clean task, never by an agent tool call.
- **Approval:** the human (local only). Inventory step: READ-ONLY `ls -l target/spark-test-runs`
  in the module directory.

### C-5. `modules/spark/artifacts/` (local only). To confirm

- **What is known:** a stray directory "created by Spark 4 itself" during local test runs
  (`docs/agent-runs/phase-06/repair-06.md:42-44`), now ignored by Git (`.gitignore:24-25`,
  "Generated Spark job artifacts (D-06 c)"; `docs/agent-runs/phase-07/repair-03-build.md:11`).
- **To confirm:** its exact producer (presumably the Spark session artifact directory) and whether
  it can hold anything other than per-session scratch.
- **Producer:** Spark runtime in local test sessions (`sparkAnalytics` tests, spark-engineer).
- **Environment:** developer machines only.
- **Safe-to-delete condition:** no Spark test JVM running. Removal is done by the human.
- **Approval and inventory:** the human. READ-ONLY `ls -la modules/spark/artifacts`.

### P-1. Post-grading (dated 2026-11-30): S3 Vectors laptop-load vectors, KEEP UNTIL GRADING

- **Human decision (2026-11-30, verbatim):** "S3 Vectors: keep the 9,862 vectors until grading;
  add them to the post-grading cleanup list." Until grading is complete nothing here is deleted.
  This entry is a documentation record only. It does not approve any deletion. Deletion after
  grading needs its own written human decision naming the exact resources (escalation rule 2).
- **Producer:** storage `LocalVectorLoadMain` (laptop vector load), run ID
  `run:v1:e4dbc0e76bf8faffed2a4588476375e5`, 2026-11-29T21:13Z to 2026-11-30T00:13Z UTC.
- **Where:** the existing `dev` vector bucket. Its name is the Terraform output `vector_bucket_name`
  (`infra/terraform/modules/s3_vectors/outputs.tf:1`; consumed as `SCHOLARCHAIN_VECTOR_BUCKET`,
  `infra/terraform/modules/stack/main.tf:41`). It is defined by
  `aws_s3vectors_vector_bucket` in `infra/terraform/modules/s3_vectors/main.tf` (name local
  `local.vector_bucket_name`, line 24). No bucket name or account ID is recorded here.
- **Contents (9,862 vectors in four indexes):**

  | Index (Terraform name `<index-type>-<env>-<run-scope>`) | Vectors |
  |---|---|
  | `researcher-profile-v1-dev-bounded` | 3,500 |
  | `collaboration-community-v1-dev-bounded` | 1,500 |
  | `paper-abstract-v1-dev-bounded` | 4,000 |
  | `topic-institution-summary-v1-dev-bounded` | 862 |
  | `collaboration-path-v1-dev-bounded` | 0 |

- **Evidence:** `experiments/E/raw/VECTOR-LOAD-v2/summary.json` and
  `experiments/E/raw/VECTOR-LOAD-v2/ledger-digest.json` (raw results, immutable, keep list).
- **Idle storage cost:** about USD 0.003 per month (ledger storage-month estimate,
  `experiments/E/derived/SPEND-v2/spend-aggregate.json`).
- **Terraform-managed?** Yes, bucket and all five indexes. The bucket is
  `aws_s3vectors_vector_bucket.unprotected` and the indexes are `aws_s3vectors_index.unprotected`
  (`modules/s3_vectors/main.tf:58`, `:112`). `dev` sets `protect_stateful = false`
  (`infra/terraform/environments/dev/main.tf:39`), so there is no `prevent_destroy` in `dev`.
  The vectors are **data inside** those Terraform-managed indexes, not separate resources, and
  Terraform does not track them. The bucket has `force_destroy = false` (`main.tf:68`).
- **Which cleanup step removes them:**
  - `cleanup.sh plan --mode session` refuses any plan reaching a data-tier resource, and
    `aws_s3vectors_vector_bucket` and `aws_s3vectors_index` are in that list
    (`scripts/lib/cleanup-lib.sh:25`; `scripts/cleanup.sh:580`). A session teardown therefore keeps
    the vectors, by design.
  - `cleanup.sh plan --mode full` then `apply` (human only) would destroy the indexes and then
    the bucket through Terraform. The cleanup role is allowed `s3vectors:DeleteIndex` and
    `s3vectors:DeleteVectorBucket` on this environment's bucket and indexes
    (`infra/terraform/bootstrap/main.tf:1917-1921`). Destroying an index through the provider is
    expected to remove the vectors it holds, so no separate vector-delete step should be needed.
    **To confirm** (not verified in this edit, no AWS calls made): the pinned provider (6.71.0)
    index delete behaviour with a non-empty index, from provider documentation or a human-run plan.
  - `cleanup.sh empty-buckets` does **not** cover vectors. It empties only the raw, curated and
    artifact buckets, each of which must be an `aws_s3_bucket` the approved full plan destroys
    (`scripts/cleanup.sh:19`, `:363-380`, `:655`). Vector buckets are not `aws_s3_bucket`.
- **GAPS (explicit):**
  1. Neither the BEFORE nor the AFTER inventory counts vectors or lists vector indexes. The
     inventory has no S3 Vectors section: `scripts/lib/cleanup-lib.sh` mentions `s3vectors` only
     in the data-tier type list and in report classification (`:25`, `:348`), and `cleanup.sh`
     has no vector listing. The vector bucket and indexes can appear only through Terraform state
     and the `Project`/`Environment` tag listing, if the tag listing returns them. `report` cannot
     show that 9,862 vectors were removed. Closing this gap is an infra-engineer work order
     (add a read-only S3 Vectors section, with `s3vectors:ListIndexes` and `ListVectors` already in
     the read policy at `bootstrap/main.tf:446-451`). Until then the human confirms removal by
     inspection, with the index and bucket absent from the AFTER Terraform state.
  2. Deleting only the vectors while keeping the indexes (partial cleanup) has no approved path.
     The storage loaders' vector deletion plans are storage-engineer's, under their own gates
     (see "Not yet inventoried"). The only approved route here is the full destroy.
- **Required approval:** a written human decision after grading, naming the `dev` vector bucket
  and the five index names above. Execution through `scripts/cleanup.sh`: `inventory`, `plan --mode
  full` and `report` by deploy-engineer; `apply` (and `empty-buckets` for the data-lake buckets)
  by the human only. Evidence needed for grading is kept until the instructor approves its archive
  location.

## Not yet inventoried (to confirm in Phase 12-13)

The Terraform-managed resources are handled by `scripts/cleanup.sh` (section above) and are not
repeated here. Generated, deletable artifacts that are NOT Terraform resources still need entries
here, each with the same fields. Candidates (none confirmed yet; `run-bounded-pipeline.sh` now
records the job output prefixes and `run=` directories of each run in its evidence file):
- EMR cluster logs and step logs;
- the S3 location of `scripts/run-bounded-pipeline.sh` staging inputs and job JARs;
- any persistent checkpoint root (C-1);
- the storage loaders' vector deletion plans. Those deletions belong to storage-engineer's loader
  logic under its own gates (`docs/agent-runs/phase-07/prompt.md:81-84`); they are not cleanup
  under this file.
