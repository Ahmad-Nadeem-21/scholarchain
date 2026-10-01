# Synthetic dataset samples

**Every file in this directory is synthetic.** The records were written by hand for
tests. All names, DOIs, ORCID iDs, OpenAlex IDs, Semantic Scholar IDs, DBLP keys, arXiv
IDs, venues, and institutions are fictional. No real person's data is included, and no
upstream record was copied. Do not resolve the identifiers: the DOI prefix `10.99999`
and the ID ranges used here were chosen as unlikely to be real, but that was **not
verified** against registries.

Because upstream licenses are still UNVERIFIED (see `datasets/dataset-manifest.yaml`),
real extracts are never committed here. `datasets/scripts/make-sample.sh` refuses
output paths under this directory. Real bounded extracts go to the untracked
`datasets/.work/` directory.

Integrity: `SHA256SUMS` lists every sample file. Regenerate it with
`bash datasets/scripts/update-sample-checksums.sh` after an intentional edit, and check
it with `bash datasets/scripts/validate-datasets.sh`.

## Files

| File | Imitates | Schema note | Records |
|---|---|---|---|
| `dblp/sample.xml` | DBLP XML records under a `dblp` root | `../schemas/dblp-xml.md` | 5 publications, 1 `www` person record |
| `openalex/works.jsonl` | OpenAlex work objects, one per line | `../schemas/openalex.md` | 3 |
| `openalex/authors.jsonl` | OpenAlex author objects, one per line | `../schemas/openalex.md` | 4 |
| `orcid/records.jsonl` | ORCID record summaries rendered as JSON, one per line | `../schemas/orcid.md` | 3 |
| `crossref/works.jsonl` | Crossref work objects, one per line | `../schemas/crossref.md` | 3 |
| `semantic_scholar/papers.jsonl` | Semantic Scholar paper records, one per line | `../schemas/semantic-scholar.md` | 3 |
| `semantic_scholar/authors.jsonl` | Semantic Scholar author records, one per line | `../schemas/semantic-scholar.md` | 4 |

The upstream shapes are imitated from knowledge that was **not verified** against
upstream documentation in the run that wrote them (no network access). Each schema note
marks every field's verification status.

## Linked fictional scenario

The files describe one small fictional world so that linkage, entity resolution, and
graph tests can run across sources.

| Fictional researcher | DBLP name | ORCID iD (synthetic) | OpenAlex | S2 author |
|---|---|---|---|---|
| R1 | `Alda Quorvane` | `0000-0000-0000-001X` | `A0000000001` | `900000101` |
| R2 | `Bexley Tamarind` | none | `A0000000002` | `900000102` |
| R3 | `Zoë Ångström-Vœl` (entity references in DBLP) | `0000-0000-0000-0028` | `A0000000003` | `900000103` (ASCII-folded name) |
| R4 | `Pell Ruskin 0001` | unknown | `A0000000004` | none |
| R5 | `Pell Ruskin 0002` | unknown | none | `900000104` |
| ? | — | `0000-0000-0000-0036` (Pell Ruskin, no works) | — | — |

| Work | DBLP key | DOI (synthetic) | In sources |
|---|---|---|---|
| W1 | `journals/scsynth/QuorvaneTA19` | `10.99999/scholarchain-synthetic.0001` | DBLP, OpenAlex, ORCID (R1, R3), Crossref, S2 |
| W2 | `conf/scsynthconf/QuorvaneR21` | `10.99999/scholarchain-synthetic.0002` | DBLP (multiline title, `&uuml;`), OpenAlex (lower-case title), ORCID (upper-case DOI, ASCII title), Crossref |
| W3 | `conf/scsynthconf/RuskinT21` | none | DBLP, S2 (DBLP key and arXiv ID only) |
| W4 | `journals/scsynth/Angstrom-Voel` | none | DBLP only, no `year` |
| W5 | `conf/scsynthconf/TamarindTQ22` | `10.99999/scholarchain-synthetic.0003` | DBLP (author repeated), OpenAlex, S2 (initials) |
| — | — | `10.99999/scholarchain-synthetic.0099` | Crossref only (no DBLP counterpart) |

Intended test cases:

- Exact DOI linkage, including DOI case normalization (ORCID lists W2's DOI in upper case).
- ORCID evidence for R1 and R3 through OpenAlex, Crossref, and S2 author fields.
- The ORCID record `0000-0000-0000-0036` named Pell Ruskin has no works. It cannot be
  linked to R4 or R5 from name evidence alone and must stay **unresolved**, not merged.
- The two Pell Ruskin homonyms (DBLP suffixes `0001`, `0002`) must not be merged.
- W5 lists Bexley Tamarind twice; pair expansion must not create a self-pair.
- W4 has no year; time-window logic must reject or flag it rather than default it.
- Crossref W-0099 has no DBLP counterpart and must not produce a match.
- The `www` record links R1 to an ORCID URL. Whether real dblp person records carry such
  links is UNVERIFIED (see `../schemas/dblp-xml.md`).
