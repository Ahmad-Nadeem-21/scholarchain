# Phase 8 gate attempt 01: failed at formatting. Not counted.

Assembled by the orchestrator. The human ran the gate, and the human's instruction is recorded below. This attempt **does not count** as the phase gate.

**Human (2026-10-31, verbatim in substance):** "Gate attempt failed at formatting, before any tests ran: EXIT=1, storage/Compile/scalafmtCheck (6 files) and storage/Test/scalafmtCheck (11 files). Log: tests/artifacts/check-gate.log. Record this as an attempt that doesn't count."

## The log (`tests/artifacts/check-gate.log`, UTF-16 from PowerShell, decoded with iconv)

- `[error] (storage / Compile / scalafmtCheck) scalafmt: 6 files must be formatted`.
- `[error] (storage / Test / scalafmtCheck) scalafmt: 11 files must be formatted`.
- The run ended with `Total time: 23 s, completed Oct 31, 2026, 1:35:53 AM`, `EXIT=1`. No test ran.
- Every other module's `scalafmtCheck` passed.

## Diagnosis (read-only, orchestrator)

**Cause 1: CRLF line endings, 16 of the 17 files.**
- `git ls-files --eol` shows `w/crlf` (the index is LF, and `.gitattributes` says `eol=lf`) for exactly these flagged files:
  - **main (5):** `s3/SummaryTexts.scala`, `vectors/VectorIndexAdmin.scala`, `VectorLoadLedger.scala`, `VectorRunPointer.scala`, `VectorStore.scala`;
  - **test (11):** `consumer/VectorReadOnlySeparationSpec.scala`, and in `vectors/`: `EmbeddingQueueLoadSpec`, `EmbeddingWorkQueueSpec`, `EmbeddingWorkerSpec`, `S3VectorsRunLoaderSpec`, `SummaryTextSpec`, `VectorFixtures`, `VectorIndexGuardSpec`, `VectorLayoutSpec`, `VectorMetadataSpec`, `VectorQueryFixtures`.
- `modules/storage/README.md` is also `w/crlf` (not checked by scalafmt).
- `cs launch scalafmt -- --test --config .scalafmt.conf .../VectorStore.scala` reports **"modified line endings only"**. So scalafmt 3.9.4 wants LF, and the content is otherwise formatted.
- No file in core, rag or `tests/**` has CRLF.
- These are all files storage-engineer wrote in step 2. The way the CRLF got in is not established. The PostToolUse formatter (`format-scala.sh`) runs only after Edit, Write and MultiEdit, through `cs launch scalafmt`. A file written another way (a script or a native Windows writer) is never formatted.
- A tooling note: Git Bash `grep -c $'\r'` reported 0 CR bytes in these files. That check is unreliable here, and `git ls-files --eol` is the reliable one.

**Cause 2: one real formatting difference.** `modules/storage/src/main/scala/scholarchain/storage/vectors/S3VectorsRunLoader.scala` is LF but flagged. It was last edited in the D-05 dispatch.

**Why the agents' checks passed. No agent ran storage's scalafmtCheck.**
- storage-engineer's work orders (step 2, D-05, defect A) asked only for `storage/compile`, `storage/test` and targeted `testOnly`, and its reports show none.
- rag-engineer ran `rag/scalafmtCheck` and `rag/Test/scalafmtCheck` (rag only).
- test-engineer ran `crossModuleTests` only.
- The orchestrator's "targeted testOnly plus a probe" pattern (D-02 item 3) does not cover formatting. That is an orchestrator gap.

## Action (human instruction)

1. storage-engineer, formatting only:
   - `storage/scalafmt` and `storage/Test/scalafmt`;
   - LF line endings for `modules/storage/README.md`;
   - no logic changes, shown by a whitespace-insensitive diff against a pre-format snapshot;
   - then targeted `storage/test`.
2. Backlog for factory-engineer: every agent's final check runs the same scalafmtCheck tasks as `sbt check`.
3. Then the human reruns the gate.
