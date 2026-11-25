# Phase 7 D-40 items 1, 2 and 4: storage-engineer report (fresh run after repair-29)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-28)

**Scope.** `find .` for files newer than `repair-29-storage-d40-interrupted.md`, with the usual paths pruned. It lists exactly the 14 files below, all under `modules/storage/`.

**Checksums.** All 14 `sha256sum` values match the agent's final values:

| File (`modules/storage/`) | sha256 |
|---|---|
| `src/main/.../s3/SummaryTexts.scala` (new) | `cdb943580fe97e5f5908d049f9a4f503e99ffdd30c09d2b379ae9de03c1e28ec` |
| `src/main/.../s3/S3RunLoader.scala` | `716d3265fc9f0498b89a90d7ba633bacf629336b3dd4f0e984216454181bede0` |
| `src/main/.../vectors/S3VectorsRunLoader.scala` | `7bb2a687c19fae575238b691a1391debbd34c458172c1ab496899e49934cbce2` |
| `src/main/.../vectors/SummaryRecord.scala` | `7d202672d3263e771631d3d254de83e663a9b02d72b7bac0aa437d60600eea8c` |
| `src/main/.../vectors/VectorQueryPort.scala` | `33ffee8fbb3d2317841c2f15332b54f744efea6e16efbeb6ad22ca66e2b749d9` |
| `src/main/.../vectors/VectorRunPointer.scala` | `ad6fe06a38c387b9ae692185b599d02be6344ac2b255389e057821e026a23503` |
| `README.md` | `c6e9d03272b12ee07e37081eb45d3ea4d7f5d12bbc267dd13c200dfc0c586e8a` |
| `src/test/.../vectors/SummaryTextSpec.scala` (new) | `226689a97418c4dc36b310e4bc598c4ffb88b7244e2ae9efce6829db07b1dfd5` |
| `src/test/.../vectors/S3VectorsRunLoaderSpec.scala` | `9e14a7ead6e091d2b0cdc8c9a27b2b3d44284f46c6f3e1d002fc0a4b649cd501` |
| `src/test/.../vectors/VectorFixtures.scala` | `eb83ead7dd2e794195d35819dc27189ec910477a307782bccdb77da507aba1ff` |
| `src/test/.../vectors/VectorQueryFixtures.scala` | `f357d9a1b5c007c4387ac2a59753fe5ff33f12cca70b479964ed7ceffe091ca9` |
| `src/test/.../vectors/VectorQuerySpec.scala` | `75922e1ffd2ea0a36c6bdf45354690d668dd8f4203d59c3e73ce20f9f1f4ea36` |
| `src/test/.../consumer/VectorReadOnlySeparationSpec.scala` | `03983041e89dad3eba3bf6b25c45e6f585447993cb96ddffde8727bb21ac730e` |
| `src/test/.../consumer/WindowNotServedConsumerSpec.scala` | `f4008791aec0aaf2258b1e7fc333e69080d93c21c79829de6649a87d12b3b347` |

**Other checks.**
- `grep` finds no `software.amazon` and no `def delete|remove|drop|truncate|create` in `vectors/` or `SummaryTexts.scala`.
- Only the two pre-existing `java.exe` processes are running.
- **No Bash source edits.** One guard refusal (`opaque-command-head`, for `$JAVA_HOME/bin/java` used as a command name) was fixed by writing the path literally.

## Results (summary)

**Tests.**
- The final run was `storage/testOnly scholarchain.storage.* scholarchain.consumer.*`, both scalafmt checks, and `Test/compile` across the build. It exited 0 with 906 succeeded and 0 failed.
- Two existing window tests were updated, because they asserted the old empty-answer behaviour that D-40 item 4 replaces.

### Item 1: reject tolerance

- **Constructor.** `S3VectorsRunLoader` takes `settings: VectorLoadSettings`, with default 0. Production should pass `Settings.vectorLoad`. A value outside 0..100 is refused up front.
- **Decode and metadata rejects.** Both are counted before any store read or write. Over the tolerance gives `TooLarge` with zero writes, and the ledger records NotRecorded.
- **Embed and put rejects.** Over the tolerance gives `IntegrityFailure`, step `rejected-vectors`. The ledger records FAILED, forced even with zero puts. The pointer is held.
- **At or below the tolerance.** The pointer advances.
- **Unchanged.** Rejects stay in the report and the ledger, and their keys stay out of the deletion plan. The m1 rules apply first.

### Item 2: summary-text writer

- **Where it lives.** `s3/SummaryTexts.scala` holds `SummaryTextWriter(target, layout)`, with `plan` and then `write`.
  - **`plan`.** Checks that each text hashes to its `textHash`, that keys and metadata are valid, and calls `head` per key. Conflicting bytes give `ConflictingContent` with zero writes for the whole plan, and duplicates are refused.
  - **`write`.** A conditional `putIfAbsent` for missing objects only. Identical bytes are a no-op. There is no delete.
- **Wiring.** `S3RunLoader(source, target, layout, summaryTexts: Option[SummaryTextSource] = None)`. The production source is `S3VectorsSummaryTexts(source, rows, runScope)`. It reuses `S3VectorsRunReader.read`, so it gets the same admission and decoder, and it checks that `s3vectors.json` names the same run as `s3.json`.
- **Order in `S3RunLoader.load`:**
  1. admit;
  2. run files;
  3. text plan (reads only);
  4. scope markers;
  5. put the run files;
  6. put the missing texts;
  7. the run record, last.
- **Report.** `S3LoadReport.summaryTexts: Option[SummaryTextReport(total, created, unchanged, keys)]`.
- **Run record.** It stays `s3-run-record-v2`. A test shows its bytes are identical with and without the writer.
- **"`textRef` must resolve".**
  - The vector loader's `SummaryTextCheck` (`ObjectStoreSummaryTextCheck`, `head` only) runs after the writes and before the advance, over every served summary.
  - It requires the text object with `contentHash == textHash`.
  - A missing object (`NotFound`) or a different hash (`IntegrityFailure`) holds the pointer. The ledger records FAILED at step `check-summary-text`.
  - A wrong-scope check is refused.

### Item 4: windows

- **Pointer version.** The pointer is now `s3v-run-pointer-v3`, with `windows: Vector[String]`.
  - Reads are strict: sorted, no duplicates, valid keys, at most 32 (`PointerBounds`).
  - A v2 item is refused. There is no migration, because nothing was released.
- **Window set.** Built from the served windowed records and recomputed before the advance.
- **Query refusal.** A well-formed window outside the pinned set gives the existing `StorageError.WindowNotServed(window, runId, servedWindows)` before any executor call. `WindowNotServedConsumerSpec` classifies it as `window-not-available`.
- **topK.** `VectorQueryBounds.fromConfig(query.max_vector_limit)` is confirmed. There is no change.

### Probes

Production code was restored by sha256 after each.

| Probe | Mutation | Result |
|---|---|---|
| 1a | Tolerance ignored before the first write | 2 tests failed |
| 1b | Write-stage rejects ignore the tolerance | 2 tests failed |
| 2a | Text-exists check skipped | 2 tests failed; the pointer advanced with dangling `textRef`s |
| 2b | Writer skips one summary | 4 tests failed |
| 3 | `WindowNotServed` branch dropped | 5 tests failed |

## Assumptions and risks (for the human)

- **Unserved vectors after a failed text check.** The text check runs after the vector writes. A first load without text leaves vectors that nothing serves, because the pointer does not move, and the ledger records FAILED. This follows D-40's "pointer held, ledger FAILED" wording.
- **Head calls.** Every vector load does one `head` per served summary. Measure the cost in the bounded profile.
- **Text provenance.** A text object keeps the provenance metadata of the first run that wrote it.
- **Ledger change.** A budget failure with zero puts now appears as FAILED, where it was NotRecorded before.
- **Integration note for Phases 8 and 10.** Construct the loader through `Settings.vectorLoad`, and pass `S3VectorsSummaryTexts` to the S3 loader. Without that, the vector loader refuses to advance, a visible failure rather than silent dangling references.
