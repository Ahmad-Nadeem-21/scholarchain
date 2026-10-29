# Phase 7 S4a (S3 Vectors): storage-engineer report

Assembled by the orchestrator from the subagent's final report (D-38). This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-28)

**Scope.** `find .` for files newer than `decisions.md` (edited just before dispatch), with `.git`, `target`, `artifacts`, `node_modules`, `.bsp`, `.metals` and `.bloop` pruned. It lists exactly the agent's 12 new files plus `manifest/LoadManifest.scala`. That file was mutated for probes P5 and P6 and then restored:
- its sha256 is `5fd2ca32aa5ab733d26de7749fc4ed0eb7c3c80a48139acdba9bf65302b29588`;
- the same value is recorded in `agent-report-12-storage-column-contract.md`, so it matches the earlier content independently of the agent's own baseline.

No constitutional, build, `.claude` or other-owner file changed.

**Checksums.** All 12 `sha256sum` values match the agent's final values:

| File (under `modules/storage/src/`) | sha256 |
|---|---|
| `main/.../vectors/VectorLayout.scala` | `abbd2cb475208cf6db170916657a74979142acf5050ee686c7ecdf0f739df165` |
| `main/.../vectors/VectorIndexAdmin.scala` | `186ab47303b6e5cf7a612e8aa68a29c7e1920306347256a0594c5b3c6aecbbc9` |
| `main/.../vectors/S3VectorsManifest.scala` | `978fb61889b9d56f3a67e52010b97a726c3b3985aaa2534d506602bc0475c20f` |
| `main/.../vectors/SummaryRecord.scala` | `249a8190ad0e069a4e359dea4ca1a9bb6049a40d69c91ed66cd9d95c67acc645` |
| `main/.../vectors/VectorMetadata.scala` | `a46d3be4e4c82325eb9e4c7556252f5532352fa8a31809cee0f45c3408619caf` |
| `test/.../vectors/VectorFixtures.scala` | `7b2ff1d1ea7b119d986c8eafc3f21ed555580f7b23a54ac2b25dcb44ffa150bc` |
| `test/.../vectors/VectorLayoutSpec.scala` | `c650eafa3a833fac7a04aacaabe6f7663db81efeec028a587c6413a591b11880` |
| `test/.../vectors/VectorIndexGuardSpec.scala` | `c84b1c60f8c9f66f6d31baabb7077a944b5f859aaececcab32a21b0c173e7059` |
| `test/.../vectors/S3VectorsManifestSpec.scala` | `74958944a8a71544987560712722129b8928174f3ae0e8184e9d58de7333d45b` |
| `test/.../vectors/SummaryDecoderSpec.scala` | `a0c0ed7a341ed9ac78350694103be63836001e41cda0390dd3904c69e21c36f1` |
| `test/.../vectors/VectorMetadataSpec.scala` | `d47349813e0d20a36603ddca82bdeb5434c9a53302a670289a4599d11fcc57b9` |
| `test/.../vectors/S3VectorsRunReaderSpec.scala` | `2f316cb348f8465562d376686f161028296728f61b73e8ebe0894e1ccddaaaff` |

**Other checks.**
- `grep` finds no `software.amazon` import and no `def delete|remove|drop|truncate` in `vectors/`.
- `tasklist` shows no `java.exe`.

## Agent's results (summary)

**Tests.** Every run used Temurin 17.0.20.1 and plain `sbt -batch`.
- The final run was `storage/scalafmtCheck storage/Test/scalafmtCheck "storage/testOnly scholarchain.storage.*"`. It exited 0 with 776 succeeded and 0 failed.
- About 100 of those tests are new. The agent's per-suite split does not add up to 100, and it says so.
- Earlier failing runs were the agent's own test bugs, and it fixed them. In one of them, `SourceCodePointGuardSpec` caught a raw U+202E that scalafmt had written into a new test.

**Index layout.**
- Each index is named `<index type>-<env>-<scope>`, for example `researcher-profile-v1-dev-bounded`.
- There are 5 index types, and all 20 composed names are distinct.
- Bucket and index names are validated against the current naming rules when the layout is built.
- The bucket comes verbatim from core `stores.vector_bucket`, so one bucket holds both scopes, separated by index name and claim (Q2).
- Document type to index type: researcher-profile goes to researcher-profile-v1, community to collaboration-community-v1, collaboration-path to collaboration-path-v1, paper to paper-abstract-v1, and topic to topic-institution-summary-v1.
  - Spark writes no institution summaries, so that index holds topics only.
  - Any other type is refused.

**Index scope claim.**
- `IndexScopeClaim` (`s3v-index-scope-v1`) is stored as four tags written at creation.
- The `VectorIndexAdmin` port offers only `describe` and a conditional `createIfAbsent`. It has no delete or tag update.
- `VectorIndexGuard` refuses:
  - a missing claim (TargetNotClaimed);
  - another environment, scope or index type (ScopeMismatch);
  - a partial or unknown claim (Invalid);
  - a mismatched dimension, metric or set of non-filterable keys.
- Dimension and metric come from `EmbeddingModelIdentity`, never from a literal.

**Manifest reader** (`s3vectors.json`, v3).
- It reuses the common gate: `LoadManifestReader.readHeader` and `LoadGate`.
- It pins every s3vectors key and refuses unknown keys.
- `overwrittenMetadataColumns` must include runId, snapshotId and sourceVersion.
- `metadataColumns` must equal the key-bound columns plus the overwritten columns.
- Exactly one table is allowed, pinned to `semantic/summaries` with `spark-semantic-summary-v2`. Paths stay confined to the run directory.
- A scope, status or marker refusal reads zero rows.

**Key model.**
- `summaryId` is used verbatim.
- The decoder also recomputes `ChunkId.of(...)` and `ContentHash.of(text)` and rejects a mismatching record (KeyMismatch, TextHashMismatch). The recomputed value is never stored.
- A duplicate `summaryId` refuses the whole run.
- The row count must equal the manifest's, with a cap of 1,000,000.
- Each rejected record carries a typed reason code.
- The schema is pinned to the 12 Spark columns.

**Metadata.**
- Filterable: documentType, entityId, windowKey, runId, snapshotId, sourceVersion, metricVersion, embeddingModelId, embeddingModelVersion.
- Non-filterable: `evidenceIds` and `textHash`.
- The 2 KB filterable and 40 KB total limits are enforced. Over-limit metadata is refused, never truncated.
- The text never goes into vector metadata. It stays in ordinary S3 (`KeyLayout.summaryText`).

**Filters.**
- Available: researcher, community and topic (through `entityId` on their own document type), year window (`windowKey`), and document type.
- Spark does not provide source, institution or paper year as columns, and the agent invented none.

**Service limits.** From the aws-docs MCP, retrieved 2026-10-28. The agent encoded them in `VectorLimits.Default`, with a test.
- Pages: `s3-vectors-limitations.html`, `s3-vectors-indexes.html`, `s3-vectors-buckets-naming.html`, `s3-vectors-vectors.html`, `s3-vectors-metadata-filtering.html`.
- Dimension: 1 to 4096.
- Metadata: 40 KB total, 2 KB filterable, 50 keys, 10 non-filterable keys.
- Requests:
  - 500 vectors per PutVectors or DeleteVectors call, and 100 per GetVectors call;
  - top-K up to 10,000;
  - 20 MiB payload;
  - per index, 1,000 requests/s and 2,500 vectors/s.

**Probes P1 to P12.** Each refusal was mutated, the affected suite failed with the named test, and the file was restored by sha256 (`SHA_IDENTICAL`).
- They cover:
  - the claim scope check (P1);
  - the reader scope gate (P2);
  - a missing claim (P3);
  - unknown keys (P4);
  - overwritten columns (P5);
  - path confinement (P6, both layers removed);
  - key verification (P7);
  - duplicate refusal (P8);
  - the 2 KB limit (P9) and the 40 KB limit (P10);
  - the document-type lookup (P11);
  - the bucket regex (P12).
- P7 and P8 were rerun alone, because P11 cascades into the decoder tests.

**Design-in for later steps** (nothing implemented):
- S4c:
  - `runId` is filterable;
  - `VectorLayout.pointerSortKey(t)` (`vector-pointer#<index type>`) reserves a per-index pointer in the RunLedger table of the same scope;
  - `VectorIndexGuard.verify` is the read-only scope check on open.
- S4b:
  - `VectorMetadata.overwrittenJson`;
  - the model ID and version stored per vector, for the skip decision;
  - the batch limits in `VectorLimits`;
  - `DecodedSummaries.rejected`.

**Risks.**
- The decoder has not yet been checked against real Spark Parquet: a null `windowKey`, the `evidenceIds` array, the `provenance` struct.
- `GraphRowSource` is reused as a generic row reader.
- There is no production Parquet reader yet. That is already in the Phase 12 backlog.

## Open questions from the agent (for the human, D-31 item 3a)

1. **Embedding model identity config.** Core has only `models.embedding_model_id`. The loader also needs the model version, dimension and metric. Should domain-engineer add these config keys, or does rag-engineer own the model identity?
2. **Buckets.** Keep one vector bucket per environment holding both scopes (the current design), or use a bucket per (environment, scope)? This relates to the D-12 Q3 bucket question deferred to Phase 12.
3. **Filters.** `evidenceIds` is non-filterable, so researcher, topic and community filters work only on their own document type. Accept this, or have Spark expose a compact filterable column?
4. **Index creation.** Done by Terraform (infra-engineer, with dimension, metric, non-filterable keys and the four claim tags), or by the loader with `mayCreate=true`?
5. **Index mode.** ENHANCED or CLASSIC, which depends on the bucket's creation date (docs: ENHANCED is the default from 2026-09-30).
