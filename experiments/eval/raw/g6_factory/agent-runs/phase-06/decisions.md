# Phase 6 decisions log

Assembled by the orchestrator. Each entry quotes or closely restates the human's own message in the Phase 6 orchestrator session. This file records decisions; it is not a ratification statement and does not replace `human-gate.md`, which only the human writes.

## D-01 (2026-10-14): `summaryId` keying and the S3 Vectors loader contract. BINDING.

**Context.** In repair-04 (review-report.md m5), spark-engineer dropped `codeVersion` and `attempt` from the Spark config digest (`modules/spark/src/main/scala/scholarchain/spark/config/SparkJobSettings.scala:233-237`).

`summaryId` is the S3 Vectors key (`RunReport.scala:174`). It is built as:
- `summaryId = ChunkId(entityId, sourceVersion, documentType, textHash)` (`Summaries.scala:500-505`, `Udfs.scala:98-103`);
- `sourceVersion = InputDigests.summarySourceVersion(cfg.digest, inputs)` (`SparkAnalytics.scala:122`, `InputDigests.scala:117-119`).

So `summaryId` depends on the config digest and input content, not on the run ID. A code change that alters only metadata (`evidenceIds`, `metricVersion`, `sourceVersion`) keeps the same key.

The orchestrator listed every consumer of the config digest. The run ID, output directory, ALREADY_COMPLETE check and checkpoint directory all key on the run ID. Only the summary source version and `summaryId` key on the config digest. The human chose option 1 of three, and made it binding.

**Decision (human, verbatim in substance):**

1. `summaryId` identifies the summary TEXT, for embedding dedup only. It is intentionally independent of `codeVersion`, `attempt` and metadata.
2. **Loader contract:** for an existing `summaryId`, skip re-embedding but ALWAYS overwrite metadata (`sourceVersion`, `evidenceIds`, `metricVersion`, etc.). Never "skip if key exists".
3. **The loader must delete** vector keys that are present in the store but absent from the current run's load manifest. These are stale keys left behind when text changes.
4. **The embedding model and version** the loader uses must be part of its skip decision, so a model change forces a re-embed.
5. No Spark change for this. spark-engineer is not sent back.

**REQUIRED tests for storage-engineer.** These go into its hand-off and must appear in its Phase 7 work order:
- (a) A metadata-only change on an existing key: the metadata is updated, and there is no embedding call.
- (b) A text change: the new key is embedded, and the old key is deleted.

Rules 3 and 4 above are also part of the loader contract storage-engineer must implement and test.

**Where else this must land:** storage-engineer's own contract docs under `modules/storage/**` and any project documentation under `docs/**` (documentation-engineer) are written by their owners when that work is dispatched. The orchestrator does not write them.

## D-02 (2026-10-15): narrowed `summaryId` key and the full storage hand-off. BINDING. Supersedes D-01's keying premise.

**Context.** `review-report-04.md` MIN-2 and MIN-3.

**Correction of D-01's premise:**
- D-01's context paragraph (left unchanged as the historical record) says that a change to `metricVersion` or `sourceVersion` keeps the same key. That is wrong.
- `sourceVersion` is itself an input to `summaryId`, and it digests every input file's content.
- `metricVersion` is part of the logical config digest.
- So any snapshot that changes an input file re-keys every summary.
- The error was the orchestrator's.

**Decision (human, verbatim in substance):**

1. **Key:** `summaryId = ChunkId(entityId, documentType, textHash, summaryFormatVersion)`. Remove `sourceVersion`, and anything derived from the config digest, from the key.
2. **Metadata:** `sourceVersion`, `metricVersion` and `evidenceIds` become metadata, ALWAYS overwritten on load.
3. **`summaryFormatVersion`** is a constant. It is bumped only when summary text generation or format changes in a way that should force re-embedding.
4. **Storage hand-off: REQUIRED tests (a)-(e)** for storage-engineer's loader:
   - (a) A metadata-only change: the metadata is updated, with no embedding call.
   - (b) A text change: the new key is embedded, and the old key goes into the deletion plan.
   - (c) An embedding model or version change: re-embed.
   - (d) No deletes unless the manifest is COMPLETE with its completion marker.
   - (e) An unchanged rerun: zero embeds and zero deletes.
5. **Escalation rule 2:** the loader never deletes directly. It produces a deletion plan with before and after inventories, and a human approves it before it executes.
6. D-01 rules 2-4 stay in force (always overwrite metadata and never "skip if key exists"; stale keys are removed, now through the approved deletion plan; the embedding model and version are part of the skip decision).
7. **Where it must be recorded:** `human-gate.md` (written by the human) AND the Phase 7 work order (written by the human). The orchestrator cannot write either file. It gave the human draft text in the session, and it records the decision here.

**Implementation routing:**
- spark-engineer implements the key change (repair-09).
- If the core `ChunkId` contract cannot express this key without a core change, it goes to domain-engineer.
- test-engineer updates fixtures.

## D-03 (2026-10-15): `metricVersion` re-keying, residual-risk acceptance, and further storage hand-off requirements. BINDING. Amends D-02; D-02 stays unchanged.

**Context.** `review-report-05.md`: MIN-A, MAJ-1 residual risk, NIT-A, and unverified questions 1-2.

**Decision (human, verbatim in substance):**

1. **`metricVersion` re-keying is accepted.**
   - `metricVersion` is metadata for paper, topic and path summaries.
   - For researcher-profile and community summaries, a `metricVersion` bump changes their TEXT, because core `CommunityId` includes `metricVersion` and community IDs appear in that text. So it re-keys them.
   - Expected effect of each `metricVersion` bump: one large re-embed of all researcher-profile and community summaries in every window, plus a correspondingly large deletion plan for human approval.
   - This goes into the Phase 7 (and Phase 8) cost and deletion-scale expectations. D-02 item 2 should be read with this caveat.
2. **MAJ-1 residual risk is accepted, with NIT-A.** An already-pinned driver-safety exclusion whose receiver changes meaning while keeping the identical (file, receiver, chain, count) still passes. This is accepted, provided the spec documents that reviewers must re-check the pinned entries whenever a pinned file changes.
3. **Storage hand-off additions** (in addition to D-02 tests (a)-(e) and the deletion-plan gate):
   - The loader **overwrites `runId` and `snapshot` provenance metadata** on every load, so a reused vector carries the provenance of the latest load.
   - **Hard requirement: one vector index per environment and scope.** Bounded and full runs must never share an index. The loader **refuses to run** against an index whose recorded scope does not match the run's scope.
4. **Where it must be recorded:** `human-gate.md` and the Phase 7 work order, both written by the human from orchestrator-drafted text.

## D-04 (2026-10-15): s3vectors manifest provenance and run scope; correction of D-03's reason. BINDING. Amends D-03; D-02 and D-03 stay unchanged.

**Context.** `review-report-06.md`: m1, m2 and n3.

**Decision (human, verbatim in substance):**

1. **m1, provenance in the manifest.**
   - The s3vectors load manifest must declare **`runId`, `snapshotId` and `sourceVersion` as overwritten metadata**, so the loader rewrites them on every load.
   - The manifest must also carry a **top-level `snapshotId`**.
2. **m2, run scope.**
   - Spark emits **`runScope`** (`bounded` or `full`) in the s3vectors manifest. Its value comes from a **new config field**, which domain-engineer defines in core config and spark-engineer emits.
   - **Environment** comes from the loader's own deployment config, not from Spark.
   - The vector index records the pair **(runScope, environment)** when it is created. The loader **refuses any run whose pair does not match** the index's recorded pair.
3. **n3, correction of D-03 item 1's reason.**
   - Community summaries re-key on a `metricVersion` bump because the community ID is **both their `entityId` and in their text**. Both are inputs to `summaryId`.
   - Researcher-profile summaries re-key because community IDs appear in their text.
   - The cost and deletion expectation in D-03 is unchanged.
4. **Sequencing.** Implementing m1 and m2 is the **FIRST Phase 7 item, before any loader code**:
   1. domain-engineer adds the `runScope` config field;
   2. spark-engineer emits `runScope` and `snapshotId` and declares the overwritten metadata in the s3vectors manifest, with tests;
   3. storage-engineer then builds the loader against that contract.

**Orchestrator trace for `review-report-06.md` unverified question 3** (read-only, 2026-10-15). The paper and topic summary templates do NOT depend on `metricVersion`. So no correction to D-04 is needed.
- `metricVersion` reaches summaries only as the metadata argument to `keyed` (`modules/spark/src/main/scala/scholarchain/spark/pipeline/Summaries.scala:569-574`).
- **Paper** text is built at `Summaries.scala:484-503` from:
  - `canonicalWorkId`, `title`, `year` and `venueName` (from `identity.canonicalWorks`, `:135`);
  - author display names and researcher IDs (`identity.authorship`, `identity.workMap` and `identity.researchers`, `:134`, `:463-477`);
  - topic names (the `topics` input, `:136`, `:478-483`);
  - `memberWorkIds`.
- **Topic** text is built at `Summaries.scala:542-562` from:
  - the topic name and ID;
  - the canonical-work count;
  - the top-k researchers by work count (names and researcher IDs, `:512-541`), where k is `ctx.cfg.job.summaryTopK` (`:133`).
- Neither template reads `analytics` (metrics, components or communities) or any `metricVersion`-derived value. Researcher IDs depend on the identity policy and the anchors, not on `metricVersion`.
- Side note, not a correction: topic text DOES depend on `summaryTopK`. A change to that setting re-keys topic summaries through their text, just as D-03 describes for `metricVersion` and profile and community summaries.

## Backlog for Phase 7

- **NIT-3 (`review-report-04.md`):** add caps on configuration size. That means a maximum for `pathQueries` (spark-engineer, `SparkJobSettings.scala:155-162`), a maximum window count (domain-engineer, core `Config.scala:308-322`), and an input file-count bound, so that the driver-collection allowlist bounds are hard bounds. No repair in Phase 6 (human decision, 2026-10-15).
- **Shared core `MatchPath` type** (spark-engineer recommendation in repair-06; MIN-4 in `review-report-04.md` is the stop-gap contract test): domain-engineer. This one is a recommendation; the human has not decided it.
- **`modules/spark/artifacts/` and the empty `modules/spark/modules/` directories** (repair-06 report): gitignore or redirect them (build-engineer, or spark-engineer in `LocalSpark`), and remove the orphan directory if the human decides to. This one is a recommendation; the human has not decided it.
- **Added 2026-10-15 by human decision (`review-report-06.md`):**
  - **n1:** the Dataset case of the Anchors `map { … }.reduce` shape in `SparkDriverSafetySpec`, or a corrected comment (test-engineer).
  - **n2:** move the pinned-files check into its own NIT-A test, optionally derived from the spec's own doc text (test-engineer).
  - **n4:** a separate reviewed non-action list, or a mechanical rule for allowlist entries marked "not an action:" (test-engineer).
  - **`SparkContext.runApproximateJob`:** add it to the Forbidden list (test-engineer).
  - **The accepted import gap:** package-rooted or uppercase value imports, such as `import Holder.df.*`, are not flagged. This stays accepted for now and is revisited in Phase 7 (test-engineer).
- **First Phase 7 item, not a backlog item:** D-04 m1 and m2 (domain-engineer, then spark-engineer), before any loader code.
