# Review report 03: code-reviewer, Phase 15 change set 2 (one pass, read-only)

The orchestrator archived this review from the subagent hand-back (lightly condensed; every finding kept). The reviewer had no git/GitHub tools and ran no commands.

Verdict: **REQUEST_CHANGES**. Critical 0, major 1, minor 8, nit 2.

## Blocking
**M1 (major): the S1 stop rule (D-03 item 9) is not wired into the experiment A run.** `experiments/exp-a-pipeline/exp-a-pipeline.manifest:31` (pipeline step without `--phase`), :32 (`step=smoke` follows directly); `scripts/run-experiment.sh:390-393` (pipeline step without --phase gets `--phase all`); `infra/terraform/modules/pipeline/main.tf:394-404` (phase all -> AfterEmrPhase -> ReadRunPointer -> loaders). Scenario: the manifest as drafted runs H, S and the full graph load in one execution; the USD 3.00 rule is enforced only in `start-loaders` (`run-bounded-pipeline.sh:1107-1130`). Adding `--phase emr` alone breaks the following smoke step. Design record `experiments/A/manifest.yaml:156` still says "Mechanism TBD-infra-a1". Fix: experiment-engineer splits A into an `--phase emr` manifest, a human `start-loaders` step recording the measured EMR cost, then a smoke manifest/step; update the design record. infra-engineer: run-experiment.sh requires `--phase` on every pipeline step (or defaults to emr) and refuses a manifest whose `phase emr` pipeline step is followed by a smoke step.

## Non-blocking
- m1 (infra): input phase not checked against the bundle's phase; an unrecognised phase runs everything (`run-bounded-pipeline.sh:697-699` checks only runId, sizes, loaders; `pipeline/main.tf:327-337` sends any non-"loaders" phase to CreateClusterH, :394-404 any non-"emr" phase to the loaders). Fix: require `"phase": "<PHASE_ARG>"` after substitution; explicit StringEquals "all" and absent branches, else Fail.
- m2 (infra): `run-bounded-pipeline.sh:1214-1218` overwrites `loaders-input-$LOADERS_ATTEMPT.json` before start-execution; reusing an attempt loses earlier evidence. Fix: refuse when the file or loaders-evidence-N.env exists.
- m3 (storage, provenance): `EmbedderMain.scala:245,254` records role `scholarchain-<env>-<scope>-embedding-worker-task`; the task runs as `${name_prefix}-embedder-task` (`modules/iam/main.tf:403`, `stack/main.tf:294`). Fix: suffix `-embedder-task` + pin test.
- m4 (infra): `pipeline/main.tf:339-347, 368-376` a createCluster.sync timeout goes to FailPipeline without a ClusterId (nothing terminates it); TerminateClusterH/S failures (:357-365, :384-392) go straight to Fail without retry; mitigated by idle auto-termination and the cleanup gate (`cleanup.sh:436-477`); header comment :18-21 overstates. Fix: Retry on terminate tasks; correct the comment.
- m5 (experiment): `exp-a-pipeline.manifest:31` lacks `--param GRAPH_WINDOWS` (template `pipeline-input-template.json:72` uses it; prepare fails closed); missing from the TBD list (:9-15).
- m6 (storage): `S3VectorsRunLoader.classify` (`S3VectorsRunLoader.scala:795-832`) duplicates `VectorDecision.of` and already differs (VectorDecision re-embeds on a wrong stored dimension). Fix: batch loader calls VectorDecision.of.
- m7 (infra, IAM scope): `modules/emr/main.tf:394-399` `s3:ListBucketMultipartUploads` on the whole curated and artifact buckets without a prefix condition. Fix: `s3:prefix` condition if supported (UNVERIFIED) or record why not.
- m8 (infra): `collect-scaling-evidence.sh:158-169` deletes `.err`; keep the first line of each failure in index.tsv.
- n1 (infra): `modules/iam/main.tf:404` role description says "write embedding results under the run prefix"; no S3 write granted.
- n2 (infra): `stack/outputs.tf:139` reads `local.worker_environment` for the embedder (correct today via `stack/main.tf:295`; a future divergence would not be caught).

## Unverified questions
1. Committed prompt files edited in place? — Orchestrator answered read-only: `git diff --stat 6035903 -- prompts/` shows only `prompts/runtime/manifest.json` changed (11+/11-); query-planner-v5 and answer-synthesis-v6 files are new untracked files; no committed prompt edited in place. Hash match still to be confirmed by rag-engineer.
2. RetrievalFlow refactor equivalence (`QueryPipeline.scala:449-491`, `RetrievalFlow.run(..., Scope.Both)`; non-infrastructure RetrievalError continues with a None graph report) — needs the diff (rag).
3. `hasOpenStartCue` (`PlannerOutput.scala:300-310`) accepts phrasings like "since 2015, ending 2019" where 2015-9999 resolves to the latest served end — acceptable? (rag).
4. Gate 2 evidence for test-t8/t9, EvaluationRouteContractSpec pins, embedder_scaling tftests.
5. integration-contract.md and limitations.md claims not checked line by line; dataset nested-enrichment filter not reviewed in depth.

## Human-only notes
USD 11.32 spent + ~1.50 idle + S1 cap 5.50 = ~18.3, so S2 would start past the USD 18 pause point. S1 5.50 + S2 5 = 10.50 > Phase 15 cap USD 9.

## Security changes the human must approve (escalation rule 3)
1. Embedder task role `<prefix>-embedder-task` (`iam/main.tf:350-413`, 5 statements: queue consume on the main queue; s3vectors GetIndex, PutVectors, GetVectors, ListTagsForResource on the five index ARNs; s3:GetObject on the summaries prefix; bedrock:InvokeModel on the embedding model; kms:Decrypt and kms:GenerateDataKey without a ViaService condition); added to the deploy role's PassRole (:769).
2. EMR role/profile `<prefix>-emr-ec2-spark` (`emr/main.tf:381-425`) with multipart grants; added to the EMR service role's PassRole (:189-201) and Step Functions `PassEmrRoles` (`pipeline/main.tf:627-637`).
3. Step Functions run-pointer read (`pipeline/main.tf:641-659`; D-03 1a).
4. ops-read kms:Decrypt restricted by tag and ViaService s3 (`bootstrap/main.tf:738-744`; D-03 1d).
5. tf-cleanup logs:Delete* on `/aws/ecs/containerinsights/<prefix>-*` (`bootstrap/main.tf:157-160, 1741-1746`).
6. New authenticated route POST /v1/evaluation/retrieval (permission query, off by default, api only via `services_evaluation_enabled`, `stack/main.tf:73`; plan.sh `--set-var` exact strings only, `plan.sh:171-177`).
7. Enqueue task under the existing vector-loader role (SendMessage).

## Verified as correct
Two-cluster path (MaxConcurrency 1 and ToleratedFailureCount 0 per Map; Map failures terminate that cluster; idle auto-termination on both; 8.x-only pieces on S; guarded run-pointer parse); start-loaders (bundle checksum, phase=emr, SUCCEEDED evidence with the same bundle, clean tree, HEAD = bundle commit, full scope refused above USD 3.00); enqueue without --execute makes no AWS call; parameter validation (blocking defaults, GRAPH_WINDOWS vs served windows, Hadoop output compression off, er-step.sh args and heap 4g-10g); cleanup gate fails closed in both modes for both clusters; plan.sh --set-var exact strings only; collect-scaling-evidence.sh read-only and bounded (<= 500 samples, >= 15 s, refuses staging, never overwrites); run-experiment.sh step allowlists; no human-only step invoked; embedder (never deletes poison/transient, ack after put or verified Unchanged, SIGTERM handling, lease renewal at half visibility, malformed bodies never deleted, startup queue check against Terraform-derived flags, text source restricted to the summaries prefix); evaluation route (auth before body parse, not registered when off, k checked without clamping, no question field, fixed error texts, read ports only, 400/502/503/504 mapping); open-window resolution (Y-9999 only with year and open-start cue in the question; end year from served windows in code); ServicesLogRedactionSpec (per-request-ID filtering, missing line still fails, leak check scans all text, foreign-line regression test); docs/agents.md A-3 (ratified, effective after restart, USD 18 / USD 22, stricter pre-restart figures, no floor/tool/ownership change; size tests `boundary.tftest.hcl:44-50, 1059, 1266`).
