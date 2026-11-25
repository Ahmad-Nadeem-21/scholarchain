# Phase 5 review report 02: code-reviewer, focused re-review of repair-01 plus the dataset manifest change

Assembled verbatim by the orchestrator from the subagent's final report. Agent-generated; not a human decision.

---

## 1. Summary

Scope. Two separate reviews:
- Part A. The repair-01 diff under `modules/entity-resolution/**`: main code (Resolver, ExactIdentifiers, MatchPolicy, Features (identifier and version-of parts), ErNormalize (arXiv DOI), Evaluator, ReviewQueue, ErCli, QueueCli, GoldEvalCli, LabelPathGuard, ErVersions); both policy JSON files; the specs PolicyV2Spec, AdjudicationSpec, NoLabelLeakageSpec, Phase4SampleSpec, ReviewQueueSpec, EvaluatorSpec, MatchPolicySpec, and the relevant ResolverSpec and FeaturesSpec cases; the v2 queue manifest and README.
- Part B. The five modified `datasets/**` files.

Part A verdict: REQUEST_CHANGES.
- Findings 1-8, 11, 12, 13 and nit 14 are closed, and their tests assert outcomes that fail under v1.
- But the new version-of rule decides "this record is the preprint" only because one side has no DOI. That gives a REJECTED at 0.99 with an invented VERSION_OF relation, and the component post-pass can then spread it to correct matches.

Part B verdict: APPROVE.
- The exclusion is unambiguous for both rules.
- M8 and selftest 4b are effective.
- Every count traces to `dblp-xml.md` or the Phase 5 agent report.
- Only nits remain.

## 2. Artifacts changed
none (read-only reviewer)

## 3. Tests/commands run
none (no Bash).

Evidence relied on:
- The files listed above, read directly.
- The orchestrator's marker check (FRESH), `git status`, and the v1 sha256 `52bc3ab6…bce` in `docs/agent-runs/phase-05/repair-01.md:42-45`.
- The agent's sbt output in `repair-01.md:82` and the dataset gate output in `dataset-report.md:88-93`.
- Score arithmetic in A2 computed by hand from `er-policy-v2.json` and `Features.scala:282-307`. Nothing was executed.

## 4. Gate status
- Part A: REQUEST_CHANGES. Critical 0, major 1, minor 3, nit 5.
- Part B: APPROVE. Critical 0, major 0, minor 0, nit 3.

## 5. BLOCKED-ON
none

## 6. Open issues

### Part A: closure check (verified against code, not taken from the report)

| Finding | Status | Evidence |
|---|---|---|
| 1 | Closed | `Resolver.scala:218-224` (Det.Ambiguous) and `:493-500`. PolicyV2Spec:56-75 asserts v1 ACCEPTED, then v2 UNRESOLVED / `ambiguous-linked-name` with 0 LLM calls. |
| 2 | Closed | Gate at `Resolver.scala:306-316`; second check at `:346-355`. AdjudicationSpec:66-94 asserts v1 ACCEPTED, then v2 UNRESOLVED with 0 calls, plus the name-only-citation case. |
| 3 | Closed | `ExactIdentifiers.scala:44-45`, `Resolver.scala:299-304, 529-539`, `ErNormalize.scala:281-293`. PolicyV2Spec:152-214 and FeaturesSpec:193. Under-merge side effect: see A3. |
| Decision 2 | Closed | `MentionIds.authoritative` (`ExactIdentifiers.scala:70`). PolicyV2Spec:216-243. |
| 4 | Closed, with a design concern | `Resolver.scala:601-722`. PolicyV2Spec:94-146 asserts that v1 left 2 edges ACCEPTED and v2 gives CONFLICT. Determinism holds: roots chosen by the smaller key, members and pair IDs sorted, pair IDs are hashes. Design concern: A4. |
| 5 | Closed | Probes never decided (`Evaluator.scala:290-292`; GoldEvalCli decides only consolidated candidates). Reported per origin. IPW weight `w = cellAvailable / labeledInPartition` (`:300-307`) is the right inverse inclusion probability for one partition. Random cells (345 + 63) with candidates and name-affinity pairs make up the whole pair space (465 = 31 mentions choose 2; 91 = 14 works choose 2), so IPW recall is end-to-end on this sample. Hand checks in EvaluatorSpec:163-173 are right. |
| 6 | Closed | `partitionOf` (`ReviewQueue.scala:147-150`) depends only on queue item ID and fraction. Partition only in strata and manifest; grep of `er-review-queue-v2.jsonl` for partition, score, outcome tokens returns 0 hits; ReviewQueueSpec:43-75. LabelPathGuard is lexical only (A7). |
| m7 | Closed | 10 per kind; ReviewQueueSpec:88. |
| m8 | Closed | `ReviewQueue.scala:41-42, 177-179`. |
| m11 | Closed | Phase4SampleSpec:44-68. |
| m12 | Closed | ResolverSpec:219-221 asserts the outcome. |
| m13 | Closed | `Resolver.scala:124-128`; ResolverSpec:358. |
| n14 | Closed | `Evaluator.scala:242-244`; EvaluatorSpec:229. |
| m9 | Deferred by human decision; not counted | — |
| m10 | Deferred by human decision; not counted | — |

Ownership. Only `modules/entity-resolution/**` changed for Part A (git status snapshot). `gold/labels/` contains no files (Glob). The content of `er-policy-v1.json` is pinned to the measured digest by `MatchPolicySpec.scala:35-36`. The reviewer cannot compute sha256 and relies on the orchestrator's value plus that test.

### Part A findings (owner: entity-resolution-engineer)

**A1. Major: the version-of rule infers "preprint" from a missing DOI. Result: a high-confidence false REJECTED, an invented relation, and spread through the post-pass.**
- Where: `src/main/scala/scholarchain/er/ids/ExactIdentifiers.scala:236-244`; used at `policy/Resolver.scala:290-296, 431-440` and as a hard non-match at `Resolver.scala:621-624`. Tests (FeaturesSpec:276-301, PolicyV2Spec:247-274) cover only positive cases.
- Failure input: OpenAlex work {DOI X, arXiv A} vs a Semantic Scholar paper for the same publication {arXiv A, no DOI}. The S2 note says S2 records may lack a DOI (`datasets/schemas/semantic-scholar.md:45`), and S2 papers usually merge preprint and version of record. Only agreement is arXiv, DOI on one side, no disagreement → REJECTED, EXACT_ID, confidence 0.99, `relation VERSION_OF(fromId = s2 record, toId = openalex)`.
- Spread: add a Crossref record {DOI X} and an S2–Crossref pair accepted on title and authors. Component {OA, Crossref, S2} holds a pair rejected by rule, so the correct OA–Crossref DOI match is also downgraded to CONFLICT (`Resolver.scala:672-682, 695-708`).
- Impact: same-work records split with near-certain confidence; a typed relation published naming one side as preprint without evidence; correct matches lost through the post-pass. The synthetic sample has no such pair (arXiv 9999.00001 occurs only in `s2:900000002`), so the gold set cannot detect it.
- Suggested fix: require positive preprint evidence on the preprint side (arXiv DOI or arXiv record source, DBLP `journals/corr/` key, or CoRR/arXiv venue). Otherwise, when arXiv agrees and DOI presence is one-sided, give UNRESOLVED (`arxiv-only-agreement`), no REJECT, no relation. Do not treat an inferred version-of as a hard non-match in `hardNonMatch` unless that evidence is present. Add negative tests (same work, DOI missing on one side → not REJECTED) and a component test (no downgrade of the OA–Crossref edge).

**A2. Minor: the disclosed reason for `id.asserted.agree` = 1.5 leaves out the context features. An asserted ID plus name plus context can reach probabilistic ACCEPTED.**
- Where: claim at `repair-01.md:124` ("name-only + assertion = 0.82 < 0.90"); weights at `er-policy-v2.json:19-25`.
- Arithmetic (hand-computed): exact name z = 0, assertion +1.5, `work.year_closeness` 1 (+0.25), `work.venue_compatibility` 1 (+0.5), `work.title_similarity` s (+0.5·s); z reaches 2.75, raw 0.940. Reliability 0.95 (OpenAlex) → 0.918, ACCEPTED (title similarity ≥ 0.41 suffices). 0.93 (S2) → 0.909, ACCEPTED (title similarity ≥ 0.68 suffices).
- Impact: a profile assertion plus "weak context" features (deliberately excluded from LLM eligibility) can ACCEPT two homonyms publishing at the same venue in the same year with no coauthor or affiliation evidence. Does not break the human decision (no EXACT_ID results), but does not match the stated principle.
- Suggested fix: correct the disclosure (ErVersions or policy docs, and README). Then the human decides whether to require a non-context, non-asserted feature for a probabilistic ACCEPT (a policy change).

**A3. Minor: the identity guard treats S2's list of DBLP names as several person identities. Under-merges on real data.**
- Where: `ExactIdentifiers.scala:44-45, 199`. `ErNormalize.dblpPerson` (`ErNormalize.scala:235-238`) accepts any string. S2 author `externalids.DBLP` is "array of string" (`semantic-scholar.md:35`, UNVERIFIED), and values are DBLP names (`ReviewQueueSpec.scala:125`).
- Failure input: an S2 author with DBLP list ["Bexley Tamarind", "B. Tamarind"] gets `id-multivalued:dblp-person`, so every ACCEPTED for its mentions becomes UNRESOLVED or CONFLICT.
- Impact: systematic under-merge (visible, not silent) wherever S2 lists name variants.
- Suggested fix: exclude asserted name-valued aliases from the multi-valued test, or count only values resolving to distinct DBLP person keys. Add a test.

**A4. Minor: the post-pass downgrades a whole component on any single violation, and `maxComponentSize` 2000 then downgrades whole hubs.**
- Where: `Resolver.scala:668-669, 695-708`; `er-policy-v2.json:86`.
- Failure input (real data): a prolific researcher with mentions from DBLP, OpenAlex, S2 and Crossref easily exceeds 2000 accepted members; all edges become CONFLICT (`component-too-large`). One bad edge anywhere in a large component downgrades every edge in it.
- Impact: highest-degree researchers never merged, skewing Phase 6 graph metrics (k-core, bridges). Fails closed and visible; no effect on the synthetic sample.
- Suggested fix: find hard constraints in O(n) by grouping members by workId and by stated identifier value per namespace, dropping the quadratic scan and the size cap; downgrade only edges on paths between violating members; until then report the number of downgraded edges in the run summary; ground 2000 in a stated principle or remove it.

**A5. Nit: er-policy-v1 keeps its outcomes but not its output bytes.** `Resolver.scala:583` writes `er-decision-v2` for v1 runs too (`ErVersions.scala:45`). `Resolver.scala:128` changes the v1 input digest for records with no content hash. "Runs exactly as before" (`repair-01.md:59, 120`) is true only for outcomes. Fix: pick the envelope per policy generation, or document v1 as frozen in outcomes only.

**A6. Nit: a test name does not match its assertion.** `ReviewQueueSpec.scala:33` is named "at least 200 pairs" but asserts ≥ 150. Rename it.

**A7. Nit: LabelPathGuard is lexical only.** `LabelPathGuard.scala:19-20` uses `toAbsolutePath.normalize`, not `toRealPath`, so a symlink, or labels copied to a path with no `labels` segment, gets through. The doc comment at lines 7-11 claims more. State it is defence in depth, and resolve real paths when the file exists.

**A8. Nit: the gold summary prints calibration metrics next to hold-out metrics.** `Evaluator.scala:376-380`; GoldEvalCli writes both partitions. The human decision is hold-out only; the calibration block is labelled but can be quoted by mistake. Consider a `--partition holdout` default, or a separate calibration file.

**A9. Nit: the labeler guidance ties gold judgments to the policy.** `gold/queue/README.md:71-72` says "Under er-policy-v2 they … never decide a match on their own, so judge them the same way", anchoring labels on the system's rule. Replace with neutral guidance: third-party claims, weigh on their merits.

### Part B findings (owner: dataset-engineer)

What holds up:
- Subset rule excludes `reference/` keys from both `smoke` (filter, then first N; `dataset-manifest.yaml:156-165`) and `integrated_run` (exclusion before the record limit; `:166-177`). Structured `exclusions[0]` (`:178-212`) carries `applies_to: [smoke, integrated_run]`. Unambiguous.
- M8 (`validate_datasets.py:112-159`) checks exactly what the report claims.
- Selftest 4b (`selftest.sh:318-358`): an unmodified control that passes, six mutations that must exit 1 with a specific FAIL M8 message, a structural assertion on the real manifest. A failed mutation step leaves the control copy in place, so that case fails rather than passing by mistake.
- Counts 22224 / 22120 / 102 / 2 / 20259 / 1861 / 22716 are all in `dblp-xml.md:43-48, 213-216` or `agent-report.md:120-121`; arithmetic adds up.
- Keeping `dblp-subset-v1` is sound: no subset output exists; only documentation references the name. `version_note` records the rule for future changes.
- The new open question (`:247`) is accurate; the empty-smoke statement follows from S7; "whether 64 MiB passes the section is unknown" is honestly marked.

Nits:
- B1. `validate_datasets.py:147-149`: `match.field` not checked against known fields, so a typo such as `kye` passes. Add an allowed-field list per dataset.
- B2. `validate_datasets.py:154`: an unhashable `applies_to` item (e.g. a mapping) raises `TypeError` instead of `FAIL M8`. Check `isinstance(s, str)` first.
- B3. `dataset-manifest.yaml:203-205`: rationale says name-only mentions "load the LLM adjudication band". Under er-policy-v2 name-only pairs are not LLM-eligible; they become UNRESOLVED without a call. Reword.

### Unverified questions
- Recursion depth of `find` (`Resolver.scala:637-643`): union has no rank; depth depends on edge order. No stack-overflow case found.
- Whether real DBLP or OpenAlex records have the A1 shape. Plausible from the S2 note, not measured.

### Human decisions (not defects)
1. Queue size (168 items, 88 hold-out). Recommendation: accept 168, do not pad with random negatives. Report WORK hold-out results as counts, not rates (~13 EXACT_ID accepts). Random-cell IPW weights are large (~345 / labeled), so IPW recall is high-variance; publish counts with it. Plan a second queue from a bounded real-data extract.
2. Key-prefix vs publtype. Recommendation: keep key-prefix (`key` already captured by Hadoop records, `publtype` not; covers the 1861 reference incollections without publtype and the book and proceedings containers). Measure whether publtype="encyclopedia" occurs under other prefixes on the pinned snapshot; if so, define `dblp-subset-v2`.
3. New, from A1: whether the version-of fix lands in er-policy-v2 or v3. v2 is not labeled or published, and the sample outcome table would not change. Recommendation: fix in v2 before labeling, and record the decision in human-gate.md.

## 7. Handoff to orchestrator
- entity-resolution-engineer: A1 (major) blocks the gate; then A2, A3, A4 (minor) and A5-A9 (nits). Re-review A1 before labeling starts.
- dataset-engineer: B1-B3 (nits, optional). Part B approved.
- human: queue size, key-prefix rule, v2-vs-v3 placement of the A1 fix.
- No other owners affected.
