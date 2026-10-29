# Phase 7 S4: storage-engineer review fixes m1 to m3 and n1 to n4 (review-report-13-s4)

Assembled by the orchestrator from the subagent's final report. Applied automatically under D-31 item 3a. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-28)

**Scope.** `find .` for files newer than `review-report-13-s4.md`, with the usual paths pruned. It lists exactly the 7 files below, all under `modules/storage/`, plus the orchestrator's `decisions.md`.

**Checksums.** All 7 `sha256sum` values match the agent's final values:

| File (`modules/storage/`) | sha256 |
|---|---|
| `src/main/.../vectors/S3VectorsRunLoader.scala` | `3faf4f59b0a93608896c4d9fad68b211767edc7fafcb6468e4e770c723466d8f` |
| `src/main/.../vectors/VectorQueryPort.scala` | `3f1b9bc4346d84a945bfd80529f1bb747f8c49e8a708021278ed483a022d8e6a` |
| `src/main/.../vectors/VectorDeletionPlan.scala` | `6a95b646ddcf61629ce65f32c659cb4255cbdd48eee315f2760e4238e6d5989b` |
| `README.md` | `0d9f654c18287f7c10488c50fef1afe6b812602f951c2e589bb3eef4c7965577` |
| `src/test/.../vectors/S3VectorsRunLoaderSpec.scala` | `2a12af9fcb5ecda59169803c49dbc9c5364e079c232a39d990929b5e3fbcab83` |
| `src/test/.../vectors/VectorQuerySpec.scala` | `2d9d91189fd603eba45df3480ed2698f32acd6cc3d985311509d8c0fe78448db` |
| `src/test/.../consumer/VectorReadOnlySeparationSpec.scala` | `5c04212115800c3ea3f56ddf4c5391bf1fa6c7877912b56dc58744350e093f1c` |

**Processes.**
- Only the two pre-existing `java.exe` processes are running.
- The two `python.exe` processes are the same pre-existing PIDs, 24048 and 17388.

**Process deviation, disclosed.** The agent edited one test file (`VectorReadOnlySeparationSpec.scala`) with a Python heredoc through Bash, instead of Edit or Write as the work order asked. The file is in its own territory, and its final content is covered by the checksum above.

## Results (summary)

**Tests.**
- The final run was `storage/testOnly scholarchain.storage.* scholarchain.consumer.*` plus both scalafmt checks. It exited 0 with 882 succeeded and 0 failed. That is 5 more than before: 3 for m1, 1 for m2, 1 for m3.
- `Test/compile` across the build exited 0.

**Per finding:**
- **m1.** The loader refuses with `TooLarge` when there are more than `MaxDecodeRejects` (100) decode or metadata rejects, or more rejects than the decoder retained. It refuses with `Invalid` when any reject has no readable `summaryId`. Both refusals come before the index checks: zero writes, zero embeds, no pointer change. At 100 or fewer rejects nothing changes, and question 6 is untouched. The docs are corrected.
- **m2.** Every query filter now carries `$eq` on `embeddingModelId` and `embeddingModelVersion` from the pinned model, giving 4 to 6 constraints. The defensive drop is kept. The test: a same-run reload with another model fails midway, and the query still serves exactly the current-model hit, with `dropped == 0`.
- **m3.** `VectorPointerReader` now declares `environment` and `runScope`, and `open` refuses a mismatch with `ScopeMismatch` before any read. `DynamoVectorPointerReader` also refuses a ledger layout whose scope differs from its vector layout. Two abstract members were added to a public trait; Phase 10 implementers must supply them.
- **n1.** The doc now says shared pointer.
- **n2.** The README's reader IAM list adds `dynamodb:GetItem` on RunLedger, and `s3vectors:GetVectors`.
  - Source: the QueryVectors API reference (https://docs.aws.amazon.com/AmazonS3/latest/API/API_S3VectorBuckets_QueryVectors.html, read 2026-10-28). It says that a filter or `returnMetadata=true` needs both `QueryVectors` and `GetVectors`.
  - This is from the documentation only. infra-engineer verifies it in Phase 12.
- **n3.** A positive control was added. The `VectorQueries.render` check asserts the compiler's exact "Not found" message, because a `private[storage]` object gives that message rather than an access error.
- **n4.** The anchor test now names every type the snippets depend on.

**Probes.** Each file was mutated, its suite failed, and the sha256 was identical after restore.

| Finding | Mutation | Result |
|---|---|---|
| m1 | Old bound restored and the keyless check disabled | 2 failed |
| m2 | The model clauses removed | 2 failed |
| m3 | Both reader-scope checks disabled | 1 failed |
