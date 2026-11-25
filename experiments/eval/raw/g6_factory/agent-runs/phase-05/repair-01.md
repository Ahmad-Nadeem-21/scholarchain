# Phase 5 repair-01: entity-resolution-engineer fixes for review-report.md findings

Assembled by the orchestrator. Agent output below is verbatim and agent-generated. The human decisions are quoted from the human's own messages in the Phase 5 orchestrator session; this file records them but is not itself a ratification.

## Trigger

code-reviewer REQUEST_CHANGES (`review-report.md`): majors 1-6, minors 7-13, nit 14, owner entity-resolution-engineer.

## Human decisions (2026-10-03, Phase 5 orchestrator session)

Answers to the orchestrator's questions:
- Policy version: "v2 + regenerate" (freeze er-policy-v1 as the in-sample pre-label baseline; fixes ship as er-policy-v2; regenerate the queue as v2 with a calibration/hold-out split; report gold metrics on hold-out only).
- Profile-asserted identifiers: "Feature only" (never trigger EXACT_ID on their own).
- Preprint vs version of record: "Linked, not same".
- Scope: "All 14 findings", later superseded by the human's repair-01 work order below.

Human's repair-01 work order and policy-versioning decision (verbatim, the parts relevant to this repair):

> Human decision (record this when repair-01 lands):
> - Freeze er-policy-v1 exactly as currently committed-to-scratchpad state. Do not
>   edit er-policy-v1.json again. It is the pre-label calibrated baseline and stays
>   named v1 only because it was never published — but its behavior is frozen from
>   this point.
> - All behavior changes from majors 1-4 ship as er-policy-v2 (new policy file,
>   new ErVersions constant). Do not reuse the v1 version string for changed
>   behavior.
> - Regenerate the review queue under the v2 policy and v2 queue version
>   (er-review-queue-v2), including the hold-out split from finding 6.
> - Report gold metrics for v2 on the hold-out partition only, once labels exist.
>
> Send entity-resolution-engineer a repair dispatch, recommended order from
> code-reviewer's review-report.md section 7: findings 1, 4, 2, 3, 6, 5, then minors 7 and 8
> [per-finding fix directions as relayed to the agent].
> - Minors 9-14 deferred to a later repair round unless trivial to fold in now.
> - Regenerate the queue (er-review-queue-v2) only after 1-6 are in, per the
>   review's own ordering.

The human's message arrived after the original repair-01 dispatch had started; the orchestrator relayed it to the running agent as an amendment that overrides the original work order where they conflict. The agent's run was cut off once by a usage-limit error and was resumed with its context intact.

## Orchestrator verification after the report

- `bash .claude/hooks/verify-tests-ran.sh --check`: `FRESH: .claude/.last-test-run is newer than every *.scala, *.sbt, and project/** source.` (exit 0)
- `git status --porcelain`: `datasets/**` (5 files, dataset-engineer's separate Phase 5 work order, see `dataset-report.md`; this answers the agent's question about their origin), `?? docs/agent-runs/phase-05/`, `?? modules/entity-resolution/`. Nothing else.
- `gold/labels/`: 0 entries.
- `sha256sum er-policy-v1.json`: `52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce`, matching the agent's reported `52bc3ab6…bce`. No sha256 of v1 was recorded at the end of dispatch #1, so "unchanged since dispatch #1" rests on the agent's statement and the pinned v1 outcome table in Phase4SampleSpec, which reproduces dispatch #1's table.

---

## Agent report (verbatim)

STATUS: BLOCKED-ON
OWNER: entity-resolution-engineer
WORK ORDER: Phase 5 repair-01, as amended by the human (findings 1, 4, 2, 3, 6, 5, then minors 7 and 8; minors 9-14 only if trivial; v1 frozen; er-review-queue-v2 generated only after findings 1-6). Resumed after a usage-limit cut-off. I checked the working tree before resuming, and nothing was redone.
BLOCKED-ON OWNER: human
BLOCKED-ON EVIDENCE: `modules/entity-resolution/gold/labels/` has 0 entries. GoldEvalCli on the v2 queue printed `GoldEvalCli: BLOCKED: no gold label files (*.jsonl) under modules\entity-resolution\gold\labels; human labeling is required`. Everything else is done, and `sbt check` passed after the last source change (marker FRESH).
NEXT GATE: code-reviewer re-reviews repair-01 (findings 1-8, the label-leakage check, and the queue design) before any labeling. Then the human decides the queue-size question below and labels `gold/queue/er-review-queue-v2.jsonl`. Then a fresh dispatch runs GoldEvalCli; results are reported on the hold-out partition only.

### 1. Summary
All behavior fixes are in a new er-policy-v2 (features er-features-v2, normalizer er-normalize-v2, decision envelope er-decision-v2, block keys er-block-keys-v2). er-policy-v1 is byte-frozen and still runs exactly as before: its Phase 4 sample outcome table reproduces dispatch #1 and is pinned. Findings 1-8 are fixed. Minors 11-14 were trivial and are folded in; minor 9 is partly done and minor 10 is deferred. er-review-queue-v2 is generated with a hash-based hold-out split recorded only in the strata and manifest. One new problem surfaced: with random negatives capped as minor 7 asks, the sample has only 168 informative pairs, below the old 200 minimum. That needs a human decision.

### 2. FILES CREATED (all under modules/entity-resolution/)
- `src/main/resources/scholarchain/entity-resolution/policy/er-policy-v2.json`
- `src/main/scala/scholarchain/er/cli/LabelPathGuard.scala`
- `src/test/scala/scholarchain/er/PolicyV2Spec.scala`
- `gold/queue/er-review-queue-v2.jsonl` (sha256 729f9950…e175), `gold/queue/er-review-queue-v2.strata.jsonl` (ce92d7eb…12eb2), `gold/queue/er-review-queue-v2.manifest.json` (865cd206…bd4d)

### FILES MODIFIED (all under modules/entity-resolution/)
- Main: `ErVersions.scala`, `normalize/ErNormalize.scala`, `ids/ExactIdentifiers.scala`, `features/Features.scala`, `model/ErDecision.scala`, `policy/MatchPolicy.scala`, `policy/Resolver.scala`, `adjudication/Adjudication.scala`, `blocking/ErBlockingKeys.scala`, `queue/ReviewQueue.scala`, `eval/Evaluator.scala`, `cli/ErCli.scala`, `cli/QueueCli.scala`, `cli/GoldEvalCli.scala`.
- Tests: `ErFixtures`, `AdjudicationSpec`, `CliSpec`, `EvaluatorSpec`, `FeaturesSpec`, `MatchPolicySpec`, `NoLabelLeakageSpec`, `Phase4SampleSpec`, `ResolverSpec`, `ReviewQueueSpec`.
- `gold/queue/README.md`: now documents v2, the identifier split, version-of labeling, and the partition, and marks the v1 queue as superseded.

Not modified: `er-policy-v1.json` (sha256 52bc3ab6…bce, pinned by a test); the prompt; the `er-review-queue-v1.*` files (kept unchanged, marked SUPERSEDED / do-not-label in the README); `gold/labels/**` (never touched); nothing outside my tree.

Note for the orchestrator: `git status` also shows ` M datasets/dataset-manifest.yaml`, `datasets/schemas/dblp-xml.md`, `datasets/schemas/manifest-fields.md`, `datasets/scripts/lib/validate_datasets.py`, `datasets/scripts/selftest.sh`. I did not touch them (dataset-engineer's tree); they were already modified when I checked. Please identify where they came from.

### 3. COMMANDS RUN (exact; key output)
- `sbt -batch -no-colors "entityResolution/test"`, run 1 → exit 1, 13 failures. Causes: queue minimum, a fixture work ID, and the v2 table not yet pinned. Fixed in tests; no policy value changed.
- `sbt -batch -no-colors "entityResolution/scalafmtAll" "entityResolution/Test/scalafmtAll" "entityResolution/test"` → exit 0, `Tests: succeeded 115, failed 0`.
- `sbt -batch -no-colors "entityResolution/runMain scholarchain.er.cli.QueueCli --works modules/entity-resolution/src/test/resources/phase4-sample/works.jsonl --profiles …/profiles.jsonl --candidates …/match-candidates.jsonl --snapshot synthetic-sample --code-version 3693bb790b6b328eb9e3b6f6c4c1403dd435cac7 --decided-at 2026-10-04T00:00:00Z --policy er-policy-v2 --target 240 --minimum 150 --random-per-kind 10 --holdout-fraction 0.5 --output modules/entity-resolution/gold/queue"` → exit 0, 168 items, `errors: []`, runId `run:v1:db65143f8458b47c375cb42448c8d656`.
- Analysis only, outputs in the scratchpad: QueueCli with `--target 100000 --minimum 1 --random-per-kind 100000` (uncapped probe universe), and ResolveCli with `--policy er-policy-v2` and `--policy er-policy-v1` → exit 0. v2: `unresolvedRate RESEARCHER 0.5333 WORK 0 ALL 0.4812`, `conflictRate 0`. v1: `RESEARCHER 0.39167 ALL 0.35338`.
- `sbt -batch -no-colors check`, first run → exit 0.
- Then the minor-13 test was added. Final gate: `sbt -batch -no-colors "entityResolution/Test/scalafmtAll" check` → exit 0: `verifyBuildPins: 11 dependencies pinned from the ledger`; `verifySourceCoverage: all 129 Scala/Java sources are checked`; core Suites 7, 229 succeeded, 0 failed; entityResolution Suites 11, 116 succeeded, 0 failed; hadoop Suites 18, 135 succeeded, 0 failed; crossModuleTests Suites 28, 245 succeeded, 0 failed; `markTestRun: all checks passed; wrote …\.claude\.last-test-run`; `[success] Total time: 348 s`.
- `bash .claude/hooks/verify-tests-ran.sh --check` → `FRESH: …` exit 0.
- GoldEvalCli on `gold/labels` → exit 2, BLOCKED (quoted above).

Guard and permission events (disclosed): heredoc python edits blocked on `.drop(` (`database-drop`), Edit tool used instead; one `command-too-long` (11593 chars), new spec file written instead; one `unknown-cwd-target`, split; one `opaque-write-argument` (`python -c`), scratchpad script run by path; the permission system denied `git rev-parse HEAD && timeout 1500 sbt … > log`, re-run as plain `sbt …`, code-version taken from the gitStatus HEAD; Git Bash path conversion mangled a `C:/` runMain, repo-relative paths used.

### 4. Gate status
- No silent conflict merges: PASS (F4 post-pass, F3 identity guard; CONFLICT/UNRESOLVED carry no target; Phase4SampleSpec, PolicyV2Spec).
- LLM can abstain: PASS (abstain stays UNRESOLVED; name-only pairs not LLM-eligible; name-only-cited accept stays UNRESOLVED; no live model).
- Examples traceable to source: PASS (per-side provenance, both runIds, policy and feature versions, input digest; queue separates stated and asserted identifiers with the asserting profile).
- Human-reviewed gold labels: NOT RUN (BLOCKED-ON human).
- Separate precision and recall: PASS on synthetic fixtures only (per partition, kind, path, origin; end-to-end in-sample and IPW recall hand-checked in EvaluatorSpec). Not gold results.
- No label leakage: PASS (token and path-segment scans, LabelPathGuard, CLIs refuse label paths; hold-out split fixed before labeling).
- `sbt check`: PASS (exit 0, marker FRESH).
- Match-policy review: pending (code-reviewer).

### 5. Per-finding table

| # | Fix | Where (file:line) | Test(s) |
|---|---|---|---|
| 1 | `rules.ambiguousLinkedNameCap`: on linked works, a compatible but non-unique name gives UNRESOLVED (`ambiguous-linked-name`, DETERMINISTIC path), checked before scoring so neither score nor LLM can accept. | Resolver.scala:223 (Det.Ambiguous) | PolicyV2Spec:56 (v1 ACCEPTED pos2-pos2 and pos2-pos3); PolicyV2Spec:69 (accepting model, calls == 0) |
| 4 | `rules.componentConsistency`: union-find post-pass in `resolveAll` over ACCEPTED edges per kind. Violations: CONFLICT pair, REJECTED-by-rule pair (EXACT_ID or DETERMINISTIC), or a hard non-match between any two members even if never decided (same-work slots without agreeing IDs, authoritative ID disagreement, version-of). Every ACCEPTED edge in a violating component becomes CONFLICT with `component-conflict` + `component-violation:<type>:<pairId>` (≤10, then a count) and `rule:component-consistency`. Scale guard `maxComponentSize` (component-too-large). | Resolver.scala:601, :633 | PolicyV2Spec:94, :122, :137; Phase4SampleSpec:108 |
| 2 | Eligibility gate `llmRequiresAnyOf` per kind: LLM only if a listed non-name feature is present and positive; otherwise UNRESOLVED (`llm-ineligible-no-non-name-evidence`), no call. Second defence: an accept whose `citedFields` include none of the gate features or non-name record fields stays UNRESOLVED (`llm-accept-cites-name-only`). | Resolver.scala:315, :352; MatchPolicy KindPolicy.llmRequiresAnyOf | AdjudicationSpec:66 (flipped P1: v1 ACCEPTED; v2 UNRESOLVED, 0 calls); AdjudicationSpec:82 |
| 3 | (a) `rules.identityAmbiguityGuard`: >1 distinct value in a person namespace on either side (stated or asserted), or an asserted-ID disagreement, turns an EXACT_ID accept into CONFLICT and any other accept into UNRESOLVED (`identity-ambiguous`, `id-multivalued:<ns>`, `asserted-id-disagree`). (b) er-normalize-v2 classifies `10.48550/arXiv.<id>` as arXiv. | Resolver.scala:323, :538; ExactIdentifiers.scala:44; ErNormalize.scala:285 | PolicyV2Spec:152, :190; FeaturesSpec:193 |
| Decision 2 | Profile-asserted IDs not authoritative: `MentionIds(stated, asserted)`; EXACT_ID uses `stated` only. New features `id.asserted.agree` / `id.asserted.disagree`. | ExactIdentifiers.scala; Features.scala | PolicyV2Spec:216; FeaturesSpec:213, :240 |
| Decision 3 | `rules.versionOfRelation`: works whose only authoritative agreement is arXiv, with a DOI on exactly one side and any other disagreement only between record keys, are REJECTED (EXACT_ID, reason `version-of`), never ACCEPTED or CONFLICT; envelope carries `relation: {VERSION_OF, fromId: preprint, toId: version of record}`. `work.linked` holds for them. | ExactIdentifiers.scala:236; ErDecision.scala | PolicyV2Spec:247; FeaturesSpec:276 |
| 6 | `ReviewQueue.partitionOf`: SHA-256 over (`er-queue-split-v1`, queueItemId), first 32 bits as fraction vs 0.5; recorded only in strata (`partition`) and manifest (`itemsByPartition`, `itemsByOriginAndPartition`, `splitVersion`). GoldEvalCli reports hold-out first, calibration separately. NoLabelLeakageSpec scans for a `labels` path segment. LabelPathGuard makes every tool refuse label paths. | ReviewQueue.scala:147; Evaluator.scala; LabelPathGuard.scala:22; ErCli safePath | ReviewQueueSpec:43, :62; EvaluatorSpec:131; NoLabelLeakageSpec:73, :85, :101 |
| 5 | GoldEvalCli requires `--strata` and `--manifest` and joins them; decides only candidate pairs (full `resolveAll` incl. post-pass); probes never decided (a MATCH on a probe is a blocking miss); metrics per origin; `EndToEnd` reports in-sample and IPW recall (w = cellAvailable / cellLabeled within partition) plus `unobservedPairs`. Manifest records `availableByCell`, `includedByCell`; strata carry cell, availability, inclusion probability. | Evaluator.scala:283, :290; GoldEvalCli.scala; QueueCli manifest | EvaluatorSpec:148, :163, :175 (in-sample 2/6, IPW 2/10, unobserved 7/118); ReviewQueueSpec:77 |
| m7 | Probe tiers: shared-key; name-affinity (family token shared or sorted tokens equal; works: title similarity ≥ 0.5 or equal first-author family name); uniform random capped at `--random-per-kind` (10). | ReviewQueue.scala:205 | ReviewQueueSpec:88 |
| m8 | `QueueRecord.statedIdentifiers` and `profileAssertedIdentifiers: [{identifier, assertedBy}]`; LLM request separates `assertedIdentifiers`. | ReviewQueue.scala:41; Adjudication.scala AdjRecord | ReviewQueueSpec:109; FeaturesSpec:213 |
| m9 (partial) | Hardcoded `"er-policy-v1"` default removed; `--policy` or `--policy-file` required. `checkAgainst` wiring deferred. | ErCli.scala:49 | CliSpec:47 |
| m10 | Deferred. | — | — |
| m11 | v1 and v2 outcome tables pinned. | Phase4SampleSpec:44, :56 | same |
| m12 | Not-unique test asserts the outcome, with shared coauthors. | ResolverSpec:208 | same |
| m13 | Missing content hash encoded as `content-hash-absent`; digest also uses policy featureVersion so v1 digests reproduce. | Resolver.scala:128 | ResolverSpec "minor 13: …" |
| n14 | Calibration bins cover PROBABILISTIC and LLM only. | Evaluator.scala:247 | EvaluatorSpec:229 |

### 6. v2 versus v1
Versions: policy, features, normalizer, decision envelope (optional `relation`), block keys, review queue, eval report all v1 → v2; new er-queue-split-v1. Unchanged: adjudication schema er-adjudication-v1, prompt er-adjudicate-prompt-v1, labels er-gold-label-v1. Model version: none. Both generations execute in shared code, selected by the policy's versions and its absent `rules` key; mixed generations rejected (tested).

Values unchanged from v1: every threshold, both LLM bands, both biases, every v1 weight, reliabilities, deterministic parameters, LLM limits (asserted by a test). Added in v2: researcher `id.asserted.agree` 1.5, `id.asserted.disagree` −3.0; researcher `llmRequiresAnyOf` = [coauthor.overlap, affiliation.id_overlap, affiliation.name_similarity, work.linked, id.asserted.agree, citation.overlap]; work `llmRequiresAnyOf` = [authors.overlap, id.repository.agree, citation.overlap]; `rules` = {profileIdsAsFeatures, versionOfRelation, ambiguousLinkedNameCap, identityAmbiguityGuard, componentConsistency all true; maxComponentSize 2000}.

Principles (set before any v2 run): agree 1.5 = one corroborating clue; name-only + assertion = 0.82 < 0.90 accept. Disagree −3.0 cancels full coauthor overlap; guard already forbids ACCEPTED here. Gate lists exclude name features and weak context. 2000 is a scale guard.

Set after observing outcomes (disclosed): queue `--minimum 150` (CLI argument, not policy), chosen after seeing only 168 informative pairs exist; the pinned v2 table is observed output.

### 7. v2 queue manifest (er-review-queue-v2)
- 168 items: RESEARCHER 130, WORK 38. Partition: holdout 88, calibration 80.
- By origin: hadoop-candidate 133 (75/58); recall-probe-name-affinity 15, all WORK (7/8); recall-probe-random 20, 10 per kind (6/14); recall-probe-shared-key 0.
- Available: candidate 133, name-affinity 15, random 408 (researcher 345, work 63). Candidate and name-affinity cells fully included; random inclusion 10/345 and 10/63.
- By stratum: RESEARCHER DET/ACC 29, DET/UNR 4, EXACT/ACC 21 (bands 0.0-0.2:1, 0.4-0.6:3, 0.6-0.8:9, 0.8-1.0:8), EXACT/REJ 5, PROB/ACC 4, PROB/REJ 6, PROB/UNR 61 (0.2-0.4:10, 0.4-0.6:17, 0.6-0.8:17, 0.8-1.0:17). WORK EXACT/ACC 13, EXACT/REJ 24, PROB/REJ 1.
- Inputs: works sha256:d88dc856…, profiles sha256:a6d9ed4c…, candidates sha256:d1651b2e…; code-version 3693bb79 (HEAD; module uncommitted).
- Queue file contains no score, outcome, path, origin, or partition (grep count 0; tested).

### 8. v2 outcomes on the Phase 4 sample (observed, NOT gold)

| Kind | Path | Outcome | v1 | v2 |
|---|---|---|---|---|
| RESEARCHER | EXACT_ID | ACCEPTED | 48 | 21 |
| RESEARCHER | EXACT_ID | REJECTED | 2 | 1 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | ACCEPTED | 21 | 29 |
| RESEARCHER | DETERMINISTIC_BIBLIOGRAPHIC | UNRESOLVED | 0 | 4 |
| RESEARCHER | PROBABILISTIC | ACCEPTED | 2 | 4 |
| RESEARCHER | PROBABILISTIC | REJECTED | 0 | 1 |
| RESEARCHER | PROBABILISTIC | UNRESOLVED | 47 | 60 |
| WORK | EXACT_ID | ACCEPTED | 13 | 13 |

Unresolved per pair: researcher 64/120 = 53.3% (v1 39.2%), work 0/13, all 64/133 = 48.1% (v1 35.3%). Conflict rate 0; post-pass downgraded nothing on this sample.

Why: 27 pairs were EXACT_ID ACCEPTED under v1 only via an S2 or OpenAlex profile assertion; under v2 13 UNRESOLVED (0.82–0.83, LLM band, LLM disabled), 8 DETERMINISTIC ACCEPTED, 4 PROBABILISTIC ACCEPTED, 2 UNRESOLVED ambiguous-linked-name. 2 v1 probabilistic accepts became ambiguous-linked-name (adversarial TamarindTQ22 work, duplicated Bexley slot: F1 as intended). 1 EXACT_ID REJECTED (asserted DBLP 0002 vs 0001) became PROBABILISTIC REJECTED (0.134).

### 9. ASSUMPTIONS
- "Freeze v1" = file untouched, behavior executable and pinned, not deleted.
- Version-of pair represented as REJECTED plus a typed relation; core has no relation type yet.
- Hold-out fraction 0.5.

### 10. RISKS
- Queue size 168 < earlier 200 target; padding needs ~32 more trivial random negatives; informative universe of this synthetic sample exhausted; zero researcher name-affinity probes (Phase 4 surname-initial blocking already produced every same-family-name pair). Hold-out rests on ~88 items, WORK almost all EXACT_ID.
- Score weakness found, not fixed (would be tuning on observed outcomes): across all probes, 18 UNRESOLVED pairs (11 researcher, 7 work) at 0.2–0.4; researcher ones are visibly different names (e.g. Pell Ruskin vs Alda Quorvane) lifted above reject by shared coauthors. Principle-based v3 candidate: cap name-incompatible pairs (surname 0 and given compatibility 0) at REJECTED.
- Unresolved rate rose to 48%, expected cost of decision 2; 13 profile-only pairs wait for adjudication or labels.
- v1 executable through rule switches in shared code, not a separate copy; Phase4SampleSpec pins its table.
- IPW weights per partition; unlabeled cells reported as `unobservedPairs`, not imputed.

### 11. Open issues
- FP/FN not measurable without labels.
- Ambiguous examples: TamarindTQ22 duplicate-slot pairs; 13 S2↔DBLP pairs with only S2 profile-asserted ID evidence; OpenAlex "P. Ruskin" (A0000000004) vs DBLP Pell Ruskin 0001/0002; DBLP W4 Zoë.
- Non-blocking follow-ups: domain-engineer (core VERSION_OF relation type; match-decision-v2 with path and member provenance; per-kind thresholds and LLM band in core config); hadoop-engineer (blocking-family spec, er-block-keys-v2; only change is arXiv-DOI keys); dataset-engineer (`reference/` inclusion; the `datasets/**` working-tree modifications).
- Deferred: minor 9 (`checkAgainst` from ErCli.load) and minor 10.

### MANUAL ACTION REQUIRED
1. Human decides whether 168 items (88 hold-out) is acceptable, or pad (`--random-per-kind` ≈ 26), or wait for a real-data bounded extract.
2. Human labels `gold/queue/er-review-queue-v2.jsonl` (not v1) into `gold/labels/*.jsonl` per `gold/queue/README.md`; preprint vs version of record labeled NON_MATCH with `version-of` in notes.
3. Orchestrator identifies the source of the `datasets/**` modifications.

### 12. Handoff to orchestrator
Route to code-reviewer to re-review findings 1-8 and minors 11-14 and check for label leakage (start with `policy/Resolver.scala`, `ids/ExactIdentifiers.scala`, `eval/Evaluator.scala`, `queue/ReviewQueue.scala`, `cli/LabelPathGuard.scala`, `test/.../PolicyV2Spec.scala`). Then the human decides queue size and labels. Then a fresh dispatch runs GoldEvalCli with `--policy er-policy-v2 --queue/--strata/--manifest gold/queue/er-review-queue-v2.*`, hold-out only. Minors 9 and 10 to a later repair round.
