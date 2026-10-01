# DBLP XML schema note

Schema note version: `dblp-xml-note-v1`. Owner: dataset-engineer.
Sample: `datasets/samples/dblp/sample.xml` (synthetic).

## Verification status

| Source of the statement | Status |
|---|---|
| `docs/course-spec.md` lines 175, 441, 493-514, 1124-1127, 2243 | Read in this run. Authoritative for project requirements, not for the upstream format. |
| `https://dblp.org/xml/dblp.dtd` | **Not read** (no network in Phase 3). Element names below are UNVERIFIED until checked against the DTD of the pinned snapshot. |

## Structure

- Root element `dblp` (UNVERIFIED against the DTD). The real file is expected to declare
  `<!DOCTYPE dblp SYSTEM "dblp.dtd">` and to rely on the DTD for named character entities.
  The spec requires only the DTD as an input (line 175) and parser tests against "entity
  declarations" (line 2243). UNVERIFIED: the root name, exact prolog, declared encoding,
  and that the entities come from the DTD.
- One child element per record. Record types the spec asks parsers to support "present in
  the chosen snapshot" (spec line 1126). Element names expected (UNVERIFIED against DTD):
  `article`, `inproceedings`, `proceedings`, `book`, `incollection`, `phdthesis`,
  `mastersthesis`, `www`, `data`.
- `make-sample.sh --format dblp-xml` recognizes exactly that list. A record starts on a
  line whose first tag is one of them and ends at the matching close tag. UNVERIFIED:
  that every real record starts on a new line.

## Record attributes and children

Field list required by the spec (line 1127): DBLP key, title, author sequence, year,
venue fields, ee links, URLs, record type.

| Name | Kind | Cardinality | Maps to | Status |
|---|---|---|---|---|
| record element name | element name | 1 | record type | spec 1127 |
| `key` | attribute | 1 | DBLP key, work ID namespace `dblp:` | spec 1127; spec line 2443 shows `dblp:conf/example/Example2024` |
| `mdate` | attribute | 0..1 | record modification date | UNVERIFIED |
| `author` | child | 0..n, ordered | author sequence; order is significant | spec 1127 |
| `editor` | child | 0..n | editors (proceedings) | UNVERIFIED |
| `title` | child, mixed content | 1 | title; may span lines and contain entities (spec 2243); inline markup UNVERIFIED | spec 1127, 2243 |
| `year` | child | 0..1 | year; missing must be handled (spec 2243 "missing optional fields") | spec 1127 |
| `journal` | child | 0..1 | venue (articles) | spec 1127 "venue fields"; name UNVERIFIED |
| `booktitle` | child | 0..1 | venue (conference papers) | name UNVERIFIED |
| `crossref` | child | 0..1 | key of the parent proceedings record (not Crossref the dataset) | UNVERIFIED |
| `volume`, `number`, `pages` | child | 0..1 | bibliographic detail | UNVERIFIED |
| `ee` | child | 0..n | electronic edition links; DOI is extracted from `https://doi.org/...` links | spec 1127; DOI-in-ee convention UNVERIFIED |
| `url` | child | 0..n | URL; dblp-relative or absolute form UNVERIFIED | spec 1127 (field only) |

## Conventions used by the sample that need confirmation

- Homonym disambiguation by a 4-digit suffix (`Pell Ruskin 0001`). UNVERIFIED.
- Person records as `www` entries with key prefix `homepages/` and title `Home Page`,
  with `url` children linking external profiles. UNVERIFIED.
- The sample uses an internal DTD subset to declare the five entities it uses
  (`uuml`, `ouml`, `euml`, `Aring`, `oelig`), so it parses without `dblp.dtd`. Real
  files need the DTD.

## Normalization hints for downstream owners (not policy)

- Author order is the `author` element order. Repeated identical author strings occur
  in the sample (W5) as an adversarial case; deduplication policy is hadoop-engineer's
  and entity-resolution-engineer's decision.
- DOI normalization (lower-case, strip `https://doi.org/`) is required for linkage with
  OpenAlex, Crossref, ORCID, and Semantic Scholar samples, which differ in case and prefix.
