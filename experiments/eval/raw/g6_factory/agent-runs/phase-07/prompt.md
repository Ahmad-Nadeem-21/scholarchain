Phase 7: storage layer. Save this as docs/agent-runs/phase-07/prompt.md.

BINDING FROM PHASE 6 (docs/agent-runs/phase-06/decisions.md D-01–D-04,
human-gate.md). Where anything below conflicts with them, D-02–D-04 win.

STEP 1 — before any storage code (D-04):
 a. domain-engineer: add a runScope config field (bounded | full) to core
    config, with contract tests.
 b. spark-engineer: emit runScope and a top-level snapshotId in
    load-manifests/s3vectors.json; declare runId, snapshotId and
    sourceVersion as overwritten metadata (alongside metricVersion,
    evidenceIds); tests in modules/spark/**. test-engineer then updates
    any tests/** expectations.
 c. Full sbt check (EXIT=0, FRESH marker) + code-reviewer. Report to me.
 Only then dispatch storage-engineer.

STEP 2 — storage-engineer implements ports, adapters, loaders and contract
tests for the ScholarChain storage layer:

1. Ordinary S3
- Raw, curated, graph, semantic-context, reports, and logs prefixes.
- Versioned object keys and run manifests.
- Content hashes and source references.

2. Neptune
- Bulk loader manifests for Researcher, Work, Venue, Institution, Topic,
  and selected context nodes.
- Load AUTHORED, COAUTHORED_WITH, PUBLISHED_IN, AFFILIATED_WITH, HAS_TOPIC,
  RESOLVES_TO, DERIVED_FROM, and SUPPORTED_BY relationships as required by
  the implemented graph model.
- Store coauthor-edge properties including jointPublicationCount,
  firstCollaborationYear, lastCollaborationYear, selected time window, and
  evidence pointer.
- Store researcher collaboration metrics needed for bounded runtime lookup
  when appropriate.
- Use the core/Spark IDs (scr:v2, cmp:, cmty:, pth:) as idempotent
  identifiers; parameterized openCypher queries only.
- Give runtime services read-only graph credentials.
- Load only Spark outputs whose manifest is COMPLETE, loadable, with
  _RUN_SUCCESS.

3. DynamoDB
- RunLedger, EntityLinkCache, QuerySession, EvidenceBundle,
  ArtifactRegistry tables.
- Optional ResearcherMetricCache table when justified by access patterns.
- Explicit partition and sort keys.
- Conditional writes for idempotency.
- TTL only where data is genuinely disposable.

4. S3 Vectors (loader contract per D-02–D-04)
- Vector bucket and index abstractions, create and query.
- Indexes: researcher-profile-v1, collaboration-community-v1,
  paper-abstract-v1, collaboration-path-v1, topic-institution-summary-v1,
  each instantiated PER (runScope, environment), e.g.
  researcher-profile-v1-<env>-<scope>. Each index records its
  (runScope, environment) at creation; the loader refuses any run whose
  pair doesn't match. Environment comes from loader deployment config.
  Bounded and full runs never share an index.
- Key = summaryId from load-manifests/s3vectors.json (keyFormula,
  summaryFormatVersion). Never recompute or alter keys.
- For an existing key: skip re-embedding but ALWAYS overwrite metadata
  (runId, snapshotId, sourceVersion, metricVersion, evidenceIds). Never
  "skip if key exists". Embedding model and version are part of the skip
  decision.
- Never delete directly: emit a deletion plan with before/after inventories
  for my approval (escalation rule 2).
- Long text and generated profiles live in ordinary S3; vector metadata
  holds compact filterable fields and references only.
- Metadata filters for researcher, year window, source, topic, institution,
  community and document type, within service limits.
- Batch writes, retry transient failures, record rejected vectors.

5. OpenSearch: out of scope unless I approve hybrid retrieval or a measured
   hot tier. Never a second source of truth.

Required tests:
- Serialization and deserialization.
- Missing and malformed metadata; duplicate vector keys.
- Neptune coauthor-edge endpoint and evidence validation.
- DynamoDB conditional-write behavior.
- Vector loader (a)-(g): (a) metadata-only change -> update, no embed;
  (b) text change -> new key embedded, old key in deletion plan;
  (c) embedding model/version change -> re-embed; (d) no deletes unless the
  manifest is COMPLETE with its marker; (e) unchanged rerun -> zero embeds,
  zero deletes; (f) runId/snapshotId/sourceVersion overwritten on load;
  (g) (runScope, environment) mismatch refused.
- Local fakes or test containers for all of the above.
- Bounded AWS integration tests behind an explicit profile, NOT run by
  default.

Gates:
- Run sbt check (one JVM at a time, fresh log, marker check).
- Do NOT run the bounded AWS integration suite or create any AWS resource
  until you've shown me: the exact resources, region, estimated cost, and
  the cleanup inventory/procedure. I approve it separately.

Report: schemas, keys, indexes, metadata fields, batch sizes, retry policy,
idempotency strategy, service limits captured from current AWS
documentation (with links and dates), and cleanup procedures.

Also carry the Phase 6 backlog from decisions.md (config-size caps,
test-engineer n1/n2/n4, runApproximateJob, import gap, shared MatchPath,
spark artifacts cleanup, infra checkpoint cleanup and
run-bounded-pipeline.sh). Propose which belong in Phase 7; don't start
them without my go-ahead.

AMENDMENT A-1 (human decision D-26 item 3, 2026-10-24; recorded by the
orchestrator at the human's instruction). Step 2 section 2 (Neptune):
DERIVED_FROM and SUPPORTED_BY relationships, and Component, Community
and Path nodes, are NOT built in Phase 7, because Spark does not export
them. componentId (cmp:) and communityId (cmty:) are stored as
per-window Researcher properties, and pth: paths stay in ordinary S3.
Revisit in Phase 8 if rag needs provenance edges in the graph.
