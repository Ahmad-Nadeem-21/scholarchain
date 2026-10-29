# Phase 7 Step 1c: code-reviewer report (Steps 1a, 1b and the test-engineer follow-up)

Assembled by the orchestrator from the subagent's final report (model output, not a human decision).

**Verdict: APPROVE.** Critical 0, major 0, minor 0, nit 5.

## Verified (summary)

1. **D-04 m1.** s3vectors.json carries a top-level `runScope` and `snapshotId`, plus `overwrittenMetadataColumns` = [runId, snapshotId, sourceVersion, metricVersion, evidenceIds] (`RunReport.scala:241-261`). Every column is present per record, and only `windowKey` may be NULL, for paper and topic (`Summaries.scala:598-619`; `PipelineSpec.scala:720-737`; `SparkPipelineAdversarialSpec.scala:1224-1283`).
2. **D-04 m2.** Core `run.scope` is strict and required. The default `bounded` lives only in `reference-v1.yaml:16`, and Spark has no fallback (`SparkJobSettings.scala:286-295`).
3. **D-02.** The `summaryId` formula is unchanged. Scope enters only `canonicalJson`, `digest` and the run ID, while `summarySourceVersion` uses `summaryConfigDigest`. Tests cover both directions.
4. **Run identity.** The collision claim is correct (`SparkAnalytics.scala:120-122`). The fix covers the run ID, the output directory (`:118`) and the checkpoint directory (`:126`).
5. **Version bumps.** They are consistent, and no `-v1` reference remains outside `docs/agent-runs/**`.
6. **NIT-A pins.** All pins in changed files still match their receivers. No new driver collection.
7. **config_version 1.** Safe with the loader semantics (`Config.scala:180-186`). The decision stays with the human.
8. **Ownership, provenance, hardcoding.** All fine.

## Findings (all nit)

- **N1 (domain-engineer).** `Config.scala:196-197,233` uses `String.trim`, which strips control characters (`"\u001Ffull"` is accepted as `full`). The docs at `Config.scala:286-290` and `Enums.scala:167-169` overstate the strictness. Fix the code or the docs, and add a test.
- **N2 (test-engineer).** `RunScopeConfigContractSpec.scala:56-59` uses invisible literal characters. Use `\u` escapes.
- **N3 (spark-engineer, test-engineer).** The "no output written" assertions are vacuous (`RunScopeSpec.scala:58-68`, `RunScopeConfigContractSpec.scala:128-138`). Make the `main` composition testable or document the limitation.
- **N4 (spark-engineer).** `modules/spark/README.md:20-21` implies an absent key is an error. In fact the reference default `bounded` applies.
- **N5 (spark-engineer).** No golden value pins `summaryConfigJson` or `summaryConfigDigest`.

## Open questions

- **Q1.** Is `summaryConfigJson` byte-identical to the Phase 6 `canonicalJson`? The reviewer could not check: the GitHub MCP returned `401 Bad credentials`.
  - **Resolved by the orchestrator (read-only `git diff 02a421b -- modules/spark/src/main/scala/scholarchain/spark/config/SparkJobSettings.scala`, 2026-10-15).**
  - The Phase 6 body was `ujson.write(EffectiveConfig.sortKeys(ujson.Obj("job" -> job, "core" -> core)))`. The new `summaryConfigJson` is `ujson.write(EffectiveConfig.sortKeys(logicalObj))`, where `logicalObj` returns that same `ujson.Obj("job" -> job, "core" -> core)`. The `job`/`core` construction between them is unchanged (no diff hunk).
  - `canonicalJson` adds `core.run.scope` to a freshly built `logicalObj`, so the change does not leak.
  - Conclusion: byte-identical. N5 (a golden test) remains a useful guard against future drift.
- **Q2 (human).** Should the Neptune and DynamoDB loaders also refuse mixed-scope loads? That would need `runScope` in those manifests and in the DynamoDB run record. D-04 requires it only for s3vectors.
- **Q3 (human).** Pending decisions:
  - keep `config_version` at 1;
  - confirm the manifest v2 and summary schema v2 bumps;
  - confirm that `snapshotId` is the job snapshot label.
- **Credentials (human).** The GitHub MCP token returned 401. Under decision 6, the human handles it.
