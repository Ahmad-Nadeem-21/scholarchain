# Phase 5 review report: code-reviewer, pre-labeling review #1

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision. Paths in findings are relative to `modules/entity-resolution/` unless stated.

---

## 1. Summary

I reviewed everything under `modules/entity-resolution/**`: the main sources, the policy and prompt resources, all 11 test specs, the generated queue, strata, manifest and README. I also checked the implementer's report at `docs/agent-runs/phase-05/agent-report.md` against the code.

**Verdict: REQUEST_CHANGES.** I verified three over-merge paths and two evaluator or labeling-design defects that should be fixed before anyone labels:
- an ambiguous linked-work homonym falls through to the probabilistic path and is ACCEPTED;
- name-only pairs can be ACCEPTED through the LLM path;
- identifier agreement on records that carry more than one ID in a namespace bridges different people;
- the gold evaluation treats recall probes as if blocking had produced them, and its recall is not weighted for the stratified sample;
- there is no fixed calibration/hold-out split before the labels exist.

Things that hold up:
- The queue file is blind to score, outcome, path, origin and blocking family.
- The LLM output schema is strict and cannot introduce identifiers.
- The cache key has all four parts.
- CONFLICT and UNRESOLVED never carry a target.
- Provenance is present on every output.
- Ownership is clean.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash).

Evidence relied on:
- The files listed above.
- The orchestrator's pasted `git status` and marker check in `agent-report.md` lines 5-8.
- The core validator `modules/core/src/main/scala/scholarchain/core/validation/Validation.scala:647-671`.
- For the score arithmetic in findings 1-2, values computed by hand from `er-policy-v1.json` and `Features.scala`. Nothing executed.

## 4. Gate status
**REQUEST_CHANGES**: critical 0, major 6, minor 7, nit 1.

## 5. BLOCKED-ON
none

## 6. Open issues

All findings belong to **entity-resolution-engineer**.

### Major

**1. An ambiguous homonym on linked works is ACCEPTED on the probabilistic path, which also produces transitive over-merge.**
- Where: `src/main/scala/scholarchain/er/policy/Resolver.scala:170-183` and `298-306`. Weights in `src/main/resources/scholarchain/entity-resolution/policy/er-policy-v1.json:10-25`.
- What happens: the deterministic rule correctly declines when the name is not unique on the other record. The pair then falls through to scoring, and nothing stops ACCEPTED.
- Failure input:
  - DBLP work (DOI X) has authors [Alda Quorvane, Bexley Tamarind, Bram Tamarind].
  - OpenAlex work (DOI X) has authors [A. Quorvane, B. Tamarind, B. Tamarind].
  - Pair DBLP pos2 vs OA pos2. Features: jw≈0.85·1.5, surname 1.5, given 0.6·3, position 1, coauthor Jaccard 1.0 (both sides {quorvane|a, tamarind|b})·3, title 0.5, year 0.25, linked 0.5.
  - z≈3.85, raw≈0.979, ≈0.955 after shrink (0.95). Result: ACCEPTED.
  - Pair DBLP pos2 vs OA pos3 differs only by position = 0: z≈2.85, score≈0.92, also ACCEPTED. Only needs jw ≥ 0.61.
  - DBLP pos2 and pos3 are themselves REJECTED by `det:same-work-distinct-slots`.
- Impact: both Tamarinds collapse into one researcher downstream. Breaks the invariant that ambiguous identities are never silently merged.
- Fix: when `work.linked = 1` and the deterministic uniqueness test fails, cap the outcome at UNRESOLVED (reason `ambiguous-linked-name`). Never use the probabilistic accept in that case. Add a test that asserts the outcome, not just the path.

**2. Name-only evidence can reach ACCEPTED through the LLM path, so the stated principle P1 only holds without an LLM.**
- Where: `er-policy-v1.json:6-9` (researcher bias −6, `llmBand.low` 0.5) and `Resolver.scala:315-352`.
- Why: an exact full-name match with nothing else gives z = 1.5 + 1.5 + 3 − 6 = 0 → 0.5, inside the band `[0.5, 0.9)`. Unrelated title, year and venue similarity only push it further into the band.
- Shown by the tests themselves: `src/test/scala/scholarchain/er/AdjudicationSpec.scala:18-61` uses exactly the P1 fixture (two single-author works, equal name) and asserts that a model "accept" gives ACCEPTED.
- Impact: LLM-hosted over-merge of homonyms. The prompt's "abstain when unsure" is the only guard.
- Fix: require at least one present, positive non-name feature (coauthor, affiliation, linked work, identifier) before a pair is eligible for the LLM. Or reject an accept whose `citedFields` are all `name.*`/`left.name`/`right.name`. Or raise `llmBand.low` above the name-only ceiling. Each is a policy change, so it becomes er-policy-v2.

**3. Identifier agreement on a multi-valued set ignores ambiguity inside one record.**
- Where: `src/main/scala/scholarchain/er/ids/ExactIdentifiers.scala:139-142` (agreement = non-empty intersection) and `120-135` (profile assertions add values to the mention's own set).
- Failure input: an OpenAlex author profile that conflates two people asserts `orcid` [X, Y]. A mention from it has orcid {X, Y}. It is ACCEPTED (confidence 0.99, EXACT_ID) against the ORCID-X person and against the ORCID-Y person, while X vs Y is REJECTED.
- Same pattern for works: a record whose ee links include both a journal DOI and a 10.48550 arXiv DOI agrees with the preprint on DOI and is ACCEPTED. Elsewhere the same relationship is CONFLICT, contradicting the labeling rule in `gold/queue/README.md:44-46`. Code path verified: `ErNormalize.classifyLink`, line 266, has no special case for 10.48550. Whether DBLP data actually looks like this is unverified.
- Fix: treat more than one distinct value in a person-identity namespace (ORCID, DBLP person, OpenAlex author, S2 author) on one side as a conflict marker that gives CONFLICT or UNRESOLVED, never EXACT_ID ACCEPTED. Classify 10.48550 DOIs as arXiv.

**4. Nothing checks consistency across pairs.**
- Where: `Resolver.scala:475-480` (`resolveAll` returns independent pairwise decisions).
- Failure input: ACCEPTED edges A~B and B~C where A–C is REJECTED (same-work slots) or CONFLICT. Finding 1 produces exactly this.
- Impact: Spark connected components will merge across a known negative constraint.
- Fix: add a post-pass that builds components from ACCEPTED edges. If a component contains a REJECTED-by-rule or CONFLICT pair, or an authoritative-ID disagreement, downgrade the edges involved to CONFLICT with a reason code. Test it.

**5. The gold evaluation scores recall probes as if blocking had produced them, has no per-origin breakdown, and reports unweighted recall from a stratified sample.**
- Where: `src/main/scala/scholarchain/er/cli/GoldEvalCli.scala:42-50` re-decides every labeled queue pair, probes included. `src/main/scala/scholarchain/er/eval/Evaluator.scala:105-132` and `223-238` have no origin dimension and never read the strata.
- Sampling facts: `src/main/scala/scholarchain/er/queue/ReviewQueue.scala:202` and `cli/QueueCli.scala:81-84` record availability per origin only, not per stratum. Candidates included at 133/133, probes at 107/423 by round-robin. The 18 UNRESOLVED probes are all included; only 89 of the 405 REJECTED probes are.
- Impact:
  - A MATCH on a probe is a blocking miss, but it is credited or blamed to the resolver.
  - If ER accepted a probe, that would count as a TP the pipeline can never produce.
  - Recall is overstated, because matches among the 316 unsampled probes are invisible and inclusion probabilities are not applied.
- Fix:
  - Join the strata file in GoldEvalCli and report metrics per origin.
  - Compute end-to-end recall with probe pairs treated as "not decided".
  - Write available counts per stratum to the manifest, and report inverse-probability-weighted recall, or state explicitly that recall is in-sample.

**6. No hold-out split is fixed before labeling, and the leakage guard is only lexical.**
- Where: the plan at `agent-report.md:17` and `:134` (run GoldEvalCli, then calibrate, then v2). `src/test/scala/scholarchain/er/NoLabelLeakageSpec.scala:35-41` and `43-53`.
- The guard is not vacuous: it asserts main sources exist and scans them. But it only blocks string tokens. `Paths.get("gold", "labels")`, or a labels path passed through `--policy-file` or other CLI arguments, evades it. Most importantly, it cannot stop the real leakage: tuning er-policy-v2 on the same labels that are then reported.
- Fix:
  - Before labeling, have QueueCli assign each queue item deterministically (hash of queueItemId) to `calibration` or `holdout`. Record it in the strata and manifest, not in the blind queue file.
  - Make GoldEvalCli report hold-out metrics separately.
  - Tighten the spec with `"labels"` path-segment checks.

### Minor

7. About a third of the queue is spent on trivial non-matches. 89 of the 107 probes are system-REJECTED, 37% of the 240 items. Many are obviously different people: `er-review-queue-v1.jsonl` lines 2-4 pair Pell Ruskin with Zoë Ångström-Vœl or Bexley Tamarind (strata lines 2-4: EXACT_ID/REJECTED/0.0-0.2). Wastes labeling effort and pads the ≥200 count. Fix: draw tier-2 probes from pairs with some name affinity (shared surname token, compatible initials, sorted-token or transliteration match), and cap uniformly-random negatives at a small, documented count.

8. The labeler cannot tell record-stated identifiers from profile assertions. At `ReviewQueue.scala:100,115` they are merged. Queue line 1: the right-hand S2 mention shows `dblp-person:Bexley Tamarind`, which comes only from its S2 profile, and this is exactly the evidence EXACT_ID uses. Anchors the labeler and makes EXACT_ID precision circular. Fix: split into `statedIdentifiers` and `profileAssertedIdentifiers` (with the asserting profile). Format change, so the queue becomes v2 if applied after generation.

9. The policy version is hardcoded and the core config check is never used. `cli/ErCli.scala:55` defaults to the literal `"er-policy-v1"`. `MatchPolicy.checkAgainst` (`MatchPolicy.scala:193`) is called only from `MatchPolicySpec.scala:58-59`, so core `match.policy_version` never governs a run. Fix: require `--policy` or read it from core configuration, and call `checkAgainst` in `ErCli.load`.

10. Prompt and model provenance can drift.
    - The cache key uses `prompt.version` but not a digest of the prompt text (`Adjudication.scala:319`).
    - `Resolver.scala:336` records `ErVersions.AdjudicationPrompt` regardless of which template the Adjudicator holds.
    - The ER runId (`io/ErIo.scala:76-92`) excludes prompt and model version.

    Fix: carry the template's version (and content hash) from the Adjudicator into the decision, and include prompt and model versions in `RunManifest`.

11. Observed outcomes are not pinned by tests. `Phase4SampleSpec.scala:25-43` prints the per-path counts but asserts only kind totals. Another silent edit to er-policy-v1 would pass `sbt check`. Fix: assert the reported outcome table.

12. ResolverSpec checks the path but not the outcome. `ResolverSpec.scala:203-214` ("deterministic rule does not fire when not unique") asserts only `matchPath != DeterministicBibliographic`. Would still pass if the pair were ACCEPTED probabilistically (finding 1). Fix: assert outcome ≠ ACCEPTED, with a fixture that has shared coauthors.

13. A missing content hash is defaulted instead of rejected. `Resolver.scala:107-109` uses `contentHash.getOrElse("")` in the decision input digest. Fix: refuse the pair (ResolutionError), or encode absence explicitly, e.g. `absent`.

### Nit

14. Calibration bins mix paths. `Evaluator.scala:197-203` bins scores from all paths, including EXACT_ID and deterministic decisions whose score did not decide. Fix: restrict to PROBABILISTIC and LLM, as the sweeps already are.

### Verified OK
- Queue file blindness (ReviewQueueSpec:28-41 is effective).
- Strict adjudication schema, unknown-identifier rejection, abstain path, budget, size and model-error paths.
- No live client; LLM disabled in every CLI (`ErCli.scala:75-88`).
- Cache key has 4 parts.
- CONFLICT/UNRESOLVED carry no target; REJECTED carries one, as core requires (`Validation.scala:658-661`).
- Strict decoding (`allowUnknownKeys(false)`, core WireCodec).
- Deterministic ordering in queue and resolveAll.
- Ownership: only `modules/entity-resolution/**` was written (plus the human-owned phase-05 evidence the orchestrator assembled). `gold/labels/` has no files.

### Unverified questions
- Whether real DBLP ee links put a journal DOI and a 10.48550 DOI on one record (finding 3, works part).
- The exact Jaro-Winkler values in finding 1. The margin analysis needs only jw ≥ 0.61.

### Recommendation on the in-session policy edits (human decision)
v1 was never published, so keeping the label does not break the module's own rule (`MatchPolicy.scala:61-62`). But the bias and the 0.3→0.2 reject threshold were tuned by observing outcomes on the same synthetic sample the gold queue is built from, by someone who knows the scenario truth. Recommendation:
1. Keep `er-policy-v1` as the frozen pre-label baseline, and record in `human-gate.md` that it is calibrated on the sample, so P/R on this queue are in-sample.
2. Fixing findings 1-4 changes behavior anyway, so publish er-policy-v2 before labeling and regenerate the queue (v2 queue, with the hold-out split from finding 6).
3. Report gold metrics for the regenerated policy on the hold-out partition only.

### Human decisions (not defects)
- Bump the policy and regenerate the queue before labeling, versus labeling the current queue (recommended: regenerate after the fixes).
- Preprint vs version-of-record: same work or not.
- Whether profile-asserted identifiers count as authoritative (EXACT_ID) or only as features.
- Gold set size per kind. WORK currently has only 13 candidate matches, all EXACT_ID, so WORK metrics will be degenerate.
- Whether recall is reported population-weighted or in-sample.
- The handoff items from the agent report: blocking-family changes (hadoop-engineer), `reference/` inclusion (dataset-engineer), MatchDecision v2 and per-kind thresholds in core config (domain-engineer).

## 7. Handoff to orchestrator
- entity-resolution-engineer: majors 1-6, minors 7-13, nit 14. Recommended order: 1, 4, 2, 3 (policy and Resolver, likely as er-policy-v2); then 6, 5, 7, 8 (queue and evaluator, then regenerate the queue); then 9-14. Re-review afterwards, before the human starts labeling.
- human: the policy-version decision and the human decisions listed above.
- domain-engineer, hadoop-engineer, dataset-engineer: no findings. Only the agent report's non-blocking follow-ups, at the human's discretion.
