# Phase 7 S4b (S3 Vectors loader): storage-engineer report (resumed run)

Assembled by the orchestrator from the subagent's final report (D-38, `repair-28`). This is model output, not a human decision. The full `sbt check` has not run.

**Status:** BLOCKED-ON orchestrator, by design. The full gate is the human's foreground run.

## Orchestrator verification (2026-10-28)

**Scope.** `find .` for files newer than `repair-28-storage-s4b-interrupted.md`, with the usual paths pruned. It lists exactly the files below, and nothing outside `modules/storage/`.

**Checksums.** Every `sha256sum` matches the agent's final value:

| File (`modules/storage/`) | sha256 |
|---|---|
| `src/main/.../vectors/S3VectorsRunLoader.scala` | `2aedd58d3a546a227b6b015010ade681db55a2782ed49fd0393e5457ecd78e0d` |
| `src/main/.../vectors/VectorStore.scala` | `6ac0372ac211be7fc71270ee517d219efff5f06db314abf715e7ce5b186ebac4` |
| `src/main/.../vectors/VectorRunPointer.scala` | `8f689b189c8fdc88a60d6c90608c3d549fab27a7f9c3b5a2b7e82fdfa1347dd1` |
| `src/main/.../vectors/VectorLoadLedger.scala` | `7c2b5986544c233d845a8a147b0d40d2b55cd12f6a613c58397333f4c81d1951` |
| `src/main/.../vectors/VectorDeletionPlan.scala` | `1fa940ba2ddfcfa6990af687e67fc0e1ea9246f0f56abba1d420ba1bc45b19ba` |
| `src/test/.../vectors/S3VectorsRunLoaderSpec.scala` (new) | `3bb3fd4a4fb82f91d4527bd62b589b9d52bb8b8f8b80f9d89eb2e3a45b4428e5` |
| `src/test/.../vectors/VectorFixtures.scala` | `d4890cf8fdbc53bae07d8d448840eba8a42176fe9a7f5e0c99f43a8067c858ed` |
| `README.md` | `8cc722b239406ad124c0ff163f5f170e7b56ba45fee3045c8a38f0fa63bbdf29` |

**S4a files.**
- `LoadManifest.scala` was mutated for probes P4 and P7b. It is back at `5fd2ca32…`.
- `S3VectorsManifest`, `SummaryRecord`, `VectorLayout`, `VectorIndexAdmin` and `VectorMetadata` are unchanged from `agent-report-18`.

**Processes.**
- `tasklist` shows only the two pre-existing `java.exe` processes, PIDs 39564 and 47656.
- The agent reports that it started one stray background Python process while editing a fixture, and that it had no effect on files.
- Three `python.exe` processes are running: PIDs 24048, 17388 and 24180. The orchestrator cannot attribute them. This is disclosed to the human.

## Step 0: inventory of the interrupted run's files

All five files matched `repair-28`.
- `VectorStore`, `VectorRunPointer`, `VectorLoadLedger` and `VectorDeletionPlan`: kept, with scalafmt formatting only.
- `S3VectorsRunLoader`: fixed. It had 2 compile errors (missing arguments at the `decide` and `report` call sites) and 2 unused-parameter warnings.

## Results (summary)

**Tests.** The final run was `storage/testOnly scholarchain.storage.*` plus both scalafmt checks.
- Exit 0, with 817 succeeded and 0 failed.
- `S3VectorsRunLoaderSpec` has 41 tests.

**Required tests.** (a) to (g) all pass. Also covered:
- pointer advanced last;
- pointer read before inventory;
- ABA;
- lost-ack own write;
- bounded retry;
- rejected vectors recorded;
- ledger FAILED and LOADED;
- no delete on the port (reflection).

**Probes P1 to P15.** Each one mutated production code, its targeted tests failed, and the file was restored by sha256.

**Design.**
- **Batches.**
  - Puts are at most 500 vectors and 20 MiB, per index, in key order.
  - `get` takes 100 keys per call.
  - Inventory pages hold 500 vectors, with a limit of 2,000,000 per index.
- **Retry.** 4 attempts with 50, 100 and 200 ms waits, a cap of 800 ms, Transient errors only. A transient failure that outlasts the retries aborts the load.
- **Existing key, same model.** No embed call. The whole vector is re-put with the stored embedding and this run's full metadata, because S3 Vectors has no metadata-only update.
- **Integrity.** For an existing key, any change in the key-bound fields or `textHash` gives `IntegrityFailure` before any write.
- **Pointer.**
  - There is one pointer **per index**, in the RunLedger table at `vector-pointer#<index type>`.
  - All pointers are read before any inventory.
  - Each pointer advances last, per index, with a generation compare-and-set.
  - It advances only when every put succeeded and **no vector was rejected**.
- **Reruns.**
  - The same runId: zero embeds, `get`s, puts, pointer calls and ledger writes.
  - A new runId with unchanged text: zero embeds, metadata re-puts, and every pointer moves to generation + 1.
- **Deletion plan.** `s3vectors-deletion-plan-v1`, with requiresHumanApproval and before, afterLoad and expectedAfter digests. Rejected keys are kept and never proposed for deletion.
- **Ledger.**
  - `load#s3vectors` records FAILED or LOADED, with pointers before and after (Unknown when unreadable).
  - `last-attempt#s3vectors#<env>#<scope>` is the per-target last attempt.
  - The ledger is a required parameter. `NoVectorLedgerForTests` is fenced.

## Orchestrator observations (for the human)

1. **Per-index pointers can mix runs across indexes.**
   - If a load fails on index k, indexes 1 to k−1 have already advanced to the new run, and the rest stay on the old run.
   - Each index is internally consistent. But a runtime answer that combines index types (for example profiles and communities) could then mix two runs.
   - D-33's invariant is "previous run or nothing, never a mix", and Neptune has a single pointer per graph.
   - The agent asks whether per-index pointers are acceptable (its question 3). This changes how S4c pins.
2. **Any rejected vector blocks the pointer advance.** One bad record keeps the previous run served for that index. This fails closed, consistently with D-33. It is noted so that the human sees it.
3. **No summary text in ordinary S3.** Nothing writes `KeyLayout.summaryText(summaryId)`. `prompt.md` Step 2 §4 says that long text lives in ordinary S3. A writer is missing (the agent's question 2).

## Open questions (for the human)

1. **Q1, carried from S4a.** Embedding model identity configuration (domain-engineer).
2. **Who writes the summary text to ordinary S3?** An extension of `S3RunLoader` (storage-engineer), or the Phase 8 embedding work queue?
3. **One pointer per index, or one pointer for the whole vector run** across the five indexes?
