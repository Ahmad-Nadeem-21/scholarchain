# Phase 5 commands: deterministic output the gate relies on

Assembled by the orchestrator. Every command below was run by the orchestrator on 2026-10-11, after the gold evaluation and the addendum, with no source change in between. Output is verbatim (filtered with `grep` where noted). Working directory: `C:\Users\konum\Documents\scholarchain` (Git Bash path `/c/Users/konum/Documents/scholarchain`) unless stated.

Agent-run commands (sbt check runs inside repairs, GoldEvalCli, QueueCli) are recorded in each agent's verbatim report in `agent-report.md`, `repair-01.md` … `repair-05.md`, `gold-eval.md` and `dataset-report.md`. This file records only what the orchestrator itself observed.

## 1. Final `sbt check`

Command:
```
cd /c/Users/konum/Documents/scholarchain && sbt -batch -no-colors check > <scratchpad>/final-check.log 2>&1; echo "sbt-exit=$?"
```
Exit: `sbt-exit=0`

Key lines (`grep -E "verifyBuildPins|verifySourceCoverage|Suites: completed|Tests: succeeded|All tests passed|markTestRun|\[success\]|\[error\]|failed"` over the log):
```
[success] Total time: 5 s, completed Oct 11, 2026, 10:35:45 PM
[success] Total time: 0 s, completed Oct 11, 2026, 10:35:45 PM
[info] verifyBuildPins: 11 dependencies pinned from the ledger
[success] Total time: 0 s, completed Oct 11, 2026, 10:35:45 PM
[info] verifySourceCoverage: all 130 Scala/Java sources are checked
[success] Total time: 0 s, completed Oct 11, 2026, 10:35:46 PM
[success] Total time: 5 s, completed Oct 11, 2026, 10:35:50 PM
[info] verifyBuildPins: 11 dependencies pinned from the ledger
[info] verifySourceCoverage: all 130 Scala/Java sources are checked
[info] Suites: completed 7, aborted 0
[info] Tests: succeeded 229, failed 0, canceled 0, ignored 0, pending 0
[info] All tests passed.
[info] Suites: completed 11, aborted 0
[info] Tests: succeeded 145, failed 0, canceled 1, ignored 0, pending 0
[info] All tests passed.
[info] - through dblp-extract: a file of exactly the prologue bound is rejected, not failed (3 seconds, 387 milliseconds)
[info] Suites: completed 28, aborted 0
[info] Tests: succeeded 245, failed 0, canceled 0, ignored 0, pending 0
[info] All tests passed.
[info] Suites: completed 18, aborted 0
[info] Tests: succeeded 135, failed 0, canceled 0, ignored 0, pending 0
[info] All tests passed.
[info] markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run
[success] Total time: 360 s (0:06:00.0), completed Oct 11, 2026, 10:41:51 PM
```
The `failed` match on the dblp-extract line is a test name ("…rejected, not failed"), not a failure. The log does not name modules; by suite count the blocks are core (7 suites, 229), entityResolution (11, 145, 1 canceled: the Windows symlink test `review A7`, canceled by `assume` because this account cannot create symlinks), crossModuleTests (28, 245), hadoop (18, 135).

## 2. Marker freshness

```
bash .claude/hooks/verify-tests-ran.sh --check; echo "verify-exit=$?"
```
```
FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.
verify-exit=0
```

## 3. Dataset gates

```
bash datasets/scripts/validate-datasets.sh 2>&1 | tail -3; echo "validate-exit=${PIPESTATUS[0]}"; bash datasets/scripts/selftest.sh 2>&1 | tail -2; echo "selftest-exit=${PIPESTATUS[0]}"
```
```
  UNVERIFIED datasets.semantic_scholar.limitations[0]
  UNVERIFIED datasets.semantic_scholar.limitations[1]
RESULT: PASS (structure, prefixes, samples, checksums); placeholders remain, see markers above
validate-exit=0

selftest: 59 passed, 0 failed
selftest-exit=0
```

## 4. Working tree

```
git status --porcelain
```
```
 M datasets/dataset-manifest.yaml
 M datasets/schemas/dblp-xml.md
 M datasets/schemas/manifest-fields.md
 M datasets/scripts/lib/validate_datasets.py
 M datasets/scripts/selftest.sh
?? docs/agent-runs/phase-05/
?? modules/entity-resolution/
```
`modules/entity-resolution/` is untracked, so `git status` cannot show changes inside it (review-report-07 n5). The hashes in section 5 and the FRESH marker are the evidence for its frozen artifacts.

## 5. Hashes of record

```
sha256sum modules/entity-resolution/src/main/resources/scholarchain/entity-resolution/policy/er-policy-v*.json modules/entity-resolution/gold/queue/er-review-queue-v2.* modules/entity-resolution/eval-results/gold-er-policy-v2/*; cat modules/entity-resolution/gold/labels/*.jsonl | sha256sum
```
```
52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce *modules/entity-resolution/src/main/resources/scholarchain/entity-resolution/policy/er-policy-v1.json
2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e *modules/entity-resolution/src/main/resources/scholarchain/entity-resolution/policy/er-policy-v2.json
729f9950b43b09dbbed46229206007ba3ed6aa895b5a00b896373c261978e175 *modules/entity-resolution/gold/queue/er-review-queue-v2.jsonl
865cd2060793ea8648855a07869b21ea7330a99dac24f13b11d058f59a19bd4d *modules/entity-resolution/gold/queue/er-review-queue-v2.manifest.json
ce92d7eb5c44c96978a85374ac561ac23b34f45e56a2532e4a9a6fac91412eb2 *modules/entity-resolution/gold/queue/er-review-queue-v2.strata.jsonl
e606054714a739645274c66db2adef3874e24e4f5d1bd201c30a2f4f134f392a *modules/entity-resolution/eval-results/gold-er-policy-v2/eval-report.json
d78f72af97033c198485a5a1881e1eb926e1da2eec925997134283a66bc6360a *modules/entity-resolution/eval-results/gold-er-policy-v2/eval-summary.txt
d176da840040ce24169f0a5d623e5007f89156203340bcb283b268235b9e6dbc *-
```
The last line is the concatenated gold label set (`gold/labels/er-gold-labels-ahmad-01..17.jsonl`, 168 labels). All values match those recorded in `repair-05.md`, `gold-eval.md` and `gold-eval-addendum.md`.

```
sha256sum docs/agent-runs/phase-05/gold-eval-addendum.md
```
```
b8c1dabdcd9934271a4d848c727badc924c805c494732610f18c449791f691d4 *docs/agent-runs/phase-05/gold-eval-addendum.md
```

## 6. Gold label check (before the evaluation)

Python, read-only, run from `modules/entity-resolution/gold`:
```
labels 168 bad 0
dupes: []
unknown ids: []
unlabeled: 0
label values: Counter({'MATCH': 125, 'NON_MATCH': 41, 'AMBIGUOUS': 2})
formats: Counter({'er-gold-label-v1': 168})
entityKind mismatches: 0
```
