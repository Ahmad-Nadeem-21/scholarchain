# GOLD-SET-V2 (real-data) labeling guide

> **Status (human decision 2026-11-29, time): NOT LABELLED.** No label exists: `experiments/gold-set-v2/labels/` is intentionally absent, and real-data precision/recall is NOT MEASURED. The sheet, key and this guide are kept so that the pairs can be labelled later; the instructions below are for that future labelling and do not mean labels exist.

You label 220 pairs in `GOLD-SET-V2-sheet.csv` (a readable twin is `GOLD-SET-V2-sheet.json`). The labels are yours. The sheet is blind: it shows no system decision, score, match path, stratum, or partition. Do not open `GOLD-SET-V2-key.jsonl` or `manifest.yaml` before you finish labeling.

## The question

- `kind = RESEARCHER`: do the left and right **author mentions** (`L_rawName` at `L_position` of the left work, `R_...` of the right) refer to the **same real person**? The mention being judged is marked `[[Name]]` in the author list.
- `kind = WORK`: do the left and right records describe the **same work**?

## Labels (column `label`, exactly one of)

| Label | Meaning | Maps to |
|---|---|---|
| `SAME` | Same real person, or the same work in two sources. | `MATCH` |
| `DIFFERENT` | Two different people, or two different works. | `NON_MATCH` |
| `UNSURE` | The sheet does not let you decide. Valid answer, reported separately, never counted right or wrong. | `AMBIGUOUS` |

Project rule for works (same as the GOLD-SET-V1 guide, `modules/entity-resolution/gold/queue/README.md`): a preprint (for example arXiv) and its version of record (journal or proceedings) are **distinct works** linked by "version-of". Label such a pair `DIFFERENT` and write `version-of` in `note`. The same paper indexed by two sources (same DOI, same title, same authors) is `SAME`.

## Evidence

Use only what the sheet shows: names, ORCID iD and source author IDs, affiliations, the containing work (title, year, venue, DOI, links, full author list), shared coauthors, and the profile records listed in `L_profiles` / `R_profiles`. A profile is a third-party claim by its source: weigh it like any other claim, not as proof. Shared coauthors, topic, venue, and affiliation are evidence for a person match, not proof. No external lookups unless you decide to make one; if you do, write `external` in `note`.

## Filling in the CSV

- Fill `label`, and ideally `labeler` (your initials) and `labeled_at` (YYYY-MM-DD). Leave `sheet_row` and `pairId` untouched.
- `note` is required when the label is `UNSURE` (say what is missing, for example "no ID, common name, no shared coauthors"). It is optional otherwise, and use `version-of` as above.
- One labeler (you). Plan about 1 to 2 minutes per pair, about 4 to 7 hours in total; label in several sittings and keep the rows in sheet order (the order is shuffled on purpose).
- The file is UTF-8 with a byte order mark so that Excel opens it correctly. Save as CSV (UTF-8). Do not reorder, delete, or add columns.
- Work on a copy (for example `GOLD-SET-V2-sheet.labeled.csv`) so the original keeps its checksum in `SHA256SUMS`.
- Do not change a label after seeing system output. If you revise a label, add a note saying why.
