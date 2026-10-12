# Phase 5 human gate

Ratified by Ahmad (project architect).

## Verdict

**ACCEPTED.** Phase 5 is ratified as complete, with the evidence limits and remaining risks below carried forward explicitly rather than silently.

## Basis for acceptance

- Final `sbt check` run by the orchestrator: exit 0. core 229, entityResolution 145 (1 canceled: the Windows symlink test, which this account cannot run), crossModuleTests 245, hadoop 135. Marker FRESH. (`commands.md` §1-2)
- Dataset gates: `validate` exit 0, selftest 59/59. (`commands.md` §3)
- Code review: REQUEST_CHANGES (review-report.md) → REQUEST_CHANGES on Part A / APPROVE on Part B (review-report-02.md) → APPROVE (review-report-03.md through review-report-06.md) on repairs 02-05 → APPROVE on the gold-evaluation results (review-report-07.md), with the report-only corrections in gold-eval-addendum.md.
- Gold-set evaluation on the hold-out partition (88 of 168 human-labeled pairs) with the final, pinned er-policy-v2 (`gold-eval.md`, corrected by `gold-eval-addendum.md`), accepted under the limits in decision 12.

## Decisions made during this phase, as recorded in the repair records

1. **Policy versioning** (repair-01.md): `er-policy-v1` frozen exactly as it
   stood before repair-01 — pinned by test, never edited again. All behavior
   changes from code review ship as `er-policy-v2`, never reuse the v1
   version string.
2. **Profile-asserted identifiers** (repair-01.md, Decision 2): not
   authoritative. Feature-only (`id.asserted.agree` / `id.asserted.disagree`);
   never trigger `EXACT_ID` on their own.
3. **Preprint vs. version of record** (repair-01.md, Decision 3): linked, not
   same work. `REJECTED` + a `VERSION_OF` relation when positive preprint
   evidence is present; never `ACCEPTED` or `CONFLICT`.
4. **Queue size** (repair-01.md / review-report-02.md): accepted 168 items
   (130 researcher, 38 work; 88 hold-out / 80 calibration) from
   `er-review-queue-v2`. Declined to pad with uniformly-random non-matches to
   reach the original 200 target, since doing so would undo code review's own
   minor-7 fix. A real-data queue, if pursued, is a separate future decision.
5. **A1 fix placement** (review-report-02.md → repair-02.md): the
   preprint/version-of inference bug (a record was called "the preprint"
   solely because it lacked a DOI) is fixed inside `er-policy-v2`, not
   deferred to a v3, since v2 was still unlabeled and unpublished.
6. **R1 — affiliation-overlap evidence** (review-report-03.md → repair-03.md,
   residual → repair-04.md): generic institution words (e.g. "university",
   "department", "of") are stripped before affiliation similarity is scored
   (repair-03). Then tightened further: affiliation name similarity counts
   toward the probabilistic score only — it can never by itself qualify a
   pair for an automatic accept or for LLM eligibility. Only a shared
   institution ID counts as affiliation evidence for those purposes
   (repair-04).
7. **m1 — missing affiliation stopword spellings** (repair-04.md, e.g.
   "universitaet", non-Latin forms): accepted as a known score-only gap, not
   fixed now.
8. **`reference/` exclusion rule** (dataset-report.md; approved in
   review-report-02.md Part B, which also recommended key-prefix matching):
   excluded from `dblp-subset-v1` by DBLP key prefix, not by `publtype`.
9. **R3 timing-regression test risk** (review-report-05.md / 06.md):
   accepted the test's small probabilistic risk of failing on an unusually
   slow machine (~50x margin over the code it's guarding against).
10. **`er-policy-v2` finalized** (repair-05.md; confirmed review-report-06.md):
    sha256 `2eab6a44c9eb7a85c0557181e8d9fe1ee4bd0178206c4d6df6edc635230c101e`,
    pinned by test. Any further behavior change requires `er-policy-v3`.
11. **Deferred nits n1-r05, n2-r05** (review-report-06.md): comment-text-only
    (an attribution wording fix; a Big-O notation correction). Not fixed now
    — logged here as a documentation risk rather than spending a sixth
    repair-and-review cycle on wording with zero behavior change.
12. **Gold-evaluation evidence limits accepted** (review-report-07.md human
    decision 1; corrected in gold-eval-addendum.md §1): the hold-out has
    zero REJECTED outcomes for either kind (FN = TN = 0 is structural, not
    evidence — the reject path was never exercised). No NON_MATCH pair was
    ever accepted or rejected in either kind (precision untested by any
    decided negative). LLM path empty (0 labeled pairs). WORK tested only
    through EXACT_ID (8 pairs, nothing else exercised). IPW recall (0.474)
    rests on 3 random draws per kind, weights 115 (researcher) / 21 (work).
    All data synthetic (`--snapshot synthetic-sample`). Accepted as a test
    of policy logic only, not of real-world accuracy.
13. **168-vs-200 queue size reconfirmed** (decision 4, above): stands.
    Results now exist on the 168-item queue (88 hold-out); no reason to
    revisit.
14. **Label-set provenance confirmed**: `labeledAt: 2026-10-12` on files
    02-17 and `2026-10-06` on file 01 are UTC; this session's local time is
    five hours behind (Central), which also explains the 21:55-22:00 local
    / 02:55-03:00 UTC edit times for files 15-17 — confirmed against actual
    file mtimes, not just asserted. Those edits were mine, finished before
    the eval dispatch (22:03:42 local). Gold label set of record: sha256
    `d176da840040ce24169f0a5d623e5007f89156203340bcb283b268235b9e6dbc`
    (168 labels: 125 MATCH / 41 NON_MATCH / 2 AMBIGUOUS) — independently
    recomputed, matches.
15. **Gold semantics — cross-item linking** (review-report-07.md human
    decision 4): cross-item (cluster-level) judgment is the intended gold
    standard, because it reflects true identity. Several MATCH labels rest
    on identifier chains across other queue items, while the pairwise policy
    only sees the two records in front of it; part of the measured recall
    gap (e.g. e81c200e, bd0cd751) is therefore an artifact of that
    difference, not only a policy weakness. Future gold sets will also tag
    each label as "decidable from this pair alone" or "needs outside
    context", so pairwise recall can be measured separately.

## Manual changes

None to code, data, labels or agent outputs beyond what's recorded in the
repair records above. This file itself was reassembled by the orchestrator
at my instruction (see the authorship note at the top).

## Remaining risks (carried forward, not yet resolved)

- **Smoke-run input for real DBLP data is still undecided.** The only real
  DBLP bytes read so far (S7's 1 MiB rolling-dump prefix) are 100%
  `reference/` keys, so excluding `reference/` makes the v1 smoke subset of
  real data empty. Options on the table: synthetic-sample-only smoke, a
  larger bounded read (≤64 MiB, untested whether it clears the `reference/`
  section), a bounded read further into the file, or a pinned monthly
  snapshot prefix.
- Core has no `VERSION_OF` relation type yet; the relation lives only in the
  ER module's own decision envelope (domain-engineer follow-up, non-blocking).
- Core's `match.accept/reject_threshold` config can't express per-kind
  thresholds or an LLM band; both live only in the policy file
  (domain-engineer follow-up, non-blocking).
- hadoop-engineer follow-up: the `er-block-keys-v2` blocking-family changes
  (surname-initial sub-blocking, external-id widening, mononym handling)
  are defined in the ER module but not yet implemented in the actual Hadoop
  blocking job.
- OpenAlex and S2 author IDs are treated as authoritative despite those
  sources' known internal ID-splitting; may cause missed merges on real
  data. Kept as-is per decision; revisit once a real-data queue exists.
- n1-r05, n2-r05 comment-only nits, deferred (see decision 11 above).
- The entire gold set is built from the synthetic Phase 4 sample. Precision
  and recall measured from it reflect policy logic on that sample, not
  real-world accuracy. A real-data gold set is a future decision.

## Carried-forward items (phase 5, in addition to the above)

- The blocking-family spec (surname-initial sub-blocking, external-id
  widening, mononym handling) and applying the `reference/` exclusion —
  **owner: hadoop-engineer.**
- Core's `VERSION_OF` relation type and per-kind match-path thresholds/LLM
  band, both currently living only in the ER module — **owner:
  domain-engineer.**
- Dataset nits B1-B3 — **owner: dataset-engineer.**
- Minors 9 and 10 (from review-report.md, the first code review): minor 9 —
  `MatchPolicy.checkAgainst` is never wired to core `match.policy_version`
  (the hardcoded `"er-policy-v1"` default was removed in repair-01); minor
  10 — no prompt-text digest in the LLM cache key, prompt version not
  carried from the template, and no prompt/model version in the run
  manifest — **owner: entity-resolution-engineer.**
- The smoke-run input for real DBLP data, still undecided (synthetic-only
  smoke vs. a larger bounded read vs. a pinned snapshot prefix); recorded as
  an open question in the dataset manifest — **owner: dataset-engineer, with
  my decision; non-blocking.**
- A real-data gold set — **owner: me, future decision.**
- v3 candidates (e.g. wiring LLM adjudication for the 12 llm-disabled
  researcher pairs, revisiting the accept threshold) — explicitly future
  work only, must be validated on new data with NON_MATCH pairs that get
  decisions and pairs that exercise the reject path — **owner: me /
  entity-resolution-engineer, future phase.**

## Evidence reviewed

- `prompt.md` — the Phase 5 work order and every delegated work order, in
  invocation order.
- `agent-report.md` — entity-resolution-engineer, dispatch #1.
- `dataset-report.md` — dataset-engineer, `reference/` exclusion.
- `review-report.md`, `review-report-02.md` through `review-report-07.md` —
  code-reviewer, all rounds.
- `repair-01.md` through `repair-05.md` — entity-resolution-engineer repair
  rounds.
- `gold-eval.md` — the hold-out gold-set evaluation.
- `gold-eval-addendum.md` — report-only corrections to the evaluation
  (review-report-07 m1-m4, n1-n3).
- `commands.md` — the orchestrator's final `sbt check`, marker, dataset-gate
  and hash output.

## Artifact classification (phase 5 deliverables)

- `modules/entity-resolution/**` — agent-generated, repaired by another
  agent across repair-01 through repair-05 (see each for findings fixed).
- `datasets/**` (the five modified files) — agent-generated, accepted
  without change (dataset-engineer, `reference/` exclusion).
- `modules/entity-resolution/gold/labels/**` — human-authored (mine;
  sha256 `d176da84…6dbc`).
- `docs/agent-runs/phase-05/*.md` (agent-report, dataset-report,
  review-report through review-report-07, repair-01..05, gold-eval.md,
  gold-eval-addendum.md, commands.md) — agent-generated, assembled
  verbatim by the orchestrator; evidence trail, not classified as phase
  deliverables.
- `prompt.md`, `human-gate.md`, `commit.txt` — human-authored. `prompt.md`
  and this file were assembled by the orchestrator at my instruction from
  the session record and my own text.


## Ratification

I, Ahmad, ratify Phase 5 of ScholarChain as complete and accepted. The
entity-resolution subsystem meets every gate item in prompt.md: exact ID
rules, conflict detection, a versioned scoring policy with separate
accept/reject/unresolved thresholds, an LLM-adjudication path that can
abstain and cannot alter source records, and a review queue traceable to
source records. Code review returned APPROVE on the implementation
(review-report-06.md) and again on the gold-evaluation results
(review-report-07.md), and the final `sbt check` is green (commands.md).
The gold-set evaluation ran on 168 human-labeled pairs — short of the
200-pair target, accepted as decision 4 — and I accept its results only
as a test of the policy's pairwise logic on a synthetic, nearly-all-match
hold-out: no reject outcome occurred, no non-match pair was ever accepted
or rejected, and the LLM path was never exercised, as recorded in decision
12. The remaining risks listed above, including the carried-forward items,
are accepted as known and documented, not as resolved, and carry forward
into a later phase or a maintenance item as noted against each one.

Accepted commit hash: bd352ab64db2730dd3bfb67c82fb92bb8127d236
