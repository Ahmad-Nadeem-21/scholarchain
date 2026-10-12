# Phase 5 repair-05: entity-resolution-engineer, review-report-05 test and documentation items

Assembled by the orchestrator. Agent output below is verbatim and agent-generated. The human decision is quoted from the human's answer in the Phase 5 orchestrator session; this file records it but is not itself a ratification.

## Trigger

code-reviewer APPROVE with findings (`review-report-05.md`): m1-r04 minor; n1-r04, n2-r04 nits.

## Human decision (2026-10-05, Phase 5 orchestrator session)

Answer to the orchestrator's question: "All three now". Fix n2-r04 (pin er-policy-v2's hash), m1-r04 (restore a check that catches the R3 slow-scan regression) and n1-r04 (cleanup error must not hide the body's failure) before the gold evaluation, as test and documentation changes only.

## Orchestrator verification after the report

- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- `git status --porcelain`: the five `datasets/**` files (dataset-engineer), `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`. Nothing else.
- sha256, measured by the orchestrator, all unchanged from repair-04:
  - `er-policy-v1.json`: `52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce`
  - `er-policy-v2.json`: `2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e`
  - `er-review-queue-v2.jsonl`: `729f9950b43b09dbbed46229206007ba3ed6aa895b5a00b896373c261978e175`
  - `er-review-queue-v2.manifest.json`: `865cd2060793ea8648855a07869b21ea7330a99dac24f13b11d058f59a19bd4d`
  - `er-review-queue-v2.strata.jsonl`: `ce92d7eb5c44c96978a85374ac561ac23b34f45e56a2532e4a9a6fac91412eb2`
- The orchestrator did not list or read `gold/labels/` (human labeling in progress).
- The repair touched main code in one place: `ComponentGraph.edgesInCounted`, `private[er]` test instrumentation (output unchanged, per the agent). The orchestrator therefore routed it to a short code review.

---

## Agent report (verbatim)

STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5 repair-05. Fix n2-r04 (pin er-policy-v2 bytes in a test and state that v2 is final), m1-r04 (restore a regression check that detects edge scanning: a work counter independent of the output plus a 300 s wall-clock bound), and n1-r04 (a withTempDir cleanup failure must not mask the body's failure). Test and documentation changes only.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: The gold labels for `modules/entity-resolution/gold/queue/er-review-queue-v2.jsonl` (168 items) are still pending, so GoldEvalCli cannot run. Everything else in this repair is done. `sbt check` exited 0 after the last source change, and `verify-tests-ran.sh --check` reports FRESH.
NEXT GATE: code-reviewer re-reviews repair-05. The human records in human-gate.md that er-features-v2 and er-policy-v2 (sha256 2eab6a44…101e) are final, then finishes labeling. A fresh dispatch then runs GoldEvalCli with `--policy er-policy-v2` on the hold-out partition only.

### 1. Summary
All three findings checked against the code and accurate: m1-r04 (the repair-04 counter sat in a `.map` after the `flatMap`, counting output elements only); n1-r04 (cleanup ran in a `finally`, so a cleanup exception replaced the body's); n2-r04 (only v1 was byte-pinned). All three fixed and tested. The m1-r04 and n1-r04 tests were run against temporarily restored defective forms and failed; the fixed code was then restored. Policy bytes, gold/queue, and Phase 4 outcome tables unchanged.

### FILES CREATED
None.

### FILES MODIFIED (all under modules/entity-resolution/)
- `src/main/scala/scholarchain/er/ErVersions.scala`: doc only; policy-finality paragraph at :53-57.
- `src/main/scala/scholarchain/er/policy/ComponentGraph.scala`: test instrumentation only, `private[er] edgesInCounted` at :185-203.
- `src/test/scala/scholarchain/er/MatchPolicySpec.scala`: new v2 pin test at :44.
- `src/test/scala/scholarchain/er/PolicyV2Spec.scala`: R3 test (from :243) now has the work counter and the wall-clock bound.
- `src/test/scala/scholarchain/er/NoLabelLeakageSpec.scala`: `deleteTree` at :50-56, `withTempDir` with suppressed cleanup exceptions at :58-75, new test at :262.

### Main-code changes (disclosed)
1. `ComponentGraph.edgesInCounted` (`private[er]`, test instrumentation only): counter now counts at data access, 1 per per-block array read plus that array's length; a request for k blocks holding m edges costs exactly k + m. Returned edges are the same multiset, sorted the same way; `edgesIn` still delegates, output unchanged. Same out-of-range behaviour (`blockEdges(b)` throws in both forms). Doc comment states that an in-implementation counter only certifies the current implementation; a rewrite that drops or fakes the counter is caught only by the wall-clock bound.
2. `ErVersions`: doc comment only.
No policy, threshold, feature, dependency, or resolution-behaviour change.

### Per-item table
| Item | Fix | file:line | Test |
|---|---|---|---|
| n2-r04 | er-policy-v2 byte-pinned the same way as v1: CR stripped, then `ContentHash.of == "sha256:2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e"`. ErVersions states v2 is FINAL next to the feature-finality statement; any change after the first gold evaluation requires er-policy-v3. | MatchPolicySpec.scala:44-55; ErVersions.scala:53-57 | MatchPolicySpec "review-05 n2-r04: the final er-policy-v2 is byte-pinned before the first gold evaluation" |
| m1-r04 (a) work counter | Counter measured at data access. On the small graph, expected work for every single-block and two-block request computed from a naive `blockOf` filter, not from the counter: all blocks → blockCount + 9; empty set → 0. On the 400k chain every call must satisfy `work == bs.size + es.size` (2 per call, 100,000 total). Deterministic correctness checks kept. | ComponentGraph.scala:185-203; PolicyV2Spec.scala:243-255, :273-286 | PolicyV2Spec "review-03 R3: edge marking is proportional…" |
| m1-r04 (b) wall clock | 300 s bound on the 50,000-call scale loop, checked after every call, so a regression fails at ~300 s instead of the full 1388 s. Comment records the 1388 s of the repair-02 form. | PolicyV2Spec.scala:256-284 | same test |
| n1-r04 | `withTempDir(prefix, cleanup = deleteTree)`: if the body throws, cleanup runs, any cleanup exception attached with `addSuppressed`, body's exception rethrown; if the body succeeds, a cleanup failure propagates; links still deleted, never followed. The cleanup parameter exists only so a test can inject a failure. | NoLabelLeakageSpec.scala:50-75 | NoLabelLeakageSpec "review-05 n1-r04: a cleanup failure does not mask the body's failure" (:262): body exception surfaces with suppressed `cleanup failed`; a successful body still reports the cleanup failure; both trees removed; normal path returns the body's value. |

### COMMANDS RUN
1. `sha256sum` on both policy files and `git status --porcelain` before any change; both hashes as specified.
2. `sbt -batch -no-colors "entityResolution/scalafmtAll" "entityResolution/Test/scalafmtAll" "entityResolution/testOnly scholarchain.er.PolicyV2Spec scholarchain.er.MatchPolicySpec scholarchain.er.NoLabelLeakageSpec"` → `Tests: succeeded 48, failed 0, canceled 1`. R3 test 5.7 s.
3. Regression demo (a): temporarily restored the repair-02 scanning form (`blockOf.indices.filter(e => blocks(blockOf(e)))`) with the repair-04 output counter, and the old `try body finally cleanup` helper; `sbt -batch -no-colors "entityResolution/testOnly scholarchain.er.PolicyV2Spec scholarchain.er.NoLabelLeakageSpec -- -z R3 -z n1-r04"` → `Tests: succeeded 0, failed 2`: `1 did not equal 2 Set(0) (PolicyV2Spec.scala:251)`; `Some(java.io.IOException: cleanup failed) did not contain java.lang.IllegalStateException: body failed … (NoLabelLeakageSpec.scala:266)`.
4. Regression demo (b): helper restored; ComponentGraph changed to the scanning form with a faked counter `(out, blocks.size.toLong + out.size)`; `sbt -batch -no-colors "entityResolution/testOnly scholarchain.er.PolicyV2Spec -- -z R3"` → `*** FAILED *** (5 minutes, 4 seconds)`, `300008523300 was not less than 300000000000 marking exceeded 300 s after call 134544 (300008 ms) (PolicyV2Spec.scala:281)`. The wall-clock bound catches a scanning rewrite even when the counter passes. Fixed `edgesInCounted` then restored with the Edit tool.
5. `cd /c/Users/konum/Documents/scholarchain && sbt -batch -no-colors check > <scratchpad>/check-r05.log 2>&1; echo "sbt-exit=$?"` → `sbt-exit=0`.
6. `bash .claude/hooks/verify-tests-ran.sh --check` → `FRESH: …` (`hook-exit=0`).
7. `sha256sum` on both policy files and the three gold/queue files (read-only), then `git status --porcelain`.

### TEST RESULTS (final `sbt check`, exit 0, `[success] Total time: 423 s (0:07:03.0)`)
- `verifyBuildPins: 11 dependencies pinned from the ledger`
- `verifySourceCoverage: all 130 Scala/Java sources are checked`

| Module | Suites | Succeeded | Failed | Canceled |
|---|---|---|---|---|
| core | 7 | 229 | 0 | 0 |
| entityResolution | 11 | 145 | 0 | 1 |
| crossModuleTests | 28 | 245 | 0 | 0 |
| hadoop | 18 | 135 | 0 | 0 |

- entityResolution 145 (up from 143: the n2 and n1 tests). The canceled test is the existing `review A7: a symbolic link…` (no symlink rights).
- Log does not name modules; blocks assigned by matching suite counts to repair-04.
- R3 test 6.3 s in check, far below the 300 s bound.
- `markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run` (not written by hand).
- Phase4SampleSpec passed: `minor 11: the frozen er-policy-v1 outcome table is pinned` and `minor 11: the er-policy-v2 outcome table is pinned`.

### VALIDATION RESULTS
- Policy hashes unchanged: er-policy-v1.json `52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce`; er-policy-v2.json `2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e`.
- gold/queue hashes unchanged: er-review-queue-v2.jsonl `729f9950…e175`; manifest `865cd206…bd4d`; strata `ce92d7eb…12eb2`.
- Gold access: nothing under `gold/` written; `gold/labels/` not read, listed, opened, grepped, or written; Grep and find rooted at `src/`; only access to `gold/queue/` was `sha256sum`.
- `git status --porcelain`: only the five pre-existing `datasets/**` changes, `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`.

Gate status: no silent conflict merges PASS (no behaviour change); LLM can abstain PASS (unchanged); examples traceable PASS; human-reviewed gold labels NOT RUN (BLOCKED-ON human); separate precision and recall NOT RUN (no gold run yet); no label leakage PASS (NoLabelLeakageSpec passes; ErVersions text avoids labels tokens); `sbt check` PASS (exit 0, marker FRESH); match-policy review pending (code-reviewer).

### ASSUMPTIONS
- The n1 test needs the new `cleanup` parameter, so it would not compile against the repair-04 helper as written; demo (a) ran the same test against the old `try/finally` semantics with that parameter, and it failed.
- The 300 s bound assumes CI is not more than ~50× slower than this machine (fixed form ~6 s).

### RISKS
- The wall-clock bound can in principle flake on a very overloaded machine (~50× margin).
- A scanning regression takes ~5 minutes to fail under `sbt check` (fail-fast bound); the counter catches an honest scanning rewrite at once.
- Earlier risks unchanged: decision 1 under-merge, m1 score-only residual, version-of cost, terminal path cost.

### MANUAL ACTION REQUIRED
1. Record in human-gate.md that er-features-v2 and er-policy-v2 (sha256 2eab6a44…101e) are final before the first GoldEvalCli run.
2. Finish labeling `gold/queue/er-review-queue-v2.jsonl`.

### Open issues
- Versions: policy er-policy-v2 (final, byte-pinned), features er-features-v2 (final), normalizer er-normalize-v2, prompt er-adjudicate-prompt-v1. No model, no live calls.
- No confusion matrices, FPs or FNs until labels exist. Unresolved rate unchanged from repair-04 (researcher 0.5333, work 0, all 0.4812).
- Carried unchanged: ambiguous examples; deferred minors 9 and 10; unverified questions (S2 "arXiv" venue, DBLP bare-name variants, UMR/CNRS tokens).
- Declined requests: none.

### Handoff to orchestrator
Route to code-reviewer for repair-05, in order: (1) MatchPolicySpec.scala:44-55 and ErVersions.scala:53-57; (2) ComponentGraph.scala:185-203 with PolicyV2Spec.scala:243-286; (3) NoLabelLeakageSpec.scala:50-75 and :262. Orchestrator checks marker freshness. After APPROVE, the human records the finality decision, finishes labeling, and a fresh dispatch runs GoldEvalCli with `--policy er-policy-v2`, hold-out only.
