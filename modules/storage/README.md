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
  shared pointer -> inventory every index -> decide -> embed and put in batches -> advance the
  pointer last, once. A refusal before the first put writes no vector and calls no embedder.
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
| Non-filterable metadata keys | exactly `evidenceIds`, `textHash` (everything else stays filterable) |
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
- **Pinned**: the port serves the run it opened on and never refreshes. Services must open a new
  port after every completed load (D-33 item 4); the old port then finds nothing of the new run
  (never a mix).
- **Query** (`VectorQuery`): `documentType` (routes to the index through `VectorIndexType`; an
  unknown one is refused), `queryVector`, the `EmbeddingModelIdentity` it was made with (refused
  unless it equals the pointer's model), `topK`, optional `entityId`, optional `window`.
- **Filter model** (allowlist, typed): `runId` (always, the pinned run), `documentType`, `entityId`,
  `windowKey` (windowed types only). Rendered as `{"$and": [{"runId": {"$eq": ...}}, ...]}` with the
  values as JSON strings; 2 to 4 constraints (the service allows 100 on an ENHANCED index). There is
  no free-form filter.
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

## Tests

`sbt storage/test` runs every suite against local fakes. No suite here needs AWS.
