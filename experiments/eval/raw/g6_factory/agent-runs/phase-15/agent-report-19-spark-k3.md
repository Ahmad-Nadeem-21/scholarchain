# Agent report 19: spark-engineer, work order spark-k3 (Phase 15, change set 1 repair: review minor 12, nits, run-directory question)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): FIXTURE.

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: human (gate 1). Nothing else blocks.

## (1) Minor 12: product ceiling
`SparkJobSettings.KnownNeighbourRowCeiling: Long = 100000L` (SparkJobSettings.scala:205); check in `EffectiveConfig.of` (:605-610): knownNeighbourCount x graph.windows.size x summaryTopK <= 100000, only when knownNeighbourCount > 0; message `knownNeighbourCount x windows x summaryTopK = N exceeds 100000`. Clamp at KnownNeighbours.scala:56 (comment cites the constant) and the two collects (~98, ~115) unchanged in logic; each collect now <= 100,000 rows. S1 template 10 x 3 x 5 = 150; fixture 2 x 2 x 3 = 12. Test in SemanticCapSettingsSpec: 200 x 5 x 100 = 100000 accepted; 6 windows (120000) rejected with the exact message; 10x3x5 and 2x2x3 accepted; knownNeighbourCount 0 not checked.

## (2) Nits
SparkJobSettings scaladoc now says every field is required except the optional Phase 15 fields (documented defaults, omitted at default). SemanticCap.scala:123: `sum(col("weightedDegree").cast("long"))` replaces `round(sum(double))` (W is integer-valued), exact and order-independent; SemanticCapSpec researcher-order test passes.

## (3) Run ID and output directory
Not computable in advance in practice: directory `<outputRoot>/run=<runId with ':' -> '_'>` (`SparkAnalytics.runDirName`); `runId = RunId.of(manifest)` (modules/core/.../StableIds.scala:1010) hashes manifest version, stage, code version, config digest (`EffectiveConfig.digest`), policy version, attempt, and per input: source type, snapshot, URI and SHA-256 of every input file's bytes (`InputDigests.compute`, on executors). Reproducing it is a dry run, not a settings-only calculation.
Implemented (opt-in): optional setting `writeRunPointer` (default false, omitted, operational). When true the job writes `<outputRoot>/_pointers/scope=<bounded|full>/snapshot=<snapshot>/attempt=<attempt>.json` (`SparkAnalytics.pointerPath`, SparkAnalytics.scala:136), JSON `spark-run-pointer-v1` with runId, outputDir, runManifest, completionMarker, status, runScope, snapshot, attempt, configDigest, codeVersion; written after the completion marker, only for COMPLETE / ALREADY_COMPLETE (none for failed or partial); overwritten (latest completed wins); a deliberate rerun with the same snapshot and scope needs a new attempt. Off by default (tests under tests/** walk output roots). New `Exporter.overwriteText` (Export.scala:115) used only for pointers. Pointer tests in SemanticCapPipelineSpec and SemanticCapSettingsSpec.

## Command (output seen by the agent)
`sbt -batch -Dsbt.server.forcestart=true "sparkAnalytics/test"` (full module suite, after all changes): 12 min 21 s; Total 135; Suites completed 17, aborted 0; succeeded 135, failed 0, canceled 0, ignored 0, pending 0; All tests passed (previous 132; +3 = ceiling test, writeRunPointer settings/path test, pipeline pointer test).

## Files modified (modules/spark/src)
main/.../config/SparkJobSettings.scala; main/.../SparkAnalytics.scala; main/.../pipeline/Export.scala; main/.../pipeline/SemanticCap.scala; main/.../pipeline/KnownNeighbours.scala; test/.../SemanticCapSettingsSpec.scala; test/.../SemanticCapPipelineSpec.scala.

## Routing
- test-engineer: pin `KnownNeighbourRowCeiling = 100000L` (:205) and its check (:605-610) alongside the two KnownNeighbours collects.
- infra-engineer: set `writeRunPointer: true` in the settings template and read the pointer after the Spark step to get the loader-size run directory. README not updated (next docs pass).
- storage-engineer: the pointer's `outputDir` is the value the loaders need.

## Risks
Concurrent runs with the same snapshot, scope and attempt overwrite each other's pointer; the pointer lives outside the run directory (cleanup must remove it if wanted).
