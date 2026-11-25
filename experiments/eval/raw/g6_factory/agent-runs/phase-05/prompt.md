# Phase 5 work orders

Assembled by the orchestrator from the Phase 5 session at the human's instruction, and saved here at the human's request. Per `docs/agent-runs/README.md`, this file holds the exact phase work order given to the orchestrator, verbatim, followed by each delegated work order as a section in invocation order. Human-authored work orders are marked **[human]**; work orders the orchestrator wrote for subagents are marked **[orchestrator → agent]**. Mid-run messages to a running agent (amendments and resumes after a usage-limit or stall cut-off) are included under the dispatch they belong to.

---

## 1. Phase 5 work order [human → orchestrator]

Use the entity-resolution-engineer agent to implement the ScholarChain entity-resolution subsystem against the Phase 3 contracts and Phase 4 MatchCandidate records.

Before implementation: read docs/agent-runs/phase-04/human-gate.md. It ratifies hadoop-mc-features-v1 as a Phase-4 baseline that Phase 5 may replace, and leaves two things explicitly open — confirm or replace the blocking families (name, title, title-year from before Phase 4, plus surname+initial, ORCID, and DOI added in Phase 4), and settle whether reference/ records belong in dblp-subset-v1. The feature-function and scoring-policy work below effectively replaces hadoop-mc-features-v1; blocking is a separate upstream decision this work order doesn't otherwise cover, so make it explicitly and report the reasoning, not just the replacement features.

Required behavior:

Exact identifier rules for DOI, arXiv ID, ORCID, OpenAlex ID, Semantic Scholar ID, and repository URL.
Normalization for Unicode, punctuation, whitespace, title markup, initials, name order, and DOI prefixes.
Feature functions for researcher-name similarity, initials, author order, coauthor overlap, affiliation compatibility, ORCID or external IDs, title similarity, year distance, venue compatibility, citation-neighborhood evidence when available, and source reliability.
A versioned scoring policy.
Separate thresholds for accepted, rejected, and unresolved results.
Conflict detection when authoritative identifiers disagree.
LLM adjudication only for a bounded unresolved band.
Strict JSON schema for LLM adjudication with accept, reject, and abstain outcomes.
No LLM call may alter source records or create an identifier not present in the candidates.
Cache LLM adjudications by input hash, prompt version, model version, and policy version.
Produce accepted, rejected, unresolved, and conflict outputs.
Generate a review queue for human-labeled evaluation examples.

Evaluation requirements:

At least 200 manually reviewed candidate pairs.
Precision, recall, F1, confusion matrix, and coverage, reported separately for researcher-identity resolution and work resolution when both are implemented.
Metrics by match path: exact ID, deterministic bibliographic, probabilistic, and LLM-adjudicated.
Error analysis with at least ten false positives and ten false negatives when available.
Threshold sensitivity analysis.

Run sbt check and the gold-set evaluation.
Report the policy version, feature definitions, thresholds, model and prompt versions, confusion matrix, unresolved rate, representative errors, the blocking-family decision, and the reference/-subset decision.

---

## 2. Dispatch #1 [orchestrator → entity-resolution-engineer]

WORK ORDER — Phase 5: entity resolution (orchestrator → entity-resolution-engineer)

You own modules/entity-resolution/** only, except modules/entity-resolution/gold/labels/** (human-owned; read-only to you). Do not write anywhere else. Anything outside your tree → return BLOCKED-ON <owner> with evidence.

## Read first
1. docs/agent-runs/phase-04/human-gate.md (ratified Phase 4). It ratifies `hadoop-mc-features-v1` (modules/hadoop/.../matching/MatchCandidateJob.scala and MatchFeatures.scala) as a Phase-4 baseline that Phase 5 may replace, and leaves two decisions open:
   (a) confirm or replace the blocking families: name, title, title-year (pre-Phase 4), plus surname+initial, ORCID, DOI (added in Phase 4);
   (b) whether DBLP `reference/` records belong in `dblp-subset-v1`.
2. Core contracts: modules/core/src/main/scala/scholarchain/core/model/{Records,Enums,SchemaVersions}.scala, ids/StableIds.scala, validation/Validation.scala (MatchCandidate, RecordKind, etc.). Phase 4 evidence under docs/agent-runs/phase-04/ (prompt.md, repair-02.md for blocking/feature decisions, commands.md for the 251 sample candidates).
3. build.sbt entry for `entityResolution` (line ~148) to see available dependencies.

## Required behavior (implement in modules/entity-resolution/**)
- Exact identifier rules: DOI, arXiv ID, ORCID, OpenAlex ID, Semantic Scholar ID, repository URL.
- Normalization: Unicode, punctuation, whitespace, title markup, initials, name order, DOI prefixes. Keep consistent with the ratified Phase 4 normalizer decisions (Latin/Greek diacritic folding incl. ς→σ; Cyrillic/Indic marks untouched) or explicitly justify and version any divergence.
- Feature functions: researcher-name similarity, initials, author order, coauthor overlap, affiliation compatibility, ORCID/external IDs, title similarity, year distance, venue compatibility, citation-neighborhood evidence when available (absent ≠ negative), source reliability. Document each definition.
- A versioned scoring policy (this effectively replaces hadoop-mc-features-v1 for scoring); thresholds and weights come from versioned config, never hardcoded literals in logic.
- Separate thresholds for accepted / rejected / unresolved.
- Conflict detection when authoritative identifiers disagree (conflict is its own outcome, never silently merged).
- LLM adjudication only for a bounded unresolved band; strict JSON schema with accept / reject / abstain. The LLM may not alter source records nor emit an identifier absent from the candidates — validate and reject such output. Cache adjudications keyed by input hash + prompt version + model version + policy version. Keep adjudication prompts inside the module. Implement the model call behind a port with a deterministic fake for tests; make NO live model calls, and do not hardcode model IDs. If a real client needs a new library dependency, do not add it — report BLOCKED-ON build-engineer (new deps also need human approval).
- Outputs: accepted, rejected, unresolved, conflict — each with provenance (source dataset, source record ID, snapshot, run ID, policy version) and match path (exact ID, deterministic bibliographic, probabilistic, LLM-adjudicated). If a needed shared type doesn't exist in core, report BLOCKED-ON domain-engineer rather than creating a cross-module type.
- Review queue generator writing to modules/entity-resolution/gold/queue/** for human labeling (≥200 candidate pairs, stratified across score bands and match paths, researcher-identity and work resolution both if implemented). Include a documented label file format the human will fill under gold/labels/.
- Feature tests for every behavior (in modules/entity-resolution/src/test/**).

## Evaluation
Build the evaluator: precision, recall, F1, confusion matrix, coverage — separately for researcher-identity and work resolution; metrics by match path; error analysis listing ≥10 FP and ≥10 FN when available; threshold sensitivity sweep. You CANNOT create or edit gold labels. gold/labels/ is currently empty, so the real gold-set evaluation cannot run yet: produce the queue, prove the evaluator on test fixtures in src/test only (clearly labeled synthetic, never presented as gold results), and report the gold-set evaluation as BLOCKED-ON human (labeling ≥200 pairs). Do not invent results.

## Upstream decisions — decide and justify, don't implement outside your tree
- Blocking families: state confirm/replace/add/drop for each of the six families, with reasoning (recall vs. candidate blowup, evidence from the 251 Phase 4 candidates and the `tamarind|b` group of 11). Implement blocking-key definitions in your module if useful; any change to the Hadoop blocking job is BLOCKED-ON hadoop-engineer with a precise spec.
- `reference/` in dblp-subset-v1: give a recommendation with reasoning (what these records are, whether they carry authorship/coauthor signal, effect on ER). Changing the manifest is BLOCKED-ON dataset-engineer; the final call is the human's.

## Gate
Run `sbt check` after your last source change and report its actual output (test counts per module). Only report a command as successful after seeing successful output. Do not touch .claude/.last-test-run.

## Report
Structured final report with all required fields (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE). In the body include: policy version, feature definitions, thresholds, model and prompt versions, confusion matrix (or explicit "not available — labels pending"), unresolved rate on the 251 Phase 4 sample candidates, representative errors (or why none), the blocking-family decision with reasoning, and the reference/-subset recommendation with reasoning. STATUS: if everything in your tree is done and sbt check passed but only the gold evaluation waits on labels, use BLOCKED-ON with OWNER human and say so plainly.

---

## 3. Review #1 [orchestrator → code-reviewer]

REVIEW WORK ORDER — Phase 5 entity resolution, pre-labeling review (orchestrator → code-reviewer)

Scope: everything under modules/entity-resolution/** (all new, untracked; nothing else in the repo changed). The implementer's report is at docs/agent-runs/phase-05/agent-report.md — read it, but verify every claim against the actual files rather than trusting it. Constitution: CLAUDE.md and docs/agents.md.

Context: the gold set has NOT been labeled yet. The human is about to hand-label ≥200 pairs from modules/entity-resolution/gold/queue/er-review-queue-v1.jsonl. This review must catch anything that would waste or bias that labeling effort, plus correctness defects.

Focus areas, in priority order:
1. Over-merging: any path where ambiguous identities, conflicting authoritative IDs, or name-only evidence can reach ACCEPTED; CONFLICT/UNRESOLVED carrying a target; LLM output able to create identifiers, alter records, or bypass the band/budget/schema checks; cache key completeness (input hash, prompt version, model version, policy version).
2. Label leakage and queue blindness: does the labeler-facing queue (er-review-queue-v1.jsonl) expose scores, outcomes, strata, or match path that would anchor the labeler? Is the NoLabelLeakageSpec guard actually effective, or does it pass vacuously? Is the queue stratification sound for estimating precision AND recall (incl. recall probes outside blocking)?
3. The disclosed in-session policy edits (bias change, reject 0.3→0.2 after observing sample outcomes): judge whether er-policy-v1 should be bumped to v2 or otherwise flagged; this is a recommendation for the human.
4. Hardcoding: thresholds, weights, model IDs, paths must come from versioned config, not literals in logic. LLM call isolated behind a port with no live client.
5. Provenance on every output record; strict JSON decoding; determinism of outputs and queue generation.
6. Evaluator correctness: P/R/F1/coverage/confusion matrix per entity kind and per match path; handling of AMBIGUOUS labels and unresolved/conflict outcomes in coverage vs precision; threshold sensitivity.
7. Tests that pass when behavior is broken.
8. Ownership: confirm nothing outside modules/entity-resolution/** was written and gold/labels/** is untouched.

Return APPROVE or REQUEST_CHANGES. Every finding must cite file:line, severity, and owning agent. Separately list items that are human decisions rather than defects.

---

## 4. Repair-01 [orchestrator → entity-resolution-engineer]

### 4a. Original dispatch

WORK ORDER — Phase 5 repair-01 (orchestrator → entity-resolution-engineer, fresh context)

You own modules/entity-resolution/** only, except gold/labels/** (human-owned, empty, do not touch). Anything outside your tree → BLOCKED-ON <owner> with evidence.

Inputs (read both in full first):
- docs/agent-runs/phase-05/agent-report.md — the previous dispatch's report (your module's current state, versions, thresholds, decisions).
- docs/agent-runs/phase-05/review-report.md — code-reviewer REQUEST_CHANGES: majors 1-6, minors 7-13, nit 14. Verify each finding against the code yourself before fixing.

Human decisions (made by the human in this session — these are binding for this work order):
1. Policy version: freeze er-policy-v1 unchanged as the pre-label baseline (it is calibrated in-sample on the synthetic Phase 4 sample). All behavior fixes ship as a new er-policy-v2 (and bump any other affected versions: features, decision envelope, block keys, etc., as appropriate). Regenerate the review queue as er-review-queue-v2 with a deterministic calibration/hold-out split (hash of queueItemId) recorded in the strata and manifest, NOT in the blind queue file. Gold metrics will be reported on the hold-out partition only. Leave the v1 queue files in place unless keeping them causes ambiguity — if you remove or supersede them, say so explicitly.
2. Profile-asserted identifiers (present only via a source's author profile, not on the record) are features only under v2: they feed the probabilistic score but can never on their own trigger EXACT_ID ACCEPTED. Record-stated identifiers remain authoritative. The v2 queue shows stated and profile-asserted identifiers in separate fields (finding 8).
3. Preprint vs version of record: they are distinct works joined by a typed "version-of" relationship — neither ACCEPTED as the same work nor CONFLICT. Classify 10.48550 DOIs as arXiv. If core has no type for this relationship, carry it in your module's decision envelope with a new outcome/relation code, document it, and list a core contract request for domain-engineer as a non-blocking follow-up (do not block on it).
4. Scope: fix all 14 findings, in the reviewer's order: 1, 4, 2, 3; then 6, 5, 7, 8; then 9-14. For finding 2, choose the fix and justify it (an eligibility gate requiring a present positive non-name feature is preferred). Every fix gets a test that fails without it and asserts outcomes, not just paths. Pin the observed v2 sample outcome table in Phase4SampleSpec (finding 11).

Constraints unchanged: no live model calls, no hardcoded model IDs/thresholds in logic, no new library dependencies (BLOCKED-ON build-engineer if needed), no labels created, no results invented. Policy values in v2 must be justified by principle, not tuned on observed sample outcomes; disclose any value set after observing outcomes.

Gate: `sbt check` after your last source change; report its actual output with per-module test counts. Then `bash .claude/hooks/verify-tests-ran.sh --check`. Do not touch .claude/.last-test-run.

Report: full structured report (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE). Include a per-finding table (finding #, fix, file:line, test name), the v2 versions/thresholds/weights diff from v1, the v2 queue manifest (sizes per kind, origin, stratum, calibration vs hold-out counts), and the v2 outcome table and unresolved rate on the Phase 4 sample. Expected STATUS: BLOCKED-ON human (labeling the v2 queue) if all else is done and check passes.

### 4b. Human's repair-01 work order [human → orchestrator], received while 4a was running

Phase 5 repair-01 work order, plus a human decision on policy versioning.

Human decision (record this when repair-01 lands):
- Freeze er-policy-v1 exactly as currently committed-to-scratchpad state. Do not
  edit er-policy-v1.json again. It is the pre-label calibrated baseline and stays
  named v1 only because it was never published — but its behavior is frozen from
  this point.
- All behavior changes from majors 1-4 ship as er-policy-v2 (new policy file,
  new ErVersions constant). Do not reuse the v1 version string for changed
  behavior.
- Regenerate the review queue under the v2 policy and v2 queue version
  (er-review-queue-v2), including the hold-out split from finding 6.
- Report gold metrics for v2 on the hold-out partition only, once labels exist.

Send entity-resolution-engineer a repair dispatch, recommended order from
code-reviewer's review-report.md section 7:
1. Finding 1: ambiguous linked-work homonym — when work.linked=1 and the
   deterministic uniqueness test fails, cap at UNRESOLVED (reason
   ambiguous-linked-name); never allow the probabilistic accept. Add a test
   asserting the outcome.
2. Finding 4: add a post-pass over resolveAll's output that builds components
   from ACCEPTED edges and downgrades any component containing a
   REJECTED-by-rule, CONFLICT, or authoritative-ID-disagreement pair to
   CONFLICT with a reason code. Test it.
3. Finding 2: require at least one present, positive non-name feature
   (coauthor, affiliation, linked work, identifier) before a pair is LLM-
   eligible, or reject an accept whose citedFields are all name.*/left.name/
   right.name. Fix AdjudicationSpec's P1 fixture test, which currently asserts
   the bad behavior (ACCEPTED on name-only) as correct — flip it to assert
   UNRESOLVED/abstain.
4. Finding 3: more than one distinct value in a person-identity namespace
   (ORCID, DBLP person, OpenAlex author, S2 author) on one side of a pair is a
   conflict marker → CONFLICT or UNRESOLVED, never EXACT_ID ACCEPTED. Classify
   10.48550 DOI prefix as arXiv in ErNormalize.classifyLink.
5. Finding 6: QueueCli assigns each item deterministically (hash of
   queueItemId) to calibration or holdout; record in strata and manifest, not
   the blind queue file. GoldEvalCli reports holdout metrics separately.
   Tighten NoLabelLeakageSpec with "labels" path-segment checks (not just
   string-token matching), since it currently can't catch the real leakage
   risk (tuning v2 on labels that are then reported).
6. Finding 5: GoldEvalCli joins the strata file and reports per-origin metrics;
   probe pairs are treated as "not decided" rather than re-decided, so a
   blocking miss is never credited/blamed to the resolver; write available
   counts per stratum to the manifest; report inverse-probability-weighted
   recall or state explicitly that recall is in-sample.
7. Minor 7: draw tier-2 probes from pairs with some name affinity (shared
   surname token, compatible initials, sorted-token/transliteration match);
   cap uniform-random negatives at a small documented count.
8. Minor 8: split statedIdentifiers from profileAssertedIdentifiers (with the
   asserting profile) in the queue format.
- Minors 9-14 deferred to a later repair round unless trivial to fold in now.
- Regenerate the queue (er-review-queue-v2) only after 1-6 are in, per the
  review's own ordering.

Send dataset-engineer a separate work order:
- Exclude reference/ from dblp-subset-v1 by default (manifest change). Rationale
  per agent-report.md: ~1.02 authors/record in that prefix (almost no coauthor
  pairs), 22,224 of the S7-prefix records are reference/ with 20,259 tagged
  publtype=encyclopedia, and for ER these become name-only mentions that load
  the LLM band and enlarge common-surname blocking groups without adding
  genuine coauthorship signal. If dataset-engineer has a reason to include them
  anyway, they must be flagged and excluded from publication-count and
  coauthor-metric aggregates rather than silently included.

After entity-resolution-engineer reports repair-01 complete and the queue is
regenerated as v2, send code-reviewer a focused re-review of just the diff
(policy, Resolver, QueueCli, GoldEvalCli, NoLabelLeakageSpec changes) before
any human labeling starts.

### 4c. Amendment sent to the running agent [orchestrator → entity-resolution-engineer]

AMENDMENT to your repair-01 work order. The human sent this directly, and it overrides the earlier work order wherever they conflict.

1. Do not edit er-policy-v1.json again. Its behavior is frozen as it stands now. Every behavior change goes into a new er-policy-v2 file with a new ErVersions constant. Never reuse the v1 version string for changed behavior.
2. Scope:
   - Do findings 1, 4, 2, 3, 6 and 5, in that order, then minors 7 and 8.
   - Minors 9 to 14 are deferred to a later repair round. Fold one in only if it is trivial, and list it in your report.
   - The earlier "all 14" instruction is superseded.
3. Specifics:
   - F1: when work.linked=1 and the deterministic uniqueness test fails, cap the outcome at UNRESOLVED with reason `ambiguous-linked-name`. The probabilistic accept must never apply. The test asserts the outcome.
   - F4: add a component post-pass over the resolveAll output, built from ACCEPTED edges. Downgrade any component that contains a REJECTED-by-rule pair, a CONFLICT pair, or an authoritative-ID-disagreement pair to CONFLICT, with a reason code. Test it.
   - F2: add a non-name-feature eligibility gate, or reject any accept whose citedFields are name-only. Also flip AdjudicationSpec's P1 fixture test: it must assert UNRESOLVED or abstain, not ACCEPTED.
   - F3:
     - On either side of a pair, more than one distinct value in a person-identity namespace (ORCID, DBLP person, OpenAlex author, S2 author) gives CONFLICT or UNRESOLVED, never EXACT_ID ACCEPTED.
     - ErNormalize.classifyLink classifies 10.48550 DOIs as arXiv.
   - F6:
     - Deterministic calibration/holdout split by hash of queueItemId, recorded in the strata and the manifest only.
     - GoldEvalCli reports holdout metrics separately.
     - NoLabelLeakageSpec checks for a "labels" path segment, not just string tokens.
   - F5:
     - GoldEvalCli joins the strata and reports metrics per origin.
     - Probe pairs are treated as "not decided", never re-decided.
     - The manifest records available counts per stratum.
     - Report inverse-probability-weighted recall, or state explicitly that recall is in-sample.
   - Minor 7: tier-2 probes come from name-affinity pairs. Cap uniform-random negatives at a small, documented count.
   - Minor 8: separate statedIdentifiers from profileAssertedIdentifiers, the latter with the asserting profile.
4. Generate er-review-queue-v2, with the holdout split, only after findings 1 to 6 are in.
5. Still in force from the earlier work order:
   - Profile-asserted IDs are features only and never EXACT_ID on their own.
   - Preprint and version of record are linked by a typed "version-of" relation. They are neither the same work nor a CONFLICT.
   - No live LLM, no new dependencies, no labels.
   - sbt check, then the marker check.
   - Full structured report.

### 4d. Resume after usage-limit cut-off [orchestrator → entity-resolution-engineer]

Resume repair-01 where you stopped: your run was cut off by a usage-limit error, not by any decision. Your last note was "Now the label-path guard (refuse-only), then ErCli, QueueCli, ResolveCli."

Before you edit anything, check the working tree under modules/entity-resolution/ to confirm what actually landed. Don't redo work that's already done. The amended work order still applies in full: v1 is frozen, findings go in the order 1,4,2,3,6,5, then minors 7 and 8, minors 9-14 only if trivial, and er-review-queue-v2 is generated only after findings 1-6 are in.

When you finish, run sbt check and then the marker check, and send the full structured report.

---

## 5. reference/ exclusion [orchestrator → dataset-engineer]

WORK ORDER — Phase 5: dataset-engineer, exclude DBLP `reference/` from dblp-subset-v1 (orchestrator → dataset-engineer)

You own datasets/** only. Do not write anywhere else. Anything outside it → BLOCKED-ON <owner> with evidence.

Human decision (made by the human in this session): exclude `reference/` records from `dblp-subset-v1` by default. This is a manifest change in datasets/dataset-manifest.yaml (plus any subset rule, sample script, or schema note under datasets/ that must agree with it).

Rationale (from entity-resolution-engineer's analysis, docs/agent-runs/phase-05/agent-report.md, "`reference/` recommendation"; also see docs/agent-runs/phase-04/human-gate.md, which deferred this to Phase 5):
- In the approved 1 MiB bounded DBLP read (S7 prefix, datasets/.work/, untracked), all 22,224 records were `reference/` and 20,259 carry `publtype=encyclopedia`.
- They average ~1.02 authors per record (22,716 authors), so they contribute almost no coauthor pairs.
- For entity resolution they become name-only mentions with no coauthor context. They load the LLM band and enlarge common-surname blocking groups without adding real coauthorship signal.

If you find a concrete reason to include them anyway, do not include them silently. They must be flagged, and excluded from publication-count and coauthor-metric aggregates. State that reason in your report and leave the final call to the human.

Constraints:
- Do not fetch any new DBLP data or a full corpus. Work from the existing manifest, scripts, and samples. If you need data you don't have, report BLOCKED-ON human.
- Do not invent counts, licenses, or identifiers. The figures above come from the agent report; cite them as such.
- If the subset version or the manifest schema version must change, do it consistently and say why.
- Note any impact on the Hadoop extraction job in modules/hadoop. For example, whether it reads the subset rule from the manifest or hardcodes record kinds. Changes there are hadoop-engineer's: report them as a follow-up and do not make them.

Gate: run the dataset gates used in Phase 4 (the manifest `validate` and the dataset selftest; see docs/agent-runs/phase-04/commands.md for the exact commands) and report their actual output. If you change any *.scala, *.sbt, or project/** file (you should not need to), also run `sbt check`.

Report: full structured report (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE), including the exact manifest diff.

---

## 6. Review #2 [orchestrator → code-reviewer]

REVIEW WORK ORDER: Phase 5, focused re-review of repair-01, plus the dataset manifest change (orchestrator → code-reviewer, pre-labeling)

Read first:
- docs/agent-runs/phase-05/review-report.md: your prior REQUEST_CHANGES, findings 1-14.
- docs/agent-runs/phase-05/repair-01.md: the human decisions, the orchestrator's verification, and entity-resolution-engineer's repair report. It has a per-finding table with file:line and test names. Verify every claim against the files themselves; do not take the report's word for it.
- docs/agent-runs/phase-05/dataset-report.md: dataset-engineer's `reference/` exclusion.

Human decisions are binding; judge the work against them, not against alternatives:
- er-policy-v1 is frozen. All fixes ship as er-policy-v2.
- Profile-asserted IDs are features only, never EXACT_ID on their own.
- A preprint and its version of record are linked by VERSION_OF and are not the same work.
- The queue is er-review-queue-v2, with a calibration/hold-out split. Gold metrics are reported on the hold-out partition only.
- Minors 9-14 were deferred unless trivial. Minors 9 (partial) and 10 are deferred; do not fail the review on them.
- `reference/` is excluded from dblp-subset-v1 by default.

Part A, entity resolution (modules/entity-resolution/**). Re-review only the repair diff:
1. Is each of findings 1-8, 11, 12, 13 and 14 actually closed? Does each test assert the outcome and fail on v1 behavior, as claimed? Focus files: policy/Resolver.scala, ids/ExactIdentifiers.scala, policy/MatchPolicy.scala, eval/Evaluator.scala, queue/ReviewQueue.scala, cli/{ErCli,QueueCli,GoldEvalCli,LabelPathGuard}.scala, er-policy-v2.json, test/.../PolicyV2Spec.scala, AdjudicationSpec, NoLabelLeakageSpec, Phase4SampleSpec.
2. New over-merge or under-merge paths introduced by the fixes. Check in particular:
   - the component post-pass: correctness, determinism, and the maxComponentSize behavior;
   - the version-of rule: can it wrongly REJECT a true same-work pair?
   - the identity-ambiguity guard;
   - whether er-policy-v1 still runs byte-for-byte as before through the shared code paths.
3. Label leakage and queue blindness for v2:
   - Is the hold-out split deterministic, and absent from the blind queue file?
   - Do LabelPathGuard and the leakage spec actually guard anything?
   - Is the IPW and in-sample recall arithmetic correct?
   - Are probes truly never decided?
4. Disclosed values: are the v2 additions (asserted agree 1.5, disagree −3.0, llmRequiresAnyOf lists, maxComponentSize 2000) justified by principle rather than tuned? Is the `--minimum 150` CLI choice disclosed adequately?
5. Ownership: only modules/entity-resolution/** was changed by this repair, gold/labels/** is empty, and er-policy-v1.json is unchanged. The orchestrator measured sha256 52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce.

Part B, dataset manifest (datasets/**, five modified files listed in dataset-report.md):
1. Does the subset rule correctly and unambiguously exclude `reference/` keys for both smoke and integrated_run?
2. Does validator rule M8 check what it claims, and do the selftest 4b cases fail on bad input?
3. Is every cited count attributed to its source (the agent report or the schema note), and not invented?
4. Is the decision to keep the name `dblp-subset-v1` sound?
5. Is the new open question about an empty smoke subset stated accurately?

Return APPROVE or REQUEST_CHANGES, separately for Part A and Part B. Give each finding a file:line, a severity, and an owning agent. List human decisions separately from defects. Known human decisions are pending on queue size (168 items, 88 hold-out, below the earlier 200 target) and on key-prefix versus publtype matching. Give a recommendation on each, but do not count either as a defect.

---

## 7. Repair-02 [orchestrator → entity-resolution-engineer]

### 7a. Dispatch

WORK ORDER: Phase 5 repair-02 (orchestrator → entity-resolution-engineer, fresh context)

You own modules/entity-resolution/** only, except gold/labels/**, which is human-owned and empty; do not touch it. Anything outside your tree → BLOCKED-ON <owner> with evidence.

Read these in full first:
- docs/agent-runs/phase-05/repair-01.md: the human decisions so far, and the repair-01 report describing the current v2 state.
- docs/agent-runs/phase-05/review-report-02.md: code-reviewer's REQUEST_CHANGES on Part A. Findings: A1 major; A2, A3, A4 minor; A5-A9 nits. Check each finding against the code yourself before you fix it.

Human decisions (made by the human in this session; binding):
1. A1 is fixed in er-policy-v2, not v3. v2 has never been labeled or published. er-policy-v1 stays frozen: do not edit er-policy-v1.json (sha256 52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce).
2. Scope: fix A1, A2, A3, A4, then A5-A9.
3. A2 is a policy rule. Under v2, a PROBABILISTIC ACCEPT needs at least one present, positive feature that is not:
   - a name feature;
   - weak context (work title, year, venue);
   - a profile-asserted identifier.

   Examples that do qualify: coauthor overlap, affiliation, a linked work, a stated identifier, citation overlap. If no such feature is present, the pair stays UNRESOLVED, with a reason code. Define the list of qualifying features per kind in the policy file, set from principle. Also correct the "name-only + assertion = 0.82" disclosure. Whether WORK needs an analogous rule is for you to decide: justify your answer from principle, not from observed outcomes.
4. Queue size: the human accepted a queue of about 168 items. Do not pad it with random negatives.
   - If your fixes change any decision or stratum on the Phase 4 sample, regenerate er-review-queue-v2. Keep the version name, since it is unlabeled and unpublished. Use the same split and the same inputs. Report the new sha256 values and the manifest, and diff them against the repair-01 manifest.
   - If nothing moves, leave the queue untouched and say so.
5. Earlier decisions stand:
   - profile-asserted IDs are features only;
   - a preprint and its version of record are linked by VERSION_OF and are not the same work;
   - gold metrics are reported on hold-out only;
   - minors 9 and 10 stay deferred.

Specific direction from the review:
- A1:
  - VERSION_OF requires positive preprint evidence on the preprint side: an arXiv DOI (10.48550), arXiv as the record source, a DBLP `journals/corr/` key, or a CoRR/arXiv venue.
  - Otherwise, an arXiv-only agreement with DOI on one side only gives UNRESOLVED (`arxiv-only-agreement`): no REJECT and no relation.
  - An inferred version-of is a hard non-match in the component post-pass only when that evidence is present.
  - Add negative tests: the same work with the DOI missing on one side is not REJECTED. Add a component test: the OA–Crossref DOI edge is not downgraded.
- A3: asserted name-valued DBLP aliases (for example an S2 `externalids.DBLP` list of names) must not trigger `id-multivalued`. Count only values that resolve to distinct DBLP person keys. Add a test.
- A4:
  - Replace the quadratic hard-constraint scan with O(n) grouping, by workId and by stated identifier value per namespace.
  - Downgrade only the edges on paths between violating members, not the whole component.
  - Remove `maxComponentSize`, or ground it in a stated principle that does not downgrade large genuine hubs.
  - Report the number of downgraded edges in the run summary.
  - Keep the output deterministic. Test that a large consistent component is not downgraded.
- A5: either select the decision envelope per policy generation, or document v1 as frozen in outcomes only. Choose one and say which.
- A6: rename the test so its name matches its assertion.
- A7: LabelPathGuard resolves real paths when the file exists. Make its doc comment accurate: it is defence in depth.
- A8: GoldEvalCli reports hold-out by default. Calibration output goes to a separate file or behind an explicit flag.
- A9: make the labeler guidance on profile-asserted identifiers in gold/queue/README.md neutral. They are third-party claims to be weighed on their merits, with no reference to the policy's rules.

Constraints, unchanged:
- No live model calls.
- No hardcoded thresholds or model IDs in logic.
- No new dependencies; if you need one, report BLOCKED-ON build-engineer.
- No labels.
- No invented results.
- New policy values must be set from principle. Disclose any value set after you observed outcomes.
- Every fix gets a test that fails without it and that asserts outcomes.
- Update the pinned v2 outcome table in Phase4SampleSpec if it changes, and explain each change.

Gate: run `sbt check` after your last source change and report its actual output, with test counts per module. Then run `bash .claude/hooks/verify-tests-ran.sh --check`. Do not touch .claude/.last-test-run.

Report: a full structured report with STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE and NEXT GATE. Include:
- a per-finding table: finding, fix, file:line, test name;
- the v2 policy diff since repair-01;
- the v2 outcome table and unresolved rate on the Phase 4 sample, against the repair-01 values;
- the queue status: regenerated or untouched, with sha256 values and the manifest diff.

Expected STATUS: BLOCKED-ON human (labeling the v2 queue), provided everything else is done and sbt check passes.

### 7b. Resume after stream stall [orchestrator → entity-resolution-engineer]

Resume repair-02 where you stopped. Your run was cut off by a stream stall, not by any decision. Your last note was "Now the tests most affected."

Before editing anything, check the working tree under modules/entity-resolution/ to confirm what actually landed, and don't redo work that's already done. The repair-02 work order still applies in full.

Finish the remaining fixes and tests. Regenerate er-review-queue-v2 only if outcomes moved. Then run sbt check and the marker check, and send the full structured report.

---

## 8. Review #3 [orchestrator → code-reviewer]

REVIEW WORK ORDER: Phase 5, focused re-review of repair-02 (orchestrator → code-reviewer, pre-labeling)

Read first:
- docs/agent-runs/phase-05/review-report-02.md, your prior review. Part A was REQUEST_CHANGES: A1 major; A2, A3 and A4 minor; A5-A9 nits.
- docs/agent-runs/phase-05/repair-02.md, which holds the human decisions, the orchestrator's verification (marker FRESH, sha256 of v1 and of the queue files) and entity-resolution-engineer's report. That report includes a per-finding table with file:line references and test names. Verify every claim against the actual files.

Scope: modules/entity-resolution/** only. Part B (datasets) was already approved, so do not re-review it.

Human decisions (binding):
- A1 was fixed inside er-policy-v2, not v3. v1 is frozen.
- A2 is a policy rule. A probabilistic ACCEPT needs a present, positive feature that is not a name feature, not weak context (title, year, venue) and not a profile-asserted ID.
- The queue (about 168 items, 88 hold-out) is accepted without padding.
- Minors 9 and 10 stay deferred. Profile-asserted IDs are features only. VERSION_OF is a link between works, not a same-work match.

Check:
1. A1 (blocks labeling). Is VERSION_OF now issued only with positive preprint evidence? Does an arXiv-only agreement with a DOI on one side only give UNRESOLVED with no relation and no override through the score or the LLM? Does the post-pass treat version-of as a hard non-match only when that evidence is present? Can the four evidence kinds misfire? For example: a version of record whose venue string contains "arXiv"; a DBLP `journals/corr/` key on the version-of-record side; a work that carries both a 10.48550 DOI and a journal DOI. Do the negative and component tests really fail on the repair-01 code?
2. A4. Is the new ComponentGraph (iterative Tarjan, block-vertex tree, path marking) correct and deterministic? Does it downgrade exactly the edges on paths between violating members? The report discloses a transitive-clustering risk (one member carrying two values in one namespace), and a stricter id-disagree rule that no longer exempts members agreeing in another namespace. Decide whether either is a defect. Also check that removing maxComponentSize is safe, and that a policy file still setting it is refused.
3. A2. Are the acceptRequiresAnyOf lists for both kinds principled, and does the gate cover both the PROBABILISTIC and the LLM_ADJUDICATED accept paths? Is it right that the WORK rule is currently inert?
4. A3. Is the asserted-DBLP key-resolution rule sound? In particular, check the homonym-number rule (a value ending in ` NNNN` is treated as a person key even when the snapshot has no such record), which was added after a unit fixture failed. Can a crafted or erroneous assertion exploit it to create agreement or disagreement?
5. A5-A9. Are they closed? A7's real-symlink test is CANCELED on this Windows account (no symlink rights). Judge whether the substituted-resolver test covers the logic adequately.
6. Regressions. Look for new over-merge or under-merge paths, label leakage, and changes to v1 outcomes. The Phase 4 sample table did not change at all, so judge whether the tests alone exercise the new logic adequately.
7. Ownership. Only modules/entity-resolution/** changed in this repair. gold/labels/** is empty. er-policy-v1.json and the queue files are unchanged (see the hashes in repair-02.md).

Return APPROVE or REQUEST_CHANGES. Give every finding a file:line, a severity and an owning agent, and list human decisions separately from defects. State explicitly whether labeling may begin.

---

## 9. Repair-03

### 9a. Human's repair-03 instruction [human → orchestrator]

R1: fix via stopword filtering on affiliation comparison (strip "University", "of",
"Department" and similar common tokens before scoring affiliation similarity).
Send repair-03 now: R1 (above), R2, R3, N1-N4, to run in parallel with human labeling
— it doesn't touch the queue files.
Confirm: reference/ exclusion stays key-prefix-based (not publtype), per the
reviewer's repeated recommendation.

### 9b. Dispatch [orchestrator → entity-resolution-engineer]

WORK ORDER: Phase 5 repair-03 (orchestrator → entity-resolution-engineer, fresh context)

You own modules/entity-resolution/** with three exceptions:
- `gold/labels/**` is human-owned. The human is labeling there right now, in parallel with this work. Do not read, list, open or write anything under gold/labels/. Your policy work must not see any labels.
- The `gold/queue/**` files are frozen. Do not modify, regenerate or rewrite them: `er-review-queue-v2.*`, `er-review-queue-v1.*` and `README.md`. If a fix seems to need a queue change, stop and report BLOCKED-ON human.
- `er-policy-v1.json` is frozen. Its sha256 is 52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce.

Anything else outside your tree: report BLOCKED-ON <owner> with evidence.

Read these in full first:
- docs/agent-runs/phase-05/repair-02.md, for the current v2 state and the decisions made so far.
- docs/agent-runs/phase-05/review-report-03.md, code-reviewer's APPROVE with findings R1-R3 (minor) and N1-N4 (nits). Check each finding against the code yourself before fixing it.

The human has made these decisions in this session, and they bind you:
1. Fix everything in er-policy-v2. v2 has never been evaluated against labels and no eval has been run, so do not bump the version.
2. R1: fix it with stopword filtering in the affiliation comparison. Before scoring affiliation similarity, strip common generic tokens such as "university", "of", "department" and similar ones (for example "the", "and", "institute", "school", "faculty", "college", "center"/"centre", "laboratory"/"lab"). Requirements:
   - Keep the list versioned and in config, either as a policy field or as a resource the policy references. It must not be a literal inside the scoring logic.
   - Choose the list from principle: generic institutional and function words. Do not tune it on observed sample outcomes, and disclose it in full.
   - If both affiliations are empty after filtering, the feature counts as absent, not as 0 and not as positive.
   - Version the feature-definition change in the normal way for an unpublished v2 (er-features-v2 corrected in place), or justify a different choice.
   - Add the reviewer's failure input as a test: the A2 pair plus "University of Oxford" vs "University of Cambridge" must end UNRESOLVED. Add a control where a real shared institution token qualifies.
3. Fix R2, R3 and N1-N4 as the review suggests:
   - R2: the component version-of violation fires only for (preprint, DOI-side) member pairs that also meet the pairwise preconditions. Add a test with the reviewer's CoRR-key input, in which P–S stays ACCEPTED.
   - R3: build per-block edge lists when the graph is built, so the work is proportional to the edges actually marked. Correct the cost statements, and add a test with many violations on a large graph.
   - N1: correct the comment saying the WORK rule is "inert". Test the rule with the shipped v2 policy, using the reviewer's Y. Wang / L. Wang input.
   - N2 and N3: fix the doc comments.
   - N4: add an executed realPath test that works without symlink rights.
4. Decisions made earlier still apply:
   - Profile-asserted IDs are features only.
   - VERSION_OF needs positive preprint evidence.
   - Gold metrics come from the hold-out only.
   - Minors 9 and 10 stay deferred.

Constraints that have not changed: no live model calls, no hardcoded thresholds or model IDs in logic, no new dependencies (report BLOCKED-ON build-engineer if one is needed), no invented results. Every fix needs a test that fails without it and that asserts outcomes. If the Phase 4 v2 outcome table changes, update the pinned table and explain every changed cell. Do not rerun QueueCli into gold/queue/. If you want to check whether queue strata would move, write only to the scratchpad and report the result.

Gate: run `sbt check` after your last source change and report its real output, with test counts per module. Then run `bash .claude/hooks/verify-tests-ran.sh --check`. Do not touch .claude/.last-test-run.

Report: the full structured report, with fields STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE and NEXT GATE. Also include:
- a table per finding: finding, fix, file:line, test name;
- the full stopword list and its rationale;
- the v2 policy diff since repair-02;
- the v2 outcome table and unresolved rate on the Phase 4 sample, compared with repair-02;
- whether the queue strata would move, checked in the scratchpad only. A confirmation that no file under gold/ was touched or read.

Expected STATUS: BLOCKED-ON human (gold labels pending), provided everything else is done and sbt check passes.

---

## 10. Review #4 [orchestrator → code-reviewer]

### 10a. Dispatch

REVIEW WORK ORDER: Phase 5, focused re-review of repair-03 (orchestrator → code-reviewer). This review must finish before the first gold evaluation.

Read first:
- docs/agent-runs/phase-05/review-report-03.md: your prior APPROVE, with findings R1-R3 (minor) and N1-N4 (nits).
- docs/agent-runs/phase-05/repair-03.md: the human decisions, the orchestrator's verification (marker FRESH; v1 and queue sha256 unchanged), and entity-resolution-engineer's report. That report includes a per-finding table and the full stopword list. Check every claim against the actual files.

Scope: modules/entity-resolution/** only. Do NOT read, list or open anything under modules/entity-resolution/gold/labels/: the human is labeling there right now.

Binding human decisions:
- Fix R1 with stopword filtering in the affiliation comparison, removing "University", "of", "Department" and similar common tokens before scoring.
- All fixes go into er-policy-v2. er-policy-v1 is frozen.
- The queue files are frozen.
- Earlier decisions still stand: profile-asserted IDs are features only; VERSION_OF needs positive preprint evidence; results are reported on the hold-out only; minors 9 and 10 are deferred.

Check:
1. R1:
   - Is the filtering correct, and is it applied symmetrically?
   - Is the stopword list versioned config, not a literal in the logic?
   - Is the "absent when nothing remains" rule implemented as described? Is the per-name-pair absence rule sound?
   - Does v1 still run the old definition?
   - Is the list principled? Does it remove any token that genuinely identifies an institution? For example, "polytechnique" and "hochschule" are proper parts of some institution names.
   - The agent discloses an R1 residual: shared discipline or location tokens such as "computer science" or "uk" still qualify. Give a recommendation for the human, and do not count it as a defect.
2. R2:
   - Does the post-pass version-of violation now require exactly the pairwise preconditions?
   - Is the A1 control (real preprint evidence still downgrades) intact?
   - Does the test fail on the repair-02 code? The agent reports that it restored the old block to show this.
3. R3:
   - Are the per-block edge lists correct and deterministic?
   - Are the cost statements accurate now?
   - Is the 60 s timing test likely to flake in CI?
4. N1-N4: are they closed? Does the N4 test exercise `realPath` without symlinks?
5. Regressions: look for over-merge or under-merge paths, label leakage, and any change to v1 outcomes.
6. Ownership: only modules/entity-resolution/** changed in this repair. er-policy-v1.json and the queue files are unchanged; use the hashes in repair-03.md.

Return APPROVE or REQUEST_CHANGES. For each finding give file:line, severity and the owning agent. List human decisions separately from defects. State explicitly whether the first gold evaluation (GoldEvalCli, hold-out only) may run once labels exist.

### 10b. Resume after usage-limit cut-off [orchestrator → code-reviewer]

Please resume the repair-03 re-review from where it stopped. The run was cut off by a usage-limit error, not by any decision. Your last note was "Now the code. Starting with Features.scala." The work order is unchanged. In particular, don't read, list, or open anything under modules/entity-resolution/gold/labels/. Finish the review and return the full report, with an APPROVE or REQUEST_CHANGES verdict and an explicit statement on whether the hold-out gold evaluation may run once labels exist.

---

## 11. Repair-04 [orchestrator → entity-resolution-engineer]

WORK ORDER: Phase 5 repair-04 (orchestrator → entity-resolution-engineer, fresh context)

You own modules/entity-resolution/** with three carve-outs:
- `gold/labels/**` is human-owned. The human is labeling there in parallel with this work. Do not read, list, open or write anything under it. Grep and find calls must exclude it.
- `gold/queue/**` is frozen. Do not modify or regenerate anything in it.
- `er-policy-v1.json` is frozen. Its sha256 is 52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce.

Anything else outside your tree: report BLOCKED-ON <owner> with evidence.

Read these in full first:
- docs/agent-runs/phase-05/repair-03.md for the current v2 state and the decisions made so far.
- docs/agent-runs/phase-05/review-report-04.md, code-reviewer's APPROVE with m1 (minor), n1, n2, n3 (nits) and human decision 1 (the R1 residual). Check each item against the code yourself before you change anything.

Human decisions made in this session (binding):
1. R1 residual. In er-policy-v2, remove `affiliation.name_similarity` from `researcher.acceptRequiresAnyOf` and from `researcher.llmRequiresAnyOf`. It remains a scored feature with its current weight and stopword filtering. After this change, `affiliation.id_overlap` is the only affiliation feature that can qualify an accept or LLM eligibility.
   - Keep the version name er-policy-v2. No gold evaluation has run yet.
   - Add tests that fail on the repair-03 code:
     - "Department of Computer Science, Oxford" vs "Department of Computer Science, Cambridge", plus the A2 pair setup (name, profile assertion, same year/venue, similar title) → UNRESOLVED with `accept-lacks-qualifying-evidence`.
     - The same setup with no other qualifying feature → not LLM-eligible, 0 model calls.
     - Control: a shared `affiliation.id_overlap` still qualifies.
   - Update the repair-03 R1 control test, which expected ACCEPTED on affiliation name alone, so that it reflects the new rule. Explain the change.
   - Update MatchPolicySpec's pinned qualifying lists.
2. m1 (stopword coverage for transliterated and non-Latin forms) is not fixed in this repair. After decision 1 it affects only the score, not accept or LLM eligibility. Record it as a known score-only residual in ErVersions or in the policy documentation. Do not change the stopword list.
3. Fix n1 (the ErVersions absence-rule wording), n2 (the R2 test comment about {P, C}) and n3:
   - (a) Replace the wall-clock bound in the R3 test with a deterministic step-count assertion, or justify a much looser bound.
   - (b) Delete the temp directory and close the `Files.list` stream in NoLabelLeakageSpec.
4. Earlier decisions still stand: profile-asserted IDs are features only; VERSION_OF needs positive preprint evidence; metrics are hold-out only; minors 9 and 10 are deferred. Treat the v2 feature definition as final after this repair. Any later change after evaluation needs a new version. State this in ErVersions.

Constraints, unchanged: no live model calls; no hardcoded thresholds or model IDs in logic; no new dependencies (report BLOCKED-ON build-engineer if one is needed); no invented results. Every behavior fix needs a test that asserts outcomes and fails without the fix. If the Phase 4 v2 outcome table changes, update the pinned table and explain every changed cell. Check whether the queue strata would move in the scratchpad only, never by writing to gold/queue/.

Gate: run `sbt check` after your last source change and report its actual output, with test counts per module. Then run `bash .claude/hooks/verify-tests-ran.sh --check`. Do not touch .claude/.last-test-run.

Report: the full structured report (STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE). Also include:
- a per-item table: item, fix, file:line, test;
- the v2 policy diff since repair-03;
- the v2 outcome table and unresolved rate on the Phase 4 sample, compared with repair-03;
- whether the queue strata would move (scratchpad check);
- confirmation that nothing under gold/ was written, and that gold/labels/ was not touched.

Expected STATUS: BLOCKED-ON human (gold labels pending), if everything else is done and sbt check passes.

---

## 12. Review #5 [orchestrator → code-reviewer]

REVIEW WORK ORDER: Phase 5, focused re-review of repair-04 (orchestrator → code-reviewer). This is the last gate before the first gold evaluation.

Read first:
- docs/agent-runs/phase-05/review-report-04.md (your prior APPROVE, with findings m1 and n1-n3, and human decision 1).
- docs/agent-runs/phase-05/repair-04.md. It contains the human decisions, the orchestrator's verification (marker FRESH; sha256 of v1, v2 and the queue files) and entity-resolution-engineer's report. Check every claim against the actual files.

Scope: modules/entity-resolution/** only. Do NOT read, list, or open anything under modules/entity-resolution/gold/labels/, because the human is labeling there.

The human decided the following, and these decisions are binding:
- R1 residual: `affiliation.name_similarity` is removed from the researcher accept-qualifying list and from the LLM-eligibility list. It stays as a scored feature. Only `affiliation.id_overlap` qualifies as affiliation evidence.
- m1 is not fixed. It is recorded as a residual that affects the score only.
- Nits n1-n3 are fixed.
- er-features-v2 and er-policy-v2 are final before the first GoldEvalCli run.
- Earlier decisions still stand: profile-asserted IDs are features only; VERSION_OF requires positive preprint evidence; results are reported on the hold-out only; minors 9 and 10 are deferred.

Check, in this order:
1. er-policy-v2.json:28-40. Confirm only the two list entries changed: the weight, the stopwords and everything else must be unchanged.
2. PolicyV2Spec:491-580. Do the decision-1 tests and the updated R1 control assert outcomes, and would they fail on the repair-03 policy? Is it valid to remove the profile assertion in the LLM-eligibility test?
3. MatchPolicySpec:90. Check the pinned qualifying lists.
4. ComponentGraph.scala:183-196 together with PolicyV2Spec:222-267 (n3a). Is the step-count assertion deterministic? Does it really prove the work is proportional to the output? Did `edgesIn` keep its behavior?
5. NoLabelLeakageSpec:44-60 and :233 (n3b). Is cleanup correct even when a test fails, is the stream closed, and are links deleted rather than followed?
6. ErVersions.scala:37-60. Is the n1 wording correct, is the m1 residual record accurate, and is the finality statement there?
7. Regressions. Look for any new over-merge path, any label leakage, and any change to v1 outcomes.
8. Ownership. Only modules/entity-resolution/** changed. er-policy-v1.json and the queue files are unchanged; use the hashes in repair-04.md.

Return APPROVE or REQUEST_CHANGES. Give every finding a file:line, a severity and an owning agent. List human decisions separately from defects. State explicitly whether the first gold evaluation (GoldEvalCli, --policy er-policy-v2, hold-out only) may run once labels exist.

---

## 13. Repair-05 [orchestrator → entity-resolution-engineer]

WORK ORDER: Phase 5 repair-05 (orchestrator → entity-resolution-engineer, fresh context). Test and documentation changes only.

You own modules/entity-resolution/** with three carve-outs:
- `gold/labels/**` is owned by the human, who is labeling there in parallel. Do not read, list, open or write anything under it, and exclude it from every grep and find.
- `gold/queue/**` is frozen. Do not modify or regenerate it.
- Both policy files are frozen and must not change by a single byte:
  - `er-policy-v1.json`, sha256 52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce
  - `er-policy-v2.json`, sha256 2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e

Read these in full first:
- docs/agent-runs/phase-05/repair-04.md
- docs/agent-runs/phase-05/review-report-05.md, which is code-reviewer's APPROVE with m1-r04, n1-r04 and n2-r04.

Verify each finding against the code yourself before you fix it.

The human decided to fix all three now, before the first gold evaluation:

1. n2-r04: pin er-policy-v2 in a test, the same way MatchPolicySpec pins v1 (MatchPolicySpec.scala:35-36), using sha256 2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e. In ErVersions, next to the feature-finality statement, state that er-policy-v2 is final and that any change after the first gold evaluation requires er-policy-v3.

2. m1-r04: restore a regression check that would fail if `edgesInCounted`/`edgesIn` went back to scanning every edge on each call (the repair-02 form). Do both of the following:
   - Keep the deterministic checks, and add a counter that measures the work done separately from the output. For example, count the `blockEdges` arrays accessed plus their lengths, and assert the total against the requested blocks.
   - Add a generous wall-clock bound, for example 300 s. Note that the old code took 1388 s.

   Document that a counter inside the implementation only certifies the current implementation. If you can, show that the new check fails against a temporarily restored scanning form, the way repair-03 did for R2, then restore the fixed code.

3. n1-r04: in NoLabelLeakageSpec's `withTempDir`, a cleanup exception must not mask the body's failure. Attach cleanup exceptions to the body's exception with `addSuppressed`, or rethrow the body's exception first. Add a test for this.

Constraints:
- Do not change main-code behavior. A test-only instrumentation hook in main code is acceptable only if it is `private[er]` and leaves output unchanged. Disclose it.
- No policy, threshold or feature changes. No new dependencies. No live model calls.
- The Phase 4 sample outcome table must stay identical.

Gate: run `sbt check` after your last source change and report its actual output, with test counts per module. Then run `bash .claude/hooks/verify-tests-ran.sh --check`. Do not touch .claude/.last-test-run.

Report: a full structured report with STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE and NEXT GATE. Include:
- a per-item table: item, fix, file:line, test;
- the sha256 of both policy files after your changes, which must be unchanged;
- confirmation that nothing under gold/ was written and gold/labels/ was not touched;
- a list of any main-code change, if there was one.

Expected STATUS: BLOCKED-ON human (gold labels pending), provided everything else is done and sbt check passes.

---

## 14. Review #6 [orchestrator → code-reviewer]

REVIEW WORK ORDER: Phase 5, short focused re-review of repair-05 (orchestrator → code-reviewer). This is the final gate before the first gold evaluation.

Read first:
- docs/agent-runs/phase-05/review-report-05.md, your prior APPROVE with m1-r04, n1-r04 and n2-r04.
- docs/agent-runs/phase-05/repair-05.md, which holds the human decision, the orchestrator's verification (marker FRESH; sha256 of both policy files and of the queue files, all unchanged) and entity-resolution-engineer's report. Check every claim against the actual files.

Scope: modules/entity-resolution/** only. Do NOT read, list or open anything under modules/entity-resolution/gold/labels/, because the human is labeling there.

The repair is meant to change tests and documentation only, plus one `private[er]` test-instrumentation hook in main code. Check in this order:
1. MatchPolicySpec.scala:44-55 and ErVersions.scala:53-57 (n2-r04). Is er-policy-v2 byte-pinned in the same way as v1? Is the finality statement correct, and does it require er-policy-v3 for any change after the first gold evaluation?
2. ComponentGraph.scala:185-203 with PolicyV2Spec.scala:243-286 (m1-r04).
   - Does the counter now measure the work done independently of the output?
   - Does `edgesIn` produce exactly the same output as before?
   - Is the main-code change truly instrumentation only?
   - Is the expected work on the small graph derived independently of the counter?
   - Would the 300 s bound, checked after every call, catch a scanning rewrite even when the counter is faked? The agent reports demonstrating this.
   - Is the flake risk acceptable?
3. NoLabelLeakageSpec.scala:50-75 and :262 (n1-r04). Is the body's exception rethrown with the cleanup exception suppressed? Does a cleanup failure after a successful body still propagate? Are links still never followed?
4. Regressions: any behaviour change in resolution, any change to v1 or v2 outcomes, any label leakage.
5. Ownership: only modules/entity-resolution/** changed. The policy and queue hashes are unchanged; use the values in repair-05.md.

Return APPROVE or REQUEST_CHANGES. Give each finding a file:line, a severity and an owning agent, and list human decisions separately. State explicitly whether the first gold evaluation (GoldEvalCli, --policy er-policy-v2, hold-out only) may run once labels exist and the human has recorded v2 finality in human-gate.md.

---

## 15. Gold-set evaluation [orchestrator → entity-resolution-engineer]

WORK ORDER: Phase 5 gold-set evaluation (orchestrator → entity-resolution-engineer, fresh context)

This is a measurement run. Do not change any source, policy, threshold, feature, test or build file. Do not change anything under gold/. You may read gold/labels/** and gold/queue/** for this run. You may write evaluation outputs only to a new directory in your tree, `modules/entity-resolution/eval-results/gold-er-policy-v2/`. If anything seems to need a code or policy change, stop and report BLOCKED-ON human with evidence. Do not change things in order to get better numbers.

Read these first:
- `docs/agent-runs/phase-05/repair-05.md` and `docs/agent-runs/phase-05/review-report-06.md`. They give the final v2 state and the reviewer's conditions for this run.
- `modules/entity-resolution/gold/queue/README.md`, for the label format.

Preconditions the orchestrator checked just before this dispatch:
- The marker check reports FRESH.
- The sha256 values are unchanged:
  - er-policy-v1.json: 52bc3ab63c195e14a5723fd7309adb520a2e87f562059afd3fccad6de86c3bce
  - er-policy-v2.json: 2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e
  - er-review-queue-v2.jsonl: 729f9950b43b09dbbed46229206007ba3ed6aa895b5a00b896373c261978e175
  - er-review-queue-v2.manifest.json: 865cd2060793ea8648855a07869b21ea7330a99dac24f13b11d058f59a19bd4d
  - er-review-queue-v2.strata.jsonl: ce92d7eb5c44c96978a85374ac561ac23b34f45e56a2532e4a9a6fac91412eb2
- The human has finished labeling. There are 17 files, `gold/labels/er-gold-labels-ahmad-01..17.jsonl`, holding 168 labels, all format er-gold-label-v1. Each queueItemId appears exactly once, and no unknown IDs appear.
- Label counts: MATCH 125, NON_MATCH 41, AMBIGUOUS 2.
- The human has recorded in docs/agent-runs/phase-05/human-gate.md that er-features-v2 and er-policy-v2 (the sha256 above) are final.

Run the following:
1. Confirm the two policy hashes and the three queue hashes yourself before running.
2. GoldEvalCli with `--policy er-policy-v2`, the v2 queue, strata and manifest, and the labels directory, on the default hold-out partition only. Do NOT pass `--include-calibration`. The human decided that gold metrics are reported on the hold-out only. Do not compute calibration metrics, report them or look at them. Use the Phase 4 sample inputs that generated the queue (`src/test/resources/phase4-sample/`), and the same snapshot, code-version and decided-at values as the queue manifest. The eval runId will differ from the manifest runId, and only policyVersion is cross-checked. Note this in the report.
3. Report everything from the evaluator's hold-out output:
   - Precision, recall, F1, the confusion matrix and coverage, separately for researcher-identity resolution and for work resolution.
   - Metrics by match path: EXACT_ID, DETERMINISTIC_BIBLIOGRAPHIC, PROBABILISTIC, LLM_ADJUDICATED. LLM_ADJUDICATED will be empty, because no model is wired; say so.
   - Metrics by origin.
   - End-to-end recall, both in-sample and IPW, together with `unobservedPairs`. State the high variance of the IPW random-cell weights.
   - How the 2 AMBIGUOUS labels were handled.
   - Unresolved and conflict rates on the hold-out.
   - Error analysis: list every hold-out false positive and false negative, up to at least 10 of each where that many exist. For each one give queueItemId, kind, path, score, the reason codes, a one-line explanation of why the policy got it wrong, and the human's notes if present. If fewer than 10 exist, say exactly how many.
   - Threshold sensitivity on the hold-out: the evaluator's accept and reject threshold sweeps for the PROBABILISTIC path. This is reported for information only. Do not propose changing v2. Any suggestion must be framed as a candidate for a future er-policy-v3 to be validated on new data.
   - WORK results as counts rather than rates where cells are tiny, as the reviewer recommended.
   - A sentence on validity: the data is synthetic, so these numbers test the policy's logic and not real-world accuracy. Also state that the gold set is 168 pairs rather than the work order's 200.
4. Since you make no source changes, sbt check is not required. If you do change any *.scala, *.sbt or project/** file, which you should not, then you must run `sbt check` and the marker check.
5. After running, confirm that the hashes are unchanged and that `git status` shows nothing new outside `modules/entity-resolution/eval-results/`.

Report: the full structured report with these fields: STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN (exact commands with exit codes and key output), TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE. Include the policy version, feature definitions version, thresholds, model and prompt versions, the confusion matrices, the unresolved rate, and representative errors. Do not invent any number. Every figure must come from the evaluator output files, and you must name those files. STATUS is COMPLETE if the evaluation ran and the report is complete.

---

## 16. Review #7, gold-evaluation results [orchestrator → code-reviewer]

REVIEW WORK ORDER: Phase 5 gold-evaluation results review (orchestrator → code-reviewer). This is the last review before Phase 5 acceptance.

Read first:
- docs/agent-runs/phase-05/gold-eval.md. It contains the orchestrator's pre-flight and post-run verification and entity-resolution-engineer's verbatim report.
- modules/entity-resolution/eval-results/gold-er-policy-v2/eval-report.json and eval-summary.txt. These are the evaluator outputs. The orchestrator verified their sha256 values: e6060547…392a and d78f72af…360a.
- docs/agent-runs/phase-05/review-report-06.md, which set the conditions for this run.

You may read gold/labels/** and gold/queue/** for this review, because labeling is finished. You are read-only.

Check:
1. **Numbers supported by the output files.** Every figure in the report must appear in eval-report.json or eval-summary.txt, or follow arithmetically from them. That covers P/R/F1/coverage, the confusion matrices, the per-path and per-origin tables, end-to-end in-sample and IPW recall, unobservedPairs, the sweep tables and the reliability bins. Flag any figure that is invented, misread or mislabelled. The report says some figures came from a scratchpad ResolveCli run (scores of 2 unresolved NON_MATCH pairs and the AMBIGUOUS pair) or from the agent's own division (unresolved rates). Judge whether these are labelled clearly enough.
2. **Evaluator correctness on these labels.** Spot-check against the label files, the strata and the evaluator code (`eval/Evaluator.scala`, `cli/GoldEvalCli.scala`):
   - Do the 88 hold-out items match the strata partition?
   - Is AMBIGUOUS excluded from P/R/F1 and coverage as claimed?
   - Do TP=32, unresolved-MATCH=32 and the per-path splits reproduce from the labels plus the decisions?
   - Are probes undecided, with 0 blocking misses?
   - Is the IPW arithmetic right (111.7 / 53.0 → 0.474)?
3. **Hold-out discipline and leakage.**
   - No calibration-partition metrics may have been computed, reported or inspected.
   - Nothing about the labels may have fed back into policy, features or code. The policy and queue hashes must be unchanged, and no source file may have been modified.
   - The report's v3 candidates must be framed as future work only.
   - Note: the reliability "bins" in the report come from a field named `calibration`. Check that they are hold-out bins and not the calibration partition.
4. **Label integrity.** The label set sha256 is d176da84…6dbc. The report notes that label files 15–17 were modified just before dispatch, and the evaluator loaded 168 labels with 0 errors. Is there any sign that labels were edited after evaluation, or that the labels were informed by policy outputs? The labeler guidance is gold/queue/README.md (A9 was made neutral).
5. **Validity claims.** Are the synthetic-data caveat, the 168 versus 200 shortfall, the weak support for precision (2 researcher NON_MATCH and 0 work negatives among decided pairs) and the IPW variance stated accurately and prominently enough for a human to accept the phase on them?
6. **Unexplained runId difference.** A same-argument ResolveCli run produced a different runId from the queue manifest, although the input digests match. Determine the likely cause from the code (for example, the runId derives from the policy file digest, and v2 was edited after queue generation, as repair-02/03/04 disclosed) and state whether it matters.
7. **Work-order coverage.** Check against the original Phase 5 requirements: precision, recall, F1, confusion matrix and coverage, separately for researcher and work; metrics by match path; error analysis with at least 10 FP and 10 FN "when available"; threshold sensitivity; the policy version, feature definitions, thresholds, model and prompt versions; unresolved rate; representative errors. List anything missing.

Return APPROVE or REQUEST_CHANGES. Give every finding a file:line or a JSON path, a severity and an owning agent, and list human decisions separately from defects. State explicitly whether the evaluation results are fit for the human to use in accepting Phase 5.

---

## 17. Gold-evaluation report addendum [orchestrator → entity-resolution-engineer]

WORK ORDER: Phase 5 gold-evaluation report addendum (orchestrator → entity-resolution-engineer, fresh context). This is a REPORT-ONLY task.

You may write one file only: `modules/entity-resolution/eval-results/gold-er-policy-v2/report-addendum.md`. Do not modify any other file. That covers source, tests, policy files, the two evaluator outputs, everything under gold/, and the build. Do not re-run the evaluation. Do not compute or inspect anything from the calibration partition, and do not look up calibration-partition labels.

Read these first:
- `docs/agent-runs/phase-05/gold-eval.md`, the evaluation report this addendum corrects.
- `docs/agent-runs/phase-05/review-report-07.md`, code-reviewer's APPROVE with findings m1-m4 and n1-n3.
- `modules/entity-resolution/eval-results/gold-er-policy-v2/eval-report.json` and `eval-summary.txt`, the evaluator outputs. The orchestrator verified their sha256 as e6060547…392a and d78f72af…360a.
- For m3: `src/main/scala/scholarchain/er/features/Features.scala`, `src/main/resources/scholarchain/entity-resolution/policy/er-policy-v2.json` (sha256 2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e), and `src/main/scala/scholarchain/er/ErVersions.scala`.

The human decided that the addendum must cover:
- **m1 (the most important).** Put a corrected summary at the top of the addendum. It must state that:
  - the hold-out has zero REJECTED outcomes for either kind, so FN = TN = 0 carries no information and the reject path was not exercised;
  - no NON_MATCH pair was accepted or rejected in either kind (both researcher NON_MATCH pairs stayed UNRESOLVED), so precision was never tested by a negative that received a decision;
  - the data is synthetic and these numbers test policy logic, not real-world accuracy;
  - the gold set is 168 pairs, not 200, and 88 of them are in the hold-out.
  Also correct the wording "2 NON_MATCH … among decided pairs".
- **m2.** Mark which figures in gold-eval.md did not come from the evaluator. For example, the AMBIGUOUS pair's score of 0.6612 and its reason codes come from the scratchpad ResolveCli run, and the "Why the policy did not accept" column is the agent's own interpretation of the fixture records. Also narrow the header that says "all figures from eval-report.json / eval-summary.txt" so it is accurate.
- **m3.** List the final er-features-v2 feature definitions, with their weights and the qualifying-list membership taken from er-policy-v2. Cite the exact source lines in Features.scala and er-policy-v2.json, and include the stopword rule and the per-pair absence rule. Read these from the code. Do not take them from earlier reports.
- **m4.** Give the complete accept-sweep table from `acceptSweep` in eval-report.json. Every threshold row must have P, R, coverage and the accepted count, with no "—" cells. Include the 0.45, 0.55, 0.65 and 0.75 rows. Add a note that the accepted counts include the AMBIGUOUS pair while P and R exclude it.
- **n1.** State the scope of the reliability bins: hold-out PROBABILISTIC and LLM pairs only, with AMBIGUOUS removed, 35 pairs.
- **n2.** Replace "Of 64 MATCH pairs the policy decided" with "Of 64 MATCH candidate pairs".
- **n3.** Replace "cause not verified" for the runId difference with the explanation. ErIo.scala:86 derives the runId from the policy content. repair-04.md:133 records the same run:v1:e99cbd4f… runId. So the match confirms that the final pinned v2 was the policy evaluated.

Rules:
- Every number must come from the evaluator output files or follow arithmetically from them, with the JSON path or file line cited.
- Anything from outside the evaluator must be labeled as such.
- Do not invent anything.
- Do not propose changes to v2. A v3 candidate may be mentioned only as future work, validated on new data.

After writing, run `sha256sum` on the addendum, on both evaluator outputs, on both policy files and on the three queue files, then run `git status --porcelain`. Confirm that only the addendum is new.

Report: the full structured report with these fields: STATUS, OWNER, WORK ORDER, FILES CREATED, FILES MODIFIED, COMMANDS RUN, TEST RESULTS, VALIDATION RESULTS, ASSUMPTIONS, RISKS, MANUAL ACTION REQUIRED, BLOCKED-ON OWNER, BLOCKED-ON EVIDENCE, NEXT GATE. Include the complete addendum text verbatim in the report, so the orchestrator can append it to the phase evidence.
