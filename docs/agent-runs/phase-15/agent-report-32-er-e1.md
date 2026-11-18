# Agent report 32: entity-resolution-engineer, work order er-e1 (Phase 15, change set 2: S3 outputs, non-data files, sizing)

The orchestrator archived this final report from the subagent hand-back (lightly condensed).

Results label (M5): FIXTURE; sizing figures are formula-based estimates, NOT measured.

STATUS: COMPLETE (module-scoped; sbt check not run, gate 2 covers it). BLOCKED-ON OWNER: none.

## Files
Created: modules/entity-resolution/src/test/scala/scholarchain/er/DataFilesSpec.scala; modules/entity-resolution/README.md (Bedrock-off limitation, in-memory limitation, data-file filter). Modified: modules/entity-resolution/src/main/scala/scholarchain/er/io/ErIo.scala (`dataFiles` filter).
Commands: Metals test DataFilesSpec: 1 test, 1 passed. Full module suite not run.

## Task 1: outputs and CLI contract (no gap)
ResolveCli (ErCli.scala:174-209) writes exactly decisions.jsonl (:191), errors.jsonl (:192), summary.json (:201) into `--output`; exit 0, 1 or 3 (3 = written with record errors). er-step.sh passes `--output "$W/out"` (line 100) and copies it recursively to OUT_URI whenever decisions.jsonl exists (including rc 3), failing the step afterwards if rc != 0. Spark reads only decisions.jsonl as `er-decisions` (SparkAnalytics.scala:303, SparkJobSettings.scala:43). er-step.sh args (lines 97-100) match ErCli keys (`--works`, `--profiles`, `--candidates` :70-72; `--snapshot`, `--code-version`, `--decided-at` required :73-77; `--attempt` positive :78; `--policy` via policyOf :46-52; `--output` via safePath :184; `--key value` pairs only, parse :25). Observation: works dir has dblp-extract and source-normalize subdirs read recursively; a workId in both with differing content is a hard ErContext.build error (exit 1).

## Task 2: non-data files
Before: `ErIo.dataFiles` (ErIo.scala:26) skipped names starting with `.` or `_` and `.crc`, but only the file's own name. Gap: part files under `_temporary/...` or a hidden directory would be read. Fix: every path component below the root checked. DataFilesSpec covers `_SUCCESS`, `.crc`, hidden files, `_temporary/`, `.staging/`; `family=a/part-r-00001` kept. Infra need not exclude anything. Not addressed: a non-JSONL stray file with a normal name (e.g. `part-r-00000.snappy`) would be read as bad lines (exit 3): Hadoop outputs must stay uncompressed text.

## Task 3: sizing (D-01 decision 6), formula-based
Assumptions: avg authors a ~3.5; enrichment adds ~1.5 source records per matched work; DOI coverage ~0.6; real HADOOP_MAX_BLOCK_SIZE, HADOOP_MAX_TEAM_SIZE, HADOOP_BLOCKING_KEY_FAMILIES are still `{{placeholders}}` — fixture values 50, 50, `mention-normalized-name,work-doi` assumed (B = 50). One block of size k yields k(k-1)/2 lines (MatchCandidateJob.scala:25). Terms: mention-name cross-source ~3.2N; same-name repeats ~1-10N (most uncertain); work-doi ~0.9N; work-title ~0.9N. Total lines ~6N low / 8N typical / 15N clustered; with B = 50 a block contributes <= 1,225 lines (common-name blocks go to oversize-blocks).
| N | Candidate lines (low/typical/high) | Works loaded (~2.5N) |
|---|---|---|
| 10k | 60k / 80k / 150k | ~25k |
| 30k | 180k / 240k / 450k | ~75k |
| 100k | 0.6M / 0.8M / 1.5M | ~250k |
Memory: ResolveCli is fully in-memory (ErIo.lines materialises strings, Vector[MatchCandidate], groupBy in consolidate Resolver.scala:867, resolveAll :656-660, ErContext maps); peak ~5-6x raw input: 10k well under 1 GB; 30k ~1-2 GB; 100k typical ~4-5 GB; 100k high likely > 6 GB (OOM). On a 16 GiB m5.xlarge primary (Hadoop daemons ~3-5 GiB) -Xmx6g fits 10k/30k, marginal for 100k typical: recommend -Xmx8g for the 100k run (infra, er-step.sh), or check the match-candidates counter first.
Runtime (unmeasured, 50-200 µs per pair): 10k ~1 min; 30k ~1-2 min; 100k ~3-10 min (dominated by S3 copy, JVM start, decode); component-consistency post-pass (Resolver.scala:740) unprofiled.
Bounds: `blocking.max-block-size` (oversize blocks reported, not expanded); `pairs.max-team-size`; no global candidate cap in ResolveCli — keep B small (50-100). Check before S1 scaling: the Hadoop match-candidates output size and OVERSIZE_BLOCKS.

## Task 4
Bedrock-adjudication-off limitation recorded in modules/entity-resolution/README.md (ErCli.scala:98-112 builds the Adjudicator with no client and zero budget; in-band pairs get `llm-disabled`, Resolver.scala:460, and stay unresolved).

## Manual action
Confirm the real HADOOP_MAX_BLOCK_SIZE, HADOOP_MAX_TEAM_SIZE, HADOOP_BLOCKING_KEY_FAMILIES.
