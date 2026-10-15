# Phase 6 human gate

Ratified by Ahmad (project architect).

## Verdict

**ACCEPTED.** Phase 6 (coauthorship graph and Spark analytics) is ratified as complete, with the decisions, remaining risks and carried-forward items below recorded explicitly.

## Basis for acceptance

- Final `sbt check` (orchestrator, 2026-10-15): EXIT=0, `[success] Total time: 1544 s`. core 264, entityResolution 145 (1 canceled: the known Windows symlink test), hadoop 135, sparkAnalytics 62, crossModuleTests 328 — 934 passed, 0 failed, 1 canceled. `markTestRun: all checks passed`; marker FRESH.
- Code review: REQUEST_CHANGES (review-report.md) → APPROVE on core repair-01 (review-report-02.md) → APPROVE on repair-02/03 (review-report-03.md) → REQUEST_CHANGES on the Spark adoption (review-report-04.md) → APPROVE (review-report-05.md, review-report-06.md).
- Bounded EMR Spark run: NOT performed (requires infra-engineer's `scripts/run-bounded-pipeline.sh`, which does not exist, plus my approval). All Spark evidence is from local-mode fixture runs.

## Decisions made during this phase

1. **M1 identity disagreements (review-report.md):** flag and audit — keep the merge, mark `LINKED_WITH_INTERNAL_DISAGREEMENT`, count it, write `identity/internal_disagreements`; the run completes. CONFLICT and rule-path REJECTED stay invariant failures.
2. **M2 researcher-ID anchor (review-report.md):** anchor on a source-native person key (dblp-person > openalex-author > s2-author), fall back to the smallest mention ID; `scr:v2`. Relaxes "external IDs not promoted" for anchoring only.
3. **`scr:v2` schema (review-report-02.md m1):** no record-schema bump; the ID is self-describing; history note in `SchemaVersions.scala`.
4. **Graph-ID enforcement (review-report-02.md m2):** enforce `cmp:`/`cmty:` syntax; `researcher-metrics-v2` current; `researcher-metrics-v1` stays readable (superseded).
5. **Prefix reuse (review-report-02.md n1):** core `cmp:v1:`/`cmty:v1:`/`pth:v1:` reuse Spark's old prefixes with different formulas — accepted; no Spark output had been persisted.
6. **summaryId and the vector loader:** decisions.md D-01 (superseded premise), D-02, D-03, D-04 — binding. Summary below.
7. **Driver-safety guard residual risk (D-03 item 2):** a pinned exclusion whose receiver changes meaning while keeping identical file/receiver/chain/count still passes; accepted; reviewers re-check pinned entries when a pinned file changes (documented in `SparkDriverSafetySpec`).
8. **Accepted scan gaps:** package-rooted/uppercase value imports (e.g. `import Holder.df.*`) not flagged; single-value RDD actions whose element is a collection not forbidden beyond reduce/fold/aggregate/treeAggregate/treeReduce. In the Phase 7 backlog.

### Binding vector-store decisions carried into Phase 7 (decisions.md D-02–D-04)

- `summaryId = ChunkId.of(entityId, summaryFormatVersion, documentType, None, textHash)`, `summaryFormatVersion = "spark-summary-format-v1"`, bumped only when summary text/format changes should force re-embedding. `sourceVersion`, `metricVersion`, `evidenceIds` are metadata, always overwritten on load.
- A `metricVersion` bump re-keys all researcher-profile summaries (community IDs in their text) and all community summaries (the community ID is both their entityId and in their text): expect one large re-embed and a large deletion plan per bump. Paper, topic and path summaries are unaffected by `metricVersion` (paper/topic traced 2026-10-15); topic text does depend on `summaryTopK`.
- Loader: never "skip if key exists" — for an existing key skip re-embedding but always overwrite metadata, including `runId`, `snapshotId`, `sourceVersion`; embedding model/version is part of the skip decision; never deletes directly — emits a deletion plan with before/after inventories that I approve (escalation rule 2); loads only manifests that are COMPLETE, loadable and carry `_RUN_SUCCESS`.
- Scope: Spark emits `runScope` (`bounded` | `full`) from a new config field; environment comes from the loader's deployment config; each index records (runScope, environment) at creation; the loader refuses any mismatch. Bounded and full runs never share an index.
- Required storage tests: (a) metadata-only change → update, no embed; (b) text change → new key embedded, old key in the deletion plan; (c) embedding model/version change → re-embed; (d) no deletes unless the manifest is COMPLETE with its marker; (e) unchanged rerun → zero embeds, zero deletes; (f) `runId`/`snapshotId`/`sourceVersion` overwritten on load; (g) loader refuses a (runScope, environment) mismatch.
- **First Phase 7 item, before any loader code:** domain-engineer adds the `runScope` config field; spark-engineer emits `runScope` and top-level `snapshotId` and declares the overwritten metadata in the s3vectors manifest, with tests.

## Manual changes

None to code, data or agent outputs. Process notes (disclosed):
- The original domain-engineer repair-01 session crashed before reporting; its changes were later reported read-only (repair-report-02.md) and reviewed (review-report-02.md).
- domain-engineer used `python` through Bash once to edit `SchemaVersions.scala` (outside its tool fence); the result was reviewed sound (review-report-03.md).
- Two `sbt check` runs were stopped by Claude Code for low memory; one was killed by me (stalled JVMs). The Spark test hang was traced to `spark.sql.artifact.isolation.enabled` (fixed, review-report.md m1).
- The orchestrator's first consumer analysis of `summaryId` keying was wrong (corrected in D-02).

## Remaining risks (carried forward, not resolved)

- No bounded EMR run; real-scale DAGs, partitions, shuffle, iteration counts and runtime are unknown. Per-action/checkpoint overhead (≈964 stages on the fixture at dispatch #1) needs profiling.
- M1 upstream: entity-resolution's component post-pass does not cover probabilistic/LLM REJECTED or UNRESOLVED pairs inside clusters; Spark only flags them.
- Entity resolution and core normalize DBLP person keys differently (review-report-02.md m5) — can destabilize anchors; no over-merge. Undecided.
- Spark's ER `matchPath` set is a hand copy (pinned by a contract test); a shared core `MatchPath` type is recommended.
- All Phase 6 data is synthetic fixtures.

## Carried-forward items

- **First Phase 7 item:** D-04 m1/m2 — owner: domain-engineer, then spark-engineer.
- **Phase 7 backlog:** config-size caps (pathQueries, windows, input files) — spark-engineer/domain-engineer; review-report-06.md n1, n2, n4, `runApproximateJob`, accepted import gap — test-engineer; shared core `MatchPath` — domain-engineer; `modules/spark/artifacts/` and orphan `modules/spark/modules/` cleanup — build-engineer/spark-engineer.
- infra-engineer: add `<checkpointDir>/run=*` to the cleanup inventory; author `scripts/run-bounded-pipeline.sh`.
- storage-engineer: loader requirements above.
- rag-engineer: treat `source_*` summary fields as untrusted data.
- entity-resolution-engineer: M1 upstream post-pass; DBLP key normalization alignment (if I decide it).
- Optional: domain-engineer clarifies in the `ChunkId` scaladoc that source version may be a producer/format version.

## Evidence reviewed

- `prompt.md` — the Phase 6 work order and the spark-engineer delegated work order.
- `agent-report.md` — spark-engineer, dispatch #1.
- `review-report.md`, `review-report-02.md` … `review-report-06.md` — code-reviewer, all rounds.
- `repair-report.md` (repair-01 as originally recorded: no report delivered) and `repair-report-02.md` (read-only recovery report).
- `decisions.md` — D-01 to D-04 and the Phase 7 backlog.

## Artifact classification (phase 6 deliverables)

- `modules/spark/**` — agent-generated (spark-engineer), repaired by the same owner across repairs 03, 04, 06, 09, 11 after review.
- `modules/core/**` (repair-01/02 and comment nits) — agent-generated (domain-engineer), repaired after review.
- `tests/**` Spark suites — agent-generated (test-engineer), repaired across repairs 05, 08, 10, 12.
- `docs/agent-runs/phase-06/*.md` other than this file — agent-generated, assembled by the orchestrator; evidence trail.
- `prompt.md`, `human-gate.md`, `commit.txt`, and the decisions recorded in `decisions.md` — human-authored decisions.

## Ratification
I, Ahmad, ratify Phase 6 of ScholarChain as complete and accepted. The remaining risks listed above are accepted as known, not resolved.

Accepted commit hash: 72c89f759e54582a9bcdbcb543034e4ee9693818
