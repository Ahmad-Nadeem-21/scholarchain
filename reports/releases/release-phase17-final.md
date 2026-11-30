# Release manifest: ScholarChain Phase 17 final (record only)

- record id: release-phase17-final
- author: deploy-engineer (work order P17-R1, record-only)
- date: 2026-11-29
- machine-readable twin: `reports/releases/release-phase17-final.json` (same content)
- nature: a RECORD of existing repository state and archived evidence. There is NO Phase 17 deployment, no human deploy approval in this phase, no AWS call, no terraform, no sbt, no docker build, and no git staging, commit or tag in the making of this record.
- redaction: account IDs, bucket names, ARNs, profile names and keys are not written. Registry host is shown as `<account>.dkr.ecr.us-east-1.amazonaws.com`.
- rule for every value: copied from a cited repository file, or computed by a command listed in section 12. Where no value exists the text says NOT RECORDED or NOT APPLICABLE with the reason.

## Evidence classes used in this record

FIXTURE (synthetic or offline), AWS-FIXTURE (synthetic fixture on live AWS, Phase 14), REAL-DATA LOCAL (real DBLP subset, laptop), REAL-DATA EMR (real DBLP subset, EMR). Each section below carries its class.

## 1. Commit (class: n/a, repository state)

| Field | Value | Source / command |
|---|---|---|
| Base commit SHA (HEAD) | `b4165c0c06384169ddda99bab0ea8c11c6cd9a06` | `git rev-parse HEAD` |
| Base commit date | 2026-11-29T22:45:23-06:00 | `git log -1 --format='%H %cI' HEAD` |
| Branch | `main` | `git rev-parse --abbrev-ref HEAD` |
| Release commit SHA | TODO(human): the human commits Phase 17 and records the hash | NOT RECORDED: no Phase 17 commit exists yet |
| Release tag | TODO(human): the human tags the release | NOT RECORDED: no tag exists yet |
| Working tree | NOT CLEAN at the time of this record (uncommitted Phase 17 documentation) | `git status --short` |

Uncommitted paths at the time of the record (`git status --short`, 14 lines at the first call; the untracked Phase 17 evidence directory grows while Phase 17 runs, so treat it as a directory):

- modified: `README.md`, `docs/api-reference.md`, `docs/architecture.md`, `docs/data-lineage.md`, `docs/demo-script.md`, `docs/evaluation.md`, `docs/evidence-classes.md`, `docs/limitations.md`, `docs/runbook.md`, `docs/service-limits.md`, `docs/threat-model.md`
- untracked: `docs/agent-runs/phase-17/` (at the later `git ls-files --others` call it held `agent-report.md`, `prompt.md`, `test-report.md`), `docs/deliverables.md`, `reports/final-report.md`
- no modified file under `build.sbt`, `project/`, `datasets/`, `experiments/`, `infra/`, `prompts/` or `modules/` (`git status --short -- build.sbt project datasets experiments infra prompts modules` printed nothing). So every artifact checksum in section 9 describes both the base commit and the working tree.

## 2. Image digests (class: AWS-FIXTURE, Phase 14)

These are the LAST DEPLOYED images (Phase 14, dev, smoke deploy of the synthetic fixture). They were NOT rebuilt for this release. No Phase 17 image exists. The stack was torn down at the end of Phase 14 (session cleanup), so no revision is currently deployed; the data tier was retained by design.

Source: `reports/deployments/dev-e33dcc9d7520-20261111T232957Z.md` (verify record) and `reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md` section 3.

Final deployed image (built from commit `e33dcc9d7520a8779685c62ecd9dfe2fa096912c`, present in the repository history: `git cat-file -t` prints `commit`):

| Image repository | Tag (git SHA, immutable) | ECR digest | Registry | Task definitions at verify |
|---|---|---|---|---|
| `scholarchain-dev-services` | `e33dcc9d7520a8779685c62ecd9dfe2fa096912c` | `sha256:40bb531fd4f41142236425672e27efdaae8ddcf54a063f40cf51340f3dc39226` (package manifest 2026-11-11T22:08:26Z; ECR check PASS; the one running api task ran the same digest) | `<account>.dkr.ecr.us-east-1.amazonaws.com` | api `scholarchain-dev-bounded-api:6`, worker `scholarchain-dev-bounded-embedding-worker:7`, loaders (run, graph, vector) `:6` |

Earlier images of the same repository, recorded for history only (not the release candidate):

| Commit tag | Digest | Note |
|---|---|---|
| `5744d3b16d18` | `sha256:4fd37d3951db65bd946b9defa025cda9898585535ceded0670dfd8791720b769` | run loader exit 1 (snappy, 14-INC-01) |
| `62623449` (manual retag of the 5744d3b image) | digest began `f399...`; rest NOT RECORDED | human-run ECR retag, disclosed in the deployment report section 11 |
| `5e7f433d5682` | `sha256:ba811864736c4b1846c9b6bf3568622519db56db13f06e3e2fe8597c71522dc1` | api failed to compose (D-17) |

Notes and gaps:

- One services image serves the api and worker task definitions in the verify record. For the loader task definitions the report records only the task-definition revision; the loader image digest is NOT RECORDED separately.
- Hadoop, entity-resolution and spark-analytics job jars were pushed to the artifact bucket at Phase 14. Their SHA-256 values are NOT RECORDED in the cited deployment report (it says only that the hadoop and entity-resolution jar hashes were identical between 5744d3b and 5e7f433). NOT APPLICABLE for Phase 17: no jar was rebuilt in this phase.
- The deployment verify status is FAIL on one check (`cloudwatch-alarms`, `scholarchain-dev-bounded-neptune-capacity` in ALARM), accepted by the human for the smoke test. The smoke run had 9 of 11 checks PASS per window; `query-answered` and `claim-evidence` FAIL (ABSTAINED; Nova 2 Lite known issue D-07). The Phase 14 report calls the result PARTIAL PASS. This record does not upgrade it.
- The ECR repository holds 4 images (retained data tier, per the cleanup section of the Phase 14 deployment report).

## 3. Terraform plan checksums (class: AWS-FIXTURE for Phase 14; REAL-DATA EMR session for Phase 15)

Environment `dev`, account `<acct>` (redacted), Region `us-east-1`, Terraform v1.15.8, provider `hashicorp/aws` 6.71.0 (per `docs/service-limits.md`). Every Phase 14 apply record shows `approved_checksum` equal to `plan_sha256` and `stateful_accepted=0` (deployment report section 2). Applies are the human-only step `deploy.sh apply` (human-run under escalation rule 4; the report records the role `scholarchain-dev-tf-apply`).

Phase 14 plans (source: `reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md` section 2, copied from `plan-manifest.env`):

| Plan dir (commit-timestamp) | add/change/destroy/replace | plan_sha256 | Apply exit |
|---|---|---|---|
| 62f354700591-20261109T232719Z | 226/0/0/0 | `74fd134b1b00770179b2e2d38585bc96370d032116777e93e666e953fb993e51` | 1 |
| 419c05d9b119-20261110T005451Z | 32/1/3/3 | `d1facb3a850b723a2265bf8f8073dde11757e8c532d2da72537b499f0620adbf` | 1 |
| d803e879ef10-20261110T030526Z | 15/1/7/6 | `8f8d71b88a1cee7d8283679b718e6f51c5b580aaed956dc6a5b8089f14e16e50` | 1 |
| 8107c7dffe49-20261110T054242Z | 10/3/7/6 | `f2a6b5273dc5996358118dbcbc42a14b1f321fbc510f014bd4decb1adcab0132` | 1 |
| 4985a1feb89d-20261110T064621Z | 7/3/7/6 | `d1a9cd1552664ffabbf673a6b68a665dc5eb0d47e7edfb8d73dbe42d79a9a226` | not applied (gate failed) |
| 62623449db02-20261110T073114Z | 6/3/6/5 | PARTIAL: D-14 gives `4e5eef78...c3e4a7a0` (prefix and suffix only). Full value NOT RECORDED in the report (kept in the evidence archive) | 0 |
| 5e7f433d5682-20261111T041301Z | 5/3/5/5 | `ac32c45f1124d7d2f6251dfb2a0baa4ca2cc097571f5fed4945873c67c65c185` | 0 |
| 5e7f433d5682-20261111T043302Z (S7) | 0/1/0/0 | `0290041dbf864e7b8efefcf36e90a5fa38d9c020789fc36fa91c32258d1947f8` | 0 |
| e33dcc9d7520-20261111T220835Z (full redeploy) | 136/0/5/5 (10 IAM) | `7c8462ac38a421ac4f1f1c70286056c35ab6e431b3d2d10ee24c2ca41b8bd8a7` | 0 |
| **e33dcc9d7520-20261111T230438Z (S7, final; the plan named by the verify record)** | 0/1/0/0 | **`c0e0fb007e868596b79216f952226edc9d912bca5030e9230d2b3bee0d6de97d`** | 0 |

Dates: the plan directory names carry the UTC date and time (2026-11-09 to 2026-11-11). Bootstrap IAM applies (D-10 to D-12, D-18) were human-run; their plan files are NOT in the archive and are NOT RECORDED here.

Phase 15 plans (partial; only what tracked files record):

- Dev deploy plan `b79103c84ecf-20261118T081910Z`: `plan_sha256 10be36a57e6658dba1db4a7fb91c567c53cf3c7db86b06c4bf0d8677a0800125`, `manifest_sha256 69cc57388dcec53e55403d02a338df86107c14c63180c635fbef8e24bb3adb16`, 167 add / 5 change / 0 destroy / 0 replace, human-approved (`docs/agent-runs/phase-15/decisions.md` line 482). Whether and when it was applied: NOT VERIFIED by this record (the decision says the apply was to run at the next session start).
- Session cleanup plan of the EMR run (`experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/dev/cleanup-20261123T055909Z/plan-session/plan-manifest.env` and `apply-record.env`): `plan_sha256 b6c1cd2d3bb887a74c57f9895fbc067724958bc86774a5e3b713a5e0d73e60b7`, destroy 158, commit `c88028a22be459522235406e45b1e470d54d7190`, plan created 2026-11-23T06:03:26Z, applied 2026-11-23T06:18:29Z with `terraform_exit=0` (human-only `cleanup.sh apply`). This is a DESTROY plan, not a deploy plan.
- The deploy plan checksum for the EMR run commit `c88028a22be4` itself: NOT RECORDED in the tracked files read for this record.
- Another cleanup plan, `cleanup-20261119T072331Z`: 0 add, 0 change, 153 destroy, `plan_sha256 318c5317...` (truncated in the source, `decisions.md` line 527), full value NOT RECORDED.

Staging: NOT APPLICABLE. Staging was never planned for apply or applied; no staging plan checksum exists.
Phase 17: NOT APPLICABLE. No Terraform plan was made in Phase 17.

## 4. Dataset snapshots (class: REAL-DATA, subsets also used by FIXTURE tests)

Source: `datasets/dataset-manifest.yaml` (`manifest_status: draft-phase-15-change-set-2`, sha256 in section 9). The word `UNVERIFIED` appears 91 times and `PENDING` 4 times in the file (`grep -c`, counts lines); UNVERIFIED facts are NOT confirmed and are marked below.

| Dataset | Snapshot | Checksum (sha256) | Status / markers |
|---|---|---|---|
| DBLP XML dump | `dblp-2026-11-01` (DROPS monthly snapshot, DOI 10.4230/dblp.xml.2026-11-01), retrieved 2026-11-13T10:01:30Z, 1,116,142,729 bytes, 13,073,341 records scanned | `0376ad019b216553faff0a14e1757b2d4c7a3b84c1beacf0511ef83695211b18` (upstream md5 `18ad5db59592406ec74289975c4b44cb`, md5_verified true) | REAL-DATA, verified. License CC0 verified from the DTD header; the DBLP FAQ second confirmation is pending |
| DBLP DTD | retrieved 2026-11-13T03:00:52Z | `2d864498f9eef9298662df11e3874171ff24cd4a21ab5974f1369c90acdb1ef6` (13,134 bytes) | REAL-DATA, verified |
| DBLP subset rule `dblp-subset-v1` (slice `ds-db-net-core-2015-2023`, years 2015 to 2023, seed `scholarchain-dblp-subset-v1`, hash scheme `dblp-subset-hash-v1`, FROZEN 2026-11-13, 128,800 works in the slice) | nested sizes: **n10000** (the size used by every real-data run), n30000, n100000, full | `dblp-subset.xml.gz` n10000 `e0f61e3c5d03f53871e72b5cc4b0566f30ec48b90ec9cd7aea6c9e1a8aae058d` (1,264,681 bytes); uncompressed `dblp-subset.xml` n10000 `cf9f44e7200731945269767685f260b312eef61d42efab25f21fef37869bff6c` (5,859,408 bytes). n30000 gz `ce1d9b7347441afe7187056248cb94d8d6231c413ba02e45b8d45a6751e1826b`; n100000 gz `cab4e6c7c30c7a4e4e7f5f568dc7d1ad765dc21b9471b11d5e45b947ddbb27fb`, xml `fe9f970e4194232a83f23a86252118f56536050d0ca3f8530f4b7633c0956875`; full gz `37bf03c3a173406842fb41847993e5f5f35f9acbda478e3f39de076d209a2ec3` | REAL-DATA, verified locally 2026-11-13/14. n10000 id lists: keys `c8f944415173aea238714293b1d11d4a98e6ea8a6980af09ed317a02f0f6e544`, dois `ee47905b91fb9237601b0cc355a7909ca36de6646b63ea9036e45a25cdf2fdc7`, orcids `a554bf5f2864db5b062c45ae642d2b01fdd01d2447386b918c0061be10e79d95`. The subset files are untracked (`datasets/.work/`); only the hashes are in the repository |
| OpenAlex works / authors (public API) | `2026-11-16` (UTC retrieval date) | works `fc2aad9787fd81d981fb54725e6a42da5474429284d5aa1d2721c4e09a31ff15`; authors `665814e635c36ff075f65b4c12510e33053defb36b018b8bbbf5429bde52860b` (fetch for the n100000 DOI list) | REAL-DATA. 96,902 of 97,223 DOIs found (99.67 percent). Some field and filter facts remain UNVERIFIED in the manifest (authors filter name, select field names, cause of extra records) |
| Crossref works (public API) | `2026-11-16` | works `fe692ea0092327557497d2f2d782f9950d0cb5e1aee38a41211e3449e025da40`; n10000 filtered `bba4b6472c39e777708a2c8c409e31256892ab25ffb2d9da81f29a8358d76cde` | REAL-DATA. Multi-DOI filter semantics, work-object schema and schema version are marked UNVERIFIED in the manifest |
| ORCID public records (public API) | `2026-11-16` (fetch started; finished 2026-11-17T23:03:45Z, so the records span two UTC dates) | records `9bf97f49d632ad462217e2bfa6f15302fadf525eeb288ae20c51f9179cea4869`; n10000 filtered `f25fd52729d59e5b9f426543e83b286f478889c3cc9d116dc1dae332d8936c5a` | REAL-DATA. Anonymous endpoint, upstream schema and version, daily quota, and attribution rules are marked UNVERIFIED in the manifest. Real ORCID records are never committed |
| Semantic Scholar | NOT APPLICABLE: not selected (D-01 decision 2; D-15 decision 1), never fetched | NOT APPLICABLE: nothing fetched | License, format, size, release naming and checksums are UNVERIFIED in the manifest and stay so |
| Synthetic samples (`datasets/samples/**`) | not a snapshot | listed in `datasets/samples/SHA256SUMS` (tracked) | FIXTURE: synthetic, fictional records |

Subset rule: the n10000 subset is the 10,000 smallest of `sha256(hash-scheme, seed, DBLP key)` within the slice after excluding `reference/` and `journals/corr/` keys. n10000 counts: 10,000 works, 9,738 distinct DOIs, 11,354 distinct ORCID iDs (manifest `subset_outputs`).

## 5. Run IDs (class stated per row)

| Run | Identifier | Class | Source |
|---|---|---|---|
| Hadoop, six jobs, local (n10000) | `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4`, policy `hadoop-normalize-v2`, exit 0 | REAL-DATA LOCAL | `docs/data-lineage.md` section 5; `experiments/A/raw/LOCAL-REHEARSAL/README.md` |
| Hadoop on EMR (n10000) | same Hadoop run ID `run:v1:8153fe37ecf99b60c14f1cc326ab1ab4`; EMR execution `dev-c88028a22be4-20261123T052749Z`; pipeline run ID `pipeline-dev-dblp-2026-11-01-c88028a22be4-20261123T052749Z`; step `hadoop-n10000` COMPLETED, 928 s; cluster release emr-7.14.0, Hadoop 3.4.2; run commit `c88028a22be459522235406e45b1e470d54d7190`; overall execution FAILED at the ER step (15-INC-03) | REAL-DATA EMR (Hadoop step only; partial) | `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/results.md` sections 1 and 2; `docs/data-lineage.md` section 5 |
| ER v2 | `run:v1:03aa19cf03437758a0da587d01b59ee5`, `er-policy-v2`, `er-decision-v2` | REAL-DATA LOCAL | `docs/data-lineage.md` section 5 |
| ER v3 | `run:v1:6041600639e130dbc343bbbc9ff1cfba`, `er-policy-v3` | REAL-DATA LOCAL | `docs/data-lineage.md` section 5; `docs/evaluation.md` line 117 |
| Spark v2 | `run:v1:640666acad851b6bff49e24cb06fa7b7` | REAL-DATA LOCAL | `docs/data-lineage.md` section 5 |
| Spark v3 (graph run) | `run:v1:e4dbc0e76bf8faffed2a4588476375e5` (takes `er-policy-v3` decisions as input) | REAL-DATA LOCAL | `docs/data-lineage.md` section 5 |
| Vector load (S3 Vectors, laptop, real AWS calls) | graph run `run:v1:e4dbc0e76bf8faffed2a4588476375e5`, snapshot `dblp-2026-11-01`; 9,862 vectors put, 0 rejected, 9,862 embed calls, 494 put calls; five indexes (`researcher-profile` 3,500; `collaboration-community` 1,500; `paper-abstract` 4,000; `topic-institution-summary` 862; `collaboration-path` 0); estimated spend USD 0.129944 cumulative, ledger total USD 0.127628, cap USD 0.50 | REAL-DATA LOCAL | `experiments/E/raw/VECTOR-LOAD-v2/summary.json` |
| Experiment E retrieval (full) | `E-RETRIEVAL-full-20261130T015222Z`, started 2026-11-30T01:52:31Z, exit 0 at 2026-11-30T01:58:27Z; repo commit `a4d8d7177e47d49d75851a0a2dfaf011d97b935f`; 293 queries; modes graph-only, vector-only, rank-fusion (`rrf-v1`); labels `E-RELEVANCE-v1`; queries sha256 `bafa2358c86b9d6563aff43f61c5ebd705abb12ae728df51ee7266e31c818de8` | REAL-DATA LOCAL | `experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/run-meta.json`, `run-end.json` |
| Experiment E pilot | `E-RETRIEVAL-pilot-20261130T015034Z` (directory name only) | REAL-DATA LOCAL | `experiments/E/raw/E-RETRIEVAL-pilot-20261130T015034Z/` (tracked `SHA256SUMS`); content not read for this record |
| Earlier EMR / scaling session dirs | `exp-a-emr-ee492b089463-20261121T074315Z`, `exp-s2-scaling-ee492b089463-20261121T074204Z` (directory names only) | REAL-DATA EMR / AWS (status NOT VERIFIED here) | `experiments/exp-a-emr/runs/`, `experiments/exp-s2-scaling/runs/` |
| Phase 14 smoke deploy | environment dev, commit `e33dcc9d7520a8779685c62ecd9dfe2fa096912c`, smoke evidence windows 2020-2021 and 2022-2023 (2026-11-11T23:47:04Z and 23:50:01Z) | AWS-FIXTURE | `reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md` section 6 |

Evaluation freezes (each directory carries its own tracked `SHA256SUMS`, hashed in section 9): `experiments/eval/g1-v2` (G1, synthetic gold plus real-data label-free statistics), `g2-v3` (G2, v3 graph correctness), `g4-final` (G4, spike-based, FIXTURE), `g5-v3` (G5, EMR scale-out and SF-1..3), `g6-v2` (G6, factory metrics), `g7-v2` (superseded), `g7-v3` (G7, green gate, section 8). G3 (real-data retrieval) is the Experiment E run above. Dates of the individual freezes are NOT RECORDED in this record (not read from the result files).

## 6. Prompt versions (class: FIXTURE for the prompt files; live behaviour is AWS-FIXTURE, see section 7)

Runtime prompts, from `prompts/runtime/manifest.json` (`manifestVersion prompt-manifest-v1`; sha256 is over the LF text; the file hashes were recomputed by `git ls-files -z prompts | xargs -0 sha256sum` and match the manifest):

| Prompt id | Version (loaded) | System sha256 | User sha256 | Output schema (version, sha256) | promptSha256 (manifest) |
|---|---|---|---|---|---|
| query-planner | `query-planner-v5` | `07dc417eae1abded673498d4228f1dc2b080c56af3a04529c89856731df927d5` | `5069a8775e13314233956a6c3e3294bee7297994ddc729ca3ad3915e96b0f434` | `query-planner-output-v2`, `65804d9b5c22974385a0c516cfb36ea4c56e26b099bc40c882306b22f1a4992a` | `sha256:2f5624460352354e5505d5ba1bc92a4a09f30eed4a5dd26945546b17aa54c9f3` |
| answer-synthesis | `answer-synthesis-v6` | `c8864ee9128a78bbc76c295681fdcafe4cd9afcf3e40b2bd49fb7aed3656db6d` | `716d404d63a30e7ceda6a0d580538d06703d8c0ccb0570fa2aff22df5923da0c` | `answer-synthesis-output-v3`, `514eab8ac6fd88a9eaea08286fcf99384de9319d47c270bdefe1a7437715e0cd` | `sha256:772dfe89e3b5580af2c2ab2303ef7b2bb62eff90eac457dda29f4c68431294a0` |

Other prompt files on disk are history and are never loaded (per the manifest note): query-planner v1 to v4 and answer-synthesis v1 to v5, schemas `query-planner-output-v1`, `answer-synthesis-output-v1`, `answer-synthesis-output-v2`. `prompts/schemas/semantic-context-v1.schema.json` sha256 `c7b5e474e5aba1e3722d527e26b717b1a886a82f6a10e96624fb0a44354b5cfc`. Per-file hashes of all 29 files under `prompts/` are in the JSON twin (`artifact_checksums.prompts`).

Entity-resolution adjudication prompt (kept inside the module): `modules/entity-resolution/src/main/resources/scholarchain/entity-resolution/prompts/er-adjudicate-prompt-v1.txt`, version `er-adjudicate-prompt-v1` (stated in its first line), sha256 `3f72c3e9773aa5ecdd1d193ef8f6b8e54ffad9cb84ca116154ae41e5acb03f34`.

Which prompt versions ran in Phase 14: NOT RECORDED in the deployment report (it records the model, not prompt versions). The Phase 14 image was built at commit `e33dcc9d7520...`, before the current manifest; the prompt versions inside that image are NOT RECORDED here and may differ from the table above (the table describes the base commit).

## 7. Model versions

| Use | Model ID | Version | Evidence of what ran | Class | Source |
|---|---|---|---|---|---|
| Embeddings (vector load and retrieval, Phase 16 v2) | `amazon.titan-embed-text-v2:0` | `v2`, dimension 1024 | RAN: 9,862 embed calls (`summary.json`); the retrieval run metadata records the same model, version and dimension | REAL-DATA LOCAL (real AWS Bedrock calls from the laptop) | `experiments/E/raw/VECTOR-LOAD-v2/summary.json`; `experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/run-meta.json` |
| LLM planning and synthesis, Phase 14 deployed api | `us.amazon.nova-2-lite-v1:0` (cross-region inference profile) | version token: NOT RECORDED in the cited report (Phase 14 fixed the token so the model ID is not used as a version, D-17) | RAN: api returned ABSTAINED on the LLM path (known issue D-07; spike attempt 6 PLAN schemaValid 8/31, SYNTHESIZE 0/4) | AWS-FIXTURE | `reports/deployments/phase-14-smoke-deploy-dev-e33dcc9d7520.md` sections 6 and 9; `docs/service-limits.md` |
| LLM for G4 answers | `us.amazon.nova-2-lite-v1:0@spike-nova-v5-fix` (report schema `bedrock-spike-report-v3`, generated 2026-11-18T03:29:04Z, Region us-east-1) | spike label `spike-nova-v5-fix`; 15 of 28 questions run, 11 answered, 4 abstained | RAN once, recorded | FIXTURE | `experiments/eval/raw/g4_answers/spike-nova-v5-fix.json`; `docs/evaluation.md` line 416 |
| Entity-resolution LLM adjudication model | NOT RECORDED: no model ID found in the configuration or evidence read for this record | NOT RECORDED | NOT VERIFIED that adjudication ran against a live model on real data | n/a | prompt only, section 6 |
| Configured model keys | `models.embedding_model_id`, `embedding_model_version`, `embedding_dimension`, `embedding_distance_metric`, `synthesis_model_id` are `null` in the reference configuration; values come from the deployment environment | NOT APPLICABLE | the reference configuration deliberately holds no model IDs | n/a | `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml` (lines 80 to 84, 131) |

## 8. Test counts (class: FROZEN EVIDENCE, `sbt check` run by the human on 2026-11-29)

Source: `experiments/eval/g7-v3/results/g7_v3_results.json` (group G7, version `g7-v3`, work order P16-V2-X10, result GREEN).

| Measure | Value |
|---|---|
| Tests run | 5,904 |
| Succeeded | 5,904 |
| Failed | 0 |
| Canceled | 1 (summary block 2; not a failure) |
| Ignored / pending | 0 / 0 |
| Suites completed | 377 |
| Suites aborted | 0 |
| Total time | 4,073 s (01:07:53.0), completed Nov 29, 2026, 4:30:56 PM local (log mtime 2026-11-29T16:30:56-06:00) |
| Log | `.ops/sbt-check-p16cs6.log` (untracked, 955,749 bytes, 8,517 lines), sha256 `d8140cedad58866335a5d3d7e9a88810c61235a738de0d38f33e7d36bb0b2bd9` |
| `markTestRun` | line recorded; marker FRESH at freeze (`bash .claude/hooks/verify-tests-ran.sh --check`, exit 0, as recorded in the file) |
| Error or FAILED lines | none (empty list in the file) |

This is FROZEN EVIDENCE. It was NOT re-run in Phase 17 (no sbt run is allowed in this work order, and test-engineer was told not to start one). The human's own `sbt clean check` from a clean checkout of the release commit is PENDING: TODO(human). Until then this count describes the tree of 2026-11-29 and not the Phase 17 commit (Phase 17 changes only documentation and release records; nothing under `modules/` is modified in the working tree).

## 9. Artifact checksums (class: n/a)

Method: for every path below, the working-tree file hash from `sha256sum` equals the committed blob hash. This was established by `git ls-files --eol` (every one of 182 listed files is `i/lf w/lf`, so no line-ending conversion) and `git status --short` (no modification under those trees). The commands were `git ls-files -z <paths> | xargs -0 sha256sum`; the shell guard refused a `for` loop around `git show HEAD:<path> | sha256sum`, so the per-blob form was not used. Base commit `b4165c0c06384169ddda99bab0ea8c11c6cd9a06`.

| Artifact | sha256 |
|---|---|
| `build.sbt` | `146594f6c423bba4400d73b8363f086b01fe424186c7f705ec008ed83a9ad3e0` |
| `project/Versions.scala` | `c05fa893c3c0b6755d36411db4e593c3a652f4f4705a43639f5d19182ab90427` |
| `datasets/dataset-manifest.yaml` | `05565c36b11892cc51d1534afe7903004dfcb288678d26b548d3c8a347df7542` |
| `modules/core/src/main/resources/scholarchain/config/reference-v1.yaml` | `186bdecd383ba9ea8d78787d02cf269c86779535ecd0cdf0d083a629c322fc51` |
| ER adjudication prompt `er-adjudicate-prompt-v1.txt` | `3f72c3e9773aa5ecdd1d193ef8f6b8e54ffad9cb84ca116154ae41e5acb03f34` |
| Terraform lock files (tracked: `infra/terraform/bootstrap`, `environments/dev`, `environments/staging`, `modules/foundation`, each `.terraform.lock.hcl`) | all four identical: `92988d2e4bce3e8e0f707534f47c9a9df060ef4a1d362c8829ac2af05a0a0d1c` (equal to `lock_sha256` in the cleanup plan manifest) |
| `prompts/**` (29 files) | see the JSON twin `artifact_checksums.prompts`; `prompts/runtime/manifest.json` = `06f9ee69fe3ddd2e26cedae640d826c542c9c1c478bb621d3549c7cc181638f4` |
| `experiments/eval/g7-v3/results/g7_v3_results.json` | `ae970e9697a4739f0ec60ab9519d86e3e115241a0bb9bcc62252c65aa0b26eba` |

Evaluation and experiment `SHA256SUMS` files (sha256 of the SUMS file itself):

| File | sha256 |
|---|---|
| `experiments/eval/g1-v2/results/SHA256SUMS` | `18d67eee571c941398845b114573454cfc2559c997bc9e6f4830047d48ee87c6` |
| `experiments/eval/g2-v3/results/SHA256SUMS` | `ca7dd982cca7e387cf965fdd31d88e262fc8e7362b0dceaf2f71ed053973ab05` |
| `experiments/eval/g4-final/results/SHA256SUMS` | `fd8b32c8f60841013196a6054a70ba2a843df00d6d29471642319e3e90f8a06e` |
| `experiments/eval/g5-v3/results/SHA256SUMS` | `201609e6e55d228df7a7ef0c152986c2593b1538354f57fe7383a33aaab584ac` |
| `experiments/eval/g6-v2/results/SHA256SUMS` | `a73b97de1cbbc0db789734118a136c1c7151780e13611a0974d285eb728f2652` |
| `experiments/eval/g7-v2/results/SHA256SUMS` | `b418a01f415cb4e0640e4f201c87beb2d0787c916c8c88ce76bbaac2337d8a43` |
| `experiments/eval/g7-v3/results/SHA256SUMS` | `dd7297ddb01873a4a899be4ed9d43c1ea45f426ecdcd59e323d117e73130b4d2` |
| `experiments/eval/results/SHA256SUMS` | `24fce96244634bf7f005ed4b6570342ad0ba183f8acf8e2e125f7ae6910abf97` |
| `experiments/eval/raw/SHA256SUMS` | `f45c148b8c37b3ba7ffa0c4fed9d77533ecd5615c37104ccb6eaae0d570b8402` |
| `experiments/E/raw/VECTOR-LOAD-v2/SHA256SUMS` | `69f544d0964bed9e83bc6edc184f0b4e52c83f8d923ab66030741e2fb314ef14` |
| `experiments/E/raw/E-RETRIEVAL-full-20261130T015222Z/SHA256SUMS` | `8d7ade00d9a38c196ff9419ef666f4ecf0d1f155b69fd14c119dac86d223fedf` |
| `experiments/E/derived/E-RETRIEVAL-full-20261130T015222Z/SHA256SUMS` | `7106888c654830d490140c72958b69a4cbb93eafbd323081910261db20587603` |
| `experiments/E/derived/SPEND-v2/SHA256SUMS` | `9fd185ae22fabf24362c301d6c97a123452b84abd29bad250063554781012b53` |
| `experiments/exp-a-emr/runs/dev-c88028a22be4-20261123T052749Z/raw/SHA256SUMS` | `6eb10460a16232c451f9aea6925a2d06ec87a9c78ee5547fbeb6e5f7dcb885a3` |

Other tracked `SHA256SUMS` files (about 30 more under `experiments/**`, `datasets/samples/` and `modules/spark/src/test/resources/smoke-fixture/`) are not individually hashed here. Their content is verified by `bash scripts/verify-raw-evidence.sh` (the data-lineage document records a replay on 2026-11-29: `RESULT PASS`, 44 SUMS files, 1,211 files OK, 0 failed; that replay was not repeated for this record).

Job jars and images: NOT REBUILT in Phase 17. No artifact checksum exists for a Phase 17 jar or image: NOT APPLICABLE. The last built image digest is in section 2; jar checksums are NOT RECORDED (section 2).

## 10. Evidence class per section

| Section | Class |
|---|---|
| 1 Commit | n/a (repository state) |
| 2 Image digests | AWS-FIXTURE (Phase 14, synthetic fixture on live AWS) |
| 3 Plan checksums | AWS-FIXTURE (Phase 14 deploy plans); REAL-DATA EMR session (Phase 15 cleanup plan) |
| 4 Dataset snapshots | REAL-DATA (DBLP, OpenAlex, Crossref, ORCID); FIXTURE (synthetic samples) |
| 5 Run IDs | per row: REAL-DATA LOCAL (Hadoop local, ER, Spark, vector load, Experiment E), REAL-DATA EMR (Hadoop step only), AWS-FIXTURE (Phase 14) |
| 6 Prompt versions | FIXTURE (files); behaviour AWS-FIXTURE / FIXTURE |
| 7 Model versions | REAL-DATA LOCAL (embeddings), AWS-FIXTURE (Phase 14 Nova 2 Lite), FIXTURE (G4 spike) |
| 8 Test counts | FROZEN EVIDENCE (human `sbt check`, 2026-11-29) |
| 9 Artifact checksums | n/a (computed) |

## 11. Known gaps

1. No Phase 17 deployment. No image, jar or Terraform plan was produced for this release; section 2 images are the Phase 14 images.
2. Staging was never applied (no plan, no checksum, no deployment).
3. Release commit SHA and release tag are pending: TODO(human).
4. The human's `sbt clean check` from a clean checkout of the release commit is pending: TODO(human). Section 8 is frozen evidence.
5. The final cleanup inventory is pending. `scripts/cleanup.sh apply` and `empty-buckets` are human-only. The Phase 14 and Phase 15 stacks were torn down but the data tier (buckets, ECR repository with 4 images, KMS key, secrets, DynamoDB tables) was retained by design.
6. The services image has no logback configuration and sends DEBUG logs to CloudWatch (`docs/limitations.md` section 25). It MUST be fixed (by its owners, through the normal routing) before any redeploy.
7. The Phase 14 deployment verify is FAIL on `cloudwatch-alarms`, and the smoke `query-answered` and `claim-evidence` checks FAIL (Nova 2 Lite abstains). Accepted by the human for the smoke test only.
8. The Phase 15 EMR run FAILED at the ER step (15-INC-03). No real-data run of ER, Spark or the loaders exists on EMR or ECS; the real-data answer path on AWS is not evidenced.
9. Hadoop, ER and Spark jar checksums, the full apply-5 plan checksum, the loader image digest and the Phase 14 prompt versions are NOT RECORDED (sources do not hold them).
10. Phase 14 deploy evidence and cost figures come from human-collected files; this record made no live verification.

## 12. Commands run to build this record (all read-only; exit 0 unless noted)

- `git rev-parse HEAD`, `git rev-parse --abbrev-ref HEAD`, `git status --short`, `git ls-files ...`, `git log -1 --format='%H %cI' HEAD`, `git cat-file -t <sha>` (commits `e33dcc9d...`, `c88028a2...`, `a4d8d717...` all print `commit`)
- `git ls-files --eol prompts build.sbt project/Versions.scala datasets/dataset-manifest.yaml infra/terraform '*SHA256SUMS'` piped to `awk` and `uniq -c` (182 files `i/lf w/lf`)
- `git ls-files -z prompts | xargs -0 sha256sum`; `git ls-files -z <artifact paths> | xargs -0 sha256sum`; `sha256sum experiments/eval/results/SHA256SUMS experiments/eval/raw/SHA256SUMS`
- `grep`, `sed -n`, `cat` and one `python3` read of `g7_v3_results.json` and `spike-nova-v5-fix.json` (standard library, no network, no write). One later `python3` invocation (a loop over result files) was refused by the shell guard (rule `opaque-write-argument`) and one `for` loop was refused (rule `opaque-command-head`); neither ran.
- No AWS call, no terraform, no sbt, no docker, no script under `scripts/`, no git staging, commit or tag.
