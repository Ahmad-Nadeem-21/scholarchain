# Crossref schema note

Schema note version: `crossref-note-v2`. Owner: dataset-engineer.

**v2 (Phase 15):** records come from the REST API (`fetch-enrichment.sh crossref`), the `message`
(singleton) or each `message.items[]` element, trimmed to `DOI,type,title,container-title,issued,author`.
`reference` and `abstract` are always dropped; an `issued` whose year is null (`[[null]]`) is removed
because `CrossrefWorks.yearOf` would reject it as MALFORMED_FIELD. Optional hadoop-engineer change
instead: treat a null first date part as no year. The tables below remain the Phase 3 draft (UNVERIFIED).
See `api-retrieval.md`.
Sample: `datasets/samples/crossref/works.jsonl` (synthetic).

## Verification status

The Crossref public data file page
(`https://www.crossref.org/services/metadata-retrieval/public-data-file/`, from
`docs/course-spec.md` line 444) was **not read** in this run. File layout and work object
fields are UNVERIFIED. The spec confirms only the contribution (DOI-centered metadata,
references, funders, licenses, ORCID and ROR fields when supplied) and the linkage keys
(DOI, title, author, year, venue).

The sample holds one work object per line. UNVERIFIED: the release may instead hold JSON
documents with an `items` array; if so, `make-sample.sh` needs an `items` extractor.

## Work object fields used by the sample

| Field | Type | Meaning | Status |
|---|---|---|---|
| `DOI` | string, bare DOI (no resolver prefix) | DOI | UNVERIFIED |
| `type` | string | work type | UNVERIFIED |
| `title[]` | array of string | title(s) | UNVERIFIED |
| `container-title[]` | array of string | venue | UNVERIFIED |
| `issued.date-parts` | `[[year, month?, day?]]` | publication date | UNVERIFIED |
| `author[]` | ordered array | author sequence | UNVERIFIED |
| `author[].given`, `author[].family` | string | name parts | UNVERIFIED |
| `author[].sequence` | `first`/`additional` | position class | UNVERIFIED |
| `author[].ORCID` | string URL, optional | ORCID when supplied (spec 444) | UNVERIFIED form |
| `author[].affiliation[]` | `{name}` | affiliation | UNVERIFIED |
| `reference-count` | int | references | UNVERIFIED |

## Linkage notes

- DOI is the primary key. The sample includes `10.99999/scholarchain-synthetic.0099`,
  which has no DBLP counterpart, to test non-matches.
- Initials only (`"given": "P."`) appear in W2 to exercise weak name evidence.
