# Agent report 05: storage-engineer, A3 (S3 and S3 Vectors adapters)

Archived by the orchestrator from the agent's final report (2026-11-04; the agent was resumed once after a stall). Condensed. No AWS call, credential read or network was used. The live specs were not run.

**STATUS:** BLOCKED-ON, for marker freshness only (the phase-end gate).

## Files (all created; package `scholarchain.storage.aws`, because `NoRuntimeCreateSpec` forbids `software.amazon` in `vectors`)
- **Main:**
  - `AwsFailures.scala`;
  - `S3Wire.scala`: put, head, get and list;
  - `S3Translation.scala`;
  - `SdkObjectStore.scala`: `SdkObjectStore`, `RetryingObjectStore`, `S3Adapters.fromConfig`/`retrying`;
  - `S3VectorsWire.scala`: put, get, list, query, getIndex and listTags;
  - `S3VectorsTranslation.scala`;
  - `SdkVectorStore.scala`: the write port, the query executor, the describe-only index admin, and `VectorAdapters.writeSide`/`readSide`.
- **Test:**
  - `FakeS3Wire` and `FakeS3VectorsWire`;
  - `SdkObjectStoreContractSpec` and `SdkVectorContractSpecs`: the unchanged A1 contract suites over the real adapters on wire models;
  - `SdkObjectStoreSpec` and `SdkVectorStoreSpec`;
  - `LiveAwsConfig` and its spec;
  - the live specs `S3ObjectStoreLiveSpec`, `S3VectorsLiveSpec` and `S3VectorsQueryLiveSpec` (`RequiresAws`).

## Results
- `sbt -batch storage/test storage/scalafmtCheck storage/Test/scalafmtCheck`: 1279 succeeded, 0 failed. That is the 1198 baseline plus 81 additive tests. Both scalafmt checks `[success]`.
- The first targeted run had 2 failures, both in the agent's own test expectations; both were fixed.
- The confinement spec passed 5 of 5. No CR bytes. D-10: no existing message, route or wire text changed.
- Guard: `opaque-write-argument` on `javap`/`unzip` with variables; re-run with literal paths.

## Design points
- **Retries:** one wire attempt per call (`doNotRetry` asserted). S3 is wrapped once with `S3Adapters.retrying` (4 attempts). For vectors, the loader policy and the query port's bounded retry are the only layers. A6 adds none.
- **S3 conditional writes:**
  - a put uses `If-None-Match: *`;
  - a 412 gives Unchanged or ConflictingContent;
  - a 409 settles if the object is visible, and is Transient otherwise.
- **S3 content hash:**
  - sent as `x-amz-checksum-sha256`, and as `sc-content-hash` user metadata when room allows (2 KB S3 limit). This is a small deviation from the `ObjectHead` doc;
  - readers check the metadata, then the checksum, then the bytes (GET only).
- **S3 encryption and reads:** no SSE header is sent, so the bucket default KMS key applies. A configured `aws.account_id` is used as the expected bucket owner. A GET reads at most the bound + 1 bytes.
- **Vectors, writes:** a whole-vector replace, idempotent. The metadata is checked before any call.
- **Vectors, queries:**
  - query paging by `nextToken` is bounded to `ceil(topK/100) + 2` requests;
  - the filter comes only from the typed `RenderedVectorQuery`;
  - distances are widened from float to double, and the port keeps the noise normalisation.
- **Index admin:** describe only, using `GetIndex` plus `ListTagsForResource` (the claim lives in tags). A missing bucket reads as `IndexMissing`.
- **No delete, copy, multipart, create, tag or bucket call** in either wire. This is pinned by reflection tests.
- **Errors:** as in A2. Access denied is `InvalidArgument "(access denied; permanent)"`.
- **Live specs:** opt-in with `SCHOLARCHAIN_LIVE_S3=1` or `SCHOLARCHAIN_LIVE_VECTORS=1`. Names come from the environment and must contain "test". Each run uses a unique prefix, and every case is tagged.

## Live-check list (unverifiable without AWS)
1. Whether a HEAD on a missing bucket can be told apart from a missing key.
2. Whether the SHA-256 checksum comes back on HEAD and GET (`ChecksumMode`).
3. 409 `ConditionalRequestConflict` under 16-way concurrency.
4. The user-metadata and content-type round trip.
5. QueryVectors `nextToken` paging above top-K 100.
6. Whether `ListVectors` returns keys in order.
7. The metadata Document types.
8. Array `$eq` and `$or` filter semantics.
9. Float noise in distances.
10. `NotFoundException` for a missing index.
11. Read-after-write on PutVectors.
12. `ListTagsForResource` in the reader and loader roles.

## Items for others
- **infra-engineer:**
  - a scratch S3 bucket named `*test*` (get, put and list, no delete; a lifecycle rule on `live-`);
  - a scratch vector bucket named `*test*` with the five indexes per `VectorIndexSpec.all(layout, VectorFixtures.Model)` (float32, dimension 8, cosine, non-filterable `evidenceIds` and `textHash`, the claim tags);
  - **IAM gap:** add `s3vectors:ListTagsForResource` on the index ARNs to the reader (contract 7.1) and loader (7.3) roles. Without it every `open` is refused. The agent cites https://docs.aws.amazon.com/AmazonS3/latest/userguide/viewing-vector-index-tags.html;
  - confirm `GetVectors` for filtered queries, and `kms:Decrypt` for KMS-encrypted reads.
- **documentation-engineer:** contract section 7, the `ListTagsForResource` addition (needs the human's approval).
- **build-engineer:** a live-test profile.
- **A6:** wrap S3 once with `S3Adapters.retrying`, and pass `aws.account_id`.
- **Human:** `AccessDenied` (A2 backlog), and the live-test leftovers.
- **Suggested review focus:**
  - the 409/412 settle path;
  - no-echo;
  - bounded query paging;
  - the hash fallback;
  - SDK import confinement.
