# Phase 6 test report: test-engineer, repairs 05, 08, 10 and 12

Assembled by the orchestrator. Each section is a **faithful summary, labeled as such**, of test-engineer's final report for that repair; none is verbatim. The full reports were delivered in the 2026-10-14/15 orchestrator session. Agent-generated, not a human decision.

Not included: test-engineer's first Phase 6 dispatch, the adversarial Spark suites written before review #1. That dispatch ran in the earlier orchestrator session (`b9837523…`), was cut off once by a rate limit and then resumed. Its report is in that session's transcript, not here.

Repair records: `repair-05.md`, `repair-08.md`, `repair-10.md`, `repair-12.md`. Gate runs: `commands.md`.

---

## 1. Repair-05: `tests/**` updated for the Spark adoption (faithful summary)

- **STATUS:** COMPLETE.
- **Files changed:** `SparkDriverSafetySpec.scala` (rewritten), `SparkPipelineAdversarialSpec.scala`, `support/SparkPipelineFixture.scala`. Only `tests/**`; diff `evidence/tests-r05.diff`.
- **Full `sbt check`** (`evidence/te-r05-full-check.log`): EXIT=0, wall 1017 s (sbt 979 s).
  - core 264, ER 145 (1 canceled), hadoop 135, crossModuleTests 304, sparkAnalytics 47 (4 suites); 0 failed;
  - `markTestRun` ran, and the marker check reported FRESH.
- **Constraint 1, v2 IDs from code.** A new fixture helper, `identities(works, linked)` (`SparkPipelineFixture.scala:94`):
  - turns unlinked mentions into singletons;
  - calls `ResearcherAnchor.assign` once over the run, then `ResearcherId.anchored`;
  - requires every singleton to equal `unlinked` and every ID to be distinct.

  The v1 helper is removed, and no `scr:v2:` string appears in `tests/**`.
- **Constraint 2, temporal.** The test asserts all six deltas `isNullAt` for Q (W3→W4), plus the reverse case for X.
- **Constraint 3, driver safety.**
  - The detector blanks comments and strings, scans the joined source for `\.(collect|first|head|take|tail)\b`, reads the receiver chain backwards, and excludes a call only when the receiver is a proven Scala collection or String.
  - `RunContext.scala:178` is excluded by type context, not by allowlist.
  - Allowlist entries are `Allowed(file, receiver, chain, count, why)` with per-entry and per-file counts.
  - New entry: `Identity.scala:227`, bound 3 × 4 = 12. Changed entry: `InputDigests.scala:103`, one pair per input file.
  - Negative probes for Dataset forms.
- **Constraint 4, cross-module IDs.** `componentId` is checked against `ComponentId.ofMembers` (`:696`), `communityId` against `CommunityId.of` (`:724`), and `pathId` against `PathId.of` (`:760`). Also:
  - a run invariant on anchored and unshared IDs (`:416`);
  - an anchor-equivalence test with `assign` (`:387`), including a contested key;
  - an M1 flag-and-audit test (`:455`).
- **Changed expectations:** every researcher ID moved from v1 to v2, through assign/anchored and unlinked. `:332`'s expectation is now `unlinked` instead of `provisional`. The temporal delta is now null instead of −3.0. Two fixture inputs were added. No structural assertion was loosened.
- **Advisory (later repair-06):** `Decoders.scala:166` did not check `matchPath`. That made the `Identity.scala:227` bound depend on the input being well-formed, and let bad values into counter names.
- **Risks:** the detector uses lexical, per-file type context, fails closed, and does not model infix.

## 2. Repair-08: `SparkDriverSafetySpec` after repair-06 (faithful summary)

- **STATUS:** BLOCKED-ON orchestrator (the full check was pending).
- **File changed:** `SparkDriverSafetySpec.scala` only; diff `evidence/tests-r08.diff`.
- **Isolated runs:** scalafmtOnly exit 0 (`r08-fmt.log`); `testOnly SparkDriverSafetySpec` exit 0, 11 succeeded, 0 failed (`r08-test1.log`).
- **Decoders fix, in the detector.**
  - `PatternExtractors = Map("ujson.Str" -> "String")`.
  - A `case` pattern binding through a fully qualified `ujson.Str(v)`, before `=>` and outside any guard, proves `v: String`.
  - No rule is keyed on the method name, the constant or the file.
- **Allowlist.** The `Identity.scala` entry was updated to the `isin(KnownPaths)` chain. Its comment: at most 3 × 4 = 12, enforced by the decoder plus `isin`, tested by `MatchPathRejectSpec`.
- **Tests.**
  - The production Decoders `take` is excluded.
  - Positive: the exact production shape is excluded.
  - Negative: 8 variants of the same shape are still flagged: Dataset or RDD parameter or val, `case Some(v)`, `case Wrapper(v)`, a later shadowing Dataset, an expression `ujson.Str(v)`, a guard, an unqualified `Str(v)`.
- **Risks:** a user-defined `object ujson` would be trusted. A multi-line `case` pattern fails closed.
- **Expected count:** it predicted 306. The orchestrator noted the correct figure is 307, and run 9 confirmed 307.

## 3. Repair-10: MAJ-1 pinned exclusions, MIN-1, MIN-4, NIT-2 (faithful summary)

- **STATUS:** BLOCKED-ON orchestrator.
- **Files changed:**
  - modified `SparkDriverSafetySpec.scala` (from 11 tests to 20);
  - created `tests/contracts/.../SparkErMatchPathContractSpec.scala` (3 tests).

  Diff `evidence/tests-r10.diff`.
- **Isolated runs.**
  - scalafmtOnly first failed with exit 1 on its own unclosed-comment defect (`tests/**` in a Scaladoc); fixed, then exit 0.
  - `testOnly` of both specs: exit 0, 23/0.
  - `TestRegistrationSpec`: 2/0; 319 registered.
  - Logs `r10-*.log`.
- **MAJ-1.**
  - A pinned list `Pin(file, receiver, chain, count, why)` with 6 entries:
    - `Decoders` `v.take`;
    - `RunReport` field-name `collect`;
    - `RunReport` `distAggs.head` and `.tail`;
    - `RunContext` Vector `take`;
    - `SparkJobSettings` `Vector(...).collect`.
  - Checked both ways: unlisted calls, stale entries, count mismatches, duplicates and per-file totals all fail.
  - No scope logic. The doc now says the type rule is a heuristic.
  - Probes show that review counter-examples 1-3 fail the audit. #1 uses `println(v.length)`, because the literal form was already caught.
- **MIN-1.**
  - `\.\s*` (spaces, comments, a trailing dot), backticks, infix and postfix with keyword exclusions.
  - Forbidden gains `collectAsMap`, `countByValue(Approx)`, `countByKey(Approx)`, `takeOrdered`, `takeSample`, `top`, `lookup`, `collectAsync`, `takeAsync`, `runJob`, `submitJob` and the collection accumulators.
  - The production scan is unchanged: 19 calls, 0 forbidden.
- **MIN-4.**
  - `ErMatchPaths == MatchPath.values.map(_.wire)`.
  - Decode through ER's own codec.
  - The rule/score split matches `Resolver.scala:755-756` and `Evaluator.scala:243`.
  - No build change was needed.
- **NIT-2:** `fileMatches` with a `/` boundary.
- **Fixtures:** no D-02 change needed.
- **Risks:**
  - a call moved within its file with the same chain;
  - lexical infix limits;
  - single-value RDD actions not forbidden.

## 4. Repair-12: MIN-B, MIN-C, NIT-A, NIT-C (faithful summary)

- **STATUS:** BLOCKED-ON orchestrator.
- **Files changed:** `SparkDriverSafetySpec.scala` (from 20 tests to 28), `SparkPipelineAdversarialSpec.scala` (from 24 tests to 25). Diff `evidence/tests-r12.diff`.
- **Isolated runs.**
  - `r12-run1.log`: 24/4, the expected first run before the new pins existed.
  - `r12-run2.log`: 28/0.
  - `r12-run3.log`: 25/0.
  - Guard refusals (a python heredoc matching `.drop(`, and a non-first `cd`) were rewritten.
- **MIN-B.**
  - `reduce`, `fold`, `aggregate`, `treeAggregate` and `treeReduce` were added to `CollectingNames`.
  - Six `execute*` names were added to Forbidden.
  - New `leadingForm` for leading backticked infix.
  - New `valueImports` flags lowercase or backticked value imports; the reviewed production list is empty.
  - The production scan rose from 19 to 34 calls: 24 allowlisted (13 + 11 `Either.fold` "not an action:" entries) and 10 pinned (6 + 4: `Anchors.scala:111` `Seq.reduce`, plus `Option.fold` at `Decoders.scala:213`, `Export.scala:27` and `RunContext.scala:121`). 0 forbidden.
  - Negative tests:
    - 10 Dataset/RDD `reduce`/`fold`/`aggregate` forms, including the Anchors shape;
    - a Scala `Seq.reduce` outside the pinned file fails;
    - the `execute*` forms;
    - the leading-infix forms;
    - the import and export forms.
- **MIN-C.**
  - `summaryId` was removed from the volatile set, and `semantic/summaries` was added to the compared tables.
  - A new test runs a third snapshot with P03 retitled. Expected IDs come from both core `ChunkId.of` and `Summaries.summaryId`. Unchanged text must keep its ID and changed text must get a new one, and both cases must occur.
- **NIT-A:** the residual-risk paragraph lists the 6 pinned files, and a test checks that set.
- **NIT-C:** appending a Dataset `v.take` to the real `Decoders.scala` gives exactly "found 2, listed 1" plus the per-file total failure.
- **Gaps accepted by the human:** uppercase or package-rooted value imports; a local value named like a package root.
- **Final full check** (`commands.md` run 11): crossModuleTests 34 suites, 328/0.
