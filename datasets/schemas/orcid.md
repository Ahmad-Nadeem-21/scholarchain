# ORCID schema note

Schema note version: `orcid-note-v2`. Owner: dataset-engineer.

**v2 (Phase 15):** records come from the public API (`fetch-enrichment.sh orcid`) and are trimmed to
`orcid-identifier.{path,uri}`, `person.name.{given-names,family-name}.value` and
`activities-summary.employments.affiliation-group[].summaries[].employment-summary.{organization.name,start-date,end-date}`
(the paths `OrcidRecords` reads). Everything else (emails, addresses, biography, other names, credit
name, education, works, department, role) is dropped; records without a public name are dropped. The
live v3.0 JSON shape is UNVERIFIED. See `api-retrieval.md`.
Sample: `datasets/samples/orcid/records.jsonl` (synthetic).

## Verification status

The ORCID bulk-data documentation
(`https://info.orcid.org/documentation/integration-guide/working-with-bulk-data/`, from
`docs/course-spec.md` line 446) was **not read** in this run. The archive layout, the
per-record format (XML or JSON), and the message schema version are UNVERIFIED.

**The sample is a ScholarChain JSON rendering**, one record per line, shaped after the
ORCID record-summary structure as far as it is known without verification. It is not a
claim about the bulk file's on-disk format. Parsers for the real file must be written
against a real bounded extract once the format is confirmed (manifest question Q8).

## Fields used by the sample

| Path | Meaning | Status |
|---|---|---|
| `orcid-identifier.path` | iD, `NNNN-NNNN-NNNN-NNNC` | UNVERIFIED path name |
| `orcid-identifier.uri` | `https://orcid.org/<iD>` | UNVERIFIED |
| `person.name.given-names.value`, `person.name.family-name.value` | public name | UNVERIFIED |
| `activities-summary.employments.affiliation-group[].summaries[].employment-summary.organization.name` | employer | UNVERIFIED |
| `...employment-summary.start-date.year.value`, `end-date` | employment dates | UNVERIFIED |
| `activities-summary.works.group[].external-ids.external-id[]` | `{external-id-type, external-id-value}`; `doi` type used | UNVERIFIED |
| `activities-summary.works.group[].work-summary[].title.title.value` | work title | UNVERIFIED |
| `...work-summary[].publication-date.year.value` | year (string) | UNVERIFIED |

## iD format and check digit

The synthetic iDs (`0000-0000-0000-001X`, `-0028`, `-0036`) carry a check character
computed in this run with ISO 7064 MOD 11-2 (`X` means 10). The algorithm reproduced the
check digit of the commonly cited example iD `0000-0002-1825-0097`, but the algorithm and
the allocated iD ranges are UNVERIFIED against ORCID documentation. The synthetic iDs use
the `0000-0000-...` range so they are unlikely to be real; that is also unverified.

## Privacy

Every ORCID record is personal data about a named individual. Retain only the fields in
the table above. Do not copy real ORCID records into the repository.
