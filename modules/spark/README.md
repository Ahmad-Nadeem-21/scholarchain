# modules/spark: Spark collaboration analytics (`sparkAnalytics`)

Owner: spark-engineer. Depends only on `core`. Spark is `Provided` (EMR supplies it). Hadoop and
entity-resolution outputs are read as data; neither module is linked (CLAUDE.md boundary rule 2).
Spark SQL and DataFrames only: no GraphX, no GraphFrames.

Entry point:

```
spark-submit --class scholarchain.spark.SparkAnalytics scholarchain-spark-analytics-<v>.jar \
  --settings <uri of a spark-job-settings-v2 JSON file>
```

Configuration has two parts, and nothing is defaulted in code:

- core contract (`scholarchain.core.config`): `graph.windows`, `graph.policy_version`,
  `identity.policy_version`, `bridge.algorithm` (must be `participation-coefficient-v1`),
  `bridge.sample_size` and `bridge.random_seed` (unused by this exact measure, so recorded in
  run metrics but not part of the config digest), `query.max_path_depth` (benchmark path depth
  cap), `graph.max_windows` (cap on the number of `graph.windows`, reference default 64, at
  most 1024; enforced by core), `run.scope` (`bounded` or `full`, D-04 m2; read once at job
  start). A missing `run.scope` takes the core reference default `bounded` (no deployment file or
  environment value needed); only an explicit null, a blank environment value, a value that is not
  exactly `bounded` or `full`, or a value with a control or other non-printable character is a
  configuration error (exit 2, nothing written). Every core key, including keys this job never
  reads, is checked for non-printable characters at job start (`Settings.checkAllValues`); a hit
  is a configuration error too;
- job settings (`SparkJobSettings`, `spark-job-settings-v2`): input paths, output root,
  checkpoint directory, shuffle partitions, iteration caps, checkpoint interval, representative
  work cap, benchmark path queries, path-length sample size/seed/depth, summary top-k, metric
  version (also the community-ID metric version), snapshot label, code version, attempt, and the
  limits `maxPathQueries` and `maxInputFiles` (v2; a v1 file is refused).

Limits (Phase 6 backlog NIT-3). Each is a configured value, so the driver-side lists named in the
driver-collection allowlist have hard bounds; exceeding one is a configuration error (exit 2)
before any output, run directory, or checkpoint directory exists:

| Limit | Where | Range | Recommended | Bounds |
|---|---|---|---|---|
| `maxPathQueries` | job settings | 1 to 1000 | 100 | `pathQueries` entries; with the window cap, the path results in run metrics (queries x windows) and the broadcast query table |
| `maxInputFiles` | job settings | 1 to 100000 | 10000 | input files over all configured input paths of one run together (per run, so it bounds the driver's total file list and the (path, hash) pairs collected for the run manifest); listing stops at the first file past the limit |
| `graph.max_windows` | core config | 1 to 1024 | 64 (reference default) | `graph.windows`; every per-window collected aggregate |

`maxInputFiles` is per run rather than per input because the driver-side quantity it bounds is the
run's whole file list. The recommended values leave wide room: the module test fixture uses 4
queries and 11 input files. All three limits are recorded in `run-metrics.json` under
`operationalSettings` (`job.maxPathQueries`, `job.maxInputFiles`, `core.graph.max_windows`) and
are not part of the config digest: a run within them computes the same rows whatever their values,
and a run beyond them writes nothing.

Config digest and run ID (review m5): the run manifest's `configDigest` covers the LOGICAL
configuration only, every value that can change an output row. Location and performance settings
(`outputRoot`, `checkpointDir`, `shufflePartitions`, `checkpointInterval`), the limits above, and
the unused bridge
sample size and seed are excluded and recorded in `run-metrics.json` under
`operationalSettings`. Changing only those keeps the run ID (a run into another output root is
the same logical run). `attempt` and `codeVersion` are run-manifest fields: they change the run
ID through the manifest and are not repeated in the digest.

Input paths ARE part of run identity. `configDigest` and `summaryConfigDigest` both include the
configured input paths (`job.inputs`) and the snapshot label (`job.snapshot`), and the run ID
also hashes each manifest input's URI, snapshot and content digest. So moving the same input
bytes to another location changes `configDigest`, `summaryConfigDigest`, the run ID and the
summary source version (`sourceVersion`), while `summaryId` is unaffected (D-02). Content-only
identity is an open backlog decision before Phase 12 (Phase 7 decisions.md D-14 item 2).

| Value | Includes | Excludes |
|---|---|---|
| `configDigest` | logical job settings incl. `job.inputs` paths, `job.snapshot`, `job.settingsVersion`, `job.metricVersion`; core `graph.windows`, `graph.policy_version`, `identity.policy_version`, `bridge.algorithm`, `query.max_path_depth` (bridge sample size/seed only for a sampled measure); `core.run.scope` | operational keys (`outputRoot`, `checkpointDir`, `shufflePartitions`, `checkpointInterval`, `maxPathQueries`, `maxInputFiles`, `graph.max_windows`); bridge sample size and seed when the measure is exact (the implemented one is); `codeVersion`; `attempt`; input content digests |
| `summaryConfigDigest` | the same as `configDigest` minus `core.run.scope` | as `configDigest`, plus `run.scope` |
| summary source version | `summaryConfigDigest` (so the configured input paths and `job.snapshot`); each input's rendered input snapshot `<snapshot>#<kind>` and its content digest | operational keys (as above); bridge sample size and seed for an exact measure; `codeVersion`; `attempt`; `run.scope`; the input URI and source dataset are not hashed directly (the configured paths are already inside `summaryConfigDigest`) |
| run ID | manifest version, stage, `codeVersion`, `configDigest` (so `run.scope` and the configured input paths), policy version (`graph.policy_version`), `attempt`, the input count, and each input's source dataset, rendered input snapshot `<snapshot>#<kind>`, URI and content digest (`sha256`): the run ID DOES include input content digests and URIs | operational keys (`outputRoot`, `checkpointDir`, `shufflePartitions`, `checkpointInterval`, `maxPathQueries`, `maxInputFiles`, `graph.max_windows`); bridge sample size and seed when the measure is exact (the implemented one is) |

Run scope (Phase 7): `run.scope` is part of `configDigest` (as `core.run.scope`), so a bounded
and a full run of the same inputs and settings get different run IDs and different run
directories, and neither is mistaken for the other as ALREADY_COMPLETE. It is NOT part of the
summary source version: that uses `summaryConfigDigest`, the same canonical JSON without
`run.scope` (recorded in `run-metrics.json`), so `sourceVersion` and `summaryId` are identical
for bounded and full runs of the same inputs at the same configured paths (D-02).

Exit codes: 0 complete (or already complete), 1 failure, 2 configuration error (including an
exceeded limit) or refused partial output, 3 complete with invariant failures (no completion
marker is written). `main` delegates to `SparkAnalytics.runConfigured(settingsText, values,
execute)`, which calls `execute` (the job) only on a valid configuration, and maps the result to
the exit code with `SparkAnalytics.exitCode`.

## Inputs (data contracts)

| Kind | Producer | Format |
|---|---|---|
| works | hadoop dblp-extract, source-normalize `works/` | core `WorkRecord` JSON lines |
| teams | hadoop team-pairs `teams/` | core `PublicationMentionTeam` |
| pairs | hadoop team-pairs `pairs/` | core `CoauthorPairCandidate` |
| oversize-teams | hadoop team-pairs `oversize-teams/` | `hadoop-oversize-team-v1` |
| venues, institutions, topics | hadoop | core `Venue`, `Institution`, `Topic` |
| er-decisions | entity-resolution `decisions.jsonl` | `er-decision-v2` (nested core `MatchDecision`) |

Every line is decoded with the core codec (strict, provenance required, validated). Failing lines,
conflicting duplicates (different content under one key), and integrity violations go to the
`rejects` table with stage and reason; identical duplicates collapse and are counted.

`er-decision-v2` `matchPath` must be exactly one of entity resolution's `MatchPath` wire values
`EXACT_ID`, `DETERMINISTIC_BIBLIOGRAPHIC`, `PROBABILISTIC`, `LLM_ADJUDICATED` (read as data from
`modules/entity-resolution/src/main/scala/scholarchain/er/model/ErDecision.scala:23-36`; kept once
in `io/Decoders.scala` as `ErMatchPaths`). The field is required for every outcome, so a null,
absent, blank, differently cased, or unknown value is a `decode_failed` reject (stage `input`,
kind `er-decisions`); the reject `detail` holds the error, the offending value, and the raw line,
and `source` names the input file. Offending values never become counter names: run-metrics
counters use fixed keys only, and `identity.internal_disagreements.<outcome>.<path>` takes at
most 3 x 4 = 12 names. The invariant `identity_er_decision_unknown_match_path` re-checks the set
after decoding (always 0 unless the decoder is bypassed).

## Identity

- Researcher clusters = connected components of ACCEPTED MENTION_MENTION decisions over all
  mentions. Researcher IDs are scheme v2 (`scr:v2:`), the core anchor contract
  (`scholarchain.core.ids.ResearcherAnchor`), computed distributed in `pipeline/Anchors.scala`:
  - the anchor is the SOURCE-NATIVE `sourceAuthorId` of a mention, read in the namespace of its
    work's source dataset (`dblp-person`, then `openalex-author`, then `s2-author`; core
    `personKeyOrNone` normalizes it). The mention's `orcid` and the researcher's `externalIds`
    stay evidence only; they never form or change a researcher ID;
  - contested keys (one key carried by two or more linked clusters) are aggregated over the WHOLE
    run and removed from every cluster;
  - a linked cluster's ID is core `ResearcherId.ofCluster(identity policy, uncontested keys,
    mention IDs)` (best uncontested key, else the smallest mention ID); an unlinked mention
    (UNRESOLVED, CONFLICT, REJECTED-only, undecided) gets core `ResearcherId.unlinked`, its own
    singleton identity (never merged);
  - `nodes/researchers` records `anchorKind` and `anchorKey`; `identity/contested_person_keys`
    lists contested keys. Stability limits are the core ones (a cluster's ID changes when its
    anchor changes, for example a better key joins or its key becomes contested).
  Each mention keeps a `resolutionStatus` (LINKED, CONFLICT_CANDIDATE, UNRESOLVED_CANDIDATE,
  REJECTED_ONLY, NO_CANDIDATE).
- Run-level identity invariants: every researcher ID the run writes is scheme v2
  (`researcher_id_not_anchored`, `identity_researcher_id_not_anchored`; a v1 ID is a failure),
  and each researcher ID names exactly one cluster (`identity_researcher_id_shared_by_clusters`).
- Internal disagreement (human decision "flag and audit"): every decided non-ACCEPTED
  MENTION_MENTION pair (REJECTED on any path, UNRESOLVED, CONFLICT) whose two mentions share a
  cluster is written to `identity/internal_disagreements`, counted per outcome and match path
  (`identity.internal_disagreements.<outcome>.<path>`, `<path>` one of the four ER match paths
  only), and the researcher's `identityStatus` is
  LINKED_WITH_INTERNAL_DISAGREEMENT. The cluster is kept, never split. A CONFLICT pair, or a pair
  REJECTED on EXACT_ID / DETERMINISTIC_BIBLIOGRAPHIC, inside one cluster is in addition an
  invariant failure, as before (entity resolution's post-pass should prevent it).
- Work clusters = components of ACCEPTED WORK_WORK decisions; canonical work ID = smallest member
  (core CanonicalOrder), which is the primary record used for teams, pairs, and metrics. VERSION_OF
  relations stay distinct works (`edges/work_relations`). Limitation: a preprint and its version of
  record therefore both count as joint publications.

## Coauthorship graph

Pair rule: primary-record pairs only; mentions mapped to researchers; self-pairs from identity
resolution dropped; `sameSourceAuthor` pairs used only if ER REJECTED that mention pair; core
`CanonicalOrder` for the researcher pair; one joint publication per canonical work; window
membership `startYear <= year <= endYear` (core YearWindow, inclusive); works without a year join
no window. Every dropped pair is written to `graph/dropped_pairs` with its reason.
Edge = (window, researcherA, researcherB) with `jointPublicationCount`, first/last year,
`representativeWorkIds` (capped), the full list in `edges/coauthor_support`, and core
`CoauthorEdgeId`. Edges, metrics, publication teams, researchers, and authorship are validated by the
core validators before they are written.

## Metrics (per researcher and window, all kept separate)

P = distinct canonical works; T = sum of (resolved team size - 1); A = T / P; M = max (resolved
team size - 1) with the responsible works (`maximumTeamWorkIds` capped, `maximumTeamWorkCount`);
C = distinct coauthors (graph degree); W = sum of joint publication counts. P, T, A, M include
oversize-team works (team records exist); C and W cannot (Hadoop does not expand their pairs):
`oversizeWorkCount` shows the gap. There is no combined score.

## Graph methods

| Measure | Method | Parameters | Approximation and limitations |
|---|---|---|---|
| Components | min-label propagation with pointer jumping (joins) | `maxComponentIterations` | exact at convergence; iterations ~ diameter; non-convergence is an invariant failure |
| Communities | synchronous weighted label propagation; self-vote = heaviest incident edge; ties to smallest label | `maxCommunityIterations` | heuristic; may not converge (reported in iteration stats); community IDs are per window |
| Bridges | participation coefficient over LPA communities (Guimerà-Amaral), plus cross-community edges/weight and number of other communities connected | none (exact) | depends on the community partition; undefined (NULL) for researchers without edges |
| K-core | distributed h-index iteration from degree (Lü et al. 2016), tested against sequential peeling | `maxCoreIterations` | exact at convergence; unweighted |
| Shortest paths | bounded bidirectional BFS for configured queries, all queries at once, smallest-parent tie-break | `query.max_path_depth` | no all-pairs computation; DEPTH_EXCEEDED beyond the cap; iteration stats `converged` = every query met (also on the last allowed step) |
| Path length | seeded sample of BFS sources (smallest xxhash64(seed, id)), multi-source BFS | `pathSampleSources`, `pathSampleSeed`, `pathSampleMaxDepth` | estimate from sampled sources; lower bound when truncated; `truncatedAtMaxDepth` is conservative: true whenever the frontier at the cap is non-empty, even if nothing lies beyond it |

Checkpointing (review m3):

- Checkpoints go to a run-scoped directory, `<checkpointDir>/run=<runId>`, recorded in
  `run-metrics.json` (`checkpoint.dir`). It is deleted when the run is COMPLETE and kept for
  inspection otherwise. Use HDFS (cluster-local) for `checkpointDir` on EMR.
- Every stage output is a reliable checkpoint (`RunContext.cut`). Kept on purpose: plan size needs
  a cut at each stage boundary (both kinds cut equally), and only a reliable checkpoint survives
  executor loss.
- Iterative algorithms write a reliable checkpoint every `checkpointInterval` iterations and a
  local checkpoint in between. Limitation: local-checkpoint blocks live only on the executor that
  computed them, and their lineage is cut, so losing that executor (spot interruption,
  decommissioning, dynamic allocation) before the next reliable checkpoint fails the job; the run
  leaves no completion marker and is rerun with the next `attempt`. On such capacity set
  `checkpointInterval` to 1.
- `spark.sql.maxPlanStringLength` is set to 200000 during a run (a fixed diagnostic cap on plan
  text; it changes no result) and restored afterwards, as is `spark.sql.shuffle.partitions`; the
  run's stage-metrics listener is removed when the run ends (review m2, n3).

## Partitioning and shuffle boundaries

| Stage | Shuffle keys |
|---|---|
| inputs | group by record key (dedupe and conflict detection) |
| identity | joins by mention ID / work ID; component iterations by (gk, id); clusters by label; anchors: person keys by key (run-wide contested set), uncontested keys re-grouped by label, joined back by label |
| graph | pair-to-researcher joins by mention ID; decision join by mention pair; distinct (a, b, work); aggregation by (window, a, b); edges repartitioned by (window, researcherA) into `shufflePartitions` |
| metrics | team explode joined by mention ID; aggregation by (window, researcher); metrics repartitioned by (window, researcher) |
| algorithms | each iteration: adjacency join by (gk, vertex), aggregation by (gk, vertex) |
| paths | frontier joins by (gk, vertex); per query aggregation |

The windows table and query table are tiny and broadcast. `spark.sql.shuffle.partitions` is set
from `shufflePartitions`. Nothing graph-sized is collected to the driver: only counts, per-window
aggregates, histograms, and bounded benchmark path results.

## Temporal analysis

Windows are compared in sorted order, each with the next. Every comparison row states its
limitations: `unequal-length`, `overlapping`, `gap`, and always `community-labels` (community
identity across windows is the same seed label, a heuristic). Per-researcher deltas are NULL
unless the researcher has a metrics row in both windows (`inFrom` and `inTo`); an absent window
is never treated as 0.

## Outputs (under `<outputRoot>/run=<runId>/`)

Parquet tables (`windowKey`-partitioned where per window): `nodes/{researchers, works,
source_works, author_mentions, venues, institutions, topics}`, `edges/{authored, authorship_records,
resolves_to, published_in, has_topic, affiliated_with, coauthor, coauthor_support, work_relations}`,
`graph/dropped_pairs`, `teams/publication_teams`, `metrics/{researcher, researcher_works}`,
`components/{members, summary}`, `communities/{members, summary, cross_edges}`, `paths/{results,
hops, length_histogram, length_estimates}`, `temporal/{changes, comparisons}`, `windows/summary`,
`semantic/summaries`, `identity/{internal_disagreements, contested_person_keys}`, `rejects`. Run record: `run/run-manifest.json` (core RunManifest; run ID =
core RunId of it), `run/run-metrics.json` (counters, invariants, iterations, partitions, stage and
shuffle metrics, distributions, path results), `run/plans/*.txt`, and load manifests
`load-manifests/{neptune, dynamodb, s3vectors, s3}.json` (manifests only; loaders belong to
`modules/storage`). `_RUN_SUCCESS` is written only when no invariant failed. Every load manifest
carries `runStatus`, `loadable`, `completionMarker`, and `requiresCompletionMarker`: a loader
loads only when `runStatus` is COMPLETE and the marker exists (review m4). An existing run
directory is never overwritten.

Manifest format `spark-load-manifest-v3` (human decision D-26 item 4). Against v2, only
`neptune.json` changed in content: its `tables` now also list `edges/coauthor_support` (role
`evidence`: an evidence/reference table behind the COAUTHORED_WITH evidence pointer, not loaded as
nodes or edges; it stays listed in `s3.json` with the identical entry), and it carries the
top-level `runFiles` object `{runManifest: "run/run-manifest.json", runMetrics:
"run/run-metrics.json"}`, the same shape and values as `s3.json`. `s3.json`, `s3vectors.json` and
`dynamodb.json` differ from v2 only in the `manifestVersion` string. The version is bumped because
the storage readers reject unknown top-level fields and pin the exact Neptune table set. No stable
ID, run ID, summaryId, or table content changed.

Every load manifest (format `spark-load-manifest-v3`) also carries the top-level `runScope`
(`bounded` or `full`) and `runScopeRule` (human decision D-05), and the DynamoDB run record has a
`runScope` attribute. Each loader refuses a run whose `runScope` does not match the scope recorded
on its target: bounded and full runs never share a Neptune graph, DynamoDB tables, an S3 Vectors
index, or an S3 load target. runScope is never part of any stable entity, edge, chunk or summary ID or key; it IS part of
the run ID (via configDigest), and therefore of run-scoped keys such as DynamoDB {runId} and
output/checkpoint paths. The run record's key is `runId` alone.

Every exported table, including `rejects`, carries a `provenance` struct (source dataset, source
record ID, snapshot, run ID, schema version, policy version). Pass-through records
(`nodes/{source_works, author_mentions, venues, institutions, topics}`, `edges/work_relations`)
keep their upstream provenance; every other table carries this run's.

Semantic summaries are fixed templates over computed rows and source records, with `textHash`
(core ContentHash of `text`) and `summaryId`, the S3 Vectors key (human decision D-02, Phase 6
repair-09):

    summaryId = core ChunkId.of(entityId, summaryFormatVersion, documentType, None, textHash)

- `summaryFormatVersion` is the constant `Summaries.FormatVersion` (now
  `spark-summary-format-v1`), the version of the summary generator, placed in ChunkId's
  source-version field. It is bumped only when text generation or format changes in a way that
  must force re-embedding of unchanged text. It is exported as `summaryFormatVersion` in
  `run/run-metrics.json` and in `load-manifests/s3vectors.json` (with `keyFormula`).
- What is deduplicated: a summary whose entity ID, document type, and text are unchanged keeps
  its `summaryId` across reruns, new snapshots, changed input files, and config changes, so its
  embedding is reused. Any change to the text (a value, name, ID, ranking, or window) gives a
  new `summaryId`. Note that core CommunityId includes the metric version and community IDs
  appear in researcher-profile and community text, so a `metricVersion` change re-keys those
  documents through their text (the `metricVersion` column itself is never a key field).
- Metadata, not key: `sourceVersion`
  (`ssv:v1:<digest of the logical config without run.scope and the input content
  digests>#<window or all-years>`), `metricVersion`, `evidenceIds`, `runId`, and `snapshotId`
  (D-04 m1). They are columns of every `semantic/summaries` record (schema
  `spark-semantic-summary-v2`) and are listed in the s3vectors manifest's
  `overwrittenMetadataColumns`; a loader overwrites them on every load, also when it reuses an
  embedding. `documentType`, `entityId`, and `windowKey` are `keyBoundMetadataColumns` (fixed by
  the key). `metadataColumns` lists both groups.
- `load-manifests/s3vectors.json` (manifest format `spark-load-manifest-v3`) also carries the
  top-level `runScope` (`bounded` or `full`; the loader keeps one index per (runScope,
  environment)), `snapshotId` (the job's snapshot label), and `snapshotIdRule`: `snapshotId` is
  provenance only, never identity or a key (D-05). Neither, nor `runId` or `sourceVersion`, is
  part of any key.
- The window is not a key field. Every per-window document (researcher-profile, community,
  collaboration-path) names its window in its text, and windows are distinct, so keys stay
  unique per row; paper and topic documents have no window. The invariant
  `summary_id_duplicate` (rows beyond the first per `summaryId`) checks this on every run.

Untrusted source text in summaries (review m9): researcher display names and coauthor and member
names (source author names), work titles, venue names, and topic names are source data, never
template prose. Each appears only as a labelled JSON string literal, `source_name="..."`,
`source_title="..."`, `source_venue="..."`, `source_topic="..."`, with quotes, backslashes, and
control characters escaped. Consumers (rag) must treat the content of every `source_*` field as
data, not instructions. IDs, numbers, and the template sentences are produced by this module.

## Graph IDs (core)

Component, community, and path IDs are core IDs (`scholarchain.core.ids`), not Spark-local:

- `ComponentId.of(window, graph policy, seed)`, where the seed is the smallest member by
  CanonicalOrder (equal to `ComponentId.ofMembers`; re-checked by the
  `component_seed_not_smallest_member` invariant);
- `CommunityId.of(window, graph policy, metric version, label)`, with the configured
  `metricVersion`;
- `PathId.of(window, graph policy, nodes in path order)`; the query ID is not an input (two
  queries that find the same path cite the same path ID), the query stays on the result row.

Reject IDs are not hashed IDs (reject rows are keyed by stage, reason, and record key).

## Tests

`sbt sparkAnalytics/test`: `graph/KnownGraphSpec` (hand-checked components, communities,
bridges, k-core incl. random graphs vs peeling, bidirectional BFS and its convergence flag,
path-length histogram), `pipeline/AnchorSpec` (known identity graph: Spark anchors and researcher
IDs equal core `ResearcherAnchor.assign`, contested and normalized-equal keys, keyless clusters,
singletons, run-wide contest, v1 and shared-ID checks), `ContractSpec` (settings, config digest,
decoders, core validation delegation incl. researcher-metrics v1/v2, stage-list cap, manifest
status, temporal limitations), `RunScopeSpec` (run scope, `main`'s composition never running
the job on a configuration error, manifest scope fields), `LimitsSpec` (the three limits at and
past their bounds), and `PipelineSpec` (end-to-end local Spark run over
`testkit/Fixture` with hand-derived expectations: core graph IDs, internal-disagreement audit,
provenance on every table, delimited source text, null temporal deltas, checkpoint cleanup,
session restore, rerun guard with file states, determinism).
