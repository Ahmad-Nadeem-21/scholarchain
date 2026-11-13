# Semantic Scholar schema note

Schema note version: `semantic-scholar-note-v1`. Owner: dataset-engineer.

**Not selected (Phase 15, D-01 decision 2):** Semantic Scholar is dropped from the integrated run.
This note is the unverified Phase 3 draft, kept for the record.
Samples: `datasets/samples/semantic_scholar/papers.jsonl`,
`datasets/samples/semantic_scholar/authors.jsonl` (synthetic).

## Verification status

The datasets API documentation (`https://api.semanticscholar.org/api-docs/datasets`, from
`docs/course-spec.md` line 447) was **not read** in this run. Dataset names, file format,
and field names (including key casing, which may differ between the bulk datasets and the
Graph API) are UNVERIFIED. The spec confirms the contribution (papers, authors,
citations, references, venues, abstracts) and the linkage keys (DOI, arXiv ID, S2 paper
ID, title, authors).

## Paper record (`papers.jsonl`)

| Field | Type | Meaning | Status |
|---|---|---|---|
| `corpusid` | int | S2 corpus ID (used as S2 paper ID in the samples) | UNVERIFIED name and type |
| `externalids.DOI` | string or null | DOI | UNVERIFIED |
| `externalids.DBLP` | string or null | DBLP key | UNVERIFIED |
| `externalids.ArXiv` | string or null | arXiv ID | UNVERIFIED |
| `title` | string | title | UNVERIFIED |
| `authors[]` | ordered `{authorId, name}` | author sequence | UNVERIFIED |
| `year` | int | year | UNVERIFIED |
| `venue` | string | venue | UNVERIFIED |

## Author record (`authors.jsonl`)

| Field | Type | Status |
|---|---|---|
| `authorid` | string | UNVERIFIED |
| `externalids.ORCID` | string or null | UNVERIFIED |
| `externalids.DBLP` | array of string or null | UNVERIFIED |
| `name`, `aliases[]` | string | UNVERIFIED |
| `papercount` | int | UNVERIFIED |

The paper sample uses `authorId` inside `authors[]` and `authorid` in the author file.
The casing difference is deliberate in the sample to keep parsers from assuming one
casing, but the real casing is UNVERIFIED.

## Linkage notes

- Paper 900000002 has no DOI, only a DBLP key and a synthetic arXiv ID (`9999.00001`),
  to test non-DOI exact identifiers.
- Author names are ASCII-folded (`Zoe Angstrom-Voel`) and abbreviated (`B. Tamarind`)
  in places, to test name normalization.

## Credentials

Any API key is referenced only by the environment variable name `S2_API_KEY`. It is
injected at run time and never written to files.
