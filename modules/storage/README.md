# modules/storage: ports, adapters and loaders (`storage`)

Owner: storage-engineer. Depends only on `core`. No AWS SDK or HTTP client is linked here: the
stores are reached through ports, with in-memory fakes for every default test. `rag` and `services`
use the read ports only (CLAUDE.md boundary rule 4).

Stores and their roles: ordinary S3 (source records, artifacts), DynamoDB (run, audit and
idempotency state), Neptune (the coauthorship graph), S3 Vectors (the durable semantic tier).

## Operating rule: one load per scope at a time

**One load per (environment, runScope) at a time. Overlapping loads in one scope are out of scope
until the Phase 12 per-scope load lease** (human decision D-35 item 2).

- Correctness is guaranteed for a single loader per (environment, runScope): readers see the
  previous run or nothing, never a mix, and the current-run pointer is moved only by a load that
  finished.
- The generation compare-and-set on the Neptune `RunPointer`, and the order in which a load reads
  the pointer before the inventory, make a collision fail visibly (`StorageError.StaleState`,
  recorded in the RunLedger). They do not make overlapping loads safe: the losing load may already
  have written records that hide the winner's until the winner is loaded again.
- The target's last-attempt record (`GraphLastAttempt`) is the last ledger writer, not necessarily
  the latest attempt. Under concurrent loads, find the latest attempt by comparing its `at` with the
  timestamps of the per-run items (D-35 Q-b).
- Backlog (Phase 12, with the real adapter): a per-scope load lease.

## Neptune loader in brief

- Identifiers are Spark's, used verbatim; a record is written only when absent or its content hash
  differs, so an unchanged rerun makes no write call and no pointer call.
- Read order: recorded scope, then the current-run pointer, then the inventory.
- A load that writes anything stores a new pointer generation with a fresh token, even for a rerun
  of the current run and windows; an unchanged rerun leaves the pointer as it is.
- The read port opens with the constant template `current-run-v2`, serves only the pointer's run
  and windows, and answers a window outside the pointer's set with `WindowNotServed`.

## S3 Vectors loader in brief (S4b, reworked in S4c)

`S3VectorsRunLoader` (package `scholarchain.storage.vectors`) is subject to the same operating rule
as above: **one loader per (environment, runScope) at a time** (D-35 item 2). The shared
current-run pointer is a generation compare-and-set that makes a collision fail visibly
(`StaleState`, recorded in the RunLedger); it does not make overlapping loads safe.

- Order: admit the run (`COMPLETE`, `loadable`, `_RUN_SUCCESS`, scope) -> verify the five indexes
  (claim, dimension, metric; **never created here**) -> scope item of the RunLedger -> read the ONE
  shared pointer -> inventory every index -> decide -> embed (through the embedding work queue,
  see below) and put in batches -> advance the pointer last, once. A refusal before the first put
  writes no vector, enqueues no work and calls no embedder.
- **Model calls (Phase 8 D-03).** The embedder port, its identity and the in-process fake are
  core's (`scholarchain.core.modelcall`: `TextEmbedder`, `EmbeddingModelIdentity`,
  `DeterministicTextEmbedder`); storage links no model client. `ModelCallError.Transient` becomes
  `StorageError.Transient` (retried, bounded); `Permanent` and `InvalidInput` reject that one text
  (`InvalidArgument`, stage `Embed`). Storage keeps its own dimension ceiling
  (`VectorLimits.maxDimension`, passed to core as `maxDimension` by `EmbeddingModels`) and maps
  core's metric to the S3 Vectors one with `DistanceMetric.of`. The Bedrock adapter is the Nov
  12-14 step: a storage adapter implementing the core port.
- Per record (D-03): new key -> embed and put; existing key, same model ID and version -> no
  embedding call, the whole vector is put again with the stored embedding and the run's metadata
  (runId, snapshotId, sourceVersion, metricVersion, evidenceIds); other model ID or version ->
  re-embed; other documentType, entityId, windowKey or textHash under a key -> `IntegrityFailure`,
  nothing written.
- Rerun of the same run: zero embeds, zero reads of stored embeddings, zero puts, no pointer and no
  ledger write. A new run with unchanged text: zero embeds, metadata puts, pointer generation + 1.
- No delete exists on the port. Keys the run does not contain are returned as a
  `VectorDeletionPlan` (data, `requiresHumanApproval`); they stay in the index until a human
  approves a plan, and the reader excludes them by `runId` through the pointer.
- Failures are recorded in the RunLedger (`load#s3vectors`, last attempt per target), as for Neptune.
  Both records (`dynamodb-vector-load-status-v3`, `dynamodb-vector-last-attempt-v3`) also carry
  `retries` (transient faults the load retried: store, embedder, queue and pointer calls) and
  `queueRedeliveries` (embedding work messages received a second time or later), whole numbers,
  replaced by each recorded load, read strictly. v2 items are refused (nothing was released with
  v2: no live load has run), so there is no migration. An unchanged rerun still writes nothing.
- **Reject tolerance (D-40 item 1).** `VectorLoadSettings(maxRejects)` (core
  `storage.vector_max_rejects`, default 0 = fail closed, 0 to 100) is the most rejected records of
  every stage (decode, metadata, embed, put) a load may have and still advance the pointer. Decode
  and metadata rejects are known before anything is read from a store or written: more than the
  tolerance refuses the load with zero writes, zero embeds and no pointer change. Embed and put
  rejects arise while writing: above the tolerance the load fails after its writes, the pointer is
  not advanced and the ledger records FAILED. At or below it the pointer advances; the rejects stay
  in the load report and the ledger (`rejectedTotal`), and their keys stay out of the deletion plan.
  More than 100 decode rejects, or a reject without a readable `summaryId`, always refuses. The
  real threshold is a human decision in Phase 14.
- **Summary text (D-40 item 2).** The text of each summary lives in ordinary S3 at
  `KeyLayout.summaryText(summaryId)` (`semantic-context/env=<env>/summaries/<id>.txt`), written by the
  S3 load, not by the vector loader (see "Summary text in the S3 load"). Before it advances the
  pointer the vector loader checks, read only (`SummaryTextCheck`, one `head` per served summary),
  that every summary it serves has its text object with the hash its record names. A missing object
  fails the load before the advance (`NotFound`; pointer held; ledger FAILED, step
  `check-summary-text`), so a served `textRef` always resolves.

### Summary text in the S3 load (D-40 item 2)

`new S3RunLoader(source, target, layout, Some(new S3VectorsSummaryTexts(source, rows, runScope)))`
reads the run's `semantic/summaries` rows through the same row source, admission and strict decoder
the vector loader uses, and writes each accepted record's text to its stable key with a conditional
put (`SummaryTextWriter`): write-once, identical bytes on an existing key are a no-op, different
bytes are `ConflictingContent`, nothing is overwritten or deleted. The text must hash to the
record's `textHash`. Order: admit the run, read and verify every text and `head` every key (a
conflict refuses the whole load with zero writes), claim or verify the scope marker of the runs
bucket and of the semantic-context bucket, put the run files, put the missing texts, and last put
the run record. Texts are shared by all runs that produce the same summary, so an object keeps the
provenance metadata (`sc-run-id`, `sc-run-scope`, `sc-environment`, `sc-source-dataset`,
`sc-source-record-id` = the summary ID, `sc-snapshot`, `sc-schema-version`, `sc-source-uri`) of the
run that wrote it first. The counts and the first 1,000 keys are in `S3LoadReport.summaryTexts`;
`s3-run-record-v2` is unchanged. Without a source the loader writes no text.

### The shared current-run pointer (D-39 item 1)

One item for all five indexes of an (environment, runScope), in the RunLedger table of that scope:
partition `runId = "scholarchain-target"`, sort key `vector-pointer#current-run`.

| Attribute | Meaning |
|---|---|
| `recordVersion` | `s3v-run-pointer-v3` (v2 had no `windows`; nothing was released with v2, so no migration: a stored v2 item is refused) |
| `environment`, `runScope` | the deployment; checked strictly on every read |
| `currentRunId` | the run every index is served from |
| `generation` (N) | 1 for the first pointer, then +1 per advance; the compare-and-set compares it, never run IDs (ABA) |
| `loadToken` | fresh per advance; with the generation it identifies a load's own write after a lost acknowledgement |
| `embeddingModelId`, `embeddingModelVersion`, `embeddingDimension` (N), `embeddingMetric` | the model the run was loaded with, so a reader can refuse a query vector of another model before sending anything |
| `windows` (L of S) | the run's window set (D-40 item 4): the sorted, distinct window keys (`2010-2014`) of the windowed summaries it serves, at most 32, empty when there is none; read strictly |

The loader reads it once, before any inventory, and advances it exactly once, last: only after every
put of every index succeeded, the rejects are within the tolerance and every served summary has its
text object. A failure on any index leaves the
pointer on the previous run for all five. Only the vectors that still carry the previous run's
`runId` are served, because a reused vector's metadata (including `runId`) is rewritten by a put:
after a failed load the previous run is served as "the previous run or a part of it", never a mix.

### Embedding work queue (Phase 8, D-04)

`EmbeddingWorkQueue` (package `scholarchain.storage.vectors`) is a bounded queue PORT with SQS-like
semantics, an in-process fake (`InMemoryEmbeddingWorkQueue`, injectable clock) and a bounded worker
(`EmbeddingWorker`). The SQS adapter comes in the Nov 12-14 step; Phase 15 reads the backlog from
`depth`.

- **Work item** (`EmbeddingWorkItem`, JSON `embedding-work-item-v1`): index type, `summaryId`,
  `textRef` (the ordinary-S3 object, `SummaryTextCheck.textRef`), `textHash`, the model identity
  and `runId`. Never the text: the strict reader refuses any other key, and the message is bounded
  to 8 KiB (`QueueLimits.maxMessageBytes`, ScholarChain's own bound; items are about 0.6 KB).
- **Idempotency key** (`workKey`): vector key + model fingerprint. The same work asked twice while
  pending is one message (`EnqueueResult.duplicates`); the same key with another text hash is
  `IntegrityFailure` (a key never refers to different text). After an `ack` the work may be asked
  again.
- **Semantics**: batches of 1 to 10 (send and receive); `maxDepth` bounds visible + in flight
  (an enqueue that would pass it is refused as a whole); a received message is leased for the
  visibility timeout and delivered again when the lease ends (at-least-once); `ack` completes one
  message and a receipt whose lease ended is `StaleState`; `release` ends a lease at once;
  `maxReceiveCount` receives without an ack move the message to the dead-letter side, which is
  readable (`deadLetters`) and never emptied. There is no purge, clear, truncate or delete-all.
- **Backlog**: `depth` = `QueueDepth(visible, inFlight, deadLettered)`.
- **Limits** (AWS docs, 2026-10-29): batch 10, message 1 byte to 1 MiB, visibility 0 to 12 h,
  about 120,000 in flight, redrive `maxReceiveCount` 1 to 1,000.
  https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/quotas-messages.html,
  https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-visibility-timeout.html
- **In the load**: after `decide` (and the reject budget check) each batch's embeddings go
  producer -> queue -> worker -> loader memory -> put. The load owns its queue (a fresh in-process
  one per load: depth = one put batch, 3 receives, 5-minute lease; replaceable through the
  `workQueue` parameter). The worker reads each text from the run's own records (hash-checked),
  embeds through the core port and acks. Outcomes: an embedding is held for the put; a permanent
  refusal, a wrong-size or non-finite vector, or work for another model is acked and rejected
  (stage `Embed`); an unreadable text or a consumer that throws is released and redelivered, and
  after `maxReceiveCount` it is dead-lettered and rejected (stage `Embed`, code `DeadLettered`);
  a transient fault that outlasts the bounded retries releases the message and **aborts the load**
  (law 7 and the accepted rule: it is never turned into a reject). The ack is given when the
  embedding reaches the loader, not when it is put: the queue is the load's own, and a rerun
  decides again from the index (D-03). `ObjectStoreEmbeddingTextSource` is the text source for a
  worker that runs apart from the loader (reads `textRef`, bounded, hash-checked).

### Vector metadata (Phase 8, D-04 item 3)

| Key | Filterable | Notes |
|---|---|---|
| `documentType`, `entityId`, `windowKey` | yes | key-bound; `windowKey` absent for paper and topic |
| `runId`, `snapshotId`, `sourceVersion`, `metricVersion` | yes | overwritten on every load |
| `embeddingModelId`, `embeddingModelVersion` | yes | law 3 |
| `topicIds` | yes | list of strings, derived from `evidenceIds`, absent when none |
| `topicIdsTruncated` | yes | `true`, present only when more than 16 topics were cited |
| `evidenceIds`, `textHash` | **no** | the only non-filterable keys (what Terraform creates) |

`topicIds` (no Spark change): the evidence IDs that are topic IDs, in evidence order, distinct, at
most 16 (`VectorMetadataSchema.MaxTopicIds`). A topic ID is identified strictly: core's namespaced
ID shape AND `openalex:T` plus 1 to 20 digits, the one scheme the pipeline produces
(`SourceNormalizers.entity(_, "T", ...)`, `WorkRecord.topicIds`); core states only "namespaced",
which a venue or a work ID also is. Worst filterable record (every cap at its maximum plus 16
topics) is about 1.9 KB of the 2 KB budget (pinned by a test; the real byte count is checked too).
Overflow policy: **truncated with a flag**, not fail-closed. With the default reject tolerance of 0 a
single paper with many topics would block a whole load, and nothing is lost: the full list stays in
the non-filterable `evidenceIds`. It is derived from `evidenceIds`, so it is overwritten per load
like it and is not key-bound. Recorded deviations (D-04 item 3): no `sourceDataset` key (a constant,
`scholarchain`, carries no information) and no institution IDs (Spark writes no institution
summaries).

**Topic format flags (D-05 item 1).** Only `openalex:T<digits>` is a topic ID. Anything else that
is a topic *reference* is counted and flagged in the `VectorLoadReport`, never silently dropped.
A reference is strictly (`TopicIds.unrecognisedReferences`): (a) the `entityId` of a `topic`
document that is not a topic ID (Spark sets it to the topic ID), or (b) an evidence ID that is
topic-shaped but not a topic ID: one namespace, then `T` or `t` and digits of any length
(`wikidata:T5`, `openalex:t3`, `openalex:T` plus 21 digits), or any `openalex:` local part starting
with `T` (`openalex:Tabc`, `openalex:T`; under OpenAlex's scheme `T` is the topic letter). Researcher,
work, community, path and venue evidence IDs are not references, so the count is not "number of
non-topic evidence IDs". Report fields (all defaulted, trailing, source-compatible):
`unrecognisedTopicReferences` (sum over the run's decoded records, distinct within a record),
`unrecognisedTopicSample` (the smallest 20 distinct, sorted, each shown quoted and escaped and cut to 80
characters; `S3VectorsRunLoader.MaxTopicSample`, `MaxTopicSampleChars`) and `topicTruncatedRecords`
(records cut at 16 topics; the full list stays in `evidenceIds`). **They are flags, not rejects:**
they are not in `rejected` or `rejectedTotal`, do not count against `storage.vector_max_rejects`
and never block the pointer. They are not written to the RunLedger (no record version bump): the
ledger holds outcome and failure state, and the flags are a data-quality property of the run that
the report carries to the operator; adding them would change two stored record versions for no
decision the ledger makes. Reading the flags needs the report of the load (or a rerun, which is
idempotent).

## S3 Vectors indexes: the exact spec Terraform must create (D-39 item 4)

Nothing in this module creates an index. The loader and the reader only VERIFY them
(`VectorIndexGuard.verify`); a missing index is `StorageError.IndexMissing`, naming the expected
index. infra-engineer creates all five per (environment, runScope) in Phase 12, in the vector
bucket of `stores.vector_bucket` (one bucket; the index name and the claim keep the scopes and
environments apart). The checked statement is `VectorIndexSpec.of(layout,
indexType, model)`; `VectorIndexSpec.all(layout, model)` lists the five.

| Property | Value |
|---|---|
| Name | `<index type>-<environment>-<runScope>`: `researcher-profile-v1`, `collaboration-community-v1`, `paper-abstract-v1`, `collaboration-path-v1`, `topic-institution-summary-v1`, e.g. `researcher-profile-v1-dev-bounded` (3 to 63 characters of a-z, 0-9, `-`, `.`) |
| Data type | `float32` |
| Dimension | `models.embedding_dimension` (core `Settings.embedding`), 1 to 4096 |
| Distance metric | `models.embedding_distance_metric`: `cosine` or `euclidean` |
| Non-filterable metadata keys | exactly `evidenceIds`, `textHash` (everything else, including `topicIds` and `topicIdsTruncated`, stays filterable) |
| Tags (the claim) | `scholarchain:claim-version = s3v-index-scope-v1`, `scholarchain:environment = <dev or staging>`, `scholarchain:run-scope = <bounded or full>`, `scholarchain:index-type = <the index type above>` |
| Index mode | open question (ENHANCED for pre-filtering; depends on the bucket's creation date) |
| Encryption | open for infra-engineer (SSE-S3 or KMS) |

Dimension, metric and the non-filterable keys are immutable once the index exists, so a mistake is
a new index, not an edit. The runtime roles need `s3vectors:GetIndex` and `s3vectors:QueryVectors`
(reader) and `dynamodb:GetItem` on the RunLedger table (the reader's shared-pointer read), and
additionally `s3vectors:PutVectors`, `GetVectors`, `ListVectors` (loader). The reader role needs no
write, create or delete action.

Reader IAM, to be verified by infra-engineer in Phase 12: the reader's queries always carry a
metadata filter and `returnMetadata`. The QueryVectors API reference
(https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_QueryVectors.html, read
2026-10-28) states: "If you specify a metadata filter or set `returnMetadata` to true, you must have
both `s3vectors:QueryVectors` and `s3vectors:GetVectors` permissions. The request fails with a 403
Forbidden error ... without the `s3vectors:GetVectors` permission." So, per that page, the reader
role also needs `s3vectors:GetVectors` on the five indexes. That is a read-only action; it is not
verified against a live account here (no AWS calls were made).

## S3 Vectors read side (S4c)

`ExecutorVectorQueryPort.open(executor, pointers, admin, layout, keys, bounds)` is the only way to
get a `VectorQueryPort`. Its parts are read-only by type: a `VectorQueryExecutor` bound to a
`ReadOnlyVectorConnection(VectorReaderCredential)`, a `VectorPointerReader`
(`DynamoVectorPointerReader`: `get` only) and the describe-only `VectorIndexAdmin`. A writer
credential, a `VectorWritePort` or a writer connection does not type-check there (compile-fail
tests in `scholarchain.consumer.VectorReadOnlySeparationSpec`).

- **Open** reads the shared pointer once (no pointer: `NoCurrentRun`), then verifies all five
  indexes once against the expected (environment, runScope) and the pointer's model (missing index,
  missing or foreign claim, wrong dimension or metric: refused). On any refusal there is no port and
  **zero vector queries were sent**.
- **Distance contract**: every served `VectorHit.distance` is finite and >= 0 (smaller is nearer),
  whatever the executor returned. A finite distance in `(-1e-9, 0)` is float noise (an exact cosine
  match computes to -2.2e-16) and becomes `0.0` (`VectorDistance.NoiseTolerance`); NaN, infinite or
  a distance of -1e-9 or lower is a malformed hit, dropped and counted in `dropped.malformed`. The
  in-memory cosine distance is clamped to [0, 2].
- **Pinned**: the port serves the run it opened on and never refreshes. Services must open a new
  port after every completed load (D-33 item 4); the old port then finds nothing of the new run
  (never a mix).
- **Query** (`VectorQuery`): `documentType` (routes to the index through `VectorIndexType`; an
  unknown one is refused), `queryVector`, the core `EmbeddingModelIdentity` it was made with
  (refused unless it equals the pointer's model), `topK`, optional `entityId`, optional `window`,
  optional `topicIds` (any-of, at most 16, each a topic ID, distinct; only researcher-profile,
  paper and topic).
- **Filter model** (allowlist, typed): `runId` (always, the pinned run), `documentType`, the pinned
  model's ID and version, `entityId`, `windowKey` (windowed types only), `topicIds` (types that cite
  topics only). Rendered as `{"$and": [{"runId": {"$eq": ...}}, ...]}` with the values as JSON
  strings; a topic any-of is one clause `{"$or": [{"topicIds": {"$eq": ...}}, ...]}`. The service
  evaluates `$eq` against a list value as "any element matches", and each compared value counts one
  constraint (the service allows 100 on an ENHANCED index):
  https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-vectors-metadata-filtering.html (read
  2026-10-29). A vector whose list was cut (`topicIdsTruncated`) matches only on the IDs it kept.
  There is no free-form filter.
- **Defensive drops**: a returned vector whose stored `runId`, model, document type, entity or
  window is not what was asked for, or whose metadata is unreadable, is dropped and counted in
  `VectorQueryResult.dropped`. A non-zero count is a defect to investigate.
- **Bounds**: `topK` is 1 to the configured `query.max_vector_limit` (`VectorQueryBounds`), which
  can never exceed the service limit of 10,000 per QueryVectors request; results come at most 100
  per page from the service (the real adapter pages).
- **Uncovered window (D-40 item 4)**: a well-formed `window` that is not in the pinned run's window
  set is refused with `StorageError.WindowNotServed(window, runId, servedWindows)`, the same typed
  result the graph read port uses, with **zero vector queries sent**. It is not an empty answer. A
  malformed window or a window on a paper or topic stays `InvalidArgument`.
- **Result**: `VectorHit(key = summaryId, distance as returned, compact metadata, textRef =
  KeyLayout.summaryText(summaryId))`. The S3 load writes the text object and the vector loader
  advances the pointer only when every served summary has it, so `textRef` resolves.
- Fake: `InMemoryVectorQueryExecutor` applies the documented semantics (pre-filter, order by
  distance by the configured metric, topK, filterable keys only). Simplifications: exact search,
  cosine distance `1 - cosine similarity`, Euclidean as the plain L2 norm, no paging.

## Phase 10 additions for the API (work order 10-0s)

No new DynamoDB table, S3 bucket, index or IAM action. Everything below uses the existing
`evidence-bundle` and `query-session` tables and the Neptune read endpoint.

### Evidence index: evidence ID to bundle (P-4)

`EvidenceBundles.record` now also writes one write-once **index item** per evidence ID of the bundle,
into the same `evidence-bundle` table (`EvidenceIndex`, `dynamodb/EvidenceIndex.scala`).

| Part | Value |
|---|---|
| Partition `bundleId` (the table's own partition attribute) | `evidx#v1#<evidenceId>`; a real bundle ID is `evb:v1:<hex>`, so it cannot collide with a bundle item or the scope item `scholarchain-target` |
| Sort `sk` | `bundle#<bundleId>` |
| Attributes | `recordVersion = dynamodb-evidence-index-v1`, `runScope`, `environment`, `evidenceId`, `targetBundleId` (the pointer), `queryId`, `originSessionId`, `evidenceType`, `evidenceList` (`graph` or `semantic`), `position`, `itemHash`, optional `textHash` |
| Size | a few hundred bytes; no text and no copy of the item (the provenance and compact content are read from the bundle) |
| TTL | **none**, the same as the bundle item they point at (audit). Visibility is decided at read time by the retention of the recording session |
| Write | `PutItem` with `attribute_not_exists` on the key; same item again is `Unchanged`, a different item under the key is `ConflictingContent` (nothing overwritten). Written after the bundle item and on every repeat of `record`, so a crash in between is repaired by a rerun |
| Bound | at most `EvidenceIndex.Bounds.MaxBundlesPerEvidence` (32) bundles per evidence ID. The 33rd bundle is refused with `TooLarge` before any write (a bundle without a reachable index would leave cited evidence unservable). The check is a read before the writes, so concurrent recorders can overshoot; reads accept up to 64 items and fail closed beyond that |

One item per (evidence ID, bundle), not one per evidence ID: an evidence ID is content-derived, so
the same ID appears in bundles of different queries, sessions and principals. A first-bundle-only
index would resolve the second principal's lookup to the first principal's bundle and could not be
scoped to the caller.

Read: `EvidenceIndex.get(store, objects, ledgerLayout, keyLayout, evidenceId, principal, now)` returns
`EvidenceLookup.Found(EvidenceView)`, `Expired(bundleId, sessionId)` or `NotFound`. It lists the
pointers of the evidence ID (a Query of one partition), keeps those whose recording session has the
caller's principal, serves the first one with a live session (`expiresAt > now`) through
`EvidenceBundles.load` (S3 object size and SHA-256, bundle ID and record all checked) and checks the
item at the indexed position against the indexed ID and `itemHash` (`IntegrityFailure` otherwise).
`Expired` is only ever returned to the owner of an expired session; a pointer whose session item is
gone, and every pointer of another principal, read as `NotFound`. `EvidenceIndex.bundlesOf` lists
the raw pointers (operators and tests).

Reader IAM: **no change.** The runtime role already holds `dynamodb:GetItem`, `Query`, `PutItem` and
`UpdateItem` on the `evidence-bundle` table (integration contract section 7.1); the index uses Query
(partition read) and the conditional PutItem. Retiring bundles is a deletion plan a human approves;
it must retire their index items (`evidx#v1#...` partitions) with them.

### `coauthors-page-v1`: a keyset cursor for neighbours (P-5)

`GraphReadPort.coauthorsPage(CoauthorsPageQuery(researcherId, window, limit, cursor))` returns
`CoauthorPage(rows, next)`.

- Template `coauthors-page-v1` (`GraphQueryText.CoauthorsPage`): constant text; the same run-pinned
  filters and columns as `coauthors-in-window-v2`; `id(c) > $after`, `ORDER BY id(c) ASC`,
  `LIMIT $fetchLimit`. Parameters: `researcherId`, `window`, `after`, `fetchLimit` (limit + 1, the
  extra row only says a next page exists), `runId`. Nothing is ever built into the text.
- Total order: the coauthor researcher ID (unique per researcher and window, so no tie-break).
  `$after` is always bound: the first page binds the empty string, which sorts before every
  researcher ID (openCypher fails on a parameter that is not supplied, so "absent" would need a
  second template text).
- `limit` is 1 to `GraphQueryLimits.MaxResults` (100); a window the pinned run does not serve is
  `WindowNotServed`; both are refused before any query.
- Cursor (`CoauthorCursor`): opaque `cc1.<base64url(JSON)>.<32 hex>`; carries the run, window,
  researcher and last key. The hex is an integrity check, not a secret. A cursor issued for another
  run, window or researcher, a cut or edited cursor, or an invented one is `InvalidArgument` (the
  text never echoes the cursor), with zero queries. A forged cursor cannot widen access: the
  fields are compared with the request and the pinned run, and `after` is only a bound parameter.
- The decoder refuses rows that are not strictly ascending or not after the cursor, and more than
  `limit + 1` rows.
- `InMemoryGraphQueryExecutor` implements the same order and keyset semantics.
- **Public type change:** `GraphReadPort` gained `coauthorsPage` with a default that refuses
  (`InvalidArgument`), so fakes in other modules still compile. `ExecutorGraphReadPort` overrides it.

### Session as the job (P-2, P-3)

A `QuerySession` is the job: job ID = session ID `qs:v1:...` (derived from principal and
Idempotency-Key). The query ID is a different, per-incarnation ID `qi:v1:...`
(`SessionRecord.queryId`; see "Query ID to session" below). `SessionRecord.phase` maps the status to `JobPhase`: `Queued` (RECEIVED, no stage
yet), `Running` (RECEIVED with a stage, or PLANNED), `Completed` (ANSWERED; `answer.location`),
`Failed` (FAILED; `failureCode`, a code token).

New: `SessionRecord.stage` (core `QueryStage`) and `SessionRecord.updatedAt` (epoch seconds), and
`QuerySessions.recordStage(store, layout, current, stage, now)`.

- Allowed on RECEIVED or PLANNED only; the status does not change, the version moves by one.
- Monotonic: a stage must come strictly after the recorded one in `QueryStage` order (RESOLVE, PLAN,
  RETRIEVE, SYNTHESIZE, VERIFY); an earlier stage is `InvalidArgument`; the recorded stage again is
  `AlreadyApplied` with no write; skipping a stage forward is allowed. A final session refuses it.
- Every transition (`recordStage`, `recordPlan`, `recordAnswer`, `recordFailure`) is one
  version-match conditional update that also sets `updatedAt = max(now, last change)`, so it never
  moves backwards. The final states accept nothing further (`InvalidArgument`).
- A stale writer gets `StaleState`. A repeat of a change that did apply is `AlreadyApplied`, judged
  by status, version and references only: `updatedAt` is ignored, because a retry after a lost
  acknowledgement has a later clock. Inside one call `RetryingDynamoStore` recognises it as before.
- `PlanRef` now also records `operations` (core wire names) and `windows` (`YYYY-YYYY`), so
  `/v1/explain` can say what was asked without the question text. Items written before these
  attributes existed still read, with empty lists and no stage.

`/v1/explain/{queryId}` first resolves the query ID to the session
(`QuerySessions.lookupByQueryId`, below), then reads the same items by session ID: `QuerySessions.get` (principal for scoping, plan
reference with hash, versions, limits, run, operations and windows; answer reference with bundle,
hash, location, verification, prompt and model versions; timestamps), `QueryAudits.getAudit` (stages
with latency, retries, tokens, model, prompt and schema versions; evidence IDs; metric versions;
graph run; verification status and counts; abstention reason; answer hash) and
`EvidenceBundles.load(answer.bundleId)` (score and attributes per evidence item). Principal scoping
is the caller's check on `SessionRecord.principal`; `getAudit` does not check it. The audit item has
the session's TTL, so explain for an expired session is not available (the bundle and the answer
object remain).

### Query ID to session: the query reference item (Phase 11, S-6)

The incarnation query ID `qi:v1:...` is a one-way hash of (session ID, `createdAt`), so
`GET /v1/explain/{queryId}` needs a way back to the session. `QuerySessions.begin` writes a
write-once **query reference item** into the `query-session` table (`QueryRef`,
`dynamodb/QueryRef.scala`). No new table, index or IAM action: the table's keys are free strings.

| Part | Value |
|---|---|
| Partition `sessionId` (the table's partition attribute) | the query ID `qi:v1:<hex>`; it cannot equal a session ID (`qs:`) or the scope item |
| Sort `sk` | `query-ref#v1` (session item: `session`; audit item: `audit#v1#<createdAt>`) |
| Attributes | `recordVersion = dynamodb-query-ref-v1`, `targetSessionId`, `createdAt`, `expiresAt`, `runScope`, `environment`; nothing else |
| TTL | `expiresAt`, equal to the session's, so both expire together |
| Write | one conditional put (`attribute_not_exists`), after the session put. Same item = `Unchanged`; a different item under the key = `ConflictingContent`, never replaced |
| Write cost | one new incarnation: 2 conditional puts (session + reference) instead of 1. Re-ensure on later paths (below): one `GetItem` when the reference exists (no write), one conditional put only when it is missing. Reads for explain: 2 `GetItem` (reference, session) + 1 for the audit |

Crash or transient failure between the two writes: the query is not blocked. The session exists,
the job works by session ID, and only `explain` by query ID says not found for that incarnation
until the reference is repaired.

Repair (P2-M1, S-8). A client retry gets a new request ID, so repair cannot depend on reusing the
request ID. The reference is re-ensured (`GetItem`; one put-if-absent only if missing) on every
path a query passes after `begin`, with any request ID: a `Replay` of a live session,
`recordAnswer`, `recordFailure`, and a lost-acknowledgement `Started`. `QueryRefs.ensure(store,
layout, record)` can also be called at any time.

Visibility (storage has no logger, so the outcome is data). `Begun.queryRef` (both `Started` and
`Replay`) and `Transition.queryRef` (set by `recordAnswer` and `recordFailure`; `NotChecked` for the
other transitions) are a `QueryRefStatus`: `Present`, `Written` (this call wrote or repaired it),
`NotWritten(reason, transient)` or `NotChecked`. `queryRef.warning: Option[String]` is `Some` when
the reference is not known to be stored: callers log or count it; the call still succeeds, and
`explain` may be 404 until a later call repairs it. The field is in a second parameter list, so
`case Begun.Started(rec)` and `Transition.Applied(rec)` patterns and equality are unchanged.

Failures: in `begin`, a transient store failure on the reference is `Started` with
`NotWritten(_, transient = true)`; an integrity, scope or size failure (including a different item
under the key) is still `Left`. On a `Replay`, `recordAnswer` and `recordFailure` the session change
is already committed (or the stored answer is wanted), so every reference failure there, including a
conflicting item, is reported as `NotWritten` and never as `Left`. A different existing item is never
replaced.

Read API for services: `QuerySessions.lookupByQueryId(store, ledgerLayout, queryId, now):
Either[StorageError, QueryLookup]` with `QueryLookup.Live(record, audit)` (audit from `getAudit`,
`None` while not final), `Expired` and `NotFound` (404 both). A malformed ID, a legacy `qs:` ID or
any other text is `NotFound` with no store call. It verifies the reference item, its scope, and that
`QueryId.forIncarnation(session.sessionId, session.createdAt) == queryId` and that the TTLs agree
(`IntegrityFailure` otherwise). The principal check on `record.principal` stays with the caller.
Retiring sessions by TTL needs no cleanup: references expire with them.

### Runtime key layout without a raw bucket (work order 10-1s)

`RuntimeKeys` (`s3/KeyLayout.scala`) is the key layout a runtime service needs, built from core
`DataPlaneSettings` (curated and artifact buckets, no raw bucket) plus the configured environment and
scope: `RuntimeKeys.from(data, environment, runScope): Either[StorageError, RuntimeKeys]` (the two
buckets are checked here). Design (a), a separate type: the zones are the enum `RuntimeZone`
(`SemanticContext`, `Reports`, `Runs`), so a raw, curated, graph or logs key cannot be written against
it and the compiler refuses it (pinned with `assertDoesNotCompile`). It offers `bucketFor`,
`runPrefix`, `runScoped`, `stable`, `summaryText`, `evidenceBundle`, `answer(name)`
(`reports/env=<env>/answers/<name>`) and `scopeMarker`. The batch `KeyLayout` extends it, so a
`KeyLayout` can be passed wherever `RuntimeKeys` is wanted, and the runtime layout delegates to the
same code, so keys are byte-identical (`RuntimeKeysSpec` pins this per zone, environment and scope).
Bucket naming stays configuration: under C-1 (a bucket per environment and scope) each service gets
the curated and artifact bucket of its own scope, and nothing here derives a bucket name.

Read-side consumers now take `RuntimeKeys`: `VectorQueryPort`, `EvidenceBundles`, `EvidenceIndex`,
and `TargetScope.read/verify/verifyOrClaim` (an overload taking `RuntimeKeys` and `RuntimeZone`).
Callers that pass a `KeyLayout` compile unchanged. For rag: `PipelineStores.keys` and
`ObjectStoreAnswerArchive(objects, keys)` can change their type from `KeyLayout` to `RuntimeKeys`
(source compatible for callers), and `keys.stable(StorageZone.Reports, "answers", name)` becomes
`keys.answer(name)`; services then passes `RuntimeKeys.from(...)` instead of an external `KeyLayout`.

## Tests

`sbt storage/test` runs every suite against local fakes. No suite here needs AWS.

## Neptune adapters (Phase 12, A4)

Package `scholarchain.storage.aws`. No code outside `storage` names the AWS SDK.

- **Read side.** `NeptuneAdapters.reader` builds a `SdkGraphQueryExecutor` over a `NeptuneQueryWire`
  (the one call `ExecuteOpenCypherQuery`, SigV4-signed by the SDK, `https://<host>:<port>` from
  `SCHOLARCHAIN_NEPTUNE_ENDPOINT`). It takes a `ReadOnlyGraphConnection`; a writer connection does not
  type-check. It sends only the constant template text and the parameter JSON of a `RenderedQuery`,
  and refuses (before any call) a text that does not start with `MATCH` or holds a write clause.
  `NeptuneAdapters.openReadPort` opens the existing `ExecutorGraphReadPort` over it (scope check and
  pinned run). Reopen it after each completed load.
- **Loader side.** `NeptuneAdapters.loader` builds a `SdkGraphTarget` (a `CredentialedGraphTarget`)
  over a `NeptuneLoaderWire` (query, `StartLoaderJob`, `GetLoaderJobStatus`; no cancel, list, delete
  or reset). The scope claim is one `ScopeClaim` node and the pointer one `RunPointer` node, both with
  a fixed `~id` (`NeptuneStatements`). The pointer advance after the first is one statement,
  `MATCH ... WHERE id(p) = $pointerId AND p.generation = $expectedGeneration SET ...`. Node and
  relationship data go only through the bulk loader: the changed records of a batch are staged as
  `BulkLoadPlan` CSV files under a prefix named by the batch's content hash, then loaded
  (format `opencypher`, mode `NEW`, parallelism `MEDIUM`). `inventory` pages by ID and reports
  per-property value hashes.
- **Retries.** One wire attempt per call (the SDK's retries are off). Wrap the target once with
  `NeptuneAdapters.retrying`; the read port has its own bounded policy. A bulk-load job still running
  after the poll bound is an `IntegrityFailure`, not `Transient` (a retry would start a second job).
- **Tests.** `NeptuneModelWire` models the data API over the in-memory graph, so the read and write
  contract suites run against the real adapter code in `sbt check`. `NeptuneLiveSpec` (a serial
  scenario on an empty test cluster) and `NeptuneReadLiveSpec` are `RequiresAws` and opt-in
  (`LiveAwsConfig.neptune`); see their scaladoc.

## SQS, Titan and the secret source (Phase 12, A5)

Package `scholarchain.storage.aws` (queue, secret) and `scholarchain.storage.modelcall` (Titan). One
wire attempt per call everywhere; the `Retrying...` decorators are the only retry layer.

- **Work queue.** `SqsAdapters.workQueue` builds `SqsEmbeddingWorkQueue` over an `SqsWire` (five calls:
  `SendMessageBatch`, `ReceiveMessage`, the acknowledgement `DeleteMessage` of a received receipt,
  `ChangeMessageVisibility`, `GetQueueAttributes`). The queue is a Terraform standard queue; the URL is
  `stores.embedding_queue_url`. Messages are the 8 KiB work items, never the text. A standard queue
  keeps no memory of earlier calls, so the same work sent twice is two messages (the consumer is
  idempotent); a repeat inside one call is sent once. `verify()` checks the queue's visibility
  timeout and redrive policy against the configuration. Redrive to the dead-letter queue is the
  queue's own; nothing is ever purged. `release` costs the message one receive, so release only what
  was not processed. Contract capabilities `PendingDedupe` and `StrictReceipts` are not declared.
- **Titan.** `TitanTextEmbedder.fromConfig` implements the core `TextEmbedder` over `InvokeModel`
  (body `inputText`, `dimensions`, `normalize: true`). The answer must have exactly the configured
  dimension, finite values and unit length. `TextEmbedderContract` is the storage-side contract.
- **Anthropic `thinking` field.** `BedrockLlmPort` sends it only for `anthropic.` and
  `<geo>.anthropic.` model IDs, never for Nova.
- **Secrets.** `SecretsAdapters.fromConfig` builds a `SecretSource` (`GetSecretValue` by ARN only). The
  value is a `SecretValue` that never prints; no cache here.
- **Live specs** (`SqsWorkQueueLiveSpec`, `TitanLiveSpec`, `SecretsLiveSpec`) are `RequiresAws`, opt-in
  (`SCHOLARCHAIN_LIVE_SQS`, `_TITAN`, `_SECRETS`) and not run by `sbt check`; see their scaladoc.

## Loader entry points (Phase 13, 13-S1)

Package `scholarchain.storage.cli`. Three `main` classes, one per ECS loader task (contract C-7).
Each reads its configuration only through the core loader (`ConfigLoader.loadFromSystem`), takes one
argument, `--output-root s3://<bucket>/<prefix>/run=<run dir>` (Spark's run directory), builds the
real adapters from the default credentials chain, and exits with a code from `LoaderExit`.

| Role | Class | Loads | Reads Parquet tables |
|---|---|---|---|
| `graph` | `scholarchain.storage.cli.GraphLoaderMain` | `neptune.json` into Neptune (bulk load, role `stores.neptune_bulk_load_role_arn`) | yes |
| `run` | `scholarchain.storage.cli.RunLoaderMain` | `s3.json` into ordinary S3, then `dynamodb.json` into the RunLedger; `--with-summary-texts` also writes the summary texts | only with the flag |
| `vector` | `scholarchain.storage.cli.VectorLoaderMain` | `s3vectors.json` into the five S3 Vectors indexes through Titan | yes |

Exit codes: 0 ok (also an unchanged rerun), 2 configuration (keys only), 3 usage, 4 adapters, 5
refused, 6 transient outlasted the bound (rerun is safe), 7 stale (another load moved the pointer:
one load per scope at a time), 8 this build links no reader (not reachable in this build; the code
stays defined so nothing renumbers), 9 unexpected (class name only), 10 the load succeeded but its
ledger record was not written (rerun is safe). Output lines carry run IDs and counts only.

`AwsLoaderAdapters.tableReader` returns a `ParquetGraphRowSource` (package
`scholarchain.storage.tables`) over the S3 client the adapters built, with one bounded retry layer.
It reads Spark's snappy Parquet tables through the S3 object port only (no Hadoop file system, no
`s3a`, no local file):

- Listing under `<root>/<table.path>/`: only `part-*.parquet` files are read; `_SUCCESS`,
  `_RUN_SUCCESS` and `.crc` files are ignored; any other object is refused. For a partitioned table
  the files sit below `<column>=<value>/` directories in the manifest's column order, and the column
  is added to every row, last, as a string restored (percent-decoded) from the directory name. A
  file that also holds that column, an empty, undecodable or Hive-null value, or an unexpected
  level is refused.
- Types: string (UTF-8, strict), int32, int64 (beyond 2^53 refused, never rounded), float, double,
  boolean, nested struct, LIST (3-level and legacy 2-level), MAP with string keys (object; a
  duplicate key is refused). Absent optional fields are JSON null. INT96, decimals, timestamps,
  dates, narrow integers, binary without the string annotation and fixed-length binary are refused.
- Codecs: SNAPPY and UNCOMPRESSED only. snappy-java extracts its native library to `java.io.tmpdir`
  (the writable `/tmp` of the ECS task) on first use; nothing sets a system property.
- Bounds (structural constants in `ParquetBounds.Default`, no configuration key; backlog item for a
  core `storage.table_read_*` section): 2,000,000 rows per table, 256 MiB stored bytes per table,
  10,000 objects per table path, 64 MiB per part file (and the store's own `maxObjectBytes`),
  512 MiB declared uncompressed bytes per part file. After the last file the row count must equal
  the manifest's `rowCount`. Refusals are `StorageError.Invalid` or `TooLarge` (exit 5) with fixed
  texts that name the table and never a data value; a store fault stays `Transient` (exit 6).

The vector loader uses an in-process embedding queue; it does not read `stores.embedding_queue_url`.

## Laptop vector load, hold-out, priority list and request budget (Phase 15, D-07)

The Titan Text Embeddings V2 quota is 60 requests per minute for the whole account and cannot be
raised, so embedding at scale does not run inside a paid session.

Options (all off by default; without them every loader behaves as before):

| Flag | Entry points | Meaning |
|---|---|---|
| `--max-requests-per-minute <1..6000>` | `VectorLoaderMain`, `EmbedderMain` | Per-process token bucket in front of Titan, no burst, a slot every `60000/n` ms. Every attempt takes a slot, retries included. A slot more than 60 s away is refused with a `Transient` error and no call. It is per process: give each embedder task its share (13 for 4 tasks). |
| `--holdout-modulus <2..1000000>` | `VectorLoaderMain`, `EnqueueMain` | A record is held out when `sha256(vectorKey)`, first 8 bytes unsigned, mod `m` is 0. The loader and a plain enqueue leave them out. |
| `--only-holdout` (with `--holdout-modulus`) | `EnqueueMain` | Enqueue exactly the held-out records (experiment C). The two sides partition the run. |
| `--only-keys-file <path>` | `VectorLoaderMain`, `EnqueueMain` | Only the vector keys in the file (UTF-8, one key per line, `#` comments, at most 5000 keys, 256 characters each, 1 MiB). Keys that name no record are counted (`allowlistUnmatched`). Combined with a hold-out, a record must pass both. |

The reports print `deselected=` and `allowlistUnmatched=`; the vector loader also prints
`budget maxRequestsPerMinute=...` and, after the load, `budget budgetWaits=... budgetWaitedMs=...
budgetRefused=...`.

Outside ECS and the VPC the vector loader needs only public endpoints: S3 (run tables and summary
texts, read only), DynamoDB (pointer and ledger), S3 Vectors, and Bedrock Runtime `InvokeModel`.
It makes no Neptune, SQS or Secrets Manager call (the in-process queue is used). Credentials come
from the SDK default chain; on a laptop use the `aws configure export-credentials` wrapper
(`docs/agent-runs/phase-12/spike-runbook-part-b-nova.md`). Environment variables (core
configuration keys): `SCHOLARCHAIN_ENV`, `SCHOLARCHAIN_RUN_SCOPE`, `SCHOLARCHAIN_AWS_REGION`,
`SCHOLARCHAIN_AWS_ACCOUNT_ID`, `SCHOLARCHAIN_RAW_BUCKET`, `SCHOLARCHAIN_CURATED_BUCKET`,
`SCHOLARCHAIN_ARTIFACT_BUCKET`, `SCHOLARCHAIN_VECTOR_BUCKET`, `SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX`,
`SCHOLARCHAIN_EMBEDDING_MODEL_ID`, `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION`,
`SCHOLARCHAIN_EMBEDDING_DIMENSION`, `SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC` (the model values must
equal the ones the first session used, or the loader re-embeds), and optionally
`SCHOLARCHAIN_VECTOR_MAX_REJECTS` (default 0) and `SCHOLARCHAIN_RUNTIME_STAGE_TIMEOUT_MS` (default
30000, the per-call timeout).

The load is resumable: an index entry with the same key, model ID and version, and metadata is
skipped, so a rerun, or a full load after a priority load, embeds only what is missing. A crash
loses at most the embeddings of the put batch in flight (at most 500 vectors).

### The keys file may be an S3 object (storage-s8)

`--only-keys-file` takes a local path or an `s3://bucket/key` URI (the Fargate task reads it with its
own S3 role, at most 1 MiB and 5000 keys, the same format). An unusable file exits 3 with a fixed
text that never repeats the URI or a key.

## Local-run vector load from a laptop (P16-V2-S1): `LocalVectorLoadMain`

Loads the semantic summaries of a Spark run that sits on the LOCAL disk into the five S3 Vectors
indexes, with Titan Text Embeddings V2, using the caller's own AWS credentials. It is not the ECS
loader: no DynamoDB ledger, no run pointer, no ordinary-S3 text check (open issue: readers that
serve through the shared pointer do not see these vectors). It calls only Bedrock `InvokeModel`
and S3 Vectors (`GetIndex` x5, `PutVectors`).

- Reads `load-manifests/s3vectors.json` and `semantic/summaries` through the S3 loader's own
  manifest reader, load gate and strict decoder. A locally written run names a `file:///` root, which
  the S3 gate cannot take: the root is mapped, in memory only, to `s3://local-run/run=<id>`.
- Rate: 55 requests per minute fixed (`--max-requests-per-minute`, 1..55; the Titan quota is 60 and
  there is no override flag). Each attempt takes a slot.
- Cost (ledger-wide, P16-V2-S2): the USD 0.50 cap (`--max-cost-usd`, default and maximum 0.50) is
  checked against the persistent spend ledger (below), so it covers EVERY activity (this load, the
  retrieval) and EVERY output directory. Pre-flight: spent so far + the estimate of what is still to
  do (Titan tokens at chars/3, S3 Vectors PUT with the per-PUT minimum, one month of storage, the
  planned retrieval queries) must be at most the cap, else exit 5 with no AWS call. Mid-run: every
  Titan answer reports its billed tokens (an answer the embedder refuses is billed too, and counts:
  its count, or the estimate when it has none); before each call the guard adds the next call's
  estimate to everything already spent and stops (flushing the vectors already embedded) when that
  would pass the cap.
- Resume: `<out-dir>/ledger.jsonl` (append-only). A vector is skipped when a `put` line names the same
  index, key, text hash, embedding model ID and version. A crash re-embeds at most one put batch
  (`--put-batch`, default 20). Same command again = resume.
- Records: `rejected.jsonl` (decode, metadata, embed, put, integrity), `retries.jsonl` (stage, subject,
  attempt, reason, delay), `units.jsonl` (key, index, entity, window, text hash; no text),
  `summary.json`. Retries: at most 4 attempts, 1 s doubling to 8 s, transient faults only.
- Vector key = the run's `summaryId`, verbatim. Metadata: `documentType`, `entityId`, `windowKey`
  (windowed types only), `runId`, `snapshotId`, `sourceVersion`, `metricVersion`, `embeddingModelId`,
  `embeddingModelVersion`, `topicIds`, `topicIdsTruncated` (filterable); `evidenceIds`, `textHash`
  (non-filterable). No text in the metadata.
- Environment (core configuration keys; names only, never a credential): `SCHOLARCHAIN_ENV`,
  `SCHOLARCHAIN_RUN_SCOPE`, `SCHOLARCHAIN_AWS_REGION`, `SCHOLARCHAIN_AWS_ACCOUNT_ID`,
  `SCHOLARCHAIN_VECTOR_BUCKET`, `SCHOLARCHAIN_EMBEDDING_MODEL_ID`,
  `SCHOLARCHAIN_EMBEDDING_MODEL_VERSION`, `SCHOLARCHAIN_EMBEDDING_DIMENSION`,
  `SCHOLARCHAIN_EMBEDDING_DISTANCE_METRIC`, optional `SCHOLARCHAIN_VECTOR_MAX_REJECTS`; the AWS
  profile is the SDK's own (`AWS_PROFILE`).
- `--dry-run` builds no client, takes no lock and writes no file; it prints the profile name, Region,
  the credentials statement, counts per index, token and cost estimate, the price sources and their
  verification state, the PUT assumption, the spend ledger state and the projection, and the
  expected duration.

### Spend ledger, quota lock, credentials, prices (P16-V2-S2)

- Spend ledger `<repo root>/.ops/aws-spend/phase16-v2-spend.jsonl`. The default is ANCHORED at the
  repository root (searched upward from the working directory for a directory with `build.sbt` and
  `.git`; none found = refusal, no fallback). `--spend-ledger <file>` must be ABSOLUTE (a relative
  path is a usage error, exit 3). A LIVE run whose ledger file does not exist is refused (exit 5)
  unless `--new-spend-ledger` is passed (only for the first load, when nothing was spent); a dry run
  reports `existing=false` and the flag text without refusing. A cut-off last line is moved to
  `<ledger>.corrupt-<timestamp>` before the next record (a complete last line just gets its line
  break); the fragment is not counted. `SpendPaths` (`defaultLedger`, `defaultLock`,
  `resolveExplicit`, `resolve`) holds the logic.
  Append-only JSON lines, budget id `phase16-v2`, cap USD 0.50 (can be lowered, never raised). A line
  per charge: activity (`vector-load` | `retrieval`), kind (`titan-billed`, `titan-unusable-billed`,
  `titan-unusable-estimated`, `titan-reconciled`, `s3vectors-put`, `s3vectors-storage-month`), run
  dir, load key, tokens, calls, USD, timestamp. A directory ledger that billed more tokens than the
  spend ledger knows (a deleted or new spend ledger) is charged anyway and recorded once.
- Same load, second directory: the spend ledger remembers every output directory used for the same
  vector bucket, indexes and embedding model version. A NEW `--out-dir` for that load is refused
  (exit 5, also in a dry run); continue with `--resume-from <that dir>` (or `--out-dir <that dir>`).
  `--resume-from` makes that directory the working directory, so resume state is never split or
  copied. `--out-dir` and `--resume-from` together must name the same directory.
- Quota lock `<repo root>/.ops/aws-spend/titan-quota.lock` (`--quota-lock <absolute file>`): an exclusive OS lock
  (`FileChannel.tryLock`) held for the whole live run; a second live loader or retriever refuses with
  exit 5 and prints the holder. The OS drops it on exit or kill. Dry runs do not take it.
- Credentials: the AWS calls use the caller's own profile credentials (`AWS_PROFILE`). No role is
  assumed; the role in the summary is `intendedRole`, a provenance label only. The profile used is
  the admin SSO profile `scholarchain`, NOT least-privilege (docs/limitations.md section 10); the
  banner and `summary.json` record `awsProfile`, `leastPrivilege: false` and a note. A
  least-privilege profile would hold only: S3 Vectors `GetIndex` and `PutVectors` (and `QueryVectors` for the retrieval) on the one
  vector bucket and its five indexes, Bedrock `InvokeModel` on the one Titan model.
- Prices: `LoadPricing.RecordedUnverified` (us-east-1). Sources
  https://aws.amazon.com/bedrock/pricing/ and https://aws.amazon.com/s3/pricing/ . `verifiedOn` is
  `None` until a human compares every figure and writes the date; until then every banner says
  "prices UNVERIFIED - human re-check required". A configured Region other than the prices' Region
  is warned about. PUT assumption: each PutVectors call is billed for at least 131072 logical bytes
  (`LoadPricing.putMinBillableBytes`, applied in `LoadCost.putCallBillableBytes`, used by the
  estimate and by every put charge); the larger of the by-size and per-vector charge is used. The
  AWS documentation pages state limits, not prices.

### Running the load without an sbt process (the load takes about 3 hours)

From the repository root, once, to freeze the runtime classpath (sbt exits afterwards):

```
sbt -batch --error "export storage/Runtime/fullClasspath" > .ops/storage-classpath.txt
```

The file is one line of Windows paths separated by `;`. Git Bash passes such a string to `java.exe`
unchanged (checked with `-XshowSettings:properties`). Set the `SCHOLARCHAIN_*` variables and
`AWS_PROFILE`, then:

```
java -cp "$(cat .ops/storage-classpath.txt)" scholarchain.storage.cli.LocalVectorLoadMain --dry-run --run-dir <run dir> --out-dir <out dir>
java -cp "$(cat .ops/storage-classpath.txt)" scholarchain.storage.cli.LocalVectorLoadMain           --run-dir <run dir> --out-dir <out dir>
java -cp "$(cat .ops/storage-classpath.txt)" scholarchain.storage.cli.LocalVectorLoadMain           --run-dir <run dir> --resume-from <out dir>
```

Exit codes: 0 done, 5 refused (cap, lock, another directory on record), 6 a transient fault outlasted
the retries; run the same command again to resume. An agent shell cannot run the `$(cat ...)` form
(the project's command guard refuses command substitution inside quotes), so the agent check used
an argument file, which does the same: `-cp` and the classpath (forward slashes, quoted) in a file,
then `java @<file> scholarchain.storage.cli.LocalVectorLoadMain ...`.

## Graph count program for the S2 restore gate (storage-s8)

`scholarchain.storage.cli.GraphCountMain` counts nodes per label and edges per type of a Neptune graph,
read-only (reader role, `ReadOnlyGraphConnection`, closed parameterless `MATCH ... RETURN count(...)`
texts for every `NodeType` and `EdgeType` wire name, 16 lines). It first reads the graph's recorded scope
and current run pointer and refuses a graph of another scope or with no pointer (exit 5).

Output: `kind<TAB>label<TAB>count`, kind `node` or `edge`, nodes then edges in enum order, on stdout, or
to `--output s3://bucket/key` (conditional put, never overwrites). Messages go to stderr. Nothing is
written unless every count succeeded.

Flags: `--output`, `--query-timeout-seconds 1..120` (default 120), `--max-total-seconds 10..3600`
(default 1200). Exit codes: 0 done; 2 configuration (keys named; the writer role must not be set);
3 arguments; 4 reader or S3 client could not be built; 5 refused (wrong scope, no pointer, not a count,
output object differs); 6 transient fault or timeout outlasted the retries or the total budget;
9 unexpected.

Environment: `SCHOLARCHAIN_ENV`, `SCHOLARCHAIN_RUN_SCOPE`, `SCHOLARCHAIN_AWS_REGION`,
`SCHOLARCHAIN_AWS_ACCOUNT_ID`, `SCHOLARCHAIN_NEPTUNE_ENDPOINT`, `SCHOLARCHAIN_NEPTUNE_READER_ROLE_ARN`.
No bucket, table or model key is read.

## Priority keys program (storage-s9, D-09)

`scholarchain.storage.cli.PriorityKeysMain` chooses the vector keys to embed first in the S1 session and
writes them as a keys file for `--only-keys-file` / `start-loaders --vector-only-keys-uri`. It reads the
run's `semantic/summaries` table exactly as the vector loader does (manifest, load gate, declared row
count, strict decoder; rejected rows are counted, never selected) from `--output-root` (`s3://` or a
local run directory that holds `load-manifests/s3vectors.json`) and writes `--output` (`s3://bucket/key`
or a local file) with a `.sha256` sidecar. `--holdout-modulus` (default 11) is the loader's hold-out rule;
held-out keys are removed BEFORE the cap, so the file reaches its cap from keys the loader will embed.

The selection is the pure `PrioritySelector` under the versioned policy resource
`src/main/resources/scholarchain/storage/priority-keys-policy-v1.json` (venue/topic substring themes,
bucket quotas and scores, cap 1000). The keys file header (`#` lines) holds the policy version and
digest, run and snapshot IDs, table path and content digest, modulus, counts per document type and
bucket, matches per theme, held-out drops and unparsed profiles. The same input gives the same bytes.
Summary text is untrusted data: names, venues and topics are read only from their `source_<field>="..."`
literals, and every metric must occur exactly once outside them. A thin theme is not padded. Bounds:
declared row count, a 10-minute budget, at most 5000 keys. Exit codes as the other CLIs (0, 2, 3, 4, 5, 6, 9);
an existing output with other content is refused (exit 5). The keys are valid for exactly one run.
