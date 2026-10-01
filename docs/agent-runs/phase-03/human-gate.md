# Phase 3 human gate decision

## 1. What was reviewed

- The complete Phase 3 diff: `datasets/**` (manifest, two READMEs, `.gitignore`, 6 schema
  notes, 7 samples plus `SHA256SUMS`, 6 shell scripts, 2 Python helpers) and `modules/core/**`
  (8 main sources, `reference-v1.yaml`, 6 test sources, 21 frozen wire examples).
- code-reviewer's first review (`review-report.md`: APPROVE, 0 critical, 0 major, 6 minor,
  6 nits) and its combined focused re-review of repair-01 (APPROVE, findings 1-6 closed,
  3 new nits N1-N3, none blocking). Both in full in `review-report.md` and `repair-01.md`.
- `sbt check` and dataset-script output in `commands.md`. The mutant table for findings 4-5
  (three mutants, failing 3/5/4 selftest cases) is in `repair-01.md`; findings 1-3's
  fail-without-fix claim is not mutation-tested, only reasoned, as disclosed there.

## 2. What was accepted or rejected, and why

Accepted. Findings 1-6 were fixed in repair-01 and checked by code-reviewer's combined
re-review, which approved with no critical, major, or minor issues remaining (3 new nits,
N1-N3, none blocking).

Evidence behind that approval, precisely: dataset-engineer ran three mutants against findings
4 and 5 (removing the redirect guard, removing `head -c`, removing the cap check), each failing
3, 5, and 4 selftest cases respectively — the mutant table is in `repair-01.md`. domain-engineer's
findings 1-3 were not mutation-tested; their "fails without the fix" claim rests on reasoning,
disclosed as such in `repair-01.md`. code-reviewer itself ran no commands (it has no Bash) — its
re-review read the code, the citations, and the reported results above, and approved on that
basis, not by regenerating or re-running any test.

Finding 1's policy — reject CONFLICT outright; allow UNRESOLVED only when attached to the
mention's own provisional `scr:` identity, never an external ORCID/OpenAlex ID — is adopted as
**provisional**, pending entity-resolution-engineer's own Phase 5 implementation, explicitly
revisable there.

Nits 7-12 (first review) and N1-N3 (combined re-review) are accepted as known risk:

- N1: the provisional-ID formula (`ResearcherId.provisional`) reuses `scholarchain(...)`'s hash
  with a single-element anchor vector, and the AuthorshipRecord validator checks an ACCEPTED
  record's `researcherId` only for syntax. Nothing stops assigning a different mention's own
  legitimately-computed provisional ID to an ACCEPTED record today — no hash collision needed.
  **Must be resolved before Phase 5** gives provisional IDs their own domain-separated tag and/or
  the validator rejects reuse across mentions.
- N2 (non-canonical year/count encodings like `+2019`/`02019`) and N3 (two loose manifest
  paraphrases) are cosmetic.
- Nits 7-10 (EvidenceItem formula inputs, MatchDecision/ResearcherMetrics edge checks, Config
  year range, YAML tab-comment handling) and 11-12 (synthetic-ID range checks, one README
  overclaim) don't block anything downstream in Phase 3 or 4.

## 3. Manual changes

None to the repo this phase.

## 4. Remaining risk

- N1-N3 and nits 7-12 — see section 2 above; N1 specifically flagged for resolution before
  Phase 5.
- Dataset questions Q1 (licenses unverified), Q3 (no snapshot dates chosen), Q5 (Crossref/
  OpenAlex retrieval method), Q8 (upstream formats unverified) — operational, not blocking.
- Q9 (ORCID check-digit algorithm): I checked ORCID's own documentation directly, outside the
  agent pipeline (https://support.orcid.org/hc/en-us/articles/360006897674) — ISO/IEC 7064:2003
  MOD 11-2, matching the implementation. The phase evidence itself does not confirm this; I'm
  recording it here as my own research, not as something code-reviewer or the agents verified.
- Carried from Phase 2: Spark/EMR release and the Scala-3-vs-2.13 runtime mismatch are still
  unsettled; must be resolved before Phase 6 (not a Phase 4 blocker, since Phase 4 is Hadoop only).

### Open decisions carried forward

- **Q2** — add arXiv, OpenCitations, S2ORC, or Papers with Code to the enrichment set, or stay
  with the current five sources?
- **Q6** — does Semantic Scholar need an API key for the real run, and who requests/holds it
  (infra-engineer's Secrets Manager entry)?
- **Q7** — ORCID retention policy if a researcher later asks to hide their data.
- **Q10** — should DBLP `www` homonym-suffixed person records become their own identity-anchor
  namespace (`dblp-person:<name>`)? The fixtures assume yes; this affects entity-resolution
  design in Phase 5.
- **YAML parser** — keep the in-house subset parser, or request a pinned YAML/HOCON library?
  And separately: PyYAML is used by the Python dataset helpers but isn't pinned anywhere —
  pin it now or carry it as risk?

## Classification for the final report

- `datasets/**`, `modules/core/**`: agent-generated, then repaired — by the same owning agent in
  each case (dataset-engineer repaired its own findings 4-6; domain-engineer its own 1-3), not a
  different agent, so this is a self-repair rather than a clean fit to the README's second
  category. Link: `repair-01.md`.
- `prompt.md`, the finding-1 policy rule, and this document: human-authored.

## 5. Ratification statement

I, Ahmad Nadeem, ratify the Phase 3 changes on 2026-10-01 after reviewing the diff, both review
reports, and the command evidence. I confirm the session will be restarted before Phase 4.

## 6. Accepted commit hash

<to be filled in after commit, same two-step process as Phase 2's 6fe56e0 → 56f7c84>