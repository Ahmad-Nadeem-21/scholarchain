# Phase 7 Step 1b follow-up: test-engineer report (tests/** updates for runScope and the s3vectors v2 manifest)

The orchestrator assembled this from the subagent's final report. It is model output, not a human decision.

Orchestrator verification (2026-10-15):
- `verify-tests-ran.sh --check` reported FRESH (exit 0).
- New `tests/**` changes:
  - `tests/adversarial/.../SparkDriverSafetySpec.scala` (comment only)
  - `tests/integration/.../SparkPipelineAdversarialSpec.scala`
  - `tests/integration/.../support/SparkPipelineFixture.scala`
  - `tests/contracts/.../RunScopeConfigContractSpec.scala` (new)
- No new `modules/**` changes beyond Steps 1a and 1b.

## Report (verbatim in substance)

- STATUS: COMPLETE. OWNER: test-engineer.
- Updates:
  - **(1a)** run2 now uses a different snapshot label. "snapshotId" is in the volatile set, and preconditions prove the column differs, so the test no longer passes by coincidence.
  - **(1b)** run3 asserts per-record `runId` and `snapshotId` and the s3vectors v2 fields. Shared keys carry differing (runId, snapshotId), and their number equals the number of unchanged-text documents.
  - **(1c)** NIT-A re-check: the `Vector(g, b, q).collect` pin still holds. The scope Either is outside the Vector, and a comment now says so. The other pins in changed files were re-checked and stand.
- New tests (11):
  - SparkPipelineAdversarialSpec (5):
    - a full run gets its own run ID and directory, and the bounded directory is byte-for-byte unchanged;
    - all 28 logical tables and every summaryId are identical across scopes;
    - the manifest `runScope` parses with `RunScope.parse`;
    - every manifest metadata column is present and non-null on every record (windowKey is NULL exactly for paper and topic), found through the manifest as a loader would find it;
    - an explicit `bounded` and a padded `" full "` give the same run identity.
  - RunScopeConfigContractSpec (6):
    - the real loader default and environment override;
    - 16 look-alike values rejected (Unicode look-alikes, NBSP, BOM, zero-width space, NEL, and others);
    - blank is a loader error, never the default;
    - file-layer acceptance and rejection;
    - a rejected scope writes no output (structural check);
    - the scope is in the run digest, never in the summary digest.
- Commands:
  - targeted testOnly: 66/66 passed.
  - `sbt check`: EXIT=0 in 1102 s. Blocks: 272/0, 145/0 with 1 canceled (pre-existing symlink-permission environment), 339/0 (tests/**, was 328), 70/0, 135/0. markTestRun wrote the marker.
  - `--check` reported FRESH.
- Risks:
  - The tests/** block now takes about 18 min (was about 14).
  - **Possible core gap:** `String.trim` strips every character ≤ U+0020, control characters included. So `"\u001Ffull"` from the environment is accepted as `full`, while the documented rule says "surrounding whitespace". Decision for domain-engineer and the human.
  - The "writes no output" contract test is structural.
- Backlog items were not touched.
