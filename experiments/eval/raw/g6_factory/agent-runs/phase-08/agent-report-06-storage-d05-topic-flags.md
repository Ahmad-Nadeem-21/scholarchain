# Phase 8 D-05 item 1: storage-engineer report, topic-format flags

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design.

## Orchestrator verification (2026-10-30)

- **Checksums.** All 5 files match the reported sha256 values.
- **Lock.** The sbt lock directory is absent, so it was released.
- **Partial test files.** The 4 partial `tests/**` files still have their repair-01 sha256 values. Neither D-05 dispatch touched them.

| File | sha256 (prefix) |
|---|---|
| `modules/storage/README.md` | `3c073d4e1172` |
| `modules/storage/src/main/scala/scholarchain/storage/vectors/VectorMetadata.scala` | `7a5129c011dc` |
| `modules/storage/src/main/scala/scholarchain/storage/vectors/S3VectorsRunLoader.scala` | `55ec9db8c30c` |
| `modules/storage/src/test/scala/scholarchain/storage/vectors/VectorMetadataSpec.scala` | `eb9c2c6efd48` |
| `modules/storage/src/test/scala/scholarchain/storage/vectors/S3VectorsRunLoaderSpec.scala` | `5e4781990d05` |

## Results

- **New report fields** on `VectorLoadReport`, trailing and defaulted:
  - `unrecognisedTopicReferences: Int`;
  - `unrecognisedTopicSample: Vector[String]`: at most 20, sorted and distinct, each quoted and escaped through `ObjectStoreRules.show` and cut to 80 characters;
  - `topicTruncatedRecords: Int`.
- **Definition of an unrecognised topic reference** (documented in the scaladoc and the README). It is either:
  - the `entityId` of a `topic` document that is not `openalex:T<digits>`; or
  - a topic-shaped evidence ID that fails the format: one namespace with `T` or `t` and digits, or any `openalex:` local part starting with `T`.

  Researcher, work, community, venue and path IDs are not counted.
- **These are flags, not rejects.** They do not count against `storage.vector_max_rejects` and never block the pointer.
- **Not in the RunLedger.** The ledger holds outcome and failure state, so no record version was bumped. Adding the flags would be a separate, versioned change if the human wants it.

## Tests and probe

- `storage/testOnly` for VectorMetadataSpec and S3VectorsRunLoaderSpec: 78 tests, 0 failed.
- `storage/test`: 965 tests, 0 failed, 49 suites.
- **Probe.** The truncated-record counter was disabled: the D-05 test failed (0 vs 1). The file was restored, and the sha256 matches.

## Risk

The sample strings are quoted. A consumer that compares them with raw IDs must unquote them first.
