# Phase 7 fix round, step 2 (D-09 item 4): spark-engineer, m3 and n1

Assembled by the orchestrator from the subagent's final report (model output, not a human decision).

STATUS: BLOCKED-ON. BLOCKED-ON OWNER: test-engineer. This was expected: two tests in `tests/**` pin the old rule text.

## Final `RunScopeRule`

`Export.scala:144-149`. The string ships as `runScopeRule` in all four manifests:

> Refuse this run unless its runScope equals the runScope recorded on the target (Neptune graph, DynamoDB tables, S3 Vectors index, S3 load target); bounded and full runs never share a target. runScope is never part of any stable entity, edge, chunk or summary ID or key; it IS part of the run ID (via configDigest), and therefore of run-scoped keys such as DynamoDB {runId} and output/checkpoint paths.

## Changes

- `Export.scala`: the rule constant, plus the LoadManifests doc comment at lines 124-127.
- `README.md`: about line 228.
- `RunScopeSpec.scala`:
  - The pin uses `endsWith` on the approved sentence.
  - It asserts that the old phrase is absent.
  - n1: the test value is now built as `"raw" + new String(Character.toChars(0x200b)) + "bucket"`.
- `AnchorSpec.scala` (found by the scan): a literal U+00A0 at line 48 is now built from a code point (`Nbsp`), so the test value is unchanged. The doc comment at line 18 now uses `<nbsp>`.
- Two related comments in `RunReport.scala`, at lines 208 and 274, are still accurate and were not changed.

## Commands

| Command | Exit | Result |
|---|---|---|
| U+200B grep over `modules/spark/src/test` | 1 | no match |
| Invisible-class grep over `modules/spark` (after fix) | 1 | no match |
| `sparkAnalytics/testOnly RunScopeSpec AnchorSpec` | 0 | 12 passed |
| `sbt check`, first run | 1 | scalafmt failure in Export.scala |
| `scalafmtOnly` on Export.scala | 0 | file reformatted |
| `sbt check`, second run | 1 | 836 s; see below |
| `verify-tests-ran.sh --check` | 1 | STALE: Export.scala, AnchorSpec.scala, RunScopeSpec.scala |

Second `sbt check` run:
- Module test blocks: 304/0, 145/0 with 1 canceled, 79/0, 135/0.
- crossModuleTests: 352 passed, 2 failed. Both failures are in `SparkPipelineAdversarialSpec.scala`:
  - line 1120, in the run3 manifest checks;
  - line 1254, in the D-05 test.
- Both still pin "runScope is run metadata, never part of any key or ID".

## Risks

- The `runScopeRule` text in all four manifests changed.
- `LoadManifests.Version` stays `spark-load-manifest-v2`, which is not yet committed (D-05). A version bump is the reviewer's call.
