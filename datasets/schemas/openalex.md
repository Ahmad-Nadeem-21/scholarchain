# OpenAlex schema note

Schema note version: `openalex-note-v2`. Owner: dataset-engineer.

**v2 (Phase 15):** records now come from the public API (`fetch-enrichment.sh openalex`), one
unwrapped `results[]` object per line, trimmed by `select`. Works select:
`id,doi,title,display_name,publication_year,type,primary_location,authorships,topics`; authors select:
`id,orcid,display_name,display_name_alternatives,works_count,updated_date,last_known_institutions`.
These are exactly the fields `SourceNormalizers.scala` (OpenAlexWorks, OpenAlexAuthors) reads, so
no Hadoop change is needed for the API shape (checked by reading the code, FIXTURE only; REAL-DATA
shape is UNVERIFIED until the first real line is parsed). The field tables below remain the
Phase 3 draft and are UNVERIFIED. See `api-retrieval.md`.
Samples: `datasets/samples/openalex/works.jsonl`, `datasets/samples/openalex/authors.jsonl` (synthetic).

## Verification status

The OpenAlex snapshot documentation (`https://help.openalex.org/tutorials/download-the-snapshot/`,
from `docs/course-spec.md` line 442) was **not read** in this run. Every field below is
UNVERIFIED and was written from unconfirmed knowledge of the OpenAlex object model. The
spec confirms only the contribution (works, authors, institutions, topics, sources,
identifiers, citations) and the linkage keys (DOI, OpenAlex IDs, title, authors, year).

## Sample file format

One JSON object per line, UTF-8. UNVERIFIED that the snapshot uses JSON Lines with gzip.

## Work object (`works.jsonl`)

| Field | Type | Meaning | Status |
|---|---|---|---|
| `id` | string URL `https://openalex.org/W<digits>` | OpenAlex work ID | UNVERIFIED form |
| `doi` | string URL `https://doi.org/<doi>` or null | DOI | UNVERIFIED form |
| `title`, `display_name` | string | title | UNVERIFIED |
| `publication_year` | int | year | UNVERIFIED |
| `type` | string | work type | UNVERIFIED |
| `primary_location.source.id`, `.display_name` | string | venue | UNVERIFIED |
| `authorships[]` | array, ordered | author sequence | UNVERIFIED |
| `authorships[].author_position` | `first`/`middle`/`last` | position class | UNVERIFIED |
| `authorships[].author.id` | string URL `https://openalex.org/A<digits>` | author cluster ID | UNVERIFIED |
| `authorships[].author.display_name` | string | name | UNVERIFIED |
| `authorships[].author.orcid` | string URL or null | ORCID | UNVERIFIED |
| `authorships[].raw_author_name` | string | name as printed | UNVERIFIED |
| `authorships[].institutions[]` | `{id, display_name, ror}` | affiliations | UNVERIFIED |
| `topics[]` | `{id, display_name}` | topics | UNVERIFIED |
| `updated_date` | string date | last update | UNVERIFIED |

## Author object (`authors.jsonl`)

| Field | Type | Status |
|---|---|---|
| `id` | string URL `https://openalex.org/A<digits>` | UNVERIFIED |
| `orcid` | string URL or null | UNVERIFIED |
| `display_name`, `display_name_alternatives[]` | string | UNVERIFIED |
| `works_count` | int | UNVERIFIED |
| `last_known_institutions[]` | `{id, display_name, ror}` | UNVERIFIED |
| `updated_date` | string date | UNVERIFIED |

## Linkage notes

- Work ID namespace for ScholarChain: `openalex:W...` (the spec's example
  `openalex:A123`, line 2313, uses the short form without URL). Stripping the
  `https://openalex.org/` prefix is a normalization rule to be owned by domain-engineer.
- OpenAlex author IDs are candidates, not ground truth (spec line 451).
