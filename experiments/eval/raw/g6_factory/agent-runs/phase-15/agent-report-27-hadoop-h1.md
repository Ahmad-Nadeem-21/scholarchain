# Agent report 27: hadoop-engineer, work order hadoop-h1 (Phase 15, change set 2: S3-only outputs for two-cluster EMR)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): read-only code audit; no tests or sbt run (no code change).

STATUS: COMPLETE (read-only; no files changed). BLOCKED-ON OWNER: none.

## Task 1: paths and S3 readiness (file:line, modules/hadoop/src/main/scala/scholarchain/hadoop/...)
- Settings keys `common/Settings.scala:15-31` (output-root, input.<kind>, dblp.dtd-path, snapshot.<ds>); no defaults (:9-14); output root read as a plain string by `CommonSettings.read` (:117-122).
- Output directory `JobSupport.scala:75-80` = `Path(outputRoot)/run=<runId>/<job>`; all output via `FileOutputFormat.setOutputPath` (:130); sub-directories are MultipleOutputs base paths (`JobSupport.scala:47-49`; `EntityReducer.scala:66,202,233`; `TeamPairJob.scala:147,172,189`; `BlockingJob.scala:277,297`; `MatchCandidateJob.scala:135,156`; `IdentifierKeysJob.scala:141,148`).
- Inputs: `DblpExtractJob.scala:205` (`input.dblp-xml`); `JobSupport.addInputs` (:146-149); `SourceNormalizeJob.scala:110-117` (MultipleInputs).
- Chaining: `HadoopPipeline.scala:72-78`, :104-109 derive downstream inputs from `outputDir(common, …)/works` and `…/blocks` on the same output root.
- Other writes: `RunInputs.scala:138-169` (`_RUN_INPUTS.json` via fs.create); `MatchCandidateJob.scala:214-229` (no-blocks marker, `_SUCCESS`); idempotency checks `dir.getFileSystem(conf)` (`JobSupport.scala:90-92`, `HadoopPipeline.scala:106`) — all resolve to the output-root URI's file system.
- Grep of modules/hadoop/src/main: no `addCacheFile`, `java.io.File`, `createTempFile`, `/tmp`, `hdfs://`, `FileSystem.getLocal`. Mapper-local state in memory only; MapReduce `.staging` on HDFS never consumed later.
- `scripts/pipeline-input-template.json:13-38` already passes s3:// for output root, inputs and DTD. No fix needed.
- Residual risk 1: no validation that output-root, input.* or dblp.dtd-path has a scheme; a scheme-less value would resolve against fs.defaultFS (HDFS) and be lost at cluster H termination. Optional small hardening order (behaviour change, with test) on request.
- Residual risk 2: stock FileOutputCommitter with MultipleOutputs; on S3 the commit is rename-based (copy + delete), correct on EMRFS, slow and non-atomic on large outputs; `_SUCCESS` written last and `JobSupport.guard` (:89-98) refuses partial directories. Keep `mapreduce.fileoutputcommitter.algorithm.version` at the EMR default (2) or 1; the EMRFS S3-optimized committer is Spark-only.

## Task 2: DTD
`DblpExtractJob.scala:86-87` -> `open` (:64-68) uses `p.getFileSystem(conf).open(p)` + CompressionCodecFactory (Hadoop FileSystem API, not java.nio): an s3:// or s3a:// URI works directly, no local copy. Opened once per mapper `setup` (~13 KB GET); capped by `dblp.max-prologue-bytes` (:91-94); recorded by `RunInputs.scala:85-90`. Needed from infra: cluster H role read access to the DTD object (13,134 bytes, within the cap).

## Task 3: Hadoop 3.4.2 / Java 17
Compiled against hadoop-client-api 3.4.1 Provided (`project/Versions.scala:32`; `build.sbt:123-125,199-205`); 3.4.1 -> 3.4.2 patch release, stable MapReduce API; jar carries no Hadoop classes. `Versions.javaRelease = "17"` (:21, `build.sbt:69`) matches EMR 7.14's Java 17 default. `DblpRecordParser.scala:40` uses `XMLInputFactory.newDefaultFactory()` (JDK StAX, Woodstox cannot hijack). Reflective `InputRoot.scala:100` `getDeclaredMethod("getInputSplit")` on TaggedInputSplit unchanged across 3.x (watch on first EMR run). Not verified on a real EMR 7.14 run.

## Task 4
datasets/.work/ holds only dblp/ (1 MiB gz prefix, its 9.4 MB decompressed prefix, the DTD); no 100-record extract yet — real-data normalizer check PENDING (later order).

## Handoff
Cluster H can run the module as is with every `-D` path as an s3:// URI; infra keeps all scholarchain.hadoop.* paths s3:// (never relative) and grants cluster H read on the DTD object and read/write on the curated prefix. Human decision: add the scheme-required validation (small separate hadoop order)?
