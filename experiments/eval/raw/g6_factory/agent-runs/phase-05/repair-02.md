# Phase 5 repair-02: entity-resolution-engineer fixes for review-report-02.md Part A

Assembled by the orchestrator. Agent output below is verbatim and agent-generated. Human decisions are quoted from the human's answers in the Phase 5 orchestrator session; this file records them but is not itself a ratification.

## Trigger

code-reviewer re-review (`review-report-02.md`): Part A REQUEST_CHANGES (A1 major; A2, A3, A4 minor; A5-A9 nits), owner entity-resolution-engineer. Part B (dataset manifest) APPROVE.

## Human decisions (2026-10-04, Phase 5 orchestrator session)

Answers to the orchestrator's questions:
- A1 placement: "Fix in v2" (v2 is unlabeled and unpublished; v1 stays frozen).
- Repair-02 scope: "A1-A4 + nits" (A1, A2, A3, A4, then A5-A9).
- A2: "Require it": a probabilistic ACCEPT needs at least one present, positive feature that is not a name feature, weak context (title, year, venue) or a profile-asserted identifier; otherwise UNRESOLVED.
- Queue and dataset follow-ups (multi-select): "Accept 168-item queue" was selected. "Keep key-prefix rule" and "Fix dataset nits B1-B3" were NOT selected: the key-prefix vs publtype question remains open, and B1-B3 are not being fixed in this phase.

The agent's run stalled once (stream watchdog) and was resumed with its context; it reports that nothing from repair-02 had landed before the stall.

## Orchestrator verification after the report

- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- `git status --porcelain`: the five `datasets/**` files (dataset-engineer, see `dataset-report.md`), `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`. Nothing else.
- `gold/labels/`: 0 entries.
- sha256, measured by the orchestrator:
  - `er-policy-v1.json`: `52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce` (same as after repair-01)
  - `er-review-queue-v2.jsonl`: `729f9950b43b09dbbed46229206007ba3ed6aa895b5a00b896373c261978e175`
  - `er-review-queue-v2.strata.jsonl`: `ce92d7eb5c44c96978a85374ac561ac23b34f45e56a2532e4a9a6fac91412eb2`
  - `er-review-queue-v2.manifest.json`: `865cd2060793ea8648855a07869b21ea7330a99dac24f13b11d058f59a19bd4d`

  All three queue files match the repair-01 values, so the committed queue is untouched as reported.

---

## Agent report (verbatim)

STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5 repair-02. Fix A1 (major), A2, A3 and A4 (minor), and A5-A9 (nits) from review-report-02.md inside er-policy-v2. er-policy-v1 stays frozen. No labels and no live model calls. I resumed after a stream stall: I checked the working tree first, and nothing from repair-02 had landed (every hash matched the repair-01 snapshot), so nothing was redone.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: `modules/entity-resolution/gold/labels/` is empty (`ls -A` prints nothing). Labeling `gold/queue/er-review-queue-v2.jsonl` is a human gold-set decision. Everything else is done, and `sbt check` passed after the last source change (marker FRESH).
NEXT GATE: code-reviewer re-reviews repair-02, A1 first (the work order requires that before labeling). Then the human labels er-review-queue-v2. Then a fresh dispatch runs GoldEvalCli, which now reports the hold-out partition only by default.

### 1. Summary
All nine findings are fixed in er-policy-v2. The work order said v2 is unlabeled and unpublished, so the version was not bumped. er-policy-v1.json is byte-identical (`52bc3ab6…bce`). On the Phase 4 sample, no decision and no stratum moved: the regenerated queue and strata are byte-identical to the repair-01 files. The committed queue is therefore untouched.

### 2. FILES CREATED (all under modules/entity-resolution/)
- `src/main/scala/scholarchain/er/policy/ComponentGraph.scala`: the A4 graph helper. It finds components and blocks (iterative Tarjan) and builds a block-vertex tree.

### FILES MODIFIED (all under modules/entity-resolution/)
- Main code: `ids/ExactIdentifiers.scala`, `policy/Resolver.scala`, `policy/MatchPolicy.scala`, `model/ErContext.scala`, `features/Features.scala`, `normalize/ErNormalize.scala` (new helper `hasDblpHomonymNumber`; output of existing functions unchanged), `cli/ErCli.scala`, `cli/GoldEvalCli.scala`, `cli/LabelPathGuard.scala`, `ErVersions.scala` (doc only).
- Policy: `src/main/resources/.../policy/er-policy-v2.json` (sha256 `8016411e…bbc0` → `7dd60eaa…81e3`).
- Tests: `PolicyV2Spec`, `FeaturesSpec`, `MatchPolicySpec`, `ResolverSpec`, `NoLabelLeakageSpec`, `Phase4SampleSpec`, `CliSpec`, `ReviewQueueSpec`.
- `gold/queue/README.md`: A9 wording, and the A8 output description.
- Not modified: `er-policy-v1.json`, the `er-review-queue-v1.*` and `er-review-queue-v2.*` files, the prompt, `gold/labels/**`, and anything outside my tree. The `datasets/**` changes in `git status` are dataset-engineer's, as before.

### 3. COMMANDS RUN
- `sbt -batch -no-colors "entityResolution/scalafmtAll" "entityResolution/Test/scalafmtAll" "entityResolution/test"`, run 1 → exit 1, 127 passed, 2 failed, 1 canceled. Both failures in ResolverSpec, both caused by the new rules:
  - `separate thresholds` (:274): its test-only policy accepted on bias alone, which A2 now blocks. Set `acceptRequiresAnyOf = Vector.empty` in that test-only policy, because the A2 rule has its own tests.
  - `researcher conflict` (:120): the asserted value `Pell Ruskin 0001` is not in that small snapshot, so A3 dropped it. Fix: a value with a DBLP homonym number (` NNNN`) is a person key by DBLP's own convention, even when the snapshot does not hold its record. Principle set before rerunning; sample unaffected (all its asserted DBLP values are known keys).
- Same command, run 2 → exit 0: `Tests: succeeded 130, failed 0, canceled 1`.
- QueueCli with the exact repair-01 arguments (`--policy er-policy-v2 --target 240 --minimum 150 --random-per-kind 10 --holdout-fraction 0.5`, same inputs, code-version `3693bb79…`, decided-at `2026-10-04T00:00:00Z`), writing to the scratchpad only → exit 0, `errors: []`.
- `sbt -batch -no-colors check` → exit 0: `verifyBuildPins: 11 dependencies pinned from the ledger`; `verifySourceCoverage: all 130 Scala/Java sources are checked`; core Suites 7, 229 succeeded, 0 failed; entityResolution Suites 11, 130 succeeded, 0 failed, 1 canceled; hadoop Suites 18, 135 succeeded, 0 failed; crossModuleTests Suites 28, 245 succeeded, 0 failed; `markTestRun: all checks passed; wrote …\.claude\.last-test-run`, `[success] Total time: 436 s`.
- `bash .claude/hooks/verify-tests-ran.sh --check` → `FRESH: …` exit 0.
- Guard events (disclosed): `command-too-long` (14718 chars) for a heredoc edit → Edit and a scratchpad script run by path. `unknown-cwd-target` for an edit combined with sbt → nothing ran; split into two commands as the guard suggests.

The canceled test is `review A7: a symbolic link into a labels directory is refused`: this Windows account cannot create symbolic links, so it ran `assume(...)` and canceled. A7 is still covered by `review A7: the real path, not only the name, is checked (resolver substituted)`, which passes.

### 4. Per-finding table

| Finding | Fix | file:line | Test(s) |
|---|---|---|---|
| A1 | VERSION_OF only with positive preprint evidence on the side without a DOI: arXiv DOI (10.48550), `arxiv:` record, DBLP `journals/corr/` key, or a CoRR/arXiv venue token. Otherwise UNRESOLVED on the EXACT_ID path with `arxiv-only-agreement`: no relation, no REJECT, no score or LLM override. Post-pass treats version-of as a hard non-match only with that evidence. | ExactIdentifiers.scala:246, :270, :292; Resolver.scala:310, :472; Resolver.scala:723 | PolicyV2Spec:244 (same work, DOI missing one side → UNRESOLVED, not REJECTED, 0 LLM calls); :259 (evidence → REJECTED with VERSION_OF); :269 (component test: OA–Crossref DOI edge stays ACCEPTED, 0 downgrades; control with evidence → 2 downgrades); FeaturesSpec:277 |
| A2 | Policy rule `acceptRequiresAnyOf` per kind. A PROBABILISTIC or LLM_ADJUDICATED ACCEPTED without a present, positive qualifying feature becomes UNRESOLVED (`accept-lacks-qualifying-evidence`, `rule:accept-evidence`). | Resolver.scala:567; MatchPolicy.scala:56; er-policy-v2.json | PolicyV2Spec:329 (score ≥ 0.90 from name, assertion, context alone → UNRESOLVED; one shared coauthor → ACCEPTED); :344 (LLM accept resting on an assertion → UNRESOLVED); :355 (WORK); MatchPolicySpec:59 |
| A3 | An asserted DBLP value counts only when it resolves to one DBLP person key: a known key, a homonym-numbered key, or a unique name or variant of a DBLP profile or mention. Other values dropped from identity checks (multi-valued test, asserted agree/disagree). Queue still shows raw assertions. | ExactIdentifiers.scala:304, :313; ErContext.scala:35, :43; MatchPolicy.scala:96 | PolicyV2Spec:397 (S2 list ["Bexley Tamarind","B. Tamarind"] → ACCEPTED, no `id-multivalued`; alias only → no disagree; DBLP-profile variant resolves); :445 (0001 and 0002 → still `id-multivalued`, also when the snapshot lacks the record) |
| A4 | O(n) grouping replaces the quadratic scan: by workId; by authoritative value per namespace; by arXiv ID for version-of. Each violation downgrades only ACCEPTED edges on some path between its members (blocks on the block-vertex-tree path). `maxComponentSize` removed (a policy file still setting it is refused). `componentViolations` and `componentDowngradedEdges` in ResolutionResult and summary.json. Deterministic. | Resolver.scala:655, :723; ComponentGraph.scala; ErCli.scala:117 | PolicyV2Spec:137 (2100-member consistent component, 0 downgrades); :168 (off-path edge stays ACCEPTED: 1 violation, 2 downgrades); :191 (graph unit test plus a 200000-edge chain); Phase4SampleSpec:76; MatchPolicySpec:135 |
| A5 | Chosen: document v1 as frozen in outcomes only. v1 runs write the `er-decision-v2` envelope (no relation) and the minor-13 digest. Chosen so as not to fork the envelope or reintroduce the minor-13 defect for v1. | ErVersions.scala:13 | Phase4SampleSpec:70 |
| A6 | Test renamed to "150 to 240 pairs". | ReviewQueueSpec:33 | same |
| A7 | Also checks the real path of the nearest existing ancestor (`toRealPath`). Doc says defence in depth and what it cannot catch (copied labels). | LabelPathGuard.scala:35, :42, :47 | NoLabelLeakageSpec:141 (passes); :153 (real symlink; CANCELED on this account) |
| A8 | `eval-report.json` and `eval-summary.txt` hold the hold-out partition only. Calibration only with `--include-calibration true`, in separate `eval-calibration-*` files. | GoldEvalCli.scala:44, :96 | CliSpec:75 |
| A9 | Neutral guidance: "third-party claims made by that profile's source. Weigh each one on its merits…". Policy no longer referenced. | gold/queue/README.md:71 | none (prose; human review) |

Each new behavior test fails on the repair-01 code, which REJECTED the A1 pair, ACCEPTED the A2 pair, gave `id-multivalued` for the A3 pair, and downgraded whole components.

### 5. v2 policy diff since repair-01 (version string unchanged per decision 1)
- `researcher.acceptRequiresAnyOf` added: [coauthor.overlap, affiliation.id_overlap, affiliation.name_similarity, work.linked, citation.overlap].
- `work.acceptRequiresAnyOf` added: [authors.overlap, id.repository.agree, citation.overlap].
- `rules.maxComponentSize: 2000` removed.
- `rules.assertedDblpRequiresKey: true` added.
- Code-defined changes (not policy values): version-of evidence requirement and `arxiv-only-agreement` (er-features-v2); A3 key resolution; homonym-number rule.
- Unchanged: all thresholds, bands, weights, biases, reliabilities, LLM limits, `llmRequiresAnyOf`.

Qualifying lists set from principle, before any run: every feature excluded unless it is evidence about the entity itself, independent of its label. Excluded: names (`name.*`); weak context (`work.title_similarity`, `work.year_closeness`, `work.venue_compatibility`); profile assertions (`id.asserted.*`); `work.same` (negative evidence) and `author.position_equal` (present only when `work.linked`, which already qualifies). Stated identifiers decide on the EXACT_ID path before scoring, so they never need to appear in the lists.

WORK gets the analogous rule: the title is to a work what the name is to a researcher, a non-unique label; year and venue are weak context. A score-based work ACCEPT must rest on authors, a repository or citations. First-author match and count ratio excluded (a single family token and a count). Under current v2 work weights title, year and venue alone cannot reach 0.95, so the rule is currently inert for works; it guards against future weight changes.

Corrected disclosure: the repair-01 claim "name-only + assertion = 0.82 < 0.90" left out context features. Name plus assertion plus same year, same venue and a similar title reaches about 0.918 after shrinkage (reviewer's arithmetic, reproduced in PolicyV2Spec:329). Under the new rule such a pair is UNRESOLVED. I cannot edit `repair-01.md` (human-owned), so the correction is recorded here.

Values set after observing outcomes: none. The homonym-number rule was added after a unit fixture failed; it follows DBLP's key convention and changes nothing on the sample.

### 6. v2 outcomes on the Phase 4 sample (observed, NOT gold)
Identical to repair-01:

| Kind | Path | Outcome | v1 | v2 (repair-01) | v2 (repair-02) |
|---|---|---|---|---|---|
| RESEARCHER | EXACT_ID | ACCEPTED | 48 | 21 | 21 |
| RESEARCHER | EXACT_ID | REJECTED | 2 | 1 | 1 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | ACCEPTED | 21 | 29 | 29 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | UNRESOLVED | 0 | 4 | 4 |
| RESEARCHER | PROBABILISTIC | ACCEPTED | 2 | 4 | 4 |
| RESEARCHER | PROBABILISTIC | REJECTED | 0 | 1 | 1 |
| RESEARCHER | PROBABILISTIC | UNRESOLVED | 47 | 60 | 60 |
| WORK | EXACT_ID | ACCEPTED | 13 | 13 | 13 |

Unresolved rate: researcher 0.5333, work 0.0000, all 0.4812 (v1: 0.3917 / 0 / 0.3534). Conflict rate 0. Post-pass: violations 0, downgraded edges 0. Pinned table unchanged. Why nothing moved: the 4 PROBABILISTIC ACCEPTED pairs already have a qualifying feature; no arXiv-only work pair in the sample; every asserted DBLP value is a known key; no component had a violation.

### 7. Queue status: UNTOUCHED
Regenerated in the scratchpad with the same split and inputs:

| File | Committed (repair-01) | Regenerated | Result |
|---|---|---|---|
| `er-review-queue-v2.jsonl` | `729f9950…e175` | `729f9950…e175` | byte-identical |
| `er-review-queue-v2.strata.jsonl` | `ce92d7eb…12eb2` | `ce92d7eb…12eb2` | byte-identical |
| `er-review-queue-v2.manifest.json` | `865cd206…bd4d` | `4d03d3ba…a7c` | one line differs |

Manifest diff is exactly one line: `"runId": "run:v1:db65143f8458b47c375cb42448c8d656"` → `"run:v1:2240c528003f358d9b7064c777bd66f4"` (runId derives from the policy file digest). Every count, cell, partition and version equal. Per decision 4 the committed files stay. When the eval runs, its runId will differ from the manifest's; policyVersion matches.

### 8. Gate status
- No silent conflict merges: PASS (A1 pair UNRESOLVED with no target; post-pass path-exact; CONFLICT and UNRESOLVED carry no target).
- LLM can abstain: PASS (unchanged); an LLM accept without qualifying evidence also stays UNRESOLVED.
- Examples traceable to source: PASS.
- Human-reviewed gold labels: NOT RUN (BLOCKED-ON human).
- Separate precision and recall: PASS on synthetic fixtures only.
- No label leakage: PASS (NoLabelLeakageSpec; real-path guard; hold-out-only output).
- `sbt check`: PASS (exit 0, marker FRESH).
- Match-policy review: pending (code-reviewer).

### 9. ASSUMPTIONS
- "Positive preprint evidence" is exactly the four kinds the review named. An arXiv ID or arxiv.org link alone is not evidence, because versions of record list their arXiv preprint too.
- `work.linked` holds for the whole arXiv-only shape, with or without evidence (author list shared either way).
- In the post-pass, id-disagree no longer exempts members that agree in another namespace: two identities in one ACCEPTED component are a violation. Stricter than repair-01; changes nothing on the sample.
- er-features-v2 corrected in place, consistent with decision 1.

### 10. RISKS
- Real-symlink test cancels on Windows accounts without symlink rights; substituted-resolver test covers the logic. Labels copied to a neutral path still undetectable (documented).
- A3 drops asserted DBLP values that resolve to no key in snapshots without DBLP data: loses evidence, fails toward fewer identity claims.
- Grouped constraints use transitive clustering: a member carrying two values in one namespace joins them, so a disagreement routed through it is not flagged. For persons the identity guard keeps such members out of ACCEPTED components; for works (two DOIs) it is a residual risk.
- Path marking costs O(terminals × tree depth) per violation.
- WORK accept rule inert under current weights.

### 11. Open issues
- Policy er-policy-v2; features er-features-v2; normalizer er-normalize-v2; prompt er-adjudicate-prompt-v1; model none; no live calls.
- No confusion matrices or FP/FN without labels.
- Ambiguous examples unchanged from repair-01.
- Non-blocking follow-ups: domain-engineer (core VERSION_OF relation type; core reason/outcome for `arxiv-only-agreement` if needed downstream); dataset-engineer (B3 rewording).
- Still deferred: minors 9 and 10.

### MANUAL ACTION REQUIRED
1. Human labels `gold/queue/er-review-queue-v2.jsonl` (unchanged, 168 items, 88 hold-out) into `gold/labels/*.jsonl` per `gold/queue/README.md`.
2. Record in human-gate.md that the A1 fix landed in v2 (decision 1).

### 12. Handoff to orchestrator
Route to code-reviewer for repair-02: A1 first (`ExactIdentifiers.scala:246-320`, `Resolver.scala:310, 472, 723`), then A4 path logic (`ComponentGraph.scala`), A2 and A3, and leakage and hold-out changes (`GoldEvalCli.scala`, `LabelPathGuard.scala`). After APPROVE, the human labels. Then a fresh dispatch runs GoldEvalCli with `--policy er-policy-v2` and the v2 queue, strata and manifest; hold-out only by default.
