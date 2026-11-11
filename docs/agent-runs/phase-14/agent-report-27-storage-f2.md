# Agent report 27: storage-engineer, 14-F2 (loader `LinkageError` → exit 9, 14-INC-01)

The orchestrator archived this from the agent's final report on 2026-11-10. It is condensed.

**STATUS:** COMPLETE. The full `sbt check` was not run, so **the marker is stale** (a Scala source changed).

## Changes
- **`modules/storage/.../cli/LoaderCommon.scala`:**
  - `LoaderRunner.guarded` gains `case e: LinkageError` before `NonFatal`;
  - it prints only `unexpected failure (<SimpleClassName>)` and returns `LoaderExit.Unexpected` (9);
  - the scaladoc and the code-9 text are updated: LinkageError is mapped, and VirtualMachineError is not.
- **`GraphLoaderMainSpec.scala`**, 3 new tests:
  - `UnsatisfiedLinkError("no snappyjava")` exits 9, and the message text does not appear;
  - `NoClassDefFoundError` exits 9;
  - a `VirtualMachineError` subclass propagates.
- **`ParquetRowDecoder.decode` is left unchanged, deliberately.**
  - The loaders close their adapters in `finally`, and the reader releases itself.
  - Mapping the error there would give `StorageError.Invalid`, which is exit 5 with a misleading "not a readable Parquet file".

## Results
- `storage/test`: **1523 passed**, 0 failed. Storage `scalafmtCheck` (main and test) passes.
- `LoaderMainsAdversarialSpec`: 128 passed, 0 failed. Contracts (D-10): 226 passed, 0 failed.
- The exit table is unchanged (`LoaderExit.All` is the same).

## Risks
- This fixes only the exit code. The `/tmp` fault itself is F1.
- A `LinkageError` on another thread, or outside `guarded`, is not covered.
