# Phase 4 human gate

Ratified by Ahmad (project architect), 2026-10-03.

## Verdict

**ACCEPTED.** Phase 4 is ratified as complete, with the remaining risks
below carried forward explicitly rather than silently.

## Basis for acceptance

- Final `sbt check`: exit 0. core 229, hadoop 135, cross-module 245.
- Dataset gates: `validate` exit 0, selftest 51/51.
- Code review: REQUEST_CHANGES (review-report.md) → APPROVE after the
  major finding and all correctness-tagged findings were fixed
  (repair-05.md). N1 closed by documentation (repair-06.md); no
  re-review requested, since it was documentation-only with no behavior
  change.
- Six real MapReduce jobs run locally over the sample datasets:
  dblp-extract, source-normalize, identifier-keys, blocking,
  match-candidates, team-pairs. 251 match candidates produced. Largest
  team 3, largest pair expansion 3, largest blocking group 11
  (`tamarind|b`). No AWS or EMR used.
- Every gate item in `prompt.md` is met.

## Decisions I made during this phase, as recorded in code and in the
## repair records

1. **Core contracts, including `MatchCandidate` and `RecordKind`, were
   added now** (repair-01.md). They didn't exist before Phase 4;
   hadoop-engineer's dispatch #1 returned `BLOCKED-ON domain-engineer`
   specifically for their absence.
2. **Same-source-author pairs are emitted with a flag**, not rejected
   (repair-01.md).
3. **Blocking families and `hadoop-mc-features-v1`** (repair-02.md):
   surname+initial, ORCID, and DOI were added to the existing
   blocking-family baseline, which already included name, title, and
   title-year. The comment in `MatchFeatures.scala` notes
   `hadoop-mc-features-v1` is a Phase-4 baseline that Phase 5 *may*
   replace.
4. **Match-candidate provenance** (repair-02.md, `Records.scala`): kept
   `sourceDataset = scholarchain`, `sourceRecordId` = left member's ID,
   `snapshot` = sorted labels joined with `+`, content hash over both
   members' feature inputs. Documented as a producer convention, not
   validated by core beyond presence and well-formedness.
5. **Contract choices** (`StableIds.scala`, `SchemaVersions.scala`):
   accepted the author-profile key prefixes (`dblp-person`,
   `openalex-author`, `s2-author`, `orcid-record`), the `dblp-venue:`
   venue ID scheme (prefix assumption flagged as unconfirmed pending
   dataset-engineer), and the v1-unreadable break for work,
   author-mention, and coauthor-pair-candidate records.
6. **Name normalization policy** (D8c, Greek folding, repair-02.md):
   fold Latin and Greek diacritics, including iota subscript and
   breathings; keep Cyrillic and Indic marks untouched.
7. **Test literals updated to always expect σ** (repair-03.md):
   test-engineer updated test literals consistent with the ς→σ folding
   decision — 5 lines as ordered, plus 3 more in
   `TextNormV2AdversarialSpec` at lines 22, 23, and 37. Code review
   confirmed this loosened nothing.
8. **Final sigma folding** (D13, repair-03.md): fold ς→σ; normalizer
   stays at `hadoop-normalize-v2`, unpublished — same reasoning as item
   6, since v2 has never been published or consumed downstream.
9. **Unclosed markup** (D11, repair-03.md): reject and count under
   `UNTERMINATED_MARKUP`; the rest of the file still processes,
   consistent at every split point. Does not fail the whole job.
10. **Blocking map-output blowup** (code review major finding #1,
    repair-05.md): capped using the same `pairs.max-team-size` guard
    team-pairs already uses.
11. **Rerun safety** (code review #4, repair-05.md): a run-inputs
    record (input URIs, snapshots, settings digest) is checked on
    rerun; a mismatch fails instead of silently reusing stale output.
12. **Strict JSON decoding** (code review #5, repair-05.md): the
    uPickle unknown-key gap is fixed with strict decoding across every
    record kind, not just `MatchCandidate`.
13. **DBLP ORCID parsing** (repair-05.md): accepts a bare iD or an
    `orcid.org` URL (with scheme), normalizes. Anything else is
    flagged — `MALFORMED_IDENTIFIER_DROPPED`, counted in
    `FLAGGED_RECORDS` — not rejected: the record's mention is kept,
    only the iD is dropped. `<stream>` as a venue identifier deferred
    to a later phase pending format confirmation.
14. **Dataset research** (repair-05.md): approved one 1 MiB bounded
    read of real DBLP data (`datasets/.work/`, untracked, never
    committed) to confirm ORCID and venue-ID formats. Declined a
    second, larger (64 MiB) read for `<stream>`, since the dump begins
    with `reference/` of unknown length and `<stream>` was already
    deferred.
15. **hadoop-engineer's Windows test-only harness accepted**
    (`modules/hadoop/src/test/.../testkit/`, agent-report.md §1,
    repair-01.md). test-engineer later built an equivalent under
    `tests/integration/.../support/`, since it couldn't reuse that
    harness — this was a consequence, not a separate decision.

## Manual changes

None. All source changes in this phase were made by the owning agents
per their work orders and the decisions above. I made no direct edits to
`modules/core`, `modules/hadoop`, or `tests/`.

## Remaining risks

- **#6**: each split re-reads the DBLP file from byte 0. Deferred to
  infra-engineer in Phase 12; prefer `.gz` input or large splits.
- **#8**: the reject format is versioned (`hadoop-reject-v1`). It was
  accepted without a version bump because nothing had been published
  yet, not because rejects sit outside the schema — the same reasoning
  used for the normalizer staying at v2.
- **N2**: no regression test guards the entity reducer's streaming fix.
- **N3**: `_RUN_INPUTS.json` decodes leniently.
- **N4**: `datasets/scripts/lib/extract_sample.py`'s docstring claims a
  post-root-element check the code doesn't make. Nothing like it was
  raised against the DBLP job in `modules/hadoop`.
- **N5**: ORCIDs accepted in URL form aren't counted in metrics.
- **Run-inputs check gap**: the same input layout under a different root
  is accepted, and the check runs only through `HadoopPipeline.run`.
  Accepted as a known risk for Phase 4; not sent back for repair.
- **Duplicate JSON keys**: a repeated key silently keeps the last value.
- **ORCID scheme-less form**: `orcid.org/<iD>` without a scheme is
  flagged — `MALFORMED_IDENTIFIER_DROPPED`, counted in
  `FLAGGED_RECORDS` — not rejected; the record's mention is kept, only
  the iD is dropped. Verified absent (0/2,051) in the approved 1 MiB
  sample, but that sample covers only `reference/` records, not
  articles or conference papers. Accepted because the flag is explicit
  and counted, not silent.
- **Deferred to Phase 5**: whether `reference/` records belong in
  `dblp-subset-v1`, and the DBLP `<stream>` element.
- **Deferred to Phase 12 (infra)**: pinning the JVM's Unicode version.
- **Guard over-block**: the Bash guard blocks `.drop(` inside heredocs.
  To be routed to factory-engineer as a maintenance item after this
  phase; not blocking.

## Disclosed shortcuts

- repair-01.md: a repeated signatures block is replaced by a pointer to
  its identical copy, rather than duplicated in the evidence file.

## Evidence reviewed

- `agent-report.md` — dispatch #1 and dispatch #3, hadoop-engineer's two
  primary implementation reports, reviewed.
- `test-report.md` — all four test-engineer rounds, reviewed.
- `review-report.md` — code-reviewer's REQUEST_CHANGES verdict and
  findings, reviewed.
- `repair-01.md` — core contracts (domain-engineer), reviewed.
- `repair-02.md` — D1-D9, decision comments, Greek folding, reviewed.
- `repair-03.md` — D10-D13, final-sigma fix, reviewed.
- `repair-04.md` — D14, D15 (unregistered test), reviewed.
- `repair-05.md` — code-review findings, dataset research, re-review,
  reviewed.
- `repair-06.md` — N1 closed by documentation, reviewed.
- `commands.md` — deterministic command output, including the ORCID
  form check (section 3a), reviewed.

## Artifact classification

- `modules/core/**` — agent-generated, repaired by another agent.
  Written by domain-engineer: core contracts including `MatchCandidate`
  (repair-01.md); decision comments and provenance documentation
  (repair-02.md); strict JSON decoding (repair-05.md, finding #5).
- `modules/hadoop/**` — agent-generated, repaired by another agent.
  Written by hadoop-engineer; fixed across repair-02.md (D1-D9, Greek
  folding), repair-03.md (D10-D13, final-sigma), repair-04.md (D14,
  D15), and repair-05.md (code-review findings #1-#4, #10, #12, ORCID
  parsing); documentation fix in repair-06.md (N1).
- `tests/**` — agent-generated, repaired by another agent. Written by
  test-engineer across four rounds (test-report.md); its own mistakes
  found and fixed before reporting are disclosed in test-report.md;
  further fixes from code review in repair-05.md (#7 shuffled-value
  tests, #9 registration guards, #11 stale test).
- `datasets/**` — agent-generated, repaired by another agent. The
  bounded 1 MiB DBLP read (repair-05.md) found a defect in
  `extract_sample.py`, fixed by dataset-engineer in a separate run
  (repair-05.md, Part 4). Nit N4 also applies to this file.
- `prompt.md` — human-authored. Pre-existing phase specification; not
  changed by Phase 4.
- `human-gate.md` — human-authored. This file.
- `commit.txt` — human-authored. Written after the Phase 4 commit below.

Evidence files under `docs/agent-runs/phase-04/` (`agent-report.md`,
`test-report.md`, `review-report.md`, `repair-01.md` through
`repair-06.md`, `commands.md`) are agent-generated, assembled verbatim
by the orchestrator from agent and work-order output, per each file's
own header. They are not independently classified above since they are
the evidence trail, not phase deliverables.

## Ratification

I, Ahmad, ratify Phase 4 of ScholarChain as complete and accepted. The
six MapReduce jobs meet every gate item in `prompt.md`, code review
returned APPROVE, and the final build is green. The remaining risks
listed above are accepted as known and documented, not as resolved, and
carry forward into Phase 5, Phase 12, or a maintenance item as noted
against each one.


Accepted commit hash: f24125941361e49334cb78b5053994108f82c9d8