# Agent report 10: storage-engineer, 14-P1c (Parquet reader for the loaders)

The orchestrator archived this from the agent's final report on 2026-11-07. It is condensed. The first run was cut off by an API network error (ENOTFOUND). The orchestrator found the sbt lock free and resumed the same agent with its context.

**STATUS:** COMPLETE. The full `sbt check` was not run, per the phase rule.

## Changes (`modules/storage/**`)
- **New `tables/ParquetRowDecoder.scala`:** an in-memory `InputFile` with `ParquetFileReader`, `PlainParquetConfiguration` and `GroupRecordConverter`. It walks the schema and decodes rows to ujson.
- **New `tables/ParquetGraphRowSource.scala`:** the production `GraphRowSource` over the `ObjectStore` port, plus `ParquetBounds`.
- **`cli/AwsLoaderAdapters.scala`:** `tableReader()` now returns `Right(DeferredRowSource)`. That source resolves the S3 client built by `objects()` lazily and wraps it in `S3Adapters.retrying(RetryPolicy.Default)`. The `LoaderAdapters` trait signature is unchanged.
- Scaladoc only: `LoaderCommon`, `RunLoaderMain`, `GraphRowSource`, `ObjectStore`.
- `README.md`: the exit-code table and a section on the reader. `LoaderExit.NoTableReader = 8` is kept, described as "this build links no reader (not reachable in this build)".

## Behaviour
- **Files:** only `part-*.parquet` files are read. `.crc` files and root-level `_SUCCESS`/`_RUN_SUCCESS` are ignored. Any other object is refused (fixed text).
- **Partitions:** directories must be `<col>=<value>` in manifest column order. The value is percent-decoded as UTF-8. Hive-default, empty, control-character or invalid values are refused, and so are wrong depths or names. The partition column is appended as a string, and a file that also holds that column is refused.
- **Schema:** the part files of one table must share one schema.
- **Types accepted:** strict-UTF-8 string, int32, int64, float, double, boolean, struct, LIST (3-level, legacy and 2-level), and MAP with string keys. Absent optional fields become null, and every column is present in every row.
- **Types refused:** INT96, decimal, timestamp, date, narrow ints, plain binary, fixed-length binary, non-string or duplicate map keys, and stray repeated fields.
- **Large integers:** an int64 beyond 2^53 is refused rather than rounded, because ujson numbers are doubles.
- **Codecs:** SNAPPY and UNCOMPRESSED only.
- **Row count:** must equal the manifest `rowCount`.
- **Bounds:** structural constants in `ParquetBounds.Default`. Backlog: a core config section, which needs human approval. The constants:
  - 2,000,000 rows per table;
  - 256 MiB stored per table;
  - 10,000 objects per table;
  - 64 MiB per part file, plus the store's `maxObjectBytes`;
  - 512 MiB declared uncompressed per part file (decompression-bomb check).
- **Errors:** refusals exit 5 (Invalid, TooLarge or NotFound) and store faults pass through (Transient exits 6). Texts are fixed and name only the table, never data or object names.

## Tests
- New: `ParquetGraphRowSourceSpec` (28 tests), `ParquetLoaderMainsSpec` (5 end-to-end tests over real snappy Parquet written by parquet-mr), and `ParquetTestKit`. `LoaderArgsAndConfigSpec` now asserts `isRight`, plus a `DeferredRowSource` test.
- Coverage:
  - the graph loader over Parquet gives the same node and edge counts as over in-memory rows, and a rerun makes no write;
  - a `rowCount` mismatch exits 5 with no writes;
  - `run --with-summary-texts`, then the vector loader, advances the pointer with no exit 8;
  - GZIP is refused. ZSTD cannot be written in tests because zstd-jni is excluded, so it is covered only by the check on the accepted codec set.
- `storage/test`: 1505 passed, 0 failed. Storage `scalafmtCheck` (main and test) passes. `services` and `crossModuleTests` pass `Test/compile`. `verifyServicesAssembly` passes.
- `crossModuleTests` contracts: 226 passed, 0 failed. `LoaderMainsAdversarialSpec`: 128 passed, 0 failed. Its exit-8 pins use their own fakes, so they still hold.
- One intermediate failure: `SourceCodePointGuardSpec` flagged raw non-ASCII characters in the new spec. They were replaced with `toChar` code points.

## Risks (from the agent)
- snappy-java's native library extracts to `java.io.tmpdir` (the writable `/tmp` in the task). This has not been exercised on ECS.
- Parquet's codec factory creates a Hadoop `Configuration` (classpath resources only). This was not checked on a read-only root.
- Rows are held as ujson, so a table at the row bound needs a large heap.
- The reader has not yet read real Spark output. That is P1d.

**Orchestrator check:** `git status` under `modules/storage` (outside `modelcall/`, which is M2's) matches the reported files, and the sbt lock is released.
