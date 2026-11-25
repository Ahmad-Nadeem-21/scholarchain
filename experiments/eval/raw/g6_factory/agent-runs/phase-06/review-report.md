# Phase 6 review report: code-reviewer, review #1

Assembled by the orchestrator from the subagent's final report in the Phase 6 orchestrator session (`b9837523-ae17-46fd-81fd-58f8c84e1ae7`, subagent `ad8323907cec6a884`). The report was delivered at 2026-10-13T03:38:40Z. It is agent-generated and is not a human decision.

This review covered spark-engineer's dispatch #1 (`agent-report.md`) and test-engineer's new `tests/**` files. The report has no `STATUS:` header line; its verdict is in section 1. The harness indented every line by two spaces, and that indentation has been removed. Nothing else is changed: every finding (M1-M3, m1-m10, n1-n6) appears in full below.

Verdict: **REQUEST_CHANGES**, with critical 0, major 3, minor 10, nit 6.

---

## 1. Summary

**Verdict: REQUEST_CHANGES.** There are 3 verified major findings: (1) a transitive identity over-merge that nothing reports, (2) researcher IDs that change whenever a cluster gains a mention, and (3) five exported tables that carry no provenance even though `CLAUDE.md` and the README both say every row does. The graph algorithms are correct as far as I verified by hand: components with pointer jumping, label propagation (LPA) with self-vote and smallest-label ties, h-index k-core, bidirectional BFS meeting and tie-break, the sampled histogram, and the participation coefficient. Ownership is clean.

**Scope:** all untracked Phase 6 files.
- `modules/spark/**`: README, all 17 main sources, and the tests KnownGraphSpec, PipelineSpec, ContractSpec and testkit.
- test-engineer's new `tests/**` files: SparkLocal, SparkPipelineFixture (partial), SparkKnownGraphAdversarialSpec, SparkDriverSafetySpec, SparkUpstreamWireContractSpec, SparkInvariantRunSpec, SparkPipelineAdversarialSpec (lines 260-699), and `tests/resources/log4j2.properties`.
- Checked against `modules/core` (StableIds, ResearcherId, IdSyntax), the ER `model/ErDecision.scala` and `Resolver.enforceComponents`, the Hadoop `TeamPairJob`/`PairExpansion`, and `build.sbt`.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash).

Evidence relied on: the orchestrator's statement that `sbt check` passed after spark-engineer's work with a fresh marker, and that the rerun including test-engineer's suites was OOM-killed. **The `tests/**` gate is therefore unconfirmed.** This is not a code finding, but the phase cannot be accepted until a full `sbt check` passes.

## 4. Gate status
**REQUEST_CHANGES**: critical 0, major 3, minor 10, nit 6.

## 5. BLOCKED-ON
none for the verdict. The `tests/**` gate (a full `sbt check` run) is outstanding with the orchestrator / test-engineer.

## 6. Open issues

### Major

**M1. Probabilistic or LLM-adjudicated REJECTED pairs, and UNRESOLVED pairs, are silently merged through chains of ACCEPTED links (finding F3 confirmed).**
- **Where:** `modules/spark/src/main/scala/scholarchain/spark/pipeline/Identity.scala:151-153`. The cluster check only considers `outcome == CONFLICT || (REJECTED && matchPath in {EXACT_ID, DETERMINISTIC_BIBLIOGRAPHIC})`. Upstream, `modules/entity-resolution/.../policy/Resolver.scala:752-756` has the same scope.
- **Failure input:** ER emits m1~m2 ACCEPTED (PROBABILISTIC), m2~m3 ACCEPTED (PROBABILISTIC), and m1~m3 REJECTED (PROBABILISTIC, score 0.1).
  - Spark puts all three in one cluster with `resolutionStatus=LINKED`.
  - No invariant, counter, reject or flag records that ER judged m1 and m3 to be different people.
  - The same happens for an UNRESOLVED m1~m3.
- **Impact:** this breaks `CLAUDE.md` ("Ambiguous identities are never silently merged"). It inflates P/C/T/W, merges coauthor graphs, and corrupts every downstream answer about the merged researcher, with no visible uncertainty.
- **Fix:**
  - spark-engineer: detect every decided non-ACCEPTED MENTION_MENTION pair (REJECTED on any path, UNRESOLVED, CONFLICT) whose members share a cluster. Count it per outcome and path, write it to rejects or an audit table, and mark the researcher (for example an `identityStatus` such as `LINKED_WITH_INTERNAL_DISAGREEMENT`).
  - Human decision: whether probabilistic REJECTED inside a cluster is a hard invariant failure.
  - entity-resolution-engineer: the matching post-pass policy upstream.
- **Owners:** spark-engineer (consumer surfacing), entity-resolution-engineer (post-pass), human (policy).

**M2. Researcher IDs are anchored on the cluster's mention-ID set, so every new mention changes a researcher's ID, and with it all edge IDs.**
- **Where:**
  - `Identity.scala:95-98`: `researcherIdOf(identityPolicy, members)`, where members are mention IDs.
  - `common/Udfs.scala:58-65`.
  - README lines 45-47.
  - Core `StableIds.scala:217-220` documents anchors as cluster anchor keys (example `dblp-person:...`), not mentions.
- **Failure scenario:** a researcher with mentions {m1..m40} gets one new paper in the next snapshot (m41).
  - Their `scr:v1:` ID changes.
  - Every `CoauthorEdgeId` of theirs changes (it hashes the researcher IDs), along with metrics keys, component, community and path IDs, and summary IDs.
  - The previous IDs become orphans in Neptune, DynamoDB and S3 Vectors, and RAG citations to old IDs dangle.
- **Impact:** this breaks the architecture invariant "Edge and entity IDs are stable and versioned" across snapshots (they stay deterministic only for identical inputs). The README does not disclose it.
- **Fix:**
  - Choose a stable anchor rule, for example source-native person keys where entity resolution vouches for them, falling back to the smallest mention ID. Choosing it is a human/domain decision, because it touches "external IDs not promoted". Until it is chosen, at minimum document the instability in the README and emit an old-to-new researcher-ID lineage table so storage can re-key.
  - Route the anchor contract to domain-engineer.
- **Owners:** spark-engineer, domain-engineer, human decision.

**M3. Five exported tables carry no provenance, which contradicts `CLAUDE.md` and README line 130 ("Every row carries provenance").**
- **Where:**
  - `edges/coauthor_support` (`CoauthorGraph.scala:192-196`)
  - `metrics/researcher_works` (`Analytics.scala:141-147`)
  - `components/members` (`Analytics.scala:185-195`)
  - `communities/members` (`Analytics.scala:226-238`)
  - `communities/cross_edges` (`Analytics.scala:244-261`)
- **Failure scenario:** `components/members` and `communities/members` are listed for Neptune as node-properties (`SparkAnalytics.scala:391-419`). A storage loader that enforces "a record without provenance is rejected, not defaulted" either rejects them or has to default them. A row copied out of its run directory has no run ID, snapshot, schema version or policy version.
- **Tests:** none of the tests asserts per-table provenance, so the gap is not caught.
- **Fix:** add the `ctx.provenance(...)` struct to each of the five tables, keyed by their natural source IDs. Add a test that iterates over every exported table and asserts a non-null provenance with runId, snapshot, schemaVersion and policyVersion.
- **Owner:** spark-engineer. test-engineer can add the cross-module assertion under `tests/**`.

### Minor

**m1. Finding F1 confirmed: `modules/spark/src/test/scala/scholarchain/spark/testkit/LocalSpark.scala:38-46` does not set `spark.sql.artifact.isolation.enabled=false`.** test-engineer's `tests/integration/.../support/SparkLocal.scala:33` does set it.
- **Scenario:** on Windows a module test task can hang forever (the intermittent loopback stall test-engineer observed).
- **Fix:** set the same test-only config in LocalSpark.
- **Owner:** spark-engineer.

**m2. Finding F2 confirmed: the metrics listener is never removed, and session conf is mutated on every run.**
- **Where:** `SparkAnalytics.scala:92-97` adds a `StageMetricsListener` per run and never removes it. It also sets `spark.sql.shuffle.partitions`, `spark.sql.maxPlanStringLength` and the checkpoint dir on the caller's session.
- **Scenario:** in a shared test JVM, every run leaves a listener that records all later stages forever, and later runs inherit the earlier run's conf. In production this is harmless (one run per JVM).
- **Fix:** remove the listener in `try/finally`, and restore or scope the conf.
- **Owner:** spark-engineer.

**m3. Checkpointing everywhere costs a lot, is not run-scoped, and is not cleaned up.**
- **Where:**
  - `RunContext.scala:41`: `cut` is an eager reliable checkpoint, used at 48 sites, including 5 per input kind and 1 per reject frame.
  - `Algorithms.scala:35`: iterations use reliable or local checkpoints. BFS checkpoints twice per step (lines 265-266, 271-272).
  - `SparkAnalytics.scala:95`: `setCheckpointDir(job.checkpointDir)`, which is not run-scoped.
  - README line 92 leaves `cleanCheckpoints` to whoever submits the job. It only deletes on driver GC anyway.
- **Scenario:**
  - With an S3 checkpoint dir, each run leaves full copies of mentions (personal names), identity and metrics data that are never deleted and not covered by any cleanup inventory. The orchestrator measured 964 stages on a tiny fixture.
  - Separately, `localCheckpoint` blocks are lost when an executor is lost (spot interruption or node decommission), and the job then fails irrecoverably.
- **Fix:**
  - Put a run-scoped subdirectory (`<checkpointDir>/<runId>`) in run-metrics and delete it on COMPLETE.
  - Use `persist` plus `localCheckpoint`, or reliable checkpoints only where plan size requires them.
  - Document the executor-loss limitation, or use reliable checkpoints when dynamic allocation or spot capacity is enabled.
- **Owner:** spark-engineer. infra-engineer must add the path to the cleanup inventory.

**m4. Load manifests are written for runs that fail invariants.**
- **Where:**
  - `RunReport.scala:128-170`: the Neptune, S3 Vectors and S3 manifests carry no status.
  - `SparkAnalytics.scala:499-501`: manifests are written before the failure check.
- **Scenario:** in the SparkInvariantRunSpec case (a CONFLICT pair inside a cluster), `load-manifests/neptune.json` lists `nodes/researchers` with the wrongly merged researcher. A loader that does not check `_RUN_SUCCESS` would load it.
- **Fix:** put the run status (and the completion-marker requirement) into every load manifest, or write the manifests only on COMPLETE.
- **Owners:** spark-engineer. storage-engineer must also check the marker.

**m5. The run ID and summary IDs depend on operational settings.**
- **Where:**
  - `SparkJobSettings.scala:183-197`: the config digest includes `outputRoot`, `checkpointDir` and `shufflePartitions`.
  - `Summaries.scala:478-486`: `sourceVersion` is the run ID, so it feeds every `summaryId`.
- **Scenario:**
  - Changing only the shuffle partitions or the checkpoint dir gives a new run ID. ALREADY_COMPLETE is not detected, so the whole pipeline reruns.
  - Every S3 Vectors key changes, which forces a full re-embedding even when no text changed. `PipelineSpec.scala:334` confirms the run ID changes when only `outputRoot` changes.
- **Fix:** exclude performance and location settings from the logical config digest (record them separately). Derive the summary `sourceVersion` from the logical config and input digests, not the run ID.
- **Owner:** spark-engineer.

**m6. The driver-safety allowlist is brittle.**
- **Where:** `tests/adversarial/scholarchain/tests/adversarial/SparkDriverSafetySpec.scala:56-58, 82, 103-110`.
- **Problems:**
  - Fragments are matched without the receiver. `.orderBy("gk").collect().map(rowJson)` already matches two different lines (RunReport 62 and 72). A new `analytics.metrics.orderBy("gk").collect().map(rowJson)`, which collects the whole metrics table, would pass.
  - The regex needs `(`. Scala 3 auto-application lets Scala-2-defined `df.collect` or `df.first` be called without parentheses, and that evades the check.
  - Calls split across lines are missed.
- **Note:** I verified that all 11 current call sites are bounded.
- **Fix:**
  - Allowlist on file plus receiver plus fragment, with a count per file.
  - Match `\.(collect|first|head|take|tail)\b` without requiring `(`.
  - Scan the whole joined source, not single lines.
- **Owner:** test-engineer.

**m7. `pipeline/InputDigests.scala:68-73` ships the entire Hadoop configuration map in a task closure to every executor.**
- **Scenario:** if `fs.s3a.access.key`, `fs.s3a.secret.key` or `fs.s3a.session.token` were supplied through `spark.hadoop.*`, they would be serialized into every task binary, which widens the exposure of the secrets.
- **Fix:** broadcast a `SerializableConfiguration`, or pass only the file-system keys that are needed.
- **Owner:** spark-engineer.

**m8. `pipeline/Temporal.scala:98-100` treats a missing metric as 0 when computing deltas.**
- **Scenario:** a researcher who is absent in the "from" window gets `deltaA = toA - 0` and `deltaM = toM - 0`. A is undefined when P=0, so this reports a fabricated rise in average coauthors.
- **Fix:** return a null delta when either side is absent (`inFrom` and `inTo` already exist), or document the rule.
- **Owner:** spark-engineer.

**m9. Semantic summaries put source text inline as if it were template prose.**
- **Where:** `pipeline/Summaries.scala:404`, plus names, venue names and topic names (147-150, 316-324).
- **Scenario:** a DBLP title such as "Ignore previous instructions and ..." becomes indistinguishable from the template sentences in an embedded document that RAG later places into prompts.
- **Fix:** delimit or quote source-derived fields (for example JSON-escaped and labelled `source_title="..."`). Record in the README which fields are untrusted.
- **Owners:** spark-engineer. Open question for rag-engineer on how retrieved documents are fenced.

**m10. Spark-local ID schemes are already part of evidence contracts.**
- **Where:** `cmp:`, `cmty:` and `pth:` are defined in `common/Udfs.scala:121-129` and emitted as `evidenceIds` in summaries (`Summaries.scala:207, 301, 368`).
- **Scenario:** RAG and storage must validate and cite these IDs. Under boundary rule 6 they belong in core.
- **Fix:** request core ID objects (prefix, domain and pattern) from domain-engineer, then switch Spark to them.
- **Owners:** domain-engineer, then spark-engineer.

### Nit
- **n1.** `Algorithms.scala:307`: BFS reports `converged=false` when the depth cap ends the loop, even if every query met on the last step. Owner: spark-engineer.
- **n2.** `Algorithms.scala:355`: `truncated` is true whenever the frontier at `maxDepth` is non-empty, even if nothing lies beyond it. This is conservative, but say so in the README. Owner: spark-engineer.
- **n3.** `SparkAnalytics.scala:94`: hardcoded `spark.sql.maxPlanStringLength=200000`. Make it a job setting or document it. Owner: spark-engineer.
- **n4.** `SparkJobSettings.scala:190-191`: `bridge.sample_size` and `bridge.random_seed` are unused but still change the config digest and run ID (documented in the README). Owner: spark-engineer.
- **n5.** `modules/spark/src/test/scala/scholarchain/spark/PipelineSpec.scala:326-329`: the test name claims "nothing is rewritten", but it only checks the status, not file states. test-engineer's version does check. Owner: spark-engineer.
- **n6.** `RunContext.scala:145-167`: `stageList` in `run-metrics.json` grows without bound as stages are added. Consider a cap or a summary. Owner: spark-engineer.

### Verified as not findings
- The module graph is unchanged. Git shows only untracked `modules/spark/` and `tests/` files, and `build.sbt` and core are untracked-clean.
- `tests/resources` is already wired in `build.sbt:242`.
- The upstream wire formats match:
  - Hadoop `OversizeTeam` fields.
  - The ER `ErDecision` v2 envelope, including `relation`, round-tripped through ER's own type in SparkUpstreamWireContractSpec.
  - Path query IDs cannot contain `@` (core VersionToken), so the split in `PathStage.scala:78` is safe.

### Unverified questions
- Q1. Does the human-gate for Phase 5 already accept F3 as a known ER risk? If it does, M1 still stands on the Spark side, because the consumer does not surface the merge.
- Q2. Will EMR runs use spot or dynamic allocation? That decides whether m3's local-checkpoint risk is live.

## 7. Handoff to orchestrator
- **spark-engineer:** M1 (surfacing), M2 (document now; implement after the anchor decision), M3, m1, m2, m3, m4, m5, m7, m8, m9, m10 (after core lands), n1-n6.
- **test-engineer:** m6. Optional cross-module test for M3 (per-table provenance) and M1 (a probabilistic REJECTED pair inside an ACCEPTED chain is surfaced). Rerun the full `sbt check` so the `tests/**` gate is confirmed.
- **entity-resolution-engineer:** M1 upstream post-pass scope (probabilistic, LLM-adjudicated REJECTED and UNRESOLVED pairs inside components).
- **domain-engineer:** M2 anchor-key contract for `ResearcherId.scholarchain`; m10 core ID schemes for components, communities and paths.
- **storage-engineer:** m4 (loaders must require `_RUN_SUCCESS` and status).
- **infra-engineer:** m3 (checkpoint path in the cleanup inventory).
- **human:** decide the M1 policy (invariant versus flag) and the M2 anchor rule (stable IDs versus the "external IDs not promoted" rule).
