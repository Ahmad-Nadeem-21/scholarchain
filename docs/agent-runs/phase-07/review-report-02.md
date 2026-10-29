# Phase 7 step 2f: code-reviewer report (repair round 2a-2e plus D-05)

Assembled by the orchestrator from the subagent's final report. This is model output, not a human decision. The GitHub MCP was unavailable, so the review used working-tree files and step reports.

**Verdict: APPROVE.** Critical 0, major 0, minor 3, nit 3.

## Findings

| # | Sev | Where | Owner | Finding | Fix |
|---|---|---|---|---|---|
| m1 | minor | `modules/core/src/test/scala/scholarchain/core/ConfigHygieneSpec.scala:9-10` vs `:33-48, 51, 80, 86, 144, 170, 172, 179, 189, 193, 213` | domain-engineer | The header says the spec has no literal invisible characters, yet it holds literal U+00AD, U+200B-200F, U+202E, U+2066, U+2069, U+2060, U+FEFF, U+2028, U+2029, U+00A0, U+2003, U+202F, U+3000, private-use and U+FFFF. This is the N2 defect class in a file new this round. test-engineer's N2 scan covered only `tests/**`. | Use `\uXXXX` escapes and add a code-point guard. |
| m2 | minor | `Config.scala:200` (`config_version` error), `YamlSubset.scala:129` (`unsupported escape`), lesser `Config.scala:170` (config-file path) | domain-engineer | These errors echo raw forbidden characters. That breaks the N1 rule that errors show values escaped, and allows log or display spoofing, e.g. via U+202E. | Use `ConfigText.escape` and add tests. |
| m3 | minor | `Export.scala:125, 145` (`RunScopeRule` text shipped in all four manifests), `README.md:228`, `RunScopeSpec.scala:196-198`, `SparkPipelineAdversarialSpec.scala:340-343` (pinned text) | spark-engineer; test-engineer for the pinned literal | The rule text says runScope is "never part of any key or ID". runScope is in fact part of the run ID (via configDigest), and so of the DynamoDB `{runId}` key and the directory names. That is the approved design. The false statement would reach storage-engineer's contract. | Reword, e.g. "never part of any stable entity, edge, chunk or summary ID or key; it is part of the run ID (via configDigest)". |
| n1 | nit | `RunScopeSpec.scala:112` | spark-engineer | Literal U+200B. | Use `​`. |
| n2 | nit | `Enums.scala:165-167` | domain-engineer | The RunScope doc mentions only the vector loader. Under D-05, all four loaders refuse a mismatch. | Update the doc. |
| n3 | nit | `ConfigText.scala:33-43` | domain-engineer | Default-ignorable Mn/Lo code points pass the check: U+034F, Hangul fillers, variation selectors, U+17B4/5, U+180B-D/F. They render blank, and only free-text `models.*` IDs are exposed. | Optionally reject Default_Ignorable_Code_Point, or accept the gap. |

## Verified OK

The reviewer verified items 1-10:

1. D-05 is satisfied in all four manifests:
   - the DynamoDB run record has key `{runId}`, carries `runScope` as an attribute, and uses `attribute_not_exists`;
   - `snapshotId` appears only in the s3vectors manifest;
   - runScope is not in `summaryId`, `sourceVersion` or `summaryConfigJson`.
2. N1:
   - the character classes are rejected;
   - every section reader calls `clean`;
   - `checkAllValues` covers every contract key;
   - only U+0020 is trimmed;
   - the `(?s)` KeyLine change fails closed.
3. NIT-3:
   - each of the three limits comes from config, is enforced before any output, and is held in `operationalJson`;
   - input listing truly stops at limit+1;
   - no over-limit path writes output.
4. The settings v2 bump changes only metadata. The N5 golden test is not tautological.
5. N3: `main` uses the seam, and both specs would fail if a Left ran the job.
6. N2: `tests/**` is clean. N4: README is correct.
7. Backlog n1, n2, n4 and `runApproximateJob` are done. NIT-A pins match. There is no new driver collection.
8. 2c: the exemption covers exactly two paths. The `./project/project/` entry is unreachable because that path is pruned. This is harmless, but the build report's claim that the marker includes it is inaccurate.
9. 2e: the inventory citations match the source. Nothing in it authorizes deletion, and it uses placeholders only.
10. Ownership, provenance and configuration-driven thresholds are fine.

## Open questions (not findings)

1. Does `toIntOption` accept non-ASCII digits, e.g. `graph.max_windows: ٦٤`? (domain-engineer)
2. Should the contract ceilings (1024, 1000, 100000) stay as code constants? (human)
3. Local-filesystem listing memory, for local runs only.
4. Unowned untracked `tests/artifacts/spark-<uuid>` directories. Fix with a `.gitignore` entry (build-engineer) if the human wants it.
5. `LoadManifests.of` lets `extra` overwrite common fields. No caller does this today; a guard is optional (spark-engineer).

## Reviewer recommendation

Fix m3 before the storage-engineer dispatch, or at least correct the statement in that work order.
