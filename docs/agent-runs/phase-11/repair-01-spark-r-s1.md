# Repair 01: spark-engineer, R-S1 (D-A3 KCore; Bridges observation)

The orchestrator archived this from the agent's final report on 2026-11-02. It is a summary, not a verbatim copy.

- **STATUS:** BLOCKED-ON (partial). The fix and the spark gate are done. The cross-module confirmation was refused by the guard.
- **Owner:** spark-engineer. **Source:** `test-report-01-t-a.md`, defect D-A3 and the Bridges observation.

## Files modified

- **`modules/spark/src/main/scala/scholarchain/spark/graph/Algorithms.scala`:**
  - `KCore.run`: adjacency is now `.where(src =!= dst).distinct()`, so the degree counts distinct neighbours and self-loops are dropped. The doc comment was already correct.
  - `Bridges.run`: the weighted degree k is now computed only from edges whose two endpoints both have a community. The precondition is stated in the scaladoc.
- **`modules/spark/src/test/scala/scholarchain/spark/graph/KnownGraphSpec.scala`:** 3 new tests:
  - duplicate edge rows count once;
  - self-loops are ignored;
  - an edge to a vertex without a community is excluded from k. The fixed result is k=1 and P=0, where the old code gave k=4 and P=0.9375.

## Results

- `sbt -batch sparkAnalytics/test sparkAnalytics/scalafmtCheck sparkAnalytics/Test/scalafmtCheck`:
  - 91 succeeded, 0 failed, 11 suites;
  - both scalafmt checks pass;
  - no CR bytes.
- The existing goldens still pass: coreness against sequential peeling, K4, star participation, and PipelineSpec. So pipeline output is unchanged for normal input.
- The new tests were not run against the old code. Their failure there is argued from hand-computed values.
- **Not run:** the cross-module confirmation, `crossModuleTests/testOnly ...SparkDegenerateGraphSpec ...SparkKnownGraphAdversarialSpec`.
  - The guard refused the command (`unknown-cwd-target`), because `cd` was not the first command: it followed a lock-wait loop.
  - The agent did not retry a variant, and no lock was left held.
  - The orchestrator runs this check in its post-repair probe.

## Questions for the human

- **Metric versions.** KCore output changes only for input with duplicate rows or self-loops, and Bridges output only for an incomplete community assignment. The pipeline produces neither, so no version was bumped. Should any algorithm or metric version bump?
