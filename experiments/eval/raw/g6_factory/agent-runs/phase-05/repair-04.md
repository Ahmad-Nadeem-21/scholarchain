# Phase 5 repair-04: entity-resolution-engineer, R1 residual decision plus review-report-04 nits

Assembled by the orchestrator. Agent output below is verbatim and agent-generated. Human decisions are quoted from the human's answers in the Phase 5 orchestrator session; this file records them but is not itself a ratification.

## Trigger

code-reviewer APPROVE with findings (`review-report-04.md`): m1 minor; n1, n2, n3 nits; human decision 1 (R1 residual) to be settled before the first GoldEvalCli run.

## Human decisions (2026-10-05, Phase 5 orchestrator session)

Answers to the orchestrator's questions:
- R1 residual: "Drop it as evidence". Remove `affiliation.name_similarity` from the researcher accept-qualifying list and the LLM-eligibility list; it stays a scored feature; only shared institution IDs count as affiliation evidence. Under this option m1 only affects scores.
- Nits: "Yes, include n1-n3".

The orchestrator's work order also said: m1 is not fixed (no human decision to change the stopword list) and is recorded as a score-only residual; er-features-v2 is declared final after this repair; and the same constraints as repair-03 apply (no access to `gold/labels/**`, `gold/queue/**` frozen, `er-policy-v1.json` frozen).

## Orchestrator verification after the report

- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- `git status --porcelain`: the five `datasets/**` files (dataset-engineer), `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`. Nothing else.
- sha256, measured by the orchestrator:
  - `er-policy-v1.json`: `52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce` (unchanged)
  - `er-policy-v2.json`: `2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e` (matches the agent's report)
  - `er-review-queue-v2.jsonl`: `729f9950b43b09dbbed46229206007ba3ed6aa895b5a00b896373c261978e175` (unchanged)
  - `er-review-queue-v2.manifest.json`: `865cd2060793ea8648855a07869b21ea7330a99dac24f13b11d058f59a19bd4d` (unchanged)
  - `er-review-queue-v2.strata.jsonl`: `ce92d7eb5c44c96978a85374ac561ac23b34f45e56a2532e4a9a6fac91412eb2` (unchanged)
- The orchestrator did not list or read `gold/labels/` (human labeling in progress).

---

## Agent report (verbatim)

STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5 repair-04. Apply human decision 1: remove `affiliation.name_similarity` from er-policy-v2's researcher `acceptRequiresAnyOf` and `llmRequiresAnyOf`. Record m1 as a known residual that affects the score only. Fix n1, n2, n3(a) and n3(b) from review-report-04.md. Declare er-features-v2 final.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: The gold labels for `modules/entity-resolution/gold/queue/er-review-queue-v2.jsonl` (168 items) are still pending, so GoldEvalCli cannot run yet. Everything else in this repair is done. `sbt check` passed (exit 0) after the last source change, and `verify-tests-ran.sh --check` reports FRESH.
NEXT GATE: code-reviewer re-reviews repair-04. The human finishes labeling and records in human-gate.md that the v2 feature definition is final. Then a fresh dispatch runs GoldEvalCli with `--policy er-policy-v2` on the hold-out partition only.

### 1. Summary
All four items are done, and every behaviour change has a test that failed on the repair-03 code. Under er-policy-v2, `affiliation.name_similarity` no longer qualifies an accept or LLM eligibility; `affiliation.id_overlap` is now the only affiliation feature that does. On the Phase 4 sample, the outcome table, the unresolved rate, the queue and the strata did not change from repair-03.

### FILES CREATED
None.

### FILES MODIFIED (all under modules/entity-resolution/)
- `src/main/resources/scholarchain/entity-resolution/policy/er-policy-v2.json`: decision 1. sha256 `c191c85d…c036` → `2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e`.
- `src/main/scala/scholarchain/er/ErVersions.scala`: n1 wording, the m1 residual record, and the finality statement (decision 4).
- `src/main/scala/scholarchain/er/policy/MatchPolicy.scala`: doc only; neither qualifying list contains `affiliation.name_similarity`.
- `src/main/scala/scholarchain/er/policy/ComponentGraph.scala`: n3(a). New `private[er] edgesInCounted` returning the edges and how many entries it examined. `edgesIn` delegates to it; output unchanged.
- `src/test/scala/scholarchain/er/PolicyV2Spec.scala`: decision 1 tests, the changed R1 control, the n2 comment, the n3(a) test. `a2Pair` gained parameters `affIdsOa`, `affIdsDb`, `asserted`.
- `src/test/scala/scholarchain/er/MatchPolicySpec.scala`: pinned qualifying lists and the extended exclusion list.
- `src/test/scala/scholarchain/er/NoLabelLeakageSpec.scala`: n3(b).
- Not modified: `er-policy-v1.json` (sha256 still `52bc3ab6…bce`), all of `gold/queue/**`, `gold/labels/**`, the prompt, anything outside the module.

### COMMANDS RUN
1. `sbt -batch -no-colors "entityResolution/testOnly scholarchain.er.PolicyV2Spec scholarchain.er.MatchPolicySpec -- -z repair-04 -z R1"` against the repair-03 policy, before the JSON edit → `Tests: succeeded 2, failed 5`. Failures: pinned lists (`Vector(... "affiliation.name_similarity" ...) did not equal Vector(...)` at MatchPolicySpec.scala:93); R1 control (`Accepted did not equal Unresolved`); D1 accept (`Accepted did not equal Unresolved`); D1 LLM (`1 did not equal 0 not eligible for the LLM`); D1 control.
2. `sbt -batch -no-colors "entityResolution/testOnly scholarchain.er.PolicyV2Spec -- -z \"D1 control\""` → `Accepted equaled Accepted (PolicyV2Spec.scala:562)`: expected failure (on repair-03, identical printed names with different affiliation IDs still qualified). The first half of the control (shared affiliation ID → ACCEPTED) passed on repair-03, as a control should.
3. Python edit of er-policy-v2.json removing the two list entries; LF endings kept (0 CR bytes).
4. `sbt -batch -no-colors "entityResolution/scalafmtAll" "entityResolution/Test/scalafmtAll" "entityResolution/test"` → `Suites: completed 11, aborted 0`, `Tests: succeeded 143, failed 0, canceled 1`.
5. A combined command (`S=...; mkdir -p $S; cd ... && sbt ... runMain ...`) was BLOCKED by guard-dangerous.sh (`unknown-cwd-target`, `cd` not first). Followed the guard's safe alternative: `mkdir -p <scratchpad>` alone, then a command starting with a plain `cd`.
6. `cd /c/Users/konum/Documents/scholarchain && sbt -batch -no-colors "entityResolution/runMain scholarchain.er.cli.ResolveCli --policy er-policy-v2 <phase4-sample inputs> --snapshot synthetic-sample --code-version 3693bb790b6b328eb9e3b6f6c4c1403dd435cac7 --decided-at 2026-10-04T00:00:00Z --output <scratchpad>/resolve-r04" "...QueueCli..."` → ResolveCli wrote its summary, `errors.jsonl` empty. ResolveCli's main exits the JVM, so the second command did not run.
7. Same `cd` plus `sbt` form, QueueCli alone with the repair-03 arguments (`--target 240 --minimum 150 --random-per-kind 10 --holdout-fraction 0.5`, same snapshot, code-version, decided-at), `--output <scratchpad>/queue-r04` → `"errors": []`, 168 items.
8. `sha256sum` and `diff` of the committed v2 queue files against the scratchpad copies (read-only on gold/queue).
9. Python read of `<scratchpad>/resolve-r04/decisions.jsonl` to find decisions carrying affiliation features.
10. `cd /c/Users/konum/Documents/scholarchain && sbt -batch -no-colors check > <scratchpad>/check-r04.log 2>&1` → `sbt-exit=0`.
11. `bash .claude/hooks/verify-tests-ran.sh --check` → `FRESH: …` (exit 0).
12. `git status --porcelain`: only the five `datasets/**` files (pre-existing), `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`.

### TEST RESULTS (final `sbt check`, exit 0, `[success] Total time: 422 s`)
- `verifyBuildPins: 11 dependencies pinned from the ledger`
- `verifySourceCoverage: all 130 Scala/Java sources are checked`
- core: 7 suites, 229 succeeded, 0 failed, 0 canceled.
- entityResolution: 11 suites, 143 succeeded, 0 failed, 1 canceled (5 more than repair-03's 138: three D1 tests in PolicyV2Spec, one pinned-list test in MatchPolicySpec, one cleanup-helper test in NoLabelLeakageSpec).
- hadoop: 18 suites, 135 succeeded, 0 failed.
- crossModuleTests: 28 suites, 245 succeeded, 0 failed.
- `markTestRun: all checks passed; wrote C:\Users\konum\Documents\scholarchain\.claude\.last-test-run`
- Log does not name modules; blocks assigned by matching suite counts with repair-03.
- Canceled test still `review A7: a symbolic link into a labels directory…` (no symlink rights); the cancel happens inside the new temp-directory helper, and the directory is still removed.

### Per-item table
| Item | Fix | file:line | Test |
|---|---|---|---|
| Decision 1 (R1 residual) | Removed `affiliation.name_similarity` from researcher `llmRequiresAnyOf` and `acceptRequiresAnyOf`. Weight (1.0) and stop-word filtering unchanged. | er-policy-v2.json:28-34, :35-40; MatchPolicy.scala:49-52 (doc) | PolicyV2Spec:517 (CS Oxford vs CS Cambridge plus the A2 pair: feature = 0.5, score ≥ 0.9, UNRESOLVED with `accept-lacks-qualifying-evidence`); PolicyV2Spec:530 (same setup without the profile assertion: score in the LLM band, 0 model calls, `llm-ineligible-no-non-name-evidence`); PolicyV2Spec:552 (control: a shared `openalex:I0000000041` → ACCEPTED; different IDs with identical printed names → not ACCEPTED) |
| Decision 1, R1 control update | The repair-03 test expected ACCEPTED from `{statistics, oxford}` vs `{oxford}`; now expects UNRESOLVED with `accept-lacks-qualifying-evidence`, still checks feature = 0.5 and score ≥ threshold. Reason: under decision 1 a printed-name overlap is score-only evidence, because it cannot tell a shared institution from a shared location, discipline or qualifier token. Explained in the test comment. | PolicyV2Spec:491-510 | itself |
| Decision 1, pinned lists | Exact pins for all four qualifying lists; the only `affiliation.*` entry in either researcher list is `id_overlap`. Weight 1.0 kept; stop-word list size 102 unchanged. `affiliation.name_similarity` added to the researcher exclusion list. | MatchPolicySpec:74, :90-115 | MatchPolicySpec:90 |
| m1 (decision 2) | Not fixed; stop-word list unchanged. Recorded as a known score-only residual in ErVersions: "universitaet" and "fuer" not covered, nor non-Latin forms such as "университет" and "институт". Since repair-04 it cannot qualify an accept or send a pair to the model. | ErVersions.scala:53-59 | none (documentation); behaviour covered by decision 1 tests |
| n1 | Absence rule reworded to the per-pair rule: a pair is comparable only if both names keep a token; feature absent only when no pair is comparable. | ErVersions.scala:41-46 | none (doc only); rule tested at FeaturesSpec:367 |
| n2 | R2 test comment corrected: C has no arXiv ID and can never be a version-of member; the repair-02 post-pass raised one version-of violation, on {P, S}. | PolicyV2Spec:~343-347 | none (comment only) |
| n3(a) | Wall-clock bound replaced by a deterministic step count. `edgesInCounted` counts edge entries examined. The test asserts each of the 50,000 calls examines exactly as many entries as it returns (1), total examined equals the 50,000 marked edges, plus a counter self-check on the small graph (9 blocks' entries → 9). A full scan would examine 400,000 entries per call. | ComponentGraph.scala:183-196; PolicyV2Spec:222-267 | PolicyV2Spec "review-03 R3…" |
| n3(b) | `withTempDir` deletes the tree deepest paths first, also when the body fails; links deleted, not followed. `entryCount` closes the `Files.list` stream. Applied to all three temp-dir tests: `er-leak` (second temp directory `er-leak-out` now a subdirectory), `er-realpath`, `er-leak-link`. | NoLabelLeakageSpec:44-60, :124, :161, :178, :215, :218 | NoLabelLeakageSpec:233 "review-04 n3: … deletes its tree, also after a failure" |
| Decision 4 | ErVersions states er-features-v2 is FINAL; after the first gold evaluation any feature-definition change needs a new feature version and a new policy version. | ErVersions.scala:48-51 | none (doc) |

### v2 policy diff since repair-03 (version string still er-policy-v2)
```
     "llmRequiresAnyOf": [
       "coauthor.overlap",
       "affiliation.id_overlap",
-      "affiliation.name_similarity",
       "work.linked",
       "id.asserted.agree",
       "citation.overlap"
     ],
     "acceptRequiresAnyOf": [
       "coauthor.overlap",
       "affiliation.id_overlap",
-      "affiliation.name_similarity",
       "work.linked",
       "citation.overlap"
     ]
```
Nothing else changed: thresholds, bands, biases, weights (incl. `affiliation.name_similarity` 1.0), reliabilities, LLM limits, rules, work lists, `featureParams` (102 stop words). Only code-defined change is the test instrumentation `edgesInCounted`; resolution behaviour unchanged.

### v2 outcomes on the Phase 4 sample (observed, not gold)
| Kind | Path | Outcome | v2 (repair-03) | v2 (repair-04) |
|---|---|---|---|---|
| RESEARCHER | EXACT_ID | ACCEPTED | 21 | 21 |
| RESEARCHER | EXACT_ID | REJECTED | 1 | 1 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | ACCEPTED | 29 | 29 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | UNRESOLVED | 4 | 4 |
| RESEARCHER | PROBABILISTIC | ACCEPTED | 4 | 4 |
| RESEARCHER | PROBABILISTIC | REJECTED | 1 | 1 |
| RESEARCHER | PROBABILISTIC | UNRESOLVED | 60 | 60 |
| WORK | EXACT_ID | ACCEPTED | 13 | 13 |

Unresolved rate: researcher 0.5333, work 0, all 0.4812 (unchanged). Conflict rate 0; 0 component violations; 0 downgraded edges. Pinned table unchanged and passes. Why nothing moved: only 3 sample decisions carry `affiliation.name_similarity` (1.0), all EXACT_ID accepts on ORCID, where the accept-evidence rule does not apply; all 4 PROBABILISTIC accepts qualify through `coauthor.overlap`; no LLM-band decision relied on affiliation name for eligibility.

### Queue strata check (scratchpad only)
| File | Committed | Regenerated (scratchpad/queue-r04) | Result |
|---|---|---|---|
| er-review-queue-v2.jsonl | 729f9950…e175 | 729f9950…e175 | byte-identical |
| er-review-queue-v2.strata.jsonl | ce92d7eb…12eb2 | ce92d7eb…12eb2 | byte-identical |
| er-review-queue-v2.manifest.json | 865cd206…bd4d | 01a85866…b947 | one line differs: `runId` `db65143f…` → `e99cbd4f…` (derived from the policy file digest) |

Strata do not move; committed queue not rewritten.

### Gold access confirmation
Nothing under `gold/` written; all `gold/queue/**` hashes match repair-03. `gold/labels/` not read, listed, opened or written: module listing used `find … -path ./gold/labels -prune`; Grep searches rooted at `src/` or `src/main`; only reads of `gold/queue/` were `sha256sum` and `diff`.

### Gate status
- No silent conflict merges: PASS (change can only turn ACCEPTED into UNRESOLVED).
- LLM can abstain: PASS (unchanged); ineligible pair makes 0 calls.
- Examples traceable to source: PASS.
- Human-reviewed gold labels: NOT RUN (BLOCKED-ON human).
- Separate precision and recall: synthetic fixtures only; no gold run.
- No label leakage: PASS (NoLabelLeakageSpec; policy contains no "label" token).
- `sbt check`: PASS (exit 0, marker FRESH).
- Match-policy review: pending (code-reviewer).

### VALIDATION RESULTS
er-policy-v1 sha256 `52bc3ab6…bce` unchanged and pinned by a test. Queue hashes unchanged. Marker FRESH; `.claude/.last-test-run` written only by `sbt check`'s `markTestRun`.

### ASSUMPTIONS
- Decision 1's LLM test removes the profile assertion, because `id.asserted.agree` is itself in `llmRequiresAnyOf`; with it present the pair is eligible whatever its affiliation. The test asserts the precondition that the score lies in the LLM band and `id.asserted.agree` is absent.
- n3(a): the step counter counts work in the current implementation; "a full scan would examine 400,000 per call" is reasoning about the old algorithm, which is not instrumented.

### RISKS
- Decision 1 can only under-merge: a homonym pair whose only non-name evidence is the same printed institution, with no affiliation IDs, stays UNRESOLVED and is not sent to the model. Hits sources without institution IDs (e.g. DBLP or Crossref affiliation strings) hardest. The gold evaluation will show the effect on researcher recall on the PROBABILISTIC path.
- m1 remains a score-only residual (ErVersions.scala:53-59).
- Earlier risks carry over: generic-only institution names lose the feature; version-of check O(preprints × DOI members); terminal path cost.

### Open issues
- Versions: policy er-policy-v2 (sha256 `2eab6a44…101e`), features er-features-v2 (final), normalizer er-normalize-v2, prompt er-adjudicate-prompt-v1. No model, no live calls.
- Researcher qualifying features. Accept: coauthor.overlap, affiliation.id_overlap, work.linked, citation.overlap. LLM eligibility: the same plus id.asserted.agree.
- No confusion matrices, FPs or FNs until labels exist. Ambiguous examples unchanged from repair-01. Minors 9 and 10 still deferred. Unverified questions carried from review-04 (S2 "arXiv" venue, DBLP bare-name variants, UMR and CNRS tokens); after decision 1, Q3 affects the score only. Declined requests: none.

### MANUAL ACTION REQUIRED
1. Finish labeling `gold/queue/er-review-queue-v2.jsonl`.
2. Record in human-gate.md: decision 1 applied; m1 accepted as a score-only residual; er-features-v2 and er-policy-v2 final before the first GoldEvalCli run.

### Handoff to orchestrator
Route to code-reviewer for repair-04, checking in order: er-policy-v2.json:28-40; PolicyV2Spec:491-580; MatchPolicySpec:90; ComponentGraph.scala:183-196 with PolicyV2Spec:222-267; NoLabelLeakageSpec:44-60 and :233; ErVersions.scala:37-60. Check marker freshness. After APPROVE and labeling, a fresh dispatch runs GoldEvalCli with `--policy er-policy-v2`, hold-out only; its runId will differ from the committed manifest's; only `policyVersion` is cross-checked.
